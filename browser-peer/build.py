"""Build the self-hosted companion without npm lifecycle scripts or runtime CDNs."""
import hashlib
import io
import pathlib
import shutil
import tarfile
import tempfile
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent


def bundle(out, name, version, digest, source, filename):
    url = f'https://registry.npmjs.org/{name}/-/{name}-{version}.tgz'
    with urllib.request.urlopen(url, timeout=30) as response:
        data = response.read(8 * 1024 * 1024)
    if hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f'Unexpected {name} package digest')
    with tarfile.open(fileobj=io.BytesIO(data)) as archive:
        code = archive.extractfile('package/' + source).read()
        # The QR encoder carries its copyright and MIT grant in the module header.
        if name != 'qrcode-generator':
            (out / (name + '.LICENSE.txt')).write_bytes(archive.extractfile('package/LICENSE').read())
    if name == 'memory-chunk-store':
        # Adapt the CommonJS export and use the browser-native microtask scheduler.
        code = code.replace(b'module.exports = Storage', b'export default Storage')
        code = code.replace(b"const queueMicrotask = require('queue-microtask')", b'')
    (out / filename).write_bytes(code)


def build(root):
    output = root / 'dist'
    # Stage beside the output so replacement uses renames on the same filesystem.
    with tempfile.TemporaryDirectory(prefix='.peer-build-', dir=root) as work:
        staged = pathlib.Path(work) / 'site'
        shutil.copytree(root / 'site', staged)
        bundle(staged, 'webtorrent', '3.0.21', '0d4457087237cd9fed0bd5b6db9c0b85e91b4fe037d4c5b007f4066bee595950',
               'dist/webtorrent.min.js', 'webtorrent.js')
        bundle(staged, 'memory-chunk-store', '1.3.5', 'f64c68e0736c546929211a6f8ac03175a58abadad68528cb9dac96236885e93c',
               'index.js', 'memory.js')
        bundle(staged, 'jsqr', '1.4.0', 'b5299b37917a1fe7a8cab9dd5cc6b8accf82663add80abe5bf7761a921cc6602',
               'dist/jsQR.js', 'jsqr.js')
        bundle(staged, 'qrcode-generator', '2.0.4', '02e2e18a99a90b02dad940851f59b7c3c5fd1ab79cbdece8595cb06328878159',
               'dist/qrcode.mjs', 'qrcode.mjs')

        previous = pathlib.Path(work) / 'previous'
        if output.exists() or output.is_symlink():
            output.rename(previous)
        try:
            staged.rename(output)
        except OSError:
            if previous.exists() or previous.is_symlink():
                previous.rename(output)
            raise


if __name__ == '__main__':
    build(ROOT)

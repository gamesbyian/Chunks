"""Build the self-hosted companion without npm lifecycle scripts or runtime CDNs."""
import hashlib
import io
import pathlib
import shutil
import tarfile
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent
OUT = ROOT / 'dist'
shutil.copytree(ROOT / 'site', OUT, dirs_exist_ok=True)


def bundle(name, version, digest, source, filename):
    url = f'https://registry.npmjs.org/{name}/-/{name}-{version}.tgz'
    with urllib.request.urlopen(url, timeout=30) as response:
        data = response.read(8 * 1024 * 1024)
    if hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f'Unexpected {name} package digest')
    with tarfile.open(fileobj=io.BytesIO(data)) as archive:
        code = archive.extractfile('package/' + source).read()
        license_text = archive.extractfile('package/LICENSE').read()
    if name == 'memory-chunk-store':
        # Adapt the CommonJS export and use the browser-native microtask scheduler.
        code = code.replace(b'module.exports = Storage', b'export default Storage')
        code = code.replace(b"const queueMicrotask = require('queue-microtask')", b'')
    (OUT / filename).write_bytes(code)
    (OUT / (name + '.LICENSE.txt')).write_bytes(license_text)


bundle('webtorrent', '3.0.21', '0d4457087237cd9fed0bd5b6db9c0b85e91b4fe037d4c5b007f4066bee595950',
       'dist/webtorrent.min.js', 'webtorrent.js')
bundle('memory-chunk-store', '1.3.5', 'f64c68e0736c546929211a6f8ac03175a58abadad68528cb9dac96236885e93c',
       'index.js', 'memory.js')
bundle('jsqr', '1.4.0', 'b5299b37917a1fe7a8cab9dd5cc6b8accf82663add80abe5bf7761a921cc6602',
       'dist/jsQR.js', 'jsqr.js')

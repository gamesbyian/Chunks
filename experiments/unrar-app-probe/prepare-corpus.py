"""Populate only the disposable instrumentation assets from the pinned upstream checkout."""
import hashlib
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from rar_unrar_corpus import SETS


def stage(upstream, directory):
    notice = (upstream / "LICENSE").read_bytes()
    if hashlib.sha256(notice).hexdigest() != "44defaa4d449e7837e6c2bc692751c5dfd438baa3677b9e25a9a41092d2aa9a8":
        raise ValueError("Unexpected rarfile notice")
    assets = {"rarfile-LICENSE.txt": notice}
    for group in ("legacy4", "modern4", "modern5"):
        for name, size, pin in SETS[group]:
            data = (upstream / "test/files" / name).read_bytes()
            if len(data) != size or hashlib.sha1(f"blob {size}\0".encode("ascii") + data).hexdigest() != pin:
                raise ValueError(f"Unexpected volume identity for {name}")
            assets[name] = data
    directory.mkdir()
    for name, data in assets.items():
        (directory / name).write_bytes(data)


if __name__ == "__main__":
    stage(ROOT / "upstream-rarfile-fixtures", ROOT / "app/src/androidTest/assets/rar-worker-corpus")

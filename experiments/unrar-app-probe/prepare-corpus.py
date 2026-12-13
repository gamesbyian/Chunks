"""Populate only the disposable instrumentation assets from the pinned upstream checkout."""
import binascii
import hashlib
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from rar_unrar_corpus import SETS


# Single-volume reader checks and manual RAR5 password journeys.
ENCRYPTED = (
    ("rar3-comment-hpsw.rar", 484, "37210ad622d6e4530340a232143344bf722733a9"),
    ("rar3-comment-psw.rar", 332, "dd1beabf48e5981759fe94cae31ed5261447b02a"),
    ("rar5-hpsw.rar", 2590, "ed6d2f1b4bfb7555897312f8687b6026bb2ed432"),
    ("rar5-psw-blake.rar", 2472, "4a3300819e58c95c16d043c4ec1a36ff80ff59fa"),
    ("rar5-psw.rar", 2403, "f01e63aac6e3f899cf30c505fcf50bef46e44154"),
)


def libarchive_cases(checkout):
    def pinned(data, expected):
        if hashlib.sha256(data).hexdigest() != expected:
            raise ValueError("Unexpected libarchive fixture or notice")
        return data

    folder = checkout / "libarchive/test"
    notice = pinned((checkout / "COPYING").read_bytes(),
                    "30e556b3959e3985d66efefec5eaac51d4995053caa1d3cffe6eb916f146f229")
    reference = pinned((folder / "test_read_format_rar_encryption.c").read_bytes(),
                       "69d35e0ca520fe7c70acf0942d4b054710633ddadffbe443dc249a0e48a46c0f")
    assets = {"libarchive-LICENSE.txt": notice + b"\n" + reference.split(b"#include", 1)[0]}
    for name, sha in (
        ("rar4_encrypted.rar", "c30dc6d10e59aaab1c863afa469d188c644a22d67d6e50ac7ca887e520f5fc8b"),
        ("rar4_solid_encrypted_filenames.rar", "867341376d5b9a922ec3283c8111821b0435e4cbc493efde8b5083ae3b5ed340"),
    ):
        lines = (folder / ("test_read_format_" + name + ".uu")).read_bytes().splitlines()
        assets[name] = pinned(b"".join(binascii.a2b_uu(line) for line in lines[1:-1]), sha)
    return assets


def stage(upstream, directory, libarchive):
    notice = (upstream / "LICENSE").read_bytes()
    if hashlib.sha256(notice).hexdigest() != "44defaa4d449e7837e6c2bc692751c5dfd438baa3677b9e25a9a41092d2aa9a8":
        raise ValueError("Unexpected rarfile notice")
    assets = {"rarfile-LICENSE.txt": notice}
    for group in (SETS["legacy4"], SETS["modern4"], SETS["modern5"], ENCRYPTED):
        for name, size, pin in group:
            data = (upstream / "test/files" / name).read_bytes()
            if len(data) != size or hashlib.sha1(f"blob {size}\0".encode("ascii") + data).hexdigest() != pin:
                raise ValueError(f"Unexpected volume identity for {name}")
            assets[name] = data
    assets.update(libarchive_cases(libarchive))
    directory.mkdir()
    for name, data in assets.items():
        (directory / name).write_bytes(data)


if __name__ == "__main__":
    stage(ROOT / "upstream-rarfile-fixtures", ROOT / "app/src/androidTest/assets/rar-worker-corpus",
          ROOT / "upstream-libarchive-fixtures")

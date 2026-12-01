#!/usr/bin/env python3
"""Prepare the pinned UnRAR source for descriptor-only decoding."""
import hashlib
from pathlib import Path
import sys

from verify_native_dependency_notices import RAR_NOTICE_SHA256


def patch_source(root: Path) -> None:
    license_bytes = (root / "license.txt").read_bytes()
    if hashlib.sha256(license_bytes).hexdigest() != RAR_NOTICE_SHA256:
        raise ValueError("pinned UnRAR license changed")
    license_text = license_bytes.decode("ascii")
    start = license_text.index("UnRAR source code may be used")
    end = license_text.index("\n\n", start)
    terms = "\n".join("// " + line.strip() for line in license_text[start:end].splitlines())

    path = root / "file.cpp"
    source = path.read_bytes()
    original = b"  int handle=open(NameA.c_str(),flags);"
    if source.count(original) != 1:
        raise ValueError("pinned File::Open boundary changed")
    replacement = (
        b"  extern int chunks_probe_open(const char *,int);\n"
        b"  int handle=chunks_probe_open(NameA.c_str(),flags);"
    )
    path.write_bytes(terms.encode("ascii") + b"\n\n" + source.replace(original, replacement))


if __name__ == "__main__":
    patch_source(Path(sys.argv[1]))

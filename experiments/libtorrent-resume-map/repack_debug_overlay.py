#!/usr/bin/env python3
"""Replace exactly the two JNI entries in a disposable unsigned APK copy."""

from pathlib import Path
from copy import copy
import re
import sys
from zipfile import ZipFile


stock, overlay, output = map(Path, sys.argv[1:])
libraries = {f"lib/{abi}/libtorrent4j.so" for abi in ("arm64-v8a", "x86_64")}
signature = re.compile(r"META-INF/(?:MANIFEST\.MF|[^/]+\.(?:RSA|DSA|EC|SF))", re.IGNORECASE)

with ZipFile(stock) as source:
    names = source.namelist()
    if len(names) != len(set(names)) or not libraries <= set(names):
        raise SystemExit("Ambiguous APK members or missing stock JNI")
    copied = {name for name in names if not signature.fullmatch(name)}
    with ZipFile(output, "x") as target:
        for member in source.infolist():
            name = member.filename
            if name in copied:
                data = (overlay / name).read_bytes() if name in libraries else source.read(member)
                # ZipFile assigns the destination header offset on the ZipInfo.
                # Keep the source central-directory entry for readback below.
                target.writestr(copy(member), data)

    with ZipFile(output) as target:
        if set(target.namelist()) != copied:
            raise SystemExit("Unexpected overlay APK member roster")
        for name in copied:
            baseline = source.read(name)
            expected = (overlay / name).read_bytes() if name in libraries else baseline
            if target.read(name) != expected or (name in libraries and expected == baseline):
                raise SystemExit("APK entry failed independent substitution readback")

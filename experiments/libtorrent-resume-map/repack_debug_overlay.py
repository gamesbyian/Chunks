#!/usr/bin/env python3
"""Replace exactly the two JNI entries in a disposable unsigned APK copy."""

from contextlib import ExitStack
from copy import copy
from pathlib import Path
from shutil import copyfileobj
import re
import sys
from zipfile import ZipFile


stock, overlay, output = map(Path, sys.argv[1:])
libraries = {f"lib/{abi}/libtorrent4j.so" for abi in ("arm64-v8a", "x86_64")}
block_size = 1024 * 1024
signature = re.compile(r"META-INF/(?:MANIFEST\.MF|[^/]+\.(?:RSA|DSA|EC|SF))", re.IGNORECASE)


def matches_replacement(installed, expected, original=None):
    distinct = original is None
    while True:
        chunk = expected.read(block_size)
        if installed.read(block_size) != chunk:
            return False
        if original is not None and original.read(block_size) != chunk:
            distinct = True
        if not chunk:
            return distinct


with ZipFile(stock) as source:
    names = source.namelist()
    if len(names) != len(set(names)) or not libraries <= set(names):
        raise SystemExit("Ambiguous APK members or missing stock JNI")
    copied = {name for name in names if not signature.fullmatch(name)}
    with ZipFile(output, "x") as target:
        for member in source.infolist():
            name = member.filename
            if name not in copied:
                continue
            # ZipFile assigns a new header offset. Retain the original entry for independent readback.
            entry = copy(member)
            with ExitStack() as stack:
                if name in libraries:
                    path = overlay / name
                    data = stack.enter_context(path.open("rb"))
                    entry.file_size = path.stat().st_size
                else:
                    data = stack.enter_context(source.open(member))
                destination = stack.enter_context(target.open(entry, "w"))
                copyfileobj(data, destination, block_size)

    with ZipFile(output) as target:
        if set(target.namelist()) != copied:
            raise SystemExit("Unexpected overlay APK member roster")
        for name in copied:
            with ExitStack() as stack:
                installed = stack.enter_context(target.open(name))
                if name in libraries:
                    expected = stack.enter_context((overlay / name).open("rb"))
                    original = stack.enter_context(source.open(name))
                else:
                    expected = stack.enter_context(source.open(name))
                    original = None
                if not matches_replacement(installed, expected, original):
                    raise SystemExit("APK entry failed independent substitution readback")

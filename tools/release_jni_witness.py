#!/usr/bin/env python3
"""Static JNI/R8 compatibility witness for a release-shrunk Chunks APK (A2611-09).

The SWIG-generated libtorrent4j native library looks Java classes up by exact name. This
checks, without an emulator, that every `org/libtorrent4j/...` class name that the packaged
native libraries mention survives R8 *unrenamed and unremoved*, using the R8 outputs of the
same build (mapping.txt and usage.txt), and that the expected ABIs are packaged. It is a
necessary offline witness, not a substitute for the installed smoke on the same APK.

Usage: release_jni_witness.py APK MAPPING USAGE [--abis arm64-v8a,x86_64]
Exit 0 only when every referenced class is retained and every expected ABI is present.
"""
from __future__ import annotations

import argparse
import re
import sys
import zipfile

CLASS_RE = re.compile(rb"org/libtorrent4j/[A-Za-z0-9_/$]+")
SYMBOL_RE = re.compile(rb"Java_org_libtorrent4j_[A-Za-z0-9_]+")


def unmangle(symbol: str) -> str:
    """JNI short-name symbol -> dotted `package.Class.method` (underscore escapes: _1 = _, _3 = [)."""
    body = symbol[len("Java_"):]
    out, i = [], 0
    while i < len(body):
        if body[i] == "_" and i + 1 < len(body) and body[i + 1] in "123":
            out.append({"1": "_", "2": ";", "3": "["}[body[i + 1]])
            i += 2
        elif body[i] == "_":
            out.append(".")
            i += 1
        else:
            out.append(body[i])
            i += 1
    return "".join(out)


def native_class_references(
    apk: zipfile.ZipFile, abis: list[str], known: set[str]
) -> tuple[dict[str, set[str]], list[str], list[str]]:
    """Collect JNI references and unresolved exported symbols in one read per library."""
    refs: dict[str, set[str]] = {}
    missing: list[str] = []
    symbols: set[bytes] = set()
    names = apk.namelist()
    for abi in abis:
        libs = [name for name in names if name.startswith(f"lib/{abi}/") and name.endswith(".so")]
        if not libs:
            missing.append(abi)
        for lib in libs:
            native = apk.read(lib)
            for match in CLASS_RE.finditer(native):
                refs.setdefault(match[0].decode("ascii").replace("/", "."), set()).add(lib)
            symbols.update(match[0] for match in SYMBOL_RE.finditer(native))

    unresolved: list[str] = []
    for symbol in symbols:
        dotted = unmangle(symbol.decode("ascii"))
        owner = dotted.rpartition(".")[0]
        while owner and owner not in known:
            owner = owner.rpartition(".")[0]
        if owner:
            refs.setdefault(owner, set())
        else:
            unresolved.append(dotted)
    return refs, missing, sorted(set(unresolved))


def mapping_classes(text: str) -> dict[str, str]:
    """Original class name -> obfuscated class name, from R8's mapping.txt."""
    result: dict[str, str] = {}
    for line in text.splitlines():
        if line.startswith((" ", "#")) or " -> " not in line or not line.endswith(":"):
            continue
        original, renamed = line[:-1].split(" -> ", 1)
        result[original.strip()] = renamed.strip()
    return result


def removed_classes(text: str) -> set[str]:
    """Classes R8 removed entirely (usage.txt lists them as unindented names)."""
    return {line.strip() for line in text.splitlines() if line and not line.startswith((" ", "\t", "#"))}


def check(apk_path: str, mapping_text: str, usage_text: str, abis: list[str]) -> tuple[int, list[str]]:
    """Return (referenced native class count, problems); problems empty means compatible."""
    mapped = mapping_classes(mapping_text)
    with zipfile.ZipFile(apk_path) as apk:
        refs, missing, unresolved = native_class_references(apk, abis, set(mapped))
    problems_extra = [f"JNI symbol owner not in mapping: {u}" for u in unresolved]
    removed = removed_classes(usage_text)
    problems: list[str] = []
    if missing:
        problems.append(f"missing ABI libraries: {missing}")
    if not refs:
        problems.append("no org/libtorrent4j class references found in the native libraries")
    for name in sorted(refs):
        # Nested class references appear with `$`; the mapping uses the same binary name.
        if name in removed:
            problems.append(f"REMOVED by R8: {name}")
        elif name in mapped and mapped[name] != name:
            problems.append(f"RENAMED by R8: {name} -> {mapped[name]}")
        elif name not in mapped:
            problems.append(f"not present in mapping (absent from the dex): {name}")
    return len(refs), problems + problems_extra


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("apk")
    parser.add_argument("mapping")
    parser.add_argument("usage")
    parser.add_argument("--abis", default="arm64-v8a,x86_64")
    args = parser.parse_args()
    abis = [a for a in args.abis.split(",") if a]
    count, problems = check(args.apk, open(args.mapping, encoding="utf-8").read(),
                            open(args.usage, encoding="utf-8").read(), abis)
    print(f"CHUNKS_JNI_WITNESS: native_classes={count} abis={abis} problems={len(problems)}")
    for problem in problems:
        print("  " + problem)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())

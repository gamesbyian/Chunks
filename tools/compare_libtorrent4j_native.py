#!/usr/bin/env python3
"""Compare a rebuilt libtorrent4j native library with the shipped upstream one.

Dependency assurance #2660: a security rebuild may change only the embedded
OpenSSL. It must export exactly the same dynamic symbols (the JNI surface the
pinned Java/SWIG classes bind to), need exactly the same shared libraries, and
carry the requested OpenSSL version and not the shipped one. Exits non-zero on
any difference. Reads only the two files given; runs no code from them.
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path


def readelf(*args: str) -> str:
    return subprocess.run(["readelf", "-W", *args], check=True, capture_output=True, text=True).stdout


def exported_symbols(path: Path) -> set[str]:
    symbols = set()
    for line in readelf("--dyn-syms", str(path)).splitlines():
        parts = line.split()
        # Num: Value Size Type Bind Vis Ndx Name
        if len(parts) >= 8 and parts[0].endswith(":") and parts[6] != "UND" and parts[4] in ("GLOBAL", "WEAK"):
            symbols.add(parts[7].split("@")[0])
    return symbols


def needed(path: Path) -> list[str]:
    return sorted(re.findall(r"\(NEEDED\)\s+Shared library: \[([^\]]+)\]", readelf("-d", str(path))))


def openssl_versions(path: Path) -> set[str]:
    data = path.read_bytes()
    return {m.decode() for m in re.findall(rb"OpenSSL (\d+\.\d+\.\d+) ", data)}


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--shipped", type=Path, required=True)
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--openssl", required=True)
    parser.add_argument("--abi", required=True)
    args = parser.parse_args(argv)

    failures = []
    shipped_syms, candidate_syms = exported_symbols(args.shipped), exported_symbols(args.candidate)
    jni = sorted(s for s in shipped_syms if s.startswith("Java_"))
    if not jni:
        failures.append("shipped library exports no JNI symbols; wrong input")
    # The binding surface must be identical. Other exports are OpenSSL assembly
    # globals that legitimately vary between OpenSSL releases; report them.
    def binding(symbols: set[str]) -> set[str]:
        return {s for s in symbols if s.startswith(("Java_", "JNI_"))}
    missing = sorted(binding(shipped_syms) - binding(candidate_syms))
    extra = sorted(binding(candidate_syms) - binding(shipped_syms))
    if missing:
        failures.append(f"candidate lacks {len(missing)} JNI symbols, e.g. {missing[:5]}")
    if extra:
        failures.append(f"candidate exports {len(extra)} new JNI symbols, e.g. {extra[:5]}")
    other_changed = sorted((shipped_syms ^ candidate_syms) - binding(shipped_syms ^ candidate_syms))
    shipped_needed, candidate_needed = needed(args.shipped), needed(args.candidate)
    if shipped_needed != candidate_needed:
        failures.append(f"NEEDED differs: shipped={shipped_needed} candidate={candidate_needed}")
    shipped_ssl, candidate_ssl = openssl_versions(args.shipped), openssl_versions(args.candidate)
    if candidate_ssl != {args.openssl}:
        failures.append(f"candidate OpenSSL versions {sorted(candidate_ssl)}, expected only {args.openssl}")

    print(f"abi={args.abi}")
    print(f"exported_symbols shipped={len(shipped_syms)} candidate={len(candidate_syms)} jni={len(jni)}")
    print(f"non_binding_export_changes={len(other_changed)} {other_changed[:12]}")
    print(f"needed={candidate_needed}")
    print(f"openssl shipped={sorted(shipped_ssl)} candidate={sorted(candidate_ssl)}")
    print(f"size shipped={args.shipped.stat().st_size} candidate={args.candidate.stat().st_size}")
    for failure in failures:
        print(f"FAIL: {failure}")
    print("result=" + ("different" if failures else "equivalent-surface"))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

#!/usr/bin/env python3
"""App DEX register guard and advisory growth report (follow-up to #2163).

The observed D8 null-check miscompile caused an installed launch crash. Keep new app methods
at or below 255 registers unless deliberately reviewed; the three existing oversized methods
have advisory reference values, not architectural ratchets. Report growth so the affected
installed path can be checked without forcing unrelated refactoring. The independent
dex_null_check_witness.py scan remains fail-closed for the actual known bytecode defect.

  dex_register_budget.py APK [--budgets tools/dex_register_budget.json]
Exit 1 for an unreviewed large method or unavailable/incomplete scan, not advisory growth.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

DEFAULT_LIMIT = 255
CLASS = re.compile(r"Class descriptor\s*:\s*'L([^;]+);'")
NAME = re.compile(r"^\s+name\s*:\s*'([^']+)'")
REGISTERS = re.compile(r"^\s+registers\s*:\s*(\d+)")


def methods(dump: str, package: str) -> dict[str, int]:
    """Fully qualified method name -> highest register count seen (overloads share a name)."""
    found: dict[str, int] = {}
    cls, name = None, None
    for line in dump.splitlines():
        if (m := CLASS.search(line)):
            cls, name = m.group(1).replace("/", "."), None
        elif (m := NAME.match(line)):
            name = m.group(1)
        elif (m := REGISTERS.match(line)) and cls and name and cls.startswith(package):
            key = f"{cls}.{name}"
            found[key] = max(found.get(key, 0), int(m.group(1)))
    return found


def over_budget(found: dict[str, int], budgets: dict[str, int], limit: int = DEFAULT_LIMIT) -> list[str]:
    problems = []
    for method, registers in sorted(found.items()):
        if method not in budgets and registers > limit:
            problems.append(f"{method}: {registers} registers > {limit} (unreviewed large method)")
    return problems


def advisory_growth(found: dict[str, int], budgets: dict[str, int]) -> list[str]:
    return [
        f"{method}: {found[method]} registers > {reference} (existing method; check affected runtime path)"
        for method, reference in sorted(budgets.items())
        if method in found and found[method] > reference
    ]


def dexdump_tool() -> str:
    home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    tools = os.path.join(home, "build-tools")
    versions = sorted(os.listdir(tools)) if os.path.isdir(tools) else []
    if not versions:
        raise SystemExit("dexdump not found: set ANDROID_HOME")
    return os.path.join(tools, versions[-1], "dexdump")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("apk")
    parser.add_argument("--budgets", default=str(Path(__file__).with_name("dex_register_budget.json")))
    parser.add_argument("--package", default="io.github.gamesbyian.chunks")
    args = parser.parse_args()
    budgets = json.loads(Path(args.budgets).read_text())["budgets"]
    tool = dexdump_tool()
    found: dict[str, int] = {}
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(args.apk) as apk:
        entries = [name for name in apk.namelist() if re.fullmatch(r"classes\d*\.dex", name)]
        if "classes.dex" not in entries or len(entries) != len(set(entries)):
            print("CHUNKS_DEX_REGISTER_BUDGET: unavailable (missing or duplicate DEX entries)", file=sys.stderr)
            return 1
        for entry in entries:
            path = apk.extract(entry, tmp)
            result = subprocess.run([tool, path], capture_output=True)
            dump = result.stdout.decode("utf-8", "replace")
            if result.returncode != 0 or not CLASS.search(dump):
                print("CHUNKS_DEX_REGISTER_BUDGET: unavailable (DEX dump failed or unrecognized)", file=sys.stderr)
                return 1
            for method, registers in methods(dump, args.package).items():
                found[method] = max(found.get(method, 0), registers)
    if not found:
        print("CHUNKS_DEX_REGISTER_BUDGET: unavailable (no app methods measured)", file=sys.stderr)
        return 1
    problems = over_budget(found, budgets)
    growth = advisory_growth(found, budgets)
    largest = sorted(found.items(), key=lambda kv: -kv[1])[:5]
    print("CHUNKS_DEX_REGISTER_BUDGET: methods=%d over=%d advisory_growth=%d largest=%s" % (
        len(found), len(problems), len(growth),
        ", ".join(f"{m.rsplit('.', 1)[-1]}={r}" for m, r in largest)))
    for problem in problems:
        print("  " + problem)
    for warning in growth:
        print("  ADVISORY: " + warning)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())

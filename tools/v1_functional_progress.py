#!/usr/bin/env python3
"""Compute functional coverage from the canonical 224-gate register; no network or CI."""
from __future__ import annotations

import argparse
from fractions import Fraction
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
REGISTER = "docs/audits/V1-COMPLETION-REGISTER.md"
LEGACY_REGISTER = "docs/audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md"
START = "<!-- v1-functional-score:start -->"
END = "<!-- v1-functional-score:end -->"
EXPECTED = {f"O{i:03d}" for i in range(1, 226) if i != 3}
EXCLUDED = {"O123", "O124", "O125", "O126", "O127", "O192", "O193",
            "O200", "O201", "O225"}


def read_register(ref: str | None) -> str:
    if ref is None:
        return (ROOT / REGISTER).read_text(encoding="utf-8")
    for path in (REGISTER, LEGACY_REGISTER):
        result = subprocess.run(["git", "show", f"{ref}:{path}"], cwd=ROOT,
                                text=True, encoding="utf-8", capture_output=True)
        if result.returncode == 0 and START in result.stdout:
            return result.stdout
    raise ValueError(f"No functional register at {ref}")


def parse_register(document: str) -> dict[str, tuple[int, int, str]]:
    if document.count(START) != 1 or document.count(END) != 1:
        raise ValueError("expected one canonical functional-score table")
    start = document.index(START) + len(START)
    end = document.index(END)
    if end <= start:
        raise ValueError("score markers out of order")
    result = {}
    for line in document[start:end].splitlines():
        if not line.startswith("| `O"):
            continue
        cols = [col.strip() for col in line.strip("|").split("|")]
        if len(cols) != 5:
            raise ValueError(f"invalid functional-score row: {line[:100]}")
        gate, points, basis, reason, evidence = cols
        gate = gate.strip("`")
        if gate in result or gate not in EXPECTED:
            raise ValueError(f"duplicate or invalid gate {gate}")
        if not re.fullmatch(r"\d+/\d+", points) or not reason or not evidence:
            raise ValueError(f"missing score/rationale/evidence for {gate}")
        earned, possible = map(int, points.split("/"))
        if gate in EXCLUDED:
            if (earned, possible, basis) != (0, 0, "assurance"):
                raise ValueError(f"{gate}: assurance-only exclusion changed")
        elif basis == "rubric":
            if possible != 4 or not 0 <= earned <= 4:
                raise ValueError(f"{gate}: invalid rubric points")
        elif basis.startswith("units: "):
            units = basis.removeprefix("units: ").split("; ")
            parsed = [re.fullmatch(r"(.+) ([0-4])/4", unit) for unit in units]
            if not all(parsed):
                raise ValueError(f"{gate}: invalid unit syntax")
            names = [match.group(1) for match in parsed]
            if len(names) != len(set(names)):
                raise ValueError(f"{gate}: duplicate named unit")
            if (earned, possible) != (sum(int(match.group(2)) for match in parsed),
                                      len(units) * 4):
                raise ValueError(f"{gate}: named units do not match earned/possible")
        else:
            raise ValueError(f"{gate}: missing scoring method")
        result[gate] = (earned, possible, basis)
    if set(result) != EXPECTED:
        raise ValueError(f"missing gate IDs: {sorted(EXPECTED - set(result))}")
    return result


def coverage(rows: dict[str, tuple[int, int, str]]) -> tuple[Fraction, int]:
    eligible = [Fraction(e, p) for e, p, _ in rows.values() if p]
    if len(eligible) != len(EXPECTED - EXCLUDED):
        raise ValueError("functional denominator changed")
    return sum(eligible, Fraction(0)), len(eligible)


def scope(basis: str) -> str:
    """Ignore points, not named units, when comparing score versions."""
    return re.sub(r" [0-4]/4(?=; |$)", "", basis)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ref", help="score the register at a Git ref instead of the working tree")
    parser.add_argument("--compare", help="show gate-score deltas from an earlier Git ref")
    args = parser.parse_args()
    rows = parse_register(read_register(args.ref))
    score, count = coverage(rows)
    full = sum(p > 0 and e == p for e, p, _ in rows.values())
    partial = sum(0 < e < p for e, p, _ in rows.values())
    zero = sum(p > 0 and e == 0 for e, p, _ in rows.values())
    percent = score * 100 / count
    print(f"Functional completion: {float(percent):.1f}% (provisional source-based assessment)")
    print(f"Earned: {float(score):.6f}/{count} equally weighted functional gates")
    print(f"Full credit: {full}; partial: {partial}; zero: {zero}; assurance-only: {len(EXCLUDED)}")
    if args.compare:
        previous = parse_register(read_register(args.compare))
        old_score, old_count = coverage(previous)
        print(f"Change: {float(percent - old_score * 100 / old_count):+.2f} percentage points")
        changes = 0
        for gate in sorted(rows):
            before, after = previous[gate], rows[gate]
            if scope(before[2]) != scope(after[2]) or before[1] != after[1]:
                print(f"{gate}: scoring scope changed; verify documented decision/correction")
            if before[:2] != after[:2] or scope(before[2]) != scope(after[2]):
                changes += 1
                print(f"{gate}: {before[0]}/{before[1]} -> {after[0]}/{after[1]}")
        print(f"Changed gate records: {changes}")
    print("Not release readiness, accepted gate count, or an estimate of engineering hours.")


if __name__ == "__main__":
    main()

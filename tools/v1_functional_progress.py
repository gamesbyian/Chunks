#!/usr/bin/env python3
"""Compute current and historical functional coverage from the canonical register; no network or CI."""
from __future__ import annotations

import argparse
from fractions import Fraction
from decimal import Decimal, ROUND_HALF_UP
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


EXP_START = "<!-- expanded-functional-score:start -->"
EXP_END = "<!-- expanded-functional-score:end -->"
# E1 historical fixed scope; E2 adds one owner-authorized distinct outcome.
EXP_EXPECTED_E1 = {
    "FI01a", "FI01b", "FI02a", "FI02b", "FI03a", "FI03b", "FI03c", "FI03d", "FI04a", "FI05a", "FI06a", "FI06b", "FI06c", "FI07a", "FI07b", "FI08a", "FI08b", "FI09a", "FI10a", "FI10b", "FI11a", "FI11b", "FI12a", "FI12b", "FI13a", "FI14a", "FI15a", "FI15b", "FI16a", "FI16b", "FI16c", "FI17a", "FI17b", "FI17c", "FI18a", "LP1", "LP2", "LP3", "LP4", "LP5", "LP6", "LP7", "AY1", "AY2", "AY3", "AY3a", "AY3b", "AY3c", "AY4", "AY5", "AY6", "AY7", "UX01", "UX02", "UX03", "UX04", "UX05", "UX06", "UX07", "UX08", "UX09", "UX10", "UX11", "UX12"
}
EXP_EXCLUDED = {"FI09a", "FI17b", "FI17c", "FI18a"}
EXP_EXPECTED_E2 = EXP_EXPECTED_E1 | {"NU01"}
EXP_SCOPE_PREFIX = "<!-- expanded-functional-scope:"
EXP_SCOPE_E2 = "<!-- expanded-functional-scope:E2 -->"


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


def parse_expansion(document: str) -> dict[str, tuple[int, int, str, str]]:
    """Historical refs predate E1; E1 tables are unmarked, E2 is explicit."""
    if EXP_START not in document and EXP_END not in document:
        if EXP_SCOPE_PREFIX in document:
            raise ValueError("expansion scope marker without table")
        return {}
    if EXP_SCOPE_PREFIX in document and (document.count(EXP_SCOPE_PREFIX) != 1 or document.count(EXP_SCOPE_E2) != 1):
        raise ValueError("invalid expansion scope marker")
    expected = EXP_EXPECTED_E2 if EXP_SCOPE_E2 in document else EXP_EXPECTED_E1
    if document.count(EXP_START) != 1 or document.count(EXP_END) != 1:
        raise ValueError("expected one canonical expansion-score table")
    start = document.index(EXP_START) + len(EXP_START)
    end = document.index(EXP_END)
    if end <= start:
        raise ValueError("expansion score markers out of order")
    result = {}
    for line in document[start:end].splitlines():
        if not line.startswith("| `"):
            continue
        cols = [col.strip() for col in line.strip("|").split("|")]
        if len(cols) != 7:
            raise ValueError(f"invalid expansion-score row: {line[:100]}")
        gate, group, points, acceptance, outcome, reason, evidence = cols
        gate = gate.strip("`")
        if gate in result or gate not in expected:
            raise ValueError(f"duplicate or invalid expansion outcome {gate}")
        if group not in {"FI", "LP", "AY", "UX", "NU"} or not gate.startswith(group):
            raise ValueError(f"{gate}: invalid group")
        if not re.fullmatch(r"\d+/\d+", points) or not outcome or not reason or not evidence:
            raise ValueError(f"{gate}: missing score/outcome/rationale/evidence")
        earned, possible = map(int, points.split("/"))
        if gate in EXP_EXCLUDED:
            if (earned, possible) != (0, 0) or acceptance not in {"deferred", "ongoing"}:
                raise ValueError(f"{gate}: excluded scope changed")
        elif possible != 4 or not 0 <= earned <= 4 or acceptance not in {"open", "accepted"}:
            raise ValueError(f"{gate}: invalid expansion points or acceptance")
        elif acceptance == "accepted" and earned != possible:
            raise ValueError(f"{gate}: acceptance requires full functional credit")
        result[gate] = (earned, possible, group, acceptance)
    if set(result) != expected:
        raise ValueError(f"missing expansion IDs: {sorted(expected - set(result))}")
    return result


def expanded_coverage(rows: dict[str, tuple[int, int, str, str]]) -> tuple[Fraction, int]:
    eligible = [Fraction(e, p) for e, p, _, _ in rows.values() if p]
    return sum(eligible, Fraction(0)), len(eligible)


def percent_text(score: Fraction, count: int) -> str:
    if not count:
        return "n/a"
    value = score * 100 / count
    decimal = Decimal(value.numerator) / Decimal(value.denominator)
    return f"{decimal.quantize(Decimal('0.1'), rounding=ROUND_HALF_UP)}%"


def show_expansion(rows: dict[str, tuple[int, int, str, str]], old_score: Fraction, old_count: int) -> None:
    score, count = expanded_coverage(rows)
    scope_name = "E2" if "NU01" in rows else "E1"
    print(f"Current product functional completion (scope {scope_name}): {percent_text(old_score + score, old_count + count)}")
    print(f"Current earned: {float(old_score + score):.6f}/{old_count + count} functional/decision outcomes")
    print(f"All added outcomes: {percent_text(score, count)} ({float(score):.6f}/{count})")
    for group in ("FI", "LP", "AY", "UX", "NU"):
        if not any(row[2] == group for row in rows.values()):
            continue
        sub = {key: row for key, row in rows.items() if row[2] == group}
        earned, possible = expanded_coverage(sub)
        full = sum(p > 0 and e == p for e, p, _, _ in sub.values())
        partial = sum(0 < e < p for e, p, _, _ in sub.values())
        zero = sum(p > 0 and e == 0 for e, p, _, _ in sub.values())
        print(f"{group}: {percent_text(earned, possible)} ({float(earned):.6f}/{possible}; full {full}, partial {partial}, zero {zero})")
    accepted = sum(a == "accepted" for _, _, _, a in rows.values())
    excluded = sum(not p for _, p, _, _ in rows.values())
    print(f"Added acceptance: {accepted}/{count} fully accepted; {count - accepted} open; {excluded} future/ongoing exclusions")
    print("Original assurance: ten separate gates; see current register and RELEASE-ACCEPTANCE.md.")


def compare_expansion(current: dict[str, tuple[int, int, str, str]], previous: dict[str, tuple[int, int, str, str]]) -> None:
    if not current and not previous:
        return
    now = {k for k, (_, p, _, _) in current.items() if p}
    before = {k for k, (_, p, _, _) in previous.items() if p}
    common = now & before
    delta = sum((Fraction(current[k][0], current[k][1]) - Fraction(previous[k][0], previous[k][1]) for k in common), Fraction(0))
    if now != before:
        print(f"Expansion scope changed: {len(now - before)} added, {len(before - now)} removed; not development progress")
        print(f"Common added-scope earned delta: {float(delta):+.6f}/{len(common)} outcomes")
    else:
        print(f"Added-scope change: {float(delta * 100 / len(common)):+.2f} percentage points" if common else "Added-scope change: n/a")
    for key in sorted(set(current) | set(previous)):
        a, b = previous.get(key), current.get(key)
        if a != b:
            print(f"{key}: {a if a is not None else 'out of prior scope'} -> {b if b is not None else 'out of current scope'}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ref", help="score the register at a Git ref instead of the working tree")
    parser.add_argument("--compare", help="show gate-score deltas from an earlier Git ref")
    args = parser.parse_args()
    document = read_register(args.ref)
    rows = parse_register(document)
    expansion = parse_expansion(document)
    if args.ref is None and set(expansion) != EXP_EXPECTED_E2:
        raise ValueError("current register lacks the approved E2 scope")
    score, count = coverage(rows)
    full = sum(p > 0 and e == p for e, p, _ in rows.values())
    partial = sum(0 < e < p for e, p, _ in rows.values())
    zero = sum(p > 0 and e == 0 for e, p, _ in rows.values())
    percent = score * 100 / count
    if expansion:
        show_expansion(expansion, score, count)
        print("Historical fixed projection (does not measure expanded scope):")
    else:
        print("Historical scope only; expanded outcomes were not yet recorded at this ref.")
    print(f"Functional completion: {float(percent):.1f}% (provisional source-based assessment)")
    print(f"Earned: {float(score):.6f}/{count} equally weighted functional gates")
    print(f"Full credit: {full}; partial: {partial}; zero: {zero}; assurance-only: {len(EXCLUDED)}")
    if args.compare:
        prior_doc = read_register(args.compare)
        previous = parse_register(prior_doc)
        prior_expansion = parse_expansion(prior_doc)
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
        compare_expansion(expansion, prior_expansion)
        if expansion and prior_expansion:
            expanded_score, expanded_count = expanded_coverage(expansion)
            prior_score, prior_count = expanded_coverage(prior_expansion)
            current_ids = {k for k, (_, p, _, _) in expansion.items() if p}
            prior_ids = {k for k, (_, p, _, _) in prior_expansion.items() if p}
            if current_ids == prior_ids and expanded_count == prior_count:
                print(f"Current product change: {float((score + expanded_score - old_score - prior_score) * 100 / (count + expanded_count)):+.2f} percentage points")
            else:
                print("No overall percentage-point comparison across scope revisions; original projection remains comparable.")
        elif bool(expansion) != bool(prior_expansion):
            print("No overall percentage-point comparison across scope revisions; original projection remains comparable.")
    print("Not release readiness, accepted gate count, or an estimate of engineering hours.")


if __name__ == "__main__":
    main()

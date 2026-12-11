#!/usr/bin/env python3
"""Exact hashed case-inventory comparison for CI partition experiments.

Use only disposable, source-bound JUnit receipts. This compares a full
reference run with candidate partitions, not an independent release gate.
The caller must establish live job/artifact provenance and supply the
expected run/attempt/part metadata from that trusted observation.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

from tools.ci_failure_digest import junit_declared_count_conflicts, junit_structure_problem

MAX_CASES = 100_000
MAX_REPORTS = 20_000
MAX_REPORT_BYTES = 64 * 1024 * 1024
HEX40 = re.compile(r"[0-9a-f]{40}\Z")
HEX64 = re.compile(r"[0-9a-f]{64}\Z")
NUMBER = re.compile(r"[1-9][0-9]{0,19}\Z")
LABEL = re.compile(r"[a-z][a-z0-9-]{0,63}\Z")
FIELDS = {"source_sha", "source_tree", "scope", "profile", "run_id", "attempt",
          "part", "app_sha256", "test_sha256"}
OUTCOMES = {"passed", "skipped", "failed", "error"}


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def validate_origin(origin):
    require(isinstance(origin, dict) and set(origin) == FIELDS, "invalid origin fields")
    for key, regex in (("source_sha", HEX40), ("source_tree", HEX40),
                       ("run_id", NUMBER), ("attempt", NUMBER),
                       ("part", LABEL), ("profile", LABEL)):
        require(isinstance(origin[key], str) and regex.fullmatch(origin[key]),
                "invalid origin identifier")
    require(origin["scope"] in ("jvm-debug", "installed-debug"), "unsupported scope")
    if origin["scope"] == "installed-debug":
        for key in ("app_sha256", "test_sha256"):
            require(isinstance(origin[key], str) and HEX64.fullmatch(origin[key]),
                    "invalid installed APK digest")
    else:
        require(origin["app_sha256"] is None and origin["test_sha256"] is None,
                "JVM receipt cannot claim installed APK identity")


def capture(paths, origin, command_exit):
    validate_origin(origin)
    require(type(command_exit) is int and 0 <= command_exit <= 255, "invalid command status")
    paths = list(paths)
    require(0 < len(paths) <= MAX_REPORTS, "missing or excessive report inventory")
    require(len({Path(p).resolve() for p in paths}) == len(paths), "duplicate report input")
    cases = {}
    for path in paths:
        path = Path(path)
        require(path.is_file() and not path.is_symlink() and
                0 < path.stat().st_size <= MAX_REPORT_BYTES, "invalid report input")
        root = ET.parse(path).getroot()
        require(root.tag in ("testsuite", "testsuites"), "invalid JUnit root")
        require(junit_structure_problem(root) is None and
                not junit_declared_count_conflicts(root), "invalid JUnit structure or counts")
        for case in root.iter("testcase"):
            klass, name = case.get("classname", ""), case.get("name", "")
            require(bool(klass.strip()) and bool(name.strip()), "missing case identity")
            # Same opaque identity encoding as the existing CI receipt.
            # Reject ambiguous delimiter-bearing inputs rather than aliasing.
            require("\\0" not in klass and "\\0" not in name, "ambiguous case identity")
            ident = hashlib.sha256((klass + "\\0" + name).encode("utf-8")).hexdigest()
            require(ident not in cases and len(cases) < MAX_CASES,
                    "duplicate or excessive case inventory")
            outcome = next((state for element, state in (
                ("skipped", "skipped"), ("failure", "failed"), ("error", "error"))
                if case.find(element) is not None), "passed")
            cases[ident] = outcome
    require(bool(cases), "empty case inventory")
    return {"schema": 1, "diagnostic_only": True, "origin": dict(origin),
            "command_exit": command_exit, "case_count": len(cases),
            "cases": dict(sorted(cases.items()))}


def checked_cases(receipt, expected):
    validate_origin(expected)
    require(isinstance(receipt, dict) and set(receipt) ==
            {"schema", "diagnostic_only", "origin", "command_exit", "case_count", "cases"},
            "invalid receipt fields")
    require(type(receipt["schema"]) is int and receipt["schema"] == 1 and
            receipt["diagnostic_only"] is True, "invalid receipt version")
    require(receipt["origin"] == expected, "receipt source/run/attempt/part mismatch")
    require(type(receipt["command_exit"]) is int and receipt["command_exit"] == 0,
            "command not successful")
    cases = receipt["cases"]
    require(isinstance(cases, dict) and 0 < len(cases) <= MAX_CASES and
            type(receipt["case_count"]) is int and receipt["case_count"] == len(cases),
            "incomplete case inventory")
    require(all(isinstance(k, str) and HEX64.fullmatch(k) and
                isinstance(v, str) and v in OUTCOMES for k, v in cases.items()),
            "invalid case identity or outcome")
    require(all(v in ("passed", "skipped") for v in cases.values()) and
            "passed" in cases.values(), "failed or unexecuted partition")
    return cases


def compare(reference, partitions, expectations):
    require(isinstance(expectations, dict) and set(expectations) == {"reference", "partitions"},
            "invalid expected origins")
    origin = expectations["reference"]
    expected_parts = expectations["partitions"]
    require(isinstance(expected_parts, dict) and 2 <= len(expected_parts) <= 32 and
            isinstance(partitions, dict) and partitions.keys() == expected_parts.keys(),
            "missing or unexpected partitions")
    expected_cases = checked_cases(reference, origin)
    require(origin["part"] == "full", "reference must be the complete baseline")
    actual = {}
    for name, expected in expected_parts.items():
        validate_origin(expected)
        require(name == expected["part"] and name != "full", "partition name mismatch")
        # Only partition/run/attempt may differ; the same source, runtime
        # profile and (for installed) exact immutable APK pair are mandatory.
        require(all(expected[k] == origin[k] for k in FIELDS - {"part", "run_id", "attempt"}),
                "reference/partition provenance differs")
        cases = checked_cases(partitions[name], expected)
        require(not (actual.keys() & cases.keys()), "duplicate case across partitions")
        actual.update(cases)
    require(actual.keys() == expected_cases.keys(), "missing or unexpected case identities")
    require(actual == expected_cases, "case outcome or skip identity changed")
    return {"diagnostic_only": True, "inventory_matched": True,
            "cases": len(actual), "executed": sum(v == "passed" for v in actual.values()),
            "skipped": sum(v == "skipped" for v in actual.values()), "partitions": len(partitions)}


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "duplicate JSON field")
        result[key] = value
    return result


def load(path):
    path = Path(path)
    require(path.is_file() and not path.is_symlink() and
            0 < path.stat().st_size <= MAX_REPORT_BYTES, "invalid JSON input")
    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_object)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    c = sub.add_parser("capture")
    c.add_argument("--origin", required=True, type=Path)
    c.add_argument("--command-exit", required=True, type=int)
    c.add_argument("--reports", required=True, type=Path)
    c.add_argument("--output", required=True, type=Path)
    v = sub.add_parser("compare")
    v.add_argument("--expected", required=True, type=Path)
    v.add_argument("--reference", required=True, type=Path)
    v.add_argument("--partition", action="append", required=True, metavar="NAME=JSON")
    try:
        args = parser.parse_args(argv)
        if args.command == "capture":
            receipt = capture(sorted(args.reports.glob("TEST-*.xml")),
                              load(args.origin), args.command_exit)
            # Do not leave an old receipt in place or overwrite it on retry.
            with args.output.open("x", encoding="utf-8") as out:
                json.dump(receipt, out, sort_keys=True)
                out.write("\n")
            print("CHUNKS_PARTITION_INVENTORY: captured_cases=" + str(receipt["case_count"]))
            # A red receipt is useful evidence, not a successful diagnostic.
            checked_cases(receipt, receipt["origin"])
        else:
            parts = {}
            for item in args.partition:
                name, separator, path = item.partition("=")
                require(separator and LABEL.fullmatch(name) and name not in parts,
                        "invalid or duplicate partition argument")
                parts[name] = load(path)
            print("CHUNKS_PARTITION_INVENTORY: " +
                  json.dumps(compare(load(args.reference), parts, load(args.expected)), sort_keys=True))
    except (ValueError, TypeError, KeyError, OSError, ET.ParseError):
        # No raw XML/JSON, filenames, arbitrary identifiers or exception text.
        print("CHUNKS_PARTITION_INVENTORY: rejected invalid or nonmatching evidence", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

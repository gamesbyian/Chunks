#!/usr/bin/env python3
"""Same-run JVM partition measurement. Not a foundation or release gate."""
import argparse
from datetime import datetime
import json
import math
import os
import re
from pathlib import Path
import subprocess
import sys
from xml.etree import ElementTree as ET

from tools.ci_partition_inventory import (
    capture, checked_cases, compare, load, require, validate_origin,
)

PARTS = ("full", "engine", "remaining")
BALANCED_PARTS = ("full", "balanced-1", "balanced-2")
MODES = {"engine": PARTS, "balanced": BALANCED_PARTS}
ARTIFACT_PREFIX = "chunks-jvm-partition-"
STEP = "Execute JVM inventory partition"
PREP_STEP = "Prepare JVM compilation and manifest dependencies"


def origin(part, env, source, tree):
    require(part in set(PARTS) | set(BALANCED_PARTS), "unknown partition")
    require(source == env["GITHUB_SHA"] == env["CHUNKS_SOURCE_SHA"], "wrong checkout")
    receipt = {
        "source_sha": source, "source_tree": tree, "scope": "jvm-debug",
        "profile": "linux-jvm17", "run_id": env["GITHUB_RUN_ID"],
        "attempt": env["GITHUB_RUN_ATTEMPT"], "part": part,
        "app_sha256": None, "test_sha256": None,
    }
    validate_origin(receipt)
    return receipt


def checkout():
    def git(*args):
        return subprocess.check_output(["git", *args], text=True).strip()
    return git("rev-parse", "HEAD"), git("rev-parse", "HEAD^{tree}")


def artifact_name(part, attempt):
    return ARTIFACT_PREFIX + attempt + "-" + part


def timestamp(value):
    require(isinstance(value, str) and value.endswith("Z"), "missing UTC job time")
    return datetime.fromisoformat(value[:-1] + "+00:00").timestamp()


def duration(record):
    start, end = timestamp(record.get("started_at")), timestamp(record.get("completed_at"))
    require(end >= start, "invalid job duration")
    return start, end


def job_measurements(payload, run_id, parts=PARTS):
    require(parts in MODES.values(), "unknown measurement scope")
    require(isinstance(payload, dict) and isinstance(payload.get("jobs"), list), "invalid job inventory")
    jobs = payload["jobs"]
    require(payload.get("total_count") == len(jobs), "incomplete live job inventory")
    measured = {}
    for part in parts:
        selected = [job for job in jobs if job.get("name") == "jvm-partition-" + part]
        require(len(selected) == 1, "missing or duplicate live partition job")
        job = selected[0]
        require(str(job.get("run_id")) == run_id and job.get("status") == "completed" and
                job.get("conclusion") == "success", "partition job not successful")
        start, end = duration(job)
        steps = [step for step in job.get("steps", []) if step.get("name") == STEP]
        require(len(steps) == 1 and steps[0].get("conclusion") == "success", "test step not successful")
        step_start, step_end = duration(steps[0])
        preparations = [step for step in job.get("steps", []) if step.get("name") == PREP_STEP]
        require(len(preparations) == 1 and preparations[0].get("conclusion") == "success",
                "pre-test preparation not successful")
        prep_start, prep_end = duration(preparations[0])
        require(start <= prep_start <= prep_end <= step_start <= step_end <= end,
                "invalid preparation or test step timing")
        measured[part] = {"job_id": job["id"], "start": start, "end": end,
                          "runner_seconds": end - start, "test_step_seconds": step_end - step_start,
                          "dependency_compile_preparation_seconds": prep_end - prep_start}
    require(len({m["job_id"] for m in measured.values()}) == len(parts), "duplicate job identity")
    full = measured["full"]
    pair = [measured[p] for p in parts[1:]]
    return {
        "jobs": {part: {k: v for k, v in m.items() if k not in ("start", "end")}
                 for part, m in measured.items()},
        "full_runner_seconds": full["runner_seconds"],
        "partition_runner_seconds": sum(m["runner_seconds"] for m in pair),
        "partition_wall_from_first_job_start_seconds": max(m["end"] for m in pair) -
                                                      min(m["start"] for m in pair),
        "partition_start_skew_seconds": max(m["start"] for m in pair) -
                                        min(m["start"] for m in pair),
        "reference_precedes_partitions": full["end"] <= min(m["start"] for m in pair),
        "reference_to_partition_first_start_seconds": max(0, min(m["start"] for m in pair) - full["end"]),
        "whole_experiment_wall_from_first_job_start_seconds": max(m["end"] for m in measured.values()) - min(m["start"] for m in measured.values()),
        "queue_before_first_start_measured": False,
        "aggregate_job_cost_included": False,
        "dependency_compile_preparation_measured": True,
        "separate_compile_cost_measured": False,
    }


def compare_campaign(directory, payload, env, source, tree, mode="engine"):
    require(mode in MODES, "unknown comparison mode")
    parts = MODES[mode]
    expected = {part: origin(part, env, source, tree) for part in parts}
    attempt = expected["full"]["attempt"]
    names = {artifact_name(part, attempt) for part in parts}
    require(directory.is_dir() and not directory.is_symlink() and
            {p.name for p in directory.iterdir()} == names, "missing, extra or stale artifacts")
    receipts = {}
    for part in parts:
        artifact = directory / artifact_name(part, attempt)
        require(artifact.is_dir() and not artifact.is_symlink() and
                {p.name for p in artifact.iterdir()} == {"inventory.json"}, "invalid artifact contents")
        receipts[part] = load(artifact / "inventory.json")
    result = compare(receipts["full"], {p: receipts[p] for p in parts[1:]},
                     {"reference": expected["full"], "partitions": {p: expected[p] for p in parts[1:]}})
    return {"inventory": result, "source_sha": source, "source_tree": tree,
            "run_id": expected["full"]["run_id"], "attempt": attempt,
            "mode": mode, "measurement": job_measurements(payload, expected["full"]["run_id"], parts)}


CLASS_NAME = re.compile(r"[A-Za-z_][A-Za-z0-9_.$]{0,159}\Z")
TIMING_FIELDS = {"class", "cases", "executed", "failed", "skipped",
                 "valid_durations", "summed_case_seconds"}


def balance_plan(digest, reference, expected, partition_count):
    """Propose whole-class bins using measured summed case time, never a gate.

    Inputs must come from the same successful full reference job, whose live
    origin is supplied separately. Counts corroborate the timing inventory;
    only a subsequent actual full/partition identity comparison proves parity.
    """
    require(type(partition_count) is int and 2 <= partition_count <= 4,
            "unsupported advisory partition count")
    cases = checked_cases(reference, expected)
    require(expected["scope"] == "jvm-debug" and expected["part"] == "full" and
            expected["profile"] == "linux-jvm17", "not a full JVM reference")
    require(isinstance(digest, dict) and digest.get("schema_version") == 1 and
            digest.get("source_sha") == expected["source_sha"] and
            digest.get("run_id") == expected["run_id"] and
            digest.get("run_attempt") == expected["attempt"] and
            digest.get("suite") == "android-jvm" and
            digest.get("reported_job_status") == "success" and
            digest.get("evidence_executed") is True and digest.get("phase") == "none" and
            digest.get("invalid_reports") == [], "not a successful same-origin timing digest")
    passed = sum(v == "passed" for v in cases.values())
    skipped = len(cases) - passed
    junit = digest["junit"]
    require(junit["tests"] == len(cases) and junit["executed"] == passed and
            junit["skipped"] == skipped and junit["failed"] == 0 and
            digest["test_identity_count"] == len(cases),
            "reference and timing counts disagree")
    timing = digest["timing"]
    require(timing.get("class_inventory_complete") is True and
            timing.get("class_inventory_truncated") is False and
            timing["valid_case_durations"] == len(cases) and
            timing["invalid_case_durations"] == 0 and timing["missing_case_durations"] == 0,
            "incomplete measured timing inventory")
    rows = timing["class_inventory"]
    require(isinstance(rows, list) and partition_count <= len(rows) <= 10_000,
            "invalid class inventory size")
    names = set()
    measured = []
    total_cases = total_passed = total_skipped = 0
    for row in rows:
        require(isinstance(row, dict) and set(row) == TIMING_FIELDS, "invalid timing row")
        name = row["class"]
        require(isinstance(name, str) and CLASS_NAME.fullmatch(name) is not None and
                name not in names, "invalid or duplicate class")
        names.add(name)
        for key in ("cases", "executed", "failed", "skipped", "valid_durations"):
            require(type(row[key]) is int and 0 <= row[key] <= len(cases), "invalid class counts")
        require(row["cases"] > 0 and row["failed"] == 0 and
                row["cases"] == row["executed"] + row["skipped"] == row["valid_durations"],
                "class counts disagree")
        seconds = row["summed_case_seconds"]
        require(type(seconds) in (int, float) and math.isfinite(seconds) and
                0 <= seconds <= 1_000_000, "invalid class duration")
        measured.append((name, round(seconds * 1000), row["cases"], row["executed"]))
        total_cases += row["cases"]
        total_passed += row["executed"]
        total_skipped += row["skipped"]
    require((total_cases, total_passed, total_skipped) == (len(cases), passed, skipped),
            "class inventory totals disagree")
    require(sum(row[3] > 0 for row in measured) >= partition_count,
            "not enough independently executed class groups")
    # Longest processing time first; class count breaks zero-duration ties.
    # Seed each bin with an executed class so no proposed bin is all skipped.
    ordered = sorted(measured, key=lambda x: (-x[1], -x[2], x[0]))
    bins = [{"part": "balanced-" + str(i + 1), "classes": [],
             "summed_case_ms": 0, "cases": 0, "executed": 0}
            for i in range(partition_count)]
    seeds = [row for row in ordered if row[3] > 0][:partition_count]
    remaining = [row for row in ordered if row[0] not in {seed[0] for seed in seeds}]

    def assign(bucket, row):
        name, duration, count, executed = row
        bucket["classes"].append(name)
        bucket["summed_case_ms"] += duration
        bucket["cases"] += count
        bucket["executed"] += executed

    for bucket, row in zip(bins, seeds):
        assign(bucket, row)
    for row in remaining:
        bucket = min(bins, key=lambda b: (b["summed_case_ms"], b["cases"], b["part"]))
        assign(bucket, row)
    for bucket in bins:
        bucket["classes"].sort()
    return {"schema": 1, "diagnostic_only": True, "origin": dict(expected),
            "algorithm": "whole-class-longest-measured-duration-first",
            "estimated_wall_time": False, "cases": len(cases),
            "classes": len(names), "partitions": bins}


def balanced_selection(plan, digest, reference, expected, part):
    """Derive exact whole-class selectors only from the same reference.

    The calling workflow must independently establish the current-attempt
    producer's successful job and download its distinct same-run artifacts.
    Recomputing the complete plan rejects changed or missing class assignments.
    """
    require(part in BALANCED_PARTS[1:], "unknown balanced partition")
    computed = balance_plan(digest, reference, expected, 2)
    require(plan == computed, "stale or altered balance plan")
    selected = next(bucket["classes"] for bucket in computed["partitions"]
                    if bucket["part"] == part)
    require(bool(selected), "empty balanced selection")
    return selected


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    c = sub.add_parser("capture")
    c.add_argument("--part", choices=sorted(set(PARTS) | set(BALANCED_PARTS)), required=True)
    c.add_argument("--reports", required=True, type=Path)
    c.add_argument("--command-exit", required=True, type=int)
    c.add_argument("--output", required=True, type=Path)
    v = sub.add_parser("compare")
    v.add_argument("--artifacts", required=True, type=Path)
    v.add_argument("--jobs", required=True, type=Path)
    v.add_argument("--mode", choices=MODES, default="engine")
    b = sub.add_parser("plan")
    b.add_argument("--digest", required=True, type=Path)
    b.add_argument("--reference", required=True, type=Path)
    b.add_argument("--parts", required=True, type=int)
    b.add_argument("--output", required=True, type=Path)
    s = sub.add_parser("select-balanced")
    s.add_argument("--part", required=True, choices=BALANCED_PARTS[1:])
    s.add_argument("--plan", required=True, type=Path)
    s.add_argument("--digest", required=True, type=Path)
    s.add_argument("--reference", required=True, type=Path)
    s.add_argument("--output", required=True, type=Path)
    args = parser.parse_args(argv)
    try:
        source, tree = checkout()
        if args.command == "capture":
            expected = origin(args.part, os.environ, source, tree)
            receipt = capture(sorted(args.reports.glob("TEST-*.xml")), expected, args.command_exit)
            with args.output.open("x", encoding="utf-8") as output:
                json.dump(receipt, output, sort_keys=True)
                output.write("\n")
            checked_cases(receipt, expected)
            print("CHUNKS_JVM_PARTITION captured_cases=" + str(receipt["case_count"]))
        elif args.command == "plan":
            expected = origin("full", os.environ, source, tree)
            plan = balance_plan(load(args.digest), load(args.reference), expected, args.parts)
            with args.output.open("x", encoding="utf-8") as output:
                json.dump(plan, output, sort_keys=True)
                output.write("\n")
            print("CHUNKS_JVM_PARTITION_PLAN: " + json.dumps({
                "parts": args.parts, "classes": plan["classes"], "cases": plan["cases"],
                "loads": [{key: value for key, value in part.items() if key != "classes"}
                          for part in plan["partitions"]]}, sort_keys=True))
        elif args.command == "select-balanced":
            selected = balanced_selection(load(args.plan), load(args.digest), load(args.reference),
                                          origin("full", os.environ, source, tree), args.part)
            with args.output.open("x", encoding="utf-8") as output:
                output.write("\n".join(selected) + "\n")
            print("CHUNKS_JVM_BALANCED_SELECTION: part=" + args.part + " classes=" + str(len(selected)))
        else:
            result = compare_campaign(args.artifacts, load(args.jobs), os.environ, source, tree, args.mode)
            print("CHUNKS_JVM_PARTITION " + json.dumps(result, sort_keys=True))
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError, ET.ParseError):
        print("CHUNKS_JVM_PARTITION rejected missing, failed or mismatched evidence", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

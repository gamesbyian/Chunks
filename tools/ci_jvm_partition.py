#!/usr/bin/env python3
"""Same-run JVM partition measurement. Not a foundation or release gate."""
import argparse
from datetime import datetime
import json
import os
from pathlib import Path
import subprocess
import sys
from xml.etree import ElementTree as ET

from tools.ci_partition_inventory import (
    capture, checked_cases, compare, load, require, validate_origin,
)

PARTS = ("full", "engine", "remaining")
ARTIFACT_PREFIX = "chunks-jvm-partition-"
STEP = "Execute JVM inventory partition"


def origin(part, env, source, tree):
    require(part in PARTS, "unknown partition")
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


def job_measurements(payload, run_id):
    require(isinstance(payload, dict) and isinstance(payload.get("jobs"), list), "invalid job inventory")
    jobs = payload["jobs"]
    require(payload.get("total_count") == len(jobs), "incomplete live job inventory")
    measured = {}
    for part in PARTS:
        selected = [job for job in jobs if job.get("name") == "jvm-partition-" + part]
        require(len(selected) == 1, "missing or duplicate live partition job")
        job = selected[0]
        require(str(job.get("run_id")) == run_id and job.get("status") == "completed" and
                job.get("conclusion") == "success", "partition job not successful")
        start, end = duration(job)
        steps = [step for step in job.get("steps", []) if step.get("name") == STEP]
        require(len(steps) == 1 and steps[0].get("conclusion") == "success", "test step not successful")
        step_start, step_end = duration(steps[0])
        require(start <= step_start <= step_end <= end, "invalid test step timing")
        measured[part] = {"job_id": job["id"], "start": start, "end": end,
                          "runner_seconds": end - start, "test_step_seconds": step_end - step_start}
    require(len({m["job_id"] for m in measured.values()}) == len(PARTS), "duplicate job identity")
    full = measured["full"]
    pair = [measured[p] for p in PARTS[1:]]
    return {
        "jobs": {part: {k: v for k, v in m.items() if k not in ("start", "end")}
                 for part, m in measured.items()},
        "full_runner_seconds": full["runner_seconds"],
        "partition_runner_seconds": sum(m["runner_seconds"] for m in pair),
        "partition_wall_from_first_job_start_seconds": max(m["end"] for m in pair) -
                                                      min(m["start"] for m in pair),
        "partition_start_skew_seconds": max(m["start"] for m in pair) -
                                        min(m["start"] for m in pair),
        "queue_before_first_start_measured": False,
        "aggregate_job_cost_included": False,
        "separate_compile_cost_measured": False,
    }


def compare_campaign(directory, payload, env, source, tree):
    expected = {part: origin(part, env, source, tree) for part in PARTS}
    attempt = expected["full"]["attempt"]
    names = {artifact_name(part, attempt) for part in PARTS}
    require(directory.is_dir() and not directory.is_symlink() and
            {p.name for p in directory.iterdir()} == names, "missing, extra or stale artifacts")
    receipts = {}
    for part in PARTS:
        artifact = directory / artifact_name(part, attempt)
        require(artifact.is_dir() and not artifact.is_symlink() and
                {p.name for p in artifact.iterdir()} == {"inventory.json"}, "invalid artifact contents")
        receipts[part] = load(artifact / "inventory.json")
    result = compare(receipts["full"], {p: receipts[p] for p in PARTS[1:]},
                     {"reference": expected["full"], "partitions": {p: expected[p] for p in PARTS[1:]}})
    return {"inventory": result, "source_sha": source, "source_tree": tree,
            "run_id": expected["full"]["run_id"], "attempt": attempt,
            "measurement": job_measurements(payload, expected["full"]["run_id"])}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    c = sub.add_parser("capture")
    c.add_argument("--part", choices=PARTS, required=True)
    c.add_argument("--reports", required=True, type=Path)
    c.add_argument("--command-exit", required=True, type=int)
    c.add_argument("--output", required=True, type=Path)
    v = sub.add_parser("compare")
    v.add_argument("--artifacts", required=True, type=Path)
    v.add_argument("--jobs", required=True, type=Path)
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
        else:
            result = compare_campaign(args.artifacts, load(args.jobs), os.environ, source, tree)
            print("CHUNKS_JVM_PARTITION " + json.dumps(result, sort_keys=True))
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError, ET.ParseError):
        print("CHUNKS_JVM_PARTITION rejected missing, failed or mismatched evidence", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

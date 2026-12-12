#!/usr/bin/env python3
"""Bounded CI-R05 lifetime diagnostic for existing disposable loopback fixtures.

No restart, recovery, alternate package, protected account or new product
command. Separate Gradle invocations deliberately preserve the same daemon
lifetimes, not the same JVM. Do not publish raw process or test logs.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess

from tools.ci_failure_digest import make_digest

PKG = "io.github.gamesbyian.chunks."
CASES = {
    "same-endpoint": PKG + "DelugeSameEndpointReceiptIsolationInteropTest#sameHashOnTwoDaemonsOfOneWebUiKeepsSeparateReceipts",
    "swarm": PKG + "RemoteSwarmHealthInteropTest#deluge",
    "apply-existing": PKG + "rpc.ApplyToExistingInteropTest#deluge",
    "finish-in-order": PKG + "rpc.ClientFinishInOrderInteropTest#deluge",
    "concurrent": PKG + "rpc.DelugeConcurrentSessionInteropTest#concurrentInventoryReadsNeverBreakAnotherSessionsStart",
}
ARMS = {"fresh": ("concurrent",), "predecessors": tuple(CASES)}
PACKAGES = ("deluged", "deluge-web", "python3-libtorrent")
FIXTURES = ("de", "de2")
MAX_TAIL = 65536


def require(condition, message):
    if not condition:
        raise ValueError(message)


def process_observation(raw, fixture):
    """Accept only fixed supervisor fields, not arbitrary stack text."""
    require(fixture in FIXTURES, "unknown fixture")
    marker = rb"CHUNKS_DELUGE_PROCESS: fixture=" + fixture.encode() + rb" exit_status=([0-9]{1,3})"
    clock = rb"CHUNKS_DELUGE_PROCESS_TIME: fixture=" + fixture.encode() + rb" utc=(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z)"
    exits, times = [], []
    for line in raw.splitlines():
        match = re.fullmatch(marker, line)
        if match and int(match[1]) <= 255:
            exits.append(int(match[1]))
        match = re.fullmatch(clock, line)
        if match:
            times.append(match[1].decode("ascii"))
    fault = any(line == b"Fatal Python error: Segmentation fault" for line in raw.splitlines())
    if not exits:
        state = "unobserved"
    elif len(exits) != 1 or len(times) > 1:
        state = "ambiguous"
    else:
        state = "exited"
    return {"exit_state": state,
            "exit_status": exits[0] if state == "exited" else None,
            "exit_utc": times[0] if state == "exited" and len(times) == 1 else None,
            "python_segfault_marker": fault}


def observe(root):
    result = {}
    for fixture in FIXTURES:
        path = root / (fixture + "-process.log")
        try:
            with path.open("rb") as stream:
                end = stream.seek(0, os.SEEK_END)
                offset = max(0, end - MAX_TAIL)
                stream.seek(offset)
                raw = stream.read(MAX_TAIL)
            if offset:
                raw = raw.partition(b"\n")[2]
            result[fixture] = process_observation(raw, fixture)
            result[fixture]["log_available"] = True
        except OSError:
            result[fixture] = {"exit_state": "unobserved", "exit_status": None,
                               "exit_utc": None, "python_segfault_marker": False,
                               "log_available": False}
    return result


def fixture_versions():
    versions = {}
    for name in PACKAGES:
        value = subprocess.check_output(["dpkg-query", "-W", "-f=${Version}", name],
                                        text=True, timeout=10).strip()
        require(re.fullmatch(r"[A-Za-z0-9.+:~_-]{1,128}", value),
                "unavailable package version")
        versions[name] = value
    return versions


def exact_result(paths, case, status):
    expected = hashlib.sha256(case.replace("#", "\\0").encode()).hexdigest()
    digest = make_digest(paths, "success" if status == 0 else "failure",
                         "deluge-lifetime-diagnostic")
    rows = digest["test_cases"]
    exact = (not digest["invalid_reports"] and digest["test_identity_coverage_complete"]
             and len(rows) == 1 and rows[0]["id_sha256"] == expected
             and digest["junit"]["tests"] == 1)
    return {"exact_inventory": exact, "passed": bool(exact and status == 0
            and rows[0]["outcome"] == "passed" and digest["evidence_executed"]),
            "command_exit": status, "digest": digest}


def fixture_alive(observations):
    # Missing logs or observed exits cannot establish a healthy fixture.
    # "unobserved" is only no recorded exit, not independent process liveness.
    return all(row["log_available"] and row["exit_state"] == "unobserved"
               for row in observations.values())


def run(arm):
    temp = Path(os.environ["RUNNER_TEMP"]).resolve()
    root = temp / "interop"
    out = temp / "chunks-deluge-lifetime"
    out.mkdir()
    require(os.environ.get("CHUNKS_INTEROP_DELUGE_URL") == "http://127.0.0.1:18112/json"
            and os.environ.get("CHUNKS_INTEROP_DELUGE2_URL") == "http://127.0.0.1:18113/json"
            and Path(os.environ["CHUNKS_INTEROP_DELUGE_PAYLOAD_DIR"]).resolve() == root / "dl/de",
            "not the disposable loopback fixture")
    source = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    require(source == os.environ["GITHUB_SHA"], "source mismatch")
    report_dir = Path("app/build/test-results/testDebugUnitTest")
    require(not report_dir.exists(), "stale reports before first case")
    receipt = {"schema": 1, "diagnostic_only": True, "arm": arm, "source_sha": source,
               "source_tree": subprocess.check_output(["git", "rev-parse", "HEAD^{tree}"], text=True).strip(),
               "run_id": os.environ["GITHUB_RUN_ID"], "attempt": os.environ["GITHUB_RUN_ATTEMPT"],
               "versions": fixture_versions(), "stages": [], "passed": False}
    try:
        for stage in ARMS[arm]:
            before = observe(root)
            row = {"stage": stage, "before": before}
            receipt["stages"].append(row)
            if not fixture_alive(before):
                row["disposition"] = "fixture_exit_or_missing_log_before_case"
                break
            require(not report_dir.exists(), "stale reports before case")
            case = CASES[stage]
            # Separate invocations retain daemon state and do not replay a failed case.
            # Only the bounded receipt is published; private raw logs remain on this runner.
            with (temp / ("chunks-deluge-" + stage + ".log")).open("xb") as log:
                result = subprocess.run(["timeout", "--kill-after=15s", "12m", "gradle",
                    "--no-daemon", "--no-build-cache", "--no-configuration-cache",
                    ":app:testDebugUnitTest", "--tests", case.replace("#", ".")],
                    stdout=log, stderr=subprocess.STDOUT, check=False)
            row.update(exact_result(sorted(report_dir.glob("TEST-*.xml")), case, result.returncode))
            row["after"] = observe(root)
            if report_dir.exists():
                shutil.move(str(report_dir), str(temp / ("chunks-deluge-private-results-" + stage)))
            print("CHUNKS_DELUGE_LIFETIME:", json.dumps({
                "stage": stage, "passed": row["passed"], "command_exit": row["command_exit"],
                "before": before, "after": row["after"]}, sort_keys=True))
            if not row["passed"] or not fixture_alive(row["after"]):
                break
        receipt["passed"] = (len(receipt["stages"]) == len(ARMS[arm])
                             and all(row.get("passed") and fixture_alive(row["after"])
                                     for row in receipt["stages"]))
    finally:
        (out / "receipt.json").write_text(json.dumps(receipt, sort_keys=True) + "\n")
    return 0 if receipt["passed"] else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("arm", choices=ARMS)
    try:
        return run(parser.parse_args().arm)
    except (KeyError, OSError, ValueError, TypeError, subprocess.SubprocessError):
        print("CHUNKS_DELUGE_LIFETIME: invalid or unavailable fixture/evidence")
        return 1


if __name__ == "__main__":
    raise SystemExit(main())

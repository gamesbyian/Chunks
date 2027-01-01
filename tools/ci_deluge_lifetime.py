#!/usr/bin/env python3
"""Bounded CI-R05 lifetime diagnostic for existing disposable loopback fixtures.

No restart, recovery, alternate package, protected account or new product
command. The shared JVM arm complements the separate invocation controls.
Do not publish raw process or test logs.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
from xml.etree import ElementTree as ET

from tools.ci_failure_digest import make_digest

PKG = "io.github.gamesbyian.chunks."
CASES = {
    "same-endpoint": PKG + "DelugeSameEndpointReceiptIsolationInteropTest#sameHashOnTwoDaemonsOfOneWebUiKeepsSeparateReceipts",
    "swarm": PKG + "RemoteSwarmHealthInteropTest#deluge",
    "apply-existing": PKG + "rpc.ApplyToExistingInteropTest#deluge",
    "finish-in-order": PKG + "rpc.ClientFinishInOrderInteropTest#deluge",
    "concurrent": PKG + "rpc.DelugeConcurrentSessionInteropTest#concurrentInventoryReadsNeverBreakAnotherSessionsStart",
}
# Keep the previous five-case comparison fixed. The new arm is a single
# genuine existing Smart Seeding journey, not another broad replay.
ARMS = {"fresh": ("concurrent",), "predecessors": tuple(CASES), "shared-jvm": tuple(CASES)}
SEEDING_ARM = "seeding-restart"
CASES[SEEDING_ARM] = PKG + "rpc.ProtocolSeedingInteropTest#deluge"
ARMS[SEEDING_ARM] = (SEEDING_ARM,)
SEEDING_MARKERS = (
    ("counters", r"counters up=(?:true|false) down=(?:true|false) seed_time=(?:true|false) private=(?:true|false|null) public_trackers=(?:[0-9]{1,4}|null)"),
    ("manual-lease", r"manual_command=real_eligible_job_no_stop_or_journal"),
    ("retired-owner", r"retired_owner=real_observation_no_stop_or_journal"),
    ("verified-stop", r"stopped_by_rule=verified"),
    ("manual-start-respected", r"manual_start_respected=true"),
)
SEEDING_CLASS = CASES[SEEDING_ARM].split("#")[0]
OBSERVED_ARM = "observed-origin-prefix"
PACKAGES = ("deluged", "deluge-web", "python3-libtorrent")
FIXTURES = ("de", "de2")
MAX_TAIL = 65536
PYTHON_FRAME_FAMILIES = {
    b"deluge/core/": "deluge-core",
    b"deluge/": "deluge-other",
    b"twisted/": "twisted",
}
INSTALLED_STAGES = (
    "smart-routing-exact-live-default-no-write",
    "native-bandwidth-confirmed-deluge",
    "native-bandwidth-options-exact-deluge",
    "native-bandwidth-edit-verified-and-restored-deluge",
    "add-dispatched-once",
    "transfer-receipt-kept-across-recreation",
    "add-receipt-kept-across-recreation",
    "move-source-deluge-public-definition-verified",
    "move-to-device-dispatched-once",
    "move-copy-verified-on-device",
    "move-source-retired-independently",
    "move-from-device-dispatched-once",
    "move-back-copy-verified-on-remote",
    "move-back-local-retired-independently",
    "choices-source-review-applied",
    "choices-source-review-preserved-with-blank-draft",
    "move-timeout-device-read-present",
    "move-timeout-device-read-not-observed",
    "move-timeout-device-read-unavailable",
    "move-timeout-copy-receipt-blocked",
    "move-timeout-copy-receipt-final",
    "move-timeout-copy-receipt-missing",
    "move-timeout-copy-screen-running",
    "move-timeout-copy-screen-connection-changed",
    "move-timeout-copy-screen-source-unavailable",
    "move-timeout-copy-screen-source-cannot-export",
    "move-timeout-copy-screen-source-unread",
    "move-timeout-copy-screen-source-missing",
    "move-timeout-copy-screen-not-reproducible",
    "move-timeout-copy-screen-needs-torrent-file",
    "move-timeout-copy-screen-no-destination",
    "move-timeout-copy-screen-unconfirmed",
    "move-timeout-copy-screen-refused",
    "move-timeout-copy-screen-none",
)
INSTALLED_STAGE_LOG = re.compile(
    r"([0-9]{10}\.[0-9]{3,6}) +[0-9]{1,8} +[0-9]{1,8} +I +ChunksDelugeStages: ("
    + "|".join(INSTALLED_STAGES) + ")"
)
INSTALLED_LANES = ("deluge-positive", "qbittorrent-deluge")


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


def fault_frame_observation(raw):
    """Return the bounded family and exact Deluge alert-wait marker for the faulting frame."""
    faults = list(re.finditer(rb"^Fatal Python error: Segmentation fault$", raw, re.MULTILINE))
    if not faults:
        return None, None
    if len(faults) != 1:
        return "unavailable", None
    traceback = raw[faults[0].end():]
    threads = list(re.finditer(rb"^Current thread 0x[0-9a-f]+ \(most recent call first\):\n",
                               traceback, re.MULTILINE))
    if len(threads) != 1:
        return "unavailable", None
    frame = re.match(rb'  File "([^"\n]+)", line [0-9]+ in ([^\n]+)\n', traceback[threads[0].end():])
    if frame is None:
        return "unavailable", None
    package_root = b"/usr/lib/python3/dist-packages/"
    if frame[1].startswith(package_root):
        relative_file = frame[1][len(package_root):]
        alert_wait = (relative_file == b"deluge/core/alertmanager.py"
                      and frame[2] == b"wait_for_alert_in_thread")
        for prefix, family in PYTHON_FRAME_FAMILIES.items():
            if relative_file.startswith(prefix):
                return family, alert_wait
    return "other", False


NATIVE_STACK_HEADER = b"Current thread's C stack trace (most recent call first):"
NATIVE_STACK_LINE = re.compile(
    rb'  Binary file "([^"\r\n]{1,500})"(?:, at [^\r\n]{1,600})? \[0x[0-9a-f]+\]'
)


def native_stack_observation(raw, exit_status):
    """Classify only bounded CPython fatal C-stack evidence, not fault causality.

    Python 3.14+ may dump the current thread's native stack on a fatal
    signal. Module families in this stack are not a faulting instruction:
    the stack includes the signal handler and may be truncated. Publish no
    raw addresses, filenames, symbols, thread names or exception text.
    """
    if exit_status != 139:
        return {"state": "not-applicable", "module_families": []}
    lines = raw.splitlines()
    fatal = [i for i, line in enumerate(lines)
             if line == b"Fatal Python error: Segmentation fault"]
    headers = [i for i, line in enumerate(lines) if line == NATIVE_STACK_HEADER]
    if len(fatal) > 1 or len(headers) > 1:
        return {"state": "ambiguous", "module_families": []}
    if not fatal or not headers:
        return {"state": "unobserved", "module_families": []}
    if headers[0] <= fatal[0]:
        return {"state": "unavailable", "module_families": []}
    families = set()
    # Require a contiguous documented frame block, limited to 100 lines.
    # CPython can emit <truncated rest of calls> or an unavailable marker.
    for line in lines[headers[0] + 1:headers[0] + 101]:
        match = NATIVE_STACK_LINE.fullmatch(line)
        if not match:
            break
        families.add(native_module_family(match[1].rsplit(b"/", 1)[-1]))
    return {"state": "observed" if families else "unavailable",
            "module_families": sorted(families)}


def native_module_family(module):
    """Fixed allowlist shared by kernel and Python native-stack observations."""
    if re.fullmatch(rb"libtorrent-rasterbar\.so(?:\.[0-9]+)*", module):
        return "libtorrent-native"
    if re.fullmatch(rb"libtorrent(?:\.[A-Za-z0-9_-]+)*\.so", module):
        return "libtorrent-binding"
    if re.fullmatch(rb"(?:libpython[0-9.]+\.so(?:\.[0-9]+)*|python3(?:\.[0-9]{1,2})?)", module):
        return "python"
    if re.fullmatch(rb"(?:libc|libstdc\+\+)\.so(?:\.[0-9]+)*", module):
        return "system-runtime"
    return "other"


def kernel_fault_module(raw, pid):
    """Accept only the process leader's x86 kernel trap and return a fixed family."""
    trap = re.compile(
        rb"(?:deluged|python3(?:\.[0-9]{1,2})?)\[" + pid + rb"\]: segfault at [0-9a-f]+ "
        rb"ip [0-9a-f]+ sp [0-9a-f]+ error [0-9a-f]+ in "
        rb"([A-Za-z0-9+._-]{1,160})\[[0-9a-f+x]+\](?: .*|$)"
    )
    matches = [m[1] for line in raw.splitlines() if (m := trap.fullmatch(line))]
    if not matches:
        return "unobserved"
    if len(matches) != 1:
        return "ambiguous"
    return native_module_family(matches[0])


def observe_kernel_fault(raw, fixture, observation, git_hosted):
    """Query only a crashed, timestamped disposable daemon on the hosted runner."""
    if observation["exit_status"] != 139:
        return None
    marker = rb"CHUNKS_DELUGE_PROCESS_START: fixture=" + fixture.encode() + rb" pid=([1-9][0-9]{0,8}) epoch=([1-9][0-9]{9})"
    starts = [m.groups() for line in raw.splitlines() if (m := re.fullmatch(marker, line))]
    if not git_hosted or len(starts) != 1 or not observation["exit_utc"]:
        return "unavailable"
    pid, epoch = starts[0]
    try:
        start = int(epoch)
        end = int(datetime.strptime(observation["exit_utc"], "%Y-%m-%dT%H:%M:%SZ")
                  .replace(tzinfo=timezone.utc).timestamp())
        if not (0 <= end - start <= 7200 and 0 <= time.time() - end <= 7200):
            return "unavailable"
        matches = subprocess.check_output([
            "sudo", "-n", "journalctl", "--dmesg", "--boot", "--no-pager", "--output=cat",
            "--since", f"@{start}", "--until", f"@{end + 1}", "--lines=8",
            "--grep", r"\[" + pid.decode("ascii") + r"\]: segfault at "
        ], stderr=subprocess.DEVNULL, timeout=5)
    except (OSError, ValueError, subprocess.SubprocessError):
        return "unavailable"
    return kernel_fault_module(matches, pid)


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
            frame_family, alert_wait = fault_frame_observation(raw)
            result[fixture]["faulting_python_frame_family"] = frame_family
            result[fixture]["faulting_python_alert_wait"] = (
                alert_wait if result[fixture]["exit_status"] == 139 else None
            )
            result[fixture]["native_stack"] = native_stack_observation(
                raw, result[fixture]["exit_status"])
            result[fixture]["kernel_fault_module"] = observe_kernel_fault(
                raw, fixture, result[fixture], os.environ.get("GITHUB_ACTIONS") == "true")
            result[fixture]["log_available"] = True
        except OSError:
            result[fixture] = {"exit_state": "unobserved", "exit_status": None,
                               "exit_utc": None, "python_segfault_marker": False,
                               "faulting_python_frame_family": None,
                               "faulting_python_alert_wait": None,
                               "native_stack": {"state": "unavailable", "module_families": []},
                               "kernel_fault_module": None, "log_available": False}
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


def seeding_observation(paths):
    """Read fixed milestones from the exact case's JUnit output.

    JUnit stdout is buffered: ordering of these milestones is observable,
    but their wall-clock relation to a separately timestamped exit is not.
    Never emit a raw line, arbitrary failure text, path, hash or counter value.
    An unavailable diagnostic must not turn an actual red into success.
    """
    result = {"available": False, "ordered": False, "milestones": [],
              "cleanup_category": None, "retirement": None}
    try:
        if len(paths) != 1 or paths[0].stat().st_size > 4 * 1024 * 1024:
            return result
        root = ET.parse(paths[0]).getroot()
        cases = list(root.iter("testcase"))
        if len(cases) != 1 or cases[0].get("classname") != SEEDING_CLASS or cases[0].get("name") != "deluge":
            return result
        observed = []
        cleanups = []
        retirements = []
        cleanup_order = []
        prefix = "CHUNKS_PROTOCOL_SEEDING_INTEROP: DELUGE "
        for node in root.iter("system-out"):
            for line in (node.text or "").splitlines():
                if not line.startswith(prefix):
                    continue
                stage = line[len(prefix):]
                for name, pattern in SEEDING_MARKERS:
                    if re.fullmatch(pattern, stage):
                        observed.append(name)
                        cleanup_order.append("milestone")
                if re.fullmatch(r"cleanup=(?:Verified|Refused|Pending|Uncertain|Unverified)", stage):
                    cleanups.append(stage.removeprefix("cleanup="))
                    cleanup_order.append("category")
                elif stage.startswith("cleanup_remove_calls="):
                    match = re.fullmatch(r"cleanup_remove_calls=([01]) registration_absent=(true|false)"
                                         r" backing_retired=(true|false)", stage)
                    if match:
                        retirements.append({"remove_calls": int(match[1]),
                                            "registration_absent": match[2] == "true",
                                            "backing_retired": match[3] == "true"})
                    else:
                        retirements.append(None)
                    cleanup_order.append("retirement")
        expected = [name for name, _ in SEEDING_MARKERS]
        # A failed case may retain only a prefix. Missing or reordered
        # observations are not a positive readiness or causal witness.
        ordered = (observed == expected[:len(observed)] and len(cleanups) <= 1
                   and len(retirements) <= 1
                   and cleanup_order == ["milestone"] * len(observed)
                   + ["category"] * len(cleanups) + ["retirement"] * len(retirements))
        retirement = retirements[0] if ordered and len(retirements) == 1 else None
        if retirement is not None and (not cleanups or
                (retirement["backing_retired"] and not retirement["registration_absent"])):
            retirement = None
        result.update(available=True, ordered=ordered,
                      milestones=observed if ordered else [],
                      cleanup_category=cleanups[0] if ordered and len(cleanups) == 1 else None,
                      retirement=retirement)
    except (OSError, ET.ParseError, ValueError):
        pass
    return result


def fixture_alive(observations):
    # Missing logs or observed exits cannot establish a healthy fixture.
    # "unobserved" is only no recorded exit, not independent process liveness.
    return all(row["log_available"] and row["exit_state"] == "unobserved"
               for row in observations.values())


def listeners():
    # Read the kernel's listener table without making another daemon/Web UI request.
    ports = {"primary-daemon": "58946", "secondary-daemon": "58947",
             "primary-web": "18112", "secondary-web": "18113"}
    try:
        raw = subprocess.check_output(["ss", "-H", "-ltn"], text=True, timeout=5)
    except (OSError, subprocess.SubprocessError):
        return dict.fromkeys(ports, None)
    listening = {row[3].rsplit(":", 1)[-1] for line in raw.splitlines()
                 if len(row := line.split()) >= 5 and row[0] == "LISTEN"}
    return {role: port in listening for role, port in ports.items()}


def lifetime_boundary(processes, listening):
    """A bounded before/after fixture check, not a claim of continuous liveness."""
    roles = {"primary-daemon", "secondary-daemon", "primary-web", "secondary-web"}
    if set(processes) != set(FIXTURES):
        return "unavailable-process-evidence"
    # An observed exit (even exit 0) or a fatal marker cannot be hidden by
    # a successful test command, a new listener, or a subsequent reconnect.
    if any(row.get("exit_state") == "exited" or row.get("python_segfault_marker") is True
           for row in processes.values()):
        return "process-loss-observed"
    if any(row.get("log_available") is not True or row.get("exit_state") != "unobserved"
           for row in processes.values()):
        return "unavailable-process-evidence"
    if set(listening) != roles or any(type(value) is not bool for value in listening.values()):
        return "unavailable-listener-evidence"
    if not all(listening.values()):
        return "missing-fixture-listener"
    return "healthy-boundary"


def ordered_stages(journal, cases):
    """Allow an exact prefix on interruption and preserve a red stage."""
    events = journal.splitlines()
    stages = []
    for index, case in enumerate(cases):
        if not events:
            break
        require(events.pop(0) == f"BEGIN {index}", "wrong ordered case start")
        outcome = "interrupted"
        if events:
            end = events.pop(0).split()
            require(len(end) == 3 and end[:2] == ["END", str(index)]
                    and end[2] in {"passed", "failed", "skipped"}, "wrong ordered case outcome")
            outcome = end[2]
        stages.append({"stage": case, "outcome": outcome})
        if outcome != "passed":
            break
    require(not events, "unexpected ordered case events")
    return stages


def observed_origin_prefix():
    manifest = Path(__file__).with_name("deluge-observed-origin-prefix.txt")
    cases = tuple(line for line in manifest.read_text().splitlines() if not line.startswith("#"))
    require(len(cases) == len(set(cases)) == 62 and cases[-1] == CASES["concurrent"]
            and all(re.fullmatch(r"io\.github\.gamesbyian\.chunks\.[A-Za-z0-9_.]+#[A-Za-z0-9_]+", case)
                    for case in cases), "wrong historical case inventory")
    return cases


def require_observed_local_fixtures(root, env):
    for role, endpoint, directory in (
        ("TRANSMISSION", "http://127.0.0.1:19091/transmission/rpc", "tr"),
        ("QBITTORRENT", "http://127.0.0.1:18080/", "qb"),
        ("RTORRENT", "http://127.0.0.1:18090/RPC2", "rt"),
    ):
        require(env.get(f"CHUNKS_INTEROP_{role}_URL") == endpoint
                and Path(env[f"CHUNKS_INTEROP_{role}_PAYLOAD_DIR"]).resolve() == root / "dl" / directory,
                "not the disposable historical predecessor fixtures")
    require(env.get("CHUNKS_INTEROP_TRACKER") == "http://127.0.0.1:16969/announce",
            "not the disposable tracker fixture")


def startup_category(log):
    with log.open("rb") as stream:
        end = stream.seek(0, os.SEEK_END)
        stream.seek(max(0, end - MAX_TAIL))
        tail = stream.read(MAX_TAIL)
    if b"repo.maven.apache.org" in tail and b"status code 429" in tail:
        return "maven_central_rate_limit"
    if b"ClassNotFoundException" in tail or b"NoClassDefFoundError" in tail:
        return "missing_runtime_class"
    if b"Could not create task" in tail or b"Could not find method" in tail:
        return "gradle_task_configuration"
    if b"compilation failed" in tail or b"Compilation error" in tail:
        return "compilation"
    if b"Could not find or load main class" in tail:
        return "java_launcher"
    return "unclassified"


def run_shared_jvm(root, temp, receipt):
    gradle_options = ["--no-daemon", "--no-build-cache", "--no-configuration-cache"]
    if receipt["arm"] == OBSERVED_ARM:
        require_observed_local_fixtures(root, os.environ)
        stages = selectors = observed_origin_prefix()
        gradle_options.append("--offline")
    else:
        stages = ARMS["shared-jvm"]
        selectors = tuple(CASES[stage] for stage in stages)
    journal = temp / "chunks-deluge-shared-jvm-events"
    env = dict(os.environ, CHUNKS_ORDERED_JUNIT_EVENTS=str(journal),
               CHUNKS_ORDERED_JUNIT_CASES=",".join(selectors))
    receipt["before"] = observe(root)
    receipt["listeners_before"] = listeners()
    require(fixture_alive(receipt["before"]) and all(receipt["listeners_before"].values()),
            "missing live fixture before ordered cases")
    log = temp / "chunks-deluge-shared-jvm.log"
    with log.open("xb") as output:
        result = subprocess.run(["timeout", "--kill-after=15s", "15m", "gradle", *gradle_options,
                                 "--init-script",
                                 "tools/ci_ordered_jvm_cases.init.gradle", ":app:chunksOrderedJvmCases"],
                                env=env, stdout=output, stderr=subprocess.STDOUT, check=False)
    receipt["command_exit"] = result.returncode
    receipt["after"] = observe(root)
    receipt["listeners_after"] = listeners()
    events = journal.read_text() if journal.exists() else ""
    receipt["stages"] = ordered_stages(events, stages)
    if result.returncode and not receipt["stages"]:
        receipt["startup_failure"] = startup_category(log)
    receipt["passed"] = (result.returncode == 0 and len(receipt["stages"]) == len(stages)
                         and all(row["outcome"] == "passed" for row in receipt["stages"])
                         and fixture_alive(receipt["after"]) and all(receipt["listeners_after"].values()))
    print("CHUNKS_DELUGE_SHARED_JVM:", json.dumps(receipt, sort_keys=True))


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
        if arm in ("shared-jvm", OBSERVED_ARM):
            run_shared_jvm(root, temp, receipt)
            return 0 if receipt["passed"] else 1
        for stage in ARMS[arm]:
            before = observe(root)
            row = {"stage": stage, "before": before}
            receipt["stages"].append(row)
            if arm == SEEDING_ARM:
                row["listeners_before"] = listeners()
            if not fixture_alive(before) or (arm == SEEDING_ARM and not all(row["listeners_before"].values())):
                row["disposition"] = "fixture_exit_or_missing_log_before_case"
                break
            require(not report_dir.exists(), "stale reports before case")
            case = CASES[stage]
            # Separate invocations retain daemon state and do not replay a failed case.
            # Only the bounded receipt is published; private raw logs remain on this runner.
            with (temp / ("chunks-deluge-" + stage + ".log")).open("xb") as log:
                offline = ["--offline"] if arm == SEEDING_ARM else []
                result = subprocess.run(["timeout", "--kill-after=15s", "12m", "gradle",
                    "--no-daemon", "--no-build-cache", "--no-configuration-cache", *offline,
                    ":app:testDebugUnitTest", "--tests", case.replace("#", ".")],
                    stdout=log, stderr=subprocess.STDOUT, check=False)
            reports = sorted(report_dir.glob("TEST-*.xml"))
            row.update(exact_result(reports, case, result.returncode))
            row["after"] = observe(root)
            if arm == SEEDING_ARM:
                row["listeners_after"] = listeners()
                row["seeding_observation"] = seeding_observation(reports)
                expected = [name for name, _ in SEEDING_MARKERS]
                observation = row["seeding_observation"]
                row["diagnostic_complete"] = (
                    observation["available"] and observation["ordered"]
                    and observation["milestones"] == expected
                    and observation["cleanup_category"] is not None
                    and observation["retirement"] is not None
                    and observation["retirement"]["registration_absent"]
                    and observation["retirement"]["backing_retired"]
                    and all(row["listeners_after"].values())
                )
                # Preserve the original JUnit outcome separately. No exit or
                # missing diagnostic can qualify this narrow experiment.
                print("CHUNKS_DELUGE_SEEDING:", json.dumps({
                    "passed": row["passed"],
                    "diagnostic_complete": row["diagnostic_complete"],
                    "observation": observation,
                    "listeners_before": row["listeners_before"],
                    "listeners_after": row["listeners_after"],
                }, sort_keys=True))
            if report_dir.exists():
                shutil.move(str(report_dir), str(temp / ("chunks-deluge-private-results-" + stage)))
            print("CHUNKS_DELUGE_LIFETIME:", json.dumps({
                "stage": stage, "passed": row["passed"], "command_exit": row["command_exit"],
                "before": before, "after": row["after"]}, sort_keys=True))
            if not row["passed"] or not fixture_alive(row["after"]):
                break
        receipt["passed"] = (len(receipt["stages"]) == len(ARMS[arm])
                             and all(row.get("passed") and fixture_alive(row["after"])
                                     and (arm != SEEDING_ARM or row.get("diagnostic_complete") is True)
                                     for row in receipt["stages"]))
    finally:
        (out / "receipt.json").write_text(json.dumps(receipt, sort_keys=True) + "\n")
    return 0 if receipt["passed"] else 1


def process_snapshot(scope, phase, exit_status, instrumentation=None):
    temp = Path(os.environ["RUNNER_TEMP"]).resolve()
    source, tree = (subprocess.check_output(["git", "rev-parse", revision],
                                            text=True, timeout=5).strip()
                    for revision in ("HEAD", "HEAD^{tree}"))
    require(source == os.environ["GITHUB_SHA"], "source mismatch")
    run_id, attempt = (os.environ[key] for key in ("GITHUB_RUN_ID", "GITHUB_RUN_ATTEMPT"))
    require(all(re.fullmatch(r"[1-9][0-9]{0,19}", value) for value in (run_id, attempt)),
            "run identity unavailable")
    before = phase in ("before", "fault-before")
    require((before and exit_status is None) or
            (not before and exit_status is not None and 0 <= exit_status <= 255),
            "invalid command status")
    try:
        versions = fixture_versions()
    except (OSError, ValueError, subprocess.SubprocessError):
        versions = dict.fromkeys(PACKAGES)
    receipt = {"schema": 1, "diagnostic_only": True, "source_sha": source,
               "source_tree": tree, "run_id": run_id, "attempt": attempt, "scope": scope,
               "phase": phase, "command_exit": exit_status, "versions": versions,
               "processes": observe(temp / "interop"), "listeners": listeners()}
    if instrumentation is not None:
        receipt["instrumentation"] = instrumentation
    receipt["lifetime_boundary"] = lifetime_boundary(receipt["processes"], receipt["listeners"])
    return temp, json.dumps(receipt, sort_keys=True)


def record_broad_snapshot(phase, exit_status):
    scope = os.environ["CHUNKS_INTEROP_SCOPE"]
    require(scope in ("clients", "full"), "not the disposable real-client scope")
    temp, payload = process_snapshot(scope, phase, exit_status)
    (temp / f"chunks-deluge-real-interop-{phase}.json").write_text(payload + "\n")
    print("CHUNKS_DELUGE_REAL_INTEROP:", payload)
    return json.loads(payload)["lifetime_boundary"] == "healthy-boundary"


def record_installed_snapshot(lane, phase, exit_status, instrumentation):
    require(lane in INSTALLED_LANES, "invalid installed lane")
    require((phase in ("before", "fault-before") and instrumentation is None) or
            (phase in ("positive", "fault") and instrumentation in ("passed", "failed")),
            "invalid installed instrumentation outcome")
    temp, payload = process_snapshot("installed-" + lane, phase, exit_status, instrumentation)
    path = temp / "interop" / "evidence" / f"deluge-{phase}-process.json"
    with path.open("x") as evidence:
        evidence.write(payload + "\n")
    print("CHUNKS_DELUGE_INSTALLED_PROCESS:", payload)
    return json.loads(payload)["lifetime_boundary"] == "healthy-boundary"


def installed_stage_times(lines):
    """Return only allowlisted progress from the independent Android logcat tag."""
    times = {}
    for line in lines:
        match = INSTALLED_STAGE_LOG.fullmatch(line.strip())
        if match:
            timestamp, stage = match.groups()
            require(stage not in times, "duplicate installed diagnostic milestone")
            times[stage] = timestamp
    return times


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("arm", choices=(*ARMS, OBSERVED_ARM, "broad-before", "broad-after",
                                       "installed-before", "installed-fault-before", "installed-positive",
                                       "installed-fault", "installed-stage-log"))
    parser.add_argument("--exit-status", type=int)
    parser.add_argument("--require-healthy", action="store_true",
                        help="Require the ordinary fixture boundary as well as the separate test receipt")
    parser.add_argument("--instrumentation", choices=("passed", "failed"))
    parser.add_argument("--installed-lane", choices=INSTALLED_LANES)
    parser.add_argument("--timeline", type=Path)
    args = parser.parse_args()
    try:
        require(not args.require_healthy or args.arm in
                ("broad-before", "broad-after", "installed-before", "installed-fault-before",
                 "installed-positive", "installed-fault"), "unused fixture boundary requirement")
        if args.arm == "installed-stage-log":
            require(args.timeline is not None and args.installed_lane is None
                    and args.exit_status is None and args.instrumentation is None,
                    "invalid installed stage collector inputs")
            sys.stdin.reconfigure(errors="replace")
            times = installed_stage_times(sys.stdin)
            args.timeline.write_text("".join(f"{timestamp} {stage}\n" for stage, timestamp in times.items()))
            for stage in times:
                print(f"INSTRUMENTATION_STATUS: chunks_stage={stage}")
            return 0
        require(args.timeline is None, "unused stage timeline")
        require((args.instrumentation is None and args.installed_lane is None) or
                args.arm.startswith("installed-"), "unused instrumentation inputs")
        if args.arm.startswith("broad-"):
            healthy = record_broad_snapshot(args.arm.removeprefix("broad-"), args.exit_status)
            return 0 if healthy or not args.require_healthy else 1
        if args.arm.startswith("installed-"):
            healthy = record_installed_snapshot(args.installed_lane, args.arm.removeprefix("installed-"),
                                                args.exit_status, args.instrumentation)
            return 0 if healthy or not args.require_healthy else 1
        require(args.exit_status is None, "unused command status")
        return run(args.arm)
    except (KeyError, OSError, ValueError, TypeError, subprocess.SubprocessError):
        print("CHUNKS_DELUGE_LIFETIME: invalid or unavailable fixture/evidence")
        return 1


if __name__ == "__main__":
    raise SystemExit(main())

#!/usr/bin/env python3
"""Bounded, secret-free CI failure digest. Never treats missing tests as success.

Consumes JUnit structure and only two FIXED signatures in failing-case traces,
not exception contents, system-out, environment secrets or protected endpoints.
Never serializes the inspected trace. Full logs stay in Actions; this is an
honest executed-evidence receipt and an advisory, secret-free diagnostic index.
"""
import argparse
import glob
import hashlib
import json
import math
import os
import re
from pathlib import Path
import xml.etree.ElementTree as ET

VERSION = 1

# JUnit test names can contain arbitrary input values (notably parameters).
# Summaries may be public even when original JUnit artifacts are restricted.
IDENTIFIER = re.compile(r"[A-Za-z_][A-Za-z0-9_.$]*\Z")


def safe_junit_identifier(value):
    """Keep conventional static test labels; redact arbitrary data-bearing ones."""
    if value and len(value) <= 160 and IDENTIFIER.fullmatch(value):
        return value
    return "<redacted-identifier>"


def safe_report_reference(path):
    """Opaque correlation identifier: no local path or filename is published."""
    digest = hashlib.sha256(os.fsencode(path)).hexdigest()[:20]
    return "junit-sha256-" + digest


def junit_declared_count_conflicts(root):
    """Check optional JUnit summary totals against actual testcase elements.

    The top-level testsuites aggregate and each testsuite may advertise
    counts. Accept reports with no totals, but never trust contradictory
    declared totals over the actual case outcomes. No XML text is exposed.
    """
    nodes = [root] if root.tag == "testsuites" else []
    nodes.extend(root.iter("testsuite"))
    for node in nodes:
        cases = list(node.iter("testcase"))
        counts = {
            "tests": len(cases),
            "failures": sum(c.find("failure") is not None for c in cases),
            "errors": sum(c.find("error") is not None for c in cases),
            "skipped": sum(c.find("skipped") is not None for c in cases),
        }
        for key, actual in counts.items():
            reported = node.get(key)
            if reported is None:
                continue
            if not re.fullmatch(r"[0-9]+", reported):
                return True
            if int(reported) != actual:
                return True
    return False


def junit_structure_problem(root):
    """Require actual named testcase records inside suites, with one outcome.

    A well-formed XML document can still be a malformed JUnit receipt. Do not
    count a placeholder or output-embedded testcase as an executed witness.
    Class names remain optional; parameterized names remain opaque identities.
    """
    suites = [root]
    allowed_cases = set()
    while suites:
        suite = suites.pop()
        for child in suite:
            if child.tag == "testsuite":
                suites.append(child)
            elif suite.tag == "testsuite" and child.tag == "testcase":
                allowed_cases.add(child)
    outcomes = {"failure", "error", "skipped"}
    for case in root.iter("testcase"):
        if case not in allowed_cases:
            return "JUnitUnexpectedCasePlacement"
        if not (case.get("name") or "").strip():
            return "JUnitMissingCaseName"
        direct = [child for child in case if child.tag in outcomes]
        all_outcomes = [node for node in case.iter() if node.tag in outcomes]
        if len(direct) > 1 or len(all_outcomes) != len(direct):
            return "JUnitAmbiguousCaseOutcome"
    return None


SAFE_DIAG_PREFIX = "CHUNKS_SAFE_DIAG "
_SAFE_DIAG_LINE = re.compile(r"^CHUNKS_SAFE_DIAG ([A-Za-z0-9 _=.,:/\[\]-]{1,300})$")


def safe_diagnostics(*texts: str, limit: int = 3) -> list[str]:
    """Deliberately allowlisted diagnostic lines from a failing test (A2611-08).

    The digest otherwise withholds every exception message. A test may opt in to a bounded
    line that is safe by construction (phases, counters, RPC method names) by throwing a
    message line that starts with CHUNKS_SAFE_DIAG. Only a restricted character set passes, and
    anything URL-, credential- or query-shaped is refused here even if the test emitted it.
    """
    found: list[str] = []
    for text in texts:
        for line in (text or "").splitlines():
            line = line.strip()
            match = _SAFE_DIAG_LINE.match(line)
            if match and "://" not in line:
                found.append(match.group(1))
            if len(found) >= limit:
                return found
    return found


def make_digest(paths, status, suite, env=None, *, complete_class_timing=False):
    env = os.environ if env is None else env
    tests = failures = skipped = 0
    failed_cases = []
    safe_lines: list[str] = []
    test_cases = []
    seen_test_ids = set()
    invalid = []
    reports = 0
    timed_cases = 0
    invalid_case_times = 0
    class_seconds = {}
    class_inventory = {}
    class_inventory_truncated = False
    class_inventory_redacted = False
    robolectric_fetch_signature = False
    for path in sorted(set(paths)):
        try:
            root = ET.parse(path).getroot()
            if root.tag not in ("testsuite", "testsuites"):
                raise ValueError("unexpected JUnit root")
            structure_problem = junit_structure_problem(root)
            if structure_problem:
                invalid.append({"report": safe_report_reference(path),
                                "problem": structure_problem})
            if junit_declared_count_conflicts(root):
                invalid.append({"report": safe_report_reference(path),
                                "problem": "JUnitDeclaredCountMismatch"})
            cases = root.findall(".//testcase")
            reports += 1
            for case in cases:
                tests += 1
                identity = (case.get("classname") or "") + "\\0" + (case.get("name") or "")
                test_id = hashlib.sha256(identity.encode("utf-8")).hexdigest()
                outcome = ("skipped" if case.find("skipped") is not None else
                           "failed" if case.find("failure") is not None else
                           "error" if case.find("error") is not None else "passed")
                if len(test_cases) < 2500:
                    test_cases.append({"id_sha256": test_id, "outcome": outcome})
                if test_id in seen_test_ids:
                    invalid.append({"report": "duplicate-junit-identity", "problem": "DuplicateTestIdentity"})
                seen_test_ids.add(test_id)
                # Timing is advisory and separate from acceptance. A missing or
                # nonfinite JUnit duration cannot invent an executed test.
                klass = safe_junit_identifier(case.get("classname"))
                row = None
                if complete_class_timing:
                    if klass == "<redacted-identifier>":
                        class_inventory_redacted = True
                    if klass not in class_inventory:
                        if len(class_inventory) >= 10_000:
                            class_inventory_truncated = True
                        else:
                            class_inventory[klass] = {"cases": 0, "executed": 0,
                                                      "failed": 0, "skipped": 0,
                                                      "valid_durations": 0,
                                                      "summed_case_seconds": 0.0}
                    row = class_inventory.get(klass)
                    if row is not None:
                        row["cases"] += 1
                        row["skipped" if outcome == "skipped" else "executed"] += 1
                        if outcome in ("failed", "error"):
                            row["failed"] += 1
                duration_text = case.get("time")
                if duration_text is not None:
                    try:
                        duration = float(duration_text)
                        if not math.isfinite(duration) or duration < 0:
                            raise ValueError("invalid duration")
                        # Class identifiers only, sanitized before publishing.
                        class_seconds[klass] = class_seconds.get(klass, 0.0) + duration
                        timed_cases += 1
                        if row is not None:
                            row["valid_durations"] += 1
                            row["summed_case_seconds"] += duration
                    except (TypeError, ValueError, OverflowError):
                        invalid_case_times += 1
                if case.find("skipped") is not None:
                    skipped += 1
                failing_node = case.find("failure")
                if failing_node is None:
                    failing_node = case.find("error")
                if failing_node is not None:
                    failures += 1
                    # Robolectric's SDK jar is downloaded by its own Maven
                    # resolver at test runtime. Distinguish a fixed, observed
                    # network-fetch signature from an app assertion without
                    # disclosing even one byte of untrusted stack trace.
                    if suite == "android-jvm":
                        trace = ((failing_node.get("message") or "") + "\n" +
                                 (failing_node.text or ""))[:32768]
                        if ("MavenArtifactFetcher" in trace and
                                "java.net.SocketException" in trace):
                            robolectric_fetch_signature = True
                    for line in safe_diagnostics(failing_node.get("message"), failing_node.text):
                        if len(safe_lines) < 10:
                            safe_lines.append(line)
                    if len(failed_cases) < 20:
                        # No exception text, output, paths or environment values.
                        failed_cases.append({
                            "class": safe_junit_identifier(case.get("classname")),
                            "test": safe_junit_identifier(case.get("name")),
                        })
        except (ET.ParseError, ValueError, OSError) as exc:
            invalid.append({"report": safe_report_reference(path),
                            "problem": type(exc).__name__})
    status = status.lower()
    if invalid:
        phase = "harness_report"
        next_action = "Inspect malformed JUnit XML and the originating test step"
    elif failures:
        phase = "test_assertion"
        next_action = "Open first failing test in the JUnit artifact and reproduce the targeted suite"
    elif status == "cancelled":
        phase = "cancellation"
        next_action = "Confirm whether this run was superseded before re-running"
    elif status in ("failure", "timed_out"):
        phase = "unknown_pre_or_post_test"
        next_action = "Inspect the earliest failed Actions step; tests may not have started"
    elif reports == 0 or tests == skipped:
        phase = "unexecuted"
        next_action = "Verify that the intended suite produced JUnit results"
    else:
        phase = "none"
        next_action = None
    # Diagnostic-only: never change whether a report is accepted or which
    # source/test identities passed. The static hint is NOT proven root cause.
    diagnostic_hint = (
        "possible-robolectric-runtime-dependency-network-fetch"
        if failures and not invalid and robolectric_fetch_signature else None
    )
    if diagnostic_hint and phase == "test_assertion":
        next_action = (
            "Inspect Robolectric Android SDK JAR runtime Maven resolution; "
            "preserve the red receipt and requalify the same source after dependency availability"
        )
    base = env.get("GITHUB_SERVER_URL", "https://github.com").rstrip("/")
    repository = env.get("GITHUB_REPOSITORY", "")
    run_id = env.get("GITHUB_RUN_ID", "")
    run_url = f"{base}/{repository}/actions/runs/{run_id}" if repository and run_id else None
    slow_classes = sorted(class_seconds.items(), key=lambda pair: (-pair[1], pair[0]))[:8]
    timing = {
        "case_duration_unit": "seconds",
        "valid_case_durations": timed_cases,
        "invalid_case_durations": invalid_case_times,
        "missing_case_durations": max(0, tests - timed_cases - invalid_case_times),
        "total_case_seconds": round(sum(class_seconds.values()), 2),
        "slowest_classes": [
            {"class": name, "summed_case_seconds": round(seconds, 2)}
            for name, seconds in slow_classes
        ],
        "interpretation": "Sum of testcase durations, not wall time or per-test concurrency",
    }
    if complete_class_timing:
        # Advisory, not identity parity or a claim that elapsed time is additive.
        # Refuse to call this a complete planning input when any class or duration
        # was unobserved, malformed, redacted or outside the bounded inventory.
        timing["class_inventory_complete"] = bool(
            reports and tests and not invalid and not class_inventory_truncated
            and not class_inventory_redacted and timed_cases == tests
            and sum(row["cases"] for row in class_inventory.values()) == tests)
        timing["class_inventory"] = [
            {"class": name, **row, "summed_case_seconds": round(row["summed_case_seconds"], 3)}
            for name, row in sorted(class_inventory.items())]
        timing["class_inventory_truncated"] = class_inventory_truncated
    return {
        "schema_version": VERSION,
        "workflow": env.get("GITHUB_WORKFLOW"),
        "run_id": run_id or None,
        "run_attempt": env.get("GITHUB_RUN_ATTEMPT"),
        "job": env.get("GITHUB_JOB"),
        "run_url": run_url,
        "event": env.get("GITHUB_EVENT_NAME"),
        "source_sha": env.get("GITHUB_SHA"),
        "source_ref": env.get("GITHUB_REF"),
        "runner_os": env.get("RUNNER_OS"),
        "suite": suite,
        "reported_job_status": status,
        "evidence_executed": bool(reports and tests > skipped and not invalid),
        "phase": phase,
        "diagnostic_hint": diagnostic_hint,
        "junit": {"reports": reports, "tests": tests, "failed": failures,
                  "skipped": skipped, "executed": tests - skipped},
        "failed_cases": failed_cases,
        "safe_diagnostics": safe_lines,
        "test_cases": test_cases,
        "test_identity_count": len(seen_test_ids),
        "test_identity_coverage_complete": len(test_cases) == tests,
        "invalid_reports": invalid[:20],
        "timing": timing,
        "classification_confidence": "observed" if failures or invalid else "unclassified",
        "next_action": next_action,
        "security_note": "No stdout, exception messages, protected URLs or credentials are copied",
    }


def rejects_unverified_green(digest, status, require_executed):
    """Fail closed only when prior steps claimed green; preserve original red cause."""
    return bool(require_executed and status.lower() == "success" and (
        not digest["evidence_executed"] or digest["junit"]["failed"] > 0
    ))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--glob", action="append", default=[], dest="patterns")
    parser.add_argument("--status", required=True)
    parser.add_argument("--suite", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--require-executed", action="store_true")
    parser.add_argument("--complete-class-timing", action="store_true",
                        help="Include bounded complete advisory class inventory in the artifact")
    args = parser.parse_args()
    paths = [path for pattern in args.patterns
             for path in glob.glob(pattern, recursive=True)]
    digest = make_digest(paths, args.status, args.suite,
                         complete_class_timing=args.complete_class_timing)
    Path(args.output).parent.mkdir(parents=True, exist_ok=True)
    Path(args.output).write_text(json.dumps(digest, indent=2, sort_keys=True) + "\n",
                                 encoding="utf-8")
    summary = os.getenv("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as out:
            j = digest["junit"]
            out.write(f"### CI evidence: {args.suite}\n\n")
            out.write(f"- Source: `{digest['source_sha'] or 'unknown'}`; job: "
                      f"`{digest['reported_job_status']}`; phase: "
                      f"`{digest['phase']}`\n")
            out.write(f"- JUnit: {j['reports']} reports; {j['executed']} executed, "
                      f"{j['failed']} failed, {j['skipped']} skipped\n")
            if digest["timing"]["slowest_classes"]:
                top = digest["timing"]["slowest_classes"][:3]
                out.write("- Highest cumulative test-class durations (not wall time): "
                          + ", ".join(f"`{v['class']}` {v['summed_case_seconds']:.1f}s"
                                      for v in top) + "\n")
            if digest["timing"]["invalid_case_durations"]:
                out.write(f"- JUnit invalid duration fields: "
                          f"{digest['timing']['invalid_case_durations']}\n")
            if digest["failed_cases"]:
                out.write("- First failing tests (no private failure text): "
                          + ", ".join(json.dumps(c["class"] + "." + c["test"])
                                      for c in digest["failed_cases"][:5]) + "\n")
            if digest["diagnostic_hint"]:
                out.write(f"- Advisory diagnostic: `{digest['diagnostic_hint']}` (unverified cause; job remains red)\n")
            if digest["next_action"]:
                out.write(f"- Next: {digest['next_action']}\n")
            out.write("\n")
    print(json.dumps({"phase": digest["phase"], "junit": digest["junit"],
                      "evidence_executed": digest["evidence_executed"],
                      "diagnostic_hint": digest["diagnostic_hint"]}))
    # Keep bounded sanitized timing accessible from job logs even on green runs.
    # GitHub step summaries and success-only artifacts are not always accessible
    # to an integrator; this is advisory, not acceptance or wall-clock evidence.
    print("CHUNKS_TEST_TIMING: " + json.dumps(
        {key: value for key, value in digest["timing"].items() if key != "class_inventory"},
        sort_keys=True))
    for line in digest.get("safe_diagnostics", []):
        print(SAFE_DIAG_PREFIX + line)
    if rejects_unverified_green(digest, args.status, args.require_executed):
        print("::error::Required JUnit evidence absent, invalid, all-skipped or failed")
        raise SystemExit(1)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Report whether the EXACT commit has executed every required gate.

Classifies each check run as passed, failed, not executed (skipped/cancelled), pending
or not reported. A skipped, cancelled or absent gate is never a pass. The failure detail
identifies setup and native receipt resolution when the failing step establishes that
boundary. Other failures need human diagnosis. Waivers must be named and are echoed.

  python3 tools/pr_acceptance_report.py --repo gamesbyian/Chunks --sha <SHA> --profile integration
  python3 tools/pr_acceptance_report.py --fixture checks.json --profile integration
Exit 0 only when acceptable.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import sys
import urllib.request
from datetime import datetime
from pathlib import Path

CONFIG = Path(__file__).resolve().parent / "acceptance_gates.json"
PASSED, FAILED = "passed", "failed"
NOT_EXECUTED, PENDING, NOT_REPORTED = "not-executed", "pending", "not-reported"

NATIVE_WORKFLOW = ".github/workflows/native-add-instrumentation.yml"
READY_PR_WORKFLOWS = {
    NATIVE_WORKFLOW: {"build-once", "add-review-device-test (0)", "add-review-device-test (1)",
                      "verify-complete-native-add", "api29 / api29-downloads",
                      "combined / two-server-combined", "remove / remote-delete-data"},
    ".github/workflows/android-check.yml": {"build"},
    ".github/workflows/minified-smoke.yml": {"minified-smoke"},
    ".github/workflows/installed-rtorrent-magnets.yml": {"installed-magnet-lifecycle"},
}
NATIVE_EXECUTION_STEPS = {
    "build-once": "Compile immutable installed debug app/test APK pair once",
    "add-review-device-test (0)": "Run full native Add review suite from exact-source installed APKs",
    "add-review-device-test (1)": "Run full native Add review suite from exact-source installed APKs",
    "verify-complete-native-add": "Require accepted JUnit coverage and 24 real Android screenshots",
    "combined / two-server-combined": "Installed app Combined union, distinct origins and remembered reconnect",
    "remove / remote-delete-data": "Installed app Remove transfer and data, real collector and independent witness",
    "api29 / api29-downloads": "API 29 shared Downloads write, resume and seed",
}


def load_config(text: str | None = None) -> dict:
    config = json.loads(text if text is not None else CONFIG.read_text(encoding="utf-8"))
    if config.get("schema") != "chunks.acceptance-gates.v1":
        raise ValueError("unknown acceptance gate schema")
    return config


def profile_gates(config: dict, name: str) -> list[str]:
    profiles = config["profiles"]
    if name not in profiles:
        raise ValueError("unknown profile: " + name)
    profile = profiles[name]
    gates = list(profile.get("gates", []))
    if profile.get("extends"):
        gates = profile_gates(config, profile["extends"]) + gates
    return gates


def classify_check(check: dict) -> tuple[str, str]:
    status, conclusion = check.get("status"), check.get("conclusion")
    if status != "completed":
        return PENDING, str(status)
    if conclusion == "success":
        return PASSED, "success"
    if conclusion in ("skipped", "cancelled", "neutral", "stale"):
        return NOT_EXECUTED, str(conclusion)
    return FAILED, str(conclusion)


def failure_class(check: dict, config: dict) -> str:
    """Best-effort label from the first failing step; never claims a product defect."""
    steps = [s for s in check.get("steps", []) if s.get("conclusion") == "failure"]
    if not steps:
        return "needs-diagnosis (no step detail)"
    name = steps[0].get("name", "").lower()
    hints = config.get("step_hints", {})
    # Setup words describe the step's action. A mention of Downloads in an
    # installed journey is not evidence of a dependency-download failure.
    action = name.removeprefix("run actions/")
    if any(re.match(r"^" + re.escape(h.strip()) + r"\b", action) for h in hints.get("environment", [])):
        return "environment/dependency (failed step: " + steps[0]["name"] + ")"
    if (check.get("name") == "verify-complete-native-add" and
            name == "resolve newest attempt per shard, preserving every original receipt"):
        return "needs-diagnosis: shard receipt resolution (inspect the matrix attempt and its original receipts)"
    return "needs-diagnosis: product defect or test-contract drift (failed step: " + steps[0]["name"] + ")"


def evaluate(checks: list[dict], gates: list[str], config: dict, waivers: dict[str, str],
             draft: bool = False, verified_native: list[dict] | None = None) -> dict:
    # Exact, explicitly enumerated aliases for reusable installed jobs. Do not
    # match arbitrary suffixes or treat a successful coordinator as test proof.
    aliases = {"combined / two-server-combined": "two-server-combined",
               "remove / remote-delete-data": "remote-delete-data",
               "protocol / installed-protocol-client": "installed-protocol-client",
               "api29 / api29-downloads": "api29-downloads",
               "resume / installed-resume-death (29)": "installed-resume-death (29)",
               "resume / installed-resume-death (35)": "installed-resume-death (35)"}
    grouped: dict[str, list[dict]] = {}
    for check in checks:
        name = aliases.get(check["name"], check["name"])
        grouped.setdefault(name, []).append(check)
    verified_native = verified_native or []
    # GitHub reports a wholly skipped reusable call under the caller job ID,
    # with no child check (observed on draft runs 45565806452 and 45565309738).
    # A newer such check must invalidate an older successful child. A caller
    # summary is never positive execution evidence for its child.
    parents = {"two-server-combined": "combined",
               "remote-delete-data": "remove",
               "installed-protocol-client": "protocol",
               "api29-downloads": "api29",
               "installed-resume-death (29)": "resume",
               "installed-resume-death (35)": "resume"}

    def newest(candidates):
        if not candidates:
            return None
        workflows = [
            re.fullmatch(r"https://github\.com/[^/]+/[^/]+/actions/runs/([0-9]+)/job/[0-9]+",
                         check.get("details_url") or "")
            for check in candidates
        ]
        if all(workflows):
            return max(zip(workflows, candidates),
                       key=lambda pair: (int(pair[0][1]), pair[1].get("id", 0)))[1]
        return max(candidates, key=lambda check: check.get("id", 0))

    by_name = {name: newest(candidates) for name, candidates in grouped.items()}
    rows, blockers = [], []
    for gate in gates:
        if gate in waivers:
            rows.append({"gate": gate, "state": "waived", "detail": waivers[gate]})
            continue
        # A skipped matrix job may appear without its numeric shard suffix.
        # Compare exact child and parent checks by the same newest-run order,
        # rather than letting a stale exact-name success hide a later skip.
        parent_names = {parents.get(gate), re.sub(r" \(\d+\)$", "", gate)} - {None, gate}
        candidates = [*grouped.get(gate, ())]
        for parent in sorted(parent_names):
            candidates.extend(grouped.get(parent, ()))
        check = newest(candidates)
        if check is None:
            state, detail = NOT_REPORTED, "no check run with this name on this commit"
        else:
            state, detail = classify_check(check)
            if aliases.get(check["name"], check["name"]) != gate:
                if state == PASSED:
                    state, detail = NOT_REPORTED, "caller or matrix summary succeeded without exact child execution"
                else:
                    detail += "; caller or matrix summary, no exact child execution"
            if state == FAILED:
                detail += "; " + failure_class(check, config)
        if state in (NOT_EXECUTED, NOT_REPORTED):
            executed = newest([job for job in verified_native if aliases.get(job["name"], job["name"]) == gate])
            if executed is not None:
                # A skipped caller or child never executed. Pending, failed, or
                # canceled newer work remains a blocker even if a skip follows it.
                later = [job for job in candidates if newest([executed, job]) is job]
                harmless = all(job["status"] == "completed" and job["conclusion"] == "skipped"
                               for job in later if job.get("id") != executed["id"])
                if harmless:
                    state, detail = PASSED, f"exact gate execution in native run {executed['run_id']}, attempt {executed['run_attempt']}"
        rows.append({"gate": gate, "state": state, "detail": detail})
        if state != PASSED:
            blockers.append(gate)
    if draft:
        blockers.append("(pull request is a draft: heavy gates are skipped until it is ready)")
    return {"rows": rows, "blockers": blockers, "acceptable": not blockers,
            "unlisted": sorted(set(by_name) - set(gates))}


def render(report: dict, sha: str, profile: str) -> str:
    lines = [f"Acceptance report for exact commit {sha} (profile: {profile})", ""]
    for row in report["rows"]:
        lines.append(f"  {row['state'].upper():13} {row['gate']}  [{row['detail']}]")
    if report["unlisted"]:
        lines += ["", "Other checks on this commit (not part of the profile): " + ", ".join(report["unlisted"])]
    if report["acceptable"]:
        verdict = ("ACCEPTABLE with explicit waivers: all non-waived gates passed."
                   if any(row["state"] == "waived" for row in report["rows"])
                   else "ACCEPTABLE: every required gate executed and passed on this exact commit.")
    else:
        verdict = "NOT ACCEPTABLE. Blocking: " + "; ".join(report["blockers"])
    lines += ["", verdict]
    lines.append("Skipped, cancelled or absent gates are not passes; emulator results are not physical-device evidence.")
    return "\n".join(lines)


def _get(url: str):
    request = urllib.request.Request(url, headers={"Accept": "application/vnd.github+json",
                                                   "User-Agent": "chunks-acceptance-report"})
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if token:
        request.add_header("Authorization", "Bearer " + token)
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def immutable_sha(value: str) -> bool:
    return bool(re.fullmatch(r"[0-9a-fA-F]{40}", value))


def fetch_checks(repo: str, sha: str) -> list[dict]:
    if not immutable_sha(sha):
        raise ValueError("Live acceptance requires a full immutable commit SHA")
    checks, page, expected = [], 1, None
    seen_ids = set()
    while True:
        # Include earlier executions so evaluate() can compare exact child
        # and unexpanded caller results across workflow runs and attempts.
        data = _get(f"https://api.github.com/repos/{repo}/commits/{sha}/check-runs?filter=all&per_page=100&page={page}")
        total, batch = data["total_count"], data["check_runs"]
        if type(total) is not int or total < 0 or not isinstance(batch, list):
            raise ValueError("Invalid check-run page metadata")
        if expected is None:
            expected = total
        if total != expected:
            raise ValueError("Check-run inventory changed during pagination; fetch again")
        for check in batch:
            if not isinstance(check, dict) or check.get("head_sha") != sha.lower():
                raise ValueError("Check-run source does not match the requested exact commit")
            identity = check.get("id")
            if type(identity) is not int or identity <= 0 or identity in seen_ids:
                raise ValueError("Missing or duplicate check-run identity")
            seen_ids.add(identity)
        checks.extend(batch)
        if len(checks) > expected:
            raise ValueError("Check-run page exceeded declared inventory")
        if len(checks) == expected:
            return checks
        if not batch:
            raise ValueError("Incomplete check-run inventory; no acceptance verdict")
        page += 1


def attach_steps(repo: str, checks: list[dict]) -> None:
    for check in checks:
        if classify_check(check)[0] != FAILED:
            continue
        match = re.search(r"/job/(\d+)", check.get("details_url") or "")
        if match:
            try:
                check["steps"] = _get(f"https://api.github.com/repos/{repo}/actions/jobs/{match.group(1)}").get("steps", [])
            except Exception:  # step detail is advisory only
                check["steps"] = []


def require_current_ready_native_source(repo: str, sha: str, pr_number: int, run: dict) -> None:
    api = f"https://api.github.com/repos/{repo}"
    pull = _get(f"{api}/pulls/{pr_number}")
    current_head = pull.get("head") or {}
    current_base = pull.get("base") or {}
    base_sha = current_base.get("sha") or ""
    merge_sha = pull.get("merge_commit_sha") or ""
    if (pull.get("number") != pr_number or pull.get("state") != "open" or pull.get("draft") is not False or
            current_head.get("sha") != sha or current_base.get("ref") != "main" or
            not re.fullmatch(r"[0-9a-f]{40}", base_sha) or not re.fullmatch(r"[0-9a-f]{40}", merge_sha)):
        raise ValueError("Ready native execution requires the current exact head of an open ready main pull request")
    pulls = run.get("pull_requests") or []
    if len(pulls) != 1:
        raise ValueError("Ready native execution must identify one exact pull request")
    observed = pulls[0]
    if (observed.get("number") != pr_number or (observed.get("head") or {}).get("sha") != sha or
            (observed.get("base") or {}).get("ref") != "main" or (observed.get("base") or {}).get("sha") != base_sha):
        raise ValueError("Ready native execution must match the current pull request head and base")
    merge = _get(f"{api}/git/commits/{merge_sha}")
    parents = [parent.get("sha") for parent in merge.get("parents", [])]
    if (merge.get("sha") != merge_sha or parents != [base_sha, sha] or
            not re.fullmatch(r"[0-9a-f]{40}", (merge.get("tree") or {}).get("sha") or "")):
        raise ValueError("Ready native execution requires the current verified synthetic merge identity")


def fetch_verified_native_execution(
        repo: str, sha: str, run_id: int, pr_number: int | None = None) -> list[dict]:
    """Read only executed gates from one successful, exact-source native run."""
    base = f"https://api.github.com/repos/{repo}/actions/runs/{run_id}"
    run = _get(base)
    attempt = run.get("run_attempt")
    event = "workflow_dispatch" if pr_number is None else "pull_request"
    if (run.get("id") != run_id or run.get("head_sha") != sha.lower() or
            (run.get("head_repository") or {}).get("full_name") != repo or
            run.get("path") != NATIVE_WORKFLOW or run.get("event") != event or
            run.get("status") != "completed" or run.get("conclusion") != "success" or
            type(attempt) is not int or attempt <= 0):
        raise ValueError("Native execution must be a successful same-repository run of the declared event on the exact SHA")
    if pr_number is not None:
        require_current_ready_native_source(repo, sha.lower(), pr_number, run)
    data = _get(base + f"/attempts/{attempt}/jobs?per_page=100")
    jobs = data.get("jobs", [])
    if not jobs or len(jobs) != data.get("total_count"):
        raise ValueError("Native execution has incomplete job inventory")

    checked = []
    seen = set()
    for job in jobs:
        identity = job.get("id")
        if (type(identity) is not int or identity <= 0 or identity in seen or
                job.get("run_id") != run_id or job.get("run_attempt") != attempt or
                job.get("head_sha") != sha.lower() or job.get("status") != "completed"):
            raise ValueError("Native execution has an unverified job identity")
        seen.add(identity)
        step_name = NATIVE_EXECUTION_STEPS.get(job["name"])
        if step_name and job.get("conclusion") == "success":
            executed = [step for step in job.get("steps", []) if step.get("name") == step_name]
            if len(executed) != 1 or executed[0].get("conclusion") != "success":
                raise ValueError("Native execution lacks its required executed step")
            checked.append(dict(job, details_url=f"https://github.com/{repo}/actions/runs/{run_id}/job/{identity}"))
    if not checked:
        raise ValueError("Native execution did not execute any recognized gate")
    if pr_number is not None and not {
            "build-once", "add-review-device-test (0)", "add-review-device-test (1)", "verify-complete-native-add"
    } <= {job["name"] for job in checked}:
        raise ValueError("Ready native execution requires the producer, both shards and the complete verifier")
    return checked


def exclude_superseded_native_pr_run(repo: str, sha: str, checks: list[dict], run_id: int) -> list[dict]:
    """Exclude one disclosed duplicate that stopped before building or installed execution."""
    base = f"https://api.github.com/repos/{repo}/actions/runs/{run_id}"
    run = _get(base)
    if (run.get("id") != run_id or run.get("head_sha") != sha.lower() or
            run.get("path") != NATIVE_WORKFLOW or
            run.get("event") != "pull_request" or run.get("run_attempt") != 1 or
            run.get("status") != "completed" or run.get("conclusion") != "cancelled"):
        raise ValueError("Superseded run must be a first-attempt cancelled native PR run on this exact SHA")

    inventory = _get(base + "/attempts/1/jobs?per_page=100")
    jobs = inventory.get("jobs", [])
    if not jobs or len(jobs) != inventory.get("total_count"):
        raise ValueError("Superseded run job inventory is incomplete")
    if any(job.get("head_sha") != sha.lower() or job.get("run_id") != run_id or
           job.get("run_attempt") != 1 or job.get("status") != "completed" for job in jobs):
        raise ValueError("Superseded run job identity or terminal state is unverified")

    builders = [job for job in jobs if job["name"] == "build-once"]
    if len(builders) != 1 or builders[0].get("conclusion") != "cancelled":
        raise ValueError("Superseded run must have stopped before immutable APK compilation")
    builder = builders[0]
    steps = builder.get("steps")
    if not isinstance(steps, list):
        raise ValueError("Superseded run build step inventory is unverified")
    compile_steps = [step.get("conclusion") for step in steps
                     if step.get("name") == "Compile immutable installed debug app/test APK pair once"]
    # GitHub can create a canceled build job before assigning a runner or emitting steps.
    unallocated = (steps == [] and type(builder.get("runner_id")) is int and
                   builder["runner_id"] == 0 and builder.get("runner_name") == "")
    if not unallocated and compile_steps != ["skipped"]:
        raise ValueError("Superseded run must have stopped before immutable APK compilation")
    for job in jobs:
        if job["name"] in ("select", "build-once"):
            continue
        if job["name"] == "verify-complete-native-add" and job.get("conclusion") == "failure":
            expected = "Resolve newest attempt per shard, preserving every original receipt"
            failures = [step.get("name") for step in job.get("steps", []) if step.get("conclusion") == "failure"]
            if failures == [expected]:
                continue
        if (job.get("conclusion") not in ("skipped", "cancelled") or
                any(step.get("conclusion") not in ("skipped", "cancelled") for step in job.get("steps", []))):
            raise ValueError("Superseded run contains executed or unverified evidence jobs")

    artifacts = _get(base + "/artifacts?per_page=1")
    if artifacts.get("total_count") != 0 or artifacts.get("artifacts") != []:
        raise ValueError("Superseded run contains artifacts or its artifact inventory is unverified")

    check_links = {f"https://github.com/{repo}/actions/runs/{run_id}/job/{job['id']}" for job in jobs}
    remaining = [check for check in checks if check.get("details_url") not in check_links]
    if len(remaining) == len(checks):
        raise ValueError("No exact-source checks matched the disclosed superseded run")
    return remaining


def exclude_skipped_draft_run(repo: str, sha: str, checks: list[dict],
                             pr_number: int, ready_id: int, skipped_id: int) -> list[dict]:
    """Remove one proven unallocated draft snapshot older than the actual ready execution."""
    api = f"https://api.github.com/repos/{repo}"
    pull = _get(f"{api}/pulls/{pr_number}")
    if (pull.get("number"), pull.get("state"), pull.get("draft"),
            pull.get("head", {}).get("sha"), pull.get("base", {}).get("ref")) != (
            pr_number, "open", False, sha, "main"):
        raise ValueError("Ready recovery requires the current exact head of an open ready pull request")

    def pull_run(run_id, suffix=""):
        run = _get(f"{api}/actions/runs/{run_id}{suffix}")
        pulls = run.get("pull_requests", [])
        if (run.get("id") != run_id or run.get("head_sha") != sha
                or (run.get("head_repository") or {}).get("full_name") != repo
                or run.get("event") != "pull_request" or run.get("status") != "completed"
                or len(pulls) != 1 or pulls[0].get("number") != pr_number
                or pulls[0].get("head", {}).get("sha") != sha
                or pulls[0].get("base", {}).get("ref") != "main"):
            raise ValueError("Ready recovery must use completed runs of the same exact pull request")
        return run

    ready = pull_run(ready_id)
    first_attempt = pull_run(ready_id, "/attempts/1")
    skipped = pull_run(skipped_id)
    attempt = ready.get("run_attempt")
    workflow = ready.get("path")
    if (ready_id >= skipped_id or workflow not in READY_PR_WORKFLOWS
            or first_attempt.get("path") != workflow or skipped.get("path") != workflow
            or type(attempt) is not int or attempt < 2 or ready.get("conclusion") != "success"
            or first_attempt.get("run_attempt") != 1 or first_attempt.get("conclusion") != "cancelled"
            or skipped.get("run_attempt") != 1 or skipped.get("conclusion") != "skipped"):
        raise ValueError("Ready recovery requires a successful rerun and a wholly skipped matching workflow")
    timestamp_format = "%Y-%m-%dT%H:%M:%SZ"
    if datetime.strptime(ready.get("run_started_at") or "", timestamp_format) <= datetime.strptime(
            skipped.get("updated_at") or "", timestamp_format):
        raise ValueError("The successful ready attempt must have started after the skipped snapshot ended")
    ready_prefix = f"https://github.com/{repo}/actions/runs/{ready_id}/job/"
    executed = {check.get("name") for check in checks
                if (check.get("details_url") or "").startswith(ready_prefix)
                and check.get("head_sha") == sha and check.get("status") == "completed"
                and check.get("conclusion") == "success"}
    if not READY_PR_WORKFLOWS[workflow] <= executed:
        raise ValueError("The ready workflow must report every required executed check for its scope")

    def unallocated_jobs(run_id, conclusions):
        data = _get(f"{api}/actions/runs/{run_id}/attempts/1/jobs?per_page=100")
        jobs = data.get("jobs", [])
        if not jobs or len(jobs) != data.get("total_count"):
            raise ValueError("Incomplete job inventory for ready recovery")
        job_ids = {job.get("id") for job in jobs}
        if (len(job_ids) != len(jobs) or any(type(job_id) is not int or job_id <= 0 for job_id in job_ids)
                or any(job.get("head_sha") != sha or job.get("run_id") != run_id
                       or job.get("run_attempt") != 1 or job.get("status") != "completed"
                       or job.get("conclusion") not in conclusions or job.get("steps") != []
                       or job.get("runner_id") not in (None, 0) for job in jobs)):
            raise ValueError("Ready recovery found allocated or unverified jobs in an earlier run")
        return {f"https://github.com/{repo}/actions/runs/{run_id}/job/{job_id}" for job_id in job_ids}

    unallocated_jobs(ready_id, {"cancelled", "skipped"})
    skipped_links = unallocated_jobs(skipped_id, {"skipped"})
    artifacts = _get(f"{api}/actions/runs/{skipped_id}/artifacts?per_page=1")
    if artifacts.get("total_count") != 0 or artifacts.get("artifacts") != []:
        raise ValueError("Skipped draft workflow has artifacts or its artifact inventory is incomplete")
    skipped_checks = [check for check in checks if check.get("details_url") in skipped_links]
    if (not skipped_checks or any(check.get("head_sha") != sha or check.get("status") != "completed"
                                  or check.get("conclusion") != "skipped" for check in skipped_checks)):
        raise ValueError("Ready recovery cannot identify an exclusively skipped exact-source placeholder")
    return [check for check in checks if check.get("details_url") not in skipped_links]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--repo", default="gamesbyian/Chunks")
    parser.add_argument("--sha")
    parser.add_argument("--fixture", help="JSON file with a check_runs list (offline)")
    parser.add_argument("--profile", default="integration")
    parser.add_argument("--draft", action="store_true", help="the pull request is still a draft")
    parser.add_argument("--superseded-native-pr-run", type=int, metavar="RUN_ID",
                        help="disclose one cancelled native PR duplicate that stopped before build and execution")
    parser.add_argument("--native-execution", type=int, action="append", default=[], metavar="RUN_ID",
                        help="verify a successful exact-source manual native run when another scope skipped its gates")
    parser.add_argument("--native-ready-execution", action="append", default=[], metavar="PR:RUN_ID",
                        help="verify an exact ready native run when later manual scopes skipped its executed gates")
    parser.add_argument("--ready-pr-recovery", action="append", default=[], metavar="PR:READY_RUN:SKIPPED_RUN",
                        help="verify an unallocated draft snapshot superseded by a later-started exact ready rerun")
    parser.add_argument("--waive", action="append", default=[], metavar="GATE=REASON",
                        help="explicit named waiver; echoed in the report")
    args = parser.parse_args(argv)
    config = load_config()
    waivers = {}
    for item in args.waive:
        gate, _, reason = item.partition("=")
        if not reason.strip():
            parser.error("a waiver needs a reason: GATE=REASON")
        waivers[gate] = reason.strip()
    verified_native = []
    if args.fixture:
        if args.native_execution or args.native_ready_execution or args.ready_pr_recovery:
            parser.error("Execution attribution requires live GitHub evidence")
        if args.superseded_native_pr_run is not None:
            parser.error("Superseded native PR run attribution requires live GitHub evidence")
        checks = json.loads(Path(args.fixture).read_text(encoding="utf-8"))["check_runs"]
        sha = args.sha or "(fixture)"
    else:
        if not args.sha or not immutable_sha(args.sha):
            parser.error("--sha must be a full immutable 40-hex commit SHA")
        try:
            checks, sha = fetch_checks(args.repo, args.sha), args.sha
            recovered = []
            for recovery in args.ready_pr_recovery:
                if args.draft or not re.fullmatch(r"[1-9]\d*:[1-9]\d*:[1-9]\d*", recovery):
                    raise ValueError("Ready recovery requires PR:READY_RUN:SKIPPED_RUN for an open ready PR")
                pr_number, ready_id, skipped_id = map(int, recovery.split(":"))
                checks = exclude_skipped_draft_run(args.repo, sha, checks, pr_number, ready_id, skipped_id)
                recovered.append((ready_id, skipped_id))
            if args.superseded_native_pr_run is not None:
                if args.superseded_native_pr_run <= 0:
                    raise ValueError("Superseded native PR run ID must be positive")
                checks = exclude_superseded_native_pr_run(args.repo, sha, checks, args.superseded_native_pr_run)
            for run_id in dict.fromkeys(args.native_execution):
                if run_id <= 0:
                    raise ValueError("Native execution run ID must be positive")
                verified_native.extend(fetch_verified_native_execution(args.repo, sha, run_id))
            for execution in dict.fromkeys(args.native_ready_execution):
                if args.draft or not re.fullmatch(r"[1-9]\d*:[1-9]\d*", execution):
                    raise ValueError("Ready native execution requires PR:RUN_ID for an open ready PR")
                pr_number, run_id = map(int, execution.split(":"))
                verified_native.extend(fetch_verified_native_execution(args.repo, sha, run_id, pr_number=pr_number))
        except ValueError as exc:
            parser.error(str(exc))
        attach_steps(args.repo, checks)
        for ready_id, skipped_id in recovered:
            print(f"Exact ready run {ready_id} executed after verified unallocated skipped run {skipped_id}")
    report = evaluate(checks, profile_gates(config, args.profile), config, waivers, args.draft, verified_native)
    if args.fixture:
        print("OFFLINE FIXTURE: synthetic input, not live commit acceptance evidence.")
    if args.superseded_native_pr_run is not None:
        print(f"Superseded native PR run {args.superseded_native_pr_run} verified cancelled before build and installed execution")
    print(render(report, sha, args.profile))
    return 0 if report["acceptable"] else 1


if __name__ == "__main__":
    sys.exit(main())

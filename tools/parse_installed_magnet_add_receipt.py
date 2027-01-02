#!/usr/bin/env python3
"""Sanitized, exhaustive installed Android two-magnet acceptance receipt.

Read test runner protocol markers only. Never copy raw instrumentation
output, exception messages, protected URL, credentials or tracker values.
"""
import argparse
import json
import os
from pathlib import Path
import re

SOURCES = ("magnet", "magnet2")
CANDIDATE_GROUPS = (("magnet", "magnet3", "magnet5"), ("magnet2", "magnet4"))
CANDIDATES = tuple(source for group in CANDIDATE_GROUPS for source in group)
PHASES = ("preflight", "review", "ui-verified", "registered",
          "readback-error", "metadata", "metadata-already-resolved", "peer-progress", "bytes-verified",
          "ui-progress", "stopped", "restarted", "resumed-traffic", "completed-at-stop", "ui-controls", "removed", "passed", "uncertain", "already-present", "fixture-precompleted")
FAILURE_TYPES = {
    "AssertionError", "IllegalStateException", "IllegalArgumentException",
    "SocketTimeoutException", "ConnectException", "IOException", "ComposeTimeoutException",
    "ComposeNotIdleException", "PerformException", "NullPointerException", "SecurityException",
    # Network failures that otherwise collapse into OtherFailure (live run 43759727012
    # failed its first read-only RPC in 14 s with an unlisted class). Names only.
    "SocketException", "SSLHandshakeException", "SSLException", "EOFException",
    "UnknownHostException", "ProtocolException", "SSLPeerUnverifiedException",
}


def parse(raw, exit_code, env=None):
    env = os.environ if env is None else env
    controlled = env.get("CHUNKS_CONTROLLED_PEER") == "1"
    disposable = env.get("CHUNKS_DISPOSABLE") == "1"
    public = env.get("CHUNKS_PUBLIC_DISCOVERY") == "1"
    has_negative = controlled and disposable and not public
    sources = (("magnet0",) + CANDIDATES if has_negative else CANDIDATES) if controlled else SOURCES
    phases = {source: {name: 0 for name in PHASES} for source in sources}
    observed_hashes = {source: set() for source in sources}
    traffic = {source: {} for source in sources}
    traffic_counts = {source: {"initial": 0, "resumed": 0} for source in sources}
    stall_diagnostics = {source: None for source in sources}
    current_case = None
    current_class = None
    cases = []
    case_results = []
    peerless_hashes = set()
    peerless = 0
    app_stages, negative_stages, source_frames = [], [], []
    terminal_count = 0
    expected_cases = {"installedAppAddsOneSyntheticMagnetAtAVerifiedServerPlace"} if controlled else {
        "installedMagnetAddResolvesMetadataAndReceivesVerifiedPeerBytes",
        "installedAlternateMagnetResolvesMetadataAndReceivesVerifiedPeerBytes",
    }
    known_cases = expected_cases | {"installedMagnetAddResolvesMetadataAndReceivesVerifiedPeerBytes",
        "installedAlternateMagnetResolvesMetadataAndReceivesVerifiedPeerBytes"}
    expected_test_count = 1 if controlled else 2
    runner = {"started_tests": 0, "passed_tests": 0, "failed_tests": 0,
              "total_test_end_codes": 0, "runner_finished": False,
              "exception_classes": []}
    allow = re.compile(r"^INSTRUMENTATION_STATUS: chunks_real_add_stage=(magnet[02345]?)-([a-z-]+)$")
    hashes = re.compile(r"^INSTRUMENTATION_STATUS: chunks_real_add_hash_(magnet[02345]?)=([a-f0-9]{40})$")
    for line in raw.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: class="):
            candidate_class = line.split("class=", 1)[1]
            current_class = candidate_class if candidate_class in {
                "io.github.gamesbyian.chunks.SeedhostAndroidAddUiInstrumentedTest",
                "io.github.gamesbyian.chunks.SeedhostAndroidRealTransferAddInstrumentedTest"} else None
        if line.startswith("INSTRUMENTATION_STATUS: test="):
            candidate = line.split("test=", 1)[1]
            current_case = candidate if candidate in known_cases else None
        if line in ("INSTRUMENTATION_STATUS_CODE: 0", "INSTRUMENTATION_STATUS_CODE: -2", "INSTRUMENTATION_STATUS_CODE: -3"):
            cases.append(current_case)
            case_results.append({"class": current_class, "name": current_case, "outcome": "passed" if line.endswith(": 0") else "failed"})
        app_stage = re.fullmatch(r"INSTRUMENTATION_STATUS: chunks_real_add_app_stage=(runner-ready|connect-click-attempt|connect-submitted|queue|add-open-requested|add-open|magnet-entered|native-default-ready|native-place-awaits-metadata|place-ready|additional-options|artwork-heading|artwork-choice|artwork-optout-(?:clicked|still-on|disabled|unreadable)|artwork-ready-(?:absent|duplicate|disabled|hidden|unknown)|review-click|review-open|add-review|add-submitted|add-registered|metadata-already-resolved|combined-details|read-only-exhausted|click-[a-z0-9-]{1,40})", line)
        if app_stage:
            app_stages.append(app_stage.group(1))
        negative_stage = re.fullmatch(r"INSTRUMENTATION_STATUS: chunks_real_add_negative_stage=(preflight|registered|add-ui-truthful|transfers-ui-truthful|removed)", line)
        if negative_stage:
            negative_stages.append(negative_stage.group(1))
        negative_hash = re.fullmatch(r"INSTRUMENTATION_STATUS: chunks_real_add_hash_negative=([a-f0-9]{40})", line)
        if negative_hash:
            peerless_hashes.add(negative_hash.group(1))
        if line == "INSTRUMENTATION_STATUS: chunks_real_add_negative=peerless-ui-and-cleanup-passed":
            peerless += 1
        if line == "INSTRUMENTATION_CODE: -1":
            terminal_count += 1
        sample = re.fullmatch(r"INSTRUMENTATION_STATUS: chunks_real_add_traffic_(magnet[02345]?)_(initial|resumed)=([0-9,]{1,120})", line)
        if sample and sample.group(1) in traffic:
            values = sample.group(3).split(",")
            if len(values) == 5 and all(v.isdecimal() and 0 <= int(v) < 2**63 for v in values):
                traffic_counts[sample.group(1)][sample.group(2)] += 1
                traffic[sample.group(1)][sample.group(2)] = dict(zip(
                    ("received", "verified", "expected", "peers", "rate"), map(int, values)))
        diagnostic = re.fullmatch(
            r"INSTRUMENTATION_STATUS: chunks_real_add_diagnostic_(magnet[02345]?)="
            r"(state=[01],active=[01],open=[01],phase=[0-3x],"
            r"hashfailed=[01x],hashing=[01x],meta=[01x],"
            r"message=(?:none|storage|tracker-or-network|hash-check|other|unknown)|unavailable)",
            line)
        if diagnostic and diagnostic.group(1) in stall_diagnostics:
            stall_diagnostics[diagnostic.group(1)] = diagnostic.group(2)
        frame = re.fullmatch(r"\s*at [A-Za-z0-9_.$<>]+\((MainActivityRealMagnetJourney|SeedhostAndroidAddUiInstrumentedTest|VerifiedAddScreen|RTorrentRemote|TransferLifecycleControl)\.kt:([0-9]{1,5})\)", line)
        if frame and len(source_frames) < 8 and 0 < int(frame.group(2)) <= 10000:
            source_frames.append({"file": frame.group(1) + ".kt", "line": int(frame.group(2))})
        identity = hashes.fullmatch(line)
        if identity and identity.group(1) in observed_hashes:
            observed_hashes[identity.group(1)].add(identity.group(2))
        match = allow.fullmatch(line)
        if match and match.group(1) in phases and match.group(2) in PHASES:
            phases[match.group(1)][match.group(2)] += 1
        if line == "INSTRUMENTATION_STATUS_CODE: 1":
            runner["started_tests"] += 1
        if line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            result_code = line.split(": ", 1)[1]
            if result_code in ("0", "-2", "-3"):
                runner["total_test_end_codes"] += 1
                runner["passed_tests" if result_code == "0" else "failed_tests"] += 1
        if line == "INSTRUMENTATION_CODE: -1":
            runner["runner_finished"] = True
        # The *first* exception class is allowable; never print the stack.
        if line.startswith("INSTRUMENTATION_STATUS: stack="):
            first = line.split("stack=", 1)[1].split(":", 1)[0].rsplit(".", 1)[-1]
            runner["exception_classes"].append(
                first if first in FAILURE_TYPES else "OtherFailure"
            )
    per_source = {}
    for source in sources:
        counts = phases[source]
        per_source[source] = {
            "source_id": ({"magnet0": "disposable-precompleted-negative", "magnet": "debian-arm64", "magnet3": "debian-amd64", "magnet5": "debian-ppc64el", "magnet2": "blender-sintel", "magnet4": "blender-big-buck-bunny"}[source] if controlled else
                          ("ubuntu-25.10-live-server" if source == "magnet" else "ubuntu-25.10-desktop")),
            "traffic": traffic[source],
            "traffic_sample_counts": traffic_counts[source],
            "read_only_stall_diagnostic": stall_diagnostics[source],
            "phase_counts": counts,
            "first_unverified_checkpoint": next((stage for stage in
                ("preflight", "review", "ui-verified", "registered", "metadata", "peer-progress", "bytes-verified", "restarted", "passed")
                if counts[stage] != 1), None),
            "exact_infohash": next(iter(observed_hashes[source])) if len(observed_hashes[source]) == 1 else None,
            "hash_receipt": "confirmed" if len(observed_hashes[source]) == 1 else
                            "missing" if not observed_hashes[source] else "conflicting",
            "metadata_verified": counts["metadata"] == 1,
            "real_peer_received": counts["peer-progress"] == 1,
            "piece_verified": counts["bytes-verified"] == 1,
            "restarted": counts["restarted"] == 1,
            "passed": counts["passed"] == 1,
            "cleanup": "verified-by-test" if counts["passed"] == 1 else
                       "verified-by-exact-readback" if counts["removed"] == 1 else
                       "uncertain" if counts["uncertain"] else "not-proven",
        }
    complete = (exit_code == 0 and runner["runner_finished"] and
                runner["started_tests"] == runner["passed_tests"] == expected_test_count and
                runner["failed_tests"] == 0 and
                runner["total_test_end_codes"] == expected_test_count and
                len(set.union(*observed_hashes.values())) == len(sources) and
                all(x["hash_receipt"] == "confirmed" for x in per_source.values()))
    if not controlled:
        complete = complete and all(
                    x["passed"] and x["piece_verified"] and x["restarted"]
                    and x["metadata_verified"] and x["real_peer_received"]
                    and x["cleanup"] == "verified-by-test"
                    for x in per_source.values())
    if controlled:
        # A complete installed journey must prove read-only navigation through
        # exact authenticated Combined Details and back, not merely the
        # source/peer/Remove controls. This bounded status is emitted once,
        # after the actual screen assertions and nonmutation readback.
        complete = complete and app_stages.count("combined-details") == 1
        complete = complete and peerless == 1 and terminal_count == 1 and set(cases) == expected_cases and len(cases) == expected_test_count
        complete = complete and len(peerless_hashes) == 1 and not (peerless_hashes & set.union(*observed_hashes.values()))
        complete = complete and all(c["class"] == "io.github.gamesbyian.chunks.SeedhostAndroidAddUiInstrumentedTest" for c in case_results)
        complete = complete and all(negative_stages.count(stage) == 1 for stage in
            ("preflight", "registered", "add-ui-truthful", "transfers-ui-truthful", "removed"))
        def precompleted(item):
            return (item["phase_counts"]["fixture-precompleted"] == 1 and
                item["phase_counts"]["removed"] == 1 and
                item["phase_counts"]["uncertain"] == 0 and
                item["phase_counts"]["passed"] == 0 and
                all(item["phase_counts"][stage] == 1 for stage in
                    ("preflight", "review", "ui-verified", "registered", "metadata")) and
                all(item["phase_counts"][stage] == 0 for stage in
                    ("peer-progress", "bytes-verified", "ui-progress", "stopped", "restarted", "ui-controls", "already-present")) and
                item["traffic_sample_counts"] == {"initial": 1, "resumed": 0} and
                item["traffic"].get("initial", {}).get("received") == 0 and
                item["traffic"].get("initial", {}).get("expected", 0) > 0 and
                item["traffic"]["initial"].get("verified") == item["traffic"]["initial"]["expected"])
        if has_negative:
            complete = complete and precompleted(per_source["magnet0"])
        def skipped(item):
            return (item["phase_counts"]["already-present"] == 1 and
                    sum(item["phase_counts"].values()) == 1) or precompleted(item)

        def unused(item):
            return sum(item["phase_counts"].values()) == 0 and not item["traffic"]

        for group in CANDIDATE_GROUPS:
            # Candidates are tried in order: every one before the single passing
            # candidate was skipped (an existing session or precompleted payload),
            # and every one after it was never touched.
            items = [per_source[source] for source in group]
            passing = [index for index, item in enumerate(items) if item["passed"]]
            complete = complete and len(passing) == 1 and \
                all(skipped(item) for item in items[:passing[0]]) and \
                all(unused(item) for item in items[passing[0] + 1:])
        for source in sources:
            if not per_source[source]["passed"]:
                continue
            initial, resumed = (traffic[source].get(phase, {}) for phase in ("initial", "resumed"))
            complete = complete and traffic_counts[source] == {"initial": 1, "resumed": 1}
            complete = complete and all(phases[source][stage] == 0 for stage in
                ("already-present", "fixture-precompleted", "uncertain", "readback-error"))
            complete = complete and all(phases[source][stage] == 1 for stage in
                ("preflight", "review", "ui-verified", "registered", "metadata", "peer-progress",
                 "bytes-verified", "ui-progress", "stopped", "restarted", "ui-controls", "removed", "passed")) and bool(initial and resumed)
            if initial and resumed:
                grew = (phases[source]["resumed-traffic"] == 1 and phases[source]["completed-at-stop"] == 0 and
                    0 < initial["verified"] < initial["expected"] == resumed["expected"] and
                    0 < initial["received"] < resumed["received"] and initial["verified"] < resumed["verified"])
                finished = (public and phases[source]["completed-at-stop"] == 1 and phases[source]["resumed-traffic"] == 0 and
                    0 < initial["verified"] <= initial["expected"] == resumed["expected"] == resumed["verified"] and
                    0 < initial["received"] <= resumed["received"])
                complete = complete and (grew or finished)
    https = env.get("CHUNKS_HTTPS_ADD") == "1"
    https_reviews = {source: len(re.findall(
        r"^INSTRUMENTATION_STATUS: chunks_https_review=" + source + r"$", raw, re.MULTILINE))
        for source in CANDIDATES}
    if https:
        complete = complete and controlled and all(
            https_reviews[source] == 1 for source in CANDIDATES if per_source[source]["passed"])
        complete = complete and all(count <= 1 for count in https_reviews.values())
    elif any(https_reviews.values()):
        complete = False
    return {
        "schema_version": 1, "source_sha": env.get("GITHUB_SHA"),
        "source_intake": "https-fetch-review" if https else "magnet",
        "https_review_counts": https_reviews,
        "entry_path": "actual MainActivity Connect, Add, Transfers lifecycle and Remove" if controlled else "production Add composable",
        "controlled_real_peer": controlled and not public, "public_peer_discovery": controlled and public,
        "peerless_negative_passed": peerless == 1,
        "safe_failure_source_frames": source_frames,
        "app_stage_evidence": app_stages, "negative_stage_evidence": negative_stages,
        "actual_case_identities": cases, "actual_case_results": case_results, "terminal_count": terminal_count,
        "peerless_negative_hash": next(iter(peerless_hashes)) if len(peerless_hashes) == 1 else None,
        "environment": "disposable" if env.get("CHUNKS_DISPOSABLE") == "1" else "approved-development-Seedhost",
        "runtime_seconds": env.get("CHUNKS_ACCEPTANCE_RUNTIME_SECONDS"),
        "run_id": env.get("GITHUB_RUN_ID"), "tier": "API35-installed-emulator-live-rTorrent",
        "result": "passed" if complete else "failed-or-inconclusive",
        "runner": runner, "sources": per_source,
        "previous_torrent_positive_run": 41363266446,
        "physical_device_proven": False,
        "known_evidence_gap": None if complete else
            "At least one required magnet, metadata, peer, restart or cleanup receipt missing",
        "security_note": "No raw instrumentation or exception text included",
    }


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--input", type=Path, required=True)
    p.add_argument("--exit", type=int, required=True)
    p.add_argument("--output", type=Path, required=True)
    a = p.parse_args()
    try:
        data = parse(a.input.read_text(errors="replace"), a.exit)
    except OSError:
        data = parse("", a.exit)
        data["input_log"] = "unavailable"
    a.output.parent.mkdir(parents=True, exist_ok=True)
    a.output.write_text(json.dumps(data, sort_keys=True, indent=2) + "\n")
    print("CHUNKS_INSTALLED_MAGNET_RECEIPT: status=" + data["result"] +
          " started=" + str(data["runner"]["started_tests"]) +
          " finished=" + str(data["runner"]["total_test_end_codes"]) +
          " confirmed_passes=" + str(data["runner"]["passed_tests"]) +
          " source_passes=" +
          ",".join(name + ":" + str(int(x["passed"]))
                   for name, x in data["sources"].items()))
    step = os.getenv("GITHUB_STEP_SUMMARY")
    if step:
        with open(step, "a", encoding="utf-8") as out:
            out.write("### Installed API35 real magnet acceptance\n\n")
            out.write("- Result: " + data["result"] + ", source: " +
                      str(data["source_sha"]) + ", run: " +
                      str(data["run_id"]) + "\n")
            for label, src in data["sources"].items():
                out.write("- " + label + ": " + ", ".join(
                    k + "=" + str(v) for k, v in src["phase_counts"].items()
                ) + "\n")
            out.write("- No physical-device acceptance inferred\n")


if __name__ == "__main__":
    main()

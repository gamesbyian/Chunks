#!/usr/bin/env python3
"""Exact-case diagnostic receipts. Only named disposable cases; never a release gate."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path

from tools.ci_failure_digest import make_digest

PKG = "io.github.gamesbyian.chunks."
CASES = {
    "jvm": {
        "anonymous-peer": PKG + "engine.LocalAnonymousModeEngineTest#peersNoLongerGetTheVersionStringButStillIdentifyLibtorrentFromThePeerId",
        "anonymous-setting": PKG + "engine.LocalAnonymousModeEngineTest#theSettingReadsBackAtStartAndAtRuntime",
        "combined-large-text": PKG + "CombinedManyServersLargeTextTest#twelveServerChoicesDoNotStrandLiveTransferAt320And200Percent",
    },
    "installed": {
        "artwork-toggle": PKG + "AddArtworkChoiceInstrumentedTest#defaultCheckedInAddWithoutOnlineConsentAndExplicitOptOutWorks",
        "artwork-hidden": PKG + "AddArtworkChoiceInstrumentedTest#globallyHiddenArtworkDoesNotOfferAddChoice",
        "discovery-open": PKG + "discovery.InstalledDiscoveryWatchInstrumentedTest#addOpensDiscoveryAndAComparedListingReturnsOnlyToAddReview",
        "archive-registration": PKG + "LocalArchiveInventoryInstrumentedTest#newNativeRegistrationAtTheSameHashAndPathCannotUseThePreviousApproval",
    },
}


def exact_case(tier, alias):
    try:
        return CASES[tier][alias]
    except KeyError:
        raise ValueError("Unknown disposable diagnostic selector") from None


def verify(tier, alias, paths, exit_status, env=None):
    expected = exact_case(tier, alias)
    expected_id = hashlib.sha256(expected.replace("#", "\\0").encode("utf-8")).hexdigest()
    digest = make_digest(paths, "success" if exit_status == 0 else "failure",
                         "exact-case-diagnostic-" + tier, env)
    observed = digest["test_cases"]
    matched = (
        digest["evidence_executed"] and not digest["invalid_reports"]
        and digest["junit"]["tests"] == 1
        and digest["test_identity_coverage_complete"]
        and observed == [{"id_sha256": expected_id, "outcome": "passed"}]
    )
    return {
        "schema": 1, "diagnostic_only": True, "tier": tier, "case": expected,
        "command_exit": exit_status, "passed": bool(exit_status == 0 and matched),
        "source_sha": digest["source_sha"], "run_id": digest["run_id"],
        "run_attempt": digest["run_attempt"], "evidence": digest,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("selector", "verify"))
    parser.add_argument("tier", choices=CASES)
    parser.add_argument("alias")
    parser.add_argument("--reports", type=Path)
    parser.add_argument("--exit-status", type=int, default=0)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    try:
        case = exact_case(args.tier, args.alias)
    except ValueError:
        parser.error("Unknown disposable diagnostic selector")
    if args.command == "selector":
        print(case if args.tier == "installed" else case.replace("#", "."))
        return 0
    if args.reports is None or args.output is None:
        parser.error("Verification requires reports and output")
    report = verify(args.tier, args.alias, list(args.reports.glob("TEST-*.xml")),
                    args.exit_status)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, sort_keys=True) + "\n", encoding="utf-8")
    print("CHUNKS_EXACT_CASE_DIAGNOSTIC: tier=" + args.tier +
          " case=" + case + " passed=" + str(report["passed"]).lower())
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

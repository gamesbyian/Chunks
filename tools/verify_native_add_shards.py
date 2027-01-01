#!/usr/bin/env python3
"""Fail-closed coordinator for AndroidJUnitRunner's complete sharded Add suite.

Real JUnit execution is mandatory on every shard; required screenshots may be
produced by either shard. Nothing here treats absent stages or files as green.
Never reads Android test logs or prints environment secrets.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import sys

from check_native_atlas_contract import required_images
from png_header import png_dimensions

REPO = Path(__file__).resolve().parent.parent
# Authoritative accepted JUnit run 41367486529: 334 cases, 306 executed,
# 28 deliberately skipped. Android console's '362 tests' is NOT 362 executed.
BASELINE_JUNIT_TESTS = 334
BASELINE_EXECUTED_TESTS = 306
PACKAGE = "io.github.gamesbyian.chunks."
SKIPS = REPO / "tools/native_add_skips.json"


def case_id(name):
    """The receipt identity of 'Class#method', relative to the app's package."""
    cls, method = (PACKAGE + name).split("#")
    return hashlib.sha256((cls + "\\0" + method).encode()).hexdigest()


def reviewed_skips(path=SKIPS):
    """Every test that may skip here. Each one names what runs it, or covers it, instead.

    There is no numeric allowance: one skip outside this list fails the suite.
    """
    data = json.loads(path.read_text(encoding="utf-8"))
    names = [name for cases in data["runs_in"].values() for name in cases] + list(data["covered_by"])
    if len(names) != len(set(names)):
        raise ValueError("a reviewed skip is listed twice")
    return {case_id(name): name for name in names}


def name_cases(identities):
    """Public test names for receipt identities, from this checkout's own source."""
    from installed_skip_gates import installed_tests
    known = {case_id(name.removeprefix(PACKAGE)): name.removeprefix(PACKAGE)
             for name in installed_tests(REPO / "app/src/androidTest/java")}
    return sorted(known.get(identity, "unknown:" + identity) for identity in identities)


# Critical newly accepted native journeys must actually execute. Aggregate
# baseline counts cannot distinguish a missing/skipped witness from another
# unrelated passing case. Keep stable exact identities, not raw test output.
REQUIRED_NATIVE_WITNESS_IDS = frozenset(
    hashlib.sha256(("io.github.gamesbyian.chunks." + cls + "\\0" + method).encode()).hexdigest()
    for cls, method in (
        ("LocalArchiveInventoryInstrumentedTest", "actualCompleteRarSetCanBeInspectedWhileOtherTorrentPiecesRemainCorrupt"),
        ("LocalArchiveInventoryInstrumentedTest", "canonicalDetailsInspectsNativeVerifiedVolumeHeadersAndKeepsFilenameGaps"),
        ("LocalTorrentEngineInstrumentedTest", "nativePieceMapShowsVerifiedPositionsAndRefusesWrongRegistration"),
        ("LocalEngineScreenInstrumentedTest", "realHardlinkBlocksDeleteAtDispatchAndReviewWhileKeepPreservesBothNames"),
        ("LocalFileInspectionInstrumentedTest", "canonicalDetailsReviewsAndComparesManifestAgainstTwoRealSeedingFiles"),
        ("LocalFileInspectionInstrumentedTest", "cancellingAHeldManifestPipeAllowsANewExactReviewBeforeTheProviderReleasesIt"),
        ("InstalledWatchedFolderPickerInstrumentedTest", "selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview"),
        ("InstalledWatchedFolderPickerInstrumentedTest", "androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation"),
        ("InformationClipboardInstrumentedTest", "ordinaryProseCopiesAnExactNativeSubstring"),
        ("LocalPeerListeningPortInstrumentedTest",
         "savedPortAppliesOnNextEngineStartAndTheLiveSocketStaysOnItsReadBackPort"),
    )
)


class NativeShardRejection(ValueError):
    def __init__(self, reason, message):
        super().__init__(message)
        self.reason = reason


def verify(root, count, sha, screenshot_manifest=None):
    if not 1 < count <= 4:
        raise ValueError("invalid shard count")
    manifest = screenshot_manifest
    if manifest is None:
        manifest = required_images((REPO / "tools/native_atlas_manifest.json").read_text())
    totals = {"tests": 0, "executed": 0, "failed": 0, "skipped": 0, "reports": 0}
    summaries = []
    known_test_ids = set()
    passed_required_ids = set()
    allowed = reviewed_skips()
    unexpected_skips = set()
    for index in range(count):
        path = root / f"chunks-native-add-receipt-shard-{index}" / "digest.json"
        data = json.loads(path.read_text(encoding="utf-8"))
        if data.get("schema_version") != 1 or data.get("source_sha") != sha:
            raise ValueError(f"shard {index} incorrect source or schema")
        if data.get("suite") != f"api35-native-add-shard-{index}":
            raise ValueError(f"shard {index} incorrect receipt identity")
        j = data.get("junit", {})
        if (data.get("reported_job_status") != "success" or
                not data.get("evidence_executed") or
                data.get("invalid_reports") or
                int(j.get("reports", 0)) <= 0 or
                int(j.get("executed", 0)) <= 0 or
                int(j.get("failed", 0)) != 0):
            raise ValueError(f"shard {index} lacks clean executed JUnit evidence")
        cases = data.get("test_cases", [])
        if not data.get("test_identity_coverage_complete") or len(cases) != int(j.get("tests", -1)):
            raise ValueError("incomplete per-test receipt")
        for case in cases:
            ident = case.get("id_sha256", "")
            if len(ident) != 64 or any(ch not in "0123456789abcdef" for ch in ident) or ident in known_test_ids:
                raise NativeShardRejection("shard_identity", "invalid or overlapping shard identity")
            known_test_ids.add(ident)
            if case.get("outcome") not in ("passed", "skipped"):
                raise ValueError("failed test in accepted shard")
            if ident in REQUIRED_NATIVE_WITNESS_IDS and case["outcome"] == "passed":
                passed_required_ids.add(ident)
            if case["outcome"] == "skipped" and ident not in allowed:
                unexpected_skips.add(ident)
        if int(j.get("tests", -1)) != int(j["executed"]) + int(j["skipped"]):
            raise ValueError("shard inconsistent JUnit skip/execute counts")
        if sum(case["outcome"] == "skipped" for case in cases) != int(j["skipped"]):
            raise ValueError("shard skipped count contradicts per-case outcomes")
        for key in totals:
            totals[key] += int(j[key])
        print("CHUNKS_NATIVE_SHARDS_PHASE: shard=" + str(index) +
              " reports=" + str(j["reports"]) +
              " executed=" + str(j["executed"]) +
              " skipped=" + str(j["skipped"]) +
              " failures=" + str(j["failed"]))
        summaries.append({
            "shard": index, "executed": j["executed"],
            "skipped": j["skipped"], "failed": j["failed"],
            "top_slow_classes": data.get("timing", {}).get("slowest_classes", [])[:3],
        })
    if len(known_test_ids) != totals['executed'] + totals['skipped']:
        raise NativeShardRejection("test_identity_coverage", "missing test-case identities")
    print("CHUNKS_NATIVE_SHARDS_COUNTS: unexpected_skips=" + str(len(unexpected_skips)) +
          " missing_required=" + str(len(REQUIRED_NATIVE_WITNESS_IDS - passed_required_ids)))
    if totals['tests'] < BASELINE_JUNIT_TESTS or totals['executed'] < BASELINE_EXECUTED_TESTS:
        raise NativeShardRejection("test_count", "below accepted complete JUnit coverage")
    if unexpected_skips:
        for name in name_cases(unexpected_skips):
            print("CHUNKS_NATIVE_SHARDS_UNREVIEWED_SKIP: " + name)
        raise NativeShardRejection("unreviewed_skip", "unreviewed skips")
    if passed_required_ids != REQUIRED_NATIVE_WITNESS_IDS:
        raise NativeShardRejection("required_witness", "missing or skipped required native witness")
    screenshots = {}
    for name in manifest:
        candidates = []
        for index in range(count):
            path = root / f"chunks-native-add-atlas-shard-{index}" / name
            if path.is_file():
                try:
                    w, h = png_dimensions(path)
                except ValueError as error:
                    raise NativeShardRejection("screenshot_format", f"invalid PNG: {name}") from error
                if w < 300 or h < 500:
                    raise NativeShardRejection("screenshot_size", f"invalid screenshot dimensions: {name}")
                candidates.append(index)
        if not candidates:
            raise NativeShardRejection("screenshot_missing", f"required native screenshot missing across all shards: {name}")
        screenshots[name] = candidates
    return {"result": "passed", "source_sha": sha, "shards": summaries,
            "junit": totals, "required_native_witnesses_passed": len(passed_required_ids),
            "mandatory_real_png_count": len(screenshots),
            "screenshot_shards": screenshots}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--artifacts", required=True)
    parser.add_argument("--shards", type=int, required=True)
    parser.add_argument("--sha", required=True)
    args = parser.parse_args()
    try:
        result = verify(Path(args.artifacts), args.shards, args.sha)
    except NativeShardRejection as exc:
        print(f"CHUNKS_NATIVE_SHARDS: result=failed reason={exc.reason}")
        raise SystemExit(1)
    except (OSError, ValueError, KeyError, TypeError, json.JSONDecodeError) as exc:
        # Manifest filenames are public; never print JUnit or screenshot contents.
        print(f"CHUNKS_NATIVE_SHARDS: result=failed class={type(exc).__name__}")
        raise SystemExit(1)
    print("CHUNKS_NATIVE_SHARDS: result=passed tests=" +
          str(result["junit"]["tests"]) + " executed=" +
          str(result["junit"]["executed"]) +
          " failed=0 skipped=" + str(result["junit"]["skipped"]) +
          " required_witnesses=" + str(result["required_native_witnesses_passed"]) +
          " real_pngs=" + str(result["mandatory_real_png_count"]) +
          " shard_executed=" + ",".join(str(v["executed"]) for v in result["shards"]))
    receipt = Path(args.artifacts) / "native-add-acceptance.json"
    receipt.write_text(json.dumps(result, indent=2, sort_keys=True) + "\n")
    step_summary = os.getenv("GITHUB_STEP_SUMMARY")
    if step_summary:
        with open(step_summary, "a", encoding="utf-8") as out:
            out.write(f"### Native Compose Add acceptance\n\n")
            out.write(f"- **PASS** {args.shards} real API35 emulator shards, "
                      f"{result['junit']['executed']} executed test cases, "
                      f"{result['mandatory_real_png_count']} real screenshot checks\n")
            for item in result["shards"]:
                out.write(f"- Shard {item['shard']}: {item['executed']} executed; "
                          f"{item['skipped']} skipped; 0 failed\n")
            out.write(f"- Exact source SHA: {args.sha}\n")


if __name__ == "__main__":
    main()

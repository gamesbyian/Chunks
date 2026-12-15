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
import struct
import sys

from check_native_atlas_contract import required_images

REPO = Path(__file__).resolve().parent.parent
# Authoritative accepted JUnit run 41367486529: 334 cases, 306 executed,
# 28 deliberately skipped. Android console's '362 tests' is NOT 362 executed.
BASELINE_JUNIT_TESTS = 334
BASELINE_EXECUTED_TESTS = 306
MAX_BASELINE_SKIPPED = 34  # 28 accepted skips + 1 opt-in native delete research
#   + 1 CombinedTwoRealServersInstrumentedTest (runs only in its two-server workflow)
#   + 1 CombinedThreeSeedhostReadOnlyInstrumentedTest (protected manual dispatch only)
#   + 1 LocalIntakeJourney phaseDelete (runs only from tools/local_intake_journey.sh)
#   + 1 CombinedTwoRealServers process-death phase 2 (two-server workflow only)
#   + 1 RemoteDeleteDataInstalledInstrumentedTest (disposable ruTorrent workflow only)
# The new HTTPS local case executes with its public-piece host in the installed
# source campaign. Permit only that exact additional opt-in identity here;
# preserve the existing ceiling for every other skipped case.
HTTPS_LOCAL_ID = hashlib.sha256((
    "io.github.gamesbyian.chunks.HttpsLocalAddJourneyInstrumentedTest" + "\\0" +
    "fetchedHttpsTorrentUsesOneTimePlaceThenNextAddUsesUnchangedDefault").encode()).hexdigest()

# Only these two exact public-TVmaze installed-media cases are eligible to skip
# outside their explicitly authorized one-shot emulator workflow. The normal
# native Add suite must still execute every unrelated case and retain the
# original baseline. Never relax MAX_BASELINE_SKIPPED globally.
INSTALLED_PUBLIC_MEDIA_OPT_IN_IDS = frozenset(
    hashlib.sha256((
        "io.github.gamesbyian.chunks.InstalledAutomaticPublicMediaInstrumentedTest" +
        "\\0" + name).encode()).hexdigest()
    for name in (
        "phaseA_liveAutomaticArtworkWithoutIdentify",
        "phaseB_offlineColdProcessRestoresRealArtwork",
        "phaseC_liveSecondAddOptOutStaysSilent",
    )
)

# Both phases of the installed process-death witness execute only from
# tools/installed_partial_resume_death.sh (installed-partial-resume-death.yml),
# where a real kill separates them. Exactly these identities may skip here.
DEDICATED_WORKFLOW_OPT_IN_IDS = frozenset(
    hashlib.sha256((
        "io.github.gamesbyian.chunks.engine.LocalPartialResumeProcessDeathInstrumentedTest" +
        "\\0" + name).encode()).hexdigest()
    for name in ("downloadThenDie", "restoreKeepsCheckpointedPieces")
) | frozenset(
    hashlib.sha256((
        "io.github.gamesbyian.chunks.InstalledRemotePublicMediaInstrumentedTest" +
        "\\0" + name).encode()).hexdigest()
    for name in ("remoteInventoryGetsAutomaticArtworkWithoutIdentify",
                 "coldReconnectKeepsRemoteOptOutWhileAnotherLookupWorks")
) | frozenset({
    # Needs the disposable ruTorrent server; executes in installed-remote-delete-data.yml.
    hashlib.sha256((
        "io.github.gamesbyian.chunks.RemoteOriginalTorrentHandlingInstalledInstrumentedTest" +
        "\\0" + "archiveThenSeparatelyRemoveOriginalAfterVerifiedNewRemoteAdd").encode()).hexdigest(),
    # Needs the runner's disposable Transmission daemon; executes only in
    # installed-protocol-client.yml.
    hashlib.sha256((
        "io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest" +
        "\\0" + "protocolClientConnectTransfersDetailsAddAndRemove").encode()).hexdigest(),
    # Owner-authorized protected Seedhost Stop/Start of an existing transfer;
    # executes only in the manual seedhost-existing-stop-start-once.yml workflow.
    hashlib.sha256((
        "io.github.gamesbyian.chunks.SeedhostExistingTransferStopStartInstrumentedTest" +
        "\\0" + "existingSeedingTransferStopsAndStartsFromTheInstalledApp").encode()).hexdigest(),
    # Protected read-only real-inventory automatic artwork on the primary Seedhost;
    # executes only in the manual seedhost-inventory-media-readonly.yml workflow.
    hashlib.sha256((
        "io.github.gamesbyian.chunks.SeedhostInventoryMediaReadOnlyInstrumentedTest" +
        "\\0" + "realInventoryGetsAutomaticArtworkWithoutIdentifyOrMutation").encode()).hexdigest(),
}) | frozenset(
    # These cases require the fault relay or a process kill. The dedicated
    # installed workflow checks each phase independently of the native suite.
    hashlib.sha256(("io.github.gamesbyian.chunks." + test_class + "\\0" + test).encode()).hexdigest()
    for test_class, test in (
        # Run only with the two pinned manager fixtures in the paired Android scope.
        ("InstalledMediaManagerHealthTest", "authenticatesSelectedNativeManagerAndCopiesAggregateHealth"),
        ("InstalledLocalSpeedHistoryTest", "savedSpeedSamplesStayExactAndKeepAVisibleGapAcrossRecreation"),
        ("InstalledLocalPayloadTrafficTest", "payloadCountersMatchBothNativePeersAndCopyOnlyExactObservedValues"),
        ("InstalledLocalSpeedCalendarTest", "nativeLimitsFollowTheReviewedWindowAndReturnToNormalAtItsBoundary"),
        ("InstalledLocalActivityWindowTest", "canonicalDetailsReportsTheNextBoundaryAfterTheExactJobPauses"),
        ("InstalledNativeControlsTest", "reviewsTrackerPolicyAndVerifiesAnonymousUploadOnlyAndSuperSeeding"),
        ("InstalledDeviceStorageReadingTest", "localOptionsCopiesTheDeviceAndFolderReadingsWithinTheirVisibleScope"),
        ("InstalledLocalMeteredBaselineTest", "foregroundBudgetKeepsAlreadyObservedUnmeteredBytesOutOfLaterMeteredUsage"),
        ("InstalledMediaManagerFoldersTest", "readsOnlyTheExactNativeLibraryFolderAndCopiesItsReportedFacts"),
        # Needs the relay to real Sonarr/Radarr; executes in the media-manager-import scope.
        ("InstalledMediaManagerImportTest", "sendsOneCopyOnlyScanFollowsItAndNeverResends"),
        # Require the BitComet vendor fixture in reviewed-additional-client-queues and the
        # Transmission admission fixture in the installed transmission-rtorrent lane.
        ("AdditionalClientInspectionInstalledTest", "inspectsBitCometXmlWithoutSavingOrGrantingCommands"),
        ("ProtocolClientInstalledJourneyTest", "transmissionDetailsReviewsMixedDownloadAdmission"),
        # The exact Deluge admission journey runs in reviewed-deluge-queue on both runtimes.
        ("ProtocolClientInstalledJourneyTest", "delugeAdmissionConfirmsWaitingAndMixedActions"),
        ("AdditionalClientInspectionInstalledTest", "connectsToTheDisposableBiglyBtInventoryAndCopiesOnlyItsReportedHash"),
        ("InstalledBiglyBtQueueTest", "reviewsAndMovesOnlyTheExactStoppedJob"),
        ("AdditionalClientInspectionInstalledTest", "connectsToTheDisposableAria2InventoryAndCopiesOnlyItsReportedHash"),
        ("InstalledAria2QueueTest", "reviewsTheFullWaitingListAndMovesOnlyTheSelectedPausedTorrent"),
        ("ProtocolClientInstalledJourneyTest", "installedAddAfterTheDaemonResponseIsWithheld"),
        # Enlarged system text is configured by the dedicated paired saved-views scope.
        ("InstalledPinnedTransferViewsTest", "mainTransfersPinsAndReopensTheExactViewAtLargeText"),
        # The stopped roster mutation is authorized only in the pinned paired qBittorrent scope.
        ("ProtocolClientInstalledJourneyTest", "installedQueueReviewMovesOnlyAfterConfirmationAndVerifiesTheStoppedRoster"),
        # Require these cases in the paired scope with pinned native daemons.
        ("ProtocolClientInstalledJourneyTest", "qbittorrentDetailsReadsTheExactMissingPieceAndCopiesTheVisibleReport"),
        ("ProtocolClientInstalledJourneyTest", "transmissionDetailsCorroboratesTheExactShortTailAndMissingPiece"),
        ("ProtocolClientInstalledJourneyTest", "delugeDetailsReviewsAndCopiesTheExactStoppedPieceReport"),
        ("InstalledRTorrentPieceMapTest", "canonicalDetailsCopiesTheCheckedStoppedRTorrentPieceMap"),
        ("RTorrentInstalledAddResponseFaultTest", "stoppedDocumentAddRemainsUnattributedAfterTheRealServerReplyIsLost"),
        ("RTorrentInstalledAddResponseFaultTest", "submitThenKillTheAppProcess"),
        ("RTorrentInstalledAddResponseFaultTest", "freshProcessDoesNotReplayTheHeldAdd"),
        ("LocalInstalledAddProcessDeathTest", "killAfterRealLocalRegistrationWhileStartIsUnverified"),
        ("LocalInstalledAddProcessDeathTest", "freshProcessCanReviewOriginalMagnetWithoutReplayingIt"),
        ("ExternalDocumentProcessLossInstrumentedTest", "externalReviewTaskSurvivesProcessLossWithoutReplayingTheDocument"),
        # Seed (base APK) and verify (after in-place upgrade) phases execute only
        # in credential-upgrade-witness.yml, which requires each to pass once.
        ("CredentialUpgradeSeedInstrumentedTest", "seedRecordsWithPreviousRelease"),
        ("CredentialUpgradeVerifyInstrumentedTest", "recordsSealedByPreviousReleaseOpenAfterUpgrade"),
        # #2026 typed-Stop process-death phases need the Transmission relay and a
        # process kill; they execute only in installed-protocol-client.yml.
        ("ProtocolClientInstalledJourneyTest", "typedStopAckHeldThenKillTheAppProcess"),
        ("ProtocolClientInstalledJourneyTest", "freshProcessKeepsStopUnknownUntilReadOnlyCheck"),
        ("ProtocolClientInstalledJourneyTest", "typedRemoveAckHeldThenKillTheAppProcess"),
        ("ProtocolClientInstalledJourneyTest", "freshProcessReachesTheRemovedJobsReceiptFromTransfers"),
    )
)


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
    https_local_skipped = 0
    installed_media_opt_in_skipped = 0
    dedicated_workflow_opt_in_skipped = 0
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
                raise ValueError("invalid or overlapping shard identity")
            known_test_ids.add(ident)
            if case.get("outcome") not in ("passed", "skipped"):
                raise ValueError("failed test in accepted shard")
            if ident in REQUIRED_NATIVE_WITNESS_IDS and case["outcome"] == "passed":
                passed_required_ids.add(ident)
            if ident == HTTPS_LOCAL_ID and case["outcome"] == "skipped":
                https_local_skipped += 1
            if ident in INSTALLED_PUBLIC_MEDIA_OPT_IN_IDS and case["outcome"] == "skipped":
                installed_media_opt_in_skipped += 1
            if ident in DEDICATED_WORKFLOW_OPT_IN_IDS and case["outcome"] == "skipped":
                dedicated_workflow_opt_in_skipped += 1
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
    unexpected_skips = (totals['skipped'] - https_local_skipped -
                        installed_media_opt_in_skipped - dedicated_workflow_opt_in_skipped)
    print("CHUNKS_NATIVE_SHARDS_COUNTS: unexpected_skips=" + str(unexpected_skips) +
          " skip_limit=" + str(MAX_BASELINE_SKIPPED) +
          " missing_required=" + str(len(REQUIRED_NATIVE_WITNESS_IDS - passed_required_ids)))
    if totals['tests'] < BASELINE_JUNIT_TESTS or totals['executed'] < BASELINE_EXECUTED_TESTS:
        raise NativeShardRejection("test_count", "below accepted complete JUnit coverage")
    if unexpected_skips > MAX_BASELINE_SKIPPED:
        raise NativeShardRejection("skip_budget", "excessive skips")
    if passed_required_ids != REQUIRED_NATIVE_WITNESS_IDS:
        raise NativeShardRejection("required_witness", "missing or skipped required native witness")
    screenshots = {}
    for name in manifest:
        candidates = []
        for index in range(count):
            path = root / f"chunks-native-add-atlas-shard-{index}" / name
            if path.is_file():
                raw = path.read_bytes()
                if (raw[:8] != b"\x89PNG\r\n\x1a\n" or raw[12:16] != b"IHDR"
                        or len(raw) < 24):
                    raise NativeShardRejection("screenshot_format", f"invalid PNG: {name}")
                w, h = struct.unpack(">II", raw[16:24])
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

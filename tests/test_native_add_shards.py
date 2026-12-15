"""Offline fail-closed checks for full two-emulator native Add acceptance."""
import json
import hashlib
import os
import struct
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from verify_native_add_shards import (
    verify, BASELINE_JUNIT_TESTS, BASELINE_EXECUTED_TESTS,
    HTTPS_LOCAL_ID, INSTALLED_PUBLIC_MEDIA_OPT_IN_IDS, DEDICATED_WORKFLOW_OPT_IN_IDS,
    REQUIRED_NATIVE_WITNESS_IDS,
)


class ShardedNativeAddTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.sha = "a" * 40
        self.names = ("one-real-compose.png", "two-real-compose.png")
        for shard in (0, 1):
            folder = self.root / f"chunks-native-add-receipt-shard-{shard}"
            folder.mkdir()
            cases = [
                {"id_sha256": f"{shard * 181 + index:064x}", "outcome": "passed"}
                for index in range(181)
            ]
            if shard == 1:
                for index, ident in enumerate(sorted(REQUIRED_NATIVE_WITNESS_IDS)):
                    cases[-1 - index]["id_sha256"] = ident
            data = {
                "schema_version": 1,
                "source_sha": self.sha,
                "suite": f"api35-native-add-shard-{shard}",
                "reported_job_status": "success",
                "evidence_executed": True,
                "invalid_reports": [],
                "junit": {"reports": 12, "tests": 181, "executed": 181,
                          "skipped": 0, "failed": 0},
                "test_cases": cases,
                "test_identity_coverage_complete": True,
                "timing": {"slowest_classes": []},
            }
            (folder / "digest.json").write_text(json.dumps(data))
            (self.root / f"chunks-native-add-atlas-shard-{shard}").mkdir()
        for shard, filename in enumerate(self.names):
            file = self.root / f"chunks-native-add-atlas-shard-{shard}" / filename
            file.write_bytes(b"\x89PNG\r\n\x1a\n" + b"\x00\x00\x00\rIHDR" +
                             struct.pack(">II", 1080, 2400))

    def receipt(self, index):
        path = self.root / f"chunks-native-add-receipt-shard-{index}" / "digest.json"
        return path, json.loads(path.read_text())

    def change(self, index, edit):
        path, data = self.receipt(index)
        edit(data)
        path.write_text(json.dumps(data))

    def check(self):
        return verify(self.root, 2, self.sha, self.names)

    def test_all_genuine_shards_and_distributed_screenshots_are_required(self):
        result = self.check()
        self.assertGreaterEqual(result["junit"]["executed"], BASELINE_EXECUTED_TESTS)
        self.assertGreaterEqual(result["junit"]["tests"], BASELINE_JUNIT_TESTS)
        self.assertEqual(2, result["mandatory_real_png_count"])
        self.assertEqual({"one-real-compose.png": [0], "two-real-compose.png": [1]},
                         result["screenshot_shards"])

    def test_exact_native_witnesses_cannot_be_replaced_by_other_passing_cases(self):
        expected = {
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
        }
        self.assertEqual(expected, REQUIRED_NATIVE_WITNESS_IDS)
        self.assertEqual(10, self.check()["required_native_witnesses_passed"])
        self.change(1, lambda d: d["test_cases"][-1].update(id_sha256="f" * 64))
        with self.assertRaisesRegex(ValueError, "required native witness"):
            self.check()

    def test_required_identities_match_real_junit_receipt_producer(self):
        # Exercise the actual producer, not another copy of the hash formula.
        from ci_failure_digest import make_digest
        import xml.etree.ElementTree as ET
        suite = ET.Element("testsuite", tests="10", failures="0", errors="0", skipped="0")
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
        ):
            ET.SubElement(suite, "testcase", classname="io.github.gamesbyian.chunks." + cls, name=method)
        path = self.root / "witnesses.xml"
        ET.ElementTree(suite).write(path, encoding="utf-8")
        receipt = make_digest([str(path)], "success", "fixture", env={})
        self.assertEqual(REQUIRED_NATIVE_WITNESS_IDS,
                         {c["id_sha256"] for c in receipt["test_cases"] if c["outcome"] == "passed"})

    def test_each_watched_picker_journey_must_be_present_and_pass(self):
        for method in ("selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview",
                       "androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation"):
            ident = hashlib.sha256(("io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest"
                                    + "\\0" + method).encode()).hexdigest()
            path, original = self.receipt(1)
            try:
                self.change(1, lambda d: next(c for c in d["test_cases"] if c["id_sha256"] == ident)
                            .update(id_sha256="f" * 64))
                with self.assertRaisesRegex(ValueError, "required native witness"):
                    self.check()
            finally:
                path.write_text(json.dumps(original))

    def test_required_native_witness_cannot_use_generic_skip_allowance(self):
        def skip(d):
            d["test_cases"][-1]["outcome"] = "skipped"
            d["junit"]["executed"] -= 1
            d["junit"]["skipped"] += 1
        self.change(1, skip)
        with self.assertRaisesRegex(ValueError, "required native witness"):
            self.check()

    def test_reject_missing_shard(self):
        (self.root / "chunks-native-add-receipt-shard-1" / "digest.json").unlink()
        with self.assertRaises(FileNotFoundError):
            self.check()

    def test_reject_incomplete_per_case_receipt(self):
        self.change(0, lambda d: d["test_cases"].pop())
        with self.assertRaises(ValueError):
            self.check()

    def test_reject_duplicate_test_across_shards(self):
        first = self.receipt(0)[1]["test_cases"][0]["id_sha256"]
        self.change(1, lambda d: d["test_cases"][0].update(id_sha256=first))
        with self.assertRaises(ValueError):
            self.check()

    def test_reject_under_baseline_even_if_shards_claim_green(self):
        for index in (0, 1):
            def trim(d):
                d["test_cases"] = d["test_cases"][:100]
                d["junit"]["tests"] = 100
                d["junit"]["executed"] = 100
            self.change(index, trim)
        with self.assertRaisesRegex(ValueError, "coverage"):
            self.check()

    def test_accept_one_additional_opt_in_native_research_skip(self):
        # The dedicated native-delete probe is intentionally skipped by the
        # normal installed Add suite. Keep this one-slot allowance explicit.
        def skip_twenty_nine(d):
            for case in d["test_cases"][:29]:
                case["outcome"] = "skipped"
            d["junit"]["executed"] = 152
            d["junit"]["skipped"] = 29
        self.change(0, skip_twenty_nine)
        self.assertEqual(29, self.check()["junit"]["skipped"])

    def test_accepts_reviewed_two_server_combined_skip(self):
        # CombinedTwoRealServersInstrumentedTest runs only in its own
        # two-disposable-server workflow and is skipped in native Add.
        def skip_thirty(d):
            for case in d["test_cases"][:30]:
                case["outcome"] = "skipped"
            d["junit"]["executed"] = 151
            d["junit"]["skipped"] = 30
        self.change(0, skip_thirty)
        self.assertEqual(30, self.check()["junit"]["skipped"])

    def test_accepts_reviewed_protected_combined_skip(self):
        # CombinedThreeSeedhostReadOnlyInstrumentedTest runs only on a
        # protected trusted-main manual dispatch.
        def skip_thirty_one(d):
            for case in d["test_cases"][:31]:
                case["outcome"] = "skipped"
            d["junit"]["executed"] = 150
            d["junit"]["skipped"] = 31
        self.change(0, skip_thirty_one)
        self.assertEqual(31, self.check()["junit"]["skipped"])

    def test_accepts_reviewed_local_delete_phase_skip(self):
        # LocalIntakeJourney phaseDelete runs only from its own intake script.
        def skip_thirty_two(d):
            for case in d["test_cases"][:32]:
                case["outcome"] = "skipped"
            d["junit"]["executed"] = 149
            d["junit"]["skipped"] = 32
        self.change(0, skip_thirty_two)
        self.assertEqual(32, self.check()["junit"]["skipped"])

    def test_accepts_reviewed_process_death_phase_skip(self):
        def skip_thirty_three(d):
            for case in d["test_cases"][:33]:
                case["outcome"] = "skipped"
            d["junit"]["executed"] = 148
            d["junit"]["skipped"] = 33
        self.change(0, skip_thirty_three)
        self.assertEqual(33, self.check()["junit"]["skipped"])

    def test_accepts_reviewed_remote_delete_skip(self):
        def skip_thirty_four(d):
            for case in d["test_cases"][:34]:
                case["outcome"] = "skipped"
            d["junit"]["executed"] = 147
            d["junit"]["skipped"] = 34
        self.change(0, skip_thirty_four)
        self.assertEqual(34, self.check()["junit"]["skipped"])

    def test_reject_unreviewed_increase_in_skipped_cases(self):
        def skip_thirty_five(d):
            for case in d["test_cases"][:35]:
                case["outcome"] = "skipped"
            d["junit"]["executed"] = 146
            d["junit"]["skipped"] = 35
        self.change(0, skip_thirty_five)
        with self.assertRaisesRegex(ValueError, "excessive skips"):
            self.check()

    def test_only_exact_dedicated_https_case_has_an_extra_opt_in_skip(self):
        # This case requires the real public-piece fixture host and executes in
        # the installed HTTPS campaign. Ordinary native Add has no such host.
        identity = ("io.github.gamesbyian.chunks.HttpsLocalAddJourneyInstrumentedTest" +
                    "\\0" + "fetchedHttpsTorrentUsesOneTimePlaceThenNextAddUsesUnchangedDefault")
        def skip_with_dedicated_case(d):
            for case in d["test_cases"][:35]:
                case["outcome"] = "skipped"
            d["test_cases"][34]["id_sha256"] = hashlib.sha256(identity.encode()).hexdigest()
            d["junit"]["executed"] = 146
            d["junit"]["skipped"] = 35
        self.change(0, skip_with_dedicated_case)
        self.assertEqual(35, self.check()["junit"]["skipped"])
        self.change(0, lambda d: d["test_cases"][34].update(id_sha256="f" * 64))
        with self.assertRaisesRegex(ValueError, "excessive skips"):
            self.check()

    def test_only_exact_public_media_phases_can_extend_existing_skip_ceiling(self):
        # Real TVmaze/CDN verification is a separate *explicitly opted-in*,
        # three-phase emulator campaign. Ordinary native Add must
        # never report these gated phases as executed.
        expected = {
            hashlib.sha256(("io.github.gamesbyian.chunks."
                "InstalledAutomaticPublicMediaInstrumentedTest" + "\\0" + name).encode()).hexdigest()
            for name in ("phaseA_liveAutomaticArtworkWithoutIdentify",
                         "phaseB_offlineColdProcessRestoresRealArtwork",
                         "phaseC_liveSecondAddOptOutStaysSilent")
        }
        self.assertEqual(expected, INSTALLED_PUBLIC_MEDIA_OPT_IN_IDS)
        self.assertEqual(3, len(INSTALLED_PUBLIC_MEDIA_OPT_IN_IDS))
        media_ids = sorted(INSTALLED_PUBLIC_MEDIA_OPT_IN_IDS)

        def reviewed_skips(d):
            for case in d["test_cases"][:38]:
                case["outcome"] = "skipped"
            # The 34 existing authorized skips plus one exact public HTTPS
            # local fixture and three exact installed-media phases are permitted.
            d["test_cases"][34]["id_sha256"] = HTTPS_LOCAL_ID
            d["test_cases"][35]["id_sha256"] = media_ids[0]
            d["test_cases"][36]["id_sha256"] = media_ids[1]
            d["test_cases"][37]["id_sha256"] = media_ids[2]
            d["junit"]["executed"] = 143
            d["junit"]["skipped"] = 38

        self.change(0, reviewed_skips)
        self.assertEqual(38, self.check()["junit"]["skipped"])

        # A different test cannot borrow even one of the three exemptions.
        self.change(0, lambda d: d["test_cases"][36].update(id_sha256="f" * 64))
        with self.assertRaisesRegex(ValueError, "excessive skips"):
            self.check()

        # Even an exact approved identity cannot appear in both shards.
        self.change(0, lambda d: d["test_cases"][36].update(id_sha256=media_ids[1]))
        self.change(1, lambda d: d["test_cases"][0].update(id_sha256=media_ids[1]))
        with self.assertRaisesRegex(ValueError, "overlapping shard identity"):
            self.check()

    def test_controlled_https_positive_runs_first_without_contaminating_native_shard(self):
        runner = (ROOT / "tools/native_add_prebuilt.sh").read_text()
        self.assertEqual(1, runner.count("bash tools/installed_second_add_media_consent.sh"))
        self.assertLess(runner.index("bash tools/installed_second_add_media_consent.sh"),
                        runner.index("timeout 900 adb shell am instrument"))
        self.assertIn("adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success",
                      runner)

    def test_only_exact_dedicated_workflow_cases_can_extend_existing_skip_ceiling(self):
        # Both phases need a real process kill between them, so they execute only
        # in installed-partial-resume-death.yml; native Add reports them skipped.
        expected = {
            hashlib.sha256(("io.github.gamesbyian.chunks.engine."
                "LocalPartialResumeProcessDeathInstrumentedTest" + "\\0" + name).encode()).hexdigest()
            for name in ("downloadThenDie", "restoreKeepsCheckpointedPieces")
        }
        expected.add(hashlib.sha256(("io.github.gamesbyian.chunks."
            "RemoteOriginalTorrentHandlingInstalledInstrumentedTest" + "\\0" +
            "archiveThenSeparatelyRemoveOriginalAfterVerifiedNewRemoteAdd").encode()).hexdigest())
        # Both exact rTorrent and public TVmaze phases run only in the
        # explicitly authorized disposable server workflow.
        expected.update(hashlib.sha256(("io.github.gamesbyian.chunks."
            "InstalledRemotePublicMediaInstrumentedTest" + "\\0" + name).encode()).hexdigest()
            for name in ("remoteInventoryGetsAutomaticArtworkWithoutIdentify",
                         "coldReconnectKeepsRemoteOptOutWhileAnotherLookupWorks"))
        # Protected manual existing-transfer Stop/Start on the primary Seedhost.
        expected.add(hashlib.sha256(("io.github.gamesbyian.chunks."
            "SeedhostExistingTransferStopStartInstrumentedTest" + "\\0" +
            "existingSeedingTransferStopsAndStartsFromTheInstalledApp").encode()).hexdigest())
        # Protected manual read-only real-inventory artwork on the primary Seedhost.
        expected.add(hashlib.sha256(("io.github.gamesbyian.chunks."
            "SeedhostInventoryMediaReadOnlyInstrumentedTest" + "\\0" +
            "realInventoryGetsAutomaticArtworkWithoutIdentifyOrMutation").encode()).hexdigest())
        # Disposable runner Transmission; installed-protocol-client.yml only.
        expected.add(hashlib.sha256(("io.github.gamesbyian.chunks."
            "ProtocolClientInstalledJourneyTest" + "\\0" +
            "protocolClientConnectTransfersDetailsAddAndRemove").encode()).hexdigest())
        installed_fault_ids = {
            hashlib.sha256(("io.github.gamesbyian.chunks." + test_class + "\\0" + test).encode()).hexdigest()
            for test_class, test in (
                ("ProtocolClientInstalledJourneyTest", "installedAddAfterTheDaemonResponseIsWithheld"),
                ("InstalledPinnedTransferViewsTest", "mainTransfersPinsAndReopensTheExactViewAtLargeText"),
                ("ProtocolClientInstalledJourneyTest", "installedQueueReviewMovesOnlyAfterConfirmationAndVerifiesTheStoppedRoster"),
                ("ProtocolClientInstalledJourneyTest", "qbittorrentDetailsReadsTheExactMissingPieceAndCopiesTheVisibleReport"),
                ("ProtocolClientInstalledJourneyTest", "transmissionDetailsCorroboratesTheExactShortTailAndMissingPiece"),
                ("ProtocolClientInstalledJourneyTest", "delugeDetailsReviewsAndCopiesTheExactStoppedPieceReport"),
                ("InstalledRTorrentPieceMapTest", "canonicalDetailsCopiesTheCheckedStoppedRTorrentPieceMap"),
                ("RTorrentInstalledAddResponseFaultTest", "stoppedDocumentAddRemainsUnattributedAfterTheRealServerReplyIsLost"),
                ("RTorrentInstalledAddResponseFaultTest", "submitThenKillTheAppProcess"),
                ("RTorrentInstalledAddResponseFaultTest", "freshProcessDoesNotReplayTheHeldAdd"),
                ("InstalledMediaManagerHealthTest", "authenticatesSelectedNativeManagerAndCopiesAggregateHealth"),
                ("InstalledLocalSpeedHistoryTest", "savedSpeedSamplesStayExactAndKeepAVisibleGapAcrossRecreation"),
                ("InstalledLocalPayloadTrafficTest", "payloadCountersMatchBothNativePeersAndCopyOnlyExactObservedValues"),
                ("InstalledLocalSpeedCalendarTest", "nativeLimitsFollowTheReviewedWindowAndReturnToNormalAtItsBoundary"),
                ("InstalledLocalActivityWindowTest", "canonicalDetailsReportsTheNextBoundaryAfterTheExactJobPauses"),
                ("InstalledNativeControlsTest", "reviewsTrackerPolicyAndVerifiesAnonymousUploadOnlyAndSuperSeeding"),
                ("InstalledDeviceStorageReadingTest", "localOptionsCopiesTheDeviceAndFolderReadingsWithinTheirVisibleScope"),
                ("InstalledLocalMeteredBaselineTest", "foregroundBudgetKeepsAlreadyObservedUnmeteredBytesOutOfLaterMeteredUsage"),
                ("InstalledMediaManagerFoldersTest", "readsOnlyTheExactNativeLibraryFolderAndCopiesItsReportedFacts"),
                ("InstalledMediaManagerImportTest", "sendsOneCopyOnlyScanFollowsItAndNeverResends"),
                # Require the BitComet vendor fixture in reviewed-additional-client-queues and the
                # Transmission admission fixture in the installed transmission-rtorrent lane.
                ("AdditionalClientInspectionInstalledTest", "inspectsBitCometXmlWithoutSavingOrGrantingCommands"),
                ("ProtocolClientInstalledJourneyTest", "transmissionDetailsReviewsMixedDownloadAdmission"),
                ("ProtocolClientInstalledJourneyTest", "delugeAdmissionConfirmsWaitingAndMixedActions"),
                ("AdditionalClientInspectionInstalledTest", "connectsToTheDisposableBiglyBtInventoryAndCopiesOnlyItsReportedHash"),
                ("InstalledBiglyBtQueueTest", "reviewsAndMovesOnlyTheExactStoppedJob"),
                ("AdditionalClientInspectionInstalledTest", "connectsToTheDisposableAria2InventoryAndCopiesOnlyItsReportedHash"),
                ("InstalledAria2QueueTest", "reviewsTheFullWaitingListAndMovesOnlyTheSelectedPausedTorrent"),
                ("LocalInstalledAddProcessDeathTest", "killAfterRealLocalRegistrationWhileStartIsUnverified"),
                ("LocalInstalledAddProcessDeathTest", "freshProcessCanReviewOriginalMagnetWithoutReplayingIt"),
                ("ExternalDocumentProcessLossInstrumentedTest", "externalReviewTaskSurvivesProcessLossWithoutReplayingTheDocument"),
                ("CredentialUpgradeSeedInstrumentedTest", "seedRecordsWithPreviousRelease"),
                ("CredentialUpgradeVerifyInstrumentedTest", "recordsSealedByPreviousReleaseOpenAfterUpgrade"),
                ("ProtocolClientInstalledJourneyTest", "typedStopAckHeldThenKillTheAppProcess"),
                ("ProtocolClientInstalledJourneyTest", "freshProcessKeepsStopUnknownUntilReadOnlyCheck"),
                ("ProtocolClientInstalledJourneyTest", "typedRemoveAckHeldThenKillTheAppProcess"),
                ("ProtocolClientInstalledJourneyTest", "freshProcessReachesTheRemovedJobsReceiptFromTransfers"),
            )
        }
        expected.update(installed_fault_ids)
        self.assertEqual(expected, DEDICATED_WORKFLOW_OPT_IN_IDS)

        def reviewed_skips(d):
            skipped = 34 + len(installed_fault_ids)
            for case in d["test_cases"][:34]:
                case["outcome"] = "skipped"
            d["test_cases"].extend(
                {"id_sha256": identity, "outcome": "skipped"} for identity in sorted(installed_fault_ids)
            )
            d["junit"]["tests"] = len(d["test_cases"])
            d["junit"]["executed"] = len(d["test_cases"]) - skipped
            d["junit"]["skipped"] = skipped

        self.change(0, reviewed_skips)
        self.assertEqual(34 + len(installed_fault_ids), self.check()["junit"]["skipped"])
        # No other test can borrow one of the dedicated exemptions.
        def replace_dedicated_skip(d):
            deluge_id = hashlib.sha256((
                "io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest" + "\\0" +
                "delugeAdmissionConfirmsWaitingAndMixedActions").encode()).hexdigest()
            case = next(case for case in d["test_cases"] if case["id_sha256"] == deluge_id)
            case["id_sha256"] = "e" * 64

        self.change(0, replace_dedicated_skip)
        with self.assertRaisesRegex(ValueError, "excessive skips"):
            self.check()

    def test_reject_shard_without_executed_evidence(self):
        self.change(0, lambda d: d.update(evidence_executed=False))
        with self.assertRaises(ValueError):
            self.check()

    def test_reject_missing_png_or_invalid_signature(self):
        path = self.root / "chunks-native-add-atlas-shard-1" / self.names[1]
        path.unlink()
        with self.assertRaisesRegex(ValueError, "screenshot"):
            self.check()
        path.write_bytes(b"not a PNG")
        with self.assertRaisesRegex(ValueError, "PNG"):
            self.check()

    def test_reject_wrong_source(self):
        self.change(0, lambda d: d.update(source_sha="b" * 40))
        with self.assertRaisesRegex(ValueError, "source"):
            self.check()

    def test_expensive_device_suite_waits_for_ready_pr_without_skipping_required_coverage(self):
        source = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        self.assertIn("types: [opened, reopened, synchronize, ready_for_review, converted_to_draft]", source)
        self.assertIn("workflow_dispatch:", source)
        self.assertIn(
            "if: github.event_name != 'pull_request' || !github.event.pull_request.draft",
            source,
        )
        self.assertIn(
            "if: always() && needs.select.outputs.native == 'true'",
            source,
        )
        # Keep the same two emulators, JUnit receipts, screenshot evidence and
        # failed-shard handling once a PR is actually ready for review.
        self.assertIn("shard: [0, 1]", source)
        self.assertIn("verify_native_add_shards.py", source)
        self.assertIn("if-no-files-found: error", source)
        self.assertNotIn("continue-on-error: true", source)

    def test_build_once_preserves_full_installed_android_shard_coverage(self):
        workflow = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        runner = (ROOT / "tools/native_add_prebuilt.sh").read_text()
        self.assertIn("  build-once:", workflow)
        self.assertIn("  add-review-device-test:\n    needs: [select, build-once]", workflow)
        self.assertIn("  verify-complete-native-add:\n    needs: [select, add-review-device-test]", workflow)
        self.assertEqual(workflow.count(":app:assembleDebug :app:assembleDebugAndroidTest"), 1)
        self.assertNotIn("connectedDebugAndroidTest", workflow)
        for expected in (
            "chunks-shared-debug-apks-attempt-",
            "needs.build-once.outputs.artifact-name",
            "source-tree",
            "sha256sum --strict --check SHA256SUMS",
            "script: bash tools/native_add_prebuilt.sh",
            "check_native_atlas_contract.py",
            "test_instrumentation_stream.py",
            "--require-executed",
            "verify_native_add_shards.py",
            "chunks-native-add-sharded-acceptance",
            "Native Add installed Android test failure",
            "if: failure()",
        ):
            with self.subTest(expected=expected):
                self.assertIn(expected, workflow)
        for expected in (
            "adb shell am instrument -w -r",
            '-e numShards "$count" -e shardIndex "$index"',
            "parse_instrumentation_stream.py",
        ):
            with self.subTest(expected=expected):
                self.assertIn(expected, runner)

    def test_workflow_has_real_two_shards_and_always_uploads_receipts(self):
        workflow = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        shell = (ROOT / "tools/native_add_review.sh").read_text()
        self.assertIn("shard: [0, 1]", workflow)
        self.assertIn('CHUNKS_NATIVE_ADD_SHARD_COUNT: "2"', workflow)
        self.assertIn('CHUNKS_NATIVE_ADD_SHARD_INDEX: ${{ matrix.shard }}', workflow)
        self.assertIn('if: always()', workflow)
        self.assertIn('if-no-files-found: error', workflow)
        self.assertIn('--shards 2 --sha "$GITHUB_SHA"', workflow)
        self.assertIn('testInstrumentationRunnerArguments.numShards', shell)
        self.assertIn('testInstrumentationRunnerArguments.shardIndex', shell)
        self.assertIn('testInstrumentationRunnerArguments.notClass', shell)
        self.assertIn('screenshot_validation=delegated_to_coordinator', shell)
        self.assertNotIn('timeout-minutes: 35', workflow)


class RuntimePickerIsolationTest(unittest.TestCase):
    def run_smoke(self, fault="none", api="35"):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "tools").symlink_to(ROOT / "tools", target_is_directory=True)
            image = root / "system-images" / f"android-{api}" / "google_apis/x86_64"
            image.mkdir(parents=True)
            (image / "source.properties").write_text("Pkg.Revision=9\n")
            for name, data in [("debug/app-debug.apk", "app"), ("androidTest/debug/app-debug-androidTest.apk", "test")]:
                path = root / "app/build/outputs/apk" / name
                path.parent.mkdir(parents=True)
                path.write_text(data)
            commands = {
                "git": 'echo "$GITHUB_SHA"',
                "adb": r'''case "$*" in
                  "shell getprop ro.kernel.qemu") echo 1;;
                  "get-serialno")
                    if [[ -e booted && "$FAULT" == serial ]]; then echo emulator-5556
                    else echo emulator-5554; fi;;
                  "shell getprop ro.build.version.sdk") echo "$CHUNKS_RUNTIME_API";;
                  "shell getprop ro.product.cpu.abi") echo x86_64;;
                  "shell getprop sys.boot_completed") echo 1;;
                  "shell cat /proc/sys/kernel/random/boot_id")
                    if [[ -e booted ]]; then echo 22222222-1111-1111-1111-111111111111
                    else echo 11111111-1111-1111-1111-111111111111; fi;;
                  reboot) echo boot >> stages; touch booted;;
                  wait-for-device|"shell log "*) ;;
                  "shell pm list instrumentation")
                    echo 'instrumentation:io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner (target=io.github.gamesbyian.chunks)';;
                  "install "*) echo Success;;
                  "shell pm path "*) echo "package:/data/app/${4}/base.apk";;
                  "shell dumpsys package "*) echo "versionName=0.1.0-dev+${GITHUB_SHA:0:12}";;
                  "pull "*)
                    if [[ "$2" == *.test/base.apk ]]; then kind=test; else kind=app; fi
                    echo "$kind" >> stages
                    if [[ -e booted && "$FAULT" == "$kind" ]]; then kind=wrong; fi
                    printf %s "$kind" > "$3";;
                  "shell settings get system font_scale") echo 2.0;;
                  "shell settings put system font_scale "*) ;;
                  "shell am instrument "*)
                    name="${10}"
                    echo "${name#*#}" >> stages
                    for code in 1 0; do
                      echo "INSTRUMENTATION_STATUS: class=${name%#*}"
                      echo "INSTRUMENTATION_STATUS: test=${name#*#}"
                      echo "INSTRUMENTATION_STATUS: numtests=1"
                      echo "INSTRUMENTATION_STATUS_CODE: $code"
                    done
                    echo 'INSTRUMENTATION_CODE: -1'
                    if [[ "$FAULT" == first && ! -e booted ]]; then exit 1; fi;;
                  *) exit 50;;
                esac''',
            }
            for name, body in commands.items():
                command = root / name
                command.write_text("#!/usr/bin/env bash\n" + body + "\n")
                command.chmod(0o700)
            result = subprocess.run(["bash", str(ROOT / "tools/android_runtime_compatibility.sh")],
                cwd=root, capture_output=True, text=True, timeout=25,
                env={**os.environ, "PATH": directory + ":" + os.environ["PATH"], "FAULT": fault,
                     "GITHUB_SHA": "a"*40, "RUNNER_TEMP": directory, "ANDROID_HOME": directory,
                     "CHUNKS_RUNTIME_API": api, "CHUNKS_RUNTIME_IMAGE": api, "CHUNKS_RUNTIME_SCOPE": "smoke",
                     "ANDROID_SERIAL": "emulator-5554", "GITHUB_RUN_ID": "1", "GITHUB_RUN_ATTEMPT": "1"})
            return result, (root / "stages").read_text().splitlines()

    def test_both_smoke_guests_recheck_the_pair_and_never_replay_open_with(self):
        for api in ("35", "37"):
            result, stages = self.run_smoke(api=api)
            self.assertEqual(0, result.returncode, result.stderr + result.stdout[-500:])
            self.assertEqual(["app", "test", "openWithDataOnlyUsesAndroidResolvedMimeAndRetainsTheExactReview",
                              "conflictingOpenWithClipDataCannotReplaceTheRetainedReview", "boot", "app", "test",
                              "installedCreateReadsARealFolderAndSharesOnlyVerifiedAlignedMetainfo"], stages[:8])
            self.assertEqual(17, len(stages))
            self.assertEqual("floatingToolbarCopiesAnExactNativeSubstring", stages[-1])
        result, stages = self.run_smoke("first")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(1, stages.count("boot"))
        self.assertEqual(17, len(stages))

    def test_swapped_guest_or_changed_apk_stops_before_create(self):
        for fault in ("serial", "app", "test"):
            result, stages = self.run_smoke(fault)
            self.assertNotEqual(0, result.returncode)
            self.assertEqual(1, stages.count("boot"))
            self.assertNotIn("installedCreateReadsARealFolderAndSharesOnlyVerifiedAlignedMetainfo", stages)


class NativeAddRunnerIsolationTest(unittest.TestCase):
    def run_shard(self, *, clipboard_exit=0, media_exit=0, picker_exit=0, clear_exit=0,
                  emulator="1", emulator_exit=0, index=0, reboot_exit=0, stale_boot=False,
                  diagnostics=""):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            prebuilt = root / "chunks-prebuilt"
            prebuilt.mkdir()
            source = "a" * 40
            (prebuilt / "source-sha").write_text(source)
            for apk in ("chunks-app.apk", "chunks-test.apk"):
                (prebuilt / apk).write_bytes(b"fixture")
            (prebuilt / "SHA256SUMS").write_text(f"{hashlib.sha256(b'fixture').hexdigest()}  chunks-app.apk\n")
            bin_dir = root / "bin"
            bin_dir.mkdir()
            tools_dir = root / "tools"
            tools_dir.mkdir()
            (tools_dir / "installed_second_add_media_consent.sh").write_text(
                'echo media >> "$TRACE"\nexit "$MEDIA_EXIT"\n')
            (tools_dir / "installed_local_hardlink_remove.sh").write_text(
                'echo hardlink >> "$TRACE"\nexit 0\n')
            fake_commands = {
                "sleep": "exit 0\n",
                "timeout": 'while [[ "$1" == --kill-after=* ]]; do shift; done\nshift\nexec "$@"\n',
                "python3": '''case "$*" in
                    *--safe-artwork-log*) exec "$REAL_PYTHON" "$@";;
                    *--require-case*InformationClipboardInstrumentedTest*) exit "$CLIPBOARD_EXIT";;
                    *--require-case*) exit "$PICKER_EXIT";;
                esac
                ''',
                "adb": '''case "$*" in
                    "shell getprop ro.kernel.qemu")
                        echo emulator >> "$TRACE"
                        echo "$IS_EMULATOR"
                        exit "$EMULATOR_EXIT";;
                    "get-serialno") echo emulator-5554;;
                    "shell cat /proc/sys/kernel/random/boot_id")
                        generation=1
                        if [[ -e "$TRACE.rebooted" ]]; then read -r generation < "$TRACE.rebooted"; fi
                        printf '%08d-1111-1111-1111-111111111111' "$generation"
                        echo;;
                    "reboot")
                        echo reboot >> "$TRACE"
                        (( REBOOT_EXIT == 0 )) || exit "$REBOOT_EXIT"
                        generation=1
                        if [[ -e "$TRACE.rebooted" ]]; then read -r generation < "$TRACE.rebooted"; fi
                        if (( STALE_BOOT == 0 || STALE_BOOT != generation )); then
                            echo "$((generation + 1))" > "$TRACE.rebooted"
                        fi;;
                    "wait-for-device") echo reconnected >> "$TRACE";;
                    "shell getprop sys.boot_completed") echo 1;;
                    "shell wm size"*) echo resize >> "$TRACE";;
                    "shell pm list instrumentation")
                        echo 'instrumentation:io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner (target=io.github.gamesbyian.chunks)';;
                    "shell pm clear"*)
                        echo clear >> "$TRACE"
                        if (( CLEAR_EXIT )); then exit "$CLEAR_EXIT"; fi
                        echo Success;;
                    "shell am force-stop"*)
                        echo "stop ${!#}" >> "$TRACE";;
                    "shell am instrument"*" -e class "*InformationClipboardInstrumentedTest*)
                        echo clipboard >> "$TRACE";;
                    "shell am instrument"*" -e class "*LocalPeerListeningPortInstrumentedTest*)
                        echo fixed-port >> "$TRACE";;
                    "shell am instrument"*" -e class "*)
                        echo picker >> "$TRACE";;
                    "shell am instrument"*" -e numShards "*)
                        echo broad >> "$TRACE";;
                    logcat*)
                        echo diagnostic >> "$TRACE"
                        printf '%s\\n' "$DIAGNOSTICS";;
                esac
                ''',
            }
            for name, body in fake_commands.items():
                command = bin_dir / name
                command.write_text("#!/usr/bin/env bash\n" + body)
                command.chmod(0o700)
            trace = root / "trace"
            result = subprocess.run(
                ["bash", str(ROOT / "tools/native_add_prebuilt.sh")], cwd=root,
                env={**os.environ, "PATH": f"{bin_dir}:{os.environ['PATH']}", "RUNNER_TEMP": directory,
                     "GITHUB_SHA": source, "CHUNKS_NATIVE_ADD_SHARD_COUNT": "2", "REAL_PYTHON": sys.executable,
                     "CHUNKS_NATIVE_ADD_SHARD_INDEX": str(index), "TRACE": str(trace),
                     "REBOOT_EXIT": str(reboot_exit), "STALE_BOOT": str(int(stale_boot)),
                     "CLIPBOARD_EXIT": str(clipboard_exit), "MEDIA_EXIT": str(media_exit),
                     "PICKER_EXIT": str(picker_exit),
                     "CLEAR_EXIT": str(clear_exit), "IS_EMULATOR": emulator,
                     "EMULATOR_EXIT": str(emulator_exit), "DIAGNOSTICS": diagnostics},
                capture_output=True, text=True, check=False, timeout=12,
            )
            return result, trace.read_text().splitlines()

    def test_first_failure_evidence_is_allowlisted_and_preserves_red(self):
        allowed = ("CHUNKS_SAFE_DIAG artwork-details lifecycle=RESUMED snapshot=true "
                   "matching=1 actionable=0 inRoot=1")
        back = ("CHUNKS_SAFE_DIAG discovery-back-readiness lifecycle=RESUMED "
                "activityFocused=true appWindow=true discoveryRoots=2")
        result, _ = self.run_shard(
            picker_exit=1,
            diagnostics=(f"{allowed}\n{back}\n{back} private-text\n"
                         f"{allowed.replace('matching=1', 'matching=4')}\n"
                         f"{back.replace('discoveryRoots=2', 'discoveryRoots=4')}"),
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(allowed, result.stdout.splitlines())
        self.assertIn(back, result.stdout.splitlines())
        self.assertNotIn("private-text", result.stdout)
        self.assertNotIn("matching=4", result.stdout)
        self.assertNotIn("discoveryRoots=4", result.stdout)

    def test_artwork_readback_evidence_preserves_an_unavailable_snapshot(self):
        allowed = ("CHUNKS_SAFE_DIAG artwork-readback category=timeout lifecycle=STARTED "
                   "focused=false optedOut=true nodes=unavailable renderedOff=unavailable")
        result, _ = self.run_shard(picker_exit=1, diagnostics=f"{allowed}\n{allowed} private-text")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(allowed, result.stdout.splitlines())
        self.assertNotIn("private-text", result.stdout)

    def test_picker_interruption_publishes_only_typed_fixture_milestones(self):
        launched = "CHUNKS_SAFE_DIAG watched-fixture stage=picker-launched"
        result, _ = self.run_shard(picker_exit=1,
            diagnostics=f"{launched}\n{launched} private-path\nCHUNKS_SAFE_DIAG watched-fixture stage=other")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(launched, result.stdout.splitlines())
        self.assertNotIn("private-path", result.stdout)
        self.assertNotIn("watched-fixture stage=other", result.stdout)

    def test_isolated_red_stays_red_while_the_independent_broad_invocation_runs(self):
        for clipboard_exit, media_exit, picker_exit, expected in (
            (1, 0, 0, ["media", "clear", "picker", "clear", "broad"]),
            (0, 1, 0, ["media", "clear", "picker", "clear", "broad"]),
            (0, 0, 1, ["media", "clear", "picker", "diagnostic", "stop com.google.android.documentsui",
                    "stop com.android.documentsui", "clear", "broad"]),
        ):
            with self.subTest(clipboard_exit=clipboard_exit, media_exit=media_exit, picker_exit=picker_exit):
                result, stages = self.run_shard(clipboard_exit=clipboard_exit, media_exit=media_exit, picker_exit=picker_exit)
                # A failing isolated clipboard case now emits its bounded
                # diagnostic before the reset; its original failure still
                # controls the final shard exit and the broad cases still run.
                prefix = ["emulator", "resize", "clipboard"]
                if clipboard_exit:
                    prefix.append("diagnostic")
                boot_boundary = ["diagnostic", "emulator", "reboot", "reconnected", "emulator"]
                self.assertEqual([*prefix, "clear", *expected[:2], *boot_boundary, *expected[2:]], stages,
                                 result.stdout + result.stderr)
                self.assertEqual(1, result.returncode)
                self.assertIn("completed broad tests with a retained isolated failure", result.stdout)

    def test_failed_reset_still_blocks_the_following_invocation(self):
        result, stages = self.run_shard(media_exit=1, clear_exit=1)
        self.assertEqual(["emulator", "resize", "clipboard", "clear"], stages, result.stdout + result.stderr)
        self.assertNotEqual(0, result.returncode)

    def test_all_green_uses_isolated_order_without_error_cleanup(self):
        result, stages = self.run_shard()
        self.assertEqual(["emulator", "resize", "clipboard", "clear", "media", "clear",
                          "diagnostic", "emulator", "reboot", "reconnected", "emulator",
                          "picker", "clear", "broad"],
                         stages, result.stdout + result.stderr)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("boot_id_changed=true boot_completed=true boundary=before-picker", result.stdout)

    def test_shard_zero_refuses_stale_boot_before_picker_without_replay(self):
        result, stages = self.run_shard(stale_boot=True)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(1, stages.count("clipboard"))
        self.assertEqual(1, stages.count("media"))
        self.assertEqual(1, stages.count("reboot"))
        self.assertNotIn("picker", stages)
        self.assertNotIn("broad", stages)

    def test_shard_one_requires_fresh_boot_between_independent_invocations(self):
        result, stages = self.run_shard(index=1)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        reboot = ["diagnostic", "emulator", "reboot", "reconnected", "emulator"]
        self.assertEqual(["emulator", "resize", *reboot, "picker", "clear", "fixed-port", "clear",
                          "hardlink", "clear", *reboot, "broad"], stages)
        self.assertIn("boot_id_changed=true boot_completed=true boundary=before-picker", result.stdout)
        self.assertIn("boot_id_changed=true boot_completed=true boundary=before-broad", result.stdout)

    def test_shard_one_retains_picker_failure_after_successful_isolation(self):
        result, stages = self.run_shard(index=1, picker_exit=1)
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertEqual(1, stages.count("picker"))
        self.assertEqual(1, stages.count("broad"))
        self.assertIn("completed broad tests with a retained isolated failure", result.stdout)

    def test_shard_one_refuses_failed_or_stale_first_boot_without_replaying_cases(self):
        for args in ({"reboot_exit": 1}, {"stale_boot": True}):
            with self.subTest(args=args):
                result, stages = self.run_shard(index=1, **args)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual(1, stages.count("reboot"))
                self.assertNotIn("picker", stages)
                self.assertNotIn("broad", stages)
                self.assertNotIn("boot_id_changed=true", result.stdout)

    def test_shard_one_refuses_stale_second_boot_without_replaying_the_picker(self):
        result, stages = self.run_shard(index=1, stale_boot=2)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(2, stages.count("reboot"))
        self.assertEqual(1, stages.count("picker"))
        self.assertEqual(1, stages.count("fixed-port"))
        self.assertNotIn("broad", stages)
        self.assertIn("boundary=before-picker", result.stdout)
        self.assertNotIn("boundary=before-broad", result.stdout)

    def test_physical_or_unverified_device_is_refused_before_any_mutation(self):
        for emulator, emulator_exit in (("0", 0), ("", 0), ("1", 1)):
            with self.subTest(emulator=emulator, emulator_exit=emulator_exit):
                result, stages = self.run_shard(emulator=emulator, emulator_exit=emulator_exit)
                self.assertEqual(["emulator"], stages, result.stdout + result.stderr)
                self.assertNotEqual(0, result.returncode)


if __name__ == "__main__":
    unittest.main()

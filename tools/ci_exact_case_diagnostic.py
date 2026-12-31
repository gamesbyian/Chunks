#!/usr/bin/env python3
"""Exact-case diagnostic receipts. Only named disposable cases; never a release gate."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sys
from xml.etree import ElementTree as ET

from tools.ci_failure_digest import make_digest
from tools.parse_instrumentation_stream import (
    RESULT_CODE, STATUS, STATUS_CODE, OUTCOMES, failure_locations, interrupted_stream_witness, parse_stream, write_junit,
)

PKG = "io.github.gamesbyian.chunks."
CASES = {
    "jvm": {
        "anonymous-peer": PKG + "engine.LocalAnonymousModeEngineTest#peersNoLongerGetTheVersionStringButStillIdentifyLibtorrentFromThePeerId",
        "anonymous-setting": PKG + "engine.LocalAnonymousModeEngineTest#theSettingReadsBackAtStartAndAtRuntime",
        "combined-large-text": PKG + "CombinedManyServersLargeTextTest#twelveServerChoicesDoNotStrandLiveTransferAt320And200Percent",
        "combined-privacy-readiness": PKG + "CombinedPrivacyReadinessTest#combinedScrollNeedsTheExactRowAfterPrivacyRead",
        "combined-session": PKG + "CombinedDetailSessionCapabilityTest#oldProbeCannotPopulateNewAuthenticatedSessionWithSameProfile",
        "discovery-enable": PKG + "discovery.DiscoverScreenTest#offByDefaultThenManualRefreshShowsAttributedResultsAndOnlyOpensAddReview",
        "discovery-sign-in": PKG + "discovery.DiscoverScreenTest#savedFeedSignInIsUsedOnlyOnRefreshAndRemovalHoldsTheSource",
        "discovery-comparison-refresh": PKG + "discovery.DiscoverScreenTest#refreshingTheSameMagnetClosesTheComparisonOfThePreviousListings",
        "media-owner-retirement": PKG + "media.MediaInventoryEnrichmentSessionTest#teardownRevokesAndDrainsAProviderThatIgnoresCancellation",
        "deluge-connect-stall": PKG + "rpc.DelugeRoutingConnectStallTest#nextWaiterDoesNotStartItsBracketUntilTheCancelledWorkerHasEnded",
        "protocol-original-archive": PKG + "ProtocolAddSourceParityTest#aVerifiedNewAddArchivesThePersonsOriginalTorrentByPolicy",
    },
    "installed": {
        "artwork-toggle": PKG + "AddArtworkChoiceInstrumentedTest#defaultCheckedInAddWithoutOnlineConsentAndExplicitOptOutWorks",
        "artwork-recreation": PKG + "AddArtworkChoiceInstrumentedTest#explicitOptOutRemainsRenderedAfterRealActivityRecreation",
        "artwork-hidden": PKG + "AddArtworkChoiceInstrumentedTest#globallyHiddenArtworkDoesNotOfferAddChoice",
        "artwork-details": PKG + "AddArtworkChoiceInstrumentedTest#activeDetailsNeverOffersAddOnlyArtworkPreference",
        "artwork-disabled": PKG + "AddArtworkChoiceInstrumentedTest#globallyDisabledArtworkCollectionDoesNotOfferAddChoice",
        "discovery-open": PKG + "discovery.InstalledDiscoveryWatchInstrumentedTest#addOpensDiscoveryAndAComparedListingReturnsOnlyToAddReview",
        "qr-image-review": PKG + "InstalledQrAddSourceInstrumentedTest#realPngRequiresConfirmationAndCannotReplaceANewerDraft",
        "discovery-comparison-viewport": PKG + "discovery.InstalledDiscoveryWatchInstrumentedTest#comparedListingRemainsReadyAfterTheResultLeavesTheViewport",
        "watched-picker-revocation": PKG + "InstalledWatchedFolderPickerInstrumentedTest#androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation",
        "watched-picker-add-review": PKG + "InstalledWatchedFolderPickerInstrumentedTest#selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview",
        "external-source-refusal": PKG + "ExternalMagnetLocalHandoffInstrumentedTest#refusedReplacementKeepsTheReviewedSourceThroughRealAndroidIntentDelivery",
        "archive-registration": PKG + "LocalArchiveInventoryInstrumentedTest#newNativeRegistrationAtTheSameHashAndPathCannotUseThePreviousApproval",
        "local-storage-cap": PKG + "LocalStorageCapInstrumentedTest#nativeCapSaveAndClearNeverPretendToEnforceQuota",
        "clipboard-ownership": PKG + "InformationClipboardInstrumentedTest#clipboardTeardownDetectsAnOwnedGenerationAndPreservesALaterSameText",
        "clipboard-prose": PKG + "InformationClipboardInstrumentedTest#ordinaryProseCopiesAnExactNativeSubstring",
        "clipboard-uri-fixture": PKG + "ClipboardUriIntakeInstrumentedTest#singleCopiedUriPrefillsButAmbiguousOrUnrelatedUrisNeverDo",
        "clipboard-focus-owner": PKG + "ClipboardUriIntakeInstrumentedTest#focusWitnessDistinguishesARealDialogInTheSameApp",
        "clipboard-magnet-prefill": PKG + "ClipboardPrefillInstrumentedTest#copiedMagnetPrefillsTheForegroundLocalAdd",
        "owned-downloads-backing": PKG + "LocalReattachmentBackingProofInstrumentedTest#ownedPlatformDownloadsDescriptorRequiresDirectNativeIdentity",
        "create-share-review": PKG + "InstalledCreateShareHandoffInstrumentedTest#externalCreateShareStaysInReadOnlyReviewAfterActivityRecreation",
        "lan-seed-tracker": PKG + "InstalledCreateShareHandoffInstrumentedTest#installedLocalTrackerAdvertisesOnlyTheVerifiedSeedAndClosesOnBackground",
        "saved-profile-edit-owner": PKG + "RememberedRemoteProfileRosterInstrumentedTest#savedProfileOwnerRenamesAndForgetsOnlyTheReviewedAccount",
        "completion-webhook-review": PKG + "LocalCompletionHandoffInstrumentedTest#foregroundWebhookReviewReservesAndConsumesOneExactEvent",
        "local-add-recent-owner": PKG + "LocalAddDestinationContinuityInstrumentedTest#oneTimeDestinationSubfolderAndStoppedChoiceSurviveNavigationAndRecreation",
        "local-place-resolver-owner": PKG + "LocalAddPlaceResolutionOwnershipInstrumentedTest#cancelledResolverCannotPublishAResolvedPlace",
        "local-v1-snapshot": PKG + "engine.LocalFullSnapshotPrioritiesInstrumentedTest#v1SnapshotReadsOnlyTheCurrentSavedDatabaseRegistration",
        "local-file-inspection": PKG + "LocalFileInspectionInstrumentedTest#canonicalLocalDetailsInspectsRealCompletedNativeFileWithoutChangingSeedingBytes",
        "local-video-preview": PKG + "InstalledLocalMediaChoiceTest#platformVideoPreviewRetainsTheFirstFrameOfAFlatVideo",
        "local-share-mode": PKG + "engine.LocalFolderIdentityInstrumentedTest#interruptedShareExitKeepsExactChoicesAcrossColdHybridRestarts",
        "local-capacity": PKG + "InstalledLocalCapacityTest#allFiveMixedAtDoubleTextAndSeparateDeletionConsent",
        "local-capacity-pure-v2": PKG + "InstalledLocalCapacityTest#mixedPureV2DeletionUsesWholeTopicAndSeparateConsent",
    },
}


# Each cohort is a fixed disposable fixture. Observe actual runner order.
INSTALLED_GROUPS = {
    "exact-stopped-snapshot-restore": (
        PKG + "snapshots.AndroidSnapshotRestoreOnceInstrumentedTest#androidJournalBlocksDuplicateNativeSubmissionAndRestartsStopped",
        PKG + "snapshots.LocalBep52RestoreInstrumentedTest#cancellationBetweenRegistrationsKeepsTheFirstAndDoesNotJournalTheNext",
        PKG + "snapshots.LocalBep52RestoreInstrumentedTest#lostFirstReceiptNeverDispatchesTheSecondOrRestartsTheFirst",
        PKG + "snapshots.LocalBep52RestoreInstrumentedTest#mixedGroupPreflightsEveryItemAndUsesTheSingleRestoreReceipts",
    ),
    "original-torrent-deletion": tuple(
        PKG + "OriginalTorrentHandlingInstrumentedTest#" + case for case in (
            "deleteNeedsItsOwnConfirmationAndRemovesOnlyTheOriginal",
            "archiveThenConfirmedRemovalMovesTheOriginalIntoChunks",
        )
    ),
    "legacy-resume-migration": tuple(
        PKG + "engine.LocalResumeEventStoreInstrumentedTest#" + case for case in (
            "realAndroidBrokenLatestEventNeverRestoresEarlierValidData",
            "androidProductionExtraSyncKeepsRemoveIntentAndCommitAcrossFreshOpens",
            "androidMigrationPreservesTornHistoryRefusalAndOriginalEntries",
        )
    ),
    "artwork-assignment-storage": tuple(
        PKG + "media.FileTransferMediaAssignmentStoreTest#" + case for case in (
            "oldRecordAndInterruptedStagingSurviveACompatibleRoundTrip",
            "invalidRecordsDoNotBecomeAnEmptyWritableStore",
            "oversizedAndNonregularSourcesAreNeverReplaced",
            "failedReplacementKeepsPublishedSnapshotAndAllowsRetry",
        )
    ),
    "artwork-cohort": tuple(CASES["installed"][alias] for alias in
                           ("artwork-details", "artwork-toggle", "artwork-hidden", "artwork-disabled")),
    "create-share-cohort": (
        PKG + "InstalledCreateShareHandoffInstrumentedTest#installedCreateReadsARealFolderAndSharesOnlyVerifiedAlignedMetainfo",
        CASES["installed"]["create-share-review"],
    ),
    "android-source-handoff": (
        CASES["installed"]["external-source-refusal"],
        CASES["installed"]["create-share-review"],
        PKG + "ExternalClipMagnetUriInstrumentedTest#contradictionsMultipleItemsAndDocumentUrisStayFailClosed",
    ),
    # Actual same-class prefix in native shard 49080305512/1. The receipt
    # records whether AndroidJUnitRunner executes that order again.
    "discovery-viewport-predecessors": (
        PKG + "discovery.InstalledDiscoveryWatchInstrumentedTest#savedHoldDoesNotConfirmRevocationWhenTheAndroidCredentialRemains",
        CASES["installed"]["discovery-open"],
        PKG + "discovery.InstalledDiscoveryWatchInstrumentedTest#installedFeedSignInSurvivesReloadAndRevokesWithoutAnAnonymousRetry",
        PKG + "discovery.InstalledDiscoveryWatchInstrumentedTest#revokedAndroidKeystoreSignInCannotBeUsedFromAnOlderRestoredRoster",
        CASES["installed"]["discovery-comparison-viewport"],
    ),
    "scheduled-read-cohort": (
        CASES["installed"]["watched-picker-revocation"],
        PKG + "discovery.InstalledDiscoveryWatchInstrumentedTest#optedInAndroidCheckPostsOnlyCountsAndLeavesTransfersUntouched",
    ),
    "former-saf-publication": (
        PKG + "IntegratedOwnedStorageBoundariesInstrumentedTest#existingProviderDocumentSurvivesSaveRefusalAndReadOnlyZipInspection",
        PKG + "LocalZipExtractionInstrumentedTest#chosenZipUsesPlainBinaryForOtherTypesAndRefusesTraversal",
        PKG + "LocalZipExtractionInstrumentedTest#interruptedJournalIsPreservedForReviewWithoutDestinationMutation",
        PKG + "LocalLibraryCopyInstrumentedTest#singleFileCopyRefusesAMultiFileTransferAndKeepsSeeding",
    ),
    "private-cache-shares": (
        PKG + "create.CreatedTorrentProviderInstrumentedTest#legacyNumberedShareRetainsItsUriAndReadOnlyBytes",
        PKG + "create.CreatedTorrentProviderInstrumentedTest#fifoSymlinkAndHardlinkShareNamesRefuseWithoutTouchingOtherBytes",
        PKG + "OwnedDiagnosticExportProviderInstrumentedTest#positiveNewOwnedSnapshotAndReportCanBeSharedReadOnly",
        PKG + "OwnedDiagnosticExportProviderInstrumentedTest#maximumAcceptedNameAlwaysReturnsReadableUniqueContentUri",
        PKG + "OwnedDiagnosticExportProviderInstrumentedTest#repeatedNameAndForeignExistingBytesDoNotReplace",
        PKG + "IntegratedOwnedStorageBoundariesInstrumentedTest#readOnlyZipAndBothPrivateShareProvidersPreserveTheirSources",
        PKG + "OwnedDiagnosticExportProviderInstrumentedTest#actualFifoSymlinkAndHardlinkNamesNeverBlockOrExposeForeignExports",
        PKG + "SnapshotSaveFileInstrumentedTest#refusesBeforeChangingAnExistingProviderDocument",
        PKG + "SnapshotSaveFileInstrumentedTest#writesAndReadsBackAnEmptySelectedDocumentThenRefusesReplacement",
        PKG + "LocalZipArchiveReviewInstrumentedTest#inspectingAnArchiveDoesNotTouchOlderNamedReviewFiles",
        PKG + "LocalZipArchiveReviewInstrumentedTest#anUnusableArchiveDoesNotTouchAFutureDatedReviewFile",
    ),
    "owned-platform-fixture-cohort": tuple(CASES["installed"][alias] for alias in
                                           ("watched-picker-add-review", "watched-picker-revocation", "clipboard-uri-fixture")),
    "foreign-partial-rebind": tuple(
        PKG + "LocalStoppedRecheckInstrumentedTest#" + case for case in (
            "androidHardLinkCountRefusesReviewedAndLateLinkedForeignPartials",
            "androidUndoPreflightsEveryPartialNameAndPreservesUnrelatedCollision",
            "foreignQbittorrentMixedPartialIsAdoptedVerifiedAndFinished",
        )
    ),
    "local-allocated-storage": tuple(
        PKG + "LocalAllocatedFolderProbeInstrumentedTest#" + case for case in (
            "sparseFileReportsLogicalAndAllocatedSeparately",
            "symlinkAndEntryCapMakeInventoryExplicitlyIncomplete",
            "recursivePrivateFilesRemainOnTheRootDeviceAndAreObserved",
        )
    ),
    "native-peer-ownership": (
        PKG + "LocalTorrentEngineInstrumentedTest#nativeFixtureBoundaryDetectsLiveOwnerAndClosesItsExactListener",
        PKG + "LocalTorrentEngineInstrumentedTest#androidNativeHybridPeerTransfersExactFilesAndRestoresStopped",
        PKG + "LocalTorrentEngineInstrumentedTest#freshNativeSessionFinishesInterruptedRemoveWithoutTouchingOtherTransfer",
    ),
    "plex-publication-owner": (
        PKG + "InstalledPlexNamedLibraryCopyTest#publicationDeletionFailureStillRetiresItsNativeListenerAndScratch",
        PKG + "InstalledPlexNamedLibraryCopyTest#reviewedNamePublishesOneVerifiedCopyAndOldRegistrationCannotPublishAgain",
    ),
    "move-reminder-recovery": tuple(
        PKG + "OrphanMoveRecoveryPanelInstrumentedTest#" + case for case in (
            "noTorrentMutationAndTwoIndependentAbsenceReadsBeforeJournalCleanup",
            "reappearingOriginalJobPreventsJournalCleanupAndKeepsBothAccounts",
            "changingAccountInvalidatesPriorAbsenceConfirmationEvenForSameHash",
            "lateSecondReadCannotClearAfterAccountChange",
        )
    ),
}
INSTALLED_GROUPS["artwork-lifecycle-cohort"] = (
    *INSTALLED_GROUPS["artwork-cohort"], CASES["installed"]["artwork-recreation"],
)


JVM_GROUPS = {
    "combined-large-text-cohort": (
        CASES["jvm"]["combined-large-text"],
        PKG + "CombinedManyServersLargeTextTest#finalSavedSourceChipCanBeSelectedWithoutRefetchingOrExecuting",
    ),
}
# Actual recorded case inventory/order from main Foundation 49393467198/1.
# This is the observed same-class context, not the unknown wider worker history.
PROTOCOL_SOURCE_PARITY_ORDER = tuple(
    PKG + "ProtocolAddSourceParityTest#" + method for method in (
        "aVerifiedNewProtocolAddSavesItsDisplayNameUnderTheExactProfileScope",
        "anUncertainAddKeepsTheOriginalAndArchivesNothing",
        "anUncertainProtocolAddSavesNoDisplayName",
        "aBase32MagnetIsNormalizedToItsHexIdentityLikeEveryClient",
        "aVerifiedNewAddArchivesThePersonsOriginalTorrentByPolicy",
        "reauthenticationWithTheSameUrlRequiresAReadFromTheNewOwner",
        "anHttpsLinkIsFetchedOnlyOnTapReviewedAndAddedOnceAsATorrentFile",
    )
)
JVM_GROUPS["protocol-source-parity-cohort"] = PROTOCOL_SOURCE_PARITY_ORDER

COMBINED_WORKER_CLASSES = {
    "CombinedDetailProbeOwnerTest": (
        "oldRenderedCallbacksCannotDispatchOrSupersedeCurrentClientRead",
        "lockThenUnlockCannotResurrectReadOrRenderedCallbackEvenAtSameFocus",
        "changedPrivacyEpochAndClosingDetailsInvalidateBothEvidenceFamilies",
        "queuedReadIsRefusedAfterBindingChangesBeforeDispatch",
        "currentFailuresAreFixedCopyAndDoNotExposeRpcText",
    ),
    "CombinedFooterNavigationTest": (
        "sharedTorrentDocumentRevealsDestinationAfterPriorDeepScrollWithoutAddMutation",
        "sharedMagnetRevealsDestinationAfterPriorDeepScrollWithoutAddMutation",
        "footerAddReturnsToExplicitDestinationsFromDeepInTheList",
        "footerOptionsRevealsEnvironmentAndFilterChoices",
        "footerTransfersReturnsToTheTopOfTheInventory",
        "sharedConnectionsIsReachableFromCombinedWithoutTransferCommands",
    ),
    "CombinedLifecycleEligibilityTest": (
        "positiveControls", "anyEnvironmentNeedsACurrentReadAndACompleteLiveInventory",
        "localNeedsARunningEngineAndVisiblePrivacy", "theServerNeedsItsVerifiedOwnerFreshStateAndVisiblePrivacy",
        "onlyExactV1HashesAreCommandableOnTheServer", "aRowOfNeitherEnvironmentIsNeverCommandable",
    ),
}
JVM_GROUPS["combined-worker-predecessors"] = tuple(
    PKG + klass + "#" + method
    for klass, methods in COMBINED_WORKER_CLASSES.items() for method in methods
) + JVM_GROUPS["combined-large-text-cohort"]


JVM_REPEATS = {"anonymous-setting-repeat": (CASES["jvm"]["anonymous-setting"],) * 2}


def diagnostic_selector(tier, alias):
    if tier == "jvm" and alias in JVM_REPEATS:
        return ",".join(JVM_REPEATS[alias])
    if tier == "jvm" and alias in JVM_GROUPS:
        return ",".join(dict.fromkeys(case.split("#")[0] for case in JVM_GROUPS[alias]))
    if tier == "installed" and alias in INSTALLED_GROUPS:
        return ",".join(INSTALLED_GROUPS[alias])
    case = exact_case(tier, alias)
    return case if tier == "installed" else case.replace("#", ".")


def exact_case(tier, alias):
    try:
        return CASES[tier][alias]
    except KeyError:
        raise ValueError("Unknown disposable diagnostic selector") from None


def failed_source_lines(paths, expected, digest, expected_id):
    """Read only fixed source-frame line numbers for one exact, valid red case."""
    if (digest["invalid_reports"] or digest["junit"]["tests"] != 1 or
            digest["test_cases"] not in (
                [{"id_sha256": expected_id, "outcome": "failed"}],
                [{"id_sha256": expected_id, "outcome": "error"}])):
        return []
    klass, method = expected.split("#")
    filename = klass.rsplit(".", 1)[-1] + ".kt"
    frame = re.compile(
        r"(?m)^\s*at " + re.escape(klass)
        + r"(?:\$[A-Za-z0-9_$]+)*\.[A-Za-z0-9_$<>]+\("
        + re.escape(filename) + r":([1-9][0-9]{0,4})\)\s*$")
    result = []
    for path in paths:
        try:
            root = ET.parse(path).getroot()
        except (ET.ParseError, OSError):
            return []
        for case in root.iter("testcase"):
            if case.get("classname") != klass or case.get("name") != method:
                continue
            for failure in list(case.findall("failure")) + list(case.findall("error")):
                for number in frame.findall((failure.text or "")[:65536]):
                    line = int(number)
                    if line not in result:
                        result.append(line)
                    if len(result) == 8:
                        return result
    return result


def protocol_archive_failure_boundary(paths, digest):
    """Recognize only the independently recovered Compose initial-invalidation signature."""
    if digest["invalid_reports"] or not digest["test_identity_coverage_complete"]:
        return "unavailable"
    expected = CASES["jvm"]["protocol-original-archive"]
    klass, method = expected.split("#")
    identity = hashlib.sha256(expected.replace("#", "\\0").encode("utf-8")).hexdigest()
    outcomes = [row["outcome"] for row in digest["test_cases"] if row["id_sha256"] == identity]
    if len(outcomes) != 1:
        return "unavailable"
    if outcomes[0] not in {"failed", "error"}:
        return "not-applicable"
    found = []
    for path in paths:
        try:
            root = ET.parse(path).getroot()
        except (ET.ParseError, OSError):
            return "unavailable"
        for case in root.iter("testcase"):
            if case.get("classname") == klass and case.get("name") == method:
                found.extend(list(case.findall("failure")) + list(case.findall("error")))
    if len(found) != 1:
        return "unavailable"
    failure = found[0]
    if failure.get("type") != "java.lang.NullPointerException":
        return "other-failure"
    stack = (failure.text or "")[:65536].splitlines()
    frames = [line.strip() for line in stack if line.lstrip().startswith("at ")]
    if not frames:
        return "unavailable"
    if (re.fullmatch(r"at androidx\.compose\.runtime\.CompositionImpl\.addPendingInvalidationsLocked\(Composition\.kt:[1-9][0-9]*\)", frames[0])
            and any(re.fullmatch(r"at androidx\.compose\.runtime\.Recomposer\.composeInitial\$runtime\(Recomposer\.kt:[1-9][0-9]*\)", frame) for frame in frames)
            and any(re.fullmatch(r"at io\.github\.gamesbyian\.chunks\.ProtocolAddSourceParityTest\.render\(ProtocolAddSourceParityTest\.kt:[1-9][0-9]*\)", frame) for frame in frames)):
        return "compose-initial-invalidation"
    return "other-failure"


def verify(tier, alias, paths, exit_status, env=None, *, raw=None):
    expected = exact_case(tier, alias)
    paths = list(paths)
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
    frames = []
    if (tier == "installed" and raw is not None and not digest["invalid_reports"] and len(observed) == 1
            and observed[0]["id_sha256"] == expected_id and observed[0]["outcome"] in {"failed", "error"}):
        try:
            cases = parse_stream(raw, strict=True)
        except ValueError:
            cases = []
        if (len(cases) == 1 and f"{cases[0].classname}#{cases[0].method}" == expected
                and cases[0].outcome == observed[0]["outcome"]):
            frames = failure_locations(raw)
    prefix, started = ([], None)
    if tier == "installed" and raw is not None and not matched:
        prefix, started = installed_callback_prefix(raw, {expected})
    return {
        "schema": 1, "diagnostic_only": True, "tier": tier, "case": expected,
        "command_exit": exit_status, "passed": bool(exit_status == 0 and matched),
        "source_sha": digest["source_sha"], "run_id": digest["run_id"],
        "run_attempt": digest["run_attempt"], "evidence": digest,
        "failed_source_lines": failed_source_lines(paths, expected, digest, expected_id),
        "failed_source_frames": frames,
        **({"failure_boundary": protocol_archive_failure_boundary(paths, digest)}
           if tier == "jvm" and alias == "protocol-original-archive" else {}),
        "unverified_callback_prefix": prefix, "started_without_outcome": started,
        "stream_witness": interrupted_stream_witness(raw) if tier == "installed" and raw is not None else None,
    }


def installed_callback_prefix(raw, expected):
    """Retain allowlisted serial observations without treating a prefix as JUnit."""
    remaining = set(expected)
    fields = {}
    active = None
    observed = []
    outcomes = {str(code): outcome for code, outcome in OUTCOMES.items()}
    for line in raw.splitlines():
        line = line.strip()
        if line.startswith(RESULT_CODE):
            break
        if line.startswith(STATUS):
            key, _, value = line[len(STATUS):].partition("=")
            if key in ("class", "test"):
                if key in fields:
                    break
                fields[key] = value
        elif line.startswith(STATUS_CODE):
            identity = fields.get("class", "") + "#" + fields.get("test", "")
            code = line[len(STATUS_CODE):].strip()
            fields.clear()
            if code == "1" and active is None and identity in remaining:
                active = identity
            elif code in outcomes and active == identity:
                observed.append({"case": active, "outcome": outcomes[code]})
                remaining.remove(active)
                active = None
            else:
                break
    return observed, active


def verify_installed_group(alias, raw, report_path, exit_status, env=None):
    """Require exact inventory; observe actual serial completion order in one invocation."""
    if alias not in INSTALLED_GROUPS:
        raise ValueError("Unknown disposable diagnostic group")
    expected = set(INSTALLED_GROUPS[alias])
    order = []
    reason = "invalid_or_interrupted_stream"
    paths = []
    try:
        cases = parse_stream(raw, strict=True)
    except ValueError:
        cases = []
    if cases:
        identities = [f"{case.classname}#{case.method}" for case in cases]
        if len(identities) == len(expected) and set(identities) == expected:
            # The existing parser validates matching starts/completions and
            # exact counts. Additionally require strictly serial start/end
            # pairs, so completion order proves each predecessor finished
            # before the next started. Never assume selector order.
            codes = [line.strip()[len(STATUS_CODE):].strip()
                     for line in raw.splitlines() if line.strip().startswith(STATUS_CODE)]
            serial = (len(codes) == 2 * len(expected) and
                      all(codes[i] == "1" and codes[i+1] in
                          {str(code) for code in OUTCOMES} for i in range(0, len(codes), 2)))
            write_junit(cases, report_path)
            paths = [report_path]
            if serial:
                order = [{"case": identity, "outcome": case.outcome}
                         for identity, case in zip(identities, cases)]
                reason = "complete_serial_inventory"
            else:
                reason = "nonserial_or_missing_start"
        else:
            reason = "unexpected_case_inventory"
    digest = make_digest(paths, "success" if exit_status == 0 else "failure",
                         "exact-case-diagnostic-installed-group", env)
    passed = (reason == "complete_serial_inventory" and exit_status == 0 and
              digest["evidence_executed"] and not digest["invalid_reports"] and
              digest["test_identity_coverage_complete"] and
              digest["junit"]["tests"] == len(expected) and
              all(row["outcome"] == "passed" for row in order))
    prefix, active = ([], None) if order else installed_callback_prefix(raw, expected)
    return {
        "schema": 1, "diagnostic_only": True, "tier": "installed", "group": alias,
        "invocation_count": 1, "serial_order_confirmed": reason == "complete_serial_inventory",
        "observed_order": order, "unverified_callback_prefix": prefix,
        "started_without_outcome": active, "reason": reason, "command_exit": exit_status,
        "passed": bool(passed), "source_sha": digest["source_sha"],
        "run_id": digest["run_id"], "run_attempt": digest["run_attempt"],
        "stream_summary": interrupted_stream_witness(raw), "evidence": digest,
        "failed_source_frames": failure_locations(raw) if order else [],
    }


def verify_jvm_group(alias, events, paths, exit_status, env=None):
    """Match actual Gradle callbacks with complete JUnit inventory and outcomes."""
    if alias not in JVM_GROUPS:
        raise ValueError("Unknown disposable JVM group")
    expected = set(JVM_GROUPS[alias])
    paths = list(paths)
    digest = make_digest(paths, "success" if exit_status == 0 else "failure",
                         "exact-case-diagnostic-jvm-group", env)
    rows = []
    reason = "invalid_or_incomplete_order"
    lines = events.splitlines()
    remaining = expected.copy()
    interrupted = None
    for i in range(0, min(len(lines), 2 * len(expected)), 2):
        start = lines[i].split(" ")
        if len(start) != 2 or start[0] != "BEGIN" or start[1] not in remaining:
            break
        if i + 1 == len(lines):
            interrupted = start[1]
            break
        end = lines[i+1].split(" ")
        if (len(end) != 3 or end[0] != "END" or start[1] != end[1] or
                end[2] not in ("SUCCESS", "FAILURE", "SKIPPED")):
            break
        remaining.remove(start[1])
        rows.append({"case": start[1], "outcome": end[2].lower()})
    if not remaining and len(lines) == 2 * len(expected):
        reason = "order_junit_mismatch"
        normalized = {"passed": "success", "failed": "failure",
                      "error": "failure", "skipped": "skipped"}
        observed = {item["id_sha256"]: normalized[item["outcome"]]
                    for item in digest["test_cases"]}
        expected_results = {
            hashlib.sha256(row["case"].replace("#", "\\0").encode("utf-8")).hexdigest():
                row["outcome"] for row in rows
        }
        if (not digest["invalid_reports"] and
                digest["test_identity_coverage_complete"] and
                digest["junit"]["tests"] == len(expected) and observed == expected_results):
            reason = "complete_serial_inventory"
    confirmed = reason == "complete_serial_inventory"
    ordered = confirmed
    if confirmed and alias == "combined-worker-predecessors":
        expected_classes = diagnostic_selector("jvm", alias).split(",")
        actual_classes = []
        for row in rows:
            klass = row["case"].split("#")[0]
            if not actual_classes or klass != actual_classes[-1]:
                actual_classes.append(klass)
        target = CASES["jvm"]["combined-large-text"]
        ordered = actual_classes == expected_classes and rows[-1]["case"] == target
        if not ordered:
            reason = "unexpected_predecessor_order"
    return {
        "schema": 1, "diagnostic_only": True, "tier": "jvm", "group": alias,
        "observed_order": rows if confirmed else [],
        "unverified_callback_prefix": [] if confirmed else rows,
        "started_without_outcome": interrupted,
        "serial_order_confirmed": confirmed, "reason": reason,
        **({"historical_order_match": [row["case"] for row in rows] == list(PROTOCOL_SOURCE_PARITY_ORDER)
            if confirmed else None,
            "failure_boundary": protocol_archive_failure_boundary(paths, digest)
            if confirmed else "unavailable"} if alias == "protocol-source-parity-cohort" else {}),
        "command_exit": exit_status, "passed": bool(ordered and exit_status == 0
            and digest["evidence_executed"] and all(row["outcome"] == "success" for row in rows)),
        "source_sha": digest["source_sha"], "run_id": digest["run_id"],
        "run_attempt": digest["run_attempt"], "evidence": digest,
    }


INTAKE_STAGES = frozenset((
    "claimed_document_held_occupied", "claimed_document_read_started",
    "document_read_adopted", "document_read_draft_changed", "document_read_superseded",
    "document_read_cancelled", "document_read_failed",
))


def external_source_stages(lines):
    observed = []
    for line in lines:
        tag, separator, stage = line.rstrip("\r\n").partition("=")
        if tag == "stage" and separator and stage in INTAKE_STAGES:
            if len(observed) == 32:
                return {"stages": observed, "observation": "bounded"}
            observed.append(stage)
    return {"stages": observed, "observation": "observed" if observed else "unavailable"}


def verify_jvm_repeat(alias, events, exit_status, source_tree, env=None):
    selectors = JVM_REPEATS[alias]
    expected = [line for i in range(len(selectors)) for line in (f"BEGIN {i}", f"END {i} passed")]
    lines = events.splitlines()
    observed = []
    for i, case in enumerate(selectors):
        offset = 2 * i
        if lines[offset:offset + 1] != [f"BEGIN {i}"]:
            break
        outcome = next((value for value in ("passed", "failed", "skipped")
                        if lines[offset + 1:offset + 2] == [f"END {i} {value}"]), "incomplete")
        observed.append({"iteration": i + 1, "case": case, "outcome": outcome})
        if outcome != "passed":
            break
    env = os.environ if env is None else env
    return {
        "schema": 1, "diagnostic_only": True, "tier": "jvm", "variant": "debug",
        "group": alias, "planned_repetitions": len(selectors), "observed": observed,
        "command_exit": exit_status, "passed": exit_status == 0 and lines == expected,
        "source_sha": env["GITHUB_SHA"], "source_tree": source_tree,
        "run_id": env["GITHUB_RUN_ID"], "run_attempt": env["GITHUB_RUN_ATTEMPT"],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("selector", "verify", "verify-group", "verify-jvm-group", "verify-jvm-repeat", "intake-stages"))
    parser.add_argument("tier", choices=CASES)
    parser.add_argument("alias")
    parser.add_argument("--reports", type=Path)
    parser.add_argument("--raw", type=Path)
    parser.add_argument("--exit-status", type=int, default=0)
    parser.add_argument("--source-tree")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.command == "intake-stages":
        if args.tier != "installed" or args.alias != "external-source-refusal" or args.output is None:
            parser.error("Intake observations require the exact source-refusal alias")
        report = external_source_stages(sys.stdin)
        args.output.write_text(json.dumps(report, sort_keys=True) + "\n", encoding="utf-8")
        return 0
    if args.command == "verify-jvm-repeat":
        if (args.tier != "jvm" or args.alias not in JVM_REPEATS or args.raw is None or
                args.output is None or not re.fullmatch("[0-9a-f]{40}", args.source_tree or "")):
            parser.error("Repeat verification requires the allowlisted case, journal, and source tree")
        events = args.raw.read_text(encoding="utf-8", errors="replace") if args.raw.is_file() else ""
        report = verify_jvm_repeat(args.alias, events, args.exit_status, args.source_tree)
        args.output.write_text(json.dumps(report, sort_keys=True) + "\n", encoding="utf-8")
        print(f"CHUNKS_EXACT_JVM_REPEAT: {args.alias} "
              + " ".join(stage["outcome"] for stage in report["observed"]))
        return 0 if report["passed"] else 1
    if args.command == "verify-jvm-group":
        if (args.tier != "jvm" or args.alias not in JVM_GROUPS or
                args.raw is None or args.reports is None or args.output is None):
            parser.error("JVM group verification requires allowlisted group and receipt paths")
        events = args.raw.read_text(encoding="utf-8", errors="replace") if args.raw.is_file() else ""
        report = verify_jvm_group(args.alias, events, list(args.reports.glob("TEST-*.xml")),
                                  args.exit_status)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, sort_keys=True) + "\n", encoding="utf-8")
        print("CHUNKS_EXACT_JVM_GROUP: " + args.alias + " reason=" + report["reason"]
              + " passed=" + str(report["passed"]).lower())
        return 0 if report["passed"] else 1
    if args.command == "verify-group":
        if (args.tier != "installed" or args.alias not in INSTALLED_GROUPS or
                args.raw is None or args.reports is None or args.output is None):
            parser.error("Group verification requires an allowlisted installed group and receipt paths")
        report = verify_installed_group(
            args.alias, args.raw.read_text(encoding="utf-8", errors="replace"),
            args.reports / "TEST-exact-group.xml", args.exit_status)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, sort_keys=True) + "\n", encoding="utf-8")
        print("CHUNKS_EXACT_GROUP_DIAGNOSTIC: " + args.alias +
              " reason=" + report["reason"] + " passed=" + str(report["passed"]).lower())
        if not report["passed"]:
            print("CHUNKS_EXACT_GROUP_OUTCOMES: " + json.dumps(report["observed_order"]))
            print("CHUNKS_EXACT_GROUP_SOURCE_FRAMES: " + json.dumps(report["failed_source_frames"]))
        return 0 if report["passed"] else 1
    try:
        if args.command == "selector":
            print(diagnostic_selector(args.tier, args.alias))
            return 0
        case = exact_case(args.tier, args.alias)
    except ValueError:
        parser.error("Unknown disposable diagnostic selector")
    if args.reports is None or args.output is None:
        parser.error("Verification requires reports and output")
    if args.raw is not None and args.tier != "installed":
        parser.error("Single-case raw receipts are for installed tests only")
    raw = args.raw.read_text(encoding="utf-8", errors="replace") if args.raw is not None else None
    report = verify(args.tier, args.alias, list(args.reports.glob("TEST-*.xml")), args.exit_status, raw=raw)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, sort_keys=True) + "\n", encoding="utf-8")
    print("CHUNKS_EXACT_CASE_DIAGNOSTIC: tier=" + args.tier +
          " case=" + case + " passed=" + str(report["passed"]).lower())
    if report["failed_source_lines"]:
        print("CHUNKS_EXACT_CASE_SOURCE_LINES: " + json.dumps(report["failed_source_lines"]))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

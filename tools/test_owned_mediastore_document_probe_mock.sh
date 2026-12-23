#!/usr/bin/env bash
# Offline fake-adb acceptance for the real MediaStore test harness. No device.
set -Eeuo pipefail
root="$(cd "$(dirname "$0")" && pwd -P)"
temp="$(mktemp -d)"
trap 'rc=$?; echo "CHUNKS_OWNED_DOCS_MOCK: unexpected failure at line $LINENO exit=$rc" >&2; if [[ -f "$temp/accepted" ]]; then sed -n "1,80p" "$temp/accepted" >&2; fi; if [[ -f "$temp/rejected" ]]; then sed -n "1,80p" "$temp/rejected" >&2; fi; exit "$rc"' ERR
trap 'rm -rf "$temp"' EXIT
mkdir -p "$temp/bin"
cat > "$temp/bin/adb" <<'ADB_MOCK'
#!/usr/bin/env bash
set -euo pipefail
case "$1" in
  devices)
    [[ "${MOCK_ADB_ENUM_FAIL:-0}" != 1 ]] || exit 71
    echo 'List of devices attached'
    [[ "${MOCK_NO_DEVICE:-0}" != 1 ]] || exit 0
    echo 'emulator-5554 device'
    [[ "${MOCK_TWO_DEVICES:-0}" != 1 ]] || echo 'emulator-5556 device'
    [[ "${MOCK_UNAUTHORIZED:-0}" != 1 ]] || echo 'emulator-5558 unauthorized'
    ;;
  shell)
    # Any unpinned ADB call could retarget a newly attached local.
    [[ "${ANDROID_SERIAL:-}" == emulator-5554 ]] || exit 78
    shift
    case "$1" in
      getprop)
        case "$2" in
          ro.kernel.qemu) [[ "${MOCK_PHYSICAL:-0}" != 1 ]] && echo 1 || echo 0 ;;
          ro.build.version.sdk) [[ "${MOCK_WRONG_API:-0}" != 1 ]] && echo 29 || echo 35 ;;
          *) exit 72 ;;
        esac
        ;;
      dumpsys)
        [[ "$2" == package && "$3" == io.github.gamesbyian.chunks ]] || exit 79
        if [[ "${MOCK_WRONG_VERSION:-0}" == 1 ]]; then
          echo '    versionName=0.1.0-dev'
        else
          printf '    versionName=0.1.0-dev+%s\n' "${MOCK_SOURCE_SHA:0:12}"
        fi
        ;;
      pm)
        [[ "$2" == path ]] || exit 79
        case "$3" in
          io.github.gamesbyian.chunks) echo 'package:/data/app/disposable-app/base.apk' ;;
          io.github.gamesbyian.chunks.test)
            [[ "${MOCK_MISSING_TEST_APK:-0}" != 1 ]] && echo 'package:/data/app/disposable-test/base.apk'
            ;;
          *) exit 79 ;;
        esac
        ;;
      am)
        [[ "$2" == instrument ]] || exit 73
        echo instrument >> "$MOCK_EVENTS"
        [[ "${MOCK_INSTRUMENT_FAIL:-0}" != 1 ]] || exit 74
        if [[ "${MOCK_SYSTEM_ABORT:-0}" == 1 ]]; then
          # One confirmed open callback followed by a real Android system abort.
          # ADB transport returns zero; the journey must still fail.
          echo 'INSTRUMENTATION_STATUS: class=io.github.gamesbyian.chunks.LocalSingleZipMediaStoreExportInstrumentedTest'
          echo 'INSTRUMENTATION_STATUS: numtests=39'
          echo 'INSTRUMENTATION_STATUS: test=traversalNestedMultiMemberAndPreCancelledNeverPublishOrTouchCanary'
          echo 'INSTRUMENTATION_STATUS_CODE: 1'
          echo 'untrusted fixture text SECRET-DO-NOT-PUBLISH'
          echo 'INSTRUMENTATION_ABORTED: System has crashed.'
          exit 0
        fi
        for name in \
          createsFreshPendingRowThenPublishesOnlyAfterIndependentByteReadback \
          anExistingOwnedDownloadWithSimilarNameRetainsItsExactBytes \
          malformedOrCancelledRequestDoesNotCreateAProviderDocument \
          durableExclusiveJournalConfirmsOnlyAnUnchangedExactPublishedRow \
          cancellationAfterJournaledRowPreservesAmbiguousPendingObjectForReview \
          cancellationAtDurableMutationBoundariesNeverSendsTheNextProviderRequest \
          sameLengthWrongStreamStaysPendingAndUnverified \
          exactPublicationIntentDoesNotReplayACompletedCreate \
          independentlyVerifiedPendingRowIsNotConfusedWithPublishedAndTamperingIsRefused \
          userApprovedSingleMemberCreatesDistinctVerifiedDownloadAndKeepsBothSources \
        aMemberBeyondTheOldBufferedLimitStreamsToAVerifiedNewDownload \
        aBinaryMemberBeyondTheOldBufferedLimitStreamsToAVerifiedNewDownload \
        aGenuineMatroskaMemberBeyondTheOldBufferedLimitStreamsToAVerifiedNewDownload \
        cancellationBeforeTheProviderCreateRequestIsBlockedWithNoRow \
          traversalNestedMultiMemberAndPreCancelledNeverPublishOrTouchCanary \
          seedingSingleFileCopiesThroughUiWhileOriginalAndExistingCanaryStayUntouched \
          pathnameSwapDuringPinnedLibraryReadRefusesBeforeDestinationCreation \
          pinnedLibraryReadRefusesSwappedFifoPromptlyAndLeavesForeignBytesUntouched \
          composeTwoFlatFilesPublishIndependentlyAndPreserveCanaryAndArchive \
          emptyRegularMembersPublishAsVerifiedExactRows \
          checkedMediaAndSubtitleRowsKeepExactBytesMimeAndCompletedJournal \
          userCancellationAfterFirstPublishedFileRetainsItsBytesAndSkipsNext \
          nestedUnknownAndTooManyMembersFailWithoutPublishingAnything \
          failureInsideSecondNewRowKeepsFirstAndLeavesExactPendingForReview \
          tornAndFifoSubstitutedPrivateBatchJournalNeverClaimsCompletion \
          independentAllocationRequiresUnchangedReceiptsAndKeepsBothCopiesIntact \
          reviewedPlexBatchPreservesSeedingAndPairsSubtitle \
          seedingFlatBatchCopiesThroughUiAndPreservesOriginalsAndExistingCanary \
          reviewCanCancelOrSkipWithoutCreatingAnySkippedRows \
          boundV2AndHybridSkipStillRequireEverySelectedPieceBeforeAnyPublication \
          reviewedBep52SubfoldersPublishOnlyDistinctLeavesAfterExplicitConsent \
          cancelledFlatBatchKeepsFirstVerifiedCopyAndReportsUnpublishedRemainder \
          nestedOrUnsupportedBatchRefusesBeforeAnyProviderRowOrBatchIntent \
          removesOnlyTheReviewedCopyAndReportsItAbsentFromAFreshRead \
          aBatchRemovesOnlyItsCheckedCopiesAndKeepsAnUnchosenOne \
          aCopyWhoseBytesChangedAfterReviewIsKept \
          anUnreadTransferInventoryOrASaveFolderAboveTheCopyKeepsIt \
          replacesOnlyTheExactReviewedRowWithIndependentReadbackAndNoReplay \
          growsOnlyAnExplicitlyReviewedSmallerTargetAndReadsBothFilesAgain \
          interruptedGrowthReportsOnlyAStableVerifiedPrefixAndNeverRetries \
          changedSameSizeTargetOrDifferentSizeSourceCannotAuthorizeReplacement \
          aRemovalThatCannotBeRecordedFirstIsNeverSent; do
          [[ "${MOCK_MISSING_CASE:-0}" != 1 || "$name" != pathnameSwapDuringPinnedLibraryReadRefusesBeforeDestinationCreation ]] || continue
          [[ "${MOCK_MISSING_FIFO:-0}" != 1 || "$name" != pinnedLibraryReadRefusesSwappedFifoPromptlyAndLeavesForeignBytesUntouched ]] || continue
          [[ "${MOCK_MISSING_BATCH:-0}" != 1 || "$name" != cancelledFlatBatchKeepsFirstVerifiedCopyAndReportsUnpublishedRemainder ]] || continue
          # Mimic Android start/completion status records for ONE executed test.
          echo "INSTRUMENTATION_STATUS: test=$name"
          echo "INSTRUMENTATION_STATUS: test=$name"
          [[ "${MOCK_DUPLICATE_CASE:-0}" != 1 || "$name" != pathnameSwapDuringPinnedLibraryReadRefusesBeforeDestinationCreation ]] || echo "INSTRUMENTATION_STATUS: test=$name"
          [[ "${MOCK_DUPLICATE_FIFO:-0}" != 1 || "$name" != pinnedLibraryReadRefusesSwappedFifoPromptlyAndLeavesForeignBytesUntouched ]] || echo "INSTRUMENTATION_STATUS: test=$name"
          [[ "${MOCK_DUPLICATE_BATCH:-0}" != 1 || "$name" != seedingFlatBatchCopiesThroughUiAndPreservesOriginalsAndExistingCanary ]] || echo "INSTRUMENTATION_STATUS: test=$name"
        done
        if [[ "${MOCK_OLD_COUNT:-0}" == 1 ]]; then echo 'OK (41 tests)'; else echo 'OK (42 tests)'; fi
        [[ "${MOCK_DUPLICATE_OK:-0}" != 1 ]] || echo 'OK (42 tests)'
        [[ "${MOCK_SKIP:-0}" != 1 ]] || echo 'INSTRUMENTATION_STATUS_CODE: -3'
        [[ "${MOCK_TEST_FAILURE:-0}" != 1 ]] || echo 'FAILURES!!!'
        [[ "${MOCK_MISSING_FINAL:-0}" == 1 ]] || echo 'INSTRUMENTATION_CODE: -1'
        [[ "${MOCK_ABORT_WITH_COMPLETE_MARKERS:-0}" != 1 ]] || echo 'INSTRUMENTATION_ABORTED: System has crashed.'
        ;;
      *) exit 75 ;;
    esac
    ;;
  install)
    [[ "${ANDROID_SERIAL:-}" == emulator-5554 ]] || exit 78
    echo install >> "$MOCK_EVENTS"
    [[ "${MOCK_INSTALL_FAIL:-0}" != 1 ]] || exit 76
    echo Success
    ;;
  pull)
    [[ "${ANDROID_SERIAL:-}" == emulator-5554 ]] || exit 78
    case "$2" in
      /data/app/disposable-app/base.apk)
        if [[ "${MOCK_DIFFERENT_APK:-0}" == 1 ]]; then printf 'wrong APK' > "$3"
        else cp app/build/outputs/apk/debug/app-debug.apk "$3"; fi ;;
      /data/app/disposable-test/base.apk)
        if [[ "${MOCK_DIFFERENT_TEST_APK:-0}" == 1 ]]; then printf 'wrong test APK' > "$3"
        else cp app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk "$3"; fi ;;
      *) exit 78 ;;
    esac
    ;;
  *) exit 77 ;;
esac
ADB_MOCK
chmod +x "$temp/bin/adb"
export PATH="$temp/bin:$PATH" MOCK_EVENTS="$temp/events" RUNNER_TEMP="$temp/runner"
mkdir -p "$RUNNER_TEMP"
MOCK_SOURCE_SHA="$(git -C "$root/.." rev-parse HEAD)"
export MOCK_SOURCE_SHA GITHUB_SHA="$MOCK_SOURCE_SHA"
cd "$temp"
mkdir -p app/build/outputs/apk/{debug,androidTest/debug}
printf 'fixture APK' > app/build/outputs/apk/debug/app-debug.apk
printf 'fixture test APK' > app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
bash -n "$root/owned_mediastore_document_probe.sh"
bash -n "$root/test_owned_mediastore_document_probe_mock.sh"
reset() { : > "$MOCK_EVENTS"; }
good() {
  bash "$root/owned_mediastore_document_probe.sh" 29 > "$temp/accepted" 2>&1
  grep -Fq 'CHUNKS_OWNED_MEDIASTORE_DOCUMENTS=PASS api=29' "$temp/accepted"
  grep -Fq 'package=io.github.gamesbyian.chunks CHUNKS_INSTALLED_APK: matched size_bytes=11 sha256=' "$temp/accepted"
  grep -Fq 'package=io.github.gamesbyian.chunks.test CHUNKS_INSTALLED_APK: matched size_bytes=16 sha256=' "$temp/accepted"
  [[ "$(grep -Fc install "$MOCK_EVENTS")" == 2 ]]
  [[ "$(grep -Fc instrument "$MOCK_EVENTS")" == 1 ]]
}
bad() {
  if "$@" bash "$root/owned_mediastore_document_probe.sh" 29 > "$temp/rejected" 2>&1; then
    echo "CHUNKS_OWNED_DOCS_MOCK: false success for $*" >&2
    exit 1
  fi
}
reset; good
for item in MOCK_ADB_ENUM_FAIL MOCK_NO_DEVICE MOCK_TWO_DEVICES MOCK_UNAUTHORIZED MOCK_PHYSICAL MOCK_WRONG_API; do
  reset; bad env "$item=1"
  [[ ! -s "$MOCK_EVENTS" ]] || {
    echo "CHUNKS_OWNED_DOCS_MOCK: device preflight reached a mutation with $item" >&2
    exit 1
  }
done
reset; bad env ANDROID_SERIAL=unknown
[[ ! -s "$MOCK_EVENTS" ]]
reset; good
for item in MOCK_DIFFERENT_TEST_APK MOCK_MISSING_TEST_APK; do
  reset; bad env "$item=1"
  if grep -Fxq instrument "$MOCK_EVENTS"; then
    echo "CHUNKS_OWNED_DOCS_MOCK: instrumentation ran despite $item" >&2
    exit 1
  fi
done
for item in MOCK_INSTALL_FAIL MOCK_WRONG_VERSION MOCK_DIFFERENT_APK MOCK_INSTRUMENT_FAIL MOCK_MISSING_CASE MOCK_DUPLICATE_CASE MOCK_MISSING_FIFO MOCK_DUPLICATE_FIFO MOCK_MISSING_BATCH MOCK_DUPLICATE_BATCH MOCK_OLD_COUNT MOCK_DUPLICATE_OK MOCK_SKIP MOCK_TEST_FAILURE MOCK_MISSING_FINAL; do
  reset; bad env "$item=1"
done
reset
bad env MOCK_SYSTEM_ABORT=1
grep -Fq 'guest system aborted instrumentation' "$temp/rejected"
python3 - "$RUNNER_TEMP/chunks-owned-documents/receipt.json" <<'PY'
import hashlib
import json
from pathlib import Path
import sys
raw = Path(sys.argv[1]).read_text()
receipt = json.loads(raw)
assert "SECRET-DO-NOT-PUBLISH" not in raw
assert receipt["instrumentation_exit"] == 0
assert receipt["system_abort_observed"] is True
assert receipt["complete_structural_receipt"] is False
assert receipt["completed_outcomes"] is None
case = (r"io.github.gamesbyian.chunks.LocalSingleZipMediaStoreExportInstrumentedTest\0"
        "traversalNestedMultiMemberAndPreCancelledNeverPublishOrTouchCanary")
assert receipt["interrupted_case_sha256"] == hashlib.sha256(case.encode()).hexdigest()
assert receipt["diagnostic_only"] is True
PY
reset
bad env MOCK_ABORT_WITH_COMPLETE_MARKERS=1
grep -Fq 'guest system aborted instrumentation' "$temp/rejected"
echo 'CHUNKS_OWNED_DOCS_MOCK: unique physical target, negative receipts and positive emulator acceptance checked'

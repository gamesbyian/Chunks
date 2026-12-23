#!/usr/bin/env bash
# Exact-head, disposable real Android API29/35 provider identity test.
set -euo pipefail
tool_dir="$(cd "$(dirname "$0")" && pwd -P)"
# Bound every Android instrumentation phase independently; timeouts are failures.
expected="${1:?expected Android API 29 or 35}"
[[ "$expected" == 29 || "$expected" == 35 ]] || {
  echo 'CHUNKS_OWNED_DOCS: unsupported API request' >&2
  exit 1
}
# Never install or mutate test-owned Downloads on an unverified ADB target.
# ANDROID_SERIAL may select one device; without it, require exactly one attached
# authorized device, not just the first response from an ambiguous ADB server.
devices="$(adb devices)" || {
  echo 'CHUNKS_OWNED_DOCS: cannot enumerate ADB devices' >&2
  exit 1
}
if [[ -n "${ANDROID_SERIAL:-}" ]]; then
  awk -v selected="$ANDROID_SERIAL" 'NR > 1 && $1 == selected && $2 == "device" { n++ } END { exit(n == 1 ? 0 : 1) }' <<<"$devices" || {
    echo 'CHUNKS_OWNED_DOCS: selected ADB device is unavailable' >&2
    exit 1
  }
else
  awk 'NR > 1 && NF > 0 && $1 != "*" { n++; if ($2 != "device") bad=1 } END { exit(n == 1 && !bad ? 0 : 1) }' <<<"$devices" || {
    echo 'CHUNKS_OWNED_DOCS: require one authorized ADB device' >&2
    exit 1
  }
  # Freeze the verified target before any provider writes. A device attach,
  # detach or replacement must never silently redirect later ADB commands.
  selected="$(awk 'NR > 1 && $2 == "device" { print $1 }' <<<"$devices")"
  [[ -n "$selected" ]] || {
    echo 'CHUNKS_OWNED_DOCS: no verified target serial' >&2
    exit 1
  }
  export ANDROID_SERIAL="$selected"
fi
emulator="$(adb shell getprop ro.kernel.qemu | tr -d '\r\n')" || {
  echo 'CHUNKS_OWNED_DOCS: emulator identity cannot be read' >&2
  exit 1
}
[[ "$emulator" == 1 ]] || {
  echo 'CHUNKS_OWNED_DOCS: physical device refused' >&2
  exit 1
}
observed="$(adb shell getprop ro.build.version.sdk | tr -d '\r\n')" || exit 1
[[ "$observed" == "$expected" ]] || {
  echo "CHUNKS_OWNED_DOCS: API $observed != $expected" >&2
  exit 1
}
install_checked() {
  local output
  output="$(adb install -r "$1" 2>&1)" || {
    echo 'CHUNKS_OWNED_DOCS: APK installation failed' >&2
    exit 1
  }
  if ! grep -qx 'Success' <<< "$output" || grep -qi 'Failure' <<< "$output"; then
    echo 'CHUNKS_OWNED_DOCS: package manager did not confirm Success' >&2
    exit 1
  fi
}
app=app/build/outputs/apk/debug/app-debug.apk
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
pkg=io.github.gamesbyian.chunks
source_sha="$(git -C "$tool_dir/.." rev-parse HEAD)"
source_tree="$(git -C "$tool_dir/.." rev-parse HEAD^{tree})"
[[ "${GITHUB_SHA:-$source_sha}" == "$source_sha" ]] || {
  echo 'CHUNKS_OWNED_DOCS: checkout does not match requested source' >&2; exit 1;
}
printf 'CHUNKS_OWNED_DOCS_SOURCE: commit=%s tree=%s\n' "$source_sha" "$source_tree"
install_checked "$app"
install_checked "$test_apk"
dump="$(adb shell dumpsys package "$pkg")"
version="$(sed -n 's/^[[:space:]]*versionName=//p' <<<"$dump" | tr -d '\r' | sed -n 1p)"
[[ "$version" == "0.1.0-dev+${source_sha:0:12}" ]] || {
  echo 'CHUNKS_OWNED_DOCS: unexpected installed version' >&2; exit 1;
}
printf 'CHUNKS_OWNED_DOCS_PACKAGE: app_id=%s version=%s\n' "$pkg" "$version"
proof_dir="$(mktemp -d)"
out="$(mktemp)"
trap 'rm -f "$out" "$proof_dir/installed.apk"; rmdir "$proof_dir"' EXIT
prove_installed_apk() {
  local package="$1" expected_apk="$2" path proof
  path="$(timeout 15s adb shell pm path "$package" | tr -d '\r\n')"
  [[ "$path" =~ ^package:/data/app/[a-zA-Z0-9_./+=~-]+/base\.apk$ ]] || {
    echo 'CHUNKS_OWNED_DOCS: no unique installed APK path' >&2
    return 1
  }
  proof="$(timeout 45s bash "$tool_dir/verify_installed_apk_bytes.sh" "$expected_apk" "${path#package:}" "$proof_dir/installed.apk")"
  printf 'package=%s %s\n' "$package" "$proof"
}
prove_installed_apk "$pkg" "$app"
prove_installed_apk "$pkg.test" "$test_apk"
set +e
timeout --signal=TERM --kill-after=15s 10m adb shell am instrument -w -r \
  -e class io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublicationInstrumentedTest,io.github.gamesbyian.chunks.LocalSingleZipMediaStoreExportInstrumentedTest,io.github.gamesbyian.chunks.LocalSingleLibraryMediaStoreCopyInstrumentedTest,io.github.gamesbyian.chunks.LocalMultiZipMediaStoreExportInstrumentedTest,io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemovalInstrumentedTest \
  io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner >"$out" 2>&1
status=$?
set -e
cat "$out"
# Diagnostic-only, source-bound and safe to publish. The original verdict below
# remains authoritative; an interrupted stream never receives fabricated JUnit.
if [[ -n "${RUNNER_TEMP:-}" ]]; then
  report="$RUNNER_TEMP/chunks-owned-documents/receipt.json"
  if ! (cd "$tool_dir/.." && python3 - "$out" "$status" "$expected" "$source_sha" "$source_tree" "$report" <<'PY'
import json
import os
from collections import Counter
from pathlib import Path
import sys
from tools.parse_instrumentation_stream import (
    interrupted_stream_witness, interrupted_case_sha256, parse_stream, failure_locations,
)
raw_path, status, api, source, tree, report = sys.argv[1:]
raw = Path(raw_path).read_text(encoding="utf-8", errors="replace")
lines = {line.strip() for line in raw.splitlines()}
system_abort = "INSTRUMENTATION_ABORTED: System has crashed." in lines
process_abort = "INSTRUMENTATION_RESULT: shortMsg=Process crashed." in lines
cases = None
if not (system_abort or process_abort):
    try:
        cases = parse_stream(raw, strict=True)
    except ValueError:
        pass
counts = Counter(c.outcome for c in cases) if cases is not None else None
receipt = {
    "schema_version": 1,
    "source_sha": source,
    "source_tree": tree,
    "run_id": os.getenv("GITHUB_RUN_ID"),
    "run_attempt": os.getenv("GITHUB_RUN_ATTEMPT"),
    "api": int(api),
    "instrumentation_exit": int(status),
    "system_abort_observed": system_abort,
    "process_abort_observed": process_abort,
    "stream_witness": interrupted_stream_witness(raw),
    "complete_structural_receipt": cases is not None,
    "completed_outcomes": dict(counts) if counts is not None else None,
    "interrupted_case_sha256": interrupted_case_sha256(raw) if cases is None else None,
    "failure_locations": failure_locations(raw),
    "diagnostic_only": True,
}
target = Path(report)
target.parent.mkdir(parents=True, exist_ok=True)
target.write_text(json.dumps(receipt, sort_keys=True, indent=2) + "\n", encoding="utf-8")
print("CHUNKS_OWNED_DOCS_RECEIPT: system_abort=" + str(system_abort).lower() +
      " process_abort=" + str(process_abort).lower() +
      " complete=" + str(cases is not None).lower())
PY
  ); then
    echo '::warning::Owned-document diagnostic receipt unavailable'
  fi
fi
# A system abort is not an Android test assertion or a completed journey,
# even when the ADB transport itself exits successfully.
if grep -Fxq 'INSTRUMENTATION_ABORTED: System has crashed.' "$out"; then
  echo 'CHUNKS_OWNED_DOCS: guest system aborted instrumentation' >&2
  exit 1
fi
if grep -Fxq 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.' "$out"; then
  echo 'CHUNKS_OWNED_DOCS: app process aborted instrumentation' >&2
  exit 1
fi
[[ "$status" == 0 ]] || {
  echo 'CHUNKS_OWNED_DOCS: instrumentation process failed' >&2
  exit 1
}
[[ "$(grep -Fxc 'OK (42 tests)' "$out" || true)" == 1 ]] || {
  echo 'CHUNKS_OWNED_DOCS: exact thirty-nine tests not confirmed' >&2
  exit 1
}
if [[ "$(grep -Fxc 'INSTRUMENTATION_CODE: -1' "$out" || true)" != 1 ]] ||
   grep -qE '^INSTRUMENTATION_STATUS_CODE: -(1|2|3|4)|^FAILURES|^Tests run: .*Failures: [1-9]' "$out"; then
  echo 'CHUNKS_OWNED_DOCS: failing/skipped tests cannot be accepted' >&2
  exit 1
fi
for case_name in \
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
  pinnedLibraryReadRefusesSwappedFifoPromptlyAndLeavesForeignBytesUntouched \
  seedingSingleFileCopiesThroughUiWhileOriginalAndExistingCanaryStayUntouched \
  pathnameSwapDuringPinnedLibraryReadRefusesBeforeDestinationCreation \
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
  # Android emits test=name at both start (status 1) and completion (status 0).
  # One genuinely executed test therefore has exactly TWO named statuses.
  [[ "$(grep -Fxc "INSTRUMENTATION_STATUS: test=$case_name" "$out" || true)" == 2 ]] || {
    echo "CHUNKS_OWNED_DOCS: missing required real Android case $case_name" >&2
    exit 1
  }
done
echo "CHUNKS_OWNED_MEDIASTORE_DOCUMENTS=PASS api=$expected fresh-row-fsync-zip-new-recovery-foreign-preservation"

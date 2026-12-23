#!/usr/bin/env bash
set -euo pipefail
: "$RUNNER_TEMP" "$GITHUB_SHA"
dir="$RUNNER_TEMP/chunks-prebuilt"
out="$RUNNER_TEMP/chunks-cross-seed"
mkdir -p "$out"
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
test "$(cat "$dir/source-sha")" = "$GITHUB_SHA"
test "$(cat "$dir/source-tree")" = "$(git rev-parse HEAD^{tree})"
test "$(awk '{print $2}' "$dir/SHA256SUMS")" = $'app.apk\ntest.apk'
(cd "$dir" && sha256sum --strict --check SHA256SUMS)

pkg=io.github.gamesbyian.chunks
case_id="$pkg.LocalDetailsOperationsInstrumentedTest#importedDefinitionComparesAgainstTheSelectedStoppedTransferWithoutCreatingAnotherJob"
adb shell wm size 1080x2400
adb shell wm density 420
adb shell settings put system font_scale 1.0
adb install --no-incremental -r -t "$dir/app.apk" | grep -Fx Success
adb install --no-incremental -r -t "$dir/test.apk" | grep -Fx Success
{
  printf 'source_sha=%s\nsource_tree=%s\n' "$GITHUB_SHA" "$(git rev-parse HEAD^{tree})"
  app_path="$(adb shell pm path "$pkg" | sed -n 's/^package://p' | tr -d '\r')"
  test_path="$(adb shell pm path "$pkg.test" | sed -n 's/^package://p' | tr -d '\r')"
  bash tools/verify_installed_apk_bytes.sh "$dir/app.apk" "$app_path" "$RUNNER_TEMP/cross-seed-app.apk"
  bash tools/verify_installed_apk_bytes.sh "$dir/test.apk" "$test_path" "$RUNNER_TEMP/cross-seed-test.apk"
} | tee "$out/installed-identity.txt"

# Keep the isolated native capability probe off normal app regression runs.
if [[ "${GITHUB_EVENT_NAME:-}" == workflow_dispatch && "${INPUT_SCOPE:-}" == cross-seed ]]; then
  [[ "$(adb get-serialno)" =~ ^emulator-[0-9]+$ ]]
  [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
  nonce="$(cat /proc/sys/kernel/random/uuid)"
  for family in V1 V2 Hybrid Production; do
    active="$pkg.LocalStoppedSwarmInstrumentedTest#active${family}Death"
    args=(-e class "$active" -e chunksActiveRun "$nonce")
    raw="$RUNNER_TEMP/active-death-$family.txt"
    status=0
    timeout 120 adb shell am instrument -w -r "${args[@]}" -e chunksActivePhase dispatch \
      "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$raw" 2>&1 || status=$?
    # An instrumentation failure alone never establishes that the dispatch ran.
    [[ "$status" == 0 || "$status" == 1 ]]
    grep -Fq 'Process crashed' "$raw" || { cat "$raw"; exit 1; }
    for _ in {1..50}; do adb shell pidof "$pkg" >/dev/null 2>&1 || break; sleep 0.2; done
    if adb shell pidof "$pkg" >/dev/null 2>&1; then exit 1; fi
    status=0
    timeout 120 adb shell am instrument -w -r "${args[@]}" -e chunksActivePhase recover \
      "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$raw" 2>&1 || status=$?
    python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$out/TEST-active-death-$family.xml" \
      --require-case "$active"
    test "$status" -eq 0
    echo "Cold native recheck passed for family $family after interrupted dispatch"
  done
  for method in uploadOnlyActiveMergePreservesDonorAndPersistsCredit uploadOnlyPureV2ImportsTwoPieces uploadOnlyHybridInterruptsBetweenPieces activeNativePeerContention activeNativePiecePause runningHybridStopsBeforeReconstructionAndSeedsAfterRestart \
      partialHybridRecoveryRetainsOnlyProvenRangesAcrossRestart activeSeedSurvivesRunningHybridHandoffAndColdPeerTransfer \
      liveHybridSeedDonatesOneMemberWithoutStoppingItsSiblings livePureV2SeedDonatesOneMemberWithoutStoppingItsSiblings \
      runningHybridMemberRequiresTwoSeparateStops runningHybridUsesRenamedMemberWhileSiblingIsMissing runningAlignedV1MemberRequiresTwoSeparateStops \
      stoppedV2AndV1RecoverAbsentHybridAndServeColdPeer \
      absentHybridTargetRefusesNewOccupantAndColdSeeds emptyV1TargetRefusesGrowthAndColdSeeds \
      runningLargeV1CheckpointsEveryPieceBeforeMemberRecovery liveLargeHybridSharesOnlySelectedMember \
      shortV2SourceStopsBeforeColdHybridRecovery shortHybridTargetRequiresFullReplacementProof \
      bothPartialDownloadsStopSeparatelyAndColdHybridServesAllBytes; do
    active="$pkg.LocalStoppedSwarmInstrumentedTest#$method"
    raw="$RUNNER_TEMP/chunks-$method-status.txt"
    status=0
    timeout 240 adb shell am instrument -w -r -e class "$active" \
      "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$raw" 2>&1 || status=$?
    python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$out/TEST-$method.xml" \
      --require-case "$active"
    test "$status" -eq 0
  done
  active="$pkg.LocalActiveImportPanelInstrumentedTest#reviewedImportFillsRunningDestinationFromDetailsControls"
  raw="$RUNNER_TEMP/chunks-active-panel-status.txt"
  status=0
  timeout 180 adb shell am instrument -w -r -e class "$active" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$raw" 2>&1 || status=$?
  python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$out/TEST-active-panel.xml" \
    --require-case "$active"
  test "$status" -eq 0
fi

raw="$RUNNER_TEMP/chunks-cross-seed-status.txt"
status=0
timeout 180 adb shell am instrument -w -r -e class "$case_id" \
  "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$raw" 2>&1 || status=$?
python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$out/TEST-cross-seed.xml" \
  --require-case "$case_id"
test "$status" -eq 0

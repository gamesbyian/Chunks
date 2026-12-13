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
adb install -r -t "$dir/app.apk" | grep -Fx Success
adb install -r -t "$dir/test.apk" | grep -Fx Success
{
  printf 'source_sha=%s\nsource_tree=%s\n' "$GITHUB_SHA" "$(git rev-parse HEAD^{tree})"
  app_path="$(adb shell pm path "$pkg" | sed -n 's/^package://p' | tr -d '\r')"
  test_path="$(adb shell pm path "$pkg.test" | sed -n 's/^package://p' | tr -d '\r')"
  bash tools/verify_installed_apk_bytes.sh "$dir/app.apk" "$app_path" "$RUNNER_TEMP/cross-seed-app.apk"
  bash tools/verify_installed_apk_bytes.sh "$dir/test.apk" "$test_path" "$RUNNER_TEMP/cross-seed-test.apk"
} | tee "$out/installed-identity.txt"

# Diagnostic branch only. Each disposable case retains its own exact verdict.
failed=0
for witness in 'io.github.gamesbyian.chunks.FullIdentityFileAccessInstrumentedTest#hybridFileAccessRequiresExactReview' 'io.github.gamesbyian.chunks.FullIdentityFileAccessInstrumentedTest#previewGrantsOnlyOneIncompleteFileAndChecksBytesForAnotherUid' 'io.github.gamesbyian.chunks.FullIdentityFileAccessInstrumentedTest#pureV2FileAccessRequiresExactReview' 'io.github.gamesbyian.chunks.LocalFullArchivePiecesInstrumentedTest#hybridChecksMerkleAndPaddedV1BeforeAcceptingTheGroup' 'io.github.gamesbyian.chunks.LocalFullArchivePiecesInstrumentedTest#pureV2MemberAfterPaddingRequiresEveryPiece' 'io.github.gamesbyian.chunks.engine.LocalFullCapacityInstrumentedTest#mixedFullIdentitiesRequireExactReceiptsAndCannotAuthorizeRemoval' 'io.github.gamesbyian.chunks.engine.LocalFullPreviewInstrumentedTest#hybridSeekChecksBothDigestsAndVirtualPadding' 'io.github.gamesbyian.chunks.engine.LocalFullPreviewInstrumentedTest#pureV2SeekChecksFileLayerAndShortTail' 'io.github.gamesbyian.chunks.engine.LocalFullSnapshotPrioritiesInstrumentedTest#bothOwnerKeysAndPartFilesVetoStaleChangesAndExactVectorSurvivesColdRestore' "$case_id"; do
  echo "E1_DIAGNOSTIC $witness"
  raw="$RUNNER_TEMP/chunks-cross-seed-status.txt"
  status=0
  timeout 180 adb shell am instrument -w -r -e class "$witness" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$raw" 2>&1 || status=$?
  file="$out/TEST-${witness##*#}.xml"
  if test "$witness" = "$case_id"; then file="$out/TEST-cross-seed.xml"; fi
  python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$file" --require-case "$witness" || failed=1
  test "$status" -eq 0 || failed=1
done
exit "$failed"

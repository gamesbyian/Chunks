#!/usr/bin/env bash
# Branch-only real-picker diagnostic. The full independent shard gates stay separate.
set -euo pipefail
source "$(dirname "$0")/instrumentation_result.sh"
out="$RUNNER_TEMP/interop/evidence"
pkg=io.github.gamesbyian.chunks
class="$pkg.InstalledWatchedFolderPickerInstrumentedTest"
test "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
failed=0
for method in selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview \
  androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation; do
  timeout 15s adb shell pm clear --user 0 "$pkg" >/dev/null
  timeout 5s adb logcat -c
  raw="$out/instrumentation-$method.txt"
  status=0
  timeout --signal=TERM --kill-after=10s 180s adb shell am instrument --user 0 -w -r \
    -e class "$class#$method" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$raw" 2>&1 || status=$?
  timeout 5s adb logcat -d -s 'ChunksFocusWitness:I' '*:S' > "$out/picker-$method.txt" || true
  if [[ "$status" = 124 || "$status" = 137 ]]; then exit "$status"; fi
  if [[ "$status" != 0 ]] || ! instrumentation_passed "$raw" 1 ||
    ! python3 tools/parse_instrumentation_stream.py --raw "$raw" \
         --junit "$out/TEST-$method.xml" --require-case "$class#$method"; then
    failed=1
  fi
done
exit "$failed"

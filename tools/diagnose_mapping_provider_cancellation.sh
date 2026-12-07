#!/usr/bin/env bash
# Branch-only experiment. The diagnostic workflow never emits full protocol acceptance.
set -euo pipefail
source "$(dirname "$0")/instrumentation_result.sh"
out="$RUNNER_TEMP/interop/evidence"
test "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(timeout 5s adb shell getprop ro.build.version.sdk | tr -d '\r')" = 35
pkg=io.github.gamesbyian.chunks
class="$pkg.MappingProviderBinderCancellationProbeTest"
case=mapperRefusesHeldDirectoryWhileTheRealBinderCallIsStillPending
raw="$out/instrumentation-mapping-cancellation.txt"
timeout --signal=TERM --kill-after=10s 90s adb shell am instrument --user 0 -w -r \
  -e class "$class#$case" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$raw" 2>&1
instrumentation_passed "$raw" 1
junit="$out/TEST-mapping-cancellation.xml"
python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$junit" --require-case "$class#$case"
echo "CHUNKS_MAPPING_PROVIDER_DIAGNOSTIC: mapper ended its wait while the real directory Binder call stayed held"

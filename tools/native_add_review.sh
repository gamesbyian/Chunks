#!/usr/bin/env bash
# Native instrumentation and real PNG validation in one Bash invocation.
set -euo pipefail
adb shell wm size 1080x2400
adb shell wm density 420
adb shell settings put system font_scale 1.0
# AndroidJUnitRunner's numShards/shardIndex divides ALL ordinary Add tests
# across independent emulators. Never skip a class to meet a time budget.
count=${CHUNKS_NATIVE_ADD_SHARD_COUNT:-1}
index=${CHUNKS_NATIVE_ADD_SHARD_INDEX:-0}
[[ "$count" =~ ^[1-9][0-9]*$ && "$index" =~ ^[0-9]+$ ]] || {
  echo "CHUNKS_NATIVE_DIAGNOSTIC: invalid_shard_parameters"; exit 1;
}
(( index < count && count <= 4 )) || {
  echo "CHUNKS_NATIVE_DIAGNOSTIC: invalid_shard_range"; exit 1;
}
# The exact disposable-daemon mapping method is required by its own protocol lane.
qb_mapping='io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest#qbittorrentDetailsVerifiesReadOnlyFolderAndRefusesChangedBytesAndRevokedGrant'
args=("-Pandroid.testInstrumentationRunnerArguments.notClass=io.github.gamesbyian.chunks.SystemFontScaleComposeInstrumentedTest,io.github.gamesbyian.chunks.LocalSpaceHoldServiceInstrumentedTest,$qb_mapping")
if (( count > 1 )); then
  args+=("-Pandroid.testInstrumentationRunnerArguments.numShards=$count")
  args+=("-Pandroid.testInstrumentationRunnerArguments.shardIndex=$index")
fi
echo "CHUNKS_NATIVE_DIAGNOSTIC: shard_index=$index shard_count=$count"
set +e
gradle --no-daemon :app:connectedDebugAndroidTest "${args[@]}"
test_status=$?
set -e
mkdir -p "$RUNNER_TEMP/chunks-add-native-review"
# The screenshots exist on the device once instrumentation has finished; an
# adb transport hiccup during the pull (seen once after all 210 tests passed)
# must not be mistaken for missing evidence. Retry the pull only, then let the
# PNG validation below fail loudly if anything is still absent.
for attempt in 1 2 3; do
  if adb pull /sdcard/Pictures/ChunksAddAtlas/. "$RUNNER_TEMP/chunks-add-native-review"; then break; fi
  echo "CHUNKS_NATIVE_DIAGNOSTIC: screenshot pull attempt $attempt failed"
  adb wait-for-device || true
  sleep 3
done
if [ "$test_status" -ne 0 ]; then
  echo "CHUNKS_NATIVE_DIAGNOSTIC: instrumentation failed; any captured PNGs were retained"
  exit "$test_status"
fi
# The required screenshot inventory is validated across all shard artifacts in
# the coordinator. Validating only one shard here would falsely report missing
# screenshots captured by the other independent emulator.
if (( count > 1 )); then
  echo "CHUNKS_NATIVE_DIAGNOSTIC: screenshot_validation=delegated_to_coordinator"
  exit 0
fi
export CHUNKS_ATLAS_MANIFEST="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/native_atlas_manifest.json"
python3 - <<'PY'
from pathlib import Path
import json, os, sys
root=Path(os.environ["RUNNER_TEMP"])/"chunks-add-native-review"
manifest_path=Path(os.environ["CHUNKS_ATLAS_MANIFEST"])
sys.path.insert(0, str(manifest_path.parent))
from png_header import png_dimensions
with manifest_path.open(encoding="utf-8") as source:
    manifest=json.load(source)
for name in [e["image"] for e in manifest["required"]]:
    w,h=png_dimensions(root/name)
    assert w>=300 and h>=500
    print("CHUNKS_ADD_NATIVE_ATLAS validated",name,w,h)
PY

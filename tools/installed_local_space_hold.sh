#!/usr/bin/env bash
# Exact installed service witness on the lifecycle workflow's disposable API35 emulator.
set -euo pipefail
pkg=io.github.gamesbyian.chunks
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"

# The earlier timeout check installed the current APK pair. Close its app-private
# state before any of the following journeys acquire external provider ownership.
serial="$(timeout 5s adb get-serialno | tr -d '\r\n')"
if [[ ! "$serial" =~ ^emulator-[0-9]+$ || ( -n "${ADB_SERIAL:-}" && "$ADB_SERIAL" != "$serial" ) ]]; then
  echo 'CHUNKS_SPACE_HOLD: require one positively identified emulator before reset'
  exit 2
fi
export ANDROID_SERIAL="$serial"
qemu="$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')"
sdk="$(timeout 5s adb shell getprop ro.build.version.sdk | tr -d '\r\n')"
if [[ "$qemu" != 1 || "$sdk" != 35 ]]; then
  echo 'CHUNKS_SPACE_HOLD: disposable API35 emulator required before reset'
  exit 2
fi
timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success

scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
out="${RUNNER_TEMP:?}/chunks-installed-space-hold"
mkdir -p "$out"
git rev-parse HEAD > "$out/source-sha"
git rev-parse HEAD^{tree} > "$out/source-tree"
for method in realVolumeFloorHoldsOnlyTheIncompleteJobAndKeepsTheExplicitResume savedFolderLimitHoldsOnlyTheDownloadThatDoesNotFit unansweredRequestsHoldOneExactNativeRegistration; do
case_name="$pkg.LocalSpaceHoldServiceInstrumentedTest#$method"
run_status=0
timeout --signal=TERM --kill-after=15s 4m adb shell am instrument --user 0 -w -r \
  -e class "$case_name" -e chunksSpaceHold 1 "$runner" > "$scratch/instrumentation.txt" 2>&1 || run_status=$?
receipt_status=0
python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt" \
  --junit "$out/TEST-$method.xml" --require-case "$case_name" || receipt_status=$?
if (( run_status != 0 || receipt_status != 0 )); then
  echo "CHUNKS_SPACE_HOLD: exact installed witness failed adb_exit=$run_status receipt_exit=$receipt_status"
  exit 1
fi
timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success
done
echo 'CHUNKS_SPACE_HOLD: actual volume floor, confirmed hold, saved folder limit, active seeding and explicit Resume verified'

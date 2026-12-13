#!/usr/bin/env bash
# Deliberately isolated research: no production Remove call and no public files.
set -euo pipefail
: "${RUNNER_TEMP:?}" "${GITHUB_SHA:?}"
# Verify disposable guest before the authorized test's private fixture deletion.
[[ "${ANDROID_SERIAL:-}" =~ ^emulator-[0-9]+$ ]]
[[ "$(timeout 10s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
api="$(timeout 10s adb shell getprop ro.build.version.sdk | tr -d '\r\n')"
[[ "$api" == 29 || "$api" == 35 ]]
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
out="$RUNNER_TEMP/chunks-native-delete-android"
test ! -e "$out"
mkdir "$out"
pkg=io.github.gamesbyian.chunks
verify_apk() {
  local package="$1" apk="$2" path reply proof
  reply="$(timeout 120s adb install -r -t "$apk" 2>&1)" || return 1
  [[ "$(grep -Fxc Success <<< "$reply")" == 1 ]]
  path="$(timeout 15s adb shell pm path "$package" | tr -d '\r\n')"
  [[ "$path" =~ ^package:/data/app/[a-zA-Z0-9_./+=~-]+/base\.apk$ ]]
  proof="$(timeout --kill-after=5s 90s bash tools/verify_installed_apk_bytes.sh "$apk" "${path#package:}" "$out/pulled.apk")"
  printf 'package=%s %s\n' "$package" "$proof" | tee -a "$out/installed-identity.txt"
}
verify_apk "$pkg" app/build/outputs/apk/debug/app-debug.apk
verify_apk "$pkg.test" app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
case_name='io.github.gamesbyian.chunks.NativeDeleteFilesBoundaryInstrumentedTest#nativeDeleteAlertAndIndependentAbsenceDoNotTouchForeignBytes'
set +e
timeout 90 adb shell am instrument -w -r \
  -e chunks_disposable_native_delete authorized \
  -e class "$case_name" \
  io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner \
  > "$out/raw.txt" 2>&1
command_status=$?
python3 tools/parse_instrumentation_stream.py \
  --raw "$out/raw.txt" --junit "$out/TEST-native-delete.xml" --require-case "$case_name"
junit_status=$?
set -e
if (( command_status != 0 || junit_status != 0 )); then
  echo "CHUNKS_DELETE_RESEARCH: actual isolated Android assertion/runner failed"
  exit 1
fi
echo "CHUNKS_DELETE_RESEARCH: isolated Android JUnit executed and passed"

# Additional diagnostic on a generated app-private cache fixture only.
witness='io.github.gamesbyian.chunks.engine.LocalVerifiedDeletionInstrumentedTest#onlyTheReviewedSingleFileIsRemovedAfterFullNativeAndDiskChecks'
timeout 180 adb shell am instrument -w -r -e class "$witness" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$out/exact-raw.txt" 2>&1
echo "LOCAL_V2_DELETE_CASE $witness"
grep -Eo "java.(nio.file.[[:alnum:]]+Exception|lang.[[:alnum:]]+Error)" "$out/exact-raw.txt" |head -1 || true
python3 tools/parse_instrumentation_stream.py --raw "$out/exact-raw.txt" --junit "$out/TEST-v2-deletion.xml" --require-case "$witness"

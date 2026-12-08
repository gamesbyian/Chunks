#!/usr/bin/env bash
set -euo pipefail
work=$(realpath "$1")
pkg=io.github.gamesbyian.chunks.sevenzprobe
expected=$(cat "$work/expected")
[[ "$expected" =~ ^[0-9a-f]{64}$ ]]
[[ "${ANDROID_SERIAL:-}" =~ ^emulator-[0-9]+$ ]]
[[ "$(adb shell getprop ro.kernel.qemu)" == 1 ]]
timeout 75s adb install "$work/probe.apk" | grep -Fx Success
path=$(adb shell pm path "$pkg")
[[ "$path" =~ ^package:/data/app/[a-zA-Z0-9_./+=~-]+/base\.apk$ ]]
bash tools/verify_installed_apk_bytes.sh "$work/probe.apk" "${path#package:}" "$work/installed.apk"
timeout --kill-after=10s 60s adb shell am instrument -w -e expected "$expected" \
    "$pkg/.IsolatedSevenZipInstrumentation" | tee "$work/instrumentation.txt"
grep -Fx "CHUNKS_7ZIP_ISOLATED: bytes=24000 sha256=$expected readonly_volumes=3 refusals=3 inputs_unchanged=true" \
    "$work/instrumentation.txt"
grep -Fx 'INSTRUMENTATION_CODE: -1' "$work/instrumentation.txt"

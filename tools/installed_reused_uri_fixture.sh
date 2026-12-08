#!/usr/bin/env bash
# Prove that the separate debug SAF provider still exercises both existing-URI refusals.
set -euo pipefail

[[ "${ANDROID_SERIAL:-}" =~ ^emulator-[0-9]+$ ]]
[[ "$(timeout 10s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
[[ "$(timeout 10s adb shell getprop ro.build.version.sdk | tr -d '\r\n')" == 35 ]]

pkg=io.github.gamesbyian.chunks
test_class="$pkg.SafProviderReusedUriInstrumentedTest"
out="${RUNNER_TEMP:?}/chunks-reused-uri-fixture"
mkdir -p "$out"
scratch="$(mktemp -d)"
trap 'rm -rf -- "$scratch"' EXIT

for method in actualProviderReturningExistingUriIsRejectedAndLeavesForeignBytesUnchanged nameMatchingExistingUriAlsoRefuses; do
    case_name="$test_class#$method"
    timeout --signal=TERM --kill-after=10s 90s adb shell am instrument --user 0 -w -r \
        -e class "$case_name" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrument.txt"
    python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrument.txt" \
        --require-case "$case_name" --junit "$out/TEST-$method.xml"
done

#!/usr/bin/env bash
# Run the same installed cases and APK bytes on disposable API 35 and 37 guests.
set -euo pipefail

pkg=io.github.gamesbyian.chunks
expected_api="${CHUNKS_RUNTIME_API:?}"
case "$expected_api" in 35|37) ;; *) exit 2 ;; esac
scope="${CHUNKS_RUNTIME_SCOPE:-smoke}"
case "$scope" in smoke|storage|remote|resume-death|e1-registration) ;; *) exit 2 ;; esac
[[ "${ANDROID_SERIAL:-}" =~ ^emulator-[0-9]+$ ]]
[[ "$(timeout 10s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
api="$(timeout 10s adb shell getprop ro.build.version.sdk | tr -d '\r\n')"
[[ "$api" == "$expected_api" ]]
[[ "$(timeout 10s adb shell getprop ro.product.cpu.abi | tr -d '\r\n')" == x86_64 ]]
source_sha="$(git rev-parse HEAD)"
source_tree="$(git rev-parse HEAD^{tree})"
[[ "$source_sha" == "${GITHUB_SHA:?}" ]]

out="${RUNNER_TEMP:?}/chunks-runtime-compatibility"
mkdir -p "$out"
scratch="$(mktemp -d)"
trap 'rm -rf -- "$scratch"' EXIT
revision="$(sed -n 's/^Pkg.Revision[[:space:]]*=[[:space:]]*//p' \
    "${ANDROID_HOME:?}/system-images/android-${CHUNKS_RUNTIME_IMAGE:?}/google_apis/x86_64/source.properties")"
[[ "$revision" =~ ^[0-9]+(\.[0-9]+)*$ ]]
printf 'CHUNKS_RUNTIME: api=%s abi=x86_64 image_revision=%s commit=%s tree=%s run=%s attempt=%s\n' \
    "$api" "$revision" "$source_sha" "$source_tree" "${GITHUB_RUN_ID:?}" "${GITHUB_RUN_ATTEMPT:?}" \
    | tee "$out/installed-identity.txt"

install_and_verify() {
    local package="$1" apk="$2" reply path identity
    reply="$(timeout --kill-after=5s 120s adb install "$apk" 2>&1)" || return 1
    [[ "$(grep -Fxc Success <<< "${reply//$'\r'/}")" == 1 ]] || return 1
    if grep -qiE '(^|[[:space:]])Failure|INSTALL_(FAILED|PARSE_FAILED)_' <<< "$reply"; then
        return 1
    fi
    path="$(timeout 15s adb shell pm path "$package" | tr -d '\r\n')" || return 1
    [[ "$path" =~ ^package:/data/app/[a-zA-Z0-9_./+=~-]+/base\.apk$ ]] || return 1
    identity="$(timeout --kill-after=5s 90s bash tools/verify_installed_apk_bytes.sh \
        "$apk" "${path#package:}" "$scratch/installed.apk")" || return 1
    printf 'package=%s %s\n' "$package" "$identity" | tee -a "$out/installed-identity.txt"
}

install_and_verify "$pkg" app/build/outputs/apk/debug/app-debug.apk
install_and_verify "$pkg.test" app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
version="$(timeout 15s adb shell dumpsys package "$pkg" | tr -d '\r' | sed -n 's/^[[:space:]]*versionName=//p')"
if [[ "$version" != "0.1.0-dev+${source_sha:0:12}" ]]; then
    echo 'CHUNKS_RUNTIME: installed version did not identify the exact source' >&2
    exit 1
fi
printf 'version=%s\n' "$version" | tee -a "$out/installed-identity.txt"
printf 'scope=%s\n' "$scope" | tee -a "$out/installed-identity.txt"

[[ "$scope" == smoke ]]
fixture="$RUNNER_TEMP/chunks-biglybt-fixture"
python3 experiments/biglybt-app-inventory/run.py "$fixture/BiglyBT.jar" "$fixture/xmwebui.zip" \
    bash tools/installed_biglybt_inspection_case.sh "$out" "$scratch"

# Start the additional fixture after both APKs have installed and passed the
# already qualified BiglyBT route on this exact guest.
fixture="$RUNNER_TEMP/chunks-aria2-inspection"
mkdir -m 700 "$fixture"
python3 experiments/remote-client-expansion/aria2_installed_inspection_fixture.py "$fixture" > "$fixture/daemon.log" 2>&1 &
daemon=$!
cleanup_aria2() {
    kill -TERM "$daemon" 2>/dev/null || true
    wait "$daemon" || true
    timeout 20s adb reverse --remove tcp:19092 >/dev/null || true
    rm -rf -- "$scratch"
}
trap cleanup_aria2 EXIT
for attempt in {1..40}; do
    if [[ -s "$fixture/ready-port" ]]; then break; fi
    kill -0 "$daemon"
    sleep 0.3
done
port="$(cat "$fixture/ready-port")"
token="$(cat "$fixture/fixture-token")"
hash="$(cat "$fixture/expected-hash")"
[[ "$port" =~ ^[1-9][0-9]{3,4}$ && "$token" =~ ^[A-Za-z0-9_-]{30,64}$ && "$hash" =~ ^[0-9a-f]{40}$ ]]
(( port <= 65535 ))
token_b64="$(printf %s "$token" | base64 -w 0)"
printf '::add-mask::%s\n' "$token"
printf '::add-mask::%s\n' "$token_b64"
timeout 20s adb reverse tcp:19092 "tcp:$port" >/dev/null
timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success
method=connectsToTheDisposableAria2InventoryAndCopiesOnlyItsReportedHash
case_name="$pkg.AdditionalClientInspectionInstalledTest#$method"
status=0
timeout --signal=TERM --kill-after=15s 4m adb shell am instrument --user 0 -w -r \
    -e chunksAria2Inspection authorized -e chunksAria2TokenB64 "$token_b64" \
    -e chunksAria2ExpectedHash "$hash" -e class "$case_name" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrumentation.txt" 2>&1 || status=$?
receipt=0
python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt" \
    --junit "$out/TEST-$method.xml" --require-case "$case_name" || receipt=$?
printf 'case=%s adb=%s receipt=%s\n' "$case_name" "$status" "$receipt" >> "$out/cases.txt"
(( status == 0 && receipt == 0 ))
kill -TERM "$daemon"
wait "$daemon"
grep -Fx verified "$fixture/verified-stopped-bystanders"

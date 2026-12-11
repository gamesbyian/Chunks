#!/usr/bin/env bash
# Plant a physical hardlink after review on a disposable debug emulator.
set -euo pipefail

[[ "${ANDROID_SERIAL:-}" =~ ^emulator-[0-9]+$ ]]
[[ "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
[[ "$(timeout 5s adb shell getprop ro.debuggable | tr -d '\r\n')" == 1 ]]
initial_uid="$(timeout 5s adb shell id -u | tr -d '\r\n')"
[[ "$initial_uid" =~ ^[0-9]+$ ]]
pkg=io.github.gamesbyian.chunks
case_name="$pkg.LocalEngineScreenInstrumentedTest#realHardlinkBlocksDeleteAtDispatchAndReviewWhileKeepPreservesBothNames"
ticket="${GITHUB_RUN_ID:?}${GITHUB_RUN_ATTEMPT:?}"
[[ "$ticket" =~ ^[0-9]{1,32}$ ]]
dir="/data/user/0/$pkg/files/local-remove-review-$ticket"
raw="${RUNNER_TEMP:?}/chunks-local-hardlink.txt"
junit="${1:?Local hardlink JUnit path required}"

await_uid() {
    local expected="$1" deadline=$((SECONDS + 25)) observed
    while (( SECONDS < deadline )); do
        if observed="$(timeout 3s adb shell id -u 2>/dev/null | tr -d '\r\n')" && [[ "$observed" == "$expected" ]]; then
            return 0
        fi
        sleep 0.25
    done
    return 1
}

restore_adb() {
    local status=$?
    if [[ "$initial_uid" != 0 ]]; then
        local unroot_status=0
        # adbd can close its transport while applying unroot. The command
        # exit code alone cannot say which identity the restarted daemon uses.
        timeout 15s adb unroot >/dev/null || unroot_status=$?
        if ! await_uid "$initial_uid"; then
            echo 'CHUNKS_LOCAL_DELETE_FIXTURE: could not restore the original ADB identity'
            status=1
        elif (( unroot_status != 0 )); then
            echo 'CHUNKS_LOCAL_DELETE_FIXTURE: observed the original ADB identity after transport interruption'
        fi
    fi
    exit "$status"
}
trap restore_adb EXIT
root_status=0
timeout 15s adb root >/dev/null || root_status=$?
if ! await_uid 0; then
    echo 'CHUNKS_LOCAL_DELETE_FIXTURE: could not confirm root ADB identity'
    exit 1
elif (( root_status != 0 )); then
    echo 'CHUNKS_LOCAL_DELETE_FIXTURE: observed root ADB identity after transport interruption'
fi

timeout --kill-after=10s 150s adb shell am instrument --user 0 -w -r \
    -e class "$case_name" -e chunksHardlinkFixture "$ticket" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$raw" 2>&1 &
instrument=$!
planted=0
deadline=$((SECONDS + 45))
while (( SECONDS < deadline )) && kill -0 "$instrument" 2>/dev/null; do
    if timeout 3s adb shell test -f "$dir/preview-ready"; then
        if timeout 10s adb shell ln "$dir/payload.bin" "$dir/second-name.bin"; then
            planted=1
        fi
        break
    fi
    sleep 0.2
done
instrument_status=0
wait "$instrument" || instrument_status=$?
receipt_status=0
python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$junit" \
    --require-case "$case_name" || receipt_status=$?
printf 'CHUNKS_LOCAL_DELETE_FIXTURE: physical_link=%s adb=%s receipt=%s\n' \
    "$planted" "$instrument_status" "$receipt_status"
(( planted == 1 && instrument_status == 0 && receipt_status == 0 ))

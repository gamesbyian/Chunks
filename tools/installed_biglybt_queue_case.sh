#!/usr/bin/env bash
# Executed inside the lifetime of the disposable, restricted fixture relay.
set -euo pipefail
out="${1:?}"
scratch="${2:?}"
pkg=io.github.gamesbyian.chunks
fixture_endpoint="${CHUNKS_BIGLY_DISPOSABLE_ENDPOINT:?}"
password="${CHUNKS_BIGLY_DISPOSABLE_PASSWORD:?}"
[[ "$fixture_endpoint" =~ ^http://127\.0\.0\.1:([1-9][0-9]{3,4})/transmission/rpc$ ]]
fixture_port="${BASH_REMATCH[1]}"
(( fixture_port <= 65535 ))
[[ "$password" =~ ^[a-f0-9]{36}$ ]]
password_b64="$(printf %s "$password" | base64 -w 0)"
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
    printf '::add-mask::%s\n' "$password_b64"
fi
timeout 20s adb reverse tcp:19096 "tcp:$fixture_port" >/dev/null
trap 'timeout 20s adb reverse --remove tcp:19096 >/dev/null || true' EXIT
class="$pkg.InstalledBiglyBtQueueTest"
method=reviewsAndMovesOnlyTheExactStoppedJob
case_name="$class#$method"
echo "CHUNKS_RUNTIME_CASE: $case_name"
timeout 20s adb logcat -b events -c || true
status=0
timeout --signal=TERM --kill-after=15s 6m adb shell am instrument --user 0 -w -r \
    -e chunksBiglyBtQueue authorized -e chunksBiglyBtTokenB64 "$password_b64" \
    -e class "$case_name" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrumentation.txt" 2>&1 || status=$?
receipt=0
python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt" \
    --junit "$out/TEST-$method.xml" --require-case "$case_name" || receipt=$?
printf 'case=%s adb=%s receipt=%s\n' "$case_name" "$status" "$receipt" > "$out/cases.txt"
if (( status != 0 || receipt != 0 )); then
    # Chunks drops an open review when its screen stops. Say whether that happened, by event and component only.
    timeout 20s adb logcat -b events -d -v time 2>/dev/null |
        grep -oE '^[0-9-]+ [0-9:.]+|(am_anr|am_crash|wm_on_(create|start|resume|paused|stop|restart|destroy|top_resumed_lost)[a-z_]*|input_focus)|(io\.github\.gamesbyian\.chunks|com\.(google\.)?android)[A-Za-z0-9_./]*' |
        paste -sd' ' | sed -E 's/ ([0-9]{2}-[0-9]{2} )/\n\1/g' |
        grep -E 'am_|wm_on_|input_focus' | tail -n 60 | sed 's/^/CHUNKS_SCREEN_EVENT: /' || true
fi
(( status == 0 && receipt == 0 ))

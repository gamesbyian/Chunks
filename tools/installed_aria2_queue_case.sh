#!/usr/bin/env bash
set -euo pipefail
out="${1:?}"
scratch="${2:?}"
pkg=io.github.gamesbyian.chunks
port="${CHUNKS_ARIA2_PORT:?}"
source_b64="${CHUNKS_ARIA2_SOURCE:?}"
[[ "$source_b64" =~ ^[A-Za-z0-9+/]+=*$ ]]
fixture_value="${CHUNKS_ARIA2_SECRET:?}"
[[ "$port" =~ ^[1-9][0-9]{3,4}$ && "$fixture_value" =~ ^[A-Za-z0-9_-]{43}$ ]]
(( port <= 65535 ))
fixture_value_b64="$(printf %s "$fixture_value" | base64 -w 0)"
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
    printf '::add-mask::%s\n' "$fixture_value" "$fixture_value_b64"
fi
timeout 20s adb reverse tcp:19097 "tcp:$port" >/dev/null
trap 'timeout 20s adb reverse --remove tcp:19097 >/dev/null || true' EXIT
method=reviewsTheFullWaitingListAndMovesOnlyTheSelectedPausedTorrent
case_name="$pkg.InstalledAria2QueueTest#$method"
echo "CHUNKS_RUNTIME_CASE: $case_name"
status=0
timeout --signal=TERM --kill-after=15s 4m adb shell am instrument --user 0 -w -r     -e chunksAria2Queue authorized -e chunksAria2Source "$source_b64" -e chunksAria2TokenB64 "$fixture_value_b64" -e class "$case_name"     "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrumentation.txt" 2>&1 || status=$?
# Only emit bounded, predefined instrumentation milestones. Never dump app logs.
timeout 10s adb logcat -d -v raw -s ChunksAriaStages:I | tr -d '\r' |
    grep -xE 'inventory|saved|cancel|confirm|reconcile|open|submit|receipt|readback|active|paused|transport-(DNS|REFUSED|TIMEOUT|NO_ROUTE|TLS_CERTIFICATE|TLS|CONNECTION_LOST|UNKNOWN)' |
    sed 's/^/CHUNKS_ARIA2_STAGE /' || true
receipt=0
python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt"     --junit "$out/TEST-$method.xml" --require-case "$case_name" || receipt=$?
printf 'case=%s adb=%s receipt=%s\n' "$case_name" "$status" "$receipt" > "$out/cases.txt"
(( status == 0 && receipt == 0 ))

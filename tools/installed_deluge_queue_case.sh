#!/usr/bin/env bash
set -euo pipefail
out="${1:?}"
scratch="${2:?}"
pkg=io.github.gamesbyian.chunks
b64() { printf '%s' "$1" | base64 -w 0; }
pass_b64="$(b64 "${CHUNKS_DELUGE_QUEUE_PASSWORD:?}")"
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then printf '::add-mask::%s\n' "$pass_b64"; fi
timeout 20s adb reverse tcp:19112 tcp:19112 >/dev/null
trap 'timeout 15s adb reverse --remove tcp:19112 >/dev/null || true' EXIT

method=installedDelugeQueueRequiresReviewAndRestoresTheExactStoppedRoster
case_name="$pkg.ProtocolClientInstalledJourneyTest#$method"
status=0
timeout --signal=TERM --kill-after=15s 6m adb shell am instrument --user 0 -w -r \
    -e chunks_deluge_queue authorized -e chunks_deluge_queue_password_b64 "$pass_b64" \
    -e chunks_deluge_queue_daemon_b64 "$(b64 "${CHUNKS_DELUGE_QUEUE_DAEMON:?}")" \
    -e chunks_deluge_queue_hashes_b64 "$(b64 "${CHUNKS_DELUGE_QUEUE_HASHES:?}")" \
    -e class "$case_name" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrumentation.txt" 2>&1 || status=$?
receipt=0
python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt" \
    --junit "$out/TEST-$method.xml" --require-case "$case_name" || receipt=$?
printf 'case=%s adb=%s receipt=%s\n' "$case_name" "$status" "$receipt" > "$out/cases.txt"
if (( status != 0 || receipt != 0 )); then
    # Preserve the fixed failed move name without logging remote text or credentials.
    grep -Eo 'Timed out: confirmed Deluge queue (front|earlier|later|back)' "$scratch/instrumentation.txt" | head -n 1 || true
    exit 1
fi

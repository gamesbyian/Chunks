#!/usr/bin/env bash
# Runs inside the real, isolated rTorrent fixture's read-only gateway lifetime.
set -euo pipefail
out="${1:?}"
scratch="${2:?}"
port="${CHUNKS_RTORRENT_PIECE_PORT:?}"
hash="${CHUNKS_RTORRENT_PIECE_HASH:?}"
password="${CHUNKS_RTORRENT_PIECE_PASSWORD:?}"
[[ "$port" =~ ^[1-9][0-9]{3,4}$ && "$hash" =~ ^[0-9a-f]{40}$ && "$password" =~ ^[0-9a-f]{36}$ ]]
(( port <= 65535 ))
token_b64="$(printf %s "$password" | base64 -w 0)"
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
    printf '::add-mask::%s\n' "$token_b64"
fi
timeout 20s adb reverse tcp:19093 "tcp:$port" >/dev/null
trap 'timeout 20s adb reverse --remove tcp:19093 >/dev/null || true' EXIT
pkg=io.github.gamesbyian.chunks
method=canonicalDetailsCopiesTheCheckedStoppedRTorrentPieceMap
case_name="$pkg.InstalledRTorrentPieceMapTest#$method"
printf 'CHUNKS_RUNTIME_CASE: %s\n' "$case_name"
status=0
timeout --signal=TERM --kill-after=15s 5m adb shell am instrument --user 0 -w -r \
    -e chunksRTorrentPieceMap authorized -e chunksRTorrentPieceHash "$hash" \
    -e chunksRTorrentPieceTokenB64 "$token_b64" -e class "$case_name" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrumentation.txt" 2>&1 || status=$?
receipt=0
python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt" \
    --junit "$out/TEST-$method.xml" --require-case "$case_name" || receipt=$?
printf 'case=%s adb=%s receipt=%s\n' "$case_name" "$status" "$receipt" > "$out/cases.txt"
(( status == 0 && receipt == 0 ))

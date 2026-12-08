#!/usr/bin/env bash
# Run inside the lifetime of the authenticated, read-only fixture relay.
set -euo pipefail
out="${1:?}"
scratch="${2:?}"
port="${CHUNKS_ARIA2_PORT:?}"
positions="${CHUNKS_ARIA2_POSITIONS:?}"
secret="${CHUNKS_ARIA2_SECRET:?}"
fixture_root="${CHUNKS_ARIA2_FIXTURE_ROOT:?}"
[[ "$fixture_root" =~ ^/tmp/chunks-installed-aria2-[a-zA-Z0-9_]+/aria2$ ]]
[[ "$port" =~ ^[1-9][0-9]{3,4}$ && "$positions" =~ ^[0-9a-f]{40}:2,[0-9a-f]{40}:3$ && "$secret" =~ ^[A-Za-z0-9_-]{43}$ ]]
(( port <= 65535 ))
token_b64="$(printf %s "$secret" | base64 -w 0)"
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
    printf '::add-mask::%s\n' "$token_b64"
fi
timeout 20s adb reverse tcp:19095 "tcp:$port" >/dev/null
trap 'timeout 20s adb reverse --remove tcp:19095 >/dev/null || true' EXIT
pkg=io.github.gamesbyian.chunks
method=connectionInspectionShowsPositionsFromTheFullNativeWaitingRoster
case_name="$pkg.InstalledAria2WaitingTest#$method"
printf 'CHUNKS_RUNTIME_CASE: %s\n' "$case_name"
status=0
timeout --signal=TERM --kill-after=15s 4m adb shell am instrument --user 0 -w -r \
    -e chunksAria2Inspection authorized -e chunksAria2TokenB64 "$token_b64" \
    -e chunksAria2Positions "$positions" -e chunksAria2FixtureRoot "$fixture_root" -e class "$case_name" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrumentation.txt" 2>&1 || status=$?
receipt=0
python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt" \
    --junit "$out/TEST-$method.xml" --require-case "$case_name" || receipt=$?
printf 'case=%s adb=%s receipt=%s\n' "$case_name" "$status" "$receipt" > "$out/cases.txt"
(( status == 0 && receipt == 0 ))

#!/usr/bin/env bash
# Executed inside the lifetime of the disposable, read-only fixture relay.
set -euo pipefail
out="${1:?}"
scratch="${2:?}"
pkg=io.github.gamesbyian.chunks
fixture_endpoint="${CHUNKS_BIGLY_DISPOSABLE_ENDPOINT:?}"
expected_hash="${CHUNKS_BIGLY_EXPECTED_HASH:?}"
positions="${CHUNKS_BIGLY_EXPECTED_POSITIONS:?}"
password="${CHUNKS_BIGLY_DISPOSABLE_PASSWORD:?}"
[[ "$fixture_endpoint" =~ ^http://127\.0\.0\.1:([1-9][0-9]{3,4})/transmission/rpc$ ]]
fixture_port="${BASH_REMATCH[1]}"
(( fixture_port <= 65535 ))
[[ "$expected_hash" =~ ^[0-9A-F]{40}$ && "$password" =~ ^[a-f0-9]{36}$ ]]
[[ "$positions" =~ ^[0-9A-F]{40}:[1-3](,[0-9A-F]{40}:[1-3]){2}$ ]]
password_b64="$(printf %s "$password" | base64 -w 0)"
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
    printf '::add-mask::%s\n' "$password_b64"
fi
timeout 20s adb reverse tcp:19096 "tcp:$fixture_port" >/dev/null
trap 'timeout 20s adb reverse --remove tcp:19096 >/dev/null || true' EXIT
class="$pkg.AdditionalClientInspectionInstalledTest"
method=connectsToTheDisposableBiglyBtInventoryAndCopiesOnlyItsReportedHash
case_name="$class#$method"
echo "CHUNKS_RUNTIME_CASE: $case_name"
status=0
timeout --signal=TERM --kill-after=15s 4m adb shell am instrument --user 0 -w -r \
    -e chunksBiglyBtInspection authorized -e chunksBiglyBtTokenB64 "$password_b64" \
    -e chunksBiglyBtExpectedHash "$expected_hash" -e chunksBiglyBtExpectedPositions "$positions" -e class "$case_name" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrumentation.txt" 2>&1 || status=$?
receipt=0
python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt" \
    --junit "$out/TEST-$method.xml" --require-case "$case_name" || receipt=$?
printf 'case=%s adb=%s receipt=%s\n' "$case_name" "$status" "$receipt" > "$out/cases.txt"
(( status == 0 && receipt == 0 ))

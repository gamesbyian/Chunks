#!/usr/bin/env bash
set -euo pipefail
out="${1:?}"
scratch="${2:?}"
pkg=io.github.gamesbyian.chunks
port="${CHUNKS_SONARR_FIXTURE_PORT:?}"
fixture_value="${CHUNKS_SONARR_FIXTURE_VALUE:?}"
[[ "$port" =~ ^[1-9][0-9]{3,4}$ && "$fixture_value" =~ ^[0-9a-f]{32}$ ]]
(( port <= 65535 ))
timeout 20s adb reverse tcp:19098 "tcp:$port" >/dev/null
trap 'timeout 20s adb reverse --remove tcp:19098 >/dev/null || true' EXIT
method=authenticatesRealSonarrAndCopiesOnlyAggregateHealth
case_name="$pkg.InstalledSonarrConnectionTest#$method"
echo "CHUNKS_RUNTIME_CASE: $case_name"
status=0
timeout --signal=TERM --kill-after=15s 4m adb shell am instrument --user 0 -w -r     -e chunksSonarrCheck authorized -e chunksSonarrFixtureValue "$fixture_value" -e class "$case_name"     "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrumentation.txt" 2>&1 || status=$?
receipt=0
python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt"     --junit "$out/TEST-$method.xml" --require-case "$case_name" || receipt=$?
printf 'case=%s adb=%s receipt=%s\n' "$case_name" "$status" "$receipt" > "$out/cases.txt"
(( status == 0 && receipt == 0 ))

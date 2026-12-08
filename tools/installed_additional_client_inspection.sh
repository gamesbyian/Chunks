#!/usr/bin/env bash
# Called after the paired runner checks the disposable guest and both installed APKs.
set -euo pipefail
out="${1:?}"
scratch="${2:?}"
pkg=io.github.gamesbyian.chunks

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

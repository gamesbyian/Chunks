#!/usr/bin/env bash
set -euo pipefail
out="${1:?}"
scratch="${2:?}"
pkg=io.github.gamesbyian.chunks
port="${CHUNKS_MANAGER_FIXTURE_PORT:?}"
fixture_value="${CHUNKS_MANAGER_FIXTURE_VALUE:?}"
[[ "$port" =~ ^[1-9][0-9]{3,4}$ && "$fixture_value" =~ ^[0-9a-f]{32}$ ]]
kind="${CHUNKS_MANAGER_FIXTURE_KIND:?}"
[[ "$kind" == Sonarr || "$kind" == Radarr ]]
(( port <= 65535 ))
timeout 20s adb reverse tcp:19098 "tcp:$port" >/dev/null
trap 'timeout 20s adb reverse --remove tcp:19098 >/dev/null || true' EXIT

run_case() {
    local class_name="$1" method="$2" case_name status=0 receipt=0
    case_name="$pkg.$class_name#$method"
    timeout 15s adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -Fx Success
    printf 'CHUNKS_RUNTIME_CASE: %s manager=%s\n' "$case_name" "$kind"
    timeout --signal=TERM --kill-after=15s 4m adb shell am instrument --user 0 -w -r \
        -e chunksMediaManagerCheck authorized -e chunksMediaManagerKind "$kind" \
        ${CHUNKS_MANAGER_IMPORT:+-e chunksMediaManagerImport authorized} \
        -e chunksMediaManagerFixtureValue "$fixture_value" -e class "$case_name" \
        "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrumentation.txt" 2>&1 || status=$?
    python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt" \
        --junit "$out/TEST-$kind-$method.xml" --require-case "$case_name" || receipt=$?
    printf 'case=%s manager=%s adb=%s receipt=%s\n' "$case_name" "$kind" "$status" "$receipt" >> "$out/cases.txt"
    (( status == 0 && receipt == 0 ))
}

if [[ "${CHUNKS_MANAGER_IMPORT:-}" == 1 ]]; then
    run_case InstalledMediaManagerImportTest sendsOneCopyOnlyScanFollowsItAndNeverResends
    exit
fi
run_case InstalledMediaManagerHealthTest authenticatesSelectedNativeManagerAndCopiesAggregateHealth
run_case InstalledMediaManagerFoldersTest readsOnlyTheExactNativeLibraryFolderAndCopiesItsReportedFacts

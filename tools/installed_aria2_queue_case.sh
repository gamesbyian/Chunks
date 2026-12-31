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
marker="CHUNKS_ARIA2_QUEUE_BEGIN_$(python3 -c 'import secrets; print(secrets.token_hex(8))')"
marked=0
if timeout 10s adb shell log -p i -t ChunksFocusWitness "$marker"; then
    marked=1
fi
status=0
# The authenticated journey already took 297–299 s before Add file selection.
# Budget for the entire sequence once, including its independent daemon reads.
# Each operation, UI wait, receipt check and assertion keeps its original bound.
# The 64 global settings writes require over 1,900 authenticated RPCs
# before lifecycle, admission and Add. Keep the host relay timeout outside this guard.
timeout --signal=TERM --kill-after=15s 14m adb shell am instrument --user 0 -w -r     -e chunksAria2Queue authorized -e chunksAria2Source "$source_b64" -e chunksAria2TokenB64 "$fixture_value_b64" -e class "$case_name"     "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrumentation.txt" 2>&1 || status=$?
receipt=0
python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt"     --junit "$out/TEST-$method.xml" --require-case "$case_name" || receipt=$?
printf 'case=%s adb=%s receipt=%s\n' "$case_name" "$status" "$receipt" > "$out/cases.txt"
if (( marked && (status != 0 || receipt != 0) )); then
    # Only the fixed Compose boundary emitted during this exact invocation.
    timeout 10s adb logcat -d -v raw -s 'ChunksFocusWitness:I' 'ChunksAriaStages:I' '*:S' 2>/dev/null |
        awk -v marker="$marker" '
            $0 == marker { marked = 1; witness = ""; stage = ""; transport = ""; result = ""; next }
            marked && /^(inventory|per-transfer-limits|connect|saved|cancel|confirm|reconcile|open|submit|receipt|readback|active|paused|spare|make-room|remove-(capability|owner|receipt|queue|registration|preflight|unconfirmed)|add-(refused|submitting|checking|unverified|unclassified))$/ { stage = $0 }
            marked && /^limit-(CONCURRENT|DOWNLOAD|UPLOAD|JOB_DOWNLOAD|JOB_UPLOAD|PEERS|SPLIT|TRIES|RETRY|CONNECT|TIMEOUT|TRACKER_CONNECT|TRACKER_TIMEOUT|STOP_TIMEOUT|KEEP_ALIVE|FTP_REUSE|HOST|PEER_SPEED|OPEN_FILES|LOW_SPEED|NOT_FOUND|SELECTOR|MIN_SPLIT|SEED_RATIO|SEED_TIME|REQUIRE_ENCRYPTION|ENCRYPTION_LEVEL|PEER_EXCHANGE|LOCAL_DISCOVERY|PIECE_PRIORITY|TRACKER_INTERVAL|ALLOCATION)-(apply|restore)$/ { stage = $0; result = ""; transport = "" }
            marked && /^result-(unreadable|changed|unchanged|pending|refused|uncertain)$/ { result = $0 }
            marked && /^transport-(DNS|REFUSED|TIMEOUT|NO_ROUTE|TLS_CERTIFICATE|TLS|CONNECTION_LOST|UNKNOWN)$/ { transport = $0 }
            marked && /^CHUNKS_SAFE_DIAG compose-action phase=(lookup|reveal|refetch|dispatch|idle) category=(assertion|illegal-state|other) nodes=[0-3] enabled=(true|false) actionable=(true|false) dispatched=(true|false)$/ { witness = $0 }
            END {
                if (witness != "") print witness
                if (stage != "") print "CHUNKS_ARIA2_STAGE " stage
                if (result != "") print "CHUNKS_ARIA2_LIMIT " result
                if (transport != "") print "CHUNKS_ARIA2_TRANSPORT " transport
            }
        ' | tee "$out/compose-action.txt" || true
fi
(( status == 0 && receipt == 0 ))

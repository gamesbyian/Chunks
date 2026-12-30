#!/usr/bin/env bash
# Disposable-only: installed app against the runner's loopback Transmission,
# qBittorrent and Deluge daemons (one emulator boot, app data cleared per client).
set -euo pipefail
# Bound every Android instrumentation phase independently; timeouts are failures.
lane="${1:?required installed protocol lane}"
case "$lane" in
  transmission-rtorrent|qbittorrent-deluge|local-document|deluge-positive|transmission-fault) ;;
  *) echo "::error::Unknown installed protocol lane"; exit 1 ;;
esac
out="$RUNNER_TEMP/interop/evidence"
mkdir -p "$out"
source_sha="$(git rev-parse HEAD)"
test "$source_sha" = "${CHUNKS_SOURCE_SHA:?}"
test "$source_sha" = "${GITHUB_SHA:?}"
source_tree="$(git rev-parse HEAD^{tree})"
pkg=io.github.gamesbyian.chunks
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
app_apk=app/build/outputs/apk/debug/app-debug.apk
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb install -r "$app_apk" >/dev/null
adb install -r "$test_apk" >/dev/null
# Whole output first: an early-exiting reader can SIGPIPE a producer (141).
package_dump="$(adb shell dumpsys package "$pkg")"
version="$(sed -n 's/^[[:space:]]*versionName=//p' <<<"$package_dump" | tr -d '\r' | sed -n 1p)"
test "$version" = "0.1.0-dev+${source_sha:0:12}"
installed="$(adb shell pm path "$pkg" | sed -n 's/^package://p' | tr -d '\r' | head -1)"
{
  printf 'CHUNKS_PROTOCOL_SOURCE: commit=%s tree=%s package=%s version=%s\n' "$source_sha" "$source_tree" "$pkg" "$version"
  bash tools/verify_installed_apk_bytes.sh "$app_apk" "$installed" "$out/installed-pull-tmp.apk"
} | tee "$out/installed-identity.txt"
if [[ "$lane" == deluge-positive || "$lane" == transmission-fault ]]; then
  # The isolated diagnostics bind both installed byte streams independently.
  test_path="$(adb shell pm path "$pkg.test" | tr -d '\r\n')"
  [[ "$test_path" =~ ^package:/data/app/[a-zA-Z0-9_./+=~-]+/base\.apk$ ]]
  bash tools/verify_installed_apk_bytes.sh "$test_apk" "${test_path#package:}" "$out/test-pull-tmp.apk" |
    tee "$out/installed-test-identity.txt"
fi
proxy_pids=()
trap 'kill "${proxy_pids[@]}" 2>/dev/null || true' EXIT
start_proxy() {
  local kind=$1 port=$2
  shift 2
  python3 -I tools/interop/add_response_fault_proxy.py "$kind" "$port" "$@" &
  proxy_pids+=("$!")
  for attempt in {1..10}; do
    if curl -fsS --max-time 1 -o /dev/null "http://127.0.0.1:$port/__chunks_add_response_fault/counts"; then
      return 0
    fi
    sleep 1
  done
  echo "::error::Disposable Add fault relay failed to start for $kind"
  return 1
}
case "$lane" in
  transmission-rtorrent)
    start_proxy transmission 19191
    start_proxy rtorrent 18190
    ports=(19091 18090 19191 18190) ;;
  transmission-fault)
    start_proxy transmission 19191
    ports=(19091 19191) ;;
  qbittorrent-deluge)
    start_proxy qbittorrent 18180
    start_proxy deluge 18212
    ports=(18080 18112 18180 18212) ;;
  deluge-positive)
    start_proxy deluge 18212
    ports=(18112 18212) ;;
  local-document) ports=() ;;
esac
for port in "${ports[@]}"; do
  adb reverse tcp:$port tcp:$port >/dev/null
done
b64() { printf '%s' "$1" | base64 -w 0; }
# A timed-out host adb command does not guarantee its Android instrumentation
# process has stopped. Never start the next mutating journey against that AVD.
abort_on_instrument_timeout() {
  local status=$1 phase=$2
  if [ "$status" -eq 124 ] || [ "$status" -eq 137 ]; then
    echo "::error::Installed $phase instrumentation exceeded its deadline; stopping the campaign"
    if [[ "$lane" == deluge-positive ]]; then
      # The diagnostic publishes the typed host and exact-case partial receipts.
      exit 124
    fi
    timeout 15s adb logcat -d -t 3000 > "$out/logcat-timeout-$phase.txt" 2>&1 || true
    # #2165: name the blocked threads. The debug app is debuggable, so debuggerd -j prints its
    # Java stacks without root; fall back to root + SIGQUIT (an ANR trace). Best effort only:
    # diagnostics never change this exit status, and no input or write is sent to the app.
    local pid
    pid=$(timeout 10s adb shell pidof io.github.gamesbyian.chunks 2>/dev/null | tr -d '\r' | awk '{print $1}')
    if [ -n "$pid" ]; then
      timeout 30s adb shell debuggerd -j "$pid" > "$out/threads-timeout-$phase.txt" 2>&1 || true
      if ! grep -q '"main"' "$out/threads-timeout-$phase.txt" 2>/dev/null; then
        timeout 20s adb root >/dev/null 2>&1 || true
        timeout 10s adb wait-for-device >/dev/null 2>&1 || true
        timeout 10s adb shell kill -3 "$pid" >/dev/null 2>&1 || true
        sleep 3
        trace=$(timeout 10s adb shell ls -t /data/anr 2>/dev/null | tr -d '\r' | head -1)
        [ -n "$trace" ] && timeout 30s adb pull "/data/anr/$trace" "$out/threads-timeout-$phase.txt" >/dev/null 2>&1 || true
      fi
      echo "CHUNKS_TIMEOUT_THREADS: phase=$phase pid=$pid lines=$(wc -l < "$out/threads-timeout-$phase.txt" 2>/dev/null || echo 0)"
    fi
    exit 124
  fi
}
source "$(dirname "$0")/instrumentation_result.sh"
run_one() {
  local kind=$1 url=$2 app_url=$3 user=$4 pass=$5 mode=$6
  local class=io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest
  local test_method=protocolClientConnectTransfersDetailsAddAndRemove
  if [ "$mode" = fault ]; then test_method=installedAddAfterTheDaemonResponseIsWithheld; fi
  local raw="$out/instrumentation-$kind-$mode.txt" stages="$out/stages-$kind-$mode.txt"
  local stage_arguments=()
  if [[ "$lane" == deluge-positive ]]; then
    raw="$RUNNER_TEMP/deluge-positive-instrumentation.txt"
    stage_arguments=(-e chunks_protocol_diagnostic_stages authorized)
  elif [[ "$lane" == transmission-fault ]]; then
    # Custom status=0 milestones otherwise look like anonymous passes to the exact runner parser.
    stage_arguments=(-e chunks_protocol_diagnostic_stages transmission)
  fi
  local phase_started=$SECONDS
  echo "CHUNKS_INSTALLED_PROTOCOL: $kind $mode started (12m instrumentation deadline)"
  if [ "$kind" = DELUGE ]; then
    local boundary=installed-before
    if [ "$mode" = fault ]; then boundary=installed-fault-before; fi
    timeout 20s python3 -m tools.ci_deluge_lifetime "$boundary" --installed-lane "$lane" \
      --require-healthy || return 1
  fi
  local custom_folder="$RUNNER_TEMP/interop/dl/custom-${kind,,}"
  mkdir -p "$custom_folder"
  # Android shell sometimes resolves 'current' to USER_CURRENT (-2) after prior instrumentation.
  # This disposable emulator has a known primary user; clear exactly user 0.
  adb shell pm clear --user 0 "$pkg" >/dev/null || return 1
  if [[ "$lane" == deluge-positive || "$lane" == transmission-fault ]]; then
    timeout 10s adb logcat -c || return 1
  fi
  set +e
  # Give instrumentation an explicit primary user; CURRENT (-2) is not resolved
  # reliably after repeated app/test process launches in this disposable AVD.
  timeout --signal=TERM --kill-after=15s 12m adb shell am instrument --user 0 -w -r \
    -e class "$class#$test_method" \
    -e chunks_protocol_disposable authorized \
    -e chunks_protocol_kind_b64 "$(b64 "$kind")" \
    -e chunks_protocol_url_b64 "$(b64 "$url")" \
    -e chunks_protocol_app_url_b64 "$(b64 "$app_url")" \
    -e chunks_protocol_custom_folder_b64 "$(b64 "$custom_folder")" \
    -e chunks_protocol_user_b64 "$(b64 "$user")" \
    -e chunks_protocol_pass_b64 "$(b64 "$pass")" \
    "${stage_arguments[@]}" \
    "$runner" \
    2>&1 | tee "$raw" | TZ=UTC awk -v lane="$lane" -v timed="$kind-$mode" -v timings="$out/deluge-positive-stage-utc.txt" '
      /^INSTRUMENTATION_STATUS: chunks_stage=/ {
        sub(/\r$/, "")
        if (lane != "deluge-positive") { print; fflush() }
        if (lane != "deluge-positive" && timed == "DELUGE-positive" &&
            $0 ~ /^INSTRUMENTATION_STATUS: chunks_stage=(native-bandwidth-edit-verified-and-restored-deluge|add-dispatched-once|transfer-receipt-kept-across-recreation|add-receipt-kept-across-recreation)$/) {
          print strftime("%Y-%m-%dT%H:%M:%SZ"), $0 > timings
          fflush(timings)
        }
      }'
  local status=${PIPESTATUS[0]}
  set -e
  echo "CHUNKS_INSTALLED_PROTOCOL: $kind $mode finished after $((SECONDS - phase_started))s (instrumentation status=$status)"
  local outcome=failed
  if [ "$status" -eq 0 ] && instrumentation_passed "$raw" 1; then
    outcome=passed
  fi
  if [[ "$lane" == deluge-positive || "$lane" == transmission-fault ]]; then
    # Bind the diagnostic to the actual named executed test even if adb exits zero.
    if ! python3 tools/parse_instrumentation_stream.py --raw "$raw" \
      --junit "$out/TEST-$lane.xml" --require-case "$class#$test_method"; then
      outcome=failed
    fi
  fi
  local lifetime_status=0
  if [ "$kind" = DELUGE ]; then
    # Retain actual adb/JUnit outcome separately from host fixture acceptance.
    timeout 20s python3 -m tools.ci_deluge_lifetime "installed-$mode" \
      --installed-lane "$lane" --exit-status "$status" --instrumentation "$outcome" \
      --require-healthy || lifetime_status=$?
  fi
  local stage_status=0
  if [[ "$lane" == deluge-positive ]]; then
    timeout 10s adb logcat -d -v epoch -s 'ChunksDelugeStages:I' '*:S' |
      python3 -m tools.ci_deluge_lifetime installed-stage-log \
        --timeline "$out/deluge-positive-stage-epoch.txt" > "$stages" || stage_status=$?
  elif [[ "$lane" == transmission-fault ]]; then
    timeout 10s adb logcat -d -v raw -s 'ChunksTransmissionStages:I' '*:S' |
      sed -n -E 's/^(add-fault-(drop|timeout)-one-write-present-origin-unverified|add-delayed-valid-ack-then-exact-verified-readback|changed-default-refused-without-write)$/INSTRUMENTATION_STATUS: chunks_stage=\1/p' > "$stages" || stage_status=$?
    if [ "$stage_status" -ne 0 ]; then
      echo '::error::Could not read fixed Transmission fault witnesses'
      return 1
    fi
  else
    tr -d '\r' < "$raw" | grep -E '^INSTRUMENTATION_STATUS: chunks_stage=' > "$stages" || true
  fi
  if [ "$outcome" = failed ]; then
    PYTHONDONTWRITEBYTECODE=1 python3 - "$raw" "$lane" <<'PY' || true
from pathlib import Path
import sys
from tools.parse_instrumentation_stream import failure_locations, interrupted_stream_witness

receipt = Path(sys.argv[1]).read_text(encoding="utf-8", errors="replace")
if sys.argv[2] != "deluge-positive":
    print("::notice::CHUNKS_INSTALLED_PROTOCOL_FAILURE: " + interrupted_stream_witness(receipt))
for location in failure_locations(receipt)[:4]:
    print("::notice::CHUNKS_INSTALLED_PROTOCOL_FAILURE_LOCATION: " + location)
PY
    abort_on_instrument_timeout "$status" "$kind-$mode"
    if [ "$kind" = DELUGE ]; then
      # Do not reconnect the selected daemon or change the failed receipt.
      timeout 20s python3 -I tools/interop/deluge_installed_failure_probe.py "$mode" |
        tee "$out/deluge-$mode-state.txt" || true
    fi
    echo "::error::Installed protocol-client $mode journey failed for $kind"
    return 1
  fi
  if [ "$lifetime_status" -ne 0 ]; then
    echo '::error::Installed Deluge lifetime boundary failed; actual instrumentation receipt retained'
    return 1
  fi
  if [[ "$lane" == deluge-positive ]] &&
    { [[ "$stage_status" != 0 ]] ||
      ! grep -Fxq 'INSTRUMENTATION_STATUS: chunks_stage=add-dispatched-once' "$stages" ||
      ! grep -Fxq 'INSTRUMENTATION_STATUS: chunks_stage=add-receipt-kept-across-recreation' "$stages"; }; then
    echo '::error::Missing independent Deluge Add or recreation milestone'
    return 1
  fi
  if [ "$mode" = positive ]; then
    if ! grep -Fxq 'INSTRUMENTATION_STATUS: chunks_stage=smart-routing-exact-live-default-no-write' "$stages"; then
      echo "::error::Missing installed $kind exact-client Smart Routing and no-write witness"
      return 1
    fi
    if ! grep -Fxq "INSTRUMENTATION_STATUS: chunks_stage=native-bandwidth-confirmed-${kind,,}" "$stages"; then
      echo "::error::Missing installed $kind native bandwidth witness"
      return 1
    fi
    if ! grep -Fxq "INSTRUMENTATION_STATUS: chunks_stage=native-bandwidth-options-exact-${kind,,}" "$stages"; then
      echo "::error::Missing installed $kind exact-client Options settings and unchanged-state witness"
      return 1
    fi
    if ! grep -Fxq "INSTRUMENTATION_STATUS: chunks_stage=native-bandwidth-edit-verified-and-restored-${kind,,}" "$stages"; then
      echo "::error::Missing installed $kind screen-driven bandwidth edit and exact restore witness"
      return 1
    fi
    if [ "$kind" = QBITTORRENT ] && ! grep -Fxq 'INSTRUMENTATION_STATUS: chunks_stage=native-peer-connection-state-qbittorrent' "$stages"; then
      echo '::error::Missing installed qBittorrent peer connection state witness'
      return 1
    fi
  fi
  if [ "$mode" = fault ]; then
    for fault in drop timeout; do
      if ! grep -Fxq "INSTRUMENTATION_STATUS: chunks_stage=add-fault-$fault-one-write-present-origin-unverified" "$stages"; then
        echo "::error::Missing installed $kind $fault witness"
        return 1
      fi
    done
    if [ "$kind" = TRANSMISSION ]; then
      for witness in add-delayed-valid-ack-then-exact-verified-readback changed-default-refused-without-write; do
        if ! grep -Fxq "INSTRUMENTATION_STATUS: chunks_stage=$witness" "$stages"; then
          echo "::error::Missing installed Transmission witness: $witness"
          return 1
        fi
      done
    fi
  fi
  echo "CHUNKS_INSTALLED_PROTOCOL: $kind $mode passed" | tee -a "$GITHUB_STEP_SUMMARY"
}
run_pair() {
  local result=0
  run_one "$@" positive || result=1
  run_one "$@" fault || result=1
  return "$result"
}

# A separate test phase preserves all existing qBittorrent and Deluge receipts.
# The fixture can preload via the direct daemon, but the installed app uses
# only the independently counted, read-only relay for this profile.
run_qbittorrent_mapping() {
  local root phase raw stages status=0 relay_status=0
  root="$RUNNER_TEMP/interop/dl/chunks-qbit-mapping"
  phase=io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest#qbittorrentDetailsVerifiesReadOnlyFolderAndRefusesChangedBytesAndRevokedGrant
  raw="$out/instrumentation-QBITTORRENT-mapping.txt"
  stages="$out/stages-QBITTORRENT-mapping.txt"
  mkdir "$root" || return 1
  python3 - "$root" <<'PYFIXTURE' || return 1
import sys
from pathlib import Path

root = Path(sys.argv[1]) / "Chunks mapping payload"
for name, multiplier, increment in [("disc/first.bin", 17, 3), ("second.bin", 29, 7)]:
    file = root / name
    file.parent.mkdir(parents=True, exist_ok=True)
    file.write_bytes(bytes((index * multiplier + increment) & 255 for index in range(49_152)))
PYFIXTURE
  local before after
  before=$(cd "$root" && find . -type f -print0 | sort -z | xargs -0 sha256sum) || return 1
  start_proxy qbittorrent 18181 --read-only-mapping || return 1
  adb reverse tcp:18181 tcp:18181 >/dev/null || return 1
  adb shell pm clear --user 0 "$pkg" | tr -d '\r' | grep -qx Success || return 1
  adb logcat -c || return 1
  echo 'CHUNKS_INSTALLED_PROTOCOL: QBITTORRENT mapping started (6m instrumentation deadline)'
  timeout --signal=TERM --kill-after=15s 6m adb shell am instrument --user 0 -w -r \
    -e class "$phase" -e chunks_qbit_mapping authorized \
    -e chunks_protocol_custom_folder_b64 "$(b64 "$root")" \
    -e chunks_protocol_user_b64 "$(b64 chunks)" \
    -e chunks_protocol_pass_b64 "$(b64 chunkspass)" "$runner" >"$raw" 2>&1 || status=$?
  timeout 8s adb logcat -d -v raw -s 'ChunksMappingJourney:I' '*:S' 2>/dev/null |
    tr -d '\r' | grep -E '^(qbit-mapping-[a-z-]{4,50}|connect-dispatched-once)$' | tee "$stages" || true
  # Preserve the bounded case receipt even if adb or the instrumentation
  # summary is red. The old short-circuit hid the first failing boundary.
  local mapping_receipt_status=0
  python3 tools/parse_instrumentation_stream.py --raw "$raw" \
    --junit "$out/TEST-qbittorrent-mapping.xml" --require-case "$phase" ||
    mapping_receipt_status=$?
  echo "CHUNKS_MAPPING_RESULT: adb_exit=$status receipt_exit=$mapping_receipt_status"
  abort_on_instrument_timeout "$status" "QBITTORRENT-mapping"
  curl -fsS --max-time 5 'http://127.0.0.1:18181/__chunks_add_response_fault/counts' |
    python3 -c '
import json
import sys

counts = json.load(sys.stdin)
blocked, exports, logins, inventory = (counts["mapping_" + name] for name in
    ("blocked", "exports", "login_responses", "inventory_reads"))
print(f"CHUNKS_MAPPING_RELAY: blocked={blocked} successful_exports={exports} "
      f"login_responses={logins} successful_inventory_reads={inventory}")
if blocked != 0 or exports < 5 or logins < 1 or inventory < 1:
    raise SystemExit("The mapping relay did not observe the required read-only traffic")
' | tee "$out/qbittorrent-mapping-relay.txt" || relay_status=$?
  if [ "$status" -ne 0 ] || [ "$mapping_receipt_status" -ne 0 ] ||
    ! instrumentation_passed "$raw" 1; then
    echo '::error::The exact qBittorrent mapping case did not pass'
    return 1
  fi
  diff -u - "$stages" <<'WITNESSES' || return 1
qbit-mapping-real-complete-export
connect-dispatched-once
qbit-mapping-exact-details-open
qbit-mapping-tree-chosen-uncommitted
qbit-mapping-saved-after-pieces-read-only
qbit-mapping-reopened-exact-results
qbit-mapping-same-name-decoy-refused
qbit-mapping-revoked-grant-refused
qbit-mapping-daemon-and-device-bytes-unchanged
WITNESSES
  after=$(cd "$root" && find . -type f -print0 | sort -z | xargs -0 sha256sum) || return 1
  test "$before" = "$after" || { echo '::error::Disposable daemon backing bytes changed'; return 1; }
  test "$relay_status" = 0 || return 1
  echo 'CHUNKS_INSTALLED_PROTOCOL: QBITTORRENT mapping passed' | tee -a "$GITHUB_STEP_SUMMARY"
}
failed=0
rtorrent_test=io.github.gamesbyian.chunks.RTorrentInstalledAddResponseFaultTest
run_rtorrent_faults() {
  local phase_started=$SECONDS
  echo "CHUNKS_INSTALLED_PROTOCOL: RTORRENT response faults started (12m instrumentation deadline)"
  adb shell pm clear --user 0 "$pkg" >/dev/null || return 1
  local raw="$out/instrumentation-RTORRENT.txt" stages="$out/stages-RTORRENT.txt"
  local status=0
  timeout --signal=TERM --kill-after=15s 12m adb shell am instrument --user 0 -w -r \
    -e class "$rtorrent_test#stoppedDocumentAddRemainsUnattributedAfterTheRealServerReplyIsLost" \
    -e chunks_rtorrent_add_fault authorized \
    "$runner" > "$raw" 2>&1 || status=$?
  abort_on_instrument_timeout "$status" "RTORRENT-response-faults"
  if [ "$status" -ne 0 ] || ! instrumentation_passed "$raw" 1; then
    tail -80 "$raw"
    echo "::error::Installed rTorrent Add response fault journey failed"
    return 1
  fi
  tr -d '\r' < "$raw" | grep -E '^INSTRUMENTATION_STATUS: chunks_stage=' | tee "$stages"
  for fault in drop timeout; do
    grep -Fxq "INSTRUMENTATION_STATUS: chunks_stage=add-fault-$fault-one-write-present-origin-unverified" "$stages" || return 1
  done
  grep -Fxq 'INSTRUMENTATION_STATUS: chunks_stage=add-fault-hidden-main-session-found-with-origin-unverified' "$stages" ||
    return 1
  echo "CHUNKS_INSTALLED_PROTOCOL: RTORRENT response faults finished after $((SECONDS - phase_started))s"
  echo "CHUNKS_INSTALLED_PROTOCOL: RTORRENT installed document Add and post-write response loss/timeout passed" |
    tee -a "$GITHUB_STEP_SUMMARY"
}

run_rtorrent_death() {
  local phase_started=$SECONDS
  echo "CHUNKS_INSTALLED_PROTOCOL: RTORRENT process-death journey started"
  [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]] || return 1
  adb shell pm clear --user 0 "$pkg" >/dev/null || return 1
  adb logcat -c || return 1
  local phase1_status=0
  timeout --signal=TERM --kill-after=15s 7m adb shell am instrument --user 0 -w -r -e class "$rtorrent_test#submitThenKillTheAppProcess" \
    -e chunks_rtorrent_add_fault authorized "$runner" > "$out/process-death-phase1.txt" 2>&1 || phase1_status=$?
  abort_on_instrument_timeout "$phase1_status" "RTORRENT-death-phase1"
  adb logcat -d -s ChunksAddFault:I > "$out/process-death-boundary.txt" || return 1
  if ! grep -Fq 'process-death-real-write-awaits-ack' "$out/process-death-boundary.txt" ||
    grep -q '^OK (' "$out/process-death-phase1.txt" ||
    adb shell pidof "$pkg" >/dev/null 2>&1; then
    tail -80 "$out/process-death-phase1.txt"
    echo "::error::The installed app did not die at the held Add write boundary"
    return 1
  fi
  local phase2_status=0
  timeout --signal=TERM --kill-after=15s 7m adb shell am instrument --user 0 -w -r -e class "$rtorrent_test#freshProcessDoesNotReplayTheHeldAdd" \
    -e chunks_rtorrent_add_fault authorized "$runner" > "$out/process-death-phase2.txt" 2>&1 || phase2_status=$?
  abort_on_instrument_timeout "$phase2_status" "RTORRENT-death-phase2"
  if [ "$phase2_status" -ne 0 ] ||
    ! instrumentation_passed "$out/process-death-phase2.txt" 1 ||
    ! grep -q '^INSTRUMENTATION_STATUS: chunks_stage=process-death-no-replay-no-start-original-unchanged' "$out/process-death-phase2.txt"; then
    tail -80 "$out/process-death-phase2.txt"
    echo "::error::Fresh-process rTorrent Add safety verification failed"
    return 1
  fi
  echo "CHUNKS_INSTALLED_PROTOCOL: RTORRENT process-death journey finished after $((SECONDS - phase_started))s"
  echo "CHUNKS_INSTALLED_PROTOCOL: RTORRENT survived installed process-death proof with one stopped job and original intact" |
    tee -a "$GITHUB_STEP_SUMMARY"
}
# #2026: a real typed Transmission Stop whose daemon-accepted reply is withheld
# by the relay; the app dies before any reply, and the fresh process must keep
# the exact receipt UNKNOWN with writes blocked until an explicit read-only Check.
run_transmission_admission() {
  local case_name="$pkg.ProtocolClientInstalledJourneyTest#transmissionDetailsReviewsMixedDownloadAdmission"
  local raw="$out/transmission-admission.txt" status=0
  [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]] || return 1
  adb shell pm clear --user 0 "$pkg" >/dev/null || return 1
  # Only capture action observations from this admission attempt, before
  # subsequent protocol cases clear logcat. No raw window or transfer text.
  local marked=0
  timeout 10s adb logcat -c && marked=1
  timeout --signal=TERM --kill-after=15s 5m adb shell am instrument --user 0 -w -r \
    -e class "$case_name" -e chunks_transmission_admission authorized \
    -e chunks_protocol_url_b64 "$(b64 http://127.0.0.1:19091/transmission/rpc)" \
    -e chunks_protocol_user_b64 "$(b64 chunks)" -e chunks_protocol_pass_b64 "$(b64 chunkspass)" \
    "$runner" > "$raw" 2>&1 || status=$?
  abort_on_instrument_timeout "$status" "TRANSMISSION-admission"
  python3 tools/parse_instrumentation_stream.py --raw "$raw" \
    --junit "$out/TEST-transmission-admission.xml" --require-case "$case_name" || {
      if (( marked )); then
        timeout 10s adb logcat -d -v raw -s 'ChunksFocusWitness:I' '*:S' 2>/dev/null |
          python3 tools/parse_instrumentation_stream.py --safe-compose-action-log |
          tee "$out/transmission-admission-action.txt" || true
      fi
      return 1
    }
  [[ "$status" == 0 ]] && instrumentation_passed "$raw" 1
}
run_transmission_stop_death() {
  local phase_started=$SECONDS
  echo "CHUNKS_INSTALLED_PROTOCOL: TRANSMISSION typed-Stop process-death journey started"
  [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]] || return 1
  adb shell pm clear --user 0 "$pkg" >/dev/null || return 1
  adb logcat -c || return 1
  local class=io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest
  local before="$out/stop-death-phase1.txt" after="$out/stop-death-phase2.txt"
  local stop_args=(-e chunks_protocol_stop_death authorized
    -e chunks_protocol_kind_b64 "$(b64 TRANSMISSION)"
    -e chunks_protocol_url_b64 "$(b64 http://127.0.0.1:19091/transmission/rpc)"
    -e chunks_protocol_app_url_b64 "$(b64 http://127.0.0.1:19191/transmission/rpc)"
    -e chunks_protocol_user_b64 "$(b64 chunks)"
    -e chunks_protocol_pass_b64 "$(b64 chunkspass)")
  local phase1_status=0
  timeout --signal=TERM --kill-after=15s 7m adb shell am instrument --user 0 -w -r \
    -e class "$class#typedStopAckHeldThenKillTheAppProcess" "${stop_args[@]}" "$runner" > "$before" 2>&1 || phase1_status=$?
  abort_on_instrument_timeout "$phase1_status" "TRANSMISSION-stop-death-phase1"
  adb logcat -d -s ChunksStopDeath:I > "$out/stop-death-boundary.txt" || return 1
  if ! grep -Fq 'process-death-stop-awaits-ack' "$out/stop-death-boundary.txt" ||
    ! grep -q '^INSTRUMENTATION_STATUS: chunks_stage=stop-durable-possible-write-before-kill' "$before" ||
    grep -q '^OK (' "$before" || adb shell pidof "$pkg" >/dev/null 2>&1; then
    tail -80 "$before"
    echo "::error::The installed app did not die with a durable possible Stop write"
    return 1
  fi
  local phase2_status=0
  timeout --signal=TERM --kill-after=15s 7m adb shell am instrument --user 0 -w -r \
    -e class "$class#freshProcessKeepsStopUnknownUntilReadOnlyCheck" "${stop_args[@]}" "$runner" > "$after" 2>&1 || phase2_status=$?
  abort_on_instrument_timeout "$phase2_status" "TRANSMISSION-stop-death-phase2"
  if [ "$phase2_status" -ne 0 ] || ! instrumentation_passed "$after" 1 ||
    ! grep -q '^INSTRUMENTATION_STATUS: chunks_stage=stop-unknown-retained-writes-blocked-no-replay' "$after" ||
    ! grep -q '^INSTRUMENTATION_STATUS: chunks_stage=stop-read-only-check-released-exact-receipt' "$after"; then
    tail -80 "$after"
    echo "::error::Fresh-process typed Stop receipt verification failed"
    return 1
  fi
  echo "CHUNKS_INSTALLED_PROTOCOL: TRANSMISSION typed-Stop process-death journey finished after $((SECONDS - phase_started))s"
  echo "CHUNKS_INSTALLED_PROTOCOL: TRANSMISSION typed Stop stayed UNKNOWN across process death, writes blocked, no replay, released only by read-only Check" |
    tee -a "$GITHUB_STEP_SUMMARY"
}
# #2026: the same, for a typed Remove whose job is then absent from every list.
run_transmission_remove_death() {
  local phase_started=$SECONDS
  echo "CHUNKS_INSTALLED_PROTOCOL: TRANSMISSION typed-Remove process-death journey started"
  [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]] || return 1
  adb shell pm clear --user 0 "$pkg" >/dev/null || return 1
  adb logcat -c || return 1
  local class=io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest
  local before="$out/remove-death-phase1.txt" after="$out/remove-death-phase2.txt"
  local remove_args=(-e chunks_protocol_remove_death authorized
    -e chunks_protocol_kind_b64 "$(b64 TRANSMISSION)"
    -e chunks_protocol_url_b64 "$(b64 http://127.0.0.1:19091/transmission/rpc)"
    -e chunks_protocol_app_url_b64 "$(b64 http://127.0.0.1:19191/transmission/rpc)"
    -e chunks_protocol_user_b64 "$(b64 chunks)"
    -e chunks_protocol_pass_b64 "$(b64 chunkspass)")
  local phase1_status=0
  timeout --signal=TERM --kill-after=15s 7m adb shell am instrument --user 0 -w -r \
    -e class "$class#typedRemoveAckHeldThenKillTheAppProcess" "${remove_args[@]}" "$runner" > "$before" 2>&1 || phase1_status=$?
  abort_on_instrument_timeout "$phase1_status" "TRANSMISSION-remove-death-phase1"
  adb logcat -d -s ChunksRemoveDeath:I > "$out/remove-death-boundary.txt" || return 1
  if ! grep -Fq 'process-death-remove-awaits-ack' "$out/remove-death-boundary.txt" ||
    ! grep -q '^INSTRUMENTATION_STATUS: chunks_stage=remove-durable-possible-write-before-kill' "$before" ||
    grep -q '^OK (' "$before" || adb shell pidof "$pkg" >/dev/null 2>&1; then
    tail -80 "$before"
    echo "::error::The installed app did not die with a durable possible Remove write"
    return 1
  fi
  local phase2_status=0
  timeout --signal=TERM --kill-after=15s 7m adb shell am instrument --user 0 -w -r \
    -e class "$class#freshProcessReachesTheRemovedJobsReceiptFromTransfers" "${remove_args[@]}" "$runner" > "$after" 2>&1 || phase2_status=$?
  abort_on_instrument_timeout "$phase2_status" "TRANSMISSION-remove-death-phase2"
  if [ "$phase2_status" -ne 0 ] || ! instrumentation_passed "$after" 1 ||
    ! grep -q '^INSTRUMENTATION_STATUS: chunks_stage=remove-unknown-reachable-without-a-row-no-replay' "$after" ||
    ! grep -q '^INSTRUMENTATION_STATUS: chunks_stage=remove-read-only-check-released-exact-receipt' "$after"; then
    tail -80 "$after"
    echo "::error::Fresh-process typed Remove receipt verification failed"
    return 1
  fi
  echo "CHUNKS_INSTALLED_PROTOCOL: TRANSMISSION typed-Remove process-death journey finished after $((SECONDS - phase_started))s"
  echo "CHUNKS_INSTALLED_PROTOCOL: TRANSMISSION removed job's UNKNOWN receipt stayed reachable without a row after process death, no replay, released only by read-only Check" |
    tee -a "$GITHUB_STEP_SUMMARY"
}
run_local_add_death() {
  local phase_started=$SECONDS
  echo "CHUNKS_INSTALLED_PROTOCOL: LOCAL process-death journey started"
  [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]] || return 1
  adb shell pm clear --user 0 "$pkg" >/dev/null || return 1
  adb logcat -c || return 1
  local class=io.github.gamesbyian.chunks.LocalInstalledAddProcessDeathTest
  local before="$out/local-add-death-phase1.txt" after="$out/local-add-death-phase2.txt"
  local phase1_status=0
  timeout --signal=TERM --kill-after=15s 7m adb shell am instrument --user 0 -w -r -e class "$class#killAfterRealLocalRegistrationWhileStartIsUnverified" \
    -e chunks_local_add_death authorized "$runner" > "$before" 2>&1 || phase1_status=$?
  abort_on_instrument_timeout "$phase1_status" "LOCAL-death-phase1"
  adb logcat -d -s ChunksLocalAddDeath:I > "$out/local-add-death-boundary.txt" || return 1
  if ! grep -Fq 'exact-job-registered-start-unverified' "$out/local-add-death-boundary.txt" ||
    grep -q '^OK (' "$before" || adb shell pidof "$pkg" >/dev/null 2>&1; then
    tail -80 "$before"
    echo "::error::The installed app did not die during the Local Add observation"
    return 1
  fi
  local phase2_status=0
  timeout --signal=TERM --kill-after=15s 7m adb shell am instrument --user 0 -w -r -e class "$class#freshProcessCanReviewOriginalMagnetWithoutReplayingIt" \
    -e chunks_local_add_death authorized "$runner" > "$after" 2>&1 || phase2_status=$?
  local phase2_receipt_status=0
  python3 tools/parse_instrumentation_stream.py --raw "$after" \
    --junit "$out/TEST-local-add-death-phase2.xml" \
    --require-case "$class#freshProcessCanReviewOriginalMagnetWithoutReplayingIt" ||
    phase2_receipt_status=$?
  echo "CHUNKS_LOCAL_ADD_DEATH_RESULT: adb_exit=$phase2_status receipt_exit=$phase2_receipt_status"
  abort_on_instrument_timeout "$phase2_status" "LOCAL-death-phase2"
  if [ "$phase2_status" -ne 0 ] || [ "$phase2_receipt_status" -ne 0 ] ||
      ! instrumentation_passed "$after" 1; then
    echo "::error::Fresh-process Local Add safety verification failed"
    return 1
  fi
  # grep -q exits at the first match and could SIGPIPE logcat: read it whole.
  local death_log
  death_log="$(adb logcat -d -s ChunksLocalAddDeath:I)" || return 1
  [[ "$(grep -Fc 'exact-pending-job-restored-stopped-before-review' <<<"$death_log" || true)" == 1 ]] || return 1
  [[ "$(grep -Fc 'fresh-review-without-replayed-add' <<<"$death_log" || true)" == 1 ]] || return 1
  echo "CHUNKS_INSTALLED_PROTOCOL: LOCAL process-death journey finished after $((SECONDS - phase_started))s"
  echo "CHUNKS_INSTALLED_PROTOCOL: LOCAL restored exact pending registration stopped; fresh review did not replay Add" |
    tee -a "$GITHUB_STEP_SUMMARY"
}
# Independent runners own their own emulator and daemon state. The foreign
# document is deliberately first on a fresh AVD, without earlier instrumentation.
case "$lane" in
  transmission-rtorrent)
    run_transmission_admission || failed=1
    run_pair TRANSMISSION http://127.0.0.1:19091/transmission/rpc http://127.0.0.1:19191/transmission/rpc chunks chunkspass || failed=1
    run_rtorrent_faults || failed=1
    run_rtorrent_death || failed=1
    run_transmission_stop_death || failed=1
    run_transmission_remove_death || failed=1 ;;
  transmission-fault)
    run_one TRANSMISSION http://127.0.0.1:19091/transmission/rpc http://127.0.0.1:19191/transmission/rpc chunks chunkspass fault || failed=1 ;;
  qbittorrent-deluge)
    run_pair QBITTORRENT http://127.0.0.1:18080/ http://127.0.0.1:18180/ chunks chunkspass || failed=1
    # Deluge ignores username; nonempty placeholder preserves adb argument positions.
    run_pair DELUGE http://127.0.0.1:18112/json http://127.0.0.1:18212/json unused deluge || failed=1
    run_qbittorrent_mapping || failed=1 ;;
  deluge-positive)
    echo 'CHUNKS_INSTALLED_PROTOCOL: Deluge positive diagnostic only, no other installed client cases'
    run_one DELUGE http://127.0.0.1:18112/json http://127.0.0.1:18212/json unused deluge positive || failed=1 ;;
  local-document)
    bash tools/installed_external_document_process_loss.sh || failed=1
    run_local_add_death || failed=1 ;;
esac
if [[ "$failed" == 0 ]]; then
  if [[ "$lane" == deluge-positive || "$lane" == transmission-fault ]]; then
    printf '%s\n' "$lane" > "$out/passed-diagnostic"
  else
    printf '%s\n' "$lane" > "$out/passed-lane"
  fi
  printf '%s\n' "$source_sha" > "$out/source-sha"
  printf '%s\n' "$source_tree" > "$out/source-tree"
fi

if [[ "$lane" != deluge-positive ]]; then
  adb logcat -d -t 3000 > "$out/logcat.txt" 2>&1 || true
fi
exit $failed

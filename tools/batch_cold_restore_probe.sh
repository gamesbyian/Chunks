#!/usr/bin/env bash
# Two separate instrumented Android app processes. No real locals, no app data
# clear and no permission mutations. Fixed nonsecret receipts only.
set -euo pipefail
tool_dir="$(cd "$(dirname "$0")" && pwd -P)"
# Bound every Android instrumentation phase independently; timeouts are failures.
api="$1"
layout="${2:-flat}"
[[ "$layout" == flat || "$layout" == nested ]] || {
  echo 'CHUNKS_BATCH_COLD: unsupported ZIP fixture layout' >&2; exit 1;
}
[[ "$api" == 29 || "$api" == 35 || ( "$api" == 37 && "$layout" == nested ) ]] || {
  echo 'CHUNKS_BATCH_COLD: unsupported SDK request' >&2; exit 1;
}
# Refuse contradictory device selectors before any app/process/logcat mutation.
[[ -z "${ADB_SERIAL:-}" || -z "${ANDROID_SERIAL:-}" ||
   "$ADB_SERIAL" == "$ANDROID_SERIAL" ]] || {
  echo 'CHUNKS_BATCH_COLD: conflicting ADB serial selectors' >&2; exit 1;
}
# Resolve the exact, authorized emulator once, before any force-stop/logcat
# mutation. A failed enumeration may print a plausible target: refuse it.
devices="$(adb devices)" || {
  echo 'CHUNKS_BATCH_COLD: ADB enumeration failed' >&2; exit 1;
}
if [[ -n "${ANDROID_SERIAL:-}" ]]; then
  awk -v serial="$ANDROID_SERIAL" 'NR > 1 && $1 == serial && $2 == "device" { n++ } END { exit(n == 1 ? 0 : 1) }' <<<"$devices" || {
    echo 'CHUNKS_BATCH_COLD: selected ADB device is unavailable' >&2; exit 1;
  }
else
  serial="$(awk 'NR > 1 && NF > 0 && $1 != "*" { n++; if ($2 != "device") bad=1; serial=$1 } END { if(n == 1 && !bad) print serial }' <<<"$devices")"
  [[ -n "$serial" ]] || {
    echo 'CHUNKS_BATCH_COLD: exactly one authorized ADB device is required' >&2; exit 1;
  }
  export ANDROID_SERIAL="$serial"
fi
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]] || {
  echo 'CHUNKS_BATCH_COLD: physical device refused' >&2; exit 1;
}
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r\n')" == "$api" ]] || {
  echo 'CHUNKS_BATCH_COLD: Android SDK identity mismatch' >&2; exit 1;
}
run_id="$(od -An -N8 -tx1 /dev/urandom | tr -d '[:space:]')"
[[ "$run_id" =~ ^[0-9a-f]{16}$ ]] || {
  echo 'CHUNKS_BATCH_COLD: no safe unique fixture identity' >&2; exit 1;
}
pkg=io.github.gamesbyian.chunks
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
class=io.github.gamesbyian.chunks.LocalZipBatchColdRestoreInstrumentedTest

report_phase_failure() {
  # Preserve only the last fixed phase-B checkpoint. Never print app logs or accept it as a receipt.
  if [[ "$1" == b ]]; then
    timeout 10s adb logcat -d -v raw -s ChunksBatchStage:I 2>/dev/null |
      LC_ALL=C grep -xE "(receipt|warning|exact|growth|replacement|launch|settings|history|check-source|check-replacement|replay|cleanup)" |
      tail -n 1 | sed 's/^/CHUNKS_BATCH_COLD_CHECKPOINT: phase=b stage=/' || true
  fi
  PYTHONPATH="$tool_dir/.." python3 - "$1" "$2" <<'PY'
from pathlib import Path
import sys
from tools.parse_instrumentation_stream import failure_locations, interrupted_stream_witness

phase, path = sys.argv[1:]
text = Path(path).read_text(encoding="utf-8", errors="replace")
print(f"CHUNKS_BATCH_COLD_STATUS: phase={phase} {interrupted_stream_witness(text)}")
for frame in failure_locations(text):
    print(f"CHUNKS_BATCH_COLD_FAILURE_LOCATION: phase={phase} {frame}")
PY
}

run_phase() {
  local phase="$1" test="$2" marker="$3" result output log
  adb shell am force-stop "$pkg"
  adb logcat -c
  output="$(mktemp)"
  if ! timeout --signal=TERM --kill-after=15s 10m adb shell am instrument -w -r \
      -e class "$class#$test" \
      -e chunksBatchPhase "$phase" \
      -e chunksBatchLayout "$layout" \
      -e chunksBatchRunId "$run_id" "$runner" >"$output" 2>&1; then
    report_phase_failure "$phase" "$output" || true
    rm -f "$output"
    echo "CHUNKS_BATCH_COLD: instrumentation command failed phase=$phase" >&2
    return 1
  fi
  result="$(cat "$output")"
  if [[ "$(grep -Fxc 'OK (1 test)' <<<"$result" || true)" != 1 ]] ||
     ! grep -Fqx 'INSTRUMENTATION_CODE: -1' <<<"$result" ||
     grep -Eq 'AssumptionViolatedException|^FAILURES|^INSTRUMENTATION_STATUS_CODE: -[1-9]' <<<"$result"; then
    report_phase_failure "$phase" "$output" || true
    rm -f "$output"
    echo "CHUNKS_BATCH_COLD: phase=$phase missing one executed passing test" >&2
    return 1
  fi
  rm -f "$output"
  log="$(adb logcat -d -v raw -s ChunksBatchCold:I)"
  if [[ "$(grep -Fxc "$marker" <<<"$log" || true)" != 1 ]]; then
    echo "CHUNKS_BATCH_COLD: phase=$phase missing exact unique positive receipt" >&2
    return 1
  fi
  echo "$marker"
}
run_phase a phaseA_publishOneThenPersistStoppedBatchBeforeForceStop \
  'CHUNKS_BATCH_COLD phase=a partial=true verified=1 original=true exact_intent=true replacement=true growth=true'
# run_phase begins with a real am force-stop, without pm clear.
run_phase b phaseB_coldProcessRecoveryShowsWarningWithoutCreatingAnotherRow \
  'CHUNKS_BATCH_COLD phase=b cold=true warning=true original=true no_duplicate=true exact_intent_refused=true receipt_review=true replacement_checked=true growth_checked=true'
adb shell am force-stop "$pkg"
echo "CHUNKS_BATCH_COLD=PASS api=$api real_two_process_partial_and_readonly_recovery"
if [[ "$layout" == nested ]]; then
  echo "CHUNKS_NESTED_BATCH_COLD=PASS api=$api"
fi

#!/usr/bin/env bash
# Opt-in two-process sudden-death repro (#569) on a DISPOSABLE emulator.
# Phase A arms a seeding transfer under the service and SIGKILLs itself;
# phase B (fresh process) checks honest restore. APKs must be installed.
set -euo pipefail
# Bound every Android instrumentation phase independently; timeouts are failures.
pkg=io.github.gamesbyian.chunks
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
cls=io.github.gamesbyian.chunks.LocalEngineProcessDeathInstrumentedTest

# This script deliberately kills a Chunks test process. Before touching logcat
# or package state, select and PIN a disposable emulator, not a first arbitrary
# attached device. ADB may print plausible devices and still exit nonzero.
[[ -z "${ADB_SERIAL:-}" || -z "${ANDROID_SERIAL:-}" ||
   "$ADB_SERIAL" == "$ANDROID_SERIAL" ]] || {
  echo 'CHUNKS_DEATH: conflicting ADB target selectors' >&2; exit 2;
}
devices="$(adb devices)" || {
  echo 'CHUNKS_DEATH: ADB enumeration failed' >&2; exit 2;
}
serial="${ADB_SERIAL:-${ANDROID_SERIAL:-}}"
if [[ -z "$serial" ]]; then
  mapfile -t connected < <(awk 'NR > 1 && $2 == "device" {print $1}' <<< "$devices")
  [[ "${#connected[@]}" == 1 ]] || {
    echo 'CHUNKS_DEATH: require one connected disposable emulator' >&2; exit 2;
  }
  serial="${connected[0]}"
fi
[[ "$(awk -v wanted="$serial" '$1 == wanted && $2 == "device" {n++} END {print n+0}' <<< "$devices")" == 1 ]] || {
  echo 'CHUNKS_DEATH: selected ADB target is missing or unavailable' >&2; exit 2;
}
export ANDROID_SERIAL="$serial"
state="$(adb get-state)" || { echo 'CHUNKS_DEATH: ADB state probe failed' >&2; exit 2; }
[[ "$(printf '%s' "$state" | tr -d '\r\n')" == device ]] || {
  echo 'CHUNKS_DEATH: selected emulator is not ready' >&2; exit 2;
}
qemu="$(adb shell getprop ro.kernel.qemu)" || {
  echo 'CHUNKS_DEATH: emulator identity probe failed' >&2; exit 2;
}
sdk="$(adb shell getprop ro.build.version.sdk)" || {
  echo 'CHUNKS_DEATH: SDK identity probe failed' >&2; exit 2;
}
[[ "$(printf '%s' "$qemu" | tr -d '\r\n')" == 1 ]] || {
  echo 'CHUNKS_DEATH: refusing physical or unknown device identity' >&2; exit 2;
}
sdk="$(printf '%s' "$sdk" | tr -d '\r\n')"
[[ "$sdk" =~ ^[0-9]+$ && "$sdk" -ge 29 ]] || {
  echo 'CHUNKS_DEATH: Android API29+ required' >&2; exit 2;
}
timeout 8s adb logcat -c || {
  echo 'CHUNKS_DEATH: could not isolate current arming log'; exit 1;
}
set +e
outA=$(timeout --signal=TERM --kill-after=15s 8m adb shell am instrument -w -r -e class "$cls#phaseA_seedUnderServiceThenDieWithoutWarning" -e chunksDeathPhase a "$runner")
phase_a_status=$?
set -e
if [[ "$phase_a_status" -eq 124 || "$phase_a_status" -eq 137 ]]; then
  echo 'CHUNKS_DEATH: instrumentation timed out instead of completing the expected death'
  exit 1
fi
echo "$outA" | tail -20
# A healthy adb logcat producer can receive SIGPIPE from a `grep -q` pipeline.
# Capture the complete successful command before looking for the arming witness.
logA="$(timeout 8s adb logcat -d -s ChunksDeath:I)"
mapfile -t arming < <(grep -Eo 'CHUNKS_DEATH armed pid=[1-9][0-9]{0,6} hash=[0-9a-f]{40}$' <<< "$logA")
[[ "${#arming[@]}" == 1 ]] || {
  echo "CHUNKS_DEATH: phase A arming identity missing or ambiguous"; exit 1;
}
armed_pid="${arming[0]#* pid=}"
armed_pid="${armed_pid%% *}"
# Phase A must have died by its own SIGKILL, not passed or been skipped.
grep -Fq "Process crashed" <<< "$outA" || { echo "CHUNKS_DEATH: phase A did not die as intended"; exit 1; }
sleep 3
# A transport or pidof error is not proof of absence. Preserve the distinction
# between the armed process still running and an early system replacement.
probe="$(timeout 8s adb shell "if pid=\$(pidof -s $pkg 2>&1); then
    printf 'present %s\\n' \"\$pid\"
  else
    rc=\$?
    if [ \"\$rc\" = 1 ] && [ -z \"\$pid\" ]; then echo absent; else exit 2; fi
  fi")" || {
  echo "CHUNKS_DEATH: could not verify process absence"; exit 1;
}
probe="${probe%$'\r'}"
if [[ "$probe" != absent ]]; then
  if [[ "$probe" == "present $armed_pid" ]]; then
    echo "CHUNKS_DEATH: armed process still alive"
  elif [[ "$probe" =~ ^present[[:blank:]][1-9][0-9]{0,6}$ ]]; then
    echo "CHUNKS_DEATH: replacement process started before phase B"
    replacement_pid="${probe##* }"
    if events="$(timeout 8s adb logcat -b events -d -v brief -s am_proc_start 2>/dev/null)"; then
      # am_proc_start lists user, PID, UID, process, hosting type and component.
      # Keep only fixed labels for the hosting type and any known app provider.
      start_witness="$(awk -F '[][]' -v pid="$replacement_pid" -v pkg="$pkg" '
        /am_proc_start/ {
          split($2, fields, ",")
          if (fields[2] == pid && fields[4] == pkg) {
            type = fields[5]
            if (type !~ /^(service|activity|content provider|broadcast|added application|restart)$/) type = "other"
            provider = ""
            if (type == "content provider") {
              component = fields[6]
              provider = "other"
              if (component ~ /(^|[.\/])(FixtureDocumentsProvider|fixturedocs)([}[:space:]]|$)/) provider = "debug-fixture-documents"
              else if (component ~ /(^|[.\/])(ReusedUriDocumentsProvider|reuseduri)([}[:space:]]|$)/) provider = "debug-reused-uri-documents"
              else if (component ~ /(^|[.\/])(HeldChecksumDocumentsProvider|checksumdocs)([}[:space:]]|$)/) provider = "debug-held-checksum-documents"
            }
          }
        }
        END {
          print "CHUNKS_DEATH: replacement_hosting=" (type == "" ? "unobserved" : type)
          if (provider != "") print "CHUNKS_DEATH: replacement_provider=" provider
        }
      ' <<< "$events")"
      printf '%s\n' "$start_witness"
    else
      echo 'CHUNKS_DEATH: replacement_hosting=unavailable'
    fi
  else
    echo "CHUNKS_DEATH: malformed process observation"
  fi
  exit 1
fi
echo "CHUNKS_DEATH: no process present before phase B"
phase_b_case="$cls#phaseB_restoredStoppedWithBytesIntactAndRechecks"
phase_b_status=0
outB=$(timeout --signal=TERM --kill-after=15s 8m adb shell am instrument -w -r -e class "$phase_b_case" -e chunksDeathPhase b "$runner") ||
  phase_b_status=$?
printf '%s\n' "$outB" | tail -20
receipt_dir="$(mktemp -d)"
trap 'rm -rf -- "$receipt_dir"' EXIT
printf '%s\n' "$outB" > "$receipt_dir/phase-b.raw"
tool_dir="$(cd "$(dirname "$0")" && pwd -P)"
if (( phase_b_status != 0 )) || ! python3 "$tool_dir/parse_instrumentation_stream.py" \
    --raw "$receipt_dir/phase-b.raw" --junit "$receipt_dir/phase-b.xml" --require-case "$phase_b_case"; then
  echo "CHUNKS_DEATH: phase B did not verify its exact passing recovery case"
  exit 1
fi
# Require the matching postcondition from this arming window, with no paths or IDs.
logB="$(timeout 8s adb logcat -d -v raw -s ChunksDeath:I '*:S')"
cleanup='CHUNKS_DEATH restored_stopped=true recheck_ppm=1000000 sha_unchanged=true native_retired=true service_retired=true backing_retired=true'
[[ "$(grep -Fxc "$cleanup" <<< "$logB" || true)" == 1 ]] || {
  echo "CHUNKS_DEATH: phase B retirement evidence missing or ambiguous"; exit 1;
}
printf '%s\n' "$cleanup"

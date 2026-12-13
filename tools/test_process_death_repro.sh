#!/usr/bin/env bash
# Offline fake-ADB adversarial controls for API35 process-death acceptance.
# No emulator, live peer or APK required.
set -euo pipefail
root="$(cd "$(dirname "$0")" && pwd -P)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin"
cat > "$tmp/bin/adb" <<'ADB_MOCK'
#!/usr/bin/env bash
set -euo pipefail
case "${1:-}" in
  devices)
    printf 'List of devices attached\nMOCK_USB\tdevice\n'
    [[ "${MOCK_SECOND_DEVICE:-0}" != 1 ]] || printf 'SECOND\tdevice\n'
    [[ "${MOCK_DEVICES_FAILED:-0}" != 1 ]] || exit 31
    ;;
  get-state)
    printf 'device\n'
    [[ "${MOCK_STATE_FAILED:-0}" != 1 ]] || exit 32
    ;;
  logcat)
    if [[ "${2:-}" == -b ]]; then
      case "${MOCK_PROVIDER_RESTART:-0}" in
        1) printf 'I/am_proc_start( 700): [0,4321,10000,io.github.gamesbyian.chunks,content provider,{io.github.gamesbyian.chunks/.debug.FixtureDocumentsProvider}]\n' ;;
        2) printf 'I/am_proc_start( 700): [0,4321,10000,io.github.gamesbyian.chunks,content provider,private-component]\n' ;;
        *) printf 'I/am_proc_start( 700): [0,4321,10000,io.github.gamesbyian.chunks,service,private-component]\n' ;;
      esac
    fi
    if [[ "${2:-}" == -c && "${MOCK_LOG_CLEAR_FAILURE:-0}" == 1 ]]; then exit 22; fi
    if [[ "${2:-}" == -d ]]; then
      if [[ -e "$MOCK_PHASE_B" ]]; then
        cleanup='CHUNKS_DEATH restored_stopped=true recheck_ppm=1000000 sha_unchanged=true native_retired=true service_retired=true backing_retired=true'
        case "${MOCK_CLEANUP:-exact}" in
          exact) printf '%s\n' "$cleanup" ;;
          duplicate) printf '%s\n%s\n' "$cleanup" "$cleanup" ;;
          missing) ;;
          unresolved) printf '%s\n' "${cleanup/native_retired=true/native_retired=false}" ;;
        esac
        exit 0
      fi
      if [[ "${MOCK_ARM_MISSING:-0}" != 1 ]]; then
        printf 'CHUNKS_DEATH armed pid=1234 hash=0123456789012345678901234567890123456789\n'
      fi
      if [[ "${MOCK_LOG_FAILURE:-0}" == 1 ]]; then exit 23; fi
    fi
    ;;
  shell)
    shift
    if [[ "${1:-}" == getprop ]]; then
      case "${2:-}" in
        ro.kernel.qemu)
          if [[ "${MOCK_QEMU_UNKNOWN:-0}" == 1 ]]; then echo unknown
          elif [[ "${MOCK_PHYSICAL:-0}" == 1 ]]; then echo 0
          else echo 1; fi
          [[ "${MOCK_QEMU_FAILED:-0}" != 1 ]] || exit 33
          ;;
        ro.build.version.sdk)
          echo "${MOCK_SDK:-35}"
          [[ "${MOCK_SDK_FAILED:-0}" != 1 ]] || exit 34
          ;;
        *) exit 35 ;;
      esac
      exit 0
    fi
    if [[ "${1:-}" == *'pidof -s io.github.gamesbyian.chunks'* ]]; then
      case "${MOCK_PROCESS_PROBE:-absent}" in
        absent) echo absent ;;
        original) echo 'present 1234' ;;
        replacement) echo 'present 4321' ;;
        malformed) echo 'present possibly' ;;
        split_absence) printf 'ab\nsent\n' ;;
        transport_error) exit 18 ;;
        *) exit 19 ;;
      esac
      exit 0
    fi
    if [[ "${1:-} ${2:-}" == 'am instrument' ]]; then
      if [[ " $* " == *phaseA_seedUnderServiceThenDieWithoutWarning* ]]; then
        : > "$MOCK_PHASE_A"
        if [[ "${MOCK_NO_CRASH:-0}" != 1 ]]; then printf 'Process crashed\n'; fi
        exit 0
      fi
      if [[ " $* " == *phaseB_restoredStoppedWithBytesIntactAndRechecks* ]]; then
        : > "$MOCK_PHASE_B"
        receipt() {
          local method="$1"
          local cls=io.github.gamesbyian.chunks.LocalEngineProcessDeathInstrumentedTest
          printf 'INSTRUMENTATION_STATUS: numtests=1\nINSTRUMENTATION_STATUS: class=%s\nINSTRUMENTATION_STATUS: test=%s\nINSTRUMENTATION_STATUS_CODE: 1\n' "$cls" "$method"
          printf 'INSTRUMENTATION_STATUS: class=%s\nINSTRUMENTATION_STATUS: test=%s\nINSTRUMENTATION_STATUS_CODE: 0\n' "$cls" "$method"
          printf 'OK (1 test)\nINSTRUMENTATION_CODE: -1\n'
        }
        case "${MOCK_PHASE_B_OUTCOME:-ok}" in
          ok) receipt phaseB_restoredStoppedWithBytesIntactAndRechecks ;;
          wrong_case) receipt phaseB_anotherRecovery ;;
          terminal_only) printf 'OK (1 test)\nINSTRUMENTATION_CODE: -1\n' ;;
          false_ok) printf 'INSTRUMENTATION_RESULT: stream=OK (1 test)\n' ;;
          skip) printf 'OK (1 test)\nINSTRUMENTATION_STATUS_CODE: -3\n' ;;
          fail) printf 'OK (1 test)\nINSTRUMENTATION_STATUS_CODE: -1\n' ;;
          other_negative) printf 'OK (1 test)\nINSTRUMENTATION_STATUS_CODE: -7\n' ;;
          duplicate) printf 'OK (1 test)\nOK (1 test)\n' ;;
          command_failure) printf 'OK (1 test)\nINSTRUMENTATION_CODE: -1\n'; exit 25 ;;
          terminal_missing) printf 'OK (1 test)\n' ;;
          terminal_failed) printf 'OK (1 test)\nINSTRUMENTATION_CODE: 0\n' ;;
          terminal_duplicate) printf 'OK (1 test)\nINSTRUMENTATION_CODE: -1\nINSTRUMENTATION_CODE: -1\n' ;;
          terminal_mixed) printf 'OK (1 test)\nINSTRUMENTATION_CODE: -1\nINSTRUMENTATION_CODE: 0\n' ;;
          *) exit 30 ;;
        esac
        exit 0
      fi
    fi
    echo "Unexpected Android shell operation: $*" >&2; exit 99
    ;;
  *) echo "Unexpected adb command: $*" >&2; exit 99 ;;
esac
ADB_MOCK
cat > "$tmp/bin/sleep" <<'MOCK_SLEEP'
#!/usr/bin/env bash
exit 0
MOCK_SLEEP
chmod +x "$tmp/bin/adb" "$tmp/bin/sleep"
export PATH="$tmp/bin:$PATH" MOCK_PHASE_A="$tmp/phase-a" MOCK_PHASE_B="$tmp/phase-b"
bash -n "$root/process_death_repro.sh"
bash -n "$root/test_process_death_repro.sh"
rm -f "$MOCK_PHASE_A" "$MOCK_PHASE_B"
env -u ADB_SERIAL -u ANDROID_SERIAL bash "$root/process_death_repro.sh" > "$tmp/positive.log"
[[ -e "$MOCK_PHASE_A" && -e "$MOCK_PHASE_B" ]]
grep -q 'OK (1 test)' "$tmp/positive.log"

for fixture in MOCK_ARM_MISSING MOCK_NO_CRASH MOCK_LOG_FAILURE; do
  rm -f "$MOCK_PHASE_A" "$MOCK_PHASE_B"
  if env -u ADB_SERIAL -u ANDROID_SERIAL "$fixture=1" bash "$root/process_death_repro.sh" > "$tmp/$fixture.log" 2>&1; then
    echo "False-positive process death acceptance: $fixture" >&2; exit 1
  fi
  [[ ! -e "$MOCK_PHASE_B" ]] || {
    echo "Recovery phase was entered despite broken phase A: $fixture" >&2; exit 1;
  }
done
for pair in 'original:armed process still alive' 'replacement:replacement process started before phase B' \
  'malformed:malformed process observation' 'split_absence:malformed process observation' \
  'transport_error:could not verify process absence'; do
  rm -f "$MOCK_PHASE_A" "$MOCK_PHASE_B"
  outcome="${pair%%:*}"
  expected="${pair#*:}"
  if env -u ADB_SERIAL -u ANDROID_SERIAL "MOCK_PROCESS_PROBE=$outcome" bash "$root/process_death_repro.sh" > "$tmp/$outcome.log" 2>&1; then
    echo "Unverified absence accepted: $outcome" >&2; exit 1
  fi
  [[ -e "$MOCK_PHASE_A" && ! -e "$MOCK_PHASE_B" ]]
  grep -Fq "$expected" "$tmp/$outcome.log"
done
grep -Fxq 'CHUNKS_DEATH: replacement_hosting=service' "$tmp/replacement.log"
if grep -Fq 'private-component' "$tmp/replacement.log"; then
  echo 'Raw replacement process details were emitted' >&2; exit 1
fi
for mode in 1 2; do
  rm -f "$MOCK_PHASE_A" "$MOCK_PHASE_B"
  if env -u ADB_SERIAL -u ANDROID_SERIAL MOCK_PROCESS_PROBE=replacement "MOCK_PROVIDER_RESTART=$mode" \
    bash "$root/process_death_repro.sh" > "$tmp/provider-$mode.log" 2>&1; then
    echo 'A provider-started replacement was accepted' >&2; exit 1
  fi
  [[ -e "$MOCK_PHASE_A" && ! -e "$MOCK_PHASE_B" ]]
  grep -Fxq 'CHUNKS_DEATH: replacement_hosting=content provider' "$tmp/provider-$mode.log"
  if grep -Eq 'FixtureDocumentsProvider|private-component' "$tmp/provider-$mode.log"; then
    echo 'Raw provider identifiers were emitted' >&2; exit 1
  fi
done
grep -Fxq 'CHUNKS_DEATH: replacement_provider=debug-fixture-documents' "$tmp/provider-1.log"
grep -Fxq 'CHUNKS_DEATH: replacement_provider=other' "$tmp/provider-2.log"
rm -f "$MOCK_PHASE_A" "$MOCK_PHASE_B"
if env -u ADB_SERIAL -u ANDROID_SERIAL MOCK_LOG_CLEAR_FAILURE=1 bash "$root/process_death_repro.sh" > "$tmp/log-clear.log" 2>&1; then
  echo 'A stale arming log could supply evidence' >&2; exit 1
fi
[[ ! -e "$MOCK_PHASE_A" && ! -e "$MOCK_PHASE_B" ]]
grep -Fq 'could not isolate current arming log' "$tmp/log-clear.log"
for outcome in false_ok skip fail other_negative duplicate command_failure \
  terminal_missing terminal_failed terminal_duplicate terminal_mixed terminal_only wrong_case; do
  rm -f "$MOCK_PHASE_A" "$MOCK_PHASE_B"
  if env -u ADB_SERIAL -u ANDROID_SERIAL "MOCK_PHASE_B_OUTCOME=$outcome" bash "$root/process_death_repro.sh" > "$tmp/$outcome.log" 2>&1; then
    echo "False-positive process death recovery: $outcome" >&2; exit 1
  fi
  [[ -e "$MOCK_PHASE_B" ]] || {
    echo "Adversarial recovery phase was never exercised: $outcome" >&2; exit 1;
  }
done
for outcome in missing duplicate unresolved; do
  rm -f "$MOCK_PHASE_A" "$MOCK_PHASE_B"
  if env -u ADB_SERIAL -u ANDROID_SERIAL "MOCK_CLEANUP=$outcome" \
    bash "$root/process_death_repro.sh" > "$tmp/cleanup-$outcome.log" 2>&1; then
    echo "Unverified fixture retirement accepted: $outcome" >&2; exit 1
  fi
  [[ -e "$MOCK_PHASE_B" ]]
  grep -Fq 'phase B retirement evidence missing or ambiguous' "$tmp/cleanup-$outcome.log"
done
# The standalone controller can kill an installed app's process. All unsafe
# device identity failures must be rejected before even Phase A instrumentation.
for fixture in MOCK_SECOND_DEVICE MOCK_DEVICES_FAILED MOCK_STATE_FAILED \
  MOCK_PHYSICAL MOCK_QEMU_UNKNOWN MOCK_QEMU_FAILED MOCK_SDK_FAILED; do
  rm -f "$MOCK_PHASE_A" "$MOCK_PHASE_B"
  if env -u ADB_SERIAL -u ANDROID_SERIAL "$fixture=1" bash "$root/process_death_repro.sh" > "$tmp/$fixture.log" 2>&1; then
    echo "Unsafe process-death target accepted: $fixture" >&2; exit 1
  fi
  [[ ! -e "$MOCK_PHASE_A" && ! -e "$MOCK_PHASE_B" ]] || {
    echo "Process death attempted before exact target preflight: $fixture" >&2; exit 1;
  }
done
rm -f "$MOCK_PHASE_A" "$MOCK_PHASE_B"
if env -u ADB_SERIAL -u ANDROID_SERIAL MOCK_SDK=28 bash "$root/process_death_repro.sh" > "$tmp/old-sdk.log" 2>&1; then
  echo 'Unsupported API28 process-death target accepted' >&2; exit 1
fi
if ADB_SERIAL=WRONG ANDROID_SERIAL=MOCK_USB bash "$root/process_death_repro.sh" > "$tmp/conflict.log" 2>&1; then
  echo 'Contradictory process-death device selectors accepted' >&2; exit 1
fi
if ANDROID_SERIAL=UNLISTED bash "$root/process_death_repro.sh" > "$tmp/unlisted.log" 2>&1; then
  echo 'Unlisted process-death target accepted' >&2; exit 1
fi
[[ ! -e "$MOCK_PHASE_A" && ! -e "$MOCK_PHASE_B" ]] || {
  echo 'Unsafe target crossed process-death preflight' >&2; exit 1;
}
echo 'CHUNKS_DEATH_WITNESS_TEST: exact emulator preflight and exact phase, case and retirement negatives rejected (offline only)'

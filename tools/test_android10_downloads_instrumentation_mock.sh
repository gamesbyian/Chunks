#!/usr/bin/env bash
# Offline API29 acceptance-harness negative controls. No SDK or handset.
set -euo pipefail
root="$(cd "$(dirname "$0")" && pwd -P)"
temp="$(mktemp -d)"
trap 'rm -rf "$temp"' EXIT
mkdir -p "$temp/bin" "$temp/device"
cat > "$temp/bin/adb" <<'MOCK'
#!/usr/bin/env bash
set -euo pipefail
case "$1" in
  get-state) echo device ;;
  uninstall)
    if [[ "$MOCK_UNINSTALL_STICKY" == 1 ]]; then
      echo 'Failure [DELETE_FAILED_INTERNAL_ERROR]'
      exit 0
    fi
    rm -f "$MOCK_DIR/installed"
    echo 'Success'
    ;;
  install)
    case "$MOCK_INSTALL_FAIL" in
      1)
        printf 'Success\nFailure [INSTALL_FAILED_INVALID_APK: secret-fixture-sentinel]\n'
        exit 0 ;;
      2)
        echo 'adb: failed after Broken pipe secret-fixture-sentinel'
        exit 1 ;;
      3)
        if [[ "$2" == -r ]]; then
          echo "cmd: Can't find service: package secret-fixture-sentinel"
          exit 1
        fi ;;
    esac
    : > "$MOCK_DIR/installed"
    printf 'Performing Streamed Install\nSuccess\n'
    ;;
  shell)
    shift
    case "$1" in
      getprop)
        case "$2" in
          ro.build.version.sdk)
            printf '29\n'
            [[ "$MOCK_GETPROP_FAIL" != 1 ]] || exit 22 ;;
          sys.boot_completed) echo 1 ;;
          *) exit 1 ;;
        esac
        ;;
      pidof)
        case "$2" in
          system_server) echo 101 ;;
          io.github.gamesbyian.chunks) echo 202 ;;
          *) exit 1 ;;
        esac
        ;;
      pm)
        [[ "$2" == list && "$3" == packages ]] || exit 1
        [[ "$MOCK_PM_LIST_FAIL" != 1 ]] || exit 23
        [[ ! -e "$MOCK_DIR/installed" ]] || echo 'package:io.github.gamesbyian.chunks'
        ;;
      am)
        printf 'instrument\n' >> "$MOCK_DIR/instruments"
        case "$*" in
          *Android10StoragePermissionDialogInstrumentedTest*) printf 'OK (1 test)\n' ;;
          *LocalPublicDownloadsPlaceInstrumentedTest*)
            if [[ "${MOCK_DOWNLOADS_TIMEOUT:-0}" == 1 ]]; then
              echo 'secret-fixture-sentinel'
              exit 124
            fi
            [[ "$MOCK_SKIP" != 1 ]] || echo 'INSTRUMENTATION_STATUS_CODE: -3'
            printf 'OK (19 tests)\n'
            ;;
          *LocalEngineServiceInstrumentedTest*) printf 'OK (3 tests)\n' ;;
          *LocalResumeFileReaderInstrumentedTest*)
            [[ "$MOCK_RESUME_SKIP" != 1 ]] || echo 'INSTRUMENTATION_STATUS_CODE: -3'
            printf 'OK (2 tests)\n'
            ;;
          *ExclusiveFsyncJournalInstrumentedTest*)
            if [[ "${MOCK_JOURNAL_CRASH:-0}" == 1 ]]; then
              printf '%s\n' 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.' 'INSTRUMENTATION_CODE: 0' 'secret-fixture-sentinel'
              exit 0
            fi
            if [[ "${MOCK_JOURNAL_FAILURE:-0}" == 1 ]]; then
              printf '%s\n' 'INSTRUMENTATION_STATUS: class=io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournalInstrumentedTest' 'INSTRUMENTATION_STATUS: test=fifoSymlinkOversizedAndHardlinkCannotBeAdoptedAsJournal' 'INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: secret-fixture-sentinel' '    at io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournalInstrumentedTest.fifoSymlinkOversizedAndHardlinkCannotBeAdoptedAsJournal(ExclusiveFsyncJournalInstrumentedTest.kt:42)' 'INSTRUMENTATION_STATUS_CODE: -2' 'INSTRUMENTATION_CODE: -1'
              exit 0
            fi
            [[ "$MOCK_JOURNAL_SKIP" != 1 ]] || echo 'INSTRUMENTATION_STATUS_CODE: -3'
            printf 'OK (2 tests)\n'
            ;;
          *LocalResumeEventStoreInstrumentedTest*)
            [[ "$MOCK_EVENT_SKIP" != 1 ]] || echo 'INSTRUMENTATION_STATUS_CODE: -3'
            printf 'OK (11 tests)\n'
            ;;
          *RemoteBoundedReadsInstrumentedTest*)
            [[ "$MOCK_BOUNDED_SKIP" != 1 ]] || echo 'INSTRUMENTATION_STATUS_CODE: -3'
            printf 'OK (2 tests)\n'
            ;;
          *LocalPayloadAccessInstrumentedTest*LocalCompletedMediaFilesInstrumentedTest*)
            [[ "$MOCK_PAYLOAD_SKIP" != 1 ]] || echo 'INSTRUMENTATION_STATUS_CODE: -3'
            printf 'OK (5 tests)\n'
            ;;
          *) exit 1 ;;
        esac
        ;;
      *) exit 1 ;;
    esac
    ;;
  *) echo "Unexpected mocked adb operation: $*" >&2; exit 1 ;;
esac
MOCK
chmod +x "$temp/bin/adb"
export PATH="$temp/bin:$PATH" MOCK_DIR="$temp/device"
export MOCK_UNINSTALL_STICKY=0 MOCK_INSTALL_FAIL=0 MOCK_GETPROP_FAIL=0 MOCK_PM_LIST_FAIL=0 MOCK_SKIP=0 MOCK_RESUME_SKIP=0 MOCK_JOURNAL_SKIP=0 MOCK_EVENT_SKIP=0 MOCK_BOUNDED_SKIP=0 MOCK_PAYLOAD_SKIP=0
: > "$MOCK_DIR/instruments"
bash -n "$root/android10_downloads_instrumentation.sh"
bash -n "$root/test_android10_downloads_instrumentation_mock.sh"

output="$(bash "$root/android10_downloads_instrumentation.sh")"
[[ "$output" == *'CHUNKS_ANDROID10_DOWNLOADS: API 29'* ]]
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 8 ]]

refuse_before_tests() {
  : > "$MOCK_DIR/instruments"
  if "$@" bash "$root/android10_downloads_instrumentation.sh" > "$temp/rejected.log" 2>&1; then
    echo 'Unreliable API29 setup was accepted' >&2
    exit 1
  fi
  [[ ! -s "$MOCK_DIR/instruments" ]] || {
    echo 'Instrumentation launched after unreliable install/device state' >&2
    exit 1
  }
  if grep -Fq 'secret-fixture-sentinel' "$temp/rejected.log"; then
    echo 'Raw setup output leaked' >&2
    exit 1
  fi
}
refuse_before_tests env MOCK_INSTALL_FAIL=1
grep -Fxq 'CHUNKS_ANDROID10_INSTALL_FAILURE: stage=app adb_exit=0 reason=invalid-apk' "$temp/rejected.log"
refuse_before_tests env MOCK_INSTALL_FAIL=2
grep -Fxq 'CHUNKS_ANDROID10_INSTALL_FAILURE: stage=app adb_exit=1 reason=broken-transport' "$temp/rejected.log"
refuse_before_tests env MOCK_INSTALL_FAIL=3
grep -Fxq 'CHUNKS_ANDROID10_INSTALL_FAILURE: stage=instrumentation adb_exit=1 reason=package-service' "$temp/rejected.log"
refuse_before_tests env MOCK_PM_LIST_FAIL=1
refuse_before_tests env MOCK_GETPROP_FAIL=1
: > "$MOCK_DIR/installed"
refuse_before_tests env MOCK_UNINSTALL_STICKY=1
rm "$MOCK_DIR/installed"

: > "$MOCK_DIR/instruments"
if MOCK_SKIP=1 bash "$root/android10_downloads_instrumentation.sh" > "$temp/skipped.log" 2>&1; then
  echo 'A deliberately skipped API29 instrumentation was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 2 ]]

# A pre-test timeout reports whether the bridge and target were still alive.
# The original invocation remains red and none of its cases are retried.
: > "$MOCK_DIR/instruments"
if MOCK_DOWNLOADS_TIMEOUT=1 bash "$root/android10_downloads_instrumentation.sh" > "$temp/downloads-timeout.log" 2>&1; then
  echo 'A zero-case API29 timeout was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 2 ]]
grep -Fq 'CHUNKS_ANDROID10_INTERRUPTED: adb_exit=124 started=0' "$temp/downloads-timeout.log"
grep -Fxq 'CHUNKS_ANDROID10_TIMEOUT_DEVICE: adb_state=device boot=complete target_process=present' "$temp/downloads-timeout.log"
if grep -Fq 'secret-fixture-sentinel' "$temp/downloads-timeout.log"; then
  echo 'Raw timeout output leaked' >&2
  exit 1
fi

: > "$MOCK_DIR/instruments"
if MOCK_RESUME_SKIP=1 bash "$root/android10_downloads_instrumentation.sh" > "$temp/skip-resume.log" 2>&1; then
  echo 'Skipped native resume API29 instrumentation was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 4 ]]
: > "$MOCK_DIR/instruments"
if MOCK_JOURNAL_SKIP=1 bash "$root/android10_downloads_instrumentation.sh" > "$temp/skip-private-journal.log" 2>&1; then
  echo 'Skipped app-private journal API29 instrumentation was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 5 ]]
# A zero-test crash and an actual failed test must remain red, but have
# bounded useful evidence without printing raw exception strings.
for mode in CRASH FAILURE; do
  : > "$MOCK_DIR/instruments"
  if env "MOCK_JOURNAL_$mode=1" bash "$root/android10_downloads_instrumentation.sh" > "$temp/journal-$mode.log" 2>&1; then
    echo "Journal failure $mode accepted" >&2
    exit 1
  fi
  [[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 5 ]]
  grep -F 'CHUNKS_ANDROID10_INTERRUPTED: adb_exit=0' "$temp/journal-$mode.log"
  if grep -Fq 'secret-fixture-sentinel' "$temp/journal-$mode.log"; then
    echo "Raw instrumentation contents leaked" >&2
    exit 1
  fi
done
grep -F 'terminator=rejected process_crash=true' "$temp/journal-CRASH.log"
grep -F 'CHUNKS_ANDROID10_FAILURE_LOCATION: io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournalInstrumentedTest.fifoSymlinkOversizedAndHardlinkCannotBeAdoptedAsJournal(ExclusiveFsyncJournalInstrumentedTest.kt:42)' "$temp/journal-FAILURE.log"
export MOCK_EVENT_SKIP=1
: > "$MOCK_DIR/instruments"
if bash "$root/android10_downloads_instrumentation.sh" > "$temp/skip-resume-events.log" 2>&1; then
  echo 'Skipped immutable resume API29 instrumentation was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 6 ]]
export MOCK_EVENT_SKIP=0 MOCK_BOUNDED_SKIP=1
: > "$MOCK_DIR/instruments"
if bash "$root/android10_downloads_instrumentation.sh" > "$temp/skip-bounded-reads.log" 2>&1; then
  echo 'Skipped remote bounded-read API29 instrumentation was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 7 ]]
export MOCK_BOUNDED_SKIP=0 MOCK_PAYLOAD_SKIP=1
: > "$MOCK_DIR/instruments"
if bash "$root/android10_downloads_instrumentation.sh" > "$temp/skip-payload.log" 2>&1; then
  echo 'Skipped local payload access API29 instrumentation was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 8 ]]
echo 'CHUNKS_ANDROID10_HARNESS_TEST: valid 1+19+3+2+2+11+2+5 cases passed; stale install, failed readbacks and skipped storage/resume/private-journal/event/bounded-read/payload-access cases refused'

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
emit_completed_cases() {
  local count="$1" skip="${2:-0}" i status noun=tests
  for ((i=1; i<=count; i++)); do
    printf '%s\n' 'INSTRUMENTATION_STATUS: class=io.github.gamesbyian.chunks.MockHarnessTest' \
      "INSTRUMENTATION_STATUS: test=example$i" "INSTRUMENTATION_STATUS: numtests=$count" \
      'INSTRUMENTATION_STATUS_CODE: 1'
    status=0
    if [[ "$skip" == 1 && "$i" == 1 ]]; then status=-3; fi
    printf '%s\n' 'INSTRUMENTATION_STATUS: class=io.github.gamesbyian.chunks.MockHarnessTest' \
      "INSTRUMENTATION_STATUS: test=example$i" "INSTRUMENTATION_STATUS_CODE: $status"
  done
  if [[ "$count" == 1 ]]; then noun=test; fi
  printf 'OK (%s %s)\n' "$count" "$noun"
  if [[ "${3:-0}" == 0 ]]; then echo 'INSTRUMENTATION_CODE: -1'; fi
}
case "$1" in
  get-state) echo device ;;
  logcat)
    [[ "$*" == 'logcat -d -v raw -s ChunksApi29Payload:I *:S' ]] || exit 1
    printf '%s\r\n' 'CHUNKS_API29_PAYLOAD_STAGE external-read-granted' \
      'CHUNKS_API29_PAYLOAD_STAGE external-read-revoked secret-fixture-sentinel' ;;
  uninstall)
    : > "$MOCK_DIR/uninstall-reached"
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
  pull)
    if [[ "${MOCK_APK_MISMATCH:-0}" == 1 ]]; then
      echo 'secret-fixture-sentinel' > "$3"
    else
      cp -- "$MOCK_APP_APK" "$3"
    fi
    ;;
  shell)
    shift
    case "$1" in
      getprop)
        case "$2" in
          ro.build.version.sdk)
            printf '29\n'
            [[ "$MOCK_GETPROP_FAIL" != 1 ]] || exit 22 ;;
          ro.kernel.qemu) echo "${MOCK_EMULATOR:-1}" ;;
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
        case "$2" in
          list)
            [[ "$3" == packages ]] || exit 1
            [[ "$MOCK_PM_LIST_FAIL" != 1 ]] || exit 23
            [[ ! -e "$MOCK_DIR/installed" ]] || echo 'package:io.github.gamesbyian.chunks'
            ;;
          path)
            [[ "$3" == io.github.gamesbyian.chunks ]] || exit 1
            [[ "${MOCK_APK_PATH_MISSING:-0}" != 1 ]] || exit 24
            echo 'package:/data/app/io.github.gamesbyian.chunks-AbC123==/base.apk'
            if [[ "${MOCK_APK_PATH_SPLIT:-0}" == 1 ]]; then
              echo 'package:/data/app/secret-fixture-sentinel/split.apk'
            fi
            ;;
          *) exit 1 ;;
        esac
        ;;
      dumpsys)
        [[ "$2" == package && "$3" == io.github.gamesbyian.chunks ]] || exit 1
        printf '    versionName=%s\r\n' "${MOCK_VERSION:-0.1.0-dev+${GITHUB_SHA:0:12}}"
        ;;
      am)
        printf 'instrument\n' >> "$MOCK_DIR/instruments"
        case "$*" in
          *Android10StoragePermissionDialogInstrumentedTest*)
            if [[ "${MOCK_PERMISSION_SUMMARY_ONLY:-0}" == 1 ]]; then
              printf 'OK (1 test)\n'
            else
              emit_completed_cases 1
            fi ;;
          *LocalPublicDownloadsPlaceInstrumentedTest*)
            if [[ "${MOCK_DOWNLOADS_TIMEOUT:-0}" == 1 ]]; then
              echo 'secret-fixture-sentinel'
              exit 124
            fi
            if [[ "${MOCK_DOWNLOADS_INTERRUPTED:-0}" == 1 ]]; then
              printf '%s\n' 'INSTRUMENTATION_STATUS: class=io.github.gamesbyian.chunks.LocalPublicDownloadsPlaceInstrumentedTest' \
                'INSTRUMENTATION_STATUS: test=magnetAutoStartsOverExistingRegularPayloadInPublicDownloadsAndRestores' \
                'INSTRUMENTATION_STATUS_CODE: 1' 'secret-fixture-sentinel'
              exit 0
            fi
            emit_completed_cases 19 "$MOCK_SKIP" "${MOCK_DOWNLOADS_MISSING_TERMINATOR:-0}"
            ;;
          *LocalEngineServiceInstrumentedTest*) emit_completed_cases "${MOCK_SERVICE_TEST_COUNT:-4}" ;;
          *LocalResumeFileReaderInstrumentedTest*)
            emit_completed_cases 2 "$MOCK_RESUME_SKIP"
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
            emit_completed_cases 2 "$MOCK_JOURNAL_SKIP"
            ;;
          *LocalResumeEventStoreInstrumentedTest*)
            emit_completed_cases "${MOCK_EVENT_TEST_COUNT:-13}" "$MOCK_EVENT_SKIP"
            ;;
          *RemoteBoundedReadsInstrumentedTest*)
            emit_completed_cases 2 "$MOCK_BOUNDED_SKIP"
            ;;
          *LocalPayloadAccessInstrumentedTest*LocalCompletedMediaFilesInstrumentedTest*)
            if [[ "${MOCK_PAYLOAD_TIMEOUT:-0}" == 1 ]]; then exit 124; fi
            emit_completed_cases 5 "$MOCK_PAYLOAD_SKIP"
            ;;
          *LocalArchiveOutputStageInstrumentedTest*LocalSevenZipWorkerInstrumentedTest*)
            emit_completed_cases 4 "$MOCK_ARCHIVE_SKIP"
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
export MOCK_UNINSTALL_STICKY=0 MOCK_INSTALL_FAIL=0 MOCK_GETPROP_FAIL=0 MOCK_PM_LIST_FAIL=0 MOCK_SKIP=0 MOCK_RESUME_SKIP=0 MOCK_JOURNAL_SKIP=0 MOCK_EVENT_SKIP=0 MOCK_BOUNDED_SKIP=0 MOCK_PAYLOAD_SKIP=0 MOCK_ARCHIVE_SKIP=0
export RUNNER_TEMP="$temp/runner"
export TMPDIR="$temp/scratch"
export MOCK_APP_APK=app/build/outputs/apk/debug/app-debug.apk
mkdir -p "$temp/work" "$RUNNER_TEMP" "$TMPDIR"
cd "$temp/work"
git init -q
git -c user.name=Fixture -c user.email=fixture@example.invalid commit -qm fixture --allow-empty
GITHUB_SHA="$(git rev-parse HEAD)"
export GITHUB_SHA CHUNKS_SOURCE_SHA="$GITHUB_SHA"
ln -s "$root" tools
mkdir -p "$(dirname "$MOCK_APP_APK")"
printf 'test APK fixture\n' > "$MOCK_APP_APK"
receipt="$RUNNER_TEMP/chunks-api29-downloads/installed-identity.txt"
failure_receipt="$RUNNER_TEMP/chunks-api29-downloads/failure-diagnostics.txt"
: > "$MOCK_DIR/instruments"
bash -n "$root/android10_downloads_instrumentation.sh"
bash -n "$root/test_android10_downloads_instrumentation_mock.sh"

output="$(bash "$root/android10_downloads_instrumentation.sh")"
[[ "$output" == *'CHUNKS_ANDROID10_DOWNLOADS: API 29'* ]]
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 9 ]]
grep -Fxq "CHUNKS_ANDROID10_SOURCE: api=29 commit=$GITHUB_SHA tree=$(git rev-parse HEAD^{tree}) package=io.github.gamesbyian.chunks version=0.1.0-dev+${GITHUB_SHA:0:12}" "$receipt"
grep -Fxq "CHUNKS_INSTALLED_APK: matched size_bytes=$(wc -c < "$MOCK_APP_APK") sha256=$(sha256sum -- "$MOCK_APP_APK" | cut -d ' ' -f1)" "$receipt"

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
  [[ ! -e "$receipt" ]]
  if grep -Fq 'secret-fixture-sentinel' "$temp/rejected.log"; then
    echo 'Raw setup output leaked' >&2
    exit 1
  fi
}
rm -f "$MOCK_DIR/uninstall-reached"
refuse_before_tests env CHUNKS_SOURCE_SHA=0000000000000000000000000000000000000000
grep -Fxq 'CHUNKS_ANDROID10_SOURCE: checkout-mismatch' "$temp/rejected.log"
[[ ! -e "$MOCK_DIR/uninstall-reached" ]]
refuse_before_tests env MOCK_EMULATOR=0
grep -Fxq 'CHUNKS_ANDROID10_DOWNLOADS: emulator identity unavailable or refused' "$temp/rejected.log"
[[ ! -e "$MOCK_DIR/uninstall-reached" ]]
refuse_before_tests env MOCK_INSTALL_FAIL=1
grep -Fxq 'CHUNKS_ANDROID10_INSTALL_FAILURE: stage=app adb_exit=0 reason=invalid-apk' "$temp/rejected.log"
refuse_before_tests env MOCK_INSTALL_FAIL=2
grep -Fxq 'CHUNKS_ANDROID10_INSTALL_FAILURE: stage=app adb_exit=1 reason=broken-transport' "$temp/rejected.log"
refuse_before_tests env MOCK_INSTALL_FAIL=3
grep -Fxq 'CHUNKS_ANDROID10_INSTALL_FAILURE: stage=instrumentation adb_exit=1 reason=package-service' "$temp/rejected.log"
refuse_before_tests env MOCK_PM_LIST_FAIL=1
refuse_before_tests env MOCK_GETPROP_FAIL=1
refuse_before_tests env MOCK_VERSION=secret-fixture-sentinel
grep -Fxq 'CHUNKS_ANDROID10_APK: unexpected-installed-version' "$temp/rejected.log"
for apk_path_control in MISSING SPLIT; do
  refuse_before_tests env "MOCK_APK_PATH_$apk_path_control=1"
  grep -Fxq 'CHUNKS_INSTALLED_APK: missing-or-ambiguous-base-apk' "$temp/rejected.log"
done
refuse_before_tests env MOCK_APK_MISMATCH=1
grep -Fxq 'CHUNKS_INSTALLED_APK: byte-mismatch' "$temp/rejected.log"
[[ -z "$(ls -A "$TMPDIR")" ]]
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
grep -Fq "CHUNKS_ANDROID10_SOURCE: api=29 commit=$GITHUB_SHA" "$receipt"
grep -Fxq "CHUNKS_INSTALLED_APK: matched size_bytes=$(wc -c < "$MOCK_APP_APK") sha256=$(sha256sum -- "$MOCK_APP_APK" | cut -d ' ' -f1)" "$receipt"
[[ -z "$(ls -A "$TMPDIR")" ]]
if grep -Fq 'secret-fixture-sentinel' "$temp/downloads-timeout.log"; then
  echo 'Raw timeout output leaked' >&2
  exit 1
fi

# An apparently successful adb exit with an unfinished case still fails.
# Its artifact must retain the safe readbacks, never the raw stream.
: > "$MOCK_DIR/instruments"
if MOCK_DOWNLOADS_INTERRUPTED=1 bash "$root/android10_downloads_instrumentation.sh" > "$temp/downloads-interrupted.log" 2>&1; then
  echo 'An interrupted API29 stream was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 2 ]]
interrupted_receipt="$(dirname "$receipt")/failure-diagnostics.txt"
grep -Eq '^CHUNKS_ANDROID10_INTERRUPTED: adb_exit=0 started=1 .* terminator=missing ' "$interrupted_receipt"
grep -Fxq 'CHUNKS_ANDROID10_INTERRUPTED_DEVICE: adb_state=device boot=complete target_process=present' "$interrupted_receipt"
! grep -Fq 'secret-fixture-sentinel' "$interrupted_receipt" "$temp/downloads-interrupted.log"

: > "$MOCK_DIR/instruments"
if MOCK_PERMISSION_SUMMARY_ONLY=1 bash "$root/android10_downloads_instrumentation.sh" > "$temp/summary-only.log" 2>&1; then
  echo 'An API29 summary with zero named cases was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 1 ]]
grep -Eq 'adb_exit=0 started=0 passed=0 .* terminator=missing' "$failure_receipt"

: > "$MOCK_DIR/instruments"
if MOCK_DOWNLOADS_MISSING_TERMINATOR=1 bash "$root/android10_downloads_instrumentation.sh" > "$temp/missing-terminator.log" 2>&1; then
  echo 'An API29 stream with no terminator was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 2 ]]
grep -Eq 'adb_exit=0 started=19 passed=19 .* terminator=missing' "$failure_receipt"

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
grep -Fx 'CHUNKS_ANDROID10_FAILURE_PHASE: Android 10 pinned private journal recovery' "$failure_receipt"
grep -F 'CHUNKS_ANDROID10_FAILURE_LOCATION:' "$failure_receipt"
if grep -Fq 'secret-fixture-sentinel' "$failure_receipt"; then
  echo 'Raw instrumentation contents leaked into the artifact' >&2
  exit 1
fi
grep -F 'terminator=rejected process_crash=true' "$temp/journal-CRASH.log"
grep -F 'CHUNKS_ANDROID10_FAILURE_LOCATION: io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournalInstrumentedTest.fifoSymlinkOversizedAndHardlinkCannotBeAdoptedAsJournal(ExclusiveFsyncJournalInstrumentedTest.kt:42)' "$temp/journal-FAILURE.log"
: > "$MOCK_DIR/instruments"
if MOCK_SERVICE_TEST_COUNT=3 bash "$root/android10_downloads_instrumentation.sh" > "$temp/stale-service.log" 2>&1; then
  echo 'Foreground service suite missing its ownership control was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 3 ]]
: > "$MOCK_DIR/instruments"
if MOCK_EVENT_TEST_COUNT=11 bash "$root/android10_downloads_instrumentation.sh" > "$temp/stale-resume-events.log" 2>&1; then
  echo 'Immutable resume receipt missing the two identity and metainfo cases was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 6 ]]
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
export MOCK_PAYLOAD_SKIP=0
: > "$MOCK_DIR/instruments"
if MOCK_PAYLOAD_TIMEOUT=1 bash "$root/android10_downloads_instrumentation.sh" > "$temp/timeout-payload.log" 2>&1; then
  echo 'Timed-out local payload access was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 8 ]]
grep -Fxq 'CHUNKS_API29_PAYLOAD_STAGE external-read-granted' "$temp/timeout-payload.log"
! grep -Fq 'secret-fixture-sentinel' "$temp/timeout-payload.log"
: > "$MOCK_DIR/instruments"
if MOCK_ARCHIVE_SKIP=1 bash "$root/android10_downloads_instrumentation.sh" > "$temp/skip-archive.log" 2>&1; then
  echo 'Skipped archive unpacking API29 instrumentation was accepted' >&2
  exit 1
fi
[[ "$(wc -l < "$MOCK_DIR/instruments")" -eq 9 ]]
echo 'CHUNKS_ANDROID10_HARNESS_TEST: valid 1+19+4+2+2+13+2+5+4 cases passed; stale install, service count or resume count, failed readbacks and skipped storage/resume/private-journal/event/bounded-read/payload-access/archive cases refused'

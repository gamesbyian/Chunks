#!/usr/bin/env bash
# Android 10 (API 29) shared Downloads: on a fresh install, drive the real
# system permission dialog from Chunks' own button, then run the Place and
# picker classes. Fail if any test was skipped by an assumption, so a green
# run cannot hide a test that never exercised Android 10.
set -euo pipefail
receipt="${RUNNER_TEMP:?}/chunks-api29-downloads/installed-identity.txt"
mkdir -p -- "$(dirname "$receipt")"
failure_receipt="$(dirname "$receipt")/failure-diagnostics.txt"
rm -f -- "$receipt" "$failure_receipt"
source_sha="$(git rev-parse HEAD)"
source_tree="$(git rev-parse HEAD^{tree})"
if [[ ! "$source_sha" =~ ^[0-9a-f]{40}$ || ! "$source_tree" =~ ^[0-9a-f]{40}$ ||
      "$source_sha" != "${CHUNKS_SOURCE_SHA:-}" || "$source_sha" != "${GITHUB_SHA:-}" ]]; then
  echo 'CHUNKS_ANDROID10_SOURCE: checkout-mismatch' >&2
  exit 1
fi
app_apk=app/build/outputs/apk/debug/app-debug.apk
if [[ ! -s "$app_apk" ]]; then
  echo 'CHUNKS_ANDROID10_SOURCE: missing-app-apk' >&2
  exit 1
fi
# Each installed invocation has its own deadline; a silent adb bridge must not consume
# the entire hosted job. Timeout is a failure and existing receipt assertions remain.
# Readbacks must have successful adb transport, not just plausible output.
if ! emulator="$(timeout 15s adb shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r\n')" ||
   [[ "$emulator" != 1 ]]; then
  echo 'CHUNKS_ANDROID10_DOWNLOADS: emulator identity unavailable or refused' >&2
  exit 1
fi
api="$(adb shell getprop ro.build.version.sdk | tr -d '\r\n')" || {
  echo "CHUNKS_ANDROID10_DOWNLOADS: Android API readback failed" >&2
  exit 1
}
[[ "$api" == 29 ]] || {
  echo "CHUNKS_ANDROID10_DOWNLOADS: expected API 29, got $api" >&2
  exit 1
}

# A fresh install is necessary to actually exercise the first permission grant.
# adb uninstall can fail if the package was absent, but a failed uninstall of
# an installed package must never be mistaken for a clean device state.
adb uninstall io.github.gamesbyian.chunks >/dev/null 2>&1 || true
# pm path may report a nonzero status for a legitimately absent package.
# List packages instead, then require an exact package-name match, never a
# substring match against similarly named preview/other applications.
remaining="$(adb shell pm list packages io.github.gamesbyian.chunks)" || {
  echo "CHUNKS_ANDROID10_DOWNLOADS: cannot verify the previous app is gone" >&2
  exit 1
}
if printf '%s\n' "$remaining" | tr -d '\r' | grep -Fxq 'package:io.github.gamesbyian.chunks'; then
  echo "CHUNKS_ANDROID10_DOWNLOADS: previous app still installed" >&2
  exit 1
fi

install_checked() {
  local stage="$1" output exit_status=0
  shift
  output="$(adb install "$@" 2>&1)" || exit_status=$?
  # adb variants may exit zero while the package manager prints Failure.
  if (( exit_status == 0 )) &&
     grep -qx 'Success' <<<"${output//$'\r'/}" &&
     ! grep -qiE '(^|[[:space:]])Failure|INSTALL_(FAILED|PARSE_FAILED)_' <<<"$output"; then
    return 0
  fi
  # Install output can include raw paths or package metadata. Emit one fixed
  # reason instead of copying adb's message into hosted logs.
  local reason=unclassified
  case "$output" in
    *"Can't find service: package"*|*"Failure calling service package"*) reason=package-service ;;
    *"Can't find service: activity"*|*"Failure calling service activity"*) reason=activity-service ;;
    *"device offline"*|*"device not found"*|*"no devices/emulators found"*) reason=adb-device ;;
    *"Broken pipe"*|*"Connection reset by peer"*) reason=broken-transport ;;
    *"INSTALL_FAILED_INSUFFICIENT_STORAGE"*) reason=insufficient-storage ;;
    *"INSTALL_FAILED_INVALID_APK"*|*"INSTALL_PARSE_FAILED_"*) reason=invalid-apk ;;
    *"INSTALL_FAILED_UPDATE_INCOMPATIBLE"*|*"INSTALL_FAILED_VERSION_DOWNGRADE"*) reason=package-conflict ;;
    *"INSTALL_FAILED_"*|*"Failure ["*) reason=package-manager-refusal ;;
  esac
  printf 'CHUNKS_ANDROID10_INSTALL_FAILURE: stage=%s adb_exit=%d reason=%s\n' "$stage" "$exit_status" "$reason" >&2
  exit 1
}
install_checked app "$app_apk"
install_checked instrumentation -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

# Capture the checked-out source and bytes read back from this Android device
# before an instrumentation failure could interrupt the proof.
scratch="$(mktemp -d)"
trap 'rm -rf -- "$scratch"' EXIT
log="$scratch/instrumentation.log"
pkg=io.github.gamesbyian.chunks
if ! package_dump="$(timeout 15s adb shell dumpsys package "$pkg" 2>/dev/null)"; then
  echo 'CHUNKS_ANDROID10_APK: package-readback-failed' >&2
  exit 1
fi
version="$(sed -n 's/^[[:space:]]*versionName=//p' <<< "${package_dump//$'\r'/}")"
if [[ "$version" != "0.1.0-dev+${source_sha:0:12}" ]]; then
  echo 'CHUNKS_ANDROID10_APK: unexpected-installed-version' >&2
  exit 1
fi
if ! apk_receipt="$(timeout --kill-after=5s 90s bash tools/verify_installed_apk_bytes.sh \
    --package "$pkg" "$app_apk" "$scratch/installed.apk")"; then
  echo 'CHUNKS_ANDROID10_APK: byte-proof-failed' >&2
  exit 1
fi
{
  printf 'CHUNKS_ANDROID10_SOURCE: api=29 commit=%s tree=%s package=%s version=%s\n' \
    "$source_sha" "$source_tree" "$pkg" "$version"
  printf '%s\n' "$apk_receipt"
} > "$scratch/installed-identity.txt"
mv -- "$scratch/installed-identity.txt" "$receipt"
cat -- "$receipt"

failure_device_witness() {
  # Observe the device before the workflow tears down its emulator.
  # Print only fixed states. The commands never alter the invocation or grants.
  local state boot system_server target_process
  state="$(timeout 5s adb get-state 2>/dev/null)" || state=unavailable
  case "$state" in device|offline|unauthorized) ;; *) state=unavailable ;; esac
  boot="$(timeout 5s adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r\n')" || boot=unavailable
  case "$boot" in 1) boot=complete ;; 0|'') boot=incomplete ;; *) boot=unavailable ;; esac
  # `pidof` is observational. A successful system-server read is an
  # independent control before treating a missing app PID as meaningful.
  system_server="$(timeout 5s adb shell pidof system_server 2>/dev/null | tr -d '\r\n')" || system_server=
  target_process=unavailable
  if [[ "$system_server" =~ ^[0-9]+$ ]]; then
    local target_pid target_status=0
    target_pid="$(timeout 5s adb shell pidof io.github.gamesbyian.chunks 2>/dev/null | tr -d '\r\n')" || target_status=$?
    if (( target_status == 0 )) && [[ "$target_pid" =~ ^[0-9]+$ ]]; then
      target_process=present
    elif (( target_status == 1 )) && [[ -z "$target_pid" ]]; then
      target_process=not-reported
    fi
  fi
  printf 'CHUNKS_ANDROID10_%s_DEVICE: adb_state=%s boot=%s target_process=%s\n' "$1" "$state" "$boot" "$target_process"
}

has_complete_passing_stream() {
  python3 - "$log" "$1" <<'PY'
import sys
from pathlib import Path

from tools.parse_instrumentation_stream import parse_stream

raw = Path(sys.argv[1]).read_text(encoding="utf-8", errors="replace")
expected = int(sys.argv[2])
try:
    cases = parse_stream(raw)
except ValueError:
    raise SystemExit(1)
summary = f"OK ({expected} {'test' if expected == 1 else 'tests'})"
if len(cases) != expected or any(case.outcome != "passed" for case in cases) or summary not in raw.splitlines():
    raise SystemExit(1)
PY
}

fail_if_skipped_or_failed() { # $1 status, $2 expected case count, $3 label, $4 optional phase log selector
 if [ "$1" -ne 0 ] || ! has_complete_passing_stream "$2"; then
  # Never print raw instrumentation stacks, paths, URLs or exception text.
  # Reuse the native runner's fixed structural failure vocabulary, including
  # the case where am instrument returns before any test starts.
  {
    printf 'CHUNKS_ANDROID10_FAILURE_PHASE: %s\n' "$3"
    python3 - "$log" "$1" <<'PY' || true
import re
import sys
from pathlib import Path

from tools.parse_instrumentation_stream import failure_locations, interrupted_stream_witness, parse_stream

raw = Path(sys.argv[1]).read_text(encoding="utf-8", errors="replace")
status = int(sys.argv[2])
print("CHUNKS_ANDROID10_INTERRUPTED: adb_exit=" + str(status) + " " + interrupted_stream_witness(raw))
for location in failure_locations(raw):
    print("CHUNKS_ANDROID10_FAILURE_LOCATION: " + location)
try:
    cases = parse_stream(raw)
except ValueError:
    cases = []
for case in [case for case in cases if case.outcome != "passed"][:8]:
    if (re.fullmatch(r"io\.github\.gamesbyian\.chunks\.[A-Za-z0-9_.$]{1,200}", case.classname)
            and re.fullmatch(r"[A-Za-z_][A-Za-z0-9_$]{0,99}", case.method)):
        print(f"CHUNKS_ANDROID10_FAILURE_CASE: {case.outcome} {case.classname}.{case.method}")
PY
  } | tee "$failure_receipt"
  if [[ "$1" == 124 || "$1" == 137 ]]; then
    if [[ "${4:-}" == payload ]]; then
      # These landmarks must not use AndroidJUnitRunner's case-status stream.
      timeout 8s adb logcat -d -v raw -s 'ChunksApi29Payload:I' '*:S' 2>/dev/null |
        tr -d '\r' | grep -E '^CHUNKS_API29_PAYLOAD_STAGE (seeding|external-read-before-grant|external-read-granted|external-read-revoked|pinned-seek-and-revoke|refuse-source-substitution)$' || true
    fi
    failure_device_witness TIMEOUT | tee -a "$failure_receipt"
  elif grep -qE '^CHUNKS_ANDROID10_INTERRUPTED: .* terminator=missing ' "$failure_receipt"; then
    # adb can exit zero after an incomplete stream. Capture the same bounded
    # device and app-process readbacks while the failure is still observable.
    failure_device_witness INTERRUPTED | tee -a "$failure_receipt"
  fi
  echo "::error::$3 failed, or a test was skipped"
  exit 1
 fi
}
# 1. The real Android 10 permission dialog, reached from Chunks' own button.
set +e
timeout --signal=TERM --kill-after=15s 5m adb shell am instrument -w -r \
 -e class io.github.gamesbyian.chunks.Android10StoragePermissionDialogInstrumentedTest \
 io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner >"$log" 2>&1
status=$?
set -e
grep -E '^INSTRUMENTATION_STATUS: test=|^INSTRUMENTATION_STATUS_CODE:|^OK |^FAILURES' "$log" || true
fail_if_skipped_or_failed "$status" 1 "Android 10 permission dialog journey"
# 2. Capability proof with the grant now in place.
set +e
timeout --signal=TERM --kill-after=15s 8m adb shell am instrument -w -r \
 -e class io.github.gamesbyian.chunks.LocalPublicDownloadsPlaceInstrumentedTest,io.github.gamesbyian.chunks.LocalDownloadPlacePickerInstrumentedTest,io.github.gamesbyian.chunks.LocalAddDestinationContinuityInstrumentedTest,io.github.gamesbyian.chunks.LocalPlaceWriteProbeRaceInstrumentedTest \
 io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner >"$log" 2>&1
status=$?
set -e
grep -E '^INSTRUMENTATION_STATUS: (class|test)=|^INSTRUMENTATION_STATUS_CODE:|^OK |^FAILURES|^Tests run' "$log" || true
fail_if_skipped_or_failed "$status" 19 "Android 10 shared Downloads instrumentation"
# 3. The foreground download service and its notification on API 29
#    (an API 31-only builder call once crashed it here).
set +e
timeout --signal=TERM --kill-after=15s 5m adb shell am instrument -w -r \
 -e class io.github.gamesbyian.chunks.LocalEngineServiceInstrumentedTest \
 io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner >"$log" 2>&1
status=$?
set -e
grep -E '^INSTRUMENTATION_STATUS: test=|^INSTRUMENTATION_STATUS_CODE:|^OK |^FAILURES' "$log" || true
fail_if_skipped_or_failed "$status" 4 "Android 10 foreground download service"
# 4. Native resume reader must refuse FIFO/symlink/hardlink substitution on
#    actual Android 10, not only API35 or synthetic desktop test fixtures.
set +e
timeout --signal=TERM --kill-after=15s 5m adb shell am instrument -w -r \
 -e class io.github.gamesbyian.chunks.engine.LocalResumeFileReaderInstrumentedTest \
 io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner >"$log" 2>&1
status=$?
set -e
grep -E '^INSTRUMENTATION_STATUS: test=|^INSTRUMENTATION_STATUS_CODE:|^OK |^FAILURES' "$log" || true
fail_if_skipped_or_failed "$status" 2 "Android 10 pinned native resume recovery"
# 5. The app-private publication journal must also refuse a planted FIFO
#    without a blocking pathname reopen. This is independent of the native
#    resume reader and must execute on real API29 (not only API35).
set +e
timeout --signal=TERM --kill-after=15s 5m adb shell am instrument -w -r \
 -e class io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournalInstrumentedTest \
 io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner >"$log" 2>&1
status=$?
set -e
grep -E '^INSTRUMENTATION_STATUS: test=|^INSTRUMENTATION_STATUS_CODE:|^OK |^FAILURES' "$log" || true
fail_if_skipped_or_failed "$status" 2 "Android 10 pinned private journal recovery"
# 6. Actual immutable resume generations and native Remove/re-Add must hold
#    on Android 10, along with the full identity upgrade and retained v2 metainfo.
set +e
timeout --signal=TERM --kill-after=15s 8m adb shell am instrument -w -r \
 -e class io.github.gamesbyian.chunks.engine.LocalResumeEventStoreInstrumentedTest \
 io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner >"$log" 2>&1
status=$?
set -e
grep -E '^INSTRUMENTATION_STATUS: test=|^INSTRUMENTATION_STATUS_CODE:|^OK |^FAILURES' "$log" || true
fail_if_skipped_or_failed "$status" 13 "Android 10 resume migration, EXTRA synchronous retention and real native Remove"
# 7. Remote server reads must run on the API 29 runtime itself (#1779):
#    InputStream.readNBytes is API 33-only and threw NoSuchMethodError here.
set +e
timeout --signal=TERM --kill-after=15s 5m adb shell am instrument -w -r \
 -e class io.github.gamesbyian.chunks.rpc.RemoteBoundedReadsInstrumentedTest \
 io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner >"$log" 2>&1
status=$?
set -e
grep -E '^INSTRUMENTATION_STATUS: test=|^INSTRUMENTATION_STATUS_CODE:|^OK |^FAILURES' "$log" || true
fail_if_skipped_or_failed "$status" 2 "Android 10 remote bounded reads"
# 8. The real seekable proxy provider and separate recipient UID must work
# on the oldest supported platform, including revocation and write refusal.
set +e
timeout --signal=TERM --kill-after=15s 5m adb shell am instrument -w -r \
 -e class io.github.gamesbyian.chunks.LocalPayloadAccessInstrumentedTest,io.github.gamesbyian.chunks.LocalCompletedMediaFilesInstrumentedTest \
 io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner >"$log" 2>&1
status=$?
set -e
grep -E '^INSTRUMENTATION_STATUS: test=|^INSTRUMENTATION_STATUS_CODE:|^OK |^FAILURES' "$log" || true
fail_if_skipped_or_failed "$status" 5 "Android 10 exact local payload and media access" payload
# 9. Archive members are unpacked between unnamed files whose access mode is read
#    back; Os.fcntlInt is API 30-only, so Android 10 has its own way to ask.
set +e
timeout --signal=TERM --kill-after=15s 5m adb shell am instrument -w -r \
 -e class io.github.gamesbyian.chunks.LocalArchiveOutputStageInstrumentedTest,io.github.gamesbyian.chunks.LocalSevenZipWorkerInstrumentedTest \
 io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner >"$log" 2>&1
status=$?
set -e
grep -E '^INSTRUMENTATION_STATUS: test=|^INSTRUMENTATION_STATUS_CODE:|^OK |^FAILURES' "$log" || true
fail_if_skipped_or_failed "$status" 4 "Android 10 archive unpacking"
echo "CHUNKS_ANDROID10_DOWNLOADS: API 29 user tapped Allow storage access then Android's own Allow, and new Adds switched to Downloads/Chunks Downloads; legacy storage + grant let the native engine write, resume and seed there; the foreground service ran, showed its notification and Stop all paused transfers"

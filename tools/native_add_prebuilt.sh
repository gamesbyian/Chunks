#!/usr/bin/env bash
# Experimental build-once native Add runner. Proven Gradle instrumentation is unchanged.
set -euo pipefail
# Validate privacy gate before any emulator work; never print arbitrary stacks.
python3 -m unittest -q tools.test_parse_instrumentation_openwith
: "$RUNNER_TEMP" "$GITHUB_SHA" "$CHUNKS_NATIVE_ADD_SHARD_COUNT" "$CHUNKS_NATIVE_ADD_SHARD_INDEX"
dir="$RUNNER_TEMP/chunks-prebuilt"
count="$CHUNKS_NATIVE_ADD_SHARD_COUNT"
index="$CHUNKS_NATIVE_ADD_SHARD_INDEX"
[[ "$count" =~ ^[1-9][0-9]*$ && "$index" =~ ^[0-9]+$ ]] || exit 2
(( count == 2 && index < count )) || exit 2
test "$(cat "$dir/source-sha")" = "$GITHUB_SHA"
test -s "$dir/chunks-app.apk"
test -s "$dir/chunks-test.apk"
(cd "$dir" && sha256sum -c SHA256SUMS)
emulator="$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '[:space:]')"
if [[ "$emulator" != 1 ]]; then
  echo 'CHUNKS_PREBUILT_INSTRUMENT: refusing device mutations without a verified emulator'
  exit 1
fi
adb shell wm size 1080x2400
adb shell wm density 420
adb shell settings put system font_scale 1.0
# Emulators may report a hardware keyboard and then hide the soft keyboard, which makes the
# installed footer/IME journey skip (seen twice in a row on #1318). Always show the IME.
adb shell settings put secure show_ime_with_hard_keyboard 1
adb install -r -t "$dir/chunks-app.apk"
adb install -r -t "$dir/chunks-test.apk"
adb shell pm list instrumentation | grep -F \
  'instrumentation:io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner (target=io.github.gamesbyian.chunks)'

safe_focus_diagnostics() {
  # Accept only fixed test-only labels and Boolean fields. Do not print
  # logcat lines, package/window dumps or arbitrary assertion messages.
  local raw
  raw="$(timeout 5s adb logcat -d -s 'ChunksFocusWitness:I' 'ChunksMappedBacking:I' 'ChunksDiscoveryWitness:I' '*:S' 2>/dev/null)" || return 0
  printf '%s\n' "$raw" |
    grep -Eo 'CHUNKS_SAFE_DIAG (ime-focus foregroundIsChunks=(true|false|unavailable) launcherAnr=(true|false|unavailable) waitClicked=(true|false)|tool-focus tool=(zip|seeding) windowFocused=(true|false) touchMode=(true|false) entryComposed=(true|false|unavailable)|launcher-wait stage=(before-navigation|before-launch|documents-ui|folder-row|after-confirmation) count=[1-3]|watched-picker stage=(before-navigation|before-launch|roots) surface=(documents-ui|chunks|launcher|other) launcherAnr=(true|false) waitClicked=(true|false)|watched-root stage=(provider-row|folder-row|use-folder|confirm-grant) providerRow=(present|absent|unavailable) drawerOpen=(true|false) folderVisible=(true|false) childVisible=(true|false) drawerOpens=[0-2] surface=(documents-ui|chunks|launcher|system-ui|framework|permission-controller|unavailable|other) showRootsVisible=(true|false) launcherAnr=(true|false) waitClicked=(true|false))$' |
    tail -n 4 || true
  printf '%s\n' "$raw" |
    grep -Eo 'CHUNKS_SAFE_DIAG foreground-focus stage=(clipboard-uri-read|files-manifest-copy|nested-zip-review-copy|nested-zip-publish-copy|zip-keyboard-return|seeding-keyboard-return|create-hash-readback|information-clipboard-focus|information-clipboard-read|discovery-action|discovery-add-footer|discovery-open|discovery-back|discovery-reopen|discovery-enable|discovery-query|discovery-search|discovery-compare|discovery-next|discovery-review|artwork-disclosure|artwork-toggle|artwork-details) focus=(unavailable|anr-dialog|crash-dialog|none|chunks|ime|documents-ui|permission-controller|launcher|system-ui|other) anrVisible=(true|false|unavailable) activityFocused=(true|false|unavailable) anrOwner=(none|launcher|messages|chunks|other|unavailable)$' |
    awk 'NR <= 4 { print; next } { last[NR % 4] = $0 } END { for (i = (NR > 8 ? NR - 3 : 5); i <= NR; i++) print last[i % 4] }' || true
  printf '%s\n' "$raw" |
    grep -Eo 'CHUNKS_SAFE_DIAG (artwork-toggle attempted=(true|false) callbacks=[0-3]|compose-action phase=(lookup|reveal|refetch|dispatch|idle) category=(assertion|illegal-state|other) nodes=[0-3] enabled=(true|false) actionable=(true|false) dispatched=(true|false))$' |
    tail -n 6 || true
  printf '%s\n' "$raw" |
    grep -Eo 'CHUNKS_SAFE_DIAG discovery-watch stage=(entry|fixture|opt-in|baseline|new-item|privacy|revoked)
}


isolated_failed=0
# Require a real native substring gesture and the visible copy action on a clean
# installed window. The separate paired runtime witness checks Android's floating
# toolbar on both supported modern images.
clipboard_case='io.github.gamesbyian.chunks.InformationClipboardInstrumentedTest#ordinaryProseCopiesAnExactNativeSubstring'
clipboard_toolbar='io.github.gamesbyian.chunks.InformationClipboardInstrumentedTest#floatingToolbarCopiesAnExactNativeSubstring'
if (( index == 0 )); then
  clipboard_raw="$RUNNER_TEMP/chunks-native-clipboard.txt"
  clipboard_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-native-clipboard.xml"
  clipboard_adb_status=0
  timeout --kill-after=10s 120s adb shell am instrument -w -r -e class "$clipboard_case" \
    io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$clipboard_raw" 2>&1 ||
    clipboard_adb_status=$?
  clipboard_receipt_status=0
  python3 tools/parse_instrumentation_stream.py --raw "$clipboard_raw" --junit "$clipboard_junit" \
    --require-case "$clipboard_case" || clipboard_receipt_status=$?
  if (( clipboard_adb_status != 0 || clipboard_receipt_status != 0 )); then
    isolated_failed=1
    echo "CHUNKS_PREBUILT_INSTRUMENT: clipboard shard=$index adb_exit=$clipboard_adb_status receipt_exit=$clipboard_receipt_status"
    safe_focus_diagnostics
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
fi

# Preserve the established clean emulator starting conditions for the controlled
# HTTPS journey. Run the system picker after that journey on shard 0, but before
# the broad suites on both shards.
if (( index == 0 )); then
  if ! bash tools/installed_second_add_media_consent.sh; then
    isolated_failed=1
    echo 'CHUNKS_PREBUILT_INSTRUMENT: controlled media failed; preserving its receipt before independent tests'
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
fi


# Execute each real watched-folder journey once with clean app data before
# the broad invocation can accumulate activity/provider/engine state.
# Keep its exact JUnit alongside the same shard's full remaining suite;
# the final verifier requires both identities, with no skip allowance.
picker_class=io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest
if (( index == 0 )); then
  picker_method=selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview
else
  picker_method=androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation
fi
picker_case="$picker_class#$picker_method"
picker_raw="$RUNNER_TEMP/chunks-watched-picker-$index.txt"
picker_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-watched-picker-$index.xml"
set +e
timeout 180 adb shell am instrument -w -r -e class "$picker_case" \
  io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$picker_raw" 2>&1
picker_adb_status=$?
python3 tools/parse_instrumentation_stream.py --raw "$picker_raw" --junit "$picker_junit" --require-case "$picker_case"
picker_receipt_status=$?
set -e
if (( picker_adb_status != 0 || picker_receipt_status != 0 )); then
  isolated_failed=1
  echo "CHUNKS_PREBUILT_INSTRUMENT: watched-picker shard=$index adb_exit=$picker_adb_status receipt_exit=$picker_receipt_status"
  safe_focus_diagnostics
  # Close either known emulator DocumentsUI variant after preserving the picker
  # failure. Its separate task can otherwise retain focus through an app clear.
  timeout 15s adb shell am force-stop --user 0 com.google.android.documentsui
  timeout 15s adb shell am force-stop --user 0 com.android.documentsui
fi
# Same disposable emulator and exact APKs, no replay. Restore the original
# clean app starting state before the remaining independent journeys.
adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success

raw="$RUNNER_TEMP/chunks-prebuilt-status-$index.txt"
junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-chunks-prebuilt-$index.xml"
# The fixed-port witness requires a cold Local engine before it can prove
# that saving the preference does not start one. A broad shard shares the
# engine with earlier cases. Keep the exact witness in this shard's receipt.
fixed_port_case='io.github.gamesbyian.chunks.LocalPeerListeningPortInstrumentedTest#savedPortAppliesOnNextEngineStartAndTheLiveSocketStaysOnItsReadBackPort'
hardlink_case='io.github.gamesbyian.chunks.LocalEngineScreenInstrumentedTest#realHardlinkBlocksDeleteAtDispatchAndReviewWhileKeepPreservesBothNames'
if (( index == 1 )); then
  port_raw="$RUNNER_TEMP/chunks-native-fixed-port.txt"
  port_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-native-fixed-port.xml"
  port_adb_status=0
  timeout --kill-after=10s 180s adb shell am instrument -w -r -e class "$fixed_port_case" \
    io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$port_raw" 2>&1 ||
    port_adb_status=$?
  port_receipt_status=0
  python3 tools/parse_instrumentation_stream.py --raw "$port_raw" --junit "$port_junit" \
    --require-case "$fixed_port_case" || port_receipt_status=$?
  if (( port_adb_status != 0 || port_receipt_status != 0 )); then
    isolated_failed=1
    echo "CHUNKS_PREBUILT_INSTRUMENT: fixed-port adb_exit=$port_adb_status receipt_exit=$port_receipt_status"
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
  if ! bash tools/installed_local_hardlink_remove.sh \
      "app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-local-hardlink.xml"; then
    isolated_failed=1
    echo 'CHUNKS_PREBUILT_INSTRUMENT: isolated physical hardlink case failed'
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
  # #2698: a successful isolated picker/app clear has repeatedly left an
  # unrelated launcher ANR alive throughout the subsequent broad shard.
  # Test a fresh Android boot at this independent invocation boundary.
  # Preserve earlier host JUnit and screenshots; never replay any test.
  safe_focus_diagnostics
  read_boot_id() { timeout 8s adb shell cat /proc/sys/kernel/random/boot_id | tr -d '\r\n'; }
  valid_boot_id() { [[ "$1" =~ ^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$ ]]; }
  serial="$(timeout 5s adb get-serialno)"
  [[ "$serial" =~ ^emulator-[0-9]+$ ]]
  [[ "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
  before_boot="$(read_boot_id)"
  valid_boot_id "$before_boot"
  timeout --kill-after=5s 20s adb reboot
  timeout --kill-after=5s 150s adb wait-for-device
  deadline=$((SECONDS + 180))
  new_boot=0
  for ((probe=0; probe<90 && SECONDS<deadline; probe++)); do
    completed="$(timeout 8s adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r\n')" || completed=""
    candidate="$(read_boot_id 2>/dev/null)" || candidate=""
    if [[ "$completed" == 1 ]] && valid_boot_id "$candidate" && [[ "$candidate" != "$before_boot" ]]; then
      new_boot=1
      break
    fi
    sleep 2
  done
  if (( ! new_boot )); then
    echo 'CHUNKS_NATIVE_ISOLATION: no fresh completed Android boot' >&2
    exit 1
  fi
  [[ "$(timeout 5s adb get-serialno)" == "$serial" ]]
  [[ "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
  # The exact same installed pair remains in use; only the independent
  # broad invocation receives a new OS process lifetime.
  adb shell pm list instrumentation | grep -F \
    'instrumentation:io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner (target=io.github.gamesbyian.chunks)'
  echo 'CHUNKS_NATIVE_ISOLATION: shard=1 boot_id_changed=true boot_completed=true'
fi
# The exact disposable-daemon mapping method is required by its own protocol lane.
qb_mapping='io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest#qbittorrentDetailsVerifiesReadOnlyFolderAndRefusesChangedBytesAndRevokedGrant'
set +e
timeout 900 adb shell am instrument -w -r \
  -e notClass "io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest,io.github.gamesbyian.chunks.SystemFontScaleComposeInstrumentedTest,io.github.gamesbyian.chunks.InstalledRealMediaInstrumentedTest,io.github.gamesbyian.chunks.InstalledSecondAddMediaConsentInstrumentedTest,io.github.gamesbyian.chunks.snapshots.RemoteSnapshotRestoreInstalledTest,io.github.gamesbyian.chunks.snapshots.RemoteSnapshotSelectedPlaceInstalledTest,io.github.gamesbyian.chunks.LocalSpaceHoldServiceInstrumentedTest,$qb_mapping,$hardlink_case,$clipboard_case,$clipboard_toolbar,$fixed_port_case" \
  -e numShards "$count" -e shardIndex "$index" \
  io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$raw" 2>&1
adb_status=$?
python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$junit"
junit_status=$?
set -e
if (( adb_status != 0 || junit_status != 0 )); then
  state="$(timeout 5s adb get-state 2>/dev/null || true)"
  case "$state" in device|offline|unauthorized) ;; *) state=unknown ;; esac
  echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index adb_exit=$adb_status receipt_exit=$junit_status adb_state=$state"
  safe_focus_diagnostics
fi
mkdir -p "$RUNNER_TEMP/chunks-add-native-review"
# Retrying screenshot retrieval is allowed; never rerun test mutations.
for attempt in 1 2 3; do
  if adb pull /sdcard/Pictures/ChunksAddAtlas/. "$RUNNER_TEMP/chunks-add-native-review"; then
    break
  fi
  echo "CHUNKS_PREBUILT_INSTRUMENT: screenshot_pull_attempt=$attempt"
  sleep 3
done
if (( adb_status != 0 || junit_status != 0 )); then
  echo "CHUNKS_PREBUILT_INSTRUMENT: actual instrumentation failed; examine JUnit receipt"
  exit 1
fi
if (( isolated_failed )); then
  echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index completed broad tests with a retained isolated failure"
  exit 1
fi
echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index completed with real JUnit and screenshots"

 |
    tail -n 7 || true
  printf '%s\n' "$raw" |
    grep -Eo 'CHUNKS_SAFE_DIAG clipboard-checkpoint (case=archive stage=before-copy|case=mapping stage=(before-copy|readback)) activityFocused=(true|false) otherAppWindowFocused=(true|false) windowKind=(none|test-activity|clipboard-overlay|systemui|launcher|other|unavailable)
}


isolated_failed=0
# Require a real native substring gesture and the visible copy action on a clean
# installed window. The separate paired runtime witness checks Android's floating
# toolbar on both supported modern images.
clipboard_case='io.github.gamesbyian.chunks.InformationClipboardInstrumentedTest#ordinaryProseCopiesAnExactNativeSubstring'
clipboard_toolbar='io.github.gamesbyian.chunks.InformationClipboardInstrumentedTest#floatingToolbarCopiesAnExactNativeSubstring'
if (( index == 0 )); then
  clipboard_raw="$RUNNER_TEMP/chunks-native-clipboard.txt"
  clipboard_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-native-clipboard.xml"
  clipboard_adb_status=0
  timeout --kill-after=10s 120s adb shell am instrument -w -r -e class "$clipboard_case" \
    io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$clipboard_raw" 2>&1 ||
    clipboard_adb_status=$?
  clipboard_receipt_status=0
  python3 tools/parse_instrumentation_stream.py --raw "$clipboard_raw" --junit "$clipboard_junit" \
    --require-case "$clipboard_case" || clipboard_receipt_status=$?
  if (( clipboard_adb_status != 0 || clipboard_receipt_status != 0 )); then
    isolated_failed=1
    echo "CHUNKS_PREBUILT_INSTRUMENT: clipboard shard=$index adb_exit=$clipboard_adb_status receipt_exit=$clipboard_receipt_status"
    safe_focus_diagnostics
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
fi

# Preserve the established clean emulator starting conditions for the controlled
# HTTPS journey. Run the system picker after that journey on shard 0, but before
# the broad suites on both shards.
if (( index == 0 )); then
  if ! bash tools/installed_second_add_media_consent.sh; then
    isolated_failed=1
    echo 'CHUNKS_PREBUILT_INSTRUMENT: controlled media failed; preserving its receipt before independent tests'
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
fi


# Execute each real watched-folder journey once with clean app data before
# the broad invocation can accumulate activity/provider/engine state.
# Keep its exact JUnit alongside the same shard's full remaining suite;
# the final verifier requires both identities, with no skip allowance.
picker_class=io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest
if (( index == 0 )); then
  picker_method=selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview
else
  picker_method=androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation
fi
picker_case="$picker_class#$picker_method"
picker_raw="$RUNNER_TEMP/chunks-watched-picker-$index.txt"
picker_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-watched-picker-$index.xml"
set +e
timeout 180 adb shell am instrument -w -r -e class "$picker_case" \
  io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$picker_raw" 2>&1
picker_adb_status=$?
python3 tools/parse_instrumentation_stream.py --raw "$picker_raw" --junit "$picker_junit" --require-case "$picker_case"
picker_receipt_status=$?
set -e
if (( picker_adb_status != 0 || picker_receipt_status != 0 )); then
  isolated_failed=1
  echo "CHUNKS_PREBUILT_INSTRUMENT: watched-picker shard=$index adb_exit=$picker_adb_status receipt_exit=$picker_receipt_status"
  safe_focus_diagnostics
  # Close either known emulator DocumentsUI variant after preserving the picker
  # failure. Its separate task can otherwise retain focus through an app clear.
  timeout 15s adb shell am force-stop --user 0 com.google.android.documentsui
  timeout 15s adb shell am force-stop --user 0 com.android.documentsui
fi
# Same disposable emulator and exact APKs, no replay. Restore the original
# clean app starting state before the remaining independent journeys.
adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success

raw="$RUNNER_TEMP/chunks-prebuilt-status-$index.txt"
junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-chunks-prebuilt-$index.xml"
# The fixed-port witness requires a cold Local engine before it can prove
# that saving the preference does not start one. A broad shard shares the
# engine with earlier cases. Keep the exact witness in this shard's receipt.
fixed_port_case='io.github.gamesbyian.chunks.LocalPeerListeningPortInstrumentedTest#savedPortAppliesOnNextEngineStartAndTheLiveSocketStaysOnItsReadBackPort'
hardlink_case='io.github.gamesbyian.chunks.LocalEngineScreenInstrumentedTest#realHardlinkBlocksDeleteAtDispatchAndReviewWhileKeepPreservesBothNames'
if (( index == 1 )); then
  port_raw="$RUNNER_TEMP/chunks-native-fixed-port.txt"
  port_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-native-fixed-port.xml"
  port_adb_status=0
  timeout --kill-after=10s 180s adb shell am instrument -w -r -e class "$fixed_port_case" \
    io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$port_raw" 2>&1 ||
    port_adb_status=$?
  port_receipt_status=0
  python3 tools/parse_instrumentation_stream.py --raw "$port_raw" --junit "$port_junit" \
    --require-case "$fixed_port_case" || port_receipt_status=$?
  if (( port_adb_status != 0 || port_receipt_status != 0 )); then
    isolated_failed=1
    echo "CHUNKS_PREBUILT_INSTRUMENT: fixed-port adb_exit=$port_adb_status receipt_exit=$port_receipt_status"
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
  if ! bash tools/installed_local_hardlink_remove.sh \
      "app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-local-hardlink.xml"; then
    isolated_failed=1
    echo 'CHUNKS_PREBUILT_INSTRUMENT: isolated physical hardlink case failed'
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
  # #2698: a successful isolated picker/app clear has repeatedly left an
  # unrelated launcher ANR alive throughout the subsequent broad shard.
  # Test a fresh Android boot at this independent invocation boundary.
  # Preserve earlier host JUnit and screenshots; never replay any test.
  safe_focus_diagnostics
  read_boot_id() { timeout 8s adb shell cat /proc/sys/kernel/random/boot_id | tr -d '\r\n'; }
  valid_boot_id() { [[ "$1" =~ ^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$ ]]; }
  serial="$(timeout 5s adb get-serialno)"
  [[ "$serial" =~ ^emulator-[0-9]+$ ]]
  [[ "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
  before_boot="$(read_boot_id)"
  valid_boot_id "$before_boot"
  timeout --kill-after=5s 20s adb reboot
  timeout --kill-after=5s 150s adb wait-for-device
  deadline=$((SECONDS + 180))
  new_boot=0
  for ((probe=0; probe<90 && SECONDS<deadline; probe++)); do
    completed="$(timeout 8s adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r\n')" || completed=""
    candidate="$(read_boot_id 2>/dev/null)" || candidate=""
    if [[ "$completed" == 1 ]] && valid_boot_id "$candidate" && [[ "$candidate" != "$before_boot" ]]; then
      new_boot=1
      break
    fi
    sleep 2
  done
  if (( ! new_boot )); then
    echo 'CHUNKS_NATIVE_ISOLATION: no fresh completed Android boot' >&2
    exit 1
  fi
  [[ "$(timeout 5s adb get-serialno)" == "$serial" ]]
  [[ "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
  # The exact same installed pair remains in use; only the independent
  # broad invocation receives a new OS process lifetime.
  adb shell pm list instrumentation | grep -F \
    'instrumentation:io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner (target=io.github.gamesbyian.chunks)'
  echo 'CHUNKS_NATIVE_ISOLATION: shard=1 boot_id_changed=true boot_completed=true'
fi
# The exact disposable-daemon mapping method is required by its own protocol lane.
qb_mapping='io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest#qbittorrentDetailsVerifiesReadOnlyFolderAndRefusesChangedBytesAndRevokedGrant'
set +e
timeout 900 adb shell am instrument -w -r \
  -e notClass "io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest,io.github.gamesbyian.chunks.SystemFontScaleComposeInstrumentedTest,io.github.gamesbyian.chunks.InstalledRealMediaInstrumentedTest,io.github.gamesbyian.chunks.InstalledSecondAddMediaConsentInstrumentedTest,io.github.gamesbyian.chunks.snapshots.RemoteSnapshotRestoreInstalledTest,io.github.gamesbyian.chunks.snapshots.RemoteSnapshotSelectedPlaceInstalledTest,io.github.gamesbyian.chunks.LocalSpaceHoldServiceInstrumentedTest,$qb_mapping,$hardlink_case,$clipboard_case,$clipboard_toolbar,$fixed_port_case" \
  -e numShards "$count" -e shardIndex "$index" \
  io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$raw" 2>&1
adb_status=$?
python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$junit"
junit_status=$?
set -e
if (( adb_status != 0 || junit_status != 0 )); then
  state="$(timeout 5s adb get-state 2>/dev/null || true)"
  case "$state" in device|offline|unauthorized) ;; *) state=unknown ;; esac
  echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index adb_exit=$adb_status receipt_exit=$junit_status adb_state=$state"
  safe_focus_diagnostics
fi
mkdir -p "$RUNNER_TEMP/chunks-add-native-review"
# Retrying screenshot retrieval is allowed; never rerun test mutations.
for attempt in 1 2 3; do
  if adb pull /sdcard/Pictures/ChunksAddAtlas/. "$RUNNER_TEMP/chunks-add-native-review"; then
    break
  fi
  echo "CHUNKS_PREBUILT_INSTRUMENT: screenshot_pull_attempt=$attempt"
  sleep 3
done
if (( adb_status != 0 || junit_status != 0 )); then
  echo "CHUNKS_PREBUILT_INSTRUMENT: actual instrumentation failed; examine JUnit receipt"
  exit 1
fi
if (( isolated_failed )); then
  echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index completed broad tests with a retained isolated failure"
  exit 1
fi
echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index completed with real JUnit and screenshots"

 |
    tail -n 3 || true
  printf '%s\n' "$raw" |
    grep -Eo 'CHUNKS_SAFE_DIAG local-backing (stage=(first|second) device_match=(true|false) inode_match=(true|false) exclusive=(true|false) timestamps_match=(true|false) proof=(true|false)|comparison device_same=(true|false) inode_same=(true|false) size_same=(true|false) modified_same=(true|false) changed_same=(true|false))
}


isolated_failed=0
# Require a real native substring gesture and the visible copy action on a clean
# installed window. The separate paired runtime witness checks Android's floating
# toolbar on both supported modern images.
clipboard_case='io.github.gamesbyian.chunks.InformationClipboardInstrumentedTest#ordinaryProseCopiesAnExactNativeSubstring'
clipboard_toolbar='io.github.gamesbyian.chunks.InformationClipboardInstrumentedTest#floatingToolbarCopiesAnExactNativeSubstring'
if (( index == 0 )); then
  clipboard_raw="$RUNNER_TEMP/chunks-native-clipboard.txt"
  clipboard_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-native-clipboard.xml"
  clipboard_adb_status=0
  timeout --kill-after=10s 120s adb shell am instrument -w -r -e class "$clipboard_case" \
    io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$clipboard_raw" 2>&1 ||
    clipboard_adb_status=$?
  clipboard_receipt_status=0
  python3 tools/parse_instrumentation_stream.py --raw "$clipboard_raw" --junit "$clipboard_junit" \
    --require-case "$clipboard_case" || clipboard_receipt_status=$?
  if (( clipboard_adb_status != 0 || clipboard_receipt_status != 0 )); then
    isolated_failed=1
    echo "CHUNKS_PREBUILT_INSTRUMENT: clipboard shard=$index adb_exit=$clipboard_adb_status receipt_exit=$clipboard_receipt_status"
    safe_focus_diagnostics
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
fi

# Preserve the established clean emulator starting conditions for the controlled
# HTTPS journey. Run the system picker after that journey on shard 0, but before
# the broad suites on both shards.
if (( index == 0 )); then
  if ! bash tools/installed_second_add_media_consent.sh; then
    isolated_failed=1
    echo 'CHUNKS_PREBUILT_INSTRUMENT: controlled media failed; preserving its receipt before independent tests'
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
fi


# Execute each real watched-folder journey once with clean app data before
# the broad invocation can accumulate activity/provider/engine state.
# Keep its exact JUnit alongside the same shard's full remaining suite;
# the final verifier requires both identities, with no skip allowance.
picker_class=io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest
if (( index == 0 )); then
  picker_method=selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview
else
  picker_method=androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation
fi
picker_case="$picker_class#$picker_method"
picker_raw="$RUNNER_TEMP/chunks-watched-picker-$index.txt"
picker_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-watched-picker-$index.xml"
set +e
timeout 180 adb shell am instrument -w -r -e class "$picker_case" \
  io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$picker_raw" 2>&1
picker_adb_status=$?
python3 tools/parse_instrumentation_stream.py --raw "$picker_raw" --junit "$picker_junit" --require-case "$picker_case"
picker_receipt_status=$?
set -e
if (( picker_adb_status != 0 || picker_receipt_status != 0 )); then
  isolated_failed=1
  echo "CHUNKS_PREBUILT_INSTRUMENT: watched-picker shard=$index adb_exit=$picker_adb_status receipt_exit=$picker_receipt_status"
  safe_focus_diagnostics
  # Close either known emulator DocumentsUI variant after preserving the picker
  # failure. Its separate task can otherwise retain focus through an app clear.
  timeout 15s adb shell am force-stop --user 0 com.google.android.documentsui
  timeout 15s adb shell am force-stop --user 0 com.android.documentsui
fi
# Same disposable emulator and exact APKs, no replay. Restore the original
# clean app starting state before the remaining independent journeys.
adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success

raw="$RUNNER_TEMP/chunks-prebuilt-status-$index.txt"
junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-chunks-prebuilt-$index.xml"
# The fixed-port witness requires a cold Local engine before it can prove
# that saving the preference does not start one. A broad shard shares the
# engine with earlier cases. Keep the exact witness in this shard's receipt.
fixed_port_case='io.github.gamesbyian.chunks.LocalPeerListeningPortInstrumentedTest#savedPortAppliesOnNextEngineStartAndTheLiveSocketStaysOnItsReadBackPort'
hardlink_case='io.github.gamesbyian.chunks.LocalEngineScreenInstrumentedTest#realHardlinkBlocksDeleteAtDispatchAndReviewWhileKeepPreservesBothNames'
if (( index == 1 )); then
  port_raw="$RUNNER_TEMP/chunks-native-fixed-port.txt"
  port_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-native-fixed-port.xml"
  port_adb_status=0
  timeout --kill-after=10s 180s adb shell am instrument -w -r -e class "$fixed_port_case" \
    io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$port_raw" 2>&1 ||
    port_adb_status=$?
  port_receipt_status=0
  python3 tools/parse_instrumentation_stream.py --raw "$port_raw" --junit "$port_junit" \
    --require-case "$fixed_port_case" || port_receipt_status=$?
  if (( port_adb_status != 0 || port_receipt_status != 0 )); then
    isolated_failed=1
    echo "CHUNKS_PREBUILT_INSTRUMENT: fixed-port adb_exit=$port_adb_status receipt_exit=$port_receipt_status"
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
  if ! bash tools/installed_local_hardlink_remove.sh \
      "app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-local-hardlink.xml"; then
    isolated_failed=1
    echo 'CHUNKS_PREBUILT_INSTRUMENT: isolated physical hardlink case failed'
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
  # #2698: a successful isolated picker/app clear has repeatedly left an
  # unrelated launcher ANR alive throughout the subsequent broad shard.
  # Test a fresh Android boot at this independent invocation boundary.
  # Preserve earlier host JUnit and screenshots; never replay any test.
  safe_focus_diagnostics
  read_boot_id() { timeout 8s adb shell cat /proc/sys/kernel/random/boot_id | tr -d '\r\n'; }
  valid_boot_id() { [[ "$1" =~ ^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$ ]]; }
  serial="$(timeout 5s adb get-serialno)"
  [[ "$serial" =~ ^emulator-[0-9]+$ ]]
  [[ "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
  before_boot="$(read_boot_id)"
  valid_boot_id "$before_boot"
  timeout --kill-after=5s 20s adb reboot
  timeout --kill-after=5s 150s adb wait-for-device
  deadline=$((SECONDS + 180))
  new_boot=0
  for ((probe=0; probe<90 && SECONDS<deadline; probe++)); do
    completed="$(timeout 8s adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r\n')" || completed=""
    candidate="$(read_boot_id 2>/dev/null)" || candidate=""
    if [[ "$completed" == 1 ]] && valid_boot_id "$candidate" && [[ "$candidate" != "$before_boot" ]]; then
      new_boot=1
      break
    fi
    sleep 2
  done
  if (( ! new_boot )); then
    echo 'CHUNKS_NATIVE_ISOLATION: no fresh completed Android boot' >&2
    exit 1
  fi
  [[ "$(timeout 5s adb get-serialno)" == "$serial" ]]
  [[ "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
  # The exact same installed pair remains in use; only the independent
  # broad invocation receives a new OS process lifetime.
  adb shell pm list instrumentation | grep -F \
    'instrumentation:io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner (target=io.github.gamesbyian.chunks)'
  echo 'CHUNKS_NATIVE_ISOLATION: shard=1 boot_id_changed=true boot_completed=true'
fi
# The exact disposable-daemon mapping method is required by its own protocol lane.
qb_mapping='io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest#qbittorrentDetailsVerifiesReadOnlyFolderAndRefusesChangedBytesAndRevokedGrant'
set +e
timeout 900 adb shell am instrument -w -r \
  -e notClass "io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest,io.github.gamesbyian.chunks.SystemFontScaleComposeInstrumentedTest,io.github.gamesbyian.chunks.InstalledRealMediaInstrumentedTest,io.github.gamesbyian.chunks.InstalledSecondAddMediaConsentInstrumentedTest,io.github.gamesbyian.chunks.snapshots.RemoteSnapshotRestoreInstalledTest,io.github.gamesbyian.chunks.snapshots.RemoteSnapshotSelectedPlaceInstalledTest,io.github.gamesbyian.chunks.LocalSpaceHoldServiceInstrumentedTest,$qb_mapping,$hardlink_case,$clipboard_case,$clipboard_toolbar,$fixed_port_case" \
  -e numShards "$count" -e shardIndex "$index" \
  io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$raw" 2>&1
adb_status=$?
python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$junit"
junit_status=$?
set -e
if (( adb_status != 0 || junit_status != 0 )); then
  state="$(timeout 5s adb get-state 2>/dev/null || true)"
  case "$state" in device|offline|unauthorized) ;; *) state=unknown ;; esac
  echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index adb_exit=$adb_status receipt_exit=$junit_status adb_state=$state"
  safe_focus_diagnostics
fi
mkdir -p "$RUNNER_TEMP/chunks-add-native-review"
# Retrying screenshot retrieval is allowed; never rerun test mutations.
for attempt in 1 2 3; do
  if adb pull /sdcard/Pictures/ChunksAddAtlas/. "$RUNNER_TEMP/chunks-add-native-review"; then
    break
  fi
  echo "CHUNKS_PREBUILT_INSTRUMENT: screenshot_pull_attempt=$attempt"
  sleep 3
done
if (( adb_status != 0 || junit_status != 0 )); then
  echo "CHUNKS_PREBUILT_INSTRUMENT: actual instrumentation failed; examine JUnit receipt"
  exit 1
fi
if (( isolated_failed )); then
  echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index completed broad tests with a retained isolated failure"
  exit 1
fi
echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index completed with real JUnit and screenshots"

 |
    tail -n 3 || true
}


isolated_failed=0
# Require a real native substring gesture and the visible copy action on a clean
# installed window. The separate paired runtime witness checks Android's floating
# toolbar on both supported modern images.
clipboard_case='io.github.gamesbyian.chunks.InformationClipboardInstrumentedTest#ordinaryProseCopiesAnExactNativeSubstring'
clipboard_toolbar='io.github.gamesbyian.chunks.InformationClipboardInstrumentedTest#floatingToolbarCopiesAnExactNativeSubstring'
if (( index == 0 )); then
  clipboard_raw="$RUNNER_TEMP/chunks-native-clipboard.txt"
  clipboard_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-native-clipboard.xml"
  clipboard_adb_status=0
  timeout --kill-after=10s 120s adb shell am instrument -w -r -e class "$clipboard_case" \
    io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$clipboard_raw" 2>&1 ||
    clipboard_adb_status=$?
  clipboard_receipt_status=0
  python3 tools/parse_instrumentation_stream.py --raw "$clipboard_raw" --junit "$clipboard_junit" \
    --require-case "$clipboard_case" || clipboard_receipt_status=$?
  if (( clipboard_adb_status != 0 || clipboard_receipt_status != 0 )); then
    isolated_failed=1
    echo "CHUNKS_PREBUILT_INSTRUMENT: clipboard shard=$index adb_exit=$clipboard_adb_status receipt_exit=$clipboard_receipt_status"
    safe_focus_diagnostics
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
fi

# Preserve the established clean emulator starting conditions for the controlled
# HTTPS journey. Run the system picker after that journey on shard 0, but before
# the broad suites on both shards.
if (( index == 0 )); then
  if ! bash tools/installed_second_add_media_consent.sh; then
    isolated_failed=1
    echo 'CHUNKS_PREBUILT_INSTRUMENT: controlled media failed; preserving its receipt before independent tests'
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
fi


# Execute each real watched-folder journey once with clean app data before
# the broad invocation can accumulate activity/provider/engine state.
# Keep its exact JUnit alongside the same shard's full remaining suite;
# the final verifier requires both identities, with no skip allowance.
picker_class=io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest
if (( index == 0 )); then
  picker_method=selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview
else
  picker_method=androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation
fi
picker_case="$picker_class#$picker_method"
picker_raw="$RUNNER_TEMP/chunks-watched-picker-$index.txt"
picker_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-watched-picker-$index.xml"
set +e
timeout 180 adb shell am instrument -w -r -e class "$picker_case" \
  io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$picker_raw" 2>&1
picker_adb_status=$?
python3 tools/parse_instrumentation_stream.py --raw "$picker_raw" --junit "$picker_junit" --require-case "$picker_case"
picker_receipt_status=$?
set -e
if (( picker_adb_status != 0 || picker_receipt_status != 0 )); then
  isolated_failed=1
  echo "CHUNKS_PREBUILT_INSTRUMENT: watched-picker shard=$index adb_exit=$picker_adb_status receipt_exit=$picker_receipt_status"
  safe_focus_diagnostics
  # Close either known emulator DocumentsUI variant after preserving the picker
  # failure. Its separate task can otherwise retain focus through an app clear.
  timeout 15s adb shell am force-stop --user 0 com.google.android.documentsui
  timeout 15s adb shell am force-stop --user 0 com.android.documentsui
fi
# Same disposable emulator and exact APKs, no replay. Restore the original
# clean app starting state before the remaining independent journeys.
adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success

raw="$RUNNER_TEMP/chunks-prebuilt-status-$index.txt"
junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-chunks-prebuilt-$index.xml"
# The fixed-port witness requires a cold Local engine before it can prove
# that saving the preference does not start one. A broad shard shares the
# engine with earlier cases. Keep the exact witness in this shard's receipt.
fixed_port_case='io.github.gamesbyian.chunks.LocalPeerListeningPortInstrumentedTest#savedPortAppliesOnNextEngineStartAndTheLiveSocketStaysOnItsReadBackPort'
hardlink_case='io.github.gamesbyian.chunks.LocalEngineScreenInstrumentedTest#realHardlinkBlocksDeleteAtDispatchAndReviewWhileKeepPreservesBothNames'
if (( index == 1 )); then
  port_raw="$RUNNER_TEMP/chunks-native-fixed-port.txt"
  port_junit="app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-native-fixed-port.xml"
  port_adb_status=0
  timeout --kill-after=10s 180s adb shell am instrument -w -r -e class "$fixed_port_case" \
    io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$port_raw" 2>&1 ||
    port_adb_status=$?
  port_receipt_status=0
  python3 tools/parse_instrumentation_stream.py --raw "$port_raw" --junit "$port_junit" \
    --require-case "$fixed_port_case" || port_receipt_status=$?
  if (( port_adb_status != 0 || port_receipt_status != 0 )); then
    isolated_failed=1
    echo "CHUNKS_PREBUILT_INSTRUMENT: fixed-port adb_exit=$port_adb_status receipt_exit=$port_receipt_status"
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
  if ! bash tools/installed_local_hardlink_remove.sh \
      "app/build/outputs/androidTest-results/connected/prebuilt-shard-$index/TEST-local-hardlink.xml"; then
    isolated_failed=1
    echo 'CHUNKS_PREBUILT_INSTRUMENT: isolated physical hardlink case failed'
  fi
  adb shell pm clear --user 0 io.github.gamesbyian.chunks | grep -Fx Success
  # #2698: a successful isolated picker/app clear has repeatedly left an
  # unrelated launcher ANR alive throughout the subsequent broad shard.
  # Test a fresh Android boot at this independent invocation boundary.
  # Preserve earlier host JUnit and screenshots; never replay any test.
  safe_focus_diagnostics
  read_boot_id() { timeout 8s adb shell cat /proc/sys/kernel/random/boot_id | tr -d '\r\n'; }
  valid_boot_id() { [[ "$1" =~ ^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$ ]]; }
  serial="$(timeout 5s adb get-serialno)"
  [[ "$serial" =~ ^emulator-[0-9]+$ ]]
  [[ "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
  before_boot="$(read_boot_id)"
  valid_boot_id "$before_boot"
  timeout --kill-after=5s 20s adb reboot
  timeout --kill-after=5s 150s adb wait-for-device
  deadline=$((SECONDS + 180))
  new_boot=0
  for ((probe=0; probe<90 && SECONDS<deadline; probe++)); do
    completed="$(timeout 8s adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r\n')" || completed=""
    candidate="$(read_boot_id 2>/dev/null)" || candidate=""
    if [[ "$completed" == 1 ]] && valid_boot_id "$candidate" && [[ "$candidate" != "$before_boot" ]]; then
      new_boot=1
      break
    fi
    sleep 2
  done
  if (( ! new_boot )); then
    echo 'CHUNKS_NATIVE_ISOLATION: no fresh completed Android boot' >&2
    exit 1
  fi
  [[ "$(timeout 5s adb get-serialno)" == "$serial" ]]
  [[ "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
  # The exact same installed pair remains in use; only the independent
  # broad invocation receives a new OS process lifetime.
  adb shell pm list instrumentation | grep -F \
    'instrumentation:io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner (target=io.github.gamesbyian.chunks)'
  echo 'CHUNKS_NATIVE_ISOLATION: shard=1 boot_id_changed=true boot_completed=true'
fi
# The exact disposable-daemon mapping method is required by its own protocol lane.
qb_mapping='io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest#qbittorrentDetailsVerifiesReadOnlyFolderAndRefusesChangedBytesAndRevokedGrant'
set +e
timeout 900 adb shell am instrument -w -r \
  -e notClass "io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest,io.github.gamesbyian.chunks.SystemFontScaleComposeInstrumentedTest,io.github.gamesbyian.chunks.InstalledRealMediaInstrumentedTest,io.github.gamesbyian.chunks.InstalledSecondAddMediaConsentInstrumentedTest,io.github.gamesbyian.chunks.snapshots.RemoteSnapshotRestoreInstalledTest,io.github.gamesbyian.chunks.snapshots.RemoteSnapshotSelectedPlaceInstalledTest,io.github.gamesbyian.chunks.LocalSpaceHoldServiceInstrumentedTest,$qb_mapping,$hardlink_case,$clipboard_case,$clipboard_toolbar,$fixed_port_case" \
  -e numShards "$count" -e shardIndex "$index" \
  io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner > "$raw" 2>&1
adb_status=$?
python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$junit"
junit_status=$?
set -e
if (( adb_status != 0 || junit_status != 0 )); then
  state="$(timeout 5s adb get-state 2>/dev/null || true)"
  case "$state" in device|offline|unauthorized) ;; *) state=unknown ;; esac
  echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index adb_exit=$adb_status receipt_exit=$junit_status adb_state=$state"
  safe_focus_diagnostics
fi
mkdir -p "$RUNNER_TEMP/chunks-add-native-review"
# Retrying screenshot retrieval is allowed; never rerun test mutations.
for attempt in 1 2 3; do
  if adb pull /sdcard/Pictures/ChunksAddAtlas/. "$RUNNER_TEMP/chunks-add-native-review"; then
    break
  fi
  echo "CHUNKS_PREBUILT_INSTRUMENT: screenshot_pull_attempt=$attempt"
  sleep 3
done
if (( adb_status != 0 || junit_status != 0 )); then
  echo "CHUNKS_PREBUILT_INSTRUMENT: actual instrumentation failed; examine JUnit receipt"
  exit 1
fi
if (( isolated_failed )); then
  echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index completed broad tests with a retained isolated failure"
  exit 1
fi
echo "CHUNKS_PREBUILT_INSTRUMENT: shard=$index completed with real JUnit and screenshots"


#!/usr/bin/env bash
# Sourced by disposable installed runners under set -euo pipefail. Invoke
# directly, never as a conditional (which disables errexit inside functions).
read_boot_id() { timeout 8s adb shell cat /proc/sys/kernel/random/boot_id | tr -d '\r\n'; }
valid_boot_id() { [[ "$1" =~ ^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$ ]]; }

require_fresh_emulator_boot() {
  local serial qemu before_boot deadline new_boot probe completed candidate
  serial="$(timeout 5s adb get-serialno)"
  [[ "$serial" =~ ^emulator-[0-9]+$ ]]
  [[ -z "${ANDROID_SERIAL:-}" || "$ANDROID_SERIAL" == "$serial" ]]
  # Pin reconnect and all subsequent probes to the selected guest.
  local -x ANDROID_SERIAL="$serial"
  qemu="$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')"
  [[ "$qemu" == 1 ]]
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
    echo 'CHUNKS_EMULATOR: no fresh completed Android boot' >&2
    exit 1
  fi
  candidate="$(timeout 5s adb get-serialno)"
  [[ "$candidate" == "$serial" ]]
  qemu="$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r\n')"
  [[ "$qemu" == 1 ]]
  # The same installed pair remains in use after the guest restart.
  timeout 10s adb shell pm list instrumentation | grep -F \
    'instrumentation:io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner (target=io.github.gamesbyian.chunks)'
}

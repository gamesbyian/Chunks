#!/usr/bin/env bash
# Explicit physical-handset install preflight for a verified Chunks debug APK.
# No server login, screenshots, application data, logcat or torrent mutations.
set -euo pipefail

inspect_only=0
if [[ "${1:-}" == "--verify-installed" ]]; then
    inspect_only=1
    shift
fi
if [[ $# -ne 1 ]]; then
    echo "Usage: bash tools/physical_android_preflight.sh [--verify-installed] /path/to/chunks-debug.apk" >&2
    exit 2
fi

for tool in adb sha256sum; do
    command -v "$tool" >/dev/null 2>&1 || {
        echo "Required program unavailable: $tool" >&2
        exit 2
    }
done

apk="$1"
[[ -s "$apk" && "$(basename "$apk")" == "chunks-debug.apk" ]] || {
    echo "Expected the extracted nonempty chunks-debug.apk" >&2
    exit 2
}
folder="$(cd "$(dirname "$apk")" && pwd -P)"
apk="$folder/chunks-debug.apk"
receipt="$folder/CHUNKS-BUILD-SHA256.txt"
[[ -s "$receipt" ]] || {
    echo "Missing the matching CHUNKS-BUILD-SHA256.txt from the Actions artifact" >&2
    exit 2
}

# Restrict the checksum to the one expected filename. Do not execute any
# arbitrary path entries from an untrusted checksum manifest.
first_line="$(head -n 1 "$receipt")"
if [[ ! "$first_line" =~ ^([[:xdigit:]]{64})[[:space:]][[:space:]]chunks-debug\.apk$ ]]; then
    echo "Unexpected APK checksum receipt format" >&2
    exit 2
fi
expected_hash="${BASH_REMATCH[1],,}"
actual_hash="$(sha256sum "$apk" | cut -d ' ' -f 1)"
[[ "$actual_hash" == "$expected_hash" ]] || {
    echo "APK SHA-256 differs from its build receipt: refusing installation" >&2
    exit 1
}

# Validate cardinality before shell substitution can discard a trailing empty value.
built_commit="$(awk '/^# built_commit=/ { count++; sub(/^# built_commit=/, ""); print }
    END { if (count != 1) exit 1 }' "$receipt")" || {
    echo "Expected exactly one build commit in receipt" >&2
    exit 2
}
[[ "$built_commit" =~ ^[[:xdigit:]]{40}$ ]] || {
    echo "Missing or invalid checked-out build commit in receipt" >&2
    exit 2
}

if [[ -v CHUNKS_EXPECTED_COMMIT && "${CHUNKS_EXPECTED_COMMIT,,}" != "${built_commit,,}" ]]; then
    echo "Build receipt does not match the requested full commit" >&2
    exit 1
fi

adb_command=(adb)
if [[ -n "${ADB_SERIAL:-}" ]]; then
    adb_command+=(-s "$ADB_SERIAL")
else
    # Count and select in the same snapshot, then pin every subsequent command
    # to that serial. An unscoped adb install could target another handset if
    # attachments change after enumeration.
    # Process substitutions do not propagate their producer's exit status.
    # A failed adb device inventory can still print a plausible serial.
    devices_output="$(adb devices)" || {
        echo "adb devices failed: refusing device selection" >&2
        exit 2
    }
    attached_serials=()
    while read -r serial state _; do
        if [[ "$state" == "device" && -n "$serial" ]]; then
            attached_serials+=("$serial")
        fi
    done <<< "$devices_output"
    [[ "${#attached_serials[@]}" -eq 1 ]] || {
        echo "Connect exactly one authorized physical Android device, or set ADB_SERIAL" >&2
        exit 2
    }
    adb_command+=(-s "${attached_serials[0]}")
fi
# Comparing text inside [[ ... ]] discards the command-substitution exit
# status. Require a successful adb response as well as the exact state.
device_state="$("${adb_command[@]}" get-state | tr -d '\r\n')" || {
    echo "adb get-state failed: refusing device selection" >&2
    exit 2
}
[[ "$device_state" == "device" ]] || {
    echo "The selected device is not authorized for adb" >&2
    exit 2
}

# This guard prevents an API35 emulator run from being mislabeled as physical
# acceptance. It is a preflight check, not tamper-resistant attestation.
qemu="$("${adb_command[@]}" shell getprop ro.kernel.qemu | tr -d '\r\n')"
boot_qemu="$("${adb_command[@]}" shell getprop ro.boot.qemu | tr -d '\r\n')"
if [[ "$qemu" == "1" || "$boot_qemu" == "1" ]]; then
    echo "Emulator detected: this command is reserved for a physical handset" >&2
    exit 1
fi

sdk="$("${adb_command[@]}" shell getprop ro.build.version.sdk | tr -d '\r\n')"
release="$("${adb_command[@]}" shell getprop ro.build.version.release | tr -d '\r\n')"
model="$("${adb_command[@]}" shell getprop ro.product.model | tr -d '\r\n')"
[[ "$sdk" =~ ^[0-9]+$ ]] || {
    echo "Could not read Android API level" >&2
    exit 1
}

abi="$("${adb_command[@]}" shell getprop ro.product.cpu.abi | tr -d '\r')"
[[ "$abi" =~ ^[a-zA-Z0-9_-]+$ ]] || { echo "Missing or ambiguous primary ABI" >&2; exit 1; }
if [[ "${CHUNKS_REQUIRE_ARM64:-0}" != 0 ]]; then
    [[ "$CHUNKS_REQUIRE_ARM64" == 1 && "$abi" == arm64-v8a ]] || {
        echo "ARM64 preflight requires an arm64-v8a primary ABI" >&2
        exit 1
    }
fi

# An ARM64 device need not use a 16 KiB kernel. Bind any such claim to readback.
page_bytes=unknown
if observed="$("${adb_command[@]}" shell getconf PAGE_SIZE 2>/dev/null | tr -d '\r')" &&
        [[ "$observed" =~ ^(4096|16384|65536)$ ]]; then
    page_bytes="$observed"
fi
if [[ "${CHUNKS_REQUIRE_16K:-0}" != 0 ]]; then
    [[ "$CHUNKS_REQUIRE_16K" == 1 && "$page_bytes" == 16384 ]] || {
        echo "16 KiB preflight requires a verified 16384-byte kernel page" >&2
        exit 1
    }
fi

if (( ! inspect_only )); then
    install_output="$("${adb_command[@]}" install -r "$apk" 2>&1)" || {
        echo "adb install failed; installation was not verified" >&2
        exit 1
    }
    # Older adb variants can return zero when the package manager reports failure.
    # Require a genuine Success line, not merely command exit status.
    if ! printf '%s\n' "$install_output" | tr -d '\r' | grep -qx 'Success'; then
        echo "adb did not report successful installation: refusing acceptance" >&2
        exit 1
    fi
fi

# Consume all of dumpsys output: grep -m 1 can close the pipe early, causing
# a healthy adb producer to receive SIGPIPE under pipefail. Multiple distinct
# package versions are ambiguous and must not certify the installed APK.
installed_version="$("${adb_command[@]}" shell dumpsys package io.github.gamesbyian.chunks |
    grep -o 'versionName=[^[:space:]]*' | cut -d = -f 2 | sort -u)"
expected_version="0.1.0-dev+${built_commit:0:12}"
[[ "$installed_version" == "$expected_version" ]] || {
    echo "Installed Chunks version does not match the built checkout: refusing to record success" >&2
    exit 1
}
# Version names alone cannot distinguish two builds of the same commit.
# Reject splits, duplicate paths and unsafe remote shell arguments.
package_path="$("${adb_command[@]}" shell pm path io.github.gamesbyian.chunks | tr -d '\r')"
[[ "$package_path" =~ ^package:(/data/app/[a-zA-Z0-9_~+=./-]+/base\.apk)$ && "$package_path" != *..* ]] || {
    echo "Cannot identify one installed base APK" >&2
    exit 1
}
base_apk="${BASH_REMATCH[1]}"
installed_digest="$("${adb_command[@]}" shell sha256sum "$base_apk" | tr -d '\r')"
[[ "$installed_digest" == "$actual_hash  $base_apk" ]] || {
    echo "Installed APK bytes differ from the reviewed artifact or could not be verified" >&2
    exit 1
}

if (( ! inspect_only )); then
    launch_output="$("${adb_command[@]}" shell am start -W -n io.github.gamesbyian.chunks/.MainActivity 2>&1)" || {
        echo "Android activity launch command failed" >&2
        exit 1
    }
    # An activity-start Error may be printed even if the shell returns zero.
    # Require both positive status and an exact Chunks MainActivity component.
    launch_output="$(printf '%s' "$launch_output" | tr -d '\r')"
    if ! grep -qx 'Status: ok' <<< "$launch_output" ||
       ! grep -Eq '^Activity: io\.github\.gamesbyian\.chunks/(\.MainActivity|io\.github\.gamesbyian\.chunks\.MainActivity)$' <<< "$launch_output"; then
        echo "Android did not confirm Chunks MainActivity launch: refusing acceptance" >&2
        exit 1
    fi
fi

printf 'CHUNKS_PHYSICAL_PREFLIGHT device_model=%s android=%s api=%s primary_abi=%s page_bytes=%s\n' "$model" "$release" "$sdk" "$abi" "$page_bytes"
printf 'CHUNKS_PHYSICAL_PREFLIGHT source_checkout=%s apk_sha256=%s version=%s\n' \
    "$built_commit" "$actual_hash" "$installed_version"
if (( inspect_only )); then
    echo "CHUNKS_PHYSICAL_PREFLIGHT installed APK matches at readback. No installation or launch requested."
else
    echo "CHUNKS_PHYSICAL_PREFLIGHT installation and initial launch verified."
fi
echo "NOT VERIFIED: protected Seedhost login, torrent data, DHT, seeding, Doze, FGS, SAF, accessibility or sustained lifecycle."

#!/usr/bin/env bash
# Usage: qualify-android.sh /path/to/classes.dex /path/to/7z
set -euo pipefail
dex=$(realpath "$1")
sevenzip=$(realpath "$2")
scratch=$(mktemp -d)
android_dir=
cleanup() {
    if [[ "$android_dir" =~ ^/data/local/tmp/chunks-7z\.[[:alnum:]]+$ ]]; then
        adb shell "rm -rf '$android_dir'" >/dev/null || true
    fi
    rm -rf -- "$scratch"
}
trap cleanup EXIT
cd "$scratch"

# Known public fixture password. The probe sends no user data.
password=public-synthetic-witness
python3 -c 'import random,sys; sys.stdout.buffer.write(random.Random(9).randbytes(24000))' > split.bin
"$sevenzip" a -t7z -m0=lzma2 -md=64k -mmt=1 -mhe=on -p"$password" -v10k split.7z split.bin >/dev/null
expected=$(sha256sum split.bin | cut -d' ' -f1)
android_dir=$(adb shell 'mktemp -d /data/local/tmp/chunks-7z.XXXXXX')
[[ "$android_dir" =~ ^/data/local/tmp/chunks-7z\.[[:alnum:]]+$ ]]
test "$(adb shell getprop ro.build.version.sdk)" -ge 29
mkdir package
cp "$dex" package/classes.dex
jar -cf probe.jar -C package classes.dex
adb push probe.jar "$android_dir/probe.jar" >/dev/null
adb push split.7z.* "$android_dir/" >/dev/null
adb shell "cd '$android_dir' && chmod 444 probe.jar split.7z.*"
before=$(sha256sum split.7z.*)
test "$(adb shell "cd '$android_dir' && sha256sum split.7z.*")" = "$before"

probe() {
    local fixture_password=$1
    shift
    timeout 35s adb shell "cd '$android_dir' && CHUNKS_7Z_FIXTURE_PASSWORD='$fixture_password' dalvikvm64 -Xmx96m -cp '$android_dir/probe.jar' io.github.gamesbyian.chunks.sevenzprobe.SevenZProbe $*"
}
parts=(split.7z.002 split.7z.003)
if ! actual=$(probe "$password" split.7z.001 split.bin 24000 "${parts[@]}"); then
    adb logcat -d -t 240 -s AndroidRuntime:E art:E libc:F 2>/dev/null || true
    exit 1
fi
test "$actual" = "$expected"

refuse() {
    local label=$1 status=0
    shift
    probe "$@" >"$label.out" 2>"$label.err" || status=$?
    if [[ "$status" != 1 || -s "$label.out" ]] || ! grep -qx 'CHUNKS_7ZIP_REFUSED' "$label.err"; then
        printf 'Invalid Android refusal witness for %s (status %s)\n' "$label" "$status" >&2
        return 1
    fi
}
refuse wrong-password wrong-synthetic-value split.7z.001 split.bin 24000 "${parts[@]}"
refuse missing-volume "$password" split.7z.001 split.bin 24000 "${parts[0]}"
refuse reordered-volumes "$password" split.7z.001 split.bin 24000 "${parts[1]}" "${parts[0]}"
refuse output-limit "$password" split.7z.001 split.bin 4 "${parts[@]}"
test "$(adb shell "cd '$android_dir' && sha256sum split.7z.*")" = "$before"
test "$(adb shell "cd '$android_dir' && ls -1 | wc -l" | tr -d '[:space:]')" = 4
printf 'CHUNKS_7ZIP_ANDROID: api=%s abi=%s bytes=24000 sha256=%s refusals=4 inputs_unchanged=true\n' \
    "$(adb shell getprop ro.build.version.sdk)" "$(adb shell getprop ro.product.cpu.abi)" "$actual"

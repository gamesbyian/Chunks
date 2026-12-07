#!/usr/bin/env bash
set -euo pipefail
out="${RUNNER_TEMP:?}/mapped-resume-receipt"
apk=app/build/outputs/apk/debug/app-debug.apk
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
pkg=io.github.gamesbyian.chunks
case_name="$pkg.engine.LocalNativeResumeLayoutInstrumentedTest#androidStartupPreservesMappedResumeAndBothPayloadNames"
bt="$ANDROID_HOME/build-tools/36.0.0"
mkdir -p "$out"
test "$(git rev-parse HEAD)" = "${GITHUB_SHA:?}"
[[ "${ANDROID_SERIAL:-}" =~ ^emulator-[0-9]+$ ]]
[[ "$(timeout 10s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
[[ "$(timeout 10s adb shell getprop ro.build.version.sdk | tr -d '\r\n')" == 35 ]]
[[ "$(timeout 10s adb shell getprop ro.product.cpu.abi | tr -d '\r\n')" == x86_64 ]]
printf 'CHUNKS_MAPPED_RESUME_APP: commit=%s tree=%s api=35 abi=x86_64 run=%s attempt=%s\n' \
    "$GITHUB_SHA" "$(git rev-parse HEAD^{tree})" "$GITHUB_RUN_ID" "$GITHUB_RUN_ATTEMPT" | tee "$out/source.txt"

scratch="$(mktemp -d)"
device_dir="$(timeout 10s adb shell mktemp -d /data/local/tmp/chunks-map.XXXXXX | tr -d '\r\n')"
[[ "$device_dir" =~ ^/data/local/tmp/chunks-map\.[A-Za-z0-9]+$ ]]
cleanup() {
    local status=$?
    trap - EXIT
    rm -rf -- "$scratch"
    if timeout 10s adb shell rm -rf -- "$device_dir" >/dev/null 2>&1; then
        echo 'CHUNKS_MAPPED_RESUME_CLEANUP: removed disposable ART fixtures' | tee "$out/cleanup.txt"
    else
        echo 'CHUNKS_MAPPED_RESUME_CLEANUP: fixture removal failed' | tee "$out/cleanup.txt"
        status=1
    fi
    exit "$status"
}
trap cleanup EXIT

for abi in x86_64 arm64-v8a; do
    unzip -p "$apk" "lib/$abi/libtorrent4j.so" > "$scratch/stock-$abi.so"
    printf 'stock abi=%s sha256=%s\n' "$abi" "$(sha256sum "$scratch/stock-$abi.so" | cut -d ' ' -f1)"
    printf 'candidate abi=%s sha256=%s\n' "$abi" "$(sha256sum "$RUNNER_TEMP/mapped-overlay/lib/$abi/libtorrent4j.so" | cut -d ' ' -f1)"
done | tee "$out/native-digests.txt"

push_verified() {
    local source="$1" destination="$2" sum digest
    timeout 60s adb push "$source" "$destination" >/dev/null
    sum="$(sha256sum "$source" | cut -d ' ' -f1)"
    digest="$(timeout 10s adb shell sha256sum "$destination" | cut -d ' ' -f1)"
    [[ "$sum" == "$digest" ]]
}

run_art() {
    local variant="$1" library="$2" mode="${3:-}" status=0 direct log
    direct="${variant}${mode:+-$mode}"
    log="$out/art-$direct.txt"
    timeout 10s adb shell mkdir -p "$device_dir/$direct/place"
    push_verified "$library" "$device_dir/$direct/libtorrent4j.so"
    local -a args=()
    [[ -z "$mode" ]] || args+=("$mode")
    timeout --kill-after=10s 90s adb shell dalvikvm64 \
        "-Djava.library.path=$device_dir/$direct" -cp "$device_dir/witness.jar" \
        MappedResumeJniWitness "$device_dir/$direct/place" "${args[@]}" > "$log" 2>&1 || status=$?
    art_receipt Archive/renamed.bin "$mode" "$log"
    if [[ "$variant" == stock ]]; then
        [[ "$status" == 1 ]]
        grep -Fq 'Exported mapping mismatch for Series/Nested/renamed.bin. Got Nested/renamed.bin' "$log"
    else
        [[ "$status" == 0 ]]
        art_receipt Series/Nested/renamed.bin "$mode" "$log"
    fi
}

art_receipt() {
    local path="$1" mode="$2" log="$3"
    if [[ "$mode" == reattach ]]; then
        grep -Fxq "CHUNKS_JNI_MAP_REATTACH path=$path readback=1000000 declared_canary=preserved backing_absent=2 native_cleanup_failed_enotempty=1" "$log"
    else
        awk -v expected="CHUNKS_JNI_MAP_ROUNDTRIP path=$path saved_exact=1 restored_stopped=1 checked_ppm=1000000" \
            'index($0, expected) == 1 && substr($0, length(expected) + 1) ~ /^ shared_corrupt_ppm=[1-9][0-9]*$/ &&
                length($0) <= length(expected " shared_corrupt_ppm=999999") { ok=1 } END { exit !ok }' "$log"
    fi
}

push_verified "$RUNNER_TEMP/android-mapped-witness.jar" "$device_dir/witness.jar"
run_art stock "$scratch/stock-x86_64.so"
run_art candidate "$RUNNER_TEMP/mapped-overlay/lib/x86_64/libtorrent4j.so"
run_art stock "$scratch/stock-x86_64.so" reattach
run_art candidate "$RUNNER_TEMP/mapped-overlay/lib/x86_64/libtorrent4j.so" reattach

for format in v2 hybrid; do
    push_verified "app/src/test/resources/bep52/$format.torrent" "$device_dir/$format.torrent"
done
for variant in stock candidate; do
    timeout --kill-after=10s 90s adb shell dalvikvm64 \
        "-Djava.library.path=$device_dir/$variant" -cp "$device_dir/witness.jar" \
        Bep52ResumeArtWitness "$device_dir" "$variant" | tee "$out/art-bep52-$variant.txt"
done

python3 experiments/libtorrent-resume-map/repack_debug_overlay.py "$apk" "$RUNNER_TEMP/mapped-overlay" "$scratch/unsigned.apk"
"$bt/zipalign" -f -P 16 4 "$scratch/unsigned.apk" "$scratch/aligned.apk"
"$bt/apksigner" sign --ks "${CHUNKS_MAPPED_DEBUG_KEYSTORE:?}" --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias androiddebugkey --out "$scratch/overlay.apk" "$scratch/aligned.apk"
"$bt/zipalign" -c -P 16 4 "$scratch/overlay.apk"
signer() {
    "$bt/apksigner" verify --print-certs "$1" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p'
}
stock_signer="$(signer "$apk")"
[[ "$stock_signer" =~ ^[0-9a-f]{64}$ && "$stock_signer" == "$(signer "$scratch/overlay.apk")" ]]
printf 'CHUNKS_MAPPED_RESUME_SIGNER: stock_and_overlay=%s\n' "$stock_signer" | tee "$out/debug-signer.txt"
python3 tools/verify_native_dependency_notices.py "$scratch/overlay.apk"

install_and_verify() {
    local package="$1" file="$2" reply path
    reply="$(timeout --kill-after=5s 120s adb install -r "$file" 2>&1)" || return 1
    [[ "$(grep -Fxc Success <<< "${reply//$'\r'/}")" == 1 ]] || return 1
    path="$(timeout 15s adb shell pm path "$package" | tr -d '\r')" || return 1
    [[ "$path" =~ ^package:/data/app/[a-zA-Z0-9_./+=~-]+/base\.apk$ ]] || return 1
    timeout --kill-after=5s 90s bash tools/verify_installed_apk_bytes.sh "$file" "${path#package:}" "$scratch/pulled.apk"
}

install_and_verify "$pkg.test" "$test_apk" | tee "$out/test-apk.txt"
for variant in stock candidate; do
    app="$apk"
    [[ "$variant" != candidate ]] || app="$scratch/overlay.apk"
    install_and_verify "$pkg" "$app" | tee "$out/$variant-app-apk.txt"
    version="$(timeout 15s adb shell dumpsys package "$pkg" | tr -d '\r' | sed -n 's/^[[:space:]]*versionName=//p')"
    [[ "$version" == "0.1.0-dev+${GITHUB_SHA:0:12}" ]]
    printf 'package=%s version=%s\n' "$pkg" "$version" | tee -a "$out/$variant-app-apk.txt"
    status=0
    timeout --kill-after=15s 4m adb shell am instrument --user 0 -w -r -e class "$case_name" \
        "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$scratch/instrumentation.txt" 2>&1 || status=$?
    python3 tools/parse_instrumentation_stream.py --raw "$scratch/instrumentation.txt" \
        --junit "$out/TEST-$variant.xml" --require-case "$case_name"
    [[ "$status" == 0 ]]
done

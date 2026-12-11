#!/usr/bin/env bash
# R8-shrunk (qaMinified) smoke on a running emulator, with diagnostics in the
# job log when instrumentation fails or hangs.
set -uo pipefail
out=app/build/outputs
mkdir -p "$out"
api="${CHUNKS_R8_API:-35}"
prebuilt="${CHUNKS_R8_PREBUILT_ONLY:-0}"
[[ "$prebuilt" == 0 || "$prebuilt" == 1 ]] || exit 2
if [[ "$api" == 37 || "$prebuilt" == 1 ]]; then
  # API 37 and the explicit offline-build experiment both install existing
  # R8 artifacts directly. No Gradle invocation can silently resolve again.
  set -e
  [[ "$api" == 35 || "$api" == 37 ]]
  if [[ "$prebuilt" == 1 ]]; then
    [[ "$api" == 35 ]]
    dir="${RUNNER_TEMP:?}/chunks-offline-r8"
    for member in source-sha source-tree SHA256SUMS app.apk test.apk mapping.txt dependency-witness cache-manifest-sha256; do
      [[ -f "$dir/$member" && ! -L "$dir/$member" && -s "$dir/$member" ]]
    done
    test "$(cat "$dir/source-sha")" = "${GITHUB_SHA:?}"
    test "$(cat "$dir/source-tree")" = "$(git rev-parse HEAD^{tree})"
    [[ "$(cat "$dir/cache-manifest-sha256")" =~ ^[0-9a-f]{64}$ ]]
    test "$(wc -l < "$dir/dependency-witness")" -eq 4
    test "$(awk '{print $2}' "$dir/SHA256SUMS")" = $'app.apk\ntest.apk'
    (cd "$dir" && sha256sum --strict --check SHA256SUMS)
    test ! -e "$out/apk"
    mkdir -p "$out/apk/qaMinified" "$out/apk/androidTest/qaMinified" "$out/mapping/qaMinified"
    cp "$dir/app.apk" "$out/apk/qaMinified/app-qaMinified.apk"
    cp "$dir/test.apk" "$out/apk/androidTest/qaMinified/app-qaMinified-androidTest.apk"
    cp "$dir/mapping.txt" "$out/mapping/qaMinified/mapping.txt"
    echo 'CHUNKS_OFFLINE_R8: source_tree_and_apk_digests_verified=true'
  fi
  [[ "${ANDROID_SERIAL:-}" =~ ^emulator-[0-9]+$ ]]
  [[ "$(timeout 10s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
  [[ "$(timeout 10s adb shell getprop ro.build.version.sdk | tr -d '\r\n')" == "$api" ]]
  [[ "$(timeout 10s adb shell getprop ro.product.cpu.abi | tr -d '\r\n')" == x86_64 ]]
  [[ "$(git rev-parse HEAD)" == "${GITHUB_SHA:?}" ]]
  temp_dir="$(mktemp -d)"
  trap 'rm -rf -- "$temp_dir"' EXIT
  pkg=io.github.gamesbyian.chunks
  identity="$out/qaminified-installed-identity.txt"
  image="android-$api"
  [[ "$api" != 37 ]] || image=android-37.0
  revision="$(sed -n 's/^Pkg.Revision[[:space:]]*=[[:space:]]*//p' \
    "${ANDROID_HOME:?}/system-images/$image/google_apis/x86_64/source.properties")"
  [[ "$revision" =~ ^[0-9]+(\.[0-9]+)*$ ]]
  printf 'CHUNKS_R8_RUNTIME: api=%s abi=x86_64 image_revision=%s commit=%s tree=%s\n' \
    "$api" "$revision" "$GITHUB_SHA" "$(git rev-parse HEAD^{tree})" | tee "$identity"
  verify_apk() {
    local package="$1" apk="$2" path proof reply
    if ! reply="$(timeout 120s adb install "$apk" 2>&1)" ||
        [[ "$(grep -Fxc Success <<< "${reply//$'\r'/}")" != 1 ]]; then
      printf 'CHUNKS_R8_INSTALL: package=%s unverified\n' "$package" >&2
      return 1
    fi
    path="$(timeout 15s adb shell pm path "$package" | tr -d '\r\n')"
    [[ "$path" =~ ^package:/data/app/[a-zA-Z0-9_./+=~-]+/base\.apk$ ]]
    proof="$(timeout --kill-after=5s 90s bash tools/verify_installed_apk_bytes.sh "$apk" "${path#package:}" "$temp_dir/installed.apk")"
    printf 'package=%s %s\n' "$package" "$proof" | tee -a "$identity"
  }
  verify_apk "$pkg" "$out/apk/qaMinified/app-qaMinified.apk"
  verify_apk "$pkg.test" "$out/apk/androidTest/qaMinified/app-qaMinified-androidTest.apk"
  version="$(timeout 15s adb shell dumpsys package "$pkg" | tr -d '\r' | sed -n 's/^[[:space:]]*versionName=//p')"
  [[ "$version" == "0.1.0-dev+${GITHUB_SHA:0:12}" ]]
  case_name="$pkg.MinifiedBuildSmokeInstrumentedTest#nativeEngineMovesExactBytesAndComposeRenders"
  status=0
  timeout --kill-after=15s 4m adb shell am instrument --user 0 -w -r \
    -e class "$case_name" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$temp_dir/instrumentation.txt" 2>&1 || status=$?
  parser_status=0
  python3 tools/parse_instrumentation_stream.py --raw "$temp_dir/instrumentation.txt" \
    --junit "$out/androidTest-results/connected/api$api/TEST-minified-smoke.xml" --require-case "$case_name" || parser_status=$?
  (( status == 0 && parser_status == 0 )) || exit 1
  if [[ "$prebuilt" == 1 ]]; then
    echo 'CHUNKS_OFFLINE_R8: installed_exact_case_passed=true'
  fi
  exit 0
fi
# Reuse the build-step Gradle daemon rather than launching another cold JVM.
# The R8-shrunk app and instrumentation APKs are already built at this source.
smoke_started=$SECONDS
timeout 900 gradle --daemon --info -Pchunks.testBuildType=qaMinified \
  :app:connectedQaMinifiedAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=io.github.gamesbyian.chunks.MinifiedBuildSmokeInstrumentedTest \
  > "$out/qaminified-gradle.txt" 2>&1
status=$?
smoke_seconds=$((SECONDS - smoke_started))
echo "CHUNKS_R8_INSTALLED_SMOKE_SECONDS=$smoke_seconds"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  printf 'Installed R8 Android smoke: %ss (result: %s)\n' "$smoke_seconds" "$status" >> "$GITHUB_STEP_SUMMARY"
fi
grep -E -i "install|instrument|Starting|tests on|FAIL|exception|timed out" "$out/qaminified-gradle.txt" | tail -80
if [ "$status" -ne 0 ]; then
  echo "CHUNKS_MINIFIED_SMOKE: gradle exit $status"
  adb shell pm list instrumentation
  adb shell pm list packages | grep -i chunks
  adb logcat -d > "$out/qaminified-logcat.txt"
  grep -iE "AndroidRuntime|FATAL|TestRunner|Instrumentation|ClassNotFound|NoSuchMethod|NoClassDef|gamesbyian" \
    "$out/qaminified-logcat.txt" | tail -150
  exit 1
fi

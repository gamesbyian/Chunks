#!/usr/bin/env bash
# Only exact named synthetic/disposable tests. This is diagnosis, not acceptance.
set -euo pipefail
tier="$1"
alias_name="$2"
selector="$(python3 -m tools.ci_exact_case_diagnostic selector "$tier" "$alias_name")"
test "$(git rev-parse HEAD)" = "${GITHUB_SHA:?}"
out="${RUNNER_TEMP:?}/chunks-exact-case-$tier"
# New path per attempt/runner; never silently reuse a previous result.
test ! -e "$out"
mkdir -p "$out/reports"
producer="$RUNNER_TEMP/failed-native-producer.json"
if [[ "$tier" == installed && -f "$producer" ]]; then
  git rev-parse HEAD > "$out/harness-sha"
  git rev-parse HEAD^{tree} > "$out/harness-tree"
  cp "$producer" "$out/producer.json"
  GITHUB_SHA="$(jq -er .source "$producer")"
  export GITHUB_SHA
  printf '%s\n' "$GITHUB_SHA" > "$out/source-sha"
  jq -er .tree "$producer" > "$out/source-tree"
else
  git rev-parse HEAD > "$out/source-sha"
  git rev-parse HEAD^{tree} > "$out/source-tree"
fi
status=0
raw_args=()
case "$tier" in
  jvm)
    native_args=()
    if [[ -n "${CHUNKS_PINNED_NATIVE_DIR:-}" ]]; then
      python3 -m tools.ci_pinned_native_assets verify "$CHUNKS_PINNED_NATIVE_DIR"
      native_args+=("-Pchunks.pinnedNativeDir=$CHUNKS_PINNED_NATIVE_DIR")
    fi
    # Fresh checkout/output; avoid a cached success or prior class's XML.
    test ! -e app/build/test-results/testDebugUnitTest
    if [[ "$alias_name" == anonymous-setting-repeat ]]; then
      export CHUNKS_ORDERED_JUNIT_EVENTS="$out/repeat-events.txt"
      export CHUNKS_ORDERED_JUNIT_CASES="$selector"
      timeout --kill-after=15s 4m gradle --offline "${native_args[@]}" --no-daemon --no-build-cache --no-configuration-cache \
        --init-script tools/ci_ordered_jvm_cases.init.gradle :app:chunksOrderedJvmCases || status=$?
      python3 -m tools.ci_exact_case_diagnostic verify-jvm-repeat jvm "$alias_name" \
        --raw "$CHUNKS_ORDERED_JUNIT_EVENTS" --source-tree "$(cat "$out/source-tree")" \
        --exit-status "$status" --output "$out/diagnostic.json"
      exit
    fi
    if [[ "$alias_name" == combined-large-text-cohort || "$alias_name" == combined-worker-predecessors ||
          "$alias_name" == protocol-source-parity-cohort ]]; then
      export CHUNKS_JVM_ORDER_FILE="$out/order.txt"
      IFS=, read -ra classes <<< "$selector"
      filters=()
      for class_name in "${classes[@]}"; do filters+=(--tests "$class_name"); done
      timeout --kill-after=15s 15m gradle --offline "${native_args[@]}" --no-daemon --no-build-cache --no-configuration-cache \
        --init-script tools/ci_exact_jvm_order.init.gradle \
        :app:testDebugUnitTest "${filters[@]}" || status=$?
      group_status=0
      python3 -m tools.ci_exact_case_diagnostic verify-jvm-group jvm "$alias_name" \
        --raw "$CHUNKS_JVM_ORDER_FILE" --reports app/build/test-results/testDebugUnitTest \
        --exit-status "$status" --output "$out/diagnostic.json" || group_status=$?
      rm -f -- "$CHUNKS_JVM_ORDER_FILE"
      exit "$group_status"
    fi
    timeout --kill-after=15s 15m gradle --offline "${native_args[@]}" --no-daemon --no-build-cache \
      :app:testDebugUnitTest --tests "$selector" || status=$?
    reports=app/build/test-results/testDebugUnitTest
    ;;
  installed)
    [[ "${ANDROID_SERIAL:-}" =~ ^emulator-[0-9]+$ ]]
    [[ "$(timeout 10s adb shell getprop ro.kernel.qemu | tr -d '\r\n')" == 1 ]]
    [[ "$(timeout 10s adb shell getprop ro.build.version.sdk | tr -d '\r\n')" == 35 ]]
    [[ "$(timeout 10s adb shell getprop ro.product.cpu.abi | tr -d '\r\n')" == x86_64 ]]
    # Stage verifies both exact-source/tree artifacts again, even on reuse.
    if [[ ! -f "$producer" ]]; then
      bash tools/reuse_installed_apks.sh stage
    fi
    pkg=io.github.gamesbyian.chunks
    verify_apk() {
      local package="$1" apk="$2" path reply proof
      reply="$(timeout 120s adb install -t "$apk" 2>&1)" || return 1
      [[ "$(grep -Fxc Success <<< "${reply//$'\r'/}")" == 1 ]]
      path="$(timeout 15s adb shell pm path "$package" | tr -d '\r\n')"
      [[ "$path" =~ ^package:/data/app/[a-zA-Z0-9_./+=~-]+/base\.apk$ ]]
      proof="$(timeout --kill-after=5s 90s bash tools/verify_installed_apk_bytes.sh "$apk" "${path#package:}" "$out/pulled.apk")"
      printf 'package=%s %s\n' "$package" "$proof" | tee -a "$out/installed-identity.txt"
    }
    verify_apk "$pkg" app/build/outputs/apk/debug/app-debug.apk
    verify_apk "$pkg.test" app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
    version="$(timeout 15s adb shell dumpsys package "$pkg" | tr -d '\r' | sed -n 's/^[[:space:]]*versionName=//p')"
    [[ "$version" == "0.1.0-dev+${GITHUB_SHA:0:12}" ]]
    raw="$RUNNER_TEMP/chunks-exact-case-raw.txt"
    trap 'rm -f -- "$raw"' EXIT
    limit=4m
    extra=()
    if [[ "$alias_name" == peer-transfer-repeat ]]; then
      limit=14m
      extra=(-e chunksSwarmRounds 150)
    fi
    timeout --kill-after=15s "$limit" adb shell am instrument --user 0 -w -r "${extra[@]}" \
      -e class "$selector" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$raw" 2>&1 || status=$?
    if [[ "$alias_name" == discovery-* ]]; then
      discovery_log="$(timeout 10s adb logcat -d -v raw -s 'ChunksFocusWitness:I' '*:S' 2>/dev/null || true)"
      printf '%s\n' "$discovery_log" |
        python3 tools/parse_instrumentation_stream.py --safe-discovery-comparison-log > "$out/discovery-comparison.txt"
      printf '%s\n' "$discovery_log" |
        python3 tools/parse_instrumentation_stream.py --safe-discovery-open-log > "$out/discovery-open-readiness.txt"
      printf '%s\n' "$discovery_log" |
        python3 tools/parse_instrumentation_stream.py --safe-compose-action-log > "$out/discovery-compose-action.txt"
    fi
    if [[ "$alias_name" == artwork-* ]]; then
      (timeout 10s adb logcat -d -v raw -s 'ChunksFocusWitness:I' '*:S' 2>/dev/null || true) |
        python3 tools/parse_instrumentation_stream.py --safe-artwork-log > "$out/artwork-boundary.txt"
    fi
    if [[ "$alias_name" == clipboard-* || "$alias_name" == owned-platform-fixture-cohort ]]; then
      (timeout 10s adb logcat -d -v raw -s 'ChunksFocusWitness:I' '*:S' 2>/dev/null || true) |
        python3 tools/parse_instrumentation_stream.py --safe-clipboard-focus-owner-log > "$out/clipboard-focus-owner.txt"
    fi
    if [[ "$alias_name" == watched-picker-* || "$alias_name" == owned-platform-fixture-cohort ]]; then
      (timeout 10s adb logcat -d -v raw -s 'ChunksFocusWitness:I' '*:S' 2>/dev/null || true) |
        python3 tools/parse_instrumentation_stream.py --safe-watched-picker-focus-owner-log > "$out/watched-picker-focus-owner.txt" || true
    fi
    if [[ "$alias_name" == archive-registration ]]; then
      (timeout 10s adb logcat -d -v raw -s ChunksArchiveStages:I '*:S' 2>/dev/null || true) |
        grep -Ex 'CHUNKS_SAFE_DIAG archive-replacement stage=(remove-requested drained=(true|false)|before-add drained=true)' |
        tail -n 2 > "$out/archive-replacement.txt" || true
    fi
    if [[ "$alias_name" == local-storage-cap ]]; then
      (timeout 10s adb logcat -d -v raw -s ChunksStorageWitness:I '*:S' 2>/dev/null || true) |
        python3 tools/parse_instrumentation_stream.py --safe-storage-cap-log > "$out/storage-cap.txt"
    fi
    if [[ "$alias_name" == peer-transfer-repeat ]]; then
      (timeout 10s adb logcat -d -v raw -s ChunksStorageWitness:I '*:S' 2>/dev/null || true) |
        python3 tools/parse_instrumentation_stream.py --safe-peer-transfer-log | tee "$out/peer-transfer.txt"
    fi
    if [[ "$alias_name" == external-source-refusal ]]; then
      # The guest is disposable and this alias runs one case. Publish only the
      # existing fixed intake stages, never a raw log line or source identifier.
      (timeout 10s adb logcat -d -v raw -s ChunksIntake:I 2>/dev/null || true) |
        python3 -m tools.ci_exact_case_diagnostic intake-stages installed "$alias_name" \
          --output "$out/intake-stages.json"
    fi
    if [[ "$alias_name" == owned-downloads-backing ]]; then
      # The exact case observes only its own disposable MediaStore row.
      (timeout 10s adb logcat -d -v raw -s ChunksMappedBacking:I 2>/dev/null || true) |
        grep -Ex 'CHUNKS_SAFE_DIAG local-backing stage=(first|second) device_match=(true|false) inode_match=(true|false) exclusive=(true|false) timestamps_match=(true|false) proof=(true|false)' |
        tail -n 2 > "$out/backing-observations.txt" || true
    fi
    if [[ "$selector" == *,* ]]; then
      group_status=0
      python3 -m tools.ci_exact_case_diagnostic verify-group installed "$alias_name" \
        --raw "$raw" --reports "$out/reports" --exit-status "$status" \
        --output "$out/diagnostic.json" || group_status=$?
      exit "$group_status"
    fi
    parser_status=0
    python3 tools/parse_instrumentation_stream.py --raw "$raw" \
      --junit "$out/reports/TEST-exact-case.xml" --require-case "$selector" || parser_status=$?
    if (( status == 0 && parser_status != 0 )); then status=$parser_status; fi
    raw_args=(--raw "$raw")
    reports="$out/reports"
    ;;
  *) exit 2 ;;
esac
python3 -m tools.ci_exact_case_diagnostic verify "$tier" "$alias_name" \
  --reports "$reports" --exit-status "$status" --output "$out/diagnostic.json" "${raw_args[@]}"

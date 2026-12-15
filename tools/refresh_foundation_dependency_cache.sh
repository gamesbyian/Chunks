#!/usr/bin/env bash
# Compile-only dependency refresh. Never produce ordinary Foundation acceptance.
set -euo pipefail
test "$(git rev-parse HEAD)" = "${GITHUB_SHA:?}"
test ! -e app/build/test-results/testDebugUnitTest
work="$(mktemp -d "${RUNNER_TEMP:?}/foundation-cache.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
args=(--no-daemon --no-build-cache --no-configuration-cache
      --init-script tools/ci_foundation_dependency_witness.init.gradle)
bash tools/retry_gradle_maven_central_429.sh "${args[@]}" \
  --init-script tools/ci_exact_jvm_prepare.init.gradle \
  :app:chunksPrepareExactJvm :app:assembleDebug :app:chunksFoundationDependencyWitness \
  | tee "$work/online.log"
gradle --offline "${args[@]}" :app:chunksFoundationDependencyWitness | tee "$work/offline.log"
witness() {
  grep -E '^CHUNKS_FOUNDATION_DEPENDENCY configuration=(debugCompileClasspath|debugRuntimeClasspath|debugUnitTestCompileClasspath|debugUnitTestRuntimeClasspath) artifacts=[1-9][0-9]* sha256=[a-f0-9]{64}$' "$1" \
    | LC_ALL=C sort > "$2"
  test "$(wc -l < "$2")" -eq 4
  test "$(cut -d' ' -f2 "$2" | sort -u | wc -l)" -eq 4
}
witness "$work/online.log" "$work/online"
witness "$work/offline.log" "$work/offline"
cmp "$work/online" "$work/offline"
test ! -e app/build/test-results/testDebugUnitTest
test -s app/build/outputs/apk/debug/app-debug.apk
echo 'CHUNKS_FOUNDATION_CACHE_REFRESH: matched_configurations=4 compiled=true tests_executed=0'

#!/usr/bin/env bash
# Isolated hosted proof only. Do not publish a shared cache or substitute this
# for the actual installed APK acceptance. No mirror or altered repository trust.
set -euo pipefail
: "${GITHUB_SHA:?}" "${RUNNER_TEMP:?}"
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
test -z "${GRADLE_RO_DEP_CACHE:-}" || { echo "Existing read-only cache would invalidate the control"; exit 1; }
scratch=$(mktemp -d "$RUNNER_TEMP/chunks-dependency-cache-proof.XXXXXXXX")
cleanup() { chmod -R u+w "$scratch" 2>/dev/null || true; rm -rf -- "$scratch"; }
trap cleanup EXIT
seed="$scratch/seed"
source="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2"
mkdir -p "$seed/modules-2" "$scratch/offline-home"
args=(--no-daemon --no-configuration-cache --console=plain
      --init-script tools/gradle_readonly_cache_probe.init.gradle
      -Pchunks.testBuildType=qaMinified :app:chunksDependencyCacheWitness)

witness() {
  local log=$1 out=$2
  grep -E '^CHUNKS_DEP_CACHE_WITNESS configuration=(qaMinifiedCompileClasspath|qaMinifiedRuntimeClasspath|qaMinifiedAndroidTestCompileClasspath|qaMinifiedAndroidTestRuntimeClasspath) artifacts=[1-9][0-9]* sha256=[0-9a-f]{64}$' "$log" | LC_ALL=C sort > "$out"
  test "$(wc -l < "$out")" -eq 4
  test "$(cut -d' ' -f2 "$out" | sort -u | wc -l)" -eq 4
}
echo "CHUNKS_DEP_CACHE_PROBE source=$GITHUB_SHA tree=$(git rev-parse HEAD^{tree})"
start=$SECONDS
bash tools/retry_gradle_maven_central_429.sh "${args[@]}" --project-cache-dir "$scratch/online-project" | tee "$scratch/online.log"
witness "$scratch/online.log" "$scratch/online-witness"
echo "CHUNKS_DEP_CACHE_PROBE online_seconds=$((SECONDS - start))"
# The one-shot Gradle process has finished. Copy ONLY the documented relative
# dependency artifact/metadata layout, never a Gradle home or its settings.
test -d "$source/files-2.1"
shopt -s nullglob
metadata=("$source"/metadata-2.*)
(( ${#metadata[@]} > 0 ))
for entry in "$source/files-2.1" "${metadata[@]}"; do
  test -d "$entry"
  test ! -L "$entry"
  test -z "$(find "$entry" -type l -print -quit)"
  cp -a -- "$entry" "$seed/modules-2/"
done
find "$seed" -type f \( -name '*.lock' -o -name gc.properties \) -delete
chmod -R a-w "$seed"
echo "CHUNKS_DEP_CACHE_PROBE seed_bytes=$(du -sb "$seed" | cut -f1)"
# No writable cache from the online producer or its project cache is reused.
# The actual Gradle offline resolution must independently produce all four
# configuration receipts with the same artifact identities and byte digests.
start=$SECONDS
GRADLE_USER_HOME="$scratch/offline-home" GRADLE_RO_DEP_CACHE="$seed" \
  gradle --offline "${args[@]}" --project-cache-dir "$scratch/offline-project" | tee "$scratch/offline.log"
witness "$scratch/offline.log" "$scratch/offline-witness"
cmp "$scratch/online-witness" "$scratch/offline-witness"
echo "CHUNKS_DEP_CACHE_PROBE offline_seconds=$((SECONDS - start)) matched_configurations=4"

#!/usr/bin/env bash
# Isolated hosted proof only. Do not publish a shared cache or substitute this
# for the actual installed APK acceptance. No mirror or altered repository trust.
set -euo pipefail
: "${GITHUB_SHA:?}" "${RUNNER_TEMP:?}"
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
test -z "${GRADLE_RO_DEP_CACHE:-}" || { echo "Existing read-only cache would invalidate the control"; exit 1; }
mode="${1:-resolution}"
[[ "$#" -le 1 && ( "$mode" == resolution || "$mode" == --full-r8 ) ]]
scratch=$(mktemp -d "$RUNNER_TEMP/chunks-dependency-cache-proof.XXXXXXXX")
root="$PWD"
online_source="$root"
offline_source="$root"
cleanup() {
  chmod -R u+w "$scratch" 2>/dev/null || true
  if [[ "$mode" == --full-r8 ]]; then
    git -C "$root" worktree remove --force "$scratch/online-source" 2>/dev/null || true
    git -C "$root" worktree remove --force "$scratch/offline-source" 2>/dev/null || true
  fi
  rm -rf -- "$scratch"
}
trap cleanup EXIT
seed="$scratch/seed"
source="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2"
mkdir -p "$seed/modules-2" "$scratch/offline-home"
if [[ "$mode" == --full-r8 ]]; then
  # Source-identical clean worktrees; never let a previous compiled APK or
  # online project/build cache satisfy the offline experiment.
  [[ "${CHUNKS_SOURCE_SHA:?}" == "$GITHUB_SHA" ]]
  test ! -e "$RUNNER_TEMP/chunks-offline-r8"
  online_source="$scratch/online-source"
  offline_source="$scratch/offline-source"
  git worktree add --detach "$online_source" "$GITHUB_SHA"
  git worktree add --detach "$offline_source" "$GITHUB_SHA"
  for work in "$online_source" "$offline_source"; do
    test "$(git -C "$work" rev-parse HEAD)" = "$GITHUB_SHA"
    test ! -e "$work/app/build"
    test ! -e "$work/.gradle"
  done
  start=$SECONDS
  (cd "$online_source" &&
    bash tools/retry_gradle_maven_central_429.sh --no-daemon --no-build-cache \
      --no-configuration-cache --console=plain -Pchunks.testBuildType=qaMinified \
      --project-cache-dir "$scratch/online-project" \
      :app:assembleQaMinified :app:assembleQaMinifiedAndroidTest)
  echo "CHUNKS_DEP_CACHE_FULL_R8 online_build_seconds=$((SECONDS - start))"
  # Gradle's offline switch does not affect the custom native release fetch.
  # Use only the existing verified local-asset input; never download from the
  # offline build. Recheck each exact pin before passing the directory to Gradle.
  native="$scratch/native-assets"
  mkdir "$native"
  pins="$online_source/app/native/libtorrent4j-native.properties"
  copy_native() {
    local source_path="$1" asset="$2" key="$3" expected actual
    expected="$(awk -F= -v key="$key" '$1 == key {print $2}' "$pins")"
    [[ "$expected" =~ ^[0-9a-f]{64}$ ]]
    test -s "$source_path"
    test ! -L "$source_path"
    cp -- "$source_path" "$native/$asset"
    actual="$(sha256sum "$native/$asset" | cut -d ' ' -f1)"
    [[ "$actual" == "$expected" ]]
  }
  built="$online_source/app/build/pinned-native"
  copy_native "$built/jniLibs/arm64-v8a/libtorrent4j.so" libtorrent4j-android-arm64.so android_arm64_v8a_sha256
  copy_native "$built/jniLibs/x86_64/libtorrent4j.so" libtorrent4j-android-x86_64.so android_x86_64_sha256
  copy_native "$built/desktop/lib/x86_64/libtorrent4j.so" libtorrent4j-linux-x86_64.so linux_x86_64_sha256
  chmod -R a-w "$native"
  echo 'CHUNKS_DEP_CACHE_FULL_R8 native_pins_verified=3'
fi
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
(cd "$online_source" && bash tools/retry_gradle_maven_central_429.sh "${args[@]}" --project-cache-dir "$scratch/online-project") | tee "$scratch/online.log"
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
# Same-run integrity check, not a general external supply-chain attestation.
cache_manifest() {
  test -z "$(find "$seed" -type l -print -quit)"
  (cd "$seed" && find . -type f -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum)
}
if [[ "$mode" == --full-r8 ]]; then
  cache_manifest > "$scratch/seed-before.sha256"
  test -s "$scratch/seed-before.sha256"
fi
# No writable cache from the online producer or its project cache is reused.
# The actual Gradle offline resolution must independently produce all four
# configuration receipts with the same artifact identities and byte digests.
start=$SECONDS
(cd "$offline_source" &&
  GRADLE_USER_HOME="$scratch/offline-home" GRADLE_RO_DEP_CACHE="$seed" \
    gradle --offline "${args[@]}" --project-cache-dir "$scratch/offline-project") | tee "$scratch/offline.log"
witness "$scratch/offline.log" "$scratch/offline-witness"
cmp "$scratch/online-witness" "$scratch/offline-witness"
echo "CHUNKS_DEP_CACHE_PROBE offline_seconds=$((SECONDS - start)) matched_configurations=4"

if [[ "$mode" == --full-r8 ]]; then
  test ! -e "$offline_source/app/build/outputs/apk"
  start=$SECONDS
  (cd "$offline_source" &&
    GRADLE_USER_HOME="$scratch/offline-home" GRADLE_RO_DEP_CACHE="$seed" \
      gradle --offline --no-daemon --no-build-cache --no-configuration-cache --console=plain \
        -Pchunks.testBuildType=qaMinified "-Pchunks.pinnedNativeDir=$native" \
        --project-cache-dir "$scratch/offline-project" \
        :app:assembleQaMinified :app:assembleQaMinifiedAndroidTest)
  duration=$((SECONDS - start))
  cache_manifest > "$scratch/seed-after.sha256"
  cmp "$scratch/seed-before.sha256" "$scratch/seed-after.sha256"
  # Stage only the APKs from the independently compiled offline worktree.
  evidence="$scratch/evidence"
  mkdir "$evidence"
  for apk in qaMinified/app-qaMinified.apk androidTest/qaMinified/app-qaMinified-androidTest.apk; do
    test -s "$offline_source/app/build/outputs/apk/$apk"
    test ! -L "$offline_source/app/build/outputs/apk/$apk"
  done
  cp "$offline_source/app/build/outputs/apk/qaMinified/app-qaMinified.apk" "$evidence/app.apk"
  cp "$offline_source/app/build/outputs/apk/androidTest/qaMinified/app-qaMinified-androidTest.apk" "$evidence/test.apk"
  test -s "$offline_source/app/build/outputs/mapping/qaMinified/mapping.txt"
  cp "$offline_source/app/build/outputs/mapping/qaMinified/mapping.txt" "$evidence/mapping.txt"
  git -C "$offline_source" rev-parse HEAD > "$evidence/source-sha"
  git -C "$offline_source" rev-parse HEAD^{tree} > "$evidence/source-tree"
  (cd "$evidence" && sha256sum app.apk test.apk > SHA256SUMS && sha256sum --strict --check SHA256SUMS)
  cp "$scratch/offline-witness" "$evidence/dependency-witness"
  sha256sum "$scratch/seed-before.sha256" | cut -d ' ' -f1 > "$evidence/cache-manifest-sha256"
  mv -- "$evidence" "$RUNNER_TEMP/chunks-offline-r8"
  echo "CHUNKS_DEP_CACHE_FULL_R8 offline_build_seconds=$duration cache_unchanged=true apk_pair_ready=true"
fi

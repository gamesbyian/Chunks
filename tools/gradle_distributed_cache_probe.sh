#!/usr/bin/env bash
# Separate hosted runners, one current-attempt disposable seed. No persistent cache.
set -euo pipefail
: "${GITHUB_SHA:?}" "${RUNNER_TEMP:?}" "${ANDROID_HOME:?}"
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
test "$CHUNKS_SOURCE_SHA" = "$GITHUB_SHA"
test ! -e app/build
test ! -e .gradle
test -z "${GRADLE_RO_DEP_CACHE:-}"
[[ "$#" == 1 && ( "$1" == produce || "$1" == consume ) ]]
scratch=$(mktemp -d "$RUNNER_TEMP/chunks-distributed-r8.XXXXXXXX")
root="$PWD"
cleanup() {
  chmod -R u+w "$scratch" 2>/dev/null || true
  git -C "$root" worktree remove --force "$scratch/checkout" 2>/dev/null || true
  rm -rf -- "$scratch"
}
trap cleanup EXIT
git worktree add --detach "$scratch/checkout" "$GITHUB_SHA"
work="$scratch/checkout"
test "$(git -C "$work" rev-parse HEAD)" = "$GITHUB_SHA"
test ! -e "$work/app/build"
test ! -e "$work/.gradle"
mkdir "$scratch/home"
export GRADLE_USER_HOME="$scratch/home"
toolchain="$scratch/toolchain"
# Stable runtime identities only; no environment dump or host-specific paths.
gradle --version > "$scratch/gradle-version"
grep -Fx 'Gradle 9.3.1' "$scratch/gradle-version" > "$toolchain"
java -version 2> "$scratch/java-version"
grep -Eq '^openjdk version "17\.' "$scratch/java-version"
cat "$scratch/java-version" >> "$toolchain"
[[ "$(uname -s)" == Linux && "$(uname -m)" == x86_64 ]]
printf '%s\n' linux-x86_64 >> "$toolchain"
for path in platforms/android-37/source.properties build-tools/36.0.0/source.properties; do
  test -s "$ANDROID_HOME/$path"
  printf '%s %s\n' "$path" "$(sha256sum "$ANDROID_HOME/$path" | cut -d' ' -f1)" >> "$toolchain"
done
args=(--no-daemon --no-build-cache --no-configuration-cache --console=plain
      -Pchunks.testBuildType=qaMinified --project-cache-dir "$scratch/project")
witness_args=(--init-script tools/gradle_readonly_cache_probe.init.gradle :app:chunksDependencyCacheWitness)
witness() {
  grep -E '^CHUNKS_DEP_CACHE_WITNESS configuration=(qaMinifiedCompileClasspath|qaMinifiedRuntimeClasspath|qaMinifiedAndroidTestCompileClasspath|qaMinifiedAndroidTestRuntimeClasspath) artifacts=[1-9][0-9]* sha256=[0-9a-f]{64}$' "$1" | LC_ALL=C sort > "$2"
  test "$(wc -l < "$2")" -eq 4
  test "$(cut -d' ' -f2 "$2" | sort -u | wc -l)" -eq 4
}
case "$1" in
  produce)
    # Fresh module home. No prior-run caches, build outputs, or Gradle home upload.
    start=$SECONDS
    (cd "$work" && bash tools/retry_gradle_maven_central_429.sh "${args[@]}" \
      :app:assembleQaMinified :app:assembleQaMinifiedAndroidTest)
    echo "CHUNKS_DEP_DISTRIBUTED: online_build_seconds=$((SECONDS - start))"
    start=$SECONDS
    (cd "$work" && bash tools/retry_gradle_maven_central_429.sh "${args[@]}" "${witness_args[@]}") | tee "$scratch/online.log"
    witness "$scratch/online.log" "$scratch/dependency-witness"
    echo "CHUNKS_DEP_DISTRIBUTED: online_witness_seconds=$((SECONDS - start))"
    native="$scratch/natives"
    mkdir "$native"
    built="$work/app/build/pinned-native"
    cp "$built/jniLibs/arm64-v8a/libtorrent4j.so" "$native/libtorrent4j-android-arm64.so"
    cp "$built/jniLibs/x86_64/libtorrent4j.so" "$native/libtorrent4j-android-x86_64.so"
    cp "$built/desktop/lib/x86_64/libtorrent4j.so" "$native/libtorrent4j-linux-x86_64.so"
    start=$SECONDS
    python3 -m tools.ci_dependency_seed pack --toolchain "$toolchain" \
      --modules "$GRADLE_USER_HOME/caches/modules-2" --natives "$native" \
      --witness "$scratch/dependency-witness" --archive "$RUNNER_TEMP/chunks-distributed-seed.zip"
    echo "CHUNKS_DEP_DISTRIBUTED: pack_seconds=$((SECONDS - start))"
    ;;
  consume)
    : "${CHUNKS_SEED_SHA256:?}"
    archive="$RUNNER_TEMP/downloaded-dependency-seed/chunks-distributed-seed.zip"
    seed="$scratch/seed"
    start=$SECONDS
    python3 -m tools.ci_dependency_seed unpack --toolchain "$toolchain" --archive "$archive" --output "$seed"
    echo "CHUNKS_DEP_DISTRIBUTED: verify_unpack_seconds=$((SECONDS - start))"
    export GRADLE_RO_DEP_CACHE="$seed"
    native="$seed/native-assets"
    start=$SECONDS
    (cd "$work" && gradle --offline "${args[@]}" "${witness_args[@]}") | tee "$scratch/offline.log"
    witness "$scratch/offline.log" "$scratch/dependency-witness"
    cmp "$seed/dependency-witness" "$scratch/dependency-witness"
    echo "CHUNKS_DEP_DISTRIBUTED: offline_witness_seconds=$((SECONDS - start)) matched_configurations=4"
    test ! -e "$work/app/build/outputs/apk"
    start=$SECONDS
    (cd "$work" && gradle --offline "${args[@]}" "-Pchunks.pinnedNativeDir=$native" \
      :app:assembleQaMinified :app:assembleQaMinifiedAndroidTest)
    echo "CHUNKS_DEP_DISTRIBUTED: offline_build_seconds=$((SECONDS - start))"
    python3 -m tools.ci_dependency_seed verify --toolchain "$toolchain" --archive "$archive" --output "$seed"
    out="$scratch/evidence"
    mkdir "$out"
    for file in qaMinified/app-qaMinified.apk androidTest/qaMinified/app-qaMinified-androidTest.apk; do
      test -s "$work/app/build/outputs/apk/$file"
      test ! -L "$work/app/build/outputs/apk/$file"
    done
    cp "$work/app/build/outputs/apk/qaMinified/app-qaMinified.apk" "$out/app.apk"
    cp "$work/app/build/outputs/apk/androidTest/qaMinified/app-qaMinified-androidTest.apk" "$out/test.apk"
    test -s "$work/app/build/outputs/mapping/qaMinified/mapping.txt"
    cp "$work/app/build/outputs/mapping/qaMinified/mapping.txt" "$out/mapping.txt"
    git -C "$work" rev-parse HEAD > "$out/source-sha"
    git -C "$work" rev-parse HEAD^{tree} > "$out/source-tree"
    (cd "$out" && sha256sum app.apk test.apk > SHA256SUMS && sha256sum --strict --check SHA256SUMS)
    cp "$scratch/dependency-witness" "$out/dependency-witness"
    # Archive digest identifies the verified manifest and every archived byte.
    # Preserve the existing prebuilt-smoke member name, but also retain the
    # explicitly labelled archive receipt to avoid misattributing its digest.
    python3 - "$archive" "$out/cache-manifest-sha256" <<'PY'
import hashlib, pathlib, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    pathlib.Path(sys.argv[2]).write_text(hashlib.sha256(z.read("manifest.json")).hexdigest() + "\n")
PY
    printf '%s\n' "$CHUNKS_SEED_SHA256" > "$out/dependency-archive-sha256"
    test ! -e "$RUNNER_TEMP/chunks-offline-r8"
    mv "$out" "$RUNNER_TEMP/chunks-offline-r8"
    echo "CHUNKS_DEP_DISTRIBUTED: seed_unchanged=true independent_apk_pair_ready=true"
    ;;
esac

#!/usr/bin/env bash
set -euo pipefail

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
build_log="$work/build.log"
extra=()

# Fixed coordinates only. Each checksum below matched Central and Google's mirror.
# Separate short-lived repositories keep failed downloads out of later retries.
stage_verified() {
  local group=$1 artifact=$2 version=$3
  shift 3
  local path="${group//.//}/$artifact/$version"
  local dir="$work/$artifact/$path"
  mkdir -p -- "$dir" || return 1
  for ext in "$@"; do
    curl --fail --silent --show-error --max-time 25 --proto '=https' \
      "https://maven-central.storage-download.googleapis.com/maven2/$path/$artifact-$version.$ext" \
      -o "$dir/$artifact-$version.$ext" </dev/null || return 1
  done
  (cd "$dir" && sha256sum --strict -c -) || return 1
  cat > "$work/$artifact.gradle" <<INIT || return 1
settingsEvaluated { settings ->
    def repos = settings.dependencyResolutionManagement.repositories
    repos.exclusiveContent {
        forRepository {
            repos.maven { url = new File(System.getenv('CHUNKS_RETRY_REPO'), '$artifact').toURI() }
        }
        filter { includeVersion('$group', '$artifact', '$version') }
    }
}
INIT
  export CHUNKS_RETRY_REPO="$work"
  extra+=(--init-script "$work/$artifact.gradle")
  echo "::notice::Using verified $group:$artifact:$version bytes for the remaining attempts."
}

# Only an exact Maven Central 429 is retried, with backoff, a bounded number of times.
for delay in 30 90 180 ""; do
  if gradle "${extra[@]}" "$@" 2>&1 | tee "$build_log"; then
    exit 0
  else
    build_status=${PIPESTATUS[0]}
  fi
  if [[ -z "$delay" ]] ||
     ! grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/[^']+'.*Received status code 429" "$build_log"; then
    exit "$build_status"
  fi
  if [[ ! -f "$work/json.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/json/json/20240303/json-20240303\.(pom|jar)'\. Received status code 429 " "$build_log"; then
    stage_verified org.json json 20240303 pom jar <<'PINS' || true
994baf5d89bf4caa5ce968e4c4eab135c8f9783ecf4d2b7b0e9d1c8a4ddf1e4f  json-20240303.pom
3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed  json-20240303.jar
PINS
  fi
  if [[ ! -f "$work/kotlinx-coroutines-core-jvm.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1\.8\.1/kotlinx-coroutines-core-jvm-1\.8\.1\.(pom|module|jar)'\. Received status code 429 " "$build_log"; then
    stage_verified org.jetbrains.kotlinx kotlinx-coroutines-core-jvm 1.8.1 pom module jar <<'PINS' || true
47c6a50b14151e8faf7f350a95235c37d12abc38bfb055b668974293172daf2c  kotlinx-coroutines-core-jvm-1.8.1.pom
09b81c9d11c2deebf133ad87b707927c1f04099cb611ef008c7725b3eb308329  kotlinx-coroutines-core-jvm-1.8.1.module
f3d4f5de1c391bbcc20f3b3435ccbac013521e76b6902d7d59635ec15c1f797e  kotlinx-coroutines-core-jvm-1.8.1.jar
PINS
  fi
  echo "::warning::Maven Central rate-limited the Android dependency download. Retrying the same Gradle build in $delay seconds."
  sleep "$delay"
done

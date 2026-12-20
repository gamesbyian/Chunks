#!/usr/bin/env bash
set -euo pipefail

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
build_log="$work/build.log"
extra=()

# Only the plain-JVM fixture dependency that exhausted all four Central attempts.
# Both pins were compared against repo.maven.apache.org and Google's Central mirror.
stage_json() {
  local path=org/json/json/20240303/json-20240303
  local base="$work/repo/$path"
  mkdir -p -- "${base%/*}" || return 1
  for ext in pom jar; do
    curl --fail --silent --show-error --max-time 25 --proto '=https' \
      "https://maven-central.storage-download.googleapis.com/maven2/$path.$ext" \
      -o "$base.$ext" || return 1
  done
  (cd "$work/repo/org/json/json/20240303" && sha256sum -c - <<'PINS'
994baf5d89bf4caa5ce968e4c4eab135c8f9783ecf4d2b7b0e9d1c8a4ddf1e4f  json-20240303.pom
3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed  json-20240303.jar
PINS
  ) || return 1
  cat > "$work/json.gradle" <<'INIT'
settingsEvaluated { settings ->
    def repos = settings.dependencyResolutionManagement.repositories
    repos.exclusiveContent {
        forRepository {
            repos.maven { url = new File(System.getenv('CHUNKS_TEST_JSON_REPO')).toURI() }
        }
        filter { includeVersion('org.json', 'json', '20240303') }
    }
}
INIT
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
  if [[ ${#extra[@]} == 0 ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/json/json/20240303/json-20240303\.(pom|jar)'\. Received status code 429 " "$build_log" &&
     stage_json; then
    export CHUNKS_TEST_JSON_REPO="$work/repo"
    extra=(--init-script "$work/json.gradle")
    echo "::notice::Using verified org.json:json:20240303 bytes for the remaining attempts."
  fi
  echo "::warning::Maven Central rate-limited the Android dependency download. Retrying the same Gradle build in $delay seconds."
  sleep "$delay"
done

#!/usr/bin/env bash
set -euo pipefail

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
build_log="$work/build.log"
extra=()

# Only exact test dependencies that exhausted four Central attempts. All pins
# were compared against repo.maven.apache.org and Google's Central mirror.
stage_fixture() {
  local group=$1 name=$2 version=$3
  shift 3
  local path="${group//.//}/$name/$version/$name-$version"
  local base="$work/repo/$path"
  mkdir -p -- "${base%/*}" || return 1
  for ext in "$@"; do
    curl --fail --silent --show-error --max-time 25 --proto '=https' \
      "https://maven-central.storage-download.googleapis.com/maven2/$path.$ext" \
      -o "$base.$ext" || return 1
  done
  (cd "${base%/*}" && sha256sum -c -) || return 1
  cat > "$work/$name.gradle" <<INIT
settingsEvaluated { settings ->
    def repos = settings.dependencyResolutionManagement.repositories
    repos.exclusiveContent {
        forRepository {
            repos.maven { url = new File(System.getenv('CHUNKS_TEST_FIXTURE_REPO')).toURI() }
        }
        filter { includeVersion('$group', '$name', '$version') }
    }
}
INIT
  export CHUNKS_TEST_FIXTURE_REPO="$work/repo"
  extra+=(--init-script "$work/$name.gradle")
  echo "::notice::Using verified $group:$name:$version bytes for the remaining attempts."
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
  if [[ ! -e "$work/json.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/json/json/20240303/json-20240303\.(pom|jar)'\. Received status code 429 " "$build_log"; then
    stage_fixture org.json json 20240303 pom jar <<'PINS' || :
994baf5d89bf4caa5ce968e4c4eab135c8f9783ecf4d2b7b0e9d1c8a4ddf1e4f  json-20240303.pom
3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed  json-20240303.jar
PINS
  fi
  if [[ ! -e "$work/roborazzi.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/io/github/takahirom/roborazzi/roborazzi/1\.77\.0/roborazzi-1\.77\.0\.(pom|module|aar)'\. Received status code 429 " "$build_log"; then
    stage_fixture io.github.takahirom.roborazzi roborazzi 1.77.0 pom module aar <<'PINS' || :
edcf2e52901e22c7a1bb65dd666b873c81257c6fa77fb847640a8442800dc838  roborazzi-1.77.0.pom
6459eca22bccbd0220fe7a289c9f9ffcf647e34c7b98aaec2cef715820752adc  roborazzi-1.77.0.module
8274c333ef3d4f56ff3b597b541fcc02c4545b942f893b1a0d4bd7069a5d1ea6  roborazzi-1.77.0.aar
PINS
  fi
  echo "::warning::Maven Central rate-limited the Android dependency download. Retrying the same Gradle build in $delay seconds."
  sleep "$delay"
done

#!/usr/bin/env bash
set -euo pipefail

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
build_log="$work/build.log"
extra=()

# Only exact dependencies that exhausted four Central attempts. All pins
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
  if [[ ! -e "$work/roborazzi-core-android.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/io/github/takahirom/roborazzi/roborazzi-core-android/1\.77\.0/roborazzi-core-android-1\.77\.0\.(pom|module|aar)'\. Received status code 429 " "$build_log"; then
    stage_fixture io.github.takahirom.roborazzi roborazzi-core-android 1.77.0 pom module aar <<'PINS' || :
3101dbe7b363f1554cebacd5be94e9913ebd19ba9b0b8681b0f2a485165e2edc  roborazzi-core-android-1.77.0.pom
a32fd134efd89b65fe9c3bd1b5f1a97f6fbe1095e1723a472a3e0cf91fd4dd7f  roborazzi-core-android-1.77.0.module
1b39e025246120ca101c02664033243936d9f36114c519bee249505a243c76c7  roborazzi-core-android-1.77.0.aar
PINS
  fi
  if [[ ! -e "$work/kotlinx-coroutines-bom.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-bom/1\.8\.1/kotlinx-coroutines-bom-1\.8\.1\.pom'\. Received status code 429 " "$build_log"; then
    stage_fixture org.jetbrains.kotlinx kotlinx-coroutines-bom 1.8.1 pom <<'PINS' || :
563e4aa29fa8fe09a6e1746d0a5b51308f7c7dedc468dc5a0ca810a485877030  kotlinx-coroutines-bom-1.8.1.pom
PINS
  fi
  if [[ ! -e "$work/kotlinx-coroutines-core-jvm.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1\.8\.1/kotlinx-coroutines-core-jvm-1\.8\.1\.(pom|module|jar)'\. Received status code 429 " "$build_log"; then
    stage_fixture org.jetbrains.kotlinx kotlinx-coroutines-core-jvm 1.8.1 pom module jar <<'PINS' || :
47c6a50b14151e8faf7f350a95235c37d12abc38bfb055b668974293172daf2c  kotlinx-coroutines-core-jvm-1.8.1.pom
09b81c9d11c2deebf133ad87b707927c1f04099cb611ef008c7725b3eb308329  kotlinx-coroutines-core-jvm-1.8.1.module
f3d4f5de1c391bbcc20f3b3435ccbac013521e76b6902d7d59635ec15c1f797e  kotlinx-coroutines-core-jvm-1.8.1.jar
PINS
  fi
  if [[ ! -e "$work/sshj.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/com/hierynomus/sshj/0\.50\.0/sshj-0\.50\.0\.(pom|module|jar)'\. Received status code 429 " "$build_log"; then
    stage_fixture com.hierynomus sshj 0.50.0 pom module jar <<'PINS' || :
0e3632027889afd4a782c5123fb411cda51b39334f7954277148ba2da7a924eb  sshj-0.50.0.pom
b561ded426a21a1781905c408b48dc1c2ab3aeec2c4e41d886d21d5a358667a4  sshj-0.50.0.module
9fa5aef244caa567f74281cc3280d7de0cb5dfdef1d53dcb5e39b2820e66ed2e  sshj-0.50.0.jar
PINS
  fi
  echo "::warning::Maven Central rate-limited the Android dependency download. Retrying the same Gradle build in $delay seconds."
  sleep "$delay"
done

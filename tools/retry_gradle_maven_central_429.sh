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

stage_sandbox() {
    stage_fixture org.robolectric sandbox 4.17 pom module jar <<'PINS' || :
afd922c4b79db9b38d6eba6bd3e3e8ff2c4b01d5baf43c1178455cbfacaecc1e  sandbox-4.17.jar
8da3412ec68a1969bb471037b708470718fa4f23a37f751bbd8daf2620739e59  sandbox-4.17.module
7ff4517e1aea80b419395dabc763c1a4484bfd8037c3f2aa8d4f4126ab54995c  sandbox-4.17.pom
PINS
}

stage_nativeruntime() {
    stage_fixture org.robolectric nativeruntime 4.17 pom module jar <<'PINS' || :
d79187d1241f3b7cc7a3338678874329aa0d6de9fc7bc9f8a1d7b350d9d777fd  nativeruntime-4.17.jar
8a99312c3859f05229c3f01dc805051f76a58f6e6c759b6e2c64345c47ebb8c0  nativeruntime-4.17.module
6f45b5afcc5e6664e8ca06cd0bb94df510167ab3e7cd7d438ba789ef9af6819b  nativeruntime-4.17.pom
PINS
}

stage_resolver() {
    stage_fixture org.robolectric plugins-maven-dependency-resolver 4.17 pom jar <<'PINS' || :
a833b576c740a3e387e849e777d0a97aab41a2ababcf6f87c7e54dfcace88d0c  plugins-maven-dependency-resolver-4.17.jar
95ae9e466f9cb21edb598c0ea574d2d9aa0b58b9b2d6c75120c51385a6139f45  plugins-maven-dependency-resolver-4.17.pom
PINS
}

stage_reflector() {
    stage_fixture org.robolectric utils-reflector 4.17 pom module jar <<'PINS' || :
f80de68e0f8538b6204576af42eeea9e6806426dcf313558d7df16d4cabc4f41  utils-reflector-4.17.jar
8d9cb2d63759e697ec36493eb01b2c5e7641c967f4326ac29ade9c8bc1b84041  utils-reflector-4.17.module
6c20b18a810c42d98e4496f2425664b22388cba5583e0f44b5abe726e8ff4bfd  utils-reflector-4.17.pom
PINS
}

stage_resources() {
    stage_fixture org.robolectric resources 4.17 pom module jar <<'PINS' || :
17f3c8a1f853960ffdcd267e9dd92cfd8566c2d499d3c7c90d386da482863560  resources-4.17.pom
0ce1722e70dcd9d5009ac73f14c752ffac350368b506ca8df8a835893504beb5  resources-4.17.module
56a68e8e0f79a0a57ba50fa04a3b688794478e1f1e86a060d98332da01177118  resources-4.17.jar
PINS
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
  if [[ ! -e "$work/sandbox.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/robolectric/sandbox/4\.17/sandbox-4\.17\.(pom|module|jar)'\. Received status code 429 " "$build_log"; then
    stage_sandbox
  fi
  if [[ ! -e "$work/plugins-maven-dependency-resolver.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/robolectric/plugins-maven-dependency-resolver/4\.17/plugins-maven-dependency-resolver-4\.17\.(pom|jar)'\. Received status code 429 " "$build_log"; then
    stage_resolver
  fi
  if [[ ! -e "$work/nativeruntime.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/robolectric/nativeruntime/4\.17/nativeruntime-4\.17\.(pom|module|jar)'\. Received status code 429 " "$build_log"; then
    stage_nativeruntime
  fi
  if [[ ! -e "$work/utils-reflector.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/robolectric/utils-reflector/4\.17/utils-reflector-4\.17\.(pom|module|jar)'\. Received status code 429 " "$build_log"; then
    stage_reflector
  fi
  if [[ ! -e "$work/resources.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/robolectric/resources/4\.17/resources-4\.17\.(pom|module|jar)'\. Received status code 429 " "$build_log"; then
    stage_resources
  fi
  if [[ ! -e "$work/json.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/json/json/20240303/json-20240303\.(pom|jar)'\. Received status code 429 " "$build_log"; then
    stage_fixture org.json json 20240303 pom jar <<'PINS' || :
994baf5d89bf4caa5ce968e4c4eab135c8f9783ecf4d2b7b0e9d1c8a4ddf1e4f  json-20240303.pom
3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed  json-20240303.jar
PINS
  fi
  # One Android test classpath can hit several dependencies in series
  # after JSON, exhausting four attempts. Keep the existing retry budget.
  if grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/io/github/takahirom/roborazzi/(roborazzi(-core-android|-compose)?)/1\.77\.0/\2-1\.77\.0\.(pom|module|aar)'\. Received status code 429 " "$build_log" ||
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/com/dropbox/differ/differ-jvm/0\.3\.0/differ-jvm-0\.3\.0\.(pom|module|jar)'\. Received status code 429 " "$build_log" ||
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/robolectric/(robolectric|shadows-framework|junit)/4\.17/\2-4\.17\.(pom|module|jar)'\. Received status code 429 " "$build_log"; then
    family_ok=true
    if [[ ! -e "$work/roborazzi.gradle" ]]; then
      stage_fixture io.github.takahirom.roborazzi roborazzi 1.77.0 pom module aar <<'PINS' || family_ok=false
edcf2e52901e22c7a1bb65dd666b873c81257c6fa77fb847640a8442800dc838  roborazzi-1.77.0.pom
6459eca22bccbd0220fe7a289c9f9ffcf647e34c7b98aaec2cef715820752adc  roborazzi-1.77.0.module
8274c333ef3d4f56ff3b597b541fcc02c4545b942f893b1a0d4bd7069a5d1ea6  roborazzi-1.77.0.aar
PINS
    fi
    if [[ $family_ok == true && ! -e "$work/roborazzi-core-android.gradle" ]]; then
      stage_fixture io.github.takahirom.roborazzi roborazzi-core-android 1.77.0 pom module aar <<'PINS' || family_ok=false
3101dbe7b363f1554cebacd5be94e9913ebd19ba9b0b8681b0f2a485165e2edc  roborazzi-core-android-1.77.0.pom
a32fd134efd89b65fe9c3bd1b5f1a97f6fbe1095e1723a472a3e0cf91fd4dd7f  roborazzi-core-android-1.77.0.module
1b39e025246120ca101c02664033243936d9f36114c519bee249505a243c76c7  roborazzi-core-android-1.77.0.aar
PINS
    fi
    if [[ $family_ok == true && ! -e "$work/roborazzi-compose.gradle" ]]; then
      stage_fixture io.github.takahirom.roborazzi roborazzi-compose 1.77.0 pom module aar <<'PINS' || family_ok=false
6a81bad7e94472096b79334668debf50a1676cb7917affd5814ffd27214cbd53  roborazzi-compose-1.77.0.pom
4211fe58a2a3be75df288a6ff5fe02c22357c236a43d23cdbbc0dbe22f8d2975  roborazzi-compose-1.77.0.module
7f064c546264c830182de055d1c6517c68e71ea98248d3427878c3ef9d605530  roborazzi-compose-1.77.0.aar
PINS
    fi
    if [[ $family_ok == true && ! -e "$work/differ-jvm.gradle" ]]; then
      stage_fixture com.dropbox.differ differ-jvm 0.3.0 pom module jar <<'PINS' || family_ok=false
d435ab1f4c5f25a51079c03bfa0052d9929471e3195719b0c3f449af7b4da246  differ-jvm-0.3.0.jar
bc2caa24b8f55e0eb11369059a50e5991f4c1abf42f657dab9191c38f83f69d1  differ-jvm-0.3.0.module
8a8169a6d154aa4f1a91c4448dee3f308bfa24b9f22055d355ab1cd323ce29ae  differ-jvm-0.3.0.pom
PINS
    fi
    if [[ $family_ok == true && ! -e "$work/robolectric.gradle" ]]; then
      stage_fixture org.robolectric robolectric 4.17 pom module jar <<'PINS' || family_ok=false
91450984a7e1b6cfec9c71573372dc0cbd1ccc10a76fbc768b0de499254dae20  robolectric-4.17.pom
bb9a5b95e2ffdf9a208426df42f16ff3f92a06d6ef53b3d1b82d01969e9ec650  robolectric-4.17.module
69e5bc128ba8d1fbb09d36bfb8a617018d6a3a418f77d44b36e7aca6747f14ea  robolectric-4.17.jar
PINS
    fi
    if [[ $family_ok == true && ! -e "$work/shadows-framework.gradle" ]]; then
      stage_fixture org.robolectric shadows-framework 4.17 pom module jar <<'PINS' || family_ok=false
fbbc5fd8806155634188db867f1183c6998a91a81e4e808813ac9406d92e97fa  shadows-framework-4.17.pom
570ecb8b1614cbe8cd33733ef77470614acfa39f3f485ccca70f757cae13f808  shadows-framework-4.17.module
ee580073a51a045e3950280c16e7d07382cd47f9049053a01f7a6d1dcc6a0527  shadows-framework-4.17.jar
PINS
    fi
    if [[ $family_ok == true && ! -e "$work/junit.gradle" ]]; then
      stage_fixture org.robolectric junit 4.17 pom module jar <<'PINS' || family_ok=false
c87b68b9ec1d61ebbd58a606061963226ced898d6a7fe2aa45a32666a8579a9d  junit-4.17.pom
e498f1fa46d5b143a96c7e90c0fc6371f7f7bd0706c09f63907c4d3cd25ee6c0  junit-4.17.module
33b836ebbfdf91ea24a6b074b859b97c8afbc6fe163751fc0cda9fa673d218e5  junit-4.17.jar
PINS
    fi
    if [[ $family_ok == true && ! -e "$work/sandbox.gradle" ]]; then
      stage_sandbox
    fi
    if [[ $family_ok == true && ! -e "$work/resources.gradle" ]]; then
      stage_resources
    fi
    if [[ $family_ok == true && ! -e "$work/plugins-maven-dependency-resolver.gradle" ]]; then
      stage_resolver
    fi
    if [[ $family_ok == true && ! -e "$work/nativeruntime.gradle" ]]; then
      stage_nativeruntime
    fi
    if [[ $family_ok == true && ! -e "$work/utils-reflector.gradle" ]]; then
      stage_reflector
    fi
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
  # Once SSHJ resolves, Gradle can report both dependencies on the next
  # attempt. Resolve the SLF4J parent chain in the same bounded fallback.
  if grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/(com/hierynomus/asn-one/0\.8\.0/asn-one-0\.8\.0\.(pom|module|jar)|org/slf4j/(slf4j-(api|parent|bom))/2\.0\.17/\4-2\.0\.17\.(pom|jar))'\. Received status code 429 " "$build_log"; then
    family_ok=true
    if [[ $family_ok == true && ! -e "$work/asn-one.gradle" ]]; then
      stage_fixture com.hierynomus asn-one 0.8.0 pom module jar <<'PINS' || family_ok=false
01117d104a1d98f6c00783a500aee7b7f1b60a46a5b09db183a5e3ec30bcbc27  asn-one-0.8.0.pom
515b2bec4fa221344ccf924da9f3d62330075e65b8a1a6bbe76f63ce55804fee  asn-one-0.8.0.module
9077467e27d52e39343384624e3916131b9b184de3485eab9a45e8c0fbb41638  asn-one-0.8.0.jar
PINS
    fi
    if [[ $family_ok == true && ! -e "$work/slf4j-bom.gradle" ]]; then
      stage_fixture org.slf4j slf4j-bom 2.0.17 pom <<'PINS' || family_ok=false
f78d27b642b4b886eb839fc102b5cd9fe7f30f37599ffe68185be4e1609031e9  slf4j-bom-2.0.17.pom
PINS
    fi
    if [[ $family_ok == true && ! -e "$work/slf4j-parent.gradle" ]]; then
      stage_fixture org.slf4j slf4j-parent 2.0.17 pom <<'PINS' || family_ok=false
95cd71e852dfdb29126e58b7b939d57ec2b2e6024391852e0b545dee082bbf3b  slf4j-parent-2.0.17.pom
PINS
    fi
    if [[ $family_ok == true && ! -e "$work/slf4j-api.gradle" ]]; then
      stage_fixture org.slf4j slf4j-api 2.0.17 pom jar <<'PINS' || family_ok=false
150c40287f7cecdc21b9380caac98e928c4f33c023db6b348df1c5ac977026bf  slf4j-api-2.0.17.pom
7b751d952061954d5abfed7181c1f645d336091b679891591d63329c622eb832  slf4j-api-2.0.17.jar
PINS
    fi
  fi
  if [[ ! -e "$work/bc-jdk18on-bom.gradle" ]] &&
     grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/org/bouncycastle/bc-jdk18on-bom/1\.85/bc-jdk18on-bom-1\.85\.(pom|module)'\. Received status code 429 " "$build_log"; then
    stage_fixture org.bouncycastle bc-jdk18on-bom 1.85 pom module <<'PINS' || :
d9628899e9fcb11a0751e7f2f0d42785ab729d1bb69831b9c63c3b1d05c3357b  bc-jdk18on-bom-1.85.pom
e875dd54bcaf36f38c0e9442b413e2ffd309ba1cde028c36e65aa0ef8c89158b  bc-jdk18on-bom-1.85.module
PINS
  fi
  if grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/com/google/errorprone/error_prone_annotations/2\.30\.0/error_prone_annotations-2\.30\.0\.(pom|jar)'\. Received status code 429 " "$build_log"; then
    if [[ ! -e "$work/error_prone_parent.gradle" ]]; then
      stage_fixture com.google.errorprone error_prone_parent 2.30.0 pom <<'PINS' || :
5e8834ccc0e5ed0c72f306c250b518e6ad10d075a9b7b910cf695cba1ee02a2d  error_prone_parent-2.30.0.pom
PINS
    fi
    if [[ -e "$work/error_prone_parent.gradle" && ! -e "$work/error_prone_annotations.gradle" ]]; then
      stage_fixture com.google.errorprone error_prone_annotations 2.30.0 pom jar <<'PINS' || :
f713849c23b34953e854565dce8aa795cae0c1416611b720c21461322c795f86  error_prone_annotations-2.30.0.pom
144f3aefbd6e27daec55d3753b2c6b13c1afdaf0cf04816cdb564588ed92f1bd  error_prone_annotations-2.30.0.jar
PINS
    fi
  fi
  echo "::warning::Maven Central rate-limited the Android dependency download. Retrying the same Gradle build in $delay seconds."
  sleep "$delay"
done

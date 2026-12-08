#!/usr/bin/env bash
# Usage: shrink-api29.sh /path/to/jdk /path/to/Android/SDK /path/to/pinned-jars [new-dex-output]
set -euo pipefail
jdk=$(realpath "$1")
sdk=$(realpath "$2")
jars=$(realpath "$3")
output=${4:-}
if [[ -n "$output" ]]; then output=$(realpath -m "$output"); fi
probe=$(realpath "$(dirname "$0")/SevenZProbe.java")
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
cd "$scratch"
mkdir classes dex
"$jdk/bin/javac" --release 11 -cp "$jars/*" -d classes "$probe"
"$jdk/bin/jar" -cf probe.jar -C classes .
cat > rules.txt <<'RULES'
-keep class io.github.gamesbyian.chunks.sevenzprobe.SevenZProbe { public static void main(java.lang.String[]); }
# Android Class.getEnumConstants() invokes values() reflectively. SevenZMethod.byId uses it.
-keepclassmembers enum org.apache.commons.compress.archivers.sevenz.SevenZMethod {
    public static org.apache.commons.compress.archivers.sevenz.SevenZMethod[] values();
}
RULES

# This compiles a DEX feasibility witness, not an app package. Do not treat
# the DEX as distribution-ready or use it to waive dependency-notice bundling.
"$jdk/bin/java" -cp "$sdk/build-tools/36.0.0/lib/d8.jar" com.android.tools.r8.R8 \
    --release --min-api 29 --lib "$sdk/platforms/android-29/android.jar" \
    --pg-conf rules.txt --no-data-resources --output dex probe.jar \
    "$jars/commons-compress-1.28.0.jar" "$jars/commons-io-2.20.0.jar" \
    "$jars/commons-lang3-3.18.0.jar" "$jars/xz-1.10.jar"
test -s dex/classes.dex
printf 'Shrunk API 29 witness: %s DEX bytes\n' "$(wc -c < dex/classes.dex)"
sha256sum dex/classes.dex
if [[ -n "$output" ]]; then install -m 0444 dex/classes.dex "$output"; fi

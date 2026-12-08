#!/usr/bin/env bash
set -euo pipefail
work=$(mkdir -p -- "$1" && realpath "$1")
jars=$(realpath "$2")
sevenzip=$(realpath "$3")
root=$(realpath "$(dirname "$0")")
sdk="${ANDROID_HOME:?}"
bt="$sdk/build-tools/36.0.0"
platform="$sdk/platforms/android-35/android.jar"
test -f "$platform" && test -x "$bt/aapt2"
mkdir "$work"/{classes,dex,assets,fixture}
(
    cd "$work/fixture"
    python3 -c 'import random,sys; sys.stdout.buffer.write(random.Random(9).randbytes(24000))' > split.bin
    "$sevenzip" a -t7z -m0=lzma2 -md=64k -mmt=1 -mhe=on -ppublic-synthetic-witness -v10k split.7z split.bin >/dev/null
    sha256sum split.bin | cut -d' ' -f1 > "$work/expected"
    cp split.7z.{001,002,003} "$work/assets/"
)
for jar in "$jars"/commons-*.jar; do
    name=$(basename "$jar" .jar)
    for notice in LICENSE NOTICE; do
        unzip -p "$jar" "META-INF/$notice.txt" > "$work/assets/$name-$notice.txt"
        test -s "$work/assets/$name-$notice.txt"
    done
done
curl --fail --silent --show-error --retry 3 --output "$work/assets/xz-1.10-LICENSE.txt" \
    https://raw.githubusercontent.com/tukaani-project/xz-java/v1.10/COPYING
printf '1e77ef26cee5216d6531e49cbf2f6111a0270dc7b322fc65477063c5aff88766  %s\n' "$work/assets/xz-1.10-LICENSE.txt" |
    sha256sum -c --status
javac --release 11 -classpath "$platform:$jars/*" -d "$work/classes" "$root"/*.java
jar -cf "$work/probe.jar" -C "$work/classes" .
cat > "$work/keep.txt" <<'RULES'
-keep class io.github.gamesbyian.chunks.sevenzprobe.IsolatedSevenZipService { public *; }
-keep class io.github.gamesbyian.chunks.sevenzprobe.IsolatedSevenZipInstrumentation { public *; }
-keepclassmembers enum org.apache.commons.compress.archivers.sevenz.SevenZMethod {
    public static org.apache.commons.compress.archivers.sevenz.SevenZMethod[] values();
}
RULES
java -cp "$bt/lib/d8.jar" com.android.tools.r8.R8 --release --min-api 29 --lib "$platform" \
    --pg-conf "$work/keep.txt" --no-data-resources --output "$work/dex" "$work/probe.jar" "$jars"/*.jar
"$bt/aapt2" link -o "$work/unsigned.apk" -I "$platform" --manifest "$root/AndroidManifest.xml" -A "$work/assets"
cp "$work/dex/classes.dex" "$work/classes.dex"
(cd "$work" && zip -q -0 unsigned.apk classes.dex)
"$bt/zipalign" -P 16 -f 4 "$work/unsigned.apk" "$work/aligned.apk"
keytool -genkeypair -keystore "$work/probe.jks" -storepass throwaway -keypass throwaway -alias fixture -keyalg RSA \
    -keysize 2048 -validity 2 -dname CN=Chunks-Disposable-7z
"$bt/apksigner" sign --ks "$work/probe.jks" --ks-pass pass:throwaway --key-pass pass:throwaway \
    --out "$work/probe.apk" "$work/aligned.apk"
"$bt/apksigner" verify "$work/probe.apk"
for notice in "$work"/assets/*-{LICENSE,NOTICE}.txt; do
    unzip -p "$work/probe.apk" "assets/$(basename "$notice")" | cmp - "$notice"
done
sha256sum "$work/probe.apk"

#!/usr/bin/env bash
set -euo pipefail
work="${1:?disposable runner output directory}"
test -d "$work/lib/x86_64"
test -d "$work/lib/arm64-v8a"
bt="$ANDROID_HOME/build-tools/35.0.0"
platform="$ANDROID_HOME/platforms/android-35/android.jar"
if [ ! -x "$bt/aapt2" ] || [ ! -f "$platform" ]; then
  "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "build-tools;35.0.0" "platforms;android-35"
fi
mkdir -p "$work/classes" "$work/dex" "$work/assets"
cp app/src/androidTest/assets/rar-volume-review/Verified.part{1,2}.rar "$work/assets/"
unrar_commit=cacdcb8cbe1813b6151e3f92f2ccec7afe4d6a41
unrar_license_sha=6ecc1687808b7d66b24f874755abfed7464d9751ed0001cd4e8e5d9bf397ff8a
test "$(git -C upstream-unrar rev-parse HEAD)" = "$unrar_commit"
git -C upstream-unrar show "$unrar_commit:license.txt" > "$work/assets/UnRAR-LICENSE.txt"
printf '%s  %s\n' "$unrar_license_sha" "$work/assets/UnRAR-LICENSE.txt" | sha256sum -c --status
test "$(git -C upstream-rarfile-fixtures rev-parse HEAD)" = d2f7df6fc843dae356fd6b0a85971dc36fd6e757
# Only the nine known files; never package the upstream tree or other fixtures.
for name in rar3-old.rar rar3-old.r00 rar3-old.r01 rar3-vols.part{1,2,3}.rar rar5-vols.part{1,2,3}.rar; do
  cp "upstream-rarfile-fixtures/test/files/$name" "$work/assets/$name"
done
cp upstream-rarfile-fixtures/LICENSE "$work/assets/rarfile-fixtures-LICENSE.txt"
junrar_commit=51ea7dc09262bd56cd191159acddea31bee65c5b
test "$(git -C upstream-junrar-fixtures rev-parse HEAD)" = "$junrar_commit"
cp upstream-junrar-fixtures/src/test/resources/com/github/junrar/volumes/new-part/test-documents.part{1,2,3}.rar "$work/assets/"
cp experiments/unrar-app-probe/compressed4.expected.txt "$work/assets/"
cp upstream-junrar-fixtures/LICENSE "$work/assets/junrar-fixtures-LICENSE.txt"
javac --release 8 -classpath "$platform" -d "$work/classes" experiments/unrar-app-probe/*.java
mapfile -t classes < <(find "$work/classes" -name '*.class' -type f | sort)
"$bt/d8" --min-api 29 --lib "$platform" --output "$work/dex" "${classes[@]}"
"$bt/aapt2" link -o "$work/unsigned.apk" -I "$platform" --manifest experiments/unrar-app-probe/AndroidManifest.xml -A "$work/assets"
cp "$work/dex/classes.dex" "$work/classes.dex"
(cd "$work" && zip -q -0 unsigned.apk classes.dex lib/x86_64/libchunks_unrar_probe.so lib/arm64-v8a/libchunks_unrar_probe.so lib/x86_64/libchunks_unrar_fd_probe.so lib/arm64-v8a/libchunks_unrar_fd_probe.so)
"$bt/zipalign" -P 16 -f 4 "$work/unsigned.apk" "$work/aligned.apk"
keytool -genkeypair -keystore "$work/probe.jks" -storepass throwaway -keypass throwaway -alias t -keyalg RSA -keysize 2048 -validity 2 -dname CN=UnRAR-Probe
"$bt/apksigner" sign --ks "$work/probe.jks" --ks-pass pass:throwaway --key-pass pass:throwaway --out "$work/probe.apk" "$work/aligned.apk"
"$bt/apksigner" verify "$work/probe.apk"
"$bt/zipalign" -c -P 16 4 "$work/probe.apk"
notice=assets/UnRAR-LICENSE.txt
test "$(unzip -Z1 "$work/probe.apk" | grep -Fxc "$notice")" = 1
unzip -p "$work/probe.apk" "$notice" | cmp - "$work/$notice"
printf 'CHUNKS_UNRAR_NOTICE: source=%s sha256=%s packaged_bytes=identical\n' "$unrar_commit" "$unrar_license_sha"
unzip -l "$work/probe.apk"

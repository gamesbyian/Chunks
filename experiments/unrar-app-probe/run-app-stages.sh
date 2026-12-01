#!/usr/bin/env bash
set -euo pipefail

variant="${CHUNKS_ARCHIVE_APK_VARIANT:-debug}"
[[ "$variant" == debug || "$variant" == qaMinified ]]
app="app/build/outputs/apk/$variant/app-$variant.apk"
test="app/build/outputs/apk/androidTest/$variant/app-$variant-androidTest.apk"
pkg=io.github.gamesbyian.chunks
source_sha="$(git rev-parse HEAD)"
test "$source_sha" = "${GITHUB_SHA:?}"
test "$(adb shell getprop ro.kernel.qemu | tr -d '[:space:]')" = 1
scratch="$(mktemp -d)"
trap 'rm -rf -- "$scratch"' EXIT
printf 'CHUNKS_ARCHIVE_STAGE_SOURCE: commit=%s tree=%s\n' "$source_sha" "$(git rev-parse HEAD^{tree})"
adb install -r "$app"
adb install -r -t "$test"
package_dump="$(adb shell dumpsys package "$pkg")"
version="$(sed -n 's/^[[:space:]]*versionName=//p' <<<"$package_dump" | tr -d '\r' | sed -n 1p)"
if [[ "$version" != "0.1.0-dev+${source_sha:0:12}" ]]; then
  printf '%s\n' 'CHUNKS_ARCHIVE_STAGE_PACKAGE: unexpected-installed-version' >&2
  exit 1
fi
printf 'CHUNKS_ARCHIVE_STAGE_PACKAGE: app_id=%s version=%s\n' "$pkg" "$version"
pm_path="$(adb shell pm path "$pkg")"
device_path="$(sed -n 's/^package://p' <<<"$pm_path" | tr -d '\r')"
timeout 45s bash tools/verify_installed_apk_bytes.sh "$app" "$device_path" "$scratch/installed.apk"
adb logcat -c
set +e
timeout 180s adb shell am instrument -w -r \
  -e class 'io.github.gamesbyian.chunks.LocalArchiveInventoryInstrumentedTest#actualCompleteRarSetCanBeInspectedWhileOtherTorrentPiecesRemainCorrupt' \
  -e chunksArchiveDecode true \
  -e chunksArchivePublish true \
  -e chunksArchiveAppWorker true \
  -e chunksArchiveAutomatic true \
  -e chunksArchiveControls true \
  "$pkg.test/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee unrar-app-stages.raw
statuses=("${PIPESTATUS[@]}")
set -e
for result in "${statuses[@]}"; do
  if (( result != 0 )); then exit "$result"; fi
done
python3 tools/parse_instrumentation_stream.py --raw unrar-app-stages.raw --junit unrar-app-stages.xml
grep -Fx 'OK (1 test)' unrar-app-stages.raw
markers="$(adb logcat -d -s 'ChunksArchiveStages:I' '*:S')"
grep -F 'decoded=1048 source_verified=true torrent_incomplete=true source_preserved=true' <<<"$markers"
grep -F 'published=1048 deduplicated=true torrent_incomplete=true source_preserved=true' <<<"$markers"
grep -F 'app_worker=published_with_independent_death' <<<"$markers"
grep -F 'automatic=both_modes_verified off_combinations_refused=true' <<<"$markers"
grep -F 'automatic_options=defaults_and_persistence_verified' <<<"$markers"

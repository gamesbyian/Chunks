#!/usr/bin/env bash
set -euo pipefail

app=app/build/outputs/apk/debug/app-debug.apk
test=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
sha256sum "$app" "$test"
adb install -r "$app"
adb install -r -t "$test"
adb logcat -c
set +e
timeout 180s adb shell am instrument -w -r \
  -e class 'io.github.gamesbyian.chunks.LocalArchiveInventoryInstrumentedTest#actualCompleteRarSetCanBeInspectedWhileOtherTorrentPiecesRemainCorrupt' \
  -e chunksArchiveDecode true \
  io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner 2>&1 | tee unrar-app-stages.raw
statuses=("${PIPESTATUS[@]}")
set -e
for result in "${statuses[@]}"; do
  if (( result != 0 )); then exit "$result"; fi
done
python3 tools/parse_instrumentation_stream.py --raw unrar-app-stages.raw --junit unrar-app-stages.xml
grep -Fx 'OK (1 test)' unrar-app-stages.raw
adb logcat -d -s 'ChunksArchiveStages:I' '*:S' |
  grep -F 'decoded=1048 source_verified=true torrent_incomplete=true source_preserved=true'

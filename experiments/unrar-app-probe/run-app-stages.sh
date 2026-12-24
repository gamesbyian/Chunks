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
adb install --no-incremental -r "$app"
adb install --no-incremental -r -t "$test"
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
case_name='io.github.gamesbyian.chunks.LocalArchiveInventoryInstrumentedTest#actualCompleteRarSetCanBeInspectedWhileOtherTorrentPiecesRemainCorrupt'
recovery_id="$(od -An -N8 -tx1 /dev/urandom | tr -d '[:space:]')"
[[ "$recovery_id" =~ ^[0-9a-f]{16}$ ]]
run_stage() {
  local evidence="$1"
  shift
  set +e
  timeout 600s adb shell am instrument -w -r -e class "${stage_case:-$case_name}" "$@" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" 2>&1 | tee "$evidence.raw"
  local statuses=("${PIPESTATUS[@]}")
  set -e
  for result in "${statuses[@]}"; do
    if (( result != 0 )); then
      adb logcat -d -s 'ChunksArchiveStages:I' '*:S' | tail -n 40 || true
      adb logcat -d -t 300 '*:I' | grep -iE 'chunks|sevenzip|archive|AndroidRuntime|ActivityManager|lowmemory|binder' | tail -n 120 || true
      return "$result"
    fi
  done
  python3 tools/parse_instrumentation_stream.py --raw "$evidence.raw" --junit "$evidence.xml"
  grep -Fx 'OK (1 test)' "$evidence.raw"
}
run_stage unrar-app-stages \
  -e chunksArchiveCorpus true \
  -e chunksArchiveDecode true \
  -e chunksArchivePublish true \
  -e chunksArchiveAppWorker true \
  -e chunksArchiveAutomatic true \
  -e chunksArchiveControls true \
  -e chunksArchiveRecoveryId "$recovery_id"
markers="$(adb logcat -d -s 'ChunksArchiveStages:I' '*:S')"
grep -F 'manual_password_review=verified fresh_secret_required=true no_publication=true' <<<"$markers"
grep -F 'manual_members=3 empty_encrypted_refusals=2 password_rar5_publications=3 solid_rar4=1 mixed_password_refused=1' <<<"$markers"
grep -F 'app_worker_corpus=legacy4,modern4,modern5 bytes_each=207050 missing_middle_withheld=true originals_intact=true' <<<"$markers"
grep -E 'large_in_place volumes=[0-9]+ bytes=142610435 published_verified=true deduplicated=true originals_intact=true' <<<"$markers"
grep -F 'extract_all members=2 cleanup_eligible=true' <<<"$markers"
grep -F 'rar_automatic_multi saved=2 skipped_nested=1 no_redecode=true cleanup_after_rest=true' <<<"$markers"
grep -F 'automatic_flat_video published_verified=true cleanup_eligible=true' <<<"$markers"
grep -E 'local_zip pinned=true bytes=[0-9]+ saved_verified=2 deduplicated=true crc_refused=true unsafe_refused=true originals_intact=true' <<<"$markers"
grep -F 'zip_cleanup unsupported_member_ineligible=true extract_all_eligible=true removed=1 others_intact=true' <<<"$markers"
grep -F 'zip_automatic exact_top_level=1 nested_and_renamed_skipped=2 deduplicated=true' <<<"$markers"
grep -F 'decoded=1048 source_verified=true torrent_incomplete=true source_preserved=true' <<<"$markers"
grep -F 'published=1048 deduplicated=true torrent_incomplete=true source_preserved=true' <<<"$markers"
grep -F 'app_worker=published_with_independent_death' <<<"$markers"
grep -F 'automatic=both_modes_verified off_combinations_refused=true' <<<"$markers"
grep -F 'automatic_options=defaults_and_persistence_verified' <<<"$markers"
grep -F 'archive_reenabled_does_not_revive_decoder=true' <<<"$markers"
grep -F 'archive_worker_refused_binding_then_fresh_decode=true' <<<"$markers"
grep -F 'archive_cold_phase=retained_exact_fixture' <<<"$markers"
grep -F 'archive_cold_phase=pending_before_publication' <<<"$markers"
adb shell am force-stop "$pkg"
adb logcat -c
run_stage unrar-app-cold \
  -e chunksArchiveRecoveryId "$recovery_id" \
  -e chunksArchiveRecoveryPhase recover
markers="$(adb logcat -d -s 'ChunksArchiveStages:I' '*:S')"
grep -F 'archive_cold_phase=exact_receipt_reused_no_decode' <<<"$markers"
grep -F 'archive_cold_phase=pending_preserved_no_decode' <<<"$markers"
adb logcat -c
stage_case='io.github.gamesbyian.chunks.LocalArchiveInventoryInstrumentedTest#largeSplitSevenZipIsSavedAutomatedAndCleanedUpExactly' \
  run_stage unrar-app-sevenzip -e chunksArchiveSevenZip true
markers="$(adb logcat -d -s 'ChunksArchiveStages:I' '*:S')"
grep -E 'large_7z volumes=[0-9]+ bytes=[0-9]+ members=2 saved_verified=2 deduplicated=true corrupt_refused=true originals_intact=true' <<<"$markers"
grep -F 'sevenzip_automatic exact_top_level=1 nested_and_renamed_skipped=2 deduplicated=true' <<<"$markers"
grep -F 'sevenzip_save_all one_decode=true reused_receipt=1 no_decode_when_saved=true' <<<"$markers"
grep -E 'sevenzip_cleanup partial_ineligible=true removed=[0-9]+ others_intact=true' <<<"$markers"
# The minified app keeps no 7z writer, which this fixture needs.
if [[ "$variant" == debug ]]; then
  adb logcat -c
  stage_case='io.github.gamesbyian.chunks.InstalledNestedZipTest#filesInsideRarAndSevenZipSetsInAZipAreSavedAndCountTowardsCleanup' \
    run_stage unrar-app-zip-sets
  markers="$(adb logcat -d -s 'ChunksArchiveStages:I' '*:S')"
  grep -F 'zip_inner_sets sevenzip=true rar=true nested=3 saved=7 cleanup_eligible=true' <<<"$markers"
  adb logcat -c
  stage_case='io.github.gamesbyian.chunks.InstalledNestedZipTest#archivesInsideATransfersOwnArchiveOpenAndShareItsReceipts' \
    run_stage unrar-app-root-sets
  markers="$(adb logcat -d -s 'ChunksArchiveStages:I' '*:S')"
  grep -F 'root_sets sevenzip=true rar=true shared_receipts=true cleanup_eligible=true' <<<"$markers"
fi

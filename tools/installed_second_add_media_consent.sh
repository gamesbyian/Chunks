#!/usr/bin/env bash
# Disposable emulator only. The receiver never forwards to a public provider.
set -euo pipefail
test "${CHUNKS_NATIVE_ADD_SHARD_INDEX:-}" = 0
test "$(adb shell getprop ro.kernel.qemu | tr -d '[:space:]')" = 1
test "$(git rev-parse HEAD)" = "${GITHUB_SHA:?}"

pkg=io.github.gamesbyian.chunks
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
case_class="$pkg.InstalledSecondAddMediaConsentInstrumentedTest"
candidate="$RUNNER_TEMP/chunks-prebuilt/chunks-app.apk"
test "$(cat "$RUNNER_TEMP/chunks-prebuilt/source-sha")" = "$GITHUB_SHA"
out="${RUNNER_TEMP:?}/chunks-second-add-media"
mkdir -p "$out"
scratch="$(mktemp -d)"
fixture_pid=
cleanup() {
  adb reverse --remove tcp:18091 >/dev/null 2>&1 || true
  if [[ -n "$fixture_pid" ]]; then kill "$fixture_pid" 2>/dev/null || true; fi
  rm -rf "$scratch"
}
trap cleanup EXIT

adb shell am force-stop "$pkg"
adb shell pm clear "$pkg" | grep -Fx Success
# Capture whole outputs before filtering: under pipefail an early-exiting
# reader (grep -m1, head) can SIGPIPE a still-writing producer and fail the
# step with 141 depending on timing (#2117 attempt 2).
pm_path="$(adb shell pm path "$pkg")"
device_path="$(tr -d '[:space:]' <<<"$pm_path" | grep '^package:' | sed -n 1p | cut -d: -f2-)"
aapt="${ANDROID_HOME:?}/build-tools/36.0.0/aapt"
badging="$("$aapt" dump badging "$candidate")"
version="$(grep -m1 '^package:' <<<"$badging" | awk -F "versionName='" '{print $2}' | cut -d "'" -f1)"
test -n "$version"
echo "CHUNKS_SECOND_ADD_MEDIA_SOURCE commit=$(git rev-parse HEAD) tree=$(git rev-parse HEAD^{tree})" | tee "$out/source.txt"
echo "CHUNKS_SECOND_ADD_MEDIA_PACKAGE app_id=$pkg version=$version" | tee "$out/package.txt"
bash tools/verify_installed_apk_bytes.sh "$candidate" "$device_path" "$scratch/installed.apk" | tee "$out/installed-sha256.txt"

openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=Disposable Chunks HTTPS fixture' \
  -addext 'subjectAltName=DNS:example.com,DNS:api.tvmaze.com,DNS:static.tvmaze.com' \
  -keyout "$scratch/key.pem" -out "$scratch/cert.pem" 2>/dev/null
cert="$(openssl x509 -in "$scratch/cert.pem" -outform DER | base64 -w0)"
python3 tools/installed_media_consent_fixture.py "$scratch/cert.pem" "$scratch/key.pem" "$scratch/port" &
fixture_pid="$!"
for ((attempt=0; attempt<50; attempt++)); do
  if [[ -s "$scratch/port" ]]; then break; fi
  kill -0 "$fixture_pid"
  sleep 0.1
done
host_port="$(cat "$scratch/port")"
adb reverse tcp:18091 "tcp:$host_port"
counts="http://127.0.0.1:$host_port/counts"
curl --fail --silent --max-time 3 "$counts" | grep -Fx '{}'

run_phase() {
  local method="$1" result=success parse_rc=0 digest_rc=0
  if ! timeout 240s adb shell am instrument -w -r -e class "$case_class#$method" \
      -e chunks_media_consent controlled -e chunks_media_cert "$cert" -e chunks_media_phase "$method" "$runner" \
      > "$scratch/$method.raw" 2>&1; then
    result=failure
  fi
  curl --fail --silent --max-time 3 "$counts" > "$out/$method-counts.json"
  # #2118: keep only the test's privacy-safe bounded diagnostic line (it never
  # names sources, URLs, hashes or provider content) beside the JUnit receipt.
  # Capture it BEFORE the parser: the parser exits nonzero for a failed test, and
  # under `set -e` that ended the script before this line was ever saved, so the
  # first two recurrences produced no diagnostic at all.
  # The signed-share review and network-precondition lines are matched field by
  # field, so nothing beyond counts, Booleans and fixed categories is kept.
  grep -oE 'Controlled HTTPS review was not retained: fixtureSourceRequests=([0-9]{1,4}|unavailable) ownerHasAnyReviewedTorrent=(true|false|unavailable) addFooterVisible=(true|false|unavailable) sourceFieldVisible=(true|false|unavailable) intakeProblem=(NONE|UNAVAILABLE|NO_HOST|LOCAL_NETWORK|PROXY|OFFLINE|TIMEOUT|REFUSED|NOT_FOUND|NOT_TORRENT|UNEXPECTED|BUSY|DOWNGRADE|WEB_PAGE|TOO_LARGE) online=(true|false|unavailable) metered=(true|false|unavailable)( |$)|CHUNKS_SAFE_DIAG media-network-precondition (unmetered initialMetered=(true|false)|initialOnline=(true|false) initialMetered=(true|false) online=(true|false) metered=(true|false))( |$)' \
    "$scratch/$method.raw" | sed 's/ $//' > "$out/$method-assertion.txt" || true
  tr -d '\r' < "$scratch/$method.raw" |
    grep -oE '^INSTRUMENTATION_STATUS: stack=java[.]lang[.]AssertionError: (Controlled first metadata request absent: sourceFetched=(true|false) online=(true|false) metered=(true|false) powerSaver=(true|false) onlineConsent=(true|false) automatic=(true|false) showArtwork=(true|false) downloadArtwork=(true|false) tvmazeEnabled=(true|false) localTransferPresent=(true|false) kind=(MOVIE|TV_SERIES|TV_SEASON|TV_EPISODE|VIDEO|MUSIC_ALBUM|AUDIO|AUDIOBOOK|BOOK|COMIC|MAGAZINE|GAME|SOFTWARE|DISC_IMAGE|ARCHIVE|DOCUMENT|IMAGE|ADULT|UNKNOWN)|Controlled stopped Add was not observed: phase=(EMPTY|REVIEWED|AUTHORIZED|WRITE_ATTEMPTED|READBACK_REQUIRED|OBSERVED_UNCERTAIN|JOB_CONFIRMED_START_UNVERIFIED|SESSION_CONFIRMED|VERIFIED|UNAVAILABLE) ticket=(true|false|unavailable) native=(NO_ENGINE|STOPPED|PRESENT_NOT_STOPPED|MISSING|UNAVAILABLE) submitVisible=(true|false|unavailable) continuationVisible=(true|false|unavailable) reviewedSourceExact=(true|false|unavailable) submitEnabled=(true|false|unavailable) visibleReason=(PRIOR_NATIVE_ACTION|ADMISSION_REFUSED|CLIENT_BUSY|PLACE_REFUSED|PLACE_PREFLIGHT_REFUSED|ARTWORK_PERSISTENCE|DUPLICATE|NONE|UNAVAILABLE))$' |
    sed 's/^INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: //' >> "$out/$method-assertion.txt" || true
  python3 tools/parse_instrumentation_stream.py --raw "$scratch/$method.raw" --junit "$out/$method.xml" \
    --require-case "$case_class#$method" || parse_rc=$?
  python3 tools/ci_failure_digest.py --suite "installed-second-add-media-$method" --status "$result" \
    --require-executed --glob "$out/$method.xml" --output "$out/$method-digest.json" || digest_rc=$?
  # Every receipt is saved first; a failed phase still fails the script.
  if [[ "$result" != success || "$parse_rc" -ne 0 || "$digest_rc" -ne 0 ]]; then
    # Read only fixed stages after the most recent controlled fixture click.
    # A missing callback and a failed log read have different meanings.
    local trace
    if trace="$(timeout 5s adb logcat -d -v raw -s 'ChunksLocalAdd:I' '*:S' 2>/dev/null)"; then
      awk -v marker="CHUNKS_LOCAL_ADD_STAGE fixture-submit phase=$method" '
        $0 == marker { seen=1; count=0; next }
        seen && /^CHUNKS_LOCAL_ADD_STAGE (click-received|review-stale|alias-invalid|duplicate|no-wanted-files|mutation-blocked|operation-started|place-missing|intent-refused|admission-requested|admission-refused|admission-client-busy|ticket-frozen|place-and-artwork-check|place-root-refused|place-subfolder-refused|artwork-check-refused|place-and-artwork-ready|partial-adoption-refused|native-boundary-entered|unverified-native-result|prewrite-failure|operation-cancelled|operation-failed)$/ || seen && /^CHUNKS_LOCAL_ADD_STAGE place-root-detail kind=(PUBLIC_DOWNLOADS|APP_STORAGE|REMOVABLE_APP_STORAGE) reason=(ROOT_UNAVAILABLE|RELATIVE_ROOT|SYMLINK_ROOT|MISSING_ROOT|ROOT_INSPECTION|DESTINATION_OCCUPIED_OR_UNKNOWN|EXCLUSIVE_WRITE|SOURCE_IDENTITY_AFTER_WRITE|SOURCE_SIZE_READBACK|SOURCE_BYTES_READBACK|SOURCE_READBACK|SOURCE_IDENTITY_AFTER_READBACK|SOURCE_IDENTITY_BEFORE_PUBLICATION|SOURCE_OR_DESTINATION_CHANGED|PUBLICATION_IDENTITY|PUBLICATION_SIZE_READBACK|PUBLICATION_BYTES_READBACK|IDENTITY_BEFORE_CLEANUP|EXCLUSIVE_PUBLICATION|PUBLISHED_IDENTITY|PUBLISHED_IDENTITY_BEFORE_CLEANUP|OWNED_DELETE|CLEANUP_ABSENCE)$/ {
          if (count < 16) stages[++count]=$0
        }
        END {
          if (!seen) print "CHUNKS_LOCAL_ADD_STAGE fixture-submit-not-observed"
          else if (!count) print "CHUNKS_LOCAL_ADD_STAGE callback-not-observed"
          else for (i=1; i<=count; i++) print stages[i]
        }' <<< "$trace" | tee "$out/$method-admission.txt"
    else
      printf '%s\n' 'CHUNKS_LOCAL_ADD_STAGE unavailable' | tee "$out/$method-admission.txt"
    fi
    # Separate a process failure from an Add rejection. Use the exact app's
    # newest Android lifecycle only and emit categories, never event messages.
    local events
    if events="$(timeout 5s adb logcat -d -b events -v brief -s am_proc_start am_crash am_kill am_proc_died '*:S' 2>/dev/null)"; then
      awk -v package="$pkg" '
        index($0, "," package ",") == 0 { next }
        /^I\/am_proc_start/ { started=1; crash=kill=died=native=0; next }
        started && /^I\/am_crash/ { crash=1; if (index($0,"Native crash")) native=1; next }
        started && /^I\/am_kill/ { kill=1; next }
        started && /^I\/am_proc_died/ { died=1 }
        END {
          printf "CHUNKS_CONTROLLED_MEDIA_EXIT: started=%d crashed=%d killed=%d died=%d native_crash=%d\n",
            started, crash, kill, died, native
        }' <<< "$events" | tee "$out/$method-process.txt"
    else
      printf '%s\n' 'CHUNKS_CONTROLLED_MEDIA_EXIT: unavailable' | tee "$out/$method-process.txt"
    fi
    echo "CHUNKS_SECOND_ADD_MEDIA_PHASE_FAILED method=$method run=$result parse=$parse_rc digest=$digest_rc"
    exit 1
  fi
}

run_phase sharedSignedLinkWaitsForReplacementAndExplicitFetch
adb shell am force-stop "$pkg"
run_phase phaseA_submitTwoSourcesAndRefreshInventory
adb shell am force-stop "$pkg"
run_phase phaseB_restoredExclusionAndFreshPositiveControl
adb shell am force-stop "$pkg"
echo 'CHUNKS_SECOND_ADD_MEDIA_ACCEPTANCE controlled_https=true exact_local_exclusion=true fresh_process=true positive_controls=2 signed_share_review=true'

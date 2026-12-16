#!/usr/bin/env bash
set -euo pipefail
apk="${1:?disposable signed probe APK}"
pkg=io.github.gamesbyian.chunks.unrarprobe
tmp="$(mktemp -d)"
trap 'adb uninstall "$pkg" >/dev/null 2>&1 || true; rm -rf "$tmp"' EXIT
# An incremental install may report success before a regular base.apk is
# visible. Install once, then retry only the read-only package query.
adb install --no-incremental "$apk"
installed=""
for attempt in 1 2 3 4; do
  if installed="$(timeout 10s adb shell pm path "$pkg" | tr -d '\r')" &&
      [[ "$installed" == package:/data/app/*/base.apk && "$installed" != *$'\n'* ]]; then
    break
  fi
  installed=""
  sleep 1
done
if [[ -z "$installed" ]]; then
  echo 'CHUNKS_UNRAR_PROBE: single installed base APK not confirmed' >&2
  exit 1
fi
timeout 45s bash tools/verify_installed_apk_bytes.sh "$apk" "${installed#package:}" "$tmp/installed.apk"
timeout 120s adb shell am instrument -w -r "$pkg/.WitnessInstrumentation" | tee "$tmp/result.txt"
grep -F 'CHUNKS_UNRAR_JNI: positive bytes=1048 sha256=05abc6df769ec4637bcb82ddc1b5514d910d62502b40c1336aa15436405e2696' "$tmp/result.txt"
for case in missing_last reversed duplicate corrupt truncated budget; do
  grep -F "CHUNKS_UNRAR_JNI: $case=refused" "$tmp/result.txt"
done
grep -F 'CHUNKS_UNRAR_JNI: positive_after_refusals bytes=1048 sha256=05abc6df769ec4637bcb82ddc1b5514d910d62502b40c1336aa15436405e2696' "$tmp/result.txt"
for kind in legacy4 modern4 modern5; do
  for label in positive positive_after_refusals; do
    grep -F "CHUNKS_UNRAR_JNI_CORPUS: $kind/$label bytes=207050 member_sha256=57613b4a0d18b31472c9abe90780dcaf834f4edf48e79008f027a99710cf3632,6805973b24128edda3148235c77a7f7b5a7a9be6272bc882a6e030871b2b18d1" "$tmp/result.txt"
  done
  for label in missing_middle missing_last corrupt_middle reversed_middle_last aggregate_budget; do
    grep -F "CHUNKS_UNRAR_JNI_CORPUS: $kind/$label=refused" "$tmp/result.txt"
  done
done
grep -F 'CHUNKS_UNRAR_JNI_CORPUS: PASS' "$tmp/result.txt"
grep -E 'CHUNKS_UNRAR_ISOLATED: private_path=(eacces|eperm|enoent|enotdir) parent_inode_and_bytes=verified accessible_control=verified negative_control=enotdir' "$tmp/result.txt"
for carrier in tmpfile memfd; do
  if [[ "$carrier" == memfd ]] && grep -E '^CHUNKS_UNRAR_ISOLATED: memfd=parent_readonly_reopen_(eacces|eperm) seals_and_parent_bytes=verified[[:space:]]*$' "$tmp/result.txt"; then
    # A classified unavailable alternate carrier is not an installed memfd pass.
    if grep -F 'CHUNKS_UNRAR_ISOLATED: memfd=verified' "$tmp/result.txt"; then exit 1; fi
    continue
  fi
  sealed=false
  [[ "$carrier" != memfd ]] || sealed=true
  grep -E "^CHUNKS_UNRAR_ISOLATED: $carrier readonly_input bytes=[1-9][0-9]* sha256=4cc78dae7289d222afae0c28a1e186c59dba7298cf49e7cfa25ad57230a054f7 distinct_uid=true private_path_denied=true sealed=$sealed write_refused=true[[:space:]]*$" "$tmp/result.txt"
  for control in wrong_length=refused named_inode=refused repeat=verified; do
    grep -F "CHUNKS_UNRAR_ISOLATED: $carrier $control" "$tmp/result.txt"
  done
  grep -F "CHUNKS_UNRAR_ISOLATED: $carrier=verified" "$tmp/result.txt"
done
grep -F 'CHUNKS_UNRAR_ISOLATED: PASS' "$tmp/result.txt"
for kind in compressed5 legacy4 modern4 modern5; do
  for label in positive positive_after_refusals; do
    grep -Fx "CHUNKS_UNRAR_ISOLATED_DECODE: $kind/$label verified source_bytes=verified" "$tmp/result.txt"
  done
  for label in missing_last reversed corrupt duplicate_inode budget; do
    grep -Fx "CHUNKS_UNRAR_ISOLATED_DECODE: $kind/$label refused source_bytes=verified" "$tmp/result.txt"
  done
done
grep -Fx 'CHUNKS_UNRAR_ISOLATED_DECODE: PASS formats=4 positives=8 refusals=20 distinct_uid=true' "$tmp/result.txt"
for reason in timeout cancel cpu memory address_space kernel_cpu; do
  grep -Fx "CHUNKS_UNRAR_ISOLATED_DECODE: compressed5/after_$reason verified source_bytes=verified" "$tmp/result.txt"
  grep -Fx "CHUNKS_UNRAR_WORKER: $reason pre_open_reached=true binder_death=true fresh_pid=true source_bytes=verified" "$tmp/result.txt"
done
grep -Fx 'CHUNKS_UNRAR_WORKER: process_cpu_threshold_ms=1000 observed=true' "$tmp/result.txt"
grep -Fx 'CHUNKS_UNRAR_WORKER: resident_growth_threshold_kib=32768 observed=true' "$tmp/result.txt"
grep -Fx 'CHUNKS_UNRAR_WORKER: address_space_limit_readback=true small_mapping=true oversized_mapping_enomem=true worker_retired=true' "$tmp/result.txt"
grep -Fx 'CHUNKS_UNRAR_WORKER: kernel_sigxcpu=true binder_death_before_wall=true' "$tmp/result.txt"
for label in positive repeat; do
  grep -Fx "CHUNKS_UNRAR_OUTPUT: $label member_digests=verified bytes=207050 manifest_rows=2 manifest_reread=verified source_bytes=verified" "$tmp/result.txt"
done
for label in corrupt named read_write; do
  grep -Fx "CHUNKS_UNRAR_OUTPUT: $label refused source_bytes=verified" "$tmp/result.txt"
done
grep -Fx 'CHUNKS_UNRAR_OUTPUT: budget refused partial_bytes=205000 source_bytes=verified' "$tmp/result.txt"
grep -Fx 'CHUNKS_UNRAR_OUTPUT: readback_corrupt readback_refused after_worker_success=true manifest_reread=refused source_bytes=verified' "$tmp/result.txt"
for marker in CHUNKS_UNRAR_COMPRESSED4_OUTPUT CHUNKS_UNRAR_COMPRESSED4_LEGACY_OUTPUT; do
  for label in positive repeat; do
    grep -Fx "$marker: $label member_digests=verified bytes=115328 manifest_rows=9 manifest_reread=verified source_bytes=verified" "$tmp/result.txt"
  done
  for label in corrupt named read_write missing_last reversed mixed special; do
    grep -Fx "$marker: $label refused source_bytes=verified" "$tmp/result.txt"
  done
  grep -Fx "$marker: budget refused partial_bytes=95872 source_bytes=verified" "$tmp/result.txt"
  grep -Fx "$marker: readback_corrupt readback_refused after_worker_success=true manifest_reread=refused source_bytes=verified" "$tmp/result.txt"
done
# Generic Binder path must independently execute all existing staged cases,
# including spare-budget positive, exact-budget repeat and readback corruption.
for marker in CHUNKS_GENERIC_CHUNKS_UNRAR_OUTPUT CHUNKS_GENERIC_CHUNKS_UNRAR_COMPRESSED4_OUTPUT CHUNKS_GENERIC_CHUNKS_UNRAR_COMPRESSED4_LEGACY_OUTPUT; do
  if [[ "$marker" == CHUNKS_GENERIC_CHUNKS_UNRAR_OUTPUT ]]; then
    bytes=207050; rows=2; partial=205000; controls="corrupt named read_write"
  else
    bytes=115328; rows=9; partial=95872; controls="corrupt named read_write missing_last reversed mixed special"
  fi
  for label in positive repeat; do
    grep -Fx "$marker: $label member_digests=verified bytes=$bytes manifest_rows=$rows manifest_reread=verified source_bytes=verified" "$tmp/result.txt"
  done
  for label in $controls; do
    grep -Fx "$marker: $label refused source_bytes=verified" "$tmp/result.txt"
  done
  grep -Fx "$marker: budget refused partial_bytes=$partial source_bytes=verified" "$tmp/result.txt"
  grep -Fx "$marker: readback_corrupt readback_refused after_worker_success=true manifest_reread=refused source_bytes=verified" "$tmp/result.txt"
done
grep -E 'CHUNKS_UNRAR_JNI: PASS app_uid=[1-9][0-9]{4,}' "$tmp/result.txt"
grep -E '^INSTRUMENTATION_CODE: -1[[:space:]]*$' "$tmp/result.txt"
if grep -E 'CHUNKS_UNRAR_JNI: FAIL|INSTRUMENTATION_FAILED|Process crashed' "$tmp/result.txt"; then exit 1; fi

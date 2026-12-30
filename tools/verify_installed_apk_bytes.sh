#!/usr/bin/env bash
# Exact installed APK byte proof after Android reports the expected package/version.
# Safe output only: never echo the installed path, local path or adb diagnostics.
set -euo pipefail

if [[ "$#" -ne 3 ]]; then
  printf '%s\n' 'CHUNKS_INSTALLED_APK: invalid-invocation' >&2
  exit 64
fi

expected="$1"
device_path="$2"
pull_hint="$3"
if [[ ! -s "$expected" || -z "$device_path" || -z "$pull_hint" ||
      "$expected" == "$pull_hint" || "$expected" -ef "$pull_hint" ]]; then
  printf '%s\n' 'CHUNKS_INSTALLED_APK: missing-or-invalid-input' >&2
  exit 1
fi

# Own the destination before adb may write, even when a caller supplies an existing path.
if ! scratch="$(mktemp -d -- "${pull_hint}.XXXXXX" 2>/dev/null)"; then
  printf '%s\n' 'CHUNKS_INSTALLED_APK: staging-unavailable' >&2
  exit 1
fi
pulled="$scratch/installed.apk"
cleanup() {
  rm -f -- "$pulled"
  rmdir -- "$scratch"
}
trap 'cleanup >/dev/null 2>&1 || true' EXIT
trap 'exit 1' HUP INT TERM

# A freshly booted emulator can lose its adb connection briefly.
# Bound both operations here so every caller gets the same retry behavior.
pulled_ok=0
for attempt in 1 2 3 4; do
  if timeout --kill-after=2s 30s adb pull "$device_path" "$pulled" >/dev/null 2>&1; then
    pulled_ok=1
    break
  fi
  rm -f -- "$pulled"
  if [[ "$attempt" -lt 4 ]]; then
    timeout --kill-after=2s 5s adb wait-for-device >/dev/null 2>&1 || true
    sleep "${CHUNKS_ADB_PULL_RETRY_DELAY:-3}"
  fi
done
if [[ "$pulled_ok" != 1 ]]; then
  printf '%s\n' 'CHUNKS_INSTALLED_APK: adb-pull-failed' >&2
  exit 1
fi
if cmp -s -- "$expected" "$pulled"; then
  # Hash the actual bytes pulled back from Android independently of the
  # generated APK. A silent cmp=0 is insufficient release provenance.
  expected_sha=$(sha256sum -- "$expected" | cut -d ' ' -f1)
  pulled_sha=$(sha256sum -- "$pulled" | cut -d ' ' -f1)
  expected_size=$(wc -c < "$expected" | tr -d '[:space:]')
  pulled_size=$(wc -c < "$pulled" | tr -d '[:space:]')
  if [[ ! "$expected_sha" =~ ^[0-9a-f]{64}$ ||
        ! "$pulled_sha" =~ ^[0-9a-f]{64}$ ||
        ! "$pulled_size" =~ ^[1-9][0-9]*$ ||
        "$expected_sha" != "$pulled_sha" ||
        "$expected_size" != "$pulled_size" ]]; then
    printf '%s\n' 'CHUNKS_INSTALLED_APK: byte-mismatch' >&2
    exit 1
  fi
  # Bounded path-free receipt; caller must retain the complete line alongside
  # the checked-out Git source/tree and exact installed app ID/version.
  printf 'CHUNKS_INSTALLED_APK: matched size_bytes=%s sha256=%s\n' "$pulled_size" "$pulled_sha"
  exit 0
else
  status=$?
  if [[ "$status" -eq 1 ]]; then
    printf '%s\n' 'CHUNKS_INSTALLED_APK: byte-mismatch' >&2
  else
    printf '%s\n' 'CHUNKS_INSTALLED_APK: comparison-unavailable' >&2
  fi
  exit 1
fi

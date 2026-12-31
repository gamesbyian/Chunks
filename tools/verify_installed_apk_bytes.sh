#!/usr/bin/env bash
# Exact installed APK byte proof after Android reports the expected package/version.
# Safe output only: never echo the installed path, local path or adb diagnostics.
set -euo pipefail

package=""
if [[ "${1:-}" == --package ]]; then
  package="${2:-}"
  if [[ "$#" -ne 4 || ! "$package" =~ ^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$ ]]; then
    printf '%s\n' 'CHUNKS_INSTALLED_APK: invalid-invocation' >&2
    exit 64
  fi
  set -- "$3" "$package" "$4"
fi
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

if [[ -n "$package" ]]; then
  if ! package_path="$(timeout --kill-after=2s 15s adb shell pm path "$package" 2>/dev/null)" ||
     [[ ! "${package_path//$'\r'/}" =~ ^package:/data/app/[a-zA-Z0-9_./+=~-]+/base\.apk$ ]]; then
    printf '%s\n' 'CHUNKS_INSTALLED_APK: missing-or-ambiguous-base-apk' >&2
    exit 1
  fi
  package_path="${package_path//$'\r'/}"
  device_path="${package_path#package:}"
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
# Compare the bytes and independently hash both streams in the same pass.
# The receipt describes precisely the byte ranges that were compared.
if ! command -v python3 >/dev/null 2>&1; then
  printf '%s\n' 'CHUNKS_INSTALLED_APK: comparison-unavailable' >&2
  exit 1
fi
python3 -I - "$expected" "$pulled" <<'PYTHON'
import hashlib
import sys

block_size = 1024 * 1024
expected_digest = hashlib.sha256()
installed_digest = hashlib.sha256()
size = 0

try:
    with open(sys.argv[1], "rb") as expected, open(sys.argv[2], "rb") as installed:
        while True:
            candidate = expected.read(block_size)
            observed = installed.read(block_size)
            if candidate != observed:
                break
            if not candidate:
                if size > 0 and expected_digest.digest() == installed_digest.digest():
                    print(f"CHUNKS_INSTALLED_APK: matched size_bytes={size} sha256={installed_digest.hexdigest()}")
                    sys.exit(0)
                break
            expected_digest.update(candidate)
            installed_digest.update(observed)
            size += len(observed)
except OSError:
    sys.exit("CHUNKS_INSTALLED_APK: comparison-unavailable")

sys.exit("CHUNKS_INSTALLED_APK: byte-mismatch")
PYTHON

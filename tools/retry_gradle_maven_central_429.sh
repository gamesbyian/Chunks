#!/usr/bin/env bash
set -euo pipefail

build_log=$(mktemp)
trap 'rm -f -- "$build_log"' EXIT

# Only an exact Maven Central 429 is retried, with backoff, a bounded number of times.
for delay in 30 90 180 ""; do
  if gradle "$@" 2>&1 | tee "$build_log"; then
    exit 0
  else
    build_status=${PIPESTATUS[0]}
  fi
  if [[ -z "$delay" ]] ||
     ! grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/[^']+'.*Received status code 429" "$build_log"; then
    exit "$build_status"
  fi
  echo "::warning::Maven Central rate-limited the Android dependency download. Retrying the same Gradle build in $delay seconds."
  sleep "$delay"
done

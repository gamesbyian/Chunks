#!/usr/bin/env bash
set -euo pipefail

first_build_log=$(mktemp)
trap 'rm -f -- "$first_build_log"' EXIT

if gradle "$@" 2>&1 | tee "$first_build_log"; then
  exit 0
else
  build_status=$?
fi

if ! grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/[^']+'.*Received status code 429" "$first_build_log"; then
  exit "$build_status"
fi

echo '::warning::Maven Central rate-limited the Android dependency download. Retrying the same Gradle build once in 30 seconds.'
sleep 30
gradle "$@"

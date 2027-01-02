#!/usr/bin/env bash
# After the given seconds, print the threads of each Gradle test process that are inside this app's code.
# Diagnostic only: it never stops a test and never changes the result.
set -u
sleep "${1:?seconds}"
for pid in $(pgrep -f 'Gradle Test Executor'); do
  echo "CHUNKS_STALLED_TEST_WORKER: $pid"
  timeout 20 jstack "$pid" 2>/dev/null |
    awk 'BEGIN { RS = ""; ORS = "\n\n" } /io\.github\.gamesbyian|Java-level deadlock/' | head -400
done
exit 0

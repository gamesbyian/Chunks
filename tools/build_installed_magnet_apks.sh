#!/usr/bin/env bash
# Fixed APK assembly only. No test task or protected-host operation.
set -euo pipefail
tasks=(--no-daemon :app:assembleDebug :app:assembleDebugAndroidTest)
case "${CHUNKS_MAGNET_OFFLINE_PILOT:-0}" in
  0)
    exec bash tools/retry_gradle_maven_central_429.sh "${tasks[@]}"
    ;;
  1)
    # The workflow only arms this on an explicit same-repository disposable PR.
    # Keep the shell boundary fail-closed as well. No online fallback: measure
    # this exact arm rather than hide an incomplete restored dependency cache.
    if [[ "${GITHUB_EVENT_NAME:-}" != pull_request ||
          "${CHUNKS_DISPOSABLE:-}" != 1 ||
          "${CHUNKS_PUBLIC_DISCOVERY:-}" != 0 ]]; then
      echo 'CHUNKS_MAGNET_CACHE_PILOT: refused-scope' >&2
      exit 2
    fi
    echo 'CHUNKS_MAGNET_CACHE_PILOT: offline-restored-debug'
    exec gradle --offline --no-configuration-cache --init-script tools/ci_magnet_dependency_probe.init.gradle \
      :app:chunksMagnetDependencyWitness "${tasks[@]}"
    ;;
  *)
    echo 'CHUNKS_MAGNET_CACHE_PILOT: invalid-mode' >&2
    exit 2
    ;;
esac

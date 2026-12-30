#!/usr/bin/env bash
set -euo pipefail

# The installed debug journeys compile both large Kotlin source sets on a clean runner.
# Keep their bounded compiler budget together; each caller still freezes and verifies its own APK pair.
# An installed comparison may supply its existing init script and dependency report.
exec bash "$(dirname "$0")/retry_gradle_maven_central_429.sh" --no-daemon "$@" \
  :app:assembleDebug :app:assembleDebugAndroidTest -Pkotlin.daemon.jvmargs=-Xmx6g --max-workers=2

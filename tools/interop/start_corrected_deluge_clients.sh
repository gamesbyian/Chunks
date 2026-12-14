#!/usr/bin/env bash
# Ordinary disposable hosted real-client fixtures only. Reuse the qualified
# upstream comparison's exact version, archive hash and mapped-binding proof.
# The separate diagnostic comparison continues to exercise distro libtorrent.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && -n "${RUNNER_TEMP:-}" && -n "${GITHUB_SHA:-}" ]] || exit 2
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
unset PYTHONPATH LD_LIBRARY_PATH
export PYTHONNOUSERSITE=1
# Signed same-series build dependencies; no system libtorrent replacement.
bash tools/apt_install_retry.sh --ubuntu-only cmake ninja-build g++ python3-dev libboost-dev libboost-python-dev libssl-dev
bash tools/deluge_upstream_pilot.sh
prefix="$RUNNER_TEMP/chunks-deluge-upstream-2.0.13"
module_dir="$(cat "$prefix/module-dir")"
[[ "$module_dir" == "$prefix/prefix/"* && -d "$module_dir" ]] || exit 1
export PYTHONPATH="$module_dir"
SUDO=sudo timeout 180s tools/interop/start_local_clients.sh "$RUNNER_TEMP/interop"
# Independent import + actual two daemon mappings, source/tree, versions and
# binding digest. Any unavailable/mismatched evidence is a provisioning red.
python3 tools/deluge_upstream_pilot.py upstream

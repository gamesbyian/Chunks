#!/usr/bin/env bash
set -euo pipefail
root=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
fixture="$root/experiments/remote-client-expansion/deluge"
image=chunks-deluge-queue-witness:2.2.0
docker build --tag "$image" "$fixture"
docker run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
    --user "$(id -u):$(id -g)" --env HOME=/tmp --tmpfs /tmp:rw,mode=1777,size=32m \
    --mount "type=bind,src=$fixture/stopped_queue.py,dst=/fixture/queue_witness.py,readonly" \
    --mount "type=bind,src=$root/tools/interop/loopback_tracker.py,dst=/fixture/loopback_tracker.py,readonly" \
    "$image" python3 -B /fixture/queue_witness.py

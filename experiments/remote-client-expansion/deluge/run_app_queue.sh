#!/usr/bin/env bash
set -euo pipefail

root=$(git rev-parse --show-toplevel)
fixture="$root/experiments/remote-client-expansion/deluge"
image=chunks-deluge-app-queue-witness:2.2.0
docker build --tag "$image" "$fixture"
scratch=$(mktemp -d)
network=
container=
relay=
cleanup() {
    if [[ -n "$relay" ]]; then kill "$relay" 2>/dev/null || true; fi
    if [[ -n "$container" ]]; then docker rm --force "$container" >/dev/null 2>&1 || true; fi
    if [[ -n "$network" ]]; then docker network rm "$network" >/dev/null 2>&1 || true; fi
    rm -rf -- "$scratch"
}
trap cleanup EXIT
network=$(docker network create --internal --driver bridge "chunks-deluge-app-${GITHUB_RUN_ID:-$$}-${GITHUB_RUN_ATTEMPT:-1}")
[[ "$(docker network inspect -f '{{.Internal}}' "$network")" == true ]]
container=$(docker run --detach --network "$network" --read-only --cap-drop ALL --security-opt no-new-privileges     --user "$(id -u):$(id -g)" --env HOME=/tmp --tmpfs /tmp:rw,mode=1777,size=32m     --mount "type=bind,src=$fixture/stopped_queue.py,dst=/fixture/queue_witness.py,readonly"     --mount "type=bind,src=$root/tools/interop/loopback_tracker.py,dst=/fixture/loopback_tracker.py,readonly"     --mount "type=bind,src=$scratch,dst=/handoff" "$image" python3 -B /fixture/queue_witness.py --serve)
server=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$container")
[[ "$server" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]
for attempt in {1..60}; do
    if [[ -s "$scratch/ready" ]]; then break; fi
    [[ "$(docker inspect -f '{{.State.Running}}' "$container")" == true ]]
    sleep 0.3
done
mapfile -t settings < "$scratch/ready"
[[ "${#settings[@]}" == 3 && "${settings[0]}" =~ ^[a-f0-9]{36}$ &&
    "${settings[1]}" =~ ^[a-f0-9]{32}$ && "${settings[2]}" =~ ^[a-f0-9]{40}(,[a-f0-9]{40}){2}$ ]]
socat TCP-LISTEN:19112,bind=127.0.0.1,reuseaddr,fork "TCP:$server:18112,connect-timeout=3"     > "$scratch/relay.log" 2>&1 &
relay=$!
export CHUNKS_DELUGE_QUEUE_URL=http://127.0.0.1:19112/json
export CHUNKS_DELUGE_QUEUE_PASSWORD="${settings[0]}"
export CHUNKS_DELUGE_QUEUE_DAEMON="${settings[1]}"
export CHUNKS_DELUGE_QUEUE_HASHES="${settings[2]}"
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
    printf '::add-mask::%s\n' "$CHUNKS_DELUGE_QUEUE_PASSWORD"
fi

"$@"
: > "$scratch/done"
[[ "$(timeout 20s docker wait "$container")" == 0 ]]
grep -Fx verified "$scratch/independent-readback"
printf 'CHUNKS_DELUGE_APP_FIXTURE: complete stopped roster and unrelated payload independently preserved\n'

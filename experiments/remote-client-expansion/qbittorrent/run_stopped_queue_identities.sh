#!/usr/bin/env bash
# The vendor daemon and the fixture share an isolated, loopback-only namespace.
set -euo pipefail
root="$(git rev-parse --show-toplevel)"
image=qbittorrentofficial/qbittorrent-nox@sha256:e1f616788e97894585e831da5a104aa09c6d91526fd00d5d931fff047dc3d8bf
runner_image=chunks-deluge-queue-witness:2.2.0
scratch="$(mktemp -d)"
container=''
cleanup() {
    if [[ -n "$container" ]]; then docker rm -f "$container" >/dev/null 2>&1 || true; fi
    rm -rf -- "$scratch"
}
trap cleanup EXIT
install -d -m 700 "$scratch/payload" "$scratch/auth"
printf '%s\n' 'untouched synthetic data' > "$scratch/payload/bystander"
sha256sum "$scratch/payload/bystander" > "$scratch/payload-checksum"
docker image inspect "$image" >/dev/null 2>&1 || docker pull "$image"
docker image inspect "$runner_image" >/dev/null 2>&1 ||
    docker build --tag "$runner_image" "$root/experiments/remote-client-expansion/deluge"
container="$(docker run --detach --network none --user "$(id -u):$(id -g)" --cap-drop ALL     --security-opt no-new-privileges --tmpfs /config:rw,mode=1777     --mount "type=bind,src=$scratch/payload,dst=/downloads"     -e QBT_LEGAL_NOTICE=confirm -e QBT_WEBUI_PORT=19091 "$image")"
[[ "$(docker inspect -f '{{.HostConfig.NetworkMode}}' "$container")" == none ]]
for attempt in {1..40}; do
    password="$(docker logs "$container" 2>&1 | sed -nE 's/.*[Tt]emporary password[^:]*:[[:space:]]*(\S+).*/\1/p' | head -n 1)"
    if [[ "$password" =~ ^[a-zA-Z0-9]+$ ]]; then break; fi
    sleep 0.3
done
[[ "$password" =~ ^[a-zA-Z0-9]+$ ]] || { printf '%s\n' 'Fixture did not expose a disposable WebUI challenge'; exit 1; }
(umask 077; printf '%s\n' "$password" > "$scratch/auth/temporary-password")
unset password
docker run --rm --network "container:$container" --read-only --cap-drop ALL     --security-opt no-new-privileges --user "$(id -u):$(id -g)"     --mount "type=bind,src=$scratch/auth,dst=/auth,readonly"     --mount "type=bind,src=$root/experiments/remote-client-expansion/qbittorrent/stopped_queue_identities.py,dst=/fixture/stopped_queue_identities.py,readonly"     --mount "type=bind,src=$root/tools/interop/loopback_tracker.py,dst=/fixture/loopback_tracker.py,readonly"     "$runner_image" python3 -B /fixture/stopped_queue_identities.py
sha256sum --strict --check --status "$scratch/payload-checksum"
[[ "$(find "$scratch/payload" -type f | wc -l)" == 1 ]]
printf '%s\n' 'CHUNKS_QBIT_MIXED_QUEUE: disposable non-torrent canary and directory preserved'

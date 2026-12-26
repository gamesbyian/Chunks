#!/usr/bin/env bash
# Run a command against a real, disposable Transmission that has its own network
# address. Transmission never dials a 127.0.0.0/8 peer, so on loopback it can only
# wait to be dialled. Needs root (one network namespace and one veth pair, both
# removed at the end), transmission-daemon, iproute2 and python3.
#
#   tools/interop/separate_transmission.sh <empty dir> <command...>
#
# Chunks' plain-HTTP rule stays as it is: the RPC is reached on 127.0.0.1 through a
# forwarder. Only peers and the tracker use 10.99.71.1 (Chunks) and 10.99.71.2.
# The credentials are throwaway fixtures.
set -euo pipefail
ROOT="$(realpath -m "$1")"; shift
HERE="$(cd "$(dirname "$0")" && pwd)"
NS=chunks-tr-$$
mkdir -p "$ROOT/tr" "$ROOT/dl/tr"
PIDS=()
cleanup() {
  for pid in "${PIDS[@]}"; do kill "$pid" 2>/dev/null || true; done
  wait 2>/dev/null || true
  ip link del "ctr$$" 2>/dev/null || true
  ip netns del "$NS" 2>/dev/null || true
}
trap cleanup EXIT
ip netns add "$NS"
ip link add "ctr$$" type veth peer name peer0 netns "$NS"
ip addr add 10.99.71.1/30 dev "ctr$$"
ip link set "ctr$$" up
ip -n "$NS" addr add 10.99.71.2/30 dev peer0
ip -n "$NS" link set peer0 up
ip -n "$NS" link set lo up

cat > "$ROOT/tr/settings.json" <<JSON
{"rpc-enabled":true,"rpc-port":19091,"rpc-bind-address":"0.0.0.0",
 "rpc-authentication-required":true,"rpc-username":"chunks","rpc-password":"chunkspass",
 "rpc-whitelist-enabled":false,"rpc-host-whitelist-enabled":false,
 "download-dir":"$ROOT/dl/tr","peer-port":51513,"dht-enabled":false,"lpd-enabled":false,
 "pex-enabled":false,"port-forwarding-enabled":false}
JSON
ip netns exec "$NS" transmission-daemon -g "$ROOT/tr" -f >"$ROOT/tr.log" 2>&1 & PIDS+=($!)
python3 -I "$HERE/loopback_tracker.py" 16971 10.99.71.1 >"$ROOT/tracker.log" 2>&1 & PIDS+=($!)
python3 -I - >"$ROOT/forward.log" 2>&1 <<'PY' & PIDS+=($!)
import asyncio

async def pump(reader, writer):
    try:
        while data := await reader.read(65536):
            writer.write(data)
            await writer.drain()
    finally:
        writer.close()

async def client(reader, writer):
    try:
        far_reader, far_writer = await asyncio.open_connection("10.99.71.2", 19091)
    except OSError:
        writer.close()
        return
    await asyncio.gather(pump(reader, far_writer), pump(far_reader, writer), return_exceptions=True)

async def main():
    async with await asyncio.start_server(client, "127.0.0.1", 19095) as server:
        await server.serve_forever()

asyncio.run(main())
PY

for _ in $(seq 1 60); do
  code=$(curl --noproxy '*' -s -o /dev/null -w '%{http_code}' http://127.0.0.1:19095/transmission/rpc || true)
  [ "$code" = 401 ] && break
  sleep 0.5
done
[ "$code" = 401 ] || { echo "interop: the separate Transmission did not become ready" >&2; exit 1; }
echo "interop: transmission on 10.99.71.2, Chunks peers on 10.99.71.1"

export CHUNKS_INTEROP_TRANSMISSION_URL=http://127.0.0.1:19095/transmission/rpc
export CHUNKS_INTEROP_TRANSMISSION_USER=chunks CHUNKS_INTEROP_TRANSMISSION_PASS=chunkspass
export CHUNKS_INTEROP_TRANSMISSION_PAYLOAD_DIR="$ROOT/dl/tr"
export CHUNKS_INTEROP_TRACKER=http://10.99.71.1:16971/announce
export CHUNKS_INTEROP_LOCAL_ADDRESS=10.99.71.1
"$@"

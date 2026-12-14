#!/usr/bin/env bash
# Start a disposable, loopback-only Prowlarr (container) and a local Torznab fixture it proxies, for
# ProwlarrInteropTest. State under $1 (default ./build/interop/prowlarr). The API key is a throwaway fixture.
set -euo pipefail
ROOT="$(realpath -m "${1:-build/interop}")/prowlarr"
KEY=0123456789abcdef0123456789abcdef
HERE="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$ROOT/config"
cat > "$ROOT/config/config.xml" <<XML
<Config>
  <BindAddress>127.0.0.1</BindAddress>
  <Port>19696</Port>
  <EnableSsl>False</EnableSsl>
  <LaunchBrowser>False</LaunchBrowser>
  <ApiKey>$KEY</ApiKey>
  <AuthenticationMethod>External</AuthenticationMethod>
  <AuthenticationRequired>DisabledForLocalAddresses</AuthenticationRequired>
  <AnalyticsEnabled>False</AnalyticsEnabled>
  <UpdateMechanism>Docker</UpdateMechanism>
</Config>
XML
# Digest observed in two independently successful actual real-client
# campaigns (49384952877/1 and 49391380479/2). A local verified digest
# avoids a redundant pull; a cold miss uses only the existing registry.
IMAGE='lscr.io/linuxserver/prowlarr@sha256:425932f2e287921add8ce5378730de5120e4375f697006d948f1cd6abc209f67'
if ! ${SUDO:-} docker image inspect "$IMAGE" >/dev/null 2>&1; then
  ${SUDO:-} docker pull "$IMAGE" >/dev/null
fi
digests="$(${SUDO:-} docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$IMAGE")"
grep -Fxq "$IMAGE" <<< "$digests" || { echo 'Prowlarr fixture image digest unavailable' >&2; exit 1; }
image_id="$(${SUDO:-} docker image inspect --format '{{.Id}}' "$IMAGE")"
[[ "$image_id" =~ ^sha256:[0-9a-f]{64}$ ]] || exit 1
python3 "$HERE/fake_torznab.py" 19797 >"$ROOT/torznab.log" 2>&1 &
${SUDO:-} docker run --pull=never -d --name chunks-prowlarr --network host -e PUID="$(id -u)" -e PGID="$(id -g)" \
  -v "$ROOT/config:/config" "$IMAGE" >/dev/null
test "$(${SUDO:-} docker inspect --format '{{.Image}}' chunks-prowlarr)" = "$image_id"
echo "CHUNKS_PROWLARR_IMAGE: manifest=sha256:425932f2e287921add8ce5378730de5120e4375f697006d948f1cd6abc209f67 image_id=$image_id"
for _ in $(seq 1 90); do
  curl -fsS -o /dev/null -H "X-Api-Key: $KEY" http://127.0.0.1:19696/api/v1/system/status && break
  sleep 2
done
curl -fsS -H "X-Api-Key: $KEY" http://127.0.0.1:19696/api/v1/system/status >/dev/null
curl -fsS -H "X-Api-Key: $KEY" http://127.0.0.1:19696/api/v1/indexer/schema | python3 -c '
import json, sys
schema = [x for x in json.load(sys.stdin) if x.get("implementation") == "Torznab"][0]
schema.update(name="Fixture Torznab", enable=True, appProfileId=1, priority=25)
for f in schema["fields"]:
    if f["name"] == "baseUrl": f["value"] = "http://127.0.0.1:19797"
    if f["name"] == "apiKey": f["value"] = "fixturekey"
json.dump(schema, sys.stdout)' > "$ROOT/indexer.json"
curl -fsS -X POST -H "X-Api-Key: $KEY" -H "Content-Type: application/json" --data @"$ROOT/indexer.json" \
  http://127.0.0.1:19696/api/v1/indexer >/dev/null
echo "Prowlarr ready with one Torznab fixture indexer"

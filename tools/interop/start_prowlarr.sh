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
python3 "$HERE/fake_torznab.py" 19797 >"$ROOT/torznab.log" 2>&1 &
${SUDO:-} docker run -d --name chunks-prowlarr --network host -e PUID="$(id -u)" -e PGID="$(id -g)" \
  -v "$ROOT/config:/config" lscr.io/linuxserver/prowlarr:latest >/dev/null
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

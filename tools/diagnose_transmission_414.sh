#!/usr/bin/env bash
# Experiment branch only. Build and run the official release without using any real endpoint.
set -euo pipefail
test "${GITHUB_ACTIONS:-}" = true
root="$RUNNER_TEMP/interop"
mkdir -p "$root"/{evidence,tr,dl/tr,upstream}
archive="$root/upstream/transmission-4.1.4.tar.xz"
curl --fail --silent --show-error --location --max-time 90 \
  https://github.com/transmission/transmission/releases/download/4.1.4/transmission-4.1.4.tar.xz -o "$archive"
source_sha=86e7aa020cdf64826447034bc85f4d3b7c848d8c0891d9dc9b9fddfb2c805d22
printf '%s  %s\n' "$source_sha" "$archive" | sha256sum --strict --check
tar -xJf "$archive" -C "$root/upstream"
bash tools/apt_install_retry.sh cmake ninja-build build-essential pkg-config libcurl4-openssl-dev libssl-dev libevent-dev libdeflate-dev libpsl-dev
cmake -S "$root/upstream/transmission-4.1.4" -B "$root/upstream/build" -G Ninja \
  -DCMAKE_BUILD_TYPE=Release '-DCMAKE_CXX_FLAGS_RELEASE=-O1 -DNDEBUG' \
  -DENABLE_DAEMON=ON -DENABLE_GTK=OFF -DENABLE_QT=OFF \
  -DENABLE_MAC=OFF -DENABLE_UTILS=OFF -DENABLE_CLI=OFF -DENABLE_TESTS=OFF \
  -DINSTALL_WEB=OFF -DINSTALL_DOC=OFF -DENABLE_NLS=OFF -DWITH_SYSTEMD=OFF -DWITH_CRYPTO=openssl
cmake --build "$root/upstream/build" --target transmission-daemon --parallel 4
daemon="$root/upstream/build/daemon/transmission-daemon"
version="$("$daemon" --version 2>&1)"
test "$version" = 'transmission-daemon 4.1.4 (a6d907d9ea)'
{
  printf 'official_source_sha256=%s\nexecutable_version=%s\n' "$source_sha" "$version"
  sha256sum "$daemon" | awk '{print "executable_sha256=" $1}'
} | tee "$root/evidence/transmission-4.1.4-binary.txt"

cat > "$root/tr/settings.json" <<JSON
{"rpc-enabled":true,"rpc-port":19091,"rpc-bind-address":"127.0.0.1",
 "rpc-authentication-required":true,"rpc-username":"chunks","rpc-password":"chunkspass",
 "rpc-whitelist-enabled":false,"rpc-host-whitelist-enabled":false,
 "download-dir":"$root/dl/tr","peer-port":51513,"dht-enabled":false,"lpd-enabled":false,
 "pex-enabled":false,"port-forwarding-enabled":false,"alt-speed-time-enabled":false}
JSON
nohup "$daemon" -g "$root/tr" -f > "$root/transmission-4.1.4.log" 2>&1 < /dev/null &
python3 -I tools/interop/loopback_tracker.py 16969 > "$root/tracker.log" 2>&1 &
endpoint=http://127.0.0.1:19091/transmission/rpc
headers="$root/tr/rpc-headers"
for attempt in {1..20}; do
  code=$(curl --silent --show-error --max-time 2 --output /dev/null --dump-header "$headers" \
    --write-out '%{http_code}' -u chunks:chunkspass -H 'Content-Type: application/json' \
    -d '{"method":"session-get"}' "$endpoint") || code=
  [[ "$code" != 409 ]] || break
  sleep 1
done
test "$code" = 409 || { printf 'Disposable Transmission session challenge was unavailable (HTTP %s)\n' "$code" >&2; exit 1; }
session=$(awk 'tolower($1)=="x-transmission-session-id:" {gsub(/\r/, "", $2); print $2}' "$headers")
test -n "$session"
rpc=$(curl --silent --show-error --fail --max-time 5 -u chunks:chunkspass \
  -H 'Content-Type: application/json' -H "X-Transmission-Session-Id: $session" \
  -d '{"method":"session-get"}' "$endpoint")
{
  cat "$root/evidence/transmission-4.1.4-binary.txt"
  jq -er 'select(.result == "success") | .arguments |
    select(.version | test("^4[.]1[.]4($| )")) |
    "authenticated_native_version=\(.version)\nreported_rpc_version=\(."rpc-version")"' <<< "$rpc"
} | tee "$root/evidence/transmission-4.1.4-identity.txt"

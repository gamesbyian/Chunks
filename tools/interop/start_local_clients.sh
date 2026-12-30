#!/usr/bin/env bash
# Start real, loopback-only Transmission, qBittorrent and Deluge daemons for
# Chunks' RealClientInteropTest. Disposable state under $1 (default ./build/interop).
# An installed Transmission lane can select only the fixtures it actually uses.
# Prints nothing secret: the credentials are throwaway fixtures for 127.0.0.1.
set -euo pipefail
ROOT="$(realpath -m "${1:-build/interop}")"
mode="${2:-all}"
case "$mode" in
  all|transmission|transmission-rtorrent) ;;
  *) echo "interop: unknown fixture selection" >&2; exit 2 ;;
esac
mkdir -p "$ROOT"/{tr,dl/tr}

# Deluge's distro packages target the distro Python; prefer one that imports.
PY=""
if [[ "$mode" == all ]]; then
  mkdir -p "$ROOT"/{qb,de,dl/qb,dl/de}
  for candidate in /usr/bin/python3 /usr/bin/python3.12 /usr/bin/python3.11; do
    if [ -x "$candidate" ] && "$candidate" -c 'import deluge.core.daemon_entry, libtorrent' >/dev/null 2>&1; then
      PY="$candidate"; break
    fi
  done
fi

cat > "$ROOT/tr/settings.json" <<JSON
{"rpc-enabled":true,"rpc-port":19091,"rpc-bind-address":"127.0.0.1",
 "rpc-authentication-required":true,"rpc-username":"chunks","rpc-password":"chunkspass",
 "rpc-whitelist-enabled":false,"rpc-host-whitelist-enabled":false,
 "download-dir":"$ROOT/dl/tr","peer-port":51513,"dht-enabled":false,"lpd-enabled":false,
 "pex-enabled":false,"port-forwarding-enabled":false}
JSON
transmission-daemon -g "$ROOT/tr" -f >"$ROOT/tr.log" 2>&1 &

if [[ "$mode" == all ]]; then
  python3 - "$ROOT" <<'PYCONF'
import base64, hashlib, os, sys
root = sys.argv[1]
salt = os.urandom(16)
digest = hashlib.pbkdf2_hmac("sha512", b"chunkspass", salt, 100000, 64)
os.makedirs(f"{root}/qb/qBittorrent/config", exist_ok=True)
with open(f"{root}/qb/qBittorrent/config/qBittorrent.conf", "w") as f:
    f.write(f"""[LegalNotice]
Accepted=true
[BitTorrent]
Session\\DefaultSavePath={root}/dl/qb
Session\\Port=51514
Session\\DHTEnabled=false
[Preferences]
WebUI\\Port=18080
WebUI\\Address=127.0.0.1
WebUI\\Username=chunks
WebUI\\Password_PBKDF2="@ByteArray({base64.b64encode(salt).decode()}:{base64.b64encode(digest).decode()})"
WebUI\\CSRFProtection=true
WebUI\\HostHeaderValidation=false
""")
PYCONF
  qbittorrent-nox --profile="$ROOT/qb" >"$ROOT/qb.log" 2>&1 &
fi

if [ -n "$PY" ]; then
  # Exact distro package versions identify the disposable fixture on a
  # moving hosted image. Only fixed package labels and safe version tokens
  # are emitted, never config files, credentials or arbitrary exception text.
  fixture_version() {
    local value
    value=$(dpkg-query -W -f='${Version}' "$1" 2>/dev/null) || value=unavailable
    [[ "$value" =~ ^[A-Za-z0-9.+:~_-]{1,128}$ ]] || value=unavailable
    printf '%s' "$value"
  }
  printf 'CHUNKS_DELUGE_FIXTURE: deluged=%s deluge-web=%s python3-libtorrent=%s\n' \
    "$(fixture_version deluged)" "$(fixture_version deluge-web)" "$(fixture_version python3-libtorrent)"
  start_deluge_daemon() {
    local fixture=$1 port=$2
    # Keep the disposable daemon in a child we can wait on. With internal
    # daemonization, a crash after the readiness check leaves no exit receipt.
    (
      status=0
      PYTHONFAULTHANDLER=1 bash -c '
        fixture=$1; shift
        printf "CHUNKS_DELUGE_PROCESS_START: fixture=%s pid=%d epoch=%s\n" "$fixture" "$$" "$(date +%s)"
        exec "$@"
      ' chunks-deluge "$fixture" "$PY" /usr/bin/deluged -d -c "$ROOT/$fixture" -p "$port" \
        -L warning -l "$ROOT/$fixture.log" || status=$?
      printf 'CHUNKS_DELUGE_PROCESS: fixture=%s exit_status=%d\n' "$fixture" "$status"
      printf 'CHUNKS_DELUGE_PROCESS_TIME: fixture=%s utc=%s\n' "$fixture" "$(date -u +%FT%TZ)"
    ) >"$ROOT/$fixture-process.log" 2>&1 &
  }
  echo "localclient:localpass:10" > "$ROOT/de/auth"
  # A fixed incoming peer port (Deluge defaults to a random one) so loopback
  # interop peers can dial it; Deluge merges its own defaults for other keys.
  [ -f "$ROOT/de/core.conf" ] || cat > "$ROOT/de/core.conf" <<'CORE'
{
    "file": 1,
    "format": 1
}{
    "listen_ports": [51516, 51516],
    "random_port": false,
    "dht": false,
    "lsd": false,
    "upnp": false,
    "natpmp": false
}
CORE
  # Off the default port; register exactly one daemon in the Web UI host list.
  cat > "$ROOT/de/hostlist.conf" <<HOSTS
{
    "file": 3,
    "format": 1
}{
    "hosts": [
        [
            "c0ffee00c0ffee00c0ffee00c0ffee00",
            "127.0.0.1",
            58946,
            "localclient",
            "localpass"
        ]
    ]
}
HOSTS
  start_deluge_daemon de 58946
  sleep 3
  "$PY" /usr/bin/deluge-web -c "$ROOT/de" -p 18112 -i 127.0.0.1 -L warning -l "$ROOT/deweb.log" &
  # A SECOND daemon plus a SECOND Web UI whose host list registers both, so the
  # process-global daemon slot can be switched between two real daemons. The
  # primary Web UI above keeps exactly one host for the single-daemon journeys.
  mkdir -p "$ROOT/de2" "$ROOT/de2web" "$ROOT/dl/de2"
  echo "localclient:localpass:10" > "$ROOT/de2/auth"
  cat > "$ROOT/de2/core.conf" <<'CORE2'
{
    "file": 1,
    "format": 1
}{
    "listen_ports": [51517, 51517],
    "random_port": false,
    "dht": false,
    "lsd": false,
    "upnp": false,
    "natpmp": false
}
CORE2
  cat > "$ROOT/de2web/hostlist.conf" <<HOSTS2
{
    "file": 3,
    "format": 1
}{
    "hosts": [
        ["c0ffee00c0ffee00c0ffee00c0ffee00", "127.0.0.1", 58946, "localclient", "localpass"],
        ["decaf000decaf000decaf000decaf000", "127.0.0.1", 58947, "localclient", "localpass"]
    ]
}
HOSTS2
  start_deluge_daemon de2 58947
  sleep 2
  "$PY" /usr/bin/deluge-web -c "$ROOT/de2web" -p 18113 -i 127.0.0.1 -L warning -l "$ROOT/deweb2.log" &
elif [[ "$mode" == all ]]; then
  echo "interop: no Python can import Deluge; Deluge daemon not started" >&2
fi

# Loopback tracker so these real clients can exchange pieces with each other.
python3 -I "$(dirname "$0")/loopback_tracker.py" 16969 > "$ROOT/tracker.log" 2>&1 &

# rTorrent (rakshasa) behind nginx SCGI with Basic auth, when installed.
RT=""
if [[ "$mode" != transmission ]] && command -v rtorrent >/dev/null 2>&1 && command -v nginx >/dev/null 2>&1; then
  RT=1
  mkdir -p "$ROOT/rt/session" "$ROOT/dl/rt"
  cat > "$ROOT/rt/rtorrent.rc" <<RC
directory.default.set = $ROOT/dl/rt
session.path.set = $ROOT/rt/session
network.scgi.open_port = 127.0.0.1:15000
network.port_range.set = 51515-51515
network.port_random.set = no
protocol.pex.set = no
dht.mode.set = off
system.daemon.set = true
RC
  nohup rtorrent -n -o "import=$ROOT/rt/rtorrent.rc" > "$ROOT/rt.log" 2>&1 < /dev/null &
  printf 'chunks:%s\n' "$(openssl passwd -apr1 chunkspass)" > /tmp/chunks-interop-rt.htpasswd
  chmod 644 /tmp/chunks-interop-rt.htpasswd
  cat > "$ROOT/rt/nginx.conf" <<NG
worker_processes 1;
pid $ROOT/rt/nginx.pid;
error_log $ROOT/rt/nginx.error notice;
events { worker_connections 64; }
http {
  server { listen 127.0.0.1:18090; location /RPC2 { auth_basic "chunks"; auth_basic_user_file /tmp/chunks-interop-rt.htpasswd; include /etc/nginx/scgi_params; scgi_pass 127.0.0.1:15000; } }
}
NG
  ${SUDO:-} nginx -c "$ROOT/rt/nginx.conf"
fi
if [[ "$mode" == transmission-rtorrent && -z "$RT" ]]; then
  echo "interop: rTorrent and nginx are required for this lane" >&2
  exit 1
fi

# A Web UI that accepts a login proves nothing about the daemons behind it:
# require every registered daemon to report Online/Connected through that UI,
# or one missing deluged turns every Deluge interop test into a refusal.
deluge_hosts_ready() { # $1 Web UI JSON URL, then the daemon host IDs it must list as up
  local url=$1 jar status host
  shift
  jar="$(mktemp)"
  if ! curl -s -o /dev/null -c "$jar" -H 'Content-Type: application/json' \
      -d '{"method":"auth.login","params":["deluge"],"id":1}' "$url"; then
    rm -f "$jar"; return 1
  fi
  for host in "$@"; do
    status="$(curl -s -b "$jar" -H 'Content-Type: application/json' \
      -d "{\"method\":\"web.get_host_status\",\"params\":[\"$host\"],\"id\":2}" "$url" || true)"
    case "$status" in
      *'"Online"'*|*'"Connected"'*) ;;
      *) rm -f "$jar"; return 1 ;;
    esac
  done
  rm -f "$jar"
}
for i in $(seq 1 30); do
  de_hosts=ready
  if [ -n "$PY" ]; then
    deluge_hosts_ready http://127.0.0.1:18112/json c0ffee00c0ffee00c0ffee00c0ffee00 &&
      deluge_hosts_ready http://127.0.0.1:18113/json c0ffee00c0ffee00c0ffee00c0ffee00 decaf000decaf000decaf000decaf000 ||
      de_hosts=pending
  fi
  tr=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:19091/transmission/rpc || true)
  qb=absent
  de=absent
  rt=absent
  if [[ "$mode" == all ]]; then
    qb=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18080/ || true)
  fi
  if [[ -n "$PY" ]]; then
    de=$(curl -s -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' \
         -d '{"method":"auth.login","params":["deluge"],"id":1}' http://127.0.0.1:18112/json || true)
  fi
  if [[ -n "$RT" ]]; then
    rt=$(curl -s -o /dev/null -w '%{http_code}' -u chunks:chunkspass -H 'Content-Type: text/xml' \
         --data '<?xml version="1.0"?><methodCall><methodName>system.client_version</methodName></methodCall>' \
         http://127.0.0.1:18090/RPC2 || true)
  fi
  if [ "$tr" = 401 ] && { [[ "$mode" != all ]] || [ "$qb" = 200 ]; } &&
      { [ -z "$PY" ] || { [ "$de" = 200 ] && [ "$de_hosts" = ready ]; }; } &&
      { [ -z "$RT" ] || [ "$rt" = 200 ]; }; then
    echo "interop: transmission=$tr qbittorrent=$qb deluge=${de:-absent} deluge_daemons=${PY:+$de_hosts} rtorrent=${rt:-absent} root=$ROOT"
    exit 0
  fi
  sleep 1
done
echo "interop: daemons did not become ready (tr=$tr qb=$qb de=$de deluge_daemons=$de_hosts)" >&2
exit 1

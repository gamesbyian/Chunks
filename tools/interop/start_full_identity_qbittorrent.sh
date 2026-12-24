#!/usr/bin/env bash
# Start two more loopback-only qBittorrent 5.1 daemons for FullIdentityJobInteropTest. They have queueing and the
# separate incomplete folder off, as v2 and hybrid lifecycle steps require. Does nothing for an older qBittorrent.
# Usage: start_full_identity_qbittorrent.sh ROOT   (the root already used by start_local_clients.sh)
set -euo pipefail
ROOT="$(realpath -m "$1")"
case "$(qbittorrent-nox --version)" in *" v5.1."*) ;; *) echo "interop: no second qBittorrent pair for this version"; exit 0 ;; esac
for name in a b; do
  port=$([ "$name" = a ] && echo 18081 || echo 18082)
  mkdir -p "$ROOT/qb5$name/qBittorrent/config" "$ROOT/dl/qb5$name"
  python3 - "$ROOT" "$name" "$port" <<'PY'
import base64, hashlib, os, sys
root, name, port = sys.argv[1:]
salt = os.urandom(16)
digest = hashlib.pbkdf2_hmac("sha512", b"chunkspass", salt, 100000, 64)
with open(f"{root}/qb5{name}/qBittorrent/config/qBittorrent.conf", "w") as f:
    f.write(f"""[LegalNotice]
Accepted=true
[BitTorrent]
Session\\DefaultSavePath={root}/dl/qb5{name}
Session\\Port={51520 + (name == 'b')}
Session\\DHTEnabled=false
Session\\LSDEnabled=false
Session\\QueueingSystemEnabled=false
Session\\TempPathEnabled=false
[Preferences]
WebUI\\Port={port}
WebUI\\Address=127.0.0.1
WebUI\\Username=chunks
WebUI\\Password_PBKDF2="@ByteArray({base64.b64encode(salt).decode()}:{base64.b64encode(digest).decode()})"
WebUI\\CSRFProtection=true
WebUI\\HostHeaderValidation=false
""")
PY
  qbittorrent-nox --profile="$ROOT/qb5$name" >"$ROOT/qb5$name.log" 2>&1 &
done
for _ in $(seq 60); do
  if curl -fs -o /dev/null http://127.0.0.1:18081/ && curl -fs -o /dev/null http://127.0.0.1:18082/; then
    touch "$ROOT/qb5.ready"
    echo "interop: two qBittorrent 5.1 daemons are ready"
    exit 0
  fi
  sleep 1
done
echo "interop: the second qBittorrent pair did not become ready" >&2
exit 1

#!/usr/bin/env bash
# Disposable OpenSSH. No host directories mounted, external account or stored credentials.
set -euo pipefail
dir="${2:?}"
if [[ "$1" == start ]]; then
    umask 077
    docker build -t chunks-sftp-fixture - <<'BUILD'
FROM alpine:3.22@sha256:49340b346798875b5592e5d420241f2f9cfba5f47e62ebb1446a1b34734e898f
RUN apk add --no-cache openssh-server openssh-keygen && adduser -D fixture
BUILD
    docker run --rm -d --tmpfs /delivery:size=512k,mode=0700,uid=1000,gid=1000 \
        -p 127.0.0.1:42224:22 chunks-sftp-fixture sh -ec '
        umask 077
        head -c32 /dev/urandom | base64 > /run/pass
        echo "fixture:$(cat /run/pass)" | chpasswd
        ssh-keygen -q -N "" -t ecdsa -b 256 -f /run/host
        mkdir -p /shared/child /delivery/unknown
        chown fixture /delivery/unknown
        chown fixture /shared/child
        chmod 0700 /shared/child
        chmod 0777 /shared
        echo sentinel > /delivery/bystander
        exec /usr/sbin/sshd -D -e -f /dev/null -h /run/host -o AllowUsers=fixture \
          -o PasswordAuthentication=yes -o DisableForwarding=yes -o ForceCommand=internal-sftp \
          -o "Subsystem=sftp internal-sftp"' > "$dir/container"
    id="$(cat "$dir/container")"
    trap 'docker stop --time 2 "$id" >/dev/null || true' ERR
    for attempt in {1..30}; do
        if docker exec "$id" test -s /run/host.pub; then break; fi
        sleep 0.2
    done
    docker exec "$id" ssh-keygen -lf /run/host.pub | cut -d' ' -f2 > "$dir/login"
    docker exec "$id" cat /run/pass >> "$dir/login"
elif [[ "$1" == verify ]]; then
    id="$(cat "$dir/container")"
    docker exec "$id" sh -ec 'test -z "$(ls -A /shared/child)"'
    docker exec "$id" sh -ec '
        cd /delivery/unknown
        part=.chunks-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.part
        test "$(ls -A)" = "$part" && test -f "$part" && test ! -L "$part" && test ! -s "$part"
    '
    echo "Unacknowledged exclusive open left only the original empty stage"
    token=0123456789abcdef0123456789abcdef
    docker exec "$id" cat "/delivery/copy-$token.bin" > "$dir/payload"
    docker exec "$id" cat "/delivery/.chunks-$token.part" > "$dir/partial"
    docker exec "$id" cat /delivery/bystander > "$dir/bystander"
    other="$(docker exec "$id" sh -c 'ls /delivery/copy-*.bin' | grep -v -F "$token")"
    [[ "$other" =~ ^/delivery/copy-([0-9a-f]{32})\.bin$ ]]
    local_id="${BASH_REMATCH[1]}"
    docker exec "$id" cat "$other" > "$dir/local-payload"
    docker exec "$id" cat "/delivery/.chunks-$local_id.part" > "$dir/local-partial"
    python3 - "$dir" <<'PY'
from pathlib import Path
import hashlib, sys
root = Path(sys.argv[1])
local = bytes(i % 239 for i in range(131071))
assert (root/'local-payload').read_bytes() == local
assert (root/'local-partial').read_bytes() == local[:16384]
print('Local hybrid delivery and retained prefix matched', hashlib.sha256(local).hexdigest())
expected = bytes(i % 251 for i in range(131071))
assert (root/'payload').read_bytes() == expected
assert (root/'partial').read_bytes() == expected[:16384]
assert (root/'bystander').read_bytes() == b'sentinel\n'
print('OpenSSH destination matched 131071 bytes and retained prefix and bystander', hashlib.sha256(expected).hexdigest())
PY
else
    exit 2
fi

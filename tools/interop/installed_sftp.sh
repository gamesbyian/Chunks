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
    # A Docker-managed tmpfs with a real per-UID hard limit, independent of filesystem space.
    volume="$(docker volume create --driver local --opt type=tmpfs --opt device=tmpfs \
        --opt o=size=4m,usrquota,usrquota_block_hardlimit=262144)"
    printf '%s\n' "$volume" > "$dir/quota-volume"
    trap 'docker volume rm "$volume" >/dev/null || true' ERR
    docker run --rm -d --mount "type=volume,src=$volume,dst=/metered,volume-nocopy" --tmpfs /delivery:size=512k,mode=0700,uid=1000,gid=1000 \
        -p 127.0.0.1:42224:22 chunks-sftp-fixture sh -ec '
        umask 077
        head -c32 /dev/urandom | base64 > /run/pass
        echo "fixture:$(cat /run/pass)" | chpasswd
        ssh-keygen -q -N "" -t ecdsa -b 256 -f /run/host
        chown fixture /metered
        chmod 0700 /metered
        mkdir -p /shared/child /delivery/unknown /published /reverse /batch /sibling /fromdav /finished /large /largecopy
        chown fixture /finished /large /largecopy /delivery/unknown /published /reverse /batch /sibling /fromdav
        chown fixture /shared/child
        chmod 0700 /shared/child
        chmod 0777 /shared
        echo sentinel > /delivery/bystander
        exec /usr/sbin/sshd -D -e -f /dev/null -h /run/host -o AllowUsers=fixture \
          -o PasswordAuthentication=yes -o DisableForwarding=yes -o ForceCommand=internal-sftp \
          -o "Subsystem=sftp internal-sftp"' > "$dir/container"
    id="$(cat "$dir/container")"
    trap 'docker stop --time 2 "$id" >/dev/null || true; docker volume rm "$volume" >/dev/null || true' ERR
    for attempt in {1..30}; do
        if docker exec "$id" test -s /run/host.pub; then break; fi
        sleep 0.2
    done
    docker exec -u fixture "$id" sh -ec 'umask 077; dd if=/dev/zero of=/metered/reservation bs=1024 count=192 2>/dev/null'
    # Model a successful publication followed by loss of the final local acknowledgement.
    python3 -c 'import sys; sys.stdout.buffer.write(bytes(i % 239 for i in range(131071)))' |
        docker exec -i -u fixture "$id" sh -ec 'umask 077; cat > /published/copy-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb.bin'
    docker exec "$id" sh -ec 'stat -c "%i %s %y %z" /published/copy-*.bin' > "$dir/published-before"
    docker exec "$id" ssh-keygen -lf /run/host.pub | cut -d' ' -f2 > "$dir/login"
    docker exec "$id" cat /run/pass >> "$dir/login"
elif [[ "$1" == release-quota ]]; then
    id="$(cat "$dir/container")"
    part="$(docker exec "$id" sh -ec 'ls /metered/.chunks-*.part')"
    [[ "$part" =~ ^/metered/\.chunks-([0-9a-f]{32})\.part$ ]]
    echo "${BASH_REMATCH[1]}" > "$dir/quota-id"
    docker exec "$id" cat "$part" > "$dir/quota-before"
    python3 -c 'import pathlib, sys; assert pathlib.Path(sys.argv[1]).read_bytes() == bytes(i % 239 for i in range(65536))' "$dir/quota-before"
    # A second write by this account must fail with EDQUOT. Root can still allocate a block.
    if docker exec -u fixture "$id" sh -c 'dd if=/dev/zero of=/metered/probe bs=4096 count=1' 2>"$dir/quota-error"; then
        exit 1
    fi
    grep -Fiq 'quota exceeded' "$dir/quota-error"
    docker exec "$id" sh -ec 'test ! -s /metered/probe; echo sentinel > /metered/control; test -s /metered/control'
    docker exec -u fixture "$id" sh -ec 'test "$(wc -c < /metered/reservation)" -eq 196608; : > /metered/reservation'
    retry="$(docker exec "$id" sh -ec 'ls /delivery/.chunks-*-*.part')"
    [[ "$retry" =~ ^/delivery/\.chunks-([0-9a-f]{32})-[0-9a-f]{32}\.part$ ]]
    echo "$retry" > "$dir/retry-path"
    docker exec "$id" cat "$retry" > "$dir/retry-before"
    python3 -c 'import pathlib, sys; assert pathlib.Path(sys.argv[1]).read_bytes() == bytes(i % 239 for i in range(32768))' "$dir/retry-before"
    echo "OpenSSH account quota interrupted the copy at 65536 bytes with filesystem space available"
elif [[ "$1" == verify ]]; then
    id="$(cat "$dir/container")"
    docker exec "$id" sh -ec 'test -z "$(ls -A /shared/child)"'
    docker exec "$id" sh -ec '
        cd /delivery/unknown
        part=.chunks-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.part
        test "$(ls -A)" = "$part" && test -f "$part" && test ! -L "$part" && test ! -s "$part"
    '
    echo "Unacknowledged exclusive open left only the original empty stage"
    docker exec "$id" sh -ec 'test "$(ls -A /published)" = copy-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb.bin
        stat -c "%i %s %y %z" /published/copy-*.bin' > "$dir/published-after"
    cmp "$dir/published-before" "$dir/published-after"
    docker exec "$id" cat /published/copy-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb.bin > "$dir/published"
    docker exec "$id" sh -ec 'test "$(ls -A /reverse | wc -l)" = 1; cat /reverse/copy-*.bin' > "$dir/reverse"
    docker cp "$id:/sibling" "$dir/sibling"
    docker cp "$id:/fromdav" "$dir/fromdav"
    docker cp "$id:/batch" "$dir/batch"
    docker cp "$id:/finished" "$dir/finished"
    docker cp "$id:/large" "$dir/large"
    docker cp "$id:/largecopy" "$dir/largecopy"
    quota_id="$(cat "$dir/quota-id")"
    [[ "$quota_id" =~ ^[0-9a-f]{32}$ ]]
    docker exec "$id" cat "/metered/copy-$quota_id.bin" > "$dir/quota-final"
    docker exec "$id" cat "/metered/.chunks-$quota_id.part" > "$dir/quota-after"
    cmp "$dir/quota-before" "$dir/quota-after"
    test "$(docker exec "$id" cat /metered/control)" = sentinel
    token=0123456789abcdef0123456789abcdef
    docker exec "$id" cat "/delivery/copy-$token.bin" > "$dir/payload"
    docker exec "$id" cat "/delivery/.chunks-$token.part" > "$dir/partial"
    docker exec "$id" cat /delivery/bystander > "$dir/bystander"
    other="$(docker exec "$id" sh -c 'ls /delivery/copy-*.bin' | grep -v -F "$token")"
    [[ "$other" =~ ^/delivery/copy-([0-9a-f]{32})\.bin$ ]]
    local_id="${BASH_REMATCH[1]}"
    retry="$(cat "$dir/retry-path")"
    [[ "$retry" =~ ^/delivery/\.chunks-$local_id-[0-9a-f]{32}\.part$ ]]
    test "$(docker exec "$id" sh -ec 'ls /delivery/.chunks-*-*.part')" = "$retry"
    docker exec "$id" cat "$retry" > "$dir/retry-after"
    cmp "$dir/retry-before" "$dir/retry-after"
    echo "OpenSSH retained the second interrupted 32768-byte stage unchanged"
    docker exec "$id" cat "$other" > "$dir/local-payload"
    docker exec "$id" cat "/delivery/.chunks-$local_id.part" > "$dir/local-partial"
    python3 - "$dir" <<'PY'
from pathlib import Path
import hashlib, sys
root = Path(sys.argv[1])
local = bytes(i % 239 for i in range(131071))
assert (root/'published').read_bytes() == local
assert (root/"reverse").read_bytes() == local
print('OpenSSH witnessed final confirmation without rewriting the published file or leaving a stage')
assert (root/'quota-final').read_bytes() == local
print('OpenSSH recovered the quota-limited payload and retained the original stage and control')
assert (root/'local-payload').read_bytes() == local
objects = sorted((root/'dav').iterdir(), key=lambda path: path.stat().st_size)
first, second, dav = objects
assert all(obj.is_file() and not obj.is_symlink() for obj in objects)
assert first.read_bytes() == bytes(i % 241 for i in range(16384))
assert second.read_bytes() == bytes(i % 251 for i in range(32768))
siblings = sorted((root/"sibling").iterdir(), key=lambda path: path.stat().st_size)
assert all(obj.is_file() and not obj.is_symlink() for obj in siblings)
assert [obj.read_bytes() for obj in siblings] == [first.read_bytes(), second.read_bytes()]
batch = sorted((root/"batch").iterdir(), key=lambda path: path.stat().st_size)
assert all(obj.is_file() and not obj.is_symlink() for obj in batch)
assert [obj.read_bytes() for obj in batch] == [first.read_bytes(), second.read_bytes()]
assert dav.is_file() and not dav.is_symlink() and dav.read_bytes() == (root/'local-payload').read_bytes()
large = bytes((i % 227 ^ i >> 12) & 255 for i in range(9 * 1024 * 1024 + 70001))
final, = (root/'large').glob('copy-*.bin')
partial, = (root/'large').glob('.chunks-*.part')
copied, = (root/'largecopy').iterdir()
assert not any(p.is_symlink() for p in (final, partial, copied))
assert final.read_bytes() == large and copied.read_bytes() == large
assert 0 < partial.stat().st_size < len(large) and large.startswith(partial.read_bytes())
print('OpenSSH continued a file above 8 MiB from its interrupted upload and holds a second verified copy')
finished = {str(p.relative_to(root/'finished')): p for p in (root/'finished').rglob('*') if not p.is_dir() or p.is_symlink()}
assert set(finished) == {'Show/one.mkv', 'Show/Subs/en.srt'} and not any(p.is_symlink() for p in finished.values()), finished
assert finished['Show/one.mkv'].read_bytes() == bytes(i % 233 for i in range(300000))
assert finished['Show/Subs/en.srt'].read_bytes() == bytes(i % 229 for i in range(9000))
print('OpenSSH holds the whole finished folder under its real names, with no unfinished upload left')
requests = (root/'dav-requests').read_text().splitlines()
batch = sorted((root/'dav-batch').iterdir(), key=lambda path: path.stat().st_size)
assert len(batch) == 2 and all(p.is_file() and not p.is_symlink() for p in batch)
assert [p.read_bytes() for p in batch] == [first.read_bytes(), second.read_bytes()]
wire = requests[-7:]
a, b = (batch if wire[1] == f'PUT /batch/{batch[0].name} *' else batch[::-1])
assert wire == ['PROPFIND /batch/ -', f'PUT /batch/{a.name} *', f'GET /batch/{a.name} -',
                f'PUT /batch/{b.name} *', f'GET /batch/{b.name} -', f'GET /batch/{a.name} -', f'GET /batch/{b.name} -'], wire
print("SFTP folder relayed to WebDAV with exact bytes and no repeated writes")
requests = requests[:-7]
fromdav = sorted((root/"fromdav").iterdir(), key=lambda path: path.stat().st_size)
assert all(obj.is_file() and not obj.is_symlink() for obj in fromdav)
assert [obj.read_bytes() for obj in fromdav] == [first.read_bytes(), second.read_bytes()]
assert sorted(requests[-2:]) == sorted(f'GET /collection/{obj.name} -' for obj in (first, second)), requests
requests = requests[:-2]
print("WebDAV folder verified on OpenSSH after stopping between members. Each source read exactly once.")
assert requests[:4] == ['PROPFIND /collection/ -', f'PUT /collection/{dav.name} *',
                    'PROPFIND /collection/ -', f'GET /collection/{dav.name} -'], requests
small, large, relayed = sorted((root/'dav-mirror').iterdir(), key=lambda path: path.stat().st_size)
assert requests[4:9] == ['PROPFIND /mirror/ -', f'PUT /mirror/{relayed.name} *', f'GET /mirror/{relayed.name} -', f'GET /mirror/{relayed.name} -', f'GET /mirror/{relayed.name} -'], requests
assert relayed.is_file() and not relayed.is_symlink() and relayed.read_bytes() == dav.read_bytes()
print('Interrupted SFTP retrieval relayed all hybrid bytes to WebDAV with a single conditional create')
requests = requests[:4] + requests[9:]
assert len(requests) == 23 and requests[14].startswith(requests[9][:-1] + "bytes="), requests
assert 0 < int(requests[14].split("bytes=")[1].removesuffix("-")) <= 8192, requests
requests = requests[:14] + requests[15:]
assert len(requests) == 22 and requests[4] == 'PROPFIND /collection/ -', requests
assert sorted(requests[5:7]) == sorted(f'PUT /collection/{obj.name} *' for obj in (first, second)), requests
assert sorted(requests[7:9]) == sorted(f'GET /collection/{obj.name} -' for obj in (first, second)), requests
assert [requests[9], requests[11]] == requests[7:9], requests
assert requests[10].startswith(requests[9][:-1] + 'bytes='), requests
offset = int(requests[10].split('bytes=')[1].removesuffix('-'))
assert 0 < offset <= 8192, requests

original = root/'dav'/requests[9].split()[1].split('/')[-1]
copied, remaining = (small, large) if original == first else (large, small)
assert requests[16:] == [f'GET /mirror/{copied.name} -', requests[11], f'PUT /mirror/{remaining.name} *',
                         f'GET /mirror/{remaining.name} -', f'GET /mirror/{copied.name} -', f'GET /mirror/{remaining.name} -'], requests
assert not remaining.is_symlink() and remaining.read_bytes() == (second if original == first else first).read_bytes()
assert requests[12:16] == ['PROPFIND /mirror/ -', requests[9], f'PUT /mirror/{copied.name} *', f'GET /mirror/{copied.name} -'], requests
original = root/'dav'/requests[9].split()[1].split('/')[-1]
assert copied.is_file() and not copied.is_symlink() and copied.read_bytes() == original.read_bytes()
print('WebDAV copied one verified object between separate collections despite a lost PUT reply')
print("WebDAV checked both members and resumed the first from a verified prefix without replay")
print('WebDAV matched all 131071 OpenSSH hybrid bytes with one conditional PUT and one GET across restart')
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

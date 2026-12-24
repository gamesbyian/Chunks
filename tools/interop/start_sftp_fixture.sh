#!/usr/bin/env bash
# A disposable password-authenticated OpenSSH server on loopback, for LocalSftpLargeDeliveryTest. Needs root,
# because OpenSSH checks a password only for real accounts. Source the printed lines, then run the test with
# --no-configuration-cache. Stop it with: kill "$(cat "$1/pid")"; userdel chunksfixture
set -euo pipefail
root=${1:?usage: start_sftp_fixture.sh <new directory outside any world-writable folder>}
port=${2:-42226}
mkdir "$root"
chmod 755 "$root"
id chunksfixture >/dev/null 2>&1 || useradd --no-create-home --home-dir "$root" --shell /usr/sbin/nologin chunksfixture
key=$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')
printf 'chunksfixture:%s\n' "$key" | chpasswd
for folder in one two three; do install -d -m 700 -o chunksfixture "$root/$folder"; done
ssh-keygen -q -N '' -t ed25519 -f "$root/host"
cat >"$root/config" <<CONFIG
ListenAddress 127.0.0.1
Port $port
HostKey $root/host
PidFile $root/pid
AuthorizedKeysFile none
UsePAM no
PasswordAuthentication yes
AllowUsers chunksfixture
Subsystem sftp internal-sftp
ForceCommand internal-sftp
CONFIG
mkdir -p /run/sshd
/usr/sbin/sshd -f "$root/config" -E "$root/log"
printf 'export CHUNKS_SFTP_ROOT=%s CHUNKS_SFTP_PORT=%s CHUNKS_SFTP_KEY=%s CHUNKS_SFTP_PIN=%s\n' "$root" "$port" "$key" \
    "$(ssh-keygen -lf "$root/host.pub" | cut -d' ' -f2)"

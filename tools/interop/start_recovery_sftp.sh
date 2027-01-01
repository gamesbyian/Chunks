#!/usr/bin/env bash
# Disposable machine only, as root: OpenSSH on 127.0.0.1:22 for a SeedHost-shaped account, and Transmission on 19291.
# Prints the exports RecoverySftpSetupInteropTest reads. Creates a throwaway account and one /etc/hosts line.
set -euo pipefail
[ "$(id -u)" = 0 ] || { echo "run as root on a disposable machine" >&2; exit 2; }
account=chunksfix host=ds1.seedhost.eu home=/home2/chunksfix
work="$(realpath -m "${1:?work directory}")"
mkdir -p "$work/tr" /run/sshd "$home/downloads"
id "$account" >/dev/null 2>&1 || useradd -d "$home" -s /usr/sbin/nologin "$account"
pass="$(head -c18 /dev/urandom | base64 | tr '+/' 'ab')"
echo "$account:$pass" | chpasswd
grep -q " $host\$" /etc/hosts || echo "127.0.0.1 $host" >> /etc/hosts
[ -f "$work/host" ] || ssh-keygen -q -N "" -t ecdsa -b 256 -f "$work/host"
/usr/sbin/sshd -f /dev/null -h "$work/host" -E "$work/sshd.log" -o ListenAddress=127.0.0.1:22 -o PidFile="$work/sshd.pid" \
  -o AllowUsers="$account" -o PasswordAuthentication=yes -o UsePAM=no -o DisableForwarding=yes \
  -o ForceCommand=internal-sftp -o "Subsystem=sftp internal-sftp"
cat > "$work/tr/settings.json" <<JSON
{"rpc-enabled":true,"rpc-port":19291,"rpc-bind-address":"127.0.0.1","rpc-authentication-required":true,
 "rpc-username":"$account","rpc-password":"$pass","rpc-whitelist-enabled":false,"rpc-host-whitelist-enabled":false,
 "download-dir":"$home/downloads","peer-port":51613,"dht-enabled":false,"lpd-enabled":false,"pex-enabled":false,
 "port-forwarding-enabled":false,"incomplete-dir-enabled":false}
JSON
nohup transmission-daemon -g "$work/tr" -f >"$work/tr.log" 2>&1 &
cat > "$work/env" <<ENV
export CHUNKS_RECOVERY_SFTP_RPC=http://127.0.0.1:19291/transmission/rpc
export CHUNKS_RECOVERY_SFTP_USER=$account CHUNKS_RECOVERY_SFTP_PASS='$pass'
export CHUNKS_RECOVERY_SFTP_HOST=$host CHUNKS_RECOVERY_SFTP_ROOT=$home/downloads
export CHUNKS_RECOVERY_SFTP_PIN=$(ssh-keygen -lf "$work/host.pub" | cut -d' ' -f2)
ENV
echo "source $work/env"

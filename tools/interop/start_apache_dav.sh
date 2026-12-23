#!/usr/bin/env bash
# A disposable loopback Apache mod_dav server, which accepts ranged uploads. Usage: start_apache_dav.sh ROOT PORT
set -euo pipefail
root=$1; port=$2
mkdir -p "$root/collection" "$root/.lock"
chmod 777 "$root" "$root/collection" "$root/.lock"
modules=/usr/lib/apache2/modules
cat > "$root/.httpd.conf" <<CONF
ServerRoot /etc/apache2
PidFile $root/.httpd.pid
Listen 127.0.0.1:$port
ServerName localhost
$( [ "$(id -u)" = 0 ] && printf 'User www-data\nGroup www-data' )
LoadModule mpm_event_module $modules/mod_mpm_event.so
LoadModule authz_core_module $modules/mod_authz_core.so
LoadModule dav_module $modules/mod_dav.so
LoadModule dav_fs_module $modules/mod_dav_fs.so
ErrorLog $root/.error.log
DavLockDB $root/.lock/db
DocumentRoot $root
<Directory $root/collection>
Dav On
Require all granted
</Directory>
CONF
exec /usr/sbin/apache2 -f "$root/.httpd.conf" "${@:3}"

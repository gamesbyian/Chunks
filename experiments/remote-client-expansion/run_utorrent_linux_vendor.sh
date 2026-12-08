#!/usr/bin/env bash
# Download and verify official dependencies before starting the isolated read-only fixture.
set -euo pipefail

fixture="$(cd "$(dirname "$0")" && pwd)"
stage="$(mktemp -d)"
trap 'rm -rf -- "$stage"' EXIT
chmod 0755 "$stage"
mkdir -p "$stage/bin" "$stage/lib"
package="$stage/utserver.tar.gz"
library="$stage/ssl.deb"
image="python:3.12-slim-bookworm@sha256:44cf1793efa7c7a476bb0f2cff81443f4a072c90c1cb127e2924933daa3e8c64"

fetch_checked() {
    local url="$1" file="$2" size="$3" checksum="$4"
    curl --fail --silent --show-error --max-time 40 --max-filesize "$size" \
        --proto '=https' "$url" --output "$file"
    test "$(wc -c < "$file")" -eq "$size"
    echo "$checksum  $file" | sha256sum --check --status
}

fetch_checked 'https://download-hr.utorrent.com/track/beta/endpoint/utserver/os/linux-x64-ubuntu-13-04' \
    "$package" 2259698 6e4f836d5ca6bc5ec48632b4e425a936d1a09ab38a6ed2ab8d7016dd8e2b81bf
fetch_checked 'https://archive.ubuntu.com/ubuntu/pool/main/o/openssl1.0/libssl1.0.0_1.0.2n-1ubuntu5.13_amd64.deb' \
    "$library" 1089156 ed14555671475a2db481049b4b66ecd376f79a7ca6d4d78a1702feb037aa5422

tar --extract --gzip --to-stdout --file "$package" utorrent-server-alpha-v3_3/utserver > "$stage/bin/utserver"
echo "cd4c00774fc0058fe9a6540bceead3c734dde97c504117bfbd0ccad1be611c25  $stage/bin/utserver" |
    sha256sum --check --status
chmod 0555 "$stage/bin/utserver"
tar --extract --gzip --to-stdout --file "$package" utorrent-server-alpha-v3_3/webui.zip > "$stage/bin/webui.zip"
for soname in libssl.so.1.0.0 libcrypto.so.1.0.0; do
    dpkg-deb --fsys-tarfile "$library" |
        tar --extract --to-stdout "./usr/lib/x86_64-linux-gnu/$soname" > "$stage/lib/$soname"
    test -s "$stage/lib/$soname"
done
cp "$fixture/utorrent_server_fixture.py" "$stage/verify.py"
rm -- "$package" "$library"
chmod 0755 "$stage/bin" "$stage/lib"
chmod 0444 "$stage/verify.py" "$stage/bin/webui.zip" "$stage/lib/"*.so.1.0.0

docker run --rm --platform linux/amd64 --network none --user 65534:65534 \
    --read-only --cap-drop=ALL --security-opt=no-new-privileges \
    --memory 256m --pids-limit 64 --cpus 2 \
    --tmpfs /tmp:rw,noexec,nosuid,nodev,size=64m,mode=1777 \
    --mount "type=bind,src=$stage,dst=/fixture,readonly" \
    "$image" python -B /fixture/verify.py

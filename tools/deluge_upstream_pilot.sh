#!/usr/bin/env bash
# CI-R05 comparison only: build the official release into this disposable runner's
# private prefix. Never install it into the system or change the Android engine.
set -euo pipefail
umask 077
[[ "${GITHUB_ACTIONS:-}" == true && -n "${RUNNER_TEMP:-}" ]] || exit 2
root="$RUNNER_TEMP/chunks-deluge-upstream-2.0.13"
mkdir "$root"
archive="$root/libtorrent-rasterbar-2.0.13.tar.gz"
curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
  --connect-timeout 15 --max-time 180 --retry 2 \
  'https://github.com/arvidn/libtorrent/releases/download/v2.0.13/libtorrent-rasterbar-2.0.13.tar.gz' \
  -o "$archive"
printf '%s  %s\n' '892cb75c06318e2420de0faf9f63a908069d3d237676e2459fd30abe0cb3b1bf' "$archive" | sha256sum -c -
mkdir "$root/source"
tar -xzf "$archive" --strip-components=1 --no-same-owner --no-same-permissions -C "$root/source"
# Static native core isolates the Python extension from the distro libtorrent
# that the other real clients may use. Do not set LD_LIBRARY_PATH or install
# into /usr. Build against the same distro Python and Boost as the control.
cmake -S "$root/source" -B "$root/build" -G Ninja \
  -DCMAKE_BUILD_TYPE=Release -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
  -DCMAKE_INSTALL_PREFIX="$root/prefix" -DCMAKE_INSTALL_LIBDIR=lib \
  -DBUILD_SHARED_LIBS=OFF -Dpython-bindings=ON -Dpython-egg-info=OFF \
  -Dpython-install-system-dir=OFF -DPython3_EXECUTABLE=/usr/bin/python3 \
  -Dbuild_tests=OFF -Dbuild_tools=OFF -Dbuild_examples=OFF
timeout --kill-after=30s 32m cmake --build "$root/build" --parallel 2
cmake --install "$root/build"
mapfile -t modules < <(find "$root/prefix" -type f -name 'libtorrent*.so')
[[ "${#modules[@]}" == 1 && -s "${modules[0]}" ]] || exit 1
module="$(realpath "${modules[0]}")"
[[ "$module" == "$root/prefix/"* ]] || exit 1
# Explicitly refuse the system native libtorrent as a dependency.
ldd "$module" > "$root/linkage.txt"
if grep -Eq 'libtorrent-rasterbar|not found' "$root/linkage.txt"; then
  echo 'CHUNKS_DELUGE_UPSTREAM: unexpected dynamic linkage' >&2
  exit 1
fi
dirname "$module" > "$root/module-dir"
echo 'CHUNKS_DELUGE_UPSTREAM: verified official archive, isolated Python/native build'

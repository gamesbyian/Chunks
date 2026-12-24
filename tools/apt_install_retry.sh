#!/usr/bin/env bash
# Bounded apt install for CI runners (usage: apt_install_retry.sh [--ubuntu-only] PACKAGE...).
#
# GitHub-hosted Ubuntu runners occasionally cannot reach their default (Azure) mirror;
# `apt-get update` then hangs until an outer timeout kills the job before any test starts
# (observed 2026-11-11: exit 124 for over two hours, also on plain main). This installs with
# short per-request timeouts and retries, and only if that fails rewrites the Azure mirror to the
# primary Ubuntu archive and tries once more. It verifies every requested package is installed and
# otherwise exits non-zero, so a missing dependency is never reported as success.
set -u
ubuntu_only=0
if [ "${1:-}" = "--ubuntu-only" ]; then
  ubuntu_only=1
  shift
fi
[ "$#" -ge 1 ] || { echo "usage: apt_install_retry.sh [--ubuntu-only] PACKAGE..." >&2; exit 2; }
SOURCES_DIR="${APT_SOURCES_DIR:-/etc/apt}"
OPTS=(-o Acquire::Retries=3 -o Acquire::http::Timeout=20 -o Acquire::https::Timeout=20)
if [ "$ubuntu_only" = 1 ]; then
  # Ubuntu-distributed disposable fixtures do not require third-party feeds.
  # Select the image's existing Ubuntu Deb822 file; keep its trust/keyring
  # configuration and fail closed if it is unavailable. No host source
  # removal, signature bypass, or substitution of a new repository.
  ubuntu_sources="$SOURCES_DIR/sources.list.d/ubuntu.sources"
  [ -r "$ubuntu_sources" ] || { echo "APT_SCOPE: Ubuntu source file unavailable" >&2; exit 1; }
  scoped_dir=$(mktemp -d) || exit 1
  trap 'rm -rf -- "$scoped_dir"' EXIT
  scoped_sources="$scoped_dir/ubuntu.sources"
  cp -- "$ubuntu_sources" "$scoped_sources" || exit 1
  OPTS+=(-o "Dir::Etc::sourcelist=$scoped_sources" -o Dir::Etc::sourceparts=- -o APT::Update::Error-Mode=any)
  echo "APT_SCOPE: Ubuntu image sources only" >&2
fi

apt_update()  { sudo timeout 150s apt-get update -qq "${OPTS[@]}"; }
apt_install() { sudo timeout 240s env DEBIAN_FRONTEND=noninteractive apt-get install -y -qq "${OPTS[@]}" "$@"; }
all_installed() {
  local pkg status
  for pkg in "$@"; do
    # dpkg -s also succeeds for some unpacked/config-files states.
    status=$(dpkg-query -W -f='${db:Status-Status} ${db:Status-Eflag}' "$pkg" 2>/dev/null) || return 1
    [ "$status" = "installed ok" ] || return 1
  done
}

clean_install() {
  local audit
  all_installed "$@" || return 1
  audit=$(sudo timeout 30s dpkg --audit 2>&1) || return 1
  [ -z "$audit" ] || return 1
  sudo timeout 30s apt-get check -qq "${OPTS[@]}"
}

install_checked() {
  local status=0
  apt_install "$@" || status=$?
  echo "APT_INSTALL: exit=$status" >&2
  # Timeout can land after dpkg configured all requested packages but before
  # apt finishes its final housekeeping. Never accept another nonzero exit,
  # and require exact configured packages and clean state on both paths.
  [ "$status" = 0 ] || [ "$status" = 124 ] || return 1
  clean_install "$@" || return 1
  if [ "$status" = 124 ]; then
    echo "APT_INSTALL: timed out; exact configured packages, clean dpkg audit and dependency check independently verified" >&2
  fi
  return 0
}

use_primary_archive() {
  local source_file
  for source_file in "${source_files[@]}"; do
    [ -f "$source_file" ] || continue
    sudo sed -i -E \
      's#https?://azure\.archive\.ubuntu\.com/ubuntu/?#http://archive.ubuntu.com/ubuntu/#g' "$source_file" || exit 1
  done
}

# A mirror that failed once in this job is not waited for again: on 2026-12-24 two such waits
# used 11 of the 30 minutes a real-client run has. Only this job's own temporary folder remembers it.
marker="${RUNNER_TEMP:+$RUNNER_TEMP/chunks-apt-default-mirror-failed}"
shopt -s nullglob
if [ "$ubuntu_only" = 1 ]; then
  # The isolated copy alone is changed; third-party and host files are untouched.
  source_files=("$scoped_sources")
else
  source_files=("$SOURCES_DIR"/sources.list "$SOURCES_DIR"/sources.list.d/*.sources "$SOURCES_DIR"/sources.list.d/*.list)
fi
if [ -n "$marker" ] && [ -e "$marker" ]; then
  echo "APT_FALLBACK: default mirror already failed in this job; using archive.ubuntu.com" >&2
  use_primary_archive
fi

if apt_update && install_checked "$@"; then exit 0; fi

echo "APT_FALLBACK: default mirror failed; retrying against archive.ubuntu.com" >&2
use_primary_archive
if apt_update && install_checked "$@"; then
  echo "APT_FALLBACK: installed via archive.ubuntu.com" >&2
  [ -z "$marker" ] || : > "$marker" || true
  exit 0
fi
echo "APT_FALLBACK: packages not installed after retries and mirror fallback: $*" >&2
exit 1

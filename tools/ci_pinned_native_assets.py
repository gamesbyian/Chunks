#!/usr/bin/env python3
"""Prepare only the three SHA-pinned release assets for disposable CI builds."""
import argparse
import re
import subprocess
import tempfile
from pathlib import Path

from tools.ci_dependency_seed import NATIVES, SeedRejected, digest_file, native_pins, require

MAX_NATIVE = 64 * 1024 * 1024
LOCK = Path("app/native/libtorrent4j-native.properties")


def release_tag(lock):
    require(lock.is_file() and not lock.is_symlink(), "invalid native release lock")
    tags = [line.split("=", 1)[1] for line in lock.read_text(encoding="utf-8").splitlines()
            if line.startswith("release_tag=")]
    require(len(tags) == 1 and re.fullmatch(r"[A-Za-z0-9._-]+", tags[0]),
            "invalid native release tag")
    return tags[0]


def verify_assets(directory, lock=LOCK):
    release_tag(lock)
    return verify_members(directory, native_pins(lock))


def verify_members(directory, pins):
    require(directory.is_dir() and not directory.is_symlink(), "missing native asset directory")
    require({p.name for p in directory.iterdir()} == set(NATIVES), "unexpected native asset inventory")
    total = 0
    for name, key in NATIVES.items():
        size, actual = digest_file(directory / name, maximum=MAX_NATIVE)
        require(size > 0 and actual == pins[key], "native asset digest mismatch")
        total += size
    return total


def download(tag, name, target):
    require(name in NATIVES, "unexpected native asset name")
    url = f"https://github.com/gamesbyian/Chunks/releases/download/{tag}/{name}"
    result = subprocess.run(
        ["curl", "--fail", "--silent", "--show-error", "--location",
         "--proto", "=https", "--proto-redir", "=https", "--connect-timeout", "15",
         "--max-time", "120", "--max-filesize", str(MAX_NATIVE),
         "--write-out", "%{http_code}", "--output", str(target), url],
        capture_output=True, text=True, timeout=130)
    status = result.stdout.strip()
    if result.returncode or status != "200":
        reason = "native release transport failed"
        if re.fullmatch(r"[1-5][0-9]{2}", status):
            reason += f" HTTP {status}"
        raise SeedRejected(reason)


def fetch_assets(directory, lock=LOCK, fetch=download):
    tag = release_tag(lock)
    pins = native_pins(lock)
    require(not directory.exists() and not directory.is_symlink(),
            "native asset destination already exists")
    require(directory.parent.is_dir(), "native asset parent unavailable")
    # No partially fetched directory can be consumed or cached.
    with tempfile.TemporaryDirectory(prefix="native-assets-", dir=directory.parent) as scratch:
        staged = Path(scratch) / "verified"
        staged.mkdir()
        for name in NATIVES:
            fetch(tag, name, staged / name)
        total = verify_members(staged, pins)
        staged.rename(directory)
    return total


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=("fetch", "verify"))
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    try:
        operation = fetch_assets if args.operation == "fetch" else verify_assets
        total = operation(args.directory)
        print(f"CHUNKS_PINNED_NATIVE_ASSETS: operation={args.operation} files=3 bytes={total} "
              f"lock_sha256={digest_file(LOCK)[1]}")
    except SeedRejected as exc:
        raise SystemExit(f"CHUNKS_PINNED_NATIVE_ASSETS: refused: {exc}") from None
    except (OSError, UnicodeError, subprocess.SubprocessError):
        raise SystemExit("CHUNKS_PINNED_NATIVE_ASSETS: unavailable") from None


if __name__ == "__main__":
    main()

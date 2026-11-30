#!/usr/bin/env python3
"""Confirm the pinned BitTorrent JNI notices are present in an APK."""
import argparse
import hashlib
import sys
from zipfile import BadZipFile, ZipFile


NOTICES = {
    "libtorrent4j-MIT.txt": "2e9e1fc1ea3cb3fb2431c5250b653c29e2977545fa7e77ae6f741a0611767f04",
    "libtorrent-BSD.txt": "77d319baf9b855d3f41e7a8a05ce90d407be1396b16a362bea2351bff7e3ce46",
    "Boost-1.0.txt": "c9bff75738922193e67fa726fa225535870d2aa1059f91452c411736284ad566",
    "OpenSSL-Apache-2.0.txt": "7d5450cb2d142651b8afa315b5f238efc805dad827d91ba367d8516bc9d49e7a",
}


def verify(apk):
    with ZipFile(apk) as archive:
        for notice, expected in NOTICES.items():
            path = "assets/licenses/" + notice
            matches = [item for item in archive.infolist() if item.filename == path]
            if len(matches) != 1:
                raise ValueError(f"expected exactly one {notice}")
            item = matches[0]
            if not 0 < item.file_size <= 65536 or hashlib.sha256(archive.read(item)).hexdigest() != expected:
                raise ValueError(f"unexpected bytes for {notice}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk")
    args = parser.parse_args()
    try:
        verify(args.apk)
    except (OSError, BadZipFile, ValueError, RuntimeError) as error:
        print(f"CHUNKS_NATIVE_NOTICES: {error}", file=sys.stderr)
        return 1
    print(f"CHUNKS_NATIVE_NOTICES: verified={len(NOTICES)} bundle=BitTorrent-JNI")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

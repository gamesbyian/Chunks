#!/usr/bin/env python3
"""Confirm pinned native notices and consistent optional archive-worker packaging."""
import argparse
import hashlib
import sys
from pathlib import Path
from zipfile import BadZipFile, ZipFile


NATIVE_LOCK = Path(__file__).resolve().parents[1] / "app/native/libtorrent4j-native.properties"
ENGINE_NAME = "libtorrent4j.so"
ENGINE_PINS = {
    "lib/arm64-v8a/libtorrent4j.so": "android_arm64_v8a_sha256",
    "lib/x86_64/libtorrent4j.so": "android_x86_64_sha256",
}


def read_native_lock(path=NATIVE_LOCK):
    pins = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            if key in pins:
                raise ValueError(f"duplicate native lock key {key}")
            pins[key] = value
    return pins


def apk_native_engine_digests(archive, pins):
    """Verify the APK's native engine inventory and hash each expected object once."""
    engines = sorted(
        (item for item in archive.infolist() if item.filename.rsplit("/", 1)[-1] == ENGINE_NAME),
        key=lambda item: item.filename,
    )
    names = [item.filename for item in engines]
    if names != sorted(ENGINE_PINS):
        raise ValueError(f"APK must contain exactly {sorted(ENGINE_PINS)} once each; found {names}")
    verified = {}
    for item in engines:
        path = item.filename
        with archive.open(item) as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        pinned = pins.get(ENGINE_PINS[path])
        if digest != pinned:
            raise ValueError(f"{path} sha256 {digest} is not the pinned {pinned or 'value'}")
        verified[path] = digest
    return verified


NOTICES = {
    "libtorrent4j-MIT.txt": "2e9e1fc1ea3cb3fb2431c5250b653c29e2977545fa7e77ae6f741a0611767f04",
    "libtorrent-BSD.txt": "77d319baf9b855d3f41e7a8a05ce90d407be1396b16a362bea2351bff7e3ce46",
    "Boost-1.0.txt": "c9bff75738922193e67fa726fa225535870d2aa1059f91452c411736284ad566",
    "OpenSSL-Apache-2.0.txt": "7d5450cb2d142651b8afa315b5f238efc805dad827d91ba367d8516bc9d49e7a",
    # Embedded in the pinned libtorrent4j.so (#2660): WebRTC/WebTorrent support and libtorrent's signal guard.
    "MPL-2.0.txt": "fab3dd6bdab226f1c08630b1dd917e11fcb4ec5e1e020e2c16f83a0a13863e85",
    "usrsctp-BSD.txt": "fa53711b25af4b9a9b8dadfea3cb38166ec4b96760c8d62b284055554537d9ef",
    "plog-MIT.txt": "e4d01796524cbc13b1571a1f0914823c6a23b316ba039e7014f47a4eef7fd4c3",
    "try_signal-BSD-3-Clause.txt": "18a7c1435a7a7ebc120a181c7309d0d7dfcbec76be4950ff23c9aa37f9c93725",
}

RAR_NOTICE = "assets/unrar-worker-LICENSE.txt"
RAR_NOTICE_SHA256 = "6ecc1687808b7d66b24f874755abfed7464d9751ed0001cd4e8e5d9bf397ff8a"
RAR_WORKERS = frozenset(f"lib/{abi}/libchunks_rar_worker.so" for abi in ("x86_64", "arm64-v8a"))
RAR_PROBES = frozenset(("libchunks_unrar_probe.so", "libchunks_unrar_fd_probe.so"))


def verify_notice(archive, notices, path, expected):
    item = notices.get(path)
    if item is None:
        raise ValueError(f"expected exactly one {path}")
    if not 0 < item.file_size <= 65536 or hashlib.sha256(archive.read(item)).hexdigest() != expected:
        raise ValueError(f"unexpected bytes for {path}")


def verify(apk, require_rar_worker=False, engine_pins=None):
    expected = {"assets/licenses/" + name: digest for name, digest in NOTICES.items()}
    with ZipFile(apk) as archive:
        if engine_pins is not None:
            for path, digest in apk_native_engine_digests(archive, engine_pins).items():
                abi = path.split("/")[1]
                print(f"CHUNKS_PINNED_NATIVE: abi={abi} sha256={digest} pinned={engine_pins[ENGINE_PINS[path]]}")
        notices = {}
        workers = []
        for item in archive.infolist():
            path = item.filename
            if path in expected or path == RAR_NOTICE:
                if path in notices:
                    raise ValueError(f"expected exactly one {path}")
                notices[path] = item
            basename = path.rsplit("/", 1)[-1]
            if basename in RAR_PROBES:
                raise ValueError("test-only UnRAR decoder found in app APK")
            if basename == "libchunks_rar_worker.so":
                workers.append(item)

        for path, digest in expected.items():
            verify_notice(archive, notices, path, digest)
        if require_rar_worker or workers or RAR_NOTICE in notices:
            if len(workers) != len(RAR_WORKERS) or {item.filename for item in workers} != RAR_WORKERS:
                raise ValueError("expected exactly one archive worker for each supported Android ABI")
            if any(item.file_size == 0 for item in workers):
                raise ValueError("archive worker binary is empty")
            verify_notice(archive, notices, RAR_NOTICE, RAR_NOTICE_SHA256)
            return True
        return False


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk")
    parser.add_argument("--require-rar-worker", action="store_true")
    parser.add_argument("--verify-engine", action="store_true", help="Check the packaged libtorrent4j ABI inventory and digests")
    args = parser.parse_args()
    try:
        pins = read_native_lock() if args.verify_engine else None
        has_rar_worker = verify(args.apk, require_rar_worker=args.require_rar_worker, engine_pins=pins)
    except (OSError, BadZipFile, ValueError, RuntimeError) as error:
        print(f"CHUNKS_NATIVE_NOTICES: {error}", file=sys.stderr)
        return 1
    print(f"CHUNKS_NATIVE_NOTICES: verified={len(NOTICES)} bundle=BitTorrent-JNI")
    if has_rar_worker:
        print("CHUNKS_NATIVE_NOTICES: verified=1 bundle=UnRAR abi_count=2")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

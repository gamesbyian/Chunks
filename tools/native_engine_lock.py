"""Pinned libtorrent4j release assets and their installed Android paths."""

from pathlib import Path
import re


LOCK = Path(__file__).resolve().parents[1] / "app/native/libtorrent4j-native.properties"
_ANDROID = (
    ("arm64", "arm64-v8a", "android_arm64_v8a_sha256"),
    ("x86_64", "x86_64", "android_x86_64_sha256"),
)
RELEASE_DIGEST_KEYS = {
    **{f"libtorrent4j-android-{asset}.so": key for asset, _, key in _ANDROID},
    "libtorrent4j-linux-x86_64.so": "linux_x86_64_sha256",
}
APK_DIGEST_KEYS = {f"lib/{abi}/libtorrent4j.so": key for _, abi, key in _ANDROID}


class NativeLockError(ValueError):
    """Fixed diagnostic for invalid release declarations."""


def read_native_lock(path=LOCK):
    """Read one exact lock observation for origin selection and byte verification."""
    if not path.is_file() or path.is_symlink():
        raise NativeLockError("invalid native release lock")
    values = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        if key in values:
            raise NativeLockError("duplicate native lock key")
        values[key] = value
    if not re.fullmatch(r"[A-Za-z0-9._-]+", values.get("release_tag", "")):
        raise NativeLockError("invalid native release tag")
    if any(not re.fullmatch(r"[0-9a-f]{64}", values.get(key, "")) for key in RELEASE_DIGEST_KEYS.values()):
        raise NativeLockError("invalid or missing native digest pin")
    return values

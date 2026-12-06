#!/usr/bin/env python3
"""CI-only, checksum-verified Robolectric SDK preflight.

Robolectric 4.17's MavenArtifactFetcher checks ~/.m2/repository before
fetching SDK jars at JVM-test runtime. This is an early, bounded download;
it changes no test selection, Gradle offline mode or production APK.
"""
from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import re
import socket
import ssl
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import urlopen
import xml.etree.ElementTree as ET
import zipfile

ROBOLECTRIC_VERSION = "4.17"
SDK_TO_ARTIFACT = {
    29: "10-robolectric-5803371-i7",
    35: "15-robolectric-13954326-i7",
}
# Maven Central SHA-512 sidecars for the reviewed POM and SDK jar, verified
# against the actual cached artifacts. Updating the SDK requires both pins.
SDK_SHA512 = {
    29: {
        "pom": "fbb699a6687ff884eb29a200529d237cfa2e7bfabf80f75699d396fccb4017dc2555739b829d2925d5a5b8ea4b0a6a041ab95406ba3e6b39f01c905edc7b7c8d",
        "jar": "d8907eec0646ae1b71ec306cc61449c76c61a7a08eaca44eb4aa30937cfcf5dcaf7d0938cbea76b3bd85a83646b012ff499faa11cea45e32df7aff62e791951f",
    },
    35: {
        "pom": "e16eb42ba12b823ede906bec317f73688c58d05ebc7f6f4c39ff555c08926515aac59dbddddd888b87c85a022d756d6aa1520cc0276e2adee2caf946ad79e659",
        "jar": "5fc64ffccf4788154162686b3966ddd63abea8326542c465e2a7f0129fc92770d0e1e8ddcfabd7f1500e491ec02e3b4104b9e51b61fccd9cf08006c9dc02987c",
    },
}
GROUP_PATH = "org/robolectric/android-all-instrumented"
ARTIFACT = "android-all-instrumented"
MAVEN_ROOT = "https://repo.maven.apache.org/maven2"
# Google's official Maven Central mirror serves payloads when Central is
# unavailable. The same Central-derived checksums verify either source.
PAYLOAD_MIRROR_ROOT = "https://maven-central.storage-download.googleapis.com/maven2"
JAR_LIMIT = 300 * 1024 * 1024
POM_LIMIT = 512 * 1024
CHECKSUM_LIMIT = 256
MAX_ATTEMPTS = 3


class PrefetchFailure(RuntimeError):
    """Bounded acquisition or integrity failure; never disclose HTTP content."""


def check_robolectric_pin(gradle_file: Path) -> None:
    source = gradle_file.read_text(encoding="utf-8")
    expected = f'testImplementation("org.robolectric:robolectric:{ROBOLECTRIC_VERSION}")'
    if expected not in source:
        raise PrefetchFailure("robolectric-version-changed")


def read_limited(url: str, destination: Path, *, limit: int, opener=urlopen) -> None:
    if not url.startswith("https://"):
        raise PrefetchFailure("insecure-url")
    total = 0
    with opener(url, timeout=40) as response, destination.open("wb") as out:
        while True:
            chunk = response.read(256 * 1024)
            if not chunk:
                break
            total += len(chunk)
            if total > limit:
                raise PrefetchFailure("oversized-artifact")
            out.write(chunk)
    if not total:
        raise PrefetchFailure("empty-artifact")


def download_failure_kind(error: Exception) -> str:
    """An allowlisted classification with no URL, response, or local pathname."""
    if isinstance(error, HTTPError) and type(error.code) is int and 100 <= error.code <= 599:
        return f"http-{error.code}"
    cause = error.reason if isinstance(error, URLError) else error
    if isinstance(cause, TimeoutError):
        return "timeout"
    if isinstance(cause, socket.gaierror):
        return "dns"
    if isinstance(cause, ssl.SSLError):
        return "tls"
    if isinstance(error, PrefetchFailure) and error.args and error.args[0] in (
        "insecure-url", "oversized-artifact", "empty-artifact",
        "invalid-maven-checksum", "maven-sha512-mismatch",
    ):
        return error.args[0]
    return "encoding" if isinstance(error, UnicodeError) else "unclassified-io-or-data"


def verified_download(base: str, filename: str, scratch: Path, *, limit: int,
                      attempts: int = MAX_ATTEMPTS, opener=urlopen,
                      pause=time.sleep, payload_base: str | None = None,
                      pinned_sha512: str | None = None) -> tuple[Path, Path, int]:
    if not re.fullmatch(r"android-all-instrumented-[A-Za-z0-9.\-]+\.(?:pom|jar)", filename):
        raise PrefetchFailure("unexpected-artifact-name")
    payload = scratch / filename
    checksum = scratch / (filename + ".sha512")
    artifact = payload.suffix[1:]
    for attempt in range(1, attempts + 1):
        phase, endpoint = "checksum", "origin"
        try:
            if pinned_sha512 is None:
                read_limited(f"{base}/{filename}.sha512", checksum,
                             limit=CHECKSUM_LIMIT, opener=opener)
                expected = checksum.read_text(encoding="ascii").strip().lower()
            else:
                expected = pinned_sha512
            if not re.fullmatch(r"[0-9a-f]{128}", expected):
                raise PrefetchFailure("invalid-maven-checksum")
            phase = "payload"
            if payload_base:
                endpoint = "mirror"
            read_limited(f"{payload_base or base}/{filename}", payload, limit=limit, opener=opener)
            phase = "verify-payload"
            actual = hashlib.sha512()
            with payload.open("rb") as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b""):
                    actual.update(block)
            if actual.hexdigest() != expected:
                raise PrefetchFailure("maven-sha512-mismatch")
            if pinned_sha512 is not None:
                checksum.write_text(expected, encoding="ascii")
            return payload, checksum, attempt
        except (OSError, PrefetchFailure, ValueError) as error:
            kind = download_failure_kind(error)
            print(f"CHUNKS_ROBOLECTRIC_DOWNLOAD: artifact={artifact} attempt={attempt} "
                  f"phase={phase} endpoint={endpoint} kind={kind}", flush=True)
            payload.unlink(missing_ok=True)
            checksum.unlink(missing_ok=True)
            if attempt == attempts:
                raise PrefetchFailure("verified-download-exhausted") from None
            pause(min(2 ** (attempt - 1), 4))
    raise PrefetchFailure("attempt-accounting")


def validate_jar(path: Path) -> None:
    try:
        with zipfile.ZipFile(path) as archive:
            if not any(name.endswith(".class") for name in archive.namelist()):
                raise PrefetchFailure("no-android-classes")
    except (zipfile.BadZipFile, OSError):
        raise PrefetchFailure("invalid-jar") from None


def validate_pom(path: Path, version: str) -> None:
    try:
        root = ET.parse(path).getroot()
        ns = "{http://maven.apache.org/POM/4.0.0}"
        lookup = lambda name: root.findtext(ns + name) or root.findtext(name)
        if (lookup("groupId"), lookup("artifactId"), lookup("version")) != (
            "org.robolectric", ARTIFACT, version
        ):
            raise PrefetchFailure("wrong-maven-coordinate")
    except ET.ParseError:
        raise PrefetchFailure("invalid-pom") from None


def prefetch(*, sdk: int, gradle_file: Path, home: Path,
             maven_root: str = MAVEN_ROOT, opener=urlopen,
             pause=time.sleep, payload_root: str | None = None,
             pinned_sha512: dict[str, str] | None = None) -> dict:
    if sdk not in SDK_TO_ARTIFACT:
        raise PrefetchFailure("unsupported-sdk")
    check_robolectric_pin(gradle_file)
    if pinned_sha512 is not None and (
        pinned_sha512.keys() != {"jar", "pom"} or
        any(not re.fullmatch(r"[0-9a-f]{128}", value) for value in pinned_sha512.values())
    ):
        raise PrefetchFailure("invalid-maven-checksum")
    version = SDK_TO_ARTIFACT[sdk]
    jar_name = f"{ARTIFACT}-{version}.jar"
    pom_name = f"{ARTIFACT}-{version}.pom"
    target = home / ".m2" / "repository" / GROUP_PATH / version
    target.mkdir(parents=True, exist_ok=True)
    jar_target = target / jar_name
    pom_target = target / pom_name
    # A previously cached JAR is trusted only with its verified sidecar.
    existing = True
    for name in (jar_name, pom_name):
        file = target / name
        checksum = target / (name + ".sha512")
        if not file.is_file() or not checksum.is_file():
            existing = False
            break
        digest = checksum.read_text(encoding="ascii").strip().lower()
        if not re.fullmatch(r"[0-9a-f]{128}", digest) or (
            pinned_sha512 is not None and digest != pinned_sha512[file.suffix[1:]]
        ):
            existing = False
            break
        hasher = hashlib.sha512()
        with file.open("rb") as reader:
            for block in iter(lambda: reader.read(1024 * 1024), b""):
                hasher.update(block)
        if hasher.hexdigest() != digest:
            existing = False
            break
    if existing:
        validate_jar(jar_target)
        validate_pom(pom_target, version)
        return {"sdk": sdk, "source": "verified-cache", "attempts": 0}

    base = f"{maven_root.rstrip('/')}/{GROUP_PATH}/{version}"
    payload_base = f"{payload_root.rstrip('/')}/{GROUP_PATH}/{version}" if payload_root else None
    if payload_base is not None and not payload_base.startswith("https://"):
        raise PrefetchFailure("insecure-url")
    with tempfile.TemporaryDirectory(prefix=".robolectric-staging-", dir=target) as tmp:
        scratch = Path(tmp)
        pom, pom_sha, pom_tries = verified_download(base, pom_name, scratch,
            limit=POM_LIMIT, opener=opener, pause=pause, payload_base=payload_base,
            pinned_sha512=pinned_sha512["pom"] if pinned_sha512 is not None else None)
        validate_pom(pom, version)
        jar, jar_sha, jar_tries = verified_download(base, jar_name, scratch,
            limit=JAR_LIMIT, opener=opener, pause=pause, payload_base=payload_base,
            pinned_sha512=pinned_sha512["jar"] if pinned_sha512 is not None else None)
        validate_jar(jar)
        # Robolectric treats jar existence as the fetched marker: install last.
        for name in (pom_sha.name, pom.name, jar_sha.name, jar.name):
            os.replace(scratch / name, target / name)
    return {"sdk": sdk, "source": "verified-mirror-payload" if payload_base else "verified-prefetch",
            "attempts": max(pom_tries, jar_tries)}


def prefetch_with_mirror_fallback(**kwargs) -> dict:
    """Central first; only an exhausted download falls back to mirror payloads."""
    try:
        return prefetch(**kwargs)
    except PrefetchFailure as exc:
        if exc.args[0] != "verified-download-exhausted":
            raise
    return prefetch(payload_root=PAYLOAD_MIRROR_ROOT, **kwargs)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk", type=int, required=True, choices=tuple(SDK_TO_ARTIFACT))
    parser.add_argument("--gradle-file", type=Path, default=Path("app/build.gradle.kts"))
    args = parser.parse_args()
    started = time.monotonic()
    try:
        result = prefetch_with_mirror_fallback(sdk=args.sdk, gradle_file=args.gradle_file,
                                               home=Path.home(), pinned_sha512=SDK_SHA512[args.sdk])
    except (PrefetchFailure, OSError) as exc:
        kind = exc.args[0] if isinstance(exc, PrefetchFailure) else "filesystem-error"
        print(f"CHUNKS_ROBOLECTRIC_PREFLIGHT: status=failed kind={kind}")
        raise SystemExit(1)
    print(f"CHUNKS_ROBOLECTRIC_PREFLIGHT: status=passed sdk={result['sdk']} "
          f"source={result['source']} attempts={result['attempts']} "
          f"elapsed_s={time.monotonic()-started:.1f}")


if __name__ == "__main__":
    main()

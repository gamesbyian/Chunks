#!/usr/bin/env python3
"""Offline check for drift among the Chunks Android Gradle CI toolchains.

This verifies *declared pins* and the bytes of the checked-in Gradle Wrapper. Gradle
itself compares each download with gradle/verification-metadata.xml; here only the
settings of that file are checked, so that it cannot be switched off unnoticed.
Only bounded non-font build workflows are included. No network, Gradle or SDK.
"""
from __future__ import annotations

import hashlib
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
GRADLE = "9.3.1"
JDK = "17"
# Gradle's own wrapper bootstrap and distribution for that version.
WRAPPER_JAR = "b3a875ddc1f044746e1b1a55f645584505f4a10438c1afea9f15e92a7c42ec13"
DISTRIBUTION = "b266d5ff6b90eada6dc3b20cb090e3731302e553a27c5d3e4df1f0d76beaff06"

# Build and acceptance workflows; remote/Android font lab is deliberately isolated.
WORKFLOWS = (
    "android-check.yml",
    "android10-downloads-instrumentation.yml",
    "native-add-instrumentation.yml",
    "native-post-add-collision-witness.yml",
    "minified-smoke.yml",
    "release-shrink-smoke.yml",
    "native-visual-atlas.yml",
    "android-fgs-timeout-repro.yml",
    "android-public-swarm.yml",
    "disposable-rtorrent-probe.yml",
    "release-apk.yml",
    "publish-debug-apk.yml",
)

PIN = re.compile(r"(?m)^\s*(gradle-version|java-version):\s*['\"]?([^'\"\s#]+)")
AGP = re.compile(r'id\("com\.android\.application"\)\s+version\s+"([^"]+)"')
KOTLIN = re.compile(r'id\("org\.jetbrains\.kotlin\.plugin\.compose"\)\s+version\s+"([^"]+)"')
NUMERIC_VERSION = re.compile(r"[0-9]+(?:\.[0-9]+){2}(?:-[0-9A-Za-z.]+)?")
LIBTORRENT = re.compile(r'val\s+libtorrent4j\s*=\s*"([^"]+)"')


def validate(workflows: dict[str, str], root_gradle: str, app_gradle: str) -> list[str]:
    errors: list[str] = []
    for name in WORKFLOWS:
        source = workflows.get(name)
        if source is None:
            errors.append(f"{name}: workflow missing")
            continue
        # Both reviewed major tags and audited immutable action commits are
        # accepted while the remaining build workflows migrate individually.
        # Arbitrary revisions, including unknown SHAs, never qualify.
        # Require a real steps-level `uses:` declaration, not a string in a
        # comment, workflow description, or unrelated attacker-controlled step.
        def has_reviewed_action(action: str, revisions: tuple[str, ...]) -> bool:
            accepted = "|".join(re.escape(rev) for rev in revisions)
            return bool(re.search(
                rf"(?m)^\s*-\s+uses:\s*{re.escape(action)}@(?:{accepted})"
                rf"\s*(?:#.*)?$",
                source,
            ))
        if not has_reviewed_action(
            "gradle/actions/setup-gradle",
            ("v4", "ed408507eac070d1f99cc633dbcf757c94c7933a"),
        ):
            errors.append(f"{name}: expected reviewed setup-gradle action")
        if not has_reviewed_action(
            "actions/setup-java",
            ("v4", "cf277c60eb25467037889841efdb72551f06f6c3"),
        ):
            errors.append(f"{name}: expected reviewed setup-java action")
        pins: dict[str, list[str]] = {"gradle-version": [], "java-version": []}
        for k, v in PIN.findall(source):
            pins[k].append(v)
        for key, required in (("gradle-version", GRADLE), ("java-version", JDK)):
            if not pins[key] or any(v != required for v in pins[key]):
                errors.append(f"{name}: {key} must be explicitly pinned to {required}, got {pins[key]}")
        # Gradle invocation must agree with setup-gradle, rather than fetching
        # an unrelated wrapper or compiling under a locally inherited version.
        if re.search(r"(?<![A-Za-z0-9_])\./gradlew\b", source):
            errors.append(f"{name}: build with the pinned setup-gradle, not the wrapper")

    for label, pattern in (("Android Gradle plugin", AGP), ("Kotlin Compose plugin", KOTLIN)):
        matches = pattern.findall(root_gradle)
        if len(matches) != 1 or not NUMERIC_VERSION.fullmatch(matches[0]):
            errors.append(f"{label}: require one explicit numeric fixed version, got {matches}")

    versions = LIBTORRENT.findall(app_gradle)
    if len(versions) != 1 or not NUMERIC_VERSION.fullmatch(versions[0]):
        errors.append(f"libtorrent4j: require one explicit fixed JNI version, got {versions}")

    # No dynamic Gradle coordinates in directly declared dependencies. Compose
    # platform-managed modules may legitimately omit a version entirely.
    for line in (root_gradle + "\n" + app_gradle).splitlines():
        code = line.split("//", 1)[0].strip()
        if not code or code.startswith("*"):
            continue
        if re.search(r'["\'][^"\']*(?:latest\.(?:release|integration)|SNAPSHOT|:[+]|:\[[0-9])[^"\']*["\']', code, re.I):
            errors.append("Dynamic dependency/plugin coordinate found")
            break
    return errors


def validate_wrapper(properties: str, jar: bytes) -> list[str]:
    errors: list[str] = []
    declared = dict(line.split("=", 1) for line in properties.splitlines() if "=" in line)
    if hashlib.sha256(jar).hexdigest() != WRAPPER_JAR:
        errors.append("gradle-wrapper.jar is not the reviewed wrapper")
    if declared.get("distributionUrl") != f"https\\://services.gradle.org/distributions/gradle-{GRADLE}-bin.zip":
        errors.append(f"wrapper must download Gradle {GRADLE} from services.gradle.org")
    if declared.get("distributionSha256Sum") != DISTRIBUTION:
        errors.append("wrapper must compare the Gradle download with its reviewed SHA-256")
    return errors


def validate_verification(metadata: str) -> list[str]:
    """Checksums are compulsory, and only sources and documentation are exempt from them."""
    errors: list[str] = []
    if "<verify-metadata>true</verify-metadata>" not in metadata:
        errors.append("dependency verification must cover module metadata")
    exempt = re.findall(r"<trust\b[^>]*>", metadata)
    if any(not re.fullmatch(r'<trust file="[^"]*(?:sources|javadoc)[^"]*" regex="true"/>', item) for item in exempt):
        errors.append("dependency verification exempts more than sources and documentation")
    if len(re.findall(r'<sha256 value="[0-9a-f]{64}"', metadata)) < 100:
        errors.append("dependency verification holds no usable set of checksums")
    return errors


def main() -> int:
    try:
        docs = {name: (ROOT / ".github/workflows" / name).read_text(encoding="utf-8")
                for name in WORKFLOWS}
        root = (ROOT / "build.gradle.kts").read_text(encoding="utf-8")
        app = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        properties = (ROOT / "gradle/wrapper/gradle-wrapper.properties").read_text(encoding="utf-8")
        jar = (ROOT / "gradle/wrapper/gradle-wrapper.jar").read_bytes()
        metadata = (ROOT / "gradle/verification-metadata.xml").read_text(encoding="utf-8")
    except OSError as exc:
        print(f"BLOCKED: cannot read build declaration ({type(exc).__name__})")
        return 2
    errors = validate(docs, root, app) + validate_wrapper(properties, jar) + validate_verification(metadata)
    for item in errors:
        print("BLOCKED: " + item)
    if errors:
        return 1
    print(f"PASS: {len(WORKFLOWS)} non-font workflows declare Gradle {GRADLE} / JDK {JDK}, "
          "fixed AGP/Kotlin/JNI versions and no inspected dynamic coordinates")
    print("PASS: reviewed Gradle wrapper, and checksums required for every resolved dependency")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

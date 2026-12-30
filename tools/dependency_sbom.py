#!/usr/bin/env python3
"""Release SBOM and advisory check for Chunks (dependency assurance, #2660 / O123).

`sbom` writes a CycloneDX 1.5 JSON document from three independent sources:
  * the resolved release runtime classpath (`gradle :app:dependencies
    --configuration releaseRuntimeClasspath` output): exact resolved versions;
  * the built APK: SHA-256 of every packaged native library, each of which must
    equal the pin in app/native/libtorrent4j-native.properties for libtorrent4j;
  * EMBEDDED below: components statically linked into libtorrent4j.so, which no
    package manager reports. Keep it identical to assets/licenses/NativeDependencies.txt.

`advisories` sends every Maven package URL from an SBOM to the OSV batch API and
compares each reported advisory with tools/dependency_advisory_triage.json.
An advisory without a reviewed disposition fails; a failed or incomplete query is
UNKNOWN and fails too: an unavailable scan is never reported as clean. Embedded
native components are not in OSV's package ecosystems; they stay under manual
upstream review (SECURITY.md) and are listed as such in the report.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
import urllib.request
import uuid
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
LOCK = ROOT / "app/native/libtorrent4j-native.properties"
TRIAGE = ROOT / "tools/dependency_advisory_triage.json"
OSV_BATCH = "https://api.osv.dev/v1/querybatch"
DISPOSITIONS = {"not-applicable", "mitigated", "fixed", "accepted-deferred", "applicable-pending"}

# Statically linked into the pinned libtorrent4j.so (verified from the binary's strings).
EMBEDDED = [
    ("libtorrent", "2.1.0", "https://github.com/arvidn/libtorrent", "24a3adf35d3e689bde700371337aad61b160bafa", "BSD-3-Clause"),
    ("openssl", "3.5.10", "https://github.com/openssl/openssl", "openssl-3.5.10", "Apache-2.0"),
    ("boost", "1.90.0", "https://github.com/boostorg/boost", "1bed2b0712b2119f20d66c5053def9173c8462a5", "BSL-1.0"),
    ("try_signal", None, "https://github.com/arvidn/try_signal", "105cce59972f925a33aa6b1c3109e4cd3caf583d", "BSD-3-Clause"),
    ("libdatachannel", "0.24.1", "https://github.com/paullouisageneau/libdatachannel", "a4d3211da33bc1114ae50d2dd12f4186b67aaba4", "MPL-2.0"),
    ("libjuice", None, "https://github.com/paullouisageneau/libjuice", "5948a4162d37bc213d6051b67ee2876ccc5a99a6", "MPL-2.0"),
    ("usrsctp", None, "https://github.com/paullouisageneau/usrsctp", "fec583d54493f879d2ae44a743423bf8a04371ab", "BSD-3-Clause"),
    ("plog", None, "https://github.com/SergiusTheBest/plog", "94899e0b926ac1b0f4750bfbd495167b4a6ae9ef", "MIT"),
]
NATIVE_PINS = {"arm64-v8a": "android_arm64_v8a_sha256", "x86_64": "android_x86_64_sha256"}

_LINE = re.compile(r"^[|\\+\- ]*([A-Za-z0-9_.\-]+):([A-Za-z0-9_.\-]+)(?::([^\s]+))?(?: -> ([^\s]+))?(.*)$")


def resolved_maven(tree_text: str) -> list[tuple[str, str, str]]:
    """Exact (group, name, version) set from a Gradle dependency tree; constraints and projects excluded."""
    found = set()
    for raw in tree_text.splitlines():
        if not raw.startswith(("+", "|", "\\", " ")) or "---" not in raw:
            continue
        body = raw.split("--- ", 1)[1].strip()
        if body.startswith("project ") or body.endswith("(c)") or body.endswith("(n)"):
            continue
        match = _LINE.match(body)
        if not match:
            raise ValueError(f"unrecognised dependency line: {body!r}")
        group, name, declared, selected, rest = match.groups()
        version = selected or declared
        if not version or rest.strip() not in ("", "(*)"):
            raise ValueError(f"unresolved or unexpected dependency line: {body!r}")
        found.add((group, name, version))
    if not found:
        raise ValueError("no resolved dependencies found")
    return sorted(found)


def read_lock(path: Path = LOCK) -> dict[str, str]:
    values = {}
    for line in path.read_text().splitlines():
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            values[key] = value
    return values


def native_libraries(apk: Path, lock: dict[str, str]) -> list[dict]:
    components = []
    with ZipFile(apk) as archive:
        entries = sorted((entry for entry in archive.infolist()
                          if entry.filename.startswith("lib/") and entry.filename.endswith(".so")),
                         key=lambda entry: entry.filename)
        if not entries:
            raise ValueError("APK contains no native libraries")
        names = [entry.filename for entry in entries]
        engines = [name for name in names if name.endswith("/libtorrent4j.so")]
        expected = sorted(f"lib/{abi}/libtorrent4j.so" for abi in NATIVE_PINS)
        if engines != expected:
            raise ValueError(f"APK must contain exactly {expected} once each; found {engines}")
        if len(set(names)) != len(names):
            raise ValueError("APK contains duplicate native libraries")
        for entry in entries:
            name = entry.filename
            abi = name.split("/")[1]
            with archive.open(entry) as stream:
                digest = hashlib.file_digest(stream, "sha256").hexdigest()
            if name.endswith("/libtorrent4j.so"):
                pinned = lock.get(NATIVE_PINS.get(abi, ""), "")
                if digest != pinned:
                    raise ValueError(f"{name} sha256 {digest} is not the pinned {pinned or 'value (unknown ABI)'}")
            components.append((name, abi, digest))
    out = []
    for name, abi, digest in components:
        entry = {"type": "file", "bom-ref": f"apk:{name}", "name": name,
                 "hashes": [{"alg": "SHA-256", "content": digest}],
                 "properties": [{"name": "chunks:abi", "value": abi}]}
        if name.endswith("/libtorrent4j.so"):
            entry["version"] = "2.1.0-39"
            entry["externalReferences"] = [{"type": "distribution", "url":
                f"https://github.com/gamesbyian/Chunks/releases/tag/{lock['release_tag']}"}]
            entry["components"] = [embedded_component(item, abi) for item in EMBEDDED]
        out.append(entry)
    return out


def embedded_component(item, abi: str) -> dict:
    name, version, repo, revision, license_id = item
    component = {"type": "library", "bom-ref": f"embedded:{abi}:{name}", "name": name,
                 "licenses": [{"license": {"id": license_id}}],
                 "externalReferences": [{"type": "vcs", "url": f"{repo}/tree/{revision}"}],
                 "properties": [{"name": "chunks:linkage", "value": "static"},
                                {"name": "chunks:revision", "value": revision}]}
    if version:
        component["version"] = version
    return component


def sbom(tree_text: str, apk: Path, source_sha: str, lock: dict[str, str] | None = None) -> dict:
    lock = lock or read_lock()
    if not re.fullmatch(r"[0-9a-f]{40}", source_sha):
        raise ValueError("source sha must be a full commit id")
    maven = [{"type": "library", "bom-ref": f"pkg:maven/{g}/{n}@{v}", "group": g, "name": n, "version": v,
              "purl": f"pkg:maven/{g}/{n}@{v}"} for g, n, v in resolved_maven(tree_text)]
    with apk.open("rb") as stream:
        apk_digest = hashlib.file_digest(stream, "sha256").hexdigest()
    return {
        "bomFormat": "CycloneDX", "specVersion": "1.5", "version": 1,
        "serialNumber": f"urn:uuid:{uuid.uuid5(uuid.NAMESPACE_URL, source_sha + apk_digest)}",
        "metadata": {"component": {"type": "application", "bom-ref": "chunks", "name": "Chunks",
                                   "hashes": [{"alg": "SHA-256", "content": apk_digest}],
                                   "properties": [{"name": "chunks:source-sha", "value": source_sha}]}},
        "components": maven + native_libraries(apk, lock),
    }


def load_triage(path: Path = TRIAGE) -> dict[str, dict]:
    entries = json.loads(path.read_text())["advisories"]
    for advisory, entry in entries.items():
        if entry.get("disposition") not in DISPOSITIONS or not entry.get("reason") or not entry.get("packages"):
            raise ValueError(f"triage entry {advisory} needs packages, a known disposition and a reason")
    return entries


def osv_query(purls: list[str], post=None) -> list[list[str]]:
    """Advisory ids per purl, in order. Raises on any transport or shape problem (UNKNOWN, never clean)."""
    def default_post(body: bytes) -> bytes:
        request = urllib.request.Request(OSV_BATCH, data=body, headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(request, timeout=60) as reply:
            return reply.read(16 * 1024 * 1024)
    post = post or default_post
    results = []
    for start in range(0, len(purls), 500):
        chunk = purls[start:start + 500]
        reply = json.loads(post(json.dumps({"queries": [{"package": {"purl": p}} for p in chunk]}).encode()))
        rows = reply.get("results")
        if not isinstance(rows, list) or len(rows) != len(chunk):
            raise ValueError("OSV reply does not answer every query")
        for row in rows:
            # OSV's clean answer for one package is exactly {}; anything else must be a complete vulns list.
            if not isinstance(row, dict) or set(row) - {"vulns"}:
                raise ValueError(f"OSV reply row is malformed or incomplete: {sorted(row) if isinstance(row, dict) else row!r}")
            vulns = row.get("vulns", [])
            if not isinstance(vulns, list) or not all(
                    isinstance(v, dict) and isinstance(v.get("id"), str) and v["id"] for v in vulns):
                raise ValueError("OSV reply row has a malformed vulns list")
            results.append(sorted(v["id"] for v in vulns))
    return results


def advisories(document: dict, triage: dict[str, dict], post=None) -> tuple[list[str], list[str]]:
    purls = sorted(c["purl"] for c in document["components"] if c.get("purl"))
    if not purls or not all(p.startswith("pkg:maven/") for p in purls):
        raise ValueError("SBOM has no Maven components to scan; an empty scan is not clean")
    found = osv_query(purls, post)
    report, unreviewed = [], []
    for purl, ids in zip(purls, found):
        for advisory in ids:
            entry = triage.get(advisory)
            if entry and purl.rsplit("@", 1)[0] in entry["packages"]:
                report.append(f"{advisory} {purl} {entry['disposition']}: {entry['reason']}")
            else:
                unreviewed.append(f"{advisory} {purl}")
    natives = sorted({c["name"] for f in document["components"] for c in f.get("components", [])})
    report.append("manual-upstream-review: " + ", ".join(natives))
    return report, unreviewed


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)
    make = sub.add_parser("sbom")
    make.add_argument("--dependencies", type=Path, required=True)
    make.add_argument("--apk", type=Path, required=True)
    make.add_argument("--source-sha", required=True)
    make.add_argument("--out", type=Path, required=True)
    check = sub.add_parser("advisories")
    check.add_argument("sbom", type=Path)
    args = parser.parse_args(argv)
    try:
        if args.command == "sbom":
            document = sbom(args.dependencies.read_text(), args.apk, args.source_sha)
            args.out.write_text(json.dumps(document, indent=2, sort_keys=True) + "\n")
            print(f"CHUNKS_SBOM: components={len(document['components'])} "
                  f"apk_sha256={document['metadata']['component']['hashes'][0]['content']}")
            return 0
        report, unreviewed = advisories(json.loads(args.sbom.read_text()), load_triage())
    except Exception as error:  # Every failure is reported; an advisory scan that did not finish is UNKNOWN.
        print(f"CHUNKS_DEPENDENCY_ASSURANCE: UNKNOWN {type(error).__name__}: {error}", file=sys.stderr)
        return 2
    for line in report:
        print("CHUNKS_ADVISORY_REVIEWED:", line)
    for line in unreviewed:
        print("CHUNKS_ADVISORY_UNREVIEWED:", line)
    print(f"CHUNKS_DEPENDENCY_ASSURANCE: reviewed={len(report) - 1} unreviewed={len(unreviewed)}")
    return 1 if unreviewed else 0


if __name__ == "__main__":
    raise SystemExit(main())

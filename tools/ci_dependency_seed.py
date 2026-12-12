#!/usr/bin/env python3
"""Disposable same-run Gradle read-only dependency transport.

This verifies the bytes of a seed from an explicitly selected successful job,
not the upstream authenticity of cached modules. The caller supplies the
archive digest independently through the current producer job's outputs.
Never publish to a persistent cache or consume an unrelated workflow's seed.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import zipfile

PROFILE = "linux-x86_64-jdk17-gradle9.3.1-qaMinified"
WORKFLOW = "Distributed offline R8 dependency cache pilot"
MAX_FILES = 50_000
MAX_FILE = 256 * 1024 * 1024
MAX_TOTAL = 1536 * 1024 * 1024
MAX_MANIFEST = 16 * 1024 * 1024
HEX64 = re.compile(r"[0-9a-f]{64}\Z")
HEX40 = re.compile(r"[0-9a-f]{40}\Z")
# Gradle 9.3.1 GroupedAndNamedUniqueFileStore strips leading zeros from SHA-1.
# This is a directory spelling rule, not an authenticity or integrity check.
# The independent archive and member digests remain SHA-256.
GRADLE_FILE_KEY = re.compile(r"(?:0|[1-9a-f][0-9a-f]{0,39})\Z")
SEGMENT = re.compile(r"[A-Za-z0-9_.+@-]{1,240}\Z")
NATIVES = {
    "libtorrent4j-android-arm64.so": "android_arm64_v8a_sha256",
    "libtorrent4j-android-x86_64.so": "android_x86_64_sha256",
    "libtorrent4j-linux-x86_64.so": "linux_x86_64_sha256",
}
WITNESSES = {
    "qaMinifiedCompileClasspath", "qaMinifiedRuntimeClasspath",
    "qaMinifiedAndroidTestCompileClasspath", "qaMinifiedAndroidTestRuntimeClasspath",
}
ORIGIN_FIELDS = {"repository", "source_sha", "source_tree", "run_id", "attempt",
                 "profile", "toolchain_sha256"}


class SeedRejected(ValueError):
    """An internal, fixed diagnostic reason; never include input values or paths."""


def require(condition, reason):
    if not condition:
        raise SeedRejected(reason)


def digest_stream(stream, target=None, maximum=MAX_FILE):
    h = hashlib.sha256()
    size = 0
    while data := stream.read(1024 * 1024):
        size += len(data)
        require(size <= maximum, "dependency seed exceeds bounded size")
        h.update(data)
        if target is not None:
            target.write(data)
    return size, h.hexdigest()


def digest_file(path, maximum=MAX_FILE):
    require(path.is_file() and not path.is_symlink(), "nonregular seed member")
    with path.open("rb") as stream:
        return digest_stream(stream, maximum=maximum)


def validate_origin(origin):
    require(isinstance(origin, dict) and set(origin) == ORIGIN_FIELDS, "invalid seed origin")
    require(re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", origin["repository"]),
            "invalid repository")
    for key in ("source_sha", "source_tree"):
        require(HEX40.fullmatch(origin[key]), "invalid source identity")
    for key in ("run_id", "attempt"):
        require(re.fullmatch(r"[1-9][0-9]{0,19}", origin[key]), "invalid run identity")
    require(origin["profile"] == PROFILE and HEX64.fullmatch(origin["toolchain_sha256"]),
            "invalid toolchain identity")


def origin(toolchain):
    require(os.environ["GITHUB_WORKFLOW"] == WORKFLOW, "outside disposable distribution pilot")
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    tree = subprocess.check_output(["git", "rev-parse", "HEAD^{tree}"], text=True).strip()
    require(sha == os.environ["GITHUB_SHA"] == os.environ["CHUNKS_SOURCE_SHA"],
            "wrong source checkout")
    result = {"repository": os.environ["GITHUB_REPOSITORY"], "source_sha": sha,
              "source_tree": tree, "run_id": os.environ["GITHUB_RUN_ID"],
              "attempt": os.environ["GITHUB_RUN_ATTEMPT"], "profile": PROFILE,
              "toolchain_sha256": digest_file(toolchain)[1]}
    validate_origin(result)
    return result


def allowed(name):
    if not isinstance(name, str) or len(name) > 1024:
        return False
    parts = name.split("/")
    if any(p in (".", "..") or not SEGMENT.fullmatch(p) for p in parts):
        return False
    if name == "dependency-witness":
        return True
    if len(parts) == 2 and parts[0] == "native-assets":
        return parts[1] in NATIVES
    if len(parts) < 3 or parts[0] != "modules-2":
        return False
    if parts[-1].endswith(".lock") or parts[-1] == "gc.properties":
        return False
    if parts[1] == "files-2.1":
        return len(parts) == 7 and GRADLE_FILE_KEY.fullmatch(parts[5]) is not None
    return bool(re.fullmatch(r"metadata-2\.[0-9]+", parts[1]))


def validate_witness(text):
    seen = set()
    for line in text.splitlines():
        match = re.fullmatch(
            r"CHUNKS_DEP_CACHE_WITNESS configuration=([A-Za-z0-9]+) artifacts=[1-9][0-9]* sha256=[a-f0-9]{64}",
            line)
        require(match is not None and match[1] in WITNESSES and match[1] not in seen,
                "invalid dependency graph witness")
        seen.add(match[1])
    require(seen == WITNESSES, "incomplete dependency graph witness")


def native_pins(path):
    values = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if "=" in line and not line.startswith("#"):
            key, value = line.split("=", 1)
            if key in NATIVES.values():
                require(key not in values and HEX64.fullmatch(value), "invalid native digest pin")
                values[key] = value
    require(set(values) == set(NATIVES.values()), "missing native digest pin")
    return values


def collect_tree(directory, *, cache_source=False):
    require(directory.is_dir() and not directory.is_symlink(), "missing seed directory")
    result = {}
    for dirpath, dirs, files in os.walk(directory, followlinks=False):
        parent = Path(dirpath)
        for name in dirs:
            require(not (parent / name).is_symlink(), "symlink directory")
        for name in files:
            path = parent / name
            relative = path.relative_to(directory).as_posix()
            require(not path.is_symlink() and path.is_file(), "nonregular dependency member")
            if cache_source and (name.endswith(".lock") or name == "gc.properties"):
                continue
            result[relative] = path
            require(len(result) <= MAX_FILES, "too many seed members")
    return result


def cache_members(modules, natives, witness, pins):
    require(modules.is_dir() and not modules.is_symlink(), "missing modules-2")
    entries = {}
    candidates = [modules / "files-2.1"] + sorted(modules.glob("metadata-2.*"))
    require(len(candidates) > 1, "missing resolution metadata")
    for folder in candidates:
        for relative, path in collect_tree(folder, cache_source=True).items():
            name = "modules-2/" + folder.name + "/" + relative
            require(allowed(name), "unexpected dependency cache path")
            entries[name] = path
    require(set(p.name for p in natives.iterdir()) == set(NATIVES), "unexpected native asset members")
    for name, key in NATIVES.items():
        path = natives / name
        size, checksum = digest_file(path)
        require(size > 0 and checksum == pins[key], "native asset pin mismatch")
        entries["native-assets/" + name] = path
    validate_witness(witness.read_text(encoding="utf-8"))
    entries["dependency-witness"] = witness
    return entries


def unique_object(items):
    result = {}
    for key, value in items:
        require(key not in result, "duplicate JSON field")
        result[key] = value
    return result


def validate_manifest(manifest, expected, pins):
    validate_origin(expected)
    require(isinstance(manifest, dict) and set(manifest) == {"schema", "origin", "files"},
            "invalid seed manifest fields")
    require(type(manifest["schema"]) is int and manifest["schema"] == 1 and
            manifest["origin"] == expected, "stale or incompatible seed")
    files = manifest["files"]
    require(isinstance(files, dict) and 0 < len(files) <= MAX_FILES, "invalid seed file inventory")
    total = 0
    for name, record in files.items():
        require(allowed(name) and isinstance(record, dict) and
                set(record) == {"size", "sha256"}, "invalid seed member")
        size, checksum = record["size"], record["sha256"]
        require(type(size) is int and 0 <= size <= MAX_FILE and
                isinstance(checksum, str) and HEX64.fullmatch(checksum), "invalid member digest")
        total += size
    require(0 < total <= MAX_TOTAL, "seed too large")
    require(any(x.startswith("modules-2/files-2.1/") for x in files) and
            any(x.startswith("modules-2/metadata-2.") for x in files) and
            "dependency-witness" in files, "incomplete seed")
    for name, key in NATIVES.items():
        row = files.get("native-assets/" + name, {})
        require(row.get("sha256") == pins[key] and row.get("size", 0) > 0,
                "missing or changed native pin")
    return files


def pack(modules, natives, witness, pins, expected, archive):
    members = cache_members(modules, natives, witness, pins)
    records = {}
    for name, path in sorted(members.items()):
        size, checksum = digest_file(path)
        records[name] = {"size": size, "sha256": checksum}
    manifest = {"schema": 1, "origin": expected, "files": records}
    validate_manifest(manifest, expected, pins)
    encoded = json.dumps(manifest, sort_keys=True, separators=(",", ":")).encode()
    require(len(encoded) <= MAX_MANIFEST, "manifest too large")
    try:
        with zipfile.ZipFile(archive, "x", compression=zipfile.ZIP_DEFLATED,
                             compresslevel=1) as output:
            output.writestr("manifest.json", encoded)
            for name, path in sorted(members.items()):
                output.write(path, name)
        size, checksum = digest_file(archive, MAX_TOTAL)
        return {"archive_sha256": checksum, "archive_bytes": size, "files": len(records),
                "seed_bytes": sum(v["size"] for v in records.values())}
    except Exception:
        # No successful output is published from this command on error.
        if archive.is_file() and not archive.is_symlink():
            archive.unlink()
        raise


def checked_archive(archive, checksum, expected, pins):
    require(isinstance(checksum, str) and HEX64.fullmatch(checksum), "missing independent archive digest")
    require(digest_file(archive, MAX_TOTAL)[1] == checksum, "archive digest mismatch")
    handle = zipfile.ZipFile(archive, "r")
    try:
        infos = handle.infolist()
        require(1 < len(infos) <= MAX_FILES + 1, "invalid archive inventory size")
        names = [item.filename for item in infos]
        require(len(set(names)) == len(names) and "manifest.json" in names, "duplicate/missing archive member")
        for info in infos:
            kind = stat.S_IFMT(info.external_attr >> 16)
            require(not info.is_dir() and kind in (0, stat.S_IFREG) and
                    not (info.flag_bits & 1) and
                    info.compress_type in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED),
                    "nonregular or unsupported archive member")
            require(info.filename == "manifest.json" or allowed(info.filename), "unexpected archive path")
        require(handle.getinfo("manifest.json").file_size <= MAX_MANIFEST, "manifest too large")
        manifest = json.loads(handle.read("manifest.json"), object_pairs_hook=unique_object)
        files = validate_manifest(manifest, expected, pins)
        require(set(names) == set(files) | {"manifest.json"}, "missing/extra archive member")
        for name, record in files.items():
            require(handle.getinfo(name).file_size == record["size"], "archive member size mismatch")
        return handle, files
    except Exception:
        handle.close()
        raise


def unpack(archive, checksum, expected, pins, output):
    handle, files = checked_archive(archive, checksum, expected, pins)
    try:
        output.mkdir(mode=0o700)  # Exclusive; never overlay previous output.
        for name, record in sorted(files.items()):
            path = output / name
            path.parent.mkdir(parents=True, exist_ok=True)
            with handle.open(name) as source, path.open("xb") as target:
                size, digest = digest_stream(source, target, maximum=record["size"])
            require(size == record["size"] and digest == record["sha256"], "member digest mismatch")
        validate_witness((output / "dependency-witness").read_text(encoding="utf-8"))
        for parent, dirs, names in os.walk(output, topdown=False):
            for name in names:
                (Path(parent) / name).chmod(0o444)
            Path(parent).chmod(0o555)
    finally:
        handle.close()


def verify(archive, checksum, expected, pins, output):
    handle, files = checked_archive(archive, checksum, expected, pins)
    handle.close()
    actual = collect_tree(output)
    require(actual.keys() == files.keys(), "seed member set changed")
    for name, path in actual.items():
        require(not (path.stat().st_mode & 0o222), "seed member writable")
        size, digest = digest_file(path)
        require(files[name] == {"size": size, "sha256": digest}, "seed member changed")
    for parent, dirs, _ in os.walk(output):
        require(not (Path(parent).stat().st_mode & 0o222), "seed directory writable")
    validate_witness((output / "dependency-witness").read_text(encoding="utf-8"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("pack", "unpack", "verify"))
    parser.add_argument("--toolchain", type=Path, required=True)
    parser.add_argument("--archive", type=Path, required=True)
    parser.add_argument("--modules", type=Path)
    parser.add_argument("--natives", type=Path)
    parser.add_argument("--witness", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    stage = "origin"
    try:
        expected = origin(args.toolchain)
        stage = "native-pins"
        pins = native_pins(Path("app/native/libtorrent4j-native.properties"))
        stage = args.command
        if args.command == "pack":
            require(all(x is not None for x in (args.modules, args.natives, args.witness)), "missing pack inputs")
            require(not args.archive.exists() and not args.archive.is_symlink(), "archive already exists")
            result = pack(args.modules, args.natives, args.witness, pins, expected, args.archive)
            stage = "publish-output"
            with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
                output.write("bundle_sha256=" + result["archive_sha256"] + "\n")
            print("CHUNKS_DEP_SEED_PACK: " + json.dumps(result, sort_keys=True))
        else:
            require(args.output is not None, "missing extraction directory")
            operation = unpack if args.command == "unpack" else verify
            operation(args.archive, os.environ["CHUNKS_SEED_SHA256"], expected, pins, args.output)
            print("CHUNKS_DEP_SEED_" + args.command.upper() + ": exact source and immutable member digests verified")
    except SeedRejected as error:
        # Only internal require() messages are admitted here; no paths or raw exception text.
        print(f"CHUNKS_DEP_SEED: rejected stage={stage} reason={str(error).replace(chr(32), chr(95))}",
              file=sys.stderr)
        return 1
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError, zipfile.BadZipFile):
        print(f"CHUNKS_DEP_SEED: rejected stage={stage} reason=invalid_input_or_io", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

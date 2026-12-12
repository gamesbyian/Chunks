"""Independent seed transport controls; no Gradle, SDK or network."""
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import stat
import tempfile
import unittest
import warnings
import zipfile

from tools.ci_dependency_seed import (
    NATIVES, PROFILE, WITNESSES, allowed, digest_file, pack, unpack, verify,
)


class DependencySeedTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.modules = self.root / "modules-2"
        self.artifact = self.modules / "files-2.1/group/module/1.0" / ("a" * 40) / "artifact.jar"
        self.artifact.parent.mkdir(parents=True)
        self.artifact.write_bytes(b"artifact")
        meta = self.modules / "metadata-2.107"
        meta.mkdir()
        (meta / "module.bin").write_bytes(b"metadata")
        (meta / "cache.lock").write_bytes(b"excluded")
        (self.modules / "gc.properties").write_bytes(b"excluded")
        self.natives = self.root / "natives"
        self.natives.mkdir()
        self.pins = {}
        for name, key in NATIVES.items():
            data = name.encode()
            (self.natives / name).write_bytes(data)
            self.pins[key] = hashlib.sha256(data).hexdigest()
        self.witness = self.root / "witness"
        self.witness.write_text("".join(
            f"CHUNKS_DEP_CACHE_WITNESS configuration={name} artifacts=1 sha256={'0'*64}\n"
            for name in sorted(WITNESSES)))
        self.origin = {"repository": "fixture/repo", "source_sha": "a"*40,
                       "source_tree": "b"*40, "run_id": "123", "attempt": "1",
                       "profile": PROFILE, "toolchain_sha256": "c"*64}
        self.archive = self.root / "seed.zip"
        self.output = self.root / "output"
        self.addCleanup(self.make_writable)

    def make_writable(self):
        if self.output.exists():
            for path in [self.output, *self.output.rglob("*")]:
                if not path.is_symlink():
                    path.chmod(0o700 if path.is_dir() else 0o600)

    def packed(self):
        return pack(self.modules, self.natives, self.witness, self.pins, self.origin,
                    self.archive)["archive_sha256"]

    def test_round_trip_and_post_build_immutability(self):
        checksum = self.packed()
        unpack(self.archive, checksum, self.origin, self.pins, self.output)
        verify(self.archive, checksum, self.origin, self.pins, self.output)
        self.assertFalse(list(self.output.rglob("*.lock")))
        self.assertFalse(list(self.output.rglob("gc.properties")))
        actual = self.output / self.artifact.relative_to(self.root)
        self.assertEqual(b"artifact", actual.read_bytes())
        self.assertFalse(actual.stat().st_mode & 0o222)
        actual.chmod(0o600)
        actual.write_bytes(b"tampered")
        actual.chmod(0o444)
        with self.assertRaises(ValueError):
            verify(self.archive, checksum, self.origin, self.pins, self.output)

    def test_independent_digest_and_exact_invalidation(self):
        checksum = self.packed()
        for key, value in (("source_sha", "d"*40), ("source_tree", "d"*40),
                           ("run_id", "124"), ("attempt", "2"),
                           ("repository", "different/repo"), ("toolchain_sha256", "d"*64)):
            with self.subTest(key=key), self.assertRaises(ValueError):
                unpack(self.archive, checksum, dict(self.origin, **{key: value}), self.pins, self.output)
        with self.assertRaises(ValueError):
            unpack(self.archive, "e"*64, self.origin, self.pins, self.output)
        self.assertFalse(self.output.exists())

    def rewrite(self, transform):
        with zipfile.ZipFile(self.archive) as seed:
            entries = [(item.filename, seed.read(item)) for item in seed.infolist()]
        self.archive.unlink()
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(self.archive, "x") as seed:
                for name, data in transform(entries):
                    seed.writestr(name, data)
        return digest_file(self.archive)[1]

    def test_no_unknown_duplicate_escaped_or_missing_members(self):
        checksum = self.packed()
        original = self.archive.read_bytes()
        for extra in ("../escape", "/absolute", "modules-2/metadata-2.107/../../escape",
                      "gradle.properties", "modules-2/metadata-2.107/cache.lock",
                      "dependency-witness"):
            with self.subTest(extra=extra):
                self.archive.write_bytes(original)
                checksum = self.rewrite(lambda entries: entries + [(extra, b"x")])
                with self.assertRaises(ValueError):
                    unpack(self.archive, checksum, self.origin, self.pins, self.output)
                self.assertFalse(self.output.exists())
        self.archive.write_bytes(original)
        checksum = self.rewrite(lambda entries: [(n, d) for n, d in entries if n != "dependency-witness"])
        with self.assertRaises(ValueError):
            unpack(self.archive, checksum, self.origin, self.pins, self.output)

    def test_reject_altered_member_even_with_new_archive_digest(self):
        self.packed()
        name = self.artifact.relative_to(self.root).as_posix()
        checksum = self.rewrite(lambda entries: [(n, b"changed!" if n == name else d) for n, d in entries])
        with self.assertRaises(ValueError):
            unpack(self.archive, checksum, self.origin, self.pins, self.output)

    def test_wrong_native_and_symlink_never_publish(self):
        name = next(iter(NATIVES))
        (self.natives / name).write_bytes(b"wrong")
        with self.assertRaises(ValueError):
            self.packed()
        (self.natives / name).write_bytes(name.encode())
        self.artifact.unlink()
        self.artifact.symlink_to(self.witness)
        with self.assertRaises(ValueError):
            self.packed()
        self.assertFalse(self.archive.exists())

    def test_archive_symlink_refused(self):
        self.packed()
        with zipfile.ZipFile(self.archive) as seed:
            entries = [(item.filename, seed.read(item)) for item in seed.infolist()]
        self.archive.unlink()
        with zipfile.ZipFile(self.archive, "x") as seed:
            for name, data in entries:
                item = zipfile.ZipInfo(name)
                item.create_system = 3
                item.external_attr = (stat.S_IFLNK | 0o777) << 16 if name == "dependency-witness" else (stat.S_IFREG | 0o600) << 16
                seed.writestr(item, data)
        with self.assertRaises(ValueError):
            unpack(self.archive, digest_file(self.archive)[1], self.origin, self.pins, self.output)

    def test_workflow_never_uses_persistent_cache_or_online_fallback(self):
        root = Path(__file__).resolve().parents[1]
        source = (root / ".github/workflows/distributed-r8-cache-pilot.yml").read_text()
        script = (root / "tools/gradle_distributed_cache_probe.sh").read_text()
        self.assertEqual(2, source.count("cache-disabled: true"))
        self.assertIn("needs: seed", source)
        self.assertIn("CHUNKS_SEED_SHA256: " + "$" + "{{ needs.seed.outputs.bundle-sha256 }}", source)
        self.assertNotIn("actions/cache@", source)
        self.assertNotIn("secrets:", source)
        self.assertNotIn("contents: write", source)
        consumer = script.split('  consume)', 1)[1]
        self.assertIn("GRADLE_RO_DEP_CACHE", consumer)
        self.assertIn("gradle --offline", consumer)
        self.assertNotIn("retry_gradle", consumer)
        self.assertIn("ci_dependency_seed verify", consumer)
        self.assertIn("CHUNKS_R8_PREBUILT_ONLY", source)

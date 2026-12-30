import hashlib
import tempfile
import unittest
from pathlib import Path

from tools.ci_dependency_seed import NATIVES, SeedRejected
from tools.ci_pinned_native_assets import fetch_assets, verify_assets


class PinnedNativeAssetTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.out = self.root / "assets"
        self.lock = self.root / "pins"
        self.data = {name: name.encode() for name in NATIVES}
        self.lock.write_text("release_tag=pinned-release\n" + "".join(
            f"{key}={hashlib.sha256(self.data[name]).hexdigest()}\n"
            for name, key in NATIVES.items()), encoding="utf-8")

    def download(self, tag, name, target):
        self.assertEqual(tag, "pinned-release")
        target.write_bytes(self.data[name])

    def test_fetch_and_independent_read_only_verify(self):
        size = fetch_assets(self.out, self.lock, self.download)
        self.assertEqual(size, sum(map(len, self.data.values())))
        self.assertEqual(verify_assets(self.out, self.lock), size)
        with self.assertRaises(SeedRejected):
            fetch_assets(self.out, self.lock, self.download)

    def test_corrupted_cached_bytes_refused(self):
        fetch_assets(self.out, self.lock, self.download)
        (self.out / next(iter(NATIVES))).write_bytes(b"corrupt")
        with self.assertRaises(SeedRejected):
            verify_assets(self.out, self.lock)

    def test_missing_and_extra_members_refused(self):
        fetch_assets(self.out, self.lock, self.download)
        name = next(iter(NATIVES))
        (self.out / name).unlink()
        with self.assertRaises(SeedRejected):
            verify_assets(self.out, self.lock)
        self.download("pinned-release", name, self.out / name)
        (self.out / "unlisted").write_bytes(b"extra")
        with self.assertRaises(SeedRejected):
            verify_assets(self.out, self.lock)

    def test_failed_or_bad_fetch_never_publishes(self):
        def failed(tag, name, target):
            self.download(tag, name, target)
            raise SeedRejected("transport failed")
        with self.assertRaises(SeedRejected):
            fetch_assets(self.out, self.lock, failed)
        self.assertFalse(self.out.exists())
        def wrong(tag, name, target):
            target.write_bytes(b"wrong")
        with self.assertRaises(SeedRejected):
            fetch_assets(self.out, self.lock, wrong)
        self.assertFalse(self.out.exists())

    def test_invalid_release_tag_refused_before_network(self):
        self.lock.write_text(self.lock.read_text() + "release_tag=other\n")
        with self.assertRaises(ValueError):
            fetch_assets(self.out, self.lock,
                         lambda *args: self.fail("network unexpectedly reached"))

    def test_duplicate_digest_pin_refused_before_network(self):
        digest = next(iter(NATIVES.values()))
        self.lock.write_text(self.lock.read_text() + f"{digest}={'0'*64}\n")
        with self.assertRaisesRegex(ValueError, "duplicate native lock key"):
            fetch_assets(self.out, self.lock,
                         lambda *args: self.fail("network unexpectedly reached"))

    def test_nonregular_member_refused(self):
        fetch_assets(self.out, self.lock, self.download)
        name = next(iter(NATIVES))
        (self.out / name).unlink()
        (self.out / name).mkdir()
        with self.assertRaises(SeedRejected):
            verify_assets(self.out, self.lock)


if __name__ == "__main__":
    unittest.main()

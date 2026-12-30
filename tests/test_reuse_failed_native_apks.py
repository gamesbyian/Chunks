import hashlib
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile, ZipInfo

from tools.reuse_failed_native_apks import (
    LIMITS, NATIVE_WORKFLOW, RejectedEvidence, complete, read_archive, select, verify_pair,
)


class FailedNativeReuseTest(unittest.TestCase):
    def setUp(self):
        self.source, self.tree, self.head = "a" * 40, "b" * 40, "c" * 40
        self.run = dict(id=12, run_attempt=1, repository={"id": 3}, head_repository={"id": 3},
                        path=NATIVE_WORKFLOW, event="pull_request", status="completed",
                        conclusion="failure", head_sha=self.head)
        self.jobs = [
            dict(run_id=12, run_attempt=1, status="completed", name="build-once",
                 conclusion="success", id=45, steps=[
                     dict(name="Compile immutable installed debug app/test APK pair once", conclusion="success"),
                     dict(name="Run actions/upload-artifact@v4", conclusion="success"),
                 ]),
            dict(run_id=12, run_attempt=1, status="completed", name="add-review-device-test (1)",
                 conclusion="failure", id=46),
        ]
        self.artifacts = [
            dict(id=i, name=name, expired=False, digest="sha256:" + "d" * 64,
                 workflow_run=dict(repository_id=3, head_repository_id=3, id=12, head_sha=self.head))
            for i, name in enumerate(("chunks-shared-debug-apks-attempt-1",
                                      "chunks-native-add-receipt-shard-1-attempt-1"), 1)
        ]
        self.commit = dict(sha=self.source, tree={"sha": self.tree},
                           parents=[{"sha": "e" * 40}, {"sha": self.head}])
        self.shard = dict(source_sha=self.source, run_id="12", run_attempt="1",
                          suite="api35-native-add-shard-1", reported_job_status="failure")
        self.pair = {"app.apk": b"app", "test.apk": b"tests",
                     "source-sha": (self.source + "\n").encode(), "source-tree": (self.tree + "\n").encode()}
        self.pair["SHA256SUMS"] = "".join(f"{hashlib.sha256(self.pair[n]).hexdigest()}  {n}\n"
                                          for n in ("app.apk", "test.apk")).encode()

    def selected(self):
        return select(self.run, self.jobs, self.artifacts, 3, 12, 1)

    def verified(self):
        archive = BytesIO()
        with ZipFile(archive, "w") as output:
            for name, data in self.pair.items():
                output.writestr(name, data)
        with TemporaryDirectory() as tmp:
            pair = Path(tmp) / "pair"
            sums = read_archive(archive, LIMITS, pair)
            return verify_pair(pair, sums, self.shard, self.commit, self.run, 12, 1, self.source,
                               "api35-native-add-shard-1")

    def test_positive_keeps_red_consumer_and_green_build_distinct(self):
        self.assertEqual((45, *self.artifacts, "1"), self.selected())
        self.assertEqual(self.tree, self.verified()[0])

    def test_refuses_wrong_run_or_missing_successful_build(self):
        for row, key, bad in (
            (self.run, "run_attempt", 2), (self.run, "conclusion", "success"),
            (self.run, "head_repository", {"id": 8}), (self.run, "path", "other.yml"),
            (self.jobs[0], "run_attempt", 2), (self.jobs[0], "conclusion", "skipped"),
            (self.jobs[0]["steps"][0], "conclusion", "skipped"), (self.jobs[1], "conclusion", "cancelled"),
            (self.artifacts[0], "expired", True), (self.artifacts[0], "digest", "unknown"),
            (self.artifacts[1]["workflow_run"], "head_sha", self.source),
        ):
            with self.subTest(key=key, bad=bad):
                saved, row[key] = row[key], bad
                with self.assertRaises(RejectedEvidence):
                    self.selected()
                row[key] = saved
        self.artifacts.append(self.artifacts[0])
        with self.assertRaises(RejectedEvidence):
            self.selected()
        with self.assertRaises(RejectedEvidence):
            complete(dict(total_count=2, jobs=[{}]), "jobs")

    def test_refuses_stale_incompatible_or_corrupt_receipts(self):
        for row, key, bad in (
            (self.commit, "parents", []), (self.shard, "source_sha", self.head),
            (self.shard, "run_attempt", "2"), (self.shard, "reported_job_status", "success"),
            (self.shard, "suite", "api35-native-add-shard-0"), (self.pair, "source-tree", b"bad"),
            (self.pair, "test.apk", b"wrong variant"),
        ):
            with self.subTest(key=key):
                saved, row[key] = row[key], bad
                with self.assertRaises(RejectedEvidence):
                    self.verified()
                row[key] = saved

    def test_refuses_unsafe_archive_members(self):
        for name, mode in (("app.apk", 0o120777), ("../app.apk", 0o100644)):
            stream = BytesIO()
            with ZipFile(stream, "w") as archive:
                entry = ZipInfo(name)
                entry.external_attr = mode << 16
                archive.writestr(entry, b"apk")
            with TemporaryDirectory() as tmp:
                staging = Path(tmp) / "pair"
                with self.assertRaises(RejectedEvidence):
                    read_archive(stream, {"app.apk": 64}, staging)
                self.assertFalse(staging.exists())

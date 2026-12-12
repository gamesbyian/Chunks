"""The JVM partition experiment cannot credit incomplete or stale evidence."""
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from tools.ci_jvm_partition import (
    PARTS, STEP, artifact_name, compare_campaign, job_measurements, origin,
)

SOURCE, TREE = "a" * 40, "b" * 40
ENV = {"GITHUB_SHA": SOURCE, "CHUNKS_SOURCE_SHA": SOURCE,
       "GITHUB_RUN_ID": "12", "GITHUB_RUN_ATTEMPT": "2"}


class CampaignTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.directory = Path(self.tmp.name)
        first, second = (hashlib.sha256(x).hexdigest() for x in (b"one", b"two"))
        cases = {first: "passed", second: "passed"}
        for part, values in (("full", cases), ("engine", {first: "passed"}),
                             ("remaining", {second: "passed"})):
            folder = self.directory / artifact_name(part, "2")
            folder.mkdir()
            (folder / "inventory.json").write_text(json.dumps({
                "schema": 1, "diagnostic_only": True,
                "origin": origin(part, ENV, SOURCE, TREE), "command_exit": 0,
                "case_count": len(values), "cases": values}))
        self.jobs = {"total_count": 3, "jobs": []}
        for i, part in enumerate(PARTS):
            self.jobs["jobs"].append({
                "name": "jvm-partition-" + part, "id": i + 1, "run_id": 12,
                "status": "completed", "conclusion": "success",
                "started_at": "2026-12-11T12:00:00Z", "completed_at": "2026-12-11T12:10:00Z",
                "steps": [{"name": STEP, "conclusion": "success",
                           "started_at": "2026-12-11T12:02:00Z", "completed_at": "2026-12-11T12:09:00Z"}],
            })

    def compare(self):
        return compare_campaign(self.directory, self.jobs, ENV, SOURCE, TREE)

    def test_measurements_are_separate_from_case_parity(self):
        result = self.compare()
        self.assertTrue(result["inventory"]["inventory_matched"])
        self.assertEqual(2, result["inventory"]["executed"])
        self.assertEqual(600, result["measurement"]["full_runner_seconds"])
        self.assertEqual(1200, result["measurement"]["partition_runner_seconds"])
        self.assertEqual(600, result["measurement"]["partition_wall_from_first_job_start_seconds"])
        self.assertFalse(result["measurement"]["queue_before_first_start_measured"])

    def test_reject_stale_or_missing_artifacts_and_wrong_checkout(self):
        with self.assertRaises(ValueError):
            compare_campaign(self.directory, self.jobs, dict(ENV, GITHUB_RUN_ATTEMPT="3"), SOURCE, TREE)
        with self.assertRaises(ValueError):
            origin("engine", ENV, "c" * 40, TREE)
        (self.directory / artifact_name("engine", "2") / "inventory.json").unlink()
        with self.assertRaises(ValueError):
            self.compare()

    def test_reject_failed_duplicate_or_partial_job_inventory(self):
        for change in ("failure", "duplicate", "missing", "step", "wrong-run"):
            payload = deepcopy(self.jobs)
            if change == "failure":
                payload["jobs"][1]["conclusion"] = "failure"
            elif change == "duplicate":
                payload["jobs"][1]["name"] = payload["jobs"][0]["name"]
            elif change == "missing":
                payload["total_count"] += 1
            elif change == "step":
                payload["jobs"][1]["steps"][0]["conclusion"] = "skipped"
            else:
                payload["jobs"][1]["run_id"] = 99
            with self.subTest(change=change), self.assertRaises(ValueError):
                job_measurements(payload, "12")

    def test_experiment_has_complementary_filters_and_keeps_normal_gate(self):
        root = Path(__file__).resolve().parents[1]
        script = (root / "tools/ci_jvm_partition.init.gradle").read_text()
        self.assertIn('task.name == "testDebugUnitTest"', script)
        self.assertIn('task.filter.includeTestsMatching("io.github.gamesbyian.chunks.engine.*")', script)
        self.assertIn('task.filter.excludeTestsMatching("io.github.gamesbyian.chunks.engine.*")', script)
        workflow = (root / ".github/workflows/jvm-partition-pilot.yml").read_text()
        self.assertIn("part: [full, engine, remaining]", workflow)
        self.assertIn("fail-fast: false", workflow)
        self.assertIn("tools/ci_jvm_two_forks.init.gradle", workflow)
        self.assertIn("needs: measure", workflow)
        self.assertIn("--require-executed --complete-class-timing", workflow)
        self.assertIn("name: chunks-jvm-diagnostics-${{ github.run_attempt }}-${{ matrix.part }}", workflow)
        self.assertIn("name: Retain advisory class timings and failure digest even on red\n        if: always()", workflow)
        self.assertIn("pattern: chunks-jvm-partition-${{ github.run_attempt }}-*", workflow)
        self.assertIn("/attempts/$GITHUB_RUN_ATTEMPT/jobs", workflow)
        self.assertNotIn("ci_jvm_partition.init.gradle",
                         (root / ".github/workflows/android-check.yml").read_text())

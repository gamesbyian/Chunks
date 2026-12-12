"""The JVM partition experiment cannot credit incomplete or stale evidence."""
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from tools.ci_jvm_partition import (
    BALANCED_PARTS, PARTS, PREP_STEP, STEP, artifact_name, balance_plan, balanced_selection, compare_campaign, job_measurements, origin,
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
                           "started_at": "2026-12-11T12:02:00Z", "completed_at": "2026-12-11T12:09:00Z"},
                          {"name": PREP_STEP, "conclusion": "success",
                           "started_at": "2026-12-11T12:00:30Z", "completed_at": "2026-12-11T12:01:45Z"}],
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
        self.assertTrue(result["measurement"]["dependency_compile_preparation_measured"])
        self.assertEqual(75, result["measurement"]["jobs"]["full"]["dependency_compile_preparation_seconds"])

    def test_reject_stale_or_missing_artifacts_and_wrong_checkout(self):
        with self.assertRaises(ValueError):
            compare_campaign(self.directory, self.jobs, dict(ENV, GITHUB_RUN_ATTEMPT="3"), SOURCE, TREE)
        with self.assertRaises(ValueError):
            origin("engine", ENV, "c" * 40, TREE)
        (self.directory / artifact_name("engine", "2") / "inventory.json").unlink()
        with self.assertRaises(ValueError):
            self.compare()

    def test_reject_failed_duplicate_or_partial_job_inventory(self):
        for change in ("failure", "duplicate", "missing", "step", "wrong-run", "prep-missing", "prep-red", "prep-overlap"):
            payload = deepcopy(self.jobs)
            if change == "failure":
                payload["jobs"][1]["conclusion"] = "failure"
            elif change == "duplicate":
                payload["jobs"][1]["name"] = payload["jobs"][0]["name"]
            elif change == "missing":
                payload["total_count"] += 1
            elif change == "step":
                payload["jobs"][1]["steps"][0]["conclusion"] = "skipped"
            elif change == "wrong-run":
                payload["jobs"][1]["run_id"] = 99
            elif change == "prep-missing":
                payload["jobs"][1]["steps"].pop()
            elif change == "prep-red":
                payload["jobs"][1]["steps"][1]["conclusion"] = "failure"
            else:
                payload["jobs"][1]["steps"][1]["completed_at"] = "2026-12-11T12:03:00Z"
            with self.subTest(change=change), self.assertRaises(ValueError):
                job_measurements(payload, "12")

    def test_experiment_has_complementary_filters_and_keeps_normal_gate(self):
        root = Path(__file__).resolve().parents[1]
        script = (root / "tools/ci_jvm_partition.init.gradle").read_text()
        self.assertIn('task.name == "testDebugUnitTest"', script)
        self.assertIn('task.filter.includeTestsMatching("io.github.gamesbyian.chunks.engine.*")', script)
        self.assertIn('task.filter.excludeTestsMatching("io.github.gamesbyian.chunks.engine.*")', script)
        workflow = (root / ".github/workflows/jvm-partition-pilot.yml").read_text()
        self.assertIn('["full","engine","remaining"]', workflow)
        self.assertIn("part: [balanced-1, balanced-2]", workflow)
        self.assertIn("balancedClasses.each { name -> task.filter.includeTestsMatching(name) }", script)
        self.assertIn("select-balanced --part", workflow)
        self.assertIn("needs: [measure, balanced]", workflow)
        self.assertEqual(2, workflow.count("name: " + PREP_STEP))
        self.assertEqual(2, workflow.count(":app:processDebugUnitTestManifest :app:compileDebugUnitTestKotlin"))
        for segment in workflow.split("      - name: " + PREP_STEP + "\n")[1:]:
            preparation, rest = segment.split("      - name: " + STEP + "\n", 1)
            execution = rest.split("      - uses: actions/upload-artifact@v4", 1)[0]
            self.assertIn("tools/retry_gradle_maven_central_429.sh", preparation)
            self.assertNotIn(":app:testDebugUnitTest", preparation)
            self.assertEqual(2, preparation.count("test ! -e app/build/test-results/testDebugUnitTest"))
            self.assertNotIn("retry_gradle", execution)
            self.assertIn(":app:testDebugUnitTest || status=$?", execution)
        self.assertIn('--mode "$MODE"', workflow)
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


class BalancePlanTests(unittest.TestCase):
    def setUp(self):
        self.expected = origin("full", ENV, SOURCE, TREE)
        self.rows = []
        cases = {}
        for i, seconds in enumerate((90, 60, 50, 10, 5, 0)):
            name = f"fixture.Class{i}"
            count = 1
            skip = 1 if i == 5 else 0
            cases[hashlib.sha256(name.encode()).hexdigest()] = "skipped" if skip else "passed"
            self.rows.append({"class": name, "cases": count, "executed": count - skip,
                              "failed": 0, "skipped": skip, "valid_durations": count,
                              "summed_case_seconds": seconds})
        self.reference = {"schema": 1, "diagnostic_only": True, "origin": self.expected,
                          "command_exit": 0, "case_count": len(cases), "cases": cases}
        self.digest = {"schema_version": 1, "source_sha": SOURCE, "run_id": "12",
                       "run_attempt": "2", "suite": "android-jvm", "reported_job_status": "success",
                       "evidence_executed": True, "phase": "none", "invalid_reports": [],
                       "junit": {"tests": 6, "executed": 5, "skipped": 1, "failed": 0},
                       "test_identity_count": 6,
                       "timing": {"class_inventory_complete": True, "class_inventory_truncated": False,
                                  "valid_case_durations": 6, "invalid_case_durations": 0,
                                  "missing_case_durations": 0, "class_inventory": self.rows}}

    def test_whole_class_balancing_is_deterministic_and_covers_every_class(self):
        plan = balance_plan(self.digest, self.reference, self.expected, 2)
        self.assertTrue(plan["diagnostic_only"])
        self.assertFalse(plan["estimated_wall_time"])
        self.assertEqual(6, plan["cases"])
        self.assertEqual(6, plan["classes"])
        parts = plan["partitions"]
        self.assertEqual(sorted(row["class"] for row in self.rows),
                         sorted(name for part in parts for name in part["classes"]))
        self.assertEqual(215000, sum(part["summed_case_ms"] for part in parts))
        self.assertLessEqual(abs(parts[0]["summed_case_ms"] - parts[1]["summed_case_ms"]), 10000)
        self.digest["timing"]["class_inventory"].reverse()
        self.assertEqual(plan, balance_plan(self.digest, self.reference, self.expected, 2))
        four = balance_plan(self.digest, self.reference, self.expected, 4)
        self.assertTrue(all(p["executed"] > 0 for p in four["partitions"]))

    def test_reject_wrong_origin_red_incomplete_duplicate_or_unusable_timings(self):
        for mode in ("source", "run", "red", "incomplete", "duplicate", "missing",
                     "bad-duration", "negative", "bad-class", "counts", "case-count"):
            digest = deepcopy(self.digest)
            rows = digest["timing"]["class_inventory"]
            if mode == "source":
                digest["source_sha"] = "c" * 40
            elif mode == "run":
                digest["run_attempt"] = "1"
            elif mode == "red":
                digest["reported_job_status"] = "failure"
            elif mode == "incomplete":
                digest["timing"]["class_inventory_complete"] = False
            elif mode == "duplicate":
                rows[1]["class"] = rows[0]["class"]
            elif mode == "missing":
                rows.pop()
            elif mode == "bad-duration":
                rows[0]["summed_case_seconds"] = float("nan")
            elif mode == "negative":
                rows[0]["summed_case_seconds"] = -1
            elif mode == "bad-class":
                rows[0]["class"] = "private/path"
            elif mode == "counts":
                rows[0]["executed"] = 0
            else:
                digest["junit"]["tests"] = 5
            with self.subTest(mode=mode), self.assertRaises(ValueError):
                balance_plan(digest, self.reference, self.expected, 2)
        for parts in (1, 5, True):
            with self.assertRaises(ValueError):
                balance_plan(self.digest, self.reference, self.expected, parts)

    def test_reject_red_or_mismatched_reference_even_with_matching_timing(self):
        ref = deepcopy(self.reference)
        ref["command_exit"] = 1
        with self.assertRaises(ValueError):
            balance_plan(self.digest, ref, self.expected, 2)
        ref = deepcopy(self.reference)
        ref["origin"]["source_tree"] = "d" * 40
        with self.assertRaises(ValueError):
            balance_plan(self.digest, ref, self.expected, 2)

    def test_balanced_selectors_are_rederived_from_same_full_reference(self):
        plan = balance_plan(self.digest, self.reference, self.expected, 2)
        first = balanced_selection(plan, self.digest, self.reference, self.expected, "balanced-1")
        second = balanced_selection(plan, self.digest, self.reference, self.expected, "balanced-2")
        self.assertFalse(set(first) & set(second))
        self.assertEqual(sorted(row["class"] for row in self.rows), sorted(first + second))
        for change in ("class", "duplicate", "origin", "part", "empty"):
            bad = deepcopy(plan)
            if change == "class":
                bad["partitions"][0]["classes"][0] = "other.Class"
            elif change == "duplicate":
                bad["partitions"][0]["classes"].append(bad["partitions"][1]["classes"][0])
            elif change == "origin":
                bad["origin"]["attempt"] = "1"
            elif change == "part":
                bad["partitions"][0]["part"] = "balanced-2"
            else:
                bad["partitions"][0]["classes"] = []
            with self.subTest(change=change), self.assertRaises(ValueError):
                balanced_selection(bad, self.digest, self.reference, self.expected, "balanced-1")
        with self.assertRaises(ValueError):
            balanced_selection(plan, self.digest, self.reference, self.expected, "engine")


class BalancedCampaignTests(CampaignTests):
    def test_balanced_compare_rejects_old_engine_partitions(self):
        with self.assertRaises(ValueError):
            compare_campaign(self.directory, self.jobs, ENV, SOURCE, TREE, "balanced")
        for old, new in zip(PARTS[1:], BALANCED_PARTS[1:]):
            folder = self.directory / artifact_name(old, "2")
            receipt = json.loads((folder / "inventory.json").read_text())
            receipt["origin"] = origin(new, ENV, SOURCE, TREE)
            (folder / "inventory.json").write_text(json.dumps(receipt))
            folder.rename(self.directory / artifact_name(new, "2"))
            job = next(job for job in self.jobs["jobs"] if job["name"] == "jvm-partition-" + old)
            job["name"] = "jvm-partition-" + new
            job["started_at"] = "2026-12-11T12:11:00Z"
            job["completed_at"] = "2026-12-11T12:21:00Z"
            job["steps"][0]["started_at"] = "2026-12-11T12:12:00Z"
            job["steps"][0]["completed_at"] = "2026-12-11T12:20:00Z"
            job["steps"][1]["started_at"] = "2026-12-11T12:11:10Z"
            job["steps"][1]["completed_at"] = "2026-12-11T12:11:50Z"
        result = compare_campaign(self.directory, self.jobs, ENV, SOURCE, TREE, "balanced")
        self.assertTrue(result["inventory"]["inventory_matched"])
        self.assertEqual("balanced", result["mode"])
        self.assertTrue(result["measurement"]["reference_precedes_partitions"])
        self.assertEqual(60, result["measurement"]["reference_to_partition_first_start_seconds"])
        self.assertEqual(1260, result["measurement"]["whole_experiment_wall_from_first_job_start_seconds"])
        with self.assertRaises(ValueError):
            compare_campaign(self.directory, self.jobs, ENV, SOURCE, TREE)

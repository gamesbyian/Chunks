"""Independent controls for the opt-in native two/three-shard experiment."""
from copy import deepcopy
from pathlib import Path
import subprocess
import unittest

from tools.ci_android_partition_pilot import (
    BASE_RUNNER, BUILD_STEP, GUEST_STEP, digest_cases, generate, jobs_for, parity,
)


class NativePartitionPilotTests(unittest.TestCase):
    def test_scratch_variant_pins_reviewed_baseline_and_retains_boundaries(self):
        raw = BASE_RUNNER.read_bytes()
        for count in (2, 3):
            source = generate(raw, count)
            self.assertIn(f"(( count == {count} && index < count ))".encode(), source)
            self.assertEqual(1, source.count(b'adb install -r -t "$dir/chunks-app.apk"'))
            self.assertEqual(1, source.count(b'--require-case "$picker_case"'))
            self.assertEqual(1, source.count(b'timeout --kill-after=5s 20s adb reboot'))
            self.assertIn(b'if (( index == 1 )); then', source)
            self.assertIn(b' -e numShards "$count" -e shardIndex "$index"', source)
            self.assertIn(b'verify_installed_apk_bytes.sh', source)
            self.assertEqual(count == 3, b"if (( index < 2 )); then" in source)
            subprocess.run(["bash", "-n"], input=source, check=True)
        self.assertEqual(raw, BASE_RUNNER.read_bytes())
        with self.assertRaises(ValueError):
            generate(raw + b"\n", 3)
        with self.assertRaises(ValueError):
            generate(raw, 4)

    def test_exact_partition_union_and_skip_identity(self):
        a, b, c = ({char * 64: status} for char, status in
                   (("a", "passed"), ("b", "skipped"), ("c", "passed")))
        self.assertEqual(3, parity([a | b, c], [a, b, c])["cases"])
        for candidate in ([a, b], [a, b, c, c], [a, {**b, **c}, b],
                          [a, {"b" * 64: "passed"}, c],
                          [a, b, {"d" * 64: "passed"}]):
            with self.subTest(candidate=candidate), self.assertRaises(ValueError):
                parity([a | b, c], candidate)

    def test_exact_attempt_receipt_rejects_stale_failed_and_duplicate_cases(self):
        row = {"id_sha256": "a" * 64, "outcome": "passed"}
        receipt = {"schema_version": 1, "source_sha": "a" * 40, "run_id": "12",
                   "run_attempt": "1", "suite": "api35-native-add-shard-0",
                   "reported_job_status": "success", "evidence_executed": True,
                   "invalid_reports": [], "test_identity_coverage_complete": True,
                   "test_identity_count": 1, "junit": {"tests": 1, "reports": 1,
                       "executed": 1, "failed": 0, "skipped": 0},
                   "test_cases": [row]}
        self.assertEqual({"a" * 64: "passed"}, digest_cases(receipt, "a" * 40, "12", "1", 0))
        for key, value in (("run_attempt", "2"), ("source_sha", "b" * 40),
                           ("reported_job_status", "failure"), ("test_cases", [row, row]),
                           ("test_identity_coverage_complete", False),
                           ("test_cases", [{**row, "outcome": "failed"}])):
            with self.subTest(key=key), self.assertRaises(ValueError):
                digest_cases({**receipt, key: value}, "a" * 40, "12", "1", 0)

    def test_live_current_attempt_requires_all_five_guests_and_one_producer(self):
        wanted = {"partition-build": BUILD_STEP}
        wanted.update({f"partition-{n}-{i}": GUEST_STEP for n in (2, 3) for i in range(n)})
        start, end = "2026-01-01T00:00:00Z", "2026-01-01T00:01:00Z"
        rows = [{"id": i + 1, "name": name, "run_id": 12, "run_attempt": 1,
                 "head_sha": "a" * 40, "runner_id": i + 1, "status": "completed",
                 "conclusion": "success", "started_at": start, "completed_at": end,
                 "steps": [{"name": step, "conclusion": "success",
                            "started_at": start, "completed_at": end}]}
                for i, (name, step) in enumerate(wanted.items())]
        data = {"total_count": len(rows), "jobs": rows}
        self.assertEqual(6, len(jobs_for(data, "12", "1", "a" * 40)))
        for mutation in ("missing", "duplicate", "stale", "red", "skipped", "wrong-head", "unallocated"):
            bad = deepcopy(data)
            if mutation == "missing": bad["jobs"].pop()
            if mutation == "duplicate": bad["jobs"].append(bad["jobs"][0])
            if mutation == "stale": bad["jobs"][0]["run_attempt"] = 2
            if mutation == "red": bad["jobs"][0]["conclusion"] = "failure"
            if mutation == "skipped": bad["jobs"][0]["steps"][0]["conclusion"] = "skipped"
            if mutation == "wrong-head": bad["jobs"][0]["head_sha"] = "b" * 40
            if mutation == "unallocated": bad["jobs"][0]["runner_id"] = 0
            bad["total_count"] = len(bad["jobs"])
            with self.subTest(mutation=mutation), self.assertRaises(ValueError):
                jobs_for(bad, "12", "1", "a" * 40)

    def test_pilot_is_separate_and_compiles_once(self):
        root = Path(__file__).resolve().parents[1]
        source = (root / ".github/workflows/android-partition-pilot.yml").read_text()
        ordinary = (root / ".github/workflows/native-add-instrumentation.yml").read_text()
        self.assertEqual(1, source.count(":app:assembleDebug :app:assembleDebugAndroidTest"))
        self.assertEqual(5, source.count("- {count:"))
        self.assertIn("fail-fast: false", source)
        self.assertIn("needs: [partition-build, partition-guest]", source)
        self.assertIn("if: github.event_name != 'pull_request' || !github.event.pull_request.draft", source)
        self.assertNotIn("ci_android_partition_pilot", ordinary)
        self.assertNotIn("contents: write", source)
        self.assertNotIn("secrets:", source)


if __name__ == "__main__":
    unittest.main()

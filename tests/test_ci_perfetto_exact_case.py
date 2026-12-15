import unittest
from pathlib import Path
from tools.ci_perfetto_exact_case import FIELDS, boot_ns, query, summarize

def row(**edits):
    data=dict.fromkeys(FIELDS,0)
    data.update(sched_start_ns=100,sched_end_ns=1000000100,app_main_threads=1,
                app_main_states=12,system_main_threads=1,system_main_states=30,
                app_running_ns=200000000,app_runnable_ns=100000000,app_max_runnable_ns=50000000)
    data.update(edits)
    return ",".join(FIELDS)+"\n"+",".join(str(data[k]) for k in FIELDS)+"\n"

class Controls(unittest.TestCase):
    def test_failed_arm_reuses_its_successful_producer_not_the_consumer_attempt(self):
        source = (Path(__file__).resolve().parents[1] / ".github/workflows/perfetto-exact-picker-pilot.yml").read_text()
        producer, consumer = source.split("\n  exact:\n", 1)
        self.assertIn("artifact-name: ${{ steps.freeze.outputs.artifact-name }}", producer)
        self.assertIn("id: freeze", producer)
        self.assertIn('artifact-name=chunks-perfetto-picker-apks-attempt-$GITHUB_RUN_ATTEMPT', producer)
        self.assertIn("name: ${{ steps.freeze.outputs.artifact-name }}", producer)
        self.assertIn("name: ${{ needs.build-picker-apks.outputs.artifact-name }}", consumer)
        self.assertNotIn("name: chunks-perfetto-picker-apks-attempt-${{ github.run_attempt }}", consumer)
        self.assertIn("name: chunks-perfetto-picker-${{ matrix.arm }}-attempt-${{ github.run_attempt }}", consumer)

    def test_guest_clock_and_fixed_query(self):
        self.assertEqual(123450000000,boot_ns(b"123.45 678.90\n"))
        for value in [b"",b"123.456 1.00",b"private",b"-1.00 2.00"]:
            with self.assertRaises(ValueError): boot_ns(value)
        self.assertIn("io.github.gamesbyian.chunks",query(1,2))
        for a,b in [(True,2),(2,1),(0,300000000001)]:
            with self.assertRaises(ValueError): query(a,b)

    def test_covered_distinct_threads(self):
        _,covered,usable=summarize(row(),100,1000000100)
        self.assertTrue(covered and usable)

    def test_missing_coverage_loss_or_ambiguous_threads(self):
        for kwargs in [dict(sched_start_ns=101),dict(loss_stats=1),
                       dict(app_main_threads=2),dict(system_main_states=0)]:
            self.assertFalse(summarize(row(**kwargs),100,1000000100)[2])

    def test_reject_inconsistent_or_malformed(self):
        for text in [row(app_running_ns=2000000000),row(app_max_runnable_ns=200000000),
                     row().replace("app_main_threads","other"),row()+row()]:
            with self.assertRaises(ValueError): summarize(text,100,1000000100)

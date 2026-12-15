import sqlite3
import unittest
from pathlib import Path
from tools.ci_perfetto_exact_case import CONFIG, FIELDS, MAX_BYTES, boot_ns, capture_config, query, summarize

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

    def test_periodic_drain_and_process_metadata_preserve_sources_and_bounds(self):
        config = capture_config()
        source_config = config[config.index("data_sources"):]
        self.assertEqual(1, source_config.count(" proc_stats_poll_ms: 500"))
        self.assertEqual(CONFIG[CONFIG.index("data_sources"):],
                         source_config.replace(" proc_stats_poll_ms: 500", ""))
        self.assertEqual(1, config.count("buffers {"))
        self.assertIn("duration_ms: 60000\n", config)
        self.assertIn("buffers { size_kb: 65536 fill_policy: RING_BUFFER }", config)
        self.assertIn("write_into_file: true\nfile_write_period_ms: 1000\n", config)
        self.assertEqual(160 * 1024 * 1024, MAX_BYTES)
        self.assertIn(f"max_file_size_bytes: {MAX_BYTES}\n", config)
        self.assertNotIn("output_path", config)
        self.assertNotIn("DISCARD", config)

    def test_streaming_overwrite_is_loss_even_when_perfetto_marks_it_informational(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.executescript("""
            CREATE TABLE stats(name, severity, value);
            CREATE TABLE sched(ts, dur);
            CREATE TABLE thread_state(utid, ts, dur, state);
            CREATE TABLE thread(utid, upid, tid, name);
            CREATE TABLE process(upid, pid, name);
            CREATE TABLE slice(track_id, ts, name);
            CREATE TABLE thread_track(id, utid);
            INSERT INTO sched VALUES(100, 1000000000);
            INSERT INTO thread VALUES(1,1,1,'app'),(2,2,2,'system');
            INSERT INTO process VALUES(1,1,'io.github.gamesbyian.chunks'),(2,2,'system_server');
            INSERT INTO thread_state VALUES(1,100,50,'Running'),(2,100,50,'Running');
        """)
        def usable():
            result = db.execute(query(100, 1000000100))
            raw = ",".join(column[0] for column in result.description) + "\n"
            raw += ",".join(map(str, result.fetchone())) + "\n"
            return summarize(raw, 100, 1000000100)[2]

        self.assertTrue(usable())
        for name, severity in (("traced_buf_chunks_overwritten", "info"),
                               ("traced_buf_bytes_overwritten", "info"),
                               ("traced_buf_chunks_discarded", "info"),
                               ("unrelated", "data_loss")):
            with self.subTest(name=name):
                db.execute("INSERT INTO stats VALUES(?,?,1)", (name, severity))
                self.assertFalse(usable())
                db.execute("UPDATE stats SET value=0")
                self.assertTrue(usable())
        # A capped file can stop early without a loss flag.
        db.execute("UPDATE sched SET dur=370000000")
        self.assertFalse(usable())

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
        for kwargs in [dict(sched_start_ns=0),dict(sched_start_ns=101),dict(loss_stats=1),
                       dict(app_main_threads=2),dict(system_main_states=0)]:
            self.assertFalse(summarize(row(**kwargs),100,1000000100)[2])

    def test_reject_inconsistent_or_malformed(self):
        for text in [row(app_running_ns=2000000000),row(app_max_runnable_ns=200000000),
                     row().replace("app_main_threads","other"),row()+row()]:
            with self.assertRaises(ValueError): summarize(text,100,1000000100)

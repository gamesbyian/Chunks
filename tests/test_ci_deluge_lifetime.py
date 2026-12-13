"""Fail-closed fixed-label controls for the disposable Deluge lifetime pilot."""
import io
import json
import os
import tempfile
from contextlib import redirect_stdout
from pathlib import Path
import unittest
from unittest.mock import patch
from xml.etree import ElementTree as ET

from tools.ci_deluge_lifetime import (ARMS, CASES, INSTALLED_CASE, exact_result, fault_frame_family, observed_origin_prefix,
                                      ordered_stages, process_observation, record_installed_snapshot,
                                      require_observed_local_fixtures, verify_installed_case,
                                      without_installed_stage_bundles)


class DelugeLifetimeTests(unittest.TestCase):
    def test_fixed_primary_secondary_exit_and_privacy(self):
        raw = (b"private fixture path and arbitrary exception text\n"
               b"Fatal Python error: Segmentation fault\n"
               b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=139\n"
               b"CHUNKS_DELUGE_PROCESS_TIME: fixture=de utc=2026-12-12T07:12:34Z\n")
        self.assertEqual({"exit_state": "exited", "exit_status": 139,
                          "exit_utc": "2026-12-12T07:12:34Z",
                          "python_segfault_marker": True}, process_observation(raw, "de"))
        self.assertIsNone(process_observation(raw, "de2")["exit_status"])
        self.assertNotIn("private", str(process_observation(raw, "de")))
        self.assertEqual("ambiguous", process_observation(raw + raw, "de")["exit_state"])
        self.assertEqual("unobserved", process_observation(b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=999", "de")["exit_state"])
        self.assertEqual("unobserved", process_observation(b"", "de")["exit_state"])
        with self.assertRaises(ValueError):
            process_observation(raw, "other")

    def test_faulting_frame_is_bounded_to_a_fixed_family(self):
        header = b"Fatal Python error: Segmentation fault\n"
        other_thread = (b"Thread 0x124 (most recent call first):\n"
                        b'  File "/usr/lib/python3/dist-packages/twisted/reactor.py", line 2 in secret\n')
        fault_thread = b"Current thread 0x456 (most recent call first):\n"
        deluge = b'  File "/usr/lib/python3/dist-packages/deluge/core/torrentmanager.py", line 3 in private\n'
        foreign = b'  File "/secret/deluge/core/data.py", line 9 in private\n'
        self.assertIsNone(fault_frame_family(fault_thread + deluge))
        self.assertEqual("unavailable", fault_frame_family(header + other_thread))
        self.assertEqual("deluge-core", fault_frame_family(header + other_thread + fault_thread + deluge))
        self.assertEqual("other", fault_frame_family(header + fault_thread + foreign + deluge))

    def test_installed_receipt_preserves_exit_and_red_instrumentation_separately(self):
        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()) as output:
            interop = Path(tmp) / "interop"
            evidence = interop / "evidence"
            evidence.mkdir(parents=True)
            (interop / "de-process.log").write_text(
                "Fatal Python error: Segmentation fault\n"
                "Current thread 0x456 (most recent call first):\n"
                '  File "/usr/lib/python3/dist-packages/deluge/core/private.py", line 3 in private\n'
                "CHUNKS_DELUGE_PROCESS: fixture=de exit_status=139\n"
            )
            with (patch.dict(os.environ, RUNNER_TEMP=tmp, GITHUB_SHA="a" * 40,
                             GITHUB_RUN_ID="21", GITHUB_RUN_ATTEMPT="2"),
                  patch("tools.ci_deluge_lifetime.subprocess.check_output",
                        side_effect=["a" * 40, "b" * 40, "2.0.3", "2.0.3", "2.0.12"]),
                  patch("tools.ci_deluge_lifetime.listeners", return_value={"primary-daemon": False})):
                record_installed_snapshot("deluge-positive", "positive", 0, "failed")
            path = evidence / "deluge-positive-process.json"
            payload = json.loads(path.read_text())
            self.assertEqual(("a" * 40, "b" * 40, "21", "2"),
                             tuple(payload[key] for key in ("source_sha", "source_tree", "run_id", "attempt")))
            self.assertEqual("installed-deluge-positive", payload["scope"])
            self.assertEqual("failed", payload["instrumentation"])
            self.assertEqual(0, payload["command_exit"])
            self.assertEqual(139, payload["processes"]["de"]["exit_status"])
            self.assertEqual("deluge-core", payload["processes"]["de"]["faulting_python_frame_family"])
            self.assertFalse(payload["processes"]["de2"]["log_available"])
            self.assertNotIn("private", path.read_text() + output.getvalue())
            with patch("tools.ci_deluge_lifetime.process_snapshot", return_value=(Path(tmp), "stale")):
                with self.assertRaises(FileExistsError):
                    record_installed_snapshot("deluge-positive", "positive", 0, "passed")
                self.assertEqual(payload, json.loads(path.read_text()))
            with self.assertRaises(ValueError):
                record_installed_snapshot("qbittorrent-deluge", "fault", 124, None)

    def test_stage_only_progress_never_counts_as_exact_case_completion(self):
        klass, method = INSTALLED_CASE.split("#")
        identity = (f"INSTRUMENTATION_STATUS: class={klass}\n"
                    f"INSTRUMENTATION_STATUS: test={method}\n"
                    "INSTRUMENTATION_STATUS: numtests=1\n")
        stage = "INSTRUMENTATION_STATUS: chunks_stage=add-dispatched-once\n"
        stage_end = "INSTRUMENTATION_STATUS_CODE: 0\n"
        start = identity + "INSTRUMENTATION_STATUS_CODE: 1\n"
        for raw in (stage + stage_end + start, start + stage,
                    start + identity + stage + stage_end,
                    start + stage + "INSTRUMENTATION_STATUS_CODE: -2\n",
                    start + stage.replace("dispatched-once", "with private/path") + stage_end):
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                without_installed_stage_bundles(raw)

        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()) as output:
            raw = Path(tmp) / "raw"
            junit = Path(tmp) / "result.xml"
            prefix = start + stage + stage_end
            raw.write_text(prefix + "INSTRUMENTATION_CODE: -1\n")
            with self.assertRaises(ValueError):
                verify_installed_case(raw, junit)
            self.assertFalse(junit.exists())
            self.assertIn("started=1 passed=0", output.getvalue())
            for code, expected in ((0, 0), (-2, 1), (-4, 1)):
                raw.write_text(prefix + identity +
                               f"INSTRUMENTATION_STATUS_CODE: {code}\nINSTRUMENTATION_CODE: -1\n")
                self.assertEqual(expected, verify_installed_case(raw, junit))
            raw.write_text((prefix + identity + stage_end + "INSTRUMENTATION_CODE: -1\n")
                           .replace(method, "anotherCase"))
            with self.assertRaises(ValueError):
                verify_installed_case(raw, junit)

    def test_exact_executed_case_and_red_preservation(self):
        case = CASES["concurrent"]
        klass, name = case.split("#")
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "TEST-case.xml"
            for outcome in (None, "skipped", "failure", "error"):
                root = ET.Element("testsuite")
                node = ET.SubElement(root, "testcase", classname=klass, name=name)
                if outcome:
                    ET.SubElement(node, outcome)
                ET.ElementTree(root).write(path)
                receipt = exact_result([path], case, 0)
                self.assertTrue(receipt["exact_inventory"])
                self.assertEqual(outcome is None, receipt["passed"])
                self.assertFalse(exact_result([path], case, 124)["passed"])
                self.assertFalse(exact_result([path], CASES["swarm"], 0)["passed"])
            self.assertFalse(exact_result([], case, 0)["passed"])

    def test_arm_order_is_fixed_and_no_replay(self):
        self.assertEqual(("concurrent",), ARMS["fresh"])
        self.assertEqual(("same-endpoint", "swarm", "apply-existing", "finish-in-order", "concurrent"),
                         ARMS["predecessors"])

    def test_original_prefix_keeps_other_clients_and_the_actual_target_last(self):
        cases = observed_origin_prefix()
        self.assertEqual(62, len(cases))
        self.assertEqual(CASES["same-endpoint"], cases[0])
        self.assertIn("RemoteSeedingInteropTest#aRealRatioStopsTheNewRTorrentJobExactlyOnce", cases[1])
        self.assertTrue(all(".ClientOperationsTest#" in case for case in cases[11:61]))
        self.assertEqual(CASES["concurrent"], cases[-1])

    def test_observed_prefix_requires_each_disposable_loopback_owner(self):
        root = Path("/tmp/chunks-original-fixture")
        env = {
            "CHUNKS_INTEROP_TRACKER": "http://127.0.0.1:16969/announce",
            "CHUNKS_INTEROP_TRANSMISSION_URL": "http://127.0.0.1:19091/transmission/rpc",
            "CHUNKS_INTEROP_QBITTORRENT_URL": "http://127.0.0.1:18080/",
            "CHUNKS_INTEROP_RTORRENT_URL": "http://127.0.0.1:18090/RPC2",
            "CHUNKS_INTEROP_TRANSMISSION_PAYLOAD_DIR": str(root / "dl/tr"),
            "CHUNKS_INTEROP_QBITTORRENT_PAYLOAD_DIR": str(root / "dl/qb"),
            "CHUNKS_INTEROP_RTORRENT_PAYLOAD_DIR": str(root / "dl/rt"),
        }
        require_observed_local_fixtures(root, env)
        for key, value in env.items():
            with self.subTest(key=key), self.assertRaises(ValueError):
                require_observed_local_fixtures(root, env | {key: value + "-unexpected"})

    def test_shared_jvm_preserves_failure_or_missing_completion(self):
        self.assertEqual(ARMS["predecessors"], ARMS["shared-jvm"])
        self.assertEqual([{"stage": "a", "outcome": "passed"}, {"stage": "b", "outcome": "interrupted"}],
                         ordered_stages("BEGIN 0\nEND 0 passed\nBEGIN 1\n", ("a", "b")))
        self.assertEqual([{"stage": "a", "outcome": "failed"}],
                         ordered_stages("BEGIN 0\nEND 0 failed\n", ("a", "b")))
        for invalid in ("BEGIN 1\n", "BEGIN 0\nEND 0 failed\nBEGIN 1\n", "BEGIN 0\nEND 0 private\n"):
            with self.assertRaises(ValueError):
                ordered_stages(invalid, ("a", "b"))

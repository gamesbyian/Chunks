"""Fail-closed fixed-label controls for the disposable Deluge lifetime pilot."""
import tempfile
from pathlib import Path
import unittest
from xml.etree import ElementTree as ET

from tools.ci_deluge_lifetime import (ARMS, CASES, exact_result, fault_frame_family, observed_origin_prefix,
                                      ordered_stages, process_observation, require_observed_local_fixtures)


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

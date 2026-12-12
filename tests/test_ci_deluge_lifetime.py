"""Fail-closed fixed-label controls for the disposable Deluge lifetime pilot."""
import tempfile
from pathlib import Path
import unittest
from xml.etree import ElementTree as ET

from tools.ci_deluge_lifetime import ARMS, CASES, exact_result, ordered_stages, process_observation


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

    def test_shared_jvm_preserves_failure_or_missing_completion(self):
        self.assertEqual(ARMS["predecessors"], ARMS["shared-jvm"])
        self.assertEqual([{"stage": "a", "outcome": "passed"}, {"stage": "b", "outcome": "interrupted"}],
                         ordered_stages("BEGIN 0\nEND 0 passed\nBEGIN 1\n", ("a", "b")))
        self.assertEqual([{"stage": "a", "outcome": "failed"}],
                         ordered_stages("BEGIN 0\nEND 0 failed\n", ("a", "b")))
        for invalid in ("BEGIN 1\n", "BEGIN 0\nEND 0 failed\nBEGIN 1\n", "BEGIN 0\nEND 0 private\n"):
            with self.assertRaises(ValueError):
                ordered_stages(invalid, ("a", "b"))

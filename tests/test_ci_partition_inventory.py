"""Offline controls for exact full-suite/partition case inventory comparison."""
from copy import deepcopy
import json
from pathlib import Path
import tempfile
import unittest
from xml.etree import ElementTree as ET

from tools.ci_partition_inventory import capture, compare, load, MAX_CASES


def origin(part="full", run="12", attempt="1", installed=False):
    return {"source_sha": "a"*40, "source_tree": "b"*40,
            "scope": "installed-debug" if installed else "jvm-debug",
            "profile": "api35-x86-64" if installed else "linux-jvm17",
            "run_id": run, "attempt": attempt, "part": part,
            "app_sha256": "c"*64 if installed else None,
            "test_sha256": "d"*64 if installed else None}


class PartitionInventoryTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.counter = 0

    def report(self, ids, skipped=()):
        self.counter += 1
        path = self.root / ("TEST-%s.xml" % self.counter)
        suite = ET.Element("testsuite")
        for i in ids:
            case = ET.SubElement(suite, "testcase", classname="fixture.Native", name="case" + str(i))
            if i in skipped:
                ET.SubElement(case, "skipped")
        ET.ElementTree(suite).write(path, encoding="utf-8")
        return path

    def inventory(self, ids, meta, skipped=()):
        return capture([self.report(ids, skipped)], meta, 0)

    def fixture(self, installed=False):
        ref = origin(installed=installed)
        a = origin("native", "13", installed=installed)
        b = origin("remaining", "13", "2", installed=installed)
        return (self.inventory(range(4408), ref, (3, 4407)),
                {"native": self.inventory(range(2204), a, (3,)),
                 "remaining": self.inventory(range(2204, 4408), b, (4407,))},
                {"reference": ref, "partitions": {"native": a, "remaining": b}})

    def test_full_inventory_beyond_summary_cap_and_exact_skip_set(self):
        reference, parts, expected = self.fixture()
        self.assertGreater(reference["case_count"], 2500)
        result = compare(reference, parts, expected)
        self.assertEqual(4408, result["cases"])
        self.assertEqual(4406, result["executed"])
        self.assertEqual(2, result["skipped"])
        self.assertTrue(result["diagnostic_only"])
        self.assertNotIn("fixture.Native", json.dumps(reference))

    def test_missing_late_case_duplicate_unexpected_and_skip_changes_rejected(self):
        reference, parts, expected = self.fixture()
        for mode in ("missing", "duplicate", "unexpected", "skip", "red", "failed"):
            with self.subTest(mode=mode):
                candidate = deepcopy(parts)
                a, b = candidate["native"], candidate["remaining"]
                key = next(iter(b["cases"]))
                if mode == "missing":
                    b["cases"].pop(key)
                elif mode == "duplicate":
                    key = next(iter(a["cases"]))
                    b["cases"][key] = a["cases"][key]
                elif mode == "unexpected":
                    b["cases"].pop(key)
                    b["cases"]["f"*64] = "passed"
                elif mode == "skip":
                    b["cases"][key] = "skipped" if b["cases"][key] == "passed" else "passed"
                elif mode == "red":
                    b["command_exit"] = 124
                else:
                    b["cases"][key] = "failed"
                b["case_count"] = len(b["cases"])
                with self.assertRaises(ValueError):
                    compare(reference, candidate, expected)

    def test_wrong_source_profile_apk_attempt_and_partition_rejected(self):
        reference, parts, expected = self.fixture(installed=True)
        self.assertTrue(compare(reference, parts, expected)["inventory_matched"])
        for field, wrong in (("source_sha", "e"*40), ("source_tree", "e"*40),
                             ("profile", "api37-x86-64"), ("app_sha256", "e"*64),
                             ("test_sha256", "e"*64), ("attempt", "1"), ("run_id", "99"),
                             ("part", "wrong")):
            with self.subTest(field=field):
                candidate = deepcopy(parts)
                candidate["remaining"]["origin"][field] = wrong
                with self.assertRaises(ValueError):
                    compare(reference, candidate, expected)
        with self.assertRaises(ValueError):
            compare(reference, {"native": parts["native"]}, expected)
        # Even mutually matching, explicitly expected metadata cannot mix APKs.
        altered = deepcopy(expected)
        altered["partitions"]["remaining"]["test_sha256"] = "e"*64
        candidate = deepcopy(parts)
        candidate["remaining"]["origin"]["test_sha256"] = "e"*64
        with self.assertRaises(ValueError):
            compare(reference, candidate, altered)

    def test_invalid_junit_and_duplicate_json_are_not_inventories(self):
        valid = self.report([1])
        duplicate = self.report([1])
        with self.assertRaises(ValueError):
            capture([valid, duplicate], origin(), 0)
        with self.assertRaises(ValueError):
            capture([], origin(), 0)
        for xml in ('<testsuite tests="2"><testcase classname="A" name="b"/></testsuite>',
                    '<testsuite><system-out><testcase classname="A" name="b"/></system-out></testsuite>',
                    '<testsuite><testcase name="b"/></testsuite>',
                    '<testsuite><testcase classname="A" name="b"><failure/><skipped/></testcase></testsuite>'):
            p = self.root / "invalid.xml"
            p.write_text(xml, encoding="utf-8")
            with self.assertRaises(ValueError):
                capture([p], origin(), 0)
        p = self.root / "duplicate.json"
        p.write_text('{"case_count": 1, "case_count": 2}', encoding="utf-8")
        with self.assertRaises(ValueError):
            load(p)

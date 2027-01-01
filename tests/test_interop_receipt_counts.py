"""The interop workflow fails when a receipt's test count differs from its table, so the table must follow the source."""

import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
WORKFLOW = ROOT / ".github/workflows/real-client-interop.yml"
SOURCES = ROOT / "app/src/test/java"


class InteropReceiptCountsTest(unittest.TestCase):
    def test_expected_counts_match_source(self):
        workflow = WORKFLOW.read_text(encoding="utf-8")
        rows = re.findall(r'\("TEST-([\w.]+)\.xml", (\d+)', workflow)
        self.assertTrue(rows)
        for name, expected in rows:
            with self.subTest(name=name):
                selected = re.findall(r"--tests '?" + re.escape(name) + r"\.(\w+)", workflow)
                source = (SOURCES / (name.replace(".", "/") + ".kt")).read_text(encoding="utf-8")
                declared = len(re.findall(r"^\s*@(?:org\.junit\.)?Test\b", source, re.MULTILINE))
                self.assertEqual(int(expected), len(set(selected)) or declared)


if __name__ == "__main__":
    unittest.main()

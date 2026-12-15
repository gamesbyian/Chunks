"""Offline tests for tools/check_docs.py."""
import importlib.util
import hashlib
import sys
from unittest import mock
from pathlib import Path
import re
from collections import Counter
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parent.parent / "tools" / "check_docs.py"
SPEC = importlib.util.spec_from_file_location("check_docs", SCRIPT)
mod = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(mod)


class DocsCheckTests(unittest.TestCase):
    def test_android_register_matches_every_issue_identity_and_cohort(self):
        audits = SCRIPT.parents[1] / "docs" / "audits"
        register = (audits / "ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md").read_text(encoding="utf-8")
        trace = (audits / "ANDROID-CLOSURE-CONTRACT-TRACE-2026-12-09.md").read_text(encoding="utf-8")
        outcomes = {}
        for row in register.splitlines():
            if not re.match(r"^\| O[0-9]{3} \|", row):
                continue
            _, key, _, state, issue, cohort, *_ = (field.strip() for field in row.split("|"))
            self.assertNotIn(key, outcomes)
            outcomes[key] = (state, issue, cohort)
        self.assertIn(f"| Total | {len(outcomes)} |", register)
        totals = Counter(state for state, _, _ in outcomes.values())
        summary = dict(re.findall(r"^\| ([IQPAMBU]) \| (\d+) \|", register, re.M))
        self.assertEqual(set("IQPAMBU"), set(summary))
        for state, count in summary.items():
            self.assertEqual(int(count), totals[state], state)
        seen = set()
        crosswalk = trace.split("## 6. Every registered outcome dispatched to an issue\n", 1)[1].split("\n## ", 1)[0]
        for row in crosswalk.splitlines():
            if not row.startswith("| [#") or not re.search(r"\bO[0-9]{3}\b", row):
                continue
            _, issue, labels, groups, _ = (field.strip() for field in row.split("|"))
            expected = set()
            for key in labels.split(", "):
                self.assertRegex(key, r"^O[0-9]{3}$")
                self.assertNotIn(key, seen)
                seen.add(key)
                self.assertEqual(issue, outcomes[key][1], key)
                expected.add(outcomes[key][2])
            self.assertEqual(expected, set(groups.split(", ")), issue)
        self.assertEqual(set(outcomes), seen)

    def test_heading_deduplication(self):
        self.assertEqual(mod.heading_ids("# Same\n## Same\n"), {"same", "same-1"})

    def test_local_path_and_anchor(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "docs").mkdir()
            (root / "README.md").write_text("[Contract](docs/spec.md#the-rule)\n")
            (root / "docs/spec.md").write_text("# The Rule\n")
            self.assertEqual(mod.verify(root, strict_anchors=True), ([], [], 1))

    def test_failing_targets(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "docs").mkdir()
            (root / "README.md").write_text("[Absent](docs/missing.md)\n[Bad anchor](docs/a.md#no)\n")
            (root / "docs/a.md").write_text("# Yes\n")
            errors, _, count = mod.verify(root, strict_anchors=True)
            self.assertEqual((len(errors), count), (2, 1))

    def test_large_entries_and_multiple_status_files_are_valid(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for path in (*mod.REQUIRED_ENTRY_POINTS, "docs/WORK-QUEUE.md", "docs/SPEC-COVERAGE.md",
                         "docs/TECHNICAL-COMPLETENESS-LEDGER.md", "app/src/main/A.kt"):
                target = root / path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text("x" * 16000, encoding="utf-8")
            evidence = b"preserved history"
            (root / mod.LEDGER_ARCHIVE).write_bytes(evidence)
            blob = hashlib.sha1(f"blob {len(evidence)}\0".encode() + evidence).hexdigest()
            with mock.patch.object(mod, "ROOT", root), mock.patch.object(mod, "LEDGER_BLOB", blob):
                self.assertEqual(mod.governance(root), [])
                # The obsolete base flag cannot require a Git diff or impose a status-file budget.
                with mock.patch.object(sys, "argv", ["check_docs.py", "--base", "old-caller"]):
                    self.assertEqual(mod.main(), 0)

    def test_archive_and_required_entry_points_fail_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive = root / mod.LEDGER_ARCHIVE
            archive.parent.mkdir(parents=True, exist_ok=True)
            archive.write_text("not the original ledger")
            failures = mod.governance(root)
            self.assertEqual(len(mod.REQUIRED_ENTRY_POINTS) + 1, len(failures))
            self.assertIn("blob identity changed", failures[-1])

    def test_fenced_examples_ignored(self):
        fence = chr(96) * 3
        src = "before\n" + fence + "\n[bad](missing.md)\n" + fence + "\nafter"
        self.assertNotIn("missing", mod.without_fenced_code(src))


if __name__ == "__main__":
    unittest.main()

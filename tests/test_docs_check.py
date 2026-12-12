"""Offline tests for tools/check_docs.py."""
import importlib.util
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
    def test_android_register_matches_every_issue_disposition_and_cohort(self):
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
        for row in trace.splitlines():
            if not row.startswith("| [#") or not re.search(r"O[0-9]{3}:", row):
                continue
            _, issue, labels, groups, _ = (field.strip() for field in row.split("|"))
            expected = set()
            for label in labels.split(", "):
                key, state = label.split(":")
                self.assertNotIn(key, seen)
                seen.add(key)
                self.assertEqual((state, issue), outcomes[key][:2], key)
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

    def test_status_budget_applies_only_to_feature_diff(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            baseline = mod.governance(root)
            self.assertEqual(baseline, mod.governance(root, ["docs/WORK-QUEUE.md", "docs/SPEC-COVERAGE.md"]))
            self.assertEqual(baseline, mod.governance(root, ["app/src/main/A.kt", "docs/WORK-QUEUE.md"]))
            errors = mod.governance(root, ["app/src/main/A.kt", "docs/WORK-QUEUE.md", "docs/SPEC-COVERAGE.md"])
            self.assertEqual(len(baseline) + 1, len(errors))
            self.assertIn("multiple status files", errors[-1])

    def test_archive_and_size_fail_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for path, limit in mod.ENTRY_LIMITS.items():
                target = root / path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(b"x" * (limit + 1))
            archive = root / mod.LEDGER_ARCHIVE
            archive.write_text("not the original ledger")
            failures = mod.governance(root)
            self.assertEqual(len(mod.ENTRY_LIMITS) + 1, len(failures))
            self.assertIn("blob identity changed", failures[-1])

    def test_fenced_examples_ignored(self):
        fence = chr(96) * 3
        src = "before\n" + fence + "\n[bad](missing.md)\n" + fence + "\nafter"
        self.assertNotIn("missing", mod.without_fenced_code(src))


if __name__ == "__main__":
    unittest.main()

"""Offline guard: every invariant control still targets exactly one place in current source."""
import tempfile
import unittest
from pathlib import Path
from subprocess import CompletedProcess
from unittest.mock import patch

from tools import invariant_controls as ic


class InvariantControlTests(unittest.TestCase):
    def test_every_control_target_exists_exactly_once_and_changes_the_file(self):
        for control in ic.load_controls():
            text = (ic.ROOT / control["file"]).read_text()
            mutated = ic.mutate(text, control)
            self.assertNotEqual(text, mutated, control["id"])
            self.assertTrue(control["tests"], control["id"])

    def test_ambiguous_or_missing_targets_are_refused(self):
        with self.assertRaises(ValueError):
            ic.mutate("a a", {"id": "x", "old": "a", "new": "b"})
        with self.assertRaises(ValueError):
            ic.mutate("a", {"id": "x", "old": "z", "new": "b"})

    def test_run_control_restores_the_file_even_when_the_runner_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            target = root / "F.kt"
            target.write_text("val x = 1\n")
            control = {"id": "c", "invariant": "i", "file": "F.kt", "old": "1", "new": "2", "tests": ["*T"]}
            verdict = ic.run_control(control, ["false"], root)
            self.assertEqual("ERROR-no-junit-witness", verdict)
            self.assertEqual("val x = 1\n", target.read_text())
            self.assertEqual("ERROR-no-junit-witness", ic.run_control(control, ["true"], root))
            self.assertEqual("val x = 1\n", target.read_text())

    def test_only_fresh_selected_cases_determine_the_outcome(self):
        scenarios = (
            ("<failure>AssertionError\n\tat app.T.matches(T.kt:8)</failure>",
             "matches", "*T.matches", 1, "KILLED"),
            ("<failure>AssertionError\n\tat app.T$matches$1.invokeSuspend(T.kt:8)</failure>",
             "matches[1]", "*T.matches", 1, "KILLED"),
            ("<failure>LinkageError\n\tat app.T.before(T.kt:4)</failure>",
             "matches", "*T.matches", 1, "ERROR-unproven-test-failure"),
            ("<failure>AssertionError\n\tat app.T.after(T.kt:14)</failure>",
             "matches", "*T.matches", 1, "ERROR-unproven-test-failure"),
            ("", "matches", "*T", 0, "SURVIVED"),
            ("<failure/>", "other", "*T.matches", 1, "ERROR-no-junit-witness"),
            ("<failure/>", "classMethod", "*T", 1, "ERROR-no-junit-witness"),
            ("<skipped/>", "matches", "*T.matches", 0, "ERROR-no-junit-witness"),
            ("", "matches", "*T.matches", 1, "ERROR-junit-exit-mismatch"),
            (None, None, "*T.matches", 1, "ERROR-no-junit-witness"),
        )
        for outcome, method, pattern, exit_code, expected in scenarios:
            with self.subTest(outcome=outcome, method=method, exit_code=exit_code):
                with tempfile.TemporaryDirectory() as tmp:
                    root = Path(tmp)
                    target = root / "F.kt"
                    target.write_text("val x = 1\n")
                    receipts = root / "app/build/test-results/testDebugUnitTest"
                    receipts.mkdir(parents=True)
                    (receipts / "TEST-stale.xml").write_text(
                        '<testsuite><testcase classname="app.T" name="matches"><failure/></testcase></testsuite>')

                    def run(*_args, **_kwargs):
                        self.assertEqual("val x = 2\n", target.read_text())
                        if method is not None:
                            (receipts / "TEST-fresh.xml").write_text(
                                f'<testsuite><testcase classname="app.T" name="{method}">'
                                f'{outcome}</testcase></testsuite>')
                        return CompletedProcess([], exit_code, "", "")

                    control = {"id": "c", "file": "F.kt", "old": "1", "new": "2", "tests": [pattern]}
                    with patch.object(ic.subprocess, "run", side_effect=run):
                        self.assertEqual(expected, ic.run_control(control, ["gradle"], root))
                    self.assertEqual("val x = 1\n", target.read_text())


if __name__ == "__main__":
    unittest.main()

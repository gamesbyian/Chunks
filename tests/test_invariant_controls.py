"""Offline catalogue integrity, advisory target inventory and fail-closed mutation execution."""
import tempfile
import unittest
from pathlib import Path
from subprocess import CompletedProcess
from unittest.mock import patch

from tools import invariant_controls as ic


class InvariantControlTests(unittest.TestCase):
    def test_catalogue_preserves_actual_controls_and_selected_tests(self):
        controls = ic.load_controls()
        self.assertTrue(controls)
        self.assertEqual(len(controls), len({control["id"] for control in controls}))
        for control in controls:
            self.assertTrue(control["old"], control["id"])
            self.assertNotEqual(control["old"], control["new"], control["id"])
            self.assertTrue(control["tests"], control["id"])

    def test_stale_anchors_report_as_unavailable_not_product_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            target = root / "F.kt"
            target.write_text("val x = 1\n")
            controls = [
                {"id": "valid", "file": "F.kt", "old": "1", "new": "2", "tests": ["*T"]},
                {"id": "stale", "file": "F.kt", "old": "old wording", "new": "new wording", "tests": ["*T"]},
                {"id": "removed", "file": "Missing.kt", "old": "a", "new": "b", "tests": ["*T"]},
            ]
            self.assertEqual([("stale", "missing or ambiguous exact target"),
                              ("removed", "missing/unreadable source")], ic.unavailable_targets(controls, root))
            with patch.object(ic, "load_controls", return_value=controls), \
                    patch.object(ic, "unavailable_targets", return_value=[("stale", "missing or ambiguous exact target")]), \
                    patch("builtins.print") as printed:
                self.assertEqual(0, ic.main(["--report-targets"]))
                self.assertEqual(1, ic.main(["--check-targets"]))
                printed.assert_any_call("Mutation catalogue: 3 controls; 1 unavailable targets; no mutations executed")
            with patch.object(ic.subprocess, "run") as run:
                self.assertEqual("ERROR-unavailable-target", ic.run_control(controls[1], ["gradle"], root))
                self.assertEqual("ERROR-unavailable-target", ic.run_control(controls[2], ["gradle"], root))
                run.assert_not_called()
            self.assertEqual("val x = 1\n", target.read_text())

    def test_unknown_selected_control_is_not_a_green_empty_run(self):
        with patch.object(ic, "load_controls", return_value=[{"id": "valid"}]), \
                patch.object(ic.subprocess, "run") as run, patch("sys.stderr"):
            with self.assertRaises(SystemExit) as exc:
                ic.main(["--run", "typo"])
            self.assertEqual(2, exc.exception.code)
            run.assert_not_called()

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

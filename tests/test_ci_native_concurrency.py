"""Contract for native research supersession without cross-PR cancellation."""
from pathlib import Path
import unittest
from tools.check_docs_dispatch_contract import event_filters

ROOT = Path(__file__).resolve().parents[1]
NAMES = (
    "native-owned-android-link.yml",
)
# Archived with the native writer research (D-A2611-04-FOUNDATIONS-20261203); they no longer run.
ARCHIVED = (
    "native-owned-writer-experiment.yml",
    "native-owned-debug-overlay-smoke.yml",
)


def group(workflow, pull_number, run_id):
    identity = str(pull_number) if pull_number is not None else str(run_id)
    return "chunks-" + workflow[:-4] + "-" + identity


def should_cancel(event_name):
    return event_name == "pull_request"


class NativeRunCancellationTests(unittest.TestCase):
    def test_archived_research_workflows_are_inactive_and_kept(self):
        for name in ARCHIVED:
            with self.subTest(name=name):
                self.assertFalse((ROOT / ".github/workflows" / name).exists())
                self.assertTrue((ROOT / "docs/archive/workflows" / name).is_file())

    def test_workflow_specific_pr_and_manual_exprs(self):
        for name in NAMES:
            with self.subTest(name=name):
                text = (ROOT / ".github/workflows" / name).read_text()
                self.assertEqual(1, text.count("\nconcurrency:\n"))
                self.assertIn(
                    "group: chunks-" + name[:-4] +
                    "-" + "$" + "{{ github.event.pull_request.number || github.run_id }}",
                    text,
                )
                self.assertIn(
                    "cancel-in-progress: " + "$" +
                    "{{ github.event_name == 'pull_request' }}", text
                )
                self.assertIn("  workflow_dispatch:", text)
                self.assertIn("  pull_request:", text)
                self.assertIn("permissions:\n  contents: read", text)

    def test_only_newer_revision_of_same_pr_is_cancellable(self):
        for name in NAMES:
            with self.subTest(name=name):
                self.assertEqual(group(name, 13, 110), group(name, 13, 111))
                self.assertNotEqual(group(name, 13, 110), group(name, 14, 111))
                self.assertNotEqual(group(name, None, 110), group(name, None, 111))
                self.assertNotEqual(group(name, None, 110), group(name, 13, 110))
                self.assertTrue(should_cancel("pull_request"))
                for e in ("workflow_dispatch", "push", "schedule", "release"):
                    self.assertFalse(should_cancel(e))

    def test_other_workflows_do_not_share_group(self):
        for i, a in enumerate(NAMES):
            for b in NAMES[i + 1:]:
                self.assertNotEqual(group(a, 13, 555), group(b, 13, 555))

    def test_docs_gate_owns_all_changes(self):
        text = (ROOT / ".github/workflows/documentation-validation.yml").read_text()
        for path in ("tests/test_ci_native_concurrency.py",) + tuple(
            ".github/workflows/" + n for n in NAMES
        ):
            for event in ("push", "pull_request"):
                self.assertIn(path, event_filters(text, event))
        self.assertIn(
            "python3 -m unittest discover -s tests -p test_ci_native_concurrency.py",
            text,
        )


    def test_lifecycle_qualifies_ready_and_manual_candidates_without_rebuilding_drafts(self):
        source = (ROOT / ".github/workflows/android-fgs-timeout-repro.yml").read_text()
        self.assertIn("types: [opened, reopened, synchronize, ready_for_review, converted_to_draft]", source)
        self.assertIn("  api35-fgs-timeout:\n"
                      "    if: github.event_name != 'pull_request' || !github.event.pull_request.draft && "
                      "contains(github.event.pull_request.body, 'CI-QUALIFICATION=full')\n",
                      source)
        self.assertIn("  workflow_dispatch:", source)
        self.assertIn("cancel-in-progress: true", source)
        self.assertIn("      - name: Compile app and instrumented tests\n"
                      "        run: bash tools/build_installed_debug_apks.sh", source)
        # The ready/manual paths still execute both independent emulator guests
        # and every existing lifecycle witness.
        self.assertEqual(2, source.count("uses: reactivecircus/android-emulator-runner@v2"))
        for witness in ("process_death_repro.sh", "installed_reused_uri_fixture.sh",
                        "fgs_timeout_repro.sh", "installed_local_space_hold.sh",
                        "reboot_repro.sh", "local_intake_journey.sh"):
            self.assertIn("bash tools/" + witness, source)


if __name__ == "__main__":
    unittest.main()

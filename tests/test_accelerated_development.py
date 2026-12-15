"""Accelerated-development routing: expensive work is explicitly selected.

PR path filters remain as eligibility rules for opt-in qualification; a
skipped job carries no evidence. Keep existing full-lane verifiers intact.
"""
from pathlib import Path
import unittest

from tools.ci_shared_debug_routes import choose as choose_native, LANES
from tools.ci_real_client_scope import choose as choose_interop

ROOT = Path(__file__).resolve().parents[1]
WF = ROOT / ".github/workflows"
MARKER = "contains(github.event.pull_request.body, 'CI-QUALIFICATION=full')"
NIGHTLY = (
    "android-check.yml", "native-add-instrumentation.yml", "minified-smoke.yml",
    "real-client-interop.yml", "installed-rtorrent-magnets.yml",
)

class DevelopmentRoutingTests(unittest.TestCase):
    def test_default_product_pr_does_not_allocate_broad_suites(self):
        for filename in NIGHTLY + ("android-runtime-compatibility.yml",
                                   "release-shrink-smoke.yml", "android-fgs-timeout-repro.yml",
                                   "installed-source-archive.yml", "mapped-resume-android.yml"):
            with self.subTest(filename=filename):
                source = (WF / filename).read_text()
                self.assertIn(MARKER, source)
                self.assertIn("workflow_dispatch:", source)
                self.assertIn("!github.event.pull_request.draft", source)
        native = (WF / "native-add-instrumentation.yml").read_text()
        self.assertIn("needs: select", native)
        interop = (WF / "real-client-interop.yml").read_text()
        self.assertIn("needs: select-interop", interop)

    def test_nightly_uses_actual_full_scope_with_disposable_magnets(self):
        for filename in NIGHTLY:
            self.assertIn("    - cron: '23 8 * * *'", (WF / filename).read_text())
        self.assertEqual((set(LANES), "scheduled-checkpoint"),
                         choose_native({}, "schedule", "native"))
        self.assertEqual("full", choose_interop("schedule", "clients", {}, "fixture/repo"))
        magnets = (WF / "installed-rtorrent-magnets.yml").read_text()
        self.assertIn("(github.event_name == 'schedule' && github.ref == 'refs/heads/main')", magnets)
        self.assertIn("(github.ref == 'refs/heads/main' && inputs.apply && github.run_attempt == 1)", magnets)
        self.assertIn("CHUNKS_DISPOSABLE: ${{ (inputs.environment == 'live') && '0' || '1' }}", magnets)

    def test_development_build_is_not_restarted_by_metadata_or_external_build(self):
        source = (WF / "development-check.yml").read_text()
        self.assertIn("types: [opened, reopened, synchronize, ready_for_review, converted_to_draft]", source)
        self.assertNotIn(", edited]", source)
        self.assertIn("'CI-DEVELOPMENT=external'", source)
        self.assertIn("github.event_name != 'pull_request' || (!github.event.pull_request.draft && !contains", source)
        self.assertIn("workflow_dispatch:", source)
        self.assertIn("'!app/src/androidTest/**'", source)

    def test_development_build_is_separate_and_focus_is_explicit(self):
        source = (WF / "development-check.yml").read_text()
        for expected in ("CI-TEST:", ":app:assembleDebug", ":app:testDebugUnitTest",
                         '--tests "$filter"', "--require-executed",
                         "tools/dex_null_check_witness.py", "tools/dex_register_budget.py",
                         "No full Foundation, native, R8 or interoperability acceptance is implied"):
            self.assertIn(expected, source)
        self.assertNotIn("connectedDebugAndroidTest", source)
        self.assertNotIn("secrets:", source)
        self.assertNotIn("contents: write", source)
        self.assertNotIn("continue-on-error:", source)

if __name__ == "__main__":
    unittest.main()

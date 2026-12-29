"""Offline guard against silently skipping Android preflight regressions.

The Android build exercises the physical APK preflight, but standalone edits
of its offline mocks now trigger the cheap documentation validation workflow.
"""
from pathlib import Path
import re
import unittest
import subprocess
import tempfile
from fnmatch import fnmatchcase
from tools.ci_shared_debug_routes import (
    LANES, choose, load_routes, matches_ordered, pr_paths, route_patterns, select_paths, union_patterns,
    require_reviewed_resume_tree,
)

ROOT = Path(__file__).resolve().parent.parent
WORKFLOW = ROOT / ".github/workflows/android-check.yml"


def shared_route_source(lane: str) -> str:
    """Model the per-job route, not the wider shared workflow admission filter."""
    paths = route_patterns(load_routes(), lane)
    return ("on:\n  pull_request:\n    branches: [main]\n    paths:\n" +
            "".join(f'      - "{pattern}"\n' for pattern in paths))


def pull_request_paths(source: str) -> set[str]:
    # Match only the path allowlist under on.pull_request, not unrelated
    # lists of checkout steps, artifacts, or workflow_dispatch entries.
    match = re.search(
        r"(?m)^  pull_request:\s*\n(?:    branches:\s*\[main\]\s*\n)?"
        r"(?:    \#[^\n]*\n)*(?:    types:\s*\[[^\]]+\]\s*\n)?    paths:\s*\n"
        r"((?:      (?:- [^\n]+|#[^\n]*)\n)+)", source
    )
    if not match:
        raise AssertionError("Android workflow has no pull_request.paths allowlist")
    return {
        line.split("-", 1)[1].strip().strip("'\"")
        for line in match.group(1).splitlines() if line.strip().startswith("- ")
    }



def dispatches_for_changed_paths(source: str, changed: tuple[str, ...]) -> bool:
    """Model the simple ordered include/exclude globs this CI lane actually uses.

    This is a bounded offline selector contract, not a full GitHub glob parser.
    Assertions also pin the exact GitHub-compatible patterns and their order.
    """
    match = re.search(
        r"(?m)^  pull_request:\s*\n(?:    branches:\s*\[main\]\s*\n)?"
        r"(?:    \#[^\n]*\n)*(?:    types:\s*\[[^\]]+\]\s*\n)?    paths:\s*\n"
        r"((?:      (?:- [^\n]+|#[^\n]*)\n)+)", source
    )
    if not match:
        return False
    patterns = [line.split("- ", 1)[1].strip().strip(chr(34) + chr(39))
                for line in match.group(1).splitlines()
                if line.strip().startswith("- ")]
    for changed_path in changed:
        selected = False
        for pattern in patterns:
            negative = pattern.startswith("!")
            if fnmatchcase(changed_path, pattern[1:] if negative else pattern):
                selected = not negative
        if selected:
            return True
    return False


class AndroidCiTriggerContract(unittest.TestCase):
    def test_pr_base_filter_does_not_hide_existing_path_selection(self):
        sample = (
            "on:\n"
            "  pull_request:\n"
            "    branches: [main]\n"
            "    paths:\n"
            "      - 'app/**'\n"
            "      - '!app/src/androidTest/**'\n"
            "  workflow_dispatch:\n"
        )
        self.assertEqual({"app/**", "!app/src/androidTest/**"},
                         pull_request_paths(sample))
        self.assertTrue(dispatches_for_changed_paths(
            sample, ("app/src/main/java/Example.kt",)))
        self.assertFalse(dispatches_for_changed_paths(
            sample, ("app/src/androidTest/java/Example.kt",)))
        with_types = sample.replace(
            "    paths:\n",
            "    types: [opened, reopened, synchronize, ready_for_review]\n    paths:\n",
        )
        self.assertEqual(pull_request_paths(sample), pull_request_paths(with_types))
        with_comment = with_types.replace(
            "    types:",
            "    # Draft iterations must not run expensive jobs.\n    types:",
        )
        self.assertEqual(pull_request_paths(sample), pull_request_paths(with_comment))
        self.assertTrue(dispatches_for_changed_paths(
            with_comment, ("app/src/main/java/Example.kt",)))
        self.assertTrue(dispatches_for_changed_paths(
            with_types, ("app/src/main/java/Example.kt",)))

    def test_preflight_tool_edits_trigger_only_cheap_docs_validation(self):
        android = pull_request_paths(WORKFLOW.read_text(encoding="utf-8"))
        docs_source = (ROOT / ".github/workflows/documentation-validation.yml"
                       ).read_text(encoding="utf-8")
        docs = pull_request_paths(docs_source)
        for path in (
            "tools/physical_android_preflight.sh",
            "tools/test_physical_android_preflight.sh",
            "tests/test_ci_trigger_contract.py",
        ):
            with self.subTest(path=path):
                self.assertIn(path, docs)
                self.assertNotIn(path, android)
        self.assertIn("bash tools/test_physical_android_preflight.sh", docs_source)
        self.assertIn(
            "python3 -m unittest discover -s tests -p test_ci_trigger_contract.py",
            docs_source,
        )

    def test_androidtest_only_does_not_duplicate_foundation_and_api35(self):
        # Github Actions applies ordered negative patterns per changed file:
        # app/** first, then the instrumentation-only exclusion.
        source = WORKFLOW.read_text(encoding="utf-8")
        broad = source.index('      - "app/**"')
        exempt = source.index('      - "!app/src/androidTest/**"')
        self.assertLess(broad, exempt)
        self.assertIn("!app/src/androidTest/**", pull_request_paths(source))
        native = shared_route_source("native")
        self.assertIn("app/src/androidTest/**", pull_request_paths(native))
        self.assertIn("app/src/main/**", pull_request_paths(native))
        # An app change alongside a test does not match the exclusion.
        self.assertIn("app/**", pull_request_paths(source))

    def test_dedicated_real_fixture_test_edits_do_not_duplicate_native_add(self):
        native = shared_route_source("native")
        own_journeys = (
            ("CombinedTwoRealServersInstrumentedTest.kt",
             ".github/workflows/installed-combined-two-servers.yml"),
            ("HttpsLocalAddJourneyInstrumentedTest.kt",
             ".github/workflows/installed-rtorrent-magnets.yml"),
            ("ProtocolClientInstalledJourneyTest.kt",
             ".github/workflows/installed-protocol-client.yml"),
            ("MainActivityRealMagnetJourney.kt",
             ".github/workflows/installed-rtorrent-magnets.yml"),
        )
        for filename, owning_workflow in own_journeys:
            changed_test = "app/src/androidTest/java/io/github/gamesbyian/chunks/" + filename
            owner = (shared_route_source("protocol") if owning_workflow.endswith("installed-protocol-client.yml")
                     else shared_route_source("combined") if owning_workflow.endswith("installed-combined-two-servers.yml")
                     else (ROOT / owning_workflow).read_text())
            with self.subTest(filename=filename):
                self.assertTrue(dispatches_for_changed_paths(owner, (changed_test,)))
                self.assertFalse(dispatches_for_changed_paths(native, (changed_test,)))
                # A test-only exclusion never disarms the native Add gate for
                # any concurrent production or normally selected test change.
                self.assertTrue(dispatches_for_changed_paths(
                    native, (changed_test, "app/src/main/java/io/github/gamesbyian/chunks/MainActivity.kt")))
                self.assertTrue(dispatches_for_changed_paths(
                    native, (changed_test, "app/src/androidTest/java/AnotherInstrumentedTest.kt")))
        docs = (ROOT / ".github/workflows/documentation-validation.yml").read_text()
        # A change to the shared caller can affect every installed lane. It
        # admits explicit full qualification; the ordinary PR marker still
        # prevents expensive jobs from allocating runners.
        for lane in LANES:
            self.assertTrue(dispatches_for_changed_paths(
                shared_route_source(lane), (".github/workflows/native-add-instrumentation.yml",)))
        self.assertTrue(dispatches_for_changed_paths(
            docs, (".github/workflows/native-add-instrumentation.yml",)))

    def test_combined_catalog_ordering_selects_real_installed_campaign(self):
        combined = shared_route_source("combined")
        for name in ("UnifiedTransferCatalog.kt", "TransferSortOrdering.kt"):
            with self.subTest(name=name):
                self.assertTrue(dispatches_for_changed_paths(combined, (
                    "app/src/main/java/io/github/gamesbyian/chunks/model/" + name,)))
        self.assertFalse(dispatches_for_changed_paths(combined, (
            "app/src/test/java/io/github/gamesbyian/chunks/model/UnifiedTransferCatalogPerformanceTest.kt",)))

    def test_shared_one_shot_compose_helper_selects_all_executing_installed_owners(self):
        # The shared lazy semantics helper drives actual installed Add,
        # Connect and removal gestures. Its owner workflow was previously
        # missing from the PR path matrix even though JVM and native Add ran.
        # Pin narrow routing rather than enabling every sharedTest edit.
        helper = "app/src/sharedTest/java/io/github/gamesbyian/chunks/LazyComposeActions.kt"
        for workflow in (
            "installed-protocol-client.yml",
            "installed-rtorrent-magnets.yml",
            "native-add-instrumentation.yml",
        ):
            with self.subTest(workflow=workflow):
                source = (shared_route_source("protocol") if workflow == "installed-protocol-client.yml"
                          else shared_route_source("native") if workflow == "native-add-instrumentation.yml"
                          else (ROOT / ".github/workflows" / workflow).read_text())
                self.assertTrue(dispatches_for_changed_paths(source, (helper,)))
        protocol = shared_route_source("protocol")
        self.assertFalse(dispatches_for_changed_paths(protocol, (
            "app/src/sharedTest/java/io/github/gamesbyian/chunks/UnrelatedFixture.kt",)),
            "The route is intentionally limited to the executed helper")
        # Dedicated 200% system-font captures test unrelated geometric
        # behavior and should not allocate another emulator for this helper.
        font = (ROOT / ".github/workflows/compose-system-font-200pct.yml").read_text()
        self.assertFalse(dispatches_for_changed_paths(font, (helper,)))

    def test_remote_real_peer_helper_is_compiled_in_its_own_installed_journey(self):
        # It has no independent Android @Test. All its actual execution is
        # through the real installed SeedhostAndroidAddUi test, and that test
        # is run with real peer sources by the dedicated magnet workflow.
        helper = (ROOT / "app/src/androidTest/java/io/github/gamesbyian/chunks/"
                  "MainActivityRealMagnetJourney.kt").read_text()
        owner = (ROOT / "app/src/androidTest/java/io/github/gamesbyian/chunks/"
                 "SeedhostAndroidAddUiInstrumentedTest.kt").read_text()
        campaign = (ROOT / ".github/workflows/installed-rtorrent-magnets.yml").read_text()
        self.assertNotIn("@Test", helper)
        self.assertIn("MainActivityRealMagnetJourney(", owner)
        self.assertIn("SeedhostAndroidAddUiInstrumentedTest", campaign)
        changed = ("app/src/androidTest/java/io/github/gamesbyian/chunks/"
                   "MainActivityRealMagnetJourney.kt",)
        self.assertTrue(dispatches_for_changed_paths(campaign, changed))

    def test_https_journey_covers_fetcher_and_local_production_caller(self):
        source = (ROOT / ".github/workflows/installed-rtorrent-magnets.yml").read_text()
        paths = pull_request_paths(source)
        for name in ("TorrentLinkImport.kt", "LocalEngineScreen.kt", "LocalEngineHolder.kt", "LocalDownloadPlaces.kt"):
            self.assertIn("app/src/main/java/io/github/gamesbyian/chunks/" + name, paths)

    def test_local_startup_and_place_owners_select_shared_downloads_proof(self):
        paths = pull_request_paths(shared_route_source("api29"))
        for name in ("LocalEngineScreen.kt", "LocalEngineHolder.kt", "LocalDownloadPlaces.kt"):
            self.assertIn("app/src/main/java/io/github/gamesbyian/chunks/" + name, paths)

    def test_peer_preparation_progress_routes_to_cheap_and_installed_owners(self):
        # A changed diagnostic must run the bounded offline parser checks,
        # while the real-source job remains the sole installed evidence owner.
        docs = (ROOT / ".github/workflows/documentation-validation.yml").read_text()
        installed = (ROOT / ".github/workflows/installed-rtorrent-magnets.yml").read_text()
        foundation = WORKFLOW.read_text()
        for path in ("tools/peer_preparation_progress.py",
                     "tests/test_peer_preparation_progress.py"):
            with self.subTest(path=path):
                self.assertTrue(dispatches_for_changed_paths(docs, (path,)))
                self.assertTrue(dispatches_for_changed_paths(installed, (path,)))
                self.assertFalse(dispatches_for_changed_paths(foundation, (path,)))
        self.assertIn("test_peer_preparation_progress.py", docs)
        self.assertIn("python3 tools/peer_preparation_progress.py", installed)

    def test_disposable_peer_numeric_diagnostic_selects_own_future_edits(self):
        source = (ROOT / ".github/workflows/installed-rtorrent-magnets.yml").read_text()
        paths = pull_request_paths(source)
        self.assertIn("tools/export_disposable_peer_numeric.py", paths)
        self.assertIn("tests/test_disposable_peer_numeric_export.py", paths)
        self.assertIn(
            "python3 -m unittest discover -s tests -p test_disposable_peer_numeric_export.py",
            source,
        )
        self.assertIn("chunks-disposable-peer-numeric-diagnosis", source)
        self.assertIn("if: github.event_name != 'push' && (failure() && env.CHUNKS_DISPOSABLE == '1')", source)

    def test_real_source_draft_skip_has_a_ready_transition(self):
        source = (ROOT / ".github/workflows/installed-rtorrent-magnets.yml").read_text()
        self.assertIn("github.event_name == 'pull_request' && !github.event.pull_request.draft", source)
        self.assertIn("types: [opened, reopened, synchronize, ready_for_review, converted_to_draft]", source)
        self.assertIn("github.ref == 'refs/heads/main' && inputs.apply && github.run_attempt == 1", source)

    def test_unknown_app_changes_still_dispatch_foundation(self):
        source = WORKFLOW.read_text(encoding="utf-8")
        allowed = pull_request_paths(source)
        self.assertIn("app/**", allowed)
        self.assertIn(".github/workflows/android-check.yml", allowed)
        docs = (ROOT / ".github/workflows/documentation-validation.yml").read_text()
        self.assertTrue(dispatches_for_changed_paths(
            docs, (".github/workflows/android-check.yml",)))

    def test_synthetic_event_dispatch_decisions(self):
        android = WORKFLOW.read_text(encoding="utf-8")
        docs = (ROOT / ".github/workflows/documentation-validation.yml"
                ).read_text(encoding="utf-8")
        api35 = shared_route_source("native")
        cases = (
            (("docs/CI-POLICY.md",), (False, True, False)),
            (("app/src/androidTest/java/ExampleInstrumentedTest.kt",),
             (False, False, True)),
            (("app/src/main/java/io/github/gamesbyian/chunks/Example.kt",),
             (True, False, True)),
            (("app/src/test/java/io/github/gamesbyian/chunks/ExampleTest.kt",),
             (True, False, False)),
            (("tools/physical_android_preflight.sh",), (False, True, False)),
            ((".github/workflows/android-check.yml",), (True, True, False)),
            (("tests/test_ci_trigger_contract.py",), (False, True, False)),
            (("app/src/androidTest/java/Test.kt", "app/src/main/java/Real.kt"),
             (True, False, True)),
            (("app/src/main/res/drawable/icon.xml",), (True, False, True)),
            (("app/build.gradle.kts",), (True, True, True)),
            (("not-a-known-path.txt",), (False, False, False)),
        )
        for changed, expected in cases:
            with self.subTest(changed=changed):
                got = tuple(dispatches_for_changed_paths(wf, changed)
                            for wf in (android, docs, api35))
                self.assertEqual(expected, got)

    def test_visual_atlas_runs_both_real_instrumentation_classes_once(self):
        # Keep the separate launcher and accessibility assertions while
        # avoiding the second Gradle/UTP/installation session.
        source = (ROOT / ".github/workflows/native-visual-atlas.yml").read_text()
        self.assertEqual(source.count(":app:connectedDebugAndroidTest"), 1)
        self.assertIn(
            "-Pandroid.testInstrumentationRunnerArguments.class="
            "io.github.gamesbyian.chunks.ChunksLauncherIconInstrumentedTest,"
            "io.github.gamesbyian.chunks.ChunksBrandHeaderInstrumentedTest",
            source,
        )
        self.assertIn("bash tools/native_atlas_capture.sh", source)
        self.assertIn("--require-executed", source)
        self.assertIn("app/build/outputs/androidTest-results/connected/**/TEST-*.xml", source)
        for name in (
            "installedApplicationExposesNativeAdaptiveVectorIcon",
            "largeAccessibilityTypeStillExposesTheWholeHeader",
            "brandAndTaglineAreOneAccessibleHeading",
        ):
            self.assertIn(name, source)
        self.assertIn("Missing or duplicated native atlas Android test method", source)

    def test_r8_reuses_warm_gradle_and_preserves_installed_case_proof(self):
        # The two invocations run in one job; a cold daemon costs an extra
        # JVM/Gradle configuration cycle after the Android emulator boots.
        # Both still execute real qaMinified APK and connected Android cases.
        workflow = (ROOT / ".github/workflows/minified-smoke.yml").read_text()
        smoke = (ROOT / "tools/minified_smoke.sh").read_text()
        self.assertIn("gradle_runtime=(--daemon)", workflow)
        self.assertIn('bash tools/retry_gradle_maven_central_429.sh "${gradle_runtime[@]}"', workflow)
        self.assertIn(
            "-Pchunks.testBuildType=qaMinified :app:assembleQaMinified :app:assembleQaMinifiedAndroidTest",
            workflow)
        self.assertIn("timeout 900 gradle --daemon --info", smoke)
        self.assertIn(":app:connectedQaMinifiedAndroidTest", smoke)
        self.assertIn("CHUNKS_R8_BUILD_SECONDS=", workflow)
        self.assertIn("CHUNKS_R8_INSTALLED_SMOKE_SECONDS=", smoke)
        self.assertIn("require_minified_smoke_digest.py", workflow)
        self.assertIn("--require-executed", workflow)
        self.assertIn("MinifiedBuildSmokeInstrumentedTest", smoke)

    def test_r8_offline_gate_tests_only_run_in_existing_docs_job(self):
        docs = (ROOT / ".github/workflows/documentation-validation.yml").read_text()
        r8 = (ROOT / ".github/workflows/minified-smoke.yml").read_text()
        docs_paths = pull_request_paths(docs)
        r8_paths = pull_request_paths(r8)
        for path in ("tests/test_ci_failure_digest.py",
                     "tests/test_minified_smoke_digest.py"):
            with self.subTest(path=path):
                self.assertIn(path, docs_paths)
                self.assertNotIn(path, r8_paths)
                self.assertTrue(dispatches_for_changed_paths(docs, (path,)))
                self.assertFalse(dispatches_for_changed_paths(r8, (path,)))
                self.assertIn(
                    "python3 -m unittest discover -s tests -p " + path.split("/")[-1],
                    docs,
                )
        # Changing anything that affects the actual R8 execution or source-
        # bound evidence remains an installed-emulator gate.
        for path in ("tools/ci_failure_digest.py",
                     "tools/require_minified_smoke_digest.py",
                     "tools/minified_smoke.sh",
                     "app/build.gradle.kts",
                     ".github/workflows/minified-smoke.yml"):
            with self.subTest(implementation=path):
                self.assertIn(path, r8_paths)
                self.assertTrue(dispatches_for_changed_paths(r8, (path,)))

    def test_disposable_rtorrent_legacy_and_modern_defer_drafts(self):
        # An entire two-engine integration probe on every speculative draft
        # edit is excessive, but ready-for-review and manual dispatch still
        # require both engines and the exact mutation/readback fixtures.
        source = (ROOT / ".github/workflows/disposable-rtorrent-probe.yml").read_text()
        self.assertIn(
            "types: [opened, reopened, synchronize, ready_for_review, converted_to_draft]",
            source,
        )
        self.assertIn("workflow_dispatch:", source)
        self.assertEqual(2, source.count(
            "if: github.event_name != 'pull_request' || !github.event.pull_request.draft"
        ))
        self.assertIn("  legacy-real-engine:", source)
        self.assertIn("  modern-real-engine:", source)
        self.assertIn("RTorrentDisposableMutationTest", source)
        self.assertIn("RTorrentDisposableFullJourneyTest", source)
        self.assertIn("RTorrentLibtorrentInteropTest", source)
        self.assertIn("cancel-in-progress: true", source)
        self.assertNotIn("continue-on-error: true", source)
        self.assertIn(".github/workflows/disposable-rtorrent-probe.yml",
                      pull_request_paths(source))

    def test_native_delete_defers_drafts_without_losing_any_probe(self):
        source = (ROOT / ".github/workflows/native-delete-boundary-research.yml").read_text()
        caller = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        self.assertIn("types: [opened, reopened, synchronize, ready_for_review, converted_to_draft]", caller)
        self.assertIn("if: github.event_name != 'pull_request' || !github.event.pull_request.draft", caller)
        job = caller[caller.index("\n  native-delete:"):]
        self.assertIn("needs: [select, build-once]", job)
        self.assertIn("needs.select.outputs.native_delete == 'true'", job)
        self.assertIn("needs.build-once.result == 'success' || needs.build-once.result == 'skipped'", job)
        self.assertIn("same_run_apks: ${{ needs.build-once.result == 'success' }}", job)
        self.assertIn("  targeted-native-probe:", source)
        self.assertIn("  targeted-android-jni-probe:\n    needs: build-native-delete-apks", source)
        self.assertIn("api: [29, 35]", source)
        self.assertIn("workflow_dispatch:", source)
        self.assertIn("workflow_call:", source)
        self.assertNotIn("  pull_request:", source)
        self.assertIn("cancel-in-progress: true", source)
        self.assertIn("NativeDeleteFlagsLinuxProbeTest", source)
        self.assertIn("tools/native_delete_android_probe.sh", source)
        self.assertIn("sha256sum --strict --check SHA256SUMS", source)
        self.assertIn("name: Compile isolated Android app and test APK\n        if: ${{ !inputs.same_run_apks }}", source)
        self.assertIn("if: inputs.same_run_apks\n        uses: ./.github/actions/reuse-installed-apks", source)
        self.assertIn("tools/parse_instrumentation_stream.py", pull_request_paths(shared_route_source("native_delete")))
        self.assertNotIn("continue-on-error: true", source)
        self.assertIn("native_delete", select_paths(load_routes(), ["tools/native_delete_android_probe.sh"]))
        self.assertIn("native_delete", select_paths(load_routes(), ["tools/parse_instrumentation_stream.py"]))
        self.assertEqual({"native_delete"}, select_paths(load_routes(), ["app/src/test/java/io/github/gamesbyian/chunks/engine/NativeDeleteFlagsLinuxProbeTest.kt"]))
        probe = (ROOT / "tools/native_delete_android_probe.sh").read_text()
        self.assertIn("getprop ro.kernel.qemu", probe)
        self.assertIn('verify_apk "$pkg"', probe)
        self.assertIn('verify_apk "$pkg.test"', probe)
        self.assertIn('--require-case "$case_name"', probe)

    def test_standalone_debug_pilot_never_borrows_the_shared_pair(self):
        path = ".github/workflows/standalone-debug-build-pilot.yml"
        source = (ROOT / path).read_text()
        self.assertEqual([path], list(pull_request_paths(source)))
        self.assertIn("workflow_dispatch:", source)
        self.assertEqual(1, source.count("if: github.event_name != 'pull_request' || !github.event.pull_request.draft"))
        self.assertEqual(2, source.count("needs: preflight"))
        self.assertIn("timeout-minutes: 5", source)
        self.assertIn("Verify exact source and standalone route controls", source)
        self.assertEqual(2, source.count("same_run_apks: false"))
        self.assertEqual(2, source.count("artifact_name: ''"))
        self.assertIn("uses: ./.github/workflows/storage-owned-mediastore-documents.yml", source)
        self.assertIn("uses: ./.github/workflows/native-delete-boundary-research.yml", source)
        self.assertNotIn("build-once", source)
        self.assertNotIn("secrets:", source)
        self.assertNotIn("write", source)
        self.assertNotIn("continue-on-error", source)
        self.assertNotIn("always()", source)
        caller = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        self.assertFalse(dispatches_for_changed_paths(caller, (path,)))
        docs = (ROOT / ".github/workflows/documentation-validation.yml").read_text()
        self.assertTrue(dispatches_for_changed_paths(docs, (path,)))
        self.assertFalse(dispatches_for_changed_paths(WORKFLOW.read_text(), (path,)))

    def test_r8_waits_for_readiness_and_atlas_is_deferred_by_default(self):
        # Preserve both real installed-device classes and R8 exact-case checks;
        # only draft event scheduling should change.
        for filename, job, obligatory in (
            ("minified-smoke.yml", "minified-smoke",
             ("require_minified_smoke_digest.py", "reactivecircus/android-emulator-runner@v2")),
            ("native-visual-atlas.yml", "android-native-atlas",
             ("native_atlas_capture.sh", "CHUNKS_NATIVE_ATLAS: all 4 required installed Android tests passed")),
        ):
            with self.subTest(filename=filename):
                source = (ROOT / ".github/workflows" / filename).read_text()
                self.assertIn(
                    "types: [opened, reopened, synchronize, ready_for_review, converted_to_draft]",
                    source,
                )
                self.assertIn("workflow_dispatch:", source)
                condition = (
                    "if: github.event_name == 'workflow_dispatch'"
                    if filename == "native-visual-atlas.yml" else
                    "if: github.event_name != 'pull_request' || !github.event.pull_request.draft"
                )
                self.assertIn(condition, source)
                self.assertIn(f"  {job}:", source)
                self.assertIn("cancel-in-progress: true", source)
                for retained in obligatory:
                    self.assertIn(retained, source)
                self.assertNotIn("continue-on-error: true", source)

    def test_foundation_selects_changes_to_its_own_workflow(self):
        # A change to JVM/build validation must not evade its own gate just
        # because app source and Gradle scripts are unchanged.
        source = (ROOT / ".github/workflows" / "android-check.yml").read_text()
        self.assertIn(".github/workflows/android-check.yml",
                      pull_request_paths(source))

    def test_foundation_and_api29_defer_drafts_but_recheck_on_ready(self):
        foundation = (ROOT / ".github/workflows/android-check.yml").read_text()
        caller = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        api29 = (ROOT / ".github/workflows/android10-downloads-instrumentation.yml").read_text()
        for source in (foundation, caller):
            self.assertIn("types: [opened, reopened, synchronize, ready_for_review, converted_to_draft]", source)
            self.assertIn("if: github.event_name != 'pull_request' || !github.event.pull_request.draft", source)
            self.assertIn("cancel-in-progress: true", source)
        self.assertIn(":app:testDebugUnitTest :app:assembleDebug", foundation)
        self.assertIn("app/**", foundation)
        self.assertIn("app/src/main/AndroidManifest.xml", pull_request_paths(shared_route_source("api29")))
        for source in (foundation, api29):
            self.assertIn("workflow_dispatch:", source)
            self.assertNotIn("continue-on-error: true", source)
        self.assertIn("workflow_call:", api29)
        self.assertNotIn("  pull_request:", api29)
        self.assertIn("  api29-downloads:", api29)
        self.assertIn("tools/android10_downloads_instrumentation.sh", api29)
        self.assertIn("uses: ./.github/workflows/android10-downloads-instrumentation.yml", caller)
        self.assertIn("needs.select.outputs.api29 == 'true'", caller)

    def test_disposable_installed_workflows_defer_draft_but_resume_on_ready(self):
        caller = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        self.assertIn("types: [opened, reopened, synchronize, ready_for_review, converted_to_draft]", caller)
        self.assertIn("if: github.event_name != 'pull_request' || !github.event.pull_request.draft", caller)
        for lane, filename, job, script in (
            ("remove", "installed-remote-delete-data.yml", "remote-delete-data",
             "tools/installed_remote_delete_data.sh"),
            ("combined", "installed-combined-two-servers.yml", "two-server-combined",
             "tools/installed_combined_two_servers.sh"),
        ):
            with self.subTest(workflow=filename):
                source = (ROOT / ".github/workflows" / filename).read_text()
                self.assertNotIn("  pull_request:", source)
                self.assertIn("workflow_call:", source)
                self.assertIn("workflow_dispatch:", source)
                self.assertIn("cancel-in-progress: true", source)
                self.assertIn(f"  {job}:", source)
                self.assertIn(script, source)
                self.assertNotIn("continue-on-error: true", source)
                self.assertIn(f"uses: ./.github/workflows/{filename}", caller)
                self.assertIn(f"needs.select.outputs.{lane} == 'true'", caller)
                self.assertIn("needs.build-once.result == 'skipped'", caller)
                self.assertIn("same_run_apks: ${{ needs.build-once.result == 'success' }}", caller)
                self.assertIn("tools/reuse_installed_apks.sh", (ROOT / ".github/actions/reuse-installed-apks/action.yml").read_text())

    def test_engine_collision_edits_trigger_real_api29_downloads_acceptance(self):
        source = shared_route_source("api29")
        allowed = pull_request_paths(source)
        for path in (
            "app/src/main/java/io/github/gamesbyian/chunks/engine/LocalTorrentEngine.kt",
            "app/src/main/java/io/github/gamesbyian/chunks/engine/LocalCheckedPayloadReservations.kt",
            "app/src/main/java/io/github/gamesbyian/chunks/engine/LocalPayloadCollisionSurvey.kt",
        ):
            with self.subTest(path=path):
                self.assertIn(path, allowed)

    def test_transactional_resume_changes_keep_both_android_runtime_tiers(self):
        api29 = shared_route_source("api29")
        api35 = shared_route_source("native")
        for filename in ("LocalResumeDatabase.kt", "LocalResumeStore.kt"):
            changed = (f"app/src/main/java/io/github/gamesbyian/chunks/engine/{filename}",)
            with self.subTest(filename=filename):
                self.assertTrue(dispatches_for_changed_paths(api29, changed))
                self.assertTrue(dispatches_for_changed_paths(api35, changed))

    def test_native_research_source_changes_but_not_markdown_only_edits(self):
        # Positive allowlist stays active for native source; the following
        # negative patterns prevent documentation-only edits wasting JNI/NDK CI.
        # native-owned-writer-experiment.yml was archived (D-A2611-04-FOUNDATIONS-20261203).
        self.assertFalse((ROOT / ".github/workflows/native-owned-writer-experiment.yml").exists())
        for name in (
            "native-owned-android-link.yml",
        ):
            with self.subTest(workflow=name):
                source = (ROOT / ".github/workflows" / name).read_text(
                    encoding="utf-8"
                )
                allowed = pull_request_paths(source)
                self.assertIn("experiments/native-owned-writer/**", allowed)
                self.assertIn("!experiments/native-owned-writer/**/*.md", allowed)
                self.assertIn("!experiments/native-owned-writer/*.md", allowed)
                self.assertIn(f".github/workflows/{name}", allowed)
                paths = [
                    line.split("-", 1)[1].strip().strip(chr(34) + chr(39))
                    for line in source.splitlines()
                    if line.startswith("      - ")
                ]
                self.assertLess(
                    paths.index("experiments/native-owned-writer/**"),
                    paths.index("!experiments/native-owned-writer/**/*.md"),
                )

    def test_yaml_comments_do_not_masquerade_as_paths(self):
        sample = ("on:\n  pull_request:\n    paths:\n"
                  "      # safety test comment\n"
                  "      - 'app/src/main/**'\n"
                  "jobs:\n")
        self.assertEqual({"app/src/main/**"}, pull_request_paths(sample))

    def test_missing_pull_request_allowlist_fails_closed(self):
        with self.assertRaisesRegex(AssertionError, "no pull_request.paths"):
            pull_request_paths("on:\n  workflow_dispatch:\n")

    def test_unrelated_lists_do_not_count_as_triggers(self):
        sample = ("on:\n  pull_request:\n    paths:\n"
                  "      - 'app/**'\n"
                  "jobs:\n  build:\n    steps:\n"
                  "      - 'tools/physical_android_preflight.sh'\n")
        self.assertNotIn("tools/physical_android_preflight.sh", pull_request_paths(sample))

    def test_preflight_checks_are_executed(self):
        source = WORKFLOW.read_text(encoding="utf-8")
        self.assertIn("bash tools/test_physical_android_preflight.sh", source)
        self.assertIn(
            "python3 -m unittest discover -s tests -p test_ci_trigger_contract.py",
            source,
        )


class SharedDebugRouteTests(unittest.TestCase):
    def setUp(self):
        self.routes = load_routes()
        self.head = "a" * 40
        self.base = "b" * 40

    def event(self, count=1):
        return {"number": 42, "pull_request": {
            "head": {"sha": self.head}, "base": {"sha": self.base}, "changed_files": count}}

    def test_union_admits_exactly_all_lane_patterns_and_witnesses(self):
        source = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        match = re.search(r"(?m)^    paths:\s*\n((?:      (?:- [^\n]+|#[^\n]*)\n)+)", source)
        self.assertIsNotNone(match)
        actual = [line.strip()[2:].strip("'\\\"") for line in match.group(1).splitlines()
                  if line.strip().startswith("- ")]
        self.assertEqual(union_patterns(self.routes), actual)
        for pattern in actual:
            witness = pattern.removeprefix("!")
            if witness.endswith("/**"):
                witness = witness[:-2] + "nested/example.kt"
            elif "*" in witness:
                witness = witness.replace("*", "Fixture")
            with self.subTest(path=witness):
                selected = select_paths(self.routes, (witness,))
                self.assertEqual(bool(selected), matches_ordered(actual, (witness,)))
                for lane in LANES:
                    self.assertEqual(lane in selected,
                        dispatches_for_changed_paths(shared_route_source(lane), (witness,)))

    def test_exact_lane_isolation_and_mixed_changes(self):
        native = "app/src/main/java/io/github/gamesbyian/chunks/MainActivity.kt"
        protocol = "app/src/androidTest/java/io/github/gamesbyian/chunks/ProtocolClientInstalledJourneyTest.kt"
        self.assertEqual({"native", "combined", "remove"}, select_paths(self.routes, [native]))
        self.assertEqual({"protocol"}, select_paths(self.routes, [protocol]))
        self.assertEqual({"native", "protocol", "combined", "remove"}, select_paths(self.routes, [native, protocol]))
        self.assertEqual({"protocol"}, select_paths(self.routes, ["tools/interop/start_local_clients.sh"]))
        self.assertEqual({"combined"}, select_paths(self.routes, ["tools/interop/disposable_snapshot_folder_listing.py"]))
        self.assertEqual(set(), select_paths(self.routes, ["docs/CI-POLICY.md"]))
        self.assertEqual(set(LANES), select_paths(self.routes, ["tools/ci_shared_debug_routes.py"]))

    def test_shared_operation_contract_routes_integration_lanes(self):
        root = "app/src/main/java/io/github/gamesbyian/chunks/"
        for path in ("rpc/ClientOperations.kt", "rpc/TorrentClient.kt"):
            with self.subTest(path=path):
                self.assertEqual({"native", "protocol", "combined", "remove", "api29"},
                                 select_paths(self.routes, [root + path]))
        self.assertEqual({"native", "api29"},
                         select_paths(self.routes, [root + "LocalTorrentClient.kt"]))

    def test_connection_preset_contract_routes_integration_lanes(self):
        self.assertEqual({"native", "protocol", "combined", "remove", "api29"},
                         select_paths(self.routes, ["app/src/main/java/io/github/gamesbyian/chunks/rpc/ClientConnectionPreset.kt"]))

    def test_native_pin_routes_all_installed_lanes_and_minified_smoke(self):
        path = "app/native/libtorrent4j-native.properties"
        self.assertEqual(set(LANES), select_paths(self.routes, [path]))
        self.assertEqual(set(), select_paths(self.routes, ["app/native/README.md"]))
        minified = (ROOT / ".github/workflows/minified-smoke.yml").read_text()
        self.assertTrue(dispatches_for_changed_paths(minified, (path,)))

    def test_api29_and_resume_reuse_only_relevant_routes(self):
        root = "app/src/main/java/io/github/gamesbyian/chunks/"
        self.assertEqual({"native", "api29"}, select_paths(self.routes, [root + "LocalDownloadPlaceFixture.kt"]))
        self.assertEqual({"native"}, select_paths(self.routes, [root + "LocalDownloadPlace/Nested.kt"]))
        self.assertEqual({"native", "api29", "resume"}, select_paths(self.routes, [root + "engine/LocalResumeStore.kt"]))
        self.assertEqual({"resume"}, select_paths(self.routes, ["tools/installed_partial_resume_death.sh"]))
        self.assertEqual({"api29"}, select_paths(self.routes, ["tools/android10_downloads_revocation.sh"]))
        caller = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        self.assertIn("if: needs.select.outputs.native == 'true' || needs.select.outputs.protocol == 'true'", caller)
        resume = (ROOT / ".github/workflows/installed-partial-resume-death.yml").read_text()
        self.assertIn("workflow_call:", resume)
        self.assertNotIn("  pull_request:", resume)
        self.assertIn("if: github.event_name == 'pull_request' && inputs.artifact_name != ''", resume)
        self.assertIn("git diff --quiet FETCH_HEAD HEAD", resume)
        self.assertIn("api: [29, 35]", resume)
        self.assertIn("sha256sum --strict --check SHA256SUMS", resume)

    def test_owned_documents_keep_both_guests_with_exact_shared_or_standalone_apks(self):
        dedicated = ("app/src/androidTest/java/io/github/gamesbyian/chunks/storage/"
                     "OwnedMediaStoreDocumentPublicationInstrumentedTest.kt")
        production = "app/src/main/java/io/github/gamesbyian/chunks/LocalLibraryCopy.kt"
        self.assertEqual({"owned_documents"}, select_paths(self.routes, [dedicated]))
        self.assertEqual({"native", "owned_documents"}, select_paths(self.routes, [production]))
        # Preserve the subsequently adopted owned-copy removal paths.
        for path in (
            "app/src/main/java/io/github/gamesbyian/chunks/storage/OwnedMediaStoreCopyRemoval.kt",
            "app/src/test/java/io/github/gamesbyian/chunks/storage/OwnedMediaStoreCopyRemovalTest.kt",
            "app/src/androidTest/java/io/github/gamesbyian/chunks/storage/OwnedMediaStoreCopyRemovalInstrumentedTest.kt",
            "app/src/main/java/io/github/gamesbyian/chunks/DownloadsPublicationHistory.kt",
        ):
            self.assertIn("owned_documents", select_paths(self.routes, [path]))
        caller = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        job = caller[caller.index("\n  owned-documents:"):]
        self.assertIn("needs: [select, build-once]", job)
        self.assertIn("needs.select.outputs.owned_documents == 'true'", job)
        self.assertIn("needs.build-once.result == 'success' || needs.build-once.result == 'skipped'", job)
        self.assertIn("same_run_apks: ${{ needs.build-once.result == 'success' }}", job)
        owner = (ROOT / ".github/workflows/storage-owned-mediastore-documents.yml").read_text()
        self.assertIn("workflow_call:", owner)
        self.assertIn("workflow_dispatch:", owner)
        self.assertNotIn("  pull_request:", owner)
        self.assertIn("api: [29, 35]", owner)
        self.assertIn("name: Compile app and instrumented tests\n        if: ${{ !inputs.same_run_apks }}", owner)
        self.assertIn("if: inputs.same_run_apks\n        uses: ./.github/actions/reuse-installed-apks", owner)
        self.assertIn("bash tools/owned_mediastore_document_probe.sh ${{ matrix.api }} && "
                      "bash tools/batch_cold_restore_probe.sh ${{ matrix.api }}", owner)

    def test_resume_preflight_checks_real_git_trees_before_allocation(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "repo"
            repo.mkdir()

            def git(*args):
                return subprocess.run(["git", *args], cwd=repo, capture_output=True,
                                      text=True, check=True, timeout=30).stdout.strip()

            git("init", "-q")
            git("config", "user.email", "fixture@example.invalid")
            git("config", "user.name", "Fixture")
            (repo / "source.txt").write_text("reviewed")
            git("add", "source.txt")
            git("commit", "-qm", "reviewed")
            head = git("rev-parse", "HEAD")
            git("remote", "add", "origin", repo.as_uri())
            event = {"pull_request": {"head": {"sha": head}}}
            require_reviewed_resume_tree({"resume"}, "pull_request", event, repo)
            # Different commits with identical trees are acceptable, just as
            # the consumer's existing git diff --quiet permits.
            git("commit", "--allow-empty", "-qm", "same tree")
            require_reviewed_resume_tree({"native", "resume"}, "pull_request", event, repo)
            (repo / "source.txt").write_text("unreviewed")
            git("add", "source.txt")
            git("commit", "-qm", "different tree")
            with self.assertRaisesRegex(ValueError, "reconcile before allocation"):
                require_reviewed_resume_tree({"native", "resume"}, "pull_request", event, repo)
            # These routes never had the strict resume-specific source gate.
            require_reviewed_resume_tree({"native"}, "pull_request", {}, repo)
            require_reviewed_resume_tree({"resume"}, "workflow_dispatch", {}, repo)
            with self.assertRaisesRegex(ValueError, "reconcile before allocation"):
                require_reviewed_resume_tree({"resume"}, "pull_request", {}, repo)

    def test_resume_source_gate_runs_before_publishing_routes_and_remains_in_consumers(self):
        source = (ROOT / "tools/ci_shared_debug_routes.py").read_text()
        main = source[source.index("def main():"):]
        self.assertLess(main.index("require_reviewed_resume_tree(selected, event_name, event)"),
                        main.index('with open(os.environ["GITHUB_OUTPUT"]'))
        consumer = (ROOT / ".github/workflows/installed-partial-resume-death.yml").read_text()
        self.assertEqual(2, consumer.count("git diff --quiet FETCH_HEAD HEAD"))
        self.assertIn("sha256sum --strict --check SHA256SUMS", consumer)

    def test_complete_rename_and_pagination(self):
        event = self.event(101)
        paths = [{"filename": f"docs/{i}.md"} for i in range(100)]
        old = "app/src/main/java/io/github/gamesbyian/chunks/MainActivity.kt"
        paths.append({"filename": "docs/moved.kt", "previous_filename": old})
        def fetch(path):
            if path.endswith("page=1"):
                return paths[:100]
            if path.endswith("page=2"):
                return paths[100:]
            return event["pull_request"]
        self.assertIn(old, pr_paths("fixture/repo", event, fetch))
        self.assertEqual(({"native", "combined", "remove"}, "exact-pr-files"),
                         choose(self.routes, "pull_request", "", event, "fixture/repo", fetch))

    def test_incomplete_or_changed_metadata_selects_all(self):
        event = self.event()
        for payload in ([], [{"filename": "docs/readme.md"}, {"filename": "docs/extra.md"}]):
            def fetch(path):
                return payload if "/files?" in path else event["pull_request"]
            self.assertEqual(set(LANES),
                             choose(self.routes, "pull_request", "", event, "fixture/repo", fetch)[0])
        changed = self.event()
        changed["pull_request"]["head"]["sha"] = "c" * 40
        self.assertEqual(set(LANES),
                         choose(self.routes, "pull_request", "", event, "fixture/repo",
                                lambda _: changed["pull_request"])[0])

    def test_assembled_scope_is_opt_in_and_additive(self):
        root = "app/src/main/java/io/github/gamesbyian/chunks/"
        marker = "CI-INTEGRATION-SCOPE: assembled"
        for path, ordinary in (
            (root + "LocalDetailsOperations.kt", {"native"}),
            (root + "LocalDownloadPlaceFixture.kt", {"native", "api29"}),
            (root + "engine/LocalResumeStore.kt", {"native", "api29", "resume"}),
            ("tools/interop/start_local_clients.sh", {"protocol"}),
            (root + "LocalCrossSeedComparison.kt", {"cross_seed"}),
            ("tools/installed_cross_seed.sh", {"native", "cross_seed"}),
        ):
            with self.subTest(path=path):
                event = self.event()
                def fetch(endpoint):
                    return [{"filename": path}] if "/files?" in endpoint else event["pull_request"]
                self.assertEqual(ordinary,
                                 choose(self.routes, "pull_request", "", event, "fixture/repo", fetch)[0])
                event["pull_request"]["body"] = "Reviewed integration profile\n" + marker + "\n"
                got, reason = choose(self.routes, "pull_request", "", event, "fixture/repo", fetch)
                self.assertEqual(ordinary | {"native", "api29", "combined", "remove"}, got)
                expected_reason = "assembled-integration-pr-files"
                if ordinary == {"cross_seed"}:
                    expected_reason += "-with-exact-cross-seed"
                self.assertEqual(expected_reason, reason)

    def test_assembled_scope_requires_stable_unambiguous_metadata(self):
        marker = "CI-INTEGRATION-SCOPE: assembled"
        path = "app/src/main/java/io/github/gamesbyian/chunks/LocalDetailsOperations.kt"
        for body in (marker + "\n" + marker, "CI-INTEGRATION-SCOPE: unknown",
                     "  " + marker, marker + " "):
            event = self.event()
            event["pull_request"]["body"] = body
            def fetch(endpoint):
                return [{"filename": path}] if "/files?" in endpoint else event["pull_request"]
            with self.subTest(body=body):
                self.assertEqual((set(LANES), "conservative-ambiguous-integration-scope"),
                                 choose(self.routes, "pull_request", "", event, "fixture/repo", fetch))
        # Scope changes before or during the paginated diff cannot narrow
        # selection; an unrelated edit to the body is immaterial.
        for before, after in ((None, marker), (marker, None), (marker, marker + "\nordinary note")):
            event = self.event()
            event["pull_request"]["body"] = before
            live = {**event["pull_request"], "body": after}
            def fetch(endpoint):
                return [{"filename": path}] if "/files?" in endpoint else live
            selected, reason = choose(self.routes, "pull_request", "", event, "fixture/repo", fetch)
            if before == marker and after == marker + "\nordinary note":
                self.assertEqual({"native", "combined", "remove", "api29"}, selected)
            else:
                self.assertEqual((set(LANES), "conservative-ambiguous-integration-scope"), (selected, reason))
        event = self.event()
        event["pull_request"]["body"] = marker
        calls = 0
        def changed_during_pages(endpoint):
            nonlocal calls
            if "/files?" in endpoint:
                return [{"filename": path}]
            calls += 1
            return event["pull_request"] if calls == 1 else {**event["pull_request"], "body": None}
        self.assertEqual((set(LANES), "conservative-ambiguous-integration-scope"),
                         choose(self.routes, "pull_request", "", event, "fixture/repo", changed_during_pages))

    def test_uncertain_marker_preserves_verified_cross_seed_witnesses(self):
        marker = "CI-INTEGRATION-SCOPE: assembled"
        for path, suffix in (
            ("tools/installed_cross_seed.sh", ""),
            ("app/src/main/java/io/github/gamesbyian/chunks/LocalCrossSeedComparison.kt", "-with-exact-cross-seed"),
        ):
            for original, current in ((marker + " ", marker + " "), (marker, None)):
                with self.subTest(path=path, original=original, current=current):
                    event = self.event()
                    event["pull_request"]["body"] = original
                    live = {**event["pull_request"], "body": current}

                    def fetch(endpoint):
                        return [{"filename": path}] if "/files?" in endpoint else live

                    self.assertEqual((set(LANES) | {"cross_seed"},
                                      "conservative-ambiguous-integration-scope" + suffix),
                                     choose(self.routes, "pull_request", "", event, "fixture/repo", fetch))
                    self.assertEqual({path}, pr_paths("fixture/repo", event, fetch))

    def test_manual_scope(self):
        for scope, expected in (("native", {"native"}), ("protocol", {"protocol"}),
                                ("both", {"native", "protocol"}), ("combined", {"combined"}),
                                ("remove", {"remove"}), ("api29", {"api29"}), ("resume", {"resume"}), ("all", set(LANES))):
            self.assertEqual((expected, "manual"), choose(self.routes, "workflow_dispatch", scope))
        with self.assertRaises(ValueError):
            choose(self.routes, "workflow_dispatch", "unknown")

    def test_specialist_selection_requires_an_exclusively_owned_pr_diff(self):
        root = "app/src/main/java/io/github/gamesbyian/chunks/"
        cross_seed = root + "LocalCrossSeedComparison.kt"
        shared = root + "LocalDetailsOperations.kt"
        for record, expected in (
            ({"filename": cross_seed}, {"cross_seed"}),
            ({"filename": cross_seed, "previous_filename": shared}, {"native"}),
            ({"filename": shared}, {"native"}),
        ):
            event = self.event()
            def fetch(path):
                return [record] if "/files?" in path else event["pull_request"]
            self.assertEqual(expected, choose(self.routes, "pull_request", "", event, "fixture/repo", fetch)[0])
        self.assertEqual(({"cross_seed"}, "manual"), choose(self.routes, "workflow_dispatch", "cross-seed"))
        event = self.event()
        event["pull_request"]["changed_files"] = 2
        shared_jvm = "app/src/test/java/io/github/gamesbyian/chunks/engine/LocalMetainfoReviewTest.kt"
        def mixed_fetch(path):
            return [{"filename": cross_seed}, {"filename": shared_jvm}] if "/files?" in path else event["pull_request"]
        self.assertEqual({"native"}, choose(self.routes, "pull_request", "", event, "fixture/repo", mixed_fetch)[0])
        event = self.event()
        def harness_fetch(path):
            return [{"filename": "tools/installed_cross_seed.sh"}] if "/files?" in path else event["pull_request"]
        self.assertEqual(({"native", "cross_seed"}, "cross-seed-harness-validation"),
                         choose(self.routes, "pull_request", "", event, "fixture/repo", harness_fetch))
        event = self.event(2)
        def mixed_harness_fetch(path):
            return [{"filename": "tools/installed_cross_seed.sh"}, {"filename": shared}] if "/files?" in path else event["pull_request"]
        self.assertEqual(({"native", "cross_seed"}, "cross-seed-harness-validation"),
                         choose(self.routes, "pull_request", "", event, "fixture/repo", mixed_harness_fetch))
        caller = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        self.assertIn("needs.select.outputs.cross_seed_focused == 'true' && 'installed-cross-seed' || 'installed-cross-seed-pilot'", caller)
        docs = (ROOT / ".github/workflows/documentation-validation.yml").read_text()
        self.assertIn(cross_seed, docs.split("  pull_request:", 1)[1].split("\n  workflow_dispatch:", 1)[0])


if __name__ == "__main__":
    unittest.main()

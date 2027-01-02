"""Static routing regression controls for every GitHub Actions workflow.

Protect cheap policy changes without suppressing production or security tests.
Event filters are eligibility signals, not exact-head acceptance receipts.
"""
from pathlib import Path
import re
import unittest

from test_ci_trigger_contract import dispatches_for_changed_paths, pull_request_paths, shared_route_source
from tools.check_docs_dispatch_contract import event_filters
from tools.ci_workflow_inventory import block, event_block, collect

ROOT = Path(__file__).resolve().parents[1]
WORKFLOWS = ROOT / ".github" / "workflows"
APP_TEST_ROOT = "app/src/androidTest/java/io/github/gamesbyian/chunks/"
DEDICATED = {
    "snapshots/RemoteSnapshotRestoreInstalledTest.kt": "installed-combined-two-servers.yml",
    "snapshots/RemoteSnapshotSelectedPlaceInstalledTest.kt": "installed-combined-two-servers.yml",
    "SystemFontScaleComposeInstrumentedTest.kt": "compose-system-font-200pct.yml",
    "ExperimentalTypefaceNativeInstrumentedTest.kt": "experimental-font-android-render.yml",
    "AndroidNativeLowStorageRecoveryInstrumentedTest.kt": "android-native-low-storage-repro.yml",
    "LocalSpaceHoldServiceInstrumentedTest.kt": "android-fgs-timeout-repro.yml",
    "SourceTorrentArchiveInstrumentedTest.kt": "installed-source-archive.yml",
    "engine/LocalPartialResumeProcessDeathInstrumentedTest.kt": "installed-partial-resume-death.yml",
    "RemoteDeleteDataInstalledInstrumentedTest.kt": "installed-remote-delete-data.yml",
    "RemoteOriginalTorrentHandlingInstalledInstrumentedTest.kt": "installed-remote-delete-data.yml",
    "ChunksLauncherIconInstrumentedTest.kt": "native-visual-atlas.yml",
    "ChunksBrandHeaderInstrumentedTest.kt": "native-visual-atlas.yml",
    "storage/OwnedMediaStoreDocumentPublicationInstrumentedTest.kt": "storage-owned-mediastore-documents.yml",
    "Android10DownloadsRevocationInstrumentedTest.kt": "android10-downloads-instrumentation.yml",
    "Android10StoragePermissionDialogInstrumentedTest.kt": "android10-downloads-instrumentation.yml",
}
OWNER_EXECUTION = {
    "snapshots/RemoteSnapshotRestoreInstalledTest.kt": "tools/installed_combined_two_servers.sh",
    "snapshots/RemoteSnapshotSelectedPlaceInstalledTest.kt": "tools/installed_combined_two_servers.sh",
    "SystemFontScaleComposeInstrumentedTest.kt": "tools/run_compose_system_font_200pct.sh",
    "ExperimentalTypefaceNativeInstrumentedTest.kt": "tools/run_native_font_acceptance.sh",
    "AndroidNativeLowStorageRecoveryInstrumentedTest.kt": "tools/android_native_low_storage_repro.sh",
    "LocalSpaceHoldServiceInstrumentedTest.kt": "tools/installed_local_space_hold.sh",
    "SourceTorrentArchiveInstrumentedTest.kt": "tools/installed_source_archive.sh",
    "engine/LocalPartialResumeProcessDeathInstrumentedTest.kt": "tools/installed_partial_resume_death.sh",
    "RemoteDeleteDataInstalledInstrumentedTest.kt": "tools/installed_remote_delete_data.sh",
    "RemoteOriginalTorrentHandlingInstalledInstrumentedTest.kt": "tools/installed_remote_delete_data.sh",
    "ChunksLauncherIconInstrumentedTest.kt": ".github/workflows/native-visual-atlas.yml",
    "ChunksBrandHeaderInstrumentedTest.kt": ".github/workflows/native-visual-atlas.yml",
    "storage/OwnedMediaStoreDocumentPublicationInstrumentedTest.kt": "tools/owned_mediastore_document_probe.sh",
    "Android10DownloadsRevocationInstrumentedTest.kt": "tools/android10_downloads_revocation.sh",
    "Android10StoragePermissionDialogInstrumentedTest.kt": "tools/android10_downloads_instrumentation.sh",
}
LEGACY_PUSH_BRANCHES = {
    "documentation-validation.yml": "docs/reconcile-specs-main-20261029",
}


def workflow(name):
    return (WORKFLOWS / name).read_text(encoding="utf-8")


def push_branches(push):
    """Parse the explicit inline or multiline branch selection in this repo."""
    inline = re.search(r"(?m)^    branches:\s*\[([^\]]+)\]", push)
    if inline:
        return tuple(s.strip().strip("'\"") for s in inline.group(1).split(","))
    match = re.search(r"(?m)^    branches:\s*$", push)
    if not match:
        return ()
    names = []
    for line in push[match.end():].splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        if len(line) - len(line.lstrip()) <= 4:
            break
        item = re.match(r"^      -\s+['\"]?([^'\"\s#]+)", line)
        if item:
            names.append(item.group(1))
    return tuple(names)


class CiDispatchRelevance(unittest.TestCase):
    def test_all_automatic_events_have_path_and_push_branch_filters(self):
        definitions = sorted((*WORKFLOWS.glob("*.yml"), *WORKFLOWS.glob("*.yaml")))
        self.assertGreaterEqual(len(definitions), 90)
        for file in definitions:
            source = file.read_text(encoding="utf-8")
            events = block(source, "on")
            pr = event_block(events, "pull_request")
            push = event_block(events, "push")
            with self.subTest(file=file.name):
                if "  pull_request:" in events:
                    # GitHub evaluates branches against the PR *base*, not head.
                    # A main -> feature sync PR must never fan out 18+ hosted
                    # workflows before the actual feature -> main PR is tested.
                    self.assertEqual(("main",), push_branches(pr))
                    if file.name == "documentation-validation.yml":
                        self.assertTrue(event_filters(source, "pull_request"))
                    else:
                        self.assertRegex(pr, r"(?m)^    paths:\s*$")
                        self.assertRegex(pr, r"(?m)^      - .+$")
                if "  push:" in events:
                    self.assertRegex(push, r"(?m)^    paths:[ \t]*(?:&[\w-]+)?$")
                    expected = (LEGACY_PUSH_BRANCHES[file.name],) if file.name in LEGACY_PUSH_BRANCHES else ("main",)
                    self.assertEqual(expected, push_branches(push))

    def test_reverse_sync_prs_do_not_qualify_automatic_ci(self):
        # Branch filters are evaluated against the destination. Ordinary
        # feature -> main PRs remain eligible; main -> feature PRs are not.
        checked = 0
        for file in sorted((*WORKFLOWS.glob("*.yml"),
                            *WORKFLOWS.glob("*.yaml"))):
            scope = event_block(block(file.read_text(encoding="utf-8"), "on"),
                                "pull_request")
            if scope:
                checked += 1
                targets = push_branches(scope)
                self.assertEqual(("main",), targets, file.name)
                self.assertIn("main", targets, file.name)
                self.assertNotIn("ci/temporary-branch-sync", targets, file.name)
        self.assertGreaterEqual(checked, 60)

    def test_policy_only_changes_run_cheap_or_owning_workflows(self):
        foundation = workflow("android-check.yml")
        native = shared_route_source("native")
        docs = workflow("documentation-validation.yml")
        skills = workflow("portable-agent-skills.yml")
        font = workflow("compose-system-font-200pct.yml")
        cases = (
            ("docs/CI-POLICY.md", (False, False, True, False, False)),
            ("tools/check_compose_capture_contract.py", (False, False, True, False, True)),
            ("tests/test_compose_capture_contract.py", (False, False, True, False, True)),
            (".github/workflows/android-check.yml", (True, False, True, False, False)),
            # Path eligibility only: the explicit full-qualification marker still gates runners.
            (".github/workflows/native-add-instrumentation.yml", (False, True, True, False, False)),
            ("skills/references/change-aware-test-contracts.md", (False, False, False, True, False)),
            (APP_TEST_ROOT + "SystemFontScaleComposeInstrumentedTest.kt", (False, False, False, False, True)),
            ("app/src/main/java/io/github/gamesbyian/chunks/MainActivity.kt", (True, True, False, False, False)),
            (APP_TEST_ROOT + "NewSharedInstrumentedTest.kt", (False, True, False, False, False)),
            ("app/src/test/java/io/github/gamesbyian/chunks/NewUnitTest.kt", (True, False, False, False, False)),
        )
        for changed, expected in cases:
            with self.subTest(changed=changed):
                got = tuple(dispatches_for_changed_paths(s, (changed,)) for s in
                            (foundation, native, docs, skills, font))
                self.assertEqual(expected, got)
        mixed = (APP_TEST_ROOT + "SystemFontScaleComposeInstrumentedTest.kt",
                 "app/src/main/java/io/github/gamesbyian/chunks/MainActivity.kt")
        self.assertTrue(dispatches_for_changed_paths(native, mixed))
        self.assertTrue(dispatches_for_changed_paths(foundation, mixed))
        self.assertTrue(dispatches_for_changed_paths(font, mixed))
        self.assertFalse(dispatches_for_changed_paths(native, ("README.md",)))
        self.assertFalse(dispatches_for_changed_paths(foundation, ("README.md",)))

    def test_dedicated_instrumentation_is_never_left_unowned(self):
        native = shared_route_source("native")
        for filename, owner_name in DEDICATED.items():
            path = APP_TEST_ROOT + filename
            with self.subTest(filename=filename):
                self.assertTrue((ROOT / path).is_file())
                self.assertFalse(dispatches_for_changed_paths(native, (path,)))
                owner = workflow(owner_name)
                route = {"installed-combined-two-servers.yml": "combined",
                         "installed-remote-delete-data.yml": "remove",
                         "android10-downloads-instrumentation.yml": "api29",
                         "storage-owned-mediastore-documents.yml": "owned_documents",
                         "installed-partial-resume-death.yml": "resume"}.get(owner_name)
                self.assertTrue(dispatches_for_changed_paths(shared_route_source(route) if route else owner, (path,)))
                self.assertIn("android-emulator-runner@v2", owner)
                executable = OWNER_EXECUTION[filename]
                self.assertIn(executable, owner, "Owning workflow must invoke its class selector")
                self.assertIn(Path(filename).stem,
                              (ROOT / executable).read_text(encoding="utf-8"),
                              "Owning execution must select the exact excluded Android test")
                self.assertTrue(dispatches_for_changed_paths(
                    native, (path, "app/src/main/java/io/github/gamesbyian/chunks/MainActivity.kt")))
                self.assertTrue(dispatches_for_changed_paths(
                    native, (path, APP_TEST_ROOT + "NewSharedInstrumentedTest.kt")))

    def test_installed_space_hold_runs_when_its_policy_or_notice_changes(self):
        owner = workflow("android-fgs-timeout-repro.yml")
        for filename in ("LocalSpaceGuard.kt", "LocalSpaceGuardOptions.kt"):
            with self.subTest(filename=filename):
                path = "app/src/main/java/io/github/gamesbyian/chunks/" + filename
                self.assertTrue(dispatches_for_changed_paths(owner, (path,)))

    def test_numbered_seedhost_readonly_probes_select_only_account_generic_case(self):
        generic = "actualKotlinAdapterListsOwnerApprovedDevSeedbox"
        primary_only = "realPrimarySeedhostReportsExactScopedReadOnlySeedingEvidence"
        numbered = workflow("seedhost-instances-readonly.yml")
        compatibility = workflow("seedhost-endpoint-compatibility.yml")
        self.assertIn("--tests io.github.gamesbyian.chunks.rpc.SeedhostAdapterSmokeTest." + generic,
                      numbered)
        self.assertNotIn(primary_only, numbered)
        self.assertIn('selected_tests=(--tests "$test_class.' + generic + '")', compatibility)
        self.assertRegex(compatibility,
                         r'if \[\[ "\$CHUNKS_ENDPOINT_PROFILE" == primary-rutorrent-https \]\]; then\n'
                         r'\s+selected_tests\+=\(--tests "\$test_class\.' + primary_only + r'"\)')
        for source in (numbered, compatibility):
            self.assertIn("if: github.ref == 'refs/heads/main'", source)
            self.assertIn("workflow_dispatch:", block(source, "on"))
            self.assertNotIn("pull_request:", block(source, "on"))

    def test_manual_public_artwork_test_runs_only_in_its_explicit_installed_gate(self):
        path = APP_TEST_ROOT + "InstalledAutomaticPublicMediaInstrumentedTest.kt"
        native = shared_route_source("native")
        owner = workflow("installed-public-auto-media-one-shot.yml")
        events = block(owner, "on")
        self.assertIn("  workflow_dispatch:", events)
        self.assertNotIn("  pull_request:", events)
        self.assertNotIn("  push:", events)
        self.assertIn("inputs.public_media", owner)
        self.assertIn("android-emulator-runner@v2", owner)
        self.assertIn("bash tools/installed_public_auto_media.sh", owner)
        runner = (ROOT / "tools/installed_public_auto_media.sh").read_text()
        self.assertIn("InstalledAutomaticPublicMediaInstrumentedTest", runner)
        self.assertIn("run_phase phaseA_liveAutomaticArtworkWithoutIdentify", runner)
        self.assertIn("run_phase phaseB_offlineColdProcessRestoresRealArtwork", runner)
        self.assertIn("run_phase phaseC_liveSecondAddOptOutStaysSilent", runner)
        self.assertIn("excluded_provider_requests=0 exact_disk_exclusion=true", runner)
        self.assertFalse(dispatches_for_changed_paths(native, (path,)))
        self.assertTrue(dispatches_for_changed_paths(native,
            (path, "app/src/main/java/io/github/gamesbyian/chunks/MainActivity.kt")))
        self.assertTrue(dispatches_for_changed_paths(native,
            (path, APP_TEST_ROOT + "NewSharedInstrumentedTest.kt")))

    def test_invariant_manifest_changes_select_its_lightweight_validator(self):
        path = "tools/invariant_controls.json"
        selected = [
            file.name for file in sorted(WORKFLOWS.glob("*.yml"))
            if dispatches_for_changed_paths(workflow(file.name), (path,))
        ]
        self.assertEqual(["documentation-validation.yml"], selected)

    def test_only_production_or_relevant_unit_source_changes_auto_build_debug(self):
        dev = workflow("development-check.yml")
        docs = workflow("documentation-validation.yml")
        self.assertTrue(dispatches_for_changed_paths(dev, ("app/src/main/java/io/github/gamesbyian/chunks/LocalEngineScreen.kt",)))
        self.assertTrue(dispatches_for_changed_paths(dev, ("app/src/test/java/io/github/gamesbyian/chunks/NetworkTrafficCensusTest.kt",)))
        self.assertFalse(dispatches_for_changed_paths(dev, ("app/src/androidTest/java/io/github/gamesbyian/chunks/InstalledJourney.kt",)))
        self.assertTrue(dispatches_for_changed_paths(dev, ("app/src/androidTest/java/io/github/gamesbyian/chunks/InstalledJourney.kt", "app/src/main/AndroidManifest.xml")))
        for path in ("tools/check_network_traffic_census.py", "tools/network_traffic_census.json",
                     "tools/check_coroutine_cancellation.py", "tools/coroutine_cancellation_reviews.json",
                     "tools/dex_null_check_witness.py", "tools/dex_register_budget.py",
                     "tools/dex_register_budget.json", ".github/workflows/development-check.yml"):
            with self.subTest(path=path):
                self.assertFalse(dispatches_for_changed_paths(dev, (path,)))
                self.assertTrue(dispatches_for_changed_paths(docs, (path,)))

    def test_vendored_aya_code_builds_the_app_and_its_checker_runs_offline(self):
        dev = workflow("development-check.yml")
        docs = workflow("documentation-validation.yml")
        self.assertIn('project(":aya").projectDir = file("third_party/aya")', (WORKFLOWS.parents[1] / "settings.gradle.kts").read_text())
        for path in ("third_party/aya/src/main/java/dev/aya/android/AyaOutputImport.kt", "third_party/aya/build.gradle.kts",
                     "third_party/aya/PIN.md"):
            with self.subTest(path=path):
                self.assertTrue(dispatches_for_changed_paths(dev, (path,)))
        self.assertTrue(dispatches_for_changed_paths(docs, ("tools/check_aya_pin.py",)))
        for source in (dev, docs):
            self.assertIn("python3 tools/check_aya_pin.py", source)

    def test_cancellation_review_precedes_expensive_parallel_qualification(self):
        command = ("run: time python3 tools/check_coroutine_cancellation.py "
                   "--reviews tools/coroutine_cancellation_reviews.json")
        for name, first_costly_step in (
            ("minified-smoke.yml", "uses: actions/setup-java@v4"),
            ("real-client-interop.yml", "name: Install real torrent client daemons"),
            ("native-add-instrumentation.yml",
             "name: Resolve complete PR file selection or conservatively select all"),
        ):
            with self.subTest(workflow=name):
                source = workflow(name)
                self.assertEqual(1, source.count(command))
                self.assertLess(source.index(command), source.index(first_costly_step))
                self.assertIn(
                    "      - name: Require reviewed cancellation inventory before expensive qualification\n"
                    "        " + command + "\n", source)
        # The selector must not let downstream producer/consumer work bypass
        # its failed preflight.
        native = workflow("native-add-instrumentation.yml")
        self.assertRegex(native, r"(?m)^  build-once:\n    needs: select$")
        self.assertIn("python3 tools/check_coroutine_cancellation.py --reviews", workflow("android-check.yml"))

    def test_interop_checkpoint_preserves_full_ready_pr_and_separate_manual_checks(self):
        source = workflow("real-client-interop.yml")
        events = block(source, "on")
        self.assertNotIn("  push:", events)
        self.assertIn("options: [full, clients, prowlarr, webdav]", events)
        self.assertIn("interop-webdav:\n    if: github.event_name == 'workflow_dispatch' && inputs.scope == 'webdav'", source)
        self.assertIn("REQUESTED_INTEROP_SCOPE: ${{ inputs.scope || 'full' }}", source)
        self.assertIn("format('interop-{0}{1}', matrix.scope, (github.event_name == 'workflow_dispatch' || needs.select-interop.outputs.scope == 'pilot') && '-pilot' || '')", source)
        self.assertIn("scope: ${{ fromJSON(needs.select-interop.outputs.scopes) }}", source)
        self.assertIn("fail-fast: false", source)
        self.assertTrue(dispatches_for_changed_paths(source, ("tools/ci_real_client_scope.py",)))
        self.assertTrue(dispatches_for_changed_paths(source, ("tools/ci_deluge_exit_notice.py",)))
        self.assertIn("name: Start loopback daemons\n        if: env.CHUNKS_INTEROP_SCOPE != 'prowlarr'", source)
        self.assertIn("name: Start disposable Prowlarr with a Torznab fixture\n        if: env.CHUNKS_INTEROP_SCOPE != 'clients'", source)
        self.assertIn("name: Require the real Prowlarr journey to have run\n        if: env.CHUNKS_INTEROP_SCOPE != 'clients'", source)
        self.assertIn("name: Require the real remote path mapping journey to have run\n        if: env.CHUNKS_INTEROP_SCOPE != 'prowlarr'", source)

    def test_interop_routes_verified_exclusive_changes_and_fails_to_full(self):
        from tools.ci_real_client_scope import APP, campaign, choose
        qb = {"filename": APP + "rpc/QBittorrentClient.kt"}
        prow = {"filename": APP + "discovery/ProwlarrConnect.kt"}
        for records, count, expected in (
            ([qb], 1, "clients"), ([prow], 1, "prowlarr"),
            ([qb, prow], 2, "full"), ([qb], 2, "full"),
            ([dict(qb, previous_filename=prow["filename"])], 1, "full"),
            ([qb, {"filename": APP + "rpc/TorrentClient.kt"}], 2, "full"),
            ([{"filename": "tools/ci_real_client_scope.py"}], 1, "pilot"),
            ([qb, {"filename": "tools/ci_real_client_scope.py"}], 2, "pilot"),
        ):
            status = {"head": {"sha": "a" * 40}, "base": {"sha": "b" * 40}, "changed_files": count}
            def fetch(path):
                return records if "/files?" in path else status
            self.assertEqual(expected, choose("pull_request", "clients",
                {"number": 4, "pull_request": status}, "fixture/repo", fetch))
        self.assertEqual("full", choose("workflow_dispatch", "full", {}, "fixture/repo"))
        self.assertEqual(["full", "clients", "prowlarr"], campaign("pilot"))
        for scope in ("full", "clients", "prowlarr"):
            self.assertEqual([scope], campaign(scope))
        with self.assertRaises(ValueError):
            choose("workflow_dispatch", "pilot", {}, "fixture/repo")
        with self.assertRaises(ValueError):
            campaign("unknown")

    def test_real_client_campaigns_wait_for_ready_and_ignore_snapshot_only_folder_fixture(self):
        docs = workflow("documentation-validation.yml")
        only_snapshot = ("tools/interop/disposable_snapshot_folder_listing.py",)
        for name in ("installed-protocol-client.yml", "real-client-interop.yml"):
            with self.subTest(workflow=name):
                actual = workflow(name)
                caller = workflow("native-add-instrumentation.yml") if name == "installed-protocol-client.yml" else actual
                source = shared_route_source("protocol") if name == "installed-protocol-client.yml" else actual
                self.assertIn(
                    "types: [opened, reopened, synchronize, ready_for_review, converted_to_draft]",
                    caller)
                gate = "github.event_name != 'pull_request' || !github.event.pull_request.draft"
                if name == "real-client-interop.yml":
                    gate = f"({gate} && contains(github.event.pull_request.body, 'CI-QUALIFICATION=full')) && inputs.scope != 'webdav'"
                self.assertIn("if: " + gate, caller)
                self.assertIn("  workflow_dispatch:", block(actual, "on"))
                if name == "installed-protocol-client.yml":
                    self.assertNotIn("  pull_request:", block(actual, "on"))
                    self.assertIn("uses: ./.github/workflows/installed-protocol-client.yml", caller)
                    self.assertIn("if: needs.select.outputs.protocol == 'true'", caller)
                self.assertFalse(dispatches_for_changed_paths(source, only_snapshot))
                self.assertTrue(dispatches_for_changed_paths(
                    source, ("tools/interop/start_local_clients.sh",)))
                # A routing-only YAML change must have cheap CI coverage, not
                # an unconditional expensive self-trigger.
                own_path = ".github/workflows/" + name
                self.assertFalse(dispatches_for_changed_paths(source, (own_path,)))
                self.assertTrue(dispatches_for_changed_paths(docs, (own_path,)))
        self.assertTrue(dispatches_for_changed_paths(
            shared_route_source("combined"),
            ("app/src/androidTest/java/io/github/gamesbyian/chunks/snapshots/"
             "RemoteSnapshotRestoreInstalledTest.kt",)))

    def test_merged_workflow_only_edits_do_not_repeat_pr_validation(self):
        # A changed font/render tool still selects both PR and main workflows.
        # Changing only its YAML runs the cheap documentation routing check;
        # actual execution-command changes need an explicit manual proof.
        docs = workflow('documentation-validation.yml')
        font_names = (
            'chunks-accent-context-audit', 'chunks-cross-family-font-audit',
            'chunks-font-family', 'chunks-font-visual-stress',
            'chunks-reference-alphabet', 'chunks-reference-panel-font',
            'chunks-reference-punctuation', 'reference-layered-latin-coverage',
            'reference-mixed-mark-studies', 'reference-panel-accent-kerned',
            'reference-panel-accent-studies', 'reference-panel-consolidated',
            'reference-panel-dotless-kerned', 'reference-panel-stacked-studies',
            'reference-panel-weight-studies',
        )
        for name in font_names:
            with self.subTest(name=name):
                path = '.github/workflows/' + name + '.yml'
                source = workflow(name + '.yml')
                self.assertFalse(dispatches_for_changed_paths(source, (path,)))
                self.assertTrue(dispatches_for_changed_paths(docs, (path,)))
                push = event_block(block(source, 'on'), 'push')
                self.assertNotIn(path, push)
                self.assertIn('    paths:', push)
        skills = workflow('portable-agent-skills.yml')
        self.assertNotIn('.github/workflows/portable-agent-skills.yml',
                         event_block(block(skills, 'on'), 'push'))
        for name in ('seedhost-android-readonly', 'seedhost-byte-window-readonly',
                     'seedhost-named-stall-readonly', 'seedhost-reconcile-readonly-once'):
            with self.subTest(name=name):
                source = workflow(name + '.yml')
                self.assertNotIn('  push:', block(source, 'on'))
                self.assertIn('  workflow_dispatch:', block(source, 'on'))
                self.assertTrue(dispatches_for_changed_paths(docs,
                    ('.github/workflows/' + name + '.yml',)))
        forensic = workflow('seedhost-magnet-readonly-forensics.yml')
        self.assertNotIn('  push:', block(forensic, 'on'))
        self.assertIn('  pull_request:', block(forensic, 'on'))
        # No PR-verified workflow self-update should launch itself again on
        # a main-branch push. The Pages publisher is push-only intentionally.
        self.assertEqual([], collect(ROOT)['main_self_trigger_candidates'])

    def test_foundation_cache_refresh_is_separate_from_product_acceptance(self):
        source = workflow("android-check.yml")
        events = block(source, "on")
        push = event_block(events, "push")
        self.assertEqual(("main",), push_branches(push))
        self.assertNotIn(".github/workflows/android-check.yml", push)
        self.assertIn("tools/refresh_foundation_dependency_cache.sh", push)
        self.assertIn("tools/ci_foundation_dependency_witness.init.gradle", push)
        self.assertIn("refresh_dependencies:", event_block(events, "workflow_dispatch"))
        self.assertIn("foundation-dependency-cache-refresh", source)
        self.assertIn("foundation-dependency-cache-probe", source)
        self.assertIn("cache-read-only: ${{ github.ref != 'refs/heads/main' }}", source)
        self.assertIn("if: env.FOUNDATION_CACHE_REFRESH == '0'", source)
        self.assertIn("if: env.FOUNDATION_CACHE_REFRESH == '1'", source)

    def test_skills_branch_push_is_main_only_and_sensitive_work_manual(self):
        skills = workflow("portable-agent-skills.yml")
        self.assertEqual(("main",), push_branches(event_block(block(skills, "on"), "push")))
        self.assertIn("  pull_request:", block(skills, "on"))
        signed = block(workflow("release-apk.yml"), "on")
        self.assertIn("  workflow_dispatch:", signed)
        self.assertNotIn("  pull_request:", signed)
        self.assertNotIn("  pull_request_target:", signed)
        self.assertEqual(("main",), push_branches(event_block(signed, "push")))
        self.assertEqual("    branches: [main]\n    paths:\n      - \'docs/OWNER-APK-REQUEST.md\'", event_block(signed, "push").strip("\n"))
        for name in ("publish-debug-apk.yml",
                     "seedhost-active-start-once.yml", "seedhost-android-mutation-once.yml"):
            with self.subTest(file=name):
                on = block(workflow(name), "on")
                self.assertIn("  workflow_dispatch:", on)
                self.assertNotIn("  push:", on)
                self.assertNotIn("  pull_request:", on)

    def test_external_magnet_handoff_selects_disposable_peer_and_runtime_pair(self):
        changed = (APP_TEST_ROOT + "ExternalMagnetLocalHandoffInstrumentedTest.kt",)
        unrelated = (APP_TEST_ROOT + "UnrelatedFixture.kt",)
        for name in ("installed-rtorrent-magnets.yml", "android-runtime-compatibility.yml"):
            with self.subTest(workflow=name):
                source = workflow(name)
                self.assertTrue(dispatches_for_changed_paths(source, changed))
                self.assertFalse(dispatches_for_changed_paths(source, unrelated))
                self.assertNotIn(changed[0], event_block(block(source, "on"), "push"))

    def test_reviewed_admission_runtime_pair_is_additive_and_scope_bound(self):
        source = (WORKFLOWS / "android-runtime-compatibility.yml").read_text()
        self.assertIn("api: ['35', '37']", source)
        self.assertIn("contains(github.event.pull_request.body, 'CI-RUNTIME-SCOPE: reviewed-admission')", source)
        self.assertIn('["smoke","reviewed-deluge-queue","reviewed-additional-client-queues"]', source)
        self.assertIn("inputs.scope || 'smoke'", source)
        self.assertIn("CHUNKS_RUNTIME_SCOPE: ${{ matrix.scope }}", source)
        self.assertIn("matrix.scope != 'smoke' && format('-{0}', matrix.scope)", source)
        runner = (ROOT / "tools/android_runtime_compatibility.sh").read_text()
        self.assertIn('printf \'scope=%s\\n\' "$scope"', runner)
        self.assertIn("ProtocolClientInstalledJourneyTest#delugeAdmissionConfirmsWaitingAndMixedActions", runner)

    def test_docs_workflow_owns_policy_edits_and_fast_preflights(self):
        docs = workflow("documentation-validation.yml")
        expected = ("tests/test_ci_event_routing_policy.py",
                    "tests/test_ci_trigger_contract.py",
                    "tools/check_compose_capture_contract.py",
                    "tests/test_compose_capture_contract.py",
                    ".github/workflows/android-check.yml",
                    ".github/workflows/native-add-instrumentation.yml",
                    ".github/workflows/portable-agent-skills.yml")
        for path in expected:
            self.assertIn(path, pull_request_paths(docs))
        self.assertIn("python3 tools/check_compose_capture_contract.py --preflight", docs)
        self.assertIn("-p test_ci_event_routing_policy.py", docs)
        self.assertIn("-p test_compose_capture_contract.py", docs)
        self.assertNotIn("check_compose_capture_contract.py --preflight",
                         workflow("android-check.yml"))


if __name__ == "__main__":
    unittest.main()

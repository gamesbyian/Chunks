"""Fail-closed diagnostic receipts and static runner scope."""
import json
from pathlib import Path
import subprocess
import sys
import re
import tempfile
import unittest
from xml.etree import ElementTree as ET

from tools.ci_exact_case_diagnostic import (
    CASES, INSTALLED_GROUPS, JVM_GROUPS, PROTOCOL_SOURCE_PARITY_ORDER, diagnostic_selector, exact_case, external_source_stages, verify, verify_installed_group, verify_jvm_group, verify_jvm_repeat,
    watched_picker_stages,
)


class ExactCaseTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = Path(self.tmp.name) / "TEST-case.xml"
        self.env = {"GITHUB_SHA": "a" * 40, "GITHUB_RUN_ID": "42", "GITHUB_RUN_ATTEMPT": "1"}
        self.tier = "installed"
        self.alias = "artwork-toggle"

    def receipt(self, *, alias=None, outcome=None, extra=False):
        klass, method = exact_case(self.tier, alias or self.alias).split("#")
        suite = ET.Element("testsuite")
        case = ET.SubElement(suite, "testcase", classname=klass, name=method)
        if outcome:
            ET.SubElement(case, outcome)
        if extra:
            ET.SubElement(suite, "testcase", classname=klass, name="unrequested")
        ET.ElementTree(suite).write(self.path)

    def check(self, status=0):
        return verify(self.tier, self.alias, [self.path], status, self.env)

    def test_local_capacity_requires_its_own_executed_case(self):
        self.alias = "local-capacity"
        self.assertEqual("io.github.gamesbyian.chunks.InstalledLocalCapacityTest#allFiveMixedAtDoubleTextAndSeparateDeletionConsent",
                         diagnostic_selector(self.tier, self.alias))
        self.receipt()
        self.assertTrue(self.check()["passed"])
        self.receipt(alias="archive-registration")
        self.assertFalse(self.check()["passed"])

    def test_only_exact_single_executed_pass_and_command_success_qualify(self):
        self.receipt()
        self.assertTrue(self.check()["passed"])
        self.assertTrue(self.check()["diagnostic_only"])
        self.assertFalse(self.check(124)["passed"])
        for outcome in ("skipped", "failure", "error"):
            self.receipt(outcome=outcome)
            self.assertFalse(self.check()["passed"])
        self.receipt(alias="artwork-hidden")
        self.assertFalse(self.check()["passed"])
        self.receipt(extra=True)
        self.assertFalse(self.check()["passed"])
        self.path.unlink()
        self.assertFalse(self.check()["passed"])

    def test_interrupted_jvm_group_preserves_only_allowlisted_callback_prefix(self):
        group = "combined-large-text-cohort"
        first, second = JVM_GROUPS[group]
        prefix = f"BEGIN {first}\nEND {first} FAILURE\n"
        report = verify_jvm_group(group, prefix + f"BEGIN {second}\n", [], 124, self.env)
        self.assertFalse(report["passed"])
        self.assertEqual(124, report["command_exit"])
        self.assertFalse(report["serial_order_confirmed"])
        self.assertEqual([], report["observed_order"])
        self.assertEqual(second, report["started_without_outcome"])
        self.assertEqual([{"case": first, "outcome": "failure"}],
                         report["unverified_callback_prefix"])
        rejected = verify_jvm_group(group, prefix + "BEGIN secret.private#command\n",
                                    [], 1, self.env)
        self.assertIsNone(rejected["started_without_outcome"])
        self.assertNotIn("secret.private", str(rejected))

    def test_same_process_repeat_requires_two_exact_ordered_completions(self):
        alias = "anonymous-setting-repeat"
        case = exact_case("jvm", "anonymous-setting")
        origin = "e" * 40
        self.assertEqual(f"{case},{case}", diagnostic_selector("jvm", alias))
        journal = "BEGIN 0\nEND 0 passed\nBEGIN 1\nEND 1 passed\n"
        verify_repeat = lambda events, status: verify_jvm_repeat(alias, events, status, origin, self.env)
        receipt = verify_repeat(journal, 0)
        self.assertTrue(receipt["passed"])
        self.assertEqual(origin, receipt["source_tree"])
        self.assertEqual([case, case], [row["case"] for row in receipt["observed"]])
        for invalid in ("", journal + "BEGIN 2\n", journal.replace("BEGIN 1", "BEGIN 0"),
                        journal.replace("END 1 passed", "END 1 skipped")):
            self.assertFalse(verify_repeat(invalid, 0)["passed"])
        self.assertFalse(verify_repeat(journal, 124)["passed"])
        interrupted = verify_repeat(journal.replace("END 1 passed\n", ""), 124)
        self.assertFalse(interrupted["passed"])
        self.assertEqual("incomplete", interrupted["observed"][-1]["outcome"])

    def test_picker_stages_keep_the_failed_boundary_across_retirement(self):
        fixture = "CHUNKS_SAFE_DIAG watched-fixture stage="
        root = ("CHUNKS_SAFE_DIAG watched-root stage=use-folder providerRow=present drawerOpen=false "
                "folderVisible=false childVisible=true drawerOpens=1 surface=documents-ui "
                "showRootsVisible=false launcherAnr=false waitClicked=false")
        records = [fixture + "picker-launched", root, fixture + "retiring", fixture + "retired"]
        self.assertEqual({"observation": "observed",
                          "stages": [line.removeprefix("CHUNKS_SAFE_DIAG ") for line in records]},
                         watched_picker_stages([line + "\r\n" for line in records]))
        self.assertEqual({"stages": [], "observation": "unavailable"}, watched_picker_stages([
            root + " name=private", "private " + root, root.replace("present", "unknown"),
            root.replace("drawerOpens=1", "drawerOpens=3"), root.replace("documents-ui", "private"),
            root.replace("use-folder", "other"), fixture + "selection-read uri=private",
            fixture + "unknown", "CHUNKS_SAFE_DIAG watched-root stage=use-folder",
        ]))
        bounded = watched_picker_stages(records * 9)
        self.assertEqual("bounded", bounded["observation"])
        self.assertEqual(32, len(bounded["stages"]))

    def test_picker_action_failure_is_scoped_and_never_implies_readback(self):
        prefix = "CHUNKS_SAFE_DIAG "
        stage = "watched-fixture stage="
        failure = ("compose-action phase=lookup category=timeout nodes=unavailable "
                   "enabled=unavailable actionable=unavailable dispatched=false helperLine=142")
        milestones = [stage + value for value in (
            "prepared", "selection-read", "grant-verified", "scan-dispatched",
            "select-text-dispatched", "copy-dispatched")]
        stale = [failure, failure + " name=private"]
        observations = stale + milestones + [failure + " uri=private", failure,
                                             stage + "retiring", failure, stage + "retired"] + stale
        result = watched_picker_stages(prefix + line for line in observations)
        self.assertEqual(milestones + [failure, stage + "retiring", stage + "retired"], result["stages"])
        confirmed = [stage + key for key in (
            "copy-verified", "done-dispatched", "review-dispatched", "review-verified")]
        self.assertEqual(milestones + confirmed, watched_picker_stages(
            prefix + line for line in milestones + confirmed)["stages"])

    def test_picker_cli_limits_observation_to_installed_picker_diagnostics(self):
        output = self.path.parent / "stages.json"
        command = [sys.executable, "-m", "tools.ci_exact_case_diagnostic", "picker-stages"]
        for tier, alias, allowed in (
                ("installed", "watched-picker-add-review", True),
                ("installed", "watched-picker-revocation", True),
                ("installed", "owned-platform-fixture-cohort", True),
                ("installed", "clipboard-prose", False), ("jvm", "watched-picker-add-review", False)):
            with self.subTest(tier=tier, alias=alias):
                result = subprocess.run([*command, tier, alias, "--output", str(output)],
                                        input=b"private\n\xff\nCHUNKS_SAFE_DIAG watched-fixture stage=selection-read\n",
                                        capture_output=True)
                self.assertEqual(0 if allowed else 2, result.returncode)
                self.assertEqual(allowed, output.exists())
                if allowed:
                    self.assertEqual({"observation": "observed", "stages": ["watched-fixture stage=selection-read"]},
                                     json.loads(output.read_text()))
                    output.unlink()

    def test_external_source_stages_disclose_only_fixed_bounded_observations(self):
        stages = external_source_stages([
            "stage=claimed_document_read_started\n",
            "stage=private_payload_token\n",
            "Stage=claimed_document_held_occupied\n",
            "stage=document_read_failed secret-sentinel\n",
            "stage=claimed_document_held_occupied\r\n",
            "stage=document_read_failed\n",
        ])
        self.assertEqual({"observation": "observed", "stages": [
            "claimed_document_read_started", "claimed_document_held_occupied", "document_read_failed"
        ]}, stages)
        self.assertEqual({"observation": "unavailable", "stages": []}, external_source_stages([]))
        bounded = external_source_stages(["stage=document_read_failed"] * 40)
        self.assertEqual("bounded", bounded["observation"])
        self.assertEqual(32, len(bounded["stages"]))

    def test_interrupted_single_installed_case_requires_an_actual_start_identity(self):
        expected = exact_case("installed", "artwork-toggle")
        events = self.group_stream([expected], terminal=False)
        missing_outcome = events[:events.rindex("INSTRUMENTATION_STATUS: class=")]
        receipt = verify("installed", "artwork-toggle", [], 124, self.env, raw=missing_outcome)
        self.assertEqual(expected, receipt["started_without_outcome"])
        self.assertFalse(receipt["passed"])

        wrong = self.group_stream(["private.unexpected#value"], terminal=False)
        wrong = wrong[:wrong.rindex("INSTRUMENTATION_STATUS: class=")]
        rejected = verify("installed", "artwork-toggle", [], 124, self.env, raw=wrong)
        self.assertIsNone(rejected["started_without_outcome"])
        self.assertNotIn("private.unexpected", str(rejected))

    def test_no_arbitrary_or_wrong_tier_selector(self):
        for tier, alias in (("installed", "anonymous-peer"), ("jvm", "*"),
                            ("installed", "seedhost"), ("installed", "; echo unsafe")):
            with self.subTest(tier=tier, alias=alias):
                with self.assertRaises(ValueError):
                    exact_case(tier, alias)

    def test_jvm_case_also_requires_exact_identity(self):
        self.tier, self.alias = "jvm", "anonymous-setting"
        self.receipt()
        self.assertTrue(self.check()["passed"])
        self.receipt(alias="anonymous-peer")
        self.assertFalse(self.check()["passed"])

    def test_exact_red_case_preserves_only_its_bounded_source_lines(self):
        self.tier, self.alias = "jvm", "deluge-connect-stall"
        klass, method = exact_case(self.tier, self.alias).split("#")
        suite = ET.Element("testsuite")
        case = ET.SubElement(suite, "testcase", classname=klass, name=method)
        ET.SubElement(case, "failure", message="private-value").text = (
            "java.lang.AssertionError: private-value\n"
            f"\tat {klass}$worker.invokeSuspend(DelugeRoutingConnectStallTest.kt:100)\n"
            f"\tat {klass}.{method}(DelugeRoutingConnectStallTest.kt:83)\n"
            "\tat other.SecretClass.run(SecretClass.kt:55)\n"
            f"\tat {klass}$worker.invokeSuspend(DelugeRoutingConnectStallTest.kt:100)\n"
        )
        ET.ElementTree(suite).write(self.path)
        report = self.check(1)
        self.assertFalse(report["passed"])
        self.assertEqual([100, 83], report["failed_source_lines"])
        self.assertNotIn("private-value", str(report))
        self.assertNotIn("SecretClass", str(report))
        self.assertEqual([], verify("jvm", "combined-session", [self.path], 1, self.env)["failed_source_lines"])
        ET.SubElement(suite, "testcase", classname=klass, name="unrequested")
        ET.ElementTree(suite).write(self.path)
        self.assertEqual([], self.check(1)["failed_source_lines"])

    def group_stream(self, identities, outcomes=None, interleaved=False, terminal=True):
        def event(identity, code):
            klass, method = identity.split("#")
            return (f"INSTRUMENTATION_STATUS: class={klass}\n"
                    f"INSTRUMENTATION_STATUS: test={method}\n"
                    f"INSTRUMENTATION_STATUS: numtests={len(identities)}\n"
                    f"INSTRUMENTATION_STATUS_CODE: {code}\n")
        ends = outcomes or [0] * len(identities)
        if interleaved:
            text = "".join(event(identity, 1) for identity in identities)
            text += "".join(event(identity, code) for identity, code in zip(identities, ends))
        else:
            text = "".join(event(identity, 1) + event(identity, code)
                           for identity, code in zip(identities, ends))
        return text + ("INSTRUMENTATION_CODE: -1\n" if terminal else "")

    def group_receipt(self, raw, status=0):
        return verify_installed_group("artwork-cohort", raw, self.path, status, self.env)

    def test_artwork_cohort_reports_actual_serial_order_and_red_predecessors(self):
        group = list(INSTALLED_GROUPS["artwork-cohort"])
        self.assertEqual(",".join(group), diagnostic_selector("installed", "artwork-cohort"))
        with self.assertRaises(ValueError):
            diagnostic_selector("jvm", "artwork-cohort")
        # A different actual runner order is valid and must be reported as such.
        observed = list(reversed(group))
        raw = self.group_stream(observed)
        report = self.group_receipt(raw)
        self.assertTrue(report["passed"])
        self.assertTrue(report["diagnostic_only"])
        self.assertTrue(report["serial_order_confirmed"])
        self.assertEqual(observed, [row["case"] for row in report["observed_order"]])
        self.assertFalse(self.group_receipt(raw, 124)["passed"])
        for code in (-2, -1, -3, -4):
            with self.subTest(code=code):
                red = self.group_receipt(self.group_stream(observed, [0, code, 0, 0]))
                self.assertFalse(red["passed"])
                self.assertTrue(red["serial_order_confirmed"])
                self.assertEqual(observed[1], red["observed_order"][1]["case"])
                self.assertNotEqual("passed", red["observed_order"][1]["outcome"])

    def test_cohort_rejects_partial_wrong_duplicate_and_interleaved_runs(self):
        group = list(INSTALLED_GROUPS["artwork-cohort"])
        unknown = "private.marker#unrequested"
        for raw in (self.group_stream(group[:-1]),
                    self.group_stream(group[:-1] + [unknown]),
                    self.group_stream(group[:-1] + [group[0]]),
                    self.group_stream(group, interleaved=True),
                    self.group_stream(group, terminal=False)):
            with self.subTest(raw=raw[:32]):
                if self.path.exists():
                    self.path.unlink()
                report = self.group_receipt(raw)
                self.assertFalse(report["passed"])
                self.assertFalse(report["serial_order_confirmed"])
                self.assertEqual([], report["observed_order"])
                self.assertNotIn(unknown, str(report))

    def test_interrupted_installed_group_reports_the_last_started_allowlisted_case(self):
        first, second, *_ = INSTALLED_GROUPS["artwork-cohort"]
        valid = self.group_stream([first, second], [-2, 0], terminal=False)
        last_completion = valid.rindex("INSTRUMENTATION_STATUS: class=")
        raw = valid[:last_completion]
        report = self.group_receipt(raw, 124)
        self.assertFalse(report["passed"])
        self.assertEqual([], report["observed_order"])
        self.assertEqual([{"case": first, "outcome": "failed"}], report["unverified_callback_prefix"])
        self.assertEqual(second, report["started_without_outcome"])
        rejected = self.group_receipt(raw.replace(second.split("#")[1], "private_sentinel"), 124)
        self.assertIsNone(rejected["started_without_outcome"])
        self.assertNotIn("private_sentinel", str(rejected))

    def test_create_share_cohort_requires_both_actual_create_case_outcomes(self):
        group = INSTALLED_GROUPS["create-share-cohort"]
        self.assertEqual(exact_case("installed", "create-share-review"), group[1])
        self.assertEqual(",".join(group), diagnostic_selector("installed", "create-share-cohort"))
        klass, method = group[1].split("#")
        frame = f"{klass}.{method}(InstalledCreateShareHandoffInstrumentedTest.kt:79)"
        raw = self.group_stream(group, [0, -2]).replace(
            "INSTRUMENTATION_STATUS_CODE: -2",
            "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: https://private.invalid/path\n"
            f"\tat {frame}\n\tat other.Class.run(Class.kt:50)\nINSTRUMENTATION_STATUS_CODE: -2",
        )
        report = verify_installed_group("create-share-cohort", raw, self.path, 1, self.env)
        self.assertTrue(report["serial_order_confirmed"])
        self.assertEqual(["passed", "failed"], [row["outcome"] for row in report["observed_order"]])
        self.assertFalse(report["passed"])
        self.assertEqual([frame], report["failed_source_frames"])
        self.assertNotIn("private.invalid", str(report))
        self.assertFalse(verify_installed_group("create-share-cohort", self.group_stream(group[1:]),
                                               self.path, 0, self.env)["passed"])

    def test_single_installed_red_preserves_only_bounded_frames_of_the_exact_case(self):
        self.receipt(outcome="failure")
        wanted = exact_case("installed", self.alias)
        klass, method = wanted.split("#")
        frame = f"{klass}.{method}(AddArtworkChoiceInstrumentedTest.kt:137)"
        raw = self.group_stream([wanted], [-2]).replace(
            "INSTRUMENTATION_STATUS_CODE: -2",
            "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: https://private.invalid/path\n"
            f"\tat {frame}\n\tat foreign.Class.run(Class.kt:55)\nINSTRUMENTATION_STATUS_CODE: -2",
        )
        report = verify("installed", self.alias, [self.path], 1, self.env, raw=raw)
        self.assertFalse(report["passed"])
        self.assertEqual([frame], report["failed_source_frames"])
        self.assertNotIn("private.invalid", str(report))
        self.assertNotIn("foreign.Class", str(report))
        for corrupt in (raw.replace(method, "differentCase"), raw.replace("INSTRUMENTATION_CODE: -1", "")):
            report = verify("installed", self.alias, [self.path], 1, self.env, raw=corrupt)
            self.assertEqual([], report["failed_source_frames"])
        self.assertIn("terminator=missing", report["stream_witness"])

    def jvm_group_receipt(self, events, outcomes=None, status=0):
        group = JVM_GROUPS["combined-large-text-cohort"]
        suite = ET.Element("testsuite")
        for identity, outcome in zip(group, outcomes or (None, None)):
            klass, method = identity.split("#")
            case = ET.SubElement(suite, "testcase", classname=klass, name=method)
            if outcome:
                ET.SubElement(case, outcome)
        ET.ElementTree(suite).write(self.path)
        return verify_jvm_group("combined-large-text-cohort", events, [self.path], status, self.env)

    def test_jvm_cohort_requires_actual_serial_callbacks_matching_xml(self):
        a, b = JVM_GROUPS["combined-large-text-cohort"]
        self.assertEqual(a.split("#")[0], diagnostic_selector("jvm", "combined-large-text-cohort"))
        with self.assertRaises(ValueError):
            diagnostic_selector("installed", "combined-large-text-cohort")
        events = f"BEGIN {b}\nEND {b} SUCCESS\nBEGIN {a}\nEND {a} SUCCESS\n"
        receipt = self.jvm_group_receipt(events)
        self.assertTrue(receipt["passed"])
        self.assertEqual([b, a], [row["case"] for row in receipt["observed_order"]])
        self.assertFalse(self.jvm_group_receipt(events, status=124)["passed"])
        for bad in ("", events.replace(b, a), events.replace(b, "private#marker"),
                    events.replace(f"END {b} SUCCESS\nBEGIN {a}", f"BEGIN {a}\nEND {b} SUCCESS"),
                    events + "unexpected\n"):
            with self.subTest(bad=bad[:20]):
                red = self.jvm_group_receipt(bad)
                self.assertFalse(red["passed"])
                self.assertFalse(red["serial_order_confirmed"])
                self.assertEqual([], red["observed_order"])
        failed = events.replace(f"END {a} SUCCESS", f"END {a} FAILURE")
        self.assertFalse(self.jvm_group_receipt(failed)["serial_order_confirmed"])
        for outcome, event in (("failure", "FAILURE"), ("error", "FAILURE"), ("skipped", "SKIPPED")):
            red = self.jvm_group_receipt(events.replace(f"END {a} SUCCESS", f"END {a} {event}"),
                                         (outcome, None), status=1)
            self.assertTrue(red["serial_order_confirmed"])
            self.assertFalse(red["passed"])
        self.assertFalse(self.jvm_group_receipt(events, ("failure", None))["passed"])

    def protocol_archive_fixture(self, order, *, target_failure=None, failure_type="java.lang.NullPointerException"):
        suite = ET.Element("testsuite")
        events = []
        target = exact_case("jvm", "protocol-original-archive")
        for identity in order:
            klass, method = identity.split("#")
            case = ET.SubElement(suite, "testcase", classname=klass, name=method)
            failed = identity == target and target_failure is not None
            if failed:
                ET.SubElement(case, "failure", type=failure_type).text = target_failure
            events.extend((f"BEGIN {identity}", f"END {identity} " + ("FAILURE" if failed else "SUCCESS")))
        ET.ElementTree(suite).write(self.path)
        return "\n".join(events) + "\n"

    def test_protocol_archive_singleton_classifies_only_the_exact_initial_compose_boundary(self):
        target = exact_case("jvm", "protocol-original-archive")
        trace = ("java.lang.NullPointerException: private-sentinel\n"
                 "\tat androidx.compose.runtime.CompositionImpl.addPendingInvalidationsLocked(Composition.kt:1066)\n"
                 "\tat androidx.compose.runtime.Recomposer.composeInitial$runtime(Recomposer.kt:1211)\n"
                 "\tat io.github.gamesbyian.chunks.ProtocolAddSourceParityTest.render(ProtocolAddSourceParityTest.kt:83)\n")
        self.assertEqual(target.replace("#", "."), diagnostic_selector("jvm", "protocol-original-archive"))
        for observed, category, exception in (
            (trace, "compose-initial-invalidation", "java.lang.NullPointerException"),
            (trace.replace("composeInitial$runtime", "recompose"), "other-failure", "java.lang.NullPointerException"),
            (trace, "other-failure", "java.lang.AssertionError"),
        ):
            self.protocol_archive_fixture((target,), target_failure=observed, failure_type=exception)
            report = verify("jvm", "protocol-original-archive", [self.path], 1, self.env)
            self.assertFalse(report["passed"])
            self.assertEqual(category, report["failure_boundary"])
            self.assertNotIn("private-sentinel", str(report))
        self.protocol_archive_fixture((target,))
        self.assertEqual("not-applicable", verify("jvm", "protocol-original-archive",
                         [self.path], 0, self.env)["failure_boundary"])
        self.assertEqual("unavailable", verify("jvm", "protocol-original-archive",
                         [], 1, self.env)["failure_boundary"])

    def test_protocol_archive_cohort_records_actual_order_without_claiming_historical_equivalence(self):
        alias = "protocol-source-parity-cohort"
        self.assertEqual(7, len(PROTOCOL_SOURCE_PARITY_ORDER))
        self.assertEqual(7, len(set(PROTOCOL_SOURCE_PARITY_ORDER)))
        self.assertEqual(PROTOCOL_SOURCE_PARITY_ORDER[0].split("#")[0], diagnostic_selector("jvm", alias))
        for order, match in ((PROTOCOL_SOURCE_PARITY_ORDER, True), (tuple(reversed(PROTOCOL_SOURCE_PARITY_ORDER)), False)):
            events = self.protocol_archive_fixture(order)
            report = verify_jvm_group(alias, events, [self.path], 0, self.env)
            self.assertTrue(report["passed"])
            self.assertEqual(match, report["historical_order_match"])
            self.assertEqual(list(order), [row["case"] for row in report["observed_order"]])
            incomplete = verify_jvm_group(alias, events.splitlines()[0], [self.path], 1, self.env)
            self.assertFalse(incomplete["passed"])
            self.assertIsNone(incomplete["historical_order_match"])
            self.assertEqual("unavailable", incomplete["failure_boundary"])
        events = self.protocol_archive_fixture(PROTOCOL_SOURCE_PARITY_ORDER, target_failure="private-sentinel")
        red = verify_jvm_group(alias, events, [self.path], 1, self.env)
        self.assertTrue(red["serial_order_confirmed"])
        self.assertTrue(red["historical_order_match"])
        self.assertFalse(red["passed"])
        self.assertEqual("unavailable", red["failure_boundary"])
        self.assertNotIn("private-sentinel", str(red))

    def test_jvm_order_listener_is_opt_in_and_records_real_test_callbacks(self):
        root = Path(__file__).resolve().parents[1]
        init = (root / "tools/ci_exact_jvm_order.init.gradle").read_text()
        workflow = (root / ".github/workflows/exact-case-diagnostics.yml").read_text()
        runner = (root / "tools/ci_exact_case_diagnostic.sh").read_text()
        self.assertIn('project.path == ":app"', init)
        self.assertIn('task.name == "testDebugUnitTest"', init)
        self.assertIn("task.maxParallelForks = 1", init)
        self.assertIn("task.beforeTest", init)
        self.assertIn("task.afterTest", init)
        self.assertIn("result.resultType.name()", init)
        self.assertIn("--init-script tools/ci_exact_jvm_order.init.gradle", runner)
        self.assertIn('      - "tools/ci_exact_jvm_order.init.gradle"', workflow)
        self.assertIn('"combined-large-text","combined-large-text-cohort"', workflow)
        self.assertNotIn("ci_exact_jvm_order.init.gradle",
                         (root / ".github/workflows/android-check.yml").read_text())

    def test_worker_diagnostic_requires_contiguous_observed_predecessor_classes(self):
        alias = "combined-worker-predecessors"
        cases = JVM_GROUPS[alias]
        suite = ET.Element("testsuite")
        for identity in cases:
            klass, name = identity.split("#")
            ET.SubElement(suite, "testcase", classname=klass, name=name)
        ET.ElementTree(suite).write(self.path)
        expected = (*cases[:-2], cases[-1], cases[-2])
        for order, passes in ((expected, True),
                              ((*expected[1:6], expected[0], *expected[6:]), False),
                              (cases, False)):
            events = "".join(f"BEGIN {case}\nEND {case} SUCCESS\n" for case in order)
            result = verify_jvm_group(alias, events, [self.path], 0, self.env)
            self.assertEqual(passes, result["passed"])
            self.assertEqual(list(order), [row["case"] for row in result["observed_order"]])

    def test_runner_restricts_device_and_uses_both_apk_byte_checks(self):
        root = Path(__file__).resolve().parents[1]
        runner = (root / "tools/ci_exact_case_diagnostic.sh").read_text()
        self.assertIn('getprop ro.kernel.qemu', runner)
        self.assertIn('bash tools/reuse_installed_apks.sh stage', runner)
        self.assertIn('verify_apk "$pkg"', runner)
        self.assertIn('verify_apk "$pkg.test"', runner)
        self.assertIn('--require-case "$selector"', runner)
        self.assertIn('--tests "$selector"', runner)
        self.assertIn('--exit-status "$status"', runner)
        self.assertIn('verify-group installed "$alias_name"', runner)
        self.assertEqual(1, runner.count("adb shell am instrument"))
        workflow = (root / ".github/workflows/exact-case-diagnostics.yml").read_text()
        installed = workflow.split("      installed_case:\n", 1)[1].split("      apk_producer_run:\n", 1)[0]
        choices = re.findall(r"^          - ([a-z][a-z0-9-]*)$", installed, re.MULTILINE)
        self.assertCountEqual(["none", *CASES["installed"], *INSTALLED_GROUPS], choices)

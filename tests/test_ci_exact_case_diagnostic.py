"""Fail-closed diagnostic receipts and static runner scope."""
from pathlib import Path
import tempfile
import unittest
from xml.etree import ElementTree as ET

from tools.ci_exact_case_diagnostic import (
    INSTALLED_GROUPS, diagnostic_selector, exact_case, verify, verify_installed_group,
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
        self.assertIn("artwork-details, artwork-disabled, artwork-cohort", workflow)

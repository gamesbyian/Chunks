"""Fail-closed diagnostic receipts and static runner scope."""
from pathlib import Path
import tempfile
import unittest
from xml.etree import ElementTree as ET

from tools.ci_exact_case_diagnostic import exact_case, verify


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

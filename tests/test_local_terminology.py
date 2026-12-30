"""Regression coverage for the Local Device terminology guard."""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from tools.check_local_terminology import EXPECTED, MAIN, TEST, inspect


class LocalTerminologyTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        for path, snippet in EXPECTED.items():
            self.write(path, snippet)

    def write(self, path, source):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(source, encoding="utf8")

    def errors(self):
        return inspect(self.root)[1]

    def test_physical_policy_and_persisted_remote_keys_are_allowed(self):
        self.write(MAIN + "PhoneSpeedRules.kt", "class PhoneSpeedRules")
        self.write(TEST + "PhoneSpeedRulesTest.kt", "class PhoneSpeedRulesTest")
        self.write(MAIN + "RemoteBackgroundMonitor.kt", '"phoneCharging" + "phoneUnmetered"')
        self.assertEqual([], self.errors())

    def test_exceptions_do_not_allow_new_legacy_names_or_other_paths(self):
        self.write(MAIN + "PhoneSpeedRules.kt", "class PhoneSpeedRules; class PhoneTransfer")
        self.write(MAIN + "Other.kt", "class PhoneSpeedRules")
        self.write(TEST + "PhoneOtherTest.kt", "class Other")
        errors = self.errors()
        self.assertTrue(any("PhoneTransfer" in error for error in errors))
        self.assertTrue(any("Other.kt: legacy names: PhoneSpeedRules" in error for error in errors))
        self.assertTrue(any("PhoneOtherTest.kt: legacy filename" in error for error in errors))

    def test_execution_ids_are_never_exempted(self):
        self.write(MAIN + "PhoneSpeedRules.kt", 'EnvironmentId("phone")')
        self.write(MAIN + "Other.kt", 'const val LOCAL: String = "phone"')
        self.assertEqual(2, sum("legacy phone execution ID" in error for error in self.errors()))

    def test_missing_canonical_identity_fails(self):
        self.write(MAIN + "model/UnifiedTransferCatalog.kt", 'const val LOCAL_VALUE = "other"')
        self.assertTrue(any("missing canonical local execution ID" in error for error in self.errors()))


if __name__ == "__main__":
    unittest.main()

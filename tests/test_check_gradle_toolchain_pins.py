"""No-network negative controls for Android CI toolchain declaration drift."""

import importlib.util
from pathlib import Path
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "tools/check_gradle_toolchain_pins.py"
spec = importlib.util.spec_from_file_location("check_gradle_toolchain_pins", SCRIPT)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)

GOOD_WORKFLOW = """name: Example
jobs:
  check:
    steps:
      - uses: actions/setup-java@v4
        with:
          java-version: "17"
      - uses: gradle/actions/setup-gradle@v4
        with:
          gradle-version: "9.3.1"
      - run: gradle --no-daemon :app:testDebugUnitTest
"""
GOOD_ROOT = '''
plugins {
    id("com.android.application") version "9.1.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}
'''
GOOD_APP = '''
dependencies {
    val libtorrent4j = "2.1.0-39"
    implementation("org.libtorrent4j:libtorrent4j:$libtorrent4j")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.13.0")
}
'''


class PinContractTest(unittest.TestCase):
    def check(self, workflows=None, root=GOOD_ROOT, app=GOOD_APP):
        return module.validate(workflows if workflows is not None else
                               {name: GOOD_WORKFLOW for name in module.WORKFLOWS},
                               root, app)

    def test_all_explicit_fixed_pins_pass(self):
        self.assertEqual([], self.check())

    def test_missing_build_workflow_fails(self):
        self.assertTrue(self.check(workflows={}))

    def test_missing_jdk_pin_fails(self):
        bad = GOOD_WORKFLOW.replace('java-version: "17"', "")
        self.assertTrue(self.check(workflows={name: bad for name in module.WORKFLOWS}))

    def test_jdk_drift_fails(self):
        bad = GOOD_WORKFLOW.replace('java-version: "17"', 'java-version: "21"')
        self.assertTrue(self.check(workflows={name: bad for name in module.WORKFLOWS}))

    def test_gradle_drift_fails(self):
        bad = GOOD_WORKFLOW.replace('gradle-version: "9.3.1"', 'gradle-version: "9.4"')
        self.assertTrue(self.check(workflows={name: bad for name in module.WORKFLOWS}))

    def test_audited_immutable_gradle_and_jdk_action_revisions_pass(self):
        reviewed = GOOD_WORKFLOW.replace(
            "gradle/actions/setup-gradle@v4",
            "gradle/actions/setup-gradle@ed408507eac070d1f99cc633dbcf757c94c7933a"
        ).replace(
            "actions/setup-java@v4",
            "actions/setup-java@cf277c60eb25467037889841efdb72551f06f6c3"
        )
        self.assertEqual([], self.check(
            workflows={name: reviewed for name in module.WORKFLOWS}
        ))

    def test_reviewed_action_reference_cannot_be_spoofed_in_comment(self):
        bad = GOOD_WORKFLOW.replace(
            "uses: gradle/actions/setup-gradle@v4",
            "uses: attacker/install@v1 # gradle/actions/setup-gradle@v4"
        )
        self.assertTrue(self.check(
            workflows={name: bad for name in module.WORKFLOWS}
        ))

    def test_action_reference_must_be_complete_not_sha_prefix(self):
        bad = GOOD_WORKFLOW.replace(
            "actions/setup-java@v4",
            "actions/setup-java@cf277c60eb25467037889841efdb72551f06f6c3BAD"
        )
        self.assertTrue(self.check(
            workflows={name: bad for name in module.WORKFLOWS}
        ))

    def test_unreviewed_action_sha_fails(self):
        unreviewed = GOOD_WORKFLOW.replace(
            "gradle/actions/setup-gradle@v4", "gradle/actions/setup-gradle@" + "a" * 40
        ).replace("actions/setup-java@v4", "actions/setup-java@" + "b" * 40)
        self.assertTrue(self.check(
            workflows={name: unreviewed for name in module.WORKFLOWS}
        ))

    def test_missing_gradle_action_fails(self):
        bad = GOOD_WORKFLOW.replace('gradle/actions/setup-gradle@v4', 'some/other-action@v4')
        self.assertTrue(self.check(workflows={name: bad for name in module.WORKFLOWS}))

    def test_unverified_wrapper_invocation_fails(self):
        bad = GOOD_WORKFLOW.replace('run: gradle ', 'run: ./gradlew ')
        self.assertTrue(self.check(workflows={name: bad for name in module.WORKFLOWS}))

    def test_dynamic_plugin_version_fails(self):
        self.assertTrue(self.check(root=GOOD_ROOT.replace('"9.1.1"', '"9.+"')))

    def test_dynamic_jni_version_fails(self):
        self.assertTrue(self.check(app=GOOD_APP.replace('"2.1.0-39"', '"latest.release"')))

    def test_duplicate_plugin_pin_fails(self):
        self.assertTrue(self.check(root=GOOD_ROOT.replace("plugins {", '''plugins {
    id("com.android.application") version "9.1.1" apply false''')))

    def test_dynamic_dependency_string_fails(self):
        self.assertTrue(self.check(app=GOOD_APP + '\nimplementation("example:unsafe:+")'))

    def test_bom_managed_unversioned_module_is_allowed(self):
        self.assertEqual([], self.check(app=GOOD_APP + '\nimplementation("androidx.compose.material3:material3")'))

    def test_the_wrapper_in_this_repository_is_the_reviewed_one(self):
        folder = SCRIPT.parents[1] / "gradle/wrapper"
        properties = (folder / "gradle-wrapper.properties").read_text()
        jar = (folder / "gradle-wrapper.jar").read_bytes()
        self.assertEqual([], module.validate_wrapper(properties, jar))
        self.assertTrue(module.validate_wrapper(properties, jar + b"x"))
        self.assertTrue(module.validate_wrapper(properties.replace("9.3.1", "9.3.2"), jar))
        self.assertTrue(module.validate_wrapper(properties.replace("services.gradle.org", "example.org"), jar))
        self.assertTrue(module.validate_wrapper(
            "\n".join(line for line in properties.splitlines() if "Sha256" not in line), jar))

    def test_dependency_checksums_cannot_be_switched_off(self):
        good = (SCRIPT.parents[1] / "gradle/verification-metadata.xml").read_text()
        self.assertEqual([], module.validate_verification(good))
        self.assertTrue(module.validate_verification(good.replace("<verify-metadata>true", "<verify-metadata>false")))
        self.assertTrue(module.validate_verification(
            good.replace("</configuration>", '<trusted-artifacts><trust group="com.example"/></trusted-artifacts></configuration>')))
        self.assertTrue(module.validate_verification("<verify-metadata>true</verify-metadata>"))


if __name__ == "__main__":
    unittest.main()

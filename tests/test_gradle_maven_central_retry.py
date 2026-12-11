"""Exercise the exact dependency failure that may retry an Android APK build."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "tools/retry_gradle_maven_central_429.sh"
MAVEN_FAILURE = (
    "Could not HEAD 'https://repo.maven.apache.org/maven2/group/library/1/library-1.jar'. "
    "Received status code 429 from server: Too Many Requests"
)
TASKS = ("--no-daemon", ":app:assembleDebug", ":app:assembleDebugAndroidTest")


class GradleMavenCentralRetryTest(unittest.TestCase):
    def invoke(self, first_status, first_output, second_status=0):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            gradle = root / "gradle"
            gradle.write_text("""#!/usr/bin/env bash
printf 'gradle %s\n' "$*" >> "$RETRY_TEST_CALLS"
if [[ ! -e "$RETRY_TEST_FIRST" ]]; then
  touch "$RETRY_TEST_FIRST"
  printf '%s\n' "$RETRY_TEST_OUTPUT" >&2
  exit "$RETRY_TEST_FIRST_STATUS"
fi
exit "$RETRY_TEST_SECOND_STATUS"
""")
            sleep = root / "sleep"
            sleep.write_text("""#!/usr/bin/env bash
printf 'sleep %s\n' "$*" >> "$RETRY_TEST_CALLS"
""")
            for executable in (gradle, sleep):
                executable.chmod(0o700)
            calls = root / "calls"
            env = dict(
                os.environ, PATH=f"{temp}:{os.environ['PATH']}",
                RETRY_TEST_CALLS=str(calls), RETRY_TEST_FIRST=str(root / "first"),
                RETRY_TEST_OUTPUT=first_output, RETRY_TEST_FIRST_STATUS=str(first_status),
                RETRY_TEST_SECOND_STATUS=str(second_status),
            )
            result = subprocess.run(
                ["bash", str(SCRIPT), *TASKS], env=env, capture_output=True, text=True, timeout=5,
            )
            return result, calls.read_text().splitlines()

    def test_success_and_unrelated_failures_never_retry(self):
        for status, output in (
            (0, MAVEN_FAILURE),
            (17, "Kotlin compile failed"),
            (18, MAVEN_FAILURE.replace("repo.maven.apache.org", "example.invalid")),
            (19, MAVEN_FAILURE.replace("429", "403")),
        ):
            with self.subTest(status=status):
                result, calls = self.invoke(status, output)
                self.assertEqual(status, result.returncode)
                self.assertEqual(["gradle " + " ".join(TASKS)], calls)

    def test_combined_direct_build_reuses_the_existing_bounded_dependency_policy(self):
        workflow = (SCRIPT.parents[1] /
                    ".github/workflows/installed-combined-two-servers.yml").read_text()
        build = ('      - name: Build app and instrumentation APKs\n'
                 '        if: ${{ !inputs.same_run_apks && (github.event_name != '
                 "'workflow_dispatch' || !inputs.apk_run_id) }}\n"
                 '        run: bash tools/retry_gradle_maven_central_429.sh '
                 '--no-daemon :app:assembleDebug :app:assembleDebugAndroidTest\n')
        self.assertEqual(1, workflow.count(build))
        # A verified shared artifact remains the first choice; never build it again.
        self.assertNotIn('run: gradle --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest',
                         workflow)

    def test_retries_only_once_and_retains_original_failure(self):
        for final_status in (0, 21):
            with self.subTest(final_status=final_status):
                result, calls = self.invoke(20, MAVEN_FAILURE, final_status)
                self.assertEqual(final_status, result.returncode)
                build = "gradle " + " ".join(TASKS)
                self.assertEqual([build, "sleep 30", build], calls)
                self.assertIn(MAVEN_FAILURE, result.stdout)
                self.assertIn("::warning::", result.stdout)

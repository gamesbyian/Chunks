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


class MagnetRestoredCachePilotTests(unittest.TestCase):
    def invoke(self, mode, *, event="pull_request", disposable="1", public="0", exit_status=0):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            fake = root / "gradle"
            fake.write_text('#!/usr/bin/env bash\nprintf "%s\\n" "$@" > "$CALLS"\nexit "$STATUS"\n')
            fake.chmod(0o700)
            calls = root / "calls"
            env = dict(os.environ, PATH=f"{temp}:{os.environ['PATH']}", CALLS=str(calls),
                       STATUS=str(exit_status), CHUNKS_MAGNET_OFFLINE_PILOT=mode,
                       GITHUB_EVENT_NAME=event, CHUNKS_DISPOSABLE=disposable,
                       CHUNKS_PUBLIC_DISCOVERY=public)
            result = subprocess.run(
                ["bash", "tools/build_installed_magnet_apks.sh"],
                cwd=SCRIPT.parents[1], env=env, text=True, capture_output=True, timeout=5)
            return result, calls.read_text().splitlines() if calls.exists() else []

    def test_default_keeps_normal_build_and_offline_pilot_has_no_fallback(self):
        normal, args = self.invoke("0")
        self.assertEqual(0, normal.returncode)
        self.assertEqual(list(TASKS), args)
        for status in (0, 17):
            result, args = self.invoke("1", exit_status=status)
            self.assertEqual(status, result.returncode)
            self.assertEqual(["--offline", "--no-configuration-cache", "--init-script",
                              "tools/ci_magnet_dependency_probe.init.gradle",
                              ":app:chunksMagnetDependencyWitness", *TASKS], args)
            self.assertIn("offline-restored-debug", result.stdout)
            self.assertNotIn("Retrying", result.stdout)

    def test_armed_pilot_refuses_live_public_manual_and_malformed_scopes(self):
        for mode, event, disposable, public in (
            ("1", "workflow_dispatch", "1", "0"),
            ("1", "pull_request", "0", "0"),
            ("1", "pull_request", "1", "1"),
            ("invalid", "pull_request", "1", "0"),
        ):
            result, args = self.invoke(mode, event=event, disposable=disposable, public=public)
            self.assertEqual(2, result.returncode)
            self.assertEqual([], args)

    def test_workflow_arms_only_fixed_same_repo_pr_and_keeps_actual_install_gate(self):
        workflow = (SCRIPT.parents[1] / ".github/workflows/installed-rtorrent-magnets.yml").read_text()
        self.assertIn("github.event_name == 'pull_request' && github.event.pull_request.head.repo.full_name == github.repository", workflow)
        self.assertIn("CI-MAGNET-DEPENDENCY-PILOT: offline-restored-debug", workflow)
        self.assertIn("run: bash tools/build_installed_magnet_apks.sh", workflow)
        self.assertIn("script: bash tools/installed_rtorrent_with_optional_media.sh", workflow)
        self.assertIn("CHUNKS_MAGNET_APK_BUILD_OUTCOME: ${{ steps.magnet_apk_build.outcome }}", workflow)

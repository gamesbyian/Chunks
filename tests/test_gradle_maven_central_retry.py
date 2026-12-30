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
INSTALLED_BUILD = SCRIPT.with_name("build_installed_debug_apks.sh")


class GradleMavenCentralRetryTest(unittest.TestCase):
    def invoke(self, first_status, first_output, second_status=0, always=False, simulate_valid_pins=False,
               installed=False, installed_args=()):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            gradle = root / "gradle"
            gradle.write_text("""#!/usr/bin/env bash
printf 'gradle %s\n' "$*" >> "$RETRY_TEST_CALLS"
if [[ -n "${RETRY_TEST_ALWAYS:-}" || ! -e "$RETRY_TEST_FIRST" ]]; then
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
            curl = root / "curl"
            curl.write_text("""#!/usr/bin/env bash
echo 'mirror' >> "$RETRY_TEST_CALLS"
printf 'wrong bytes' > "${!#}"
""")
            for executable in (gradle, sleep, curl):
                executable.chmod(0o700)
            if simulate_valid_pins:
                verifier = root / "sha256sum"
                verifier.write_text("""#!/usr/bin/env bash
while read -r digest artifact; do
  [[ ${#digest} == 64 && -f "$artifact" ]] || exit 1
done
""")
                verifier.chmod(0o700)
            calls = root / "calls"
            env = dict(
                os.environ, PATH=f"{temp}:{os.environ['PATH']}",
                RETRY_TEST_CALLS=str(calls), RETRY_TEST_FIRST=str(root / "first"),
                RETRY_TEST_OUTPUT=first_output, RETRY_TEST_FIRST_STATUS=str(first_status),
                RETRY_TEST_SECOND_STATUS=str(second_status),
            )
            if always:
                env["RETRY_TEST_ALWAYS"] = "1"
            result = subprocess.run(
                ["bash", str(INSTALLED_BUILD), *installed_args] if installed else ["bash", str(SCRIPT), *TASKS],
                env=env, capture_output=True, text=True, timeout=5,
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

    def test_installed_apk_pair_keeps_compiler_budget_and_exact_dependency_retry(self):
        result, calls = self.invoke(17, "Kotlin compile failed", installed=True)
        self.assertEqual(17, result.returncode)
        build = "gradle " + " ".join((*TASKS, "-Pkotlin.daemon.jvmargs=-Xmx6g", "--max-workers=2"))
        self.assertEqual([build], calls)
        result, calls = self.invoke(17, MAVEN_FAILURE, installed=True)
        self.assertEqual(0, result.returncode)
        self.assertEqual([build, "sleep 30", build], calls)

    def test_combined_direct_build_reuses_the_existing_bounded_dependency_policy(self):
        workflow = (SCRIPT.parents[1] /
                    ".github/workflows/installed-combined-two-servers.yml").read_text()
        build = ('      - name: Build app and instrumentation APKs\n'
                 '        if: ${{ !inputs.same_run_apks && (github.event_name != '
                 "'workflow_dispatch' || !inputs.apk_run_id) }}\n"
                 '        run: bash tools/build_installed_debug_apks.sh\n')
        self.assertEqual(1, workflow.count(build))
        # A verified shared artifact remains the first choice; never build it again.
        self.assertNotIn('run: gradle --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest',
                         workflow)

    def test_installed_comparison_keeps_its_dependency_report_on_the_shared_build(self):
        report = ("--init-script", "tools/android_runtime_compatibility.init.gradle", ":app:dependencyInsight",
                  "--configuration", "debugAndroidTestRuntimeClasspath", "--dependency", "espresso-core")
        result, calls = self.invoke(0, "", installed=True, installed_args=report)
        self.assertEqual(0, result.returncode)
        self.assertEqual(["gradle " + " ".join((TASKS[0], *report, *TASKS[1:], "-Pkotlin.daemon.jvmargs=-Xmx6g",
                                                "--max-workers=2"))], calls)

    def test_json_fallback_scopes_version_and_rejects_unverified_bytes(self):
        for version in ("20240303", "20240304"):
            failure = MAVEN_FAILURE.replace("group/library/1/library-1.jar",
                                            f"org/json/json/{version}/json-{version}.pom")
            result, calls = self.invoke(20, failure, 21)
            self.assertEqual(21, result.returncode)
            build = "gradle " + " ".join(TASKS)
            attempted = ["mirror", "mirror"] if version == "20240303" else []
            self.assertEqual([build, *attempted, "sleep 30", build], calls)
            self.assertNotIn("Using verified", result.stdout)

    def test_sshj_fallback_rejects_bad_bytes_and_other_versions(self):
        for version in ("0.50.0", "0.50.1"):
            failure = MAVEN_FAILURE.replace("group/library/1/library-1.jar",
                f"com/hierynomus/sshj/{version}/sshj-{version}.pom")
            result, calls = self.invoke(20, failure, 21)
            self.assertEqual(21, result.returncode)
            build = "gradle " + " ".join(TASKS)
            attempted = ["mirror"] * 3 if version == "0.50.0" else []
            self.assertEqual([build, *attempted, "sleep 30", build], calls)
            self.assertNotIn("Using verified", result.stdout)

    def test_sshj_transitive_throttle_requires_exact_versions_and_pinned_parent_chain(self):
        for path in ("com/hierynomus/asn-one/0.8.0/asn-one-0.8.0.pom",
                     "org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.pom"):
            failure = MAVEN_FAILURE.replace("group/library/1/library-1.jar", path)
            result, calls = self.invoke(20, failure, simulate_valid_pins=True)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(7, calls.count("mirror"))
            for name in ("asn-one", "slf4j-api", "slf4j-parent", "slf4j-bom"):
                self.assertIn(f"/{name}.gradle", calls[-1])
            _, corrupt = self.invoke(20, failure)
            self.assertNotIn("--init-script", corrupt[-1])
            _, other = self.invoke(20, failure.replace("2.0.17", "2.0.18").replace("0.8.0", "0.8.1"))
            self.assertNotIn("mirror", other)

    def test_bc_bom_429_only_uses_matching_metadata(self):
        failure = MAVEN_FAILURE.replace("group/library/1/library-1.jar",
            "org/bouncycastle/bc-jdk18on-bom/1.85/bc-jdk18on-bom-1.85.pom")
        _, calls = self.invoke(20, failure, simulate_valid_pins=True)
        self.assertIn("/bc-jdk18on-bom.gradle", calls[-1])
        _, corrupt = self.invoke(20, failure)
        self.assertNotIn("--init-script", corrupt[-1])
        _, unknown = self.invoke(20, failure.replace("1.85", "1.84"))
        self.assertNotIn("mirror", unknown)

    def test_roborazzi_family_stops_on_bad_bytes_and_ignores_other_versions(self):
        for module in ("roborazzi", "roborazzi-core-android", "roborazzi-compose"):
            for version in ("1.77.0", "1.77.1"):
                with self.subTest(module=module, version=version):
                    failure = MAVEN_FAILURE.replace("group/library/1/library-1.jar",
                        f"io/github/takahirom/roborazzi/{module}/{version}/{module}-{version}.aar")
                    result, calls = self.invoke(20, failure, 21)
                    self.assertEqual(21, result.returncode)
                    build = "gradle " + " ".join(TASKS)
                    attempted = ["mirror"] * 3 if version == "1.77.0" else []
                    self.assertEqual([build, *attempted, "sleep 30", build], calls)
                    self.assertNotIn("Using verified", result.stdout)

    def test_test_classpath_staging_requires_exact_coordinate_and_valid_bytes(self):
        for group, name, version in (("org/robolectric", "robolectric", "4.17"),
                                     ("org/robolectric", "shadows-framework", "4.17"),
                                     ("org/robolectric", "junit", "4.17"),
                                     ("org/robolectric", "resources", "4.17"),
                                     ("org/robolectric", "sandbox", "4.17"),
                                     ("org/robolectric", "nativeruntime", "4.17"),
                                     ("org/robolectric", "utils-reflector", "4.17"),
                                     ("com/dropbox/differ", "differ-jvm", "0.3.0")):
            for variant in (version, version + ".1"):
                with self.subTest(name=name, version=variant):
                    failure = MAVEN_FAILURE.replace("group/library/1/library-1.jar",
                        f"{group}/{name}/{variant}/{name}-{variant}.jar")
                    result, calls = self.invoke(20, failure, 21)
                    self.assertEqual(21, result.returncode)
                    self.assertEqual(3 if variant == version else 0, calls.count("mirror"))
                    self.assertNotIn("Using verified", result.stdout)

    def test_one_roborazzi_throttle_stages_other_observed_blockers_before_next_attempt(self):
        failure = MAVEN_FAILURE.replace("group/library/1/library-1.jar",
            "io/github/takahirom/roborazzi/roborazzi/1.77.0/roborazzi-1.77.0.aar")
        result, calls = self.invoke(20, failure, simulate_valid_pins=True)
        self.assertEqual(0, result.returncode, result.stderr)
        fixtures = ("roborazzi", "roborazzi-core-android", "roborazzi-compose", "differ-jvm",
                    "robolectric", "shadows-framework", "junit", "resources", "sandbox", "utils-reflector",
                    "plugins-maven-dependency-resolver", "nativeruntime")
        self.assertEqual(sum(2 if name == "plugins-maven-dependency-resolver" else 3 for name in fixtures),
                         calls.count("mirror"))
        self.assertEqual(len(fixtures), calls[-1].count("--init-script"))
        for name in fixtures:
            self.assertIn(f"/{name}.gradle", calls[-1])

    def test_only_pinned_error_prone_annotations_after_parent_verification(self):
        failure = MAVEN_FAILURE.replace("group/library/1/library-1.jar",
            "com/google/errorprone/error_prone_annotations/2.30.0/error_prone_annotations-2.30.0.jar")
        result, calls = self.invoke(20, failure, simulate_valid_pins=True)
        self.assertEqual(0, result.returncode)
        self.assertEqual(3, calls.count("mirror"))
        self.assertIn("/error_prone_parent.gradle", calls[-1])
        self.assertIn("/error_prone_annotations.gradle", calls[-1])
        _, corrupt = self.invoke(20, failure, 21)
        self.assertEqual(1, corrupt.count("mirror"))
        self.assertNotIn("--init-script", corrupt[-1])
        _, other = self.invoke(20, failure.replace("2.30.0", "2.30.1"))
        self.assertNotIn("mirror", other)

    def test_coroutines_bom_only_stages_exact_version_and_never_uses_corrupt_files(self):
        for version in ("1.8.1", "1.8.2"):
            failure = MAVEN_FAILURE.replace("group/library/1/library-1.jar",
                f"org/jetbrains/kotlinx/kotlinx-coroutines-bom/{version}/kotlinx-coroutines-bom-{version}.pom")
            result, calls = self.invoke(20, failure, 21)
            self.assertEqual(21, result.returncode)
            build = "gradle " + " ".join(TASKS)
            attempted = ["mirror"] if version == "1.8.1" else []
            self.assertEqual([build, *attempted, "sleep 30", build], calls)
            self.assertNotIn("Using verified", result.stdout)

    def test_coroutines_only_stages_exact_version_and_never_uses_corrupt_files(self):
        for version in ("1.8.1", "1.8.2"):
            failure = MAVEN_FAILURE.replace("group/library/1/library-1.jar",
                f"org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/{version}/kotlinx-coroutines-core-jvm-{version}.pom")
            result, calls = self.invoke(20, failure, 21)
            self.assertEqual(21, result.returncode)
            build = "gradle " + " ".join(TASKS)
            attempted = ["mirror"] * 3 if version == "1.8.1" else []
            self.assertEqual([build, *attempted, "sleep 30", build], calls)
            self.assertNotIn("Using verified", result.stdout)

    def test_persistent_rate_limit_backs_off_a_bounded_number_of_times(self):
        result, calls = self.invoke(22, MAVEN_FAILURE, always=True)
        self.assertEqual(22, result.returncode)
        build = "gradle " + " ".join(TASKS)
        self.assertEqual([build, "sleep 30", build, "sleep 90", build, "sleep 180", build], calls)

    def test_retries_after_rate_limit_and_retains_original_failure(self):
        for final_status in (0, 21):
            with self.subTest(final_status=final_status):
                result, calls = self.invoke(20, MAVEN_FAILURE, final_status)
                self.assertEqual(final_status, result.returncode)
                build = "gradle " + " ".join(TASKS)
                self.assertEqual([build, "sleep 30", build], calls)
                self.assertIn(MAVEN_FAILURE, result.stdout)
                self.assertIn("::warning::", result.stdout)


class TrustedMagnetCacheRefreshTests(unittest.TestCase):
    def test_same_cache_owner_has_distinct_main_build_only_check(self):
        workflow = (SCRIPT.parents[1] / ".github/workflows/installed-rtorrent-magnets.yml").read_text()
        self.assertIn("  installed-magnet-lifecycle:\n", workflow)
        self.assertIn("'magnet-dependency-cache-refresh' || 'installed-magnet-lifecycle'", workflow)
        self.assertIn("  push:\n    branches: [main]\n    paths:\n", workflow)
        self.assertIn("github.event_name == 'push' && github.ref == 'refs/heads/main'", workflow)
        self.assertIn("cache-read-only: ${{ github.event_name != 'push' || github.ref != 'refs/heads/main' }}", workflow)
        self.assertIn(":app:chunksMagnetDependencyWitness", workflow)
        push_paths = workflow.split("  push:\n", 1)[1].split("  workflow_dispatch:", 1)[0]
        self.assertNotIn(".github/workflows/installed-rtorrent-magnets.yml", push_paths)
        self.assertIn("tools/ci_magnet_dependency_probe.init.gradle", push_paths)
        self.assertIn("test \"$GITHUB_EVENT_NAME\" = push && test \"$GITHUB_REF\" = refs/heads/main", workflow)
        self.assertNotIn("CI-MAGNET-DEPENDENCY-PILOT", workflow)
        self.assertNotIn("gradle --offline", workflow)

    def test_cache_refresh_never_launches_fixture_install_cleanup_or_publication_steps(self):
        import re
        workflow = (SCRIPT.parents[1] / ".github/workflows/installed-rtorrent-magnets.yml").read_text()
        steps = re.split(r"(?m)(?=^      - name: |^      - uses: )", workflow)
        # Each current and future named step after the normal compile's source
        # check must explicitly exclude push. Check the two earlier peer starts too.
        protected = False
        seen = []
        for step in steps:
            match = re.match(r"      - name: ([^\n]+)", step)
            if not match:
                if protected:
                    self.fail("Unnamed post-build step has no explicit refresh exclusion")
                continue
            name = match[1]
            if name == "Require independently verified available original pieces before Add":
                protected = True
            if protected or name in ("Start genuine public-magnet metadata and payload peer",
                                     "Start disposable real rTorrent and SCGI proxy",
                                     "Reject a terminal source preparation failure before compile",
                                     "Compile the exact separately installable candidate and test APK"):
                self.assertIn("        if: github.event_name != 'push'", step, name)
                seen.append(name)
        self.assertIn("Installed production local and rTorrent source journeys with real peer pieces", seen)
        self.assertIn("Always create exact-source receipts and actual runner-derived JUnit", seen)
        self.assertIn("Retain independent peer counters and stop owned runner processes", seen)
        self.assertGreaterEqual(len(seen), 17)

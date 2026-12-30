"""Publishing debug APKs must be explicit, main-only and SHA-pinned."""
from pathlib import Path
import unittest
from tools.check_docs_dispatch_contract import event_filters

ROOT = Path(__file__).resolve().parents[1]
FILE = ROOT / ".github/workflows/publish-debug-apk.yml"
PINS = (
    "actions/checkout@11d5960a326750d5838078e36cf38b85af677262",
    "actions/setup-node@49933ea5288caeca8642d1e84afbd3f7d6820020",
    "actions/setup-java@cf277c60eb25467037889841efdb72551f06f6c3",
    "gradle/actions/setup-gradle@ed408507eac070d1f99cc633dbcf757c94c7933a",
)


class DebugPublicationTests(unittest.TestCase):
    def test_never_auto_publishes_on_push_or_pr(self):
        s = FILE.read_text()
        on = s.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
        self.assertEqual("  workflow_dispatch:", on.strip("\n"))
        self.assertIn("if: github.ref == 'refs/heads/main'", s)
        self.assertIn("cancel-in-progress: false", s)

    def test_publish_retire_serialize_across_different_commit_shas(self):
        s = FILE.read_text()
        # Two owner-dispatched builds at distinct SHAs must never publish and
        # delete each other's latest requested release concurrently.
        scope = s.split("\nconcurrency:\n", 1)[1].split("\njobs:", 1)[0]
        self.assertIn("  group: chunks-owner-debug-publication", scope)
        self.assertIn("  cancel-in-progress: false", scope)
        self.assertNotIn("github.sha", scope)
        self.assertNotIn("github.run_id", scope)
        self.assertIn('gh release delete "$obsolete"', s)
        self.assertLess(s.index('gh release create "$tag"'),
                        s.index('gh release delete "$obsolete"'))

    def test_no_privileged_token_in_build_environment(self):
        s = FILE.read_text()
        job_env = s.split("jobs:\n  publish:", 1)[1].split("    steps:", 1)[0]
        self.assertNotIn("GH_TOKEN", job_env)
        # Read/write credentials are only injected in the three explicit
        # main-only publication steps, never as job-level or PR credentials.
        authorized = {
            "Refuse duplicate debug release before Android SDK and Gradle",
            "Publish immutable pre-release assets inside this repository",
            "Retire superseded owner-test APK releases after successful publication",
        }
        steps = s.split("      - name: ")[1:]
        scoped = {step.split("\n", 1)[0]
                  for step in steps
                  if "GH_TOKEN: " + "$" + "{{ github.token }}" in step}
        self.assertEqual(authorized, scoped)
        self.assertIn("persist-credentials: false", s)

    def test_redundant_release_refused_before_sdk(self):
        s = FILE.read_text()
        self.assertLess(s.index("Refuse duplicate debug release"),
                        s.index("Test and build exact main checkout"))
        self.assertIn('gh release view "$tag"', s)
        self.assertIn('gh release create "$tag"', s)
        self.assertIn("sha256sum -c CHUNKS-BUILD-SHA256.txt", s)
        self.assertIn("chunks-preview.apk", s)
        self.assertLess(s.index('gh release create "$tag"'),
                        s.index('gh release list --repo "$GITHUB_REPOSITORY"'))
        self.assertIn('test("^android-debug-[0-9a-f]{12}$")', s)
        self.assertIn('gh release delete "$obsolete"', s)
        self.assertIn('"$obsolete" != "$current"', s)
        self.assertNotIn("actions/upload-artifact@", s)

    def test_distributable_apks_require_pinned_isolated_worker_before_publication(self):
        for workflow, invocations in ((FILE, 2), (FILE.with_name("release-apk.yml"), 2)):
            with self.subTest(workflow=workflow.name):
                source = workflow.read_text()
                self.assertIn("ref: cacdcb8cbe1813b6151e3f92f2ccec7afe4d6a41", source)
                prepare = source.index("bash tools/build_rar_worker_overlay.sh build")
                self.assertLess(prepare, source.index("gradle --no-daemon"))
                # Signed release has a separate publication-only JVM test invocation and one APK build.
                self.assertEqual(invocations, source.count(
                    '-Pchunks.archiveDistribution=true -PchunksArchiveWorkerOverlay="$RUNNER_TEMP/chunks-rar-worker"'))
                self.assertNotIn("chunksArchiveTestJni", source)
                verify = source.index("verify_native_dependency_notices.py --require-rar-worker")
                self.assertLess(source.rindex("gradle --no-daemon"), verify)
                self.assertLess(verify, source.index("sha256sum", verify))
                self.assertIn("zipalign", source[verify:])
        self.assertIn('for artifact in "$apk" app/build/outputs/apk/debug/chunks-preview.apk', FILE.read_text())

    def test_signed_owner_artifact_is_private_by_default(self):
        s = FILE.with_name("release-apk.yml").read_text()
        on = s.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
        self.assertIn("  workflow_dispatch:", on)
        self.assertNotIn("pull_request:", on)
        self.assertIn("  push:\n    branches: [main]\n    paths:\n      - 'docs/OWNER-APK-REQUEST.md'\n", on)
        self.assertNotIn("pull_request_target:", on)
        self.assertNotIn("schedule:", on)
        self.assertIn("      publish_prerelease:", on)
        self.assertIn("        type: boolean", on)
        self.assertIn("        default: false", on)
        self.assertIn("if: github.ref == 'refs/heads/main'", s)
        self.assertIn("github.actor == github.repository_owner", s)
        self.assertIn("Verify explicit merged owner build request before reading signing secrets", s)
        self.assertIn('git diff --name-only HEAD^ HEAD -- "$request"', s)
        self.assertLess(s.index("Verify explicit merged owner build request"), s.index("Validate signing secrets"))
        self.assertIn("CHUNKS_VERSION_CODE: " + "$" + "{{ github.run_number }}", s)
        self.assertIn("JVM tests for publication\n        if: github.event_name == 'workflow_dispatch' && inputs.publish_prerelease == true", s)
        self.assertIn("Publish immutable signed owner-update prerelease\n        if: github.event_name == 'workflow_dispatch' && inputs.publish_prerelease == true", s)
        self.assertIn("PUBLISH_PRERELEASE: " + "$" + "{{ github.event_name == 'workflow_dispatch' && inputs.publish_prerelease == true }}", s)
        self.assertEqual(1, s.count(":app:assembleRelease"))
        self.assertNotIn(":app:assembleDebug", s)
        self.assertIn('refusing incompatible Chunks update', s)
        self.assertIn('verify_release_apk_identity.py', s)
        self.assertLess(s.index("Verify signature, rename and write receipt"),
                        s.index("Publish immutable signed owner-update prerelease"))
        artifact = s.split("      - uses: actions/upload-artifact@", 1)[1]
        self.assertNotIn("if: github.event_name == 'workflow_dispatch' && inputs.publish_prerelease == true", artifact)
        self.assertIn("app/build/outputs/apk/release/chunks.apk", artifact)
        self.assertIn("CHUNKS-RELEASE-SHA256.txt", artifact)

    def test_reviewed_immutable_action_revisions(self):
        s = FILE.read_text()
        for action in PINS:
            with self.subTest(action=action):
                self.assertIn("uses: " + action, s)
        self.assertNotIn("uses: actions/checkout@v4", s)
        self.assertNotIn("uses: actions/upload-artifact@v4", s)

    def test_ci_self_change_is_tested_offline(self):
        s = (ROOT / ".github/workflows/documentation-validation.yml").read_text()
        for event in ("push", "pull_request"):
            paths = event_filters(s, event)
            self.assertIn('tests/test_ci_debug_publish_gate.py', paths)
            self.assertIn('.github/workflows/publish-debug-apk.yml', paths)
        self.assertIn("python3 -m unittest discover -s tests -p test_ci_debug_publish_gate.py", s)


if __name__ == "__main__":
    unittest.main()

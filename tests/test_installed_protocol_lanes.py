"""Offline controls for the sharded Universal Add acceptance contract."""
import re
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

from tools.interop.deluge_installed_failure_probe import daemon_exit_state, daemon_socket_state
from tools.verify_installed_protocol_lanes import LANES, verify

ROOT = Path(__file__).resolve().parents[1]
SHA = "a" * 40
TREE = "b" * 40


class LaneTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        for lane in LANES:
            self.receipt(lane)

    def receipt(self, lane, attempt=1):
        path = self.root / f"chunks-protocol-lane-{lane}-attempt-{attempt}"
        path.mkdir()
        for name, value in (("passed-lane", lane), ("source-sha", SHA), ("source-tree", TREE)):
            (path / name).write_text(value + "\n")
        (path / "installed-identity.txt").write_text(
            f"CHUNKS_PROTOCOL_SOURCE: commit={SHA} tree={TREE} package=io.github.gamesbyian.chunks version=0.1.0-dev+{SHA[:12]}\n"
            + "CHUNKS_INSTALLED_APK: matched size_bytes=42 sha256=" + "c" * 64 + "\n")
        (path / "installed-test-identity.txt").write_text(
            "CHUNKS_INSTALLED_APK: matched size_bytes=24 sha256=" + "d" * 64 + "\n")
        (path / "SHA256SUMS").write_text("c" * 64 + "  app.apk\n" + "d" * 64 + "  test.apk\n")
        return path

    def test_success_and_failed_job_only_rerun(self):
        self.receipt(LANES[0], 2)
        self.assertEqual({LANES[0]: 2, LANES[1]: 1, LANES[2]: 1},
                         verify(self.root, SHA, TREE, "success"))

    def test_newer_failed_attempt_cannot_be_hidden_by_old_success(self):
        path = self.receipt(LANES[0], 2)
        (path / "passed-lane").unlink()
        with self.assertRaises(OSError):
            verify(self.root, SHA, TREE, "success")

    def test_missing_lane_and_non_green_matrix(self):
        with self.assertRaises(ValueError):
            verify(self.root, SHA, TREE, "failure")
        (self.root / f"chunks-protocol-lane-{LANES[0]}-attempt-1").rename(
            self.root / f"chunks-protocol-lane-{LANES[1]}-attempt-2")
        with self.assertRaises(ValueError):
            verify(self.root, SHA, TREE, "success")

    def test_wrong_source_tree_or_installed_bytes_rejected(self):
        path = self.receipt(LANES[0], 2)
        (path / "source-tree").write_text("d" * 40 + "\n")
        with self.assertRaises(ValueError):
            verify(self.root, SHA, TREE, "success")
        (path / "source-tree").write_text(TREE + "\n")
        identity = path / "installed-identity.txt"
        identity.write_text(identity.read_text().replace("c" * 64, "e" * 64))
        with self.assertRaises(ValueError):
            verify(self.root, SHA, TREE, "success")

    def test_latest_lane_requires_its_own_test_apk_readback(self):
        path = self.receipt(LANES[1], 2)
        test = path / "installed-test-identity.txt"
        original = test.read_text()
        test.unlink()
        with self.assertRaises(OSError):
            verify(self.root, SHA, TREE, "success")
        for invalid in ("", original * 2, original.replace("24", "0"),
                        original.replace("d" * 64, "e" * 64)):
            test.write_text(invalid)
            with self.assertRaises(ValueError):
                verify(self.root, SHA, TREE, "success")
        # A matching manifest in a newer attempt cannot substitute a new pair.
        manifest = path / "SHA256SUMS"
        manifest.write_text(manifest.read_text().replace("d" * 64, "e" * 64))
        with self.assertRaises(ValueError):
            verify(self.root, SHA, TREE, "success")

    def test_consistent_but_wrong_test_bytes_cannot_pass_by_agreement(self):
        for path in self.root.iterdir():
            test = path / "installed-test-identity.txt"
            test.write_text(test.read_text().replace("d" * 64, "e" * 64))
        with self.assertRaises(ValueError):
            verify(self.root, SHA, TREE, "success")

    def test_app_receipt_cannot_double_as_test_receipt(self):
        for path in self.root.iterdir():
            app = (path / "installed-identity.txt").read_text().splitlines()[1]
            (path / "installed-test-identity.txt").write_text(app + "\n")
            manifest = path / "SHA256SUMS"
            manifest.write_text(manifest.read_text().replace("d" * 64, "c" * 64))
        with self.assertRaises(ValueError):
            verify(self.root, SHA, TREE, "success")

    def test_ordinary_and_paired_remote_use_only_their_own_producer(self):
        # Exercise the real staging commands without a device. Both inputs
        # exist so a stale file in the other directory cannot rescue a failure.
        runner = (ROOT / "tools/installed_protocol_client.sh").read_text()
        start = runner.index("\n", runner.index("source_tree=")) + 1
        end = runner.index('adb install -r "$app_apk"')
        stage = 'set -euo pipefail\n' + runner[start:end]
        ordinary = self.root / "protocol-apks"
        paired = self.root / "shared-installed-apks"
        out = self.root / "evidence"
        out.mkdir()
        manifests = {folder: f"{'c' * 64}  app.apk\n{ch * 64}  test.apk\n"
                     for folder, ch in ((ordinary, "d"), (paired, "e"))}
        for folder in manifests:
            folder.mkdir()
            (folder / "source-sha").write_text(SHA + "\n")
            (folder / "source-tree").write_text(TREE + "\n")
            (folder / "SHA256SUMS").write_text(manifests[folder])
        for scope, folder in (("", ordinary), ("remote", paired)):
            command = ['bash', '-c', stage]
            env = dict(RUNNER_TEMP=str(self.root), out=str(out), source_sha=SHA,
                       source_tree=TREE, CHUNKS_RUNTIME_SCOPE=scope)
            subprocess.run(command, env=env, cwd=self.root, check=True, timeout=5)
            self.assertEqual(manifests[folder], (out / "SHA256SUMS").read_text())
            for name in ("source-sha", "source-tree", "SHA256SUMS"):
                path = folder / name
                old = path.read_bytes()
                if name == "SHA256SUMS":
                    path.unlink()
                else:
                    path.write_text("f" * 40 + "\n")
                result = subprocess.run(command, env=env, cwd=self.root, capture_output=True, timeout=5)
                self.assertNotEqual(0, result.returncode, (scope, name))
                path.write_bytes(old)

    def test_workflow_and_script_preserve_all_journeys(self):
        workflow = (ROOT / ".github/workflows/installed-protocol-client.yml").read_text()
        runner = (ROOT / "tools/installed_protocol_client.sh").read_text()
        build = ("bash tools/retry_gradle_maven_central_429.sh --no-daemon "
                 ":app:assembleDebug :app:assembleDebugAndroidTest")
        self.assertEqual(1, workflow.count(build))
        self.assertLess(workflow.index("bash tools/install_android35_image_retry.sh"),
                        workflow.index("uses: reactivecircus/android-emulator-runner@v2"))
        self.assertIn("fail-fast: false", workflow)
        self.assertIn("if: inputs.artifact_name == ''", workflow)
        self.assertIn("inputs.artifact_name || (inputs.diagnostic_local_document && "
                      "'chunks-local-document-diagnostic-apks' || inputs.diagnostic_deluge_positive && "
                      "'chunks-deluge-positive-diagnostic-apks' || 'chunks-protocol-apks')", workflow)
        self.assertIn("sha256sum --strict --check SHA256SUMS", workflow)
        caller = (ROOT / ".github/workflows/native-add-instrumentation.yml").read_text()
        self.assertIn("artifact_name: ${{ needs.build-once.outputs.artifact-name }}", caller)
        self.assertIn("needs: [select, build-once]", caller)
        self.assertIn("needs: protocol-lane", workflow)
        self.assertIn("matrix.lane }}-attempt-", workflow)
        for lane in LANES:
            self.assertIn(lane, workflow)
            self.assertIn(lane + ")", runner)
        for kind in ("TRANSMISSION", "QBITTORRENT", "DELUGE"):
            self.assertEqual(1, runner.count("run_pair " + kind + " "))
        for call in ("run_rtorrent_faults", "run_rtorrent_death", "run_transmission_admission", "run_transmission_stop_death", "run_transmission_remove_death",
                     "run_local_add_death", "run_qbittorrent_mapping",
                     "bash tools/installed_external_document_process_loss.sh"):
            self.assertEqual(1, runner.count(call + " || failed=1"))

    def test_deluge_fixture_health_is_independent_of_successful_test_exit(self):
        workflow = (ROOT / ".github/workflows/real-client-interop.yml").read_text()
        runner = (ROOT / "tools/installed_protocol_client.sh").read_text()
        self.assertIn("broad-before --require-healthy", workflow)
        self.assertIn('broad-after --exit-status "$status" --require-healthy', workflow)
        self.assertIn('int(sys.argv[1]) == 0 and int(sys.argv[2]) == 0', workflow)
        self.assertIn("installed-fault-before", runner)
        phase = runner.split("run_one() {", 1)[1].split("\nrun_pair()", 1)[0]
        self.assertLess(phase.index("--require-healthy || return 1"),
                        phase.index("adb shell pm clear"))
        self.assertIn('--require-healthy || lifetime_status=$?', phase)
        self.assertIn('[ "$lifetime_status" -ne 0 ]', phase)
        self.assertLess(phase.index('[ "$outcome" = failed ]'), phase.index('[ "$lifetime_status" -ne 0 ]'))

    def test_one_lane_diagnosis_cannot_produce_the_full_campaign_receipt(self):
        workflow = (ROOT / ".github/workflows/installed-protocol-client.yml").read_text()
        self.assertIn("diagnostic_local_document:\n        description:", workflow)
        self.assertIn("type: boolean\n        default: false", workflow)
        self.assertIn("\'[\"local-document\"]\' || inputs.diagnostic_deluge_positive && "
                      "\'[\"deluge-positive\"]\' || "
                      "\'[\"transmission-rtorrent\",\"qbittorrent-deluge\",\"local-document\"]\'", workflow)
        self.assertIn("'chunks-protocol-diagnostic' || 'chunks-protocol-lane'", workflow)
        self.assertIn("if: always() && !inputs.diagnostic_local_document && !inputs.diagnostic_deluge_positive", workflow)
        self.assertIn("pattern: chunks-protocol-lane-*", workflow)
        self.assertIn('Select only one installed protocol diagnostic', workflow)
        runner = (ROOT / "tools/installed_protocol_client.sh").read_text()
        isolated = runner.rsplit("  deluge-positive)", 1)[1].split("  local-document)", 1)[0]
        self.assertIn('run_one DELUGE', isolated)
        self.assertIn("deluge positive || failed=1", isolated)
        self.assertNotIn("run_pair", isolated)
        self.assertNotIn("QBITTORRENT", isolated)
        self.assertIn('> "$out/passed-diagnostic"', runner)
        self.assertIn('--require-case "$class#$test_method"', runner)
        self.assertIn('installed-stage-log', runner)
        self.assertIn('chunks_protocol_diagnostic_stages authorized', runner)

    def test_pending_magnet_death_receipt_requires_restore_before_review_and_no_replay(self):
        runner = (ROOT / "tools/installed_protocol_client.sh").read_text()
        phase = runner.split("run_local_add_death() {", 1)[1].split("\n# Independent runners", 1)[0]
        self.assertIn('--require-case "$class#freshProcessCanReviewOriginalMagnetWithoutReplayingIt"', phase)
        self.assertIn('phase2_receipt_status=$?', phase)
        self.assertIn("grep -Fc 'exact-pending-job-restored-stopped-before-review'", phase)
        self.assertIn("grep -Fc 'fresh-review-without-replayed-add'", phase)
        self.assertNotIn('tail -80 "$after"', phase)
        witness = (ROOT / "app/src/androidTest/java/io/github/gamesbyian/chunks/LocalInstalledAddProcessDeathTest.kt").read_text()
        fresh = witness.split("fun freshProcessCanReviewOriginalMagnetWithoutReplayingIt()", 1)[1]
        self.assertLess(fresh.index("exact-pending-job-restored-stopped-before-review"),
                        fresh.index("ActivityScenario.launch"))
        self.assertIn("job.nativeReviewToken == token", fresh)
        self.assertIn("job.stopped", fresh)
        self.assertIn("owner.session.attemptedTicket == null", fresh)
        self.assertEqual(3, fresh.count("assertSameStoppedRegistration()") - 1)

    def test_mapping_method_has_a_dedicated_executed_case_without_a_broad_skip(self):
        exact = ("io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest#"
                 "qbittorrentDetailsVerifiesReadOnlyFolderAndRefusesChangedBytesAndRevokedGrant")
        for name in ("native_add_prebuilt.sh", "native_add_review.sh"):
            runner = (ROOT / "tools" / name).read_text()
            self.assertIn("qb_mapping='" + exact + "'", runner)
            self.assertIn(",$qb_mapping", runner)
        protocol = (ROOT / "tools/installed_protocol_client.sh").read_text()
        self.assertIn("phase=" + exact, protocol)
        self.assertIn('--require-case "$phase"', protocol)
        mapping = protocol.split("run_qbittorrent_mapping() {", 1)[1].split("\nfailed=0", 1)[0]
        self.assertEqual(1, mapping.count('--require-case "$phase"'))
        self.assertLess(mapping.index('--require-case "$phase"'),
                        mapping.index('abort_on_instrument_timeout "$status" "QBITTORRENT-mapping"'))
        self.assertIn("mapping_receipt_status=$?", mapping)
        self.assertIn('[ "$mapping_receipt_status" -ne 0 ]', mapping)
        self.assertIn('! instrumentation_passed "$raw" 1', mapping)


if __name__ == "__main__":
    unittest.main()


class AssumptionSkipTests(unittest.TestCase):
    """A skipped or ignored installed test still prints OK (N tests); it is never a pass."""
    HELPER = ROOT / "tools" / "instrumentation_result.sh"
    USERS = ("installed_protocol_client.sh", "installed_combined_two_servers.sh",
             "installed_remote_delete_data.sh", "installed_partial_resume_death.sh")

    def run_helper(self, codes, summary="OK (1 test)", count=1):
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as raw:
            raw.write("".join(f"INSTRUMENTATION_STATUS_CODE: {c}\r\n" for c in codes) + f"\r\n{summary}\r\n")
        self.addCleanup(Path(raw.name).unlink)
        return subprocess.run(["bash", "-c", f'source "{self.HELPER}"; instrumentation_passed "{raw.name}" {count}']).returncode

    def test_only_the_exact_executed_count_passes(self):
        self.assertEqual(0, self.run_helper([1, 0]))
        self.assertEqual(0, self.run_helper([1, 0, 1, 0], "OK (2 tests)", 2))
        self.assertNotEqual(0, self.run_helper([1, -4]), "assumption skip")
        self.assertNotEqual(0, self.run_helper([1, -3]), "ignored")
        self.assertNotEqual(0, self.run_helper([1, 0], "OK (2 tests)", 1), "wrong count")
        self.assertNotEqual(0, self.run_helper([1, 0], "OK (12 tests)", 1), "prefix count")
        self.assertNotEqual(0, self.run_helper([1, -2], "FAILURES!!!"))

    def test_installed_scripts_never_accept_a_bare_ok_summary(self):
        import re
        for name in self.USERS:
            text = (ROOT / "tools" / name).read_text(encoding="utf-8")
            self.assertIn('source "$(dirname "$0")/instrumentation_result.sh"', text, name)
            self.assertIn("instrumentation_passed ", text, name)
            # Only phase-1 kill checks may look for OK, and only as a failure signal.
            for line in text.splitlines():
                if re.search(r"grep -q '\^OK \(", line):
                    self.assertNotIn("!", line.split("grep")[0], (name, line))


class EarlyExitPipeTests(unittest.TestCase):
    """Under pipefail, a large producer piped straight into an early-exiting
    reader (grep -m1/-q, head) fails with 141 whenever the reader exits first.
    Installed scripts capture such output whole, then filter (#2117)."""
    PRODUCERS = ("dumpsys", "dump badging", "logcat -d", "pm list")
    READERS = re.compile(r"\|\s*(grep\s+-m\s*1|grep\s+-[a-zA-Z]*q|head\b)")

    def test_no_large_producer_feeds_an_early_exit_reader(self):
        offenders = []
        for script in sorted((ROOT / "tools").glob("*.sh")):
            text = script.read_text(encoding="utf-8")
            if "pipefail" not in text:
                continue
            for number, line in enumerate(text.splitlines(), 1):
                code = line.split("#", 1)[0]
                if "|| true" in code or "<<<" in code:
                    continue
                if any(p in code for p in self.PRODUCERS) and self.READERS.search(code):
                    first_pipe = code.index("|")
                    if any(p in code[:first_pipe] for p in self.PRODUCERS):
                        offenders.append(f"{script.name}:{number}: {line.strip()}")
        self.assertEqual([], offenders)


class DelugeFailureProbeTests(unittest.TestCase):
    def test_reports_only_the_primary_daemon_exit_receipt(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "process.log"
            self.assertEqual(daemon_exit_state(log), "UNOBSERVED")
            log.write_bytes(
                b"secret from a runner error\n" * 300
                + b"CHUNKS_DELUGE_PROCESS: fixture=de2 exit_status=1\n"
                + b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=139\n"
            )
            self.assertEqual(daemon_exit_state(log), "139")
            with log.open("ab") as stream:
                stream.write(b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=0\n")
            self.assertEqual(daemon_exit_state(log), "AMBIGUOUS")

    def test_rejects_invalid_exit_status_and_trailing_content(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "process.log"
            log.write_bytes(
                b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=139 secret\n"
                b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=256\n"
            )
            self.assertEqual(daemon_exit_state(log), "UNOBSERVED")

    def test_reports_only_the_loopback_socket_state(self):
        with patch("tools.interop.deluge_installed_failure_probe.socket.create_connection") as connect:
            connect.return_value = MagicMock()
            self.assertEqual(daemon_socket_state(), "CONNECTED")
            connect.assert_called_once_with(("127.0.0.1", 58946), timeout=2)
            connect.side_effect = ConnectionRefusedError("private path")
            self.assertEqual(daemon_socket_state(), "REFUSED")
            connect.side_effect = TimeoutError("private path")
            self.assertEqual(daemon_socket_state(), "UNAVAILABLE")

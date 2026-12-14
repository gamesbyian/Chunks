"""Offline counterexamples for combined campaign publication; not device acceptance."""
import json
import os
import subprocess
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
from ci_failure_digest import make_digest
from finish_installed_magnet_evidence import required_journeys_verified, safe_failure_diagnostic


class InstalledJourneyGateTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.env = dict(GITHUB_SHA="a" * 40, GITHUB_RUN_ID="123", CHUNKS_HTTPS_ADD="1", CHUNKS_REAL_MEDIA="1")

    def receipt(self, path, suite, classname, method, skipped=False):
        xml = self.root / "actual.xml"
        xml.write_text('<testsuite tests="1" failures="0" errors="0" skipped="' + str(int(skipped)) +
                       '"><testcase classname="' + classname + '" name="' + method + '">' +
                       ('<skipped/>' if skipped else '') + '</testcase></testsuite>')
        data = make_digest([xml], "success", suite, self.env)
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(json.dumps(data))
        return target

    def local(self, **kw):
        return self.receipt("chunks-https-local-digest.json", "https-local",
                            "io.github.gamesbyian.chunks.HttpsLocalAddJourneyInstrumentedTest",
                            "fetchedHttpsTorrentUsesOneTimePlaceThenNextAddUsesUnchangedDefault", **kw)

    def media(self, phase):
        methods = (["phaseA_tvmazeConsentSelectionAndArtwork", "phaseA_musicbrainzSelectionAndArtwork", "phaseA_openlibrarySelectionAndArtwork"]
                   if phase == "a" else ["phaseB_tvmazeOfflineProcess", "phaseB_musicbrainzOfflineProcess", "phaseB_openlibraryOfflineProcess"])
        paths = [self.receipt("chunks-real-media/" + method + "-digest.json", "installed-real-media-" + method,
                            "io.github.gamesbyian.chunks.InstalledRealMediaInstrumentedTest", method) for method in methods]
        return paths[-1]

    def test_missing_local_and_media_cannot_publish_remote_only_success(self):
        self.assertFalse(required_journeys_verified(self.root, self.env))

    def test_online_success_does_not_replace_cold_offline_process(self):
        self.local(); self.media("a")
        self.assertFalse(required_journeys_verified(self.root, self.env))

    def test_all_seven_actual_same_source_journeys_pass(self):
        self.local(); self.media("a"); self.media("b")
        self.assertTrue(required_journeys_verified(self.root, self.env))

    def test_skipped_local_cannot_publish(self):
        self.local(skipped=True); self.media("a"); self.media("b")
        self.assertFalse(required_journeys_verified(self.root, self.env))

    def test_stale_source_or_other_run_cannot_be_reused(self):
        self.local(); self.media("a"); p = self.media("b")
        data = json.loads(p.read_text())
        for key, value in [("source_sha", "b" * 40), ("run_id", "different")]:
            changed = dict(data, **{key: value}); p.write_text(json.dumps(changed))
            self.assertFalse(required_journeys_verified(self.root, self.env))

    def test_extra_or_substituted_test_identity_is_rejected(self):
        self.local(); self.media("a"); p = self.media("b")
        data = json.loads(p.read_text()); data['test_cases'][0]['id_sha256'] = 'f' * 64
        p.write_text(json.dumps(data))
        self.assertFalse(required_journeys_verified(self.root, self.env))

    def test_missing_journey_is_named_even_when_remote_and_peer_passed(self):
        diagnostic = safe_failure_diagnostic({"runner": {"runner_finished": True, "failed_tests": 0}},
                                             True, True, journeys_verified=False)
        self.assertEqual("required-installed-journey-not-proven", diagnostic["reason"])

    def test_exhausted_read_only_rpc_is_a_safe_failure_stage_not_acceptance(self):
        diagnostic = safe_failure_diagnostic({
            "runner": {"failed_tests": 1, "runner_finished": True},
            "app_stage_evidence": ["place-ready", "read-only-exhausted"],
        }, peer_valid=True, control_preserved=True)
        self.assertEqual("android-test-failed", diagnostic["reason"])
        self.assertEqual("read-only-exhausted", diagnostic["last_ui_stage"])
        unsafe = safe_failure_diagnostic({
            "runner": {"failed_tests": 1},
            "app_stage_evidence": ["https://private/?passkey=SECRET"],
        }, peer_valid=True, control_preserved=True)
        self.assertEqual("none", unsafe["last_ui_stage"])
        self.assertNotIn("SECRET", str(unsafe))

    def test_magnet_without_requested_extra_journeys_is_unchanged(self):
        self.assertTrue(required_journeys_verified(self.root, dict(self.env, CHUNKS_HTTPS_ADD="0", CHUNKS_REAL_MEDIA="0")))



class HttpsLocalJourneyReceiptTests(unittest.TestCase):
    """Exercise the actual shell boundary, real parser and digest with disposable fake adb."""
    ROOT = Path(__file__).resolve().parents[1]
    CLASS = "io.github.gamesbyian.chunks.HttpsLocalAddJourneyInstrumentedTest"
    METHOD = "fetchedHttpsTorrentUsesOneTimePlaceThenNextAddUsesUnchangedDefault"
    WITNESS = ("CHUNKS_HTTPS_LOCAL verified=true received=16384 pieces_bytes=16384 "
               "complete=false default_preserved=true piece_sha256=" + "a" * 64 + "\n")

    def exercise(self, outcome, *, instrument_exit=0, witness=True, capture_exit=0):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            mock_bin = root / "bin"
            mock_bin.mkdir()
            raw = root / "raw"
            def event(code):
                return (f"INSTRUMENTATION_STATUS: class={self.CLASS}\n"
                        f"INSTRUMENTATION_STATUS: test={self.METHOD}\n"
                        "INSTRUMENTATION_STATUS: numtests=1\n"
                        f"INSTRUMENTATION_STATUS_CODE: {code}\n")
            raw.write_text(event(1) + (event(outcome) + "INSTRUMENTATION_CODE: -1\n"
                                       if outcome is not None else ""))
            (root / "witness").write_text(self.WITNESS if witness else "")
            adb = mock_bin / "adb"
            adb.write_text("""#!/usr/bin/env bash
case "$*" in
  'logcat -c') exit 0 ;;
  'shell am instrument '*) cat "$RUNNER_TEMP/raw"; exit "$TEST_INSTRUMENT_EXIT" ;;
  'logcat -d -b crash') exit 0 ;;
  'logcat -d -v raw -s ChunksHttps:I') cat "$RUNNER_TEMP/witness"; exit "$TEST_CAPTURE_EXIT" ;;
  'shell am force-stop '*) touch "$RUNNER_TEMP/force-stopped" ;;
  *) exit 99 ;;
esac
""")
            adb.chmod(0o755)
            script = (self.ROOT / "tools/installed_rtorrent_magnets.sh").read_text()
            # Execute the real HTTPS block only. No install, network, peer or
            # subsequent remote mutation is replaced by these offline controls.
            start = script.index('if [[ "
    unittest.main()
 + '{CHUNKS_HTTPS_ADD:-0}" = 1 ]]; then\n'
                                 "  milestone 'running production local HTTPS")
            end = script.index("\nmilestone 'starting Android instrumentation'", start)
            block = script[start:end]
            env = dict(os.environ, PATH=str(mock_bin) + os.pathsep + os.environ["PATH"],
                       RUNNER_TEMP=str(root), CHUNKS_HTTPS_ADD="1", CHUNKS_DISPOSABLE="1",
                       GITHUB_SHA="a" * 40, GITHUB_RUN_ID="123", GITHUB_RUN_ATTEMPT="2",
                       TEST_INSTRUMENT_EXIT=str(instrument_exit), TEST_CAPTURE_EXIT=str(capture_exit))
            env.pop("GITHUB_STEP_SUMMARY", None)
            result = subprocess.run(
                ["bash", "-c", "set -euo pipefail\nmilestone() { :; }\ntunnel() { :; }\n"
                 "candidate_package=io.github.gamesbyian.chunks.preview\n" + block],
                cwd=self.ROOT, env=env, text=True, capture_output=True, timeout=20)
            digest_path = root / "chunks-https-local-digest.json"
            self.assertTrue(digest_path.is_file(), result.stdout + result.stderr)
            return result, json.loads(digest_path.read_text()), (root / "force-stopped").exists()

    def test_failed_case_retains_red_source_bound_digest(self):
        result, digest, stopped = self.exercise(-2, witness=False)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual("failure", digest["reported_job_status"])
        self.assertEqual("test_assertion", digest["phase"])
        self.assertEqual(1, digest["junit"]["failed"])
        self.assertEqual("a" * 40, digest["source_sha"])
        self.assertEqual("2", digest["run_attempt"])
        self.assertFalse(stopped)

    def test_interruption_retains_original_status_without_inventing_execution(self):
        result, digest, stopped = self.exercise(None, instrument_exit=124, witness=False)
        self.assertEqual(124, result.returncode)
        self.assertEqual("failure", digest["reported_job_status"])
        self.assertFalse(digest["evidence_executed"])
        self.assertFalse(stopped)

    def test_missing_byte_witness_and_capture_failure_cannot_pass(self):
        for witness, capture_exit in [(False, 0), (True, 7)]:
            with self.subTest(witness=witness, capture_exit=capture_exit):
                result, digest, stopped = self.exercise(0, witness=witness, capture_exit=capture_exit)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual("failure", digest["reported_job_status"])
                self.assertEqual(1, digest["junit"]["executed"])
                self.assertFalse(stopped)

    def test_actual_success_still_requires_both_junit_and_byte_witness(self):
        result, digest, stopped = self.exercise(0)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual("success", digest["reported_job_status"])
        self.assertEqual(1, digest["junit"]["executed"])
        self.assertTrue(stopped)


if __name__ == '__main__':
    unittest.main()

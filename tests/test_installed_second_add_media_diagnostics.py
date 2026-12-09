"""#2118: a failing phase must still save its bounded diagnostic and receipts.

Under `set -e` the parser's nonzero exit for a failed test used to end the script
before the diagnostic line was saved, so recurrences carried no evidence. This runs
the script's real run_phase function against stub adb/curl and a failing raw stream.
"""
import json
import os
import re
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "tools" / "installed_second_add_media_consent.sh"
KLASS = "io.github.gamesbyian.chunks.InstalledSecondAddMediaConsentInstrumentedTest"


def raw_stream(method, outcome, message=""):
    head = (f"INSTRUMENTATION_STATUS: class={KLASS}\nINSTRUMENTATION_STATUS: test={method}\n"
            "INSTRUMENTATION_STATUS: numtests=1\nINSTRUMENTATION_STATUS_CODE: 1\n")
    tail = (f"INSTRUMENTATION_STATUS: class={KLASS}\nINSTRUMENTATION_STATUS: test={method}\n"
            "INSTRUMENTATION_STATUS: numtests=1\n")
    if message:
        tail += f"INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: {message}\n"
    tail += f"INSTRUMENTATION_STATUS_CODE: {outcome}\nINSTRUMENTATION_CODE: -1\n"
    return head + tail


class SecondAddMediaDiagnosticsTest(unittest.TestCase):
    def run_phase(self, method, raw, trace=""):
        text = SCRIPT.read_text()
        function = re.search(r"^run_phase\(\) \{.*?^\}\n", text, re.S | re.M).group(0)
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            bin_dir = tmp / "bin"
            bin_dir.mkdir()
            (tmp / "raw.txt").write_text(raw)
            (tmp / "trace.txt").write_text(trace)
            adb = (f"#!/bin/sh\nif [ \"$1\" = logcat ]; then cat '{tmp / 'trace.txt'}'; "
                   f"else cat '{tmp / 'raw.txt'}'; fi\n")
            for name, body in (("adb", adb),
                               ("curl", "#!/bin/sh\necho '{}'\n")):
                path = bin_dir / name
                path.write_text(body)
                path.chmod(path.stat().st_mode | stat.S_IEXEC)
            out, scratch = tmp / "out", tmp / "scratch"
            out.mkdir()
            scratch.mkdir()
            driver = (f"set -euo pipefail\npkg=io.github.gamesbyian.chunks\ncase_class={KLASS}\nrunner=r\ncert=c\ncounts=http://x/counts\n"
                      f"out='{out}'\nscratch='{scratch}'\n{function}\nrun_phase {method}\necho PHASE-RETURNED\n")
            result = subprocess.run(["bash", "-c", driver], cwd=ROOT, text=True, capture_output=True,
                                    env={**os.environ, "PATH": f"{bin_dir}:{os.environ['PATH']}"})
            files = {p.name: p.read_text() for p in out.iterdir()}
        return result, files

    def test_failed_phase_saves_diagnostic_and_receipts_then_still_fails(self):
        method = "phaseA_submitTwoSourcesAndRefreshInventory"
        message = ("Controlled first metadata request absent: sourceFetched=true online=true metered=false "
                   "powerSaver=false onlineConsent=true automatic=true showArtwork=true downloadArtwork=false "
                   "tvmazeEnabled=true localTransferPresent=true kind=TV_EPISODE")
        result, files = self.run_phase(method, raw_stream(method, -2, message))
        self.assertNotEqual(0, result.returncode, "a failed phase must fail the script")
        self.assertNotIn("PHASE-RETURNED", result.stdout)
        self.assertIn("CHUNKS_SECOND_ADD_MEDIA_PHASE_FAILED", result.stdout)
        self.assertIn("sourceFetched=true online=true", files[f"{method}-assertion.txt"])
        self.assertIn(f"{method}.xml", files, "JUnit receipt saved")
        self.assertIn(f"{method}-digest.json", files, "digest saved")
        self.assertEqual({}, json.loads(files[f"{method}-counts.json"]))
        _, with_extra = self.run_phase(method, raw_stream(method, -2, message + " token=private"))
        self.assertEqual("", with_extra[f"{method}-assertion.txt"])

    def test_stopped_registration_diagnostic_requires_an_exact_complete_line(self):
        method = "phaseB_restoredExclusionAndFreshPositiveControl"
        message = ("Controlled stopped Add was not observed: phase=READBACK_REQUIRED ticket=true native=MISSING "
                   "submitVisible=false continuationVisible=false reviewedSourceExact=true "
                   "submitEnabled=false visibleReason=PRIOR_NATIVE_ACTION")
        result, files = self.run_phase(method, raw_stream(method, -2, message).replace("\n", "\r\n"))
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(message + "\n", files[f"{method}-assertion.txt"])
        _, with_extra = self.run_phase(method, raw_stream(method, -2, message + " uri=private"))
        self.assertEqual("", with_extra[f"{method}-assertion.txt"])
        _, with_unknown_reason = self.run_phase(
            method, raw_stream(method, -2, message.replace("PRIOR_NATIVE_ACTION", "private-details")))
        self.assertEqual("", with_unknown_reason[f"{method}-assertion.txt"])

    def test_signed_share_review_diagnostic_is_saved_field_by_field(self):
        method = "sharedSignedLinkWaitsForReplacementAndExplicitFetch"
        message = ("Controlled HTTPS review was not retained: fixtureSourceRequests=0 "
                   "ownerHasAnyReviewedTorrent=false addFooterVisible=true sourceFieldVisible=true "
                   "intakeProblem=OFFLINE online=true metered=false")
        result, files = self.run_phase(method, raw_stream(method, -2, message))
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(message + "\n", files[f"{method}-assertion.txt"])

    def test_signed_share_line_with_unexpected_content_is_not_saved(self):
        method = "sharedSignedLinkWaitsForReplacementAndExplicitFetch"
        message = ("Controlled HTTPS review was not retained: fixtureSourceRequests=0 "
                   "ownerHasAnyReviewedTorrent=false addFooterVisible=true sourceFieldVisible=true "
                   "intakeProblem=https://example.com/signed.torrent?access=token online=true metered=false")
        _, files = self.run_phase(method, raw_stream(method, -2, message))
        self.assertEqual("", files[f"{method}-assertion.txt"])

    def test_network_precondition_lines_are_saved(self):
        method = "phaseA_submitTwoSourcesAndRefreshInventory"
        ok = "CHUNKS_SAFE_DIAG media-network-precondition unmetered initialMetered=true"
        bad = ("CHUNKS_SAFE_DIAG media-network-precondition initialOnline=true initialMetered=true "
               "online=false metered=true")
        _, files = self.run_phase(method, ok + "\n" + raw_stream(method, -2, "Environment precondition: x. " + bad))
        self.assertEqual(ok + "\n" + bad + "\n", files[f"{method}-assertion.txt"])

    def test_passing_phase_returns_normally(self):
        method = "phaseB_restoredExclusionAndFreshPositiveControl"
        result, files = self.run_phase(method, raw_stream(method, 0))
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("PHASE-RETURNED", result.stdout)
        self.assertEqual("", files[f"{method}-assertion.txt"])
        self.assertNotIn(f"{method}-admission.txt", files)

    def test_failure_keeps_only_the_latest_exact_callback_stages(self):
        method = "phaseB_restoredExclusionAndFreshPositiveControl"
        marker = f"CHUNKS_LOCAL_ADD_STAGE fixture-submit phase={method}\n"
        previous = ("CHUNKS_LOCAL_ADD_STAGE fixture-submit phase=phaseA_submitTwoSourcesAndRefreshInventory\n"
                    "CHUNKS_LOCAL_ADD_STAGE native-boundary-entered\n")
        trace = previous + marker + "CHUNKS_LOCAL_ADD_STAGE operation-started\n" + marker + (
            "CHUNKS_LOCAL_ADD_STAGE click-received\n"
            "CHUNKS_LOCAL_ADD_STAGE review-stale https://private.invalid\n"
            "CHUNKS_LOCAL_ADD_STAGE mutation-blocked\n")
        result, files = self.run_phase(method, raw_stream(method, -2), trace)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual("CHUNKS_LOCAL_ADD_STAGE click-received\n"
                         "CHUNKS_LOCAL_ADD_STAGE mutation-blocked\n", files[f"{method}-admission.txt"])
        self.assertNotIn("private.invalid", result.stdout + result.stderr)

        _, files = self.run_phase(method, raw_stream(method, -2), marker)
        self.assertEqual("CHUNKS_LOCAL_ADD_STAGE callback-not-observed\n", files[f"{method}-admission.txt"])
        _, files = self.run_phase(method, raw_stream(method, -2), previous)
        self.assertEqual("CHUNKS_LOCAL_ADD_STAGE fixture-submit-not-observed\n", files[f"{method}-admission.txt"])


if __name__ == "__main__":
    unittest.main()

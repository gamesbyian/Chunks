"""Guard genuine cross-UID first VIEW without a redundant task-destroying flag.

These static checks protect test routing only, not a claim of Android success.
The installed five-client campaign remains the actual behavioural oracle.
"""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class ForeignFirstViewHarnessContract(unittest.TestCase):
    def test_only_one_exact_launcher_preflight_precedes_first_cross_uid_view(self):
        source = (ROOT / "tools/installed_external_document_process_loss.sh").read_text()
        self.assertEqual(1, source.count("\nprepare_first_view_window ||"))
        self.assertLess(source.index('export ANDROID_SERIAL="$serial"'), source.index("adb shell pm clear"))
        self.assertLess(source.index("\nprepare_first_view_window ||"),
                        source.index('\nopen_source "--ez fixture_keep_task true" ||'))
        self.assertIn("native_atlas_launcher_anr.py --wait", source)
        self.assertIn('"$out/document-launcher-preflight.txt"', source)

    def test_first_view_preserves_real_task_with_one_preexisting_data_clear(self):
        source = (ROOT / "tools/installed_external_document_process_loss.sh").read_text()
        self.assertIn('adb shell pm clear --user 0 "$pkg"', source)
        self.assertIn('open_source "--ez fixture_keep_task true" ||', source)
        self.assertNotIn('\nopen_source ||', source)
        # The same original task and a different process must still be proved.
        for required in (
            'old_task="$(task_id)"',
            'old_pid="$(app_pid)"',
            'resume_saved_task "$old_task"',
            '[[ "$new_task" != "$old_task" ]]',
            '[[ "$new_pid" == "$old_pid" ]]',
            'open_source "--ez fixture_keep_task true" ||',
            'await_source_review ||',
        ):
            self.assertIn(required, source)
        self.assertIn('if ! await_source_review; then', source)
        self.assertIn('if ! await_text "$notice"; then', source)
        self.assertIn('diagnose_missing_interrupted_notice', source)
        self.assertIn('CHUNKS_DOCUMENT_RESTORE_DIAG:', source)
        # The actual content URI, UI XML, full logcat and signed source
        # must remain private even when a restored task fails.
        self.assertIn('sender_replayed=repeated-admission', source)
        self.assertIn('"$out/document-restored-diagnostic.txt"', source)

    def window_witness(self, windows, activities):
        source = (ROOT / "tools/installed_external_document_process_loss.sh").read_text()
        parser = source.split("<<'PY_FIRST_VIEW'\n", 1)[1].split("\nPY_FIRST_VIEW\n", 1)[0]
        with tempfile.TemporaryDirectory() as scratch:
            win = Path(scratch) / "windows"
            act = Path(scratch) / "activities"
            win.write_text(windows)
            act.write_text(activities)
            result = subprocess.run([sys.executable, "-c", parser, str(win), str(act),
                                     "io.github.gamesbyian.chunks"],
                                    capture_output=True, text=True, check=True)
        return dict(field.split("=", 1) for field in result.stdout.strip().split())

    def test_window_witness_distinguishes_exact_surface_and_activity(self):
        windows = (
            "  Window #0 Window{a u0 io.github.gamesbyian.chunks.test/.MainActivity}:\n"
            "    mHasSurface=true mDrawState=HAS_DRAWN mViewVisibility=0x0\n"
            "  Window #1 Window{b u0 io.github.gamesbyian.chunks/.MainActivity}:\n"
            "    mHasSurface=false mDrawState=DRAW_PENDING mViewVisibility=0x8\n"
            "    mObscured=true secret=private-document-uri\n"
            "  Window #2 Window{c u0 com.android.launcher/.Launcher}:\n"
            "    mHasSurface=true mDrawState=HAS_DRAWN\n"
        )
        activities = (
            "  * Hist #0: ActivityRecord{a u0 io.github.gamesbyian.chunks/.MainActivity t42}\n"
            "    state=RESUMED mVisibleRequested=true mClientVisible=false\n"
            "  * Hist #1: ActivityRecord{b u0 other.app/.Other t43}\n"
            "    state=STOPPED mVisibleRequested=false mClientVisible=true\n"
        )
        observed = self.window_witness(windows, activities)
        self.assertEqual({
            "window_count": "1", "has_surface": "false", "draw_state": "draw_pending",
            "view_visibility": "0x8", "obscured": "true", "activity_count": "1",
            "activity_state": "resumed", "visible_requested": "true",
            "client_visible": "false",
        }, observed)

    def test_window_witness_refuses_ambiguous_or_missing_fields(self):
        window = (
            "  Window #1 Window{b u0 io.github.gamesbyian.chunks/.MainActivity}:\n"
            "    mHasSurface=true mHasSurface=false mDrawState=private-document-uri\n"
        )
        observed = self.window_witness(window, "")
        self.assertEqual("1", observed["window_count"])
        self.assertEqual("unknown", observed["has_surface"])
        self.assertEqual("unknown", observed["draw_state"])
        self.assertEqual("0", observed["activity_count"])
        self.assertEqual("unknown", observed["activity_state"])
        observed = self.window_witness(window + window.replace("#1", "#2"), "")
        self.assertEqual("2", observed["window_count"])
        self.assertEqual("unknown", observed["has_surface"])
        observed = self.window_witness(window.replace("chunks/", "chunks.test/"), "")
        self.assertEqual("0", observed["window_count"])

    def test_window_witness_is_failure_only_and_precedes_diagnostic_focus(self):
        source = (ROOT / "tools/installed_external_document_process_loss.sh").read_text()
        start = source.index("diagnose_missing_source_review() {")
        witness = source.index("CHUNKS_DOCUMENT_WINDOW_DIAG:")
        focus = source.index('adb shell am task focus "$exact_task"', witness)
        self.assertLess(start, witness)
        self.assertLess(witness, focus)
        self.assertIn('if ! await_source_review; then\n  first_view_waiting=false\n  diagnose_missing_source_review\n  compare_sender_lifetime\n  fail ', source)
        self.assertIn('tee "$out/document-window-diagnostic.txt"', source)

    def first_failure(self, **inputs):
        source = (ROOT / "tools/installed_external_document_process_loss.sh").read_text()
        parser = source.split("<<'PY_FIRST_FAILURE'\n", 1)[1].split("\nPY_FIRST_FAILURE\n", 1)[0]
        with tempfile.TemporaryDirectory() as scratch:
            for name, value in inputs.items():
                (Path(scratch) / name).write_text(value)
            result = subprocess.run([sys.executable, "-c", parser, scratch, "io.github.gamesbyian.chunks"],
                                    capture_output=True, text=True, check=True)
        self.assertNotIn("private-document-uri", result.stdout)
        return dict(field.split("=", 1) for field in result.stdout.strip().split())

    def test_first_failure_retains_only_allowlisted_chronological_categories(self):
        observed = self.first_failure(**{
            "ui-probe.status": "1",
            "ui-probe.err": "ERROR: null root node returned private-document-uri",
            "focused-window.txt": "mTopFocusedDisplayId=0",
            "first-view-events.txt": (
                "x wm_create_activity: [0,x,41,io.github.gamesbyian.chunks.test/.Sender,private-document-uri]\n"
                "x wm_resume_activity: [0,x,42,io.github.gamesbyian.chunks/.MainActivity]\n"
                "x wm_finish_activity: [0,x,1,io.github.gamesbyian.chunks.unrelated/.Activity]\n"
                "x wm_finish_activity: [0,x,42,io.github.gamesbyian.chunks/.MainActivity]\n"
                "x am_proc_died: [0,123,io.github.gamesbyian.chunks,private-document-uri]\n"
                "x obscure_event: [io.github.gamesbyian.chunks,private-document-uri]\n"
            ),
            "first-view-crash.txt": "AndroidRuntime: Process: io.github.gamesbyian.chunks.test, PID: 89",
        })
        self.assertEqual("null-root", observed["uiautomator"])
        self.assertEqual("default", observed["focused_display"])
        self.assertEqual("1", observed["app_finishes"])
        self.assertEqual("1", observed["app_process_deaths"])
        self.assertEqual("not-observed", observed["app_crash"])
        self.assertEqual("wm_create_activity:external-sender,wm_resume_activity:chunks,"
                         "wm_finish_activity:chunks,am_proc_died:chunks", observed["recent"])

    def test_first_failure_distinguishes_missing_buffers_and_transport(self):
        observed = self.first_failure(**{
            "ui-probe.status": "255",
            "ui-probe.err": "adb: device offline",
            "focused-window.txt": "mTopFocusedDisplayId=1",
        })
        self.assertEqual("transport", observed["uiautomator"])
        self.assertEqual("non-default", observed["focused_display"])
        self.assertEqual("unavailable", observed["events"])
        self.assertEqual("unknown", observed["app_finishes"])
        self.assertEqual("unknown", observed["app_crash"])
        observed = self.first_failure(**{
            "ui-probe.status": "124",
            "first-view-crash.txt": "AndroidRuntime: Process: io.github.gamesbyian.chunks, PID: 89",
        })
        self.assertEqual("timeout", observed["uiautomator"])
        self.assertEqual("observed", observed["app_crash"])

    def test_first_failure_lifecycle_is_captured_before_focus_and_the_later_phase(self):
        source = (ROOT / "tools/installed_external_document_process_loss.sh").read_text()
        receipt = source.index("CHUNKS_DOCUMENT_FIRST_FAILURE:")
        self.assertLess(source.index("adb logcat -b main -b system -b events -b crash -c"),
                        source.index('open_source "--ez fixture_keep_task true" ||'))
        self.assertLess(source.index("adb logcat -b events -d -t 1800"), receipt)
        self.assertLess(source.index("adb logcat -b crash -d -t 300"), receipt)
        self.assertLess(receipt, source.index('adb shell am task focus "$exact_task"', receipt))
        self.assertIn('tee "$out/document-first-failure.txt"', source)

    def test_sender_retains_real_foreign_grant_and_bounded_task_flag(self):
        sender = (ROOT / "app/src/androidTest/java/io/github/gamesbyian/chunks/external/ExternalSourceSenderActivity.java").read_text()
        self.assertIn('Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION', sender)
        self.assertIn('getBooleanExtra("fixture_keep_task", false)', sender)
        self.assertIn('handoff.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);', sender)
        self.assertIn('handoff.setClipData(ClipData.newUri(', sender)
        self.assertIn('startActivity(handoff);', sender)

    def test_process_loss_sender_dispatches_once_from_a_focused_window(self):
        source = (ROOT / "tools/installed_external_document_process_loss.sh").read_text()
        self.assertIn('--ez fixture_wait_for_focus true', source)
        self.assertIn('CHUNKS_DOCUMENT_SENDER_FOCUS: first_view=%s', source)
        sender = (ROOT / "app/src/androidTest/java/io/github/gamesbyian/chunks/external/ExternalSourceSenderActivity.java").read_text()
        callback = sender.split("public void onWindowFocusChanged(boolean hasFocus) {", 1)[1].split(
            "private void dispatch(", 1)[0]
        self.assertIn('if (!hasFocus || handoffWhenFocused == null || isFinishing()) return;', callback)
        self.assertLess(callback.index('handoffWhenFocused = null;'), callback.index('dispatch(handoff);'))

    def test_sender_lifetime_comparison_cannot_pass_the_original_gate(self):
        source = (ROOT / "tools/installed_external_document_process_loss.sh").read_text()
        comparison = source.split("compare_sender_lifetime() {\n", 1)[1].split("\n}\n", 1)[0]
        self.assertIn('adb shell pm clear --user 0 "$pkg"', comparison)
        self.assertIn('open_source "--ez fixture_keep_task true --ez fixture_finish_after_stop true"', comparison)
        self.assertIn('original=failed finish_after_stop=', comparison)
        self.assertNotIn('passed-lane', comparison)
        sender = (ROOT / "app/src/androidTest/java/io/github/gamesbyian/chunks/external/ExternalSourceSenderActivity.java").read_text()
        self.assertIn('getBooleanExtra("fixture_finish_after_stop", false)', sender)
        self.assertIn('if (!finishAfterStop) finish();', sender)
        self.assertIn('if (finishAfterStop && !isFinishing()) finish();', sender)

    def test_late_launcher_wait_is_once_only_before_the_sender_view(self):
        source = (ROOT / "tools/installed_external_document_process_loss.sh").read_text()
        function = "observe_late_launcher_window() {" + source.split(
            "observe_late_launcher_window() {", 1)[1].split("\n}\n", 1)[0] + "\n}\n"
        xml = ('<hierarchy><node package="android" resource-id="android:id/alertTitle" '
               'text="Pixel Launcher isn\'t responding"/>'
               '<node package="android" resource-id="android:id/aerr_wait" text="Wait" '
               'clickable="true" bounds="[108,1137][960,1192]"/></hierarchy>')
        for condition, expected in (("awaiting-view", True), ("view-issued", False),
                                    ("restoring", False), ("dump-failed", False), ("wrong-app", False)):
            with self.subTest(condition=condition), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp)
                (path / "window.xml").write_text(xml if condition != "wrong-app" else xml.replace("Pixel Launcher", "Chunks"))
                (path / "ui-probe.status").write_text("1" if condition == "dump-failed" else "0")
                shell = r'''
set -euo pipefail
scratch=$1
out=$1
condition=$2
first_view_waiting=true
launcher_wait_tapped=false
if [[ "$condition" == restoring ]]; then first_view_waiting=false; fi
timeout() {
  shift
  if [[ "$2" == logcat ]]; then
    if [[ "$condition" == view-issued ]]; then printf '%s\n' 'CHUNKS_DOCUMENT_SENDER: foreground-view-dispatched'; fi
  else
    printf '%s\n' "$*" >> "$scratch/actions"
  fi
}
'''
                subprocess.run(["bash", "-c", shell + function +
                                "observe_late_launcher_window\nobserve_late_launcher_window\n", "probe", tmp, condition],
                               cwd=ROOT, check=True, capture_output=True, text=True)
                if expected:
                    self.assertEqual("adb shell input tap 534 1164\n", (path / "actions").read_text())
                    self.assertIn("overlay=late-wait-tapped", (path / "document-launcher-preflight.txt").read_text())
                else:
                    self.assertFalse((path / "actions").exists())


if __name__ == "__main__":
    unittest.main()

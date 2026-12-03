import unittest

from tools.classify_document_input_focus import classify


PACKAGE = "io.github.gamesbyian.chunks"
INPUT_DISPATCHER = """Input Dispatcher State:
  DispatchEnabled: true
  DispatchFrozen: false
  FocusedDisplayId: 0
  FocusedApplications:
    displayId=0, name='ActivityRecord{123 io.github.gamesbyian.chunks/.MainActivity}', dispatchingTimeout=5000ms
    displayId=5, name='ActivityRecord{234 com.other/.OtherActivity}', dispatchingTimeout=5000ms
  FocusedWindows:
    displayId=0, name='com.android.launcher3/.Launcher'
    displayId=5, name='io.github.gamesbyian.chunks.test/.ExternalSourceSenderActivity'
  FocusRequests:
    displayId=0, name='io.github.gamesbyian.chunks/.MainActivity' result='NOT_VISIBLE'
    displayId=5, name='com.other/.OtherActivity' result='OK'
  PointerCaptureRequest:
"""


class DocumentInputFocusTest(unittest.TestCase):
    def test_chooses_input_display_and_reports_requested_window_result(self):
        self.assertEqual(classify(INPUT_DISPATCHER, PACKAGE), {
            "display": "default", "dispatch_enabled": "true", "dispatch_frozen": "false",
            "window": "launcher", "application": "chunks",
            "requested_window": "chunks", "request_reason": "NOT_VISIBLE",
            "last_anr": "absent", "last_anr_application": "none",
        })
        alternate = classify(INPUT_DISPATCHER.replace("FocusedDisplayId: 0", "FocusedDisplayId: 5"), PACKAGE)
        self.assertEqual(alternate["display"], "non-default")
        self.assertEqual(alternate["window"], "external-sender")
        self.assertEqual(alternate["application"], "other")
        self.assertEqual(alternate["request_reason"], "OK")

    def test_returns_no_raw_window_names_and_refuses_duplicate_evidence(self):
        duplicate = INPUT_DISPATCHER.replace(
            "  FocusedWindows:", "  FocusedWindows:\n    displayId=0, name='Private screen name'")
        self.assertEqual(classify(duplicate, PACKAGE)["window"], "unknown")
        self.assertNotIn("Private screen name", str(classify(duplicate, PACKAGE)))
        unknown = classify(INPUT_DISPATCHER.replace("NOT_VISIBLE", "PRIVATE_MARKER"), PACKAGE)
        self.assertEqual(unknown["request_reason"], "unknown")
        self.assertNotIn("PRIVATE_MARKER", str(unknown))
        self.assertEqual(classify("", PACKAGE)["display"], "unknown")

    def test_explicitly_absent_window_differs_from_bad_or_missing_dump(self):
        result = classify("  FocusedDisplayId: 0\n  FocusedWindows: <none>\n", PACKAGE)
        self.assertEqual(result["window"], "none")
        self.assertEqual(result["application"], "unknown")


class LastAnrStateTest(unittest.TestCase):
    def test_reads_the_current_state_when_android_appends_the_last_anr_copy(self):
        # #2302: the appended copy repeated every field, so each one read as unknown.
        anr_copy = INPUT_DISPATCHER.replace(
            "Input Dispatcher State:", "\nInput Dispatcher State at time of last ANR:").replace(
            "io.github.gamesbyian.chunks/.MainActivity}", "com.android.launcher3/.Launcher}")
        result = classify(INPUT_DISPATCHER + anr_copy, PACKAGE)
        self.assertEqual(result["display"], "default")
        self.assertEqual(result["dispatch_enabled"], "true")
        self.assertEqual(result["window"], "launcher")
        self.assertEqual(result["application"], "chunks")
        self.assertEqual(result["request_reason"], "NOT_VISIBLE")
        self.assertEqual(result["last_anr"], "present")
        self.assertEqual(result["last_anr_application"], "launcher")
        self.assertNotIn("Launcher}", str(result))

    def test_a_duplicate_inside_the_current_state_is_still_refused(self):
        doubled = INPUT_DISPATCHER.replace("  DispatchEnabled: true\n", "  DispatchEnabled: true\n" * 2)
        self.assertEqual(classify(doubled, PACKAGE)["dispatch_enabled"], "unknown")

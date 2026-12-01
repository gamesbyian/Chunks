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

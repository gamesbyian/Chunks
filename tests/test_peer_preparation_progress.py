"""Fail-closed, no-secret diagnostics for slow disposable real-peer preparation."""
from pathlib import Path
import json
import ssl
import urllib.error
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
from peer_preparation_progress import (
    NAME, DebianMetadataReader, failure_kind, metadata_retry_delay,
    read_event, read_progress, write_event, write_progress,
)


class PeerPreparationProgressTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

    def test_only_fixed_milestones_are_reported(self):
        self.assertTrue(write_progress(self.root, "publisher-prefix", "magnet3"))
        self.assertEqual(("publisher-prefix", "magnet3"), read_progress(self.root))
        self.assertTrue(write_progress(self.root, "native-piece-check", "magnet0"))
        self.assertEqual(("native-piece-check", "magnet0"), read_progress(self.root))
        self.assertTrue(write_progress(self.root, "source-verified", "all"))
        self.assertEqual(("source-verified", "all"), read_progress(self.root))

    def test_never_persists_untrusted_uri_or_path(self):
        self.assertRaises(ValueError, write_progress, self.root,
                          "https://private.example/secret", "magnet")
        self.assertRaises(ValueError, write_progress, self.root,
                          "publisher-prefix", "../../secret")
        self.assertFalse((self.root / NAME).exists())

    def test_missing_directory_does_not_interrupt_source_preparation(self):
        # The diagnostic must remain best effort even if it cannot write a
        # milestone. Publisher/peer acceptance is owned by the real proof.
        missing = self.root / "not-created"
        self.assertFalse(write_progress(missing, "publisher-metainfo", "magnet"))
        self.assertIsNone(read_progress(missing))

    def test_corrupt_or_untrusted_readback_is_not_printable(self):
        path = self.root / NAME
        for raw in ('{"phase":"publisher-prefix","fixture":"../../secret"}',
                    '{"phase":"unknown","fixture":"magnet"}',
                    '{"phase":"publisher-prefix","fixture":"magnet","url":"private"}',
                    '{"phase":"publisher-prefix","fixture":"magnet"}' + "x" * 300,
                    "not json"):
            with self.subTest(raw=raw[:20]):
                path.write_text(raw)
                self.assertIsNone(read_progress(self.root))

    def test_missing_marker_is_safe_and_no_publisher_work_is_required(self):
        self.assertIsNone(read_progress(self.root))


    def test_metadata_retry_is_once_across_all_reads_and_keeps_original_failure(self):
        env = {"GITHUB_SHA": "a" * 40, "GITHUB_RUN_ID": "123", "GITHUB_RUN_ATTEMPT": "2"}
        self.assertTrue(write_progress(self.root, "debian-index", "magnet3"))
        calls, delays = [], []
        def fetch(url, cap):
            calls.append((url, cap))
            if len(calls) in (1, 3):
                raise urllib.error.HTTPError(url, 503, "private message", {"Retry-After": "12"}, None)
            return b"original"
        reader = DebianMetadataReader(self.root, fetch, env, delays.append)
        self.assertEqual(b"original", reader("https://private.invalid/first", 123))
        with self.assertRaises(urllib.error.HTTPError):
            reader("https://private.invalid/second", 456)
        self.assertEqual([("https://private.invalid/first", 123)] * 2
                         + [("https://private.invalid/second", 456)], calls)
        self.assertEqual([12], delays)
        event = read_event(self.root, "retry", env)
        self.assertEqual(("http", 503, "debian-index", "magnet3", 12),
                         tuple(event[k] for k in ("category", "http_status", "phase",
                                                  "fixture", "retry_delay_seconds")))
        self.assertNotIn("private", str(event))

    def test_second_failure_is_terminal_and_both_typed_events_survive(self):
        env = {"GITHUB_SHA": "a" * 40, "GITHUB_RUN_ID": "123", "GITHUB_RUN_ATTEMPT": "1"}
        write_progress(self.root, "debian-checksums", "magnet5")
        calls, delays = [], []
        def fetch(url, cap):
            calls.append((url, cap))
            raise urllib.error.HTTPError(url, 429, "private", {}, None)
        reader = DebianMetadataReader(self.root, fetch, env, delays.append)
        with self.assertRaises(urllib.error.HTTPError) as terminal:
            reader("https://private.invalid", 512)
        self.assertEqual([("https://private.invalid", 512)] * 2, calls)
        self.assertEqual([30], delays)
        self.assertTrue(write_event(self.root, "failure", terminal.exception, env))
        self.assertEqual(429, read_event(self.root, "retry", env)["http_status"])
        self.assertEqual(429, read_event(self.root, "failure", env)["http_status"])
        with self.assertRaises(urllib.error.HTTPError):
            reader("https://private.invalid", 512)
        self.assertEqual(3, len(calls))
        self.assertEqual([30], delays)

    def test_retry_requires_a_valid_current_readback_of_its_event(self):
        calls = []
        def fetch(url, cap):
            calls.append((url, cap))
            raise TimeoutError("private")
        reader = DebianMetadataReader(self.root, fetch, {}, lambda _: self.fail("unexpected retry"))
        with self.assertRaises(TimeoutError):
            reader("https://private.invalid", 512)
        self.assertEqual(1, len(calls))

    def test_validation_and_tls_never_retry(self):
        for failure in (ValueError("bad checksum"), ssl.SSLCertVerificationError("private"),
                        urllib.error.URLError("private"), urllib.error.HTTPError(
                            "https://private.invalid", 404, "private", {}, None)):
            with self.subTest(kind=failure_kind(failure)[0]):
                calls = []
                def fetch(url, cap):
                    calls.append((url, cap))
                    raise failure
                reader = DebianMetadataReader(self.root, fetch, {}, lambda _: self.fail("unexpected wait"))
                with self.assertRaises(type(failure)):
                    reader("https://private.invalid", 10)
                self.assertEqual(1, len(calls))

    def test_http_backoff_is_respected_and_bounded(self):
        def error(code, after=None):
            return urllib.error.HTTPError("https://private.invalid", code, "private",
                                         {} if after is None else {"Retry-After": after}, None)
        self.assertEqual(30, metadata_retry_delay(error(429)))
        self.assertEqual(25, metadata_retry_delay(error(429, "25")))
        self.assertIsNone(metadata_retry_delay(error(429, "60")))
        self.assertIsNone(metadata_retry_delay(error(503, "invalid date")))
        self.assertIsNone(metadata_retry_delay(error(403, "5")))

    def test_terminal_event_is_source_and_attempt_bound_and_drops_private_fields(self):
        env = {"GITHUB_SHA": "b" * 40, "GITHUB_RUN_ID": "123", "GITHUB_RUN_ATTEMPT": "2"}
        write_progress(self.root, "debian-verify", "magnet5")
        self.assertTrue(write_event(self.root, "failure", ValueError("private url"), env))
        event = read_event(self.root, "failure", env)
        self.assertEqual("validation", event["category"])
        self.assertEqual("debian-verify", event["phase"])
        self.assertNotIn("private", str(event))
        self.assertIsNone(read_event(self.root, "failure", dict(env, GITHUB_RUN_ATTEMPT="1")))
        self.assertIsNone(read_event(self.root, "failure", dict(env, GITHUB_SHA="c" * 40)))
        path = self.root / "PREPARATION-FAILURE.json"
        for change in ({"url": "private"}, {"category": "private"}, {"http_status": True},
                       {"phase": "unknown"}, {"retry_delay_seconds": 1}):
            path.write_text(json.dumps(dict(event, **change)))
            self.assertIsNone(read_event(self.root, "failure", env))


if __name__ == "__main__":
    unittest.main()

"""Offline negative controls for AndroidJUnitRunner raw status receipts."""
import hashlib
from pathlib import Path
import tempfile
import subprocess
import sys
import unittest
import xml.etree.ElementTree as ET

from tools.parse_instrumentation_stream import (
    failure_locations, interrupted_case_sha256, interrupted_stream_witness, parse_stream,
    safe_clipboard_focus_owner_log, safe_compose_action_log, safe_discovery_comparison_log,
    safe_discovery_open_log, safe_stopped_magnet_failure,
    safe_peer_transfer_log, safe_storage_cap_log, safe_watched_picker_focus_owner_log, write_junit,
)


class DiscoveryComparisonLogTests(unittest.TestCase):
    def test_first_open_readiness_only_accepts_fixed_failure_evidence(self):
        record = ("CHUNKS_SAFE_DIAG discovery-open-readiness stage=discovery-open "
                  "resumed=true focused=true roots=0 sources=0 actions=0 actionable=false")
        rejected = [record + " owner=private", record.replace("roots=0", "roots=4"),
                    record.replace("stage=discovery-open", "stage=discovery-list")]
        self.assertIsNone(safe_discovery_open_log(rejected))
        self.assertEqual(record, safe_discovery_open_log(["log prefix " + record, *rejected]))
        next_readback = "CHUNKS_SAFE_DIAG discovery-next-readback ordinal=true title=false seeders=false"
        self.assertIsNone(safe_discovery_open_log([next_readback + " raw_title=private"]))
        self.assertEqual(next_readback, safe_discovery_open_log([record, next_readback]))
        action = ("CHUNKS_SAFE_DIAG compose-action phase=refetch category=assertion "
                  "nodes=0 enabled=false actionable=false dispatched=false")
        self.assertEqual([], safe_compose_action_log([action.replace("nodes=0", "nodes=4")]))
        self.assertEqual([action], safe_compose_action_log([record, action]))

    def test_compose_action_unavailable_lookup_and_fixed_exception_categories(self):
        unavailable = ("CHUNKS_SAFE_DIAG compose-action phase=lookup category=timeout "
                       "nodes=unavailable enabled=unavailable actionable=unavailable "
                       "dispatched=false helperLine=142")
        busy = unavailable.replace("category=timeout", "category=not-idle").replace(
            "helperLine=142", "helperLine=unavailable")
        observed = ("CHUNKS_SAFE_DIAG compose-action phase=lookup category=assertion "
                    "nodes=0 enabled=false actionable=false dispatched=false helperLine=1")
        legacy = observed.removesuffix(" helperLine=1")
        rejected = [unavailable.replace("enabled=unavailable", "enabled=false"),
                    unavailable.replace("nodes=unavailable", "nodes=0"),
                    unavailable.replace("helperLine=142", "helperLine=/private/Path.kt:142"),
                    unavailable.replace("helperLine=142", "helperLine=99999999"),
                    unavailable.replace("category=timeout", "category=private.secret"),
                    unavailable + " raw=https://private.invalid/token"]
        self.assertEqual([], safe_compose_action_log(rejected))
        self.assertEqual([unavailable, busy, observed, legacy],
                         safe_compose_action_log([unavailable, busy, observed, legacy, *rejected]))

    def test_only_fixed_comparison_counts_survive_the_diagnostic(self):
        absent = "CHUNKS_SAFE_DIAG discovery-comparison roots=1 cards=0 compare=0 expanded=0 next=0 ime=true"
        closed = absent.replace("cards=0 compare=0", "cards=1 compare=1")
        rejected = [closed + " private/path", absent.replace("roots=1", "roots=4"),
                    absent.replace("ime=true", "ime=private")]
        self.assertIsNone(safe_discovery_comparison_log(rejected))
        self.assertEqual(closed, safe_discovery_comparison_log([absent, "I/Chunks " + closed, *rejected]))


class StorageCapLogTests(unittest.TestCase):
    def test_only_counts_and_codes_of_a_slow_peer_transfer_leave_the_guest(self):
        line = ("CHUNKS_SAFE_DIAG peer-transfer stage=limit ms=30012 samePort=true receiver=DOWNLOADING ppm=0 received=0"
                " connects=1 drops=1 last=104/6/TCP seed=SEEDING stopped=false sent=0 connects=0 drops=0 last=none")
        rejected = [line + " 127.0.0.1", line.replace("104/6/TCP", "/data/secret"), line.replace("DOWNLOADING", "a b")]
        self.assertEqual([line], safe_peer_transfer_log(["I/Storage " + line, *rejected]))

    def test_only_bounded_storage_cap_stages_leave_the_guest(self):
        before = "CHUNKS_SAFE_DIAG storage-cap stage=before-save draft=true ready=true"
        after = "CHUNKS_SAFE_DIAG storage-cap stage=after-save persisted=false refused=true"
        rendered = "CHUNKS_SAFE_DIAG storage-cap stage=rendered limit=true warning=false"
        rejected = [after + " root=/private/downloads", before.replace("draft=true", "draft=1.25"),
                    rendered.replace("rendered", "unknown")]
        self.assertEqual([], safe_storage_cap_log(rejected))
        self.assertEqual([before, after, rendered],
                         safe_storage_cap_log([before, "I/Storage " + before, after, rendered, *rejected]))


class ClipboardFocusOwnerLogTests(unittest.TestCase):
    def test_only_fixed_owner_categories_and_bounded_values_are_published(self):
        receipt = ("CHUNKS_SAFE_DIAG clipboard-focus-owner case=uri attached=true focused=false "
                   "otherFocused=1 wm=same-app input=none")
        unavailable = receipt.replace("otherFocused=1", "otherFocused=unavailable")
        rejected = [receipt + " name=unapproved", receipt.replace("wm=same-app", "wm=com.private/.Activity"),
                    receipt.replace("otherFocused=1", "otherFocused=4"), receipt.replace("case=uri", "case=unknown")]
        self.assertEqual([], safe_clipboard_focus_owner_log(rejected))
        self.assertEqual([receipt, unavailable, receipt, unavailable],
                         safe_clipboard_focus_owner_log([unavailable] + ["tag: " + receipt, unavailable] * 2 + rejected))


    def test_watched_picker_window_owner_retains_only_fixed_boundary_and_focus_fields(self):
        receipt = ("CHUNKS_SAFE_DIAG watched-picker-focus-owner case=review stage=before-launch lifecycle=RESUMED "
                   "attached=true focused=false otherFocused=1 wm=same-app input=target")
        unavailable = ("CHUNKS_SAFE_DIAG watched-picker-focus-owner case=revocation stage=before-navigation lifecycle=unavailable "
                       "attached=unavailable focused=unavailable otherFocused=unavailable wm=unavailable input=unavailable")
        rejected = [
            receipt + " window=private",
            receipt.replace("case=review", "case=unlisted"),
            receipt.replace("stage=before-launch", "stage=picked"),
            receipt.replace("lifecycle=RESUMED", "lifecycle=UNKNOWN"),
            receipt.replace("wm=same-app", "wm=com.private/.Activity"),
            receipt.replace("otherFocused=1", "otherFocused=4"),
            receipt.replace("input=target", "input="),
        ]
        self.assertEqual([], safe_watched_picker_focus_owner_log(rejected))
        self.assertEqual([receipt, unavailable, receipt, unavailable],
                         safe_watched_picker_focus_owner_log([receipt] + ["tag: " + receipt, unavailable] * 2 + rejected))


def event(klass, method, outcome=0, total=1, started=True):
    result = []
    if started:
        result.extend([
            f"INSTRUMENTATION_STATUS: class={klass}",
            f"INSTRUMENTATION_STATUS: test={method}",
            f"INSTRUMENTATION_STATUS: numtests={total}",
            "INSTRUMENTATION_STATUS_CODE: 1",
        ])
    result.extend([
        f"INSTRUMENTATION_STATUS: class={klass}",
        f"INSTRUMENTATION_STATUS: test={method}",
        f"INSTRUMENTATION_STATUS: numtests={total}",
        f"INSTRUMENTATION_STATUS_CODE: {outcome}",
    ])
    return "\n".join(result) + "\n"


def stream(*rows, final=-1):
    return "".join(rows) + f"INSTRUMENTATION_CODE: {final}\n"


class InstrumentationStreamTests(unittest.TestCase):
    def test_required_case_gates_exact_passing_identity(self):
        wanted = event("example.Foo", "wanted")
        fixtures = (
            (stream(wanted), True, True),
            (stream(event("private.sentinel", "other")), False, False),
            (stream(event("example.Foo", "wanted", -2)), False, True),
            (stream(event("example.Foo", "wanted", -4)), False, True),
            (stream(event("example.Foo", "wanted", total=2),
                    event("example.Foo", "other", total=2)), False, False),
        )
        with tempfile.TemporaryDirectory() as tmp:
            source, report = Path(tmp) / "raw.txt", Path(tmp) / "TEST.xml"
            for raw, passed, retained in fixtures:
                report.unlink(missing_ok=True)
                source.write_text(raw)
                result = subprocess.run([sys.executable, "tools/parse_instrumentation_stream.py",
                                         "--raw", str(source), "--junit", str(report),
                                         "--require-case", "example.Foo#wanted"],
                                        capture_output=True, text=True)
                self.assertEqual(passed, result.returncode == 0)
                self.assertEqual(retained, report.is_file())
                self.assertNotIn("private.sentinel", result.stdout + result.stderr)

    def test_exact_parser_refuses_forged_or_interrupted_success_terminator(self):
        raw = stream(event("example.Foo", "wanted"))
        terminal = "INSTRUMENTATION_CODE: -1\n"
        cases = (
            raw.replace("INSTRUMENTATION_STATUS: class=example.Foo\n",
                        "INSTRUMENTATION_STATUS: class=private.sentinel\n"
                        "INSTRUMENTATION_STATUS: class=example.Foo\n", 1),
            terminal + raw.removesuffix(terminal),
            raw + "INSTRUMENTATION_STATUS: class=private.sentinel\n",
            raw.replace(terminal, "INSTRUMENTATION_STATUS: stream=private.sentinel\n" + terminal),
            raw.replace(terminal, "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n" + terminal),
        )
        for malformed in cases:
            with self.subTest(malformed=malformed):
                with self.assertRaises(ValueError):
                    parse_stream(malformed, strict=True)


    def test_interrupted_stream_reports_counts_without_creating_receipt_or_leaking_payload(self):
        raw = event("example.Foo", "first", total=2) + (
            "INSTRUMENTATION_STATUS_CODE: 1\n"
            "INSTRUMENTATION_STATUS_CODE: https://private.invalid/status\n"
            "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n"
            "INSTRUMENTATION_RESULT: longMsg=https://private.invalid/token\n")
        with tempfile.TemporaryDirectory() as tmp:
            source, report = Path(tmp) / "raw.txt", Path(tmp) / "TEST.xml"
            source.write_text(raw)
            result = subprocess.run([sys.executable, "tools/parse_instrumentation_stream.py",
                                     "--raw", str(source), "--junit", str(report)],
                                    text=True, capture_output=True)
            self.assertFalse(report.exists())
        self.assertNotEqual(0, result.returncode)
        self.assertIn("started=2 passed=1 errors=0 failed=0 skipped=0 "
                      "invalid_status=1 terminator=missing process_crash=true", result.stdout)
        self.assertNotIn("private.invalid", result.stdout + result.stderr)
        self.assertIn("terminator=rejected", interrupted_stream_witness(raw + "INSTRUMENTATION_CODE: 0\n"))
        self.assertIn("terminator=invalid", interrupted_stream_witness(raw + "INSTRUMENTATION_CODE: secret\n"))
        self.assertIn("terminator=multiple", interrupted_stream_witness(raw + "INSTRUMENTATION_CODE: 0\n" * 2))

    def test_timeout_reports_the_only_open_callback_without_junit(self):
        klass = "io.github.gamesbyian.chunks.TimeoutFixtureTest"
        completed = event(klass, "first", total=2)
        active = event(klass, "second", total=2).split("INSTRUMENTATION_STATUS_CODE: 1\n", 1)[0]
        active += "INSTRUMENTATION_STATUS_CODE: 1\n"
        raw = completed + active + "INSTRUMENTATION_RESULT: longMsg=https://private.invalid/token\n"
        wanted = hashlib.sha256(f"{klass}\\0second".encode()).hexdigest()
        self.assertEqual(wanted, interrupted_case_sha256(raw))
        with tempfile.TemporaryDirectory() as tmp:
            source, report = Path(tmp) / "raw.txt", Path(tmp) / "TEST.xml"
            source.write_text(raw)
            result = subprocess.run([sys.executable, "tools/parse_instrumentation_stream.py",
                                     "--raw", str(source), "--junit", str(report)],
                                    text=True, capture_output=True)
            self.assertNotEqual(0, result.returncode)
            self.assertFalse(report.exists())
        self.assertIn("CHUNKS_PREBUILT_INTERRUPTED_CASE: id_sha256=" + wanted, result.stdout)
        self.assertNotIn(klass, result.stdout + result.stderr)
        self.assertNotIn("private.invalid", result.stdout + result.stderr)

    def test_interrupted_case_requires_complete_unambiguous_callback_metadata(self):
        klass = "io.github.gamesbyian.chunks.TimeoutFixtureTest"
        start, finish = event(klass, "first", total=3).split("INSTRUMENTATION_STATUS_CODE: 1\n", 1)
        active = start + "INSTRUMENTATION_STATUS_CODE: 1\n"
        other = active.replace("test=first", "test=second")
        for bad in (
            active + other,
            active + other + finish,
            active + finish + other.replace("INSTRUMENTATION_STATUS: numtests=3\n", ""),
            active + active,
            active + "INSTRUMENTATION_STATUS: test=unfinished\n",
            active + "INSTRUMENTATION_STATUS_CODE:\n",
            active.rstrip("\n"),
            active + "INSTRUMENTATION_STATUS_COD",
            active + "INSTRUMENTATION_CODE: -1\n",
            active.replace(klass, "other.suite.ForeignTest"),
            active.replace("test=first", "test=first/private"),
            active + "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n",
        ):
            with self.subTest(bad=bad):
                self.assertIsNone(interrupted_case_sha256(bad))

    def test_locations_ignore_passed_stdout_and_malformed_frames(self):
        location = "  at io.github.gamesbyian.chunks.SampleTest.check(SampleTest.kt:42)"
        self.assertEqual([], failure_locations(stream(event("example.Foo", "ok").replace(
            "INSTRUMENTATION_STATUS_CODE: 0", "INSTRUMENTATION_STATUS: stack=ignored\n"
            + location + "\nINSTRUMENTATION_STATUS_CODE: 0"))))
        raw = stream(event("example.Foo", "broken", -2).replace(
            "INSTRUMENTATION_STATUS_CODE: -2",
            location + "\nINSTRUMENTATION_STATUS: stack=ignored\n"
            "  at io.github.gamesbyian.chunks.Sample.check(https://private.invalid:42)\n"
            "  at io.github.gamesbyian.chunks.Sample.check(Sample.kt:42) secret\n"
            "INSTRUMENTATION_STATUS_CODE: -2"))
        self.assertEqual([], failure_locations(raw))

    def test_cli_reports_only_bounded_project_locations_for_failed_stacks(self):
        frames = "\n".join(
            f"  at io.github.gamesbyian.chunks.SampleTest.check(SampleTest.kt:{i})"
            for i in range(1, 25))
        raw = stream(event("example.Foo", "broken", -2).replace(
            "INSTRUMENTATION_STATUS_CODE: -2",
            "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: secret=https://private.invalid/token\n"
            + frames + "\n  at third.party.Library.run(Library.java:4)\n"
            + "INSTRUMENTATION_STATUS_CODE: -2"))
        with tempfile.TemporaryDirectory() as tmp:
            source, report = Path(tmp) / "raw.txt", Path(tmp) / "TEST.xml"
            source.write_text(raw)
            result = subprocess.run([sys.executable, "tools/parse_instrumentation_stream.py",
                                     "--raw", str(source), "--junit", str(report)],
                                    text=True, capture_output=True)
        self.assertNotEqual(0, result.returncode)
        lines = [line for line in result.stdout.splitlines()
                 if line.startswith("CHUNKS_PREBUILT_FAILURE_LOCATION:")]
        self.assertEqual(16, len(lines))
        self.assertEqual("CHUNKS_PREBUILT_FAILURE_LOCATION: "
                         "io.github.gamesbyian.chunks.SampleTest.check(SampleTest.kt:1)", lines[0])
        self.assertNotIn("secret", result.stdout)
        self.assertNotIn("private.invalid", result.stdout)
        self.assertNotIn("third.party", result.stdout)

    def test_every_failed_case_is_named_beyond_the_source_frame_limit(self):
        cls = "io.github.gamesbyian.chunks.SampleTest"
        raw = stream(event(cls, "passes", total=22), *(event(cls, f"broken{i}", -2, total=22) for i in range(20)),
                     event("example.Foo", "elsewhere", -2, total=22))
        with tempfile.TemporaryDirectory() as tmp:
            source, report = Path(tmp) / "raw.txt", Path(tmp) / "TEST.xml"
            source.write_text(raw)
            result = subprocess.run([sys.executable, "tools/parse_instrumentation_stream.py",
                                     "--raw", str(source), "--junit", str(report)],
                                    text=True, capture_output=True)
        self.assertNotEqual(0, result.returncode)
        named = [line for line in result.stdout.splitlines() if line.startswith("CHUNKS_PREBUILT_FAILED_CASE: ")]
        self.assertEqual([f"CHUNKS_PREBUILT_FAILED_CASE: {cls}#broken{i}" for i in range(20)], named)

    def test_failed_exact_case_keeps_the_safe_location_and_failed_receipt(self):
        cls = "io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest"
        method = "androidRunsOnlyTheOptedInReadOnlyFolderCheckAndStopsAfterRevocation"
        location = f"{cls}.{method}(InstalledWatchedFolderPickerInstrumentedTest.kt:132)"
        raw = stream(event(cls, method, -2).replace(
            "INSTRUMENTATION_STATUS_CODE: -2",
            "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: https://private.invalid/token\n"
            f"  at {location}\n"
            "INSTRUMENTATION_STATUS_CODE: -2"))
        with tempfile.TemporaryDirectory() as tmp:
            source, report = Path(tmp) / "raw.txt", Path(tmp) / "TEST.xml"
            source.write_text(raw)
            result = subprocess.run([sys.executable, "tools/parse_instrumentation_stream.py",
                                     "--raw", str(source), "--junit", str(report),
                                     "--require-case", f"{cls}#{method}"],
                                    text=True, capture_output=True)
            self.assertEqual("1", ET.parse(report).getroot().get("failures"))
        self.assertNotEqual(0, result.returncode)
        self.assertIn(f"CHUNKS_PREBUILT_FAILURE_LOCATION: {location}", result.stdout)
        self.assertNotIn("private.invalid", result.stdout + result.stderr)

    def test_only_named_failed_stopped_magnet_emits_bounded_predicates(self):
        cls = "io.github.gamesbyian.chunks.LocalStoppedRecheckInstrumentedTest"
        method = "stoppedMagnetOverPartialDataVerifiesWhenMetadataArrives"
        safe_message = ("java.lang.AssertionError: stopped-magnet timeout: "
                        "handle=true metadata=false stopped=false stopsAfterCheck=false "
                        "checking=false valid64KiBpieces=0 peers=0 errorPresent=false "
                        "seedStarted=true seedPeers=0")
        failed = stream(event(cls, method, -2).replace(
            "INSTRUMENTATION_STATUS_CODE: -2",
            "INSTRUMENTATION_STATUS: stack=" + safe_message +
            "\nINSTRUMENTATION_STATUS_CODE: -2"))
        expected = ("handle=true metadata=false stopped=false stopsAfterCheck=false "
                    "checking=false valid64KiBpieces=0 peers=0 errorPresent=false "
                    "seedStarted=true seedPeers=0")
        self.assertEqual(expected, safe_stopped_magnet_failure(failed))
        with tempfile.TemporaryDirectory() as tmp:
            source, report = Path(tmp) / "raw.txt", Path(tmp) / "TEST.xml"
            source.write_text(failed)
            result = subprocess.run([sys.executable, "tools/parse_instrumentation_stream.py",
                                     "--raw", str(source), "--junit", str(report)],
                                    text=True, capture_output=True)
            # The temporary JUnit receipt exists only inside this context.
            # Verify it before cleanup, while keeping the failing CLI result.
            self.assertNotEqual(0, result.returncode)
            self.assertIn("CHUNKS_PREBUILT_SAFE_STOPPED_MAGNET: " + expected, result.stdout)
            self.assertEqual("1", ET.parse(report).getroot().get("failures"))

        # Every other test, passing outcome, wrong type/length, or appended
        # arbitrary URL or error string stays redacted without exception.
        for klass, method_name, outcome, message in (
            ("other.ProjectTest", method, -2, safe_message),
            (cls, "otherMethod", -2, safe_message),
            (cls, method, 0, safe_message),
            (cls, method, -2, safe_message + " https://private.invalid/token"),
            (cls, method, -2, safe_message.replace("peers=0", "peers=0;secret")),
        ):
            raw = stream(event(klass, method_name, outcome).replace(
                f"INSTRUMENTATION_STATUS_CODE: {outcome}",
                "INSTRUMENTATION_STATUS: stack=" + message +
                f"\nINSTRUMENTATION_STATUS_CODE: {outcome}"))
            self.assertIsNone(safe_stopped_magnet_failure(raw))

    def test_exact_pass_and_ignore_create_structural_junit(self):
        cases = parse_stream(stream(
            event("example.Foo", "first", total=3),
            event("example.Foo", "second", total=3),
            event("example.Bar", "ignored", -3, 3, started=False),
        ))
        self.assertEqual(3, len(cases))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "TEST-shard.xml"
            write_junit(cases, path)
            root = ET.parse(path).getroot()
            self.assertEqual("3", root.get("tests"))
            self.assertEqual("1", root.get("skipped"))
            self.assertEqual(3, len(root.findall("testcase")))
            self.assertEqual(1, len(root.findall(".//skipped")))

    def test_actual_failure_is_not_reported_as_a_pass(self):
        cases = parse_stream(stream(event("example.Foo", "broken", -2)))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "TEST-error.xml"
            write_junit(cases, path)
            self.assertEqual("1", ET.parse(path).getroot().get("failures"))
            self.assertEqual(1, len(ET.parse(path).getroot().findall(".//failure")))

    def test_assumption_failure_is_skipped_not_passed(self):
        self.assertEqual("skipped",
                         parse_stream(stream(event("example.Foo", "assume", -4)))[0].outcome)

    def test_missing_or_bad_instrumentation_terminator_fails_closed(self):
        for text in (event("A", "b"), stream(event("A", "b"), final=0),
                     stream(event("A", "b")) + "INSTRUMENTATION_CODE: -1\n"):
            with self.subTest(text=text):
                with self.assertRaisesRegex(ValueError, "instrumentation terminator"):
                    parse_stream(text)

    def test_duplicate_and_unfinished_cases_or_wrong_total_fail(self):
        for text in (stream(event("A", "one", total=2)),
                     stream(event("A", "one") + event("A", "one")),
                     stream(event("A", "one", started=False)),
                     stream("INSTRUMENTATION_STATUS: class=A\n"
                            "INSTRUMENTATION_STATUS: test=one\n"
                            "INSTRUMENTATION_STATUS_CODE: 1\n")):
            with self.subTest(text=text):
                with self.assertRaises(ValueError):
                    parse_stream(text)

    def test_unidentified_or_unknown_status_cannot_become_green(self):
        for text in (stream("INSTRUMENTATION_STATUS_CODE: 0\n"),
                     stream("INSTRUMENTATION_STATUS: test=foo\n"
                            "INSTRUMENTATION_STATUS_CODE: 0\n"),
                     stream("INSTRUMENTATION_STATUS: class=A\n"
                            "INSTRUMENTATION_STATUS: test=b\n"
                            "INSTRUMENTATION_STATUS_CODE: 9\n")):
            with self.subTest(text=text):
                with self.assertRaises(ValueError):
                    parse_stream(text)

    def test_xml_escapes_untrusted_test_name(self):
        cases = parse_stream(stream(event("example.Test", "x&y<z")))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "TEST-shard.xml"
            write_junit(cases, path)
            self.assertEqual("x&y<z", ET.parse(path).getroot()[0].get("name"))


if __name__ == "__main__":
    unittest.main()

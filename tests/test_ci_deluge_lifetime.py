"""Fail-closed fixed-label controls for the disposable Deluge lifetime pilot."""
import io
import json
import os
import tempfile
import select
import socket
import subprocess
import sys
from contextlib import redirect_stdout
from pathlib import Path
import unittest
from unittest.mock import patch
from xml.etree import ElementTree as ET

from tools.ci_deluge_lifetime import (ARMS, CASES, exact_result, fault_frame_observation, installed_stage_times, observed_origin_prefix,
                                      kernel_fault_module, native_stack_observation, observe_kernel_fault, ordered_stages,
                                      observe, process_observation, record_installed_snapshot,
                                      require_observed_local_fixtures, SEEDING_ARM, SEEDING_CLASS,
                                      seeding_observation, fixture_alive, lifetime_boundary, main)


class DelugeLifetimeTests(unittest.TestCase):
    def test_pilot_rejects_fatal_marker_before_supervisor_exit(self):
        # Python flushes faulthandler output before the supervisor reaps
        # the child. Listeners and an otherwise successful case can coexist.
        ports = dict.fromkeys(("primary-daemon", "secondary-daemon",
                               "primary-web", "secondary-web"), True)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for target in ("de", "de2"):
                for fixture in ("de", "de2"):
                    (root / (fixture + "-process.log")).write_bytes(b"")
                healthy = observe(root)
                self.assertTrue(fixture_alive(healthy))
                self.assertFalse(fixture_alive({target: healthy[target]}))
                log = root / (target + "-process.log")
                log.write_bytes(b"Fatal Python error: Segmentation fault\n")
                pending = observe(root)
                self.assertIsNone(pending[target]["exit_status"])
                self.assertEqual("process-loss-observed", lifetime_boundary(pending, ports))
                self.assertFalse(fixture_alive(pending))
                with log.open("a") as stream:
                    stream.write(f"CHUNKS_DELUGE_PROCESS: fixture={target} exit_status=139\n")
                exited = observe(root)
                self.assertEqual(139, exited[target]["exit_status"])
                self.assertFalse(fixture_alive(exited))

    def test_successful_ordered_command_cannot_hide_fatal_marker(self):
        from tools.ci_deluge_lifetime import run_shared_jvm
        with tempfile.TemporaryDirectory() as tmp:
            temp = Path(tmp)
            root = temp / "interop"
            root.mkdir()
            for fixture in ("de", "de2"):
                (root / (fixture + "-process.log")).write_bytes(b"")
            ports = dict.fromkeys(("primary-daemon", "secondary-daemon",
                                   "primary-web", "secondary-web"), True)
            receipt = {"arm": "shared-jvm"}
            def successful_command(args, **kwargs):
                events = Path(kwargs["env"]["CHUNKS_ORDERED_JUNIT_EVENTS"])
                events.write_text("".join(f"BEGIN {i}\nEND {i} passed\n"
                                          for i in range(len(ARMS["shared-jvm"]))))
                (root / "de2-process.log").write_bytes(b"Fatal Python error: Segmentation fault\n")
                return subprocess.CompletedProcess(args, 0)
            with patch("tools.ci_deluge_lifetime.listeners", return_value=ports), \
                    patch("tools.ci_deluge_lifetime.subprocess.run", side_effect=successful_command) as cmd, \
                    redirect_stdout(io.StringIO()):
                run_shared_jvm(root, temp, receipt)
                cmd.assert_called_once()
            self.assertEqual(0, receipt["command_exit"])
            self.assertEqual(["passed"] * len(ARMS["shared-jvm"]),
                             [stage["outcome"] for stage in receipt["stages"]])
            self.assertTrue(receipt["after"]["de2"]["python_segfault_marker"])
            self.assertFalse(receipt["passed"])

    def test_lifetime_boundary_rejects_missing_exit_and_ambiguous_evidence(self):
        rows = {fixture: {"log_available": True, "exit_state": "unobserved",
                          "python_segfault_marker": False} for fixture in ("de", "de2")}
        ports = {role: True for role in ("primary-daemon", "secondary-daemon",
                                         "primary-web", "secondary-web")}
        self.assertEqual("healthy-boundary", lifetime_boundary(rows, ports))
        self.assertEqual("process-loss-observed", lifetime_boundary(
            dict(rows, de=dict(rows["de"], exit_state="exited")), ports))
        self.assertEqual("unavailable-process-evidence", lifetime_boundary(
            dict(rows, de=dict(rows["de"], exit_state="ambiguous")), ports))
        self.assertEqual("unavailable-process-evidence", lifetime_boundary({"de": rows["de"]}, ports))
        self.assertEqual("missing-fixture-listener", lifetime_boundary(
            rows, {**ports, "primary-daemon": False}))
        self.assertEqual("unavailable-listener-evidence", lifetime_boundary(
            rows, {**ports, "primary-daemon": None}))

    def test_actual_owned_process_exit_is_rejected_even_with_successful_command(self):
        # Four real, independent loopback-only child listeners. No existing
        # process/PID is targeted; the parent retires only its own child.
        program = ("import socket,sys; "
                   "s=socket.socket(); s.bind(('127.0.0.1',0)); s.listen(8); "
                   "print(s.getsockname()[1],flush=True); sys.stdin.read(); s.close()")
        children = {}
        ports = {}
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for fixture in ("de", "de2"):
                (root / (fixture + "-process.log")).write_bytes(b"")
            try:
                for role in ("primary-daemon", "secondary-daemon", "primary-web", "secondary-web"):
                    child = subprocess.Popen([sys.executable, "-c", program],
                        stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
                    children[role] = child
                    self.assertTrue(select.select([child.stdout], [], [], 5)[0])
                    ports[role] = int(child.stdout.readline().strip())
                def listening():
                    result = {}
                    for role, port in ports.items():
                        with socket.socket() as client:
                            client.settimeout(1)
                            result[role] = client.connect_ex(("127.0.0.1", port)) == 0
                    return result
                self.assertEqual("healthy-boundary", lifetime_boundary(observe(root), listening()))
                child = children["primary-daemon"]
                child.stdin.close()
                code = child.wait(timeout=5)
                self.assertEqual(0, code)
                (root / "de-process.log").write_text(
                    f"CHUNKS_DELUGE_PROCESS: fixture=de exit_status={code}\n")
                after = listening()
                self.assertFalse(after["primary-daemon"])
                self.assertTrue(all(after[role] for role in after if role != "primary-daemon"))
                self.assertEqual("process-loss-observed", lifetime_boundary(observe(root), after))
                # Even a successful command and apparently present listeners
                # cannot override the separately observed process exit.
                self.assertEqual("process-loss-observed",
                                 lifetime_boundary(observe(root), dict.fromkeys(after, True)))
                for arm, flag in (("broad-after", "--exit-status"),):
                    with (patch.object(sys, "argv", ["tool", arm, flag, "0", "--require-healthy"]),
                          patch("tools.ci_deluge_lifetime.record_broad_snapshot", return_value=False)):
                        self.assertEqual(1, main())
                with (patch.object(sys, "argv", ["tool", "installed-positive", "--installed-lane",
                         "qbittorrent-deluge", "--exit-status", "0", "--instrumentation", "passed",
                         "--require-healthy"]),
                      patch("tools.ci_deluge_lifetime.record_installed_snapshot", return_value=False)):
                    self.assertEqual(1, main())
            finally:
                for child in children.values():
                    if not child.stdin.closed:
                        child.stdin.close()
                    try:
                        child.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        child.kill()
                        child.wait(timeout=5)
                    child.stdout.close()

    def test_fixed_primary_secondary_exit_and_privacy(self):
        raw = (b"private fixture path and arbitrary exception text\n"
               b"Fatal Python error: Segmentation fault\n"
               b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=139\n"
               b"CHUNKS_DELUGE_PROCESS_TIME: fixture=de utc=2026-12-12T07:12:34Z\n")
        self.assertEqual({"exit_state": "exited", "exit_status": 139,
                          "exit_utc": "2026-12-12T07:12:34Z",
                          "python_segfault_marker": True}, process_observation(raw, "de"))
        self.assertIsNone(process_observation(raw, "de2")["exit_status"])
        self.assertNotIn("private", str(process_observation(raw, "de")))
        self.assertEqual("ambiguous", process_observation(raw + raw, "de")["exit_state"])
        self.assertEqual("unobserved", process_observation(b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=999", "de")["exit_state"])
        self.assertEqual("unobserved", process_observation(b"", "de")["exit_state"])
        with self.assertRaises(ValueError):
            process_observation(raw, "other")

    def test_faulting_frame_is_bounded_to_a_fixed_family(self):
        header = b"Fatal Python error: Segmentation fault\n"
        other_thread = (b"Thread 0x124 (most recent call first):\n"
                        b'  File "/usr/lib/python3/dist-packages/twisted/reactor.py", line 2 in secret\n')
        fault_thread = b"Current thread 0x456 (most recent call first):\n"
        deluge = b'  File "/usr/lib/python3/dist-packages/deluge/core/torrentmanager.py", line 3 in private\n'
        foreign = b'  File "/secret/deluge/core/data.py", line 9 in private\n'
        self.assertEqual((None, None), fault_frame_observation(fault_thread + deluge))
        self.assertEqual(("unavailable", None), fault_frame_observation(header + other_thread))
        self.assertEqual(("deluge-core", False), fault_frame_observation(header + other_thread + fault_thread + deluge))
        self.assertEqual(("other", False), fault_frame_observation(header + fault_thread + foreign + deluge))

    def test_alert_wait_requires_the_exact_first_frame_of_the_faulting_thread(self):
        fatal = b"Fatal Python error: Segmentation fault\n"
        frame = (b'  File "/usr/lib/python3/dist-packages/deluge/core/alertmanager.py", '
                 b'line 101 in wait_for_alert_in_thread\n')
        current = b"Current thread 0x123 (most recent call first):\n"
        other = b"Thread 0x456 (most recent call first):\n"
        different_frame = frame.replace(b"wait_for_alert_in_thread", b"not_wait_for_alert_in_thread")
        self.assertEqual(("deluge-core", True), fault_frame_observation(fatal + current + frame))
        self.assertEqual(("deluge-core", False), fault_frame_observation(fatal + other + frame + current + different_frame))
        self.assertEqual(("deluge-core", False), fault_frame_observation(fatal + current + different_frame + frame))
        self.assertEqual(("other", False), fault_frame_observation(fatal + current + frame.replace(b"/usr/lib/", b"/tmp/")))
        self.assertEqual(("unavailable", None), fault_frame_observation(fatal + current + frame + fatal + current + frame))
        self.assertEqual(("unavailable", None), fault_frame_observation(fatal + current + frame + current + frame))
        self.assertEqual(("unavailable", None), fault_frame_observation(fatal + current + frame.rstrip(b"\n")))

    def test_alert_wait_marker_requires_an_independent_exit_139(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "de-process.log").write_bytes(
                b"Fatal Python error: Segmentation fault\n"
                b"Current thread 0x456 (most recent call first):\n"
                b'  File "/usr/lib/python3/dist-packages/deluge/core/alertmanager.py", line 91 in wait_for_alert_in_thread\n'
                b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=0\n"
            )
            observed = observe(root)["de"]
            self.assertEqual(0, observed["exit_status"])
            self.assertEqual("deluge-core", observed["faulting_python_frame_family"])
            self.assertIsNone(observed["faulting_python_alert_wait"])

    def test_native_stack_is_bounded_and_requires_independent_exit(self):
        fatal = b"Fatal Python error: Segmentation fault\n"
        header = b"Current thread's C stack trace (most recent call first):\n"
        python = b'  Binary file "/usr/bin/python3.14", at _Py_DumpStack+0x42 [0xabc]\n'
        native = b'  Binary file "/usr/lib/libtorrent-rasterbar.so.2.0", at hidden+0x1 [0xabc]\n'
        binding = b'  Binary file "/secret/libtorrent.cpython-314-x86_64-linux-gnu.so", at private+0x2 [0x123]\n'
        other = b'  Binary file "/secret/libunknown.so", at secret+0x1 [0xabc]\n'
        raw = fatal + header + python + native + binding + other + b"<truncated rest of calls>\n"
        observation = native_stack_observation(raw, 139)
        self.assertEqual({"state": "observed", "module_families":
                          ["libtorrent-binding", "libtorrent-native", "other", "python"]}, observation)
        for secret in ("secret", "0xabc", "private", "/usr/", "_Py_DumpStack"):
            self.assertNotIn(secret, str(observation))
        self.assertEqual("not-applicable", native_stack_observation(raw, 0)["state"])
        self.assertEqual("unobserved", native_stack_observation(header + native, 139)["state"])
        self.assertEqual("unavailable", native_stack_observation(header + native + fatal, 139)["state"])
        self.assertEqual("ambiguous", native_stack_observation(raw + raw, 139)["state"])
        self.assertEqual("unavailable", native_stack_observation(fatal + header + b"<unavailable>\n" + native, 139)["state"])
        self.assertEqual(["python"], native_stack_observation(
            fatal + header + python * 100 + native, 139)["module_families"])

    @unittest.skipUnless(sys.platform.startswith("linux"), "Linux disposable process calibration")
    def test_actual_python_fatal_receipt_calibration(self):
        # Only our own short-lived interpreter, no Deluge daemon or network.
        # Suppress core-file creation and never print raw fault output.
        import signal
        with tempfile.TemporaryDirectory() as tmp:
            result = subprocess.run(
                [sys.executable, "-X", "faulthandler", "-c",
                 "import resource, signal; resource.setrlimit(resource.RLIMIT_CORE, (0, 0)); "
                 "signal.raise_signal(signal.SIGSEGV)"],
                cwd=tmp, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
                timeout=15, check=False,
            )
        self.assertEqual(-signal.SIGSEGV, result.returncode)
        self.assertIn(b"Fatal Python error: Segmentation fault", result.stderr)
        observation = native_stack_observation(result.stderr, 128 + signal.SIGSEGV)
        # On Python <3.14 or an unsupported unwinder, absence is legitimate.
        # The actual hosted result must report which evidence was available.
        self.assertIn(observation["state"], ("observed", "unobserved", "unavailable"))
        if observation["state"] == "observed":
            self.assertTrue(observation["module_families"])
        print("CHUNKS_DELUGE_NATIVE_STACK_CALIBRATION:", json.dumps({
            "python": [sys.version_info.major, sys.version_info.minor],
            "exit_status": 128 + signal.SIGSEGV,
            "native_stack": observation,
        }, sort_keys=True))

    def test_kernel_fault_classifies_only_one_exact_daemon_pid(self):
        native = b"deluged[321]: segfault at 0 ip aaaa sp bb error 4 in libtorrent-rasterbar.so.2.0[aaaa+100]"
        binding = native.replace(b"libtorrent-rasterbar.so.2.0", b"libtorrent.cpython-313-x86_64-linux-gnu.so")
        self.assertEqual("libtorrent-native", kernel_fault_module(native, b"321"))
        self.assertEqual("libtorrent-binding", kernel_fault_module(binding, b"321"))
        other = native.replace(b"libtorrent-rasterbar.so.2.0", b"unapproved-name.so")
        self.assertEqual("other", kernel_fault_module(other, b"321"))
        self.assertEqual("unobserved", kernel_fault_module(native, b"32"))
        self.assertEqual("unobserved", kernel_fault_module(native.replace(b"deluged", b"qbittorrent"), b"321"))
        self.assertEqual("ambiguous", kernel_fault_module(b"\n".join((native, binding)), b"321"))

    def test_kernel_lookup_requires_the_current_disposable_exit_and_bounds_the_query(self):
        raw = (b"CHUNKS_DELUGE_PROCESS_START: fixture=de pid=321 epoch=1797123600\n"
               b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=139\n"
               b"CHUNKS_DELUGE_PROCESS_TIME: fixture=de utc=2026-12-12T22:20:03Z\n")
        observation = process_observation(raw, "de")
        with (patch("tools.ci_deluge_lifetime.time.time", return_value=1797114010),
              patch("tools.ci_deluge_lifetime.subprocess.check_output") as run):
            self.assertEqual("unavailable", observe_kernel_fault(raw, "de", observation, True))
            self.assertEqual("unavailable", observe_kernel_fault(raw, "de2", observation, True))
            self.assertEqual("unavailable", observe_kernel_fault(raw, "de", observation, False))
            self.assertIsNone(observe_kernel_fault(raw, "de", {"exit_status": None}, True))
            run.assert_not_called()
        # Both markers now belong to an exact, recent ten-second process window.
        raw = raw.replace(b"2026-12-12T22:20:03Z", b"2026-12-13T01:00:03Z")
        observation = process_observation(raw, "de")
        trap = b"deluged[321]: segfault at 0 ip aaa sp bb error 4 in libtorrent-rasterbar.so.2.0[aaa+100]"
        with (patch("tools.ci_deluge_lifetime.time.time", return_value=1797123610),
              patch("tools.ci_deluge_lifetime.subprocess.check_output", return_value=trap) as run):
            self.assertEqual("libtorrent-native", observe_kernel_fault(raw, "de", observation, True))
            args = run.call_args.args[0]
            self.assertIn("@1797123600", args)
            self.assertIn("@1797123604", args)
            self.assertIn(r"\[321\]: segfault at ", args)
            self.assertEqual(5, run.call_args.kwargs["timeout"])
            self.assertEqual("unavailable", observe_kernel_fault(raw + raw, "de", observation, True))
            self.assertEqual(1, run.call_count)

    def test_installed_receipt_preserves_exit_and_red_instrumentation_separately(self):
        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()) as output:
            interop = Path(tmp) / "interop"
            evidence = interop / "evidence"
            evidence.mkdir(parents=True)
            (interop / "de-process.log").write_text(
                "Fatal Python error: Segmentation fault\n"
                "Current thread 0x456 (most recent call first):\n"
                '  File "/usr/lib/python3/dist-packages/deluge/core/alertmanager.py", line 91 in wait_for_alert_in_thread\n'
                '  File "/usr/lib/python3/dist-packages/deluge/core/private.py", line 3 in private\n'
                "CHUNKS_DELUGE_PROCESS: fixture=de exit_status=139\n"
            )
            with (patch.dict(os.environ, RUNNER_TEMP=tmp, GITHUB_SHA="a" * 40,
                             GITHUB_RUN_ID="21", GITHUB_RUN_ATTEMPT="2"),
                  patch("tools.ci_deluge_lifetime.subprocess.check_output",
                        side_effect=["a" * 40, "b" * 40, "2.0.3", "2.0.3", "2.0.12"]),
                  patch("tools.ci_deluge_lifetime.listeners", return_value={"primary-daemon": False})):
                record_installed_snapshot("deluge-positive", "positive", 0, "failed")
            path = evidence / "deluge-positive-process.json"
            payload = json.loads(path.read_text())
            self.assertEqual(("a" * 40, "b" * 40, "21", "2"),
                             tuple(payload[key] for key in ("source_sha", "source_tree", "run_id", "attempt")))
            self.assertEqual("installed-deluge-positive", payload["scope"])
            self.assertEqual("failed", payload["instrumentation"])
            self.assertEqual(0, payload["command_exit"])
            self.assertEqual(139, payload["processes"]["de"]["exit_status"])
            self.assertEqual("deluge-core", payload["processes"]["de"]["faulting_python_frame_family"])
            self.assertTrue(payload["processes"]["de"]["faulting_python_alert_wait"])
            self.assertEqual({"state": "unobserved", "module_families": []},
                             payload["processes"]["de"]["native_stack"])
            self.assertIsNone(payload["processes"]["de2"]["faulting_python_alert_wait"])
            self.assertFalse(payload["processes"]["de2"]["log_available"])
            self.assertNotIn("private", path.read_text() + output.getvalue())
            with patch("tools.ci_deluge_lifetime.process_snapshot", return_value=(Path(tmp), "stale")):
                with self.assertRaises(FileExistsError):
                    record_installed_snapshot("deluge-positive", "positive", 0, "passed")
                self.assertEqual(payload, json.loads(path.read_text()))
            with self.assertRaises(ValueError):
                record_installed_snapshot("qbittorrent-deluge", "fault", 124, None)

    def test_installed_milestone_collector_only_emits_exact_logcat_messages(self):
        add = "1797121744.123  112  128 I ChunksDelugeStages: add-dispatched-once"
        recreation = "1797121745.987  112  128 I ChunksDelugeStages: transfer-receipt-kept-across-recreation"
        self.assertEqual(
            {"add-dispatched-once": "1797121744.123",
             "transfer-receipt-kept-across-recreation": "1797121745.987"},
            installed_stage_times([add + " private/path", recreation.replace("ChunksDelugeStages", "OtherTag"),
                                   add.replace("1797121744.123", "unknown"), add, recreation]),
        )
        with self.assertRaises(ValueError):
            installed_stage_times([add, add])

    def test_exact_executed_case_and_red_preservation(self):
        case = CASES["concurrent"]
        klass, name = case.split("#")
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "TEST-case.xml"
            for outcome in (None, "skipped", "failure", "error"):
                root = ET.Element("testsuite")
                node = ET.SubElement(root, "testcase", classname=klass, name=name)
                if outcome:
                    ET.SubElement(node, outcome)
                ET.ElementTree(root).write(path)
                receipt = exact_result([path], case, 0)
                self.assertTrue(receipt["exact_inventory"])
                self.assertEqual(outcome is None, receipt["passed"])
                self.assertFalse(exact_result([path], case, 124)["passed"])
                self.assertFalse(exact_result([path], CASES["swarm"], 0)["passed"])
            self.assertFalse(exact_result([], case, 0)["passed"])

    def test_arm_order_is_fixed_and_no_replay(self):
        self.assertEqual(("concurrent",), ARMS["fresh"])
        self.assertEqual(("same-endpoint", "swarm", "apply-existing", "finish-in-order", "concurrent"),
                         ARMS["predecessors"])

    def test_seeding_arm_is_a_single_existing_journey_and_old_cohort_is_unchanged(self):
        self.assertEqual(("seeding-restart",), ARMS[SEEDING_ARM])
        self.assertEqual(SEEDING_CLASS + "#deluge", CASES[SEEDING_ARM])
        self.assertEqual(ARMS["predecessors"], ARMS["shared-jvm"])
        self.assertEqual(5, len(ARMS["shared-jvm"]))

    def test_seeding_milestones_are_bounded_and_keep_the_failed_prefix(self):
        prefix = "CHUNKS_PROTOCOL_SEEDING_INTEROP: DELUGE "
        stages = [
            "counters up=true down=true seed_time=true private=false public_trackers=1",
            "manual_command=real_eligible_job_no_stop_or_journal",
            "retired_owner=real_observation_no_stop_or_journal",
            "stopped_by_rule=verified", "manual_start_respected=true",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "TEST-seeding.xml"
            def receipt(lines, name="deluge"):
                root = ET.Element("testsuite")
                ET.SubElement(root, "testcase", classname=SEEDING_CLASS, name=name)
                ET.SubElement(root, "system-out").text = "\n".join(prefix + s for s in lines)
                ET.ElementTree(root).write(path)
                return seeding_observation([path])
            retired = "cleanup_remove_calls=1 registration_absent=true backing_retired=true"
            retained = "cleanup_remove_calls=1 registration_absent=false backing_retired=false"
            full = receipt(stages + ["cleanup=Verified", retired])
            self.assertTrue(full["ordered"])
            self.assertEqual({"remove_calls": 1, "registration_absent": True,
                              "backing_retired": True}, full["retirement"])
            self.assertIsNone(receipt(stages + ["cleanup=Verified"])["retirement"])
            self.assertEqual({"remove_calls": 1, "registration_absent": False,
                              "backing_retired": False},
                             receipt(stages[:4] + ["cleanup=Refused", retained])["retirement"])
            self.assertIsNone(receipt(stages + ["cleanup=Verified", retired + " private-data"])["retirement"])
            self.assertIsNone(receipt(stages + ["cleanup=Verified", retired.replace("calls=1", "calls=2")])["retirement"])
            self.assertIsNone(receipt(stages + ["cleanup=Verified",
                retired.replace("registration_absent=true", "registration_absent=false")])["retirement"])
            self.assertFalse(receipt(stages + ["cleanup=Verified", retired, retired])["ordered"])
            self.assertFalse(receipt(stages[:4] + ["cleanup=Verified", retired, stages[4]])["ordered"])
            self.assertFalse(receipt(stages + [retired, "cleanup=Verified"])["ordered"])
            self.assertEqual(["counters", "manual-lease", "retired-owner", "verified-stop",
                              "manual-start-respected"], full["milestones"])
            red = receipt(stages[:4] + ["cleanup=Refused", "probe private-data"])
            self.assertEqual(full["milestones"][:4], red["milestones"])
            self.assertEqual("Refused", red["cleanup_category"])
            self.assertNotIn("private-data", str(red))
            self.assertFalse(receipt([stages[3], stages[0]])["ordered"])
            self.assertFalse(receipt(stages + [stages[4]])["ordered"])
            self.assertFalse(receipt(stages + ["cleanup=Verified", "cleanup=Refused"])["ordered"])
            self.assertFalse(receipt(stages, name="other")["available"])
            self.assertFalse(seeding_observation([path, path])["available"])
            self.assertFalse(seeding_observation([])["available"])

    def test_original_prefix_keeps_other_clients_and_the_actual_target_last(self):
        cases = observed_origin_prefix()
        self.assertEqual(62, len(cases))
        self.assertEqual(CASES["same-endpoint"], cases[0])
        self.assertIn("RemoteSeedingInteropTest#aRealRatioStopsTheNewRTorrentJobExactlyOnce", cases[1])
        self.assertTrue(all(".ClientOperationsTest#" in case for case in cases[11:61]))
        self.assertEqual(CASES["concurrent"], cases[-1])

    def test_observed_prefix_requires_each_disposable_loopback_owner(self):
        root = Path("/tmp/chunks-original-fixture")
        env = {
            "CHUNKS_INTEROP_TRACKER": "http://127.0.0.1:16969/announce",
            "CHUNKS_INTEROP_TRANSMISSION_URL": "http://127.0.0.1:19091/transmission/rpc",
            "CHUNKS_INTEROP_QBITTORRENT_URL": "http://127.0.0.1:18080/",
            "CHUNKS_INTEROP_RTORRENT_URL": "http://127.0.0.1:18090/RPC2",
            "CHUNKS_INTEROP_TRANSMISSION_PAYLOAD_DIR": str(root / "dl/tr"),
            "CHUNKS_INTEROP_QBITTORRENT_PAYLOAD_DIR": str(root / "dl/qb"),
            "CHUNKS_INTEROP_RTORRENT_PAYLOAD_DIR": str(root / "dl/rt"),
        }
        require_observed_local_fixtures(root, env)
        for key, value in env.items():
            with self.subTest(key=key), self.assertRaises(ValueError):
                require_observed_local_fixtures(root, env | {key: value + "-unexpected"})

    def test_shared_jvm_preserves_failure_or_missing_completion(self):
        self.assertEqual(ARMS["predecessors"], ARMS["shared-jvm"])
        self.assertEqual([{"stage": "a", "outcome": "passed"}, {"stage": "b", "outcome": "interrupted"}],
                         ordered_stages("BEGIN 0\nEND 0 passed\nBEGIN 1\n", ("a", "b")))
        self.assertEqual([{"stage": "a", "outcome": "failed"}],
                         ordered_stages("BEGIN 0\nEND 0 failed\n", ("a", "b")))
        for invalid in ("BEGIN 1\n", "BEGIN 0\nEND 0 failed\nBEGIN 1\n", "BEGIN 0\nEND 0 private\n"):
            with self.assertRaises(ValueError):
                ordered_stages(invalid, ("a", "b"))

class NativeSymbolReceiptControls(unittest.TestCase):
    def test_missing_initial_identity_is_never_backfilled_by_later_observations(self):
        from tools.ci_deluge_symbol_receipt import observation
        with tempfile.TemporaryDirectory() as tmp:
            temp = Path(tmp)
            root = temp / "interop"
            owner = {"fixture": "de", "start": [42, 1797275061]}
            with (patch("tools.ci_deluge_symbol_receipt.context", return_value=(temp, owner)),
                  patch("tools.ci_deluge_symbol_receipt.capture", side_effect=ValueError) as capture):
                first = observation(root, "de", b"", None, allow_capture=True)
                self.assertEqual("unavailable", first["mapped_identity"])
                for status in (None, 0, 139):
                    self.assertEqual("unavailable", observation(root, "de", b"", status)["mapped_identity"])
                capture.assert_called_once_with(temp, root, owner)

    def test_saved_identity_requires_exact_owner_and_arm_and_cannot_escape(self):
        from tools.ci_deluge_symbol_receipt import observation
        with tempfile.TemporaryDirectory() as tmp:
            temp = Path(tmp).resolve()
            root = temp / "interop"
            owner = {"fixture": "de", "start": [42, 1797275061]}
            prefix = temp / "chunks-deluge-upstream-2.0.13" / "prefix"
            binding = {"resolved": str(prefix / "libtorrent.so"), "sha256": "a" * 64}
            record = {"owner": owner, "arm": "upstream", "libraries": {"binding": binding}}
            saved = temp / "chunks-deluge-symbol-de.json"
            with (patch("tools.ci_deluge_symbol_receipt.context", return_value=(temp, owner)),
                  patch("tools.ci_deluge_symbol_receipt.capture", return_value=record) as capture):
                self.assertEqual("verified", observation(root, "de", b"", None,
                                                         allow_capture=True)["mapped_identity"])
                self.assertEqual("verified", observation(root, "de", b"", None)["mapped_identity"])
                for invalid in (dict(record, owner=dict(owner, fixture="de2")),
                                dict(record, arm="distro"), dict(record, arm="unknown"),
                                dict(record, libraries={"binding": dict(binding, resolved=str(
                                    prefix / ".." / "libtorrent.so"))})):
                    saved.write_text(json.dumps(invalid))
                    self.assertEqual("unavailable", observation(root, "de", b"", None)["mapped_identity"])
                capture.assert_called_once()

    def test_mapped_library_identity_is_unique_and_rejects_deleted(self):
        from tools.ci_deluge_symbol_receipt import mapped_elfs
        binding=b"100-200 r-xp 0000 08:01 42 /usr/lib/python3/dist-packages/libtorrent.cpython-314-x86_64-linux-gnu.so"
        native=b"200-300 r-xp 0000 08:01 43 /usr/lib/x86_64-linux-gnu/libtorrent-rasterbar.so.2.0"
        self.assertEqual({"binding","native"},set(mapped_elfs(binding+b"\n"+native)))
        self.assertEqual({"binding"},set(mapped_elfs(binding+b"\n"+binding)))
        for raw in (native,binding+b" (deleted)",binding+b"\n"+binding.replace(b" 42 ",b" 99 ")):
            with self.assertRaises(ValueError): mapped_elfs(raw)

    def test_symbol_categories_never_read_foreign_frame_paths(self):
        from tools.ci_deluge_symbol_receipt import classify, HEADER
        path="/fixture/libtorrent.so"
        records={"binding":{"path":path,"resolved":path,"size":10000}}
        header=b"Fatal Python error: Segmentation fault\n"+HEADER+b"\n"
        own=b'  Binary file "/fixture/libtorrent.so", at +0x123 [0xabc]\n'
        foreign=own.replace(b"/fixture/",b"/private/")
        names=[]
        def resolve(file, symbol, sign, offset, size):
            names.append(file)
            return b"libtorrent::aux::alert_manager::wait_for_alert()"
        observed=classify(header+foreign+own,records,resolve)
        self.assertEqual(["alert-manager-wait"],observed["markers"])
        self.assertEqual(1,observed["owned_frames"])
        self.assertEqual(1,len(names))
        self.assertNotIn("private",str(observed))
        self.assertEqual("unavailable",classify(header+foreign,records,resolve)["state"])
        self.assertEqual("unavailable",classify(header+own+header,records,resolve)["state"])

    def test_stale_elf_and_supervisor_identity(self):
        from tools.ci_deluge_symbol_receipt import digest, current_file, start_marker
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp); elf=root/"test.so"; elf.write_bytes(b"\x7fELFtest")
            st=elf.stat()
            record={"resolved":str(elf),"device":st.st_dev,"inode":st.st_ino,
                    "size":st.st_size,"sha256":digest(elf)}
            self.assertEqual(elf,current_file(record))
            elf.write_bytes(b"\x7fELFxxxx")
            with self.assertRaises(ValueError): current_file(record)
            log=root/"de-process.log"
            marker=b"CHUNKS_DELUGE_PROCESS_START: fixture=de pid=42 epoch=1797275061\n"
            log.write_bytes(marker)
            self.assertEqual([42,1797275061],start_marker(log,"de"))
            log.write_bytes(marker*2)
            with self.assertRaises(ValueError): start_marker(log,"de")

    @unittest.skipUnless(sys.platform=="linux" and sys.version_info >= (3,14),
                         "CPython 3.14 Linux native stack")
    def test_actual_owned_cpp_symbol_debug_and_stripped(self):
        # Only a private synthetic ELF and short-lived interpreter. No daemon
        # fault, raw stack publication, or core file.
        from tools.ci_deluge_symbol_receipt import classify, digest
        import signal
        code="""
#include <signal.h>
namespace libtorrent {
namespace aux { namespace alert_manager {
__attribute__((visibility("hidden"),noinline)) void wait_for_alert() { raise(SIGSEGV); }
}}
namespace session_handle {
__attribute__((visibility("default"),noinline)) void wait_for_alert() {
  aux::alert_manager::wait_for_alert();
}
}}
extern "C" __attribute__((visibility("default"),noinline)) void chunks_symbol_enter() {
  libtorrent::session_handle::wait_for_alert();
}
"""
        child=("import ctypes,faulthandler,resource,sys;"
               "resource.setrlimit(resource.RLIMIT_CORE,(0,0));faulthandler.enable();"
               "ctypes.CDLL(sys.argv[1]).chunks_symbol_enter()")
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp); src=root/"probe.cc"; src.write_text(code)
            full=root/"debug.so"; stripped=root/"stripped.so"
            subprocess.run(["c++","-shared","-fPIC","-g","-O0","-fno-omit-frame-pointer",
                            "-fno-optimize-sibling-calls","-o",str(full),str(src)],check=True,timeout=30)
            subprocess.run(["objcopy","--strip-all",str(full),str(stripped)],check=True,timeout=10)
            for lib,expected in ((full,["alert-manager-wait","session-handle-alert-wait"]),
                                 (stripped,["session-handle-alert-wait"])):
                proc=subprocess.run([sys.executable,"-c",child,str(lib)],stdout=subprocess.DEVNULL,
                                    stderr=subprocess.PIPE,timeout=15)
                self.assertEqual(-signal.SIGSEGV,proc.returncode)
                observed=classify(proc.stderr,{"binding":{"path":str(lib),"resolved":str(lib),
                                                        "size":lib.stat().st_size}})
                self.assertEqual(expected,observed["markers"])
                print("CHUNKS_DELUGE_SYMBOL_RECEIPT_CALIBRATION:",json.dumps(
                    {"elf_sha256":digest(lib),"exit_status":139,**observed},sort_keys=True))

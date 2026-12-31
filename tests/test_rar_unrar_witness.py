import contextlib
import hashlib
import io
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from tools import rar_unrar_witness as witness
from tools import verify_archive_qa_linkage


class ArchiveQaLinkageTest(unittest.TestCase):
    def test_instance_call_does_not_link_to_a_rewritten_static_method(self):
        owner = verify_archive_qa_linkage.APP_PREFIX + "ZipReview"
        worker, name, descriptor = verify_archive_qa_linkage.WORKER_LINK
        bytecode = (f"#1 = Methodref #2.#3 // {owner}.review:()V\n"
                    f"   7: invokevirtual #1 // Method {owner}.review:()V\n")
        dex = (f"  Class descriptor  : 'L{worker};'\n"
               f"      name : '{name}'\n      type : '{descriptor}'\n      access : 0x0102 (PRIVATE NATIVE)\n"
               f"  Class descriptor  : 'L{owner};'\n"
               "      name : 'review'\n      type : '()V'\n      access : 0x0009 (PUBLIC STATIC)\n")
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            target = root / (owner + ".class")
            target.parent.mkdir(parents=True)
            target.touch()
            self.assertEqual((2, [(owner, "review", "()V")]),
                             verify_archive_qa_linkage.missing_links(bytecode, io.StringIO(dex), root))
            fixed = dex.replace("0x0009 (PUBLIC STATIC)", "0x0001 (PUBLIC)")
            fixed += ("  Class descriptor  : 'Lother/Unrelated;'\n"
                      "      name : 'review'\n      type : '()V'\n      access : 0x0009 (PUBLIC STATIC)\n")
            self.assertEqual((2, []), verify_archive_qa_linkage.missing_links(bytecode, io.StringIO(fixed), root))


class AndroidShellFailureTest(unittest.TestCase):
    REMOTE = "/data/local/tmp/chunks-unrar-AbCd1234"

    def run_disposable_case(self, *, readback_error=False, bad_digest_at=None, malformed_at=None):
        commands = []
        digest_reads = 0
        expected_digest = hashlib.sha256(b"binary").hexdigest().encode("ascii")

        def fake_adb(argv, **kwargs):
            nonlocal digest_reads
            commands.append(argv[1:])
            if argv[-1].startswith("mktemp "):
                output = self.REMOTE.encode() + b"\n"
            elif argv[-1].startswith("ls "):
                output = b"witness\n"
            elif argv[-1].startswith("sha256sum "):
                digest_reads += 1
                if readback_error:
                    raise subprocess.CalledProcessError(255, argv, stderr=b"shell readback interrupted")
                digest = b"0" * 64 if digest_reads == bad_digest_at else expected_digest
                file = b"/wrong/witness" if digest_reads == malformed_at else f"{self.REMOTE}/witness".encode()
                output = digest + b"  " + file + b"\n"
            elif argv[-1].startswith("rm "):
                raise subprocess.CalledProcessError(1, argv, stderr=b"cleanup unavailable")
            elif argv[1:] == ["get-state"]:
                return subprocess.CompletedProcess(argv, 1, b"", b"device offline")
            elif argv[1:] == ["shell", "-T", "getprop sys.boot_completed"]:
                raise subprocess.TimeoutExpired(argv, 3, stderr=b"boot probe timed out")
            elif argv[1] in ("push", "shell", "logcat"):
                output = b""
            else:
                self.fail(f"unexpected ADB command {argv}")
            return subprocess.CompletedProcess(argv, 0, output, b"")

        receipt = io.StringIO()
        with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stdout(receipt), \
                patch.object(witness.subprocess, "run", side_effect=fake_adb):
            directory = Path(tmp)
            program = directory / "witness"
            program.write_bytes(b"binary")
            failure_type = RuntimeError if bad_digest_at or malformed_at else subprocess.CalledProcessError
            with self.assertRaises(failure_type) as caught:
                witness.run_android(program, directory, 1048, {}, "truncated")
        return caught.exception, receipt.getvalue(), commands

    def test_first_readback_failure_survives_cleanup_and_diagnostic_failure(self):
        failure, receipt, commands = self.run_disposable_case(readback_error=True)
        notes = "\n".join(failure.__notes__)
        self.assertEqual(255, failure.returncode)
        self.assertIn("truncated", notes)
        self.assertIn("shell readback interrupted", notes)
        self.assertIn("cleanup unavailable", notes)
        self.assertIn("exit status 1", notes)
        self.assertIn("device offline", receipt)
        self.assertIn("boot probe timed out", receipt)
        self.assertLess(commands.index(["get-state"]), commands.index(["shell", "-T", f"rm -rf {self.REMOTE}"]))
        self.assertNotIn(["shell", "-T", f"{self.REMOTE}/witness {self.REMOTE} 1048"], commands)

    def test_cleanup_only_failure_still_fails_a_successful_decode(self):
        failure, receipt, commands = self.run_disposable_case(readback_error=False)
        self.assertEqual(1, failure.returncode)
        self.assertIn("cleanup unavailable", "\n".join(failure.__notes__))
        self.assertIn("device offline", receipt)
        self.assertIn(["shell", "-T", f"{self.REMOTE}/witness {self.REMOTE} 1048"], commands)
        digest_command = ["shell", "-T", f"sha256sum {self.REMOTE}/witness"]
        self.assertEqual(2, commands.count(digest_command))
        self.assertNotIn(["shell", "-T", f"cat {self.REMOTE}/witness"], commands)

    def test_wrong_or_foreign_digest_refuses_dispatch(self):
        for failure, message in (({"bad_digest_at": 1}, "executable differs"),
                                 ({"malformed_at": 1}, "invalid staged Android executable digest")):
            with self.subTest(failure=failure):
                error, _, commands = self.run_disposable_case(**failure)
                self.assertIn(message, str(error))
                self.assertNotIn(["shell", "-T", f"{self.REMOTE}/witness {self.REMOTE} 1048"], commands)

    def test_changed_digest_after_single_dispatch_still_fails(self):
        error, _, commands = self.run_disposable_case(bad_digest_at=2)
        self.assertIn("decoder modified staged Android inputs", str(error))
        self.assertEqual(1, commands.count(["shell", "-T", f"{self.REMOTE}/witness {self.REMOTE} 1048"]))

    def test_readiness_requires_a_full_clean_window_after_disconnect(self):
        def status(code, text):
            return subprocess.CompletedProcess([], code, text, b"")
        receipt = io.StringIO()
        state_samples = [status(0, b"device")] * 2 + [status(1, b"offline")] + [status(0, b"device")] * 6
        with contextlib.redirect_stdout(receipt), patch.object(witness, "adb", side_effect=state_samples) as state, \
                patch.object(witness, "shell", return_value=status(0, b"1")) as boot, \
                patch.object(witness.time, "sleep"):
            witness.await_android_transport()
        self.assertEqual(9, state.call_count)
        self.assertEqual(8, boot.call_count)
        self.assertIn("consecutive=6 failed_samples=1", receipt.getvalue())

    def test_readiness_refuses_an_unstable_device_without_fixture_dispatch(self):
        disconnected = subprocess.CompletedProcess([], 1, b"", b"offline")
        with patch.object(witness, "adb", return_value=disconnected), \
                patch.object(witness, "shell") as shell, \
                patch.object(witness, "android_failure_snapshot") as snapshot, \
                patch.object(witness.time, "monotonic", side_effect=[0, 1, 2, 19]), \
                patch.object(witness.time, "sleep"):
            with self.assertRaisesRegex(RuntimeError, "failed_samples=2"):
                witness.await_android_transport()
        shell.assert_not_called()
        snapshot.assert_called_once()

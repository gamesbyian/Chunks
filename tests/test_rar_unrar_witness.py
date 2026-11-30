import contextlib
import io
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from tools import rar_unrar_witness as witness


class AndroidShellFailureTest(unittest.TestCase):
    REMOTE = "/data/local/tmp/chunks-unrar-AbCd1234"

    def run_disposable_case(self, readback_error):
        commands = []

        def fake_adb(argv, **kwargs):
            commands.append(argv[1:])
            if argv[-1].startswith("mktemp "):
                output = self.REMOTE.encode() + b"\n"
            elif argv[-1].startswith("ls "):
                output = b"witness\n"
            elif argv[-1].startswith("cat "):
                if readback_error:
                    raise subprocess.CalledProcessError(255, argv, stderr=b"shell readback interrupted")
                output = b"binary"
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
            with self.assertRaises(subprocess.CalledProcessError) as caught:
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

"""Require the physical-link witness to restore the original ADB identity."""
import os
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest


ADB = textwrap.dedent("""\
    #!/usr/bin/env python3
    import os
    from pathlib import Path
    import sys
    import time

    state = Path(os.environ["RUNNER_TEMP"])
    args = sys.argv[1:]

    if args[:2] == ["shell", "getprop"]:
        assert args[2] in ("ro.kernel.qemu", "ro.debuggable")
        print("1")
    elif args == ["shell", "id", "-u"]:
        if (state / "restarting").exists():
            if not (state / "observed-offline").exists():
                (state / "observed-offline").touch()
                sys.exit(1)
            print("2000" if os.environ["ADB_MOCK_RESTORE"] == "yes" else "0")
        elif (state / "starting-root").exists():
            (state / "starting-root").unlink()
            (state / "observed-root-offline").touch()
            sys.exit(1)
        else:
            print("0" if (state / "rooted").exists() else "2000")
    elif args == ["root"]:
        (state / "rooted").touch()
        if os.environ["ADB_MOCK_ROOT_INTERRUPTED"] == "yes":
            (state / "starting-root").touch()
            print("adb: unable to connect for root: closed", file=sys.stderr)
            sys.exit(1)
    elif args == ["unroot"]:
        (state / "restarting").touch()
        print("adb: unable to connect for root: closed", file=sys.stderr)
        sys.exit(1)
    elif args[:3] == ["shell", "test", "-f"]:
        assert args[3].endswith("/preview-ready")
    elif args[:2] == ["shell", "ln"]:
        assert args[2].endswith("/payload.bin") and args[3].endswith("/second-name.bin")
        (state / "link-planted").touch()
    elif args[:3] == ["shell", "am", "instrument"]:
        deadline = time.monotonic() + 5
        while not (state / "link-planted").exists() and time.monotonic() < deadline:
            time.sleep(0.01)
        assert (state / "link-planted").exists()
        klass, method = args[args.index("class") + 1].split("#")
        for code in (1, 0):
            print(f"INSTRUMENTATION_STATUS: class={klass}")
            print(f"INSTRUMENTATION_STATUS: test={method}")
            print("INSTRUMENTATION_STATUS: numtests=1")
            print(f"INSTRUMENTATION_STATUS_CODE: {code}")
        print("INSTRUMENTATION_CODE: -1")
    else:
        raise AssertionError(args)
    """)


class HardlinkAdbRestorationTests(unittest.TestCase):
    def run_harness(self, recover, root_interrupted=False):
        with tempfile.TemporaryDirectory() as raw_path:
            directory = Path(raw_path)
            mock = directory / "adb"
            mock.write_text(ADB)
            mock.chmod(0o700)
            env = {
                **os.environ,
                "PATH": f"{directory}:{os.environ['PATH']}",
                "RUNNER_TEMP": raw_path,
                "ANDROID_SERIAL": "emulator-5554",
                "GITHUB_RUN_ID": "1",
                "GITHUB_RUN_ATTEMPT": "1",
                "ADB_MOCK_RESTORE": "yes" if recover else "no",
                "ADB_MOCK_ROOT_INTERRUPTED": "yes" if root_interrupted else "no",
            }
            report = directory / "TEST.xml"
            result = subprocess.run(["bash", "tools/installed_local_hardlink_remove.sh", str(report)],
                                    env=env, text=True, capture_output=True, timeout=40)
            self.assertTrue(report.is_file(), result.stdout + result.stderr)
            self.assertIn("physical_link=1 adb=0 receipt=0", result.stdout)
            self.assertTrue((directory / "observed-offline").exists())
            if root_interrupted:
                self.assertTrue((directory / "observed-root-offline").exists())
            return result

    def test_interrupted_root_uses_observed_root_identity_before_instrumentation(self):
        result = self.run_harness(recover=True, root_interrupted=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("observed root ADB identity after transport interruption", result.stdout)

    def test_interrupted_unroot_uses_observed_restored_identity(self):
        result = self.run_harness(recover=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("observed the original ADB identity after transport interruption", result.stdout)

    def test_passing_instrumentation_cannot_hide_unrestored_identity(self):
        result = self.run_harness(recover=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("could not restore the original ADB identity", result.stdout)

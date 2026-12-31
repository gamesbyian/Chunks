"""Offline negative controls for the exact installed-APK byte gate.

Fake adb is confined to a private temporary directory. No Android emulator,
protected server, token, downloaded artifact or external network is used.
"""
import os
import hashlib
from pathlib import Path
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parent.parent / "tools/verify_installed_apk_bytes.sh"


class InstalledApkIdentityTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.expected = self.root / "candidate.apk"
        self.expected.write_bytes(b"controlled-candidate-apk")
        self.pulled = self.root / "pulled.apk"
        adb = self.bin / "adb"
        adb.write_text(
            "#!/usr/bin/env bash\n"
            "set -euo pipefail\n"
            '[[ "$#" == 3 && "$1" == pull && "$2" == /fixture/base.apk ]] || exit 38\n'
            'case "$CHUNKS_FAKE_ADB" in\n'
            '  matched) cp "$CHUNKS_EXPECTED" "$3" ;;\n'
            '  altered) printf "different-installed-bytes" > "$3" ;;\n'
            '  altered_late) cp "$CHUNKS_EXPECTED" "$3"; '
            'printf X | dd of="$3" bs=1 seek=1048576 conv=notrunc status=none ;;\n'
            '  short) head -c -1 "$CHUNKS_EXPECTED" > "$3" ;;\n'
            '  no_output) exit 0 ;;\n'
            '  unavailable) exit 39 ;;\n'
            '  flaky) n=$(cat "$CHUNKS_COUNTER" 2>/dev/null || echo 0); echo $((n+1)) > "$CHUNKS_COUNTER"; '
            '[[ "$n" -ge 2 ]] && cp "$CHUNKS_EXPECTED" "$3" || exit 41 ;;\n'
            '  *) exit 40 ;;\n'
            "esac\n",
            encoding="utf-8",
        )
        adb.chmod(0o755)

    def invoke(self, mode="matched", expected=None, pulled=None):
        env = dict(os.environ)
        env["PATH"] = str(self.bin) + os.pathsep + env.get("PATH", "")
        env["CHUNKS_FAKE_ADB"] = mode
        env["CHUNKS_EXPECTED"] = str(self.expected)
        env["CHUNKS_COUNTER"] = str(self.root / "pull-count")
        env["CHUNKS_ADB_PULL_RETRY_DELAY"] = "0"
        result = subprocess.run(
            ["bash", str(SCRIPT), str(expected or self.expected),
             "/fixture/base.apk", str(pulled or self.pulled)],
            env=env, capture_output=True, text=True, check=False, timeout=10,
        )
        if result.returncode != 0:
            self.assertEqual("", result.stdout)
        self.assertNotIn(str(self.root), result.stdout)
        self.assertNotIn("/fixture/base.apk", result.stdout)
        self.assertNotIn(str(self.root), result.stderr)
        self.assertNotIn("/fixture/base.apk", result.stderr)
        self.assertFalse(self.pulled.exists(), "pulled candidate must be removed")
        return result

    def test_retry_bounds_pull_and_reconnect_then_cleans_its_own_directory(self):
        timeout = self.bin / "timeout"
        timeout.write_text(
            "#!/usr/bin/env bash\n"
            'printf "%s %s\n" "$2" "$4" >>"$CHUNKS_COUNTER"\n'
            "exit 124\n",
            encoding="utf-8",
        )
        timeout.chmod(0o755)

        result = self.invoke()

        self.assertEqual(1, result.returncode)
        self.assertEqual("CHUNKS_INSTALLED_APK: adb-pull-failed\n", result.stderr)
        self.assertEqual(
            ["30s pull", "5s wait-for-device"] * 3 + ["30s pull"],
            (self.root / "pull-count").read_text().splitlines(),
        )
        self.assertEqual([], list(self.root.glob("pulled.apk.*")))

    def test_staging_preserves_an_unrelated_file_at_the_requested_path(self):
        existing = self.root / "other.apk"
        existing.write_bytes(b"other caller output")

        result = self.invoke(pulled=existing)

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(b"other caller output", existing.read_bytes())
        self.assertEqual([], list(self.root.glob("other.apk.*")))

    def test_expected_apk_alias_is_rejected_without_changing_either_path(self):
        alias = self.root / "alias.apk"
        alias.symlink_to(self.expected)

        result = self.invoke(pulled=alias)

        self.assertEqual(1, result.returncode)
        self.assertEqual("CHUNKS_INSTALLED_APK: missing-or-invalid-input\n", result.stderr)
        self.assertTrue(alias.is_symlink())
        self.assertEqual(b"controlled-candidate-apk", self.expected.read_bytes())

    def test_matching_installed_bytes_emits_path_free_hash_and_size(self):
        result = self.invoke()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("", result.stderr)
        self.assertEqual(
            "CHUNKS_INSTALLED_APK: matched size_bytes=24 sha256=" +
            hashlib.sha256(b"controlled-candidate-apk").hexdigest() + "\n",
            result.stdout,
        )

    def test_unavailable_adb_pull_is_a_specific_fail_closed_preflight(self):
        result = self.invoke("unavailable")
        self.assertEqual(1, result.returncode)
        self.assertEqual("CHUNKS_INSTALLED_APK: adb-pull-failed\n", result.stderr)

    def test_a_transient_pull_failure_is_retried_and_still_byte_compared(self):
        result = self.invoke("flaky")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("sha256=", result.stdout)

    def test_a_retry_never_accepts_different_bytes(self):
        result = self.invoke("altered")
        self.assertNotEqual(0, result.returncode)

    def test_changed_installed_bytes_are_never_accepted(self):
        result = self.invoke("altered")
        self.assertEqual(1, result.returncode)
        self.assertEqual("CHUNKS_INSTALLED_APK: byte-mismatch\n", result.stderr)

    def test_byte_difference_after_the_first_block_is_rejected(self):
        self.expected.write_bytes(b"0" * (1024 * 1024 + 3))
        result = self.invoke("altered_late")
        self.assertEqual(1, result.returncode)
        self.assertEqual("CHUNKS_INSTALLED_APK: byte-mismatch\n", result.stderr)

    def test_truncated_matching_prefix_is_not_a_receipt(self):
        result = self.invoke("short")
        self.assertEqual(1, result.returncode)
        self.assertEqual("CHUNKS_INSTALLED_APK: byte-mismatch\n", result.stderr)

    def test_missing_file_after_successful_pull_is_a_comparison_failure(self):
        result = self.invoke("no_output")
        self.assertEqual(1, result.returncode)
        self.assertEqual("CHUNKS_INSTALLED_APK: comparison-unavailable\n", result.stderr)

    def test_absent_expected_apk_fails_before_device_pull(self):
        self.expected.unlink()
        result = self.invoke()
        self.assertEqual(1, result.returncode)
        self.assertEqual("CHUNKS_INSTALLED_APK: missing-or-invalid-input\n", result.stderr)

    def test_cannot_reuse_the_expected_file_as_pull_destination(self):
        result = self.invoke(pulled=self.expected)
        self.assertEqual(1, result.returncode)
        self.assertEqual("CHUNKS_INSTALLED_APK: missing-or-invalid-input\n", result.stderr)
        self.assertEqual(b"controlled-candidate-apk", self.expected.read_bytes())


if __name__ == "__main__":
    unittest.main()

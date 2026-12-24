"""Offline tests for tools/apt_install_retry.sh using stubbed sudo, apt-get and dpkg."""
import os
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "tools" / "apt_install_retry.sh"
AZURE = ("URIs: http://azure.archive.ubuntu.com/ubuntu/\n"
         "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n")
VENDOR = "URIs: https://packages.microsoft.com/ubuntu/26.04/prod\n"

STUBS = {
    "sudo": '#!/usr/bin/env bash\nexec "$@"\n',
    # Fails while the Azure mirror is configured (or always); records installs unless told to skip.
    "apt-get": r'''#!/usr/bin/env bash
if [ "${STUB_ALWAYS_FAIL:-0}" = 1 ]; then exit 100; fi
selected="$APT_SOURCES_DIR"
if [[ " $* " == *" Dir::Etc::sourceparts=- "* ]]; then
  for arg in "$@"; do
    case "$arg" in Dir::Etc::sourcelist=*) selected="${arg#*=}";; esac
  done
  [ -f "$selected" ] || exit 100
  [[ " $* " == *" APT::Update::Error-Mode=any "* ]] || exit 100
  grep -q '^Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg$' "$selected" || exit 100
fi
if [ "${STUB_FAIL_AZURE:-0}" = 1 ] && grep -rq "azure.archive.ubuntu.com" "$selected" 2>/dev/null; then exit 100; fi
if [ "${STUB_FAIL_VENDOR:-0}" = 1 ] && grep -rq "packages.microsoft.com" "$selected" 2>/dev/null; then exit 100; fi
case " $* " in
  *" install "*)
    [ "${STUB_SKIP_INSTALL:-0}" = 1 ] && exit 0
    for arg in "$@"; do case "$arg" in -*|install|Acquire*) ;; *) echo "$arg" >> "$STUB_INSTALLED";; esac; done
    exit "${STUB_INSTALL_EXIT:-0}";;
  *" check "*) exit "${STUB_CHECK_EXIT:-0}";;
esac
exit 0
''',
    "dpkg-query": r'''#!/usr/bin/env bash
pkg="${@: -1}"
grep -qx "$pkg" "$STUB_INSTALLED" 2>/dev/null || exit 1
if [ "${STUB_UNCONFIGURED:-0}" = 1 ]; then printf 'unpacked ok'; else printf 'installed ok'; fi
''',
    "dpkg": r'''#!/usr/bin/env bash
[ "$1" = "--audit" ] || exit 1
if [ "${STUB_AUDIT_DIRTY:-0}" = 1 ]; then echo 'package pending configuration'; fi
exit 0
''',
}


class AptInstallRetryTest(unittest.TestCase):
    def run_script(self, *packages, job=None, **env):
        """[job] is the runner folder a later install in the same CI job shares; None gives each run its own."""
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            bin_dir = tmp / "bin"
            bin_dir.mkdir()
            for name, body in STUBS.items():
                path = bin_dir / name
                path.write_text(body)
                path.chmod(path.stat().st_mode | stat.S_IEXEC)
            sources = tmp / "apt" / "sources.list.d"
            sources.mkdir(parents=True)
            ubuntu_file = sources / "ubuntu.sources"
            if not env.get("STUB_MISSING_UBUNTU"):
                ubuntu_file.write_text(AZURE)
            vendor_file = sources / "vendor.sources"
            vendor_file.write_text(VENDOR)
            full_env = dict(os.environ, PATH=f"{bin_dir}:{os.environ['PATH']}",
                            APT_SOURCES_DIR=str(tmp / "apt"), STUB_INSTALLED=str(tmp / "installed"),
                            RUNNER_TEMP=str(job or tmp))
            full_env.update({k: str(v) for k, v in env.items()})
            result = subprocess.run(["bash", str(SCRIPT), *packages], env=full_env,
                                    capture_output=True, text=True, timeout=60)
            self.assertEqual(VENDOR, vendor_file.read_text(), "vendor source must stay intact")
            return result, ubuntu_file.read_text() if ubuntu_file.exists() else None

    def test_healthy_mirror_installs_without_fallback_or_rewriting_sources(self):
        result, sources = self.run_script("rtorrent", "nginx")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn("APT_FALLBACK", result.stderr)
        self.assertEqual(AZURE, sources)

    def test_unreachable_azure_mirror_falls_back_to_the_primary_archive(self):
        result, sources = self.run_script("rtorrent", STUB_FAIL_AZURE=1)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("APT_FALLBACK: default mirror failed", result.stderr)
        self.assertIn("http://archive.ubuntu.com/ubuntu/", sources)
        self.assertNotIn("azure.archive", sources)

    def test_a_mirror_that_failed_is_not_tried_again_in_the_same_job(self):
        for scope in ([], ["--ubuntu-only"]):
            with self.subTest(scope=scope), tempfile.TemporaryDirectory() as job:
                first, _ = self.run_script(*scope, "rtorrent", job=job, STUB_FAIL_AZURE=1)
                self.assertIn("APT_FALLBACK: installed via archive.ubuntu.com", first.stderr)
                second, sources = self.run_script(*scope, "nginx", job=job, STUB_FAIL_AZURE=1)
                self.assertEqual(0, second.returncode, second.stderr)
                self.assertIn("already failed in this job", second.stderr)
                self.assertNotIn("default mirror failed", second.stderr)
                if scope:
                    self.assertEqual(AZURE, sources, "the host's own source file stays intact")

    def test_a_failure_of_both_mirrors_is_not_remembered(self):
        with tempfile.TemporaryDirectory() as job:
            self.run_script("rtorrent", job=job, STUB_ALWAYS_FAIL=1)
            result, sources = self.run_script("rtorrent", job=job)
            self.assertNotIn("APT_FALLBACK", result.stderr)
            self.assertEqual(AZURE, sources)

    def test_scoped_ubuntu_install_ignores_unrelated_vendor_failure(self):
        result, sources = self.run_script("--ubuntu-only", "rtorrent", "nginx", STUB_FAIL_VENDOR=1)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("APT_SCOPE: Ubuntu image sources only", result.stderr)
        self.assertNotIn("APT_FALLBACK", result.stderr)
        self.assertEqual(AZURE, sources)
        result, _ = self.run_script("rtorrent", STUB_FAIL_VENDOR=1)
        self.assertEqual(1, result.returncode)

    def test_scoped_fallback_changes_only_the_disposable_copy(self):
        result, sources = self.run_script("--ubuntu-only", "rtorrent",
                                          STUB_FAIL_VENDOR=1, STUB_FAIL_AZURE=1)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("APT_FALLBACK: installed via archive.ubuntu.com", result.stderr)
        self.assertEqual(AZURE, sources)

    def test_scoped_missing_sources_or_package_or_dirty_state_fails_closed(self):
        for condition in ("STUB_MISSING_UBUNTU", "STUB_SKIP_INSTALL", "STUB_AUDIT_DIRTY", "STUB_CHECK_EXIT"):
            with self.subTest(condition=condition):
                result, _ = self.run_script("--ubuntu-only", "rtorrent", **{condition: 1})
                self.assertEqual(1, result.returncode, result.stderr)
        result, _ = self.run_script("--ubuntu-only")
        self.assertEqual(2, result.returncode)

    def test_total_failure_is_never_reported_as_success(self):
        result, _ = self.run_script("rtorrent", STUB_ALWAYS_FAIL=1)
        self.assertEqual(1, result.returncode)
        self.assertIn("packages not installed", result.stderr)

    def test_apt_exit_zero_without_the_package_installed_is_a_failure(self):
        result, _ = self.run_script("python3-libtorrent", STUB_SKIP_INSTALL=1)
        self.assertEqual(1, result.returncode)

    def test_timeout_after_fully_configured_install_is_independently_recovered(self):
        result, sources = self.run_script("rtorrent", "nginx", STUB_INSTALL_EXIT=124)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("exact configured packages", result.stderr)
        self.assertNotIn("APT_FALLBACK", result.stderr)
        self.assertEqual(AZURE, sources)

    def test_timeout_without_clean_dpkg_and_dependencies_is_never_recovered(self):
        for condition in ("STUB_UNCONFIGURED", "STUB_AUDIT_DIRTY", "STUB_CHECK_EXIT"):
            with self.subTest(condition=condition):
                result, _ = self.run_script("rtorrent", STUB_INSTALL_EXIT=124, **{condition: 1})
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertNotIn("exact configured packages", result.stderr)

    def test_unconfigured_package_or_non_timeout_error_is_never_success(self):
        result, _ = self.run_script("rtorrent", STUB_UNCONFIGURED=1)
        self.assertEqual(1, result.returncode)
        result, _ = self.run_script("rtorrent", STUB_INSTALL_EXIT=100)
        self.assertEqual(1, result.returncode)

    def test_missing_arguments_are_a_usage_error(self):
        result, _ = self.run_script()
        self.assertEqual(2, result.returncode)


if __name__ == "__main__":
    unittest.main()

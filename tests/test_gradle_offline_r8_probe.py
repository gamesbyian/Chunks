"""Full offline R8 experiment controls: real Git isolation, synthetic Gradle and APK bytes."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
NATIVES = {
    "android_arm64_v8a_sha256": ("jniLibs/arm64-v8a/libtorrent4j.so", b"arm64"),
    "android_x86_64_sha256": ("jniLibs/x86_64/libtorrent4j.so", b"android-x86"),
    "linux_x86_64_sha256": ("desktop/lib/x86_64/libtorrent4j.so", b"linux-x86"),
}


class OfflineR8ProbeTest(unittest.TestCase):
    def run_probe(self, mode="pass"):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            runner = root / "runner"
            bin_dir = root / "bin"
            for directory in (repo / "tools", repo / "app/native", runner, bin_dir):
                directory.mkdir(parents=True)
            for name in ("gradle_readonly_cache_probe.sh", "gradle_readonly_cache_probe.init.gradle",
                         "retry_gradle_maven_central_429.sh"):
                shutil.copyfile(ROOT / "tools" / name, repo / "tools" / name)
            (repo / "app/native/libtorrent4j-native.properties").write_text("".join(
                key + "=" + hashlib.sha256(data).hexdigest() + "\n"
                for key, (_, data) in NATIVES.items()))
            def git(*args):
                return subprocess.check_output(["git", *args], cwd=repo, text=True).strip()
            git("init", "-q")
            git("add", ".")
            git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                "commit", "-qm", "offline R8 control")
            sha = git("rev-parse", "HEAD")
            home = root / "online-home"
            modules = home / "caches/modules-2"
            (modules / "files-2.1").mkdir(parents=True)
            (modules / "metadata-2.107").mkdir()
            (modules / "files-2.1/fixture.jar").write_bytes(b"artifact")
            (modules / "metadata-2.107/fixture.bin").write_bytes(b"metadata")
            gradle = bin_dir / "gradle"
            gradle.write_text('''#!/usr/bin/env python3
import os, sys
from pathlib import Path
args = sys.argv[1:]
offline = "--offline" in args
build = ":app:assembleQaMinified" in args
mode = os.environ["PROBE_MODE"]
with open(os.environ["PROBE_TRACE"], "a") as f:
    f.write(("offline" if offline else "online") + (" build" if build else " witness") + "\\n")
if offline:
    assert Path(os.environ["GRADLE_USER_HOME"]) != Path(os.environ["ORIGINAL_HOME"])
    seed = Path(os.environ["GRADLE_RO_DEP_CACHE"])
    assert (seed / "modules-2/files-2.1/fixture.jar").read_bytes() == b"artifact"
    assert not (seed.stat().st_mode & 0o222)
if build:
    assert "--no-build-cache" in args and "--no-configuration-cache" in args
    assert not Path("app/build/outputs/apk").exists()
    if offline:
        local = Path(next(x.split("=", 1)[1] for x in args if x.startswith("-Pchunks.pinnedNativeDir=")))
        assert (local / "libtorrent4j-android-arm64.so").read_bytes() == b"arm64"
        assert (local / "libtorrent4j-android-x86_64.so").read_bytes() == b"android-x86"
        assert (local / "libtorrent4j-linux-x86_64.so").read_bytes() == b"linux-x86"
        if mode == "offline-build-failure":
            sys.exit(18)
        if mode == "cache-mutated":
            p = seed / "modules-2/files-2.1/fixture.jar"
            p.chmod(0o600)
            p.write_bytes(b"changed")
    else:
        for name, data in [
            ("jniLibs/arm64-v8a/libtorrent4j.so", b"arm64"),
            ("jniLibs/x86_64/libtorrent4j.so", b"android-x86"),
            ("desktop/lib/x86_64/libtorrent4j.so", b"linux-x86")]:
            p = Path("app/build/pinned-native") / name
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(b"wrong" if mode == "native-mismatch" else data)
    for name in ["apk/qaMinified/app-qaMinified.apk",
                 "apk/androidTest/qaMinified/app-qaMinified-androidTest.apk",
                 "mapping/qaMinified/mapping.txt"]:
        if offline and mode == "missing-apk" and name.endswith("androidTest.apk"):
            continue
        p = Path("app/build/outputs") / name
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(b"offline-output" if offline else b"online-output")
else:
    for name in ("qaMinifiedCompileClasspath", "qaMinifiedRuntimeClasspath",
                 "qaMinifiedAndroidTestCompileClasspath", "qaMinifiedAndroidTestRuntimeClasspath"):
        print("CHUNKS_DEP_CACHE_WITNESS configuration=" + name + " artifacts=1 sha256=" + "0"*64)
''')
            gradle.chmod(0o700)
            trace = root / "trace"
            env = dict(os.environ, PATH=str(bin_dir) + os.pathsep + os.environ["PATH"],
                       GITHUB_SHA=sha, CHUNKS_SOURCE_SHA=sha, RUNNER_TEMP=str(runner),
                       GRADLE_USER_HOME=str(home), ORIGINAL_HOME=str(home),
                       PROBE_MODE=mode, PROBE_TRACE=str(trace))
            env.pop("GRADLE_RO_DEP_CACHE", None)
            result = subprocess.run(["bash", "tools/gradle_readonly_cache_probe.sh", "--full-r8"],
                                    cwd=repo, env=env, capture_output=True, text=True, timeout=30)
            self.assertFalse(list(runner.glob("chunks-dependency-cache-proof.*")))
            self.assertEqual(1, git("worktree", "list", "--porcelain").count("worktree "))
            self.assertFalse((repo / "app/build").exists())
            stage = runner / "chunks-offline-r8"
            if mode == "pass":
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                self.assertEqual(b"offline-output", (stage / "app.apk").read_bytes())
                self.assertEqual(b"offline-output", (stage / "test.apk").read_bytes())
                self.assertEqual(sha, (stage / "source-sha").read_text().strip())
                self.assertEqual(git("rev-parse", "HEAD^{tree}"), (stage / "source-tree").read_text().strip())
                self.assertRegex((stage / "cache-manifest-sha256").read_text().strip(), r"^[0-9a-f]{64}$")
                self.assertEqual(["online build", "online witness", "offline witness", "offline build"],
                                 trace.read_text().splitlines())
            else:
                self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
                self.assertFalse(stage.exists())
                self.assertNotIn("apk_pair_ready=true", result.stdout)

    def test_exact_offline_pair_is_newly_compiled(self):
        self.run_probe()

    def test_never_stage_on_missing_native_or_failed_offline_build_or_changed_cache(self):
        for mode in ("native-mismatch", "offline-build-failure", "cache-mutated", "missing-apk"):
            with self.subTest(mode=mode):
                self.run_probe(mode)

    def test_prebuilt_branch_rejects_wrong_source_before_adb(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            stage = root / "chunks-offline-r8"
            stage.mkdir()
            for name in ("source-sha", "source-tree", "SHA256SUMS", "app.apk", "test.apk",
                         "mapping.txt", "dependency-witness", "cache-manifest-sha256"):
                (stage / name).write_text("wrong\n")
            bin_dir = root / "bin"
            bin_dir.mkdir()
            adb = bin_dir / "adb"
            adb.write_text('#!/bin/sh\n: > "$ADB_TRACE"\nexit 1\n')
            adb.chmod(0o700)
            trace = root / "adb-trace"
            result = subprocess.run(["bash", str(ROOT / "tools/minified_smoke.sh")], cwd=root,
                                    env=dict(os.environ, PATH=str(bin_dir) + os.pathsep + os.environ["PATH"],
                                             RUNNER_TEMP=str(root), GITHUB_SHA="a"*40,
                                             CHUNKS_R8_API="35", CHUNKS_R8_PREBUILT_ONLY="1",
                                             ADB_TRACE=str(trace)),
                                    capture_output=True, text=True, timeout=10)
            self.assertNotEqual(0, result.returncode)
            self.assertFalse(trace.exists())

"""Mock the exact read-only Gradle dependency-cache proof; no SDK/network."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "tools/gradle_readonly_cache_probe.sh"


class GradleReadonlyCacheProbeTest(unittest.TestCase):
    def run_probe(self, mode="pass"):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            home = root / "online-home"
            source = home / "caches/modules-2"
            (source / "files-2.1").mkdir(parents=True)
            (source / "metadata-2.107").mkdir()
            (source / "files-2.1/artifact.jar").write_bytes(b"fixture")
            (source / "metadata-2.107/module.bin").write_bytes(b"metadata")
            (source / "metadata-2.107/cache.lock").write_text("must not copy")
            (source / "metadata-2.107/gc.properties").write_text("must not copy")
            if mode == "symlink":
                (source / "files-2.1/link").symlink_to(root)
            git = bin_dir / "git"
            git.write_text("#!/bin/sh\nprintf '%040d\\n' 0\n")
            gradle = bin_dir / "gradle"
            gradle.write_text(r'''#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >> "$PROBE_TRACE"
if [[ "$*" == *--offline* ]]; then
  test "$GRADLE_USER_HOME" != "$ORIGINAL_HOME"
  test ! -e "$GRADLE_USER_HOME/caches/modules-2"
  test -f "$GRADLE_RO_DEP_CACHE/modules-2/files-2.1/artifact.jar"
  test -f "$GRADLE_RO_DEP_CACHE/modules-2/metadata-2.107/module.bin"
  test -z "$(find "$GRADLE_RO_DEP_CACHE" -name '*.lock' -o -name gc.properties)"
  test -z "$(find "$GRADLE_RO_DEP_CACHE" -perm /222 -print -quit)"
  [[ "$PROBE_MODE" != offline-failure ]] || exit 18
fi
for name in qaMinifiedCompileClasspath qaMinifiedRuntimeClasspath qaMinifiedAndroidTestCompileClasspath qaMinifiedAndroidTestRuntimeClasspath; do
  [[ "$PROBE_MODE" != missing || "$name" != qaMinifiedAndroidTestRuntimeClasspath ]] || continue
  digest=$(printf '%064d' 0)
  if [[ "$PROBE_MODE" == mismatch && "$*" == *--offline* ]]; then digest=$(printf '%064d' 1); fi
  printf 'CHUNKS_DEP_CACHE_WITNESS configuration=%s artifacts=1 sha256=%s\n' "$name" "$digest"
done
''')
            for f in (git, gradle):
                f.chmod(0o700)
            trace = root / "trace"
            env = dict(os.environ, PATH=str(bin_dir) + os.pathsep + os.environ["PATH"],
                       GITHUB_SHA="0" * 40, RUNNER_TEMP=str(root), GRADLE_USER_HOME=str(home),
                       ORIGINAL_HOME=str(home), PROBE_MODE=mode, PROBE_TRACE=str(trace))
            env.pop("GRADLE_RO_DEP_CACHE", None)
            result = subprocess.run(["bash", str(SCRIPT)], cwd=ROOT, env=env,
                                    text=True, capture_output=True, timeout=15)
            self.assertTrue((source / "metadata-2.107/cache.lock").exists())
            self.assertFalse(list(root.glob("chunks-dependency-cache-proof.*")))
            return result, trace.read_text().splitlines()

    def test_same_artifacts_are_resolved_from_a_fresh_home(self):
        result, calls = self.run_probe()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(2, len(calls))
        self.assertNotIn("--offline", calls[0])
        self.assertIn("--offline", calls[1])
        self.assertIn("matched_configurations=4", result.stdout)

    def test_no_passing_receipt_for_incomplete_or_changed_cache(self):
        for mode in ("missing", "mismatch", "offline-failure", "symlink"):
            with self.subTest(mode=mode):
                result, calls = self.run_probe(mode)
                self.assertNotEqual(0, result.returncode)
                self.assertNotIn("matched_configurations=4", result.stdout)
                self.assertEqual(1 if mode in ("missing", "symlink") else 2, len(calls))

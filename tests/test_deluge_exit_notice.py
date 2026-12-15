"""Exercise the actual workflow pipe with a disposable child and fake Gradle."""
import os
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest

from tools.interop.deluge_exit_notice import MAX_TAIL, exit_status

ROOT = Path(__file__).resolve().parents[1]
EXIT = b"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=139\n"
CLOCK = b"CHUNKS_DELUGE_PROCESS_TIME: fixture=de utc=2026-12-14T19:11:42Z\n"


class EarlyExitTest(unittest.TestCase):
    def test_only_complete_unique_owned_record(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "de-process.log"
            self.assertIsNone(exit_status(path, "de"))
            for raw in (EXIT, CLOCK, EXIT + CLOCK[:-1], EXIT * 2 + CLOCK,
                        EXIT + CLOCK * 2, EXIT.replace(b"139", b"256") + CLOCK,
                        b"untrusted " + EXIT + CLOCK, b"x" * MAX_TAIL + b"\n" + EXIT + CLOCK):
                path.write_bytes(raw)
                self.assertIsNone(exit_status(path, "de"))
            path.write_bytes(EXIT + CLOCK)
            self.assertEqual(139, exit_status(path, "de"))
            self.assertIsNone(exit_status(path, "de2"))
            link = path.with_suffix(".link")
            link.symlink_to(path)
            self.assertIsNone(exit_status(link, "de"))

    def test_pipe_closes_without_output_on_healthy_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            result = subprocess.run(
                ["bash", "-c", "exec {fd}> >(python3 -m tools.interop.deluge_exit_notice); "
                 "exec {fd}>&-; wait"], cwd=ROOT, env=dict(os.environ, RUNNER_TEMP=tmp),
                capture_output=True, timeout=5)
        self.assertEqual((0, b"", b""), (result.returncode, result.stdout, result.stderr))

    def test_notice_is_live_bounded_and_preserves_gradle_status(self):
        workflow = (ROOT / ".github/workflows/real-client-interop.yml").read_text()
        snippet = workflow.split("broad-before --require-healthy\n", 1)[1].split(
            "          lifetime_status=0", 1)[0]
        script = r"""
        set -eu
        prowlarr=()
        gradle() {
            echo start
            for name in de de2; do
                (
                    set +e
                    bash -c 'exit 17'
                    code=$?
                    echo private
                    echo "CHUNKS_DELUGE_PROCESS: fixture=$name exit_status=$code"
                    echo "CHUNKS_DELUGE_PROCESS_TIME: fixture=$name utc=2026-12-14T19:11:42Z"
                ) > "$RUNNER_TEMP/interop/$name-process.log"
            done
            for ((i=0; i<100; i++)); do
                if [[ $(grep -c CHUNKS_DELUGE_EARLY_EXIT "$RUNNER_TEMP/output") == 2 ]]; then
                    break
                fi
                sleep 0.05
            done
            echo finished
            return 23
        }
        """
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "interop").mkdir()
            output = Path(tmp) / "output"
            with output.open("w") as log:
                result = subprocess.run(
                    ["bash", "-c", textwrap.dedent(script) + snippet + 'exit "$status"'],
                    cwd=ROOT, env=dict(os.environ, RUNNER_TEMP=tmp), stdout=log,
                    stderr=subprocess.PIPE, text=True, timeout=10)
            lines = output.read_text().splitlines()
        self.assertEqual(23, result.returncode, result.stderr)
        self.assertEqual(["start", "CHUNKS_DELUGE_EARLY_EXIT: fixture=de exit_status=17",
                          "CHUNKS_DELUGE_EARLY_EXIT: fixture=de2 exit_status=17", "finished"],
                         lines)

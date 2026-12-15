"""Exercise the same bounded diagnostic filter as the installed runner."""
from pathlib import Path
import subprocess
import unittest


class Aria2QueueDiagnostics(unittest.TestCase):
    def test_exact_fresh_marker_and_closed_categories(self):
        script = (Path(__file__).resolve().parents[1] / "tools/installed_aria2_queue_case.sh").read_text()
        program = script.split("""awk -v marker="$marker" '""", 1)[1].split("' | tee", 1)[0]

        def emit(data):
            return subprocess.run(["awk", "-v", "marker=fresh", program], input=data,
                                  capture_output=True, text=True, check=True).stdout.splitlines()

        earlier = "old\nlimit-UPLOAD-restore\ntransport-DNS\nresult-changed\nnotfresh\n"
        self.assertEqual([], emit(earlier))
        untrusted = "limit-secret-apply\nresult-changed private\ntransport-TIMEOUT raw\n"
        self.assertEqual([], emit(earlier + "fresh\n" + untrusted))
        failed = "fresh\nlimit-CONCURRENT-restore\ntransport-DNS\nlimit-DOWNLOAD-apply\ntransport-TIMEOUT\nresult-unreadable\n"
        self.assertEqual(["CHUNKS_ARIA2_STAGE limit-DOWNLOAD-apply", "CHUNKS_ARIA2_LIMIT result-unreadable",
                          "CHUNKS_ARIA2_TRANSPORT transport-TIMEOUT"], emit(failed + untrusted))
        self.assertEqual(["CHUNKS_ARIA2_STAGE saved"], emit(failed + "fresh\nsaved\n"))
        for stage in ("spare", "make-room"):
            self.assertEqual(["CHUNKS_ARIA2_STAGE " + stage],
                             emit(f"fresh\n{stage}\n{stage} private\n"))

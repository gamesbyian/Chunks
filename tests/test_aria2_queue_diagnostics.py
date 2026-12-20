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
        for stage in ("per-transfer-limits", "connect", "spare", "make-room", "add-refused", "add-submitting", "add-checking", "add-unverified", "add-unclassified"):
            self.assertEqual(["CHUNKS_ARIA2_STAGE " + stage],
                             emit(f"fresh\n{stage}\n{stage} private\n"))


class Aria2RelayTransportTest(unittest.TestCase):
    def test_reused_connection_keeps_requests_separate_and_rejects_bad_framing(self):
        import http.client
        import json
        import sys
        from threading import Thread
        from unittest.mock import patch

        fixture = Path(__file__).resolve().parents[1] / "experiments/remote-client-expansion"
        with patch.object(sys, "path", [str(fixture), *sys.path]):
            from aria2_installed_queue import RelayServer, RelayTransport

        forwarded = []

        class Handler(RelayTransport):
            def do_POST(self):
                try:
                    body, payload = self.read_rpc()
                except ValueError:
                    self.send_error(400)
                    return
                forwarded.append(body)
                self.send_rpc(200, json.dumps({"id": payload["id"]}).encode())

        with RelayServer(("127.0.0.1", 0), Handler) as server:
            worker = Thread(target=server.serve_forever, daemon=True)
            worker.start()
            client = http.client.HTTPConnection(*server.server_address, timeout=3)
            try:
                bodies = [b'{"id":1}', b'{"id":22222}']
                for body in bodies:
                    client.request("POST", "/jsonrpc", body)
                    with client.getresponse() as reply:
                        self.assertEqual(200, reply.status)
                        self.assertEqual(json.loads(body), json.load(reply))
                self.assertEqual(1, server.connections)
                for headers in ([("Content-Length", "2"), ("Content-Length", "2")],
                                [("Transfer-Encoding", "chunked"), ("Content-Length", "2")],
                                [("Content-Length", "8193")]):
                    client.putrequest("POST", "/jsonrpc")
                    for key, value in headers:
                        client.putheader(key, value)
                    client.endheaders(b"{}")
                    with client.getresponse() as reply:
                        self.assertEqual(400, reply.status)
                        self.assertTrue(reply.will_close)
                self.assertEqual(bodies, forwarded)
            finally:
                client.close()
                server.shutdown()
                worker.join()

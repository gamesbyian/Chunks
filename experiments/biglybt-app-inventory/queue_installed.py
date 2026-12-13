#!/usr/bin/env python3
"""Run one installed-app queue move against three stopped disposable jobs."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
from threading import Lock, Thread

from run import READ_ACCESSORS, ROUTE, body_for, docker, exchange, main, token


def exercise(container, secret, command):
    auth = token(secret)
    status, headers, _ = exchange(container, body_for("session-get", fields=["biglybt-version"]), auth)
    assert status == 409
    csrf, = [value.strip() for name, value in headers if name.lower() == "x-transmission-session-id"]

    def read_roster():
        status, _, body = exchange(container, body_for("torrent-get", fields=[
            "queuePosition", "id", "hashString", "name", "status", "metadataPercentComplete",
            "downloadDir", "torrentFile", "addedDate", "downloadedEver", "uploadedEver",
        ]), auth, csrf)
        response = json.loads(body)
        assert status == 200 and response["tag"] == 23 and response["result"] == "success"
        rows = sorted(response["arguments"]["torrents"], key=lambda row: row["queuePosition"])
        assert [row.pop("queuePosition") for row in rows] == [1, 2, 3]
        assert all(row["status"] == 0 and row["metadataPercentComplete"] == 1 for row in rows)
        return rows

    before = read_roster()
    selected = before[-1]["id"]
    assert before[-1]["name"] == "Witness-2.bin"
    dock = ["exec", container, "bash", "-c"]
    docker(*dock, "printf '%s' 'independent synthetic bytes' > /fixture/payloads/queue-marker")
    observed = []
    download, active = "download-queue-size", "active-queue-size"
    edits = [{active: 9}, {download: 2}, {download: 4}, {active: 4}]
    applied = []

    def check_limits():
        status, _, body = exchange(container, body_for("session-get", fields=[
            download, active, "seed-queue-size", "download-queue-enabled"]), auth, csrf)
        assert status == 200
        values = json.loads(body)["arguments"]
        expected = {download: 4, active: 4}
        for edit in applied:
            expected.update(edit)
        assert values["download-queue-enabled"] is True
        assert values[active] == expected[active] and values[download] == expected[download]
        assert values["seed-queue-size"] == expected[download] - expected[active]
        assert read_roster() == [before[0], before[2], before[1]]

    lock = Lock()

    class QueueRelay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            try:
                size = int(self.headers.get("Content-Length", 0))
                if self.path != ROUTE or not 0 < size <= 8192:
                    self.send_error(400)
                    return
                self.connection.settimeout(5)
                request = self.rfile.read(size)
                content = json.loads(request)
                method = content.get("method")
                authorization = self.headers.get("Authorization")
                session = self.headers.get("X-Transmission-Session-Id")
                with lock:
                    if method == "session-set":
                        if (authorization != auth or session != csrf or observed != ["queue-move-up"]
                                or len(applied) >= len(edits) or content.get("arguments") != edits[len(applied)]):
                            self.send_error(403)
                            return
                        check_limits()
                        applied.append(edits[len(applied)])
                    elif method not in READ_ACCESSORS:
                        if (method != "queue-move-up" or content.get("arguments") != {"ids": [selected]}
                                or authorization != auth or session != csrf or observed):
                            self.send_error(403)
                            return
                        observed.append(method)
                    reply = exchange(container, request, authorization, session)
                if reply is None:
                    self.send_error(503)
                    return
            except (ValueError, TimeoutError, subprocess.TimeoutExpired):
                self.send_error(400)
                return
            code, fields, payload = reply
            self.send_response(code)
            for name, value in fields:
                if name.lower() in {"www-authenticate", "x-transmission-session-id"}:
                    self.send_header(name, value.strip())
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    with ThreadingHTTPServer(("127.0.0.1", 0), QueueRelay) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            env = os.environ | {"CHUNKS_BIGLY_DISPOSABLE_ENDPOINT": f"http://127.0.0.1:{server.server_port}{ROUTE}",
                                "CHUNKS_BIGLY_DISPOSABLE_PASSWORD": secret}
            subprocess.run(command, env=env, check=True, timeout=700)
        finally:
            server.shutdown()
            thread.join()
    assert observed == ["queue-move-up"]
    assert applied == edits
    check_limits()
    print("CHUNKS_BIGLYBT_LIMITS fields=2 exact_writes=4 restored=true derived_seed_field=true")
    assert read_roster() == [before[0], before[2], before[1]]
    assert docker(*dock, "find /fixture/payloads -mindepth 1 -printf '%f\\n'").stdout == b"queue-marker\n"
    assert docker(*dock, "cat /fixture/payloads/queue-marker").stdout == b"independent synthetic bytes"
    print("CHUNKS_BIGLYBT_QUEUE native_stopped=3 reviewed_write=1 readback=exact payload_unchanged=true")


if __name__ == "__main__":
    main(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3:], queue_exercise=exercise)

#!/usr/bin/env python3
"""Verified slot change with two disposable trackerless Transmission downloads."""

import base64
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
from threading import Lock, Thread
import time
from urllib.error import HTTPError
from urllib.request import Request, build_opener, ProxyHandler

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools" / "interop"))
from loopback_tracker import bencode


URL = "http://127.0.0.1:19091/transmission/rpc"
ROUTE = "/transmission/rpc"
AUTH = "Basic " + base64.b64encode(b"chunks:chunkspass").decode()
OPENER = build_opener(ProxyHandler({}))
FIELDS = ["id", "hashString", "queuePosition", "status", "name", "downloadedEver", "uploadedEver"]


def request(body, authorization, session):
    headers = {"Content-Type": "application/json"}
    if authorization is not None:
        headers["Authorization"] = authorization
    if session is not None:
        headers["X-Transmission-Session-Id"] = session
    try:
        response = OPENER.open(Request(URL, data=body, headers=headers), timeout=5)
    except HTTPError as failure:
        response = failure
    with response:
        return response.code, response.headers, response.read(1_048_577)


def qualify(command):
    def call(method, **arguments):
        payload = json.dumps({"method": method, "arguments": arguments}).encode()
        status, headers, reply = request(payload, AUTH, None)
        assert status == 409
        status, _, reply = request(payload, AUTH, headers["X-Transmission-Session-Id"])
        assert status == 200
        decoded = json.loads(reply)
        assert decoded["result"] == "success"
        return decoded.get("arguments", {})

    def rows():
        return sorted(call("torrent-get", fields=FIELDS)["torrents"], key=lambda row: row["queuePosition"])

    def wait_status(expected):
        for _ in range(160):
            observed = rows()
            if [row["status"] for row in observed] == expected:
                return observed
            time.sleep(0.1)
        raise AssertionError("Transmission did not reach the expected exact slot state")

    assert rows() == []
    native = call("session-get", fields=["download-queue-enabled", "download-queue-size", "download-dir"])
    original = {k: native[k] for k in ("download-queue-enabled", "download-queue-size")}
    marker = Path(native["download-dir"]) / "chunked-slot-fixture-marker"
    marker.write_bytes(b"Synthetic fixture bytes")
    known = []
    try:
        call("session-set", **{"download-queue-enabled": True, "download-queue-size": 1})
        for name, value in (("queue-running.bin", 5), ("queue-Café  waiting.bin", 9)):
            blocks = hashlib.sha1(bytes([value]) * 16384).digest() * 2
            payload = bencode({"info": {"name": name, "length": 32768, "piece length": 16384,
                                         "pieces": blocks, "private": 1}})
            item = call("torrent-add", metainfo=base64.b64encode(payload).decode(), paused=True)["torrent-added"]
            known.append(item["id"])
        wait_status([0, 0])
        call("torrent-start", ids=known)
        before = wait_status([4, 3])
        assert [row["id"] for row in before] == known
        sent = []
        lock = Lock()

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                try:
                    size = int(self.headers.get("Content-Length", 0))
                    if self.path != ROUTE or not 0 < size <= 8192:
                        self.send_error(400)
                        return
                    self.connection.settimeout(5)
                    payload = self.rfile.read(size)
                    message = json.loads(payload)
                    method = message.get("method")
                    authorization = self.headers.get("Authorization")
                    session = self.headers.get("X-Transmission-Session-Id")
                    with lock:
                        if method not in {"session-get", "torrent-get"}:
                            if (method != "session-set" or message.get("arguments") != {"download-queue-size": 2}
                                    or authorization != AUTH or session is None or sent):
                                self.send_error(403)
                                return
                            sent.append(method)
                        status, headers, reply = request(payload, authorization, session)
                    if len(reply) > 1_048_576:
                        self.send_error(502)
                        return
                    self.send_response(status)
                    for field in ("WWW-Authenticate", "X-Transmission-Session-Id"):
                        if field in headers:
                            self.send_header(field, headers[field])
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(reply)))
                    self.end_headers()
                    self.wfile.write(reply)
                except (ValueError, OSError):
                    self.send_error(400)

        with ThreadingHTTPServer(("127.0.0.1", 0), Relay) as relay:
            worker = Thread(target=relay.serve_forever, daemon=True)
            worker.start()
            try:
                subprocess.run(command, check=True, timeout=360, env=os.environ | {
                    "CHUNKS_TRANSMISSION_QUEUE_RELAY_PORT": str(relay.server_port)})
            finally:
                relay.shutdown()
                worker.join()
        after = wait_status([4, 4])
        assert sent == ["session-set"]
        assert call("session-get", fields=["download-queue-enabled", "download-queue-size"]) == {
            "download-queue-enabled": True, "download-queue-size": 2}
        assert [{k: v for k, v in row.items() if k != "status"} for row in before] == [
            {k: v for k, v in row.items() if k != "status"} for row in after]
        assert marker.read_bytes() == b"Synthetic fixture bytes"
        print("CHUNKS_TRANSMISSION_QUEUE_SLOTS reviewed_waiting=1 exact_limit=2 newly_active=1 writes=1", flush=True)
    finally:
        if known:
            call("torrent-remove", ids=known, **{"delete-local-data": False})
        call("session-set", **original)
        marker.unlink()


if __name__ == "__main__":
    qualify(sys.argv[1:])

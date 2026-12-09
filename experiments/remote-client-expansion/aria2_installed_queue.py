#!/usr/bin/env python3
"""Authorize one exact paused queue move in a disposable native aria2 fixture."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Lock, Thread
from urllib.error import HTTPError
from urllib.request import Request

from aria2_torrent_fixture import Daemon, LOOPBACK, VERSION, free_port, make_fixture


BYSTANDER = "a123000000000020"
TORRENTS = ["a123000000000021", "a123000000000022", "a123000000000023"]
KEYS = ["gid", "status", "bittorrent", "infoHash", "dir", "seeder", "totalLength", "completedLength",
        "uploadLength", "downloadSpeed", "uploadSpeed"]
READS = {"aria2.getVersion", "aria2.getGlobalStat", "aria2.tellActive", "aria2.tellWaiting", "aria2.tellStopped",
         "aria2.tellStatus"}


def exercise(daemon, command):
    tracker = free_port()
    marker = daemon.root / "queue-marker"
    marker.write_bytes(b"Independent aria2 test bytes")
    assert daemon.rpc("addUri", [f"http://{LOOPBACK}:{tracker}/never-open"],
                      {"gid": BYSTANDER, "pause": "true"}) == BYSTANDER
    for index, gid in enumerate(TORRENTS):
        _, metainfo, _ = make_fixture(tracker, f"queue-fixture-{index}.bin")
        daemon.add(metainfo, gid, paused=True)
    before = daemon.rpc("tellWaiting", 0, 513, KEYS)
    assert [row["gid"] for row in before] == [BYSTANDER, *TORRENTS]
    assert all(row["status"] == "paused" for row in before)
    assert not before[0].get("infoHash")
    selected = TORRENTS[-1]
    moves = []
    lock = Lock()

    class Relay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            try:
                length = int(self.headers.get("Content-Length", 0))
                if self.path != "/jsonrpc" or not 0 < length <= 8192:
                    self.send_error(400)
                    return
                self.connection.settimeout(5)
                body = self.rfile.read(length)
                payload = json.loads(body)
                method = payload.get("method")
                with lock:
                    if method not in READS:
                        expected = [f"token:{daemon.token}", selected, 2, "POS_SET"]
                        if method != "aria2.changePosition" or payload.get("params") != expected or moves:
                            self.send_error(403)
                            return
                        moves.append(method)
                    request = Request(f"http://{LOOPBACK}:{daemon.rpc_port}/jsonrpc", data=body,
                                      headers={"Content-Type": "application/json"})
                    try:
                        response = daemon.opener.open(request, timeout=5)
                    except HTTPError as failure:
                        response = failure
                    with response:
                        code, reply = response.code, response.read(1_048_577)
                if len(reply) > 1_048_576:
                    self.send_error(502)
                    return
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)
            except (ValueError, OSError):
                self.send_error(400)

    with ThreadingHTTPServer((LOOPBACK, 0), Relay) as relay:
        worker = Thread(target=relay.serve_forever, daemon=True)
        worker.start()
        try:
            env = os.environ | {"CHUNKS_ARIA2_PORT": str(relay.server_port), "CHUNKS_ARIA2_SECRET": daemon.token}
            subprocess.run(command, check=True, timeout=360, env=env)
        finally:
            relay.shutdown()
            worker.join()
    assert moves == ["aria2.changePosition"]
    assert daemon.rpc("tellWaiting", 0, 513, KEYS) == [before[0], before[1], before[3], before[2]]
    assert all(daemon.rpc("tellStatus", row["gid"], KEYS) == row for row in before)
    assert not daemon.rpc("tellActive", KEYS) and not daemon.rpc("tellStopped", 0, 513, KEYS)
    assert marker.read_bytes() == b"Independent aria2 test bytes"
    assert not any(daemon.root.glob("queue-fixture-*.bin")) and not (daemon.root / "never-open").exists()
    print("CHUNKS_ARIA2_INSTALLED_QUEUE exact_gid_write=1 paused=4 other_download=1 full_readback=true", flush=True)


if __name__ == "__main__":
    with TemporaryDirectory(prefix="chunks-installed-aria2-queue-") as root:
        with Daemon(Path(sys.argv[1]), Path(root) / "aria2", VERSION) as daemon:
            exercise(daemon, sys.argv[2:])

#!/usr/bin/env python3
"""Run a paired Android inspection against a disposable real aria2 queue."""

import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError
from urllib.request import Request

from aria2_torrent_fixture import Daemon, LOOPBACK, STATUS_KEYS, VERSION, free_port, make_fixture, require


def inspect_roster(daemon, command):
    expected = {}
    tracker = free_port()
    bystander = "a123000000000020"
    daemon.rpc("addUri", [f"http://{LOOPBACK}:{tracker}/never-open"], {"gid": bystander, "pause": "true"})
    for index, gid in enumerate(("a123000000000021", "a123000000000022")):
        _, metainfo, digest = make_fixture(tracker, f"queue-fixture-{index}.bin")
        daemon.add(metainfo, gid, paused=True)
        expected[gid] = digest
    marker = daemon.root / "preserve-this-file"
    marker.write_bytes(b"unrelated queue fixture bytes")

    def snapshot():
        rows = daemon.rpc("tellWaiting", 0, 5, STATUS_KEYS)
        require([row["gid"] for row in rows] == [bystander, *expected], "Unexpected complete waiting order")
        require(not daemon.rpc("tellActive", STATUS_KEYS) and not daemon.rpc("tellStopped", 0, 5, STATUS_KEYS),
                "The inspection started or retired a job")
        for row in rows:
            require(row == daemon.status(row["gid"]) and row.get("infoHash") == expected.get(row["gid"]),
                    "Independent GID verification differs from the waiting roster")
            require(row["status"] == "paused" and row["completedLength"] == "0" and row["uploadLength"] == "0",
                    "A fixture is no longer stopped with zero payload traffic")
        return rows

    before = snapshot()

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
                if json.loads(body).get("method") not in {
                    "aria2.getVersion", "aria2.getGlobalStat", "aria2.tellActive", "aria2.tellWaiting", "aria2.tellStopped"
                }:
                    self.send_error(403)
                    return
                request = Request(f"http://{LOOPBACK}:{daemon.rpc_port}/jsonrpc", data=body,
                                  headers={"Content-Type": "application/json"})
                try:
                    response = daemon.opener.open(request, timeout=5)
                except HTTPError as failure:
                    response = failure
                with response:
                    status, data = response.code, response.read(65_537)
                if len(data) > 65_536:
                    self.send_error(502)
                    return
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            except (ValueError, OSError):
                self.send_error(400)

    with ThreadingHTTPServer((LOOPBACK, 0), Relay) as relay:
        worker = Thread(target=relay.serve_forever, daemon=True)
        worker.start()
        try:
            positions = ",".join(f"{row['infoHash']}:{index}" for index, row in enumerate(before, 1) if "infoHash" in row)
            subprocess.run(command, check=True, timeout=360, env=os.environ | {
                "CHUNKS_ARIA2_PORT": str(relay.server_port), "CHUNKS_ARIA2_SECRET": daemon.token,
                "CHUNKS_ARIA2_POSITIONS": positions,
            })
        finally:
            relay.shutdown()
            worker.join()
    require(snapshot() == before, "Read-only installation changed the waiting roster")
    require(marker.read_bytes() == b"unrelated queue fixture bytes" and
            not any(daemon.root.glob("queue-fixture-*.bin")) and not (daemon.root / "never-open").exists(),
            "Read-only installation changed bystander or payload bytes")
    print("CHUNKS_ARIA2_INSPECT: exact stopped registrations, queue positions and original bytes preserved", flush=True)


if __name__ == "__main__":
    with TemporaryDirectory(prefix="chunks-installed-aria2-") as root:
        with Daemon(Path(sys.argv[1]), Path(root) / "aria2", VERSION) as engine:
            inspect_roster(engine, sys.argv[2:])

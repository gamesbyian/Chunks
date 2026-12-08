#!/usr/bin/env python3
"""Run a paired Android inspection against a disposable real aria2 queue."""

import base64
import hashlib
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

from aria2_torrent_fixture import Daemon, LOOPBACK, STATUS_KEYS, VERSION, bencode, free_port, make_fixture, require


def encode(value):
    if isinstance(value, dict):
        return b"d" + b"".join(encode(k) + encode(v) for k, v in sorted(value.items())) + b"e"
    if isinstance(value, list):
        return b"l" + b"".join(encode(v) for v in value) + b"e"
    return bencode(value.encode() if isinstance(value, str) else value)


def multi_file_definition(tracker):
    payload = b"a" * 16783 + b"b" * 31885
    info = {
        "name": "queue-fixture-0.bin", "private": 1, "piece length": 16384,
        "files": [{"path": ["Cafe\u0301.txt"], "length": 16783}, {"path": ["skip.bin"], "length": 31885}],
        "pieces": b"".join(hashlib.sha1(payload[i:i + 16384]).digest() for i in range(0, len(payload), 16384)),
    }
    return encode({"announce": f"http://{LOOPBACK}:{tracker}/announce", "info": info}), hashlib.sha1(encode(info)).hexdigest()


def inspect_roster(daemon, command):
    expected = {}
    selected = "a123000000000021"
    observed_file_reads = []
    tracker = free_port()
    bystander = "a123000000000020"
    daemon.rpc("addUri", [f"http://{LOOPBACK}:{tracker}/never-open"], {"gid": bystander, "pause": "true"})
    for index, gid in enumerate(("a123000000000021", "a123000000000022")):
        if gid == selected:
            metainfo, digest = multi_file_definition(tracker)
            opened = daemon.rpc("addTorrent", base64.b64encode(metainfo).decode(), [],
                                {"gid": gid, "pause": "true", "select-file": "1"})
            require(opened == gid, "Native selected registration differs")
        else:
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
    expected_files = daemon.rpc("getFiles", selected)
    require([(row["length"], row["completedLength"], row["selected"]) for row in expected_files] ==
            [("16783", "0", "true"), ("31885", "0", "false")], "Exact daemon file facts differ")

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
                rpc = json.loads(body)
                method = rpc.get("method")
                if method not in {
                    "aria2.getVersion", "aria2.getGlobalStat", "aria2.tellActive", "aria2.tellWaiting", "aria2.tellStopped",
                    "aria2.tellStatus", "aria2.getFiles"
                }:
                    self.send_error(403)
                    return
                if method in {"aria2.tellStatus", "aria2.getFiles"}:
                    params = rpc.get("params", [])
                    if len(params) < 2 or params[1] != selected:
                        self.send_error(403)
                        return
                    observed_file_reads.append(method)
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
                "CHUNKS_ARIA2_POSITIONS": positions, "CHUNKS_ARIA2_FIXTURE_ROOT": str(daemon.root),
            })
        finally:
            relay.shutdown()
            worker.join()
    require(observed_file_reads == ["aria2.tellStatus", "aria2.getFiles", "aria2.tellStatus"],
            "File read did not inspect exactly one selected native GID")
    require(daemon.rpc("getFiles", selected) == expected_files, "The independent file facts changed")
    require(snapshot() == before, "Read-only installation changed the waiting roster")
    require(marker.read_bytes() == b"unrelated queue fixture bytes" and
            not any(daemon.root.glob("queue-fixture-*.bin")) and not (daemon.root / "never-open").exists(),
            "Read-only installation changed bystander or payload bytes")
    print("CHUNKS_ARIA2_INSPECT: exact stopped registrations, queue positions and original bytes preserved", flush=True)


if __name__ == "__main__":
    with TemporaryDirectory(prefix="chunks-installed-aria2-") as root:
        with Daemon(Path(sys.argv[1]), Path(root) / "aria2", VERSION) as engine:
            inspect_roster(engine, sys.argv[2:])

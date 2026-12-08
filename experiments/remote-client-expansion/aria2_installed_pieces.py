#!/usr/bin/env python3
"""Relay read-only Android requests to three isolated native aria2 registrations."""

import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread
from urllib.error import HTTPError
from urllib.request import Request

from aria2_torrent_fixture import Daemon, LOOPBACK, PIECE_LENGTH, VERSION, bencode, free_port, make_fixture, wait_for


NAME = "aria2 Pie\u0300ces.bin"
SELECTED = "a123000000000031"
UNAVAILABLE = "a123000000000032"
BYSTANDER = "a123000000000033"
KEYS = ["gid", "infoHash", "status", "totalLength", "pieceLength", "numPieces", "bitfield", "completedLength"]


def tail_definition(tracker, payload):
    info = {"length": len(payload), "name": NAME, "private": 1, "piece length": PIECE_LENGTH,
            "pieces": b"".join(hashlib.sha1(payload[start:start + PIECE_LENGTH]).digest()
                               for start in range(0, len(payload), PIECE_LENGTH))}
    return bencode({"announce": f"http://{LOOPBACK}:{tracker}/announce", "info": info}), hashlib.sha1(bencode(info)).hexdigest()


def inspect_pieces(daemon, command):
    tracker = free_port()
    base, pending, pending_hash = make_fixture(tracker, "not-started.bin")
    payload = base + b"unambiguous tail!"
    definition, exact_hash = tail_definition(tracker, payload)
    backing = bytearray(payload)
    for index in set(range(9)) - {0, 2, 8}:
        backing[index * PIECE_LENGTH] ^= 255
    source = daemon.root / NAME
    source.write_bytes(backing)
    daemon.add(definition, SELECTED, paused=False)
    wait_for(lambda: daemon.rpc("tellStatus", SELECTED, KEYS),
             lambda row: row.get("status") == "active" and row.get("bitfield", "").lower() == "a080",
             "aria2 did not confirm the exact fixture bits")
    daemon.rpc("pause", SELECTED)
    wait_for(lambda: daemon.status(SELECTED), lambda row: row["status"] == "paused", "Fixture did not pause")
    daemon.add(pending, UNAVAILABLE, paused=True)
    daemon.rpc("addUri", [f"http://{LOOPBACK}:{tracker}/never-open"], {"gid": BYSTANDER, "pause": "true"})
    roster = daemon.rpc("tellWaiting", 0, 5, KEYS)
    before = {row["gid"]: row for row in roster}
    assert set(before) == {SELECTED, UNAVAILABLE, BYSTANDER} and all(row["status"] == "paused" for row in roster)
    assert (before[SELECTED]["infoHash"], before[SELECTED]["bitfield"].lower()) == (exact_hash, "a080")
    assert before[UNAVAILABLE]["infoHash"] == pending_hash and not before[UNAVAILABLE].get("bitfield")
    assert not before[BYSTANDER].get("infoHash")
    reads = []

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
                if method not in {"aria2.getVersion", "aria2.getGlobalStat", "aria2.tellActive",
                                   "aria2.tellWaiting", "aria2.tellStopped", "aria2.tellStatus"}:
                    self.send_error(403)
                    return
                if method == "aria2.tellStatus":
                    params = rpc.get("params", [])
                    if len(params) != 3 or params[1] not in {SELECTED, UNAVAILABLE} or "bitfield" not in params[2]:
                        self.send_error(403)
                        return
                    reads.append(params[1])
                request = Request(f"http://{LOOPBACK}:{daemon.rpc_port}/jsonrpc", data=body,
                                  headers={"Content-Type": "application/json"})
                try:
                    response = daemon.opener.open(request, timeout=5)
                except HTTPError as failure:
                    response = failure
                with response:
                    code, data = response.code, response.read(65_537)
                if len(data) > 65_536:
                    self.send_error(502)
                    return
                self.send_response(code)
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
            subprocess.run(command, check=True, timeout=360, env=os.environ | {
                "CHUNKS_ARIA2_PORT": str(relay.server_port), "CHUNKS_ARIA2_SECRET": daemon.token,
            })
        finally:
            relay.shutdown()
            worker.join()
    assert reads == [SELECTED, SELECTED, UNAVAILABLE, UNAVAILABLE]
    assert daemon.rpc("tellWaiting", 0, 5, KEYS) == roster
    assert not daemon.rpc("tellActive", KEYS) and not daemon.rpc("tellStopped", 0, 5, KEYS)
    assert source.read_bytes() == backing and not (daemon.root / "not-started.bin").exists()
    assert not (daemon.root / "never-open").exists()
    print("CHUNKS_ARIA2_PIECES: exact selected GIDs, native bits, paused roster and source bytes preserved", flush=True)


if __name__ == "__main__":
    with TemporaryDirectory(prefix="chunks-installed-aria2-pieces-") as root:
        with Daemon(Path(sys.argv[1]), Path(root) / "aria2", VERSION) as engine:
            inspect_pieces(engine, sys.argv[2:])

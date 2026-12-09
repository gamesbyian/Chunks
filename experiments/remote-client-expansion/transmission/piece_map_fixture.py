#!/usr/bin/env python3
"""Verify the native RPC piece bitfield with an isolated actual Transmission daemon."""
import base64
from hashlib import sha1, sha256
import json
from pathlib import Path
import os
import signal
import socket
import subprocess
import time
import sys
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, Request, build_opener

from loopback_tracker import bencode

def run(directory):
    assert directory.resolve().parent == Path(os.environ["RUNNER_TEMP"]).resolve()
    password = os.environ["CHUNKS_TEST_TRANSMISSION_PASSWORD"]
    assert 20 <= len(password) <= 64
    payload = directory / "payload"
    payload.mkdir()
    piece_bytes = 16384
    blocks = [bytes((n,)) * piece_bytes for n in (19, 27, 31)]
    blocks[-1] = blocks[-1][:2000]
    source = blocks[0] + bytes((1,)) * piece_bytes + blocks[2]
    name = "chunks-transmission-three-piece-fixture.bin"
    path = payload / name
    path.write_bytes(source)
    info = {"name": name, "length": len(source), "piece length": piece_bytes,
            "pieces": b"".join(sha1(block).digest() for block in blocks), "private": 1}
    hash_v1 = sha1(bencode(info)).hexdigest()
    metainfo = bencode({"announce": "http://127.0.0.1:1/fixture", "info": info})
    rpc_port = 19092
    username = "chunks-fixture"
    with socket.socket() as port:
        port.bind(("127.0.0.1", rpc_port))
    settings = {
        "rpc-enabled": True, "rpc-port": rpc_port, "rpc-bind-address": "127.0.0.1",
        "rpc-authentication-required": True, "rpc-username": username, "rpc-password": password,
        "rpc-whitelist-enabled": True, "rpc-whitelist": "127.0.0.1", "peer-port-random-on-start": False,
        "port-forwarding-enabled": False, "dht-enabled": False, "pex-enabled": False, "lpd-enabled": False,
        "bind-address-ipv4": "127.0.0.1", "bind-address-ipv6": "::1", "download-dir": str(payload),
    }
    (directory / "settings.json").write_text(json.dumps(settings))
    opener = build_opener(ProxyHandler({}))
    connection = f"http://127.0.0.1:{rpc_port}/transmission/rpc"
    principal = "Basic " + base64.b64encode(f"{username}:{password}".encode()).decode()
    csrf = None

    def rpc(method, arguments, authorization=principal):
        nonlocal csrf
        request = Request(connection, data=json.dumps({"method": method, "arguments": arguments, "tag": 91}).encode(),
                          headers={"Content-Type":"application/json","Authorization":authorization})
        if csrf:
            request.add_header("X-Transmission-Session-Id", csrf)
        try:
            with opener.open(request, timeout=2) as reply:
                data = reply.read(32_769)
                assert len(data) <= 32_768
                data = json.loads(data)
        except HTTPError as failure:
            if failure.code != 409 or authorization != principal or csrf is not None:
                raise
            csrf = failure.headers["X-Transmission-Session-Id"]
            return rpc(method, arguments, authorization)
        assert data["tag"] == 91 and data["result"] == "success"
        return data["arguments"]

    def await_value(get, condition):
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            try:
                value = get()
                if condition(value):
                    return value
            except (URLError, TimeoutError):
                pass
            time.sleep(0.12)
        raise AssertionError("The exact fixture did not reach the expected native state")

    fields = ["hashString", "addedDate", "id", "pieces", "pieceCount", "pieceSize", "totalSize", "downloadDir",
              "haveValid", "haveUnchecked", "metadataPercentComplete", "status"]
    args = {"fields": fields, "ids": [hash_v1]}
    process = subprocess.Popen(["transmission-daemon", "--foreground", "--config-dir", str(directory)],
        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        session = await_value(lambda: rpc("session-get", {"fields": ["version", "rpc-version"]}), bool)
        assert session == {"version": "4.0.5 (a6fe2a64aa)", "rpc-version": 17}
        try:
            rpc("torrent-get", args, "Basic " + base64.b64encode(b"invalid:invalid").decode())
        except HTTPError as error:
            assert error.code == 401
        else:
            raise AssertionError("Wrong principal received piece states")
        assert rpc("torrent-get", {"fields": fields, "ids": ["f" * 40]}) == {"torrents": []}
        added = rpc("torrent-add", {"metainfo": base64.b64encode(metainfo).decode(), "paused": True,
          "download-dir": str(payload)})["torrent-added"]
        assert added["hashString"] == hash_v1
        rpc("torrent-verify", {"ids": [hash_v1]})
        exact, = await_value(lambda: rpc("torrent-get", args)["torrents"],
            lambda rows: len(rows) == 1 and rows[0]["haveValid"] == piece_bytes + 2000 and rows[0]["status"] == 0)
        assert exact["hashString"] == hash_v1 and exact["id"] == added["id"] and exact["addedDate"] > 0
        assert exact["pieceCount"] == 3 and exact["pieceSize"] == piece_bytes and exact["totalSize"] == len(source)
        assert exact["metadataPercentComplete"] == 1 and exact["haveUnchecked"] == 0
        assert base64.b64decode(exact["pieces"], validate=True) == bytes([0b10100000])
        assert exact["downloadDir"] == str(payload)
        assert rpc("torrent-get", args)["torrents"] == [exact]
        assert sha256(path.read_bytes()).digest() == sha256(source).digest()
        (directory / "identity").write_text(hash_v1)
        (directory / "ready").touch()
        deadline = time.monotonic() + 1200
        while time.monotonic() < deadline:
            if (directory / "finish").exists():
                break
            if process.poll() is not None:
                raise AssertionError("The native fixture exited during the Android run")
            time.sleep(0.25)
        else:
            raise AssertionError("The paired Android fixture did not request settlement in time")
        assert rpc("torrent-get", args)["torrents"] == [exact]
        assert sha256(path.read_bytes()).digest() == sha256(source).digest()
        print("CHUNKS_TRANSMISSION_PIECES: exact stopped v1; 3 pieces, 0xA0, 18384 valid bytes; original preserved", flush=True)
        (directory / "verified").touch()
    finally:
        process.send_signal(signal.SIGTERM)
        process.wait(timeout=15)


if __name__ == "__main__":
    run(Path(sys.argv[1]))

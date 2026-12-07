#!/usr/bin/env python3
"""Exercise exact registration, queue order, and payload preservation in a disposable aria2."""
import argparse
import base64
import hashlib
import json
import secrets
import socket
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path


def metainfo(name, payload):
    piece_length = 16384
    pieces = b"".join(hashlib.sha1(payload[i:i + piece_length]).digest()
                      for i in range(0, len(payload), piece_length))
    info = (b"d6:lengthi%de4:name%d:%s12:piece lengthi%de6:pieces%d:%se"
            % (len(payload), len(name), name, piece_length, len(pieces), pieces))
    return b"d4:info" + info + b"e", hashlib.sha1(info).hexdigest()


def wait_for(action):
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        if action():
            return
        time.sleep(0.1)
    raise AssertionError("Timed out waiting for verified client state")


def qualify(binary, root, log):
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        port = reservation.getsockname()[1]
    secret = secrets.token_hex(24)
    config = root / "aria2.conf"
    config.touch(mode=0o600)
    config.write_text(f"rpc-secret={secret}\n", encoding="ascii")
    payload_dir = root / "payloads"
    payload_dir.mkdir()
    process = subprocess.Popen([
        binary, f"--conf-path={config}", "--enable-rpc=true", "--rpc-listen-all=false",
        f"--rpc-listen-port={port}", f"--dir={payload_dir}", "--enable-dht=false",
        "--enable-dht6=false", "--bt-enable-lpd=false", "--enable-peer-exchange=false",
        "--bt-external-ip=127.0.0.1", "--interface=127.0.0.1", "--disable-ipv6=true",
        "--listen-port=49152-49161", "--seed-time=0",
    ], cwd=root, stdout=log, stderr=subprocess.STDOUT)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def api(method, *params, authenticate=True):
        args = [f"token:{secret}", *params] if authenticate else list(params)
        data = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "aria2." + method,
                           "params": args}).encode()
        request = urllib.request.Request(f"http://127.0.0.1:{port}/jsonrpc", data,
                                         {"Content-Type": "application/json"})
        try:
            with opener.open(request, timeout=2) as response:
                return json.load(response)
        except urllib.error.HTTPError as error:
            with error:
                return json.load(error)

    def result(method, *params):
        reply = api(method, *params)
        assert reply.get("id") == 1 and "result" in reply, f"{method} refused"
        return reply["result"]

    def started():
        assert process.poll() is None, "aria2 exited during startup"
        try:
            return result("getVersion")["version"] == "1.37.0"
        except urllib.error.URLError:
            return False

    def status(gid):
        return result("tellStatus", gid, ["status", "infoHash", "gid", "dir", "files"])

    def add(name, data):
        torrent, infohash = metainfo(name.encode(), data)
        gid = result("addTorrent", base64.b64encode(torrent).decode(), [], {"pause": "true"})
        row = status(gid)
        assert gid != infohash and row["infoHash"] == infohash and row["gid"] == gid
        assert row["status"] == "paused" and Path(row["dir"]) == payload_dir
        assert Path(row["files"][0]["path"]) == payload_dir / name
        return gid, infohash

    try:
        wait_for(started)
        assert "error" in api("tellWaiting", 0, 4, authenticate=False)
        payload = bytes(range(256)) * 128
        # An independently known preexisting file. The moved/removed job stays stopped.
        existing = payload_dir / "selected.bin"
        existing.write_bytes(payload)
        bystander = payload_dir / "bystander.marker"
        bystander.write_bytes(b"unrelated data")
        first = add("first.bin", payload)
        selected = add("selected.bin", payload)
        last = add("last.bin", payload)

        def waiting():
            rows = result("tellWaiting", 0, 4, ["gid", "infoHash", "status"])
            assert all(row["status"] == "paused" for row in rows)
            return [(row["gid"], row["infoHash"]) for row in rows]

        assert waiting() == [first, selected, last]
        assert result("changePosition", selected[0], 0, "POS_SET") == 0
        assert waiting() == [selected, first, last]
        assert result("remove", selected[0]) == selected[0]
        wait_for(lambda: waiting() == [first, last])
        removed = api("tellStatus", selected[0], ["status"])
        # Removing a waiting job can discard it immediately without a stopped-result row.
        assert (removed.get("result", {}).get("status") == "removed" or
                removed.get("error", {}).get("message") == f"GID {selected[0]} is not found"), removed
        assert existing.read_bytes() == payload and bystander.read_bytes() == b"unrelated data"

        # Start/Stop one distinct empty job; with no tracker, DHT or peers it cannot download.
        assert result("unpause", first[0]) == first[0]
        wait_for(lambda: status(first[0])["status"] == "active")
        assert result("pause", first[0]) == first[0]
        wait_for(lambda: status(first[0])["status"] == "paused")
        assert status(last[0])["status"] == "paused"
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
    print("aria2 1.37.0: auth refusal, exact stopped Add, queue order, Start/Stop, "
          "session Remove and filesystem preservation passed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("aria2c", type=lambda path: str(Path(path).resolve(strict=True)))
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="chunks-aria2-") as scratch:
        root = Path(scratch)
        with (root / "daemon.log").open("w+") as log:
            try:
                qualify(args.aria2c, root, log)
            except (AssertionError, urllib.error.URLError):
                log.seek(0)
                print(log.read()[-2500:])
                raise


if __name__ == "__main__":
    main()

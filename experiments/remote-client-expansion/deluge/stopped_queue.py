#!/usr/bin/env python3
"""Authenticated stopped queue witness for a disposable Deluge 2.2.0 Web UI."""
from contextlib import ExitStack
from http.client import HTTPConnection
from http.cookies import SimpleCookie
import base64
import hashlib
import json
from pathlib import Path
import secrets
import subprocess
import tempfile
import time

DAEMON_PORT = 58946
WEB_PORT = 18112
HOST = "c0ffee00c0ffee00c0ffee00c0ffee00"
SOURCE = Path("/fixture/loopback_tracker.py")
# bencode matches the independently checked loopback fixture encoder.
import sys
sys.path.insert(0, str(SOURCE.parent))
from loopback_tracker import bencode


def start(stack, program, *args, env=None):
    child = subprocess.Popen([program, *args], stdin=subprocess.DEVNULL,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=env)
    def close():
        if child.poll() is None:
            child.terminate()
            try:
                child.wait(3)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait(2)
    stack.callback(close)
    return child


class Rpc:
    def __init__(self):
        self.ticket = 0
        self.cookie = None

    def call(self, method, *params, error=False):
        self.ticket += 1
        headers = {"Content-Type": "application/json"}
        if self.cookie:
            headers["Cookie"] = self.cookie
        body = json.dumps({"method": method, "params": params, "id": self.ticket})
        connection = HTTPConnection("127.0.0.1", WEB_PORT, timeout=3)
        try:
            connection.request("POST", "/json", body, headers)
            response = connection.getresponse()
            raw = response.read(1_048_577)
            assert response.status == 200 and len(raw) <= 1_048_576
            reply = json.loads(raw)
            assert reply["id"] == self.ticket
            new_cookie = response.getheader("Set-Cookie")
            if new_cookie:
                cookie = SimpleCookie(new_cookie)
                self.cookie = "; ".join(item.key + "=" + item.value for item in cookie.values())
            if error:
                assert reply["error"] is not None, "Web UI accepted an unauthorized fixture call"
                return reply["error"]
            assert reply["error"] is None, (method, reply["error"]["code"])
            return reply["result"]
        finally:
            connection.close()


def wait(action, matches):
    end = time.monotonic() + 10
    while time.monotonic() < end:
        try:
            value = action()
            if matches(value):
                return value
        except OSError:
            pass
        time.sleep(0.15)
    raise AssertionError("Disposable Deluge state did not settle")


def qualify(root, stack):
    config = root / "config"
    config.mkdir()
    destination = root / "payload"
    destination.mkdir()
    # Persisted daemon credentials are disposable and confined to the container.
    (config / "auth").write_text("localclient:" + (password := secrets.token_hex(16)) + ":10\n")
    (config / "core.conf").write_text(json.dumps({"file": 1, "format": 1}) + json.dumps({
        "listen_ports": [51516, 51516], "random_port": False, "listen_interface": "127.0.0.1",
        "dht": False, "lsd": False, "upnp": False, "natpmp": False, "utpex": False,
    }))
    (config / "hostlist.conf").write_text(json.dumps({"file": 3, "format": 1}) + json.dumps({
        "hosts": [[HOST, "127.0.0.1", DAEMON_PORT, "localclient", password]]
    }))
    (destination / "unrelated.marker").write_bytes(b"Deluge bystander fixture")
    start(stack, "deluged", "-d", "-c", str(config), "-p", str(DAEMON_PORT), "-L", "warning")
    start(stack, "deluge-web", "-d", "-c", str(config), "-p", str(WEB_PORT), "-i", "127.0.0.1", "-L", "warning")
    rpc = Rpc()
    wait(lambda: rpc.call("auth.check_session"), lambda value: value is False)
    assert rpc.call("auth.login", "wrong-public-fixture-password") is False
    rpc.call("core.get_torrents_status", {}, ["queue"], error=True)
    assert rpc.call("auth.login", "deluge") is True
    assert rpc.call("auth.change_password", "deluge", (web_key := secrets.token_hex(18))) is True
    rpc = Rpc()
    assert rpc.call("auth.login", web_key) is True
    status = wait(lambda: rpc.call("web.get_host_status", HOST),
                  lambda observed: isinstance(observed, list) and observed[:2] in ([HOST, "Online"], [HOST, "Connected"]))
    assert status[2].startswith("2.2.0"), "Unexpected Deluge daemon version"
    methods = rpc.call("daemon.get_method_list") if status[1] == "Connected" else rpc.call("web.connect", HOST)
    assert isinstance(methods, list) and "core.queue_top" in methods and "core.queue_bottom" in methods

    fields = ["name", "state", "queue", "download_location", "total_done", "time_added"]
    def roster():
        return rpc.call("core.get_torrents_status", {}, fields)
    assert roster() == {}
    expected = []
    for index in range(3):
        name = f"queue-{index}.bin"
        payload = bytes([index + 4]) * 16384
        info = {"length": len(payload), "name": name, "piece length": 16384,
                "pieces": hashlib.sha1(payload).digest(), "private": 1}
        digest = hashlib.sha1(bencode(info)).hexdigest()
        metainfo = bencode({"announce": "http://127.0.0.1:1/synthetic", "info": info})
        actual = rpc.call("core.add_torrent_file", name + ".torrent", base64.b64encode(metainfo).decode(),
                          {"add_paused": True, "download_location": str(destination)})
        assert actual == digest, "Paused Add registered a different identity"
        expected.append(digest)
    before = wait(roster, lambda rows: len(rows) == 3 and all(row["state"] == "Paused" for row in rows.values()))
    positions = sorted(row["queue"] for row in before.values())
    assert positions == [0, 1, 2], ("Noncontiguous stopped queue", positions)
    assert all(row["download_location"] == str(destination) and row["total_done"] == 0 for row in before.values())
    assert sorted(before, key=lambda item: before[item]["queue"]) == expected
    target = expected[-1]
    stable = lambda rows: {key: {name: value for name, value in row.items() if name != "queue"}
                           for key, row in rows.items()}
    rpc.call("core.queue_top", [target])
    front = wait(roster, lambda rows: [rows[key]["queue"] for key in expected] == [1, 2, 0])
    assert stable(front) == stable(before)
    rpc.call("core.queue_bottom", [target])
    assert wait(roster, lambda rows: [rows[key]["queue"] for key in expected] == [0, 1, 2]) == before
    assert list(destination.iterdir()) == [destination / "unrelated.marker"]
    assert (destination / "unrelated.marker").read_bytes() == b"Deluge bystander fixture"
    block = bytes([7]) * 16384
    v2_info = {"file tree": {"v2-synthetic.bin": {"": {
        "length": len(block), "pieces root": hashlib.sha256(block).digest()
    }}}, "name": "v2-synthetic.bin", "piece length": 16384, "meta version": 2}
    v2_digest = hashlib.sha256(bencode(v2_info)).hexdigest()
    v2_torrent = bencode({"announce": "http://127.0.0.1:1/v2", "info": v2_info})
    v2 = rpc.call("core.add_torrent_file", "v2.torrent", base64.b64encode(v2_torrent).decode(),
                  {"add_paused": True, "download_location": str(destination)})
    assert v2 == v2_digest[:40], "The v2 native identifier did not match the expected truncated digest"
    row = rpc.call("core.get_torrent_status", v2, ["queue", "state", "info_hash", "info_hash_v1", "info_hash_v2"])
    assert row["state"] == "Paused" and set(row) == {"queue", "state"}
    print("CHUNKS_DELUGE_QUEUE: authenticated stopped queue, exact front/back readback, all bystanders unchanged; v2 returns only a truncated native ID")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="chunks-deluge-") as path, ExitStack() as stack:
        qualify(Path(path), stack)

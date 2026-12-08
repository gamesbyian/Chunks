#!/usr/bin/env python3
"""Stage and independently read a private synthetic three-piece fixture in a disposable daemon."""
from hashlib import sha1, sha256
from http.client import HTTPConnection
from http.cookies import SimpleCookie
import json
import os
from pathlib import Path
import sys
import time
from urllib.parse import urlencode

from loopback_tracker import bencode

PORT = 19091
HOST = f"http://127.0.0.1:{PORT}"
FIXTURE = "chunks-qbit-piece-map-fixture"
MAX_REPLY = 262144


class Qbittorrent:
    def __init__(self):
        self.cookie = None

    def request(self, path, body=None, content_type="application/x-www-form-urlencoded"):
        conn = HTTPConnection("127.0.0.1", PORT, timeout=4)
        headers = {"Origin": HOST, "Referer": HOST + "/"}
        if self.cookie:
            headers["Cookie"] = self.cookie
        if body is not None:
            headers["Content-Type"] = content_type
        try:
            conn.request("POST" if body is not None else "GET", "/api/v2/" + path, body, headers)
            response = conn.getresponse()
            data = response.read(MAX_REPLY + 1)
            assert len(data) <= MAX_REPLY, "Fixture reply exceeds its read bound"
            ticket = response.getheader("Set-Cookie")
            if ticket:
                cookie = SimpleCookie(ticket)
                names = cookie.keys() & {"SID", f"QBT_SID_{PORT}"}
                assert len(names) == 1, "Unrecognized session cookie"
                name = next(iter(names))
                self.cookie = name + "=" + cookie[name].value
            return response.status, data
        finally:
            conn.close()

    def form(self, path, fields):
        return self.request(path, urlencode(fields).encode())

    def add(self, name, definition):
        form = bytearray()
        boundary = FIXTURE.encode()
        for field, value in {"paused": "true", "stopped": "true", "savepath": "/downloads", "autoTMM": "false"}.items():
            form.extend(b"--" + boundary + b"\r\n")
            form.extend(f'Content-Disposition: form-data; name="{field}"\r\n\r\n{value}\r\n'.encode())
        form.extend(b"--" + boundary + b"\r\n")
        form.extend(f'Content-Disposition: form-data; name="torrents"; filename="{name}.torrent"\r\n'.encode())
        form.extend(b"Content-Type: application/x-bittorrent\r\n\r\n" + definition + b"\r\n--" + boundary + b"--\r\n")
        acknowledgement = self.request("torrents/add", bytes(form), "multipart/form-data; boundary=" + FIXTURE)
        status, payload = acknowledgement
        if status == 200 and payload.lstrip().startswith(b"{"):
            result = json.loads(payload)
            assert result.get("success_count") == 1 and result.get("failure_count") == 0 and result.get("pending_count") == 0
        else:
            assert (status, payload.strip()) in ((200, b"Ok."), (204, b"")), f"Fixture Add was not accepted (HTTP {status})"

    def roster(self):
        status, payload = self.request("torrents/info")
        assert status == 200
        rows = json.loads(payload)
        assert isinstance(rows, list)
        return rows


def fixture():
    piece_size = 16384
    blocks = [bytes((index,)) * piece_size for index in (1, 2, 3)]
    payload = blocks[0] + bytes((165,)) * piece_size + blocks[2]
    info = {"name": "synthetic-qb-piece-state.bin", "length": len(payload), "piece length": piece_size,
            "pieces": b"".join(sha1(block).digest() for block in blocks), "private": 1}
    return info, payload, sha1(bencode(info)).hexdigest()


def main():
    action, directory = sys.argv[1:]
    root = Path(directory)
    info, physical, exact = fixture()
    path = root / "payload" / info["name"]
    if action == "stage":
        with path.open("xb") as output:
            output.write(physical)
        (root / "identity").write_text(exact)
        return
    assert action in ("register", "check")
    rpc = Qbittorrent()
    path_query = "torrents/pieceStates?" + urlencode({"hash": exact})
    assert rpc.request(path_query)[0] == 403
    assert rpc.form("auth/login", {"username": "admin", "password": os.environ["CHUNKS_TEST_QUEUE_PASSWORD"]}) in (
        (200, b"Ok."), (204, b""))
    assert rpc.cookie and rpc.request("app/version") == (200, b"v5.3.1")
    assert rpc.request("torrents/pieceStates?hash=" + "f" * 40)[0] == 404
    if action == "register":
        assert not rpc.roster()
        settings = {"incomplete_files_ext": False, "temp_path_enabled": False}
        assert rpc.form("app/setPreferences", {"json": json.dumps(settings)})[0] == 200
        prefs = json.loads(rpc.request("app/preferences")[1])
        assert all(prefs[key] is value for key, value in settings.items())
        rpc.add(info["name"], bencode({"announce": "http://127.0.0.1:1/fixture", "info": info}))
        wait_for(rpc, lambda rows: len(rows) == 1 and rows[0]["hash"] == exact)
        assert rpc.form("torrents/recheck", {"hashes": exact})[0] == 200
    row = wait_for(rpc, lambda rows: len(rows) == 1 and rows[0]["state"] == "stoppedDL" and
                   rpc.request(path_query) == (200, b"[2,0,2]"))[0]
    assert row["hash"] == exact and row["infohash_v1"] == exact and row["infohash_v2"] == ""
    assert row["completed"] == 32768 and row["name"] == info["name"]
    status, properties = rpc.request("torrents/properties?" + urlencode({"hash": exact}))
    assert status == 200
    props = json.loads(properties)
    assert props["pieces_num"] == 3 and props["total_size"] == len(physical)
    assert sha256(path.read_bytes()).digest() == sha256(physical).digest()
    if action == "register":
        (root / "registration").write_text(str(row["added_on"]))
    else:
        assert str(row["added_on"]) == (root / "registration").read_text()
    print("CHUNKS_QBIT_PIECE_MAP: exact stopped v1 [2,0,2]; original bytes and authenticated boundary verified")


def wait_for(rpc, predicate):
    deadline = time.monotonic() + 25
    while time.monotonic() < deadline:
        rows = rpc.roster()
        if predicate(rows):
            return rows
        time.sleep(0.25)
    raise AssertionError("The exact stopped fixture and native piece evidence did not appear")


if __name__ == "__main__":
    main()



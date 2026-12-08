#!/usr/bin/env python3
"""Check a digest-pinned, offline qBittorrent's mixed stopped queue and reported identity."""
from hashlib import sha1, sha256
from http.client import HTTPConnection
from http.cookies import SimpleCookie
import json
from pathlib import Path
import time
from urllib.parse import urlencode

from loopback_tracker import bencode

PORT = 19091
HOST = f"http://127.0.0.1:{PORT}"
FIXTURE = "chunks-qbit-queue-v2-fixture"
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


def metainfo(kind):
    name = f"disposable-{kind}.bin"
    block = bytes([len(kind)]) * 16384
    info = {"name": name, "piece length": 16384, "private": 1}
    if kind in ("v1", "hybrid"):
        info.update({"length": len(block), "pieces": sha1(block).digest()})
    if kind in ("v2", "hybrid"):
        info.update({"meta version": 2, "file tree": {name: {"": {
            "length": len(block), "pieces root": sha256(block).digest(),
        }}}})
    encoded = bencode(info)
    return name, bencode({"announce": "http://127.0.0.1:1/fixture", "info": info}), (
        sha1(encoded).hexdigest() if kind != "v2" else "",
        sha256(encoded).hexdigest() if kind != "v1" else "",
    )


def stopped_roster(rpc, count):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        rows = rpc.roster()
        if len(rows) == count and all(row["state"] == "stoppedDL" for row in rows):
            return sorted(rows, key=lambda row: row["priority"])
        time.sleep(0.16)
    raise AssertionError("The expected stopped roster was never observed")


def main():
    rpc = Qbittorrent()
    password_file = Path("/auth/temporary-password")
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        try:
            if rpc.request("app/version")[0] == 403:
                break
        except OSError:
            pass
        time.sleep(0.2)
    else:
        raise AssertionError("The unauthenticated WebUI challenge was not observed")
    assert rpc.request("torrents/info")[0] == 403, "Anonymous queue read accepted"
    login = rpc.form("auth/login", {"username": "admin", "password": password_file.read_text().strip()})
    assert login in ((200, b"Ok."), (204, b"")) and rpc.cookie is not None, "Fixture login failed"
    assert rpc.request("app/version") == (200, b"v5.3.1")
    status, preferences = rpc.request("app/preferences")
    assert status == 200 and json.loads(preferences)["queueing_enabled"] is True
    assert not rpc.roster()

    exact = {}
    locators_by_kind = {}
    for kind in ("v1", "v2", "hybrid"):
        name, definition, identity = metainfo(kind)
        exact[name] = identity
        rpc.add(name, definition)
        rows = stopped_roster(rpc, len(exact))
        row = next(row for row in rows if row["name"] == name)
        v1, v2 = identity
        assert (row["infohash_v1"], row["infohash_v2"]) == (v1, v2), "Explicit digest differs from the source info dictionary"
        locator = row["hash"]
        assert len(locator) == 40 and locator in {v1, v2[:40]}, "Unrecognized WebUI locator shape"
        locators_by_kind[kind] = (locator, "v1" if locator == v1 else "truncated-v2")

    rows = stopped_roster(rpc, 3)
    order = [row["hash"] for row in rows]
    assert len(set(order)) == 3 and [row["priority"] for row in rows] == [1, 2, 3]
    assert order == [locators_by_kind[kind][0] for kind in ("v1", "v2", "hybrid")]
    keys = ("name", "infohash_v1", "infohash_v2", "state", "save_path", "download_path", "completed", "added_on")
    baseline = {row["hash"]: tuple(row[key] for key in keys) for row in rows}
    assert all(row["completed"] == 0 and row["save_path"].rstrip("/") == "/downloads" for row in rows)
    original = order[:]
    target = order[-1]
    for command, position in (("topPrio", 0), ("decreasePrio", 1), ("increasePrio", 0), ("bottomPrio", 2)):
        assert rpc.form("torrents/" + command, {"hashes": target})[0] == 200
        expected = [locator for locator in order if locator != target]
        expected.insert(position, target)
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            observed = stopped_roster(rpc, 3)
            assert {row["hash"]: tuple(row[key] for key in keys) for row in observed} == baseline
            readback = [row["hash"] for row in observed]
            assert readback in (order, expected), "A bystander's native order changed unexpectedly"
            if readback == expected:
                break
            time.sleep(0.16)
        else:
            raise AssertionError("The one authorized native queue command did not take effect")
        order = expected
    assert order == original
    print("CHUNKS_QBIT_MIXED_QUEUE: authenticated full v1/v2/hybrid digests, all four hybrid moves, "
          "exact stopped bystanders; pure-v2 locator=" + locators_by_kind["v2"][1] +
          " hybrid locator=" + locators_by_kind["hybrid"][1])


if __name__ == "__main__":
    main()

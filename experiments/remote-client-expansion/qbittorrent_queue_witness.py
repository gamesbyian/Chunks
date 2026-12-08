#!/usr/bin/env python3
"""Verify the download queue on an isolated official qBittorrent image."""

from http.cookies import SimpleCookie
import json
from pathlib import Path
import re
import secrets
import tempfile
from urllib.parse import urlencode

from aria2_queue_witness import metainfo, wait_for
from webui_fixture_probe import container, docker

IMAGE = "qbittorrentofficial/qbittorrent-nox@sha256:e1f616788e97894585e831da5a104aa09c6d91526fd00d5d931fff047dc3d8bf"
ORIGIN = "http://127.0.0.1:8080"


def request(ident, path, body=None, *, cookie=None, content_type="application/x-www-form-urlencoded"):
    args = ["exec", "-i", ident, "curl", "--silent", "--include", "--max-time", "4",
            "--header", "Referer: " + ORIGIN + "/"]
    if cookie:
        args.extend(["--header", "Cookie: " + cookie])
    if body is not None:
        args.extend(["--header", "Content-Type: " + content_type, "--data-binary", "@-"])
    reply = docker(*args, ORIGIN + "/api/v2/" + path, input_data=body, check=False)
    if reply.returncode != 0:
        return None
    header, _, data = reply.stdout.partition(b"\r\n\r\n")
    status, *lines = header.decode("latin-1").split("\r\n")
    fields = [(key.lower(), value.strip()) for key, value in (line.split(":", 1) for line in lines)]
    return int(status.split()[1]), fields, data


def multipart(fields, name, torrent):
    boundary = secrets.token_hex(16)
    parts = [f'--{boundary}\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'.encode()
             for key, value in fields.items()]
    parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="torrents"; filename="{name}.torrent"\r\n'
                 'Content-Type: application/x-bittorrent\r\n\r\n'.encode() + torrent + b"\r\n")
    parts.append(f"--{boundary}--\r\n".encode())
    return b"".join(parts), "multipart/form-data; boundary=" + boundary


def qualify(root):
    payloads = root / "downloads"
    payloads.mkdir()
    marker = payloads / "unrelated.marker"
    marker.write_bytes(b"fixture data outside the queue")
    with container("--user", f"{root.stat().st_uid}:{root.stat().st_gid}",
                   "--mount", f"type=bind,src={payloads},dst=/downloads",
                   "--tmpfs", "/config:rw,mode=1777", "-e", "QBT_LEGAL_NOTICE=confirm", IMAGE) as ident:
        wait_for(lambda: request(ident, "app/version") is not None)
        assert request(ident, "app/version")[0] == 403
        logs = docker("logs", ident)
        password = re.search(rb"temporary password[^\n]*:\s*(\S+)", logs.stdout + logs.stderr, re.IGNORECASE)
        assert password is not None, "The disposable WebUI did not issue a temporary password"
        status, headers, data = request(ident, "auth/login",
            urlencode({"username": "admin", "password": password.group(1).decode()}).encode())
        session_headers = [header for key, header in headers if key == "set-cookie"]
        assert status == 204 and data == b"" and len(session_headers) == 1
        cookie_name = "QBT_SID_8080"
        sid = SimpleCookie(session_headers[0])[cookie_name].value
        cookie = cookie_name + "=" + sid

        def call(path, fields=None, statuses=(200,)):
            status, _, body = request(ident, path, None if fields is None else urlencode(fields).encode(), cookie=cookie)
            assert status in statuses, f"{path} returned HTTP {status}"
            return body

        version = call("app/version").decode()
        assert version == "v5.3.1", version

        def preference():
            return json.loads(call("app/preferences"))["queueing_enabled"]

        call("app/setPreferences", {"json": json.dumps({"queueing_enabled": True})}, statuses=(200, 204))
        assert preference() is True

        def roster():
            return json.loads(call("torrents/info"))

        assert roster() == []
        expected = []
        for index in range(1, 4):
            name = f"queue-{index}.bin"
            payload = bytes(range(256)) * (64 + index)
            torrent, hash_hex = metainfo(name.encode(), payload)
            body, mime = multipart({"savepath": "/downloads", "stopped": "true", "autoTMM": "false"}, name, torrent)
            status, _, response = request(ident, "torrents/add", body, cookie=cookie, content_type=mime)
            assert status == 200
            if response != b"Ok.":
                added = json.loads(response)
                assert added["success_count"] == 1 and added["pending_count"] == 0 and added["failure_count"] == 0
                assert added["added_torrent_ids"] == [hash_hex]
            expected.append(hash_hex)

        def ordered():
            rows = roster()
            assert len(rows) == 3
            assert sorted(row["priority"] for row in rows) == [1, 2, 3]
            assert all(row["state"] == "stoppedDL" and row["save_path"].rstrip("/") == "/downloads"
                       and row["progress"] == 0 for row in rows)
            return sorted(rows, key=lambda row: row["priority"])

        wait_for(lambda: [row["state"] for row in roster()] == ["stoppedDL"] * 3)
        before = ordered()
        assert [row["hash"] for row in before] == expected
        selected = expected[-1]
        call("torrents/topPrio", {"hashes": selected}, statuses=(200, 204))
        wait_for(lambda: [row["hash"] for row in ordered()] == [selected, *expected[:-1]])
        front = ordered()
        assert [row["hash"] for row in front] == [selected, *expected[:-1]]
        stable = lambda row: tuple(row[field] for field in ("hash", "name", "state", "save_path", "progress"))
        assert [stable(row) for row in before] == [stable(row) for row in [*front[1:], front[0]]]
        call("torrents/bottomPrio", {"hashes": selected}, statuses=(200, 204))
        wait_for(lambda: [row["hash"] for row in ordered()] == expected)
        assert [stable(row) for row in ordered()] == [stable(row) for row in before]
        call("torrents/topPrio", {"hashes": "f" * 40}, statuses=(200, 204, 404))
        assert [stable(row) for row in ordered()] == [stable(row) for row in before]
        assert marker.read_bytes() == b"fixture data outside the queue"
        print(f"qBittorrent {version}: authenticated three stopped downloads, exact top/bottom order, unchanged bystanders")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="chunks-qbittorrent-") as scratch:
        qualify(Path(scratch))

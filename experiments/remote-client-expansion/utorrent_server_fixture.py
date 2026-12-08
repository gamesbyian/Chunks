#!/usr/bin/env python3
"""Exercise documented reads against a disposable vendor µTorrent Server."""

import base64
import hashlib
import http.client
import http.cookies
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time
from urllib.parse import urlencode


PORT = 18476
BUILD = 30470
NAME = "chunks-utserver-private.bin"
CONTENT = bytes(index % 233 for index in range(12_193))
MEMBER_INFO = (
    b"d6:lengthi" + str(len(CONTENT)).encode() + b"e4:name"
    + str(len(NAME)).encode() + b":" + NAME.encode()
    + b"12:piece lengthi16384e6:pieces20:" + hashlib.sha1(CONTENT).digest()
    + b"7:privatei1ee"
)
INFO_HASH = hashlib.sha1(MEMBER_INFO).hexdigest()


def auth(username, password):
    return "Basic " + base64.b64encode(f"{username}:{password}".encode()).decode()


def request(path, authorization=None, cookie=None):
    headers = {}
    if authorization is not None:
        headers["Authorization"] = authorization
    if cookie is not None:
        headers["Cookie"] = cookie
    client = http.client.HTTPConnection("127.0.0.1", PORT, timeout=3)
    try:
        client.request("GET", path, headers=headers)
        with client.getresponse() as response:
            data = response.read(128 * 1024 + 1)
            assert len(data) <= 128 * 1024, "Oversized WebUI response"
            return response.status, response.getheader("Set-Cookie"), data
    finally:
        client.close()


def verify(executable, webui_directory, library_directory):
    with tempfile.TemporaryDirectory(prefix="utserver-fixture-") as work:
        root = Path(work)
        payloads = root / "payloads"
        autoload = root / "autoload"
        settings = root / "settings"
        for directory in (payloads, autoload, settings):
            directory.mkdir()
        source = payloads / NAME
        source.write_bytes(CONTENT)
        (autoload / "fixture.torrent").write_bytes(b"d4:info" + MEMBER_INFO + b"e")
        username, password = "chunks-fixture", secrets.token_hex(24)
        config = root / "utserver.conf"
        config.write_text(
            f"ut_webui_port: {PORT}\n"
            f"admin_name: {username}\n"
            f"admin_password: {password}\n"
            f"ut_webui_dir: {webui_directory}\n"
            f"dir_active: {payloads}\n"
            f"dir_autoload: {autoload}\n"
            "bind_ip: 127.0.0.1\n"
            "token_auth_enable: 1\n"
            "localhost_authentication: 1\n"
            "dht: 0\nlsd: 0\npex: 0\nupnp: 0\nnatpmp: 0\n",
            encoding="ascii",
        )
        process = subprocess.Popen(
            [executable, "-configfile", config, "-settingspath", str(settings) + "/"],
            cwd=root,
            env={**os.environ, "LD_LIBRARY_PATH": library_directory},
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        try:
            authorized = auth(username, password)
            deadline = time.monotonic() + 30
            while True:
                if process.poll() is not None:
                    raise RuntimeError(f"Vendor server exited with status {process.returncode}")
                try:
                    status, cookies, token_page = request("/gui/token.html", authorized)
                    break
                except OSError:
                    if time.monotonic() >= deadline:
                        raise RuntimeError("Vendor WebUI did not listen in time") from None
                    time.sleep(0.15)
            assert status == 200, f"Authenticated token request returned {status}"
            token = re.search(rb"<div[^>]*>([A-Za-z0-9_-]{8,128})</div>", token_page)
            assert token is not None, "Token response did not contain a bounded token"
            jar = http.cookies.SimpleCookie(cookies)
            cookie = "; ".join(f"{item.key}={item.coded_value}" for item in jar.values())
            assert cookie, "Authenticated token response did not include a session cookie"
            assert request("/gui/token.html")[0] == 401, "Anonymous token request was accepted"
            assert request("/gui/token.html", auth(username, "incorrect"))[0] == 401, "Incorrect password was accepted"
            assert request("/gui/?list=1", authorized, cookie)[0] in (400, 403), "List without token was accepted"

            def query(**parameters):
                target = "/gui/?" + urlencode({"token": token.group(1).decode(), **parameters})
                status, _, body = request(target, authorized, cookie)
                assert status == 200, f"Authenticated read returned {status}"
                response = json.loads(body)
                assert response.get("build") == BUILD, "Unexpected vendor build"
                return response

            deadline = time.monotonic() + 30
            while True:
                rows = query(list=1).get("torrents")
                assert isinstance(rows, list), "Full inventory was not returned"
                if rows:
                    break
                assert time.monotonic() < deadline, "Fixture did not appear in the autoload inventory"
                time.sleep(0.25)
            assert len(rows) == 1, "Unexpected daemon roster"
            row = rows[0]
            assert row[0].lower() == INFO_HASH and row[2:4] == [NAME, len(CONTENT)], "Inventory identity or length differs"
            files = query(action="getfiles", hash=INFO_HASH).get("files")
            assert isinstance(files, list) and len(files) == 2 and files[0].lower() == INFO_HASH, "File roster identity differs"
            assert len(files[1]) == 1 and files[1][0][:2] == [NAME, len(CONTENT)], "File name or length differs"
            assert source.read_bytes() == CONTENT, "Fixture source bytes changed"
            print("CHUNKS_UTORRENT_LINUX: build=30470 inventory=exact files=exact auth=verified token=required bytes=12193")
        finally:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)


if __name__ == "__main__":
    verify("/fixture/bin/utserver", "/fixture/bin", "/fixture/lib")

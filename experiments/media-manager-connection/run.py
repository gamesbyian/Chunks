#!/usr/bin/env python3
"""Verify health and configured roots from one pinned offline media manager."""

import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import xml.etree.ElementTree as xml


MANAGERS = {
    "Sonarr": ("lscr.io/linuxserver/sonarr@sha256:c36c8bb62f8d935799f49302abe37d5837471db2b0905703cd0eae548fb3a2cf",
               "/app/sonarr/bin/Sonarr", "4.0.20.3014"),
    "Radarr": ("lscr.io/linuxserver/radarr@sha256:751d7e70b06fc824806d70b652f08d7ff347cf06725b14460fb36cea03bafd78",
               "/app/radarr/bin/Radarr", "7.0.3.10918"),
}
STATUS = "/api/v3/system/status"
HEALTH = "/api/v3/health"
FOLDERS = "/api/v3/rootfolder"
FOLDER = "/chunks-library/Library Café"
COMMAND = "exec 3<>/dev/tcp/127.0.0.1/18989 && cat >&3 && cat <&3"
COMMANDS = "/api/v3/command"
SCAN = {"Sonarr": "DownloadedEpisodesScan", "Radarr": "DownloadedMoviesScan"}
IMPORT_FOLDER = "/chunks-library/complete/Chunks Import Fixture"
AUTO_FOLDER = "/chunks-library/complete/Chunks Automatic Fixture"
IMPORT = os.environ.get("CHUNKS_MANAGER_IMPORT") == "1"


def docker(*args, check=True, data=None):
    return subprocess.run(["docker", *args], input=data, capture_output=True, check=check, timeout=180)


def exchange(container, route, key=None, fixture_setup=None, relayed_post=None):
    method = "GET" if fixture_setup is None and relayed_post is None else "POST"
    request = f"{method} {route} HTTP/1.0\r\nHost: 127.0.0.1\r\nConnection: close\r\n"
    if key is not None:
        request += f"X-Api-Key: {key}\r\n"
    body = b"" if fixture_setup is None else json.dumps(fixture_setup).encode("ascii")
    if fixture_setup is not None:
        assert route == FOLDERS and fixture_setup == {"path": FOLDER} and key is not None
        request += f"Content-Type: application/json\r\nContent-Length: {len(body)}\r\n"
    if relayed_post is not None:
        assert route == COMMANDS and key is not None and fixture_setup is None
        body = relayed_post
        request += f"Content-Type: application/json\r\nContent-Length: {len(body)}\r\n"
    reply = docker("exec", "-i", container, "bash", "-c", COMMAND, check=False,
                   data=(request + "\r\n").encode() + body).stdout
    header, separating, body = reply.partition(b"\r\n\r\n")
    if not separating or len(body) > 1_048_576:
        return 503, b""
    return int(header.splitlines()[0].split()[1]), body


def main(manager, command):
    image, entrypoint, version = MANAGERS[manager]
    with tempfile.TemporaryDirectory(prefix="chunks-media-manager-") as temp:
        root = Path(temp)
        library = root / "test-library"
        sample = library / "Library Café"
        sample.mkdir(parents=True)
        marker = sample / "unchanged.txt"
        marker.write_bytes(b"Independent fixture bytes")
        completed = library / "complete" / "Chunks Import Fixture"
        completed.mkdir(parents=True)
        seeding = completed / "seeding-payload.bin"
        seeding.write_bytes(b"Seeding bytes the import must never move or delete")
        automatic = completed.parent / "Chunks Automatic Fixture"
        automatic.mkdir()
        control = automatic / "keep.bin"
        control.write_bytes(b"Automatic scan sentinel")
        key = secrets.token_hex(16)
        if os.environ.get("GITHUB_ACTIONS") == "true":
            print(f"::add-mask::{key}", flush=True)
        config = xml.Element("Config")
        for field, value in {"BindAddress": "127.0.0.1", "Port": "18989", "LaunchBrowser": "False",
                             "ApiKey": key, "AuthenticationMethod": "Forms", "AuthenticationRequired": "Enabled",
                             "LogLevel": "Error", "Branch": "main", "UpdateMechanism": "Docker"}.items():
            xml.SubElement(config, field).text = value
        config_path = root / "config.xml"
        xml.ElementTree(config).write(config_path)
        container = docker("run", "--detach", "--rm", "--network", "none",
                           "--user", f"{root.stat().st_uid}:{root.stat().st_gid}", "--env", "HOME=/fixture",
                           "--mount", f"type=bind,src={root},dst=/fixture",
                           "--mount", f"type=bind,src={library},dst=/chunks-library",
                           "--entrypoint", entrypoint, image,
                           "-nobrowser", "-data=/fixture").stdout.decode().strip()
        try:
            deadline = time.monotonic() + 30
            while time.monotonic() < deadline:
                if exchange(container, STATUS)[0] == 401:
                    break
                time.sleep(0.25)
            else:
                raise AssertionError("The manager did not offer an authenticated fixture status")
            assert exchange(container, STATUS, "0" * 32)[0] == 401
            assert exchange(container, HEALTH)[0] == 401
            assert exchange(container, FOLDERS)[0] == 401
            code, content = exchange(container, STATUS, key)
            assert code == 200
            info = json.loads(content)
            assert (info["appName"], info["version"]) == (manager, version)
            code, empty = exchange(container, FOLDERS, key)
            assert code == 200 and json.loads(empty) == []
            code, _ = exchange(container, FOLDERS, key, fixture_setup={"path": FOLDER})
            assert code in {200, 201}, code
            code, content = exchange(container, FOLDERS, key)
            rows = json.loads(content)
            assert code == 200 and len(rows) == 1
            assert rows[0]["path"] == FOLDER and rows[0]["accessible"] is True
            assert type(rows[0]["freeSpace"]) is int and rows[0]["freeSpace"] > 0
            code, health = exchange(container, HEALTH, key)
            assert code == 200 and json.loads(health) == []
            saved_config = hashlib.sha256(config_path.read_bytes()).digest()

            class Relay(BaseHTTPRequestHandler):
                def log_message(self, *_):
                    pass

                def do_POST(self):
                    api_header = self.headers.get("X-Api-Key")
                    length = int(self.headers.get("Content-Length") or 0)
                    payload = self.rfile.read(length) if 0 < length <= 16384 else b""
                    if not IMPORT or self.path != COMMANDS or api_header is None or len(api_header) != 32 or not payload:
                        self.send_error(400)
                        return
                    posted.append(json.loads(payload))
                    status, body = exchange(container, self.path, api_header, relayed_post=payload)
                    self.send_response(status)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)

                def do_GET(self):
                    api_header = self.headers.get("X-Api-Key")
                    command_read = IMPORT and (self.path == COMMANDS or (
                        self.path.startswith(COMMANDS + "/") and self.path[len(COMMANDS) + 1:].isdigit()))
                    if (self.path not in {STATUS, HEALTH, FOLDERS} and not command_read) or (
                        api_header is not None and (len(api_header) != 32 or any(c not in "0123456789abcdef" for c in api_header))
                    ):
                        self.send_error(400)
                        return
                    status, body = exchange(container, self.path, api_header)
                    self.send_response(status)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)

            posted = []
            with ThreadingHTTPServer(("127.0.0.1", 0), Relay) as relay:
                thread = threading.Thread(target=relay.serve_forever, daemon=True)
                thread.start()
                try:
                    env = os.environ | {"CHUNKS_MANAGER_FIXTURE_PORT": str(relay.server_port),
                                        "CHUNKS_MANAGER_FIXTURE_VALUE": key,
                                        "CHUNKS_MANAGER_FIXTURE_KIND": manager}
                    subprocess.run(command, env=env, check=True, timeout=550)
                finally:
                    relay.shutdown()
                    thread.join()
            assert hashlib.sha256(config_path.read_bytes()).digest() == saved_config
            assert exchange(container, HEALTH, key) == (200, health)
            code, after = exchange(container, FOLDERS, key)
            assert code == 200
            assert [(row["id"], row["path"], row["accessible"]) for row in json.loads(after)] == [
                (rows[0]["id"], FOLDER, True)
            ]
            assert marker.read_bytes() == b"Independent fixture bytes"
            assert seeding.read_bytes() == b"Seeding bytes the import must never move or delete"
            if IMPORT:
                assert control.read_bytes() == b"Automatic scan sentinel"
                assert posted == [
                    {"name": SCAN[manager], "path": IMPORT_FOLDER, "importMode": "Copy"},
                    {"name": SCAN[manager], "path": AUTO_FOLDER, "importMode": "Copy", "downloadClientId": "A" * 40},
                ], posted
                code, listed = exchange(container, COMMANDS, key)
                assert code == 200
                scans = [row for row in json.loads(listed) if row.get("name") == SCAN[manager]]
                assert len(scans) == 2 and len({row["id"] for row in scans}) == 2
                assert {row["body"]["path"] for row in scans} == {IMPORT_FOLDER, AUTO_FOLDER}
                for row in scans:
                    assert row["body"].get("importMode") in {"copy", "Copy"}
                    assert row["status"] in {"completed", "failed"}, row["status"]
                    mode = "automatic" if row["body"]["path"] == AUTO_FOLDER else "manual"
                    print(f"CHUNKS_MANAGER_FIXTURE: native {manager} {version} {mode} copy-only scan command "
                          f"{row['id']} {row['status']}, seeding bytes unchanged", flush=True)
            print(f"CHUNKS_MANAGER_FIXTURE: native {manager} {version} health, library folder, authentication and original bytes verified", flush=True)
        finally:
            docker("stop", "--time", "3", container, check=False)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2:])

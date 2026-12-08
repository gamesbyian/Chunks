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


def docker(*args, check=True, data=None):
    return subprocess.run(["docker", *args], input=data, capture_output=True, check=check, timeout=180)


def exchange(container, route, key=None, fixture_setup=None):
    method = "GET" if fixture_setup is None else "POST"
    request = f"{method} {route} HTTP/1.0\r\nHost: 127.0.0.1\r\nConnection: close\r\n"
    if key is not None:
        request += f"X-Api-Key: {key}\r\n"
    body = b"" if fixture_setup is None else json.dumps(fixture_setup).encode("ascii")
    if fixture_setup is not None:
        assert route == FOLDERS and fixture_setup == {"path": FOLDER} and key is not None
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

                def do_GET(self):
                    api_header = self.headers.get("X-Api-Key")
                    if self.path not in {STATUS, HEALTH, FOLDERS} or (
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
            print(f"CHUNKS_MANAGER_FIXTURE: native {manager} {version} health, library folder, authentication and original bytes verified", flush=True)
        finally:
            docker("stop", "--time", "3", container, check=False)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2:])

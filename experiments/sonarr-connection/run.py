#!/usr/bin/env python3
"""Relay two read accessors to a pinned Sonarr fixture without container egress."""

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


IMAGE = "lscr.io/linuxserver/sonarr@sha256:c36c8bb62f8d935799f49302abe37d5837471db2b0905703cd0eae548fb3a2cf"
STATUS = "/api/v3/system/status"
HEALTH = "/api/v3/health"
COMMAND = "exec 3<>/dev/tcp/127.0.0.1/18989 && cat >&3 && cat <&3"


def docker(*args, check=True, data=None):
    return subprocess.run(["docker", *args], input=data, capture_output=True, check=check, timeout=180)


def exchange(container, route, key=None):
    request = f"GET {route} HTTP/1.0\r\nHost: 127.0.0.1\r\nConnection: close\r\n"
    if key is not None:
        request += f"X-Api-Key: {key}\r\n"
    reply = docker("exec", "-i", container, "bash", "-c", COMMAND, check=False,
                   data=(request + "\r\n").encode()).stdout
    header, separating, body = reply.partition(b"\r\n\r\n")
    if not separating or len(body) > 1_048_576:
        return 503, b""
    return int(header.splitlines()[0].split()[1]), body


def main(command):
    with tempfile.TemporaryDirectory(prefix="chunks-sonarr-") as temp:
        root = Path(temp)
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
                           "--entrypoint", "/app/sonarr/bin/Sonarr", IMAGE,
                           "-nobrowser", "-data=/fixture").stdout.decode().strip()
        try:
            deadline = time.monotonic() + 30
            while time.monotonic() < deadline:
                if exchange(container, STATUS)[0] == 401:
                    break
                time.sleep(0.25)
            else:
                raise AssertionError("Sonarr did not offer an authenticated fixture status")
            assert exchange(container, STATUS, "0" * 32)[0] == 401
            assert exchange(container, HEALTH)[0] == 401
            code, content = exchange(container, STATUS, key)
            assert code == 200
            info = json.loads(content)
            assert (info["appName"], info["version"]) == ("Sonarr", "4.0.20.3014")
            code, content = exchange(container, HEALTH, key)
            assert code == 200 and json.loads(content) == []
            saved_config = hashlib.sha256(config_path.read_bytes()).digest()

            class Relay(BaseHTTPRequestHandler):
                def log_message(self, *_):
                    pass

                def do_GET(self):
                    api_header = self.headers.get("X-Api-Key")
                    if self.path not in {STATUS, HEALTH} or (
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
                    env = os.environ | {"CHUNKS_SONARR_FIXTURE_PORT": str(relay.server_port),
                                        "CHUNKS_SONARR_FIXTURE_VALUE": key}
                    subprocess.run(command, env=env, check=True, timeout=400)
                finally:
                    relay.shutdown()
                    thread.join()
            assert hashlib.sha256(config_path.read_bytes()).digest() == saved_config
            assert exchange(container, HEALTH, key) == (200, content)
            print("CHUNKS_SONARR_FIXTURE: native Sonarr v4 status and health, authentication and settings verified", flush=True)
        finally:
            docker("stop", "--time", "3", container, check=False)


if __name__ == "__main__":
    main(sys.argv[1:])

#!/usr/bin/env python3
"""Run a read-only app cohort against the pinned BiglyBT in an offline namespace."""

import base64
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
from threading import Thread
import time
from zipfile import ZipFile

ENGINE = "c7fc16ec2ae9c60c331318d79f1fde25e7cce4421b469ef1ef120aaeb3cb384a"
PLUGIN = "94a2653484c891be318c97c05df2ac10da66fefbdb82a79d2b5a955a558ae3ba"
JDK = "eclipse-temurin@sha256:8fa8154a51eb54bcc7d2579576ed1003beeb81e1efd6b9b2e2bee92d3e42ece3"
ROUTE = "/transmission/rpc"
ON_CONTAINER = "exec 3<>/dev/tcp/127.0.0.1/18096 && cat >&3 && cat <&3"
READ_ACCESSORS = {"session-get", "session-stats", "torrent-get"}


def docker(*args, data=None, check=True):
    return subprocess.run(["docker", *args], input=data, capture_output=True, timeout=180, check=check)


def exchange(container, body, authorization=None, csrf=None):
    fields = [f"POST {ROUTE} HTTP/1.0", "Host: 127.0.0.1:18096", "Connection: close",
              "Content-Type: application/json", f"Content-Length: {len(body)}"]
    if authorization:
        if not re.fullmatch(r"Basic [A-Za-z0-9+/=]{1,512}", authorization):
            raise ValueError("Unexpected fixture authentication scheme")
        fields.append("Authorization: " + authorization)
    if csrf:
        if not re.fullmatch(r"[!-~]{1,256}", csrf):
            raise ValueError("Invalid fixture session challenge")
        fields.append("X-Transmission-Session-Id: " + csrf)
    raw = "\r\n".join(fields).encode("ascii") + b"\r\n\r\n" + body
    result = docker("exec", "-i", container, "bash", "-c", ON_CONTAINER, data=raw, check=False)
    head, separator, payload = result.stdout.partition(b"\r\n\r\n")
    if result.returncode or not separator or len(payload) > 4_194_304:
        return None
    status, *headers = head.decode("ascii").split("\r\n")
    return int(status.split()[1]), [entry.split(":", 1) for entry in headers], payload


def token(secret):
    return "Basic " + base64.b64encode(f"chunks-fixture:{secret}".encode()).decode()


def body_for(method, **arguments):
    return json.dumps({"method": method, "arguments": arguments, "tag": 23}).encode()


def seed_inventory(container, secret, payload_directory, *, queue=False):
    hello = body_for("session-get", fields=["biglybt-version", "version", "rpc-version"])
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        anonymous = exchange(container, hello)
        if anonymous and anonymous[0] == 401:
            break
        time.sleep(0.2)
    else:
        raise AssertionError("Authenticated BiglyBT fixture did not become ready")
    authorization = token(secret)
    challenge = exchange(container, hello, authorization)
    assert challenge[0] == 409
    csrf, = [value.strip() for name, value in challenge[1] if name.lower() == "x-transmission-session-id"]

    def call(method, **arguments):
        status, _, body = exchange(container, body_for(method, **arguments), authorization, csrf)
        result = json.loads(body)
        assert status == 200 and result["tag"] == 23 and result["result"] == "success"
        return result["arguments"]

    hashes = []
    markers = {}
    for index in range(3 if queue else 2):
        name = f"Witness-{index}.bin".encode()
        payload = bytes(range(256)) * (100 + index)
        if not queue:
            path = payload_directory / name.decode()
            path.write_bytes(payload)
            markers[path] = hashlib.sha256(payload).digest()
        pieces = b"".join(hashlib.sha1(payload[start:start + 16384]).digest() for start in range(0, len(payload), 16384))
        info = (b"d6:lengthi%de4:name%d:%s12:piece lengthi16384e6:pieces%d:%se"
                % (len(payload), len(name), name, len(pieces), pieces))
        torrent = base64.b64encode(b"d4:info" + info + b"e").decode()
        row = call("torrent-add", metainfo=torrent, paused=True, **{"download-dir": "/fixture/payloads"})["torrent-added"]
        digest = hashlib.sha1(info).hexdigest()
        assert row["hashString"].lower() == digest
        hashes.append(digest)
    pending = "e" * 40
    expected = dict.fromkeys(hashes, 1.0)
    if not queue:
        call("torrent-add", filename=f"magnet:?xt=urn:btih:{pending}&dn=Pending", paused=True,
             **{"download-dir": "/fixture/payloads"})
        expected[pending] = 0.0

    def snapshot():
        rows = call("torrent-get", fields=["id", "hashString", "metadataPercentComplete", "status"])["torrents"]
        result = {}
        for row in rows:
            digest = row["hashString"].lower()
            # An offline unresolved magnet moves between XMWebUI's metadata states on its own.
            # Its native ID and percentage must stay exact. Both complete rows must stay stopped.
            result[digest] = (row["id"], row["metadataPercentComplete"], None if digest == pending else row["status"])
        return result

    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        before = snapshot()
        by_hash = {digest: fields[1] for digest, fields in before.items()}
        if by_hash == expected and all(before[h][2] == 0 for h in hashes):
            return hashes[0], markers, before, snapshot
        time.sleep(0.15)
    raise AssertionError("Incomplete or wrong fixture roster")


def serve(container, secret, expected_hash, command):
    class Relay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            try:
                size = int(self.headers.get("Content-Length", 0))
                if self.path != ROUTE or not 0 < size <= 8192:
                    self.send_error(400)
                    return
                self.connection.settimeout(5)
                request = self.rfile.read(size)
                if json.loads(request).get("method") not in READ_ACCESSORS:
                    self.send_error(403)
                    return
                result = exchange(container, request, self.headers.get("Authorization"),
                                  self.headers.get("X-Transmission-Session-Id"))
                if result is None:
                    self.send_error(503)
                    return
            except (ValueError, TimeoutError, subprocess.TimeoutExpired):
                self.send_error(400)
                return
            status, headers, response = result
            self.send_response(status)
            for name, value in headers:
                if name.lower() in {"www-authenticate", "x-transmission-session-id"}:
                    self.send_header(name, value.strip())
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(response)))
            self.end_headers()
            self.wfile.write(response)

    with ThreadingHTTPServer(("127.0.0.1", 0), Relay) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            env = os.environ | {"CHUNKS_BIGLY_DISPOSABLE_ENDPOINT": f"http://127.0.0.1:{server.server_port}{ROUTE}",
                                "CHUNKS_BIGLY_DISPOSABLE_PASSWORD": secret,
                                "CHUNKS_BIGLY_EXPECTED_HASH": expected_hash.upper()}
            subprocess.run(command, env=env, check=True, timeout=700)
        finally:
            server.shutdown()
            thread.join()


def main(engine, plugin, command, *, queue_exercise=None):
    assert hashlib.sha256(engine.read_bytes()).hexdigest() == ENGINE
    assert hashlib.sha256(plugin.read_bytes()).hexdigest() == PLUGIN
    with tempfile.TemporaryDirectory(prefix="chunks-bigly-app-") as stage:
        root = Path(stage)
        (root / "payloads").mkdir()
        shutil.copy(engine, root / "BiglyBT.jar")
        shutil.copy(Path(__file__).with_name("HeadlessBigly.java"), root)
        with ZipFile(plugin) as archive:
            archive.extractall(root / "profile/plugins/xmwebui")
        secret = secrets.token_hex(18)
        docker("pull", JDK)
        if os.environ.get("GITHUB_ACTIONS") == "true":
            print(f"::add-mask::{secret}", flush=True)
        container = docker("run", "--detach", "--rm", "--network", "none",
                           "--user", f"{root.stat().st_uid}:{root.stat().st_gid}",
                           "--mount", f"type=bind,src={root},dst=/fixture",
                           "-e", f"CHUNKS_FIXTURE_SECRET={secret}",
                           "--entrypoint", "/opt/java/openjdk/bin/java", JDK,
                           "-Djava.awt.headless=true", "-Dazureus.config.path=/fixture/profile",
                           "-Dazureus.install.path=/fixture", "-cp", "/fixture/BiglyBT.jar",
                           "/fixture/HeadlessBigly.java").stdout.decode().strip()
        try:
            expected_hash, markers, before, snapshot = seed_inventory(
                container, secret, root / "payloads", queue=queue_exercise is not None
            )
            if queue_exercise is None:
                serve(container, secret, expected_hash, command)
                after = snapshot()
                # Synthetic hashes, native IDs, percentages and states only.
                assert after == before, {digest: (before.get(digest), after.get(digest))
                                         for digest in before.keys() | after.keys() if before.get(digest) != after.get(digest)}
                assert {path: hashlib.sha256(path.read_bytes()).digest() for path in markers} == markers
                print("CHUNKS_BIGLY_FIXTURE: both exact stopped rows, unresolved metadata and original payload bytes preserved", flush=True)
            else:
                queue_exercise(container, secret, command)
        finally:
            docker("stop", "--time", "3", container, check=False)


if __name__ == "__main__":
    main(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3:])

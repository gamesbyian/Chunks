#!/usr/bin/env python3
"""Isolated qualification of the vendor BitComet Linux package on loopback."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import tempfile
import time
from xml.etree import ElementTree


PACKAGE_SHA256 = "74f5380902a8a5d24a50190af19c7d740743dd9b4955dad9737763db1da90847"
FIXTURE_IMAGE = "ubuntu@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391"
FIXTURE_USER = "65534:65534"
USERNAME = "chunks-fixture"


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def docker(*args, payload=None, env=None):
    return subprocess.run(["docker", *args], input=payload, env=env,
                          capture_output=True, check=False, timeout=25)


def exchange(container, path, *, secret=None, body=None):
    if isinstance(body, bytes):
        data, media = body, "multipart/form-data; boundary=chunksTest"
    else:
        data, media = json.dumps(body).encode() if body is not None else b"", "application/json"
    method = "GET" if body is None else "POST"
    headers = [f"{method} {path} HTTP/1.0", "Host: 127.0.0.1", "Connection: close"]
    if secret is not None:
        token = base64.b64encode(f"{USERNAME}:{secret}".encode()).decode()
        headers.append("Authorization: Basic " + token)
    if body is not None:
        headers.extend([f"Content-Type: {media}", f"Content-Length: {len(data)}"])
    wire = "\r\n".join(headers).encode() + b"\r\n\r\n" + data
    reply = docker("exec", "-i", container, "/bin/bash", "-c",
                   "exec 3<>/dev/tcp/127.0.0.1/8080 && cat >&3 && head -c 65537 <&3", payload=wire)
    if reply.returncode != 0 or not reply.stdout:
        return None
    require(len(reply.stdout) <= 65536, "Fixture response exceeds its byte budget")
    header, separator, rest = reply.stdout.partition(b"\r\n\r\n")
    require(bool(separator), "Fixture response has no complete header")
    status, *lines = header.decode("latin-1").split("\r\n")
    fields = {name.lower(): value.strip() for name, value in (line.split(":", 1) for line in lines)}
    return int(status.split()[1]), fields, rest


def verify_xml(container, secret):
    path = "/panel/task_list_xml"
    for credential in (None, "wrong-fixture-password"):
        require(exchange(container, path, secret=credential)[0] == 401, "Unapproved XML access")

    def inventory():
        status, headers, raw = exchange(container, path, secret=secret)
        require(status == 200 and headers.get("content-type", "").startswith("text/xml") and
                b"<!DOCTYPE" not in raw.upper() and b"\0" not in raw, "Unexpected XML response")
        root = ElementTree.fromstring(raw)
        require(root.tag == "task_list" and root.findtext("total_task_num") == str(len(root.findall("task"))),
                "Incomplete vendor task list")
        return root

    require(not inventory().findall("task"), "Expected a fresh disposable profile")
    # Fixture setup only. Submit one synthetic torrent through the daemon's own form.
    status, _, page = exchange(container, "/panel/task_add_bt", secret=secret)
    require(status == 200 and any(all(field in form.lower() for field in
            (b"multipart/form-data", b"post", b"/panel/task_add_bt_result"))
            for form in re.findall(rb"<form[^>]+>", page, re.I)), "Vendor upload form changed")
    info = (b"d6:lengthi16384e4:name16:chunks-proof.bin12:piece lengthi16384e6:pieces20:" +
            hashlib.sha1(bytes(16384)).digest() + b"e")
    upload = (b'--chunksTest\r\nContent-Disposition: form-data; name="torrent_file"; filename="fixture.torrent"\r\n'
              b'Content-Type: application/x-bittorrent\r\n\r\nd4:info' + info +
              b'e\r\n--chunksTest\r\nContent-Disposition: form-data; name="save_path"\r\n\r\n/profile/\r\n--chunksTest--\r\n')
    require(exchange(container, "/panel/task_add_bt_result", secret=secret, body=upload)[0] == 200,
            "Synthetic fixture submission failed")
    for _ in range(20):
        root = inventory()
        if root.findtext("running_task_num") == "1":
            break
        time.sleep(0.25)
    tasks = root.findall("task")
    require(len(tasks) == 1 and root.findtext("running_task_num") == "1", "Expected one running task")
    expected = {"name": "chunks-proof.bin", "type": "BT", "state": "running", "size": "16384",
                "infohash": hashlib.sha1(info).hexdigest(), "infohash_v2": "0" * 64,
                "bytes_downloaded": "0", "progress_permillage": "0"}
    require(all(tasks[0].findtext(key) == value for key, value in expected.items()) and
            (tasks[0].findtext("id") or "").isdigit(), "Structured task identity or state mismatch")
    print("CHUNKS_BITCOMET_XML: webui=authenticated anonymous=denied wrong=denied empty_to_one=verified v1=exact")


def inspect_installed(container, secret, command):
    """Relay only the WebUI XML challenge and one authenticated GET to the isolated process."""
    path = "/panel/task_list_xml"
    encoded = base64.b64encode(f"{USERNAME}:{secret}".encode())
    if os.environ.get("GITHUB_ACTIONS") == "true":
        print("::add-mask::" + secret, flush=True)
        print("::add-mask::" + encoded.decode(), flush=True)
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen(2)
        listener.settimeout(0.5)
        env = {**os.environ, "CHUNKS_BITCOMET_PORT": str(listener.getsockname()[1]),
               "CHUNKS_BITCOMET_PASSWORD": secret}
        child = subprocess.Popen(command, env=env)
        try:
            deadline = time.monotonic() + 270
            statuses = []
            while child.poll() is None and time.monotonic() < deadline:
                try:
                    connection, _ = listener.accept()
                except TimeoutError:
                    continue
                with connection:
                    connection.settimeout(5)
                    data = bytearray()
                    while b"\r\n\r\n" not in data:
                        part = connection.recv(2048)
                        require(part and len(data) + len(part) <= 8192, "Invalid installed inventory request")
                        data.extend(part)
                    request, _, trailing = bytes(data).partition(b"\r\n\r\n")
                    start, *lines = request.split(b"\r\n")
                    require(not trailing and start == b"GET /panel/task_list_xml HTTP/1.1" and len(statuses) < 2,
                            "Unexpected installed request")
                    auth = [line.partition(b":")[2].strip() for line in lines
                            if line.partition(b":")[0].lower() == b"authorization"]
                    require(auth == ([b"Basic " + encoded] if statuses else []), "Unexpected authorization sequence")
                    # Reconstruct a fixed destination and headers. No user-controlled paths or writes.
                    status, headers, body = exchange(container, path, secret=secret if auth else None)
                    require(status == (200 if auth else 401), "Vendor refused the reviewed challenge sequence")
                    statuses.append(status)
                    response = [f"HTTP/1.1 {status} " + ("OK" if auth else "Unauthorized"),
                                "Connection: close", f"Content-Length: {len(body)}"]
                    for name in ("www-authenticate", "content-type"):
                        if name in headers:
                            response.append(f"{name}: {headers[name]}")
                    connection.sendall("\r\n".join(response).encode("latin-1") + b"\r\n\r\n" + body)
            require(child.poll() == 0 and statuses == [401, 200], "Installed inspection did not complete")
        finally:
            if child.poll() is None:
                child.terminate()
                child.wait(timeout=5)


def verify(image_package, root, command):
    with image_package.open("rb") as archive:
        require(hashlib.file_digest(archive, "sha256").hexdigest() == PACKAGE_SHA256, "Vendor package digest mismatch")
    subprocess.run(["dpkg-deb", "-x", str(image_package), str(root)], check=True, timeout=25)
    executable = root / "usr/bin/bitcometd"
    assets = root / "usr/share/bitcomet"
    with executable.open("rb") as source:
        binary_hash = hashlib.file_digest(source, "sha256").hexdigest()
    secret = secrets.token_hex(24)
    started = docker(
        "run", "--detach", "--rm", "--platform", "linux/amd64", "--network", "none", "--read-only",
        "--user", FIXTURE_USER, "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
        "--tmpfs", "/profile:rw,nodev,nosuid,uid=65534,gid=65534,mode=0700",
        "--tmpfs", "/tmp:rw,nodev,nosuid,size=32m",
        "--mount", f"type=bind,src={executable},dst=/usr/bin/bitcometd,readonly",
        "--mount", f"type=bind,src={assets},dst=/usr/share/bitcomet,readonly",
        "-e", "HOME=/profile", "-e", "WEBUI_USERNAME", "-e", "WEBUI_PASSWORD", FIXTURE_IMAGE,
        "/usr/bin/bitcometd", "--profile", "/profile", "--webui_port", "8080", "--runtime_test",
        env={**os.environ, "WEBUI_USERNAME": USERNAME, "WEBUI_PASSWORD": secret},
    )
    container = started.stdout.decode().strip()
    require(started.returncode == 0 and re.fullmatch(r"[0-9a-f]{64}", container), "Cannot start isolated fixture")
    try:
        for attempt in range(24):
            if (response := exchange(container, "/")) is not None:
                break
            time.sleep(0.25)
        else:
            raise RuntimeError("Vendor daemon did not serve the reviewed local endpoint")
        require(response[0] == 401, "Anonymous WebUI request was not rejected")
        process = docker("exec", container, "/bin/bash", "-c",
                         'pid="$(pidof -s bitcometd)" && printf "%s\\n" "$pid" && '
                         """awk '/^(Uid|Gid):/{print $2}' "/proc/$pid/status" """)
        fields = process.stdout.split()
        require(process.returncode == 0 and len(fields) == 3 and all(x.isdigit() for x in fields),
                "Cannot identify the isolated daemon process")
        pid, uid, gid = (x.decode() for x in fields)
        require(f"{uid}:{gid}" == FIXTURE_USER, "Vendor daemon did not retain the isolated nonprivileged identity")
        identity = docker("exec", container, "sha256sum", f"/proc/{pid}/exe")
        require(identity.returncode == 0 and identity.stdout.split()[:1] == [binary_hash.encode()],
                "Running daemon does not match the vendor binary")
        status, headers, _ = exchange(container, "/", secret=secret)
        landing = headers.get("location", "")
        require(status == 302 and landing.startswith("/") and not landing.startswith("//") and
                "\\" not in landing and exchange(container, landing, secret=secret)[0] == 200,
                "Authenticated WebUI did not return the reviewed relative landing page")
        require(exchange(container, "/panel/task_list", secret="wrong-fixture-password")[0] == 401,
                "Incorrect WebUI credential was not rejected")
        for path in ("/panel/task_list", "/panel/statistics"):
            status, headers, body = exchange(container, path, secret=secret)
            require(status == 200 and headers.get("content-type", "").startswith("text/html") and body,
                    "An authenticated read-only page is unavailable")
        verify_xml(container, secret)
        for credential in (None, secret):
            status, _, body = exchange(container, "/api_v2/task_list/get", secret=credential,
                                       body={"query_mode": "stateless", "start": 0, "limit": 4})
            require(status == 200 and json.loads(body).get("error_code") == "APP_ACCESS_DISABLED",
                    "App-access result differs from the reviewed vendor fixture")
        if command:
            inspect_installed(container, secret, command)
        print("CHUNKS_BITCOMET: vendor=2.23.1 binary=verified legacy_read=confirmed app_access=disabled")
        print("CHUNKS_BITCOMET_PROVISIONING: direct_vendor=confirmed outbound_network=disabled profile=disposable")
    finally:
        docker("stop", "--time", "3", container)


if __name__ == "__main__":
    arguments = argparse.ArgumentParser()
    arguments.add_argument("vendor_deb", type=Path)
    arguments.add_argument("command", nargs=argparse.REMAINDER)
    options = arguments.parse_args()
    with tempfile.TemporaryDirectory(prefix="chunks-bitcomet-vendor-") as scratch:
        verify(options.vendor_deb, Path(scratch), options.command)

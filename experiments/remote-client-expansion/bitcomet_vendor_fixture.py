#!/usr/bin/env python3
"""Read-only qualification of the vendor BitComet Linux package on loopback."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time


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
    data = b"" if body is None else json.dumps(body).encode()
    method = "GET" if body is None else "POST"
    headers = [f"{method} {path} HTTP/1.0", "Host: 127.0.0.1", "Connection: close"]
    if secret is not None:
        token = base64.b64encode(f"{USERNAME}:{secret}".encode()).decode()
        headers.append("Authorization: Basic " + token)
    if body is not None:
        headers.extend(["Content-Type: application/json", f"Content-Length: {len(data)}"])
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


def verify(image_package, root):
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
        for credential in (None, secret):
            status, _, body = exchange(container, "/api_v2/task_list/get", secret=credential,
                                       body={"query_mode": "stateless", "start": 0, "limit": 4})
            require(status == 200 and json.loads(body).get("error_code") == "APP_ACCESS_DISABLED",
                    "App-access result differs from the reviewed vendor fixture")
        print("CHUNKS_BITCOMET: vendor=2.23.1 binary=verified legacy_read=confirmed app_access=disabled")
        print("CHUNKS_BITCOMET_PROVISIONING: direct_vendor=confirmed outbound_network=disabled profile=disposable")
    finally:
        docker("stop", "--time", "3", container)


if __name__ == "__main__":
    arguments = argparse.ArgumentParser()
    arguments.add_argument("vendor_deb", type=Path)
    with tempfile.TemporaryDirectory(prefix="chunks-bitcomet-vendor-") as scratch:
        verify(arguments.parse_args().vendor_deb, Path(scratch))

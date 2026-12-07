#!/usr/bin/env python3
"""Compare authentication and RPC envelopes inside network-isolated real-client fixtures."""
import argparse
import base64
from contextlib import contextmanager
import hashlib
import json
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile
import zipfile

from aria2_queue_witness import metainfo, wait_for

BITCOMET = "wxhere/bitcomet-webui@sha256:e056736c9c402331ec4ac403060ec6e9a9eac712aa310ecde84e98cef1eeb5b4"
BIGLY_JAR = "c7fc16ec2ae9c60c331318d79f1fde25e7cce4421b469ef1ef120aaeb3cb384a"
BIGLY_PLUGIN = "94a2653484c891be318c97c05df2ac10da66fefbdb82a79d2b5a955a558ae3ba"
USER = "chunks-fixture"


def docker(*args, input_data=None, check=True):
    return subprocess.run(["docker", *args], input=input_data, capture_output=True, timeout=30, check=check)


@contextmanager
def container(*args):
    ident = docker("run", "--detach", "--rm", "--network", "none", *args).stdout.decode().strip()
    try:
        yield ident
    finally:
        docker("stop", "--time", "3", ident, check=False)


def http(ident, port, path, body=None, *, secret=None, csrf=None):
    method = "GET" if body is None else "POST"
    headers = [f"{method} {path} HTTP/1.0", "Host: 127.0.0.1", "Connection: close"]
    if secret is not None:
        token = base64.b64encode(f"{USER}:{secret}".encode()).decode()
        headers.append("Authorization: Basic " + token)
    if csrf is not None:
        headers.append("X-Transmission-Session-Id: " + csrf)
    payload = b""
    if body is not None:
        payload = json.dumps(body).encode()
        headers.extend(["Content-Type: application/json", f"Content-Length: {len(payload)}"])
    request = "\r\n".join(headers).encode() + b"\r\n\r\n" + payload
    command = f"exec 3<>/dev/tcp/127.0.0.1/{port} && cat >&3 && cat <&3"
    reply = docker("exec", "-i", ident, "/bin/bash", "-c", command, input_data=request, check=False)
    if reply.returncode != 0 or not reply.stdout:
        return None
    head, _, payload = reply.stdout.partition(b"\r\n\r\n")
    status, *lines = head.decode("latin-1").split("\r\n")
    parsed = {name.lower(): value.strip() for name, value in (line.split(":", 1) for line in lines)}
    size = int(parsed["content-length"]) if "content-length" in parsed else len(payload)
    return int(status.split()[1]), parsed, payload[:size]


def bitcomet():
    secret = secrets.token_hex(18)
    with container("-e", f"WEBUI_USERNAME={USER}", "-e", f"WEBUI_PASSWORD={secret}",
                   "-e", "BITCOMET_WEBUI_PORT=8080", BITCOMET) as ident:
        wait_for(lambda: http(ident, 8080, "/") is not None)
        anonymous = http(ident, 8080, "/")
        assert anonymous[0] == 401
        status, headers, _ = http(ident, 8080, "/", secret=secret)
        assert status == 302
        location = headers["location"]
        assert location.startswith("/") and not location.startswith("//")
        assert http(ident, 8080, location, secret=secret)[0] == 200
        assert http(ident, 8080, "/panel/task_list", secret="incorrect-fixture-password")[0] == 401
        for route in ("/panel/task_list", "/panel/statistics"):
            assert http(ident, 8080, route)[0] == 401
            status, headers, body = http(ident, 8080, route, secret=secret)
            assert status == 200 and headers["content-type"].startswith("text/html") and body
        path = "/api_v2/task_list/get"
        query = {"query_mode": "stateless", "start": 0, "limit": 4}
        for credential in (None, secret):
            status, headers, body = http(ident, 8080, path, query, secret=credential)
            assert status == 200 and headers["content-type"].startswith("application/json")
            assert json.loads(body)["error_code"] == "APP_ACCESS_DISABLED"
    print("BitComet 2.23.0: legacy Basic-auth read routes passed; JSON task API explicitly disabled")


def bigly_stopped_lifecycle(call, payload_dir):
    expected_bytes = bytes(range(256)) * 128
    selected_path = payload_dir / "Selected.bin"
    selected_path.write_bytes(expected_bytes)
    marker = payload_dir / "unrelated.marker"
    marker.write_bytes(b"unrelated payload")
    server_place = "/fixture/payloads"

    def roster():
        rows = call("torrent-get", fields=["id", "hashString", "name", "status", "downloadDir"])["torrents"]
        by_hash = {row["hashString"].lower(): row for row in rows}
        assert len(rows) == len(by_hash)
        return by_hash

    def add(name):
        torrent, infohash = metainfo(name.encode(), expected_bytes)
        reply = call("torrent-add", metainfo=base64.b64encode(torrent).decode(),
                     paused=True, **{"download-dir": server_place})
        assert reply["torrent-added"]["hashString"].lower() == infohash
        return infohash

    assert roster() == {}
    reviewed_hash = add("Selected.bin")
    bystander_hash = add("Bystander.bin")
    rows = roster()
    assert set(rows) == {reviewed_hash, bystander_hash}
    assert rows[reviewed_hash]["name"] == "Selected.bin"
    assert rows[bystander_hash]["name"] == "Bystander.bin"
    assert all(row["status"] == 0 and row["downloadDir"] == server_place for row in rows.values())
    call("torrent-remove", ids=[reviewed_hash], **{"delete-local-data": False})
    after_hash = roster()
    expected = {bystander_hash: rows[bystander_hash]}
    if after_hash != expected:
        assert after_hash == rows, f"Unexpected hash-scoped removal: {after_hash}"
        print("BiglyBT: lowercase hash removal acknowledged without changing the roster")
        reviewed_id = rows[reviewed_hash]["id"]
        assert type(reviewed_id) is int and reviewed_id > 0 and reviewed_id != rows[bystander_hash]["id"]
        call("torrent-remove", ids=[reviewed_id], **{"delete-local-data": False})
        wait_for(lambda: roster() == expected)
    assert selected_path.read_bytes() == expected_bytes
    assert marker.read_bytes() == b"unrelated payload"
    print("BiglyBT: two exact stopped Adds, session Remove, unchanged bystander and preserved payload")


def bigly(bigly_jar, plugin_zip, java_home):
    assert hashlib.sha256(bigly_jar.read_bytes()).hexdigest() == BIGLY_JAR
    assert hashlib.sha256(plugin_zip.read_bytes()).hexdigest() == BIGLY_PLUGIN
    secret = secrets.token_hex(18)
    with tempfile.TemporaryDirectory(prefix="chunks-bigly-") as scratch:
        root = Path(scratch)
        payload_dir = root / "payloads"
        payload_dir.mkdir()
        shutil.copy(bigly_jar, root / "BiglyBT.jar")
        shutil.copy(Path(__file__).with_name("HeadlessBigly.java"), root)
        with zipfile.ZipFile(plugin_zip) as archive:
            archive.extractall(root / "profile/plugins/xmwebui")
        # Reuse a pinned Linux userspace with the main entrypoint replaced by the read-only JDK.
        with container("--user", f"{root.stat().st_uid}:{root.stat().st_gid}",
                       "--mount", f"type=bind,src={java_home},dst=/jdk,readonly",
                       "--mount", f"type=bind,src={root},dst=/fixture",
                       "-e", f"CHUNKS_FIXTURE_SECRET={secret}", "--entrypoint", "/jdk/bin/java", BITCOMET,
                       "-Djava.awt.headless=true", "-Dazureus.config.path=/fixture/profile",
                       "-Dazureus.install.path=/fixture", "-cp", "/fixture/BiglyBT.jar",
                       "/fixture/HeadlessBigly.java") as ident:
            path = "/transmission/rpc"
            legacy = {"method": "session-get", "arguments": {"fields": ["version", "rpc-version"]}, "tag": 8}
            modern = {"jsonrpc": "2.0", "id": 9, "method": "session_get",
                      "params": {"fields": ["version", "rpc_version"]}}
            wait_for(lambda: http(ident, 18096, path, legacy) is not None)
            assert http(ident, 18096, path, legacy)[0] == 401
            status, headers, _ = http(ident, 18096, path, legacy, secret=secret)
            assert status == 409
            csrf = headers["x-transmission-session-id"]
            for name, message in [("legacy", legacy), ("modern", modern)]:
                status, _, body = http(ident, 18096, path, message, secret=secret, csrf=csrf)
                assert status == 200
                reply = json.loads(body)
                print(f"BiglyBT 4.2.0.0/XMWebUI 1.3.3 {name} RPC reply fields: {', '.join(sorted(reply))}")
                if name == "legacy":
                    assert reply["result"] == "success" and reply["tag"] == 8
                    assert isinstance(reply["arguments"], dict)
                else:
                    assert reply["jsonrpc"] == "2.0" and reply["id"] == 9
                    assert isinstance(reply["result"], dict)

            def call(method, **fields):
                status, _, body = http(ident, 18096, path,
                    {"method": method, "arguments": fields, "tag": 10}, secret=secret, csrf=csrf)
                assert status == 200, f"{method} returned HTTP {status}"
                reply = json.loads(body)
                assert reply["result"] == "success" and reply["tag"] == 10, f"{method} refused"
                return reply["arguments"]

            bigly_stopped_lifecycle(call, payload_dir)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subcommands = parser.add_subparsers(dest="mode", required=True)
    subcommands.add_parser("bitcomet")
    bigly_parser = subcommands.add_parser("bigly")
    for argument in ("bigly_jar", "plugin_zip", "java_home"):
        bigly_parser.add_argument(argument, type=lambda path: Path(path).resolve(strict=True))
    args = parser.parse_args()
    if args.mode == "bitcomet":
        bitcomet()
    else:
        bigly(args.bigly_jar, args.plugin_zip, args.java_home)


if __name__ == "__main__":
    main()

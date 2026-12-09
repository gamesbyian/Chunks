#!/usr/bin/env python3
"""Run with Ubuntu 24.04 transmission-daemon 4.0.5-1ubuntu0.1 in a loopback-only Docker container."""
import base64
import json
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import tempfile
import time
from urllib.request import Request, build_opener, ProxyHandler
from urllib.error import HTTPError, URLError


def reserve():
    result = socket.socket()
    result.bind(("127.0.0.1", 0))
    result.listen()
    return result


def apply_socket_probe(process, port):
    inode_set = set()
    for fd in Path(f"/proc/{process.pid}/fd").iterdir():
        try:
            target = os.readlink(fd)
        except FileNotFoundError:
            continue
        if target.startswith("socket:["):
            inode_set.add(target[8:-1])
    for line in Path("/proc/net/tcp").read_text().splitlines()[1:]:
        fields = line.split()
        if fields[1].endswith(f":{port:04X}") and fields[3] == "0A" and fields[9] in inode_set:
            return True
    return False


def await_state(get, expected, phase, seconds=12):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            if get() == expected:
                return
        except (URLError, TimeoutError):
            pass
        time.sleep(0.1)
    raise AssertionError(phase + " did not reach its expected native state")


assert {name for _, name in socket.if_nameindex()} == {"lo"}, "Use a loopback-only network namespace"
with tempfile.TemporaryDirectory(prefix="chunks-transmission-port-") as temp:
    directory = Path(temp)
    media = directory / "media"
    media.mkdir()
    marker = media / "untouched"
    marker.write_bytes(b"Synthetic bystander payload")
    username = "chunks-fixture"
    password = secrets.token_hex(20)
    occupied = reserve()
    with reserve() as old_socket, reserve() as next_socket, reserve() as rpc_socket:
        old_port = old_socket.getsockname()[1]
        new_port = next_socket.getsockname()[1]
        rpc_port = rpc_socket.getsockname()[1]
    occupied_port = occupied.getsockname()[1]
    config = {
        "rpc-enabled": True, "rpc-port": rpc_port, "rpc-bind-address": "127.0.0.1",
        "rpc-authentication-required": True, "rpc-username": username, "rpc-password": password,
        "rpc-whitelist-enabled": True, "rpc-whitelist": "127.0.0.1", "peer-port": old_port,
        "peer-port-random-on-start": False, "port-forwarding-enabled": False,
        "dht-enabled": False, "pex-enabled": False, "lpd-enabled": False,
        "bind-address-ipv4": "127.0.0.1", "bind-address-ipv6": "::1", "download-dir": str(media),
    }
    (directory / "settings.json").write_text(json.dumps(config))
    opener = build_opener(ProxyHandler({}))
    connection = f"http://127.0.0.1:{rpc_port}/transmission/rpc"
    authentic = "Basic " + base64.b64encode(f"{username}:{password}".encode()).decode()
    fields = ["peer-port", "peer-port-random-on-start", "dht-enabled", "port-forwarding-enabled",
              "version", "rpc-version"]
    csrf = None

    def rpc(method, args, auth=authentic):
        global csrf
        request = Request(connection, data=json.dumps({"method": method, "arguments": args, "tag": 41}).encode(),
                          headers={"Content-Type": "application/json", "Authorization": auth})
        if csrf:
            request.add_header("X-Transmission-Session-Id", csrf)
        try:
            with opener.open(request, timeout=3) as response:
                payload = json.loads(response.read(16385))
        except HTTPError as failure:
            if failure.code != 409 or auth != authentic or csrf is not None:
                raise
            csrf = failure.headers["X-Transmission-Session-Id"]
            return rpc(method, args, auth)
        assert payload["tag"] == 41 and payload["result"] == "success", "Unexpected native RPC response"
        return payload["arguments"]

    def state():
        return rpc("session-get", {"fields": fields})

    assert old_port != new_port and occupied_port not in (rpc_port, old_port, new_port)
    process = subprocess.Popen(["transmission-daemon", "--foreground", "--config-dir", str(directory)],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        await_state(lambda: state().get("peer-port"), old_port, "readable fixture")
        assert apply_socket_probe(process, old_port)
        original = state()
        assert original["rpc-version"] == 17 and original["version"] == "4.0.5 (a6fe2a64aa)"
        assert original["peer-port-random-on-start"] is False
        try:
            rpc("session-set", {"peer-port": new_port}, "Basic " + base64.b64encode(b"invalid:invalid").decode())
        except HTTPError as failure:
            assert failure.code == 401
        else:
            raise AssertionError("Incorrect principal changed the peer listener")
        assert state() == original
        rpc("session-set", {"peer-port": new_port})
        await_state(lambda: apply_socket_probe(process, new_port) and not apply_socket_probe(process, old_port), True,
                    "exact listen-port transition")
        assert state() == (original | {"peer-port": new_port})
        rpc("session-set", {"peer-port": occupied_port})
        await_state(lambda: state().get("peer-port"), occupied_port, "configured occupied port")
        await_state(lambda: apply_socket_probe(process, new_port), False, "old peer listener closure")
        assert not apply_socket_probe(process, occupied_port)
        assert state() == (original | {"peer-port": occupied_port})
        assert rpc("torrent-get", {"fields": ["id"]}) == {"torrents": []}
        assert marker.read_bytes() == b"Synthetic bystander payload"
        print("CHUNKS_TRANSMISSION_PORT " + json.dumps({
            "native_version": original["version"], "rpc_version": original["rpc-version"],
            "configured_port_matches_new_listener_on_free_port": True,
            "occupied_port_is_reported_as_configured_without_native_listener": True,
            "separate_authenticated_management_endpoint_preserved": True,
            "unauthenticated_setting_refused": True,
        }, sort_keys=True))
    finally:
        process.send_signal(signal.SIGTERM)
        process.wait(timeout=12)
        occupied.close()

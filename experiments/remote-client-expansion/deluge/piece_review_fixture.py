#!/usr/bin/env python3
"""Keep an independently checked, stopped Deluge fixture available during the Android journey."""

from contextlib import ExitStack
from pathlib import Path
import base64
import hashlib
import json
import secrets
import tempfile
import time

from stopped_queue import DAEMON_PORT, HOST, WEB_PORT, Rpc, bencode, start, wait


def dedicated_daemon(piece_dir, stack):
    destination = piece_dir / "payload"
    config = piece_dir / "config"
    destination.mkdir()
    config.mkdir()
    private_key = secrets.token_hex(16)
    (config / "auth").write_text(f"localclient:{private_key}:10\n")
    (config / "core.conf").write_text(json.dumps({"file": 1, "format": 1}) + json.dumps({
        "listen_ports": [51516, 51516], "random_port": False, "listen_interface": "127.0.0.1",
        "dht": False, "lsd": False, "upnp": False, "natpmp": False, "utpex": False,
    }))
    (config / "hostlist.conf").write_text(json.dumps({"file": 3, "format": 1}) + json.dumps({
        "hosts": [[HOST, "127.0.0.1", DAEMON_PORT, "localclient", private_key]]
    }))
    start(stack, "deluged", "-d", "-c", str(config), "-p", str(DAEMON_PORT), "-L", "warning")
    start(stack, "deluge-web", "-d", "-c", str(config), "-p", str(WEB_PORT), "-i", "127.0.0.1", "-L", "warning")
    rpc = Rpc()
    wait(lambda: rpc.call("auth.check_session"), lambda value: value is False)
    assert rpc.call("auth.login", "wrong-fixture-password") is False
    rpc.call("core.get_torrent_status", "f" * 40, ["pieces"], error=True)
    assert rpc.call("auth.login", "deluge") is True
    web_key = secrets.token_hex(18)
    assert rpc.call("auth.change_password", "deluge", web_key) is True
    rpc = Rpc()
    assert rpc.call("auth.login", web_key) is True
    status = wait(lambda: rpc.call("web.get_host_status", HOST),
                  lambda row: isinstance(row, list) and row[:2] in ([HOST, "Online"], [HOST, "Connected"]))
    assert status[2] == "2.2.0"
    if status[1] == "Online":
        assert "core.get_torrent_status" in rpc.call("web.connect", HOST)

    return rpc, web_key, destination


def qualify(piece_dir, stack):
    rpc, web_key, destination = dedicated_daemon(piece_dir, stack)
    name = "chunks-deluge-piece-fixture.bin"
    size = 16_384
    parts = [bytes([index + 4]) * length for index, length in enumerate((size, size, 2_000))]
    staged = parts[0] + bytes(size) + parts[2]
    payload = destination / name
    payload.write_bytes(staged)
    marker = destination / "unrelated.marker"
    marker.write_bytes(b"Deluge piece-review bystander")
    info = {"length": len(staged), "name": name, "piece length": size, "private": 1,
            "pieces": b"".join(hashlib.sha1(part).digest() for part in parts)}
    exact = hashlib.sha1(bencode(info)).hexdigest()
    metainfo = bencode({"announce": "http://127.0.0.1:1/pieces", "info": info})
    assert rpc.call("core.add_torrent_file", name + ".torrent", base64.b64encode(metainfo).decode(),
                    {"add_paused": True, "download_location": str(destination)}) == exact
    rpc.call("core.force_recheck", [exact])
    fields = ["hash", "state", "num_pieces", "piece_length", "total_size", "total_done",
              "time_added", "download_location", "pieces"]

    def snapshot():
        return rpc.call("core.get_torrent_status", exact, fields)

    before = wait(snapshot, lambda row: row.get("state") == "Paused" and row.get("total_done") == size + 2_000)
    assert before["pieces"] == [3, 0, 3] and before["num_pieces"] == 3 and before["hash"] == exact
    assert "xt=urn:btih:" + exact in rpc.call("core.get_magnet_uri", exact)
    assert snapshot() == before and payload.read_bytes() == staged
    host = Path("/fixture")
    (host / "args.pending").write_text(f"{web_key}\n{exact}\n")
    (host / "args.pending").replace(host / "ready")
    deadline = time.monotonic() + 1_200
    while not (host / "finish").exists():
        if time.monotonic() >= deadline:
            raise AssertionError("The Android Deluge witness did not request settlement in time")
        time.sleep(0.25)
    assert snapshot() == before
    assert payload.read_bytes() == staged and marker.read_bytes() == b"Deluge piece-review bystander"
    assert set(rpc.call("core.get_torrents_status", {}, ["hash"])) == {exact}
    print("CHUNKS_DELUGE_PIECES: stopped 3/0/3, 18384 verified bytes, native registration and sources unchanged", flush=True)
    (host / "verified").touch()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="chunks-deluge-installed-") as path, ExitStack() as stack:
        qualify(Path(path), stack)

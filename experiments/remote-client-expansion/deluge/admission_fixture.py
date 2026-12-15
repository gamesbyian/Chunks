#!/usr/bin/env python3
"""Dedicated, writable 2.2.0 queue. Never attach to an existing WebUI."""
from contextlib import ExitStack
from pathlib import Path
import base64
import hashlib
import socket
import tempfile
import time

from piece_review_fixture import dedicated_daemon
from stopped_queue import DAEMON_PORT, WEB_PORT, bencode, wait


def qualify(directory, stack, host):
    for port in (WEB_PORT, DAEMON_PORT):
        with socket.socket() as available:
            available.bind(("127.0.0.1", port))
    rpc, password, destination = dedicated_daemon(directory, stack)
    limits = {"max_active_downloading": 1, "max_active_seeding": 1, "max_active_limit": 2,
              "dont_count_slow_torrents": False}
    assert rpc.call("core.get_torrents_status", {}, ["hash"]) == {}
    rpc.call("core.set_config", limits)
    assert rpc.call("core.get_config_values", list(limits)) == limits
    ids = []
    seed = destination / "pressure-1.bin"
    original = bytes([1]) * 16384
    seed.write_bytes(original)
    for index in range(3):
        name = f"pressure-{index}.bin"
        body = bytes([index]) * 16384
        info = {"length": len(body), "name": name, "piece length": len(body), "private": 1,
                "pieces": hashlib.sha1(body).digest()}
        exact = hashlib.sha1(bencode(info)).hexdigest()
        data = base64.b64encode(bencode({"info": info})).decode()
        assert rpc.call("core.add_torrent_file", name + ".torrent", data,
                        {"add_paused": True, "download_location": str(destination)}) == exact
        ids.append(exact)

    def roster():
        return rpc.call("core.get_torrents_status", {}, ["hash", "state", "queue", "download_location",
                                                         "time_added", "name", "is_finished", "is_auto_managed"])

    wait(roster, lambda rows: len(rows) == 3 and all(row["state"] == "Paused" for row in rows.values()))
    rpc.call("core.resume_torrents", ids[:2])
    before = wait(roster, lambda rows: [rows[key]["state"] for key in ids] == ["Downloading", "Seeding", "Paused"])
    assert [before[key]["queue"] for key in ids] == [0, -1, 1]
    assert all(row["is_auto_managed"] for row in before.values())
    assert roster() == before and seed.read_bytes() == original
    (host / "args.pending").write_text(f"{password}\n{ids[2]}\n")
    (host / "args.pending").replace(host / "ready")
    deadline = time.monotonic() + 1200
    while not (host / "finish").exists():
        if time.monotonic() >= deadline:
            raise AssertionError("No installed admission settlement")
        time.sleep(0.25)
    expected = {ids[0]: dict(before[ids[0]], state="Paused"), ids[2]: dict(before[ids[2]], state="Downloading")}
    assert roster() == expected and roster() == expected
    assert rpc.call("core.get_config_values", list(limits)) == limits
    assert seed.read_bytes() == original
    print("CHUNKS_DELUGE_ADMISSION: stopped download, retained 16384 seed bytes, admitted target, unchanged limits", flush=True)
    (host / "verified").touch()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="chunks-admission-") as path, ExitStack() as stack:
        qualify(Path(path), stack, Path("/fixture"))

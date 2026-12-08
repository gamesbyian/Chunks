#!/usr/bin/env python3
"""Host two paused jobs for the installed Connections witness on a disposable runner."""

import argparse
from pathlib import Path
import signal
from threading import Event

from aria2_torrent_fixture import Daemon, VERSION, make_fixture, require


def run(root):
    stop = Event()
    signal.signal(signal.SIGTERM, lambda *_: stop.set())
    signal.signal(signal.SIGINT, lambda *_: stop.set())
    torrent_gid = "b542000000000001"
    other_gid = "b542000000000002"
    _, definition, info_hash = make_fixture(1)
    marker = root / "unrelated"
    marker.write_bytes(b"owned installed inspection fixture\n")

    with Daemon(Path("/usr/bin/aria2c"), root / "daemon", VERSION) as daemon:
        daemon.add(definition, torrent_gid, paused=True)
        returned = daemon.rpc("addUri", ["http://127.0.0.1:1/non-torrent-fixture"],
                              {"gid": other_gid, "pause": "true"})
        require(returned == other_gid, "Ordinary fixture GID differs")

        def check():
            torrent = daemon.status(torrent_gid)
            other = daemon.status(other_gid)
            counts = daemon.rpc("getGlobalStat")
            require(torrent["status"] == "paused" and torrent["infoHash"] == info_hash,
                    "The exact torrent review fixture changed")
            require(other["status"] == "paused" and not other.get("infoHash"),
                    "The ordinary download review fixture changed")
            require((counts["numActive"], counts["numWaiting"], counts["numStopped"]) == ("0", "2", "0"),
                    "The fixture inventory changed")
            require(marker.read_bytes() == b"owned installed inspection fixture\n" and not daemon.payload.exists(),
                    "Inspection changed local storage")

        check()
        (root / "expected-hash").write_text(info_hash)
        credential = root / "fixture-token"
        credential.touch(mode=0o600, exist_ok=False)
        credential.write_text(daemon.token)
        (root / "ready-port").write_text(str(daemon.rpc_port))
        require(stop.wait(900), "Installed inspection did not finish before fixture retirement")
        check()
        (root / "verified-stopped-bystanders").write_text("verified\n")


if __name__ == "__main__":
    arguments = argparse.ArgumentParser()
    arguments.add_argument("root", type=Path)
    try:
        run(arguments.parse_args().root)
    except Exception as failure:
        print("CHUNKS_ARIA2_FIXTURE_FAILURE:", type(failure).__name__, flush=True)
        raise

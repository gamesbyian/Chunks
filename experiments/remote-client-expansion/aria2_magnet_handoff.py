#!/usr/bin/env python3
"""Reproduce the two-GID magnet handoff on isolated aria2 peers and an IPv4 loopback tracker."""

import argparse
import hashlib
import tempfile
from contextlib import ExitStack
from http.server import ThreadingHTTPServer
from pathlib import Path
from threading import Thread
from urllib.parse import quote

from aria2_torrent_fixture import (Daemon, Handler, LOOPBACK, STATUS_KEYS, VERSION,
                                   check_completed, make_fixture, require, wait_for)


def exercise(binary):
    with ExitStack() as stack:
        root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        tracker = stack.enter_context(ThreadingHTTPServer((LOOPBACK, 0), Handler))
        Thread(target=tracker.serve_forever, daemon=True).start()
        stack.callback(tracker.shutdown)
        payload, torrent, _ = make_fixture(tracker.server_port)
        # This local synthetic info dictionary must allow BEP 9 metadata exchange.
        torrent = torrent.replace(b"7:privatei1e", b"", 1)
        digest = hashlib.sha1(torrent.split(b"4:info", 1)[1][:-1]).hexdigest()
        seed = stack.enter_context(Daemon(binary, root / "seed", VERSION))
        target = stack.enter_context(Daemon(binary, root / "target", VERSION))
        seed.payload.write_bytes(payload)
        parent = "a123000000000001"
        seed.add(torrent, parent, paused=False)
        check_completed(seed, parent, digest, payload)
        announce = quote(f"http://{LOOPBACK}:{tracker.server_port}/announce", safe="")
        magnet = f"magnet:?xt=urn:btih:{digest}&tr={announce}"
        options = {"gid": parent, "pause-metadata": "true", "bt-save-metadata": "false",
                   "rpc-save-upload-metadata": "false"}
        limits = {"seed-ratio": "1", "seed-time": "120", "max-upload-limit": "10485760"}
        options.update(limits)
        require(target.rpc("addUri", [magnet], options) == parent, "Unexpected metadata job")
        fields = STATUS_KEYS + ["following", "followedBy", "bittorrent"]

        def read(gid):
            return target.rpc("tellStatus", gid, fields)

        metadata = wait_for(lambda: read(parent), lambda row: row.get("followedBy"),
                            "Missing payload handoff", seconds=35)
        child, = metadata["followedBy"]
        job = read(child)
        require(metadata["gid"] == parent and metadata["status"] == "complete" and
                "info" not in metadata["bittorrent"], "Unexpected metadata state")
        require(job["gid"] == child != parent and job["following"] == parent and
                metadata["infoHash"] == job["infoHash"] == digest, "Broken registration links")
        require(job["status"] == "paused" and not target.payload.exists() and
                job["bittorrent"]["info"]["name"] == target.payload.name, "Unexpected payload state")
        require(target.rpc("getGlobalOption")["seed-ratio"] == "0", "Unexpected daemon default")
        for gid in (parent, child):
            kept = target.rpc("getOption", gid)
            require(all(kept.get(key) == value for key, value in limits.items()), "Seeding limits were not inherited")
        require(target.rpc("unpause", child) == child, "Payload start not acknowledged")
        check_completed(target, child, digest, payload)
        # The daemon itself must end seeding at the ratio sent with the Add, with the files kept.
        require(seed.rpc("pause", parent) == parent, "Original peer did not stop")
        wait_for(lambda: seed.status(parent), lambda row: row["status"] == "paused", "Original peer did not stop")
        verifier = stack.enter_context(Daemon(binary, root / "verifier", VERSION))
        verifier.add(torrent, parent, paused=False)
        check_completed(verifier, parent, digest, payload)
        ended = wait_for(lambda: read(child), lambda row: row["status"] == "complete", "The seed ratio was not enforced")
        require(int(ended["uploadLength"]) >= len(payload) and target.payload.read_bytes() == payload,
                "Seeding ended early or changed the payload")
        print(f"Verified reciprocal magnet handoff, inherited and enforced seeding limits, paused child and "
              f"{len(payload)} bytes after explicit Start")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aria2", type=Path, required=True)
    exercise(parser.parse_args().aria2.resolve(strict=True))

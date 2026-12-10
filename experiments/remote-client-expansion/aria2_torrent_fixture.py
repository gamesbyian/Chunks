#!/usr/bin/env python3
"""Qualify a pinned aria2 daemon against disposable peers on IPv4 loopback."""

import argparse
import base64
from contextlib import ExitStack
import hashlib
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys
import tempfile
from threading import Thread
import time
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, Request, build_opener

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools" / "interop"))
from loopback_tracker import Handler, bencode


VERSION = "1.37.0"
NAME = "chunks-aria2-fixture.bin"
PIECE_LENGTH = 16_384
STATUS_KEYS = ["gid", "status", "infoHash", "totalLength", "completedLength", "uploadLength", "seeder"]
LOOPBACK = "127.0.0.1"


def require(condition, description):
    if not condition:
        raise RuntimeError(description)


def wait_for(read, matches, description, seconds=25):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        observed = read()
        if matches(observed):
            return observed
        time.sleep(0.1)
    raise RuntimeError(description)


def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind((LOOPBACK, 0))
        return listener.getsockname()[1]


class RpcRefused(RuntimeError):
    """A JSON-RPC error returned by the fixture daemon."""

    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


class Daemon:
    def __init__(self, binary, state_dir, version):
        self.binary = binary
        self.version = version
        self.root = state_dir
        self.payload = self.root / NAME
        self.session = self.root / "session"
        self.config = self.root / "aria2.conf"
        self.token = secrets.token_urlsafe(32)
        self.rpc_port = free_port()
        self.peer_port = free_port()
        self.process = None
        self.opener = build_opener(ProxyHandler({}))
        self.root.mkdir()

    def __enter__(self):
        try:
            self.start()
        except BaseException:
            self.stop()
            raise
        return self

    def __exit__(self, *_):
        self.stop()

    def start(self):
        self.config.write_text(
            f"enable-rpc=true\nrpc-listen-all=false\nrpc-listen-port={self.rpc_port}\n"
            f"rpc-secret={self.token}\ninterface=lo\nlisten-port={self.peer_port}\n"
            f"dir={self.root}\nsave-session={self.session}\n"
            "disable-ipv6=true\nenable-dht=false\nenable-dht6=false\nenable-peer-exchange=false\n"
            "bt-enable-lpd=false\ncheck-integrity=true\nbt-seed-unverified=false\nseed-ratio=0\n"
            "allow-overwrite=false\nauto-file-renaming=false\nrpc-save-upload-metadata=true\n"
            + (f"input-file={self.session}\n" if self.session.is_file() else ""),
            encoding="utf-8",
        )
        self.process = subprocess.Popen(
            [str(self.binary), f"--conf-path={self.config}"],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )

        def probe():
            require(self.process.poll() is None, "aria2 exited before its RPC was available")
            try:
                return self.rpc("getVersion")
            except (URLError, TimeoutError):
                return None

        version = wait_for(probe, lambda value: value is not None, "aria2 RPC is unavailable", seconds=8)
        require(version["version"] == self.version, "aria2 version differs from the reviewed fixture")
        require("BitTorrent" in version["enabledFeatures"], "This aria2 build has no BitTorrent support")

    def stop(self):
        if self.process is None:
            return
        if self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=8)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(timeout=3)
        self.process = None

    def rpc(self, method, *params, token=None):
        secret = self.token if token is None else token
        body = json.dumps({
            "jsonrpc": "2.0", "id": "chunks-fixture", "method": "aria2." + method,
            "params": ([f"token:{secret}"] if secret else []) + list(params),
        }).encode("utf-8")
        request = Request(
            f"http://{LOOPBACK}:{self.rpc_port}/jsonrpc", data=body,
            headers={"Content-Type": "application/json"},
        )
        try:
            with self.opener.open(request, timeout=3) as response:
                payload = response.read(65_537)
        except HTTPError as response:
            with response:
                payload = response.read(65_537)
        require(len(payload) <= 65_536, "RPC reply exceeded the fixture budget")
        reply = json.loads(payload)
        require(reply.get("id") == "chunks-fixture", "Unexpected RPC reply identity")
        if "error" in reply:
            raise RpcRefused(reply["error"]["code"], reply["error"]["message"])
        return reply["result"]

    def status(self, gid):
        return self.rpc("tellStatus", gid, STATUS_KEYS)

    def session_id(self):
        info = self.rpc("getSessionInfo")
        value = info.get("sessionId")
        require(isinstance(value, str) and re.fullmatch(r"[0-9A-Fa-f]{16,128}", value),
                "aria2 did not report a bounded daemon session ID")
        return value

    def add(self, metainfo, gid, *, paused):
        encoded = base64.b64encode(metainfo).decode("ascii")
        opened = self.rpc("addTorrent", encoded, [], {"gid": gid, "pause": str(paused).lower()})
        require(opened == gid, "aria2 did not retain the requested GID")


def make_fixture(tracker_port, name=NAME):
    payload = b"".join(hashlib.sha256(f"chunks-public-test-{i}".encode()).digest() for i in range(4096))
    info = {
        "length": len(payload), "name": name, "piece length": PIECE_LENGTH, "private": 1,
        "pieces": b"".join(hashlib.sha1(payload[i:i + PIECE_LENGTH]).digest()
                          for i in range(0, len(payload), PIECE_LENGTH)),
    }
    torrent = bencode({"announce": f"http://{LOOPBACK}:{tracker_port}/announce", "info": info})
    return payload, torrent, hashlib.sha1(bencode(info)).hexdigest()


def check_completed(daemon, gid, infohash, payload):
    def downloaded(row):
        return (row["status"] == "active" and row["seeder"] == "true"
                and int(row["completedLength"]) == len(payload))

    observed = wait_for(lambda: daemon.status(gid), downloaded, "Exact job never reported verified seeding")
    require(observed["infoHash"] == infohash, "Seeding job has a different torrent definition")
    require(daemon.payload.read_bytes() == payload, "Torrent payload bytes differ from the fixture")


def refused(action, message, description):
    try:
        action()
    except RpcRefused as failure:
        require(failure.code == 1 and str(failure) == message, "Unexpected fixture RPC refusal")
        return
    raise RuntimeError(description)


def qualify_paused_queue(binary, version, root, tracker_port):
    """Prove all four native changes and account for a non-torrent waiting entry."""
    with Daemon(binary, root / "waiting-roster", version) as daemon:
        sentinel = daemon.root / "preserve-this-file"
        sentinel.write_bytes(b"independent queue sentinel")
        # The URI is never opened. This demonstrates that native positions also count
        # non-torrent entries, which must not disappear from a reviewed roster.
        regular = "a123000000000020"
        opened = daemon.rpc("addUri", [f"http://{LOOPBACK}:{tracker_port}/never-open"], {
            "gid": regular, "pause": "true",
        })
        require(opened == regular, "Unexpected non-torrent GID")
        expected_hashes = {}
        torrent_gids = ["a123000000000021", "a123000000000022", "a123000000000023"]
        for index, gid in enumerate(torrent_gids):
            _, metainfo, infohash = make_fixture(tracker_port, f"queue-fixture-{index}.bin")
            daemon.add(metainfo, gid, paused=True)
            expected_hashes[gid] = infohash
        first, second, selected = torrent_gids

        def paused_rows(order):
            rows = daemon.rpc("tellWaiting", 0, 5, STATUS_KEYS)
            require([row["gid"] for row in rows] == order, "Unexpected complete native waiting order")
            require(daemon.rpc("tellActive", STATUS_KEYS) == [], "A queue move started a transfer")
            require(daemon.rpc("tellStopped", 0, 5, STATUS_KEYS) == [], "A queue move retired a transfer")
            for row in rows:
                gid = row["gid"]
                require(row == daemon.status(gid), "Independent native GID readback disagrees")
                require(row["status"] == "paused" and row["completedLength"] == "0" and row["uploadLength"] == "0",
                        "A queue move changed paused state or payload accounting")
                require(row.get("infoHash") == expected_hashes.get(gid), "Exact queue member identity changed")
            return {row["gid"]: row for row in rows}

        original = [regular, first, second, selected]
        initial = paused_rows(original)
        refused(lambda: daemon.rpc("changePosition", selected, 0, "POS_SET", token="wrong"),
                "Unauthorized", "The daemon admitted an unauthenticated queue change")
        require(paused_rows(original) == initial, "Unauthenticated queue command changed the roster")
        for offset, how, position, order in [
            (0, "POS_SET", 0, [selected, regular, first, second]),
            (1, "POS_CUR", 1, [regular, selected, first, second]),
            (-1, "POS_CUR", 0, [selected, regular, first, second]),
            (3, "POS_SET", 3, original),
        ]:
            require(daemon.rpc("changePosition", selected, offset, how) == position,
                    "Daemon acknowledged a different queue position")
            require(paused_rows(order) == initial, "Queue change modified a native member outside of order")

        require(sentinel.read_bytes() == b"independent queue sentinel", "A queue change touched bystander bytes")
        require(not any(daemon.root.glob("queue-fixture-*.bin")), "A queue change created torrent payload")
        require(not (daemon.root / "never-open").exists(), "A queue change wrote a non-torrent payload")
        print("CHUNKS_ARIA2_QUEUE " + json.dumps({
            "version": version, "native_moves": ["front", "later", "earlier", "back"],
            "stopped_torrents": len(torrent_gids), "non_torrent_bystanders": 1,
            "verified": ["full_waiting_order", "exact_infohash", "paused_state", "no_payload", "auth"],
        }, sort_keys=True))


def qualify(binary, version):
    with tempfile.TemporaryDirectory(prefix="chunks-aria2-") as work, ExitStack() as fixtures:
        root = Path(work)
        tracker = fixtures.enter_context(ThreadingHTTPServer((LOOPBACK, 0), Handler))
        thread = Thread(target=tracker.serve_forever, daemon=True)
        thread.start()
        fixtures.callback(tracker.shutdown)
        payload, torrent, infohash = make_fixture(tracker.server_port)

        seed = fixtures.enter_context(Daemon(binary, root / "seed", version))
        target = fixtures.enter_context(Daemon(binary, root / "target", version))
        verifier = fixtures.enter_context(Daemon(binary, root / "verifier", version))
        gid = "a123000000000001"
        # The same GID is legal in distinct daemons. Only the target token may read the target row.
        seed.payload.write_bytes(payload)
        seed.add(torrent, gid, paused=False)
        check_completed(seed, gid, infohash, payload)
        target.add(torrent, gid, paused=True)
        paused = target.rpc("tellWaiting", 0, 2, STATUS_KEYS)
        require(len(paused) == 1 and paused[0]["gid"] == gid and paused[0]["status"] == "paused",
                "Stopped Add did not produce exactly one paused row")
        require(paused[0]["infoHash"] == infohash and not target.payload.exists(),
                "Stopped Add must expose the exact infohash without creating payload")
        refused(lambda: target.rpc("tellStatus", gid, STATUS_KEYS, token=""), "Unauthorized",
                "The target admitted an unauthenticated status request")
        refused(lambda: target.rpc("tellStatus", gid, STATUS_KEYS, token=seed.token), "Unauthorized",
                "The target admitted the other daemon's token")
        refused(lambda: target.rpc("getSessionInfo", token=""), "Unauthorized",
                "The daemon session could be read without authentication")
        refused(lambda: target.rpc("getSessionInfo", token=seed.token), "Unauthorized",
                "The target admitted another daemon's token for its session ID")
        before_restart = target.session_id()
        require(target.session_id() == before_restart, "The running daemon session ID was unstable")
        require(seed.session_id() != before_restart, "Distinct daemons shared a session ID")
        require(target.rpc("tellActive", STATUS_KEYS) == [], "Paused Add left an active row")

        require(target.rpc("unpause", gid) == gid, "Start did not acknowledge the exact job")
        check_completed(target, gid, infohash, payload)
        wait_for(lambda: seed.status(gid), lambda row: int(row["uploadLength"]) >= len(payload),
                 "The original peer did not report uploading the payload")
        require(seed.rpc("pause", gid) == gid, "Stop did not acknowledge the original peer")
        wait_for(lambda: seed.status(gid), lambda row: row["status"] == "paused", "Original peer did not stop")
        verifier.add(torrent, gid, paused=False)
        check_completed(verifier, gid, infohash, payload)
        wait_for(lambda: target.status(gid), lambda row: int(row["uploadLength"]) >= len(payload),
                 "The target did not seed the payload to the other peer")
        require(target.rpc("pause", gid) == gid, "Stop did not acknowledge the target")
        wait_for(lambda: target.status(gid), lambda row: row["status"] == "paused", "Target did not stop")

        require(target.rpc("saveSession") == "OK", "aria2 did not save its disposable session")
        target.stop()
        target.start()
        require(target.session_id() != before_restart, "The restarted daemon reused its old session ID")
        restored = target.status(gid)
        require(restored["status"] == "paused" and restored["infoHash"] == infohash,
                "Restart did not retain the exact paused registration")
        require(target.rpc("remove", gid) == gid, "Remove did not acknowledge the exact job")
        # aria2 drops a paused job immediately, without a stopped-result row.
        refused(lambda: target.status(gid), f"GID {gid} is not found", "The removed registration is still readable")
        require(target.rpc("tellActive", STATUS_KEYS) == [] and
                target.rpc("tellWaiting", 0, 2, STATUS_KEYS) == [] and
                target.rpc("tellStopped", 0, 2, STATUS_KEYS) == [], "Removed job is still in native inventory")
        require(target.payload.read_bytes() == payload and seed.payload.read_bytes() == payload and
                verifier.payload.read_bytes() == payload, "Session-only Remove changed payload bytes")
        require(seed.status(gid)["status"] == "paused" and verifier.status(gid)["infoHash"] == infohash,
                "Target operations changed another daemon's registration")
        print("CHUNKS_ARIA2_TORRENT " + json.dumps({
            "version": version, "infohash_v1": infohash, "peer_bytes": len(payload),
            "sha256": hashlib.sha256(payload).hexdigest(),
            "verified": ["auth", "account_isolation", "stopped_add", "download", "seed",
                         "pause", "paused_restart", "distinct_authenticated_daemon_session", "session_only_remove"],
        }, sort_keys=True))
        qualify_paused_queue(binary, version, root, tracker.server_port)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aria2", type=Path, required=True, help="Reviewed local aria2c binary")
    parser.add_argument("--version", default=VERSION, help="Exact expected RPC-reported version")
    args = parser.parse_args()
    qualify(args.aria2.resolve(strict=True), args.version)

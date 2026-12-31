#!/usr/bin/env python3
"""Authorize one exact paused queue move, review live limits, then resume, pause and unregister the last job in a disposable native aria2 fixture."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from collections import Counter
import base64
import re
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Lock, Thread
from time import monotonic_ns
from urllib.error import HTTPError
from urllib.request import Request

from aria2_torrent_fixture import PIECE_LENGTH, bencode, Daemon, LOOPBACK, VERSION, free_port, make_fixture


BYSTANDER = "a123000000000020"
TORRENTS = ["a123000000000021", "a123000000000022", "a123000000000023"]
KEYS = ["gid", "status", "bittorrent", "infoHash", "dir", "seeder", "totalLength", "completedLength",
        "uploadLength", "downloadSpeed", "uploadSpeed"]
READS = {"aria2.getVersion", "aria2.getGlobalStat", "aria2.tellActive", "aria2.tellWaiting", "aria2.tellStopped",
         "aria2.tellStatus", "aria2.getSessionInfo", "aria2.getFiles", "aria2.getGlobalOption", "aria2.getOption"}


class RelayServer(ThreadingHTTPServer):
    connections = 0

    def get_request(self):
        # The accept loop is single threaded, before any per-request worker.
        sock, address = super().get_request()
        self.connections += 1
        return sock, address


class RelayTransport(BaseHTTPRequestHandler):
    # Keep the reverse tunnel open across consecutive Android requests. Frame
    # each reply independently and flush headers and small JSON bodies together.
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True
    wbufsize = 65536
    timeout = 5

    def log_message(self, *_):
        pass

    def read_rpc(self):
        lengths = self.headers.get_all("Content-Length", [])
        if (self.path != "/jsonrpc" or "Transfer-Encoding" in self.headers or
                len(lengths) != 1 or not re.fullmatch("[1-9][0-9]{0,3}", lengths[0])):
            raise ValueError
        length = int(lengths[0])
        if length > 8192:
            raise ValueError
        body = self.rfile.read(length)
        if len(body) != length:
            raise ValueError
        payload = json.loads(body)
        if not isinstance(payload, dict):
            raise ValueError
        return body, payload

    def send_rpc(self, code, reply):
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(reply)))
        self.end_headers()
        self.wfile.write(reply)
        self.wfile.flush()


def multi_file(tracker, name="queue-fixture-0.bin"):
    def encode(value):
        if isinstance(value, list):
            return b"l" + b"".join(map(encode, value)) + b"e"
        if isinstance(value, dict):
            return b"d" + b"".join(encode(k) + encode(v) for k, v in sorted(value.items())) + b"e"
        return bencode(value)

    return encode({"announce": f"http://{LOOPBACK}:{tracker}/announce", "info": {
        "files": [{"length": PIECE_LENGTH, "path": [f"{i}.bin"]} for i in range(3)],
        "name": name, "piece length": PIECE_LENGTH, "private": 1,
        "pieces": b"".join(hashlib.sha1(bytes([i]) * PIECE_LENGTH).digest() for i in range(3))}})


def exercise(daemon, command):
    # Seed time cannot be unset. Provision it before any registration so
    # both the daemon and the per-job test have an exact reversible baseline.
    assert daemon.rpc("changeGlobalOption", {"seed-time": "20"}) == "OK"
    tracker = free_port()
    meta = multi_file(tracker, "universal-aria")
    # This synthetic dictionary has exactly two keys, announce then info.
    info_hash = hashlib.sha1(meta.split(b"4:info", 1)[1][:-1]).hexdigest()
    encoded = base64.b64encode(meta).decode("ascii")
    additions = []
    marker = daemon.root / "queue-marker"
    marker.write_bytes(b"Independent aria2 test bytes")
    assert daemon.rpc("addUri", [f"http://{LOOPBACK}:{tracker}/never-open"],
                      {"gid": BYSTANDER, "pause": "true"}) == BYSTANDER
    for index, gid in enumerate(TORRENTS):
        _, metainfo, _ = make_fixture(tracker, f"queue-fixture-{index}.bin")
        daemon.add(multi_file(tracker) if index == 0 else metainfo, gid, paused=True)
    before = daemon.rpc("tellWaiting", 0, 513, KEYS)
    assert [row["gid"] for row in before] == [BYSTANDER, *TORRENTS]
    assert all(row["status"] == "paused" for row in before)
    assert not before[0].get("infoHash")
    selected = TORRENTS[-1]
    moves = []
    expected_moves = ["aria2.changePosition", "aria2.unpause", "aria2.unpause",
                      "aria2.pause", "aria2.pause", "aria2.remove"]
    lock = Lock()

    life = TORRENTS[1]
    retained_path = daemon.root / "queue-fixture-1.bin"
    retained = []

    keys = ("max-concurrent-downloads", "max-overall-download-limit", "max-overall-upload-limit",
            "max-download-limit", "max-upload-limit", "bt-max-peers", "split", "max-tries",
            "retry-wait", "connect-timeout", "timeout", "bt-tracker-connect-timeout",
            "bt-tracker-timeout", "bt-stop-timeout", "enable-http-keep-alive", "ftp-reuse-connection",
            "max-connection-per-server", "bt-request-peer-speed-limit",
            "bt-max-open-files", "lowest-speed-limit", "max-file-not-found", "stream-piece-selector", "min-split-size",
            "seed-ratio", "seed-time")
    initial = dict(zip(keys, ("5", "0", "0", "0", "0", "55", "5", "5", "0", "60", "60",
                              "60", "60", "0", "true", "true", "1", "51200", "100", "0", "0",
                              "default", "20971520", "0", "20"), strict=True))
    newer = ("bt-require-crypto", "bt-min-crypto-level", "enable-peer-exchange",
             "bt-enable-lpd", "bt-prioritize-piece", "bt-tracker-interval", "file-allocation")
    keys += newer

    def settings():
        options = daemon.rpc("getGlobalOption")
        return {key: options.get(key, "") if key == "bt-prioritize-piece" else options[key] for key in keys}

    observed = settings()
    assert all(observed[key] == value for key, value in initial.items())
    initial = observed
    targets = {key: "7" for key in keys}
    targets.update({key: "65537" for key in (*keys[1:5], "bt-request-peer-speed-limit")})
    targets["max-concurrent-downloads"] = "3"
    targets["stream-piece-selector"] = "geom"
    targets.update({"bt-max-open-files": "64", "lowest-speed-limit": "65537", "min-split-size": "3145728"})
    targets.update({"bt-stop-timeout": "65537", "enable-http-keep-alive": "false",
                    "ftp-reuse-connection": "false", "seed-ratio": "655.37", "seed-time": "65537"})
    for key in ("bt-require-crypto", "enable-peer-exchange", "bt-enable-lpd"):
        targets[key] = {"true": "false", "false": "true"}[initial[key]]
    for key, choices in (
        ("bt-min-crypto-level", ("plain", "arc4")),
        ("bt-prioritize-piece", ("", "head", "tail", "head,tail")),
        ("file-allocation", ("none", "prealloc", "trunc", "falloc")),
    ):
        targets[key] = next(choice for choice in choices if choice != initial[key])
    targets["bt-tracker-interval"] = "65537"
    edits = [(key, value) for key in keys for value in (targets[key], initial[key])]
    changes = []
    selections = []
    expected = ["1,3", "1,2,3"]

    job_keys = ("max-download-limit", "max-upload-limit", "bt-max-peers", "bt-request-peer-speed-limit",
                "seed-ratio", "seed-time", "bt-stop-timeout", "bt-tracker-connect-timeout", "bt-tracker-timeout")
    def job_settings(gid):
        raw = daemon.rpc("getOption", gid)
        assert raw["bt-remove-unselected-file"] == "false"
        return {key: raw[key] for key in job_keys}

    original = {gid: job_settings(gid) for gid in TORRENTS}
    assert original[TORRENTS[0]] == {key: initial[key] for key in job_keys}
    transfer_edits = [(key, value) for key in job_keys for value in
                      ("42" if key == "bt-max-peers" else targets[key], original[TORRENTS[0]][key])]
    applied = []

    def check_transfer_edits():
        assert settings() == initial and changes == edits and selections == expected
        verify_selection()
        verify_unchanged_after_move()
        for gid in TORRENTS:
            expected_job = original[gid].copy()
            if gid == TORRENTS[0]:
                expected_job.update(applied)
            assert job_settings(gid) == expected_job

    def verify_selection():
        flags = [file["selected"] for file in daemon.rpc("getFiles", TORRENTS[0])]
        assert flags == ["true", "false" if len(selections) == 1 else "true", "true"]


    def verify_unchanged_after_move():
        assert moves == ["aria2.changePosition"]
        assert daemon.rpc("tellWaiting", 0, 513, KEYS) == [before[0], before[1], before[3], before[2]]
        assert all(daemon.rpc("tellStatus", row["gid"], KEYS) == row for row in before)
        assert not daemon.rpc("tellActive", KEYS) and not daemon.rpc("tellStopped", 0, 513, KEYS)
        assert marker.read_bytes() == b"Independent aria2 test bytes"
        assert not any(daemon.root.glob("queue-fixture-*.bin")) and not (daemon.root / "never-open").exists()

    # Keep bounded failure evidence even if the Android transport loses its reply.
    # Unknown method strings, params, URLs, headers and bodies must never reach logs.
    permitted = READS | {"aria2.changePosition", "aria2.changeGlobalOption", "aria2.changeOption",
                         "aria2.unpause", "aria2.pause", "aria2.remove", "aria2.addTorrent"}
    calls = Counter()
    completed = Counter()
    daemon_ns = 0
    last = ["none"]

    def verify_before_spare_slot():
        assert moves == expected_moves
        assert changes == edits and settings() == initial
        assert selections == expected
        verify_selection()
        print("CHUNKS_ARIA2_SELECTION files=3 exact_writes=2 restored=true", flush=True)
        print(f"CHUNKS_ARIA2_LIMITS fields={len(keys)} exact_writes={len(changes)} restored=true", flush=True)
        (added_gid, paths), = additions
        after = daemon.rpc("tellWaiting", 0, 513, KEYS)
        assert after[:-1] == [before[0], before[1], before[3]]
        assert after[-1]["gid"] == added_gid and after[-1]["infoHash"] == info_hash
        assert after[-1]["status"] == "paused" and after[-1]["dir"] == str(daemon.root)
        assert paths == set(daemon.root.iterdir())
        files = daemon.rpc("getFiles", added_gid)
        assert [(f["index"], f["path"], f["length"], f["selected"]) for f in files] == [
            (str(i + 1), str(daemon.root / "universal-aria" / f"{i}.bin"), str(PIECE_LENGTH),
             "false" if i == 1 else "true") for i in range(3)]
        print("CHUNKS_ARIA2_ADD_SELECTION wanted=2 skipped=1 native_write=1", flush=True)
        print("CHUNKS_ARIA2_ADD exact_writes=1 paused=true files_unchanged=true", flush=True)
        assert retained == [retained_path.read_bytes()]
        print("CHUNKS_ARIA2_REMOVE exact_gid=1 absent=true payload_preserved=true", flush=True)
        assert not daemon.rpc("tellActive", KEYS) and not daemon.rpc("tellStopped", 0, 513, KEYS)
        assert marker.read_bytes() == b"Independent aria2 test bytes"
        assert not (daemon.root / "never-open").exists()
        assert not any((daemon.root / f"queue-fixture-{i}.bin").exists() for i in (0, 2))
        print("CHUNKS_ARIA2_LIFECYCLE exact_resume=1 exact_pause=1 untouched_bystanders=2", flush=True)
        print("CHUNKS_ARIA2_FULL_QUEUE exact_wait=1 exact_pause=1 active_preserved=true order_restored=true", flush=True)
        print("CHUNKS_ARIA2_INSTALLED_QUEUE exact_gid_write=1 paused=4 other_download=1 full_readback=true", flush=True)

    paused = []

    def verify_spare_slot():
        assert moves == expected_moves + ["aria2.unpause", "aria2.unpause"]
        assert settings() == initial
        assert retained == [retained_path.read_bytes()]
        assert marker.read_bytes() == b"Independent aria2 test bytes"
        assert not (daemon.root / "never-open").exists()
        assert not (daemon.root / "queue-fixture-0.bin").exists()
        assert daemon.rpc("tellWaiting", 0, 513, KEYS) == before[:2]
        assert not daemon.rpc("tellStopped", 0, 513, KEYS)
        active = daemon.rpc("tellActive", KEYS)
        assert len(active) == 2 and all(row["status"] == "active" for row in active)
        assert {row["gid"]: row["infoHash"] for row in active} == {
            selected: before[3]["infoHash"], additions[0][0]: info_hash}
        print("CHUNKS_ARIA2_SPARE active=2 limit=5 paused_siblings=2 exact_unpause=1", flush=True)

    accepting = True
    flushed = 0

    class Relay(RelayTransport):
        def do_POST(self):
            nonlocal daemon_ns, flushed
            try:
                body, payload = self.read_rpc()
                method = payload.get("method")
                with lock:
                    # A pooled socket can outlive the Android subprocess.
                    if not accepting:
                        self.send_error(503)
                        return
                    name = method if isinstance(method, str) and method in permitted else "unknown"
                    last[0] = name
                    calls[name] += 1
                    if method == "aria2.changeGlobalOption":
                        if len(changes) >= len(edits):
                            self.send_error(403)
                            return
                        key, value = edits[len(changes)]
                        if payload.get("params") != [f"token:{daemon.token}", {key: value}]:
                            self.send_error(403)
                            return
                        verify_unchanged_after_move()
                        assert settings() == (initial if not changes else initial | dict(changes[-1:]))
                        changes.append((key, value))
                    elif method == "aria2.getOption":
                        reviewed = [TORRENTS[0], selected, life] + [gid for gid, _ in additions]
                        if payload.get("params") not in [[f"token:{daemon.token}", gid] for gid in reviewed]:
                            self.send_error(403)
                            return
                    elif method == "aria2.changeOption" and len(selections) == 2:
                        if len(applied) >= len(transfer_edits):
                            self.send_error(403)
                            return
                        field, value = transfer_edits[len(applied)]
                        if payload.get("params") != [f"token:{daemon.token}", TORRENTS[0], {field: value}]:
                            self.send_error(403)
                            return
                        check_transfer_edits()
                        applied.append((field, value))
                    elif method == "aria2.changeOption":
                        if len(selections) >= 2 or payload.get("params") != [
                                f"token:{daemon.token}", TORRENTS[0], {"select-file": expected[len(selections)]}]:
                            self.send_error(403)
                            return
                        verify_selection()
                        verify_unchanged_after_move()
                        selections.append(expected[len(selections)])
                    elif method == "aria2.addTorrent":
                        params = payload.get("params")
                        options = params[-1] if isinstance(params, list) and params else None
                        gid = options.get("gid") if isinstance(options, dict) else None
                        if (additions or moves != expected_moves
                                or not isinstance(gid, str) or not re.fullmatch("[0-9a-f]{16}", gid)
                                or gid in [BYSTANDER, *TORRENTS] or params != [f"token:{daemon.token}", encoded, [], {
                                    "gid": gid, "pause": "true", "dir": str(daemon.root),
                                    "rpc-save-upload-metadata": "false", "bt-remove-unselected-file": "false",
                                    "select-file": "1,3"}]):
                            self.send_error(403)
                            return
                        assert daemon.rpc("tellWaiting", 0, 513, KEYS) == [before[0], before[1], before[3]]
                        additions.append((gid, set(daemon.root.iterdir())))
                    elif method not in READS:
                        sequence = (("aria2.changePosition", selected, 2, "POS_SET"),
                                    ("aria2.unpause", life), ("aria2.unpause", selected),
                                    ("aria2.pause", selected), ("aria2.pause", life), ("aria2.remove", life))
                        if additions:
                            added = additions[0][0]
                            sequence += (("aria2.unpause", selected), ("aria2.unpause", added),
                                         ("aria2.pause", added), ("aria2.pause", selected), ("aria2.unpause", added))
                        params = payload.get("params")
                        if (not isinstance(params, list) or not params or params[0] != f"token:{daemon.token}" or
                                len(moves) >= len(sequence) or (method, *params[1:]) != sequence[len(moves)]):
                            self.send_error(403)
                            return
                        if len(moves) == len(expected_moves):
                            verify_before_spare_slot()
                        if len(moves) == len(expected_moves) + 1:
                            assert [r["gid"] for r in daemon.rpc("tellActive", KEYS)] == [selected]
                            rows = daemon.rpc("tellWaiting", 0, 513, KEYS)
                            assert rows[:-1] == before[:2]
                            assert rows[-1]["gid"] == additions[0][0] and rows[-1]["status"] == "paused"
                        if len(moves) == len(expected_moves) + 2:
                            verify_spare_slot()
                            # Prepare a full single-slot review after the app pauses the added job.
                            assert daemon.rpc("changeGlobalOption", {keys[0]: "1"}) == "OK"
                        if len(moves) == len(expected_moves) + 3:
                            assert [r["gid"] for r in daemon.rpc("tellActive", KEYS)] == [selected]
                            rows = daemon.rpc("tellWaiting", 0, 513, KEYS)
                            assert rows[0]["gid"] == added and rows[0]["status"] == "paused"
                            assert rows[1:] == before[:2]
                            paused.append(rows[0])
                        if len(moves) == len(expected_moves) + 4:
                            assert not daemon.rpc("tellActive", KEYS)
                            rows = daemon.rpc("tellWaiting", 0, 513, KEYS)
                            assert rows[0] == before[3] | {"totalLength": str(len(make_fixture(tracker)[0]))}
                            assert rows[1:] == [paused.pop(), *before[:2]]
                            paused.append(rows[0])
                        if len(moves) == 1:
                            assert selections == expected
                            verify_selection()
                            assert changes == edits and settings() == initial
                            verify_unchanged_after_move()
                            assert applied == transfer_edits
                            check_transfer_edits()
                            print(f"CHUNKS_ARIA2_TRANSFER_LIMITS fields={len(job_keys)} exact_writes={len(applied)} siblings=2 restored=true", flush=True)
                            # Fixture-only saturation, independent of the observed app edits.
                            assert daemon.rpc("changeGlobalOption", {keys[0]: "1"}) == "OK"
                        if len(moves) in (2, 3, 4):
                            assert settings() == initial | {keys[0]: "1"}
                            assert [r["gid"] for r in daemon.rpc("tellActive", KEYS)] == [life]
                            assert daemon.rpc("tellStatus", life, KEYS)["status"] == "active"
                            status = "waiting" if len(moves) == 3 else "paused"
                            assert daemon.rpc("tellWaiting", 0, 513, KEYS) == [
                                before[0], before[1], before[3] | {"status": status}]
                            assert not (daemon.root / "queue-fixture-2.bin").exists()
                            if len(moves) == 4:
                                assert daemon.rpc("changeGlobalOption", {keys[0]: initial[keys[0]]}) == "OK"
                                assert settings() == initial
                        if method == "aria2.remove":
                            resumed = daemon.rpc("tellStatus", life, KEYS)
                            assert resumed == before[2] | {"totalLength": str(len(make_fixture(tracker)[0]))}
                            assert daemon.rpc("tellWaiting", 0, 513, KEYS) == [resumed, before[0], before[1], before[3]]
                            # The fixture owns this paused path. A nonempty canary also
                            # detects truncation when the native job has no pieces yet.
                            assert not retained_path.is_symlink()
                            if not retained_path.exists() or not retained_path.stat().st_size:
                                retained_path.write_bytes(make_fixture(tracker)[0])
                            retained.append(retained_path.read_bytes())
                            assert retained[0]
                        moves.append(method)
                    request = Request(f"http://{LOOPBACK}:{daemon.rpc_port}/jsonrpc", data=body,
                                      headers={"Content-Type": "application/json"})
                    started = monotonic_ns()
                    try:
                        response = daemon.opener.open(request, timeout=5)
                    except HTTPError as failure:
                        response = failure
                    with response:
                        code, reply = response.code, response.read(1_048_577)
                    daemon_ns += monotonic_ns() - started
                    completed[name] += 1
                if len(reply) > 1_048_576:
                    self.send_error(502)
                    return
            except (ValueError, OSError):
                self.send_error(400)
                return
            try:
                self.send_rpc(code, reply)
            except OSError:
                # An interrupted write is never permission to repeat the RPC
                # or append an HTTP error to a partially sent response.
                self.close_connection = True
                return
            with lock:
                flushed += 1

    with RelayServer((LOOPBACK, 0), Relay) as relay:
        worker = Thread(target=relay.serve_forever, daemon=True)
        worker.start()
        try:
            env = os.environ | {"CHUNKS_ARIA2_SOURCE": encoded, "CHUNKS_ARIA2_PORT": str(relay.server_port), "CHUNKS_ARIA2_SECRET": daemon.token}
            # One 420 s instrumentation run plus bounded adb setup, diagnostics,
            # termination and reverse removal. Never replay an interrupted run.
            subprocess.run(command, check=True, timeout=930, env=env)
        finally:
            with lock:
                accepting = False
            relay.shutdown()
            worker.join()
            with lock:
                print(f"CHUNKS_ARIA2_FORWARD daemon_ms={daemon_ns // 1_000_000} "
                      f"connections={relay.connections} flushed={flushed}", flush=True)
                print(f"CHUNKS_ARIA2_RELAY last={last[0]} admitted_moves={len(moves)} "
                      f"selections={len(selections)} limits={len(changes)} adds={len(additions)} "
                      f"calls={sum(calls.values())} replies={sum(completed.values())}", flush=True)
                for method in sorted(calls):
                    print(f"CHUNKS_ARIA2_RPC method={method} calls={calls[method]} "
                          f"daemon_replies={completed[method]}", flush=True)
    assert moves == expected_moves + ["aria2.unpause", "aria2.unpause", "aria2.pause", "aria2.pause", "aria2.unpause"]
    assert settings() == initial | {keys[0]: "1"}
    assert daemon.rpc("changeGlobalOption", {keys[0]: initial[keys[0]]}) == "OK"
    assert settings() == initial
    assert retained == [retained_path.read_bytes()]
    assert marker.read_bytes() == b"Independent aria2 test bytes"
    assert not (daemon.root / "never-open").exists()
    assert not (daemon.root / "queue-fixture-0.bin").exists()
    assert not daemon.rpc("tellStopped", 0, 513, KEYS)
    assert daemon.rpc("tellWaiting", 0, 513, KEYS) == [paused[0], *before[:2]]
    active = daemon.rpc("tellActive", KEYS)
    assert [(r["gid"], r["infoHash"], r["status"]) for r in active] == [(additions[0][0], info_hash, "active")]
    print("CHUNKS_ARIA2_MAKE_ROOM selected_pause=1 exact_start=1 paused_siblings=2", flush=True)


if __name__ == "__main__":
    with TemporaryDirectory(prefix="chunks-installed-aria2-queue-") as root:
        with Daemon(Path(sys.argv[1]), Path(root) / "aria2", VERSION) as daemon:
            exercise(daemon, sys.argv[2:])

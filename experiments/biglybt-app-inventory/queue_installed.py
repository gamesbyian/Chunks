#!/usr/bin/env python3
"""Verify one queue move, restored limits one Start/Stop and one stopped public v1 Add."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
from threading import Lock, Thread
import time

from run import READ_ACCESSORS, ROUTE, body_for, docker, exchange, main, token


def exercise(container, secret, command):
    auth = token(secret)
    status, headers, _ = exchange(container, body_for("session-get", fields=["biglybt-version"]), auth)
    assert status == 409
    csrf, = [value.strip() for name, value in headers if name.lower() == "x-transmission-session-id"]

    payload = bytes(range(256)) * 120
    info = (b"d6:lengthi30720e4:name9:plain.bin12:piece lengthi16384e6:pieces40:"
            + hashlib.sha1(payload[:16384]).digest() + hashlib.sha1(payload[16384:]).digest() + b"e")
    document = base64.b64encode(b"d4:info" + info + b"e").decode()
    digest = hashlib.sha1(info).hexdigest()
    submissions = []
    removals = []

    def read_roster(running=False):
        status, _, body = exchange(container, body_for("torrent-get", fields=[
            "queuePosition", "id", "isForced", "error", "hashString", "name", "status", "metadataPercentComplete",
            "downloadDir", "torrentFile", "addedDate", "downloadedEver", "uploadedEver",
        ]), auth, csrf)
        response = json.loads(body)
        assert status == 200 and response["tag"] == 23 and response["result"] == "success"
        rows = sorted(response["arguments"]["torrents"], key=lambda row: row["queuePosition"])
        if submissions and not removals:
            added = rows.pop()
            assert added["queuePosition"] == 4 and added["id"] == submissions[0]
            assert added["name"] == "plain.bin" and added["hashString"].lower() == digest
            assert added["downloadDir"] == "/fixture/payloads" and added["metadataPercentComplete"] == 1
            assert (added["status"], added["status.biglybt"], added["error"], added["isForced"]) == (0, 70, 0, False)
        assert [row.pop("queuePosition") for row in rows] == [1, 2, 3]
        for index, row in enumerate(rows):
            assert row["isForced"] is False and row["error"] == 0 and row["metadataPercentComplete"] == 1
            expected = (4, 50) if running and index == 0 else (0, 70)
            assert (row["status"], row["status.biglybt"]) == expected
        return rows

    before = read_roster()
    selected = before[-1]["id"]
    assert before[-1]["name"] == "Witness-2.bin"
    dock = ["exec", container, "bash", "-c"]
    docker(*dock, "printf '%s' 'independent synthetic bytes' > /fixture/payloads/queue-marker")
    observed = []
    changes = []
    file_edits = [{"priority-high": [0]}, {"priority-normal": [0]}, {"sequential": True}, {"sequential": False}]
    applied_files = []

    def check_priorities():
        status, _, data = exchange(container, body_for("torrent-get", fields=[
            "id", "priorities", "wanted", "fileStats", "sequential", "speedLimitUpload", "speedLimitDownload"]), auth, csrf)
        response = json.loads(data)
        assert status == 200 and response["result"] == "success"
        rows = response["arguments"]["torrents"]
        if submissions and not removals:
            added, = [row for row in rows if row["id"] == submissions[0]]
            assert added["priorities"] == [0] and added["wanted"] == [True]
            assert added["fileStats"] == [{"priority": 0, "wanted": True, "bytesCompleted": 0}]
            rows.remove(added)
        assert len(rows) == 3 and {r["id"] for r in rows} == {r["id"] for r in before}
        for r in rows:
            expected = int(r["id"] == before[0]["id"] and len(applied_files) == 1)
            assert r["sequential"] is (r["id"] == before[0]["id"] and len(applied_files) == 3)
            assert r["speedLimitDownload"] == r["speedLimitUpload"] == 0
            assert r["priorities"] == [expected] and r["wanted"] == [True]
            assert r["fileStats"] == [{"priority": expected, "wanted": True, "bytesCompleted": 0}]

    assert before[0]["name"] == "Witness-0.bin"

    def files():
        return sorted(docker(*dock, "find /fixture/payloads -mindepth 1 -printf '%P:%s\\n'").stdout.splitlines())

    def marker():
        assert docker(*dock, "cat /fixture/payloads/queue-marker").stdout == b"independent synthetic bytes"

    download, active = "download-queue-size", "active-queue-size"
    rate = "speed-limit-down"
    edits = [{active: 9}, {download: 2}, {download: 4}, {active: 4}, {rate: 125}, {rate: 0}]
    upload, port, folder, encryption = "speed-limit-up", "peer-port", "download-dir", "encryption"
    edits.extend([{upload: 40}, {upload: 0}, {port: 51515}, {folder: "/fixture/other"}, {folder: "/fixture/default"}])
    ratio = "seedRatioLimit"
    edits.extend([{ratio: 2.25}, {ratio: 0}])
    start, suffix = "start-added-torrents", "rename-partial-files"
    edits.extend([{start: False}, {start: True}, {suffix: True}, {suffix: False}])
    edits.extend([{encryption: "required"}, {encryption: "preferred"}])
    applied = []

    def check_limits():
        status, _, body = exchange(container, body_for("session-get", fields=[
            download, active, "seed-queue-size", "download-queue-enabled",
            start, suffix, ratio, "seedRatioLimited", rate, rate + "-enabled", upload, upload + "-enabled", port, folder, encryption]), auth, csrf)
        assert status == 200
        values = json.loads(body)["arguments"]
        expected = {download: 4, active: 4, rate: 0, ratio: 0, start: True, suffix: False,
                    upload: 0, folder: "/fixture/default", encryption: "preferred"}
        for edit in applied:
            expected.update(edit)
        assert values[ratio] == expected[ratio] and values["seedRatioLimited"] is (expected[ratio] > 0)
        assert values[start] is expected[start] and values[suffix] is expected[suffix]
        assert values[rate + "-enabled"] is (expected[rate] > 0)
        assert values[rate] == expected[rate]
        assert values[upload + "-enabled"] is (expected[upload] > 0) and values[upload] == expected[upload]
        # The fixture starts on a port of its own choice, so only the reviewed port is exact.
        assert values[port] == expected.get(port, values[port])
        assert values[folder] == expected[folder] and values[encryption] == expected[encryption]
        assert values["download-queue-enabled"] is True
        assert values[active] == expected[active] and values[download] == expected[download]
        assert values["seed-queue-size"] == expected[download] - expected[active]
        assert read_roster() == [before[0], before[2], before[1]]

    lock = Lock()

    class QueueRelay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            began = time.monotonic()
            method = None

            def note(result):
                # Method names and times only, so a hosted failure shows whether the fixture dropped a read.
                print(f"CHUNKS_BIGLY_RELAY: {method} {result} after {time.monotonic() - began:.1f}s", flush=True)

            try:
                size = int(self.headers.get("Content-Length", 0))
                if self.path != ROUTE or not 0 < size <= 8192:
                    self.send_error(400)
                    return
                self.connection.settimeout(5)
                request = self.rfile.read(size)
                content = json.loads(request)
                method = content.get("method")
                authorization = self.headers.get("Authorization")
                session = self.headers.get("X-Transmission-Session-Id")
                with lock:
                    if method == "session-set":
                        if (authorization != auth or session != csrf or observed != ["queue-move-up"]
                                or len(applied) >= len(edits) or json.dumps(content.get("arguments")) != json.dumps(edits[len(applied)])):
                            self.send_error(403)
                            return
                        check_limits()
                        applied.append(edits[len(applied)])
                    elif method == "torrent-set":
                        if (authorization != auth or session != csrf or applied != edits or changes or
                                len(applied_files) >= len(file_edits) or
                                json.dumps(content.get("arguments"), sort_keys=True) !=
                                json.dumps({"ids": [before[0]["id"]], **file_edits[len(applied_files)]}, sort_keys=True)):
                            self.send_error(403)
                            return
                        assert read_roster() == [before[0], before[2], before[1]]
                        check_priorities()
                        applied_files.append(file_edits[len(applied_files)])
                    elif method in ("torrent-start", "torrent-stop"):
                        assert applied_files == file_edits
                        check_priorities()
                        if (authorization != auth or session != csrf or applied != edits or
                                content.get("arguments") != {"ids": [before[0]["id"]]} or
                                (method == "torrent-start" and changes) or
                                (method == "torrent-stop" and changes != ["torrent-start"])):
                            self.send_error(403)
                            return
                        if method == "torrent-start":
                            check_limits()
                            marker()
                            assert files() == [b"queue-marker:27"]
                            print("CHUNKS_BIGLYBT_QUEUE native_stopped=3 reviewed_write=1 readback=exact payload_unchanged=true")
                        else:
                            active_rows = read_roster(running=True)
                            assert active_rows[1:] == [before[2], before[1]]
                            assert active_rows[0] == before[0] | {"status": 4, "status.biglybt": 50}
                        changes.append(method)
                    elif method == "torrent-add":
                        if (authorization != auth or session != csrf or submissions or
                                changes != ["torrent-start", "torrent-stop"] or content.get("arguments") !=
                                {"metainfo": document, "download-dir": "/fixture/payloads", "paused": True}):
                            self.send_error(403)
                            return
                        check_limits()
                        check_priorities()
                        marker()
                        assert files() == [b"Witness-0.bin:25600", b"queue-marker:27"]
                        submissions.append(None)
                    elif method == "torrent-remove":
                        if (authorization != auth or session != csrf or removals or len(submissions) != 1 or
                                not submissions[0] or content.get("arguments") !=
                                {"ids": submissions, "delete-local-data": False}):
                            self.send_error(403)
                            return
                        check_limits()
                        check_priorities()
                        marker()
                        assert files() == [b"Witness-0.bin:25600", b"queue-marker:27"]
                        removals.append(docker(*dock, "sha256sum /fixture/payloads/Witness-0.bin").stdout)
                    elif method not in READ_ACCESSORS:
                        if (method != "queue-move-up" or content.get("arguments") != {"ids": [selected]}
                                or authorization != auth or session != csrf or observed):
                            self.send_error(403)
                            return
                        observed.append(method)
                    reply = exchange(container, request, authorization, session)
                    if method == "torrent-add":
                        assert reply[0] == 200
                        receipt = json.loads(reply[2])["arguments"]["torrent-added"]
                        assert receipt["hashString"].lower() == digest and receipt["name"] == "plain.bin"
                        assert receipt["id"] > 0 and receipt["id"] not in [r["id"] for r in before]
                        submissions[0] = receipt["id"]
                if reply is None:
                    note("no reply from BiglyBT")
                    self.send_error(503)
                    return
            except (ValueError, TimeoutError, subprocess.TimeoutExpired) as failure:
                note(type(failure).__name__)
                self.send_error(400)
                return
            code, fields, payload = reply
            if code not in (200, 401, 409) or time.monotonic() - began > 5:
                note(code)
            self.send_response(code)
            for name, value in fields:
                if name.lower() in {"www-authenticate", "x-transmission-session-id"}:
                    self.send_header(name, value.strip())
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    with ThreadingHTTPServer(("127.0.0.1", 0), QueueRelay) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            env = os.environ | {"CHUNKS_BIGLY_DISPOSABLE_ENDPOINT": f"http://127.0.0.1:{server.server_port}{ROUTE}",
                                "CHUNKS_BIGLY_DISPOSABLE_PASSWORD": secret}
            subprocess.run(command, env=env, check=True, timeout=700)
        finally:
            server.shutdown()
            thread.join()
    assert len(submissions) == 1 and submissions[0] is not None
    assert removals == [docker(*dock, "sha256sum /fixture/payloads/Witness-0.bin").stdout]
    print("CHUNKS_BIGLYBT_REMOVE exact_stopped_registration=1 payload_delete_requested=false siblings_retained=3")
    assert changes == ["torrent-start", "torrent-stop"]
    assert applied_files == file_edits
    check_priorities()
    print("CHUNKS_BIGLYBT_SEQUENTIAL on=1 off=1 rates_and_siblings_unchanged=true")
    print("CHUNKS_BIGLYBT_PRIORITIES high=1 normal=1 selection_and_siblings_unchanged=true")
    assert observed == ["queue-move-up"]
    assert applied == edits
    check_limits()
    fields_changed = set().union(*applied)
    print(f"CHUNKS_BIGLYBT_LIMITS fields={len(fields_changed)} exact_writes={len(applied)} restored_except_port=true derived_seed_field=true")
    assert read_roster() == [before[0], before[2], before[1]]
    marker()
    assert files() == [b"Witness-0.bin:25600", b"queue-marker:27"]
    print("CHUNKS_BIGLYBT_ADD stopped=1 document=exact directory=exact bystanders_unchanged=3")
    print("CHUNKS_BIGLYBT_LIFECYCLE start=1 stop=1 core_states=70,50,70 bystanders_unchanged=2 allocated=25600")


if __name__ == "__main__":
    main(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3:], queue_exercise=exercise)

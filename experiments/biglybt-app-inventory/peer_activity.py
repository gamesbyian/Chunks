#!/usr/bin/env python3
"""Check XMWebUI peer-field selection on one disposable job with loopback-only networking."""
import json
from pathlib import Path
import subprocess
import sys
import time

from run import body_for, exchange, main, token

FLAGS = ["isIncoming", "isDownloadingFrom", "isUploadingTo", "isUTP"]


def exercise(container, secret, command):
    auth = token(secret)
    status, headers, _ = exchange(container, body_for("session-get"), auth)
    assert status == 409
    csrf, = [v.strip() for k, v in headers if k.lower() == "x-transmission-session-id"]

    def call(method, **arguments):
        code, _, raw = exchange(container, body_for(method, **arguments), auth, csrf)
        result = json.loads(raw)
        assert code == 200 and result["tag"] == 23 and result["result"] == "success"
        return result["arguments"]

    port = call("session-get", fields=["peer-port"])["peer-port"]
    assert type(port) is int and 1 <= port <= 65535
    fields = ["id", "hashString", "status", "status.biglybt"]
    before = call("torrent-get", fields=fields)["torrents"]
    assert len(before) == 3 and all(row["status"] == 0 for row in before)
    job = before[0]
    target = [job["id"]]

    def read():
        row, = call("torrent-get", ids=target, fields=fields + ["peersConnected", "seeders", "leechers", "peers"],
                    **{"peer-fields": FLAGS})["torrents"]
        assert row["id"] == job["id"] and row["hashString"] == job["hashString"]
        for peer in row["peers"]:
            assert set(peer) == set(FLAGS) and all(type(value) is bool for value in peer.values())
        return row

    def wait_for(predicate):
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            row = read()
            if predicate(row):
                return row
            time.sleep(0.25)
        raise AssertionError("The disposable job did not reach the expected peer state")

    assert read()["seeders"] == -1
    call("torrent-start", ids=target)
    wait_for(lambda r: r["status"] == 4 and r["status.biglybt"] == 50 and r["seeders"] == 0
             and r["peersConnected"] == 0 and r["peers"] == [])
    # Both pieces available. No payload exchange, external trackers or published ports.
    packet = (b"\x13BitTorrent protocol" + bytes(8) + bytes.fromhex(job["hashString"]) +
              b"-UT2210-123456789012" + b"\x00\x00\x00\x02\x05\xc0")
    with subprocess.Popen(["docker", "exec", "-i", container, "bash", "-c",
                           f"exec 3<>/dev/tcp/127.0.0.1/{port} && cat >&3"], stdin=subprocess.PIPE) as sender:
        sender.stdin.write(packet)
        sender.stdin.flush()
        active = wait_for(lambda r: r["peersConnected"] == r["seeders"] == len(r["peers"]) == 1)
        assert active["leechers"] == 0 and active["peers"][0]["isIncoming"]
    call("torrent-stop", ids=target)
    wait_for(lambda r: r["status"] == 0 and r["status.biglybt"] == 70)
    assert before == call("torrent-get", fields=fields)["torrents"]
    print("CHUNKS_BIGLY_PEERS stopped_unknown=1 active_empty=1 incoming_seed=1 flags=4 restored=3")


if __name__ == "__main__":
    if not __debug__ or len(sys.argv) != 3:
        raise SystemExit("Run without optimization and supply BiglyBT.jar and xmwebui.zip")
    main(Path(sys.argv[1]), Path(sys.argv[2]), [], queue_exercise=exercise)

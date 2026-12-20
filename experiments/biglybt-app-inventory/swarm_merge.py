#!/usr/bin/env python3
"""Distinguish a daemon-wide merger preference from a pair-scoped import contract."""
import json
from pathlib import Path
import sys

from run import body_for, exchange, main, token


def exercise(container, secret, command):
    auth = token(secret)
    status, headers, _ = exchange(container, body_for("session-get"), auth)
    assert status == 409
    csrf, = [v.strip() for k, v in headers if k.lower() == "x-transmission-session-id"]

    def read(method, **arguments):
        code, _, raw = exchange(container, body_for(method, **arguments), auth, csrf)
        result = json.loads(raw)
        assert code == 200 and result["tag"] == 23 and result["result"] == "success"
        return result["arguments"]

    def roster():
        return read("torrent-get", fields=["id", "hashString", "status", "totalSize"])["torrents"]

    before = roster()
    assert len(before) == 3 and all(job["status"] == 0 for job in before)
    key = "Merge Same Size Files"
    settings = read("vuze-config-get", keys=[key, key + " Extended"])
    assert settings[key] in (0, 1)
    fields = ["mergedData", "mergedBytes", "swarmMerge"]
    for job in before:
        row, = read("torrent-get", ids=[job["id"]], fields=["id", "hashString", *fields])["torrents"]
        assert row["id"] == job["id"] and row["hashString"] == job["hashString"]
        assert not set(fields).intersection(row)
    assert before == roster()
    print("CHUNKS_BIGLYBT_MERGE global_preference=readable requested_merge_fields=absent stopped_unchanged=3")


if __name__ == "__main__":
    if not __debug__ or len(sys.argv) != 3:
        raise SystemExit("Run without optimization and supply BiglyBT.jar and xmwebui.zip")
    main(Path(sys.argv[1]), Path(sys.argv[2]), [], queue_exercise=exercise)

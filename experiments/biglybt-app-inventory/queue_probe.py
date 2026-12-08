#!/usr/bin/env python3
"""Observe the pinned XMWebUI native queue in the existing offline fixture."""

import argparse
import json
from pathlib import Path

from run import body_for, docker, exchange, main, token


def qualify(container, secret, _):
    version_fields = ["biglybt-version", "version", "rpc-version"]
    hello = body_for("session-get", fields=version_fields)
    authorization = token(secret)
    status, headers, _ = exchange(container, hello, authorization)
    assert status == 409
    csrf, = [value.strip() for name, value in headers if name.lower() == "x-transmission-session-id"]

    fields = ["id", "hashString", "status", "queuePosition", "metadataPercentComplete",
              "downloadedEver", "uploadedEver"]

    def call(method, **arguments):
        code, _, response_body = exchange(container, body_for(method, **arguments), authorization, csrf)
        parsed = json.loads(response_body)
        assert code == 200 and parsed["tag"] == 23 and parsed["result"] == "success"
        return parsed["arguments"]

    def ranked():
        rows = call("torrent-get", fields=fields)["torrents"]
        assert len(rows) == 3
        rows.sort(key=lambda row: row["queuePosition"])
        assert [row["queuePosition"] for row in rows] == [1, 2, 3]
        assert len({row["id"] for row in rows}) == 3
        assert len({row["hashString"] for row in rows}) == 3
        for row in rows:
            exact, = call("torrent-get", ids=[row["id"]], fields=fields)["torrents"]
            assert exact == row
        return rows

    assert call("session-get", fields=version_fields) == {
        "biglybt-version": "4.2.0.0", "version": "1.3.3", "rpc-version": 17,
    }
    initial = ranked()
    incomplete, first, selected = initial
    assert incomplete["metadataPercentComplete"] == 0.0 and incomplete["status"] == 4
    assert all(row["metadataPercentComplete"] == 1.0 and row["status"] == 0 for row in (first, selected))
    assert all(row["downloadedEver"] == row["uploadedEver"] == 0 for row in initial)
    assert all(len(row["hashString"]) == 40 for row in initial)
    baseline = {row["id"]: {key: value for key, value in row.items() if key != "queuePosition"} for row in initial}
    dock_files = ["exec", container, "bash", "-c"]
    docker(*dock_files, "printf '%s' 'independent synthetic bytes' > /fixture/payloads/queue-marker")
    status, _, _ = exchange(container, body_for("queue-move-top", ids=[selected["id"]]), token("wrong"), csrf)
    assert status == 401
    assert ranked() == initial
    waiting, earlier, exact = incomplete["id"], first["id"], selected["id"]
    moves = [
        ("queue-move-top", [exact, waiting, earlier]),
        ("queue-move-down", [waiting, exact, earlier]),
        ("queue-move-up", [exact, waiting, earlier]),
        ("queue-move-bottom", [waiting, earlier, exact]),
    ]
    for method, order in moves:
        call(method, ids=[exact])
        current = ranked()
        assert [row["id"] for row in current] == order
        assert {row["id"]: {key: value for key, value in row.items() if key != "queuePosition"}
                for row in current} == baseline
    assert docker(*dock_files, "find /fixture/payloads -mindepth 1 -printf '%f\\n'").stdout == b"queue-marker\n"
    assert docker(*dock_files, "cat /fixture/payloads/queue-marker").stdout == b"independent synthetic bytes"
    print("CHUNKS_BIGLYBT_NATIVE_QUEUE " + json.dumps({
        "native_moves": ["front", "later", "earlier", "back"], "stopped_v1": 2,
        "incomplete_bystander_status": "downloading_metadata",
        "complete_roster": True, "unchanged_payload": True, "wrong_auth_refused": True,
    }, sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("engine", type=Path)
    parser.add_argument("plugin", type=Path)
    args = parser.parse_args()
    main(args.engine, args.plugin, [], exercise=qualify)

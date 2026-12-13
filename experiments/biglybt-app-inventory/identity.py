#!/usr/bin/env python3
"""Compare generated v1, v2 and hybrid topics inside the pinned disposable daemon."""
import base64
import hashlib
import json
from pathlib import Path
import sys
from urllib.parse import parse_qs

from run import body_for, exchange, main, token

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools/interop"))
from loopback_tracker import bencode


def exercise(container, secret, command):
    auth = token(secret)
    status, headers, _ = exchange(container, body_for("session-get", fields=["biglybt-version"]), auth)
    assert status == 409
    csrf, = [v.strip() for k, v in headers if k.lower() == "x-transmission-session-id"]

    def rpc(method, **args):
        code, _, raw = exchange(container, body_for(method, **args), auth, csrf)
        reply = json.loads(raw)
        assert code == 200 and reply["result"] == "success"
        return reply["arguments"]

    def jobs():
        return rpc("torrent-get", fields=["hashString", "magnetLink", "metadataPercentComplete",
                                          "id", "status", "name", "totalSize"])["torrents"]

    initial = jobs()
    assert len(initial) == 3
    for version in ("v1", "v2", "hybrid"):
        name = f"synthetic-{version}.bin"
        payload = bytes([len(name)]) * 16384
        info = {"name": name, "piece length": len(payload)}
        if version != "v2":
            info.update({"length": len(payload), "pieces": hashlib.sha1(payload).digest()})
        if version != "v1":
            leaf = {"length": len(payload), "pieces root": hashlib.sha256(payload).digest()}
            info.update({"meta version": 2, "file tree": {name: {"": leaf}}})
        sha1 = hashlib.sha1(bencode(info)).hexdigest()
        sha256 = hashlib.sha256(bencode(info)).hexdigest()
        torrent = base64.b64encode(bencode({"info": info})).decode()
        added = rpc("torrent-add", metainfo=torrent, paused=True, **{"download-dir": "/fixture/payloads"})
        assert "torrent-added" in added
        row, = [r for r in jobs() if r["name"] == name]
        assert row["metadataPercentComplete"] == 1 and row["totalSize"] == len(payload) and row["status"] == 0
        locator = sha256[:40] if version == "v2" else sha1
        assert row["hashString"].lower() == locator
        expected = ["urn:btih:" + locator]
        if version != "v1":
            expected.append("urn:btmh:1220" + sha256)
        assert row["magnetLink"].startswith("magnet:?")
        assert [v.lower() for v in parse_qs(row["magnetLink"][8:])["xt"]] == expected
    final = jobs()
    assert len(final) == 6 and all(row in final for row in initial)
    print("CHUNKS_BIGLYBT_TOPICS public_v1=single pure_v2=prefix_and_btmh hybrid=v1_and_btmh")


if __name__ == "__main__":
    if not __debug__ or len(sys.argv) != 3:
        raise SystemExit("Run without optimization and supply BiglyBT.jar and xmwebui.zip")
    main(Path(sys.argv[1]), Path(sys.argv[2]), [], queue_exercise=exercise)

"""Check the two synthetic stopped jobs on an isolated qBittorrent 5.3.1 fixture.

Use the same loopback relay, temporary daemon and PYTHONPATH as piece_map_fixture.
Stage only in an empty disposable /downloads mount. Then register once, or check
an existing pair read-only. Never use a personal daemon or a live downloads folder.
"""

from hashlib import sha1, sha256
import json
import os
from pathlib import Path
import sys

from piece_map_fixture import Qbittorrent, bencode, wait_for


def fixture(hybrid):
    name = f"qbit-{int(hybrid)}.bin"
    blocks = [bytes([1 + int(hybrid)]) * 16384, bytes([3]) * 16384]
    layer = b"".join(sha256(block).digest() for block in blocks)
    root = sha256(layer).digest()
    info = {"file tree": {name: {"": {"length": 32768, "pieces root": root}}},
            "meta version": 2, "name": name, "piece length": 16384, "private": 1}
    if hybrid:
        info.update(length=32768, pieces=b"".join(sha1(block).digest() for block in blocks))
    return info, b"".join(blocks), {root: layer}


def main():
    action, directory = sys.argv[1:]
    assert action in ("stage", "register", "check")
    root = Path(directory)
    jobs = [fixture(False), fixture(True)]
    if action == "stage":
        assert not any(root.iterdir())
        for info, payload, _ in jobs:
            with (root / info["name"]).open("xb") as target:
                target.write(payload)
        return
    rpc = Qbittorrent()
    assert rpc.request("torrents/info")[0] == 403
    assert rpc.form("auth/login", {"username": "admin", "password": os.environ["CHUNKS_TEST_QUEUE_PASSWORD"]})[0] in (200, 204)
    assert rpc.cookie and rpc.request("app/version") == (200, b"v5.3.1")
    if action == "register":
        assert not rpc.roster()
        settings = {"incomplete_files_ext": False, "temp_path_enabled": False}
        assert rpc.form("app/setPreferences", {"json": json.dumps(settings)})[0] == 200
        assert not json.loads(rpc.request("app/preferences")[1])["temp_path_enabled"]
    for info, payload, layers in jobs:
        name = info["name"]
        assert (root / name).read_bytes() == payload
        definition = bencode({"info": info, "piece layers": layers})
        v1 = sha1(bencode(info)).hexdigest() if "pieces" in info else ""
        v2 = sha256(bencode(info)).hexdigest()
        key = v2[:40]
        if action == "register":
            rpc.add(name, definition)
            wait_for(rpc, lambda rows: any(row["hash"] == key for row in rows))
            assert rpc.form("torrents/recheck", {"hashes": key})[0] == 200
        wait_for(rpc, lambda rows: any(row["hash"] == key and row["state"] == "stoppedUP" for row in rows))

        def observe():
            status, body = rpc.request("torrents/info?hashes=" + key)
            assert status == 200
            row, = json.loads(body)
            assert row["hash"] == key and row["completed"] == len(payload) and row["state"] == "stoppedUP"
            status, body = rpc.request("torrents/properties?hash=" + key)
            assert status == 200
            properties = json.loads(body)
            for entry in (row, properties):
                assert entry["infohash_v1"] == v1 and entry["infohash_v2"] == v2
                assert entry["total_size"] == len(payload)
            assert properties["piece_size"] == 16384 and properties["pieces_num"] == 2
            assert rpc.request("torrents/export?hash=" + key) == (200, definition)
            return row["added_on"], row["content_path"], row["save_path"]

        before = observe()
        assert rpc.request("torrents/pieceStates?hash=" + key) == (200, b"[2,2]")
        assert before == observe() and (root / name).read_bytes() == payload
    assert len(rpc.roster()) == 2
    print("CHUNKS_QBIT_BEP52: pure and hybrid stopped, v2 wire prefixes, exact exports and 4 pieces checked")


if __name__ == "__main__":
    main()

"""Check the two synthetic stopped jobs on an isolated qBittorrent 5.3.1 fixture.

Use the same loopback relay, temporary daemon and PYTHONPATH as piece_map_fixture.
Stage only in an empty disposable /downloads mount. Then register once, or check
an existing pair read-only. Append --multi for the aligned nested roster pair. Never use a personal daemon or a live downloads folder.
"""

from hashlib import sha1, sha256
import json
import os
from pathlib import Path
import sys

from piece_map_fixture import Qbittorrent, bencode as scalar, wait_for


def bencode(value):
    if isinstance(value, list):
        return b"l" + b"".join(map(bencode, value)) + b"e"
    if isinstance(value, dict):
        return b"d" + b"".join(bencode(k) + bencode(v) for k, v in sorted(value.items())) + b"e"
    return scalar(value)


def nested(hybrid):
    name = f"two-{int(hybrid)}"
    first = bytes([1 + int(hybrid)]) * 24777
    second = bytes([5]) * 7377
    blocks = [first[:16384], first[16384:], second]
    layer = b"".join(sha256(block).digest() for block in blocks[:2])
    root = sha256(layer).digest()
    tree = {"a.bin": {"": {"length": len(first), "pieces root": root}},
            "inner": {"b.bin": {"": {"length": len(second), "pieces root": sha256(second).digest()}}}}
    info = {"file tree": tree, "meta version": 2, "name": name, "piece length": 16384, "private": 1}
    if hybrid:
        def pad(n):
            return {"attr": "p", "length": n, "path": [".pad", str(n)]}

        info["files"] = [{"length": len(first), "path": ["a.bin"]}, pad(32768 - len(first)),
                         {"length": len(second), "path": ["inner", "b.bin"]}, pad(16384 - len(second))]
        info["pieces"] = b"".join(sha1(block.ljust(16384, b"\0")).digest() for block in blocks)
    return info, {f"{name}/a.bin": first, f"{name}/inner/b.bin": second}, {root: layer}


def fixture(hybrid):
    name = f"qbit-{int(hybrid)}.bin"
    blocks = [bytes([1 + int(hybrid)]) * 16384, bytes([3]) * 16384]
    layer = b"".join(sha256(block).digest() for block in blocks)
    root = sha256(layer).digest()
    info = {"file tree": {name: {"": {"length": 32768, "pieces root": root}}},
            "meta version": 2, "name": name, "piece length": 16384, "private": 1}
    if hybrid:
        info.update(length=32768, pieces=b"".join(sha1(block).digest() for block in blocks))
    return info, {name: b"".join(blocks)}, {root: layer}


def main():
    action, directory, *flags = sys.argv[1:]
    assert flags in ([], ["--multi"])
    multi = bool(flags)
    count = 3 if multi else 2
    assert action in ("stage", "register", "check")
    root = Path(directory)
    jobs = [(nested if multi else fixture)(hybrid) for hybrid in (False, True)]
    if action == "stage":
        assert not any(root.iterdir())
        for _, files, _ in jobs:
            for name, data in files.items():
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                with path.open("xb") as target:
                    target.write(data)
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
    for info, files, layers in jobs:
        name = info["name"]
        length = sum(map(len, files.values()))
        assert all((root / path).read_bytes() == data for path, data in files.items())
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
            assert row["hash"] == key and row["completed"] == length and row["state"] == "stoppedUP"
            status, body = rpc.request("torrents/properties?hash=" + key)
            assert status == 200
            properties = json.loads(body)
            for entry in (row, properties):
                assert entry["infohash_v1"] == v1 and entry["infohash_v2"] == v2
                assert entry["total_size"] == 16384 * count
            assert properties["piece_size"] == 16384 and properties["pieces_num"] == count
            assert rpc.request("torrents/export?hash=" + key) == (200, definition)
            assert row["size"] == length and row["content_path"] == "/downloads/" + name
            assert properties["save_path"] == row["save_path"] == "/downloads"
            assert properties["download_path"] == row["download_path"]
            status, body = rpc.request("torrents/files?hash=" + key)
            assert status == 200
            actual = [(f["index"], f["name"], f["size"], f["piece_range"], f["priority"])
                      for f in json.loads(body)]
            expected = ([(0, name + "/a.bin", 24777, [0, 1], 1),
                         (1, name + "/inner/b.bin", 7377, [2, 2], 1)] if multi else
                        [(0, name, 32768, [0, 1], 1)])
            assert actual == expected
            return row["added_on"], row["content_path"], row["save_path"]

        # 5.3.1 only accepts the native locator as a filter. An empty
        # alias result is not absence evidence for Add or reconciliation.
        for alias in (v1, v2):
            if alias:
                status, body = rpc.request("torrents/info?hashes=" + alias)
                assert status == 200 and json.loads(body) == []
        before = observe()
        status, body = rpc.request("torrents/pieceStates?hash=" + key)
        assert status == 200 and json.loads(body) == [2] * count
        assert before == observe()
        assert all((root / path).read_bytes() == data for path, data in files.items())
    assert len(rpc.roster()) == 2
    print(f"CHUNKS_QBIT_BEP52: pure and hybrid stopped, v2 wire prefixes, exact exports and {2 * count} pieces checked")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""O191 feasibility only. Requires original Linux tarball and plugin ZIP. No published ports."""
import hashlib
import json
from pathlib import Path
import secrets
import shutil
import sys
import tarfile
import tempfile
import time
from zipfile import ZipFile

from run import JDK, body_for, docker, exchange, seed_inventory, token

ARCHIVE = "1c5995ed8a25bac4bf1cea012b583af92af04c15579ab686689bca13e6cad36c"
ENGINE = "9401aaf4f89347b025d70dcb860027c01115540554870390ca3ece3fa57e3f0e"
PLUGIN = "a7aed9d88682a26bc8f5461c38555f8f402de71b539fad353737e6e35d058f54"


def exercise(container, secret, root):
    hello = body_for("session-get")
    deadline = time.monotonic() + 25
    while time.monotonic() < deadline:
        reply = exchange(container, hello)
        if reply and reply[0] == 401:
            break
        time.sleep(0.25)
    else:
        raise AssertionError("Vuze did not require a login")
    auth = token(secret)
    status, headers, _ = exchange(container, hello, auth)
    assert status == 409
    csrf, = [v.strip() for k, v in headers if k.lower() == "x-transmission-session-id"]
    for invalid in (None, token("incorrect")):
        assert exchange(container, hello, invalid, csrf)[0] == 401

    def read(method, **arguments):
        code, _, raw = exchange(container, body_for(method, **arguments), auth, csrf)
        result = json.loads(raw)
        assert code == 200 and result["tag"] == 23 and result["result"] == "success"
        return result["arguments"]

    session = read("session-get")
    assert [session[key] for key in ("az-version", "version", "rpc-version", "az-rpc-version")] == [
        "5.7.6.0", "0.6.5", 15, 5]
    assert "biglybt-version" not in session
    _, _, before, snapshot = seed_inventory(container, secret, root / "payloads", queue=True)
    fields = ["id", "hashString", "name", "status", "totalSize", "metadataPercentComplete",
              "files", "fileStats", "pieceCount", "pieceSize", "pieces", "magnetLink", "isPrivate", "addedDate"]
    rows = read("torrent-get", fields=fields)["torrents"]
    assert len(rows) == len(before) == 3
    for row in rows:
        assert row["hashString"].lower() in before and row["status"] == 0 and row["metadataPercentComplete"] == 1
        selected, = read("torrent-get", fields=fields, ids=[row["id"]])["torrents"]
        assert selected == row
        member, = row["files"]
        stats, = row["fileStats"]
        assert member["length"] == row["totalSize"] and member["index"] == 0
        assert stats["wanted"] is True and stats["bytesCompleted"] == member["bytesCompleted"]
        assert row["pieceCount"] == 2 and row["pieceSize"] == 16384 and "pieces" not in row
    assert before == snapshot()
    print("CHUNKS_VUZE login_negatives=2 stopped_v1=3 exact_selected=3 file_stats=3 piece_bitmap=absent")


def main(archive, plugin):
    assert hashlib.sha256(archive.read_bytes()).hexdigest() == ARCHIVE
    assert hashlib.sha256(plugin.read_bytes()).hexdigest() == PLUGIN
    with tempfile.TemporaryDirectory(prefix="chunks-vuze-") as stage:
        root = Path(stage)
        (root / "payloads").mkdir()
        with tarfile.open(archive, "r:bz2") as package:
            engine = package.extractfile("vuze/Azureus2.jar").read()
        assert hashlib.sha256(engine).hexdigest() == ENGINE
        (root / "Azureus2.jar").write_bytes(engine)
        shutil.copy(Path(__file__).with_name("HeadlessVuze.java"), root)
        with ZipFile(plugin) as package:
            package.extractall(root / "profile/plugins/xmwebui")
        secret = secrets.token_hex(18)
        docker("pull", JDK)
        container = docker("run", "--detach", "--rm", "--network", "none",
                           "--user", f"{root.stat().st_uid}:{root.stat().st_gid}",
                           "--mount", f"type=bind,src={root},dst=/fixture",
                           "-e", f"CHUNKS_FIXTURE_SECRET={secret}",
                           "--entrypoint", "/opt/java/openjdk/bin/java", JDK,
                           "-Djava.awt.headless=true", "-Dazureus.config.path=/fixture/profile",
                           "-Dazureus.install.path=/fixture", "-cp", "/fixture/Azureus2.jar",
                           "/fixture/HeadlessVuze.java").stdout.decode().strip()
        try:
            exercise(container, secret, root)
        finally:
            docker("stop", "--time", "3", container, check=False)


if __name__ == "__main__":
    if not __debug__ or len(sys.argv) != 3:
        raise SystemExit("Run without optimization and supply Vuze_5760_linux.tar.bz2 and xmwebui_0.6.5.zip")
    main(Path(sys.argv[1]), Path(sys.argv[2]))

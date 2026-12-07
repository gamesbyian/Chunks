#!/usr/bin/env python3
"""Check current-v1 Transmission queue semantics on three stopped synthetic jobs."""
import argparse
import base64
import json
import os
import socket
import subprocess
import tempfile
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path
from zoneinfo import ZoneInfo

from aria2_queue_witness import metainfo, wait_for


def qualify(binary, scratch, *, overnight=False, faketime=None, instant=None):
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    payload_dir = scratch / "payloads"
    payload_dir.mkdir()
    config = scratch / "config"
    config.mkdir()
    (config / "settings.json").write_text(json.dumps({
        "rpc-bind-address": "127.0.0.1",
        "bind-address-ipv4": "127.0.0.1",
        "bind-address-ipv6": "::1",
        "pex-enabled": False,
        "start-added-torrents": False,
        "download-queue-enabled": True,
        "download-queue-size": 1,
    }))
    process_env = os.environ.copy()
    if instant is not None:
        zone = ZoneInfo("America/New_York")
        tz = zone.key
        offset = int((instant - datetime.now(timezone.utc)).total_seconds())
        process_env.update(LD_PRELOAD=faketime, FAKETIME=f"{offset:+d}s", FAKETIME_DONT_FAKE_MONOTONIC="1")
    elif overnight:
        # Put the daemon near 00:30 without modifying the host time. The
        # chosen offset is within 12 hours and stays fixed for this run.
        utc = datetime.now(timezone.utc)
        offset = (30 - (utc.hour * 60 + utc.minute) + 720) % 1440 - 720
        hours, minutes = divmod(abs(offset), 60)
        zone = timezone(timedelta(minutes=offset))
        tz = f"FIX{'-' if offset >= 0 else '+'}{hours:02d}:{minutes:02d}"
    else:
        zone = ZoneInfo("Pacific/Kiritimati")
        tz = zone.key
    process = subprocess.Popen([
        binary, "-f", "-g", str(config), "-p", str(port), "-w", str(payload_dir),
        "-O", "-Y", "-M", "-C", "--no-incomplete-dir",
    ], cwd=scratch, env={**process_env, "TZ": tz},
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    session_id = None

    def call(method, args=None):
        nonlocal session_id
        data = json.dumps({"method": method, "arguments": args or {}}).encode()
        headers = {"Content-Type": "application/json"}
        if session_id is not None:
            headers["X-Transmission-Session-Id"] = session_id
        request = urllib.request.Request(f"http://127.0.0.1:{port}/transmission/rpc", data, headers)
        with opener.open(request, timeout=2) as reply:
            obj = json.load(reply)
            assert obj.get("result") == "success", (method, obj)
            return obj["arguments"]

    def ready():
        nonlocal session_id
        assert process.poll() is None, "Transmission exited during startup"
        try:
            call("session-get")
        except urllib.error.HTTPError as error:
            with error:
                assert error.code == 409
                session_id = error.headers["X-Transmission-Session-Id"]
            return False
        except urllib.error.URLError:
            return False
        return True

    fields = ["id", "hashString", "queuePosition", "status", "downloadDir", "addedDate"]

    def roster():
        rows = call("torrent-get", {"fields": fields})["torrents"]
        assert len(rows) == 3 and sorted(row["queuePosition"] for row in rows) == [0, 1, 2]
        assert all(row["status"] == 0 and Path(row["downloadDir"]) == payload_dir for row in rows), rows
        return sorted(rows, key=lambda row: row["queuePosition"])

    try:
        wait_for(ready)
        version = call("session-get")["version"]
        assert version.startswith("4.1.0-beta.2"), version
        payload = bytes(range(256)) * 128
        paths = [payload_dir / name for name in ("one.bin", "two.bin", "three.bin")]
        hashes = []
        for path in paths:
            path.write_bytes(payload)
            if instant is not None:
                # Avoid future-dated files relative to the disposable daemon clock.
                file_time = instant.timestamp() - 60
                os.utime(path, (file_time, file_time))
            torrent, key = metainfo(path.name.encode(), payload)
            added = call("torrent-add", {"metainfo": base64.b64encode(torrent).decode(),
                                         "paused": True})
            assert added["torrent-added"]["hashString"] == key
            hashes.append(key)
        wait_for(lambda: [row["status"] for row in
            call("torrent-get", {"fields": ["status"]})["torrents"]] == [0] * len(hashes))
        before = roster()
        assert [row["hashString"] for row in before] == hashes

        # Moving a selected row changes neighboring numeric positions. Bystanders
        # keep relative order, job IDs, stopped state, Place and byte content.
        call("queue-move-top", {"ids": [hashes[2]]})
        after = roster()
        assert [row["hashString"] for row in after] == [hashes[2], hashes[0], hashes[1]]
        stable = lambda row: {k: v for k, v in row.items() if k != "queuePosition"}
        assert [stable(row) for row in before] == [stable(row) for row in [after[1], after[2], after[0]]]
        assert all(path.read_bytes() == payload for path in paths)

        call("queue-move-bottom", {"ids": [hashes[2]]})
        assert roster() == before
        missing = "f" * 40
        call("queue-move-top", {"ids": [missing]})
        assert roster() == before, "An absent hash must never reorder another job"

        local = (instant or datetime.now(timezone.utc)).astimezone(zone)
        today = 1 << ((local.weekday() + 1) % 7)

        def verify_schedule(begin, end, day, expected):
            schedule = {"alt-speed-time-begin": begin, "alt-speed-time-end": end, "alt-speed-time-day": day}
            call("session-set", {"alt-speed-time-enabled": False})
            call("session-set", {**schedule, "alt-speed-enabled": not expected})
            assert call("session-get", {"fields": ["alt-speed-enabled"]})["alt-speed-enabled"] is not expected
            call("session-set", {"alt-speed-time-enabled": True})
            wait_for(lambda: call("session-get", {"fields": ["alt-speed-enabled"]})["alt-speed-enabled"] is expected)
            assert call("session-get", {"fields": list(schedule)}) == schedule

        if instant is not None:
            assert all(abs(row["addedDate"] - instant.timestamp()) < 30 for row in before)
            if local.month == 3:
                # 02:15–02:45 never occurs. A window spanning the jump stays active.
                verify_schedule(135, 165, today, False)
                verify_schedule(75, 225, today, True)
            else:
                # Both distinct UTC instants have the same repeated 01:30 wall time.
                assert local.hour == 1 and local.minute == 30
                verify_schedule(75, 105, today, True)
        elif overnight:
            assert local.hour == 0
            yesterday = 1 << (local.weekday() % 7)
            # At 00:30 the active 23:00–01:00 interval began on yesterday's date.
            verify_schedule(23 * 60, 60, yesterday, True)
            verify_schedule(23 * 60, 60, today, False)
        else:
            minute = local.hour * 60 + local.minute
            utc = local.astimezone(timezone.utc)
            utc_minute = utc.hour * 60 + utc.minute
            begin = max(0, minute - 2)
            end = (minute + 3) % 1440
            if end > begin:
                assert not begin <= utc_minute < end
            else:
                assert end <= utc_minute < begin
            verify_schedule(begin, end, today, True)
        assert roster() == before

    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
    if instant is not None:
        calendar = f"DST at {local.isoformat()}"
    else:
        calendar = "overnight start-day selection" if overnight else "daemon-local calendar time"
    print(f"Transmission {version}: exact stopped queue move, stable bystanders, absent-hash no-op, "
          f"and {calendar} passed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("daemon", type=lambda path: str(Path(path).resolve(strict=True)))
    parser.add_argument("--faketime", type=lambda path: str(Path(path).resolve(strict=True)))
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="chunks-transmission-") as scratch:
        qualify(args.daemon, Path(scratch))
    with tempfile.TemporaryDirectory(prefix="chunks-transmission-overnight-") as scratch:
        qualify(args.daemon, Path(scratch), overnight=True)
    if args.faketime:
        for month, day, hour in [(3, 8, 6), (3, 8, 7), (11, 1, 5), (11, 1, 6)]:
            instant = datetime(2026, month, day, hour, 30, tzinfo=timezone.utc)
            with tempfile.TemporaryDirectory(prefix="chunks-transmission-dst-") as scratch:
                qualify(args.daemon, Path(scratch), faketime=args.faketime, instant=instant)


if __name__ == "__main__":
    main()

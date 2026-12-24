#!/usr/bin/env python3
"""Report which XMWebUI settings the pinned disposable BiglyBT stores exactly, alone and reversibly.

A field is "exact" only when the new value reads back, no other compared setting changes with it, and
writing the first value back restores everything. Anything else is reported, never assumed supported.
"""
import json
from pathlib import Path
import sys
from time import sleep

from run import body_for, exchange, main, token

CLIENT = {
    "download-dir": lambda _: "/fixture/other",
    "speed-limit-up": lambda _: 37,
    "speed-limit-up-enabled": lambda value: not value,
    "speed-limit-down": lambda _: 41,
    "peer-limit-global": lambda value: (value or 0) + 7,
    "peer-limit-per-torrent": lambda value: (value or 0) + 7,
    "peer-port": lambda value: 51515 if value != 51515 else 51516,
    "pex-enabled": lambda value: not value,
    "dht-enabled": lambda value: not value,
    "encryption": lambda value: "preferred" if value == "required" else "required",
    "incomplete-dir": lambda _: "/fixture/incomplete",
    "incomplete-dir-enabled": lambda value: not value,
}
JOB = {
    "seedRatioLimit": lambda _: 1.5,
    "seedRatioMode": lambda _: 1,
    "seedIdleLimit": lambda _: 30,
    "uploadLimit": lambda _: 37,
    "downloadLimit": lambda _: 41,
    "speedLimitUpload": lambda _: 40960,
    "peer-limit": lambda value: (value or 0) + 3,
    "bandwidthPriority": lambda _: 1,
    "labels": lambda _: ["Fixture"],
}


def exercise(container, secret, command):
    auth = token(secret)
    status, headers, _ = exchange(container, body_for("session-get", fields=["biglybt-version"]), auth)
    assert status == 409
    csrf, = [v.strip() for k, v in headers if k.lower() == "x-transmission-session-id"]

    def rpc(method, **args):
        answer = exchange(container, body_for(method, **args), auth, csrf)
        if answer is None or answer[0] != 200:
            return None
        try:
            reply = json.loads(answer[2])
        except ValueError:
            return None
        return reply.get("arguments") if reply.get("result") == "success" else None

    def required(method, **args):
        reply = rpc(method, **args)
        assert reply is not None, f"{method} was not answered"
        return reply

    watched = sorted({*CLIENT, "speed-limit-down-enabled", "download-queue-size", "active-queue-size", "seedRatioLimit",
                      "start-added-torrents", "rename-partial-files"})
    job_fields = sorted({*JOB, "id", "hashString", "name", "downloadDir", "uploadLimited", "downloadLimited",
                         "speedLimitDownload", "status", "priorities", "wanted", "sequential"})
    job = required("torrent-get", fields=["id"])["torrents"][0]["id"]

    def client():
        return required("session-get", fields=watched)

    def rows():
        return {row["id"]: row for row in required("torrent-get", fields=job_fields)["torrents"]}

    def settle(read, expected=None):
        """Read until two answers agree, or, after a restore, until the first state is back."""
        value = read()
        for _ in range(6):
            sleep(0.25)
            last, value = value, read()
            if value == expected or (expected is None and value == last):
                break
        return value

    def probe(scope, key, change, read, write, cell):
        before = settle(read)
        old = cell(before)
        if old is None:
            print(f"CHUNKS_BIGLYBT_FIELD {scope} {key} absent")
            return
        target = change(old)
        accepted = write(key, target) is not None
        after = settle(read)
        exact = cell(after) == target
        touched = sorted(differences(before, after) - {key})
        write(key, old)
        restored = settle(read, before) == before
        print(f"CHUNKS_BIGLYBT_FIELD {scope} {key} accepted={accepted} readback={exact} "
              f"value={json.dumps(cell(after))} from={json.dumps(old)} also={json.dumps(touched)} restored={restored}", flush=True)

    def differences(before, after):
        if before.keys() == after.keys() and all(isinstance(v, dict) and "id" in v for v in before.values()):
            return {name if row == job else f"other:{name}" for row in before
                    for name in before[row].keys() | after[row].keys() if before[row].get(name) != after[row].get(name)}
        return {name for name in before.keys() | after.keys() if before.get(name) != after.get(name)}

    for key, change in CLIENT.items():
        probe("client", key, change, client, lambda k, v: rpc("session-set", **{k: v}), lambda state: state.get(key))
    for key, change in JOB.items():
        probe("job", key, change, rows, lambda k, v: rpc("torrent-set", ids=[job], **{k: v}),
              lambda state: state[job].get(key))
    print(f"CHUNKS_BIGLYBT_FIELDS client={len(CLIENT)} job={len(JOB)}")


if __name__ == "__main__":
    if not __debug__ or len(sys.argv) != 3:
        raise SystemExit("Run without optimization and supply BiglyBT.jar and xmwebui.zip")
    main(Path(sys.argv[1]), Path(sys.argv[2]), [], queue_exercise=exercise)

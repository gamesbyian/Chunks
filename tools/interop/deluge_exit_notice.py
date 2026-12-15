"""Report complete disposable supervisor exits while the interop JVM still runs.

Advisory only. The workflow owns the pipe and closes it after Gradle. Never
read test output, change the workload or replace the final lifetime check.
"""
import os
from pathlib import Path
import select
import stat
import sys

from tools.ci_deluge_lifetime import FIXTURES, MAX_TAIL, process_observation


def exit_status(path, fixture):
    # Do not treat a partial tail, unterminated line or duplicated record as
    # a unique exit. The final diagnostic still handles large crash logs.
    try:
        with open(path, "rb", opener=lambda p, flags: os.open(
                p, flags | os.O_NOFOLLOW | os.O_NONBLOCK)) as stream:
            if not stat.S_ISREG(os.fstat(stream.fileno()).st_mode):
                return None
            raw = stream.read(MAX_TAIL + 1)
    except OSError:
        return None
    if len(raw) > MAX_TAIL or not raw.endswith(b"\n"):
        return None
    observation = process_observation(raw, fixture)
    if observation["exit_state"] == "exited" and observation["exit_utc"]:
        return observation["exit_status"]
    return None


def watch(root, pipe):
    pending = set(FIXTURES)
    for _ in range(1800):  # At most the 30-minute job budget.
        if select.select([pipe], [], [], 1)[0]:
            return
        for fixture in sorted(pending):
            status = exit_status(root / f"{fixture}-process.log", fixture)
            if status is not None:
                print(f"CHUNKS_DELUGE_EARLY_EXIT: fixture={fixture} exit_status={status}",
                      flush=True)
                pending.remove(fixture)
        if not pending:
            return


if __name__ == "__main__":
    watch(Path(os.environ["RUNNER_TEMP"]) / "interop", sys.stdin)

"""Host-only, fixed corpus. Supply locally authorized test inputs. Never publish decoded bytes."""
import hashlib
import os
from pathlib import Path
import signal
import subprocess
import sys
import time
from contextlib import ExitStack

from verify import blob, require, sealed_reader

# rar-stream 6eda609663b1a70757ba207d11be92a68eaa56e6. No network fetch.
PINS = (
    "667f90aa8ddf031e8ce453c7070bc28552973c74", "5e50e7c1b466ed6d931b86523aabb6495e47f336",
    "a750f1455301defa127063deea11409c9d158820", "4b83c1fbf28b1ecae752c653fbbbb052ec9093a1",
    "e886b27d48537efc489da9c47ba097a59fdecead", "c7a439ac9154fd4ee7b3adb9a8804da00c926282",
    "4a358657b834ce8e4b980efa76849b481765b098", "b3b81c72332a144f1ced9faafebf0c6b4fd94ede",
)
SIZE = 3168649
SHA = "bc3525bd92011188b862338648f6f35be2c7e4bc027c8a2bbaf4d3bd3414a2f0"


def run(library, classes, inputs, label, mode, success=False):
    with ExitStack() as resources:
        sink = os.memfd_create("unpublished")
        resources.callback(os.close, sink)
        dest = os.open(f"/proc/self/fd/{sink}", os.O_WRONLY)
        resources.callback(os.close, dest)
        cmd = ["java", "-Xmx64m", "-cp", str(classes), "io.github.gamesbyian.chunks.LocalRarWorkerService",
               str(library), mode, str(dest), *map(str, inputs)]
        with subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                              pass_fds=(dest, *inputs)) as child:
            try:
                if label == "interrupted":
                    deadline = time.monotonic() + 15
                    while os.fstat(sink).st_size == 0 and time.monotonic() < deadline and child.poll() is None:
                        time.sleep(0.0001)
                    child.kill()
                manifest, _ = child.communicate(timeout=20)
            finally:
                if child.poll() is None:
                    child.kill()
                    child.wait()
            written = os.fstat(sink).st_size
            require(written <= SIZE, "output exceeded budget")
            if label == "interrupted":
                require(child.returncode == -signal.SIGKILL and 0 < written < SIZE and not manifest,
                        "no witnessed interruption during private staging")
            else:
                require(child.returncode == 0, "worker process failed")
                if success:
                    require(written == SIZE and hashlib.sha256(os.pread(sink, SIZE, 0)).hexdigest() == SHA,
                            "incorrect staged bytes")
                    require(manifest.count(b"\n") == 1 and manifest.startswith(f"{SIZE}:".encode()) and
                            manifest.endswith(f":{SHA}\n".encode()), "unverified output manifest")
                else:
                    require(not manifest, "unverified output accepted")
            print("CHUNKS_MULTIPART_RAR5_JNI", label, "verified" if success else "withheld")


def verify(library, classes, load):
    with ExitStack() as resources:
        fds = []
        for i, pin in enumerate(PINS):
            prefix = "store_multi" if i < 4 else "store_multi_pass1"
            data = load(f"{prefix}.part{i % 4 + 1}.rar")
            require(blob(data) == pin and data.startswith(b"Rar!\x1a\x07\x01\0"), "incorrect fixture")
            fd = sealed_reader(data)
            resources.callback(os.close, fd)
            fds.append(fd)
        parts = fds[4:]
        run(library, classes, fds[:4], "control", "absent", True)
        run(library, classes, parts, "no-password", "absent")
        run(library, classes, parts, "wrong-password", "incorrect")
        run(library, classes, parts[:2] + parts[3:], "missing-third", "fixture")
        run(library, classes, [parts[i] for i in (0, 2, 1, 3)], "reordered", "fixture")
        run(library, classes, parts, "interrupted", "fixture")
        run(library, classes, parts, "fresh-worker", "fixture", True)
        for fd, pin in zip(fds, PINS):
            require(blob(os.pread(fd, 1048577, 0)) == pin, "source changed")


if __name__ == "__main__":
    library, classes, folder = (Path(arg).resolve() for arg in sys.argv[1:])
    verify(library, classes, lambda name: (folder / name).read_bytes())

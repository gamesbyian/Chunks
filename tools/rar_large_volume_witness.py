#!/usr/bin/env python3
"""Host witness: the descriptor-only decoder on generated large, many-volume stored RARs.

Usage: rar_large_volume_witness.py FD_WITNESS_BINARY
Checks >16 MiB output, more than 32 volumes and legacy .r99 -> .s00 succession, with
missing, reordered, corrupt, short-budget and over-limit roster refusals.
"""
import fcntl
import hashlib
import os
import random
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from rar_store_volumes import rar4_volumes, rar5_volumes  # noqa: E402

F_ADD_SEALS = getattr(fcntl, "F_ADD_SEALS", 1033)


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def sealed(data):
    writer = os.memfd_create("chunks-large-roster", os.MFD_CLOEXEC | os.MFD_ALLOW_SEALING)
    try:
        view = memoryview(data)
        while view:
            view = view[os.write(writer, view):]
        fcntl.fcntl(writer, F_ADD_SEALS, 15)
        return os.open(f"/proc/self/fd/{writer}", os.O_RDONLY | os.O_CLOEXEC)
    finally:
        os.close(writer)


def run(exe, kind, volumes, budget):
    sink = os.memfd_create("chunks-large-output", os.MFD_CLOEXEC)
    writer = os.open(f"/proc/self/fd/{sink}", os.O_WRONLY | os.O_CLOEXEC)
    inputs = [sealed(v) for v in volumes]
    try:
        fds = [writer, *inputs]
        result = subprocess.run([exe, kind, str(budget), str(writer), *map(str, inputs)],
                                pass_fds=fds, capture_output=True, timeout=600)
        if result.returncode != 0:
            return None, None
        size = os.fstat(sink).st_size
        output = os.pread(sink, size, 0) if size else b""
        return result.stdout.decode("ascii"), output
    finally:
        for fd in (writer, sink, *inputs):
            os.close(fd)


def manifest(members):
    return "".join(f"{len(d)}:{n}:{hashlib.sha256(d).hexdigest()}\n" for n, d in members)


def check(exe, kind, members, volumes, label):
    total = sum(len(d) for _, d in members)
    wire, output = run(exe, kind, volumes, total)
    require(wire == manifest(members), f"{label}: manifest mismatch {wire!r}")
    require(output == b"".join(d for _, d in members), f"{label}: output mismatch")
    require(run(exe, kind, volumes, total - 1)[0] is None, f"{label}: short budget accepted")
    middle = len(volumes) // 2
    require(run(exe, kind, volumes[:middle] + volumes[middle + 1:], total)[0] is None, f"{label}: missing accepted")
    swapped = list(volumes)
    swapped[1], swapped[2] = swapped[2], swapped[1]
    require(run(exe, kind, swapped, total)[0] is None, f"{label}: reorder accepted")
    corrupt = bytearray(volumes[middle])
    corrupt[-64] ^= 1
    require(run(exe, kind, volumes[:middle] + [bytes(corrupt)] + volumes[middle + 1:], total)[0] is None,
            f"{label}: corrupt accepted")
    print(f"CHUNKS_LARGE_RAR: {label} verified {total} bytes over {len(volumes)} volumes")


def main():
    exe = sys.argv[1]
    # Non-periodic, so a swapped volume can never decode to the same bytes.
    source = random.Random(20261216)
    video = source.randbytes(40 * 1024 * 1024 + 12345)
    block = source.randbytes(1024 * 1024)
    members = [("Show S01E01.mkv", video), ("Subs/Show S01E01.en.srt", b"1\n00:00:01,000 --> 00:00:02,000\nHi\n")]
    check(exe, "generic-modern", members, rar5_volumes(members, 1024 * 1024), "rar5-41-volumes-40MiB")
    small = [("episode.mkv", block[: 600 * 1024])]
    legacy = rar4_volumes(small, 5000)
    require(len(legacy) > 101, "legacy roster must pass .r99")
    check(exe, "generic-legacy", small, legacy, f"rar4-legacy-{len(legacy)}-volumes")
    too_many = rar5_volumes(small, 2000)
    require(len(too_many) > 256, "over-limit roster")
    require(run(exe, "generic-modern", too_many, len(small[0][1]))[0] is None, "257+ volumes accepted")
    print("CHUNKS_LARGE_RAR: PASS")


if __name__ == "__main__":
    main()

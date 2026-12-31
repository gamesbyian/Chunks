#!/usr/bin/env python3
"""Host-only sealed descriptor roster experiment; no production files."""
import fcntl
import hashlib
import os
from pathlib import Path
import subprocess
import sys

ROOT = "/chunks-synthetic-unrar-no-fs"
CORPUS = {
    "legacy4": ["rar3-old.rar", "rar3-old.r00", "rar3-old.r01"],
    "modern4": ["rar3-vols.part1.rar", "rar3-vols.part2.rar", "rar3-vols.part3.rar"],
    "modern5": ["rar5-vols.part1.rar", "rar5-vols.part2.rar", "rar5-vols.part3.rar"],
}
COMPRESSED_SHA = "05abc6df769ec4637bcb82ddc1b5514d910d62502b40c1336aa15436405e2696"
MEMBER_SHA = (
    "57613b4a0d18b31472c9abe90780dcaf834f4edf48e79008f027a99710cf3632",
    "6805973b24128edda3148235c77a7f7b5a7a9be6272bc882a6e030871b2b18d1",
)


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def sealed_reader(data):
    writer = os.memfd_create("chunks-synthetic-roster", os.MFD_CLOEXEC | os.MFD_ALLOW_SEALING)
    try:
        offset = 0
        while offset < len(data):
            count = os.write(writer, data[offset:])
            require(count > 0, "short write")
            offset += count
        fcntl.fcntl(writer, getattr(fcntl, "F_ADD_SEALS", 1033), 15)
        require(fcntl.fcntl(writer, getattr(fcntl, "F_GET_SEALS", 1034)) & 15 == 15, "seal proof")
        reader = os.open(f"/proc/self/fd/{writer}", os.O_RDONLY | os.O_CLOEXEC)
        try:
            require(os.fstat(reader).st_ino == os.fstat(writer).st_ino, "reader identity")
            require(os.pread(reader, len(data), 0) == data, "staged bytes")
            return reader
        except BaseException:
            os.close(reader)
            raise
    finally:
        os.close(writer)


def run_case(exe, kind, label, payloads, budget, expected, duplicate=False):
    opened = []
    try:
        fds = []
        for data in payloads:
            if data is None:
                fds.append(-1)
            else:
                fd = sealed_reader(data)
                opened.append((fd, data))
                fds.append(fd)
        if duplicate:
            fds[1] = fds[0]
        result = subprocess.run(
            [exe, kind, str(budget), *map(str, fds)],
            pass_fds=tuple(fd for fd, _ in opened), stdout=subprocess.PIPE,
            stderr=subprocess.PIPE, timeout=20, check=False,
        )
        for fd, data in opened:
            require(os.pread(fd, len(data), 0) == data, "source descriptor bytes changed")
            require(os.fstat(fd).st_nlink == 0, "descriptor became named")
        if expected is not None:
            require(result.returncode == 0, f"{kind}/{label}: {result.returncode} {result.stderr!r}")
            require(result.stdout == expected, f"{kind}/{label}: output mismatch")
            require(b"CHUNKS_FD_ROSTER: unlisted_open_and_write_refused\n" in result.stderr,
                    "missing pre-open refusal")
            require(f"CHUNKS_FD_ROSTER: exact_volumes={len(payloads)} no_unlisted_open=true\n".encode()
                    in result.stderr, "missing exact roster proof")
        else:
            require(result.returncode == 3 and not result.stdout,
                    f"{kind}/{label}: unexpected result {result.returncode} {result.stderr!r}")
            marker = (b"CHUNKS_FD_ROSTER: admission_refused\n" if duplicate else
                      b"CHUNKS_FD_ROSTER: unlisted_open_and_write_refused\n")
            require(marker in result.stderr, f"{kind}/{label}: missing refusal evidence")
        print(f"CHUNKS_FD_ROSTER: {kind}/{label} " +
              ("verified" if expected is not None else "refused"))
    finally:
        for fd, _ in opened:
            os.close(fd)


def exercise(exe, kind, inputs, expected):
    budget = len(expected)
    changed = bytearray(inputs[1])
    changed[len(changed) // 2] ^= 0x40
    run_case(exe, kind, "positive", inputs, budget, expected)
    run_case(exe, kind, "missing_last", [*inputs[:-1], None], budget, None)
    run_case(exe, kind, "reversed", list(reversed(inputs)), budget, None)
    run_case(exe, kind, "corrupt", [inputs[0], bytes(changed), *inputs[2:]], budget, None)
    run_case(exe, kind, "duplicate_inode", inputs, budget, None, duplicate=True)
    run_case(exe, kind, "budget", inputs, budget - 1, None)
    run_case(exe, kind, "positive_after_refusals", inputs, budget, expected)


def generic_case(exe, kind, payloads, budget, expected, label, duplicate=False, readonly=False):
    opened = []
    sink = os.memfd_create("chunks-generic-output", os.MFD_CLOEXEC)
    writer = -1
    try:
        for data in payloads:
            opened.append((sealed_reader(data), data))
        writer = os.open(f"/proc/self/fd/{sink}", os.O_RDONLY if readonly else os.O_WRONLY)
        fds = [fd for fd, _ in opened]
        if duplicate:
            fds[1] = fds[0]
        result = subprocess.run(
            [exe, kind, str(budget), str(writer), *map(str, fds)],
            pass_fds=(writer, *(fd for fd, _ in opened)), capture_output=True, timeout=20,
        )
        os.close(writer)
        writer = -1
        for fd, data in opened:
            require(os.pread(fd, len(data), 0) == data, "generic input changed")
        if expected is None:
            require(result.returncode == 3 and not result.stdout, f"{label}: refused receipt {result.returncode}")
        else:
            require(result.returncode == 0, f"{label}: {result.returncode} {result.stderr!r}")
            data = os.pread(sink, budget + 1, 0)
            require(data == expected, f"{label}: staged bytes mismatch")
            require(os.fstat(sink).st_size == len(data), "exact staged EOF")
            offset = 0
            rows = result.stdout.decode("ascii").splitlines()
            require(bool(rows), "missing output manifest")
            for row in rows:
                count, name, digest = row.split(":")
                count = int(count)
                require(name and hashlib.sha256(data[offset:offset+count]).hexdigest() == digest,
                        "independent member digest")
                offset += count
            require(offset == len(data), "manifest covers entire stage")
        print(f"CHUNKS_GENERIC_RAR: {kind}/{label} " + ("verified" if expected is not None else "refused"))
    finally:
        if writer >= 0:
            os.close(writer)
        os.close(sink)
        for fd, _ in opened:
            os.close(fd)


def generic_exercise(exe, kind, inputs, expected):
    budget = len(expected)
    changed = bytearray(inputs[1])
    changed[len(changed)//2] ^= 0x40
    generic_case(exe, kind, inputs, budget + 1024, expected, "spare_budget")
    generic_case(exe, kind, inputs, budget - 1, None, "short_budget")
    generic_case(exe, kind, list(reversed(inputs)), budget, None, "reversed")
    generic_case(exe, kind, [inputs[0], bytes(changed), *inputs[2:]], budget, None, "corrupt")
    generic_case(exe, kind, inputs, budget, None, "duplicate", duplicate=True)
    generic_case(exe, kind, inputs, budget, None, "readonly_sink", readonly=True)
    generic_case(exe, kind, inputs, budget, expected, "exact_budget")

def main():
    fixture, corpus, exe = sys.argv[1:]
    require(not os.path.lexists(ROOT), "virtual root must not exist")
    # Independent expected bytes for the compressed fixture are obtained from
    # the original host witness output, then checked against the pinned digest.
    original = os.environ["CHUNKS_ORIGINAL_UNRAR_WITNESS"]
    decoded = subprocess.run([original, fixture, "1048"], check=True,
                             stdout=subprocess.PIPE, timeout=20).stdout
    require(len(decoded) == 1048 and hashlib.sha256(decoded).hexdigest() == COMPRESSED_SHA,
            "compressed fixture independent expected digest")
    compressed = [(Path(fixture) / f"Verified.part{i}.rar").read_bytes() for i in (1, 2)]
    exercise(exe, "compressed5", compressed, decoded)
    generic_exercise(exe, "generic-modern", compressed, decoded)
    members = [b"".join(f"{i:40d}\n".encode() for i in range(1, n + 1)) for n in (5000, 50)]
    require(tuple(hashlib.sha256(m).hexdigest() for m in members) == MEMBER_SHA,
            "corpus expected member digests")
    for kind, names in CORPUS.items():
        inputs = [(Path(corpus) / n).read_bytes() for n in names]
        exercise(exe, kind, inputs, b"".join(members))
        generic_exercise(exe, "generic-legacy" if kind == "legacy4" else "generic-modern", inputs, b"".join(members))
    block = b"".join(f"{i:03d}\n".encode("ascii") for i in range(512))
    for name in ("rar3-comment-psw.rar", "rar3-comment-hpsw.rar"):
        payload = [(Path(corpus) / name).read_bytes()]
        generic_case(exe, "generic-legacy", payload, 4096, None, name)
        generic_case(exe, "generic-wrong", payload, 4096, None, name)
        generic_case(exe, "generic-fixture", payload, 4096, None, name)
    for name in ("rar5-hpsw.rar", "rar5-psw.rar", "rar5-psw-blake.rar"):
        payload = [(Path(corpus) / name).read_bytes()]
        generic_case(exe, "generic-legacy", payload, 4096, None, name)
        generic_case(exe, "generic-wrong", payload, 4096, None, name)
        generic_case(exe, "generic-fixture", payload, 4095, None, name)
        generic_case(exe, "generic-fixture", payload, 4096, block * 2, name)
    require(not os.path.lexists(ROOT), "virtual root unexpectedly created")
    print("CHUNKS_FD_ROSTER: PASS host-only 4 formats 8 positives 20 refusals")


if __name__ == "__main__":
    main()

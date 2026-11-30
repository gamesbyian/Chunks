"""Pinned compressed pre-RAR5 test set and independent output oracle."""
import argparse
import hashlib
from pathlib import Path
import struct
import subprocess
import tempfile
import zlib

from rar_unrar_witness import limits


SHA256 = (
    "1ab1fbda1164ac560c908f98be13bd85fcbbd0346b2828c6156b8e70dd201236",
    "b747d1b9086c7d75614d64ce9792816c22ce9ac88d2940734802685a2b87f3dd",
    "3251d3886174e0447e641fcd28d3dfe29f9633f5baef929afa92c9eb67a20a0f",
)
OUTPUT = "058fc9769c94f23167b2406972d78d9761ec05223c67cc55c3228e6597a8d283"
LEGACY_SHA256 = (
    "68c6fdd26fe6e0dd3433ab6e0b61118d04626020d45f359b7f9e825165e2a4e8",
    "9ef08e44fe5e12d1288dd85c2037d5954e426e7d90e3ca844c857b5700853497",
    "a5b33242eefbfbd8c41fd6cdb48b1de996d14e2a7d530964f10c53e98124b5be",
)


def fifo_volume(first):
    volume = bytearray(first)
    header = 7 + struct.unpack_from("<H", volume, 12)[0]
    size = struct.unpack_from("<H", volume, header + 5)[0]
    expected_crc = struct.unpack_from("<H", volume, header)[0]
    if zlib.crc32(volume[header + 2:header + size]) & 0xffff != expected_crc:
        raise RuntimeError("unexpected fixture header integrity")
    volume[header + 15] = 3  # Unix
    struct.pack_into("<I", volume, header + 28, 0x11a4)  # FIFO + 0644.
    struct.pack_into("<H", volume, header, zlib.crc32(volume[header + 2:header + size]) & 0xffff)
    return volume


def legacy_volume(source):
    volume = bytearray(source)
    crc, block_type, flags, size = struct.unpack_from("<HBHH", volume, 7)
    if block_type != 0x73 or flags & 0x11 != 0x11 or crc != zlib.crc32(volume[9:7 + size]) & 0xffff:
        raise RuntimeError("unexpected modern RAR4 volume header")
    struct.pack_into("<H", volume, 10, flags & ~0x10)
    struct.pack_into("<H", volume, 7, zlib.crc32(volume[9:7 + size]) & 0xffff)
    return volume


def main(fixtures, mixed_path, program):
    names = tuple(f"test-documents.part{part}.rar" for part in (1, 2, 3))
    exact = [(fixtures / name).read_bytes() for name in names]
    if tuple(map(len, exact)) != (30720, 30720, 6886) or tuple(
            hashlib.sha256(item).hexdigest() for item in exact) != SHA256:
        raise RuntimeError("unexpected compressed RAR4 fixture identity")
    for source in exact:
        header = 7 + struct.unpack_from("<H", source, 12)[0]
        if source[:7] != b"Rar!\x1a\x07\0" or source[header + 2] != 0x74 or source[header + 25] != 0x33:
            raise RuntimeError("fixture does not use the intended pre-RAR5 compression method")
    legacy = [legacy_volume(source) for source in exact]
    if tuple(hashlib.sha256(item).hexdigest() for item in legacy) != LEGACY_SHA256:
        raise RuntimeError("unexpected derived legacy fixture identity")
    mixed = mixed_path.read_bytes()
    oracle = Path("experiments/unrar-app-probe/compressed4.expected.txt").read_bytes()
    exercise(program, names, exact, mixed, oracle, "compressed4", "CHUNKS_UNRAR_COMPRESSED4_HOST")
    exercise(program, ("test-documents.rar", "test-documents.r00", "test-documents.r01"),
             legacy, mixed, oracle, "compressed4-legacy", "CHUNKS_UNRAR_COMPRESSED4_LEGACY_HOST")


def exercise(program, names, exact, mixed, oracle, kind, marker):
    first, middle, last = exact
    corrupt = bytearray(middle)
    corrupt[len(corrupt) // 2] ^= 0x40
    for label, volumes, budget in (
        ("positive", exact, 115328),
        ("missing_last", (first, middle, None), 115328),
        ("reversed", (first, last, middle), 115328),
        ("mixed", (first, mixed, last), 115328),
        ("corrupt", (first, corrupt, last), 115328),
        ("special", (fifo_volume(first), middle, last), 115328),
        ("budget", exact, 115327),
        ("repeat", exact, 115328),
    ):
        with tempfile.TemporaryDirectory(prefix="chunks-compressed4-") as directory:
            root = Path(directory)
            sources = {name: data for name, data in zip(names, volumes) if data is not None}
            for name, volume in sources.items():
                (root / name).write_bytes(volume)
            result = subprocess.run(
                [str(program.resolve()), str(root), str(budget), kind, "--manifest"],
                cwd=root, capture_output=True, preexec_fn=limits, timeout=20,
            )
            if {item.name: item.read_bytes() for item in root.iterdir()} != sources:
                raise RuntimeError(f"compressed RAR4 changed sources: {label}")
        if label in ("positive", "repeat"):
            if result.returncode or len(result.stdout) != 115328 or result.stderr != oracle or \
                    hashlib.sha256(result.stdout).hexdigest() != OUTPUT:
                raise RuntimeError(f"compressed RAR4 output disagreed with oracle: {label}")
            print(f"{marker}: {label} bytes=115328 sha256={OUTPUT}", flush=True)
        elif result.returncode != 3 or result.stdout or result.stderr:
            raise RuntimeError(f"compressed RAR4 did not cleanly refuse: {label}")
        else:
            print(f"{marker}: {label}=refused source_bytes=verified", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("fixtures", type=Path)
    parser.add_argument("mixed_volume", type=Path)
    parser.add_argument("program", type=Path)
    args = parser.parse_args()
    main(args.fixtures, args.mixed_volume, args.program)

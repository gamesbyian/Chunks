"""Pinned compressed pre-RAR5 test set and independent output oracle."""
import argparse
import hashlib
from pathlib import Path
import struct
import subprocess
import tempfile

from rar_unrar_witness import limits


SHA256 = (
    "1ab1fbda1164ac560c908f98be13bd85fcbbd0346b2828c6156b8e70dd201236",
    "b747d1b9086c7d75614d64ce9792816c22ce9ac88d2940734802685a2b87f3dd",
    "3251d3886174e0447e641fcd28d3dfe29f9633f5baef929afa92c9eb67a20a0f",
)
OUTPUT = "058fc9769c94f23167b2406972d78d9761ec05223c67cc55c3228e6597a8d283"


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
    first, middle, last = exact
    corrupt = bytearray(middle)
    corrupt[len(corrupt) // 2] ^= 0x40
    mixed = mixed_path.read_bytes()
    oracle = Path("experiments/unrar-app-probe/compressed4.expected.txt").read_bytes()
    for label, volumes, budget in (
        ("positive", exact, 115328),
        ("missing_last", (first, middle, None), 115328),
        ("reversed", (first, last, middle), 115328),
        ("mixed", (first, mixed, last), 115328),
        ("corrupt", (first, corrupt, last), 115328),
        ("budget", exact, 115327),
        ("repeat", exact, 115328),
    ):
        with tempfile.TemporaryDirectory(prefix="chunks-compressed4-") as directory:
            root = Path(directory)
            sources = {name: data for name, data in zip(names, volumes) if data is not None}
            for name, volume in sources.items():
                (root / name).write_bytes(volume)
            result = subprocess.run(
                [str(program.resolve()), str(root), str(budget), "compressed4", "--manifest"],
                cwd=root, capture_output=True, preexec_fn=limits, timeout=20,
            )
            if {item.name: item.read_bytes() for item in root.iterdir()} != sources:
                raise RuntimeError(f"compressed RAR4 changed sources: {label}")
        if label in ("positive", "repeat"):
            if result.returncode or len(result.stdout) != 115328 or result.stderr != oracle or \
                    hashlib.sha256(result.stdout).hexdigest() != OUTPUT:
                raise RuntimeError(f"compressed RAR4 output disagreed with oracle: {label}")
            print(f"CHUNKS_UNRAR_COMPRESSED4_HOST: {label} bytes=115328 sha256={OUTPUT}", flush=True)
        elif result.returncode != 3 or result.stdout or result.stderr:
            raise RuntimeError(f"compressed RAR4 did not cleanly refuse: {label}")
        else:
            print(f"CHUNKS_UNRAR_COMPRESSED4_HOST: {label}=refused source_bytes=verified", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("fixtures", type=Path)
    parser.add_argument("mixed_volume", type=Path)
    parser.add_argument("program", type=Path)
    args = parser.parse_args()
    main(args.fixtures, args.mixed_volume, args.program)

"""Read the PNG signature and IHDR dimensions needed by screenshot inventories."""
import struct


def png_dimensions(path):
    with path.open("rb", buffering=0) as image:
        header = image.read(24)
    if len(header) < 24 or header[:8] != b"\x89PNG\r\n\x1a\n" or header[12:16] != b"IHDR":
        raise ValueError("Invalid PNG header")
    return struct.unpack(">II", header[16:24])

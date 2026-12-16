#!/usr/bin/env python3
"""Generate deterministic stored (uncompressed) multi-volume RAR4/RAR5 test archives.

Original Chunks test tooling written from the public RAR technical notes; it embeds
no third-party archive bytes. Output exercises volume transitions, per-volume packed
CRCs and large members without a proprietary archiver.
"""
import struct
import zlib


def _vint(value):
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def _rar5_block(kind, flags, fields, data_size=None):
    body = _vint(kind) + _vint(flags | (0x0002 if data_size is not None else 0))
    if data_size is not None:
        body += _vint(data_size)
    body += fields
    sized = _vint(len(body)) + body
    return struct.pack("<I", zlib.crc32(sized) & 0xFFFFFFFF) + sized


def _split(members, part_bytes):
    """Yield per-volume lists of (name, total, offset, chunk, last)."""
    volumes, current, room = [], [], part_bytes
    for index, (name, data) in enumerate(members):
        offset = 0
        while True:
            take = min(room, len(data) - offset)
            last = offset + take == len(data)
            current.append((name, data, offset, take, last))
            offset += take
            room -= take
            if room == 0 and not (last and index == len(members) - 1):
                volumes.append(current)
                current, room = [], part_bytes
            if last:
                break
    volumes.append(current)
    return volumes


def rar5_volumes(members, part_bytes):
    """members: list of (ascii name, bytes). Returns list of volume byte strings (.partN.rar)."""
    signature = b"Rar!\x1a\x07\x01\x00"
    plan = _split(members, part_bytes)
    out = []
    for number, parts in enumerate(plan):
        multi = len(plan) > 1
        arc_flags = (0x0001 if multi else 0) | (0x0002 if number else 0)
        main = _vint(arc_flags) + (_vint(number) if number else b"")
        volume = bytearray(signature + _rar5_block(1, 0, main))
        for name, data, offset, take, last in parts:
            chunk = data[offset:offset + take]
            crc = zlib.crc32(data if last else chunk) & 0xFFFFFFFF
            block_flags = (0x0008 if offset else 0) | (0x0010 if not last else 0)
            encoded = name.encode("ascii")
            fields = (_vint(0x0004) + _vint(len(data)) + _vint(0x20) + struct.pack("<I", crc) +
                      _vint(0) + _vint(0) + _vint(len(encoded)) + encoded)
            volume += _rar5_block(2, block_flags, fields, len(chunk)) + chunk
        volume += _rar5_block(5, 0, _vint(0x0001 if number < len(plan) - 1 else 0))
        out.append(bytes(volume))
    return out


def _rar4_header(kind, flags, fields):
    body = struct.pack("<BHH", kind, flags, 7 + len(fields)) + fields
    return struct.pack("<H", zlib.crc32(body) & 0xFFFF) + body


def rar4_volumes(members, part_bytes):
    """Legacy numbering (.rar, .r00 ... .r99, .s00 ...). Returns list of volume byte strings."""
    plan = _split(members, part_bytes)
    out = []
    for number, parts in enumerate(plan):
        multi = len(plan) > 1
        main_flags = (0x0001 if multi else 0) | (0x0100 if multi and number == 0 else 0)
        volume = bytearray(b"Rar!\x1a\x07\x00" + _rar4_header(0x73, main_flags, b"\0" * 6))
        for name, data, offset, take, last in parts:
            chunk = data[offset:offset + take]
            crc = zlib.crc32(data if last else chunk) & 0xFFFFFFFF
            flags = 0x8000 | (0x0001 if offset else 0) | (0x0002 if not last else 0)
            encoded = name.encode("ascii")
            large = len(data) > 0xFFFFFFFF
            if large:
                flags |= 0x0100
            fields = struct.pack("<IIBIIBBHI", len(chunk) & 0xFFFFFFFF, len(data) & 0xFFFFFFFF, 2, crc,
                                 0x00210000, 29, 0x30, len(encoded), 0x20)
            if large:
                fields += struct.pack("<II", len(chunk) >> 32, len(data) >> 32)
            volume += _rar4_header(0x74, flags, fields + encoded) + chunk
        volume += _rar4_header(0x7B, 0x0001 if number < len(plan) - 1 else 0, b"")
        out.append(bytes(volume))
    return out


def legacy_name(stem, index):
    if index == 0:
        return stem + ".rar"
    number = index - 1
    return "%s.%s%02d" % (stem, chr(ord("r") + number // 100), number % 100)

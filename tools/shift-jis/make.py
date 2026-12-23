#!/usr/bin/env python3
"""Write src/cp932.bin, the two-byte half of Shift_JIS as Windows and Android read it.

188 big-endian UTF-16 units for each lead byte 81-9F, E0-EF and FA-FC, in the order of the trail
bytes 40-7E and 80-FC. Zero marks a pair without a character.
"""
from pathlib import Path

LEADS = [*range(0x81, 0xA0), *range(0xE0, 0xF0), *range(0xFA, 0xFD)]
TRAILS = [*range(0x40, 0x7F), *range(0x80, 0xFD)]


def unit(lead, trail):
    try:
        text = bytes([lead, trail]).decode("cp932")
    except UnicodeDecodeError:
        return 0
    return ord(text) if len(text) == 1 else 0


table = b"".join(unit(lead, trail).to_bytes(2, "big") for lead in LEADS for trail in TRAILS)
Path(__file__).resolve().parents[2].joinpath("src/cp932.bin").write_bytes(table)
print(f"{len(table)} bytes, {sum(table[i:i + 2] != bytes(2) for i in range(0, len(table), 2))} characters")

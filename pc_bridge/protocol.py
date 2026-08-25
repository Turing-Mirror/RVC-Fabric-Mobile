from __future__ import annotations

import struct

MAGIC = b"RVCM"
VERSION = 1

PKT_AUDIO_IN = 0
PKT_AUDIO_OUT = 1
PKT_PING = 2
PKT_PONG = 3

HEADER = struct.Struct("!4sBBIIq")
HEADER_SIZE = HEADER.size


def pack_packet(pkt_type: int, seq: int, session: int, ts_ms: int, payload: bytes) -> bytes:
    return HEADER.pack(MAGIC, VERSION, pkt_type, seq, session, ts_ms) + payload


def unpack_packet(data: bytes):
    if len(data) < HEADER_SIZE:
        return None
    magic, ver, pkt_type, seq, session, ts_ms = HEADER.unpack_from(data, 0)
    if magic != MAGIC or ver != VERSION:
        return None
    return pkt_type, seq, session, ts_ms, data[HEADER_SIZE:]

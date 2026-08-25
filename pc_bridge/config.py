from __future__ import annotations

import secrets

CONTROL_PORT = 8787
DATA_PORT = 8788
SAMPLE_RATE = 48000
CHANNELS = 1
FRAME_MS = 20
BLOCK_MS = 120
RING_SECONDS = 1.0

SAMPLES_PER_FRAME = SAMPLE_RATE * FRAME_MS // 1000
SAMPLES_PER_BLOCK = SAMPLE_RATE * BLOCK_MS // 1000


def generate_token() -> str:
    return secrets.token_hex(4).upper()


def ring_capacity() -> int:
    return int(SAMPLE_RATE * RING_SECONDS)

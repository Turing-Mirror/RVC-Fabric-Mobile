from __future__ import annotations

import numpy as np


class DelayLinePitchShifter:
    def __init__(self, sample_rate: int, window_ms: float = 80.0):
        self.sr = sample_rate
        self.span = int(sample_rate * window_ms / 1000)
        self.size = self.span * 2
        self.buf = np.zeros(self.size, dtype=np.float32)
        self.write = 0
        self.d1 = self.span * 0.75
        self.d2 = self.span * 0.25

    def reset(self) -> None:
        self.buf[:] = 0.0
        self.write = 0
        self.d1 = self.span * 0.75
        self.d2 = self.span * 0.25

    def _read(self, d: float) -> tuple[float, float]:
        p = (self.write - d) % self.size
        i0 = int(p)
        frac = p - i0
        s = self.buf[i0] * (1.0 - frac) + self.buf[(i0 + 1) % self.size] * frac
        w = 1.0 - abs(d - self.span / 2.0) / (self.span / 2.0)
        return s, w

    def process(self, x: np.ndarray, semitones: float) -> np.ndarray:
        ratio = 2.0 ** (semitones / 12.0)
        rate = 1.0 - ratio
        n = len(x)
        out = np.empty(n, dtype=np.float32)
        for i in range(n):
            self.buf[self.write] = x[i]
            self.d1 += rate
            if self.d1 >= self.span:
                self.d1 -= self.span
            elif self.d1 < 0.0:
                self.d1 += self.span
            self.d2 = (self.d1 + self.span / 2.0) % self.span
            s1, w1 = self._read(self.d1)
            s2, w2 = self._read(self.d2)
            denom = w1 + w2
            out[i] = (s1 * w1 + s2 * w2) / denom if denom > 1e-6 else 0.0
            self.write = (self.write + 1) % self.size
        return out


class DspVoiceEngine:
    VOICES = {
        "passthrough": {"name": "原声", "semitones": 0.0},
        "female": {"name": "女声", "semitones": 4.5},
        "male": {"name": "男声", "semitones": -4.5},
        "loli": {"name": "萝莉", "semitones": 7.0},
        "robot": {"name": "机械音", "semitones": -1.0},
    }

    def __init__(self, sample_rate: int):
        self.sr = sample_rate
        self.shifter = DelayLinePitchShifter(sample_rate)
        self.voice_id = "passthrough"
        self.ring_phase = 0.0

    def set_voice(self, voice_id: str) -> bool:
        if voice_id not in self.VOICES:
            return False
        self.voice_id = voice_id
        self.shifter.reset()
        self.ring_phase = 0.0
        return True

    def voices_payload(self) -> list[dict]:
        return [{"id": k, "name": v["name"]} for k, v in sorted(self.VOICES.items())]

    def process(self, block: np.ndarray) -> np.ndarray:
        voice = self.VOICES[self.voice_id]
        rms = float(np.sqrt(np.mean(block * block))) if len(block) else 0.0
        if rms < 1e-4:
            return np.zeros_like(block)
        y = block.astype(np.float32, copy=True)
        semitones = voice["semitones"]
        if abs(semitones) > 1e-3:
            y = self.shifter.process(y, semitones)
        if self.voice_id == "robot":
            ph = self.ring_phase + 2 * np.pi * 70.0 * np.arange(1, len(y) + 1) / self.sr
            self.ring_phase = float(ph[-1] % (2 * np.pi))
            y = y * np.sin(ph).astype(np.float32)
        peak = float(np.max(np.abs(y))) if len(y) else 0.0
        if peak > 0.99:
            y *= 0.99 / peak
        return y

from __future__ import annotations
import shutil
import subprocess
import threading
from pathlib import Path
import numpy as np


MAX_AUDIO_SECONDS = 600


def decode(path, sr, root, max_seconds=MAX_AUDIO_SECONDS):
    ffmpeg = root / "ffmpeg.exe"
    if not ffmpeg.is_file():
        ffmpeg = Path(shutil.which("ffmpeg") or "")
    if not ffmpeg.is_file():
        raise RuntimeError("audio_tools_missing")
    result = subprocess.run([str(ffmpeg), "-nostdin", "-v", "error", "-i", str(path),
                             "-t", str(max_seconds + 1), "-f", "f32le",
                             "-ac", "1", "-ar", str(sr), "pipe:1"], capture_output=True,
                            check=True, timeout=180)
    pcm = np.frombuffer(result.stdout, dtype="<f4")
    if len(pcm) > sr * max_seconds:
        raise ValueError("audio_too_long")
    if not len(pcm):
        raise ValueError("empty_audio")
    return np.nan_to_num(pcm, nan=0.0, posinf=0.0, neginf=0.0)


class Mixer:
    def __init__(self):
        self.lock = threading.Lock()
        self.tracks = {}
        self.gain = 1.0

    def play(self, key, samples, gain=1.0, loop=False):
        if not len(samples):
            raise ValueError("empty_clip")
        with self.lock:
            if len(self.tracks) >= 16 and key not in self.tracks:
                raise ValueError("too_many_clips")
            self.tracks[key] = {"pcm": samples, "pos": 0, "gain": gain,
                                "loop": loop, "paused": False}

    def control(self, key, action, value=None):
        with self.lock:
            if action == "stop_all":
                self.tracks.clear()
                return
            t = self.tracks[key]
            if action == "stop":
                del self.tracks[key]
            elif action == "pause":
                t["paused"] = bool(value)
            elif action == "loop":
                t["loop"] = bool(value)
            elif action == "gain":
                t["gain"] = max(0.0, min(2.0, float(value)))
            elif action == "seek":
                t["pos"] = max(0, min(len(t["pcm"]), int(value)))
            else:
                raise ValueError("unknown_clip_action")

    def mix(self, mic):
        out = mic.copy()
        with self.lock:
            done = []
            for key, t in self.tracks.items():
                if t["paused"]:
                    continue
                offset = 0
                while offset < len(out):
                    count = min(len(out)-offset, len(t["pcm"])-t["pos"])
                    if count:
                        out[offset:offset+count] += t["pcm"][t["pos"]:t["pos"]+count] * t["gain"]
                    t["pos"] += count
                    offset += count
                    if t["pos"] == len(t["pcm"]):
                        if t["loop"]:
                            t["pos"] = 0
                        else:
                            done.append(key)
                            break
            for key in done:
                del self.tracks[key]
            return np.clip(out * self.gain, -1, 1)

    def status(self):
        with self.lock:
            return [{k: t[k] for k in ("pos", "gain", "loop", "paused")} | {"id": key}
                    for key, t in self.tracks.items()]

from __future__ import annotations

import argparse
import asyncio
import contextlib
import socket
import sys
import threading
import time
from pathlib import Path

import numpy as np
import websockets

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from pc_bridge import config  # noqa: E402
from pc_bridge.protocol import (  # noqa: E402
    PKT_AUDIO_IN,
    PKT_AUDIO_OUT,
    PKT_PING,
    PKT_PONG,
    unpack_packet,
    pack_packet,
)


def make_tone(seconds: float, sr: int) -> np.ndarray:
    t = np.arange(int(sr * seconds)) / sr
    sweep = np.sin(2 * np.pi * (300 + 200 * t / max(t[-1], 1e-9)) * t)
    env = np.minimum(1.0, np.minimum(t / 0.05, (t[-1] - t) / 0.05))
    return (sweep * env * 0.5).astype(np.float32)


def load_wav(path: str, sr: int) -> np.ndarray:
    import soundfile as sf

    data, file_sr = sf.read(path, dtype="float32", always_2d=True)
    mono = data.mean(axis=1)
    if file_sr != sr:
        pos = np.linspace(0, len(mono) - 1, int(len(mono) * sr / file_sr))
        mono = np.interp(pos, np.arange(len(mono)), mono).astype(np.float32)
    peak = float(np.max(np.abs(mono))) or 1.0
    return (mono / peak * 0.5).astype(np.float32)


def write_wav(path, x: np.ndarray, sr: int) -> None:
    """写一份单声道 16bit wav。

    用标准库的 wave，不用 soundfile。自检跑到最后一步才因为「没装
    soundfile」抛一个 ModuleNotFoundError，是把一次几分钟的链路验证白费掉
    —— 而这一步做的事只是把一段单声道 PCM 落盘，标准库本来就会。
    soundfile 现在只有 --wav 那条可选路径（读任意格式的输入）才需要。
    """
    import wave

    pcm = np.clip(x, -1.0, 1.0)
    pcm = (pcm * 32767.0).astype("<i2")
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(pcm.tobytes())


def dominant_freq(x: np.ndarray, sr: int) -> float:
    seg = x[-sr:]
    spec = np.abs(np.fft.rfft(seg * np.hanning(len(seg))))
    freqs = np.fft.rfftfreq(len(seg), 1.0 / sr)
    return float(freqs[int(np.argmax(spec))])


class SimPhone:
    def __init__(self, host: str, token: str, voice: str, duration: float):
        self.host = host
        self.token = token
        self.voice = voice
        self.duration = duration
        self.udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.udp.bind(("127.0.0.1", 0))
        self.udp.settimeout(0.05)
        self.server = (host, config.DATA_PORT)
        self.session = -1
        self.out_frames: list[np.ndarray] = []
        self.sent = 0
        self.recv_seq: list[int] = []
        self.running = True

    def udp_loop(self) -> None:
        while self.running:
            try:
                data, _ = self.udp.recvfrom(65536)
            except socket.timeout:
                continue
            pkt = unpack_packet(data)
            if not pkt:
                continue
            pkt_type, seq, session, ts_ms, payload = pkt
            if pkt_type == PKT_AUDIO_OUT and session == self.session:
                self.out_frames.append(np.frombuffer(payload, dtype=np.int16))
                self.recv_seq.append(seq)
            elif pkt_type == PKT_PONG:
                pass

    async def run(self) -> dict:
        uri = f"ws://{self.host}:{config.CONTROL_PORT}"
        async with websockets.connect(uri) as ws:
            await ws.send(
                '{"type":"hello","token":"%s","device_name":"Simulator","app_version":"0.1.0"}'
                % self.token
            )
            welcome = await asyncio.wait_for(ws.recv(), timeout=5)
            w = __import__("json").loads(welcome)
            assert w["type"] == "welcome", welcome
            self.session = w["session"]
            await ws.send('{"type":"set_voice","voice":"%s"}' % self.voice)
            await ws.send(
                __import__("json").dumps({"type": "udp_bind", "port": self.udp.getsockname()[1]})
            )
            await ws.send('{"type":"start"}')

            threading.Thread(target=self.udp_loop, daemon=True).start()
            await ws.send(
                __import__("json").dumps({"type": "ping", "t": time.monotonic()})
            )

            samples = make_tone(self.duration + 0.5, config.SAMPLE_RATE)
            frame = config.SAMPLES_PER_FRAME
            total = len(samples) // frame
            seq = 0
            send_start = time.monotonic()
            for k in range(total):
                if not self.running:
                    break
                target = send_start + k * config.FRAME_MS / 1000.0
                delay = target - time.monotonic()
                if delay > 0:
                    await asyncio.sleep(delay)
                chunk = samples[k * frame : (k + 1) * frame]
                payload = (chunk * 32767.0).astype(np.int16).tobytes()
                pkt = pack_packet(PKT_AUDIO_IN, seq, self.session, 0, payload)
                self.udp.sendto(pkt, self.server)
                seq += 1
                self.sent += 1
            tail = time.monotonic() - send_start
            await asyncio.sleep(max(0.3, self.duration + 0.8 - tail))
            await ws.send('{"type":"stop"}')
            self.running = False

        audio_out = (
            np.concatenate(self.out_frames).astype(np.float32) / 32768.0
            if self.out_frames
            else np.zeros(0, dtype=np.float32)
        )
        loss = max(0.0, 1.0 - len(self.recv_seq) / max(1, self.sent))
        return {
            "frames_in": self.sent,
            "frames_out": len(self.out_frames),
            "loss_pct": round(loss * 100, 2),
            "audio_out": audio_out,
        }

async def main_async(argv=None) -> int:
    p = argparse.ArgumentParser(description="模拟手机客户端，用于链路验证")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--token", required=True)
    p.add_argument("--voice", default="loli")
    p.add_argument("--duration", type=float, default=4.0)
    p.add_argument("--out", default=str(Path(__file__).parent / "out" / "converted.wav"))
    a = p.parse_args(argv)

    sim = SimPhone(a.host, a.token, a.voice, a.duration)
    result = await sim.run()

    out_path = Path(a.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    audio = result["audio_out"]
    if len(audio) > config.SAMPLE_RATE:
        write_wav(out_path, audio, config.SAMPLE_RATE)

        src = make_tone(a.duration + 0.5, config.SAMPLE_RATE)
        f_in = dominant_freq(src, config.SAMPLE_RATE)
        f_out = dominant_freq(audio, config.SAMPLE_RATE)
        ratio = f_out / max(f_in, 1e-9)
        semis = 12 * np.log2(max(ratio, 1e-9))
        print(f"输出文件：{out_path}")
        print(f"输入主频 {f_in:.1f} Hz → 输出主频 {f_out:.1f} Hz（{semis:+.2f} 半音）")
    print(f"发送帧 {result['frames_in']}，接收帧 {result['frames_out']}，丢帧率 {result['loss_pct']}%")
    ok = result["loss_pct"] < 5.0 and len(audio) > config.SAMPLE_RATE
    print("链路验证：" + ("通过" if ok else "未通过"))
    return 0 if ok else 1


def main(argv=None) -> int:
    try:
        return asyncio.run(main_async(argv))
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main())

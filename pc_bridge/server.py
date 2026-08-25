from __future__ import annotations

import argparse
import asyncio
import contextlib
import secrets
import socket
import sys
import threading
import time
from collections import deque

import numpy as np
import websockets

from . import __version__, config, protocol
from .engine_dsp import DspVoiceEngine


def local_ip() -> str:
    """默认出口那张网卡的地址。"""
    with contextlib.closing(socket.socket(socket.AF_INET, socket.SOCK_DGRAM)) as s:
        s.connect(("223.5.5.5", 80))
        return s.getsockname()[0]


# 家用/办公局域网真正会用到的三段。手机要连的一定是其中之一。
_PRIVATE_PREFIXES = ("192.168.", "10.")


def _is_lan(ip: str) -> bool:
    if ip.startswith(_PRIVATE_PREFIXES):
        return True
    # 172.16.0.0/12
    if ip.startswith("172."):
        try:
            second = int(ip.split(".")[1])
        except (IndexError, ValueError):
            return False
        return 16 <= second <= 31
    return False


def lan_addresses() -> list[str]:
    """本机所有可能被手机连上的 IPv4 地址，按「像局域网」排在前面。

    只报一个地址是不够的。`local_ip()` 拿的是「默认路由那张网卡」，装了
    VPN、Docker、虚拟机、或者用 USB 网络共享的机器上，那张网卡往往不是手机
    能连到的那张 —— 实测在一台开着代理的 Mac 上它给出的是 198.18.0.1，
    属于 benchmark 专用段，手机怎么填都连不上。而用户唯一的线索就是这行字。

    所以把候选全列出来，局域网段的排前面，让用户自己认哪个是他家的网段；
    默认出口那个单独标一下，作为「先试这个」的提示。
    """
    found: list[str] = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip not in found and not ip.startswith("127."):
                found.append(ip)
    except socket.gaierror:
        pass
    try:
        ip = local_ip()
        if ip not in found:
            found.append(ip)
    except OSError:
        pass
    found.sort(key=lambda x: (not _is_lan(x), x))
    return found


class AudioRing:
    def __init__(self, capacity: int):
        self.buf = np.zeros(capacity, dtype=np.float32)
        self.cap = capacity
        self.w = 0
        self.r = 0
        self.lock = threading.Lock()

    def write(self, data: np.ndarray) -> int:
        n = len(data)
        dropped = 0
        with self.lock:
            avail = (self.w - self.r) % self.cap
            free = self.cap - 1 - avail
            if n > free:
                drop = n - free
                dropped = drop
                self.r = (self.r + drop) % self.cap
            end = (self.w + n) % self.cap
            if end >= self.w:
                self.buf[self.w:end] = data[: end - self.w]
            else:
                self.buf[self.w :] = data[: self.cap - self.w]
                self.buf[:end] = data[self.cap - self.w :]
            self.w = end
        return dropped

    def read(self, n: int) -> np.ndarray | None:
        with self.lock:
            avail = (self.w - self.r) % self.cap
            if avail < n:
                return None
            out = np.empty(n, dtype=np.float32)
            end = (self.r + n) % self.cap
            if end >= self.r:
                out[:] = self.buf[self.r : end]
            else:
                out[: self.cap - self.r] = self.buf[self.r :]
                out[self.cap - self.r :] = self.buf[:end]
            self.r = end
            return out

    def clear(self) -> None:
        with self.lock:
            self.w = 0
            self.r = 0

    def available(self) -> int:
        with self.lock:
            return (self.w - self.r) % self.cap


class BridgeServer:
    def __init__(self, args):
        self.control_port = args.control_port
        self.data_port = args.data_port
        self.block_samples = config.SAMPLE_RATE * args.block_ms // 1000
        self.block_ms = args.block_ms
        self.token = (args.token or config.generate_token()).upper()
        self.session = secrets.randbits(31)
        self.engine = DspVoiceEngine(config.SAMPLE_RATE)
        self.state = "idle"
        self.ring = AudioRing(config.ring_capacity())
        self.out_queue: deque[tuple[int, bytes]] = deque(maxlen=64)
        self.udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.udp.bind(("0.0.0.0", self.data_port))
        self.udp.settimeout(0.05)
        self.udp_peer: tuple[str, int] | None = None
        self.in_seq = -1
        self.out_seq = 0
        self.received = 0
        self.drops = 0
        self.underruns = 0
        self.proc_ms_ema = 0.0
        self.running = True
        self.loop: asyncio.AbstractEventLoop | None = None
        self.clients: set = set()

    def status_payload(self) -> dict:
        ring_ms = self.ring.available() * 1000.0 / config.SAMPLE_RATE
        return {
            "type": "status",
            "state": self.state,
            "ring_ms": round(ring_ms, 1),
            "proc_ms": round(self.proc_ms_ema, 2),
            "underruns": self.underruns,
            "drops": self.drops,
            "received": self.received,
        }

    def udp_thread(self) -> None:
        while self.running:
            try:
                data, addr = self.udp.recvfrom(65536)
            except socket.timeout:
                continue
            except OSError:
                break
            pkt = _unpack_safe(data)
            if pkt is None:
                continue
            pkt_type, seq, session, ts_ms, payload = pkt
            if session != self.session:
                continue
            if pkt_type == protocol.PKT_AUDIO_IN:
                if self.udp_peer is None:
                    self.udp_peer = addr
                elif addr != self.udp_peer:
                    continue
                if seq < 0 or (self.in_seq >= 0 and seq > self.in_seq):
                    gap = seq - self.in_seq - 1 if self.in_seq >= 0 else 0
                    self.drops += gap
                    self.in_seq = seq
                pcm = np.frombuffer(payload, dtype=np.int16).astype(np.float32) / 32768.0
                self.ring.write(pcm)
                self.received += 1
            elif pkt_type == protocol.PKT_PING:
                resp = _pack_safe(protocol.PKT_PONG, 0, self.session, ts_ms, b"")
                if resp:
                    self.udp.sendto(resp, addr)

    def processing_thread(self) -> None:
        next_t = time.monotonic()
        while self.running:
            next_t += self.block_ms / 1000.0
            now = time.monotonic()
            delay = next_t - now
            if delay > 0:
                time.sleep(delay)
            else:
                next_t = now
            if self.state != "running":
                self.ring.clear()
                time.sleep(0.02)
                continue
            block = self.ring.read(self.block_samples)
            if block is None:
                self.underruns += 1
                block = np.zeros(self.block_samples, dtype=np.float32)
            t0 = time.perf_counter()
            out = self.engine.process(block)
            dt = (time.perf_counter() - t0) * 1000.0
            self.proc_ms_ema = 0.9 * self.proc_ms_ema + 0.1 * dt
            self.emit_frames(out)

    def emit_frames(self, out: np.ndarray) -> None:
        peer = self.udp_peer
        if peer is None:
            return
        f = config.SAMPLES_PER_FRAME
        total = len(out) // f
        for k in range(total):
            chunk = out[k * f : (k + 1) * f]
            payload = np.clip(chunk * 32767.0, -32768, 32767).astype(np.int16).tobytes()
            pkt = _pack_safe(
                protocol.PKT_AUDIO_OUT, self.out_seq & 0xFFFFFFFF, self.session, 0, payload
            )
            if pkt:
                with contextlib.suppress(OSError):
                    self.udp.sendto(pkt, peer)
                self.out_seq += 1

    async def ws_handler(self, ws) -> None:
        peer = str(ws.remote_address)
        hello = await asyncio.wait_for(ws.recv(), timeout=10)
        msg = _json_loads(hello)
        if not msg or msg.get("type") != "hello" or msg.get("token", "").upper() != self.token:
            await ws.close(code=4001, reason="配对码不正确")
            return
        self.clients.add(ws)
        device = str(msg.get("device_name") or "未知设备")
        print(f"[连接] 设备已连接：{device}（{peer}）")
        try:
            await ws.send(_dumps({
                "type": "welcome",
                "server_version": __version__,
                "session": self.session,
                "sample_rate": config.SAMPLE_RATE,
                "frame_samples": config.SAMPLES_PER_FRAME,
                "frame_ms": config.FRAME_MS,
                "block_ms": self.block_ms,
                "state": self.state,
                "voices": self.engine.voices_payload(),
            }))
            async for raw in ws:
                m = _json_loads(raw)
                if not m:
                    continue
                reply = await self.handle_command(m, ws)
                if reply:
                    await ws.send(_dumps(reply))
        except (websockets.ConnectionClosed, asyncio.TimeoutError):
            pass
        finally:
            self.clients.discard(ws)
            if not self.clients:
                self.state = "idle"
                self.udp_peer = None
                self.ring.clear()
                print("[连接] 设备已断开")

    async def handle_command(self, m: dict, ws=None) -> dict | None:
        t = m.get("type")
        if t == "ping":
            return {"type": "pong", "t": m.get("t")}
        if t == "set_voice":
            ok = self.engine.set_voice(str(m.get("voice")))
            return {"type": "voice_changed", "ok": ok, "voice": self.engine.voice_id}
        if t == "start":
            self.ring.clear()
            self.state = "running"
            print("[运行] 实时变声已开启")
            return {"type": "started", "state": self.state}
        if t == "stop":
            self.state = "idle"
            print("[运行] 实时变声已停止")
            return {"type": "stopped", "state": self.state}
        if t == "udp_bind":
            port = int(m.get("port") or 0)
            ip = ws_ip(getattr(ws, "remote_address", None)) if ws is not None else ""
            if port > 0 and ip:
                self.udp_peer = (ip, port)
            return {"type": "udp_bound", "ok": self.udp_peer is not None}
        return {"type": "error", "code": "unknown_command"}

    async def status_task(self) -> None:
        while self.running:
            await asyncio.sleep(1.0)
            for ws in list(self.clients):
                with contextlib.suppress(Exception):
                    await ws.send(_dumps(self.status_payload()))

    async def serve(self) -> None:
        self.loop = asyncio.get_running_loop()
        threads = [
            threading.Thread(target=self.udp_thread, daemon=True),
            threading.Thread(target=self.processing_thread, daemon=True),
        ]
        for th in threads:
            th.start()
        async with websockets.serve(self.ws_handler, "0.0.0.0", self.control_port):
            st = asyncio.create_task(self.status_task())
            try:
                default_ip = local_ip()
            except OSError:
                default_ip = ""
            addrs = lan_addresses()
            print("=" * 56)
            print(f"RVC Fabric Mobile 桥接服务 v{__version__}")
            if not addrs:
                print("本机地址：查不到（请手动确认这台电脑的局域网 IP）")
            elif len(addrs) == 1:
                print(f"本机地址：{addrs[0]}")
            else:
                print("本机地址（多张网卡，填手机和电脑在同一网段的那个）：")
                for ip in addrs:
                    mark = "  ← 默认出口" if ip == default_ip else ""
                    print(f"    {ip}{mark}")
            print(f"控制端口：{self.control_port}（WebSocket）")
            print(f"数据端口：{self.data_port}（UDP）")
            print(f"配对码：{self.token}")
            print("请在手机 App 中输入以上地址与配对码完成连接。")
            print("=" * 56)
            await asyncio.Future()


def _unpack_safe(data: bytes):
    from .protocol import unpack_packet

    try:
        return unpack_packet(data)
    except Exception:
        return None


def _pack_safe(*a):
    from .protocol import pack_packet

    try:
        return pack_packet(*a)
    except Exception:
        return None


def _json_loads(raw):
    import json

    try:
        return json.loads(raw)
    except Exception:
        return None


def _dumps(obj) -> str:
    import json

    return json.dumps(obj, ensure_ascii=False)


def ws_ip(remote) -> str:
    if isinstance(remote, (tuple, list)) and remote:
        return str(remote[0])
    return ""


def parse_args(argv=None):
    p = argparse.ArgumentParser(prog="pc_bridge", description="RVC Fabric Mobile 桥接服务")
    p.add_argument("--control-port", type=int, default=config.CONTROL_PORT)
    p.add_argument("--data-port", type=int, default=config.DATA_PORT)
    p.add_argument("--block-ms", type=int, default=config.BLOCK_MS)
    p.add_argument("--token", type=str, default=None, help="指定固定配对码（默认随机生成）")
    p.add_argument("--engine", choices=["dsp"], default="dsp")
    return p.parse_args(argv)


def main(argv=None) -> int:
    args = parse_args(argv)
    server = BridgeServer(args)
    try:
        asyncio.run(server.serve())
    except KeyboardInterrupt:
        server.running = False
        print("\n[退出] 服务已停止")
    return 0


if __name__ == "__main__":
    sys.exit(main())

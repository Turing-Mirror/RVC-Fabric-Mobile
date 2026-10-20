"""Mobile Bridge v2: authenticated WebSocket audio/control + HTTP media jobs."""
from __future__ import annotations
import argparse
import asyncio
import base64
import contextlib
import json
import logging
import secrets
import sys
import time
import uuid
import wave
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
from aiohttp import web, WSMsgType

from .catalog import Catalog, read_json
from .engine_rvc import RvcEngine, PassthroughEngine
from .media import Mixer, decode

RATE = 48000
FRAME = 960
PROTOCOL = 1


@web.middleware
async def authentication(request, handler):
    server = request.app["bridge"]
    if not secrets.compare_digest(request.headers.get("Authorization", ""), "Bearer " + server.token):
        raise web.HTTPUnauthorized()
    try:
        return await handler(request)
    except (KeyError, ValueError) as exc:
        raise web.HTTPBadRequest(text=str(exc))


class BridgeServer:
    def __init__(self, root, token=None, diagnostic=False, output_device=None, work=None, input_denoise=False):
        self.catalog = Catalog(root)
        self.token = token or secrets.token_hex(8).upper()
        self.diagnostic = diagnostic
        self.engine = PassthroughEngine() if diagnostic else RvcEngine(
            self.catalog, overrides={"I_noise_reduce": True} if input_denoise else None)
        self.mixer = Mixer()
        self.work = Path(work or self.catalog.root / "User_Data/mobile").resolve()
        self.work.mkdir(parents=True, exist_ok=True)
        self.executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="rvc-mobile")
        self.owner = None
        self.running = False
        self.input = None
        self.pending = np.zeros(0, dtype=np.float32)
        self.output_pending = np.zeros(0, dtype=np.float32)
        self.generation = 0
        self.proc_ms = 0.0
        self.drops = 0
        self.jobs = {}
        self.tasks = set()
        self.output_device = output_device
        self.output = None
        self.last_audio = time.monotonic()

    async def compute(self, fn, *args):
        return await asyncio.get_running_loop().run_in_executor(self.executor, fn, *args)

    def app(self):
        app = web.Application(middlewares=[authentication], client_max_size=64*1024*1024)
        app["bridge"] = self
        app.router.add_get("/v1/ws", self.websocket)
        app.router.add_post("/v1/uploads", self.upload)
        app.router.add_post("/v1/jobs", self.create_job)
        app.router.add_get("/v1/jobs/{id}", self.job_status)
        app.router.add_delete("/v1/jobs/{id}", self.cancel_job)
        app.router.add_get("/v1/files/{name}", self.download)
        app.on_startup.append(self.startup)
        app.on_cleanup.append(self.cleanup)
        return app

    async def startup(self, app):
        # Python 3.9 binds queues at construction, before web.run_app replaces
        # the CLI's event loop. Create it in the loop that actually serves audio.
        self.input = asyncio.Queue(maxsize=100)
        if self.output_device:
            from .pc_monitor import PcMonitor
            self.output = PcMonitor(self.output_device, RATE, FRAME)
            self.output.start()
        for loop in (self.audio_loop, self.status_loop):
            task = asyncio.create_task(loop(), name=loop.__name__)
            task.add_done_callback(self.worker_done)
            self.tasks.add(task)

    def worker_done(self, task):
        if task.cancelled():
            return
        exc = task.exception()
        if exc is not None:
            logging.getLogger(__name__).error("Bridge worker %s stopped", task.get_name(),
                                             exc_info=(type(exc), exc, exc.__traceback__))
            self.running = False
            self.clear_audio()

    async def send_to_owner(self, method, payload):
        ws = self.owner
        if ws is None or ws.closed:
            return False
        try:
            await getattr(ws, method)(payload)
            return True
        except ConnectionError:
            # A peer can disconnect between the closed check and the write.
            # That session ending must not terminate a shared background loop.
            if self.owner is ws:
                self.running = False
                self.clear_audio()
            with contextlib.suppress(ConnectionError):
                await ws.close()
            return False

    async def cleanup(self, app):
        self.running = False
        for job in self.jobs.values():
            job["cancel"] = True
        for task in self.tasks:
            task.cancel()
        await asyncio.gather(*self.tasks, return_exceptions=True)
        self.executor.shutdown(wait=True, cancel_futures=True)
        if self.output:
            self.output.stop()
            self.output.close()

    def clear_audio(self):
        if self.output:
            self.output.clear()
        self.generation += 1
        self.pending = np.zeros(0, dtype=np.float32)
        self.output_pending = np.zeros(0, dtype=np.float32)
        while not self.input.empty():
            self.input.get_nowait()

    def snapshot(self):
        return {"type": "status", "running": self.running, "voice": self.engine.voice_id,
                "profile": self.engine.profile, "proc_ms": round(self.proc_ms, 1),
                "buffer_ms": self.input.qsize()*20, "drops": self.drops,
                "tracks": self.mixer.status(), "diagnostic": self.diagnostic,
                "pc_monitor": {"enabled": self.output is not None, "device": self.output_device or ""},
                "settings": {k: self.engine.settings.get(k) for k in
                             ("pitch", "formant", "index_rate", "out_gain_db", "block_time", "I_noise_reduce")}}

    def output_devices(self):
        try:
            import sounddevice as sd
            apis = sd.query_hostapis()
            default = sd.default.device[1]
            return [{"id": d["name"] + ", " + apis[d["hostapi"]]["name"], "name": d["name"],
                     "host": apis[d["hostapi"]]["name"], "default": i == default}
                    for i, d in enumerate(sd.query_devices()) if d["max_output_channels"] > 0]
        except (ImportError, OSError, RuntimeError):
            return []

    async def set_monitor(self, enabled, device=None):
        old, self.output = self.output, None
        if old is not None:
            await asyncio.to_thread(old.stop)
            await asyncio.to_thread(old.close)
        if enabled:
            from .pc_monitor import PcMonitor
            target = self.output_device if device is None else (device or None)
            output = await asyncio.to_thread(PcMonitor, target, RATE, FRAME)
            try:
                await asyncio.to_thread(output.start)
            except Exception:
                output.close()
                raise
            self.output_device = target
            self.output = output

    async def websocket(self, request):
        devices = await asyncio.to_thread(self.output_devices)
        ws = web.WebSocketResponse(heartbeat=15, max_msg_size=8192)
        await ws.prepare(request)
        if self.owner is not None:
            await ws.send_json({"type": "error", "code": "busy"})
            await ws.close()
            return ws
        self.owner = ws
        self.last_audio = time.monotonic()
        await ws.send_json({"type": "welcome", "protocol": PROTOCOL, "sample_rate": RATE,
                            "frame_samples": FRAME, "voices": self.catalog.voices(),
                            "clips": self.catalog.audio(), "diagnostic": self.diagnostic,
                            "output_devices": devices,
                            "capabilities": ["pc_monitor", "input_denoise"],
                            "desktop_version": read_json(self.catalog.root / "app/package.json").get("version", "")})
        await ws.send_json(self.snapshot())
        try:
            async for msg in ws:
                if msg.type == WSMsgType.BINARY:
                    if len(msg.data) != FRAME*2:
                        continue
                    self.last_audio = time.monotonic()
                    if self.running:
                        if self.input.full():
                            self.input.get_nowait()
                            self.drops += 1
                        self.input.put_nowait(np.frombuffer(msg.data, dtype="<i2").astype(np.float32)/32768)
                elif msg.type == WSMsgType.TEXT:
                    command = {}
                    try:
                        command = json.loads(msg.data)
                        reply = await self.command(command)
                        await ws.send_json(reply | {"request_id": command.get("request_id")})
                    except Exception as exc:
                        await ws.send_json({"type": "error", "code": str(exc), "request_id": command.get("request_id")})
        finally:
            if self.owner is ws:
                self.running = False
                self.clear_audio()
                self.mixer.control("", "stop_all")
                self.owner = None
        return ws

    async def command(self, m):
        op = m["type"]
        if op == "refresh":
            await self.compute(self.catalog.refresh)
            return {"type": "catalog", "voices": self.catalog.voices(), "clips": self.catalog.audio(),
                    "output_devices": await asyncio.to_thread(self.output_devices)}
        if op == "monitor":
            if not isinstance(m.get("enabled"), bool):
                raise ValueError("invalid_setting")
            await self.set_monitor(m["enabled"], m.get("device"))
            return self.snapshot()
        if op in ("select", "settings", "start") and any(j["state"] in ("queued", "running") for j in self.jobs.values()):
            raise ValueError("conversion_busy")
        if op == "select":
            if self.diagnostic:
                raise ValueError("diagnostic_mode")
            was_running = self.running
            self.running = False
            self.clear_audio()
            try:
                await self.compute(self.engine.select, m["voice"], m.get("profile", ""), {})
            finally:
                self.running = was_running and self.engine.stream is not None
            return self.snapshot()
        if op == "settings":
            if self.diagnostic:
                return self.snapshot()
            ranges = {"pitch": (-24, 24), "formant": (-12, 12), "index_rate": (0, 1),
                      "out_gain_db": (-30, 12), "block_time": (0.06, 1.5)}
            patch = {}
            for k, value in m.get("patch", {}).items():
                if k == "I_noise_reduce" and isinstance(value, bool):
                    patch[k] = value
                    continue
                if k not in ranges or not np.isfinite(float(value)):
                    raise ValueError("invalid_setting")
                low, high = ranges[k]
                patch[k] = max(low, min(high, float(value)))
            was_running = self.running
            self.running = False
            self.clear_audio()
            try:
                if "I_noise_reduce" in patch:
                    self.engine.overrides["I_noise_reduce"] = patch["I_noise_reduce"]
                await self.compute(self.engine.select, self.engine.voice_id, self.engine.profile,
                                   self.engine.settings | patch)
            finally:
                self.running = was_running
            return self.snapshot()
        if op == "start":
            if any(task.done() for task in self.tasks):
                raise RuntimeError("bridge_worker_failed")
            if not self.engine.voice_id:
                raise ValueError("select_voice_first")
            await self.compute(self.engine.reset)
            self.clear_audio()
            self.running = True
            self.last_audio = time.monotonic()
        elif op == "stop":
            self.running = False
            self.clear_audio()
        elif op == "play":
            clip = self.catalog.clips[m["id"]]
            pcm = await self.compute(decode, Path(clip["path"]), RATE, self.catalog.root)
            start = int(float(clip.get("start") or 0)*RATE)
            end = int(float(clip["end"])*RATE) if clip.get("end") is not None else len(pcm)
            self.mixer.play(m["id"], pcm[start:end], float(clip.get("volume") or 1),
                            bool(clip.get("looped")))
        elif op == "clip":
            self.mixer.control(m.get("id", ""), m["action"], m.get("value"))
        elif op == "master_gain":
            self.mixer.gain = max(0, min(2, float(m["value"])))
        elif op != "ping":
            raise ValueError("unknown_command")
        return self.snapshot()

    async def audio_loop(self):
        while True:
            mic = np.zeros(FRAME, dtype=np.float32)
            generation = self.generation
            if self.running:
                try:
                    block = await asyncio.wait_for(self.input.get(), timeout=0.1)
                except asyncio.TimeoutError:
                    if time.monotonic()-self.last_audio > 2:
                        self.running = False
                        self.clear_audio()
                    await asyncio.sleep(0.01)
                    continue
                self.pending = np.concatenate((self.pending, block))
                n = self.engine.block_samples
                if len(self.pending) < n:
                    continue
                samples, self.pending = self.pending[:n], self.pending[n:]
                t0 = time.perf_counter()
                try:
                    mic = await self.compute(self.engine.process, samples)
                except Exception as exc:
                    self.running = False
                    self.clear_audio()
                    await self.send_to_owner("send_json", {"type": "error", "code": str(exc)})
                    continue
                self.proc_ms = (time.perf_counter()-t0)*1000
                if generation != self.generation:
                    continue
            else:
                await asyncio.sleep(0.02)
            # A full inference block is retained; packetization never trims its prefix.
            self.output_pending = np.concatenate((self.output_pending, mic))
            complete = len(self.output_pending) // FRAME * FRAME
            frames = self.output_pending[:complete]
            self.output_pending = self.output_pending[complete:]
            for offset in range(0, len(frames), FRAME):
                if generation != self.generation:
                    break
                chunk = frames[offset:offset+FRAME]
                mixed = self.mixer.mix(chunk)
                await self.send_to_owner("send_bytes", (mixed*32767).astype("<i2").tobytes())
                if self.output:
                    try:
                        self.output.write(mixed)
                    except Exception as exc:
                        logging.getLogger(__name__).exception("PC monitor stopped")
                        with contextlib.suppress(Exception):
                            self.output.close()
                        self.output = None
                        await self.send_to_owner("send_json", {"type": "error", "code": str(exc)})

    async def status_loop(self):
        while True:
            await asyncio.sleep(1)
            await self.send_to_owner("send_json", self.snapshot())

    async def upload(self, request):
        name = uuid.uuid4().hex + ".input"
        path = self.work / name
        count = 0
        try:
            with path.open("wb") as out:
                async for chunk in request.content.iter_chunked(65536):
                    count += len(chunk)
                    if count > 64*1024*1024:
                        raise web.HTTPRequestEntityTooLarge(max_size=64*1024*1024, actual_size=count)
                    out.write(chunk)
        except BaseException:
            path.unlink(missing_ok=True)
            raise
        return web.json_response({"file": name})

    async def create_job(self, request):
        if self.diagnostic:
            raise web.HTTPBadRequest(text="rvc_required")
        m = await request.json()
        name = m["file"]
        if Path(name).name != name or not name.endswith(".input") or not (self.work/name).is_file():
            raise ValueError("unknown_upload")
        voices = m["voices"]
        if not 1 <= len(voices) <= 8 or any(v not in self.catalog.models for v in voices):
            raise ValueError("invalid_voices")
        pitch = float(m.get("pitch", 0))
        if not np.isfinite(pitch) or not -24 <= pitch <= 24:
            raise ValueError("invalid_pitch")
        if any(j["state"] in ("queued", "running") for j in self.jobs.values()):
            raise web.HTTPConflict(text="job_busy")
        key = uuid.uuid4().hex
        job = {"id": key, "state": "queued", "results": [], "progress": 0,
               "cancel": False, "error": ""}
        self.jobs[key] = job
        task = asyncio.create_task(self.convert(job, self.work/name, voices, pitch))
        self.tasks.add(task)
        task.add_done_callback(self.tasks.discard)
        return web.json_response({"id": key})

    async def convert(self, job, source, voices, pitch):
        previous = (self.engine.voice_id, self.engine.profile, self.engine.settings.copy())
        was_running = self.running
        self.running = False
        self.clear_audio()
        job["state"] = "running"
        try:
            pcm = await self.compute(decode, source, RATE, self.catalog.root)
            original = job["id"] + "-original.wav"
            self.write_wav(self.work/original, pcm)
            job["original"] = original
            for i, voice in enumerate(voices):
                if job["cancel"]:
                    break
                await self.compute(self.engine.select, voice, "", {"pitch": pitch})
                n = self.engine.block_samples
                parts = []
                for offset in range(0, len(pcm), n):
                    if job["cancel"]:
                        break
                    block = np.pad(pcm[offset:offset+n], (0, max(0, n-len(pcm[offset:offset+n]))))
                    parts.append(await self.compute(self.engine.process, block))
                    job["progress"] = round((i + min(1, (offset+n)/max(1, len(pcm)))) / len(voices), 3)
                if job["cancel"]:
                    break
                name = job["id"] + "-" + voice + ".wav"
                self.write_wav(self.work/name, np.concatenate(parts)[:len(pcm)] if parts else pcm)
                job["results"].append({"voice": voice, "name": self.catalog.models[voice]["name"], "file": name})
            job["state"] = "cancelled" if job["cancel"] else "done"
        except Exception as exc:
            job.update(state="error", error=str(exc))
        finally:
            try:
                if previous[0]:
                    await self.compute(self.engine.select, *previous)
                self.running = was_running and bool(previous[0])
                self.clear_audio()
            except Exception as exc:
                job["restore_error"] = str(exc)

    @staticmethod
    def write_wav(path, pcm):
        with wave.open(str(path), "wb") as out:
            out.setparams((1, 2, RATE, 0, "NONE", "not compressed"))
            out.writeframes((np.clip(pcm, -1, 1)*32767).astype("<i2").tobytes())

    async def job_status(self, request):
        return web.json_response(self.jobs[request.match_info["id"]])

    async def cancel_job(self, request):
        self.jobs[request.match_info["id"]]["cancel"] = True
        return web.json_response({"ok": True})

    async def download(self, request):
        name = request.match_info["name"]
        allowed = {j.get("original") for j in self.jobs.values()}
        allowed.update(r["file"] for j in self.jobs.values() for r in j["results"])
        if name not in allowed or Path(name).name != name:
            raise web.HTTPNotFound()
        return web.FileResponse(self.work/name)


def main():
    parser = argparse.ArgumentParser(description="RVC Fabric Mobile Bridge v1")
    parser.add_argument("--root", type=Path, required=True, help="RVC Fabric desktop directory")
    parser.add_argument("--token")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--diagnostic", action="store_true", help="raw audio only, no RVC")
    parser.add_argument("--output-device", help="optional exact PC output device name")
    parser.add_argument("--input-denoise", action="store_true", help="enable desktop RVC input noise reduction")
    args = parser.parse_args()
    server = BridgeServer(args.root, args.token, args.diagnostic, args.output_device,
                          input_denoise=args.input_denoise)
    print("Mobile Bridge v2 | port:", args.port, "| pairing code:", server.token, flush=True)
    print("PC output:", args.output_device or "off", "| input denoise:", args.input_denoise, flush=True)
    web.run_app(server.app(), host=args.host, port=args.port)


if __name__ == "__main__":
    main()

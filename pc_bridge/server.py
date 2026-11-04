"""Mobile Bridge v3: authenticated WebSocket audio/control + HTTP media jobs."""
from __future__ import annotations
import argparse
import asyncio
import base64
import contextlib
import json
import logging
import secrets
import re
import sys
import time
import uuid
import wave
import ssl
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
from aiohttp import web, WSMsgType

from .catalog import Catalog, read_json
from .engine_rvc import RvcEngine, PassthroughEngine
from .desktop_process import DesktopEngine
from .media import Mixer, decode

RATE = 48000
FRAME = 960
PROTOCOL = 1
MAX_UPLOAD_BYTES = 64 * 1024 * 1024
MAX_JOBS = 128
CACHE_DAYS = 7


@web.middleware
async def authentication(request, handler):
    server = request.app["bridge"]
    if not secrets.compare_digest(request.headers.get("Authorization", "").encode(), ("Bearer " + server.token).encode()):
        raise web.HTTPUnauthorized()
    try:
        return await handler(request)
    except (KeyError, ValueError, TypeError) as exc:
        raise web.HTTPBadRequest(text=str(exc))


class BridgeServer:
    def __init__(self, root, token=None, diagnostic=False, output_device=None, work=None, input_denoise=False, desktop_process=False):
        self.catalog = Catalog(root)
        self.token = token or secrets.token_hex(8).upper()
        self.diagnostic = diagnostic
        self.engine = PassthroughEngine() if diagnostic else (DesktopEngine if desktop_process else RvcEngine)(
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
        self.stop_revision = 0
        self.operation_lock = None
        self.session_id = uuid.uuid4().hex

    async def compute(self, fn, *args):
        future = asyncio.get_running_loop().run_in_executor(self.executor, fn, *args)
        try:
            return await asyncio.shield(future)
        except asyncio.CancelledError:
            # A native inference call cannot be interrupted. Keep ownership until
            # it finishes so the next session cannot observe half-loaded state.
            with contextlib.suppress(Exception):
                await future
            raise

    def app(self):
        app = web.Application(middlewares=[authentication], client_max_size=MAX_UPLOAD_BYTES)
        app["bridge"] = self
        app.router.add_get("/v1/ws", self.websocket)
        app.router.add_get("/v1/health", self.health)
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
        self.operation_lock = asyncio.Lock()
        # Only bridge-owned, expired cache files are eligible for removal.
        cutoff = time.time() - CACHE_DAYS * 86400
        for path in self.work.iterdir():
            if re.fullmatch(r"[0-9a-f]{32}(?:\.input|-(?:original|[0-9a-f]{24})\.wav)", path.name):
                if path.is_file() and path.stat().st_mtime < cutoff:
                    path.unlink(missing_ok=True)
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
            await asyncio.wait_for(getattr(ws, method)(payload), timeout=3)
            return True
        except (ConnectionError, asyncio.TimeoutError):
            # A peer can disconnect between the closed check and the write.
            # That session ending must not terminate a shared background loop.
            if self.owner is ws:
                self.running = False
                self.stop_revision += 1
                self.clear_audio()
            with contextlib.suppress(ConnectionError):
                await ws.close()
            return False

    async def cleanup(self, app):
        self.running = False
        for job in self.jobs.values():
            job["cancel"] = True
        if self.owner is not None:
            await self.owner.close()
        for task in list(self.tasks):
            task.cancel()
        await asyncio.gather(*list(self.tasks), return_exceptions=True)
        await asyncio.to_thread(self.executor.shutdown, wait=True, cancel_futures=True)
        if hasattr(self.engine, "close"):
            await asyncio.to_thread(self.engine.close)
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
                "buffer_ms": round(self.input.qsize()*20 + len(self.pending)*1000/RATE, 1), "drops": self.drops,
                "session_id": self.session_id,
                "converting": self.job_active(),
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
        except Exception:
            logging.getLogger(__name__).exception("Cannot enumerate PC outputs")
            return []

    def job_active(self):
        return any(j["state"] in ("queued", "running") for j in self.jobs.values())

    async def health(self, request):
        return web.json_response({"version": "v3", "protocol": PROTOCOL,
                                  "session_id": self.session_id, "diagnostic": self.diagnostic,
                                  "workers_ok": all(not t.done() for t in self.tasks),
                                  "connected": self.owner is not None, "running": self.running})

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
        commands = asyncio.Queue(maxsize=32)
        async def control_loop():
            while True:
                command = await commands.get()
                try:
                    reply = await self.command(command)
                    await ws.send_json(reply | {"request_id": command.get("request_id")})
                except (ConnectionError, asyncio.CancelledError):
                    raise
                except Exception as exc:
                    await ws.send_json({"type": "error", "code": str(exc), "request_id": command.get("request_id")})
        control = None
        try:
            await ws.send_json({"type": "welcome", "protocol": PROTOCOL, "sample_rate": RATE,
                            "frame_samples": FRAME, "voices": self.catalog.voices(),
                            "clips": self.catalog.audio(), "diagnostic": self.diagnostic,
                            "output_devices": devices,
                            "capabilities": ["pc_monitor", "input_denoise"],
                            "session_id": self.session_id,
                            "desktop_version": read_json(self.catalog.root / "app/package.json").get("version", "")})
            await ws.send_json(self.snapshot())
            control = asyncio.create_task(control_loop())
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
                        if not isinstance(command, dict) or not isinstance(command.get("type"), str):
                            command = {}
                            raise ValueError("invalid_command")
                        # Stop must remain responsive while a model is loading or a job is running.
                        if command["type"] == "stop":
                            reply = await self.command(command)
                            await ws.send_json(reply | {"request_id": command.get("request_id")})
                        elif commands.full():
                            raise ValueError("command_busy")
                        else:
                            commands.put_nowait(command)
                    except Exception as exc:
                        await ws.send_json({"type": "error", "code": str(exc), "request_id": command.get("request_id")})
        finally:
            self.stop_revision += 1
            if control is not None:
                control.cancel()
                await asyncio.gather(control, return_exceptions=True)
            if self.owner is ws:
                self.running = False
                self.clear_audio()
                self.mixer.control("", "stop_all")
                self.owner = None
        return ws

    async def command(self, m):
        if m["type"] == "stop":
            self.stop_revision += 1
            self.running = False
            self.clear_audio()
            return self.snapshot()
        if m["type"] in ("select", "settings", "start") and self.job_active():
            raise ValueError("conversion_busy")
        async with self.operation_lock:
            return await self._command(m)

    async def _command(self, m):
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
        if op in ("select", "settings", "start") and self.job_active():
            raise ValueError("conversion_busy")
        if op == "select":
            if self.diagnostic:
                raise ValueError("diagnostic_mode")
            was_running = self.running
            revision = self.stop_revision
            self.running = False
            self.clear_audio()
            try:
                await self.compute(self.engine.select, m["voice"], m.get("profile", ""), {})
            finally:
                self.running = was_running and revision == self.stop_revision and self.engine.stream is not None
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
            revision = self.stop_revision
            self.running = False
            self.clear_audio()
            try:
                if "I_noise_reduce" in patch:
                    self.engine.overrides["I_noise_reduce"] = patch["I_noise_reduce"]
                await self.compute(self.engine.select, self.engine.voice_id, self.engine.profile,
                                   self.engine.settings | patch)
            finally:
                self.running = was_running and revision == self.stop_revision
            return self.snapshot()
        if op == "start":
            if any(task.done() for task in self.tasks):
                raise RuntimeError("bridge_worker_failed")
            if not self.engine.voice_id:
                raise ValueError("select_voice_first")
            self.running = False
            revision = self.stop_revision
            self.clear_audio()
            await self.compute(self.engine.reset)
            self.running = revision == self.stop_revision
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
                if generation != self.generation or not self.running:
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
                mixed = np.nan_to_num(mixed, nan=0.0, posinf=0.0, neginf=0.0)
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
                    if count > MAX_UPLOAD_BYTES:
                        raise web.HTTPRequestEntityTooLarge(max_size=MAX_UPLOAD_BYTES, actual_size=count)
                    out.write(chunk)
        except BaseException:
            path.unlink(missing_ok=True)
            raise
        return web.json_response({"file": name})

    async def create_job(self, request):
        if self.diagnostic:
            raise web.HTTPBadRequest(text="rvc_required")
        m = await request.json()
        if not isinstance(m, dict):
            raise ValueError("invalid_job")
        name = m["file"]
        if Path(name).name != name or not name.endswith(".input") or not (self.work/name).is_file():
            raise ValueError("unknown_upload")
        voices = m["voices"]
        if not isinstance(voices, list) or not 1 <= len(voices) <= 8 or any(not isinstance(v, str) or v not in self.catalog.models for v in voices) or len(set(voices)) != len(voices):
            raise ValueError("invalid_voices")
        pitch = float(m.get("pitch", 0))
        if not np.isfinite(pitch) or not -24 <= pitch <= 24:
            raise ValueError("invalid_pitch")
        if self.job_active():
            raise web.HTTPConflict(text="job_busy")
        key = uuid.uuid4().hex
        while len(self.jobs) >= MAX_JOBS:
            self.jobs.pop(next(iter(self.jobs)))
        job = {"id": key, "state": "queued", "results": [], "progress": 0,
               "cancel": False, "error": ""}
        self.jobs[key] = job
        task = asyncio.create_task(self.convert(job, self.work/name, voices, pitch))
        self.tasks.add(task)
        task.add_done_callback(self.tasks.discard)
        return web.json_response({"id": key})

    async def convert(self, job, source, voices, pitch):
        async with self.operation_lock:
            await self._convert(job, source, voices, pitch)

    async def _convert(self, job, source, voices, pitch):
        previous = (self.engine.voice_id, self.engine.profile, self.engine.settings.copy())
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
                name = job["id"] + "-" + voice + ".wav"
                destination = self.work/name
                try:
                    with wave.open(str(destination), "wb") as out:
                        out.setparams((1, 2, RATE, 0, "NONE", "not compressed"))
                        for offset in range(0, len(pcm), n):
                            if job["cancel"]:
                                break
                            block = pcm[offset:offset+n]
                            result = await self.compute(self.engine.process, np.pad(block, (0, n-len(block))))
                            samples = np.nan_to_num(np.asarray(result)[:len(block)], nan=0.0, posinf=0.0, neginf=0.0)
                            out.writeframesraw((np.clip(samples, -1, 1)*32767).astype("<i2").tobytes())
                            job["progress"] = round((i + min(1, (offset+n)/max(1, len(pcm)))) / len(voices), 3)
                except BaseException:
                    destination.unlink(missing_ok=True)
                    raise
                if job["cancel"]:
                    destination.unlink(missing_ok=True)
                    break
                job["results"].append({"voice": voice, "name": self.catalog.models[voice]["name"], "file": name})
            outcome = "cancelled" if job["cancel"] else "done"
        except Exception as exc:
            outcome = "error"
            job["error"] = str(exc)
        except asyncio.CancelledError:
            outcome = "cancelled"
            raise
        finally:
            try:
                if previous[0]:
                    await self.compute(self.engine.select, *previous)
                else:
                    self.engine.voice_id, self.engine.profile, self.engine.settings = "", "", {}
                    self.engine.stream = None
                self.running = False
                self.clear_audio()
            except Exception as exc:
                job["restore_error"] = str(exc)
                self.running = False
            job["state"] = outcome

    @staticmethod
    def write_wav(path, pcm):
        with wave.open(str(path), "wb") as out:
            out.setparams((1, 2, RATE, 0, "NONE", "not compressed"))
            out.writeframes((np.clip(pcm, -1, 1)*32767).astype("<i2").tobytes())

    async def job_status(self, request):
        job = self.jobs.get(request.match_info["id"])
        if job is None:
            raise web.HTTPNotFound(text="unknown_job")
        return web.json_response(job)

    async def cancel_job(self, request):
        job = self.jobs.get(request.match_info["id"])
        if job is None:
            raise web.HTTPNotFound(text="unknown_job")
        job["cancel"] = True
        return web.json_response({"ok": True})

    async def download(self, request):
        name = request.match_info["name"]
        allowed = {j.get("original") for j in self.jobs.values()}
        allowed.update(r["file"] for j in self.jobs.values() for r in j["results"])
        if name not in allowed or Path(name).name != name:
            raise web.HTTPNotFound()
        return web.FileResponse(self.work/name)


def main():
    parser = argparse.ArgumentParser(description="RVC Fabric Mobile Bridge v3")
    parser.add_argument("--root", type=Path, required=True, help="RVC Fabric desktop directory")
    parser.add_argument("--token")
    parser.add_argument("--token-file", type=Path, help="reuse a private pairing code between restarts")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--diagnostic", action="store_true", help="raw audio only, no RVC")
    parser.add_argument("--output-device", help="optional exact PC output device name")
    parser.add_argument("--input-denoise", action="store_true", help="enable desktop RVC input noise reduction")
    parser.add_argument("--desktop-process", action="store_true", help="isolate desktop inference in its embedded Runtime")
    parser.add_argument("--tls-cert", type=Path)
    parser.add_argument("--tls-key", type=Path)
    args = parser.parse_args()
    if not args.token and args.token_file:
        if args.token_file.is_file():
            args.token = args.token_file.read_text(encoding="utf-8").strip()
            if not args.token: parser.error("Pairing file is empty")
        else:
            args.token_file.parent.mkdir(parents=True, exist_ok=True)
            args.token = secrets.token_hex(8).upper()
            args.token_file.write_text(args.token, encoding="utf-8")
    server = BridgeServer(args.root, args.token, args.diagnostic, args.output_device,
                          input_denoise=args.input_denoise, desktop_process=args.desktop_process)
    tls = None
    if args.tls_cert or args.tls_key:
        if not (args.tls_cert and args.tls_key): parser.error("Both --tls-cert and --tls-key are required")
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(args.tls_cert, args.tls_key)
    print("Mobile Bridge v3 | port:", args.port, "| pairing code:", server.token, flush=True)
    print("PC output:", args.output_device or "off", "| input denoise:", args.input_denoise, flush=True)
    web.run_app(server.app(), host=args.host, port=args.port, ssl_context=tls)


if __name__ == "__main__":
    main()

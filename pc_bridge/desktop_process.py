"""Keep desktop inference dependencies out of the network service environment."""
from __future__ import annotations
import base64
import json
import os
import struct
import threading
import contextlib
import io
import subprocess
import sys
from pathlib import Path
import numpy as np

MAX_MESSAGE = 8 * 1024 * 1024


def read_message(stream):
    def exact(count):
        parts = bytearray()
        while len(parts) < count:
            chunk = stream.read(count-len(parts))
            if not chunk:
                raise EOFError("desktop_worker_stopped")
            parts.extend(chunk)
        return parts
    size = struct.unpack("!I", exact(4))[0]
    if size > MAX_MESSAGE:
        raise ValueError("invalid_worker_message")
    return json.loads(exact(size))


def write_message(stream, message):
    data = json.dumps(message, ensure_ascii=True, allow_nan=False).encode()
    if len(data) > MAX_MESSAGE:
        raise ValueError("invalid_worker_message")
    stream.write(struct.pack("!I", len(data)) + data)
    stream.flush()


class DesktopEngine:
    def __init__(self, catalog, overrides=None):
        self.catalog = catalog
        self.overrides = dict(overrides or {})
        self.voice_id, self.profile, self.settings = "", "", {}
        self.stream = None
        self.block_samples = 12000
        self.process_handle = None

    def _call(self, method, **arguments):
        if self.process_handle is None:
            runtime = self.catalog.root / "Runtime/python.exe"
            if not runtime.is_file():
                raise RuntimeError("desktop_runtime_missing")
            project = Path(__file__).resolve().parents[1]
            code = "import sys; sys.path.insert(0," + repr(str(project)) + "); from pc_bridge.desktop_process import worker; worker()"
            self.process_handle = subprocess.Popen([str(runtime), "-u", "-c", code, str(self.catalog.root)],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=None,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0), cwd=project)
        process = self.process_handle
        watchdog = threading.Timer(120, process.kill)
        watchdog.daemon = True
        watchdog.start()
        try:
            write_message(self.process_handle.stdin, {"method": method, **arguments})
            reply = read_message(self.process_handle.stdout)
        except (OSError, EOFError):
            self.close()
            self.stream = None
            raise RuntimeError("desktop_worker_stopped") from None
        finally:
            watchdog.cancel()
        if "error" in reply:
            raise RuntimeError(reply["error"])
        return reply

    def select(self, voice, profile="", patch=None):
        reply = self._call("select", voice=voice, profile=profile, patch=patch or {}, overrides=self.overrides)
        self.voice_id, self.profile = reply["voice"], reply["profile"]
        self.settings, self.block_samples, self.stream = reply["settings"], reply["block_samples"], True

    def reset(self):
        self._call("reset")

    def process(self, samples):
        data = base64.b64encode(np.asarray(samples, dtype="<f4").tobytes()).decode()
        reply = self._call("process", pcm=data)
        return np.frombuffer(base64.b64decode(reply["pcm"]), dtype="<f4").copy()

    def close(self):
        process, self.process_handle = self.process_handle, None
        if process is not None:
            process.stdin.close()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.terminate(); process.wait(timeout=5)
            process.stdout.close()


def worker():
    # Native libraries may print directly to fd 1. Reserve a duplicate for IPC.
    output = os.fdopen(os.dup(sys.stdout.fileno()), "wb", buffering=0)
    os.dup2(sys.stderr.fileno(), sys.stdout.fileno())
    sys.stdout = sys.stderr
    from .catalog import Catalog
    from .engine_rvc import RvcEngine
    engine = RvcEngine(Catalog(Path(sys.argv[1])))
    while True:
        try:
            command = read_message(sys.stdin.buffer)
        except EOFError:
            break
        try:
            method = command["method"]
            if method == "select":
                engine.catalog.refresh()
                engine.overrides = command["overrides"]
                engine.select(command["voice"], command["profile"], command["patch"])
                reply = {"voice": engine.voice_id, "profile": engine.profile,
                         "settings": engine.settings, "block_samples": engine.block_samples}
            elif method == "process":
                samples = np.frombuffer(base64.b64decode(command["pcm"]), dtype="<f4").copy()
                with contextlib.redirect_stdout(io.StringIO()):
                    result = np.nan_to_num(engine.process(samples), nan=0, posinf=0, neginf=0)
                reply = {"pcm": base64.b64encode(np.asarray(result, dtype="<f4").tobytes()).decode()}
            elif method == "reset":
                engine.reset(); reply = {}
            else:
                raise ValueError("unknown_worker_command")
        except Exception as exc:
            reply = {"error": str(exc)}
        write_message(output, reply)

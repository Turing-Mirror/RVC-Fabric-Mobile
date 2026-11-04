from __future__ import annotations
import asyncio
import json
import tempfile
import unittest
from pathlib import Path
import numpy as np
from aiohttp import ClientSession, web
from pc_bridge.server import BridgeServer, FRAME
from pc_bridge.catalog import Catalog
from pc_bridge.media import Mixer


class Libraries(unittest.TestCase):
    def test_desktop_profiles_and_index_binding(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            folder = root / "User_Data/models/test"
            (folder / "profiles").mkdir(parents=True)
            (folder / "test.pth").touch()
            (folder / "a.index").touch()
            (folder / "profiles/custom.tmvp").write_text(json.dumps({"name": "Custom", "voice": {"pitch": 7}, "perf": {"block_time": 0.58}}))
            (folder / "config.json").write_text(json.dumps({"name": "Test", "active_profile": "custom"}))
            catalog = Catalog(root)
            voice = catalog.voices()[0]
            self.assertEqual(voice["name"], "Test")
            self.assertTrue(catalog.models[voice["id"]]["index"].endswith("a.index"))
            self.assertEqual(catalog.settings(voice["id"])["pitch"], 7)
            self.assertEqual(catalog.settings(voice["id"])["block_time"], 0.58)
            with self.assertRaises(ValueError): catalog.settings(voice["id"], "../escape")

    def test_mixing_pause_seek_loop_and_stop(self):
        mixer = Mixer()
        mixer.play("one", np.array([0.1, 0.2], dtype=np.float32), loop=True)
        np.testing.assert_allclose(mixer.mix(np.zeros(5)), [0.1,0.2,0.1,0.2,0.1])
        mixer.control("one", "pause", True)
        np.testing.assert_array_equal(mixer.mix(np.zeros(5)), np.zeros(5))
        mixer.control("one", "seek", 0)
        mixer.control("one", "pause", False)
        mixer.control("one", "loop", False)
        np.testing.assert_allclose(mixer.mix(np.zeros(3)), [0.1,0.2,0])
        self.assertEqual(mixer.status(), [])

    def test_same_filename_in_separate_voice_packs_is_not_hidden(self):
        with tempfile.TemporaryDirectory() as tmp:
            for name in ("one", "two"):
                folder = Path(tmp)/"User_Data/models"/name
                folder.mkdir(parents=True)
                (folder/"model.pth").touch()
            self.assertEqual(len(Catalog(tmp).voices()), 2)

    def test_decoder_rejects_duration_over_limit(self):
        from unittest.mock import patch
        from types import SimpleNamespace
        from pc_bridge.media import decode
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp)/"ffmpeg.exe").touch()
            result = SimpleNamespace(stdout=np.zeros(48001, dtype="<f4").tobytes())
            with patch("pc_bridge.media.subprocess.run", return_value=result) as run:
                with self.assertRaisesRegex(ValueError, "audio_too_long"):
                    decode(Path(tmp)/"file", 48000, Path(tmp), max_seconds=1)
                self.assertIn("-t", run.call_args.args[0])


class Startup(unittest.TestCase):
    def test_construct_before_run_uses_serving_event_loop(self):
        # Match the CLI: construct synchronously, then web.run_app creates a loop.
        previous = asyncio.new_event_loop()
        asyncio.set_event_loop(previous)
        try:
            with tempfile.TemporaryDirectory() as tmp:
                server = BridgeServer(Path(tmp), "TEST", True)

                async def run():
                    runner = web.AppRunner(server.app())
                    await runner.setup()
                    site = web.TCPSite(runner, "127.0.0.1", 0)
                    await site.start()
                    url = "http://127.0.0.1:" + str(site._server.sockets[0].getsockname()[1])
                    try:
                        async with ClientSession(headers={"Authorization": "Bearer TEST"}) as http:
                            async with http.ws_connect(url+"/v1/ws") as ws:
                                await ws.receive_json()
                                await ws.send_json({"type": "start"})
                                await asyncio.sleep(.2)
                                self.assertTrue(all(not task.done() for task in server.tasks))
                                for _ in range(13):
                                    await ws.send_bytes(np.full(FRAME, 1000, dtype="<i2").tobytes())
                                async def receive_audio():
                                    while True:
                                        event = await ws.receive()
                                        if event.type == 2 and np.frombuffer(event.data, dtype="<i2").max() > 900:
                                            return
                                await asyncio.wait_for(receive_audio(), 3)
                    finally:
                        await runner.cleanup()
                asyncio.run(run())
        finally:
            previous.close()
            asyncio.set_event_loop(None)


class Transport(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.server = BridgeServer(Path(self.tmp.name), "TEST", True)
        self.runner = web.AppRunner(self.server.app())
        await self.runner.setup()
        site = web.TCPSite(self.runner, "127.0.0.1", 0)
        await site.start()
        self.url = "http://127.0.0.1:" + str(site._server.sockets[0].getsockname()[1])
        self.http = ClientSession(headers={"Authorization": "Bearer TEST"})

    async def asyncTearDown(self):
        await self.http.close()
        await self.runner.cleanup()
        self.tmp.cleanup()

    async def test_auth_audio_roundtrip_and_disconnect(self):
        async with ClientSession() as outsider:
            async with outsider.get(self.url+"/v1/jobs/missing") as r:
                self.assertEqual(r.status, 401)
        async with self.http.ws_connect(self.url+"/v1/ws") as ws:
            self.assertEqual((await ws.receive_json())["protocol"], 1)
            await ws.send_json({"type": "start"})
            while True:
                message = await ws.receive()
                if message.type == 1 and json.loads(message.data).get("running"): break
            samples = np.arange(FRAME, dtype="<i2")
            for _ in range(13): await ws.send_bytes(samples.tobytes())
            output = []
            for _ in range(30):
                m = await asyncio.wait_for(ws.receive(), 2)
                if m.type == 2:
                    output.append(np.frombuffer(m.data, dtype="<i2"))
                    if len(output) == 13: break
            self.assertEqual(len(output), 13)
            self.assertGreater(max(int(a.max()) for a in output), 900)
        await asyncio.sleep(.05)
        self.assertFalse(self.server.running)

    async def test_upload_file_access_and_single_owner(self):
        async with self.http.post(self.url+"/v1/uploads", data=b"audio") as r:
            name = (await r.json())["file"]
        async with self.http.get(self.url+"/v1/files/"+name) as r:
            self.assertEqual(r.status, 404)
        async with self.http.ws_connect(self.url+"/v1/ws") as first:
            await first.receive_json()
            async with self.http.ws_connect(self.url+"/v1/ws") as second:
                self.assertEqual((await second.receive_json())["code"], "busy")

    async def test_noise_switch_updates_runtime_override(self):
        class Engine:
            voice_id, profile = "voice", ""
            settings = {}
            overrides = {}
            def select(self, voice, profile, patch): self.settings = patch
        self.server.engine = Engine()
        self.server.diagnostic = False
        for enabled in (True, False):
            result = await self.server.command({"type": "settings", "patch": {"I_noise_reduce": enabled}})
            self.assertIs(result["settings"]["I_noise_reduce"], enabled)
            self.assertIs(self.server.engine.overrides["I_noise_reduce"], enabled)

    async def test_monitor_control_switches_device_and_closes_old_stream(self):
        from unittest.mock import patch
        class Monitor:
            def __init__(self, device, rate, frame): self.device, self.closed = device, False
            def start(self): pass
            def stop(self): pass
            def close(self): self.closed = True
            def clear(self): pass
            def write(self, pcm): pass
        with patch("pc_bridge.pc_monitor.PcMonitor", Monitor):
            await self.server.command({"type": "monitor", "enabled": True, "device": ""})
            first = self.server.output
            self.assertIsNone(first.device)
            await self.server.command({"type": "monitor", "enabled": True, "device": "headphones"})
            self.assertTrue(first.closed)
            self.assertEqual(self.server.snapshot()["pc_monitor"], {"enabled": True, "device": "headphones"})
            second = self.server.output
            await self.server.command({"type": "monitor", "enabled": False})
            self.assertTrue(second.closed)
            self.assertIsNone(self.server.output)
        with self.assertRaises(ValueError):
            await self.server.command({"type": "monitor", "enabled": "false"})

    async def test_command_error_keeps_request_id(self):
        async with self.http.ws_connect(self.url+"/v1/ws") as ws:
            self.assertEqual((await ws.receive_json())["type"], "welcome")
            await ws.send_json({"type": "select", "voice": "missing", "request_id": "loading-1"})
            for _ in range(30):
                event = await asyncio.wait_for(ws.receive(), 2)
                if event.type == 1:
                    data = json.loads(event.data)
                    if data.get("type") == "error":
                        self.assertEqual(data["request_id"], "loading-1")
                        break
            else:
                self.fail("no correlated command error")

    async def test_malformed_commands_do_not_drop_session(self):
        async with self.http.ws_connect(self.url+"/v1/ws") as ws:
            await ws.receive_json()
            for payload in ([], None, 3, "bad", {"type": []}):
                await ws.send_json(payload)
                for _ in range(50):
                    event = await asyncio.wait_for(ws.receive(), 2)
                    if event.type == 1 and json.loads(event.data).get("type") == "error":
                        break
                else: self.fail("invalid command did not return an error")
            await ws.send_json({"type": "ping", "request_id": "after-invalid"})
            for _ in range(50):
                event = await asyncio.wait_for(ws.receive(), 2)
                if event.type == 1 and json.loads(event.data).get("request_id") == "after-invalid": break
            else: self.fail("session stopped after invalid commands")

    async def test_stop_during_model_load_is_not_undone(self):
        import threading
        started, release = threading.Event(), threading.Event()
        class Engine:
            voice_id, profile, settings, stream = "old", "", {}, True
            def select(self, *args): started.set(); release.wait(3)
        self.server.engine = Engine()
        self.server.diagnostic = False
        self.server.running = True
        load = asyncio.create_task(self.server.command({"type": "select", "voice": "next"}))
        await asyncio.to_thread(started.wait, 2)
        await self.server.command({"type": "stop"})
        release.set()
        await load
        self.assertFalse(self.server.running)

    async def test_file_conversion_never_restarts_microphone(self):
        class Engine:
            voice_id, profile, settings, stream, block_samples = "a", "", {}, True, 12000
            def select(self, voice, profile="", patch=None): self.voice_id = voice
            def process(self, pcm): return pcm.copy()
        from unittest.mock import patch
        self.server.engine = Engine()
        self.server.diagnostic = False
        self.server.catalog.models = {"a": {"name": "A"}, "b": {"name": "B"}}
        self.server.running = True
        job = {"id": "stopped", "state": "queued", "results": [], "cancel": False}
        self.server.jobs[job["id"]] = job
        with patch("pc_bridge.server.decode", return_value=np.ones(24000, dtype=np.float32)*.1):
            await self.server.convert(job, Path(self.tmp.name)/"test.input", ["b"], 0)
        self.assertFalse(self.server.running)
        self.assertFalse(self.server.job_active())
        self.assertEqual(self.server.engine.voice_id, "a")
        self.assertEqual(job["state"], "done")

    async def test_stopped_generation_does_not_reprocess_late_input(self):
        from unittest.mock import Mock
        self.server.engine.process = Mock(side_effect=AssertionError("stale input reached engine"))
        self.server.running = True
        await asyncio.sleep(.02)
        await self.server.command({"type": "stop"})
        for _ in range(13): self.server.input.put_nowait(np.ones(FRAME, dtype=np.float32))
        await asyncio.sleep(.08)
        self.server.engine.process.assert_not_called()

    async def test_health_and_unknown_job(self):
        async with self.http.get(self.url+"/v1/health") as response:
            data = await response.json()
            self.assertTrue(data["workers_ok"])
            self.assertEqual(data["session_id"], self.server.session_id)
        async with self.http.get(self.url+"/v1/jobs/missing") as response:
            self.assertEqual(response.status, 404)

    async def test_closed_audio_transport_does_not_kill_worker(self):
        class ClosingSocket:
            closed = False
            async def send_bytes(self, data):
                raise ConnectionResetError("Cannot write to closing transport")
            async def close(self):
                self.closed = True

        old = ClosingSocket()
        self.server.owner = old
        await asyncio.sleep(.08)
        self.assertTrue(all(not task.done() for task in self.server.tasks),
                        "disconnect killed a bridge background worker")
        self.server.owner = None
        async with self.http.ws_connect(self.url+"/v1/ws") as ws:
            await ws.receive_json()
            await ws.send_json({"type": "start"})
            while True:
                event = await ws.receive()
                if event.type == 1 and json.loads(event.data).get("running"):
                    break
            for _ in range(13):
                await ws.send_bytes(np.full(FRAME, 1000, dtype="<i2").tobytes())
            for _ in range(40):
                event = await asyncio.wait_for(ws.receive(), 2)
                if event.type == 2 and np.frombuffer(event.data, dtype="<i2").max() > 900:
                    break
            else:
                self.fail("audio did not recover after reconnect")

    async def test_closed_status_transport_does_not_kill_worker(self):
        class ClosingSocket:
            closed = False
            async def send_bytes(self, data):
                pass
            async def send_json(self, data):
                raise ConnectionResetError("Cannot write to closing transport")
            async def close(self):
                self.closed = True

        self.server.owner = ClosingSocket()
        await asyncio.sleep(1.1)
        self.assertTrue(all(not task.done() for task in self.server.tasks))
        self.server.owner = None

    async def test_fractional_network_frames_keep_exact_audio_length(self):
        async with self.http.ws_connect(self.url+"/v1/ws") as ws:
            await ws.receive_json()
            await ws.send_json({"type": "start"})
            while True:
                event = await ws.receive()
                if event.type == 1 and json.loads(event.data).get("running"): break
            for _ in range(26):
                await ws.send_bytes(np.full(FRAME, 1000, dtype="<i2").tobytes())
            received = []
            for _ in range(40):
                event = await asyncio.wait_for(ws.receive(), 2)
                if event.type == 2:
                    pcm = np.frombuffer(event.data, dtype="<i2")
                    if pcm.max() > 100: received.append(pcm)
                    if len(received) == 25: break
            self.assertEqual(sum(map(len, received)), 24000)
            self.assertTrue(all(np.all(chunk >= 998) for chunk in received))

    async def test_conversion_cancellation_and_voice_restore(self):
        class FakeEngine:
            voice_id = "a"
            profile = "custom"
            settings = {"pitch": 3}
            block_samples = 12000
            stream = True
            def select(self, voice, profile="", patch=None):
                self.voice_id, self.profile, self.settings = voice, profile, patch or {}
            def process(self, pcm): return pcm.copy()
        self.server.diagnostic = False
        self.server.engine = FakeEngine()
        self.server.catalog.models = {"a": {"name": "A"}, "b": {"name": "B"}}
        self.server.running = False
        from unittest.mock import patch
        job = {"id": "convert", "state": "queued", "results": [], "progress": 0, "cancel": False}
        with patch("pc_bridge.server.decode", return_value=np.ones(24000, dtype=np.float32)*.1):
            await self.server.convert(job, Path(self.tmp.name)/"test.input", ["b"], 7)
        self.assertEqual(job["state"], "done")
        self.assertEqual(job["results"][0]["voice"], "b")
        self.assertEqual(self.server.engine.voice_id, "a")
        self.assertEqual(self.server.engine.profile, "custom")
        self.assertEqual(self.server.engine.settings, {"pitch":3})
        job.update(cancel=True, results=[])
        with patch("pc_bridge.server.decode", return_value=np.zeros(24000, dtype=np.float32)):
            await self.server.convert(job, Path(self.tmp.name)/"test.input", ["b"], 0)
        self.assertEqual(job["state"], "cancelled")
        self.assertEqual(job["results"], [])


if __name__ == "__main__":
    unittest.main()

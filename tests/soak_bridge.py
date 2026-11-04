"""Opt-in silent real RVC soak: isolated network environment, repeated sessions."""
import argparse
import asyncio
import json
import sys
import tempfile
import time
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import numpy as np
from aiohttp import ClientSession, web, WSMsgType
from pc_bridge.server import BridgeServer, RATE, FRAME


async def run(args):
    with tempfile.TemporaryDirectory(prefix="soak-", dir=args.output.parent) as work:
        server = BridgeServer(args.root, "SOAK", work=work, input_denoise=True, desktop_process=True)
        runner = web.AppRunner(server.app())
        await runner.setup()
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        url = "http://127.0.0.1:" + str(site._server.sockets[0].getsockname()[1])
        report = {"sessions": [], "elapsed_s": 0, "output_enabled": False}
        started = time.monotonic()
        try:
            async with ClientSession(headers={"Authorization": "Bearer SOAK"}) as http:
                for number in range(args.sessions):
                    async with http.ws_connect(url+"/v1/ws") as ws:
                        welcome = await ws.receive_json()
                        voice = next(v for v in welcome["voices"] if v["name"] == args.voice)
                        async def command(message):
                            message["request_id"] = str(time.monotonic_ns())
                            await ws.send_json(message)
                            while True:
                                event = await asyncio.wait_for(ws.receive(), 120)
                                if event.type == WSMsgType.TEXT:
                                    value = json.loads(event.data)
                                    if value.get("type") == "error": raise RuntimeError(value)
                                    if value.get("request_id") == message["request_id"]: return value
                        if not server.engine.voice_id:
                            await command({"type": "select", "voice": voice["id"]})
                        await command({"type": "settings", "patch": {"block_time": args.block}})
                        await command({"type": "start"})
                        metrics = {"sent_frames": 0, "received_frames": 0, "nonzero_frames": 0, "max_proc_ms": 0}
                        async def receive():
                            async for event in ws:
                                if event.type == WSMsgType.BINARY:
                                    assert len(event.data) == FRAME*2
                                    metrics["received_frames"] += 1
                                    if np.max(np.abs(np.frombuffer(event.data, dtype="<i2").astype(np.int32))) > 10:
                                        metrics["nonzero_frames"] += 1
                                elif event.type == WSMsgType.TEXT:
                                    status = json.loads(event.data)
                                    if status.get("type") == "error": raise RuntimeError(status)
                                    metrics["max_proc_ms"] = max(metrics["max_proc_ms"], status.get("proc_ms", 0))
                        receiver = asyncio.create_task(receive())
                        clock = time.monotonic()
                        for frame in range(args.seconds*50):
                            samples = np.sin(2*np.pi*220*(np.arange(FRAME)+frame*FRAME)/RATE)*5000
                            await ws.send_bytes(samples.astype("<i2").tobytes())
                            metrics["sent_frames"] += 1
                            await asyncio.sleep(max(0, clock+(frame+1)*.02-time.monotonic()))
                            if receiver.done(): await receiver
                        await asyncio.sleep(args.block + .5)
                        receiver.cancel()
                        await asyncio.gather(receiver, return_exceptions=True)
                        assert metrics["nonzero_frames"] > args.seconds*25, metrics
                        assert server.drops == 0, server.drops
                        assert all(not task.done() for task in server.tasks)
                        report["sessions"].append(metrics)
                        print("SESSION_OK", number+1, metrics, flush=True)
                    await asyncio.sleep(.2)
                    assert not server.running
                report["elapsed_s"] = round(time.monotonic()-started, 2)
                report["drops"] = server.drops
                report["passed"] = True
        finally:
            await runner.cleanup()
            args.output.write_text(json.dumps(report, indent=2), encoding="utf-8")


if __name__ == "__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--root", type=Path, required=True)
    p.add_argument("--voice", default="Serika_ZH")
    p.add_argument("--seconds", type=int, default=60)
    p.add_argument("--sessions", type=int, default=5)
    p.add_argument("--block", type=float, default=.25)
    p.add_argument("--output", type=Path, required=True)
    asyncio.run(run(p.parse_args()))

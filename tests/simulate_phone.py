"""Real v1 WebSocket smoke test (no DSP)."""
from __future__ import annotations
import argparse
import asyncio
import sys
import wave
from pathlib import Path
import numpy as np
from aiohttp import ClientSession, WSMsgType


async def run(args):
    sr, frame = 48000, 960
    tone = (np.sin(2*np.pi*220*np.arange(sr*args.duration)/sr)*10000).astype("<i2")
    output = []
    async with ClientSession(headers={"Authorization": "Bearer "+args.token}) as http:
        async with http.ws_connect(args.host.rstrip('/')+"/v1/ws") as ws:
            welcome = await ws.receive_json()
            assert welcome["protocol"] == 1
            if args.voice:
                await ws.send_json({"type": "select", "voice": args.voice})
                while (await ws.receive_json()).get("type") != "status": pass
            await ws.send_json({"type": "start"})
            async def receive():
                async for m in ws:
                    if m.type == WSMsgType.BINARY: output.append(m.data)
                    elif m.type == WSMsgType.TEXT and '"error"' in m.data: raise RuntimeError(m.data)
            receiver = asyncio.create_task(receive())
            for k in range(0, len(tone), frame):
                await ws.send_bytes(tone[k:k+frame].tobytes())
                await asyncio.sleep(.02)
            await asyncio.sleep(.75)
            receiver.cancel()
            await asyncio.gather(receiver, return_exceptions=True)
    assert output, "no audio returned"
    with wave.open(str(args.out), "wb") as f:
        f.setparams((1,2,sr,0,"NONE","not compressed")); f.writeframes(b"".join(output))
    print("received_frames:",len(output),"output:",args.out)


if __name__ == "__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--host", default="http://127.0.0.1:8787")
    p.add_argument("--token", required=True)
    p.add_argument("--voice")
    p.add_argument("--duration", type=int, default=3)
    p.add_argument("--out", type=Path, required=True)
    asyncio.run(run(p.parse_args()))

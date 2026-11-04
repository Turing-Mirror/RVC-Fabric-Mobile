"""Opt-in real Runtime integration: select, convert, compare and download."""
import argparse
import asyncio
import io
import json
import sys
import tempfile
import wave
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import numpy as np
from aiohttp import ClientSession, web, WSMsgType
from pc_bridge.server import BridgeServer


async def run(root, desktop_process=False):
    with tempfile.TemporaryDirectory(prefix="rvc-mobile-") as tmp:
        server = BridgeServer(root, "INTEGRATION", work=tmp, desktop_process=desktop_process)
        runner = web.AppRunner(server.app())
        await runner.setup()
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        url = "http://127.0.0.1:"+str(site._server.sockets[0].getsockname()[1])
        try:
            async with ClientSession(headers={"Authorization": "Bearer INTEGRATION"}) as http:
                async with http.ws_connect(url+"/v1/ws") as ws:
                    welcome = await ws.receive_json()
                    choices = [next(v for v in welcome["voices"] if v["name"] == name) for name in ("Serika_ZH", "Serika_JP")]
                    assert len(choices) == 2
                    print("catalog", len(welcome["voices"]), "clips", len(welcome["clips"]), flush=True)
                    await ws.send_json({"type":"select", "voice":choices[0]["id"]})
                    while True:
                        event = await ws.receive()
                        if event.type != WSMsgType.TEXT: continue
                        m = json.loads(event.data)
                        if m.get("type")=="error": raise RuntimeError(m)
                        if m.get("voice")==choices[0]["id"]: break
                    await ws.send_json({"type":"start", "request_id":"live-start"})
                    while True:
                        event = await ws.receive()
                        if event.type != WSMsgType.TEXT: continue
                        m = json.loads(event.data)
                        if m.get("type") == "error": raise RuntimeError(m)
                        if m.get("request_id") == "live-start" and m.get("running"): break
                    for _ in range(13):
                        await ws.send_bytes((np.sin(2*np.pi*220*np.arange(960)/48000)*10000).astype("<i2").tobytes())
                    active = False
                    for _ in range(120):
                        event = await asyncio.wait_for(ws.receive(), 30)
                        if event.type == WSMsgType.BINARY and np.max(np.abs(np.frombuffer(event.data,dtype="<i2")))>10:
                            active=True; break
                    assert active, "real RVC audio was not returned over WebSocket"
                    await ws.send_json({"type":"stop"})
                    pcm = (np.sin(2*np.pi*220*np.arange(24000)/48000)*10000).astype("<i2")
                    wav = io.BytesIO()
                    with wave.open(wav,"wb") as f:
                        f.setparams((1,2,48000,0,"NONE","not compressed")); f.writeframes(pcm.tobytes())
                    async with http.post(url+"/v1/uploads",data=wav.getvalue()) as response:
                        upload=(await response.json())["file"]
                    async with http.post(url+"/v1/jobs",json={"file":upload,"voices":[v["id"] for v in choices],"pitch":2}) as response:
                        job=(await response.json())["id"]
                    for _ in range(360):
                        await asyncio.sleep(1)
                        async with http.get(url+"/v1/jobs/"+job) as response: status=await response.json()
                        if status["state"] not in ("queued","running"): break
                    assert status["state"]=="done", status
                    assert len(status["results"])==2, status
                    for result in status["results"]:
                        async with http.get(url+"/v1/files/"+result["file"]) as response:
                            audio=await response.read()
                            assert response.status==200
                            with wave.open(io.BytesIO(audio)) as f:
                                assert f.getframerate()==48000 and f.getnframes()==24000
                    print("WORKFLOW_OK", json.dumps(status, ensure_ascii=True), flush=True)
        finally:
            await runner.cleanup()


if __name__=="__main__":
    p=argparse.ArgumentParser(); p.add_argument("--root",type=Path,required=True)
    p.add_argument("--desktop-process", action="store_true")
    args = p.parse_args()
    asyncio.run(run(args.root, args.desktop_process))

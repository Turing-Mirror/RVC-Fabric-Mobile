"""Silent UI-only fixture. No real models, audio devices or microphone injection.

Run with --root <project-local-directory>, then connect emulator to 10.0.2.2:8788,
pairing code UI-TEST. Test voices and devices are explicitly named as fixtures.
"""
import argparse
import sys
import time
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import numpy as np
from aiohttp import web
import pc_bridge.server as bridge


class FixtureEngine:
    def __init__(self):
        self.voice_id, self.profile = "", ""
        self.settings, self.overrides = {}, {}
        self.stream = None
        self.block_samples = 12000

    def select(self, voice, profile="", patch=None):
        time.sleep(3)
        self.voice_id, self.profile = voice, profile or "__default__"
        self.settings = {"pitch": 0, "formant": 0, "out_gain_db": 0, "index_rate": 0,
                         "block_time": .25, "I_noise_reduce": False} | (patch or {}) | self.overrides
        self.stream = True

    def reset(self): pass
    def process(self, pcm): return np.asarray(pcm, dtype=np.float32)


class SilentMonitor:
    def clear(self): pass
    def write(self, pcm): pass
    def stop(self): pass
    def close(self): pass


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, required=True)
    args = parser.parse_args()
    server = bridge.BridgeServer(args.root, "UI-TEST")
    server.engine = FixtureEngine()
    server.catalog.models = {f"voice-{i:03}": {"id": f"voice-{i:03}", "name": f"测试音色 {i:03}",
        "profiles": [{"id": "__default__", "name": "Default"}, {"id": "soft", "name": "测试预设"}],
        "side": {}, "path": "UI_FIXTURE_ONLY", "index": ""} for i in range(1, 148)}
    server.catalog.clips = {f"clip-{i:02}": {"id": f"clip-{i:02}", "name": f"测试片段 {i:02}",
        "path": str(args.root/"fixture.wav"), "volume": 1, "looped": False} for i in range(1, 24)}
    server.catalog.refresh = lambda: None
    bridge.decode = lambda *args: np.zeros(24000, dtype=np.float32)
    server.output_devices = lambda: [{"id": f"fixture-device-{i:02}", "name": f"测试输出 {i:02}", "host": "UI TEST", "default": i == 1}
                                     for i in range(1, 24)]
    async def monitor(enabled, device=None):
        server.output = SilentMonitor() if enabled else None
        server.output_device = device or ""
    server.set_monitor = monitor
    print("SILENT UI FIXTURE: no real RVC, audio devices or injection", flush=True)
    web.run_app(server.app(), host="127.0.0.1", port=8788)


if __name__ == "__main__": main()

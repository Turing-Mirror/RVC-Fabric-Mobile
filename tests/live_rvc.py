"""Opt-in verification against an installed desktop Runtime and a real voice."""
import argparse
import sys
import faulthandler
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import numpy as np
from pc_bridge.catalog import Catalog
from pc_bridge.engine_rvc import RvcEngine

def main():
    faulthandler.dump_traceback_later(60, repeat=True)
    p = argparse.ArgumentParser()
    p.add_argument("--root", type=Path, required=True)
    p.add_argument("--voice", default="Serika_ZH")
    p.add_argument("--input-denoise", action="store_true")
    args = p.parse_args()
    catalog = Catalog(args.root)
    print("catalog", len(catalog.models), flush=True)
    voice = next(v for v in catalog.voices() if v["name"] == args.voice)
    engine = RvcEngine(catalog, overrides={"I_noise_reduce": True} if args.input_denoise else None)
    print("loading", voice["name"], flush=True)
    engine.select(voice["id"], "", {"pitch": 0, "f0method": "rmvpe", "index_rate": 0, "block_time": 0.25})
    n = engine.block_samples
    x = (0.2*np.sin(2*np.pi*220*np.arange(n)/48000)).astype(np.float32)
    for _ in range(3):
        output = engine.process(x)
        assert len(output) == n
        assert np.isfinite(output).all()
    assert bool(engine.stream.gui_config.I_noise_reduce) == args.input_denoise
    print("RVC_OK", voice["name"], "input_denoise", engine.stream.gui_config.I_noise_reduce,
          "frames", n, "peak", float(np.max(np.abs(output))))

if __name__ == "__main__": main()

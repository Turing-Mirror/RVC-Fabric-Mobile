from __future__ import annotations
import os
import sys
import time
import numpy as np


class RvcEngine:
    """Desktop RVC/SOLA/FX with network audio instead of a soundcard."""
    def __init__(self, catalog, sample_rate=48000, overrides=None):
        self.catalog, self.sr = catalog, sample_rate
        self.voice_id, self.profile = "", ""
        self.stream = self.rvc = self.config = None
        self.settings = {}
        self.overrides = dict(overrides or {})

    def _imports(self):
        if self.config is not None:
            return
        sys.path.insert(0, str(self.catalog.root))
        os.chdir(self.catalog.root)
        previous = sys.argv
        try:
            sys.argv = [previous[0]]
            from configs.config import Config
            self.config = Config()
        finally:
            sys.argv = previous

    def select(self, voice, profile="", patch=None):
        self._imports()
        from infer.lib.rtrvc import RVC
        from tools.realtime_block import OfflineStream, settings_from_config
        import torch
        torch.set_grad_enabled(False)
        model = self.catalog.models[voice]
        cfg = self.catalog.settings(voice, profile)
        cfg.update(patch or {})
        cfg.update(self.overrides)
        cfg.update(sr_type="sr_device", dsp_enabled=False)
        rvc = RVC(float(cfg.get("pitch", 0)), float(cfg.get("formant", 0)),
                  model["path"], model["index"], float(cfg.get("index_rate", 0)),
                  1, None, None, self.config, last_rvc=self.rvc)
        if not getattr(rvc, "tgt_sr", 0) or getattr(rvc, "net_g", None) is None:
            raise RuntimeError("model_load_failed")
        stream = OfflineStream(rvc, settings_from_config(cfg, self.sr), self.config)
        if getattr(self.config, "dml", False):
            stream._dml = True
            stream._io_device = torch.device("cpu")
            from tools.realtime_block import build_stream
            build_stream(stream)
        # Compile/prime inference before acknowledging selection. Otherwise the
        # first microphone block can spend seconds warming GPU kernels while
        # live input accumulates and overflows its bounded queue.
        n = int(stream.block_frame)
        warmup = (0.02*np.sin(2*np.pi*220*np.arange(n)/self.sr)).astype(np.float32)
        stream.feed(warmup)
        from tools.realtime_block import build_stream
        build_stream(stream)
        self.rvc, self.stream = rvc, stream
        resolved_profile = profile or str(model["side"].get("active_profile") or "")
        self.voice_id, self.profile, self.settings = voice, resolved_profile, cfg

    @property
    def block_samples(self):
        return int(self.stream.block_frame) if self.stream else self.sr // 4

    def process(self, samples):
        if self.stream is None:
            raise RuntimeError("select_voice_first")
        import torch
        torch.set_grad_enabled(False)
        started = time.perf_counter()
        result = self.stream.feed(samples)
        self.stream.last_infer_ms = (time.perf_counter() - started) * 1000
        return np.asarray(result, dtype=np.float32)

    def reset(self):
        if self.stream:
            from tools.realtime_block import build_stream
            build_stream(self.stream)


class PassthroughEngine:
    """Explicit diagnostic mode, never presented as an RVC voice."""
    voice_id = "passthrough"
    profile = ""
    settings = {}
    def __init__(self, sample_rate=48000):
        self.block_samples = sample_rate // 4

    def process(self, samples):
        return samples.copy()

    def reset(self):
        pass

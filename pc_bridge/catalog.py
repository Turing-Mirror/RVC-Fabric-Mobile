"""Read desktop libraries without rewriting the user's desktop settings."""
from __future__ import annotations
import hashlib
import json
from pathlib import Path


def read_json(path, default=None):
    try:
        return json.loads(Path(path).read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        return {} if default is None else default


def stable_id(path):
    return hashlib.sha256(str(Path(path).resolve()).encode()).hexdigest()[:24]


class Catalog:
    def __init__(self, root):
        self.root = Path(root).resolve()
        self.models, self.clips = {}, {}
        self.refresh()

    def refresh(self):
        cfg = read_json(self.root / "User_Data/app_config.json")
        roots = [self.root / "User_Data/models", self.root / "assets/weights"]
        if cfg.get("train_output_dir"):
            roots.append(Path(cfg["train_output_dir"]))
        self.models = {}
        seen_files = set()
        for folder in roots:
            if not folder.is_dir():
                continue
            for pth in sorted(folder.rglob("*.pth")):
                identity = str(pth.resolve()).casefold()
                if identity in seen_files:
                    continue
                if any(p.startswith(".") for p in pth.relative_to(folder).parts):
                    continue
                side = read_json(pth.parent / "config.json")
                idx = Path(str(side.get("index") or ""))
                if not idx.is_absolute():
                    idx = pth.parent / idx
                if not idx.is_file():
                    idx = next(iter(sorted(pth.parent.glob("*.index"))), None)
                profiles = [{"id": "__default__", "name": "Default"}]
                profiles.extend({"id": p.stem, "name": read_json(p).get("name", p.stem)}
                                for p in sorted((pth.parent / "profiles").glob("*.tmvp")))
                key = stable_id(pth)
                self.models[key] = {"id": key, "name": side.get("name") or pth.stem,
                                    "path": str(pth.resolve()), "index": str(idx) if idx else "",
                                    "profiles": profiles, "side": side}
                seen_files.add(identity)
        lib = read_json(self.root / "User_Data/audio/library.json")
        assets = {a["id"]: a for a in lib.get("assets", [])}
        self.clips = {}
        for entry in lib.get("entries", []):
            path = Path(assets.get(entry.get("asset_id"), {}).get("path", ""))
            if not path.is_absolute():
                path = self.root / path
            if path.is_file() and not entry.get("excluded", False):
                self.clips[str(entry["id"])] = {**entry, "path": str(path)}

    def voices(self):
        return [{k: m[k] for k in ("id", "name", "profiles")} for m in self.models.values()]

    def audio(self):
        return [{k: c.get(k) for k in ("id", "name", "number", "volume", "looped")}
                for c in self.clips.values()]

    def settings(self, voice, profile=""):
        model = self.models[voice]
        cfg = read_json(self.root / "User_Data/app_config.json")
        cfg.update(pitch=0, formant=0, index_rate=0.0, rms_mix_rate=0.5,
                   dsp_enabled=False, sr_type="sr_device", f0method="rmvpe")
        cfg.update({k: v for k, v in model["side"].items()
                    if isinstance(v, (bool, int, float, str, list))})
        selected = profile or str(model["side"].get("active_profile") or "")
        if selected == "__default__":
            selected = ""
        if selected:
            if selected not in {p["id"] for p in model["profiles"]}:
                raise ValueError("unknown_profile")
            data = read_json(Path(model["path"]).parent / "profiles" / (selected + ".tmvp"))
            for group in ("voice", "fx", "perf"):
                cfg.update({k: v for k, v in data.get(group, {}).items() if v is not None and v != ""})
        cfg.update(dsp_enabled=False, sr_type="sr_device")
        if cfg.get("f0method") == "harvest":
            cfg["f0method"] = "rmvpe"
        return cfg

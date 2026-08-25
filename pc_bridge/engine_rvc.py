from __future__ import annotations

from pathlib import Path

RVC_FABRIC_CANDIDATES = [
    Path(__file__).resolve().parent.parent.parent / "RVC-Fabric",
]


class RvcEngineUnavailable(RuntimeError):
    pass


class RvcEngine:
    def __init__(self, sample_rate: int, root: Path | None = None):
        self.sr = sample_rate
        self.root = root or next((p for p in RVC_FABRIC_CANDIDATES if p.is_dir()), None)
        if self.root is None:
            raise RvcEngineUnavailable("未找到 RVC-Fabric 目录")
        try:
            import sys

            sys.path.insert(0, str(self.root))
            from infer.lib.rtrvc import RVC  # noqa: F401
        except Exception as e:
            raise RvcEngineUnavailable(f"RVC-Fabric 引擎加载失败: {e}") from e
        raise RvcEngineUnavailable(
            "RVC 模型引擎适配尚未完成，请先使用 DSP 引擎验证链路"
        )

    def voices_payload(self) -> list[dict]:
        return []

    def set_voice(self, voice_id: str) -> bool:
        return False

    def process(self, block):
        raise NotImplementedError

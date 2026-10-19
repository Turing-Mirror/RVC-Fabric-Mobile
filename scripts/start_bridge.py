"""Launch with desktop's embedded Python, whose ._pth ignores PYTHONPATH."""
import argparse
import os
import subprocess
import sys
from pathlib import Path

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, required=True)
    args, extra = parser.parse_known_args()
    root = args.root.resolve()
    python = root / "Runtime/python.exe"
    if not python.is_file():
        parser.error("Desktop Runtime/python.exe not found")
    mobile = Path(__file__).resolve().parents[1]
    code = "import sys; sys.path.insert(0, " + repr(str(mobile)) + "); from pc_bridge.server import main; main()"
    return subprocess.call([str(python), "-u", "-c", code, "--root", str(root), *extra], cwd=mobile)

if __name__ == "__main__": sys.exit(main())

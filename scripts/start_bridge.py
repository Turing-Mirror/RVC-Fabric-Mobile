"""Launch an isolated modern network service and the desktop inference worker."""
import argparse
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
    network = mobile / ".local/bridge-venv/Scripts/python.exe"
    if not network.is_file():
        parser.error("Run scripts/setup_bridge.ps1 first")
    code = "import sys; sys.path.insert(0, " + repr(str(mobile)) + "); from pc_bridge.server import main; main()"
    if not any(arg in ("--token", "--token-file") or arg.startswith(("--token=", "--token-file=")) for arg in extra):
        extra += ["--token-file", str(mobile / ".local/pairing.token")]
    return subprocess.call([str(network), "-u", "-c", code, "--root", str(root), "--desktop-process", *extra], cwd=mobile)

if __name__ == "__main__": sys.exit(main())

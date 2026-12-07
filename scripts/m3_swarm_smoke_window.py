"""Run the official installed M3 smoke with its loopback ports drawn from the swarm window.

Used by scripts/m3_live_os_fault_matrix.py under live-slot.sh. The official smoke picks
random ports; here every reserved port comes from RS_FABRIC_SWARM_PORT_BASE .. +49, the
private 50-port window that live-slot.sh exports for the slot this process holds. The
smoke itself is not modified.
"""

import importlib.util
import os
import socket
import sys
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
SMOKE = SCRIPTS / "m3-installed-player-session-smoke.py"
WINDOW_SIZE = 50


def load_smoke():
    spec = importlib.util.spec_from_file_location("installed_m3_smoke_window", SMOKE)
    smoke = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = smoke
    sys.path.insert(0, str(SCRIPTS))
    spec.loader.exec_module(smoke)
    return smoke


def make_window_reserver(base):
    used = set()

    def reserve_window_port():
        for port in range(base, base + WINDOW_SIZE):
            if port in used:
                continue
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
                try:
                    probe.bind(("127.0.0.1", port))
                except OSError:
                    continue
            used.add(port)
            return port
        raise RuntimeError("swarm port window exhausted")

    return reserve_window_port


def main():
    raw_base = os.environ.get("RS_FABRIC_SWARM_PORT_BASE")
    if not raw_base or not raw_base.isdigit():
        raise SystemExit("RS_FABRIC_SWARM_PORT_BASE is required; run through live-slot.sh")
    smoke = load_smoke()
    smoke.reserve_port = make_window_reserver(int(raw_base))
    sys.argv = [str(SMOKE), *sys.argv[1:]]
    smoke.main()


if __name__ == "__main__":
    main()

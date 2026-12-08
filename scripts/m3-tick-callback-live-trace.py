#!/usr/bin/env python3
"""Run one live M3 Hybrid repeat-profile server with the tick-callback trace, then audit it.

This starts the same runtime command as the pinned repeat-with-Fabric-AFTER profile:
    <runtime> --m3-hybrid-server <fixture> 1 --offline-loopback --rust-player-action-repeat-with-fabric-after
on a disposable copy of a Fabric 1.20.1 server template. The Fabric side is built from this branch with the
opt-in trace (RS_FABRIC_M3_TEST_TICK_CALLBACK_TRACE=1). The fixed scenario (RS_FABRIC_M3_TEST_TICK_TRACE_SCENARIO=1)
places Glass at the repeat cells, a furnace, a hopper, a water source, a cow, a dropped item, and one
Overworld chunk ticket cycle (load, unload, reload). A Protocol 763 client joins, disconnects, and joins
again while the server keeps ticking for the hold period.

The RS-Fabric frontend, bridge, agent, world-authority library, Fabric API, and server jar are the pinned
artifacts, checked by hash before launch. The trace lives in a separate test-only Mod
(rs-fabric-m3-tick-trace-mod.jar), enabled by marker files in the disposable fixture. Limitations are
written into the report: no dimension travel is driven by this profile, and the grant ordinal is the
admitted tick ordinal observed at START_SERVER_TICK, not the Rust permit sequence.
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

from protocol763.wire import MAX_PROBE_TIMEOUT_SECONDS


def _load(filename: str, module_name: str):
    spec = importlib.util.spec_from_file_location(module_name, Path(__file__).with_name(filename))
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load helper {filename}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


action = _load("m3-persistent-rust-player-action-smoke.py", "m3_persistent_action_smoke")
time_smoke = action.time_smoke
audit = _load("m3-tick-callback-trace-audit.py", "m3_tick_callback_trace_audit")

LEVEL_NAME = "rs-fabric-tick-trace"
ENABLE_FILE = "rs-fabric-m3-tick-trace.enabled"
SCENARIO_FILE = "rs-fabric-m3-tick-trace.scenario"
PINNED_SHA256 = {
    "frontend": "782990a0ec8dfe71510fbe12854dd065ead75b9066c2073844e4f1627e9c0518",
    "bridge": "5f97b12a571bab46c6aa8879654f5bcbac8fff0fec3fb19edee459e2a0640100",
    "agent": "2ac437a56504474131da181ee1c597885fd596ac574867cf1a868ece32973b6f",
    "worldAuthority": "5b99b58acc40aadddcd9a4c5ecbd397e6727df667930fbca0fa119dc78973c4a",
    "serverJar": "3af73a9dc5a102e38147946360dd27d4d70bae7055bf91cf2151cd5d121b79e0",
    "fabricApi": "4197ff4fbdac13cffccd267c1bc59e9fbabb2b5683a9d5f8023f4b5ea16a1c1e",
}
USERNAME = "TickTraceProbe"
SERVER_PROPERTIES = {
    "allow-flight": "false", "allow-nether": "true", "broadcast-console-to-ops": "false",
    "broadcast-rcon-to-ops": "false", "difficulty": "peaceful", "enable-command-block": "false",
    "enable-jmx-monitoring": "false", "enable-query": "false", "enable-rcon": "false",
    "enable-status": "false", "enforce-secure-profile": "false", "enforce-whitelist": "false",
    "force-gamemode": "true", "gamemode": "survival", "generate-structures": "false",
    "generator-settings": "{}", "hardcore": "false", "hide-online-players": "false",
    "level-name": LEVEL_NAME, "level-seed": "0", "level-type": "minecraft\\:flat", "max-players": "2",
    "max-tick-time": "60000", "max-world-size": "29999984", "motd": "RS-Fabric M3 tick-callback trace",
    "network-compression-threshold": "256", "online-mode": "true", "op-permission-level": "4",
    "pvp": "false", "query.port": "0", "rate-limit": "0", "require-resource-pack": "false",
    "rcon.port": "0", "rcon.password": "", "resource-pack": "", "resource-pack-prompt": "",
    "resource-pack-sha1": "", "server-ip": "127.0.0.1", "server-port": "25565",
    "simulation-distance": "3", "spawn-animals": "false", "spawn-monsters": "false",
    "spawn-npcs": "false", "spawn-protection": "0", "sync-chunk-writes": "true",
    "text-filtering-config": "", "use-native-transport": "true", "view-distance": "3",
    "white-list": "false", "function-permission-level": "2", "initial-enabled-packs": "vanilla",
    "initial-disabled-packs": "", "player-idle-timeout": "0", "entity-broadcast-range-percentage": "100",
    "prevent-proxy-connections": "false", "broadcast-console-to-ops": "false",
}


def utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def prepare_fixture(template: Path, fixture: Path) -> None:
    if fixture.exists():
        raise FileExistsError(f"fixture directory already exists: {fixture}")
    shutil.copytree(template, fixture, symlinks=False)
    shutil.rmtree(fixture / ".fabric", ignore_errors=True)
    (fixture / ENABLE_FILE).write_text("tick-callback trace enabled by the live runner\n", encoding="utf-8")
    (fixture / SCENARIO_FILE).write_text("fixed live scenario enabled by the live runner\n", encoding="utf-8")
    properties = "\n".join(f"{key}={value}" for key, value in SERVER_PROPERTIES.items()) + "\n"
    (fixture / "server.properties").write_text(properties, encoding="utf-8")
    time_smoke.update_server_properties(fixture / "server.properties", time_smoke.reserve_port())


def login_client(run_dir: Path, number: int, port: int, timeout: float) -> dict:
    report_path = run_dir / f"client-{number}.json"
    log_path = run_dir / f"client-{number}.log"
    command = [
        sys.executable, str(Path(__file__).with_name("phase1-smoke.py")),
        "--host", "127.0.0.1", "--port", str(port),
        "--timeout", str(min(timeout, MAX_PROBE_TIMEOUT_SECONDS)),
        "--allow-variable-spawn", "--fabric-server-budget", "--allow-uncompressed",
        "--username", USERNAME, "--report", str(report_path),
    ]
    result = subprocess.run(command, capture_output=True, text=True, timeout=timeout + 60)
    log_path.write_text(result.stdout + result.stderr, encoding="utf-8")
    if result.returncode != 0:
        raise RuntimeError(f"Protocol 763 client {number} failed; see {log_path}")
    return json.loads(report_path.read_text(encoding="utf-8"))["login"]


def verify_pinned_artifacts(args: argparse.Namespace) -> dict[str, str]:
    """Refuse to start unless every pinned input has the reviewed hash."""
    checked = {
        "frontend": (args.template / "mods" / "rs-fabric-frontend-0.1.0.jar", PINNED_SHA256["frontend"]),
        "bridge": (args.artifacts / "rs-fabric-bridge.jar", PINNED_SHA256["bridge"]),
        "agent": (args.artifacts / "rs-fabric-frontend-agent.jar", PINNED_SHA256["agent"]),
        "worldAuthority": (args.artifacts / "librs-fabric-world-authority.so", PINNED_SHA256["worldAuthority"]),
        "serverJar": (args.template / "server.jar", PINNED_SHA256["serverJar"]),
        "fabricApi": (args.template / "mods" / "fabric-api-0.92.12+1.20.1.jar", PINNED_SHA256["fabricApi"]),
    }
    observed = {}
    for name, (path, expected) in checked.items():
        digest = time_smoke.sha256(path)
        if digest != expected:
            raise ValueError(f"pinned {name} artifact is not the reviewed file: {digest} != {expected}")
        observed[name] = digest
    return observed


def run(args: argparse.Namespace) -> dict:
    pinned = verify_pinned_artifacts(args)
    run_dir = args.evidence_directory / f"tick-callback-{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}"
    run_dir.mkdir(mode=0o700, parents=True)
    fixture = run_dir / "fixture"
    prepare_fixture(args.template, fixture)
    shutil.copy2(args.trace_mod, fixture / "mods" / "rs-fabric-m3-tick-trace-mod.jar")
    java_port = int((fixture / "server.properties").read_text().split("server-port=")[1].split()[0])
    rust_port = time_smoke.reserve_port()
    while rust_port == java_port:
        rust_port = time_smoke.reserve_port()
    temp, cache = run_dir / "tmp", run_dir / "xdg-cache"
    temp.mkdir(mode=0o700)
    cache.mkdir(mode=0o700)
    env = {
        "HOME": str(Path.home()), "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "TMPDIR": str(temp), "XDG_CACHE_HOME": str(cache),
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_JDK17_HOME": str(args.java_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(args.artifacts),
    }
    command = [str(args.runtime), "--m3-hybrid-server", str(fixture), "1", "--offline-loopback"]
    if args.profile == "repeat-with-fabric-after":
        command.append("--rust-player-action-repeat-with-fabric-after")
    log_path = run_dir / "server.log"
    clients = []
    with log_path.open("xb") as log:
        process = subprocess.Popen(command, cwd=fixture, env=env, stdin=subprocess.PIPE, stdout=log,
                                   stderr=subprocess.STDOUT, start_new_session=True)
        exit_code = None
        try:
            time_smoke.wait_for_log_marker(log_path, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ", process, args.timeout)
            time_smoke.wait_for_log_marker(log_path, "Done (", process, args.timeout)
            started = time.monotonic()
            clients.append({"number": 1, "login": login_client(run_dir, 1, rust_port, args.timeout),
                            "atSeconds": round(time.monotonic() - started, 1)})
            reconnect_at = args.reconnect_after
            while time.monotonic() - started < reconnect_at:
                time.sleep(0.5)
            clients.append({"number": 2, "login": login_client(run_dir, 2, rust_port, args.timeout),
                            "atSeconds": round(time.monotonic() - started, 1)})
            while time.monotonic() - started < args.hold_seconds:
                if process.poll() is not None:
                    raise RuntimeError(f"runtime exited during the hold with code {process.returncode}")
                time.sleep(0.5)
        finally:
            exit_code = action._stop(process, args.timeout)
    log_text = log_path.read_text(encoding="utf-8", errors="replace")
    try:
        report = audit.audit_text(
            log_text, require_scenario=True, minimum_grants=args.minimum_grants, rust_log=log_text,
        )
    except audit.AuditFailure as error:
        # Keep the failed verdict and its reason as evidence; the caller exits nonzero.
        report = {"result": "failed", "failure": str(error)}
    report.update({
        "capturedAtUtc": utc_now(),
        "runtimeExitCode": exit_code,
        "runtimeSha256": time_smoke.sha256(args.runtime),
        "pinnedArtifactSha256": pinned,
        "traceModSha256": time_smoke.sha256(fixture / "mods" / "rs-fabric-m3-tick-trace-mod.jar"),
        "profile": " ".join(["m3-hybrid-server 1 --offline-loopback"]
                            + (["--rust-player-action-repeat-with-fabric-after"]
                               if args.profile == "repeat-with-fabric-after" else [])),
        "pinnedRepeatProfileRunnable": args.profile == "repeat-with-fabric-after",
        "clients": clients,
        "holdSeconds": args.hold_seconds,
        "serverLog": str(log_path),
        "pinnedArtifactHashesChecked": True,
        "dimensionTravelDriven": False,
    })
    (run_dir / "tick-callback-audit.json").write_text(
        json.dumps(report, ensure_ascii=False, sort_keys=True, indent=2) + "\n", encoding="utf-8")
    shutil.rmtree(fixture / "world", ignore_errors=True)
    shutil.rmtree(fixture / LEVEL_NAME, ignore_errors=True)
    shutil.rmtree(fixture, ignore_errors=True)
    return report


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--template", type=Path, required=True)
    parser.add_argument("--artifacts", type=Path, required=True, help="pinned runtime artifact directory")
    parser.add_argument("--trace-mod", type=Path, required=True, help="built rs-fabric-m3-tick-trace-mod.jar")
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--evidence-directory", type=Path, required=True)
    parser.add_argument("--timeout", type=float, default=900.0)
    parser.add_argument("--hold-seconds", type=float, default=300.0)
    parser.add_argument("--reconnect-after", type=float, default=150.0)
    parser.add_argument("--minimum-grants", type=int, default=3000)
    parser.add_argument("--profile", choices=("plain", "repeat-with-fabric-after"), default="plain",
                        help="plain keeps the pinned frontend and the 2-file modpack check off the trace mod")
    args = parser.parse_args(argv)
    args.runtime = args.runtime.resolve(strict=True)
    args.template = args.template.resolve(strict=True)
    args.artifacts = args.artifacts.resolve(strict=True)
    args.trace_mod = args.trace_mod.resolve(strict=True)
    args.java_home = args.java_home.resolve(strict=True)
    args.evidence_directory = args.evidence_directory.expanduser().resolve()
    report = run(args)
    print(json.dumps({"result": report["result"], "grants": report.get("grants"),
                      "lastTickCounter": report.get("lastTickCounter"),
                      "failure": report.get("failure")}, sort_keys=True))
    return 0 if report["result"] == "passed" else 2


if __name__ == "__main__":
    raise SystemExit(main())

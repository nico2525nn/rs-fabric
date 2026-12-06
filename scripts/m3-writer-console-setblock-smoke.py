#!/usr/bin/env python3
"""Hand a Rust-owned block cell to Java when a server console setblock writes it.

One process breaks a Glass cell through the admitted Rust player-action path, so Rust commits
and persists the exact cell. After the client finishes, the same process runs `setblock` on
that cell from the server console. Tracked-cell admission must record one Java ownership
handoff (reason=tracked-cell-java-write) before the vanilla setter runs, and the write must not
be projected through the Rust action path. A fresh process must then read the console Stone
from the saved world. The action profile, artifact pins and client helpers are shared with
m3-persistent-rust-player-action-smoke.py.
"""

from __future__ import annotations

import argparse
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import uuid


def _load(name: str, module_name: str):
    path = Path(__file__).with_name(name)
    spec = importlib.util.spec_from_file_location(module_name, path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load smoke helper {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


action_smoke = _load("m3-persistent-rust-player-action-smoke.py", "m3_persistent_rust_player_action_smoke")
time_smoke = action_smoke.time_smoke

STONE_STATE_ID = 1
HANDOFF_MARKER = "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK"
TRACKED_HANDOFF_REASON = "reason=tracked-cell-java-write"
REFUSED_MARKERS = (
    "RS_FABRIC_M3_DIRECT_CHUNK_BLOCK_WRITE_REFUSED",
    "RS_FABRIC_M3_WORLD_TIME_JAVA_WRITE_BLOCKED",
    "RS_FABRIC_M3_PENDING_RUST_WORLD_CELL_WRITE_DENIED",
    "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_REJECTED",
)


def _readback_client(directory: Path, number: int, port: int, timeout: float, username: str, position, state_id):
    report_path = directory / f"client-{number}.json"
    log_path = directory / f"client-{number}.log"
    x, y, z = position
    command = [
        sys.executable,
        str(Path(action_smoke.__file__).with_name("phase1-smoke.py")),
        "--host", "127.0.0.1", "--port", str(port), "--timeout", str(action_smoke._client_timeout(timeout)),
        "--allow-variable-spawn",
        "--fabric-server-budget", "--allow-uncompressed",
        "--username", username, "--report", str(report_path),
        "--expect-block-in-chunk", f"{x},{y},{z}:{state_id}",
    ]
    result = subprocess.run(command, capture_output=True, text=True, timeout=timeout + 10)
    log_path.write_text(result.stdout + result.stderr, encoding="utf-8")
    if result.returncode != 0:
        raise RuntimeError(f"Protocol 763 readback client failed; see {log_path}")
    return json.loads(report_path.read_text(encoding="utf-8"))["login"]


def _wait_for_new_marker(log_path: Path, marker: str, before: int, process, timeout: float) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"runtime exited before a new {marker!r}; log={log_path}")
        if log_path.read_text(encoding="utf-8", errors="replace").count(marker) > before:
            return
        time.sleep(0.1)
    raise TimeoutError(f"runtime did not emit a new {marker!r}; log={log_path}")


def _run_server(
    runtime: Path,
    fixture: Path,
    artifacts: Path,
    java_home: Path,
    directory: Path,
    number: int,
    timeout: float,
    username: str,
    *,
    console_after_break: bool,
    readback_position=None,
    readback_state_id: int = 0,
) -> dict[str, object]:
    """Run one server process; break mode also sends one console setblock after the break."""
    java_port, rust_port = time_smoke.reserve_port(), time_smoke.reserve_port()
    while rust_port == java_port:
        rust_port = time_smoke.reserve_port()
    time_smoke.update_server_properties(fixture / "server.properties", java_port)
    log_path = directory / f"server-{number}.log"
    temp, cache = directory / f"tmp-{number}", directory / f"xdg-cache-{number}"
    temp.mkdir(mode=0o700)
    cache.mkdir(mode=0o700)
    environment = {
        "HOME": str(Path.home()), "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "TMPDIR": str(temp), "XDG_CACHE_HOME": str(cache),
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_JDK17_HOME": str(java_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(artifacts),
    }
    if console_after_break:
        command = action_smoke._server_command(runtime, fixture, action_once=True)
    else:
        # After a Java-owned handoff the repeat profile forces and verifies the canonical Java
        # participant at startup; the plain profile would reject it as an unknown owner.
        command = [str(runtime), "--m3-hybrid-server", str(fixture), "1", "--offline-loopback",
                   "--rust-player-action-repeat"]
    console_command = None
    with log_path.open("xb") as log:
        process = subprocess.Popen(
            command, cwd=fixture, env=environment, stdin=subprocess.PIPE, stdout=log,
            stderr=subprocess.STDOUT, start_new_session=True,
        )
        try:
            time_smoke.wait_for_log_marker(log_path, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ", process, timeout)
            time_smoke.wait_for_log_marker(log_path, "Done (", process, timeout)
            if console_after_break:
                client = action_smoke._client(directory, number, rust_port, timeout, username, None)
            else:
                client = _readback_client(
                    directory, number, rust_port, timeout, username, readback_position, readback_state_id
                )
            time.sleep(1)
            if console_after_break:
                action = client.get("playerAction")
                position = action.get("position") if isinstance(action, dict) else None
                if not isinstance(position, list) or len(position) != 3:
                    raise RuntimeError("break client did not report the exact action cell")
                x, y, z = position
                console_command = f"setblock {x} {y} {z} minecraft:stone"
                if process.stdin is None:
                    raise RuntimeError("runtime did not expose the Java server console")
                before = log_path.read_text(encoding="utf-8", errors="replace").count(HANDOFF_MARKER)
                process.stdin.write(console_command.encode() + b"\n")
                process.stdin.flush()
                _wait_for_new_marker(log_path, HANDOFF_MARKER, before, process, timeout)
                time.sleep(4)
        except BaseException as error:
            code = action_smoke._stop(process, timeout)
            raise RuntimeError(f"server run {number} failed (exit={code}, log={log_path}): {error}") from error
        exit_code = action_smoke._stop(process, timeout)
    return {
        "client": client,
        "log": log_path,
        "exitCode": exit_code,
        "logSha256": time_smoke.sha256(log_path),
        "consoleCommand": console_command,
    }


def run(args: argparse.Namespace) -> dict[str, object]:
    repository = Path(__file__).resolve().parents[1]
    if time_smoke.uncommitted_source_status(repository):
        raise ValueError("real-server verification requires committed runtime and script sources")
    runtime, template = args.runtime.resolve(strict=True), args.server_template.resolve(strict=True)
    artifacts, java_home = args.artifact_directory.resolve(strict=True), args.java_home.resolve(strict=True)
    evidence = args.evidence_directory.expanduser().resolve()
    if Path("/tmp") in (evidence, *evidence.parents):
        raise ValueError("M3 smoke output must remain off /tmp")
    expected = {
        "frontend": (template / "mods" / "rs-fabric-frontend-0.1.0.jar", time_smoke.FRONTEND_SHA256),
        "bridge": (artifacts / "rs-fabric-bridge.jar", time_smoke.BRIDGE_SHA256),
        "observerAgent": (artifacts / "rs-fabric-frontend-agent.jar", time_smoke.OBSERVER_AGENT_SHA256),
        "worldAuthorityAgent": (artifacts / "librs-fabric-world-authority.so", time_smoke.WORLD_AUTHORITY_AGENT_SHA256),
    }
    for name, (path, digest) in expected.items():
        if path.is_symlink() or not path.is_file() or time_smoke.sha256(path) != digest:
            raise ValueError(f"M3 {name} artifact is not the pinned profile artifact")
    evidence.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    directory = evidence / f"m3-console-setblock-{run_id}"
    directory.mkdir(mode=0o700)
    fixture = directory / "server"
    username = "M3Setblock" + run_id[:6]
    report_path = evidence / f"m3-console-setblock-{run_id}.json"
    report: dict[str, object] = {}
    try:
        shutil.copytree(template, fixture)
        level_name = next(
            line.split("=", 1)[1]
            for line in (fixture / "server.properties").read_text(encoding="utf-8").splitlines()
            if line.startswith("level-name=")
        )
        identity_path = fixture / level_name / ".rs-fabric-world-identity.json"
        console = _run_server(
            runtime, fixture, artifacts, java_home, directory, 1, args.timeout, username, console_after_break=True
        )
        identity = json.loads(identity_path.read_text(encoding="utf-8"))["world_id"]
        action = action_smoke.validate_action_run(
            console["log"].read_text(encoding="utf-8", errors="replace"), console["client"], identity
        )
        x, y, z = action["position"]
        log_text = console["log"].read_text(encoding="utf-8", errors="replace")
        if console["exitCode"] != 0:
            raise ValueError(f"console run exited with {console['exitCode']}")
        tracked = [line for line in log_text.splitlines() if HANDOFF_MARKER in line and TRACKED_HANDOFF_REASON in line]
        if len(tracked) != 1:
            raise ValueError("console setblock did not record exactly one tracked-cell Java handoff")
        refused = [marker for marker in REFUSED_MARKERS if marker in log_text]
        if refused:
            raise ValueError(f"console setblock produced refusal markers: {refused}")
        if log_text.count("RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED") != 1:
            raise ValueError("console setblock was projected through the Rust action path")
        readback = _run_server(
            runtime, fixture, artifacts, java_home, directory, 2, args.timeout, username,
            console_after_break=False, readback_position=(x, y, z), readback_state_id=STONE_STATE_ID,
        )
        if readback["exitCode"] != 0:
            raise ValueError(f"fresh readback process exited with {readback['exitCode']}")
        blocks = readback["client"].get("chunkBlockStates")
        if not isinstance(blocks, list) or not any(
            isinstance(item, dict) and item.get("position") == [x, y, z] and item.get("stateId") == STONE_STATE_ID
            for item in blocks
        ):
            raise ValueError("fresh client did not read the console Stone from the saved world")
        report = {
            "schemaVersion": 1,
            "result": "passed",
            "sourceRevision": subprocess.run(
                ["git", "rev-parse", "HEAD"], cwd=repository, check=True, capture_output=True, text=True
            ).stdout.strip(),
            "consoleCommand": console["consoleCommand"],
            "rustActionCell": {"position": [x, y, z], "action": action},
            "handoffLine": tracked[0],
            "consoleRun": {"exitCode": console["exitCode"], "logSha256": console["logSha256"]},
            "readbackRun": {
                "exitCode": readback["exitCode"],
                "logSha256": readback["logSha256"],
                "chunkBlockStates": blocks,
            },
            "artifactSha256": {name: digest for name, (_, digest) in expected.items()},
            "rawLogDirectory": directory.name,
            "displayUsed": False,
            "audioUsed": False,
        }
    finally:
        if fixture.exists():
            shutil.rmtree(fixture)
    report["fixtureRemoved"] = not fixture.exists()
    report_path.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    report["reportPath"] = str(report_path)
    report["reportSha256"] = time_smoke.sha256(report_path)
    print("M3_CONSOLE_SETBLOCK_OK " + json.dumps(report, sort_keys=True))
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--server-template", type=Path, required=True)
    parser.add_argument("--artifact-directory", type=Path, required=True)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--evidence-directory", type=Path, required=True)
    parser.add_argument("--timeout", type=float, default=300)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 600:
        parser.error("timeout must be 30-600 seconds")
    try:
        run(args)
    except (OSError, RuntimeError, TimeoutError, ValueError, subprocess.SubprocessError) as error:
        print(f"M3_CONSOLE_SETBLOCK_FAILED {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error


if __name__ == "__main__":
    main()

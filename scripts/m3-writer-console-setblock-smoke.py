#!/usr/bin/env python3
"""Hand a Rust-owned block cell to Java when a server console setblock writes it.

One process breaks a Glass cell through the admitted Rust player-action path, so Rust commits
and persists the exact cell. After the client finishes, the same process runs `setblock` on
that cell from the server console. Tracked-cell admission must record one Java ownership
handoff (reason=tracked-cell-java-write) before the vanilla setter runs, and the write must not
be projected through the Rust action path. A fresh process must then read the console Stone
from the saved world. The action profile, artifact pins and client helpers are shared with
m3-persistent-rust-player-action-smoke.py.

--write direct-chunk-probe replaces the console write with the env-gated WorldChunk probe
(RS_FABRIC_M3_TEST_INJECT_DIRECT_CHUNK_WRITE=1). It runs one direct WorldChunk.setBlockState on the first
committed Rust cell, the path worldgen reaches through WrapperProtoChunk. The guard must refuse it
through the mixin target: the probe returns null, exactly one REFUSE_TRACKED_CELL line is logged, the
server stops with a non-zero exit, and a fresh process reads the Rust Air cell.
"""

from __future__ import annotations

import argparse
import importlib.util
import json
import os
from pathlib import Path
import re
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
AIR_STATE_ID = 0
PROBE_ENV = "RS_FABRIC_M3_TEST_INJECT_DIRECT_CHUNK_WRITE"
PROBE_MARKER = "RS_FABRIC_M3_DIRECT_CHUNK_PROBE_RETURNED"
DIRECT_REFUSAL_MARKER = "RS_FABRIC_M3_DIRECT_CHUNK_BLOCK_WRITE_REFUSED"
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


def _wait_for_probe_return(log_path: Path, process, timeout: float) -> None:
    """The probe's return line is checked before exit: the refused write stops the server right after it."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if PROBE_MARKER in log_path.read_text(encoding="utf-8", errors="replace"):
            return
        if process.poll() is not None:
            raise RuntimeError(f"runtime exited before the direct chunk probe returned; log={log_path}")
        time.sleep(0.1)
    raise TimeoutError(f"runtime did not emit {PROBE_MARKER!r}; log={log_path}")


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
    probe_after_break: bool = False,
    readback_position=None,
    readback_state_id: int = 0,
) -> dict[str, object]:
    """Run one server process. Break modes run the Rust break first, then either a console setblock or
    the env-gated direct WorldChunk probe on the committed cell."""
    break_mode = console_after_break or probe_after_break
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
    if probe_after_break:
        environment[PROBE_ENV] = "1"
    if break_mode:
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
            if break_mode:
                client = action_smoke._client(directory, number, rust_port, timeout, username, None)
            else:
                client = _readback_client(
                    directory, number, rust_port, timeout, username, readback_position, readback_state_id
                )
            time.sleep(1)
            if probe_after_break:
                # The probe runs on the server tick after the durable commit and stops the server itself.
                _wait_for_probe_return(log_path, process, timeout)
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


def _validate_probe_break(client: dict, log_text: str, world_id: str) -> dict[str, object]:
    action = client.get("playerAction")
    position = action.get("position") if isinstance(action, dict) else None
    updates = action.get("postStopBlockUpdates") if isinstance(action, dict) else None
    if (
        not isinstance(position, list)
        or len(position) != 3
        or any(not isinstance(value, int) or isinstance(value, bool) for value in position)
        or action.get("finalStateId") != 0
        or not isinstance(updates, list)
        or not any(update.get("position") == position and update.get("stateId") == 0
                   for update in updates if isinstance(update, dict))
    ):
        raise ValueError("probe client did not observe the exact Rust Air update on the action cell")
    if f"world_id={world_id} " not in log_text or "committed_high_water=1 " not in log_text:
        raise ValueError("probe run did not record the durable Rust break for this world")
    return {"position": position}


def _cell_from_log_line(line: str) -> tuple[int, int, int] | None:
    """Coordinates from either log form: `position=x,y,z` or the refusal's `position=class_2338{x=, y=, z=}`."""
    match = re.search(r" position=(-?\d+),(-?\d+),(-?\d+)(?: |$)", line)
    if match is None:
        match = re.search(r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}", line)
    return None if match is None else tuple(int(value) for value in match.groups())


def _check_probe_run(console: dict[str, object], log_text: str, cell: tuple[int, int, int]) -> dict[str, object]:
    """The direct WorldChunk write to the committed Rust cell must be refused through the mixin target.

    The return line can be cut by a native session-failure write into the same log file. A complete line must
    read result=null; a cut line is accepted only with the refusal line, which the guard prints before returning
    null, and it is recorded as interleaved in the report."""
    returned = [line for line in log_text.splitlines() if PROBE_MARKER in line]
    if len(returned) != 1:
        raise ValueError(f"direct chunk probe did not emit exactly one return line: {returned}")
    refusals = [line for line in log_text.splitlines() if DIRECT_REFUSAL_MARKER in line]
    if len(refusals) != 1 or "verdict=REFUSE_TRACKED_CELL" not in refusals[0]:
        raise ValueError(f"direct chunk probe did not record exactly one tracked-cell refusal: {refusals}")
    complete = " result=" in returned[0] and returned[0].rstrip().endswith("on_server_thread=true")
    if complete and (" result=null " not in returned[0] or " on_server_thread=true" not in returned[0]):
        raise ValueError(f"direct chunk probe did not return null on the server thread: {returned[0]}")
    if _cell_from_log_line(refusals[0]) != cell:
        raise ValueError("direct chunk probe did not target the exact Rust-committed cell")
    if HANDOFF_MARKER in log_text:
        raise ValueError("refused direct chunk write must not hand the cell to Java")
    if log_text.count("RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED") != 1:
        raise ValueError("direct chunk probe was projected through the Rust action path")
    if console["exitCode"] == 0:
        raise ValueError("refused direct chunk write must stop the server with a non-zero exit")
    return {
        "probeReturn": returned[0],
        "probeReturnLineInterleaved": not complete,
        "refusalLine": refusals[0],
        "consoleRunExitCode": console["exitCode"],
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
    probe = args.write == "direct-chunk-probe"
    prefix = "m3-direct-chunk-probe" if probe else "m3-console-setblock"
    directory = evidence / f"{prefix}-{run_id}"
    directory.mkdir(mode=0o700)
    fixture = directory / "server"
    username = "M3Setblock" + run_id[:6]
    report_path = evidence / f"{prefix}-{run_id}.json"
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
            runtime, fixture, artifacts, java_home, directory, 1, args.timeout, username,
            console_after_break=not probe, probe_after_break=probe,
        )
        identity = json.loads(identity_path.read_text(encoding="utf-8"))["world_id"]
        log_text = console["log"].read_text(encoding="utf-8", errors="replace")
        if probe:
            # The probe stop is a session failure after the durable receipt, so the server never reaches the
            # tick-gate completion that the full action validator requires. Validate the durable break itself:
            # the client's exact Air update, the world identity on the intent markers, and the committed journal.
            action = _validate_probe_break(console["client"], log_text, identity)
        else:
            action = action_smoke.validate_action_run(
                log_text, console["client"], identity, quarantined_exit_code=None,
            )
        x, y, z = action["position"]
        if probe:
            report_probe = _check_probe_run(console, log_text, (x, y, z))
            readback_state_id = AIR_STATE_ID
        else:
            report_probe = {}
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
            report_probe = {"handoffLine": tracked[0]}
            readback_state_id = STONE_STATE_ID
        readback = _run_server(
            runtime, fixture, artifacts, java_home, directory, 2, args.timeout, username,
            console_after_break=False, readback_position=(x, y, z), readback_state_id=readback_state_id,
        )
        if readback["exitCode"] != 0:
            raise ValueError(f"fresh readback process exited with {readback['exitCode']}")
        blocks = readback["client"].get("chunkBlockStates")
        if not isinstance(blocks, list) or not any(
            isinstance(item, dict) and item.get("position") == [x, y, z] and item.get("stateId") == readback_state_id
            for item in blocks
        ):
            expected = "the refused probe left the Rust Air cell" if probe else "the console Stone"
            raise ValueError(f"fresh client did not read {expected} from the saved world")
        report = {
            "schemaVersion": 1,
            "result": "passed",
            "sourceRevision": subprocess.run(
                ["git", "rev-parse", "HEAD"], cwd=repository, check=True, capture_output=True, text=True
            ).stdout.strip(),
            "writeMode": args.write,
            "consoleCommand": console["consoleCommand"],
            "rustActionCell": {"position": [x, y, z], "action": action},
            **report_probe,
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
    parser.add_argument(
        "--write",
        choices=("console-setblock", "direct-chunk-probe"),
        default="console-setblock",
        help="console-setblock: vanilla setblock from the console; direct-chunk-probe: WorldChunk write via the probe",
    )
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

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
(RS_FABRIC_M3_TEST_INJECT_DIRECT_CHUNK_WRITE=1). It runs one direct WorldChunk.setBlockState on the
first committed Rust cell, the path worldgen reaches through WrapperProtoChunk. The guard must refuse
it through the mixin target: the probe returns null, exactly one REFUSE_TRACKED_CELL line is logged,
the server stops with a non-zero exit, and a fresh process reads the Rust Air cell.
"""

from __future__ import annotations

import argparse
import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from types import ModuleType
from typing import Any


def _load(name: str, module_name: str) -> ModuleType:
    path = Path(__file__).with_name(name)
    spec = importlib.util.spec_from_file_location(module_name, path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load smoke helper {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


action_smoke = _load("m3-persistent-rust-player-action-smoke.py", "m3_persistent_rust_player_action_smoke")
time_smoke: Any = action_smoke.time_smoke


def _wait_marker(log_path: Path, marker: str, process: Any, timeout: float) -> None:
    time_smoke.wait_for_log(log_path, process, (marker,), timeout, "rust-runtime")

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
BREAK_MODES = ("console", "probe")
PINNED_ARTIFACTS = (
    ("frontend", "mods/rs-fabric-frontend-0.1.0.jar", time_smoke.FRONTEND_SHA256),
    ("bridge", "rs-fabric-bridge.jar", time_smoke.BRIDGE_SHA256),
    ("observerAgent", "rs-fabric-frontend-agent.jar", time_smoke.OBSERVER_AGENT_SHA256),
    ("worldAuthorityAgent", "librs-fabric-world-authority.so", time_smoke.WORLD_AUTHORITY_AGENT_SHA256),
)


@dataclass(frozen=True)
class Launch:
    runtime: Path
    fixture: Path
    artifacts: Path
    java_home: Path
    directory: Path
    timeout: float
    username: str


@dataclass
class Session:
    launch: Launch
    number: int
    mode: str
    rust_port: int
    process: subprocess.Popen[bytes]
    log_path: Path


def _check(*, ok: bool, message: str) -> None:
    if not ok:
        raise ValueError(message)


def _cell_tuple(value: object) -> tuple[int, int, int] | None:
    if not isinstance(value, list) or len(value) != 3:
        return None
    if any(not isinstance(item, int) or isinstance(item, bool) for item in value):
        return None
    return (value[0], value[1], value[2])


def _cell_from_log_line(line: str) -> tuple[int, int, int] | None:
    """Coordinates from either log form: `position=x,y,z` or the refusal's `position=class_2338{x=, y=, z=}`."""
    match = re.search(r" position=(-?\d+),(-?\d+),(-?\d+)(?: |$)", line)
    if match is None:
        match = re.search(r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}", line)
    return None if match is None else (int(match.group(1)), int(match.group(2)), int(match.group(3)))


def _readback_client(session: Session, readback: tuple[int, int, int], state_id: int) -> dict[str, Any]:
    launch = session.launch
    report_path = launch.directory / f"client-{session.number}.json"
    log_path = launch.directory / f"client-{session.number}.log"
    x, y, z = readback
    command = [
        sys.executable,
        str(Path(__file__).with_name("phase1-smoke.py")),
        "--host", "127.0.0.1", "--port", str(session.rust_port),
        "--timeout", str(action_smoke._client_timeout(launch.timeout)),
        "--allow-variable-spawn", "--fabric-server-budget", "--allow-uncompressed",
        "--username", launch.username, "--report", str(report_path),
        "--expect-block-in-chunk", f"{x},{y},{z}:{state_id}",
    ]
    result = subprocess.run(command, capture_output=True, text=True, timeout=launch.timeout + 10, check=False)
    log_path.write_text(result.stdout + result.stderr, encoding="utf-8")
    if result.returncode != 0:
        raise RuntimeError(f"Protocol 763 readback client failed; see {log_path}")
    login: dict[str, Any] = json.loads(report_path.read_text(encoding="utf-8"))["login"]
    return login


def _wait_for_marker(session: Session, marker: str, *, before: int, probe_return: bool) -> None:
    """Waits until a new marker appears. For the probe return line, the marker is checked before exit,
    because the refused write stops the server right after it."""
    deadline = time.monotonic() + session.launch.timeout
    while time.monotonic() < deadline:
        text = session.log_path.read_text(encoding="utf-8", errors="replace")
        if text.count(marker) > before:
            return
        if session.process.poll() is not None and not probe_return:
            raise RuntimeError(f"runtime exited before a new {marker!r}; log={session.log_path}")
        if session.process.poll() is not None:
            raise RuntimeError(f"runtime exited before the direct chunk probe returned; log={session.log_path}")
        time.sleep(0.1)
    raise TimeoutError(f"runtime did not emit a new {marker!r}; log={session.log_path}")


def _console_setblock(session: Session, client: dict[str, Any]) -> str:
    action = client.get("playerAction")
    position = _cell_tuple(action.get("position") if isinstance(action, dict) else None)
    if position is None:
        raise RuntimeError("break client did not report the exact action cell")
    command = f"setblock {position[0]} {position[1]} {position[2]} minecraft:stone"
    if session.process.stdin is None:
        raise RuntimeError("runtime did not expose the Java server console")
    before = session.log_path.read_text(encoding="utf-8", errors="replace").count(HANDOFF_MARKER)
    session.process.stdin.write(command.encode() + b"\n")
    session.process.stdin.flush()
    _wait_for_marker(session, HANDOFF_MARKER, before=before, probe_return=False)
    time.sleep(4)
    return command


def _drive(
    session: Session, readback: tuple[int, int, int] | None, readback_state_id: int
) -> tuple[dict[str, Any], str | None]:
    launch = session.launch
    log_path, process = session.log_path, session.process
    _wait_marker(log_path, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ", process, launch.timeout)
    _wait_marker(log_path, "Done (", process, launch.timeout)
    if session.mode in BREAK_MODES:
        client: dict[str, Any] = action_smoke._client(
            launch.directory, session.number, session.rust_port, launch.timeout, launch.username, None
        )
    else:
        if readback is None:
            raise ValueError("a readback run needs the cell to read")
        client = _readback_client(session, readback, readback_state_id)
    time.sleep(1)
    console_command: str | None = None
    if session.mode == "probe":
        # The probe runs on the server tick after the durable commit and stops the server itself.
        _wait_for_marker(session, PROBE_MARKER, before=0, probe_return=True)
    elif session.mode == "console":
        console_command = _console_setblock(session, client)
    return client, console_command


def _command(launch: Launch, mode: str) -> list[str]:
    if mode in BREAK_MODES:
        return list(action_smoke._server_command(launch.runtime, launch.fixture, action_once=True))
    # After a Java-owned handoff the repeat profile forces and verifies the canonical Java
    # participant at startup; the plain profile would reject it as an unknown owner.
    return [str(launch.runtime), "--m3-hybrid-server", str(launch.fixture), "1", "--offline-loopback",
            "--rust-player-action-repeat"]


def _environment(launch: Launch, rust_port: int, temp: Path, cache: Path, mode: str) -> dict[str, str]:
    environment = {
        "HOME": str(Path.home()), "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "TMPDIR": str(temp), "XDG_CACHE_HOME": str(cache),
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_JDK17_HOME": str(launch.java_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(launch.artifacts),
    }
    if mode == "probe":
        environment[PROBE_ENV] = "1"
    return environment


def _run_server(
    launch: Launch,
    number: int,
    mode: str,
    *,
    readback: tuple[int, int, int] | None = None,
    readback_state_id: int = 0,
) -> dict[str, Any]:
    """Runs one server process. Break modes run the Rust break first, then either a console setblock or
    the env-gated direct WorldChunk probe on the committed cell."""
    java_port, rust_port = time_smoke.reserve_port(), time_smoke.reserve_port()
    while rust_port == java_port:
        rust_port = time_smoke.reserve_port()
    time_smoke.update_server_properties(launch.fixture / "server.properties", java_port)
    log_path = launch.directory / f"server-{number}.log"
    temp, cache = launch.directory / f"tmp-{number}", launch.directory / f"xdg-cache-{number}"
    temp.mkdir(mode=0o700)
    cache.mkdir(mode=0o700)
    environment = _environment(launch, rust_port, temp, cache, mode)
    with log_path.open("xb") as log:
        process: subprocess.Popen[bytes] = subprocess.Popen(
            _command(launch, mode), cwd=launch.fixture, env=environment, stdin=subprocess.PIPE, stdout=log,
            stderr=subprocess.STDOUT, start_new_session=True,
        )
        session = Session(launch, number, mode, rust_port, process, log_path)
        try:
            client, console_command = _drive(session, readback, readback_state_id)
        except BaseException as error:
            code = action_smoke._stop(process, launch.timeout)
            raise RuntimeError(f"server run {number} failed (exit={code}, log={log_path}): {error}") from error
        exit_code = action_smoke._stop(process, launch.timeout)
    return {
        "client": client,
        "log": log_path,
        "exitCode": exit_code,
        "logSha256": time_smoke.sha256_file(log_path),
        "consoleCommand": console_command,
    }


def _validate_probe_break(client: dict[str, Any], log_text: str, world_id: str) -> dict[str, Any]:
    action = client.get("playerAction")
    position = _cell_tuple(action.get("position") if isinstance(action, dict) else None)
    updates = action.get("postStopBlockUpdates") if isinstance(action, dict) else None
    air_update = isinstance(updates, list) and any(
        isinstance(update, dict) and _cell_tuple(update.get("position")) == position and update.get("stateId") == 0
        for update in updates
    )
    final_air = isinstance(action, dict) and action.get("finalStateId") == 0
    if position is None or not final_air or not air_update:
        raise ValueError("probe client did not observe the exact Rust Air update on the action cell")
    if f"world_id={world_id} " not in log_text or "committed_high_water=1 " not in log_text:
        raise ValueError("probe run did not record the durable Rust break for this world")
    return {"position": list(position)}


def _check_probe_run(console: dict[str, Any], log_text: str, cell: tuple[int, int, int]) -> dict[str, Any]:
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


def _check_console_run(console: dict[str, Any], log_text: str) -> dict[str, Any]:
    if console["exitCode"] != 0:
        raise ValueError(f"console run exited with {console['exitCode']}")
    tracked = [line for line in log_text.splitlines() if HANDOFF_MARKER in line and TRACKED_HANDOFF_REASON in line]
    if len(tracked) != 1:
        raise ValueError("console setblock did not record exactly one tracked-cell Java handoff")
    if any(marker in log_text for marker in REFUSED_MARKERS):
        raise ValueError("console setblock produced refusal markers")
    if log_text.count("RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED") != 1:
        raise ValueError("console setblock was projected through the Rust action path")
    return {"handoffLine": tracked[0]}


def _verify_artifacts(template: Path, artifacts: Path) -> dict[str, str]:
    paths = {
        "frontend": template / "mods" / "rs-fabric-frontend-0.1.0.jar",
        "bridge": artifacts / "rs-fabric-bridge.jar",
        "observerAgent": artifacts / "rs-fabric-frontend-agent.jar",
        "worldAuthorityAgent": artifacts / "librs-fabric-world-authority.so",
    }
    digests: dict[str, str] = {}
    for name, _relative, digest in PINNED_ARTIFACTS:
        path = paths[name]
        _check(
            ok=not path.is_symlink() and path.is_file() and time_smoke.sha256_file(path) == digest,
            message=f"M3 {name} artifact is not the pinned profile artifact",
        )
        digests[name] = digest
    return digests


def _level_name(fixture: Path) -> str:
    for line in (fixture / "server.properties").read_text(encoding="utf-8").splitlines():
        if line.startswith("level-name="):
            return line.split("=", 1)[1]
    raise ValueError("server.properties has no level-name")


def _committed_source_revision(repository: Path) -> str:
    return subprocess.run(
        ["git", "rev-parse", "HEAD"], cwd=repository, check=True, capture_output=True, text=True
    ).stdout.strip()


@dataclass(frozen=True)
class Outcome:
    write_mode: str
    console: dict[str, Any]
    readback: dict[str, Any]
    action: dict[str, Any]
    cell: tuple[int, int, int]
    digests: dict[str, str]
    run_directory: Path


def _report(outcome: Outcome) -> dict[str, Any]:
    console, readback, action, cell = outcome.console, outcome.readback, outcome.action, outcome.cell
    return {
        "schemaVersion": 1,
        "result": "passed",
        "sourceRevision": _committed_source_revision(Path(__file__).resolve().parents[1]),
        "writeMode": outcome.write_mode,
        "consoleCommand": console["consoleCommand"],
        "rustActionCell": {"position": list(cell), "action": action},
        "consoleRun": {"exitCode": console["exitCode"], "logSha256": console["logSha256"]},
        "readbackRun": {
            "exitCode": readback["exitCode"],
            "logSha256": readback["logSha256"],
            "chunkBlockStates": readback["client"].get("chunkBlockStates"),
        },
        "artifactSha256": outcome.digests,
        "rawLogDirectory": outcome.run_directory.name,
        "displayUsed": False,
        "audioUsed": False,
    }


def run(args: argparse.Namespace) -> dict[str, Any]:
    repository = Path(__file__).resolve().parents[1]
    _check(
        ok=not time_smoke.uncommitted_source_status(repository),
        message="real-server verification requires committed runtime and script sources",
    )
    runtime, template = args.runtime.resolve(strict=True), args.server_template.resolve(strict=True)
    artifacts, java_home = args.artifact_directory.resolve(strict=True), args.java_home.resolve(strict=True)
    evidence = args.evidence_directory.expanduser().resolve()
    _check(ok=Path("/tmp") not in (evidence, *evidence.parents), message="M3 smoke output must remain off /tmp")
    digests = _verify_artifacts(template, artifacts)
    evidence.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    probe = args.write == "direct-chunk-probe"
    prefix = "m3-direct-chunk-probe" if probe else "m3-console-setblock"
    directory = evidence / f"{prefix}-{run_id}"
    directory.mkdir(mode=0o700)
    fixture = directory / "server"
    launch = Launch(runtime, fixture, artifacts, java_home, directory, args.timeout, "M3Setblock" + run_id[:6])
    report_path = evidence / f"{prefix}-{run_id}.json"
    report: dict[str, Any] = {}
    try:
        shutil.copytree(template, fixture)
        identity_path = fixture / _level_name(fixture) / ".rs-fabric-world-identity.json"
        console = _run_server(launch, 1, "probe" if probe else "console")
        world_id = json.loads(identity_path.read_text(encoding="utf-8"))["world_id"]
        log_text = console["log"].read_text(encoding="utf-8", errors="replace")
        if probe:
            # The probe stop is a session failure after the durable receipt, so the server never reaches the
            # tick-gate completion that the full action validator requires. Validate the durable break itself.
            action = _validate_probe_break(console["client"], log_text, world_id)
            probe_fields = _check_probe_run(console, log_text, _cell_tuple(action["position"]) or (0, 0, 0))
            readback_state_id = AIR_STATE_ID
        else:
            action = action_smoke.validate_action_run(
                log_text, console["client"], world_id, quarantined_exit_code=None,
            )
            probe_fields = _check_console_run(console, log_text)
            readback_state_id = STONE_STATE_ID
        cell = _cell_tuple(action["position"]) or (0, 0, 0)
        readback = _run_server(launch, 2, "readback", readback=cell, readback_state_id=readback_state_id)
        _check(ok=readback["exitCode"] == 0, message=f"fresh readback process exited with {readback['exitCode']}")
        blocks = readback["client"].get("chunkBlockStates")
        found = isinstance(blocks, list) and any(
            isinstance(item, dict) and item.get("position") == list(cell) and item.get("stateId") == readback_state_id
            for item in blocks
        )
        expected = "the refused probe left the Rust Air cell" if probe else "the console Stone"
        _check(ok=found, message=f"fresh client did not read {expected} from the saved world")
        outcome = Outcome(args.write, console, readback, action, cell, digests, directory)
        report = _report(outcome)
        report.update(probe_fields)
    finally:
        if fixture.exists():
            shutil.rmtree(fixture)
    report["fixtureRemoved"] = not fixture.exists()
    report_path.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    report["reportPath"] = str(report_path)
    report["reportSha256"] = time_smoke.sha256_file(report_path)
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

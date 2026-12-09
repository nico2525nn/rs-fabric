#!/usr/bin/env python3
"""Check a server-console `time add` against Rust-owned Overworld time on the pinned profile.

The console write must be refused by the LevelProperties guard while Rust owns the Overworld
time domain. The saved clock must stay at the last Rust-acknowledged transition, and a fresh
process must resume from exactly that saved pair. This reuses the pinned persistent time profile
and its artifact pins from m3-persistent-rust-time-smoke.py; no player connects.
"""

from __future__ import annotations

import argparse
import importlib.util
import json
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


def _load_time_smoke() -> ModuleType:
    path = Path(__file__).with_name("m3-persistent-rust-time-smoke.py")
    spec = importlib.util.spec_from_file_location("m3_persistent_rust_time_smoke", path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load time smoke helper {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


time_smoke: Any = _load_time_smoke()


def _wait_marker(log_path: Path, marker: str, process: Any, timeout: float) -> None:
    time_smoke.wait_for_log(log_path, process, (marker,), timeout, "rust-runtime")

CONSOLE_COMMAND = b"time add 6000\n"
BLOCKED_MARKER = "RS_FABRIC_M3_WORLD_TIME_JAVA_WRITE_BLOCKED"
APPLIED_MARKER = "RS_FABRIC_M3_RUST_WORLD_TIME_APPLIED"
APPLIED_PATTERN = re.compile(
    r"RS_FABRIC_M3_RUST_WORLD_TIME_APPLIED count=\d+ sequence=(\d+) dimension=minecraft:overworld "
    r"should_tick_time=true game_before=(-?\d+) game_after=(-?\d+) day_before=(-?\d+) "
    r"day_after=(-?\d+) daylight_cycle=true owner=rust java_commit_adapter=true"
)


@dataclass(frozen=True)
class ConsoleInputs:
    runtime: Path
    fixture: Path
    artifacts: Path
    java_home: Path
    run_directory: Path
    timeout: float
    minimum_rust_ticks: int


def applied_transitions(log_text: str) -> list[dict[str, int]]:
    rows: list[dict[str, int]] = []
    for line in log_text.splitlines():
        match = APPLIED_PATTERN.search(line)
        if match:
            sequence, game_before, game_after, day_before, day_after = map(int, match.groups())
            rows.append(
                {
                    "sequence": sequence,
                    "gameBefore": game_before,
                    "gameAfter": game_after,
                    "dayBefore": day_before,
                    "dayAfter": day_after,
                }
            )
    return rows


def _environment(inputs: ConsoleInputs, rust_port: int) -> dict[str, str]:
    temp = inputs.run_directory / "tmp"
    temp.mkdir(exist_ok=True)
    return {
        "HOME": str(Path.home()),
        "PATH": "/usr/bin:/bin",
        "XDG_CACHE_HOME": str(Path.home() / ".cache"),
        "TMPDIR": str(temp),
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_JDK17_HOME": str(inputs.java_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(inputs.artifacts),
    }


def _wait_for_transitions(log_path: Path, process: subprocess.Popen[bytes], inputs: ConsoleInputs) -> None:
    deadline = time.monotonic() + inputs.timeout
    while True:
        text = log_path.read_text(encoding="utf-8", errors="replace")
        if len(applied_transitions(text)) >= inputs.minimum_rust_ticks:
            return
        if process.poll() is not None or time.monotonic() > deadline:
            raise RuntimeError(f"Rust time did not reach {inputs.minimum_rust_ticks} transitions; log={log_path}")
        time.sleep(0.1)


def _write_console_command(log_path: Path, process: subprocess.Popen[bytes], timeout: float) -> None:
    if process.stdin is None:
        raise RuntimeError("runtime did not expose the Java server console")
    process.stdin.write(CONSOLE_COMMAND)
    process.stdin.flush()
    _wait_marker(log_path, BLOCKED_MARKER, process, timeout)


def _console_summary(log_path: Path, exit_code: int) -> dict[str, Any]:
    log_text = log_path.read_text(encoding="utf-8", errors="replace")
    acknowledged = re.search(r"acknowledged_ticks=Some\((\d+)\)", log_text)
    blocked_line = next((line for line in log_text.splitlines() if BLOCKED_MARKER in line), None)
    return {
        "exitCode": exit_code,
        "log": log_path.name,
        "logSha256": time_smoke.sha256_file(log_path),
        "blockedMarkers": log_text.count(BLOCKED_MARKER),
        "appliedTransitions": applied_transitions(log_text),
        "acknowledgedTicks": None if acknowledged is None else int(acknowledged.group(1)),
        "consoleCommand": CONSOLE_COMMAND.decode().strip(),
        "setTheTimeMessages": log_text.count("Set the time to"),
        "javaWriteBlockedLine": blocked_line,
    }


def run_console_server(inputs: ConsoleInputs) -> dict[str, Any]:
    java_port = time_smoke.reserve_port()
    rust_port = time_smoke.reserve_port()
    while rust_port == java_port:
        rust_port = time_smoke.reserve_port()
    time_smoke.update_server_properties(inputs.fixture / "server.properties", java_port)
    log_path = inputs.run_directory / "server-console.log"
    with log_path.open("xb") as log:
        process: subprocess.Popen[bytes] = subprocess.Popen(
            [str(inputs.runtime), "--m3-hybrid-server", str(inputs.fixture), "1"],
            cwd=inputs.fixture,
            env=_environment(inputs, rust_port),
            stdin=subprocess.PIPE,
            stdout=log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        try:
            _wait_marker(log_path, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ", process, inputs.timeout)
            _wait_marker(log_path, "Done (", process, inputs.timeout)
            _wait_for_transitions(log_path, process, inputs)
            _write_console_command(log_path, process, inputs.timeout)
            exit_code = process.wait(timeout=inputs.timeout)
        except BaseException:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=inputs.timeout)
            raise
    return _console_summary(log_path, exit_code)


def _check_console(console: dict[str, Any], before: dict[str, Any], after: dict[str, Any]) -> int:
    """Checks the refused write and returns the number of acknowledged ticks."""
    acknowledged = console["acknowledgedTicks"]
    if console["exitCode"] == 0:
        raise ValueError("console time write was refused but the server exited cleanly")
    if console["blockedMarkers"] != 1:
        raise ValueError("console run did not report exactly one blocked Java time write")
    if acknowledged is None or acknowledged < 1:
        raise ValueError("console run did not report acknowledged Rust time ticks")
    # Rust advances Time and DayTime by exactly one per acknowledged tick. The quarantined
    # shutdown skips unacknowledged saves, so the durable clock is some earlier acknowledged
    # prefix of the run. It must advance in lockstep and must not include the refused write.
    saved_ticks = int(after["Time"]) - int(before["Time"])
    if not 0 <= saved_ticks <= acknowledged:
        raise ValueError(f"saved clock {after} is outside the {acknowledged} acknowledged Rust transitions")
    if after["DayTime"] - before["DayTime"] != saved_ticks:
        raise ValueError(f"saved Time and DayTime advanced out of lockstep: {after}")
    if after["DayTime"] >= before["DayTime"] + 6000:
        raise ValueError("saved day time includes the refused console write")
    return saved_ticks


def _check_restart(restart_log: Path, after: dict[str, Any]) -> list[dict[str, int]]:
    transitions = applied_transitions(restart_log.read_text(encoding="utf-8", errors="replace"))
    if not transitions or transitions[0]["gameBefore"] != after["Time"]:
        raise ValueError("restart did not resume from the saved clock")
    if transitions[0]["dayBefore"] != after["DayTime"]:
        raise ValueError("restart did not resume the saved day time")
    return transitions


def _verify_inputs(args: argparse.Namespace, repository: Path) -> dict[str, str]:
    if time_smoke.uncommitted_source_status(repository):
        raise ValueError("real-server verification requires committed runtime and smoke sources")
    runtime = args.runtime.resolve(strict=True)
    template = args.server_template.resolve(strict=True)
    if runtime.is_symlink() or not runtime.is_file() or template.is_symlink() or not template.is_dir():
        raise ValueError("runtime must be a regular file and server template a regular directory")
    artifacts = args.artifact_directory.resolve(strict=True)
    required = {
        "frontend": (template / "mods" / "rs-fabric-frontend-0.1.0.jar", time_smoke.FRONTEND_SHA256),
        "bridge": (artifacts / "rs-fabric-bridge.jar", time_smoke.BRIDGE_SHA256),
        "observerAgent": (artifacts / "rs-fabric-frontend-agent.jar", time_smoke.OBSERVER_AGENT_SHA256),
        "worldAuthorityAgent": (
            artifacts / "librs-fabric-world-authority.so",
            time_smoke.WORLD_AUTHORITY_AGENT_SHA256,
        ),
    }
    for name, (path, digest) in required.items():
        if path.is_symlink() or not path.is_file() or time_smoke.sha256_file(path) != digest:
            raise ValueError(f"required {name} artifact is missing or not the pinned profile artifact")
    return {name: digest for name, (_, digest) in required.items()}


def _source_revision(repository: Path) -> str:
    return subprocess.run(
        ["git", "rev-parse", "HEAD"], cwd=repository, check=True, capture_output=True, text=True
    ).stdout.strip()


def run(args: argparse.Namespace) -> dict[str, Any]:
    repository = Path(__file__).resolve().parents[1]
    digests = _verify_inputs(args, repository)
    runtime = args.runtime.resolve(strict=True)
    template = args.server_template.resolve(strict=True)
    artifacts = args.artifact_directory.resolve(strict=True)
    java_home = args.java_home.resolve(strict=True)
    evidence = args.evidence_directory.resolve()
    evidence.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    run_directory = evidence / f"m3-console-time-{run_id}"
    run_directory.mkdir()
    fixture = run_directory / "server"
    report_path = evidence / f"m3-console-time-{run_id}.json"
    source_revision = _source_revision(repository)
    inputs = ConsoleInputs(
        runtime, fixture, artifacts, java_home, run_directory, args.timeout, args.minimum_rust_ticks
    )
    report: dict[str, Any] = {}
    try:
        shutil.copytree(template, fixture)
        level_name = next(
            line.split("=", 1)[1]
            for line in (fixture / "server.properties").read_text(encoding="utf-8").splitlines()
            if line.startswith("level-name=")
        )
        level_dat = fixture / level_name / "level.dat"
        before_console = time_smoke.read_level_times(level_dat)
        console = run_console_server(inputs)
        after_console = time_smoke.read_level_times(level_dat)
        saved_ticks = _check_console(console, before_console, after_console)
        restart = time_smoke.run_server(
            runtime, fixture, artifacts, java_home, run_directory, 2, args.timeout, args.active_seconds
        )
        _check_restart(run_directory / restart["log"], after_console)
        transitions = console["appliedTransitions"]
        report = {
            "schemaVersion": 1,
            "result": "passed",
            "sourceRevision": source_revision,
            "minecraft": "1.20.1",
            "protocol": 763,
            "consoleCommand": console["consoleCommand"],
            "timeBeforeConsole": before_console,
            "timeAfterConsole": after_console,
            "acknowledgedRustTicks": console["acknowledgedTicks"],
            "savedRustTicks": saved_ticks,
            "lastLoggedRustTransition": transitions[-1] if transitions else None,
            "console": console,
            "restart": restart,
            "artifactSha256": {"runtime": time_smoke.sha256_file(runtime), **digests},
            "rawLogDirectory": run_directory.name,
            "displayUsed": False,
            "audioUsed": False,
        }
    finally:
        if fixture.exists():
            shutil.rmtree(fixture)
    report["fixtureRemoved"] = not fixture.exists()
    report_path.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    report["reportPath"] = str(report_path)
    report["reportSha256"] = time_smoke.sha256_file(report_path)
    print("M3_CONSOLE_TIME_OK " + json.dumps(report, sort_keys=True))
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--server-template", type=Path, required=True)
    parser.add_argument("--artifact-directory", type=Path, required=True)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--evidence-directory", type=Path, required=True)
    parser.add_argument("--timeout", type=float, default=240)
    parser.add_argument("--active-seconds", type=float, default=3)
    parser.add_argument("--minimum-rust-ticks", type=int, default=3)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 600 or not 2 <= args.active_seconds <= 30 or args.minimum_rust_ticks < 1:
        parser.error("timeout must be 30-600 seconds, active-seconds 2-30, minimum-rust-ticks positive")
    try:
        run(args)
    except (OSError, RuntimeError, TimeoutError, ValueError, subprocess.SubprocessError) as error:
        print(f"M3_CONSOLE_TIME_FAILED {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error


if __name__ == "__main__":
    main()

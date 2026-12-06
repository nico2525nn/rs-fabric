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
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import uuid


def _load_time_smoke():
    path = Path(__file__).with_name("m3-persistent-rust-time-smoke.py")
    spec = importlib.util.spec_from_file_location("m3_persistent_rust_time_smoke", path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load time smoke helper {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


time_smoke = _load_time_smoke()

CONSOLE_COMMAND = b"time add 6000\n"
BLOCKED_MARKER = "RS_FABRIC_M3_WORLD_TIME_JAVA_WRITE_BLOCKED"
APPLIED_MARKER = "RS_FABRIC_M3_RUST_WORLD_TIME_APPLIED"
APPLIED_PATTERN = re.compile(
    r"RS_FABRIC_M3_RUST_WORLD_TIME_APPLIED count=\d+ sequence=(\d+) dimension=minecraft:overworld "
    r"should_tick_time=true game_before=(-?\d+) game_after=(-?\d+) day_before=(-?\d+) "
    r"day_after=(-?\d+) daylight_cycle=true owner=rust java_commit_adapter=true"
)


def applied_transitions(log_text: str) -> list[dict[str, int]]:
    rows = []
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


def run_console_server(
    runtime: Path,
    fixture: Path,
    artifacts: Path,
    java_home: Path,
    run_directory: Path,
    timeout: float,
    minimum_rust_ticks: int,
) -> dict[str, object]:
    java_port = time_smoke.reserve_port()
    rust_port = time_smoke.reserve_port()
    while rust_port == java_port:
        rust_port = time_smoke.reserve_port()
    time_smoke.update_server_properties(fixture / "server.properties", java_port)
    log_path = run_directory / "server-console.log"
    environment = {
        "HOME": str(Path.home()),
        "PATH": "/usr/bin:/bin",
        "XDG_CACHE_HOME": str(Path.home() / ".cache"),
        "TMPDIR": str(run_directory / "tmp"),
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_JDK17_HOME": str(java_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(artifacts),
    }
    Path(environment["TMPDIR"]).mkdir(exist_ok=True)
    with log_path.open("xb") as log:
        process = subprocess.Popen(
            [str(runtime), "--m3-hybrid-server", str(fixture), "1"],
            cwd=fixture,
            env=environment,
            stdin=subprocess.PIPE,
            stdout=log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        try:
            time_smoke.wait_for_log_marker(log_path, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ", process, timeout)
            time_smoke.wait_for_log_marker(log_path, "Done (", process, timeout)
            deadline = time.monotonic() + timeout
            while True:
                text = log_path.read_text(encoding="utf-8", errors="replace")
                if len(applied_transitions(text)) >= minimum_rust_ticks:
                    break
                if process.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError(f"Rust time did not reach {minimum_rust_ticks} transitions; log={log_path}")
                time.sleep(0.1)
            if process.stdin is None:
                raise RuntimeError("runtime did not expose the Java server console")
            process.stdin.write(CONSOLE_COMMAND)
            process.stdin.flush()
            time_smoke.wait_for_log_marker(log_path, BLOCKED_MARKER, process, timeout)
            exit_code = process.wait(timeout=timeout)
        except BaseException:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=timeout)
            raise
    log_text = log_path.read_text(encoding="utf-8", errors="replace")
    return {
        "exitCode": exit_code,
        "log": log_path.name,
        "logSha256": time_smoke.sha256(log_path),
        "blockedMarkers": log_text.count(BLOCKED_MARKER),
        "appliedTransitions": applied_transitions(log_text),
        "acknowledgedTicks": (
            int(acknowledged.group(1))
            if (acknowledged := re.search(r"acknowledged_ticks=Some\((\d+)\)", log_text)) is not None
            else None
        ),
        "consoleCommand": CONSOLE_COMMAND.decode().strip(),
        "setTheTimeMessages": log_text.count("Set the time to"),
        "javaWriteBlockedLine": next(
            (line for line in log_text.splitlines() if BLOCKED_MARKER in line), None
        ),
    }


def run(args: argparse.Namespace) -> dict[str, object]:
    repository = Path(__file__).resolve().parents[1]
    if time_smoke.uncommitted_source_status(repository):
        raise ValueError("real-server verification requires committed runtime and smoke sources")
    runtime = args.runtime.resolve(strict=True)
    template = args.server_template.resolve(strict=True)
    artifacts = args.artifact_directory.resolve(strict=True)
    java_home = args.java_home.resolve(strict=True)
    evidence = args.evidence_directory.resolve()
    if runtime.is_symlink() or not runtime.is_file() or template.is_symlink() or not template.is_dir():
        raise ValueError("runtime must be a regular file and server template a regular directory")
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
        if path.is_symlink() or not path.is_file() or time_smoke.sha256(path) != digest:
            raise ValueError(f"required {name} artifact is missing or not the pinned profile artifact")
    evidence.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    run_directory = evidence / f"m3-console-time-{run_id}"
    run_directory.mkdir()
    fixture = run_directory / "server"
    report_path = evidence / f"m3-console-time-{run_id}.json"
    source_revision = subprocess.run(
        ["git", "rev-parse", "HEAD"], cwd=repository, check=True, capture_output=True, text=True
    ).stdout.strip()
    try:
        shutil.copytree(template, fixture)
        level_name = next(
            line.split("=", 1)[1]
            for line in (fixture / "server.properties").read_text(encoding="utf-8").splitlines()
            if line.startswith("level-name=")
        )
        level_dat = fixture / level_name / "level.dat"
        before_console = time_smoke.read_level_times(level_dat)
        console = run_console_server(
            runtime, fixture, artifacts, java_home, run_directory, args.timeout, args.minimum_rust_ticks
        )
        after_console = time_smoke.read_level_times(level_dat)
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
        saved_ticks = after_console["Time"] - before_console["Time"]
        if not 0 <= saved_ticks <= acknowledged:
            raise ValueError(
                f"saved clock {after_console} is outside the {acknowledged} acknowledged Rust transitions"
            )
        if after_console["DayTime"] - before_console["DayTime"] != saved_ticks:
            raise ValueError(f"saved Time and DayTime advanced out of lockstep: {after_console}")
        if after_console["DayTime"] >= before_console["DayTime"] + 6000:
            raise ValueError("saved day time includes the refused console write")
        transitions = console["appliedTransitions"]
        last = transitions[-1] if transitions else None
        restart = time_smoke.run_server(
            runtime, fixture, artifacts, java_home, run_directory, 2, args.timeout, args.active_seconds
        )
        restart_transitions = applied_transitions(
            (run_directory / restart["log"]).read_text(encoding="utf-8", errors="replace")
        )
        if not restart_transitions or restart_transitions[0]["gameBefore"] != after_console["Time"]:
            raise ValueError("restart did not resume from the saved clock")
        if restart_transitions[0]["dayBefore"] != after_console["DayTime"]:
            raise ValueError("restart did not resume the saved day time")
        report = {
            "schemaVersion": 1,
            "result": "passed",
            "sourceRevision": source_revision,
            "minecraft": "1.20.1",
            "protocol": 763,
            "consoleCommand": console["consoleCommand"],
            "timeBeforeConsole": before_console,
            "timeAfterConsole": after_console,
            "acknowledgedRustTicks": acknowledged,
            "savedRustTicks": saved_ticks,
            "lastLoggedRustTransition": last,
            "console": console,
            "restart": restart,
            "artifactSha256": {
                "runtime": time_smoke.sha256(runtime),
                **{name: digest for name, (_, digest) in required.items()},
            },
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
    report["reportSha256"] = time_smoke.sha256(report_path)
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

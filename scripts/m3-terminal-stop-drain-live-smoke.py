#!/usr/bin/env python3
"""Verify live Fabric SERVER_STOPPED and Rust stop-drain under a held save gate."""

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


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
FAILURE_ENV = "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE"
FAILURE_BOUNDARY = "participant-file"


def load_script(name: str, module_name: str):
    spec = importlib.util.spec_from_file_location(module_name, SCRIPTS / name)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot import local M3 helper {name}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = module
    spec.loader.exec_module(module)
    return module


sys.path.insert(0, str(SCRIPTS))
TRAVEL = load_script("m3-travel-fabric-callback-smoke.py", "m3_terminal_stop_travel_helpers")
TIME = load_script("m3-persistent-rust-time-smoke.py", "m3_terminal_stop_time_helpers")
ARTIFACTS = {
    "rs-fabric-frontend-0.1.0.jar": TIME.FRONTEND_SHA256,
    "rs-fabric-bridge.jar": TIME.BRIDGE_SHA256,
    "rs-fabric-frontend-agent.jar": TIME.OBSERVER_AGENT_SHA256,
    "librs-fabric-world-authority.so": TIME.WORLD_AUTHORITY_AGENT_SHA256,
}


def one_line(log_text: str, prefix: str, label: str) -> str:
    matches = [line for line in log_text.splitlines() if line.startswith(prefix)]
    if len(matches) != 1:
        raise ValueError(f"expected one {label} marker, got {len(matches)}")
    return matches[0]


def field(line: str, name: str) -> str:
    matches = re.findall(rf"(?:^|\s){re.escape(name)}=(\S+)", line)
    if len(matches) != 1:
        raise ValueError(f"expected one {name}= field in {line}")
    return matches[0]


def validate_stop_drain(log_text: str, exit_code: int) -> dict[str, object]:
    if exit_code != 0:
        raise ValueError("the runtime did not complete the expected participant failure and stop-drain cleanly")
    opened = one_line(log_text, "RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED ", "player session open")
    generation = field(opened, "generation")
    gate = one_line(log_text, "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED ", "durability gate arm")
    if field(gate, "generation") != generation:
        raise ValueError("the action durability gate belongs to another player generation")
    injected = one_line(log_text, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ", "participant force failure injection")
    force_failed = one_line(log_text, "RS_FABRIC_M3_DURABILITY_FORCE_FAILED ", "participant force failure")
    failure = one_line(log_text, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED ", "participant failure latch")
    durability_failed = one_line(log_text, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED ", "participant durability failure")
    if any(field(marker, key) != value for marker, key, value in (
        (injected, "artifact", "participant"), (injected, "boundary", "file"),
        (force_failed, "artifact", "participant"), (force_failed, "boundary", "file"),
        (failure, "receipt_retry_blocked", "true"), (failure, "restart_reconciliation_required", "true"),
        (durability_failed, "durable_receipt", "false"),
        (durability_failed, "restart_reconciliation_required", "true"),
    )):
        raise ValueError("participant force failure did not leave the exact receipt pending for restart recovery")
    expected = one_line(log_text, "RS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED ", "Rust failure acknowledgement")
    if any(field(expected, key) != value for key, value in (
        ("generation", generation), ("accepted_action_receipts", "1"),
        ("durable_receipt", "false"), ("packet_gate_released", "false")
    )):
        raise ValueError("Rust accepted another generation or released the failed action gate")
    if int(field(expected, "world_snapshot_sequence")) < 1:
        raise ValueError("Rust failure acknowledgement lacks the correlated world action")
    if (field(expected, "rust_grants") != field(expected, "java_acks")
            or int(field(expected, "java_acks")) < 40):
        raise ValueError("Rust and Java tick grants diverged or fell below the 40-tick stop profile")
    forbidden = (
        "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED ",
        "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT ",
        "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT_SCOPE ",
        "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED ",
        "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ",
        "RS_FABRIC_M3_WORLD_ACTION_GATE_RELEASED ",
        "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ",
    )
    if any(marker in log_text for marker in forbidden):
        raise ValueError("the failed action received a durable receipt or released its packet gate")
    intents = [line for line in log_text.splitlines() if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_INTENT ")]
    if not intents:
        raise ValueError("the Protocol 763 client did not reach the Rust-authorized action route")
    if len(intents) != 2:
        raise ValueError(f"expected one START and one STOP action intent, got {len(intents)}")
    action_identity_fields = (
        "generation",
        "uuid",
        "world_id",
        "epoch",
        "operation_sequence",
        "idempotency_key",
        "position",
    )
    action_identities = [
        {name: field(line, name) for name in action_identity_fields}
        for line in intents
    ]
    action_phases = [field(line, "phase") for line in intents]
    if (
        action_identities[0] != action_identities[1]
        or action_identities[0]["generation"] != generation
        or action_identities[0]["operation_sequence"] != field(gate, "operation_sequence")
        or action_phases != ["start", "stop"]
    ):
        raise ValueError("the live START and STOP action intents changed identity or operation phase")

    closed = [
        line for line in log_text.splitlines()
        if "RS_FABRIC_M3_RUST_PLAYER_CLOSED " in line
        and field(line, "reason") == "Minecraft_server_stopped"
    ]
    if len(closed) != 1:
        raise ValueError(f"expected one terminal Java session close marker, got {len(closed)}")
    closed = closed[0]
    if field(closed, "generation") != generation or field(closed, "reason") != "Minecraft_server_stopped":
        raise ValueError("SERVER_STOPPED did not close the exact failed session generation")
    references = one_line(log_text, "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED ", "Fabric stop callback completion")
    if any(field(references, key) != "true" for key in ("server", "server_thread")):
        raise ValueError("Fabric SERVER_STOPPED did not release its exact server-thread references")
    stop_complete = one_line(log_text, "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE", "Fabric stop callback completion")

    disconnected = one_line(log_text, "RS_FABRIC_M3_RUST_TRANSPORT_STOP_CLIENT_DISCONNECTED ", "Rust stop disconnect")
    rust_closed = [
        line for line in log_text.splitlines()
        if line.startswith("RS_FABRIC_M3_RUST_PLAYER_CLOSED ")
        and field(line, "reason") == "Rust_transport_closed"
    ]
    if len(rust_closed) != 1:
        raise ValueError(f"expected one Rust transport close marker, got {len(rust_closed)}")
    rust_closed = rust_closed[0]
    if field(rust_closed, "generation") != generation:
        raise ValueError("Rust transport close did not retire the Java-closed session generation")
    preserved = one_line(log_text, "RS_FABRIC_M3_WORLD_ACTION_GATE_PRESERVED ", "unresolved world action gate")
    if any(field(preserved, key) != value for key, value in (
        ("generation", generation), ("receipt_pending", "true"),
        ("packet_gate_released", "false"), ("restart_reconciliation_required", "true")
    )):
        raise ValueError("terminal session retirement released or detached the unresolved world action gate")
    if (field(preserved, "world_sequence") != field(expected, "world_snapshot_sequence")
            or field(preserved, "operation_sequence") != field(gate, "operation_sequence")
            or field(preserved, "world_id") != field(intents[0], "world_id")
            or field(preserved, "epoch") != field(intents[0], "epoch")
            or field(preserved, "idempotency_key") != field(intents[0], "idempotency_key")
            or field(gate, "position") != field(intents[0], "position")):
        raise ValueError("the terminal world action gate does not match the failed receipt and generation")
    retired = one_line(log_text, "RS_FABRIC_M3_RUST_TRANSPORT_STOP_SESSION_RETIRED ", "Rust stop retirement")
    drained = one_line(log_text, "RS_FABRIC_M3_RUST_TRANSPORT_STOP_DRAIN_COMPLETE ", "Rust stop-drain completion")
    if any(field(marker, "generation") != generation or field(marker, "java_opened") != "true"
           for marker in (disconnected, retired)):
        raise ValueError("Rust stop-drain did not consume the Java-closed live session")
    if field(retired, "rust_disconnect") != "true" or field(retired, "java_close") != "true":
        raise ValueError("Rust and Java did not retire the same player session")
    if field(drained, "retired_sessions") != "1" or field(drained, "completed_sessions") != "1":
        raise ValueError("Rust stop-drain did not finish exactly one session")

    ordered = [log_text.index(marker) for marker in (
        intents[0], intents[1], gate, injected, force_failed, failure, durability_failed, closed, references,
        stop_complete, expected, disconnected, rust_closed, preserved, retired, drained,
    )]
    if ordered != sorted(ordered):
        raise ValueError("durability failure, Fabric stop, and Rust stop-drain markers were reordered")
    return {
        "playerGeneration": int(generation),
        "playerActionIntentCount": len(intents),
        "participantFailureLatched": True,
        "durableReceiptAccepted": False,
        "packetGateReleased": False,
        "fabricServerStoppedReferencesReleased": True,
        "rustStopDrainCompleted": True,
    }


def wait_for_file(path: Path, process: subprocess.Popen[bytes], timeout: float) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if path.is_file():
            return
        if process.poll() is not None:
            raise RuntimeError(f"Protocol 763 client exited before action barrier: {process.returncode}")
        time.sleep(0.05)
    raise TimeoutError(f"Protocol 763 client did not reach action barrier: {path}")


def build_client_command(port: int, username: str, timeout: float, ready: Path, release: Path, report: Path) -> list[str]:
    return [
        sys.executable, str(SCRIPTS / "phase1-smoke.py"),
        "--host", "127.0.0.1", "--port", str(port), "--timeout", str(min(timeout, 120.0)),
        "--allow-variable-spawn", "--allow-uncompressed", "--fabric-server-budget",
        "--username", username, "--m3-break-block", "auto", "--m3-break-block-state-id", "auto",
        "--m3-break-final-state-id", "0", "--m3-break-ready-file", str(ready),
        "--m3-break-release-file", str(release), "--report", str(report),
    ]


def cleanup_launch_cache(cache_home: Path) -> None:
    expected_parent = Path.home() / ".cache"
    if (cache_home.parent != expected_parent
            or not cache_home.name.startswith("rs-fabric-m3-terminal-stop-drain-")
            or cache_home.is_symlink()):
        raise ValueError("refusing to clean outside this run's private launch cache")
    if not cache_home.exists():
        return
    for current, directories, _files in os.walk(cache_home, topdown=False, followlinks=False):
        current_path = Path(current)
        for name in directories:
            child = current_path / name
            if child.is_symlink():
                child.unlink()
            else:
                child.chmod(0o700)
        current_path.chmod(0o700)
    shutil.rmtree(cache_home)


def configure_online_mode(fixture: Path) -> None:
    properties = fixture / "server.properties"
    lines = properties.read_text(encoding="ascii").splitlines()
    matches = [index for index, line in enumerate(lines) if line.startswith("online-mode=")]
    if len(matches) != 1:
        raise ValueError("the copied Fabric fixture must have exactly one online-mode setting")
    lines[matches[0]] = "online-mode=true"
    properties.write_text("\n".join(lines) + "\n", encoding="ascii")


def run(args: argparse.Namespace) -> dict[str, object]:
    source = TRAVEL.clean_source_identity()
    runtime = args.runtime.resolve(strict=True)
    template = args.server_template.resolve(strict=True)
    artifacts = args.artifact_directory.resolve(strict=True)
    java_home = args.java_home.resolve(strict=True)
    evidence_argument = args.evidence_directory.expanduser()
    if evidence_argument.is_symlink():
        raise ValueError("M3 evidence directory must not be a symlink")
    evidence = evidence_argument.resolve()
    if Path("/tmp") in (evidence, *evidence.parents):
        raise ValueError("M3 output must stay on persistent storage, never /tmp")
    evidence.mkdir(parents=True, exist_ok=True, mode=0o700)
    evidence.chmod(0o700)
    if not runtime.is_file() or not os.access(runtime, os.X_OK) or not all(path.is_dir() for path in (template, artifacts, java_home)):
        raise ValueError("runtime, Fabric template, artifacts, or Java 17 home is invalid")
    if TIME.sha256(template / "server.jar") != TIME.SERVER_JAR_SHA256:
        raise ValueError("Fabric template is not pinned to Minecraft 1.20.1")
    for name, expected in ARTIFACTS.items():
        artifact = artifacts / name
        if artifact.is_symlink() or not artifact.is_file() or TIME.sha256(artifact) != expected:
            raise ValueError(f"M3 runtime artifact pin mismatch: {name}")

    run_id = uuid.uuid4().hex[:12]
    run_directory = evidence / f"m3-terminal-stop-drain-{run_id}"
    run_directory.mkdir(parents=True, mode=0o700)
    fixture, temp = run_directory / "server", run_directory / "tmp"
    temp.mkdir(mode=0o700)
    cache_home = Path.home() / ".cache" / f"rs-fabric-m3-terminal-stop-drain-{run_id}"
    cache_home.mkdir(mode=0o700)
    xdg_cache = cache_home / "xdg-cache"
    xdg_cache.mkdir(mode=0o700)
    java_port, rust_port = TIME.reserve_port(), TIME.reserve_port()
    while java_port == rust_port:
        rust_port = TIME.reserve_port()
    frontend = artifacts / "rs-fabric-frontend-0.1.0.jar"
    try:
        TRAVEL.copy_fixture(template, fixture, frontend, java_port, run_id)
        configure_online_mode(fixture)
    except BaseException:
        TRAVEL.cleanup_fixture(fixture)
        if temp.exists() and not temp.is_symlink():
            shutil.rmtree(temp)
        cleanup_launch_cache(cache_home)
        raise

    runtime_log, client_log = run_directory / "runtime.log", run_directory / "client.log"
    client_report, ready, release = run_directory / "client.json", run_directory / "client-ready", run_directory / "client-release"
    environment = {
        "HOME": str(Path.home()),
        "PATH": str(java_home / "bin") + os.pathsep + os.environ.get("PATH", "/usr/bin:/bin"),
        "JAVA_HOME": str(java_home),
        "TMPDIR": str(temp),
        "PYTHONPYCACHEPREFIX": str(run_directory / "pycache"),
        "XDG_CACHE_HOME": str(xdg_cache),
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_JDK17_HOME": str(java_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(artifacts),
        FAILURE_ENV: FAILURE_BOUNDARY,
    }
    runtime_command = [str(runtime), "--m3-hybrid-server", str(fixture), "1", "--offline-loopback", "--rust-player-action-once"]
    client_command = build_client_command(rust_port, f"M3Stop{run_id[:7]}", args.timeout, ready, release, client_report)
    runtime_process = client_process = None
    result = None
    try:
        with runtime_log.open("xb") as output:
            runtime_process = subprocess.Popen(
                runtime_command, cwd=fixture, env=environment, stdin=subprocess.PIPE,
                stdout=output, stderr=subprocess.STDOUT, start_new_session=True,
            )
        TIME.wait_for_log_marker(runtime_log, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ", runtime_process, args.timeout)
        TIME.wait_for_log_marker(runtime_log, "Done (", runtime_process, args.timeout)
        with client_log.open("xb") as output:
            client_process = subprocess.Popen(
                client_command, cwd=ROOT, env=environment, stdin=subprocess.DEVNULL,
                stdout=output, stderr=subprocess.STDOUT, start_new_session=True,
            )
        wait_for_file(ready, client_process, args.timeout)
        release.write_text("release\n", encoding="ascii")
        exit_code = runtime_process.wait(timeout=args.timeout)
        client_exit = client_process.wait(timeout=30)
        runtime_text = runtime_log.read_text(encoding="utf-8", errors="replace")
        if "STATUS_OK version=1.20.1 protocol=763" not in client_log.read_text(encoding="utf-8", errors="replace"):
            raise ValueError("headless client did not complete Minecraft 1.20.1 Protocol 763 status")
        result = {
            "schemaVersion": 1, "result": "passed", **source,
            **validate_stop_drain(runtime_text, exit_code),
            "capturedAtUtc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "minecraft": "1.20.1", "protocol": 763, "faultBoundary": FAILURE_BOUNDARY,
            "runtimeExitCode": exit_code, "clientExitCodeAfterServerStop": client_exit,
            "runtimeSha256": TIME.sha256(runtime),
            "artifactSha256": {name: TIME.sha256(artifacts / name) for name in ARTIFACTS},
            "serverJarSha256": TIME.sha256(fixture / "server.jar"),
            "offlineAuthentication": "loopback-only test profile",
            "displayUsed": False, "audioUsed": False, "prismLaunched": False,
            "desktopInputUsed": False, "githubActionsDispatched": False,
            "runtimeLog": {"path": runtime_log.name, "sha256": TIME.sha256(runtime_log)},
            "clientLog": {"path": client_log.name, "sha256": TIME.sha256(client_log)},
        }
    finally:
        for process in (client_process, runtime_process):
            if process is not None:
                TRAVEL.terminate_runtime(process)
        TRAVEL.cleanup_fixture(fixture)
        for path in (temp, run_directory / "pycache"):
            if path.exists() and not path.is_symlink():
                shutil.rmtree(path)
        cleanup_launch_cache(cache_home)
    if result is None:
        raise RuntimeError("terminal stop-drain runner exited without a validated result")
    result["fixtureRemoved"] = not fixture.exists()
    result["taskTemporaryDirectoriesRemoved"] = all(
        not path.exists() for path in (temp, xdg_cache, cache_home, run_directory / "pycache")
    )
    result_path = run_directory / "result.json"
    result["resultPath"] = str(result_path)
    result_path.write_text(json.dumps(result, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print("M3_TERMINAL_STOP_DRAIN_LIVE_OK " + json.dumps(result, sort_keys=True))
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("runtime", "server-template", "artifact-directory", "java-home", "evidence-directory"):
        parser.add_argument(f"--{name}", type=Path, required=True)
    parser.add_argument("--timeout", type=float, default=180.0)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 600:
        parser.error("timeout must be between 30 and 600 seconds")
    run(args)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Verify queued-peer fail-closed behavior across participant failure and restart."""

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


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
FAILURE_BOUNDARY = "participant-file"
RUNTIME_BUILD_COMMAND = (
    "cargo build --locked --features jvm-callback -p rs-fabric-runtime --bin rs-fabric-runtime"
)
FAILURE_ENV = "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE"


def load_script(name: str, module_name: str):
    spec = importlib.util.spec_from_file_location(module_name, SCRIPTS / name)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot import local M3 helper {name}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = module
    spec.loader.exec_module(module)
    return module


sys.dont_write_bytecode = True
sys.path.insert(0, str(SCRIPTS))
TIME = load_script("m3-persistent-rust-time-smoke.py", "m3_queued_peer_time_helpers")
TRAVEL = load_script("m3-travel-fabric-callback-smoke.py", "m3_queued_peer_travel_helpers")
RECOVERY = load_script(
    "m3-persistent-region-force-recovery-smoke.py", "m3_queued_peer_recovery_helpers"
)
STOP_DRAIN = load_script(
    "m3-terminal-stop-drain-live-smoke.py", "m3_queued_peer_stop_drain_helpers"
)
RECONCILE = load_script(
    "m3-terminal-restart-reconciliation-smoke.py", "m3_queued_peer_reconcile_helpers"
)
ARTIFACTS = STOP_DRAIN.ARTIFACTS


def wait_for_file(path: Path, process: subprocess.Popen[bytes], timeout: float) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if path.is_file():
            return
        if process.poll() is not None:
            raise RuntimeError(f"Protocol 763 client exited before barrier: {process.returncode}")
        time.sleep(0.05)
    raise TimeoutError(f"Protocol 763 client did not reach barrier: {path.name}")


def _player_command(
    *,
    username: str,
    port: int,
    timeout: float,
    report: Path,
    ready: Path,
    release: Path,
    owner: bool,
    target_file: Path | None = None,
    position: list[int] | None = None,
    stop_ready: Path | None = None,
    stop_release: Path | None = None,
) -> list[str]:
    if owner:
        if target_file is None or position is not None:
            raise ValueError("owner client requires the server-prepared target file only")
        if stop_ready is None or stop_release is None:
            raise ValueError("owner client requires a second START/STOP barrier")
        command = [
            sys.executable,
            str(SCRIPTS / "m3-terminal-restart-action-client.py"),
            "--target-position-file",
            str(target_file),
            "--target-timeout",
            str(timeout),
        ]
    else:
        if target_file is not None or position is None or len(position) != 3:
            raise ValueError("queued peer requires the owner's exact three-coordinate target")
        if (stop_ready is None) != (stop_release is None):
            raise ValueError("queued peer START/STOP barrier requires both ready and release files")
        command = [sys.executable, str(SCRIPTS / "phase1-smoke.py")]
    command.extend(
        (
            "--host", "127.0.0.1", "--port", str(port),
            "--timeout", str(min(timeout, 120.0)),
            "--allow-variable-spawn", "--allow-uncompressed", "--fabric-server-budget",
            "--username", username,
            "--m3-break-block", "auto" if owner else ",".join(map(str, position or ())),
            "--m3-break-block-state-id", "auto" if owner else "519",
            "--m3-break-final-state-id", "0",
            "--m3-break-ready-file", str(ready),
            "--m3-break-release-file", str(release),
            "--report", str(report),
        )
    )
    if stop_ready is not None:
        command.extend(("--m3-break-stop-ready-file", str(stop_ready)))
        command.extend(("--m3-break-stop-release-file", str(stop_release)))
    return command


def validate_queued_peer_failure(
    log_text: str,
    runtime_exit: int,
    owner_username: str,
    peer_username: str,
    peer_client_log: str,
) -> dict[str, object]:
    if runtime_exit != 0:
        raise ValueError("the expected participant failure did not finish the terminal stop-drain profile")
    if "Gamerule spawnRadius is now set to: 0" not in log_text:
        raise ValueError("the two real clients did not share the bounded test spawn")
    opened = [
        line for line in log_text.splitlines()
        if line.startswith("RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED ")
    ]
    if len(opened) != 2:
        raise ValueError(f"expected exactly two Java-bound Rust sessions, got {len(opened)}")
    by_username = {STOP_DRAIN.field(line, "username"): line for line in opened}
    if set(by_username) != {owner_username, peer_username}:
        raise ValueError("the live server did not bind the two expected player identities")
    owner = by_username[owner_username]
    peer = by_username[peer_username]
    bound = [
        line for line in log_text.splitlines()
        if line.startswith("RS_FABRIC_M3_RUST_PLAYER_BOUND ")
    ]
    bound_by_username = {STOP_DRAIN.field(line, "username"): line for line in bound}
    if len(bound) != 2 or set(bound_by_username) != {
        owner_username, peer_username
    }:
        raise ValueError("both real Minecraft clients did not complete player binding")
    for username, opened_session in by_username.items():
        bound_session = bound_by_username[username]
        if any(
            STOP_DRAIN.field(bound_session, field) != STOP_DRAIN.field(opened_session, field)
            for field in ("generation", "uuid")
        ):
            raise ValueError("a bound player identity did not match its opened Rust session")
    if any(f"{username} joined the game" not in log_text for username in (owner_username, peer_username)):
        raise ValueError("both Protocol 763 clients did not complete the Minecraft world join")
    owner_generation = STOP_DRAIN.field(owner, "generation")
    peer_generation = STOP_DRAIN.field(peer, "generation")
    if owner_generation == peer_generation or STOP_DRAIN.field(owner, "uuid") == STOP_DRAIN.field(peer, "uuid"):
        raise ValueError("the two live clients did not receive distinct Rust generations and UUIDs")

    peer_start = STOP_DRAIN.one_line(
        peer_client_log,
        "M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_READY ",
        "queued peer START send barrier",
    )
    try:
        peer_start_sequence = int(STOP_DRAIN.field(peer_start, "start_sequence"))
        peer_stop_sequence = int(STOP_DRAIN.field(peer_start, "stop_sequence"))
    except ValueError as error:
        raise ValueError("queued peer did not report valid START/STOP sequence numbers") from error

    intents = [
        line for line in log_text.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
    ]
    if len(intents) != 2:
        raise ValueError(f"expected only the owner's START/STOP intents, got {len(intents)}")
    identity_fields = (
        "generation", "uuid", "world_id", "epoch", "operation_sequence", "idempotency_key", "position"
    )
    intent_identities = [
        {name: STOP_DRAIN.field(line, name) for name in identity_fields}
        for line in intents
    ]
    if (
        [STOP_DRAIN.field(line, "phase") for line in intents] != ["start", "stop"]
        or intent_identities[0] != intent_identities[1]
        or intent_identities[0]["generation"] != owner_generation
        or intent_identities[0]["uuid"] != STOP_DRAIN.field(owner, "uuid")
    ):
        raise ValueError("the only dispatched action was not the owner's exact START/STOP pair")

    gate = STOP_DRAIN.one_line(
        log_text, "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED ", "durability gate arm"
    )
    owner_claim = STOP_DRAIN.one_line(
        log_text, "RS_FABRIC_M3_ACTION_BACKPRESSURE_OWNER ", "owner START claim"
    )
    deferred = STOP_DRAIN.one_line(
        log_text, "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED ", "queued peer START"
    )
    try:
        deferred_packet_sequence = int(STOP_DRAIN.field(deferred, "packet_sequence"))
    except ValueError as error:
        raise ValueError("queued peer deferred START had an invalid packet sequence") from error
    if (
        STOP_DRAIN.field(owner_claim, "generation") != owner_generation
        or STOP_DRAIN.field(owner_claim, "phase") != "start"
        or log_text.index(owner_claim) >= log_text.index(deferred)
        or log_text.index(deferred) >= log_text.index(gate)
    ):
        raise ValueError("queued peer START was not deferred before the owner STOP armed durability")
    if (
        STOP_DRAIN.field(gate, "generation") != owner_generation
        or STOP_DRAIN.field(deferred, "generation") != peer_generation
        or STOP_DRAIN.field(deferred, "owner") != owner_generation
        or deferred_packet_sequence != peer_start_sequence
        or peer_start_sequence <= 0
        or peer_stop_sequence != peer_start_sequence + 1
        or STOP_DRAIN.field(gate, "position") != intent_identities[0]["position"]
    ):
        raise ValueError(
            "the peer START packet sequence was not held behind the exact owner's pending durability gate"
        )

    failed = STOP_DRAIN.one_line(
        log_text, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED ", "participant force failure"
    )
    injected = STOP_DRAIN.one_line(
        log_text, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ", "participant failure injection"
    )
    expected = STOP_DRAIN.one_line(
        log_text, "RS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED ", "Rust failure acknowledgement"
    )
    if (
        STOP_DRAIN.field(injected, "artifact") != "participant"
        or STOP_DRAIN.field(injected, "boundary") != "file"
        or STOP_DRAIN.field(failed, "durable_receipt") != "false"
        or STOP_DRAIN.field(failed, "restart_reconciliation_required") != "true"
        or STOP_DRAIN.field(expected, "generation") != owner_generation
        or STOP_DRAIN.field(expected, "accepted_action_receipts") != "1"
        or STOP_DRAIN.field(expected, "durable_receipt") != "false"
        or STOP_DRAIN.field(expected, "packet_gate_released") != "false"
        or STOP_DRAIN.field(expected, "rust_grants") != STOP_DRAIN.field(expected, "java_acks")
        or int(STOP_DRAIN.field(expected, "java_acks")) < 40
    ):
        raise ValueError("the owner's failed force was accepted or failed to preserve its exact closed gate")

    forbidden = (
        "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED ",
        "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT ",
        "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED ",
        "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ",
        "RS_FABRIC_M3_WORLD_ACTION_GATE_RELEASED ",
    )
    if any(prefix in log_text for prefix in forbidden):
        raise ValueError("a durable receipt or packet release followed the participant force failure")
    if any(STOP_DRAIN.field(line, "generation") == peer_generation for line in intents):
        raise ValueError("the queued peer was promoted to a Java action before shutdown")

    closed = [
        line for line in log_text.splitlines()
        if "RS_FABRIC_M3_RUST_PLAYER_CLOSED " in line
        and STOP_DRAIN.field(line, "reason") == "Minecraft_server_stopped"
    ]
    if len(closed) != 2 or {STOP_DRAIN.field(line, "generation") for line in closed} != {
        owner_generation, peer_generation
    }:
        raise ValueError("Fabric SERVER_STOPPED did not close both exact generations")
    references = STOP_DRAIN.one_line(
        log_text, "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED ", "Fabric stop references"
    )
    if any(STOP_DRAIN.field(references, key) != "true" for key in ("server", "server_thread")):
        raise ValueError("Fabric SERVER_STOPPED did not release its server and thread references")
    drained = STOP_DRAIN.one_line(
        log_text, "RS_FABRIC_M3_RUST_TRANSPORT_STOP_DRAIN_COMPLETE ", "two-session stop-drain"
    )
    if any(STOP_DRAIN.field(drained, key) != "2" for key in ("retired_sessions", "completed_sessions")):
        raise ValueError("Rust stop-drain did not retire both player generations")
    if "STATUS_OK version=1.20.1 protocol=763" not in peer_client_log:
        raise ValueError("queued peer did not use the real Protocol 763 status/login flow")
    position = list(map(int, intent_identities[0]["position"].split(",")))
    disconnect = next(
        (marker for marker in ("EOFError:", "ConnectionResetError:") if marker in peer_client_log),
        None,
    )
    if (
        f"position=({position[0]}, {position[1]}, {position[2]})" not in peer_start
        or peer_start_sequence <= 0
        or peer_stop_sequence != peer_start_sequence + 1
        or "M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_RELEASED " in peer_client_log
        or "M3_PLAYER_BLOCK_BREAK_OK " in peer_client_log
        or disconnect is None
        or peer_client_log.index(peer_start) >= peer_client_log.index(disconnect)
    ):
        raise ValueError("queued peer did not disconnect with START sent while STOP remained held")
    return {
        "ownerGeneration": int(owner_generation),
        "peerGeneration": int(peer_generation),
        "queuedStartGeneration": int(STOP_DRAIN.field(deferred, "generation")),
        "queuedStartOwnerGeneration": int(STOP_DRAIN.field(deferred, "owner")),
        "onlyOwnerStartStopDispatched": True,
        "participantForceFailed": True,
        "durableReceiptAccepted": False,
        "packetGateReleased": False,
        "peerStoppedBeforeStopPacket": True,
        "bothSessionsRetired": True,
    }


def validate_reconciliation(
    fault_log: str,
    fault_exit: int,
    owner_client_log: str,
    peer_client_log: str,
    recovery_log: str,
    recovery_exit: int,
    world_before: str,
    world_after: str,
    participant_before: dict[str, object],
    participant_after: dict[str, object],
    restart_client: dict[str, object],
    owner_username: str,
    peer_username: str,
) -> dict[str, object]:
    if world_before != world_after:
        raise ValueError("restart opened a different Minecraft world identity")
    if "All dimensions are saved" not in fault_log:
        raise ValueError("terminal SERVER_STOPPED did not finish saving the Minecraft world")
    peer = validate_queued_peer_failure(
        fault_log, fault_exit, owner_username, peer_username, peer_client_log
    )
    action = RECOVERY.verify_faulted_action(fault_log, world_before, FAILURE_BOUNDARY)
    RECOVERY.verify_client_action_attempt(owner_client_log, fault_log, action["position"])
    pending = RECOVERY.verify_pending_participant(participant_before, world_before, action)
    recovery = RECOVERY.verify_recovery(recovery_log, world_before, action, pending)
    if recovery_exit != 0 or "All dimensions are saved" not in recovery_log:
        raise ValueError("same-world restart did not finish a clean Minecraft server stop")
    committed = RECOVERY.phase4_smoke.m3_persisted_receipt_fields(
        participant_after.get("committed_receipt")
    )
    if (
        committed != pending
        or participant_after.get("pending_receipt") != ""
        or participant_after.get("rollback_receipt") != ""
    ):
        raise ValueError("restart did not promote the exact pending owner action receipt")
    RECOVERY.verify_participant_file_recovery_owners(participant_after)
    RECONCILE.validate_air_readback(restart_client, action["position"])
    return {
        "queuedPeer": peer,
        "ownerAction": action,
        "recovery": recovery,
        "restartReadback": {"position": action["position"], "stateId": 0},
        "worldIdentityPreserved": True,
        "ownerPendingReceiptPromotedExactly": True,
    }


def read_world_id(path: Path) -> str:
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"missing or unsafe world identity file: {path}")
    world_id = json.loads(path.read_text(encoding="utf-8")).get("world_id")
    if not isinstance(world_id, str) or str(uuid.UUID(world_id)) != world_id:
        raise ValueError("world identity is not a canonical UUID")
    return world_id


def _wait_client(process: subprocess.Popen[bytes], timeout: float) -> int:
    try:
        return process.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        TRAVEL.terminate_runtime(process)
        raise TimeoutError("headless Protocol 763 client did not stop after the Fabric server")


def _set_shared_spawn_radius_zero(
    process: subprocess.Popen[bytes], runtime_log: Path, timeout: float
) -> str:
    if process.stdin is None:
        raise RuntimeError("hybrid Fabric runtime has no command input for deterministic player spawn")
    process.stdin.write(b"gamerule spawnRadius 0\n")
    process.stdin.flush()
    marker = "Gamerule spawnRadius is now set to: 0"
    TIME.wait_for_log_marker(runtime_log, marker, process, timeout)
    return marker


def _remove_private_tree(path: Path, parent: Path) -> None:
    if path.parent != parent or path.is_symlink():
        raise ValueError(f"refusing to remove unexpected task-owned directory: {path}")
    if not path.exists():
        return
    if not path.is_dir():
        raise ValueError(f"task-owned cleanup target is not a directory: {path}")
    for current, directories, _files in os.walk(path, topdown=False, followlinks=False):
        current_path = Path(current)
        current_path.chmod(0o700)
        for name in directories:
            child = current_path / name
            if child.is_symlink():
                child.unlink()
            else:
                child.chmod(0o700)
    shutil.rmtree(path)


def run(args: argparse.Namespace) -> dict[str, object]:
    source = TRAVEL.clean_source_identity()
    runtime = args.runtime.expanduser().resolve(strict=True)
    template = args.server_template.expanduser().resolve(strict=True)
    artifact_directory = args.artifact_directory.expanduser().resolve(strict=True)
    java_home = args.java_home.expanduser().resolve(strict=True)
    if not runtime.is_file() or not os.access(runtime, os.X_OK):
        raise ValueError("runtime must be an executable regular file")
    if not all(path.is_dir() for path in (template, artifact_directory, java_home)):
        raise ValueError("Fabric template, exact artifact bundle, and Java 17 home must be directories")
    if TIME.sha256(template / "server.jar") != TIME.SERVER_JAR_SHA256:
        raise ValueError("Fabric server template is not pinned to Minecraft 1.20.1")
    for name, digest in ARTIFACTS.items():
        artifact = artifact_directory / name
        if artifact.is_symlink() or not artifact.is_file() or TIME.sha256(artifact) != digest:
            raise ValueError(f"M3 runtime artifact pin mismatch: {name}")

    evidence_argument = args.evidence_directory.expanduser()
    evidence = RECOVERY.prepare_private_evidence_directory(evidence_argument)
    build_record_path = args.runtime_build_record.expanduser()
    if build_record_path.is_symlink() or not build_record_path.is_file():
        raise ValueError("runtime build record must be a regular file outside the source worktree")
    if ROOT in (build_record_path.resolve(), *build_record_path.resolve().parents):
        raise ValueError("runtime build record must be outside the source worktree")
    build_record = json.loads(build_record_path.read_text(encoding="utf-8"))
    runtime_sha256 = TIME.sha256(runtime)
    RECONCILE.validate_runtime_build_record(source, build_record, runtime_sha256)

    run_id = uuid.uuid4().hex[:12]
    directory = evidence / f"m3-queued-peer-force-failure-{run_id}"
    directory.mkdir(mode=0o700)
    fixture = directory / "server"
    temp_fault = directory / "tmp-fault"
    cache_fault = directory / "xdg-cache-fault"
    runtime_artifacts = directory / "runtime-artifacts"
    xdg_cache_fault = cache_fault
    temp_recovery = directory / "tmp-recovery"
    cache_recovery = directory / "xdg-cache-recovery"

    owner_username = f"M3QA{run_id[:6]}"
    peer_username = f"M3QB{run_id[:6]}"
    runtime_log = directory / "fault-server.log"
    owner_log = directory / "owner-client.log"
    peer_log = directory / "queued-peer-client.log"
    owner_report = directory / "owner-client.json"
    peer_report = directory / "queued-peer-client.json"
    target_file = directory / "prepared-action-target.json"
    owner_ready = directory / "owner-ready"
    owner_release = directory / "owner-release"
    owner_stop_ready = directory / "owner-stop-ready"
    owner_stop_release = directory / "owner-stop-release"
    peer_ready = directory / "peer-ready"
    peer_release = directory / "peer-release"
    peer_stop_ready = directory / "peer-stop-ready"
    peer_stop_release = directory / "peer-stop-release"
    runtime_process = owner_process = peer_process = None
    fixture_created = False
    result: dict[str, object] | None = None
    java_port, rust_port = TIME.reserve_port(), TIME.reserve_port()
    while java_port == rust_port:
        rust_port = TIME.reserve_port()
    try:
        temp_fault.mkdir(mode=0o700)
        cache_fault.mkdir(mode=0o700)
        runtime_artifacts.mkdir(mode=0o700)
        for name in ARTIFACTS:
            shutil.copy2(artifact_directory / name, runtime_artifacts / name)
        fixture_created = True
        TRAVEL.copy_fixture(
            template,
            fixture,
            runtime_artifacts / "rs-fabric-frontend-0.1.0.jar",
            java_port,
            run_id,
        )
        STOP_DRAIN.configure_online_mode(fixture)
        world_name = RECOVERY._world_name(fixture)
        environment = {
            "HOME": str(Path.home()),
            "PATH": str(java_home / "bin") + os.pathsep + os.environ.get("PATH", "/usr/bin:/bin"),
            "JAVA_HOME": str(java_home),
            "TMPDIR": str(temp_fault),
            "XDG_CACHE_HOME": str(xdg_cache_fault),
            "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
            "RS_FABRIC_JDK17_HOME": str(java_home),
            "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(runtime_artifacts),
            FAILURE_ENV: FAILURE_BOUNDARY,
        }
        with runtime_log.open("xb") as output:
            runtime_process = subprocess.Popen(
                [
                    str(runtime), "--m3-hybrid-server", str(fixture), "2",
                    "--offline-loopback", "--rust-player-action-once",
                ],
                cwd=fixture,
                env=environment,
                stdin=subprocess.PIPE,
                stdout=output,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        TIME.wait_for_log_marker(
            runtime_log, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ", runtime_process, args.timeout
        )
        TIME.wait_for_log_marker(runtime_log, "Done (", runtime_process, args.timeout)
        spawn_radius_marker = _set_shared_spawn_radius_zero(
            runtime_process, runtime_log, args.timeout
        )

        owner_command = _player_command(
            username=owner_username,
            port=rust_port,
            timeout=args.timeout,
            report=owner_report,
            ready=owner_ready,
            release=owner_release,
            owner=True,
            target_file=target_file,
            stop_ready=owner_stop_ready,
            stop_release=owner_stop_release,
        )
        with owner_log.open("xb") as output:
            owner_process = subprocess.Popen(
                owner_command,
                cwd=ROOT,
                env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"},
                stdin=subprocess.DEVNULL,
                stdout=output,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        TIME.wait_for_log_marker(
            runtime_log, RECOVERY.ACTION_BASELINE_PREPARED, runtime_process, args.timeout
        )
        baseline_position = RECOVERY.prepared_baseline_position(
            runtime_log.read_text(encoding="utf-8", errors="replace")
        )
        world_identity_path = fixture / world_name / ".rs-fabric-world-identity.json"
        world_before = read_world_id(world_identity_path)
        RECONCILE.write_prepared_action_target(target_file, world_before, baseline_position)
        wait_for_file(owner_ready, owner_process, args.timeout)
        peer_command = _player_command(
            username=peer_username,
            port=rust_port,
            timeout=min(args.timeout, 120.0),
            report=peer_report,
            ready=peer_ready,
            release=peer_release,
            owner=False,
            position=baseline_position,
            stop_ready=peer_stop_ready,
            stop_release=peer_stop_release,
        )
        with peer_log.open("xb") as output:
            peer_process = subprocess.Popen(
                peer_command,
                cwd=ROOT,
                env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"},
                stdin=subprocess.DEVNULL,
                stdout=output,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        wait_for_file(peer_ready, peer_process, args.timeout)

        owner_release.write_text("release\n", encoding="ascii")
        wait_for_file(owner_stop_ready, owner_process, args.timeout)
        TIME.wait_for_log_marker(
            runtime_log,
            "RS_FABRIC_M3_ACTION_BACKPRESSURE_OWNER ",
            runtime_process,
            args.timeout,
        )
        peer_release.write_text("release\n", encoding="ascii")
        wait_for_file(peer_stop_ready, peer_process, args.timeout)
        TIME.wait_for_log_marker(
            runtime_log,
            "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED ",
            runtime_process,
            args.timeout,
        )
        owner_stop_release.write_text("release\n", encoding="ascii")
        TIME.wait_for_log_marker(
            runtime_log, RECOVERY.PARTICIPANT_FAILED, runtime_process, args.timeout
        )
        fault_exit = runtime_process.wait(timeout=args.timeout)
        owner_exit = _wait_client(owner_process, 30.0)
        peer_exit = _wait_client(peer_process, 30.0)
        runtime_text = runtime_log.read_text(encoding="utf-8", errors="replace")
        owner_text = owner_log.read_text(encoding="utf-8", errors="replace")
        peer_text = peer_log.read_text(encoding="utf-8", errors="replace")
        if peer_stop_release.exists() or peer_stop_release.is_symlink():
            raise ValueError("the queued peer STOP barrier was unexpectedly released")
        queued = validate_queued_peer_failure(
            runtime_text, fault_exit, owner_username, peer_username, peer_text
        )
        action = RECOVERY.verify_faulted_action(runtime_text, world_before, FAILURE_BOUNDARY)
        if action["position"] != baseline_position:
            raise ValueError("the failed owner action changed the exact server-prepared target")
        RECOVERY.verify_client_action_attempt(owner_text, runtime_text, baseline_position)
        participant = fixture / world_name / RECOVERY.wal_smoke.PARTICIPANT_RELATIVE_PATH
        participant_before = RECOVERY.wal_smoke._read_participant(
            RECOVERY.phase4_smoke, participant
        )
        pending = RECOVERY.verify_pending_participant(participant_before, world_before, action)
        before_snapshot = RECOVERY.wal_smoke.snapshot_participant(
            RECOVERY.phase4_smoke,
            participant,
            directory,
            evidence,
            "participant-before-restart.dat",
        )

        restart = RECOVERY._start_recovery_server(
            runtime,
            fixture,
            runtime_artifacts,
            java_home,
            directory,
            args.timeout,
            owner_username,
            baseline_position,
        )
        recovery_text = restart["log"].read_text(encoding="utf-8", errors="replace")
        world_after = read_world_id(world_identity_path)
        participant_after = RECOVERY.wal_smoke._read_participant(
            RECOVERY.phase4_smoke, participant
        )
        acceptance = validate_reconciliation(
            runtime_text,
            fault_exit,
            owner_text,
            peer_text,
            recovery_text,
            restart["exitCode"],
            world_before,
            world_after,
            participant_before,
            participant_after,
            restart["client"],
            owner_username,
            peer_username,
        )
        result = {
            "schemaVersion": 1,
            "result": "passed",
            **source,
            **acceptance,
            "capturedAtUtc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "minecraft": "1.20.1",
            "protocol": 763,
            "failureBoundary": FAILURE_BOUNDARY,
            "worldId": world_before,
            "position": baseline_position,
            "ownerClientExitCode": owner_exit,
            "queuedPeerClientExitCode": peer_exit,
            "runtimeExitCode": fault_exit,
            "restartExitCode": restart["exitCode"],
            "runtimeSha256": runtime_sha256,
            "runtimeBuildRecord": str(build_record_path),
            "artifactSha256": {
                name: TIME.sha256(runtime_artifacts / name) for name in ARTIFACTS
            },
            "serverJarSha256": TIME.sha256(fixture / "server.jar"),
            "participantBeforeRestart": before_snapshot,
            "participantAfterRestart": participant_after,
            "ownerLog": {"path": owner_log.name, "sha256": TIME.sha256(owner_log)},
            "peerLog": {"path": peer_log.name, "sha256": TIME.sha256(peer_log)},
            "faultServerLog": {"path": runtime_log.name, "sha256": TIME.sha256(runtime_log)},
            "recoveryServerLog": {"path": restart["log"].name, "sha256": restart["logSha256"]},
            "restartClient": restart["client"],
            "spawnRadius": 0,
            "spawnRadiusCommandMarker": spawn_radius_marker,
            "displayUsed": False,
            "audioUsed": False,
            "prismLaunched": False,
            "desktopInputUsed": False,
            "githubActionsDispatched": False,
            "taskFixtureCleanupComplete": True,
        }
    finally:
        for process in (peer_process, owner_process, runtime_process):
            if process is not None and process.poll() is None:
                TRAVEL.terminate_runtime(process)
        if fixture_created:
            TRAVEL.cleanup_fixture(fixture)
            if fixture.exists():
                _remove_private_tree(fixture, directory)
        for path in (temp_fault, cache_fault, runtime_artifacts):
            _remove_private_tree(path, directory)
        for path in (temp_recovery, cache_recovery):
            _remove_private_tree(path, directory)

    RECONCILE.validate_task_cleanup(
        (fixture, temp_fault, cache_fault, runtime_artifacts, temp_recovery, cache_recovery)
    )
    if result is None:
        raise RuntimeError("queued-peer failure runner exited without validated evidence")
    result["fixtureRemoved"] = not fixture.exists()
    result["taskTemporaryDirectoriesRemoved"] = True
    result_path = directory / "result.json"
    result["resultPath"] = str(result_path)
    result_path.write_text(json.dumps(result, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print("M3_QUEUED_PEER_FORCE_FAILURE_RECOVERY_OK " + json.dumps(result, sort_keys=True))
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    for name in (
        "runtime", "server-template", "artifact-directory", "java-home",
        "runtime-build-record", "evidence-directory",
    ):
        parser.add_argument(f"--{name}", type=Path, required=True)
    parser.add_argument("--timeout", type=float, default=180.0)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 600:
        parser.error("timeout must be between 30 and 600 seconds")
    run(args)


if __name__ == "__main__":
    main()

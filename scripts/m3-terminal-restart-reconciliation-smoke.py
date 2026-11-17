#!/usr/bin/env python3
"""Prove a failed M3 participant receipt survives terminal stop and same-world recovery."""

from __future__ import annotations

import argparse
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import uuid


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
sys.dont_write_bytecode = True
sys.path.insert(0, str(SCRIPTS))


def load_script(name: str, module_name: str):
    spec = importlib.util.spec_from_file_location(module_name, SCRIPTS / name)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot import local M3 helper {name}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = module
    spec.loader.exec_module(module)
    return module


RECOVERY = load_script(
    "m3-persistent-region-force-recovery-smoke.py",
    "m3_terminal_restart_recovery_helpers",
)
STOP_DRAIN = load_script(
    "m3-terminal-stop-drain-live-smoke.py",
    "m3_terminal_restart_stop_drain_helpers",
)
ACTION = RECOVERY.action_smoke
TIME = RECOVERY.time_smoke
TRAVEL = load_script(
    "m3-travel-fabric-callback-smoke.py",
    "m3_terminal_restart_travel_helpers",
)
ACTION_CLIENT = load_script(
    "m3-terminal-restart-action-client.py",
    "m3_terminal_restart_action_client_helpers",
)
FAILURE_BOUNDARY = "participant-file"
FAILURE_MARKER = RECOVERY.PARTICIPANT_FAILED
RUNTIME_BUILD_COMMAND = (
    "cargo build --locked --features jvm-callback -p rs-fabric-runtime --bin rs-fabric-runtime"
)


def read_world_id(path: Path) -> str:
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"missing or unsafe world identity file: {path}")
    value = json.loads(path.read_text(encoding="utf-8")).get("world_id")
    if not isinstance(value, str) or str(uuid.UUID(value)) != value:
        raise ValueError("world identity is not a canonical UUID")
    return value


def validate_air_readback(client: dict[str, object], position: list[int]) -> None:
    blocks = client.get("chunkBlockStates")
    if not isinstance(blocks, list) or not any(
        isinstance(item, dict)
        and item.get("position") == position
        and item.get("stateId") == 0
        for item in blocks
    ):
        raise ValueError("Protocol 763 client did not read recovered Air from the restarted world")


def validate_runtime_build_record(
    source_identity: dict[str, object], build_record: dict[str, object], runtime_sha256: str
) -> dict[str, object]:
    expected_keys = {
        "schemaVersion",
        "result",
        "command",
        "sourceRevision",
        "sourceTree",
        "runtimeSha256",
    }
    if set(build_record) != expected_keys or build_record.get("schemaVersion") != 1:
        raise ValueError("runtime build record is not the expected schema-one identity")
    if (
        build_record.get("result") != "passed"
        or build_record.get("command") != RUNTIME_BUILD_COMMAND
        or build_record.get("sourceRevision") != source_identity.get("sourceRevision")
        or build_record.get("sourceTree") != source_identity.get("sourceTree")
        or build_record.get("runtimeSha256") != runtime_sha256
    ):
        raise ValueError("runtime binary hash or build source does not match the exact clean test source")
    return build_record


def _task_path_exists(path: Path) -> bool:
    return path.exists() or path.is_symlink()


def validate_task_cleanup(paths: tuple[Path, ...]) -> None:
    remaining = [str(path) for path in paths if _task_path_exists(path)]
    if remaining:
        raise RuntimeError(f"task fixture or temporary directories remain; refusing to report success: {remaining}")


def validate_reconciliation(
    fault_log: str,
    fault_exit: int,
    action_client_log: str,
    recovery_log: str,
    recovery_exit: int,
    world_before: str,
    world_after: str,
    participant_before: dict[str, object],
    participant_after: dict[str, object],
    restart_client: dict[str, object],
) -> dict[str, object]:
    if world_before != world_after:
        raise ValueError("restart opened a different Minecraft world identity")
    if "All dimensions are saved" not in fault_log:
        raise ValueError("terminal SERVER_STOPPED did not save all dimensions")
    stop = STOP_DRAIN.validate_stop_drain(fault_log, fault_exit)
    action = RECOVERY.verify_faulted_action(fault_log, world_before, FAILURE_BOUNDARY)
    RECOVERY.verify_client_action_attempt(action_client_log, fault_log, action["position"])
    pending = RECOVERY.verify_pending_participant(participant_before, world_before, action)
    recovery = RECOVERY.verify_recovery(recovery_log, world_before, action, pending)
    if recovery_exit != 0 or "All dimensions are saved" not in recovery_log:
        raise ValueError("same-world reconciliation did not finish a clean server restart")
    committed_data = participant_after
    committed = RECOVERY.phase4_smoke.m3_persisted_receipt_fields(
        committed_data.get("committed_receipt")
    )
    if (
        committed != pending
        or committed_data.get("pending_receipt") != ""
        or committed_data.get("rollback_receipt") != ""
    ):
        raise ValueError("restart did not promote and clear the exact pending participant receipt")
    RECOVERY.verify_participant_file_recovery_owners(committed_data)
    validate_air_readback(restart_client, action["position"])
    return {
        "stopDrain": stop,
        "action": action,
        "recovery": recovery,
        "restartReadback": {"position": action["position"], "stateId": 0},
        "worldIdentityPreserved": True,
        "pendingReceiptPromotedExactly": True,
    }


def _private_run_directory(evidence: Path, run_id: str) -> Path:
    run_directory = evidence / f"m3-terminal-restart-reconciliation-{run_id}"
    run_directory.mkdir(mode=0o700)
    return run_directory


def _fault_action_client_command(
    directory: Path,
    target_file: Path,
    rust_port: int,
    timeout: float,
    username: str,
) -> tuple[list[str], Path, Path]:
    """Break the prepared Glass during the one required player session."""
    phase1_command, report, log = RECOVERY._client_command(
        directory, 1, rust_port, timeout, username, break_action=True
    )
    command = [
        phase1_command[0],
        str(SCRIPTS / "m3-terminal-restart-action-client.py"),
        "--target-position-file",
        str(target_file),
        "--target-timeout",
        str(timeout),
        *phase1_command[2:],
    ]
    return command, report, log


def write_prepared_action_target(
    path: Path, world_id: str, position: list[int]
) -> dict[str, object]:
    if path.is_symlink() or path.exists():
        raise ValueError("server action target record must be new and regular")
    if path.parent.is_symlink() or not path.parent.is_dir():
        raise ValueError("server action target parent must be a regular directory")
    record: dict[str, object] = {
        "schemaVersion": 1,
        "worldId": world_id,
        "position": position,
        "stateId": 519,
    }
    ACTION_CLIENT.validate_target_record(record)
    temporary = path.with_name(path.name + ".tmp")
    if temporary.is_symlink() or temporary.exists():
        raise ValueError("server action target staging record must be new")
    temporary.write_text(json.dumps(record, sort_keys=True) + "\n", encoding="utf-8")
    temporary.chmod(0o600)
    temporary.replace(path)
    return record


def validate_recovery_fixture_marker(fixture: Path) -> Path:
    marker = fixture / RECOVERY.ACTION_FIXTURE_MARKER
    if marker.is_symlink() or not marker.is_file():
        raise ValueError("recovery fixture is missing a regular action ownership marker")
    if marker.read_text(encoding="ascii") != RECOVERY.ACTION_FIXTURE_MARKER_TEXT:
        raise ValueError("recovery fixture action ownership marker has unexpected content")
    return marker


def validate_recovery_action_position(
    action: dict[str, object], baseline_position: list[int]
) -> list[int]:
    position = action.get("position")
    if position != baseline_position:
        raise ValueError("client action did not target the exact durable Glass baseline")
    return position


def task_file_evidence(directory: Path, filename: str) -> dict[str, str]:
    if Path(filename).name != filename:
        raise ValueError("task evidence file must be an immediate run-directory child")
    path = directory / filename
    if path.parent != directory or path.is_symlink() or not path.is_file():
        raise ValueError(f"task evidence file must be a regular run output: {filename}")
    return {"path": path.name, "sha256": TIME.sha256(path)}


def _remove_task_directory(run_directory: Path, path: Path) -> None:
    if path.parent != run_directory or path.is_symlink() or not path.is_dir():
        raise ValueError(f"refusing to remove an unexpected task directory: {path}")
    shutil.rmtree(path)


def run(args: argparse.Namespace) -> dict[str, object]:
    source = TRAVEL.clean_source_identity()
    runtime_argument = args.runtime.expanduser()
    if runtime_argument.is_symlink():
        raise ValueError("runtime must not be a symbolic link")
    runtime = runtime_argument.resolve(strict=True)
    template = args.server_template.resolve(strict=True)
    artifacts = args.artifact_directory.resolve(strict=True)
    java_home = args.java_home.resolve(strict=True)
    if not runtime.is_file() or not os.access(runtime, os.X_OK):
        raise ValueError("runtime must be an executable regular file")
    if not all(path.is_dir() for path in (template, artifacts, java_home)):
        raise ValueError("Fabric template, artifacts, and Java 17 home must be directories")
    if TIME.sha256(template / "server.jar") != TIME.SERVER_JAR_SHA256:
        raise ValueError("Fabric template is not pinned to Minecraft 1.20.1")
    artifact_sources: dict[str, Path] = {}
    for name, digest in STOP_DRAIN.ARTIFACTS.items():
        artifact = artifacts / name
        if not artifact.is_file() and name == "rs-fabric-frontend-0.1.0.jar":
            artifact = template / "mods" / name
        if artifact.is_symlink() or not artifact.is_file() or TIME.sha256(artifact) != digest:
            raise ValueError(f"M3 runtime artifact pin mismatch: {name}")
        artifact_sources[name] = artifact

    evidence_argument = args.evidence_directory.expanduser()
    evidence_resolved = evidence_argument.resolve()
    if ROOT in (evidence_resolved, *evidence_resolved.parents):
        raise ValueError("evidence output must be outside the source worktree to preserve clean source identity")
    evidence = RECOVERY.prepare_private_evidence_directory(evidence_argument)
    build_record_path = args.runtime_build_record.expanduser()
    if build_record_path.is_symlink() or not build_record_path.is_file():
        raise ValueError("runtime build record must be a regular file outside the source worktree")
    if ROOT in (build_record_path.resolve(), *build_record_path.resolve().parents):
        raise ValueError("runtime build record must be outside the source worktree")
    build_record = json.loads(build_record_path.read_text(encoding="utf-8"))
    runtime_sha256 = TIME.sha256(runtime)
    validate_runtime_build_record(source, build_record, runtime_sha256)

    run_id = uuid.uuid4().hex[:12]
    directory = _private_run_directory(evidence, run_id)
    fixture = directory / "server"
    temp_fault = directory / "tmp-fault"
    cache_fault = directory / "xdg-cache-fault"
    runtime_artifacts = directory / "runtime-artifacts"
    runtime_log = directory / "terminal-server.log"
    action_log = directory / "action-client.log"
    username = "M3Reconcile" + run_id[:5]
    fault_process = action_process = None
    result: dict[str, object] | None = None
    try:
        temp_fault.mkdir(mode=0o700)
        cache_fault.mkdir(mode=0o700)
        runtime_artifacts.mkdir(mode=0o700)
        for name, source_path in artifact_sources.items():
            shutil.copy2(source_path, runtime_artifacts / name)
        java_port, rust_port = TIME.reserve_port(), TIME.reserve_port()
        while java_port == rust_port:
            rust_port = TIME.reserve_port()
        frontend = artifact_sources["rs-fabric-frontend-0.1.0.jar"]
        TRAVEL.copy_fixture(template, fixture, frontend, java_port, run_id)
        STOP_DRAIN.configure_online_mode(fixture)
        world_name = RECOVERY._world_name(fixture)
        environment = {
            "HOME": str(Path.home()),
            "PATH": str(java_home / "bin") + os.pathsep + os.environ.get("PATH", "/usr/bin:/bin"),
            "JAVA_HOME": str(java_home),
            "TMPDIR": str(temp_fault),
            "XDG_CACHE_HOME": str(cache_fault),
            "PYTHONDONTWRITEBYTECODE": "1",
            "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
            "RS_FABRIC_JDK17_HOME": str(java_home),
            "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(runtime_artifacts),
            **RECOVERY.failure_injection_environment(FAILURE_BOUNDARY),
        }
        with runtime_log.open("xb") as output:
            fault_process = subprocess.Popen(
                ACTION._server_command(runtime, fixture, action_once=True),
                cwd=fixture,
                env=environment,
                stdin=subprocess.PIPE,
                stdout=output,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        TIME.wait_for_log_marker(
            runtime_log,
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ",
            fault_process,
            args.timeout,
        )
        TIME.wait_for_log_marker(runtime_log, "Done (", fault_process, args.timeout)

        action_target_path = directory / "prepared-action-target.json"
        command, _action_report, action_log = _fault_action_client_command(
            directory, action_target_path, rust_port, args.timeout, username
        )
        client_environment = {
            **os.environ,
            "PYTHONDONTWRITEBYTECODE": "1",
        }
        with action_log.open("xb") as output:
            action_process = subprocess.Popen(
                command,
                cwd=ROOT,
                env=client_environment,
                stdout=output,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        TIME.wait_for_log_marker(
            runtime_log, RECOVERY.ACTION_BASELINE_PREPARED, fault_process, args.timeout
        )
        baseline_position = RECOVERY.prepared_baseline_position(
            runtime_log.read_text(encoding="utf-8", errors="replace")
        )
        world_identity_path = fixture / world_name / ".rs-fabric-world-identity.json"
        world_before = read_world_id(world_identity_path)
        action_target = write_prepared_action_target(
            action_target_path, world_before, baseline_position
        )
        TIME.wait_for_log_marker(
            runtime_log, RECOVERY.FORCE_INJECTED, fault_process, args.timeout
        )
        TIME.wait_for_log_marker(runtime_log, FAILURE_MARKER, fault_process, args.timeout)
        stop_requested = fault_process.poll() is None
        fault_exit = ACTION._stop(fault_process, args.timeout) if stop_requested else fault_process.returncode
        fault_text = runtime_log.read_text(encoding="utf-8", errors="replace")
        try:
            action_exit = action_process.wait(timeout=10) if action_process else None
        except subprocess.TimeoutExpired:
            TRAVEL.terminate_runtime(action_process)
            action_exit = action_process.returncode
        action_text = action_log.read_text(encoding="utf-8", errors="replace")
        if read_world_id(world_identity_path) != world_before:
            raise ValueError("participant failure changed the current Minecraft world identity")
        action = RECOVERY.verify_faulted_action(fault_text, world_before, FAILURE_BOUNDARY)
        position = validate_recovery_action_position(action, baseline_position)
        RECOVERY.verify_client_action_attempt(action_text, fault_text, action["position"])
        participant = fixture / world_name / RECOVERY.wal_smoke.PARTICIPANT_RELATIVE_PATH
        participant_before = RECOVERY.wal_smoke._read_participant(
            RECOVERY.phase4_smoke, participant
        )
        RECOVERY.verify_pending_participant(participant_before, world_before, action)
        validate_recovery_fixture_marker(fixture)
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
            username,
            position,
        )
        recovery_text = restart["log"].read_text(encoding="utf-8", errors="replace")
        world_after = read_world_id(world_identity_path)
        participant_after = RECOVERY.wal_smoke._read_participant(
            RECOVERY.phase4_smoke, participant
        )
        acceptance = validate_reconciliation(
            fault_text,
            fault_exit,
            action_text,
            recovery_text,
            restart["exitCode"],
            world_before,
            world_after,
            participant_before,
            participant_after,
            restart["client"],
        )
        after_snapshot = RECOVERY.wal_smoke.snapshot_participant(
            RECOVERY.phase4_smoke,
            participant,
            directory,
            evidence,
            "participant-after-restart.dat",
        )
        result = {
            "schemaVersion": 1,
            "result": "passed",
            "acceptanceScope": (
                "one real Fabric/Minecraft 1.20.1 Protocol 763 action with participant-file force failure, "
                "terminal SERVER_STOPPED session retirement, and exact same-world WAL recovery/readback"
            ),
            **source,
            "worldId": world_before,
            "faultBoundary": FAILURE_BOUNDARY,
            "stopWasRequestedByHarness": stop_requested,
            "faultedServerExitCode": fault_exit,
            "faultedClientExitCode": action_exit,
            "restartServerExitCode": restart["exitCode"],
            "serverPreparedActionTarget": action_target,
            "acceptance": acceptance,
            "participantBeforeRestart": before_snapshot,
            "participantAfterRestart": after_snapshot,
            "runtimeSha256": runtime_sha256,
            "runtimeBuild": build_record,
            "artifactSha256": {
                name: TIME.sha256(runtime_artifacts / name) for name in STOP_DRAIN.ARTIFACTS
            },
            "serverJarSha256": TIME.sha256(fixture / "server.jar"),
            "logs": {
                "terminalServer": {"path": runtime_log.name, "sha256": TIME.sha256(runtime_log)},
                "actionClient": {"path": action_log.name, "sha256": TIME.sha256(action_log)},
                "actionTarget": {
                    "path": action_target_path.name,
                    "sha256": TIME.sha256(action_target_path),
                },
                "restartClientReport": task_file_evidence(directory, "client-2.json"),
                "restartClientLog": task_file_evidence(directory, "client-2.log"),
                "restartServer": {"path": restart["log"].name, "sha256": restart["logSha256"]},
            },
            "displayUsed": False,
            "audioUsed": False,
            "prismLaunched": False,
            "desktopInputUsed": False,
            "githubActionsDispatched": False,
            "endGoldAcceptanceReusedFrom": "PR #401; not repeated",
        }
    finally:
        if action_process is not None and action_process.poll() is None:
            TRAVEL.terminate_runtime(action_process)
        if fault_process is not None and fault_process.poll() is None:
            ACTION._stop(fault_process, 10)
        TRAVEL.cleanup_fixture(fixture)
        for path in (
            temp_fault,
            cache_fault,
            runtime_artifacts,
            directory / "tmp-recovery",
            directory / "xdg-cache-recovery",
        ):
            if _task_path_exists(path):
                if path.name.startswith("xdg-cache-"):
                    ACTION._remove_task_cache(directory, path)
                else:
                    _remove_task_directory(directory, path)

    if result is None:
        raise RuntimeError("M3 terminal restart reconciliation ended without a validated result")
    task_paths = (
        fixture,
        temp_fault,
        cache_fault,
        runtime_artifacts,
        directory / "tmp-recovery",
        directory / "xdg-cache-recovery",
    )
    validate_task_cleanup(task_paths)
    fixture_removed = not _task_path_exists(fixture)
    task_directories_removed = all(not _task_path_exists(path) for path in task_paths[1:])
    if TRAVEL.clean_source_identity() != source:
        raise RuntimeError("source worktree identity changed while the M3 live check was running")
    result["fixtureRemoved"] = fixture_removed
    result["taskDirectoriesRemoved"] = task_directories_removed
    result_path = directory / "result.json"
    result["resultPath"] = str(result_path)
    result_path.write_text(json.dumps(result, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print("M3_TERMINAL_RESTART_RECONCILIATION_OK " + json.dumps(result, sort_keys=True))
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    for name in (
        "runtime",
        "runtime-build-record",
        "server-template",
        "artifact-directory",
        "java-home",
        "evidence-directory",
    ):
        parser.add_argument(f"--{name}", type=Path, required=True)
    parser.add_argument("--timeout", type=float, default=180.0)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 600:
        parser.error("timeout must be between 30 and 600 seconds")
    run(args)


if __name__ == "__main__":
    main()

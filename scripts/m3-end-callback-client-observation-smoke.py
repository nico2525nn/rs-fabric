#!/usr/bin/env python3
"""Verify that a Rust-connected Protocol 763 client observes the End Fabric callback."""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import uuid
import m3_scenario

from harness import read_log, reserve_port, sha256_file, wait_for_file, wait_for_log


ROOT = Path(__file__).resolve().parents[1]
FRONTEND = ROOT / "fabric-frontend"
CACHE_BASE = ROOT.parent / "rs-fabric-cache"
CACHE_DEFAULT = CACHE_BASE / "goal-m3-end-callback-client-observation"
POSITION = (100, 200, 0)
GLASS_STATE_ID = 519
GOLD_STATE_ID = 2091
PHASE1_CLIENT_TIMEOUT_MAX = 120
WORLD_READY = "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY "
TRANSPORT_READY = "RS_FABRIC_M3_RUST_TRANSPORT_READY "
ACTION_PREPARED = "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PREPARED "
TRAVEL_COMPLETE = "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_COMPLETE "
CALLBACK_AUTHORIZED = "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED "
FABRIC_MUTATION = "RS_FABRIC_M3_FABRIC_MOD_MUTATION "
ACTION_COMMITTED = "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
WORLD_SNAPSHOT = "RS_FABRIC_M3_WORLD_SNAPSHOT "
RUST_SNAPSHOT_ACCEPTED = "RS_FABRIC_M3_RUST_WORLD_SNAPSHOT_ACCEPTED "
DURABLE_RECEIPT_ACCEPTED = "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED "


def _load_travel_helpers():
    path = ROOT / "scripts" / "m3-travel-fabric-callback-smoke.py"
    spec = importlib.util.spec_from_file_location("m3_travel_fabric_callback_smoke", path)
    if spec is None or spec.loader is None:
        raise RuntimeError("cannot load the shared installed-server fixture helpers")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


TRAVEL = _load_travel_helpers()


def _one_line(log: str, marker: str) -> str:
    matches = [line for line in log.splitlines() if marker in line]
    if len(matches) != 1:
        raise ValueError(f"expected one {marker!r} marker, found {len(matches)}")
    return matches[0]


def _fields(line: str, marker: str) -> tuple[dict[str, str], list[str]]:
    fields: dict[str, str] = {}
    repeated_state_ids: list[str] = []
    body = line.partition(marker)[2]
    if not body:
        raise ValueError(f"malformed empty marker {marker!r}")
    for token in body.split():
        key, separator, value = token.partition("=")
        if not separator:
            raise ValueError(f"malformed field in {marker!r}: {token!r}")
        if key == "state_id":
            repeated_state_ids.append(value)
        elif key in fields:
            raise ValueError(f"duplicate field {key!r} in {marker!r}")
        else:
            fields[key] = value
    if len(repeated_state_ids) == 1:
        fields["state_id"] = repeated_state_ids[0]
    return fields, repeated_state_ids


def _client_timeout(server_timeout: int) -> int:
    return min(server_timeout, PHASE1_CLIENT_TIMEOUT_MAX)


def _cleanup_failed_fixture(destination: Path) -> None:
    try:
        TRAVEL.cleanup_fixture(destination)
    except UnicodeError:
        # A marker write interrupted mid-content still belongs to this new run path.
        pass
    if not destination.is_dir() or destination.is_symlink():
        return
    try:
        children = list(destination.iterdir())
    except OSError:
        return
    if not children:
        destination.rmdir()
        return
    marker = destination / TRAVEL.FIXTURE_MARKER
    if (
        len(children) == 1
        and children[0] == marker
        and marker.is_file()
        and not marker.is_symlink()
    ):
        marker.unlink()
        destination.rmdir()


def _copy_fixture_with_cleanup(
    source: Path, destination: Path, frontend_jar: Path, java_port: int, run_id: str,
) -> None:
    if destination.exists() or destination.is_symlink():
        raise FileExistsError(f"refusing to overwrite existing fixture path: {destination}")
    try:
        TRAVEL.copy_fixture(source, destination, frontend_jar, java_port, run_id)
    except BaseException:
        _cleanup_failed_fixture(destination)
        raise


def validate_success_run(server_log: str, client_log: str, client_report: dict) -> dict[str, object]:
    travel_line = _one_line(server_log, TRAVEL_COMPLETE)
    travel, _ = _fields(travel_line, TRAVEL_COMPLETE)
    authorization_line = _one_line(server_log, CALLBACK_AUTHORIZED)
    authorization, authorization_states = _fields(authorization_line, CALLBACK_AUTHORIZED)
    mutation_line = _one_line(server_log, FABRIC_MUTATION)
    mutation, _ = _fields(mutation_line, FABRIC_MUTATION)
    committed_line = _one_line(server_log, ACTION_COMMITTED)
    committed, _ = _fields(committed_line, ACTION_COMMITTED)
    snapshot_line = _one_line(server_log, WORLD_SNAPSHOT)
    snapshot, _ = _fields(snapshot_line, WORLD_SNAPSHOT)
    accepted_line = _one_line(server_log, RUST_SNAPSHOT_ACCEPTED)
    accepted, _ = _fields(accepted_line, RUST_SNAPSHOT_ACCEPTED)
    durable_line = _one_line(server_log, DURABLE_RECEIPT_ACCEPTED)
    durable, _ = _fields(durable_line, DURABLE_RECEIPT_ACCEPTED)

    position = ",".join(map(str, POSITION))
    formatted_position = f"class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}}"
    action_receipt = snapshot.get("action_receipt", "")
    action_key = committed.get("idempotency_key")
    world_identity = (authorization.get("world_id"), authorization.get("epoch"))
    world_sequence = authorization.get("sequence")
    player_action = (client_report.get("login") or {}).get("playerAction")
    updates = player_action.get("postStopBlockUpdates") if isinstance(player_action, dict) else None

    if (
        travel.get("dimensions") != "minecraft:overworld,minecraft:the_nether,minecraft:the_end"
        or travel.get("same_player_object") != "true"
        or travel.get("same_network_handler") != "true"
        or travel.get("same_rust_generation") != "true"
        or travel.get("exact_server_player") != "true"
        or authorization_states != ["0", str(GOLD_STATE_ID)]
        or not all(isinstance(value, str) and value for value in world_identity)
        or authorization.get("dimension") != "minecraft:the_end"
        or authorization.get("position") != position
        or authorization.get("callback") != "rsfabric:player-block-break-after"
        or authorization.get("before") != "minecraft:air"
        or authorization.get("after") != "minecraft:gold_block"
        or authorization.get("one_shot") != "true"
        or mutation.get("event") != "PlayerBlockBreakEvents.AFTER"
        or mutation.get("generation") != travel.get("generation")
        or mutation.get("uuid") != travel.get("player_uuid")
        or mutation.get("dimension") != "minecraft:the_end"
        or formatted_position not in mutation_line
        or mutation.get("from") != "minecraft:glass"
        or mutation.get("from_state_id") != str(GLASS_STATE_ID)
        or mutation.get("to") != "minecraft:gold_block"
        or mutation.get("to_state_id") != str(GOLD_STATE_ID)
        or mutation.get("exact_player") != "true"
        or mutation.get("exact_world") != "true"
        or mutation.get("server_thread") != "true"
        or committed.get("world_id") != world_identity[0]
        or committed.get("epoch") != world_identity[1]
        or committed.get("operation_sequence") != "1"
        or not action_key
        or committed.get("generation") != travel.get("generation")
        or committed.get("uuid") != travel.get("player_uuid")
        or committed.get("dimension") != "minecraft:the_end"
        or formatted_position not in committed_line
        or committed.get("expected") != "minecraft:glass"
        or committed.get("result") != "minecraft:gold_block"
        or committed.get("state_id") != str(GOLD_STATE_ID)
        or committed.get("server_thread") != "true"
        or snapshot.get("world_id") != world_identity[0]
        or snapshot.get("epoch") != world_identity[1]
        or snapshot.get("sequence") != world_sequence
        or snapshot.get("generation") != travel.get("generation")
        or snapshot.get("player_uuid") != travel.get("player_uuid")
        or snapshot.get("dimension") != "minecraft:the_end"
        or snapshot.get("position") != position
        or snapshot.get("block") != "minecraft:gold_block"
        or snapshot.get("state_id") != str(GOLD_STATE_ID)
        or not action_receipt.startswith(f"v1:1:{action_key}:")
        or any(accepted.get(key) != snapshot.get(key) for key in (
            "world_id", "epoch", "idempotency_key", "sequence", "generation",
            "player_uuid", "dimension", "position", "block", "state_id",
        ))
        or not accepted.get("action_receipt", "").startswith(f"v1:1:{action_key}:")
        or durable.get("generation") != travel.get("generation")
        or durable.get("operation_sequence") != "1"
        or durable.get("idempotency_key") != action_key
        or durable.get("world_sequence") != world_sequence
        or durable.get("durable_receipt") != "true"
        or durable.get("packet_gate_released") != "true"
        or not isinstance(player_action, dict)
        or player_action.get("position") != list(POSITION)
        or player_action.get("initialBlockId") != "minecraft:glass"
        or player_action.get("expectedInitialStateId") != GLASS_STATE_ID
        or player_action.get("expectedFinalStateId") != GOLD_STATE_ID
        or player_action.get("finalStateId") != GOLD_STATE_ID
        or not isinstance(updates, list)
        or not any(
            isinstance(update, dict)
            and update.get("position") == list(POSITION)
            and update.get("stateId") == GOLD_STATE_ID
            for update in updates
        )
        or "STATUS_OK version=1.20.1 protocol=763" not in client_log
        or "M3_PLAYER_BLOCK_BREAK_OK" not in client_log
        or f"final_state_id={GOLD_STATE_ID}" not in client_log
        or "EOFError" in client_log
    ):
        raise ValueError("the live End callback, Rust snapshot/receipt, and client Gold update did not agree")

    marker_order = [
        server_log.index(line)
        for line in (travel_line, authorization_line, mutation_line, committed_line,
                     snapshot_line, accepted_line, durable_line)
    ]
    if marker_order != sorted(marker_order):
        raise ValueError("End callback, Rust acceptance, and durable receipt were observed out of order")

    login = client_report["login"]
    if login.get("respawnDimensions") != ["minecraft:the_nether", "minecraft:the_end"]:
        raise ValueError("the Rust-connected client did not traverse Nether then End")
    return {
        "worldId": world_identity[0],
        "epoch": world_identity[1],
        "sequence": int(world_sequence),
        "generation": int(travel["generation"]),
        "playerUuid": travel["player_uuid"],
        "operationSequence": 1,
        "actionIdempotencyKey": action_key,
        "dimension": "minecraft:the_end",
        "position": list(POSITION),
        "block": "minecraft:gold_block",
        "stateId": GOLD_STATE_ID,
        "rustSnapshotAccepted": True,
        "durableReceiptAccepted": True,
        "protocol763ClientObservedBlockUpdate": True,
    }


def _environment(cache: Path, cargo_target: Path, jdk17: Path, gradle_jdk: Path, artifacts: Path) -> dict[str, str]:
    environment = os.environ.copy()
    for name in list(environment):
        if name.startswith(("RS_FABRIC_M3_", "RS_FABRIC_PHASE4_")) or name in {
            "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH",
        }:
            environment.pop(name, None)
    environment.update({
        "TMPDIR": str(cache / "tmp"),
        "PYTHONPYCACHEPREFIX": str(cache / "pycache"),
        "GRADLE_USER_HOME": str(CACHE_BASE / "gradle-home"),
        "CARGO_TARGET_DIR": str(cargo_target),
        "RS_FABRIC_JDK17_HOME": str(jdk17),
        "RS_FABRIC_GRADLE_JDK_HOME": str(gradle_jdk),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(artifacts),
        "JAVA_HOME": str(gradle_jdk),
        "PATH": str(gradle_jdk / "bin") + os.pathsep + environment.get("PATH", "/usr/bin:/bin"),
    })
    return environment


def run(args: argparse.Namespace) -> dict[str, object]:
    if os.name != "posix":
        raise ValueError("the installed Fabric integration requires Linux/POSIX")
    source_identity = TRAVEL.clean_source_identity()
    source = args.server_directory.resolve(strict=True)
    if args.server_directory.is_symlink() or not source.is_dir():
        raise ValueError("installed server input must be a real directory")
    if args.cache_root.is_symlink():
        raise ValueError("the task cache root must not be a symlink")
    cache = args.cache_root.expanduser().resolve()
    local_cache_root = CACHE_BASE.resolve(strict=True)
    if (
        cache == Path("/tmp")
        or Path("/tmp") in cache.parents
        or cache == local_cache_root
        or not cache.is_relative_to(local_cache_root)
    ):
        raise ValueError("all generated files must stay under the internal persistent rs-fabric-cache")
    cache.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    evidence = cache / "evidence" / run_id
    fixture = cache / "fixtures" / run_id
    for directory in (evidence, fixture.parent, cache / "tmp", cache / "pycache"):
        directory.mkdir(parents=True, exist_ok=True)
    cargo_target = cache / "cargo-target"
    runtime = cargo_target / "debug" / "rs-fabric-runtime"
    artifacts = FRONTEND / "build" / "libs"
    frontend_jar = artifacts / "rs-fabric-frontend-0.1.0.jar"
    jdk17, gradle_jdk = args.jdk17_home.resolve(strict=True), args.gradle_jdk_home.resolve(strict=True)
    if not all(path.is_dir() for path in (jdk17, gradle_jdk)):
        raise ValueError("the pinned Java 17 and Gradle JDK directories must exist")
    environment = _environment(cache, cargo_target, jdk17, gradle_jdk, artifacts)
    gradle_log, cargo_log = evidence / "gradle.log", evidence / "cargo.log"
    TRAVEL.run_logged([
        str(FRONTEND / "gradlew"), "--no-daemon", "--console=plain", "--warning-mode=all",
        f"-Dorg.gradle.java.home={gradle_jdk}", f"-Dorg.gradle.java.installations.paths={jdk17}",
        "bridgeJar", "observerAgentJar", "compileWorldAuthorityFdNativeAgent", "remapJar",
    ], FRONTEND, environment, gradle_log, 1200)
    TRAVEL.run_logged([
        "cargo", "build", "--locked", "--features", "jvm-callback", "-p", "rs-fabric-runtime",
    ], ROOT, environment, cargo_log, 1200)
    if not runtime.is_file() or not frontend_jar.is_file():
        raise RuntimeError("the exact-source runtime or frontend artifact was not built")

    java_port, rust_port = reserve_port(), reserve_port()
    while java_port == rust_port:
        rust_port = reserve_port()
    _copy_fixture_with_cleanup(source, fixture, frontend_jar, java_port, run_id)
    action_environment = environment.copy()
    action_environment.update({
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_OFFLINE_AUTH": "1",
        "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL": "overworld-nether-end",
        "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION": "minecraft:the_end",
        "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION": ",".join(map(str, POSITION)),
    })
    runtime_log = evidence / "server.log"
    client_log_path = evidence / "client.log"
    client_report_path = evidence / "client.json"
    ready, release = evidence / "client-ready", evidence / "release-action"
    runtime_process = client_process = None
    try:
        with runtime_log.open("xb") as log:
            scenario_command, scenario_environment = m3_scenario.rewrite(
                [str(runtime), "--m3-player-action-offline-durable-fabric-callback-after-travel-smoke", str(fixture)],
                action_environment,
                log=log,
            )
            runtime_process = subprocess.Popen(
                scenario_command,
                cwd=fixture, env=scenario_environment, stdout=log, stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        wait_for_log(runtime_log, runtime_process, (WORLD_READY, TRANSPORT_READY), args.timeout, "M3 End action runtime")
        command = [
            sys.executable, str(ROOT / "scripts" / "phase1-smoke.py"),
            "--host", "127.0.0.1", "--port", str(rust_port), "--timeout", str(_client_timeout(args.timeout)),
            "--username", "M3Observe", "--allow-variable-spawn", "--allow-uncompressed",
            "--fabric-server-budget", "--m3-break-block", "auto", "--m3-break-block-state-id", "auto",
            "--m3-break-final-state-id", str(GOLD_STATE_ID), "--m3-player-action-dimension", "minecraft:the_end",
            "--expect-respawn-dimensions", "minecraft:the_nether", "minecraft:the_end",
            "--m3-break-ready-file", str(ready), "--m3-break-release-file", str(release),
            "--report", str(client_report_path),
        ]
        with client_log_path.open("xb") as log:
            client_process = subprocess.Popen(
                command, cwd=fixture, env=environment, stdout=log, stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        wait_for_file(ready, client_process, args.timeout, "M3 End action client")
        wait_for_log(runtime_log, runtime_process, (ACTION_PREPARED,), args.timeout, "End callback preparation")
        release.write_text("release\n", encoding="ascii")
        if client_process.wait(timeout=args.timeout + 30) != 0:
            raise RuntimeError(f"Protocol 763 client failed; log={client_log_path}\n{read_log(client_log_path)[-5000:]}")
        if runtime_process.wait(timeout=args.timeout + 120) != 0:
            raise RuntimeError(f"M3 action runtime failed; log={runtime_log}\n{read_log(runtime_log)[-5000:]}")
        client_report = json.loads(client_report_path.read_text(encoding="utf-8"))
        action = validate_success_run(
            read_log(runtime_log), read_log(client_log_path), client_report,
        )
        if TRAVEL.clean_source_identity() != source_identity:
            raise RuntimeError("source identity changed during the live M3 check")
    finally:
        for process in (client_process, runtime_process):
            if process is not None and process.poll() is None:
                TRAVEL.terminate_runtime(process)
        TRAVEL.cleanup_fixture(fixture)

    report = {
        "schemaVersion": 1,
        "result": "passed",
        **source_identity,
        **action,
        "serverExitCode": runtime_process.returncode if runtime_process is not None else None,
        "clientExitCode": client_process.returncode if client_process is not None else None,
        "clientProtocol": 763,
        "clientImmediateUpdateObserved": True,
        "sameProcessRestarted": False,
        "forcedCrashInjected": False,
        "runtimeSha256": sha256_file(runtime),
        "frontendJarSha256": sha256_file(frontend_jar),
        "gradleLogSha256": sha256_file(gradle_log),
        "cargoLogSha256": sha256_file(cargo_log),
        "serverLog": runtime_log.name,
        "serverLogSha256": sha256_file(runtime_log),
        "clientLog": client_log_path.name,
        "clientLogSha256": sha256_file(client_log_path),
        "clientReport": client_report_path.name,
        "clientReportSha256": sha256_file(client_report_path),
        "fixtureRemoved": not fixture.exists(),
        "displayUsed": False,
        "desktopInputUsed": False,
        "audioUsed": False,
        "prismLaunched": False,
        "githubActionsDispatched": False,
    }
    report_path = evidence / "result.json"
    report_path.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    report["reportPath"] = str(report_path)
    report["reportSha256"] = sha256_file(report_path)
    print("M3_END_CALLBACK_CLIENT_OBSERVATION_OK " + json.dumps(report, sort_keys=True))
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-directory", type=Path, required=True)
    parser.add_argument("--cache-root", type=Path, default=CACHE_DEFAULT)
    parser.add_argument("--jdk17-home", type=Path, default=CACHE_BASE / "toolchains" / "jdk-17")
    parser.add_argument("--gradle-jdk-home", type=Path, default=Path("/usr/lib/jvm/java-25-openjdk-amd64"))
    parser.add_argument("--timeout", type=int, default=180)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 600:
        parser.error("--timeout must be between 30 and 600 seconds")
    try:
        run(args)
    except (OSError, RuntimeError, TimeoutError, ValueError, subprocess.SubprocessError) as error:
        print(f"M3_END_CALLBACK_CLIENT_OBSERVATION_FAILED {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error


if __name__ == "__main__":
    main()

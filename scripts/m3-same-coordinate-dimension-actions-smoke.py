#!/usr/bin/env python3
"""Verify durable same-coordinate Nether and End actions on one real Fabric server."""

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import socket
import subprocess
import sys
import uuid


ROOT = Path(__file__).resolve().parents[1]
FRONTEND = ROOT / "fabric-frontend"
CACHE_DEFAULT = ROOT.parent / "rs-fabric-cache" / "goal-m3-dimension-keyed-recovery"
RUST_FRONTEND_PIN_SOURCE = ROOT / "runtime-rust" / "src" / "execution_profile" / "fabric_install.rs"
RUST_FRONTEND_PIN_PATTERN = re.compile(
    r'(?m)^const PINNED_M3_FRONTEND_MOD_SHA256: &str =\s*"([0-9a-f]{64})";'
)
DIMENSIONS = ("minecraft:the_nether", "minecraft:the_end")
POSITION = (100, 100, 0)
POSITION_TEXT = ",".join(map(str, POSITION))
WORLD_READY = "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY "
TRANSPORT_READY = "RS_FABRIC_M3_RUST_TRANSPORT_READY "
TRAVEL_COMPLETE = "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_COMPLETE "
ACTION_RECEIPT = "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_RECEIPT "
ACTIONS_COMPLETE = "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTIONS_COMPLETE "
MUTATION_PREPARED = "RS_FABRIC_M3_RUST_WORLD_BLOCK_MUTATION_PREPARED "
DURABLE_RECEIPT = "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT "
RECEIPT_SCOPE = "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT_SCOPE "
GATE_RELEASE = "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED "
CHECKPOINT_RESTORED = "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED "
CHECKPOINT_QUARANTINED = "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_QUARANTINED "
WORLD_BASELINE_RESTORED = "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED "


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def reserve_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def marker_lines(output, marker):
    return [line for line in output.splitlines() if line.startswith(marker)]


def marker_fields(line, marker):
    fields = {}
    for token in line[len(marker) :].split():
        key, separator, value = token.partition("=")
        if not separator or key in fields:
            raise ValueError(f"malformed or duplicate {marker.strip()} field: {token}")
        fields[key] = value
    return fields


def pinned_frontend_mod_sha256(pin_source=RUST_FRONTEND_PIN_SOURCE):
    source = Path(pin_source).read_text(encoding="utf-8")
    matches = RUST_FRONTEND_PIN_PATTERN.findall(source)
    if len(matches) != 1:
        raise ValueError(
            "Rust source must define exactly one lowercase 64-hex M3 frontend artifact pin"
        )
    return matches[0]


def frontend_artifact_pin_preflight(frontend_jar, pin_source=RUST_FRONTEND_PIN_SOURCE):
    artifact = Path(frontend_jar)
    if not artifact.is_file():
        raise ValueError(f"rebuilt M3 frontend artifact is missing: {artifact}")
    expected = pinned_frontend_mod_sha256(pin_source)
    digest = hashlib.sha256()
    with artifact.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    actual = digest.hexdigest()
    if actual != expected:
        raise RuntimeError(
            "rebuilt M3 frontend artifact does not match the Rust pre-bind pin: "
            f"expected {expected}, found {actual} ({artifact})"
        )
    return {"expectedSha256": expected, "actualSha256": actual, "matched": True}


def remove_empty_gradle_log(frontend=FRONTEND):
    generated_log = Path(frontend) / "logs" / "latest.log"
    try:
        metadata = generated_log.lstat()
    except FileNotFoundError:
        return False
    if generated_log.is_symlink() or not generated_log.is_file() or metadata.st_size != 0:
        raise RuntimeError(f"Gradle left an unexpected frontend log; preserving it: {generated_log}")
    generated_log.unlink()
    try:
        generated_log.parent.rmdir()
    except OSError:
        pass
    return True


def verify_action_runtime(output, client_report):
    world_markers = marker_lines(output, WORLD_READY)
    travel_markers = marker_lines(output, TRAVEL_COMPLETE)
    action_markers = marker_lines(output, ACTION_RECEIPT)
    complete_markers = marker_lines(output, ACTIONS_COMPLETE)
    mutation_markers = marker_lines(output, MUTATION_PREPARED)
    receipt_markers = marker_lines(output, DURABLE_RECEIPT)
    scope_markers = marker_lines(output, RECEIPT_SCOPE)
    release_markers = marker_lines(output, GATE_RELEASE)
    if not (
        len(world_markers) == 1
        and len(travel_markers) == len(complete_markers) == 1
        and len(action_markers)
        == len(mutation_markers)
        == len(receipt_markers)
        == len(scope_markers)
        == len(release_markers)
        == 2
    ):
        raise ValueError("server logs do not contain exactly two ordered dimension receipts and travel completion")
    travel = marker_fields(travel_markers[0], TRAVEL_COMPLETE)
    world = marker_fields(world_markers[0], WORLD_READY)
    complete = marker_fields(complete_markers[0], ACTIONS_COMPLETE)
    if (
        travel.get("dimensions") != "minecraft:overworld,minecraft:the_nether,minecraft:the_end"
        or travel.get("same_player_object") != "true"
        or travel.get("same_network_handler") != "true"
        or travel.get("same_rust_generation") != "true"
        or not re.fullmatch(r"[0-9a-f-]{36}", travel.get("player_uuid", ""))
        or complete.get("dimensions") != ",".join(DIMENSIONS)
        or complete.get("position") != POSITION_TEXT
        or complete.get("receipts") != "2"
        or complete.get("revisions") != "1,2"
        or complete.get("same_world") != "true"
        or complete.get("same_player_object") != "true"
        or complete.get("same_network_handler") != "true"
        or complete.get("same_rust_generation") != "true"
    ):
        raise ValueError(f"dimension travel or receipt sequence did not retain its exact identity: {travel}, {complete}")

    world_id = None
    accepted_actions = []
    for index, dimension in enumerate(DIMENSIONS):
        action = marker_fields(action_markers[index], ACTION_RECEIPT)
        mutation = marker_fields(mutation_markers[index], MUTATION_PREPARED)
        receipt = marker_fields(receipt_markers[index], DURABLE_RECEIPT)
        scope = marker_fields(scope_markers[index], RECEIPT_SCOPE)
        release = marker_fields(release_markers[index], GATE_RELEASE)
        expected_revision = str(index + 1)
        if (
            action.get("dimension") != dimension
            or action.get("position") != POSITION_TEXT
            or action.get("revision") != expected_revision
            or action.get("receipt_count") != expected_revision
            or action.get("same_world") != "true"
            or action.get("rust_receipt") != "true"
            or mutation.get("revision") != expected_revision
            or mutation.get("operation_sequence") != expected_revision
            or mutation.get("dimension") != dimension
            or mutation.get("position") != POSITION_TEXT
            or mutation.get("before") != "minecraft:glass"
            or mutation.get("intermediate_after") != "minecraft:air"
            or mutation.get("intermediate_state_id") != "0"
            or mutation.get("after") != "minecraft:air"
            or mutation.get("after_state_id") != "0"
            or mutation.get("writer") != "vanilla-setter-adapter"
            or receipt.get("revision") != expected_revision
            or receipt.get("dimension") != dimension
            or receipt.get("position") != POSITION_TEXT
            or receipt.get("after") != "minecraft:air"
            or receipt.get("after_state_id") != "0"
            or receipt.get("durable") != "true"
            or receipt.get("participant_readback") != "true"
            or receipt.get("participant_wal_cleared") != "true"
            or receipt.get("region_file_force") != "true"
            or receipt.get("region_directory_force") != "true"
            or receipt.get("receipt_region_file_force") != "true"
            or receipt.get("receipt_region_directory_force") != "true"
            or receipt.get("world_id") != world.get("world_id")
            or scope.get("revision") != expected_revision
            or scope.get("sequence") != receipt.get("sequence")
            or scope.get("dimension_storage_io_barrier_completed") != "true"
            or scope.get("whole_world_flush_required") != "false"
            or release.get("position") != POSITION_TEXT
            or release.get("durable_receipt") != "true"
            or release.get("operation_sequence") != expected_revision
        ):
            raise ValueError(
                "durable dimension action does not match its exact receipt, coordinate, revision, and gate release: "
                f"action={action} receipt={receipt} scope={scope} release={release}"
            )
        if world_id is None:
            world_id = receipt["world_id"]
        if receipt.get("world_id") != world_id:
            raise ValueError("dimension receipts changed world identity")
        if output.index(receipt_markers[index]) > output.index(release_markers[index]):
            raise ValueError("the dimension action packet gate was released before its durable receipt")
        accepted_actions.append(
            {
                "dimension": dimension,
                "position": list(POSITION),
                "revision": index + 1,
                "sequence": int(receipt["sequence"]),
                "worldId": world_id,
                "before": "minecraft:glass",
                "after": "minecraft:air",
                "durableReceiptBeforePacketRelease": True,
            }
        )

    client_actions = client_report.get("playerActions")
    if (
        client_report.get("protocol") != 763
        or client_report.get("dimensionRespawns") != list(DIMENSIONS)
        or client_report.get("sameTcpConnection") is not True
        or not isinstance(client_actions, list)
        or len(client_actions) != 2
    ):
        raise ValueError("Protocol 763 client did not report the exact same-connection dimension sequence")
    for dimension, action in zip(DIMENSIONS, client_actions, strict=True):
        if (
            action.get("dimension") != dimension
            or action.get("position") != list(POSITION)
            or action.get("initialStateId") != 519
            or action.get("finalStateId") != 0
            or action.get("sameConnection") is not True
        ):
            raise ValueError(f"Protocol 763 client action did not match the server receipt: {action}")
    return {
        "worldId": world_id,
        "worldName": world.get("level"),
        "playerUuid": travel["player_uuid"],
        "actions": accepted_actions,
    }


def verify_recovery(output, world_id, world_name, player_uuid):
    world_markers = marker_lines(output, WORLD_READY)
    restored = marker_lines(output, CHECKPOINT_RESTORED)
    baseline = marker_lines(output, WORLD_BASELINE_RESTORED)
    sessions = marker_lines(output, "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE ")
    if (
        len(world_markers) != 1
        or len(restored) != 1
        or len(baseline) != 1
        or len(sessions) != 1
        or marker_lines(output, CHECKPOINT_QUARANTINED)
    ):
        raise ValueError("same-world restart did not restore the Rust authority checkpoint without quarantine")
    checkpoint = marker_fields(restored[0], CHECKPOINT_RESTORED)
    latest = marker_fields(baseline[0], WORLD_BASELINE_RESTORED)
    session = marker_fields(sessions[0], "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE ")
    world = marker_fields(world_markers[0], WORLD_READY)
    if (
        checkpoint.get("revision") != "2"
        or checkpoint.get("cells") != "2"
        or checkpoint.get("complete") != "true"
        or latest.get("world_id") != world_id
        or world.get("world_id") != world_id
        or world.get("level") != world_name
        or latest.get("revision") != "2"
        or latest.get("dimension") != "minecraft:the_end"
        or latest.get("position") != POSITION_TEXT
        or latest.get("after") != "minecraft:air"
        or latest.get("checkpoint_present") != "true"
        or session.get("uuid", "").lower() != player_uuid.lower()
        or session.get("rust_disconnect") != "true"
        or session.get("java_close") != "true"
    ):
        raise ValueError(f"same-world restart did not restore exactly the two-cell dimension checkpoint: {checkpoint}, {latest}")
    return {"sameWorld": True, "checkpointRevision": 2, "checkpointCellCount": 2, "checkpointRestored": True}


def verify_recovery_client(report_path):
    report = json.loads(Path(report_path).read_text(encoding="utf-8"))
    states = report.get("login", {}).get("chunkBlockStates", [])
    observed = [
        row for row in states
        if isinstance(row, dict) and row.get("position") == list(POSITION)
    ]
    if (
        report.get("status", {}).get("version", {}).get("protocol") != 763
        or not observed
        or any(row.get("stateId") != 0 for row in observed)
    ):
        raise ValueError(f"Protocol 763 restart client did not receive End Air in Chunk Data: {observed}")
    return True


def run_logged(command, cwd, environment, log_path, timeout):
    with log_path.open("wb") as log:
        result = subprocess.run(
            command,
            cwd=cwd,
            env=environment,
            stdout=log,
            stderr=subprocess.STDOUT,
            timeout=timeout,
            check=False,
        )
    if result.returncode:
        raise RuntimeError(f"command exited {result.returncode}: {command[0]}\n{log_path.read_text(errors='replace')[-6000:]}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-directory", type=Path, required=True)
    parser.add_argument("--cache-root", type=Path, default=CACHE_DEFAULT)
    parser.add_argument("--gradle-home", type=Path, default=Path.home() / ".gradle")
    parser.add_argument("--jdk17-home", type=Path, default=ROOT.parent / "rs-fabric-cache" / "toolchains" / "jdk-17")
    parser.add_argument("--gradle-jdk-home", type=Path, default=Path("/usr/lib/jvm/java-25-openjdk-amd64"))
    args = parser.parse_args()

    if os.name != "posix":
        raise SystemExit("the headless installed Fabric check requires Linux")
    if str(ROOT / "scripts") not in sys.path:
        sys.path.insert(0, str(ROOT / "scripts"))
    smoke = load_module("m3_travel_fabric_callback_smoke", ROOT / "scripts" / "m3-travel-fabric-callback-smoke.py")
    source_identity = smoke.clean_source_identity()
    source = args.server_directory.resolve(strict=True)
    cache = args.cache_root.resolve()
    cache.mkdir(parents=True, exist_ok=True)
    temp = cache / "tmp"
    temp.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    evidence = cache / "evidence" / run_id
    evidence.mkdir(parents=True)
    fixture = cache / "fixtures" / run_id
    fixture.parent.mkdir(parents=True, exist_ok=True)
    gradle_home = args.gradle_home.resolve()
    cargo_target = cache / "cargo-target"
    runtime = cargo_target / "debug" / "rs-fabric-runtime"
    frontend_jar = FRONTEND / "build" / "libs" / "rs-fabric-frontend-0.1.0.jar"
    bridge_jar = FRONTEND / "build" / "libs" / "rs-fabric-bridge.jar"
    jdk17 = args.jdk17_home.resolve(strict=True)
    gradle_jdk = args.gradle_jdk_home.resolve(strict=True)
    environment = os.environ.copy()
    for key in list(environment):
        if key.startswith("RS_FABRIC_M3_TEST_"):
            environment.pop(key)
    for key in (
        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE",
        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION",
        "RS_FABRIC_M3_PLAYER_ACTION_PROBE",
        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_PROBE",
        "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT",
        "JAVA_TOOL_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "_JAVA_OPTIONS",
        "CLASSPATH",
    ):
        environment.pop(key, None)
    environment.update(
        {
            "TMPDIR": str(temp),
            "PYTHONPYCACHEPREFIX": str(cache / "pycache"),
            "GRADLE_USER_HOME": str(gradle_home),
            "CARGO_TARGET_DIR": str(cargo_target),
            "RS_FABRIC_JDK17_HOME": str(jdk17),
            "RS_FABRIC_GRADLE_JDK_HOME": str(gradle_jdk),
            "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str((FRONTEND / "build" / "libs").resolve()),
            "PATH": str(gradle_jdk / "bin") + os.pathsep + environment.get("PATH", ""),
        }
    )
    processes = []
    try:
        smoke.run_logged(
            [
                str(FRONTEND / "gradlew"),
                "--no-daemon", "--offline", "--console=plain", "--warning-mode=all", "--max-workers=2",
                f"-Dorg.gradle.java.home={gradle_jdk}",
                f"-Dorg.gradle.java.installations.paths={jdk17}",
                "remapJar",
            ],
            FRONTEND,
            environment,
            evidence / "frontend-preflight-gradle.log",
            600,
        )
        pin_preflight = frontend_artifact_pin_preflight(frontend_jar)
        print(
            "M3_FRONTEND_ARTIFACT_PIN_PREFLIGHT_OK "
            f"expected_sha256={pin_preflight['expectedSha256']} "
            f"actual_sha256={pin_preflight['actualSha256']}"
        )
        smoke.run_logged(
            [
                str(FRONTEND / "gradlew"),
                "--no-daemon", "--offline", "--console=plain", "--warning-mode=all", "--max-workers=2",
                f"-Dorg.gradle.java.home={gradle_jdk}",
                f"-Dorg.gradle.java.installations.paths={jdk17}",
                "test", "remapJar", "bridgeJar", "observerAgentJar", "compileWorldAuthorityFdNativeAgent",
            ],
            FRONTEND,
            environment,
            evidence / "gradle.log",
            1200,
        )
        remove_empty_gradle_log()
        smoke.run_logged(
            ["cargo", "build", "--locked", "--offline", "--features", "jvm-callback", "-p", "rs-fabric-runtime"],
            ROOT,
            environment,
            evidence / "cargo-build.log",
            1200,
        )
        if not runtime.is_file() or not bridge_jar.is_file():
            raise RuntimeError("the Rust runtime or pinned Fabric bridge artifact was not built")

        action_port, java_port = reserve_port(), reserve_port()
        while java_port == action_port:
            java_port = reserve_port()
        smoke.copy_fixture(source, fixture, frontend_jar, java_port, run_id)
        action_env = environment.copy()
        action_env.update(
            {
                "RS_FABRIC_BIND": f"127.0.0.1:{action_port}",
                "RS_FABRIC_OFFLINE_AUTH": "1",
                "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL": "overworld-nether-end",
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION": DIMENSIONS[0],
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION_SEQUENCE": ",".join(DIMENSIONS),
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION": POSITION_TEXT,
            }
        )
        action_log = evidence / "action-runtime.log"
        with action_log.open("wb") as output:
            action_runtime = subprocess.Popen(
                [str(runtime), "--m3-player-action-offline-durable-dimension-sequence-smoke", str(fixture)],
                cwd=fixture,
                env=action_env,
                stdout=output,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        processes.append(action_runtime)
        smoke.wait_for_log(action_log, action_runtime, (WORLD_READY, TRANSPORT_READY), 240, "dimension action runtime")

        action_report_path = evidence / "action-client-report.json"
        action_client_log = evidence / "action-client.log"
        action_client_command = [
            sys.executable,
            str(ROOT / "scripts" / "m3-dimension-action-client.py"),
            "--host", "127.0.0.1", "--port", str(action_port), "--username", "M3DimAction",
            "--timeout", "240", "--report", str(action_report_path),
        ]
        with action_client_log.open("wb") as output:
            action_client = subprocess.Popen(
                action_client_command,
                cwd=ROOT,
                env=environment,
                stdout=output,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        processes.append(action_client)
        if action_client.wait(timeout=270) != 0:
            raise RuntimeError(f"dimension Protocol 763 client failed\n{action_client_log.read_text(errors='replace')[-6000:]}")
        if action_runtime.wait(timeout=300) != 0:
            raise RuntimeError(f"dimension action runtime failed\n{action_log.read_text(errors='replace')[-6000:]}")
        client_report = json.loads(action_report_path.read_text(encoding="utf-8"))
        action_result = verify_action_runtime(action_log.read_text(encoding="utf-8", errors="replace"), client_report)
        world_name = action_result["worldName"]
        playerdata = fixture / world_name / "playerdata" / f"{action_result['playerUuid']}.dat"
        if smoke.playerdata_dimension(playerdata) != "minecraft:the_end":
            raise RuntimeError("the action world did not save the same Rust-bound player in the End")

        recovery_port = reserve_port()
        recovery_env = environment.copy()
        recovery_env.update(
            {
                "RS_FABRIC_BIND": f"127.0.0.1:{recovery_port}",
                "RS_FABRIC_OFFLINE_AUTH": "1",
                "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE": "1",
                "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION": "100,100,1",
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION": DIMENSIONS[1],
            }
        )
        recovery_log = evidence / "recovery-runtime.log"
        with recovery_log.open("wb") as output:
            recovery_runtime = subprocess.Popen(
                [str(runtime), "--m3-player-action-offline-sequential-air-durable-recovery-smoke-reload", str(fixture), POSITION_TEXT],
                cwd=fixture,
                env=recovery_env,
                stdout=output,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        processes.append(recovery_runtime)
        smoke.wait_for_log(recovery_log, recovery_runtime, (WORLD_READY, TRANSPORT_READY), 240, "dimension checkpoint recovery")
        recovery_report_path = evidence / "recovery-client-report.json"
        recovery_client_log = evidence / "recovery-client.log"
        recovery_client_command = [
            sys.executable, str(ROOT / "scripts" / "phase1-smoke.py"),
            "--host", "127.0.0.1", "--port", str(recovery_port), "--timeout", "120",
            "--username", "M3DimAction", "--allow-variable-spawn", "--allow-uncompressed",
            "--m3-player-action-dimension", DIMENSIONS[1],
            "--expect-block-in-chunk", f"{POSITION_TEXT}:0", "--report", str(recovery_report_path),
        ]
        with recovery_client_log.open("wb") as output:
            recovery_client = subprocess.Popen(
                recovery_client_command,
                cwd=ROOT,
                env=environment,
                stdout=output,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        processes.append(recovery_client)
        if recovery_client.wait(timeout=180) != 0:
            raise RuntimeError(f"restart Protocol 763 client failed\n{recovery_client_log.read_text(errors='replace')[-6000:]}")
        if recovery_runtime.wait(timeout=300) != 0:
            raise RuntimeError(f"dimension recovery runtime failed\n{recovery_log.read_text(errors='replace')[-6000:]}")
        recovery_result = verify_recovery(
            recovery_log.read_text(encoding="utf-8", errors="replace"),
            action_result["worldId"],
            world_name,
            action_result["playerUuid"],
        )
        verify_recovery_client(recovery_report_path)
        if smoke.clean_source_identity() != source_identity:
            raise RuntimeError("source revision or worktree changed during the live dimension-action proof")

        report = {
            "schema": 1,
            "result": "passed",
            **source_identity,
            "worldId": action_result["worldId"],
            "playerUuid": action_result["playerUuid"],
            "protocol": 763,
            "sameConnection": True,
            "actions": action_result["actions"],
            "sameWorldRestart": recovery_result,
            "protocol763EndAirAfterRestart": True,
            "artifacts": {
                "runtimeSha256": smoke.sha256(runtime),
                "frontendJarSha256": smoke.sha256(frontend_jar),
                "bridgeJarSha256": smoke.sha256(bridge_jar),
            },
            "frontendArtifactPinPreflight": pin_preflight,
            "evidenceDirectory": str(evidence),
        }
        report_path = evidence / "result.json"
        report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"M3_SAME_COORDINATE_DIMENSION_ACTIONS_OK report={report_path}")
    finally:
        for process in reversed(processes):
            smoke.terminate_runtime(process)
        smoke.cleanup_fixture(fixture)


if __name__ == "__main__":
    main()

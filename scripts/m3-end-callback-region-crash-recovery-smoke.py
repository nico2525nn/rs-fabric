#!/usr/bin/env python3
"""Run the End callback crash cut and verify End Gold after a real restart."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import uuid
import m3_scenario

from harness import read_log, reserve_port, sha256_file, wait_for_file, wait_for_log


ROOT = Path(__file__).resolve().parents[1]
FRONTEND = ROOT / "fabric-frontend"
CACHE_DEFAULT = ROOT.parent / "rs-fabric-cache" / "goal-m3-end-callback-recovery"
POSITION = (100, 200, 0)
GOLD_STATE_ID = 2091
WORLD_READY = "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY "
TRANSPORT_READY = "RS_FABRIC_M3_RUST_TRANSPORT_READY "
ACTION_PREPARED = "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PREPARED "
TRAVEL_COMPLETE = "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_COMPLETE "
CALLBACK_AUTHORIZED = "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED "
FABRIC_MUTATION = "RS_FABRIC_M3_FABRIC_MOD_MUTATION "
STAGED = "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED "
REGION_COMPLETED = "RS_FABRIC_M3_REGION_WRITE_COMPLETED "
CRASH_TARGET = "RS_FABRIC_M3_REGION_WRITE_CRASH_TARGET "
CRASH_HALT = "RS_FABRIC_M3_REGION_WRITE_CRASH_HALT "


def load_travel_helpers():
    import importlib.util

    path = ROOT / "scripts" / "m3-travel-fabric-callback-smoke.py"
    spec = importlib.util.spec_from_file_location("m3_travel_fabric_callback_smoke", path)
    if spec is None or spec.loader is None:
        raise RuntimeError("cannot load the shared installed-server smoke helpers")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


TRAVEL = load_travel_helpers()


def marker_line(log, marker, description):
    matches = [line for line in log.splitlines() if marker in line]
    if len(matches) != 1:
        raise ValueError(f"expected one {description} marker, found {len(matches)}")
    return matches[0]


def marker_fields(log, marker, description):
    fields = {}
    body = marker_line(log, marker, description).partition(marker)[2]
    for token in body.split():
        key, separator, value = token.partition("=")
        if not separator or key in fields:
            raise ValueError(f"malformed {description} marker field: {token}")
        fields[key] = value
    return fields


def callback_authorization_fields(log):
    marker = CALLBACK_AUTHORIZED
    description = "Rust-authorized Fabric callback write"
    body = marker_line(log, marker, description).partition(marker)[2]
    fields = {}
    state_ids = []
    for token in body.split():
        key, separator, value = token.partition("=")
        if not separator:
            raise ValueError(f"malformed {description} marker field: {token}")
        if key == "state_id":
            state_ids.append(value)
        elif key in fields:
            raise ValueError(f"duplicate {description} marker field: {key}")
        else:
            fields[key] = value
    if len(state_ids) != 2:
        raise ValueError(f"expected before and after state IDs in {description} marker")
    fields["before_state_id"], fields["after_state_id"] = state_ids
    return fields


def verify_crash_cut(log):
    travel = marker_fields(log, TRAVEL_COMPLETE, "Overworld-to-Nether-to-End travel")
    if not all(
        travel.get(key) == value
        for key, value in (
            ("dimensions", "minecraft:overworld,minecraft:the_nether,minecraft:the_end"),
            ("same_player_object", "true"),
            ("same_network_handler", "true"),
            ("same_rust_generation", "true"),
        )
    ):
        raise ValueError("the same live Rust player session did not reach the End")

    authorized = callback_authorization_fields(log)
    mutation_line = marker_line(log, FABRIC_MUTATION, "Fabric player-break callback mutation")
    mutation = marker_fields(log, FABRIC_MUTATION, "Fabric player-break callback mutation")
    staged = marker_fields(log, STAGED, "staged End callback receipt")
    completed = marker_fields(log, REGION_COMPLETED, "forced End region write")
    target = marker_fields(log, CRASH_TARGET, "End crash target")
    halt = marker_fields(log, CRASH_HALT, "post-force crash halt")
    position = ",".join(map(str, POSITION))
    fabric_position = f"class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}}"
    if (
        authorized.get("sequence") != staged.get("sequence")
        or authorized.get("world_id") != target.get("world_id")
        or authorized.get("dimension") != "minecraft:the_end"
        or authorized.get("position") != position
        or authorized.get("callback") != "rsfabric:player-block-break-after"
        or authorized.get("before") != "minecraft:air"
        or authorized.get("before_state_id") != "0"
        or authorized.get("after") != "minecraft:gold_block"
        or authorized.get("after_state_id") != str(GOLD_STATE_ID)
        or authorized.get("one_shot") != "true"
        or mutation.get("event") != "PlayerBlockBreakEvents.AFTER"
        or mutation.get("generation") != travel.get("generation")
        or mutation.get("uuid") != travel.get("player_uuid")
        or mutation.get("dimension") != "minecraft:the_end"
        or fabric_position not in mutation_line
        or mutation.get("from") != "minecraft:glass"
        or mutation.get("from_state_id") != "519"
        or mutation.get("to") != "minecraft:gold_block"
        or mutation.get("to_state_id") != str(GOLD_STATE_ID)
        or mutation.get("exact_player") != "true"
        or mutation.get("exact_world") != "true"
        or mutation.get("server_thread") != "true"
        or mutation.get("callback_block_entity") != "none"
        or staged.get("rust_accepted") != "true"
        or staged.get("dimension") != "minecraft:the_end"
        or staged.get("position") != position
        or staged.get("before") != "minecraft:glass"
        or staged.get("before_state_id") != "519"
        or staged.get("after") != "minecraft:gold_block"
        or staged.get("after_state_id") != str(GOLD_STATE_ID)
        or staged.get("revision") != "1"
        or staged.get("durable") != "false"
        or target.get("dimension") != "minecraft:the_end"
        or target.get("position") != position
        or target.get("sequence") != staged.get("sequence")
        or target.get("revision") != "1"
        or target.get("after") != "minecraft:gold_block"
        or completed.get("chunk_x") != str(POSITION[0] >> 4)
        or completed.get("chunk_z") != str(POSITION[2] >> 4)
        or completed.get("region_file_force") != "true"
        or completed.get("region_directory_force") != "true"
        or halt.get("exit") != "76"
        or halt.get("participant_commit_recorded") != "false"
    ):
        raise ValueError("the real End callback did not stop after region force and before receipt promotion")

    ordered = [
        log.index(marker_line(log, marker, description))
        for marker, description in (
            (TRAVEL_COMPLETE, "Overworld-to-Nether-to-End travel"),
            (CALLBACK_AUTHORIZED, "Rust-authorized Fabric callback write"),
            (FABRIC_MUTATION, "Fabric player-break callback mutation"),
            (STAGED, "staged End callback receipt"),
            (REGION_COMPLETED, "forced End region write"),
            (CRASH_TARGET, "End crash target"),
            (CRASH_HALT, "post-force crash halt"),
        )
    ]
    if ordered != sorted(ordered):
        raise ValueError("the crash did not follow the region force and precede receipt promotion")
    return target


def verify_restart(server_log, client_log, world_id, world_name, player_uuid, fixture):
    required_server_markers = (
        "Starting minecraft server version 1.20.1",
        "Loading Minecraft 1.20.1 with Fabric Loader",
        f'Preparing level "{world_name}"',
        "Done (",
    )
    if any(marker not in server_log for marker in required_server_markers):
        raise ValueError("the same Fabric world did not restart")
    restart_world = marker_fields(server_log, WORLD_READY, "restarted world identity")
    if restart_world.get("world_id") != world_id or restart_world.get("level") != world_name:
        raise ValueError("restart opened a different world identity or level")
    identity = json.loads((fixture / world_name / ".rs-fabric-world-identity.json").read_text())
    if str(identity.get("world_id", "")).lower() != world_id.lower():
        raise ValueError("restart opened a different world identity")
    playerdata = fixture / world_name / "playerdata" / f"{player_uuid}.dat"
    if TRAVEL.playerdata_dimension(playerdata) != "minecraft:the_end":
        raise ValueError("the same player was not saved in the End after restart")
    block_marker = (
        f"BLOCK_STATE_IN_CHUNK_RECEIVED position={POSITION} state_id={GOLD_STATE_ID} "
        f"chunk=({POSITION[0] >> 4}, {POSITION[2] >> 4}) observations="
    )
    if "STATUS_OK version=1.20.1 protocol=763" not in client_log or block_marker not in client_log:
        raise ValueError("Protocol 763 did not read End Gold from Chunk Data after restart")
    return "minecraft:the_end"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-directory", type=Path, required=True)
    parser.add_argument("--cache-root", type=Path, default=CACHE_DEFAULT)
    parser.add_argument(
        "--jdk17-home", type=Path, default=ROOT.parent / "rs-fabric-cache" / "toolchains" / "jdk-17"
    )
    parser.add_argument("--gradle-jdk-home", type=Path, default=Path("/usr/lib/jvm/java-25-openjdk-amd64"))
    parser.add_argument("--keep-fixture", action="store_true")
    args = parser.parse_args()
    if os.name != "posix":
        raise SystemExit("the End recovery proof requires Linux")

    source_identity = TRAVEL.clean_source_identity()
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
    cargo_target = cache / "cargo-target"
    runtime = cargo_target / "debug" / "rs-fabric-runtime"
    frontend_jar = FRONTEND / "build" / "libs" / "rs-fabric-frontend-0.1.0.jar"
    jdk17 = args.jdk17_home.resolve(strict=True)
    gradle_jdk = args.gradle_jdk_home.resolve(strict=True)

    environment = os.environ.copy()
    for key in list(environment):
        if key.startswith("RS_FABRIC_M3_TEST_"):
            environment.pop(key)
    for key in (
        "RS_FABRIC_M3_CHUNK_REGION_WRITE_CRASH",
        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE",
        "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK",
        "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN",
        "RS_FABRIC_PLAYER_BREAK_LATE_CALLBACK_WRITE_PROBE",
        "RS_FABRIC_UNKNOWN_CALLBACK_WORLD_WRITE",
        "CLASSPATH",
        "JAVA_TOOL_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "_JAVA_OPTIONS",
    ):
        environment.pop(key, None)
    environment.update(
        {
            "TMPDIR": str(temp),
            "PYTHONPYCACHEPREFIX": str(cache / "pycache"),
            "GRADLE_USER_HOME": str(Path.home() / ".gradle"),
            "CARGO_TARGET_DIR": str(cargo_target),
            "RS_FABRIC_JDK17_HOME": str(jdk17),
            "RS_FABRIC_GRADLE_JDK_HOME": str(gradle_jdk),
            "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str((FRONTEND / "build" / "libs").resolve()),
            "PATH": str(gradle_jdk / "bin") + os.pathsep + environment.get("PATH", ""),
        }
    )

    processes = []
    try:
        TRAVEL.run_logged(
            [
                str(FRONTEND / "gradlew"), "--no-daemon", "--console=plain", "--warning-mode=all",
                f"-Dorg.gradle.java.home={gradle_jdk}", f"-Dorg.gradle.java.installations.paths={jdk17}",
                "bridgeJar", "observerAgentJar", "compileWorldAuthorityFdNativeAgent", "remapJar",
            ],
            FRONTEND,
            environment,
            evidence / "gradle.log",
            1200,
        )
        TRAVEL.run_logged(
            ["cargo", "build", "--locked", "--features", "jvm-callback", "-p", "rs-fabric-runtime"],
            ROOT,
            environment,
            evidence / "cargo.log",
            1200,
        )
        if not runtime.is_file() or not frontend_jar.is_file():
            raise RuntimeError("the exact-source runtime or frontend artifact was not built")

        action_port, java_port = reserve_port(), reserve_port()
        while action_port == java_port:
            java_port = reserve_port()
        TRAVEL.copy_fixture(source, fixture, frontend_jar, java_port, run_id)
        action_env = environment.copy()
        action_env.update(
            {
                "RS_FABRIC_BIND": f"127.0.0.1:{action_port}",
                "RS_FABRIC_OFFLINE_AUTH": "1",
                "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL": "overworld-nether-end",
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION": "minecraft:the_end",
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION": ",".join(map(str, POSITION)),
                "RS_FABRIC_M3_CHUNK_REGION_WRITE_CRASH": "1",
            }
        )
        action_log = evidence / "action-runtime.log"
        with action_log.open("wb") as log:
            scenario_command, scenario_environment = m3_scenario.rewrite(
                [
                    str(runtime),
                    "--m3-player-action-offline-durable-fabric-callback-after-travel-smoke",
                    str(fixture),
                ],
                action_env,
                log=log,
            )
            action_runtime = subprocess.Popen(
                scenario_command,
                cwd=fixture,
                env=scenario_environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        processes.append(action_runtime)
        wait_for_log(action_log, action_runtime, (WORLD_READY, TRANSPORT_READY), 240, "End action runtime")

        ready, release = evidence / "action-ready", evidence / "action-release"
        client_log = evidence / "action-client.log"
        client_command = [
            sys.executable, str(ROOT / "scripts" / "phase1-smoke.py"), "--host", "127.0.0.1",
            "--port", str(action_port), "--timeout", "120", "--username", "M3Callback",
            "--allow-variable-spawn", "--allow-uncompressed", "--fabric-server-budget",
            "--m3-break-block", "auto", "--m3-break-block-state-id", "auto",
            "--m3-break-final-state-id", str(GOLD_STATE_ID), "--m3-player-action-dimension", "minecraft:the_end",
            "--expect-respawn-dimensions", "minecraft:the_nether", "minecraft:the_end",
            "--m3-break-ready-file", str(ready), "--m3-break-release-file", str(release),
        ]
        with client_log.open("wb") as log:
            action_client = subprocess.Popen(
                client_command, cwd=fixture, env=environment, stdout=log, stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        processes.append(action_client)
        wait_for_file(ready, action_client, 180, "End callback client")
        wait_for_log(action_log, action_runtime, (ACTION_PREPARED,), 180, "End callback preparation")
        release.write_text("release\n", encoding="ascii")
        action_client_status = action_client.wait(timeout=180)
        action_text = read_log(client_log)
        if action_runtime.wait(timeout=300) != 76:
            raise RuntimeError(f"runtime missed the forced-region crash cut: {read_log(action_log)[-5000:]}")
        if (
            "M3_PLAYER_ACTION_TARGET_DISCOVERED" not in action_text
            or "M3_PLAYER_BREAK_BARRIER_RELEASED" not in action_text
            or (
                action_client_status != 0
                and "EOFError: closed after 0 of 1 bytes" not in action_text
            )
        ):
            raise ValueError("Protocol 763 client did not issue the End action before the injected crash")
        crash_target = verify_crash_cut(read_log(action_log))
        world = TRAVEL.marker_fields(read_log(action_log), WORLD_READY, "action world identity")
        if world.get("world_id") != crash_target.get("world_id"):
            raise ValueError("the forced End block does not belong to the action world")

        player_uuid = next(
            part.partition("=")[2]
            for part in TRAVEL.one_line(read_log(action_log), TRAVEL_COMPLETE, "End travel").split()
            if part.startswith("player_uuid=")
        )
        recovery_port = reserve_port()
        recovery_env = environment.copy()
        recovery_env.update(
            {
                "RS_FABRIC_BIND": f"127.0.0.1:{recovery_port}",
                "RS_FABRIC_OFFLINE_AUTH": "1",
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION": "minecraft:the_end",
            }
        )
        recovery_log = evidence / "recovery-runtime.log"
        with recovery_log.open("wb") as log:
            scenario_command, scenario_environment = m3_scenario.rewrite(
                [
                    str(runtime), "--m3-player-action-offline-end-gold-durable-recovery-smoke-reload",
                    str(fixture), ",".join(map(str, POSITION)),
                ],
                recovery_env,
                log=log,
            )
            recovery_runtime = subprocess.Popen(
                scenario_command,
                cwd=fixture,
                env=scenario_environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        processes.append(recovery_runtime)
        wait_for_log(
            recovery_log, recovery_runtime, (WORLD_READY, TRANSPORT_READY), 240, "End recovery runtime"
        )
        recovery_client_log = evidence / "recovery-client.log"
        with recovery_client_log.open("wb") as log:
            recovery_client = subprocess.Popen(
                [
                    sys.executable, str(ROOT / "scripts" / "phase1-smoke.py"), "--host", "127.0.0.1",
                    "--port", str(recovery_port), "--timeout", "120", "--username", "M3Callback",
                    "--allow-variable-spawn", "--m3-player-action-dimension", "minecraft:the_end",
                    "--expect-block-in-chunk",
                    f"{POSITION[0]},{POSITION[1]},{POSITION[2]}:{GOLD_STATE_ID}",
                ],
                cwd=ROOT,
                env=environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        processes.append(recovery_client)
        block_marker = (
            f"BLOCK_STATE_IN_CHUNK_RECEIVED position={POSITION} state_id={GOLD_STATE_ID} "
            f"chunk=({POSITION[0] >> 4}, {POSITION[2] >> 4}) observations="
        )
        wait_for_log(
            recovery_client_log,
            recovery_client,
            ("STATUS_OK version=1.20.1 protocol=763", block_marker),
            180,
            "Protocol 763 End Gold readback",
        )
        TRAVEL.terminate_runtime(recovery_client)
        processes.remove(recovery_client)
        TRAVEL.terminate_runtime(recovery_runtime)
        processes.remove(recovery_runtime)
        dimension = verify_restart(
            read_log(recovery_log),
            read_log(recovery_client_log),
            crash_target["world_id"],
            world["level"],
            player_uuid,
            fixture,
        )
        if TRAVEL.clean_source_identity() != source_identity:
            raise RuntimeError("source worktree changed during the End recovery proof")
        result = {
            "schema": 1,
            "result": "passed",
            **source_identity,
            "worldId": crash_target["world_id"],
            "sequence": int(crash_target["sequence"]),
            "dimension": "minecraft:the_end",
            "position": list(POSITION),
            "block": "minecraft:gold_block",
            "protocol": 763,
            "stateId": GOLD_STATE_ID,
            "rustCallbackWriteAuthorized": True,
            "fabricCallbackMutationObserved": True,
            "forcedRegionCrashThenRestart": True,
            "endGoldObservedAfterRestart": True,
            "playerDimensionAfterRestart": dimension,
            "runtimeSha256": sha256_file(runtime),
            "frontendJarSha256": sha256_file(frontend_jar),
            "actionClientLogSha256": sha256_file(client_log),
            "recoveryClientLogSha256": sha256_file(recovery_client_log),
            "evidenceDirectory": str(evidence),
        }
        result_path = evidence / "result.json"
        result_path.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
        print(f"M3_END_CALLBACK_REGION_CRASH_RECOVERY_OK report={result_path}")
    finally:
        for process in reversed(processes):
            TRAVEL.terminate_runtime(process)
        if not args.keep_fixture:
            TRAVEL.cleanup_fixture(fixture)


if __name__ == "__main__":
    main()

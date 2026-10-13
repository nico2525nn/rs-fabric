#!/usr/bin/env python3
"""Live proof for the Linux Phase 8 Hybrid-to-FullJava promotion contract."""

import importlib.util
import json
import os
from pathlib import Path
import queue
import re
import subprocess
import sys
import threading
import time
import uuid


ROOT = Path(__file__).resolve().parents[1]
FRONTEND = ROOT / "fabric-frontend"
HELPER_PATH = ROOT / "scripts" / "phase8-full-java-smoke.py"
HELPER_SPEC = importlib.util.spec_from_file_location("phase8_full_java_smoke", HELPER_PATH)
if HELPER_SPEC is None or HELPER_SPEC.loader is None:
    raise RuntimeError(f"could not load the Phase 8 FULL_JAVA smoke helpers from {HELPER_PATH}")
HELPER = importlib.util.module_from_spec(HELPER_SPEC)
HELPER_SPEC.loader.exec_module(HELPER)


def require_java_home(environment, variable, fallback):
    home = Path(environment.get(variable, fallback)).expanduser().resolve()
    if not (home / "bin" / "java").is_file():
        raise FileNotFoundError(f"{variable} does not contain a Java executable: {home}")
    return home


def assert_world_busy(binary, config, environment, game_directory, phase):
    competing_environment = environment.copy()
    competing_environment["RS_FABRIC_PHASE4_PROTOCOL_GATE"] = str(
        game_directory / f".phase8-promotion-competing-{phase}-{uuid.uuid4().hex}"
    )
    result = subprocess.run(
        [str(binary), "--phase8-promotion-smoke", str(config)],
        cwd=game_directory,
        env=competing_environment,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=45,
        check=False,
    )
    combined = result.stdout + result.stderr
    if result.returncode == 0 or "RS_FABRIC_WORLD_AUTHORITY_BUSY" not in combined:
        raise RuntimeError(
            f"a second runtime did not fail closed while {phase} held the world authority: "
            f"exit={result.returncode} output={combined}"
        )
    if "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_STARTED" in combined:
        raise RuntimeError(f"the competing runtime started a Hybrid worker during {phase}")


def wait_for_server(port, timeout=300):
    deadline = time.monotonic() + timeout
    last_error = None
    while time.monotonic() < deadline:
        try:
            return HELPER.query_status(port)
        except (OSError, TimeoutError, RuntimeError) as error:
            last_error = error
            time.sleep(0.25)
    raise TimeoutError(f"Minecraft server on port {port} did not become queryable: {last_error}")


def parse_field(line, field):
    match = re.search(rf"(?:^|\s){re.escape(field)}=([^\s]+)", line)
    if not match:
        raise RuntimeError(f"required field {field}= was missing from: {line.rstrip()}")
    return match.group(1)


def wait_for_exit(process, timeout, description):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        code = process.poll()
        if code is not None:
            return code
        time.sleep(0.1)
    raise TimeoutError(f"{description} did not exit within {timeout} seconds")


def start_supervisor(binary, config, game_directory, java_port, rust_port, environment, failure=False):
    run_id = uuid.uuid4().hex
    gate = game_directory / f".phase8-promotion-protocol-gate-{run_id}"
    child_environment = environment.copy()
    child_environment.update(
        {
            "RS_FABRIC_GAME_DIRECTORY": str(game_directory),
            "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
            "RS_FABRIC_OFFLINE_AUTH": "1",
            "RS_FABRIC_PHASE8_PROMOTION_TOKEN": run_id,
            "RS_FABRIC_PHASE8_PROMOTION_PLAYER_UUID": str(
                HELPER.offline_player_uuid("PhaseESmoke")
            ),
            "RS_FABRIC_PHASE4_PROTOCOL_GATE": str(gate),
        }
    )
    child_environment.pop("RS_FABRIC_JVM_CALLBACK_JAR", None)
    if failure:
        child_environment["RS_FABRIC_PHASE8_PROMOTION_FORCE_SAVE_FAILURE"] = "1"
    else:
        child_environment.pop("RS_FABRIC_PHASE8_PROMOTION_FORCE_SAVE_FAILURE", None)
    process = subprocess.Popen(
        [str(binary), "--phase8-promotion-smoke", str(config)],
        cwd=game_directory,
        env=child_environment,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
    )
    lines = queue.Queue()
    all_lines = []
    reader = threading.Thread(
        target=HELPER.drain_output,
        args=(process.stdout, lines, all_lines),
        daemon=True,
    )
    reader.start()
    return process, reader, lines, all_lines, child_environment, gate


def wait_for_log(process, reader, lines, all_lines, predicate, timeout, description):
    try:
        return HELPER.wait_for_log(
            process, reader, lines, all_lines, predicate, timeout, description
        )
    except (TimeoutError, RuntimeError) as error:
        failures = [
            line.rstrip()
            for line in all_lines
            if "Phase 8 promotion failed closed:" in line
            or "PHASE4_SMOKE_FAILED" in line
            or "JVM callback startup failed:" in line
        ]
        if failures:
            raise RuntimeError(f"{description} failed: {failures[-3:]}") from error
        raise


def run_successful_promotion(binary, config, game_directory, java_port, rust_port, environment):
    process, reader, lines, all_lines, child_environment, gate = start_supervisor(
        binary, config, game_directory, java_port, rust_port, environment
    )
    world_root = game_directory / "phase8 custom-world-雪"
    username = "PhaseESmoke"
    try:
        authority_line = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PROMOTION_AUTHORITY_HELD" in line,
            60,
            "the supervisor's world authority lease",
        )
        world_id = parse_field(authority_line, "world_id")
        if f"root={world_root}" not in authority_line:
            raise RuntimeError("the supervisor claimed a world root different from level-name")
        profile_line = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PROMOTION_PROFILE_FIXED" in line,
            30,
            "the resolved launch profile snapshot",
        )
        if not all(
            f"{key}=" in profile_line
            for key in ("minecraft", "loader", "fabric_api", "fingerprint", "world_name", "world_id")
        ):
            raise RuntimeError(f"the promotion supervisor did not report its fixed profile: {profile_line}")

        worker_line = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_STARTED" in line,
            30,
            "the Hybrid worker spawn",
        )
        worker_pid = int(parse_field(worker_line, "pid"))
        authority_fd = parse_field(worker_line, "authority_fd")
        worker_ready = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PROMOTION_HYBRID_READY" in line,
            900,
            "Hybrid guarded dispatch readiness",
        )
        if int(parse_field(worker_ready, "rust_event_dispatches")) < 40:
            raise RuntimeError(f"the Hybrid worker had not reached the guarded tick checkpoint: {worker_ready}")

        java_status = wait_for_server(java_port)
        rust_status = wait_for_server(rust_port)
        if java_status["version"]["name"] != "1.20.1" or rust_status["version"]["name"] != "1.20.1":
            raise RuntimeError(
                f"the live Hybrid run did not expose both protocol-763 servers: "
                f"java={java_status['version']} rust={rust_status['version']}"
            )
        worker_authority = os.stat(f"/proc/{worker_pid}/fd/{authority_fd}")
        expected_world = world_root.stat()
        if (worker_authority.st_dev, worker_authority.st_ino) != (
            expected_world.st_dev,
            expected_world.st_ino,
        ):
            raise RuntimeError("the Hybrid worker did not inherit the supervisor's exact world inode")
        assert_world_busy(binary, config, child_environment, game_directory, "Hybrid worker")

        def grant_saved_player_state(joined_username):
            if process.stdin is None:
                raise RuntimeError("the promotion supervisor has no command input")
            process.stdin.write(f"give {joined_username} minecraft:diamond 3\n")
            process.stdin.flush()
            wait_for_log(
                process,
                reader,
                lines,
                all_lines,
                lambda line: "Gave 3 [Diamond] to " in line and joined_username in line,
                45,
                "the server-side player inventory update",
            )

        hybrid_player = HELPER.verify_player_login(
            java_port, username=username, on_game_join=grant_saved_player_state
        )
        if not hybrid_player["gameJoin"]:
            raise RuntimeError("the Hybrid player did not complete protocol-763 Game Join")
        wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: username in line
            and ("left the game" in line or "lost connection" in line),
            30,
            "the Hybrid player disconnect before world shutdown",
        )
        gate.write_text("protocol and player save setup complete\n", encoding="utf-8")

        worker_exit = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_EXITED" in line,
            180,
            "the Hybrid worker's clean save and exit",
        )
        worker_exit_index = all_lines.index(worker_exit + "\n")
        full_java_start = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA_STARTING" in line,
            30,
            "FullJava promotion after worker save verification",
        )
        if all_lines.index(full_java_start + "\n") <= worker_exit_index:
            raise RuntimeError("FullJava started before the Hybrid worker had fully exited")
        if parse_field(worker_exit, "world_id") != world_id or parse_field(full_java_start, "world_id") != world_id:
            raise RuntimeError("world identity changed across the worker and FullJava handoff")
        selected_full_java_profile = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_EXECUTION_MODE_SELECTED mode=FULL_JAVA" in line,
            30,
            "the resumed FullJava launch profile",
        )
        profile_fields = ("minecraft", "loader", "fabric_api", "fingerprint")
        if any(
            parse_field(profile_line, field) != parse_field(selected_full_java_profile, field)
            for field in profile_fields
        ):
            raise RuntimeError(
                "FullJava did not reuse the resolved Hybrid profile: "
                f"hybrid={profile_line} full_java={selected_full_java_profile}"
            )

        handoff_line = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_WORLD_AUTHORITY_HANDOFF_READY" in line
            and "fd=" in line,
            30,
            "the FullJava inherited world descriptor",
        )
        launch_line = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_FULL_JAVA_LAUNCH_STARTED" in line,
            300,
            "the supervised FullJava process launch",
        )
        java_pid = parse_field(launch_line, "pid")
        full_java_authority = os.stat(
            f"/proc/{java_pid}/fd/{parse_field(handoff_line, 'fd')}"
        )
        expected_world = world_root.stat()
        if (full_java_authority.st_dev, full_java_authority.st_ino) != (
            expected_world.st_dev,
            expected_world.st_ino,
        ):
            raise RuntimeError("FullJava did not inherit the same world authority inode")
        assert_world_busy(binary, config, child_environment, game_directory, "FullJava child")

        # Promotion readiness requires the native P acknowledgement emitted by
        # the authenticated JOIN callback. Connect the saved player before
        # waiting for the supervisor's final ready marker to avoid a circular
        # dependency between readiness and the action that proves player restore.
        wait_for_server(java_port)
        player_login = HELPER.verify_player_login(java_port, username=username)
        if not player_login["gameJoin"]:
            raise RuntimeError("the same player did not reconnect to the FullJava server")

        full_java_ready = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_FULL_JAVA_SERVER_READY" in line,
            900,
            "FullJava readiness after both saved world state and player reconnection",
        )
        if "RS_FABRIC_FULL_JAVA_AUTHORITY_READINESS record=PROMOTION_PLAYER" not in "".join(all_lines):
            raise RuntimeError("FullJava readiness was reported without the private player-restored record")
        if "RS_FABRIC_PHASE8_PROMOTION_WORLD_STATE_RESTORED" not in "".join(all_lines):
            raise RuntimeError("FullJava did not load the saved Mod world state")

        state_line = next(
            (line for line in all_lines if "RS_FABRIC_PHASE8_PROMOTION_SAVED_STATE_VERIFIED" in line),
            None,
        )
        if state_line is None or parse_field(state_line, "player_uuid") != str(
            HELPER.offline_player_uuid(username)
        ):
            raise RuntimeError("the Hybrid shutdown did not verify the saved UUID-bound player data")
        player_data = world_root / "playerdata" / f"{HELPER.offline_player_uuid(username)}.dat"
        HELPER.read_player_checkpoint(player_data)
        if not (world_root / "data" / "rsfabric_phase8_world_state.dat").is_file():
            raise RuntimeError("the Hybrid world-state PersistentState file was not saved")
        if not (world_root / "level.dat").is_file():
            raise RuntimeError("the promoted Minecraft world did not save level.dat")

        if process.stdin is None:
            raise RuntimeError("the promotion supervisor has no command input")
        process.stdin.write("stop\n")
        process.stdin.flush()
        exit_code = wait_for_exit(process, 450, "FullJava server shutdown")
        reader.join(timeout=5)
        if exit_code != 0:
            raise RuntimeError(f"the promotion supervisor exited with {exit_code}")
        if "PHASE8_PROMOTION_OK" not in "".join(all_lines):
            raise RuntimeError("the supervisor did not report a completed Phase 8 F live proof")
        print(
            "PHASE8_F_LIVE_PROMOTION_OK "
            f"world_id={world_id} player_uuid={HELPER.offline_player_uuid(username)} "
            f"hybrid_ready={bool(worker_ready)} full_java_ready={bool(full_java_ready)} "
            "same_world_inode=true same_player_reconnected=true authority_held_across_handoff=true"
        )
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=10)
        reader.join(timeout=5)
        if process.stdin is not None:
            process.stdin.close()


def run_save_rejection(binary, config, game_directory, java_port, rust_port, environment):
    process, reader, lines, all_lines, child_environment, gate = start_supervisor(
        binary, config, game_directory, java_port, rust_port, environment, failure=True
    )
    try:
        wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PROMOTION_HYBRID_READY" in line,
            900,
            "Hybrid readiness for the save-proof rejection case",
        )
        gate.write_text("release save-proof rejection scenario\n", encoding="utf-8")
        exit_code = wait_for_exit(process, 450, "save-proof rejection")
        reader.join(timeout=5)
        output = "".join(all_lines)
        if exit_code == 0 or "RS_FABRIC_PHASE8_PROMOTION_SAVE_FAILED" not in output:
            raise RuntimeError(
                f"a rejected Hybrid save proof did not fail closed: exit={exit_code} output={output}"
            )
        if "RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA_STARTING" in output or "RS_FABRIC_FULL_JAVA_LAUNCH_STARTED" in output:
            raise RuntimeError("FullJava restarted after the Hybrid save proof was rejected")
        print("PHASE8_F_SAVE_PROOF_REJECTION_FAILS_CLOSED_OK full_java_restarted=false")
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=10)
        reader.join(timeout=5)
        if process.stdin is not None:
            process.stdin.close()


def run_smoke():
    if not sys.platform.startswith("linux"):
        raise RuntimeError("Phase 8 F promotion smoke requires Linux descriptor inheritance")
    initial_environment = os.environ.copy()
    cache_root = Path(
        initial_environment.get("RS_FABRIC_CACHE_ROOT", ROOT.parent / "rs-fabric-cache")
    ).expanduser().resolve()
    jdk17 = require_java_home(
        initial_environment,
        "RS_FABRIC_JDK17_HOME",
        cache_root / "toolchains" / "jdk-17",
    )
    gradle_jdk = require_java_home(
        initial_environment,
        "RS_FABRIC_GRADLE_JDK_HOME",
        "/usr/lib/jvm/java-25-openjdk-amd64",
    )
    environment = HELPER.prepare_environment(cache_root, jdk17, gradle_jdk)
    cargo_home = cache_root / "cargo-home"
    cargo_target = cache_root / "phase8-promotion-target"
    cargo_home.mkdir(parents=True, exist_ok=True)
    cargo_target.mkdir(parents=True, exist_ok=True)
    environment["CARGO_HOME"] = str(cargo_home)
    environment["CARGO_TARGET_DIR"] = str(cargo_target)
    run_id = uuid.uuid4().hex
    phase4_run_directory = f"phase8-promotion-{run_id[:16]}"

    subprocess.run(
        [
            "./gradlew",
            "--no-daemon",
            "--console=plain",
            "--warning-mode=all",
            f"-Dorg.gradle.java.home={gradle_jdk}",
            f"-Dorg.gradle.java.installations.paths={jdk17}",
            f"-Prsfabric.phase4RunDirectoryName={phase4_run_directory}",
            "-Prsfabric.readinessMarkerSpoofProbe=true",
            "bridgeJar",
            "noopModJar",
            "test",
            "remapJar",
            "writeEmbeddedRuntimeConfig",
            "compileWorldAuthorityExecProbe",
        ],
        cwd=FRONTEND,
        env=environment,
        check=True,
    )
    subprocess.run(
        [
            "cargo",
            "test",
            "--locked",
            "--features",
            "jvm-callback",
            "-p",
            "rs-fabric-runtime",
        ],
        cwd=ROOT,
        env=environment,
        check=True,
    )
    subprocess.run(
        [
            "cargo",
            "build",
            "--locked",
            "--features",
            "jvm-callback",
            "-p",
            "rs-fabric-runtime",
        ],
        cwd=ROOT,
        env=environment,
        check=True,
    )

    launch_config = FRONTEND / "build" / "phase4" / "embedded-runtime.json"
    mod_jar = FRONTEND / "build" / "libs" / "rs-fabric-noop-mod.jar"
    if not launch_config.is_file() or not mod_jar.is_file():
        raise FileNotFoundError("Phase 8 F launch config or Fabric probe Mod jar was not built")
    binary = Path(environment["CARGO_TARGET_DIR"]) / "debug" / "rs-fabric-runtime"
    scenario_root = cache_root / "phase8-promotion"
    scenario_root.mkdir(parents=True, exist_ok=True)

    successful_run = scenario_root / f"promotion-{run_id}"
    java_port = HELPER.free_port()
    rust_port = HELPER.free_port()
    while rust_port == java_port:
        rust_port = HELPER.free_port()
    HELPER.prepare_scenario(successful_run, mod_jar, java_port)
    run_successful_promotion(
        binary, launch_config, successful_run, java_port, rust_port, environment
    )

    failed_run = scenario_root / f"save-rejection-{uuid.uuid4().hex}"
    failed_java_port = HELPER.free_port()
    failed_rust_port = HELPER.free_port()
    while failed_rust_port == failed_java_port:
        failed_rust_port = HELPER.free_port()
    HELPER.prepare_scenario(failed_run, mod_jar, failed_java_port)
    run_save_rejection(
        binary,
        launch_config,
        failed_run,
        failed_java_port,
        failed_rust_port,
        environment,
    )


if __name__ == "__main__":
    run_smoke()

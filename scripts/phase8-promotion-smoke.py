#!/usr/bin/env python3
"""Live proof for the Linux Phase 8 Hybrid-to-FullJava promotion contract."""

import importlib.util
import json
import os
from pathlib import Path
import queue
import re
import signal
import shutil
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


def discover_gradle_java_home(environment):
    configured = environment.get("RS_FABRIC_GRADLE_JDK_HOME")
    if configured:
        return require_java_home(
            {"RS_FABRIC_GRADLE_JDK_HOME": configured},
            "RS_FABRIC_GRADLE_JDK_HOME",
            configured,
        )

    java_home = environment.get("JAVA_HOME")
    if java_home:
        return require_java_home({"JAVA_HOME": java_home}, "JAVA_HOME", java_home)

    java_executable = shutil.which("java", path=environment.get("PATH"))
    if java_executable:
        discovered_home = Path(java_executable).resolve().parent.parent
        return require_java_home(
            {"PATH Java": discovered_home}, "PATH Java", discovered_home
        )

    raise FileNotFoundError(
        "no Gradle Java installation found; set RS_FABRIC_GRADLE_JDK_HOME or JAVA_HOME, "
        "or put java on PATH"
    )


def assert_world_busy(binary, config, environment, game_directory, phase):
    competing_environment = environment.copy()
    competing_environment["RS_FABRIC_PHASE4_PROTOCOL_GATE"] = str(
        game_directory / f".phase8-promotion-competing-{phase}-{uuid.uuid4().hex}"
    )
    process = subprocess.Popen(
        [str(binary), "--phase8-promotion-smoke", str(config)],
        cwd=game_directory,
        env=competing_environment,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        start_new_session=True,
    )
    try:
        stdout, stderr = process.communicate(timeout=45)
    except subprocess.TimeoutExpired as error:
        terminate_process_group(process)
        stdout, stderr = process.communicate()
        raise RuntimeError(
            f"the competing runtime did not resolve its world-lease request during {phase}: "
            f"output={stdout}{stderr}"
        ) from error
    combined = stdout + stderr
    if process.returncode == 0 or "RS_FABRIC_WORLD_AUTHORITY_BUSY" not in combined:
        raise RuntimeError(
            f"a second runtime did not fail closed while {phase} held the world authority: "
            f"exit={process.returncode} output={combined}"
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


def process_group_exists(process_group):
    try:
        os.killpg(process_group, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True


def terminate_residual_process_group(process_group, timeout=10):
    if not process_group_exists(process_group):
        return
    try:
        os.killpg(process_group, signal.SIGTERM)
    except ProcessLookupError:
        return

    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if not process_group_exists(process_group):
            return
        time.sleep(0.05)

    try:
        os.killpg(process_group, signal.SIGKILL)
    except ProcessLookupError:
        return

    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if not process_group_exists(process_group):
            return
        time.sleep(0.05)
    raise TimeoutError("residual process group still exists after SIGKILL")


def terminate_process_group(process, timeout=450):
    process_group = process.pid
    try:
        if process.poll() is None:
            if process.stdin is not None:
                try:
                    process.stdin.write("stop\n")
                    process.stdin.flush()
                except (BrokenPipeError, OSError):
                    pass
            try:
                process.send_signal(signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                process.wait(timeout=timeout)
            except subprocess.TimeoutExpired:
                # The supervisor treats a second signal as a force-stop request and
                # still waits for and reaps the child while it owns the world lease.
                try:
                    process.send_signal(signal.SIGTERM)
                except ProcessLookupError:
                    # It may have exited between the timeout and this signal.
                    pass
                process.wait(timeout=30)
    finally:
        # Never signal the shared process group until the supervisor has exited
        # and reaped its child while it still owns the world authority lease.
        if process.poll() is not None:
            terminate_residual_process_group(process_group)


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
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
        start_new_session=True,
    )
    lines = queue.Queue()
    all_lines = []
    diagnostic_lines = queue.Queue()
    diagnostic_all_lines = []
    reader = threading.Thread(
        target=HELPER.drain_output,
        args=(process.stdout, lines, all_lines),
        daemon=True,
    )
    diagnostic_reader = threading.Thread(
        target=HELPER.drain_output,
        args=(process.stderr, diagnostic_lines, diagnostic_all_lines),
        daemon=True,
    )
    process._phase8_diagnostic_all_lines = diagnostic_all_lines
    reader.start()
    diagnostic_reader.start()
    return (
        process,
        reader,
        diagnostic_reader,
        lines,
        all_lines,
        diagnostic_lines,
        diagnostic_all_lines,
        child_environment,
        gate,
    )


def verify_unpinned_profile_refused(binary, config, mod_jar, directory, java_port, rust_port, environment):
    HELPER.prepare_scenario(directory, mod_jar, java_port)
    probe_path = directory / "mods" / "rs-fabric-noop-mod.jar"
    probe_path.write_bytes(probe_path.read_bytes() + b"unreviewed profile change")
    gate = directory / f".phase8-profile-rejection-{uuid.uuid4().hex}"
    child_environment = environment.copy()
    child_environment.update(
        {
            "RS_FABRIC_GAME_DIRECTORY": str(directory),
            "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
            "RS_FABRIC_OFFLINE_AUTH": "1",
            "RS_FABRIC_PHASE8_PROMOTION_TOKEN": uuid.uuid4().hex,
            "RS_FABRIC_PHASE8_PROMOTION_PLAYER_UUID": str(
                HELPER.offline_player_uuid("PhaseESmoke")
            ),
            "RS_FABRIC_PHASE4_PROTOCOL_GATE": str(gate),
        }
    )
    child_environment.pop("RS_FABRIC_JVM_CALLBACK_JAR", None)
    process = subprocess.Popen(
        [str(binary), "--phase8-promotion-smoke", str(config)],
        cwd=directory,
        env=child_environment,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        start_new_session=True,
    )
    try:
        stdout, stderr = process.communicate(timeout=45)
    except subprocess.TimeoutExpired as error:
        terminate_process_group(process)
        stdout, stderr = process.communicate()
        raise RuntimeError(
            "unpinned profile smoke did not fail during preflight; "
            f"output={stdout}{stderr}"
        ) from error
    output = stdout + stderr
    world_root = directory / "phase8 custom-world-雪"
    if (
        process.returncode == 0
        or "only the pinned Phase 8 test profile" not in output
        or "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_STARTED" in output
        or world_root.exists()
    ):
        raise RuntimeError(
            "an unpinned Modpack was not rejected before world claim and Hybrid launch: "
            f"exit={process.returncode} world_exists={world_root.exists()} output={output}"
        )
    print("PHASE8_F_UNPINNED_PROFILE_REFUSED_BEFORE_WORLD_CLAIM_OK hybrid_started=false")


def wait_for_log(process, reader, lines, all_lines, predicate, timeout, description):
    for line in all_lines:
        if predicate(line):
            return line.rstrip()
    try:
        return HELPER.wait_for_log(
            process, reader, lines, all_lines, predicate, timeout, description
        )
    except (TimeoutError, RuntimeError) as error:
        diagnostic_lines = getattr(process, "_phase8_diagnostic_all_lines", [])
        output_lines = all_lines + diagnostic_lines
        failures = [
            line.rstrip()
            for line in output_lines
            if "Phase 8 promotion failed closed:" in line
            or "PHASE4_SMOKE_FAILED" in line
            or "JVM callback startup failed:" in line
        ]
        if failures:
            raise RuntimeError(f"{description} failed: {failures[-3:]}") from error
        if diagnostic_lines:
            raise RuntimeError(
                f"{description} failed: {error}; recent diagnostic output: "
                f"{[line.rstrip() for line in diagnostic_lines[-20:]]}"
            ) from error
        raise


def wait_for_diagnostic(process, reader, lines, all_lines, predicate, timeout, description):
    for line in all_lines:
        if predicate(line):
            return line.rstrip()
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            line = lines.get(timeout=0.25)
        except queue.Empty:
            if process.poll() is not None and not reader.is_alive():
                raise RuntimeError(
                    f"promotion process exited before {description} with status {process.returncode}"
                )
            continue
        if predicate(line):
            return line.rstrip()
    raise TimeoutError(
        f"timed out waiting for {description}; diagnostic output: "
        f"{[line.rstrip() for line in all_lines[-20:]]}"
    )


def wait_for_log_after_index(process, reader, lines, all_lines, predicate, after_index, timeout, description):
    for index, line in enumerate(all_lines):
        if index > after_index and predicate(line):
            return line.rstrip(), index

    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            line = lines.get(timeout=0.25)
        except queue.Empty:
            if process.poll() is not None and not reader.is_alive():
                raise RuntimeError(
                    f"promotion process exited before {description} with status {process.returncode}"
                )
            continue
        if not predicate(line):
            continue
        # drain_output appends and queues the same string object. Its identity
        # distinguishes repeated readiness markers from the earlier Hybrid run.
        line_index = next(
            (index for index, captured in enumerate(all_lines) if captured is line),
            None,
        )
        if line_index is not None and line_index > after_index:
            return line.rstrip(), line_index

    relevant_lines = [line.rstrip() for line in all_lines[after_index + 1 :]]
    raise TimeoutError(
        f"timed out waiting for {description} after log index {after_index}; "
        f"captured lines: {relevant_lines[-20:]}"
    )


def run_successful_promotion(
    binary, config, game_directory, java_port, rust_port, environment, mutate_profile_after_stop=False
):
    (
        process,
        reader,
        diagnostic_reader,
        lines,
        all_lines,
        diagnostic_lines,
        diagnostic_all_lines,
        child_environment,
        gate,
    ) = start_supervisor(binary, config, game_directory, java_port, rust_port, environment)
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
        unauthenticated_worker = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_UNAUTHENTICATED_SECOND_WORKER_REJECTED" in line,
            30,
            "the unauthenticated second worker rejection under the supervisor lease",
        )
        if parse_field(unauthenticated_worker, "world_id") != world_id:
            raise RuntimeError("the rejected second worker did not share the active world lease")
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
        worker_ready = wait_for_diagnostic(
            process,
            diagnostic_reader,
            diagnostic_lines,
            diagnostic_all_lines,
            lambda line: "RS_FABRIC_PHASE4_TICK_PROTOCOL_READY" in line,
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
            wait_for_diagnostic(
                process,
                diagnostic_reader,
                diagnostic_lines,
                diagnostic_all_lines,
                lambda line: "Gave 3 [Diamond] to " in line and joined_username in line,
                45,
                "the server-side player inventory update",
            )
            process.stdin.write("save-all flush\n")
            process.stdin.flush()
            wait_for_diagnostic(
                process,
                diagnostic_reader,
                diagnostic_lines,
                diagnostic_all_lines,
                lambda line: "Saved the game" in line,
                45,
                "the normal player and world save before disconnect",
            )
            gate.write_text("player joined and normal save completed\n", encoding="utf-8")

        hybrid_player = HELPER.verify_player_login(
            java_port,
            username=username,
            on_game_join=grant_saved_player_state,
            hold_until_disconnect=True,
        )
        if not hybrid_player["gameJoin"]:
            raise RuntimeError("the Hybrid player did not complete protocol-763 Game Join")
        if not hybrid_player["disconnected"]:
            raise RuntimeError("the Hybrid player connection was not held until server disconnect")
        print("PHASE8_HYBRID_PLAYER_DISCONNECTED_BEFORE_WORKER_EXIT_OK")
        if not gate.is_file():
            raise RuntimeError("the Hybrid player save setup did not release its stop gate")

        if mutate_profile_after_stop:
            wait_for_diagnostic(
                process,
                diagnostic_reader,
                diagnostic_lines,
                diagnostic_all_lines,
                lambda line: "RS_FABRIC_PHASE8_RUNTIME_GUARD_STOP_REQUESTED" in line,
                60,
                "Hybrid quiesce before the Modpack mutation probe",
            )
            probe_path = game_directory / "mods" / "rs-fabric-noop-mod.jar"
            probe_path.write_bytes(probe_path.read_bytes() + b"changed during Hybrid run")
            exit_code = wait_for_exit(process, 450, "changed-profile rejection")
            reader.join(timeout=5)
            diagnostic_reader.join(timeout=5)
            output = "".join(all_lines + diagnostic_all_lines)
            if (
                exit_code == 0
                or "Modpack fingerprint changed before Phase 8 FullJava restart" not in output
                or "RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA_STARTING" in output
                or "RS_FABRIC_FULL_JAVA_LAUNCH_STARTED" in output
            ):
                raise RuntimeError(
                    "FullJava did not fail closed after the Hybrid Modpack changed: "
                    f"exit={exit_code} output={output}"
                )
            print("PHASE8_F_PROFILE_CHANGE_REFUSED_BEFORE_FULL_JAVA_OK full_java_restarted=false")
            return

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

        lifecycle_proof = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PROMOTION_LIFECYCLE_PROOF_VERIFIED" in line,
            30,
            "the typed world and player restore lifecycle proof",
        )
        lifecycle_index = all_lines.index(lifecycle_proof + "\n")
        full_java_ready, full_java_ready_index = wait_for_log_after_index(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_FULL_JAVA_SERVER_READY" in line,
            lifecycle_index,
            900,
            "FullJava readiness after both saved world state and player reconnection",
        )
        if lifecycle_index >= full_java_ready_index:
            evidence_lines = [
                line.rstrip()
                for line in all_lines
                if "PHASE8_PROMOTION_LIFECYCLE_PROOF" in line
                or "PHASE8_PROMOTION_WORLD_STATE_RESTORED" in line
                or "PHASE8_PROMOTION_PLAYER_RESTORED" in line
                or "FULL_JAVA_SERVER_READY" in line
            ]
            raise RuntimeError(
                "FullJava readiness preceded the typed world/player restore proof: "
                f"lifecycle_index={lifecycle_index} ready_index={full_java_ready_index} evidence={evidence_lines}"
            )
        complete_output = "".join(all_lines + diagnostic_all_lines)
        if "RS_FABRIC_PHASE8_PROMOTION_WORLD_STATE_RESTORED" not in complete_output:
            raise RuntimeError("FullJava did not load the saved Mod world state")

        state_line = next(
            (
                line
                for line in all_lines + diagnostic_all_lines
                if "RS_FABRIC_PHASE8_PROMOTION_SAVED_STATE_VERIFIED" in line
            ),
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
        diagnostic_reader.join(timeout=5)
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
        terminate_process_group(process)
        reader.join(timeout=5)
        diagnostic_reader.join(timeout=5)
        if process.stdin is not None:
            process.stdin.close()


def run_save_rejection(binary, config, game_directory, java_port, rust_port, environment):
    (
        process,
        reader,
        diagnostic_reader,
        lines,
        all_lines,
        diagnostic_lines,
        diagnostic_all_lines,
        child_environment,
        gate,
    ) = start_supervisor(
        binary, config, game_directory, java_port, rust_port, environment, failure=True
    )
    try:
        wait_for_diagnostic(
            process,
            diagnostic_reader,
            diagnostic_lines,
            diagnostic_all_lines,
            lambda line: "RS_FABRIC_PHASE4_TICK_PROTOCOL_READY" in line,
            900,
            "Hybrid tick readiness for the save-proof rejection case",
        )
        gate.write_text("release save-proof rejection scenario\n", encoding="utf-8")
        exit_code = wait_for_exit(process, 450, "save-proof rejection")
        reader.join(timeout=5)
        diagnostic_reader.join(timeout=5)
        output = "".join(all_lines + diagnostic_all_lines)
        if exit_code == 0 or "RS_FABRIC_PHASE8_PROMOTION_SAVE_FAILED" not in output:
            raise RuntimeError(
                f"a rejected Hybrid save proof did not fail closed: exit={exit_code} output={output}"
            )
        if "RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA_STARTING" in output or "RS_FABRIC_FULL_JAVA_LAUNCH_STARTED" in output:
            raise RuntimeError("FullJava restarted after the Hybrid save proof was rejected")
        print("PHASE8_F_SAVE_PROOF_REJECTION_FAILS_CLOSED_OK full_java_restarted=false")
    finally:
        terminate_process_group(process)
        reader.join(timeout=5)
        diagnostic_reader.join(timeout=5)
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
    gradle_jdk = discover_gradle_java_home(initial_environment)
    environment = HELPER.prepare_environment(cache_root, jdk17, gradle_jdk)
    environment["RS_FABRIC_FULL_JAVA_READINESS_PROTOCOL"] = "authenticated-v2"
    cargo_home = cache_root / "cargo-home"
    cargo_target = Path(
        initial_environment.get(
            "CARGO_TARGET_DIR", cache_root / "target" / "phase8-promotion"
        )
    ).expanduser().resolve()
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
            "-Prsfabric.fullJavaReadinessProtocol=authenticated-v2",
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

    rejected_profile_run = scenario_root / f"profile-rejection-{uuid.uuid4().hex}"
    rejected_java_port = HELPER.free_port()
    rejected_rust_port = HELPER.free_port()
    while rejected_rust_port == rejected_java_port:
        rejected_rust_port = HELPER.free_port()
    verify_unpinned_profile_refused(
        binary,
        launch_config,
        mod_jar,
        rejected_profile_run,
        rejected_java_port,
        rejected_rust_port,
        environment,
    )

    changed_profile_run = scenario_root / f"changed-profile-{uuid.uuid4().hex}"
    changed_java_port = HELPER.free_port()
    changed_rust_port = HELPER.free_port()
    while changed_rust_port == changed_java_port:
        changed_rust_port = HELPER.free_port()
    HELPER.prepare_scenario(changed_profile_run, mod_jar, changed_java_port)
    run_successful_promotion(
        binary,
        launch_config,
        changed_profile_run,
        changed_java_port,
        changed_rust_port,
        environment,
        mutate_profile_after_stop=True,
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

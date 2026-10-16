#!/usr/bin/env python3
"""Live proof for the Linux Phase 8 Hybrid-to-FullJava promotion contract."""

import importlib.util
import io
import json
import os
from pathlib import Path
import queue
import re
import signal
import subprocess
import sys
import threading
import time
import uuid
import zipfile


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


def wait_for_gate_marker(process, marker, timeout, description):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if marker.is_file():
            return
        if process.poll() is not None:
            raise RuntimeError(
                f"{description} exited before reaching its verification gate: "
                f"exit={process.returncode} marker={marker}"
            )
        time.sleep(0.02)
    raise TimeoutError(f"{description} did not reach its verification gate: {marker}")


def replace_mod_jar_with_valid_content_change(game_directory):
    mod_jar = game_directory / "mods" / "rs-fabric-noop-mod.jar"
    original = mod_jar.read_bytes()
    replacement = game_directory / f".phase8-mod-input-change-{uuid.uuid4().hex}.jar"
    with zipfile.ZipFile(io.BytesIO(original), "r") as source:
        with zipfile.ZipFile(replacement, "w", compression=zipfile.ZIP_DEFLATED) as target:
            for item in source.infolist():
                target.writestr(item, source.read(item))
            target.writestr(
                f"META-INF/rs-fabric-phase8-input-change-{uuid.uuid4().hex}.txt",
                b"valid archive content changed after Hybrid startup\n",
            )
    os.chmod(replacement, mod_jar.stat().st_mode & 0o777)
    os.replace(replacement, mod_jar)
    return mod_jar, original


def restore_mod_jar(mod_jar, original):
    replacement = mod_jar.parent.parent / f".phase8-mod-input-restore-{uuid.uuid4().hex}.jar"
    replacement.write_bytes(original)
    os.chmod(replacement, mod_jar.stat().st_mode & 0o777)
    os.replace(replacement, mod_jar)


def replace_runtime_file_atomically(path):
    original = path.read_bytes()
    if not original:
        raise RuntimeError(f"cannot mutate an empty JDK runtime file: {path}")
    changed = bytearray(original)
    changed[len(changed) // 2] ^= 1
    replacement = path.with_name(f".{path.name}.phase8-mutation-{uuid.uuid4().hex}")
    replacement.write_bytes(changed)
    os.chmod(replacement, path.stat().st_mode & 0o777)
    os.replace(replacement, path)
    return original


def restore_runtime_file(path, original):
    replacement = path.with_name(f".{path.name}.phase8-restore-{uuid.uuid4().hex}")
    replacement.write_bytes(original)
    os.chmod(replacement, path.stat().st_mode & 0o777)
    os.replace(replacement, path)


def change_online_mode_property(path):
    original = path.read_bytes()
    if b"online-mode=false" not in original:
        raise RuntimeError(f"server.properties fixture did not contain online-mode=false: {path}")
    replacement = path.with_name(f".{path.name}.phase8-mutation-{uuid.uuid4().hex}")
    replacement.write_bytes(original.replace(b"online-mode=false", b"online-mode=true", 1))
    os.chmod(replacement, path.stat().st_mode & 0o777)
    os.replace(replacement, path)
    return original


def change_command_blocks_property(path):
    original = path.read_bytes()
    lines = original.splitlines(keepends=True)
    changed = False
    for index, line in enumerate(lines):
        if line.startswith(b"enable-command-block="):
            lines[index] = b"enable-command-block=true\n"
            changed = True
            break
    if not changed:
        lines.append(b"enable-command-block=true\n")
    replacement = path.with_name(f".{path.name}.phase8-pre-ready-mutation-{uuid.uuid4().hex}")
    replacement.write_bytes(b"".join(lines))
    os.chmod(replacement, path.stat().st_mode & 0o777)
    os.replace(replacement, path)
    return original


def append_server_properties_comment(path):
    original = path.read_bytes()
    replacement = path.with_name(f".{path.name}.phase8-comment-mutation-{uuid.uuid4().hex}")
    replacement.write_bytes(original + b"\n# phase8 comment-only post-spawn mutation\n")
    os.chmod(replacement, path.stat().st_mode & 0o777)
    os.replace(replacement, path)
    return original


def wait_for_stopped_process(pid, timeout=5):
    status_path = Path(f"/proc/{pid}/status")
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            status = status_path.read_text(encoding="ascii")
        except FileNotFoundError as error:
            raise RuntimeError(f"FullJava exited before SIGSTOP took effect: pid={pid}") from error
        state = next((line.split()[1] for line in status.splitlines() if line.startswith("State:")), "")
        if state in {"T", "t"}:
            return
        time.sleep(0.01)
    raise RuntimeError(f"FullJava did not enter a stopped state after SIGSTOP: pid={pid}")


def start_supervisor(binary, config, game_directory, java_port, rust_port, environment, failure=False):
    run_id = uuid.uuid4().hex
    gate = game_directory / f".phase8-promotion-protocol-gate-{run_id}"
    child_environment = environment.copy()
    if child_environment.get("RS_FABRIC_PHASE8_SMOKE_UNSET_TMPDIR") == "1":
        child_environment.pop("TMPDIR", None)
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
    process, private_readiness = HELPER.PrivateReadinessSignal.spawn(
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
    return process, reader, lines, all_lines, child_environment, gate, private_readiness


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


def run_successful_promotion(
    binary,
    config,
    game_directory,
    java_port,
    rust_port,
    environment,
    reject_runtime_input_change=False,
    jdk_native_input_to_mutate=None,
    runtime_input_to_create=None,
    server_properties_to_mutate=None,
    mutate_server_properties_after_full_java_spawn=False,
    mutate_server_properties_after_full_java_input_read=False,
    mutate_server_properties_after_hybrid_input_read=False,
):
    read_gate_directory = None
    if (
        mutate_server_properties_after_hybrid_input_read
        or mutate_server_properties_after_full_java_input_read
    ):
        gate_role = "hybrid" if mutate_server_properties_after_hybrid_input_read else "full-java"
        read_gate_directory = game_directory / f".phase8-{gate_role}-properties-read-gate"
        read_gate_directory.mkdir()
        environment = environment.copy()
        environment["RS_FABRIC_PHASE8_SERVER_PROPERTIES_READ_GATE_DIR"] = str(
            read_gate_directory.resolve()
        )
        environment["RS_FABRIC_PHASE8_SERVER_PROPERTIES_READ_GATE_ROLE"] = gate_role
        environment["RS_FABRIC_PHASE8_SERVER_PROPERTIES_READ_GATE_PHASE"] = "after-read"
    process, reader, lines, all_lines, child_environment, gate, private_readiness = start_supervisor(
        binary, config, game_directory, java_port, rust_port, environment
    )
    world_root = game_directory / "phase8 custom-world-雪"
    username = "PhaseESmoke"
    changed_mod_jar = None
    original_mod_jar = None
    changed_jdk_native_input = None
    original_jdk_native_input = None
    changed_server_properties = None
    original_server_properties = None
    created_runtime_input = None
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
        if mutate_server_properties_after_hybrid_input_read:
            wait_for_gate_marker(
                process,
                read_gate_directory / "input-bytes-consumed",
                300,
                "Hybrid server.properties byte snapshot",
            )
            changed_server_properties = game_directory / "server.properties"
            original_server_properties = append_server_properties_comment(changed_server_properties)
            (read_gate_directory / "input-bytes-release").write_text("release\n", encoding="ascii")
            exit_code = wait_for_exit(process, 180, "Hybrid post-read properties race rejection")
            reader.join(timeout=5)
            promotion_output = "".join(all_lines)
            expected_reason = (
                "RS_FABRIC_PHASE8_SERVER_PROPERTIES_REJECTED reason="
                "server.properties raw bytes differ from the Hybrid-pinned startup snapshot"
            )
            if exit_code == 0 or expected_reason not in promotion_output:
                raise RuntimeError(
                    "Hybrid did not reject a server.properties edit made immediately after reading "
                    f"its pinned bytes: exit={exit_code} output={promotion_output}"
                )
            if (
                "RS_FABRIC_PHASE8_PROMOTION_HYBRID_READY" in promotion_output
                or "RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA_STARTING" in promotion_output
                or "RS_FABRIC_FULL_JAVA_LAUNCH_STARTED" in promotion_output
            ):
                raise RuntimeError("the Hybrid worker reached readiness after its post-read properties changed")
            try:
                os.kill(worker_pid, 0)
            except ProcessLookupError:
                pass
            else:
                raise RuntimeError(f"the rejected Hybrid worker was not reaped: pid={worker_pid}")
            print("PHASE8_F_HYBRID_POST_READ_PROPERTIES_RACE_FAILS_CLOSED_OK full_java_started=false worker_reaped=true")
            return
        caller_guard_line = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PRIVATE_NATIVE_CALLER_GUARDS_OK" in line,
            60,
            "the live JNI readiness and save callback caller-authentication probe",
        )
        if "RS_FABRIC_PHASE8_PRIVATE_NATIVE_CALLER_GUARDS_OK" not in caller_guard_line:
            raise RuntimeError(f"Phase 8 JNI caller guards were not verified: {caller_guard_line}")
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
        hybrid_temp_directory = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_TEMP_DIRECTORY_VALID role=hybrid" in line,
            30,
            "Hybrid Java/native temporary directory selection",
        )
        if "path=" not in hybrid_temp_directory or "path=/tmp" in hybrid_temp_directory:
            raise RuntimeError(f"Hybrid did not use its resolved persistent temporary directory: {hybrid_temp_directory}")
        fake_done = "[Server thread/INFO] (Minecraft) Done (0.001s)! For help, type \"help\""
        fake_done_index = next(
            (index for index, line in enumerate(all_lines) if fake_done in line), None
        )
        minecraft_ready_index = next(
            (
                index
                for index, line in enumerate(all_lines)
                if "RS_FABRIC_PHASE8_HYBRID_AUTHORITY_READINESS record=MINECRAFT_SERVER_READY" in line
            ),
            None,
        )
        if fake_done_index is None or minecraft_ready_index is None:
            raise RuntimeError("the exact counterfeit Done line and private server-ready receipt were not both observed")
        if fake_done_index >= minecraft_ready_index:
            raise RuntimeError("the counterfeit Done line was observed after the authenticated server-ready receipt")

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
        if reject_runtime_input_change:
            if server_properties_to_mutate is not None:
                changed_server_properties = server_properties_to_mutate
                original_server_properties = change_online_mode_property(
                    changed_server_properties
                )
            elif jdk_native_input_to_mutate is None:
                if runtime_input_to_create is None:
                    changed_mod_jar, original_mod_jar = replace_mod_jar_with_valid_content_change(game_directory)
                else:
                    if runtime_input_to_create.exists() or runtime_input_to_create.parent.exists():
                        raise RuntimeError(
                            "runtime-input creation scenario requires the config directory to be absent"
                        )
                    runtime_input_to_create.parent.mkdir()
                    runtime_input_to_create.write_text('{"enabled":true}\n', encoding="utf-8")
                    created_runtime_input = runtime_input_to_create
            else:
                changed_jdk_native_input = jdk_native_input_to_mutate
                original_jdk_native_input = replace_runtime_file_atomically(changed_jdk_native_input)
        gate.write_text("protocol and player save setup complete\n", encoding="utf-8")

        source_receipt = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_RUNTIME_REQUIREMENT_SOURCE" in line,
            60,
            "the completed MixinExtras generated-class source receipt",
        )
        expected_generated_class = (
            "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalBooleanRefImpl"
        )
        if parse_field(source_receipt, "class") != expected_generated_class:
            raise RuntimeError(f"the source receipt named an unexpected generated class: {source_receipt}")
        if parse_field(source_receipt, "rust_sequence") != "41" or parse_field(
            source_receipt, "receipt_consumed"
        ) != "true":
            raise RuntimeError(f"the source receipt was not consumed during Rust dispatch 41: {source_receipt}")
        source_digest = parse_field(source_receipt, "sha256")
        if re.fullmatch(r"[0-9a-f]{64}", source_digest) is None:
            raise RuntimeError(f"the source receipt did not contain the exact generated-class digest: {source_receipt}")
        latched_requirement = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_RUNTIME_REQUIREMENT_LATCHED" in line,
            30,
            "Rust latching the completed source receipt",
        )
        expected_subject = (
            f"{expected_generated_class}@rust-sequence=41#sha256={source_digest}"
        )
        if expected_subject not in latched_requirement:
            raise RuntimeError(f"Rust latched a requirement without the exact source receipt: {latched_requirement}")

        if reject_runtime_input_change:
            exit_code = wait_for_exit(process, 450, "runtime-input-change fail-closed promotion path")
            reader.join(timeout=5)
            output = "".join(all_lines)
            rejected_changed_inputs = any(
                message in output
                for message in (
                    "runtime inputs changed while Hybrid was running",
                    "server.properties changed after Hybrid became ready",
                    "Modpack changed after its Phase 8 launch profile was resolved",
                )
            )
            if exit_code == 0 or not rejected_changed_inputs:
                raise RuntimeError(
                    f"changed runtime inputs did not block promotion: exit={exit_code} output={output}"
                )
            if "RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA_STARTING" in output or "RS_FABRIC_FULL_JAVA_LAUNCH_STARTED" in output:
                raise RuntimeError("FullJava restarted after the pinned runtime input changed")
            print("PHASE8_F_RUNTIME_INPUT_CHANGE_FAILS_CLOSED_OK full_java_restarted=false")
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
        full_java_output_offset = next(
            index for index, line in enumerate(all_lines) if line.rstrip("\r\n") == launch_line
        )
        java_pid = parse_field(launch_line, "pid")
        if mutate_server_properties_after_full_java_input_read:
            wait_for_gate_marker(
                process,
                read_gate_directory / "input-bytes-consumed",
                300,
                "FullJava server.properties byte snapshot",
            )
            changed_server_properties = game_directory / "server.properties"
            original_server_properties = append_server_properties_comment(changed_server_properties)
            (read_gate_directory / "input-bytes-release").write_text(
                "release\n", encoding="ascii"
            )
            exit_code = wait_for_exit(process, 180, "FullJava post-read properties race rejection")
            reader.join(timeout=5)
            full_java_output = "".join(all_lines[full_java_output_offset:])
            expected_reason = (
                "RS_FABRIC_PHASE8_SERVER_PROPERTIES_REJECTED reason="
                "server.properties raw bytes differ from the Hybrid-pinned startup snapshot"
            )
            if exit_code == 0 or expected_reason not in full_java_output:
                raise RuntimeError(
                    "FullJava did not synchronously reject a server.properties edit made "
                    f"after it consumed the pinned byte snapshot: exit={exit_code} "
                    f"output={full_java_output}"
                )
            if (
                "RS_FABRIC_FULL_JAVA_SERVER_READY" in full_java_output
                or "Starting Minecraft server on" in full_java_output
                or 'Preparing level "' in full_java_output
                or "PHASE8_PROMOTION_OK" in full_java_output
            ):
                raise RuntimeError(
                    "FullJava entered server startup after the post-read properties mutation"
                )
            private_readiness.assert_absent_after_exit(
                process, 5, "post-read-properties-race promotion supervisor"
            )
            print(
                "PHASE8_F_FULL_JAVA_POST_READ_PROPERTIES_RACE_FAILS_CLOSED_OK "
                "full_java_ready=false setup_server_started=false"
            )
            return
        if mutate_server_properties_after_full_java_spawn:
            try:
                os.kill(int(java_pid), signal.SIGSTOP)
            except ProcessLookupError as error:
                raise RuntimeError(
                    f"FullJava exited before the startup property race could be injected: pid={java_pid}"
                ) from error
            try:
                wait_for_stopped_process(int(java_pid))
                changed_server_properties = game_directory / "server.properties"
                original_server_properties = append_server_properties_comment(
                    changed_server_properties
                )
            finally:
                try:
                    os.kill(int(java_pid), signal.SIGCONT)
                except ProcessLookupError:
                    pass
            exit_code = wait_for_exit(
                process, 180, "FullJava loaded-properties race rejection"
            )
            reader.join(timeout=5)
            full_java_output = "".join(all_lines[full_java_output_offset:])
            settings_mismatch_reasons = (
                "RS_FABRIC_PHASE8_SERVER_PROPERTIES_REJECTED reason=server.properties input bytes differ from the pinned startup snapshot",
                "FullJava loaded server.properties differs from the settings loaded by Hybrid",
                "RS_FABRIC_PHASE8_SERVER_PROPERTIES_REJECTED reason=server.properties differs from the settings loaded by Minecraft",
            )
            if exit_code == 0 or not any(reason in full_java_output for reason in settings_mismatch_reasons):
                raise RuntimeError(
                    "FullJava accepted or failed for the wrong reason after server.properties "
                    f"changed immediately after child spawn: exit={exit_code} "
                    f"output={full_java_output}"
                )
            if "RS_FABRIC_FULL_JAVA_SERVER_READY" in full_java_output or "PHASE8_PROMOTION_OK" in full_java_output:
                raise RuntimeError(
                    "FullJava became ready after loading settings that differed from Hybrid"
                )
            if "Starting Minecraft server on" in full_java_output or 'Preparing level "' in full_java_output:
                raise RuntimeError(
                    "FullJava entered setupServer and began port/world startup before rejecting "
                    "the mismatched constructor settings"
                )
            private_readiness.assert_absent_after_exit(
                process, 5, "loaded-properties-race promotion supervisor"
            )
            print(
                "PHASE8_F_FULL_JAVA_LOADED_PROPERTIES_RACE_FAILS_CLOSED_OK "
                "full_java_ready=false comment_only_properties_changed_after_spawn=true"
            )
            return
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

        full_java_ready = private_readiness.wait(
            process,
            900,
            "FullJava after both saved world state and player reconnection",
        )
        private_readiness.assert_not_in_process(int(java_pid))
        if not any(
            "RS_FABRIC_FULL_JAVA_SERVER_READY" in line
            and "[Server thread/INFO]" not in line
            for line in all_lines
        ) or not any("Done (0.002s)! For help" in line for line in all_lines):
            raise RuntimeError(
                "the Noop Mod did not emit both forged public readiness and arbitrary Done markers"
            )
        full_java_temp_directory = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_TEMP_DIRECTORY_VALID role=full_java" in line,
            30,
            "FullJava Java/native temporary directory selection",
        )
        if "path=" not in full_java_temp_directory or "path=/tmp" in full_java_temp_directory:
            raise RuntimeError(
                f"FullJava did not use its resolved persistent temporary directory: {full_java_temp_directory}"
            )
        local_ref_fixture = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_FULL_JAVA_LOCAL_REF_FIXTURE_PASSED" in line,
            30,
            "FullJava LocalBooleanRef generation without a Rust dispatch",
        )
        if "rust_dispatch=absent result=false" not in local_ref_fixture:
            raise RuntimeError(
                f"FullJava LocalBooleanRef fixture unexpectedly depended on a Rust dispatch: {local_ref_fixture}"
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
        private_readiness.close()
        if changed_mod_jar is not None and original_mod_jar is not None:
            restore_mod_jar(changed_mod_jar, original_mod_jar)
        if changed_jdk_native_input is not None and original_jdk_native_input is not None:
            restore_runtime_file(changed_jdk_native_input, original_jdk_native_input)
        if changed_server_properties is not None and original_server_properties is not None:
            restore_runtime_file(changed_server_properties, original_server_properties)
        if created_runtime_input is not None:
            created_runtime_input.unlink(missing_ok=True)
            created_runtime_input.parent.rmdir()
        if read_gate_directory is not None:
            for path in read_gate_directory.iterdir():
                path.unlink(missing_ok=True)
            read_gate_directory.rmdir()


def run_missing_modpack_fingerprint_rejection(
    binary, config, game_directory, java_port, rust_port, environment
):
    (game_directory / "mods" / "rs-fabric-noop-mod.jar").unlink()
    process, reader, _, all_lines, _, _, private_readiness = start_supervisor(
        binary, config, game_directory, java_port, rust_port, environment
    )
    try:
        exit_code = wait_for_exit(process, 60, "missing Modpack fingerprint rejection")
        reader.join(timeout=5)
        output = "".join(all_lines)
        if exit_code == 0 or "requires the exact rs-fabric-noop-mod.jar fixture" not in output:
            raise RuntimeError(
                f"missing required Modpack fingerprint did not fail closed: exit={exit_code} output={output}"
            )
        if "RS_FABRIC_PHASE8_PROMOTION_AUTHORITY_HELD" in output or "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_STARTED" in output:
            raise RuntimeError("the missing-fingerprint launch claimed the world or started a worker")
        if (game_directory / "phase8 custom-world-雪").exists():
            raise RuntimeError("the missing-fingerprint launch created a world before rejecting the profile")
        private_readiness.assert_absent_after_exit(
            process, 5, "missing-modpack-fingerprint promotion supervisor"
        )
        print("PHASE8_F_MISSING_MODPACK_FINGERPRINT_FAILS_CLOSED_OK world_claimed=false")
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=10)
        reader.join(timeout=5)
        if process.stdin is not None:
            process.stdin.close()
        private_readiness.close()


def run_missing_server_properties_rejection(
    binary, config, game_directory, java_port, rust_port, environment
):
    properties = game_directory / "server.properties"
    original = properties.read_bytes()
    original_mode = properties.stat().st_mode & 0o777
    properties.unlink()
    process, reader, _, all_lines, _, _, private_readiness = start_supervisor(
        binary, config, game_directory, java_port, rust_port, environment
    )
    try:
        exit_code = wait_for_exit(process, 60, "missing server.properties snapshot rejection")
        reader.join(timeout=5)
        output = "".join(all_lines)
        if (
            exit_code == 0
            or "Phase 8 promotion requires a present server.properties startup snapshot" not in output
        ):
            raise RuntimeError(
                "promotion did not reject an absent initial server.properties snapshot before startup: "
                f"exit={exit_code} output={output}"
            )
        if (
            "RS_FABRIC_PHASE8_PROMOTION_AUTHORITY_HELD" in output
            or "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_STARTED" in output
            or (game_directory / "phase8 custom-world-雪").exists()
        ):
            raise RuntimeError("a missing server.properties snapshot caused a world or worker side effect")
        private_readiness.assert_absent_after_exit(
            process, 5, "missing-server-properties promotion supervisor"
        )
        print("PHASE8_F_MISSING_SERVER_PROPERTIES_FAILS_CLOSED_OK world_claimed=false worker_started=false")
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=10)
        reader.join(timeout=5)
        if process.stdin is not None:
            process.stdin.close()
        private_readiness.close()
        properties.write_bytes(original)
        os.chmod(properties, original_mode)


def run_pre_ready_server_properties_injection_rejection(
    binary, config, game_directory, java_port, rust_port, environment
):
    process, reader, lines, all_lines, _, _, private_readiness = start_supervisor(
        binary, config, game_directory, java_port, rust_port, environment
    )
    changed_server_properties = None
    original_server_properties = None
    worker_pid = None
    try:
        wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PROMOTION_AUTHORITY_HELD" in line,
            60,
            "the world's exclusive authority lease for the pre-ready config mutation",
        )
        worker_line = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_STARTED" in line,
            30,
            "the Hybrid worker for the pre-ready config mutation",
        )
        worker_pid = int(parse_field(worker_line, "pid"))
        wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "[Server thread/INFO] (Minecraft) Preparing level \"" in line,
            900,
            "Minecraft loading its world after its server.properties handler was constructed",
        )
        changed_server_properties = game_directory / "server.properties"
        original_server_properties = change_command_blocks_property(changed_server_properties)

        failure = wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_SERVER_PROPERTIES_REJECTED reason=" in line
            and "server.properties differs from the settings loaded by Minecraft" in line,
            180,
            "the authenticated loaded-properties comparison rejecting a pre-ready nondefault setting",
        )
        exit_code = wait_for_exit(process, 60, "pre-ready server.properties rejection")
        reader.join(timeout=5)
        output = "".join(all_lines)
        if exit_code == 0:
            raise RuntimeError(f"a nondefault property added after Minecraft loaded was accepted: {failure}")
        if "RS_FABRIC_PHASE8_PROMOTION_HYBRID_READY" in output:
            raise RuntimeError("Hybrid reached promotion readiness after the loaded properties changed")
        if "RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA_STARTING" in output or "RS_FABRIC_FULL_JAVA_LAUNCH_STARTED" in output:
            raise RuntimeError("FullJava started after the loaded server.properties comparison failed")
        try:
            os.kill(worker_pid, 0)
        except ProcessLookupError:
            pass
        else:
            raise RuntimeError(f"the rejected Hybrid worker was not reaped: pid={worker_pid}")
        private_readiness.assert_absent_after_exit(
            process, 5, "pre-ready-properties-race promotion supervisor"
        )
        print("PHASE8_F_PRE_READY_SERVER_PROPERTIES_CHANGE_FAILS_CLOSED_OK full_java_restarted=false worker_reaped=true")
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=10)
        reader.join(timeout=5)
        if process.stdin is not None:
            process.stdin.close()
        private_readiness.close()
        if changed_server_properties is not None and original_server_properties is not None:
            restore_runtime_file(changed_server_properties, original_server_properties)


def run_pre_load_server_properties_injection_rejection(
    binary, config, game_directory, java_port, rust_port, environment
):
    read_gate_directory = game_directory / ".phase8-hybrid-properties-read-gate"
    read_gate_directory.mkdir()
    gated_environment = environment.copy()
    gated_environment["RS_FABRIC_PHASE8_SERVER_PROPERTIES_READ_GATE_DIR"] = str(
        read_gate_directory.resolve()
    )
    gated_environment["RS_FABRIC_PHASE8_SERVER_PROPERTIES_READ_GATE_ROLE"] = "hybrid"
    gated_environment["RS_FABRIC_PHASE8_SERVER_PROPERTIES_READ_GATE_PHASE"] = "before-snapshot"
    process, reader, lines, all_lines, _, _, private_readiness = start_supervisor(
        binary, config, game_directory, java_port, rust_port, gated_environment
    )
    changed_server_properties = None
    original_server_properties = None
    try:
        wait_for_log(
            process,
            reader,
            lines,
            all_lines,
            lambda line: "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_STARTED" in line,
            30,
            "the Hybrid worker before its exact server.properties input snapshot",
        )
        wait_for_gate_marker(
            process,
            read_gate_directory / "input-snapshot-ready",
            120,
            "Hybrid server.properties pre-snapshot gate",
        )
        changed_server_properties = game_directory / "server.properties"
        original_server_properties = change_command_blocks_property(changed_server_properties)
        (read_gate_directory / "input-snapshot-release").write_text("release\n", encoding="ascii")
        exit_code = wait_for_exit(process, 120, "Hybrid pre-load properties injection rejection")
        reader.join(timeout=5)
        output = "".join(all_lines)
        expected_reason = (
            "RS_FABRIC_PHASE8_SERVER_PROPERTIES_REJECTED reason="
            "server.properties input bytes differ from the pinned startup snapshot"
        )
        if exit_code == 0 or expected_reason not in output:
            raise RuntimeError(
                "Hybrid accepted a new server.properties setting injected after the startup "
                f"fingerprint but before Minecraft loaded it: exit={exit_code} output={output}"
            )
        if (
            "RS_FABRIC_PHASE8_PROMOTION_HYBRID_READY" in output
            or "Starting Minecraft server on" in output
            or 'Preparing level "' in output
            or "RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA_STARTING" in output
        ):
            raise RuntimeError("Hybrid or FullJava started after the pre-load properties injection")
        private_readiness.assert_absent_after_exit(
            process, 5, "pre-load-properties-race promotion supervisor"
        )
        print(
            "PHASE8_F_PRE_LOAD_SERVER_PROPERTIES_INJECTION_FAILS_CLOSED_OK "
            "hybrid_ready=false full_java_started=false"
        )
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=10)
        reader.join(timeout=5)
        if process.stdin is not None:
            process.stdin.close()
        private_readiness.close()
        if changed_server_properties is not None and original_server_properties is not None:
            restore_runtime_file(changed_server_properties, original_server_properties)
        for path in read_gate_directory.iterdir():
            path.unlink(missing_ok=True)
        read_gate_directory.rmdir()


def run_save_rejection(binary, config, game_directory, java_port, rust_port, environment):
    process, reader, lines, all_lines, child_environment, gate, private_readiness = start_supervisor(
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
        private_readiness.assert_absent_after_exit(
            process, 5, "save-proof-rejection promotion supervisor"
        )
        print("PHASE8_F_SAVE_PROOF_REJECTION_FAILS_CLOSED_OK full_java_restarted=false")
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=10)
        reader.join(timeout=5)
        if process.stdin is not None:
            process.stdin.close()
        private_readiness.close()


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

    selected_scenarios = {
        item.strip()
        for item in initial_environment.get("RS_FABRIC_PHASE8_SMOKE_SCENARIOS", "").split(",")
        if item.strip()
    }
    if selected_scenarios:
        supported_scenarios = {
            "promotion",
            "config-input-change",
            "server-properties-input-change",
            "server-properties-missing",
            "server-properties-pre-ready-injection",
            "server-properties-pre-load-injection",
            "server-properties-hybrid-post-read-race",
            "server-properties-full-java-load-race",
            "server-properties-full-java-post-read-race",
        }
        unknown_scenarios = selected_scenarios - supported_scenarios
        if unknown_scenarios:
            raise ValueError(
                "unsupported targeted Phase 8 smoke scenario(s): "
                + ", ".join(sorted(unknown_scenarios))
            )
        if "promotion" in selected_scenarios:
            selected_run = scenario_root / f"promotion-targeted-{run_id}"
            selected_java_port = HELPER.free_port()
            selected_rust_port = HELPER.free_port()
            while selected_rust_port == selected_java_port:
                selected_rust_port = HELPER.free_port()
            HELPER.prepare_scenario(selected_run, mod_jar, selected_java_port)
            run_successful_promotion(
                binary,
                launch_config,
                selected_run,
                selected_java_port,
                selected_rust_port,
                environment,
            )
        if "config-input-change" in selected_scenarios:
            selected_run = scenario_root / f"config-input-change-targeted-{run_id}"
            selected_java_port = HELPER.free_port()
            selected_rust_port = HELPER.free_port()
            while selected_rust_port == selected_java_port:
                selected_rust_port = HELPER.free_port()
            HELPER.prepare_scenario(selected_run, mod_jar, selected_java_port)
            run_successful_promotion(
                binary,
                launch_config,
                selected_run,
                selected_java_port,
                selected_rust_port,
                environment,
                reject_runtime_input_change=True,
                runtime_input_to_create=selected_run / "config" / "phase8-smoke.json",
            )
        if "server-properties-input-change" in selected_scenarios:
            selected_run = scenario_root / f"server-properties-input-change-targeted-{run_id}"
            selected_java_port = HELPER.free_port()
            selected_rust_port = HELPER.free_port()
            while selected_rust_port == selected_java_port:
                selected_rust_port = HELPER.free_port()
            HELPER.prepare_scenario(selected_run, mod_jar, selected_java_port)
            run_successful_promotion(
                binary,
                launch_config,
                selected_run,
                selected_java_port,
                selected_rust_port,
                environment,
                reject_runtime_input_change=True,
                server_properties_to_mutate=selected_run / "server.properties",
            )
        if "server-properties-missing" in selected_scenarios:
            selected_run = scenario_root / f"server-properties-missing-targeted-{run_id}"
            selected_java_port = HELPER.free_port()
            selected_rust_port = HELPER.free_port()
            while selected_rust_port == selected_java_port:
                selected_rust_port = HELPER.free_port()
            HELPER.prepare_scenario(selected_run, mod_jar, selected_java_port)
            run_missing_server_properties_rejection(
                binary,
                launch_config,
                selected_run,
                selected_java_port,
                selected_rust_port,
                environment,
            )
        if "server-properties-pre-ready-injection" in selected_scenarios:
            selected_run = scenario_root / f"server-properties-pre-ready-injection-targeted-{run_id}"
            selected_java_port = HELPER.free_port()
            selected_rust_port = HELPER.free_port()
            while selected_rust_port == selected_java_port:
                selected_rust_port = HELPER.free_port()
            HELPER.prepare_scenario(selected_run, mod_jar, selected_java_port)
            run_pre_ready_server_properties_injection_rejection(
                binary,
                launch_config,
                selected_run,
                selected_java_port,
                selected_rust_port,
                environment,
            )
        if "server-properties-pre-load-injection" in selected_scenarios:
            selected_run = scenario_root / f"server-properties-pre-load-injection-targeted-{run_id}"
            selected_java_port = HELPER.free_port()
            selected_rust_port = HELPER.free_port()
            while selected_rust_port == selected_java_port:
                selected_rust_port = HELPER.free_port()
            HELPER.prepare_scenario(selected_run, mod_jar, selected_java_port)
            run_pre_load_server_properties_injection_rejection(
                binary,
                launch_config,
                selected_run,
                selected_java_port,
                selected_rust_port,
                environment,
            )
        if "server-properties-hybrid-post-read-race" in selected_scenarios:
            selected_run = scenario_root / f"server-properties-hybrid-post-read-race-targeted-{run_id}"
            selected_java_port = HELPER.free_port()
            selected_rust_port = HELPER.free_port()
            while selected_rust_port == selected_java_port:
                selected_rust_port = HELPER.free_port()
            HELPER.prepare_scenario(selected_run, mod_jar, selected_java_port)
            run_successful_promotion(
                binary,
                launch_config,
                selected_run,
                selected_java_port,
                selected_rust_port,
                environment,
                mutate_server_properties_after_hybrid_input_read=True,
            )
        if "server-properties-full-java-load-race" in selected_scenarios:
            selected_run = scenario_root / f"server-properties-full-java-load-race-targeted-{run_id}"
            selected_java_port = HELPER.free_port()
            selected_rust_port = HELPER.free_port()
            while selected_rust_port == selected_java_port:
                selected_rust_port = HELPER.free_port()
            HELPER.prepare_scenario(selected_run, mod_jar, selected_java_port)
            run_successful_promotion(
                binary,
                launch_config,
                selected_run,
                selected_java_port,
                selected_rust_port,
                environment,
                mutate_server_properties_after_full_java_spawn=True,
            )
        if "server-properties-full-java-post-read-race" in selected_scenarios:
            selected_run = scenario_root / f"server-properties-full-java-post-read-race-targeted-{run_id}"
            selected_java_port = HELPER.free_port()
            selected_rust_port = HELPER.free_port()
            while selected_rust_port == selected_java_port:
                selected_rust_port = HELPER.free_port()
            HELPER.prepare_scenario(selected_run, mod_jar, selected_java_port)
            run_successful_promotion(
                binary,
                launch_config,
                selected_run,
                selected_java_port,
                selected_rust_port,
                environment,
                mutate_server_properties_after_full_java_input_read=True,
            )
        return

    successful_run = scenario_root / f"promotion-{run_id}"
    java_port = HELPER.free_port()
    rust_port = HELPER.free_port()
    while rust_port == java_port:
        rust_port = HELPER.free_port()
    HELPER.prepare_scenario(successful_run, mod_jar, java_port)
    run_successful_promotion(
        binary, launch_config, successful_run, java_port, rust_port, environment
    )

    hybrid_post_read_run = scenario_root / f"hybrid-properties-post-read-race-{uuid.uuid4().hex}"
    hybrid_post_read_java_port = HELPER.free_port()
    hybrid_post_read_rust_port = HELPER.free_port()
    while hybrid_post_read_rust_port == hybrid_post_read_java_port:
        hybrid_post_read_rust_port = HELPER.free_port()
    HELPER.prepare_scenario(hybrid_post_read_run, mod_jar, hybrid_post_read_java_port)
    run_successful_promotion(
        binary,
        launch_config,
        hybrid_post_read_run,
        hybrid_post_read_java_port,
        hybrid_post_read_rust_port,
        environment,
        mutate_server_properties_after_hybrid_input_read=True,
    )

    changed_inputs_run = scenario_root / f"runtime-input-change-{uuid.uuid4()}"
    changed_java_port = HELPER.free_port()
    changed_rust_port = HELPER.free_port()
    while changed_rust_port == changed_java_port:
        changed_rust_port = HELPER.free_port()
    HELPER.prepare_scenario(changed_inputs_run, mod_jar, changed_java_port)
    run_successful_promotion(
        binary,
        launch_config,
        changed_inputs_run,
        changed_java_port,
        changed_rust_port,
        environment,
        reject_runtime_input_change=True,
    )

    jdk_native_input_run = scenario_root / f"jdk-native-input-change-{uuid.uuid4()}"
    jdk_java_port = HELPER.free_port()
    jdk_rust_port = HELPER.free_port()
    while jdk_rust_port == jdk_java_port:
        jdk_rust_port = HELPER.free_port()
    HELPER.prepare_scenario(jdk_native_input_run, mod_jar, jdk_java_port)
    jdk_native_input = jdk17 / "lib" / "libnio.so"
    if not jdk_native_input.is_file():
        raise FileNotFoundError(f"the pinned Java 17 runtime is missing its NIO library: {jdk_native_input}")
    run_successful_promotion(
        binary,
        launch_config,
        jdk_native_input_run,
        jdk_java_port,
        jdk_rust_port,
        environment,
        reject_runtime_input_change=True,
        jdk_native_input_to_mutate=jdk_native_input,
    )

    config_input_run = scenario_root / f"config-input-change-{uuid.uuid4().hex}"
    config_java_port = HELPER.free_port()
    config_rust_port = HELPER.free_port()
    while config_rust_port == config_java_port:
        config_rust_port = HELPER.free_port()
    HELPER.prepare_scenario(config_input_run, mod_jar, config_java_port)
    run_successful_promotion(
        binary,
        launch_config,
        config_input_run,
        config_java_port,
        config_rust_port,
        environment,
        reject_runtime_input_change=True,
        runtime_input_to_create=config_input_run / "config" / "phase8-smoke.json",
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

    missing_fingerprint_run = scenario_root / f"missing-fingerprint-{uuid.uuid4().hex}"
    missing_java_port = HELPER.free_port()
    missing_rust_port = HELPER.free_port()
    while missing_rust_port == missing_java_port:
        missing_rust_port = HELPER.free_port()
    HELPER.prepare_scenario(missing_fingerprint_run, mod_jar, missing_java_port)
    run_missing_modpack_fingerprint_rejection(
        binary,
        launch_config,
        missing_fingerprint_run,
        missing_java_port,
        missing_rust_port,
        environment,
    )

    missing_server_properties_run = scenario_root / f"missing-server-properties-{uuid.uuid4().hex}"
    missing_properties_java_port = HELPER.free_port()
    missing_properties_rust_port = HELPER.free_port()
    while missing_properties_rust_port == missing_properties_java_port:
        missing_properties_rust_port = HELPER.free_port()
    HELPER.prepare_scenario(missing_server_properties_run, mod_jar, missing_properties_java_port)
    run_missing_server_properties_rejection(
        binary,
        launch_config,
        missing_server_properties_run,
        missing_properties_java_port,
        missing_properties_rust_port,
        environment,
    )


if __name__ == "__main__":
    run_smoke()

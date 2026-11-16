#!/usr/bin/env python3
"""Headless real-Fabric check for the End callback and its durable restart readback."""

import argparse
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import time
import uuid
import zlib

from m3_smoke_process import process_group_is_alive, terminate_and_reap


ROOT = Path(__file__).resolve().parents[1]
FRONTEND = ROOT / "fabric-frontend"
CACHE_DEFAULT = ROOT.parent / "rs-fabric-cache" / "goal-m3-travel-fabric-callback"
FIXTURE_MARKER = ".rs-fabric-m3-installed-fixture"
FIXTURE_MARKER_TEXT = "created by scripts/m3-installed-player-session-smoke.py\n"
POSITION = (100, 200, 0)
GOLD_STATE_ID = 2091  # Minecraft 1.20.1 Protocol 763 registry.
WORLD_READY = "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY "
TRANSPORT_READY = "RS_FABRIC_M3_RUST_TRANSPORT_READY "
TRAVEL_COMPLETE = "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_COMPLETE "
ACTION_PREPARED = "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PREPARED "
RECEIPT = "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT "
RECEIPT_SCOPE = "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT_SCOPE "
MAX_PLAYER_NBT_BYTES = 16 * 1024 * 1024
MAX_NBT_TAGS = 500_000
MAX_NBT_DEPTH = 128


def reserve_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def read_log(path):
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except FileNotFoundError:
        return ""


def wait_for_log(path, process, required, timeout, label):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        output = read_log(path)
        if all(marker in output for marker in required):
            return output
        if process.poll() is not None:
            raise RuntimeError(f"{label} exited {process.returncode} before readiness; log={path}\n{output[-5000:]}")
        time.sleep(0.1)
    raise TimeoutError(f"{label} did not reach readiness in {timeout}s; log={path}\n{read_log(path)[-5000:]}")


def wait_for_file(path, process, timeout, label):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if path.is_file():
            return
        if process.poll() is not None:
            raise RuntimeError(f"{label} exited {process.returncode} before creating {path}")
        time.sleep(0.05)
    raise TimeoutError(f"{label} did not create {path} in {timeout}s")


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
        raise RuntimeError(f"command exited {result.returncode}: {command[0]}\n{read_log(log_path)[-5000:]}")


def copy_fixture(source, destination, frontend_jar, java_port, run_id):
    required = (
        "fabric-server-launch.jar",
        "fabric-server-launcher.properties",
        "server.jar",
        "libraries",
        "mods",
        "eula.txt",
    )
    missing = [name for name in required if not (source / name).exists()]
    if missing:
        raise ValueError(f"installed Fabric source is missing: {missing}")
    destination.mkdir(parents=True)
    (destination / FIXTURE_MARKER).write_text(FIXTURE_MARKER_TEXT, encoding="ascii")
    for name in required:
        origin, target = source / name, destination / name
        if origin.is_dir():
            shutil.copytree(origin, target)
        else:
            shutil.copy2(origin, target)
    mods = destination / "mods"
    for old_jar in mods.glob("rs-fabric-frontend-*.jar"):
        old_jar.unlink()
    shutil.copy2(frontend_jar, mods / frontend_jar.name)
    (destination / "server.properties").write_text(
        "\n".join(
            (
                f"level-name=rs-fabric-m3-travel-{run_id}",
                "server-ip=127.0.0.1",
                f"server-port={java_port}",
                "online-mode=false",
                "motd=RS-Fabric headless End callback durability check",
                "enable-rcon=false",
                "enable-query=false",
                "view-distance=3",
                "simulation-distance=3",
            )
        )
        + "\n",
        encoding="ascii",
    )
    (destination / "logs").mkdir(exist_ok=True)


def cleanup_fixture(fixture):
    marker = fixture / FIXTURE_MARKER
    if (
        fixture.is_dir()
        and not fixture.is_symlink()
        and marker.is_file()
        and not marker.is_symlink()
        and marker.read_text(encoding="ascii") == FIXTURE_MARKER_TEXT
    ):
        shutil.rmtree(fixture)


def terminate_runtime(process):
    if process is None:
        return
    group_alive = lambda: process_group_is_alive(process.pid)
    terminate = lambda: os.killpg(process.pid, 15)
    kill = lambda: os.killpg(process.pid, 9)
    if not terminate_and_reap(process, 5, terminate, kill, group_alive):
        raise TimeoutError(f"runtime process group {process.pid} remained alive")


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def clean_source_identity():
    def git(*arguments):
        return subprocess.run(
            ["git", *arguments],
            cwd=ROOT,
            check=True,
            capture_output=True,
            text=True,
        ).stdout.strip()

    dirty = git("status", "--porcelain", "--untracked-files=all")
    if dirty:
        raise RuntimeError("the live M3 proof requires a clean source worktree")
    return {
        "sourceRevision": git("rev-parse", "HEAD"),
        "sourceTree": git("rev-parse", "HEAD^{tree}"),
        "workingTreeClean": True,
    }


def one_line(log, marker, description):
    matches = [line for line in log.splitlines() if line.startswith(marker)]
    if len(matches) != 1:
        raise RuntimeError(f"expected one {description}, got {len(matches)}")
    return matches[0]


def marker_fields(log, marker, description, repeated_fields=()):
    fields = {}
    for token in one_line(log, marker, description).split()[1:]:
        key, separator, value = token.partition("=")
        if not separator:
            raise RuntimeError(f"malformed or duplicate {description} field: {token}")
        if key in fields:
            if key not in repeated_fields:
                raise RuntimeError(f"malformed or duplicate {description} field: {token}")
            if not isinstance(fields[key], list):
                fields[key] = [fields[key]]
            fields[key].append(value)
        else:
            fields[key] = value
    return fields


def action_report(path):
    report = json.loads(path.read_text(encoding="utf-8"))
    if report.get("status", {}).get("version", {}).get("protocol") != 763:
        raise RuntimeError("action client did not use Minecraft 1.20.1 Protocol 763")
    login = report.get("login", {})
    if login.get("respawnDimensions") != ["minecraft:the_nether", "minecraft:the_end"]:
        raise RuntimeError(f"client did not traverse Nether then End: {login.get('respawnDimensions')}")
    actions = login.get("playerActions")
    if not isinstance(actions, list) or len(actions) != 1:
        raise RuntimeError("client report must contain exactly one End block action")
    action = actions[0]
    if (
        action.get("position") != list(POSITION)
        or action.get("initialBlockId") != "minecraft:glass"
        or action.get("finalStateId") != GOLD_STATE_ID
        or action.get("expectedFinalStateId") != GOLD_STATE_ID
    ):
        raise RuntimeError(f"client did not observe the End Glass-to-Gold callback: {action}")
    return report


def verify_action_runtime(log):
    travel = one_line(log, TRAVEL_COMPLETE, "Overworld-to-Nether-to-End completion")
    if not all(value in travel for value in (
        "dimensions=minecraft:overworld,minecraft:the_nether,minecraft:the_end",
        "same_player_object=true",
        "same_network_handler=true",
        "same_rust_generation=true",
    )):
        raise RuntimeError(f"dimension travel did not retain the same player session: {travel}")
    callback = marker_fields(
        log,
        "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED ",
        "Fabric callback write authorization",
        repeated_fields=("state_id",),
    )
    expected_callback = {
        "dimension": "minecraft:the_end",
        "position": "100,200,0",
        "callback": "rsfabric:player-block-break-after",
        "after": "minecraft:gold_block",
        "state_id": ["0", str(GOLD_STATE_ID)],
    }
    if any(callback.get(key) != value for key, value in expected_callback.items()):
        raise RuntimeError(f"Fabric callback did not produce End Gold: {callback}")
    receipt_scope = marker_fields(log, RECEIPT_SCOPE, "durable receipt scope")
    expected_scope = {
        "receipt_scope": "exact_participant_artifacts",
        "completion_scope": "dimension_storage_io_barrier",
        "whole_world_flush_required": "false",
        "global_flush": "false",
        "dimension_storage_io_barrier_completed": "true",
    }
    if any(receipt_scope.get(key) != value for key, value in expected_scope.items()):
        raise RuntimeError(f"End receipt did not complete its exact durability scope: {receipt_scope}")
    receipt = marker_fields(log, RECEIPT, "durable End Gold receipt")
    expected_receipt = {
        "dimension": "minecraft:the_end",
        "position": "100,200,0",
        "after": "minecraft:gold_block",
        "after_state_id": str(GOLD_STATE_ID),
        "global_flush": "false",
        "dimension_storage_io_barrier_completed": "true",
        "exact_marker_chunk_forced": "true",
        "participant_readback": "true",
        "participant_wal_cleared": "true",
        "participant_file_force": "true",
        "participant_directory_force": "true",
        "region_file_force": "true",
        "region_directory_force": "true",
        "receipt_participant_file_force": "true",
        "receipt_participant_directory_force": "true",
        "receipt_region_file_force": "true",
        "receipt_region_directory_force": "true",
        "chunk_clean_at_region_save": "true",
        "durable": "true",
    }
    if any(receipt.get(key) != value for key, value in expected_receipt.items()):
        raise RuntimeError(f"End Gold receipt lacks exact durable readback/force evidence: {receipt}")
    if (
        receipt_scope.get("sequence") != receipt.get("sequence")
        or receipt_scope.get("revision") != receipt.get("revision")
    ):
        raise RuntimeError(
            f"durable receipt scope does not match the committed receipt: scope={receipt_scope}, receipt={receipt}"
        )
    if (
        not callback.get("sequence", "").isdecimal()
        or callback.get("sequence") != receipt.get("sequence")
        or callback.get("world_id") != receipt.get("world_id")
        or receipt.get("revision") != "1"
    ):
        raise RuntimeError(f"durable receipt does not bind to the exact callback action: callback={callback}, receipt={receipt}")
    world_fields = marker_fields(log, WORLD_READY, "action world identity")
    if receipt.get("world_id") != world_fields.get("world_id"):
        raise RuntimeError(f"durable receipt does not bind to the action world: {receipt}, {world_fields}")
    player_uuid = next(part.split("=", 1)[1] for part in travel.split() if part.startswith("player_uuid="))
    return world_fields["world_id"], world_fields["level"], player_uuid


def playerdata_dimension(path):
    if path.is_symlink() or not path.is_file() or path.stat().st_size > MAX_PLAYER_NBT_BYTES:
        raise RuntimeError(f"saved playerdata is not a bounded regular file: {path}")
    try:
        with gzip.open(path, "rb") as compressed:
            contents = compressed.read(MAX_PLAYER_NBT_BYTES + 1)
    except (EOFError, OSError, zlib.error) as error:
        raise RuntimeError(f"saved playerdata is not a complete gzip NBT file: {error}") from error
    if len(contents) > MAX_PLAYER_NBT_BYTES:
        raise RuntimeError("saved playerdata exceeds the 16 MiB NBT bound")
    stream = io.BytesIO(contents)
    tags_seen = 0

    def take(length):
        if length < 0 or stream.tell() + length > len(contents):
            raise RuntimeError("saved playerdata contains a truncated NBT payload")
        return stream.read(length)

    def byte():
        return take(1)[0]

    def string():
        return take(int.from_bytes(take(2), "big"))

    def count():
        value = int.from_bytes(take(4), "big", signed=True)
        if value < 0 or value > MAX_NBT_TAGS:
            raise RuntimeError("saved playerdata contains an invalid NBT collection length")
        return value

    def visit(depth):
        nonlocal tags_seen
        tags_seen += 1
        if tags_seen > MAX_NBT_TAGS or depth > MAX_NBT_DEPTH:
            raise RuntimeError("saved playerdata exceeds the NBT tag or nesting bound")

    def skip_payload(tag_type, depth):
        if tag_type == 1:
            take(1)
        elif tag_type == 2:
            take(2)
        elif tag_type in (3, 5):
            take(4)
        elif tag_type in (4, 6):
            take(8)
        elif tag_type == 7:
            take(count())
        elif tag_type == 8:
            string()
        elif tag_type == 9:
            element_type = byte()
            element_count = count()
            if element_type > 12 or (element_count and element_type == 0):
                raise RuntimeError("saved playerdata contains an invalid NBT list")
            if element_count > MAX_NBT_TAGS - tags_seen:
                raise RuntimeError("saved playerdata exceeds the NBT list bound")
            for _ in range(element_count):
                visit(depth + 1)
                skip_payload(element_type, depth + 1)
        elif tag_type == 10:
            while True:
                child_type = byte()
                if child_type == 0:
                    break
                if child_type > 12:
                    raise RuntimeError("saved playerdata contains an invalid NBT tag type")
                string()
                visit(depth + 1)
                skip_payload(child_type, depth + 1)
        elif tag_type in (11, 12):
            take(count() * (4 if tag_type == 11 else 8))
        else:
            raise RuntimeError(f"saved playerdata contains unsupported NBT tag type {tag_type}")

    if byte() != 10:
        raise RuntimeError("saved playerdata does not start with an NBT compound")
    visit(0)
    if string() != b"":
        raise RuntimeError("saved playerdata root NBT name is not empty")
    dimension = None
    while True:
        tag_type = byte()
        if tag_type == 0:
            break
        if tag_type > 12:
            raise RuntimeError("saved playerdata contains an invalid root NBT tag type")
        name = string()
        visit(1)
        if name == b"Dimension":
            if tag_type != 8 or dimension is not None:
                raise RuntimeError("saved playerdata has a malformed or duplicate Dimension tag")
            try:
                dimension = string().decode("utf-8", errors="strict")
            except UnicodeDecodeError as error:
                raise RuntimeError("saved playerdata Dimension is not valid UTF-8") from error
        else:
            skip_payload(tag_type, 1)
    if stream.tell() != len(contents):
        raise RuntimeError("saved playerdata has trailing bytes after its root NBT compound")
    if dimension is None:
        raise RuntimeError("saved playerdata does not contain a Dimension string")
    return dimension


def verify_reload(server_log_path, client_report_path, world_id, world_name, player_uuid, fixture):
    server_log = read_log(server_log_path)
    if (
        "Starting minecraft server version 1.20.1" not in server_log
        or "Loading Minecraft 1.20.1 with Fabric Loader" not in server_log
        or f"Preparing level \"{world_name}\"" not in server_log
        or "Done (" not in server_log
        or "ThreadedAnvilChunkStorage: All dimensions are saved" not in server_log
    ):
        raise RuntimeError("the restarted Fabric server did not load and cleanly save the same world")
    identity_path = fixture / world_name / ".rs-fabric-world-identity.json"
    identity = json.loads(identity_path.read_text(encoding="utf-8"))
    if str(identity.get("world_id", "")).lower() != world_id.lower():
        raise RuntimeError("the restarted server fixture does not contain the original world identity")
    playerdata_path = fixture / world_name / "playerdata" / f"{player_uuid}.dat"
    if not playerdata_path.is_file():
        raise RuntimeError("the same offline player's saved End session is missing after action shutdown")
    dimension = playerdata_dimension(playerdata_path)
    if dimension != "minecraft:the_end":
        raise RuntimeError(f"the reconnected player is not saved in the End: {dimension}")
    report = json.loads(client_report_path.read_text(encoding="utf-8"))
    if report.get("status", {}).get("version", {}).get("protocol") != 763:
        raise RuntimeError("restart client did not use Minecraft 1.20.1 Protocol 763")
    states = report.get("login", {}).get("chunkBlockStates")
    observed = [
        row for row in states or []
        if isinstance(row, dict) and row.get("position") == list(POSITION)
    ]
    if not observed or any(row.get("stateId") != GOLD_STATE_ID for row in observed):
        raise RuntimeError(f"reconnected Protocol 763 client did not receive End Gold in Chunk Data: {observed}")
    return dimension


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
        raise SystemExit("the headless installed Fabric check requires Linux")
    source_identity = clean_source_identity()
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
    gradle_home = cache / "gradle-home"
    cargo_target = cache / "cargo-target"
    runtime = cargo_target / "debug" / "rs-fabric-runtime"
    frontend_jar = FRONTEND / "build" / "libs" / "rs-fabric-frontend-0.1.0.jar"
    jdk17 = args.jdk17_home.resolve(strict=True)
    gradle_jdk = args.gradle_jdk_home.resolve(strict=True)
    gradle_log, cargo_log = evidence / "gradle.log", evidence / "cargo.log"

    environment = os.environ.copy()
    for key in list(environment):
        if key.startswith("RS_FABRIC_M3_TEST_"):
            environment.pop(key)
    for key in (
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
        run_logged(
            [
                str(FRONTEND / "gradlew"),
                "--no-daemon", "--console=plain", "--warning-mode=all",
                f"-Dorg.gradle.java.home={gradle_jdk}",
                f"-Dorg.gradle.java.installations.paths={jdk17}",
                "bridgeJar", "observerAgentJar", "compileWorldAuthorityFdNativeAgent", "remapJar",
            ],
            FRONTEND,
            environment,
            gradle_log,
            1200,
        )
        run_logged(
            ["cargo", "build", "--locked", "--features", "jvm-callback", "-p", "rs-fabric-runtime"],
            ROOT,
            environment,
            cargo_log,
            1200,
        )
        for artifact in (runtime, frontend_jar):
            if not artifact.is_file():
                raise RuntimeError(f"required built artifact is missing: {artifact}")

        action_port, java_port = reserve_port(), reserve_port()
        while java_port == action_port:
            java_port = reserve_port()
        copy_fixture(source, fixture, frontend_jar, java_port, run_id)
        action_env = environment.copy()
        action_env.update(
            {
                "RS_FABRIC_BIND": f"127.0.0.1:{action_port}",
                "RS_FABRIC_OFFLINE_AUTH": "1",
                "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL": "overworld-nether-end",
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION": "minecraft:the_end",
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION": ",".join(map(str, POSITION)),
            }
        )
        action_runtime_log = evidence / "action-runtime.log"
        with action_runtime_log.open("wb") as log:
            action_runtime = subprocess.Popen(
                [str(runtime), "--m3-player-action-offline-durable-fabric-callback-after-travel-smoke", str(fixture)],
                cwd=fixture,
                env=action_env,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        processes.append(action_runtime)
        wait_for_log(action_runtime_log, action_runtime, (WORLD_READY, TRANSPORT_READY), 240, "action runtime")

        ready_file, release_file = evidence / "action-ready", evidence / "action-release"
        action_report_path = evidence / "action-client-report.json"
        action_client_log = evidence / "action-client.log"
        client_command = [
            sys.executable, str(ROOT / "scripts" / "phase1-smoke.py"),
            "--host", "127.0.0.1", "--port", str(action_port), "--timeout", "120",
            "--username", "M3Callback", "--allow-variable-spawn", "--allow-uncompressed",
            "--fabric-server-budget", "--m3-break-block", "auto", "--m3-break-block-state-id", "auto",
            "--m3-break-final-state-id", str(GOLD_STATE_ID),
            "--m3-player-action-dimension", "minecraft:the_end",
            "--expect-respawn-dimensions", "minecraft:the_nether", "minecraft:the_end",
            "--m3-break-ready-file", str(ready_file), "--m3-break-release-file", str(release_file),
            "--report", str(action_report_path),
        ]
        with action_client_log.open("wb") as log:
            action_client = subprocess.Popen(
                client_command,
                cwd=fixture,
                env=environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        processes.append(action_client)
        wait_for_file(ready_file, action_client, 180, "action client")
        wait_for_log(action_runtime_log, action_runtime, (ACTION_PREPARED,), 180, "End travel action profile")
        release_file.write_text("release\n", encoding="ascii")
        if action_client.wait(timeout=180) != 0:
            raise RuntimeError(f"action client failed; log={read_log(action_client_log)[-5000:]}")
        if action_runtime.wait(timeout=300) != 0:
            raise RuntimeError(f"action runtime failed; log={read_log(action_runtime_log)[-5000:]}")
        action_report(action_report_path)
        world_id, world_name, player_uuid = verify_action_runtime(read_log(action_runtime_log))
        world_path = fixture / world_name
        if not (world_path / "playerdata" / f"{player_uuid}.dat").is_file():
            raise RuntimeError("the action server did not save playerdata for the End restart check")
        restart_environment = environment.copy()
        restart_environment.update(
            {
                "JAVA_HOME": str(jdk17),
                "PATH": str(jdk17 / "bin") + os.pathsep + restart_environment.get("PATH", ""),
            }
        )
        restart_log = evidence / "restart-fabric-server.log"
        with restart_log.open("wb") as log:
            restart_server = subprocess.Popen(
                [str(jdk17 / "bin" / "java"), "-jar", "fabric-server-launch.jar", "nogui"],
                cwd=fixture,
                env=restart_environment,
                stdin=subprocess.PIPE,
                stdout=log,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                bufsize=1,
                start_new_session=True,
            )
        processes.append(restart_server)
        wait_for_log(
            restart_log,
            restart_server,
            (f'Preparing level "{world_name}"', "Done ("),
            180,
            "headless Fabric restart",
        )
        reload_report_path = evidence / "reload-client-report.json"
        reload_client_log = evidence / "reload-client.log"
        with reload_client_log.open("wb") as log:
            reload_client = subprocess.Popen(
                [
                    sys.executable, str(ROOT / "scripts" / "phase1-smoke.py"),
                    "--host", "127.0.0.1", "--port", str(java_port), "--timeout", "120",
                    "--username", "M3Callback", "--allow-variable-spawn",
                    "--m3-player-action-dimension", "minecraft:the_end",
                    "--expect-block-in-chunk", f"{POSITION[0]},{POSITION[1]},{POSITION[2]}:{GOLD_STATE_ID}",
                    "--report", str(reload_report_path),
                ],
                cwd=ROOT,
                env=environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        processes.append(reload_client)
        if reload_client.wait(timeout=180) != 0:
            raise RuntimeError(f"reload client failed; log={read_log(reload_client_log)[-5000:]}")
        restart_server.stdin.write("stop\n")
        restart_server.stdin.flush()
        restart_server.stdin.close()
        if restart_server.wait(timeout=90) != 0:
            raise RuntimeError(f"Fabric restart did not stop cleanly; log={read_log(restart_log)[-5000:]}")
        reloaded_dimension = verify_reload(
            restart_log, reload_report_path, world_id, world_name, player_uuid, fixture
        )
        if clean_source_identity() != source_identity:
            raise RuntimeError("source revision or worktree changed during the live M3 proof")

        report = {
            "schema": 1,
            "result": "passed",
            **source_identity,
            "worldId": world_id,
            "dimension": "minecraft:the_end",
            "position": list(POSITION),
            "block": "minecraft:gold_block",
            "protocol": 763,
            "stateId": GOLD_STATE_ID,
            "fabricCallbackAfterDimensionTravel": True,
            "durableReceipt": True,
            "restartedSameWorldInHeadlessFabricServer": True,
            "clientReceivedGoldInChunkDataAfterRestart": True,
            "playerDimensionAfterRestart": reloaded_dimension,
            "artifacts": {
                "runtimeSha256": sha256(runtime),
                "frontendJarSha256": sha256(frontend_jar),
            },
            "evidenceDirectory": str(evidence),
        }
        result_path = evidence / "result.json"
        result_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"M3_TRAVEL_FABRIC_CALLBACK_DURABLE_END_GOLD_OK report={result_path}")
    finally:
        for process in reversed(processes):
            terminate_runtime(process)
        if not args.keep_fixture:
            cleanup_fixture(fixture)


if __name__ == "__main__":
    main()

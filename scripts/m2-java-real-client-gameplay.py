#!/usr/bin/env python3
"""Prove a physical Minecraft block break and inventory/world reload on Java."""

import argparse
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import uuid


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
HEADLESS_CLIENT = SCRIPTS / "m2-headless-official-client.py"
M1_SMOKE_PATH = SCRIPTS / "m1-full-java-smoke.py"
M2_MATRIX_PATH = SCRIPTS / "m2-vanilla-matrix.py"
PHASE4_PATH = SCRIPTS / "phase4-smoke.py"
PLAYER_NAME = "M2PhysicalTester"
TARGET_STATE = "minecraft:dirt"
NATURAL_SUPPORT_STATE = "minecraft:grass_block"
SUPPORT_STATE = "minecraft:bedrock"
INITIAL_INVENTORY_COUNT = 1
PLACED_INVENTORY_COUNT = 0
FINAL_INVENTORY_COUNT = 1
CLIENT_WORLD_MARKER = "M2_PHYSICAL_BREAK_CLIENT_IN_WORLD"
PREPARED_MARKER = "M2_PHYSICAL_BREAK_INPUT_PREPARED"
PLACE_MARKER = "M2_PHYSICAL_PLACE_BLOCK_DIRT"
REJOIN_MARKER = "M2_PHYSICAL_BREAK_REJOINED"
BREAK_MARKER = "M2_PHYSICAL_BREAK_BLOCK_AIR"
RELOAD_MARKER = "M2_PHYSICAL_BREAK_RELOAD_BLOCK_AIR"
MAX_REPORT_BYTES = 2 * 1024 * 1024
MAX_CLIENT_LOG_BYTES = 4 * 1024 * 1024
PLAYER_LOGIN_PATTERN = re.compile(
    rf"{re.escape(PLAYER_NAME)}\[[^\]\r\n]+\] logged in with entity id \d+ "
    r"at \(([-+\d.eE]+),\s*([-+\d.eE]+),\s*([-+\d.eE]+)\)"
)
ENTITY_POSITION_PATTERN = re.compile(
    r"has the following entity data:\s*\[\s*([-+\d.eE]+)d?,\s*"
    r"([-+\d.eE]+)d?,\s*([-+\d.eE]+)d?\s*\]"
)


def desktop_focus_safety_status():
    """Private Xvfb does not observe focus changes on the host desktop compositor."""
    return "UNVERIFIED"


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load test helper module {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


m1 = load_module("m1_full_java_smoke_for_m2_gameplay", M1_SMOKE_PATH)
m2 = load_module("m2_vanilla_matrix_for_java_gameplay", M2_MATRIX_PATH)
phase4 = load_module("phase4_smoke_for_m2_gameplay", PHASE4_PATH)


def sha256_file(path, *, maximum_bytes=None):
    digest = hashlib.sha256()
    total = 0
    with Path(path).open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            total += len(block)
            if maximum_bytes is not None and total > maximum_bytes:
                raise RuntimeError(f"file exceeds the configured evidence bound: {path}")
            digest.update(block)
    return digest.hexdigest()


def resolve_goal_plan_path(root=ROOT):
    root = Path(root)
    for candidate in (root / "PLAN2.md", root / "docs" / "goal" / "MASTER_PLAN.md"):
        if candidate.is_symlink():
            raise RuntimeError(f"goal execution plan must not be a symlink: {candidate}")
        if candidate.is_file():
            return candidate.resolve(strict=True)
    raise FileNotFoundError(
        "goal execution plan is missing; expected PLAN2.md or docs/goal/MASTER_PLAN.md "
        f"under {root}"
    )


def assert_persistent_directory(path, label):
    path = Path(path).expanduser()
    if path.is_symlink():
        raise RuntimeError(f"{label} must not be a symlink: {path}")
    resolved = path.resolve()
    if resolved == Path("/tmp") or Path("/tmp") in resolved.parents:
        raise RuntimeError(f"{label} must stay on persistent storage, not /tmp: {resolved}")
    resolved.mkdir(parents=True, exist_ok=True)
    return resolved


def validate_fixture(path):
    path = Path(path).resolve(strict=True)
    marker_candidates = (
        (m1.FIXTURE_MARKER, m1.FIXTURE_MARKER_CONTENT),
        (".rs-fabric-m2-java-fixture", "rs-fabric-m2-java-fixture-v1\n"),
    )
    marker = None
    for name, expected in marker_candidates:
        candidate = path / name
        if candidate.is_symlink() or not candidate.is_file():
            continue
        if candidate.read_text(encoding="utf-8") == expected:
            marker = candidate
            break
    if marker is None:
        raise RuntimeError(f"refusing to copy an unmarked Minecraft server fixture: {path}")
    for required in (
        "fabric-server-launch.jar",
        "server.jar",
        "libraries",
        "eula.txt",
        "server.properties",
        "mods",
    ):
        candidate = path / required
        if candidate.is_symlink() or not candidate.exists():
            raise RuntimeError(f"marked Minecraft fixture is missing safe {required}: {path}")
    if b"eula=true" not in (path / "eula.txt").read_bytes():
        raise RuntimeError("disposable Minecraft fixture lacks its explicit eula=true acceptance")
    return path


def copy_server_launch_inputs(source, destination):
    """Copy only launch inputs; historical worlds and logs are not fixture inputs."""
    source = Path(source)
    destination = Path(destination)
    if destination.exists() or destination.is_symlink():
        raise RuntimeError(f"refusing to overwrite the disposable server fixture: {destination}")

    marker_candidates = (
        (m1.FIXTURE_MARKER, m1.FIXTURE_MARKER_CONTENT),
        (".rs-fabric-m2-java-fixture", "rs-fabric-m2-java-fixture-v1\n"),
    )
    marker_name = next(
        (
            name
            for name, expected in marker_candidates
            if (source / name).is_file()
            and not (source / name).is_symlink()
            and (source / name).read_text(encoding="utf-8") == expected
        ),
        None,
    )
    if marker_name is None:
        raise RuntimeError(f"refusing to copy an unmarked Minecraft server fixture: {source}")

    file_names = [
        marker_name,
        "fabric-server-launch.jar",
        "server.jar",
        "eula.txt",
        "server.properties",
    ]
    optional_files = ["fabric-server-launcher.properties"]
    directory_names = ["libraries", "mods"]
    selected = file_names + [
        name for name in optional_files if (source / name).exists()
    ] + directory_names

    for name in selected:
        path = source / name
        if path.is_symlink() or not path.exists():
            raise RuntimeError(f"marked Minecraft fixture has unsafe or missing launch input: {path}")
        if name in directory_names:
            if not path.is_dir():
                raise RuntimeError(f"marked Minecraft fixture launch input is not a directory: {path}")
            for current, directories, files in os.walk(path, followlinks=False):
                if any((Path(current) / child).is_symlink() for child in directories + files):
                    raise RuntimeError(f"marked Minecraft fixture launch input contains a symlink: {path}")
        elif not path.is_file():
            raise RuntimeError(f"marked Minecraft fixture launch input is not a regular file: {path}")

    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.mkdir()
    try:
        for name in selected:
            source_path = source / name
            destination_path = destination / name
            if name in directory_names:
                shutil.copytree(source_path, destination_path, symlinks=False)
            else:
                shutil.copy2(source_path, destination_path, follow_symlinks=False)
    except BaseException:
        if destination.is_dir() and not destination.is_symlink():
            shutil.rmtree(destination)
        raise


def gameplay_server_properties(port, world_name, *, spawn_animals=False):
    return {
        "level-name": world_name,
        "level-seed": "0",
        "level-type": "minecraft:flat",
        "generate-structures": "false",
        "server-ip": "127.0.0.1",
        "server-port": str(port),
        "online-mode": "false",
        "enforce-secure-profile": "false",
        "spawn-protection": "0",
        "gamemode": "survival",
        "force-gamemode": "true",
        "difficulty": "peaceful",
        "spawn-monsters": "false",
        "spawn-animals": "true" if spawn_animals else "false",
        "view-distance": "4",
        "simulation-distance": "4",
        "motd": "RS-Fabric M2 isolated physical gameplay probe",
    }


def prepare_server_fixture(
    source,
    destination,
    runtime_artifacts,
    fabric_api,
    port,
    world_name,
    *,
    spawn_animals=False,
):
    source = validate_fixture(source)
    destination = Path(destination)
    if destination.exists() or destination.is_symlink():
        raise RuntimeError(f"refusing to overwrite the disposable server fixture: {destination}")
    copy_server_launch_inputs(source, destination)

    mods_directory = destination / "mods"
    m1.stage_fixture_mod(
        fabric_api,
        mods_directory,
        f"fabric-api-{m1.FABRIC_API_VERSION}.jar",
        m1.FABRIC_API_SHA256,
    )
    existing_frontend_mod = mods_directory / m1.FRONTEND_MOD_FILENAME
    if existing_frontend_mod.is_symlink():
        raise RuntimeError("copied disposable fixture frontend mod must not be a symlink")
    if existing_frontend_mod.exists():
        if not existing_frontend_mod.is_file():
            raise RuntimeError("copied disposable fixture frontend mod is not a regular file")
        existing_frontend_mod.unlink()
    m1.stage_fixture_mod(
        Path(runtime_artifacts) / m1.FRONTEND_MOD_FILENAME,
        mods_directory,
        m1.FRONTEND_MOD_FILENAME,
    )
    m1.set_properties(
        destination / "server.properties",
        gameplay_server_properties(port, world_name, spawn_animals=spawn_animals),
    )
    player_uuid = m1.offline_player_uuid(PLAYER_NAME)
    (destination / "ops.json").write_text(
        json.dumps(
            [
                {
                    "uuid": str(player_uuid),
                    "name": PLAYER_NAME,
                    "level": 4,
                    "bypassesPlayerLimit": False,
                }
            ],
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )
    return player_uuid


def wait_for_server_line(server, needle, *, start=0, timeout=30):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        for line in server.lines[start:]:
            if needle in line:
                return line.rstrip("\n")
        if server.process.poll() is not None:
            raise RuntimeError(
                f"Minecraft server exited before evidence {needle!r}; log={server.log_path}"
            )
        time.sleep(0.05)
    raise TimeoutError(f"Minecraft server did not log expected evidence {needle!r}")


def wait_for_player_login(server, *, timeout=120):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        for line in server.lines:
            if PLAYER_LOGIN_PATTERN.search(line):
                return line.rstrip("\n")
        if server.process.poll() is not None:
            raise RuntimeError(
                f"Minecraft server exited before {PLAYER_NAME} logged in; log={server.log_path}"
            )
        time.sleep(0.05)
    raise TimeoutError(f"Minecraft server did not log in {PLAYER_NAME}")


def parse_player_spawn_position(line):
    match = PLAYER_LOGIN_PATTERN.search(line)
    if match is None:
        raise ValueError(f"Minecraft server line is not a {PLAYER_NAME} login position: {line!r}")
    position = tuple(float(value) for value in match.groups())
    if (
        not all(math.isfinite(value) for value in position)
        or abs(position[0]) > 30_000_000
        or not -64 <= position[1] <= 320
        or abs(position[2]) > 30_000_000
    ):
        raise ValueError(f"Minecraft reported an unsafe player spawn position: {position!r}")
    return position


def derive_break_layout(spawn_position):
    if (
        not isinstance(spawn_position, (tuple, list))
        or len(spawn_position) != 3
        or any(type(value) not in (int, float) or not math.isfinite(value) for value in spawn_position)
    ):
        raise ValueError("Minecraft player spawn position must contain three finite coordinates")
    x, y, z = (float(value) for value in spawn_position)
    if abs((x - math.floor(x)) - 0.5) > 0.01 or abs((z - math.floor(z)) - 0.5) > 0.01:
        raise ValueError(f"flat-world player spawn must be centered in its block: {spawn_position!r}")
    if abs(y - math.floor(y)) > 0.01:
        raise ValueError(f"flat-world player spawn must use an integer floor level: {spawn_position!r}")
    target_position = (math.floor(x) + 1, math.floor(y), math.floor(z))
    return target_position, (x, y, z)


def parse_entity_position_from_server_line(line):
    match = ENTITY_POSITION_PATTERN.search(line)
    if match is None:
        raise ValueError(f"server did not return a three-coordinate entity Pos value: {line!r}")
    position = tuple(float(value) for value in match.groups())
    if not all(math.isfinite(value) for value in position):
        raise ValueError(f"Minecraft returned an invalid player position: {position!r}")
    return position


def run_server_command_capture(server, command, expected, *, timeout=20):
    start = len(server.lines)
    m1.send_server_command(server, command)
    return wait_for_server_line(server, expected, start=start, timeout=timeout)


def start_server(runtime, fixture, artifacts, jdk17_home, gradle_jdk_home,
                 cache_root, temp_directory, log_path):
    environment = os.environ.copy()
    environment.update(
        {
            "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(artifacts),
            "RS_FABRIC_JDK17_HOME": str(jdk17_home),
            "RS_FABRIC_GRADLE_JDK_HOME": str(gradle_jdk_home),
            "RS_FABRIC_CACHE_ROOT": str(cache_root),
            "TMPDIR": str(temp_directory),
            "PYTHONPYCACHEPREFIX": str(temp_directory.parent / "pycache"),
        }
    )
    server = m1.ServerRun(
        [str(runtime), "--select-launch", str(fixture)],
        environment,
        ROOT,
        log_path,
    )
    try:
        server.wait_ready(timeout=180)
        log_text = "".join(server.lines)
        if "RS_FABRIC_EXECUTION_MODE_SELECTED mode=FULL_JAVA" not in log_text:
            raise RuntimeError(f"ordinary selector did not choose FULL_JAVA; log={log_path}")
        if "Loading Minecraft 1.20.1 with Fabric Loader" not in log_text:
            raise RuntimeError(f"Fabric 1.20.1 did not start; log={log_path}")
        return server
    except BaseException as startup_error:
        try:
            server.cleanup()
        except Exception as cleanup_error:
            raise RuntimeError(
                f"server startup failed ({type(startup_error).__name__}: {startup_error}); "
                f"cleanup also failed ({type(cleanup_error).__name__}: {cleanup_error})"
            ) from startup_error
        raise


def stop_server(server):
    if server.process.poll() is None:
        return server.stop()
    raise RuntimeError(f"Minecraft server exited before clean shutdown; log={server.log_path}")


def client_command(report_directory, *, port, jdk17_home, cache_root, temp_directory,
                   commands, break_block, client_name, place_block=False,
                   hold_before_action=0, hold_after_action=0, hold_after_place=0,
                   hold_after_chat=0, collect_drop_forward_seconds=0,
                   server_synchronized_actions=False, entity_attack=False,
                   collection_completion_signal=False, action_start_signal=False,
                   entity_attack_go_signal=False,
                   username=PLAYER_NAME):
    client_cache = cache_root / "minecraft-1.20.1-official-client"
    client_directory = Path(report_directory) / client_name
    client_directory.mkdir(parents=True, exist_ok=False)
    command = [
        sys.executable,
        "-B",
        str(HEADLESS_CLIENT),
        "--host",
        "127.0.0.1",
        "--port",
        str(port),
        "--jdk17-home",
        str(jdk17_home),
        "--cache-root",
        str(client_cache),
        "--game-directory",
        str(client_directory / "official-minecraft-game"),
        "--native-directory",
        str(client_cache / "natives" / client_name),
        "--temp-directory",
        str(client_directory / "tmp"),
        "--report",
        str(client_directory / "report.json"),
        "--username",
        username,
        "--post-connection-wait-seconds",
        "15",
        "--pre-action-wait-seconds",
        str(hold_before_action),
        "--post-action-wait-seconds",
        str(hold_after_action),
        "--post-place-wait-seconds",
        str(hold_after_place),
        "--post-chat-wait-seconds",
        str(hold_after_chat),
        "--screenshot-tool",
        "xwd",
    ]
    for value in commands:
        command.extend(("--chat-command", value))
    if collect_drop_forward_seconds:
        command.extend(("--collect-drop-forward-seconds", str(collect_drop_forward_seconds)))
    if place_block:
        command.append("--attempt-crosshair-block-place")
    if break_block:
        command.extend(
            (
                "--attempt-crosshair-block-break",
                "--break-aim-mouse-delta-y",
                "1",
                "--break-hold-seconds",
                "5.0" if server_synchronized_actions else "3.0",
            )
        )
        if server_synchronized_actions:
            command.extend(
                (
                    "--break-release-signal",
                    str(client_directory / "break-release"),
                    "--collection-decision-signal",
                    str(client_directory / "collection-decision"),
                )
            )
            if collection_completion_signal:
                command.extend(
                    (
                        "--collection-completion-signal",
                        str(client_directory / "collection-complete"),
                    )
                )
        elif collection_completion_signal:
            raise ValueError("collection completion requires server-synchronized block actions")
    if entity_attack:
        command.append("--attempt-crosshair-entity-attack")
        if entity_attack_go_signal:
            command.extend(
                ("--entity-attack-go-signal", str(client_directory / "entity-attack-go"))
            )
    elif entity_attack_go_signal:
        raise ValueError("an entity-attack go signal requires an entity-attack client")
    if action_start_signal:
        command.extend(("--action-start-signal", str(client_directory / "action-start")))
    return command


def publish_control_signal(path, value):
    if value not in {"start", "release", "walk", "skip", "complete", "go"}:
        raise ValueError(f"invalid physical-gameplay control signal: {value!r}")
    path = Path(path)
    if path.is_symlink() or path.exists():
        raise RuntimeError(f"refusing to overwrite a physical-gameplay control signal: {path}")
    descriptor, temporary_name = tempfile.mkstemp(prefix=f".{path.name}.", dir=path.parent)
    temporary_path = Path(temporary_name)
    try:
        with os.fdopen(descriptor, "w", encoding="ascii") as output:
            descriptor = None
            output.write(value + "\n")
            output.flush()
            os.fsync(output.fileno())
        # Publish only a fully written signal. link() is atomic and fails if a
        # competing publisher created the destination after the initial check.
        os.link(temporary_path, path, follow_symlinks=False)
    finally:
        if descriptor is not None:
            os.close(descriptor)
        try:
            temporary_path.unlink()
        except FileNotFoundError:
            pass
    return path


def start_client(command, log_path):
    if log_path.exists() or log_path.is_symlink():
        raise RuntimeError(f"refusing to overwrite a direct-client log: {log_path}")
    output = log_path.open("xb")
    try:
        process = subprocess.Popen(
            command,
            cwd=ROOT,
            env=os.environ.copy(),
            stdin=subprocess.DEVNULL,
            stdout=output,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
    finally:
        output.close()
    return process


def read_client_log(path):
    path = Path(path)
    if path.is_symlink() or not path.is_file() or path.stat().st_size > MAX_CLIENT_LOG_BYTES:
        raise RuntimeError(f"direct-client wrapper log is not a bounded regular file: {path}")
    return path.read_text(encoding="utf-8", errors="replace")


def wait_for_client_marker(process, log_path, marker, *, timeout=120):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        text = read_client_log(log_path)
        if marker in text:
            return text
        if process.poll() is not None:
            raise RuntimeError(
                f"direct-client runner exited {process.returncode} before {marker!r}; log={log_path}"
            )
        time.sleep(0.05)
    raise TimeoutError(f"direct-client runner did not report {marker!r}; log={log_path}")


def wait_for_client_exit(process, log_path, *, timeout=180):
    try:
        return_code = process.wait(timeout=timeout)
    except subprocess.TimeoutExpired as error:
        stop_client_group(process)
        raise TimeoutError(f"direct official client did not finish within {timeout}s; log={log_path}") from error
    if return_code != 0:
        raise RuntimeError(f"direct official client exited {return_code}; log={log_path}")
    return read_client_log(log_path)


def stop_client_group(process, manifest_path=None):
    if process.poll() is None:
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            process.wait(timeout=10)
    if manifest_path is not None and Path(manifest_path).is_file():
        m2.terminate_registered_process_groups(Path(manifest_path), grace_seconds=2)


def inventory_count_from_nbt(inventory, item_id):
    if not isinstance(inventory, list):
        raise ValueError("Minecraft playerdata Inventory is not a list")
    count = 0
    for item in inventory:
        if not isinstance(item, dict) or item.get("id") != item_id:
            continue
        item_count = item.get("Count")
        if type(item_count) not in (int, float) or item_count < 0:
            raise ValueError(f"Minecraft playerdata has an invalid {item_id} Count tag")
        count += int(item_count)
    return count


def inventory_count_from_server_line(line, item_id):
    if "has the following entity data:" not in line:
        raise ValueError("server did not return the requested Minecraft entity data")
    count = 0
    for payload in re.findall(r"\{([^{}]*)\}", line):
        item_match = re.search(r'(?:^|,)\s*id\s*:\s*"([^"]+)"', payload)
        count_match = re.search(r"(?:^|,)\s*Count\s*:\s*(\d+)b?", payload)
        if item_match and count_match and item_match.group(1) == item_id:
            count += int(count_match.group(1))
    return count


def query_inventory(server):
    line = run_server_command_capture(
        server,
        f"data get entity {PLAYER_NAME} Inventory",
        "has the following entity data:",
    )
    return {
        "line": line,
        "dirtCount": inventory_count_from_server_line(line, TARGET_STATE),
    }


def query_block(server, position, expected_state, marker, *, timeout=3):
    command = (
        f"execute if block {' '.join(map(str, position))} {expected_state} "
        f"run say {marker}"
    )
    line = run_server_command_capture(server, command, marker, timeout=timeout)
    return {
        "position": list(position),
        "marker": marker,
        "expectedState": expected_state,
        "serverLogLine": line,
    }


def prepare_unbreakable_support(server, position):
    natural_support = query_block(
        server,
        position,
        NATURAL_SUPPORT_STATE,
        "M2_PHYSICAL_PLACE_SUPPORT_ORIGINAL_GRASS",
    )
    coordinates = " ".join(str(value) for value in position)
    command = f"setblock {coordinates} {SUPPORT_STATE}"
    m1.send_server_command(server, command)
    bedrock_support = query_block(
        server,
        position,
        SUPPORT_STATE,
        "M2_PHYSICAL_PLACE_SUPPORT_BEDROCK_READY",
    )
    return {
        "position": list(position),
        "originalState": NATURAL_SUPPORT_STATE,
        "originalReadback": natural_support,
        "replacementCommand": command,
        "stateAfterReplacement": SUPPORT_STATE,
        "replacementReadback": bedrock_support,
    }


def wait_for_block_state(server, position, expected_state, marker, *, timeout=10):
    deadline = time.monotonic() + timeout
    last_error = None
    while time.monotonic() < deadline:
        try:
            return query_block(
                server,
                position,
                expected_state,
                marker,
                timeout=min(2, max(0.1, deadline - time.monotonic())),
            )
        except TimeoutError as error:
            last_error = error
            time.sleep(0.25)
    raise TimeoutError(
        f"block at {position} never matched {expected_state}; last={last_error}"
    )


def query_player_position(server):
    line = run_server_command_capture(
        server,
        f"data get entity {PLAYER_NAME} Pos",
        "has the following entity data:",
    )
    return {"line": line, "position": list(parse_entity_position_from_server_line(line))}


def parse_player_rotation_from_server_line(line):
    match = re.search(
        r"has the following entity data:\s*\[\s*([-+\d.eE]+)f?,\s*([-+\d.eE]+)f?\s*\]",
        line,
    )
    if match is None:
        raise ValueError(f"server did not return a two-coordinate entity Rotation value: {line!r}")
    rotation = tuple(float(value) for value in match.groups())
    if not all(math.isfinite(value) for value in rotation):
        raise ValueError(f"Minecraft returned an invalid player rotation: {rotation!r}")
    return rotation


def query_player_rotation(server):
    line = run_server_command_capture(
        server,
        f"data get entity {PLAYER_NAME} Rotation",
        "has the following entity data:",
    )
    return {"line": line, "rotation": list(parse_player_rotation_from_server_line(line))}


def query_dropped_dirt(server):
    item_line = run_server_command_capture(
        server,
        "execute as @e[type=minecraft:item,limit=1] run data get entity @s Item",
        "has the following entity data:",
    )
    if inventory_count_from_server_line(item_line, TARGET_STATE) != 1:
        raise RuntimeError(f"nearest dropped item is not one dirt block: {item_line}")
    position_line = run_server_command_capture(
        server,
        "execute as @e[type=minecraft:item,limit=1] run data get entity @s Pos",
        "has the following entity data:",
    )
    return {
        "itemLine": item_line,
        "positionLine": position_line,
        "position": list(parse_entity_position_from_server_line(position_line)),
    }


def wait_for_inventory_count(server, expected_count, *, timeout=10):
    deadline = time.monotonic() + timeout
    last_readback = None
    while time.monotonic() < deadline:
        last_readback = query_inventory(server)
        if last_readback["dirtCount"] == expected_count:
            return last_readback
        time.sleep(0.25)
    raise TimeoutError(
        f"player inventory did not reach {expected_count} dirt within {timeout}s; "
        f"last={last_readback}"
    )


def complete_physical_break_cycle(
    server,
    client,
    client_log,
    target_position,
    support_position,
    break_release_signal,
    collection_decision_signal,
    collect_drop_forward_seconds,
):
    wait_for_client_marker(
        client,
        client_log,
        "M2_HEADLESS_CLIENT_ACTION_INPUT_HELD",
        timeout=120,
    )
    block_readback = wait_for_block_state(
        server, target_position, "minecraft:air", BREAK_MARKER, timeout=10
    )
    publish_control_signal(break_release_signal, "release")
    wait_for_client_marker(
        client,
        client_log,
        "M2_HEADLESS_CLIENT_ACTION_INPUT_SENT",
        timeout=10,
    )
    support_readback = query_block(
        server,
        support_position,
        SUPPORT_STATE,
        "M2_PHYSICAL_PLACE_SUPPORT_REMAINS_AFTER_BREAK",
    )
    inventory_before_collection = query_inventory(server)
    drop_before_collection = None
    player_before_collection = None
    player_after_collection = None
    collection_movement = None

    if inventory_before_collection["dirtCount"] == PLACED_INVENTORY_COUNT:
        drop_before_collection = query_dropped_dirt(server)
        player_before_collection = query_player_position(server)
        publish_control_signal(collection_decision_signal, "walk")
        wait_for_client_marker(
            client, client_log, "M2_HEADLESS_CLIENT_COLLECTION_INPUT_SENT", timeout=120
        )
        player_after_collection = query_player_position(server)
        movement_delta = tuple(
            after - before
            for after, before in zip(
                player_after_collection["position"], player_before_collection["position"]
            )
        )
        if (
            movement_delta[0] < 0.5
            or abs(movement_delta[1]) > 0.25
            or abs(movement_delta[2]) > 0.25
        ):
            raise RuntimeError(
                "private client did not walk forward close enough to collect the dirt drop: "
                f"delta={movement_delta} item={drop_before_collection}"
            )
        collection_movement = {
            "inputSent": True,
            "holdSeconds": collect_drop_forward_seconds,
            "beforePosition": player_before_collection,
            "afterPosition": player_after_collection,
            "delta": list(movement_delta),
            "dirtDropBeforeMovement": drop_before_collection,
        }
    elif inventory_before_collection["dirtCount"] == FINAL_INVENTORY_COUNT:
        publish_control_signal(collection_decision_signal, "skip")
        wait_for_client_marker(
            client,
            client_log,
            "M2_HEADLESS_CLIENT_COLLECTION_SKIPPED",
            timeout=120,
        )
        collection_movement = {
            "inputSent": False,
            "status": "drop automatically collected before follow-up movement",
        }
    else:
        raise RuntimeError(
            "physical block break left an unexpected player dirt count before drop collection: "
            f"{inventory_before_collection}"
        )

    return {
        "blockReadback": block_readback,
        "supportReadback": support_readback,
        "inventoryBeforeCollection": inventory_before_collection,
        "dropBeforeCollection": drop_before_collection,
        "playerBeforeCollection": player_before_collection,
        "playerAfterCollection": player_after_collection,
        "collectionMovement": collection_movement,
        "finalInventory": wait_for_inventory_count(server, FINAL_INVENTORY_COUNT, timeout=10),
    }


def validate_physical_client_action_report(client_report, collection_movement):
    if (
        client_report.get("prismUsed") is not False
        or client_report.get("audioDisabled") is not True
        or client_report.get("privateDisplayIsolationVerified") is not True
        or client_report.get("clientPlacement", {}).get("status")
        != "INPUT_SENT_OUTCOME_UNVERIFIED"
        or client_report.get("clientAction", {}).get("status")
        != "INPUT_SENT_OUTCOME_UNVERIFIED"
        or client_report.get("clientAction", {}).get("releaseControlledByServerReadback")
        is not True
    ):
        raise RuntimeError("official-client report failed the isolated client-action evidence gates")
    expected_collection_status = (
        "INPUT_SENT_OUTCOME_UNVERIFIED"
        if collection_movement and collection_movement.get("inputSent")
        else "SKIPPED_SERVER_CONFIRMED_INVENTORY"
    )
    client_collection = client_report.get("clientCollectionMovement", {})
    if (
        client_collection.get("status") != expected_collection_status
        or client_collection.get("hostDesktopRoutesPresent") is not False
    ):
        raise RuntimeError(
            "official-client collection input did not match the server inventory decision"
        )


def run_probe(args):
    goal_plan_path = resolve_goal_plan_path(ROOT)
    runtime = Path(args.runtime).resolve(strict=True)
    source_fixture = validate_fixture(args.server_directory)
    artifacts = Path(args.runtime_artifacts).resolve(strict=True)
    fabric_api = Path(args.fabric_api_jar).resolve(strict=True)
    jdk17_home = Path(args.jdk17_home).resolve(strict=True)
    gradle_jdk_home = Path(args.gradle_jdk_home).resolve(strict=True)
    cache_root = assert_persistent_directory(args.cache_root, "M2 client cache")
    temp_directory = assert_persistent_directory(args.temp_directory, "TMPDIR")
    report_path = Path(args.report).expanduser()
    if report_path.exists() or report_path.is_symlink():
        raise RuntimeError(f"refusing to overwrite M2 gameplay evidence: {report_path}")
    report_path = report_path.resolve()
    report_directory = assert_persistent_directory(report_path.parent, "M2 report directory")
    if report_path.parent != report_directory:
        raise RuntimeError("M2 report path must be inside its persistent report directory")
    fixture_path = report_directory / "java-server-fixture"
    world_name = f"m2-gameplay-{uuid.uuid4().hex[:12]}"
    port = m2.free_loopback_port()
    fixture_player_uuid = prepare_server_fixture(
        source_fixture,
        fixture_path,
        artifacts,
        fabric_api,
        port,
        world_name,
    )
    if fixture_player_uuid != m1.offline_player_uuid(PLAYER_NAME):
        raise RuntimeError("offline Minecraft player UUID is inconsistent across test helpers")

    server_environment = {
        "runtimeSha256": sha256_file(runtime),
        "fabricApiSha256": sha256_file(fabric_api),
        "runtimeArtifacts": [
            {"name": path.name, "sha256": sha256_file(path), "bytes": path.stat().st_size}
            for path in sorted(artifacts.iterdir())
            if path.is_file()
        ],
        "serverFixture": str(fixture_path),
        "worldName": world_name,
        "worldSeed": 0,
        "worldType": "minecraft:flat",
        "gameMode": "survival",
        "difficulty": "peaceful",
        "hostileMobSpawning": False,
        "passiveMobSpawning": False,
        "playerName": PLAYER_NAME,
        "playerUuid": str(fixture_player_uuid),
        "serverAddress": f"127.0.0.1:{port}",
    }
    server = None
    client = None
    first_client = {}
    rejoin_client = {}
    player_login_line = None
    client_world_line = None
    initial_player_position = None
    target_position = None
    targeted_player_position = None
    player_position_readback = None
    player_rotation_readback = None
    nearby_teleport_warnings = []
    initial_inventory = None
    after_place_inventory = None
    after_break_before_collection_inventory = None
    dropped_dirt_before_collection = None
    player_position_before_collection = None
    player_position_after_collection = None
    collection_movement = None
    final_inventory = None
    first_place = None
    first_break = None
    break_support_readback = None
    reload_block = None
    reloaded_playerdata = None
    failure = None
    try:
        server = start_server(
            runtime,
            fixture_path,
            artifacts,
            jdk17_home,
            gradle_jdk_home,
            cache_root,
            temp_directory,
            report_directory / "java-server-cycle-1.log",
        )
        first_commands = [
            f"/give @s {TARGET_STATE} {INITIAL_INVENTORY_COUNT}",
            "/tp @s ~ ~ ~ -90 58",
            f"/say {CLIENT_WORLD_MARKER}",
        ]
        first_client_command = client_command(
            report_directory,
            port=port,
            jdk17_home=jdk17_home,
            cache_root=cache_root,
            temp_directory=temp_directory,
            commands=first_commands,
            break_block=True,
            place_block=True,
            client_name="physical-break-client",
            hold_before_action=30,
            hold_after_action=2,
            hold_after_place=20,
            collect_drop_forward_seconds=0.4,
            server_synchronized_actions=True,
        )
        first_client_directory = report_directory / "physical-break-client"
        client_log = first_client_directory / "wrapper.log"
        break_release_signal = first_client_directory / "break-release"
        collection_decision_signal = first_client_directory / "collection-decision"
        client = start_client(first_client_command, client_log)
        wait_for_client_marker(
            client, client_log, "M2_HEADLESS_CLIENT_PRE_ACTION_READY", timeout=120
        )
        client_world_line = wait_for_server_line(server, CLIENT_WORLD_MARKER, timeout=120)
        player_login_line = wait_for_player_login(server)
        initial_player_position = parse_player_spawn_position(player_login_line)
        target_position, targeted_player_position = derive_break_layout(initial_player_position)
        player_position_readback = query_player_position(server)
        if any(
            abs(actual - expected) > 0.001
            for actual, expected in zip(player_position_readback["position"], initial_player_position)
        ):
            raise RuntimeError(
                "Minecraft player position changed during camera aiming: "
                f"spawn={initial_player_position} readback={player_position_readback}"
            )
        player_rotation_readback = query_player_rotation(server)
        actual_yaw, actual_pitch = player_rotation_readback["rotation"]
        yaw_error = abs((actual_yaw - (-90.0) + 180.0) % 360.0 - 180.0)
        if yaw_error > 0.01 or abs(actual_pitch - 58.0) > 0.01:
            raise RuntimeError(
                "Minecraft did not accept the camera aiming command: "
                f"expected=(-90.0, 58.0) readback={player_rotation_readback}"
            )
        support_position = (target_position[0], target_position[1] - 1, target_position[2])
        support_preparation = prepare_unbreakable_support(server, support_position)
        query_block(server, target_position, "minecraft:air", "M2_PHYSICAL_PLACE_INITIAL_AIR")
        nearby_teleport_warnings = [
            line.rstrip("\n")
            for line in server.lines
            if f"{PLAYER_NAME} moved too quickly" in line
        ]
        if nearby_teleport_warnings:
            raise RuntimeError(
                f"camera-only positioning produced a Minecraft movement warning: {nearby_teleport_warnings}"
            )
        query_block(server, target_position, "minecraft:air", PREPARED_MARKER)
        initial_inventory = query_inventory(server)
        if initial_inventory["dirtCount"] != INITIAL_INVENTORY_COUNT:
            raise RuntimeError(
                f"physical-gameplay fixture did not seed exactly one dirt item: {initial_inventory}"
            )
        wait_for_client_marker(client, client_log, "M2_HEADLESS_CLIENT_PLACE_INPUT_SENT", timeout=120)
        first_place = wait_for_block_state(
            server, target_position, TARGET_STATE, PLACE_MARKER, timeout=10
        )
        after_place_inventory = wait_for_inventory_count(server, PLACED_INVENTORY_COUNT, timeout=10)
        break_cycle = complete_physical_break_cycle(
            server,
            client,
            client_log,
            target_position,
            support_position,
            break_release_signal,
            collection_decision_signal,
            0.4,
        )
        first_break = break_cycle["blockReadback"]
        break_support_readback = break_cycle["supportReadback"]
        after_break_before_collection_inventory = break_cycle["inventoryBeforeCollection"]
        dropped_dirt_before_collection = break_cycle["dropBeforeCollection"]
        player_position_before_collection = break_cycle["playerBeforeCollection"]
        player_position_after_collection = break_cycle["playerAfterCollection"]
        collection_movement = break_cycle["collectionMovement"]
        final_inventory = break_cycle["finalInventory"]
        first_client_log = wait_for_client_exit(client, client_log, timeout=120)
        client = None
        first_report_path = first_client_directory / "report.json"
        first_client = json.loads(first_report_path.read_text(encoding="utf-8"))
        if first_client.get("failure") is not None:
            raise RuntimeError(f"official-client physical action harness failed: {first_client['failure']}")
        validate_physical_client_action_report(first_client, collection_movement)
        if (
            "M2_HEADLESS_CLIENT_PLACE_INPUT_SENT" not in first_client_log
            or "M2_HEADLESS_CLIENT_ACTION_INPUT_SENT" not in first_client_log
        ):
            raise RuntimeError("direct-client wrapper log omitted a bounded gameplay-input marker")
        if first_client.get("loopbackEgressGuard", {}).get("externalHttp401Observed") is not False:
            raise RuntimeError("official client attempted an external Mojang authentication request")
        if first_client.get("clientConnectionObserved") is not True or not client_world_line:
            raise RuntimeError("official client did not connect and send an in-world chat marker")
        client_log_hash = sha256_file(client_log, maximum_bytes=MAX_CLIENT_LOG_BYTES)

        first_server_log = stop_server(server)
        server = None
        server_log_hashes = {
            "cycle1": sha256_file(report_directory / "java-server-cycle-1.log")
        }
        if "RS_FABRIC_FULL_JAVA_LAUNCH_STOPPED exit_code=0" not in first_server_log:
            raise RuntimeError("first FULL_JAVA game server did not shut down cleanly")

        server = start_server(
            runtime,
            fixture_path,
            artifacts,
            jdk17_home,
            gradle_jdk_home,
            cache_root,
            temp_directory,
            report_directory / "java-server-cycle-2.log",
        )
        reload_block = query_block(server, target_position, "minecraft:air", RELOAD_MARKER)
        rejoin_commands = [f"/say {REJOIN_MARKER}"]
        rejoin_command = client_command(
            report_directory,
            port=port,
            jdk17_home=jdk17_home,
            cache_root=cache_root,
            temp_directory=temp_directory,
            commands=rejoin_commands,
            break_block=False,
            client_name="physical-break-rejoin-client",
            hold_after_chat=10,
        )
        rejoin_client_directory = report_directory / "physical-break-rejoin-client"
        rejoin_log = rejoin_client_directory / "wrapper.log"
        client = start_client(rejoin_command, rejoin_log)
        wait_for_server_line(server, REJOIN_MARKER, timeout=120)
        wait_for_client_marker(client, rejoin_log, "M2_HEADLESS_CHAT_COMMANDS_SENT", timeout=120)
        rejoin_inventory = query_inventory(server)
        if rejoin_inventory["dirtCount"] != FINAL_INVENTORY_COUNT:
            raise RuntimeError(
                f"player inventory did not survive the full-java restart: {rejoin_inventory}"
            )
        rejoin_client_log = wait_for_client_exit(client, rejoin_log, timeout=120)
        client = None
        rejoin_report_path = rejoin_client_directory / "report.json"
        rejoin_client = json.loads(rejoin_report_path.read_text(encoding="utf-8"))
        if rejoin_client.get("failure") is not None:
            raise RuntimeError(f"rejoin client harness failed: {rejoin_client['failure']}")
        if rejoin_client.get("prismUsed") is not False or rejoin_client.get("audioDisabled") is not True:
            raise RuntimeError("rejoin client did not retain Prism-free, muted execution")
        second_server_log = stop_server(server)
        server = None
        server_log_hashes["cycle2"] = sha256_file(report_directory / "java-server-cycle-2.log")
        if "RS_FABRIC_FULL_JAVA_LAUNCH_STOPPED exit_code=0" not in second_server_log:
            raise RuntimeError("second FULL_JAVA game server did not shut down cleanly")

        world_root = fixture_path / world_name
        player_data_path = world_root / "playerdata" / f"{fixture_player_uuid}.dat"
        if player_data_path.is_symlink() or not player_data_path.is_file():
            raise RuntimeError(f"Minecraft did not persist the tested player data: {player_data_path}")
        saved_player = phase4.read_compressed_nbt(player_data_path)
        saved_count = inventory_count_from_nbt(saved_player.get("Inventory"), TARGET_STATE)
        if saved_count != FINAL_INVENTORY_COUNT:
            raise RuntimeError(
                f"restart-saved player inventory contains {saved_count} dirt, expected "
                f"{FINAL_INVENTORY_COUNT}"
            )
        reloaded_playerdata = {
            "path": str(player_data_path),
            "bytes": player_data_path.stat().st_size,
            "sha256": sha256_file(player_data_path),
            "dirtCount": saved_count,
        }

        server_environment["serverLogSha256"] = server_log_hashes
        server_environment["initialInventory"] = initial_inventory
        server_environment["afterPhysicalPlaceInventory"] = after_place_inventory
        server_environment["afterPhysicalBreakBeforeCollectionInventory"] = (
            after_break_before_collection_inventory
        )
        server_environment["afterPhysicalBreakInventory"] = final_inventory
        server_environment["afterRestartInventory"] = rejoin_inventory
        server_environment["physicalPlaceBlockReadback"] = first_place
        server_environment["physicalBreakBlockReadback"] = first_break
        server_environment["physicalBreakSupportReadback"] = break_support_readback
        server_environment["supportBlockPreparation"] = support_preparation
        server_environment["restartBlockReadback"] = reload_block
        server_environment["savedPlayerdata"] = reloaded_playerdata
        server_environment["initialPlayerLoginLine"] = player_login_line
        server_environment["initialPlayerPosition"] = list(initial_player_position)
        server_environment["physicalPlaceAndBreakTargetPosition"] = list(target_position)
        server_environment["supportPosition"] = list(support_position)
        server_environment["dropCollectionMovement"] = collection_movement
        server_environment["positioning"] = {
            "serverPositionReadback": player_position_readback,
            "serverRotationReadback": player_rotation_readback,
            "movedTooQuicklyWarnings": nearby_teleport_warnings,
        }
        server_environment["clientWorldEntryServerLine"] = client_world_line
        server_environment["clientReports"] = {
            "physicalBreak": str(first_report_path),
            "rejoin": str(rejoin_report_path),
        }
        server_environment["clientWrapperLogSha256"] = {
            "physicalBreak": client_log_hash,
            "rejoin": sha256_file(rejoin_log, maximum_bytes=MAX_CLIENT_LOG_BYTES),
        }
        server_environment["screenshots"] = {
            "beforePlacement": {
                "path": first_client.get("beforePlaceScreenshot"),
                "sha256": first_client.get("beforePlaceScreenshotSha256"),
            },
            "afterPlacementBeforeBreak": {
                "path": first_client.get("afterPlaceScreenshot"),
                "sha256": first_client.get("afterPlaceScreenshotSha256"),
            },
            "beforeBreak": {
                "path": first_client.get("beforeActionScreenshot"),
                "sha256": first_client.get("beforeActionScreenshotSha256"),
            },
            "afterBreak": {
                "path": first_client.get("screenshot"),
                "sha256": first_client.get("screenshotSha256"),
            },
        }
    except BaseException as error:
        failure = f"{type(error).__name__}: {error}"
        print(f"M2_JAVA_PHYSICAL_GAMEPLAY_FAILURE {failure}", flush=True)
    finally:
        if client is not None:
            try:
                stop_client_group(
                    client,
                    Path(client.args[client.args.index("--report") + 1]).parent
                    / "m2-official-client-process-groups.txt",
                )
            except Exception as error:
                failure = failure or f"client cleanup: {type(error).__name__}: {error}"
        if server is not None:
            try:
                server.stop()
            except Exception as error:
                try:
                    server.cleanup()
                except Exception as cleanup_error:
                    failure = failure or (
                        f"server cleanup: {type(error).__name__}: {error}; "
                        f"{type(cleanup_error).__name__}: {cleanup_error}"
                    )

    report = {
        "schemaVersion": 1,
        "capturedAtUtc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "source": m2.source_identity(),
        "planSha256": sha256_file(ROOT / "PLAN.md"),
        "goalPlanPath": str(goal_plan_path),
        "goalPlanSha256": sha256_file(goal_plan_path),
        "worldAuthority": "FULL_JAVA only; the isolated real Minecraft server owns world and inventory state",
        "prismUsed": False,
        "audioEnabled": False,
        "clientWindowIsolation": (
            "direct Mojang client in private Xvfb; the client process has no host display, Wayland, D-Bus, or audio route"
        ),
        "desktopFocusSafety": desktop_focus_safety_status(),
        "gameplay": server_environment,
        "failure": failure,
        "acceptance": {
            "officialClientReachedPlayableWorld": bool(
                first_client.get("clientConnectionObserved") is True and client_world_line
            ),
            "physicalPlaceAndServerDirtReadback": first_place is not None,
            "placingDirtConsumedInventoryItem": bool(
                initial_inventory
                and after_place_inventory
                and initial_inventory.get("dirtCount") == INITIAL_INVENTORY_COUNT
                and after_place_inventory.get("dirtCount") == PLACED_INVENTORY_COUNT
            ),
            "physicalBreakAndServerAirReadback": first_break is not None,
            "supportBlockPreservedAfterPhysicalBreak": break_support_readback is not None,
            "droppedItemCollectedIntoInventory": bool(final_inventory and final_inventory.get("dirtCount") == FINAL_INVENTORY_COUNT),
            "sameWorldBlockAirAfterRestart": reload_block is not None,
            "samePlayerInventoryAfterRestart": bool(rejoin_client and reloaded_playerdata and reloaded_playerdata.get("dirtCount") == FINAL_INVENTORY_COUNT),
        },
    }
    report_path.parent.mkdir(parents=True, exist_ok=True)
    if report_path.exists() or report_path.is_symlink():
        raise RuntimeError(f"refusing to overwrite M2 gameplay report: {report_path}")
    payload = (json.dumps(report, indent=2) + "\n").encode("utf-8")
    if len(payload) > MAX_REPORT_BYTES:
        raise RuntimeError("M2 gameplay report exceeded its configured bound")
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_CLOEXEC", 0)
    flags |= getattr(os, "O_NOFOLLOW", 0)
    descriptor = os.open(report_path, flags, 0o600)
    try:
        with os.fdopen(descriptor, "wb") as output:
            output.write(payload)
            output.flush()
            os.fsync(output.fileno())
    except BaseException:
        report_path.unlink(missing_ok=True)
        raise
    print(f"M2_JAVA_PHYSICAL_GAMEPLAY_REPORT {report_path}", flush=True)
    if failure is not None:
        raise RuntimeError(failure)
    if not all(report["acceptance"].values()):
        raise RuntimeError(f"M2 Java physical gameplay acceptance failed; report={report_path}")
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--server-directory", type=Path, required=True)
    parser.add_argument("--runtime-artifacts", type=Path, required=True)
    parser.add_argument("--fabric-api-jar", type=Path, required=True)
    parser.add_argument("--jdk17-home", type=Path, required=True)
    parser.add_argument("--gradle-jdk-home", type=Path, required=True)
    parser.add_argument("--cache-root", type=Path, required=True)
    parser.add_argument("--temp-directory", type=Path, required=True)
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    try:
        run_probe(args)
    except Exception as error:
        print(f"M2_JAVA_PHYSICAL_GAMEPLAY_ERROR {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error


if __name__ == "__main__":
    main()

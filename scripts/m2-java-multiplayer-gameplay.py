#!/usr/bin/env python3
"""Exercise shared Java gameplay state with two concurrent official clients."""

import argparse
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import re
import sys
import time
import uuid


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
GAMEPLAY_PATH = SCRIPTS / "m2-java-real-client-gameplay.py"
PLAYER_A = "M2MultiA"
PLAYER_B = "M2MultiB"
PLAYER_NAMES = (PLAYER_A, PLAYER_B)
TARGET_STATE = "minecraft:dirt"
SUPPORT_STATE = "minecraft:bedrock"
ENTITY_TAG = "rsfabric_m2_gp11_shared_cow"
BOSSBAR_ID = "rsfabric:m2_gp11_cow_health"
MAX_REPORT_BYTES = 4 * 1024 * 1024
MAX_LOG_BYTES = 8 * 1024 * 1024
PLAYER_LOGIN_SUFFIX = re.compile(
    r"\[[^\]\r\n]+\] logged in with entity id \d+ "
    r"at \(([-+\d.eE]+),\s*([-+\d.eE]+),\s*([-+\d.eE]+)\)"
)
HEALTH_LINE = re.compile(
    r"has the following entity data:\s*([-+\d.eE]+)f?(?:\s|$)"
)


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load M2 gameplay helpers from {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


gameplay = load_module("m2_java_gameplay_for_multiplayer", GAMEPLAY_PATH)
m1 = gameplay.m1
m2 = gameplay.m2
phase4 = gameplay.phase4


def sha256_file(path, *, maximum_bytes=None):
    digest = hashlib.sha256()
    total = 0
    with Path(path).open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            total += len(block)
            if maximum_bytes is not None and total > maximum_bytes:
                raise RuntimeError(f"file exceeds its evidence bound: {path}")
            digest.update(block)
    return digest.hexdigest()


def parse_named_player_login(line, name):
    if not isinstance(name, str) or name not in PLAYER_NAMES:
        raise ValueError(f"unexpected GP-11 player name: {name!r}")
    prefix = re.compile(rf"(?:^|\s){re.escape(name)}")
    match = PLAYER_LOGIN_SUFFIX.search(line) if prefix.search(line) else None
    if match is None:
        raise ValueError(f"server line is not a {name} login line: {line!r}")
    position = tuple(float(value) for value in match.groups())
    if (
        not all(math.isfinite(value) for value in position)
        or abs(position[0]) > 30_000_000
        or not -64 <= position[1] <= 320
        or abs(position[2]) > 30_000_000
    ):
        raise ValueError(f"Minecraft reported an unsafe {name} spawn position: {position!r}")
    return position


def aim_angles_at_cow(player_position, cow_summon_position):
    if (
        not isinstance(player_position, (tuple, list))
        or len(player_position) != 3
        or not isinstance(cow_summon_position, (tuple, list))
        or len(cow_summon_position) != 3
        or any(
            type(value) not in (int, float) or not math.isfinite(value)
            for value in (*player_position, *cow_summon_position)
        )
    ):
        raise ValueError("entity attack positions must each contain three finite coordinates")
    px, py, pz = (float(value) for value in player_position)
    cx, cy, cz = (float(value) for value in cow_summon_position)
    # Minecraft centers the cow on its block. Aim at its torso from the player's eye height.
    target_x = math.floor(cx) + 0.5
    target_y = cy + 0.7
    target_z = cz
    delta_x = target_x - px
    delta_z = target_z - pz
    horizontal_distance = math.hypot(delta_x, delta_z)
    if horizontal_distance < 0.5:
        raise ValueError("entity attack position is too close to aim at the cow torso")
    yaw = math.degrees(math.atan2(-delta_x, delta_z))
    pitch = math.degrees(math.atan2(py + 1.62 - target_y, horizontal_distance))
    return yaw, pitch


def wait_for_player_login(server, name, *, start=0, timeout=120):
    deadline = time.monotonic() + timeout
    pattern = re.compile(
        rf"(?:^|\s){re.escape(name)}\[[^\]\r\n]+\] logged in with entity id \d+ "
        r"at \(([-+\d.eE]+),\s*([-+\d.eE]+),\s*([-+\d.eE]+)\)"
    )
    while time.monotonic() < deadline:
        for line in server.lines[start:]:
            if pattern.search(line):
                return line.rstrip("\n")
        if server.process.poll() is not None:
            raise RuntimeError(f"Java server exited before {name} login; log={server.log_path}")
        time.sleep(0.05)
    raise TimeoutError(f"Java server did not log in {name} within {timeout}s")


def derive_shared_layout(spawn_position, other_spawn_position=None):
    if (
        not isinstance(spawn_position, (tuple, list))
        or len(spawn_position) != 3
        or any(type(value) not in (int, float) or not math.isfinite(value) for value in spawn_position)
    ):
        raise ValueError("spawn position must contain three finite coordinates")
    x, y, z = (float(value) for value in spawn_position)
    if abs(y - round(y)) > 0.01:
        raise ValueError(f"flat-world spawn floor must be integral: {spawn_position!r}")
    other = None
    if other_spawn_position is not None:
        if (
            not isinstance(other_spawn_position, (tuple, list))
            or len(other_spawn_position) != 3
            or any(type(value) not in (int, float) or not math.isfinite(value) for value in other_spawn_position)
        ):
            raise ValueError("second player spawn position must contain three finite coordinates")
        other = tuple(float(value) for value in other_spawn_position)
        if abs(other[1] - round(other[1])) > 0.01 or abs(other[1] - y) > 0.01:
            raise ValueError(f"players do not share one integral flat-world floor: {spawn_position!r}, {other_spawn_position!r}")
    floor_y = int(round(y))

    def layout_at(target_x, target_z):
        chunk_x = math.floor(target_x / 16)
        chunk_z = math.floor(target_z / 16)
        target = (target_x, floor_y, target_z)
        block_players = {
            PLAYER_A: (target_x - 0.5, float(floor_y), target_z + 0.5, -90.0, 58.0),
            PLAYER_B: (target_x + 1.5, float(floor_y), target_z + 0.5, 90.0, 58.0),
        }
        cow_position = (target_x, float(floor_y), target_z + 1.5)
        entity_player_positions = {
            # Keep B off A's cow line so one player cannot cover the target from the other.
            PLAYER_A: (target_x - 2.5, float(floor_y), target_z + 1.5),
            PLAYER_B: (target_x + 2.5, float(floor_y), target_z + 0.5),
        }
        entity_players = {
            name: (*position, *aim_angles_at_cow(position, cow_position))
            for name, position in entity_player_positions.items()
        }
        positions = [
            target,
            (target[0], target[1] - 1, target[2]),
            (math.floor(cow_position[0]), floor_y, math.floor(cow_position[2])),
        ]
        positions.extend(
            (int(math.floor(values[0])), floor_y, int(math.floor(values[2])))
            for values in block_players.values()
        )
        positions.extend(
            (int(math.floor(values[0])), floor_y, int(math.floor(values[2])))
            for values in entity_players.values()
        )
        chunks = {(position[0] >> 4, position[2] >> 4) for position in positions}
        if chunks != {(chunk_x, chunk_z)}:
            return None
        return {
            "chunk": [chunk_x, chunk_z],
            "target": list(target),
            "support": [target[0], target[1] - 1, target[2]],
            "blockPlayers": {name: list(values) for name, values in block_players.items()},
            "cowPosition": list(cow_position),
            "entityPlayers": {name: list(values) for name, values in entity_players.items()},
        }

    if other is None:
        chunk_x = math.floor(x / 16)
        chunk_z = math.floor(z / 16)
        selected = layout_at(chunk_x * 16 + 8, chunk_z * 16 + 8)
    else:
        # Both actual login positions matter. Pick one nearby block arrangement that keeps
        # the complete test inside a single chunk and minimizes both players' teleport distance.
        ideal_x = (x + 0.5 + other[0] - 1.5) / 2
        ideal_z = (z + 0.5 + other[2] + 0.5) / 2
        center_x = round(ideal_x)
        center_z = round(ideal_z)
        candidates = []
        for target_x in range(center_x - 24, center_x + 25):
            for target_z in range(center_z - 24, center_z + 25):
                candidate = layout_at(target_x, target_z)
                if candidate is None:
                    continue
                score = 0.0
                for name, spawn in ((PLAYER_A, (x, z)), (PLAYER_B, (other[0], other[2]))):
                    for positions_by_name in (candidate["blockPlayers"], candidate["entityPlayers"]):
                        position = positions_by_name[name]
                        score += (position[0] - spawn[0]) ** 2 + (position[2] - spawn[1]) ** 2
                candidates.append((score, target_x, target_z, candidate))
        if not candidates:
            raise ValueError("could not place all GP-11 interactions and both players in one chunk")
        _, _, _, selected = min(candidates, key=lambda item: (item[0], item[1], item[2]))
        selected["spawnPositions"] = {
            PLAYER_A: [x, y, z],
            PLAYER_B: list(other),
        }
    if selected is None:
        raise ValueError("could not place all GP-11 interactions in the spawn chunk")
    return selected


def parse_entity_health(line):
    match = HEALTH_LINE.search(line)
    if match is None:
        raise ValueError(f"server did not return one entity Health value: {line!r}")
    health = float(match.group(1))
    if not math.isfinite(health) or not 0 <= health <= 2048:
        raise ValueError(f"Minecraft returned invalid entity health: {health!r}")
    return health


def query_player_dirt_count(server, name):
    line = gameplay.run_server_command_capture(
        server,
        f"data get entity {name} Inventory",
        "has the following entity data:",
    )
    return {
        "player": name,
        "line": line,
        "dirtCount": gameplay.inventory_count_from_server_line(line, TARGET_STATE),
    }


def wait_for_player_dirt_count(server, name, expected, *, timeout=12):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        last = query_player_dirt_count(server, name)
        if last["dirtCount"] == expected:
            return last
        time.sleep(0.25)
    raise TimeoutError(
        f"{name} inventory did not reach Dirt Count {expected}; last={last}"
    )


def collection_decision_from_inventories(inventory_a, inventory_b):
    dirt_a = inventory_a.get("dirtCount")
    dirt_b = inventory_b.get("dirtCount")
    if dirt_a != 0:
        raise RuntimeError(
            f"A collected the shared Dirt drop before B could receive it: Count={dirt_a}"
        )
    if dirt_b == 1:
        return "skip"
    if dirt_b == 0:
        return "walk"
    raise RuntimeError(f"B has an unexpected Dirt count after block break: {dirt_b}")


def inspect_break_drop(server, inventory_a, inventory_b):
    decision = collection_decision_from_inventories(inventory_a, inventory_b)
    if decision == "skip":
        return decision, {
            "status": "collected_during_break_action",
            "collector": PLAYER_B,
            "inventory": inventory_b,
        }
    return decision, {
        "status": "still_on_ground",
        "item": gameplay.query_dropped_dirt(server),
    }


def query_cow(server):
    line = gameplay.run_server_command_capture(
        server,
        f"data get entity @e[type=minecraft:cow,tag={ENTITY_TAG},limit=1] Health",
        "has the following entity data:",
    )
    return {"line": line, "health": parse_entity_health(line)}


def query_cow_position(server):
    line = gameplay.run_server_command_capture(
        server,
        f"data get entity @e[type=minecraft:cow,tag={ENTITY_TAG},limit=1] Pos",
        "has the following entity data:",
    )
    position = gameplay.parse_entity_position_from_server_line(line)
    return {"line": line, "position": list(position)}


def expected_cow_position(layout):
    command_position = layout["cowPosition"]
    return [math.floor(command_position[0]) + 0.5, command_position[1], command_position[2]]


def cow_position_matches_layout(readback, layout):
    expected = expected_cow_position(layout)
    actual = readback.get("position") if isinstance(readback, dict) else None
    return bool(
        isinstance(actual, (tuple, list))
        and len(actual) == 3
        and all(
            type(value) in (int, float)
            and math.isfinite(value)
            and abs(value - wanted) <= 0.05
            for value, wanted in zip(actual, expected)
        )
    )


def assert_cow_at_expected_position(readback, layout, label):
    if not cow_position_matches_layout(readback, layout):
        raise RuntimeError(f"tagged cow moved from the controlled attack target {label}: {readback}")
    return readback


def shared_cow_summon_command(position):
    if (
        not isinstance(position, (tuple, list))
        or len(position) != 3
        or any(type(value) not in (int, float) or not math.isfinite(value) for value in position)
    ):
        raise ValueError("shared cow spawn position must contain three finite coordinates")
    return (
        f"summon minecraft:cow {position[0]} {position[1]} {position[2]} "
        f"{{Tags:[\"{ENTITY_TAG}\"],PersistenceRequired:1b,NoAI:1b,"
        "CustomName:'{\"text\":\"GP11 shared cow\"}',CustomNameVisible:1b}"
    )


def wait_for_cow_health(server, predicate, *, timeout=12):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        last = query_cow(server)
        if predicate(last["health"]):
            return last
        time.sleep(0.25)
    raise TimeoutError(f"tagged shared cow did not reach expected health; last={last}")


def set_bossbar_health(server, health):
    if not math.isfinite(health) or not 0 <= health <= 10:
        raise ValueError(f"shared-cow health is outside its configured bossbar range: {health}")
    value = int(round(health))
    display_name = json.dumps(
        {"text": f"GP11 shared cow health {value}/10"}, separators=(",", ":")
    )
    name_line = gameplay.run_server_command_capture(
        server,
        f"bossbar set {BOSSBAR_ID} name {display_name}",
        "has been renamed",
    )
    set_line = gameplay.run_server_command_capture(
        server, f"bossbar set {BOSSBAR_ID} value {value}", "has changed value to"
    )
    line = gameplay.run_server_command_capture(
        server, f"bossbar get {BOSSBAR_ID} value", "has a value of"
    )
    match = re.search(r"has a value of\s*(\d+)\b", line)
    if match is None or int(match.group(1)) != value:
        raise RuntimeError(f"shared-cow bossbar did not reflect server health {health}: {line}")
    return {
        "health": health,
        "displayValue": value,
        "displayName": f"GP11 shared cow health {value}/10",
        "nameServerLogLine": name_line,
        "setServerLogLine": set_line,
        "serverLogLine": line,
    }


def set_bossbar_players(server):
    line = gameplay.run_server_command_capture(
        server,
        f"bossbar set {BOSSBAR_ID} players @a",
        "now has 2 player(s):",
    )
    for name in PLAYER_NAMES:
        if not re.search(rf"(?<![A-Za-z0-9_]){re.escape(name)}(?![A-Za-z0-9_])", line):
            raise RuntimeError(f"shared-cow bossbar omitted {name} from its player audience: {line}")
    readback = gameplay.run_server_command_capture(
        server,
        f"bossbar get {BOSSBAR_ID} players",
        "currently online:",
    )
    count = re.search(r"has\s+(\d+) player\(s\) currently online:", readback)
    if count is None or int(count.group(1)) != len(PLAYER_NAMES):
        raise RuntimeError(f"shared-cow bossbar does not target exactly both clients: {readback}")
    for name in PLAYER_NAMES:
        if not re.search(rf"(?<![A-Za-z0-9_]){re.escape(name)}(?![A-Za-z0-9_])", readback):
            raise RuntimeError(f"shared-cow bossbar readback omitted {name}: {readback}")
    return {"setServerLogLine": line, "readbackServerLogLine": readback, "players": list(PLAYER_NAMES)}


def assert_clients_stayed_connected(server, names, start, end):
    lines = server.lines[start:end]
    for name in names:
        departures = [
            line.rstrip("\n")
            for line in lines
            if name in line and ("left the game" in line or "lost connection" in line)
        ]
        if departures:
            raise RuntimeError(f"{name} disconnected during the concurrent gameplay interval: {departures}")
    return {"players": list(names), "disconnectsDuringInterval": []}


def assert_players_online_together(server, names):
    line = gameplay.run_server_command_capture(server, "list", "players online:")
    match = re.search(r"There are (\d+) of a max of \d+ players online:\s*(.*)$", line)
    if match is None:
        raise RuntimeError(f"Minecraft returned an unrecognized online-player readback: {line!r}")
    online = [name.strip() for name in match.group(2).split(",") if name.strip()]
    if int(match.group(1)) != len(online) or set(online) != set(names) or len(online) != len(names):
        raise RuntimeError(
            f"Minecraft did not confirm exactly the expected concurrent players {list(names)!r}: {line}"
        )
    return {"line": line, "players": online, "playersOnlineTogether": True}


def positions_share_layout_chunk(layout):
    expected = layout.get("chunk") if isinstance(layout, dict) else None
    if (
        not isinstance(expected, list)
        or len(expected) != 2
        or any(type(value) is not int for value in expected)
    ):
        return False
    positions = [layout.get("target"), layout.get("support"), layout.get("cowPosition")]
    for group_name in ("blockPlayers", "entityPlayers"):
        group = layout.get(group_name)
        if not isinstance(group, dict) or set(group) != set(PLAYER_NAMES):
            return False
        positions.extend(group.values())
    for position in positions:
        if (
            not isinstance(position, (list, tuple))
            or len(position) < 3
            or any(type(value) not in (int, float) or not math.isfinite(value) for value in position[:3])
        ):
            return False
        chunk = [math.floor(position[0]) >> 4, math.floor(position[2]) >> 4]
        if chunk != expected:
            return False
    return True


def position_is_in_chunk(position, expected_chunk):
    if (
        not isinstance(expected_chunk, (list, tuple))
        or len(expected_chunk) != 2
        or any(type(value) is not int for value in expected_chunk)
        or not isinstance(position, (list, tuple))
        or len(position) < 3
        or any(type(value) not in (int, float) or not math.isfinite(value) for value in position[:3])
    ):
        return False
    actual_chunk = [math.floor(position[0]) >> 4, math.floor(position[2]) >> 4]
    return actual_chunk == list(expected_chunk)


def player_readbacks_share_chunk(readbacks, expected_chunk):
    if not isinstance(readbacks, dict) or set(readbacks) != set(PLAYER_NAMES):
        return False
    return all(
        isinstance(readbacks[name], dict)
        and position_is_in_chunk(readbacks[name].get("position"), expected_chunk)
        for name in PLAYER_NAMES
    )


def build_acceptance(block_stage, entity_stage, persisted):
    layout = block_stage.get("layout") or {}
    inventories = block_stage.get("inventoriesAfterBreak") or {}
    placed = block_stage.get("afterPhysicalPlace") or {}
    broken = block_stage.get("afterPhysicalBreak") or {}
    attack_a = entity_stage.get("afterAttackA") or {}
    attack_b = entity_stage.get("afterAttackB") or {}
    health_a = attack_a.get("health")
    health_b = attack_b.get("health")
    players_together_block = block_stage.get("playersOnlineTogether") or {}
    players_together_entity = entity_stage.get("playersOnlineTogether") or {}
    restart_block = persisted.get("restartBlockReadback") or {}
    restart_cow = persisted.get("restartCowReadback") or {}
    restart_health = restart_cow.get("health")
    expected_chunk = layout.get("chunk")
    cow_position_readback = entity_stage.get("cowPositionReadback") or {}
    restart_cow_position_readback = persisted.get("restartCowPositionReadback") or {}
    cow_attack_positions = (
        entity_stage.get("cowPositionBeforeAttackA"),
        entity_stage.get("cowPositionAfterAttackA"),
        entity_stage.get("cowPositionBeforeAttackB"),
        entity_stage.get("cowPositionAfterAttackB"),
    )
    cow_stayed_at_target = bool(cow_attack_positions) and all(
        cow_position_matches_layout(readback, layout) for readback in cow_attack_positions
    )
    observed_positions_share_chunk = (
        positions_share_layout_chunk(layout)
        and player_readbacks_share_chunk(block_stage.get("playerReadbacks"), expected_chunk)
        and player_readbacks_share_chunk(entity_stage.get("playerReadbacks"), expected_chunk)
        and position_is_in_chunk(cow_position_readback.get("position"), expected_chunk)
        and all(
            isinstance(readback, dict)
            and position_is_in_chunk(readback.get("position"), expected_chunk)
            for readback in cow_attack_positions
        )
    )
    return {
        "twoOfficialClientsConnectedConcurrently": bool(
            players_together_block.get("playersOnlineTogether") is True
            and players_together_entity.get("playersOnlineTogether") is True
        ),
        "clientAPhysicallyPlacedSharedBlock": placed.get("expectedState") == TARGET_STATE,
        "clientBPhysicallyBrokeSharedBlock": broken.get("expectedState") == "minecraft:air",
        "blockAndPerPlayerInventoriesWereReadBack": all(
            isinstance(inventories.get(name), dict)
            and type(inventories[name].get("dirtCount")) is int
            for name in PLAYER_NAMES
        ) and inventories.get(PLAYER_A, {}).get("dirtCount") == 0
        and inventories.get(PLAYER_B, {}).get("dirtCount") == 1,
        "bothPlayersPhysicallyChangedSameEntityHealth": (
            type(health_a) in (int, float)
            and type(health_b) in (int, float)
            and health_b < health_a
        ),
        "cowRemainedAtTargetForBothPhysicalAttacks": cow_stayed_at_target,
        "playersEntityAndBlockUsedSameChunk": observed_positions_share_chunk,
        "sharedChunkAndEntitySurvivedRestart": bool(
            restart_block.get("expectedState") == "minecraft:air"
            and isinstance(restart_health, (int, float))
            and persisted.get("chunkCoordinates") == layout.get("chunk")
            and persisted.get("cowNoAi") == 1
            and cow_position_matches_layout(restart_cow_position_readback, layout)
            and position_is_in_chunk(
                restart_cow_position_readback.get("position"), expected_chunk
            )
            and persisted.get("taggedCowCount") == 1
            and isinstance(persisted.get("cowHealth"), (int, float))
            and abs(restart_health - persisted["cowHealth"]) <= 0.01
        ),
    }


def assert_no_moved_too_quickly_warnings(server, names, start, end):
    warnings = [
        line.rstrip("\n")
        for line in server.lines[start:end]
        if "moved too quickly!" in line and any(name in line for name in names)
    ]
    if warnings:
        raise RuntimeError(f"Minecraft rejected an authoritative player teleport as too fast: {warnings}")
    return {"players": list(names), "warnings": []}


def collector_exclusion_position(layout):
    position = tuple(layout["entityPlayers"][PLAYER_A])
    target = layout["target"]
    distance = math.dist(
        (position[0], position[2]),
        (target[0] + 0.5, target[2] + 0.5),
    )
    chunk = (math.floor(position[0]) >> 4, math.floor(position[2]) >> 4)
    if distance <= 2.5:
        raise ValueError(f"A's collector-exclusion position is too close to the drop: {distance}")
    if list(chunk) != layout["chunk"]:
        raise ValueError(f"A's collector-exclusion position escaped the shared chunk: {chunk}")
    return position, distance


def validate_client_report(path, name, *, expected_action, require_collection_completion=False):
    path = Path(path)
    report = json.loads(path.read_text(encoding="utf-8"))
    if report.get("failure") is not None:
        raise RuntimeError(f"{name} official-client run failed: {report['failure']}")
    if report.get("playerName") != name or report.get("prismUsed") is not False:
        raise RuntimeError(f"{name} report does not identify the direct offline client")
    if report.get("audioDisabled") is not True or report.get("privateDisplayIsolationVerified") is not True:
        raise RuntimeError(f"{name} report does not prove muted private-Xvfb execution")
    if report.get("desktopFocusSafety") != "UNVERIFIED":
        raise RuntimeError(f"{name} headless run claims unsupported host focus safety")
    if report.get("loopbackEgressGuard", {}).get("externalHttp401Observed") is not False:
        raise RuntimeError(f"{name} client attempted external authentication")
    if expected_action == "place" and report.get("clientPlacement", {}).get("status") != "INPUT_SENT_OUTCOME_UNVERIFIED":
        raise RuntimeError(f"{name} placement input is missing from its report")
    if expected_action == "break" and report.get("clientAction", {}).get("status") != "INPUT_SENT_OUTCOME_UNVERIFIED":
        raise RuntimeError(f"{name} break input is missing from its report")
    if expected_action == "entity_attack" and report.get("clientEntityAction", {}).get("status") != "INPUT_SENT_OUTCOME_UNVERIFIED":
        raise RuntimeError(f"{name} entity-attack input is missing from its report")
    completion_signal = report.get("collectionCompletionSignal") or {}
    if require_collection_completion and completion_signal.get("received") is not True:
        raise RuntimeError(f"{name} disconnected before server-confirmed collection readback")
    attack_go_signal = report.get("entityAttackGoSignal") or {}
    if expected_action == "entity_attack" and attack_go_signal.get("received") is not True:
        raise RuntimeError(f"{name} did not receive the server-confirmed pre-attack go signal")
    signal = report.get("actionStartSignal")
    if not isinstance(signal, dict) or signal.get("received") is not True:
        raise RuntimeError(f"{name} did not record its action-start barrier")
    screenshots = [report.get("screenshot")]
    if expected_action == "place":
        screenshots.extend((report.get("beforePlaceScreenshot"), report.get("afterPlaceScreenshot")))
    else:
        screenshots.append(report.get("beforeActionScreenshot"))
    if any(not isinstance(path, str) or not Path(path).is_file() for path in screenshots):
        raise RuntimeError(f"{name} report lacks one or more action screenshots")
    return report


def wait_for_client_log_exit(process, log_path, *, timeout=180):
    return gameplay.wait_for_client_exit(process, Path(log_path), timeout=timeout)


def configure_test_spawn(server):
    mob_spawning_line = gameplay.run_server_command_capture(
        server,
        "gamerule doMobSpawning false",
        "Gamerule doMobSpawning is now set to: false",
    )
    spawn_radius_line = gameplay.run_server_command_capture(
        server,
        "gamerule spawnRadius 0",
        "is now set to: 0",
    )
    world_spawn_line = gameplay.run_server_command_capture(
        server,
        "setworldspawn 0 -60 0",
        "Set the world spawn point to 0, -60, 0",
    )
    return {
        "naturalMobSpawning": False,
        "naturalMobSpawningServerLogLine": mob_spawning_line,
        "spawnRadius": 0,
        "spawnRadiusServerLogLine": spawn_radius_line,
        "worldSpawn": [0, -60, 0],
        "worldSpawnServerLogLine": world_spawn_line,
    }


def stop_client(process, client_directory):
    if process is None:
        return
    manifest = Path(client_directory) / "m2-official-client-process-groups.txt"
    gameplay.stop_client_group(process, manifest)


def durable_json(path, report):
    path = Path(path)
    payload = (json.dumps(report, indent=2) + "\n").encode("utf-8")
    if len(payload) > MAX_REPORT_BYTES:
        raise RuntimeError("M2 multiplayer evidence report exceeded its size bound")
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_CLOEXEC", 0)
    flags |= getattr(os, "O_NOFOLLOW", 0)
    descriptor = os.open(path, flags, 0o600)
    try:
        with os.fdopen(descriptor, "wb") as output:
            descriptor = -1
            output.write(payload)
            output.flush()
            os.fsync(output.fileno())
    except BaseException:
        path.unlink(missing_ok=True)
        raise


def run_probe(args):
    goal_plan = gameplay.resolve_goal_plan_path(ROOT)
    runtime = Path(args.runtime).resolve(strict=True)
    source_fixture = gameplay.validate_fixture(args.server_directory)
    artifacts = Path(args.runtime_artifacts).resolve(strict=True)
    fabric_api = Path(args.fabric_api_jar).resolve(strict=True)
    jdk17_home = Path(args.jdk17_home).resolve(strict=True)
    gradle_jdk_home = Path(args.gradle_jdk_home).resolve(strict=True)
    cache_root = gameplay.assert_persistent_directory(args.cache_root, "M2 client cache")
    temp_directory = gameplay.assert_persistent_directory(args.temp_directory, "TMPDIR")
    report_path = Path(args.report).expanduser()
    if report_path.exists() or report_path.is_symlink():
        raise RuntimeError(f"refusing to overwrite M2 multiplayer evidence: {report_path}")
    report_path = report_path.resolve()
    report_directory = gameplay.assert_persistent_directory(report_path.parent, "M2 report directory")
    if report_path.parent != report_directory:
        raise RuntimeError("M2 multiplayer report must be inside its persistent report directory")

    fixture_path = report_directory / "java-server-fixture"
    world_name = f"m2-multiplayer-{uuid.uuid4().hex[:12]}"
    port = m2.free_loopback_port()
    gameplay.prepare_server_fixture(
        source_fixture,
        fixture_path,
        artifacts,
        fabric_api,
        port,
        world_name,
        spawn_animals=True,
    )
    ops_path = fixture_path / "ops.json"
    ops_path.write_text("[]\n", encoding="utf-8")
    server_environment = {
        "runtimePath": str(runtime),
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
        "spawnAnimals": True,
        "naturalMobSpawning": False,
        "opsEntries": 0,
        "playerNames": list(PLAYER_NAMES),
        "playerUuids": {name: str(m1.offline_player_uuid(name)) for name in PLAYER_NAMES},
        "serverAddress": f"127.0.0.1:{port}",
    }

    server = None
    clients = {}
    logs = {}
    block_stage = {}
    entity_stage = {}
    persisted = {}
    failure = None
    cleanup_errors = []
    layout = {}
    try:
        server = gameplay.start_server(
            runtime,
            fixture_path,
            artifacts,
            jdk17_home,
            gradle_jdk_home,
            cache_root,
            temp_directory,
            report_directory / "java-server-cycle-1.log",
        )
        block_stage["spawnConfiguration"] = configure_test_spawn(server)

        block_commands = {
            PLAYER_A: gameplay.client_command(
                report_directory,
                port=port,
                jdk17_home=jdk17_home,
                cache_root=cache_root,
                temp_directory=temp_directory,
                commands=[],
                break_block=False,
                place_block=True,
                client_name="block-client-a",
                hold_after_place=60,
                action_start_signal=True,
                username=PLAYER_A,
            ),
            PLAYER_B: gameplay.client_command(
                report_directory,
                port=port,
                jdk17_home=jdk17_home,
                cache_root=cache_root,
                temp_directory=temp_directory,
                commands=[],
                break_block=True,
                client_name="block-client-b",
                hold_after_action=0,
                collect_drop_forward_seconds=0.4,
                server_synchronized_actions=True,
                collection_completion_signal=True,
                action_start_signal=True,
                username=PLAYER_B,
            ),
        }
        initial_spawns = {}
        for name in PLAYER_NAMES:
            client_directory = report_directory / ("block-client-a" if name == PLAYER_A else "block-client-b")
            log_path = client_directory / "wrapper.log"
            clients[name] = gameplay.start_client(block_commands[name], log_path)
            logs[f"block-{name}"] = str(log_path)
            gameplay.wait_for_client_marker(
                clients[name], log_path, "M2_HEADLESS_CLIENT_PRE_ACTION_READY", timeout=180
            )
            login_line = wait_for_player_login(server, name, timeout=180)
            initial_spawns[name] = parse_named_player_login(login_line, name)

        block_stage["playersOnlineTogether"] = assert_players_online_together(server, PLAYER_NAMES)
        layout = derive_shared_layout(initial_spawns[PLAYER_A], initial_spawns[PLAYER_B])
        block_stage["layout"] = layout
        block_stage["sameChunk"] = layout["chunk"]
        block_stage["initialSpawnPositions"] = {
            name: list(position) for name, position in initial_spawns.items()
        }
        block_stage["preparedSupport"] = gameplay.prepare_unbreakable_support(
            server, layout["support"]
        )
        block_stage["initialAir"] = gameplay.query_block(
            server, layout["target"], "minecraft:air", "M2_GP11_SHARED_BLOCK_INITIAL_AIR"
        )
        teleports = {}
        block_teleport_start = len(server.lines)
        for name in PLAYER_NAMES:
            position = layout["blockPlayers"][name]
            command = " ".join(str(value) for value in position)
            teleports[name] = gameplay.run_server_command_capture(
                server, f"tp {name} {command}", f"Teleported {name} to"
            )
        block_stage["teleports"] = teleports
        block_stage["playerReadbacks"] = {}
        for name, expected in layout["blockPlayers"].items():
            pos_line = gameplay.run_server_command_capture(
                server, f"data get entity {name} Pos", "has the following entity data:"
            )
            rot_line = gameplay.run_server_command_capture(
                server, f"data get entity {name} Rotation", "has the following entity data:"
            )
            actual_position = gameplay.parse_entity_position_from_server_line(pos_line)
            actual_rotation = gameplay.parse_player_rotation_from_server_line(rot_line)
            if any(abs(actual - wanted) > 0.01 for actual, wanted in zip(actual_position, expected[:3])):
                raise RuntimeError(f"{name} did not reach the shared-block test position: {actual_position}")
            if abs(actual_rotation[0] - expected[3]) > 0.01 or abs(actual_rotation[1] - expected[4]) > 0.01:
                raise RuntimeError(f"{name} did not face the shared block: {actual_rotation}")
            block_stage["playerReadbacks"][name] = {
                "positionLine": pos_line,
                "rotationLine": rot_line,
                "position": list(actual_position),
                "rotation": list(actual_rotation),
            }
        block_stage["teleportMovementWarnings"] = assert_no_moved_too_quickly_warnings(
            server, PLAYER_NAMES, block_teleport_start, len(server.lines)
        )

        m1.send_server_command(server, f"clear {PLAYER_A}")
        m1.send_server_command(server, f"clear {PLAYER_B}")
        m1.send_server_command(server, f"give {PLAYER_A} minecraft:dirt 1")
        initial_inventory = {
            PLAYER_A: wait_for_player_dirt_count(server, PLAYER_A, 1),
            PLAYER_B: wait_for_player_dirt_count(server, PLAYER_B, 0),
        }
        block_stage["initialInventories"] = initial_inventory

        block_stage["blockPlayerOverlapStart"] = len(server.lines)
        action_a = report_directory / "block-client-a" / "action-start"
        action_b = report_directory / "block-client-b" / "action-start"
        gameplay.publish_control_signal(action_a, "start")
        gameplay.wait_for_client_marker(
            clients[PLAYER_A], Path(logs[f"block-{PLAYER_A}"]),
            "M2_HEADLESS_CLIENT_PLACE_INPUT_SENT", timeout=45,
        )
        block_stage["afterPhysicalPlace"] = gameplay.wait_for_block_state(
            server, layout["target"], TARGET_STATE, "M2_GP11_SHARED_BLOCK_PLACED_BY_A", timeout=15
        )
        block_stage["inventoryAfterPlace"] = {
            PLAYER_A: wait_for_player_dirt_count(server, PLAYER_A, 0),
            PLAYER_B: wait_for_player_dirt_count(server, PLAYER_B, 0),
        }
        guard_position, guard_distance = collector_exclusion_position(layout)
        guard_start = len(server.lines)
        guard_command = " ".join(str(value) for value in guard_position)
        block_stage["collectorExclusion"] = {
            "teleportLine": gameplay.run_server_command_capture(
                server, f"tp {PLAYER_A} {guard_command}", f"Teleported {PLAYER_A} to"
            ),
            "expectedPosition": list(guard_position[:3]),
            "distanceFromExpectedDrop": guard_distance,
        }
        guard_position_line = gameplay.run_server_command_capture(
            server,
            f"data get entity {PLAYER_A} Pos",
            "has the following entity data:",
        )
        actual_guard_position = gameplay.parse_entity_position_from_server_line(guard_position_line)
        if any(
            abs(actual - expected) > 0.01
            for actual, expected in zip(actual_guard_position, guard_position[:3])
        ):
            raise RuntimeError(f"A did not move outside the shared-drop pickup radius: {actual_guard_position}")
        block_stage["collectorExclusion"]["positionLine"] = guard_position_line
        block_stage["collectorExclusion"]["position"] = list(actual_guard_position)
        block_stage["collectorExclusion"]["teleportMovementWarnings"] = (
            assert_no_moved_too_quickly_warnings(
                server, (PLAYER_A,), guard_start, len(server.lines)
            )
        )

        gameplay.publish_control_signal(action_b, "start")
        gameplay.wait_for_client_marker(
            clients[PLAYER_B], Path(logs[f"block-{PLAYER_B}"]),
            "M2_HEADLESS_CLIENT_ACTION_INPUT_HELD", timeout=45,
        )
        block_stage["afterPhysicalBreak"] = gameplay.wait_for_block_state(
            server, layout["target"], "minecraft:air", "M2_GP11_SHARED_BLOCK_BROKEN_BY_B", timeout=15
        )
        block_stage["supportAfterBreak"] = gameplay.query_block(
            server, layout["support"], SUPPORT_STATE, "M2_GP11_SHARED_SUPPORT_PRESERVED"
        )
        gameplay.publish_control_signal(report_directory / "block-client-b" / "break-release", "release")
        gameplay.wait_for_client_marker(
            clients[PLAYER_B], Path(logs[f"block-{PLAYER_B}"]),
            "M2_HEADLESS_CLIENT_ACTION_INPUT_SENT", timeout=30,
        )
        try:
            inventory_after_break = wait_for_player_dirt_count(server, PLAYER_B, 1, timeout=2)
        except TimeoutError:
            inventory_a_after_break = query_player_dirt_count(server, PLAYER_A)
            inventory_after_break = query_player_dirt_count(server, PLAYER_B)
        else:
            inventory_a_after_break = query_player_dirt_count(server, PLAYER_A)
        decision, drop_outcome = inspect_break_drop(
            server, inventory_a_after_break, inventory_after_break
        )
        block_stage["inventoryAfterBreakBeforeCollection"] = {
            PLAYER_A: inventory_a_after_break,
            PLAYER_B: inventory_after_break,
        }
        block_stage["dropOutcomeAfterBreak"] = drop_outcome
        collection_before = None
        collection_after = None
        collection_movement = None
        if decision == "walk":
            before_line = gameplay.run_server_command_capture(
                server,
                f"data get entity {PLAYER_B} Pos",
                "has the following entity data:",
            )
            collection_before = gameplay.parse_entity_position_from_server_line(before_line)
        gameplay.publish_control_signal(
            report_directory / "block-client-b" / "collection-decision", decision
        )
        if decision == "walk":
            gameplay.wait_for_client_marker(
                clients[PLAYER_B], Path(logs[f"block-{PLAYER_B}"]),
                "M2_HEADLESS_CLIENT_COLLECTION_INPUT_SENT", timeout=20,
            )
            after_line = gameplay.run_server_command_capture(
                server,
                f"data get entity {PLAYER_B} Pos",
                "has the following entity data:",
            )
            collection_after = gameplay.parse_entity_position_from_server_line(after_line)
            movement_delta = tuple(
                after - before for after, before in zip(collection_after, collection_before)
            )
            if (
                movement_delta[0] > -0.5
                or abs(movement_delta[1]) > 0.25
                or abs(movement_delta[2]) > 0.25
            ):
                raise RuntimeError(
                    f"B did not walk toward the dropped shared Dirt: delta={movement_delta}"
                )
            collection_movement = {
                "inputSent": True,
                "beforePosition": list(collection_before),
                "afterPosition": list(collection_after),
                "delta": list(movement_delta),
            }
            inventory_after_break = wait_for_player_dirt_count(server, PLAYER_B, 1, timeout=10)
            block_stage["inventoryAAfterCollection"] = wait_for_player_dirt_count(
                server, PLAYER_A, 0, timeout=2
            )
        else:
            gameplay.wait_for_client_marker(
                clients[PLAYER_B], Path(logs[f"block-{PLAYER_B}"]),
                "M2_HEADLESS_CLIENT_COLLECTION_SKIPPED", timeout=20,
            )
            collection_movement = {
                "inputSent": False,
                "status": "SKIPPED_SERVER_CONFIRMED_INVENTORY",
            }
        block_stage["inventoriesAfterBreak"] = {
            PLAYER_A: wait_for_player_dirt_count(server, PLAYER_A, 0),
            PLAYER_B: inventory_after_break,
        }
        block_stage["collectionMovement"] = collection_movement
        if inventory_after_break["dirtCount"] != 1:
            raise RuntimeError("B did not collect the shared block drop into its own inventory")
        gameplay.publish_control_signal(
            report_directory / "block-client-b" / "collection-complete", "complete"
        )
        gameplay.wait_for_client_marker(
            clients[PLAYER_B], Path(logs[f"block-{PLAYER_B}"]),
            "M2_HEADLESS_CLIENT_COLLECTION_COMPLETE_SIGNAL_RECEIVED", timeout=20,
        )
        assert_clients_stayed_connected(
            server, PLAYER_NAMES, block_stage["blockPlayerOverlapStart"], len(server.lines)
        )
        for name in PLAYER_NAMES:
            client_directory = report_directory / ("block-client-a" if name == PLAYER_A else "block-client-b")
            client_log = wait_for_client_log_exit(
                clients[name], client_directory / "wrapper.log", timeout=140
            )
            clients[name] = None
            logs[f"block-{name}"] = sha256_file(
                client_directory / "wrapper.log", maximum_bytes=MAX_LOG_BYTES
            )
            block_stage.setdefault("clientLogs", {})[name] = {
                "sha256": logs[f"block-{name}"],
                "tail": client_log[-2000:],
            }
        block_stage["clients"] = {
            name: validate_client_report(
                report_directory / ("block-client-a" if name == PLAYER_A else "block-client-b") / "report.json",
                name,
                expected_action="place" if name == PLAYER_A else "break",
                require_collection_completion=name == PLAYER_B,
            )
            for name in PLAYER_NAMES
        }

        entity_stage["cowPosition"] = layout["cowPosition"]

        entity_commands = {
            PLAYER_A: gameplay.client_command(
                report_directory,
                port=port,
                jdk17_home=jdk17_home,
                cache_root=cache_root,
                temp_directory=temp_directory,
                commands=[],
                break_block=False,
                client_name="entity-client-a",
                entity_attack=True,
                action_start_signal=True,
                entity_attack_go_signal=True,
                hold_after_action=30,
                username=PLAYER_A,
            ),
            PLAYER_B: gameplay.client_command(
                report_directory,
                port=port,
                jdk17_home=jdk17_home,
                cache_root=cache_root,
                temp_directory=temp_directory,
                commands=[],
                break_block=False,
                client_name="entity-client-b",
                entity_attack=True,
                action_start_signal=True,
                entity_attack_go_signal=True,
                hold_after_action=30,
                username=PLAYER_B,
            ),
        }
        entity_start = len(server.lines)
        for name in PLAYER_NAMES:
            client_directory = report_directory / ("entity-client-a" if name == PLAYER_A else "entity-client-b")
            log_path = client_directory / "wrapper.log"
            clients[name] = gameplay.start_client(entity_commands[name], log_path)
            logs[f"entity-{name}"] = str(log_path)
            gameplay.wait_for_client_marker(
                clients[name], log_path, "M2_HEADLESS_CLIENT_PRE_ACTION_READY", timeout=180
            )
            wait_for_player_login(server, name, start=entity_start, timeout=180)
        entity_stage["playersOnlineTogether"] = assert_players_online_together(server, PLAYER_NAMES)
        entity_stage["teleports"] = {}
        entity_teleport_start = len(server.lines)
        for name in PLAYER_NAMES:
            position = layout["entityPlayers"][name]
            command = " ".join(str(value) for value in position)
            entity_stage["teleports"][name] = gameplay.run_server_command_capture(
                server, f"tp {name} {command}", f"Teleported {name} to"
            )
            pos_line = gameplay.run_server_command_capture(
                server, f"data get entity {name} Pos", "has the following entity data:"
            )
            rot_line = gameplay.run_server_command_capture(
                server, f"data get entity {name} Rotation", "has the following entity data:"
            )
            actual_position = gameplay.parse_entity_position_from_server_line(pos_line)
            actual_rotation = gameplay.parse_player_rotation_from_server_line(rot_line)
            if any(abs(actual - wanted) > 0.01 for actual, wanted in zip(actual_position, position[:3])):
                raise RuntimeError(f"{name} did not reach the shared-cow position: {actual_position}")
            if abs(actual_rotation[0] - position[3]) > 0.01 or abs(actual_rotation[1] - position[4]) > 0.01:
                raise RuntimeError(f"{name} did not face the shared cow: {actual_rotation}")
            entity_stage.setdefault("playerReadbacks", {})[name] = {
                "positionLine": pos_line,
                "rotationLine": rot_line,
                "position": list(actual_position),
                "rotation": list(actual_rotation),
            }
        entity_stage["teleportMovementWarnings"] = assert_no_moved_too_quickly_warnings(
            server, PLAYER_NAMES, entity_teleport_start, len(server.lines)
        )

        cow_command = shared_cow_summon_command(layout["cowPosition"])
        entity_stage["cowSummonCommand"] = cow_command
        m1.send_server_command(server, cow_command)
        cow_initial = query_cow(server)
        if abs(cow_initial["health"] - 10.0) > 0.01:
            raise RuntimeError(f"new shared cow has unexpected initial health: {cow_initial}")
        entity_stage["cowPositionReadback"] = assert_cow_at_expected_position(
            query_cow_position(server), layout, "after summon"
        )
        if not position_is_in_chunk(
            entity_stage["cowPositionReadback"]["position"], layout["chunk"]
        ):
            raise RuntimeError(
                "tagged shared cow did not remain in the verified shared chunk: "
                f"{entity_stage['cowPositionReadback']}"
            )
        m1.send_server_command(server, f"bossbar add {BOSSBAR_ID} {{\"text\":\"GP11 shared cow health\"}}")
        m1.send_server_command(server, f"bossbar set {BOSSBAR_ID} max 10")
        entity_stage["initialCow"] = cow_initial

        entity_stage["bossbarPlayers"] = set_bossbar_players(server)
        entity_stage["initialBossbar"] = set_bossbar_health(server, cow_initial["health"])

        entity_a_signal = report_directory / "entity-client-a" / "action-start"
        entity_b_signal = report_directory / "entity-client-b" / "action-start"
        entity_stage["overlapStart"] = len(server.lines)
        gameplay.publish_control_signal(entity_a_signal, "start")
        gameplay.wait_for_client_marker(
            clients[PLAYER_A], Path(logs[f"entity-{PLAYER_A}"]),
            "M2_HEADLESS_CLIENT_ENTITY_ATTACK_READY", timeout=45,
        )
        entity_stage["cowReadbackBeforeAttackA"] = query_cow(server)
        if abs(entity_stage["cowReadbackBeforeAttackA"]["health"] - cow_initial["health"]) > 0.01:
            raise RuntimeError(
                "shared cow changed before client A's physical attack: "
                f"{entity_stage['cowReadbackBeforeAttackA']}"
            )
        entity_stage["cowPositionBeforeAttackA"] = assert_cow_at_expected_position(
            query_cow_position(server), layout, "before client A's attack"
        )
        gameplay.publish_control_signal(
            report_directory / "entity-client-a" / "entity-attack-go", "go"
        )
        gameplay.wait_for_client_marker(
            clients[PLAYER_A], Path(logs[f"entity-{PLAYER_A}"]),
            "M2_HEADLESS_CLIENT_ENTITY_ATTACK_INPUT_SENT", timeout=45,
        )
        entity_stage["afterAttackA"] = wait_for_cow_health(
            server, lambda health: health < cow_initial["health"], timeout=15
        )
        entity_stage["cowPositionAfterAttackA"] = assert_cow_at_expected_position(
            query_cow_position(server), layout, "after client A's attack"
        )
        entity_stage["bossbarAfterAttackA"] = set_bossbar_health(
            server, entity_stage["afterAttackA"]["health"]
        )
        time.sleep(1.25)
        gameplay.publish_control_signal(entity_b_signal, "start")
        gameplay.wait_for_client_marker(
            clients[PLAYER_B], Path(logs[f"entity-{PLAYER_B}"]),
            "M2_HEADLESS_CLIENT_ENTITY_ATTACK_READY", timeout=45,
        )
        entity_stage["cowReadbackBeforeAttackB"] = query_cow(server)
        if abs(
            entity_stage["cowReadbackBeforeAttackB"]["health"]
            - entity_stage["afterAttackA"]["health"]
        ) > 0.01:
            raise RuntimeError(
                "shared cow changed before client B's physical attack: "
                f"{entity_stage['cowReadbackBeforeAttackB']}"
            )
        entity_stage["cowPositionBeforeAttackB"] = assert_cow_at_expected_position(
            query_cow_position(server), layout, "before client B's attack"
        )
        gameplay.publish_control_signal(
            report_directory / "entity-client-b" / "entity-attack-go", "go"
        )
        gameplay.wait_for_client_marker(
            clients[PLAYER_B], Path(logs[f"entity-{PLAYER_B}"]),
            "M2_HEADLESS_CLIENT_ENTITY_ATTACK_INPUT_SENT", timeout=45,
        )
        entity_stage["afterAttackB"] = wait_for_cow_health(
            server, lambda health: health < entity_stage["afterAttackA"]["health"], timeout=15
        )
        entity_stage["bossbarAfterAttackB"] = set_bossbar_health(
            server, entity_stage["afterAttackB"]["health"]
        )
        entity_stage["finalCow"] = query_cow(server)
        entity_stage["cowPositionAfterAttackB"] = assert_cow_at_expected_position(
            query_cow_position(server), layout, "after client B's attack"
        )
        entity_stage["entityNbtUuidLine"] = gameplay.run_server_command_capture(
            server,
            f"data get entity @e[type=minecraft:cow,tag={ENTITY_TAG},limit=1] UUID",
            "has the following entity data:",
        )
        if entity_stage["finalCow"]["health"] >= cow_initial["health"]:
            raise RuntimeError("the tagged cow did not retain both player attacks")

        block_stage["finalBlockBeforeRestart"] = gameplay.query_block(
            server, layout["target"], "minecraft:air", "M2_GP11_SHARED_BLOCK_FINAL_AIR"
        )
        block_stage["finalInventoriesBeforeRestart"] = {
            PLAYER_A: query_player_dirt_count(server, PLAYER_A),
            PLAYER_B: query_player_dirt_count(server, PLAYER_B),
        }
        if block_stage["finalInventoriesBeforeRestart"][PLAYER_A]["dirtCount"] != 0:
            raise RuntimeError("A unexpectedly acquired Dirt during B's block operation")
        if block_stage["finalInventoriesBeforeRestart"][PLAYER_B]["dirtCount"] != 1:
            raise RuntimeError("B did not retain one Dirt after the shared-block operation")
        entity_stage["connectedThroughBothAttacks"] = assert_clients_stayed_connected(
            server, PLAYER_NAMES, entity_stage["overlapStart"], len(server.lines)
        )

        # Read online player state before waiting for the clients to disconnect.
        for name in PLAYER_NAMES:
            client_directory = report_directory / ("entity-client-a" if name == PLAYER_A else "entity-client-b")
            client_log = wait_for_client_log_exit(
                clients[name], client_directory / "wrapper.log", timeout=60
            )
            clients[name] = None
            logs[f"entity-{name}"] = sha256_file(
                client_directory / "wrapper.log", maximum_bytes=MAX_LOG_BYTES
            )
            entity_stage.setdefault("clientLogs", {})[name] = {
                "sha256": logs[f"entity-{name}"],
                "tail": client_log[-2000:],
            }
        entity_stage["clients"] = {
            name: validate_client_report(
                report_directory / ("entity-client-a" if name == PLAYER_A else "entity-client-b") / "report.json",
                name,
                expected_action="entity_attack",
            )
            for name in PLAYER_NAMES
        }

        first_server_log = gameplay.stop_server(server)
        server = None
        server_environment["serverLogSha256"] = {
            "cycle1": sha256_file(report_directory / "java-server-cycle-1.log", maximum_bytes=MAX_LOG_BYTES)
        }
        if "RS_FABRIC_FULL_JAVA_LAUNCH_STOPPED exit_code=0" not in first_server_log:
            raise RuntimeError("first FULL_JAVA gameplay server did not shut down cleanly")
        world_root = fixture_path / world_name
        target_region = world_root / "region" / f"r.{layout['target'][0] // 512}.{layout['target'][2] // 512}.mca"
        persisted_block = phase4.m3_region_chunk_block_name(target_region, layout["target"])
        persisted_support = phase4.m3_region_chunk_block_name(target_region, layout["support"])
        if persisted_block != "minecraft:air" or persisted_support != SUPPORT_STATE:
            raise RuntimeError(
                f"saved shared chunk does not retain the final block/support state: "
                f"block={persisted_block}, support={persisted_support}"
            )
        playerdata = {}
        for name in PLAYER_NAMES:
            player_uuid = m1.offline_player_uuid(name)
            path = world_root / "playerdata" / f"{player_uuid}.dat"
            if path.is_symlink() or not path.is_file():
                raise RuntimeError(f"saved playerdata is missing for {name}: {path}")
            nbt = phase4.read_compressed_nbt(path)
            dirt_count = gameplay.inventory_count_from_nbt(nbt.get("Inventory"), TARGET_STATE)
            expected_count = 0 if name == PLAYER_A else 1
            if dirt_count != expected_count:
                raise RuntimeError(f"saved {name} inventory has Dirt Count {dirt_count}, expected {expected_count}")
            playerdata[name] = {
                "path": str(path),
                "bytes": path.stat().st_size,
                "sha256": sha256_file(path),
                "dirtCount": dirt_count,
            }
        cow_chunk_probe_position = [
            math.floor(layout["cowPosition"][0]),
            layout["target"][1],
            math.floor(layout["cowPosition"][2]),
        ]
        entity_region = world_root / "entities" / (
            f"r.{cow_chunk_probe_position[0] // 512}.{cow_chunk_probe_position[2] // 512}.mca"
        )
        entity_nbt = phase4.m3_region_chunk_nbt(entity_region, cow_chunk_probe_position)
        entities = entity_nbt.get("Entities")
        if not isinstance(entities, list):
            raise RuntimeError("saved entity chunk does not contain an Entities list")
        saved_cows = [
            entity for entity in entities
            if isinstance(entity, dict)
            and entity.get("id") == "minecraft:cow"
            and ENTITY_TAG in entity.get("Tags", [])
        ]
        if len(saved_cows) != 1:
            raise RuntimeError(f"saved entity chunk has {len(saved_cows)} tagged shared cows")
        saved_cow_health = float(saved_cows[0].get("Health", -1))
        saved_cow_no_ai = saved_cows[0].get("NoAI")
        if saved_cow_no_ai != 1:
            raise RuntimeError(f"saved tagged cow did not retain NoAI: {saved_cow_no_ai!r}")
        if abs(saved_cow_health - entity_stage["finalCow"]["health"]) > 0.01:
            raise RuntimeError("saved cow health does not match the final live server readback")
        persisted = {
            "worldRoot": str(world_root),
            "targetRegion": str(target_region),
            "targetBlock": persisted_block,
            "supportBlock": persisted_support,
            "chunkCoordinates": list(layout["chunk"]),
            "entityRegion": str(entity_region),
            "taggedCowCount": len(saved_cows),
            "cowNoAi": saved_cow_no_ai,
            "cowHealth": saved_cow_health,
            "playerdata": playerdata,
        }

        server = gameplay.start_server(
            runtime,
            fixture_path,
            artifacts,
            jdk17_home,
            gradle_jdk_home,
            cache_root,
            temp_directory,
            report_directory / "java-server-cycle-2.log",
        )
        persisted["restartBlockReadback"] = gameplay.query_block(
            server, layout["target"], "minecraft:air", "M2_GP11_RESTART_SHARED_BLOCK_AIR"
        )
        persisted["restartSupportReadback"] = gameplay.query_block(
            server, layout["support"], SUPPORT_STATE, "M2_GP11_RESTART_SUPPORT_BEDROCK"
        )
        persisted["restartCowReadback"] = query_cow(server)
        persisted["restartCowPositionReadback"] = assert_cow_at_expected_position(
            query_cow_position(server), layout, "after same-world restart"
        )
        if abs(persisted["restartCowReadback"]["health"] - saved_cow_health) > 0.01:
            raise RuntimeError("same-world restart did not restore the attacked shared cow health")
        second_server_log = gameplay.stop_server(server)
        server = None
        server_environment["serverLogSha256"]["cycle2"] = sha256_file(
            report_directory / "java-server-cycle-2.log", maximum_bytes=MAX_LOG_BYTES
        )
        if "RS_FABRIC_FULL_JAVA_LAUNCH_STOPPED exit_code=0" not in second_server_log:
            raise RuntimeError("restarted FULL_JAVA gameplay server did not shut down cleanly")
    except BaseException as error:
        failure = f"{type(error).__name__}: {error}"
        print(f"M2_JAVA_MULTIPLAYER_GAMEPLAY_FAILURE {failure}", flush=True)
    finally:
        for name, process in list(clients.items()):
            if process is not None:
                client_directory = report_directory / (
                    "entity-client-a" if name == PLAYER_A else "entity-client-b"
                ) if f"entity-{name}" in logs else report_directory / (
                    "block-client-a" if name == PLAYER_A else "block-client-b"
                )
                try:
                    stop_client(process, client_directory)
                except Exception as error:
                    cleanup_errors.append(f"{name} client cleanup: {type(error).__name__}: {error}")
        if server is not None:
            try:
                server.cleanup()
            except Exception as error:
                cleanup_errors.append(f"Java server cleanup: {type(error).__name__}: {error}")

    if cleanup_errors:
        failure = "; ".join(([failure] if failure else []) + cleanup_errors)
    report = {
        "schemaVersion": 1,
        "capturedAtUtc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "minecraft": "1.20.1",
        "protocol": 763,
        "source": m2.source_identity(),
        "planSha256": sha256_file(ROOT / "PLAN.md"),
        "goalPlanPath": str(goal_plan),
        "goalPlanSha256": sha256_file(goal_plan),
        "worldAuthority": "FULL_JAVA; one Java world owns all shared block, inventory, entity, and chunk state",
        "prismUsed": False,
        "audioEnabled": False,
        "clientIsolation": "two direct official Mojang clients in independent private Xvfb displays with audio and host desktop routes removed",
        "server": server_environment,
        "blockAndInventory": block_stage,
        "entity": entity_stage,
        "persistedWorld": persisted,
        "logs": logs,
        "failure": failure,
        "acceptance": build_acceptance(block_stage, entity_stage, persisted),
    }
    durable_json(report_path, report)
    print(f"M2_JAVA_MULTIPLAYER_GAMEPLAY_REPORT {report_path}", flush=True)
    if failure is not None:
        raise RuntimeError(f"M2 Java multiplayer gameplay probe failed: {failure}")
    if not all(report["acceptance"].values()):
        raise RuntimeError(f"M2 Java multiplayer gameplay acceptance failed: {report['acceptance']}")
    print("M2_JAVA_MULTIPLAYER_GAMEPLAY_OK", flush=True)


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
    run_probe(args)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"M2_JAVA_MULTIPLAYER_GAMEPLAY_ERROR {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error

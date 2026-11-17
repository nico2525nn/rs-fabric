#!/usr/bin/env python3
"""Run one Protocol 763 action against the server's exact durable Glass target."""

from __future__ import annotations

import argparse
import importlib.util
import json
from pathlib import Path
import sys
import time
import uuid


PHASE1_SCRIPT = Path(__file__).with_name("phase1-smoke.py")
sys.dont_write_bytecode = True


def validate_target_record(record: object) -> dict[str, object]:
    expected_keys = {"schemaVersion", "worldId", "position", "stateId"}
    if not isinstance(record, dict) or set(record) != expected_keys:
        raise ValueError("server action target record has an unexpected schema")
    world_id = record.get("worldId")
    if not isinstance(world_id, str) or str(uuid.UUID(world_id)) != world_id:
        raise ValueError("server action target record has a noncanonical world UUID")
    position = record.get("position")
    if (
        not isinstance(position, list)
        or len(position) != 3
        or any(not isinstance(value, int) or isinstance(value, bool) for value in position)
    ):
        raise ValueError("server action target record has an invalid block position")
    schema_version = record.get("schemaVersion")
    state_id = record.get("stateId")
    if (
        not isinstance(schema_version, int)
        or isinstance(schema_version, bool)
        or schema_version != 1
        or not isinstance(state_id, int)
        or isinstance(state_id, bool)
        or state_id != 519
    ):
        raise ValueError("server action target must identify the pinned Minecraft 1.20.1 Glass state")
    return {**record, "position": tuple(position)}


def read_target_record(path: Path) -> dict[str, object] | None:
    if path.is_symlink():
        raise ValueError("server action target record must not be a symbolic link")
    if not path.exists():
        return None
    if not path.is_file() or path.stat().st_size > 1024:
        raise ValueError("server action target record must be a bounded regular file")
    return validate_target_record(json.loads(path.read_text(encoding="utf-8")))


def wait_for_target_record(path: Path, timeout: float) -> dict[str, object]:
    if path.parent.is_symlink() or not path.parent.is_dir():
        raise ValueError("server action target parent must be a regular directory")
    deadline = time.monotonic() + timeout
    while True:
        record = read_target_record(path)
        if record is not None:
            return record
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("server did not publish its exact prepared Glass target")
        time.sleep(min(0.01, remaining))


def select_prepared_glass_target(
    phase1,
    observations: list[tuple[str, object]],
    player_position: tuple[float, float, float],
    player_rotation: tuple[float, float],
    dimension: str,
    target: dict[str, object],
) -> dict[str, object] | None:
    position = target["position"]
    latest = None
    target_updates = 0
    for kind, observation in observations:
        update = phase1.decode_auto_player_action_observation(
            kind, observation, position, dimension
        )
        if update is not None:
            target_updates += 1
            latest = update
    if latest is None or latest.get("stateId") != target["stateId"]:
        return None
    distance = phase1.player_view_ray_block_intersection_distance(
        player_position,
        player_rotation,
        position,
        maximum_distance=phase1.M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE,
    )
    if distance is None:
        raise ValueError("server-prepared Glass is outside the Protocol 763 player's view ray")
    return {
        "position": position,
        "stateId": target["stateId"],
        "rayEntryDistance": distance,
        "candidateUpdateCount": target_updates,
        "source": "server-prepared-glass-baseline",
    }


def load_phase1_module():
    spec = importlib.util.spec_from_file_location(
        "m3_terminal_restart_phase1_protocol_client", PHASE1_SCRIPT
    )
    if spec is None or spec.loader is None:
        raise RuntimeError("cannot load the pinned Protocol 763 wire client")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target-position-file", type=Path, required=True)
    parser.add_argument("--target-timeout", type=float, required=True)
    args, phase1_arguments = parser.parse_known_args()
    if not 1 <= args.target_timeout <= 600:
        parser.error("target timeout must be between 1 and 600 seconds")
    if not phase1_arguments:
        parser.error("Protocol 763 phase1 client arguments are required")

    target_file = args.target_position_file.expanduser()
    phase1 = load_phase1_module()
    target = None

    def select_server_prepared_glass(
        observations,
        player_position,
        player_rotation,
        *,
        require_adjacent_pair=False,
        require_block_update=False,
        dimension="minecraft:overworld",
    ):
        nonlocal target
        if require_adjacent_pair or require_block_update:
            raise ValueError("terminal restart client only supports one exact Glass break action")
        if target is None:
            target = wait_for_target_record(target_file, args.target_timeout)
        selected = select_prepared_glass_target(
            phase1,
            observations,
            player_position,
            player_rotation,
            dimension,
            target,
        )
        if selected is not None:
            return selected
        return None

    phase1.select_m3_player_action_target_from_server_updates = select_server_prepared_glass
    sys.argv = [str(PHASE1_SCRIPT), *phase1_arguments]
    phase1.main()


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Run one Protocol 763 action against the server's exact durable Glass target."""

import argparse
import json
import sys
import time
import uuid
from collections.abc import Sequence
from pathlib import Path
from typing import TypedDict

from protocol763.chunk import Observation, observed_state
from protocol763.cli import main as run_client
from protocol763.hooks import Hooks
from protocol763.packets import BlockPos, BlockUpdate
from protocol763.view import Selection, SelectionRequest, ray_intersection_distance

GLASS_STATE_ID = 519
sys.dont_write_bytecode = True


class TargetRecord(TypedDict):
    schemaVersion: int
    worldId: str
    position: BlockPos
    stateId: int


def _is_int(value: object) -> bool:
    return type(value) is int


def validate_target_record(record: object) -> TargetRecord:
    if not isinstance(record, dict) or set(record) != TargetRecord.__required_keys__:
        raise ValueError("server action target record has an unexpected schema")
    world_id, position = record["worldId"], record["position"]
    if not isinstance(world_id, str) or str(uuid.UUID(world_id)) != world_id:
        raise ValueError("server action target record has a noncanonical world UUID")
    if not isinstance(position, list) or len(position) != 3 or not all(map(_is_int, position)):
        raise ValueError("server action target record has an invalid block position")
    version, state_id = record["schemaVersion"], record["stateId"]
    if not _is_int(version) or version != 1 or not _is_int(state_id) or state_id != GLASS_STATE_ID:
        raise ValueError("server action target must identify the pinned Minecraft 1.20.1 Glass state")
    x, y, z = position
    return {"schemaVersion": 1, "worldId": world_id, "position": (x, y, z), "stateId": GLASS_STATE_ID}


def read_target_record(path: Path) -> TargetRecord | None:
    if path.is_symlink():
        raise ValueError("server action target record must not be a symbolic link")
    if not path.exists():
        return None
    if not path.is_file() or path.stat().st_size > 1024:
        raise ValueError("server action target record must be a bounded regular file")
    return validate_target_record(json.loads(path.read_text(encoding="utf-8")))


def wait_for_target_record(path: Path, timeout: float) -> TargetRecord:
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
    observations: Sequence[Observation], request: SelectionRequest, target: TargetRecord
) -> Selection | None:
    """Select the prepared cell once the server reports Glass there, ignoring nearer solids."""
    position = target["position"]
    seen: list[BlockUpdate] = [
        update
        for observation in observations
        if (update := observed_state(observation, position, request.dimension)) is not None
    ]
    if not seen or seen[-1]["stateId"] != target["stateId"]:
        return None
    distance = ray_intersection_distance(request.view, position)
    if distance is None:
        raise ValueError("server-prepared Glass is outside the Protocol 763 player's view ray")
    return Selection(position, target["stateId"], distance, len(seen), "server-prepared-glass-baseline")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target-position-file", type=Path, required=True)
    parser.add_argument("--target-timeout", type=float, required=True)
    args, client_arguments = parser.parse_known_args()
    if not 1 <= args.target_timeout <= 600:
        parser.error("target timeout must be between 1 and 600 seconds")
    if not client_arguments:
        parser.error("Protocol 763 phase1 client arguments are required")
    target_file = args.target_position_file.expanduser()
    target: TargetRecord | None = None

    def select_server_prepared_glass(
        observations: Sequence[Observation], request: SelectionRequest
    ) -> Selection | None:
        nonlocal target
        if request.require_adjacent_pair or request.require_block_update:
            raise ValueError("terminal restart client only supports one exact Glass break action")
        if target is None:
            target = wait_for_target_record(target_file, args.target_timeout)
        return select_prepared_glass_target(observations, request, target)

    run_client(client_arguments, Hooks(select_target=select_server_prepared_glass))


if __name__ == "__main__":
    main()

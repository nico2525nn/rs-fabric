"""The server-published exact Glass cell that an automatic action must target and no other."""

import json
import time
import uuid
from collections.abc import Sequence
from pathlib import Path
from typing import TypedDict

from protocol763.chunk import Observation, observed_state
from protocol763.packets import BlockPos, BlockUpdate
from protocol763.view import Selection, SelectionRequest, ray_intersection_distance

GLASS_STATE_ID = 519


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


def select_prepared_target(
    observations: Sequence[Observation], request: SelectionRequest, target: TargetRecord
) -> Selection | None:
    """Select the prepared cell once the server reports Glass there; every other cell is refused."""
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

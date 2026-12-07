"""Server-authoritative view-ray geometry and action-target selection."""

import itertools
import math
from collections import defaultdict
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from typing import Protocol

from protocol763.chunk import Observation, SeenBlock, SeenChunk, observed_state
from protocol763.packets import BlockPos, BlockUpdate, Rotation, Vec3

M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE = 4.5
EYE_HEIGHT = 1.62
EPSILON = 1e-9


@dataclass(frozen=True)
class View:
    position: Vec3
    rotation: Rotation

    def __post_init__(self) -> None:
        if not all(map(math.isfinite, (*self.position, *self.rotation))):
            raise ValueError("M3 player view contains a non-finite position or angle")

    @property
    def eye(self) -> Vec3:
        x, y, z = self.position
        return (x, y + EYE_HEIGHT, z)

    @property
    def direction(self) -> Vec3:
        yaw, pitch = map(math.radians, self.rotation)
        return (-math.sin(yaw) * math.cos(pitch), -math.sin(pitch), math.cos(yaw) * math.cos(pitch))

    def point(self, distance: float) -> Vec3:
        (x, y, z), (dx, dy, dz) = self.eye, self.direction
        return (x + distance * dx, y + distance * dy, z + distance * dz)


def _check_distance(distance: float) -> None:
    if not 0.0 < distance <= 6.0:
        raise ValueError("M3 view-ray distance must be between zero and six blocks")


def target_from_view(view: View, distance: float = 0.7) -> BlockPos:
    _check_distance(distance)
    x, y, z = view.point(distance)
    return (math.floor(x), math.floor(y), math.floor(z))


def _slabs(view: View, block: BlockPos) -> list[tuple[float, float, int]]:
    """Per axis: ray entry distance, exit distance and step direction (0 when parallel)."""
    slabs = []
    for origin, direction, minimum in zip(view.eye, view.direction, block, strict=True):
        if abs(direction) < 1e-12:
            inside = minimum <= origin <= minimum + 1
            slabs.append((-math.inf, math.inf, 0) if inside else (math.inf, -math.inf, 0))
            continue
        first = (minimum - origin) / direction
        second = (minimum + 1 - origin) / direction
        slabs.append((min(first, second), max(first, second), 1 if direction > 0.0 else -1))
    return slabs


def ray_intersection_distance(
    view: View, block: BlockPos, maximum_distance: float = M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE
) -> float | None:
    """Distance at which the view ray enters a unit block cell, or `None` if it misses."""
    _check_distance(maximum_distance)
    slabs = _slabs(view, block)
    entry = max(0.0, *(slab[0] for slab in slabs))
    leave = min(maximum_distance, *(slab[1] for slab in slabs))
    return None if entry > leave else entry


def ray_block_positions(view: View, maximum_distance: float) -> list[BlockPos]:
    """Bounded voxel candidates crossed by the view ray, nearest first."""
    _check_distance(maximum_distance)
    samples = max(1, math.ceil(maximum_distance * 64))
    seen: dict[BlockPos, None] = {}
    for index in range(samples + 1):
        cells = []
        for coordinate in view.point(maximum_distance * index / samples):
            line = round(coordinate)
            on_line = math.isclose(coordinate, line, rel_tol=0.0, abs_tol=EPSILON)
            cells.append((line - 1, line) if on_line else (math.floor(coordinate),))
        seen.update(dict.fromkeys((x, y, z) for x, y, z in itertools.product(*cells)))
    return list(seen)


def adjacent_block_after_target(view: View, block: BlockPos) -> BlockPos:
    """The unique neighbouring cell reached when the view ray leaves `block`."""
    slabs = _slabs(view, block)
    ray_entry = max(slab[0] for slab in slabs)
    ray_exit = min(slab[1] for slab in slabs)
    if ray_entry < 0.0 or not math.isfinite(ray_exit) or ray_exit <= ray_entry + EPSILON:
        raise ValueError("M3 server view ray does not enter the target block from outside")
    exit_axes = [
        axis for axis, slab in enumerate(slabs) if math.isclose(slab[1], ray_exit, rel_tol=0.0, abs_tol=EPSILON)
    ]
    if len(exit_axes) != 1 or slabs[exit_axes[0]][2] == 0:
        raise ValueError("M3 server view ray exits the target block through an ambiguous edge")
    adjacent = list(block)
    adjacent[exit_axes[0]] += slabs[exit_axes[0]][2]
    return (adjacent[0], adjacent[1], adjacent[2])


@dataclass(frozen=True)
class Selection:
    position: BlockPos
    state_id: int
    ray_entry_distance: float
    candidate_count: int
    source: str


@dataclass(frozen=True)
class SelectionRequest:
    view: View
    require_adjacent_pair: bool = False
    require_block_update: bool = False
    dimension: str = "minecraft:overworld"


class SelectTarget(Protocol):
    def __call__(self, observations: Sequence[Observation], request: SelectionRequest) -> Selection | None: ...


def _ray_states(
    observations: Sequence[Observation], request: SelectionRequest, reach: float
) -> Iterable[tuple[bool, BlockUpdate]]:
    """Every (is a direct Block Update, state) pair the observations report along the ray."""
    by_chunk: dict[tuple[int, int], list[BlockPos]] = defaultdict(list)
    for position in ray_block_positions(request.view, reach):
        by_chunk[(position[0] // 16, position[2] // 16)].append(position)
    for observation in observations:
        match observation:
            case SeenBlock(update):
                yield True, update
            case SeenChunk(chunk, _):
                for position in by_chunk.get(chunk, ()):
                    if state := observed_state(observation, position, request.dimension):
                        yield False, state


def select_target(observations: Sequence[Observation], request: SelectionRequest) -> Selection | None:
    """Choose the nearest non-Air block that the server reported on its own view ray."""
    reach = 6.0 if request.require_adjacent_pair else M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE
    latest: dict[BlockPos, Selection] = {}
    directly_updated: set[BlockPos] = set()
    for direct, update in _ray_states(observations, request, reach):
        position, state_id = update["position"], update["stateId"]
        distance = ray_intersection_distance(request.view, position, reach)
        if distance is None:
            continue
        source = update.get("source", "block-update" if direct else "chunk-data")
        latest[position] = Selection(position, state_id, distance, 0, source)
        if direct:
            directly_updated.add(position)
    candidates = [
        found
        for found in latest.values()
        if found.state_id > 0 and (not request.require_block_update or found.position in directly_updated)
    ]
    if not candidates:
        return None
    nearest_distance = min(found.ray_entry_distance for found in candidates)
    nearest = [
        found
        for found in candidates
        if math.isclose(found.ray_entry_distance, nearest_distance, rel_tol=0.0, abs_tol=EPSILON)
    ]
    if len(nearest) != 1:
        return None
    selected = nearest[0]
    if request.require_adjacent_pair and not _has_farther_neighbour(selected, latest, request.view, reach):
        return None
    return Selection(
        selected.position, selected.state_id, selected.ray_entry_distance, len(candidates), selected.source
    )


def _has_farther_neighbour(selected: Selection, latest: dict[BlockPos, Selection], view: View, reach: float) -> bool:
    position = adjacent_block_after_target(view, selected.position)
    neighbour = latest.get(position)
    if neighbour is None or neighbour.state_id <= 0:
        return False
    distance = ray_intersection_distance(view, position, reach)
    return distance is not None and distance > selected.ray_entry_distance

"""Follow what the server says about the cells one player action targets."""

from dataclasses import dataclass, field

from protocol763.chunk import Observation, SeenBlock, SeenChunk, observed_state
from protocol763.hooks import Hooks
from protocol763.options import AdjacentSecond, Auto, Break, DisconnectBeforeStop, Place, SameCellSecond
from protocol763.packets import BlockPos, BlockUpdate, BlockUpdates
from protocol763.prepared import select_prepared_target
from protocol763.view import (
    M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE,
    SelectionRequest,
    View,
    ray_intersection_distance,
    target_from_view,
)

MAX_PENDING_AUTO_BLOCK_UPDATES = 16_384
MAX_PENDING_AUTO_ACTION_CHUNK_DATA_BYTES = 16 * 1024 * 1024
# 81 initial chunks plus a bounded number of block updates.
MAX_PENDING_AUTO_ACTION_OBSERVATIONS = 81 + 1024


@dataclass
class ActionTracker:
    spec: Break | Place
    dimension: str
    hooks: Hooks
    travelled: bool = True  # False while an expected dimension change is still outstanding
    target: BlockPos | None = None
    second_target: BlockPos | None = None
    updates: list[BlockUpdate] = field(default_factory=list)
    second_updates: list[BlockUpdate] = field(default_factory=list)
    observations: list[Observation] = field(default_factory=list)
    chunk_bytes: int = 0

    def __post_init__(self) -> None:
        if not isinstance(self.spec.target, Auto):
            self.target = self.spec.target

    @property
    def auto(self) -> bool:
        return isinstance(self.spec.target, Auto)

    @property
    def second(self) -> AdjacentSecond | SameCellSecond | None:
        return self.spec.second if isinstance(self.spec, Break) else None

    def block_updates(self, packet: BlockUpdates, view: View | None) -> None:
        if self.auto:
            for update in packet.updates:
                self._remember(SeenBlock(update), view)
        elif self.target is not None and (found := packet.at(self.target)):
            self.updates.append(found)

    def chunk(self, chunk: tuple[int, int], body: bytes, view: View | None) -> None:
        if self.auto:
            self._remember(SeenChunk(chunk, body), view)

    def moved(self, view: View, previous: View | None, flags: int) -> None:
        """The server placed the player: choose or re-choose the automatic target."""
        target = self.spec.target
        if not isinstance(target, Auto):
            return
        if isinstance(self.spec, Break) and previous is not None and previous != view:
            self._unresolve()
        if flags & 0b0001_1000:
            raise AssertionError("M3 view yaw and pitch must be absolute")
        if isinstance(self.spec, Break) and not target.forward:
            self._discover(view)
            return
        self.target = target_from_view(view, 1.7 if target.forward else 0.7)
        self.updates.clear()
        self.second_updates.clear()
        for observation in self.observations:
            self._apply(observation)

    def dimension_changed(self) -> None:
        """Observations are dimension-scoped; wait for fresh ones before choosing again."""
        self._unresolve()
        self.observations.clear()
        self.chunk_bytes = 0

    def ready(self) -> bool:
        needs_direct = isinstance(self.spec, Break) and isinstance(self.spec.end, DisconnectBeforeStop)
        solid = [update for update in self.updates if update["stateId"] != 0]
        if not solid or (needs_direct and all(update.get("source") != "block-update" for update in solid)):
            return False
        return self.second is None or any(update["stateId"] != 0 for update in self.second_updates)

    def _unresolve(self) -> None:
        self.target = None
        self.second_target = None
        self.updates.clear()
        self.second_updates.clear()

    def _remember(self, observation: Observation, view: View | None) -> None:
        if isinstance(observation, SeenBlock) and view is not None:
            reach = 6.0 if isinstance(self.second, AdjacentSecond) else M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE
            if ray_intersection_distance(view, observation.update["position"], reach) is None:
                return
        if len(self.observations) >= MAX_PENDING_AUTO_ACTION_OBSERVATIONS:
            raise ValueError("automatic M3 action observation buffer exceeded its packet bound")
        if isinstance(observation, SeenChunk):
            self.chunk_bytes += len(observation.body)
            if self.chunk_bytes > MAX_PENDING_AUTO_ACTION_CHUNK_DATA_BYTES:
                raise ValueError("automatic M3 action Chunk Data buffer exceeded its 16 MiB bound")
        self.observations.append(observation)
        self._apply(observation)
        if view is not None:
            self._discover(view)

    def _apply(self, observation: Observation) -> None:
        for cell, updates in ((self.target, self.updates), (self.second_target, self.second_updates)):
            if cell is not None and (found := observed_state(observation, cell, self.dimension)):
                updates.append(found)

    def _discover(self, view: View) -> None:
        if not isinstance(self.spec, Break) or self.target is not None or not self.travelled:
            return
        end = self.spec.end
        request = SelectionRequest(
            view,
            require_adjacent_pair=isinstance(self.second, AdjacentSecond),
            require_block_update=isinstance(end, DisconnectBeforeStop),
            dimension=self.dimension,
        )
        target = self.spec.target
        if isinstance(target, Auto) and target.prepared is not None:
            selected = select_prepared_target(self.observations, request, target.prepared())
        else:
            selected = self.hooks.select_target(self.observations, request)
        if selected is None:
            return
        self.target = selected.position
        match self.second:
            case SameCellSecond():
                self.second_target = selected.position
            case AdjacentSecond():
                self.second_target = self.hooks.adjacent_block(view, selected.position)
            case None:
                self.second_target = None
        self.updates.clear()
        self.second_updates.clear()
        for observation in self.observations:
            self._apply(observation)
        print(
            "M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE "
            f"position={self.target} state_id={selected.state_id} "
            f"ray_entry_distance={selected.ray_entry_distance:.6f} "
            f"candidate_update_count={selected.candidate_count} source={selected.source}",
            flush=True,
        )

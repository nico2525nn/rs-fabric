"""What one verified player session does, as discriminated unions.

Every cross-option rule lives here, so an incompatible combination fails before the client connects.
"""

import math
import re
from collections.abc import Callable, Iterable
from dataclasses import dataclass
from pathlib import Path
from typing import Literal

from protocol763.prepared import TargetRecord

from protocol763.packets import (
    FACES,
    PLAYER_ACTION_PACKET_ID,
    BlockPos,
    ExactItem,
    Face,
    InventoryExpectation,
    player_action_payload,
)
from protocol763.wire import (
    FRAGMENTATION_PROFILES,
    MAX_PROTOCOL_FRAME_BYTES,
    MAX_RESPONSE_PACKET_COUNT,
    encode_play_packet,
    encode_varint,
    protocol_string,
)

MAX_BLOCK_STATE_ID = 1_048_575
M3_BOOK_UPDATE_MAX_PAGES = 200
M3_BOOK_UPDATE_MAX_PAGE_CHARS = 8192
M3_QUEUE_MAX_FRAMES = 128


def _reject(*rules: tuple[object, str]) -> None:
    for broken, message in rules:
        if broken:
            raise ValueError(message)


def validate_offline_username(username: str) -> None:
    if not re.fullmatch(r"[A-Za-z0-9_]{1,16}", username):
        raise ValueError("offline username must contain 1–16 ASCII letters, digits, or underscores")


@dataclass(frozen=True)
class Auto:
    """Target the block on the server-authoritative view ray; `forward` takes the cell behind it.

    `prepared` loads the exact cell the server published. The target is then that cell and no other.
    """

    forward: bool = False
    prepared: Callable[[], TargetRecord] | None = None


type Target = BlockPos | Auto


@dataclass(frozen=True)
class Barrier:
    """The client writes `ready`, then waits for the runner to write `release`."""

    ready: Path
    release: Path


# How a break action ends. Exactly one applies.
@dataclass(frozen=True)
class Complete:
    pass


@dataclass(frozen=True)
class RejectDuplicateStart:
    pass


@dataclass(frozen=True)
class AbortHandoff:
    """Send a matched START/ABORT pair before the committed break."""


@dataclass(frozen=True)
class AbortBarrier:
    release: Path
    consumed: Path


@dataclass(frozen=True)
class DisconnectBeforeStop:
    pass


@dataclass(frozen=True)
class AbruptDisconnect:
    pass


@dataclass(frozen=True)
class DisconnectAfterStop:
    milliseconds: int

    def __post_init__(self) -> None:
        if not 1 <= self.milliseconds <= 30_000:
            raise ValueError("M3 client disconnect delay after STOP must be between 1 and 30000 milliseconds")


@dataclass(frozen=True)
class HandoffFailureDisconnect:
    pass


type FirstEnd = (
    Complete
    | RejectDuplicateStart
    | AbortHandoff
    | AbortBarrier
    | DisconnectBeforeStop
    | AbruptDisconnect
    | DisconnectAfterStop
)
type BreakEnd = FirstEnd | HandoffFailureDisconnect


@dataclass(frozen=True)
class SecondWait:
    """Wait for this empty file before the second break; `for_replan` only changes the log claim."""

    path: Path
    for_replan: bool = False


@dataclass(frozen=True)
class AdjacentSecond:
    wait: SecondWait | None = None
    stop_barrier: Barrier | None = None
    end: Complete | HandoffFailureDisconnect = Complete()

    def __post_init__(self) -> None:
        if self.wait is not None and self.wait.for_replan and self.stop_barrier is None:
            raise ValueError("M3 callback-replan barrier requires the second-action START/STOP barrier files")


@dataclass(frozen=True)
class SameCellSecond:
    """Break the Java-owned replacement at the same cell."""

    end: Complete | AbruptDisconnect = Complete()


type Second = AdjacentSecond | SameCellSecond


@dataclass(frozen=True)
class Break:
    target: Target
    initial_state: int | None = None  # None: use what the server reported
    final_state: int = 0
    hotbar_slot: int | None = None
    start_barrier: Barrier | None = None
    stop_barrier: Barrier | None = None
    end: FirstEnd = Complete()
    second: Second | None = None
    inventory_after: ExactItem | None = None

    def __post_init__(self) -> None:
        end, second = self.end, self.second
        prepared_target = isinstance(self.target, Auto) and self.target.prepared is not None
        needs_start = isinstance(end, AbortBarrier | DisconnectBeforeStop)
        isolated = needs_start or isinstance(end, RejectDuplicateStart | AbortHandoff)
        disconnects = isinstance(end, AbruptDisconnect | DisconnectAfterStop)
        no_stop_barrier = isinstance(end, RejectDuplicateStart | AbortBarrier | DisconnectBeforeStop)
        handoff_failure = isinstance(second, AdjacentSecond) and isinstance(second.end, HandoffFailureDisconnect)
        _reject(
            (self.initial_state is not None and self.initial_state <= 0, "M3 break initial state ID must be positive"),
            (
                not 0 <= self.final_state <= MAX_BLOCK_STATE_ID,
                "M3 player break final block-state ID is outside its bounded protocol range",
            ),
            (self.hotbar_slot is not None and not 0 <= self.hotbar_slot <= 8, "hotbar slot must be between 0 and 8"),
            (
                prepared_target and (isinstance(self.target, Auto) and (self.target.forward or second is not None)),
                "a server-prepared M3 target is one unforwarded break of the exact published cell",
            ),
            (second is not None and self.target != Auto(), "a second M3 break requires the automatic view target"),
            (
                isolated and (second is not None or self.inventory_after is not None),
                "this M3 break profile cannot be combined with another action or inventory expectation",
            ),
            (needs_start and self.start_barrier is None, "this M3 break profile requires the ready/release barrier"),
            (
                disconnects and (second is not None or self.start_barrier is not None),
                "an M3 client disconnect profile requires one isolated block break",
            ),
            (
                self.stop_barrier is not None and (second is not None or no_stop_barrier),
                "M3 START/STOP barrier requires one isolated block-break action",
            ),
            (
                self.start_barrier is not None
                and (isinstance(end, RejectDuplicateStart) or isinstance(second, SameCellSecond) or handoff_failure),
                "M3 player-action barrier requires a break without same-cell fallback or disconnect probes",
            ),
        )


@dataclass(frozen=True)
class Place:
    target: Target
    final_state: int
    slot_update_packet_id: int
    face: Face = "up"
    await_disconnect: bool = False

    def __post_init__(self) -> None:
        _reject(
            (not 0 < self.final_state <= MAX_BLOCK_STATE_ID, "M3 placement requires an exact positive final state ID"),
            (self.face not in FACES, "M3 placement face is outside the exact Protocol 763 Direction allowlist"),
            (
                not 0 <= self.slot_update_packet_id <= 255,
                "M3 placement requires the exact ScreenHandlerSlotUpdate packet ID",
            ),
        )


@dataclass(frozen=True)
class FrameOverflow:
    packets: int

    def __post_init__(self) -> None:
        if not 1 <= self.packets <= 1024:
            raise ValueError("M3 queue-overflow packet count must be between 1 and 1024")


@dataclass(frozen=True)
class ByteOverflow:
    """Cross only the byte bound of the Rust-to-Java queue with maximum-sized Book Updates."""

    packet_id: int
    byte_limit: int

    def __post_init__(self) -> None:
        self.frames()

    def frames(self) -> list[bytes]:
        """One Player Action followed by identical Book Updates."""
        if not 0 <= self.packet_id <= 0x7FFFFFFF:
            raise ValueError("M3 Book Update packet ID must be a nonnegative protocol VarInt")
        if not 1 <= self.byte_limit <= 128 * 1024 * 1024:
            raise ValueError("M3 packet queue byte limit must be between 1 and 128 MiB")
        action = encode_play_packet(PLAYER_ACTION_PACKET_ID, player_action_payload(1, (0, 80, 0), 1, 1), None)
        page = protocol_string("x" * M3_BOOK_UPDATE_MAX_PAGE_CHARS)
        payload = encode_varint(0) + encode_varint(M3_BOOK_UPDATE_MAX_PAGES) + page * M3_BOOK_UPDATE_MAX_PAGES
        book = encode_play_packet(self.packet_id, payload + b"\x00", None)
        if len(book) > MAX_PROTOCOL_FRAME_BYTES:
            raise ValueError("maximum Book Update exceeds the bounded Protocol 763 packet frame")
        count = (self.byte_limit - len(action)) // len(book) + 1
        if count <= 0 or count + 1 >= M3_QUEUE_MAX_FRAMES:
            raise ValueError("the advertised byte limit cannot be isolated below the queue frame limit")
        return [action, *([book] * count)]


type Overflow = FrameOverflow | ByteOverflow
type Action = Break | Place | Overflow


@dataclass(frozen=True)
class UntilDisconnect:
    pass


@dataclass(frozen=True)
class ForSeconds:
    seconds: float

    def __post_init__(self) -> None:
        if not math.isfinite(self.seconds) or not 0.0 <= self.seconds <= 30.0:
            raise ValueError("hold-open duration must be between zero and 30 seconds")


type Hold = UntilDisconnect | ForSeconds


@dataclass(frozen=True)
class ChunkState:
    position: BlockPos
    state_id: int


def _positions(states: Iterable[ChunkState]) -> list[BlockPos]:
    return [state.position for state in states]


@dataclass(frozen=True)
class Session:
    username: str = "Phase1Smoke"
    require_fixed_spawn: bool = True
    max_response_packet_count: int = MAX_RESPONSE_PACKET_COUNT
    allow_uncompressed: bool = False
    fragmentation: str | None = None
    dimension: str = "minecraft:overworld"
    expect_travel: bool = False  # require Respawn into the Nether, then the End
    block_update: BlockPos | Literal["auto"] | None = None
    second_block_update: BlockPos | None = None
    chunk_states: tuple[ChunkState, ...] = ()
    inventory: InventoryExpectation | None = None
    action: Action | None = None
    hold: Hold | None = None

    def __post_init__(self) -> None:
        validate_offline_username(self.username)
        action, hold = self.action, self.hold
        positions = _positions(self.chunk_states)
        record_empty = isinstance(self.inventory, ExactItem) and self.inventory.record_empty
        _reject(
            (
                self.fragmentation is not None and self.fragmentation not in FRAGMENTATION_PROFILES,
                f"unknown Protocol 763 fragmentation profile: {self.fragmentation}",
            ),
            (len(set(positions)) != len(positions), "chunk-state expectations must identify distinct block positions"),
            (
                self.second_block_update is not None
                and (self.block_update in (None, "auto") or self.second_block_update == self.block_update),
                "a second Block Update expectation requires a different exact first position",
            ),
            (
                record_empty and (self.inventory is None or isinstance(action, Break | Place)),
                "recording empty inventory updates cannot be combined with an M3 player action",
            ),
            (
                isinstance(action, Break) and action.inventory_after is not None and self.inventory is not None,
                "an after-action inventory expectation replaces the login inventory expectation",
            ),
            (
                isinstance(action, Break) and isinstance(hold, UntilDisconnect),
                "an M3 block break cannot be combined with hold-until-disconnect",
            ),
            (
                isinstance(action, Place) and not (isinstance(self.inventory, ExactItem) and self.inventory.count == 1),
                "M3 placement requires one exact initial Stone inventory contents packet",
            ),
            (
                isinstance(action, Place) and action.await_disconnect and hold not in (None, ForSeconds(0.0)),
                "M3 placement crash disconnect cannot be combined with a client hold",
            ),
            (
                isinstance(action, FrameOverflow | ByteOverflow) and not isinstance(hold, UntilDisconnect),
                "M3 queue-overflow packets require --hold-open-until-disconnect",
            ),
        )

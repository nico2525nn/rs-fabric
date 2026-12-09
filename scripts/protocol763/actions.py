"""The real player actions: block break (with its fault profiles) and block placement."""

import select
import time
from collections import Counter, deque
from collections.abc import Sequence
from dataclasses import dataclass, field
from pathlib import Path

from protocol763.options import (
    MAX_BLOCK_STATE_ID,
    AbortBarrier,
    AbortHandoff,
    AbruptDisconnect,
    Barrier,
    BreakEnd,
    Complete,
    DisconnectAfterStop,
    DisconnectBeforeStop,
    HandoffFailureDisconnect,
    Place,
    RejectDuplicateStart,
)
from protocol763.packets import (
    FACES,
    KEEP_ALIVE_PACKET_ID,
    PLAYER_ACTION_PACKET_ID,
    PLAYER_ACTION_RESPONSE_PACKET_ID,
    PLAYER_INTERACT_BLOCK_PACKET_ID,
    TELEPORT_CONFIRM_PACKET_ID,
    UPDATE_SELECTED_SLOT_PACKET_ID,
    ActionAck,
    AllEmpty,
    BlockPos,
    BlockUpdate,
    BlockUpdates,
    Disconnect,
    ExactItem,
    KeepAlive,
    PositionSync,
    Vec3,
    decode_block_updates,
    decode_empty_player_slot_update,
    decode_inventory_contents,
    parse_clientbound,
    player_action_payload,
    player_interact_block_payload,
    selected_hotbar_slot_payload,
)
from protocol763.wire import (
    KEEP_ALIVE_RESPONSE_PACKET_ID,
    MAX_PROTOCOL_FRAME_BYTES,
    MAX_RESPONSE_PACKET_COUNT,
    Body,
    Budget,
    Connection,
    Report,
    decode_frame,
    decode_varint,
    encode_varint,
)

M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS = 1.75
MAX_RETAINED_PACKET_DIAGNOSTICS = 64
ABORT, START, STOP = 1, 0, 2
FACE_UP = 1


def _log(message: str) -> None:
    print(message, flush=True)


def require_within_reach(target: BlockPos, spawn: Vec3, what: str) -> None:
    eye = (spawn[0], spawn[1] + 1.62, spawn[2])
    if sum((cell + 0.5 - origin) ** 2 for cell, origin in zip(target, eye, strict=True)) > 36.0:
        raise ValueError(f"M3 {what} {target} is outside the six-block server reach from {spawn}")


def resolve_initial_state_id(requested: int | None, observed: Sequence[BlockUpdate]) -> int:
    if requested is not None:
        if requested <= 0:
            raise ValueError("M3 player break initial state ID must be a positive integer or auto")
        return requested
    states = [update["stateId"] for update in observed if update["stateId"] > 0]
    if not states:
        raise ValueError("M3 client did not observe a non-Air target state before the break")
    return states[-1]


def resolve_sequential_initial_state_id(
    requested: int | None, observed: Sequence[BlockUpdate], first_state_id: int
) -> int:
    state_id = resolve_initial_state_id(requested, observed)
    if not observed or observed[-1]["stateId"] != state_id:
        raise ValueError(
            "M3 client must still observe the exact prepared state at the sequential target before breaking it: "
            f"expected_state_id={state_id} updates={list(observed[-8:])}"
        )
    if state_id != first_state_id:
        raise ValueError(
            "M3 sequential player-action target does not match the first prepared state: "
            f"first_state_id={first_state_id} second_state_id={state_id}"
        )
    return state_id


def resolve_fallback_initial_state_id(observed: Sequence[BlockUpdate], first_state_id: int) -> int:
    if not observed:
        raise ValueError(
            "M3 fallback action requires a different non-Air block first; no post-handoff target update was observed"
        )
    state_id = observed[-1]["stateId"]
    if state_id <= 0 or state_id == first_state_id:
        raise ValueError(
            "M3 fallback action requires the same target to change to a different non-Air block first: "
            f"first_state_id={first_state_id} updates={list(observed[-8:])}"
        )
    return state_id


def final_state_is_accepted(expected: int, observed: int, initial: int, *, allow_java_fallback: bool = False) -> bool:
    if observed == expected:
        return True
    return allow_java_fallback and expected == 0 and observed > 0 and observed != initial


def _read_before(conn: Connection, deadline: float, ceiling: float) -> Body | None:
    """One packet, or `None` when this slice of the wait times out."""
    conn.sock.settimeout(min(ceiling, max(0.01, deadline - time.monotonic())))
    try:
        return conn.read()
    except TimeoutError:
        return None


def _answer_keep_alive(conn: Connection, packet: KeepAlive) -> None:
    conn.send(KEEP_ALIVE_RESPONSE_PACKET_ID, packet.keep_alive_id)


@dataclass(frozen=True)
class BreakRequest:
    position: BlockPos
    spawn: Vec3
    initial_state: int
    initial_updates: Sequence[BlockUpdate]
    timeout: float
    max_packets: int = MAX_RESPONSE_PACKET_COUNT
    final_state: int = 0
    end: BreakEnd = Complete()
    hotbar_slot: int | None = None
    sequence_start: int = 1
    additional_positions: tuple[BlockPos, ...] = ()
    inventory: ExactItem | None = None
    initial_block_id: str = "minecraft:glass"
    allow_java_fallback_state: bool = False
    start_barrier: Barrier | None = None
    stop_barrier: Barrier | None = None

    def __post_init__(self) -> None:
        if self.initial_state <= 0:
            raise ValueError("M3 player break requires the server's exact non-air initial block-state ID")
        if not 0 <= self.final_state <= MAX_BLOCK_STATE_ID:
            raise ValueError("M3 player break final block-state ID is outside its bounded protocol range")
        if not 1 <= self.sequence_start <= (1 << 31) - 5:
            raise ValueError("M3 player break action sequence start is outside the bounded Protocol 763 range")
        if self.position in self.additional_positions:
            raise ValueError("M3 additional player-action targets must be distinct integer block positions")
        if not self.initial_updates or self.initial_updates[-1]["stateId"] != self.initial_state:
            raise ValueError(
                "M3 client must observe the exact prepared block state as its last target update before breaking it: "
                f"expected={self.initial_state} updates={list(self.initial_updates[-8:])}"
            )
        require_within_reach(self.position, self.spawn, "player break target")
        self._check_barrier_files()

    def _check_barrier_files(self) -> None:
        paths: list[Path] = []
        for barrier in (self.start_barrier, self.stop_barrier):
            if barrier is not None:
                paths += [barrier.ready, barrier.release]
        if isinstance(self.end, AbortBarrier):
            paths += [self.end.release, self.end.consumed]
        if len(set(paths)) != len(paths) or any(path.exists() or path.is_symlink() for path in paths):
            raise ValueError("M3 player-action barrier files must be distinct and new")


@dataclass(frozen=True)
class BreakOutcome:
    report: Report
    packets: int
    post_stop_updates: list[BlockUpdate] = field(default_factory=list)
    additional_updates: dict[BlockPos, list[BlockUpdate]] = field(default_factory=dict)
    inventory_updates: list[Report] = field(default_factory=list)
    final_state: int | None = None
    abrupt_disconnect: bool = False
    handoff_failure_disconnect: bool = False


def _write_barrier_ready(path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    staged = path.with_name(f"{path.name}.tmp")
    if staged.exists() or staged.is_symlink():
        raise ValueError("M3 player-action barrier ready staging path must be new")
    staged.write_text("ready\n", encoding="ascii")
    staged.replace(path)


def _barrier_file_says(path: Path, word: str) -> bool:
    """Whether the runner has written this barrier file; a wrong file is an error."""
    if path.is_symlink():
        raise ValueError(f"M3 barrier file cannot be a symlink: {path}")
    if not path.exists():
        return False
    if not path.is_file() or path.read_text(encoding="ascii") != f"{word}\n":
        raise ValueError(f"M3 barrier file must contain exactly '{word}\\n': {path}")
    return True


class _StartBarrier:
    """Service live Play packets without blocking until the runner releases START."""

    def __init__(self, conn: Connection, request: BreakRequest, release: Path) -> None:
        self.conn, self.request, self.release = conn, request, release
        self.buffer = bytearray()
        self.budget = Budget(request.max_packets)
        self.keep_alives = 0

    def wait(self) -> Report:
        deadline = time.monotonic() + self.request.timeout
        while True:
            ready = self.release.exists()
            if ready and self.release.is_symlink():
                raise ValueError("M3 player-action barrier release cannot be a symlink")
            remaining = deadline - time.monotonic()
            if remaining <= 0 and not ready:
                raise TimeoutError(
                    f"M3 player-action barrier was not released within {self.request.timeout:g}s: {self.release}"
                )
            drained = ready and not self.buffer
            if not drained and remaining <= 0:
                raise TimeoutError("M3 player-action barrier did not finish reading a Protocol 763 frame in time")
            if not self._receive(0 if drained else min(0.05, remaining)) and drained:
                break
        if not _barrier_file_says(self.release, "release"):
            raise ValueError("M3 player-action barrier release must be a valid regular file")
        return {"keepAliveResponses": self.keep_alives, "packetsObserved": self.budget.packets}

    def _receive(self, wait: float) -> bool:
        try:
            readable = select.select([self.conn.sock], [], [], wait)[0]
        except InterruptedError:
            return True
        if not readable:
            return False
        chunk = self.conn.sock.recv(65_536)
        if not chunk:
            raise ConnectionError("server closed the player session while waiting at the START barrier")
        self.buffer.extend(chunk)
        if len(self.buffer) > MAX_PROTOCOL_FRAME_BYTES + 65_541:
            raise ValueError("M3 player-action barrier receive buffer exceeded its frame bound")
        while (body := self._next_frame()) is not None:
            self._handle(body)
        return True

    def _next_frame(self) -> Body | None:
        try:
            length, header = decode_varint(self.buffer)
        except EOFError:
            return None
        if length < 0 or length > MAX_PROTOCOL_FRAME_BYTES:
            raise ValueError("M3 player-action barrier received an out-of-bounds Protocol 763 frame")
        if len(self.buffer) < header + length:
            return None
        wire = bytes(self.buffer[header : header + length])
        del self.buffer[: header + length]
        frame = decode_frame(wire, compression=self.conn.threshold is not None, allow_set_compression=False)
        assert isinstance(frame, Body)
        return frame

    def _handle(self, body: Body) -> None:
        self.budget.count(len(body.data))
        match parse_clientbound(body):
            case KeepAlive() as packet:
                _answer_keep_alive(self.conn, packet)
                self.keep_alives += 1
            case PositionSync(teleport_id=teleport_id):
                self.conn.send(TELEPORT_CONFIRM_PACKET_ID, encode_varint(teleport_id))
            case BlockUpdates(updates):
                changed = [
                    update
                    for update in updates
                    if update["position"] == self.request.position
                    and update["stateId"] != self.request.initial_state
                ]
                if changed:
                    raise ValueError(
                        "M3 target changed before the synchronized START barrier was released: "
                        f"expected_state_id={self.request.initial_state} updates={changed[-8:]}"
                    )
            case Disconnect():
                raise ConnectionError("server sent Disconnect while the M3 START barrier was active")
            case _:
                pass


class _BlockBreak:
    def __init__(self, conn: Connection, request: BreakRequest) -> None:
        self.conn, self.request = conn, request
        first = request.sequence_start
        handoff = isinstance(request.end, AbortHandoff)
        self.unmatched_abort = first
        self.canceled_start = first + 1 if handoff else None
        self.canceled_abort = first + 2 if handoff else None
        self.start = first + (3 if handoff else 1)
        self.stop = self.start + 1
        self.budget = Budget(request.max_packets)
        self.start_barrier: Report = {"keepAliveResponses": 0, "packetsObserved": 0}
        self.stop_sent = False
        self.abort_sent = False
        self.started_at = 0.0
        self.stop_sent_at = 0.0
        self.acks: set[int] = set()
        self.keep_alive_ns: list[int] = []
        self.keep_alives: list[Report] = []
        self.pre_stop: list[BlockUpdate] = []
        self.post_stop: list[BlockUpdate] = []
        self.post_abort: list[BlockUpdate] = []
        self.post_stop_samples: deque[BlockUpdate] = deque(maxlen=MAX_RETAINED_PACKET_DIAGNOSTICS)
        self.additional: dict[BlockPos, list[BlockUpdate]] = {cell: [] for cell in request.additional_positions}
        self.inventory: list[Report] = []
        self.packet_ids: Counter[int] = Counter()

    def run(self) -> BreakOutcome:
        self._prepare()
        if isinstance(self.request.end, RejectDuplicateStart):
            return self._reject_duplicate_start()
        return self._exchange()

    def _send_action(self, action: int, sequence: int) -> None:
        payload = player_action_payload(action, self.request.position, FACE_UP, sequence)
        self.conn.send(PLAYER_ACTION_PACKET_ID, payload)

    def _prepare(self) -> None:
        request = self.request
        if request.hotbar_slot is not None:
            self.conn.send(UPDATE_SELECTED_SLOT_PACKET_ID, selected_hotbar_slot_payload(request.hotbar_slot))
            _log(
                f"M3_CLIENT_HOTBAR_SLOT_SELECTED slot={request.hotbar_slot} "
                f"packet_id={UPDATE_SELECTED_SLOT_PACKET_ID} exact_protocol=true"
            )
        if (barrier := request.start_barrier) is not None:
            _write_barrier_ready(barrier.ready)
            _log(f"M3_PLAYER_BREAK_BARRIER_READY path={barrier.ready}")
            self.start_barrier = _StartBarrier(self.conn, request, barrier.release).wait()
            _log(f"M3_PLAYER_BREAK_BARRIER_RELEASED path={barrier.release}")

    def _send_opening(self) -> None:
        position = self.request.position
        self._send_action(ABORT, self.unmatched_abort)
        if self.canceled_start is not None and self.canceled_abort is not None:
            self._send_action(START, self.canceled_start)
            self._send_action(ABORT, self.canceled_abort)
            _log(
                "M3_PLAYER_BLOCK_BREAK_ACKNOWLEDGED_ABORT_HANDOFF_SENT "
                f"position={position} start_sequence={self.canceled_start} "
                f"abort_sequence={self.canceled_abort} transaction_probe_expected=true"
            )
        self._send_action(START, self.start)
        self.started_at = time.monotonic()
        if (barrier := self.request.stop_barrier) is not None:
            _write_barrier_ready(barrier.ready)
            _log(
                "M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_READY "
                f"position={position} start_sequence={self.start} stop_sequence={self.stop}"
            )

    def _exchange(self) -> BreakOutcome:
        self._send_opening()
        deadline = self.started_at + self.request.timeout
        while time.monotonic() < deadline:
            if finished := self._advance():
                return finished
            try:
                body = _read_before(self.conn, deadline, 0.1)
            except (ConnectionResetError, EOFError):
                if closed := self._server_closed():
                    return closed
                raise
            if body is None:
                continue
            self._handle(body)
            if self._complete():
                break
        self.conn.sock.settimeout(self.request.timeout)
        return self._finish()

    def _advance(self) -> BreakOutcome | None:
        """Send whatever the profile owes now; return an outcome when the profile ends client-side."""
        match self.request.end:
            case AbortBarrier(release, consumed):
                return self._advance_abort(release, consumed)
            case DisconnectBeforeStop():
                return None
            case end:
                self._maybe_send_stop()
                if (
                    isinstance(end, DisconnectAfterStop)
                    and self.stop_sent
                    and time.monotonic() - self.stop_sent_at >= end.milliseconds / 1000
                ):
                    return self._client_disconnect(end.milliseconds)
                return None

    def _advance_abort(self, release: Path, consumed: Path) -> BreakOutcome | None:
        position = self.request.position
        if not self.abort_sent and _barrier_file_says(release, "release"):
            self._send_action(ABORT, self.stop)
            self.abort_sent = True
            _log(
                "M3_PLAYER_BLOCK_BREAK_ABORT_SENT "
                f"position={position} start_sequence={self.start} abort_sequence={self.stop}"
            )
        if not (self.abort_sent and _barrier_file_says(consumed, "consumed") and {self.start, self.stop} <= self.acks):
            return None
        report: Report = {
            "position": list(position),
            "startSequence": self.start,
            "abortSequence": self.stop,
            "startSent": True,
            "stopSent": False,
            "abortSent": True,
            "abortConsumed": True,
            "acknowledgedSequences": sorted(self.acks),
            "initialBlockUpdates": list(self.request.initial_updates),
            "postAbortBlockUpdates": self.post_abort,
            "expectedInitialStateId": self.request.initial_state,
            "packetsObserved": self.budget.packets,
        }
        _log(
            "M3_PLAYER_BLOCK_BREAK_ABORT_CONSUMED_AND_PROMOTED "
            f"position={position} start_sequence={self.start} abort_sequence={self.stop} "
            f"start_ack=true abort_ack=true packets={self.budget.packets}"
        )
        return BreakOutcome(report, self.budget.packets)

    def _maybe_send_stop(self) -> None:
        if self.stop_sent or time.monotonic() - self.started_at < M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS:
            return
        if (barrier := self.request.stop_barrier) is not None:
            if not _barrier_file_says(barrier.release, "release"):
                return
            _log(
                "M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_RELEASED "
                f"position={self.request.position} start_sequence={self.start} stop_sequence={self.stop}"
            )
        self._send_action(STOP, self.stop)
        self.stop_sent = True
        if isinstance(self.request.end, DisconnectAfterStop):
            self.stop_sent_at = time.monotonic()

    def _handle(self, body: Body) -> None:
        self.budget.count(len(body.data))
        self.packet_ids[body.packet_id] += 1
        match parse_clientbound(body):
            case KeepAlive() as packet:
                _answer_keep_alive(self.conn, packet)
                now = time.monotonic_ns()
                self.keep_alive_ns.append(now)
                keep_alive_id = int.from_bytes(packet.keep_alive_id, "big", signed=True)
                self.keep_alives.append({"id": keep_alive_id, "monotonicNs": now})
            case ActionAck(sequence):
                if sequence not in range(self.request.sequence_start, self.stop + 1):
                    raise ValueError(f"invalid M3 player-action acknowledgement sequence={sequence}")
                self.acks.add(sequence)
            case BlockUpdates(updates):
                self._record(updates)
            case _:
                self._record_inventory(body)

    def _record(self, updates: Sequence[BlockUpdate]) -> None:
        position = self.request.position
        if self.abort_sent:
            self.post_abort.extend(update for update in updates if update["position"] == position)
        elif self.stop_sent:
            self.post_stop_samples.extend(updates)
        else:
            self.pre_stop.extend(updates)
        for update in updates:
            if self.stop_sent and update["position"] == position:
                self.post_stop.append(update)
            if update["position"] in self.additional:
                self.additional[update["position"]].append(update)

    def _record_inventory(self, body: Body) -> None:
        if self.request.inventory is None:
            return
        found = decode_inventory_contents(body.data, self.request.inventory)
        if found is None:
            return
        self.inventory.append(found)
        if len(self.inventory) > 1:
            raise ValueError("M3 player-action callback sent the exact inventory contents packet more than once")

    def _final_state_ok(self) -> bool:
        return bool(self.post_stop) and final_state_is_accepted(
            self.request.final_state,
            self.post_stop[-1]["stateId"],
            self.request.initial_state,
            allow_java_fallback=self.request.allow_java_fallback_state,
        )

    def _complete(self) -> bool:
        return (
            self.stop_sent
            and {self.start, self.stop} <= self.acks
            and self._final_state_ok()
            and (self.request.inventory is None or len(self.inventory) == 1)
        )

    def _finish(self) -> BreakOutcome:
        position = self.request.position
        if self.abort_sent:
            raise TimeoutError(
                "M3 owner ABORT did not receive both action acknowledgements after Java consumption: "
                f"ack_sequences={sorted(self.acks)} packets_observed={self.budget.packets}"
            )
        if not self.stop_sent or not {self.start, self.stop} <= self.acks:
            raise TimeoutError(
                "M3 player break did not receive both START and STOP Java acknowledgements: "
                f"stop_sent={self.stop_sent} ack_sequences={sorted(self.acks)}"
            )
        if not self._final_state_ok():
            raise TimeoutError(
                f"the Java-owned world did not send the expected final Block Update after STOP for M3 break target "
                f"{position}: expected_state_id={self.request.final_state} updates={self.post_stop[-8:]} "
                f"packets_observed={self.budget.packets} packet_ids={dict(self.packet_ids)} "
                f"other_post_stop_block_updates={list(self.post_stop_samples)}"
            )
        if (inventory := self.request.inventory) is not None and len(self.inventory) != 1:
            raise TimeoutError(
                "the M3 callback did not send exactly one expected player inventory packet after STOP: "
                f"packet_id={inventory.packet_id} item_id={inventory.item_id} "
                f"count={inventory.count} observations={len(self.inventory)}"
            )
        return self._completed()

    def _sequences(self) -> Report:
        return {
            "position": list(self.request.position),
            "unmatchedAbortSequence": self.unmatched_abort,
            "startSequence": self.start,
            "stopSequence": self.stop,
            "unpairedAbortSent": True,
            "acknowledgedAbortHandoff": self.canceled_start is not None,
            "canceledStartSequence": self.canceled_start,
            "canceledAbortSequence": self.canceled_abort,
        }

    def _glass_seen(self) -> bool:
        return any(update["stateId"] == self.request.initial_state for update in self.request.initial_updates)

    def _post_stop_report(self) -> Report:
        return {
            "expectedInitialStateId": self.request.initial_state,
            "expectedFinalStateId": self.request.final_state,
            "postStopBlockUpdates": self.post_stop,
            "blockUpdates": self.post_stop,
            "postStopObservedBlockUpdates": list(self.post_stop_samples),
        }

    def _additional_report(self) -> list[Report]:
        return [{"position": list(cell), "updates": updates} for cell, updates in self.additional.items()]

    def _completed(self) -> BreakOutcome:
        request, position = self.request, self.request.position
        final_state = self.post_stop[-1]["stateId"]
        glass = request.initial_block_id == "minecraft:glass"
        report: Report = {
            **self._sequences(),
            "acknowledgedSequences": sorted(self.acks),
            "initialBlockUpdates": list(request.initial_updates),
            "glassUpdateObserved": glass and self._glass_seen(),
            "initialBlockId": request.initial_block_id,
            **self._post_stop_report(),
            "finalStateId": final_state,
            "packetsObserved": self.budget.packets,
            "keepAliveResponseMonotonicNs": self.keep_alive_ns,
            "keepAliveResponses": self.keep_alives,
            "inventoryUpdates": self.inventory,
            "additionalBlockUpdates": self._additional_report(),
        }
        _log(f"M3_PLAYER_BLOCK_BREAK_KEEPALIVE responses={len(self.keep_alives)}")
        _log(
            "M3_PLAYER_BLOCK_BREAK_OK "
            f"position={position} "
            f"{'glass_update' if glass else 'baseline_update'}={self._glass_seen()} "
            f"initial_state_id={request.initial_state} "
            "unpaired_abort_sent=True "
            f"acknowledged_abort_handoff={self.canceled_start is not None} "
            f"start_ack={self.start in self.acks} "
            f"stop_ack={self.stop in self.acks} "
            f"sequence_start={request.sequence_start} sequence_end={self.stop} "
            f"ack_sequences={','.join(map(str, sorted(self.acks)))} "
            f"air_update={final_state == 0} "
            f"final_state_id={final_state} packets={self.budget.packets}"
        )
        return BreakOutcome(
            report,
            self.budget.packets,
            self.post_stop,
            self.additional,
            self.inventory,
            final_state,
        )

    def _interrupted(self) -> Report:
        """The report shared by every profile that ends after STOP without a final state."""
        return {
            **self._sequences(),
            "stopSent": True,
            "acknowledgedSequences": sorted(self.acks),
            "initialBlockUpdates": list(self.request.initial_updates),
            "glassUpdateObserved": self._glass_seen(),
            **self._post_stop_report(),
        }

    def _interrupted_outcome(self, report: Report, *, abrupt: bool = False, handoff: bool = False) -> BreakOutcome:
        report["additionalBlockUpdates"] = self._additional_report()
        return BreakOutcome(
            report,
            self.budget.packets,
            self.post_stop,
            self.additional,
            abrupt_disconnect=abrupt,
            handoff_failure_disconnect=handoff,
        )

    def _ack_summary(self) -> str:
        return f"start_ack={self.start in self.acks} stop_ack={self.stop in self.acks}"

    def _client_disconnect(self, milliseconds: int) -> BreakOutcome:
        report: Report = {
            **self._interrupted(),
            "finalStateId": None,
            "packetsObserved": self.budget.packets,
            "abruptDisconnect": True,
            "clientInitiatedDisconnect": True,
        }
        self.conn.sock.close()
        _log(
            "M3_PLAYER_BLOCK_BREAK_CLIENT_DISCONNECT_AFTER_STOP "
            f"position={self.request.position} initial_state_id={self.request.initial_state} "
            f"unpaired_abort_sent=True start_sent=True stop_sent=True {self._ack_summary()} "
            f"wait_after_stop_ms={milliseconds} packets={self.budget.packets}"
        )
        return self._interrupted_outcome(report, abrupt=True)

    def _server_closed(self) -> BreakOutcome | None:
        """The outcome this profile expects from a server close, or `None` if it expects none."""
        match self.request.end:
            case DisconnectBeforeStop():
                return self._closed_before_stop()
            case HandoffFailureDisconnect() if self.stop_sent:
                return self._handoff_failure()
            case AbruptDisconnect() if self.stop_sent:
                return self._crashed()
            case _:
                return None

    def _closed_before_stop(self) -> BreakOutcome:
        request, position = self.request, self.request.position
        changed = [
            update
            for update in self.pre_stop
            if update["position"] == position and update["stateId"] != request.initial_state
        ]
        if changed:
            raise ValueError(f"overlapping M3 START changed its target before STOP: updates={changed[-8:]}")
        report: Report = {
            "position": list(position),
            "startSequence": self.start,
            "stopSequence": self.stop,
            "startSent": True,
            "stopSent": False,
            "serverClosed": True,
            "acknowledgedSequences": sorted(self.acks),
            "initialBlockUpdates": list(request.initial_updates),
            "preStopBlockUpdates": self.pre_stop,
            "targetUnchanged": True,
            "expectedInitialStateId": request.initial_state,
            "packetsObserved": self.budget.packets,
            "startBarrier": self.start_barrier,
        }
        _log(
            "M3_PLAYER_BLOCK_BREAK_OVERLAP_FAIL_CLOSED_BEFORE_STOP "
            f"position={position} start_sequence={self.start} stop_sent=false "
            f"initial_state_id={request.initial_state} changed_target_updates=0 "
            f"server_closed=true packets={self.budget.packets}"
        )
        return BreakOutcome(report, self.budget.packets)

    def _handoff_failure(self) -> BreakOutcome:
        report: Report = {
            **self._interrupted(),
            "finalStateId": None,
            "packetsObserved": self.budget.packets,
            "handoffFailureDisconnect": True,
        }
        _log(
            "RS_FABRIC_M3_PLAYER_BLOCK_BREAK_HANDOFF_FAILURE_DISCONNECT "
            f"position={self.request.position} initial_state_id={self.request.initial_state} "
            f"start_sent=True stop_sent=True {self._ack_summary()} "
            f"final_state_update_observed={bool(self.post_stop)} "
            f"packets={self.budget.packets}"
        )
        return self._interrupted_outcome(report, handoff=True)

    def _crashed(self) -> BreakOutcome:
        report: Report = {**self._interrupted(), "packetsObserved": self.budget.packets, "abruptDisconnect": True}
        _log(
            "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT "
            f"position={self.request.position} glass_update={self._glass_seen()} "
            f"initial_state_id={self.request.initial_state} unpaired_abort_sent=True "
            f"start_sent=True stop_sent=True {self._ack_summary()} "
            f"packets={self.budget.packets}"
        )
        return self._interrupted_outcome(report, abrupt=True)

    def _reject_duplicate_start(self) -> BreakOutcome:
        request, position = self.request, self.request.position
        first, duplicate = request.sequence_start, request.sequence_start + 1
        frames = [
            self.conn.encode(PLAYER_ACTION_PACKET_ID, player_action_payload(START, position, FACE_UP, sequence))
            for sequence in (first, duplicate)
        ]
        self.conn.sock.sendall(b"".join(frames))
        _log(
            "M3_PLAYER_BLOCK_BREAK_DUPLICATE_START_SENT "
            f"position={position} first_sequence={first} duplicate_sequence={duplicate} coalesced_write=true"
        )
        target_updates = self._await_duplicate_rejection(first, duplicate)
        changed = [update for update in target_updates if update["stateId"] != request.initial_state]
        if duplicate in self.acks:
            raise ValueError("the Java-owned player session acknowledged the duplicate M3 START that Rust must reject")
        if changed:
            raise ValueError(
                "the duplicate M3 START changed the prepared Java-owned target before fail-closed shutdown: "
                f"updates={changed[-8:]}"
            )
        report: Report = {
            "position": list(position),
            "firstStartSequence": first,
            "duplicateStartSequence": duplicate,
            "duplicateStartRejected": True,
            "serverClosed": True,
            "acknowledgedSequences": sorted(self.acks),
            "targetUpdates": target_updates,
            "targetUnchanged": True,
            "packetsObserved": self.budget.packets,
        }
        _log(
            "M3_PLAYER_BLOCK_BREAK_DUPLICATE_START_REJECTED "
            f"position={position} initial_state_id={request.initial_state} "
            f"first_sequence={first} duplicate_sequence={duplicate} "
            f"duplicate_ack=false target_unchanged=true server_closed=true "
            f"coalesced_write=true packets={self.budget.packets}"
        )
        return BreakOutcome(report, self.budget.packets)

    def _await_duplicate_rejection(self, first: int, duplicate: int) -> list[BlockUpdate]:
        """Wait for the server to close the session; return what it said about the target."""
        deadline = time.monotonic() + self.request.timeout
        updates: list[BlockUpdate] = []
        while time.monotonic() < deadline:
            try:
                body = _read_before(self.conn, deadline, 0.1)
            except (ConnectionResetError, EOFError):
                return updates
            if body is None:
                continue
            self.budget.count(len(body.data))
            match parse_clientbound(body):
                case KeepAlive() as packet:
                    _answer_keep_alive(self.conn, packet)
                case ActionAck(sequence):
                    if sequence not in (first, duplicate):
                        raise ValueError("invalid M3 duplicate-start action acknowledgement")
                    self.acks.add(sequence)
                case BlockUpdates() as packet:
                    if found := packet.at(self.request.position):
                        updates.append(found)
                case _:
                    pass
        raise TimeoutError(
            "M3 duplicate START was not rejected by closing the player session within the bounded wait"
        )


def perform_block_break(conn: Connection, request: BreakRequest) -> BreakOutcome:
    return _BlockBreak(conn, request).run()


@dataclass(frozen=True)
class StateWait:
    """A server-authored non-Air replacement of `previous` expected at one cell."""

    position: BlockPos
    previous: int
    timeout: float
    max_packets: int = MAX_RESPONSE_PACKET_COUNT


def wait_for_state_transition(conn: Connection, wait: StateWait) -> list[BlockUpdate]:
    position, previous = wait.position, wait.previous
    deadline = time.monotonic() + wait.timeout
    updates: list[BlockUpdate] = []
    budget = Budget(wait.max_packets)
    while time.monotonic() < deadline:
        body = _read_before(conn, deadline, wait.timeout)
        if body is None:
            continue
        budget.count(len(body.data))
        match parse_clientbound(body):
            case KeepAlive() as packet:
                _answer_keep_alive(conn, packet)
            case BlockUpdates() as packet:
                if not (update := packet.at(position)):
                    continue
                updates.append(update)
                if update["stateId"] > 0 and update["stateId"] != previous:
                    conn.sock.settimeout(wait.timeout)
                    _log(
                        "M3_PLAYER_BLOCK_FALLBACK_BASELINE_OBSERVED "
                        f"position={position} previous_state_id={previous} "
                        f"state_id={update['stateId']} packets={budget.packets}"
                    )
                    return updates
            case _:
                pass
    conn.sock.settimeout(wait.timeout)
    raise TimeoutError(
        "the Java-owned callback did not send a different non-Air state for the exact fallback target "
        f"within {wait.timeout:g}s: position={position} previous_state_id={previous} updates={updates[-8:]}"
    )


@dataclass(frozen=True)
class PlaceRequest:
    place: Place
    support: BlockPos
    spawn: Vec3
    initial_updates: Sequence[BlockUpdate]
    initial_inventory: Sequence[Report]
    stone: ExactItem
    timeout: float
    max_packets: int = MAX_RESPONSE_PACKET_COUNT
    sequence: int = 1

    def __post_init__(self) -> None:
        stone = self.stone.item_id
        if not any(item.get("itemId") == stone and item.get("itemCount") == 1 for item in self.initial_inventory):
            raise ValueError("Protocol 763 client did not receive exactly one Stone before placement")
        if not any(update["stateId"] > 0 for update in self.initial_updates):
            raise ValueError("Protocol 763 client did not observe the prepared non-Air placement support")
        require_within_reach(self.support, self.spawn, "placement support")

    @property
    def target(self) -> BlockPos:
        normal = FACES[self.place.face][1]
        x, y, z = self.support
        return (x + normal[0], y + normal[1], z + normal[2])


class _Placement:
    def __init__(self, conn: Connection, request: PlaceRequest) -> None:
        self.conn, self.request = conn, request
        self.budget = Budget(request.max_packets)
        self.acks: set[int] = set()
        self.block_updates: list[BlockUpdate] = []
        self.inventory: list[Report] = []
        self.keep_alive_ns: list[int] = []

    def run(self) -> Report:
        request, place = self.request, self.request.place
        payload = player_interact_block_payload(request.support, place.face, request.sequence)
        self.conn.send(PLAYER_INTERACT_BLOCK_PACKET_ID, payload)
        _log(
            "M3_CLIENT_BLOCK_PLACEMENT_SENT "
            f"packet_id={PLAYER_INTERACT_BLOCK_PACKET_ID} support={request.support} face={place.face} "
            f"target={request.target} sequence={request.sequence} main_hand=true inside_block=false"
        )
        deadline = time.monotonic() + request.timeout
        while time.monotonic() < deadline:
            self.conn.sock.settimeout(max(0.001, deadline - time.monotonic()))
            try:
                body = self.conn.read()
            except TimeoutError:
                break
            except (EOFError, ConnectionResetError):
                if not place.await_disconnect:
                    raise
                return self._crash_disconnect()
            self._handle(body)
            if self._placed():
                break
        return self._finish()

    def _handle(self, body: Body) -> None:
        self.budget.count(len(body.data))
        slot_packet = self.request.place.slot_update_packet_id
        if self.request.place.await_disconnect and body.packet_id != KEEP_ALIVE_PACKET_ID:
            self._reject_receipt(body)
        match parse_clientbound(body):
            case KeepAlive() as packet:
                self.keep_alive_ns.append(time.monotonic_ns())
                _answer_keep_alive(self.conn, packet)
            case ActionAck(sequence):
                if sequence == self.request.sequence:
                    self.acks.add(sequence)
            case BlockUpdates() as packet:
                if found := packet.at(self.request.target):
                    self.block_updates.append(found)
            case _:
                pass
        for found_inventory in (
            decode_empty_player_slot_update(body.data, slot_packet),
            decode_inventory_contents(body.data, AllEmpty(self.request.stone.packet_id)),
        ):
            if found_inventory is not None:
                self.inventory.append(found_inventory)

    def _reject_receipt(self, body: Body) -> None:
        """In the crash profile nothing durability-gated may arrive before the disconnect."""
        if body.packet_id in (PLAYER_ACTION_RESPONSE_PACKET_ID, self.request.place.slot_update_packet_id):
            raise ValueError(
                "M3 placement crash profile received a durability-gated action or inventory packet "
                f"before disconnect: packet_id={body.packet_id}"
            )
        if body.packet_id == self.request.stone.packet_id:
            raise ValueError("M3 placement crash profile received an InventoryS2CPacket before disconnect")
        for update in decode_block_updates(body.data):
            if update["position"] == self.request.target:
                raise ValueError(f"M3 placement crash profile received a target Block Update first: {update}")

    def _stone_placed(self) -> bool:
        return bool(self.block_updates) and self.block_updates[-1]["stateId"] == self.request.place.final_state

    def _stone_consumed(self) -> bool:
        return len(self.inventory) == 1 and bool(self.inventory[0].get("allEmpty"))

    def _placed(self) -> bool:
        return self.request.sequence in self.acks and self._stone_placed() and self._stone_consumed()

    def _report(self) -> Report:
        return {
            "support": list(self.request.support),
            "target": list(self.request.target),
            "face": self.request.place.face,
            "sequence": self.request.sequence,
            "acknowledgedSequences": sorted(self.acks),
            "blockUpdates": self.block_updates,
            "inventoryUpdates": self.inventory,
            "packetsObserved": self.budget.packets,
            "keepAliveResponseMonotonicNs": self.keep_alive_ns,
        }

    def _crash_disconnect(self) -> Report:
        _log(
            "M3_CLIENT_PLACEMENT_CRASH_DISCONNECT observed=true sequence_ack=false "
            "target_block_update=false inventory_update=false durability_receipt=false"
        )
        report = self._report()
        report.update(acknowledgedSequences=[], blockUpdates=[], inventoryUpdates=[], crashDisconnectObserved=True)
        return report

    def _finish(self) -> Report:
        request, place = self.request, self.request.place
        if place.await_disconnect:
            raise TimeoutError(
                "M3 placement crash profile did not observe the forced Java process disconnect; "
                f"packets={self.budget.packets} acknowledgements={sorted(self.acks)} "
                f"block_updates={self.block_updates[-4:]} inventory_updates={self.inventory[-4:]}"
            )
        if request.sequence not in self.acks:
            raise TimeoutError(
                f"M3 placement did not receive the exact Vanilla sequence acknowledgement {request.sequence}: "
                f"acknowledgements={sorted(self.acks)}"
            )
        if not self._stone_placed():
            raise TimeoutError(
                "the Java-owned world did not send the exact placed Stone Block Update: "
                f"target={request.target} expected_state_id={place.final_state} updates={self.block_updates[-8:]}"
            )
        if not self._stone_consumed():
            raise TimeoutError(
                "Vanilla did not send exactly one empty selected-hotbar inventory update after placement: "
                f"slot_packet_id={place.slot_update_packet_id} inventory_packet_id={request.stone.packet_id} "
                f"updates={self.inventory[-8:]}"
            )
        _log(
            "M3_PLAYER_BLOCK_PLACEMENT_OK "
            f"support={request.support} target={request.target} face={place.face} sequence={request.sequence} "
            f"stone_state_id={place.final_state} vanilla_ack=true stone_update=true "
            f"stone_consumed=true packets={self.budget.packets}"
        )
        return self._report()


def perform_block_placement(conn: Connection, request: PlaceRequest) -> Report:
    return _Placement(conn, request).run()

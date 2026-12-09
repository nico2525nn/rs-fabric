"""Status, then one verified login: chunks, expectations, the player action and holds."""

import hashlib
import json
import math
import socket
import time
from collections import Counter
from dataclasses import dataclass, field
from pathlib import Path

from protocol763.actions import (
    BreakOutcome,
    BreakRequest,
    PlaceRequest,
    StateWait,
    perform_block_break,
    perform_block_placement,
    resolve_fallback_initial_state_id,
    resolve_initial_state_id,
    resolve_sequential_initial_state_id,
    wait_for_state_transition,
)
from protocol763.chunk import decode_chunk_target_block_state
from protocol763.hooks import Hooks
from protocol763.options import (
    AdjacentSecond,
    Break,
    ByteOverflow,
    ForSeconds,
    FrameOverflow,
    HandoffFailureDisconnect,
    Place,
    SameCellSecond,
    SecondWait,
    Session,
    UntilDisconnect,
)
from protocol763.packets import (
    CLIENT_SETTINGS_PACKET_ID,
    LOGIN_PLUGIN_RESPONSE_PACKET_ID,
    PLAYER_ACTION_PACKET_ID,
    TELEPORT_CONFIRM_PACKET_ID,
    BlockPos,
    BlockUpdate,
    BlockUpdates,
    ChunkData,
    ExactItem,
    GameJoin,
    KeepAlive,
    LoginPluginRequest,
    LoginSuccess,
    PositionSync,
    Respawn,
    client_settings_payload,
    decode_inventory_contents,
    decode_player_respawn_dimension,
    parse_clientbound,
    player_action_payload,
)
from protocol763.tracker import MAX_PENDING_AUTO_BLOCK_UPDATES, ActionTracker
from protocol763.view import View, target_from_view
from protocol763.wire import (
    KEEP_ALIVE_RESPONSE_PACKET_ID,
    MAX_DECOMPRESSED_PACKET_BYTES,
    MAX_PROTOCOL_FRAME_BYTES,
    Body,
    Budget,
    Connection,
    Frame,
    Report,
    SetCompression,
    decode_varint,
    encode_varint,
    handshake,
    login_start,
    packet,
    read_exact,
    read_socket_varint,
    send_fragmented_protocol_frames,
    validate_probe_timeout,
)

MAX_RETAINED_PACKET_DIAGNOSTICS = 64
CLIENT_VIEW_DISTANCE = 2
MINIMUM_CHUNKS = 49
FIXED_SPAWN = (0.5, 64.0, 0.5)
TRAVEL_DIMENSIONS = ("minecraft:the_nether", "minecraft:the_end")


def _log(message: str) -> None:
    print(message, flush=True)


def _require(condition: object, message: str) -> None:
    if not condition:
        raise AssertionError(message)


def verify_status(host: str, port: int, timeout: float) -> Report:
    validate_probe_timeout(timeout)
    request = packet(encode_varint(0))
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        # Deliberately coalesce handshake and status request into one TCP write.
        sock.sendall(handshake(host, port, 1) + request)
        frame = read_exact(sock, read_socket_varint(sock))
    packet_id, offset = decode_varint(frame)
    size, offset = decode_varint(frame, offset)
    if size < 0 or size > MAX_PROTOCOL_FRAME_BYTES or size != len(frame) - offset:
        raise ValueError("invalid status JSON length")
    status: Report = json.loads(frame[offset:])
    _require(packet_id == 0, f"unexpected status packet {packet_id}")
    version = status["version"]
    _require(isinstance(version, dict) and version["name"] == "1.20.1" and version["protocol"] == 763, f"{status}")
    _log("STATUS_OK version=1.20.1 protocol=763")
    return status


def expected_chunks_around(position: tuple[float, float, float]) -> set[tuple[int, int]]:
    center_x = math.floor(position[0]) // 16
    center_z = math.floor(position[2]) // 16
    return {(center_x + x, center_z + z) for x in range(-4, 5) for z in range(-4, 5) if x * x + z * z <= 16}


def wait_for_server_close(conn: Connection, timeout: float) -> None:
    """Keep a verified play session alive until the server closes it."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            body = conn.read()
        except TimeoutError:
            continue
        except (ConnectionResetError, EOFError):
            return
        if isinstance(received := parse_clientbound(body), KeepAlive):
            conn.send(KEEP_ALIVE_RESPONSE_PACKET_ID, received.keep_alive_id)
    raise TimeoutError(f"server did not close the verified player session within {timeout:g} seconds")


def hold_open_and_answer_keepalives(conn: Connection, duration: float) -> tuple[int, int]:
    """Hold for `duration`; return (keep-alives answered, other packets)."""
    deadline = time.monotonic() + duration
    keep_alives = others = 0
    while (remaining := deadline - time.monotonic()) > 0:
        # A short per-read timeout would drop a partially read frame and desynchronize the stream.
        conn.sock.settimeout(remaining)
        try:
            body = conn.read()
        except TimeoutError:
            continue
        except (ConnectionResetError, EOFError) as error:
            raise ConnectionError("server closed the verified player session during its bounded hold") from error
        if isinstance(received := parse_clientbound(body), KeepAlive):
            conn.send(KEEP_ALIVE_RESPONSE_PACKET_ID, received.keep_alive_id)
            keep_alives += 1
        else:
            others += 1
    return keep_alives, others


@dataclass
class _Login:
    """Everything observed from Login Start until the expectations are met."""

    conn: Connection
    session: Session
    timeout: float
    tracker: ActionTracker | None
    view: View | None = None
    login_complete: bool = False
    settings_sent: bool = False
    compression_packets: int = 0
    compressed_packets: int = 0
    keep_alive_responses: int = 0
    packet_counts: Counter[int] = field(default_factory=Counter)
    packets: list[tuple[int, int | None, int | None]] = field(default_factory=list)
    plugin_requests: list[Report] = field(default_factory=list)
    chunks: list[tuple[int, int]] = field(default_factory=list)
    chunk_hashes: list[Report] = field(default_factory=list)
    chunk_states: list[tuple[BlockPos, Report]] = field(default_factory=list)
    watched: BlockPos | None = None
    block_updates: list[dict[str, object]] = field(default_factory=list)
    second_block_updates: list[BlockUpdate] = field(default_factory=list)
    pending_block_updates: list[BlockUpdate] = field(default_factory=list)
    inventory: list[Report] = field(default_factory=list)
    respawns: list[str] = field(default_factory=list)
    inventory_window_open: bool = False

    def __post_init__(self) -> None:
        if self.session.block_update != "auto":
            self.watched = self.session.block_update
        self.budget = Budget(self.session.max_response_packet_count)
        if self.tracker is not None:
            self.tracker.travelled = not self.session.expect_travel

    @property
    def _records_empty_inventory(self) -> bool:
        return isinstance(self.session.inventory, ExactItem) and self.session.inventory.record_empty

    def run(self) -> None:
        started = time.monotonic()
        deadline = started + self.timeout
        while time.monotonic() < deadline:
            try:
                if self._records_empty_inventory:
                    self.conn.sock.settimeout(max(0.001, min(self.timeout, deadline - time.monotonic())))
                frame = self.conn.read_frame(allow_set_compression=not self.login_complete)
            except TimeoutError:
                break
            self._receive(frame)
            if not self._ready():
                continue
            if not self._records_empty_inventory:
                break
            if not self.inventory_window_open:
                # Read one complete extra window so later empty syncs are recorded too.
                self.inventory_window_open = True
                deadline = min(started + 2 * self.timeout, time.monotonic() + self.timeout)

    def _receive(self, frame: Frame) -> None:
        match frame:
            case SetCompression(threshold):
                self._note(3, None, threshold)
                if threshold < 0 or threshold > MAX_DECOMPRESSED_PACKET_BYTES:
                    raise ValueError("invalid Set Compression threshold")
                self.conn.threshold = threshold
                self.compression_packets += 1
                self.budget.count(len(encode_varint(3) + encode_varint(threshold)))
            case Body():
                self._note(frame.packet_id, len(frame.data), None)
                self.compressed_packets += frame.compressed
                self.budget.count(len(frame.data), chunk=frame.packet_id == 36)
                self._handle(frame)

    def _note(self, packet_id: int, size: int | None, threshold: int | None) -> None:
        self.packet_counts[packet_id] += 1
        if len(self.packets) < MAX_RETAINED_PACKET_DIAGNOSTICS:
            self.packets.append((packet_id, size, threshold))

    def _handle(self, body: Body) -> None:
        received = parse_clientbound(body, login_complete=self.login_complete)
        if isinstance(received, Respawn) and self.session.expect_travel:
            self._respawned(body)
        self._watch_inventory(body)
        match received:
            case LoginPluginRequest():
                self._decline(received)
            case LoginSuccess():
                self.login_complete = True
            case BlockUpdates():
                self._watch(received)
                if self.tracker is not None:
                    self.tracker.block_updates(received, self.view)
            case ChunkData(chunk):
                self._chunk(chunk, body.data)
            case GameJoin() if not self.settings_sent:
                self.conn.send(CLIENT_SETTINGS_PACKET_ID, client_settings_payload(CLIENT_VIEW_DISTANCE))
                self.settings_sent = True
            case PositionSync():
                self._positioned(received)
            case KeepAlive(keep_alive_id):
                self.conn.send(KEEP_ALIVE_RESPONSE_PACKET_ID, keep_alive_id)
                self.keep_alive_responses += 1
            case _:
                pass

    def _watch_inventory(self, body: Body) -> None:
        expected = self.session.inventory
        if expected is not None and (found := decode_inventory_contents(body.data, expected)):
            self.inventory.append(found)

    def _decline(self, request: LoginPluginRequest) -> None:
        self.plugin_requests.append(
            {
                "messageId": request.message_id,
                "channel": request.channel,
                "payloadBytes": request.payload_bytes,
                "clientResponse": "successful=false",
            }
        )
        self.conn.send(LOGIN_PLUGIN_RESPONSE_PACKET_ID, encode_varint(request.message_id) + b"\x00")
        _log(f"LOGIN_PLUGIN_REQUEST_DECLINED message_id={request.message_id} channel={request.channel}")

    def _respawned(self, body: Body) -> None:
        dimension_type, dimension = decode_player_respawn_dimension(body.data)
        index = len(self.respawns)
        expected = TRAVEL_DIMENSIONS[index] if index < len(TRAVEL_DIMENSIONS) else "none"
        if dimension != expected:
            raise ValueError(
                "Protocol 763 Respawn dimension did not match the admitted travel sequence: "
                f"index={index} observed={dimension} expected={expected}"
            )
        self.respawns.append(dimension)
        if self.tracker is not None:
            self.tracker.travelled = tuple(self.respawns) == TRAVEL_DIMENSIONS
            if self.tracker.auto:
                self.view = None
                self.tracker.dimension_changed()
        _log(f"PLAYER_RESPAWN_DIMENSION_OBSERVED index={index} dimension={dimension} dimension_type={dimension_type}")

    def _watch(self, received: BlockUpdates) -> None:
        if self.session.block_update == "auto":
            for update in received.updates:
                if len(self.pending_block_updates) >= MAX_PENDING_AUTO_BLOCK_UPDATES:
                    raise ValueError("automatic Block Update target discovery exceeded its bounded pre-spawn buffer")
                self.pending_block_updates.append(update)
                if update["position"] == self.watched:
                    self.block_updates.append(dict(update))
        elif self.watched is not None and (found := received.at(self.watched)):
            self.block_updates.append(dict(found))
        second = self.session.second_block_update
        if second is not None and (found := received.at(second)):
            self.second_block_updates.append(found)

    def _chunk(self, chunk: tuple[int, int], body: bytes) -> None:
        self.chunks.append(chunk)
        digest = hashlib.sha256(body).hexdigest()
        self.chunk_hashes.append({"x": chunk[0], "z": chunk[1], "sha256": digest})
        if self.tracker is not None:
            self.tracker.chunk(chunk, body, self.view)
        for expected in self.session.chunk_states:
            position = expected.position
            if chunk != (position[0] // 16, position[2] // 16):
                continue
            state_id = decode_chunk_target_block_state(body, position, self.session.dimension)
            if state_id != expected.state_id:
                raise ValueError(
                    "target block state in Protocol 763 Chunk Data did not match: "
                    f"position={position} observed={state_id} expected={expected.state_id}"
                )
            report: Report = {
                "position": list(position),
                "chunk": list(chunk),
                "stateId": state_id,
                "packetBodySha256": digest,
            }
            self.chunk_states.append((position, report))
            _log(
                "BLOCK_STATE_IN_CHUNK_RECEIVED "
                f"position={position} state_id={state_id} chunk={chunk} observations={len(self.chunk_states)}"
            )

    def _positioned(self, sync: PositionSync) -> None:
        previous, self.view = self.view, View(sync.position, sync.rotation)
        _require(not sync.flags & 0b0000_0010, "spawn Y must be absolute")
        if self.session.block_update == "auto":
            self.watched = target_from_view(self.view)
            self.block_updates = [
                {"packetId": update["packetId"], "stateId": update["stateId"]}
                for update in self.pending_block_updates
                if update["position"] == self.watched
            ]
        if self.tracker is not None:
            self.tracker.moved(self.view, previous, sync.flags)
        self.conn.send(TELEPORT_CONFIRM_PACKET_ID, encode_varint(sync.teleport_id))

    def _inventory_satisfied(self) -> bool:
        match self.session.inventory:
            case None:
                return True
            case ExactItem(record_empty=True):
                return any(not update.get("allEmpty") for update in self.inventory)
            case _:
                return bool(self.inventory)

    def _compression_satisfied(self) -> bool:
        return self.session.allow_uncompressed or bool(self.compression_packets and self.compressed_packets)

    def _ready(self) -> bool:
        return bool(
            self.packet_counts[2]
            and self.packet_counts[40]
            and len(self.chunks) >= MINIMUM_CHUNKS
            and (not self.session.chunk_states or len(self.chunk_states) == len(self.session.chunk_states))
            and self.packet_counts[35]
            and self._compression_satisfied()
            and self.keep_alive_responses
            and (not self.session.expect_travel or tuple(self.respawns) == TRAVEL_DIMENSIONS)
            and self.view is not None
            and self.settings_sent
            and (self.watched is None or self.block_updates)
            and (self.session.second_block_update is None or self.second_block_updates)
            and self._inventory_satisfied()
            and (self.tracker is None or self.tracker.ready())
        )

    def verify(self) -> View:
        """Name the first missing expectation; return the server-authoritative spawn view."""
        counts = self.packet_counts
        _require(counts[2], f"Login Success missing; packets={self.packets[:12]}")
        _require(counts[40], f"Game Join missing; packets={self.packets[:20]}")
        _require(counts[36], f"Chunk Data missing; packets={self.packets[:40]}")
        self._verify_chunk_states()
        _require(counts[35], f"Keep Alive missing; packets={self.packets[:40]}")
        self._verify_transport()
        self._verify_observations()
        self._verify_action_target()
        _require(self.view is not None, "invalid server-authoritative spawn position=None")
        assert self.view is not None
        return self.view

    def _verify_chunk_states(self) -> None:
        expected = [state.position for state in self.session.chunk_states]
        if not expected:
            return
        observed = [position for position, _report in self.chunk_states]
        _require(
            sorted(observed) == sorted(expected),
            "the expected block Chunk Data readbacks were not received exactly once; "
            f"expected={expected} observed={sorted(observed)} packet_counts={dict(self.packet_counts)}",
        )
        self.chunk_states.sort(key=lambda entry: expected.index(entry[0]))

    def _verify_transport(self) -> None:
        if self.session.allow_uncompressed:
            _require(not self.compression_packets, "uncompressed transport unexpectedly received Set Compression")
            _require(not self.compressed_packets, "uncompressed transport unexpectedly received a compressed frame")
        else:
            _require(self.compression_packets, "Set Compression missing")
            _require(self.compressed_packets, "no compressed packet frame received")
        _require(self.keep_alive_responses, "no Keep Alive response sent")
        _require(
            not self.session.expect_travel or tuple(self.respawns) == TRAVEL_DIMENSIONS,
            "the exact Protocol 763 dimension-travel Respawn sequence was not received: "
            f"observed={self.respawns} expected={TRAVEL_DIMENSIONS} packet_counts={dict(self.packet_counts)}",
        )
        _require(self.settings_sent, "Client Information packet was not accepted for Game Join")

    def _verify_observations(self) -> None:
        counts = dict(self.packet_counts)
        session = self.session
        _require(
            self.watched is None or self.block_updates,
            f"no live Block Update for {self.watched} reached the Protocol 763 client; packet_counts={counts}",
        )
        _require(
            session.second_block_update is None or self.second_block_updates,
            f"no live Block Update for second position {session.second_block_update} reached the "
            f"Protocol 763 client; packet_counts={counts}",
        )
        match session.inventory:
            case ExactItem(item_id=item_id, count=count):
                _require(
                    any(not update.get("allEmpty") for update in self.inventory),
                    "no exact persisted ItemStack reached the Protocol 763 client; "
                    f"item_id={item_id} count={count} packet_counts={counts}",
                )
            case None:
                pass
            case empty:
                _require(
                    self.inventory and all(update.get("allEmpty") for update in self.inventory),
                    "no exact empty player inventory packet reached the Protocol 763 client; "
                    f"packet_id={empty.packet_id} packet_counts={counts}",
                )

    def _verify_action_target(self) -> None:
        tracker = self.tracker
        if tracker is None:
            return
        _require(
            tracker.second is None or tracker.target is not None,
            "the sequential M3 client did not receive a non-Air server Block Update on its authoritative view ray",
        )
        _require(
            any(update["stateId"] != 0 for update in tracker.updates),
            "Java did not send or include the prepared non-Air target state in Chunk Data for the Protocol 763 "
            f"player at {tracker.target or 'auto'}; updates={tracker.updates[-8:]}",
        )


@dataclass
class _Actions:
    """The player action of a verified login."""

    login: _Login
    tracker: ActionTracker
    spawn: tuple[float, float, float]
    hooks: Hooks
    reports: list[Report] = field(default_factory=list)
    fallback_updates: list[BlockUpdate] = field(default_factory=list)

    @property
    def _target(self) -> BlockPos:
        assert self.tracker.target is not None
        return self.tracker.target

    def run(self) -> None:
        match self.tracker.spec:
            case Break() as spec:
                self._break(spec)
            case Place() as spec:
                self._place(spec)

    def _place(self, spec: Place) -> None:
        stone = self.login.session.inventory
        assert isinstance(stone, ExactItem)
        request = PlaceRequest(
            spec,
            self._target,
            self.spawn,
            self.tracker.updates,
            self.login.inventory,
            stone,
            self.login.timeout,
            self.login.session.max_response_packet_count,
        )
        report = perform_block_placement(self.login.conn, request)
        found = report["inventoryUpdates"]
        assert isinstance(found, list)
        self.login.inventory.extend(found)
        self.reports.append(report)

    def _perform(self, request: BreakRequest) -> BreakOutcome:
        self.hooks.before_break(self.login.conn, request.position, request.spawn)
        outcome = perform_block_break(self.login.conn, request)
        self.reports.append(outcome.report)
        return outcome

    def _break(self, spec: Break) -> None:
        tracker, session = self.tracker, self.login.session
        initial = resolve_initial_state_id(spec.initial_state, tracker.updates)
        adjacent = isinstance(spec.second, AdjacentSecond) and tracker.second_target is not None
        first = self._perform(
            BreakRequest(
                self._target,
                self.spawn,
                initial,
                tracker.updates,
                self.login.timeout,
                session.max_response_packet_count,
                final_state=spec.final_state,
                end=spec.end,
                hotbar_slot=spec.hotbar_slot,
                additional_positions=(tracker.second_target,) if adjacent and tracker.second_target else (),
                inventory=spec.inventory_after,
                allow_java_fallback_state=isinstance(spec.second, SameCellSecond),
                start_barrier=spec.start_barrier,
                stop_barrier=spec.stop_barrier,
            )
        )
        self.login.inventory.extend(first.inventory_updates)
        match spec.second:
            case SameCellSecond() as second:
                self._second_same_cell(spec, second, initial, first)
            case AdjacentSecond() as second_adjacent:
                self._second_adjacent(spec, second_adjacent, initial, first)
            case None:
                pass

    def _fallback_baseline(self, initial: int, first: BreakOutcome) -> tuple[list[BlockUpdate], int]:
        target = self.tracker.second_target
        assert target is not None
        try:
            state = resolve_fallback_initial_state_id(first.post_stop_updates, initial)
        except ValueError:
            wait = StateWait(target, initial, self.login.timeout, self.login.session.max_response_packet_count)
            updates = wait_for_state_transition(self.login.conn, wait)
            return updates, resolve_fallback_initial_state_id(updates, initial)
        _log(
            "M3_PLAYER_BLOCK_FALLBACK_BASELINE_OBSERVED "
            f"position={target} previous_state_id={initial} state_id={state} packets={first.packets}"
        )
        return list(first.post_stop_updates), state

    def _second_same_cell(self, spec: Break, second: SameCellSecond, initial: int, first: BreakOutcome) -> None:
        target = self.tracker.second_target
        assert target is not None
        self.tracker.second_updates.clear()
        updates, state = self._fallback_baseline(initial, first)
        self.fallback_updates = updates
        outcome = self._perform(
            BreakRequest(
                target,
                self.spawn,
                state,
                updates,
                self.login.timeout,
                self.login.session.max_response_packet_count,
                final_state=spec.final_state,
                end=second.end,
                hotbar_slot=spec.hotbar_slot,
                sequence_start=4,
                initial_block_id="minecraft:gold_block",
            )
        )
        prefix = f"position={self._target} initial_state_ids={initial},{state} "
        if outcome.abrupt_disconnect:
            _log(
                f"M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_CRASHED actions_started=2 {prefix}"
                "same_connection=true sequence_ranges=1-3,4-6 crash_after_second_stop=true"
            )
        else:
            _log(
                f"M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_OK actions=2 {prefix}"
                f"final_state_ids={first.final_state},{outcome.final_state} "
                "same_connection=true sequence_ranges=1-3,4-6 state_transition_observed=true"
            )

    def _second_adjacent(self, spec: Break, second: AdjacentSecond, initial: int, first: BreakOutcome) -> None:
        target = self.tracker.second_target
        assert target is not None
        updates = [*self.tracker.second_updates, *first.additional_updates.get(target, [])]
        state = resolve_sequential_initial_state_id(spec.initial_state, updates, initial)
        if second.wait is not None:
            _wait_for_second_action(second.wait, self.login.timeout)
        outcome = self._perform(
            BreakRequest(
                target,
                self.spawn,
                state,
                updates,
                self.login.timeout,
                self.login.session.max_response_packet_count,
                final_state=spec.final_state,
                end=second.end,
                sequence_start=4,
                stop_barrier=second.stop_barrier,
            )
        )
        failed = isinstance(second.end, HandoffFailureDisconnect) and outcome.handoff_failure_disconnect
        _log(
            "M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK actions=2 "
            f"first={self._target} second={target} "
            f"final_state_ids={first.final_state} "
            f"second_final_state_id={outcome.final_state} "
            f"second_handoff_failure_disconnect={str(failed).lower()} "
            "same_connection=true sequence_ranges=1-3,4-6"
        )


def _wait_for_second_action(wait: SecondWait, timeout: float) -> None:
    path: Path = wait.path
    deadline = time.monotonic() + timeout
    while not path.exists():
        if path.is_symlink():
            raise ValueError("M3 second-action barrier cannot be a symlink")
        if time.monotonic() >= deadline:
            raise TimeoutError(
                f"M3 second-action callback-registration barrier was not released within {timeout:g}s: {path}"
            )
        time.sleep(0.01)
    if path.is_symlink() or not path.is_file() or path.stat().st_size != 0:
        raise ValueError("M3 second-action barrier must be an empty regular file")
    claim = (
        "first_action_rust_committed=true callback_registered=false"
        if wait.for_replan
        else "callback_registered_after_first_rust_action=true"
    )
    _log(f"M3_PLAYER_BREAK_SECOND_ACTION_BARRIER_RELEASED {claim}")


def _send_overflow(conn: Connection, overflow: FrameOverflow | ByteOverflow) -> None:
    match overflow:
        case FrameOverflow(packets):
            burst = b"".join(
                conn.encode(PLAYER_ACTION_PACKET_ID, player_action_payload(1, (0, 80, 0), 1, sequence))
                for sequence in range(1, packets + 1)
            )
            conn.sock.sendall(burst)
            _log(f"M3_CLIENT_PACKET_QUEUE_OVERFLOW_BURST_SENT packets={packets} bytes={len(burst)}")
        case ByteOverflow():
            frames = overflow.frames()
            completed = 0
            interrupted = False
            for frame in frames:
                try:
                    conn.sock.sendall(frame)
                except (BrokenPipeError, ConnectionResetError):
                    interrupted = True
                    break
                completed += 1
            _log(
                "M3_CLIENT_PACKET_QUEUE_BYTE_OVERFLOW_BURST_SENT "
                f"player_action_packets=1 player_action_frame_bytes={len(frames[0])} "
                f"book_update_packets={len(frames) - 1} "
                f"book_update_frame_bytes={len(frames[1])} requested_wire_bytes={sum(map(len, frames))} "
                f"completed_frames={completed} write_interrupted={str(interrupted).lower()}"
            )


def _check_spawn_chunks(login: _Login, view: View) -> None:
    received = set(login.chunks)
    if login.session.require_fixed_spawn:
        _require(view.position == FIXED_SPAWN, f"unexpected spawn position={view.position}; expected {FIXED_SPAWN}")
        expected = expected_chunks_around(view.position)
        _require(
            len(login.chunks) == MINIMUM_CHUNKS and received == expected,
            f"visible chunk set mismatch: received={len(login.chunks)}, unique={len(received)}, "
            f"missing={sorted(expected - received)}, unexpected={sorted(received - expected)}",
        )
    else:
        spawn_chunk = (math.floor(view.position[0]) // 16, math.floor(view.position[2]) // 16)
        _require(login.chunks, "server sent no Chunk Data packets")
        _require(
            spawn_chunk in received,
            f"server did not stream the spawn chunk {spawn_chunk}; received={sorted(received)}",
        )


def _log_block_updates(position: BlockPos | None, updates: list[dict[str, object]], last: int) -> None:
    if updates:
        _log(
            "BLOCK_UPDATE_RECEIVED "
            f"position={position} packet_id={updates[last]['packetId']} "
            f"state_id={updates[last]['stateId']} observations={len(updates)} "
            f"packet_ids={','.join(str(update['packetId']) for update in updates)} "
            f"state_ids={','.join(str(update['stateId']) for update in updates)}"
        )


def _log_inventory(updates: list[Report]) -> None:
    if not updates:
        return
    last = updates[-1]
    if "syncId" in last:
        _log(
            "INVENTORY_SLOT_UPDATE_RECEIVED "
            f"packet_id={last['packetId']} sync_id={last['syncId']} "
            f"revision={last['revision']} slot={last['screenSlot']} all_empty=true"
        )
        return
    detail = (
        "all_slots_empty=true"
        if last.get("allEmpty")
        else f"slot={last['screenSlot']} item_id={last['itemId']} count={last['itemCount']}"
    )
    _log(
        "INVENTORY_SYNC_RECEIVED "
        f"packet_id={last['packetId']} window_id={last['windowId']} "
        f"revision={last['revision']} slot_count={last['slotCount']} {detail} observations={len(updates)}"
    )


def _after_action(login: _Login, view: View) -> None:
    """Overflow probes, the disconnect hold, final checks and the summary markers."""
    session, conn = login.session, login.conn
    if isinstance(session.action, FrameOverflow | ByteOverflow):
        _send_overflow(conn, session.action)
    if isinstance(session.hold, UntilDisconnect):
        try:
            wait_for_server_close(conn, login.timeout)
        except (ConnectionResetError, EOFError):
            if not isinstance(session.action, ByteOverflow):
                raise
        _log("M3_FAILURE_CLIENT_DISCONNECTED after_login=true")
    _check_spawn_chunks(login, view)
    _log(
        "LOGIN_AND_CHUNKS_OK "
        f"login_success={login.packet_counts[2]} game_join={login.packet_counts[40]} "
        f"chunk_data={login.packet_counts[36]} spawn_y={view.position[1]:g} spawn={view.position} "
        f"compression={login.compression_packets}/compressed_packets={login.compressed_packets} "
        f"keepalive={login.keep_alive_responses}"
    )
    _log_block_updates(login.watched, login.block_updates, 0)
    _log_block_updates(session.second_block_update, [dict(update) for update in login.second_block_updates], -1)
    _log_inventory(login.inventory)
    if isinstance(session.hold, ForSeconds) and session.hold.seconds:
        _log(f"M3_CLIENT_HOLD_OPEN seconds={session.hold.seconds:g}")
        keep_alives, others = hold_open_and_answer_keepalives(conn, session.hold.seconds)
        _log(f"M3_CLIENT_HOLD_OPEN_KEEPALIVES responses={keep_alives} other_packets={others}")
        _log("M3_CLIENT_HOLD_OPEN_COMPLETE")


def _report(login: _Login, view: View, actions: _Actions | None, fragmentation: Report) -> Report:
    session, tracker = login.session, login.tracker
    reports = actions.reports if actions else []
    keep = MAX_RETAINED_PACKET_DIAGNOSTICS
    second = session.second_block_update
    return {
        "loginSuccessPackets": login.packet_counts[2],
        "clientWriteFragmentation": fragmentation,
        "gameJoinPackets": login.packet_counts[40],
        "spawnPosition": list(view.position),
        "spawnChunk": [math.floor(view.position[0]) // 16, math.floor(view.position[2]) // 16],
        "clientViewDistance": CLIENT_VIEW_DISTANCE,
        "clientInformationSent": login.settings_sent,
        "setCompressionPackets": login.compression_packets,
        "loginPluginRequests": login.plugin_requests,
        "compressedPackets": login.compressed_packets,
        "keepAliveResponses": login.keep_alive_responses,
        "respawnDimensions": login.respawns,
        "chunkDataPackets": len(login.chunks),
        "uniqueChunkCoordinates": [list(value) for value in sorted(set(login.chunks))],
        "chunkBodySha256": login.chunk_hashes,
        "chunkBlockStates": [report for _position, report in login.chunk_states],
        "expectedBlockUpdate": None if login.watched is None else list(login.watched),
        "blockUpdates": login.block_updates[:keep],
        "secondExpectedBlockUpdate": None if second is None else list(second),
        "secondBlockUpdates": login.second_block_updates[:keep],
        "inventoryUpdates": login.inventory[:keep],
        "inventoryObservationWindowSeconds": login.timeout if login.inventory_window_open else None,
        # The first action stays the headline one even when a second break follows.
        "playerAction": reports[0] if reports else None,
        "playerActions": reports,
        "secondPlayerActionBlockUpdates": tracker.second_updates[:keep] if tracker else [],
        "fallbackBaselineUpdates": actions.fallback_updates[:keep] if actions else [],
    }


def _open(conn: Connection, host: str, port: int, session: Session) -> Report:
    """Send the handshake and Login Start; return how they were written."""
    frames = (handshake(host, port, 2), login_start(session.username))
    if session.fragmentation is not None:
        return send_fragmented_protocol_frames(conn.sock, frames, session.fragmentation)
    # Deliberately coalesce handshake and login start into one TCP write.
    joined = b"".join(frames)
    conn.sock.sendall(joined)
    return {
        "strategy": "coalesced_application_write",
        "profile": None,
        "tcpNoDelay": False,
        "frameBytes": [len(frame) for frame in frames],
        "writeSizes": [len(joined)],
        "writeCount": 1,
        "bytesSent": len(joined),
        "wireSegmentBoundariesObserved": False,
    }


def verify_login_and_chunks(
    host: str, port: int, timeout: float, session: Session | None = None, hooks: Hooks | None = None
) -> Report:
    session = session or Session()
    hooks = hooks or Hooks()
    validate_probe_timeout(timeout)
    action = session.action
    tracker = ActionTracker(action, session.dimension, hooks) if isinstance(action, Break | Place) else None
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        conn = Connection(sock)
        fragmentation = _open(conn, host, port, session)
        login = _Login(conn, session, timeout, tracker)
        login.run()
        view = login.verify()
        actions = None
        if tracker is not None:
            actions = _Actions(login, tracker, view.position, hooks)
            actions.run()
        _after_action(login, view)
        return _report(login, view, actions, fragmentation)


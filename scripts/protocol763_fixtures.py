"""Scripted sockets and captured-byte builders shared by the Protocol 763 tests."""

import io
import struct
import zlib
from collections.abc import Callable, Iterable, Sequence
from contextlib import redirect_stdout
from dataclasses import dataclass
from typing import Any, Self
from unittest import mock

from protocol763 import actions
from protocol763.hooks import Hooks
from protocol763.options import Session
from protocol763.packets import (
    BLOCK_UPDATE_PACKET_ID,
    CHUNK_DELTA_UPDATE_PACKET_ID,
    MINECRAFT_1_20_1_DIMENSION_BOUNDS,
    PLAYER_RESPAWN_S2C_PACKET_ID,
    BlockPos,
    BlockUpdate,
    Vec3,
    encoded_block_position,
)
from protocol763.session import expected_chunks_around, verify_login_and_chunks
from protocol763.wire import Connection, decode_varint, encode_varint, packet, protocol_string

SPAWN: Vec3 = (0.5, 64.0, 0.5)


class FakeSocket:
    """Replays captured bytes; when they run out it closes, or raises `when_empty`."""

    def __init__(
        self,
        incoming: bytes = b"",
        *,
        when_empty: type[BaseException] | None = None,
        on_recv: Callable[[], None] | None = None,
    ) -> None:
        self.incoming = bytearray(incoming)
        self.when_empty = when_empty
        self.on_recv = on_recv
        self.sent: list[bytes] = []
        self.timeouts: list[float | None] = []
        self.options: list[tuple[int, int, int]] = []
        self.closed = False

    def __enter__(self) -> Self:
        return self

    def __exit__(self, *_args: object) -> None:
        self.close()

    def recv(self, count: int, /) -> bytes:
        if self.on_recv is not None:
            self.on_recv()
        if not self.incoming and self.when_empty is not None:
            raise self.when_empty
        data = bytes(self.incoming[:count])
        del self.incoming[:count]
        return data

    def sendall(self, data: bytes, /) -> None:
        self.sent.append(bytes(data))

    def settimeout(self, value: float | None, /) -> None:
        self.timeouts.append(value)

    def setsockopt(self, level: int, option: int, value: int, /) -> None:
        self.options.append((level, option, value))

    def close(self) -> None:
        self.closed = True

    def fileno(self) -> int:
        return 0


def connection(incoming: bytes = b"", *, when_empty: type[BaseException] | None = None) -> Connection:
    return Connection(FakeSocket(incoming, when_empty=when_empty))


def fake(conn: Connection) -> FakeSocket:
    assert isinstance(conn.sock, FakeSocket)
    return conn.sock


def body(packet_id: int, payload: bytes = b"") -> bytes:
    return encode_varint(packet_id) + payload


def plain(packet_id: int, payload: bytes = b"") -> bytes:
    """One uncompressed frame."""
    return packet(body(packet_id, payload))


def compressed_frame(data: bytes) -> bytes:
    return packet(encode_varint(len(data)) + zlib.compress(data))


def compressed(packet_id: int, payload: bytes = b"") -> bytes:
    return compressed_frame(body(packet_id, payload))


def update_body(position: BlockPos, state_id: int) -> bytes:
    return body(BLOCK_UPDATE_PACKET_ID, encoded_block_position(position) + encode_varint(state_id))


def update(position: BlockPos, state_id: int) -> BlockUpdate:
    return {"packetId": BLOCK_UPDATE_PACKET_ID, "position": position, "stateId": state_id}


def ack(sequence: int) -> bytes:
    return plain(6, encode_varint(sequence))


def encode_varlong(value: int) -> bytes:
    encoded = bytearray()
    while value > 0x7F:
        encoded.append((value & 0x7F) | 0x80)
        value >>= 7
    return bytes([*encoded, value])


def section_update_body(updates: Sequence[tuple[BlockPos, int]]) -> bytes:
    x, y, z = (coordinate // 16 for coordinate in updates[0][0])
    packed = ((x & 0x3FFFFF) << 42) | ((z & 0x3FFFFF) << 20) | (y & 0xFFFFF)
    data = body(CHUNK_DELTA_UPDATE_PACKET_ID, struct.pack(">Q", packed) + encode_varint(len(updates)))
    for (bx, by, bz), state_id in updates:
        local = ((bx & 0xF) << 8) | ((bz & 0xF) << 4) | (by & 0xF)
        data += encode_varlong((state_id << 12) | local)
    return data


def packed_longs(entries: int, bits: int, values: dict[int, int]) -> bytes:
    per_long = 64 // bits
    longs = [0] * ((entries + per_long - 1) // per_long)
    for index, value in values.items():
        longs[index // per_long] |= value << (index % per_long * bits)
    return encode_varint(len(longs)) + b"".join(struct.pack(">Q", value) for value in longs)


def single_value(state_id: int) -> bytes:
    return b"\x00" + encode_varint(state_id) + encode_varint(0)


@dataclass(frozen=True)
class ChunkShape:
    palette: str = "single"
    dimension: str = "minecraft:overworld"
    padding: int | None = None  # None mimics Java's pre-sized array
    heightmaps: bytes = b"\x0a\x00\x00\x00"
    first_count: int | None = None


def chunk_body(position: BlockPos, state_id: int, shape: ChunkShape = ChunkShape()) -> bytes:
    """A Chunk Data body holding `state_id` at `position`."""
    min_y, height = MINECRAFT_1_20_1_DIMENSION_BOUNDS[shape.dimension]
    target = (position[1] - min_y) // 16
    index = (position[1] & 15) * 256 + (position[2] & 15) * 16 + (position[0] & 15)
    encoded = {
        "single": single_value(state_id),
        "indirect": b"\x04" + encode_varint(2) + encode_varint(0) + encode_varint(state_id)
        + packed_longs(4096, 4, {index: 1}),
        "direct": b"\x0f" + packed_longs(4096, 15, {index: state_id}),
    }[shape.palette]  # fmt: skip
    sections = bytearray()
    zero_bit = 0
    for section in range(height // 16):
        states = encoded if section == target else single_value(0)
        count = int(section == target and state_id != 0)
        if section == 0 and shape.first_count is not None:
            count = shape.first_count
        zero_bit += states[0] == 0
        sections += struct.pack(">H", count) + states + single_value(0)
    sections += bytes(zero_bit if shape.padding is None else shape.padding)
    coordinates = struct.pack(">ii", position[0] // 16, position[2] // 16)
    return body(36, coordinates + shape.heightmaps + encode_varint(len(sections)) + bytes(sections))


def chunks_with(position: BlockPos, state_id: int, dimension: str = "minecraft:overworld") -> list[bytes]:
    """The 49 visible chunks as compressed frames, one of them holding the target."""
    target = (position[0] // 16, position[2] // 16)
    return [
        compressed_frame(
            chunk_body(position, state_id, ChunkShape("indirect", dimension))
            if chunk == target
            else chunk_body((chunk[0] * 16, 65, chunk[1] * 16), 0, ChunkShape(dimension=dimension))
        )
        for chunk in sorted(expected_chunks_around(SPAWN))
    ]


def position_sync(position: Vec3 = SPAWN, rotation: tuple[float, float] = (0.0, 0.0), teleport: int = 1) -> bytes:
    return compressed(60, struct.pack(">dddffB", *position, *rotation, 0) + encode_varint(teleport))


def respawn(dimension: str) -> bytes:
    names = protocol_string(dimension) * 2
    return compressed(PLAYER_RESPAWN_S2C_PACKET_ID, names + bytes(15))


def inventory_body(
    stack: tuple[int, int] | None = None, *, slot: int = 36, window: int = 0, slots: int = 46
) -> bytes:
    """Inventory Contents (packet 19) with at most one stack of `(item ID, count)`."""
    data = body(19, bytes([window]) + encode_varint(7) + encode_varint(slots))
    for index in range(slots):
        if stack is not None and index == slot:
            data += b"\x01" + encode_varint(stack[0]) + bytes([stack[1], 0])
        else:
            data += b"\x00"
    return data + b"\x00"


KEEP_ALIVE = compressed(35, bytes(8))
SET_COMPRESSION = plain(3, encode_varint(0))


def login_frames(*extra: bytes, chunks: Iterable[bytes] | None = None) -> bytes:
    """A complete compressed login; `extra` frames arrive between the chunks and the spawn."""
    if chunks is None:
        chunks = [compressed(36, struct.pack(">ii", x, z)) for x, z in sorted(expected_chunks_around(SPAWN))]
    head = [SET_COMPRESSION, compressed(2), compressed(40), *chunks]
    return b"".join([*head, *extra, position_sync(), KEEP_ALIVE])


def run_login(
    incoming: bytes, session: Session, hooks: Hooks | None = None, *, timeout: float = 5
) -> tuple[Any, FakeSocket, str]:
    """Verify a login against captured bytes; return (report, socket, stdout)."""
    sock = FakeSocket(incoming)
    output = io.StringIO()
    with mock.patch("socket.create_connection", return_value=sock), redirect_stdout(output):
        report = verify_login_and_chunks("127.0.0.1", 25565, timeout, session, hooks)
    return report, sock, output.getvalue()


def break_request(**overrides: Any) -> actions.BreakRequest:
    position = overrides.pop("position", (0, 65, 2))
    values: dict[str, Any] = {
        "spawn": SPAWN,
        "initial_state": 95,
        "initial_updates": [update(position, 95)],
        "timeout": 5,
        "max_packets": 100,
    }
    return actions.BreakRequest(position, **{**values, **overrides})


def run_break(conn: Connection, request: actions.BreakRequest) -> tuple[actions.BreakOutcome, str]:
    """Break without the Survival delay; return (outcome, stdout)."""
    output = io.StringIO()
    with mock.patch.object(actions, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0), redirect_stdout(output):
        outcome = actions.perform_block_break(conn, request)
    return outcome, output.getvalue()


def sent_packets(sock: FakeSocket) -> list[tuple[int, bytes]]:
    """(packet ID, payload) of each uncompressed frame the client wrote on its own."""
    packets = []
    for frame in sock.sent:
        _length, offset = decode_varint(frame)
        packet_id, offset = decode_varint(frame, offset)
        packets.append((packet_id, frame[offset:]))
    return packets


def sent_actions(sock: FakeSocket) -> list[tuple[int, int]]:
    """(action, sequence) of each Player Action."""
    found = []
    for packet_id, payload in sent_packets(sock):
        if packet_id == 29:
            action, offset = decode_varint(payload)
            found.append((action, decode_varint(payload, offset + 9)[0]))
    return found

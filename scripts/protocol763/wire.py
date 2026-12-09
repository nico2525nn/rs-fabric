"""VarInts, framing, compression and the bounded connection."""

import math
import socket
import struct
import time
import zlib
from collections.abc import Sequence
from dataclasses import dataclass
from typing import Any, Protocol

PROTOCOL_VERSION = 763
MAX_PROTOCOL_FRAME_BYTES = 2 * 1024 * 1024
MAX_DECOMPRESSED_PACKET_BYTES = 2 * 1024 * 1024
MAX_RESPONSE_PACKET_COUNT = 16384
FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT = 65536
MAX_RESPONSE_CHUNK_COUNT = 512
MAX_TOTAL_RESPONSE_BODY_BYTES = 64 * 1024 * 1024
MAX_PROBE_TIMEOUT_SECONDS = 120.0
FRAGMENTATION_PROFILES = ("one-byte", "uneven")
FRAGMENTATION_WRITE_DELAY_SECONDS = 0.001
FRAGMENTATION_UNEVEN_WRITE_SIZES = (1, 2, 5, 3, 8, 1, 13)
KEEP_ALIVE_RESPONSE_PACKET_ID = 18

type Report = dict[str, object]


class Stream(Protocol):
    def recv(self, count: int, /) -> bytes: ...
    def sendall(self, data: bytes, /) -> None: ...
    def settimeout(self, value: float | None, /) -> None: ...
    def setsockopt(self, level: int, option: int, value: int, /) -> None: ...
    def close(self) -> None: ...
    def fileno(self) -> int: ...


def validate_probe_timeout(timeout: float) -> None:
    if not math.isfinite(timeout) or timeout <= 0 or timeout > MAX_PROBE_TIMEOUT_SECONDS:
        raise ValueError(f"probe timeout must be positive and at most {MAX_PROBE_TIMEOUT_SECONDS:g} seconds")


def encode_varint(value: int) -> bytes:
    if not -(1 << 31) <= value < (1 << 31):
        raise ValueError("VarInt value is outside the signed 32-bit range")
    value &= 0xFFFFFFFF
    out = bytearray()
    while value > 0x7F:
        out.append((value & 0x7F) | 0x80)
        value >>= 7
    out.append(value)
    return bytes(out)


def _decode_leb128(data: bytes | bytearray | memoryview, offset: int, width: int, name: str) -> tuple[int, int]:
    value = 0
    for index in range(width):
        if offset >= len(data):
            raise EOFError(f"short {name}")
        byte = data[offset]
        offset += 1
        payload = byte & 0x7F
        value |= payload << (index * 7)
        if not byte & 0x80:
            if index > 0 and payload == 0:
                raise ValueError(f"non-canonical {name} encoding")
            return value, offset
    raise ValueError(f"{name} too long")


def decode_varint(data: bytes | bytearray | memoryview, offset: int = 0) -> tuple[int, int]:
    value, end = _decode_leb128(data, offset, 5, "VarInt")
    if value >= 1 << 32:
        raise ValueError("VarInt exceeds the signed 32-bit range")
    return value - (1 << 32) if value & (1 << 31) else value, end


def decode_varlong(data: bytes | bytearray | memoryview, offset: int = 0) -> tuple[int, int]:
    """Decode a non-negative VarLong."""
    return _decode_leb128(data, offset, 9, "VarLong")


class Reader:
    """A bounds-checked cursor over one packet body."""

    def __init__(self, data: bytes | memoryview, offset: int = 0) -> None:
        self.data = data
        self.offset = offset

    def take(self, count: int, what: str = "field") -> bytes:
        if count < 0 or self.offset + count > len(self.data):
            raise ValueError(f"Protocol 763 {what} exceeds its enclosing packet")
        self.offset += count
        return bytes(self.data[self.offset - count : self.offset])

    def u8(self, what: str = "byte") -> int:
        return self.take(1, what)[0]

    def varint(self) -> int:
        value, self.offset = decode_varint(self.data, self.offset)
        return value

    def varlong(self) -> int:
        value, self.offset = decode_varlong(self.data, self.offset)
        return value

    def unpack(self, layout: str, what: str = "field") -> tuple[Any, ...]:
        return struct.unpack(layout, self.take(struct.calcsize(layout), what))

    def string(self, maximum_bytes: int, what: str = "string") -> str:
        length = self.varint()
        if length < 0 or length > maximum_bytes or self.offset + length > len(self.data):
            raise ValueError(f"Protocol {what} length is outside its enclosing packet bound")
        try:
            return self.take(length).decode("utf-8", errors="strict")
        except UnicodeDecodeError as error:
            raise ValueError(f"Protocol {what} is not valid UTF-8") from error

    @property
    def remaining(self) -> int:
        return len(self.data) - self.offset

    def done(self, what: str) -> None:
        if self.remaining:
            raise ValueError(f"trailing bytes in Protocol 763 {what}")


def packet(body: bytes) -> bytes:
    return encode_varint(len(body)) + body


def protocol_string(value: str) -> bytes:
    return packet(value.encode("utf-8"))


def handshake(host: str, port: int, next_state: int) -> bytes:
    body = encode_varint(0) + encode_varint(PROTOCOL_VERSION) + protocol_string(host)
    return packet(body + port.to_bytes(2, "big") + encode_varint(next_state))


def login_start(username: str) -> bytes:
    return packet(encode_varint(0) + protocol_string(username) + b"\x00")


def encode_play_packet(packet_id: int, payload: bytes, threshold: int | None) -> bytes:
    """Frame one packet; a `None` threshold means compression is off."""
    body = encode_varint(packet_id) + payload
    if threshold is not None:
        body = encode_varint(len(body)) + zlib.compress(body) if len(body) >= threshold else b"\x00" + body
    return packet(body)


def read_exact(sock: Stream, count: int) -> bytes:
    if count < 0 or count > MAX_PROTOCOL_FRAME_BYTES:
        raise ValueError(f"requested protocol read is outside the {MAX_PROTOCOL_FRAME_BYTES}-byte bound")
    result = bytearray()
    while len(result) < count:
        block = sock.recv(count - len(result))
        if not block:
            raise EOFError(f"closed after {len(result)} of {count} bytes")
        result.extend(block)
    return bytes(result)


def read_socket_varint(sock: Stream) -> int:
    encoded = bytearray()
    for _ in range(5):
        encoded.extend(read_exact(sock, 1))
        if not encoded[-1] & 0x80:
            value, _end = decode_varint(encoded)
            if value < 0 or value > MAX_PROTOCOL_FRAME_BYTES:
                raise ValueError(f"protocol frame length is outside the {MAX_PROTOCOL_FRAME_BYTES}-byte bound")
            return value
    raise ValueError("VarInt too long")


def decompress_bounded(data: bytes, expected_length: int) -> bytes:
    bound = f"{MAX_DECOMPRESSED_PACKET_BYTES}-byte bound"
    if expected_length <= 0 or expected_length > MAX_DECOMPRESSED_PACKET_BYTES:
        raise ValueError(f"decompressed packet length is outside the {bound}")
    decompressor = zlib.decompressobj()
    try:
        body = decompressor.decompress(data, MAX_DECOMPRESSED_PACKET_BYTES + 1)
    except zlib.error as error:
        raise ValueError("invalid compressed Minecraft packet") from error
    if len(body) > MAX_DECOMPRESSED_PACKET_BYTES or decompressor.unconsumed_tail:
        raise ValueError(f"decompressed packet exceeds the {bound}")
    if not decompressor.eof:
        raise ValueError("compressed Minecraft packet ended before the zlib stream completed")
    if decompressor.unused_data:
        raise ValueError("compressed Minecraft packet has trailing data")
    if len(body) != expected_length:
        raise ValueError("invalid decompressed packet length")
    return body


@dataclass(frozen=True)
class SetCompression:
    threshold: int


@dataclass(frozen=True)
class Body:
    packet_id: int
    data: bytes
    compressed: bool = False

    def reader(self) -> Reader:
        """A reader positioned after the packet ID."""
        return Reader(self.data, decode_varint(self.data)[1])


type Frame = SetCompression | Body


def decode_frame(wire: bytes, *, compression: bool, allow_set_compression: bool) -> Frame:
    if not compression:
        packet_id, offset = decode_varint(wire)
        if allow_set_compression and packet_id == 3:
            return SetCompression(decode_varint(wire, offset)[0])
        return Body(packet_id, wire)
    data_length, offset = decode_varint(wire)
    if data_length < 0 or data_length > MAX_DECOMPRESSED_PACKET_BYTES:
        raise ValueError(f"decompressed packet length is outside the {MAX_DECOMPRESSED_PACKET_BYTES}-byte bound")
    body = wire[offset:] if data_length == 0 else decompress_bounded(wire[offset:], data_length)
    return Body(decode_varint(body)[0], body, data_length != 0)


@dataclass
class Connection:
    sock: Stream
    threshold: int | None = None

    def read_frame(self, *, allow_set_compression: bool) -> Frame:
        wire = read_exact(self.sock, read_socket_varint(self.sock))
        return decode_frame(wire, compression=self.threshold is not None, allow_set_compression=allow_set_compression)

    def read(self) -> Body:
        """Read one Play-state packet."""
        frame = self.read_frame(allow_set_compression=False)
        if not isinstance(frame, Body):
            raise TypeError("server changed compression during the Play state")
        return frame

    def encode(self, packet_id: int, payload: bytes) -> bytes:
        return encode_play_packet(packet_id, payload, self.threshold)

    def send(self, packet_id: int, payload: bytes) -> None:
        self.sock.sendall(self.encode(packet_id, payload))


@dataclass
class Budget:
    """Per-phase ceilings on what the server may send."""

    max_packets: int = MAX_RESPONSE_PACKET_COUNT
    packets: int = 0
    chunks: int = 0
    body_bytes: int = 0

    def count(self, body_bytes: int, *, chunk: bool = False) -> None:
        self.packets += 1
        self.chunks += chunk
        self.body_bytes += body_bytes
        self.check()

    def check(self) -> None:
        if self.packets > self.max_packets:
            raise ValueError(
                f"server packet count {self.packets} exceeded the {self.max_packets}-packet probe limit"
            )
        if self.chunks > MAX_RESPONSE_CHUNK_COUNT:
            raise ValueError(
                f"server chunk count {self.chunks} exceeded the {MAX_RESPONSE_CHUNK_COUNT}-chunk probe limit"
            )
        if self.body_bytes > MAX_TOTAL_RESPONSE_BODY_BYTES:
            raise ValueError(
                f"server response body reached {self.body_bytes} bytes, exceeding the "
                f"{MAX_TOTAL_RESPONSE_BODY_BYTES}-byte response-body probe limit"
            )


def protocol_fragment_chunks(frame: bytes, profile: str) -> list[bytes]:
    if profile not in FRAGMENTATION_PROFILES:
        raise ValueError(f"unknown Protocol 763 fragmentation profile: {profile}")
    sizes = (1,) if profile == "one-byte" else FRAGMENTATION_UNEVEN_WRITE_SIZES
    chunks: list[bytes] = []
    offset = 0
    while offset < len(frame):
        size = sizes[len(chunks) % len(sizes)]
        chunks.append(frame[offset : offset + size])
        offset += size
    return chunks


def send_fragmented_protocol_frames(sock: Stream, frames: Sequence[bytes], profile: str) -> Report:
    split = [protocol_fragment_chunks(frame, profile) for frame in frames]
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    for chunks in split:
        for chunk in chunks:
            sock.sendall(chunk)
            time.sleep(FRAGMENTATION_WRITE_DELAY_SECONDS)
    sizes = [[len(chunk) for chunk in chunks] for chunks in split]
    return {
        "strategy": "application_write_fragmentation",
        "profile": profile,
        "tcpNoDelay": True,
        "requestedInterWriteDelayMs": int(FRAGMENTATION_WRITE_DELAY_SECONDS * 1000),
        "frameCount": len(frames),
        "frameBytes": [len(frame) for frame in frames],
        "writeSizesByFrame": sizes,
        "writeCount": sum(map(len, sizes)),
        "bytesSent": sum(map(len, frames)),
        "wireSegmentBoundariesObserved": False,
    }

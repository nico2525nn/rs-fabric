#!/usr/bin/env python3
"""Protocol 763 live smoke check for the Phase 1 runtime."""

import argparse
import collections
import hashlib
import json
import math
import re
import select
import socket
import struct
import time
import zlib
from pathlib import Path

MAX_PROTOCOL_FRAME_BYTES = 2 * 1024 * 1024
M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS = 1.75
MAX_DECOMPRESSED_PACKET_BYTES = 2 * 1024 * 1024
MAX_RESPONSE_PACKET_COUNT = 16384
FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT = 65536
MAX_RETAINED_PACKET_DIAGNOSTICS = 64
# The M3 Fabric fixture can deliver more than 1024 deltas before Spawn Position.
# Keep discovery bounded while retaining enough room for that legitimate login burst.
MAX_PENDING_AUTO_BLOCK_UPDATES = 16_384
BLOCK_UPDATE_PACKET_ID = 10  # Minecraft 1.20.1 / Protocol 763 clientbound Play packet.
CHUNK_DELTA_UPDATE_PACKET_ID = 67  # Pinned NetworkState.PLAY clientbound registry.
PLAYER_RESPAWN_S2C_PACKET_ID = 65  # Minecraft 1.20.1 Yarn PlayerRespawnS2CPacket / Protocol 763.
FRAGMENTATION_PROFILES = ("one-byte", "uneven")
FRAGMENTATION_WRITE_DELAY_SECONDS = 0.001
FRAGMENTATION_UNEVEN_WRITE_SIZES = (1, 2, 5, 3, 8, 1, 13)
PLAYER_INVENTORY_WINDOW_ID = 0
PLAYER_INVENTORY_SCREEN_SLOT_ZERO = 36
PLAYER_INVENTORY_SCREEN_SLOT_COUNT = 46
PLAYER_ACTION_PACKET_ID = 29  # Minecraft 1.20.1 / Protocol 763 serverbound Play packet.
UPDATE_SELECTED_SLOT_PACKET_ID = 40  # Pinned NetworkState.PLAY serverbound registry.
PLAYER_INTERACT_BLOCK_PACKET_ID = 49  # Pinned NetworkState.PLAY serverbound registry.
PLAYER_ACTION_RESPONSE_PACKET_ID = 6  # Minecraft 1.20.1 / Protocol 763 clientbound Play packet.
MAX_RESPONSE_CHUNK_COUNT = 512
MAX_TOTAL_RESPONSE_BODY_BYTES = 64 * 1024 * 1024
MAX_PENDING_AUTO_ACTION_CHUNK_DATA_BYTES = 16 * 1024 * 1024
# Keep M3 raycast observation storage independently bounded from login target discovery.
MAX_PENDING_AUTO_ACTION_BLOCK_UPDATES = 1024
MAX_PENDING_AUTO_ACTION_OBSERVATIONS = (
    MAX_PENDING_AUTO_ACTION_BLOCK_UPDATES + MAX_RESPONSE_CHUNK_COUNT
)
M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE = 4.5
MAX_PROBE_TIMEOUT_SECONDS = 120.0
MINECRAFT_1_20_1_DIMENSION_BOUNDS = {
    "minecraft:overworld": (-64, 384),
    "minecraft:the_nether": (0, 256),
    "minecraft:the_end": (0, 256),
}
M3_BOOK_UPDATE_MAX_PAGES = 200
M3_BOOK_UPDATE_MAX_PAGE_CHARS = 8192
M3_QUEUE_MAX_FRAMES = 128


def validate_offline_username(username):
    if not isinstance(username, str) or not re.fullmatch(r"[A-Za-z0-9_]{1,16}", username):
        raise ValueError("offline username must contain 1–16 ASCII letters, digits, or underscores")


def encode_varint(value):
    if not -(1 << 31) <= value < (1 << 31):
        raise ValueError("VarInt value is outside the signed 32-bit range")
    if value < 0:
        value &= 0xFFFFFFFF
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            byte |= 0x80
        out.append(byte)
        if not value:
            return bytes(out)


def decode_varint(data, offset=0):
    value = 0
    for index in range(5):
        if offset >= len(data):
            raise EOFError("short VarInt")
        byte = data[offset]
        offset += 1
        payload = byte & 0x7F
        if index == 4 and payload > 0x0F:
            raise ValueError("VarInt exceeds the signed 32-bit range")
        value |= payload << (index * 7)
        if not byte & 0x80:
            if index > 0 and payload == 0:
                raise ValueError("non-canonical VarInt encoding")
            if value & (1 << 31):
                value -= 1 << 32
            return value, offset
    raise ValueError("VarInt too long")


def decode_protocol_string(data, offset=0, *, maximum_bytes=512):
    length, offset = decode_varint(data, offset)
    if length < 0 or length > maximum_bytes or offset + length > len(data):
        raise ValueError("Protocol string length is outside its enclosing packet bound")
    try:
        value = data[offset : offset + length].decode("utf-8", errors="strict")
    except UnicodeDecodeError as error:
        raise ValueError("Protocol string is not valid UTF-8") from error
    return value, offset + length


def decode_player_respawn_dimension(packet_body):
    packet_id, offset = decode_varint(packet_body)
    if packet_id != PLAYER_RESPAWN_S2C_PACKET_ID:
        raise ValueError(f"expected Protocol 763 Player Respawn packet, got {packet_id}")
    dimension_type, offset = decode_protocol_string(packet_body, offset)
    dimension, offset = decode_protocol_string(packet_body, offset)
    if dimension not in MINECRAFT_1_20_1_DIMENSION_BOUNDS:
        raise ValueError(f"Player Respawn used an unsupported dimension identifier: {dimension!r}")
    if dimension_type not in MINECRAFT_1_20_1_DIMENSION_BOUNDS:
        raise ValueError(f"Player Respawn used an unsupported dimension-type identifier: {dimension_type!r}")
    if offset + 8 > len(packet_body):
        raise ValueError("Player Respawn packet is truncated before its world seed")
    return {"dimensionType": dimension_type, "dimension": dimension}


def decode_varlong(data, offset=0):
    value = 0
    for index in range(9):
        if offset >= len(data):
            raise EOFError("short VarLong")
        byte = data[offset]
        offset += 1
        payload = byte & 0x7F
        value |= payload << (index * 7)
        if not byte & 0x80:
            if index > 0 and payload == 0:
                raise ValueError("non-canonical VarLong encoding")
            return value, offset
    raise ValueError("VarLong exceeds the non-negative signed 64-bit range")


def _skip_nbt_bytes(data, offset, count):
    if count < 0 or offset < 0 or offset + count > len(data):
        raise ValueError("NBT field exceeds its enclosing packet")
    return offset + count


def _skip_nbt_string(data, offset):
    if offset + 2 > len(data):
        raise ValueError("short NBT string length")
    length = struct.unpack_from(">H", data, offset)[0]
    return _skip_nbt_bytes(data, offset + 2, length)


def _skip_nbt_payload(data, tag_type, offset, depth=0):
    if depth > 64:
        raise ValueError("NBT nesting exceeds the protocol probe limit")
    fixed_lengths = {1: 1, 2: 2, 3: 4, 4: 8, 5: 4, 6: 8}
    if tag_type in fixed_lengths:
        return _skip_nbt_bytes(data, offset, fixed_lengths[tag_type])
    if tag_type == 7:
        if offset + 4 > len(data):
            raise ValueError("short NBT byte-array length")
        length = struct.unpack_from(">i", data, offset)[0]
        return _skip_nbt_bytes(data, offset + 4, length)
    if tag_type == 8:
        return _skip_nbt_string(data, offset)
    if tag_type == 9:
        if offset + 5 > len(data):
            raise ValueError("short NBT list header")
        element_type = data[offset]
        count = struct.unpack_from(">i", data, offset + 1)[0]
        offset += 5
        if count < 0 or (count and element_type == 0):
            raise ValueError("invalid NBT list type or length")
        if count > len(data) - offset:
            raise ValueError("NBT list count exceeds its enclosing packet")
        for _ in range(count):
            offset = _skip_nbt_payload(data, element_type, offset, depth + 1)
        return offset
    if tag_type == 10:
        while True:
            if offset >= len(data):
                raise ValueError("unterminated NBT compound")
            child_type = data[offset]
            offset += 1
            if child_type == 0:
                return offset
            if child_type > 12:
                raise ValueError(f"unknown NBT tag type {child_type}")
            offset = _skip_nbt_string(data, offset)
            offset = _skip_nbt_payload(data, child_type, offset, depth + 1)
    if tag_type in (11, 12):
        if offset + 4 > len(data):
            raise ValueError("short NBT numeric-array length")
        count = struct.unpack_from(">i", data, offset)[0]
        if count < 0:
            raise ValueError("negative NBT numeric-array length")
        element_size = 4 if tag_type == 11 else 8
        return _skip_nbt_bytes(data, offset + 4, count * element_size)
    raise ValueError(f"unknown NBT tag type {tag_type}")


def _skip_network_nbt_compound(data, offset):
    if offset >= len(data) or data[offset] != 10:
        raise ValueError("Chunk Data heightmaps are not an NBT compound")
    offset = _skip_nbt_string(data, offset + 1)
    return _skip_nbt_payload(data, 10, offset)


def _read_paletted_container(data, offset, entry_count, min_indirect_bits, max_indirect_bits, target_index=None):
    if offset >= len(data):
        raise ValueError("short paletted-container bits-per-entry")
    bits = data[offset]
    offset += 1
    if bits == 0:
        state_id, offset = decode_varint(data, offset)
        data_length, offset = decode_varint(data, offset)
        if state_id < 0 or data_length != 0:
            raise ValueError("invalid single-valued paletted container")
        return offset, state_id if target_index is not None else None

    indirect = bits <= max_indirect_bits
    palette = None
    if indirect:
        if bits < min_indirect_bits:
            raise ValueError("indirect palette uses fewer bits than the Protocol 763 minimum")
        palette_length, offset = decode_varint(data, offset)
        if palette_length <= 0 or palette_length > (1 << bits):
            raise ValueError("invalid paletted-container palette length")
        palette = []
        for _ in range(palette_length):
            palette_value, offset = decode_varint(data, offset)
            if palette_value < 0:
                raise ValueError("negative value in paletted-container palette")
            palette.append(palette_value)
    elif bits > 32:
        raise ValueError("direct paletted-container width exceeds block-state protocol bounds")

    values_per_long = 64 // bits
    expected_length = (entry_count + values_per_long - 1) // values_per_long
    data_length, offset = decode_varint(data, offset)
    if data_length != expected_length:
        raise ValueError(
            f"paletted-container long count mismatch: observed={data_length} expected={expected_length}"
        )
    data_end = _skip_nbt_bytes(data, offset, data_length * 8)
    state_id = None
    if target_index is not None:
        if target_index < 0 or target_index >= entry_count:
            raise ValueError("target index is outside its paletted container")
        long_index = target_index // values_per_long
        bit_shift = (target_index % values_per_long) * bits
        packed_value = struct.unpack_from(">Q", data, offset + long_index * 8)[0]
        palette_index = (packed_value >> bit_shift) & ((1 << bits) - 1)
        if palette is None:
            state_id = palette_index
        elif palette_index >= len(palette):
            raise ValueError("paletted-container index is outside its palette")
        else:
            state_id = palette[palette_index]
    return data_end, state_id


def decode_chunk_target_block_state(packet_body, target_position, dimension="minecraft:overworld"):
    if dimension == "auto":
        decoded = []
        errors = []
        for candidate_dimension in ("minecraft:overworld", "minecraft:the_nether"):
            try:
                decoded.append(
                    decode_chunk_target_block_state(
                        packet_body, target_position, candidate_dimension
                    )
                )
            except (ValueError, EOFError, struct.error) as error:
                errors.append(f"{candidate_dimension}: {error}")
        distinct_states = set(decoded)
        if len(distinct_states) == 1:
            return decoded[0]
        if len(distinct_states) > 1:
            raise ValueError(
                "Chunk Data section layout is ambiguous across supported vanilla dimensions"
            )
        raise ValueError(
            "Chunk Data section layout matches no supported vanilla dimension: " + "; ".join(errors)
        )
    packet_id, offset = decode_varint(packet_body)
    if packet_id != 36:
        raise ValueError(f"expected Protocol 763 Chunk Data packet 36, received {packet_id}")
    if offset + 8 > len(packet_body):
        raise ValueError("short Protocol 763 Chunk Data coordinates")
    chunk_x, chunk_z = struct.unpack_from(">ii", packet_body, offset)
    offset += 8
    target_x, target_y, target_z = target_position
    expected_chunk = (target_x // 16, target_z // 16)
    if (chunk_x, chunk_z) != expected_chunk:
        raise ValueError("Chunk Data packet does not contain the target position")
    dimension_bounds = MINECRAFT_1_20_1_DIMENSION_BOUNDS.get(dimension)
    if dimension_bounds is None:
        raise ValueError(f"unsupported Protocol 763 chunk dimension: {dimension!r}")
    dimension_min_y, dimension_height = dimension_bounds
    if not dimension_min_y <= target_y < dimension_min_y + dimension_height:
        raise ValueError(f"target Y is outside the Minecraft 1.20.1 {dimension} height")
    offset = _skip_network_nbt_compound(packet_body, offset)
    data_length, offset = decode_varint(packet_body, offset)
    if data_length < 0 or data_length > MAX_DECOMPRESSED_PACKET_BYTES:
        raise ValueError("Chunk Data section payload exceeds protocol probe bounds")
    data_end = _skip_nbt_bytes(packet_body, offset, data_length)
    section_data = memoryview(packet_body)[offset:data_end]
    target_section = (target_y - dimension_min_y) // 16
    target_local_index = (target_y & 15) * 256 + (target_z & 15) * 16 + (target_x & 15)
    section_offset = 0
    target_state_id = None
    single_value_block_state_sections = 0
    for section_index in range(dimension_height // 16):
        if section_offset + 2 > len(section_data):
            raise ValueError("short Chunk Data section block count")
        non_empty_block_and_fluid_count = struct.unpack_from(">H", section_data, section_offset)[0]
        # Minecraft 1.20.1's ChunkSection counter adds one for each non-Air
        # block and another for each non-empty fluid, so waterlogged states can
        # make this count exceed the 4096 voxel positions in a section.
        if non_empty_block_and_fluid_count > 2 * 4096:
            raise ValueError(
                "invalid Chunk Data section block-and-fluid count: "
                f"section={section_index} offset={section_offset} "
                f"value={non_empty_block_and_fluid_count} "
                f"preceding={bytes(section_data[max(0, section_offset - 8):section_offset + 8]).hex()}"
            )
        section_offset += 2
        if section_offset >= len(section_data):
            raise ValueError("short Chunk Data section block-state container")
        if section_data[section_offset] == 0:
            single_value_block_state_sections += 1
        section_offset, block_state_id = _read_paletted_container(
            section_data,
            section_offset,
            4096,
            4,
            8,
            target_local_index if section_index == target_section else None,
        )
        section_offset, _ = _read_paletted_container(section_data, section_offset, 64, 0, 3)
        if section_index == target_section:
            target_state_id = block_state_id
    if target_state_id is None:
        raise ValueError(f"Chunk Data is missing the target {dimension} section")
    trailing = section_data[section_offset:]
    # Minecraft 1.20.1 pre-sizes this byte array with PaletteStorage.getSize()
    # but writes the actual long array. Each zero-bit block-state storage reports
    # 4096 entries while serializing an empty long array, leaving one zero byte.
    expected_java_padding = single_value_block_state_sections
    if len(trailing) not in (0, expected_java_padding) or any(trailing):
        raise ValueError(
            "Chunk Data section payload has invalid trailing padding: "
            f"observed={len(trailing)} expected_zero_or={expected_java_padding} "
            f"target_section={target_section}"
        )
    return target_state_id


def decode_auto_player_action_observation(
    kind, observation, target_position, dimension="minecraft:overworld"
):
    """Resolve the exact target state from an ordered Block Update or Chunk Data event."""
    if kind == "block-update":
        return {**observation, "source": "block-update"} if observation["position"] == target_position else None
    if kind != "chunk-data":
        raise ValueError(f"unknown automatic M3 action observation kind: {kind}")
    chunk_coordinates, packet_body = observation
    target_chunk = (target_position[0] // 16, target_position[2] // 16)
    if chunk_coordinates != target_chunk:
        return None
    chunk_dimension = "auto" if dimension in (
        "minecraft:the_nether",
        "minecraft:the_end",
    ) else dimension
    state_id = decode_chunk_target_block_state(packet_body, target_position, chunk_dimension)
    return {
        "packetId": 36,
        "position": target_position,
        "stateId": state_id,
        "source": "chunk-data",
    }


def read_exact(sock, count):
    if not isinstance(count, int) or count < 0 or count > MAX_PROTOCOL_FRAME_BYTES:
        raise ValueError(
            f"requested protocol read is outside the {MAX_PROTOCOL_FRAME_BYTES}-byte bound"
        )
    result = bytearray()
    while len(result) < count:
        block = sock.recv(count - len(result))
        if not block:
            raise EOFError(f"closed after {len(result)} of {count} bytes")
        result.extend(block)
    return bytes(result)


def read_socket_varint(sock):
    encoded = bytearray()
    for _ in range(5):
        encoded.extend(read_exact(sock, 1))
        if not encoded[-1] & 0x80:
            value, _ = decode_varint(encoded)
            if value < 0 or value > MAX_PROTOCOL_FRAME_BYTES:
                raise ValueError(
                    f"protocol frame length is outside the {MAX_PROTOCOL_FRAME_BYTES}-byte bound"
                )
            return value
    raise ValueError("VarInt too long")


def packet(body):
    return encode_varint(len(body)) + body


def handshake(host, port, next_state):
    hostname = host.encode("utf-8")
    body = (
        encode_varint(0)
        + encode_varint(763)
        + encode_varint(len(hostname))
        + hostname
        + port.to_bytes(2, "big")
        + encode_varint(next_state)
    )
    return packet(body)


def protocol_fragment_chunks(frame, profile):
    if profile == "one-byte":
        return [frame[index : index + 1] for index in range(len(frame))]
    if profile == "uneven":
        chunks = []
        offset = 0
        index = 0
        while offset < len(frame):
            size = FRAGMENTATION_UNEVEN_WRITE_SIZES[index % len(FRAGMENTATION_UNEVEN_WRITE_SIZES)]
            chunks.append(frame[offset : offset + size])
            offset += size
            index += 1
        return chunks
    raise ValueError(f"unknown Protocol 763 fragmentation profile: {profile}")


def send_fragmented_protocol_frames(sock, frames, profile):
    if profile not in FRAGMENTATION_PROFILES:
        raise ValueError(f"unknown Protocol 763 fragmentation profile: {profile}")
    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    write_sizes_by_frame = []
    for frame in frames:
        chunks = protocol_fragment_chunks(frame, profile)
        write_sizes_by_frame.append([len(chunk) for chunk in chunks])
        for chunk in chunks:
            sock.sendall(chunk)
            time.sleep(FRAGMENTATION_WRITE_DELAY_SECONDS)
    return {
        "strategy": "application_write_fragmentation",
        "profile": profile,
        "tcpNoDelay": True,
        "requestedInterWriteDelayMs": int(FRAGMENTATION_WRITE_DELAY_SECONDS * 1000),
        "frameCount": len(frames),
        "frameBytes": [len(frame) for frame in frames],
        "writeSizesByFrame": write_sizes_by_frame,
        "writeCount": sum(len(sizes) for sizes in write_sizes_by_frame),
        "bytesSent": sum(map(len, frames)),
        "wireSegmentBoundariesObserved": False,
    }


def verify_status(host, port, timeout):
    validate_probe_timeout(timeout)
    request = packet(encode_varint(0))
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        # Deliberately coalesce handshake and status request into one TCP write.
        sock.sendall(handshake(host, port, 1) + request)
        frame = read_exact(sock, read_socket_varint(sock))
        packet_id, offset = decode_varint(frame)
        json_size, offset = decode_varint(frame, offset)
        if json_size < 0 or json_size > MAX_PROTOCOL_FRAME_BYTES or json_size != len(frame) - offset:
            raise ValueError("invalid status JSON length")
        status = json.loads(frame[offset : offset + json_size])
        assert packet_id == 0, f"unexpected status packet {packet_id}"
        assert status["version"]["name"] == "1.20.1", status
        assert status["version"]["protocol"] == 763, status
        print(f"STATUS_OK version={status['version']['name']} protocol=763")
        return status


def decode_play_packet_frame(wire, compression_enabled, *, allow_set_compression=True):
    first_id, offset = decode_varint(wire)
    if not compression_enabled and allow_set_compression and first_id == 3:
        threshold, _ = decode_varint(wire, offset)
        return first_id, None, threshold, False

    compressed_frame = False
    if compression_enabled:
        data_length, offset = decode_varint(wire)
        if data_length < 0 or data_length > MAX_DECOMPRESSED_PACKET_BYTES:
            raise ValueError(
                f"decompressed packet length is outside the {MAX_DECOMPRESSED_PACKET_BYTES}-byte bound"
            )
        compressed_frame = data_length != 0
        body = wire[offset:] if data_length == 0 else decompress_bounded(wire[offset:], data_length)
    else:
        body = wire

    packet_id, _ = decode_varint(body)
    return packet_id, body, None, compressed_frame


def read_play_packet(sock, compression_enabled, *, allow_set_compression=True):
    wire = read_exact(sock, read_socket_varint(sock))
    return decode_play_packet_frame(
        wire,
        compression_enabled,
        allow_set_compression=allow_set_compression,
    )


def wait_for_player_action_release(
    sock,
    release_path,
    timeout,
    compression_enabled,
    compression_threshold,
    position,
    expected_initial_state_id,
    max_response_packet_count,
):
    """Wait for the synchronized START barrier while servicing live Play packets."""
    deadline = time.monotonic() + timeout
    receive_buffer = bytearray()
    packet_count = 0
    total_body_bytes = 0
    keepalive_responses = 0

    while True:
        release_ready = release_path.exists()
        if release_ready and release_path.is_symlink():
            raise ValueError("M3 player-action barrier release cannot be a symlink")
        remaining = deadline - time.monotonic()
        if remaining <= 0 and not release_ready:
            raise TimeoutError(
                f"M3 player-action barrier was not released within {timeout:g}s: {release_path}"
            )
        if release_ready and not receive_buffer:
            wait_interval = 0
        else:
            if remaining <= 0:
                raise TimeoutError(
                    "M3 player-action barrier did not finish reading a Protocol 763 frame before timeout"
                )
            wait_interval = min(0.05, remaining)
        try:
            readable, _, _ = select.select([sock], [], [], wait_interval)
        except InterruptedError:
            continue
        if not readable:
            if release_ready and not receive_buffer:
                break
            continue
        chunk = sock.recv(65_536)
        if not chunk:
            raise ConnectionError("server closed the player session while waiting at the START barrier")
        receive_buffer.extend(chunk)
        if len(receive_buffer) > MAX_PROTOCOL_FRAME_BYTES + 65_541:
            raise ValueError("M3 player-action barrier receive buffer exceeded its frame bound")

        while receive_buffer:
            try:
                frame_length, frame_header_bytes = decode_varint(receive_buffer)
            except EOFError:
                break
            if frame_length < 0 or frame_length > MAX_PROTOCOL_FRAME_BYTES:
                raise ValueError("M3 player-action barrier received an out-of-bounds Protocol 763 frame")
            frame_end = frame_header_bytes + frame_length
            if len(receive_buffer) < frame_end:
                break
            wire = bytes(receive_buffer[frame_header_bytes:frame_end])
            del receive_buffer[:frame_end]
            packet_id, body, threshold, _ = decode_play_packet_frame(
                wire,
                compression_enabled,
                allow_set_compression=False,
            )
            if threshold is not None or body is None:
                raise ValueError("server changed compression while the M3 START barrier was active")
            packet_count += 1
            total_body_bytes += len(body)
            validate_response_budget(packet_count, 0, total_body_bytes, max_response_packet_count)

            if packet_id == 35:
                _, offset = decode_varint(body)
                keep_alive_id = body[offset : offset + 8]
                if len(keep_alive_id) != 8 or offset + 8 != len(body):
                    raise ValueError("invalid keep-alive packet while waiting at the M3 START barrier")
                send_play_packet(
                    sock,
                    18,
                    keep_alive_id,
                    compression_enabled,
                    compression_threshold,
                )
                keepalive_responses += 1
            elif packet_id == 60:
                _, offset = decode_varint(body)
                teleport_id_offset = offset + 33  # Position, rotation, and relative flags.
                if len(body) <= teleport_id_offset:
                    raise ValueError("short player-position synchronization at the M3 START barrier")
                teleport_id, _ = decode_varint(body, teleport_id_offset)
                send_play_packet(
                    sock,
                    0,
                    encode_varint(teleport_id),
                    compression_enabled,
                    compression_threshold,
                )
            elif packet_id in (BLOCK_UPDATE_PACKET_ID, CHUNK_DELTA_UPDATE_PACKET_ID):
                updates = decode_block_updates(body)
                changed = [
                    update
                    for update in updates
                    if update["position"] == tuple(position)
                    and update["stateId"] != expected_initial_state_id
                ]
                if changed:
                    raise ValueError(
                        "M3 target changed before the synchronized START barrier was released: "
                        f"expected_state_id={expected_initial_state_id} updates={changed[-8:]}"
                    )
            elif packet_id == 26:
                raise ConnectionError("server sent Disconnect while the M3 START barrier was active")

    if (
        release_path.is_symlink()
        or not release_path.is_file()
        or release_path.read_text(encoding="utf-8") != "release\n"
    ):
        raise ValueError("M3 player-action barrier release must be a valid regular file")
    return {
        "keepAliveResponses": keepalive_responses,
        "packetsObserved": packet_count,
    }


def wait_for_server_close(sock, timeout, compression_enabled, compression_threshold):
    """Keep a verified play session alive and answer keep-alives until the server closes it."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            packet_id, body, threshold, _ = read_play_packet(
                sock, compression_enabled, allow_set_compression=False
            )
        except socket.timeout:
            continue
        except (ConnectionResetError, EOFError):
            return
        if packet_id == 35:
            _, offset = decode_varint(body)
            keep_alive_id = body[offset : offset + 8]
            if len(keep_alive_id) != 8:
                raise ValueError("short keep-alive id while holding the verified player session")
            send_play_packet(
                sock,
                18,
                keep_alive_id,
                compression_enabled,
                compression_threshold,
            )
    raise TimeoutError(f"server did not close the verified player session within {timeout:g} seconds")


def hold_open_and_answer_keepalives(
    sock, duration, compression_enabled, compression_threshold
):
    """Keep the bounded test session live while servicing Protocol 763 keep-alives."""
    deadline = time.monotonic() + duration
    keepalive_responses = 0
    other_packets = 0
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return keepalive_responses, other_packets
        # Preserve partially read packet frames across normal server pacing. A
        # short per-read timeout would discard their prefix when read_exact
        # raises, desynchronizing this client's TCP stream.
        sock.settimeout(remaining)
        try:
            packet_id, body, _threshold, _ = read_play_packet(
                sock, compression_enabled, allow_set_compression=False
            )
        except socket.timeout:
            continue
        except (ConnectionResetError, EOFError) as error:
            raise ConnectionError(
                "server closed the verified player session during its bounded hold"
            ) from error

        if packet_id == 35:
            _, offset = decode_varint(body)
            keep_alive_id = body[offset : offset + 8]
            if len(keep_alive_id) != 8 or offset + 8 != len(body):
                raise ValueError("invalid keep-alive packet while holding the verified player session")
            send_play_packet(
                sock,
                18,
                keep_alive_id,
                compression_enabled,
                compression_threshold,
            )
            keepalive_responses += 1
        else:
            other_packets += 1


def decompress_bounded(data, expected_length):
    if expected_length <= 0 or expected_length > MAX_DECOMPRESSED_PACKET_BYTES:
        raise ValueError(
            f"decompressed packet length is outside the {MAX_DECOMPRESSED_PACKET_BYTES}-byte bound"
        )
    decompressor = zlib.decompressobj()
    try:
        body = decompressor.decompress(data, MAX_DECOMPRESSED_PACKET_BYTES + 1)
    except zlib.error as error:
        raise ValueError("invalid compressed Minecraft packet") from error
    if len(body) > MAX_DECOMPRESSED_PACKET_BYTES or decompressor.unconsumed_tail:
        raise ValueError(
            f"decompressed packet exceeds the {MAX_DECOMPRESSED_PACKET_BYTES}-byte bound"
        )
    if not decompressor.eof:
        raise ValueError("compressed Minecraft packet ended before the zlib stream completed")
    if decompressor.unused_data:
        raise ValueError("compressed Minecraft packet has trailing data")
    if len(body) != expected_length:
        raise ValueError("invalid decompressed packet length")
    return body


def validate_probe_timeout(timeout):
    if not math.isfinite(timeout) or timeout <= 0 or timeout > MAX_PROBE_TIMEOUT_SECONDS:
        raise ValueError(
            f"probe timeout must be positive and at most {MAX_PROBE_TIMEOUT_SECONDS:g} seconds"
        )


def validate_response_budget(
    packet_count,
    chunk_count,
    total_body_bytes,
    max_response_packet_count=MAX_RESPONSE_PACKET_COUNT,
):
    if packet_count > max_response_packet_count:
        raise ValueError(
            f"server packet count {packet_count} exceeded the {max_response_packet_count}-packet probe limit"
        )
    if chunk_count > MAX_RESPONSE_CHUNK_COUNT:
        raise ValueError(
            f"server chunk count {chunk_count} exceeded the {MAX_RESPONSE_CHUNK_COUNT}-chunk probe limit"
        )
    if total_body_bytes > MAX_TOTAL_RESPONSE_BODY_BYTES:
        raise ValueError(
            f"server response body reached {total_body_bytes} bytes, exceeding the "
            f"{MAX_TOTAL_RESPONSE_BODY_BYTES}-byte response-body probe limit"
        )


def send_play_packet(sock, packet_id, payload, compression_enabled, threshold):
    sock.sendall(encode_play_packet(packet_id, payload, compression_enabled, threshold))


def encode_play_packet(packet_id, payload, compression_enabled, threshold):
    body = encode_varint(packet_id) + payload
    if compression_enabled:
        if len(body) >= threshold:
            body = encode_varint(len(body)) + zlib.compress(body)
        else:
            body = b"\x00" + body
    return packet(body)


def m3_player_action_overflow_burst(packet_count, compression_enabled, compression_threshold):
    """Build one bounded Protocol 763 write that crosses the Rust queue frame limit."""
    if not isinstance(packet_count, int) or not 1 <= packet_count <= 1024:
        raise ValueError("M3 queue-overflow packet count must be between 1 and 1024")
    frames = bytearray()
    for sequence in range(1, packet_count + 1):
        payload = player_action_payload(1, (0, 80, 0), 1, sequence)
        frames.extend(
            encode_play_packet(
                PLAYER_ACTION_PACKET_ID,
                payload,
                compression_enabled,
                compression_threshold,
            )
        )
    return bytes(frames)


def m3_player_book_update_byte_overflow_frames(packet_id, byte_limit):
    """Build valid, maximum-sized 1.20.1 Book Update packets that cross only the byte bound."""
    if not isinstance(packet_id, int) or not 0 <= packet_id <= 0x7FFFFFFF:
        raise ValueError("M3 Book Update packet ID must be a nonnegative protocol VarInt")
    if not isinstance(byte_limit, int) or not 1 <= byte_limit <= 128 * 1024 * 1024:
        raise ValueError("M3 packet queue byte limit must be between 1 and 128 MiB")

    player_action = encode_play_packet(
        PLAYER_ACTION_PACKET_ID,
        player_action_payload(1, (0, 80, 0), 1, 1),
        False,
        None,
    )
    page = b"x" * M3_BOOK_UPDATE_MAX_PAGE_CHARS
    page_entry = encode_varint(len(page)) + page
    book_payload = (
        encode_varint(0)
        + encode_varint(M3_BOOK_UPDATE_MAX_PAGES)
        + page_entry * M3_BOOK_UPDATE_MAX_PAGES
        + b"\x00"
    )
    book_update = encode_play_packet(packet_id, book_payload, False, None)
    if len(book_update) > MAX_PROTOCOL_FRAME_BYTES:
        raise ValueError("maximum Book Update exceeds the bounded Protocol 763 packet frame")

    byte_overflow_count = (byte_limit - len(player_action)) // len(book_update) + 1
    if byte_overflow_count <= 0 or byte_overflow_count + 1 >= M3_QUEUE_MAX_FRAMES:
        raise ValueError("the advertised byte limit cannot be isolated below the queue frame limit")

    return [player_action, *([book_update] * byte_overflow_count)], len(book_update)


def player_action_payload(action, position, direction, sequence):
    if action not in (0, 1, 2):
        raise ValueError("Protocol 763 Player Action must be start, abort, or stop destroy block")
    if not 0 <= direction <= 5:
        raise ValueError("Protocol 763 block face must be between 0 and 5")
    if not 1 <= sequence <= (1 << 31) - 1:
        raise ValueError("Protocol 763 Player Action sequence must be a positive VarInt")
    return (
        encode_varint(action)
        + encoded_block_position(position)
        + bytes((direction,))
        + encode_varint(sequence)
    )


def player_interact_block_payload(position, face, sequence):
    """Encode one exact vanilla main-hand Player Interact Block request (Protocol 763)."""
    if len(position) != 3 or not all(isinstance(value, int) and not isinstance(value, bool) for value in position):
        raise ValueError("M3 block-placement support must be an x,y,z integer triple")
    face_ids = {"down": 0, "up": 1, "north": 2, "south": 3, "west": 4, "east": 5}
    if face not in face_ids:
        raise ValueError("M3 block-placement face must be down, up, north, south, west, or east")
    if not isinstance(sequence, int) or isinstance(sequence, bool) or not 1 <= sequence <= (1 << 31) - 1:
        raise ValueError("M3 block-placement sequence must be a positive Protocol 763 VarInt")
    hit_position = {
        "down": (0.5, 0.0, 0.5),
        "up": (0.5, 1.0, 0.5),
        "north": (0.5, 0.5, 0.0),
        "south": (0.5, 0.5, 1.0),
        "west": (0.0, 0.5, 0.5),
        "east": (1.0, 0.5, 0.5),
    }[face]
    return (
        encode_varint(0)  # Hand.MAIN_HAND
        + encoded_block_position(position)
        + encode_varint(face_ids[face])
        + struct.pack(">fff", *hit_position)
        + b"\x00"  # BlockHitResult.isInsideBlock=false
        + encode_varint(sequence)
    )


def selected_hotbar_slot_payload(slot):
    if not isinstance(slot, int) or isinstance(slot, bool) or not 0 <= slot <= 8:
        raise ValueError("Protocol 763 selected hotbar slot must be between 0 and 8")
    return struct.pack(">h", slot)


def player_action_target_from_view(position, rotation, distance=0.7):
    if len(position) != 3 or len(rotation) != 2:
        raise ValueError("M3 player view requires a position triple and yaw/pitch pair")
    if not all(math.isfinite(value) for value in (*position, *rotation, distance)):
        raise ValueError("M3 player view contains a non-finite position or angle")
    if not 0.0 < distance <= 6.0:
        raise ValueError("M3 player view target distance must be between zero and six blocks")
    yaw = math.radians(rotation[0])
    pitch = math.radians(rotation[1])
    look = (
        -math.sin(yaw) * math.cos(pitch),
        -math.sin(pitch),
        math.cos(yaw) * math.cos(pitch),
    )
    eye_position = (position[0], position[1] + 1.62, position[2])
    point = tuple(eye_position[index] + distance * look[index] for index in range(3))
    return tuple(math.floor(value) for value in point)


def player_view_ray_block_intersection_distance(
    position,
    rotation,
    block_position,
    maximum_distance=M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE,
):
    """Return the entry distance where the player's server view ray meets a unit block cell."""
    if len(position) != 3 or len(rotation) != 2 or len(block_position) != 3:
        raise ValueError("M3 block ray intersection requires a position, rotation, and block position")
    if not all(math.isfinite(value) for value in (*position, *rotation, maximum_distance)):
        raise ValueError("M3 block ray intersection contains a non-finite position or distance")
    if not 0.0 < maximum_distance <= 6.0:
        raise ValueError("M3 block ray intersection distance must be between zero and six blocks")
    if any(not isinstance(value, int) or isinstance(value, bool) for value in block_position):
        raise ValueError("M3 block ray intersection target must use integer block coordinates")

    yaw = math.radians(rotation[0])
    pitch = math.radians(rotation[1])
    direction = (
        -math.sin(yaw) * math.cos(pitch),
        -math.sin(pitch),
        math.cos(yaw) * math.cos(pitch),
    )
    origin = (position[0], position[1] + 1.62, position[2])
    entry = 0.0
    exit = maximum_distance
    for origin_axis, direction_axis, minimum, maximum in zip(
        origin,
        direction,
        block_position,
        (coordinate + 1 for coordinate in block_position),
    ):
        if abs(direction_axis) < 1e-12:
            if not minimum <= origin_axis <= maximum:
                return None
            continue
        first = (minimum - origin_axis) / direction_axis
        second = (maximum - origin_axis) / direction_axis
        entry = max(entry, min(first, second))
        exit = min(exit, max(first, second))
        if entry > exit:
            return None
    if exit < 0.0 or entry > maximum_distance:
        return None
    return max(0.0, entry)


def player_view_ray_block_positions(position, rotation, maximum_distance):
    """Enumerate bounded voxel candidates crossed by the server-authoritative view ray."""
    if len(position) != 3 or len(rotation) != 2:
        raise ValueError("M3 ray candidates require a position triple and yaw/pitch pair")
    if not all(math.isfinite(value) for value in (*position, *rotation, maximum_distance)):
        raise ValueError("M3 ray candidates contain a non-finite position, angle, or distance")
    if not 0.0 < maximum_distance <= 6.0:
        raise ValueError("M3 ray candidate distance must be between zero and six blocks")

    yaw = math.radians(rotation[0])
    pitch = math.radians(rotation[1])
    direction = (
        -math.sin(yaw) * math.cos(pitch),
        -math.sin(pitch),
        math.cos(yaw) * math.cos(pitch),
    )
    origin = (position[0], position[1] + 1.62, position[2])
    sample_count = max(1, math.ceil(maximum_distance * 64))
    candidates = []
    seen = set()
    for sample_index in range(sample_count + 1):
        distance = maximum_distance * sample_index / sample_count
        point = tuple(origin[index] + distance * direction[index] for index in range(3))
        axis_cells = []
        for coordinate in point:
            nearest_grid_line = round(coordinate)
            if math.isclose(coordinate, nearest_grid_line, rel_tol=0.0, abs_tol=1e-9):
                axis_cells.append((nearest_grid_line - 1, nearest_grid_line))
            else:
                axis_cells.append((math.floor(coordinate),))
        for x in axis_cells[0]:
            for y in axis_cells[1]:
                for z in axis_cells[2]:
                    candidate = (x, y, z)
                    if candidate not in seen:
                        seen.add(candidate)
                        candidates.append(candidate)
    return candidates


def player_view_ray_adjacent_block_after_target(position, rotation, block_position):
    """Return the unique adjacent cell reached when the server view ray exits a block."""
    if len(position) != 3 or len(rotation) != 2 or len(block_position) != 3:
        raise ValueError("M3 adjacent block selection requires a position, rotation, and block position")
    if not all(math.isfinite(value) for value in (*position, *rotation)):
        raise ValueError("M3 adjacent block selection contains a non-finite position or angle")
    if any(not isinstance(value, int) or isinstance(value, bool) for value in block_position):
        raise ValueError("M3 adjacent block selection requires integer block coordinates")

    yaw = math.radians(rotation[0])
    pitch = math.radians(rotation[1])
    origins = (position[0], position[1] + 1.62, position[2])
    directions = (
        -math.sin(yaw) * math.cos(pitch),
        -math.sin(pitch),
        math.cos(yaw) * math.cos(pitch),
    )
    entries = []
    exits = []
    steps = []
    for origin, direction, coordinate in zip(origins, directions, block_position):
        minimum = coordinate
        maximum = coordinate + 1
        if abs(direction) < 1e-12:
            if not minimum < origin < maximum:
                raise ValueError("M3 server view ray does not pass through the target block interior")
            entries.append(float("-inf"))
            exits.append(float("inf"))
            steps.append(0)
            continue
        first = (minimum - origin) / direction
        second = (maximum - origin) / direction
        entries.append(min(first, second))
        exits.append(max(first, second))
        steps.append(1 if direction > 0.0 else -1)

    ray_entry = max(entries)
    ray_exit = min(exits)
    if ray_entry < 0.0 or not math.isfinite(ray_exit) or ray_exit <= ray_entry + 1e-9:
        raise ValueError("M3 server view ray does not enter the target block from outside")
    exit_axes = [
        axis
        for axis, distance in enumerate(exits)
        if math.isclose(distance, ray_exit, rel_tol=0.0, abs_tol=1e-9)
    ]
    if len(exit_axes) != 1:
        raise ValueError("M3 server view ray exits the target block through an ambiguous edge")

    adjacent = list(block_position)
    exiting_axis = exit_axes[0]
    if steps[exiting_axis] == 0:
        raise ValueError("M3 server view ray has no unique adjacent block")
    adjacent[exiting_axis] += steps[exiting_axis]
    return tuple(adjacent)


def select_m3_player_action_target_from_server_updates(
    observations,
    position,
    rotation,
    *,
    require_adjacent_pair=False,
    require_block_update=False,
    dimension="minecraft:overworld",
):
    """Choose the nearest updated non-Air block on the server-authoritative view ray."""
    maximum_distance = 6.0 if require_adjacent_pair else M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE
    ray_candidates_by_chunk = collections.defaultdict(list)
    for candidate in player_view_ray_block_positions(position, rotation, maximum_distance):
        ray_candidates_by_chunk[(candidate[0] // 16, candidate[2] // 16)].append(candidate)
    latest_by_position = {}
    block_update_positions = set()
    for observation_index, (kind, observation) in enumerate(observations):
        if kind == "block-update":
            candidates = (observation,)
        elif kind == "chunk-data":
            chunk_coordinates, _packet_body = observation
            candidates = (
                decode_auto_player_action_observation(
                    "chunk-data", observation, candidate, dimension
                )
                for candidate in ray_candidates_by_chunk.get(chunk_coordinates, ())
            )
        else:
            raise ValueError(f"unknown automatic M3 action observation kind: {kind}")
        for candidate in candidates:
            if candidate is None:
                continue
            if not isinstance(candidate, dict):
                raise ValueError("M3 server Block Update observation must be an object")
            block_position = candidate.get("position")
            state_id = candidate.get("stateId")
            if (
                not isinstance(block_position, tuple)
                or len(block_position) != 3
                or not isinstance(state_id, int)
                or isinstance(state_id, bool)
                or state_id < 0
            ):
                raise ValueError("M3 server Block Update observation has invalid position or state ID")
            ray_entry_distance = player_view_ray_block_intersection_distance(
                position,
                rotation,
                block_position,
                maximum_distance=maximum_distance,
            )
            if ray_entry_distance is not None:
                latest_by_position[block_position] = {
                    "position": block_position,
                    "stateId": state_id,
                    "rayEntryDistance": ray_entry_distance,
                    "observationIndex": observation_index,
                    "source": candidate.get("source", kind),
                }
                if kind == "block-update":
                    block_update_positions.add(block_position)

    candidates = [
        candidate
        for candidate in latest_by_position.values()
        if candidate["stateId"] > 0
        and (not require_block_update or candidate["position"] in block_update_positions)
    ]
    if not candidates:
        return None
    nearest_distance = min(candidate["rayEntryDistance"] for candidate in candidates)
    nearest = [
        candidate
        for candidate in candidates
        if math.isclose(candidate["rayEntryDistance"], nearest_distance, rel_tol=0.0, abs_tol=1e-9)
    ]
    if len(nearest) != 1:
        return None
    selected = nearest[0]
    if require_adjacent_pair:
        secondary_position = player_view_ray_adjacent_block_after_target(
            position,
            rotation,
            selected["position"],
        )
        secondary = latest_by_position.get(secondary_position)
        if secondary is None or secondary["stateId"] <= 0:
            return None
        secondary_distance = player_view_ray_block_intersection_distance(
            position,
            rotation,
            secondary_position,
            maximum_distance=maximum_distance,
        )
        if secondary_distance is None or secondary_distance <= selected["rayEntryDistance"]:
            return None
    return {
        "position": selected["position"],
        "stateId": selected["stateId"],
        "rayEntryDistance": selected["rayEntryDistance"],
        "candidateUpdateCount": len(candidates),
        "source": selected["source"],
    }


def resolve_m3_player_action_initial_state_id(requested, observed_updates):
    if requested != "auto":
        if not isinstance(requested, int) or isinstance(requested, bool) or requested <= 0:
            raise ValueError("M3 player break initial state ID must be a positive integer or auto")
        return requested
    observed = [update["stateId"] for update in observed_updates if update["stateId"] > 0]
    if not observed:
        raise ValueError("M3 client did not observe a non-Air target state before the break")
    return observed[-1]


def resolve_m3_sequential_player_action_initial_state_id(
    requested,
    observed_updates,
    first_action_state_id,
):
    state_id = resolve_m3_player_action_initial_state_id(requested, observed_updates)
    if not observed_updates or observed_updates[-1]["stateId"] != state_id:
        raise ValueError(
            "M3 client must still observe the exact prepared state at the sequential target before breaking it: "
            f"expected_state_id={state_id} updates={observed_updates[-8:]}"
        )
    if state_id != first_action_state_id:
        raise ValueError(
            "M3 sequential player-action target does not match the first prepared state: "
            f"first_state_id={first_action_state_id} second_state_id={state_id}"
        )
    return state_id


def resolve_m3_fallback_player_action_initial_state_id(
    observed_updates,
    first_action_state_id,
):
    if not observed_updates:
        raise ValueError(
            "M3 fallback action requires a different non-Air block first; "
            "no post-handoff target update was observed"
        )
    state_id = observed_updates[-1]["stateId"]
    if state_id <= 0 or state_id == first_action_state_id:
        raise ValueError(
            "M3 fallback action requires the same target to change to a different non-Air block first: "
            f"first_state_id={first_action_state_id} updates={observed_updates[-8:]}"
        )
    return state_id


def m3_player_action_final_state_is_accepted(
    expected_final_state_id,
    observed_state_id,
    initial_state_id,
    *,
    allow_java_fallback_state=False,
):
    if observed_state_id == expected_final_state_id:
        return True
    return (
        allow_java_fallback_state
        and expected_final_state_id == 0
        and observed_state_id > 0
        and observed_state_id != initial_state_id
    )


def wait_for_m3_player_action_state_transition(
    sock,
    position,
    previous_state_id,
    timeout,
    compression_enabled,
    compression_threshold,
    max_response_packet_count,
):
    """Wait for a server-authored non-Air replacement at the exact action cell."""
    deadline = time.monotonic() + timeout
    updates = []
    packet_count = 0
    total_body_bytes = 0
    while time.monotonic() < deadline:
        sock.settimeout(max(0.01, min(timeout, deadline - time.monotonic())))
        try:
            packet_id, body, _threshold, _compressed_frame = read_play_packet(
                sock, compression_enabled, allow_set_compression=False
            )
        except socket.timeout:
            continue
        if body is None:
            raise EOFError("M3 client disconnected while awaiting the Java-owned fallback baseline")
        packet_count += 1
        total_body_bytes += len(body)
        validate_response_budget(packet_count, 0, total_body_bytes, max_response_packet_count)
        if packet_id == 35:
            _, offset = decode_varint(body)
            keep_alive_id = body[offset : offset + 8]
            if len(keep_alive_id) != 8:
                raise ValueError("short Keep Alive while awaiting the Java-owned fallback baseline")
            send_play_packet(sock, 18, keep_alive_id, compression_enabled, compression_threshold)
            continue
        update = decode_block_update(body, position)
        if update is None:
            continue
        updates.append(update)
        if update["stateId"] > 0 and update["stateId"] != previous_state_id:
            sock.settimeout(timeout)
            print(
                "M3_PLAYER_BLOCK_FALLBACK_BASELINE_OBSERVED "
                f"position={position} previous_state_id={previous_state_id} "
                f"state_id={update['stateId']} packets={packet_count}",
                flush=True,
            )
            return updates
    sock.settimeout(timeout)
    raise TimeoutError(
        "the Java-owned callback did not send a different non-Air state for the exact fallback target "
        f"within {timeout:g}s: position={position} previous_state_id={previous_state_id} "
        f"updates={updates[-8:]}"
    )


def perform_m3_player_block_break(
    sock,
    position,
    spawn_position,
    expected_initial_state_id,
    timeout,
    compression_enabled,
    compression_threshold,
    max_response_packet_count,
    initial_block_updates=None,
    expected_final_state_id=0,
    allow_abrupt_disconnect=False,
    disconnect_after_stop_ms=None,
    allow_handoff_failure_disconnect=False,
    select_hotbar_slot=None,
    action_sequence_start=1,
    additional_positions=(),
    expected_inventory_packet_id=None,
    expected_inventory_item_id=None,
    expected_inventory_item_count=None,
    reject_duplicate_start=False,
    acknowledged_abort_handoff=False,
    initial_block_id="minecraft:glass",
    allow_java_fallback_state=False,
    ready_file=None,
    release_file=None,
    stop_ready_file=None,
    stop_release_file=None,
    abort_release_file=None,
    abort_consumed_file=None,
    expect_disconnect_before_stop=False,
):
    if len(position) != 3 or not all(isinstance(value, int) for value in position):
        raise ValueError("M3 player break target must be an x,y,z integer triple")
    initial_block_updates = [] if initial_block_updates is None else list(initial_block_updates)
    if not isinstance(expected_initial_state_id, int) or expected_initial_state_id <= 0:
        raise ValueError("M3 player break requires the server's exact non-air initial block-state ID")
    if (
        not isinstance(expected_final_state_id, int)
        or isinstance(expected_final_state_id, bool)
        or not 0 <= expected_final_state_id <= 1_048_575
    ):
        raise ValueError("M3 player break final block-state ID is outside its bounded protocol range")
    if (
        not isinstance(action_sequence_start, int)
        or isinstance(action_sequence_start, bool)
        or not 1
        <= action_sequence_start
        <= (1 << 31) - 1 - (4 if acknowledged_abort_handoff else 2)
    ):
        raise ValueError("M3 player break action sequence start is outside the bounded Protocol 763 range")
    unmatched_abort_sequence = action_sequence_start
    canceled_start_sequence = action_sequence_start + 1 if acknowledged_abort_handoff else None
    canceled_abort_sequence = action_sequence_start + 2 if acknowledged_abort_handoff else None
    start_sequence = action_sequence_start + (3 if acknowledged_abort_handoff else 1)
    stop_sequence = start_sequence + 1
    if (ready_file is None) != (release_file is None):
        raise ValueError("M3 player-action barrier requires both ready and release file paths")
    if (stop_ready_file is None) != (stop_release_file is None):
        raise ValueError("M3 START/STOP barrier requires both ready and release file paths")
    if (abort_release_file is None) != (abort_consumed_file is None):
        raise ValueError("M3 START/ABORT barrier requires both release and consumed file paths")
    if abort_release_file is not None and (
        ready_file is None
        or stop_ready_file is not None
        or reject_duplicate_start
        or acknowledged_abort_handoff
        or expect_disconnect_before_stop
        or allow_abrupt_disconnect
        or disconnect_after_stop_ms is not None
        or allow_handoff_failure_disconnect
        or additional_positions
        or expected_inventory_item_id is not None
    ):
        raise ValueError("M3 acknowledged ABORT action requires one isolated barrier-controlled block break")
    if expect_disconnect_before_stop and (
        ready_file is None
        or reject_duplicate_start
        or acknowledged_abort_handoff
        or allow_abrupt_disconnect
        or disconnect_after_stop_ms is not None
        or additional_positions
        or expected_inventory_item_id is not None
    ):
        raise ValueError(
            "overlapping player-action fail-closed probe requires one synchronized isolated START and no STOP"
        )
    if stop_ready_file is not None and (
        Path(stop_ready_file) == Path(stop_release_file)
        or any(Path(path).exists() or Path(path).is_symlink() for path in (stop_ready_file, stop_release_file))
    ):
        raise ValueError("M3 START/STOP barrier files must be distinct and new")
    if abort_release_file is not None and (
        len({Path(ready_file), Path(release_file), Path(abort_release_file), Path(abort_consumed_file)}) != 4
        or any(
            Path(path).exists() or Path(path).is_symlink()
            for path in (abort_release_file, abort_consumed_file)
        )
    ):
        raise ValueError("M3 START/ABORT barrier files must be distinct and new")
    additional_positions = tuple(additional_positions)
    if any(
        len(other_position) != 3
        or not all(isinstance(value, int) and not isinstance(value, bool) for value in other_position)
        or tuple(other_position) == tuple(position)
        for other_position in additional_positions
    ):
        raise ValueError("M3 additional player-action targets must be distinct integer block positions")
    if len({
        expected_inventory_packet_id is None,
        expected_inventory_item_id is None,
        expected_inventory_item_count is None,
    }) != 1:
        raise ValueError("M3 after-action inventory expectations must include packet ID, item ID, and count")
    if reject_duplicate_start and (
        allow_abrupt_disconnect
        or disconnect_after_stop_ms is not None
        or allow_handoff_failure_disconnect
        or additional_positions
        or expected_inventory_item_id is not None
    ):
        raise ValueError("M3 duplicate START rejection must be an isolated single-target action")
    if acknowledged_abort_handoff and (
        reject_duplicate_start
        or allow_abrupt_disconnect
        or disconnect_after_stop_ms is not None
        or allow_handoff_failure_disconnect
        or additional_positions
        or expected_inventory_item_id is not None
    ):
        raise ValueError("M3 acknowledged ABORT handoff must be an isolated single-target action")
    if expected_inventory_item_id is not None:
        if (
            not 0 <= expected_inventory_packet_id <= 255
            or expected_inventory_item_id < 0
            or not 1 <= expected_inventory_item_count <= 127
        ):
            raise ValueError("M3 after-action inventory expectation is outside its bounded protocol fields")
    if not initial_block_updates or initial_block_updates[-1]["stateId"] != expected_initial_state_id:
        raise ValueError(
            "M3 client must observe the exact prepared block state as its last target update before breaking it: "
            f"expected={expected_initial_state_id} updates={initial_block_updates[-8:]}"
        )
    target_center = tuple(value + 0.5 for value in position)
    eye_position = (spawn_position[0], spawn_position[1] + 1.62, spawn_position[2])
    distance_squared = sum((target_center[index] - eye_position[index]) ** 2 for index in range(3))
    if distance_squared > 36.0:
        raise ValueError(
            f"M3 player break target {position} is outside the six-block server reach from {spawn_position}"
        )

    if select_hotbar_slot is not None:
        selected_slot_payload = selected_hotbar_slot_payload(select_hotbar_slot)
        send_play_packet(
            sock,
            UPDATE_SELECTED_SLOT_PACKET_ID,
            selected_slot_payload,
            compression_enabled,
            compression_threshold,
        )
        print(
            f"M3_CLIENT_HOTBAR_SLOT_SELECTED slot={select_hotbar_slot} "
            f"packet_id={UPDATE_SELECTED_SLOT_PACKET_ID} exact_protocol=true",
            flush=True,
        )

    start_barrier = {"keepAliveResponses": 0, "packetsObserved": 0}
    if ready_file is not None:
        ready_path = Path(ready_file)
        release_path = Path(release_file)
        if ready_path == release_path or ready_path.exists() or release_path.exists():
            raise ValueError("M3 player-action barrier files must be distinct and new")
        if ready_path.is_symlink() or release_path.is_symlink():
            raise ValueError("M3 player-action barrier paths cannot be symlinks")
        ready_path.parent.mkdir(parents=True, exist_ok=True)
        ready_temporary_path = ready_path.with_name(f"{ready_path.name}.tmp")
        if ready_temporary_path.exists() or ready_temporary_path.is_symlink():
            raise ValueError("M3 player-action barrier ready staging path must be new")
        ready_temporary_path.write_text("ready\n", encoding="utf-8")
        ready_temporary_path.replace(ready_path)
        print(f"M3_PLAYER_BREAK_BARRIER_READY path={ready_path}", flush=True)
        start_barrier = wait_for_player_action_release(
            sock,
            release_path,
            timeout,
            compression_enabled,
            compression_threshold,
            position,
            expected_initial_state_id,
            max_response_packet_count,
        )
        print(f"M3_PLAYER_BREAK_BARRIER_RELEASED path={release_path}", flush=True)

    if reject_duplicate_start:
        duplicate_sequence = action_sequence_start + 1
        sock.sendall(
            encode_play_packet(
                PLAYER_ACTION_PACKET_ID,
                player_action_payload(0, position, 1, action_sequence_start),
                compression_enabled,
                compression_threshold,
            )
            + encode_play_packet(
                PLAYER_ACTION_PACKET_ID,
                player_action_payload(0, position, 1, duplicate_sequence),
                compression_enabled,
                compression_threshold,
            )
        )
        print(
            "M3_PLAYER_BLOCK_BREAK_DUPLICATE_START_SENT "
            f"position={position} first_sequence={action_sequence_start} "
            f"duplicate_sequence={duplicate_sequence} coalesced_write=true",
            flush=True,
        )
        deadline = time.monotonic() + timeout
        action_ack_sequences = set()
        target_updates = []
        packet_count = 0
        total_body_bytes = 0
        while time.monotonic() < deadline:
            sock.settimeout(min(0.1, max(0.01, deadline - time.monotonic())))
            try:
                packet_id, body, threshold, _compressed_frame = read_play_packet(
                    sock, compression_enabled, allow_set_compression=False
                )
            except socket.timeout:
                continue
            except (ConnectionResetError, EOFError):
                break
            packet_count += 1
            total_body_bytes += 0 if body is None else len(body)
            validate_response_budget(
                packet_count,
                0,
                total_body_bytes,
                max_response_packet_count,
            )
            if packet_id == 35:
                _, offset = decode_varint(body)
                keep_alive_id = body[offset : offset + 8]
                if len(keep_alive_id) != 8:
                    raise ValueError("short keep-alive id during the duplicate M3 player-action probe")
                send_play_packet(
                    sock,
                    18,
                    keep_alive_id,
                    compression_enabled,
                    compression_threshold,
                )
            elif packet_id == PLAYER_ACTION_RESPONSE_PACKET_ID:
                _, offset = decode_varint(body)
                sequence, end = decode_varint(body, offset)
                if end != len(body) or sequence not in (action_sequence_start, duplicate_sequence):
                    raise ValueError("invalid M3 duplicate-start action acknowledgement")
                action_ack_sequences.add(sequence)
            elif packet_id in (BLOCK_UPDATE_PACKET_ID, CHUNK_DELTA_UPDATE_PACKET_ID):
                update = decode_block_update(body, position)
                if update is not None:
                    target_updates.append(update)
        else:
            raise TimeoutError(
                "M3 duplicate START was not rejected by closing the player session within the bounded wait"
            )

        changed_target_updates = [
            update for update in target_updates if update["stateId"] != expected_initial_state_id
        ]
        if duplicate_sequence in action_ack_sequences:
            raise ValueError(
                "the Java-owned player session acknowledged the duplicate M3 START that Rust must reject"
            )
        if changed_target_updates:
            raise ValueError(
                "the duplicate M3 START changed the prepared Java-owned target before fail-closed shutdown: "
                f"updates={changed_target_updates[-8:]}"
            )
        result = {
            "position": list(position),
            "firstStartSequence": action_sequence_start,
            "duplicateStartSequence": duplicate_sequence,
            "duplicateStartRejected": True,
            "serverClosed": True,
            "acknowledgedSequences": sorted(action_ack_sequences),
            "targetUpdates": target_updates,
            "targetUnchanged": True,
            "packetsObserved": packet_count,
        }
        print(
            "M3_PLAYER_BLOCK_BREAK_DUPLICATE_START_REJECTED "
            f"position={position} initial_state_id={expected_initial_state_id} "
            f"first_sequence={action_sequence_start} duplicate_sequence={duplicate_sequence} "
            f"duplicate_ack=false target_unchanged=true server_closed=true "
            f"coalesced_write=true packets={packet_count}",
            flush=True,
        )
        return result

    send_play_packet(
        sock,
        PLAYER_ACTION_PACKET_ID,
        player_action_payload(1, position, 1, unmatched_abort_sequence),
        compression_enabled,
        compression_threshold,
    )

    if acknowledged_abort_handoff:
        send_play_packet(
            sock,
            PLAYER_ACTION_PACKET_ID,
            player_action_payload(0, position, 1, canceled_start_sequence),
            compression_enabled,
            compression_threshold,
        )
        send_play_packet(
            sock,
            PLAYER_ACTION_PACKET_ID,
            player_action_payload(1, position, 1, canceled_abort_sequence),
            compression_enabled,
            compression_threshold,
        )
        print(
            "M3_PLAYER_BLOCK_BREAK_ACKNOWLEDGED_ABORT_HANDOFF_SENT "
            f"position={position} start_sequence={canceled_start_sequence} "
            f"abort_sequence={canceled_abort_sequence} transaction_probe_expected=true",
            flush=True,
        )

    send_play_packet(
        sock,
        PLAYER_ACTION_PACKET_ID,
        player_action_payload(0, position, 1, start_sequence),
        compression_enabled,
        compression_threshold,
    )
    start_sent_at = time.monotonic()
    if stop_ready_file is not None:
        ready_path = Path(stop_ready_file)
        ready_path.parent.mkdir(parents=True, exist_ok=True)
        staged_path = ready_path.with_name(f"{ready_path.name}.tmp")
        if staged_path.exists() or staged_path.is_symlink():
            raise ValueError("M3 START/STOP barrier staging path must be new")
        staged_path.write_text("ready\n", encoding="ascii")
        staged_path.replace(ready_path)
        print(
            "M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_READY "
            f"position={position} start_sequence={start_sequence} stop_sequence={stop_sequence}",
            flush=True,
        )
    stop_sent = False
    abort_sent = False
    stop_sent_at = None
    stop_barrier_release_observed = False
    post_abort_block_updates = []
    # Give the server-side Survival interaction enough 20 TPS ticks to finish
    # breaking the prepared block with its selected hotbar tool before STOP.
    stop_delay_seconds = M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS
    deadline = start_sent_at + timeout
    action_ack_sequences = set()
    keep_alive_response_monotonic_ns = []
    keep_alive_responses = []
    pre_stop_block_updates = []
    post_stop_block_updates = []
    inventory_updates = []
    additional_block_updates = {tuple(other_position): [] for other_position in additional_positions}
    packet_count = 0
    response_packet_ids = collections.Counter()
    post_stop_block_update_samples = collections.deque(maxlen=MAX_RETAINED_PACKET_DIAGNOSTICS)
    total_body_bytes = 0
    def handoff_failure_disconnect_result():
        result = {
            "position": list(position),
            "unmatchedAbortSequence": unmatched_abort_sequence,
            "startSequence": start_sequence,
            "stopSequence": stop_sequence,
            "unpairedAbortSent": True,
            "acknowledgedAbortHandoff": acknowledged_abort_handoff,
            "canceledStartSequence": canceled_start_sequence,
            "canceledAbortSequence": canceled_abort_sequence,
            "stopSent": True,
            "acknowledgedSequences": sorted(action_ack_sequences),
            "initialBlockUpdates": initial_block_updates,
            "glassUpdateObserved": any(
                update["stateId"] == expected_initial_state_id for update in initial_block_updates
            ),
            "expectedInitialStateId": expected_initial_state_id,
            "expectedFinalStateId": expected_final_state_id,
            "postStopBlockUpdates": post_stop_block_updates,
            "blockUpdates": post_stop_block_updates,
            "postStopObservedBlockUpdates": list(post_stop_block_update_samples),
            "finalStateId": None,
            "packetsObserved": packet_count,
            "handoffFailureDisconnect": True,
            "additionalBlockUpdates": [
                {"position": list(other_position), "updates": updates}
                for other_position, updates in additional_block_updates.items()
            ],
        }
        print(
            "RS_FABRIC_M3_PLAYER_BLOCK_BREAK_HANDOFF_FAILURE_DISCONNECT "
            f"position={position} initial_state_id={expected_initial_state_id} "
            f"start_sent=True stop_sent=True "
            f"start_ack={start_sequence in action_ack_sequences} "
            f"stop_ack={stop_sequence in action_ack_sequences} "
            f"final_state_update_observed={bool(post_stop_block_updates)} "
            f"packets={packet_count}",
            flush=True,
        )
        return result

    def client_initiated_disconnect_result():
        result = {
            "position": list(position),
            "unmatchedAbortSequence": unmatched_abort_sequence,
            "startSequence": start_sequence,
            "stopSequence": stop_sequence,
            "unpairedAbortSent": True,
            "acknowledgedAbortHandoff": acknowledged_abort_handoff,
            "canceledStartSequence": canceled_start_sequence,
            "canceledAbortSequence": canceled_abort_sequence,
            "stopSent": True,
            "acknowledgedSequences": sorted(action_ack_sequences),
            "initialBlockUpdates": initial_block_updates,
            "glassUpdateObserved": any(
                update["stateId"] == expected_initial_state_id for update in initial_block_updates
            ),
            "expectedInitialStateId": expected_initial_state_id,
            "expectedFinalStateId": expected_final_state_id,
            "postStopBlockUpdates": post_stop_block_updates,
            "blockUpdates": post_stop_block_updates,
            "postStopObservedBlockUpdates": list(post_stop_block_update_samples),
            "finalStateId": None,
            "packetsObserved": packet_count,
            "abruptDisconnect": True,
            "clientInitiatedDisconnect": True,
            "additionalBlockUpdates": [
                {"position": list(other_position), "updates": updates}
                for other_position, updates in additional_block_updates.items()
            ],
        }
        sock.close()
        print(
            "M3_PLAYER_BLOCK_BREAK_CLIENT_DISCONNECT_AFTER_STOP "
            f"position={position} initial_state_id={expected_initial_state_id} "
            f"unpaired_abort_sent=True start_sent=True stop_sent=True "
            f"start_ack={start_sequence in action_ack_sequences} "
            f"stop_ack={stop_sequence in action_ack_sequences} "
            f"wait_after_stop_ms={disconnect_after_stop_ms} packets={packet_count}",
            flush=True,
        )
        return result

    while time.monotonic() < deadline:
        if abort_release_file is not None and not abort_sent:
            abort_path = Path(abort_release_file)
            if abort_path.is_symlink():
                raise ValueError("M3 START/ABORT barrier release cannot be a symlink")
            if abort_path.exists():
                if not abort_path.is_file() or abort_path.read_text(encoding="ascii") != "release\n":
                    raise ValueError("M3 START/ABORT barrier release must contain exactly 'release\\n'")
                send_play_packet(
                    sock,
                    PLAYER_ACTION_PACKET_ID,
                    player_action_payload(1, position, 1, stop_sequence),
                    compression_enabled,
                    compression_threshold,
                )
                abort_sent = True
                print(
                    "M3_PLAYER_BLOCK_BREAK_ABORT_SENT "
                    f"position={position} start_sequence={start_sequence} abort_sequence={stop_sequence}",
                    flush=True,
                )
        if abort_sent and abort_consumed_file is not None:
            consumed_path = Path(abort_consumed_file)
            if consumed_path.is_symlink():
                raise ValueError("M3 START/ABORT consumed path cannot be a symlink")
            if consumed_path.exists():
                if not consumed_path.is_file() or consumed_path.read_text(encoding="ascii") != "consumed\n":
                    raise ValueError("M3 START/ABORT consumed file must contain exactly 'consumed\\n'")
                if {start_sequence, stop_sequence}.issubset(action_ack_sequences):
                    result = {
                        "position": list(position),
                        "startSequence": start_sequence,
                        "abortSequence": stop_sequence,
                        "startSent": True,
                        "stopSent": False,
                        "abortSent": True,
                        "abortConsumed": True,
                        "acknowledgedSequences": sorted(action_ack_sequences),
                        "initialBlockUpdates": initial_block_updates,
                        "postAbortBlockUpdates": post_abort_block_updates,
                        "expectedInitialStateId": expected_initial_state_id,
                        "packetsObserved": packet_count,
                    }
                    print(
                        "M3_PLAYER_BLOCK_BREAK_ABORT_CONSUMED_AND_PROMOTED "
                        f"position={position} start_sequence={start_sequence} abort_sequence={stop_sequence} "
                        f"start_ack=true abort_ack=true packets={packet_count}",
                        flush=True,
                    )
                    return result
        if (
            abort_release_file is None
            and not expect_disconnect_before_stop
            and not stop_sent
            and time.monotonic() - start_sent_at >= stop_delay_seconds
        ):
            if stop_release_file is None:
                stop_barrier_release_observed = True
            else:
                release_path = Path(stop_release_file)
                if release_path.is_symlink():
                    raise ValueError("M3 START/STOP barrier release path cannot be a symlink")
                if release_path.exists():
                    if (
                        not release_path.is_file()
                        or release_path.read_text(encoding="ascii") != "release\n"
                    ):
                        raise ValueError("M3 START/STOP barrier release must contain exactly 'release\\n'")
                    stop_barrier_release_observed = True
            if stop_barrier_release_observed:
                if stop_release_file is not None:
                    print(
                        "M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_RELEASED "
                        f"position={position} start_sequence={start_sequence} stop_sequence={stop_sequence}",
                        flush=True,
                    )
                send_play_packet(
                    sock,
                    PLAYER_ACTION_PACKET_ID,
                    player_action_payload(2, position, 1, stop_sequence),
                    compression_enabled,
                    compression_threshold,
                )
                stop_sent = True
                stop_sent_at = time.monotonic() if disconnect_after_stop_ms is not None else None
        if (
            disconnect_after_stop_ms is not None
            and stop_sent
            and stop_sent_at is not None
            and time.monotonic() - stop_sent_at >= disconnect_after_stop_ms / 1000
        ):
            return client_initiated_disconnect_result()
        remaining = deadline - time.monotonic()
        sock.settimeout(min(0.1, max(0.01, remaining)))
        try:
            packet_id, body, threshold, _compressed_frame = read_play_packet(
                sock, compression_enabled, allow_set_compression=False
            )
        except (ConnectionResetError, EOFError):
            if expect_disconnect_before_stop and not stop_sent:
                changed_target_updates = [
                    update
                    for update in pre_stop_block_updates
                    if update["position"] == position
                    and update["stateId"] != expected_initial_state_id
                ]
                if changed_target_updates:
                    raise ValueError(
                        "overlapping M3 START changed its target before STOP: "
                        f"updates={changed_target_updates[-8:]}"
                    )
                result = {
                    "position": list(position),
                    "startSequence": start_sequence,
                    "stopSequence": stop_sequence,
                    "startSent": True,
                    "stopSent": False,
                    "serverClosed": True,
                    "acknowledgedSequences": sorted(action_ack_sequences),
                    "initialBlockUpdates": initial_block_updates,
                    "preStopBlockUpdates": pre_stop_block_updates,
                    "targetUnchanged": True,
                    "expectedInitialStateId": expected_initial_state_id,
                    "packetsObserved": packet_count,
                    "startBarrier": start_barrier,
                }
                print(
                    "M3_PLAYER_BLOCK_BREAK_OVERLAP_FAIL_CLOSED_BEFORE_STOP "
                    f"position={position} start_sequence={start_sequence} stop_sent=false "
                    f"initial_state_id={expected_initial_state_id} changed_target_updates=0 "
                    f"server_closed=true packets={packet_count}",
                    flush=True,
                )
                return result
            if allow_handoff_failure_disconnect and stop_sent:
                return handoff_failure_disconnect_result()
            if not allow_abrupt_disconnect or not stop_sent:
                raise
            result = {
                "position": list(position),
                "unmatchedAbortSequence": unmatched_abort_sequence,
                "startSequence": start_sequence,
                "stopSequence": stop_sequence,
                "unpairedAbortSent": True,
                "acknowledgedAbortHandoff": acknowledged_abort_handoff,
                "canceledStartSequence": canceled_start_sequence,
                "canceledAbortSequence": canceled_abort_sequence,
                "stopSent": True,
                "acknowledgedSequences": sorted(action_ack_sequences),
                "initialBlockUpdates": initial_block_updates,
                "glassUpdateObserved": any(
                    update["stateId"] == expected_initial_state_id for update in initial_block_updates
                ),
                "expectedInitialStateId": expected_initial_state_id,
                "expectedFinalStateId": expected_final_state_id,
                "postStopBlockUpdates": post_stop_block_updates,
                "blockUpdates": post_stop_block_updates,
                "postStopObservedBlockUpdates": list(post_stop_block_update_samples),
                "packetsObserved": packet_count,
                "abruptDisconnect": True,
                "additionalBlockUpdates": [
                    {"position": list(other_position), "updates": updates}
                    for other_position, updates in additional_block_updates.items()
                ],
            }
            print(
                "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT "
                f"position={position} glass_update={result['glassUpdateObserved']} "
                f"initial_state_id={expected_initial_state_id} unpaired_abort_sent=True "
                "start_sent=True stop_sent=True "
                f"start_ack={start_sequence in action_ack_sequences} "
                f"stop_ack={stop_sequence in action_ack_sequences} "
                f"packets={packet_count}",
                flush=True,
            )
            return result
        except socket.timeout:
            continue
        packet_count += 1
        response_packet_ids[packet_id] += 1
        total_body_bytes += 0 if body is None else len(body)
        validate_response_budget(
            packet_count,
            0,
            total_body_bytes,
            max_response_packet_count,
        )
        if packet_id == 35:
            _, offset = decode_varint(body)
            keep_alive_id = body[offset : offset + 8]
            if len(keep_alive_id) != 8:
                raise ValueError("short keep-alive id during the M3 player action")
            send_play_packet(
                sock,
                18,
                keep_alive_id,
                compression_enabled,
                compression_threshold,
            )
            keep_alive_response_time = time.monotonic_ns()
            keep_alive_response_monotonic_ns.append(keep_alive_response_time)
            keep_alive_responses.append(
                {
                    "id": int.from_bytes(keep_alive_id, "big", signed=True),
                    "monotonicNs": keep_alive_response_time,
                }
            )
        elif packet_id == PLAYER_ACTION_RESPONSE_PACKET_ID:
            _, offset = decode_varint(body)
            sequence, end = decode_varint(body, offset)
            if sequence not in range(action_sequence_start, stop_sequence + 1) or end != len(body):
                raise ValueError(f"invalid M3 player-action acknowledgement sequence={sequence}")
            action_ack_sequences.add(sequence)
        elif packet_id in (BLOCK_UPDATE_PACKET_ID, CHUNK_DELTA_UPDATE_PACKET_ID):
            block_updates = decode_block_updates(body)
            if abort_sent:
                post_abort_block_updates.extend(
                    update for update in block_updates if update["position"] == position
                )
            elif stop_sent:
                post_stop_block_update_samples.extend(block_updates)
            else:
                pre_stop_block_updates.extend(block_updates)
            for update in block_updates:
                if stop_sent and update["position"] == position:
                    post_stop_block_updates.append(update)
                if update["position"] in additional_block_updates:
                    additional_block_updates[update["position"]].append(update)
        elif expected_inventory_item_id is not None:
            inventory_update = decode_inventory_contents(
                body,
                expected_inventory_packet_id,
                expected_inventory_item_id,
                expected_inventory_item_count,
            )
            if inventory_update is not None:
                inventory_updates.append(inventory_update)
                if len(inventory_updates) > 1:
                    raise ValueError("M3 player-action callback sent the exact inventory contents packet more than once")
        if (
            stop_sent
            and {start_sequence, stop_sequence}.issubset(action_ack_sequences)
            and post_stop_block_updates
            and m3_player_action_final_state_is_accepted(
                expected_final_state_id,
                post_stop_block_updates[-1]["stateId"],
                expected_initial_state_id,
                allow_java_fallback_state=allow_java_fallback_state,
            )
            and (expected_inventory_item_id is None or len(inventory_updates) == 1)
        ):
            break
    sock.settimeout(timeout)
    if abort_sent:
        raise TimeoutError(
            "M3 owner ABORT did not receive both action acknowledgements after Java consumption: "
            f"ack_sequences={sorted(action_ack_sequences)} packets_observed={packet_count}"
        )
    if not stop_sent or not {start_sequence, stop_sequence}.issubset(action_ack_sequences):
        raise TimeoutError(
            "M3 player break did not receive both START and STOP Java acknowledgements: "
            f"stop_sent={stop_sent} ack_sequences={sorted(action_ack_sequences)}"
        )
    if (
        not post_stop_block_updates
        or not m3_player_action_final_state_is_accepted(
            expected_final_state_id,
            post_stop_block_updates[-1]["stateId"] if post_stop_block_updates else -1,
            expected_initial_state_id,
            allow_java_fallback_state=allow_java_fallback_state,
        )
    ):
        raise TimeoutError(
            f"the Java-owned world did not send the expected final Block Update after STOP for M3 break target "
            f"{position}: expected_state_id={expected_final_state_id} updates={post_stop_block_updates[-8:]} "
            f"packets_observed={packet_count} packet_ids={dict(response_packet_ids)} "
            f"other_post_stop_block_updates={list(post_stop_block_update_samples)}"
        )
    if expected_inventory_item_id is not None and len(inventory_updates) != 1:
        raise TimeoutError(
            "the M3 callback did not send exactly one expected player inventory packet after STOP: "
            f"packet_id={expected_inventory_packet_id} item_id={expected_inventory_item_id} "
            f"count={expected_inventory_item_count} observations={len(inventory_updates)}"
        )
    result = {
        "position": list(position),
        "unmatchedAbortSequence": unmatched_abort_sequence,
        "startSequence": start_sequence,
        "stopSequence": stop_sequence,
        "unpairedAbortSent": True,
        "acknowledgedAbortHandoff": acknowledged_abort_handoff,
        "canceledStartSequence": canceled_start_sequence,
        "canceledAbortSequence": canceled_abort_sequence,
        "acknowledgedSequences": sorted(action_ack_sequences),
        "initialBlockUpdates": initial_block_updates,
        "glassUpdateObserved": initial_block_id == "minecraft:glass" and any(
            update["stateId"] == expected_initial_state_id for update in initial_block_updates
        ),
        "initialBlockId": initial_block_id,
        "expectedInitialStateId": expected_initial_state_id,
        "expectedFinalStateId": expected_final_state_id,
        "postStopBlockUpdates": post_stop_block_updates,
        "blockUpdates": post_stop_block_updates,
        "postStopObservedBlockUpdates": list(post_stop_block_update_samples),
        "finalStateId": post_stop_block_updates[-1]["stateId"],
        "packetsObserved": packet_count,
        "keepAliveResponseMonotonicNs": keep_alive_response_monotonic_ns,
        "keepAliveResponses": keep_alive_responses,
        "inventoryUpdates": inventory_updates,
        "additionalBlockUpdates": [
            {"position": list(other_position), "updates": updates}
            for other_position, updates in additional_block_updates.items()
        ],
    }
    print(
        f"M3_PLAYER_BLOCK_BREAK_KEEPALIVE responses={len(keep_alive_responses)}",
        flush=True,
    )
    print(
        "M3_PLAYER_BLOCK_BREAK_OK "
        f"position={position} "
        f"{'glass_update' if initial_block_id == 'minecraft:glass' else 'baseline_update'}="
        f"{any(update['stateId'] == expected_initial_state_id for update in initial_block_updates)} "
        f"initial_state_id={expected_initial_state_id} "
        f"unpaired_abort_sent={result['unpairedAbortSent']} "
        f"acknowledged_abort_handoff={result['acknowledgedAbortHandoff']} "
        f"start_ack={start_sequence in action_ack_sequences} "
        f"stop_ack={stop_sequence in action_ack_sequences} "
        f"sequence_start={action_sequence_start} sequence_end={stop_sequence} "
        f"ack_sequences={','.join(map(str, sorted(action_ack_sequences)))} "
        f"air_update={result['finalStateId'] == 0} "
        f"final_state_id={result['finalStateId']} packets={packet_count}",
        flush=True,
    )
    return result


def decode_login_plugin_request(body):
    packet_id, offset = decode_varint(body)
    if packet_id != 4:
        raise ValueError(f"expected Login Plugin Request packet 4, received {packet_id}")
    message_id, offset = decode_varint(body, offset)
    channel_size, offset = decode_varint(body, offset)
    if message_id < 0 or channel_size < 0 or channel_size > 32767 or channel_size > len(body) - offset:
        raise ValueError(f"invalid Login Plugin Request channel length {channel_size}")
    channel = body[offset : offset + channel_size].decode("utf-8", errors="strict")
    offset += channel_size
    return {"messageId": message_id, "channel": channel, "payloadBytes": len(body) - offset}


def client_settings_payload(view_distance=2):
    locale = b"en_us"
    return (
        encode_varint(len(locale))
        + locale
        + struct.pack(">b", view_distance)
        + encode_varint(0)  # chat mode: enabled
        + b"\x01"  # chat colors
        + b"\x7f"  # displayed skin parts
        + encode_varint(1)  # main hand: right
        + b"\x00"  # text filtering
        + b"\x01"  # server listing
    )


def expected_chunks_around(spawn_position):
    center_x = math.floor(spawn_position[0]) // 16
    center_z = math.floor(spawn_position[2]) // 16
    return {
        (center_x + x, center_z + z)
        for x in range(-4, 5)
        for z in range(-4, 5)
        if x * x + z * z <= 16
    }


def encoded_block_position(position):
    x, y, z = position
    if not -(1 << 25) <= x < (1 << 25) or not -(1 << 25) <= z < (1 << 25):
        raise ValueError("block update X/Z coordinate is outside Minecraft's packed position range")
    if not -(1 << 11) <= y < (1 << 11):
        raise ValueError("block update Y coordinate is outside Minecraft's packed position range")
    packed = ((x & 0x3FFFFFF) << 38) | ((z & 0x3FFFFFF) << 12) | (y & 0xFFF)
    return packed.to_bytes(8, "big")


def decode_block_updates(body):
    """Decode single-cell and section-delta block updates from Protocol 763."""
    packet_id, offset = decode_varint(body)
    if packet_id == BLOCK_UPDATE_PACKET_ID:
        if len(body) - offset < 9:
            return []
        packed_position = int.from_bytes(body[offset : offset + 8], "big")
        x = packed_position >> 38
        z = (packed_position >> 12) & 0x3FFFFFF
        y = packed_position & 0xFFF
        if x & (1 << 25):
            x -= 1 << 26
        if z & (1 << 25):
            z -= 1 << 26
        if y & (1 << 11):
            y -= 1 << 12
        state_id, end = decode_varint(body, offset + 8)
        if state_id < 0 or end != len(body):
            return []
        return [{"packetId": packet_id, "position": (x, y, z), "stateId": state_id}]
    if packet_id != CHUNK_DELTA_UPDATE_PACKET_ID or len(body) - offset < 9:
        return []

    packed_section_position = int.from_bytes(body[offset : offset + 8], "big")
    offset += 8

    def signed_coordinate(value, bits):
        value &= (1 << bits) - 1
        sign_bit = 1 << (bits - 1)
        return value - (1 << bits) if value & sign_bit else value

    section_x = signed_coordinate(packed_section_position >> 42, 22)
    section_y = signed_coordinate(packed_section_position, 20)
    section_z = signed_coordinate(packed_section_position >> 20, 22)
    update_count, offset = decode_varint(body, offset)
    if update_count < 1 or update_count > 4096:
        return []

    updates = []
    seen_local_positions = set()
    for _ in range(update_count):
        packed_update, offset = decode_varlong(body, offset)
        local_position = packed_update & 0xFFF
        state_id = packed_update >> 12
        if state_id > 0x7FFFFFFF or local_position in seen_local_positions:
            return []
        seen_local_positions.add(local_position)
        local_x = (local_position >> 8) & 0xF
        local_y = local_position & 0xF
        local_z = (local_position >> 4) & 0xF
        updates.append(
            {
                "packetId": packet_id,
                "position": (
                    (section_x << 4) + local_x,
                    (section_y << 4) + local_y,
                    (section_z << 4) + local_z,
                ),
                "stateId": state_id,
            }
        )
    if offset != len(body):
        return []
    return updates


def decode_block_update(body, expected_position=None):
    """Recognize a Protocol 763 block update, optionally at one exact position."""
    updates = decode_block_updates(body)
    if expected_position is None:
        return updates[0] if updates else None
    return next((update for update in updates if update["position"] == expected_position), None)


def decode_inventory_contents(
    body,
    expected_packet_id,
    expected_item_id=None,
    expected_item_count=None,
    *,
    expect_empty=False,
    record_empty=False,
):
    """Decode the bounded 1.20.1 player inventory packet used by the M3 save fixture."""
    if not isinstance(expected_packet_id, int) or isinstance(expected_packet_id, bool) or not 0 <= expected_packet_id <= 255:
        raise ValueError("expected inventory packet ID must be between 0 and 255")
    packet_id, offset = decode_varint(body)
    if packet_id != expected_packet_id:
        return None
    if expect_empty:
        if record_empty:
            raise ValueError("an empty inventory expectation cannot also record populated inventory updates")
        if expected_item_id is not None or expected_item_count is not None:
            raise ValueError("empty inventory expectation cannot include an item ID or count")
    elif (
        not isinstance(expected_item_id, int)
        or isinstance(expected_item_id, bool)
        or expected_item_id < 0
    ):
        raise ValueError("expected inventory item ID must be a non-negative integer")
    elif (
        not isinstance(expected_item_count, int)
        or isinstance(expected_item_count, bool)
        or not 1 <= expected_item_count <= 127
    ):
        raise ValueError("expected inventory item count must be between 1 and 127")
    if offset >= len(body):
        raise ValueError("short Protocol 763 Inventory Contents packet window ID")
    window_id = body[offset]
    offset += 1
    revision, offset = decode_varint(body, offset)
    slot_count, offset = decode_varint(body, offset)
    if window_id != PLAYER_INVENTORY_WINDOW_ID:
        raise ValueError(f"M3 player inventory packet used unexpected window ID {window_id}")
    if slot_count != PLAYER_INVENTORY_SCREEN_SLOT_COUNT:
        raise ValueError(f"M3 player inventory packet used unexpected slot count {slot_count}")

    stacks = []

    def read_stack(location):
        nonlocal offset
        if offset >= len(body):
            raise ValueError("truncated Protocol 763 ItemStack presence flag")
        present = body[offset]
        offset += 1
        if present not in (0, 1):
            raise ValueError("invalid Protocol 763 ItemStack presence flag")
        if not present:
            return
        item_id, offset = decode_varint(body, offset)
        if offset >= len(body):
            raise ValueError("truncated Protocol 763 ItemStack count")
        item_count = body[offset]
        offset += 1
        if item_id < 0 or item_count < 1:
            raise ValueError("invalid Protocol 763 ItemStack item ID or count")
        # Fixture items are neither damageable nor NBT-synced; Minecraft writes a null NBT tag.
        if offset >= len(body) or body[offset] != 0:
            raise ValueError("M3 inventory packet contained unexpected ItemStack NBT")
        offset += 1
        stacks.append((location, item_id, item_count))

    for slot in range(slot_count):
        read_stack(slot)
    read_stack("carried")
    if offset != len(body):
        raise ValueError("trailing bytes in Protocol 763 Inventory Contents packet")
    if expect_empty:
        if stacks:
            raise ValueError(f"M3 player inventory packet was not empty: {stacks}")
        return {
            "packetId": packet_id,
            "windowId": window_id,
            "revision": revision,
            "slotCount": slot_count,
            "screenSlot": None,
            "itemId": None,
            "itemCount": 0,
            "allEmpty": True,
        }
    if not stacks:
        if record_empty:
            return {
                "packetId": packet_id,
                "windowId": window_id,
                "revision": revision,
                "slotCount": slot_count,
                "screenSlot": None,
                "itemId": None,
                "itemCount": 0,
                "allEmpty": True,
            }
        return None
    expected_slot = PLAYER_INVENTORY_SCREEN_SLOT_ZERO
    if stacks != [(expected_slot, expected_item_id, expected_item_count)]:
        raise ValueError(
            "M3 player inventory packet did not contain exactly the persisted diamond in screen slot 36: "
            f"actual={stacks} expected={(expected_slot, expected_item_id, expected_item_count)}"
        )
    return {
        "packetId": packet_id,
        "windowId": window_id,
        "revision": revision,
        "slotCount": slot_count,
        "screenSlot": expected_slot,
        "itemId": expected_item_id,
        "itemCount": expected_item_count,
    }


def decode_empty_player_slot_update(body, expected_packet_id):
    """Recognize one Protocol 763 sync for the empty main-hand hotbar slot."""
    if (
        not isinstance(expected_packet_id, int)
        or isinstance(expected_packet_id, bool)
        or not 0 <= expected_packet_id <= 255
    ):
        raise ValueError("expected player slot update packet ID must be between 0 and 255")
    packet_id, offset = decode_varint(body)
    if packet_id != expected_packet_id:
        return None
    if offset >= len(body):
        raise ValueError("short Protocol 763 ScreenHandlerSlotUpdate sync ID")
    sync_id = body[offset]
    offset += 1
    revision, offset = decode_varint(body, offset)
    if len(body) - offset < 2:
        raise ValueError("short Protocol 763 ScreenHandlerSlotUpdate slot")
    slot = int.from_bytes(body[offset : offset + 2], "big", signed=True)
    offset += 2
    if sync_id != PLAYER_INVENTORY_WINDOW_ID or slot != PLAYER_INVENTORY_SCREEN_SLOT_ZERO:
        return None
    if offset >= len(body):
        raise ValueError("short Protocol 763 player slot ItemStack")
    present = body[offset]
    offset += 1
    if present not in (0, 1):
        raise ValueError("invalid Protocol 763 player slot ItemStack presence flag")
    if present:
        item_id, offset = decode_varint(body, offset)
        if offset >= len(body):
            raise ValueError("truncated Protocol 763 player slot ItemStack count")
        count = body[offset]
        offset += 1
        if offset >= len(body) or body[offset] != 0 or offset + 1 != len(body):
            raise ValueError("M3 placement hotbar slot update contained unexpected ItemStack NBT")
        raise ValueError(
            "M3 placement did not consume exactly one Stone from the selected hotbar slot: "
            f"item_id={item_id} count={count}"
        )
    if offset != len(body):
        raise ValueError("trailing bytes in Protocol 763 empty player slot update")
    return {
        "packetId": packet_id,
        "syncId": sync_id,
        "revision": revision,
        "screenSlot": slot,
        "allEmpty": True,
    }


def perform_m3_player_block_placement(
    sock,
    support_position,
    spawn_position,
    initial_block_updates,
    initial_inventory_updates,
    expected_stone_item_id,
    expected_inventory_packet_id,
    expected_slot_update_packet_id,
    expected_stone_state_id,
    timeout,
    compression_enabled,
    compression_threshold,
    max_response_packet_count,
    *,
    face="up",
    sequence=1,
    await_disconnect_after_crash=False,
):
    if len(support_position) != 3 or not all(
        isinstance(value, int) and not isinstance(value, bool) for value in support_position
    ):
        raise ValueError("M3 block-placement support must be an x,y,z integer triple")
    if not isinstance(expected_stone_state_id, int) or isinstance(expected_stone_state_id, bool) or expected_stone_state_id <= 0:
        raise ValueError("M3 block placement requires the exact non-Air Stone block-state ID")
    if not any(
        update.get("itemId") == expected_stone_item_id and update.get("itemCount") == 1
        for update in initial_inventory_updates
    ):
        raise ValueError("Protocol 763 client did not receive exactly one Stone before placement")
    initial_support = next(
        (update for update in reversed(initial_block_updates) if update.get("stateId", 0) > 0),
        None,
    )
    if initial_support is None:
        raise ValueError("Protocol 763 client did not observe the prepared non-Air placement support")
    support_center = tuple(value + 0.5 for value in support_position)
    eye_position = (spawn_position[0], spawn_position[1] + 1.62, spawn_position[2])
    distance_squared = sum((support_center[index] - eye_position[index]) ** 2 for index in range(3))
    if distance_squared > 36.0:
        raise ValueError(
            f"M3 placement support {support_position} is outside the six-block server reach from {spawn_position}"
        )
    offsets = {
        "down": (0, -1, 0),
        "up": (0, 1, 0),
        "north": (0, 0, -1),
        "south": (0, 0, 1),
        "west": (-1, 0, 0),
        "east": (1, 0, 0),
    }
    offset = offsets.get(face)
    if offset is None:
        raise ValueError("M3 block-placement face must be down, up, north, south, west, or east")
    target = tuple(support_position[index] + offset[index] for index in range(3))
    send_play_packet(
        sock,
        PLAYER_INTERACT_BLOCK_PACKET_ID,
        player_interact_block_payload(support_position, face, sequence),
        compression_enabled,
        compression_threshold,
    )
    print(
        "M3_CLIENT_BLOCK_PLACEMENT_SENT "
        f"packet_id={PLAYER_INTERACT_BLOCK_PACKET_ID} support={support_position} face={face} "
        f"target={target} sequence={sequence} main_hand=true inside_block=false",
        flush=True,
    )

    deadline = time.monotonic() + timeout
    acknowledgements = set()
    block_updates = []
    inventory_updates = []
    keep_alive_responses = []
    packet_count = 0
    total_body_bytes = 0
    while time.monotonic() < deadline:
        sock.settimeout(max(0.001, deadline - time.monotonic()))
        try:
            packet_id, body, threshold, compressed_frame = read_play_packet(
                sock, compression_enabled, allow_set_compression=False
            )
        except socket.timeout:
            break
        except (EOFError, ConnectionResetError):
            if not await_disconnect_after_crash:
                raise
            print(
                "M3_CLIENT_PLACEMENT_CRASH_DISCONNECT observed=true sequence_ack=false "
                "target_block_update=false inventory_update=false durability_receipt=false",
                flush=True,
            )
            return {
                "support": list(support_position),
                "target": list(target),
                "face": face,
                "sequence": sequence,
                "acknowledgedSequences": [],
                "blockUpdates": [],
                "inventoryUpdates": [],
                "packetsObserved": packet_count,
                "keepAliveResponseMonotonicNs": keep_alive_responses,
                "crashDisconnectObserved": True,
            }
        if threshold is not None:
            raise ValueError("M3 placement received a second Set Compression packet")
        packet_count += 1
        total_body_bytes += len(body)
        validate_response_budget(
            packet_count,
            0,
            total_body_bytes,
            max_response_packet_count,
        )
        if packet_id == 35:
            _, offset = decode_varint(body)
            keep_alive_id = body[offset : offset + 8]
            if len(keep_alive_id) != 8 or offset + 8 != len(body):
                raise ValueError("M3 placement received an invalid Keep Alive packet")
            response_time = time.monotonic_ns()
            keep_alive_responses.append(response_time)
            send_play_packet(
                sock,
                18,
                keep_alive_id,
                compression_enabled,
                compression_threshold,
            )
        elif await_disconnect_after_crash:
            if packet_id in (PLAYER_ACTION_RESPONSE_PACKET_ID, expected_slot_update_packet_id):
                raise ValueError(
                    "M3 placement crash profile received a durability-gated action or inventory packet "
                    f"before disconnect: packet_id={packet_id}"
                )
            response_packet_id, _ = decode_varint(body)
            if response_packet_id == expected_inventory_packet_id:
                raise ValueError(
                    "M3 placement crash profile received an InventoryS2CPacket before disconnect"
                )
            if packet_id in (BLOCK_UPDATE_PACKET_ID, CHUNK_DELTA_UPDATE_PACKET_ID):
                update = decode_block_update(body, target)
                if update is not None:
                    raise ValueError(
                        "M3 placement crash profile received a target Block Update before disconnect: "
                        f"{update}"
                    )
        elif packet_id == PLAYER_ACTION_RESPONSE_PACKET_ID:
            _, offset = decode_varint(body)
            acknowledged_sequence, end = decode_varint(body, offset)
            if end != len(body):
                raise ValueError("M3 placement acknowledgement contains trailing bytes")
            if acknowledged_sequence == sequence:
                acknowledgements.add(acknowledged_sequence)
        elif packet_id in (BLOCK_UPDATE_PACKET_ID, CHUNK_DELTA_UPDATE_PACKET_ID):
            update = decode_block_update(body, target)
            if update is not None:
                block_updates.append(update)
        slot_update = decode_empty_player_slot_update(body, expected_slot_update_packet_id)
        if slot_update is not None:
            inventory_updates.append(slot_update)
        full_empty_inventory = decode_inventory_contents(
            body,
            expected_inventory_packet_id,
            expect_empty=True,
        )
        if full_empty_inventory is not None:
            inventory_updates.append(full_empty_inventory)
        if (
            sequence in acknowledgements
            and block_updates
            and block_updates[-1]["stateId"] == expected_stone_state_id
            and len(inventory_updates) == 1
            and inventory_updates[0].get("allEmpty")
        ):
            break
    if await_disconnect_after_crash:
        raise TimeoutError(
            "M3 placement crash profile did not observe the forced Java process disconnect; "
            f"packets={packet_count} acknowledgements={sorted(acknowledgements)} "
            f"block_updates={block_updates[-4:]} inventory_updates={inventory_updates[-4:]}"
        )
    if sequence not in acknowledgements:
        raise TimeoutError(
            f"M3 placement did not receive the exact Vanilla sequence acknowledgement {sequence}: "
            f"acknowledgements={sorted(acknowledgements)}"
        )
    if not block_updates or block_updates[-1]["stateId"] != expected_stone_state_id:
        raise TimeoutError(
            "the Java-owned world did not send the exact placed Stone Block Update: "
            f"target={target} expected_state_id={expected_stone_state_id} updates={block_updates[-8:]}"
        )
    if len(inventory_updates) != 1 or not inventory_updates[0].get("allEmpty"):
        raise TimeoutError(
            "Vanilla did not send exactly one empty selected-hotbar inventory update after placement: "
            f"slot_packet_id={expected_slot_update_packet_id} inventory_packet_id={expected_inventory_packet_id} "
            f"updates={inventory_updates[-8:]}"
        )
    result = {
        "support": list(support_position),
        "target": list(target),
        "face": face,
        "sequence": sequence,
        "acknowledgedSequences": sorted(acknowledgements),
        "blockUpdates": block_updates,
        "inventoryUpdates": inventory_updates,
        "packetsObserved": packet_count,
        "keepAliveResponseMonotonicNs": keep_alive_responses,
    }
    print(
        "M3_PLAYER_BLOCK_PLACEMENT_OK "
        f"support={support_position} target={target} face={face} sequence={sequence} "
        f"stone_state_id={expected_stone_state_id} vanilla_ack=true stone_update=true "
        f"stone_consumed=true packets={packet_count}",
        flush=True,
    )
    return result


def verify_login_and_chunks(
    host,
    port,
    timeout,
    *,
    username="Phase1Smoke",
    require_fixed_spawn=True,
    max_response_packet_count=MAX_RESPONSE_PACKET_COUNT,
    expect_block_update=None,
    expect_second_block_update=None,
    expect_inventory_packet_id=None,
    expect_inventory_item_id=None,
    expect_inventory_item_count=None,
    record_empty_inventory_updates=False,
    expect_empty_inventory_packet_id=None,
    expect_inventory_after_m3_break=False,
    break_block_position=None,
    place_block_position=None,
    place_block_face="up",
    place_block_final_state_id=0,
    place_block_slot_update_packet_id=None,
    place_await_disconnect=False,
    break_block_state_id=None,
    break_block_final_state_id=0,
    break_block_select_hotbar_slot=None,
    break_block_forward=False,
    player_action_dimension="minecraft:overworld",
    expected_respawn_dimensions=None,
    allow_abrupt_disconnect=False,
    disconnect_after_stop_ms=None,
    allow_second_action_handoff_failure_disconnect=False,
    allow_fallback_second_action_abrupt_disconnect=False,
    allow_uncompressed=False,
    hold_open_until_disconnect=False,
    hold_open_seconds=0.0,
    fragmentation_profile=None,
    m3_queue_overflow_packet_count=None,
    m3_queue_overflow_book_update_packet_id=None,
    m3_queue_overflow_byte_limit=None,
    break_second_block=False,
    break_second_same_block=False,
    expect_block_in_chunk=None,
    expect_second_block_in_chunk=None,
    expect_additional_blocks_in_chunk=None,
    reject_duplicate_start=False,
    break_ready_file=None,
    break_release_file=None,
    break_expect_disconnect_before_stop=False,
    break_stop_ready_file=None,
    break_stop_release_file=None,
    break_abort_release_file=None,
    break_abort_consumed_file=None,
    break_second_action_wait_file=None,
    break_second_action_wait_for_replan=False,
    break_second_action_stop_ready_file=None,
    break_second_action_stop_release_file=None,
    acknowledged_abort_handoff=False,
):
    validate_probe_timeout(timeout)
    validate_offline_username(username)
    if expected_respawn_dimensions is not None and tuple(expected_respawn_dimensions) != (
        "minecraft:the_nether",
        "minecraft:the_end",
    ):
        raise ValueError(
            "the installed M3 dimension-travel probe requires the exact Nether-then-End Respawn sequence"
        )
    expect_block_update_from_spawn = expect_block_update == "auto"
    auto_expected_block_update = expect_block_update_from_spawn
    if expect_block_update_from_spawn:
        expect_block_update = None
    if break_block_position is not None and place_block_position is not None:
        raise ValueError("M3 block break and placement actions cannot share one player session")
    action_target_position = break_block_position if break_block_position is not None else place_block_position
    auto_player_action_target = action_target_position == "auto"
    placement_action = place_block_position is not None
    if (break_ready_file is None) != (break_release_file is None):
        raise ValueError("M3 player-action barrier requires both ready and release file paths")
    if (break_stop_ready_file is None) != (break_stop_release_file is None):
        raise ValueError("M3 START/STOP barrier requires both ready and release file paths")
    if (break_abort_release_file is None) != (break_abort_consumed_file is None):
        raise ValueError("M3 START/ABORT barrier requires both release and consumed file paths")
    if break_abort_release_file is not None and (
        break_ready_file is None
        or break_stop_ready_file is not None
        or break_second_block
        or break_second_same_block
        or reject_duplicate_start
        or place_block_position is not None
    ):
        raise ValueError("M3 acknowledged ABORT action requires one isolated barrier-controlled block break")
    if break_expect_disconnect_before_stop and (
        break_block_position is None
        or break_ready_file is None
        or break_second_block
        or break_second_same_block
        or reject_duplicate_start
        or allow_abrupt_disconnect
        or disconnect_after_stop_ms is not None
        or allow_second_action_handoff_failure_disconnect
        or allow_fallback_second_action_abrupt_disconnect
        or place_block_position is not None
    ):
        raise ValueError(
            "overlapping player-action fail-closed probe requires one synchronized isolated block-break START"
        )
    if break_second_action_wait_file is not None and not break_second_block:
        raise ValueError("M3 second-action barrier requires a sequential adjacent block break")
    if break_second_action_wait_for_replan and break_second_action_wait_file is None:
        raise ValueError("M3 callback-replan barrier requires the first-action barrier file")
    if (break_second_action_stop_ready_file is None) != (break_second_action_stop_release_file is None):
        raise ValueError("M3 second-action START/STOP barrier requires both ready and release files")
    if break_stop_ready_file is not None and (
        break_block_position is None
        or placement_action
        or break_second_block
        or break_second_same_block
        or reject_duplicate_start
    ):
        raise ValueError("M3 START/STOP barrier requires one isolated block-break action")
    if break_abort_release_file is not None and (
        break_second_action_stop_ready_file is not None
        or break_expect_disconnect_before_stop
    ):
        raise ValueError("M3 START/ABORT barrier cannot be combined with another action barrier")
    if break_second_action_wait_for_replan and break_second_action_stop_ready_file is None:
        raise ValueError("M3 callback-replan barrier requires the second-action START/STOP barrier files")
    if break_second_action_stop_ready_file is not None and not break_second_block:
        raise ValueError("M3 second-action START/STOP barrier requires a sequential adjacent block break")
    if break_ready_file is not None and (
        break_block_position is None
        or placement_action
        or break_second_same_block
        or reject_duplicate_start
    ):
        raise ValueError("M3 player-action barrier requires a block-break action without a same-cell fallback")
    if acknowledged_abort_handoff and (
        break_block_position is None
        or placement_action
        or break_second_block
        or break_second_same_block
        or reject_duplicate_start
        or allow_abrupt_disconnect
        or disconnect_after_stop_ms is not None
        or allow_second_action_handoff_failure_disconnect
        or allow_fallback_second_action_abrupt_disconnect
    ):
        raise ValueError("M3 acknowledged ABORT handoff requires one isolated block-break action")
    if placement_action:
        if not isinstance(place_block_final_state_id, int) or isinstance(place_block_final_state_id, bool) or not 0 < place_block_final_state_id <= 1_048_575:
            raise ValueError("M3 placement requires an exact positive final block-state ID")
        if place_block_face not in ("down", "up", "north", "south", "west", "east"):
            raise ValueError("M3 placement face is outside the exact Protocol 763 Direction allowlist")
        if place_block_slot_update_packet_id is None or not isinstance(place_block_slot_update_packet_id, int) or isinstance(place_block_slot_update_packet_id, bool) or not 0 <= place_block_slot_update_packet_id <= 255:
            raise ValueError("M3 placement requires the exact ScreenHandlerSlotUpdate packet ID")
        if expect_inventory_packet_id is None or expect_inventory_item_id is None or expect_inventory_item_count != 1:
            raise ValueError("M3 placement requires one exact initial Stone inventory contents packet")
        if (
            break_second_block
            or break_second_same_block
            or break_block_forward
            or allow_abrupt_disconnect
            or disconnect_after_stop_ms is not None
        ):
            raise ValueError("M3 placement cannot be combined with a block-break disconnect or sequential-action probe")
    if not math.isfinite(hold_open_seconds) or not 0.0 <= hold_open_seconds <= 30.0:
        raise ValueError("hold-open duration must be between zero and 30 seconds")
    if place_await_disconnect and (hold_open_until_disconnect or hold_open_seconds):
        raise ValueError("M3 placement crash disconnect cannot be combined with a client hold")
    if hold_open_until_disconnect and hold_open_seconds:
        raise ValueError("a duration hold cannot be combined with hold-until-disconnect")
    if allow_second_action_handoff_failure_disconnect and not break_second_block:
        raise ValueError("M3 handoff-failure disconnect requires the second block break")
    if allow_fallback_second_action_abrupt_disconnect and not break_second_same_block:
        raise ValueError("M3 fallback crash disconnect requires the same-cell Java fallback break")
    if reject_duplicate_start and break_block_position is None:
        raise ValueError("M3 duplicate START rejection requires one block-break target")
    if reject_duplicate_start and (
        break_second_block
        or allow_abrupt_disconnect
        or disconnect_after_stop_ms is not None
        or allow_second_action_handoff_failure_disconnect
    ):
        raise ValueError("M3 duplicate START rejection cannot be combined with another action fault profile")
    if expect_second_block_in_chunk is not None and expect_block_in_chunk is None:
        raise ValueError("a second chunk-state expectation requires the first chunk-state expectation")
    additional_chunk_expectations = tuple(expect_additional_blocks_in_chunk or ())
    if additional_chunk_expectations and expect_block_in_chunk is None:
        raise ValueError("additional chunk-state expectations require the first chunk-state expectation")
    expected_chunk_blocks = tuple(
        block
        for block in (
            expect_block_in_chunk,
            expect_second_block_in_chunk,
            *additional_chunk_expectations,
        )
        if block is not None
    )
    expected_chunk_positions = [block[:3] for block in expected_chunk_blocks]
    if len(set(expected_chunk_positions)) != len(expected_chunk_positions):
        raise ValueError("chunk-state expectations must identify distinct block positions")
    if allow_second_action_handoff_failure_disconnect and allow_abrupt_disconnect:
        raise ValueError("M3 handoff-failure disconnect cannot be combined with generic abrupt disconnect")
    if allow_fallback_second_action_abrupt_disconnect and (
        allow_abrupt_disconnect
        or disconnect_after_stop_ms is not None
        or allow_second_action_handoff_failure_disconnect
    ):
        raise ValueError("M3 fallback crash disconnect must be isolated to the second same-cell action")
    if disconnect_after_stop_ms is not None:
        if not isinstance(disconnect_after_stop_ms, int) or not 1 <= disconnect_after_stop_ms <= 30_000:
            raise ValueError("M3 client disconnect delay after STOP must be between 1 and 30000 milliseconds")
        if break_block_position is None or allow_abrupt_disconnect or allow_second_action_handoff_failure_disconnect:
            raise ValueError("M3 client disconnect after STOP requires one isolated block-break profile")
    if m3_queue_overflow_packet_count is not None:
        if not 1 <= m3_queue_overflow_packet_count <= 1024:
            raise ValueError("M3 queue-overflow packet count must be between 1 and 1024")
        if not hold_open_until_disconnect:
            raise ValueError("M3 queue-overflow packets require --hold-open-until-disconnect")
        if action_target_position is not None:
            raise ValueError("M3 queue-overflow packets cannot be combined with a block action")
        if break_second_block or break_second_same_block:
            raise ValueError("M3 sequential block breaks cannot be combined with queue-overflow probes")
    if (m3_queue_overflow_book_update_packet_id is None) != (m3_queue_overflow_byte_limit is None):
        raise ValueError("M3 byte-overflow packet ID and byte limit must be provided together")
    if m3_queue_overflow_book_update_packet_id is not None:
        if m3_queue_overflow_packet_count is not None:
            raise ValueError("M3 frame and byte queue-overflow probes cannot be combined")
        if not hold_open_until_disconnect:
            raise ValueError("M3 queue byte-overflow packets require --hold-open-until-disconnect")
        if action_target_position is not None:
            raise ValueError("M3 queue byte-overflow packets cannot be combined with a block action")
        if break_second_block or break_second_same_block:
            raise ValueError("M3 sequential block breaks cannot be combined with queue-overflow probes")
    if len({expect_inventory_packet_id is None, expect_inventory_item_id is None, expect_inventory_item_count is None}) != 1:
        raise ValueError("expected inventory packet ID, item ID, and count must be provided together")
    if record_empty_inventory_updates and (
        expect_inventory_packet_id is None
        or expect_inventory_after_m3_break
        or place_block_position is not None
        or break_block_position is not None
    ):
        raise ValueError(
            "recording empty inventory updates requires an initial populated inventory expectation "
            "without an M3 player action"
        )
    if expect_empty_inventory_packet_id is not None and (
        not isinstance(expect_empty_inventory_packet_id, int)
        or isinstance(expect_empty_inventory_packet_id, bool)
        or not 0 <= expect_empty_inventory_packet_id <= 255
    ):
        raise ValueError("expected empty inventory packet ID must be between 0 and 255")
    if expect_empty_inventory_packet_id is not None and expect_inventory_packet_id is not None:
        raise ValueError("empty and populated inventory expectations are mutually exclusive")
    if expect_inventory_after_m3_break and (
        break_block_position is None or expect_inventory_item_id is None
    ):
        raise ValueError(
            "an after-action inventory expectation requires both an exact inventory packet and an M3 block break"
        )
    username_bytes = username.encode("ascii")
    login_start = packet(
        encode_varint(0) + encode_varint(len(username_bytes)) + username_bytes + b"\x00"
    )
    client_write_fragmentation = None
    handshake_frame = handshake(host, port, 2)
    if fragmentation_profile is not None and fragmentation_profile not in FRAGMENTATION_PROFILES:
        raise ValueError(f"unknown Protocol 763 fragmentation profile: {fragmentation_profile}")
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        if fragmentation_profile is None:
            # Deliberately coalesce handshake and login start into one TCP write.
            coalesced_bytes = handshake_frame + login_start
            sock.sendall(coalesced_bytes)
            client_write_fragmentation = {
                "strategy": "coalesced_application_write",
                "profile": None,
                "tcpNoDelay": False,
                "frameBytes": [len(handshake_frame), len(login_start)],
                "writeSizes": [len(coalesced_bytes)],
                "writeCount": 1,
                "bytesSent": len(coalesced_bytes),
                "wireSegmentBoundariesObserved": False,
            }
        else:
            client_write_fragmentation = send_fragmented_protocol_frames(
                sock,
                (handshake_frame, login_start),
                fragmentation_profile,
            )

        compression_enabled = False
        compression_threshold = None
        spawn_position = None
        spawn_rotation = None
        compression_packets = 0
        compressed_packets = 0
        login_plugin_requests = []
        keep_alive_responses = 0
        chunk_coordinates = []
        chunk_hashes = []
        chunk_block_states = []
        block_updates = []
        second_block_updates = []
        pending_auto_block_updates = []
        inventory_updates = []
        player_action_block_updates = []
        player_action_second_block_updates = []
        pending_player_action_observations = []
        pending_player_action_chunk_data_bytes = 0
        second_break_block_position = None
        packets = []
        packet_counts = collections.Counter()
        respawn_dimensions = []
        response_packet_count = 0
        settings_sent = False
        login_state_complete = False
        total_response_body_bytes = 0
        login_started_at = time.monotonic()
        idle_deadline = login_started_at + timeout
        inventory_observation_deadline = login_started_at + 2 * timeout
        inventory_observation_started = False

        def discover_auto_player_action_target():
            nonlocal action_target_position, break_block_position, second_break_block_position
            if (
                break_block_position is None
                or action_target_position != "auto"
                or spawn_position is None
                or spawn_rotation is None
                or (
                    expected_respawn_dimensions is not None
                    and tuple(respawn_dimensions) != tuple(expected_respawn_dimensions)
                )
            ):
                return False
            selected = select_m3_player_action_target_from_server_updates(
                pending_player_action_observations,
                spawn_position,
                spawn_rotation,
                require_adjacent_pair=break_second_block,
                require_block_update=break_expect_disconnect_before_stop,
                dimension=player_action_dimension,
            )
            if selected is None:
                return False
            action_target_position = selected["position"]
            break_block_position = selected["position"]
            second_break_block_position = (
                selected["position"]
                if break_second_same_block
                else player_view_ray_adjacent_block_after_target(
                    spawn_position,
                    spawn_rotation,
                    selected["position"],
                )
                if break_second_block
                else None
            )
            player_action_block_updates.clear()
            player_action_second_block_updates.clear()
            for kind, observation in pending_player_action_observations:
                update = decode_auto_player_action_observation(
                    kind, observation, action_target_position, player_action_dimension
                )
                if update is not None:
                    player_action_block_updates.append(update)
                if second_break_block_position == action_target_position:
                    if update is not None:
                        player_action_second_block_updates.append(update)
                elif second_break_block_position is not None:
                    update = decode_auto_player_action_observation(
                        kind, observation, second_break_block_position, player_action_dimension
                    )
                    if update is not None:
                        player_action_second_block_updates.append(update)
            print(
                "M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE "
                f"position={action_target_position} state_id={selected['stateId']} "
                f"ray_entry_distance={selected['rayEntryDistance']:.6f} "
                f"candidate_update_count={selected['candidateUpdateCount']} source={selected['source']}",
                flush=True,
            )
            return True

        def remember_auto_player_action_observation(kind, observation):
            nonlocal pending_player_action_chunk_data_bytes
            if kind == "block-update" and spawn_position is not None and spawn_rotation is not None:
                maximum_distance = 6.0 if break_second_block else M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE
                if player_view_ray_block_intersection_distance(
                    spawn_position,
                    spawn_rotation,
                    observation["position"],
                    maximum_distance=maximum_distance,
                ) is None:
                    return
            if len(pending_player_action_observations) >= MAX_PENDING_AUTO_ACTION_OBSERVATIONS:
                raise ValueError("automatic M3 action observation buffer exceeded its packet bound")
            if kind == "chunk-data":
                pending_player_action_chunk_data_bytes += len(observation[1])
                if pending_player_action_chunk_data_bytes > MAX_PENDING_AUTO_ACTION_CHUNK_DATA_BYTES:
                    raise ValueError("automatic M3 action Chunk Data buffer exceeded its 16 MiB bound")
            pending_player_action_observations.append((kind, observation))
            if isinstance(action_target_position, tuple):
                update = decode_auto_player_action_observation(
                    kind, observation, action_target_position, player_action_dimension
                )
                if update is not None:
                    player_action_block_updates.append(update)
            if isinstance(second_break_block_position, tuple):
                update = decode_auto_player_action_observation(
                    kind, observation, second_break_block_position, player_action_dimension
                )
                if update is not None:
                    player_action_second_block_updates.append(update)
            discover_auto_player_action_target()

        while time.monotonic() < idle_deadline:
            try:
                if record_empty_inventory_updates:
                    sock.settimeout(max(0.001, min(timeout, idle_deadline - time.monotonic())))
                packet_id, body, threshold, compressed_frame = read_play_packet(
                    sock,
                    compression_enabled,
                    allow_set_compression=not login_state_complete,
                )
            except socket.timeout:
                break
            response_packet_count += 1
            packet_counts[packet_id] += 1
            if len(packets) < MAX_RETAINED_PACKET_DIAGNOSTICS:
                packets.append((packet_id, None if body is None else len(body), threshold))
            if packet_id == 3 and not login_state_complete:
                compression_enabled = True
                if threshold < 0 or threshold > MAX_DECOMPRESSED_PACKET_BYTES:
                    raise ValueError("invalid Set Compression threshold")
                compression_threshold = threshold
                compression_packets += 1
                total_response_body_bytes += len(encode_varint(packet_id) + encode_varint(threshold))
                validate_response_budget(
                    response_packet_count,
                    len(chunk_coordinates),
                    total_response_body_bytes,
                    max_response_packet_count,
                )
            else:
                compressed_packets += compressed_frame
                next_chunk_count = len(chunk_coordinates) + (packet_id == 36)
                total_response_body_bytes += len(body)
                validate_response_budget(
                    response_packet_count,
                    next_chunk_count,
                    total_response_body_bytes,
                    max_response_packet_count,
                )
                if packet_id == PLAYER_RESPAWN_S2C_PACKET_ID and expected_respawn_dimensions is not None:
                    respawn = decode_player_respawn_dimension(body)
                    dimension = respawn["dimension"]
                    index = len(respawn_dimensions)
                    if (
                        index >= len(expected_respawn_dimensions)
                        or dimension != expected_respawn_dimensions[index]
                    ):
                        raise ValueError(
                            "Protocol 763 Respawn dimension did not match the admitted travel sequence: "
                            f"index={index} observed={dimension} expected="
                            f"{expected_respawn_dimensions[index] if index < len(expected_respawn_dimensions) else 'none'}"
                        )
                    respawn_dimensions.append(dimension)
                    if auto_player_action_target:
                        # Chunk and block observations are dimension-scoped. Drop the old
                        # dimension's candidates and wait for the final Respawn plus its
                        # authoritative position before selecting a target for a live action.
                        spawn_position = None
                        spawn_rotation = None
                        action_target_position = "auto"
                        if break_block_position is not None:
                            break_block_position = "auto"
                        second_break_block_position = None
                        player_action_block_updates.clear()
                        player_action_second_block_updates.clear()
                        pending_player_action_observations.clear()
                        pending_player_action_chunk_data_bytes = 0
                    print(
                        "PLAYER_RESPAWN_DIMENSION_OBSERVED "
                        f"index={len(respawn_dimensions) - 1} dimension={dimension} "
                        f"dimension_type={respawn['dimensionType']}",
                        flush=True,
                    )
                if expect_block_update_from_spawn:
                    for update in decode_block_updates(body):
                        if len(pending_auto_block_updates) >= MAX_PENDING_AUTO_BLOCK_UPDATES:
                            raise ValueError(
                                "automatic Block Update target discovery exceeded its bounded pre-spawn buffer"
                            )
                        pending_auto_block_updates.append(update)
                        if update["position"] == expect_block_update:
                            block_updates.append(update)
                elif expect_block_update is not None:
                    update = decode_block_update(body, expect_block_update)
                    if update is not None:
                        block_updates.append(update)
                if expect_second_block_update is not None:
                    second_update = decode_block_update(body, expect_second_block_update)
                    if second_update is not None:
                        second_block_updates.append(second_update)
                if expect_inventory_item_id is not None and not expect_inventory_after_m3_break:
                    inventory_update = decode_inventory_contents(
                        body,
                        expect_inventory_packet_id,
                        expect_inventory_item_id,
                        expect_inventory_item_count,
                        record_empty=record_empty_inventory_updates,
                    )
                    if inventory_update is not None:
                        inventory_updates.append(inventory_update)
                if expect_empty_inventory_packet_id is not None:
                    inventory_update = decode_inventory_contents(
                        body,
                        expect_empty_inventory_packet_id,
                        expect_empty=True,
                    )
                    if inventory_update is not None:
                        inventory_updates.append(inventory_update)
                if auto_player_action_target:
                    for action_update in decode_block_updates(body):
                        remember_auto_player_action_observation("block-update", action_update)
                elif break_second_same_block:
                    action_update = decode_block_update(body, action_target_position)
                    if action_update is not None and action_update["position"] == action_target_position:
                        player_action_block_updates.append(action_update)
                        player_action_second_block_updates.append(action_update)
                elif break_second_block:
                    action_update = decode_block_update(body, action_target_position)
                    if action_update is not None:
                        player_action_block_updates.append(action_update)
                    second_action_update = decode_block_update(body, second_break_block_position)
                    if second_action_update is not None:
                        player_action_second_block_updates.append(second_action_update)
                elif isinstance(action_target_position, tuple):
                    action_update = decode_block_update(body, action_target_position)
                    if action_update is not None:
                        player_action_block_updates.append(action_update)
                if packet_id == 4 and not login_state_complete:
                    request = decode_login_plugin_request(body)
                    request["clientResponse"] = "successful=false"
                    login_plugin_requests.append(request)
                    send_play_packet(
                        sock,
                        2,
                        encode_varint(request["messageId"]) + b"\x00",
                        compression_enabled,
                        compression_threshold,
                    )
                    print(
                        "LOGIN_PLUGIN_REQUEST_DECLINED "
                        f"message_id={request['messageId']} channel={request['channel']}"
                    )
                elif packet_id == 2 and not login_state_complete:
                    login_state_complete = True
                elif packet_id == 36:
                    _, offset = decode_varint(body)
                    coordinates = struct.unpack_from(">ii", body, offset)
                    chunk_coordinates.append(coordinates)
                    chunk_hashes.append(
                        {
                            "x": coordinates[0],
                            "z": coordinates[1],
                            "sha256": hashlib.sha256(body).hexdigest(),
                        }
                    )
                    if auto_player_action_target:
                        remember_auto_player_action_observation("chunk-data", (coordinates, body))
                    if expected_chunk_blocks:
                        for expected_block in expected_chunk_blocks:
                            target_position = expected_block[:3]
                            target_chunk = (target_position[0] // 16, target_position[2] // 16)
                            if coordinates != target_chunk:
                                continue
                            state_id = decode_chunk_target_block_state(
                                body, target_position, player_action_dimension
                            )
                            expected_state_id = expected_block[3]
                            if state_id != expected_state_id:
                                raise ValueError(
                                    "target block state in Protocol 763 Chunk Data did not match: "
                                    f"position={target_position} observed={state_id} expected={expected_state_id}"
                                )
                            chunk_block_states.append(
                                {
                                    "position": list(target_position),
                                    "chunk": list(target_chunk),
                                    "stateId": state_id,
                                    "packetBodySha256": hashlib.sha256(body).hexdigest(),
                                }
                            )
                            print(
                                "BLOCK_STATE_IN_CHUNK_RECEIVED "
                                f"position={target_position} state_id={state_id} "
                                f"chunk={target_chunk} observations={len(chunk_block_states)}",
                                flush=True,
                            )
                elif packet_id == 40 and not settings_sent:
                    send_play_packet(
                        sock,
                        8,
                        client_settings_payload(),
                        compression_enabled,
                        compression_threshold,
                    )
                    settings_sent = True
                elif packet_id == 60:
                    _, offset = decode_varint(body)
                    previous_spawn_position = spawn_position
                    previous_spawn_rotation = spawn_rotation
                    spawn_position = struct.unpack_from(">ddd", body, offset)
                    spawn_rotation = struct.unpack_from(">ff", body, offset + 24)
                    if (
                        auto_player_action_target
                        and break_block_position is not None
                        and previous_spawn_position is not None
                        and (
                            spawn_position != previous_spawn_position
                            or spawn_rotation != previous_spawn_rotation
                        )
                    ):
                        action_target_position = "auto"
                        break_block_position = "auto"
                        second_break_block_position = None
                        player_action_block_updates.clear()
                        player_action_second_block_updates.clear()
                    offset += 32  # Three doubles and two floats precede flags.
                    flags = body[offset]
                    assert not flags & 0b0000_0010, "spawn Y must be absolute"
                    if auto_expected_block_update:
                        expect_block_update = player_action_target_from_view(spawn_position, spawn_rotation)
                        block_updates = [
                            {"packetId": update["packetId"], "stateId": update["stateId"]}
                            for update in pending_auto_block_updates
                            if update["position"] == expect_block_update
                        ]
                    if auto_player_action_target:
                        assert not flags & 0b0001_1000, "M3 view yaw and pitch must be absolute"
                        if break_block_position is not None and not break_block_forward:
                            discover_auto_player_action_target()
                        else:
                            action_target_position = player_action_target_from_view(
                                spawn_position,
                                spawn_rotation,
                                distance=1.7 if break_block_forward else 0.7,
                            )
                            if break_block_position is not None:
                                break_block_position = action_target_position
                            else:
                                place_block_position = action_target_position
                            player_action_block_updates.clear()
                            player_action_second_block_updates.clear()
                            if break_second_block:
                                second_break_block_position = player_action_target_from_view(
                                    spawn_position,
                                    spawn_rotation,
                                    distance=1.7,
                                )
                                if sum(
                                    abs(
                                        second_break_block_position[index]
                                        - break_block_position[index]
                                    )
                                    for index in range(3)
                                ) != 1:
                                    raise ValueError(
                                        "sequential M3 target must be the immediately adjacent block along the server view ray"
                                    )
                            for kind, observation in pending_player_action_observations:
                                update = decode_auto_player_action_observation(
                                    kind, observation, action_target_position, player_action_dimension
                                )
                                if update is not None:
                                    player_action_block_updates.append(update)
                                if second_break_block_position is not None:
                                    update = decode_auto_player_action_observation(
                                        kind,
                                        observation,
                                        second_break_block_position,
                                        player_action_dimension,
                                    )
                                    if update is not None:
                                        player_action_second_block_updates.append(update)
                    teleport_id, _ = decode_varint(body, offset + 1)
                    send_play_packet(
                        sock,
                        0,
                        encode_varint(teleport_id),
                        compression_enabled,
                        compression_threshold,
                    )
                elif packet_id == 35:
                    _, offset = decode_varint(body)
                    keep_alive_id = body[offset : offset + 8]
                    assert len(keep_alive_id) == 8, "short keep-alive id"
                    send_play_packet(
                        sock,
                        18,
                        keep_alive_id,
                        compression_enabled,
                        compression_threshold,
                    )
                    keep_alive_responses += 1

            minimum_chunks = 49
            compression_ready = allow_uncompressed or (compression_packets and compressed_packets)
            if (
                packet_counts[2]
                and packet_counts[40]
                and len(chunk_coordinates) >= minimum_chunks
                and (
                    not expected_chunk_blocks
                    or len(chunk_block_states) == len(expected_chunk_blocks)
                )
                and packet_counts[35]
                and compression_ready
                and keep_alive_responses
                and (
                    expected_respawn_dimensions is None
                    or tuple(respawn_dimensions) == tuple(expected_respawn_dimensions)
                )
                and spawn_position is not None
                and settings_sent
                and (expect_block_update is None or block_updates)
                and (expect_second_block_update is None or second_block_updates)
                and (
                    expect_inventory_item_id is None
                    or expect_inventory_after_m3_break
                    or (
                        any(not update.get("allEmpty") for update in inventory_updates)
                        if record_empty_inventory_updates
                        else inventory_updates
                    )
                )
                and (
                    expect_empty_inventory_packet_id is None
                    or inventory_updates
                )
                and (
                    action_target_position is None
                    or (
                        any(update["stateId"] != 0 for update in player_action_block_updates)
                        and (
                            not break_expect_disconnect_before_stop
                            or any(
                                update["stateId"] != 0 and update.get("source") == "block-update"
                                for update in player_action_block_updates
                            )
                        )
                    )
                )
                and (
                    not (break_second_block or break_second_same_block)
                    or any(update["stateId"] != 0 for update in player_action_second_block_updates)
                )
            ):
                if record_empty_inventory_updates:
                    if not inventory_observation_started:
                        inventory_observation_started = True
                        idle_deadline = min(
                            inventory_observation_deadline,
                            time.monotonic() + timeout,
                        )
                else:
                    break

        counts = packet_counts
        assert counts[2], f"Login Success missing; packets={packets[:12]}"
        assert counts[40], f"Game Join missing; packets={packets[:20]}"
        assert counts[36], f"Chunk Data missing; packets={packets[:40]}"
        if expected_chunk_blocks:
            observed_by_position = {}
            duplicate_positions = []
            for entry in chunk_block_states:
                position = tuple(entry["position"])
                if position in observed_by_position:
                    duplicate_positions.append(position)
                observed_by_position[position] = entry
            expected_positions = set(expected_chunk_positions)
            observed_positions = set(observed_by_position)
            assert (
                len(chunk_block_states) == len(expected_chunk_positions)
                and not duplicate_positions
                and observed_positions == expected_positions
            ), (
                "the expected block Chunk Data readbacks were not received exactly once; "
                f"expected={expected_chunk_positions} observed={sorted(observed_positions)} "
                f"duplicates={duplicate_positions} "
                f"packet_counts={dict(packet_counts)}"
            )
            chunk_block_states = [observed_by_position[position] for position in expected_chunk_positions]
        assert counts[35], f"Keep Alive missing; packets={packets[:40]}"
        if allow_uncompressed:
            assert not compression_packets, "uncompressed transport unexpectedly received Set Compression"
            assert not compressed_packets, "uncompressed transport unexpectedly received a compressed frame"
        else:
            assert compression_packets, "Set Compression missing"
            assert compressed_packets, "no compressed packet frame received"
        assert keep_alive_responses, "no Keep Alive response sent"
        if expected_respawn_dimensions is not None:
            assert tuple(respawn_dimensions) == tuple(expected_respawn_dimensions), (
                "the exact Protocol 763 dimension-travel Respawn sequence was not received: "
                f"observed={respawn_dimensions} expected={expected_respawn_dimensions} "
                f"packet_counts={dict(packet_counts)}"
            )
        assert settings_sent, "Client Information packet was not accepted for Game Join"
        if expect_block_update is not None:
            assert block_updates, (
                f"no live Block Update for {expect_block_update} reached the Protocol 763 client; "
                f"packet_counts={dict(packet_counts)}"
            )
        if expect_second_block_update is not None:
            assert second_block_updates, (
                f"no live Block Update for second position {expect_second_block_update} reached the Protocol 763 client; "
                f"packet_counts={dict(packet_counts)}"
            )
        if expect_inventory_item_id is not None and not expect_inventory_after_m3_break:
            assert any(not update.get("allEmpty") for update in inventory_updates), (
                "no exact persisted ItemStack reached the Protocol 763 client; "
                f"item_id={expect_inventory_item_id} count={expect_inventory_item_count} "
                f"packet_counts={dict(packet_counts)}"
            )
        if expect_empty_inventory_packet_id is not None:
            if not inventory_updates or not all(update.get("allEmpty") for update in inventory_updates):
                raise AssertionError(
                    "no exact empty player inventory packet reached the Protocol 763 client; "
                    f"packet_id={expect_empty_inventory_packet_id} packet_counts={dict(packet_counts)}"
                )
        if (
            (break_second_same_block or (break_second_block and auto_player_action_target))
            and action_target_position == "auto"
        ):
            raise AssertionError(
                "the sequential M3 client did not receive a non-Air server Block Update "
                "on its authoritative view ray"
            )
        if action_target_position is not None and not any(
            update["stateId"] != 0 for update in player_action_block_updates
        ):
            raise AssertionError(
                f"Java did not send or include the prepared non-Air target state in Chunk Data for the Protocol 763 player at "
                f"{action_target_position}; updates={player_action_block_updates[-8:]}"
            )
        assert spawn_position is not None and all(math.isfinite(value) for value in spawn_position), (
            f"invalid server-authoritative spawn position={spawn_position}"
        )
        player_action = None
        if break_block_position is not None:
            expected_initial_state_id = resolve_m3_player_action_initial_state_id(
                break_block_state_id,
                player_action_block_updates,
            )
            player_action = perform_m3_player_block_break(
                sock,
                break_block_position,
                spawn_position,
                expected_initial_state_id,
                timeout,
                compression_enabled,
                compression_threshold,
                max_response_packet_count,
                player_action_block_updates,
                expected_final_state_id=break_block_final_state_id,
                allow_abrupt_disconnect=allow_abrupt_disconnect,
                disconnect_after_stop_ms=disconnect_after_stop_ms,
                select_hotbar_slot=break_block_select_hotbar_slot,
                additional_positions=(second_break_block_position,) if break_second_block else (),
                expected_inventory_packet_id=(
                    expect_inventory_packet_id if expect_inventory_after_m3_break else None
                ),
                expected_inventory_item_id=(
                    expect_inventory_item_id if expect_inventory_after_m3_break else None
                ),
                expected_inventory_item_count=(
                    expect_inventory_item_count if expect_inventory_after_m3_break else None
                ),
                reject_duplicate_start=reject_duplicate_start,
                acknowledged_abort_handoff=acknowledged_abort_handoff,
                allow_java_fallback_state=break_second_same_block,
                ready_file=break_ready_file,
                release_file=break_release_file,
                stop_ready_file=break_stop_ready_file,
                stop_release_file=break_stop_release_file,
                abort_release_file=break_abort_release_file,
                abort_consumed_file=break_abort_consumed_file,
                expect_disconnect_before_stop=break_expect_disconnect_before_stop,
            )
            inventory_updates.extend(player_action.get("inventoryUpdates", []))
        elif placement_action:
            player_action = perform_m3_player_block_placement(
                sock,
                place_block_position,
                spawn_position,
                player_action_block_updates,
                inventory_updates,
                expect_inventory_item_id,
                expect_inventory_packet_id,
                place_block_slot_update_packet_id,
                place_block_final_state_id,
                timeout,
                compression_enabled,
                compression_threshold,
                max_response_packet_count,
                face=place_block_face,
                await_disconnect_after_crash=place_await_disconnect,
            )
            inventory_updates.extend(player_action.get("inventoryUpdates", []))
        player_actions = [player_action] if player_action is not None else []
        if break_second_block or break_second_same_block:
            first_action = player_action
            if break_second_same_block:
                first_action_updates = list(first_action.get("postStopBlockUpdates", []))
                player_action_second_block_updates.clear()
                try:
                    second_initial_state_id = resolve_m3_fallback_player_action_initial_state_id(
                        first_action_updates,
                        expected_initial_state_id,
                    )
                    second_updates = first_action_updates
                    print(
                        "M3_PLAYER_BLOCK_FALLBACK_BASELINE_OBSERVED "
                        f"position={second_break_block_position} "
                        f"previous_state_id={expected_initial_state_id} "
                        f"state_id={second_initial_state_id} "
                        f"packets={first_action['packetsObserved']}",
                        flush=True,
                    )
                except ValueError:
                    second_updates = wait_for_m3_player_action_state_transition(
                        sock,
                        second_break_block_position,
                        expected_initial_state_id,
                        timeout,
                        compression_enabled,
                        compression_threshold,
                        max_response_packet_count,
                    )
                    second_initial_state_id = resolve_m3_fallback_player_action_initial_state_id(
                        second_updates,
                        expected_initial_state_id,
                    )
            else:
                second_updates = list(player_action_second_block_updates)
                first_additional = next(
                    (
                        entry["updates"]
                        for entry in first_action["additionalBlockUpdates"]
                        if entry["position"] == list(second_break_block_position)
                    ),
                    [],
                )
                second_updates.extend(first_additional)
                second_initial_state_id = resolve_m3_sequential_player_action_initial_state_id(
                    break_block_state_id,
                    second_updates,
                    expected_initial_state_id,
                )
            if break_second_action_wait_file is not None:
                second_action_ready_path = Path(break_second_action_wait_file)
                deadline = time.monotonic() + timeout
                while not second_action_ready_path.exists():
                    if second_action_ready_path.is_symlink():
                        raise ValueError("M3 second-action barrier cannot be a symlink")
                    if time.monotonic() >= deadline:
                        raise TimeoutError(
                            "M3 second-action callback-registration barrier was not released within "
                            f"{timeout:g}s: {second_action_ready_path}"
                        )
                    time.sleep(0.01)
                if (
                    second_action_ready_path.is_symlink()
                    or not second_action_ready_path.is_file()
                    or second_action_ready_path.stat().st_size != 0
                ):
                    raise ValueError("M3 second-action barrier must be an empty regular file")
                print(
                    "M3_PLAYER_BREAK_SECOND_ACTION_BARRIER_RELEASED "
                    + (
                        "first_action_rust_committed=true callback_registered=false"
                        if break_second_action_wait_for_replan
                        else "callback_registered_after_first_rust_action=true"
                    ),
                    flush=True,
                )
            second_action = perform_m3_player_block_break(
                sock,
                second_break_block_position,
                spawn_position,
                second_initial_state_id,
                timeout,
                compression_enabled,
                compression_threshold,
                max_response_packet_count,
                second_updates,
                expected_final_state_id=break_block_final_state_id,
                action_sequence_start=4,
                allow_handoff_failure_disconnect=allow_second_action_handoff_failure_disconnect,
                allow_abrupt_disconnect=allow_fallback_second_action_abrupt_disconnect,
                select_hotbar_slot=break_block_select_hotbar_slot if break_second_same_block else None,
                initial_block_id="minecraft:gold_block" if break_second_same_block else "minecraft:glass",
                stop_ready_file=break_second_action_stop_ready_file,
                stop_release_file=break_second_action_stop_release_file,
            )
            player_actions.append(second_action)
            if break_second_same_block and second_action.get("abruptDisconnect"):
                print(
                    "M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_CRASHED actions_started=2 "
                    f"position={break_block_position} "
                    f"initial_state_ids={expected_initial_state_id},{second_initial_state_id} "
                    "same_connection=true sequence_ranges=1-3,4-6 crash_after_second_stop=true",
                    flush=True,
                )
            elif break_second_same_block:
                print(
                    "M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_OK actions=2 "
                    f"position={break_block_position} "
                    f"initial_state_ids={expected_initial_state_id},{second_initial_state_id} "
                    f"final_state_ids={first_action['finalStateId']},{second_action['finalStateId']} "
                    "same_connection=true sequence_ranges=1-3,4-6 state_transition_observed=true",
                    flush=True,
                )
            else:
                print(
                    "M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK actions=2 "
                    f"first={break_block_position} second={second_break_block_position} "
                    f"final_state_ids={first_action['finalStateId']} "
                    f"second_final_state_id={second_action['finalStateId']} "
                    "second_handoff_failure_disconnect="
                    f"{str(second_action.get('handoffFailureDisconnect', False)).lower()} "
                    "same_connection=true sequence_ranges=1-3,4-6",
                    flush=True,
                )
        if m3_queue_overflow_packet_count is not None:
            burst = m3_player_action_overflow_burst(
                m3_queue_overflow_packet_count,
                compression_enabled,
                compression_threshold,
            )
            sock.sendall(burst)
            print(
                "M3_CLIENT_PACKET_QUEUE_OVERFLOW_BURST_SENT "
                f"packets={m3_queue_overflow_packet_count} bytes={len(burst)}",
                flush=True,
            )
        if m3_queue_overflow_book_update_packet_id is not None:
            frames, book_update_frame_bytes = m3_player_book_update_byte_overflow_frames(
                m3_queue_overflow_book_update_packet_id,
                m3_queue_overflow_byte_limit,
            )
            completed_frames = 0
            write_interrupted = False
            for frame in frames:
                try:
                    sock.sendall(frame)
                except (BrokenPipeError, ConnectionResetError):
                    write_interrupted = True
                    break
                completed_frames += 1
            byte_overflow_packet_count = len(frames) - 1
            requested_wire_bytes = sum(len(frame) for frame in frames)
            print(
                "M3_CLIENT_PACKET_QUEUE_BYTE_OVERFLOW_BURST_SENT "
                f"player_action_packets=1 player_action_frame_bytes={len(frames[0])} "
                f"book_update_packets={byte_overflow_packet_count} "
                f"book_update_frame_bytes={book_update_frame_bytes} requested_wire_bytes={requested_wire_bytes} "
                f"completed_frames={completed_frames} write_interrupted={str(write_interrupted).lower()}",
                flush=True,
            )
        if hold_open_until_disconnect:
            try:
                wait_for_server_close(
                    sock,
                    timeout,
                    compression_enabled,
                    compression_threshold,
                )
            except (ConnectionResetError, EOFError):
                if m3_queue_overflow_book_update_packet_id is None:
                    raise
            print("M3_FAILURE_CLIENT_DISCONNECTED after_login=true", flush=True)
        if require_fixed_spawn:
            assert spawn_position == (0.5, 64.0, 0.5), (
                f"unexpected spawn position={spawn_position}; expected (0.5, 64.0, 0.5)"
            )
        expected_chunks = expected_chunks_around(spawn_position)
        received_chunks = set(chunk_coordinates)
        if require_fixed_spawn:
            assert len(chunk_coordinates) == 49 and received_chunks == expected_chunks, (
                f"visible chunk set mismatch: received={len(chunk_coordinates)}, "
                f"unique={len(received_chunks)}, "
                f"missing={sorted(expected_chunks - received_chunks)}, "
                f"unexpected={sorted(received_chunks - expected_chunks)}"
            )
        else:
            spawn_chunk = (math.floor(spawn_position[0]) // 16, math.floor(spawn_position[2]) // 16)
            assert chunk_coordinates, "server sent no Chunk Data packets"
            assert spawn_chunk in received_chunks, (
                f"server did not stream the spawn chunk {spawn_chunk}; "
                f"received={sorted(received_chunks)}"
            )
        print(
            "LOGIN_AND_CHUNKS_OK "
            f"login_success={counts[2]} game_join={counts[40]} chunk_data={counts[36]} "
            f"spawn_y={spawn_position[1]:g} spawn={spawn_position} compression={compression_packets}/"
            f"compressed_packets={compressed_packets} keepalive={keep_alive_responses}"
        )
        if block_updates:
            print(
                "BLOCK_UPDATE_RECEIVED "
                f"position={expect_block_update} packet_id={block_updates[0]['packetId']} "
                f"state_id={block_updates[0]['stateId']} observations={len(block_updates)} "
                f"packet_ids={','.join(str(update['packetId']) for update in block_updates)} "
                f"state_ids={','.join(str(update['stateId']) for update in block_updates)}"
            )
        if second_block_updates:
            print(
                "BLOCK_UPDATE_RECEIVED "
                f"position={expect_second_block_update} packet_id={second_block_updates[-1]['packetId']} "
                f"state_id={second_block_updates[-1]['stateId']} observations={len(second_block_updates)} "
                f"packet_ids={','.join(str(update['packetId']) for update in second_block_updates)} "
                f"state_ids={','.join(str(update['stateId']) for update in second_block_updates)}"
            )
        if inventory_updates:
            inventory_update = inventory_updates[-1]
            if "syncId" in inventory_update:
                print(
                    "INVENTORY_SLOT_UPDATE_RECEIVED "
                    f"packet_id={inventory_update['packetId']} sync_id={inventory_update['syncId']} "
                    f"revision={inventory_update['revision']} slot={inventory_update['screenSlot']} "
                    "all_empty=true"
                )
            elif inventory_update.get("allEmpty"):
                print(
                    "INVENTORY_SYNC_RECEIVED "
                    f"packet_id={inventory_update['packetId']} window_id={inventory_update['windowId']} "
                    f"revision={inventory_update['revision']} slot_count={inventory_update['slotCount']} "
                    f"all_slots_empty=true observations={len(inventory_updates)}"
                )
            else:
                print(
                    "INVENTORY_SYNC_RECEIVED "
                    f"packet_id={inventory_update['packetId']} window_id={inventory_update['windowId']} "
                    f"revision={inventory_update['revision']} slot_count={inventory_update['slotCount']} "
                    f"slot={inventory_update['screenSlot']} item_id={inventory_update['itemId']} "
                    f"count={inventory_update['itemCount']} observations={len(inventory_updates)}"
                )
        if hold_open_seconds:
            print(f"M3_CLIENT_HOLD_OPEN seconds={hold_open_seconds:g}", flush=True)
            keepalive_responses, other_packets = hold_open_and_answer_keepalives(
                sock,
                hold_open_seconds,
                compression_enabled,
                compression_threshold,
            )
            print(
                "M3_CLIENT_HOLD_OPEN_KEEPALIVES "
                f"responses={keepalive_responses} other_packets={other_packets}",
                flush=True,
            )
            print("M3_CLIENT_HOLD_OPEN_COMPLETE", flush=True)
        return {
            "loginSuccessPackets": counts[2],
            "clientWriteFragmentation": client_write_fragmentation,
            "gameJoinPackets": counts[40],
            "spawnPosition": list(spawn_position),
            "spawnChunk": [math.floor(spawn_position[0]) // 16, math.floor(spawn_position[2]) // 16],
            "clientViewDistance": 2,
            "clientInformationSent": settings_sent,
            "setCompressionPackets": compression_packets,
            "loginPluginRequests": login_plugin_requests,
            "compressedPackets": compressed_packets,
            "keepAliveResponses": keep_alive_responses,
            "respawnDimensions": respawn_dimensions,
            "chunkDataPackets": len(chunk_coordinates),
            "uniqueChunkCoordinates": [list(value) for value in sorted(received_chunks)],
            "chunkBodySha256": chunk_hashes,
            "chunkBlockStates": chunk_block_states,
            "expectedBlockUpdate": (
                list(expect_block_update) if expect_block_update is not None else None
            ),
            "blockUpdates": block_updates[:MAX_RETAINED_PACKET_DIAGNOSTICS],
            "secondExpectedBlockUpdate": (
                list(expect_second_block_update) if expect_second_block_update is not None else None
            ),
            "secondBlockUpdates": second_block_updates[:MAX_RETAINED_PACKET_DIAGNOSTICS],
            "inventoryUpdates": inventory_updates[:MAX_RETAINED_PACKET_DIAGNOSTICS],
            "inventoryObservationWindowSeconds": (
                timeout if inventory_observation_started else None
            ),
            "playerAction": player_action,
            "playerActions": player_actions,
            "secondPlayerActionBlockUpdates": player_action_second_block_updates[:MAX_RETAINED_PACKET_DIAGNOSTICS],
            "fallbackBaselineUpdates": (
                second_updates[:MAX_RETAINED_PACKET_DIAGNOSTICS]
                if break_second_same_block
                else []
            ),
        }


def validate_player_action_dimension_context(
    dimension,
    *,
    break_block_position,
    expected_block_in_chunk,
):
    if (
        dimension != "minecraft:overworld"
        and break_block_position is None
        and expected_block_in_chunk is None
    ):
        raise SystemExit(
            "--m3-player-action-dimension requires --m3-break-block or --expect-block-in-chunk"
        )


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=25565)
    parser.add_argument("--timeout", type=float, default=12.0)
    parser.add_argument(
        "--username",
        default="Phase1Smoke",
        help="bounded offline test identity (1–16 ASCII letters, digits, or underscores)",
    )
    parser.add_argument("--allow-variable-spawn", action="store_true")
    parser.add_argument(
        "--allow-uncompressed",
        action="store_true",
        help="accept a transport that deliberately disables protocol compression on both sides",
    )
    parser.add_argument(
        "--expect-block-update",
        help=(
            "require a live Block Update packet for an x,y,z position, or use auto to match the "
            "server-spawned player's view target (M3 fixtures)"
        ),
    )
    parser.add_argument(
        "--expect-block-in-chunk",
        help="require an exact x,y,z:state-ID value in the received Protocol 763 chunk palette",
    )
    parser.add_argument(
        "--expect-second-block-in-chunk",
        help="also require a second exact x,y,z:state-ID value, including a separate chunk if needed",
    )
    parser.add_argument(
        "--expect-additional-block-in-chunk",
        action="append",
        default=[],
        help="also require another exact x,y,z:state-ID value in received Protocol 763 Chunk Data",
    )
    parser.add_argument(
        "--expect-second-block-update",
        help="also require a live Block Update packet for a second x,y,z position in a persisted M3 fixture",
    )
    parser.add_argument(
        "--expect-inventory-packet-id",
        type=int,
        help="exact clientbound PLAY packet ID from the pinned Minecraft packet registry (M3 fixture)",
    )
    parser.add_argument(
        "--expect-inventory-item-id",
        type=int,
        help="require one exact persisted item in the Protocol 763 player inventory (M3 fixture)",
    )
    parser.add_argument(
        "--expect-inventory-item-count",
        type=int,
        help="expected count for --expect-inventory-item-id",
    )
    parser.add_argument(
        "--record-empty-inventory-updates",
        action="store_true",
        help=(
            "record empty full-inventory packets alongside the expected populated sync and read the "
            "complete bounded timeout window after login is ready"
        ),
    )
    parser.add_argument(
        "--expect-empty-inventory-packet-id",
        type=int,
        help="require one exact empty 1.20.1 player-inventory packet during login",
    )
    parser.add_argument(
        "--expect-inventory-after-m3-break",
        action="store_true",
        help="expect the exact inventory packet after the M3 block-break callback, not during initial login",
    )
    parser.add_argument(
        "--m3-break-block",
        help="send a real Protocol 763 start/stop block-break sequence through the Rust transport",
    )
    parser.add_argument(
        "--m3-player-action-dimension",
        choices=tuple(MINECRAFT_1_20_1_DIMENSION_BOUNDS),
        default="minecraft:overworld",
        help=(
            "vanilla dimension used to decode M3 action targets and explicit Chunk Data state checks "
            "(default: Overworld)"
        ),
    )
    parser.add_argument(
        "--expect-respawn-dimensions",
        choices=tuple(MINECRAFT_1_20_1_DIMENSION_BOUNDS),
        nargs="+",
        help=(
            "require the exact Protocol 763 Player Respawn dimension sequence for the isolated "
            "M3 Overworld-to-Nether-to-End session fixture"
        ),
    )
    parser.add_argument(
        "--m3-break-ready-file",
        type=Path,
        help="write this file after the real break target is ready, then wait for the paired release file",
    )
    parser.add_argument(
        "--m3-break-release-file",
        type=Path,
        help="release a real block-break sequence after another smoke client is ready",
    )
    parser.add_argument(
        "--m3-break-stop-ready-file",
        type=Path,
        help="write this file after sending the first action START before waiting to send STOP",
    )
    parser.add_argument(
        "--m3-break-stop-release-file",
        type=Path,
        help="wait for this file before sending STOP for the first action",
    )
    parser.add_argument(
        "--m3-break-abort-release-file",
        type=Path,
        help="release a matched ABORT for the first action after its START has been sent",
    )
    parser.add_argument(
        "--m3-break-abort-consumed-file",
        type=Path,
        help="wait until the paired runner confirms Java consumed the ABORT and the queued next action completed",
    )
    parser.add_argument(
        "--m3-break-expect-disconnect-before-stop",
        action="store_true",
        help="send one synchronized START, withhold STOP, and require fail-closed server disconnect without a target change",
    )
    parser.add_argument(
        "--m3-break-block-forward",
        action="store_true",
        help="target the immediately forward block along the server-authoritative view ray instead of the primary cell",
    )
    parser.add_argument(
        "--m3-place-block",
        help="place one exact main-hand block against a support using Protocol 763; use auto for the server view target",
    )
    parser.add_argument(
        "--m3-place-final-state-id",
        type=int,
        help="exact non-Air block-state ID expected after a Rust-authorized Vanilla placement",
    )
    parser.add_argument(
        "--m3-place-face",
        default="up",
        choices=("down", "up", "north", "south", "west", "east"),
        help="the Protocol 763 face on the prepared support block (default: up)",
    )
    parser.add_argument(
        "--m3-place-slot-update-packet-id",
        type=int,
        help="exact clientbound PLAY ScreenHandlerSlotUpdate packet ID from the pinned protocol registry",
    )
    parser.add_argument(
        "--m3-place-await-disconnect",
        action="store_true",
        help="require a crash disconnect before placement ACK, target update, or inventory update (M3 fault injection)",
    )
    parser.add_argument(
        "--m3-break-block-state-id",
        help="expected exact initial protocol block-state ID, or auto to use the block the client just observed",
    )
    parser.add_argument(
        "--m3-break-final-state-id",
        type=int,
        help="exact final protocol block-state ID expected after a Fabric callback handles the M3 break",
    )
    parser.add_argument(
        "--m3-select-hotbar-slot",
        type=int,
        help="send an exact Protocol 763 selected-slot update before the M3 block break",
    )
    parser.add_argument(
        "--m3-break-second-block-forward",
        action="store_true",
        help="break the immediately adjacent block along the same server-authoritative view ray after the first block",
    )
    parser.add_argument(
        "--m3-break-second-action-wait-file",
        type=Path,
        help=(
            "wait for this empty file after the first adjacent break before sending the second; "
            "used to synchronize dynamic callback registration"
        ),
    )
    parser.add_argument(
        "--m3-break-second-action-wait-for-replan",
        action="store_true",
        help="wait for the first action commit but defer listener registration until the second START is pending",
    )
    parser.add_argument(
        "--m3-break-second-action-stop-ready-file",
        type=Path,
        help="write this file after the second adjacent action START is sent, before STOP",
    )
    parser.add_argument(
        "--m3-break-second-action-stop-release-file",
        type=Path,
        help="wait for this file before sending STOP for the second adjacent action",
    )
    parser.add_argument(
        "--m3-break-same-block-after-java-update",
        action="store_true",
        help=(
            "after the first break, wait for a Java-owned non-Air replacement at the same position "
            "and break that exact updated state in the same Protocol 763 session"
        ),
    )
    parser.add_argument(
        "--m3-break-reject-duplicate-start",
        action="store_true",
        help=(
            "send a second Protocol 763 START before STOP, require Rust to close the session, "
            "and verify the prepared target remains unchanged"
        ),
    )
    parser.add_argument(
        "--m3-break-acknowledged-abort-handoff",
        action="store_true",
        help=(
            "send a matched START/ABORT pair before the committed break and report the exact Java-consumed "
            "ABORT handoff"
        ),
    )
    parser.add_argument(
        "--m3-break-allow-abrupt-disconnect",
        action="store_true",
        help="accept an abrupt server close after the real M3 break START and STOP packets are sent",
    )
    parser.add_argument(
        "--m3-break-disconnect-after-stop-ms",
        type=int,
        help=(
            "close the client socket after this bounded delay following STOP, for an isolated "
            "M3 close-during-I/O probe"
        ),
    )
    parser.add_argument(
        "--m3-break-second-block-allow-handoff-failure-disconnect",
        action="store_true",
        help="close the client after a bounded response wait when a tested Java ownership handoff failure fences the second block break",
    )
    parser.add_argument(
        "--m3-break-fallback-second-action-allow-abrupt-disconnect",
        action="store_true",
        help=(
            "allow an injected process crash after STOP for the second same-cell Java-owned fallback break; "
            "the first action and Java replacement must already have been observed"
        ),
    )
    parser.add_argument(
        "--fabric-server-budget",
        action="store_true",
        help="use the bounded 65536-packet ceiling for a real vanilla Fabric server (Rust Only stays at 16384)",
    )
    parser.add_argument(
        "--hold-open-until-disconnect",
        action="store_true",
        help="hold a verified Protocol 763 play session open until the server closes it",
    )
    parser.add_argument(
        "--m3-queue-overflow-packet-count",
        type=int,
        help="coalesce this many valid Player Action packets into one bounded M3 queue-overflow probe",
    )
    parser.add_argument(
        "--m3-queue-overflow-book-update-packet-id",
        type=int,
        help="Protocol 763 Book Update packet ID for the isolated M3 queue byte-limit probe",
    )
    parser.add_argument(
        "--m3-queue-overflow-byte-limit",
        type=int,
        help="advertised Rust-to-Java queue byte limit for the isolated M3 Book Update probe",
    )
    parser.add_argument(
        "--hold-open-seconds",
        type=float,
        default=0.0,
        help="hold the verified Protocol 763 play socket open for a bounded duration",
    )
    parser.add_argument("--report", type=argparse.FileType("w", encoding="utf-8"))
    args = parser.parse_args()
    try:
        validate_offline_username(args.username)
    except ValueError as error:
        raise SystemExit(str(error)) from error

    expected_block_update = None
    if args.expect_block_update is not None:
        if args.expect_block_update == "auto":
            expected_block_update = "auto"
        else:
            try:
                expected_block_update = tuple(int(value) for value in args.expect_block_update.split(","))
            except ValueError as error:
                raise SystemExit("--expect-block-update must be auto or an x,y,z integer triple") from error
            if len(expected_block_update) != 3:
                raise SystemExit("--expect-block-update must be auto or an x,y,z integer triple")

    expected_second_block_update = None
    if args.expect_second_block_update is not None:
        try:
            expected_second_block_update = tuple(
                int(value) for value in args.expect_second_block_update.split(",")
            )
        except ValueError as error:
            raise SystemExit("--expect-second-block-update must be an x,y,z integer triple") from error
        if len(expected_second_block_update) != 3:
            raise SystemExit("--expect-second-block-update must be an x,y,z integer triple")
        if expected_block_update is None or expected_block_update == "auto":
            raise SystemExit("--expect-second-block-update requires one exact --expect-block-update position")
        if expected_second_block_update == expected_block_update:
            raise SystemExit("--expect-second-block-update must differ from --expect-block-update")

    expected_block_in_chunk = None
    if args.expect_block_in_chunk is not None:
        match = re.fullmatch(r"(-?\d+),(-?\d+),(-?\d+):(\d+)", args.expect_block_in_chunk)
        if match is None:
            raise SystemExit("--expect-block-in-chunk must be an x,y,z:state-ID value")
        expected_block_in_chunk = tuple(int(value) for value in match.groups())
    expected_second_block_in_chunk = None
    if args.expect_second_block_in_chunk is not None:
        match = re.fullmatch(
            r"(-?\d+),(-?\d+),(-?\d+):(\d+)",
            args.expect_second_block_in_chunk,
        )
        if match is None:
            raise SystemExit("--expect-second-block-in-chunk must be an x,y,z:state-ID value")
        if expected_block_in_chunk is None:
            raise SystemExit("--expect-second-block-in-chunk requires --expect-block-in-chunk")
        expected_second_block_in_chunk = tuple(int(value) for value in match.groups())
    expected_additional_blocks_in_chunk = []
    for value in args.expect_additional_block_in_chunk:
        match = re.fullmatch(r"(-?\d+),(-?\d+),(-?\d+):(\d+)", value)
        if match is None:
            raise SystemExit(
                "--expect-additional-block-in-chunk must be an x,y,z:state-ID value"
            )
        if expected_block_in_chunk is None:
            raise SystemExit(
                "--expect-additional-block-in-chunk requires --expect-block-in-chunk"
            )
        expected_additional_blocks_in_chunk.append(tuple(int(component) for component in match.groups()))

    break_block_position = None
    break_block_state_id = args.m3_break_block_state_id
    place_block_position = None
    if args.m3_break_block is not None:
        if args.m3_break_block == "auto":
            break_block_position = "auto"
        else:
            try:
                break_block_position = tuple(int(value) for value in args.m3_break_block.split(","))
            except ValueError as error:
                raise SystemExit("--m3-break-block must be auto or an x,y,z integer triple") from error
            if len(break_block_position) != 3:
                raise SystemExit("--m3-break-block must be auto or an x,y,z integer triple")
        if args.hold_open_until_disconnect:
            raise SystemExit("--m3-break-block cannot be combined with --hold-open-until-disconnect")
    if args.m3_place_block is not None:
        if args.m3_break_block is not None:
            raise SystemExit("--m3-place-block and --m3-break-block cannot share a player session")
        if args.m3_place_block == "auto":
            place_block_position = "auto"
        else:
            try:
                place_block_position = tuple(int(value) for value in args.m3_place_block.split(","))
            except ValueError as error:
                raise SystemExit("--m3-place-block must be auto or an x,y,z integer triple") from error
            if len(place_block_position) != 3:
                raise SystemExit("--m3-place-block must be auto or an x,y,z integer triple")
    validate_player_action_dimension_context(
        args.m3_player_action_dimension,
        break_block_position=break_block_position,
        expected_block_in_chunk=expected_block_in_chunk,
    )
    if args.expect_respawn_dimensions is not None and args.expect_respawn_dimensions != [
        "minecraft:the_nether",
        "minecraft:the_end",
    ]:
        raise SystemExit(
            "--expect-respawn-dimensions is restricted to minecraft:the_nether minecraft:the_end in that order"
        )
    try:
        if not math.isfinite(args.hold_open_seconds) or not 0.0 <= args.hold_open_seconds <= 30.0:
            raise ValueError("hold-open duration must be between zero and 30 seconds")
        if args.hold_open_until_disconnect and args.hold_open_seconds:
            raise ValueError("a duration hold cannot be combined with hold-until-disconnect")
        if args.m3_queue_overflow_packet_count is not None:
            if not 1 <= args.m3_queue_overflow_packet_count <= 1024:
                raise ValueError("M3 queue-overflow packet count must be between 1 and 1024")
            if not args.hold_open_until_disconnect:
                raise ValueError("--m3-queue-overflow-packet-count requires --hold-open-until-disconnect")
            if break_block_position is not None or place_block_position is not None:
                raise ValueError("--m3-queue-overflow-packet-count cannot be combined with an M3 block action")
        if (args.m3_queue_overflow_book_update_packet_id is None) != (args.m3_queue_overflow_byte_limit is None):
            raise ValueError(
                "M3 Book Update packet ID and queue byte limit must be provided together"
            )
        if args.m3_queue_overflow_book_update_packet_id is not None:
            if args.m3_queue_overflow_packet_count is not None:
                raise ValueError("M3 frame and byte queue-overflow probes cannot be combined")
            if not args.hold_open_until_disconnect:
                raise ValueError("M3 queue byte-overflow packets require --hold-open-until-disconnect")
            if break_block_position is not None or place_block_position is not None:
                raise ValueError("M3 queue byte-overflow packets cannot be combined with an M3 block action")
            m3_player_book_update_byte_overflow_frames(
                args.m3_queue_overflow_book_update_packet_id,
                args.m3_queue_overflow_byte_limit,
            )
    except ValueError as error:
        raise SystemExit(str(error)) from error
    if (break_block_position is None) != (break_block_state_id is None):
        raise SystemExit("--m3-break-block and --m3-break-block-state-id must be provided together")
    if (args.m3_break_ready_file is None) != (args.m3_break_release_file is None):
        raise SystemExit("--m3-break-ready-file and --m3-break-release-file must be provided together")
    if args.m3_break_expect_disconnect_before_stop and (
        break_block_position is None
        or args.m3_break_ready_file is None
        or args.m3_break_second_block_forward
        or args.m3_break_same_block_after_java_update
        or args.m3_break_reject_duplicate_start
        or args.m3_break_allow_abrupt_disconnect
        or args.m3_break_disconnect_after_stop_ms is not None
        or args.m3_break_acknowledged_abort_handoff
        or args.m3_break_second_block_allow_handoff_failure_disconnect
        or args.m3_break_fallback_second_action_allow_abrupt_disconnect
        or place_block_position is not None
    ):
        raise SystemExit(
            "--m3-break-expect-disconnect-before-stop requires one synchronized isolated block-break START"
        )
    if args.m3_break_ready_file is not None and (
        break_block_position is None
        or args.m3_break_same_block_after_java_update
        or args.m3_break_reject_duplicate_start
        or args.m3_break_allow_abrupt_disconnect
        or args.m3_break_disconnect_after_stop_ms is not None
        or args.m3_break_second_block_allow_handoff_failure_disconnect
        or args.m3_break_fallback_second_action_allow_abrupt_disconnect
        or place_block_position is not None
    ):
        raise SystemExit("M3 player-action barrier requires a break without same-cell fallback or disconnect probes")
    if place_block_position is not None:
        if break_block_state_id is not None or break_block_position is not None:
            raise SystemExit("--m3-place-block cannot be combined with block-break arguments")
        if args.m3_place_final_state_id is None or not 0 < args.m3_place_final_state_id <= 1_048_575:
            raise SystemExit("--m3-place-block requires a positive bounded --m3-place-final-state-id")
        if args.m3_place_slot_update_packet_id is None or not 0 <= args.m3_place_slot_update_packet_id <= 255:
            raise SystemExit("--m3-place-block requires --m3-place-slot-update-packet-id between 0 and 255")
        if (
            args.expect_inventory_packet_id is None
            or args.expect_inventory_item_id is None
            or args.expect_inventory_item_count != 1
        ):
            raise SystemExit("--m3-place-block requires one exact initial Stone inventory expectation")
        if args.expect_inventory_after_m3_break or args.expect_empty_inventory_packet_id is not None:
            raise SystemExit("--m3-place-block cannot be combined with block-break or empty-login inventory expectations")
    elif args.m3_place_final_state_id is not None or args.m3_place_slot_update_packet_id is not None:
        raise SystemExit("placement state and slot packet arguments require --m3-place-block")
    if args.m3_place_await_disconnect and place_block_position is None:
        raise SystemExit("--m3-place-await-disconnect requires --m3-place-block")
    if args.m3_place_await_disconnect and (args.hold_open_until_disconnect or args.hold_open_seconds):
        raise SystemExit("--m3-place-await-disconnect cannot be combined with a client hold")
    if break_block_state_id is not None and break_block_state_id != "auto":
        try:
            break_block_state_id = int(break_block_state_id)
        except ValueError as error:
            raise SystemExit("--m3-break-block-state-id must be a positive integer or auto") from error
        if break_block_state_id <= 0:
            raise SystemExit("--m3-break-block-state-id must be a positive integer or auto")
    if args.m3_break_final_state_id is not None and (
        break_block_position is None or not 0 <= args.m3_break_final_state_id <= 1_048_575
    ):
        raise SystemExit("--m3-break-final-state-id requires --m3-break-block and a bounded state ID")
    if args.m3_select_hotbar_slot is not None and (
        break_block_position is None or not 0 <= args.m3_select_hotbar_slot <= 8
    ):
        raise SystemExit("--m3-select-hotbar-slot requires --m3-break-block and a slot between 0 and 8")
    if args.m3_break_allow_abrupt_disconnect and break_block_position is None:
        raise SystemExit("--m3-break-allow-abrupt-disconnect requires --m3-break-block")
    if args.m3_break_acknowledged_abort_handoff and (
        break_block_position is None
        or args.m3_break_reject_duplicate_start
        or args.m3_break_second_block_forward
        or args.m3_break_same_block_after_java_update
        or args.m3_break_allow_abrupt_disconnect
        or args.m3_break_disconnect_after_stop_ms is not None
        or args.m3_break_second_block_allow_handoff_failure_disconnect
        or args.m3_break_fallback_second_action_allow_abrupt_disconnect
    ):
        raise SystemExit(
            "--m3-break-acknowledged-abort-handoff requires one isolated M3 block-break action"
        )
    if args.m3_break_reject_duplicate_start and break_block_position is None:
        raise SystemExit("--m3-break-reject-duplicate-start requires --m3-break-block")
    if args.m3_break_reject_duplicate_start and (
        args.m3_break_allow_abrupt_disconnect
        or args.m3_break_disconnect_after_stop_ms is not None
        or args.m3_break_second_block_forward
        or args.m3_break_same_block_after_java_update
        or args.m3_break_second_block_allow_handoff_failure_disconnect
        or place_block_position is not None
    ):
        raise SystemExit("duplicate START rejection requires one isolated block-break action")
    if args.m3_break_disconnect_after_stop_ms is not None:
        if not 1 <= args.m3_break_disconnect_after_stop_ms <= 30_000:
            raise SystemExit("--m3-break-disconnect-after-stop-ms must be between 1 and 30000")
        if break_block_position is None:
            raise SystemExit("--m3-break-disconnect-after-stop-ms requires --m3-break-block")
        if (
            args.m3_break_allow_abrupt_disconnect
            or args.m3_break_second_block_forward
            or args.m3_break_same_block_after_java_update
        ):
            raise SystemExit("client disconnect after STOP requires one isolated M3 block-break action")
    if args.m3_break_second_block_forward and break_block_position != "auto":
        raise SystemExit("--m3-break-second-block-forward requires --m3-break-block auto")
    if args.m3_break_second_action_wait_file is not None and not args.m3_break_second_block_forward:
        raise SystemExit("--m3-break-second-action-wait-file requires --m3-break-second-block-forward")
    if args.m3_break_second_action_wait_for_replan and args.m3_break_second_action_wait_file is None:
        raise SystemExit("--m3-break-second-action-wait-for-replan requires --m3-break-second-action-wait-file")
    if (args.m3_break_second_action_stop_ready_file is None) != (
        args.m3_break_second_action_stop_release_file is None
    ):
        raise SystemExit(
            "second-action START/STOP barrier requires both ready and release files"
        )
    if (args.m3_break_stop_ready_file is None) != (args.m3_break_stop_release_file is None):
        raise SystemExit("first-action START/STOP barrier requires both ready and release files")
    if (args.m3_break_abort_release_file is None) != (args.m3_break_abort_consumed_file is None):
        raise SystemExit("START/ABORT barrier requires both release and consumed files")
    if args.m3_break_abort_release_file is not None and (
        args.m3_break_ready_file is None
        or args.m3_break_stop_ready_file is not None
        or args.m3_break_expect_disconnect_before_stop
        or args.m3_break_reject_duplicate_start
        or args.m3_break_acknowledged_abort_handoff
        or args.m3_break_allow_abrupt_disconnect
        or args.m3_break_disconnect_after_stop_ms is not None
        or args.m3_break_second_block_forward
        or args.m3_break_same_block_after_java_update
        or args.m3_break_second_block_allow_handoff_failure_disconnect
        or args.m3_break_fallback_second_action_allow_abrupt_disconnect
        or place_block_position is not None
    ):
        raise SystemExit("START/ABORT barrier requires one isolated ready/release-controlled block break")
    if args.m3_break_stop_ready_file is not None and (
        break_block_position is None
        or place_block_position is not None
        or args.m3_break_expect_disconnect_before_stop
        or args.m3_break_reject_duplicate_start
        or args.m3_break_abort_release_file is not None
        or args.m3_break_second_block_forward
        or args.m3_break_same_block_after_java_update
    ):
        raise SystemExit("first-action START/STOP barrier requires one isolated block break")
    if args.m3_break_second_action_stop_ready_file is not None and not args.m3_break_second_block_forward:
        raise SystemExit(
            "second-action START/STOP barrier requires --m3-break-second-block-forward"
        )
    if args.m3_break_second_action_wait_for_replan and args.m3_break_second_action_stop_ready_file is None:
        raise SystemExit(
            "--m3-break-second-action-wait-for-replan requires the second-action START/STOP barrier files"
        )
    if args.m3_break_same_block_after_java_update and break_block_position != "auto":
        raise SystemExit("--m3-break-same-block-after-java-update requires --m3-break-block auto")
    if args.m3_break_block_forward and break_block_position != "auto":
        raise SystemExit("--m3-break-block-forward requires --m3-break-block auto")
    if args.m3_break_block_forward and args.m3_break_second_block_forward:
        raise SystemExit("--m3-break-block-forward cannot be combined with --m3-break-second-block-forward")
    if args.m3_break_block_forward and args.m3_break_same_block_after_java_update:
        raise SystemExit("--m3-break-block-forward cannot be combined with a same-block second action")
    if args.m3_break_second_block_forward and args.m3_break_same_block_after_java_update:
        raise SystemExit("adjacent and same-block second actions are mutually exclusive")
    if (args.m3_break_second_block_forward or args.m3_break_same_block_after_java_update) and args.m3_break_allow_abrupt_disconnect:
        raise SystemExit("--m3-break-second-block-forward cannot be combined with an abrupt-disconnect probe")
    if args.m3_break_second_block_allow_handoff_failure_disconnect and not args.m3_break_second_block_forward:
        raise SystemExit(
            "--m3-break-second-block-allow-handoff-failure-disconnect requires --m3-break-second-block-forward"
        )
    if args.m3_break_second_block_allow_handoff_failure_disconnect and args.m3_break_allow_abrupt_disconnect:
        raise SystemExit("handoff-failure disconnect cannot be combined with generic abrupt-disconnect mode")
    if args.m3_break_fallback_second_action_allow_abrupt_disconnect and not args.m3_break_same_block_after_java_update:
        raise SystemExit(
            "--m3-break-fallback-second-action-allow-abrupt-disconnect requires "
            "--m3-break-same-block-after-java-update"
        )
    if args.m3_break_fallback_second_action_allow_abrupt_disconnect and (
        args.m3_break_allow_abrupt_disconnect
        or args.m3_break_disconnect_after_stop_ms is not None
        or args.m3_break_second_block_allow_handoff_failure_disconnect
    ):
        raise SystemExit("M3 fallback crash disconnect must be isolated to the second same-cell action")
    if len({
        args.expect_inventory_packet_id is None,
        args.expect_inventory_item_id is None,
        args.expect_inventory_item_count is None,
    }) != 1:
        raise SystemExit(
            "--expect-inventory-packet-id, --expect-inventory-item-id, and --expect-inventory-item-count "
            "must be provided together"
        )
    if args.expect_empty_inventory_packet_id is not None and (
        not 0 <= args.expect_empty_inventory_packet_id <= 255
        or args.expect_inventory_packet_id is not None
    ):
        raise SystemExit(
            "--expect-empty-inventory-packet-id must be between 0 and 255 and cannot be combined "
            "with populated-inventory expectations"
        )
    if args.expect_inventory_item_id is not None:
        if (
            args.expect_inventory_packet_id is None
            or not 0 <= args.expect_inventory_packet_id <= 255
            or args.expect_inventory_item_id < 0
            or args.expect_inventory_item_count is None
            or not 1 <= args.expect_inventory_item_count <= 127
        ):
            raise SystemExit("expected inventory packet/item ID/count are outside their valid bounds")
    if args.expect_inventory_after_m3_break and (
        args.m3_break_block is None or args.expect_inventory_item_id is None
    ):
        raise SystemExit(
            "--expect-inventory-after-m3-break requires an M3 block break and an exact expected inventory packet"
        )
    if args.record_empty_inventory_updates and (
        args.expect_inventory_packet_id is None
        or args.expect_inventory_after_m3_break
        or args.m3_place_block is not None
        or args.m3_break_block is not None
    ):
        raise SystemExit(
            "--record-empty-inventory-updates requires an initial populated inventory expectation "
            "without an M3 player action"
        )

    status = verify_status(args.host, args.port, args.timeout)
    try:
        login = verify_login_and_chunks(
            args.host,
            args.port,
            args.timeout,
            username=args.username,
            require_fixed_spawn=not args.allow_variable_spawn,
            max_response_packet_count=(
                FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT
                if args.fabric_server_budget
                else MAX_RESPONSE_PACKET_COUNT
            ),
            expect_block_update=expected_block_update,
            expect_second_block_update=expected_second_block_update,
            expect_inventory_packet_id=args.expect_inventory_packet_id,
            expect_inventory_item_id=args.expect_inventory_item_id,
            expect_inventory_item_count=args.expect_inventory_item_count,
            record_empty_inventory_updates=args.record_empty_inventory_updates,
            expect_empty_inventory_packet_id=args.expect_empty_inventory_packet_id,
            expect_inventory_after_m3_break=args.expect_inventory_after_m3_break,
            break_block_position=break_block_position,
            place_block_position=place_block_position,
            place_block_face=args.m3_place_face,
            place_block_final_state_id=(
                0 if args.m3_place_final_state_id is None else args.m3_place_final_state_id
            ),
            place_block_slot_update_packet_id=args.m3_place_slot_update_packet_id,
            place_await_disconnect=args.m3_place_await_disconnect,
            break_block_state_id=break_block_state_id,
            break_block_final_state_id=(
                0 if args.m3_break_final_state_id is None else args.m3_break_final_state_id
            ),
            break_block_select_hotbar_slot=args.m3_select_hotbar_slot,
            break_block_forward=args.m3_break_block_forward,
            player_action_dimension=args.m3_player_action_dimension,
            expected_respawn_dimensions=args.expect_respawn_dimensions,
            break_ready_file=args.m3_break_ready_file,
            break_release_file=args.m3_break_release_file,
            break_expect_disconnect_before_stop=args.m3_break_expect_disconnect_before_stop,
            break_stop_ready_file=args.m3_break_stop_ready_file,
            break_stop_release_file=args.m3_break_stop_release_file,
            break_abort_release_file=args.m3_break_abort_release_file,
            break_abort_consumed_file=args.m3_break_abort_consumed_file,
            break_second_action_wait_file=args.m3_break_second_action_wait_file,
            break_second_action_wait_for_replan=args.m3_break_second_action_wait_for_replan,
            break_second_action_stop_ready_file=args.m3_break_second_action_stop_ready_file,
            break_second_action_stop_release_file=args.m3_break_second_action_stop_release_file,
            acknowledged_abort_handoff=args.m3_break_acknowledged_abort_handoff,
            allow_abrupt_disconnect=args.m3_break_allow_abrupt_disconnect,
            disconnect_after_stop_ms=args.m3_break_disconnect_after_stop_ms,
            allow_second_action_handoff_failure_disconnect=(
                args.m3_break_second_block_allow_handoff_failure_disconnect
            ),
            allow_fallback_second_action_abrupt_disconnect=(
                args.m3_break_fallback_second_action_allow_abrupt_disconnect
            ),
            reject_duplicate_start=args.m3_break_reject_duplicate_start,
            allow_uncompressed=args.allow_uncompressed,
            hold_open_until_disconnect=args.hold_open_until_disconnect,
            hold_open_seconds=args.hold_open_seconds,
            m3_queue_overflow_packet_count=args.m3_queue_overflow_packet_count,
            m3_queue_overflow_book_update_packet_id=args.m3_queue_overflow_book_update_packet_id,
            m3_queue_overflow_byte_limit=args.m3_queue_overflow_byte_limit,
            break_second_block=args.m3_break_second_block_forward,
            break_second_same_block=args.m3_break_same_block_after_java_update,
            expect_block_in_chunk=expected_block_in_chunk,
            expect_second_block_in_chunk=expected_second_block_in_chunk,
            expect_additional_blocks_in_chunk=expected_additional_blocks_in_chunk,
        )
    except (ConnectionResetError, EOFError):
        if not args.hold_open_until_disconnect:
            raise
        print("M3_FAILURE_CLIENT_DISCONNECTED during_login=true", flush=True)
        login = {"loginCompleted": False}
    if args.report:
        json.dump({"status": status, "login": login}, args.report, indent=2)
        args.report.write("\n")
        args.report.close()


if __name__ == "__main__":
    main()

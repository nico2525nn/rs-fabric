"""Clientbound packets as a discriminated union, plus the serverbound payloads."""

import struct
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from typing import Literal, NotRequired, TypedDict

from protocol763.wire import Body, Reader, Report, encode_varint, protocol_string

# Clientbound Play IDs from the pinned Minecraft 1.20.1 registry.
LOGIN_SUCCESS_PACKET_ID = 2
LOGIN_PLUGIN_REQUEST_PACKET_ID = 4
PLAYER_ACTION_RESPONSE_PACKET_ID = 6
BLOCK_UPDATE_PACKET_ID = 10
DISCONNECT_PACKET_ID = 26
KEEP_ALIVE_PACKET_ID = 35
CHUNK_DATA_PACKET_ID = 36
GAME_JOIN_PACKET_ID = 40
POSITION_SYNC_PACKET_ID = 60
PLAYER_RESPAWN_S2C_PACKET_ID = 65
CHUNK_DELTA_UPDATE_PACKET_ID = 67
# Serverbound.
TELEPORT_CONFIRM_PACKET_ID = 0
LOGIN_PLUGIN_RESPONSE_PACKET_ID = 2
CLIENT_SETTINGS_PACKET_ID = 8
PLAYER_ACTION_PACKET_ID = 29
UPDATE_SELECTED_SLOT_PACKET_ID = 40
PLAYER_INTERACT_BLOCK_PACKET_ID = 49

PLAYER_INVENTORY_WINDOW_ID = 0
PLAYER_INVENTORY_SCREEN_SLOT_ZERO = 36
PLAYER_INVENTORY_SCREEN_SLOT_COUNT = 46

type BlockPos = tuple[int, int, int]
type Vec3 = tuple[float, float, float]
type Rotation = tuple[float, float]
type Face = Literal["down", "up", "north", "south", "west", "east"]
type Dimension = Literal["minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"]

# (minimum Y, height)
MINECRAFT_1_20_1_DIMENSION_BOUNDS: dict[str, tuple[int, int]] = {
    "minecraft:overworld": (-64, 384),
    "minecraft:the_nether": (0, 256),
    "minecraft:the_end": (0, 256),
}
# Direction ordinal, normal vector, and the hit point on the face of a unit block.
FACES: dict[Face, tuple[int, BlockPos, Vec3]] = {
    "down": (0, (0, -1, 0), (0.5, 0.0, 0.5)),
    "up": (1, (0, 1, 0), (0.5, 1.0, 0.5)),
    "north": (2, (0, 0, -1), (0.5, 0.5, 0.0)),
    "south": (3, (0, 0, 1), (0.5, 0.5, 1.0)),
    "west": (4, (-1, 0, 0), (0.0, 0.5, 0.5)),
    "east": (5, (1, 0, 0), (1.0, 0.5, 0.5)),
}


class BlockUpdate(TypedDict):
    """One block state the server reported; the JSON shape used in client reports."""

    packetId: int
    position: BlockPos
    stateId: int
    source: NotRequired[str]


@dataclass(frozen=True)
class LoginSuccess:
    pass


@dataclass(frozen=True)
class LoginPluginRequest:
    message_id: int
    channel: str
    payload_bytes: int


@dataclass(frozen=True)
class GameJoin:
    pass


@dataclass(frozen=True)
class KeepAlive:
    keep_alive_id: bytes


@dataclass(frozen=True)
class PositionSync:
    position: Vec3
    rotation: Rotation
    flags: int
    teleport_id: int


@dataclass(frozen=True)
class BlockUpdates:
    updates: tuple[BlockUpdate, ...]

    def at(self, position: BlockPos) -> BlockUpdate | None:
        return next((update for update in self.updates if update["position"] == position), None)


@dataclass(frozen=True)
class ActionAck:
    sequence: int


@dataclass(frozen=True)
class ChunkData:
    chunk: tuple[int, int]


@dataclass(frozen=True)
class Respawn:
    pass


@dataclass(frozen=True)
class Disconnect:
    pass


@dataclass(frozen=True)
class Other:
    packet_id: int


type Clientbound = (
    LoginSuccess
    | LoginPluginRequest
    | GameJoin
    | KeepAlive
    | PositionSync
    | BlockUpdates
    | ActionAck
    | ChunkData
    | Respawn
    | Disconnect
    | Other
)


def _parse_ack(reader: Reader) -> ActionAck:
    sequence = reader.varint()
    reader.done("action acknowledgement")
    return ActionAck(sequence)


def _parse_keep_alive(reader: Reader) -> KeepAlive:
    keep_alive_id = reader.take(8, "keep-alive id")
    reader.done("keep-alive packet")
    return KeepAlive(keep_alive_id)


def _parse_chunk(reader: Reader) -> ChunkData:
    x, z = reader.unpack(">ii", "Chunk Data coordinates")
    return ChunkData((x, z))


def _parse_position(reader: Reader) -> PositionSync:
    x, y, z, yaw, pitch, flags = reader.unpack(">dddffB", "position synchronization")
    return PositionSync((x, y, z), (yaw, pitch), flags, reader.varint())


def _parse_block_updates(reader: Reader) -> BlockUpdates:
    return BlockUpdates(tuple(decode_block_updates(bytes(reader.data))))


PLAY_PARSERS: dict[int, Callable[[Reader], Clientbound]] = {
    PLAYER_ACTION_RESPONSE_PACKET_ID: _parse_ack,
    BLOCK_UPDATE_PACKET_ID: _parse_block_updates,
    DISCONNECT_PACKET_ID: lambda _reader: Disconnect(),
    KEEP_ALIVE_PACKET_ID: _parse_keep_alive,
    CHUNK_DATA_PACKET_ID: _parse_chunk,
    GAME_JOIN_PACKET_ID: lambda _reader: GameJoin(),
    POSITION_SYNC_PACKET_ID: _parse_position,
    PLAYER_RESPAWN_S2C_PACKET_ID: lambda _reader: Respawn(),
    CHUNK_DELTA_UPDATE_PACKET_ID: _parse_block_updates,
}


def parse_clientbound(body: Body, *, login_complete: bool = True) -> Clientbound:
    """Decode the fields the probes use; anything else stays `Other` and keeps its raw body."""
    if not login_complete:
        if body.packet_id == LOGIN_SUCCESS_PACKET_ID:
            return LoginSuccess()
        if body.packet_id == LOGIN_PLUGIN_REQUEST_PACKET_ID:
            return decode_login_plugin_request(body.data)
    parser = PLAY_PARSERS.get(body.packet_id)
    return Other(body.packet_id) if parser is None else parser(body.reader())


def decode_login_plugin_request(body: bytes) -> LoginPluginRequest:
    reader = Reader(body)
    packet_id = reader.varint()
    if packet_id != LOGIN_PLUGIN_REQUEST_PACKET_ID:
        raise ValueError(f"expected Login Plugin Request packet 4, received {packet_id}")
    message_id = reader.varint()
    if message_id < 0:
        raise ValueError("invalid Login Plugin Request message ID")
    channel = reader.string(32767, "Login Plugin Request channel")
    return LoginPluginRequest(message_id, channel, reader.remaining)


def decode_player_respawn_dimension(body: bytes) -> tuple[str, str]:
    """Return (dimension type, dimension) for a vanilla Player Respawn."""
    reader = Reader(body)
    packet_id = reader.varint()
    if packet_id != PLAYER_RESPAWN_S2C_PACKET_ID:
        raise ValueError(f"expected Protocol 763 Player Respawn packet, got {packet_id}")
    dimension_type = reader.string(512)
    dimension = reader.string(512)
    if dimension not in MINECRAFT_1_20_1_DIMENSION_BOUNDS:
        raise ValueError(f"Player Respawn used an unsupported dimension identifier: {dimension!r}")
    if dimension_type not in MINECRAFT_1_20_1_DIMENSION_BOUNDS:
        raise ValueError(f"Player Respawn used an unsupported dimension-type identifier: {dimension_type!r}")
    if reader.remaining < 8:
        raise ValueError("Player Respawn packet is truncated before its world seed")
    return dimension_type, dimension


def _signed(value: int, bits: int) -> int:
    value &= (1 << bits) - 1
    return value - (1 << bits) if value & (1 << (bits - 1)) else value


def decode_block_updates(body: bytes) -> list[BlockUpdate]:
    """Decode single-cell and section-delta updates; anything malformed yields no updates."""
    reader = Reader(body)
    packet_id = reader.varint()
    if packet_id not in (BLOCK_UPDATE_PACKET_ID, CHUNK_DELTA_UPDATE_PACKET_ID) or reader.remaining < 9:
        return []
    packed = int.from_bytes(reader.take(8), "big")
    if packet_id == BLOCK_UPDATE_PACKET_ID:
        position = (_signed(packed >> 38, 26), _signed(packed, 12), _signed(packed >> 12, 26))
        state_id = reader.varint()
        if state_id < 0 or reader.remaining:
            return []
        return [{"packetId": packet_id, "position": position, "stateId": state_id}]
    section = (_signed(packed >> 42, 22), _signed(packed, 20), _signed(packed >> 20, 22))
    count = reader.varint()
    if not 1 <= count <= 4096:
        return []
    updates: dict[int, BlockUpdate] = {}
    for _ in range(count):
        entry = reader.varlong()
        local, state_id = entry & 0xFFF, entry >> 12
        if state_id > 0x7FFFFFFF or local in updates:
            return []
        position = (
            (section[0] << 4) + ((local >> 8) & 0xF),
            (section[1] << 4) + (local & 0xF),
            (section[2] << 4) + ((local >> 4) & 0xF),
        )
        updates[local] = {"packetId": packet_id, "position": position, "stateId": state_id}
    return [] if reader.remaining else list(updates.values())


def _require_packet_id(packet_id: int, what: str) -> None:
    if not 0 <= packet_id <= 255:
        raise ValueError(f"expected {what} packet ID must be between 0 and 255")


@dataclass(frozen=True)
class ExactItem:
    """The persisted stack must be alone in screen slot 36."""

    packet_id: int
    item_id: int
    count: int
    record_empty: bool = False

    def __post_init__(self) -> None:
        _require_packet_id(self.packet_id, "inventory")
        if self.item_id < 0:
            raise ValueError("expected inventory item ID must be a non-negative integer")
        if not 1 <= self.count <= 127:
            raise ValueError("expected inventory item count must be between 1 and 127")


@dataclass(frozen=True)
class AllEmpty:
    packet_id: int

    def __post_init__(self) -> None:
        _require_packet_id(self.packet_id, "empty inventory")


type InventoryExpectation = ExactItem | AllEmpty


def _item_presence(reader: Reader, what: str) -> bool:
    present = reader.u8(f"{what} ItemStack presence flag")
    if present not in (0, 1):
        raise ValueError(f"invalid Protocol 763 {what} ItemStack presence flag")
    return present == 1


def _read_stack(reader: Reader) -> tuple[int, int] | None:
    if not _item_presence(reader, "inventory"):
        return None
    item_id = reader.varint()
    count = reader.u8("ItemStack count")
    if item_id < 0 or count < 1:
        raise ValueError("invalid Protocol 763 ItemStack item ID or count")
    # Fixture items are neither damageable nor NBT-synced; Minecraft writes a null NBT tag.
    if not reader.remaining or reader.u8() != 0:
        raise ValueError("M3 inventory packet contained unexpected ItemStack NBT")
    return item_id, count


def decode_inventory_contents(body: bytes, expected: InventoryExpectation) -> Report | None:
    """Decode the player inventory packet; `None` means it is not the one the fixture waits for."""
    reader = Reader(body)
    packet_id = reader.varint()
    if packet_id != expected.packet_id:
        return None
    window_id = reader.u8("Inventory Contents window ID")
    revision = reader.varint()
    slot_count = reader.varint()
    if window_id != PLAYER_INVENTORY_WINDOW_ID:
        raise ValueError(f"M3 player inventory packet used unexpected window ID {window_id}")
    if slot_count != PLAYER_INVENTORY_SCREEN_SLOT_COUNT:
        raise ValueError(f"M3 player inventory packet used unexpected slot count {slot_count}")
    slots = [(location, _read_stack(reader)) for location in (*range(slot_count), "carried")]
    reader.done("Inventory Contents packet")
    stacks = [(location, *stack) for location, stack in slots if stack]
    report: Report = {"packetId": packet_id, "windowId": window_id, "revision": revision, "slotCount": slot_count}
    return _match_inventory(report, stacks, expected)


def _match_inventory(
    report: Report, stacks: list[tuple[int | str, int, int]], expected: InventoryExpectation
) -> Report | None:
    empty: Report = {**report, "screenSlot": None, "itemId": None, "itemCount": 0, "allEmpty": True}
    match expected:
        case AllEmpty():
            if stacks:
                raise ValueError(f"M3 player inventory packet was not empty: {stacks}")
            return empty
        case ExactItem(item_id=item_id, count=count, record_empty=record_empty):
            if not stacks:
                return empty if record_empty else None
            wanted = (PLAYER_INVENTORY_SCREEN_SLOT_ZERO, item_id, count)
            if stacks != [wanted]:
                raise ValueError(
                    "M3 player inventory packet did not contain exactly the persisted diamond in screen slot 36: "
                    f"actual={stacks} expected={wanted}"
                )
            return {**report, "screenSlot": wanted[0], "itemId": item_id, "itemCount": count}


def decode_empty_player_slot_update(body: bytes, expected_packet_id: int) -> Report | None:
    """Recognize one ScreenHandlerSlotUpdate that empties the main-hand hotbar slot."""
    _require_packet_id(expected_packet_id, "player slot update")
    reader = Reader(body)
    packet_id = reader.varint()
    if packet_id != expected_packet_id:
        return None
    sync_id = reader.u8("ScreenHandlerSlotUpdate sync ID")
    revision = reader.varint()
    slot = int.from_bytes(reader.take(2, "ScreenHandlerSlotUpdate slot"), "big", signed=True)
    if sync_id != PLAYER_INVENTORY_WINDOW_ID or slot != PLAYER_INVENTORY_SCREEN_SLOT_ZERO:
        return None
    if _item_presence(reader, "player slot"):
        item_id = reader.varint()
        count = reader.u8("player slot ItemStack count")
        if reader.remaining != 1 or reader.u8() != 0:
            raise ValueError("M3 placement hotbar slot update contained unexpected ItemStack NBT")
        raise ValueError(
            "M3 placement did not consume exactly one Stone from the selected hotbar slot: "
            f"item_id={item_id} count={count}"
        )
    reader.done("empty player slot update")
    return {"packetId": packet_id, "syncId": sync_id, "revision": revision, "screenSlot": slot, "allEmpty": True}


def client_settings_payload(view_distance: int = 2) -> bytes:
    return (
        protocol_string("en_us")
        + struct.pack(">b", view_distance)
        + encode_varint(0)  # chat mode: enabled
        + b"\x01\x7f"  # chat colors, displayed skin parts
        + encode_varint(1)  # main hand: right
        + b"\x00\x01"  # text filtering, server listing
    )


def encoded_block_position(position: Sequence[int]) -> bytes:
    x, y, z = position
    if not -(1 << 25) <= x < (1 << 25) or not -(1 << 25) <= z < (1 << 25):
        raise ValueError("block update X/Z coordinate is outside Minecraft's packed position range")
    if not -(1 << 11) <= y < (1 << 11):
        raise ValueError("block update Y coordinate is outside Minecraft's packed position range")
    return (((x & 0x3FFFFFF) << 38) | ((z & 0x3FFFFFF) << 12) | (y & 0xFFF)).to_bytes(8, "big")


def player_action_payload(action: int, position: BlockPos, direction: int, sequence: int) -> bytes:
    if action not in (0, 1, 2):
        raise ValueError("Protocol 763 Player Action must be start, abort, or stop destroy block")
    if not 0 <= direction <= 5:
        raise ValueError("Protocol 763 block face must be between 0 and 5")
    if not 1 <= sequence <= (1 << 31) - 1:
        raise ValueError("Protocol 763 Player Action sequence must be a positive VarInt")
    return encode_varint(action) + encoded_block_position(position) + bytes((direction,)) + encode_varint(sequence)


def player_interact_block_payload(position: BlockPos, face: Face, sequence: int) -> bytes:
    """One vanilla main-hand Player Interact Block request."""
    if face not in FACES:
        raise ValueError("M3 block-placement face must be down, up, north, south, west, or east")
    if not 1 <= sequence <= (1 << 31) - 1:
        raise ValueError("M3 block-placement sequence must be a positive Protocol 763 VarInt")
    ordinal, _normal, hit = FACES[face]
    return (
        encode_varint(0)  # Hand.MAIN_HAND
        + encoded_block_position(position)
        + encode_varint(ordinal)
        + struct.pack(">fff", *hit)
        + b"\x00"  # BlockHitResult.isInsideBlock=false
        + encode_varint(sequence)
    )


def selected_hotbar_slot_payload(slot: int) -> bytes:
    if not 0 <= slot <= 8:
        raise ValueError("Protocol 763 selected hotbar slot must be between 0 and 8")
    return struct.pack(">h", slot)

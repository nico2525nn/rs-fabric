"""Read one block state out of a Protocol 763 Chunk Data packet."""

from dataclasses import dataclass

from protocol763.packets import CHUNK_DATA_PACKET_ID, MINECRAFT_1_20_1_DIMENSION_BOUNDS, BlockPos, BlockUpdate
from protocol763.wire import MAX_DECOMPRESSED_PACKET_BYTES, Reader

NBT_FIXED_SIZES = {1: 1, 2: 2, 3: 4, 4: 8, 5: 4, 6: 8}


def _skip_nbt_string(reader: Reader) -> None:
    (length,) = reader.unpack(">H", "NBT string length")
    reader.take(length, "NBT string")


def _skip_nbt_list(reader: Reader, depth: int) -> None:
    element_type, count = reader.unpack(">Bi", "NBT list header")
    if count < 0 or (count and element_type == 0):
        raise ValueError("invalid NBT list type or length")
    if count > reader.remaining:
        raise ValueError("NBT list count exceeds its enclosing packet")
    for _ in range(count):
        _skip_nbt_payload(reader, element_type, depth + 1)


def _skip_nbt_compound(reader: Reader, depth: int) -> None:
    while child := reader.u8("NBT compound"):
        _skip_nbt_string(reader)
        _skip_nbt_payload(reader, child, depth + 1)


def _skip_nbt_array(reader: Reader, element_size: int) -> None:
    (count,) = reader.unpack(">i", "NBT array length")
    reader.take(count * element_size, "NBT array")


def _skip_nbt_payload(reader: Reader, tag_type: int, depth: int = 0) -> None:
    if depth > 64:
        raise ValueError("NBT nesting exceeds the protocol probe limit")
    match tag_type:
        case 1 | 2 | 3 | 4 | 5 | 6:
            reader.take(NBT_FIXED_SIZES[tag_type], "NBT number")
        case 7:
            _skip_nbt_array(reader, 1)
        case 8:
            _skip_nbt_string(reader)
        case 9:
            _skip_nbt_list(reader, depth)
        case 10:
            _skip_nbt_compound(reader, depth)
        case 11:
            _skip_nbt_array(reader, 4)
        case 12:
            _skip_nbt_array(reader, 8)
        case _:
            raise ValueError(f"unknown NBT tag type {tag_type}")


def _read_palette(reader: Reader, bits: int) -> list[int]:
    length = reader.varint()
    if length <= 0 or length > (1 << bits):
        raise ValueError("invalid paletted-container palette length")
    palette = [reader.varint() for _ in range(length)]
    if min(palette) < 0:
        raise ValueError("negative value in paletted-container palette")
    return palette


@dataclass(frozen=True)
class _Container:
    entries: int
    min_indirect_bits: int
    max_indirect_bits: int


BLOCK_STATES = _Container(4096, 4, 8)
BIOMES = _Container(64, 0, 3)


def _read_paletted_container(reader: Reader, kind: _Container, index: int | None) -> int | None:
    """Consume one container and return the value at `index`, if one is asked for."""
    bits = reader.u8("paletted-container bits-per-entry")
    if bits == 0:
        value = reader.varint()
        if value < 0 or reader.varint() != 0:
            raise ValueError("invalid single-valued paletted container")
        return None if index is None else value
    palette: list[int] | None = None
    if bits <= kind.max_indirect_bits:
        if bits < kind.min_indirect_bits:
            raise ValueError("indirect palette uses fewer bits than the Protocol 763 minimum")
        palette = _read_palette(reader, bits)
    elif bits > 32:
        raise ValueError("direct paletted-container width exceeds block-state protocol bounds")
    per_long = 64 // bits
    expected = (kind.entries + per_long - 1) // per_long
    observed = reader.varint()
    if observed != expected:
        raise ValueError(f"paletted-container long count mismatch: observed={observed} expected={expected}")
    longs = reader.take(observed * 8, "paletted-container data")
    if index is None:
        return None
    packed = int.from_bytes(longs[index // per_long * 8 :][:8], "big")
    value = (packed >> (index % per_long * bits)) & ((1 << bits) - 1)
    if palette is None:
        return value
    if value >= len(palette):
        raise ValueError("paletted-container index is outside its palette")
    return palette[value]


def _chunk_sections(packet_body: bytes, target: BlockPos) -> bytes:
    reader = Reader(packet_body)
    packet_id = reader.varint()
    if packet_id != CHUNK_DATA_PACKET_ID:
        raise ValueError(f"expected Protocol 763 Chunk Data packet 36, received {packet_id}")
    chunk = reader.unpack(">ii", "Chunk Data coordinates")
    if chunk != (target[0] // 16, target[2] // 16):
        raise ValueError("Chunk Data packet does not contain the target position")
    if reader.u8("Chunk Data heightmaps") != 10:
        raise ValueError("Chunk Data heightmaps are not an NBT compound")
    _skip_nbt_string(reader)
    _skip_nbt_payload(reader, 10)
    length = reader.varint()
    if length < 0 or length > MAX_DECOMPRESSED_PACKET_BYTES:
        raise ValueError("Chunk Data section payload exceeds protocol probe bounds")
    return reader.take(length, "Chunk Data section payload")


def _decode_in_dimension(packet_body: bytes, target: BlockPos, dimension: str) -> int:
    bounds = MINECRAFT_1_20_1_DIMENSION_BOUNDS.get(dimension)
    if bounds is None:
        raise ValueError(f"unsupported Protocol 763 chunk dimension: {dimension!r}")
    min_y, height = bounds
    x, y, z = target
    sections = Reader(_chunk_sections(packet_body, target))
    if not min_y <= y < min_y + height:
        raise ValueError(f"target Y is outside the Minecraft 1.20.1 {dimension} height")
    target_section = (y - min_y) // 16
    target_index = (y & 15) * 256 + (z & 15) * 16 + (x & 15)
    state_id: int | None = None
    single_valued = 0
    for section in range(height // 16):
        (count,) = sections.unpack(">H", "Chunk Data section block count")
        # The counter adds one per non-Air block and one per non-empty fluid, so
        # waterlogged states can push it past the 4096 voxels of a section.
        if count > 2 * 4096:
            raise ValueError(f"invalid Chunk Data section block-and-fluid count: section={section} value={count}")
        if sections.remaining and sections.data[sections.offset] == 0:
            single_valued += 1
        value = _read_paletted_container(sections, BLOCK_STATES, target_index if section == target_section else None)
        _read_paletted_container(sections, BIOMES, None)
        state_id = value if section == target_section else state_id
    if state_id is None:
        raise ValueError(f"Chunk Data is missing the target {dimension} section")
    # 1.20.1 pre-sizes the byte array with PaletteStorage.getSize() but writes the real long
    # array, leaving one zero byte per zero-bit block-state storage.
    trailing = sections.take(sections.remaining)
    if len(trailing) not in (0, single_valued) or any(trailing):
        raise ValueError(
            "Chunk Data section payload has invalid trailing padding: "
            f"observed={len(trailing)} expected_zero_or={single_valued} target_section={target_section}"
        )
    return state_id


def decode_chunk_target_block_state(
    packet_body: bytes, target: BlockPos, dimension: str = "minecraft:overworld"
) -> int:
    """`auto` accepts whichever vanilla section layout decodes unambiguously."""
    if dimension != "auto":
        return _decode_in_dimension(packet_body, target, dimension)
    decoded: set[int] = set()
    errors: list[str] = []
    for candidate in ("minecraft:overworld", "minecraft:the_nether"):
        try:
            decoded.add(_decode_in_dimension(packet_body, target, candidate))
        except (ValueError, EOFError) as error:
            errors.append(f"{candidate}: {error}")
    if len(decoded) > 1:
        raise ValueError("Chunk Data section layout is ambiguous across supported vanilla dimensions")
    if not decoded:
        raise ValueError("Chunk Data section layout matches no supported vanilla dimension: " + "; ".join(errors))
    return decoded.pop()


@dataclass(frozen=True)
class SeenBlock:
    update: BlockUpdate


@dataclass(frozen=True)
class SeenChunk:
    chunk: tuple[int, int]
    body: bytes


type Observation = SeenBlock | SeenChunk


def observed_state(observation: Observation, target: BlockPos, dimension: str) -> BlockUpdate | None:
    """Resolve the exact target state from a Block Update or Chunk Data observation."""
    match observation:
        case SeenBlock(update):
            return {**update, "source": "block-update"} if update["position"] == target else None
        case SeenChunk(chunk, body):
            if chunk != (target[0] // 16, target[2] // 16):
                return None
            # Chunk Data queued before a dimension change may still use the Overworld layout.
            layout = "auto" if dimension in ("minecraft:the_nether", "minecraft:the_end") else dimension
            state_id = decode_chunk_target_block_state(body, target, layout)
            return {"packetId": CHUNK_DATA_PACKET_ID, "position": target, "stateId": state_id, "source": "chunk-data"}

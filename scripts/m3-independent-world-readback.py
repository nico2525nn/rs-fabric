#!/usr/bin/env python3
"""Read a stopped M3 world's Anvil block state and playerdata directly from disk.

This verifier deliberately uses neither the Rust runtime, the Java server, nor a
Protocol 763 client. It parses `region/r.X.Z.mca` chunk NBT (1.20.1 section
palettes, non-spanning packed indices) and gzip `playerdata/<uuid>.dat` NBT with
a small standalone reader, so it can run after the world lease is released.
"""

from __future__ import annotations

import argparse
import gzip
import json
from pathlib import Path
import re
import struct
import sys
import uuid
import zlib


SECTOR_BYTES = 4096
HEADER_BYTES = 2 * SECTOR_BYTES
MAX_NBT_DEPTH = 64
MIN_BUILD_Y = -64
MAX_BUILD_Y = 319

TAG_END = 0
TAG_BYTE = 1
TAG_SHORT = 2
TAG_INT = 3
TAG_LONG = 4
TAG_FLOAT = 5
TAG_DOUBLE = 6
TAG_BYTE_ARRAY = 7
TAG_STRING = 8
TAG_LIST = 9
TAG_COMPOUND = 10
TAG_INT_ARRAY = 11
TAG_LONG_ARRAY = 12

_SCALAR_FORMATS = {
    TAG_BYTE: ">b",
    TAG_SHORT: ">h",
    TAG_INT: ">i",
    TAG_LONG: ">q",
    TAG_FLOAT: ">f",
    TAG_DOUBLE: ">d",
}
_ARRAY_ITEM_BYTES = {TAG_BYTE_ARRAY: 1, TAG_INT_ARRAY: 4, TAG_LONG_ARRAY: 8}
_RESULT_PREFIX = "M3_INDEPENDENT_WORLD_READBACK_OK "


class _Reader:
    def __init__(self, data: bytes) -> None:
        self.data = data
        self.offset = 0

    def take(self, count: int) -> bytes:
        if count < 0 or count > len(self.data) - self.offset:
            raise ValueError("NBT data is truncated or declares an impossible length")
        start = self.offset
        self.offset += count
        return self.data[start : self.offset]

    def unpack(self, fmt: str):
        return struct.unpack(fmt, self.take(struct.calcsize(fmt)))[0]

    def remaining(self) -> int:
        return len(self.data) - self.offset


def _read_string(reader: _Reader) -> str:
    length = reader.unpack(">H")
    return reader.take(length).decode("utf-8")


def _read_payload(reader: _Reader, tag: int, depth: int):
    if depth > MAX_NBT_DEPTH:
        raise ValueError("NBT nesting exceeds the supported depth")
    if tag in _SCALAR_FORMATS:
        return reader.unpack(_SCALAR_FORMATS[tag])
    if tag == TAG_STRING:
        return _read_string(reader)
    if tag in _ARRAY_ITEM_BYTES:
        count = reader.unpack(">i")
        if count < 0 or count * _ARRAY_ITEM_BYTES[tag] > reader.remaining():
            raise ValueError("NBT array length exceeds the remaining data")
        if tag == TAG_BYTE_ARRAY:
            return list(reader.take(count))
        if tag == TAG_INT_ARRAY:
            return list(struct.unpack(f">{count}i", reader.take(4 * count)))
        return list(struct.unpack(f">{count}q", reader.take(8 * count)))
    if tag == TAG_LIST:
        element_tag = reader.unpack(">b")
        count = reader.unpack(">i")
        if count < 0 or (count > 0 and element_tag == TAG_END):
            raise ValueError("NBT list has an invalid length or element type")
        if count > reader.remaining():
            raise ValueError("NBT list length exceeds the remaining data")
        return [_read_payload(reader, element_tag, depth + 1) for _ in range(count)]
    if tag == TAG_COMPOUND:
        compound = {}
        while True:
            child_tag = reader.unpack(">b")
            if child_tag == TAG_END:
                return compound
            name = _read_string(reader)
            compound[name] = _read_payload(reader, child_tag, depth + 1)
    raise ValueError(f"unsupported NBT tag {tag}")


def parse_root_compound(data: bytes) -> dict:
    reader = _Reader(data)
    if reader.unpack(">b") != TAG_COMPOUND:
        raise ValueError("NBT root is not a compound")
    _read_string(reader)
    root = _read_payload(reader, TAG_COMPOUND, 0)
    if reader.remaining():
        raise ValueError("NBT root has trailing bytes")
    return root


def read_chunk_nbt(region_file: Path, chunk_x: int, chunk_z: int) -> dict | None:
    data = region_file.read_bytes()
    if len(data) < HEADER_BYTES:
        raise ValueError(f"region file is shorter than its header: {region_file}")
    index = (chunk_x & 31) + (chunk_z & 31) * 32
    (entry,) = struct.unpack(">I", data[index * 4 : index * 4 + 4])
    sector_offset = entry >> 8
    sector_count = entry & 0xFF
    if entry == 0:
        return None
    if sector_offset < 2 or sector_count == 0 or (sector_offset + sector_count) * SECTOR_BYTES > len(data):
        raise ValueError(f"chunk location is outside the region file: {chunk_x},{chunk_z}")
    start = sector_offset * SECTOR_BYTES
    (length,) = struct.unpack(">I", data[start : start + 4])
    if length < 1 or length > sector_count * SECTOR_BYTES - 4:
        raise ValueError(f"chunk payload length is invalid: {length}")
    compression = data[start + 4]
    payload = data[start + 5 : start + 4 + length]
    if compression == 1:
        decoded = gzip.decompress(payload)
    elif compression == 2:
        decoded = zlib.decompress(payload)
    else:
        raise ValueError(f"unsupported chunk compression type: {compression}")
    return parse_root_compound(decoded)


def _palette_entry_name(entry: dict) -> str:
    name = entry.get("Name")
    if not isinstance(name, str):
        raise ValueError("block palette entry has no string Name")
    return name


def block_name_at(chunk: dict, x: int, y: int, z: int) -> str:
    if not MIN_BUILD_Y <= y <= MAX_BUILD_Y:
        raise ValueError(f"block y is outside the 1.20.1 build range: {y}")
    if chunk.get("Status") != "minecraft:full":
        raise ValueError(f"chunk is not fully generated: {chunk.get('Status')!r}")
    section_y = y >> 4
    sections = [section for section in chunk.get("sections", []) if section.get("Y") == section_y]
    if len(sections) != 1:
        raise ValueError(f"chunk has {len(sections)} sections for Y={section_y}")
    states = sections[0].get("block_states")
    if not isinstance(states, dict) or not isinstance(states.get("palette"), list):
        raise ValueError("section has no block_states palette")
    palette = states["palette"]
    if not palette:
        raise ValueError("section palette is empty")
    if len(palette) == 1:
        return _palette_entry_name(palette[0])
    packed = states.get("data")
    if not isinstance(packed, list):
        raise ValueError("multi-entry section palette has no packed data")
    bits = max(4, (len(palette) - 1).bit_length())
    values_per_long = 64 // bits
    index = ((y & 15) * 16 + (z & 15)) * 16 + (x & 15)
    long_index, slot = divmod(index, values_per_long)
    if long_index >= len(packed):
        raise ValueError("packed block data is shorter than its section")
    word = packed[long_index] & 0xFFFFFFFFFFFFFFFF
    palette_index = (word >> (slot * bits)) & ((1 << bits) - 1)
    if palette_index >= len(palette):
        raise ValueError(f"palette index {palette_index} is outside the palette")
    return _palette_entry_name(palette[palette_index])


def read_block(world: Path, x: int, y: int, z: int) -> dict:
    region_directory = world / "region"
    chunk_x, chunk_z = x >> 4, z >> 4
    region_file = region_directory / f"r.{chunk_x >> 5}.{chunk_z >> 5}.mca"
    chunk = read_chunk_nbt(region_file, chunk_x, chunk_z)
    if chunk is None:
        raise ValueError(f"chunk {chunk_x},{chunk_z} is not present in {region_file.name}")
    return {
        "region": region_file.name,
        "chunk": [chunk_x, chunk_z],
        "position": [x, y, z],
        "blockName": block_name_at(chunk, x, y, z),
    }


def read_playerdata(world: Path, player_uuid: str) -> dict:
    canonical = str(uuid.UUID(player_uuid))
    if canonical != player_uuid:
        raise ValueError(f"player UUID must be a canonical lowercase UUID: {player_uuid!r}")
    playerdata = world / "playerdata"
    files = sorted(path.name for path in playerdata.glob("*.dat"))
    if files != [f"{canonical}.dat"]:
        raise ValueError(f"playerdata files are {files}, expected exactly {canonical}.dat")
    root = parse_root_compound(gzip.decompress((playerdata / f"{canonical}.dat").read_bytes()))
    inventory = root.get("Inventory")
    if not isinstance(inventory, list):
        raise ValueError("playerdata has no Inventory list")
    counts: dict[str, int] = {}
    for item in inventory:
        item_id = item.get("id")
        count = item.get("Count")
        if not isinstance(item_id, str) or not isinstance(count, int):
            raise ValueError("playerdata inventory item has no id or Count")
        counts[item_id] = counts.get(item_id, 0) + count
    return {"file": f"{canonical}.dat", "itemCounts": dict(sorted(counts.items()))}


_EXPECT_ITEM = re.compile(r"^(minecraft:[a-z0-9_./-]+)=(\d+)$")


def parse_expected_item(value: str) -> tuple[str, int]:
    match = _EXPECT_ITEM.fullmatch(value)
    if match is None:
        raise argparse.ArgumentTypeError(f"expected item must look like minecraft:diamond=1: {value!r}")
    return match.group(1), int(match.group(2))


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--world-directory", type=Path, required=True)
    parser.add_argument("--block", type=int, nargs=3, metavar=("X", "Y", "Z"), required=True)
    parser.add_argument("--expect-block", required=True)
    parser.add_argument("--player-uuid", required=True)
    parser.add_argument(
        "--expect-item",
        type=parse_expected_item,
        action="append",
        default=[],
        help="exact playerdata item total, e.g. minecraft:diamond=1 (repeatable)",
    )
    return parser


def run(args: argparse.Namespace) -> dict:
    world = args.world_directory
    if not world.is_dir():
        raise ValueError(f"world directory does not exist: {world}")
    x, y, z = args.block
    block = read_block(world, x, y, z)
    if block["blockName"] != args.expect_block:
        raise ValueError(
            f"Anvil block at {x},{y},{z} is {block['blockName']}, expected {args.expect_block}"
        )
    playerdata = read_playerdata(world, args.player_uuid)
    for item_id, expected_count in args.expect_item:
        actual = playerdata["itemCounts"].get(item_id, 0)
        if actual != expected_count:
            raise ValueError(f"playerdata {item_id} count is {actual}, expected {expected_count}")
    return {"block": block, "playerdata": playerdata}


def main() -> None:
    args = build_parser().parse_args()
    try:
        result = run(args)
    except (OSError, ValueError, struct.error, zlib.error, gzip.BadGzipFile, UnicodeDecodeError) as error:
        print(f"M3_INDEPENDENT_WORLD_READBACK_FAILED {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error
    print(_RESULT_PREFIX + json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Regression tests for the standalone M3 Anvil/playerdata readback verifier."""

from __future__ import annotations

import argparse
import gzip
import importlib.util
import io
from pathlib import Path
import contextlib
import struct
import sys
import tempfile
import unittest
import unittest.mock
import zlib


SCRIPT = Path(__file__).with_name("m3-independent-world-readback.py")
SPEC = importlib.util.spec_from_file_location("m3_independent_world_readback", SCRIPT)
readback = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = readback
SPEC.loader.exec_module(readback)

PLAYER_UUID = "39cb45fa-4e1c-3a4a-af8b-f1ae57570e91"
# The stopped Full Java handoff fixture's saved cell (chunk -34,-9 in r.-2.-1.mca).
HANDOFF_BLOCK = (-542, 64, -132)


def _nbt_string(text: str) -> bytes:
    encoded = text.encode("utf-8")
    return struct.pack(">H", len(encoded)) + encoded


def _named(tag: int, name: str, payload: bytes) -> bytes:
    return bytes([tag]) + _nbt_string(name) + payload


def _compound(children: list[bytes]) -> bytes:
    return b"".join(children) + b"\x00"


def _list(element_tag: int, payloads: list[bytes]) -> bytes:
    return bytes([element_tag]) + struct.pack(">i", len(payloads)) + b"".join(payloads)


def _root(payload: bytes) -> bytes:
    return bytes([readback.TAG_COMPOUND]) + _nbt_string("") + payload


def _long_array(values: list[int]) -> bytes:
    return struct.pack(f">i{len(values)}q", len(values), *values)


def _pack(palette_indices: dict[int, int], bits: int) -> list[int]:
    values_per_long = 64 // bits
    count = (4096 + values_per_long - 1) // values_per_long
    words = [0] * count
    for index, value in palette_indices.items():
        long_index, slot = divmod(index, values_per_long)
        words[long_index] |= value << (slot * bits)
    return [w - (1 << 64) if w >= 1 << 63 else w for w in words]


def _section(y: int, palette: list[str], packed: dict[int, int] | None = None) -> bytes:
    entries = [_compound([_named(readback.TAG_STRING, "Name", _nbt_string(name))]) for name in palette]
    children = [_named(readback.TAG_LIST, "palette", _list(readback.TAG_COMPOUND, entries))]
    if len(palette) > 1:
        bits = max(4, (len(palette) - 1).bit_length())
        children.append(_named(readback.TAG_LONG_ARRAY, "data", _long_array(_pack(packed or {}, bits))))
    return _compound([
        _named(readback.TAG_BYTE, "Y", struct.pack(">b", y)),
        _named(readback.TAG_COMPOUND, "block_states", _compound(children)),
    ])


def _chunk_nbt(sections: list[bytes], status: str = "minecraft:full") -> bytes:
    return _root(_compound([
        _named(readback.TAG_STRING, "Status", _nbt_string(status)),
        _named(readback.TAG_LIST, "sections", _list(readback.TAG_COMPOUND, sections)),
    ]))


def _region_with_chunk(chunk_x: int, chunk_z: int, nbt: bytes, compression: int = 2) -> bytes:
    payload = zlib.compress(nbt) if compression == 2 else gzip.compress(nbt)
    body = struct.pack(">I", len(payload) + 1) + bytes([compression]) + payload
    sectors = (len(body) + 4095) // 4096
    header = bytearray(8192)
    index = (chunk_x & 31) + (chunk_z & 31) * 32
    struct.pack_into(">I", header, index * 4, (2 << 8) | sectors)
    return bytes(header) + body.ljust(sectors * 4096, b"\x00")


def _write_world(root: Path, *, region: bytes | None = None, chunk: tuple[int, int] = (-34, -9),
                 player_files: dict[str, bytes] | None = None) -> Path:
    world = root / "world"
    (world / "region").mkdir(parents=True)
    (world / "playerdata").mkdir()
    region_name = f"r.{chunk[0] >> 5}.{chunk[1] >> 5}.mca"
    if region is not None:
        (world / "region" / region_name).write_bytes(region)
    for name, data in (player_files or {}).items():
        (world / "playerdata" / name).write_bytes(data)
    return world


def _playerdata(item_id: str = "minecraft:diamond", count: int = 1) -> bytes:
    item = _compound([
        _named(readback.TAG_STRING, "id", _nbt_string(item_id)),
        _named(readback.TAG_BYTE, "Count", struct.pack(">b", count)),
        _named(readback.TAG_BYTE, "Slot", struct.pack(">b", 36)),
    ])
    root = _root(_compound([_named(readback.TAG_LIST, "Inventory", _list(readback.TAG_COMPOUND, [item]))]))
    return gzip.compress(root)


def _handoff_chunk_nbt() -> bytes:
    # Section Y=4 covers y=64..79; glass sits at local (x=14, y=0, z=4) = (-542, 64, -132) mod 16.
    local = ((0 * 16) + (-132 & 15)) * 16 + (-542 & 15)
    return _chunk_nbt([
        _section(-4, ["minecraft:air"]),
        _section(4, ["minecraft:air", "minecraft:glass"], {local: 1}),
    ])


class ReadBlockTests(unittest.TestCase):
    def setUp(self) -> None:
        self._temp = tempfile.TemporaryDirectory()
        self.root = Path(self._temp.name)

    def tearDown(self) -> None:
        self._temp.cleanup()

    def test_reads_glass_from_the_handoff_cell_with_negative_coordinates(self) -> None:
        region = _region_with_chunk(-34, -9, _handoff_chunk_nbt())
        world = _write_world(self.root, region=region)
        block = readback.read_block(world, *HANDOFF_BLOCK)
        self.assertEqual(block["blockName"], "minecraft:glass")
        self.assertEqual(block["region"], "r.-2.-1.mca")
        self.assertEqual(block["chunk"], [-34, -9])

    def test_air_after_the_same_cell_is_saved_as_air(self) -> None:
        local = ((0 * 16) + (-132 & 15)) * 16 + (-542 & 15)
        nbt = _chunk_nbt([_section(4, ["minecraft:air", "minecraft:glass"], {local: 0})])
        world = _write_world(self.root, region=_region_with_chunk(-34, -9, nbt))
        self.assertEqual(readback.read_block(world, *HANDOFF_BLOCK)["blockName"], "minecraft:air")

    def test_single_entry_palette_needs_no_packed_data(self) -> None:
        nbt = _chunk_nbt([_section(4, ["minecraft:air"])])
        world = _write_world(self.root, region=_region_with_chunk(-34, -9, nbt))
        self.assertEqual(readback.read_block(world, *HANDOFF_BLOCK)["blockName"], "minecraft:air")

    def test_five_bit_packing_does_not_span_long_boundaries(self) -> None:
        palette = [f"minecraft:test_{index}" for index in range(17)]
        # With 17 entries, bits=5 and 12 values per long; index 12 begins the second long.
        packed = {index: index % 17 for index in range(4096)}
        nbt = _chunk_nbt([_section(0, palette, packed)])
        world = _write_world(self.root, region=_region_with_chunk(0, 0, nbt), chunk=(0, 0))
        for x, y, z in ((0, 0, 0), (13, 3, 7), (15, 15, 15)):
            index = ((y * 16) + z) * 16 + x
            expected = palette[index % 17]
            self.assertEqual(readback.block_name_at(readback.parse_root_compound(nbt), x, y, z), expected)
        index = ((3 * 16) + 7) * 16 + 13
        self.assertEqual(readback.read_block(world, 13, 3, 7)["blockName"], palette[index % 17])

    def test_rejects_chunk_that_is_not_fully_generated(self) -> None:
        nbt = _chunk_nbt([_section(4, ["minecraft:air"])], status="minecraft:features")
        world = _write_world(self.root, region=_region_with_chunk(-34, -9, nbt))
        with self.assertRaisesRegex(ValueError, "not fully generated"):
            readback.read_block(world, *HANDOFF_BLOCK)

    def test_rejects_palette_index_outside_the_palette(self) -> None:
        local = ((0 * 16) + (-132 & 15)) * 16 + (-542 & 15)
        nbt = _chunk_nbt([_section(4, ["minecraft:air", "minecraft:glass"], {local: 5})])
        world = _write_world(self.root, region=_region_with_chunk(-34, -9, nbt))
        with self.assertRaisesRegex(ValueError, "outside the palette"):
            readback.read_block(world, *HANDOFF_BLOCK)

    def test_rejects_missing_chunk_and_missing_section(self) -> None:
        world = _write_world(self.root, region=bytes(8192))
        with self.assertRaisesRegex(ValueError, "not present"):
            readback.read_block(world, *HANDOFF_BLOCK)
        nbt = _chunk_nbt([_section(0, ["minecraft:air"])])
        world2 = _write_world(Path(tempfile.mkdtemp(dir=self.root)), region=_region_with_chunk(-34, -9, nbt))
        with self.assertRaisesRegex(ValueError, "0 sections for Y=4"):
            readback.read_block(world2, *HANDOFF_BLOCK)

    def test_rejects_truncated_region_and_bad_location(self) -> None:
        world = _write_world(self.root, region=b"\x00" * 100)
        with self.assertRaisesRegex(ValueError, "shorter than its header"):
            readback.read_block(world, *HANDOFF_BLOCK)
        header = bytearray(8192)
        struct.pack_into(">I", header, ((-34 & 31) + (-9 & 31) * 32) * 4, (9999 << 8) | 1)
        world2 = _write_world(Path(tempfile.mkdtemp(dir=self.root)), region=bytes(header))
        with self.assertRaisesRegex(ValueError, "outside the region file"):
            readback.read_block(world2, *HANDOFF_BLOCK)

    def test_rejects_unsupported_compression_and_impossible_nbt_lengths(self) -> None:
        payload = zlib.compress(_handoff_chunk_nbt())
        body = struct.pack(">I", len(payload) + 1) + bytes([4]) + payload
        header = bytearray(8192)
        struct.pack_into(">I", header, ((-34 & 31) + (-9 & 31) * 32) * 4, (2 << 8) | 1)
        world = _write_world(self.root, region=bytes(header) + body.ljust(4096, b"\x00"))
        with self.assertRaisesRegex(ValueError, "unsupported chunk compression"):
            readback.read_block(world, *HANDOFF_BLOCK)
        huge_list = _root(_compound([_named(readback.TAG_LIST, "sections", struct.pack(">bi", readback.TAG_COMPOUND, 10**9))]))
        with self.assertRaisesRegex(ValueError, "exceeds the remaining data"):
            readback.parse_root_compound(huge_list)

    def test_rejects_a_chunk_palette_with_no_name(self) -> None:
        palette_entry = _compound([_named(readback.TAG_STRING, "Other", _nbt_string("x"))])
        section = _compound([
            _named(readback.TAG_BYTE, "Y", struct.pack(">b", 4)),
            _named(readback.TAG_COMPOUND, "block_states", _compound([
                _named(readback.TAG_LIST, "palette", _list(readback.TAG_COMPOUND, [palette_entry])),
            ])),
        ])
        nbt = _chunk_nbt([section])
        world = _write_world(self.root, region=_region_with_chunk(-34, -9, nbt))
        with self.assertRaisesRegex(ValueError, "no string Name"):
            readback.read_block(world, *HANDOFF_BLOCK)


class PlayerdataAndRunTests(unittest.TestCase):
    def setUp(self) -> None:
        self._temp = tempfile.TemporaryDirectory()
        self.root = Path(self._temp.name)

    def tearDown(self) -> None:
        self._temp.cleanup()

    def _world(self, *, player: bytes | None = None, extra_player: bool = False) -> Path:
        files = {f"{PLAYER_UUID}.dat": player if player is not None else _playerdata()}
        if extra_player:
            files["00000000-0000-0000-0000-000000000001.dat"] = _playerdata()
        region = _region_with_chunk(-34, -9, _handoff_chunk_nbt())
        return _write_world(self.root, region=region, player_files=files)

    def _args(self, world: Path, *, expect_block: str = "minecraft:glass",
              items: list[tuple[str, int]] | None = None) -> argparse.Namespace:
        return argparse.Namespace(
            world_directory=world,
            block=list(HANDOFF_BLOCK),
            expect_block=expect_block,
            player_uuid=PLAYER_UUID,
            expect_item=items or [],
        )

    def test_run_checks_block_and_playerdata_counts(self) -> None:
        world = self._world()
        result = readback.run(self._args(world, items=[("minecraft:diamond", 1)]))
        self.assertEqual(result["block"]["blockName"], "minecraft:glass")
        self.assertEqual(result["playerdata"]["itemCounts"], {"minecraft:diamond": 1})

    def test_run_rejects_wrong_block_and_wrong_item_count(self) -> None:
        world = self._world()
        with self.assertRaisesRegex(ValueError, "expected minecraft:air"):
            readback.run(self._args(world, expect_block="minecraft:air"))
        with self.assertRaisesRegex(ValueError, "diamond count is 1, expected 2"):
            readback.run(self._args(world, items=[("minecraft:diamond", 2)]))

    def test_playerdata_must_be_exactly_the_expected_uuid(self) -> None:
        world = self._world(extra_player=True)
        with self.assertRaisesRegex(ValueError, "expected exactly"):
            readback.read_playerdata(world, PLAYER_UUID)

    def test_playerdata_rejects_non_canonical_uuid(self) -> None:
        world = self._world()
        with self.assertRaises(ValueError):
            readback.read_playerdata(world, PLAYER_UUID.upper().replace("-", ""))

    def test_expected_item_argument_is_strict(self) -> None:
        self.assertEqual(readback.parse_expected_item("minecraft:diamond=1"), ("minecraft:diamond", 1))
        with self.assertRaises(argparse.ArgumentTypeError):
            readback.parse_expected_item("diamond=1")
        with self.assertRaises(argparse.ArgumentTypeError):
            readback.parse_expected_item("minecraft:diamond=-1")

    def test_main_prints_one_result_line_and_fails_closed(self) -> None:
        world = self._world()
        argv = [
            "m3-independent-world-readback.py", "--world-directory", str(world),
            "--block", "-542", "64", "-132", "--expect-block", "minecraft:glass",
            "--player-uuid", PLAYER_UUID, "--expect-item", "minecraft:diamond=1",
        ]
        out = io.StringIO()
        with unittest.mock.patch.object(sys, "argv", argv), contextlib.redirect_stdout(out):
            readback.main()
        self.assertTrue(out.getvalue().startswith(readback._RESULT_PREFIX))

        argv[argv.index("minecraft:glass")] = "minecraft:air"
        err = io.StringIO()
        with unittest.mock.patch.object(sys, "argv", argv), contextlib.redirect_stderr(err):
            with self.assertRaises(SystemExit) as raised:
                readback.main()
        self.assertEqual(raised.exception.code, 1)
        self.assertIn("M3_INDEPENDENT_WORLD_READBACK_FAILED", err.getvalue())


if __name__ == "__main__":
    unittest.main()

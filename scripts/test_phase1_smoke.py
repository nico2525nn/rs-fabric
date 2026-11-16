#!/usr/bin/env python3
"""Unit coverage for the shared Protocol 763 comparison probe."""

import hashlib
import importlib.util
import io
from pathlib import Path
import struct
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest import mock
import zlib


SCRIPT = Path(__file__).with_name("phase1-smoke.py")
SPEC = importlib.util.spec_from_file_location("phase1_smoke", SCRIPT)
phase1 = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(phase1)


def valid_login_response_frames():
    def compressed_packet(packet_id, payload=b""):
        body = phase1.encode_varint(packet_id) + payload
        return phase1.packet(phase1.encode_varint(len(body)) + zlib.compress(body))

    frames = [phase1.packet(phase1.encode_varint(3) + phase1.encode_varint(0))]
    frames.extend((compressed_packet(2), compressed_packet(40)))
    chunk_payload = struct.pack(">ii", 0, 0)
    frames.extend(compressed_packet(36, chunk_payload) for _ in range(49))
    spawn_payload = struct.pack(">dddffB", 0.5, 64.0, 0.5, 0.0, 0.0, 0)
    frames.append(compressed_packet(60, spawn_payload + phase1.encode_varint(1)))
    frames.append(compressed_packet(35, b"\x00" * 8))
    return frames


def inventory_contents_body(item_id=None, item_count=None, slot=36, window_id=0, slot_count=46):
    body = bytearray(
        phase1.encode_varint(19)
        + bytes([window_id])
        + phase1.encode_varint(7)
        + phase1.encode_varint(slot_count)
    )
    for index in range(slot_count):
        if item_id is not None and index == slot:
            body.extend(b"\x01")
            body.extend(phase1.encode_varint(item_id))
            body.extend(bytes([item_count, 0]))
        else:
            body.extend(b"\x00")
    body.extend(b"\x00")  # Empty carried ItemStack.
    return bytes(body)


def encode_varlong(value):
    if not isinstance(value, int) or isinstance(value, bool) or not 0 <= value < (1 << 63):
        raise ValueError("VarLong value is outside the non-negative signed 64-bit range")
    encoded = bytearray()
    while value > 0x7F:
        encoded.append((value & 0x7F) | 0x80)
        value >>= 7
    encoded.append(value)
    return bytes(encoded)


def chunk_delta_update_body(updates):
    if not updates:
        raise ValueError("Chunk Delta Update test packets need at least one block update")
    section_x, section_y, section_z = (coordinate // 16 for coordinate in updates[0][0])
    if any(tuple(coordinate // 16 for coordinate in position) != (section_x, section_y, section_z)
           for position, _state_id in updates):
        raise ValueError("Chunk Delta Update test entries must share one section")
    packed_section_position = (
        ((section_x & 0x3FFFFF) << 42)
        | ((section_z & 0x3FFFFF) << 20)
        | (section_y & 0xFFFFF)
    )
    body = bytearray(
        phase1.encode_varint(phase1.CHUNK_DELTA_UPDATE_PACKET_ID)
        + struct.pack(">Q", packed_section_position)
        + phase1.encode_varint(len(updates))
    )
    for (x, y, z), state_id in updates:
        local_position = ((x & 0xF) << 8) | ((z & 0xF) << 4) | (y & 0xF)
        body.extend(encode_varlong((state_id << 12) | local_position))
    return bytes(body)


def packed_container_data(entry_count, bits, values):
    values_per_long = 64 // bits
    longs = [0] * ((entry_count + values_per_long - 1) // values_per_long)
    for index, value in values.items():
        longs[index // values_per_long] |= value << ((index % values_per_long) * bits)
    return phase1.encode_varint(len(longs)) + b"".join(
        struct.pack(">Q", value) for value in longs
    )


def packed_container(entry_count, bits, values):
    return bytes([bits]) + packed_container_data(entry_count, bits, values)


def test_chunk_packet(
    position,
    target_state,
    palette_mode,
    *,
    include_java_padding=True,
    extra_padding=0,
    heightmaps=b"\x0a\x00\x00\x00",
    first_section_non_empty_count=None,
    dimension="minecraft:overworld",
):
    dimension_min_y, dimension_height = phase1.MINECRAFT_1_20_1_DIMENSION_BOUNDS[dimension]
    target_section = (position[1] - dimension_min_y) // 16
    target_index = (position[1] & 15) * 256 + (position[2] & 15) * 16 + (position[0] & 15)
    sections = bytearray()
    single_value_block_state_sections = 0
    for section_index in range(dimension_height // 16):
        if section_index != target_section:
            block_states = b"\x00" + phase1.encode_varint(0) + phase1.encode_varint(0)
            non_empty_count = 0
        elif palette_mode == "single":
            block_states = b"\x00" + phase1.encode_varint(target_state) + phase1.encode_varint(0)
            non_empty_count = int(target_state != 0)
        elif palette_mode == "indirect":
            block_states = (
                b"\x04"
                + phase1.encode_varint(2)
                + phase1.encode_varint(0)
                + phase1.encode_varint(target_state)
                + packed_container_data(4096, 4, {target_index: 1})
            )
            non_empty_count = int(target_state != 0)
        elif palette_mode == "direct":
            block_states = packed_container(4096, 15, {target_index: target_state})
            non_empty_count = int(target_state != 0)
        else:
            raise AssertionError(f"unknown test palette mode: {palette_mode}")
        if section_index == 0 and first_section_non_empty_count is not None:
            non_empty_count = first_section_non_empty_count
        if block_states[0] == 0:
            single_value_block_state_sections += 1
        sections.extend(struct.pack(">H", non_empty_count))
        sections.extend(block_states)
        sections.extend(b"\x00" + phase1.encode_varint(0) + phase1.encode_varint(0))
    if include_java_padding:
        sections.extend(bytes(single_value_block_state_sections))
    sections.extend(bytes(extra_padding))

    body = (
        phase1.encode_varint(36)
        + struct.pack(">ii", position[0] // 16, position[2] // 16)
        + heightmaps
        + phase1.encode_varint(len(sections))
        + sections
    )
    return body


def chunk_login_frames(target_position, target_state):
    frames = valid_login_response_frames()
    for index in range(49):
        body = (
            test_chunk_packet(target_position, target_state, "single")
            if index == 0
            else phase1.encode_varint(36) + struct.pack(">ii", index, 0)
        )
        frames[3 + index] = phase1.packet(phase1.encode_varint(len(body)) + zlib.compress(body))
    return frames


class Phase1ProbeHelpersTest(unittest.TestCase):
    def test_default_login_smoke_tolerates_bounded_modded_dimension_respawn(self):
        def protocol_string(value):
            encoded = value.encode("utf-8")
            return phase1.encode_varint(len(encoded)) + encoded

        body = (
            phase1.encode_varint(phase1.PLAYER_RESPAWN_S2C_PACKET_ID)
            + protocol_string("modded:moon_type")
            + protocol_string("modded:moon")
            + b"\x00" * 15
        )
        frame = phase1.packet(phase1.encode_varint(len(body)) + zlib.compress(body))
        frames = valid_login_response_frames()
        frames.insert(3, frame)

        class ScriptedSocket:
            def __init__(self, incoming):
                self.incoming = bytearray(incoming)

            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def settimeout(self, _timeout):
                pass

            def setsockopt(self, *_args):
                pass

            def sendall(self, _data):
                pass

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

        fake_socket = ScriptedSocket(b"".join(frames))
        with mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                username="ModdedRespawn",
                require_fixed_spawn=False,
            )

        self.assertGreater(result["loginSuccessPackets"], 0)
        self.assertEqual([], result["respawnDimensions"])

    def test_play_packet_id_three_is_not_confused_with_login_set_compression(self):
        class BytesSocket:
            def __init__(self, incoming):
                self.incoming = bytearray(incoming)

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

        compression_frame = phase1.packet(
            phase1.encode_varint(3) + phase1.encode_varint(256)
        )
        play_animation_frame = phase1.packet(phase1.encode_varint(3) + b"\x01")

        self.assertEqual(
            (3, None, 256, False),
            phase1.read_play_packet(BytesSocket(compression_frame), False),
        )
        packet_id, body, threshold, compressed = phase1.read_play_packet(
            BytesSocket(play_animation_frame),
            False,
            allow_set_compression=False,
        )
        self.assertEqual(3, packet_id)
        self.assertEqual(phase1.encode_varint(3) + b"\x01", body)
        self.assertIsNone(threshold)
        self.assertFalse(compressed)

    def test_fragmentation_profiles_split_each_protocol_frame_and_record_socket_writes(self):
        frames = (b"handshake-frame", b"login-start-frame")

        one_byte = phase1.protocol_fragment_chunks(frames[0], "one-byte")
        uneven = phase1.protocol_fragment_chunks(frames[1], "uneven")

        self.assertEqual([bytes([byte]) for byte in frames[0]], one_byte)
        self.assertEqual(frames[1], b"".join(uneven))
        self.assertGreater(len(uneven), 1)
        self.assertGreater(len(set(map(len, uneven))), 1)

        fake_socket = mock.Mock()
        with mock.patch.object(phase1.time, "sleep"):
            evidence = phase1.send_fragmented_protocol_frames(
                fake_socket,
                frames,
                "uneven",
            )

        self.assertEqual(
            (phase1.socket.IPPROTO_TCP, phase1.socket.TCP_NODELAY, 1),
            fake_socket.setsockopt.call_args.args,
        )
        self.assertEqual(evidence["writeCount"], fake_socket.sendall.call_count)
        self.assertEqual(2, evidence["frameCount"])
        self.assertEqual([len(frame) for frame in frames], evidence["frameBytes"])
        self.assertEqual(False, evidence["wireSegmentBoundariesObserved"])

    def test_fragmentation_helper_rejects_unknown_profiles(self):
        with self.assertRaisesRegex(ValueError, "unknown Protocol 763 fragmentation profile"):
            phase1.protocol_fragment_chunks(b"frame", "unknown")

    def test_login_probe_runs_fragmented_handshake_and_login_on_its_fresh_socket(self):
        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(b"".join(valid_login_response_frames()))
                self.sent = []
                self.socket_options = []

            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def settimeout(self, _timeout):
                pass

            def setsockopt(self, *option):
                self.socket_options.append(option)

            def sendall(self, data):
                self.sent.append(bytes(data))

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

        fake_socket = ScriptedSocket()
        with (
            mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket) as connect,
            mock.patch.object(phase1.time, "sleep"),
        ):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                username="Fragmented",
                require_fixed_spawn=False,
                fragmentation_profile="one-byte",
            )

        evidence = result["clientWriteFragmentation"]
        self.assertEqual(1, connect.call_count)
        self.assertEqual([(phase1.socket.IPPROTO_TCP, phase1.socket.TCP_NODELAY, 1)], fake_socket.socket_options)
        self.assertEqual(2, evidence["frameCount"])
        self.assertEqual(evidence["writeCount"], sum(map(len, evidence["writeSizesByFrame"])))
        self.assertEqual(
            evidence["writeCount"],
            len(fake_socket.sent[: evidence["writeCount"]]),
        )
        self.assertTrue(all(len(write) == 1 for write in fake_socket.sent[: evidence["writeCount"]]))
        self.assertGreater(result["loginSuccessPackets"], 0)
        self.assertGreater(result["gameJoinPackets"], 0)

    def test_expected_chunk_view_is_centered_on_rust_spawn(self):
        chunks = phase1.expected_chunks_around((0.5, 64.0, 0.5))

        self.assertEqual(49, len(chunks))
        self.assertIn((0, 0), chunks)
        self.assertIn((-4, 0), chunks)
        self.assertNotIn((5, 0), chunks)

    def test_negative_spawn_uses_floor_semantics_at_chunk_boundaries(self):
        chunks = phase1.expected_chunks_around((-16.1, 70.0, -0.1))

        self.assertIn((-2, -1), chunks)
        self.assertIn((-6, -1), chunks)
        self.assertNotIn((-7, -1), chunks)

    def test_decodes_single_palette_air_from_negative_coordinate_chunk(self):
        position = (-7, 98, 2)

        self.assertEqual(0, phase1.decode_chunk_target_block_state(test_chunk_packet(position, 0, "single"), position))

    def test_decodes_single_palette_non_air_block_state(self):
        position = (-7, 98, 2)

        self.assertEqual(519, phase1.decode_chunk_target_block_state(test_chunk_packet(position, 519, "single"), position))

    def test_decodes_indirect_block_state_palette_at_the_exact_section_index(self):
        position = (-7, 98, 2)

        self.assertEqual(
            519,
            phase1.decode_chunk_target_block_state(test_chunk_packet(position, 519, "indirect"), position),
        )

    def test_decodes_direct_block_state_palette(self):
        position = (-7, 98, 2)

        self.assertEqual(
            519,
            phase1.decode_chunk_target_block_state(test_chunk_packet(position, 519, "direct"), position),
        )

    def test_decodes_nether_and_end_chunk_data_with_their_exact_height(self):
        position = (-7, 129, 2)
        for dimension in ("minecraft:the_nether", "minecraft:the_end"):
            with self.subTest(dimension=dimension):
                packet = test_chunk_packet(
                    position, 519, "indirect", dimension=dimension
                )
                self.assertEqual(
                    519,
                    phase1.decode_chunk_target_block_state(packet, position, dimension),
                )

    def test_non_overworld_dimension_is_valid_for_reload_chunk_state_checks(self):
        with self.assertRaisesRegex(
            SystemExit,
            "--m3-player-action-dimension requires --m3-break-block or --expect-block-in-chunk",
        ):
            phase1.validate_player_action_dimension_context(
                "minecraft:the_nether",
                break_block_position=None,
                expected_block_in_chunk=None,
            )

        self.assertIsNone(
            phase1.validate_player_action_dimension_context(
                "minecraft:the_nether",
                break_block_position=None,
                expected_block_in_chunk=(-3, 129, 45, 0),
            )
        )

    def test_auto_target_selection_decodes_nether_chunk_sections(self):
        position = (0, 129, 3)
        chunk = test_chunk_packet(
            position, 519, "indirect", dimension="minecraft:the_nether"
        )
        selected = phase1.select_m3_player_action_target_from_server_updates(
            [("chunk-data", ((0, 0), chunk))],
            (0.5, 128.0, 0.5),
            (0.0, 0.0),
            dimension="minecraft:the_nether",
        )

        self.assertEqual(position, selected["position"])
        self.assertEqual(519, selected["stateId"])
        self.assertEqual("chunk-data", selected["source"])

    def test_nether_action_tolerates_overworld_chunk_data_queued_before_respawn(self):
        position = (0, 129, 3)
        overworld_chunk = test_chunk_packet(
            position, 0, "single", dimension="minecraft:overworld"
        )
        nether_chunk = test_chunk_packet(
            position, 519, "indirect", dimension="minecraft:the_nether"
        )
        selected = phase1.select_m3_player_action_target_from_server_updates(
            [
                ("chunk-data", ((0, 0), overworld_chunk)),
                ("block-update", {"position": position, "stateId": 519}),
                ("chunk-data", ((0, 0), nether_chunk)),
            ],
            (0.5, 128.0, 0.5),
            (0.0, 0.0),
            dimension="minecraft:the_nether",
        )

        self.assertIsNotNone(selected)
        self.assertEqual(position, selected["position"])
        self.assertEqual(519, selected["stateId"])
        self.assertEqual("chunk-data", selected["source"])

    def test_rejects_truncated_or_wrong_coordinate_chunk_data(self):
        position = (-7, 98, 2)
        body = test_chunk_packet(position, 519, "indirect")

        with self.assertRaisesRegex(ValueError, "enclosing packet"):
            phase1.decode_chunk_target_block_state(body[:-1], position)
        wrong_chunk = body[:1] + struct.pack(">ii", 0, 0) + body[9:]
        with self.assertRaisesRegex(ValueError, "does not contain the target position"):
            phase1.decode_chunk_target_block_state(wrong_chunk, position)

    def test_decodes_without_java_preallocation_padding(self):
        position = (-7, 98, 2)
        packet = test_chunk_packet(position, 519, "indirect", include_java_padding=False)

        self.assertEqual(519, phase1.decode_chunk_target_block_state(packet, position))

    def test_skips_network_nbt_heightmap_long_arrays_before_section_data(self):
        position = (-7, 98, 2)
        heightmap_name = b"WORLD_SURFACE"
        heightmaps = (
            b"\x0a\x00\x00"  # Unnamed root compound.
            + b"\x0c"  # TAG_Long_Array.
            + struct.pack(">H", len(heightmap_name))
            + heightmap_name
            + struct.pack(">i", 36)
            + bytes(36 * 8)
            + b"\x00"  # End root compound.
        )

        self.assertEqual(
            519,
            phase1.decode_chunk_target_block_state(
                test_chunk_packet(position, 519, "indirect", heightmaps=heightmaps), position
            ),
        )

    def test_accepts_section_block_and_fluid_count_above_voxel_count(self):
        position = (-5, 72, 3)
        packet = test_chunk_packet(
            position,
            519,
            "indirect",
            first_section_non_empty_count=4119,
        )

        self.assertEqual(519, phase1.decode_chunk_target_block_state(packet, position))

    def test_accepts_section_block_and_fluid_count_at_protocol_bound(self):
        position = (-5, 72, 3)
        packet = test_chunk_packet(
            position,
            519,
            "indirect",
            first_section_non_empty_count=8192,
        )

        self.assertEqual(519, phase1.decode_chunk_target_block_state(packet, position))

    def test_rejects_section_block_and_fluid_count_above_protocol_bound(self):
        position = (-5, 72, 3)
        packet = test_chunk_packet(
            position,
            519,
            "indirect",
            first_section_non_empty_count=8193,
        )

        with self.assertRaisesRegex(ValueError, "invalid Chunk Data section block-and-fluid count"):
            phase1.decode_chunk_target_block_state(packet, position)

    def test_rejects_heightmap_nbt_array_lengths_outside_the_chunk_packet(self):
        position = (-7, 98, 2)
        heightmap_name = b"WORLD_SURFACE"
        heightmaps = (
            b"\x0a\x00\x00"
            + b"\x0c"
            + struct.pack(">H", len(heightmap_name))
            + heightmap_name
            + struct.pack(">i", 1 << 30)
        )
        packet = test_chunk_packet(position, 519, "indirect", heightmaps=heightmaps)

        with self.assertRaisesRegex(ValueError, "NBT field exceeds its enclosing packet"):
            phase1.decode_chunk_target_block_state(packet, position)

    def test_rejects_padding_that_does_not_match_zero_bit_block_sections(self):
        position = (-7, 98, 2)
        packet = test_chunk_packet(position, 519, "indirect", extra_padding=1)

        with self.assertRaisesRegex(ValueError, "invalid trailing padding"):
            phase1.decode_chunk_target_block_state(packet, position)

    def test_block_update_decoder_matches_the_packed_live_position_and_state(self):
        position = (0, 80, 0)
        body = (
            phase1.encode_varint(10)
            + phase1.encoded_block_position(position)
            + phase1.encode_varint(1234)
        )

        self.assertEqual(
            {"packetId": 10, "position": position, "stateId": 1234},
            phase1.decode_block_update(body, position),
        )
        self.assertEqual(
            {"packetId": 10, "position": position, "stateId": 1234},
            phase1.decode_block_update(body),
        )
        wrong_packet_id_body = (
            phase1.encode_varint(11)
            + phase1.encoded_block_position(position)
            + phase1.encode_varint(1234)
        )
        self.assertIsNone(phase1.decode_block_update(wrong_packet_id_body, position))
        self.assertIsNone(phase1.decode_block_update(body, (1, 80, 0)))
        self.assertIsNone(phase1.decode_block_update(body + b"\x00", position))

    def test_block_update_decoder_sign_extends_negative_packed_coordinates(self):
        position = (-513, -64, -1025)
        body = (
            phase1.encode_varint(10)
            + phase1.encoded_block_position(position)
            + phase1.encode_varint(1234)
        )

        self.assertEqual(
            {"packetId": 10, "position": position, "stateId": 1234},
            phase1.decode_block_update(body),
        )

    def test_chunk_delta_update_decoder_expands_all_cells_and_matches_a_later_target(self):
        preceding_cell = (-11, 70, 6)
        target = (-10, 70, 6)
        body = chunk_delta_update_body([(preceding_cell, 519), (target, 0)])

        self.assertEqual(
            [
                {
                    "packetId": phase1.CHUNK_DELTA_UPDATE_PACKET_ID,
                    "position": preceding_cell,
                    "stateId": 519,
                },
                {
                    "packetId": phase1.CHUNK_DELTA_UPDATE_PACKET_ID,
                    "position": target,
                    "stateId": 0,
                },
            ],
            phase1.decode_block_updates(body),
        )
        self.assertEqual(
            {"packetId": phase1.CHUNK_DELTA_UPDATE_PACKET_ID, "position": target, "stateId": 0},
            phase1.decode_block_update(body, target),
        )
        self.assertIsNone(phase1.decode_block_update(body, (10, 70, 6)))
        self.assertEqual([], phase1.decode_block_updates(body + b"\x00"))

    def test_chunk_delta_update_decoder_sign_extends_negative_section_coordinates(self):
        position = (-513, -64, -1025)
        body = chunk_delta_update_body([(position, 20935)])

        self.assertEqual(
            {"packetId": phase1.CHUNK_DELTA_UPDATE_PACKET_ID, "position": position, "stateId": 20935},
            phase1.decode_block_update(body),
        )

    def test_chunk_delta_update_decoder_rejects_invalid_counts_and_duplicate_cells(self):
        position = (0, 64, 0)
        valid = chunk_delta_update_body([(position, 0)])
        packet_prefix = (
            phase1.encode_varint(phase1.CHUNK_DELTA_UPDATE_PACKET_ID)
            + valid[len(phase1.encode_varint(phase1.CHUNK_DELTA_UPDATE_PACKET_ID)) :
                    len(phase1.encode_varint(phase1.CHUNK_DELTA_UPDATE_PACKET_ID)) + 8]
        )
        self.assertEqual([], phase1.decode_block_updates(packet_prefix + phase1.encode_varint(0)))
        self.assertEqual(
            [],
            phase1.decode_block_updates(
                chunk_delta_update_body([(position, 0), (position, 1)])
            ),
        )

    def test_m3_player_action_initial_state_can_be_bound_to_the_client_observation(self):
        updates = [{"stateId": 20}, {"stateId": 34}, {"stateId": 0}]

        self.assertEqual(34, phase1.resolve_m3_player_action_initial_state_id("auto", updates))
        self.assertEqual(7, phase1.resolve_m3_player_action_initial_state_id(7, updates))
        with self.assertRaisesRegex(ValueError, "did not observe a non-Air"):
            phase1.resolve_m3_player_action_initial_state_id("auto", [{"stateId": 0}])

    def test_m3_sequential_action_resolves_and_checks_the_second_position_state(self):
        second_position_updates = [{"stateId": 519}]

        self.assertEqual(
            519,
            phase1.resolve_m3_sequential_player_action_initial_state_id(
                "auto",
                second_position_updates,
                519,
            ),
        )
        with self.assertRaisesRegex(ValueError, "target does not match the first prepared state"):
            phase1.resolve_m3_sequential_player_action_initial_state_id(
                "auto",
                [{"stateId": 520}],
                519,
            )
        with self.assertRaisesRegex(ValueError, "still observe the exact prepared state"):
            phase1.resolve_m3_sequential_player_action_initial_state_id(
                "auto",
                [{"stateId": 519}, {"stateId": 0}],
                519,
            )

    def test_m3_fallback_action_requires_a_different_non_air_state_from_java(self):
        self.assertEqual(
            41,
            phase1.resolve_m3_fallback_player_action_initial_state_id(
                [{"stateId": 95}, {"stateId": 41}],
                95,
            ),
        )
        for updates in ([], [{"stateId": 0}], [{"stateId": 95}]):
            with self.subTest(updates=updates):
                with self.assertRaisesRegex(ValueError, "different non-Air block first"):
                    phase1.resolve_m3_fallback_player_action_initial_state_id(updates, 95)

    def test_m3_break_accepts_a_java_replacement_only_in_fallback_profile(self):
        self.assertTrue(
            phase1.m3_player_action_final_state_is_accepted(0, 0, 519)
        )
        self.assertTrue(
            phase1.m3_player_action_final_state_is_accepted(
                0,
                2091,
                519,
                allow_java_fallback_state=True,
            )
        )
        self.assertFalse(
            phase1.m3_player_action_final_state_is_accepted(0, 2091, 519)
        )
        self.assertFalse(
            phase1.m3_player_action_final_state_is_accepted(
                0,
                519,
                519,
                allow_java_fallback_state=True,
            )
        )
        self.assertFalse(
            phase1.m3_player_action_final_state_is_accepted(
                0,
                -1,
                519,
                allow_java_fallback_state=True,
            )
        )

    def test_login_probe_matches_automatic_block_update_to_server_spawned_view(self):
        position = (0, 65, 1)
        update_body = (
            phase1.encode_varint(phase1.BLOCK_UPDATE_PACKET_ID)
            + phase1.encoded_block_position(position)
            + phase1.encode_varint(95)
        )
        compressed_update = (
            phase1.encode_varint(len(update_body)) + zlib.compress(update_body)
        )
        frames = valid_login_response_frames()
        # The explicit update may arrive before the spawn packet reveals its exact target.
        frames.insert(-2, phase1.packet(compressed_update))
        output = io.StringIO()
        fake_socket = mock.Mock()
        fake_socket.__enter__ = mock.Mock(return_value=fake_socket)
        fake_socket.__exit__ = mock.Mock(return_value=False)
        fake_socket.incoming = bytearray(b"".join(frames))
        fake_socket.sent = []

        def recv(count):
            data = bytes(fake_socket.incoming[:count])
            del fake_socket.incoming[:count]
            return data

        fake_socket.recv.side_effect = recv
        fake_socket.settimeout = mock.Mock()
        fake_socket.sendall.side_effect = lambda data: fake_socket.sent.append(data)

        with (
            mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket),
            redirect_stdout(output),
        ):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                require_fixed_spawn=False,
                expect_block_update="auto",
            )

        self.assertEqual((0, 65, 1), tuple(result["expectedBlockUpdate"]))
        self.assertEqual([{"packetId": 10, "stateId": 95}], result["blockUpdates"])
        self.assertIn("BLOCK_UPDATE_RECEIVED position=(0, 65, 1) packet_id=10 state_id=95", output.getvalue())

    def test_auto_block_update_discovery_handles_more_than_its_previous_pre_spawn_limit(self):
        target = (0, 65, 1)

        def compressed_block_update(position, state_id):
            body = (
                phase1.encode_varint(phase1.BLOCK_UPDATE_PACKET_ID)
                + phase1.encoded_block_position(position)
                + phase1.encode_varint(state_id)
            )
            return phase1.packet(phase1.encode_varint(len(body)) + zlib.compress(body))

        frames = valid_login_response_frames()
        preceding_updates = [
            compressed_block_update((100 + index, 65, 100), 1)
            for index in range(1024)
        ]
        updates = preceding_updates + [compressed_block_update(target, 95)]
        frames = frames[:-2] + updates + frames[-2:]
        fake_socket = mock.Mock()
        fake_socket.__enter__ = mock.Mock(return_value=fake_socket)
        fake_socket.__exit__ = mock.Mock(return_value=False)
        fake_socket.incoming = bytearray(b"".join(frames))
        fake_socket.sendall.side_effect = lambda _data: None
        fake_socket.recv.side_effect = lambda count: self._recv_bytes(fake_socket, count)
        fake_socket.settimeout = mock.Mock()

        with mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                require_fixed_spawn=False,
                expect_block_update="auto",
            )

        self.assertEqual(target, tuple(result["expectedBlockUpdate"]))
        self.assertEqual([{"packetId": 10, "stateId": 95}], result["blockUpdates"])

    @staticmethod
    def _recv_bytes(fake_socket, count):
        data = bytes(fake_socket.incoming[:count])
        del fake_socket.incoming[:count]
        return data

    def test_auto_player_action_reads_exact_target_state_from_spawn_chunk_data(self):
        spawn = (0.5, 64.0, 0.5)
        target = phase1.player_action_target_from_view(spawn, (0.0, 0.0))

        def compressed_chunk(position, state_id):
            chunk_body = test_chunk_packet(position, state_id, "indirect")
            return phase1.packet(
                phase1.encode_varint(len(chunk_body)) + zlib.compress(chunk_body)
            )

        target_chunk = (target[0] // 16, target[2] // 16)
        base_frames = valid_login_response_frames()
        spawn_frame = base_frames[-2]
        keep_alive_frame = base_frames[-1]
        chunk_frames = [
            compressed_chunk(
                target if coordinates == target_chunk else (coordinates[0] * 16, 65, coordinates[1] * 16),
                519 if coordinates == target_chunk else 0,
            )
            for coordinates in phase1.expected_chunks_around(spawn)
        ]
        frames = base_frames[:3] + chunk_frames + [spawn_frame, keep_alive_frame]
        fake_socket = mock.Mock()
        fake_socket.__enter__ = mock.Mock(return_value=fake_socket)
        fake_socket.__exit__ = mock.Mock(return_value=False)
        fake_socket.incoming = bytearray(b"".join(frames))
        fake_socket.sent = []

        def recv(count):
            data = bytes(fake_socket.incoming[:count])
            del fake_socket.incoming[:count]
            return data

        fake_socket.recv.side_effect = recv
        fake_socket.settimeout = mock.Mock()
        fake_socket.sendall.side_effect = lambda data: fake_socket.sent.append(data)
        observed = {}

        def capture_action(
            _sock,
            position,
            _spawn_position,
            expected_initial_state_id,
            _timeout,
            _compression_enabled,
            _compression_threshold,
            _max_response_packet_count,
            initial_block_updates,
            **_kwargs,
        ):
            observed["position"] = position
            observed["expectedInitialStateId"] = expected_initial_state_id
            observed["initialBlockUpdates"] = initial_block_updates
            return {"position": list(position), "inventoryUpdates": []}

        with (
            mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket),
            mock.patch.object(phase1, "perform_m3_player_block_break", side_effect=capture_action),
        ):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                require_fixed_spawn=False,
                break_block_position="auto",
                break_block_state_id="auto",
            )

        self.assertEqual(target, observed["position"])
        self.assertEqual(519, observed["expectedInitialStateId"])
        self.assertEqual(
            [
                {
                    "packetId": 36,
                    "position": target,
                    "stateId": 519,
                    "source": "chunk-data",
                }
            ],
            observed["initialBlockUpdates"],
        )
        self.assertEqual(target, tuple(result["playerAction"]["position"]))

    def test_server_update_target_selection_uses_nearest_live_block_on_player_view_ray(self):
        spawn = (0.5, 64.0, 0.5)
        self.assertAlmostEqual(
            1.5,
            phase1.player_view_ray_block_intersection_distance(
                spawn, (0.0, 0.0), (0, 65, 2)
            ),
        )
        self.assertIsNone(
            phase1.player_view_ray_block_intersection_distance(
                spawn, (0.0, 0.0), (1, 65, 2)
            )
        )
        self.assertIsNone(
            phase1.player_view_ray_block_intersection_distance(
                spawn, (0.0, 0.0), (0, 65, 7)
            )
        )
        observations = [
            ("block-update", {"position": (1, 65, 2), "stateId": 519}),
            ("block-update", {"position": (0, 65, 4), "stateId": 519}),
            ("block-update", {"position": (0, 65, 2), "stateId": 519}),
            ("block-update", {"position": (0, 65, 2), "stateId": 0}),
        ]

        self.assertEqual(
            {
                "position": (0, 65, 4),
                "stateId": 519,
                "rayEntryDistance": 3.5,
                "candidateUpdateCount": 1,
                "source": "block-update",
            },
            phase1.select_m3_player_action_target_from_server_updates(
                observations, spawn, (0.0, 0.0)
            ),
        )
        self.assertIsNone(
            phase1.select_m3_player_action_target_from_server_updates(
                [("block-update", {"position": (0, 65, 4), "stateId": 519})],
                spawn,
                (0.0, 0.0),
                require_adjacent_pair=True,
            )
        )
        self.assertEqual(
            {
                "position": (0, 65, 3),
                "stateId": 519,
                "rayEntryDistance": 2.5,
                "candidateUpdateCount": 2,
                "source": "block-update",
            },
            phase1.select_m3_player_action_target_from_server_updates(
                [
                    ("block-update", {"position": (0, 65, 4), "stateId": 519}),
                    ("block-update", {"position": (0, 65, 3), "stateId": 519}),
                ],
                spawn,
                (0.0, 0.0),
                require_adjacent_pair=True,
            ),
        )
        self.assertEqual(
            (0, 65, 5),
            phase1.player_view_ray_adjacent_block_after_target(
                spawn, (0.0, 0.0), (0, 65, 4)
            ),
        )
        with self.assertRaisesRegex(ValueError, "ambiguous edge"):
            phase1.player_view_ray_adjacent_block_after_target(
                (0.0, 64.0, 0.0), (-45.0, 0.0), (1, 65, 1)
            )

    def test_action_target_uses_latest_state_after_chunk_refresh_and_requires_direct_update(self):
        spawn = (0.5, 64.0, 0.5)
        target = (0, 65, 3)
        chunk_coordinates = (target[0] // 16, target[2] // 16)
        direct_update = ("block-update", {"position": target, "stateId": 519})
        glass_chunk = (
            "chunk-data",
            (chunk_coordinates, test_chunk_packet(target, 519, "indirect")),
        )
        air_chunk = (
            "chunk-data",
            (chunk_coordinates, test_chunk_packet(target, 0, "indirect")),
        )

        self.assertIsNone(
            phase1.select_m3_player_action_target_from_server_updates(
                [glass_chunk], spawn, (0.0, 0.0), require_block_update=True
            )
        )
        self.assertIsNone(
            phase1.select_m3_player_action_target_from_server_updates(
                [direct_update, air_chunk], spawn, (0.0, 0.0), require_block_update=True
            )
        )
        self.assertEqual(
            {
                "position": target,
                "stateId": 519,
                "rayEntryDistance": 2.5,
                "candidateUpdateCount": 1,
                "source": "chunk-data",
            },
            phase1.select_m3_player_action_target_from_server_updates(
                [direct_update, glass_chunk],
                spawn,
                (0.0, 0.0),
                require_block_update=True,
            ),
        )

    def test_java_fallback_action_uses_the_exact_server_block_update_target(self):
        spawn = (0.5, 64.0, 0.5)
        target = (0, 65, 3)
        off_ray_decoy = (1, 65, 2)
        self.assertNotEqual(
            target,
            phase1.player_action_target_from_view(spawn, (0.0, 0.0), distance=0.7),
        )

        def compressed_packet(packet_id, payload=b""):
            body = phase1.encode_varint(packet_id) + payload
            return phase1.packet(phase1.encode_varint(len(body)) + zlib.compress(body))

        def compressed_chunk(position, state_id):
            chunk_body = test_chunk_packet(position, state_id, "indirect")
            return phase1.packet(
                phase1.encode_varint(len(chunk_body)) + zlib.compress(chunk_body)
            )

        def block_update(position, state_id):
            return compressed_packet(
                phase1.BLOCK_UPDATE_PACKET_ID,
                phase1.encoded_block_position(position) + phase1.encode_varint(state_id),
            )

        base_frames = valid_login_response_frames()
        spawn_frame = base_frames[-2]
        keep_alive_frame = base_frames[-1]
        chunk_frames = [
            compressed_chunk(
                target if coordinates == (target[0] // 16, target[2] // 16)
                else (coordinates[0] * 16, 65, coordinates[1] * 16),
                519 if coordinates == (target[0] // 16, target[2] // 16) else 0,
            )
            for coordinates in phase1.expected_chunks_around(spawn)
        ]
        off_ray_updates = [
            block_update((100 + index, 65, 2), 519)
            for index in range(phase1.MAX_PENDING_AUTO_ACTION_OBSERVATIONS + 1)
        ]
        frames = (
            base_frames[:3]
            + chunk_frames
            + [spawn_frame, keep_alive_frame]
            + off_ray_updates
            + [block_update(off_ray_decoy, 519), block_update(target, 519)]
        )
        fake_socket = mock.Mock()
        fake_socket.__enter__ = mock.Mock(return_value=fake_socket)
        fake_socket.__exit__ = mock.Mock(return_value=False)
        fake_socket.incoming = bytearray(b"".join(frames))
        fake_socket.sent = []

        def recv(count):
            data = bytes(fake_socket.incoming[:count])
            del fake_socket.incoming[:count]
            return data

        fake_socket.recv.side_effect = recv
        fake_socket.settimeout = mock.Mock()
        fake_socket.sendall.side_effect = lambda data: fake_socket.sent.append(data)
        actions = []

        def capture_action(
            _sock,
            position,
            _spawn_position,
            expected_initial_state_id,
            _timeout,
            _compression_enabled,
            _compression_threshold,
            _max_response_packet_count,
            _initial_block_updates,
            **kwargs,
        ):
            actions.append(
                {
                    "position": position,
                    "initialStateId": expected_initial_state_id,
                    "selectedHotbarSlot": kwargs.get("select_hotbar_slot"),
                }
            )
            return {
                "position": list(position),
                "initialStateId": expected_initial_state_id,
                "finalStateId": 0,
                "inventoryUpdates": [],
                "additionalBlockUpdates": [],
            }

        output = io.StringIO()
        with (
            mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket),
            mock.patch.object(phase1, "perform_m3_player_block_break", side_effect=capture_action),
            mock.patch.object(
                phase1,
                "wait_for_m3_player_action_state_transition",
                return_value=[{"position": target, "stateId": 2091}],
            ),
            redirect_stdout(output),
        ):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                require_fixed_spawn=False,
                break_block_position="auto",
                break_block_state_id="auto",
                break_block_select_hotbar_slot=0,
                break_second_same_block=True,
            )

        self.assertEqual(
            [
                {"position": target, "initialStateId": 519, "selectedHotbarSlot": 0},
                {"position": target, "initialStateId": 2091, "selectedHotbarSlot": 0},
            ],
            actions,
        )
        self.assertEqual(target, tuple(result["playerAction"]["position"]))
        self.assertEqual([target, target], [tuple(action["position"]) for action in result["playerActions"]])
        self.assertIn(
            "M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE "
            "position=(0, 65, 3) state_id=519 ray_entry_distance=2.500000 ",
            output.getvalue(),
        )

    def test_sequential_auto_targets_follow_server_ray_hit_and_its_exit_cell(self):
        spawn = (0.5, 64.0, 0.5)
        primary = (0, 65, 3)
        secondary = (0, 65, 4)
        off_ray_decoy = (1, 65, 2)

        def compressed_packet(packet_id, payload=b""):
            body = phase1.encode_varint(packet_id) + payload
            return phase1.packet(phase1.encode_varint(len(body)) + zlib.compress(body))

        def block_update(position, state_id):
            return compressed_packet(
                phase1.BLOCK_UPDATE_PACKET_ID,
                phase1.encoded_block_position(position) + phase1.encode_varint(state_id),
            )

        def compressed_chunk(position, state_id):
            chunk_body = test_chunk_packet(position, state_id, "indirect")
            return phase1.packet(
                phase1.encode_varint(len(chunk_body)) + zlib.compress(chunk_body)
            )

        base_frames = valid_login_response_frames()
        chunk_frames = [
            compressed_chunk(
                primary if coordinates == (primary[0] // 16, primary[2] // 16)
                else (coordinates[0] * 16, 65, coordinates[1] * 16),
                519 if coordinates == (primary[0] // 16, primary[2] // 16) else 0,
            )
            for coordinates in phase1.expected_chunks_around(spawn)
        ]
        frames = base_frames[:3] + chunk_frames + [
            base_frames[-2],
            base_frames[-1],
            block_update(off_ray_decoy, 519),
            block_update(secondary, 519),
            block_update(primary, 519),
        ]
        fake_socket = mock.Mock()
        fake_socket.__enter__ = mock.Mock(return_value=fake_socket)
        fake_socket.__exit__ = mock.Mock(return_value=False)
        fake_socket.incoming = bytearray(b"".join(frames))
        fake_socket.sent = []

        def recv(count):
            data = bytes(fake_socket.incoming[:count])
            del fake_socket.incoming[:count]
            return data

        fake_socket.recv.side_effect = recv
        fake_socket.settimeout = mock.Mock()
        fake_socket.sendall.side_effect = lambda data: fake_socket.sent.append(data)
        actions = []

        def capture_action(
            _sock,
            position,
            _spawn_position,
            expected_initial_state_id,
            _timeout,
            _compression_enabled,
            _compression_threshold,
            _max_response_packet_count,
            initial_block_updates,
            **_kwargs,
        ):
            actions.append(
                {
                    "position": position,
                    "initialStateId": expected_initial_state_id,
                    "initialBlockUpdates": initial_block_updates,
                }
            )
            return {
                "position": list(position),
                "initialStateId": expected_initial_state_id,
                "finalStateId": 0,
                "inventoryUpdates": [],
                "additionalBlockUpdates": [],
            }

        output = io.StringIO()
        with (
            mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket),
            mock.patch.object(phase1, "perform_m3_player_block_break", side_effect=capture_action),
            redirect_stdout(output),
        ):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                require_fixed_spawn=False,
                break_block_position="auto",
                break_block_state_id="auto",
                break_second_block=True,
            )

        self.assertEqual(
            [
                {"position": primary, "initialStateId": 519},
                {"position": secondary, "initialStateId": 519},
            ],
            [
                {"position": action["position"], "initialStateId": action["initialStateId"]}
                for action in actions
            ],
        )
        self.assertEqual([primary, secondary], [tuple(action["position"]) for action in result["playerActions"]])
        self.assertEqual([primary, secondary], [tuple(action["position"]) for action in actions])
        self.assertTrue(actions[0]["initialBlockUpdates"])
        self.assertTrue(
            all(update["stateId"] == 519 for update in actions[0]["initialBlockUpdates"])
        )
        self.assertEqual(
            [0, 519],
            [update["stateId"] for update in actions[1]["initialBlockUpdates"]],
        )
        self.assertIn(
            "M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE "
            "position=(0, 65, 3) state_id=519 ray_entry_distance=2.500000 ",
            output.getvalue(),
        )

    def test_dimension_travel_discards_old_dimension_targets_before_sequential_action(self):
        spawn = (0.5, 64.0, 0.5)
        overworld_target = (0, 65, 2)
        nether_target = (0, 65, 3)
        end_target = (0, 65, 4)
        end_second_target = (0, 65, 5)

        def protocol_string(value):
            encoded = value.encode("utf-8")
            return phase1.encode_varint(len(encoded)) + encoded

        def compressed_packet(packet_id, payload=b""):
            body = phase1.encode_varint(packet_id) + payload
            return phase1.packet(phase1.encode_varint(len(body)) + zlib.compress(body))

        def respawn(dimension):
            return compressed_packet(
                phase1.PLAYER_RESPAWN_S2C_PACKET_ID,
                protocol_string(dimension) + protocol_string(dimension) + b"\x00" * 15,
            )

        def player_position(teleport_id):
            payload = (
                struct.pack(">dddffB", *spawn, 0.0, 0.0, 0)
                + phase1.encode_varint(teleport_id)
            )
            return compressed_packet(60, payload)

        def block_update(position, state_id):
            return compressed_packet(
                phase1.BLOCK_UPDATE_PACKET_ID,
                phase1.encoded_block_position(position) + phase1.encode_varint(state_id),
            )

        def compressed_end_chunk(position, state_id):
            chunk_body = test_chunk_packet(
                position,
                state_id,
                "indirect",
                dimension="minecraft:the_end",
            )
            return phase1.packet(
                phase1.encode_varint(len(chunk_body)) + zlib.compress(chunk_body)
            )

        base_frames = valid_login_response_frames()
        end_chunk_coordinates = phase1.expected_chunks_around(spawn)
        end_target_chunk = (end_target[0] // 16, end_target[2] // 16)
        end_chunks = [
            compressed_end_chunk(
                end_target if coordinates == end_target_chunk else (coordinates[0] * 16, 65, coordinates[1] * 16),
                519 if coordinates == end_target_chunk else 0,
            )
            for coordinates in end_chunk_coordinates
        ]
        frames = base_frames[:3] + [
            player_position(1),
            block_update(overworld_target, 519),
            block_update((0, 65, 3), 519),
            respawn("minecraft:the_nether"),
            player_position(2),
            block_update(nether_target, 519),
            block_update((0, 65, 4), 519),
            respawn("minecraft:the_end"),
            player_position(3),
            *end_chunks,
            block_update(end_target, 519),
            block_update(end_second_target, 519),
            base_frames[-1],
        ]
        fake_socket = mock.Mock()
        fake_socket.__enter__ = mock.Mock(return_value=fake_socket)
        fake_socket.__exit__ = mock.Mock(return_value=False)
        fake_socket.incoming = bytearray(b"".join(frames))
        fake_socket.sent = []

        def recv(count):
            data = bytes(fake_socket.incoming[:count])
            del fake_socket.incoming[:count]
            return data

        fake_socket.recv.side_effect = recv
        fake_socket.settimeout = mock.Mock()
        fake_socket.sendall.side_effect = lambda data: fake_socket.sent.append(data)
        actions = []

        def capture_action(
            _sock,
            position,
            _spawn_position,
            expected_initial_state_id,
            _timeout,
            _compression_enabled,
            _compression_threshold,
            _max_response_packet_count,
            initial_block_updates,
            **_kwargs,
        ):
            actions.append(
                {
                    "position": position,
                    "initialStateId": expected_initial_state_id,
                    "initialBlockUpdates": initial_block_updates,
                }
            )
            return {
                "position": list(position),
                "initialStateId": expected_initial_state_id,
                "finalStateId": 0,
                "packetsObserved": 3,
                "additionalBlockUpdates": [
                    {
                        "position": list(end_second_target),
                        "updates": [
                            {
                                "packetId": phase1.BLOCK_UPDATE_PACKET_ID,
                                "position": end_second_target,
                                "stateId": 519,
                            }
                        ],
                    }
                ],
            }

        output = io.StringIO()
        with (
            mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket),
            mock.patch.object(phase1, "perform_m3_player_block_break", side_effect=capture_action),
            redirect_stdout(output),
        ):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                require_fixed_spawn=False,
                expected_respawn_dimensions=["minecraft:the_nether", "minecraft:the_end"],
                player_action_dimension="minecraft:the_end",
                break_block_position="auto",
                break_block_state_id="auto",
                break_second_block=True,
            )

        self.assertEqual(
            ["minecraft:the_nether", "minecraft:the_end"],
            result["respawnDimensions"],
        )
        self.assertEqual([end_target, end_second_target], [action["position"] for action in actions])
        self.assertEqual([519, 519], [action["initialStateId"] for action in actions])
        self.assertEqual(
            1,
            output.getvalue().count("M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE "),
            "stale Overworld and Nether targets must never be selected for the End action",
        )

    def test_single_auto_break_uses_nearest_non_air_server_update_on_view_ray(self):
        spawn = (0.5, 64.0, 0.5)
        target = (0, 65, 3)
        farther_target = (0, 65, 4)

        def compressed_packet(packet_id, payload=b""):
            body = phase1.encode_varint(packet_id) + payload
            return phase1.packet(phase1.encode_varint(len(body)) + zlib.compress(body))

        def block_update(position, state_id):
            return compressed_packet(
                phase1.BLOCK_UPDATE_PACKET_ID,
                phase1.encoded_block_position(position) + phase1.encode_varint(state_id),
            )

        def compressed_chunk(position, state_id):
            chunk_body = test_chunk_packet(position, state_id, "indirect")
            return phase1.packet(
                phase1.encode_varint(len(chunk_body)) + zlib.compress(chunk_body)
            )

        base_frames = valid_login_response_frames()
        chunk_frames = [
            compressed_chunk(
                target if coordinates == (target[0] // 16, target[2] // 16)
                else (coordinates[0] * 16, 65, coordinates[1] * 16),
                519 if coordinates == (target[0] // 16, target[2] // 16) else 0,
            )
            for coordinates in phase1.expected_chunks_around(spawn)
        ]
        fake_socket = mock.Mock()
        fake_socket.__enter__ = mock.Mock(return_value=fake_socket)
        fake_socket.__exit__ = mock.Mock(return_value=False)
        fake_socket.incoming = bytearray(
            b"".join(
                base_frames[:3]
                + chunk_frames
                + [
                    base_frames[-2],
                    base_frames[-1],
                    block_update(farther_target, 519),
                    block_update(target, 519),
                ]
            )
        )
        fake_socket.sent = []

        def recv(count):
            data = bytes(fake_socket.incoming[:count])
            del fake_socket.incoming[:count]
            return data

        fake_socket.recv.side_effect = recv
        fake_socket.settimeout = mock.Mock()
        fake_socket.sendall.side_effect = lambda data: fake_socket.sent.append(data)
        actions = []

        def capture_action(
            _sock,
            position,
            _spawn_position,
            expected_initial_state_id,
            _timeout,
            _compression_enabled,
            _compression_threshold,
            _max_response_packet_count,
            initial_block_updates,
            **_kwargs,
        ):
            actions.append(
                {
                    "position": position,
                    "initialStateId": expected_initial_state_id,
                    "initialBlockUpdates": initial_block_updates,
                }
            )
            return {
                "position": list(position),
                "initialStateId": expected_initial_state_id,
                "finalStateId": 0,
                "inventoryUpdates": [],
                "additionalBlockUpdates": [],
            }

        output = io.StringIO()
        with (
            mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket),
            mock.patch.object(phase1, "perform_m3_player_block_break", side_effect=capture_action),
            redirect_stdout(output),
        ):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                require_fixed_spawn=False,
                break_block_position="auto",
                break_block_state_id="auto",
            )

        self.assertEqual([target], [action["position"] for action in actions])
        self.assertEqual(519, actions[0]["initialStateId"])
        self.assertEqual([target], [tuple(action["position"]) for action in result["playerActions"]])
        self.assertIn(
            "M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE "
            "position=(0, 65, 3) state_id=519 ray_entry_distance=2.500000 ",
            output.getvalue(),
        )

    def test_automatic_block_update_target_tracks_the_latest_server_position_and_rotation(self):
        def compressed_packet(packet_id, payload=b""):
            body = phase1.encode_varint(packet_id) + payload
            return phase1.packet(phase1.encode_varint(len(body)) + zlib.compress(body))

        def position_packet(position, yaw, teleport_id):
            payload = struct.pack(">dddffB", *position, yaw, 0.0, 0)
            return compressed_packet(60, payload + phase1.encode_varint(teleport_id))

        def block_update(position, state_id):
            return compressed_packet(
                phase1.BLOCK_UPDATE_PACKET_ID,
                phase1.encoded_block_position(position) + phase1.encode_varint(state_id),
            )

        first_position = (0.5, 64.0, 0.5)
        first_target = phase1.player_action_target_from_view(first_position, (0.0, 0.0))
        latest_target = phase1.player_action_target_from_view(first_position, (90.0, 0.0))
        frames = valid_login_response_frames()
        frames = frames[:-2] + [
            position_packet(first_position, 0.0, 1),
            block_update(first_target, 95),
            position_packet(first_position, 90.0, 2),
            block_update(latest_target, 95),
            frames[-1],
        ]
        output = io.StringIO()
        fake_socket = mock.Mock()
        fake_socket.__enter__ = mock.Mock(return_value=fake_socket)
        fake_socket.__exit__ = mock.Mock(return_value=False)
        fake_socket.incoming = bytearray(b"".join(frames))
        fake_socket.sent = []

        def recv(count):
            data = bytes(fake_socket.incoming[:count])
            del fake_socket.incoming[:count]
            return data

        fake_socket.recv.side_effect = recv
        fake_socket.settimeout = mock.Mock()
        fake_socket.sendall.side_effect = lambda data: fake_socket.sent.append(data)

        with (
            mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket),
            redirect_stdout(output),
        ):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                require_fixed_spawn=False,
                expect_block_update="auto",
            )

        self.assertEqual(tuple(latest_target), tuple(result["expectedBlockUpdate"]))
        self.assertEqual(
            [{"packetId": 10, "position": tuple(latest_target), "stateId": 95}],
            result["blockUpdates"],
        )
        self.assertIn(f"BLOCK_UPDATE_RECEIVED position={latest_target} packet_id=10 state_id=95", output.getvalue())

    def test_inventory_decoder_requires_exact_persisted_item_and_player_screen_slot(self):
        item_id = 731
        body = inventory_contents_body(item_id, 3)

        self.assertEqual(
            {
                "packetId": 19,
                "windowId": 0,
                "revision": 7,
                "slotCount": 46,
                "screenSlot": 36,
                "itemId": item_id,
                "itemCount": 3,
            },
            phase1.decode_inventory_contents(body, 19, item_id, 3),
        )
        self.assertIsNone(phase1.decode_inventory_contents(inventory_contents_body(), 19, item_id, 3))

        for wrong in (
            inventory_contents_body(item_id + 1, 3),
            inventory_contents_body(item_id, 2),
            inventory_contents_body(item_id, 3, slot=35),
        ):
            with self.subTest(packet=wrong), self.assertRaisesRegex(ValueError, "did not contain exactly"):
                phase1.decode_inventory_contents(wrong, 19, item_id, 3)
        with self.assertRaisesRegex(ValueError, "window ID"):
            phase1.decode_inventory_contents(inventory_contents_body(item_id, 3, window_id=1), 19, item_id, 3)
        with self.assertRaisesRegex(ValueError, "slot count"):
            phase1.decode_inventory_contents(inventory_contents_body(item_id, 3, slot_count=45), 19, item_id, 3)
        with self.assertRaisesRegex(ValueError, "trailing bytes"):
            phase1.decode_inventory_contents(body + b"\x00", 19, item_id, 3)
        with self.assertRaisesRegex(ValueError, "presence flag"):
            malformed = bytearray(inventory_contents_body())
            malformed[4] = 2
            phase1.decode_inventory_contents(malformed, 19, item_id, 3)

    def test_inventory_decoder_can_require_every_player_slot_to_be_empty(self):
        self.assertEqual(
            {
                "packetId": 19,
                "windowId": 0,
                "revision": 7,
                "slotCount": 46,
                "screenSlot": None,
                "itemId": None,
                "itemCount": 0,
                "allEmpty": True,
            },
            phase1.decode_inventory_contents(inventory_contents_body(), 19, expect_empty=True),
        )
        with self.assertRaisesRegex(ValueError, "was not empty"):
            phase1.decode_inventory_contents(inventory_contents_body(731, 1), 19, expect_empty=True)

    def test_inventory_decoder_records_empty_and_populated_full_syncs(self):
        self.assertEqual(
            {
                "packetId": 19,
                "windowId": 0,
                "revision": 7,
                "slotCount": 46,
                "screenSlot": None,
                "itemId": None,
                "itemCount": 0,
                "allEmpty": True,
            },
            phase1.decode_inventory_contents(inventory_contents_body(), 19, 731, 1, record_empty=True),
        )
        self.assertEqual(
            {
                "packetId": 19,
                "windowId": 0,
                "revision": 7,
                "slotCount": 46,
                "screenSlot": 36,
                "itemId": 731,
                "itemCount": 1,
            },
            phase1.decode_inventory_contents(
                inventory_contents_body(731, 1),
                19,
                731,
                1,
                record_empty=True,
            ),
        )
        with self.assertRaisesRegex(ValueError, "cannot also record"):
            phase1.decode_inventory_contents(
                inventory_contents_body(),
                19,
                expect_empty=True,
                record_empty=True,
            )

    def test_player_action_payload_uses_protocol_763_field_order(self):
        position = (-12, 71, 34)

        self.assertEqual(
            phase1.encode_varint(2)
            + phase1.encoded_block_position(position)
            + b"\x01"
            + phase1.encode_varint(127),
            phase1.player_action_payload(2, position, 1, 127),
        )

    def test_player_action_payload_rejects_invalid_action_face_and_sequence(self):
        for action, direction, sequence in ((3, 1, 1), (0, 6, 1), (0, 1, 0), (0, 1, 1 << 31)):
            with self.subTest(action=action, direction=direction, sequence=sequence), self.assertRaises(ValueError):
                phase1.player_action_payload(action, (0, 64, 2), direction, sequence)

    def test_player_interact_block_payload_matches_pinned_protocol_763_layout(self):
        position = (-12, 71, 34)

        self.assertEqual(
            phase1.encode_varint(0)
            + phase1.encoded_block_position(position)
            + phase1.encode_varint(1)
            + struct.pack(">fff", 0.5, 1.0, 0.5)
            + b"\x00"
            + phase1.encode_varint(127),
            phase1.player_interact_block_payload(position, "up", 127),
        )
        self.assertEqual(
            49,
            phase1.PLAYER_INTERACT_BLOCK_PACKET_ID,
        )

    def test_player_interact_block_payload_rejects_invalid_position_face_and_sequence(self):
        for position, face, sequence in (
            ((0, 64), "up", 1),
            ((0, 64, 2), "invalid", 1),
            ((0, 64, 2), "up", 0),
            ((0, 64, 2), "up", 1 << 31),
            ((0, 64, True), "up", 1),
        ):
            with self.subTest(position=position, face=face, sequence=sequence), self.assertRaises(ValueError):
                phase1.player_interact_block_payload(position, face, sequence)

    def test_placement_slot_update_accepts_only_the_empty_selected_hotbar_slot(self):
        empty = (
            phase1.encode_varint(17)
            + b"\x00"
            + phase1.encode_varint(9)
            + b"\x00\x24"
            + b"\x00"
        )
        self.assertEqual(
            {
                "packetId": 17,
                "syncId": 0,
                "revision": 9,
                "screenSlot": 36,
                "allEmpty": True,
            },
            phase1.decode_empty_player_slot_update(empty, 17),
        )
        wrong_slot = (
            phase1.encode_varint(17)
            + b"\x00"
            + phase1.encode_varint(9)
            + b"\x00\x23"
            + b"\x00"
        )
        self.assertIsNone(phase1.decode_empty_player_slot_update(wrong_slot, 17))
        wrong_packet = phase1.encode_varint(18) + empty[1:]
        self.assertIsNone(phase1.decode_empty_player_slot_update(wrong_packet, 17))
        nonempty = empty[:-1] + b"\x01" + phase1.encode_varint(1) + b"\x01\x00"
        with self.assertRaisesRegex(ValueError, "did not consume exactly one Stone"):
            phase1.decode_empty_player_slot_update(nonempty, 17)

    def test_stone_placement_crash_profile_requires_disconnect_before_any_action_receipt(self):
        client = mock.Mock()
        with mock.patch.object(phase1, "read_play_packet", side_effect=EOFError("server halted")):
            output = io.StringIO()
            with redirect_stdout(output):
                result = phase1.perform_m3_player_block_placement(
                    client,
                    (0, 63, 0),
                    (0.5, 64.0, 0.5),
                    [{"position": (0, 63, 0), "stateId": 20}],
                    [{"itemId": 5, "itemCount": 1}],
                    expected_stone_item_id=5,
                    expected_inventory_packet_id=19,
                    expected_slot_update_packet_id=17,
                    expected_stone_state_id=30,
                    timeout=0.1,
                    compression_enabled=False,
                    compression_threshold=None,
                    max_response_packet_count=10,
                    await_disconnect_after_crash=True,
                )
        self.assertTrue(result["crashDisconnectObserved"])
        self.assertEqual([], result["acknowledgedSequences"])
        self.assertEqual([], result["blockUpdates"])
        self.assertEqual([], result["inventoryUpdates"])
        self.assertIn("M3_CLIENT_PLACEMENT_CRASH_DISCONNECT observed=true", output.getvalue())

    def test_stone_placement_crash_profile_rejects_an_action_ack_before_disconnect(self):
        client = mock.Mock()
        ack_body = phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID)
        with mock.patch.object(
            phase1,
            "read_play_packet",
            return_value=(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID, ack_body, None, 0),
        ):
            with self.assertRaisesRegex(ValueError, "durability-gated action or inventory packet"):
                phase1.perform_m3_player_block_placement(
                    client,
                    (0, 63, 0),
                    (0.5, 64.0, 0.5),
                    [{"position": (0, 63, 0), "stateId": 20}],
                    [{"itemId": 5, "itemCount": 1}],
                    expected_stone_item_id=5,
                    expected_inventory_packet_id=19,
                    expected_slot_update_packet_id=17,
                    expected_stone_state_id=30,
                    timeout=0.1,
                    compression_enabled=False,
                    compression_threshold=None,
                    max_response_packet_count=10,
                    await_disconnect_after_crash=True,
                )

    def test_stone_placement_crash_profile_rejects_a_live_server_without_disconnect(self):
        client = mock.Mock()
        with mock.patch.object(phase1, "read_play_packet", side_effect=phase1.socket.timeout):
            with self.assertRaisesRegex(TimeoutError, "did not observe the forced Java process disconnect"):
                phase1.perform_m3_player_block_placement(
                    client,
                    (0, 63, 0),
                    (0.5, 64.0, 0.5),
                    [{"position": (0, 63, 0), "stateId": 20}],
                    [{"itemId": 5, "itemCount": 1}],
                    expected_stone_item_id=5,
                    expected_inventory_packet_id=19,
                    expected_slot_update_packet_id=17,
                    expected_stone_state_id=30,
                    timeout=0.1,
                    compression_enabled=False,
                    compression_threshold=None,
                    max_response_packet_count=10,
                    await_disconnect_after_crash=True,
                )

    def test_selected_hotbar_slot_payload_matches_protocol_763_short(self):
        self.assertEqual(40, phase1.UPDATE_SELECTED_SLOT_PACKET_ID)
        self.assertEqual(b"\x00\x01", phase1.selected_hotbar_slot_payload(1))
        for slot in (-1, 9, True):
            with self.subTest(slot=slot), self.assertRaises(ValueError):
                phase1.selected_hotbar_slot_payload(slot)

    def test_player_action_target_uses_the_server_authoritative_position_and_rotation(self):
        self.assertEqual(
            (-3, 155, 7),
            phase1.player_action_target_from_view((-2.5, 154.0, 6.5), (0.0, 0.0)),
        )
        with self.assertRaisesRegex(ValueError, "non-finite"):
            phase1.player_action_target_from_view((-2.5, 154.0, 6.5), (float("nan"), 0.0))

    def test_player_action_target_can_select_the_next_block_on_the_same_view_ray(self):
        self.assertEqual(
            (0, 65, 2),
            phase1.player_action_target_from_view((0.5, 64.0, 0.5), (0.0, 0.0), distance=1.7),
        )
        with self.assertRaisesRegex(ValueError, "distance"):
            phase1.player_action_target_from_view((0.5, 64.0, 0.5), (0.0, 0.0), distance=0.0)

    def test_player_block_break_requires_start_stop_acks_and_air_update(self):
        position = (0, 65, 2)
        response_frames = b"".join(
            phase1.packet(body)
            for body in (
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(2),
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(3),
                phase1.encode_varint(phase1.BLOCK_UPDATE_PACKET_ID)
                + phase1.encoded_block_position(position)
                + phase1.encode_varint(0),
            )
        )

        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(response_frames)
                self.sent = []

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        sock = ScriptedSocket()
        with mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0), mock.patch.object(
            phase1.time, "monotonic", side_effect=[0.0] + [0.8] * 20
        ):
            result = phase1.perform_m3_player_block_break(
                sock,
                position,
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                select_hotbar_slot=1,
            )

        self.assertEqual([2, 3], result["acknowledgedSequences"])
        self.assertTrue(result["unpairedAbortSent"])
        self.assertEqual(2, result["startSequence"])
        self.assertEqual(3, result["stopSequence"])
        self.assertTrue(result["glassUpdateObserved"])
        self.assertEqual(95, result["expectedInitialStateId"])
        self.assertEqual([0], [update["stateId"] for update in result["postStopBlockUpdates"]])
        self.assertEqual(0, result["finalStateId"])
        self.assertEqual(3, result["packetsObserved"])
        self.assertEqual(4, len(sock.sent))
        slot_frame = sock.sent[0]
        slot_frame_length, slot_body_offset = phase1.decode_varint(slot_frame)
        self.assertEqual(len(slot_frame) - slot_body_offset, slot_frame_length)
        slot_packet_id, slot_payload_offset = phase1.decode_varint(slot_frame, slot_body_offset)
        self.assertEqual(phase1.UPDATE_SELECTED_SLOT_PACKET_ID, slot_packet_id)
        self.assertEqual(b"\x00\x01", slot_frame[slot_payload_offset:])
        sent_actions = []
        for frame in sock.sent[1:]:
            frame_length, body_offset = phase1.decode_varint(frame)
            self.assertEqual(len(frame) - body_offset, frame_length)
            packet_id, payload_offset = phase1.decode_varint(frame, body_offset)
            self.assertEqual(phase1.PLAYER_ACTION_PACKET_ID, packet_id)
            action, _ = phase1.decode_varint(frame, payload_offset)
            sent_actions.append(action)
        self.assertEqual([1, 0, 2], sent_actions)

    def test_acknowledged_abort_handoff_sends_a_matched_pair_before_the_committed_break(self):
        position = (0, 65, 2)
        action_responses = b"".join(
            phase1.packet(
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID)
                + phase1.encode_varint(sequence)
            )
            for sequence in (2, 3, 4, 5)
        )
        air_update = phase1.packet(
            phase1.encode_varint(phase1.BLOCK_UPDATE_PACKET_ID)
            + phase1.encoded_block_position(position)
            + phase1.encode_varint(0)
        )

        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(action_responses + air_update)
                self.sent = []

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        sock = ScriptedSocket()
        output = io.StringIO()
        with (
            mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0),
            mock.patch.object(phase1.time, "monotonic", side_effect=[0.0] + [0.8] * 20),
            redirect_stdout(output),
        ):
            result = phase1.perform_m3_player_block_break(
                sock,
                position,
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                acknowledged_abort_handoff=True,
            )

        self.assertTrue(result["acknowledgedAbortHandoff"])
        self.assertEqual(2, result["canceledStartSequence"])
        self.assertEqual(3, result["canceledAbortSequence"])
        self.assertEqual(4, result["startSequence"])
        self.assertEqual(5, result["stopSequence"])
        self.assertEqual([2, 3, 4, 5], result["acknowledgedSequences"])
        self.assertEqual(0, result["finalStateId"])
        self.assertIn("acknowledged_abort_handoff=True", output.getvalue())

        sent_actions = []
        for frame in sock.sent:
            frame_length, body_offset = phase1.decode_varint(frame)
            self.assertEqual(len(frame) - body_offset, frame_length)
            packet_id, payload_offset = phase1.decode_varint(frame, body_offset)
            self.assertEqual(phase1.PLAYER_ACTION_PACKET_ID, packet_id)
            action, payload_offset = phase1.decode_varint(frame, payload_offset)
            payload_offset += 8  # packed BlockPos
            _, payload_offset = phase1.decode_varint(frame, payload_offset)
            sequence, end = phase1.decode_varint(frame, payload_offset)
            self.assertEqual(len(frame), end)
            sent_actions.append((action, sequence))
        self.assertEqual([(1, 1), (0, 2), (1, 3), (0, 4), (2, 5)], sent_actions)

    def test_duplicate_player_action_start_is_rejected_before_target_mutation(self):
        position = (0, 65, 2)

        class ScriptedSocket:
            def __init__(self, incoming=b""):
                self.incoming = bytearray(incoming)
                self.sent = []

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        first_ack = phase1.packet(
            phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID)
            + phase1.encode_varint(1)
        )
        sock = ScriptedSocket(first_ack)
        output = io.StringIO()
        with redirect_stdout(output):
            result = phase1.perform_m3_player_block_break(
                sock,
                position,
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                reject_duplicate_start=True,
            )

        self.assertTrue(result["duplicateStartRejected"])
        self.assertTrue(result["serverClosed"])
        self.assertTrue(result["targetUnchanged"])
        self.assertEqual([1], result["acknowledgedSequences"])
        self.assertEqual(2, result["duplicateStartSequence"])
        self.assertIn("coalesced_write=true", output.getvalue())
        self.assertEqual(1, len(sock.sent))
        first_frame = phase1.encode_play_packet(
            phase1.PLAYER_ACTION_PACKET_ID,
            phase1.player_action_payload(0, position, 1, 1),
            False,
            None,
        )
        duplicate_frame = phase1.encode_play_packet(
            phase1.PLAYER_ACTION_PACKET_ID,
            phase1.player_action_payload(0, position, 1, 2),
            False,
            None,
        )
        self.assertEqual(first_frame + duplicate_frame, sock.sent[0])

    def test_duplicate_player_action_start_rejects_duplicate_ack_and_target_mutation(self):
        position = (0, 65, 2)

        class ScriptedSocket:
            def __init__(self, incoming):
                self.incoming = bytearray(incoming)

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, _data):
                pass

            def settimeout(self, _timeout):
                pass

        def run(incoming):
            return phase1.perform_m3_player_block_break(
                ScriptedSocket(incoming),
                position,
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                reject_duplicate_start=True,
            )

        duplicate_ack = phase1.packet(
            phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID)
            + phase1.encode_varint(2)
        )
        air_update = phase1.packet(
            phase1.encode_varint(phase1.BLOCK_UPDATE_PACKET_ID)
            + phase1.encoded_block_position(position)
            + phase1.encode_varint(0)
        )
        with self.assertRaisesRegex(ValueError, "acknowledged the duplicate"):
            run(duplicate_ack)
        with self.assertRaisesRegex(ValueError, "changed the prepared"):
            run(air_update)

    def test_duplicate_player_action_start_requires_one_isolated_break(self):
        with self.assertRaisesRegex(ValueError, "requires one block-break target"):
            phase1.verify_login_and_chunks(
                "127.0.0.1", 25565, 5, reject_duplicate_start=True
            )
        with self.assertRaisesRegex(ValueError, "cannot be combined"):
            phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                break_block_position=(0, 65, 2),
                break_block_state_id=95,
                reject_duplicate_start=True,
                break_second_block=True,
            )

    def test_fallback_crash_disconnect_requires_only_the_second_same_cell_action(self):
        with self.assertRaisesRegex(ValueError, "requires the same-cell Java fallback break"):
            phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                allow_fallback_second_action_abrupt_disconnect=True,
            )
        with self.assertRaisesRegex(ValueError, "requires the same-cell Java fallback break"):
            phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                break_block_position=(0, 65, 2),
                break_block_state_id=95,
                allow_fallback_second_action_abrupt_disconnect=True,
            )
        with self.assertRaisesRegex(ValueError, "isolated to the second same-cell action"):
            phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                break_block_position=(0, 65, 2),
                break_block_state_id=95,
                break_second_same_block=True,
                allow_fallback_second_action_abrupt_disconnect=True,
                allow_abrupt_disconnect=True,
            )

    def test_player_block_break_can_close_the_client_after_stop_without_waiting_for_server_io(self):
        position = (0, 65, 2)

        class ScriptedSocket:
            def __init__(self):
                self.sent = []
                self.closed = False

            def sendall(self, frame):
                self.sent.append(frame)

            def close(self):
                self.closed = True

        sock = ScriptedSocket()
        output = io.StringIO()
        with mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0), mock.patch.object(
            phase1.time, "monotonic", side_effect=[0.0, 0.1, 0.1, 0.1, 0.4]
        ), redirect_stdout(output):
            result = phase1.perform_m3_player_block_break(
                sock,
                position,
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                disconnect_after_stop_ms=250,
            )

        self.assertTrue(sock.closed)
        self.assertTrue(result["clientInitiatedDisconnect"])
        self.assertEqual([2, 3], [result["startSequence"], result["stopSequence"]])
        self.assertEqual(3, len(sock.sent))
        self.assertIn(
            "M3_PLAYER_BLOCK_BREAK_CLIENT_DISCONNECT_AFTER_STOP position=(0, 65, 2) "
            "initial_state_id=95 unpaired_abort_sent=True start_sent=True stop_sent=True "
            "start_ack=False stop_ack=False wait_after_stop_ms=250 packets=0",
            output.getvalue(),
        )

    def test_client_disconnect_after_stop_is_limited_to_one_block_break_profile(self):
        with self.assertRaisesRegex(ValueError, "requires one isolated block-break profile"):
            phase1.verify_login_and_chunks(
                "127.0.0.1", 25565, 5, disconnect_after_stop_ms=250
            )
        with self.assertRaisesRegex(ValueError, "requires one isolated block-break profile"):
            phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                break_block_position=(0, 65, 2),
                break_block_state_id=95,
                disconnect_after_stop_ms=250,
                allow_abrupt_disconnect=True,
            )

    def test_player_block_break_accepts_the_exact_inventory_packet_after_stop(self):
        position = (0, 65, 2)
        response_frames = b"".join(
            phase1.packet(body)
            for body in (
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(2),
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(3),
                phase1.encode_varint(phase1.BLOCK_UPDATE_PACKET_ID)
                + phase1.encoded_block_position(position)
                + phase1.encode_varint(0),
                inventory_contents_body(731, 1),
            )
        )

        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(response_frames)

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, _data):
                pass

            def settimeout(self, _timeout):
                pass

        with mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0), mock.patch.object(
            phase1.time, "monotonic", side_effect=[0.0] + [0.8] * 30
        ):
            result = phase1.perform_m3_player_block_break(
                ScriptedSocket(),
                position,
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                expected_inventory_packet_id=19,
                expected_inventory_item_id=731,
                expected_inventory_item_count=1,
            )

        self.assertEqual(
            [{
                "packetId": 19,
                "windowId": 0,
                "revision": 7,
                "slotCount": 46,
                "screenSlot": 36,
                "itemId": 731,
                "itemCount": 1,
            }],
            result["inventoryUpdates"],
        )

    def test_after_action_inventory_expectation_requires_a_block_break(self):
        with self.assertRaisesRegex(ValueError, "requires both an exact inventory packet and an M3 block break"):
            phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                expect_inventory_packet_id=19,
                expect_inventory_item_id=731,
                expect_inventory_item_count=1,
                expect_inventory_after_m3_break=True,
            )

    def test_sequential_player_block_break_uses_a_distinct_protocol_sequence_range(self):
        position = (0, 65, 2)
        response_frames = b"".join(
            phase1.packet(body)
            for body in (
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(5),
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(6),
                phase1.encode_varint(phase1.BLOCK_UPDATE_PACKET_ID)
                + phase1.encoded_block_position(position)
                + phase1.encode_varint(0),
            )
        )

        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(response_frames)
                self.sent = []

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        sock = ScriptedSocket()
        with mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0), mock.patch.object(
            phase1.time, "monotonic", side_effect=[0.0] + [0.8] * 20
        ):
            result = phase1.perform_m3_player_block_break(
                sock,
                position,
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                action_sequence_start=4,
            )

        self.assertEqual([5, 6], result["acknowledgedSequences"])
        self.assertEqual(5, result["startSequence"])
        self.assertEqual(6, result["stopSequence"])

        sent_sequences = []
        for frame in sock.sent:
            frame_length, body_offset = phase1.decode_varint(frame)
            self.assertEqual(len(frame) - body_offset, frame_length)
            packet_id, payload_offset = phase1.decode_varint(frame, body_offset)
            self.assertEqual(phase1.PLAYER_ACTION_PACKET_ID, packet_id)
            _, payload_offset = phase1.decode_varint(frame, payload_offset)
            payload_offset += 8 + 1
            sequence, end = phase1.decode_varint(frame, payload_offset)
            self.assertEqual(len(frame), end)
            sent_sequences.append(sequence)
        self.assertEqual([4, 5, 6], sent_sequences)

    def test_sequential_player_action_barrier_holds_first_break_until_release(self):
        position = (0, 65, 2)
        second_position = (1, 65, 2)
        response_frames = b"".join(
            phase1.packet(body)
            for body in (
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(2),
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(3),
                phase1.encode_varint(phase1.BLOCK_UPDATE_PACKET_ID)
                + phase1.encoded_block_position(second_position)
                + phase1.encode_varint(519),
                phase1.encode_varint(phase1.BLOCK_UPDATE_PACKET_ID)
                + phase1.encoded_block_position(position)
                + phase1.encode_varint(0),
            )
        )

        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(response_frames)
                self.sent = []

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        with tempfile.TemporaryDirectory() as directory:
            ready_path = Path(directory) / "target-ready"
            release_path = Path(directory) / "start-release"
            sock = ScriptedSocket()

            def release_after_baseline(_sock, path, *_args):
                self.assertTrue(ready_path.is_file())
                self.assertEqual([], sock.sent, "the first START must wait behind the durable baseline gate")
                path.write_text("release\n", encoding="ascii")
                return {"keepAliveResponses": 0, "packetsObserved": 0}

            with (
                mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0),
                mock.patch.object(phase1, "wait_for_player_action_release", side_effect=release_after_baseline),
                mock.patch.object(phase1.time, "monotonic", side_effect=[0.0] + [0.8] * 20),
            ):
                result = phase1.perform_m3_player_block_break(
                    sock,
                    position,
                    spawn_position=(0.5, 64.0, 0.5),
                    expected_initial_state_id=95,
                    timeout=5,
                    compression_enabled=False,
                    compression_threshold=None,
                    max_response_packet_count=10,
                    initial_block_updates=[
                        {"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}
                    ],
                    additional_positions=(second_position,),
                    ready_file=ready_path,
                    release_file=release_path,
                    action_sequence_start=1,
                )
            release_contents = release_path.read_text(encoding="ascii")

        self.assertEqual([2, 3], result["acknowledgedSequences"])
        self.assertEqual("release\n", release_contents)
        self.assertEqual(
            [{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "position": second_position, "stateId": 519}],
            result["additionalBlockUpdates"][0]["updates"],
        )

    def test_callback_replan_requires_both_barrier_stages(self):
        with self.assertRaisesRegex(ValueError, "requires the first-action barrier file"):
            phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                break_block_position="auto",
                break_block_state_id="auto",
                break_second_block=True,
                break_second_action_wait_for_replan=True,
                break_second_action_stop_ready_file=Path("start-ready"),
                break_second_action_stop_release_file=Path("stop-release"),
            )
        with self.assertRaisesRegex(ValueError, "requires the second-action START/STOP barrier files"):
            phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                break_block_position="auto",
                break_block_state_id="auto",
                break_second_block=True,
                break_second_action_wait_file=Path("first-action-ready"),
                break_second_action_wait_for_replan=True,
            )

    def test_second_action_start_stop_barrier_waits_for_release_before_sending_stop(self):
        position = (0, 65, 2)
        response_frames = b"".join(
            phase1.packet(body)
            for body in (
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(5),
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(6),
                phase1.encode_varint(phase1.BLOCK_UPDATE_PACKET_ID)
                + phase1.encoded_block_position(position)
                + phase1.encode_varint(0),
            )
        )

        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(response_frames)
                self.sent = []

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        with tempfile.TemporaryDirectory() as directory:
            ready_path = Path(directory) / "start-ready"
            release_path = Path(directory) / "stop-release"
            original_exists = Path.exists

            def release_after_start_is_visible(path):
                if (
                    path == release_path
                    and original_exists(ready_path)
                    and not original_exists(release_path)
                ):
                    release_path.write_text("release\n", encoding="ascii")
                return original_exists(path)

            sock = ScriptedSocket()
            output = io.StringIO()
            with mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0), mock.patch.object(
                phase1.Path, "exists", release_after_start_is_visible
            ), redirect_stdout(output):
                result = phase1.perform_m3_player_block_break(
                    sock,
                    position,
                    spawn_position=(0.5, 64.0, 0.5),
                    expected_initial_state_id=95,
                    timeout=5,
                    compression_enabled=False,
                    compression_threshold=None,
                    max_response_packet_count=10,
                    initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                    action_sequence_start=4,
                    stop_ready_file=ready_path,
                    stop_release_file=release_path,
                )
            self.assertTrue(ready_path.is_file())
            self.assertEqual("release\n", release_path.read_text(encoding="ascii"))

        self.assertEqual([5, 6], result["acknowledgedSequences"])
        self.assertEqual(5, result["startSequence"])
        self.assertEqual(6, result["stopSequence"])
        self.assertLess(
            output.getvalue().index("M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_READY "),
            output.getvalue().index("M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_RELEASED "),
        )

    def test_abort_handoff_waits_for_java_consumption_and_acknowledges_exact_sequences(self):
        position = (0, 65, 2)
        response_frames = b"".join(
            phase1.packet(
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID)
                + phase1.encode_varint(sequence)
            )
            for sequence in (2, 3)
        )

        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(response_frames)
                self.sent = []

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            ready_path = root / "target-ready"
            start_release_path = root / "start-release"
            abort_release_path = root / "abort-release"
            abort_consumed_path = root / "abort-consumed"
            original_exists = Path.exists

            def release_after_each_protocol_boundary(path):
                if (
                    path == abort_release_path
                    and original_exists(ready_path)
                    and not original_exists(path)
                ):
                    path.write_text("release\n", encoding="ascii")
                if (
                    path == abort_consumed_path
                    and original_exists(abort_release_path)
                    and not original_exists(path)
                ):
                    path.write_text("consumed\n", encoding="ascii")
                return original_exists(path)

            def release_start_barrier(_sock, release_path, *_args):
                release_path.write_text("release\n", encoding="ascii")
                return {"keepAliveResponses": 0, "packetsObserved": 0}

            sock = ScriptedSocket()
            output = io.StringIO()
            with (
                mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0),
                mock.patch.object(phase1.Path, "exists", release_after_each_protocol_boundary),
                mock.patch.object(phase1, "wait_for_player_action_release", side_effect=release_start_barrier),
                redirect_stdout(output),
            ):
                result = phase1.perform_m3_player_block_break(
                    sock,
                    position,
                    spawn_position=(0.5, 64.0, 0.5),
                    expected_initial_state_id=95,
                    timeout=5,
                    compression_enabled=False,
                    compression_threshold=None,
                    max_response_packet_count=10,
                    initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                    ready_file=ready_path,
                    release_file=start_release_path,
                    abort_release_file=abort_release_path,
                    abort_consumed_file=abort_consumed_path,
                )

        self.assertTrue(result["abortConsumed"])
        self.assertFalse(result["stopSent"])
        self.assertEqual([2, 3], result["acknowledgedSequences"])
        sent_actions = []
        for frame in sock.sent:
            frame_length, body_offset = phase1.decode_varint(frame)
            self.assertEqual(len(frame) - body_offset, frame_length)
            packet_id, payload_offset = phase1.decode_varint(frame, body_offset)
            self.assertEqual(phase1.PLAYER_ACTION_PACKET_ID, packet_id)
            action, offset = phase1.decode_varint(frame, payload_offset)
            sequence, end = phase1.decode_varint(frame, offset + 9)
            self.assertEqual(end, len(frame))
            sent_actions.append((action, sequence))
        self.assertEqual([(1, 1), (0, 2), (1, 3)], sent_actions)
        self.assertIn("M3_PLAYER_BLOCK_BREAK_ABORT_SENT ", output.getvalue())
        self.assertIn("M3_PLAYER_BLOCK_BREAK_ABORT_CONSUMED_AND_PROMOTED ", output.getvalue())

    def test_overlapping_action_probe_withholds_stop_and_requires_unchanged_target_on_close(self):
        position = (0, 65, 2)

        class ScriptedSocket:
            def __init__(self):
                self.sent = []

            def recv(self, _count):
                return b""

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        with tempfile.TemporaryDirectory() as directory:
            ready_path = Path(directory) / "target-ready"
            release_path = Path(directory) / "start-release"
            original_exists = Path.exists

            def release_after_target_is_ready(path):
                if (
                    path == release_path
                    and original_exists(ready_path)
                    and not original_exists(release_path)
                ):
                    release_path.write_text("release\n", encoding="ascii")
                return original_exists(path)

            sock = ScriptedSocket()
            output = io.StringIO()
            with (
                mock.patch.object(phase1.Path, "exists", release_after_target_is_ready),
                mock.patch.object(phase1.select, "select", return_value=([], [], [])),
                redirect_stdout(output),
            ):
                result = phase1.perform_m3_player_block_break(
                    sock,
                    position,
                    spawn_position=(0.5, 64.0, 0.5),
                    expected_initial_state_id=95,
                    timeout=5,
                    compression_enabled=False,
                    compression_threshold=None,
                    max_response_packet_count=10,
                    initial_block_updates=[
                        {"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}
                    ],
                    ready_file=ready_path,
                    release_file=release_path,
                    expect_disconnect_before_stop=True,
                )

        self.assertTrue(result["startSent"])
        self.assertFalse(result["stopSent"])
        self.assertTrue(result["serverClosed"])
        self.assertTrue(result["targetUnchanged"])
        self.assertIn("M3_PLAYER_BLOCK_BREAK_OVERLAP_FAIL_CLOSED_BEFORE_STOP ", output.getvalue())
        self.assertEqual(2, len(sock.sent), "the client sends its unmatched ABORT and one START only")

        sent_actions = []
        for frame in sock.sent:
            frame_length, body_offset = phase1.decode_varint(frame)
            self.assertEqual(len(frame) - body_offset, frame_length)
            packet_id, payload_offset = phase1.decode_varint(frame, body_offset)
            self.assertEqual(phase1.PLAYER_ACTION_PACKET_ID, packet_id)
            action, payload_offset = phase1.decode_varint(frame, payload_offset)
            payload_offset += 8
            _, payload_offset = phase1.decode_varint(frame, payload_offset)
            sequence, end = phase1.decode_varint(frame, payload_offset)
            self.assertEqual(len(frame), end)
            sent_actions.append((action, sequence))
        self.assertEqual([(1, 1), (0, 2)], sent_actions)

    def test_overlapping_action_start_barrier_answers_keepalive_before_release(self):
        position = (0, 65, 2)
        keepalive_id = b"barrier!"

        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(
                    phase1.encode_play_packet(35, keepalive_id, False, None)
                )
                self.sent = []
                self.read_sizes = iter((1, 2, 1, 3, 2, 1))

            def recv(self, count):
                if not self.incoming:
                    return b""
                size = min(count, next(self.read_sizes, count), len(self.incoming))
                data = bytes(self.incoming[:size])
                del self.incoming[:size]
                return data

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

            def close(self):
                pass

        with tempfile.TemporaryDirectory() as directory:
            ready_path = Path(directory) / "target-ready"
            release_path = Path(directory) / "start-release"
            sock = ScriptedSocket()
            original_exists = Path.exists

            def release_after_keepalive_ack(path):
                if path == release_path and sock.sent and not original_exists(path):
                    release_path.write_text("release\n", encoding="ascii")
                return original_exists(path)

            def socket_readiness(readers, _writers, _exceptional, _timeout):
                return ([sock] if sock.incoming else []), [], []

            output = io.StringIO()
            with mock.patch.object(phase1.Path, "exists", release_after_keepalive_ack), mock.patch.object(
                phase1.select, "select", socket_readiness
            ), redirect_stdout(output):
                result = phase1.perform_m3_player_block_break(
                    sock,
                    position,
                    spawn_position=(0.5, 64.0, 0.5),
                    expected_initial_state_id=95,
                    timeout=5,
                    compression_enabled=False,
                    compression_threshold=None,
                    max_response_packet_count=10,
                    initial_block_updates=[
                        {"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}
                    ],
                    ready_file=ready_path,
                    release_file=release_path,
                    expect_disconnect_before_stop=True,
                )
            release_contents = release_path.read_text(encoding="ascii")

        self.assertEqual(1, result["startBarrier"]["keepAliveResponses"])
        self.assertEqual(1, result["startBarrier"]["packetsObserved"])
        self.assertEqual("release\n", release_contents)
        self.assertEqual(3, len(sock.sent), "one KeepAlive reply, one ABORT, and one START are sent")
        reply_length, reply_offset = phase1.decode_varint(sock.sent[0])
        self.assertEqual(len(sock.sent[0]) - reply_offset, reply_length)
        reply_id, body_offset = phase1.decode_varint(sock.sent[0], reply_offset)
        self.assertEqual(18, reply_id)
        self.assertEqual(keepalive_id, sock.sent[0][body_offset:])
        self.assertLess(
            output.getvalue().index("M3_PLAYER_BREAK_BARRIER_READY "),
            output.getvalue().index("M3_PLAYER_BREAK_BARRIER_RELEASED "),
        )

    def test_overlapping_start_barrier_checks_ready_target_updates_before_release(self):
        position = (0, 65, 2)
        target_update = phase1.encode_play_packet(
            phase1.BLOCK_UPDATE_PACKET_ID,
            phase1.encoded_block_position(position) + phase1.encode_varint(0),
            False,
            None,
        )

        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(target_update)

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

        with tempfile.TemporaryDirectory() as directory:
            release_path = Path(directory) / "start-release"
            release_path.write_text("release\n", encoding="ascii")
            sock = ScriptedSocket()

            with mock.patch.object(
                phase1.select,
                "select",
                side_effect=lambda readers, _writers, _exceptional, _timeout: (
                    ([sock] if sock.incoming else []),
                    [],
                    [],
                ),
            ):
                with self.assertRaisesRegex(ValueError, "target changed before the synchronized START barrier"):
                    phase1.wait_for_player_action_release(
                        sock,
                        release_path,
                        5,
                        False,
                        None,
                        position,
                        519,
                        10,
                    )

    def test_overlapping_action_probe_requires_synchronized_isolated_break(self):
        with self.assertRaisesRegex(ValueError, "requires one synchronized isolated block-break START"):
            phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                break_block_position="auto",
                break_block_state_id="auto",
                break_expect_disconnect_before_stop=True,
            )

    def test_player_block_break_accepts_exact_fabric_callback_result_state(self):
        position = (0, 65, 2)
        preceding_cell = (0, 65, 3)
        result_state_id = 1729
        response_frames = b"".join(
            phase1.packet(body)
            for body in (
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(2),
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(3),
                chunk_delta_update_body([(preceding_cell, 519), (position, result_state_id)]),
            )
        )

        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(response_frames)
                self.sent = []

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        with mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0), mock.patch.object(
            phase1.time, "monotonic", side_effect=[0.0] + [0.8] * 20
        ):
            result = phase1.perform_m3_player_block_break(
                ScriptedSocket(),
                position,
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                expected_final_state_id=result_state_id,
            )

        self.assertEqual(result_state_id, result["expectedFinalStateId"])
        self.assertEqual(result_state_id, result["finalStateId"])

    def test_player_block_break_reports_expected_server_halt_after_start_and_stop(self):
        position = (0, 65, 2)

        class AbruptServerSocket:
            def __init__(self):
                self.sent = []

            def recv(self, _count):
                return b""

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        sock = AbruptServerSocket()
        with mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0), mock.patch.object(
            phase1.time, "monotonic", side_effect=[0.0, 0.8, 0.8, 0.8]
        ), mock.patch("builtins.print") as output:
            result = phase1.perform_m3_player_block_break(
                sock,
                position,
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                expected_final_state_id=1729,
                allow_abrupt_disconnect=True,
            )

        self.assertTrue(result["abruptDisconnect"])
        self.assertTrue(result["unpairedAbortSent"])
        self.assertTrue(result["stopSent"])
        self.assertEqual([], result["acknowledgedSequences"])
        self.assertEqual(3, len(sock.sent))
        self.assertIn("M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT", output.call_args.args[0])

    def test_player_block_break_waits_for_server_disconnect_after_handoff_failure(self):
        class ServerClosesAfterQuietInterval:
            def __init__(self):
                self.sent = []
                self.reads = 0

            def recv(self, _count):
                self.reads += 1
                if self.reads == 1:
                    raise phase1.socket.timeout()
                return b""

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        sock = ServerClosesAfterQuietInterval()
        with mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0), mock.patch.object(
            phase1.time, "monotonic", return_value=0.0
        ), mock.patch("builtins.print") as output:
            result = phase1.perform_m3_player_block_break(
                sock,
                (0, 65, 2),
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                expected_final_state_id=0,
                allow_handoff_failure_disconnect=True,
            )

        self.assertTrue(result["handoffFailureDisconnect"])
        self.assertIsNone(result["finalStateId"])
        self.assertEqual(2, sock.reads)
        self.assertEqual(3, len(sock.sent))
        self.assertIn("RS_FABRIC_M3_PLAYER_BLOCK_BREAK_HANDOFF_FAILURE_DISCONNECT", output.call_args.args[0])

    def test_player_block_break_times_out_if_handoff_failure_does_not_disconnect(self):
        class QuietServerSocket:
            def __init__(self):
                self.sent = []
                self.reads = 0

            def recv(self, _count):
                self.reads += 1
                raise phase1.socket.timeout()

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        sock = QuietServerSocket()
        with mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0), mock.patch.object(
            phase1.time, "monotonic", side_effect=[0.0, 0.0, 0.0, 0.0, 5.0]
        ), mock.patch("builtins.print") as output:
            with self.assertRaisesRegex(TimeoutError, "did not receive both START and STOP"):
                phase1.perform_m3_player_block_break(
                    sock,
                    (0, 65, 2),
                    spawn_position=(0.5, 64.0, 0.5),
                    expected_initial_state_id=95,
                    timeout=5,
                    compression_enabled=False,
                    compression_threshold=None,
                    max_response_packet_count=10,
                    initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                    expected_final_state_id=0,
                    allow_handoff_failure_disconnect=True,
                )

        self.assertEqual(1, sock.reads)
        self.assertEqual(3, len(sock.sent))
        output.assert_not_called()

    def test_player_block_break_rejects_unexpected_halt_by_default(self):
        class AbruptServerSocket:
            def recv(self, _count):
                return b""

            def sendall(self, _data):
                pass

            def settimeout(self, _timeout):
                pass

        with mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0), mock.patch.object(
            phase1.time, "monotonic", side_effect=[0.0, 0.8, 0.8, 0.8]
        ):
            with self.assertRaisesRegex(EOFError, "closed after"):
                phase1.perform_m3_player_block_break(
                    AbruptServerSocket(),
                    (0, 65, 2),
                    spawn_position=(0.5, 64.0, 0.5),
                    expected_initial_state_id=95,
                    timeout=5,
                    compression_enabled=False,
                    compression_threshold=None,
                    max_response_packet_count=10,
                    initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
                )

    def test_player_block_break_rejects_out_of_reach_target_before_sending(self):
        class NoSendSocket:
            def sendall(self, _data):
                raise AssertionError("out-of-reach block action must not be sent")

        with self.assertRaisesRegex(ValueError, "outside the six-block server reach"):
            phase1.perform_m3_player_block_break(
                NoSendSocket(),
                (0, 64, 20),
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
            )

    def test_player_block_break_requires_exact_prepared_block_update_before_sending_start(self):
        class NoSendSocket:
            def sendall(self, _data):
                raise AssertionError("block action must wait until the client observes its target block")

        with self.assertRaisesRegex(ValueError, "exact prepared block state"):
            phase1.perform_m3_player_block_break(
                NoSendSocket(),
                (0, 65, 2),
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 0}],
            )

        with self.assertRaisesRegex(ValueError, "exact prepared block state"):
            phase1.perform_m3_player_block_break(
                NoSendSocket(),
                (0, 65, 2),
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 96}],
            )

    def test_air_update_before_stop_cannot_complete_player_block_break(self):
        position = (0, 65, 2)
        response_frames = b"".join(
            phase1.packet(body)
            for body in (
                phase1.encode_varint(phase1.BLOCK_UPDATE_PACKET_ID)
                + phase1.encoded_block_position(position)
                + phase1.encode_varint(0),
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(1),
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(2),
                phase1.encode_varint(phase1.PLAYER_ACTION_RESPONSE_PACKET_ID) + phase1.encode_varint(3),
            )
        )

        class ScriptedSocket:
            def __init__(self):
                self.incoming = bytearray(response_frames)
                self.sent = []

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, data):
                self.sent.append(data)

            def settimeout(self, _timeout):
                pass

        sock = ScriptedSocket()
        with mock.patch.object(phase1, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.75), mock.patch.object(
            phase1.time,
            "monotonic",
            side_effect=[0.0, 0.1, 0.1, 0.2, 0.8, 0.9, 0.9, 1.0, 1.1, 1.2, 6.0, 6.0],
        ), self.assertRaisesRegex(TimeoutError, "expected final Block Update after STOP") as error:
            phase1.perform_m3_player_block_break(
                sock,
                position,
                spawn_position=(0.5, 64.0, 0.5),
                expected_initial_state_id=95,
                timeout=5,
                compression_enabled=False,
                compression_threshold=None,
                max_response_packet_count=10,
                initial_block_updates=[{"packetId": phase1.BLOCK_UPDATE_PACKET_ID, "stateId": 95}],
            )
        self.assertIn("packets_observed=4", str(error.exception))
        self.assertIn("packet_ids={10: 1, 6: 3}", str(error.exception))
        self.assertIn("other_post_stop_block_updates=[]", str(error.exception))
        self.assertEqual(3, len(sock.sent))

    def test_varint_accepts_signed_32_bit_boundary_and_rejects_overlong_values(self):
        maximum = (1 << 31) - 1
        self.assertEqual((maximum, 5), phase1.decode_varint(phase1.encode_varint(maximum)))
        self.assertEqual((-1, 5), phase1.decode_varint(phase1.encode_varint(-1)))

        with self.assertRaisesRegex(ValueError, "VarInt too long"):
            phase1.decode_varint(b"\x80\x80\x80\x80\x80\x00")
        with self.assertRaisesRegex(ValueError, "signed 32-bit range"):
            phase1.decode_varint(b"\xff\xff\xff\xff\x10")
        with self.assertRaisesRegex(ValueError, "non-canonical"):
            phase1.decode_varint(b"\x80\x00")

    def test_player_respawn_decoder_reads_exact_protocol_763_dimension_identity(self):
        def protocol_string(value):
            encoded = value.encode("utf-8")
            return phase1.encode_varint(len(encoded)) + encoded

        payload = (
            phase1.encode_varint(phase1.PLAYER_RESPAWN_S2C_PACKET_ID)
            + protocol_string("minecraft:the_nether")
            + protocol_string("minecraft:the_nether")
            + b"\x00" * 15
        )
        self.assertEqual(
            {
                "dimensionType": "minecraft:the_nether",
                "dimension": "minecraft:the_nether",
            },
            phase1.decode_player_respawn_dimension(payload),
        )

        with self.assertRaisesRegex(ValueError, "expected Protocol 763"):
            phase1.decode_player_respawn_dimension(
                phase1.encode_varint(60) + payload[len(phase1.encode_varint(65)) :]
            )
        with self.assertRaisesRegex(ValueError, "unsupported dimension identifier"):
            phase1.decode_player_respawn_dimension(
                phase1.encode_varint(65)
                + protocol_string("minecraft:overworld")
                + protocol_string("modded:moon")
                + b"\x00" * 15
            )
        with self.assertRaisesRegex(ValueError, "unsupported dimension-type identifier"):
            phase1.decode_player_respawn_dimension(
                phase1.encode_varint(65)
                + protocol_string("modded:dimension_type")
                + protocol_string("minecraft:the_nether")
                + b"\x00" * 15
            )
        with self.assertRaisesRegex(ValueError, "valid UTF-8"):
            phase1.decode_protocol_string(b"\x01\xff")
        with self.assertRaisesRegex(ValueError, "outside its enclosing packet bound"):
            phase1.decode_protocol_string(phase1.encode_varint(513))

    def test_read_exact_rejects_unbounded_frame_size_before_receiving(self):
        class NoReadSocket:
            def recv(self, _count):
                raise AssertionError("oversized protocol frame must be rejected before recv")

        with self.assertRaisesRegex(ValueError, "protocol read is outside"):
            phase1.read_exact(NoReadSocket(), phase1.MAX_PROTOCOL_FRAME_BYTES + 1)

    def test_socket_varint_rejects_frame_length_above_bound(self):
        class BytesSocket:
            def __init__(self, data):
                self.data = bytearray(data)

            def recv(self, count):
                value = bytes(self.data[:count])
                del self.data[:count]
                return value

        encoded = phase1.encode_varint(phase1.MAX_PROTOCOL_FRAME_BYTES + 1)
        with self.assertRaisesRegex(ValueError, "protocol frame length"):
            phase1.read_socket_varint(BytesSocket(encoded))

    def test_compressed_packet_expansion_is_bounded(self):
        expanded = b"x" * (phase1.MAX_DECOMPRESSED_PACKET_BYTES + 1)
        compressed = zlib.compress(expanded)

        with self.assertRaisesRegex(ValueError, "exceeds the .*byte bound"):
            phase1.decompress_bounded(compressed, phase1.MAX_DECOMPRESSED_PACKET_BYTES)

    def test_response_packet_chunk_and_total_byte_budgets_are_enforced(self):
        phase1.validate_response_budget(
            phase1.MAX_RESPONSE_PACKET_COUNT,
            phase1.MAX_RESPONSE_CHUNK_COUNT,
            phase1.MAX_TOTAL_RESPONSE_BODY_BYTES,
        )
        with self.assertRaisesRegex(ValueError, "packet probe limit"):
            phase1.validate_response_budget(phase1.MAX_RESPONSE_PACKET_COUNT + 1, 0, 0)
        with self.assertRaisesRegex(ValueError, "chunk probe limit"):
            phase1.validate_response_budget(0, phase1.MAX_RESPONSE_CHUNK_COUNT + 1, 0)
        with self.assertRaisesRegex(ValueError, "response-body probe limit"):
            phase1.validate_response_budget(0, 0, phase1.MAX_TOTAL_RESPONSE_BODY_BYTES + 1)

    def test_fabric_server_packet_profile_is_separately_bounded(self):
        phase1.validate_response_budget(
            phase1.FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT,
            phase1.MAX_RESPONSE_CHUNK_COUNT,
            phase1.MAX_TOTAL_RESPONSE_BODY_BYTES,
            phase1.FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT,
        )
        with self.assertRaisesRegex(ValueError, "65536-packet probe limit"):
            phase1.validate_response_budget(
                phase1.FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT + 1,
                0,
                0,
                phase1.FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT,
            )

    def test_probe_timeout_is_finite_positive_and_bounded(self):
        for value in (0, -1, float("inf"), float("nan"), phase1.MAX_PROBE_TIMEOUT_SECONDS + 1):
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "probe timeout"):
                phase1.validate_probe_timeout(value)
        phase1.validate_probe_timeout(phase1.MAX_PROBE_TIMEOUT_SECONDS)

    def test_login_probe_counts_packets_incrementally_through_keepalive(self):
        class ScriptedSocket:
            def __init__(self, incoming):
                self.incoming = bytearray(incoming)
                self.sent = []

            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def settimeout(self, _timeout):
                pass

            def sendall(self, data):
                self.sent.append(data)

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

        fake_socket = ScriptedSocket(b"".join(valid_login_response_frames()))
        with mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                username="QueueDrop",
                require_fixed_spawn=False,
            )

        self.assertEqual(49, result["chunkDataPackets"])
        self.assertEqual([0, 0], result["spawnChunk"])
        self.assertEqual(1, result["keepAliveResponses"])
        self.assertTrue(any(b"QueueDrop" in sent for sent in fake_socket.sent))

    def test_login_probe_requires_and_reports_the_exact_chunk_palette_state(self):
        class ScriptedSocket:
            def __init__(self, incoming):
                self.incoming = bytearray(incoming)

            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def settimeout(self, _timeout):
                pass

            def sendall(self, _data):
                pass

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

        position = (0, 64, 0)

        def run(expected_state):
            fake_socket = ScriptedSocket(b"".join(chunk_login_frames(position, 0)))
            with mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket):
                return phase1.verify_login_and_chunks(
                    "127.0.0.1",
                    25565,
                    5,
                    require_fixed_spawn=False,
                    expect_block_in_chunk=(*position, expected_state),
                )

        result = run(0)
        packet_digest = hashlib.sha256(test_chunk_packet(position, 0, "single")).hexdigest()
        self.assertEqual(
            [{
                "position": list(position),
                "chunk": [0, 0],
                "stateId": 0,
                "packetBodySha256": packet_digest,
            }],
            result["chunkBlockStates"],
        )
        with self.assertRaisesRegex(ValueError, "did not match"):
            run(519)

    def test_login_probe_reads_two_exact_block_states_from_distinct_chunks(self):
        class ScriptedSocket:
            def __init__(self, incoming):
                self.incoming = bytearray(incoming)

            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def settimeout(self, _timeout):
                pass

            def sendall(self, _data):
                pass

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

        first = (15, 64, 0)
        second = (16, 64, 0)
        frames = chunk_login_frames(first, 0)
        first_body = test_chunk_packet(first, 0, "single")
        second_body = test_chunk_packet(second, 0, "single")
        frames[3] = phase1.packet(
            phase1.encode_varint(len(second_body)) + zlib.compress(second_body)
        )
        frames[4] = phase1.packet(
            phase1.encode_varint(len(first_body)) + zlib.compress(first_body)
        )
        fake_socket = ScriptedSocket(b"".join(frames))
        with mock.patch.object(phase1.socket, "create_connection", return_value=fake_socket):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                require_fixed_spawn=False,
                expect_block_in_chunk=(*first, 0),
                expect_second_block_in_chunk=(*second, 0),
            )

        self.assertEqual(
            [
                {"position": list(first), "chunk": [0, 0], "stateId": 0,
                 "packetBodySha256": hashlib.sha256(test_chunk_packet(first, 0, "single")).hexdigest()},
                {"position": list(second), "chunk": [1, 0], "stateId": 0,
                 "packetBodySha256": hashlib.sha256(second_body).hexdigest()},
            ],
            result["chunkBlockStates"],
        )

    def test_offline_client_username_is_bounded_to_protocol_identity_characters(self):
        for username in ("", "has space", "punctuation!", "é", "A" * 17, None):
            with self.subTest(username=username), self.assertRaisesRegex(
                ValueError, "offline username"
            ):
                phase1.verify_login_and_chunks("127.0.0.1", 25565, 5, username=username)

    def test_m3_queue_overflow_burst_contains_exactly_the_requested_valid_player_actions(self):
        burst = phase1.m3_player_action_overflow_burst(129, False, None)
        offset = 0
        sequences = []
        while offset < len(burst):
            frame_length, body_offset = phase1.decode_varint(burst, offset)
            frame_end = body_offset + frame_length
            self.assertLessEqual(frame_end, len(burst))
            packet_id, payload_offset = phase1.decode_varint(burst, body_offset)
            action, payload_offset = phase1.decode_varint(burst, payload_offset)
            self.assertEqual(phase1.PLAYER_ACTION_PACKET_ID, packet_id)
            self.assertEqual(1, action)
            self.assertEqual(1, burst[payload_offset + 8])
            sequence, sequence_end = phase1.decode_varint(burst, payload_offset + 9)
            self.assertEqual(frame_end, sequence_end)
            sequences.append(sequence)
            offset = frame_end
        self.assertEqual(list(range(1, 130)), sequences)

    def test_m3_queue_overflow_burst_requires_bounded_count_and_disconnect_hold(self):
        for count in (0, 1025):
            with self.subTest(count=count), self.assertRaisesRegex(ValueError, "between 1 and 1024"):
                phase1.m3_player_action_overflow_burst(count, False, None)
        with self.assertRaisesRegex(ValueError, "hold-open-until-disconnect"):
            phase1.verify_login_and_chunks(
                "127.0.0.1", 25565, 5, m3_queue_overflow_packet_count=129
            )

    def test_m3_book_update_byte_overflow_frames_cross_only_the_byte_bound(self):
        byte_limit = 8 * 1024 * 1024
        frames, book_frame_bytes = phase1.m3_player_book_update_byte_overflow_frames(47, byte_limit)
        self.assertEqual(7, len(frames))
        self.assertEqual(book_frame_bytes, len(frames[1]))
        self.assertTrue(all(frame == frames[1] for frame in frames[1:]))

        queued_bytes = len(frames[0]) + (len(frames) - 2) * book_frame_bytes
        self.assertLess(queued_bytes, byte_limit)
        self.assertGreater(queued_bytes + book_frame_bytes, byte_limit)
        self.assertLess(len(frames), phase1.M3_QUEUE_MAX_FRAMES)

        frame_length, frame_prefix = phase1.decode_varint(frames[1])
        self.assertEqual(len(frames[1]) - frame_prefix, frame_length)
        packet_id, offset = phase1.decode_varint(frames[1], frame_prefix)
        self.assertEqual(47, packet_id)
        payload = frames[1][offset:]
        slot, offset = phase1.decode_varint(payload)
        page_count, offset = phase1.decode_varint(payload, offset)
        self.assertEqual(0, slot)
        self.assertEqual(phase1.M3_BOOK_UPDATE_MAX_PAGES, page_count)
        for _ in range(page_count):
            page_bytes, offset = phase1.decode_varint(payload, offset)
            self.assertEqual(phase1.M3_BOOK_UPDATE_MAX_PAGE_CHARS, page_bytes)
            self.assertEqual(b"x" * page_bytes, payload[offset : offset + page_bytes])
            offset += page_bytes
        self.assertEqual(b"\x00", payload[offset:])

        with self.assertRaisesRegex(ValueError, "packet ID"):
            phase1.m3_player_book_update_byte_overflow_frames(-1, byte_limit)
        with self.assertRaisesRegex(ValueError, "byte limit"):
            phase1.m3_player_book_update_byte_overflow_frames(47, 0)

    def test_m3_book_update_byte_probe_requires_bounded_disconnect_session(self):
        with self.assertRaisesRegex(ValueError, "provided together"):
            phase1.verify_login_and_chunks(
                "127.0.0.1", 25565, 5, m3_queue_overflow_book_update_packet_id=47
            )
        with self.assertRaisesRegex(ValueError, "hold-open-until-disconnect"):
            phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                m3_queue_overflow_book_update_packet_id=47,
                m3_queue_overflow_byte_limit=8 * 1024 * 1024,
            )

    def test_login_probe_waits_for_the_exact_persisted_inventory_packet(self):
        class ScriptedSocket:
            def __init__(self, incoming):
                self.incoming = bytearray(incoming)

            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def settimeout(self, _timeout):
                pass

            def sendall(self, _data):
                pass

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

        item_id = 731
        body = inventory_contents_body(item_id, 3)
        compressed = phase1.encode_varint(len(body)) + zlib.compress(body)
        inventory_frame = phase1.packet(compressed)
        sock = ScriptedSocket(b"".join(valid_login_response_frames()) + inventory_frame)
        output = io.StringIO()
        with (
            mock.patch.object(phase1.socket, "create_connection", return_value=sock),
            redirect_stdout(output),
        ):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                require_fixed_spawn=False,
                expect_inventory_packet_id=19,
                expect_inventory_item_id=item_id,
                expect_inventory_item_count=3,
            )

        self.assertEqual(1, len(result["inventoryUpdates"]))
        self.assertEqual(item_id, result["inventoryUpdates"][0]["itemId"])
        self.assertIn("INVENTORY_SYNC_RECEIVED packet_id=19 window_id=0", output.getvalue())

    def test_held_player_answers_keepalive_until_the_server_closes(self):
        class ScriptedSocket:
            def __init__(self, incoming):
                self.incoming = bytearray(incoming)
                self.sent = []

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

            def sendall(self, data):
                self.sent.append(data)

        keep_alive_id = b"m3-hold!"
        sock = ScriptedSocket(phase1.packet(phase1.encode_varint(35) + keep_alive_id))

        phase1.wait_for_server_close(
            sock,
            timeout=5,
            compression_enabled=False,
            compression_threshold=None,
        )

        self.assertEqual(
            [phase1.packet(phase1.encode_varint(18) + keep_alive_id)],
            sock.sent,
        )

    def test_bounded_hold_answers_keepalive_without_extending_its_deadline(self):
        class ScriptedSocket:
            def __init__(self):
                self.sent = []
                self.timeouts = []

            def settimeout(self, timeout):
                self.timeouts.append(timeout)

            def sendall(self, data):
                self.sent.append(data)

        keep_alive_id = b"m3-live!"
        body = phase1.encode_varint(35) + keep_alive_id
        sock = ScriptedSocket()
        with mock.patch.object(
            phase1,
            "read_play_packet",
            return_value=(35, body, None, False),
        ) as read_packet, mock.patch.object(
            phase1.time, "monotonic", side_effect=[0.0, 0.0, 0.5]
        ):
            responses, other_packets = phase1.hold_open_and_answer_keepalives(
                sock,
                duration=0.5,
                compression_enabled=False,
                compression_threshold=None,
            )

        self.assertEqual((1, 0), (responses, other_packets))
        self.assertEqual(
            [phase1.packet(phase1.encode_varint(18) + keep_alive_id)],
            sock.sent,
        )
        self.assertEqual([0.5], sock.timeouts)
        read_packet.assert_called_once_with(sock, False, allow_set_compression=False)

    def test_bounded_open_hold_runs_only_after_protocol_validation(self):
        class ScriptedSocket:
            def __init__(self, incoming):
                self.incoming = bytearray(incoming)

            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def settimeout(self, _timeout):
                pass

            def sendall(self, _data):
                pass

            def recv(self, count):
                data = bytes(self.incoming[:count])
                del self.incoming[:count]
                return data

        sock = ScriptedSocket(b"".join(valid_login_response_frames()))
        output = io.StringIO()
        with (
            mock.patch.object(phase1.socket, "create_connection", return_value=sock),
            mock.patch.object(
                phase1,
                "hold_open_and_answer_keepalives",
                return_value=(1, 0),
            ) as hold,
            redirect_stdout(output),
        ):
            result = phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                require_fixed_spawn=False,
                hold_open_seconds=8,
            )

        self.assertEqual(49, result["chunkDataPackets"])
        hold.assert_called_once_with(sock, 8, True, 0)
        self.assertIn("M3_CLIENT_HOLD_OPEN_COMPLETE", output.getvalue())

    def test_open_hold_duration_rejects_conflicting_or_unbounded_values(self):
        with self.assertRaisesRegex(ValueError, "between zero and 30 seconds"):
            phase1.verify_login_and_chunks("127.0.0.1", 25565, 5, hold_open_seconds=31)
        with self.assertRaisesRegex(ValueError, "cannot be combined"):
            phase1.verify_login_and_chunks(
                "127.0.0.1",
                25565,
                5,
                hold_open_until_disconnect=True,
                hold_open_seconds=1,
            )

    def test_client_information_packet_matches_protocol_763_field_order(self):
        payload = phase1.client_settings_payload(view_distance=2)

        self.assertEqual(
            b"\x05en_us\x02\x00\x01\x7f\x01\x00\x01",
            payload,
        )

    def test_login_plugin_request_is_decoded_for_a_negative_response(self):
        channel = b"fabric:registry/sync"
        body = (
            phase1.encode_varint(4)
            + phase1.encode_varint(23)
            + phase1.encode_varint(len(channel))
            + channel
            + b"request-payload"
        )

        self.assertEqual(
            {"messageId": 23, "channel": "fabric:registry/sync", "payloadBytes": 15},
            phase1.decode_login_plugin_request(body),
        )

    def test_login_plugin_request_rejects_a_truncated_channel(self):
        body = phase1.encode_varint(4) + phase1.encode_varint(1) + phase1.encode_varint(8) + b"abc"

        with self.assertRaisesRegex(ValueError, "invalid Login Plugin Request channel length"):
            phase1.decode_login_plugin_request(body)

    def test_login_plugin_decline_response_is_framed_for_compressed_login_state(self):
        class CaptureSocket:
            def __init__(self):
                self.frames = []

            def sendall(self, frame):
                self.frames.append(frame)

        sock = CaptureSocket()
        phase1.send_play_packet(
            sock,
            2,
            phase1.encode_varint(23) + b"\x00",
            compression_enabled=True,
            threshold=256,
        )

        self.assertEqual([b"\x04\x00\x02\x17\x00"], sock.frames)

    def test_phase1_fixed_spawn_profile_retains_49_chunk_set(self):
        self.assertEqual(
            {(x, z) for x in range(-4, 5) for z in range(-4, 5) if x * x + z * z <= 16},
            phase1.expected_chunks_around((0.5, 64.0, 0.5)),
        )


if __name__ == "__main__":
    unittest.main()

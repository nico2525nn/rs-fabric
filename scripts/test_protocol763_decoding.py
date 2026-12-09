"""Protocol 763 framing, packet, chunk and view-ray decoding on captured bytes."""

import struct
import unittest
import zlib
from unittest import mock

from protocol763 import actions, options, packets, session, view, wire
from protocol763.chunk import SeenBlock, SeenChunk, decode_chunk_target_block_state, observed_state
from protocol763_fixtures import (
    SPAWN,
    ChunkShape,
    FakeSocket,
    body,
    chunk_body,
    inventory_body,
    packed_longs,
    plain,
    section_update_body,
    single_value,
    update,
    update_body,
)

POSITION = (-7, 98, 2)


class WireTest(unittest.TestCase):
    def test_varint_accepts_the_signed_32_bit_range_and_rejects_the_rest(self) -> None:
        for value in (0, 1, 127, 128, -1, (1 << 31) - 1, -(1 << 31)):
            with self.subTest(value=value):
                encoded = wire.encode_varint(value)
                self.assertEqual((value, len(encoded)), wire.decode_varint(encoded))
        for value in (1 << 31, -(1 << 31) - 1):
            with self.assertRaisesRegex(ValueError, "signed 32-bit range"):
                wire.encode_varint(value)
        for data, message in (
            (b"\xff\xff\xff\xff\x1f", "signed 32-bit"),
            (b"\x80" * 6, "too long"),
            (b"\x80\x00", "non-canonical"),
        ):
            with self.assertRaisesRegex(ValueError, message):
                wire.decode_varint(data)
        with self.assertRaises(EOFError):
            wire.decode_varint(b"\x80")

    def test_play_packet_three_is_not_a_set_compression_after_login(self) -> None:
        frame = wire.Connection(FakeSocket(plain(3, wire.encode_varint(256)))).read_frame(allow_set_compression=True)
        self.assertEqual(wire.SetCompression(256), frame)
        play = wire.Connection(FakeSocket(plain(3, b"\x01"))).read()
        self.assertEqual(wire.Body(3, body(3, b"\x01"), compressed=False), play)

    def test_play_packets_are_compressed_from_the_threshold_up(self) -> None:
        small = wire.encode_play_packet(18, b"x", 64)
        self.assertEqual(wire.packet(b"\x00" + body(18, b"x")), small)
        large = wire.encode_play_packet(18, bytes(100), 64)
        conn = wire.Connection(FakeSocket(large), threshold=64)
        self.assertEqual(wire.Body(18, body(18, bytes(100)), compressed=True), conn.read())

    def test_fragmentation_splits_each_frame_and_records_the_writes(self) -> None:
        frames = (b"handshake-frame", b"login-start-frame")
        self.assertEqual([bytes([b]) for b in frames[0]], wire.protocol_fragment_chunks(frames[0], "one-byte"))
        uneven = wire.protocol_fragment_chunks(frames[1], "uneven")
        self.assertEqual(frames[1], b"".join(uneven))
        self.assertGreater(len(set(map(len, uneven))), 1)
        sock = FakeSocket()
        with mock.patch("time.sleep"):
            evidence = wire.send_fragmented_protocol_frames(sock, frames, "uneven")
        self.assertEqual(1, len(sock.options))
        self.assertEqual(len(sock.sent), evidence["writeCount"])
        self.assertEqual([len(frame) for frame in frames], evidence["frameBytes"])
        self.assertFalse(evidence["wireSegmentBoundariesObserved"])
        with self.assertRaisesRegex(ValueError, "unknown Protocol 763 fragmentation profile"):
            wire.protocol_fragment_chunks(b"frame", "unknown")

    def test_reads_are_bounded_before_anything_is_received(self) -> None:
        sock = FakeSocket(when_empty=AssertionError)
        with self.assertRaisesRegex(ValueError, "outside the"):
            wire.read_exact(sock, wire.MAX_PROTOCOL_FRAME_BYTES + 1)
        too_long = FakeSocket(wire.encode_varint(wire.MAX_PROTOCOL_FRAME_BYTES + 1))
        with self.assertRaisesRegex(ValueError, "frame length is outside"):
            wire.read_socket_varint(too_long)

    def test_decompression_is_bounded_and_exact(self) -> None:
        data = zlib.compress(b"x" * 100)
        self.assertEqual(b"x" * 100, wire.decompress_bounded(data, 100))
        cases = (
            (data, wire.MAX_DECOMPRESSED_PACKET_BYTES + 1, "outside the"),
            (data, 99, "invalid decompressed packet length"),
            (data + b"x", 100, "trailing data"),
            (data[:-1], 100, "ended before"),
            (b"nonsense", 8, "invalid compressed"),
        )
        for payload, length, message in cases:
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                wire.decompress_bounded(payload, length)

    def test_response_budgets_are_enforced(self) -> None:
        wire.Budget(wire.FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT, packets=wire.MAX_RESPONSE_PACKET_COUNT + 1).check()
        for budget, message in (
            (wire.Budget(packets=wire.MAX_RESPONSE_PACKET_COUNT + 1), "packet probe limit"),
            (wire.Budget(chunks=wire.MAX_RESPONSE_CHUNK_COUNT + 1), "chunk probe limit"),
            (wire.Budget(body_bytes=wire.MAX_TOTAL_RESPONSE_BODY_BYTES + 1), "response-body probe limit"),
        ):
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                budget.check()

    def test_probe_timeout_is_finite_positive_and_bounded(self) -> None:
        for timeout in (0, -1, float("inf"), float("nan"), wire.MAX_PROBE_TIMEOUT_SECONDS + 1):
            with self.subTest(timeout=timeout), self.assertRaises(ValueError):
                wire.validate_probe_timeout(timeout)
        wire.validate_probe_timeout(wire.MAX_PROBE_TIMEOUT_SECONDS)


class ChunkTest(unittest.TestCase):
    def test_decodes_every_palette_form_at_the_exact_index(self) -> None:
        for palette, state_id in (("single", 0), ("single", 519), ("indirect", 519), ("direct", 519)):
            with self.subTest(palette=palette, state_id=state_id):
                data = chunk_body(POSITION, state_id, ChunkShape(palette))
                self.assertEqual(state_id, decode_chunk_target_block_state(data, POSITION))

    def test_decodes_nether_and_end_with_their_height(self) -> None:
        position = (-7, 129, 2)
        for dimension in ("minecraft:the_nether", "minecraft:the_end"):
            with self.subTest(dimension=dimension):
                data = chunk_body(position, 519, ChunkShape("indirect", dimension))
                self.assertEqual(519, decode_chunk_target_block_state(data, position, dimension))

    def test_a_nether_action_tolerates_overworld_chunks_queued_before_respawn(self) -> None:
        position = (-7, 98, 2)
        data = chunk_body(position, 519, ChunkShape("indirect"))
        found = observed_state(SeenChunk((-1, 0), data), position, "minecraft:the_nether")
        self.assertEqual({"packetId": 36, "position": position, "stateId": 519, "source": "chunk-data"}, found)
        self.assertIsNone(observed_state(SeenChunk((5, 5), data), position, "minecraft:overworld"))

    def test_accepts_the_optional_padding_and_fluid_counts(self) -> None:
        shapes = (ChunkShape(padding=0), ChunkShape(first_count=4097), ChunkShape(first_count=8192))
        for shape in shapes:
            with self.subTest(shape=shape):
                self.assertEqual(519, decode_chunk_target_block_state(chunk_body(POSITION, 519, shape), POSITION))
        # A heightmap long array comes before the section data.
        heightmaps = b"\x0a\x00\x00\x0c\x00\x01h" + struct.pack(">i", 2) + bytes(16) + b"\x00"
        data = chunk_body(POSITION, 519, ChunkShape(heightmaps=heightmaps))
        self.assertEqual(519, decode_chunk_target_block_state(data, POSITION))

    def test_rejects_malformed_chunk_data(self) -> None:
        good = chunk_body(POSITION, 519)
        oversized_array = b"\x0a\x00\x00\x0c\x00\x01h" + struct.pack(">i", 1 << 20) + b"\x00"
        cases = (
            (good[:-80], POSITION, "enclosing packet"),
            (good, (40, 98, 2), "does not contain the target"),
            (chunk_body(POSITION, 519, ChunkShape(first_count=8193)), POSITION, "block-and-fluid count"),
            (chunk_body(POSITION, 519, ChunkShape(heightmaps=oversized_array)), POSITION, "enclosing packet"),
            (chunk_body(POSITION, 519, ChunkShape(padding=1)), POSITION, "trailing padding"),
            (body(35), POSITION, "expected Protocol 763 Chunk Data"),
        )
        for data, position, message in cases:
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                decode_chunk_target_block_state(data, position)

    def test_paletted_long_count_must_match(self) -> None:
        sections = struct.pack(">H", 0) + b"\x0f" + packed_longs(64, 15, {}) + single_value(0)
        data = body(36, struct.pack(">ii", -1, 0) + b"\x0a\x00\x00\x00" + wire.encode_varint(len(sections)) + sections)
        with self.assertRaisesRegex(ValueError, "long count mismatch"):
            decode_chunk_target_block_state(data, POSITION)


class PacketTest(unittest.TestCase):
    def test_block_update_decodes_signed_packed_positions(self) -> None:
        for position in ((0, 65, 2), (-33_554_432, -2048, 33_554_431), (-7, -64, -9)):
            with self.subTest(position=position):
                self.assertEqual([update(position, 95)], packets.decode_block_updates(update_body(position, 95)))
        self.assertEqual([], packets.decode_block_updates(update_body((0, 0, 0), 1) + b"\x00"))
        self.assertEqual([], packets.decode_block_updates(body(11, bytes(9))))

    def test_section_delta_expands_every_cell(self) -> None:
        for entries in ([((0, 65, 2), 0), ((1, 65, 2), 519)], [((-17, -63, -1), 7)]):
            with self.subTest(entries=entries):
                decoded = packets.decode_block_updates(section_update_body(entries))
                self.assertEqual(entries, [(entry["position"], entry["stateId"]) for entry in decoded])
        parsed = packets.parse_clientbound(wire.Body(67, section_update_body([((0, 65, 2), 9)])))
        assert isinstance(parsed, packets.BlockUpdates)
        self.assertIsNotNone(parsed.at((0, 65, 2)))

    def test_section_delta_rejects_bad_counts_and_duplicate_cells(self) -> None:
        duplicated = section_update_body([((0, 65, 2), 1), ((0, 65, 2), 2)])
        empty = body(67, bytes(8) + wire.encode_varint(0) + bytes(1))
        for data in (duplicated, empty, section_update_body([((0, 65, 2), 1)]) + b"\x00"):
            with self.subTest(data=data):
                self.assertEqual([], packets.decode_block_updates(data))

    def test_parse_is_state_aware_and_strict_about_fixed_packets(self) -> None:
        self.assertEqual(packets.LoginSuccess(), packets.parse_clientbound(wire.Body(2, body(2)), login_complete=False))
        self.assertEqual(packets.Other(2), packets.parse_clientbound(wire.Body(2, body(2))))
        self.assertEqual(packets.ActionAck(3), packets.parse_clientbound(wire.Body(6, body(6, b"\x03"))))
        self.assertEqual(packets.Disconnect(), packets.parse_clientbound(wire.Body(26, body(26))))
        keep_alive = packets.parse_clientbound(wire.Body(35, body(35, b"12345678")))
        self.assertEqual(packets.KeepAlive(b"12345678"), keep_alive)
        for data in (body(35, b"short"), body(35, bytes(9)), body(6, b"\x03\x00")):
            with self.subTest(data=data), self.assertRaises(ValueError):
                packets.parse_clientbound(wire.Body(data[0], data))

    def test_respawn_reads_the_exact_dimension_identity(self) -> None:
        def encoded(kind: str, name: str, seed: int = 8) -> bytes:
            return body(65, wire.protocol_string(kind) + wire.protocol_string(name) + bytes(seed))

        nether = encoded("minecraft:the_nether", "minecraft:the_nether")
        self.assertEqual(("minecraft:the_nether",) * 2, packets.decode_player_respawn_dimension(nether))
        for data, message in (
            (encoded("minecraft:the_end", "modded:moon"), "unsupported dimension identifier"),
            (encoded("modded:moon", "minecraft:the_end"), "dimension-type"),
            (encoded("minecraft:the_end", "minecraft:the_end", 7), "world seed"),
            (body(64), "expected Protocol 763 Player Respawn"),
        ):
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                packets.decode_player_respawn_dimension(data)

    def test_inventory_requires_the_exact_item_in_screen_slot_36(self) -> None:
        wanted = packets.ExactItem(19, 5, 3)
        found = packets.decode_inventory_contents(inventory_body((5, 3)), wanted)
        assert found is not None
        self.assertEqual((36, 5, 3), (found["screenSlot"], found["itemId"], found["itemCount"]))
        self.assertIsNone(packets.decode_inventory_contents(inventory_body(), wanted))
        self.assertIsNone(packets.decode_inventory_contents(body(18), wanted))
        recorded = packets.decode_inventory_contents(inventory_body(), packets.ExactItem(19, 5, 3, record_empty=True))
        assert recorded is not None
        self.assertTrue(recorded["allEmpty"])
        for data, message in (
            (inventory_body((5, 3), slot=37), "did not contain exactly"),
            (inventory_body((5, 2)), "did not contain exactly"),
            (inventory_body(window=1), "window ID"),
            (inventory_body(slots=45), "slot count"),
            (inventory_body() + b"\x00", "trailing bytes"),
            (inventory_body()[:-1], "enclosing packet"),
        ):
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                packets.decode_inventory_contents(data, wanted)

    def test_inventory_can_require_every_slot_empty(self) -> None:
        found = packets.decode_inventory_contents(inventory_body(), packets.AllEmpty(19))
        assert found is not None
        self.assertEqual(0, found["itemCount"])
        with self.assertRaisesRegex(ValueError, "was not empty"):
            packets.decode_inventory_contents(inventory_body((5, 1)), packets.AllEmpty(19))

    def test_inventory_expectations_are_bounded(self) -> None:
        for bad in ((256, 1, 1), (19, -1, 1), (19, 1, 0), (19, 1, 128)):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                packets.ExactItem(*bad)
        with self.assertRaises(ValueError):
            packets.AllEmpty(-1)

    def test_slot_update_accepts_only_the_emptied_hotbar_slot(self) -> None:
        def slot_update(slot: int, stack: bytes = b"\x00", sync: int = 0) -> bytes:
            return body(17, bytes([sync]) + wire.encode_varint(4) + struct.pack(">h", slot) + stack)

        found = packets.decode_empty_player_slot_update(slot_update(36), 17)
        self.assertEqual({"packetId": 17, "syncId": 0, "revision": 4, "screenSlot": 36, "allEmpty": True}, found)
        for ignored in (slot_update(35), slot_update(36, sync=1), body(16)):
            self.assertIsNone(packets.decode_empty_player_slot_update(ignored, 17))
        with self.assertRaisesRegex(ValueError, "did not consume exactly one Stone"):
            packets.decode_empty_player_slot_update(slot_update(36, b"\x01\x05\x01\x00"), 17)
        with self.assertRaisesRegex(ValueError, "unexpected ItemStack NBT"):
            packets.decode_empty_player_slot_update(slot_update(36, b"\x01\x05\x01\x0a"), 17)

    def test_login_plugin_request_decodes_and_rejects_truncation(self) -> None:
        data = body(4, wire.encode_varint(9) + wire.protocol_string("fabric:x") + b"abc")
        self.assertEqual(packets.LoginPluginRequest(9, "fabric:x", 3), packets.decode_login_plugin_request(data))
        with self.assertRaisesRegex(ValueError, "channel length"):
            packets.decode_login_plugin_request(body(4, b"\x09\x20abc"))

    def test_serverbound_payloads_match_the_protocol_763_layout(self) -> None:
        position = (1, 65, -2)
        packed = packets.encoded_block_position(position)
        self.assertEqual(b"\x02" + packed + b"\x01\x07", packets.player_action_payload(2, position, 1, 7))
        interact = b"\x00" + packed + b"\x01" + struct.pack(">fff", 0.5, 1.0, 0.5) + b"\x00\x01"
        self.assertEqual(interact, packets.player_interact_block_payload(position, "up", 1))
        self.assertEqual(b"\x00\x08", packets.selected_hotbar_slot_payload(8))
        self.assertEqual(b"\x05en_us\x02\x00\x01\x7f\x01\x00\x01", packets.client_settings_payload())

    def test_serverbound_payloads_reject_out_of_range_fields(self) -> None:
        for bad in ((3, (0, 0, 0), 1, 1), (0, (0, 0, 0), 6, 1), (0, (0, 0, 0), 1, 0), (0, (0, 2048, 0), 1, 1)):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                packets.player_action_payload(*bad)
        with self.assertRaises(ValueError):
            packets.player_interact_block_payload((1 << 25, 0, 0), "up", 1)
        with self.assertRaises(ValueError):
            packets.player_interact_block_payload((0, 0, 0), "up", 0)
        for slot in (-1, 9):
            with self.subTest(slot=slot), self.assertRaises(ValueError):
                packets.selected_hotbar_slot_payload(slot)

    def test_usernames_are_bounded_identity_characters(self) -> None:
        options.validate_offline_username("A_b0123456789xyz")
        for username in ("", "x" * 17, "has space", "é"):
            with self.subTest(username=username), self.assertRaises(ValueError):
                options.validate_offline_username(username)


class ViewTest(unittest.TestCase):
    forward = view.View(SPAWN, (0.0, 0.0))

    def test_targets_follow_the_server_position_and_rotation(self) -> None:
        self.assertEqual((0, 65, 1), view.target_from_view(self.forward))
        self.assertEqual((0, 65, 2), view.target_from_view(self.forward, 1.7))
        self.assertEqual((-1, 65, 0), view.target_from_view(view.View(SPAWN, (90.0, 0.0))))
        self.assertEqual(1.5, view.ray_intersection_distance(self.forward, (0, 65, 2)))
        self.assertIsNone(view.ray_intersection_distance(self.forward, (1, 65, 2)))
        self.assertEqual((0, 65, 3), view.adjacent_block_after_target(self.forward, (0, 65, 2)))
        with self.assertRaisesRegex(ValueError, "does not enter"):
            view.adjacent_block_after_target(self.forward, (1, 65, 2))
        with self.assertRaisesRegex(ValueError, "non-finite"):
            view.View((float("nan"), 0, 0), (0, 0))

    def test_selects_the_nearest_live_block_on_the_ray(self) -> None:
        seen = [SeenBlock(update(position, 519)) for position in ((1, 65, 2), (0, 65, 4), (0, 65, 3))]
        found = view.select_target(seen, view.SelectionRequest(self.forward))
        assert found is not None
        self.assertEqual(((0, 65, 3), 519, 2), (found.position, found.state_id, found.candidate_count))
        pair = view.select_target(seen, view.SelectionRequest(self.forward, require_adjacent_pair=True))
        assert pair is not None
        self.assertEqual((0, 65, 3), pair.position)
        lonely = view.select_target(seen[:2], view.SelectionRequest(self.forward, require_adjacent_pair=True))
        self.assertIsNone(lonely)

    def test_the_latest_state_wins_and_a_direct_update_can_be_required(self) -> None:
        position = (0, 65, 2)
        chunk = SeenChunk((0, 0), chunk_body(position, 519, ChunkShape("indirect")))
        direct = view.SelectionRequest(self.forward, require_block_update=True)
        self.assertIsNone(view.select_target([chunk], direct))
        self.assertIsNone(view.select_target([chunk, SeenBlock(update(position, 0))], direct))
        found = view.select_target([chunk, SeenBlock(update(position, 7))], direct)
        assert found is not None
        self.assertEqual((7, "block-update"), (found.state_id, found.source))

    def test_expected_chunk_view_is_centred_on_the_spawn(self) -> None:
        chunks = session.expected_chunks_around(SPAWN)
        self.assertEqual(49, len(chunks))
        self.assertTrue({(0, 0), (-4, 0)} <= chunks)
        self.assertNotIn((5, 0), chunks)
        negative = session.expected_chunks_around((-16.1, 70.0, -0.1))
        self.assertTrue({(-2, -1), (-6, -1)} <= negative)
        self.assertNotIn((-7, -1), negative)


class StateResolutionTest(unittest.TestCase):
    def test_initial_state_can_be_bound_to_the_observation(self) -> None:
        seen = [update((0, 0, 0), 95), update((0, 0, 0), 0)]
        self.assertEqual(95, actions.resolve_initial_state_id(None, seen))
        self.assertEqual(7, actions.resolve_initial_state_id(7, seen))
        for requested in (0, None):
            with self.subTest(requested=requested), self.assertRaises(ValueError):
                actions.resolve_initial_state_id(requested, [])

    def test_the_sequential_target_must_still_hold_the_first_state(self) -> None:
        seen = [update((0, 0, 1), 95)]
        self.assertEqual(95, actions.resolve_sequential_initial_state_id(None, seen, 95))
        with self.assertRaisesRegex(ValueError, "must still observe"):
            actions.resolve_sequential_initial_state_id(96, seen, 95)
        with self.assertRaisesRegex(ValueError, "does not match the first"):
            actions.resolve_sequential_initial_state_id(None, seen, 96)

    def test_the_fallback_needs_a_different_solid_block(self) -> None:
        self.assertEqual(2, actions.resolve_fallback_initial_state_id([update((0, 0, 0), 2)], 1))
        for seen in ([], [update((0, 0, 0), 1)], [update((0, 0, 0), 0)]):
            with self.subTest(seen=seen), self.assertRaises(ValueError):
                actions.resolve_fallback_initial_state_id(seen, 1)

    def test_a_java_replacement_counts_only_in_the_fallback_profile(self) -> None:
        self.assertTrue(actions.final_state_is_accepted(0, 0, 95))
        self.assertFalse(actions.final_state_is_accepted(0, 2, 95))
        self.assertTrue(actions.final_state_is_accepted(0, 2, 95, allow_java_fallback=True))
        for observed in (95, 0):
            self.assertFalse(actions.final_state_is_accepted(1, observed, 95, allow_java_fallback=True))


if __name__ == "__main__":
    unittest.main()

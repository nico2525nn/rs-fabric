"""Whole logins over captured bytes: expectations, automatic targets and holds."""

import io
import json
import struct
import unittest
from collections.abc import Callable
from contextlib import redirect_stdout
from typing import Any
from unittest import mock

from protocol763 import actions, options, packets, session, wire
from protocol763.hooks import Hooks
from protocol763.options import AdjacentSecond, Auto, Break, ChunkState, Session
from protocol763_fixtures import (
    KEEP_ALIVE,
    SET_COMPRESSION,
    SPAWN,
    FakeSocket,
    ack,
    body,
    chunks_with,
    compressed,
    compressed_frame,
    connection,
    fake,
    inventory_body,
    login_frames,
    plain,
    position_sync,
    respawn,
    run_login,
    sent_packets,
    update,
    update_body,
)

ANY_SPAWN = Session(require_fixed_spawn=False)
DISCOVERED = "M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE "


def solid(position: packets.BlockPos, state_id: int = 519) -> bytes:
    return compressed_frame(update_body(position, state_id))


def air_login(*extra: bytes) -> bytes:
    """A login with complete all-Air chunks, as automatic target discovery needs."""
    return login_frames(*extra, chunks=chunks_with((0, 65, 1), 0))


def prepared_cell(position: packets.BlockPos) -> Callable[[], dict[str, Any]]:
    """The server-published exact Glass cell, as the automatic client reads it from the target file."""
    record = {
        "schemaVersion": 1,
        "worldId": "5f2b6f4e-1f3a-4d8e-9b8a-1c2d3e4f5a6b",
        "position": (position[0], position[1], position[2]),
        "stateId": 519,
    }
    return lambda: record


class LoginTest(unittest.TestCase):
    def test_a_fixed_spawn_login_reports_the_49_chunk_view(self) -> None:
        report, sock, output = run_login(login_frames(), Session())
        counted = [report[key] for key in ("loginSuccessPackets", "gameJoinPackets", "chunkDataPackets")]
        self.assertEqual([1, 1, 49], counted)
        self.assertEqual(list(SPAWN), report["spawnPosition"])
        self.assertEqual("coalesced_application_write", report["clientWriteFragmentation"]["strategy"])
        self.assertEqual(wire.handshake("127.0.0.1", 25565, 2) + wire.login_start("Phase1Smoke"), sock.sent[0])
        self.assertIsNone(report["playerAction"])
        self.assertIn("LOGIN_AND_CHUNKS_OK login_success=1 game_join=1 chunk_data=49 spawn_y=64", output)
        json.dumps(report)

    def test_fragmented_handshake_and_login_use_the_same_socket(self) -> None:
        with mock.patch("time.sleep"):
            report, sock, _output = run_login(login_frames(), Session(username="Frag", fragmentation="one-byte"))
        writes = report["clientWriteFragmentation"]["writeCount"]
        self.assertTrue(all(len(data) == 1 for data in sock.sent[:writes]))
        self.assertEqual(1, len(sock.options))

    def test_tolerates_a_modded_respawn_when_no_travel_is_expected(self) -> None:
        report, _sock, _output = run_login(login_frames(respawn("modded:moon")), ANY_SPAWN)
        self.assertEqual([], report["respawnDimensions"])

    def test_declines_login_plugin_requests_in_the_compressed_login_state(self) -> None:
        request = compressed(4, wire.encode_varint(9) + wire.protocol_string("fabric:x") + b"abc")
        incoming = login_frames().replace(compressed(2), request + compressed(2), 1)
        report, sock, output = run_login(incoming, ANY_SPAWN)
        self.assertEqual("successful=false", report["loginPluginRequests"][0]["clientResponse"])
        self.assertIn(wire.encode_play_packet(2, b"\x09\x00", 0), sock.sent)
        self.assertIn("LOGIN_PLUGIN_REQUEST_DECLINED message_id=9 channel=fabric:x", output)

    def test_names_the_first_missing_expectation(self) -> None:
        empty_inventory = Session(require_fixed_spawn=False, inventory=packets.AllEmpty(19))
        cases = (
            (SET_COMPRESSION, ANY_SPAWN, "Login Success missing"),
            (SET_COMPRESSION + compressed(2), ANY_SPAWN, "Game Join missing"),
            (login_frames()[:-len(KEEP_ALIVE)], ANY_SPAWN, "Keep Alive missing"),
            (login_frames(), Session(require_fixed_spawn=False, allow_uncompressed=True), "unexpectedly received"),
            (login_frames(), empty_inventory, "empty player inventory"),
            (login_frames(), Session(require_fixed_spawn=False, block_update=(0, 1, 2)), "no live Block Update"),
        )
        for incoming, chosen, message in cases:
            sock = FakeSocket(incoming, when_empty=TimeoutError)
            with (
                self.subTest(message=message),
                mock.patch("socket.create_connection", return_value=sock),
                redirect_stdout(io.StringIO()),
                self.assertRaisesRegex(AssertionError, message),
            ):
                session.verify_login_and_chunks("127.0.0.1", 25565, 5, chosen)

    def test_matches_an_automatic_block_update_to_the_spawned_view(self) -> None:
        # The update may arrive before the spawn packet reveals its target.
        noise = [solid((100 + index, 65, 100), 1) for index in range(1024)]
        report, _sock, output = run_login(
            login_frames(*noise, solid((0, 65, 1), 95)), Session(require_fixed_spawn=False, block_update="auto")
        )
        self.assertEqual([0, 65, 1], report["expectedBlockUpdate"])
        self.assertEqual([{"packetId": 10, "stateId": 95}], report["blockUpdates"])
        self.assertIn("BLOCK_UPDATE_RECEIVED position=(0, 65, 1) packet_id=10 state_id=95", output)

    def test_watches_two_exact_positions(self) -> None:
        chosen = Session(require_fixed_spawn=False, block_update=(0, 65, 1), second_block_update=(0, 65, 2))
        report, _sock, output = run_login(login_frames(solid((0, 65, 1), 5), solid((0, 65, 2), 6)), chosen)
        self.assertEqual(6, report["secondBlockUpdates"][0]["stateId"])
        self.assertEqual(2, output.count("BLOCK_UPDATE_RECEIVED "))

    def test_reads_exact_chunk_palette_states_from_distinct_chunks(self) -> None:
        first, second = (0, 64, 0), (15 + 1, 64, 0)
        chunks = chunks_with(first, 519)
        chosen = Session(require_fixed_spawn=False, chunk_states=(ChunkState(first, 519), ChunkState(second, 0)))
        report, _sock, output = run_login(login_frames(chunks=chunks), chosen)
        self.assertEqual([519, 0], [state["stateId"] for state in report["chunkBlockStates"]])
        self.assertIn("BLOCK_STATE_IN_CHUNK_RECEIVED position=(0, 64, 0) state_id=519", output)
        with self.assertRaisesRegex(ValueError, "did not match"):
            run_login(login_frames(chunks=chunks), Session(chunk_states=(ChunkState(first, 1),)))

    def test_waits_for_the_exact_persisted_inventory(self) -> None:
        chosen = Session(require_fixed_spawn=False, inventory=packets.ExactItem(19, 731, 3))
        stack = compressed_frame(inventory_body((731, 3)))
        report, _sock, output = run_login(login_frames() + stack, chosen)
        self.assertEqual(731, report["inventoryUpdates"][0]["itemId"])
        self.assertIsNone(report["inventoryObservationWindowSeconds"])
        self.assertIn("INVENTORY_SYNC_RECEIVED packet_id=19 window_id=0", output)

    def test_can_record_empty_syncs_for_one_more_window(self) -> None:
        chosen = Session(require_fixed_spawn=False, inventory=packets.ExactItem(19, 731, 3, record_empty=True))
        frames = compressed_frame(inventory_body((731, 3))) + compressed_frame(inventory_body())
        sock = FakeSocket(login_frames() + frames, when_empty=TimeoutError)
        with mock.patch("socket.create_connection", return_value=sock), redirect_stdout(io.StringIO()) as output:
            report: Any = session.verify_login_and_chunks("127.0.0.1", 25565, 0.2, chosen)
        self.assertEqual(2, len(report["inventoryUpdates"]))
        self.assertEqual(0.2, report["inventoryObservationWindowSeconds"])
        self.assertIn("all_slots_empty=true observations=2", output.getvalue())

    def test_status_is_one_coalesced_request(self) -> None:
        payload = json.dumps({"version": {"name": "1.20.1", "protocol": 763}}).encode()
        sock = FakeSocket(plain(0, wire.packet(payload)))
        with mock.patch("socket.create_connection", return_value=sock), redirect_stdout(io.StringIO()) as output:
            session.verify_status("127.0.0.1", 25565, 5)
        self.assertEqual([wire.handshake("127.0.0.1", 25565, 1) + plain(0)], sock.sent)
        self.assertIn("STATUS_OK version=1.20.1 protocol=763", output.getvalue())


class AutomaticTargetTest(unittest.TestCase):
    def run_break(
        self,
        incoming: bytes,
        chosen: Session,
        *,
        outcomes: Callable[[actions.BreakRequest], actions.BreakOutcome] | None = None,
    ) -> tuple[Any, list[actions.BreakRequest], str]:
        """Verify a login but capture each break instead of performing it."""
        requests: list[actions.BreakRequest] = []

        def capture(_conn: wire.Connection, request: actions.BreakRequest) -> actions.BreakOutcome:
            requests.append(request)
            if outcomes is not None:
                return outcomes(request)
            return actions.BreakOutcome({"position": list(request.position)}, 3, final_state=0)

        with mock.patch.object(session, "perform_block_break", capture):
            report, _sock, output = run_login(incoming, chosen)
        return report, requests, output

    def breaking(self, **kwargs: Any) -> Session:
        return Session(require_fixed_spawn=False, action=Break(Auto(), **kwargs))

    def test_reads_the_target_state_from_the_spawn_chunk(self) -> None:
        target = (0, 65, 2)
        _report, requests, output = self.run_break(
            login_frames(chunks=chunks_with(target, 519)), self.breaking(hotbar_slot=1)
        )
        self.assertEqual([(target, 519, 1)], [(r.position, r.initial_state, r.hotbar_slot) for r in requests])
        self.assertIn(f"{DISCOVERED}position={target} state_id=519", output)
        self.assertIn("source=chunk-data", output)

    def test_takes_the_nearest_solid_update_on_the_ray(self) -> None:
        updates = (solid((1, 65, 2)), solid((0, 65, 4)), solid((0, 65, 3)))
        _report, requests, output = self.run_break(air_login(*updates), self.breaking())
        self.assertEqual([(0, 65, 3)], [request.position for request in requests])
        self.assertIn("ray_entry_distance=2.500000 candidate_update_count=2 source=block-update", output)

    def prepared_breaking(self, position: packets.BlockPos) -> Session:
        return Session(require_fixed_spawn=False, action=Break(Auto(prepared=prepared_cell(position))))

    def test_a_prepared_cell_beats_a_nearer_chunk_data_candidate(self) -> None:
        # Chunk Data holds a nearer Glass-like candidate. The server prepared the cell behind it.
        incoming = login_frames(solid((0, 65, 4)), chunks=chunks_with((0, 65, 3), 519))
        _report, requests, output = self.run_break(incoming, self.prepared_breaking((0, 65, 4)))
        self.assertEqual([(0, 65, 4)], [request.position for request in requests])
        self.assertIn("source=server-prepared-glass-baseline", output)

    def test_a_prepared_cell_beats_a_nearer_block_update_decoy(self) -> None:
        # The prepared Glass is the farther chunk entry; the nearer decoy is a later block update.
        incoming = login_frames(solid((0, 65, 3)), chunks=chunks_with((0, 65, 5), 519))
        _report, requests, _output = self.run_break(incoming, self.prepared_breaking((0, 65, 5)))
        self.assertEqual([(0, 65, 5)], [request.position for request in requests])

    def test_off_ray_updates_do_not_fill_the_observation_buffer(self) -> None:
        noise = b"".join(solid((100 + index, 65, 2)) for index in range(1200))
        _report, requests, _output = self.run_break(air_login() + noise + solid((0, 65, 3)), self.breaking())
        self.assertEqual([(0, 65, 3)], [request.position for request in requests])

    def test_the_forward_target_follows_the_latest_position_and_rotation(self) -> None:
        moved = position_sync((8.5, 64.0, 0.5), (0.0, 0.0), teleport=2)
        incoming = air_login(position_sync(), moved) + solid((8, 65, 1))
        incoming = incoming.replace(position_sync() + KEEP_ALIVE, moved + KEEP_ALIVE)
        _report, requests, _output = self.run_break(incoming, self.breaking())
        self.assertEqual([(8, 65, 1)], [request.position for request in requests])
        chosen = Session(require_fixed_spawn=False, action=Break(Auto(forward=True)))
        _report, requests, _output = self.run_break(air_login() + solid((0, 65, 2)), chosen)
        self.assertEqual([(0, 65, 2)], [request.position for request in requests])

    def test_a_sequential_break_follows_the_ray_into_the_exit_cell(self) -> None:
        primary, secondary = (0, 65, 3), (0, 65, 4)

        def first_sees_the_second(request: actions.BreakRequest) -> actions.BreakOutcome:
            extra = {cell: [update(cell, 519)] for cell in request.additional_positions}
            return actions.BreakOutcome({}, 3, additional_updates=extra, final_state=0)

        report, requests, output = self.run_break(
            air_login() + solid(primary) + solid(secondary),
            self.breaking(second=AdjacentSecond()),
            outcomes=first_sees_the_second,
        )
        self.assertEqual([primary, secondary], [request.position for request in requests])
        self.assertEqual([1, 4], [request.sequence_start for request in requests])
        self.assertEqual((secondary,), requests[0].additional_positions)
        self.assertEqual(2, len(report["playerActions"]))
        self.assertIn("M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK actions=2", output)

    def test_the_java_fallback_breaks_the_replacement_at_the_same_cell(self) -> None:
        target = (0, 65, 3)
        with mock.patch.object(session, "wait_for_state_transition", return_value=[update(target, 2091)]):
            report, requests, output = self.run_break(
                air_login() + solid(target),
                self.breaking(hotbar_slot=0, second=options.SameCellSecond()),
            )
        self.assertEqual([(target, 519), (target, 2091)], [(r.position, r.initial_state) for r in requests])
        self.assertEqual([0, 0], [request.hotbar_slot for request in requests])
        self.assertEqual("minecraft:gold_block", requests[1].initial_block_id)
        self.assertEqual(2091, report["fallbackBaselineUpdates"][0]["stateId"])
        self.assertIn("M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_OK actions=2", output)

    def test_dimension_travel_discards_the_old_targets(self) -> None:
        end_target, end_second = (0, 65, 4), (0, 65, 5)
        frames = [
            SET_COMPRESSION,
            compressed(2),
            compressed(40),
            position_sync(teleport=1),
            solid((0, 65, 2)),
            solid((0, 65, 3)),
            respawn("minecraft:the_nether"),
            position_sync(teleport=2),
            solid((0, 65, 3)),
            solid((0, 65, 4)),
            respawn("minecraft:the_end"),
            position_sync(teleport=3),
            *chunks_with(end_target, 519, "minecraft:the_end"),
            solid(end_target),
            solid(end_second),
            KEEP_ALIVE,
        ]

        def first_sees_the_second(request: actions.BreakRequest) -> actions.BreakOutcome:
            extra = {cell: [update(cell, 519)] for cell in request.additional_positions}
            return actions.BreakOutcome({}, 3, additional_updates=extra, final_state=0)

        chosen = Session(
            require_fixed_spawn=False,
            expect_travel=True,
            dimension="minecraft:the_end",
            action=Break(Auto(), second=AdjacentSecond()),
        )
        report, requests, output = self.run_break(b"".join(frames), chosen, outcomes=first_sees_the_second)
        self.assertEqual(["minecraft:the_nether", "minecraft:the_end"], report["respawnDimensions"])
        self.assertEqual([end_target, end_second], [request.position for request in requests])
        self.assertEqual(1, output.count(DISCOVERED))

    def test_an_unexpected_travel_order_fails(self) -> None:
        with self.assertRaisesRegex(ValueError, "admitted travel sequence"):
            run_login(login_frames(respawn("minecraft:the_end")), Session(expect_travel=True))


class EndToEndActionTest(unittest.TestCase):
    def test_hooks_run_before_a_real_break_on_the_session_socket(self) -> None:
        target = (0, 65, 2)
        aimed: list[packets.BlockPos] = []
        result = b"".join(compressed(6, wire.encode_varint(sequence)) for sequence in (2, 3)) + solid(target, 0)
        hooks = Hooks(before_break=lambda _conn, position, _spawn: aimed.append(position))
        chosen = Session(require_fixed_spawn=False, action=Break(target))
        with mock.patch.object(actions, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.0):
            report, _sock, _output = run_login(login_frames(solid(target)) + result, chosen, hooks)
        self.assertEqual([target], aimed)
        self.assertEqual(0, report["playerAction"]["finalStateId"])

    def test_places_stone_against_the_spawn_view_target(self) -> None:
        support, placed = (0, 65, 1), (0, 66, 1)
        incoming = air_login() + compressed_frame(inventory_body((5, 1))) + solid(support, 20)
        incoming += compressed(6, b"\x01") + solid(placed, 30) + compressed(17, b"\x00\x04\x00\x24\x00")
        chosen = Session(
            require_fixed_spawn=False,
            inventory=packets.ExactItem(19, 5, 1),
            action=options.Place(Auto(), 30, 17),
        )
        report, _sock, output = run_login(incoming, chosen)
        self.assertEqual(list(placed), report["playerAction"]["target"])
        self.assertEqual(2, len(report["inventoryUpdates"]))
        self.assertIn("INVENTORY_SLOT_UPDATE_RECEIVED packet_id=17", output)

    def test_queue_overflow_then_holds_until_the_server_closes(self) -> None:
        for overflow, marker in (
            (options.FrameOverflow(4), "OVERFLOW_BURST_SENT packets=4"),
            (options.ByteOverflow(14, 4 * 1024 * 1024), "BYTE_OVERFLOW_BURST_SENT player_action_packets=1"),
        ):
            chosen = Session(require_fixed_spawn=False, action=overflow, hold=options.UntilDisconnect())
            _report, _sock, output = run_login(login_frames(), chosen)
            self.assertIn(marker, output)
            self.assertIn("M3_FAILURE_CLIENT_DISCONNECTED after_login=true", output)

    def test_the_timed_hold_runs_only_after_validation(self) -> None:
        chosen = Session(require_fixed_spawn=False, hold=options.ForSeconds(8))
        with mock.patch.object(session, "hold_open_and_answer_keepalives", return_value=(1, 0)) as hold:
            _report, _sock, output = run_login(login_frames(), chosen)
        self.assertEqual(8, hold.call_args.args[1])
        self.assertIn("M3_CLIENT_HOLD_OPEN_COMPLETE", output)


class HoldTest(unittest.TestCase):
    def test_answers_keep_alives_until_the_server_closes(self) -> None:
        conn = connection(plain(35, b"m3-live!") + plain(9))
        session.wait_for_server_close(conn, 5)
        self.assertEqual([(18, b"m3-live!")], sent_packets(fake(conn)))
        with self.assertRaisesRegex(TimeoutError, "did not close"):
            session.wait_for_server_close(connection(when_empty=TimeoutError), 0.05)

    def test_a_bounded_hold_does_not_extend_its_deadline(self) -> None:
        conn = connection(plain(35, b"m3-live!") + plain(9, struct.pack(">i", 1)))
        with mock.patch("time.monotonic", side_effect=[0.0, 0.0, 0.25, 0.5]):
            self.assertEqual((1, 1), session.hold_open_and_answer_keepalives(conn, 0.5))
        self.assertEqual([0.5, 0.25], fake(conn).timeouts)
        with self.assertRaisesRegex(ConnectionError, "during its bounded hold"):
            session.hold_open_and_answer_keepalives(connection(ack(1)), 5)
        self.assertEqual(body(6, b"\x01"), ack(1)[1:])


if __name__ == "__main__":
    unittest.main()

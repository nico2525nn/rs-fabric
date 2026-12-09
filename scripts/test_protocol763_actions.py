"""Block break, placement and their fault profiles against scripted sockets."""

import io
import tempfile
import unittest
from collections.abc import Callable
from contextlib import redirect_stdout
from pathlib import Path
from typing import Any
from unittest import mock

from protocol763 import actions, options, packets, wire
from protocol763_fixtures import (
    SPAWN,
    FakeSocket,
    ack,
    body,
    break_request,
    connection,
    fake,
    inventory_body,
    plain,
    run_break,
    sent_actions,
    sent_packets,
    update,
    update_body,
)

TARGET = (0, 65, 2)
NEXT = (0, 65, 3)
AIR = wire.packet(update_body(TARGET, 0))
ABORT, START, STOP = 1, 0, 2


class Barriers:
    """Writes a runner-side barrier file as soon as its condition holds."""

    def __init__(self, directory: str) -> None:
        self.root = Path(directory)
        self.rules: list[tuple[Path, str, Callable[[], bool]]] = []

    def __truediv__(self, name: str) -> Path:
        return self.root / name

    def write_when(self, path: Path, word: str, condition: Callable[[], bool]) -> None:
        self.rules.append((path, word, condition))

    def patched(self) -> Any:
        original = Path.exists

        def exists(path: Path) -> bool:
            for target, word, condition in self.rules:
                if path == target and not original(path) and condition():
                    path.write_text(f"{word}\n", encoding="ascii")
            return original(path)

        return mock.patch.object(Path, "exists", exists)


class BreakTest(unittest.TestCase):
    def test_requires_start_and_stop_acks_and_the_air_update(self) -> None:
        conn = connection(ack(2) + ack(3) + AIR)
        outcome, output = run_break(conn, break_request(hotbar_slot=1))
        report = outcome.report
        self.assertEqual([2, 3], report["acknowledgedSequences"])
        self.assertEqual((2, 3), (report["startSequence"], report["stopSequence"]))
        self.assertEqual((95, 0, 3), (report["expectedInitialStateId"], report["finalStateId"], outcome.packets))
        self.assertTrue(report["glassUpdateObserved"])
        self.assertEqual((40, b"\x00\x01"), sent_packets(fake(conn))[0])
        self.assertEqual([(ABORT, 1), (START, 2), (STOP, 3)], sent_actions(fake(conn)))
        self.assertIn("M3_CLIENT_HOTBAR_SLOT_SELECTED slot=1 packet_id=40 exact_protocol=true", output)
        self.assertIn("M3_PLAYER_BLOCK_BREAK_OK position=(0, 65, 2) glass_update=True initial_state_id=95", output)

    def test_answers_keep_alives_while_breaking(self) -> None:
        conn = connection(plain(35, (-2).to_bytes(8, "big", signed=True)) + ack(2) + ack(3) + AIR)
        outcome, _output = run_break(conn, break_request())
        keep_alives = outcome.report["keepAliveResponses"]
        assert isinstance(keep_alives, list)
        self.assertEqual([-2], [entry["id"] for entry in keep_alives])
        self.assertIn(18, [packet_id for packet_id, _payload in sent_packets(fake(conn))])

    def test_an_abort_handoff_sends_a_matched_pair_before_the_committed_break(self) -> None:
        conn = connection(b"".join(map(ack, (2, 3, 4, 5))) + AIR)
        outcome, output = run_break(conn, break_request(end=options.AbortHandoff()))
        report = outcome.report
        self.assertEqual((2, 3), (report["canceledStartSequence"], report["canceledAbortSequence"]))
        self.assertEqual([2, 3, 4, 5], report["acknowledgedSequences"])
        self.assertEqual([(ABORT, 1), (START, 2), (ABORT, 3), (START, 4), (STOP, 5)], sent_actions(fake(conn)))
        self.assertIn("acknowledged_abort_handoff=True", output)

    def test_a_duplicate_start_is_rejected_before_the_target_changes(self) -> None:
        conn = connection(ack(1))
        outcome, output = run_break(conn, break_request(end=options.RejectDuplicateStart()))
        self.assertTrue(outcome.report["duplicateStartRejected"])
        self.assertEqual([1], outcome.report["acknowledgedSequences"])
        starts = [conn.encode(29, packets.player_action_payload(START, TARGET, 1, sequence)) for sequence in (1, 2)]
        self.assertEqual([b"".join(starts)], fake(conn).sent)
        self.assertIn("coalesced_write=true", output)

    def test_a_duplicate_start_must_neither_be_acknowledged_nor_applied(self) -> None:
        request = break_request(end=options.RejectDuplicateStart(), timeout=0.05)
        for incoming, message in ((ack(2), "acknowledged the duplicate"), (AIR, "changed the prepared")):
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                run_break(connection(incoming), request)
        with self.assertRaisesRegex(TimeoutError, "was not rejected"):
            run_break(connection(when_empty=TimeoutError), request)

    def test_can_close_the_client_after_stop(self) -> None:
        conn = connection(when_empty=TimeoutError)
        outcome, output = run_break(conn, break_request(end=options.DisconnectAfterStop(1)))
        self.assertTrue(outcome.report["clientInitiatedDisconnect"])
        self.assertTrue(outcome.abrupt_disconnect)
        self.assertTrue(fake(conn).closed)
        self.assertEqual(3, len(fake(conn).sent))
        self.assertIn("M3_PLAYER_BLOCK_BREAK_CLIENT_DISCONNECT_AFTER_STOP ", output)

    def test_accepts_the_exact_inventory_packet_after_stop_once(self) -> None:
        stack = wire.packet(inventory_body((5, 1)))
        request = break_request(inventory=packets.ExactItem(19, 5, 1))
        outcome, _output = run_break(connection(ack(2) + ack(3) + AIR + stack), request)
        self.assertEqual(1, len(outcome.inventory_updates))
        with self.assertRaisesRegex(ValueError, "more than once"):
            run_break(connection(stack + stack), request)

    def test_a_second_break_uses_its_own_sequence_range(self) -> None:
        outcome, output = run_break(connection(ack(5) + ack(6) + AIR), break_request(sequence_start=4))
        self.assertEqual([5, 6], outcome.report["acknowledgedSequences"])
        self.assertIn("sequence_start=4 sequence_end=6 ack_sequences=5,6", output)

    def test_collects_updates_of_the_additional_cell(self) -> None:
        conn = connection(ack(2) + ack(3) + wire.packet(update_body(NEXT, 519)) + AIR)
        outcome, _output = run_break(conn, break_request(additional_positions=(NEXT,)))
        self.assertEqual([update(NEXT, 519)], outcome.additional_updates[NEXT])

    def test_accepts_the_exact_fabric_callback_result_state(self) -> None:
        conn = connection(ack(2) + ack(3) + wire.packet(update_body(TARGET, 1729)))
        outcome, output = run_break(conn, break_request(final_state=1729))
        self.assertEqual(1729, outcome.final_state)
        self.assertIn("air_update=False final_state_id=1729", output)

    def test_reports_an_expected_server_halt_after_start_and_stop(self) -> None:
        conn = connection()
        outcome, output = run_break(conn, break_request(end=options.AbruptDisconnect(), final_state=1729))
        self.assertTrue(outcome.abrupt_disconnect)
        self.assertTrue(outcome.report["stopSent"])
        self.assertNotIn("finalStateId", outcome.report)
        self.assertEqual(3, len(fake(conn).sent))
        self.assertIn("M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT", output)

    def test_a_handoff_failure_waits_for_the_server_disconnect(self) -> None:
        outcome, output = run_break(connection(ack(2)), break_request(end=options.HandoffFailureDisconnect()))
        self.assertTrue(outcome.handoff_failure_disconnect)
        self.assertIn("RS_FABRIC_M3_PLAYER_BLOCK_BREAK_HANDOFF_FAILURE_DISCONNECT", output)
        self.assertIn("start_ack=True stop_ack=False", output)
        request = break_request(end=options.HandoffFailureDisconnect(), timeout=0.05)
        with self.assertRaisesRegex(TimeoutError, "both START and STOP"):
            run_break(connection(when_empty=TimeoutError), request)

    def test_rejects_a_halt_the_profile_does_not_expect(self) -> None:
        with self.assertRaisesRegex(EOFError, "closed after"):
            run_break(connection(), break_request())

    def test_rejects_an_unprepared_or_unreachable_target_before_sending(self) -> None:
        cases: tuple[tuple[dict[str, Any], str], ...] = (
            ({"position": (0, 65, 20)}, "six-block server reach"),
            ({"initial_updates": []}, "as its last target update"),
            ({"initial_updates": [update(TARGET, 95), update(TARGET, 0)]}, "as its last target update"),
            ({"initial_state": 0}, "non-air initial"),
            ({"final_state": -1}, "bounded protocol range"),
            ({"sequence_start": 0}, "sequence start"),
            ({"additional_positions": (TARGET,)}, "distinct integer block positions"),
        )
        for overrides, message in cases:
            with self.subTest(overrides=overrides), self.assertRaisesRegex(ValueError, message):
                break_request(**overrides)

    def test_an_air_update_before_stop_cannot_complete_the_break(self) -> None:
        now = [0.0]

        def tick() -> None:
            now[0] += 0.1

        conn = wire.Connection(FakeSocket(AIR + ack(1) + ack(2) + ack(3), on_recv=tick, when_empty=TimeoutError))
        with (
            mock.patch.object(actions, "M3_SURVIVAL_GLASS_BREAK_DELAY_SECONDS", 0.15),
            mock.patch("time.monotonic", lambda: now[0]),
            self.assertRaisesRegex(TimeoutError, "expected final Block Update after STOP") as error,
            redirect_stdout(io.StringIO()),
        ):
            actions.perform_block_break(conn, break_request(timeout=2))
        self.assertIn("packet_ids={10: 1, 6: 3}", str(error.exception))
        self.assertIn("other_post_stop_block_updates=[]", str(error.exception))


class BarrierTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.barriers = Barriers(directory.name)

    def start_barrier(self, condition: Callable[[], bool] = lambda: True) -> options.Barrier:
        barrier = options.Barrier(self.barriers / "ready", self.barriers / "release")
        self.barriers.write_when(barrier.release, "release", lambda: barrier.ready.is_file() and condition())
        return barrier

    def run_with(self, conn: wire.Connection, **overrides: Any) -> tuple[actions.BreakOutcome, str]:
        sock = fake(conn)

        def readable(*_args: object) -> tuple[list[FakeSocket], list[None], list[None]]:
            return ([sock] if sock.incoming and not self.release_pending else []), [], []

        self.release_pending = overrides.pop("hold_input", False)
        with self.barriers.patched(), mock.patch("select.select", readable):
            return run_break(conn, break_request(**overrides))

    def test_start_waits_for_release_while_answering_keep_alives_and_teleports(self) -> None:
        sync = plain(60, bytes(33) + b"\x07")
        conn = connection(plain(35, b"barrier!") + sync, when_empty=TimeoutError)
        barrier = self.start_barrier(lambda: len(fake(conn).sent) >= 2)
        with self.assertRaises(TimeoutError):
            self.run_with(conn, start_barrier=barrier, timeout=0.05)
        self.assertEqual([(18, b"barrier!"), (0, b"\x07")], sent_packets(fake(conn))[:2])
        self.assertEqual("ready\n", barrier.ready.read_text(encoding="ascii"))

    def test_a_target_change_or_disconnect_at_the_barrier_fails(self) -> None:
        for number, (incoming, error, message) in enumerate((
            (AIR, ValueError, "target changed before"),
            (plain(26), ConnectionError, "sent Disconnect"),
            (b"", TimeoutError, "was not released"),
        )):  # fmt: skip
            barrier = options.Barrier(self.barriers / f"ready{number}", self.barriers / f"never{number}")
            with self.subTest(message=message), self.assertRaisesRegex(error, message):
                self.run_with(connection(incoming), start_barrier=barrier, timeout=0.05)

    def test_a_release_file_that_vanishes_is_an_error(self) -> None:
        barrier = options.Barrier(self.barriers / "ready", self.barriers / "release")
        request = break_request(start_barrier=barrier, timeout=0.05)
        original = Path.exists
        seen_once = iter([True])  # present when the wait loop looks, gone when it is read back

        def exists(path: Path) -> bool:
            return next(seen_once, False) if path == barrier.release else original(path)

        with (
            mock.patch.object(Path, "exists", exists),
            mock.patch("select.select", return_value=([], [], [])),
            self.assertRaisesRegex(ValueError, "must be a valid regular file"),
        ):
            run_break(connection(), request)

    def test_stop_waits_for_its_release(self) -> None:
        conn = connection(ack(2) + ack(3) + AIR, when_empty=TimeoutError)
        barrier = options.Barrier(self.barriers / "stop-ready", self.barriers / "stop-release")
        self.barriers.write_when(barrier.release, "release", barrier.ready.is_file)
        _outcome, output = self.run_with(conn, stop_barrier=barrier)
        self.assertEqual([ABORT, START, STOP], [action for action, _sequence in sent_actions(fake(conn))])
        ready = output.index("M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_READY ")
        self.assertLess(ready, output.index("M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_RELEASED "))

    def test_an_abort_waits_for_java_consumption_and_both_acks(self) -> None:
        end = options.AbortBarrier(self.barriers / "abort-release", self.barriers / "abort-consumed")
        barrier = self.start_barrier()
        self.barriers.write_when(end.release, "release", barrier.release.is_file)
        self.barriers.write_when(end.consumed, "consumed", end.release.is_file)
        conn = connection(ack(2) + ack(3), when_empty=TimeoutError)
        outcome, output = self.run_with(conn, start_barrier=barrier, end=end, hold_input=True)
        self.assertTrue(outcome.report["abortConsumed"])
        self.assertFalse(outcome.report["stopSent"])
        self.assertEqual([(ABORT, 1), (START, 2), (ABORT, 3)], sent_actions(fake(conn)))
        self.assertIn("M3_PLAYER_BLOCK_BREAK_ABORT_SENT ", output)
        self.assertIn("M3_PLAYER_BLOCK_BREAK_ABORT_CONSUMED_AND_PROMOTED ", output)

    def test_an_overlapping_start_withholds_stop_until_the_server_closes(self) -> None:
        conn = connection()
        outcome, output = self.run_with(conn, start_barrier=self.start_barrier(), end=options.DisconnectBeforeStop())
        self.assertTrue(outcome.report["targetUnchanged"])
        self.assertFalse(outcome.report["stopSent"])
        self.assertEqual([(ABORT, 1), (START, 2)], sent_actions(fake(conn)))
        self.assertIn("M3_PLAYER_BLOCK_BREAK_OVERLAP_FAIL_CLOSED_BEFORE_STOP ", output)

    def test_an_overlapping_start_must_not_change_the_target(self) -> None:
        with self.assertRaisesRegex(ValueError, "changed its target before STOP"):
            self.run_with(
                connection(AIR),
                start_barrier=self.start_barrier(),
                end=options.DisconnectBeforeStop(),
                hold_input=True,
            )

    def test_barrier_files_must_be_distinct_and_new(self) -> None:
        used = self.barriers / "used"
        used.write_text("release\n", encoding="ascii")
        for barrier in (options.Barrier(used, self.barriers / "r"), options.Barrier(used / "a", used / "a")):
            with self.subTest(barrier=barrier), self.assertRaisesRegex(ValueError, "distinct and new"):
                break_request(start_barrier=barrier)


class FallbackWaitTest(unittest.TestCase):
    def wait(self, conn: wire.Connection, timeout: float = 5) -> list[packets.BlockUpdate]:
        with redirect_stdout(io.StringIO()):
            return actions.wait_for_state_transition(conn, actions.StateWait(TARGET, 95, timeout))

    def test_waits_for_a_different_solid_state_and_keeps_the_session_alive(self) -> None:
        replacement = wire.packet(update_body(TARGET, 2091))
        conn = connection(plain(35, bytes(8)) + AIR + replacement)
        self.assertEqual([0, 2091], [entry["stateId"] for entry in self.wait(conn)])
        self.assertEqual(18, sent_packets(fake(conn))[0][0])

    def test_times_out_without_a_replacement(self) -> None:
        with self.assertRaisesRegex(TimeoutError, "different non-Air state"):
            self.wait(connection(AIR, when_empty=TimeoutError), 0.05)


class PlacementTest(unittest.TestCase):
    support = (0, 63, 0)

    def request(self, *, await_disconnect: bool = False, **overrides: Any) -> actions.PlaceRequest:
        place = options.Place(self.support, 30, 17, await_disconnect=await_disconnect)
        values: dict[str, Any] = {
            "support": self.support,
            "spawn": SPAWN,
            "initial_updates": [update(self.support, 20)],
            "initial_inventory": [{"itemId": 5, "itemCount": 1}],
            "stone": packets.ExactItem(19, 5, 1),
            "timeout": 0.1,
        }
        return actions.PlaceRequest(place, **{**values, **overrides})

    def place(self, conn: wire.Connection, request: actions.PlaceRequest) -> wire.Report:
        with redirect_stdout(io.StringIO()):
            return actions.perform_block_placement(conn, request)

    def test_needs_the_ack_the_stone_update_and_the_consumed_slot(self) -> None:
        emptied = plain(17, b"\x00\x04\x00\x24\x00")
        stone = wire.packet(update_body((0, 64, 0), 30))
        conn = connection(plain(35, bytes(8)) + ack(1) + stone + emptied)
        report = self.place(conn, self.request())
        self.assertEqual(([0, 64, 0], [1]), (report["target"], report["acknowledgedSequences"]))
        self.assertEqual(49, sent_packets(fake(conn))[0][0])
        for incoming, message in (
            (stone + emptied, "sequence acknowledgement"),
            (ack(1) + emptied, "placed Stone Block Update"),
            (ack(1) + stone, "empty selected-hotbar inventory"),
        ):
            with self.subTest(message=message), self.assertRaisesRegex(TimeoutError, message):
                self.place(connection(incoming, when_empty=TimeoutError), self.request(timeout=0.05))

    def test_the_crash_profile_requires_a_disconnect_before_any_receipt(self) -> None:
        report = self.place(connection(), self.request(await_disconnect=True))
        self.assertTrue(report["crashDisconnectObserved"])
        with self.assertRaisesRegex(EOFError, "closed after"):
            self.place(connection(), self.request())
        for incoming, message in (
            (plain(6), "durability-gated action or inventory"),
            (plain(17), "durability-gated action or inventory"),
            (wire.packet(inventory_body()), "InventoryS2CPacket"),
            (wire.packet(update_body((0, 64, 0), 30)), "target Block Update"),
        ):
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                self.place(connection(incoming), self.request(await_disconnect=True))
        with self.assertRaisesRegex(TimeoutError, "did not observe the forced"):
            self.place(connection(when_empty=TimeoutError), self.request(await_disconnect=True))

    def test_requires_the_prepared_support_and_stone(self) -> None:
        cases: tuple[tuple[dict[str, Any], str], ...] = (
            ({"initial_inventory": []}, "exactly one Stone"),
            ({"initial_updates": []}, "placement support"),
            ({"support": (0, 63, 20)}, "server reach"),
        )
        for overrides, message in cases:
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                self.request(**overrides)


class OverflowTest(unittest.TestCase):
    def test_byte_overflow_frames_cross_only_the_byte_bound(self) -> None:
        limit = 4 * 1024 * 1024
        frames = options.ByteOverflow(14, limit).frames()
        self.assertEqual(wire.packet(body(29, packets.player_action_payload(1, (0, 80, 0), 1, 1))), frames[0])
        self.assertEqual(1, len(set(frames[1:])))
        self.assertGreater(sum(map(len, frames)), limit)
        self.assertLessEqual(sum(map(len, frames[:-1])), limit)
        self.assertLess(len(frames), options.M3_QUEUE_MAX_FRAMES)
        for packet_id, byte_limit in ((-1, limit), (14, 0), (14, 128 * 1024 * 1024 + 1)):
            with self.subTest(byte_limit=byte_limit), self.assertRaises(ValueError):
                options.ByteOverflow(packet_id, byte_limit)


if __name__ == "__main__":
    unittest.main()

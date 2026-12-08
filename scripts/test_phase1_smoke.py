"""The phase1-smoke.py command line: flags become one typed session, or are refused."""

import io
import json
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

from protocol763 import cli, options, packets, wire

BREAK = "--m3-break-block auto --m3-break-block-state-id auto"
FIXED_BREAK = "--m3-break-block 0,65,2 --m3-break-block-state-id 95"
ADJACENT = f"{BREAK} --m3-break-second-block-forward"
SAME_CELL = f"{BREAK} --m3-break-same-block-after-java-update"
ITEM = "--expect-inventory-packet-id 19 --expect-inventory-item-id 5 --expect-inventory-item-count 1"
PLACE = f"--m3-place-block auto --m3-place-final-state-id 1 --m3-place-slot-update-packet-id 17 {ITEM}"
BARRIER = "--m3-break-ready-file ready --m3-break-release-file release"
STOP_BARRIER = "--m3-break-stop-ready-file stop-ready --m3-break-stop-release-file stop-release"
SECOND_STOP = "--m3-break-second-action-stop-ready-file a --m3-break-second-action-stop-release-file b"
ABORT = f"{BARRIER} --m3-break-abort-release-file abort --m3-break-abort-consumed-file consumed"
HOLD = "--hold-open-until-disconnect"


def parse(arguments: str) -> options.Session:
    return cli.session_from_args(cli.build_parser().parse_args(arguments.split()))


class SessionTest(unittest.TestCase):
    def test_defaults_are_the_rust_only_smoke(self) -> None:
        self.assertEqual(options.Session(), parse(""))
        self.assertEqual(options.Session(), parse("--m3-place-face north"))
        budget = parse("--fabric-server-budget --allow-variable-spawn --allow-uncompressed")
        self.assertEqual(wire.FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT, budget.max_response_packet_count)
        self.assertFalse(budget.require_fixed_spawn)
        self.assertTrue(budget.allow_uncompressed)

    def test_every_way_to_end_the_first_break(self) -> None:
        cases: tuple[tuple[str, options.FirstEnd], ...] = (
            ("", options.Complete()),
            ("--m3-break-reject-duplicate-start", options.RejectDuplicateStart()),
            ("--m3-break-acknowledged-abort-handoff", options.AbortHandoff()),
            (ABORT, options.AbortBarrier(Path("abort"), Path("consumed"))),
            (f"{BARRIER} --m3-break-expect-disconnect-before-stop", options.DisconnectBeforeStop()),
            ("--m3-break-allow-abrupt-disconnect", options.AbruptDisconnect()),
            ("--m3-break-disconnect-after-stop-ms 5", options.DisconnectAfterStop(5)),
        )
        for arguments, end in cases:
            with self.subTest(end=end):
                action = parse(f"{FIXED_BREAK} {arguments}").action
                assert isinstance(action, options.Break)
                self.assertEqual(end, action.end)

    def test_second_actions_carry_their_own_options(self) -> None:
        wait = "--m3-break-second-action-wait-file w --m3-break-second-action-wait-for-replan"
        failure = "--m3-break-second-block-allow-handoff-failure-disconnect"
        action = parse(f"{ADJACENT} {wait} {SECOND_STOP} {failure}").action
        assert isinstance(action, options.Break)
        self.assertEqual(
            options.AdjacentSecond(
                options.SecondWait(Path("w"), for_replan=True),
                options.Barrier(Path("a"), Path("b")),
                options.HandoffFailureDisconnect(),
            ),
            action.second,
        )
        crash = parse(f"{SAME_CELL} --m3-break-fallback-second-action-allow-abrupt-disconnect").action
        assert isinstance(crash, options.Break)
        self.assertEqual(options.SameCellSecond(options.AbruptDisconnect()), crash.second)

    def test_expectations_and_other_actions(self) -> None:
        chosen = parse(
            "--expect-block-update 1,2,3 --expect-second-block-update 4,5,6 --expect-block-in-chunk -1,2,3:4 "
            "--expect-second-block-in-chunk 5,2,3:0 --expect-additional-block-in-chunk 9,2,3:7 "
            "--m3-player-action-dimension minecraft:the_end --hold-open-seconds 2 "
            "--expect-respawn-dimensions minecraft:the_nether minecraft:the_end"
        )
        self.assertEqual(((1, 2, 3), (4, 5, 6)), (chosen.block_update, chosen.second_block_update))
        self.assertEqual([4, 0, 7], [state.state_id for state in chosen.chunk_states])
        self.assertEqual((options.ForSeconds(2.0), True), (chosen.hold, chosen.expect_travel))
        place = parse(PLACE)
        self.assertEqual(options.Place(options.Auto(), 1, 17), place.action)
        self.assertEqual(packets.ExactItem(19, 5, 1), place.inventory)
        after = parse(f"{BREAK} {ITEM} --expect-inventory-after-m3-break --m3-select-hotbar-slot 0")
        assert isinstance(after.action, options.Break)
        self.assertEqual((None, packets.ExactItem(19, 5, 1)), (after.inventory, after.action.inventory_after))
        empty = parse("--expect-empty-inventory-packet-id 19")
        self.assertEqual(packets.AllEmpty(19), empty.inventory)
        frames = parse(f"--m3-queue-overflow-packet-count 4 {HOLD}")
        self.assertEqual(options.FrameOverflow(4), frames.action)
        book = parse(
            f"--m3-queue-overflow-book-update-packet-id 14 --m3-queue-overflow-byte-limit 4194304 {HOLD}"
        )
        self.assertEqual(options.ByteOverflow(14, 4_194_304), book.action)

    def test_refuses_incompatible_or_unbounded_options(self) -> None:
        cases = (
            ("--username bad!name", "offline username"),
            ("--m3-break-final-state-id 1", "requires --m3-break-block"),
            ("--m3-break-block auto", "must be provided together"),
            ("--m3-break-block q --m3-break-block-state-id 1", "x,y,z"),
            ("--m3-break-block auto --m3-break-block-state-id 0", "positive integer or auto"),
            (f"{FIXED_BREAK} --m3-break-block-forward", "requires --m3-break-block auto"),
            (f"{FIXED_BREAK} --m3-break-second-block-forward", "automatic view target"),
            (f"{ADJACENT} --m3-break-block-forward", "cannot be combined"),
            (f"{ADJACENT} --m3-break-same-block-after-java-update", "cannot be combined"),
            (f"{BREAK} --m3-place-block auto", "cannot be combined"),
            (f"{BREAK} {HOLD}", "hold-until-disconnect"),
            (f"{BREAK} --m3-select-hotbar-slot 9", "hotbar slot"),
            (f"{BREAK} --m3-break-final-state-id -1", "bounded protocol range"),
            (f"{BREAK} --m3-break-disconnect-after-stop-ms 0", "between 1 and 30000"),
            (f"{BREAK} --m3-break-ready-file ready", "must be provided together"),
            (f"{BREAK} --m3-break-reject-duplicate-start --m3-break-allow-abrupt-disconnect", "cannot be combined"),
            (f"{ADJACENT} --m3-break-reject-duplicate-start", "cannot be combined"),
            (f"{BREAK} --m3-break-expect-disconnect-before-stop", "requires the ready/release barrier"),
            (f"{ADJACENT} --m3-break-allow-abrupt-disconnect", "isolated block break"),
            (f"{BREAK} {BARRIER} --m3-break-allow-abrupt-disconnect", "isolated block break"),
            (f"{ADJACENT} {STOP_BARRIER}", "isolated block-break action"),
            (f"{BREAK} {BARRIER} --m3-break-reject-duplicate-start", "without same-cell fallback"),
            (f"{SAME_CELL} {BARRIER}", "without same-cell fallback"),
            (f"{BREAK} --m3-break-second-action-wait-file w", "requires --m3-break-second-block-forward"),
            (f"{ADJACENT} --m3-break-second-action-wait-for-replan", "requires --m3-break-second-action-wait-file"),
            (
                f"{ADJACENT} --m3-break-second-action-wait-file w --m3-break-second-action-wait-for-replan",
                "second-action START/STOP barrier files",
            ),
            (
                f"{ADJACENT} --m3-break-fallback-second-action-allow-abrupt-disconnect",
                "requires --m3-break-same-block-after-java-update",
            ),
            (f"{BREAK} --expect-inventory-after-m3-break", "exact expected inventory"),
            (f"{ITEM} --expect-inventory-after-m3-break", "requires --m3-break-block"),
            (f"{ITEM} --expect-empty-inventory-packet-id 19", "cannot be combined"),
            ("--record-empty-inventory-updates", "populated inventory expectation"),
            (f"{FIXED_BREAK} {ITEM} --record-empty-inventory-updates", "M3 player action"),
            ("--expect-inventory-packet-id 19", "must be provided together"),
            ("--m3-place-final-state-id 1", "requires --m3-place-block"),
            ("--m3-place-block auto", "final state ID and slot update"),
            (PLACE.removesuffix(ITEM), "exact initial Stone"),
            (f"{PLACE} --m3-place-await-disconnect --hold-open-seconds 1", "client hold"),
            ("--m3-queue-overflow-packet-count 4", "require --hold-open-until-disconnect"),
            (f"--m3-queue-overflow-packet-count 0 {HOLD}", "between 1 and 1024"),
            (f"{BREAK} --m3-queue-overflow-packet-count 4", "cannot be combined"),
            ("--m3-queue-overflow-byte-limit 4194304", "must be provided together"),
            ("--hold-open-seconds 31", "between zero and 30"),
            (f"--hold-open-seconds 1 {HOLD}", "cannot be combined"),
            ("--expect-block-update x", "x,y,z"),
            ("--expect-second-block-update 1,2,3", "different exact first position"),
            ("--expect-block-in-chunk 1,2,3", "x,y,z:state-ID"),
            ("--expect-second-block-in-chunk 1,2,3:4", "requires --expect-block-in-chunk"),
            ("--expect-block-in-chunk 1,2,3:4 --expect-second-block-in-chunk 1,2,3:4", "distinct block positions"),
            ("--m3-player-action-dimension minecraft:the_nether", "requires --m3-break-block or"),
            ("--expect-respawn-dimensions minecraft:the_end", "restricted to"),
        )
        for arguments, message in cases:
            with self.subTest(arguments=arguments), self.assertRaisesRegex(ValueError, message):
                parse(arguments)


class MainTest(unittest.TestCase):
    def test_writes_the_status_and_login_report(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / "report.json"
            with (
                mock.patch.object(cli, "verify_status", return_value={"version": 1}),
                mock.patch.object(cli, "verify_login_and_chunks", return_value={"spawnPosition": []}) as login,
            ):
                cli.main(["--port", "7", "--username", "Abc", "--report", str(report)])
            self.assertEqual(("127.0.0.1", 7, 12.0), login.call_args.args[:3])
            self.assertEqual("Abc", login.call_args.args[3].username)
            written = json.loads(report.read_text(encoding="utf-8"))
        self.assertEqual({"status": {"version": 1}, "login": {"spawnPosition": []}}, written)

    def test_a_disconnect_during_login_passes_only_a_hold(self) -> None:
        with (
            mock.patch.object(cli, "verify_status", return_value={}),
            mock.patch.object(cli, "verify_login_and_chunks", side_effect=EOFError("closed")),
            redirect_stdout(io.StringIO()) as output,
        ):
            cli.main([HOLD])
            with self.assertRaises(EOFError):
                cli.main([])
        self.assertIn("M3_FAILURE_CLIENT_DISCONNECTED during_login=true", output.getvalue())

    def test_a_refused_combination_exits_before_connecting(self) -> None:
        with (
            mock.patch("socket.create_connection", side_effect=AssertionError("connected")),
            redirect_stderr(io.StringIO()),
            self.assertRaisesRegex(SystemExit, "requires --m3-break-block"),
        ):
            cli.main(["--m3-break-final-state-id", "1"])


if __name__ == "__main__":
    unittest.main()

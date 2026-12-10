"""Command line of the Protocol 763 smoke client (`scripts/phase1-smoke.py`)."""

import argparse
import functools
import json
import re
from collections.abc import Callable, Sequence
from pathlib import Path

from protocol763.hooks import Hooks
from protocol763.options import (
    AbortBarrier,
    AbortHandoff,
    AbruptDisconnect,
    Action,
    AdjacentSecond,
    Auto,
    Barrier,
    Break,
    ByteOverflow,
    ChunkState,
    Complete,
    DisconnectAfterStop,
    DisconnectBeforeStop,
    FirstEnd,
    ForSeconds,
    FrameOverflow,
    HandoffFailureDisconnect,
    Hold,
    Place,
    RejectDuplicateStart,
    SameCellSecond,
    Second,
    SecondWait,
    Session,
    Target,
    UntilDisconnect,
)
from protocol763.prepared import TargetRecord, wait_for_target_record
from protocol763.packets import (
    FACES,
    MINECRAFT_1_20_1_DIMENSION_BOUNDS,
    AllEmpty,
    BlockPos,
    ExactItem,
    InventoryExpectation,
)
from protocol763.session import TRAVEL_DIMENSIONS, verify_login_and_chunks, verify_status
from protocol763.wire import FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT, MAX_RESPONSE_PACKET_COUNT, Report

FLAG, INT, FLOAT, PATH, TEXT = "flag", "int", "float", "path", "text"
VALUE_TYPES: dict[str, type] = {INT: int, FLOAT: float, PATH: Path, TEXT: str}

# Each row is the option name, its value kind and its help text.
OPTIONS: tuple[tuple[str, str, str], ...] = (
    ("--allow-variable-spawn", FLAG, "accept any spawn position"),
    ("--allow-uncompressed", FLAG, "accept a transport that disables compression on both sides"),
    ("--expect-block-update", TEXT, "require a live Block Update at x,y,z, or `auto` for the view target"),
    ("--expect-block-in-chunk", TEXT, "require x,y,z:state-ID in the received chunk palette"),
    ("--expect-second-block-in-chunk", TEXT, "require a second x,y,z:state-ID"),
    ("--expect-second-block-update", TEXT, "also require a live Block Update at a second x,y,z"),
    ("--expect-inventory-packet-id", INT, "clientbound inventory packet ID from the pinned registry"),
    ("--expect-inventory-item-id", INT, "require one persisted item in screen slot 36"),
    ("--expect-inventory-item-count", INT, "count for --expect-inventory-item-id"),
    ("--record-empty-inventory-updates", FLAG, "also record empty syncs for one extra timeout window"),
    ("--expect-empty-inventory-packet-id", INT, "require one empty player-inventory packet during login"),
    ("--expect-inventory-after-m3-break", FLAG, "expect the inventory packet after the break callback"),
    ("--m3-break-block", TEXT, "send a real start/stop break at x,y,z or `auto`"),
    ("--m3-break-prepared-target-file", PATH, "with `auto`: break only the exact cell this server record names"),
    ("--m3-break-prepared-target-timeout", INT, "seconds to wait for that record (1-600)"),
    ("--m3-break-block-state-id", TEXT, "exact initial block-state ID, or `auto`"),
    ("--m3-break-final-state-id", INT, "exact final state after a Fabric callback"),
    ("--m3-select-hotbar-slot", INT, "select this hotbar slot before the break"),
    ("--m3-break-block-forward", FLAG, "target the next block along the view ray"),
    ("--m3-break-ready-file", PATH, "write when the target is ready, then wait for the release file"),
    ("--m3-break-release-file", PATH, "release the synchronized break"),
    ("--m3-break-stop-ready-file", PATH, "write after START, before STOP"),
    ("--m3-break-stop-release-file", PATH, "wait for this before STOP"),
    ("--m3-break-abort-release-file", PATH, "release a matched ABORT after START"),
    ("--m3-break-abort-consumed-file", PATH, "wait until Java consumed the ABORT"),
    ("--m3-break-expect-disconnect-before-stop", FLAG, "withhold STOP and require a fail-closed disconnect"),
    ("--m3-break-reject-duplicate-start", FLAG, "send START twice and require a closed session"),
    ("--m3-break-acknowledged-abort-handoff", FLAG, "send a matched START/ABORT before the break"),
    ("--m3-break-allow-abrupt-disconnect", FLAG, "accept a server close after START and STOP"),
    ("--m3-break-disconnect-after-stop-ms", INT, "close the client this long after STOP"),
    ("--m3-break-second-block-forward", FLAG, "then break the adjacent block along the view ray"),
    ("--m3-break-second-action-wait-file", PATH, "wait for this empty file before the second break"),
    ("--m3-break-second-action-wait-for-replan", FLAG, "register the listener while the second START pends"),
    ("--m3-break-second-action-stop-ready-file", PATH, "write after the second START"),
    ("--m3-break-second-action-stop-release-file", PATH, "wait for this before the second STOP"),
    ("--m3-break-second-block-allow-handoff-failure-disconnect", FLAG, "accept a fenced second break"),
    ("--m3-break-same-block-after-java-update", FLAG, "then break the Java-owned replacement"),
    ("--m3-break-fallback-second-action-allow-abrupt-disconnect", FLAG, "accept a crash on that second break"),
    ("--m3-place-block", TEXT, "place against a support at x,y,z or `auto`"),
    ("--m3-place-final-state-id", INT, "exact state expected after placement"),
    ("--m3-place-slot-update-packet-id", INT, "clientbound ScreenHandlerSlotUpdate packet ID"),
    ("--m3-place-await-disconnect", FLAG, "require a crash before any placement receipt"),
    ("--fabric-server-budget", FLAG, "allow 65536 packets for a real vanilla Fabric server"),
    ("--hold-open-until-disconnect", FLAG, "hold the play session until the server closes it"),
    ("--m3-queue-overflow-packet-count", INT, "coalesce this many Player Actions into one write"),
    ("--m3-queue-overflow-book-update-packet-id", INT, "Book Update packet ID for the byte-limit probe"),
    ("--m3-queue-overflow-byte-limit", INT, "advertised queue byte limit for that probe"),
)

# Each option is meaningless, and therefore refused, without the one it names.
REQUIRES: dict[str, str] = {
    **dict.fromkeys(
        (
            "m3_break_block_state_id",
            "m3_break_final_state_id",
            "m3_select_hotbar_slot",
            "m3_break_block_forward",
            "m3_break_ready_file",
            "m3_break_stop_ready_file",
            "m3_break_abort_release_file",
            "m3_break_expect_disconnect_before_stop",
            "m3_break_reject_duplicate_start",
            "m3_break_acknowledged_abort_handoff",
            "m3_break_allow_abrupt_disconnect",
            "m3_break_disconnect_after_stop_ms",
            "m3_break_second_block_forward",
            "m3_break_same_block_after_java_update",
            "expect_inventory_after_m3_break",
        ),
        "m3_break_block",
    ),
    "m3_break_prepared_target_file": "m3_break_block",
    "m3_break_prepared_target_timeout": "m3_break_prepared_target_file",
    "m3_break_second_action_wait_file": "m3_break_second_block_forward",
    "m3_break_second_action_wait_for_replan": "m3_break_second_action_wait_file",
    "m3_break_second_action_stop_ready_file": "m3_break_second_block_forward",
    "m3_break_second_block_allow_handoff_failure_disconnect": "m3_break_second_block_forward",
    "m3_break_fallback_second_action_allow_abrupt_disconnect": "m3_break_same_block_after_java_update",
    "m3_place_final_state_id": "m3_place_block",
    "m3_place_slot_update_packet_id": "m3_place_block",
    "m3_place_await_disconnect": "m3_place_block",
}
TOGETHER: tuple[tuple[str, ...], ...] = (
    ("m3_break_block", "m3_break_block_state_id"),
    ("m3_break_ready_file", "m3_break_release_file"),
    ("m3_break_stop_ready_file", "m3_break_stop_release_file"),
    ("m3_break_abort_release_file", "m3_break_abort_consumed_file"),
    ("m3_break_second_action_stop_ready_file", "m3_break_second_action_stop_release_file"),
    ("expect_inventory_packet_id", "expect_inventory_item_id", "expect_inventory_item_count"),
    ("m3_queue_overflow_book_update_packet_id", "m3_queue_overflow_byte_limit"),
)
EXCLUSIVE: tuple[tuple[str, ...], ...] = (
    # How the first break ends.
    (
        "m3_break_reject_duplicate_start",
        "m3_break_acknowledged_abort_handoff",
        "m3_break_abort_release_file",
        "m3_break_expect_disconnect_before_stop",
        "m3_break_allow_abrupt_disconnect",
        "m3_break_disconnect_after_stop_ms",
    ),
    ("m3_break_second_block_forward", "m3_break_same_block_after_java_update", "m3_break_block_forward"),
    ("m3_break_block", "m3_place_block", "m3_queue_overflow_packet_count", "m3_queue_overflow_byte_limit"),
    ("expect_inventory_packet_id", "expect_empty_inventory_packet_id"),
)


def _flag(name: str) -> str:
    return "--" + name.replace("_", "-")


def _given(args: argparse.Namespace, name: str) -> bool:
    value = getattr(args, name)
    return value is not None and value is not False


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=25565)
    parser.add_argument("--timeout", type=float, default=12.0)
    parser.add_argument("--username", default="Phase1Smoke", help="1–16 ASCII letters, digits, or underscores")
    for option, kind, text in OPTIONS:
        if kind == FLAG:
            parser.add_argument(option, action="store_true", help=text)
        else:
            parser.add_argument(option, type=VALUE_TYPES[kind], help=text)
    parser.add_argument("--expect-additional-block-in-chunk", action="append", default=[], help="another x,y,z:state")
    dimensions = tuple(MINECRAFT_1_20_1_DIMENSION_BOUNDS)
    parser.add_argument(
        "--m3-player-action-dimension", choices=dimensions, default="minecraft:overworld", help="decoding dimension"
    )
    parser.add_argument("--expect-respawn-dimensions", choices=dimensions, nargs="+")
    parser.add_argument("--m3-place-face", default="up", choices=tuple(FACES))
    parser.add_argument("--hold-open-seconds", type=float, default=0.0, help="hold the play socket this long")
    parser.add_argument("--report", type=argparse.FileType("w", encoding="utf-8"))
    return parser


def _check_combinations(args: argparse.Namespace) -> None:
    for name, required in REQUIRES.items():
        if _given(args, name) and not _given(args, required):
            raise ValueError(f"{_flag(name)} requires {_flag(required)}")
    for group in TOGETHER:
        if len({_given(args, name) for name in group}) != 1:
            raise ValueError(f"{', '.join(map(_flag, group))} must be provided together")
    for group in EXCLUSIVE:
        used = [name for name in group if _given(args, name)]
        if len(used) > 1:
            raise ValueError(f"{' and '.join(map(_flag, used))} cannot be combined")


def _triple(text: str, option: str) -> BlockPos:
    match = re.fullmatch(r"\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*", text)
    if match is None:
        raise ValueError(f"{option} must be an x,y,z integer triple")
    return (int(match[1]), int(match[2]), int(match[3]))


def _target(text: str, option: str, *, forward: bool = False) -> Target:
    return Auto(forward) if text == "auto" else _triple(text, f"{option} must be auto or {option}")


def _prepared_source(args: argparse.Namespace) -> Callable[[], TargetRecord] | None:
    if args.m3_break_prepared_target_file is None:
        return None
    timeout = args.m3_break_prepared_target_timeout
    if timeout is None or not 1 <= timeout <= 600:
        raise ValueError("--m3-break-prepared-target-timeout must be between 1 and 600 seconds")
    path = args.m3_break_prepared_target_file.expanduser()

    @functools.cache
    def load() -> TargetRecord:
        return wait_for_target_record(path, timeout)

    return load


def _chunk_state(text: str, option: str) -> ChunkState:
    match = re.fullmatch(r"(-?\d+),(-?\d+),(-?\d+):(\d+)", text)
    if match is None:
        raise ValueError(f"{option} must be an x,y,z:state-ID value")
    return ChunkState((int(match[1]), int(match[2]), int(match[3])), int(match[4]))


def _chunk_states(args: argparse.Namespace) -> tuple[ChunkState, ...]:
    second = args.expect_second_block_in_chunk
    extra = [] if second is None else [("--expect-second-block-in-chunk", second)]
    extra += [("--expect-additional-block-in-chunk", value) for value in args.expect_additional_block_in_chunk]
    if args.expect_block_in_chunk is None:
        if extra:
            raise ValueError(f"{extra[0][0]} requires --expect-block-in-chunk")
        return ()
    first = ("--expect-block-in-chunk", args.expect_block_in_chunk)
    return tuple(_chunk_state(value, option) for option, value in [first, *extra])


def _barrier(ready: Path | None, release: Path | None) -> Barrier | None:
    return None if ready is None or release is None else Barrier(ready, release)


def _first_end(args: argparse.Namespace) -> FirstEnd:
    # `_check_combinations` has already refused two of these at once.
    if args.m3_break_abort_release_file is not None:
        return AbortBarrier(args.m3_break_abort_release_file, args.m3_break_abort_consumed_file)
    if args.m3_break_disconnect_after_stop_ms is not None:
        return DisconnectAfterStop(args.m3_break_disconnect_after_stop_ms)
    flags: tuple[tuple[bool, FirstEnd], ...] = (
        (args.m3_break_reject_duplicate_start, RejectDuplicateStart()),
        (args.m3_break_acknowledged_abort_handoff, AbortHandoff()),
        (args.m3_break_expect_disconnect_before_stop, DisconnectBeforeStop()),
        (args.m3_break_allow_abrupt_disconnect, AbruptDisconnect()),
    )
    return next((end for given, end in flags if given), Complete())


def _second(args: argparse.Namespace) -> Second | None:
    if args.m3_break_same_block_after_java_update:
        crash = args.m3_break_fallback_second_action_allow_abrupt_disconnect
        return SameCellSecond(AbruptDisconnect() if crash else Complete())
    if not args.m3_break_second_block_forward:
        return None
    path = args.m3_break_second_action_wait_file
    failure = args.m3_break_second_block_allow_handoff_failure_disconnect
    return AdjacentSecond(
        None if path is None else SecondWait(path, args.m3_break_second_action_wait_for_replan),
        _barrier(args.m3_break_second_action_stop_ready_file, args.m3_break_second_action_stop_release_file),
        HandoffFailureDisconnect() if failure else Complete(),
    )


def _exact_item(args: argparse.Namespace) -> ExactItem | None:
    if args.expect_inventory_packet_id is None:
        return None
    return ExactItem(
        args.expect_inventory_packet_id,
        args.expect_inventory_item_id,
        args.expect_inventory_item_count,
        args.record_empty_inventory_updates,
    )


def _break(args: argparse.Namespace) -> Break:
    state = args.m3_break_block_state_id
    if state != "auto" and not re.fullmatch(r"0*[1-9]\d*", state):
        raise ValueError("--m3-break-block-state-id must be a positive integer or auto")
    target = _target(args.m3_break_block, "--m3-break-block", forward=args.m3_break_block_forward)
    if args.m3_break_block_forward and not isinstance(target, Auto):
        raise ValueError("--m3-break-block-forward requires --m3-break-block auto")
    prepared = _prepared_source(args)
    if prepared is not None:
        if not isinstance(target, Auto) or target.forward:
            raise ValueError("--m3-break-prepared-target-file requires --m3-break-block auto without forward")
        target = Auto(prepared=prepared)
    if args.expect_inventory_after_m3_break and args.expect_inventory_item_id is None:
        raise ValueError("--expect-inventory-after-m3-break requires an exact expected inventory packet")
    return Break(
        target,
        None if state == "auto" else int(state),
        0 if args.m3_break_final_state_id is None else args.m3_break_final_state_id,
        args.m3_select_hotbar_slot,
        _barrier(args.m3_break_ready_file, args.m3_break_release_file),
        _barrier(args.m3_break_stop_ready_file, args.m3_break_stop_release_file),
        _first_end(args),
        _second(args),
        _exact_item(args) if args.expect_inventory_after_m3_break else None,
    )


def _action(args: argparse.Namespace) -> Action | None:
    if args.m3_break_block is not None:
        return _break(args)
    if args.m3_place_block is not None:
        if args.m3_place_final_state_id is None or args.m3_place_slot_update_packet_id is None:
            raise ValueError("--m3-place-block requires its final state ID and slot update packet ID")
        return Place(
            _target(args.m3_place_block, "--m3-place-block"),
            args.m3_place_final_state_id,
            args.m3_place_slot_update_packet_id,
            args.m3_place_face,
            args.m3_place_await_disconnect,
        )
    if args.m3_queue_overflow_packet_count is not None:
        return FrameOverflow(args.m3_queue_overflow_packet_count)
    if args.m3_queue_overflow_byte_limit is not None:
        return ByteOverflow(args.m3_queue_overflow_book_update_packet_id, args.m3_queue_overflow_byte_limit)
    return None


def _hold(args: argparse.Namespace) -> Hold | None:
    timed = ForSeconds(args.hold_open_seconds)
    if not args.hold_open_until_disconnect:
        return timed if args.hold_open_seconds else None
    if args.hold_open_seconds:
        raise ValueError("a duration hold cannot be combined with hold-until-disconnect")
    return UntilDisconnect()


def _inventory(args: argparse.Namespace) -> InventoryExpectation | None:
    if args.record_empty_inventory_updates and args.expect_inventory_packet_id is None:
        raise ValueError("--record-empty-inventory-updates requires a populated inventory expectation")
    if args.record_empty_inventory_updates and args.expect_inventory_after_m3_break:
        raise ValueError("--record-empty-inventory-updates cannot be combined with an M3 player action")
    if args.expect_empty_inventory_packet_id is not None:
        return AllEmpty(args.expect_empty_inventory_packet_id)
    return None if args.expect_inventory_after_m3_break else _exact_item(args)


def session_from_args(args: argparse.Namespace) -> Session:
    """Turn parsed arguments into one session; every refusal is a `ValueError`."""
    _check_combinations(args)
    chunk_states = _chunk_states(args)
    dimension = args.m3_player_action_dimension
    if dimension != "minecraft:overworld" and args.m3_break_block is None and not chunk_states:
        raise ValueError("--m3-player-action-dimension requires --m3-break-block or --expect-block-in-chunk")
    respawns = args.expect_respawn_dimensions
    if respawns is not None and tuple(respawns) != TRAVEL_DIMENSIONS:
        raise ValueError("--expect-respawn-dimensions is restricted to minecraft:the_nether minecraft:the_end")
    watched = args.expect_block_update
    if watched is not None and watched != "auto":
        watched = _triple(watched, "--expect-block-update must be auto or --expect-block-update")
    second = args.expect_second_block_update
    return Session(
        username=args.username,
        require_fixed_spawn=not args.allow_variable_spawn,
        max_response_packet_count=(
            FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT if args.fabric_server_budget else MAX_RESPONSE_PACKET_COUNT
        ),
        allow_uncompressed=args.allow_uncompressed,
        dimension=dimension,
        expect_travel=respawns is not None,
        block_update=watched,
        second_block_update=None if second is None else _triple(second, "--expect-second-block-update"),
        chunk_states=chunk_states,
        inventory=_inventory(args),
        action=_action(args),
        hold=_hold(args),
    )


def main(argv: Sequence[str] | None = None, hooks: Hooks | None = None) -> None:
    args = build_parser().parse_args(argv)
    try:
        session = session_from_args(args)
    except ValueError as error:
        raise SystemExit(str(error)) from error
    status = verify_status(args.host, args.port, args.timeout)
    login: Report
    try:
        login = verify_login_and_chunks(args.host, args.port, args.timeout, session, hooks)
    except (ConnectionResetError, EOFError):
        if not args.hold_open_until_disconnect:
            raise
        print("M3_FAILURE_CLIENT_DISCONNECTED during_login=true", flush=True)
        login = {"loginCompleted": False}
    if args.report:
        json.dump({"status": status, "login": login}, args.report, indent=2)
        args.report.write("\n")
        args.report.close()

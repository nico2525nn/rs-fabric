"""Write one ``--m3-scenario`` file from a legacy installed-profile runtime command.

The runtime used to take one ``--m3-player-*`` flag per profile plus ``RS_FABRIC_M3_*`` probe
variables. It now takes ``--m3-scenario <file>``. :func:`rewrite` turns the old command and
environment into that file so callers keep their existing flag logic.
"""

from __future__ import annotations

import atexit
import json
import os
import uuid
from collections.abc import Callable, Mapping, Sequence
from pathlib import Path
from typing import IO, Literal

from harness import write_new_json

# The runtime refuses larger scenario files.
MAX_SCENARIO_BYTES = 64 * 1024

PositionKind = Literal["none", "position", "support_position"]

# Legacy flag -> (profile, the extra position argument it takes).
PROFILES: dict[str, tuple[str, PositionKind]] = {
    "--m3-player-session": ("TransportOnly", "none"),
    "--m3-player-session-concurrent": ("ConcurrentTransportOnly", "none"),
    "--m3-player-session-online": ("OnlineTransportOnly", "none"),
    "--m3-player-action-online-smoke": ("OnlineGlassBreak", "none"),
    "--m3-player-action-online-durable-smoke": ("OnlineDurableGlassBreak", "none"),
    "--m3-player-action-online-durable-fabric-callback-smoke": ("OnlineDurableFabricCallbackGlassBreak", "none"),
    "--m3-player-action-online-durable-fabric-callback-after-write-crash-smoke": (
        "OnlineDurableFabricCallbackAfterWriteCrash", "none"),
    "--m3-player-action-offline-durable-fabric-callback-after-travel-smoke": (
        "OfflineDurableFabricCallbackAfterTravel", "none"),
    "--m3-player-inventory-callback-online-smoke": ("OnlineInventoryCallback", "none"),
    "--m3-player-action-online-durable-inventory-callback-smoke": ("OnlineDurableInventoryCallback", "none"),
    "--m3-player-action-online-durable-inventory-callback-after-playerdata-force-crash-smoke": (
        "OnlineDurableInventoryCallbackAfterPlayerDataForceCrash", "none"),
    "--m3-player-action-online-durable-inventory-callback-after-vanilla-playerdata-backup-crash-smoke": (
        "OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash", "none"),
    "--m3-player-action-offline-durable-inventory-callback-smoke": ("OfflineDurableInventoryCallback", "none"),
    "--m3-player-action-offline-durable-sequential-smoke": ("OfflineDurableSequentialBlockBreak", "none"),
    "--m3-player-action-offline-durable-java-fallback-smoke": ("OfflineDurableJavaFallbackBlockBreak", "none"),
    "--m3-player-action-offline-durable-stone-placement-smoke": (
        "OfflineDurableStonePlacement", "support_position"),
    "--m3-player-action-offline-durable-stone-placement-after-playerdata-force-crash-smoke": (
        "OfflineDurableStonePlacementAfterPlayerDataForceCrash", "support_position"),
    "--m3-player-action-offline-durable-inventory-callback-playerdata-file-force-failure-smoke": (
        "OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure", "none"),
    "--m3-player-action-offline-durable-inventory-callback-playerdata-receipt-rejection-smoke": (
        "OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection", "none"),
    "--m3-player-action-offline-durable-inventory-callback-after-playerdata-force-crash-smoke": (
        "OfflineDurableInventoryCallbackAfterPlayerDataForceCrash", "none"),
    "--m3-player-action-offline-stone-durable-recovery-smoke-reload": ("VerifySavedStoneDurableRecovery", "position"),
    "--m3-player-action-offline-air-stone-inventory-durable-recovery-smoke-reload": (
        "VerifySavedAirWithStoneInventoryDurableRecovery", "position"),
    "--m3-player-action-offline-sequential-air-durable-recovery-smoke-reload": (
        "VerifySavedSequentialAirDurableRecovery", "position"),
    "--m3-player-action-online-smoke-reload": ("OnlineVerifySavedAir", "position"),
    "--m3-player-action-online-air-durable-recovery-smoke-reload": ("OnlineVerifySavedAirDurableRecovery", "position"),
    "--m3-player-action-online-glass-smoke-reload": ("OnlineVerifySavedGlass", "position"),
    "--m3-player-action-online-gold-smoke-reload": ("OnlineVerifySavedGold", "position"),
    "--m3-player-action-online-gold-durable-recovery-smoke-reload": (
        "OnlineVerifySavedGoldDurableRecovery", "position"),
    "--m3-player-action-offline-end-gold-durable-recovery-smoke-reload": (
        "VerifySavedEndGoldDurableRecovery", "position"),
    "--m3-player-inventory-callback-online-smoke-reload": ("OnlineVerifySavedAirAndInventory", "position"),
    "--m3-player-inventory-callback-online-durable-recovery-smoke-reload": (
        "OnlineVerifySavedAirAndInventoryDurableRecovery", "position"),
    "--m3-player-inventory-callback-offline-durable-recovery-smoke-reload": (
        "VerifySavedAirAndInventoryDurableRecovery", "position"),
    "--m3-player-action-glass-durable-recovery-smoke-reload": ("VerifySavedGlassDurableRecovery", "position"),
    "--m3-player-action-java-owner-gold-durable-recovery-smoke-reload": (
        "VerifySavedJavaOwnerGoldDurableRecovery", "position"),
    "--m3-player-action-smoke": ("GlassBreak", "none"),
    "--m3-player-action-reconnect-smoke": ("GlassBreakThenReconnect", "none"),
    "--m3-player-action-smoke-prepare-glass": ("PrepareSavedGlass", "none"),
    "--m3-player-inventory-callback-smoke": ("InventoryCallback", "none"),
    "--m3-player-inventory-callback-off-thread-fault": ("InventoryCallbackOffThreadFault", "none"),
    "--m3-player-inventory-callback-post-ack-replay-fault": ("InventoryCallbackPostAckReplayFault", "none"),
    "--m3-player-action-smoke-reload": ("VerifySavedAir", "position"),
    "--m3-player-action-smoke-reload-air-readback": ("VerifySavedAirReadbackOnly", "position"),
    "--m3-player-action-smoke-reload-glass": ("VerifySavedGlass", "position"),
    "--m3-player-action-smoke-reload-glass-readback": ("VerifySavedGlassReadbackOnly", "position"),
    "--m3-player-inventory-callback-smoke-reload": ("VerifySavedAirAndInventory", "position"),
}

# Variable -> scenario switch, for probes that were enabled with value 1.
SWITCHES = {
    "RS_FABRIC_M3_TEST_DURABLE_RECEIPT_REPLAY": "durable-receipt-replay",
    "RS_FABRIC_M3_TEST_HOLD_STOPPED_SERVER_THREAD": "hold-stopped-server-thread",
    "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF": "full-java-handoff",
    "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_CAPTURE": "dimension-scoped-recovery-capture",
    "RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP": "concurrent-action-start-overlap",
    "RS_FABRIC_M3_TEST_CRASH_AFTER_JAVA_FALLBACK_WRITE": "crash-after-java-fallback-write",
    "RS_FABRIC_M3_CHUNK_REGION_WRITE_CRASH": "chunk-region-write-crash",
    "RS_FABRIC_M3_SAVE_TIMING_PROBE": "save-timing",
}
DELAYS = {
    "RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS": "playerdata-force-delay-ms",
    "RS_FABRIC_M3_TEST_REGION_DURABILITY_DELAY_MS": "region-durability-delay-ms",
    "RS_FABRIC_M3_TEST_PARTICIPANT_DURABILITY_DELAY_MS": "participant-durability-delay-ms",
}
POSITIONS = {
    "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION": "prepare-position",
    "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION": "cross-target-position",
}
REGION_WRITE = (
    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT",
    "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS",
    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE",
    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE",
)
FORCE_FAILURE = "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE"
PARTICIPANT_FORCE_FAILURE = "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE"
DIMENSION = "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION"
TRAVEL = "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL"
EXPECTATIONS = "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS"

# Probes a profile always needs; the runtime now implies them.
IMPLIED: dict[str, dict[str, str]] = {
    "OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure": {FORCE_FAILURE: "playerdata-file"},
    "OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection": {
        "RS_FABRIC_M3_TEST_REJECT_PLAYERDATA_READBACK_RECEIPT": "operation-sequence"},
    "OfflineDurableSequentialBlockBreak": {"RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE": "1"},
    "VerifySavedSequentialAirDurableRecovery": {"RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE": "1"},
    "OfflineDurableJavaFallbackBlockBreak": {
        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE": "1",
        "RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE": "1",
    },
    "OfflineDurableFabricCallbackAfterTravel": {TRAVEL: "overworld-nether-end", DIMENSION: "minecraft:the_end"},
    "VerifySavedEndGoldDurableRecovery": {DIMENSION: "minecraft:the_end"},
}


def _canonical_delay(value: str) -> int:
    """A positive decimal integer exactly as the old runtime accepted it (no sign, zeros or spaces)."""
    if not value.isdigit() or str(int(value)) != value or int(value) <= 0:
        raise ValueError(f"M3 delay must be a canonical positive millisecond value: {value!r}")
    return int(value)


def _position(value: str) -> list[int]:
    coordinates = [int(part) for part in value.split(",")]
    if len(coordinates) != 3 or ",".join(map(str, coordinates)) != value:
        raise ValueError(f"M3 position must be canonical x,y,z: {value!r}")
    return coordinates


def _profile(arguments: Sequence[str]) -> tuple[str, object]:
    flag, *rest = arguments
    name, position_kind = PROFILES[flag]
    expected_arguments = 1 if position_kind == "none" else 2
    if len(rest) != expected_arguments:
        raise ValueError(f"{flag} takes {expected_arguments} argument(s), got {rest!r}")
    if position_kind == "none":
        return name, name
    return name, {name: {position_kind: _position(rest[1])}}


def _switches(pending: dict[str, str]) -> list[str]:
    switches = []
    for variable, switch in SWITCHES.items():
        value = pending.pop(variable, None)
        if value is not None and value != "1":
            raise ValueError(f"{variable} must be 1 when configured")
        if value is not None:
            switches.append(switch)
    travel = pending.pop(TRAVEL, None)
    if travel is not None and travel != "overworld-nether-end":
        raise ValueError(f"{TRAVEL} is restricted to overworld-nether-end, got {travel!r}")
    if travel is not None:
        switches.append("dimension-travel")
    return sorted(switches)


def _region_write_delay(pending: dict[str, str]) -> dict[str, object] | None:
    mode, delay, arm_file, active_file = (pending.pop(variable, None) for variable in REGION_WRITE)
    if mode is None and delay is None and arm_file is None and active_file is None:
        return None
    if mode != "delay" or delay is None or arm_file is None or active_file is None:
        raise ValueError("M3 region-write fault needs mode delay, a delay and both arm files")
    return {"delay-ms": _canonical_delay(delay), "arm-file": arm_file, "active-file": active_file}


def _fixture(pending: dict[str, str]) -> dict[str, object]:
    if FORCE_FAILURE in pending and PARTICIPANT_FORCE_FAILURE in pending:
        raise ValueError("M3 scenarios inject one durability force failure at a time")
    fixture: dict[str, object] = {}
    switches = _switches(pending)
    if switches:
        fixture["switches"] = switches
    values: list[tuple[str, str, Callable[[str], object]]] = [
        *((variable, key, _canonical_delay) for variable, key in DELAYS.items()),
        *((variable, key, _position) for variable, key in POSITIONS.items()),
        (DIMENSION, "action-dimension", str),
        (EXPECTATIONS, "dimension-scoped-recovery-expectations", str),
        (FORCE_FAILURE, "force-failure", str),
        (PARTICIPANT_FORCE_FAILURE, "force-failure", str),
    ]
    for variable, key, convert in values:
        value = pending.pop(variable, None)
        if value is not None:
            fixture[key] = convert(value)
    region_write_delay = _region_write_delay(pending)
    if region_write_delay is not None:
        fixture["region-write-delay"] = region_write_delay
    return fixture


def scenario(
    arguments: Sequence[str], environment: Mapping[str, str], cwd: str | None = None,
) -> tuple[dict[str, object], set[str]]:
    """Return the scenario for ``[flag, fixture, (position)]`` and the variables it consumed."""
    name, profile = _profile(arguments)
    pending = dict(environment)
    for variable, expected in IMPLIED.get(name, {}).items():
        if pending.pop(variable, expected) != expected:
            raise ValueError(f"{name} implies {variable}={expected}")
    fixture = _fixture(pending)
    # abspath keeps a symlinked fixture visible to the runtime's symlink refusal.
    server_directory = os.path.abspath(os.path.join(cwd or os.getcwd(), arguments[1]))
    spec = {"server_directory": server_directory, "profile": profile, "fixture": fixture}
    return spec, set(environment) - set(pending)


def rewrite(
    command: Sequence[object], environment: Mapping[str, str], cwd: str | None = None, *, log: IO[bytes],
) -> tuple[list[str], dict[str, str]]:
    """Turn ``[runtime, legacy-flag, ...]`` into ``[runtime, --m3-scenario, file]``.

    Other commands are returned unchanged. Variables the scenario absorbed leave the
    environment, so the runtime still rejects any probe variable it does not know.
    ``log`` is the runtime's output file; the spec is kept beside it as run evidence.
    """
    arguments = [str(part) for part in command]
    if len(arguments) < 2 or arguments[1] not in PROFILES:
        return arguments, dict(environment)
    spec, consumed = scenario(arguments[1:], environment, cwd)
    path = write_spec(spec, _spec_directory(environment, str(spec["server_directory"])), log)
    # The native region-write delay shim (scripts/test/m3-region-write-enospc-preload.c)
    # runs inside the runtime and reads its own inputs with getenv, so they stay; the
    # runtime accepts them only with exactly the scenario's values.
    remaining = {
        name: value
        for name, value in environment.items()
        if name not in consumed or name in NATIVE_SHIM_INPUTS
    }
    return [arguments[0], "--m3-scenario", str(path)], remaining


NATIVE_SHIM_INPUTS = frozenset({
    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT",
    "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS",
    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE",
    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE",
})

_WRITTEN: list[Path] = []


def _spec_directory(environment: Mapping[str, str], server_directory: str) -> Path:
    """TMPDIR when it is persistent, else the fixture's parent; never /tmp or /."""
    for candidate in (environment.get("TMPDIR"), os.path.dirname(server_directory)):
        resolved = Path(os.path.realpath(candidate or "/"))
        if candidate and resolved != Path("/") and not resolved.is_relative_to("/tmp"):
            return Path(candidate)
    raise ValueError("M3 scenario files need a persistent TMPDIR or fixture parent outside /tmp")


def write_spec(spec: Mapping[str, object], directory: Path, log: IO[bytes]) -> Path:
    """Write a new private scenario file that is removed when this process exits.

    A copy stays beside the runtime's log, so a failed run remains reproducible.
    """
    path = (directory / f"rs-fabric-m3-scenario-{uuid.uuid4().hex}.json").absolute()
    write_new_json(path, spec, MAX_SCENARIO_BYTES)
    _WRITTEN.append(path)
    Path(f"{log.name}.m3-scenario.json").write_text(json.dumps(spec, indent=2) + "\n", encoding="utf-8")
    return path


@atexit.register
def _remove_written() -> None:
    while _WRITTEN:
        _WRITTEN.pop().unlink(missing_ok=True)

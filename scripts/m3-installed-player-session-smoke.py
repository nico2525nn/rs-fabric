#!/usr/bin/env python3
"""Run the opt-in M3 transport command against an isolated installed Fabric server."""

import argparse
from contextlib import redirect_stdout
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import subprocess
import sys
import time
import uuid

from m3_smoke_process import process_group_is_alive, terminate_and_reap


REPOSITORY = Path(__file__).resolve().parents[1]
FRONTEND = REPOSITORY / "fabric-frontend"
DEFAULT_CACHE_ROOT = REPOSITORY.parent / "rs-fabric-cache" / "goal-m3-production-player-profile"
WORLD_READY = "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY"
TRANSPORT_READY = "RS_FABRIC_M3_RUST_TRANSPORT_READY"
SESSION_COMPLETE = "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE"
PROFILE_COMPLETE = "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session"
M3_BLOCK_POSITION_MARKER_PATTERN = r"(?:BlockPos|class_2338|class_2339)"
OBSERVER_REPORT_RESERVED = "RS_FABRIC_M3_OBSERVER_REPORT_RESERVED path="
SERVER_PROPERTIES_SNAPSHOT_APPLIED = "RS_FABRIC_M3_SERVER_PROPERTIES_SNAPSHOT_APPLIED"
JAVA_LISTENER_VERIFIED = "RS_FABRIC_M3_JAVA_SERVER_LISTENER_VERIFIED"
PLAYER_ACTION_RECEIPTS_ACCEPTED = "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count=1 required=1"
M3_REGION_WRITE_DELAY_STARTED = "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED "
M3_REGION_WRITE_DELAY_COMPLETED = "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED "
M3_REGION_WRITE_COMPLETED = "RS_FABRIC_M3_REGION_WRITE_COMPLETED "
M3_FINAL_STORAGE_BARRIER_QUEUED = "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_QUEUED "
M3_FINAL_STORAGE_BARRIER_COMPLETED = "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_COMPLETED "
M3_REGION_DURABILITY_IO_QUEUED = "RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED "
M3_REGION_DURABILITY_DELAY_STARTED = "RS_FABRIC_M3_REGION_DURABILITY_DELAY_STARTED "
M3_REGION_DURABILITY_DELAY_COMPLETED = "RS_FABRIC_M3_REGION_DURABILITY_DELAY_COMPLETED "
M3_PARTICIPANT_DURABILITY_DELAY_STARTED = "RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_STARTED "
M3_PARTICIPANT_DURABILITY_DELAY_COMPLETED = "RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_COMPLETED "
M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED = "RS_FABRIC_M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED "
# Stage three delays within the runtime's 30-second transaction save deadline.
M3_REGION_WRITE_DELAY_MS = 7000
M3_REGION_DURABILITY_DELAY_MS = 7000
M3_PARTICIPANT_DURABILITY_DELAY_MS = 7000
M3_TRANSACTION_SAVE_DEADLINE_NS = 30_000_000_000
M3_PLAYER_ACTION_PREPARE_POSITION_ENVIRONMENT = (
    "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION"
)
M3_PLAYER_DIMENSION_TRAVEL_ENVIRONMENT = "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL"
M3_PLAYER_ACTION_DIMENSION_PREPARE_POSITIONS = {
    # Keep the fixture above all vanilla End terrain and pillars; the disposable smoke
    # world creates its own safe stand so a random seed cannot occupy the second target.
    "minecraft:the_end": (100, 200, 0),
}
M3_LIVE_TICK_SAVE_DELAY_CLIENT_TIMEOUT_SECONDS = 120
# This seed places the installed action fixture's prepared ray on the Glass cell.
M3_LIVE_TICK_SAVE_DELAY_WORLD_SEED = -5051132403613830819
PLAYER_ACTION_WORLD_SNAPSHOT = "RS_FABRIC_M3_RUST_WORLD_SNAPSHOT_ACCEPTED "
PLAYER_ACTION_WORLD_CHANGE = "RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE "
PLAYER_ACTION_DURABLE_INTENT = "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_INTENT_PERSISTED "
PLAYER_ACTION_BASELINE_PREPARED = "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED "
PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT = "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT "
PLAYER_ACTION_DURABLE_COMMIT_STAGED = "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED "
PLAYER_ACTION_DURABILITY_GATE_ARMED = "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED "
PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY = "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY "
WORLD_COMMIT_DURABLE_ACCEPTED = "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED "
WORLD_DURABLE_RECEIPT = "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT "
WORLD_DURABLE_RECEIPT_SCOPE = "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT_SCOPE "
WORLD_AUTHORITY_CHECKPOINT_ENCODED = "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_ENCODED "
WORLD_AUTHORITY_CHECKPOINT_RESTORED = "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED "
WORLD_AUTHORITY_JAVA_FALLBACK = "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK "
WORLD_COMMIT_INTENT_RECOVERED = "RS_FABRIC_M3_WORLD_COMMIT_INTENT_RECOVERED "
WORLD_COMMIT_RECOVERY_RESOLVED = "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED "
STONE_PLACEMENT_CRASH_RECOVERY_READY_MARKERS = (
    PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY,
    WORLD_COMMIT_RECOVERY_RESOLVED,
)
PLAYER_ACTION_DURABILITY_GATE_RELEASED = "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED "
PLAYER_ACTION_DURABILITY_GATE_RELEASE_PATTERN = re.compile(
    rf"{re.escape(PLAYER_ACTION_DURABILITY_GATE_RELEASED)}tick_sequence=\d+ "
    r"operation_sequence=2 generation=2 position=-?\d+,-?\d+,-?\d+ durable_receipt=true"
)
PLAYER_ACTION_PERSISTENCE_RELOADED = "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
PLAYER_ACTION_DURABLE_ACCEPTANCE_MARKERS = (
    PLAYER_ACTION_DURABLE_INTENT,
    PLAYER_ACTION_WORLD_SNAPSHOT,
    "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
    PLAYER_ACTION_WORLD_CHANGE,
    WORLD_COMMIT_DURABLE_ACCEPTED,
    WORLD_DURABLE_RECEIPT,
    WORLD_DURABLE_RECEIPT_SCOPE,
    PLAYER_ACTION_DURABILITY_GATE_RELEASED,
    PLAYER_ACTION_RECEIPTS_ACCEPTED,
)
# A forced intent precedes the Java mutation and is expected on fail-closed
# paths. These markers represent later action acceptance or durable receipt.
PLAYER_ACTION_DURABLE_RECEIPT_MARKERS = PLAYER_ACTION_DURABLE_ACCEPTANCE_MARKERS[1:]
INVENTORY_CALLBACK_MOD_LOADED = "RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED "
INVENTORY_CALLBACK_COMMITTED = "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_COMMITTED "
INVENTORY_CALLBACK_SUMMARY = "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY "
UNKNOWN_WORLD_CALLBACK_MOD_LOADED = "RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_PROBE_MOD_LOADED "
UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED = "RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED "
UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT = "RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT "
UNKNOWN_WORLD_CALLBACK_WRITE_RESULT = "RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_WRITE_RESULT "
INVENTORY_SYNC_RECEIVED = "INVENTORY_SYNC_RECEIVED "
ONLINE_INVENTORY_CALLBACK_ACTION_HOLD_SECONDS = 0.45
ONLINE_DURABLE_INVENTORY_CALLBACK_ACTION_HOLD_SECONDS = 0.45
ONLINE_DURABLE_INVENTORY_CALLBACK_CRASH_ACTION_HOLD_SECONDS = 1.25
# Durable receipt work can pause server ticks while the click is held. Release
# promptly so no second START is queued before the delayed callback runs.
ONLINE_UNKNOWN_WORLD_CALLBACK_ACTION_HOLD_SECONDS = 0.45
ONLINE_INVENTORY_CALLBACK_SCOPE = (
    "one licensed Prism Minecraft 1.20.1 client authenticated through Valence Online, "
    "then used the real Minecraft window to break the fixture Glass block. The separately "
    "loaded Fabric inventory probe Mod invoked its AFTER callback once for the exact Rust/Java "
    "player and world; Rust accepted the matching slot-zero Air-to-Diamond receipt, and Java "
    "saved the resulting playerdata. A fresh runtime restarted the same world, reauthenticated "
    "the same licensed identity, read the saved Air block and exact one-Diamond inventory without "
    "writing either, and sent the inventory update to the player. Java remained the physical "
    "inventory and world writer. This machine-readable report does not encode human visual review "
    "of screenshot world/inventory contents; its automated visual verdict remains unverified. "
    "This bounded run does not prove general Hybrid, arbitrary Mod/Create compatibility, or M3 Exit."
)
FIXTURE_MARKER_NAME = ".rs-fabric-m3-installed-fixture"
FIXTURE_MARKER_CONTENT = "created by scripts/m3-installed-player-session-smoke.py\n"
RUST_AUTHENTICATED = "RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED "
RUST_PLAYER_OPENED = "RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED "
RUST_PLAYER_BOUND = "RS_FABRIC_M3_RUST_PLAYER_BOUND "
RUST_PLAYER_CLOSE_REQUEST_ACCEPTED = "RS_FABRIC_M3_RUST_PLAYER_CLOSE_REQUEST_ACCEPTED "
RUST_PLAYER_COMPLETE = "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE "
RUST_PLAYER_RETIRED = "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED "
ONLINE_AUTH_MODE = "RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE "


def m3_stale_target_start_abort_only_pattern(*, uuid_pattern, generation, operation_sequence):
    return re.compile(
        rf"RS_FABRIC_M3_PLAYER_ACTION_STALE_TARGET_START_ABORT_ONLY generation={generation} "
        rf"uuid=({uuid_pattern}) operation_sequence={operation_sequence} "
        rf"position={M3_BLOCK_POSITION_MARKER_PATTERN}"
        r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"observed=minecraft:air state_id=0 commit_allowed=false"
    )


def m3_receipt_matches_owner_action_only(receipt_idempotency_key, owner_idempotency_key, promoted_idempotency_key):
    receipt_key = receipt_idempotency_key.lower()
    return receipt_key == owner_idempotency_key.lower() and receipt_key != promoted_idempotency_key.lower()


def _one_player_identity(output, marker, label):
    rows = [line for line in output.splitlines() if line.startswith(marker)]
    if len(rows) != 1:
        raise RuntimeError(f"{label} expected exactly one {marker.strip()} marker, got {len(rows)}")
    match = re.search(
        r"generation=(\d+) uuid=([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}) username=([^ ]+)",
        rows[0],
    )
    if match is None:
        raise RuntimeError(f"{label} player identity marker is malformed: {rows[0]}")
    return int(match.group(1)), match.group(2).lower(), match.group(3)


def verify_online_authenticated_player_session(
    runtime_output,
    client_report,
    *,
    player_action=False,
    durable_player_action=False,
    saved_air_reload=False,
    saved_air_and_inventory_reload=False,
    fabric_callback_player_action=False,
    inventory_callback_player_action=False,
    saved_gold_reload=False,
    saved_glass_reload=False,
    callback_after_write_crash=False,
    durable_inventory_callback_player_action=False,
    unknown_world_callback_handoff=False,
    playerdata_after_force_crash=False,
    playerdata_after_vanilla_backup_crash=False,
    durable_callback_recovery_reload=False,
    world_handoff_failure=False,
):
    if durable_player_action and not player_action:
        raise RuntimeError("durable online-player-action verification requires a client action")
    if fabric_callback_player_action and (not player_action or not durable_player_action):
        raise RuntimeError("online Fabric callback verification requires a durable client action")
    if inventory_callback_player_action and (
        not player_action or durable_player_action or fabric_callback_player_action
    ):
        raise RuntimeError(
            "online inventory callback verification requires a non-durable client action"
        )
    if callback_after_write_crash and not (
        player_action and durable_player_action and fabric_callback_player_action
    ):
        raise RuntimeError("online callback after-write crash verification requires the durable Fabric callback action")
    if durable_inventory_callback_player_action and not (
        player_action and durable_player_action and not fabric_callback_player_action
    ):
        raise RuntimeError("durable online inventory callback verification requires a durable player action")
    if unknown_world_callback_handoff and not (
        player_action and durable_player_action and not fabric_callback_player_action
    ):
        raise RuntimeError("unknown world callback handoff requires a durable non-Fabric-callback player action")
    if world_handoff_failure and not unknown_world_callback_handoff:
        raise RuntimeError("unknown callback failure verification requires its handoff profile")
    if playerdata_after_force_crash and not (
        durable_inventory_callback_player_action and durable_player_action
    ):
        raise RuntimeError("playerdata force crash verification requires a durable inventory callback action")
    if playerdata_after_vanilla_backup_crash and not (
        durable_inventory_callback_player_action and durable_player_action
    ):
        raise RuntimeError("vanilla playerdata backup crash requires a durable inventory callback action")
    if durable_callback_recovery_reload and not (
        saved_air_reload or saved_air_and_inventory_reload or saved_gold_reload
    ):
        raise RuntimeError("durable startup recovery requires an authenticated saved-state reload profile")
    playerdata_callback_crash = playerdata_after_force_crash or playerdata_after_vanilla_backup_crash
    callback_process_crash = callback_after_write_crash or playerdata_callback_crash
    aborted_session = callback_process_crash or world_handoff_failure
    if sum((saved_air_reload, saved_air_and_inventory_reload, saved_gold_reload, saved_glass_reload)) > 1:
        raise RuntimeError("online saved-block reload verification must select exactly one block")
    if (
        saved_air_reload
        or saved_air_and_inventory_reload
        or saved_gold_reload
        or saved_glass_reload
    ) and (player_action or durable_player_action or inventory_callback_player_action):
        raise RuntimeError("online saved-block reload verification cannot include a player action")
    expected_profile = (
        "OnlineVerifySavedAirDurableRecovery"
        if durable_callback_recovery_reload and saved_air_reload
        else "OnlineVerifySavedGoldDurableRecovery"
        if durable_callback_recovery_reload and saved_gold_reload
        else "OnlineVerifySavedAirAndInventoryDurableRecovery"
        if durable_callback_recovery_reload
        else "OnlineVerifySavedAirAndInventory"
        if saved_air_and_inventory_reload
        else "OnlineInventoryCallback"
        if inventory_callback_player_action
        else "OnlineVerifySavedAir"
        if saved_air_reload
        else "OnlineVerifySavedGold"
        if saved_gold_reload
        else "OnlineVerifySavedGlass"
        if saved_glass_reload
        else "OnlineDurableFabricCallbackAfterWriteCrash"
        if callback_after_write_crash
        else "OnlineDurableInventoryCallbackAfterPlayerDataForceCrash"
        if playerdata_after_force_crash
        else "OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash"
        if playerdata_after_vanilla_backup_crash
        else "OnlineDurableInventoryCallback"
        if durable_inventory_callback_player_action
        else "OnlineDurableFabricCallbackGlassBreak"
        if fabric_callback_player_action
        else "OnlineDurableGlassBreak"
        if durable_player_action
        else "OnlineGlassBreak"
        if player_action
        else "OnlineTransportOnly"
    )
    expected_runtime_profile = (
        "online-authenticated-air-durable-recovery"
        if durable_callback_recovery_reload and saved_air_reload
        else "online-authenticated-gold-durable-recovery"
        if durable_callback_recovery_reload and saved_gold_reload
        else "online-authenticated-durable-callback-recovery"
        if durable_callback_recovery_reload
        else "online-authenticated-saved-air-and-player-inventory-readback"
        if saved_air_and_inventory_reload
        else "online-authenticated-fabric-inventory-callback-with-rust-receipt"
        if inventory_callback_player_action
        else "online-authenticated-durable-fabric-callback-after-write-crash"
        if callback_after_write_crash
        else "online-authenticated-playerdata-force-before-region-force-crash"
        if playerdata_after_force_crash
        else "online-authenticated-vanilla-playerdata-backup-before-install-crash"
        if playerdata_after_vanilla_backup_crash
        else "online-authenticated-durable-fabric-inventory-callback-with-rust-receipt"
        if durable_inventory_callback_player_action
        else "online-authenticated-durable-fabric-callback-glass-break-with-rust-receipt"
        if fabric_callback_player_action
        else
        "online-authenticated-durable-one-glass-break-with-rust-receipt"
        if durable_player_action
        else "online-authenticated-one-glass-break-with-rust-receipt"
        if player_action
        else "online-authenticated-transport-only"
    )
    auth_modes = [line for line in runtime_output.splitlines() if line.startswith(ONLINE_AUTH_MODE)]
    expected_auth_mode = re.compile(
        rf"^RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile={expected_profile} "
        r"mode=ONLINE bind=(127\.0\.0\.1:\d+) proxy_ip_validation=false$"
    )
    auth_match = expected_auth_mode.fullmatch(auth_modes[0]) if len(auth_modes) == 1 else None
    if auth_match is None:
        raise RuntimeError("M3 online profile did not prove explicit authenticated loopback binding")
    expected_server_address = auth_match.group(1)
    expected_connection_marker = f"Connecting to 127.0.0.1, {expected_server_address.rsplit(':', 1)[1]}"
    profile_markers = [
        line for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED ")
    ]
    if len(profile_markers) != 1 or f"profile={expected_runtime_profile}" not in profile_markers[0]:
        raise RuntimeError("M3 runtime did not start the requested online-authenticated profile")

    identity_markers = (
        (RUST_AUTHENTICATED, "Rust authenticated transport"),
        (RUST_PLAYER_OPENED, "Java player admission"),
        (RUST_PLAYER_BOUND, "Java ServerPlayerEntity bind"),
    )
    if not aborted_session:
        identity_markers += (
            (RUST_PLAYER_COMPLETE, "completed player session"),
            (RUST_PLAYER_RETIRED, "retired player session"),
        )
    identities = [
        _one_player_identity(runtime_output, marker, label)
        for marker, label in identity_markers
    ]
    if any(identity != identities[0] for identity in identities[1:]):
        raise RuntimeError(f"online Rust and Java session identities diverged: {identities!r}")
    bound_rows = [line for line in runtime_output.splitlines() if line.startswith(RUST_PLAYER_BOUND)]
    if len(bound_rows) != 1 or re.search(r"\bplayers=1\b", bound_rows[0]) is None:
        raise RuntimeError("online session did not bind exactly one Java ServerPlayerEntity")
    authenticated_username_hash = hashlib.sha256(
        identities[0][2].encode("utf-8")
    ).hexdigest()
    if client_report.get("licensedProfileUsernameSha256") != authenticated_username_hash:
        raise RuntimeError(
            "online authenticated username does not match the selected licensed Prism profile"
        )
    authenticated_profile_uuid_hash = hashlib.sha256(
        identities[0][1].encode("ascii")
    ).hexdigest()
    if client_report.get("licensedProfileUuidSha256") != authenticated_profile_uuid_hash:
        raise RuntimeError(
            "online authenticated UUID does not match the selected licensed Prism profile"
        )
    completions = [
        line for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session ")
    ]
    if aborted_session:
        if completions or any(
            line.startswith((RUST_PLAYER_COMPLETE, RUST_PLAYER_RETIRED))
            for line in runtime_output.splitlines()
        ):
            raise RuntimeError("aborted online profile unexpectedly emitted orderly session completion markers")
        transport_ready = [
            line for line in runtime_output.splitlines()
            if line.startswith(TRANSPORT_READY + " ")
        ]
        tick_counts = (
            re.search(r"rust_grants=(\d+) java_acks=(\d+)", transport_ready[0])
            if len(transport_ready) == 1
            else None
        )
    else:
        if len(completions) != 1:
            raise RuntimeError("online player session did not complete exactly one M3 transport profile")
        tick_counts = re.search(r"rust_grants=(\d+) java_acks=(\d+)", completions[0])
    if tick_counts is None or tick_counts.group(1) != tick_counts.group(2) or int(tick_counts.group(1)) == 0:
        raise RuntimeError("online player session did not preserve one-to-one Rust tick grants and Java ACKs")
    if callback_process_crash:
        if (
            client_report.get("expectedRuntimeExitCode")
            != (87 if playerdata_after_vanilla_backup_crash else 86 if playerdata_after_force_crash else 84)
            or client_report.get("runtimeExitCodeAfterAction")
            != (87 if playerdata_after_vanilla_backup_crash else 86 if playerdata_after_force_crash else 84)
        ):
            raise RuntimeError("licensed client report did not prove the exact expected runtime halt after its action")
    elif world_handoff_failure:
        if (
            client_report.get("expectedRuntimeExitCode") != 1
            or client_report.get("runtimeExitCodeAfterAction") != 1
        ):
            raise RuntimeError("unknown callback failure client report did not prove the fail-closed runtime exit")
        lines = runtime_output.splitlines()
        marker_patterns = (
            (
                r"RS_FABRIC_M3_WORLD_TIME_PERSISTENCE_QUARANTINED sequence=(\d+) "
                r"reason=java-world-cell-write-could-not-be-admitted"
            ),
            (r"RS_FABRIC_M3_TICK_STOPPED reason=post-commit-save-fence-rejected sequence=(\d+)"),
            (r"RS_FABRIC_M3_PLAYER_SAVE_QUARANTINED scope=all sequence=(\d+)"),
            (
                r"RS_FABRIC_M3_PLAYER_SAVE_QUARANTINED scope=single:"
                + re.escape(identities[0][1])
                + r" sequence=(\d+)"
            ),
            (
                r"RS_FABRIC_M3_SERVER_SAVE_QUARANTINED sequence=(\d+) flush=true "
                r"reason=unacknowledged-world-time"
            ),
            (
                r"RS_FABRIC_M3_QUARANTINED_SHUTDOWN_CHUNK_DRAIN_SKIPPED sequence=(\d+) "
                r"pending_chunks=true chunk_serialization=blocked"
            ),
            (
                r"RS_FABRIC_M3_QUARANTINED_CHUNK_BATCH_SAVE_SKIPPED sequence=(\d+) "
                r"flush=true dimension=minecraft:overworld chunks=all persistence=blocked"
            ),
        )
        marker_matches = [
            [re.fullmatch(pattern, line) for line in lines]
            for pattern in marker_patterns
        ]
        unique_matches = [
            [match for match in matches if match is not None]
            for matches in marker_matches
        ]
        if any(len(matches) != 1 for matches in unique_matches):
            raise RuntimeError(
                "unknown callback participant-readback mismatch did not stop and quarantine the exact world"
            )
        quarantined_sequences = {int(matches[0].group(1)) for matches in unique_matches}
        handoff_sequence = next(iter(quarantined_sequences)) if len(quarantined_sequences) == 1 else None
        gate_release = _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        gate_match = re.fullmatch(
            re.escape(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
            + r"tick_sequence=(\d+) operation_sequence=\d+ generation=\d+ "
            + r"position=-?\d+,-?\d+,-?\d+ durable_receipt=true",
            gate_release[0] if len(gate_release) == 1 else "",
        )
        failed_sessions = [
            line for line in runtime_output.splitlines()
            if line.startswith("PHASE4_SMOKE_FAILED M3 Rust player sessions ended outside the accepted boundary: ")
        ]
        expected_failure = re.fullmatch(
            r"PHASE4_SMOKE_FAILED M3 Rust player sessions ended outside the accepted boundary: "
            r"ready=true stop_requested=false active_session=true completed_sessions=0 required_sessions=1 "
            r"clock_opportunities=(\d+) clock_matched_grants=\1 grants=\1 acknowledgements=\1 "
            r"minimum_grant_interval_micros=Some\(\d+\) required_interval_micros=50000 "
            r"accepted_action_receipts=1 required_action_receipts=Some\(1\) tick_failure=None; "
            r"M3 server shutdown=already-stopped, acknowledged_ticks=Some\(\d+\), "
            r"stop_error=None, observation_error=None",
            failed_sessions[0] if len(failed_sessions) == 1 else "",
        )
        shutdown_complete = [
            line for line in lines
            if line.startswith("RS_FABRIC_M3_ERROR_SHUTDOWN_COMPLETE ")
        ]
        shutdown_match = re.fullmatch(
            r"RS_FABRIC_M3_ERROR_SHUTDOWN_COMPLETE server_stopped=true "
            r"shutdown=already-stopped acknowledged_ticks=Some\((\d+)\) "
            r"stop_error=None observation_error=None",
            shutdown_complete[0] if len(shutdown_complete) == 1 else "",
        )
        closed_sessions = _marker_lines(
            runtime_output, "RS_FABRIC_M3_RUST_PLAYER_CLOSED "
        )
        transport_ready = [
            line for line in lines
            if line.startswith(TRANSPORT_READY + " ")
        ]
        if (
            handoff_sequence is None
            or gate_match is None
            or handoff_sequence <= int(gate_match.group(1))
            or expected_failure is None
            or int(expected_failure.group(1)) != handoff_sequence
            or shutdown_match is None
            or int(shutdown_match.group(1)) != handoff_sequence
            or len(closed_sessions) != 1
            or closed_sessions[0]
            != "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=0 reason=Minecraft_server_stopped"
            or len(transport_ready) != 1
        ):
            raise RuntimeError("unknown callback failure did not end at the exact post-receipt tick boundary")
    else:
        for marker, label in ((RUST_PLAYER_COMPLETE, "completed"), (RUST_PLAYER_RETIRED, "retired")):
            rows = [line for line in runtime_output.splitlines() if line.startswith(marker)]
            if "rust_disconnect=true java_close=true" not in rows[0]:
                raise RuntimeError(f"online player session {label} did not close both Rust and Java sides")
    if (
        client_report.get("serverAddress") != expected_server_address
        or client_report.get("clientConnectionObserved") is not True
        or client_report.get("connectionLogMarker") != expected_connection_marker
        or not isinstance(client_report.get("screenshotSha256"), str)
        or re.fullmatch(r"[0-9a-f]{64}", client_report["screenshotSha256"]) is None
        or not isinstance(client_report.get("clientLogSha256"), str)
        or re.fullmatch(r"[0-9a-f]{64}", client_report["clientLogSha256"]) is None
        or client_report.get("visualWorldLoadReview") != "REQUIRED"
        or (player_action and not isinstance(client_report.get("playerAction"), dict))
        or (
            player_action
            and client_report.get("playerAction", {}).get("performed") is not True
        )
    ):
        raise RuntimeError(
            "licensed client report lacks the expected loopback target, captured screenshot, client-log digest, or required visual review marker"
        )

    generation, player_uuid, username = identities[0]
    tick_count_fields = (
        ("rustTickGrantsAtTransportReady", "javaTickAcknowledgementsAtTransportReady")
        if aborted_session
        else ("rustTickGrantsAtSessionComplete", "javaTickAcknowledgementsAtSessionComplete")
    )
    return {
        "connectionMode": "Valence Online",
        "loopbackOnly": True,
        "authenticatedRustProfileOpenedAsExactJavaPlayer": True,
        "javaServerPlayerBound": True,
        "playerIdentity": {
            "generation": generation,
            "uuidSha256": hashlib.sha256(player_uuid.encode("ascii")).hexdigest(),
            "usernameSha256": authenticated_username_hash,
            "rustJavaSessionIdentityMatched": True,
            "licensedProfileUsernameMatched": True,
            "licensedProfileUuidMatched": True,
        },
        tick_count_fields[0]: int(tick_counts.group(1)),
        tick_count_fields[1]: int(tick_counts.group(2)),
        "sessionClosedOnBothSides": not aborted_session,
        "expectedProcessHaltAfterAction": aborted_session,
        "licensedClient": {
            "serverAddress": client_report["serverAddress"],
            "connectionMarker": client_report["connectionLogMarker"],
            "visualWorldLoadReview": client_report["visualWorldLoadReview"],
            "automatedLoginWorldLoadVerdict": client_report.get(
                "automatedLoginWorldLoadVerdict", "UNVERIFIED_BY_AUTOMATION"
            ),
            "screenshot": client_report["screenshot"],
            "screenshotSha256": client_report["screenshotSha256"],
            "clientLogSha256": client_report["clientLogSha256"],
        },
    }


def _marker_payloads(runtime_output, marker):
    return [
        line.split(marker, 1)[1]
        for line in runtime_output.splitlines()
        if marker in line
    ]


def _marker_lines(runtime_output, marker):
    return [
        line[line.index(marker):]
        for line in runtime_output.splitlines()
        if marker in line
    ]


def _player_action_intent_match(line, *, phase):
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    return re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id=({uuid_pattern}) epoch=({uuid_pattern}) "
        + rf"operation_sequence=(\d+) idempotency_key=({uuid_pattern}) generation=(\d+) "
        + rf"uuid=({uuid_pattern}) phase={re.escape(phase)} position=(-?\d+),(-?\d+),(-?\d+) "
        + r"packet_sequence=(\d+)",
        line,
    )


def _m3_player_action_intent_chain(runtime_output):
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    pattern = re.compile(
        rf"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id=({uuid_pattern}) epoch=({uuid_pattern}) "
        + rf"operation_sequence=(\d+) idempotency_key=({uuid_pattern}) generation=(\d+) "
        + rf"uuid=({uuid_pattern}) phase=(start|abort|stop) position=(-?\d+),(-?\d+),(-?\d+) "
        + r"packet_sequence=(\d+)"
    )
    rows = _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
    matches = [pattern.fullmatch(row) for row in rows]
    if any(match is None for match in matches):
        raise RuntimeError("runtime action chain contains a malformed M3 player-action intent marker")
    return [
        (int(match.group(5)), match.group(7), int(match.group(3)), int(match.group(11)))
        for match in matches
    ]


def _verify_no_inventory_callback_evidence(runtime_output):
    callback_markers = (
        INVENTORY_CALLBACK_COMMITTED,
        "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ",
        "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER ",
        "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ",
    )
    if any(marker in runtime_output for marker in callback_markers):
        raise RuntimeError(
            "non-inventory online action profile emitted Fabric inventory callback evidence"
        )

    mod_lines = _marker_lines(runtime_output, INVENTORY_CALLBACK_MOD_LOADED)
    if not mod_lines:
        return
    if len(mod_lines) != 1:
        raise RuntimeError(
            "non-inventory online action profile emitted an enabled or malformed inventory probe marker"
        )
    marker = re.fullmatch(
        r"RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED enabled=false "
        r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        r"domain=player_inventory slot=0 item_id=(\d+) "
        r"inventory_packet_id=(\d+) off_thread_fault=false",
        mod_lines[0],
    )
    if marker is None or int(marker.group(1)) <= 0 or int(marker.group(2)) > 255:
        raise RuntimeError(
            "non-inventory online action profile emitted an enabled or malformed inventory probe marker"
        )


def verify_online_authenticated_player_action(
    runtime_output,
    client_report,
    auth_evidence,
    *,
    durable=False,
    fabric_callback=False,
    inventory_callback=False,
    durable_inventory_callback=False,
    unknown_world_callback=False,
    unknown_world_callback_failure=False,
    playerdata_force_crash=False,
    vanilla_playerdata_backup_crash=False,
):
    if fabric_callback and not durable:
        raise RuntimeError("online Fabric callback action verification requires a durable receipt")
    if inventory_callback and ((durable and not durable_inventory_callback) or fabric_callback):
        raise RuntimeError(
            "online inventory callback action verification requires its matching inventory durability profile"
        )
    if durable_inventory_callback and not (durable and inventory_callback and not fabric_callback):
        raise RuntimeError("durable inventory callback verification requires its durable inventory profile")
    if unknown_world_callback and not (durable and not inventory_callback and not fabric_callback):
        raise RuntimeError("unknown world callback handoff requires its durable world-action profile")
    if unknown_world_callback_failure and not unknown_world_callback:
        raise RuntimeError("unknown world callback failure requires its matching durable world-action profile")
    if playerdata_force_crash and not durable_inventory_callback:
        raise RuntimeError("playerdata force crash verification requires a durable inventory callback")
    if vanilla_playerdata_backup_crash and not durable_inventory_callback:
        raise RuntimeError("vanilla playerdata backup crash requires a durable inventory callback")
    expected_result_block = "minecraft:gold_block" if fabric_callback else "minecraft:air"
    snapshots = _marker_lines(runtime_output, PLAYER_ACTION_WORLD_SNAPSHOT)
    commits = _marker_lines(
        runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
    )
    world_changes = _marker_lines(runtime_output, PLAYER_ACTION_WORLD_CHANGE)
    receipts = [
        line for line in runtime_output.splitlines()
        if PLAYER_ACTION_RECEIPTS_ACCEPTED in line
    ]
    summaries = [
        line for line in runtime_output.splitlines()
        if "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY " in line
    ]
    expected_receipt_count = (
        0
        if playerdata_force_crash or vanilla_playerdata_backup_crash or unknown_world_callback_failure
        else 1
    )
    if not (
        len(snapshots) == len(commits) == len(world_changes) == 1
        and len(receipts) == expected_receipt_count
        and (len(summaries) == 0 if playerdata_force_crash or vanilla_playerdata_backup_crash else len(summaries) == 1)
    ):
        raise RuntimeError(
            "online-authenticated block action must have exactly one Rust snapshot, Java commit, "
            "and world change; Rust receipt/completion counts must match the selected shutdown boundary"
        )
    snapshot_line = snapshots[0]
    snapshot = re.fullmatch(
        r"RS_FABRIC_M3_RUST_WORLD_SNAPSHOT_ACCEPTED world_id=([^ ]+) epoch=([^ ]+) "
        r"idempotency_key=([^ ]+) sequence=(\d+) generation=(\d+) player_uuid=([^ ]+) "
        r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"block=(minecraft:air|minecraft:gold_block) state_id=(\d+) "
        r"action_receipt=v1:([^ ]+)",
        snapshot_line.split(" inventory_callback_receipt=", 1)[0],
    )
    inventory_receipt_match = re.search(
        r"(?:^| )inventory_callback_receipt=([^ ]+)$", snapshot_line
    )
    expected_inventory_receipt = (
        "v1:rsfabric_m3_inventory_probe:player_block_break_after:"
        "player_inventory:0:minecraft:air:0:minecraft:diamond:1"
    )
    if inventory_callback:
        if (
            inventory_receipt_match is None
            or inventory_receipt_match.group(1) != expected_inventory_receipt
        ):
            raise RuntimeError(
                "online Rust world snapshot lacks the exact single-diamond inventory callback receipt"
            )
    elif inventory_receipt_match is not None and inventory_receipt_match.group(1) != "none":
        raise RuntimeError(
            "online non-inventory action unexpectedly accepted an inventory callback receipt"
        )
    committed = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id=([^ ]+) epoch=([^ ]+) "
        r"operation_sequence=(\d+) idempotency_key=([^ ]+) generation=(\d+) uuid=([^ ]+) "
        r"dimension=minecraft:overworld position=(?:BlockPos|class_2338)"
        r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} expected=minecraft:glass "
        r"result=(minecraft:air|minecraft:gold_block) state_id=(\d+) "
        r"vanilla_handler=true server_thread=true durable=false",
        commits[0],
    )
    world_change = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE generation=(\d+) uuid=([^ ]+) "
        r"position=(?:BlockPos|class_2338|class_2339)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"from=minecraft:glass from_state_id=(\d+) to=(minecraft:air|minecraft:gold_block) "
        r"to_state_id=(\d+) "
        r"same_world=true players=1",
        world_changes[0],
    )
    if snapshot is None or committed is None or world_change is None:
        raise RuntimeError("online-authenticated block action contains a malformed transaction record")
    world_id, world_name = installed_world_identity(runtime_output, "online-authenticated player action")
    receipt = re.fullmatch(
        r"(\d+):([^:]+):(\d+):(\d+):(minecraft:[^:]+):(\d+)", snapshot.group(12)
    )
    position = tuple(map(int, snapshot.groups()[6:9]))
    committed_position = tuple(map(int, committed.groups()[6:9]))
    changed_position = tuple(map(int, world_change.groups()[2:5]))
    authenticated_identity = auth_evidence["playerIdentity"]
    rust_uuid_sha256 = hashlib.sha256(snapshot.group(6).lower().encode("ascii")).hexdigest()
    commit_uuid_sha256 = hashlib.sha256(committed.group(6).lower().encode("ascii")).hexdigest()
    change_uuid_sha256 = hashlib.sha256(world_change.group(2).lower().encode("ascii")).hexdigest()
    summary = (
        None
        if playerdata_force_crash or vanilla_playerdata_backup_crash
        else re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=(\d+) start_packets=1 stop_packets=1 "
            r"world_change=true action_transaction_committed=true",
            summaries[0][summaries[0].index("RS_FABRIC_M3_PLAYER_ACTION_SUMMARY "):],
        )
    )
    matches = (
        snapshot.group(1) == committed.group(1) == world_id
        and snapshot.group(2) == committed.group(2)
        and snapshot.group(5) == committed.group(5) == world_change.group(1)
        and int(snapshot.group(5)) == authenticated_identity["generation"]
        and snapshot.group(10) == committed.group(10) == world_change.group(7) == expected_result_block
        and snapshot.group(11) == committed.group(11) == world_change.group(8)
        and (int(snapshot.group(11)) > 0 if fabric_callback else snapshot.group(11) == "0")
        and rust_uuid_sha256 == commit_uuid_sha256 == change_uuid_sha256
        == authenticated_identity["uuidSha256"]
        and position == committed_position == changed_position
        and receipt is not None
        and receipt.group(1) == committed.group(3)
        and receipt.group(2) == committed.group(4)
        and int(receipt.group(3)) > 0
        and int(receipt.group(4)) > int(receipt.group(3))
        and receipt.group(5) == "minecraft:glass"
        and int(receipt.group(6)) == int(world_change.group(6))
        and (
            playerdata_force_crash
            or vanilla_playerdata_backup_crash
            or summary is not None and summary.group(1) == snapshot.group(5)
        )
        and client_report.get("playerAction") == {
            "performed": True,
            "button": "left",
            "target": "window-center",
            "holdSeconds": (
                ONLINE_DURABLE_INVENTORY_CALLBACK_CRASH_ACTION_HOLD_SECONDS
                if playerdata_force_crash or vanilla_playerdata_backup_crash
                else ONLINE_DURABLE_INVENTORY_CALLBACK_ACTION_HOLD_SECONDS
                if durable_inventory_callback
                else ONLINE_INVENTORY_CALLBACK_ACTION_HOLD_SECONDS
                if inventory_callback
                else ONLINE_UNKNOWN_WORLD_CALLBACK_ACTION_HOLD_SECONDS
                if unknown_world_callback
                else 1.0
            ),
        }
    )
    if not matches:
        raise RuntimeError(
            "online Prism identity, Rust snapshot/receipt, exact Java world projection, or real-client action diverged"
        )

    durable_evidence = None
    if durable and not playerdata_force_crash and not vanilla_playerdata_backup_crash:
        capability = _marker_payloads(runtime_output, PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY)
        baselines = _marker_payloads(runtime_output, PLAYER_ACTION_BASELINE_PREPARED)
        intents = _marker_payloads(runtime_output, PLAYER_ACTION_DURABLE_INTENT)
        armed = _marker_payloads(runtime_output, PLAYER_ACTION_DURABILITY_GATE_ARMED)
        staged = _marker_payloads(runtime_output, PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        accepted = _marker_payloads(runtime_output, WORLD_COMMIT_DURABLE_ACCEPTED)
        durable_receipts = _marker_payloads(runtime_output, WORLD_DURABLE_RECEIPT)
        receipt_scopes = _marker_payloads(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
        releases = _marker_payloads(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        if (
            len(capability) != 1
            or capability[0].strip() != "java_policy_enabled=true recovery_only=false"
        ):
            raise RuntimeError(
                "online durable action did not explicitly enable the durable player-action commit policy"
            )
        baseline = re.fullmatch(
            r"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:glass state_id=(\d+) "
            r"region_file_force=true region_directory_force=true region_readback=true "
            r"pre_mutation=true exact_player=true player_uuid=([0-9a-f-]{36})",
            baselines[0].strip(),
        ) if len(baselines) == 1 else None
        if baseline is None:
            raise RuntimeError(
                "online durable action requires one exact-player Glass baseline forced and read back before mutation"
            )
        if not (
            len(intents)
            == len(armed)
            == len(staged)
            == len(accepted)
            == len(durable_receipts)
            == len(receipt_scopes)
            == len(releases)
            == 1
        ):
            raise RuntimeError(
                "online durable action must persist one intent, stage one commit, accept one durable receipt, "
                "and release exactly one armed packet gate"
            )
        intent = re.fullmatch(
            r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
            r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
            r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
            rf"before=minecraft:glass before_state_id=(\d+) after={re.escape(expected_result_block)} "
            r"after_state_id=(\d+) "
            r"revision_authority=rust participant_readback=true file_force=true directory_force=true "
            r"chunk_save_held_until_ack=true before_vanilla_write=true digest=([0-9a-f]{64})",
            intents[0].strip(),
        )
        staged_record = re.fullmatch(
            r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
            r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
            r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
            rf"before=minecraft:glass before_state_id=(\d+) after={re.escape(expected_result_block)} "
            r"after_state_id=(\d+) "
            r"rust_accepted=true intent_forced_before_mutation=true chunk_save_held_until_ack=true "
            r"durable=false digest=([0-9a-f]{64})",
            staged[0].strip(),
        )
        durable_acceptance = re.fullmatch(
            r"sequence=(\d+) revision=(\d+) durable_revision=(\d+)", accepted[0].strip()
        )
        armed_gate = re.fullmatch(
            r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
            r"position=(-?\d+),(-?\d+),(-?\d+)",
            armed[0].strip(),
        )
        durable_receipt = re.fullmatch(
            r"world_id=([^ ]+) sequence=(\d+) revision=(\d+) "
            r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
            rf"after={re.escape(expected_result_block)} after_state_id=(\d+) global_flush=false "
            r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
            r"participant_readback=true participant_wal_cleared=true participant_file_force=true "
            r"participant_directory_force=true region_file_force=true region_directory_force=true "
            r"receipt_participant_file_force=true receipt_participant_directory_force=true "
            r"receipt_region_file_force=true receipt_region_directory_force=true chunk_clean_at_region_save=true "
            r"digest=([0-9a-f]{64}) durable=true",
            durable_receipts[0].strip(),
        )
        receipt_scope = re.fullmatch(
            r"sequence=(\d+) revision=(\d+) receipt_scope=exact_participant_artifacts "
            r"completion_scope=dimension_storage_io_barrier whole_world_flush_required=false global_flush=false "
            r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
            r"participant_and_region_forced=true playerdata_forced_if_transition=true "
            r"persisted_state_readback=true",
            receipt_scopes[0].strip() if len(receipt_scopes) == 1 else "",
        )
        gate_release = re.fullmatch(
            r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
            r"position=(-?\d+),(-?\d+),(-?\d+) durable_receipt=true",
            releases[0].strip(),
        )
        if any(
            item is None
            for item in (
                intent,
                staged_record,
                durable_acceptance,
                armed_gate,
                durable_receipt,
                receipt_scope,
                gate_release,
            )
        ):
            raise RuntimeError("online durable action contains a malformed WAL, receipt, region, or gate record")
        expected_position = tuple(map(int, position))
        records_match = (
            intent.groups()[:8] == staged_record.groups()[:8]
            and intent.group(9) == staged_record.group(9) == receipt.group(6)
            and intent.group(10) == staged_record.group(10) == durable_receipt.group(7)
            and intent.group(11) == staged_record.group(11) == durable_receipt.group(8)
            and intent.group(10) == snapshot.group(11)
            and (int(intent.group(10)) > 0 if fabric_callback else intent.group(10) == "0")
            and int(intent.group(1)) == int(snapshot.group(4))
            and int(intent.group(3)) == int(committed.group(3))
            and intent.group(4) == committed.group(4) == receipt.group(2)
            and intent.group(5) == snapshot.group(3)
            and tuple(map(int, intent.groups()[5:8])) == expected_position
            and tuple(map(int, baseline.groups()[:3])) == expected_position
            and int(baseline.group(4)) == int(intent.group(9))
            and hashlib.sha256(baseline.group(5).lower().encode("ascii")).hexdigest()
            == authenticated_identity["uuidSha256"]
            and intent.group(1) == armed_gate.group(1)
            and intent.group(3) == armed_gate.group(2)
            and int(armed_gate.group(3)) == int(authenticated_identity["generation"])
            and tuple(map(int, armed_gate.groups()[3:6])) == expected_position
            and staged_record.group(10) == durable_receipt.group(7)
            and staged_record.group(10) == intent.group(10)
            and durable_receipt.group(1) == world_id
            and int(durable_receipt.group(2)) == int(intent.group(1))
            and int(durable_receipt.group(3)) == int(intent.group(2))
            and int(receipt_scope.group(1)) == int(intent.group(1))
            and int(receipt_scope.group(2)) == int(intent.group(2))
            and int(durable_acceptance.group(1)) == int(intent.group(1))
            and int(durable_acceptance.group(2)) == int(intent.group(2))
            and int(durable_acceptance.group(3)) == int(intent.group(2))
            and tuple(map(int, durable_receipt.groups()[3:6])) == expected_position
            and int(gate_release.group(1)) == int(intent.group(1))
            and int(gate_release.group(2)) == int(intent.group(3))
            and int(gate_release.group(3)) == int(authenticated_identity["generation"])
            and tuple(map(int, gate_release.groups()[3:6])) == expected_position
        )
        if not records_match:
            raise RuntimeError("durable receipt/gate identities do not match the authenticated player action")
        intent_index = runtime_output.index(PLAYER_ACTION_DURABLE_INTENT)
        armed_index = runtime_output.index(PLAYER_ACTION_DURABILITY_GATE_ARMED)
        action_index = runtime_output.index("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
        staged_index = runtime_output.index(PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        accepted_index = runtime_output.index(WORLD_COMMIT_DURABLE_ACCEPTED)
        receipt_scope_index = runtime_output.index(WORLD_DURABLE_RECEIPT_SCOPE)
        receipt_index = runtime_output.index(WORLD_DURABLE_RECEIPT)
        release_index = runtime_output.index(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        if not (
            runtime_output.index(PLAYER_ACTION_BASELINE_PREPARED)
            < runtime_output.index(PLAYER_ACTION_DURABLE_INTENT)
            and
            intent_index
            < armed_index
            < action_index
            < staged_index
            < accepted_index
            < receipt_scope_index
            < receipt_index
            < release_index
        ):
            raise RuntimeError(
                "durable intent, action, staged commit, world readback, receipt, and FIFO packet release are out of order"
            )
        durable_evidence = {
            "initialBaselineForcedAndReadBack": True,
            "durableReceipt": True,
            "durableRevision": int(durable_acceptance.group(3)),
            "regionAndParticipantReadback": True,
            "clientPacketsReleasedAfterDurableReceipt": True,
            "intentBeforeVanillaMutation": True,
            "durableIntent": {
                "sequence": int(intent.group(1)),
                "revision": int(intent.group(2)),
                "operationSequence": int(intent.group(3)),
                "actionIdempotencyKey": intent.group(4),
                "tickIdempotencyKey": intent.group(5),
                "dimension": "minecraft:overworld",
                "position": list(expected_position),
                "beforeBlock": "minecraft:glass",
                "beforeStateId": int(intent.group(9)),
                "afterBlock": expected_result_block,
                "afterStateId": int(intent.group(10)),
                "digest": intent.group(11),
            },
        }
    elif playerdata_force_crash:
        capability = _marker_payloads(runtime_output, PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY)
        baselines = _marker_payloads(runtime_output, PLAYER_ACTION_BASELINE_PREPARED)
        intents = _marker_payloads(runtime_output, PLAYER_ACTION_DURABLE_INTENT)
        armed = _marker_payloads(runtime_output, PLAYER_ACTION_DURABILITY_GATE_ARMED)
        staged = _marker_payloads(runtime_output, PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        accepted = _marker_payloads(runtime_output, WORLD_COMMIT_DURABLE_ACCEPTED)
        durable_receipts = _marker_payloads(runtime_output, WORLD_DURABLE_RECEIPT)
        releases = _marker_payloads(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        force_crashes = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED "
        )
        if (
            len(capability) != 1
            or capability[0].strip() != "java_policy_enabled=true recovery_only=false"
            or len(baselines) != 1
            or len(intents) != 1
            or len(armed) != 1
            or len(staged) != 1
            or accepted
            or durable_receipts
            or _marker_payloads(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
            or releases
            or len(force_crashes) != 1
            or _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED")
            or client_report.get("expectedRuntimeExitCode") != 86
            or client_report.get("runtimeExitCodeAfterAction") != 86
        ):
            raise RuntimeError(
                "playerdata crash profile must halt after one forced callback participant and before region durability or gate release"
            )
        baseline = re.fullmatch(
            r"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:glass state_id=(\d+) "
            r"region_file_force=true region_directory_force=true region_readback=true "
            r"pre_mutation=true exact_player=true player_uuid=([0-9a-f-]{36})",
            baselines[0].strip(),
        )
        intent = re.fullmatch(
            r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
            r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
            r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
            r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
            r"revision_authority=rust participant_readback=true file_force=true directory_force=true "
            r"chunk_save_held_until_ack=true before_vanilla_write=true digest=([0-9a-f]{64})",
            intents[0].strip(),
        )
        staged_record = re.fullmatch(
            r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
            r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
            r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
            r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
            r"rust_accepted=true intent_forced_before_mutation=true chunk_save_held_until_ack=true "
            r"durable=false digest=([0-9a-f]{64})",
            staged[0].strip(),
        )
        armed_gate = re.fullmatch(
            r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
            r"position=(-?\d+),(-?\d+),(-?\d+)",
            armed[0].strip(),
        )
        force_crash = re.fullmatch(
            r"RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED "
            r"sequence=(\d+) operation_sequence=(\d+) file_force=true "
            r"directory_force=true rust_receipt_accepted=true",
            force_crashes[0],
        )
        if any(item is None for item in (baseline, intent, staged_record, armed_gate, force_crash)):
            raise RuntimeError("playerdata crash evidence contains a malformed intent or force boundary")
        expected_position = tuple(map(int, position))
        if not (
            intent.groups()[:10] == staged_record.groups()[:10]
            and intent.group(1) == snapshot.group(4) == force_crash.group(1)
            and intent.group(3) == committed.group(3) == force_crash.group(2)
            and intent.group(4) == committed.group(4) == receipt.group(2)
            and intent.group(5) == snapshot.group(3)
            and tuple(map(int, intent.groups()[5:8])) == expected_position
            and tuple(map(int, baseline.groups()[:3])) == expected_position
            and int(baseline.group(4)) == int(intent.group(9))
            and hashlib.sha256(baseline.group(5).lower().encode("ascii")).hexdigest()
            == authenticated_identity["uuidSha256"]
            and intent.group(1) == armed_gate.group(1)
            and intent.group(3) == armed_gate.group(2)
            and int(armed_gate.group(3)) == int(authenticated_identity["generation"])
            and tuple(map(int, armed_gate.groups()[3:6])) == expected_position
        ):
            raise RuntimeError("playerdata crash intent and forced callback do not match the exact player action")
        durable_evidence = {
            "initialBaselineForcedAndReadBack": True,
            "durableReceipt": False,
            "forcedPlayerDataReadback": True,
            "regionFileForce": False,
            "clientPacketsReleasedAfterDurableReceipt": False,
            "expectedFaultBoundary": "playerdata-force-before-region-force",
            "processExitCode": 86,
            "durableIntent": {
                "sequence": int(intent.group(1)),
                "revision": int(intent.group(2)),
                "operationSequence": int(intent.group(3)),
                "actionIdempotencyKey": intent.group(4),
                "tickIdempotencyKey": intent.group(5),
                "dimension": "minecraft:overworld",
                "position": list(expected_position),
                "beforeBlock": "minecraft:glass",
                "beforeStateId": int(intent.group(9)),
                "afterBlock": "minecraft:air",
                "afterStateId": 0,
                "digest": intent.group(10),
            },
        }
    elif vanilla_playerdata_backup_crash:
        capability = _marker_payloads(runtime_output, PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY)
        baselines = _marker_payloads(runtime_output, PLAYER_ACTION_BASELINE_PREPARED)
        intents = _marker_payloads(runtime_output, PLAYER_ACTION_DURABLE_INTENT)
        armed = _marker_payloads(runtime_output, PLAYER_ACTION_DURABILITY_GATE_ARMED)
        staged = _marker_payloads(runtime_output, PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        accepted = _marker_payloads(runtime_output, WORLD_COMMIT_DURABLE_ACCEPTED)
        durable_receipts = _marker_payloads(runtime_output, WORLD_DURABLE_RECEIPT)
        releases = _marker_payloads(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        crash_halts = _marker_lines(
            runtime_output, "RS_FABRIC_M3_VANILLA_PLAYERDATA_BACKUP_CRASH_HALT "
        )
        if (
            len(capability) != 1
            or capability[0].strip() != "java_policy_enabled=true recovery_only=false"
            or len(baselines) != 1
            or len(intents) != 1
            or len(armed) != 1
            or len(staged) != 1
            or accepted
            or durable_receipts
            or releases
            or len(crash_halts) != 1
            or "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED " in runtime_output
            or "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK " in runtime_output
            or "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED " in runtime_output
            or client_report.get("expectedRuntimeExitCode") != 87
            or client_report.get("runtimeExitCodeAfterAction") != 87
        ):
            raise RuntimeError(
                "vanilla backup crash must halt after dat-to-dat_old and before playerdata readback or world durability"
            )
        baseline = re.fullmatch(
            r"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:glass state_id=(\d+) "
            r"region_file_force=true region_directory_force=true region_readback=true "
            r"pre_mutation=true exact_player=true player_uuid=([0-9a-f-]{36})",
            baselines[0].strip(),
        )
        intent = re.fullmatch(
            r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
            r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
            r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
            r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
            r"revision_authority=rust participant_readback=true file_force=true directory_force=true "
            r"chunk_save_held_until_ack=true before_vanilla_write=true digest=([0-9a-f]{64})",
            intents[0].strip(),
        )
        staged_record = re.fullmatch(
            r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
            r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
            r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
            r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
            r"rust_accepted=true intent_forced_before_mutation=true chunk_save_held_until_ack=true "
            r"durable=false digest=([0-9a-f]{64})",
            staged[0].strip(),
        )
        armed_gate = re.fullmatch(
            r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
            r"position=(-?\d+),(-?\d+),(-?\d+)",
            armed[0].strip(),
        )
        crash_halt = re.fullmatch(
            r"RS_FABRIC_M3_VANILLA_PLAYERDATA_BACKUP_CRASH_HALT exit=87 "
            r"uuid=([0-9a-f-]{36}) incoming_temp=([0-9a-f-]{36}-[0-9]{1,20}\.dat) "
            r"dat_exists=false dat_old_exists=true "
            r"incoming_callback_temp=true incomplete_temp_injected=true "
            r"unverified_sidecar_injected=true wal_pending=true",
            crash_halts[0],
        )
        if any(item is None for item in (baseline, intent, staged_record, armed_gate, crash_halt)):
            raise RuntimeError("vanilla backup crash evidence contains a malformed WAL or file boundary")
        expected_position = tuple(map(int, position))
        if not (
            intent.groups()[:10] == staged_record.groups()[:10]
            and intent.group(1) == snapshot.group(4)
            and intent.group(3) == committed.group(3)
            and intent.group(4) == committed.group(4) == receipt.group(2)
            and intent.group(5) == snapshot.group(3)
            and tuple(map(int, intent.groups()[5:8])) == expected_position
            and tuple(map(int, baseline.groups()[:3])) == expected_position
            and int(baseline.group(4)) == int(intent.group(9))
            and hashlib.sha256(baseline.group(5).lower().encode("ascii")).hexdigest()
            == authenticated_identity["uuidSha256"]
            and hashlib.sha256(crash_halt.group(1).lower().encode("ascii")).hexdigest()
            == authenticated_identity["uuidSha256"]
            and crash_halt.group(2).startswith(crash_halt.group(1).lower() + "-")
            and intent.group(1) == armed_gate.group(1)
            and intent.group(3) == armed_gate.group(2)
            and int(armed_gate.group(3)) == int(authenticated_identity["generation"])
            and tuple(map(int, armed_gate.groups()[3:6])) == expected_position
        ):
            raise RuntimeError("vanilla backup crash did not match the exact authenticated callback WAL")
        durable_evidence = {
            "initialBaselineForcedAndReadBack": True,
            "durableReceipt": False,
            "forcedPlayerDataReadback": False,
            "regionFileForce": False,
            "clientPacketsReleasedAfterDurableReceipt": False,
            "expectedFaultBoundary": "vanilla-playerdata-dat-to-dat_old-before-temp-install",
            "processExitCode": 87,
            "incomingTemporaryFileName": crash_halt.group(2),
            "incompleteTemporaryInjected": True,
            "unverifiedUuidSidecarInjected": True,
            "durableIntent": {
                "sequence": int(intent.group(1)),
                "revision": int(intent.group(2)),
                "operationSequence": int(intent.group(3)),
                "actionIdempotencyKey": intent.group(4),
                "tickIdempotencyKey": intent.group(5),
                "dimension": "minecraft:overworld",
                "position": list(expected_position),
                "beforeBlock": "minecraft:glass",
                "beforeStateId": int(intent.group(9)),
                "afterBlock": "minecraft:air",
                "afterStateId": 0,
                "digest": intent.group(10),
            },
        }
    elif any(
        marker in runtime_output
        for marker in (
            PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY,
            PLAYER_ACTION_DURABLE_INTENT,
            PLAYER_ACTION_DURABILITY_GATE_ARMED,
            PLAYER_ACTION_DURABLE_COMMIT_STAGED,
            WORLD_COMMIT_DURABLE_ACCEPTED,
            WORLD_DURABLE_RECEIPT,
            PLAYER_ACTION_DURABILITY_GATE_RELEASED,
        )
    ):
        raise RuntimeError("non-durable online player-action profile emitted durable-commit evidence")
    fabric_callback_evidence = None
    callback_markers = (
        "RS_FABRIC_M3_FABRIC_MOD_EVENT_REGISTERED ",
        "RS_FABRIC_M3_FABRIC_MOD_MUTATION ",
        "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED ",
        "RS_FABRIC_M3_FABRIC_MOD_MUTATION_SUMMARY ",
    )
    if fabric_callback:
        registration = _marker_lines(runtime_output, callback_markers[0])
        mutations = _marker_lines(runtime_output, callback_markers[1])
        callback_grants = _marker_lines(runtime_output, callback_markers[2])
        mutation_summaries = _marker_lines(runtime_output, callback_markers[3])
        mutation = re.fullmatch(
            r"RS_FABRIC_M3_FABRIC_MOD_MUTATION event=PlayerBlockBreakEvents\.AFTER "
            r"generation=(\d+) uuid=([0-9a-fA-F-]{36}) dimension=minecraft:overworld "
            r"position=(?:BlockPos|class_2338|class_2339)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
            r"from=minecraft:glass from_state_id=(\d+) to=minecraft:gold_block "
            r"to_state_id=([1-9]\d*) exact_player=true exact_world=true server_thread=true "
            r"callback_block_entity=([^ ]+)",
            mutations[0],
        ) if len(mutations) == 1 else None
        callback_grant = re.fullmatch(
            r"RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED sequence=(\d+) "
            r"world_id=([^ ]+) epoch=([^ ]+) dimension=minecraft:overworld "
            r"position=(-?\d+),(-?\d+),(-?\d+) callback=rsfabric:player-block-break-after "
            r"before=minecraft:air state_id=0 after=minecraft:gold_block "
            r"state_id=([1-9]\d*) one_shot=true",
            callback_grants[0],
        ) if len(callback_grants) == 1 else None
        if (
            len(registration) != 1
            or registration[0] != "RS_FABRIC_M3_FABRIC_MOD_EVENT_REGISTERED event=PlayerBlockBreakEvents.AFTER"
            or mutation is None
            or callback_grant is None
            or mutation_summaries != ["RS_FABRIC_M3_FABRIC_MOD_MUTATION_SUMMARY count=1 world_change=true"]
            or int(callback_grant.group(1)) != int(snapshot.group(4))
            or callback_grant.group(2) != snapshot.group(1)
            or callback_grant.group(3) != snapshot.group(2)
            or tuple(map(int, callback_grant.groups()[3:6])) != position
            or callback_grant.group(7) != snapshot.group(11)
            or int(mutation.group(1)) != int(snapshot.group(5))
            or mutation.group(2).lower() != snapshot.group(6).lower()
            or tuple(map(int, mutation.groups()[2:5])) != position
            or mutation.group(7) != snapshot.group(11)
            or int(mutation.group(6)) != int(world_change.group(6))
        ):
            raise RuntimeError(
                "online durable action did not prove the exact registered Fabric AFTER callback and one-shot Rust Gold write"
            )
        callback_order = (
            runtime_output.index(PLAYER_ACTION_DURABLE_INTENT),
            runtime_output.index(PLAYER_ACTION_DURABILITY_GATE_ARMED),
            runtime_output.index(callback_markers[2]),
            runtime_output.index(callback_markers[1]),
            runtime_output.index("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "),
            runtime_output.index(PLAYER_ACTION_DURABLE_COMMIT_STAGED),
            runtime_output.index(WORLD_COMMIT_DURABLE_ACCEPTED),
            runtime_output.index(WORLD_DURABLE_RECEIPT),
            runtime_output.index(PLAYER_ACTION_DURABILITY_GATE_RELEASED),
        )
        if tuple(sorted(callback_order)) != callback_order:
            raise RuntimeError(
                "Fabric callback authorization, Gold mutation, durable world receipt, and packet release are out of order"
            )
        fabric_callback_evidence = {
            "registeredEvent": "PlayerBlockBreakEvents.AFTER",
            "exactAuthenticatedPlayerAndWorld": True,
            "rustOneShotGoldWriteAuthorized": True,
            "callbackMutationCount": 1,
            "callbackWriteStateId": int(mutation.group(7)),
        }
    elif any(marker in runtime_output for marker in callback_markers):
        raise RuntimeError("non-callback online player-action profile emitted Fabric callback evidence")
    inventory_callback_evidence = None
    if inventory_callback:
        callback_rows = _marker_lines(runtime_output, INVENTORY_CALLBACK_COMMITTED)
        summaries = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY "
        )
        persistence_rows = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER "
        )
        playerdata_rows = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK "
        )
        rust_playerdata_rows = _marker_lines(
            runtime_output, "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED "
        )
        mod_rows = _marker_lines(runtime_output, INVENTORY_CALLBACK_MOD_LOADED)
        callback = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_COMMITTED world_id=([^ ]+) "
            r"epoch=([^ ]+) operation_sequence=(\d+) idempotency_key=([^ ]+) "
            r"generation=(\d+) uuid=([0-9a-fA-F-]{36}) "
            r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            r"domain=player_inventory slot=0 before=minecraft:air:0 "
            r"after=minecraft:diamond:1 inventory_packet_id=(\d+) item_id=(\d+) "
            r"callback_mod=rsfabric_m3_inventory_probe server_thread=true exact_player=true "
            r"exact_world=true other_slots_unchanged=true",
            callback_rows[0] if len(callback_rows) == 1 else "",
        )
        persistence = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=fabric-callback "
            r"uuid=([0-9a-fA-F-]{36}) packet_id=(\d+) inventory_slot=0 screen_slot=36 "
            r"item=minecraft:diamond item_id=(\d+) count=1 empty_other_slots=true exact_player=true",
            persistence_rows[0] if len(persistence_rows) == 1 else "",
        )
        playerdata = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK world_id=([^ ]+) "
            r"epoch=([^ ]+) operation_sequence=(\d+) idempotency_key=([^ ]+) "
            r"generation=(\d+) uuid=([0-9a-fA-F-]{36}) "
            r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            r"slot=0 before=minecraft:air:0 after=minecraft:diamond:1 entries=1 playerdata_uuid_match=true "
            + (
                r"normal_save_readback=true file_force=true directory_force=true "
                r"rust_receipt_accepted=true sequence=(\d+) file_bytes=(\d+) sha256=([0-9a-f]{64})"
                if durable_inventory_callback
                else r"normal_save_readback=true file_bytes=(\d+) sha256=([0-9a-f]{64})"
            ),
            playerdata_rows[0]
            if len(playerdata_rows) == 1 and not vanilla_playerdata_backup_crash
            else "",
        )
        rust_playerdata = re.fullmatch(
            r"RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED sequence=(\d+) "
            r"operation_sequence=(\d+) generation=(\d+) player_uuid=([0-9a-fA-F-]{36}) "
            r"file_bytes=(\d+) sha256=([0-9a-f]{64}) file_force=true "
            r"directory_force=true exact_readback=true",
            rust_playerdata_rows[0] if len(rust_playerdata_rows) == 1 else "",
        ) if durable_inventory_callback and not vanilla_playerdata_backup_crash and len(rust_playerdata_rows) == 1 else None
        mod = re.fullmatch(
            r"RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED enabled=true "
            r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            r"domain=player_inventory slot=0 item_id=(\d+) inventory_packet_id=(\d+) "
            r"off_thread_fault=false",
            mod_rows[0] if len(mod_rows) == 1 else "",
        )
        if (
            callback is None
            or summaries != (
                []
                if playerdata_force_crash or vanilla_playerdata_backup_crash
                else ["RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false"]
            )
            or persistence is None
            or mod is None
            or callback.group(1) != snapshot.group(1)
            or callback.group(1) != world_id
            or callback.group(2) != snapshot.group(2)
            or int(callback.group(3)) != int(committed.group(3))
            or callback.group(4) != committed.group(4)
            or int(callback.group(5)) != int(snapshot.group(5))
            or callback.group(6).lower() != snapshot.group(6).lower()
            or callback.group(6).lower() != committed.group(6).lower()
            or persistence.group(1).lower() != callback.group(6).lower()
            or (not vanilla_playerdata_backup_crash and playerdata is None)
            or (
                vanilla_playerdata_backup_crash
                and (playerdata is not None or playerdata_rows or rust_playerdata_rows)
            )
            or (
                playerdata is not None
                and (
                    playerdata.group(1) != callback.group(1)
                    or playerdata.group(2) != callback.group(2)
                    or int(playerdata.group(3)) != int(callback.group(3))
                    or playerdata.group(4) != callback.group(4)
                    or int(playerdata.group(5)) != int(callback.group(5))
                    or playerdata.group(6).lower() != callback.group(6).lower()
                    or int(playerdata.group(8 if durable_inventory_callback else 7)) <= 0
                )
            )
            or callback.group(7) != persistence.group(2)
            or callback.group(7) != mod.group(2)
            or callback.group(8) != persistence.group(3)
            or callback.group(8) != mod.group(1)
            or (
                durable_inventory_callback and not vanilla_playerdata_backup_crash
                and (
                    rust_playerdata is None
                    or int(playerdata.group(7)) != int(snapshot.group(4))
                    or rust_playerdata.group(1) != playerdata.group(7)
                    or int(rust_playerdata.group(2)) != int(callback.group(3))
                    or int(rust_playerdata.group(3)) != int(callback.group(5))
                    or rust_playerdata.group(4).lower() != callback.group(6).lower()
                    or int(rust_playerdata.group(5)) != int(playerdata.group(8))
                    or rust_playerdata.group(6) != playerdata.group(9)
                )
            )
        ):
            raise RuntimeError(
                "online Rust inventory receipt, Fabric callback, exact player inventory, and registered Mod evidence diverged"
            )
        callback_order = (
            runtime_output.index(INVENTORY_CALLBACK_COMMITTED),
            runtime_output.index("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "),
            runtime_output.index(PLAYER_ACTION_WORLD_SNAPSHOT),
        )
        if not (tuple(sorted(callback_order)) == callback_order) or (
            not vanilla_playerdata_backup_crash
            and runtime_output.index(PLAYER_ACTION_WORLD_SNAPSHOT)
            > runtime_output.index("RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ")
        ):
            raise RuntimeError(
                "online inventory callback must precede its Java action commit, accepted Rust snapshot, "
                "and vanilla playerdata file readback"
            )
        inventory_callback_evidence = {
            "callbackId": "rsfabric_m3_inventory_probe:player_block_break_after",
            "domain": "player_inventory",
            "slot": 0,
            "before": {"item": "minecraft:air", "count": 0},
            "after": {"item": "minecraft:diamond", "count": 1},
            "sameActionIdentity": True,
            "exactAuthenticatedPlayerAndWorld": True,
            "playerUuid": callback.group(6).lower(),
            "serverObservedInventoryPacketId": int(callback.group(7)),
            "serverObservedDiamondItemId": int(callback.group(8)),
            "otherSlotsUnchanged": True,
            "playerDataFileReadback": None
            if vanilla_playerdata_backup_crash
            else {
                "normalSaveReadback": True,
                "playerUuidMatch": True,
                "inventoryEntries": 1,
                "fileBytes": int(playerdata.group(8 if durable_inventory_callback else 7)),
                "sha256": playerdata.group(9 if durable_inventory_callback else 8),
                "fileForce": durable_inventory_callback,
                "directoryForce": durable_inventory_callback,
                "rustReceiptAccepted": durable_inventory_callback,
            },
        }
    else:
        _verify_no_inventory_callback_evidence(runtime_output)
    crash_evidence = {}
    if playerdata_force_crash:
        crash_evidence = {
            "expectedFaultBoundary": "playerdata-force-before-region-force",
            "setterReturned": True,
            "forcedPlayerDataReadback": True,
            "regionFileForce": False,
            "processExitCode": 86,
            "recoveryBlock": "minecraft:glass",
            "recoveryStateId": int(baseline.group(4)),
            "durableIntent": durable_evidence["durableIntent"],
        }
    elif vanilla_playerdata_backup_crash:
        crash_evidence = {
            "expectedFaultBoundary": "vanilla-playerdata-dat-to-dat_old-before-temp-install",
            "playerDataFinalMissingAtHalt": True,
            "vanillaBackupPresentAtHalt": True,
            "callbackTemporaryFileExactAndBounded": True,
            "playerDataReadbackReceipt": False,
            "forcedPlayerDataReadback": False,
            "regionFileForce": False,
            "processExitCode": 87,
            "recoveryBlock": "minecraft:glass",
            "recoveryStateId": int(baseline.group(4)),
            "durableIntent": durable_evidence["durableIntent"],
        }
    return {
        "result": "PASS",
        "worldId": world_id,
        "worldName": world_name,
        "position": list(position),
        "beforeBlock": "minecraft:glass",
        "beforeStateId": int(receipt.group(6)),
        "afterBlock": expected_result_block,
        "afterStateId": int(snapshot.group(11)),
        "generation": int(snapshot.group(5)),
        "playerUuidSha256": rust_uuid_sha256,
        "receiptAcceptedCount": 1,
        "javaProjectionOnServerThread": True,
        "licensedClientActionPerformed": True,
        "durableReceipt": bool(durable_evidence and durable_evidence.get("durableReceipt")),
        "durableCommit": durable_evidence,
        "fabricCallback": fabric_callback_evidence,
        "inventoryCallback": inventory_callback_evidence,
        **crash_evidence,
    }


def verify_online_authenticated_fabric_callback_after_write_crash(
    runtime_output,
    client_report,
    auth_evidence,
):
    """Verify a real authenticated action halts exactly after the authorized Gold setter returns."""
    if (
        client_report.get("expectedRuntimeExitCode") != 84
        or client_report.get("runtimeExitCodeAfterAction") != 84
        or client_report.get("playerAction")
        != {
            "performed": True,
            "button": "left",
            "target": "window-center",
            "holdSeconds": 1.0,
        }
    ):
        raise RuntimeError("real licensed client did not perform the action and observe exact exit 84")

    def one(marker, label):
        rows = [line for line in runtime_output.splitlines() if line.startswith(marker)]
        if len(rows) != 1:
            raise RuntimeError(f"callback crash requires exactly one {label} marker; got {len(rows)}")
        return rows[0]

    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    baseline = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED position=(-?\d+),(-?\d+),(-?\d+) "
        rf"block=minecraft:glass state_id=(\d+) region_file_force=true region_directory_force=true "
        rf"region_readback=true pre_mutation=true exact_player=true player_uuid=({uuid_pattern})",
        one("RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED ", "forced Glass baseline"),
    )
    mutation_baseline = re.fullmatch(
        r"RS_FABRIC_M3_MUTATION_BASELINE_VERIFIED dimension=minecraft:overworld "
        r"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:glass state_id=(\d+) "
        r"chunk_worker_joined=true region_file_force=true region_directory_force=true exact_chunk_entry=true",
        one("RS_FABRIC_M3_MUTATION_BASELINE_VERIFIED ", "forced mutation baseline"),
    )
    capability = one(PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY, "durable commit capability")
    prepared = re.fullmatch(
        rf"RS_FABRIC_M3_RUST_WORLD_BLOCK_MUTATION_PREPARED sequence=(\d+) revision=(\d+) "
        rf"operation_sequence=(\d+) idempotency_key=({uuid_pattern}) generation=(\d+) "
        rf"player_uuid=({uuid_pattern}) dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"before=minecraft:glass intermediate_after=minecraft:air intermediate_state_id=0 "
        r"after=minecraft:gold_block after_state_id=([1-9]\d*) "
        r"writer=vanilla-setter-plus-fabric-callback",
        one("RS_FABRIC_M3_RUST_WORLD_BLOCK_MUTATION_PREPARED ", "Rust prepared mutation"),
    )
    intent = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_DURABLE_INTENT_PERSISTED sequence=(\d+) revision=(\d+) "
        rf"operation_sequence=(\d+) action_idempotency_key=({uuid_pattern}) tick_idempotency_key=({uuid_pattern}) "
        r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"before=minecraft:glass before_state_id=(\d+) after=minecraft:gold_block after_state_id=([1-9]\d*) "
        r"revision_authority=rust participant_readback=true file_force=true directory_force=true "
        r"chunk_save_held_until_ack=true before_vanilla_write=true digest=([0-9a-f]{64})",
        one(PLAYER_ACTION_DURABLE_INTENT, "durable intent"),
    )
    vanilla_grant = re.fullmatch(
        rf"RS_FABRIC_M3_RUST_WORLD_BLOCK_WRITE_AUTHORIZED sequence=(\d+) world_id=({uuid_pattern}) "
        rf"epoch=({uuid_pattern}) dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"before=minecraft:glass state_id=(\d+) after=minecraft:air state_id=0 one_shot=true",
        one("RS_FABRIC_M3_RUST_WORLD_BLOCK_WRITE_AUTHORIZED ", "Rust Vanilla write grant"),
    )
    callback_grant = re.fullmatch(
        rf"RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED sequence=(\d+) world_id=({uuid_pattern}) "
        rf"epoch=({uuid_pattern}) dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"callback=rsfabric:player-block-break-after before=minecraft:air state_id=0 "
        r"after=minecraft:gold_block state_id=([1-9]\d*) one_shot=true",
        one("RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED ", "Rust callback write grant"),
    )
    committed = re.fullmatch(
        rf"RS_FABRIC_M3_RUST_WORLD_MUTATION_COMMITTED sequence=(\d+) operation_sequence=(\d+) "
        rf"idempotency_key=({uuid_pattern}) world_id=({uuid_pattern}) epoch=({uuid_pattern}) "
        r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"before=minecraft:glass before_state_id=(\d+) vanilla_write_after=minecraft:air "
        r"vanilla_write_state_id=0 rust_committed_after=minecraft:gold_block "
        r"rust_committed_state_id=([1-9]\d*) revision=(\d+) projection_pending=true authority=rust",
        one("RS_FABRIC_M3_RUST_WORLD_MUTATION_COMMITTED ", "Rust world mutation commit"),
    )
    projected = re.fullmatch(
        rf"RS_FABRIC_M3_RUST_WORLD_MUTATION_PROJECTED world_id=({uuid_pattern}) "
        rf"epoch=({uuid_pattern}) sequence=(\d+) operation_sequence=(\d+) idempotency_key=({uuid_pattern}) "
        r"dimension=minecraft:overworld position=(?:BlockPos|class_2338)"
        r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"phase=vanilla_break after=minecraft:air after_state_id=0 "
        r"projection_adapter=true setter_body_count=1 physical_writer=java",
        one("RS_FABRIC_M3_RUST_WORLD_MUTATION_PROJECTED ", "Java Vanilla projection"),
    )
    java_callback_grant = re.fullmatch(
        rf"RS_FABRIC_M3_RUST_WORLD_CALLBACK_WRITE_AUTHORIZED sequence=(\d+) world_id=({uuid_pattern}) "
        rf"epoch=({uuid_pattern}) dimension=minecraft:overworld "
        r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"callback=rsfabric:player-block-break-after before=minecraft:air state_id=0 "
        r"after=minecraft:gold_block state_id=([1-9]\d*) one_shot=true",
        one("RS_FABRIC_M3_RUST_WORLD_CALLBACK_WRITE_AUTHORIZED ", "Java callback write grant"),
    )
    writes = [
        line for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED ")
    ]
    vanilla_write = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=(\d+) "
        rf"operation_sequence=(\d+) idempotency_key=({uuid_pattern}) dimension=minecraft:overworld "
        r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} phase=vanilla_break "
        r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        r"single_use=true physical_writer=vanilla-server-world wal_forced_before_write=true",
        next((line for line in writes if "phase=vanilla_break " in line), ""),
    )
    callback_write = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=(\d+) "
        rf"operation_sequence=(\d+) idempotency_key=({uuid_pattern}) dimension=minecraft:overworld "
        r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} phase=fabric_callback "
        r"before=minecraft:air before_state_id=0 after=minecraft:gold_block "
        r"after_state_id=([1-9]\d*) single_use=true callback=PlayerBlockBreakEvents\.AFTER "
        r"physical_writer=vanilla-server-world wal_forced_before_write=true",
        next((line for line in writes if "phase=fabric_callback " in line), ""),
    )
    halt = re.fullmatch(
        rf"RS_FABRIC_M3_FABRIC_CALLBACK_AFTER_WRITE_CRASH_HALT exit=84 tick_sequence=(\d+) "
        rf"operation_sequence=(\d+) world_id=({uuid_pattern}) epoch=({uuid_pattern}) "
        r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"callback=rsfabric:player-block-break-after before=minecraft:air before_state_id=0 "
        r"after=minecraft:gold_block after_state_id=([1-9]\d*) setter_return=true "
        r"region_file_force=false durable_receipt=false",
        one("RS_FABRIC_M3_FABRIC_CALLBACK_AFTER_WRITE_CRASH_HALT ", "setter-return halt"),
    )
    registration = _marker_lines(
        runtime_output, "RS_FABRIC_M3_FABRIC_MOD_EVENT_REGISTERED "
    )
    armed = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED tick_sequence=(\d+) "
        r"operation_sequence=(\d+) generation=(\d+) position=(-?\d+),(-?\d+),(-?\d+)",
        one(PLAYER_ACTION_DURABILITY_GATE_ARMED, "durability gate arm"),
    )
    malformed_records = [
        name
        for name, record in (
            ("forced Glass baseline", baseline),
            ("forced mutation baseline", mutation_baseline),
            ("prepared mutation", prepared),
            ("durable intent", intent),
            ("Vanilla write grant", vanilla_grant),
            ("callback write grant", callback_grant),
            ("Rust mutation commit", committed),
            ("Java Vanilla projection", projected),
            ("Java callback write grant", java_callback_grant),
            ("Vanilla write", vanilla_write),
            ("Fabric callback write", callback_write),
            ("after-write halt", halt),
            ("durability gate", armed),
        )
        if record is None
    ]
    if (
        baseline is None
        or mutation_baseline is None
        or capability != f"{PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}java_policy_enabled=true recovery_only=false"
        or prepared is None
        or intent is None
        or vanilla_grant is None
        or callback_grant is None
        or committed is None
        or projected is None
        or java_callback_grant is None
        or vanilla_write is None
        or callback_write is None
        or halt is None
        or armed is None
        or len(writes) != 2
        or registration != ["RS_FABRIC_M3_FABRIC_MOD_EVENT_REGISTERED event=PlayerBlockBreakEvents.AFTER"]
    ):
        detail = ", ".join(malformed_records) or "write count or exact Fabric event registration"
        raise RuntimeError(f"callback crash evidence is malformed: {detail}")

    baseline_position = tuple(map(int, baseline.groups()[:3]))
    position = tuple(map(int, intent.groups()[5:8]))
    sequence, revision, operation_sequence = map(int, intent.groups()[:3])
    action_key, tick_key = intent.group(4), intent.group(5)
    world_id, epoch = halt.group(3), halt.group(4)
    player_identity = auth_evidence["playerIdentity"]
    player_uuid_sha256 = hashlib.sha256(prepared.group(6).lower().encode("ascii")).hexdigest()
    correlations_match = (
        baseline_position == position == tuple(map(int, halt.groups()[4:7]))
        and int(baseline.group(4)) == int(intent.group(9))
        and int(mutation_baseline.group(4)) == int(baseline.group(4))
        and tuple(map(int, mutation_baseline.groups()[:3])) == position
        and hashlib.sha256(baseline.group(5).lower().encode("ascii")).hexdigest()
        == player_identity["uuidSha256"]
        and prepared.group(1) == intent.group(1) == vanilla_grant.group(1)
        and prepared.group(2) == intent.group(2)
        and prepared.group(3) == intent.group(3) == vanilla_write.group(2) == callback_write.group(2)
        and prepared.group(4) == action_key == vanilla_write.group(3) == callback_write.group(3)
        and int(prepared.group(5)) == int(vanilla_write.group(1)) == int(callback_write.group(1))
        == player_identity["generation"]
        and player_uuid_sha256 == hashlib.sha256(prepared.group(6).lower().encode("ascii")).hexdigest()
        and prepared.group(6).lower() == baseline.group(5).lower()
        and int(prepared.group(10)) == int(intent.group(10)) == int(callback_grant.group(7))
        == int(java_callback_grant.group(7)) == int(callback_write.group(7)) == int(halt.group(8))
        and int(intent.group(1)) == int(halt.group(1))
        and int(intent.group(3)) == int(halt.group(2))
        and int(intent.group(1)) == int(callback_grant.group(1)) == int(java_callback_grant.group(1))
        and int(intent.group(1)) == int(armed.group(1))
        and int(intent.group(3)) == int(armed.group(2))
        and int(prepared.group(5)) == int(armed.group(3))
        and tuple(map(int, armed.groups()[3:6])) == position
        and vanilla_grant.group(2) == callback_grant.group(2) == java_callback_grant.group(2) == world_id
        and vanilla_grant.group(3) == callback_grant.group(3) == java_callback_grant.group(3) == epoch
        and committed.group(4) == projected.group(1) == world_id
        and committed.group(5) == projected.group(2) == epoch
        and committed.group(1) == projected.group(3) == intent.group(1)
        and committed.group(2) == projected.group(4) == intent.group(3)
        and committed.group(3) == projected.group(5) == action_key
        and tuple(map(int, committed.groups()[5:8])) == position
        and tuple(map(int, projected.groups()[5:8])) == position
        and int(committed.group(9)) == int(baseline.group(4))
        and int(committed.group(10)) == int(halt.group(8))
        and int(committed.group(11)) == revision
        and tuple(map(int, vanilla_grant.groups()[3:6]))
        == tuple(map(int, callback_grant.groups()[3:6]))
        == tuple(map(int, java_callback_grant.groups()[3:6]))
        == tuple(map(int, vanilla_write.groups()[3:6]))
        == tuple(map(int, callback_write.groups()[3:6]))
        == position
        and int(vanilla_grant.group(7)) == int(baseline.group(4))
        and int(vanilla_write.group(7)) == int(baseline.group(4))
        and player_uuid_sha256 == player_identity["uuidSha256"]
        and tuple(map(int, prepared.groups()[6:9])) == position
        and tuple(map(int, java_callback_grant.groups()[3:6])) == position
    )
    if not correlations_match:
        raise RuntimeError("authenticated player, world epoch, WAL, write permits, position, and crash boundary diverged")

    forbidden_markers = (
        PLAYER_ACTION_WORLD_SNAPSHOT,
        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
        PLAYER_ACTION_WORLD_CHANGE,
        PLAYER_ACTION_RECEIPTS_ACCEPTED,
        PLAYER_ACTION_DURABLE_COMMIT_STAGED,
        WORLD_COMMIT_DURABLE_ACCEPTED,
        WORLD_DURABLE_RECEIPT,
        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
        "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ",
        PROFILE_COMPLETE,
        RUST_PLAYER_COMPLETE,
        RUST_PLAYER_RETIRED,
    )
    if any(marker in runtime_output for marker in forbidden_markers):
        raise RuntimeError("after-write halt emitted a durable receipt, orderly completion, or packet-gate release")
    ordered_markers = (
        "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED ",
        "RS_FABRIC_M3_MUTATION_BASELINE_VERIFIED ",
        PLAYER_ACTION_DURABLE_INTENT,
        PLAYER_ACTION_DURABILITY_GATE_ARMED,
        "RS_FABRIC_M3_RUST_WORLD_MUTATION_COMMITTED ",
        "RS_FABRIC_M3_RUST_WORLD_BLOCK_WRITE_AUTHORIZED ",
        "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED "
        "generation=" + str(player_identity["generation"]) + " ",
        "RS_FABRIC_M3_RUST_WORLD_MUTATION_PROJECTED ",
        "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED ",
        "RS_FABRIC_M3_RUST_WORLD_CALLBACK_WRITE_AUTHORIZED ",
        "phase=fabric_callback before=minecraft:air before_state_id=0 after=minecraft:gold_block ",
        "RS_FABRIC_M3_FABRIC_CALLBACK_AFTER_WRITE_CRASH_HALT ",
    )
    order = tuple(runtime_output.index(marker) for marker in ordered_markers)
    if tuple(sorted(order)) != order:
        raise RuntimeError("durable intent, exact Rust write permits, Fabric setter return, and halt are out of order")

    world_id_from_log, world_name = installed_world_identity(runtime_output, "online callback after-write crash")
    if world_id_from_log != world_id:
        raise RuntimeError("callback halt world identity differs from the installed saved world")
    return {
        "result": "PASS",
        "worldId": world_id,
        "worldName": world_name,
        "position": list(position),
        "beforeBlock": "minecraft:glass",
        "beforeStateId": int(baseline.group(4)),
        "callbackSetterBlock": "minecraft:gold_block",
        "callbackSetterStateId": int(halt.group(8)),
        "recoveryBlock": "minecraft:glass",
        "recoveryStateId": int(baseline.group(4)),
        "afterBlock": "minecraft:glass",
        "afterStateId": int(baseline.group(4)),
        "expectedFaultBoundary": "fabric-callback-after-write-before-region-force",
        "generation": player_identity["generation"],
        "playerUuidSha256": player_identity["uuidSha256"],
        "durableIntentForcedBeforeMutation": True,
        "rustAuthorizedVanillaAndCallbackWrites": True,
        "registeredFabricAfterCallback": True,
        "setterReturned": True,
        "processExitCode": 84,
        "regionFileForce": False,
        "durableReceipt": False,
        "packetGateReleased": False,
        "orderlySessionCompletion": False,
        "callbackTickSequence": int(halt.group(1)),
        "durableIntent": {
            "sequence": sequence,
            "revision": revision,
            "operationSequence": operation_sequence,
            "actionIdempotencyKey": action_key,
            "tickIdempotencyKey": tick_key,
            "dimension": "minecraft:overworld",
            "position": list(position),
            "beforeBlock": "minecraft:glass",
            "beforeStateId": int(baseline.group(4)),
            "afterBlock": "minecraft:gold_block",
            "afterStateId": int(intent.group(10)),
            "digest": intent.group(11),
        },
    }


def _verify_discarded_callback_fault_wal_recovery(runtime_output, previous_action):
    durable_intent = previous_action.get("durableIntent")
    if not isinstance(durable_intent, dict):
        raise RuntimeError("callback fault recovery lacks the verified durable intent identity")

    intent_rows = _marker_lines(runtime_output, WORLD_COMMIT_INTENT_RECOVERED)
    if len(intent_rows) != 1:
        raise RuntimeError(
            "callback fault reload requires exactly one discarded WAL intent recovery marker"
        )
    resolution_rows = _marker_lines(runtime_output, WORLD_COMMIT_RECOVERY_RESOLVED)
    if len(resolution_rows) != 1:
        raise RuntimeError(
            "callback fault reload requires exactly one durable WAL recovery resolution marker"
        )

    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    recovered = re.fullmatch(
        rf"RS_FABRIC_M3_WORLD_COMMIT_INTENT_RECOVERED outcome=discarded revision=(\d+) "
        rf"live_matches=initial-before world_id=({uuid_pattern}) sequence=(\d+) "
        r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"before=([^ ]+) before_state_id=(\d+) after=([^ ]+) after_state_id=(\d+) "
        r"digest=([0-9a-f]{64})",
        intent_rows[0],
    )
    if recovered is None:
        raise RuntimeError(
            "callback fault reload WAL intent recovery marker is malformed or not discarded"
        )

    resolved = re.fullmatch(
        rf"RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED outcome=discarded revision=(\d+) "
        r"block=minecraft:glass region_file_force=true region_directory_force=true "
        r"participant_readback=true participant_file_force=true participant_directory_force=true "
        r"region_file_absent=false "
        rf"digest=([0-9a-f]{{64}}) world_id=({uuid_pattern}) sequence=(\d+) "
        r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"before=([^ ]+) before_state_id=(\d+) after=([^ ]+) after_state_id=(\d+)",
        resolution_rows[0],
    )
    if resolved is None:
        raise RuntimeError(
            "callback fault reload WAL recovery resolution is malformed or lacks durable force/readback"
        )

    try:
        expected_position = tuple(durable_intent["position"])
        expected = (
            int(durable_intent["revision"]),
            previous_action["worldId"].lower(),
            int(durable_intent["sequence"]),
            expected_position,
            durable_intent["beforeBlock"],
            int(durable_intent["beforeStateId"]),
            durable_intent["afterBlock"],
            int(durable_intent["afterStateId"]),
            durable_intent["digest"],
        )
        recovered_identity = (
            int(recovered.group(1)),
            recovered.group(2).lower(),
            int(recovered.group(3)),
            tuple(map(int, recovered.groups()[3:6])),
            recovered.group(7),
            int(recovered.group(8)),
            recovered.group(9),
            int(recovered.group(10)),
            recovered.group(11),
        )
        resolved_identity = (
            int(resolved.group(1)),
            resolved.group(3).lower(),
            int(resolved.group(4)),
            tuple(map(int, resolved.groups()[4:7])),
            resolved.group(8),
            int(resolved.group(9)),
            resolved.group(10),
            int(resolved.group(11)),
            resolved.group(2),
        )
    except (KeyError, TypeError, ValueError) as exc:
        raise RuntimeError("callback fault recovery action has malformed durable intent identity") from exc

    if (
        durable_intent.get("dimension") != "minecraft:overworld"
        or expected_position != tuple(previous_action.get("position", ()))
        or recovered_identity != expected
        or resolved_identity != expected
    ):
        raise RuntimeError(
            "discarded WAL recovery sequence, revision, world, position, state, or digest differs from the durable intent"
        )

    readback_rows = _marker_lines(runtime_output, PLAYER_ACTION_PERSISTENCE_RELOADED)
    intent_offset = runtime_output.find(WORLD_COMMIT_INTENT_RECOVERED)
    resolution_offset = runtime_output.find(WORLD_COMMIT_RECOVERY_RESOLVED)
    readback_offset = runtime_output.find(PLAYER_ACTION_PERSISTENCE_RELOADED)
    if (
        len(readback_rows) != 1
        or not 0 <= intent_offset < resolution_offset < readback_offset
    ):
        raise RuntimeError(
            "discarded WAL intent must be forced and participant-read back before the saved Glass readback"
        )

    playerdata_recovery = None
    callback_evidence = previous_action.get("inventoryCallback")
    if isinstance(callback_evidence, dict):
        source_rows = _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE ")
        player_uuid = callback_evidence.get("playerUuid")
        fault_boundary = previous_action.get("expectedFaultBoundary")
        expected_source = (
            "vanilla-backup"
            if fault_boundary == "vanilla-playerdata-dat-to-dat_old-before-temp-install"
            else "canonical"
            if fault_boundary in (
                "playerdata-force-before-region-force",
                "playerdata-file-force-failure",
                "playerdata-readback-receipt-rejection",
            )
            else None
        )
        expected_source_file = (
            f"{player_uuid}.dat_old" if expected_source == "vanilla-backup" else f"{player_uuid}.dat"
        )
        source_match = re.fullmatch(
            rf"RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE uuid=({uuid_pattern}) "
            rf"source=(canonical|vanilla-backup) file=({re.escape(expected_source_file)})",
            source_rows[0] if len(source_rows) == 1 else "",
        )
        rows = _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED ")
        recovered_playerdata = re.fullmatch(
            rf"RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED world_id=({uuid_pattern}) "
            r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
            rf"player_uuid=({uuid_pattern}) outcome=discarded inventory_state=empty "
            r"file_force=true directory_force=true exact_readback=true",
            rows[0] if len(rows) == 1 else "",
        )
        empty_inventory_rows = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY "
        )
        empty_inventory = re.fullmatch(
            rf"RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY phase=verify-empty "
            rf"uuid=({uuid_pattern}) packet_id=(\d+) window_id=0 slot_count=46 "
            r"all_slots_empty=true exact_player=true",
            empty_inventory_rows[0] if len(empty_inventory_rows) == 1 else "",
        )
        if (
            expected_source is None
            or source_match is None
            or source_match.group(1).lower() != str(player_uuid).lower()
            or source_match.group(2) != expected_source
            or recovered_playerdata is None
            or empty_inventory is None
            or not isinstance(player_uuid, str)
            or recovered_playerdata.group(1).lower() != expected[1]
            or int(recovered_playerdata.group(2)) != expected[2]
            or int(recovered_playerdata.group(3)) != expected[0]
            or int(recovered_playerdata.group(4)) != int(durable_intent["operationSequence"])
            or recovered_playerdata.group(5).lower() != player_uuid.lower()
            or empty_inventory.group(1).lower() != player_uuid.lower()
            or hashlib.sha256(player_uuid.lower().encode("ascii")).hexdigest()
            != previous_action.get("playerUuidSha256")
        ):
            raise RuntimeError(
                "playerdata WAL recovery did not use its canonical or vanilla backup source and verify the "
                "exact authenticated player's empty inventory"
            )
        source_offset = runtime_output.find("RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE ")
        playerdata_offset = runtime_output.find("RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED ")
        if not 0 <= source_offset < playerdata_offset < intent_offset < resolution_offset < readback_offset:
            raise RuntimeError(
                "verified playerdata source and participant must be reconciled before resolving the world WAL "
                "and reading Glass"
            )
        playerdata_recovery = {
            "outcome": "discarded",
            "inventory": "empty",
            "emptyInventoryPacketId": int(empty_inventory.group(2)),
            "recoverySource": source_match.group(2),
            "recoverySourceFile": source_match.group(3),
            "sameAuthenticatedPlayer": True,
            "fileForce": True,
            "directoryForce": True,
            "exactReadback": True,
            "emptyInventoryReadback": True,
        }

    return {
        "outcome": "discarded",
        "liveMatches": "initial-before",
        "revision": expected[0],
        "worldId": expected[1],
        "sequence": expected[2],
        "dimension": "minecraft:overworld",
        "position": list(expected[3]),
        "beforeBlock": expected[4],
        "beforeStateId": expected[5],
        "afterBlock": expected[6],
        "afterStateId": expected[7],
        "digest": expected[8],
        "regionFileForce": True,
        "regionDirectoryForce": True,
        "participantReadback": True,
        "participantFileForce": True,
        "participantDirectoryForce": True,
        "regionFileAbsent": False,
        "resolvedBeforeSavedGlassReadback": True,
        "playerdataRecovery": playerdata_recovery,
    }


def _verify_promoted_durable_force_failure_wal_recovery(runtime_output, previous_action):
    """Require the already-written Air/Diamond after-image to be forced and promoted on restart."""
    durable_intent = previous_action.get("durableIntent")
    callback = previous_action.get("inventoryCallback")
    if not isinstance(durable_intent, dict) or not isinstance(callback, dict):
        raise RuntimeError("durable-force recovery lacks the exact action and callback WAL identities")

    try:
        expected_position = tuple(durable_intent["position"])
        expected = (
            int(durable_intent["revision"]),
            str(previous_action["worldId"]).lower(),
            int(durable_intent["sequence"]),
            expected_position,
            durable_intent["beforeBlock"],
            int(durable_intent["beforeStateId"]),
            durable_intent["afterBlock"],
            int(durable_intent["afterStateId"]),
            durable_intent["digest"],
        )
        player_uuid = str(callback["playerUuid"]).lower()
        packet_id = int(callback["expectedInventoryPacketId"])
        item_id = int(callback["expectedInventoryItemId"])
    except (KeyError, TypeError, ValueError) as exc:
        raise RuntimeError("durable-force recovery action has malformed WAL or inventory identity") from exc
    if (
        durable_intent.get("dimension") != "minecraft:overworld"
        or expected_position != tuple(previous_action.get("position", ()))
        or durable_intent.get("afterBlock") != "minecraft:air"
        or durable_intent.get("afterStateId") != 0
        or callback.get("after") != {"item": "minecraft:diamond", "count": 1}
        or not isinstance(callback.get("playerDataFileReadback"), dict)
        or callback["playerDataFileReadback"].get("rustReceiptAccepted") is not True
        or packet_id <= 0
        or item_id <= 0
        or re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", player_uuid) is None
        or hashlib.sha256(player_uuid.encode("ascii")).hexdigest()
        != previous_action.get("playerUuidSha256")
    ):
        raise RuntimeError("durable-force recovery did not retain the exact forced Diamond participant and Air target")

    def one(marker, label):
        rows = _marker_lines(runtime_output, marker)
        if len(rows) != 1:
            raise RuntimeError(f"durable-force recovery requires exactly one {label}; got {len(rows)}")
        return rows[0]

    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    intent = re.fullmatch(
        rf"{re.escape(WORLD_COMMIT_INTENT_RECOVERED)}outcome=promoted revision=(\d+) live_matches=pending",
        one(WORLD_COMMIT_INTENT_RECOVERED, "promoted WAL intent"),
    )
    resolved = re.fullmatch(
        rf"{re.escape(WORLD_COMMIT_RECOVERY_RESOLVED)}outcome=promoted revision=(\d+) "
        r"block=([^ ]+) region_file_force=true region_directory_force=true "
        r"participant_readback=true participant_file_force=true participant_directory_force=true "
        rf"region_file_absent=false digest=([0-9a-f]{{64}}) world_id=({uuid_pattern}) sequence=(\d+) "
        r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"before=([^ ]+) before_state_id=(\d+) after=([^ ]+) after_state_id=(\d+)",
        one(WORLD_COMMIT_RECOVERY_RESOLVED, "forced promoted WAL resolution"),
    )
    expected_identity = (
        expected[0], expected[1], expected[2], *expected[3], expected[4], expected[5],
        expected[6], expected[7], expected[8],
    )
    resolved_identity = (
        int(resolved.group(1)), resolved.group(4).lower(), int(resolved.group(5)),
        *map(int, resolved.groups()[5:8]), resolved.group(9), int(resolved.group(10)),
        resolved.group(11), int(resolved.group(12)), resolved.group(3),
    ) if resolved is not None else None
    if (
        intent is None
        or resolved is None
        or int(intent.group(1)) != expected[0]
        or resolved_identity != expected_identity
        or resolved.group(2) != durable_intent["afterBlock"]
        or int(resolved.group(12)) != int(durable_intent["afterStateId"])
    ):
        raise RuntimeError("durable-force recovery did not promote and force the exact WAL after-image")

    source = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE uuid=({uuid_pattern}) "
        rf"source=canonical file=({re.escape(player_uuid + '.dat')})",
        one("RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE ", "canonical playerdata source"),
    )
    playerdata = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED world_id=({uuid_pattern}) "
        rf"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) player_uuid=({uuid_pattern}) "
        "outcome=promoted inventory_state=minecraft:diamondx1 "
        "file_force=true directory_force=true exact_readback=true",
        one("RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED ", "promoted playerdata WAL"),
    )
    inventory = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
        rf"uuid=({uuid_pattern}) packet_id={packet_id} inventory_slot=0 screen_slot=36 "
        rf"item=minecraft:diamond item_id={item_id} count=1 empty_other_slots=true exact_player=true",
        one("RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER ", "same-player Diamond readback"),
    )
    mod = re.fullmatch(
        r"RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED enabled=true "
        r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        rf"domain=player_inventory slot=0 item_id={item_id} inventory_packet_id={packet_id} "
        r"off_thread_fault=false",
        one(INVENTORY_CALLBACK_MOD_LOADED, "same inventory callback Mod"),
    )
    if (
        source is None
        or source.group(1).lower() != player_uuid
        or playerdata is None
        or playerdata.group(1).lower() != expected[1]
        or int(playerdata.group(2)) != expected[2]
        or int(playerdata.group(3)) != expected[0]
        or int(playerdata.group(4)) != int(durable_intent["operationSequence"])
        or playerdata.group(5).lower() != player_uuid
        or inventory is None
        or inventory.group(1).lower() != player_uuid
        or mod is None
        or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY ")
    ):
        raise RuntimeError("durable-force recovery did not promote the canonical Diamond playerdata for the same player")

    readbacks = _marker_lines(runtime_output, PLAYER_ACTION_PERSISTENCE_RELOADED)
    readback = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
        + r"position=(?:BlockPos|class_2338|class_2339)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"block=minecraft:air state_id=0 loaded=true write=false view_match=(true|false) "
        rf"exact_player=true player_uuid=({re.escape(player_uuid)})",
        readbacks[0] if len(readbacks) == 1 else "",
    )
    source_offset = runtime_output.find("RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE ")
    playerdata_offset = runtime_output.find("RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED ")
    intent_offset = runtime_output.find(WORLD_COMMIT_INTENT_RECOVERED)
    resolution_offset = runtime_output.find(WORLD_COMMIT_RECOVERY_RESOLVED)
    readback_offset = runtime_output.find(PLAYER_ACTION_PERSISTENCE_RELOADED)
    if (
        readback is None
        or tuple(map(int, readback.groups()[:3])) != expected_position
        or not 0 <= source_offset < playerdata_offset < intent_offset < resolution_offset < readback_offset
    ):
        raise RuntimeError("promoted region and playerdata receipts were not forced before the same-player Air readback")

    return {
        "outcome": "promoted",
        "liveMatches": "pending",
        "revision": expected[0],
        "worldId": expected[1],
        "sequence": expected[2],
        "dimension": "minecraft:overworld",
        "position": list(expected_position),
        "beforeBlock": expected[4],
        "beforeStateId": expected[5],
        "afterBlock": expected[6],
        "afterStateId": expected[7],
        "digest": expected[8],
        "regionFileForce": True,
        "regionDirectoryForce": True,
        "participantReadback": True,
        "participantFileForce": True,
        "participantDirectoryForce": True,
        "regionFileAbsent": False,
        "resolvedBeforeSavedAirReadback": True,
        "playerdataRecovery": {
            "outcome": "promoted",
            "inventory": "diamond",
            "inventoryPacketId": packet_id,
            "inventoryItemId": item_id,
            "recoverySource": "canonical",
            "recoverySourceFile": source.group(2),
            "sameAuthenticatedPlayer": True,
            "fileForce": True,
            "directoryForce": True,
            "exactReadback": True,
            "diamondInventoryReadback": True,
        },
    }


def _verify_participant_candidate_prepared(
    runtime_output, revision, chunk_x, chunk_z, digest, *, allow_saved_after_candidate=False
):
    rows = _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED ")
    candidate = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED revision=(\d+) "
        r"chunk_x=(-?\d+) chunk_z=(-?\d+) region_worker_complete=true "
        r"region_file_force=true region_directory_force=true candidate_serialized=true "
        r"candidate_wal_cleared=true canonical_wal_preserved=true "
        r"participant_file_force_pending=true digest=([0-9a-f]{64})",
        rows[0] if len(rows) == 1 else "",
    )
    saved_rows = _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED ")
    saved = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED revision=(\d+) chunk_x=(-?\d+) chunk_z=(-?\d+) "
        r"region_worker_complete=true region_file_force=true region_directory_force=true "
        r"participant_file_force=true participant_directory_force=true participant_readback=true "
        r"pending_wal_cleared=true digest=([0-9a-f]{64})",
        saved_rows[0] if len(saved_rows) == 1 else "",
    )
    if (
        candidate is None
        or (int(candidate.group(1)), int(candidate.group(2)), int(candidate.group(3)), candidate.group(4))
        != (int(revision), int(chunk_x), int(chunk_z), digest)
        or (
            saved_rows
            and (
                not allow_saved_after_candidate
                or saved is None
                or (int(saved.group(1)), int(saved.group(2)), int(saved.group(3)), saved.group(4))
                != (int(revision), int(chunk_x), int(chunk_z), digest)
                or runtime_output.index(rows[0]) >= runtime_output.index(saved_rows[0])
            )
        )
    ):
        raise RuntimeError(
            "participant candidate/WAL evidence does not match one exact prepared candidate while preserving "
            "the canonical WAL and expected publication state"
        )
    return candidate


def _verify_published_participant_candidate_recovery(
    runtime_output, client_output, client_report, previous_action
):
    """Prove restart loads the exact candidate atomically published before its directory-force failure."""
    durable_intent = previous_action.get("durableIntent")
    callback = previous_action.get("inventoryCallback")
    final_durability = previous_action.get("participantFinalDurability")
    if (
        not isinstance(durable_intent, dict)
        or not isinstance(callback, dict)
        or not isinstance(final_durability, dict)
        or final_durability.get("candidatePublished") is not True
        or final_durability.get("stagingFileForce") is not True
        or final_durability.get("stagingDirectoryForce") is not True
        or final_durability.get("canonicalDirectoryForce") is not False
        or final_durability.get("canonicalPathReadback") is not False
    ):
        raise RuntimeError("published-candidate recovery lacks its exact post-replacement failure boundary")

    expected_position = tuple(durable_intent.get("position", ()))
    if len(expected_position) != 3 or any(type(value) is not int for value in expected_position):
        raise RuntimeError("published-candidate recovery has an invalid exact world position")
    expected_world = str(previous_action.get("worldId", "")).lower()
    player_uuid = str(callback.get("playerUuid", "")).lower()
    expected_sequence = int(durable_intent["sequence"])
    expected_revision = int(durable_intent["revision"])
    expected_digest = str(durable_intent["digest"])
    packet_id = int(callback.get("expectedInventoryPacketId", 0))
    item_id = int(callback.get("expectedInventoryItemId", 0))

    def one(marker, label):
        rows = _marker_lines(runtime_output, marker)
        if len(rows) != 1:
            raise RuntimeError(f"published-candidate recovery requires exactly one {label}; got {len(rows)}")
        return rows[0]

    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    baseline = re.fullmatch(
        rf"RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED world_id=({uuid_pattern}) "
        r"sequence=(\d+) revision=(\d+) dimension=minecraft:overworld "
        r"position=(-?\d+),(-?\d+),(-?\d+) after=minecraft:air after_state_id=0 "
        r"checkpoint_present=true digest=([0-9a-f]{64})",
        one("RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED ", "restored committed candidate"),
    )
    inventory = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
        rf"uuid=({re.escape(player_uuid)}) packet_id={packet_id} inventory_slot=0 screen_slot=36 "
        rf"item=minecraft:diamond item_id={item_id} count=1 empty_other_slots=true exact_player=true",
        one("RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER ", "same-player Diamond inventory"),
    )
    mod = re.fullmatch(
        r"RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED enabled=true "
        r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        rf"domain=player_inventory slot=0 item_id={item_id} inventory_packet_id={packet_id} "
        r"off_thread_fault=false",
        one(INVENTORY_CALLBACK_MOD_LOADED, "inventory callback Mod"),
    )
    readback = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
        r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"block=minecraft:air state_id=0 loaded=true write=false view_match=(true|false) "
        rf"exact_player=true player_uuid=({re.escape(player_uuid)})",
        one(PLAYER_ACTION_PERSISTENCE_RELOADED, "same-player Air readback"),
    )
    sessions = _marker_lines(runtime_output, SESSION_COMPLETE)
    session = re.fullmatch(
        rf"{re.escape(SESSION_COMPLETE)}\s+generation=(\d+) uuid=({uuid_pattern}) username=M3Installed "
        r"rust_packets_to_java=\d+ java_packets_to_rust=\d+ java_outbound_bytes=\d+ "
        r"rust_disconnect=true java_close=true",
        sessions[0] if len(sessions) == 1 else "",
    )
    runtime_profile = _marker_lines(runtime_output, "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED ")
    expected_runtime_profile = (
        "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
        "authority=one-leased-world owner=java transport=Rust profile=offline-durable-callback-recovery"
    )
    auth_rows = _marker_lines(runtime_output, ONLINE_AUTH_MODE)
    auth = re.fullmatch(
        rf"{re.escape(ONLINE_AUTH_MODE)}profile=VerifySavedAirAndInventoryDurableRecovery "
        rf"\{{ position: \({expected_position[0]}, {expected_position[1]}, {expected_position[2]}\) \}} "
        r"mode=OFFLINE bind=(127\.0\.0\.1:\d+) proxy_ip_validation=false",
        auth_rows[0] if len(auth_rows) == 1 else "",
    )
    transport_rows = _marker_lines(runtime_output, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ")
    transport_identity = transport_rows[0].split()[:4] if len(transport_rows) == 1 else []
    inventory_packets = [
        line for line in client_output.splitlines() if line.startswith(INVENTORY_SYNC_RECEIVED)
    ]
    inventory_packet = re.fullmatch(
        rf"INVENTORY_SYNC_RECEIVED packet_id={packet_id} window_id=0 revision=\d+ slot_count=46 "
        rf"slot=36 item_id={item_id} count=1 observations=\d+",
        inventory_packets[0] if len(inventory_packets) == 1 else "",
    )
    baseline_matches = (
        baseline is not None
        and baseline.group(1).lower() == expected_world
        and int(baseline.group(2)) == expected_sequence
        and int(baseline.group(3)) == expected_revision
        and tuple(map(int, baseline.groups()[3:6])) == expected_position
        and baseline.group(7) == expected_digest
    )
    baseline_offset = runtime_output.find("RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED ")
    inventory_offset = runtime_output.find("RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload ")
    readback_offset = runtime_output.find(PLAYER_ACTION_PERSISTENCE_RELOADED)
    world_id, _ = installed_world_identity(runtime_output, "published participant candidate recovery")
    if (
        len(expected_position) != 3
        or packet_id <= 0
        or item_id <= 0
        or not baseline_matches
        or inventory is None
        or mod is None
        or readback is None
        or tuple(map(int, readback.groups()[:3])) != expected_position
        or session is None
        or int(session.group(1)) != previous_action.get("sessionGenerations", [None])[0]
        or session.group(2).lower() != player_uuid
        or runtime_profile != [expected_runtime_profile]
        or auth is None
        or transport_identity
        != [
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING",
            f"address={auth.group(1) if auth is not None else ''}",
            "protocol=763",
            "authentication=valence",
        ]
        or world_id.lower() != expected_world
        or inventory_packet is None
        or client_report.get("status", {}).get("version", {}).get("protocol") != 763
        or _marker_lines(runtime_output, WORLD_COMMIT_INTENT_RECOVERED)
        or _marker_lines(runtime_output, WORLD_COMMIT_RECOVERY_RESOLVED)
        or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED ")
        or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE ")
        or not 0 <= baseline_offset < inventory_offset
        or not 0 <= baseline_offset < readback_offset
    ):
        raise RuntimeError(
            "restart did not load the exact already-published participant candidate and same-player Air/Diamond state"
        )
    return {
        "outcome": "candidate-already-committed",
        "liveMatches": "committed",
        "revision": expected_revision,
        "worldId": expected_world,
        "sequence": expected_sequence,
        "dimension": "minecraft:overworld",
        "position": list(expected_position),
        "beforeBlock": durable_intent["beforeBlock"],
        "beforeStateId": durable_intent["beforeStateId"],
        "afterBlock": "minecraft:air",
        "afterStateId": 0,
        "digest": expected_digest,
        "participantCandidatePublishedBeforeFailure": True,
        "participantCanonicalDirectoryForceSucceeded": False,
        "committedCandidateRestoredWithoutWalPromotion": True,
        "playerdataRecovery": {
            "outcome": "already-durable-canonical",
            "inventory": "diamond",
            "inventoryPacketId": packet_id,
            "inventoryItemId": item_id,
            "samePlayer": True,
            "canonicalSource": True,
        },
    }


def verify_offline_playerdata_force_crash_recovery(
    runtime_output,
    client_output,
    client_report,
    previous_action,
    *,
    force_failure=False,
    receipt_rejection=False,
    region_force_failure_boundary=None,
    participant_force_failure_boundary=None,
):
    """Prove failed durability recovers one exact, same-world block and inventory state."""
    durable_intent = previous_action.get("durableIntent")
    callback = previous_action.get("inventoryCallback")
    region_force_failure = region_force_failure_boundary is not None
    participant_force_failure = participant_force_failure_boundary is not None
    expected_fault_boundary = (
        f"{participant_force_failure_boundary}-force-failure" if participant_force_failure_boundary
        else f"{region_force_failure_boundary}-force-failure" if region_force_failure_boundary
        else "playerdata-readback-receipt-rejection" if receipt_rejection
        else "playerdata-file-force-failure" if force_failure
        else "playerdata-force-before-region-force"
    )
    expected_process_exit_code = (
        86 if region_force_failure_boundary is None and participant_force_failure_boundary is None
        and not (force_failure or receipt_rejection) else 0
    )
    if (
        not isinstance(durable_intent, dict)
        or previous_action.get("durableReceipt") is not False
        or previous_action.get("expectedFaultBoundary") != expected_fault_boundary
        or previous_action.get("forcedPlayerDataReadback") is not (not force_failure)
        or previous_action.get("regionFileForce") is not (
            region_force_failure_boundary == "region-directory" or participant_force_failure
        )
        or previous_action.get("regionDirectoryForce") is not (
            participant_force_failure
        )
        or (
            (region_force_failure_boundary is not None or participant_force_failure)
            and previous_action.get("playerDataParticipantReceiptAccepted") is not True
        )
        or previous_action.get("processExitCode") != expected_process_exit_code
        or not isinstance(callback, dict)
    ):
        raise RuntimeError("offline playerdata recovery requires the exact verified file-force fault boundary")

    if participant_force_failure:
        callback_file_readback = callback.get("playerDataFileReadback") if isinstance(callback, dict) else None
        if (
            previous_action.get("regionDirectoryForce") is not True
            or previous_action.get("regionFileForce") is not True
            or not isinstance(callback_file_readback, dict)
            or callback_file_readback.get("normalSaveReadback") is not True
            or callback_file_readback.get("fileForce") is not True
            or callback_file_readback.get("directoryForce") is not True
            or callback_file_readback.get("rustReceiptAccepted") is not True
        ):
            raise RuntimeError("participant-force recovery lacks the already-forced region and exact Diamond playerdata")
        final_durability = previous_action.get("participantFinalDurability")
        if not isinstance(final_durability, dict):
            raise RuntimeError("participant-force recovery lacks its exact final publication boundary")
        if final_durability.get("candidatePublished") is True:
            recovered = _verify_published_participant_candidate_recovery(
                runtime_output, client_output, client_report, previous_action
            )
        else:
            recovered = _verify_promoted_durable_force_failure_wal_recovery(runtime_output, previous_action)
        expected_position = tuple(previous_action["position"])
        if client_report.get("status", {}).get("version", {}).get("protocol") != 763:
            raise RuntimeError("participant-force recovery client did not use exact Protocol 763")
        chunk_readback = target_chunk_block_state(
            client_report,
            expected_position,
            0,
            "participant-force recovery",
        )
        if chunk_readback.get("position") != list(expected_position):
            raise RuntimeError("participant-force recovery chunk data does not cover the exact action cell")
        recovered["failedFinalParticipantForceReconciledAfterRestart"] = True
        recovered["previousForceProofs"] = {
            "playerDataFileForce": True,
            "playerDataDirectoryForce": True,
            "regionFileForce": True,
            "regionDirectoryForce": True,
            "participantFinalDurability": final_durability,
            "participantFinalForceSucceeded": False,
            "worldDurableReceiptAccepted": False,
        }
        recovered["protocol763ChunkDataReadback"] = chunk_readback
        return recovered

    playerdata_recovery = (
        _verify_promoted_durable_force_failure_wal_recovery(runtime_output, previous_action)
        if region_force_failure or participant_force_failure
        else _verify_discarded_callback_fault_wal_recovery(runtime_output, previous_action)
    )
    expected_block = durable_intent["afterBlock"] if region_force_failure or participant_force_failure else "minecraft:glass"
    expected_state = durable_intent["afterStateId"] if region_force_failure or participant_force_failure else previous_action.get("initialGlassStateId")

    capability_rows = _marker_lines(runtime_output, PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY)
    sessions = _marker_lines(runtime_output, SESSION_COMPLETE)
    session = re.fullmatch(
        rf"{re.escape(SESSION_COMPLETE)}\s+generation=(\d+) uuid=([0-9a-fA-F-]{{36}}) username=M3Installed "
        + r"rust_packets_to_java=\d+ java_packets_to_rust=\d+ java_outbound_bytes=\d+ "
        + r"rust_disconnect=true java_close=true",
        sessions[0] if len(sessions) == 1 else "",
    )
    readbacks = _marker_lines(runtime_output, PLAYER_ACTION_PERSISTENCE_RELOADED)
    expected_position = tuple(previous_action.get("position", ()))
    expected_player = str(previous_action.get("playerUuid", "")).lower()
    if (
        len(expected_position) != 3
        or any(type(value) is not int for value in expected_position)
        or type(expected_state) is not int
        or expected_state < 0
        or (not region_force_failure and expected_state == 0)
        or re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", expected_player) is None
    ):
        raise RuntimeError("offline playerdata recovery has an invalid exact player or Glass state")

    expected_runtime_profile = (
        "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
        "authority=one-leased-world owner=java transport=Rust "
        + (
            "profile=offline-durable-callback-recovery"
            if region_force_failure
            else "profile=offline-playerdata-force-durable-recovery"
        )
    )
    runtime_profile_rows = _marker_lines(
        runtime_output, "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED "
    )
    auth_rows = _marker_lines(runtime_output, ONLINE_AUTH_MODE)
    expected_auth_profile = (
        ("VerifySavedAirAndInventoryDurableRecovery" if region_force_failure else "VerifySavedGlassDurableRecovery")
        + " { position: "
        f"({expected_position[0]}, {expected_position[1]}, {expected_position[2]}) }}"
    )
    offline_auth = re.fullmatch(
        rf"{re.escape(ONLINE_AUTH_MODE)}profile={re.escape(expected_auth_profile)} "
        r"mode=OFFLINE bind=(127\.0\.0\.1:\d+) proxy_ip_validation=false",
        auth_rows[0] if len(auth_rows) == 1 else "",
    )
    transport_rows = _marker_lines(
        runtime_output, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING "
    )
    transport_identity = (
        transport_rows[0].split()[:4]
        if len(transport_rows) == 1
        else []
    )
    if (
        runtime_profile_rows != [expected_runtime_profile]
        or offline_auth is None
        or transport_identity
        != [
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING",
            f"address={offline_auth.group(1) if offline_auth is not None else ''}",
            "protocol=763",
            "authentication=valence",
        ]
    ):
        raise RuntimeError(
            "offline crash recovery did not use its exact recovery-only Protocol 763 loopback profile/auth/transport"
        )

    readback = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + rf"block={re.escape(expected_block)} state_id=({expected_state}) loaded=true write=false view_match=(true|false) "
        + rf"exact_player=true player_uuid=({re.escape(expected_player)})",
        readbacks[0] if len(readbacks) == 1 else "",
    )
    world_id, world_name = installed_world_identity(runtime_output, "offline playerdata crash recovery")
    if region_force_failure:
        expected_packet = playerdata_recovery["playerdataRecovery"]["inventoryPacketId"]
        expected_item = playerdata_recovery["playerdataRecovery"]["inventoryItemId"]
        inventory_sync = [
            line for line in client_output.splitlines() if line.startswith(INVENTORY_SYNC_RECEIVED)
        ]
        expected_inventory_sync = re.fullmatch(
            rf"INVENTORY_SYNC_RECEIVED packet_id={expected_packet} window_id=0 revision=\d+ slot_count=46 "
            rf"slot=36 item_id={expected_item} count=1 observations=\d+",
            inventory_sync[0] if len(inventory_sync) == 1 else "",
        )
        client_inventory_matches = expected_inventory_sync is not None
    else:
        client_inventory_matches = any(
            line.startswith(INVENTORY_SYNC_RECEIVED) and "all_slots_empty=true" in line
            for line in client_output.splitlines()
        )
    forbidden = (
        PLAYER_ACTION_BASELINE_PREPARED,
        PLAYER_ACTION_WORLD_SNAPSHOT,
        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
        PLAYER_ACTION_WORLD_CHANGE,
        PLAYER_ACTION_RECEIPTS_ACCEPTED,
        PLAYER_ACTION_DURABLE_INTENT,
        PLAYER_ACTION_DURABLE_COMMIT_STAGED,
        PLAYER_ACTION_DURABILITY_GATE_ARMED,
        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
        WORLD_COMMIT_DURABLE_ACCEPTED,
        WORLD_DURABLE_RECEIPT_SCOPE,
        WORLD_DURABLE_RECEIPT,
        INVENTORY_CALLBACK_COMMITTED,
    )
    if (
        capability_rows != [f"{PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}java_policy_enabled=false recovery_only=true"]
        or session is None
        or readback is None
        or world_id.lower() != str(previous_action.get("worldId", "")).lower()
        or world_name != previous_action.get("worldName")
        or int(session.group(1)) != previous_action.get("sessionGenerations", [None])[0]
        or session.group(2).lower() != expected_player
        or tuple(map(int, readback.groups()[:3])) != expected_position
        or client_report.get("status", {}).get("version", {}).get("protocol") != 763
        or not client_inventory_matches
        or any(marker in runtime_output for marker in forbidden)
    ):
        raise RuntimeError("offline durability recovery did not rejoin the same world/player with its exact read-only block reload")

    client_login = client_report.get("login") if isinstance(client_report, dict) else None
    client_inventory_updates = (
        client_login.get("inventoryUpdates") if isinstance(client_login, dict) else None
    )
    if region_force_failure:
        expected_packet_id = playerdata_recovery["playerdataRecovery"]["inventoryPacketId"]
        expected_item_id = playerdata_recovery["playerdataRecovery"]["inventoryItemId"]
        inventory_revisions = [
            update.get("revision") for update in client_inventory_updates
            if isinstance(update, dict)
        ] if isinstance(client_inventory_updates, list) else []
        if (
            not isinstance(client_inventory_updates, list)
            or not client_inventory_updates
            or any(
                not isinstance(update, dict)
                or update.get("packetId") != expected_packet_id
                or update.get("windowId") != 0
                or update.get("slotCount") != 46
                or update.get("screenSlot") != 36
                or update.get("itemId") != expected_item_id
                or update.get("itemCount") != 1
                or update.get("allEmpty") is True
                for update in client_inventory_updates
            )
            or len(inventory_revisions) != len(client_inventory_updates)
            or any(type(revision) is not int or revision < 0 for revision in inventory_revisions)
            or inventory_revisions != sorted(set(inventory_revisions))
        ):
            raise RuntimeError("region-force recovery client did not observe only the exact promoted Diamond inventory")
    else:
        expected_empty_packet_id = playerdata_recovery["playerdataRecovery"]["emptyInventoryPacketId"]
        if (
            not isinstance(client_inventory_updates, list)
            or not client_inventory_updates
            or any(
                not isinstance(update, dict)
                or update.get("packetId") != expected_empty_packet_id
                or update.get("windowId") != 0
                or update.get("slotCount") != 46
                or update.get("screenSlot") is not None
                or update.get("itemId") is not None
                or update.get("itemCount") != 0
                or update.get("allEmpty") is not True
                for update in client_inventory_updates
            )
        ):
            raise RuntimeError(
                "offline recovery client observed a non-empty or mismatched Protocol 763 player inventory update"
            )
    client_chunk = target_chunk_block_state(
        client_report,
        expected_position,
        expected_state,
        "offline region-force promotion recovery" if region_force_failure else "offline crash recovery",
    )
    if client_chunk.get("position") != list(expected_position):
        raise RuntimeError("offline recovery client chunk report does not cover the exact interrupted action cell")
    # `view_match` is diagnostic; the independent Protocol 763 Chunk Data check above proves the client-visible state.
    return {
        "recoveryOnlyCapability": True,
        "sameWorld": True,
        "samePlayerUuid": True,
        "durableIntentOutcome": playerdata_recovery["outcome"],
        "playerdataRecovery": playerdata_recovery["playerdataRecovery"],
        "savedGlassReadbackWithoutWrite": not region_force_failure,
        "savedGlassReadbackViewMatch": readback.group(5) == "true",
        "emptyInventoryPacketsObserved": len(client_inventory_updates) if not region_force_failure else 0,
        "diamondInventoryPacketsObserved": len(client_inventory_updates) if region_force_failure else 0,
        "sameClientIdentitySawGlassInChunkData": not region_force_failure,
        "sameClientIdentitySawAirInChunkData": region_force_failure,
        "position": list(expected_position),
        "stateId": expected_state,
    }


def _verify_online_authenticated_saved_block_reload(
    runtime_output,
    client_report,
    *,
    previous_action,
    previous_player_identity,
    expected_block,
    fault_recovery=False,
    inventory_callback_reload=False,
    durable_startup_recovery=False,
    unknown_callback_handoff=False,
):
    """Verify a fresh online session reads the exact saved block after success or a named fault boundary."""
    block_name = {
        "minecraft:air": "Air",
        "minecraft:glass": "Glass",
        "minecraft:gold_block": "Gold",
    }.get(expected_block)
    if block_name is None:
        raise RuntimeError(f"unsupported online saved-block reload state: {expected_block}")
    saved_reload_profile = (
        "saved_air_and_inventory_reload"
        if inventory_callback_reload
        else {
        "Air": "saved_air_reload",
        "Glass": "saved_glass_reload",
        "Gold": "saved_gold_reload",
        }[block_name]
    )
    durable_success = previous_action.get("durableReceipt") is True
    inventory_callback_success = (
        inventory_callback_reload
        and expected_block == "minecraft:air"
        and isinstance(previous_action.get("inventoryCallback"), dict)
        and previous_action["inventoryCallback"].get("sameActionIdentity") is True
        and previous_action["inventoryCallback"].get("callbackId")
        == "rsfabric_m3_inventory_probe:player_block_break_after"
        and previous_action["inventoryCallback"].get("after")
        == {"item": "minecraft:diamond", "count": 1}
    )
    fault_boundary = previous_action.get("expectedFaultBoundary")
    exact_fault_recovery = (
        fault_recovery
        and previous_action.get("durableReceipt") is False
        and fault_boundary
        in (
            "fabric-callback-after-write-before-region-force",
            "playerdata-force-before-region-force",
            "vanilla-playerdata-dat-to-dat_old-before-temp-install",
        )
        and previous_action.get("regionFileForce") is False
        and previous_action.get("processExitCode")
        == (
            87
            if fault_boundary == "vanilla-playerdata-dat-to-dat_old-before-temp-install"
            else 86
            if fault_boundary == "playerdata-force-before-region-force"
            else 84
        )
        and (
            fault_boundary != "fabric-callback-after-write-before-region-force"
            or previous_action.get("setterReturned") is True
        )
        and (
            fault_boundary != "playerdata-force-before-region-force"
            or previous_action.get("forcedPlayerDataReadback") is True
        )
        and (
            fault_boundary != "vanilla-playerdata-dat-to-dat_old-before-temp-install"
            or (
                previous_action.get("playerDataFinalMissingAtHalt") is True
                and previous_action.get("vanillaBackupPresentAtHalt") is True
                and previous_action.get("callbackTemporaryFileExactAndBounded") is True
                and previous_action.get("playerDataReadbackReceipt") is False
            )
        )
    )
    if inventory_callback_reload and not inventory_callback_success:
        raise RuntimeError(
            "saved inventory reload requires the exact preceding Rust-authorized Fabric inventory callback"
        )
    unknown_callback_evidence = previous_action.get("unknownCallbackWorldHandoff")
    if unknown_callback_handoff and (
        not isinstance(unknown_callback_evidence, dict)
        or unknown_callback_evidence.get("position") != list(previous_action.get("position", ()))
        or unknown_callback_evidence.get("rustCallbackWritePermit") is not False
        or unknown_callback_evidence.get("resultingBlock") != expected_block
        or unknown_callback_evidence.get("setterResult")
        != ("rejected" if expected_block == "minecraft:air" else "applied")
    ):
        raise RuntimeError("unknown callback reload requires the exact preceding Java handoff result")
    if not durable_success and not exact_fault_recovery and not inventory_callback_success:
        raise RuntimeError(
            f"online saved-{block_name} reload requires a previously verified durable action or inventory callback"
        )
    wal_recovery = (
        _verify_discarded_callback_fault_wal_recovery(runtime_output, previous_action)
        if exact_fault_recovery
        else None
    )
    if "playerAction" not in client_report:
        raise RuntimeError(
            f"online saved-{block_name} reload client report lacks playerAction evidence"
        )
    client_action = client_report.get("playerAction")
    if client_action is not None and (
        not isinstance(client_action, dict) or client_action.get("performed") is not False
    ):
        raise RuntimeError(
            f"online saved-{block_name} reload client report records a player action"
        )

    auth_evidence = verify_online_authenticated_player_session(
        runtime_output,
        client_report,
        **{saved_reload_profile: True},
        durable_callback_recovery_reload=durable_startup_recovery,
    )
    player_identity = auth_evidence["playerIdentity"]
    if (
        player_identity["uuidSha256"] != previous_player_identity.get("uuidSha256")
        or player_identity["usernameSha256"] != previous_player_identity.get("usernameSha256")
    ):
        raise RuntimeError("same-world reload did not reconnect the same licensed Prism identity")

    world_id, world_name = installed_world_identity(runtime_output, "online saved-world reload")
    expected_world = (previous_action.get("worldId"), previous_action.get("worldName"))
    if (world_id, world_name) != expected_world:
        raise RuntimeError(
            f"online durable-action reload opened a different saved world: {(world_id, world_name)!r}"
        )
    expected_position = tuple(previous_action.get("position", ()))
    if len(expected_position) != 3 or any(type(value) is not int for value in expected_position):
        raise RuntimeError("previous durable action does not identify one exact block position")

    reload_markers = _marker_lines(runtime_output, PLAYER_ACTION_PERSISTENCE_RELOADED)
    if len(reload_markers) != 1:
        raise RuntimeError(
            "online durable-action reload must report exactly one saved block readback"
        )
    state_pattern = r"0" if expected_block == "minecraft:air" else r"([1-9]\d*)"
    expected_view_match = "false" if fault_recovery else "true"
    readback = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
        r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        rf"block={re.escape(expected_block)} state_id={state_pattern} loaded=true write=false "
        rf"view_match={expected_view_match} "
        r"exact_player=true player_uuid=([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})",
        reload_markers[0],
    )
    if readback is None:
        raise RuntimeError(
            f"online durable-action reload readback must prove loaded {block_name} with no write and an exact player"
        )
    position = tuple(map(int, readback.groups()[:3]))
    state_id = 0 if expected_block == "minecraft:air" else int(readback.group(4))
    player_uuid_group = 4 if expected_block == "minecraft:air" else 5
    player_uuid_sha256 = hashlib.sha256(readback.group(player_uuid_group).lower().encode("ascii")).hexdigest()
    previous_state_id = (
        unknown_callback_evidence.get("resultingStateId")
        if unknown_callback_handoff
        else previous_action.get("recoveryStateId" if fault_recovery else "afterStateId")
    )
    if position != expected_position or player_uuid_sha256 != player_identity["uuidSha256"]:
        raise RuntimeError(
            f"online saved-{block_name} readback position or exact player UUID differs from the durable action"
        )
    previous_block = (
        unknown_callback_evidence.get("resultingBlock")
        if unknown_callback_handoff
        else previous_action.get("recoveryBlock" if fault_recovery else "afterBlock", expected_block)
    )
    if previous_block != expected_block or (
        previous_state_id is not None and previous_state_id != state_id
    ):
        raise RuntimeError(f"online saved-{block_name} readback differs from the durable action result")

    java_authority_handoff = None
    if unknown_callback_handoff:
        owner_rows = _marker_lines(
            runtime_output, "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED "
        )
        owner = re.fullmatch(
            r"RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=(\d+) "
            r"revision_baseline_restored=true rust_cells_restored=false "
            r"rust_map_invalidated=true live_receipt_match_required=false",
            owner_rows[0] if len(owner_rows) == 1 else "",
        )
        durable_commit = previous_action.get("durableCommit")
        durable_intent = durable_commit.get("durableIntent") if isinstance(durable_commit, dict) else None
        if (
            owner is None
            or not isinstance(durable_intent, dict)
            or int(owner.group(1)) != durable_intent.get("revision")
        ):
            raise RuntimeError(
                "same-world reload did not verify Java ownership and Rust map invalidation after the unknown callback"
            )
        java_authority_handoff = {
            "persistedOwner": "java",
            "checkpointEmpty": True,
            "rustCellsRestored": False,
            "rustMapInvalidated": True,
            "sameWorldRestart": True,
        }

    inventory_playerdata_evidence = None
    if inventory_callback_reload:
        inventory_rows = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER "
        )
        mod_rows = _marker_lines(runtime_output, INVENTORY_CALLBACK_MOD_LOADED)
        inventory = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
            r"uuid=([0-9a-fA-F-]{36}) packet_id=(\d+) inventory_slot=0 screen_slot=36 "
            r"item=minecraft:diamond item_id=(\d+) count=1 empty_other_slots=true exact_player=true",
            inventory_rows[0] if len(inventory_rows) == 1 else "",
        )
        mod = re.fullmatch(
            r"RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED enabled=true "
            r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            r"domain=player_inventory slot=0 item_id=(\d+) inventory_packet_id=(\d+) "
            r"off_thread_fault=false",
            mod_rows[0] if len(mod_rows) == 1 else "",
        )
        callback_evidence = previous_action["inventoryCallback"]
        if (
            inventory is None
            or mod is None
            or hashlib.sha256(inventory.group(1).lower().encode("ascii")).hexdigest()
            != player_identity["uuidSha256"]
            or inventory.group(2) != str(callback_evidence.get("serverObservedInventoryPacketId"))
            or inventory.group(3) != str(callback_evidence.get("serverObservedDiamondItemId"))
            or inventory.group(2) != mod.group(2)
            or inventory.group(3) != mod.group(1)
        ):
            raise RuntimeError(
                "same-world online reload did not prove the exact saved Diamond inventory for the same authenticated player"
            )
        inventory_playerdata_evidence = {
            "sameAuthenticatedPlayer": True,
            "inventorySlot": 0,
            "screenSlot": 36,
            "item": "minecraft:diamond",
            "count": 1,
            "emptyOtherSlots": True,
            "write": False,
            "serverSentInventoryPacketId": int(inventory.group(2)),
            "serverDiamondItemId": int(inventory.group(3)),
        }

    if durable_startup_recovery:
        durable_intent = previous_action.get("durableIntent")
        if not isinstance(durable_intent, dict):
            durable_commit = previous_action.get("durableCommit")
            durable_intent = (
                durable_commit.get("durableIntent")
                if isinstance(durable_commit, dict)
                else None
            )
        capability_rows = _marker_lines(runtime_output, PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY)
        baseline_rows = _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED ")
        if not isinstance(durable_intent, dict) or capability_rows != [
            f"{PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}java_policy_enabled=false recovery_only=true"
        ]:
            raise RuntimeError("durable startup recovery did not use its recovery-only capability")
        if unknown_callback_handoff:
            java_baseline_rows = _marker_lines(
                runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED "
            )
            java_baseline = re.fullmatch(
                r"RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED "
                r"world_id=([0-9a-fA-F-]{36}) sequence=(\d+) revision=(\d+) "
                r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
                r"after=minecraft:air after_state_id=0 checkpoint_present=false "
                r"baseline_route=java-owner-revision digest=([0-9a-f]{64})",
                java_baseline_rows[0] if len(java_baseline_rows) == 1 else "",
            )
            owner_rows = _marker_lines(
                runtime_output, "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED "
            )
            owner = re.fullmatch(
                r"RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=(\d+) "
                r"revision_baseline_restored=true rust_cells_restored=false "
                r"rust_map_invalidated=true live_receipt_match_required=false",
                owner_rows[0] if len(owner_rows) == 1 else "",
            )
            if (
                baseline_rows
                or java_baseline is None
                or owner is None
                or java_baseline.group(1).lower() != previous_action.get("worldId", "").lower()
                or int(java_baseline.group(2)) != durable_intent.get("sequence")
                or int(java_baseline.group(3)) != durable_intent.get("revision")
                or int(owner.group(1)) != durable_intent.get("revision")
                or tuple(map(int, java_baseline.groups()[3:6]))
                != tuple(durable_intent.get("position", ()))
                or java_baseline.group(7) != durable_intent.get("digest")
                or "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_QUARANTINED " in runtime_output
            ):
                raise RuntimeError(
                    "Java-owned startup recovery did not restore only the exact receipt revision and invalidate Rust cells"
                )
        else:
            baseline = re.fullmatch(
                r"RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED "
                r"world_id=([0-9a-fA-F-]{36}) sequence=(\d+) revision=(\d+) "
                r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
                r"after=minecraft:air after_state_id=0 checkpoint_present=true digest=([0-9a-f]{64})",
                baseline_rows[0] if len(baseline_rows) == 1 else "",
            )
            if (
                baseline is None
                or baseline.group(1).lower() != previous_action.get("worldId", "").lower()
                or int(baseline.group(2)) != durable_intent.get("sequence")
                or int(baseline.group(3)) != durable_intent.get("revision")
                or tuple(map(int, baseline.groups()[3:6])) != tuple(durable_intent.get("position", ()))
                or baseline.group(7) != durable_intent.get("digest")
                or "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED " in runtime_output
                or "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_QUARANTINED " in runtime_output
            ):
                raise RuntimeError(
                    "durable callback restart did not restore the exact Rust-owned v2 callback snapshot baseline"
                )

    m3_action_or_durable_commit_markers = (
        PLAYER_ACTION_BASELINE_PREPARED,
        PLAYER_ACTION_WORLD_SNAPSHOT,
        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
        PLAYER_ACTION_WORLD_CHANGE,
        PLAYER_ACTION_RECEIPTS_ACCEPTED,
        PLAYER_ACTION_DURABLE_INTENT,
        PLAYER_ACTION_DURABLE_COMMIT_STAGED,
        PLAYER_ACTION_DURABILITY_GATE_ARMED,
        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
        WORLD_COMMIT_DURABLE_ACCEPTED,
        WORLD_DURABLE_RECEIPT,
        "RS_FABRIC_M3_FABRIC_MOD_EVENT_REGISTERED ",
        "RS_FABRIC_M3_FABRIC_MOD_MUTATION ",
        "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED ",
        "RS_FABRIC_M3_FABRIC_MOD_MUTATION_SUMMARY ",
    )
    if not durable_startup_recovery:
        m3_action_or_durable_commit_markers = (
            PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY,
            *m3_action_or_durable_commit_markers,
        )
    if any(
        marker in line
        for marker in m3_action_or_durable_commit_markers
        for line in runtime_output.splitlines()
    ):
        raise RuntimeError(
            f"online saved-{block_name} reload emitted a tracked M3 player-action or durable-commit marker"
        )

    world_relation_field = (
        "sameWorldAsInventoryCallbackAction"
        if inventory_callback_reload
        else "sameWorldAsInterruptedAction"
        if exact_fault_recovery
        else "sameWorldAsDurableAction"
    )
    return {
        "result": "PASS",
        "worldId": world_id,
        "worldName": world_name,
        world_relation_field: True,
        "sameLicensedPrismIdentity": True,
        "position": list(position),
        "block": expected_block,
        "stateId": state_id,
        "loaded": True,
        "write": False,
        "viewMatchesSavedState": not fault_recovery,
        "playerViewTargetsSavedBlock": not fault_recovery,
        "exactAuthenticatedPlayer": True,
        "serverSentExactSavedBlockUpdate": True,
        "noTrackedM3PlayerActionOrDurableCommitMarkers": True,
        "durableIntentRecovery": wal_recovery,
        "playerInventoryReadback": inventory_playerdata_evidence,
        "javaAuthorityHandoff": java_authority_handoff,
        "licensedClientActionPerformed": False,
        "licensedClient": {
            "screenshotSha256": client_report["screenshotSha256"],
            "visualWorldLoadReview": client_report["visualWorldLoadReview"],
            "targetBlockVisuallyVerified": False,
        },
        "authenticatedSession": auth_evidence,
    }


def verify_online_authenticated_saved_air_reload(
    runtime_output,
    client_report,
    *,
    previous_action,
    previous_player_identity,
):
    return _verify_online_authenticated_saved_block_reload(
        runtime_output,
        client_report,
        previous_action=previous_action,
        previous_player_identity=previous_player_identity,
        expected_block="minecraft:air",
    )


def verify_online_authenticated_saved_air_and_inventory_reload(
    runtime_output,
    client_report,
    *,
    previous_action,
    previous_player_identity,
    durable_startup_recovery=False,
):
    return _verify_online_authenticated_saved_block_reload(
        runtime_output,
        client_report,
        previous_action=previous_action,
        previous_player_identity=previous_player_identity,
        expected_block="minecraft:air",
        inventory_callback_reload=True,
        durable_startup_recovery=durable_startup_recovery,
    )


def verify_online_authenticated_saved_gold_reload(
    runtime_output,
    client_report,
    *,
    previous_action,
    previous_player_identity,
):
    return _verify_online_authenticated_saved_block_reload(
        runtime_output,
        client_report,
        previous_action=previous_action,
        previous_player_identity=previous_player_identity,
        expected_block="minecraft:gold_block",
    )


def verify_online_authenticated_saved_unknown_callback_reload(
    runtime_output,
    client_report,
    *,
    previous_action,
    previous_player_identity,
):
    callback_evidence = previous_action.get("unknownCallbackWorldHandoff")
    if not isinstance(callback_evidence, dict):
        raise RuntimeError("unknown callback reload is missing its prior handoff evidence")
    expected_block = callback_evidence.get("resultingBlock")
    if expected_block not in ("minecraft:air", "minecraft:gold_block"):
        raise RuntimeError("unknown callback reload received an unsupported saved block outcome")
    return _verify_online_authenticated_saved_block_reload(
        runtime_output,
        client_report,
        previous_action=previous_action,
        previous_player_identity=previous_player_identity,
        expected_block=expected_block,
        durable_startup_recovery=expected_block in ("minecraft:air", "minecraft:gold_block"),
        unknown_callback_handoff=True,
    )


def verify_unknown_callback_world_handoff(runtime_output, action_evidence, *, failure_stage=None):
    callback_id = "rsfabric_m3_inventory_probe:unknown_server_tick_world_write"
    durable_intent = (
        action_evidence.get("durableCommit", {}).get("durableIntent")
        if isinstance(action_evidence, dict)
        and isinstance(action_evidence.get("durableCommit"), dict)
        else None
    )
    if (
        not isinstance(action_evidence, dict)
        or action_evidence.get("durableReceipt") is not True
        or action_evidence.get("afterBlock") != "minecraft:air"
        or not isinstance(durable_intent, dict)
        or durable_intent.get("afterBlock") != "minecraft:air"
    ):
        raise RuntimeError("unknown callback handoff requires a durable Rust Glass-to-Air receipt")
    expected_revision = durable_intent.get("revision")
    if type(expected_revision) is not int or expected_revision <= 0:
        raise RuntimeError("unknown callback handoff requires its positive durable Rust revision")
    loaded = _marker_lines(runtime_output, UNKNOWN_WORLD_CALLBACK_MOD_LOADED)
    loaded_match = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_MOD_LOADED)
        + rf"enabled=true callback_id={re.escape(callback_id)} "
        + rf"handoff_failure=({'none' if failure_stage is None else re.escape(failure_stage)}) "
        + r"deferred_ticks=(\d+)",
        loaded[0] if len(loaded) == 1 else "",
    )
    targets = _marker_lines(runtime_output, UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED)
    target_match = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED)
        + rf"callback_id={re.escape(callback_id)} event=PlayerBlockBreakEvents\.AFTER "
        + r"position=(-?\d+),(-?\d+),(-?\d+) before=minecraft:glass after=minecraft:air "
        + r"setter_deferred=true rust_write_permit=none",
        targets[0] if len(targets) == 1 else "",
    )
    attempts = _marker_lines(runtime_output, UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT)
    failure_value = "none" if failure_stage is None else failure_stage
    attempt_match = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT)
        + rf"callback_id={re.escape(callback_id)} event=ServerTickEvents\.END_SERVER_TICK "
        + r"setter=ServerWorld\.setBlockState position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=minecraft:air after=minecraft:gold_block delay_ticks=(\d+) "
        + rf"handoff_failure={re.escape(failure_value)} rust_write_permit=none",
        attempts[0] if len(attempts) == 1 else "",
    )
    results = _marker_lines(runtime_output, UNKNOWN_WORLD_CALLBACK_WRITE_RESULT)
    expected_result = (
        r"setter_result=false applied=false after=minecraft:air state_id=0 failure_expected=true"
        if failure_stage is not None
        else r"setter_result=true applied=true after=minecraft:gold_block state_id=(\d+) failure_expected=false"
    )
    result_match = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_WRITE_RESULT)
        + rf"callback_id={re.escape(callback_id)} {expected_result}",
        results[0] if len(results) == 1 else "",
    )
    try:
        expected_position = tuple(action_evidence["position"])
    except (KeyError, TypeError) as exc:
        raise RuntimeError("unknown callback handoff has no exact Rust action position") from exc
    if (
        loaded_match is None
        or target_match is None
        or attempt_match is None
        or result_match is None
        or int(loaded_match.group(2)) != 12
        or tuple(map(int, target_match.groups())) != expected_position
        or tuple(map(int, attempt_match.groups()[:3])) != expected_position
        or int(attempt_match.group(4)) < 12
        or (failure_stage is None and int(result_match.group(1)) <= 0)
    ):
        raise RuntimeError(
            "unknown Fabric callback did not reach the exact deferred ServerWorld setter with its expected result"
        )

    durable_receipts = _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
    receipt_scopes = _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
    gate_releases = _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
    checkpoints = _marker_lines(runtime_output, WORLD_AUTHORITY_CHECKPOINT_ENCODED)
    checkpoint_match = re.fullmatch(
        re.escape(WORLD_AUTHORITY_CHECKPOINT_ENCODED)
        + r"revision=(\d+) cells=(\d+) bytes=(\d+)",
        checkpoints[0] if len(checkpoints) == 1 else "",
    )
    receipt_match = re.fullmatch(
        re.escape(WORLD_DURABLE_RECEIPT)
        + r"world_id=([^ ]+) sequence=(\d+) revision=(\d+) dimension=minecraft:overworld "
        + r"position=(-?\d+),(-?\d+),(-?\d+) after=minecraft:air after_state_id=0 "
        + r"global_flush=false dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        + r"participant_readback=true participant_wal_cleared=true "
        + r"participant_file_force=true participant_directory_force=true region_file_force=true "
        + r"region_directory_force=true receipt_participant_file_force=true "
        + r"receipt_participant_directory_force=true receipt_region_file_force=true "
        + r"receipt_region_directory_force=true chunk_clean_at_region_save=true digest=[0-9a-f]{64} "
        + r"durable=true",
        durable_receipts[0] if len(durable_receipts) == 1 else "",
    )
    receipt_scope_match = re.fullmatch(
        re.escape(WORLD_DURABLE_RECEIPT_SCOPE)
        + r"sequence=(\d+) revision=(\d+) receipt_scope=exact_participant_artifacts "
        + r"completion_scope=dimension_storage_io_barrier whole_world_flush_required=false global_flush=false "
        + r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        + r"participant_and_region_forced=true playerdata_forced_if_transition=true "
        + r"persisted_state_readback=true",
        receipt_scopes[0] if len(receipt_scopes) == 1 else "",
    )
    gate_release_match = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        + r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
        + r"position=(-?\d+),(-?\d+),(-?\d+) durable_receipt=true",
        gate_releases[0] if len(gate_releases) == 1 else "",
    )
    attempt_offset = runtime_output.find(UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT)
    receipt_scope_offset = runtime_output.find(WORLD_DURABLE_RECEIPT_SCOPE)
    receipt_offset = runtime_output.find(WORLD_DURABLE_RECEIPT)
    gate_release_offset = runtime_output.find(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
    checkpoint_offset = runtime_output.find(WORLD_AUTHORITY_CHECKPOINT_ENCODED)
    if (
        len(durable_receipts) != 1
        or len(receipt_scopes) != 1
        or len(gate_releases) != 1
        or len(checkpoints) != 1
        or checkpoint_match is None
        or receipt_match is None
        or receipt_scope_match is None
        or gate_release_match is None
        or int(checkpoint_match.group(1)) != expected_revision
        or int(checkpoint_match.group(2)) != 1
        or int(checkpoint_match.group(3)) <= 0
        or receipt_match.group(1) != action_evidence.get("worldId")
        or int(receipt_match.group(2)) != durable_intent.get("sequence")
        or int(receipt_match.group(3)) != expected_revision
        or int(receipt_scope_match.group(1)) != int(receipt_match.group(2))
        or int(receipt_scope_match.group(2)) != int(receipt_match.group(3))
        or tuple(map(int, receipt_match.groups()[3:6])) != expected_position
        or tuple(map(int, gate_release_match.groups()[3:6])) != expected_position
        or durable_intent.get("position") != list(expected_position)
    ):
        raise RuntimeError(
            "unknown callback setter lacks the exact one-cell Rust checkpoint, receipt, or released action gate"
        )
    if not 0 <= checkpoint_offset < receipt_scope_offset < receipt_offset < gate_release_offset < attempt_offset:
        raise RuntimeError(
            "unknown callback setter did not run after the exact Rust durable world receipt and packet-gate release"
        )
    if any(
        callback_id in line
        for line in runtime_output.splitlines()
        if "RS_FABRIC_M3_RUST_WORLD_CALLBACK_WRITE_AUTHORIZED" in line
    ):
        raise RuntimeError("unknown callback unexpectedly received a Rust callback-write permit")

    injected_failures = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_INJECTED "
        "stage=participant-readback-mismatch field=encoded-committed-receipt",
    )
    readback_mismatch_rejections = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_READBACK_MISMATCH_REJECTED ",
    )
    handoff_failures = _marker_lines(runtime_output, "RS_FABRIC_M3_TRACKED_CELL_JAVA_HANDOFF_FAILED ")
    authority_handoffs = _marker_lines(runtime_output, WORLD_AUTHORITY_JAVA_FALLBACK)
    if failure_stage is None:
        handoff_match = re.fullmatch(
            re.escape(WORLD_AUTHORITY_JAVA_FALLBACK)
            + r"revision=(\d+) reason=tracked-cell-java-write participant_readback=true "
            + r"rust_map_invalidated=true before_write=true",
            authority_handoffs[0] if len(authority_handoffs) == 1 else "",
        )
        if injected_failures or readback_mismatch_rejections or handoff_failures:
            raise RuntimeError("successful unknown callback handoff unexpectedly logged a failure")
        if (
            handoff_match is None
            or int(handoff_match.group(1)) != expected_revision
            or not attempt_offset < runtime_output.find(WORLD_AUTHORITY_JAVA_FALLBACK)
            < runtime_output.find(UNKNOWN_WORLD_CALLBACK_WRITE_RESULT)
        ):
            raise RuntimeError(
                "unknown callback setter did not complete the exact Rust-to-Java handoff before mutation"
            )
    else:
        failure_match = re.fullmatch(
            r"RS_FABRIC_M3_TRACKED_CELL_JAVA_HANDOFF_FAILED "
            + r"position=(-?\d+),(-?\d+),(-?\d+) cause=java\.lang\.IllegalStateException",
            handoff_failures[0] if len(handoff_failures) == 1 else "",
        )
        if (
            len(injected_failures) != 1
            or injected_failures[0]
            != "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_INJECTED "
            "stage=participant-readback-mismatch field=encoded-committed-receipt"
            or len(readback_mismatch_rejections) != 1
            or readback_mismatch_rejections[0]
            != "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_READBACK_MISMATCH_REJECTED "
            "field=encoded-committed-receipt"
            or authority_handoffs
            or failure_match is None
            or tuple(map(int, failure_match.groups())) != expected_position
            or not attempt_offset < runtime_output.find(
                "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_INJECTED "
                "stage=participant-readback-mismatch field=encoded-committed-receipt"
            ) < runtime_output.find(
                "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_READBACK_MISMATCH_REJECTED "
            ) < runtime_output.find("RS_FABRIC_M3_TRACKED_CELL_JAVA_HANDOFF_FAILED ")
            < runtime_output.find(UNKNOWN_WORLD_CALLBACK_WRITE_RESULT)
        ):
            raise RuntimeError(
                "injected participant-readback mismatch was not rejected by the exact comparison before the "
                "unknown callback setter"
            )

    return {
        "callbackId": callback_id,
        "position": list(expected_position),
        "setter": "ServerWorld.setBlockState",
        "callbackSource": "ServerTickEvents.END_SERVER_TICK",
        "fabricBreakEventUsedOnlyToCaptureTarget": True,
        "rustAuthorityCheckpointCellCount": int(checkpoint_match.group(2)),
        "rustCallbackWritePermit": False,
        "durableReceiptAndGateReleasePrecededSetter": True,
        "javaAuthorityHandoff": "failed" if failure_stage is not None else "committed-before-write",
        "setterResult": "rejected" if failure_stage is not None else "applied",
        "resultingBlock": "minecraft:air" if failure_stage is not None else "minecraft:gold_block",
        "resultingStateId": 0 if failure_stage is not None else int(result_match.group(1)),
        "handoffFailureStage": failure_stage,
    }


def verify_online_authenticated_saved_glass_after_callback_fault_reload(
    runtime_output,
    client_report,
    *,
    previous_action,
    previous_player_identity,
):
    return _verify_online_authenticated_saved_block_reload(
        runtime_output,
        client_report,
        previous_action=previous_action,
        previous_player_identity=previous_player_identity,
        expected_block="minecraft:glass",
        fault_recovery=True,
    )


def run_online_real_client_probe(
    prism_root,
    prism_instance,
    prism_app_id,
    flatpak,
    port,
    temp_directory,
    report_path,
    runtime_log,
    runtime_process,
    *,
    perform_player_action=False,
    durable_player_action=False,
    player_action_hold_seconds=1.0,
    expected_runtime_exit_code=None,
):
    helper_path = REPOSITORY / "scripts" / "m2-real-client-smoke.py"
    spec = importlib.util.spec_from_file_location("m2_real_client_smoke", helper_path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load the real Minecraft client harness from {helper_path}")
    helper = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = helper
    spec.loader.exec_module(helper)

    prism_root = prism_root.resolve(strict=True)
    instance_directory = prism_root / "instances" / prism_instance
    client_helpers = helper.load_client_helpers()
    player_name, player_uuid = client_helpers.active_prism_minecraft_profile_identity(
        prism_root
    )
    instance_settings = client_helpers.parse_instance_general_settings(
        (instance_directory / "instance.cfg").read_text(encoding="utf-8")
    )
    if instance_settings.get("OverrideJavaLocation", "").lower() != "true":
        raise RuntimeError("Prism instance must explicitly select its verified Java 17 runtime")
    java_binary = Path(instance_settings.get("JavaPath", "")).resolve(strict=True)
    if java_binary.name != "java" or java_binary.parent.name != "bin":
        raise RuntimeError(f"Prism [General] JavaPath is not a Java executable: {java_binary}")
    java_home = java_binary.parent.parent

    previous_argv = sys.argv
    sys.argv = [
        str(helper_path),
        "--port",
        str(port),
        "--prism-root",
        str(prism_root),
        "--prism-instance",
        prism_instance,
        "--prism-app-id",
        prism_app_id,
        "--jdk17-home",
        str(java_home),
        "--temp-directory",
        str(temp_directory),
        "--report",
        str(report_path),
        "--flatpak",
        flatpak,
        "--timeout",
        "180",
        "--wait-for-runtime-log-marker",
        str(runtime_log),
        RUST_PLAYER_BOUND.strip(),
        "--post-connection-wait-seconds",
        # Let the bounded packet stream drain before capturing client state.
        "10",
    ]
    if perform_player_action:
        if not 0.1 <= player_action_hold_seconds <= 5.0:
            raise ValueError("real-client action hold must be between 0.1 and 5 seconds")
        sys.argv.extend(
            (
                "--break-target-block",
                "--break-hold-seconds",
                str(player_action_hold_seconds),
            )
        )
        if expected_runtime_exit_code is not None:
            sys.argv.extend(("--expect-runtime-exit-after-action", str(expected_runtime_exit_code)))
        else:
            # Durable mode keeps the authenticated client connected until Rust releases its
            # packet gate after the exact disk receipt has been forced and accepted.
            sys.argv.extend(
                (
                    "--wait-for-runtime-log-after-action",
                    str(runtime_log),
                    online_player_action_capture_marker(durable=durable_player_action),
                )
            )
    elif expected_runtime_exit_code is not None:
        raise ValueError("expected runtime exit is only valid when the real client performs the action")
    try:
        helper.main(runtime_process=runtime_process)
    finally:
        sys.argv = previous_argv
    report = json.loads(report_path.read_text(encoding="utf-8"))
    report.pop("realClientLoginAndWorldLoadPassed", None)
    report["automatedLoginWorldLoadVerdict"] = "UNVERIFIED_BY_AUTOMATION"
    report["licensedProfileUsernameSha256"] = hashlib.sha256(
        player_name.encode("utf-8")
    ).hexdigest()
    report["licensedProfileUuidSha256"] = hashlib.sha256(
        player_uuid.encode("ascii")
    ).hexdigest()
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    return report


def online_player_action_capture_marker(*, durable=False):
    """Keep a durable real client connected until its exact receipt releases queued packets."""
    return PLAYER_ACTION_DURABILITY_GATE_RELEASED if durable else PLAYER_ACTION_WORLD_CHANGE


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def reload_client_report_log_metadata(report_path):
    if report_path is None:
        return {}
    if not report_path.is_file():
        raise RuntimeError(f"saved-world reload client report is missing: {report_path}")
    return {
        "clientChunkReport": {
            "path": report_path.name,
            "bytes": report_path.stat().st_size,
            "sha256": sha256(report_path),
        }
    }


def inject_incomplete_vanilla_playerdata_temporary(fixture, world_level, action_evidence):
    callback = action_evidence.get("inventoryCallback") if isinstance(action_evidence, dict) else None
    player_uuid_value = callback.get("playerUuid") if isinstance(callback, dict) else None
    try:
        player_uuid = uuid.UUID(player_uuid_value)
    except (ValueError, TypeError, AttributeError) as error:
        raise RuntimeError("partial vanilla-temp injection requires the exact callback player UUID") from error
    if str(player_uuid) != player_uuid_value:
        raise RuntimeError("partial vanilla-temp injection requires a canonical callback player UUID")
    if (
        not isinstance(world_level, str)
        or not world_level
        or world_level in {".", ".."}
        or Path(world_level).is_absolute()
        or Path(world_level).name != world_level
        or "/" in world_level
        or "\\" in world_level
    ):
        raise RuntimeError("partial vanilla-temp injection requires a single safe world-level directory name")

    fixture = Path(fixture)
    world_directory = fixture / world_level
    playerdata_directory = world_directory / "playerdata"
    canonical_file = playerdata_directory / f"{player_uuid}.dat"
    for directory in (fixture, world_directory, playerdata_directory):
        if directory.is_symlink() or not directory.is_dir():
            raise RuntimeError(f"partial vanilla-temp injection requires a real world directory: {directory}")
    if canonical_file.is_symlink() or not canonical_file.is_file() or canonical_file.stat().st_size <= 0:
        raise RuntimeError("partial vanilla-temp injection requires the exact canonical playerdata file")

    temporary = playerdata_directory / f"{player_uuid}-rsfabric-incomplete-temp.dat"
    payload = b"\x1f\x8b\x08"
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_NOFOLLOW", 0)
    descriptor = os.open(temporary, flags, 0o600)
    try:
        remaining = memoryview(payload)
        while remaining:
            written = os.write(descriptor, remaining)
            if written <= 0:
                raise OSError("partial vanilla-temp injection made no write progress")
            remaining = remaining[written:]
        os.fsync(descriptor)
    finally:
        os.close(descriptor)

    directory_descriptor = os.open(
        playerdata_directory,
        os.O_RDONLY | getattr(os, "O_DIRECTORY", 0) | getattr(os, "O_NOFOLLOW", 0),
    )
    try:
        os.fsync(directory_descriptor)
    finally:
        os.close(directory_descriptor)

    return {
        "playerDataRelativePath": str(temporary.relative_to(fixture)),
        "playerUuid": str(player_uuid),
        "bytes": len(payload),
        "sha256": hashlib.sha256(payload).hexdigest(),
        "canonicalDatPresentBeforeInjection": True,
        "fileForce": True,
        "directoryForce": True,
        "injectedAfterActionProcessHalt": True,
    }


def artifact_fingerprint(path):
    artifact = Path(path)
    if artifact.is_symlink() or not artifact.is_file():
        raise RuntimeError(f"runtime artifact must be a regular file: {artifact}")
    return {
        "path": str(artifact.resolve(strict=True)),
        "bytes": artifact.stat().st_size,
        "sha256": sha256(artifact),
    }


def inventory_probe_mod_artifacts(build_artifact, fixture_directory, evidence_directory):
    build_fingerprint = artifact_fingerprint(build_artifact)
    fixture_copy = Path(fixture_directory) / "mods" / Path(build_artifact).name
    fixture_fingerprint = artifact_fingerprint(fixture_copy)
    if (
        build_fingerprint["bytes"] != fixture_fingerprint["bytes"]
        or build_fingerprint["sha256"] != fixture_fingerprint["sha256"]
    ):
        raise RuntimeError(
            "installed M3 inventory callback probe Mod differs from its verified build artifact"
        )
    retained_directory = Path(evidence_directory) / "runtime-artifacts"
    retained_directory.mkdir(parents=True, exist_ok=True)
    retained_fixture_copy = retained_directory / Path(build_artifact).name
    if retained_fixture_copy.exists() or retained_fixture_copy.is_symlink():
        raise RuntimeError("retained M3 callback probe Mod evidence path must be new")
    shutil.copy2(fixture_copy, retained_fixture_copy)
    retained_fingerprint = artifact_fingerprint(retained_fixture_copy)
    if (
        retained_fingerprint["bytes"] != fixture_fingerprint["bytes"]
        or retained_fingerprint["sha256"] != fixture_fingerprint["sha256"]
    ):
        raise RuntimeError("retained M3 callback probe Mod does not match the installed fixture copy")
    return {
        "buildArtifact": build_fingerprint,
        "fixtureInstallation": {
            "sourcePath": fixture_fingerprint["path"],
            "bytes": fixture_fingerprint["bytes"],
            "sha256": fixture_fingerprint["sha256"],
            "retained": False,
        },
        "retainedFixtureCopy": retained_fingerprint,
    }


def verified_source_revision(repository):
    repository = Path(repository).resolve(strict=True)

    def git(*arguments):
        completed = subprocess.run(
            ["git", *arguments],
            cwd=repository,
            check=True,
            capture_output=True,
            text=True,
            timeout=10,
        )
        return completed.stdout.strip()

    dirty = git("status", "--porcelain", "--untracked-files=normal")
    if dirty:
        raise RuntimeError(
            f"M3 evidence requires a clean source tree before the run: {dirty.splitlines()[0]}"
        )
    commit = git("rev-parse", "HEAD")
    tree = git("rev-parse", "HEAD^{tree}")
    if re.fullmatch(r"[0-9a-f]{40}", commit) is None or re.fullmatch(r"[0-9a-f]{40}", tree) is None:
        raise RuntimeError("M3 evidence source revision is not a full Git SHA-1 commit/tree")
    return {"commit": commit, "tree": tree, "workingTreeClean": True}


def installed_m3_phase_environment(environment, *, save_timing_probe=False):
    phase_environment = environment.copy()
    for variable in tuple(phase_environment):
        if variable.startswith("RS_FABRIC_M3_"):
            phase_environment.pop(variable)
    if save_timing_probe:
        phase_environment["RS_FABRIC_M3_SAVE_TIMING_PROBE"] = "1"
    return phase_environment


def installed_player_action_prepare_environment(environment, *, dimension):
    """Give non-Overworld durable action fixtures a safe, dimension-local starting view."""
    prepare_position = M3_PLAYER_ACTION_DIMENSION_PREPARE_POSITIONS.get(dimension)
    prepared_environment = environment.copy()
    if prepare_position is None:
        return prepared_environment

    property_value = ",".join(map(str, prepare_position))
    existing_position = prepared_environment.get(M3_PLAYER_ACTION_PREPARE_POSITION_ENVIRONMENT)
    if existing_position is not None and existing_position != property_value:
        raise RuntimeError(
            "M3 dimension action fixture has a conflicting fixed player-action prepare position"
        )
    prepared_environment[M3_PLAYER_ACTION_PREPARE_POSITION_ENVIRONMENT] = property_value
    return prepared_environment


def installed_m3_player_action_reload_environment(environment, *, bind):
    reload_environment = installed_m3_phase_environment(environment)
    for variable in tuple(reload_environment):
        if variable.startswith("RS_FABRIC_PHASE4_"):
            reload_environment.pop(variable)
    for variable in (
        "RS_FABRIC_PHASE4_MODE",
        "RS_FABRIC_EMBEDDED_RUNTIME_CONFIG",
        "RS_FABRIC_JVM_CALLBACK_JAR",
        "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK",
        "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_READY_FILE",
        "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN",
        "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN_REQUEST_FILE",
        "RS_FABRIC_PLAYER_BREAK_LATE_CALLBACK_WRITE_PROBE",
        "RS_FABRIC_UNKNOWN_CALLBACK_WORLD_WRITE",
        "RS_FABRIC_UNKNOWN_CALLBACK_HANDOFF_FAILURE",
    ):
        reload_environment.pop(variable, None)
    reload_environment["RS_FABRIC_BIND"] = bind
    return reload_environment


def clear_m3_java_fallback_probe_environment(environment):
    for variable in (
        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE",
        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION",
        "RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE",
        "RS_FABRIC_UNKNOWN_CALLBACK_WORLD_WRITE",
        "RS_FABRIC_UNKNOWN_CALLBACK_HANDOFF_FAILURE",
    ):
        environment.pop(variable, None)


def installed_player_reload_runtime_option(
    *,
    java_fallback=False,
    java_owner_gold_after_write_crash=False,
    sequential_break=False,
    duplicate_start_failure=False,
    concurrent_action_start_timeout=False,
    late_callback_write_fence=False,
    after_image_force_failure=False,
    durable_receipt_failure=False,
    durable_inventory_callback=False,
    inventory_callback=False,
):
    if java_owner_gold_after_write_crash:
        return "--m3-player-action-java-owner-gold-durable-recovery-smoke-reload"
    if java_fallback:
        return "--m3-player-action-smoke-reload-air-readback"
    if concurrent_action_start_timeout:
        return "--m3-player-action-smoke-reload-glass-readback"
    if sequential_break:
        return "--m3-player-action-offline-sequential-air-durable-recovery-smoke-reload"
    if late_callback_write_fence:
        return "--m3-player-action-smoke-reload-glass-readback"
    if duplicate_start_failure:
        return "--m3-player-action-smoke-reload-glass"
    if after_image_force_failure:
        return "--m3-player-inventory-callback-offline-durable-recovery-smoke-reload"
    if durable_receipt_failure:
        return "--m3-player-action-glass-durable-recovery-smoke-reload"
    if durable_inventory_callback:
        return "--m3-player-inventory-callback-offline-durable-recovery-smoke-reload"
    if inventory_callback:
        return "--m3-player-inventory-callback-smoke-reload"
    return "--m3-player-action-smoke-reload"


def source_revision_for_profile(repository, args):
    source_bound_profiles = (
        "online_auth_player_inventory_callback_and_reload",
        "player_durable_inventory_callback_and_reload",
        "player_durable_sequential_break_and_reload",
        "player_durable_sequential_break_after_dimension_travel_and_reload",
        "player_durable_sequential_player_break_callback_fallback_and_reload",
        "player_durable_player_break_callback_fallback_replan_and_reload",
        "player_durable_late_player_break_callback_write_fence_and_reload",
        "player_durable_java_fallback_break_and_reload",
        "player_durable_java_fallback_after_write_crash_and_reload",
        "player_duplicate_start_fail_closed_and_reload",
        "player_concurrent_action_start_timeout_and_reload",
        "player_concurrent_action_start_promotion_and_reload",
        "player_concurrent_action_durable_receipt_promotion_and_reload",
        "player_durable_stone_placement_and_reload",
        "player_durable_stone_placement_after_playerdata_force_crash_and_reload",
        "player_durable_inventory_callback_live_tick_save_delay_and_reload",
        "player_durable_inventory_callback_playerdata_file_force_failure_and_reload",
        "player_durable_inventory_callback_playerdata_receipt_rejection_and_reload",
        "player_durable_inventory_callback_close_during_playerdata_force_and_reload",
        "player_durable_inventory_callback_after_playerdata_force_crash_and_reload",
        "online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload",
        "online_auth_durable_player_inventory_callback_after_vanilla_playerdata_backup_crash_and_reload",
        "online_auth_durable_fabric_callback_after_write_crash_and_reload",
        "player_durable_inventory_callback_region_force_failure_and_reload",
        "player_durable_inventory_callback_participant_force_failure_and_reload",
        "player_session_dimension_travel",
    )
    if any(getattr(args, name, False) for name in source_bound_profiles):
        return verified_source_revision(repository)
    return None


def participant_force_failure_scope(boundary):
    if boundary == "participant-published-directory":
        return (
            "one offline loopback Protocol 763 inventory-callback action forced the exact region and playerdata "
            "after-images, then atomically published the final participant candidate before the canonical "
            "directory force failed. The same-world restart accepted that already-committed candidate without "
            "WAL promotion; the headless client read Air in chunk data and the same player's saved Diamond "
            "inventory. The action receipt and packets remained withheld. This is local injected-force evidence "
            "only; it does not prove power-loss behavior, arbitrary Mod/Create compatibility, licensed "
            "authentication, visual review, or M3 Exit"
        )
    if boundary in ("participant-file", "participant-directory"):
        return (
            "one offline loopback Protocol 763 inventory-callback action forced the exact region and playerdata "
            "after-images, then the participant staging file or directory force failed before canonical "
            "publication. The preserved participant WAL was promoted on same-world restart; the headless client "
            "read Air in chunk data and the same player's saved Diamond inventory. The action receipt and packets "
            "remained withheld. This is local injected-force evidence only; it does not prove power-loss behavior, "
            "arbitrary Mod/Create compatibility, licensed authentication, visual review, or M3 Exit"
        )
    raise ValueError("participant force-failure scope requires an exact supported boundary")


def retain_online_client_log(client_report, report_path, evidence_directory, name):
    source_value = client_report.get("clientLogPath")
    expected_sha256 = client_report.get("clientLogSha256")
    if not isinstance(source_value, str) or not source_value:
        raise RuntimeError("online client report lacks its source Minecraft log path")
    if not isinstance(expected_sha256, str) or re.fullmatch(r"[0-9a-f]{64}", expected_sha256) is None:
        raise RuntimeError("online client report lacks a valid Minecraft log SHA-256")
    source = Path(source_value).resolve(strict=True)
    if not source.is_file() or sha256(source) != expected_sha256:
        raise RuntimeError("online client source Minecraft log does not match its reported SHA-256")
    retained = Path(evidence_directory) / name
    if retained.is_symlink():
        raise RuntimeError(f"retained online client log must not be a symlink: {retained}")
    shutil.copy2(source, retained)
    retained_sha256 = sha256(retained)
    if retained_sha256 != expected_sha256:
        raise RuntimeError("retained online client log does not match the client-reported SHA-256")
    client_report["clientLogSourcePath"] = str(source)
    client_report["clientLogPath"] = str(retained)
    report_path = Path(report_path)
    report_path.write_text(json.dumps(client_report, indent=2) + "\n", encoding="utf-8")
    return {
        "path": retained.name,
        "bytes": retained.stat().st_size,
        "sha256": retained_sha256,
    }


def read_recent(path, limit=256 * 1024):
    try:
        with path.open("rb") as source:
            source.seek(0, os.SEEK_END)
            size = source.tell()
            source.seek(max(0, size - limit))
            return source.read().decode("utf-8", errors="replace")
    except FileNotFoundError:
        return ""


def build_m3_region_write_delay_preload(cache_root):
    if not sys.platform.startswith("linux"):
        raise RuntimeError("M3 live-tick save-delay verification requires Linux")
    if sys.maxsize <= 2**32 or os.uname().machine.lower() not in ("x86_64", "amd64"):
        raise RuntimeError("M3 live-tick save-delay verification requires 64-bit x86_64 Linux")
    compiler = shutil.which(os.environ.get("CC", "cc"))
    if compiler is None:
        raise RuntimeError("M3 live-tick save-delay verification requires a C compiler")
    source = REPOSITORY / "scripts" / "test" / "m3-region-write-enospc-preload.c"
    if not source.is_file() or source.is_symlink():
        raise RuntimeError(f"M3 region-write delay shim is missing or unsafe: {source}")
    output_directory = Path(cache_root) / "m3-live-tick-save-delay"
    output_directory.mkdir(parents=True, exist_ok=True)
    if output_directory.is_symlink():
        raise RuntimeError(f"M3 region-write delay cache directory must not be a symlink: {output_directory}")
    output = output_directory / "m3-region-write-enospc-preload.so"
    temporary_output = output_directory / "m3-region-write-enospc-preload.so.tmp"
    if output.is_symlink() or temporary_output.is_symlink():
        raise RuntimeError("M3 region-write delay artifacts must not be symlinks")
    if temporary_output.exists():
        if not temporary_output.is_file():
            raise RuntimeError("M3 region-write delay temporary artifact is not a regular file")
        temporary_output.unlink()
    completed = subprocess.run(
        [
            compiler,
            "-std=gnu11",
            "-O2",
            "-Wall",
            "-Wextra",
            "-Werror",
            "-fPIC",
            "-shared",
            str(source),
            "-o",
            str(temporary_output),
        ],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if completed.returncode != 0:
        temporary_output.unlink(missing_ok=True)
        raise RuntimeError(f"M3 region-write delay shim failed to compile: {completed.stdout.strip()}")
    temporary_output.replace(output)
    if output.is_symlink() or not output.is_file():
        raise RuntimeError("M3 region-write delay shim output is not a regular file")
    return output


def verify_live_tick_region_write_delay(runtime_output, client_report):
    client_session = client_report.get("login") if isinstance(client_report, dict) else None
    action = (
        client_session.get("playerAction")
        if isinstance(client_session, dict)
        else (client_report.get("playerAction") if isinstance(client_report, dict) else None)
    )
    started = re.findall(
        r"RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD "
        r"interface=(write|pwrite|pwrite64|writev) delay_ms=(\d+) target=(\S+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    completed = re.findall(
        r"RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD "
        r"interface=(write|pwrite|pwrite64|writev) delay_ms=(\d+) target=(\S+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    if len(started) != 1 or len(completed) != 1:
        raise RuntimeError("live-tick save-delay run did not produce exactly one started and completed region write")
    if started[0][:3] != completed[0][:3] or started[0][1] != str(M3_REGION_WRITE_DELAY_MS):
        raise RuntimeError("live-tick save-delay markers do not identify the same configured region write delay")
    armed = re.findall(
        r"^RS_FABRIC_M3_REGION_WRITE_FAULT_ARMED chunk_x=(-?\d+) chunk_z=(-?\d+) region=(\S+)$",
        runtime_output,
        re.MULTILINE,
    )
    active = re.findall(
        r"^RS_FABRIC_M3_REGION_WRITE_FAULT_TARGET_CHUNK_ACTIVE chunk_x=(-?\d+) "
        r"chunk_z=(-?\d+) region=(\S+)$",
        runtime_output,
        re.MULTILINE,
    )
    if len(armed) != 1 or len(active) != 1 or armed[0] != active[0]:
        raise RuntimeError("live-tick delay was not armed and activated for one exact pending world chunk")
    action_position = action.get("position") if isinstance(action, dict) else None
    if (
        not isinstance(action_position, list)
        or len(action_position) != 3
        or any(type(value) is not int for value in action_position)
    ):
        raise RuntimeError("Protocol 763 action report lacks the exact committed block position")
    expected_chunk = (action_position[0] // 16, action_position[2] // 16)
    if (
        armed[0][:2] != (str(expected_chunk[0]), str(expected_chunk[1]))
        or armed[0][2] != started[0][2]
    ):
        raise RuntimeError("delayed region file does not match the exact committed player-action chunk")

    completed_writes = re.findall(
        r"^RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=(-?\d+) chunk_z=(-?\d+) "
        r"storage_worker_batch_future_completed=true region_file_force=true "
        r"region_directory_force=true region_readback=true region_durability_worker=true "
        r"final_storage_worker_batch_future_completed=true "
        r"server_thread_wait=false$",
        runtime_output,
        re.MULTILINE,
    )
    matching_completed_writes = [
        completed_write
        for completed_write in completed_writes
        if completed_write == (str(expected_chunk[0]), str(expected_chunk[1]))
    ]
    if len(matching_completed_writes) != 1:
        raise RuntimeError(
            "live-tick save-delay run did not prove exactly one completed StorageIoWorker region write "
            "with asynchronous force/readback ordering for the action chunk"
        )
    final_barrier_queued = re.findall(
        r"^RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_QUEUED chunk_x=(-?\d+) chunk_z=(-?\d+) "
        r"storage_worker_batch_future=true server_thread_wait=false$",
        runtime_output,
        re.MULTILINE,
    )
    final_barrier_completed = re.findall(
        r"^RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_COMPLETED chunk_x=(-?\d+) chunk_z=(-?\d+) "
        r"worker_future_completed=true server_thread_wait=false$",
        runtime_output,
        re.MULTILINE,
    )
    if (
        final_barrier_queued != [(str(expected_chunk[0]), str(expected_chunk[1]))]
        or final_barrier_completed != final_barrier_queued
        or runtime_output.index(M3_FINAL_STORAGE_BARRIER_QUEUED) < runtime_output.index(M3_REGION_WRITE_DELAY_COMPLETED)
        or runtime_output.index(M3_FINAL_STORAGE_BARRIER_COMPLETED) < runtime_output.index(M3_FINAL_STORAGE_BARRIER_QUEUED)
    ):
        raise RuntimeError(
            "live-tick save-delay run lacks one completed post-save StorageIoWorker barrier for the exact chunk"
        )

    durability_started = re.findall(
        r"^RS_FABRIC_M3_REGION_DURABILITY_DELAY_STARTED source=test-delay delay_ms=(\d+) "
        r"region_file=(\S+) thread=(\S+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    durability_completed = re.findall(
        r"^RS_FABRIC_M3_REGION_DURABILITY_DELAY_COMPLETED source=test-delay delay_ms=(\d+) "
        r"region_file=(\S+) thread=(\S+) monotonic_ns=(\d+) elapsed_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    queued_region_io = re.findall(
        r"^RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED revision=(\d+) "
        r"chunk_x=(-?\d+) chunk_z=(-?\d+) region_file=(\S+) "
        r"force_and_readback_worker=true server_thread_wait=false digest=([0-9a-f]{64})$",
        runtime_output,
        re.MULTILINE,
    )
    forced_region = re.findall(
        r"^RS_FABRIC_M3_REGION_WRITE_FORCED revision=(\d+) chunk_x=(-?\d+) chunk_z=(-?\d+) "
        r"file_force=true directory_force=true exact_chunk_readback=true "
        r"force_and_readback_worker=true server_thread_wait=false digest=([0-9a-f]{64})$",
        runtime_output,
        re.MULTILINE,
    )
    if len(durability_started) != 1 or len(durability_completed) != 1:
        raise RuntimeError("live-tick save-delay run lacks exactly one delayed region force/readback worker")
    if len(queued_region_io) != 1 or len(forced_region) != 1:
        raise RuntimeError("live-tick save-delay run lacks exact region durability queue/force receipts")
    durability_start = durability_started[0]
    durability_end = durability_completed[0]
    if (
        durability_start[:3] != durability_end[:3]
        or durability_start[0] != str(M3_REGION_DURABILITY_DELAY_MS)
        or durability_start[2] != "rsfabric-m3-region-durability"
        or Path(durability_start[1]).name != Path(started[0][2]).name
        or queued_region_io[0][1:4]
        != (str(expected_chunk[0]), str(expected_chunk[1]), Path(started[0][2]).name)
        or forced_region[0][1:3] != (str(expected_chunk[0]), str(expected_chunk[1]))
        or forced_region[0][0] != queued_region_io[0][0]
        or forced_region[0][3] != queued_region_io[0][4]
    ):
        raise RuntimeError("region durability delay and receipts do not identify the exact action region/chunk")
    durability_started_ns = int(durability_start[3])
    durability_completed_ns = int(durability_end[3])
    durability_elapsed_ns = durability_completed_ns - durability_started_ns
    if (
        durability_elapsed_ns < M3_REGION_DURABILITY_DELAY_MS * 1_000_000
        or durability_elapsed_ns != int(durability_end[4])
    ):
        raise RuntimeError("region force/readback did not span the configured worker delay")

    started_ns, completed_ns = int(started[0][3]), int(completed[0][3])
    elapsed_ns = completed_ns - started_ns
    if elapsed_ns < M3_REGION_WRITE_DELAY_MS * 1_000_000:
        raise RuntimeError("exact region write did not span the configured delay")

    started_position = runtime_output.index(M3_REGION_WRITE_DELAY_STARTED)
    completed_position = runtime_output.index(M3_REGION_WRITE_DELAY_COMPLETED)
    write_completed = re.search(
        rf"(?m)^{re.escape(M3_REGION_WRITE_COMPLETED)}"
        rf"chunk_x={expected_chunk[0]} chunk_z={expected_chunk[1]} "
        r"storage_worker_batch_future_completed=true region_file_force=true "
        r"region_directory_force=true region_readback=true region_durability_worker=true "
        r"final_storage_worker_batch_future_completed=true "
        r"server_thread_wait=false$",
        runtime_output,
    )
    if (
        write_completed is None
        or write_completed.start() < completed_position
        or write_completed.start() < runtime_output.index(M3_REGION_DURABILITY_DELAY_COMPLETED)
    ):
        raise RuntimeError("exact StorageIoWorker region write did not complete after the injected delay")
    window = runtime_output[started_position:completed_position]
    server_headers = list(re.finditer(r'(?m)^"Server thread" #[^\n]*\n', window))
    io_headers = list(re.finditer(r'(?m)^"IO-Worker-[^"\n]+" #[^\n]*\n', window))
    if len(server_headers) != 1 or not io_headers:
        raise RuntimeError("thread dump during the delayed write lacks a unique Server thread or IO-Worker")

    def thread_stack(headers, index):
        header = headers[index]
        next_header = re.search(r'(?m)^"[^"\n]+" #[^\n]*\n', window[header.end():])
        end = header.end() + next_header.start() if next_header is not None else len(window)
        return window[header.end():end]

    server_stack = thread_stack(server_headers, 0)
    io_stacks = [thread_stack(io_headers, index) for index in range(len(io_headers))]
    if (
        "java.lang.Thread.State: RUNNABLE" not in server_stack
        or any(token in server_stack for token in ("CompletableFuture.join", "completeAll(", "pwrite0"))
    ):
        raise RuntimeError("Minecraft Server thread was blocked waiting for or performing the delayed region write")
    if not any(
        "FileDispatcherImpl.pwrite0" in stack
        and ("StorageIoWorker.write" in stack or "class_4698.method_23701" in stack)
        for stack in io_stacks
    ):
        raise RuntimeError("thread dump did not capture an IO-Worker blocked in the real region-file write")

    release = runtime_output.find("RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ")
    if release < write_completed.start():
        raise RuntimeError("durable player-action packets were released before the completed StorageIoWorker region write")
    receipt_artifacts = _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ")
    if (
        len(receipt_artifacts) != 1
        or "region_force_worker_completed=true exact_region_chunk_readback=true" not in receipt_artifacts[0]
        or runtime_output.index(M3_FINAL_STORAGE_BARRIER_COMPLETED) > runtime_output.index(M3_REGION_DURABILITY_IO_QUEUED)
        or runtime_output.index("RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ") > runtime_output.index(WORLD_DURABLE_RECEIPT)
    ):
        raise RuntimeError("durable receipt does not bind the post-save worker region force/readback proof")
    participant_delay_evidence = verify_live_tick_participant_durability_delay(runtime_output, action)
    participant_started_ns = participant_delay_evidence["delayStartedMonotonicNs"]
    participant_completed_ns = participant_delay_evidence["delayCompletedMonotonicNs"]
    if not completed_ns <= durability_started_ns < durability_completed_ns <= participant_started_ns:
        raise RuntimeError("region write, region force/readback, and participant I/O delays were out of order")
    delay_span_ns = participant_completed_ns - started_ns
    if delay_span_ns >= M3_TRANSACTION_SAVE_DEADLINE_NS:
        raise RuntimeError("injected save delays spanned the transaction save deadline")

    keep_alive_times = action.get("keepAliveResponseMonotonicNs")
    responses = action.get("keepAliveResponses")
    if (
        not isinstance(keep_alive_times, list)
        or any(type(value) is not int or value <= 0 for value in keep_alive_times)
        or not isinstance(responses, list)
    ):
        raise RuntimeError("Protocol 763 action report lacks valid KeepAlive response evidence")
    # This fixture admits one session. A 7-second stage may contain no heartbeat
    # because the deferred world tick heartbeat runs every 15 seconds.
    sends = [
        (int(heartbeat_id), int(sent_ns))
        for heartbeat_id, sent_ns in re.findall(
            r"^RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=1 id=(-?\d+) monotonic_ns=(\d+)$",
            runtime_output,
            re.MULTILINE,
        )
        if started_ns < int(sent_ns) < participant_completed_ns
    ]
    matched = set()
    for response in responses:
        if (
            not isinstance(response, dict)
            or type(response.get("id")) is not int
            or type(response.get("monotonicNs")) is not int
            or response["monotonicNs"] <= 0
        ):
            raise RuntimeError("Protocol 763 action report contains an invalid KeepAlive response")
        heartbeat_id, response_ns = response["id"], response["monotonicNs"]
        if (
            started_ns < response_ns < participant_completed_ns
            and response_ns in keep_alive_times
            and any(sent_id == heartbeat_id and sent_ns < response_ns for sent_id, sent_ns in sends)
        ):
            matched.add((heartbeat_id, response_ns))
    if not matched:
        raise RuntimeError("no KeepAlive response matched a server heartbeat during the save I/O window")

    return {
        "targetRegionFile": started[0][2],
        "writeInterface": started[0][0],
        "delayMilliseconds": int(started[0][1]),
        "delayStartedMonotonicNs": started_ns,
        "delayCompletedMonotonicNs": completed_ns,
        "delayElapsedMilliseconds": elapsed_ns // 1_000_000,
        "saveDelaySpanMilliseconds": delay_span_ns // 1_000_000,
        "deferredWorldTickKeepAlivePacketsDuringSave": len(sends),
        "matchedDeferredWorldTickKeepAliveResponses": len(matched),
        "serverThreadRunnableDuringWrite": True,
        "storageIoWorkerBlockedInRegionWrite": True,
        "regionForceAndReadbackWorker": durability_start[2],
        "regionForceAndReadbackDelayMilliseconds": durability_elapsed_ns // 1_000_000,
        "participantForceAndReadbackWorker": participant_delay_evidence,
        "exactRegionWriteFutureCompletedBeforePacketRelease": True,
        "finalStorageBarrierCompletedBeforeRegionForce": True,
        "durabilityGateReleasedAfterWrite": True,
    }


def verify_durable_receipt_replay(runtime_output):
    expected_records = {
        "WORLD_COMMIT_DURABLE_ACCEPTED": r"sequence=(\d+) revision=1 durable_revision=1",
        "PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED": (
            r"tick_sequence=(\d+) operation_sequence=1 generation=1 position=-?\d+,-?\d+,-?\d+ durable_receipt=true"
        ),
        "WORLD_COMMIT_DURABLE_REPLAYED": r"sequence=(\d+) revision=1",
        "TEST_DURABLE_RECEIPT_REPLAYED": r"sequence=(\d+) revision=1 original_receipt=true server_thread=true",
    }
    offsets = []
    sequences = set()
    for marker, fields in expected_records.items():
        lines = _marker_lines(runtime_output, f"RS_FABRIC_M3_{marker} ")
        if len(lines) != 1:
            raise RuntimeError(f"receipt replay requires exactly one {marker} record")
        match = re.fullmatch(rf"RS_FABRIC_M3_{marker} {fields}", lines[0])
        if match is None:
            raise RuntimeError(f"invalid receipt replay evidence for {marker}")
        offsets.append(runtime_output.index(lines[0]))
        sequences.add(int(match[1]))
    if len(sequences) != 1 or offsets != sorted(offsets):
        raise RuntimeError("the receipt replay did not follow the matching single durable acceptance and release")
    return {"sequence": sequences.pop(), "revision": 1, "replayedOriginal": True, "packetGateReleases": 1}


def verify_live_tick_participant_durability_delay(runtime_output, action):
    started = re.findall(
        r"^RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_STARTED source=test-delay delay_ms=(\d+) "
        r"participant_file=(\S+) thread=(\S+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    completed = re.findall(
        r"^RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_COMPLETED source=test-delay delay_ms=(\d+) "
        r"participant_file=(\S+) thread=(\S+) monotonic_ns=(\d+) elapsed_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    queued = re.findall(
        r"^RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED sequence=(\d+) revision=(\d+) "
        r"participant_file=(\S+) candidate_bytes=(\d+) candidate_write_force_readback_worker=true "
        r"atomic_publish_after_candidate_force=true canonical_wal_preserved=true "
        r"server_thread_wait=false receipt_deferred=true$",
        runtime_output,
        re.MULTILINE,
    )
    readbacks = re.findall(
        r"^RS_FABRIC_M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED sequence=(\d+) revision=(\d+) "
        r"participant_file_force=true participant_directory_force=true persisted_state_readback=true "
        r"participant_wal_cleared=true candidate_atomic_publish=true canonical_path_readback=true "
        r"region_file_force=true region_directory_force=true "
        r"worker_thread=(\S+)$",
        runtime_output,
        re.MULTILINE,
    )
    if len(started) != 1 or len(completed) != 1 or len(queued) != 1 or len(readbacks) != 1:
        raise RuntimeError("live-tick run lacks exactly one queued, delayed, and read-back participant operation")
    start = started[0]
    end = completed[0]
    queued_io = queued[0]
    readback = readbacks[0]
    position = action.get("position") if isinstance(action, dict) else None
    region_forced = re.fullmatch(
        r"RS_FABRIC_M3_REGION_WRITE_FORCED revision=(\d+) chunk_x=(-?\d+) chunk_z=(-?\d+) "
        r"file_force=true directory_force=true exact_chunk_readback=true "
        r"force_and_readback_worker=true server_thread_wait=false digest=([0-9a-f]{64})",
        _marker_lines(runtime_output, "RS_FABRIC_M3_REGION_WRITE_FORCED ")[0]
        if len(_marker_lines(runtime_output, "RS_FABRIC_M3_REGION_WRITE_FORCED ")) == 1
        else "",
    )
    if (
        not isinstance(position, list)
        or len(position) != 3
        or any(type(value) is not int for value in position)
        or region_forced is None
        or (region_forced.group(1), region_forced.group(2), region_forced.group(3))
        != (queued_io[1], str(position[0] >> 4), str(position[2] >> 4))
    ):
        raise RuntimeError(
            "participant delay evidence has no exact durable action and region receipt "
            f"(position={position!r} queued={queued_io!r} region={region_forced!r})"
        )
    _verify_participant_candidate_prepared(
        runtime_output,
        queued_io[1],
        position[0] >> 4,
        position[2] >> 4,
        region_forced.group(4),
        allow_saved_after_candidate=True,
    )
    started_ns, completed_ns = int(start[3]), int(end[3])
    elapsed_ns = completed_ns - started_ns
    if (
        start[:3] != end[:3]
        or start[0] != str(M3_PARTICIPANT_DURABILITY_DELAY_MS)
        or start[2] != "rsfabric-m3-participant-durability"
        or queued_io[2] != Path(start[1]).name
        or not 1 <= int(queued_io[3]) <= 65536
        or readback[:2] != queued_io[:2]
        or readback[2] != start[2]
        or elapsed_ns < M3_PARTICIPANT_DURABILITY_DELAY_MS * 1_000_000
        or elapsed_ns != int(end[4])
    ):
        raise RuntimeError("participant delay, queue, and readback do not share the exact revision and worker")

    started_position = runtime_output.index(M3_PARTICIPANT_DURABILITY_DELAY_STARTED)
    completed_position = runtime_output.index(M3_PARTICIPANT_DURABILITY_DELAY_COMPLETED)
    window = runtime_output[started_position:completed_position]
    server_headers = list(re.finditer(r'(?m)^"Server thread" #[^\n]*\n', window))
    worker_headers = list(re.finditer(r'(?m)^"rsfabric-m3-participant-durability" #[^\n]*\n', window))

    def thread_stack(thread_window, headers, index):
        header = headers[index]
        next_header = re.search(r'(?m)^"[^"\n]+" #[^\n]*\n', thread_window[header.end():])
        end_offset = header.end() + next_header.start() if next_header is not None else len(thread_window)
        return thread_window[header.end():end_offset]

    if len(server_headers) != 1 or len(worker_headers) != 1:
        raise RuntimeError("participant delay thread dump lacks one Minecraft Server and participant worker thread")
    server_stack = thread_stack(window, server_headers, 0)
    worker_stack = thread_stack(window, worker_headers, 0)
    server_state = re.search(r"(?m)^\s*java\.lang\.Thread\.State: ([A-Z_]+)", server_stack)
    server_in_tick_loop = server_state is not None and server_state.group(1) == "RUNNABLE"
    server_in_normal_tick_wait = (
        server_state is not None
        and server_state.group(1) == "TIMED_WAITING"
        and "java.util.concurrent.locks.LockSupport.parkNanos" in server_stack
        and "net.minecraft.server.MinecraftServer.method_16208" in server_stack
    )
    if (
        not (server_in_tick_loop or server_in_normal_tick_wait)
        or any(
            token in server_stack
            for token in (
                "CompletableFuture.join",
                "CompletableFuture.get",
                "FileChannelImpl.force",
                "FileDispatcherImpl.force0",
                "GZIPInputStream.read",
                "NbtIo.read",
            )
        )
        or "java.lang.Thread.State: TIMED_WAITING" not in worker_stack
        or "M3ParticipantDurabilityIo.applyTestDelay" not in worker_stack
        or "Thread.sleep" not in worker_stack
    ):
        raise RuntimeError("participant force/readback delay blocked the Server thread or ran outside its worker")

    readback_position = runtime_output.index(M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED)
    receipt_position = runtime_output.index(WORLD_DURABLE_RECEIPT)
    gate_release_position = runtime_output.index(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
    saved_rows = _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED ")
    if len(saved_rows) != 1:
        raise RuntimeError("successful participant durability lacks one exact completed chunk save")
    saved_position = runtime_output.index(saved_rows[0])
    if not completed_position < readback_position < saved_position < receipt_position < gate_release_position:
        raise RuntimeError("participant readback, chunk save, durable receipt, and packet release were out of order")
    return {
        "delayMilliseconds": int(start[0]),
        "elapsedMilliseconds": elapsed_ns // 1_000_000,
        "workerThread": start[2],
        "serverThreadNotBlockedDuringDelay": True,
        "delayStartedMonotonicNs": started_ns,
        "delayCompletedMonotonicNs": completed_ns,
        "exactReadbackBeforeReceipt": True,
        "receiptBeforePacketRelease": True,
    }


def run_client_during_live_tick_region_write_delay(command, environment, client_log, runtime, runtime_log):
    timeout_seconds = M3_LIVE_TICK_SAVE_DELAY_CLIENT_TIMEOUT_SECONDS + 30
    deadline = time.monotonic() + timeout_seconds
    region_signaled_at_ns = None
    participant_signaled_at_ns = None
    client_process = None
    with client_log.open("wb") as log:
        client_process = subprocess.Popen(
            command,
            cwd=REPOSITORY,
            env=environment,
            stdout=log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        try:
            while time.monotonic() < deadline:
                runtime_output = read_recent(runtime_log, limit=8 * 1024 * 1024)
                if M3_REGION_WRITE_DELAY_STARTED in runtime_output and region_signaled_at_ns is None:
                    if os.name != "posix" or not hasattr(signal, "SIGQUIT"):
                        raise RuntimeError("live JVM thread-dump signal is unavailable")
                    runtime.send_signal(signal.SIGQUIT)
                    region_signaled_at_ns = time.monotonic_ns()
                if (
                    M3_PARTICIPANT_DURABILITY_DELAY_STARTED in runtime_output
                    and participant_signaled_at_ns is None
                ):
                    if os.name != "posix" or not hasattr(signal, "SIGQUIT"):
                        raise RuntimeError("live JVM thread-dump signal is unavailable")
                    runtime.send_signal(signal.SIGQUIT)
                    participant_signaled_at_ns = time.monotonic_ns()
                if client_process.poll() is not None:
                    if M3_PARTICIPANT_DURABILITY_DELAY_COMPLETED in runtime_output:
                        break
                    if M3_PARTICIPANT_DURABILITY_DELAY_STARTED not in runtime_output:
                        break
                time.sleep(0.05)
            else:
                raise TimeoutError(f"headless Protocol 763 client exceeded {timeout_seconds}s during save-delay run")
        finally:
            if client_process.poll() is None:
                client_process.terminate()
                try:
                    client_process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    client_process.kill()
                    client_process.wait(timeout=5)

    if client_process.returncode != 0:
        raise RuntimeError(
            f"headless Protocol 763 client exited with {client_process.returncode} during save-delay run:\n"
            f"{read_recent(client_log, limit=128 * 1024)}"
        )
    output = read_recent(runtime_log, limit=8 * 1024 * 1024)
    if (
        region_signaled_at_ns is None
        or participant_signaled_at_ns is None
        or M3_REGION_WRITE_DELAY_COMPLETED not in output
        or M3_PARTICIPANT_DURABILITY_DELAY_COMPLETED not in output
    ):
        raise RuntimeError("live-tick run missed a worker thread-dump signal or durability completion marker")
    return {
        "regionThreadDumpSignalMonotonicNs": region_signaled_at_ns,
        "participantThreadDumpSignalMonotonicNs": participant_signaled_at_ns,
    }


def wait_for_markers(process, log_path, markers, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        output = read_recent(log_path)
        if all(marker in output for marker in markers):
            return output
        if process.poll() is not None:
            raise RuntimeError(
                f"runtime exited with {process.returncode} before markers {markers}:\n{output}"
            )
        time.sleep(0.25)
    raise TimeoutError(f"runtime did not emit {markers} within {timeout} seconds:\n{read_recent(log_path)}")


def wait_for_markers_in_log(process, log_path, markers, timeout):
    """Find durable evidence markers even when high-volume output has evicted the log tail."""
    marker_bytes = tuple(marker.encode("utf-8") for marker in markers)
    if not marker_bytes or any(not marker for marker in marker_bytes):
        raise ValueError("streamed runtime marker wait requires non-empty marker strings")
    missing = set(marker_bytes)
    overlap_limit = max(map(len, marker_bytes)) - 1
    log_path = Path(log_path)
    deadline = time.monotonic() + timeout
    while not log_path.is_file():
        if process.poll() is not None:
            raise RuntimeError(
                f"runtime exited with {process.returncode} before log {log_path.name} was created"
            )
        if time.monotonic() >= deadline:
            raise TimeoutError(f"runtime log {log_path.name} was not created within {timeout} seconds")
        time.sleep(0.1)

    overlap = b""
    with log_path.open("rb") as log:
        while True:
            chunk = log.read(64 * 1024)
            if chunk:
                sample = overlap + chunk
                missing.difference_update({marker for marker in missing if marker in sample})
                if not missing:
                    return
                overlap = sample[-overlap_limit:] if overlap_limit else b""
            if process.poll() is not None:
                raise RuntimeError(
                    f"runtime exited with {process.returncode} before markers {markers}:\n"
                    f"{read_recent(log_path)}"
                )
            if time.monotonic() >= deadline:
                raise TimeoutError(
                    f"runtime did not emit {markers} within {timeout} seconds:\n{read_recent(log_path)}"
                )
            time.sleep(0.1)


def wait_for_control_file(path, expected_content, timeout, *, client_process, runtime_log):
    path = Path(path)
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if path.is_symlink():
            raise RuntimeError(f"M3 callback-replan control path cannot be a symlink: {path.name}")
        if path.exists():
            if not path.is_file() or path.read_text(encoding="ascii") != expected_content:
                raise RuntimeError(
                    f"M3 callback-replan control file {path.name!r} has invalid contents"
                )
            return
        if client_process.poll() is not None:
            raise RuntimeError(
                f"Protocol 763 client exited with {client_process.returncode} before {path.name} appeared:\n"
                f"{read_recent(runtime_log)}"
            )
        time.sleep(0.02)
    raise TimeoutError(f"M3 callback-replan control file {path.name!r} was not created in time")


def write_control_file(path, content):
    path = Path(path)
    if path.exists() or path.is_symlink():
        raise RuntimeError(f"refusing to overwrite M3 callback-replan control file {path.name!r}")
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x", encoding="ascii") as control_file:
        control_file.write(content)


def wait_for_second_action_start(process, log_path, timeout):
    start_pattern = re.compile(
        r"RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=([^ ]+) epoch=([^ ]+) "
        r"operation_sequence=2 idempotency_key=([0-9a-fA-F-]{36}) generation=(\d+) "
        r"uuid=([0-9a-fA-F-]{36}) phase=start packet_sequence=(\d+) "
        r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"expected=minecraft:glass vanilla_handler=true"
    )
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        output = read_recent(log_path, limit=8 * 1024 * 1024)
        matches = [start_pattern.fullmatch(line) for line in output.splitlines()]
        matches = [match for match in matches if match is not None]
        if len(matches) == 1:
            return matches[0]
        if len(matches) > 1:
            raise RuntimeError("callback-replan run admitted more than one exact second START")
        if process.poll() is not None:
            raise RuntimeError(
                f"runtime exited with {process.returncode} before the second action START:\n{output}"
            )
        time.sleep(0.02)
    raise TimeoutError(f"runtime did not authorize the exact second action START:\n{read_recent(log_path)}")


def run_protocol_client_with_callback_replan_barrier(
    command,
    environment,
    client_log,
    runtime_process,
    runtime_log,
    *,
    client_ready_file,
    callback_registration_request_file,
    stop_release_file,
):
    with client_log.open("wb") as log:
        client_process = subprocess.Popen(
            command,
            cwd=REPOSITORY,
            env=environment,
            stdout=log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        try:
            wait_for_control_file(
                client_ready_file,
                "ready\n",
                90,
                client_process=client_process,
                runtime_log=client_log,
            )
            wait_for_second_action_start(runtime_process, runtime_log, 30)
            write_control_file(callback_registration_request_file, "register\n")
            wait_for_markers(
                runtime_process,
                runtime_log,
                [
                    "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED event=AFTER "
                    "pending_player_action_start=true pending_rust_mutation=false player_break_scope=false",
                    "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_TEST_REGISTERED ",
                ],
                timeout=30,
            )
            write_control_file(stop_release_file, "release\n")
            status = client_process.wait(timeout=120)
        except BaseException:
            terminate_and_reap(
                client_process,
                10,
                lambda: os.killpg(client_process.pid, signal.SIGTERM),
                lambda: os.killpg(client_process.pid, signal.SIGKILL),
                process_group_is_alive=lambda: process_group_is_alive(client_process.pid),
            )
            raise
        if status != 0:
            raise RuntimeError(
                f"Protocol 763 callback-replan client exited with {status}:\n"
                f"{read_recent(client_log)}"
            )


def run_protocol_client_after_durable_baseline(
    command,
    environment,
    client_log,
    runtime_process,
    runtime_log,
    *,
    ready_file,
    release_file,
):
    """Hold a live block action until the installed server confirms its forced baseline."""
    with client_log.open("wb") as log:
        client_process = subprocess.Popen(
            command,
            cwd=REPOSITORY,
            env=environment,
            stdout=log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        try:
            wait_for_control_file(
                ready_file,
                "ready\n",
                120,
                client_process=client_process,
                runtime_log=client_log,
            )
            wait_for_markers_in_log(
                runtime_process,
                runtime_log,
                [PLAYER_ACTION_BASELINE_PREPARED],
                timeout=120,
            )
            write_control_file(release_file, "release\n")
            status = client_process.wait(timeout=120)
        except BaseException:
            terminate_and_reap(
                client_process,
                10,
                lambda: os.killpg(client_process.pid, signal.SIGTERM),
                lambda: os.killpg(client_process.pid, signal.SIGKILL),
                process_group_is_alive=lambda: process_group_is_alive(client_process.pid),
            )
            raise
        if status != 0:
            raise RuntimeError(
                f"Protocol 763 baseline-gated action client exited with {status}:\n"
                f"{read_recent(client_log)}"
            )


def installed_world_identity(output, label):
    lines = [line for line in output.splitlines() if line.startswith(WORLD_READY)]
    if len(lines) != 1:
        raise RuntimeError(f"{label} runtime must report exactly one loaded world identity")
    match = re.search(r"world_id=([^ ]+) level=([^ ]+)", lines[0])
    if match is None:
        raise RuntimeError(f"{label} runtime world identity marker is malformed: {lines[0]}")
    return match.group(1), match.group(2)


def verify_player_action_identity(
    output,
    client_output,
    *,
    require_inventory_callback=False,
    expected_completed_sessions=1,
    expected_action_count=1,
    fallback_sequence=False,
    expected_session_identities=None,
    expected_action_generation=None,
    dimension="minecraft:overworld",
):
    if expected_action_count == 2:
        if require_inventory_callback:
            raise RuntimeError("sequential durable block actions cannot request inventory callback evidence")
        if fallback_sequence:
            return verify_java_fallback_player_action_identity(
                output,
                client_output,
                expected_completed_sessions=expected_completed_sessions,
            )
        return verify_sequential_player_action_identity(
            output,
            client_output,
            expected_completed_sessions=expected_completed_sessions,
            dimension=dimension,
        )
    if expected_action_count != 1:
        raise ValueError("installed player-action identity verifier supports one or two exact actions")
    accepted_snapshots = [
        line for line in output.splitlines() if line.startswith(PLAYER_ACTION_WORLD_SNAPSHOT)
    ]
    completed_sessions = [
        line for line in output.splitlines() if line.startswith(SESSION_COMPLETE)
    ]
    committed_actions = [
        line
        for line in output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
    ]
    client_actions = [
        line for line in client_output.splitlines() if line.startswith("M3_PLAYER_BLOCK_BREAK_OK ")
    ]
    if (
        len(accepted_snapshots) != 1
        or len(completed_sessions) != expected_completed_sessions
        or len(committed_actions) != 1
        or len(client_actions) != 1
    ):
        raise RuntimeError(
            "player-action evidence must contain one Rust snapshot, the expected completed sessions, "
            "one Java commit, and one real client action"
        )

    snapshot = re.search(
        r"world_id=([^ ]+) epoch=([^ ]+) idempotency_key=([^ ]+) sequence=\d+ "
        r"generation=\d+ player_uuid=([^ ]+) dimension=minecraft:overworld "
        r"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:air state_id=0 "
        r"action_receipt=v1:([^ ]+)",
        accepted_snapshots[0],
    )
    committed = re.search(
        r"world_id=([^ ]+) epoch=([^ ]+) operation_sequence=(\d+) "
        r"idempotency_key=([^ ]+) generation=\d+ uuid=([^ ]+) "
        rf"dimension=minecraft:overworld position={M3_BLOCK_POSITION_MARKER_PATTERN}"
        r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"expected=minecraft:glass result=minecraft:air state_id=0 "
        r"vanilla_handler=true server_thread=true durable=false",
        committed_actions[0],
    )
    client_action = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_OK position=\((-?\d+), (-?\d+), (-?\d+)\) "
        r"glass_update=True initial_state_id=(\d+) unpaired_abort_sent=True "
        r"acknowledged_abort_handoff=False "
        r"start_ack=True stop_ack=True sequence_start=\d+ sequence_end=\d+ "
        r"ack_sequences=(\d+),(\d+) air_update=True final_state_id=0 packets=\d+",
        client_actions[0],
    )
    if snapshot is None or committed is None or client_action is None:
        raise RuntimeError("player-action evidence contains a malformed world, receipt, commit, or client record")

    action_world_id, action_level = installed_world_identity(output, "action")
    action_uuid = snapshot.group(4)
    snapshot_generation = re.search(r"generation=(\d+)", accepted_snapshots[0])
    committed_generation = re.search(r"generation=(\d+)", committed_actions[0])
    session_rows = [
        re.fullmatch(
            r"RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation=(\d+) uuid=([^ ]+) "
            r"username=([^ ]+) rust_packets_to_java=\d+ java_packets_to_rust=\d+ "
            r"java_outbound_bytes=\d+ rust_disconnect=true java_close=true",
            line,
        )
        for line in completed_sessions
    ]
    if (
        any(value is None for value in (snapshot_generation, committed_generation))
        or any(row is None for row in session_rows)
    ):
        raise RuntimeError("player-action evidence is missing its Rust session generation")
    if expected_session_identities is None:
        if expected_action_generation is not None:
            raise ValueError("expected action generation requires the exact expected session identities")
        expected_action_generation = int(session_rows[0].group(1))
        expected_action_session = next(
            (row for row in session_rows if int(row.group(1)) == expected_action_generation),
            None,
        )
        session_identity_matches = (
            [int(row.group(1)) for row in session_rows]
            == list(range(1, expected_completed_sessions + 1))
            and all(row.group(2) == snapshot.group(4) and row.group(3) == "M3Installed" for row in session_rows)
        ) if snapshot is not None else False
    else:
        if not isinstance(expected_session_identities, list) or len(expected_session_identities) != expected_completed_sessions:
            raise ValueError("expected session identities must describe each completed M3 player session")
        expected_identity_by_generation = {}
        for identity in expected_session_identities:
            if (
                not isinstance(identity, dict)
                or type(identity.get("generation")) is not int
                or identity["generation"] <= 0
                or not isinstance(identity.get("uuid"), str)
                or re.fullmatch(r"[0-9a-fA-F-]{36}", identity["uuid"]) is None
                or not isinstance(identity.get("username"), str)
            ):
                raise ValueError("expected session identity has malformed generation, UUID, or username")
            if identity["generation"] in expected_identity_by_generation:
                raise ValueError("expected session identities repeat a Rust generation")
            expected_identity_by_generation[identity["generation"]] = identity
        observed_identity_by_generation = {
            int(row.group(1)): {"uuid": row.group(2).lower(), "username": row.group(3)}
            for row in session_rows
        }
        if expected_action_generation is None:
            raise ValueError("distinct player identities require an exact action-owner generation")
        expected_action_session = next(
            (row for row in session_rows if int(row.group(1)) == expected_action_generation),
            None,
        )
        session_identity_matches = (
            set(observed_identity_by_generation) == set(expected_identity_by_generation)
            and all(
                observed_identity_by_generation[generation]
                == {
                    "uuid": identity["uuid"].lower(),
                    "username": identity["username"],
                }
                for generation, identity in expected_identity_by_generation.items()
            )
        )
    if expected_action_session is None:
        raise RuntimeError("Rust player-action owner generation has no matching completed Java session")
    action_position = tuple(map(int, snapshot.groups()[4:7]))
    action_receipt = snapshot.group(8)
    receipt = re.fullmatch(
        r"(\d+):([^:]+):(\d+):(\d+):([^:]+:[^:]+):(\d+)",
        action_receipt,
    )
    session_generation = re.search(r"generation=(\d+)", completed_sessions[0])
    if session_generation is None:
        raise RuntimeError("player-action evidence is missing its completed Rust session generation")
    session_uuid = expected_action_session.group(2)
    try:
        snapshot_idempotency_key = str(uuid.UUID(snapshot.group(3)))
        action_idempotency_key = str(uuid.UUID(receipt.group(2))) if receipt is not None else None
    except ValueError as error:
        raise RuntimeError("player-action snapshot or action idempotency key is not a UUID") from error

    identity_matches = (
        snapshot.group(1) == action_world_id
        and snapshot.group(2) == committed.group(2)
        and session_uuid == action_uuid == committed.group(5)
        and session_identity_matches
        and all("rust_disconnect=true java_close=true" in line for line in completed_sessions)
        and snapshot_generation.group(1) == committed_generation.group(1) == expected_action_session.group(1)
        and committed.group(1) == action_world_id
        and tuple(map(int, committed.groups()[5:8])) == action_position
        and receipt is not None
        and receipt.group(1) == committed.group(3)
        and receipt.group(2) == committed.group(4) == action_idempotency_key
        and receipt.group(5) == "minecraft:glass"
        and int(receipt.group(6)) == int(client_action.group(4))
        and tuple(map(int, client_action.groups()[0:3])) == action_position
        and receipt.group(3) == client_action.group(5)
        and receipt.group(4) == client_action.group(6)
        and "air_update=True" in client_output
        and "final_state_id=0" in client_output
    )
    if not identity_matches:
        raise RuntimeError(
            "Java commit, Rust receipt, completed session, and actual client action do not share one world/player/action identity"
        )

    inventory_callback_evidence = None
    if require_inventory_callback:
        inventory_callback_receipts = [
            line for line in output.splitlines() if line.startswith(INVENTORY_CALLBACK_COMMITTED)
        ]
        inventory_summaries = [
            line
            for line in output.splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ")
        ]
        inventory_packets = [
            line for line in client_output.splitlines() if line.startswith(INVENTORY_SYNC_RECEIVED)
        ]
        expected_receipt = (
            "inventory_callback_receipt=v1:rsfabric_m3_inventory_probe:player_block_break_after:"
            "player_inventory:0:minecraft:air:0:minecraft:diamond:1"
        )
        if expected_receipt not in accepted_snapshots[0]:
            raise RuntimeError("Rust world snapshot did not preserve the exact inventory callback receipt")
        if len(inventory_callback_receipts) != 1 or inventory_summaries != [
            "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false"
        ]:
            raise RuntimeError("the separately loaded Fabric inventory callback did not commit exactly once")
        callback = re.search(
            r"world_id=([^ ]+) epoch=([^ ]+) operation_sequence=(\d+) "
            r"idempotency_key=([^ ]+) generation=(\d+) uuid=([^ ]+) "
            r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            r"domain=player_inventory slot=0 before=minecraft:air:0 after=minecraft:diamond:1 "
            r"inventory_packet_id=(\d+) item_id=(\d+) callback_mod=rsfabric_m3_inventory_probe "
            r"server_thread=true exact_player=true exact_world=true other_slots_unchanged=true",
            inventory_callback_receipts[0],
        )
        inventory_packet = re.fullmatch(
            r"INVENTORY_SYNC_RECEIVED packet_id=(\d+) window_id=0 revision=\d+ slot_count=46 "
            r"slot=36 item_id=(\d+) count=1 observations=\d+",
            inventory_packets[-1] if inventory_packets else "",
        )
        mod_loaded = [
            line for line in output.splitlines() if line.startswith(INVENTORY_CALLBACK_MOD_LOADED)
        ]
        mod = re.search(
            r"enabled=true callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            r"domain=player_inventory slot=0 item_id=(\d+) inventory_packet_id=(\d+)",
            mod_loaded[0] if len(mod_loaded) == 1 else "",
        )
        if callback is None or inventory_packet is None or mod is None:
            raise RuntimeError("inventory callback, Fabric Mod registration, or actual client packet evidence is malformed")
        callback_matches = (
            callback.group(1) == action_world_id
            and callback.group(1) == committed.group(1)
            and callback.group(2) == committed.group(2)
            and callback.group(3) == committed.group(3)
            and callback.group(4) == committed.group(4)
            and callback.group(5) == snapshot_generation.group(1)
            and callback.group(6) == action_uuid == committed.group(5)
            and callback.group(7) == mod.group(2) == inventory_packet.group(1)
            and callback.group(8) == mod.group(1) == inventory_packet.group(2)
        )
        if not callback_matches:
            raise RuntimeError("Rust permit, independent Mod callback, Rust snapshot, and client inventory packet differ")
        inventory_callback_evidence = {
            "callbackId": "rsfabric_m3_inventory_probe:player_block_break_after",
            "domain": "player_inventory",
            "slot": 0,
            "before": {"item": "minecraft:air", "count": 0},
            "after": {"item": "minecraft:diamond", "count": 1},
            "sameActionIdentity": True,
            "clientObservedPacketId": int(inventory_packet.group(1)),
            "clientObservedItemId": int(inventory_packet.group(2)),
        }

    evidence = {
        "worldId": action_world_id,
        "worldName": action_level,
        "epoch": snapshot.group(2),
        "snapshotIdempotencyKey": snapshot_idempotency_key,
        "playerUuid": action_uuid,
        "sessionGenerations": [int(row.group(1)) for row in session_rows],
        "sessionIdentities": [
            {
                "generation": int(row.group(1)),
                "uuid": row.group(2).lower(),
                "username": row.group(3),
            }
            for row in session_rows
        ],
        "actionGeneration": int(expected_action_session.group(1)),
        "username": expected_action_session.group(3),
        "completedSessions": expected_completed_sessions,
        "position": list(action_position),
        "initialGlassStateId": int(client_action.group(4)),
        "worldReceipt": f"v1:{action_receipt}",
        "clientSawAirAfterBreak": True,
        "acceptedReceiptCount": 1,
    }
    if inventory_callback_evidence is not None:
        evidence["inventoryCallback"] = inventory_callback_evidence
    return evidence


def verify_duplicate_start_fail_closed_action(output, client_output):
    """Bind a real duplicate START to Rust's exact fail-closed rejection before mutation."""
    client_rows = [
        line
        for line in client_output.splitlines()
        if line.startswith("M3_PLAYER_BLOCK_BREAK_DUPLICATE_START_REJECTED ")
    ]
    client = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_DUPLICATE_START_REJECTED "
        r"position=\((-?\d+), (-?\d+), (-?\d+)\) initial_state_id=(\d+) "
        r"first_sequence=(\d+) duplicate_sequence=(\d+) duplicate_ack=false "
        r"target_unchanged=true server_closed=true coalesced_write=true packets=(\d+)",
        client_rows[0] if len(client_rows) == 1 else "",
    )
    opened_rows = _marker_lines(output, "RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED ")
    opened = re.fullmatch(
        r"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=(\d+) "
        r"uuid=([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}) username=M3Installed",
        opened_rows[0] if len(opened_rows) == 1 else "",
    )
    close_rows = _marker_lines(output, "RS_FABRIC_M3_RUST_PLAYER_CLOSE_REQUEST_ACCEPTED ")
    close_request = re.fullmatch(
        r"RS_FABRIC_M3_RUST_PLAYER_CLOSE_REQUEST_ACCEPTED generation=(\d+)",
        close_rows[0] if len(close_rows) == 1 else "",
    )
    failure_rows = [
        line
        for line in output.splitlines()
        if line.startswith("M3 Rust player-action transaction rejected ")
    ]
    failure = re.fullmatch(
        r"M3 Rust player-action transaction rejected generation=(\d+) "
        r"uuid=([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}): "
        r"M3 player-action START arrived before the prior action completed and was read back",
        failure_rows[0] if len(failure_rows) == 1 else "",
    )
    start_intents = [
        line
        for line in output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
    ]
    start_intent = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id=([^ ]+) epoch=([^ ]+) "
        r"operation_sequence=(\d+) idempotency_key=([^ ]+) generation=(\d+) "
        r"uuid=([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}) phase=start position=(-?\d+),(-?\d+),(-?\d+) "
        r"packet_sequence=(\d+)",
        start_intents[0] if len(start_intents) == 1 else "",
    )
    if (
        client is None
        or opened is None
        or close_request is None
        or failure is None
        or start_intent is None
    ):
        raise RuntimeError(
            "duplicate START evidence must bind one client transcript, Rust START permit, "
            "opened player identity, and exact fail-closed tracker error"
        )
    position = tuple(map(int, client.groups()[:3]))
    uuid_value = opened.group(2).lower()
    world_id, world_name = installed_world_identity(output, "duplicate-start failure")
    if (
        len({opened.group(1), close_request.group(1), failure.group(1), start_intent.group(5)}) != 1
        or len({opened.group(2).lower(), failure.group(2).lower(), start_intent.group(6).lower()}) != 1
        or int(client.group(6)) != int(client.group(5)) + 1
        or int(client.group(5)) != int(start_intent.group(10))
        or int(start_intent.group(3)) != 1
        or start_intent.group(1) != world_id
        or tuple(map(int, start_intent.groups()[6:9])) != position
        or int(client.group(4)) <= 0
    ):
        raise RuntimeError("duplicate START, first Rust permit, Java world, and player identities disagree")
    if any(marker in output for marker in PLAYER_ACTION_DURABLE_ACCEPTANCE_MARKERS):
        raise RuntimeError("duplicate START crossed into Java world mutation or a durable receipt")
    if _marker_lines(output, SESSION_COMPLETE):
        raise RuntimeError("rejected duplicate START unexpectedly completed the player session")
    return {
        "worldId": world_id,
        "worldName": world_name,
        "playerUuid": uuid_value,
        "sessionGenerations": [int(opened.group(1))],
        "completedSessions": 0,
        "position": list(position),
        "initialGlassStateId": int(client.group(4)),
        "clientAction": {
            "firstStartSequence": int(client.group(5)),
            "duplicateStartSequence": int(client.group(6)),
            "duplicateStartAcknowledged": False,
            "clientObservedTargetUnchanged": True,
            "clientObservedServerClose": True,
            "framesCoalescedInOneWrite": True,
        },
        "trackerFailure": failure_rows[0],
        "worldMutationReceiptIssued": False,
        "acceptedReceiptCount": 0,
    }


def verify_delayed_save_durable_receipt_promotion(output):
    """Bind the 7 s durable save to the owner's commit and B's held START, with no runtime halt."""
    region_started = _marker_lines(output, "RS_FABRIC_M3_REGION_DURABILITY_DELAY_STARTED ")
    region_completed = _marker_lines(output, "RS_FABRIC_M3_REGION_DURABILITY_DELAY_COMPLETED ")
    participant_started = _marker_lines(output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_STARTED ")
    participant_completed = _marker_lines(output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_COMPLETED ")
    if any(len(rows) != 1 for rows in (region_started, region_completed, participant_started, participant_completed)):
        raise RuntimeError("delayed-save promotion requires exactly one region and one participant durable save")
    if (
        f"delay_ms={M3_REGION_DURABILITY_DELAY_MS} " not in region_started[0]
        or f"delay_ms={M3_PARTICIPANT_DURABILITY_DELAY_MS} " not in participant_started[0]
    ):
        raise RuntimeError("delayed-save promotion did not use the exact configured durability delays")
    elapsed = int(re.search(r"elapsed_ns=(\d+)", region_completed[0]).group(1))
    if elapsed < M3_REGION_DURABILITY_DELAY_MS * 1_000_000:
        raise RuntimeError("delayed region save completed before its configured delay elapsed")

    def offset(marker):
        matches = [index for index, row in enumerate(output.splitlines()) if row.startswith(marker)]
        if len(matches) != 1:
            raise RuntimeError(f"delayed-save promotion needs exactly one marker: {marker.strip()}")
        return matches[0]

    deferred = offset("RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED generation=2 ")
    released = offset("RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED generation=1 reason=durable-world-receipt")
    if not (
        deferred < offset("RS_FABRIC_M3_REGION_DURABILITY_DELAY_STARTED ")
        < offset("RS_FABRIC_M3_REGION_DURABILITY_DELAY_COMPLETED ")
        < released
    ):
        raise RuntimeError("the delayed durable save did not hold B's START until A's exact receipt")
    forbidden = (
        "M3 player-action START expired before a matching completion packet",
        "transaction exceeded its monotonic deadline",
        "M3 Rust player-action receipt registration failed",
        "RS_FABRIC_M3_PLAYER_ACTION_SESSION_REJECTED",
        "RS_FABRIC_M3_ACTION_BACKPRESSURE_REPLAY_EXPIRED",
    )
    observed_forbidden = [marker for marker in forbidden if marker in output]
    if observed_forbidden:
        raise RuntimeError(f"delayed-save promotion recorded an action-window failure: {observed_forbidden}")
    return {
        "regionWriteDelayMs": M3_REGION_DURABILITY_DELAY_MS,
        "participantDurabilityDelayMs": M3_PARTICIPANT_DURABILITY_DELAY_MS,
        "regionDelayElapsedNs": elapsed,
        "startDeferredBeforeDelayedSave": True,
        "receiptBeforePromotion": True,
        "runtimeHalted": False,
    }


def verify_concurrent_action_start_timeout_fail_closed(output, client_output, client_pair_evidence):
    """Bind two unmatched STARTs to bounded queueing and the owner's fail-closed deadline."""
    usernames = ("M3OverlapA", "M3OverlapB")
    clients = client_pair_evidence.get("players") if isinstance(client_pair_evidence, dict) else None
    if not isinstance(clients, dict) or set(clients) != set(usernames):
        raise RuntimeError("concurrent action START evidence must contain exactly both named Protocol 763 clients")
    shared_release = client_pair_evidence.get("sharedRelease")
    ready_barriers = client_pair_evidence.get("readyBarriers")
    if (
        not isinstance(shared_release, dict)
        or shared_release.get("path") != "concurrent-action-start.release"
        or shared_release.get("bytes") != len("release\n")
        or not isinstance(shared_release.get("sha256"), str)
        or re.fullmatch(r"[0-9a-f]{64}", shared_release["sha256"]) is None
        or not isinstance(ready_barriers, dict)
        or set(ready_barriers) != set(usernames)
        or any(
            not isinstance(ready_barriers[username], dict)
            or ready_barriers[username].get("path") != f"{username.lower()}-target.ready"
            or ready_barriers[username].get("bytes") != len("ready\n")
            or not isinstance(ready_barriers[username].get("sha256"), str)
            or re.fullmatch(r"[0-9a-f]{64}", ready_barriers[username]["sha256"]) is None
            for username in usernames
        )
    ):
        raise RuntimeError("concurrent START evidence lacks the exact shared release and both ready barriers")

    expected_client_actions = []
    for username in usernames:
        client = clients[username]
        action = client.get("action") if isinstance(client, dict) else None
        if (
            not isinstance(action, dict)
            or action.get("startSent") is not True
            or action.get("stopSent") is not False
            or action.get("serverClosed") is not True
            or action.get("targetUnchanged") is not True
            or not isinstance(action.get("position"), list)
            or len(action["position"]) != 3
            or not all(type(value) is int for value in action["position"])
            or type(action.get("startSequence")) is not int
            or action["startSequence"] <= 0
            or type(action.get("expectedInitialStateId")) is not int
            or action["expectedInitialStateId"] <= 0
            or not isinstance(action.get("startBarrier"), dict)
            or type(action["startBarrier"].get("keepAliveResponses")) is not int
            or action["startBarrier"]["keepAliveResponses"] < 0
            or type(action["startBarrier"].get("packetsObserved")) is not int
            or action["startBarrier"]["packetsObserved"] < 0
        ):
            raise RuntimeError(f"{username} report does not prove one START and disconnect before STOP")
        expected_client_actions.append(
            (tuple(action["position"]), action["startSequence"], action["expectedInitialStateId"])
        )

    marker_rows = _marker_lines(
        client_output, "M3_PLAYER_BLOCK_BREAK_OVERLAP_FAIL_CLOSED_BEFORE_STOP "
    )
    marker_pattern = re.compile(
        r"M3_PLAYER_BLOCK_BREAK_OVERLAP_FAIL_CLOSED_BEFORE_STOP "
        r"position=\((-?\d+), (-?\d+), (-?\d+)\) start_sequence=(\d+) stop_sent=false "
        r"initial_state_id=(\d+) changed_target_updates=0 server_closed=true packets=(\d+)"
    )
    parsed_client_actions = [marker_pattern.fullmatch(row) for row in marker_rows]
    if len(parsed_client_actions) != 2 or any(row is None for row in parsed_client_actions):
        raise RuntimeError("both Protocol 763 clients must report exactly one unchanged-target pre-STOP close")
    observed_client_actions = sorted(
        (
            tuple(map(int, row.groups()[:3])),
            int(row.group(4)),
            int(row.group(5)),
        )
        for row in parsed_client_actions
    )
    if observed_client_actions != sorted(expected_client_actions):
        raise RuntimeError("Protocol 763 marker rows disagree with the two clients' exact START reports")
    positions = {position for position, _sequence, _state_id in expected_client_actions}
    initial_states = {state_id for _position, _sequence, state_id in expected_client_actions}
    if len(positions) != 1 or len(initial_states) != 1:
        raise RuntimeError("both concurrent STARTs must name the same exact target and initial block state")
    position = next(iter(positions))
    initial_state_id = next(iter(initial_states))
    if (
        client_pair_evidence.get("sharedTarget") != list(position)
        or client_pair_evidence.get("initialStateId") != initial_state_id
    ):
        raise RuntimeError("shared START barrier evidence does not match both clients' target and initial Glass state")

    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    identity_pattern = re.compile(
        rf"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=(\d+) "
        rf"uuid=({uuid_pattern}) username=(M3OverlapA|M3OverlapB)"
    )
    authenticated_rows = _marker_lines(output, RUST_AUTHENTICATED)
    opened_rows = _marker_lines(output, RUST_PLAYER_OPENED)
    bound_rows = _marker_lines(output, RUST_PLAYER_BOUND)
    authenticated_pattern = re.compile(
        rf"RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED generation=(\d+) uuid=({uuid_pattern}) "
        r"username=(M3OverlapA|M3OverlapB) remote=([^ ]+)"
    )
    bound_pattern = re.compile(
        rf"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=(\d+) uuid=({uuid_pattern}) "
        r"username=(M3OverlapA|M3OverlapB) players=(\d+) remote=([^ ]+) handler=([^ ]+)"
    )
    authenticated = [authenticated_pattern.fullmatch(row) for row in authenticated_rows]
    opened = [identity_pattern.fullmatch(row) for row in opened_rows]
    bound = [bound_pattern.fullmatch(row) for row in bound_rows]
    if (
        len(authenticated) != 2
        or len(opened) != 2
        or len(bound) != 2
        or any(row is None for row in (*authenticated, *opened, *bound))
    ):
        raise RuntimeError("runtime must authenticate, open, and Java-bind exactly two concurrent action sessions")

    authenticated_identities = {
        row.group(3): (row.group(1), row.group(2).lower()) for row in authenticated
    }
    opened_identities = {row.group(3): (row.group(1), row.group(2).lower()) for row in opened}
    bound_identities = {row.group(3): (row.group(1), row.group(2).lower()) for row in bound}
    if (
        set(authenticated_identities) != set(usernames)
        or set(opened_identities) != set(usernames)
        or set(bound_identities) != set(usernames)
        or len({generation for generation, _uuid in opened_identities.values()}) != 2
        or len({player_uuid for _generation, player_uuid in opened_identities.values()}) != 2
        or authenticated_identities != opened_identities
        or opened_identities != bound_identities
    ):
        raise RuntimeError("Rust authentication, opened sessions, and Java bindings disagree on player identities")
    aligned_view_rows = _marker_lines(output, "RS_FABRIC_M3_CONCURRENT_ACTION_PLAYER_VIEW_ALIGNED ")
    aligned_view_pattern = re.compile(
        rf"RS_FABRIC_M3_CONCURRENT_ACTION_PLAYER_VIEW_ALIGNED first_uuid=({uuid_pattern}) "
        rf"second_uuid=({uuid_pattern}) position=(-?\d+\.\d+),(-?\d+\.\d+),(-?\d+\.\d+) "
        rf"yaw=(-?\d+\.\d+) pitch=(-?\d+\.\d+) exact_target=(?:BlockPos|class_2338)"
        r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}"
    )
    aligned_view = aligned_view_pattern.fullmatch(
        aligned_view_rows[0] if len(aligned_view_rows) == 1 else ""
    )
    exact_player_uuids = {uuid for _generation, uuid in opened_identities.values()}
    if (
        aligned_view is None
        or {aligned_view.group(1).lower(), aligned_view.group(2).lower()} != exact_player_uuids
        or aligned_view.group(1).lower() == aligned_view.group(2).lower()
        or tuple(map(int, aligned_view.groups()[7:10])) != position
    ):
        raise RuntimeError(
            "Java did not align the distinct second player's view to the first player's exact shared Glass target"
        )
    bound_counts = {row.group(3): int(row.group(4)) for row in bound}
    if set(bound_counts.values()) != {1, 2}:
        raise RuntimeError("the second Java binding did not observe both simultaneously connected players")

    intent_rows = _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
    intent_pattern = re.compile(
        rf"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id=([^ ]+) epoch=([^ ]+) "
        rf"operation_sequence=(\d+) idempotency_key=({uuid_pattern}) generation=(\d+) "
        rf"uuid=({uuid_pattern}) phase=start position=(-?\d+),(-?\d+),(-?\d+) packet_sequence=(\d+)"
    )
    intent = intent_pattern.fullmatch(intent_rows[0] if len(intent_rows) == 1 else "")
    deferred_rows = _marker_lines(output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_DEFERRED ")
    deferred_pattern = re.compile(
        r"RS_FABRIC_M3_ACTION_BACKPRESSURE_DEFERRED generation=(\d+) owner=(\d+) frame_bytes=(\d+)"
    )
    deferred = deferred_pattern.fullmatch(deferred_rows[0] if len(deferred_rows) == 1 else "")
    deferred_start_rows = _marker_lines(
        output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED "
    )
    deferred_start_pattern = re.compile(
        r"RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED generation=(\d+) owner=(\d+) "
        r"packet_sequence=(\d+) frame_bytes=(\d+)"
    )
    deferred_start = deferred_start_pattern.fullmatch(
        deferred_start_rows[0] if len(deferred_start_rows) == 1 else ""
    )
    # The owner's unmatched START expires as a per-session rejection. The runtime keeps running,
    # the owner's uncommitted action is released, and the queued START is promoted. Its own START
    # then exceeds this profile's configured one-operation bound and fails closed on that bound.
    rejection_rows = _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_SESSION_REJECTED ")
    rejection_pattern = re.compile(
        r"RS_FABRIC_M3_PLAYER_ACTION_SESSION_REJECTED generation=(\d+) "
        r"reason=unmatched-start-expired runtime=running"
    )
    rejection = [rejection_pattern.fullmatch(row) for row in rejection_rows]
    owner_release_rows = _marker_lines(output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED ")
    failure_rows = [
        line
        for line in output.splitlines()
        if "M3 player-action exceeded its configured operation limit" in line
    ]
    close_rows = _marker_lines(output, "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED ")
    close_generations = [
        re.match(r"RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation=(\d+)", row)
        for row in close_rows
    ]
    if (
        intent is None
        or deferred is None
        or deferred_start is None
        or len(rejection_rows) != 1
        or rejection[0] is None
        or len(owner_release_rows) != 1
        or len(failure_rows) != 1
        or not close_generations
        or any(row is None for row in close_generations)
    ):
        raise RuntimeError(
            "overlapping unmatched STARTs must emit one owner intent, defer the other generation, reject only the owner's expired START while the runtime keeps running, and fail closed on the configured operation bound"
        )
    rejected_generation = int(rejection[0].group(1))

    owner_generation = int(intent.group(5))
    deferred_generation = int(deferred.group(1))
    deferred_owner_generation = int(deferred.group(2))
    deferred_start_generation = int(deferred_start.group(1))
    deferred_start_owner_generation = int(deferred_start.group(2))
    owner_usernames = [
        username for username, identity in opened_identities.items() if int(identity[0]) == owner_generation
    ]
    deferred_usernames = [
        username for username, identity in opened_identities.items() if int(identity[0]) == deferred_generation
    ]
    world_id, world_name = installed_world_identity(output, "concurrent action START timeout")
    if (
        len(owner_usernames) != 1
        or len(deferred_usernames) != 1
        or owner_usernames[0] == deferred_usernames[0]
        or deferred_generation == owner_generation
        or deferred_owner_generation != owner_generation
        or int(deferred.group(3)) <= 0
        or deferred_start_generation != deferred_generation
        or deferred_start_owner_generation != owner_generation
        or int(deferred_start.group(4)) <= 0
        or rejected_generation != owner_generation
        or {int(row.group(1)) for row in close_generations} != {owner_generation}
        or int(intent.group(3)) != 1
        or intent.group(1) != world_id
        or tuple(map(int, intent.groups()[6:9])) != position
        or int(intent.group(10)) != clients[owner_usernames[0]]["action"]["startSequence"]
        or int(deferred_start.group(3))
        != clients[deferred_usernames[0]]["action"]["startSequence"]
        or int(deferred_generation) != int(opened_identities[deferred_usernames[0]][0])
    ):
        raise RuntimeError("owner and queued START identities do not map to the two exact client sessions")
    intent_offset = output.index(intent_rows[0])
    deferred_offset = output.index(deferred_rows[0])
    deferred_start_offset = output.index(deferred_start_rows[0])
    failure_offset = output.index(failure_rows[0])
    rejection_offset = output.index(rejection_rows[0])
    release_offset = output.index(owner_release_rows[0])
    if (
        max(output.index(row) for row in bound_rows) >= intent_offset
        or intent_offset >= deferred_start_offset
        or deferred_offset >= deferred_start_offset
        or deferred_start_offset >= rejection_offset
        or rejection_offset >= release_offset
        or release_offset >= failure_offset
    ):
        raise RuntimeError(
            "Java binds, owner START, deferred START, owner rejection, owner release, and the configured operation-bound failure are out of order"
        )

    forbidden_markers = (
        *PLAYER_ACTION_DURABLE_ACCEPTANCE_MARKERS,
        SESSION_COMPLETE,
        PROFILE_COMPLETE,
        "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED",
        "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY ",
        "RS_FABRIC_M3_WORLD_OWNER_FINAL ",
    )
    if any(marker in output for marker in forbidden_markers):
        raise RuntimeError("unmatched START timeout crossed an action acceptance, world mutation, or graceful completion")

    sessions = [
        {
            "generation": int(opened_identities[username][0]),
            "uuid": opened_identities[username][1],
            "username": username,
            "javaPlayerCountAtBind": bound_counts[username],
        }
        for username in usernames
    ]
    return {
        "mode": "concurrent-unmatched-start-timeout-fail-closed",
        "worldId": world_id,
        "worldName": world_name,
        "playerUuid": opened_identities[owner_usernames[0]][1],
        "username": owner_usernames[0],
        "sessionGenerations": [session["generation"] for session in sessions],
        "completedSessions": 0,
        "sessionIdentities": sessions,
        "position": list(position),
        "initialGlassStateId": initial_state_id,
        "clientActions": [
            {
                "username": username,
                "startSequence": clients[username]["action"]["startSequence"],
                "stopSent": False,
                "targetUnchanged": True,
                "serverClosed": True,
            }
            for username in usernames
        ],
        "ownerStart": {
            "generation": int(intent.group(5)),
            "uuid": intent.group(6).lower(),
            "username": owner_usernames[0],
            "operationSequence": int(intent.group(3)),
            "packetSequence": int(intent.group(10)),
        },
        "deferredStart": {
            "generation": deferred_generation,
            "uuid": opened_identities[deferred_usernames[0]][1],
            "username": deferred_usernames[0],
            "packetSequence": clients[deferred_usernames[0]]["action"]["startSequence"],
            "frameBytes": int(deferred_start.group(4)),
        },
        "deadlineFailure": failure_rows[0],
        "worldMutationReceiptIssued": False,
        "acceptedReceiptCount": 0,
        "clientPair": client_pair_evidence,
    }


def verify_late_callback_write_fence_action(output, client_output, client_report_data):
    """Require an admitted Rust break to deny a Mod write registered inside tryBreakBlock."""
    client_rows = _marker_lines(client_output, "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT ")
    client_match = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT position=\((-?\d+), (-?\d+), (-?\d+)\) "
        r"glass_update=(?:True|False) initial_state_id=(\d+) unpaired_abort_sent=True "
        r"start_sent=True stop_sent=True start_ack=(?:True|False) stop_ack=(?:True|False) packets=(\d+)",
        client_rows[0] if len(client_rows) == 1 else "",
    )
    registered_rows = _marker_lines(output, "RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_REGISTERED ")
    registered = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_REGISTERED action=(-?\d+),(-?\d+),(-?\d+) "
        r"target=(-?\d+),(-?\d+),(-?\d+) target_tracked_cell=false "
        r"pending_rust_mutation=true registered_at_try_break_head=true",
        registered_rows[0] if len(registered_rows) == 1 else "",
    )
    intent_rows = _marker_lines(output, PLAYER_ACTION_DURABLE_INTENT)
    intent_pattern = re.compile(
        r"RS_FABRIC_M3_PLAYER_ACTION_DURABLE_INTENT_PERSISTED sequence=(\d+) revision=(\d+) "
        r"operation_sequence=(\d+) action_idempotency_key=([0-9a-fA-F-]{36}) "
        r"tick_idempotency_key=([0-9a-fA-F-]{36}) dimension=minecraft:overworld "
        r"position=(-?\d+),(-?\d+),(-?\d+) before=minecraft:glass before_state_id=519 "
        r"after=minecraft:air after_state_id=0 revision_authority=rust participant_readback=true "
        r"file_force=true directory_force=true chunk_save_held_until_ack=true "
        r"before_vanilla_write=true digest=([0-9a-f]{64})"
    )
    intent = intent_pattern.fullmatch(intent_rows[0] if len(intent_rows) == 1 else "")
    write_rows = _marker_lines(output, "RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_WRITE_RESULT ")
    write = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_WRITE_RESULT action=(-?\d+),(-?\d+),(-?\d+) "
        r"target=(-?\d+),(-?\d+),(-?\d+) pending_rust_mutation=true setter_result=false "
        r"after=minecraft:air after_state_id=0",
        write_rows[0] if len(write_rows) == 1 else "",
    )
    denied_rows = _marker_lines(output, "RS_FABRIC_M3_PENDING_RUST_WORLD_CELL_WRITE_DENIED ")
    denied = re.fullmatch(
        r"RS_FABRIC_M3_PENDING_RUST_WORLD_CELL_WRITE_DENIED operation_sequence=(\d+) "
        r"position=(-?\d+),(-?\d+),(-?\d+) current=minecraft:air requested=minecraft:gold_block "
        r"pending_rust_mutation=true tracked_cell=false player_break_scope=true "
        r"reason=world-write-would-race-rust-commit",
        denied_rows[0] if len(denied_rows) == 1 else "",
    )
    interest_rows = _marker_lines(output, "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED ")
    interest = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED event=AFTER "
        r"pending_player_action_start=false pending_rust_mutation=true player_break_scope=true",
        interest_rows[0] if len(interest_rows) == 1 else "",
    )
    mod_rows = _marker_lines(output, "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_PROBE_MOD_LOADED ")
    mod = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_PROBE_MOD_LOADED enabled=false "
        r"delayed_registration=true late_registration_write_probe=true",
        mod_rows[0] if len(mod_rows) == 1 else "",
    )
    authorization_pattern = re.compile(
        r"RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=([^ ]+) epoch=([^ ]+) "
        r"operation_sequence=(\d+) idempotency_key=([0-9a-fA-F-]{36}) generation=(\d+) "
        r"uuid=([0-9a-fA-F-]{36}) phase=(start|stop) packet_sequence=(\d+) "
        r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"expected=minecraft:glass vanilla_handler=true"
    )
    authorizations = [
        authorization_pattern.fullmatch(line)
        for line in _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ")
    ]
    action_position = tuple(map(int, client_match.groups()[:3])) if client_match is not None else None
    registered_action = tuple(map(int, registered.groups()[:3])) if registered is not None else None
    registered_target = tuple(map(int, registered.groups()[3:6])) if registered is not None else None
    written_action = tuple(map(int, write.groups()[:3])) if write is not None else None
    written_target = tuple(map(int, write.groups()[3:6])) if write is not None else None
    denied_target = tuple(map(int, denied.groups()[1:4])) if denied is not None else None
    order_rows = (
        "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ",
        PLAYER_ACTION_DURABLE_INTENT,
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED ",
        "RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_REGISTERED ",
        "RS_FABRIC_M3_PENDING_RUST_WORLD_CELL_WRITE_DENIED ",
        "RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_WRITE_RESULT ",
    )
    first_indexes = [output.find(marker) for marker in order_rows]
    authorization_indexes = [
        output.find(line) for line in _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ")
    ]
    intent_index = output.find(intent_rows[0]) if len(intent_rows) == 1 else -1
    interest_index = output.find(interest_rows[0]) if len(interest_rows) == 1 else -1
    report_status = client_report_data.get("status") if isinstance(client_report_data, dict) else None
    report_login = client_report_data.get("login") if isinstance(client_report_data, dict) else None
    report_action = report_login.get("playerAction") if isinstance(report_login, dict) else None
    report_initial_updates = (
        report_action.get("initialBlockUpdates") if isinstance(report_action, dict) else None
    )
    if (
        client_match is None
        or int(client_match.group(4)) != 519
        or registered is None
        or write is None
        or denied is None
        or interest is None
        or mod is None
        or len(authorizations) != 2
        or any(item is None for item in authorizations)
        or intent is None
        or int(intent.group(3)) != 1
        or intent.group(4).lower() != authorizations[0].group(4).lower()
        or tuple(map(int, intent.groups()[5:8])) != action_position
        or any(index < 0 for index in first_indexes)
        or first_indexes != sorted(first_indexes)
        or len(authorization_indexes) != 2
        or any(index < 0 for index in authorization_indexes)
        or intent_index <= max(authorization_indexes, default=-1)
        or interest_index <= intent_index
        or registered_action != action_position
        or written_action != action_position
        or written_target != registered_target
        or denied_target != registered_target
        or registered_target is None
        or action_position is None
        or sum(abs(a - b) for a, b in zip(action_position, registered_target)) < 2
        or int(denied.group(1)) != 1
        or [item.group(7) for item in authorizations] != ["start", "stop"]
        or any(tuple(map(int, item.groups()[8:11])) != action_position for item in authorizations)
        or len({item.group(1) for item in authorizations}) != 1
        or len({item.group(2) for item in authorizations}) != 1
        or len({item.group(4) for item in authorizations}) != 1
        or len({item.group(5) for item in authorizations}) != 1
        or len({item.group(6).lower() for item in authorizations}) != 1
        or len({int(item.group(3)) for item in authorizations}) != 1
        or int(authorizations[0].group(3)) != 1
        or any(marker in output for marker in PLAYER_ACTION_DURABLE_RECEIPT_MARKERS)
        or any(marker in output for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED"))
        or not isinstance(report_status, dict)
        or not isinstance(report_status.get("version"), dict)
        or report_status["version"].get("protocol") != 763
        or not isinstance(report_login, dict)
        or report_login.get("loginSuccessPackets") != 1
        or report_login.get("gameJoinPackets") != 1
        or not isinstance(report_action, dict)
        or report_action.get("position") != list(action_position or ())
        or report_action.get("abruptDisconnect") is not True
        or report_action.get("expectedInitialStateId") != 519
        or report_action.get("glassUpdateObserved") is not True
        or not isinstance(report_initial_updates, list)
        or not any(
            isinstance(update, dict)
            and update.get("stateId") == 519
            and update.get("position") == list(action_position or ())
            for update in report_initial_updates
        )
    ):
        raise RuntimeError(
            "late callback registration did not prove a scoped untracked-cell denial and unchanged Glass client state"
        )

    world_id, world_name = installed_world_identity(output, "late callback write-fence action")
    opened_rows = _marker_lines(output, "RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED ")
    opened = re.fullmatch(
        r"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=(\d+) "
        r"uuid=([0-9a-fA-F-]{36}) username=M3Installed",
        opened_rows[0] if len(opened_rows) == 1 else "",
    )
    if opened is None or opened.group(2).lower() != authorizations[0].group(6).lower():
        raise RuntimeError("late callback denial did not bind to the exact opened Rust player identity")
    return {
        "worldId": world_id,
        "worldName": world_name,
        "epoch": authorizations[0].group(2),
        "playerUuid": opened.group(2).lower(),
        "sessionGenerations": [int(opened.group(1))],
        "completedSessions": 0,
        "position": list(action_position),
        "initialGlassStateId": 519,
        "durableIntentPersisted": True,
        "callbackWriteTarget": list(registered_target),
        "callbackWriteTargetWasUntracked": True,
        "callbackSetterRejectedWithoutMutation": True,
        "playerBreakScopeDeniedWrite": True,
        "worldMutationReceiptIssued": False,
        "acceptedReceiptCount": 0,
        "afterStateId": 519,
    }


def verify_java_fallback_player_action_identity(output, client_output, *, expected_completed_sessions=1):
    """Correlate two same-cell breaks, with Java changing Glass to Gold between them."""
    snapshots = _marker_lines(output, PLAYER_ACTION_WORLD_SNAPSHOT)
    completed_sessions = _marker_lines(output, SESSION_COMPLETE)
    commits = _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
    clients = _marker_lines(client_output, "M3_PLAYER_BLOCK_BREAK_OK ")
    sequence_markers = _marker_lines(client_output, "M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_OK ")
    baseline_markers = _marker_lines(client_output, "M3_PLAYER_BLOCK_FALLBACK_BASELINE_OBSERVED ")
    target_discovery_rows = _marker_lines(
        client_output,
        "M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE ",
    )
    if (
        len(snapshots) != 2
        or len(completed_sessions) != expected_completed_sessions
        or len(commits) != 2
        or len(clients) != 2
        or len(sequence_markers) != 1
        or len(baseline_markers) != 1
    ):
        raise RuntimeError(
            "Java fallback action requires two same-cell client actions, Java commits, Rust receipts, "
            "and one observed Java-owned replacement"
        )

    snapshot_pattern = re.compile(
        re.escape(PLAYER_ACTION_WORLD_SNAPSHOT)
        + r"world_id=([^ ]+) epoch=([^ ]+) idempotency_key=([^ ]+) sequence=(\d+) "
        r"generation=(\d+) player_uuid=([^ ]+) dimension=minecraft:overworld "
        r"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:air state_id=0 "
        r"action_receipt=v([13]):([^ ]+) inventory_callback_receipt=none"
    )
    commit_pattern = re.compile(
        r"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
        r"world_id=([^ ]+) epoch=([^ ]+) operation_sequence=(\d+) "
        r"idempotency_key=([^ ]+) generation=(\d+) uuid=([^ ]+) "
        r"dimension=minecraft:overworld position=(?:BlockPos|class_2338)"
        r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"expected=minecraft:(glass|gold_block) result=minecraft:air state_id=0 "
        r"vanilla_handler=true server_thread=true durable=false"
    )
    client_pattern = re.compile(
        r"M3_PLAYER_BLOCK_BREAK_OK position=\((-?\d+), (-?\d+), (-?\d+)\) "
        r"(?:glass_update|baseline_update)=True initial_state_id=(\d+) "
        r"unpaired_abort_sent=True acknowledged_abort_handoff=False "
        r"start_ack=True stop_ack=True "
        r"sequence_start=(\d+) sequence_end=(\d+) ack_sequences=(\d+),(\d+) "
        r"air_update=(True|False) final_state_id=(\d+) packets=\d+"
    )
    parsed_snapshots = [snapshot_pattern.fullmatch(line) for line in snapshots]
    parsed_commits = [commit_pattern.fullmatch(line) for line in commits]
    parsed_clients = [client_pattern.fullmatch(line) for line in clients]
    if any(row is None for row in (*parsed_snapshots, *parsed_commits, *parsed_clients)):
        raise RuntimeError("Java fallback action contains a malformed snapshot, commit, or client record")

    world_id, world_name = installed_world_identity(output, "Java fallback action")
    session_rows = [
        re.fullmatch(
            r"RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation=(\d+) uuid=([^ ]+) "
            r"username=([^ ]+) rust_packets_to_java=\d+ java_packets_to_rust=\d+ "
            r"java_outbound_bytes=\d+ rust_disconnect=true java_close=true",
            line,
        )
        for line in completed_sessions
    ]
    if any(row is None for row in session_rows) or len({row.group(2) for row in session_rows}) != 1:
        raise RuntimeError("Java fallback action did not complete one exact Protocol 763 player session")
    session = session_rows[0]
    if (
        int(session.group(1)) != 1
        or session.group(3) != "M3Installed"
        or expected_completed_sessions != 1
    ):
        raise RuntimeError("Java fallback action crossed an unexpected player-session boundary")

    position_rows = []
    receipt_rows = []
    operation_sequences = []
    snapshot_keys = []
    action_keys = []
    for index, (snapshot, commit, client) in enumerate(
        zip(parsed_snapshots, parsed_commits, parsed_clients), start=1
    ):
        expected_before_block = "minecraft:glass" if index == 1 else "minecraft:gold_block"
        expected_version = "1" if index == 1 else "3"
        receipt = re.fullmatch(
            r"(\d+):([^:]+):(\d+):(\d+):([^:]+:[^:]+):(\d+)", snapshot.group(11)
        )
        if receipt is None:
            raise RuntimeError(f"Java fallback action {index} has a malformed Rust action receipt")
        try:
            snapshot_key = str(uuid.UUID(snapshot.group(3)))
            receipt_key = str(uuid.UUID(receipt.group(2)))
            commit_key = str(uuid.UUID(commit.group(4)))
        except ValueError as error:
            raise RuntimeError(f"Java fallback action {index} has a malformed idempotency key") from error
        position = tuple(map(int, snapshot.groups()[6:9]))
        commit_position = tuple(map(int, commit.groups()[6:9]))
        client_position = tuple(map(int, client.groups()[0:3]))
        identity_matches = (
            snapshot.group(1) == commit.group(1) == world_id
            and snapshot.group(2) == commit.group(2)
            and snapshot.group(5) == commit.group(5) == session.group(1)
            and snapshot.group(6) == commit.group(6) == session.group(2)
            and int(commit.group(3)) == index
            and snapshot.group(10) == expected_version
            and receipt.group(1) == str(index)
            and receipt.group(2) == commit.group(4)
            and receipt_key == commit_key
            and receipt.group(3) == client.group(7)
            and receipt.group(4) == client.group(8)
            and receipt.group(5) == expected_before_block
            and commit.group(10) == "glass"
            and int(receipt.group(6)) == int(client.group(4))
            and int(client.group(5)) == (index - 1) * 3 + 1
            and int(client.group(6)) == index * 3
            and int(client.group(7)) == int(client.group(5)) + 1
            and int(client.group(8)) == int(client.group(6))
            and commit_position == client_position == position
        )
        if not identity_matches:
            raise RuntimeError(
                f"Java fallback action {index} Rust receipt, Java commit, player, and client action diverged"
            )
        position_rows.append(position)
        receipt_rows.append(f"v{snapshot.group(10)}:{snapshot.group(11)}")
        operation_sequences.append(int(commit.group(3)))
        snapshot_keys.append(snapshot_key)
        action_keys.append(receipt_key)

    baseline = re.fullmatch(
        r"M3_PLAYER_BLOCK_FALLBACK_BASELINE_OBSERVED position=\((-?\d+), (-?\d+), (-?\d+)\) "
        r"previous_state_id=(\d+) state_id=(\d+) packets=(\d+)",
        baseline_markers[0],
    )
    sequence = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_OK actions=2 "
        r"position=\((-?\d+), (-?\d+), (-?\d+)\) "
        r"initial_state_ids=(\d+),(\d+) final_state_ids=(\d+),0 "
        r"same_connection=true sequence_ranges=1-3,4-6 state_transition_observed=true",
        sequence_markers[0],
    )
    target_discovery = re.fullmatch(
        r"M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE "
        + r"position=\((-?\d+), (-?\d+), (-?\d+)\) state_id=(\d+) "
        + r"ray_entry_distance=(\d+(?:\.\d+)?) candidate_update_count=(\d+)",
        target_discovery_rows[0] if len(target_discovery_rows) == 1 else "",
    )
    if (
        position_rows[0] != position_rows[1]
        or operation_sequences != [1, 2]
        or len(set(snapshot_keys)) != 2
        or len(set(action_keys)) != 2
        or parsed_snapshots[0].group(2) != parsed_snapshots[1].group(2)
        or baseline is None
        or sequence is None
        or target_discovery is None
        or tuple(map(int, baseline.groups()[:3])) != position_rows[0]
        or int(baseline.group(4)) != int(parsed_clients[0].group(4))
        or int(baseline.group(5)) != int(parsed_clients[1].group(4))
        or tuple(map(int, sequence.groups()[:3])) != position_rows[0]
        or tuple(map(int, target_discovery.groups()[:3])) != position_rows[0]
        or int(target_discovery.group(4)) != int(parsed_clients[0].group(4))
        or int(parsed_clients[0].group(10)) not in (0, int(parsed_clients[1].group(4)))
        or (parsed_clients[0].group(9) == "True") != (int(parsed_clients[0].group(10)) == 0)
        or parsed_clients[1].group(9) != "True"
        or int(parsed_clients[1].group(10)) != 0
        or float(target_discovery.group(5)) > 4.5
        or int(target_discovery.group(6)) <= 0
        or client_output.index(target_discovery_rows[0])
        > client_output.index(clients[0])
        or int(sequence.group(4)) != int(parsed_clients[0].group(4))
        or int(sequence.group(5)) != int(parsed_clients[1].group(4))
        or int(sequence.group(6)) != int(parsed_clients[0].group(10))
        or [int(row.group(4)) for row in parsed_clients] != [519, int(parsed_clients[1].group(4))]
        or int(parsed_clients[1].group(4)) <= 0
        or int(parsed_clients[1].group(4)) == int(parsed_clients[0].group(4))
    ):
        raise RuntimeError("same-cell fallback action sequence did not bind the observed replacement state")

    accepted_receipts = _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED ")
    summaries = _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ")
    if accepted_receipts != [
        "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count=2 required=2"
    ] or summaries != [
        "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=2 stop_packets=2 "
        "world_change=true action_transaction_committed=true"
    ]:
        raise RuntimeError("Rust did not accept exactly the two fallback sequence receipts")
    return {
        "worldId": world_id,
        "worldName": world_name,
        "epoch": parsed_snapshots[0].group(2),
        "playerUuid": session.group(2),
        "sessionGenerations": [1],
        "completedSessions": 1,
        "position": list(position_rows[0]),
        "positions": [list(position) for position in position_rows],
        "serverBlockUpdateTargetDiscovery": {
            "position": list(position_rows[0]),
            "stateId": int(target_discovery.group(4)),
            "rayEntryDistance": float(target_discovery.group(5)),
            "candidateUpdateCount": int(target_discovery.group(6)),
            "beforeFirstPlayerAction": True,
        },
        "snapshotIdempotencyKeys": snapshot_keys,
        "actionIdempotencyKeys": action_keys,
        "worldReceipts": receipt_rows,
        "initialGlassStateId": int(parsed_clients[0].group(4)),
        "fallbackBaselineBlock": "minecraft:gold_block",
        "fallbackBaselineStateId": int(parsed_clients[1].group(4)),
        "afterBlock": "minecraft:air",
        "afterStateId": 0,
        "clientSawAirAfterBreak": True,
        "acceptedReceiptCount": 2,
        "sameConnectionSequentialActions": True,
        "sameCellJavaFallback": True,
    }


def verify_duplicate_start_client_report(report_data, action_evidence):
    """Require the retained Protocol 763 JSON report to match the rejected START transcript."""
    status = report_data.get("status")
    login = report_data.get("login")
    client_action = login.get("playerAction") if isinstance(login, dict) else None
    if (
        not isinstance(status, dict)
        or not isinstance(status.get("version"), dict)
        or status["version"].get("protocol") != 763
        or not isinstance(login, dict)
        or login.get("loginSuccessPackets") != 1
        or login.get("gameJoinPackets") != 1
        or not isinstance(client_action, dict)
        or client_action.get("duplicateStartRejected") is not True
        or client_action.get("serverClosed") is not True
        or client_action.get("targetUnchanged") is not True
        or client_action.get("position") != action_evidence["position"]
        or client_action.get("firstStartSequence")
        != action_evidence["clientAction"]["firstStartSequence"]
        or client_action.get("duplicateStartSequence")
        != action_evidence["clientAction"]["duplicateStartSequence"]
    ):
        raise RuntimeError("duplicate-start JSON report lacks the exact Protocol 763 fail-closed action")
    acknowledgements = client_action.get("acknowledgedSequences")
    updates = client_action.get("targetUpdates")
    expected_initial_state = action_evidence["initialGlassStateId"]
    if (
        not isinstance(acknowledgements, list)
        or any(not isinstance(sequence, int) or isinstance(sequence, bool) for sequence in acknowledgements)
        or action_evidence["clientAction"]["duplicateStartSequence"] in acknowledgements
        or not isinstance(updates, list)
        or any(
            not isinstance(update, dict) or update.get("stateId") != expected_initial_state
            for update in updates
        )
    ):
        raise RuntimeError("duplicate-start JSON report contains a duplicate ACK or changed target update")
    return {
        "protocol": 763,
        "loginSuccessPackets": 1,
        "gameJoinPackets": 1,
        "acknowledgedSequences": acknowledgements,
        "targetUpdates": updates,
    }


def verify_fail_closed_no_mutation_reload(
    output,
    *,
    saved_glass_readback,
    same_world,
    same_player_identity,
    expected_recovery_only_profile=False,
    callback_target_position=None,
    callback_target_chunk_state=None,
):
    """Reject mutation, receipt, or stale checkpoint evidence after a failed action."""
    forbidden = (*PLAYER_ACTION_DURABLE_ACCEPTANCE_MARKERS, WORLD_AUTHORITY_CHECKPOINT_RESTORED)
    if any(marker in output for marker in forbidden):
        raise RuntimeError("fail-closed action reload replayed a world mutation, receipt, or stale checkpoint")
    if not saved_glass_readback or not same_world or not same_player_identity:
        raise RuntimeError("fail-closed action reload did not verify saved Glass for the same world and player")
    recovery_marker = (
        "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY "
        "java_policy_enabled=false recovery_only=true"
    )
    if output.count(recovery_marker) != int(expected_recovery_only_profile):
        raise RuntimeError("fail-closed recovery mode does not match the selected readback profile")
    if (callback_target_position is None) != (callback_target_chunk_state is None):
        raise RuntimeError("fail-closed callback recovery omitted its paired exact chunk-data target")
    if callback_target_position is not None and (
        not isinstance(callback_target_chunk_state, dict)
        or callback_target_chunk_state.get("position") != list(callback_target_position)
        or callback_target_chunk_state.get("stateId") != 0
    ):
        raise RuntimeError("fail-closed callback recovery did not preserve Air at its exact target in Chunk Data")
    evidence = {
        "mode": "fail-closed-no-mutation-recovery",
        "recoveryOnlyProfileEnabled": expected_recovery_only_profile,
        "staleWorldCheckpointPresent": False,
        "savedGlassReadback": True,
        "sameWorld": True,
        "samePlayerIdentity": True,
    }
    if callback_target_position is not None:
        evidence["unchangedCallbackTargetChunkDataReadback"] = callback_target_chunk_state
    return evidence


def saved_glass_readback_matches(
    runtime_output,
    state_id,
    *,
    concurrent_action_start_timeout=False,
    late_callback_write_fence=False,
):
    """Require the exact Glass readback fields expected from this reload profile."""
    view_match = not (concurrent_action_start_timeout or late_callback_write_fence)
    expected = (
        f"block=minecraft:glass state_id={state_id} loaded=true write=false "
        f"view_match={'true' if view_match else 'false'} exact_player=true"
    )
    return any(
        line.startswith(PLAYER_ACTION_PERSISTENCE_RELOADED) and expected in line
        for line in runtime_output.splitlines()
    )




def verify_player_break_callback_fallback_recovery(
    runtime_output,
    action_evidence,
    chunk_states,
    *,
    same_world,
    same_player_identity,
):
    """Require Java ownership and all callback writes to survive same-world reload."""
    if not isinstance(chunk_states, list) or len(chunk_states) != 3:
        raise RuntimeError("callback fallback recovery requires all three Protocol 763 chunk readbacks")
    writes = action_evidence.get("callbackWorldWrites")
    if not isinstance(writes, dict):
        raise RuntimeError("callback fallback recovery lost its exact callback write positions")
    first, second = (tuple(position) for position in action_evidence["positions"])
    tracked = writes.get("previouslyRustOwnedCell")
    java_owned = writes.get("javaOwnedCell")
    if not isinstance(tracked, dict) or not isinstance(java_owned, dict):
        raise RuntimeError("callback fallback recovery lacks its two Java write receipts")
    java_position = tuple(java_owned.get("position", ()))
    by_position = {
        tuple(item.get("position", ())): item
        for item in chunk_states
        if isinstance(item, dict)
    }
    if len(by_position) != 3:
        raise RuntimeError("callback fallback chunk report repeated or omitted a target position")
    expected = {
        first: tracked.get("stateId"),
        second: 0,
        java_position: java_owned.get("stateId"),
    }
    if any(by_position.get(position, {}).get("stateId") != state_id for position, state_id in expected.items()):
        raise RuntimeError("same-world chunk data did not retain the Rust-owned and Java-owned callback writes")

    fallback_action_evidence = {**action_evidence, "position": list(second)}
    java_owner_recovery = verify_offline_durable_java_fallback_recovery(
        runtime_output,
        fallback_action_evidence,
        by_position[second],
    )
    if not same_world or not same_player_identity:
        raise RuntimeError("Java callback writes were not read from the original world and player session")
    return {
        **java_owner_recovery,
        "mode": "player-break-callback-java-owner-recovery",
        "sameWorld": True,
        "samePlayerIdentity": True,
        "participantOwner": "java",
        "rustCheckpointEmpty": True,
        "rustCellsRestored": False,
        "serverReadFallbackTargetWithoutWrite": True,
        "protocol763ChunkDataReadback": [by_position[position] for position in (first, second, java_position)],
        "callbackWritesSurvivedReload": True,
    }


def verify_sequential_player_action_identity(
    output,
    client_output,
    *,
    expected_completed_sessions=1,
    callback_fallback_second_action=False,
    dimension="minecraft:overworld",
):
    """Bind two real sequential client actions to two Java commits and two Rust receipts."""
    accepted_snapshots = [
        line for line in output.splitlines() if line.startswith(PLAYER_ACTION_WORLD_SNAPSHOT)
    ]
    completed_sessions = [line for line in output.splitlines() if line.startswith(SESSION_COMPLETE)]
    committed_actions = [
        line
        for line in output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
    ]
    client_actions = [
        line for line in client_output.splitlines() if line.startswith("M3_PLAYER_BLOCK_BREAK_OK ")
    ]
    sequence_markers = [
        line
        for line in client_output.splitlines()
        if line.startswith("M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK ")
    ]
    if (
        len(accepted_snapshots) != 2
        or len(completed_sessions) != expected_completed_sessions
        or len(committed_actions) != 2
        or len(client_actions) != 2
        or len(sequence_markers) != 1
    ):
        raise RuntimeError(
            "sequential action evidence must contain exactly two Rust snapshots, Java commits, "
            "and Protocol client actions in the expected completed session"
        )

    dimension_pattern = re.escape(dimension)
    snapshot_pattern = re.compile(
        r"world_id=([^ ]+) epoch=([^ ]+) idempotency_key=([^ ]+) sequence=(\d+) "
        rf"generation=(\d+) player_uuid=([^ ]+) dimension={dimension_pattern} "
        r"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:air state_id=0 "
        r"action_receipt=v([134]):([^ ]+)"
    )
    commit_pattern = re.compile(
        r"world_id=([^ ]+) epoch=([^ ]+) operation_sequence=(\d+) "
        r"idempotency_key=([^ ]+) generation=(\d+) uuid=([^ ]+) "
        rf"dimension={dimension_pattern} position=(?:BlockPos|class_2338)"
        r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"expected=minecraft:glass result=minecraft:air state_id=0 "
        r"vanilla_handler=true server_thread=true durable=false"
    )
    client_pattern = re.compile(
        r"M3_PLAYER_BLOCK_BREAK_OK position=\((-?\d+), (-?\d+), (-?\d+)\) "
        r"glass_update=True initial_state_id=(\d+) unpaired_abort_sent=True "
        r"acknowledged_abort_handoff=False "
        r"start_ack=True stop_ack=True sequence_start=(\d+) sequence_end=(\d+) "
        r"ack_sequences=(\d+),(\d+) air_update=True final_state_id=0 packets=\d+"
    )
    snapshots = [snapshot_pattern.search(line) for line in accepted_snapshots]
    commits = [commit_pattern.search(line) for line in committed_actions]
    clients = [client_pattern.fullmatch(line) for line in client_actions]
    if any(item is None for item in (*snapshots, *commits, *clients)):
        raise RuntimeError("sequential action evidence contains a malformed snapshot, commit, or client record")

    world_id, world_name = installed_world_identity(output, "action")
    if dimension != "minecraft:overworld":
        dimension_bindings = [
            line
            for line in output.splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_BOUND ")
        ]
        expected_binding = (
            f"RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_BOUND dimension={dimension} "
            "exact_server_world=true exact_player=true rust_session_retained=true test_profile=true"
        )
        if not dimension_bindings or any(line != expected_binding for line in dimension_bindings):
            raise RuntimeError(
                "the exact live ServerPlayerEntity was not bound to the requested vanilla dimension"
            )
        preload_pattern = re.compile(
            rf"RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_CHUNK_PRELOADED dimension={re.escape(dimension)} "
            r"chunk=-?\d+,-?\d+ loaded=true exact_player=true test_profile=true"
        )
        preload_rows = [
            line
            for line in output.splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_CHUNK_PRELOADED ")
        ]
        if not preload_rows or any(preload_pattern.fullmatch(line) is None for line in preload_rows):
            raise RuntimeError("the exact player's vanilla-dimension fixture chunk was not loaded before view selection")
    session_rows = [
        re.fullmatch(
            r"RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation=(\d+) uuid=([^ ]+) "
            r"username=([^ ]+) rust_packets_to_java=\d+ java_packets_to_rust=\d+ "
            r"java_outbound_bytes=\d+ rust_disconnect=true java_close=true",
            line,
        )
        for line in completed_sessions
    ]
    if any(row is None for row in session_rows):
        raise RuntimeError("sequential action evidence is missing its completed Rust player session")
    session_uuids = {row.group(2) for row in session_rows}
    if len(session_uuids) != 1:
        raise RuntimeError("sequential actions unexpectedly crossed Rust player identities")
    player_uuid = session_rows[0].group(2)
    if [int(row.group(1)) for row in session_rows] != list(
        range(1, expected_completed_sessions + 1)
    ) or any(row.group(3) != "M3Installed" for row in session_rows):
        raise RuntimeError("sequential actions did not remain in the expected Protocol 763 session")

    positions = []
    world_receipts = []
    operation_sequences = []
    snapshot_idempotency_keys = []
    for index, (snapshot, commit, client) in enumerate(zip(snapshots, commits, clients), start=1):
        position = tuple(map(int, snapshot.groups()[6:9]))
        receipt = re.fullmatch(
            r"(\d+):([^:]+):(\d+):(\d+):(minecraft:glass):(\d+)", snapshot.group(11)
        )
        expected_receipt_version = "4" if callback_fallback_second_action and index == 2 else "1"
        try:
            snapshot_key = str(uuid.UUID(snapshot.group(3)))
            receipt_key = str(uuid.UUID(receipt.group(2))) if receipt is not None else None
            str(uuid.UUID(commit.group(4)))
        except ValueError as error:
            raise RuntimeError(f"sequential action {index} has a malformed idempotency key") from error
        if receipt is None:
            raise RuntimeError(f"sequential action {index} has a malformed Rust action receipt")
        committed_position = tuple(map(int, commit.groups()[6:9]))
        client_position = tuple(map(int, client.groups()[0:3]))
        identity_matches = (
            snapshot.group(1) == commit.group(1) == world_id
            and snapshot.group(2) == commit.group(2)
            and snapshot.group(5) == commit.group(5)
            and snapshot.group(6) == commit.group(6) == player_uuid
            and receipt.group(1) == commit.group(3)
            and receipt.group(2) == commit.group(4) == receipt_key
            and snapshot.group(10) == expected_receipt_version
            and receipt.group(5) == "minecraft:glass"
            and int(receipt.group(6)) == int(client.group(4))
            and committed_position == client_position == position
            and receipt.group(3) == client.group(7)
            and receipt.group(4) == client.group(8)
            and int(client.group(6)) == int(client.group(5)) + 2
            and int(client.group(7)) == int(client.group(5)) + 1
            and int(client.group(8)) == int(client.group(6))
            and int(snapshot.group(5)) == int(session_rows[0].group(1))
            and "durable=false" in committed_actions[index - 1]
        )
        if not identity_matches:
            raise RuntimeError(
                f"sequential action {index} Java commit, Rust receipt, session, and real client action diverged"
            )
        positions.append(position)
        world_receipts.append(f"v{snapshot.group(10)}:{snapshot.group(11)}")
        operation_sequences.append(int(commit.group(3)))
        snapshot_idempotency_keys.append(snapshot_key)

    if (
        positions[0] == positions[1]
        or sum(abs(left - right) for left, right in zip(positions[0], positions[1])) != 1
        or operation_sequences != [1, 2]
        or snapshots[0].group(2) != snapshots[1].group(2)
        or len(set(snapshot_idempotency_keys)) != 2
    ):
        raise RuntimeError("sequential actions were not two distinct adjacent cells in monotonic Rust order")
    sequence = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK actions=2 "
        r"first=\((-?\d+), (-?\d+), (-?\d+)\) "
        r"second=\((-?\d+), (-?\d+), (-?\d+)\) final_state_ids=0 "
        r"second_final_state_id=0 second_handoff_failure_disconnect=false "
        r"same_connection=true sequence_ranges=1-3,4-6",
        sequence_markers[0],
    )
    if (
        sequence is None
        or tuple(map(int, sequence.groups()[0:3])) != positions[0]
        or tuple(map(int, sequence.groups()[3:6])) != positions[1]
        or [(int(row.group(5)), int(row.group(6))) for row in clients] != [(1, 3), (4, 6)]
    ):
        raise RuntimeError("Protocol 763 client did not prove the exact two-action same-connection sequence")

    accepted_receipt_markers = [
        line
        for line in output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED ")
    ]
    action_summaries = [
        line
        for line in output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ")
    ]
    if accepted_receipt_markers != [
        "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count=2 required=2"
    ] or action_summaries != [
        "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=2 stop_packets=2 "
        "world_change=true action_transaction_committed=true"
    ]:
        raise RuntimeError("Rust did not accept exactly two bounded actions in the one Java session")

    return {
        "worldId": world_id,
        "worldName": world_name,
        "dimension": dimension,
        "epoch": snapshots[0].group(2),
        "playerUuid": player_uuid,
        "sessionGenerations": [int(row.group(1)) for row in session_rows],
        "actionGeneration": int(session_rows[0].group(1)),
        "completedSessions": expected_completed_sessions,
        "position": list(positions[0]),
        "positions": [list(position) for position in positions],
        "clientActions": [
            {
                "position": list(map(int, client.groups()[0:3])),
                "initialStateId": int(client.group(4)),
                "sequenceStart": int(client.group(5)),
                "sequenceEnd": int(client.group(6)),
                "startAcknowledgedSequence": int(client.group(7)),
                "stopAcknowledgedSequence": int(client.group(8)),
            }
            for client in clients
        ],
        "snapshotIdempotencyKeys": snapshot_idempotency_keys,
        "worldReceipt": world_receipts[0],
        "worldReceipts": world_receipts,
        "clientSawAirAfterBreak": True,
        "acceptedReceiptCount": 2,
        "sameConnectionSequentialActions": True,
    }


def verify_offline_playerdata_force_boundary_action_identity(
    runtime_output,
    client_output,
    *,
    force_failure=False,
    receipt_rejection=False,
    region_force_failure_boundary=None,
    participant_force_failure_boundary=None,
):
    """Correlate an offline action disconnect with the exact playerdata force boundary."""
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    fault_label = (
        f"participant {participant_force_failure_boundary} force failure" if participant_force_failure_boundary
        else
        f"region {region_force_failure_boundary} force failure" if region_force_failure_boundary
        else "playerdata receipt rejection" if receipt_rejection
        else "playerdata file-force failure" if force_failure
        else "playerdata-force crash"
    )
    offline_auth_profile = (
        "OfflineDurableInventoryCallback" if region_force_failure_boundary or participant_force_failure_boundary
        else "OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection" if receipt_rejection
        else "OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure" if force_failure
        else "OfflineDurableInventoryCallbackAfterPlayerDataForceCrash"
    )
    offline_runtime_profile = (
        "offline-durable-fabric-inventory-callback-with-rust-receipt"
        if region_force_failure_boundary or participant_force_failure_boundary
        else "offline-playerdata-readback-receipt-rejection" if receipt_rejection
        else "offline-playerdata-file-force-failure" if force_failure
        else "offline-playerdata-force-before-region-force-crash"
    )
    runtime_profile_rows = _marker_lines(
        runtime_output, "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED "
    )
    offline_auth_rows = _marker_lines(runtime_output, ONLINE_AUTH_MODE)
    offline_auth = re.fullmatch(
        rf"RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile={offline_auth_profile} "
        r"mode=OFFLINE bind=(127\.0\.0\.1:\d+) proxy_ip_validation=false",
        offline_auth_rows[0] if len(offline_auth_rows) == 1 else "",
    )
    offline_transport_rows = _marker_lines(
        runtime_output, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING "
    )
    offline_transport_identity = (
        offline_transport_rows[0].split()[:4]
        if len(offline_transport_rows) == 1
        else []
    )
    if (
        len(runtime_profile_rows) != 1
        or f"profile={offline_runtime_profile}" not in runtime_profile_rows[0]
        or offline_auth is None
        or offline_transport_identity
        != [
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING",
            f"address={offline_auth.group(1) if offline_auth is not None else ''}",
            "protocol=763",
            "authentication=valence",
        ]
    ):
        raise RuntimeError(
            f"offline durable callback {fault_label} did not use its explicit Protocol 763 loopback profile"
        )

    def one(lines, marker, label):
        rows = [line for line in lines.splitlines() if line.startswith(marker)]
        if len(rows) != 1:
            raise RuntimeError(f"playerdata {fault_label} requires exactly one {label}; got {len(rows)}")
        return rows[0]

    if (
        not force_failure
        and not receipt_rejection
        and region_force_failure_boundary is None
        and participant_force_failure_boundary is None
    ):
        for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED"):
            if any(line.startswith(marker) for line in runtime_output.splitlines()):
                raise RuntimeError(
                    f"playerdata-force hard halt must occur before graceful completion marker {marker}"
                )
    snapshot = re.fullmatch(
        re.escape(PLAYER_ACTION_WORLD_SNAPSHOT)
        + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) idempotency_key=({uuid_pattern}) "
        + rf"sequence=(\d+) generation=(\d+) player_uuid=({uuid_pattern}) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"block=minecraft:air state_id=0 action_receipt=v1:([^ ]+) "
        + r"inventory_callback_receipt=v1:([^ ]+)",
        one(runtime_output, PLAYER_ACTION_WORLD_SNAPSHOT, "Rust world snapshot"),
    )
    committed = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id=({uuid_pattern}) "
        + rf"epoch=({uuid_pattern}) operation_sequence=(\d+) idempotency_key=({uuid_pattern}) "
        + rf"generation=(\d+) uuid=({uuid_pattern}) dimension=minecraft:overworld "
        + r"position=(?:BlockPos|class_2338|class_2339)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"expected=minecraft:glass result=minecraft:air state_id=0 "
        + r"vanilla_handler=true server_thread=true durable=false",
        one(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ", "Java action commit"),
    )
    client_action = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT position=\((-?\d+), (-?\d+), (-?\d+)\) "
        + r"glass_update=True initial_state_id=(\d+) unpaired_abort_sent=True "
        + r"start_sent=True stop_sent=True start_ack=(True|False) stop_ack=(True|False) packets=(\d+)",
        one(client_output, "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT ", "abrupt client disconnect"),
    )
    if snapshot is None or committed is None or client_action is None:
        raise RuntimeError(
            f"durable-action {fault_label} evidence contains a malformed snapshot, Java action, or client disconnect"
        )
    action_world_id, action_level = installed_world_identity(
        runtime_output, f"offline {fault_label}"
    )
    action_receipt = re.fullmatch(r"(\d+):([^:]+):(\d+):(\d+):minecraft:glass:(\d+)", snapshot.group(10))
    baseline_prepared_line = one(
        runtime_output, PLAYER_ACTION_BASELINE_PREPARED, "forced exact-player Glass baseline"
    )
    baseline_prepared = re.fullmatch(
        re.escape(PLAYER_ACTION_BASELINE_PREPARED)
        + rf"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:glass state_id=(\d+) "
        + rf"region_file_force=true region_directory_force=true region_readback=true "
        + rf"pre_mutation=true exact_player=true player_uuid=({uuid_pattern})",
        baseline_prepared_line,
    )
    baseline_update_line = one(
        runtime_output,
        PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT,
        "exact-player Glass client update after region readback",
    )
    baseline_update = re.fullmatch(
        re.escape(PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT)
        + rf"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:glass state_id=(\d+) "
        + rf"after_region_readback=true exact_player=true player_uuid=({uuid_pattern})",
        baseline_update_line,
    )
    durable_intent_line = one(
        runtime_output, PLAYER_ACTION_DURABLE_INTENT, "durable Rust action intent"
    )
    inventory_receipt = (
        "rsfabric_m3_inventory_probe:player_block_break_after:player_inventory:0:"
        "minecraft:air:0:minecraft:diamond:1"
    )
    snapshot_generation = int(snapshot.group(5))
    if (
        action_receipt is None
        or baseline_prepared is None
        or baseline_update is None
        or snapshot.group(1) != action_world_id
        or committed.group(1) != action_world_id
        or snapshot.group(2) != committed.group(2)
        or snapshot.group(6) != committed.group(6)
        or int(committed.group(5)) != snapshot_generation
        or committed.group(4) != action_receipt.group(2)
        or int(action_receipt.group(1)) != int(committed.group(3))
        or tuple(map(int, baseline_prepared.groups()[0:3])) != tuple(map(int, snapshot.groups()[6:9]))
        or int(baseline_prepared.group(4)) != int(action_receipt.group(5))
        or baseline_prepared.group(5).lower() != snapshot.group(6).lower()
        or tuple(map(int, baseline_update.groups()[0:3])) != tuple(map(int, snapshot.groups()[6:9]))
        or int(baseline_update.group(4)) != int(action_receipt.group(5))
        or baseline_update.group(5).lower() != snapshot.group(6).lower()
        or not (
            runtime_output.index(PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT)
            < runtime_output.index(PLAYER_ACTION_BASELINE_PREPARED)
            < runtime_output.index(PLAYER_ACTION_DURABLE_INTENT)
        )
        or snapshot.group(11) != inventory_receipt
        or tuple(map(int, committed.groups()[6:9])) != tuple(map(int, snapshot.groups()[6:9]))
        or tuple(map(int, client_action.groups()[0:3])) != tuple(map(int, snapshot.groups()[6:9]))
        or int(client_action.group(4)) != int(action_receipt.group(5))
        or client_action.group(5) != "True"
        or client_action.group(6) != "False"
        or "M3_PLAYER_BLOCK_BREAK_OK " in client_output
        or "INVENTORY_SYNC_RECEIVED " in client_output
    ):
        raise RuntimeError(
            f"durable-action {fault_label} identities differ or the STOP acknowledgement escaped the packet gate"
        )
    if force_failure:
        force_failures = _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ")
        readback_failures = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED "
        )
        if (
            force_failures != ["RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=playerdata-file"]
            or readback_failures != [
                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED "
                f"uuid={snapshot.group(6)} error=java.io.IOException"
            ]
            or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ")
            or _marker_lines(runtime_output, "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ")
            or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED ")
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
            or _marker_lines(runtime_output, WORLD_COMMIT_DURABLE_ACCEPTED)
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
            or _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
            or _marker_lines(runtime_output, PLAYER_ACTION_RECEIPTS_ACCEPTED)
            or _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ")
        ):
            raise RuntimeError(
                "playerdata file-force failure must precede every readback receipt, world receipt, and packet release"
            )
    elif receipt_rejection:
        injected = _marker_lines(
            runtime_output, "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION_INJECTED "
        )
        rust_rejected = _marker_lines(
            runtime_output, "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION observed=true "
        )
        readback_failures = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED "
        )
        async_failures = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_FAILED_CLOSED "
        )
        rejection_expected = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYERDATA_RECEIPT_REJECTION_EXPECTED "
        )
        if (
            len(injected) != 1
            or injected[0] != (
                "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION_INJECTED "
                f"sequence={snapshot.group(4)} expected_operation_sequence={committed.group(3)} "
                f"received_operation_sequence={int(committed.group(3)) + 1} mutation=operation-sequence"
            )
            or rust_rejected != [
                "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION observed=true "
                "error=M3 playerdata readback receipt rejected: InvalidPlayerDataReadbackReceipt"
            ]
            or readback_failures != [
                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED "
                f"uuid={snapshot.group(6)} error=java.lang.IllegalStateException"
            ]
            or len(async_failures) != 1
            or f"sequence={snapshot.group(4)} operation_sequence={committed.group(3)}" not in async_failures[0]
            or "error=java.lang.IllegalStateException" not in async_failures[0]
            or "durable_receipt=false packet_gate_released=false server_stop_requested=true" not in async_failures[0]
            or len(rejection_expected) != 1
            or "durable_receipt=false packet_gate_released=false" not in rejection_expected[0]
            or _marker_lines(runtime_output, "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ")
            or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ")
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
            or _marker_lines(runtime_output, WORLD_COMMIT_DURABLE_ACCEPTED)
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
            or _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
            or _marker_lines(runtime_output, PLAYER_ACTION_RECEIPTS_ACCEPTED)
            or _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ")
        ):
            raise RuntimeError(
                "Rust playerdata receipt rejection must fail closed after exact force/readback and before world receipt or packet release"
            )
    elif region_force_failure_boundary is not None:
        failure_boundary = region_force_failure_boundary.removeprefix("region-")
        durable_intents = _marker_lines(runtime_output, PLAYER_ACTION_DURABLE_INTENT)
        durable_intent = re.fullmatch(
            re.escape(PLAYER_ACTION_DURABLE_INTENT)
            + r"sequence=(\d+) revision=(\d+) operation_sequence=\d+ "
            + r"action_idempotency_key=[^ ]+ tick_idempotency_key=[^ ]+ "
            + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
            + r"before=minecraft:glass before_state_id=\d+ after=minecraft:air after_state_id=0 "
            + r"revision_authority=rust participant_readback=true file_force=true directory_force=true "
            + r"chunk_save_held_until_ack=true before_vanilla_write=true digest=([0-9a-f]{64})",
            durable_intents[0] if len(durable_intents) == 1 else "",
        )
        position = tuple(map(int, snapshot.groups()[6:9]))
        chunk_x, chunk_z = position[0] >> 4, position[2] >> 4
        queued_region_io = _marker_lines(runtime_output, "RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED ")
        queued = re.fullmatch(
            r"RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED revision=(\d+) "
            r"chunk_x=(-?\d+) chunk_z=(-?\d+) region_file=(\S+) "
            r"force_and_readback_worker=true server_thread_wait=false digest=([0-9a-f]{64})",
            queued_region_io[0] if len(queued_region_io) == 1 else "",
        )
        failure_rows = _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ")
        force_failed_rows = _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILED ")
        region_failures = _marker_lines(runtime_output, "RS_FABRIC_M3_REGION_DURABILITY_FAILED ")
        if (
            failure_rows
            != [f"RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=region boundary={failure_boundary}"]
            or force_failed_rows
            != [
                "RS_FABRIC_M3_DURABILITY_FORCE_FAILED "
                f"artifact=region boundary={failure_boundary} error=java.io.IOException"
            ]
            or durable_intent is None
            or queued is None
            or durable_intent.group(1) != snapshot.group(4)
            or tuple(map(int, durable_intent.groups()[2:5])) != position
            or queued.group(1) != durable_intent.group(2)
            or tuple(map(int, queued.groups()[1:3])) != (chunk_x, chunk_z)
            or queued.group(4) != f"r.{chunk_x >> 5}.{chunk_z >> 5}.mca"
            or queued.group(5) != durable_intent.group(6)
            or len(region_failures) != 1
            or len(_marker_lines(runtime_output, "RS_FABRIC_M3_REGION_FORCE_FAILURE_EXPECTED ")) != 1
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
            or _marker_lines(runtime_output, WORLD_COMMIT_DURABLE_ACCEPTED)
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
            or _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
            or _marker_lines(runtime_output, PLAYER_ACTION_RECEIPTS_ACCEPTED)
            or _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ")
        ):
            raise RuntimeError(
                "region force failure must occur after playerdata receipt and before world receipt or packet release"
            )
    elif participant_force_failure_boundary is not None:
        failure_boundary = participant_force_failure_boundary.removeprefix("participant-")
        injected_failure = (
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=participant "
            "boundary=published-directory stage=canonical-directory-after-atomic-replace candidate_published=true"
            if failure_boundary == "published-directory"
            else f"RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=participant boundary={failure_boundary}"
        )
        force_failed_boundary = "directory" if failure_boundary == "published-directory" else failure_boundary
        expected_publication_failure = (
            [
                "RS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED "
                "stage=canonical-directory-force candidate_published=true "
                "canonical_directory_force=false canonical_path_readback_pending=true"
            ]
            if failure_boundary == "published-directory"
            else []
        )
        durable_intents = _marker_lines(runtime_output, PLAYER_ACTION_DURABLE_INTENT)
        durable_intent = re.fullmatch(
            re.escape(PLAYER_ACTION_DURABLE_INTENT)
            + r"sequence=(\d+) revision=(\d+) operation_sequence=\d+ "
            + r"action_idempotency_key=[^ ]+ tick_idempotency_key=[^ ]+ "
            + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
            + r"before=minecraft:glass before_state_id=\d+ after=minecraft:air after_state_id=0 "
            + r"revision_authority=rust participant_readback=true file_force=true directory_force=true "
            + r"chunk_save_held_until_ack=true before_vanilla_write=true digest=([0-9a-f]{64})",
            durable_intents[0] if len(durable_intents) == 1 else "",
        )
        participant_queues = _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED ")
        participant_queue = re.fullmatch(
            r"RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED sequence=(\d+) revision=(\d+) "
            r"participant_file=(\S+) candidate_bytes=(\d+) candidate_write_force_readback_worker=true "
            r"atomic_publish_after_candidate_force=true canonical_wal_preserved=true "
            r"server_thread_wait=false receipt_deferred=true",
            participant_queues[0] if len(participant_queues) == 1 else "",
        )
        prepared_candidate = None
        if durable_intent is not None:
            prepared_candidate = _verify_participant_candidate_prepared(
                runtime_output,
                durable_intent.group(2),
                int(durable_intent.group(3)) >> 4,
                int(durable_intent.group(5)) >> 4,
                durable_intent.group(6),
            )
        force_failures = _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ")
        force_failed = _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILED ")
        participant_failures = _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED ")
        expected_failure = re.fullmatch(
            r"RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED revision=(\d+) "
            r"error=java\.lang\.IllegalStateException "
            r"message=M3 participant force/readback worker failed durable_receipt=false "
            r"restart_reconciliation_required=true",
            participant_failures[0] if len(participant_failures) == 1 else "",
        )
        region_completions = _marker_lines(runtime_output, "RS_FABRIC_M3_REGION_WRITE_COMPLETED ")
        failure_latches = _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED ")
        retry_blocked = _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_RETRY_BLOCKED ")
        if (
            len(participant_queues) != 1
            or force_failures != [injected_failure]
            or force_failed
            != [
                "RS_FABRIC_M3_DURABILITY_FORCE_FAILED "
                f"artifact=participant boundary={force_failed_boundary} error=java.io.IOException"
            ]
            or _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED ")
            != expected_publication_failure
            or durable_intent is None
            or participant_queue is None
            or participant_queue.group(1) != snapshot.group(4)
            or participant_queue.group(2) != durable_intent.group(2)
            or not 1 <= int(participant_queue.group(4)) <= 65536
            or prepared_candidate is None
            or not 0
            <= runtime_output.find("RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED ")
            < runtime_output.find("RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED ")
            < runtime_output.find("RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=participant ")
            or expected_failure is None
            or expected_failure.group(1) != durable_intent.group(2)
            or len(region_completions) != 1
            or failure_latches != [
                "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED "
                f"revision={durable_intent.group(2)} tick_fence_held=true receipt_retry_blocked=true "
                "restart_reconciliation_required=true"
            ]
            or any(
                (match := re.fullmatch(
                    r"RS_FABRIC_M3_PARTICIPANT_DURABILITY_RETRY_BLOCKED revision=(\d+) "
                    r"durable_receipt=false tick_fence_held=true restart_reconciliation_required=true",
                    line,
                )) is None or match.group(1) != durable_intent.group(2)
                for line in retry_blocked
            )
            or _marker_lines(runtime_output, M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED)
            or _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ")
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
            or _marker_lines(runtime_output, WORLD_COMMIT_DURABLE_ACCEPTED)
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
            or _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
            or _marker_lines(runtime_output, PLAYER_ACTION_RECEIPTS_ACCEPTED)
        ):
            raise RuntimeError(
                "participant force failure must follow region durability and withhold readback, world receipt, and packet release"
            )
    else:
        force_crashes = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED "
        )
        if (
            len(force_crashes) != 1
            or re.fullmatch(
                r"RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED "
                r"sequence=(\d+) operation_sequence=(\d+) file_force=true "
                r"directory_force=true rust_receipt_accepted=true",
                force_crashes[0],
            ) is None
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
            or _marker_lines(runtime_output, WORLD_COMMIT_DURABLE_ACCEPTED)
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
            or _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
            or _marker_lines(runtime_output, PLAYER_ACTION_RECEIPTS_ACCEPTED)
            or _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ")
        ):
            raise RuntimeError(
                "playerdata crash must stop after playerdata force/readback and before world receipt or packet release"
            )
    return {
        "worldId": action_world_id,
        "worldName": action_level,
        "epoch": snapshot.group(2),
        "snapshotIdempotencyKey": snapshot.group(3),
        "playerUuid": snapshot.group(6),
        "sessionGenerations": [snapshot_generation],
        "completedSessions": 0,
        "position": [int(value) for value in snapshot.groups()[6:9]],
        "worldReceipt": f"v1:{snapshot.group(10)}",
        "clientSawAirAfterBreak": False,
        "acceptedReceiptCount": 1,
        "initialGlassStateId": int(action_receipt.group(5)),
        "inventoryCallback": {
            "callbackId": "rsfabric_m3_inventory_probe:player_block_break_after",
            "domain": "player_inventory",
            "slot": 0,
            "before": {"item": "minecraft:air", "count": 0},
            "after": {"item": "minecraft:diamond", "count": 1},
            **({
                "playerUuid": snapshot.group(6),
                "clientObservedInActionSession": False,
                "playerDataFileReadback": {
                    "normalSaveReadback": False,
                    "playerUuidMatch": False,
                    "inventoryEntries": None,
                    "fileForce": False,
                    "directoryForce": False,
                    "rustReceiptAccepted": False,
                    "failureInjectedAt": "playerdata-file",
                    "readbackFailure": "java.io.IOException",
                },
            } if force_failure else {
                "playerUuid": snapshot.group(6),
                "clientObservedInActionSession": False,
                "playerDataFileReadback": {
                    "normalSaveReadback": True,
                    "playerUuidMatch": True,
                    "inventoryEntries": 1,
                    "fileForce": True,
                    "directoryForce": True,
                    "rustReceiptAccepted": False,
                    "rustReceiptRejected": receipt_rejection,
                },
            } if receipt_rejection else {}),
        },
        "clientDisconnect": {
            "abrupt": True,
            "glassUpdateObserved": True,
            "postStopBlockUpdates": 0,
            "inventoryPackets": 0,
            "startAcknowledged": client_action.group(5) == "True",
            "stopAcknowledged": client_action.group(6) == "True",
        },
    }


def verify_offline_playerdata_close_deferral_action_identity(runtime_output, client_output):
    """Prove a client close is observed while playerdata I/O is pending and completed after receipt release."""
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"

    def one(marker, label):
        rows = _marker_lines(runtime_output, marker)
        if len(rows) != 1:
            raise RuntimeError(f"close-during-playerdata profile requires exactly one {label}; got {len(rows)}")
        return rows[0]

    snapshot = re.fullmatch(
        re.escape(PLAYER_ACTION_WORLD_SNAPSHOT)
        + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) idempotency_key=({uuid_pattern}) "
        + rf"sequence=(\d+) generation=(\d+) player_uuid=({uuid_pattern}) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"block=minecraft:air state_id=0 action_receipt=v1:([^ ]+) "
        + r"inventory_callback_receipt=v1:([^ ]+)",
        one(PLAYER_ACTION_WORLD_SNAPSHOT, "Rust world snapshot"),
    )
    action_commit = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id=({uuid_pattern}) "
        + rf"epoch=({uuid_pattern}) operation_sequence=(\d+) idempotency_key=({uuid_pattern}) "
        + rf"generation=(\d+) uuid=({uuid_pattern}) dimension=minecraft:overworld "
        + r"position=(?:BlockPos|class_2338|class_2339)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"expected=minecraft:glass result=minecraft:air state_id=0 "
        + r"vanilla_handler=true server_thread=true durable=false",
        one("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ", "Java action commit"),
    )
    client_action = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_CLIENT_DISCONNECT_AFTER_STOP position=\((-?\d+), (-?\d+), (-?\d+)\) "
        + r"initial_state_id=(\d+) unpaired_abort_sent=True start_sent=True stop_sent=True "
        + r"start_ack=(True|False) stop_ack=(True|False) wait_after_stop_ms=(\d+) packets=(\d+)",
        next((line for line in client_output.splitlines()
              if line.startswith("M3_PLAYER_BLOCK_BREAK_CLIENT_DISCONNECT_AFTER_STOP ")), ""),
    )
    if snapshot is None or action_commit is None or client_action is None:
        raise RuntimeError("client close-during-playerdata evidence contains a malformed action or disconnect")

    world_id, world_name = installed_world_identity(runtime_output, "close-during-playerdata action")
    action_receipt = re.fullmatch(
        r"(\d+):([^:]+):(\d+):(\d+):minecraft:glass:(\d+)", snapshot.group(10)
    )
    inventory_receipt = (
        "rsfabric_m3_inventory_probe:player_block_break_after:player_inventory:0:"
        "minecraft:air:0:minecraft:diamond:1"
    )
    if (
        action_receipt is None
        or snapshot.group(1) != world_id
        or action_commit.group(1) != world_id
        or snapshot.group(2) != action_commit.group(2)
        or snapshot.group(6) != action_commit.group(6)
        or int(snapshot.group(5)) != int(action_commit.group(5))
        or int(action_receipt.group(1)) != int(action_commit.group(3))
        or action_receipt.group(2) != action_commit.group(4)
        or snapshot.group(11) != inventory_receipt
        or tuple(map(int, action_commit.groups()[6:9])) != tuple(map(int, snapshot.groups()[6:9]))
        or tuple(map(int, client_action.groups()[0:3])) != tuple(map(int, snapshot.groups()[6:9]))
        or int(client_action.group(4)) != int(action_receipt.group(5))
        or client_action.group(5) != "True"
        or client_action.group(6) != "False"
        or int(client_action.group(7)) != 250
        or "M3_PLAYER_BLOCK_BREAK_OK " in client_output
        or "INVENTORY_SYNC_RECEIVED " in client_output
    ):
        raise RuntimeError("close-during-playerdata action, player, world, or withheld client ACK did not match")

    queued = re.fullmatch(
        r"RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_QUEUED sequence=(\d+) operation_sequence=(\d+) "
        r"server_thread_wait=false bounded_executor=true world_save_deferred=true",
        one("RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_QUEUED ", "async readback queue"),
    )
    world_save_deferred = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_SAVE_DEFERRED_FOR_PLAYERDATA sequence=(\d+) operation_sequence=(\d+) "
        r"reason=playerdata-force-readback-pending",
        one("RS_FABRIC_M3_WORLD_SAVE_DEFERRED_FOR_PLAYERDATA ", "playerdata-gated world save"),
    )
    tick_fences = [
        line for line in _marker_lines(runtime_output, "RS_FABRIC_M3_TICK_DEFERRED ")
        if re.fullmatch(
            r"RS_FABRIC_M3_TICK_DEFERRED reason=durable-commit-io-pending "
            r"region_write_pending=(?:true|false) playerdata_readback_pending=true revision=\d+",
            line,
        )
    ]
    disconnected = re.fullmatch(
        r"RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation=(\d+) dropped_java_frames=\d+ dropped_java_bytes=\d+",
        one("RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED ", "Rust transport disconnect"),
    )
    close_deferred = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_CLOSE_DEFERRED_FOR_DURABLE_COMMIT sequence=(\d+) "
        r"operation_sequence=(\d+) generation=(\d+)",
        one("RS_FABRIC_M3_PLAYER_CLOSE_DEFERRED_FOR_DURABLE_COMMIT ", "deferred Java close"),
    )
    delay_started = re.fullmatch(
        r"RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_STARTED boundary=playerdata-file delay_ms=(\d+) "
        r"thread=rsfabric-m3-playerdata-readback",
        one("RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_STARTED ", "playerdata worker delay"),
    )
    delay_completed = re.fullmatch(
        r"RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED boundary=playerdata-file elapsed_ms=(\d+) "
        r"thread=rsfabric-m3-playerdata-readback",
        one("RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED ", "playerdata worker completion"),
    )
    accepted = re.fullmatch(
        r"RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED sequence=(\d+) operation_sequence=(\d+) "
        r"generation=(\d+) player_uuid=([^ ]+) file_bytes=(\d+) sha256=([0-9a-f]{64}) "
        r"file_force=true directory_force=true exact_readback=true",
        one("RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ", "Rust playerdata receipt"),
    )
    close_completed = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_CLOSE_COMPLETED_AFTER_DURABLE_COMMIT sequence=(\d+) "
        r"operation_sequence=(\d+) generation=(\d+) durable_receipt=true",
        one("RS_FABRIC_M3_PLAYER_CLOSE_COMPLETED_AFTER_DURABLE_COMMIT ", "post-receipt Java close"),
    )
    retired = re.fullmatch(
        r"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=(\d+) uuid=([^ ]+) username=M3Installed "
        r"rust_packets_to_java=\d+ java_packets_to_rust=\d+ java_outbound_bytes=\d+ "
        r"rust_disconnect=true java_close=true",
        one("RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED ", "completed Rust/Java session close"),
    )
    sequence = int(snapshot.group(4))
    operation_sequence = int(action_commit.group(3))
    generation = int(snapshot.group(5))
    if (
        any(value is None for value in (queued, disconnected, close_deferred, delay_started,
                                        delay_completed, accepted, close_completed, retired, world_save_deferred))
        or (int(queued.group(1)), int(queued.group(2))) != (sequence, operation_sequence)
        or (int(world_save_deferred.group(1)), int(world_save_deferred.group(2)))
        != (sequence, operation_sequence)
        or not tick_fences
        or (int(close_deferred.group(1)), int(close_deferred.group(2)), int(close_deferred.group(3)))
        != (sequence, operation_sequence, generation)
        or int(disconnected.group(1)) != generation
        or int(delay_started.group(1)) != 5000
        or int(delay_completed.group(1)) < 5000
        or (int(accepted.group(1)), int(accepted.group(2)), int(accepted.group(3)))
        != (sequence, operation_sequence, generation)
        or accepted.group(4).lower() != snapshot.group(6).lower()
        or (int(close_completed.group(1)), int(close_completed.group(2)), int(close_completed.group(3)))
        != (sequence, operation_sequence, generation)
        or int(retired.group(1)) != generation
        or retired.group(2).lower() != snapshot.group(6).lower()
    ):
        raise RuntimeError("close deferral, playerdata receipt, and action do not share one session identity")
    ordered_markers = (
        "RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_QUEUED ",
        "RS_FABRIC_M3_WORLD_SAVE_DEFERRED_FOR_PLAYERDATA ",
        "RS_FABRIC_M3_TICK_DEFERRED reason=durable-commit-io-pending ",
        "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_STARTED ",
        "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED ",
        "RS_FABRIC_M3_PLAYER_CLOSE_DEFERRED_FOR_DURABLE_COMMIT ",
        "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED ",
        "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
        WORLD_COMMIT_DURABLE_ACCEPTED,
        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
        "RS_FABRIC_M3_PLAYER_CLOSE_COMPLETED_AFTER_DURABLE_COMMIT ",
        "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED ",
    )
    offsets = [runtime_output.index(marker) for marker in ordered_markers]
    if any(left >= right for left, right in zip(offsets, offsets[1:])):
        raise RuntimeError("player close did not remain deferred until the exact durable gate release")

    action_receipt_text = snapshot.group(10)
    action_evidence = {
        "worldId": world_id,
        "worldName": world_name,
        "epoch": snapshot.group(2),
        "snapshotIdempotencyKey": snapshot.group(3),
        "playerUuid": snapshot.group(6),
        "sessionGenerations": [generation],
        "completedSessions": 1,
        "position": [int(value) for value in snapshot.groups()[6:9]],
        "worldReceipt": f"v1:{action_receipt_text}",
        "clientSawAirAfterBreak": False,
        "acceptedReceiptCount": 1,
        "initialGlassStateId": int(action_receipt.group(5)),
        "inventoryCallback": {
            "callbackId": "rsfabric_m3_inventory_probe:player_block_break_after",
            "domain": "player_inventory",
            "slot": 0,
            "before": {"item": "minecraft:air", "count": 0},
            "after": {"item": "minecraft:diamond", "count": 1},
            "sameActionIdentity": True,
            "clientObservedInActionSession": False,
        },
        "clientDisconnect": {
            "abrupt": True,
            "clientInitiated": True,
            "glassUpdateObserved": True,
            "inventoryPackets": 0,
            "startAcknowledged": True,
            "stopAcknowledged": False,
        },
        "closeDeferral": {
            "requestedWhileReadbackPending": True,
            "completedAfterDurableReceipt": True,
            "worldSaveDeferred": True,
            "tickDeferredForDurableIo": True,
            "delayMillis": int(delay_started.group(1)),
            "elapsedMillis": int(delay_completed.group(1)),
        },
    }
    verify_offline_durable_inventory_callback(runtime_output, action_evidence)
    return action_evidence


def verify_offline_playerdata_force_before_region_crash_action_identity(runtime_output, client_output):
    """Preserve the crash-specific entry point for existing evidence and callers."""
    return verify_offline_playerdata_force_boundary_action_identity(runtime_output, client_output)


def verify_offline_playerdata_force_before_region_crash(
    runtime_output,
    action_evidence,
    *,
    force_failure=False,
    receipt_rejection=False,
    region_force_failure_boundary=None,
    participant_force_failure_boundary=None,
    process_exit_code=86,
):
    """Bind playerdata force success or failure, withheld receipt, and the exact callback action."""
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    expected_position = tuple(action_evidence.get("position", ()))
    if len(expected_position) != 3 or any(type(value) is not int for value in expected_position):
        raise RuntimeError("playerdata failure boundary action has no exact integer world position")

    def one(marker, label):
        rows = _marker_lines(runtime_output, marker)
        if len(rows) != 1:
            raise RuntimeError(f"playerdata failure boundary requires exactly one {label}; got {len(rows)}")
        return rows[0]

    capability = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY)
        + r"java_policy_enabled=true recovery_only=false",
        one(PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY, "durable action capability"),
    )
    baseline = re.fullmatch(
        re.escape(PLAYER_ACTION_BASELINE_PREPARED)
        + r"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:glass state_id=(\d+) "
        + r"region_file_force=true region_directory_force=true region_readback=true "
        + rf"pre_mutation=true exact_player=true player_uuid=({uuid_pattern})",
        one(PLAYER_ACTION_BASELINE_PREPARED, "forced Glass baseline"),
    )
    intent = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABLE_INTENT)
        + r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
        + r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        + r"revision_authority=rust participant_readback=true file_force=true directory_force=true "
        + r"chunk_save_held_until_ack=true before_vanilla_write=true digest=([0-9a-f]{64})",
        one(PLAYER_ACTION_DURABLE_INTENT, "forced durable intent"),
    )
    armed = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABILITY_GATE_ARMED)
        + r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
        + r"position=(-?\d+),(-?\d+),(-?\d+)",
        one(PLAYER_ACTION_DURABILITY_GATE_ARMED, "durability packet gate"),
    )
    callback = re.fullmatch(
        re.escape(INVENTORY_CALLBACK_COMMITTED)
        + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) operation_sequence=(\d+) "
        + rf"idempotency_key=({uuid_pattern}) generation=(\d+) uuid=({uuid_pattern}) "
        + r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        + r"domain=player_inventory slot=0 before=minecraft:air:0 after=minecraft:diamond:1 "
        + r"inventory_packet_id=(\d+) item_id=(\d+) callback_mod=rsfabric_m3_inventory_probe "
        + r"server_thread=true exact_player=true exact_world=true other_slots_unchanged=true",
        one(INVENTORY_CALLBACK_COMMITTED, "exact Fabric inventory callback"),
    )
    inventory_state = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=fabric-callback "
        + rf"uuid=({uuid_pattern}) packet_id=(\d+) inventory_slot=0 screen_slot=36 "
        + r"item=minecraft:diamond item_id=(\d+) count=1 empty_other_slots=true exact_player=true",
        one("RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER ", "exact callback inventory state"),
    )
    commit = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id=({uuid_pattern}) "
        + rf"epoch=({uuid_pattern}) operation_sequence=(\d+) idempotency_key=({uuid_pattern}) "
        + rf"generation=(\d+) uuid=({uuid_pattern}) dimension=minecraft:overworld "
        + r"position=(?:BlockPos|class_2338|class_2339)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"expected=minecraft:glass result=minecraft:air state_id=0 "
        + r"vanilla_handler=true server_thread=true durable=false",
        one("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ", "Java action commit"),
    )
    snapshot = re.fullmatch(
        re.escape(PLAYER_ACTION_WORLD_SNAPSHOT)
        + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) idempotency_key=({uuid_pattern}) "
        + rf"sequence=(\d+) generation=(\d+) player_uuid=({uuid_pattern}) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"block=minecraft:air state_id=0 action_receipt=v1:([^ ]+) "
        + r"inventory_callback_receipt=v1:([^ ]+)",
        one(PLAYER_ACTION_WORLD_SNAPSHOT, "Rust action and callback snapshot"),
    )
    world_change = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE generation=(\d+) uuid=({uuid_pattern}) "
        + r"position=(?:BlockPos|class_2338|class_2339)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"from=minecraft:glass from_state_id=(\d+) to=minecraft:air to_state_id=0 "
        + r"same_world=true players=1",
        one(PLAYER_ACTION_WORLD_CHANGE, "exact Java world projection"),
    )
    staged = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        + r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
        + r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        + r"rust_accepted=true intent_forced_before_mutation=true chunk_save_held_until_ack=true "
        + r"durable=false digest=([0-9a-f]{64})",
        one(PLAYER_ACTION_DURABLE_COMMIT_STAGED, "staged nondurable world commit"),
    )
    if force_failure or receipt_rejection:
        playerdata = None
        rust_playerdata = None
        crash = None
    else:
        playerdata = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK "
            + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) operation_sequence=(\d+) "
            + rf"idempotency_key=({uuid_pattern}) generation=(\d+) uuid=({uuid_pattern}) "
            + r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after slot=0 "
            + r"before=minecraft:air:0 after=minecraft:diamond:1 entries=1 playerdata_uuid_match=true "
            + r"normal_save_readback=true file_force=true directory_force=true "
            + r"rust_receipt_accepted=true sequence=(\d+) file_bytes=(\d+) sha256=([0-9a-f]{64})",
            one("RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ", "forced vanilla playerdata readback"),
        )
        rust_playerdata = re.fullmatch(
            r"RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED sequence=(\d+) "
            + r"operation_sequence=(\d+) generation=(\d+) player_uuid=([^ ]+) "
            + r"file_bytes=(\d+) sha256=([0-9a-f]{64}) file_force=true "
            + r"directory_force=true exact_readback=true",
            one("RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ", "Rust playerdata receipt"),
        )
        crash = re.fullmatch(
            r"RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED "
            + r"sequence=(\d+) operation_sequence=(\d+) file_force=true "
            + r"directory_force=true rust_receipt_accepted=true",
            one("RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED ", "process halt boundary"),
        ) if region_force_failure_boundary is None and participant_force_failure_boundary is None else None
    mod = re.fullmatch(
        re.escape(INVENTORY_CALLBACK_MOD_LOADED)
        + r"enabled=true callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        + r"domain=player_inventory slot=0 item_id=(\d+) inventory_packet_id=(\d+) off_thread_fault=false",
        one(INVENTORY_CALLBACK_MOD_LOADED, "inventory probe Mod startup marker"),
    )
    forbidden = (
        WORLD_COMMIT_DURABLE_ACCEPTED,
        WORLD_DURABLE_RECEIPT,
        WORLD_DURABLE_RECEIPT_SCOPE,
        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
        PLAYER_ACTION_RECEIPTS_ACCEPTED,
    )
    if not force_failure and not receipt_rejection and region_force_failure_boundary is None and participant_force_failure_boundary is None:
        forbidden += (
            "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ",
            "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ",
        )
    required = (capability, baseline, intent, armed, callback, inventory_state, commit, snapshot, world_change, staged, mod)
    if any(value is None for value in required) or any(marker in runtime_output for marker in forbidden):
        raise RuntimeError("offline playerdata force boundary emitted malformed action evidence or crossed region durability")
    if force_failure or receipt_rejection:
        expected_readback_error = "java.io.IOException" if force_failure else "java.lang.IllegalStateException"
        expected_readback_failure = (
            "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED "
            f"uuid={snapshot.group(6)} error={expected_readback_error}"
        )
        if force_failure:
            expected_failure = "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=playerdata-file"
            failure_marker_matches = (
                _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ")
                == [expected_failure]
            )
            expected_runtime_marker = "RS_FABRIC_M3_PLAYERDATA_FILE_FORCE_FAILURE_EXPECTED "
            expected_runtime_re = (
                r"RS_FABRIC_M3_PLAYERDATA_FILE_FORCE_FAILURE_EXPECTED generation=(\d+) "
                r"world_snapshot_sequence=(\d+) accepted_action_receipts=1 "
                r"rust_grants=(\d+) java_acks=\3 durable_receipt=false packet_gate_released=false"
            )
            expected_error_pattern = (
                r"error=java\.io\.IOException message=injected_M3_durability_force_failure_at_playerdata-file "
            )
            rust_rejection_matches = True
        else:
            expected_injection = (
                "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION_INJECTED "
                f"sequence={snapshot.group(4)} expected_operation_sequence={callback.group(3)} "
                f"received_operation_sequence={int(callback.group(3)) + 1} mutation=operation-sequence"
            )
            failure_marker_matches = (
                _marker_lines(
                    runtime_output,
                    "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION_INJECTED ",
                )
                == [expected_injection]
                and not _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ")
            )
            expected_runtime_marker = "RS_FABRIC_M3_PLAYERDATA_RECEIPT_REJECTION_EXPECTED "
            expected_runtime_re = (
                r"RS_FABRIC_M3_PLAYERDATA_RECEIPT_REJECTION_EXPECTED generation=(\d+) "
                r"world_snapshot_sequence=(\d+) accepted_action_receipts=1 "
                r"rust_grants=(\d+) java_acks=\3 durable_receipt=false packet_gate_released=false"
            )
            expected_error_pattern = (
                r"error=java\.lang\.IllegalStateException "
                r"message=Rust_rejected_the_exact_forced_M3_playerdata_readback_receipt "
            )
            rust_rejection_matches = _marker_lines(
                runtime_output, "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION observed=true "
            ) == [
                "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION observed=true "
                "error=M3 playerdata readback receipt rejected: InvalidPlayerDataReadbackReceipt"
            ]
        if (
            not failure_marker_matches
            or not rust_rejection_matches
            or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED ")
            != [expected_readback_failure]
            or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ")
            or _marker_lines(runtime_output, "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ")
            or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED ")
        ):
            raise RuntimeError("playerdata failure profile lacks the exact failed receipt boundary")
        expected_runtime_boundary = re.fullmatch(
            expected_runtime_re,
            one(expected_runtime_marker, "Rust expected-failure classification"),
        )
        expected_action_summary = (
            f"RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation={snapshot.group(5)} "
            "start_packets=1 stop_packets=1 world_change=true action_transaction_committed=true"
        )
        expected_inventory_summary = (
            "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false"
        )
        expected_save_failure_closed = re.fullmatch(
            r"RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_FAILED_CLOSED "
            + rf"sequence={re.escape(snapshot.group(4))} operation_sequence="
            + rf"{re.escape(callback.group(3))} {expected_error_pattern}"
            + r"durable_receipt=false packet_gate_released=false server_stop_requested=true",
            one(
                "RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_FAILED_CLOSED ",
                "asynchronous fail-closed server-stop boundary",
            ),
        )
        if (
            expected_runtime_boundary is None
            or expected_runtime_boundary.group(1) != snapshot.group(5)
            or expected_runtime_boundary.group(2) != snapshot.group(4)
            or int(expected_runtime_boundary.group(3)) < 40
            or expected_save_failure_closed is None
            or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ")
            != [expected_action_summary]
            or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ")
            != [expected_inventory_summary]
            or any(line.startswith("PHASE4_SMOKE_FAILED ") for line in runtime_output.splitlines())
            or "Encountered an unexpected exception" in runtime_output
            or "crash report has been saved" in runtime_output
        ):
            raise RuntimeError(
                "Rust or Java did not classify the exact playerdata failure as a clean, receipt-free stop"
            )
        playerdata = rust_playerdata = crash = None
    elif region_force_failure_boundary is not None:
        if playerdata is None or rust_playerdata is None or crash is not None:
            raise RuntimeError("region force failure must follow the exact successful playerdata readback receipt")
        expected_boundary = region_force_failure_boundary.removeprefix("region-")
        if (
            _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ")
            != [f"RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=region boundary={expected_boundary}"]
            or len(_marker_lines(runtime_output, "RS_FABRIC_M3_REGION_DURABILITY_FAILED ")) != 1
            or len(_marker_lines(runtime_output, "RS_FABRIC_M3_REGION_FORCE_FAILURE_EXPECTED ")) != 1
        ):
            raise RuntimeError("region-force profile lacks its exact injected failure and Rust stop classification")
        expected_runtime_boundary = re.fullmatch(
            r"RS_FABRIC_M3_REGION_FORCE_FAILURE_EXPECTED generation=(\d+) "
            r"world_snapshot_sequence=(\d+) accepted_action_receipts=1 "
            r"rust_grants=(\d+) java_acks=\3 durable_receipt=false packet_gate_released=false",
            one("RS_FABRIC_M3_REGION_FORCE_FAILURE_EXPECTED ", "Rust expected region-force failure"),
        )
        if (
            expected_runtime_boundary is None
            or expected_runtime_boundary.group(1) != snapshot.group(5)
            or expected_runtime_boundary.group(2) != snapshot.group(4)
            or int(expected_runtime_boundary.group(3)) < 40
            or any(line.startswith("PHASE4_SMOKE_FAILED ") for line in runtime_output.splitlines())
            or "Encountered an unexpected exception" in runtime_output
            or "crash report has been saved" in runtime_output
        ):
            raise RuntimeError("region force failure did not end at the verified active-session boundary")
        expected_action_summary = (
            f"RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation={snapshot.group(5)} "
            "start_packets=1 stop_packets=1 world_change=true action_transaction_committed=true"
        )
        if (
            _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ")
            != [expected_action_summary]
            or _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ")
            != ["RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false"]
        ):
            raise RuntimeError("region force failure did not gracefully summarize its exact active session")
    elif participant_force_failure_boundary is not None:
        if playerdata is None or rust_playerdata is None or crash is not None:
            raise RuntimeError("participant force failure must follow the exact successful playerdata readback receipt")
        failure_boundary = participant_force_failure_boundary.removeprefix("participant-")
        injected_failure = (
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=participant "
            "boundary=published-directory stage=canonical-directory-after-atomic-replace candidate_published=true"
            if failure_boundary == "published-directory"
            else f"RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=participant boundary={failure_boundary}"
        )
        force_failed_boundary = "directory" if failure_boundary == "published-directory" else failure_boundary
        queued = re.fullmatch(
            r"RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED sequence=(\d+) revision=(\d+) "
            r"participant_file=(\S+) candidate_bytes=(\d+) candidate_write_force_readback_worker=true "
            r"atomic_publish_after_candidate_force=true canonical_wal_preserved=true "
            r"server_thread_wait=false receipt_deferred=true",
            one("RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED ", "participant durability queue"),
        )
        prepared_candidate = _verify_participant_candidate_prepared(
            runtime_output,
            intent.group(2),
            int(intent.group(6)) >> 4,
            int(intent.group(8)) >> 4,
            intent.group(10),
        )
        failed = re.fullmatch(
            r"RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED revision=(\d+) "
            r"error=java\.lang\.IllegalStateException message=M3 participant force/readback worker failed "
            r"durable_receipt=false restart_reconciliation_required=true",
            one("RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED ", "participant force failure"),
        )
        failure_latched = one(
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED ", "permanent participant failure latch"
        )
        retry_blocked = _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_RETRY_BLOCKED ")
        region_write = re.fullmatch(
            r"RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=(-?\d+) chunk_z=(-?\d+) "
            r"storage_worker_batch_future_completed=true region_file_force=true "
            r"region_directory_force=true region_readback=true region_durability_worker=true "
            r"final_storage_worker_batch_future_completed=true server_thread_wait=false",
            one("RS_FABRIC_M3_REGION_WRITE_COMPLETED ", "exact forced region write"),
        )
        chunk_x, chunk_z = expected_position[0] >> 4, expected_position[2] >> 4
        force_failure_rows = _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ")
        force_failed_rows = _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILED ")
        expected_failure = injected_failure
        expected_force_failed = (
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILED "
            f"artifact=participant boundary={force_failed_boundary} error=java.io.IOException"
        )
        expected_publication_failure = (
            [
                "RS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED "
                "stage=canonical-directory-force candidate_published=true "
                "canonical_directory_force=false canonical_path_readback_pending=true"
            ]
            if failure_boundary == "published-directory"
            else []
        )
        expected_stop = _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED ")
        if (
            queued is None
            or int(queued.group(1)) != int(intent.group(1))
            or int(queued.group(2)) != int(intent.group(2))
            or queued.group(3) != "rsfabric_m3_world_commit.dat"
            or not 1 <= int(queued.group(4)) <= 65536
            or prepared_candidate is None
            or failed is None
            or int(failed.group(1)) != int(intent.group(2))
            or failure_latched != (
                "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED "
                f"revision={intent.group(2)} tick_fence_held=true receipt_retry_blocked=true "
                "restart_reconciliation_required=true"
            )
            or any(
                (match := re.fullmatch(
                    r"RS_FABRIC_M3_PARTICIPANT_DURABILITY_RETRY_BLOCKED revision=(\d+) "
                    r"durable_receipt=false tick_fence_held=true restart_reconciliation_required=true",
                    line,
                )) is None or match.group(1) != intent.group(2)
                for line in retry_blocked
            )
            or region_write is None
            or tuple(map(int, region_write.groups())) != (chunk_x, chunk_z)
            or force_failure_rows != [expected_failure]
            or force_failed_rows != [expected_force_failed]
            or _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED ")
            != expected_publication_failure
            or len(expected_stop) != 1
            or _marker_lines(runtime_output, M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED)
            or _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ")
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
            or _marker_lines(runtime_output, WORLD_COMMIT_DURABLE_ACCEPTED)
            or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
            or _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
            or _marker_lines(runtime_output, PLAYER_ACTION_RECEIPTS_ACCEPTED)
        ):
            raise RuntimeError("participant force failure did not follow exact region/playerdata durability and withhold receipt")
        expected_action_summary = (
            f"RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation={snapshot.group(5)} "
            "start_packets=1 stop_packets=1 world_change=true action_transaction_committed=true"
        )
        if _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ") != [expected_action_summary]:
            raise RuntimeError("participant force failure did not cleanly summarize the exact active session")
    elif any(value is None for value in (playerdata, rust_playerdata, crash)):
        raise RuntimeError("offline playerdata force crash lacks its exact forced-readback and halt evidence")

    expected_world = str(action_evidence["worldId"]).lower()
    expected_player = str(action_evidence["playerUuid"]).lower()
    expected_position = tuple(action_evidence["position"])
    receipt = re.fullmatch(r"(\d+):([^:]+):(\d+):(\d+):minecraft:glass:(\d+)", snapshot.group(10))
    expected_inventory_receipt = (
        "rsfabric_m3_inventory_probe:player_block_break_after:player_inventory:0:"
        "minecraft:air:0:minecraft:diamond:1"
    )
    identity_matches = (
        receipt is not None
        and snapshot.group(1).lower() == commit.group(1).lower() == callback.group(1).lower() == expected_world
        and snapshot.group(2).lower() == commit.group(2).lower() == callback.group(2).lower()
        and snapshot.group(6).lower() == commit.group(6).lower() == callback.group(6).lower() == expected_player
        and int(snapshot.group(5)) == int(commit.group(5)) == int(callback.group(5)) == 1
        and tuple(map(int, snapshot.groups()[6:9])) == expected_position
        and tuple(map(int, commit.groups()[6:9])) == expected_position
        and int(callback.group(3)) == int(commit.group(3)) == int(intent.group(3))
        and callback.group(4) == commit.group(4) == intent.group(4)
        and callback.group(7) == mod.group(2)
        and callback.group(8) == mod.group(1)
        and inventory_state.group(1).lower() == expected_player
        and int(inventory_state.group(2)) == int(callback.group(7))
        and int(inventory_state.group(3)) == int(callback.group(8))
        and int(world_change.group(1)) == int(snapshot.group(5))
        and world_change.group(2).lower() == expected_player
        and tuple(map(int, world_change.groups()[2:5])) == expected_position
        and int(world_change.group(6)) == int(baseline.group(4))
        and snapshot.group(11) == expected_inventory_receipt
        and receipt.group(1) == commit.group(3)
        and receipt.group(2) == commit.group(4)
        and int(receipt.group(5)) == int(baseline.group(4))
        and int(intent.group(1)) == int(snapshot.group(4))
        and int(intent.group(3)) == int(commit.group(3)) == int(callback.group(3))
        and intent.group(4) == commit.group(4) == callback.group(4)
        and intent.group(5) == snapshot.group(3)
        and intent.groups()[:10] == staged.groups()[:10]
        and tuple(map(int, intent.groups()[5:8])) == expected_position
        and tuple(map(int, baseline.groups()[:3])) == expected_position
        and int(baseline.group(4)) == int(intent.group(9))
        and baseline.group(5).lower() == expected_player
        and int(armed.group(1)) == int(intent.group(1))
        and int(armed.group(2)) == int(intent.group(3))
        and int(armed.group(3)) == int(snapshot.group(5))
        and tuple(map(int, armed.groups()[3:6])) == expected_position
    )
    if force_failure:
        failure_rows = _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ")
        failure_readback_rows = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED "
        )
        identity_matches = identity_matches and (
            int(intent.group(1)) == int(snapshot.group(4))
            and int(intent.group(3)) == int(commit.group(3)) == int(callback.group(3))
            and intent.group(4) == commit.group(4) == callback.group(4)
            and failure_rows == ["RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=playerdata-file"]
            and failure_readback_rows == [
                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED "
                f"uuid={expected_player} error=java.io.IOException"
            ]
        )
        boundary_order = (
            PLAYER_ACTION_BASELINE_PREPARED,
            PLAYER_ACTION_DURABLE_INTENT,
            PLAYER_ACTION_DURABILITY_GATE_ARMED,
            INVENTORY_CALLBACK_COMMITTED,
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
            PLAYER_ACTION_WORLD_CHANGE,
            PLAYER_ACTION_DURABLE_COMMIT_STAGED,
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ",
            "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED ",
        )
    elif receipt_rejection:
        injection_rows = _marker_lines(
            runtime_output, "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION_INJECTED "
        )
        rejection_rows = _marker_lines(
            runtime_output, "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION observed=true "
        )
        failure_readback_rows = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED "
        )
        identity_matches = identity_matches and (
            int(intent.group(1)) == int(snapshot.group(4))
            and int(intent.group(3)) == int(commit.group(3)) == int(callback.group(3))
            and intent.group(4) == commit.group(4) == callback.group(4)
            and injection_rows == [
                "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION_INJECTED "
                f"sequence={snapshot.group(4)} expected_operation_sequence={callback.group(3)} "
                f"received_operation_sequence={int(callback.group(3)) + 1} mutation=operation-sequence"
            ]
            and rejection_rows == [
                "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION observed=true "
                "error=M3 playerdata readback receipt rejected: InvalidPlayerDataReadbackReceipt"
            ]
            and failure_readback_rows == [
                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED "
                f"uuid={expected_player} error=java.lang.IllegalStateException"
            ]
        )
        boundary_order = (
            PLAYER_ACTION_BASELINE_PREPARED,
            PLAYER_ACTION_DURABLE_INTENT,
            PLAYER_ACTION_DURABILITY_GATE_ARMED,
            INVENTORY_CALLBACK_COMMITTED,
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
            PLAYER_ACTION_WORLD_CHANGE,
            PLAYER_ACTION_DURABLE_COMMIT_STAGED,
            "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION_INJECTED ",
            "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION observed=true ",
            "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED ",
            "RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_FAILED_CLOSED ",
        )
    elif region_force_failure_boundary is not None:
        failure_boundary = region_force_failure_boundary.removeprefix("region-")
        chunk_x = expected_position[0] >> 4
        chunk_z = expected_position[2] >> 4
        queued_region_io = _marker_lines(runtime_output, "RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED ")
        queued = re.fullmatch(
            r"RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED revision=(\d+) "
            r"chunk_x=(-?\d+) chunk_z=(-?\d+) region_file=(\S+) "
            r"force_and_readback_worker=true server_thread_wait=false digest=([0-9a-f]{64})",
            queued_region_io[0] if len(queued_region_io) == 1 else "",
        )
        injected = _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ")
        force_failed = _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILED ")
        failure_latched = _marker_lines(runtime_output, "RS_FABRIC_M3_REGION_WRITE_FAILURE_LATCHED ")
        region_failures = _marker_lines(runtime_output, "RS_FABRIC_M3_REGION_DURABILITY_FAILED ")
        expected_runtime_failure = (
            "RS_FABRIC_M3_REGION_DURABILITY_FAILED "
            f"chunk_x={chunk_x} chunk_z={chunk_z} error=java.lang.IllegalStateException "
            "message=M3 asynchronous region force/readback failed "
            f"cause=java.io.IOException:injected M3 durability force failure at {region_force_failure_boundary} "
            "durable_receipt=false restart_reconciliation_required=true"
        )
        identity_matches = identity_matches and (
            playerdata is not None
            and rust_playerdata is not None
            and crash is None
            and queued is not None
            and queued.group(1) == intent.group(2)
            and tuple(map(int, queued.groups()[1:3])) == (chunk_x, chunk_z)
            and queued.group(4) == f"r.{chunk_x >> 5}.{chunk_z >> 5}.mca"
            and queued.group(5) == intent.group(10)
            and int(intent.group(1)) == int(snapshot.group(4)) == int(playerdata.group(7))
            and int(intent.group(3)) == int(commit.group(3)) == int(callback.group(3)) == int(playerdata.group(3))
            and intent.group(4) == commit.group(4) == callback.group(4) == playerdata.group(4)
            and playerdata.group(1).lower() == expected_world
            and playerdata.group(2).lower() == snapshot.group(2).lower()
            and int(playerdata.group(5)) == int(snapshot.group(5))
            and playerdata.group(6).lower() == expected_player
            and int(rust_playerdata.group(1)) == int(playerdata.group(7))
            and int(rust_playerdata.group(2)) == int(playerdata.group(3))
            and int(rust_playerdata.group(3)) == int(playerdata.group(5))
            and rust_playerdata.group(4).lower() == expected_player
            and int(rust_playerdata.group(5)) == int(playerdata.group(8)) > 0
            and rust_playerdata.group(6) == playerdata.group(9)
            and injected == [
                "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED "
                f"artifact=region boundary={failure_boundary}"
            ]
            and force_failed == [
                "RS_FABRIC_M3_DURABILITY_FORCE_FAILED "
                f"artifact=region boundary={failure_boundary} error=java.io.IOException"
            ]
            and failure_latched == [
                "RS_FABRIC_M3_REGION_WRITE_FAILURE_LATCHED "
                f"revision={intent.group(2)} chunk_x={chunk_x} chunk_z={chunk_z} "
                "error=java.lang.IllegalStateException"
            ]
            and region_failures == [expected_runtime_failure]
            and len(_marker_lines(runtime_output, "RS_FABRIC_M3_REGION_FORCE_FAILURE_EXPECTED ")) == 1
            and not any(
                _marker_lines(runtime_output, marker)
                for marker in (
                    "RS_FABRIC_M3_REGION_WRITE_COMPLETED ",
                    "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ",
                    WORLD_DURABLE_RECEIPT,
                    WORLD_COMMIT_DURABLE_ACCEPTED,
                    WORLD_DURABLE_RECEIPT_SCOPE,
                    PLAYER_ACTION_DURABILITY_GATE_RELEASED,
                    PLAYER_ACTION_RECEIPTS_ACCEPTED,
                )
            )
        )
        boundary_order = (
            PLAYER_ACTION_BASELINE_PREPARED,
            PLAYER_ACTION_DURABLE_INTENT,
            PLAYER_ACTION_DURABILITY_GATE_ARMED,
            INVENTORY_CALLBACK_COMMITTED,
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
            PLAYER_ACTION_WORLD_CHANGE,
            PLAYER_ACTION_DURABLE_COMMIT_STAGED,
            "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
            "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ",
            "RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED ",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILED ",
            "RS_FABRIC_M3_REGION_WRITE_FAILURE_LATCHED ",
            "RS_FABRIC_M3_REGION_DURABILITY_FAILED ",
        )
    elif participant_force_failure_boundary is not None:
        failure_boundary = participant_force_failure_boundary.removeprefix("participant-")
        chunk_x, chunk_z = expected_position[0] >> 4, expected_position[2] >> 4
        region_queues = _marker_lines(runtime_output, "RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED ")
        region_queue = re.fullmatch(
            r"RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED revision=(\d+) "
            r"chunk_x=(-?\d+) chunk_z=(-?\d+) region_file=(\S+) "
            r"force_and_readback_worker=true server_thread_wait=false digest=([0-9a-f]{64})",
            region_queues[0] if len(region_queues) == 1 else "",
        )
        region_forced = re.fullmatch(
            r"RS_FABRIC_M3_REGION_WRITE_FORCED revision=(\d+) chunk_x=(-?\d+) chunk_z=(-?\d+) "
            r"file_force=true directory_force=true exact_chunk_readback=true "
            r"force_and_readback_worker=true server_thread_wait=false digest=([0-9a-f]{64})",
            one("RS_FABRIC_M3_REGION_WRITE_FORCED ", "forced exact region artifact"),
        )
        participant_queues = _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED ")
        participant_queue = re.fullmatch(
            r"RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED sequence=(\d+) revision=(\d+) "
            r"participant_file=(\S+) candidate_bytes=(\d+) candidate_write_force_readback_worker=true "
            r"atomic_publish_after_candidate_force=true canonical_wal_preserved=true "
            r"server_thread_wait=false receipt_deferred=true",
            participant_queues[0] if len(participant_queues) == 1 else "",
        )
        prepared_candidate = _verify_participant_candidate_prepared(
            runtime_output,
            intent.group(2),
            int(intent.group(6)) >> 4,
            int(intent.group(8)) >> 4,
            intent.group(10),
        )
        participant_failure = re.fullmatch(
            r"RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED revision=(\d+) "
            r"error=java\.lang\.IllegalStateException message=M3 participant force/readback worker failed "
            r"durable_receipt=false restart_reconciliation_required=true",
            one("RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED ", "exact participant force failure"),
        )
        failure_latch = one(
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED ", "permanent participant failure latch"
        )
        expected_stop = _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED ")
        expected = re.fullmatch(
            r"RS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED generation=(\d+) "
            r"world_snapshot_sequence=(\d+) accepted_action_receipts=1 rust_grants=(\d+) "
            r"java_acks=\3 durable_receipt=false packet_gate_released=false",
            expected_stop[0] if len(expected_stop) == 1 else "",
        )
        retry_blocked = _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_RETRY_BLOCKED ")
        retry_matches = all(
            (match := re.fullmatch(
                r"RS_FABRIC_M3_PARTICIPANT_DURABILITY_RETRY_BLOCKED revision=(\d+) "
                r"durable_receipt=false tick_fence_held=true restart_reconciliation_required=true",
                line,
            )) is not None and match.group(1) == intent.group(2)
            for line in retry_blocked
        )
        identity_matches = identity_matches and (
            playerdata is not None
            and rust_playerdata is not None
            and crash is None
            and region_queue is not None
            and (region_queue.group(1), region_queue.group(2), region_queue.group(3))
            == (intent.group(2), str(chunk_x), str(chunk_z))
            and region_queue.group(4) == f"r.{chunk_x >> 5}.{chunk_z >> 5}.mca"
            and region_queue.group(5) == intent.group(10)
            and region_forced is not None
            and tuple(region_forced.groups()[:4])
            == (intent.group(2), str(chunk_x), str(chunk_z), region_queue.group(5))
            and len(_marker_lines(runtime_output, "RS_FABRIC_M3_REGION_WRITE_COMPLETED ")) == 1
            and len(participant_queues) == 1
            and participant_queue is not None
            and (participant_queue.group(1), participant_queue.group(2))
            == (snapshot.group(4), intent.group(2))
            and participant_queue.group(3) == "rsfabric_m3_world_commit.dat"
            and 1 <= int(participant_queue.group(4)) <= 65536
            and prepared_candidate is not None
            and participant_failure is not None
            and participant_failure.group(1) == intent.group(2)
            and failure_latch == (
                "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED "
                f"revision={intent.group(2)} tick_fence_held=true receipt_retry_blocked=true "
                "restart_reconciliation_required=true"
            )
            and retry_matches
            and _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ")
            == [injected_failure]
            and _marker_lines(runtime_output, "RS_FABRIC_M3_DURABILITY_FORCE_FAILED ")
            == [
                "RS_FABRIC_M3_DURABILITY_FORCE_FAILED "
                f"artifact=participant boundary={force_failed_boundary} error=java.io.IOException"
            ]
            and _marker_lines(runtime_output, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED ")
            == expected_publication_failure
            and expected is not None
            and (expected.group(1), expected.group(2)) == (snapshot.group(5), snapshot.group(4))
            and int(expected.group(3)) >= 40
            and int(intent.group(1)) == int(snapshot.group(4)) == int(playerdata.group(7))
            and int(intent.group(3)) == int(commit.group(3)) == int(callback.group(3)) == int(playerdata.group(3))
            and intent.group(4) == commit.group(4) == callback.group(4) == playerdata.group(4)
            and playerdata.group(1).lower() == expected_world
            and playerdata.group(2).lower() == snapshot.group(2).lower()
            and int(playerdata.group(5)) == int(snapshot.group(5))
            and playerdata.group(6).lower() == expected_player
            and int(rust_playerdata.group(1)) == int(playerdata.group(7))
            and int(rust_playerdata.group(2)) == int(playerdata.group(3))
            and int(rust_playerdata.group(3)) == int(playerdata.group(5))
            and rust_playerdata.group(4).lower() == expected_player
            and int(rust_playerdata.group(5)) == int(playerdata.group(8)) > 0
            and rust_playerdata.group(6) == playerdata.group(9)
            and not any(
                _marker_lines(runtime_output, marker)
                for marker in (
                    M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED,
                    "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ",
                    WORLD_DURABLE_RECEIPT,
                    WORLD_COMMIT_DURABLE_ACCEPTED,
                    WORLD_DURABLE_RECEIPT_SCOPE,
                    PLAYER_ACTION_DURABILITY_GATE_RELEASED,
                    PLAYER_ACTION_RECEIPTS_ACCEPTED,
                )
            )
        )
        boundary_order = (
            PLAYER_ACTION_BASELINE_PREPARED,
            PLAYER_ACTION_DURABLE_INTENT,
            PLAYER_ACTION_DURABILITY_GATE_ARMED,
            INVENTORY_CALLBACK_COMMITTED,
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
            PLAYER_ACTION_WORLD_CHANGE,
            PLAYER_ACTION_DURABLE_COMMIT_STAGED,
            "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
            "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ",
            "RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED ",
            "RS_FABRIC_M3_REGION_WRITE_FORCED ",
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED ",
            "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED ",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED ",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED ",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILED ",
            *(
                ("RS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED ",)
                if failure_boundary == "published-directory"
                else ()
            ),
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED ",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED ",
        )
    else:
        identity_matches = identity_matches and (
            int(intent.group(1)) == int(snapshot.group(4)) == int(playerdata.group(7)) == int(crash.group(1))
            and int(intent.group(3)) == int(commit.group(3)) == int(callback.group(3)) == int(playerdata.group(3)) == int(crash.group(2))
            and intent.group(4) == commit.group(4) == callback.group(4) == playerdata.group(4)
            and playerdata.group(1).lower() == expected_world
            and playerdata.group(2).lower() == snapshot.group(2).lower()
            and int(playerdata.group(5)) == int(snapshot.group(5))
            and playerdata.group(6).lower() == expected_player
            and int(rust_playerdata.group(1)) == int(playerdata.group(7))
            and int(rust_playerdata.group(2)) == int(playerdata.group(3))
            and int(rust_playerdata.group(3)) == int(playerdata.group(5))
            and rust_playerdata.group(4).lower() == expected_player
            and int(rust_playerdata.group(5)) == int(playerdata.group(8)) > 0
            and rust_playerdata.group(6) == playerdata.group(9)
        )
        boundary_order = (
            PLAYER_ACTION_BASELINE_PREPARED,
            PLAYER_ACTION_DURABLE_INTENT,
            PLAYER_ACTION_DURABILITY_GATE_ARMED,
            INVENTORY_CALLBACK_COMMITTED,
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
            PLAYER_ACTION_WORLD_CHANGE,
            PLAYER_ACTION_DURABLE_COMMIT_STAGED,
            "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
            "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ",
            "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED ",
        )
    if (
        force_failure
        or receipt_rejection
        or region_force_failure_boundary is not None
        or participant_force_failure_boundary is not None
    ):
        identity_matches = identity_matches and (
            not any(
                _marker_lines(runtime_output, marker)
                for marker in (
                    WORLD_DURABLE_RECEIPT,
                    WORLD_COMMIT_DURABLE_ACCEPTED,
                    WORLD_DURABLE_RECEIPT_SCOPE,
                    PLAYER_ACTION_DURABILITY_GATE_RELEASED,
                    PLAYER_ACTION_RECEIPTS_ACCEPTED,
                    "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED ",
                )
            )
        )
    if not identity_matches or any(
        runtime_output.index(left) >= runtime_output.index(right)
        for left, right in zip(boundary_order, boundary_order[1:])
    ):
        raise RuntimeError("offline action and playerdata force boundary do not share one exact identity")

    action_evidence.update({
        "playerUuidSha256": hashlib.sha256(expected_player.encode("ascii")).hexdigest(),
        "initialGlassStateId": int(baseline.group(4)),
        "beforeBlock": "minecraft:glass",
        "beforeStateId": int(baseline.group(4)),
        "afterBlock": "minecraft:air",
        "afterStateId": 0,
        "expectedFaultBoundary": (
            f"{participant_force_failure_boundary}-force-failure" if participant_force_failure_boundary
            else f"{region_force_failure_boundary}-force-failure" if region_force_failure_boundary
            else "playerdata-readback-receipt-rejection" if receipt_rejection
            else "playerdata-file-force-failure" if force_failure
            else "playerdata-force-before-region-force"
        ),
        "acceptedActionReceiptCount": 1,
        "nonDurableActionWorldSnapshotAccepted": True,
        "playerDataParticipantReceiptAccepted": (
            region_force_failure_boundary is not None or participant_force_failure_boundary is not None
        ),
        "durableWorldCommitReceiptAccepted": False,
        "durableReceipt": False,
        "forcedPlayerDataReadback": not force_failure,
        "regionFileForce": region_force_failure_boundary == "region-directory" or participant_force_failure_boundary is not None,
        "regionDirectoryForce": participant_force_failure_boundary is not None,
        "processExitCode": process_exit_code,
        "packetGateReleased": False,
        "durableIntent": {
            "sequence": int(intent.group(1)),
            "revision": int(intent.group(2)),
            "operationSequence": int(intent.group(3)),
            "actionIdempotencyKey": intent.group(4),
            "tickIdempotencyKey": intent.group(5),
            "dimension": "minecraft:overworld",
            "position": list(expected_position),
            "beforeBlock": "minecraft:glass",
            "beforeStateId": int(intent.group(9)),
            "afterBlock": "minecraft:air",
            "afterStateId": 0,
            "digest": intent.group(10),
        },
        "participantFinalDurability": (
            {
                "candidatePublished": participant_force_failure_boundary == "participant-published-directory",
                "stagingFileForce": participant_force_failure_boundary != "participant-file",
                "stagingDirectoryForce": participant_force_failure_boundary == "participant-published-directory",
                "canonicalDirectoryForce": False,
                "canonicalPathReadback": False,
            }
            if participant_force_failure_boundary is not None
            else None
        ),
    })
    action_evidence["inventoryCallback"].update({
        "playerUuid": expected_player,
        "expectedInventoryPacketId": int(mod.group(2)),
        "expectedInventoryItemId": int(mod.group(1)),
        "clientObservedInActionSession": False,
        "playerDataFileReadback": (
            {
                "normalSaveReadback": True,
                "fileBytes": int(playerdata.group(8)),
                "sha256": playerdata.group(9),
                "fileForce": True,
                "directoryForce": True,
                "rustReceiptAccepted": True,
            } if not force_failure and not receipt_rejection else {
                "normalSaveReadback": False,
                "playerDataReadbackAttempted": False,
                "playerUuidMatch": None,
                "inventoryEntries": None,
                "fileForce": False,
                "directoryForce": False,
                "rustReceiptAccepted": False,
                "failureInjectedAt": "playerdata-file",
                "readbackFailure": "java.io.IOException",
            } if force_failure else {
                "normalSaveReadback": True,
                "playerDataReadbackAttempted": True,
                "playerUuidMatch": True,
                "inventoryEntries": 1,
                "fileForce": True,
                "directoryForce": True,
                "rustReceiptAccepted": False,
                "rustReceiptRejected": "InvalidPlayerDataReadbackReceipt",
            }
        ),
    })
    action_evidence["durableCommit"] = {
        "durableReceipt": False,
        "forcedPlayerDataReadback": not force_failure,
        "regionFileForce": region_force_failure_boundary == "region-directory" or participant_force_failure_boundary is not None,
        "regionDirectoryForce": participant_force_failure_boundary is not None,
        "packetGateReleased": False,
        "processExitCode": process_exit_code,
        "expectedFaultBoundary": action_evidence["expectedFaultBoundary"],
        "durableIntent": action_evidence["durableIntent"],
    }
    return action_evidence


def verify_offline_durable_inventory_crash_client_report(
    client_report, action_evidence, *, client_initiated_disconnect=False
):
    login = client_report.get("login") if isinstance(client_report, dict) else None
    action = login.get("playerAction") if isinstance(login, dict) else None
    protocol = (
        client_report.get("status", {}).get("version", {}).get("protocol")
        if isinstance(client_report, dict)
        else None
    )
    if protocol != 763 or not isinstance(action, dict):
        raise RuntimeError(
            "playerdata-force-before-region crash client report has no player action result"
        )
    inventory_updates = login.get("inventoryUpdates") if isinstance(login, dict) else None
    if not isinstance(inventory_updates, list) or inventory_updates:
        raise RuntimeError(
            "playerdata-force-before-region crash client report observed an inventory packet"
        )
    receipt = re.fullmatch(
        r"v1:(\d+):([^:]+):(\d+):(\d+):minecraft:glass:(\d+)",
        action_evidence.get("worldReceipt", ""),
    )
    start_sequence = action.get("startSequence")
    stop_sequence = action.get("stopSequence")
    acknowledged_sequences = action.get("acknowledgedSequences")
    client_disconnect = action_evidence.get("clientDisconnect")
    if (
        receipt is None
        or type(start_sequence) is not int
        or type(stop_sequence) is not int
        or type(acknowledged_sequences) is not list
        or start_sequence != int(receipt.group(3))
        or stop_sequence != int(receipt.group(4))
        or start_sequence == stop_sequence
        or acknowledged_sequences != [start_sequence]
        or not isinstance(client_disconnect, dict)
        or client_disconnect.get("startAcknowledged") is not True
        or client_disconnect.get("stopAcknowledged") is not False
    ):
        raise RuntimeError(
            "playerdata-force-before-region crash client acknowledged STOP or sequences differ from the action receipt"
        )
    initial_updates = action.get("initialBlockUpdates")
    if not isinstance(initial_updates, list) or not any(
        isinstance(update, dict)
        and update.get("position") == action_evidence["position"]
        and update.get("stateId") == action_evidence["initialGlassStateId"]
        for update in initial_updates
    ):
        raise RuntimeError(
            "playerdata-force-before-region crash client report lacks the exact initial Glass update"
        )
    if (
        action.get("abruptDisconnect") is not True
        or (client_initiated_disconnect and action.get("clientInitiatedDisconnect") is not True)
        or action.get("glassUpdateObserved") is not True
        or action.get("finalStateId") is not None
        or action.get("expectedFinalStateId") != 0
        or action.get("postStopBlockUpdates") != []
        or action.get("inventoryUpdates", []) != []
        or action.get("stopSent") is not True
        or action.get("unpairedAbortSent") is not True
        or action.get("expectedInitialStateId") != action_evidence["initialGlassStateId"]
        or action.get("position") != action_evidence["position"]
        or not isinstance(action.get("packetsObserved"), int)
        or action["packetsObserved"] < 0
    ):
        raise RuntimeError(
            "playerdata-force-before-region crash client observed a post-gate state update or malformed disconnect"
        )
    return {
        "abruptDisconnect": True,
        "clientInitiated": client_initiated_disconnect,
        "position": action["position"],
        "initialGlassStateId": action["expectedInitialStateId"],
        "startSequence": start_sequence,
        "stopSequence": stop_sequence,
        "acknowledgedSequences": acknowledged_sequences,
        "startAcknowledged": True,
        "stopAcknowledged": False,
        "postStopBlockUpdates": 0,
        "inventoryPackets": 0,
        "packetsObservedBeforeDisconnect": action["packetsObserved"],
    }


def verify_playerdata_force_delay(runtime_output, expected_delay_millis):
    if expected_delay_millis is None:
        return None
    if not re.fullmatch(r"[1-9][0-9]*", expected_delay_millis):
        raise RuntimeError("playerdata force delay must use canonical positive milliseconds")
    delay_millis = int(expected_delay_millis)
    if delay_millis > 120_000:
        raise RuntimeError("playerdata force delay exceeds the bounded 120000 millisecond limit")

    def one(marker, label):
        rows = _marker_lines(runtime_output, marker)
        if len(rows) != 1:
            raise RuntimeError(f"playerdata force delay requires exactly one {label}; got {len(rows)}")
        return rows[0]

    queued = re.fullmatch(
        r"RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_QUEUED sequence=(\d+) operation_sequence=(\d+) "
        r"server_thread_wait=false bounded_executor=true world_save_deferred=true",
        one("RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_QUEUED ", "bounded async enqueue"),
    )
    started = re.fullmatch(
        r"RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_STARTED boundary=playerdata-file delay_ms=(\d+) "
        r"thread=rsfabric-m3-playerdata-readback",
        one("RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_STARTED ", "worker-thread delay start"),
    )
    completed = re.fullmatch(
        r"RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED boundary=playerdata-file elapsed_ms=(\d+) "
        r"thread=rsfabric-m3-playerdata-readback",
        one("RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED ", "worker-thread delay completion"),
    )
    deferred = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_SAVE_DEFERRED_FOR_PLAYERDATA sequence=(\d+) "
        r"operation_sequence=(\d+) reason=playerdata-force-readback-pending",
        one("RS_FABRIC_M3_WORLD_SAVE_DEFERRED_FOR_PLAYERDATA ", "post-ack world-save deferral"),
    )
    tick_fences = [
        line for line in _marker_lines(runtime_output, "RS_FABRIC_M3_TICK_DEFERRED ")
        if re.fullmatch(
            r"RS_FABRIC_M3_TICK_DEFERRED reason=durable-commit-io-pending "
            r"region_write_pending=(?:true|false) playerdata_readback_pending=true revision=\d+",
            line,
        )
    ]
    keepalives = _marker_lines(runtime_output, "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT ")
    if (
        queued is None
        or started is None
        or completed is None
        or deferred is None
        or int(started.group(1)) != delay_millis
        or int(completed.group(1)) < delay_millis
        or int(queued.group(1)) != int(deferred.group(1))
        or int(queued.group(2)) != int(deferred.group(2))
        or not tick_fences
        or not keepalives
    ):
        raise RuntimeError(
            "playerdata force delay did not keep I/O off the server thread while deferring world save and servicing keepalives"
        )
    return {
        "delayMillis": delay_millis,
        "elapsedMillis": int(completed.group(1)),
        "workerThread": "rsfabric-m3-playerdata-readback",
        "serverThreadWait": False,
        "worldSaveDeferred": True,
        "tickDeferred": True,
        "keepAlivePacketsSent": len(keepalives),
    }


def verify_offline_durable_inventory_callback(
    runtime_output, action_evidence, *, playerdata_force_delay_millis=None
):
    """Require one loopback action, its exact inventory save, and a scoped durable receipt."""
    callback_evidence = action_evidence.get("inventoryCallback")
    if not isinstance(callback_evidence, dict) or action_evidence.get("acceptedReceiptCount") != 1:
        raise RuntimeError("offline durable profile requires the exact preceding Fabric inventory callback")

    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    runtime_profile = next(
        (line for line in runtime_output.splitlines()
         if line.startswith("RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED ")),
        "",
    )
    auth_mode_rows = _marker_lines(runtime_output, ONLINE_AUTH_MODE)
    auth_mode = re.fullmatch(
        r"RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile=OfflineDurableInventoryCallback "
        r"mode=OFFLINE bind=(127\.0\.0\.1:\d+) proxy_ip_validation=false",
        auth_mode_rows[0] if len(auth_mode_rows) == 1 else "",
    )
    transport_rows = _marker_lines(
        runtime_output, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING "
    )
    transport_identity = (
        transport_rows[0].split()[:4]
        if len(transport_rows) == 1
        else []
    )
    if (
        "profile=offline-durable-fabric-inventory-callback-with-rust-receipt" not in runtime_profile
        or auth_mode is None
        or transport_identity
        != [
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING",
            f"address={auth_mode.group(1) if auth_mode is not None else ''}",
            "protocol=763",
            "authentication=valence",
        ]
    ):
        raise RuntimeError("offline durable callback did not use its explicit loopback profile")

    def one(marker, label):
        rows = _marker_lines(runtime_output, marker)
        if len(rows) != 1:
            raise RuntimeError(f"offline durable callback requires exactly one {label}; got {len(rows)}")
        return rows[0]

    capability = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY)
        + r"java_policy_enabled=true recovery_only=false",
        one(PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY, "durable capability marker"),
    )
    baseline = re.fullmatch(
        re.escape(PLAYER_ACTION_BASELINE_PREPARED)
        + rf"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:glass state_id=(\d+) "
        + rf"region_file_force=true region_directory_force=true region_readback=true "
        + rf"pre_mutation=true exact_player=true player_uuid=({uuid_pattern})",
        one(PLAYER_ACTION_BASELINE_PREPARED, "forced exact-player Glass baseline"),
    )
    intent = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABLE_INTENT)
        + r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
        + r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        + r"revision_authority=rust participant_readback=true file_force=true directory_force=true "
        + r"chunk_save_held_until_ack=true before_vanilla_write=true digest=([0-9a-f]{64})",
        one(PLAYER_ACTION_DURABLE_INTENT, "forced durable intent"),
    )
    armed = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABILITY_GATE_ARMED)
        + r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
        + r"position=(-?\d+),(-?\d+),(-?\d+)",
        one(PLAYER_ACTION_DURABILITY_GATE_ARMED, "packet durability gate"),
    )
    callback = re.fullmatch(
        re.escape(INVENTORY_CALLBACK_COMMITTED)
        + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) operation_sequence=(\d+) "
        + rf"idempotency_key=({uuid_pattern}) generation=(\d+) uuid=({uuid_pattern}) "
        + r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        + r"domain=player_inventory slot=0 before=minecraft:air:0 after=minecraft:diamond:1 "
        + r"inventory_packet_id=(\d+) item_id=(\d+) callback_mod=rsfabric_m3_inventory_probe "
        + r"server_thread=true exact_player=true exact_world=true other_slots_unchanged=true",
        one(INVENTORY_CALLBACK_COMMITTED, "single exact-player inventory callback"),
    )
    action_commit = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id=({uuid_pattern}) "
        + rf"epoch=({uuid_pattern}) operation_sequence=(\d+) idempotency_key=({uuid_pattern}) "
        + rf"generation=(\d+) uuid=({uuid_pattern}) dimension=minecraft:overworld "
        + rf"position={M3_BLOCK_POSITION_MARKER_PATTERN}\{{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}} "
        + r"expected=minecraft:glass result=minecraft:air state_id=0 "
        + r"vanilla_handler=true server_thread=true durable=false",
        one("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ", "Java block action commit"),
    )
    snapshot = re.fullmatch(
        re.escape(PLAYER_ACTION_WORLD_SNAPSHOT)
        + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) idempotency_key=({uuid_pattern}) "
        + rf"sequence=(\d+) generation=(\d+) player_uuid=({uuid_pattern}) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"block=minecraft:air state_id=0 action_receipt=v1:([^ ]+) "
        + r"inventory_callback_receipt=v1:([^ ]+)",
        one(PLAYER_ACTION_WORLD_SNAPSHOT, "Rust world and inventory snapshot"),
    )
    staged = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        + r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
        + r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        + r"rust_accepted=true intent_forced_before_mutation=true chunk_save_held_until_ack=true "
        + r"durable=false digest=([0-9a-f]{64})",
        one(PLAYER_ACTION_DURABLE_COMMIT_STAGED, "staged durable commit"),
    )
    accepted = re.fullmatch(
        re.escape(WORLD_COMMIT_DURABLE_ACCEPTED)
        + r"sequence=(\d+) revision=(\d+) durable_revision=(\d+)",
        one(WORLD_COMMIT_DURABLE_ACCEPTED, "Rust durable acceptance"),
    )
    scope = re.fullmatch(
        re.escape(WORLD_DURABLE_RECEIPT_SCOPE)
        + r"sequence=(\d+) revision=(\d+) receipt_scope=exact_participant_artifacts "
        + r"completion_scope=dimension_storage_io_barrier whole_world_flush_required=false global_flush=false "
        + r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        + r"participant_and_region_forced=true playerdata_forced_if_transition=true "
        + r"persisted_state_readback=true",
        one(WORLD_DURABLE_RECEIPT_SCOPE, "scoped durability evidence"),
    )
    durable_receipt = re.fullmatch(
        re.escape(WORLD_DURABLE_RECEIPT)
        + rf"world_id=({uuid_pattern}) sequence=(\d+) revision=(\d+) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"after=minecraft:air after_state_id=0 global_flush=false "
        + r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        + r"participant_readback=true participant_wal_cleared=true participant_file_force=true "
        + r"participant_directory_force=true region_file_force=true region_directory_force=true "
        + r"receipt_participant_file_force=true receipt_participant_directory_force=true "
        + r"receipt_region_file_force=true receipt_region_directory_force=true "
        + r"chunk_clean_at_region_save=true digest=([0-9a-f]{64}) durable=true",
        one(WORLD_DURABLE_RECEIPT, "scoped durable world receipt"),
    )
    release = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        + r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
        + r"position=(-?\d+),(-?\d+),(-?\d+) durable_receipt=true",
        one(PLAYER_ACTION_DURABILITY_GATE_RELEASED, "post-receipt FIFO gate release"),
    )
    summaries = [
        line for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ")
    ]
    callback_summaries = [
        line for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ")
    ]
    mod = re.fullmatch(
        re.escape(INVENTORY_CALLBACK_MOD_LOADED)
        + r"enabled=true callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        + r"domain=player_inventory slot=0 item_id=(\d+) inventory_packet_id=(\d+) off_thread_fault=false",
        one(INVENTORY_CALLBACK_MOD_LOADED, "registered inventory callback Mod"),
    )
    persistence = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=fabric-callback "
        + rf"uuid=({uuid_pattern}) packet_id=(\d+) inventory_slot=0 screen_slot=36 "
        + r"item=minecraft:diamond item_id=(\d+) count=1 empty_other_slots=true exact_player=true",
        one("RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER ", "exact callback inventory state"),
    )
    playerdata = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK "
        + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) operation_sequence=(\d+) "
        + rf"idempotency_key=({uuid_pattern}) generation=(\d+) uuid=({uuid_pattern}) "
        + r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after slot=0 "
        + r"before=minecraft:air:0 after=minecraft:diamond:1 entries=1 playerdata_uuid_match=true "
        + r"normal_save_readback=true file_force=true directory_force=true "
        + r"rust_receipt_accepted=true sequence=(\d+) file_bytes=(\d+) sha256=([0-9a-f]{64})",
        one("RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ", "forced playerdata readback"),
    )
    rust_playerdata = re.fullmatch(
        r"RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED sequence=(\d+) "
        + r"operation_sequence=(\d+) generation=(\d+) player_uuid=([^ ]+) "
        + r"file_bytes=(\d+) sha256=([0-9a-f]{64}) file_force=true "
        + r"directory_force=true exact_readback=true",
        one("RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ", "Rust playerdata acceptance"),
    )
    duplicate_player_save = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_SAVE_DUPLICATE_SUPPRESSED scope=single:({uuid_pattern}) "
        r"reason=exact-playerdata-file-readback-owned",
        one("RS_FABRIC_M3_PLAYER_SAVE_DUPLICATE_SUPPRESSED ", "post-force playerdata save suppression"),
    )

    parsed = (capability, baseline, intent, armed, callback, action_commit, snapshot, staged,
              accepted, scope, durable_receipt, release, mod, persistence, playerdata, rust_playerdata,
              duplicate_player_save)
    action_generation = action_evidence.get(
        "actionGeneration", action_evidence["sessionGenerations"][0]
    )
    if type(action_generation) is not int or action_generation <= 0:
        raise RuntimeError("offline durable callback action has no exact positive Rust session generation")
    if any(item is None for item in parsed) or summaries != [
        f"RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation={action_generation} start_packets=1 stop_packets=1 "
        "world_change=true action_transaction_committed=true"
    ] or callback_summaries != [
        "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false"
    ]:
        raise RuntimeError("offline durable inventory action contains a malformed or duplicate receipt")

    expected_uuid = str(action_evidence["playerUuid"]).lower()
    expected_world = str(action_evidence["worldId"]).lower()
    expected_position = tuple(action_evidence["position"])
    session_identities = action_evidence.get("sessionIdentities")
    if session_identities is None:
        session_player_uuids = {expected_uuid}
    elif not isinstance(session_identities, list) or not session_identities:
        raise RuntimeError("offline durable callback action lacks exact completed-session identities")
    else:
        session_player_uuids = set()
        for identity in session_identities:
            if (
                not isinstance(identity, dict)
                or type(identity.get("generation")) is not int
                or identity["generation"] <= 0
                or not isinstance(identity.get("uuid"), str)
                or re.fullmatch(uuid_pattern, identity["uuid"]) is None
                or not isinstance(identity.get("username"), str)
            ):
                raise RuntimeError("offline durable callback action contains a malformed session identity")
            session_player_uuids.add(identity["uuid"].lower())
    action_receipt = re.fullmatch(r"(\d+):([^:]+):(\d+):(\d+):minecraft:glass:(\d+)", snapshot.group(10))
    expected_inventory_receipt = (
        "rsfabric_m3_inventory_probe:player_block_break_after:player_inventory:0:"
        "minecraft:air:0:minecraft:diamond:1"
    )
    try:
        action_key = str(uuid.UUID(action_commit.group(4)))
        snapshot_key = str(uuid.UUID(snapshot.group(3)))
        callback_key = str(uuid.UUID(callback.group(4)))
    except ValueError as error:
        raise RuntimeError("offline durable action identity contains a malformed idempotency key") from error

    expected_coordinates = tuple(map(int, snapshot.groups()[6:9]))
    world_action_matches = (
        snapshot.group(1).lower() == action_commit.group(1).lower() == callback.group(1).lower() == expected_world
        and snapshot.group(2).lower() == action_commit.group(2).lower() == callback.group(2).lower()
        and snapshot.group(6).lower() == action_commit.group(6).lower() == callback.group(6).lower() == expected_uuid
        and int(snapshot.group(5)) == int(action_commit.group(5)) == int(callback.group(5)) == action_generation
        and expected_coordinates == expected_position
        and tuple(map(int, action_commit.groups()[6:9])) == expected_position
        and int(callback.group(3)) == int(action_commit.group(3))
        and int(callback.group(7)) == int(mod.group(2)) == int(persistence.group(2))
        and int(callback.group(8)) == int(mod.group(1)) == int(persistence.group(3))
        and action_receipt is not None
        and action_receipt.group(2) == callback_key == action_key
        and callback_key == str(uuid.UUID(action_commit.group(4)))
        and action_receipt.group(1) == action_commit.group(3)
        and int(action_receipt.group(5)) == int(baseline.group(4))
        and int(action_receipt.group(3)) < int(action_receipt.group(4))
        and snapshot.group(11) == expected_inventory_receipt
        and tuple(map(int, intent.groups()[5:8])) == expected_position
        and tuple(map(int, baseline.groups()[:3])) == expected_position
        and baseline.group(5).lower() in session_player_uuids
        and int(intent.group(9)) == int(baseline.group(4))
        and int(intent.group(1)) == int(snapshot.group(4)) == int(playerdata.group(7))
        and int(intent.group(3)) == int(action_commit.group(3)) == int(callback.group(3))
        and intent.group(4) == action_commit.group(4) == callback.group(4)
        and intent.group(5) == snapshot_key
        and intent.group(10) == durable_receipt.group(7)
        and intent.groups()[:11] == staged.groups()[:11]
        and int(armed.group(1)) == int(intent.group(1))
        and int(armed.group(2)) == int(intent.group(3))
        and int(armed.group(3)) == int(snapshot.group(5))
        and tuple(map(int, armed.groups()[3:6])) == expected_position
        and int(accepted.group(1)) == int(durable_receipt.group(2)) == int(intent.group(1))
        and int(accepted.group(2)) == int(durable_receipt.group(3)) == int(intent.group(2))
        and int(accepted.group(3)) == int(intent.group(2))
        and int(scope.group(1)) == int(accepted.group(1))
        and int(scope.group(2)) == int(accepted.group(2))
        and durable_receipt.group(1).lower() == expected_world
        and tuple(map(int, durable_receipt.groups()[3:6])) == expected_position
        and int(release.group(1)) == int(intent.group(1))
        and int(release.group(2)) == int(intent.group(3))
        and int(release.group(3)) == int(snapshot.group(5))
        and tuple(map(int, release.groups()[3:6])) == expected_position
        and playerdata.group(1).lower() == expected_world
        and playerdata.group(2).lower() == snapshot.group(2).lower()
        and int(playerdata.group(3)) == int(callback.group(3))
        and playerdata.group(4) == callback.group(4)
        and int(playerdata.group(5)) == int(callback.group(5))
        and playerdata.group(6).lower() == expected_uuid
        and int(rust_playerdata.group(1)) == int(playerdata.group(7))
        and int(rust_playerdata.group(2)) == int(callback.group(3))
        and int(rust_playerdata.group(3)) == int(callback.group(5))
        and rust_playerdata.group(4).lower() == expected_uuid
        and int(rust_playerdata.group(5)) == int(playerdata.group(8)) > 0
        and rust_playerdata.group(6) == playerdata.group(9)
        and duplicate_player_save.group(1).lower() == expected_uuid
    )
    order = (
        PLAYER_ACTION_BASELINE_PREPARED,
        PLAYER_ACTION_DURABLE_INTENT,
        PLAYER_ACTION_DURABILITY_GATE_ARMED,
        INVENTORY_CALLBACK_COMMITTED,
        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
        "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
        "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ",
        "RS_FABRIC_M3_PLAYER_SAVE_DUPLICATE_SUPPRESSED ",
        WORLD_COMMIT_DURABLE_ACCEPTED,
        WORLD_DURABLE_RECEIPT_SCOPE,
        WORLD_DURABLE_RECEIPT,
        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
    )
    if any(marker not in runtime_output for marker in order):
        raise RuntimeError(
            "offline durable receipt, saved playerdata, callback, and packet gate do not share one ordered Rust/Java action"
        )
    ordered_positions = tuple(runtime_output.index(marker) for marker in order)
    staged_offset = runtime_output.index(PLAYER_ACTION_DURABLE_COMMIT_STAGED)
    snapshot_offset = runtime_output.index(PLAYER_ACTION_WORLD_SNAPSHOT)
    callback_commit_offset = runtime_output.index("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
    rust_playerdata_offset = runtime_output.index("RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ")
    if (
        not world_action_matches
        or any(left >= right for left, right in zip(ordered_positions, ordered_positions[1:]))
        or not callback_commit_offset < min(staged_offset, snapshot_offset)
        or not max(staged_offset, snapshot_offset) < rust_playerdata_offset
    ):
        raise RuntimeError(
            "offline durable receipt, saved playerdata, callback, and packet gate do not share one ordered Rust/Java action"
        )

    action_evidence["durableReceipt"] = True
    action_evidence["durableCommit"] = {
        "initialBaselineForcedAndReadBack": True,
        "durableReceipt": True,
        "durableRevision": int(accepted.group(3)),
        "regionAndParticipantReadback": True,
        "clientPacketsReleasedAfterDurableReceipt": True,
        "intentBeforeVanillaMutation": True,
        "durableIntent": {
            "sequence": int(intent.group(1)),
            "revision": int(intent.group(2)),
            "operationSequence": int(intent.group(3)),
            "actionIdempotencyKey": intent.group(4),
            "tickIdempotencyKey": intent.group(5),
            "dimension": "minecraft:overworld",
            "position": list(expected_position),
            "beforeBlock": "minecraft:glass",
            "beforeStateId": int(intent.group(9)),
            "afterBlock": "minecraft:air",
            "afterStateId": 0,
            "digest": intent.group(10),
        },
    }
    action_evidence["inventoryCallback"]["playerDataFileReadback"] = {
        "normalSaveReadback": True,
        "playerUuidMatch": True,
        "inventoryEntries": 1,
        "fileBytes": int(playerdata.group(8)),
        "sha256": playerdata.group(9),
        "fileForce": True,
        "directoryForce": True,
        "rustReceiptAccepted": True,
    }
    action_evidence["inventoryCallback"].update({
        "expectedInventoryPacketId": int(mod.group(2)),
        "expectedInventoryItemId": int(mod.group(1)),
    })
    force_delay_evidence = verify_playerdata_force_delay(
        runtime_output, playerdata_force_delay_millis
    )
    if force_delay_evidence is not None:
        action_evidence["inventoryCallback"]["playerDataForceDelay"] = force_delay_evidence
    return action_evidence


def verify_offline_durable_sequential_break(
    runtime_output,
    action_evidence,
    *,
    java_fallback=False,
    callback_fallback=False,
    dimension="minecraft:overworld",
):
    """Bind both sequential block writes to independently forced Rust durable receipts."""
    if java_fallback and callback_fallback:
        raise ValueError("sequential receipt evidence can classify only one Java fallback reason")
    if action_evidence.get("acceptedReceiptCount") != 2:
        raise RuntimeError("sequential durability requires exactly two accepted Rust world receipts")

    def exact_rows(marker, expected_count=2):
        rows = _marker_lines(runtime_output, marker)
        if len(rows) != expected_count:
            raise RuntimeError(f"sequential durable action requires {expected_count} {marker.strip()} rows")
        return rows

    runtime_profile = exact_rows(
        "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED ", expected_count=1
    )[0]
    auth_mode = exact_rows(ONLINE_AUTH_MODE, expected_count=1)[0]
    auth_profile = (
        "OfflineDurableJavaFallbackBlockBreak"
        if java_fallback
        else "OfflineDurableSequentialBlockBreak"
    )
    runtime_profile_name = (
        "offline-durable-glass-callback-java-gold-fallback-break-with-rust-receipts"
        if java_fallback
        else "offline-durable-sequential-two-cell-glass-break-with-rust-receipts"
    )
    auth_match = re.fullmatch(
        rf"RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile={auth_profile} "
        r"mode=OFFLINE bind=(127\.0\.0\.1:\d+) proxy_ip_validation=false",
        auth_mode,
    )
    transport_rows = exact_rows("RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ", expected_count=1)
    if (
        f"profile={runtime_profile_name}" not in runtime_profile
        or auth_match is None
        or transport_rows[0].split()[:4]
        != [
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING",
            f"address={auth_match.group(1) if auth_match is not None else ''}",
            "protocol=763",
            "authentication=valence",
        ]
    ):
        raise RuntimeError("sequential durable actions did not use the explicit offline loopback profile")

    capability = exact_rows(PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY, expected_count=1)[0]
    if capability != f"{PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}java_policy_enabled=true recovery_only=false":
        raise RuntimeError("sequential durable actions did not enable their Java durability policy")

    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    baseline = re.fullmatch(
        re.escape(PLAYER_ACTION_BASELINE_PREPARED)
        + rf"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:glass state_id=(\d+) "
        + rf"region_file_force=true region_directory_force=true region_readback=true "
        + rf"pre_mutation=true exact_player=true player_uuid=({uuid_pattern})",
        exact_rows(PLAYER_ACTION_BASELINE_PREPARED, expected_count=1)[0],
    )
    if dimension != "minecraft:overworld":
        dimension_baselines = exact_rows(
            "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_DIMENSION_BOUND ", expected_count=1
        )
        dimension_baseline = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_ACTION_BASELINE_DIMENSION_BOUND "
            + rf"dimension={re.escape(dimension)} position=(-?\d+),(-?\d+),(-?\d+) "
            + r"region_path=(.+) exact_world=true exact_player=true",
            dimension_baselines[0],
        )
        if dimension_baseline is None:
            raise RuntimeError("the forced initial Glass baseline was not bound to the exact vanilla dimension")
        baseline_position = tuple(map(int, dimension_baseline.groups()[:3]))
        dimension_directory = "DIM-1" if dimension == "minecraft:the_nether" else "DIM1"
        expected_region_name = f"r.{baseline_position[0] >> 9}.{baseline_position[2] >> 9}.mca"
        region_path = Path(dimension_baseline.group(4))
        if (
            not region_path.is_absolute()
            or region_path.name != expected_region_name
            or region_path.parent.name != "region"
            or region_path.parent.parent.name != dimension_directory
        ):
            raise RuntimeError(
                "the exact dimension baseline did not force its native Minecraft dimension region file"
            )
    prepared_cross_target = None
    if not java_fallback:
        prepared_cross_target = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PREPARED "
            r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
            r"block=minecraft:glass state_id=(\d+) loaded=true write=true exact_player=true "
            + rf"player_uuid=({uuid_pattern})",
            exact_rows("RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PREPARED ", expected_count=1)[0],
        )
    if baseline is None or (not java_fallback and prepared_cross_target is None):
        raise RuntimeError("sequential Glass fixture did not retain its forced baseline and required target")

    intent_pattern = re.compile(
        re.escape(PLAYER_ACTION_DURABLE_INTENT)
        + r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
        + r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
        + rf"dimension={re.escape(dimension)} position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=(minecraft:(?:glass|gold_block)) before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        + r"revision_authority=rust participant_readback=true file_force=true directory_force=true "
        + r"chunk_save_held_until_ack=true before_vanilla_write=true digest=([0-9a-f]{64})"
    )
    armed_pattern = re.compile(
        re.escape(PLAYER_ACTION_DURABILITY_GATE_ARMED)
        + r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
        + r"position=(-?\d+),(-?\d+),(-?\d+)"
    )
    staged_pattern = re.compile(
        re.escape(PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        + r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
        + r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
        + rf"dimension={re.escape(dimension)} position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=(minecraft:(?:glass|gold_block)) before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        + r"rust_accepted=true intent_forced_before_mutation=true chunk_save_held_until_ack=true "
        + r"durable=false digest=([0-9a-f]{64})"
    )
    accepted_pattern = re.compile(
        re.escape(WORLD_COMMIT_DURABLE_ACCEPTED)
        + r"sequence=(\d+) revision=(\d+) durable_revision=(\d+)"
    )
    scope_pattern = re.compile(
        re.escape(WORLD_DURABLE_RECEIPT_SCOPE)
        + r"sequence=(\d+) revision=(\d+) receipt_scope=exact_participant_artifacts "
        + r"completion_scope=dimension_storage_io_barrier whole_world_flush_required=false global_flush=false "
        + r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        + r"participant_and_region_forced=true playerdata_forced_if_transition=true "
        + r"persisted_state_readback=true"
    )
    durable_receipt_pattern = re.compile(
        re.escape(WORLD_DURABLE_RECEIPT)
        + rf"world_id=({uuid_pattern}) sequence=(\d+) revision=(\d+) "
        + rf"dimension={re.escape(dimension)} position=(-?\d+),(-?\d+),(-?\d+) "
        + r"after=minecraft:air after_state_id=0 global_flush=false "
        + r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        + r"participant_readback=true participant_wal_cleared=true participant_file_force=true "
        + r"participant_directory_force=true region_file_force=true region_directory_force=true "
        + r"receipt_participant_file_force=true receipt_participant_directory_force=true "
        + r"receipt_region_file_force=true receipt_region_directory_force=true "
        + r"chunk_clean_at_region_save=true digest=([0-9a-f]{64}) durable=true"
    )
    release_pattern = re.compile(
        re.escape(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        + r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
        + r"position=(-?\d+),(-?\d+),(-?\d+) durable_receipt=true"
    )
    commits = [
        re.fullmatch(
            rf"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id=({uuid_pattern}) "
            + rf"epoch=({uuid_pattern}) operation_sequence=(\d+) idempotency_key=({uuid_pattern}) "
            + rf"generation=(\d+) uuid=({uuid_pattern}) dimension={re.escape(dimension)} "
            + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
            + r"expected=(minecraft:(?:glass|gold_block)) result=minecraft:air state_id=0 "
            + r"vanilla_handler=true server_thread=true durable=false",
            line,
        )
        for line in exact_rows("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
    ]
    snapshots = [
        re.fullmatch(
            re.escape(PLAYER_ACTION_WORLD_SNAPSHOT)
            + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) idempotency_key=({uuid_pattern}) "
            + r"sequence=(\d+) generation=(\d+) player_uuid=([^ ]+) "
            + rf"dimension={re.escape(dimension)} position=(-?\d+),(-?\d+),(-?\d+) "
            + r"block=minecraft:air state_id=0 action_receipt=v([134]):([^ ]+) "
            + r"inventory_callback_receipt=none",
            line,
        )
        for line in exact_rows(PLAYER_ACTION_WORLD_SNAPSHOT)
    ]
    intents = [intent_pattern.fullmatch(line) for line in exact_rows(PLAYER_ACTION_DURABLE_INTENT)]
    armed = [armed_pattern.fullmatch(line) for line in exact_rows(PLAYER_ACTION_DURABILITY_GATE_ARMED)]
    staged = [staged_pattern.fullmatch(line) for line in exact_rows(PLAYER_ACTION_DURABLE_COMMIT_STAGED)]
    accepted = [accepted_pattern.fullmatch(line) for line in exact_rows(WORLD_COMMIT_DURABLE_ACCEPTED)]
    scopes = [scope_pattern.fullmatch(line) for line in exact_rows(WORLD_DURABLE_RECEIPT_SCOPE)]
    receipts = [durable_receipt_pattern.fullmatch(line) for line in exact_rows(WORLD_DURABLE_RECEIPT)]
    releases = [release_pattern.fullmatch(line) for line in exact_rows(PLAYER_ACTION_DURABILITY_GATE_RELEASED)]
    parsed = (*commits, *snapshots, *intents, *armed, *staged, *accepted, *scopes, *receipts, *releases)
    if any(item is None for item in parsed):
        raise RuntimeError("one of the two sequential durability receipts is malformed")

    expected_world = str(action_evidence["worldId"]).lower()
    expected_player = str(action_evidence["playerUuid"]).lower()
    expected_positions = [tuple(position) for position in action_evidence["positions"]]
    if (
        tuple(map(int, baseline.groups()[:3])) != expected_positions[0]
        or baseline.group(5).lower() != expected_player
        or (
            not java_fallback
            and tuple(map(int, prepared_cross_target.groups()[:3])) != expected_positions[1]
        )
        or (java_fallback and expected_positions[0] != expected_positions[1])
        or (not java_fallback and prepared_cross_target.group(5).lower() != expected_player)
    ):
        raise RuntimeError("the forced Glass baseline and sequential action positions differ from the expected geometry")

    durable_actions = []
    for index, position in enumerate(expected_positions):
        intent = intents[index]
        gate = armed[index]
        commit = commits[index]
        snapshot = snapshots[index]
        staged_receipt = staged[index]
        acceptance = accepted[index]
        scope = scopes[index]
        receipt = receipts[index]
        release = releases[index]
        expected_before_block = "minecraft:gold_block" if index == 1 and java_fallback else "minecraft:glass"
        expected_before_state = (
            int(baseline.group(4))
            if index == 0
            else int(action_evidence["fallbackBaselineStateId"])
            if java_fallback
            else int(baseline.group(4))
        )
        action_receipt = re.fullmatch(
            r"(\d+):([^:]+):(\d+):(\d+):(minecraft:glass|minecraft:gold_block):(\d+)",
            snapshot.group(11),
        )
        try:
            action_key = str(uuid.UUID(intent.group(4)))
            snapshot_key = str(uuid.UUID(snapshot.group(3)))
            committed_key = str(uuid.UUID(commit.group(4)))
        except ValueError as error:
            raise RuntimeError(f"durable action {index + 1} has a malformed identity key") from error
        if action_receipt is None:
            raise RuntimeError(f"durable action {index + 1} has a malformed Rust action receipt")

        positions = (
            tuple(map(int, intent.groups()[5:8])),
            tuple(map(int, commit.groups()[6:9])),
            tuple(map(int, snapshot.groups()[6:9])),
            tuple(map(int, gate.groups()[3:6])),
            tuple(map(int, receipt.groups()[3:6])),
            tuple(map(int, release.groups()[3:6])),
        )
        if any(observed != position for observed in positions):
            raise RuntimeError(f"durable action {index + 1} receipts disagree on their exact block position")

        identity_checks = {
            "sequence": int(intent.group(2)) == index + 1,
            "operation_sequence": (
                int(intent.group(3)) == index + 1 and int(commit.group(3)) == int(intent.group(3))
            ),
            "generation": int(snapshot.group(5)) == int(commit.group(5)) == 1,
            "world": commit.group(1).lower() == snapshot.group(1).lower() == expected_world,
            "epoch": commit.group(2).lower() == snapshot.group(2).lower(),
            "player": commit.group(6).lower() == snapshot.group(6).lower() == expected_player,
            "idempotency_key": (
                action_key == committed_key == str(uuid.UUID(commit.group(4)))
            ),
            "receipt_operation": action_receipt.group(1) == intent.group(3) == commit.group(3),
            "receipt_key": action_receipt.group(2) == intent.group(4) == commit.group(4),
            "before_block": (
                action_receipt.group(5) == intent.group(9) == expected_before_block
                and commit.group(10) == "minecraft:glass"
            ),
            "before_state": (
                int(action_receipt.group(6)) == int(intent.group(10)) == expected_before_state
            ),
            "receipt_version": snapshot.group(10)
            == (
                "3"
                if java_fallback and index == 1
                else "4"
                if callback_fallback and index == 1
                else "1"
            ),
            "tick_key": intent.group(5) == snapshot.group(3),
            "staged_intent": intent.groups() == staged_receipt.groups(),
            "receipt_digest": intent.group(11) == receipt.group(7),
            "gate": (
                int(gate.group(1)) == int(intent.group(1))
                and int(gate.group(2)) == int(intent.group(3))
                and int(gate.group(3)) == int(snapshot.group(5))
            ),
            "durable_acceptance": (
                int(acceptance.group(1)) == int(receipt.group(2)) == int(intent.group(1))
                and int(acceptance.group(2)) == int(receipt.group(3)) == int(intent.group(2))
                and int(acceptance.group(3)) == int(intent.group(2))
            ),
            "receipt_scope": (
                int(scope.group(1)) == int(acceptance.group(1))
                and int(scope.group(2)) == int(acceptance.group(2))
            ),
            "receipt_world": receipt.group(1).lower() == expected_world,
            "release": (
                int(release.group(1)) == int(intent.group(1))
                and int(release.group(2)) == int(intent.group(3))
                and int(release.group(3)) == int(snapshot.group(5))
            ),
            "unique_action_key": len({action_key, committed_key}) == 1,
        }
        failed_identity_checks = [name for name, passed in identity_checks.items() if not passed]
        if failed_identity_checks:
            raise RuntimeError(
                f"durable action {index + 1} does not bind participant/client identities: "
                f"failed={','.join(failed_identity_checks)}"
            )
        if index > 0 and int(intents[index - 1].group(1)) >= int(intent.group(1)):
            raise RuntimeError("the second durable intent did not advance the participant sequence")

        def event_offset(marker):
            row = _marker_lines(runtime_output, marker)[index]
            return runtime_output.index(row)

        intent_offset = event_offset(PLAYER_ACTION_DURABLE_INTENT)
        gate_offset = event_offset(PLAYER_ACTION_DURABILITY_GATE_ARMED)
        commit_offset = event_offset("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
        staged_offset = event_offset(PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        snapshot_offset = event_offset(PLAYER_ACTION_WORLD_SNAPSHOT)
        accepted_offset = event_offset(WORLD_COMMIT_DURABLE_ACCEPTED)
        scope_offset = event_offset(WORLD_DURABLE_RECEIPT_SCOPE)
        receipt_offset = event_offset(WORLD_DURABLE_RECEIPT)
        release_offset = event_offset(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        if not (
            intent_offset < gate_offset < commit_offset < min(staged_offset, snapshot_offset)
            and max(staged_offset, snapshot_offset) < accepted_offset < scope_offset < receipt_offset < release_offset
        ):
            raise RuntimeError(f"durable action {index + 1} released its client gate before its exact receipt")
        if index == 0:
            first_release = release_offset
        elif first_release >= intent_offset:
            raise RuntimeError("the second block action started before the first durable gate was released")

        durable_actions.append(
            {
                "durableSequence": int(intent.group(1)),
                "operationSequence": int(intent.group(3)),
                "revision": int(intent.group(2)),
                "position": list(position),
                "beforeBlock": expected_before_block,
                "beforeStateId": int(intent.group(10)),
                "afterBlock": "minecraft:air",
                "afterStateId": 0,
                "durableReceipt": True,
                "gateReleasedAfterReceipt": True,
                "receiptDigest": receipt.group(7),
            }
        )

    action_evidence["durableReceipt"] = True
    action_evidence["durableCommit"] = {
        "initialBaselineForcedAndReadBack": True,
        "durableReceiptCount": 2,
        "durableActions": durable_actions,
        "twoCellCheckpointExpectedAfterRevision": None if java_fallback or callback_fallback else 2,
        "javaFallbackTransferredWorldToJava": java_fallback or callback_fallback,
        "javaFallbackReason": (
            "player-block-break-callback-interest"
            if callback_fallback
            else "unsupported-block-baseline"
            if java_fallback
            else None
        ),
        "clientPacketsReleasedOnlyAfterTheirOwnDurableReceipt": True,
    }
    action_evidence["dimension"] = dimension
    return action_evidence




def verify_player_break_callback_fallback(runtime_output, client_output, client_report, *, replanned=False):
    """Prove a known or START-to-STOP-replanned callback uses durable Java fallback."""
    action_evidence = verify_sequential_player_action_identity(
        runtime_output,
        client_output,
        callback_fallback_second_action=True,
    )
    action_evidence = verify_offline_durable_sequential_break(
        runtime_output,
        action_evidence,
        callback_fallback=True,
    )
    status = client_report.get("status") if isinstance(client_report, dict) else None
    login = client_report.get("login") if isinstance(client_report, dict) else None
    client_actions = login.get("playerActions") if isinstance(login, dict) else None
    expected_positions = action_evidence["positions"]
    if (
        not isinstance(client_report, dict)
        or not isinstance(status, dict)
        or not isinstance(status.get("version"), dict)
        or status["version"].get("protocol") != 763
        or not isinstance(login, dict)
        or login.get("loginSuccessPackets") != 1
        or login.get("gameJoinPackets") != 1
        or not isinstance(client_actions, list)
        or len(client_actions) != 2
        or [action.get("position") for action in client_actions if isinstance(action, dict)]
        != expected_positions
        or any(
            not isinstance(action, dict)
            or action.get("finalStateId") != 0
            or action.get("handoffFailureDisconnect")
            or action.get("abruptDisconnect")
            for action in client_actions
        )
    ):
        raise RuntimeError("Protocol 763 client report did not prove two successful same-connection block breaks")

    def one(marker):
        rows = _marker_lines(runtime_output, marker)
        if len(rows) != 1:
            raise RuntimeError(f"Java callback fallback requires exactly one {marker!r} runtime record")
        return rows[0]

    mod = one("RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_PROBE_MOD_LOADED ")
    interest = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED event=AFTER "
        + (
            r"pending_player_action_start=true pending_rust_mutation=false player_break_scope=false"
            if replanned
            else r"pending_player_action_start=false pending_rust_mutation=false player_break_scope=false"
        ),
        one("RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED "),
    )
    barrier_release = re.fullmatch(
        (
            r"RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_FIRST_ACTION_COMMITTED "
            r"position=(-?\d+),(-?\d+),(-?\d+) player_uuid=([0-9a-fA-F-]{36}) "
            r"snapshot_present=true pending_rust_mutation=false listener_registered=false ready_file_created=true"
            if replanned
            else r"RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_SECOND_ACTION_BARRIER_RELEASED "
            r"first_action_rust_committed=true listener_registered=true ready_file_created=true"
        ),
        one(
            "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_FIRST_ACTION_COMMITTED "
            if replanned
            else "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_SECOND_ACTION_BARRIER_RELEASED "
        ),
    )
    registered = re.fullmatch(
        (
            r"RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_TEST_REGISTERED "
            r"first_action=(-?\d+),(-?\d+),(-?\d+) player_uuid=([0-9a-fA-F-]{36}) "
            r"request_file=true listener_registered=true"
            if replanned
            else r"RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_TEST_REGISTERED_AFTER_RUST_ACTION "
            r"position=(-?\d+),(-?\d+),(-?\d+) player_uuid=([0-9a-fA-F-]{36}) "
            r"snapshot_present=true pending_rust_mutation=false listener_registered=true"
        ),
        one(
            "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_TEST_REGISTERED "
            if replanned
            else "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_TEST_REGISTERED_AFTER_RUST_ACTION "
        ),
    )
    fallback = re.fullmatch(
        (
            r"RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_REPLANNED "
            r"reason=player-block-break-callback-interest operation_sequence=(\d+) "
            r"idempotency_key=([0-9a-fA-F-]{36}) generation=(\d+) uuid=([0-9a-fA-F-]{36}) "
            r"position=(-?\d+),(-?\d+),(-?\d+) start_packet_sequence=(\d+) stop_packet_sequence=(\d+) "
            r"before=minecraft:glass before_state_id=(\d+) "
            r"rust_start_cancelled=true before_world_commit=true"
            if replanned
            else r"RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=player-block-break-callback-interest "
            r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
            r"before=minecraft:glass before_state_id=(\d+) durable_handoff_required=true"
        ),
        one(
            "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_REPLANNED "
            if replanned
            else "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK "
        ),
    )
    callback_write = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_WRITE_RESULT "
        r"action=(-?\d+),(-?\d+),(-?\d+) tracked=(-?\d+),(-?\d+),(-?\d+) "
        r"tracked_setter_result=true tracked_after=minecraft:gold_block tracked_state_id=(\d+) "
        r"java_owned=(-?\d+),(-?\d+),(-?\d+) java_owned_setter_result=true "
        r"java_owned_after=minecraft:gold_block java_owned_state_id=(\d+) pending_rust_mutation=false",
        one("RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_WRITE_RESULT "),
    )
    authorized = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED generation=1 "
        r"operation_sequence=2 idempotency_key=[0-9a-fA-F-]{36} dimension=minecraft:overworld "
        r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        r"ownership_handoff_before_write=true vanilla_writer=true",
        one("RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED "),
    )
    action_authorization_pattern = re.compile(
        r"RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=([^ ]+) epoch=([^ ]+) "
        r"operation_sequence=(\d+) idempotency_key=([0-9a-fA-F-]{36}) generation=(\d+) "
        r"uuid=([0-9a-fA-F-]{36}) phase=([^ ]+) packet_sequence=(\d+) "
        r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"expected=minecraft:glass vanilla_handler=true"
    )
    action_authorizations = [
        action_authorization_pattern.fullmatch(line)
        for line in _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ")
    ]
    first, second = (tuple(position) for position in expected_positions)
    fallback_position = (
        tuple(map(int, fallback.groups()[4:7]))
        if replanned and fallback is not None
        else tuple(map(int, fallback.groups()[:3]))
        if fallback is not None
        else None
    )
    fallback_state_id = (
        int(fallback.group(10))
        if replanned and fallback is not None
        else int(fallback.group(4))
        if fallback is not None
        else 0
    )
    expected_fallback_probe_enabled = "false" if replanned else "true"
    if mod != (
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_PROBE_MOD_LOADED "
        f"enabled={expected_fallback_probe_enabled} "
        "delayed_registration=true late_registration_write_probe=false"
    ):
        raise RuntimeError("the independent callback probe loaded with the wrong registration mode")
    if replanned and _marker_lines(
        runtime_output, "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_PROBE_MOD_LOADED "
    ) != [
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_PROBE_MOD_LOADED "
        "enabled=true exact_second_action=true registration_request_required=true"
    ]:
        raise RuntimeError("the independent callback replan probe did not load its gated registration path")
    expected_authorizations = []
    for operation_sequence, (position, client_action) in enumerate(
        zip(expected_positions, action_evidence["clientActions"]),
        start=1,
    ):
        expected_authorizations.extend(
            (
                (
                    operation_sequence,
                    "start",
                    client_action["startAcknowledgedSequence"],
                    tuple(position),
                ),
                (
                    operation_sequence,
                    "stop",
                    client_action["stopAcknowledgedSequence"],
                    tuple(position),
                ),
            )
        )
    if (
        interest is None
        or barrier_release is None
        or registered is None
        or fallback is None
        or callback_write is None
        or authorized is None
        or len(action_authorizations) != 4
        or any(item is None for item in action_authorizations)
        or tuple(map(int, registered.groups()[:3])) != first
        or registered.group(4).lower() != action_evidence["playerUuid"].lower()
        or fallback_position != second
        or fallback_state_id <= 0
        or (
            replanned
            and (
                int(fallback.group(1)) != 2
                or fallback.group(2) != action_authorizations[2].group(4)
                or int(fallback.group(3)) != int(action_authorizations[2].group(5))
                or fallback.group(4).lower() != action_evidence["playerUuid"].lower()
                or int(fallback.group(5)) != second[0]
                or int(fallback.group(6)) != second[1]
                or int(fallback.group(7)) != second[2]
                or int(fallback.group(8)) != int(action_authorizations[2].group(8))
                or int(fallback.group(9)) != int(action_authorizations[3].group(8))
            )
        )
        or tuple(map(int, callback_write.groups()[:3])) != second
        or tuple(map(int, callback_write.groups()[3:6])) != first
        or tuple(map(int, authorized.groups()[:3])) != second
        or int(authorized.group(4)) != fallback_state_id
        or int(callback_write.group(7)) <= 0
        or int(callback_write.group(11)) <= 0
        or [
            (int(item.group(3)), item.group(7), int(item.group(8)), tuple(map(int, item.groups()[8:11])))
            for item in action_authorizations
        ] != expected_authorizations
        or any(
            action_authorizations[index].group(4) != action_authorizations[index + 1].group(4)
            for index in (0, 2)
        )
        or action_authorizations[0].group(4) == action_authorizations[2].group(4)
        or any(
            item.group(2) != action_evidence["epoch"]
            for item in action_authorizations
        )
        or any(
            item.group(1).lower() != action_evidence["worldId"].lower()
            or item.group(6).lower() != action_evidence["playerUuid"].lower()
            for item in action_authorizations
        )
    ):
        raise RuntimeError("Java callback fallback did not match its exact action and callback receipt identities")

    registration_offset = runtime_output.index(registered.group(0))
    interest_offset = runtime_output.index(interest.group(0))
    barrier_release_offset = runtime_output.index(barrier_release.group(0))
    action_authorization_offsets = [
        runtime_output.index(item.group(0)) for item in action_authorizations
    ]
    fallback_offset = runtime_output.index(fallback.group(0))
    write_authorization_offset = runtime_output.index(authorized.group(0))
    first_durable_release = _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
    if len(first_durable_release) != 2:
        raise RuntimeError("callback fallback did not preserve both ordered durable action receipts")
    if replanned:
        second_intents = _marker_lines(runtime_output, PLAYER_ACTION_DURABLE_INTENT)
        if (
            len(second_intents) != 2
            or client_output.count(
                "M3_PLAYER_BREAK_SECOND_ACTION_BARRIER_RELEASED "
                "first_action_rust_committed=true callback_registered=false"
            ) != 1
            or client_output.count("M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_READY ") != 1
            or client_output.count("M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_RELEASED ") != 1
            or runtime_output.index(first_durable_release[0]) >= barrier_release_offset
            or not (
                barrier_release_offset
                < action_authorization_offsets[2]
                < interest_offset
                < registration_offset
                < action_authorization_offsets[3]
                < fallback_offset
                < runtime_output.index(second_intents[1])
                < write_authorization_offset
            )
        ):
            raise RuntimeError(
                "callback interest was not registered during the exact pending START/STOP window before Java fallback commit"
            )
    elif (
        client_output.count(
            "M3_PLAYER_BREAK_SECOND_ACTION_BARRIER_RELEASED "
            "callback_registered_after_first_rust_action=true"
        ) != 1
        or runtime_output.index(first_durable_release[0]) >= interest_offset
        or not (
            interest_offset
            < registration_offset
            < barrier_release_offset
            < action_authorization_offsets[2]
            < fallback_offset
            < write_authorization_offset
        )
    ):
        raise RuntimeError(
            "Fabric callback interest was not observed after the first receipt and before the second action START"
        )

    java_owned_position = tuple(map(int, callback_write.groups()[7:10]))
    callback_positions = {
        first: int(callback_write.group(7)),
        java_owned_position: int(callback_write.group(11)),
    }
    second_client_action = client_actions[1]
    post_stop_client_updates = second_client_action.get("postStopObservedBlockUpdates")
    if not isinstance(post_stop_client_updates, list):
        raise RuntimeError(
            "Protocol 763 client report omitted bounded post-STOP Block Update observations"
        )
    live_callback_updates = {}
    for callback_position, expected_state_id in callback_positions.items():
        observed = [
            update
            for update in post_stop_client_updates
            if isinstance(update, dict)
            and update.get("position") == list(callback_position)
        ]
        if not observed or observed[-1].get("stateId") != expected_state_id:
            raise RuntimeError(
                "same-connection Protocol 763 client did not observe the callback-written Gold block "
                f"after STOP at {callback_position}: expected_state_id={expected_state_id} updates={observed}"
            )
        live_callback_updates[callback_position] = observed
    if (
        java_owned_position in (first, second)
        or sum(abs(left - right) for left, right in zip(first, java_owned_position)) != 1
        or java_owned_position[0] >> 4 != first[0] >> 4
        or java_owned_position[2] >> 4 != first[2] >> 4
        or _marker_lines(runtime_output, "RS_FABRIC_M3_PENDING_RUST_WORLD_CELL_WRITE_DENIED ")
        or _marker_lines(runtime_output, "RS_FABRIC_M3_RUST_PLAYER_SESSION_FAILED ")
        or len(_marker_lines(runtime_output, SESSION_COMPLETE)) != 1
        or PROFILE_COMPLETE not in runtime_output
        or "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED" not in runtime_output
    ):
        raise RuntimeError("callback writes did not finish under Java ownership with a clean durable action")

    action_evidence["javaFallbackReason"] = "player-block-break-callback-interest"
    action_evidence["callbackInterest"] = {
        "event": "AFTER",
        "registeredAfterFirstRustAction": True,
        "selectedBeforeSecondActionStart": not replanned,
        "registeredDuringSecondActionStartStop": replanned,
        "rustStartCancelledBeforeWorldCommit": replanned,
    }
    action_evidence["callbackWorldWrites"] = {
        "previouslyRustOwnedCell": {
            "position": list(first),
            "setterResult": True,
            "block": "minecraft:gold_block",
            "stateId": int(callback_write.group(7)),
            "liveProtocol763Updates": live_callback_updates[first],
        },
        "javaOwnedCell": {
            "position": list(java_owned_position),
            "setterResult": True,
            "block": "minecraft:gold_block",
            "stateId": int(callback_write.group(11)),
            "liveProtocol763Updates": live_callback_updates[java_owned_position],
        },
        "sameConnectionLiveClientObserved": True,
        "bothWritesOutsidePendingRustMutation": True,
    }
    return action_evidence


def verify_offline_durable_java_fallback_break(runtime_output, client_output, action_evidence):
    """Prove the unpermitted Fabric setter handed a Rust cell to Java before the v3 fallback break."""
    action_evidence = verify_offline_durable_sequential_break(
        runtime_output,
        action_evidence,
        java_fallback=True,
    )
    callback_id = "rsfabric_m3_inventory_probe:unknown_server_tick_world_write"
    expected_position = tuple(action_evidence["position"])
    expected_state_id = action_evidence.get("fallbackBaselineStateId")
    same_cell_prepared_rows = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_FALLBACK_PREPARED ",
    )
    same_cell_prepared = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_FALLBACK_PREPARED "
        + r"position=(?:BlockPos|class_2338|class_2339)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"adjacent_fixture=false exact_player=true player_uuid=([0-9a-fA-F-]{36})",
        same_cell_prepared_rows[0] if len(same_cell_prepared_rows) == 1 else "",
    )
    fallback_tool_rows = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_TOOL_PREPARED ",
    )
    fallback_tool = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_TOOL_PREPARED "
        + r"item=minecraft:diamond_pickaxe count=1 hotbar_slot=0 selected_slot=0 "
        + r"exact_player=true player_uuid=([0-9a-fA-F-]{36})",
        fallback_tool_rows[0] if len(fallback_tool_rows) == 1 else "",
    )
    hotbar_selection_lines = _marker_lines(
        client_output,
        "M3_CLIENT_HOTBAR_SLOT_SELECTED ",
    )
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    loaded = _marker_lines(runtime_output, UNKNOWN_WORLD_CALLBACK_MOD_LOADED)
    loaded_match = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_MOD_LOADED)
        + rf"enabled=true callback_id={re.escape(callback_id)} handoff_failure=none deferred_ticks=(\d+)",
        loaded[0] if len(loaded) == 1 else "",
    )
    captured = _marker_lines(runtime_output, UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED)
    captured_match = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED)
        + rf"callback_id={re.escape(callback_id)} event=PlayerBlockBreakEvents\.AFTER "
        + r"position=(-?\d+),(-?\d+),(-?\d+) before=minecraft:glass after=minecraft:air "
        + r"setter_deferred=true rust_write_permit=none",
        captured[0] if len(captured) == 1 else "",
    )
    attempts = _marker_lines(runtime_output, UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT)
    attempt_match = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT)
        + rf"callback_id={re.escape(callback_id)} event=ServerTickEvents\.END_SERVER_TICK "
        + r"setter=ServerWorld\.setBlockState position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=minecraft:air after=minecraft:gold_block delay_ticks=(\d+) "
        + r"handoff_failure=none rust_write_permit=none",
        attempts[0] if len(attempts) == 1 else "",
    )
    results = _marker_lines(runtime_output, UNKNOWN_WORLD_CALLBACK_WRITE_RESULT)
    result_match = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_WRITE_RESULT)
        + rf"callback_id={re.escape(callback_id)} setter_result=true applied=true "
        + r"after=minecraft:gold_block state_id=(\d+) failure_expected=false",
        results[0] if len(results) == 1 else "",
    )
    authority_handoffs = _marker_lines(runtime_output, WORLD_AUTHORITY_JAVA_FALLBACK)
    handoff_match = re.fullmatch(
        re.escape(WORLD_AUTHORITY_JAVA_FALLBACK)
        + r"revision=(\d+) reason=tracked-cell-java-write participant_readback=true "
        + r"rust_map_invalidated=true before_write=true",
        authority_handoffs[0] if len(authority_handoffs) == 1 else "",
    )
    fallback_actions = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=unsupported-block-baseline ",
    )
    fallback_action = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=unsupported-block-baseline "
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"before=minecraft:gold_block before_state_id=(\d+) durable_handoff_required=true",
        fallback_actions[0] if len(fallback_actions) == 1 else "",
    )
    writes = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED ",
    )
    fallback_write = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED generation=(\d+) "
        + rf"operation_sequence=(\d+) idempotency_key=({uuid_pattern}) "
        + r"dimension=minecraft:overworld position=(?:BlockPos|class_2338)"
        + r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"before=minecraft:gold_block before_state_id=(\d+) after=minecraft:air "
        + r"after_state_id=0 ownership_handoff_before_write=true vanilla_writer=true",
        writes[0] if len(writes) == 1 else "",
    )
    java_continuities = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_JAVA_OWNER_MUTATION_CONTINUITY_ADMITTED ",
    )
    java_continuity = re.fullmatch(
        r"RS_FABRIC_M3_JAVA_OWNER_MUTATION_CONTINUITY_ADMITTED revision=(\d+) "
        + r"candidate_revision=(\d+) position=(-?\d+),(-?\d+),(-?\d+) "
        + r"previous_after=(minecraft:[a-z0-9_]+) previous_after_state_id=(\d+) "
        + r"before=(minecraft:[a-z0-9_]+) before_state_id=(\d+) "
        + r"participant_owner=java rust_checkpoint_empty=true same_target=true",
        java_continuities[0] if len(java_continuities) == 1 else "",
    )
    try:
        observed_state_id = int(result_match.group(1)) if result_match is not None else None
        fallback_receipt_key = action_evidence["actionIdempotencyKeys"][1]
    except (KeyError, IndexError, TypeError) as error:
        raise RuntimeError("Java fallback evidence omitted its exact second action identity") from error
    if (
        loaded_match is None
        or captured_match is None
        or attempt_match is None
        or result_match is None
        or handoff_match is None
        or same_cell_prepared is None
        or fallback_tool is None
        or fallback_action is None
        or fallback_write is None
        or java_continuity is None
        or int(loaded_match.group(1)) != 12
        or tuple(map(int, captured_match.groups())) != expected_position
        or tuple(map(int, same_cell_prepared.groups()[:3])) != expected_position
        or same_cell_prepared.group(4).lower() != str(action_evidence["playerUuid"]).lower()
        or fallback_tool.group(1).lower() != str(action_evidence["playerUuid"]).lower()
        or hotbar_selection_lines != [
            "M3_CLIENT_HOTBAR_SLOT_SELECTED slot=0 packet_id=40 exact_protocol=true",
            "M3_CLIENT_HOTBAR_SLOT_SELECTED slot=0 packet_id=40 exact_protocol=true",
        ]
        or tuple(map(int, attempt_match.groups()[:3])) != expected_position
        or int(attempt_match.group(4)) < 12
        or int(handoff_match.group(1)) != action_evidence["durableCommit"]["durableActions"][0]["revision"]
        or tuple(map(int, fallback_action.groups()[:3])) != expected_position
        or tuple(map(int, fallback_write.groups()[3:6])) != expected_position
        or int(fallback_action.group(4)) != observed_state_id
        or int(fallback_write.group(7)) != observed_state_id
        or int(java_continuity.group(1)) != action_evidence["durableCommit"]["durableActions"][0]["revision"]
        or int(java_continuity.group(2)) != action_evidence["durableCommit"]["durableActions"][1]["revision"]
        or tuple(map(int, java_continuity.groups()[2:5])) != expected_position
        or java_continuity.group(6) != "minecraft:air"
        or int(java_continuity.group(7)) != 0
        or java_continuity.group(8) != "minecraft:gold_block"
        or int(java_continuity.group(9)) != observed_state_id
        or int(expected_state_id) != observed_state_id
        or int(fallback_write.group(1)) != 1
        or int(fallback_write.group(2)) != 2
        or fallback_write.group(3) != fallback_receipt_key
        or "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_READBACK_MISMATCH_REJECTED " in runtime_output
        or "RS_FABRIC_M3_TRACKED_CELL_JAVA_HANDOFF_FAILED " in runtime_output
        or any(callback_id in line for line in runtime_output.splitlines()
               if "RS_FABRIC_M3_RUST_WORLD_CALLBACK_WRITE_AUTHORIZED" in line)
    ):
        raise RuntimeError(
            "the unknown Fabric setter or subsequent same-cell Java fallback did not match its exact durable identities"
        )

    receipt_rows = _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
    release_rows = _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
    if len(receipt_rows) != 2 or len(release_rows) != 2:
        raise RuntimeError("Java fallback requires each action to retain its own durable receipt and gate release")
    first_release_offset = runtime_output.index(release_rows[0])
    same_cell_prepared_offset = runtime_output.index(same_cell_prepared_rows[0])
    captured_offset = runtime_output.index(captured[0])
    attempt_offset = runtime_output.index(attempts[0])
    handoff_offset = runtime_output.index(authority_handoffs[0])
    result_offset = runtime_output.index(results[0])
    fallback_action_offset = runtime_output.index(fallback_actions[0])
    java_continuity_offset = runtime_output.index(java_continuities[0])
    fallback_tool_offset = runtime_output.index(fallback_tool_rows[0])
    fallback_write_offset = runtime_output.index(writes[0])
    second_intent_offset = runtime_output.index(
        _marker_lines(runtime_output, PLAYER_ACTION_DURABLE_INTENT)[1]
    )
    second_snapshot_offset = runtime_output.index(_marker_lines(runtime_output, PLAYER_ACTION_WORLD_SNAPSHOT)[1])
    if not (
        same_cell_prepared_offset < captured_offset < first_release_offset
        < attempt_offset < handoff_offset < result_offset < fallback_tool_offset
        < fallback_action_offset < java_continuity_offset < second_intent_offset
        < fallback_write_offset < second_snapshot_offset
    ):
        raise RuntimeError(
            "Java ownership handoff, fallback intent, Vanilla write, and Rust readback were not ordered safely"
        )
    action_evidence["unknownCallbackWorldHandoff"] = {
        "callbackId": callback_id,
        "position": list(expected_position),
        "setter": "ServerWorld.setBlockState",
        "callbackSource": "ServerTickEvents.END_SERVER_TICK",
        "rustAuthorityHandoffBeforeWrite": True,
        "rustMapInvalidated": True,
        "javaOwnedSameCellContinuityAdmitted": True,
        "resultingBlock": "minecraft:gold_block",
        "resultingStateId": observed_state_id,
        "handoffFailure": None,
    }
    action_evidence["javaFallbackWrite"] = {
        "position": list(expected_position),
        "beforeBlock": "minecraft:gold_block",
        "beforeStateId": observed_state_id,
        "afterBlock": "minecraft:air",
        "vanillaWriter": True,
        "rustReceiptVersion": 3,
        "sameWorldCell": True,
        "writeAfterJavaOwnership": True,
    }
    action_evidence["javaFallbackBreakTool"] = {
        "item": "minecraft:diamond_pickaxe",
        "count": 1,
        "hotbarSlot": 0,
        "selectedByProtocol763ClientBeforeEachAction": True,
        "playerUuid": fallback_tool.group(1).lower(),
    }
    return action_evidence


def verify_offline_durable_sequential_break_recovery(runtime_output, action_evidence, chunk_states):
    """Require Rust to restore both authority cells and Java/Vanilla to read both saved Air cells."""
    if (
        action_evidence.get("durableReceipt") is not True
        or action_evidence.get("acceptedReceiptCount") != 2
        or not isinstance(chunk_states, list)
        or len(chunk_states) != 2
    ):
        raise RuntimeError("sequential recovery requires both prior durable receipts and both client chunk readbacks")
    runtime_profile = [
        line
        for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED ")
    ]
    checkpoint = [
        line
        for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED ")
    ]
    baseline = [
        line
        for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED ")
    ]
    cross_target = [
        line
        for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_RELOADED ")
    ]
    primary = [
        line
        for line in runtime_output.splitlines()
        if line.startswith(PLAYER_ACTION_PERSISTENCE_RELOADED)
    ]
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    restored = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED revision=2 cells=2 bytes=(\d+) complete=true",
        checkpoint[0] if len(checkpoint) == 1 else "",
    )
    last_receipt = re.fullmatch(
        rf"RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED world_id=({uuid_pattern}) sequence=(\d+) "
        + rf"revision=(\d+) dimension={re.escape(action_evidence.get('dimension', 'minecraft:overworld'))} "
        + r"position=(-?\d+),(-?\d+),(-?\d+) "
        + r"after=minecraft:air after_state_id=0 checkpoint_present=true digest=([0-9a-f]{64})",
        baseline[0] if len(baseline) == 1 else "",
    )
    cross = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_RELOADED "
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"block=minecraft:air state_id=0 loaded=true write=false view_match=true exact_player=true "
        + rf"player_uuid=({uuid_pattern})",
        cross_target[0] if len(cross_target) == 1 else "",
    )
    primary_match = re.fullmatch(
        re.escape(PLAYER_ACTION_PERSISTENCE_RELOADED)
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"block=minecraft:air state_id=0 loaded=true write=false view_match=false exact_player=true "
        + rf"player_uuid=({uuid_pattern})",
        primary[0] if len(primary) == 1 else "",
    )
    expected_positions = [tuple(position) for position in action_evidence["positions"]]
    chunk_state_by_position = {
        tuple(item.get("position", ())): item
        for item in chunk_states
        if isinstance(item, dict)
    }
    expected_world = str(action_evidence["worldId"]).lower()
    expected_player = str(action_evidence["playerUuid"]).lower()
    dimension = action_evidence.get("dimension", "minecraft:overworld")
    if dimension != "minecraft:overworld":
        expected_binding = (
            f"RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_BOUND dimension={dimension} "
            "exact_server_world=true exact_player=true rust_session_retained=true test_profile=true"
        )
        if not any(line == expected_binding for line in runtime_output.splitlines()):
            raise RuntimeError("same-world recovery did not rebind the exact player to its vanilla dimension")
    if (
        len(runtime_profile) != 1
        or "profile=offline-sequential-two-cell-durable-recovery" not in runtime_profile[0]
        or restored is None
        or int(restored.group(1)) > 44 * 1024
        or last_receipt is None
        or last_receipt.group(1).lower() != expected_world
        or last_receipt.group(2) != str(action_evidence["durableCommit"]["durableActions"][1]["durableSequence"])
        or last_receipt.group(3) != "2"
        or tuple(map(int, last_receipt.groups()[3:6])) != expected_positions[1]
        or cross is None
        or tuple(map(int, cross.groups()[:3])) != expected_positions[1]
        or cross.group(4).lower() != expected_player
        or primary_match is None
        or tuple(map(int, primary_match.groups()[:3])) != expected_positions[0]
        or primary_match.group(4).lower() != expected_player
        or len(chunk_state_by_position) != 2
        or set(chunk_state_by_position) != set(expected_positions)
        or any(chunk_state_by_position[position].get("stateId") != 0 for position in expected_positions)
    ):
        raise RuntimeError(
            "same-world recovery did not restore the complete two-cell Rust checkpoint and read both saved Air states"
        )
    return {
        "sameWorld": True,
        "dimension": dimension,
        "checkpointRevision": int(last_receipt.group(3)),
        "checkpointCellCount": 2,
        "restoredCheckpointBytes": int(restored.group(1)),
        "positions": [list(position) for position in expected_positions],
        "serverReadBothSavedAirWithoutWrite": True,
        "protocol763ChunkDataReadback": [chunk_state_by_position[position] for position in expected_positions],
        "samePlayerUuid": expected_player,
        "durableReceiptCount": 2,
    }


def verify_offline_durable_java_fallback_recovery(
    runtime_output,
    action_evidence,
    chunk_state,
):
    """Require restart to preserve Java ownership and read the fallback result without Rust restoration."""
    world_id, world_name = installed_world_identity(runtime_output, "Java fallback recovery")
    if world_id != action_evidence.get("worldId") or world_name != action_evidence.get("worldName"):
        raise RuntimeError("Java fallback recovery opened a different saved world")
    sessions = _marker_lines(runtime_output, SESSION_COMPLETE)
    session = re.fullmatch(
        r"RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation=(\d+) uuid=([^ ]+) "
        r"username=([^ ]+) rust_packets_to_java=\d+ java_packets_to_rust=\d+ "
        r"java_outbound_bytes=\d+ rust_disconnect=true java_close=true",
        sessions[0] if len(sessions) == 1 else "",
    )
    expected_player = str(action_evidence.get("playerUuid", "")).lower()
    expected_position = tuple(action_evidence.get("position", ()))
    expected_revision = action_evidence["durableCommit"]["durableActions"][1]["revision"]
    expected_view_match = "false"
    owner_rows = _marker_lines(runtime_output, WORLD_AUTHORITY_JAVA_FALLBACK.replace(
        "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK ",
        "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED ",
    ))
    owner = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=(\d+) "
        r"revision_baseline_restored=true rust_cells_restored=false "
        r"rust_map_invalidated=true live_receipt_match_required=false",
        owner_rows[0] if len(owner_rows) == 1 else "",
    )
    restored_rows = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED ",
    )
    restored = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED "
        r"world_id=([^ ]+) sequence=(\d+) revision=(\d+) "
        r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"after=minecraft:air after_state_id=0 checkpoint_present=false "
        r"baseline_route=java-owner-revision digest=([0-9a-f]{64})",
        restored_rows[0] if len(restored_rows) == 1 else "",
    )
    readbacks = _marker_lines(runtime_output, PLAYER_ACTION_PERSISTENCE_RELOADED)
    readback = re.fullmatch(
        re.escape(PLAYER_ACTION_PERSISTENCE_RELOADED)
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + rf"block=minecraft:air state_id=0 loaded=true write=false view_match={expected_view_match} "
        + r"exact_player=true player_uuid=([0-9a-fA-F-]{36})",
        readbacks[0] if len(readbacks) == 1 else "",
    )
    if (
        session is None
        or int(session.group(1)) != 1
        or session.group(2).lower() != expected_player
        or session.group(3) != "M3Installed"
        or owner is None
        or int(owner.group(1)) != expected_revision
        or restored is None
        or restored.group(1).lower() != str(action_evidence["worldId"]).lower()
        or int(restored.group(2)) != action_evidence["durableCommit"]["durableActions"][1]["durableSequence"]
        or int(restored.group(3)) != expected_revision
        or tuple(map(int, restored.groups()[3:6])) != expected_position
        or readback is None
        or tuple(map(int, readback.groups()[:3])) != expected_position
        or readback.group(4).lower() != expected_player
        or chunk_state.get("position") != list(expected_position)
        or chunk_state.get("stateId") != 0
        or "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED " in runtime_output
        or "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_RELOADED " in runtime_output
        or "All dimensions are saved" not in runtime_output
    ):
        raise RuntimeError(
            "same-world fallback recovery failed to retain Java ownership or read saved Air without Rust-cell restoration"
        )
    return {
        "worldId": world_id,
        "worldName": world_name,
        "playerUuid": expected_player,
        "position": list(expected_position),
        "savedBlock": "minecraft:air",
        "savedStateId": 0,
        "participantOwner": "java",
        "rustCheckpointEmpty": True,
        "rustCellsRestored": False,
        "sameWorldAndPlayer": True,
        "serverReadWithoutWrite": True,
        "clientChunkDataReadback": chunk_state,
    }


def verify_offline_java_fallback_after_write_crash(runtime_output, client_output):
    """Bind the second Java-owned fallback setter halt to the forced Gold baseline and first receipt."""
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"

    def one(output, marker, label):
        rows = _marker_lines(output, marker)
        if len(rows) != 1:
            raise RuntimeError(f"Java fallback crash requires exactly one {label}; got {len(rows)}")
        return rows[0]

    runtime_profile = one(runtime_output, "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED ", "runtime profile")
    auth_profile = one(runtime_output, ONLINE_AUTH_MODE, "offline auth profile")
    profile_match = re.fullmatch(
        r"RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile=OfflineDurableJavaFallbackBlockBreak "
        r"mode=OFFLINE bind=(127\.0\.0\.1:\d+) proxy_ip_validation=false",
        auth_profile,
    )
    transport = one(runtime_output, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ", "Protocol 763 listener")
    if (
        "profile=offline-durable-glass-callback-java-gold-fallback-break-with-rust-receipts" not in runtime_profile
        or profile_match is None
        or transport.split()[:4]
        != [
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING",
            f"address={profile_match.group(1) if profile_match is not None else ''}",
            "protocol=763",
            "authentication=valence",
        ]
    ):
        raise RuntimeError("Java fallback after-write crash did not use its exact offline Protocol 763 profile")

    baseline = re.fullmatch(
        re.escape(PLAYER_ACTION_BASELINE_PREPARED)
        + rf"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:glass state_id=(\d+) "
        + rf"region_file_force=true region_directory_force=true region_readback=true "
        + rf"pre_mutation=true exact_player=true player_uuid=({uuid_pattern})",
        one(runtime_output, PLAYER_ACTION_BASELINE_PREPARED, "forced Glass baseline"),
    )
    snapshots = _marker_lines(runtime_output, PLAYER_ACTION_WORLD_SNAPSHOT)
    commits = _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
    client_actions = _marker_lines(client_output, "M3_PLAYER_BLOCK_BREAK_OK ")
    if len(snapshots) != 1 or len(commits) != 1 or len(client_actions) != 1:
        raise RuntimeError("fallback crash must retain only the first accepted Rust/Java/client action")
    snapshot = re.fullmatch(
        re.escape(PLAYER_ACTION_WORLD_SNAPSHOT)
        + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) idempotency_key=({uuid_pattern}) "
        + rf"sequence=(\d+) generation=(\d+) player_uuid=({uuid_pattern}) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"block=minecraft:air state_id=0 action_receipt=v1:([^ ]+) inventory_callback_receipt=none",
        snapshots[0],
    )
    commit = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id=({uuid_pattern}) "
        + rf"epoch=({uuid_pattern}) operation_sequence=(\d+) idempotency_key=({uuid_pattern}) "
        + rf"generation=(\d+) uuid=({uuid_pattern}) dimension=minecraft:overworld "
        + r"position=(?:BlockPos|class_2338|class_2339)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"expected=minecraft:glass result=minecraft:air state_id=0 "
        + r"vanilla_handler=true server_thread=true durable=false",
        commits[0],
    )
    client = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_OK position=\((-?\d+), (-?\d+), (-?\d+)\) "
        + r"glass_update=True initial_state_id=(\d+) unpaired_abort_sent=True "
        + r"acknowledged_abort_handoff=False "
        + r"start_ack=True stop_ack=True sequence_start=(\d+) sequence_end=(\d+) "
        + r"ack_sequences=(\d+),(\d+) air_update=(True|False) final_state_id=(\d+) packets=\d+",
        client_actions[0],
    )
    if baseline is None or snapshot is None or commit is None or client is None:
        raise RuntimeError("fallback crash first-action identity is malformed")
    world_id, world_name = installed_world_identity(runtime_output, "Java fallback crash action")
    position = tuple(map(int, snapshot.groups()[6:9]))
    player_uuid = snapshot.group(6).lower()
    action_receipt = re.fullmatch(
        r"(\d+):([^:]+):(\d+):(\d+):(minecraft:glass):(\d+)", snapshot.group(10)
    )
    try:
        snapshot_key = str(uuid.UUID(snapshot.group(3)))
        action_key = str(uuid.UUID(action_receipt.group(2))) if action_receipt is not None else None
        commit_key = str(uuid.UUID(commit.group(4)))
    except ValueError as error:
        raise RuntimeError("fallback crash first action contains a malformed UUID") from error
    if (
        action_receipt is None
        or snapshot.group(1).lower() != world_id.lower()
        or snapshot.group(2).lower() != commit.group(2).lower()
        or snapshot.group(5) != commit.group(5)
        or snapshot.group(5) != "1"
        or snapshot.group(6).lower() != commit.group(6).lower()
        or snapshot.group(6).lower() != player_uuid
        or tuple(map(int, baseline.groups()[:3])) != position
        or baseline.group(5).lower() != player_uuid
        or tuple(map(int, commit.groups()[6:9])) != position
        or tuple(map(int, client.groups()[:3])) != position
        or int(client.group(4)) != int(baseline.group(4))
        or action_receipt.group(1) != commit.group(3)
        or action_key != commit_key
        or action_receipt.group(5) != "minecraft:glass"
        or action_receipt.group(6) != client.group(4)
        or action_receipt.group(3) != client.group(7)
        or action_receipt.group(4) != client.group(8)
        or client.group(5) != "1"
        or client.group(6) != "3"
        or client.group(7) != "2"
        or client.group(8) != "3"
        or (client.group(9) == "True") != (int(client.group(10)) == 0)
        or int(client.group(10)) not in (0, 519)
        or int(snapshot.group(4)) <= 0
        or int(commit.group(3)) != 1
        or int(commit.group(5)) != 1
        or action_key is None
    ):
        raise RuntimeError("first Glass action did not bind its exact Rust receipt, player, and client packets")

    intent_pattern = re.compile(
        re.escape(PLAYER_ACTION_DURABLE_INTENT)
        + rf"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) action_idempotency_key=({uuid_pattern}) "
        + rf"tick_idempotency_key=({uuid_pattern}) dimension=minecraft:overworld "
        + r"position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=(minecraft:glass|minecraft:gold_block) before_state_id=(\d+) "
        + r"after=minecraft:air after_state_id=0 revision_authority=rust participant_readback=true "
        + r"file_force=true directory_force=true chunk_save_held_until_ack=true before_vanilla_write=true "
        + r"digest=([0-9a-f]{64})"
    )
    intent_rows = _marker_lines(runtime_output, PLAYER_ACTION_DURABLE_INTENT)
    intents = [intent_pattern.fullmatch(row) for row in intent_rows]
    if len(intents) != 2 or any(intent is None for intent in intents):
        raise RuntimeError("fallback crash must retain the first receipt and one exact unreceipted fallback intent")
    first_intent, fallback_intent = intents
    gate_pattern = re.compile(
        re.escape(PLAYER_ACTION_DURABILITY_GATE_ARMED)
        + r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
        + r"position=(-?\d+),(-?\d+),(-?\d+)"
    )
    gate_rows = _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_ARMED)
    gates = [gate_pattern.fullmatch(row) for row in gate_rows]
    staged_rows = _marker_lines(runtime_output, PLAYER_ACTION_DURABLE_COMMIT_STAGED)
    accepted_rows = _marker_lines(runtime_output, WORLD_COMMIT_DURABLE_ACCEPTED)
    scope_rows = _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
    receipt_rows = _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
    release_rows = _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
    accepted = re.fullmatch(
        re.escape(WORLD_COMMIT_DURABLE_ACCEPTED) + r"sequence=(\d+) revision=(\d+) durable_revision=(\d+)",
        accepted_rows[0] if len(accepted_rows) == 1 else "",
    )
    durable_receipt = re.fullmatch(
        re.escape(WORLD_DURABLE_RECEIPT)
        + rf"world_id=({uuid_pattern}) sequence=(\d+) revision=(\d+) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"after=minecraft:air after_state_id=0 global_flush=false "
        + r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        + r"participant_readback=true participant_wal_cleared=true participant_file_force=true "
        + r"participant_directory_force=true region_file_force=true region_directory_force=true "
        + r"receipt_participant_file_force=true receipt_participant_directory_force=true "
        + r"receipt_region_file_force=true receipt_region_directory_force=true "
        + r"chunk_clean_at_region_save=true digest=([0-9a-f]{64}) durable=true",
        receipt_rows[0] if len(receipt_rows) == 1 else "",
    )
    release = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        + r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
        + r"position=(-?\d+),(-?\d+),(-?\d+) durable_receipt=true",
        release_rows[0] if len(release_rows) == 1 else "",
    )
    scope = re.fullmatch(
        re.escape(WORLD_DURABLE_RECEIPT_SCOPE)
        + r"sequence=(\d+) revision=(\d+) receipt_scope=exact_participant_artifacts "
        + r"completion_scope=dimension_storage_io_barrier whole_world_flush_required=false global_flush=false "
        + r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        + r"participant_and_region_forced=true playerdata_forced_if_transition=true persisted_state_readback=true",
        scope_rows[0] if len(scope_rows) == 1 else "",
    )
    if (
        len(gates) != 2
        or any(gate is None for gate in gates)
        or len(staged_rows) != 1
        or len(accepted_rows) != 1
        or len(scope_rows) != 1
        or len(receipt_rows) != 1
        or len(release_rows) != 1
        or accepted is None
        or durable_receipt is None
        or release is None
        or scope is None
    ):
        raise RuntimeError("fallback crash emitted a missing, malformed, or premature durable receipt")
    first_gate, fallback_gate = gates
    staged = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        + r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) action_idempotency_key=([^ ]+) "
        + r"tick_idempotency_key=([^ ]+) dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        + r"rust_accepted=true intent_forced_before_mutation=true chunk_save_held_until_ack=true "
        + r"durable=false digest=([0-9a-f]{64})",
        staged_rows[0],
    )
    if (
        staged is None
        or first_intent.group(2) != "1"
        or first_intent.group(3) != "1"
        or first_intent.group(5) != snapshot_key
        or int(first_intent.group(10)) != int(baseline.group(4))
        or tuple(map(int, first_intent.groups()[5:8])) != position
        or int(first_gate.group(2)) != 1
        or int(first_gate.group(3)) != 1
        or tuple(map(int, first_gate.groups()[3:6])) != position
        or staged.groups() != (
            first_intent.group(1), first_intent.group(2), first_intent.group(3),
            first_intent.group(4), first_intent.group(5), *first_intent.groups()[5:8],
            first_intent.group(10), first_intent.group(11),
        )
        or accepted.groups() != (first_intent.group(1), first_intent.group(2), first_intent.group(2))
        or scope.groups() != (first_intent.group(1), first_intent.group(2))
        or durable_receipt.group(1).lower() != world_id.lower()
        or durable_receipt.group(2) != first_intent.group(1)
        or durable_receipt.group(3) != first_intent.group(2)
        or tuple(map(int, durable_receipt.groups()[3:6])) != position
        or durable_receipt.group(7) != first_intent.group(11)
        or release.group(1) != first_intent.group(1)
        or release.group(2) != first_intent.group(3)
        or release.group(3) != "1"
        or tuple(map(int, release.groups()[3:6])) != position
        or fallback_intent.group(2) != "2"
        or fallback_intent.group(3) != "2"
        or fallback_intent.group(9) != "minecraft:gold_block"
        or int(fallback_intent.group(10)) <= 0
        or tuple(map(int, fallback_intent.groups()[5:8])) != position
        or int(fallback_intent.group(1)) <= int(first_intent.group(1))
        or int(fallback_gate.group(2)) != 2
        or int(fallback_gate.group(3)) != 1
        or tuple(map(int, fallback_gate.groups()[3:6])) != position
        or first_gate.group(1) != first_intent.group(1)
        or fallback_gate.group(1) != fallback_intent.group(1)
        or int(first_intent.group(1)) >= int(fallback_intent.group(1))
        or not (
            runtime_output.index(PLAYER_ACTION_DURABLE_INTENT)
            < runtime_output.index(PLAYER_ACTION_DURABILITY_GATE_ARMED)
            < runtime_output.index("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
            < min(runtime_output.index(PLAYER_ACTION_DURABLE_COMMIT_STAGED), runtime_output.index(PLAYER_ACTION_WORLD_SNAPSHOT))
            < max(runtime_output.index(PLAYER_ACTION_DURABLE_COMMIT_STAGED), runtime_output.index(PLAYER_ACTION_WORLD_SNAPSHOT))
            < runtime_output.index(WORLD_COMMIT_DURABLE_ACCEPTED)
            < runtime_output.index(WORLD_DURABLE_RECEIPT_SCOPE)
            < runtime_output.index(WORLD_DURABLE_RECEIPT)
            < runtime_output.index(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
            < runtime_output.index("RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED ")
            < runtime_output.index("RS_FABRIC_M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_HALT ")
        )
    ):
        raise RuntimeError("fallback crash did not follow one exact forced receipt and one unreceipted Gold intent")

    fallback_baseline = _marker_lines(client_output, "M3_PLAYER_BLOCK_FALLBACK_BASELINE_OBSERVED ")
    fallback_sequence = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_CRASHED actions_started=2 "
        + rf"position=\({position[0]}, {position[1]}, {position[2]}\) "
        + rf"initial_state_ids={client.group(4)},(\d+) same_connection=true "
        + r"sequence_ranges=1-3,4-6 crash_after_second_stop=true",
        one(client_output, "M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_CRASHED ", "two-action crash marker"),
    )
    crash_disconnect = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT position=\((-?\d+), (-?\d+), (-?\d+)\) "
        + r"glass_update=True initial_state_id=(\d+) unpaired_abort_sent=True "
        + r"start_sent=True stop_sent=True start_ack=(True|False) stop_ack=(True|False) packets=(\d+)",
        one(client_output, "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT ", "abrupt Protocol 763 disconnect"),
    )
    baseline_update = re.fullmatch(
        r"M3_PLAYER_BLOCK_FALLBACK_BASELINE_OBSERVED position=\((-?\d+), (-?\d+), (-?\d+)\) "
        + r"previous_state_id=(\d+) state_id=(\d+) packets=(\d+)",
        fallback_baseline[0] if len(fallback_baseline) == 1 else "",
    )
    target_discovery = re.fullmatch(
        r"M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE "
        + r"position=\((-?\d+), (-?\d+), (-?\d+)\) state_id=(\d+) "
        + r"ray_entry_distance=(\d+(?:\.\d+)?) candidate_update_count=(\d+)",
        one(client_output, "M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE ", "authoritative target discovery"),
    )
    if (
        fallback_sequence is None
        or crash_disconnect is None
        or baseline_update is None
        or target_discovery is None
        or tuple(map(int, crash_disconnect.groups()[:3])) != position
        or int(crash_disconnect.group(4)) != int(fallback_intent.group(10))
        or tuple(map(int, baseline_update.groups()[:3])) != position
        or tuple(map(int, baseline_update.groups()[3:5])) != (int(client.group(4)), int(fallback_intent.group(10)))
        or int(fallback_sequence.group(1)) != int(fallback_intent.group(10))
        or int(target_discovery.group(4)) != int(client.group(4))
        or tuple(map(int, target_discovery.groups()[:3])) != position
        or float(target_discovery.group(5)) > 4.5
        or int(target_discovery.group(6)) <= 0
        or client_output.index(_marker_lines(
            client_output, "M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE "
        )[0]) > client_output.index(client_actions[0])
        or len(_marker_lines(client_output, "M3_CLIENT_HOTBAR_SLOT_SELECTED ")) != 2
    ):
        raise RuntimeError("Protocol 763 client did not observe the exact forced Gold baseline before its crashed action")

    callback_id = "rsfabric_m3_inventory_probe:unknown_server_tick_world_write"
    loaded = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_MOD_LOADED)
        + rf"enabled=true callback_id={re.escape(callback_id)} handoff_failure=none deferred_ticks=(\d+)",
        one(runtime_output, UNKNOWN_WORLD_CALLBACK_MOD_LOADED, "unknown Fabric callback Mod"),
    )
    captured = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED)
        + rf"callback_id={re.escape(callback_id)} event=PlayerBlockBreakEvents\.AFTER "
        + r"position=(-?\d+),(-?\d+),(-?\d+) before=minecraft:glass after=minecraft:air "
        + r"setter_deferred=true rust_write_permit=none",
        one(runtime_output, UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED, "unpermitted Fabric target capture"),
    )
    attempted = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT)
        + rf"callback_id={re.escape(callback_id)} event=ServerTickEvents\.END_SERVER_TICK "
        + r"setter=ServerWorld\.setBlockState position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=minecraft:air after=minecraft:gold_block delay_ticks=(\d+) "
        + r"handoff_failure=none rust_write_permit=none",
        one(runtime_output, UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT, "unpermitted Java setter"),
    )
    callback_result = re.fullmatch(
        re.escape(UNKNOWN_WORLD_CALLBACK_WRITE_RESULT)
        + rf"callback_id={re.escape(callback_id)} setter_result=true applied=true "
        + r"after=minecraft:gold_block state_id=(\d+) failure_expected=false",
        one(runtime_output, UNKNOWN_WORLD_CALLBACK_WRITE_RESULT, "Java Gold setter result"),
    )
    post_ack_task = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_POST_ACK_TASK_QUEUED "
        + r"task=java-fallback-crash-baseline run_after_tick_ack=true",
        one(
            runtime_output,
            "RS_FABRIC_M3_PLAYER_ACTION_POST_ACK_TASK_QUEUED ",
            "post-ACK Java fallback baseline task",
        ),
    )
    forced_gold_baseline = re.fullmatch(
        r"RS_FABRIC_M3_JAVA_FALLBACK_CRASH_BASELINE_FORCED "
        + rf"world_id=({uuid_pattern}) revision=(\d+) position=(-?\d+),(-?\d+),(-?\d+) "
        + r"block=minecraft:gold_block state_id=(\d+) owner=java rust_checkpoint_empty=true "
        + r"chunk_save_completed=true region_file_force=true region_directory_force=true "
        + r"exact_region_readback=true run_after_tick_ack=true",
        one(
            runtime_output,
            "RS_FABRIC_M3_JAVA_FALLBACK_CRASH_BASELINE_FORCED ",
            "forced Java-owned Gold crash baseline",
        ),
    )
    handoff = re.fullmatch(
        re.escape(WORLD_AUTHORITY_JAVA_FALLBACK)
        + r"revision=(\d+) reason=tracked-cell-java-write participant_readback=true "
        + r"rust_map_invalidated=true before_write=true",
        one(runtime_output, WORLD_AUTHORITY_JAVA_FALLBACK, "Java ownership handoff"),
    )
    prepared = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_FALLBACK_PREPARED "
        + r"position=(?:BlockPos|class_2338|class_2339)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + rf"adjacent_fixture=false exact_player=true player_uuid=({uuid_pattern})",
        one(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_FALLBACK_PREPARED ", "same-cell fallback fixture"),
    )
    tool = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_TOOL_PREPARED "
        + r"item=minecraft:diamond_pickaxe count=1 hotbar_slot=0 selected_slot=0 "
        + rf"exact_player=true player_uuid=({uuid_pattern})",
        one(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_TOOL_PREPARED ", "fallback tool"),
    )
    fallback_action = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=unsupported-block-baseline "
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"before=minecraft:gold_block before_state_id=(\d+) durable_handoff_required=true",
        one(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=unsupported-block-baseline ", "fallback route selection"),
    )
    continuity = re.fullmatch(
        r"RS_FABRIC_M3_JAVA_OWNER_MUTATION_CONTINUITY_ADMITTED revision=(\d+) "
        + r"candidate_revision=(\d+) position=(-?\d+),(-?\d+),(-?\d+) "
        + r"previous_after=(minecraft:[a-z0-9_]+) previous_after_state_id=(\d+) "
        + r"before=(minecraft:[a-z0-9_]+) before_state_id=(\d+) "
        + r"participant_owner=java rust_checkpoint_empty=true same_target=true",
        one(runtime_output, "RS_FABRIC_M3_JAVA_OWNER_MUTATION_CONTINUITY_ADMITTED ", "Java-owned revision continuity"),
    )
    if (
        callback_result is None
        or post_ack_task is None
        or forced_gold_baseline is None
        or forced_gold_baseline.group(1).lower() != world_id.lower()
        or forced_gold_baseline.group(2) != first_intent.group(2)
        or tuple(map(int, forced_gold_baseline.groups()[2:5])) != position
        or int(forced_gold_baseline.group(6)) != int(callback_result.group(1))
        or int(forced_gold_baseline.group(6)) != int(fallback_intent.group(10))
        or not (
            runtime_output.index(UNKNOWN_WORLD_CALLBACK_WRITE_RESULT)
            < runtime_output.index("RS_FABRIC_M3_PLAYER_ACTION_POST_ACK_TASK_QUEUED ")
            < runtime_output.index("RS_FABRIC_M3_JAVA_FALLBACK_CRASH_BASELINE_FORCED ")
            < runtime_output.index(PLAYER_ACTION_DURABLE_INTENT, runtime_output.index(PLAYER_ACTION_DURABLE_INTENT) + 1)
        )
    ):
        raise RuntimeError("forced Java-owned Gold crash baseline does not prove the exact saved before-state")
    if (
        loaded is None
        or int(loaded.group(1)) != 12
        or captured is None
        or tuple(map(int, captured.groups())) != position
        or attempted is None
        or tuple(map(int, attempted.groups()[:3])) != position
        or int(attempted.group(4)) < 12
        or handoff is None
        or handoff.group(1) != first_intent.group(2)
        or prepared is None
        or tuple(map(int, prepared.groups()[:3])) != position
        or prepared.group(4).lower() != player_uuid
        or tool is None
        or tool.group(1).lower() != player_uuid
        or fallback_action is None
        or tuple(map(int, fallback_action.groups()[:3])) != position
        or int(fallback_action.group(4)) != int(callback_result.group(1))
        or int(fallback_action.group(4)) != int(fallback_intent.group(10))
        or continuity is None
        or continuity.group(1) != first_intent.group(2)
        or continuity.group(2) != fallback_intent.group(2)
        or tuple(map(int, continuity.groups()[2:5])) != position
        or continuity.group(6) != "minecraft:air"
        or int(continuity.group(7)) != 0
        or continuity.group(8) != "minecraft:gold_block"
        or int(continuity.group(9)) != int(fallback_intent.group(10))
        or any(
            callback_id in line
            for line in runtime_output.splitlines()
            if "RS_FABRIC_M3_RUST_WORLD_CALLBACK_WRITE_AUTHORIZED" in line
        )
    ):
        raise RuntimeError("unknown Fabric setter did not hand the exact tracked cell to Java before Gold was written")

    fallback_write = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED generation=(\d+) "
        + rf"operation_sequence=(\d+) idempotency_key=({uuid_pattern}) dimension=minecraft:overworld "
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"before=minecraft:gold_block before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        + r"ownership_handoff_before_write=true vanilla_writer=true",
        one(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED ", "fallback write authorization"),
    )
    crash = re.fullmatch(
        r"RS_FABRIC_M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_HALT exit=89 "
        + rf"tick_sequence=(\d+) operation_sequence=(\d+) world_id=({uuid_pattern}) epoch=({uuid_pattern}) "
        + rf"generation=(\d+) dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=minecraft:gold_block before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        + r"setter_return=true region_file_force=false durable_receipt=false packet_gate_released=false",
        one(runtime_output, "RS_FABRIC_M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_HALT ", "setter-return halt"),
    )
    if (
        fallback_write is None
        or crash is None
        or fallback_write.group(1) != "1"
        or fallback_write.group(2) != "2"
        or fallback_write.group(3) != fallback_intent.group(4)
        or tuple(map(int, fallback_write.groups()[3:6])) != position
        or int(fallback_write.group(7)) != int(fallback_intent.group(10))
        or int(crash.group(1)) != int(fallback_intent.group(1))
        or crash.group(2) != "2"
        or crash.group(3).lower() != world_id.lower()
        or crash.group(4).lower() != snapshot.group(2).lower()
        or crash.group(5) != "1"
        or tuple(map(int, crash.groups()[5:8])) != position
        or int(crash.group(9)) != int(fallback_intent.group(10))
        or len(_marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK ")) != 1
        or len(_marker_lines(runtime_output, "RS_FABRIC_M3_JAVA_OWNER_MUTATION_CONTINUITY_ADMITTED ")) != 1
        or len(_marker_lines(runtime_output, "RS_FABRIC_M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_HALT ")) != 1
        or len(_marker_lines(runtime_output, PLAYER_ACTION_WORLD_CHANGE)) != 1
    ):
        raise RuntimeError("Java setter halt did not bind the unreceipted v3 Gold-to-Air write to its exact owner and action")

    return {
        "worldId": world_id,
        "worldName": world_name,
        "epoch": snapshot.group(2),
        "playerUuid": player_uuid,
        "sessionGenerations": [1],
        "completedSessions": 0,
        "position": list(position),
        "positions": [list(position), list(position)],
        "snapshotIdempotencyKeys": [snapshot_key],
        "actionIdempotencyKeys": [action_key, fallback_write.group(3)],
        "initialGlassStateId": int(client.group(4)),
        "fallbackBaselineBlock": "minecraft:gold_block",
        "fallbackBaselineStateId": int(fallback_intent.group(10)),
        "fallbackBaselineForced": {
            "revision": int(forced_gold_baseline.group(2)),
            "regionFileForce": True,
            "regionDirectoryForce": True,
            "exactRegionReadback": True,
            "afterAcknowledgedTick": True,
        },
        "firstActionDurableReceipt": {
            "sequence": int(first_intent.group(1)),
            "revision": int(first_intent.group(2)),
            "operationSequence": int(first_intent.group(3)),
            "digest": durable_receipt.group(7),
            "packetGateReleasedAfterReceipt": True,
        },
        "pendingFallbackIntent": {
            "tickSequence": int(fallback_intent.group(1)),
            "revision": int(fallback_intent.group(2)),
            "operationSequence": int(fallback_intent.group(3)),
            "idempotencyKey": fallback_intent.group(4),
            "digest": fallback_intent.group(11),
        },
        "fallbackWrite": {
            "version": 3,
            "beforeBlock": "minecraft:gold_block",
            "beforeStateId": int(fallback_intent.group(10)),
            "afterBlock": "minecraft:air",
            "afterStateId": 0,
            "setterReturned": True,
            "regionFileForced": False,
            "durableReceipt": False,
            "packetGateReleased": False,
        },
        "clientSawGoldBaseline": True,
        "sameConnectionSequentialActions": True,
        "sameCellJavaFallback": True,
        "clientDisconnect": {
            "abrupt": True,
            "reason": "server-process-halted-after-java-fallback-setter-return",
            "fallbackInitialStateId": int(crash_disconnect.group(4)),
        },
    }


def verify_offline_java_fallback_after_write_crash_client_report(report_data, action_evidence):
    """Cross-check both fallback actions against the bounded Protocol 763 JSON report."""
    status = report_data.get("status")
    login = report_data.get("login")
    actions = login.get("playerActions") if isinstance(login, dict) else None
    if (
        not isinstance(status, dict)
        or not isinstance(status.get("version"), dict)
        or status["version"].get("protocol") != 763
        or not isinstance(login, dict)
        or login.get("loginSuccessPackets") != 1
        or login.get("gameJoinPackets") != 1
        or not isinstance(actions, list)
        or len(actions) != 2
        or login.get("playerAction") != actions[0]
    ):
        raise RuntimeError("fallback crash JSON report does not contain exactly two actions in one Protocol 763 login")
    first, fallback = actions
    if (
        not isinstance(first, dict)
        or not isinstance(fallback, dict)
        or first.get("position") != action_evidence["position"]
        or first.get("initialBlockId") != "minecraft:glass"
        or first.get("expectedInitialStateId") != action_evidence["initialGlassStateId"]
        or first.get("unmatchedAbortSequence") != 1
        or first.get("startSequence") != 2
        or first.get("stopSequence") != 3
        or first.get("acknowledgedSequences") != [2, 3]
        or first.get("abruptDisconnect") is True
        or first.get("finalStateId") not in (0, action_evidence["fallbackBaselineStateId"])
        or fallback.get("position") != action_evidence["position"]
        or fallback.get("expectedInitialStateId") != action_evidence["fallbackBaselineStateId"]
        or fallback.get("unmatchedAbortSequence") != 4
        or fallback.get("startSequence") != 5
        or fallback.get("stopSequence") != 6
        or fallback.get("acknowledgedSequences") != [5]
        or fallback.get("abruptDisconnect") is not True
        or fallback.get("glassUpdateObserved") is not True
        or not isinstance(first.get("initialBlockUpdates"), list)
        or not any(
            isinstance(update, dict)
            and update.get("position") == action_evidence["position"]
            and update.get("stateId") == action_evidence["initialGlassStateId"]
            for update in first["initialBlockUpdates"]
        )
        or not isinstance(fallback.get("initialBlockUpdates"), list)
        or not any(
            isinstance(update, dict)
            and update.get("position") == action_evidence["position"]
            and update.get("stateId") == action_evidence["fallbackBaselineStateId"]
            for update in fallback["initialBlockUpdates"]
        )
    ):
        raise RuntimeError("fallback crash JSON report diverges from the exact first Glass and second Gold actions")
    baseline_updates = login.get("fallbackBaselineUpdates")
    if (
        not isinstance(baseline_updates, list)
        or not any(
            isinstance(update, dict)
            and update.get("position") == action_evidence["position"]
            and update.get("stateId") == action_evidence["fallbackBaselineStateId"]
            for update in baseline_updates
        )
    ):
        raise RuntimeError("fallback crash JSON report did not retain the exact Java-owned Gold state update")
    return {
        "protocol": 763,
        "loginSuccessPackets": 1,
        "gameJoinPackets": 1,
        "actions": actions,
        "fallbackBaselineUpdates": baseline_updates,
    }


def verify_offline_java_fallback_after_write_crash_recovery(
    runtime_output,
    action_evidence,
    chunk_state,
):
    """Require the forced Java-owned Gold baseline after discarding the unreceipted setter result."""
    world_id, world_name = installed_world_identity(runtime_output, "Java fallback crash recovery")
    if world_id != action_evidence["worldId"] or world_name != action_evidence["worldName"]:
        raise RuntimeError("Java fallback crash recovery opened a different saved world")
    expected_position = tuple(action_evidence["position"])
    expected_player = str(action_evidence["playerUuid"]).lower()
    expected_state = int(action_evidence["fallbackBaselineStateId"])
    pending = action_evidence["pendingFallbackIntent"]

    recovered_rows = _marker_lines(runtime_output, WORLD_COMMIT_INTENT_RECOVERED)
    recovered = re.fullmatch(
        re.escape(WORLD_COMMIT_INTENT_RECOVERED)
        + rf"outcome=discarded revision={pending['revision']} live_matches=saved-before "
        + rf"world_id=({re.escape(world_id)}) sequence={pending['tickSequence']} "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + rf"before=minecraft:gold_block before_state_id={expected_state} "
        + r"after=minecraft:air after_state_id=0 digest=([0-9a-f]{64})",
        recovered_rows[0] if len(recovered_rows) == 1 else "",
    )
    resolution_rows = _marker_lines(runtime_output, WORLD_COMMIT_RECOVERY_RESOLVED)
    resolution = re.fullmatch(
        re.escape(WORLD_COMMIT_RECOVERY_RESOLVED)
        + rf"outcome=discarded revision={pending['revision']} block=minecraft:air "
        + r"region_file_force=true region_directory_force=true participant_readback=true "
        + r"participant_file_force=true participant_directory_force=true region_file_absent=false "
        + rf"digest=({re.escape(pending['digest'])}) world_id=({re.escape(world_id)}) "
        + rf"sequence={pending['tickSequence']} dimension=minecraft:overworld "
        + r"position=(-?\d+),(-?\d+),(-?\d+) before=minecraft:gold_block "
        + rf"before_state_id={expected_state} after=minecraft:air after_state_id=0",
        resolution_rows[0] if len(resolution_rows) == 1 else "",
    )
    owner_rows = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED ",
    )
    owner = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=(\d+) "
        + r"revision_baseline_restored=true rust_cells_restored=false "
        + r"rust_map_invalidated=true live_receipt_match_required=false",
        owner_rows[0] if len(owner_rows) == 1 else "",
    )
    baseline_rows = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED ",
    )
    baseline = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED "
        + rf"world_id=({re.escape(world_id)}) sequence=(\d+) revision=(\d+) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"after=minecraft:air after_state_id=0 checkpoint_present=false "
        + r"baseline_route=java-owner-revision digest=([0-9a-f]{64})",
        baseline_rows[0] if len(baseline_rows) == 1 else "",
    )
    readback_rows = _marker_lines(runtime_output, PLAYER_ACTION_PERSISTENCE_RELOADED)
    readback = re.fullmatch(
        re.escape(PLAYER_ACTION_PERSISTENCE_RELOADED)
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + rf"block=minecraft:gold_block state_id={expected_state} loaded=true write=false "
        + r"view_match=false exact_player=true player_uuid=([0-9a-fA-F-]{36})",
        readback_rows[0] if len(readback_rows) == 1 else "",
    )
    empty_inventory_rows = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY ",
    )
    empty_inventory = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY phase=verify-empty "
        + rf"uuid=({re.escape(expected_player)}) packet_id=\d+ window_id=0 slot_count=46 "
        + r"all_slots_empty=true exact_player=true",
        empty_inventory_rows[0] if len(empty_inventory_rows) == 1 else "",
    )
    session_rows = _marker_lines(runtime_output, SESSION_COMPLETE)
    session = re.fullmatch(
        re.escape(SESSION_COMPLETE)
        + r" generation=1 uuid=([0-9a-fA-F-]{36}) username=M3Installed "
        + r"rust_packets_to_java=\d+ java_packets_to_rust=\d+ java_outbound_bytes=\d+ "
        + r"rust_disconnect=true java_close=true",
        session_rows[0] if len(session_rows) == 1 else "",
    )
    if (
        recovered is None
        or resolution is None
        or recovered.group(1).lower() != world_id.lower()
        or tuple(map(int, recovered.groups()[1:4])) != expected_position
        or recovered.group(5) != pending["digest"]
        or tuple(map(int, resolution.groups()[2:5])) != expected_position
        or owner is None
        or int(owner.group(1)) != action_evidence["firstActionDurableReceipt"]["revision"]
        or baseline is None
        or baseline.group(1).lower() != world_id.lower()
        or int(baseline.group(2)) != action_evidence["firstActionDurableReceipt"]["sequence"]
        or int(baseline.group(3)) != action_evidence["firstActionDurableReceipt"]["revision"]
        or tuple(map(int, baseline.groups()[3:6])) != expected_position
        or baseline.group(7) != action_evidence["firstActionDurableReceipt"]["digest"]
        or readback is None
        or tuple(map(int, readback.groups()[:3])) != expected_position
        or readback.group(4).lower() != expected_player
        or empty_inventory is None
        or session is None
        or session.group(1).lower() != expected_player
        or chunk_state.get("position") != list(expected_position)
        or chunk_state.get("stateId") != expected_state
        or "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED " in runtime_output
        or "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_RELOADED " in runtime_output
        or _marker_lines(runtime_output, PLAYER_ACTION_WORLD_SNAPSHOT)
        or _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
        or _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        or not (
            runtime_output.index(recovered_rows[0])
            < runtime_output.index(resolution_rows[0])
            < runtime_output.index(baseline_rows[0])
            < runtime_output.index(owner_rows[0])
            < runtime_output.index(readback_rows[0])
            < runtime_output.index(empty_inventory_rows[0])
        )
        or "All dimensions are saved" not in runtime_output
    ):
        raise RuntimeError(
            "same-world crash recovery did not discard the unreceipted Air write and read back Java-owned Gold"
        )
    return {
        "worldId": world_id,
        "worldName": world_name,
        "playerUuid": expected_player,
        "position": list(expected_position),
        "unreceiptedFallbackIntentDiscarded": True,
        "savedBlock": "minecraft:gold_block",
        "savedStateId": expected_state,
        "participantOwner": "java",
        "rustCheckpointEmpty": True,
        "rustCellsRestored": False,
        "sameWorldAndPlayer": True,
        "serverReadWithoutWrite": True,
        "clientChunkDataReadback": chunk_state,
    }


def verify_offline_durable_inventory_callback_recovery(
    runtime_output, client_output, action_evidence, *, require_durable_receipt=True
):
    """Verify recovery readbacks and the subsequent normal vanilla shutdown save."""
    durable_commit = action_evidence.get("durableCommit")
    intent = durable_commit.get("durableIntent") if isinstance(durable_commit, dict) else None
    callback = action_evidence.get("inventoryCallback")
    if (
        action_evidence.get("durableReceipt") is not require_durable_receipt
        or not isinstance(intent, dict)
        or not isinstance(callback, dict)
    ):
        raise RuntimeError("offline inventory recovery has an unexpected receipt outcome or incomplete callback identity")

    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    expected_world = str(action_evidence["worldId"]).lower()
    expected_uuid = str(action_evidence["playerUuid"]).lower()
    expected_position = tuple(action_evidence["position"])
    generation = action_evidence.get("reloadSessionGeneration", 1)
    username = action_evidence.get("username", "M3Installed")
    if type(generation) is not int or generation <= 0 or not isinstance(username, str):
        raise RuntimeError("offline durable reload has no exact Rust generation or player username")
    expected_packet = callback.get("clientObservedPacketId", callback.get("expectedInventoryPacketId"))
    expected_item = callback.get("clientObservedItemId", callback.get("expectedInventoryItemId"))
    if (
        type(expected_packet) is not int
        or not 0 <= expected_packet <= 255
        or type(expected_item) is not int
        or expected_item <= 0
    ):
        raise RuntimeError("offline durable reload lacks exact inventory packet and item registry IDs")

    capability_rows = [
        line for line in runtime_output.splitlines()
        if line.startswith(PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY)
    ]
    baseline_rows = [
        line for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED ")
    ]
    baseline = re.fullmatch(
        rf"RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED world_id=([0-9a-fA-F-]{{36}}) "
        + r"sequence=(\d+) revision=(\d+) dimension=minecraft:overworld "
        + r"position=(-?\d+),(-?\d+),(-?\d+) after=minecraft:air after_state_id=0 "
        + r"checkpoint_present=true digest=([0-9a-f]{64})",
        baseline_rows[0] if len(baseline_rows) == 1 else "",
    )
    readback_rows = [
        line for line in runtime_output.splitlines()
        if line.startswith(PLAYER_ACTION_PERSISTENCE_RELOADED)
    ]
    readback = re.fullmatch(
        re.escape(PLAYER_ACTION_PERSISTENCE_RELOADED)
        + rf"position=(?:BlockPos|class_2338)\{{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}} "
        + r"block=minecraft:air state_id=0 loaded=true write=false view_match=false "
        + rf"exact_player=true player_uuid=({uuid_pattern})",
        readback_rows[0] if len(readback_rows) == 1 else "",
    )
    session_rows = [
        line for line in runtime_output.splitlines()
        if line.startswith(SESSION_COMPLETE)
    ]
    session = re.fullmatch(
        rf"{re.escape(SESSION_COMPLETE)}\s+generation=(\d+) uuid=({uuid_pattern}) username={re.escape(username)} "
        + r"rust_packets_to_java=\d+ java_packets_to_rust=\d+ java_outbound_bytes=\d+ "
        + r"rust_disconnect=true java_close=true",
        session_rows[0] if len(session_rows) == 1 else "",
    )
    inventory_rows = [
        line for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER ")
    ]
    inventory = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload uuid=({uuid_pattern}) "
        + r"packet_id=(\d+) inventory_slot=0 screen_slot=36 item=minecraft:diamond item_id=(\d+) "
        + r"count=1 empty_other_slots=true exact_player=true",
        inventory_rows[0] if len(inventory_rows) == 1 else "",
    )
    mod_rows = [
        line for line in runtime_output.splitlines()
        if line.startswith(INVENTORY_CALLBACK_MOD_LOADED)
    ]
    mod = re.fullmatch(
        re.escape(INVENTORY_CALLBACK_MOD_LOADED)
        + r"enabled=true callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        + r"domain=player_inventory slot=0 item_id=(\d+) inventory_packet_id=(\d+) off_thread_fault=false",
        mod_rows[0] if len(mod_rows) == 1 else "",
    )
    inventory_packets = [
        line for line in client_output.splitlines()
        if line.startswith(INVENTORY_SYNC_RECEIVED)
    ]
    inventory_packet = re.fullmatch(
        r"INVENTORY_SYNC_RECEIVED packet_id=(\d+) window_id=0 revision=\d+ slot_count=46 "
        + r"slot=36 item_id=(\d+) count=1 observations=\d+",
        inventory_packets[-1] if inventory_packets else "",
    )
    air_updates = [
        line for line in client_output.splitlines()
        if line.startswith(f"BLOCK_UPDATE_RECEIVED position={expected_position} ")
        and "state_id=0" in line
    ]
    world_id, world_name = installed_world_identity(runtime_output, "offline durable callback reload")
    readback_complete_offset = max(
        runtime_output.find(readback_rows[0]) if readback_rows else -1,
        runtime_output.find(inventory_rows[0]) if inventory_rows else -1,
    )
    shutdown_save_markers = (
        "Saving players",
        "Saving worlds",
        f"Saving chunks for level 'ServerLevel[{world_name}]'/minecraft:overworld",
        f"Saving chunks for level 'ServerLevel[{world_name}]'/minecraft:the_end",
        f"Saving chunks for level 'ServerLevel[{world_name}]'/minecraft:the_nether",
        "ThreadedAnvilChunkStorage: All dimensions are saved",
    )
    shutdown_save_offsets = tuple(runtime_output.find(marker) for marker in shutdown_save_markers)
    forbidden_markers = (
        PLAYER_ACTION_BASELINE_PREPARED,
        PLAYER_ACTION_WORLD_SNAPSHOT,
        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
        PLAYER_ACTION_WORLD_CHANGE,
        PLAYER_ACTION_DURABLE_INTENT,
        PLAYER_ACTION_DURABLE_COMMIT_STAGED,
        PLAYER_ACTION_DURABILITY_GATE_ARMED,
        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
        WORLD_COMMIT_DURABLE_ACCEPTED,
        WORLD_DURABLE_RECEIPT,
        WORLD_DURABLE_RECEIPT_SCOPE,
        WORLD_COMMIT_INTENT_RECOVERED,
        WORLD_COMMIT_RECOVERY_RESOLVED,
        INVENTORY_CALLBACK_COMMITTED,
    )
    inventory_callback_summary = [
        line for line in runtime_output.splitlines()
        if line.startswith(INVENTORY_CALLBACK_SUMMARY)
    ]
    runtime_profile = next(
        (line for line in runtime_output.splitlines()
         if line.startswith("RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED ")),
        "",
    )
    if (
        capability_rows != [f"{PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}java_policy_enabled=false recovery_only=true"]
        or baseline is None
        or readback is None
        or session is None
        or inventory is None
        or mod is None
        or inventory_packet is None
        or len(air_updates) != 1
        or any(runtime_output.count(marker) != 1 for marker in shutdown_save_markers)
        or readback_complete_offset < 0
        or any(offset <= readback_complete_offset for offset in shutdown_save_offsets)
        or tuple(sorted(shutdown_save_offsets[:3])) != shutdown_save_offsets[:3]
        or shutdown_save_offsets[-1] <= max(shutdown_save_offsets[:-1])
        or any(marker in runtime_output for marker in forbidden_markers)
        or inventory_callback_summary
        != [f"{INVENTORY_CALLBACK_SUMMARY}count=0 receipt_pending=false"]
        or "profile=offline-durable-callback-recovery" not in runtime_profile
        or world_id.lower() != expected_world
        or world_name != action_evidence["worldName"]
        or baseline.group(1).lower() != expected_world
        or int(baseline.group(2)) != intent["sequence"]
        or int(baseline.group(3)) != intent["revision"]
        or tuple(map(int, baseline.groups()[3:6])) != expected_position
        or baseline.group(7) != intent["digest"]
        or tuple(map(int, readback.groups()[:3])) != expected_position
        or readback.group(4).lower() != expected_uuid
        or int(session.group(1)) != generation
        or session.group(2).lower() != expected_uuid
        or inventory.group(1).lower() != expected_uuid
        or int(inventory.group(2)) != expected_packet
        or int(inventory.group(3)) != expected_item
        or mod.group(1) != inventory.group(3)
        or mod.group(2) != inventory.group(2)
        or int(inventory_packet.group(1)) != expected_packet
        or int(inventory_packet.group(2)) != expected_item
    ):
        raise RuntimeError(
            "offline durable restart did not verify exact Air/Diamond readbacks before the normal vanilla shutdown save"
        )
    return {
        "recoveryOnlyCapability": True,
        "sameWorld": True,
        "samePlayerUuid": True,
        "baselineSequence": int(baseline.group(2)),
        "baselineRevision": int(baseline.group(3)),
        "worldReadbackWriteFlagFalse": True,
        "inventoryReadbackMatchesSavedPlayerdata": True,
        "newM3ActionWriteMarkersAbsent": True,
        "normalVanillaShutdownSaveCompletedAfterReadback": True,
        "clientSawAir": True,
        "clientSawDiamond": True,
        "inventoryPacketId": expected_packet,
        "diamondItemId": expected_item,
    }


def player_action_position_from_client_output(client_output):
    actions = [
        line
        for line in client_output.splitlines()
        if line.startswith("M3_PLAYER_BLOCK_BREAK_OK ")
    ]
    match = re.match(
        r"M3_PLAYER_BLOCK_BREAK_OK position=\((-?\d+), (-?\d+), (-?\d+)\) ",
        actions[0] if len(actions) == 1 else "",
    )
    if match is None:
        raise RuntimeError("Protocol 763 client did not report exactly one exact M3 block-action position")
    return tuple(map(int, match.groups()))


def verify_same_player_reconnect(output, reconnect_client_output, *, player_uuid, position):
    retired_sessions = [
        line
        for line in output.splitlines()
        if line.startswith("RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED ")
    ]
    if len(retired_sessions) != 2:
        raise RuntimeError("same-server reconnect must retire exactly two Rust/Java player sessions")
    retired_rows = [
        re.fullmatch(
            r"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=(\d+) uuid=([^ ]+) "
            r"username=([^ ]+) rust_packets_to_java=\d+ java_packets_to_rust=\d+ "
            r"java_outbound_bytes=\d+ rust_disconnect=true java_close=true",
            line,
        )
        for line in retired_sessions
    ]
    if (
        any(row is None for row in retired_rows)
        or [(row.group(1), row.group(2), row.group(3)) for row in retired_rows]
        != [("1", player_uuid, "M3Installed"), ("2", player_uuid, "M3Installed")]
        or output.index(retired_sessions[0]) >= output.index(retired_sessions[1])
    ):
        raise RuntimeError("same-player reconnect did not retire the same UUID in ordered generations 1 then 2")

    summary = [
        line
        for line in output.splitlines()
        if line.startswith("RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE ")
    ]
    summary_match = re.fullmatch(
        r"RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 session_limit=2 "
        r"generations=1,2 rust_grants=(\d+) java_acks=(\d+) failure=None",
        summary[0] if len(summary) == 1 else "",
    )
    tick_summary = re.search(
        r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
        r"rust_grants=(\d+) java_acks=(\d+) failure=None",
        output,
    )
    if (
        summary_match is None
        or tick_summary is None
        or summary_match.groups() != tick_summary.groups()
    ):
        raise RuntimeError("same-server reconnect summary does not match the completed Rust/Java tick counts")

    retained_target_lines = [
        line
        for line in output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_INTERACTION_TARGET_RETAINED ")
    ]
    retained_target = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_INTERACTION_TARGET_RETAINED position=(?:BlockPos|class_2338)"
        r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} block=minecraft:air state_id=0 "
        r"loaded=true write=false exact_player=true player_uuid=([^ ]+)",
        retained_target_lines[0] if len(retained_target_lines) == 1 else "",
    )
    if (
        retained_target is None
        or tuple(map(int, retained_target.groups()[0:3])) != tuple(position)
        or retained_target.group(4) != player_uuid
    ):
        raise RuntimeError("same-server reconnect did not retain the exact server-side Air target without a write")

    expected_position = f"({position[0]}, {position[1]}, {position[2]})"
    air_updates = [
        line
        for line in reconnect_client_output.splitlines()
        if line.startswith(f"BLOCK_UPDATE_RECEIVED position={expected_position} ")
        and "state_id=0" in line
    ]
    if (
        "LOGIN_AND_CHUNKS_OK" not in reconnect_client_output
        or "M3_CLIENT_HOLD_OPEN_COMPLETE" not in reconnect_client_output
        or not air_updates
        or "M3_PLAYER_BLOCK_BREAK_OK" in reconnect_client_output
    ):
        raise RuntimeError(
            "the reconnected same-player client did not observe the prior Air state without another action"
        )
    return {
        "samePlayerUuid": player_uuid,
        "generations": [1, 2],
        "sameServerWorld": True,
        "serverRetainedAirWithoutWrite": True,
        "secondSessionObservedAirAt": list(position),
        "secondSessionPerformedNoBlockAction": True,
        "sessionRetirements": 2,
        "rustGrants": int(summary_match.group(1)),
        "javaAcknowledgements": int(summary_match.group(2)),
    }


def target_chunk_block_state(report, position, expected_state_id, label):
    if not isinstance(report, dict) or not isinstance(report.get("login"), dict):
        raise RuntimeError(f"{label} Protocol 763 report is missing its login observations")
    version = report.get("status", {}).get("version") if isinstance(report.get("status"), dict) else None
    if not isinstance(version, dict) or version.get("protocol") != 763:
        raise RuntimeError(f"{label} report is not from the expected Protocol 763 server")
    login = report["login"]
    chunk_states = login.get("chunkBlockStates")
    if not isinstance(chunk_states, list):
        raise RuntimeError(f"{label} Protocol 763 report has no decoded chunk block states")
    target_position = list(position)
    target_chunk = [position[0] // 16, position[2] // 16]
    matching = [
        observation
        for observation in chunk_states
        if isinstance(observation, dict) and observation.get("position") == target_position
    ]
    if not matching:
        raise RuntimeError(
            f"{label} Protocol 763 client did not decode the target position {target_position} from Chunk Data"
        )
    unique_chunks = login.get("uniqueChunkCoordinates")
    if not isinstance(unique_chunks, list) or target_chunk not in unique_chunks:
        raise RuntimeError(f"{label} client did not report the target chunk among received chunks")
    if any(
        observation.get("chunk") != target_chunk
        or observation.get("stateId") != expected_state_id
        or not isinstance(observation.get("packetBodySha256"), str)
        or re.fullmatch(r"[0-9a-f]{64}", observation["packetBodySha256"]) is None
        for observation in matching
    ):
        raise RuntimeError(
            f"{label} Chunk Data observations do not all prove state {expected_state_id} "
            f"at {target_position}: {matching}"
        )
    return {
        "position": target_position,
        "chunk": target_chunk,
        "stateId": expected_state_id,
        "observations": len(matching),
        "allObservationsMatched": True,
    }


def reserve_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def online_player_action_profile_modes(args):
    durable_player_action = any(
        (
            args.online_auth_durable_player_action,
            args.online_auth_durable_player_action_and_reload,
            args.online_auth_durable_unknown_callback_handoff_and_reload,
            args.online_auth_durable_fabric_callback_and_reload,
            args.online_auth_durable_fabric_callback_after_write_crash_and_reload,
            args.online_auth_durable_player_inventory_callback_and_reload,
            args.online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload,
            args.online_auth_durable_player_inventory_callback_after_vanilla_playerdata_backup_crash_and_reload,
        )
    )
    online_auth = any(
        (
            args.online_auth_real_client,
            args.online_auth_player_action,
            args.online_auth_player_inventory_callback_and_reload,
            durable_player_action,
        )
    )
    return online_auth, durable_player_action


def remove_owned_fixture(fixture):
    if fixture.is_symlink() or not fixture.is_dir():
        return
    marker = fixture / FIXTURE_MARKER_NAME
    if marker.is_symlink() or not marker.is_file():
        return
    if marker.read_text(encoding="ascii") == FIXTURE_MARKER_CONTENT:
        shutil.rmtree(fixture)


def install_fixture(
    source,
    destination,
    frontend_jar,
    java_port,
    run_id,
    inventory_probe_mod=None,
    *,
    java_online_mode=False,
    world_seed=None,
):
    required = (
        "fabric-server-launch.jar",
        "fabric-server-launcher.properties",
        "server.jar",
        "libraries",
        "mods",
        "eula.txt",
    )
    missing = [name for name in required if not (source / name).exists()]
    if missing:
        raise ValueError(f"installed Fabric source is missing required inputs: {missing}")

    destination.mkdir(parents=True)
    try:
        (destination / FIXTURE_MARKER_NAME).write_text(FIXTURE_MARKER_CONTENT, encoding="ascii")
    except BaseException:
        shutil.rmtree(destination)
        raise
    for name in required:
        origin = source / name
        target = destination / name
        if origin.is_dir():
            shutil.copytree(origin, target)
        else:
            shutil.copy2(origin, target)

    mods = destination / "mods"
    for candidate in mods.glob("rs-fabric-frontend-*.jar"):
        candidate.unlink()
    shutil.copy2(frontend_jar, mods / frontend_jar.name)
    if inventory_probe_mod is not None:
        shutil.copy2(inventory_probe_mod, mods / inventory_probe_mod.name)
    properties = [
        f"level-name=rs-fabric-m3-{run_id}",
        "server-ip=127.0.0.1",
        f"server-port={java_port}",
        f"online-mode={str(java_online_mode).lower()}",
        "motd=RS-Fabric isolated M3 installed profile",
        "enable-rcon=false",
        "enable-query=false",
        "view-distance=3",
        "simulation-distance=3",
    ]
    if world_seed is not None:
        properties.append(f"level-seed={world_seed}")
    (destination / "server.properties").write_text("\n".join(properties) + "\n", encoding="ascii")


def run_checked(command, cwd, environment, log_path, timeout):
    with log_path.open("wb") as log:
        subprocess.run(
            command,
            cwd=cwd,
            env=environment,
            stdout=log,
            stderr=subprocess.STDOUT,
            check=True,
            timeout=timeout,
        )


def capture_observer_report(output, evidence_directory, name):
    lines = [line for line in output.splitlines() if line.startswith(OBSERVER_REPORT_RESERVED)]
    if len(lines) != 1:
        raise RuntimeError(f"{name} runtime did not reserve exactly one post-Mixin observer report")
    source = Path(lines[0][len(OBSERVER_REPORT_RESERVED) :])
    if not source.is_file():
        raise RuntimeError(f"{name} runtime did not publish its observer report: {source}")
    destination = evidence_directory / f"{name}-observer-report.json"
    shutil.copy2(source, destination)
    data = json.loads(destination.read_text(encoding="utf-8"))
    expected = {
        "schemaVersion": 1,
        "capturePoint": "class-definition-input",
        "probeClass": "net/minecraft/server/MinecraftServer",
        "probeMarkerObserved": True,
        "inFlightClassObservationCount": 0,
        "droppedClassCount": 0,
        "oversizedClassFileCount": 0,
        "mixinMethodObservationsComplete": True,
    }
    mismatches = {key: (data.get(key), value) for key, value in expected.items() if data.get(key) != value}
    if mismatches or data.get("capturedClassCount", 0) <= 0:
        raise RuntimeError(f"{name} post-Mixin observer report is incomplete: {mismatches}")
    source.unlink()
    source.with_name(source.name + ".lock").unlink(missing_ok=True)
    return {
        "path": destination.name,
        "sha256": sha256(destination),
        "capturedClassCount": data["capturedClassCount"],
        "observedMixinMethodCount": data["observedMixinMethodCount"],
        "mixinMethodObservationsComplete": data["mixinMethodObservationsComplete"],
    }


def inventory_probe_ids(output, *, expected_off_thread_fault):
    lines = [line for line in output.splitlines() if line.startswith(INVENTORY_CALLBACK_MOD_LOADED)]
    match = (
        re.fullmatch(
            r"RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED enabled=(true|false) "
            r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            r"domain=player_inventory slot=0 item_id=(\d+) inventory_packet_id=(\d+) "
            r"off_thread_fault=(true|false)",
            lines[0] if len(lines) == 1 else "",
        )
    )
    if match is None or (match.group(4) == "true") != expected_off_thread_fault:
        raise RuntimeError(f"inventory callback probe Mod startup evidence is malformed: {lines}")
    return {"itemId": int(match.group(2)), "packetId": int(match.group(3))}


def verify_m3_java_listener(output, *, properties_sha256, java_port, online_mode):
    lines = [line for line in output.splitlines() if line.startswith(JAVA_LISTENER_VERIFIED)]
    match = re.fullmatch(
        re.escape(JAVA_LISTENER_VERIFIED)
        + r" bind=127\.0\.0\.1:(\d+) properties_sha256=([0-9a-f]{64}) "
        + r"online_mode=(true|false) rcon_listener=disabled query_listener=disabled",
        lines[0] if len(lines) == 1 else "",
    )
    if (
        match is None
        or int(match.group(1)) != java_port
        or match.group(2) != properties_sha256
        or (match.group(3) == "true") != online_mode
    ):
        raise RuntimeError(
            "M3 runtime did not verify the exact authorized loopback Java listener mode: "
            f"expected bind=127.0.0.1:{java_port} properties_sha256={properties_sha256} "
            f"online_mode={str(online_mode).lower()}, observed={lines}"
        )
    return lines[0]


def m3_java_server_listener_evidence(*, bind, properties_sha256, online_mode):
    return {
        "javaServerOnlineMode": online_mode,
        "javaServerListener": {
            "bind": bind,
            "serverPropertiesSha256": properties_sha256,
            "verifiedByJavaRuntime": True,
            "onlineMode": online_mode,
            "sessionAuthenticationOwner": "valence-online" if online_mode else "loopback-offline-test-only",
            "rconListener": "disabled",
            "queryListener": "disabled",
        },
    }


def verify_m3_world_domain_ownership(
    output,
    *,
    label,
    interrupted_action_failure=False,
    active_player_dimension="minecraft:overworld",
    dimension_travel_activity=None,
):
    """Correlate the configured Rust/Java time owner with the emitted per-domain map."""
    ready_rows = _marker_lines(
        output, "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY "
    )
    ready = re.fullmatch(
        r"RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY world_id=([^ ]+) level=([^ ]+) "
        r"marker_prepared=false marker_registered=false owner=java"
        r"(?: world_time_owner=(rust|java))?",
        ready_rows[0] if len(ready_rows) == 1 else "",
    )
    tick_rows = _marker_lines(
        output, "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
    )
    tick = re.fullmatch(
        r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
        r"rust_grants=(\d+) java_acks=(\d+) failure=None(?: .*)?",
        tick_rows[0] if len(tick_rows) == 1 else "",
    )
    expected_owners = {
        "minecraft:overworld": (4, 2043),
        "minecraft:the_end": (0, 2047),
        "minecraft:the_nether": (0, 2047),
    }
    if dimension_travel_activity is not None:
        if (
            not isinstance(dimension_travel_activity, dict)
            or set(dimension_travel_activity) != {"sampledTicks", "activityRanges"}
            or not isinstance(dimension_travel_activity["sampledTicks"], int)
            or isinstance(dimension_travel_activity["sampledTicks"], bool)
            or not isinstance(dimension_travel_activity["activityRanges"], dict)
            or set(dimension_travel_activity["activityRanges"]) != set(expected_owners)
        ):
            raise RuntimeError(f"{label} dimension-travel world-activity evidence is malformed")
        for dimension, ranges in dimension_travel_activity["activityRanges"].items():
            if not isinstance(ranges, list):
                raise RuntimeError(f"{label} {dimension} activity intervals are malformed")
            previous_end = 0
            for interval in ranges:
                if (
                    not isinstance(interval, list)
                    or len(interval) != 2
                    or any(not isinstance(tick, int) or isinstance(tick, bool) for tick in interval)
                    or interval[0] < 1
                    or interval[1] < interval[0]
                    or interval[1] > dimension_travel_activity["sampledTicks"]
                    or interval[0] <= previous_end
                ):
                    raise RuntimeError(f"{label} {dimension} activity intervals are invalid")
                previous_end = interval[1]
    if active_player_dimension not in expected_owners:
        raise RuntimeError(f"{label} has an unsupported active player dimension")
    if ready is None:
        raise RuntimeError(f"{label} lacks an exact world-time authority assignment")
    if interrupted_action_failure:
        summary_rows = _marker_lines(output, "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY ")
        summary = re.fullmatch(
            r"RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY rust_time_ticks=(\d+) "
            r"domain_world_ticks=(\d+) domain_server_ticks=(\d+) "
            r"all_other_domain_masks=java marker_block_writes=0 java_time_fallback_ticks=([^ ]+)",
            summary_rows[0] if len(summary_rows) == 1 else "",
        )
        failure_rows = _marker_lines(output, "RS_FABRIC_M3_RUST_PLAYER_SESSION_FAILED ")
        action_rows = _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ")
        action_summary = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=1 "
            r"world_change=false action_transaction_committed=false",
            action_rows[0] if len(action_rows) == 1 else "",
        )
        assignment_rows = _marker_lines(output, "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT ")
        assignments = {}
        assignment_sequences = set()
        for row in assignment_rows:
            match = re.fullmatch(
                r"RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=(\d+) dimension=([^ ]+) "
                r"rust_mask=(\d+) java_mask=(\d+)",
                row,
            )
            if match is None or match.group(2) in assignments:
                raise RuntimeError(f"{label} emitted a malformed or duplicate initial domain owner assignment")
            assignment_sequences.add(int(match.group(1)))
            assignments[match.group(2)] = (int(match.group(3)), int(match.group(4)))
        admitted_rows = _marker_lines(output, "RS_FABRIC_M3_WORLD_OWNER_MAP_ADMITTED ")
        admitted = re.fullmatch(
            r"RS_FABRIC_M3_WORLD_OWNER_MAP_ADMITTED sequence=(\d+) dimensions=3 "
            r"native_time_dimensions=minecraft:overworld",
            admitted_rows[0] if len(admitted_rows) == 1 else "",
        )
        if (
            ready.group(3) != "rust"
            or tick_rows
            or len(assignment_rows) != 3
            or assignments != expected_owners
            or len(assignment_sequences) != 1
            or admitted is None
            or int(admitted.group(1)) not in assignment_sequences
            or summary is None
            or summary.group(1) != summary.group(3)
            or len(failure_rows) != 1
            or "java-world-cell-write-could-not-be-admitted" not in failure_rows[0]
            or action_summary is None
            or any(marker in output for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED"))
        ):
            raise RuntimeError(
                f"{label} interrupted Rust-owned world time without preserving its exact Java/Rust owner map"
            )
        expected_ticks = int(summary.group(1))
    else:
        if tick is None or tick.group(1) != tick.group(2):
            raise RuntimeError(f"{label} lacks an exact world-time authority or matching tick-gate receipt")
        expected_ticks = int(tick.group(1))
    if expected_ticks <= 0:
        raise RuntimeError(f"{label} world-time ownership summary has no acknowledged ticks")

    if ready.group(3) in (None, "java"):
        rows = _marker_lines(output, "RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY ")
        summary = re.fullmatch(
            r"RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY owner_map_ticks=(\d+) "
            r"rust_owned_domain_mask=0 java_owned_domain_mask=2047",
            rows[0] if len(rows) == 1 else "",
        )
        if (
            summary is None
            or int(summary.group(1)) != expected_ticks
            or "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY " in output
            or "RS_FABRIC_M3_WORLD_OWNER_FINAL " in output
        ):
            raise RuntimeError(f"{label} Java-owned world-domain map differs from its tick authority")
        return {
            "worldAuthority": "java",
            "worldTimeAuthority": "java",
            "ticks": expected_ticks,
            "rustDomainMask": 0,
            "javaDomainMask": 2047,
        }

    summary_rows = _marker_lines(output, "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY ")
    summary = re.fullmatch(
        r"RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY rust_time_ticks=(\d+) "
        r"domain_world_ticks=(\d+) domain_server_ticks=(\d+) "
        r"all_other_domain_masks=java marker_block_writes=0 java_time_fallback_ticks=([^ ]+)",
        summary_rows[0] if len(summary_rows) == 1 else "",
    )
    owner_rows = _marker_lines(output, "RS_FABRIC_M3_WORLD_OWNER_FINAL ")
    parsed_owners = {}
    for row in owner_rows:
        match = re.fullmatch(
            r"RS_FABRIC_M3_WORLD_OWNER_FINAL dimension=([^ ]+) rust_mask=(\d+) java_mask=(\d+)",
            row,
        )
        if match is None or match.group(1) in parsed_owners:
            raise RuntimeError(f"{label} emitted a malformed or duplicate per-dimension ownership row")
        parsed_owners[match.group(1)] = (int(match.group(2)), int(match.group(3)))

    def parse_pairs(encoded, separator, label_suffix):
        result = {}
        for item in encoded.split(separator):
            key, equals, value = item.partition("=")
            if not equals or not key or key in result or not value.isdecimal():
                raise RuntimeError(f"{label} has malformed {label_suffix} entries")
            result[key] = int(value)
        return result

    fallback = None
    if summary is not None:
        try:
            fallback = parse_pairs(summary.group(4), "|", "Java time fallback")
        except RuntimeError:
            raise
    domain_rows = _marker_lines(output, "RS_FABRIC_M3_WORLD_DOMAIN_SUMMARY ")
    domain = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_DOMAIN_SUMMARY server_ticks=(\d+) world_ticks=(\d+) "
        r"dimension_domain_counts=(.+)",
        domain_rows[0] if len(domain_rows) == 1 else "",
    )
    dispatch_rows = _marker_lines(output, "RS_FABRIC_M3_WORLD_DISPATCH_SUMMARY ")
    dispatch = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_DISPATCH_SUMMARY server_ticks=(\d+) world_ticks=(\d+) "
        r"dimension_counts=(.+)",
        dispatch_rows[0] if len(dispatch_rows) == 1 else "",
    )
    final_map_rows = _marker_lines(output, "RS_FABRIC_M3_WORLD_OWNER_FINAL_MAP ")
    final_map = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_OWNER_FINAL_MAP dimensions=(\d+) assignments=(.+)",
        final_map_rows[0] if len(final_map_rows) == 1 else "",
    )
    final_map_owners = {}
    if final_map is not None:
        for item in final_map.group(2).split("|"):
            fields = item.split(",")
            if len(fields) != 3 or fields[0] in final_map_owners:
                raise RuntimeError(f"{label} emitted malformed final ownership assignments")
            try:
                final_map_owners[fields[0]] = (int(fields[1]), int(fields[2]))
            except ValueError as error:
                raise RuntimeError(f"{label} emitted malformed final ownership masks") from error

    dimensions = tuple(expected_owners)
    domains = (
        "world_border",
        "weather",
        "time",
        "block_ticks",
        "fluid_ticks",
        "raids",
        "chunk_management",
        "block_events",
        "entities",
        "block_entities",
        "entity_management",
    )
    # Vanilla runs entity domains for 300 consecutive idle ticks. The dimension-travel probe
    # records the exact player/forced-chunk activity intervals used to reset that counter.
    def expected_entity_domain_calls(activity_ranges):
        sampled_ticks = dimension_travel_activity["sampledTicks"]
        next_tick = 1
        calls = 0
        for start_tick, end_tick in activity_ranges:
            calls += min(start_tick - next_tick, 300)
            calls += end_tick - start_tick + 1
            next_tick = end_tick + 1
        if next_tick <= sampled_ticks:
            calls += min(sampled_ticks - next_tick + 1, 300)
        return calls

    expected_domain_counts = {
        f"{dimension}/{domain_name}": (
            (
                expected_entity_domain_calls(dimension_travel_activity["activityRanges"][dimension])
                if dimension_travel_activity is not None
                else (
                    min(expected_ticks, 300)
                    if dimension != active_player_dimension
                    else expected_ticks
                )
            )
            if domain_name in {"entities", "block_entities"}
            else expected_ticks
        )
        for dimension in dimensions
        for domain_name in domains
    }
    expected_fallback = {
        "minecraft:the_end": expected_ticks,
        "minecraft:the_nether": expected_ticks,
    }
    try:
        actual_domain_counts = (
            parse_pairs(domain.group(3), "|", "world-domain") if domain is not None else None
        )
        actual_dispatch_counts = (
            parse_pairs(dispatch.group(3), "|", "world-dispatch") if dispatch is not None else None
        )
    except RuntimeError:
        raise
    if (
        summary is None
        or int(summary.group(1)) != expected_ticks
        or int(summary.group(2)) != expected_ticks * len(dimensions)
        or int(summary.group(3)) != expected_ticks
        or fallback != expected_fallback
        or parsed_owners != expected_owners
        or (
            dimension_travel_activity is not None
            and dimension_travel_activity["sampledTicks"] != expected_ticks
        )
        or domain is None
        or int(domain.group(1)) != expected_ticks
        or int(domain.group(2)) != expected_ticks * len(dimensions)
        or actual_domain_counts != expected_domain_counts
        or dispatch is None
        or int(dispatch.group(1)) != expected_ticks
        or int(dispatch.group(2)) != expected_ticks * len(dimensions)
        or actual_dispatch_counts != {dimension: expected_ticks for dimension in dimensions}
        or final_map is None
        or int(final_map.group(1)) != len(dimensions)
        or final_map_owners != expected_owners
        or "RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY " in output
    ):
        raise RuntimeError(
            f"{label} Rust World Time owner map, Java fallback, or per-dimension domain counts diverged"
        )
    result = {
        "worldAuthority": "java-per-domain",
        "worldTimeAuthority": "rust-overworld-java-other-dimensions",
        "ticks": expected_ticks,
        "worldTicks": expected_ticks * len(dimensions),
        "owners": {dimension: list(masks) for dimension, masks in expected_owners.items()},
        "otherDimensionsUseJavaTimeFallback": True,
        "markerBlockWrites": 0,
    }
    if dimension_travel_activity is not None:
        result["dimensionTravelActivity"] = dimension_travel_activity
    return result


def verify_clean_m3_session(output, client_output, *, label, properties_sha256, java_port):
    world_id, level = installed_world_identity(output, label)
    for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED"):
        if marker not in output:
            raise RuntimeError(f"{label} runtime is missing {marker}:\n{output[-12000:]}")
    if "LOGIN_AND_CHUNKS_OK" not in client_output or "M3_CLIENT_HOLD_OPEN_COMPLETE" not in client_output:
        raise RuntimeError(f"{label} Protocol 763 client did not complete its normal bounded session")
    if "marker_prepared=false marker_registered=false owner=java" not in output:
        raise RuntimeError(f"{label} profile did not prove marker-free Java world ownership")
    world_domain_ownership = verify_m3_world_domain_ownership(output, label=label)
    if "All dimensions are saved" not in output or "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE" not in output:
        raise RuntimeError(f"{label} profile did not complete its normal Minecraft save and stop callback")
    ticks = re.search(
        r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
        r"rust_grants=(\d+) java_acks=(\d+) failure=None",
        output,
    )
    if ticks is None or ticks.group(1) != ticks.group(2):
        raise RuntimeError(f"{label} runtime did not finish with matching Rust grants and Java ACKs")
    sessions = [line for line in output.splitlines() if line.startswith(SESSION_COMPLETE)]
    if len(sessions) != 1 or "rust_disconnect=true java_close=true" not in sessions[0]:
        raise RuntimeError(f"{label} runtime did not close exactly one Rust/Java player session")
    session_uuid_match = re.search(r"uuid=([^ ]+)", sessions[0])
    if session_uuid_match is None:
        raise RuntimeError(f"{label} completed session is missing its player UUID")
    verify_m3_java_listener(
        output,
        properties_sha256=properties_sha256,
        java_port=java_port,
        online_mode=False,
    )
    snapshot = [line for line in output.splitlines() if line.startswith(SERVER_PROPERTIES_SNAPSHOT_APPLIED)]
    if len(snapshot) != 1 or f"sha256={properties_sha256}" not in snapshot[0]:
        raise RuntimeError(f"{label} runtime did not apply the expected immutable server.properties snapshot")
    empty_inventory = [
        line for line in output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY phase=verify-empty ")
    ]
    empty_player = re.search(
        r"uuid=([^ ]+) packet_id=(\d+) window_id=0 slot_count=46 "
        r"all_slots_empty=true exact_player=true",
        empty_inventory[0] if len(empty_inventory) == 1 else "",
    )
    if empty_player is None or empty_player.group(1) != session_uuid_match.group(1):
        raise RuntimeError(f"{label} server did not verify the exact saved player's empty inventory")
    client_empty_packets = [
        line for line in client_output.splitlines()
        if line.startswith(INVENTORY_SYNC_RECEIVED) and "all_slots_empty=true" in line
    ]
    if len(client_empty_packets) != 1 or f"packet_id={empty_player.group(2)}" not in client_empty_packets[0]:
        raise RuntimeError(f"{label} Protocol 763 client did not observe the exact empty inventory contents")
    return {
        "worldId": world_id,
        "level": level,
        "playerUuid": session_uuid_match.group(1),
        "inventoryPacketId": int(empty_player.group(2)),
        "rustGrants": int(ticks.group(1)),
        "javaAcknowledgements": int(ticks.group(2)),
        "worldDomainOwnership": world_domain_ownership,
    }


def start_profile_runtime(runtime, fixture, environment, log_path, port, command, child_processes):
    child_environment = environment.copy()
    for variable in tuple(child_environment):
        if variable.startswith("RS_FABRIC_M3_"):
            child_environment.pop(variable)
    child_environment.update(
        {
            "RS_FABRIC_BIND": f"127.0.0.1:{port}",
            "RS_FABRIC_OFFLINE_AUTH": "1",
        }
    )
    with log_path.open("wb") as log:
        runtime_arguments = (
            [command[0], str(fixture), *command[1:]]
            if command[0] == "--m3-player-action-smoke-reload-glass"
            else [*command, str(fixture)]
        )
        process = subprocess.Popen(
            [runtime, *runtime_arguments],
            cwd=fixture,
            env=child_environment,
            stdout=log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
    child_processes.append(process)
    wait_for_markers(
        process,
        log_path,
        [
            WORLD_READY,
            SERVER_PROPERTIES_SNAPSHOT_APPLIED,
            JAVA_LISTENER_VERIFIED,
            TRANSPORT_READY,
            INVENTORY_CALLBACK_MOD_LOADED,
        ],
        timeout=900,
    )
    return process, child_environment


def terminate_profile_runtime_group(process, timeout=30):
    return terminate_and_reap(
        process,
        timeout,
        lambda: os.killpg(process.pid, signal.SIGTERM),
        lambda: os.killpg(process.pid, signal.SIGKILL),
        process_group_is_alive=lambda: process_group_is_alive(process.pid),
    )


def prepare_online_vanilla_playerdata_backup_source(
    *, runtime, fixture, environment, evidence, prism_root, prism_instance, prism_app_id, flatpak,
    excluded_ports,
):
    """Create the exact licensed player's first vanilla .dat before the injected backup rename."""
    baseline_port = reserve_port()
    while baseline_port in excluded_ports:
        baseline_port = reserve_port()
    runtime_log = evidence / "vanilla-playerdata-baseline-runtime.log"
    client_log = evidence / "vanilla-playerdata-baseline-client.log"
    client_report_path = evidence / "vanilla-playerdata-baseline-real-client.json"
    client_temp_directory = evidence / "vanilla-playerdata-baseline-client-temp"
    client_temp_directory.mkdir(parents=True, exist_ok=True)
    baseline_environment = environment.copy()
    for variable in tuple(baseline_environment):
        if variable.startswith("RS_FABRIC_M3_"):
            baseline_environment.pop(variable)
    baseline_environment["RS_FABRIC_BIND"] = f"127.0.0.1:{baseline_port}"
    baseline_environment.pop("RS_FABRIC_OFFLINE_AUTH", None)

    baseline_process = None
    try:
        with runtime_log.open("wb") as log:
            baseline_process = subprocess.Popen(
                [runtime, "--m3-player-session-online", str(fixture)],
                cwd=fixture,
                env=baseline_environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        wait_for_markers(
            baseline_process,
            runtime_log,
            [WORLD_READY, SERVER_PROPERTIES_SNAPSHOT_APPLIED, JAVA_LISTENER_VERIFIED, TRANSPORT_READY],
            timeout=900,
        )
        with client_log.open("w", encoding="utf-8") as log, redirect_stdout(log):
            client_report = run_online_real_client_probe(
                prism_root,
                prism_instance,
                prism_app_id,
                flatpak,
                baseline_port,
                client_temp_directory,
                client_report_path,
                runtime_log,
                baseline_process,
                perform_player_action=False,
            )
        retained_client_log = retain_online_client_log(
            client_report,
            client_report_path,
            evidence,
            "vanilla-playerdata-baseline-client.log",
        )
        baseline_output = wait_for_markers(
            baseline_process,
            runtime_log,
            [RUST_PLAYER_COMPLETE, RUST_PLAYER_RETIRED],
            timeout=60,
        )
        authenticated = verify_online_authenticated_player_session(baseline_output, client_report)
        _generation, player_uuid, _username = _one_player_identity(
            baseline_output, RUST_AUTHENTICATED, "vanilla playerdata backup baseline"
        )
        world_id, world_name = installed_world_identity(
            baseline_output, "vanilla playerdata backup baseline"
        )
        player_data_directory = fixture / world_name / "playerdata"
        player_data_file = player_data_directory / f"{player_uuid}.dat"
        deadline = time.monotonic() + 30
        while (
            (not player_data_file.is_file() or player_data_file.is_symlink())
            and baseline_process.poll() is None
            and time.monotonic() < deadline
        ):
            time.sleep(0.1)
        if (
            not player_data_file.is_file()
            or player_data_file.is_symlink()
            or player_data_file.stat().st_size <= 0
            or not player_data_directory.is_dir()
            or player_data_directory.is_symlink()
        ):
            raise RuntimeError(
                "licensed baseline session did not leave its exact regular vanilla playerdata file"
            )
        if authenticated["playerIdentity"]["uuidSha256"] != hashlib.sha256(
            player_uuid.encode("ascii")
        ).hexdigest():
            raise RuntimeError("vanilla playerdata baseline file is not bound to its licensed client identity")
        if baseline_process.poll() is None and not terminate_profile_runtime_group(baseline_process):
            raise TimeoutError("vanilla playerdata baseline runtime did not stop after the client save")
        baseline_output = runtime_log.read_text(encoding="utf-8", errors="replace")
        if not all(
            marker in baseline_output
            for marker in (RUST_PLAYER_COMPLETE, RUST_PLAYER_RETIRED)
        ):
            raise RuntimeError("vanilla playerdata baseline did not close the same authenticated player session")
        if not player_data_file.is_file() or player_data_file.is_symlink():
            raise RuntimeError("vanilla playerdata baseline disappeared when the server stopped")
        return {
            "worldId": world_id,
            "worldName": world_name,
            "playerUuidSha256": authenticated["playerIdentity"]["uuidSha256"],
            "playerDataRelativePath": str(player_data_file.relative_to(fixture)),
            "playerDataBytes": player_data_file.stat().st_size,
            "playerDataSha256": sha256(player_data_file),
            "playerDataIsRegularFile": True,
            "sessionCompletedAndRetired": True,
            "serverStoppedAfterPlayerDataSave": True,
            "runtimeExitCode": baseline_process.returncode,
            "runtimeLog": {
                "path": runtime_log.name,
                "bytes": runtime_log.stat().st_size,
                "sha256": sha256(runtime_log),
            },
            "clientLog": retained_client_log,
            "clientReport": {
                "path": client_report_path.name,
                "bytes": client_report_path.stat().st_size,
                "sha256": sha256(client_report_path),
            },
        }
    finally:
        if baseline_process is not None and process_group_is_alive(baseline_process.pid):
            terminate_profile_runtime_group(baseline_process)


def make_protocol_client_command(port, *extra_arguments, username="M3Installed"):
    return [
        sys.executable,
        str(REPOSITORY / "scripts" / "phase1-smoke.py"),
        "--host",
        "127.0.0.1",
        "--port",
        str(port),
        "--timeout",
        "90",
        "--username",
        username,
        "--allow-variable-spawn",
        "--allow-uncompressed",
        "--fabric-server-budget",
        *extra_arguments,
    ]


def prepare_concurrent_action_start_baseline(
    *, runtime, fixture, environment, evidence, java_port, properties_sha256
):
    """Durably seed the exact Glass cell and player view before injecting unmatched STARTs."""
    rust_port = reserve_port()
    while rust_port == java_port:
        rust_port = reserve_port()
    runtime_log = evidence / "concurrent-action-baseline-runtime.log"
    client_log = evidence / "concurrent-action-baseline-client.log"
    properties_path = fixture / "server.properties"
    if properties_path.is_symlink() or not properties_path.is_file():
        raise RuntimeError("concurrent-action baseline requires a regular server.properties template")
    properties_template = properties_path.read_bytes()
    if sha256(properties_path) != properties_sha256:
        raise RuntimeError("concurrent-action baseline started from a different server.properties snapshot")
    phase_environment = installed_m3_phase_environment(environment)
    phase_environment.update(
        {
            "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
            "RS_FABRIC_OFFLINE_AUTH": "1",
        }
    )
    process = None
    try:
        with runtime_log.open("wb") as log:
            process = subprocess.Popen(
                [runtime, "--m3-player-action-smoke-prepare-glass", str(fixture)],
                cwd=fixture,
                env=phase_environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        wait_for_markers(
            process,
            runtime_log,
            [WORLD_READY, SERVER_PROPERTIES_SNAPSHOT_APPLIED, JAVA_LISTENER_VERIFIED, TRANSPORT_READY],
            timeout=900,
        )
        with client_log.open("wb") as log:
            subprocess.run(
                make_protocol_client_command(
                    rust_port,
                    "--expect-block-update",
                    "auto",
                    "--hold-open-seconds",
                    "1",
                    username="M3OverlapA",
                ),
                cwd=REPOSITORY,
                env=phase_environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                check=True,
                timeout=120,
            )
        status = process.wait(timeout=300)
        if not terminate_profile_runtime_group(process):
            raise TimeoutError("M3 concurrent-action baseline server did not stop after its clean session")
        if properties_path.is_symlink() or not properties_path.is_file():
            raise RuntimeError("concurrent-action baseline replaced its regular server.properties file")
        properties_path.write_bytes(properties_template)
        if sha256(properties_path) != properties_sha256:
            raise RuntimeError("concurrent-action baseline did not restore the exact server.properties template")
        output = runtime_log.read_text(encoding="utf-8", errors="replace")
        client_output = client_log.read_text(encoding="utf-8", errors="replace")
        if status != 0:
            raise RuntimeError(f"M3 concurrent-action baseline exited with {status}:\n{output[-12000:]}")
        world_id, world_name = installed_world_identity(output, "concurrent-action Glass baseline")
        verify_m3_java_listener(
            output,
            properties_sha256=properties_sha256,
            java_port=java_port,
            online_mode=False,
        )
        prepared_rows = _marker_lines(
            output, "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_PREPARED "
        )
        uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
        prepared = re.fullmatch(
            rf"RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_PREPARED "
            rf"position=(?:BlockPos|class_2338)\{{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}} "
            rf"block=minecraft:glass state_id=(\d+) loaded=true write=true exact_player=true "
            rf"player_uuid=({uuid_pattern})",
            prepared_rows[0] if len(prepared_rows) == 1 else "",
        )
        completed_rows = _marker_lines(output, SESSION_COMPLETE)
        tick_summary = re.search(
            r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
            r"rust_grants=(\d+) java_acks=(\d+) failure=None",
            output,
        )
        if (
            prepared is None
            or int(prepared.group(4)) != 519
            or len(completed_rows) != 1
            or f"uuid={prepared.group(5)} username=M3OverlapA" not in completed_rows[0]
            or "rust_disconnect=true java_close=true" not in completed_rows[0]
            or tick_summary is None
            or tick_summary.group(1) != tick_summary.group(2)
            or "All dimensions are saved" not in output
            or "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE" not in output
            or "LOGIN_AND_CHUNKS_OK" not in client_output
            or "M3_CLIENT_HOLD_OPEN_COMPLETE" not in client_output
        ):
            raise RuntimeError(
                "baseline must save one exact Glass target and player view for M3OverlapA before the injected failure"
            )
        position = tuple(map(int, prepared.groups()[:3]))
        if not any(
            line.startswith(f"BLOCK_UPDATE_RECEIVED position={position} ")
            and f"state_id={prepared.group(4)}" in line
            for line in client_output.splitlines()
        ):
            raise RuntimeError("baseline Protocol 763 client did not observe the exact saved Glass cell")
        player_uuid = prepared.group(5).lower()
        player_data_path = fixture / world_name / "playerdata" / f"{player_uuid}.dat"
        if (
            not player_data_path.is_file()
            or player_data_path.is_symlink()
            or player_data_path.stat().st_size <= 0
        ):
            raise RuntimeError("Glass baseline did not retain M3OverlapA's regular saved playerdata file")
        retained_player_data = evidence / "concurrent-action-baseline-playerdata.dat"
        if retained_player_data.exists() or retained_player_data.is_symlink():
            raise RuntimeError("concurrent-action baseline playerdata evidence path must be new")
        shutil.copy2(player_data_path, retained_player_data)
        if (
            retained_player_data.is_symlink()
            or not retained_player_data.is_file()
            or retained_player_data.stat().st_size != player_data_path.stat().st_size
            or sha256(retained_player_data) != sha256(player_data_path)
        ):
            raise RuntimeError("retained Glass baseline playerdata does not match the saved fixture file")
        observer = capture_observer_report(output, evidence, "concurrent-action-baseline")
        return {
            "worldId": world_id,
            "worldName": world_name,
            "playerUuid": player_uuid,
            "username": "M3OverlapA",
            "position": list(position),
            "block": "minecraft:glass",
            "stateId": int(prepared.group(4)),
            "playerData": {
                "path": retained_player_data.name,
                "sourcePath": str(player_data_path.relative_to(fixture)),
                "bytes": player_data_path.stat().st_size,
                "sha256": sha256(retained_player_data),
            },
            "sameFixtureWorld": True,
            "normalServerSaveCompleted": True,
            "runtimeLog": {
                "path": runtime_log.name,
                "bytes": runtime_log.stat().st_size,
                "sha256": sha256(runtime_log),
            },
            "clientLog": {
                "path": client_log.name,
                "bytes": client_log.stat().st_size,
                "sha256": sha256(client_log),
            },
            "observerReport": observer,
        }
    finally:
        if process is not None and process_group_is_alive(process.pid):
            terminate_profile_runtime_group(process)


def verify_concurrent_transport_sessions(runtime_output):
    expected = [("1", "M3ConcurrentA"), ("2", "M3ConcurrentB")]
    authenticated = re.findall(
        r"RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED generation=(\d+) uuid=([^ ]+) username=([^ ]+) remote=([^ ]+)",
        runtime_output,
    )
    bound = re.findall(
        r"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=(\d+) uuid=([^ ]+) username=([^ ]+) players=(\d+) remote=([^ ]+) handler=([^ ]+)",
        runtime_output,
    )
    completed_pattern = (
        r"RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation=(\d+) uuid=([^ ]+) username=([^ ]+) "
        r"rust_packets_to_java=(\d+) java_packets_to_rust=(\d+) java_outbound_bytes=(\d+) "
        r"rust_disconnect=true java_close=true"
    )
    completed = re.findall(completed_pattern, runtime_output)
    retired = re.findall(
        completed_pattern.replace("RUST_PLAYER_SESSION_COMPLETE", "RUST_PLAYER_SESSION_RETIRED"),
        runtime_output,
    )
    if not all(len(rows) == 2 for rows in (authenticated, bound, completed, retired)):
        raise RuntimeError(
            "concurrent M3 transport did not authenticate, bind, complete, and retire exactly two sessions"
        )
    identities = [(row[0], row[1], row[2]) for row in authenticated]
    if [(generation, username) for generation, _uuid, username in identities] != expected:
        raise RuntimeError(f"concurrent M3 session identities were not admitted in order: {identities}")
    if len({row[1] for row in identities}) != 2:
        raise RuntimeError("concurrent M3 sessions did not have distinct offline player UUIDs")
    authenticated_set = set(identities)
    if [(row[0], row[1], row[2]) for row in bound] != identities:
        raise RuntimeError("concurrent M3 Java bindings differ from Rust admission order")
    for label, rows in (("completed", completed), ("retired", retired)):
        observed = [(row[0], row[1], row[2]) for row in rows]
        if len(set(observed)) != 2 or set(observed) != authenticated_set:
            raise RuntimeError(f"concurrent M3 {label} identities differ from Rust-authenticated transports")
    bound_counts = [(row[0], row[3]) for row in bound]
    if bound_counts != [("1", "1"), ("2", "2")]:
        raise RuntimeError(f"Java PlayerManager did not retain both live players at the second bind: {bound_counts}")
    for row in completed:
        if any(int(row[index]) <= 0 for index in (3, 4, 5)):
            raise RuntimeError(f"concurrent M3 session carried no bidirectional packets: {row}")
    bound_by_generation = {row[0]: row for row in bound}
    completed_by_generation = {row[0]: row for row in completed}
    session_summary = re.findall(
        r"RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 session_limit=2 "
        r"generations=([^ ]+) rust_grants=(\d+) java_acks=(\d+) failure=None",
        runtime_output,
    )
    tick_summary = re.findall(
        r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
        r"rust_grants=(\d+) java_acks=(\d+) failure=None",
        runtime_output,
    )
    if (
        len(session_summary) != 1
        or len(tick_summary) != 1
        or set(session_summary[0][0].split(",")) != {row[0] for row in identities}
        or session_summary[0][1:] != tick_summary[0]
    ):
        raise RuntimeError("concurrent M3 sessions did not complete under one shared Rust/Java tick authority")
    if "RS_FABRIC_M3_RUST_TRANSPORT_REJECTED reason=required-session-limit" in runtime_output:
        raise RuntimeError("concurrent M3 transport rejected one of its two required players")
    return {
        "players": [
            {
                "generation": int(identity[0]),
                "uuid": identity[1],
                "username": identity[2],
                "javaPlayerCountAtBind": int(bound_by_generation[identity[0]][3]),
                "rustPacketsToJava": int(completed_by_generation[identity[0]][3]),
                "javaPacketsToRust": int(completed_by_generation[identity[0]][4]),
                "javaOutboundBytes": int(completed_by_generation[identity[0]][5]),
            }
            for index, identity in enumerate(identities)
        ],
        "sharedTickGrants": int(session_summary[0][1]),
        "sharedTickAcknowledgements": int(session_summary[0][2]),
        "simultaneousJavaPlayersObserved": True,
    }


def verify_m3_dimension_travel_session(
    runtime_output, client_output, client_report, *, durable_end_action=False
):
    expected_dimensions = [
        "minecraft:overworld",
        "minecraft:the_nether",
        "minecraft:the_end",
    ]
    step_pattern = re.compile(
        r"RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_STEP index=(\d+) "
        r"from_dimension=([^ ]+) dimension=([^ ]+) tick_sequence=(\d+) "
        r"generation=(\d+) player_uuid=([0-9a-f-]{36}) exact_server_player=true "
        r"same_java_player_object=true same_network_handler=true"
    )
    steps = [step_pattern.fullmatch(line) for line in runtime_output.splitlines() if "DIMENSION_TRAVEL_STEP" in line]
    if len(steps) != 3 or any(step is None for step in steps):
        raise RuntimeError(f"M3 dimension travel did not retain exactly three strict server steps: {steps}")
    parsed_steps = [
        {
            "index": int(step.group(1)),
            "fromDimension": step.group(2),
            "dimension": step.group(3),
            "tickSequence": int(step.group(4)),
            "generation": int(step.group(5)),
            "playerUuid": step.group(6),
        }
        for step in steps
    ]
    expected_sources = ["none", "minecraft:overworld", "minecraft:the_nether"]
    if [step["index"] for step in parsed_steps] != [0, 1, 2]:
        raise RuntimeError(f"M3 dimension travel step indexes are not contiguous: {parsed_steps}")
    if [step["dimension"] for step in parsed_steps] != expected_dimensions:
        raise RuntimeError(f"M3 dimension travel did not visit the exact vanilla sequence: {parsed_steps}")
    if [step["fromDimension"] for step in parsed_steps] != expected_sources:
        raise RuntimeError(f"M3 dimension travel source sequence is invalid: {parsed_steps}")
    if len({step["generation"] for step in parsed_steps}) != 1 or len(
        {step["playerUuid"] for step in parsed_steps}
    ) != 1:
        raise RuntimeError(f"M3 dimension travel changed Rust generation or player UUID: {parsed_steps}")
    if any(
        right["tickSequence"] <= left["tickSequence"]
        for left, right in zip(parsed_steps, parsed_steps[1:])
    ):
        raise RuntimeError(f"M3 dimension travel tick sequences are not strictly increasing: {parsed_steps}")
    if [
        right["tickSequence"] - left["tickSequence"]
        for left, right in zip(parsed_steps, parsed_steps[1:])
    ] != [20, 20]:
        raise RuntimeError(f"M3 dimension travel did not use its exact 20-ack transition spacing: {parsed_steps}")

    generation = parsed_steps[0]["generation"]
    player_uuid = parsed_steps[0]["playerUuid"]
    opened_pattern = re.compile(
        rf"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation={generation} "
        rf"uuid={re.escape(player_uuid)} username=M3Installed"
    )
    bound_pattern = re.compile(
        rf"RS_FABRIC_M3_RUST_PLAYER_BOUND generation={generation} "
        rf"uuid={re.escape(player_uuid)} username=M3Installed players=1 "
    )
    closed_pattern = re.compile(
        rf"RS_FABRIC_M3_RUST_PLAYER_CLOSED generation={generation} players=(0|1) "
        r"reason=Rust_transport_closed"
    )
    complete_pattern = re.compile(
        rf"RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation={generation} "
        rf"uuid={re.escape(player_uuid)} username=M3Installed "
        r"rust_packets_to_java=(\d+) java_packets_to_rust=(\d+) java_outbound_bytes=(\d+) "
        r"rust_disconnect=true java_close=true"
    )
    retired_pattern = re.compile(
        rf"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation={generation} "
        rf"uuid={re.escape(player_uuid)} username=M3Installed "
        r"rust_packets_to_java=(\d+) java_packets_to_rust=(\d+) java_outbound_bytes=(\d+) "
        r"rust_disconnect=true java_close=true"
    )
    player_removal_pattern = re.compile(
        rf"RS_FABRIC_M3_PLAYER_REMOVAL_REPLAYED sequence=(\d+) "
        rf"uuid={re.escape(player_uuid)} mounted=\S+ vehicle=\S+"
    )
    opened = [line for line in runtime_output.splitlines() if opened_pattern.match(line)]
    bound = [line for line in runtime_output.splitlines() if bound_pattern.match(line)]
    closed = [line for line in runtime_output.splitlines() if closed_pattern.match(line)]
    session_complete = [line for line in runtime_output.splitlines() if complete_pattern.match(line)]
    session_retired = [line for line in runtime_output.splitlines() if retired_pattern.match(line)]
    player_removals = [
        line for line in runtime_output.splitlines() if player_removal_pattern.fullmatch(line)
    ]
    travel_complete = [
        line
        for line in runtime_output.splitlines()
        if line.startswith(
            "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_COMPLETE "
            "dimensions=minecraft:overworld,minecraft:the_nether,minecraft:the_end "
            "transitions=2 same_player_object=true same_network_handler=true "
            "same_rust_generation=true "
        )
    ]
    summary_pattern = re.compile(
        r"RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=1 session_limit=1 "
        rf"generations={generation} rust_grants=(\d+) java_acks=(\d+) failure=None"
    )
    summaries = [summary_pattern.fullmatch(line) for line in runtime_output.splitlines() if "RUST_PLAYER_SESSIONS_COMPLETE" in line]
    tick_summary_pattern = re.compile(
        r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
        r"rust_grants=(\d+) java_acks=(\d+) failure=None(?: .*)?"
    )
    tick_summaries = [
        tick_summary_pattern.fullmatch(line)
        for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session ")
    ]
    if not all((
        len(opened) == 1,
        len(bound) == 1,
        len(closed) == 1,
        len(session_retired) == 1,
        len(session_complete) == 1,
        len(travel_complete) == 1,
    )):
        raise RuntimeError(
            "M3 dimension travel did not preserve exactly one complete Rust/Java session lifecycle: "
            f"opened={opened} bound={bound} closed={closed} retired={session_retired} "
            f"complete={session_complete} "
            f"travel_complete={travel_complete}"
        )
    if len(summaries) != 1 or summaries[0] is None:
        raise RuntimeError(f"M3 dimension travel Rust session summary is missing or malformed: {summaries}")
    grants, acknowledgements = map(int, summaries[0].groups())
    closed_player_count = closed_pattern.fullmatch(closed[0]).group(1)
    matching_player_removals = [
        line for line in player_removals if player_removal_pattern.fullmatch(line)
    ]
    if closed_player_count == "1":
        if len(matching_player_removals) != 1:
            raise RuntimeError(
                "M3 dimension travel deferred Java player removal without one exact UUID-matched replay: "
                f"player_uuid={player_uuid} removals={matching_player_removals}"
            )
        lifecycle_order = [closed[0], session_retired[0], matching_player_removals[0], session_complete[0]]
    else:
        if matching_player_removals:
            raise RuntimeError(
                "M3 dimension travel replayed Java player removal after a zero-player close: "
                f"player_uuid={player_uuid} removals={matching_player_removals}"
            )
        lifecycle_order = [closed[0], session_retired[0], session_complete[0]]
    lifecycle_positions = [runtime_output.index(marker) for marker in lifecycle_order]
    if lifecycle_positions != sorted(lifecycle_positions):
        raise RuntimeError(
            "M3 dimension travel Java player close, removal, and Rust session retirement were reordered: "
            f"markers={lifecycle_order}"
        )
    retired_counts = tuple(map(int, retired_pattern.fullmatch(session_retired[0]).groups()))
    complete_counts = tuple(map(int, complete_pattern.fullmatch(session_complete[0]).groups()))
    if (
        len(tick_summaries) != 1
        or tick_summaries[0] is None
        or tuple(map(int, tick_summaries[0].groups())) != (grants, acknowledgements)
        or grants != acknowledgements
        or grants < 41
        or retired_counts != complete_counts
        or any(count <= 0 for count in complete_counts)
    ):
        raise RuntimeError(
            "M3 dimension travel did not preserve exactly one clean, matching Rust/Java tick session: "
            f"grants={grants} acks={acknowledgements} tick_summaries={tick_summaries} "
            f"retired={retired_counts} complete={complete_counts}"
        )
    activity_rows = _marker_lines(
        runtime_output, "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_WORLD_ACTIVITY "
    )
    activity_match = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_WORLD_ACTIVITY sampled_ticks=(\d+) dimensions=3 "
        r"activity_ranges=([^ ]+)",
        activity_rows[0] if len(activity_rows) == 1 else "",
    )
    if activity_match is None or int(activity_match.group(1)) != grants:
        raise RuntimeError(
            "M3 dimension travel lacks one exact per-tick ServerWorld idle-timeout activity trace"
        )

    def parse_activity_ranges(encoded):
        values = {}
        for item in encoded.split("|"):
            dimension, equals, encoded_ranges = item.partition("=")
            if not equals or not dimension or dimension in values or not encoded_ranges:
                raise RuntimeError("M3 dimension travel has malformed activity intervals")
            if encoded_ranges == "none":
                values[dimension] = []
                continue
            intervals = []
            for encoded_interval in encoded_ranges.split(","):
                interval_match = re.fullmatch(r"(\d+)-(\d+)", encoded_interval)
                if interval_match is None:
                    raise RuntimeError("M3 dimension travel has malformed activity intervals")
                intervals.append([int(interval_match.group(1)), int(interval_match.group(2))])
            values[dimension] = intervals
        return values

    activity_ranges = parse_activity_ranges(activity_match.group(2))
    if set(activity_ranges) != set(expected_dimensions):
        raise RuntimeError("M3 dimension travel activity trace does not cover exactly its three dimensions")
    if any(
        not isinstance(interval, list)
        or len(interval) != 2
        or interval[0] < 1
        or interval[1] < interval[0]
        or interval[1] > grants
        or (index and interval[0] <= activity_ranges[dimension][index - 1][1])
        for dimension in expected_dimensions
        for index, interval in enumerate(activity_ranges[dimension])
    ):
        raise RuntimeError("M3 dimension travel activity trace has an invalid idle-timeout interval")
    first_active_ticks = {
        dimension: activity_ranges[dimension][0][0] if activity_ranges[dimension] else 0
        for dimension in expected_dimensions
    }
    last_active_ticks = {
        dimension: activity_ranges[dimension][-1][1] if activity_ranges[dimension] else 0
        for dimension in expected_dimensions
    }
    if (
        first_active_ticks[expected_dimensions[0]] > parsed_steps[0]["tickSequence"]
        or last_active_ticks[expected_dimensions[0]] < parsed_steps[1]["tickSequence"]
        or first_active_ticks[expected_dimensions[1]] > parsed_steps[1]["tickSequence"] + 1
        or last_active_ticks[expected_dimensions[1]] < parsed_steps[2]["tickSequence"]
        or first_active_ticks[expected_dimensions[2]] > parsed_steps[2]["tickSequence"] + 1
    ):
        raise RuntimeError("M3 dimension travel activity trace is not aligned with its exact transitions")
    dimension_travel_activity = {
        "sampledTicks": grants,
        "activityRanges": activity_ranges,
    }
    if any(
        marker in runtime_output
        for marker in (
            "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_FAILED",
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_FAILED",
        )
    ):
        raise RuntimeError("M3 dimension travel emitted a server-side session failure")
    action_profile_rows = _marker_lines(
        runtime_output, "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PROFILE "
    )
    action_prepared_rows = _marker_lines(
        runtime_output, "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PREPARED "
    )
    dimension_binding_rows = _marker_lines(
        runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_BOUND "
    )
    if durable_end_action:
        action_profile = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PROFILE "
            r"action_dimension=minecraft:the_end durable_action_after_travel=true "
            r"transaction_probe=true durable_commit=true generation=(\d+) "
            r"player_uuid=([0-9a-f-]{36})",
            action_profile_rows[0] if len(action_profile_rows) == 1 else "",
        )
        action_prepared = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PREPARED "
            r"action_dimension=minecraft:the_end after_travel_complete=true after_tick_commit=true "
            r"generation=(\d+) player_uuid=([0-9a-f-]{36})",
            action_prepared_rows[0] if len(action_prepared_rows) == 1 else "",
        )
        expected_binding = (
            "RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_BOUND dimension=minecraft:the_end "
            "exact_server_world=true exact_player=true rust_session_retained=true test_profile=true"
        )
        if (
            action_profile is None
            or action_profile.group(1) != str(generation)
            or action_profile.group(2) != player_uuid
            or action_prepared is None
            or action_prepared.group(1) != str(generation)
            or action_prepared.group(2) != player_uuid
            or dimension_binding_rows != [expected_binding]
        ):
            raise RuntimeError(
                "durable End-action profile did not bind to the exact traveled player session"
            )
    elif action_profile_rows or action_prepared_rows or dimension_binding_rows or any(
        marker in runtime_output
        for marker in (
            "RS_FABRIC_M3_PLAYER_ACTION_",
            "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED",
        )
    ):
        raise RuntimeError("transport-only dimension travel unexpectedly emitted a player action")

    expected_respawns = ["minecraft:the_nether", "minecraft:the_end"]
    parsed_respawns = [
        (match.group(1), match.group(2))
        for line in client_output.splitlines()
        if (match := re.fullmatch(
            r"PLAYER_RESPAWN_DIMENSION_OBSERVED index=\d+ dimension=([^ ]+) dimension_type=([^ ]+)",
            line,
        ))
    ]
    client_respawns = [dimension for dimension, _dimension_type in parsed_respawns]
    if client_respawns != expected_respawns:
        raise RuntimeError(f"headless Protocol 763 client observed the wrong Respawn sequence: {client_respawns}")
    if parsed_respawns != [(dimension, dimension) for dimension in expected_respawns]:
        raise RuntimeError(f"headless Protocol 763 client observed mismatched dimension-type identities: {parsed_respawns}")
    login_report = client_report.get("login")
    if not isinstance(login_report, dict) or login_report.get("respawnDimensions") != expected_respawns:
        raise RuntimeError(
            "Protocol 763 client report does not bind the Respawn sequence: "
            f"observed={login_report.get('respawnDimensions') if isinstance(login_report, dict) else None}"
        )
    if login_report.get("loginSuccessPackets") != 1 or login_report.get("gameJoinPackets") != 1:
        raise RuntimeError(
            "dimension travel did not stay on one initial Protocol 763 login: "
            f"loginSuccess={login_report.get('loginSuccessPackets')} gameJoin={login_report.get('gameJoinPackets')}"
        )
    if login_report.get("keepAliveResponses", 0) < 1:
        raise RuntimeError("dimension travel client did not answer any server KeepAlive packets")
    if "LOGIN_AND_CHUNKS_OK" not in client_output:
        raise RuntimeError("headless Protocol 763 client did not complete login and chunk receipt")
    if durable_end_action:
        if "M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK actions=2" not in client_output:
            raise RuntimeError("headless Protocol 763 client did not complete both post-travel End actions")
    elif "M3_CLIENT_HOLD_OPEN_COMPLETE" not in client_output:
        raise RuntimeError("headless Protocol 763 client did not complete its bounded connected session")
    evidence = {
        "dimensions": expected_dimensions,
        "transitions": parsed_steps,
        "rustGeneration": generation,
        "playerUuid": player_uuid,
        "sameRustPlayerSession": True,
        "sameJavaPlayerObject": True,
        "sameNetworkHandler": True,
        "javaPlayerCountAtClose": int(closed_player_count),
        "javaPlayerRemovalReplayedAfterClose": closed_player_count == "1",
        "worldActivity": dimension_travel_activity,
        "protocol763Respawns": expected_respawns,
        "rustTickGrants": grants,
        "javaTickAcks": acknowledgements,
        "clientLoginPackets": login_report["loginSuccessPackets"],
        "clientGameJoinPackets": login_report["gameJoinPackets"],
        "clientKeepAliveResponses": login_report["keepAliveResponses"],
    }
    if durable_end_action:
        evidence["durableActionAfterTravel"] = True
        evidence["actionDimension"] = "minecraft:the_end"
    return evidence


def verify_m3_dimension_travel_durable_action(runtime_output, dimension_travel, action_evidence):
    """Bind two End receipts to the Rust session that completed vanilla dimension travel."""
    positions = action_evidence.get("positions")
    if (
        dimension_travel.get("actionDimension") != "minecraft:the_end"
        or dimension_travel.get("durableActionAfterTravel") is not True
        or dimension_travel.get("rustGeneration") != action_evidence.get("actionGeneration")
        or str(dimension_travel.get("playerUuid", "")).lower()
        != str(action_evidence.get("playerUuid", "")).lower()
        or action_evidence.get("dimension") != "minecraft:the_end"
        or action_evidence.get("acceptedReceiptCount") != 2
        or not isinstance(positions, list)
        or len(positions) != 2
        or any(
            not isinstance(position, list)
            or len(position) != 3
            or any(not isinstance(coordinate, int) or isinstance(coordinate, bool) for coordinate in position)
            for position in positions
        )
        or action_evidence.get("sameConnectionSequentialActions") is not True
    ):
        raise RuntimeError(
            "durable End actions did not preserve the exact traveled Rust/player identity and two-action sequence"
        )
    travel_complete = _marker_lines(
        runtime_output, "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_COMPLETE "
    )
    action_prepared = _marker_lines(
        runtime_output, "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PREPARED "
    )
    dimension_bound = _marker_lines(
        runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_BOUND "
    )
    baseline_client_update = _marker_lines(
        runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT "
    )
    baseline_prepared = _marker_lines(runtime_output, PLAYER_ACTION_BASELINE_PREPARED)
    baseline_dimension_bound = _marker_lines(
        runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_DIMENSION_BOUND "
    )
    durable_intents = _marker_lines(runtime_output, PLAYER_ACTION_DURABLE_INTENT)
    durable_receipts = _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
    if (
        len(travel_complete) != 1
        or len(action_prepared) != 1
        or len(dimension_bound) != 1
        or len(baseline_client_update) != 1
        or len(baseline_prepared) != 1
        or len(baseline_dimension_bound) != 1
        or len(durable_intents) != 2
        or len(durable_receipts) != 2
        or any(
            "dimension=minecraft:the_end" not in row
            for row in durable_intents + durable_receipts + baseline_dimension_bound
        )
    ):
        raise RuntimeError("durable actions were not preceded by travel and exactly two End receipts")
    expected_player_uuid = str(action_evidence["playerUuid"]).lower()
    expected_baseline_position = tuple(positions[0])
    expected_position_texts = [",".join(map(str, position)) for position in positions]
    client_update_match = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT position=(-?\d+),(-?\d+),(-?\d+) "
        r"block=minecraft:glass state_id=\d+ after_region_readback=true exact_player=true "
        r"player_uuid=([0-9a-f-]{36})",
        baseline_client_update[0],
    )
    baseline_match = re.fullmatch(
        re.escape(PLAYER_ACTION_BASELINE_PREPARED)
        + r"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:glass state_id=\d+ "
        r"region_file_force=true region_directory_force=true region_readback=true pre_mutation=true "
        r"exact_player=true player_uuid=([0-9a-f-]{36})",
        baseline_prepared[0],
    )
    baseline_dimension_match = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_BASELINE_DIMENSION_BOUND dimension=([^ ]+) "
        r"position=(-?\d+),(-?\d+),(-?\d+) region_path=.+ exact_world=true exact_player=true",
        baseline_dimension_bound[0],
    )
    if (
        client_update_match is None
        or baseline_match is None
        or baseline_dimension_match is None
        or tuple(map(int, client_update_match.groups()[:3])) != expected_baseline_position
        or client_update_match.group(4).lower() != expected_player_uuid
        or tuple(map(int, baseline_match.groups()[:3])) != expected_baseline_position
        or baseline_match.group(4).lower() != expected_player_uuid
        or baseline_dimension_match.group(1) != "minecraft:the_end"
        or tuple(map(int, baseline_dimension_match.groups()[1:])) != expected_baseline_position
        or any(
            f"position={position}" not in row
            for row, position in zip(durable_intents + durable_receipts, expected_position_texts * 2)
        )
    ):
        raise RuntimeError(
            "durable baseline or two End receipts do not match the exact traveled player's action positions"
        )
    if not (
        runtime_output.index(travel_complete[0])
        < runtime_output.index(dimension_bound[0])
        < runtime_output.index(action_prepared[0])
        < runtime_output.index(baseline_client_update[0])
        < runtime_output.index(baseline_prepared[0])
        < runtime_output.index(baseline_dimension_bound[0])
        < runtime_output.index(durable_intents[0])
        < runtime_output.index(durable_receipts[0])
        < runtime_output.index(durable_intents[1])
        < runtime_output.index(durable_receipts[1])
    ):
        raise RuntimeError("End fixture or durable action began before its post-travel durable baseline")
    return {
        "sameRustGeneration": True,
        "samePlayerUuid": True,
        "actionDimension": "minecraft:the_end",
        "actionPositions": action_evidence["positions"],
        "separateDurableReceipts": len(durable_receipts),
        "fixturePreparedAfterTravelAndPostCommit": True,
    }


def run_concurrent_transport_pair(
    *, port, runtime_process, runtime_log, environment, evidence, server_properties_sha256
):
    usernames = ("M3ConcurrentA", "M3ConcurrentB")
    client_logs = {name: evidence / f"{name.lower()}-client.log" for name in usernames}
    client_reports = {name: evidence / f"{name.lower()}-client.json" for name in usernames}
    processes = {}
    handles = {}

    def start_client(username, hold_seconds):
        command = make_protocol_client_command(
            port,
            "--hold-open-seconds",
            str(hold_seconds),
            "--report",
            str(client_reports[username]),
            username=username,
        )
        handles[username] = client_logs[username].open("wb")
        processes[username] = subprocess.Popen(
            command,
            cwd=REPOSITORY,
            env=environment,
            stdout=handles[username],
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )

    try:
        start_client("M3ConcurrentA", 20)
        wait_for_markers(
            runtime_process,
            runtime_log,
            ["RS_FABRIC_M3_RUST_PLAYER_BOUND generation=1 "],
            timeout=120,
        )
        if processes["M3ConcurrentA"].poll() is not None:
            raise RuntimeError("first Protocol 763 player disconnected before the second Java bind")
        start_client("M3ConcurrentB", 12)
        wait_for_markers(
            runtime_process,
            runtime_log,
            ["RS_FABRIC_M3_RUST_PLAYER_BOUND generation=2 "],
            timeout=120,
        )
        if processes["M3ConcurrentA"].poll() is not None or processes["M3ConcurrentB"].poll() is not None:
            raise RuntimeError("a Protocol 763 player disconnected before both Java players were live")
        if not re.search(
            r"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=2 [^\n]* players=2 ",
            read_recent(runtime_log),
        ):
            raise RuntimeError("second Rust-authenticated player was not bound while the first Java player remained live")

        client_statuses = {}
        for username in usernames:
            client_statuses[username] = processes[username].wait(timeout=120)
            handles[username].close()
            if client_statuses[username] != 0:
                raise RuntimeError(
                    f"{username} Protocol 763 client failed with {client_statuses[username]}: "
                    f"{client_logs[username].read_text(encoding='utf-8', errors='replace')[-6000:]}"
                )
            report = json.loads(client_reports[username].read_text(encoding="utf-8"))
            login = report.get("login")
            if (
                not isinstance(login, dict)
                or login.get("loginSuccessPackets", 0) < 1
                or login.get("gameJoinPackets", 0) < 1
                or login.get("chunkDataPackets", 0) < 1
                or login.get("keepAliveResponses", 0) < 1
            ):
                raise RuntimeError(f"{username} did not complete Fabric login, chunk delivery, and keepalive: {report}")

        runtime_status = runtime_process.wait(timeout=300)
        if not terminate_profile_runtime_group(runtime_process):
            raise TimeoutError("concurrent M3 runtime process group remained alive after clean session completion")
        output = runtime_log.read_text(encoding="utf-8", errors="replace")
        if runtime_status != 0:
            raise RuntimeError(f"concurrent M3 runtime exited with {runtime_status}:\n{output[-12000:]}")
        session_evidence = verify_concurrent_transport_sessions(output)
        observer = capture_observer_report(output, evidence, "concurrent-player-sessions")
        reserved = next(
            line for line in output.splitlines() if line.startswith(OBSERVER_REPORT_RESERVED)
        )
        observer_source = Path(reserved[len(OBSERVER_REPORT_RESERVED) :])
        observer_source.unlink(missing_ok=True)
        observer_source.with_name(observer_source.name + ".lock").unlink(missing_ok=True)
        report_path = evidence / "result.json"
        report = {
            "schema": 1,
            "profile": "two concurrent offline Protocol 763 sessions",
            "clientType": "headless Protocol 763; no Prism or Minecraft GUI",
            "runtimeExitCode": runtime_status,
            "javaServerPropertiesSha256": server_properties_sha256,
            "sessions": session_evidence,
            "clients": {
                username: {
                    "exitCode": client_statuses[username],
                    "login": json.loads(client_reports[username].read_text(encoding="utf-8"))["login"],
                    "log": {
                        "path": client_logs[username].name,
                        "bytes": client_logs[username].stat().st_size,
                        "sha256": sha256(client_logs[username]),
                    },
                }
                for username in usernames
            },
            "runtimeLog": {
                "path": runtime_log.name,
                "bytes": runtime_log.stat().st_size,
                "sha256": sha256(runtime_log),
            },
            "observer": observer,
            "scope": (
                "Both distinct headless Protocol 763 players logged into one installed Fabric 1.20.1 server, "
                "were concurrently present in the Java PlayerManager, exchanged packets through separate Rust "
                "generations, and shared one Rust/Java tick authority before clean disconnect and retirement. "
                "This proves concurrent transport, Java binding, chunk delivery, and lifecycle only; it does not "
                "prove simultaneous world actions, arbitrary Mod/Create compatibility, or M3 Exit."
            ),
        }
        report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"M3_INSTALLED_CONCURRENT_PLAYER_SESSIONS_OK report={report_path} sha256={sha256(report_path)}")
    finally:
        for handle in handles.values():
            if not handle.closed:
                handle.close()
        for process in processes.values():
            if process_group_is_alive(process.pid):
                terminate_profile_runtime_group(process)


def run_concurrent_action_start_pair(
    *, base_command, runtime_process, runtime_log, environment, evidence, combined_log
):
    """Keep the seeded owner first, then synchronize both players' STARTs before STOP."""
    usernames = ("M3OverlapA", "M3OverlapB")
    release_path = evidence / "concurrent-action-start.release"
    client_logs = {name: evidence / f"{name.lower()}-client.log" for name in usernames}
    client_reports = {name: evidence / f"{name.lower()}-client.json" for name in usernames}
    ready_paths = {name: evidence / f"{name.lower()}-target.ready" for name in usernames}
    processes = {}
    handles = {}
    results = {}

    if release_path.exists() or release_path.is_symlink():
        raise RuntimeError("concurrent action START release path must be new")

    def start_client(username):
        command = list(base_command)
        username_index = command.index("--username")
        command[username_index + 1] = username
        command.extend(
            (
                "--m3-break-ready-file",
                str(ready_paths[username]),
                "--m3-break-release-file",
                str(release_path),
                "--m3-break-expect-disconnect-before-stop",
                "--report",
                str(client_reports[username]),
            )
        )
        handles[username] = client_logs[username].open("wb")
        processes[username] = subprocess.Popen(
            command,
            cwd=REPOSITORY,
            env=environment,
            stdout=handles[username],
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )

    try:
        deadline = time.monotonic() + 120
        first_username = usernames[0]
        start_client(first_username)
        while not ready_paths[first_username].is_file():
            if runtime_process.poll() is not None:
                raise RuntimeError(
                    "M3 runtime exited before the seeded owner reached the shared START barrier: "
                    f"{read_recent(runtime_log)}"
                )
            if processes[first_username].poll() is not None:
                raise RuntimeError(f"{first_username} exited before its seeded target was ready")
            if time.monotonic() >= deadline:
                raise TimeoutError(f"{first_username} did not reach the START barrier within 120 seconds")
            time.sleep(0.05)
        first_ready_path = ready_paths[first_username]
        if (
            first_ready_path.is_symlink()
            or not first_ready_path.is_file()
            or first_ready_path.read_text(encoding="utf-8") != "ready\n"
        ):
            raise RuntimeError(f"{first_username} target barrier is not a valid regular ready file")
        first_bound_rows = _marker_lines(read_recent(runtime_log), RUST_PLAYER_BOUND)
        if not any(
            re.fullmatch(
                rf"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=1 uuid=[^ ]+ "
                rf"username={re.escape(first_username)} players=1 remote=[^ ]+ handler=[^ ]+",
                row,
            )
            for row in first_bound_rows
        ):
            raise RuntimeError("the seeded M3OverlapA player must bind as generation 1 before its peer joins")
        start_client(usernames[1])

        deadline = time.monotonic() + 120
        while not all(ready_paths[name].is_file() for name in usernames):
            if runtime_process.poll() is not None:
                raise RuntimeError(
                    "M3 runtime exited before both Protocol 763 clients reached the shared START barrier: "
                    f"{read_recent(runtime_log)}"
                )
            exited = {
                username: process.returncode
                for username, process in processes.items()
                if process.poll() is not None
            }
            if exited:
                raise RuntimeError(f"Protocol 763 clients exited before both targets were ready: {exited}")
            if time.monotonic() >= deadline:
                raise TimeoutError(
                    "two concurrent Protocol 763 players did not reach the START barrier within 120 seconds"
                )
            time.sleep(0.05)

        for username in usernames:
            ready_path = ready_paths[username]
            if (
                ready_path.is_symlink()
                or not ready_path.is_file()
                or ready_path.read_text(encoding="utf-8") != "ready\n"
            ):
                raise RuntimeError(f"{username} target barrier is not a valid regular ready file")
        ready_runtime_output = read_recent(runtime_log)
        ready_bound_rows = _marker_lines(ready_runtime_output, RUST_PLAYER_BOUND)
        ready_bound = [
            re.fullmatch(
                r"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=(\d+) uuid=([^ ]+) "
                r"username=(M3OverlapA|M3OverlapB) players=(\d+) remote=([^ ]+) handler=([^ ]+)",
                row,
            )
            for row in ready_bound_rows
        ]
        if (
            len(ready_bound) != 2
            or any(row is None for row in ready_bound)
            or {row.group(3) for row in ready_bound} != set(usernames)
            or {int(row.group(4)) for row in ready_bound} != {1, 2}
        ):
            raise RuntimeError(
                "both distinct players must be Java-bound concurrently before releasing their shared START barrier"
            )
        release_path.write_text("release\n", encoding="ascii")

        for username in usernames:
            status = processes[username].wait(timeout=120)
            handles[username].close()
            client_output = client_logs[username].read_text(encoding="utf-8", errors="replace")
            if status != 0:
                raise RuntimeError(
                    f"{username} overlap client exited with {status}: {client_output[-6000:]}"
                )
            marker = "M3_PLAYER_BLOCK_BREAK_OVERLAP_FAIL_CLOSED_BEFORE_STOP "
            if client_output.count(marker) != 1 or "LOGIN_AND_CHUNKS_OK" not in client_output:
                raise RuntimeError(
                    f"{username} did not prove login, START delivery, and disconnect before STOP: "
                    f"{client_output[-6000:]}"
                )
            report = json.loads(client_reports[username].read_text(encoding="utf-8"))
            login = report.get("login")
            status_data = report.get("status")
            player_action = login.get("playerAction") if isinstance(login, dict) else None
            if (
                not isinstance(status_data, dict)
                or not isinstance(status_data.get("version"), dict)
                or status_data["version"].get("protocol") != 763
                or not isinstance(login, dict)
                or login.get("loginSuccessPackets") != 1
                or login.get("gameJoinPackets") != 1
                or login.get("chunkDataPackets", 0) < 1
                or not isinstance(player_action, dict)
                or player_action.get("startSent") is not True
                or player_action.get("stopSent") is not False
                or player_action.get("targetUnchanged") is not True
                or player_action.get("serverClosed") is not True
                or not isinstance(player_action.get("position"), list)
                or len(player_action["position"]) != 3
                or not all(type(value) is int for value in player_action["position"])
                or type(player_action.get("startSequence")) is not int
                or player_action["startSequence"] <= 0
                or type(player_action.get("expectedInitialStateId")) is not int
                or player_action["expectedInitialStateId"] <= 0
            ):
                raise RuntimeError(
                    f"{username} JSON report does not prove a pre-STOP fail-closed close: {report}"
                )
            results[username] = {
                "exitCode": status,
                "action": player_action,
                "login": {
                    "loginSuccessPackets": login["loginSuccessPackets"],
                    "gameJoinPackets": login["gameJoinPackets"],
                    "chunkDataPackets": login["chunkDataPackets"],
                    "keepAliveResponses": login.get("keepAliveResponses", 0),
                },
                "log": {
                    "path": client_logs[username].name,
                    "bytes": client_logs[username].stat().st_size,
                    "sha256": sha256(client_logs[username]),
                },
                "report": {
                    "path": client_reports[username].name,
                    "bytes": client_reports[username].stat().st_size,
                    "sha256": sha256(client_reports[username]),
                },
            }

        positions = {tuple(results[name]["action"]["position"]) for name in usernames}
        initial_states = {
            results[name]["action"]["expectedInitialStateId"] for name in usernames
        }
        if len(positions) != 1 or len(initial_states) != 1:
            raise RuntimeError(
                "both concurrent players must START the same exact block-state baseline: "
                f"positions={positions} state_ids={initial_states}"
            )
        combined_log.write_text(
            "\n".join(
                f"===== {username} =====\n"
                + client_logs[username].read_text(encoding="utf-8", errors="replace")
                for username in usernames
            ),
            encoding="utf-8",
        )
        return {
            "players": results,
            "sharedTarget": list(next(iter(positions))),
            "initialStateId": next(iter(initial_states)),
            "readyBarriers": {
                username: {
                    "path": ready_paths[username].name,
                    "bytes": ready_paths[username].stat().st_size,
                    "sha256": sha256(ready_paths[username]),
                }
                for username in usernames
            },
            "sharedRelease": {
                "path": release_path.name,
                "bytes": release_path.stat().st_size,
                "sha256": sha256(release_path),
            },
        }
    finally:
        for handle in handles.values():
            if not handle.closed:
                handle.close()
        for process in processes.values():
            if process_group_is_alive(process.pid):
                terminate_profile_runtime_group(process)


def run_concurrent_action_start_promotion_pair(
    *, base_command, runtime_process, runtime_log, environment, evidence, combined_log,
    expected_inventory_packet_id, expected_inventory_item_id, expected_initial_state_id,
    owner_completion="abort",
):
    """Prove queued START promotion after Java ABORT or an exact durable receipt."""
    if owner_completion not in ("abort", "durable-receipt"):
        raise ValueError(f"unsupported queued START promotion owner completion: {owner_completion!r}")
    usernames = ("M3OverlapA", "M3OverlapB")
    start_ready = {name: evidence / f"{name.lower()}-start.ready" for name in usernames}
    start_release = {name: evidence / f"{name.lower()}-start.release" for name in usernames}
    reports = {name: evidence / f"{name.lower()}-client.json" for name in usernames}
    logs = {name: evidence / f"{name.lower()}-client.log" for name in usernames}
    stop_ready = {name: evidence / f"{name.lower()}-stop.ready" for name in usernames}
    stop_release = {name: evidence / f"{name.lower()}-stop.release" for name in usernames}
    abort_release = {name: evidence / f"{name.lower()}-abort.release" for name in usernames}
    abort_consumed = {name: evidence / f"{name.lower()}-abort.consumed" for name in usernames}
    commit_username = "M3OverlapB" if owner_completion == "abort" else "M3OverlapA"
    abort_username = "M3OverlapA" if owner_completion == "abort" else "M3OverlapB"
    processes = {}
    handles = {}

    def client_command(username):
        command = list(base_command)
        filtered = []
        skip_next = False
        without = {
            "--report",
            "--expect-inventory-packet-id",
            "--expect-inventory-item-id",
            "--expect-inventory-item-count",
        }
        for argument in command:
            if skip_next:
                skip_next = False
                continue
            if argument in without:
                skip_next = True
                continue
            if argument == "--expect-inventory-after-m3-break":
                continue
            filtered.append(argument)
        command = filtered
        username_index = command.index("--username")
        command[username_index + 1] = username
        command.extend((
            "--m3-break-ready-file", str(start_ready[username]),
            "--m3-break-release-file", str(start_release[username]),
            "--report", str(reports[username]),
        ))
        if username == abort_username:
            command.extend((
                "--m3-break-abort-release-file", str(abort_release[username]),
                "--m3-break-abort-consumed-file", str(abort_consumed[username]),
            ))
        else:
            command.extend((
                "--expect-inventory-packet-id", str(expected_inventory_packet_id),
                "--expect-inventory-item-id", str(expected_inventory_item_id),
                "--expect-inventory-item-count", "1",
                "--expect-inventory-after-m3-break",
                "--m3-break-stop-ready-file", str(stop_ready[username]),
                "--m3-break-stop-release-file", str(stop_release[username]),
            ))
        return command

    def start_client(username):
        handles[username] = logs[username].open("wb")
        processes[username] = subprocess.Popen(
            client_command(username),
            cwd=REPOSITORY,
            env=environment,
            stdout=handles[username],
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )

    def wait_runtime(predicate, description, timeout=120, *, allow_exited=()):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            output = read_recent(runtime_log)
            if predicate(output):
                return output
            if runtime_process.poll() is not None:
                raise RuntimeError(
                    f"M3 runtime exited before {description}: {read_recent(runtime_log)}"
                )
            exited = {
                username: process.returncode
                for username, process in processes.items()
                if process.poll() is not None and username not in allow_exited
            }
            if exited:
                raise RuntimeError(f"Protocol 763 client exited before {description}: {exited}")
            time.sleep(0.025)
        raise TimeoutError(f"M3 runtime did not prove {description} within {timeout} seconds")

    def exact_ready(path, username):
        if path.is_symlink() or not path.is_file() or path.read_text(encoding="ascii") != "ready\n":
            raise RuntimeError(f"{username} did not publish an exact regular target-ready barrier")

    try:
        start_client("M3OverlapA")
        wait_for_control_file(
            start_ready["M3OverlapA"], "ready\n", 120,
            client_process=processes["M3OverlapA"], runtime_log=runtime_log,
        )
        exact_ready(start_ready["M3OverlapA"], "M3OverlapA")
        owner_bound_pattern = re.compile(
            r"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=1 uuid=([0-9a-fA-F-]{36}) "
            r"username=M3OverlapA players=1 remote=[^ ]+ handler=[^ ]+"
        )
        wait_runtime(
            lambda output: any(
                owner_bound_pattern.fullmatch(row)
                for row in _marker_lines(output, RUST_PLAYER_BOUND)
            ),
            "M3OverlapA's generation-1 Java binding",
        )
        owner_intent_pattern = re.compile(
            r"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id=([^ ]+) epoch=([^ ]+) "
            r"operation_sequence=(\d+) idempotency_key=([0-9a-fA-F-]{36}) generation=1 "
            r"uuid=([0-9a-fA-F-]{36}) phase=start position=(-?\d+),(-?\d+),(-?\d+) packet_sequence=(\d+)"
        )

        start_client("M3OverlapB")
        wait_for_control_file(
            start_ready["M3OverlapB"], "ready\n", 120,
            client_process=processes["M3OverlapB"], runtime_log=runtime_log,
        )
        exact_ready(start_ready["M3OverlapB"], "M3OverlapB")
        bound_pattern = re.compile(
            r"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=(\d+) uuid=([0-9a-fA-F-]{36}) "
            r"username=(M3OverlapA|M3OverlapB) players=(\d+) remote=[^ ]+ handler=[^ ]+"
        )
        overlap_output = wait_runtime(
            lambda output: (
                len(_marker_lines(output, "RS_FABRIC_M3_CONCURRENT_ACTION_PLAYER_VIEW_ALIGNED ")) == 1
                and len(_marker_lines(output, RUST_PLAYER_BOUND)) >= 2
            ),
            "both Java bindings and B's exact alignment to A's Glass view",
        )
        bound_rows = [
            bound_pattern.fullmatch(row)
            for row in _marker_lines(overlap_output, RUST_PLAYER_BOUND)
        ]
        bound_rows = [row for row in bound_rows if row is not None]
        identities = {
            row.group(3): {
                "generation": int(row.group(1)),
                "uuid": row.group(2).lower(),
                "username": row.group(3),
                "javaPlayerCountAtBind": int(row.group(4)),
            }
            for row in bound_rows
        }
        if (
            len(bound_rows) != 2
            or set(identities) != set(usernames)
            or identities["M3OverlapA"]["generation"] != 1
            or identities["M3OverlapB"]["generation"] != 2
            or identities["M3OverlapA"]["uuid"] == identities["M3OverlapB"]["uuid"]
            or identities["M3OverlapA"]["javaPlayerCountAtBind"] != 1
            or identities["M3OverlapB"]["javaPlayerCountAtBind"] != 2
        ):
            raise RuntimeError("the concurrent action requires two distinct ordered Java-bound player identities")
        aligned = re.fullmatch(
            r"RS_FABRIC_M3_CONCURRENT_ACTION_PLAYER_VIEW_ALIGNED "
            r"first_uuid=([0-9a-fA-F-]{36}) second_uuid=([0-9a-fA-F-]{36}) "
            r"position=(-?\d+\.\d+),(-?\d+\.\d+),(-?\d+\.\d+) "
            r"yaw=(-?\d+\.\d+) pitch=(-?\d+\.\d+) exact_target=(?:BlockPos|class_2338)"
            r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}",
            _marker_lines(overlap_output, "RS_FABRIC_M3_CONCURRENT_ACTION_PLAYER_VIEW_ALIGNED ")[0],
        )
        if (
            aligned is None
            or aligned.group(1).lower() != identities["M3OverlapA"]["uuid"]
            or aligned.group(2).lower() != identities["M3OverlapB"]["uuid"]
        ):
            raise RuntimeError("Java did not align B's view to the seeded owner A without merging player identities")

        # START has a two-second transaction deadline. Keep A at its client-side
        # ready barrier until B is fully connected and aligned; otherwise B's
        # login consumes A's live transaction window before the overlap exists.
        write_control_file(start_release["M3OverlapA"], "release\n")
        owner_output = wait_runtime(
            lambda output: any(
                owner_intent_pattern.fullmatch(row)
                for row in _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
            ),
            "M3OverlapA's Rust-owned START intent",
        )
        owner_intents = [
            owner_intent_pattern.fullmatch(row)
            for row in _marker_lines(owner_output, "RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
        ]
        owner_intent = next(row for row in owner_intents if row is not None)
        if int(owner_intent.group(3)) != 1 or int(owner_intent.group(9)) != 2:
            raise RuntimeError("M3OverlapA must own the first action at operation 1, client sequence 2")

        write_control_file(start_release["M3OverlapB"], "release\n")
        deferred_start_pattern = re.compile(
            r"RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED generation=2 owner=1 "
            r"packet_sequence=2 frame_bytes=(\d+)"
        )
        deferred_output = wait_runtime(
            lambda output: any(
                deferred_start_pattern.fullmatch(row)
                for row in _marker_lines(output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED ")
            ),
            "B's distinct START being queued behind A at the exact Rust owner boundary",
        )
        deferred_rows = [
            deferred_start_pattern.fullmatch(row)
            for row in _marker_lines(deferred_output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED ")
        ]
        deferred = next(row for row in deferred_rows if row is not None)
        if int(deferred.group(1)) <= 0:
            raise RuntimeError("B's deferred START did not retain a non-empty bounded protocol frame")
        wait_for_control_file(
            stop_ready[commit_username], "ready\n", 120,
            client_process=processes[commit_username], runtime_log=runtime_log,
        )
        if owner_completion == "durable-receipt":
            return run_concurrent_action_start_durable_receipt_promotion_after_queue(
                runtime_process=runtime_process,
                runtime_log=runtime_log,
                evidence=evidence,
                combined_log=combined_log,
                usernames=usernames,
                processes=processes,
                handles=handles,
                reports=reports,
                logs=logs,
                start_ready=start_ready,
                start_release=start_release,
                stop_ready=stop_ready,
                stop_release=stop_release,
                abort_release=abort_release,
                abort_consumed=abort_consumed,
                identities=identities,
                owner_intent=owner_intent,
                deferred=deferred,
                expected_initial_state_id=expected_initial_state_id,
                expected_inventory_packet_id=expected_inventory_packet_id,
                expected_inventory_item_id=expected_inventory_item_id,
                wait_runtime=wait_runtime,
            )

        write_control_file(abort_release["M3OverlapA"], "release\n")
        consumed_pattern = re.compile(
            r"RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA generation=1 operation_sequence=(\d+) "
            r"idempotency_key=([0-9a-fA-F-]{36})"
        )
        release_pattern = re.compile(
            r"RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED generation=1 reason=java-abort-consumed"
        )
        promoted_intent_pattern = re.compile(
            r"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id=([^ ]+) epoch=([^ ]+) "
            r"operation_sequence=(\d+) idempotency_key=([0-9a-fA-F-]{36}) generation=2 "
            r"uuid=([0-9a-fA-F-]{36}) phase=start position=(-?\d+),(-?\d+),(-?\d+) packet_sequence=2"
        )
        promoted_authorized_pattern = re.compile(
            r"RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=([^ ]+) epoch=([^ ]+) "
            r"operation_sequence=(\d+) idempotency_key=([0-9a-fA-F-]{36}) generation=2 "
            r"uuid=([0-9a-fA-F-]{36}) phase=start packet_sequence=2 "
            rf"position={M3_BLOCK_POSITION_MARKER_PATTERN}\{{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}} "
            r"expected=minecraft:glass vanilla_handler=true"
        )
        abort_authorized_pattern = re.compile(
            r"RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=([^ ]+) epoch=([^ ]+) "
            r"operation_sequence=1 idempotency_key=([0-9a-fA-F-]{36}) generation=1 "
            r"uuid=([0-9a-fA-F-]{36}) phase=abort packet_sequence=3 "
            rf"position={M3_BLOCK_POSITION_MARKER_PATTERN}\{{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}} "
            r"expected=minecraft:glass vanilla_handler=true"
        )
        java_abort_consumed_pattern = re.compile(
            r"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED generation=1 "
            r"uuid=([0-9a-fA-F-]{36}) operation_sequence=1 idempotency_key=([0-9a-fA-F-]{36}) "
            rf"position={M3_BLOCK_POSITION_MARKER_PATTERN}\{{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}}"
        )
        cleared_start_pattern = re.compile(
            r"RS_FABRIC_M3_PLAYER_ACTION_ABORTED_START_CLEARED generation=1 "
            r"operation_sequence=1 start_packets=1 stop_packets=0"
        )

        def owner_abort_and_promotion_observed(output):
            consumed_rows = _marker_lines(output, "RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA ")
            return (
                any(consumed_pattern.fullmatch(row) for row in consumed_rows)
                and any(abort_authorized_pattern.fullmatch(row) for row in _marker_lines(
                    output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED "
                ))
                and any(java_abort_consumed_pattern.fullmatch(row) for row in _marker_lines(
                    output, "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED "
                ))
                and any(cleared_start_pattern.fullmatch(row) for row in _marker_lines(
                    output, "RS_FABRIC_M3_PLAYER_ACTION_ABORTED_START_CLEARED "
                ))
                and any(release_pattern.fullmatch(row) for row in _marker_lines(
                    output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED "
                ))
                and any(promoted_intent_pattern.fullmatch(row) for row in _marker_lines(
                    output, "RS_FABRIC_M3_PLAYER_ACTION_INTENT "
                ))
                and any(promoted_authorized_pattern.fullmatch(row) for row in _marker_lines(
                    output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED "
                ))
            )

        promoted_output = wait_runtime(
            owner_abort_and_promotion_observed,
            "Java consumption of A's ABORT followed by Rust and Java promotion of B's START",
        )
        consumed = next(
            consumed_pattern.fullmatch(row)
            for row in _marker_lines(promoted_output, "RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA ")
            if consumed_pattern.fullmatch(row) is not None
        )
        promoted_intent = next(
            promoted_intent_pattern.fullmatch(row)
            for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
            if promoted_intent_pattern.fullmatch(row) is not None
        )
        promoted_authorized = next(
            promoted_authorized_pattern.fullmatch(row)
            for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ")
            if promoted_authorized_pattern.fullmatch(row) is not None
        )
        abort_authorized = next(
            abort_authorized_pattern.fullmatch(row)
            for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ")
            if abort_authorized_pattern.fullmatch(row) is not None
        )
        java_abort_consumed = next(
            java_abort_consumed_pattern.fullmatch(row)
            for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED ")
            if java_abort_consumed_pattern.fullmatch(row) is not None
        )
        cleared_start = next(
            cleared_start_pattern.fullmatch(row)
            for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_ABORTED_START_CLEARED ")
            if cleared_start_pattern.fullmatch(row) is not None
        )
        owner_release_row = next(
            row for row in _marker_lines(promoted_output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED ")
            if release_pattern.fullmatch(row)
        )
        if (
            int(consumed.group(1)) != 1
            or abort_authorized.group(1) != owner_intent.group(1)
            or abort_authorized.group(4).lower() != identities["M3OverlapA"]["uuid"]
            or java_abort_consumed.group(1).lower() != identities["M3OverlapA"]["uuid"]
            or tuple(map(int, abort_authorized.groups()[4:7]))
            != tuple(map(int, owner_intent.groups()[5:8]))
            or tuple(map(int, java_abort_consumed.groups()[2:5]))
            != tuple(map(int, owner_intent.groups()[5:8]))
            or java_abort_consumed.group(2) != consumed.group(2)
            or promoted_intent.group(1) != owner_intent.group(1)
            or promoted_authorized.group(1) != promoted_intent.group(1)
            or promoted_intent.group(5).lower() != identities["M3OverlapB"]["uuid"]
            or promoted_authorized.group(5).lower() != identities["M3OverlapB"]["uuid"]
        or tuple(map(int, promoted_intent.groups()[5:8]))
            != tuple(map(int, owner_intent.groups()[5:8]))
            or tuple(map(int, promoted_authorized.groups()[5:8]))
            != tuple(map(int, owner_intent.groups()[5:8]))
            or int(promoted_intent.group(3)) != 2
            or int(promoted_authorized.group(3)) != 2
        ):
            raise RuntimeError("A's consumed ABORT and B's promoted START do not share the exact world cell and identities")
        ordered_markers = (
            _marker_lines(promoted_output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED ")[0],
            next(row for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ") if abort_authorized_pattern.fullmatch(row)),
            next(row for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_ABORTED_START_CLEARED ") if cleared_start_pattern.fullmatch(row)),
            next(row for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED ") if java_abort_consumed_pattern.fullmatch(row)),
            owner_release_row,
            promoted_intent.group(0),
            consumed.group(0),
            promoted_authorized.group(0),
        )
        marker_offsets = tuple(promoted_output.index(row) for row in ordered_markers)
        if any(left >= right for left, right in zip(marker_offsets, marker_offsets[1:])):
            raise RuntimeError("Rust did not consume A's ABORT, release the owner, then promote and dispatch B in order")

        write_control_file(stop_release["M3OverlapB"], "release\n")
        status_b = processes["M3OverlapB"].wait(timeout=180)
        handles["M3OverlapB"].close()
        output_b = logs["M3OverlapB"].read_text(encoding="utf-8", errors="replace")
        if status_b != 0 or output_b.count("M3_PLAYER_BLOCK_BREAK_OK ") != 1:
            raise RuntimeError(
                f"promoted M3OverlapB action failed before its real Java block update: {output_b[-8000:]}"
            )
        report_b = json.loads(reports["M3OverlapB"].read_text(encoding="utf-8"))
        login_b = report_b.get("login")
        action_b = login_b.get("playerAction") if isinstance(login_b, dict) else None
        if (
            report_b.get("status", {}).get("version", {}).get("protocol") != 763
            or not isinstance(login_b, dict)
            or login_b.get("loginSuccessPackets") != 1
            or login_b.get("gameJoinPackets") != 1
            or login_b.get("chunkDataPackets", 0) < 1
            or not isinstance(action_b, dict)
            or action_b.get("position") != list(map(int, owner_intent.groups()[5:8]))
            or action_b.get("startSequence") != 2
            or action_b.get("stopSequence") != 3
            or action_b.get("finalStateId") != 0
            or action_b.get("expectedInitialStateId") != 519
            or action_b.get("acknowledgedSequences") != [2, 3]
            or not isinstance(action_b.get("inventoryUpdates"), list)
            or len(action_b["inventoryUpdates"]) != 1
            or action_b["inventoryUpdates"][0].get("packetId") != expected_inventory_packet_id
            or action_b["inventoryUpdates"][0].get("itemId") != expected_inventory_item_id
            or action_b["inventoryUpdates"][0].get("itemCount") != 1
            or action_b["inventoryUpdates"][0].get("screenSlot") != 36
        ):
            raise RuntimeError(f"promoted B action report lacks exact Air, receipt-gated ACKs, or Diamond: {report_b}")

        durable_output = wait_runtime(
            lambda output: (
                len(_marker_lines(output, WORLD_DURABLE_RECEIPT)) == 1
                and any(
                    PLAYER_ACTION_DURABILITY_GATE_RELEASE_PATTERN.fullmatch(row)
                    for row in _marker_lines(output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
                )
            ),
            "B's exact durable world receipt and post-receipt action packet release",
        )
        if runtime_process.poll() is not None:
            raise RuntimeError("M3 runtime stopped before A received its ABORT-consumed control signal")
        write_control_file(abort_consumed["M3OverlapA"], "consumed\n")
        status_a = processes["M3OverlapA"].wait(timeout=120)
        handles["M3OverlapA"].close()
        output_a = logs["M3OverlapA"].read_text(encoding="utf-8", errors="replace")
        if status_a != 0 or output_a.count("M3_PLAYER_BLOCK_BREAK_ABORT_CONSUMED_AND_PROMOTED ") != 1:
            raise RuntimeError(f"M3OverlapA did not observe its consumed ABORT and promoted peer: {output_a[-8000:]}")
        report_a = json.loads(reports["M3OverlapA"].read_text(encoding="utf-8"))
        login_a = report_a.get("login")
        action_a = login_a.get("playerAction") if isinstance(login_a, dict) else None
        if (
            report_a.get("status", {}).get("version", {}).get("protocol") != 763
            or not isinstance(login_a, dict)
            or login_a.get("loginSuccessPackets") != 1
            or login_a.get("gameJoinPackets") != 1
            or login_a.get("chunkDataPackets", 0) < 1
            or not isinstance(action_a, dict)
            or action_a.get("position") != action_b.get("position")
            or action_a.get("startSequence") != 2
            or action_a.get("abortSequence") != 3
            or action_a.get("startSent") is not True
            or action_a.get("stopSent") is not False
            or action_a.get("abortSent") is not True
            or action_a.get("abortConsumed") is not True
            or action_a.get("acknowledgedSequences") != [2, 3]
            or any(
                update.get("stateId") != 0
                for update in action_a.get("postAbortBlockUpdates", [])
            )
        ):
            raise RuntimeError(f"A's action report does not prove an acknowledged non-mutating ABORT: {report_a}")

        all_output = read_recent(runtime_log)
        action_intent_pattern = re.compile(
            r"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id=([^ ]+) epoch=([^ ]+) "
            r"operation_sequence=(\d+) idempotency_key=([0-9a-fA-F-]{36}) generation=(\d+) "
            r"uuid=([0-9a-fA-F-]{36}) phase=(start|abort|stop) position=(-?\d+),(-?\d+),(-?\d+) "
            r"packet_sequence=(\d+)"
        )
        action_intents = [
            action_intent_pattern.fullmatch(row)
            for row in _marker_lines(all_output, "RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
        ]
        action_intents = [row for row in action_intents if row is not None]
        observed_action_chain = [
            (int(row.group(5)), row.group(7), int(row.group(3)), int(row.group(11)))
            for row in action_intents
        ]
        if observed_action_chain != [(1, "start", 1, 2), (1, "abort", 1, 3), (2, "start", 2, 2), (2, "stop", 2, 3)]:
            # The STOP permit is emitted only after B leaves its control barrier.
            raise RuntimeError(f"runtime action ownership did not follow the exact START/ABORT/promotion/STOP chain: {observed_action_chain}")
        for username in usernames:
            if not handles[username].closed:
                handles[username].close()
        combined_log.write_text(
            "\n".join(
                f"===== {username} =====\n"
                + logs[username].read_text(encoding="utf-8", errors="replace")
                for username in usernames
            ),
            encoding="utf-8",
        )
        barrier_paths = {
            "aStartReady": start_ready["M3OverlapA"],
            "aStartRelease": start_release["M3OverlapA"],
            "bStartReady": start_ready["M3OverlapB"],
            "bStartRelease": start_release["M3OverlapB"],
            "bStopReady": stop_ready["M3OverlapB"],
            "bStopRelease": stop_release["M3OverlapB"],
            "aAbortRelease": abort_release["M3OverlapA"],
            "aAbortConsumed": abort_consumed["M3OverlapA"],
        }
        return {
            "mode": "owner-abort-consumed-queued-start-promoted-durable-break",
            "players": {
                "M3OverlapA": {
                    "identity": identities["M3OverlapA"],
                    "action": action_a,
                    "log": {"path": logs["M3OverlapA"].name, "bytes": logs["M3OverlapA"].stat().st_size, "sha256": sha256(logs["M3OverlapA"])},
                    "report": {"path": reports["M3OverlapA"].name, "bytes": reports["M3OverlapA"].stat().st_size, "sha256": sha256(reports["M3OverlapA"])},
                },
                "M3OverlapB": {
                    "identity": identities["M3OverlapB"],
                    "action": action_b,
                    "log": {"path": logs["M3OverlapB"].name, "bytes": logs["M3OverlapB"].stat().st_size, "sha256": sha256(logs["M3OverlapB"])},
                    "report": {"path": reports["M3OverlapB"].name, "bytes": reports["M3OverlapB"].stat().st_size, "sha256": sha256(reports["M3OverlapB"])},
                },
            },
            "sessionIdentities": [identities[name] for name in usernames],
            "sharedTarget": action_b["position"],
            "initialStateId": action_b["expectedInitialStateId"],
            "abortOperationSequence": int(consumed.group(1)),
            "queuedStartFrameBytes": int(deferred.group(1)),
            "promotedActionGeneration": 2,
            "acceptedDurableWorldReceipt": True,
            "barriers": {
                key: {"path": path.name, "bytes": path.stat().st_size, "sha256": sha256(path)}
                for key, path in barrier_paths.items()
            },
            "runtimeEvidence": {
                "ownerAbortConsumedByJava": consumed.group(0),
                "ownerRelease": next(row for row in _marker_lines(durable_output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED ") if release_pattern.fullmatch(row)),
                "promotedStartIntent": promoted_intent.group(0),
                "promotedStartJavaAuthorized": promoted_authorized.group(0),
                "durableWorldReceipt": _marker_lines(durable_output, WORLD_DURABLE_RECEIPT)[0],
            },
            "clientExitCodes": {"M3OverlapA": status_a, "M3OverlapB": status_b},
        }
    finally:
        for handle in handles.values():
            if not handle.closed:
                handle.close()
        for process in processes.values():
            if process_group_is_alive(process.pid):
                terminate_profile_runtime_group(process)


def run_concurrent_action_start_durable_receipt_promotion_after_queue(
    *, runtime_process, runtime_log, evidence, combined_log, usernames, processes,
    handles, reports, logs, start_ready, start_release, stop_ready, stop_release,
    abort_release, abort_consumed, identities, owner_intent, deferred,
    expected_initial_state_id, expected_inventory_packet_id, expected_inventory_item_id,
    wait_runtime,
):
    """Require a committed owner's exact durable receipt to release and promote the queued peer START."""
    owner = "M3OverlapA"
    promoted = "M3OverlapB"
    uuid_pattern = r"[0-9a-fA-F-]{36}"
    target = tuple(map(int, owner_intent.groups()[5:8]))
    if set(usernames) != {owner, promoted}:
        raise RuntimeError("durable-receipt promotion requires the fixed generation-1 A and generation-2 B sessions")
    write_control_file(stop_release[owner], "release\n")

    durable_receipt_pattern = re.compile(
        rf"{re.escape(WORLD_DURABLE_RECEIPT)}world_id=({uuid_pattern}) sequence=(\d+) revision=(\d+) "
        + rf"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"after=minecraft:air after_state_id=0 global_flush=false "
        + r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        + r"participant_readback=true participant_wal_cleared=true participant_file_force=true "
        + r"participant_directory_force=true region_file_force=true region_directory_force=true "
        + r"receipt_participant_file_force=true receipt_participant_directory_force=true "
        + r"receipt_region_file_force=true receipt_region_directory_force=true "
        + r"chunk_clean_at_region_save=true digest=([0-9a-f]{64}) durable=true"
    )
    durable_commit_accepted_pattern = re.compile(
        re.escape(WORLD_COMMIT_DURABLE_ACCEPTED)
        + r"sequence=(\d+) revision=(\d+) durable_revision=(\d+)"
    )
    owner_receipt_accepted_pattern = re.compile(
        rf"RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED generation=1 "
        rf"operation_sequence=1 idempotency_key=({uuid_pattern}) world_sequence=(\d+) "
        r"durable_revision=(\d+) durable_receipt=true packet_gate_released=true"
    )
    owner_gate_release_pattern = re.compile(
        rf"{re.escape(PLAYER_ACTION_DURABILITY_GATE_RELEASED)}tick_sequence=(\d+) "
        r"operation_sequence=1 generation=1 position=(-?\d+),(-?\d+),(-?\d+) durable_receipt=true"
    )
    owner_release_pattern = re.compile(
        r"RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED generation=1 reason=durable-world-receipt"
    )
    promoted_intent_pattern = re.compile(
        rf"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id=([^ ]+) epoch=([^ ]+) "
        rf"operation_sequence=2 idempotency_key=({uuid_pattern}) generation=2 "
        rf"uuid=({uuid_pattern}) phase=start position=(-?\d+),(-?\d+),(-?\d+) packet_sequence=2"
    )
    promoted_authorized_pattern = re.compile(
        rf"RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=([^ ]+) epoch=([^ ]+) "
        rf"operation_sequence=2 idempotency_key=({uuid_pattern}) generation=2 "
        rf"uuid=({uuid_pattern}) phase=start packet_sequence=2 "
        rf"position={M3_BLOCK_POSITION_MARKER_PATTERN}\{{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}} "
        r"expected=minecraft:glass vanilla_handler=true"
    )
    promoted_air_action_pattern = re.compile(
        rf"RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=2 uuid=({uuid_pattern}) "
        r"action=START_DESTROY_BLOCK sequence=2 "
        rf"position={M3_BLOCK_POSITION_MARKER_PATTERN}\{{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}} "
        r"block=minecraft:air state_id=0 exact_handler=true players=2"
    )
    promoted_stale_start_pattern = m3_stale_target_start_abort_only_pattern(
        uuid_pattern=uuid_pattern,
        generation=2,
        operation_sequence=2,
    )

    def receipt_promoted_start_observed(output):
        receipts = [
            durable_receipt_pattern.fullmatch(row)
            for row in _marker_lines(output, WORLD_DURABLE_RECEIPT)
        ]
        durable_commits = [
            durable_commit_accepted_pattern.fullmatch(row)
            for row in _marker_lines(output, WORLD_COMMIT_DURABLE_ACCEPTED)
        ]
        accepted = [
            owner_receipt_accepted_pattern.fullmatch(row)
            for row in _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED ")
        ]
        gates = [
            owner_gate_release_pattern.fullmatch(row)
            for row in _marker_lines(output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        ]
        promoted_intents = [
            promoted_intent_pattern.fullmatch(row)
            for row in _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
        ]
        promoted_authorizations = [
            promoted_authorized_pattern.fullmatch(row)
            for row in _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ")
        ]
        promoted_air_actions = [
            promoted_air_action_pattern.fullmatch(row)
            for row in _marker_lines(output, "RS_FABRIC_M3_JAVA_PLAYER_ACTION ")
        ]
        stale_starts = [
            promoted_stale_start_pattern.fullmatch(row)
            for row in _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_STALE_TARGET_START_ABORT_ONLY ")
        ]
        return (
            len(receipts) == len(durable_commits) == len(accepted) == len(gates) == 1
            and len(_marker_lines(output, WORLD_DURABLE_RECEIPT)) == 1
            and any(owner_release_pattern.fullmatch(row) for row in _marker_lines(
                output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED "
            ))
            and any(row is not None for row in promoted_intents)
            and any(row is not None for row in promoted_authorizations)
            and any(row is not None for row in promoted_air_actions)
            and any(row is not None for row in stale_starts)
        )

    promoted_output = wait_runtime(
        receipt_promoted_start_observed,
        "A's durable world receipt releasing the owner before B's queued START is promoted and observed against Air",
        timeout=240,
        allow_exited=(owner,),
    )
    durable_receipt = next(
        durable_receipt_pattern.fullmatch(row)
        for row in _marker_lines(promoted_output, WORLD_DURABLE_RECEIPT)
        if durable_receipt_pattern.fullmatch(row) is not None
    )
    durable_commit_accepted = next(
        durable_commit_accepted_pattern.fullmatch(row)
        for row in _marker_lines(promoted_output, WORLD_COMMIT_DURABLE_ACCEPTED)
        if durable_commit_accepted_pattern.fullmatch(row) is not None
    )
    owner_receipt_accepted = next(
        owner_receipt_accepted_pattern.fullmatch(row)
        for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED ")
        if owner_receipt_accepted_pattern.fullmatch(row) is not None
    )
    owner_gate_release = next(
        owner_gate_release_pattern.fullmatch(row)
        for row in _marker_lines(promoted_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        if owner_gate_release_pattern.fullmatch(row) is not None
    )
    owner_release_row = next(
        row for row in _marker_lines(promoted_output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED ")
        if owner_release_pattern.fullmatch(row)
    )
    promoted_intent = next(
        promoted_intent_pattern.fullmatch(row)
        for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
        if promoted_intent_pattern.fullmatch(row) is not None
    )
    promoted_authorized = next(
        promoted_authorized_pattern.fullmatch(row)
        for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ")
        if promoted_authorized_pattern.fullmatch(row) is not None
    )
    promoted_air_action = next(
        promoted_air_action_pattern.fullmatch(row)
        for row in _marker_lines(promoted_output, "RS_FABRIC_M3_JAVA_PLAYER_ACTION ")
        if promoted_air_action_pattern.fullmatch(row) is not None
    )
    promoted_stale_start = next(
        promoted_stale_start_pattern.fullmatch(row)
        for row in _marker_lines(promoted_output, "RS_FABRIC_M3_PLAYER_ACTION_STALE_TARGET_START_ABORT_ONLY ")
        if promoted_stale_start_pattern.fullmatch(row) is not None
    )
    owner_world_sequence = int(owner_receipt_accepted.group(2))
    owner_durable_revision = int(owner_receipt_accepted.group(3))
    if (
        not m3_receipt_matches_owner_action_only(
            owner_receipt_accepted.group(1), owner_intent.group(4), promoted_intent.group(3)
        )
        or durable_receipt.group(1).lower() != owner_intent.group(1).lower()
        or owner_world_sequence != int(durable_receipt.group(2))
        or owner_durable_revision != int(durable_receipt.group(3))
        or int(durable_commit_accepted.group(1)) != int(durable_receipt.group(2))
        or int(durable_commit_accepted.group(2)) != int(durable_receipt.group(3))
        or int(durable_commit_accepted.group(3)) != int(durable_receipt.group(3))
        or tuple(map(int, durable_receipt.groups()[3:6])) != target
        or tuple(map(int, owner_gate_release.groups()[1:4])) != target
        or owner_intent.group(1) != promoted_intent.group(1)
        or owner_intent.group(2) != promoted_intent.group(2)
        or owner_intent.group(3) != "1"
        or owner_intent.group(5).lower() != identities[owner]["uuid"]
        or promoted_intent.group(4).lower() != identities[promoted]["uuid"]
        or int(promoted_intent.group(5)) != target[0]
        or int(promoted_intent.group(6)) != target[1]
        or int(promoted_intent.group(7)) != target[2]
        or promoted_authorized.group(1) != promoted_intent.group(1)
        or promoted_authorized.group(2) != promoted_intent.group(2)
        or promoted_authorized.group(3).lower() != promoted_intent.group(3).lower()
        or promoted_authorized.group(4).lower() != identities[promoted]["uuid"]
        or tuple(map(int, promoted_authorized.groups()[4:7])) != target
        or promoted_air_action.group(1).lower() != identities[promoted]["uuid"]
        or tuple(map(int, promoted_air_action.groups()[1:4])) != target
        or promoted_stale_start.group(1).lower() != identities[promoted]["uuid"]
        or tuple(map(int, promoted_stale_start.groups()[1:4])) != target
    ):
        raise RuntimeError(
            "B's promoted START did not follow A's exact durable receipt on the shared world cell and player identities"
        )

    abort_authorized_pattern = re.compile(
        rf"RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=([^ ]+) epoch=([^ ]+) "
        rf"operation_sequence=2 idempotency_key=({uuid_pattern}) generation=2 "
        rf"uuid=({uuid_pattern}) phase=abort packet_sequence=3 "
        rf"position={M3_BLOCK_POSITION_MARKER_PATTERN}\{{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}} "
        r"expected=minecraft:glass vanilla_handler=true"
    )
    cleared_start_pattern = re.compile(
        r"RS_FABRIC_M3_PLAYER_ACTION_ABORTED_START_CLEARED generation=2 "
        r"operation_sequence=2 start_packets=1 stop_packets=0"
    )
    java_abort_consumed_pattern = re.compile(
        rf"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED generation=2 "
        rf"uuid=({uuid_pattern}) operation_sequence=2 idempotency_key=({uuid_pattern}) "
        rf"position={M3_BLOCK_POSITION_MARKER_PATTERN}\{{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}}"
    )
    consumed_pattern = re.compile(
        rf"RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA generation=2 operation_sequence=2 "
        rf"idempotency_key=({uuid_pattern})"
    )
    abort_owner_release_pattern = re.compile(
        r"RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED generation=2 reason=java-abort-consumed"
    )

    write_control_file(abort_release[promoted], "release\n")

    def promoted_abort_observed(output):
        return (
            any(consumed_pattern.fullmatch(row) for row in _marker_lines(
                output, "RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA "
            ))
            and any(abort_authorized_pattern.fullmatch(row) for row in _marker_lines(
                output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED "
            ))
            and any(java_abort_consumed_pattern.fullmatch(row) for row in _marker_lines(
                output, "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED "
            ))
            and any(cleared_start_pattern.fullmatch(row) for row in _marker_lines(
                output, "RS_FABRIC_M3_PLAYER_ACTION_ABORTED_START_CLEARED "
            ))
            and any(abort_owner_release_pattern.fullmatch(row) for row in _marker_lines(
                output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED "
            ))
        )

    runtime_output = wait_runtime(
        promoted_abort_observed,
        "B's exact ABORT being consumed after its durable-receipt-promoted START",
        timeout=120,
        allow_exited=(owner,),
    )
    consumed = next(
        consumed_pattern.fullmatch(row)
        for row in _marker_lines(runtime_output, "RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA ")
        if consumed_pattern.fullmatch(row) is not None
    )
    abort_authorized = next(
        abort_authorized_pattern.fullmatch(row)
        for row in _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ")
        if abort_authorized_pattern.fullmatch(row) is not None
    )
    java_abort_consumed = next(
        java_abort_consumed_pattern.fullmatch(row)
        for row in _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED ")
        if java_abort_consumed_pattern.fullmatch(row) is not None
    )
    cleared_start = next(
        cleared_start_pattern.fullmatch(row)
        for row in _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_ABORTED_START_CLEARED ")
        if cleared_start_pattern.fullmatch(row) is not None
    )
    abort_release_row = next(
        row for row in _marker_lines(runtime_output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED ")
        if abort_owner_release_pattern.fullmatch(row)
    )
    if (
        len(_marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)) != 1
        or consumed.group(1).lower() != promoted_intent.group(3).lower()
        or abort_authorized.group(1) != promoted_intent.group(1)
        or abort_authorized.group(2) != promoted_intent.group(2)
        or abort_authorized.group(3).lower() != promoted_intent.group(3).lower()
        or abort_authorized.group(4).lower() != identities[promoted]["uuid"]
        or tuple(map(int, abort_authorized.groups()[4:7])) != target
        or java_abort_consumed.group(1).lower() != identities[promoted]["uuid"]
        or java_abort_consumed.group(2).lower() != promoted_intent.group(3).lower()
        or tuple(map(int, java_abort_consumed.groups()[2:5])) != target
        or not any(owner_release_pattern.fullmatch(row) for row in _marker_lines(
            runtime_output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED "
        ))
    ):
        raise RuntimeError("B's exact ABORT did not clear and release only its receipt-promoted Air-target START")

    ordered_rows = (
        next(row for row in _marker_lines(runtime_output, "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED ")
             if row.startswith("RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED generation=2 owner=1 ")),
        durable_commit_accepted.group(0),
        owner_release_row,
        promoted_intent.group(0),
        promoted_authorized.group(0),
        promoted_stale_start.group(0),
        promoted_air_action.group(0),
        abort_authorized.group(0),
        next(row for row in _marker_lines(runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_ABORTED_START_CLEARED ")
             if cleared_start_pattern.fullmatch(row)),
        java_abort_consumed.group(0),
        abort_release_row,
        consumed.group(0),
    )
    offsets = tuple(runtime_output.index(row) for row in ordered_rows)
    if any(left >= right for left, right in zip(offsets, offsets[1:])):
        raise RuntimeError("queued START promotion and ABORT release did not follow durable-receipt order")

    if runtime_process.poll() is not None:
        raise RuntimeError("M3 runtime stopped before B received its Java-consumed ABORT control signal")
    write_control_file(abort_consumed[promoted], "consumed\n")
    client_statuses = {owner: processes[owner].wait(timeout=180), promoted: processes[promoted].wait(timeout=120)}
    for username in usernames:
        if not handles[username].closed:
            handles[username].close()
    client_outputs = {
        username: logs[username].read_text(encoding="utf-8", errors="replace")
        for username in usernames
    }
    if (
        client_statuses[owner] != 0
        or client_statuses[promoted] != 0
        or client_outputs[owner].count("M3_PLAYER_BLOCK_BREAK_OK ") != 1
        or client_outputs[promoted].count("M3_PLAYER_BLOCK_BREAK_ABORT_CONSUMED_AND_PROMOTED ") != 1
    ):
        raise RuntimeError(
            "durable owner A and promoted safe-ABORT client did not both complete: "
            f"A={client_outputs[owner][-5000:]} B={client_outputs[promoted][-5000:]}"
        )
    client_reports = {
        username: json.loads(reports[username].read_text(encoding="utf-8"))
        for username in usernames
    }
    for username, report in client_reports.items():
        login = report.get("login")
        if (
            report.get("status", {}).get("version", {}).get("protocol") != 763
            or not isinstance(login, dict)
            or login.get("loginSuccessPackets") != 1
            or login.get("gameJoinPackets") != 1
            or login.get("chunkDataPackets", 0) < 1
        ):
            raise RuntimeError(f"{username} durable-receipt promotion report lacks real Protocol 763 login: {report}")
    action_a = client_reports[owner].get("login", {}).get("playerAction")
    action_b = client_reports[promoted].get("login", {}).get("playerAction")
    if (
        not isinstance(action_a, dict)
        or action_a.get("position") != list(target)
        or action_a.get("startSequence") != 2
        or action_a.get("stopSequence") != 3
        or action_a.get("finalStateId") != 0
        or action_a.get("expectedInitialStateId") != expected_initial_state_id
        or expected_initial_state_id != 519
        or action_a.get("acknowledgedSequences") != [2, 3]
        or not isinstance(action_a.get("inventoryUpdates"), list)
        or len(action_a["inventoryUpdates"]) != 1
        or action_a["inventoryUpdates"][0].get("packetId") != expected_inventory_packet_id
        or action_a["inventoryUpdates"][0].get("itemId") != expected_inventory_item_id
        or action_a["inventoryUpdates"][0].get("itemCount") != 1
        or action_a["inventoryUpdates"][0].get("screenSlot") != 36
        or not isinstance(action_b, dict)
        or action_b.get("position") != list(target)
        or action_b.get("expectedInitialStateId") != expected_initial_state_id
        or action_b.get("startSequence") != 2
        or action_b.get("abortSequence") != 3
        or action_b.get("startSent") is not True
        or action_b.get("stopSent") is not False
        or action_b.get("abortSent") is not True
        or action_b.get("abortConsumed") is not True
        or action_b.get("acknowledgedSequences") != [2, 3]
    ):
        raise RuntimeError("A's exact Diamond commit or B's exact post-receipt ABORT report is malformed")

    observed_action_chain = _m3_player_action_intent_chain(runtime_output)
    if observed_action_chain != [
        (1, "start", 1, 2),
        (1, "stop", 1, 3),
        (2, "start", 2, 2),
        (2, "abort", 2, 3),
    ]:
        raise RuntimeError(f"runtime action ownership did not follow exact receipt/promotion/ABORT order: {observed_action_chain}")

    combined_log.write_text(
        "\n".join(f"===== {username} =====\n{client_outputs[username]}" for username in usernames),
        encoding="utf-8",
    )
    barrier_paths = {
        "aStartReady": start_ready[owner],
        "aStartRelease": start_release[owner],
        "aStopReady": stop_ready[owner],
        "aStopRelease": stop_release[owner],
        "bStartReady": start_ready[promoted],
        "bStartRelease": start_release[promoted],
        "bAbortRelease": abort_release[promoted],
        "bAbortConsumed": abort_consumed[promoted],
    }
    return {
        "mode": "owner-durable-receipt-queued-start-promoted-safe-abort",
        "players": {
            username: {
                "identity": identities[username],
                "action": action_a if username == owner else action_b,
                "log": {
                    "path": logs[username].name,
                    "bytes": logs[username].stat().st_size,
                    "sha256": sha256(logs[username]),
                },
                "report": {
                    "path": reports[username].name,
                    "bytes": reports[username].stat().st_size,
                    "sha256": sha256(reports[username]),
                },
            }
            for username in usernames
        },
        "sessionIdentities": [identities[name] for name in usernames],
        "sharedTarget": list(target),
        "initialStateId": expected_initial_state_id,
        "queuedStartFrameBytes": int(deferred.group(1)),
        "durableOwnerActionGeneration": 1,
        "promotedActionGeneration": 2,
        "successfulActionGeneration": 1,
        "acceptedDurableWorldReceipt": True,
        "safePostReceiptAbort": True,
        "barriers": {
            key: {"path": path.name, "bytes": path.stat().st_size, "sha256": sha256(path)}
            for key, path in barrier_paths.items()
        },
        "runtimeEvidence": {
            "ownerDurableWorldReceiptAccepted": owner_receipt_accepted.group(0),
            "ownerDurabilityGateRelease": next(
                row for row in _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
                if owner_gate_release_pattern.fullmatch(row)
            ),
            "durableOwnerRelease": owner_release_row,
            "durableWorldCommitAccepted": durable_commit_accepted.group(0),
            "promotedStartIntent": promoted_intent.group(0),
            "promotedStartJavaAuthorized": promoted_authorized.group(0),
            "promotedStaleStartRestrictedToAbort": promoted_stale_start.group(0),
            "promotedStartObservedAir": promoted_air_action.group(0),
            "promotedAbortConsumedByJava": consumed.group(0),
            "promotedAbortOwnerRelease": abort_release_row,
            "durableWorldReceipt": durable_receipt.group(0),
        },
        "clientExitCodes": client_statuses,
    }


def run_off_thread_inventory_fault_profile(
    *, runtime, source, fixture, evidence, environment, frontend_jar, inventory_probe_mod,
    run_id, gradle_log, cargo_log, keep_fixture, post_ack_replay_fault=False,
):
    java_port = reserve_port()
    child_processes = []

    def run_clean_phase(name, command, rust_port, *, target_position=None):
        runtime_log = evidence / f"{name}-runtime.log"
        client_log = evidence / f"{name}-client.log"
        phase_properties_hash = sha256(fixture / "server.properties")
        process, child_environment = start_profile_runtime(
            runtime, fixture, environment, runtime_log, rust_port, command, child_processes
        )
        output_at_start = read_recent(runtime_log)
        mod_ids = inventory_probe_ids(output_at_start, expected_off_thread_fault=False)
        client_arguments = ["--expect-empty-inventory-packet-id", str(mod_ids["packetId"])]
        if target_position is not None:
            client_arguments.extend(("--expect-block-update", "auto"))
        client_arguments.extend(("--hold-open-seconds", "2"))
        with client_log.open("wb") as log:
            subprocess.run(
                make_protocol_client_command(rust_port, *client_arguments),
                cwd=REPOSITORY,
                env=child_environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                check=True,
                timeout=120,
            )
        status = process.wait(timeout=300)
        if not terminate_profile_runtime_group(process):
            raise TimeoutError(f"{name} runtime process group PGID={process.pid} did not stop after SIGKILL")
        child_processes.remove(process)
        output = runtime_log.read_text(encoding="utf-8", errors="replace")
        client_output = client_log.read_text(encoding="utf-8", errors="replace")
        if status != 0:
            raise RuntimeError(f"{name} installed runtime exited with {status}:\n{output[-14000:]}")
        identity = verify_clean_m3_session(
            output,
            client_output,
            label=name,
            properties_sha256=phase_properties_hash,
            java_port=java_port,
        )
        if identity["inventoryPacketId"] != mod_ids["packetId"]:
            raise RuntimeError(f"{name} Mod registry and player persistence probe disagree on packet ID")
        identity["modItemId"] = mod_ids["itemId"]
        observer = capture_observer_report(output, evidence, name)
        return {
            "identity": identity,
            "runtimeExitCode": status,
            "propertiesSha256": phase_properties_hash,
            "runtimeLog": {"path": runtime_log.name, "bytes": runtime_log.stat().st_size, "sha256": sha256(runtime_log)},
            "clientLog": {"path": client_log.name, "bytes": client_log.stat().st_size, "sha256": sha256(client_log)},
            "observer": observer,
            "runtimeOutput": output,
            "clientOutput": client_output,
        }

    try:
        install_fixture(source, fixture, frontend_jar, java_port, run_id, inventory_probe_mod)
        properties_hash = sha256(fixture / "server.properties")
        level_match = re.search(
            r"^level-name=(.+)$", (fixture / "server.properties").read_text(encoding="ascii"), re.M
        )
        if level_match is None:
            raise RuntimeError("isolated fixture omitted its exact world level name")
        level = level_match.group(1)
        player_data = fixture / level / "playerdata"

        baseline_port = reserve_port()
        while baseline_port == java_port:
            baseline_port = reserve_port()
        baseline = run_clean_phase(
            "baseline",
            ["--m3-player-action-smoke-prepare-glass"],
            baseline_port,
            target_position=True,
        )
        baseline_uuid = baseline["identity"]["playerUuid"]
        if baseline_uuid != re.search(
            r"uuid=([^ ]+)", next(
                line for line in baseline["runtimeOutput"].splitlines()
                if line.startswith(SESSION_COMPLETE)
            )
        ).group(1):
            raise RuntimeError("baseline empty-inventory identity differs from the completed player session")
        prepared_glass_lines = [
            line for line in baseline["runtimeOutput"].splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_PREPARED ")
        ]
        prepared_glass = re.search(
            r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
            r"block=minecraft:glass state_id=(\d+) loaded=true write=true exact_player=true "
            r"player_uuid=([^ ]+)",
            prepared_glass_lines[0] if len(prepared_glass_lines) == 1 else "",
        )
        if prepared_glass is None or prepared_glass.group(5) != baseline_uuid:
            raise RuntimeError("baseline did not durably prepare one exact Glass target for its saved player")
        baseline_position = tuple(map(int, prepared_glass.groups()[:3]))
        baseline_glass_state_id = int(prepared_glass.group(4))
        baseline_block_updates = [
            line for line in baseline["clientOutput"].splitlines()
            if line.startswith("BLOCK_UPDATE_RECEIVED ")
            and f"position={baseline_position}" in line
            and f"state_id={baseline_glass_state_id}" in line
        ]
        if len(baseline_block_updates) != 1:
            raise RuntimeError("baseline Protocol 763 client did not observe the exact prepared Glass target")
        baseline_file = player_data / f"{baseline_uuid}.dat"
        if not baseline_file.is_file() or baseline_file.is_symlink():
            raise RuntimeError(f"normal baseline did not persist the exact offline player's NBT: {baseline_file}")
        baseline_playerdata = {
            "relativePath": str(baseline_file.relative_to(fixture)),
            "bytes": baseline_file.stat().st_size,
            "sha256": sha256(baseline_file),
        }

        fault_port = reserve_port()
        while fault_port in (java_port, baseline_port):
            fault_port = reserve_port()
        fault_name = "post-ack-replay-fault" if post_ack_replay_fault else "off-thread-fault"
        fault_runtime_log = evidence / f"{fault_name}-runtime.log"
        fault_client_log = evidence / f"{fault_name}-client.log"
        fault_properties_hash = sha256(fixture / "server.properties")
        fault_command = (
            "--m3-player-inventory-callback-post-ack-replay-fault"
            if post_ack_replay_fault
            else "--m3-player-inventory-callback-off-thread-fault"
        )
        fault_process, fault_environment = start_profile_runtime(
            runtime,
            fixture,
            environment,
            fault_runtime_log,
            fault_port,
            [fault_command],
            child_processes,
        )
        fault_startup = read_recent(fault_runtime_log)
        fault_mod_ids = inventory_probe_ids(fault_startup, expected_off_thread_fault=True)
        if fault_mod_ids != {
            "itemId": baseline["identity"]["modItemId"],
            "packetId": baseline["identity"]["inventoryPacketId"],
        }:
            raise RuntimeError("off-thread fault Mod registry differs from the baseline packet registry")
        with fault_client_log.open("wb") as log:
            subprocess.run(
                make_protocol_client_command(
                    fault_port,
                    "--m3-break-block", "auto",
                    "--m3-break-block-state-id", "auto",
                    "--m3-break-allow-abrupt-disconnect",
                ),
                cwd=REPOSITORY,
                env=fault_environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                check=True,
                timeout=120,
            )
        fault_status = fault_process.wait(timeout=300)
        if not terminate_profile_runtime_group(fault_process):
            raise TimeoutError(f"fault runtime process group PGID={fault_process.pid} did not stop after SIGKILL")
        child_processes.remove(fault_process)
        fault_output = fault_runtime_log.read_text(encoding="utf-8", errors="replace")
        fault_client_output = fault_client_log.read_text(encoding="utf-8", errors="replace")
        runtime_failures = [
            line for line in fault_output.splitlines()
            if line.startswith("PHASE4_SMOKE_FAILED ")
        ]
        expected_failure = None
        if not post_ack_replay_fault:
            expected_failure = re.search(
                r"M3 Java tick acknowledgement failed: sequence=(\d+), tick_after=(\d+), "
                r"coordinator_failure=Some\(InvalidWorldSnapshot\); .*"
                r"acknowledged_ticks=Some\((\d+)\), stop_error=None, observation_error=None$",
                runtime_failures[0] if len(runtime_failures) == 1 else "",
            )
            if (
                fault_status != 1
                or expected_failure is None
                or expected_failure.group(1) != expected_failure.group(2)
                or int(expected_failure.group(3)) + 1 != int(expected_failure.group(1))
            ):
                raise RuntimeError(
                    "off-thread callback fault did not fail closed at the exact uncommitted inventory-receipt boundary:\n"
                    f"exit={fault_status} failures={runtime_failures!r}\n{fault_output[-16000:]}"
                )
        fault_snapshots = [
            line for line in fault_output.splitlines()
            if line.startswith(SERVER_PROPERTIES_SNAPSHOT_APPLIED)
        ]
        fault_listeners = [
            line for line in fault_output.splitlines()
            if line.startswith(JAVA_LISTENER_VERIFIED)
        ]
        if len(fault_snapshots) != 1 or f"sha256={fault_properties_hash}" not in fault_snapshots[0]:
            raise RuntimeError("fault server did not apply its exact pre-bind server.properties snapshot")
        verify_m3_java_listener(
            fault_output,
            properties_sha256=fault_properties_hash,
            java_port=java_port,
            online_mode=False,
        )
        fault_rejection = [
            line for line in fault_output.splitlines()
            if "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_OFF_THREAD_REJECTED " in line
        ]
        quarantine = [
            line for line in fault_output.splitlines()
            if line.startswith("RS_FABRIC_M3_WORLD_TIME_PERSISTENCE_QUARANTINED ")
        ]
        if len(fault_rejection) != 1 or (
            "server_thread=false callback_world_player_inventory_read=false persistence=quarantined"
            not in fault_rejection[0]
        ):
            raise RuntimeError(
                "off-thread callback read callback world/player/inventory state or failed to quarantine persistence:\n"
                f"{fault_output[-16000:]}"
            )
        if len(quarantine) != 1 or "reason=player-inventory-callback-off-thread" not in quarantine[0]:
            raise RuntimeError(f"off-thread callback did not quarantine persistence for its exact reason:\n{fault_output[-16000:]}")
        initial_callback_receipts = [
            line for line in fault_output.splitlines()
            if line.startswith(INVENTORY_CALLBACK_COMMITTED)
        ]
        if len(initial_callback_receipts) != 1 or (
            "server_thread=true exact_player=true exact_world=true" not in initial_callback_receipts[0]
        ):
            raise RuntimeError(
                "fault profile did not create exactly one valid server-thread Java inventory callback receipt"
            )
        receipt_precedes_fault = [
            line for line in fault_output.splitlines()
            if "RS_FABRIC_M3_INVENTORY_CALLBACK_VALID_RECEIPT_PRECEDES_OFF_THREAD_FAULT " in line
        ]
        if len(receipt_precedes_fault) != 1 or (
            "server_thread_callback_returned=true" not in receipt_precedes_fault[0]
        ):
            raise RuntimeError("fault Mod did not complete the valid server-thread callback before the worker fault")
        failure_latches = [
            line for line in fault_output.splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_FAILURE_LATCH_CONSUMED ")
        ]
        failure_latch_sequence = re.search(r"sequence=(\d+)", failure_latches[0]) if len(failure_latches) == 1 else None
        if post_ack_replay_fault:
            post_ack_injections = [
                line for line in fault_output.splitlines()
                if line.startswith("RS_FABRIC_M3_POST_ACK_REPLAY_START_FAULT_INJECTED ")
            ]
            queued_saves = [
                line for line in fault_output.splitlines()
                if line.startswith("RS_FABRIC_M3_POST_ACK_REPLAY_FAULT_SAVE_QUEUED ")
            ]
            sequence_bound = [
                line for line in fault_output.splitlines()
                if line.startswith("RS_FABRIC_M3_WORLD_TIME_QUARANTINE_SEQUENCE_BOUND ")
            ]
            snapshot_accepted = [line for line in fault_output.splitlines() if line.startswith(PLAYER_ACTION_WORLD_SNAPSHOT)]
            transaction_committed = [
                line for line in fault_output.splitlines()
                if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
            ]
            deferred_marker = [
                line for line in fault_output.splitlines()
                if line.startswith("RS_FABRIC_M3_SERVER_SAVE_DEFERRED ")
            ]
            injection_sequence = re.search(r"sequence=(\d+) fence_pending_after_ack=0 ", post_ack_injections[0]) if len(post_ack_injections) == 1 else None
            queued_sequence = re.search(r"sequence=(\d+) ", queued_saves[0]) if len(queued_saves) == 1 else None
            deferred_sequence = re.search(r"sequence=(\d+) ", deferred_marker[0]) if len(deferred_marker) == 1 else None
            snapshot_sequence = re.search(r"sequence=(\d+) ", snapshot_accepted[0]) if len(snapshot_accepted) == 1 else None
            bound_sequence = re.search(r"sequence=(\d+) ", sequence_bound[0]) if len(sequence_bound) == 1 else None
            failure_latch_sequence = re.search(r"sequence=(\d+)", failure_latches[0]) if len(failure_latches) == 1 else None
            initial_quarantine_sequence = re.search(r"sequence=(\d+) ", quarantine[0]) if len(quarantine) == 1 else None
            expected_shutdown_failure = re.search(
                r"M3 Rust player sessions ended outside the accepted boundary: ready=true "
                r"stop_requested=false active_session=true completed_sessions=0 required_sessions=1 .*"
                r"accepted_action_receipts=1 required_action_receipts=Some\(1\) tick_failure=None; "
                r"M3 server shutdown=already-stopped, acknowledged_ticks=Some\((\d+)\), "
                r"stop_error=None, observation_error=None$",
                runtime_failures[0] if len(runtime_failures) == 1 else "",
            )
            if (
                fault_status != 1
                or expected_shutdown_failure is None
                or len(post_ack_injections) != 1
                or injection_sequence is None
                or "worker_joined=true fault_latched=true quarantined=true" not in post_ack_injections[0]
                or len(queued_saves) != 1
                or queued_sequence is None
                or len(deferred_marker) != 1
                or deferred_sequence is None
                or "flush=false reason=rust-tick-unacknowledged" not in deferred_marker[0]
                or len(snapshot_accepted) != 1
                or snapshot_sequence is None
                or len(transaction_committed) != 1
                or len(sequence_bound) != 1
                or bound_sequence is None
                or failure_latch_sequence is None
                or initial_quarantine_sequence is None
                or initial_quarantine_sequence.group(1) != "0"
                or not (
                    injection_sequence.group(1)
                    == queued_sequence.group(1)
                    == deferred_sequence.group(1)
                    == snapshot_sequence.group(1)
                    == bound_sequence.group(1)
                    == failure_latch_sequence.group(1)
                    == expected_shutdown_failure.group(1)
                )
                or "prior_callback_receipt=false prior_callback_mutations=1 rust_snapshot_submitted=true "
                    "receipt_invalidated=true persistence=quarantined" not in failure_latches[0]
                or "RS_FABRIC_M3_TICK_STOPPED reason=post-commit-save-fence-rejected "
                    f"sequence={injection_sequence.group(1)}" not in fault_output
                or "RS_FABRIC_M3_DEFERRED_WORLD_SAVE_RETRY " in fault_output
            ):
                raise RuntimeError(
                    "post-ACK inventory failure did not reject the exact deferred replay after Rust accepted the snapshot:\n"
                    f"exit={fault_status}\n{fault_output[-18000:]}"
                )
            expected_fault_sequence = int(injection_sequence.group(1))
            acknowledged_ticks_before_failure = int(expected_shutdown_failure.group(1))
        else:
            if len(failure_latches) != 1 or (
                "prior_callback_receipt=true prior_callback_mutations=1 rust_snapshot_submitted=false "
                "receipt_invalidated=true persistence=quarantined" not in failure_latches[0]
            ) or failure_latch_sequence is None or expected_failure is None or failure_latch_sequence.group(1) != expected_failure.group(1):
                raise RuntimeError(
                    "server thread did not invalidate the existing callback receipt before Rust snapshot admission:\n"
                    f"{fault_output[-16000:]}"
                )
            expected_fault_sequence = int(expected_failure.group(1))
        if post_ack_replay_fault:
            if "RS_FABRIC_M3_INVENTORY_CALLBACK_OFF_THREAD_FAULT_DEFERRED stage=after-fence-ack-before-replay-start" not in fault_output:
                raise RuntimeError("the Fabric callback Mod did not defer the duplicate to the post-ACK boundary")
        elif "RS_FABRIC_M3_INVENTORY_CALLBACK_OFF_THREAD_FAULT_INJECTED " \
                "prior_server_thread_callback=true joined=true callback_returned=true" not in fault_output:
            raise RuntimeError(f"fault-injection Mod did not finish its bounded worker callback:\n{fault_output[-16000:]}")
        callback_summaries = [
            line for line in fault_output.splitlines()
            if "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY " in line
        ]
        if len(callback_summaries) != 1 or "count=0 receipt_pending=false" not in callback_summaries[0]:
            raise RuntimeError("failed callback receipt remained active when the server stopped")
        fault_lines = fault_output.splitlines()
        if post_ack_replay_fault:
            ordered_fault_markers = (
                initial_callback_receipts[0],
                receipt_precedes_fault[0],
                deferred_marker[0],
                queued_saves[0],
                transaction_committed[0],
                snapshot_accepted[0],
                fault_rejection[0],
                post_ack_injections[0],
                failure_latches[0],
            )
        else:
            ordered_fault_markers = (
                initial_callback_receipts[0],
                receipt_precedes_fault[0],
                fault_rejection[0],
                next(line for line in fault_lines if "RS_FABRIC_M3_INVENTORY_CALLBACK_OFF_THREAD_FAULT_INJECTED " in line),
                failure_latches[0],
            )
        if any(
            fault_lines.index(previous) >= fault_lines.index(current)
            for previous, current in zip(ordered_fault_markers, ordered_fault_markers[1:])
        ):
            raise RuntimeError("fault evidence does not prove the callback, Rust admission, and failure ordering")
        if not post_ack_replay_fault and (PLAYER_ACTION_WORLD_SNAPSHOT in fault_output or "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED " in fault_output):
            raise RuntimeError("Rust accepted a world/action receipt after the off-thread inventory callback failed")
        if post_ack_replay_fault and "RS_FABRIC_M3_POST_ACK_REPLAY_COMPLETED" in fault_output:
            raise RuntimeError("the deferred world-save callback ran after the post-ACK fault")
        if "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT " not in fault_client_output or "LOGIN_AND_CHUNKS_OK" not in fault_client_output:
            raise RuntimeError(f"Protocol 763 client did not observe the bounded failure disconnect after the real break:\n{fault_client_output[-10000:]}")
        fault_world_id, fault_level = installed_world_identity(fault_output, "off-thread fault")
        if fault_world_id != baseline["identity"]["worldId"] or fault_level != level:
            raise RuntimeError("off-thread fault ran against a different world than the saved baseline")
        if not baseline_file.is_file() or baseline_file.stat().st_size != baseline_playerdata["bytes"] or sha256(baseline_file) != baseline_playerdata["sha256"]:
            raise RuntimeError("off-thread failure changed the persisted playerdata before a recovery restart")
        player_data_sha256_after_fault = sha256(baseline_file)

        action_target = [
            line for line in fault_output.splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_INTERACTION_TARGET position=")
        ]
        target = re.search(r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} block=minecraft:glass state_id=(\d+)", action_target[0]) if len(action_target) == 1 else None
        if target is None:
            raise RuntimeError(f"fault action did not record one exact glass target for restart verification:\n{fault_output[-12000:]}")
        fault_action_position = tuple(map(int, target.groups()[:3]))
        if fault_action_position != baseline_position or int(target.group(4)) != baseline_glass_state_id:
            raise RuntimeError("fault injection did not act on the exact Glass saved by the clean baseline")
        action_position = baseline_position
        glass_state_id = baseline_glass_state_id

        reload_port = reserve_port()
        while reload_port in (java_port, baseline_port, fault_port):
            reload_port = reserve_port()
        reload_runtime_log = evidence / "same-world-reload-runtime.log"
        reload_client_log = evidence / "same-world-reload-client.log"
        reload_properties_hash = sha256(fixture / "server.properties")
        reload_process, reload_environment = start_profile_runtime(
            runtime,
            fixture,
            environment,
            reload_runtime_log,
            reload_port,
            [
                "--m3-player-action-smoke-reload-glass",
                ",".join(map(str, action_position)),
            ],
            child_processes,
        )
        reload_startup = read_recent(reload_runtime_log)
        reload_mod_ids = inventory_probe_ids(reload_startup, expected_off_thread_fault=False)
        if reload_mod_ids["packetId"] != baseline["identity"]["inventoryPacketId"]:
            raise RuntimeError("same-world restart changed the Protocol 763 inventory packet registry")
        with reload_client_log.open("wb") as log:
            subprocess.run(
                make_protocol_client_command(
                    reload_port,
                    "--expect-empty-inventory-packet-id", str(reload_mod_ids["packetId"]),
                    "--expect-block-update", "auto",
                    "--hold-open-seconds", "2",
                ),
                cwd=REPOSITORY,
                env=reload_environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                check=True,
                timeout=120,
            )
        reload_status = reload_process.wait(timeout=300)
        if not terminate_profile_runtime_group(reload_process):
            raise TimeoutError(f"recovery runtime process group PGID={reload_process.pid} did not stop after SIGKILL")
        child_processes.remove(reload_process)
        reload_output = reload_runtime_log.read_text(encoding="utf-8", errors="replace")
        reload_client_output = reload_client_log.read_text(encoding="utf-8", errors="replace")
        if reload_status != 0:
            raise RuntimeError(f"same-world recovery runtime exited with {reload_status}:\n{reload_output[-16000:]}")
        reload_identity = verify_clean_m3_session(
            reload_output,
            reload_client_output,
            label="same-world recovery",
            properties_sha256=reload_properties_hash,
            java_port=java_port,
        )
        if reload_identity["worldId"] != baseline["identity"]["worldId"] or (
            reload_identity["level"] != level or reload_identity["playerUuid"] != baseline_uuid
        ):
            raise RuntimeError("same-world recovery did not retain the exact saved world and offline player")
        glass_readbacks = [
            line for line in reload_output.splitlines()
            if line.startswith(PLAYER_ACTION_PERSISTENCE_RELOADED)
        ]
        glass_readback = re.search(
            r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
            r"block=minecraft:glass state_id=(\d+) loaded=true write=false view_match=true "
            r"exact_player=true player_uuid=([^ ]+)",
            glass_readbacks[0] if len(glass_readbacks) == 1 else "",
        )
        if glass_readback is None or (
            tuple(map(int, glass_readback.groups()[:3])) != action_position
            or int(glass_readback.group(4)) != glass_state_id
            or glass_readback.group(5) != baseline_uuid
        ):
            raise RuntimeError(f"same-world restart did not read back the exact pre-fault saved Glass for the same player:\n{reload_output[-16000:]}")
        client_block_updates = [
            line for line in reload_client_output.splitlines()
            if line.startswith("BLOCK_UPDATE_RECEIVED ") and f"position={action_position}" in line
        ]
        if len(client_block_updates) != 1 or f"state_id={glass_state_id}" not in client_block_updates[0]:
            raise RuntimeError("same-world Protocol 763 client did not observe the persisted Glass state")
        reload_observer = capture_observer_report(reload_output, evidence, "same-world-reload")

        fault_evidence = {
            "runtimeExitCode": fault_status,
            "expectedFailureBoundary": "post-ack-before-deferred-replay-start" if post_ack_replay_fault else "InvalidWorldSnapshot",
            "failureSequence": expected_fault_sequence,
            "propertiesSha256": fault_properties_hash,
            "worldId": fault_world_id,
            "playerUuid": baseline_uuid,
            "position": list(action_position),
            "glassStateId": glass_state_id,
            "baselineClientSawGlass": True,
            "workerJoined": True,
            "callbackRejectedBeforeWorldPlayerInventoryRead": True,
            "persistenceQuarantined": True,
            "initialJavaCallbackReceiptCreated": True,
            "javaCallbackReceiptInvalidated": not post_ack_replay_fault,
            "javaCallbackReceiptInvalidationRan": True,
            "javaCallbackReceiptPendingAtFault": not post_ack_replay_fault,
            "rustSnapshotAcceptedBeforeFault": post_ack_replay_fault,
            "deferredServerSaveQueued": post_ack_replay_fault,
            "deferredServerSaveReplayBlocked": post_ack_replay_fault,
            "protocolClientObservedDisconnect": "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT " in fault_client_output,
            "playerDataUnchanged": True,
            "playerDataSha256AfterFault": player_data_sha256_after_fault,
            "runtimeLog": {"path": fault_runtime_log.name, "bytes": fault_runtime_log.stat().st_size, "sha256": sha256(fault_runtime_log)},
            "clientLog": {"path": fault_client_log.name, "bytes": fault_client_log.stat().st_size, "sha256": sha256(fault_client_log)},
        }
        if expected_failure is not None:
            fault_evidence["acknowledgedTicksBeforeFailure"] = int(expected_failure.group(3))
        if post_ack_replay_fault:
            fault_evidence["acknowledgedTicksBeforeFailure"] = acknowledged_ticks_before_failure

        fault_field = "postAckReplayFault" if post_ack_replay_fault else "offThreadFault"
        if not post_ack_replay_fault:
            fault_evidence.update({
                "javaCallbackReceiptInvalidatedBeforeRustSnapshot": True,
                "invalidatedPriorCallbackReceiptCount": 1,
                "rustActionReceiptAccepted": False,
                "protocolClientSawCrashDisconnect": True,
            })
        report = {
            "schemaVersion": 1,
            "profile": (
                "post-ack-deferred-replay-inventory-callback-fail-closed"
                if post_ack_replay_fault
                else "duplicate-off-thread-inventory-callback-fail-closed"
            ),
            "fixtureWorld": level,
            "propertiesSha256": properties_hash,
            "baseline": {
                "identity": baseline["identity"],
                "runtimeExitCode": baseline["runtimeExitCode"],
                "propertiesSha256": baseline["propertiesSha256"],
                "playerData": baseline_playerdata,
                "runtimeLog": baseline["runtimeLog"],
                "clientLog": baseline["clientLog"],
                "observer": baseline["observer"],
            },
            fault_field: fault_evidence,
            "sameWorldRecovery": {
                "identity": reload_identity,
                "runtimeExitCode": reload_status,
                "propertiesSha256": reload_properties_hash,
                "readBackBlock": "minecraft:glass",
                "readBackPosition": list(action_position),
                "readBackGlassStateId": glass_state_id,
                "samePlayerUuid": True,
                "clientObservedPersistedGlass": True,
                "clientObservedEmptyInventory": True,
                "runtimeLog": {"path": reload_runtime_log.name, "bytes": reload_runtime_log.stat().st_size, "sha256": sha256(reload_runtime_log)},
                "clientLog": {"path": reload_client_log.name, "bytes": reload_client_log.stat().st_size, "sha256": sha256(reload_client_log)},
                "observer": reload_observer,
            },
            "buildLogs": None if not gradle_log.exists() else {
                "gradle": {"path": gradle_log.name, "bytes": gradle_log.stat().st_size, "sha256": sha256(gradle_log)},
                "cargo": {"path": cargo_log.name, "bytes": cargo_log.stat().st_size, "sha256": sha256(cargo_log)},
            },
            "scope": (
                "one opt-in Fabric player inventory callback creates a valid receipt, Rust accepts the matching world snapshot and tick ACK, and a duplicate callback on a bounded worker thread fails after whole-server fence acknowledgement but before deferred replay start; the test queues a real non-flush MinecraftServer.save, requires replay quarantine to retain the exact tick sequence, compares unchanged playerdata, and restarts the same world/player to read the pre-fault Glass and empty inventory; this is one fault boundary, not arbitrary Mod compatibility or M3 Exit"
                if post_ack_replay_fault
                else "one opt-in Fabric player inventory callback first creates a valid Java receipt on the server thread, then repeats the same callback on a bounded worker thread; the worker checks server-thread identity but does not read callback world, player, or inventory state; Java latches the failure, invalidates the prior receipt before Rust snapshot admission, quarantines persistence, closes the session, and a same-world restart proves playerdata hash stability plus the pre-fault Glass and empty inventory; this does not claim arbitrary Mod compatibility or M3 Exit"
            ),
        }
        report_path = evidence / "result.json"
        report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        result_marker = (
            "M3_INVENTORY_CALLBACK_POST_ACK_REPLAY_FAULT_OK"
            if post_ack_replay_fault
            else "M3_INVENTORY_CALLBACK_OFF_THREAD_FAULT_OK"
        )
        print(f"{result_marker} report={report_path} sha256={sha256(report_path)}")
    finally:
        cleanup_failures = []
        cleanup_errors = []
        for process in child_processes:
            try:
                if not terminate_profile_runtime_group(process):
                    cleanup_failures.append(process.pid)
            except Exception as error:
                cleanup_errors.append((process.pid, error))
        if cleanup_failures or cleanup_errors:
            pids = sorted(set(cleanup_failures + [pid for pid, _ in cleanup_errors]))
            detail = f"runtime process-group cleanup did not complete for leader PIDs={pids}; fixture retained at {fixture}"
            if cleanup_errors:
                raise TimeoutError(f"M3 runtime cleanup failed: {detail}") from cleanup_errors[0][1]
            raise TimeoutError(f"M3 runtime cleanup failed: {detail}")
        if not keep_fixture and fixture.is_dir():
            remove_owned_fixture(fixture)


def verify_m3_prepare_java_world_domain_ownership(output, *, label):
    """Verify the setup-only Glass profile kept every world domain under Java."""
    ready_rows = _marker_lines(output, "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY ")
    ready = re.fullmatch(
        r"RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY world_id=([^ ]+) level=([^ ]+) "
        r"marker_prepared=false marker_registered=false owner=java",
        ready_rows[0] if len(ready_rows) == 1 else "",
    )
    tick_rows = _marker_lines(output, "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session ")
    tick = re.fullmatch(
        r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
        r"rust_grants=(\d+) java_acks=(\d+) failure=None(?: .*)?",
        tick_rows[0] if len(tick_rows) == 1 else "",
    )
    if ready is None or tick is None or tick.group(1) != tick.group(2):
        raise RuntimeError(f"{label} setup profile lacks exact Java world ownership or matching tick receipts")
    owner_rows = _marker_lines(output, "RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY ")
    owner = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY owner_map_ticks=(\d+) "
        r"rust_owned_domain_mask=0 java_owned_domain_mask=2047",
        owner_rows[0] if len(owner_rows) == 1 else "",
    )
    ticks = int(tick.group(1))
    if (
        ticks <= 0
        or owner is None
        or int(owner.group(1)) != ticks
        or "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY " in output
        or "RS_FABRIC_M3_WORLD_OWNER_FINAL " in output
    ):
        raise RuntimeError(f"{label} setup profile did not keep all 11 world domains Java-owned")
    return {
        "worldAuthority": "java",
        "worldTimeAuthority": "java-setup-profile",
        "ticks": ticks,
        "rustDomainMask": 0,
        "javaDomainMask": 2047,
    }


def verify_m3_fail_closed_java_world_authority(
    output,
    *,
    label,
    require_action_start=True,
    expected_sessions=1,
    expected_action_intents=None,
):
    """Verify the abrupt action-failure run retained the exact Java-only owner map."""
    if expected_action_intents is None:
        expected_action_intents = 1 if require_action_start else 0
    ready_rows = _marker_lines(output, "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY ")
    ready = re.fullmatch(
        r"RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY world_id=([^ ]+) level=([^ ]+) "
        r"marker_prepared=false marker_registered=false owner=java",
        ready_rows[0] if len(ready_rows) == 1 else "",
    )
    expected_dimensions = (
        "minecraft:overworld",
        "minecraft:the_end",
        "minecraft:the_nether",
    )
    assignments = _marker_lines(output, "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT ")
    parsed_assignments = []
    for row in assignments:
        match = re.fullmatch(
            r"RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=(\d+) dimension=([^ ]+) "
            r"rust_mask=0 java_mask=2047",
            row,
        )
        if match is None:
            raise RuntimeError(f"{label} emitted a malformed or non-Java world-domain owner assignment")
        parsed_assignments.append((int(match.group(1)), match.group(2)))
    admitted_rows = _marker_lines(output, "RS_FABRIC_M3_WORLD_OWNER_MAP_ADMITTED ")
    admitted = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_OWNER_MAP_ADMITTED sequence=(\d+) dimensions=3 ids=([^ ]+) "
        r"rust_mask=0 java_mask=2047",
        admitted_rows[0] if len(admitted_rows) == 1 else "",
    )
    summary_rows = _marker_lines(output, "RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY ")
    summary = re.fullmatch(
        r"RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY owner_map_ticks=(\d+) "
        r"rust_owned_domain_mask=0 java_owned_domain_mask=2047",
        summary_rows[0] if len(summary_rows) == 1 else "",
    )
    if (
        ready is None
        or len(parsed_assignments) != len(expected_dimensions)
        or set(dimension for _, dimension in parsed_assignments) != set(expected_dimensions)
        or len({sequence for sequence, _ in parsed_assignments}) != 1
        or admitted is None
        or int(admitted.group(1)) != parsed_assignments[0][0]
        or tuple(dimension for _, dimension in parsed_assignments) != tuple(admitted.group(2).split("|"))
        or len(admitted.group(2).split("|")) != len(expected_dimensions)
        or set(admitted.group(2).split("|")) != set(expected_dimensions)
        or summary is None
        or int(summary.group(1)) <= 0
        or "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY " in output
        or "RS_FABRIC_M3_WORLD_OWNER_FINAL " in output
    ):
        raise RuntimeError(
            f"{label} did not retain one admitted Java-only owner map across Overworld, End, and Nether"
        )
    opened_rows = _marker_lines(output, RUST_PLAYER_OPENED)
    action_intent_rows = _marker_lines(output, "RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
    if len(opened_rows) != expected_sessions:
        raise RuntimeError(
            f"{label} must contain exactly {expected_sessions} opened player sessions"
        )
    if len(action_intent_rows) != expected_action_intents:
        if not require_action_start and action_intent_rows:
            raise RuntimeError(f"{label} reload must not contain a player action START")
        raise RuntimeError(
            f"{label} must contain exactly {expected_action_intents} exact Rust action START intents"
        )
    ready_offset = output.index(ready_rows[0])
    assignment_offsets = [output.index(row) for row in assignments]
    admitted_offset = output.index(admitted_rows[0])
    opened_offsets = [output.index(row) for row in opened_rows]
    owner_precedes_session = (
        ready_offset
        < min(assignment_offsets)
        < max(assignment_offsets)
        < admitted_offset
        < min(opened_offsets)
    )
    action_follows_session = all(
        max(opened_offsets) < output.index(row) for row in action_intent_rows
    )
    if not (owner_precedes_session and action_follows_session):
        raise RuntimeError(
            f"{label} Java-only owner assignments and admission must precede player session and action START"
        )
    return {
        "worldId": ready.group(1),
        "worldName": ready.group(2),
        "ownership": {
            "worldAuthority": "java",
            "worldTimeAuthority": "java",
            "ticks": int(summary.group(1)),
            "rustDomainMask": 0,
            "javaDomainMask": 2047,
            "verifiedAt": "exact-three-dimension-owner-map-before-runtime-shutdown",
        },
    }


def verify_offline_durable_stone_placement(
    runtime_output, *, world_id, player_uuid, support, target, registry
):
    """Require every Rust, Java, Vanilla, and playerdata receipt to identify one placement."""
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"

    def one(marker, label):
        rows = _marker_lines(runtime_output, marker)
        if len(rows) != 1:
            raise RuntimeError(f"{label} requires exactly one {marker.strip()} row; received {len(rows)}")
        return rows[0]

    capability = one(PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY, "placement durability capability")
    if capability != f"{PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}java_policy_enabled=true recovery_only=false":
        raise RuntimeError("single Stone placement did not enable the exact Rust-authorized durable commit policy")

    baseline = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_VERIFIED "
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + rf"block=minecraft:glass state_id=(\d+) loaded=true write=false view_match=true "
        + rf"exact_player=true player_uuid=({uuid_pattern})",
        one("RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_VERIFIED ", "read-back Glass support baseline"),
    )
    mutation_baseline = re.fullmatch(
        r"RS_FABRIC_M3_MUTATION_BASELINE_VERIFIED dimension=minecraft:overworld "
        + r"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:air state_id=0 "
        + r"chunk_worker_joined=true region_file_force=true region_directory_force=true exact_chunk_entry=true",
        one("RS_FABRIC_M3_MUTATION_BASELINE_VERIFIED ", "forced saved Air target baseline"),
    )
    fixture = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_PLACEMENT_FIXTURE_PREPARED uuid=({uuid_pattern}) "
        + r"support=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"target=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"item_id=(\d+) inventory_packet_id=(\d+) slot_update_packet_id=(\d+) stone_state_id=(\d+) "
        + r"selected_slot=0 stone_count=1 all_other_slots_empty=true offhand_empty=true exact_player=true",
        one("RS_FABRIC_M3_PLAYER_PLACEMENT_FIXTURE_PREPARED ", "exact player placement seed"),
    )
    if baseline is None or mutation_baseline is None or fixture is None:
        raise RuntimeError("single Stone placement fixture has a malformed forced baseline or player seed")

    expected_world = str(world_id).lower()
    expected_player = str(player_uuid).lower()
    expected_support = tuple(support)
    expected_target = tuple(target)
    if (
        tuple(map(int, baseline.groups()[:3])) != expected_support
        or int(baseline.group(4)) <= 0
        or baseline.group(5).lower() != expected_player
        or tuple(map(int, mutation_baseline.groups())) != expected_target
        or fixture.group(1).lower() != expected_player
        or tuple(map(int, fixture.groups()[1:4])) != expected_support
        or tuple(map(int, fixture.groups()[4:7])) != expected_target
        or tuple(map(int, fixture.groups()[7:11]))
        != (
            registry["stoneItemId"],
            registry["inventoryPacketId"],
            registry["slotUpdatePacketId"],
            registry["stoneStateId"],
        )
    ):
        raise RuntimeError("forced support, player UUID, exact placement target, or live registry IDs diverged")

    player_intent = _player_action_intent_match(
        one("RS_FABRIC_M3_PLAYER_ACTION_INTENT ", "Rust placement intent"),
        phase="place",
    )
    authorized = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_BLOCK_PLACEMENT_AUTHORIZED world_id=({uuid_pattern}) "
        + rf"epoch=({uuid_pattern}) operation_sequence=(\d+) idempotency_key=({uuid_pattern}) "
        + rf"generation=(\d+) uuid=({uuid_pattern}) packet_sequence=(\d+) "
        + r"support=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"target=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + r"before=minecraft:air after=minecraft:stone stone_count=1 vanilla_writer=true wal_forced=true",
        one("RS_FABRIC_M3_PLAYER_BLOCK_PLACEMENT_AUTHORIZED ", "Vanilla placement authorization"),
    )
    intent = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABLE_INTENT)
        + r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
        + rf"action_idempotency_key=({uuid_pattern}) tick_idempotency_key=({uuid_pattern}) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"before=minecraft:air before_state_id=0 after=minecraft:stone after_state_id=(\d+) "
        + r"revision_authority=rust participant_readback=true file_force=true directory_force=true "
        + r"chunk_save_held_until_ack=true before_vanilla_write=true digest=([0-9a-f]{64})",
        one(PLAYER_ACTION_DURABLE_INTENT, "pre-mutation durable intent"),
    )
    gate = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABILITY_GATE_ARMED)
        + r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
        + r"position=(-?\d+),(-?\d+),(-?\d+)",
        one(PLAYER_ACTION_DURABILITY_GATE_ARMED, "durable packet gate"),
    )
    commit = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id=({uuid_pattern}) "
        + rf"epoch=({uuid_pattern}) operation_sequence=(\d+) idempotency_key=({uuid_pattern}) "
        + rf"generation=(\d+) uuid=({uuid_pattern}) dimension=minecraft:overworld "
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + rf"expected=minecraft:air result=minecraft:stone state_id={registry['stoneStateId']} "
        + r"vanilla_handler=true server_thread=true durable=false",
        one("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ", "Java placement commit"),
    )
    world_change = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE generation=(\d+) uuid=({uuid_pattern}) "
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + rf"from=minecraft:air from_state_id=0 to=minecraft:stone to_state_id={registry['stoneStateId']} "
        + r"same_world=true players=1",
        one(PLAYER_ACTION_WORLD_CHANGE, "exact Java world projection"),
    )
    snapshot = re.fullmatch(
        re.escape(PLAYER_ACTION_WORLD_SNAPSHOT)
        + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) idempotency_key=({uuid_pattern}) "
        + r"sequence=(\d+) generation=(\d+) player_uuid=([^ ]+) dimension=minecraft:overworld "
        + r"position=(-?\d+),(-?\d+),(-?\d+) "
        + rf"block=minecraft:stone state_id={registry['stoneStateId']} "
        + rf"action_receipt=v2:(\d+):({uuid_pattern}):(\d+):(\d+):minecraft:air:0 "
        + r"inventory_callback_receipt=v2:minecraft:vanilla_block_placement:player_inventory:0:"
        + r"minecraft:stone:1:minecraft:air:0",
        one(PLAYER_ACTION_WORLD_SNAPSHOT, "Rust world and inventory receipt"),
    )
    staged = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        + r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
        + rf"action_idempotency_key=({uuid_pattern}) tick_idempotency_key=({uuid_pattern}) "
        + rf"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + rf"before=minecraft:air before_state_id=0 after=minecraft:stone after_state_id={registry['stoneStateId']} "
        + r"rust_accepted=true intent_forced_before_mutation=true chunk_save_held_until_ack=true "
        + r"durable=false digest=([0-9a-f]{64})",
        one(PLAYER_ACTION_DURABLE_COMMIT_STAGED, "staged durable commit"),
    )
    accepted = re.fullmatch(
        re.escape(WORLD_COMMIT_DURABLE_ACCEPTED)
        + r"sequence=(\d+) revision=(\d+) durable_revision=(\d+)",
        one(WORLD_COMMIT_DURABLE_ACCEPTED, "Rust durable world acceptance"),
    )
    scope = re.fullmatch(
        re.escape(WORLD_DURABLE_RECEIPT_SCOPE)
        + r"sequence=(\d+) revision=(\d+) receipt_scope=exact_participant_artifacts "
        + r"completion_scope=dimension_storage_io_barrier whole_world_flush_required=false global_flush=false "
        + r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        + r"participant_and_region_forced=true playerdata_forced_if_transition=true persisted_state_readback=true",
        one(WORLD_DURABLE_RECEIPT_SCOPE, "scoped durability receipt"),
    )
    durable_receipt = re.fullmatch(
        re.escape(WORLD_DURABLE_RECEIPT)
        + rf"world_id=({uuid_pattern}) sequence=(\d+) revision=(\d+) "
        + rf"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + rf"after=minecraft:stone after_state_id={registry['stoneStateId']} global_flush=false "
        + r"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        + r"participant_readback=true participant_wal_cleared=true participant_file_force=true "
        + r"participant_directory_force=true region_file_force=true region_directory_force=true "
        + r"receipt_participant_file_force=true receipt_participant_directory_force=true "
        + r"receipt_region_file_force=true receipt_region_directory_force=true "
        + r"chunk_clean_at_region_save=true digest=([0-9a-f]{64}) durable=true",
        one(WORLD_DURABLE_RECEIPT, "forced and read-back world receipt"),
    )
    java_playerdata = re.fullmatch(
        rf"RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK world_id=({uuid_pattern}) "
        + rf"epoch=({uuid_pattern}) operation_sequence=(\d+) idempotency_key=({uuid_pattern}) "
        + rf"generation=(\d+) uuid=({uuid_pattern}) callback_id=minecraft:vanilla_block_placement "
        + r"slot=0 before=minecraft:stone:1 after=minecraft:air:0 entries=0 "
        + r"playerdata_uuid_match=true normal_save_readback=true file_force=true "
        + r"directory_force=true rust_receipt_accepted=true sequence=(\d+) file_bytes=(\d+) sha256=([0-9a-f]{64})",
        one("RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ", "exact forced Vanilla playerdata transition"),
    )
    rust_playerdata = re.fullmatch(
        rf"RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED sequence=(\d+) operation_sequence=(\d+) "
        + rf"generation=(\d+) player_uuid=({uuid_pattern}) file_bytes=(\d+) sha256=([0-9a-f]{{64}}) "
        + r"file_force=true directory_force=true exact_readback=true",
        one("RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ", "Rust playerdata readback acceptance"),
    )
    release = re.fullmatch(
        re.escape(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        + r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
        + r"position=(-?\d+),(-?\d+),(-?\d+) durable_receipt=true",
        one(PLAYER_ACTION_DURABILITY_GATE_RELEASED, "post-receipt packet gate release"),
    )

    rows = (
        player_intent,
        authorized,
        intent,
        gate,
        commit,
        world_change,
        snapshot,
        staged,
        accepted,
        scope,
        durable_receipt,
        java_playerdata,
        rust_playerdata,
        release,
    )
    if any(row is None for row in rows):
        raise RuntimeError("single Stone placement has a malformed or incomplete participant receipt")

    try:
        action_key = str(uuid.UUID(intent.group(4)))
        player_key = str(uuid.UUID(player_intent.group(4)))
        authorized_key = str(uuid.UUID(authorized.group(4)))
        committed_key = str(uuid.UUID(commit.group(4)))
        snapshot_action_key = str(uuid.UUID(snapshot.group(11)))
        snapshot_tick_key = str(uuid.UUID(snapshot.group(3)))
        intent_tick_key = str(uuid.UUID(intent.group(5)))
    except ValueError as error:
        raise RuntimeError("single Stone placement has a malformed transaction identity UUID") from error

    observed_positions = (
        tuple(map(int, player_intent.groups()[6:9])),
        tuple(map(int, authorized.groups()[10:13])),
        tuple(map(int, intent.groups()[5:8])),
        tuple(map(int, commit.groups()[6:9])),
        tuple(map(int, world_change.groups()[2:5])),
        tuple(map(int, snapshot.groups()[6:9])),
        tuple(map(int, staged.groups()[5:8])),
        tuple(map(int, durable_receipt.groups()[3:6])),
        tuple(map(int, release.groups()[3:6])),
    )
    if any(position != expected_target for position in observed_positions):
        raise RuntimeError("placement intent, Vanilla writer, world receipt, or durability gate changed coordinates")
    if tuple(map(int, authorized.groups()[7:10])) != expected_support:
        raise RuntimeError("Vanilla placement authorization referenced a different Glass support block")

    operation_sequence = int(intent.group(3))
    generation = int(player_intent.group(5))
    placement_packet_sequence = int(player_intent.group(10))
    tick_sequence = int(intent.group(1))
    revision = int(intent.group(2))
    byte_length = int(java_playerdata.group(8))
    if not (
        player_intent.group(1).lower() == authorized.group(1).lower() == expected_world
        and player_intent.group(2).lower() == authorized.group(2).lower() == commit.group(2).lower() == snapshot.group(2).lower()
        and player_intent.group(3) == authorized.group(3) == str(operation_sequence)
        and player_intent.group(4).lower() == authorized_key == action_key == committed_key == snapshot_action_key
        and player_intent.group(5) == authorized.group(5) == commit.group(5) == str(generation)
        and player_intent.group(6).lower() == authorized.group(6).lower() == commit.group(6).lower()
            == snapshot.group(6).lower() == expected_player
        and player_intent.group(10) == authorized.group(7) == snapshot.group(12) == snapshot.group(13)
            == str(placement_packet_sequence)
        and int(snapshot.group(10)) == operation_sequence
        and snapshot_tick_key == intent_tick_key
        and snapshot.group(1).lower() == commit.group(1).lower() == durable_receipt.group(1).lower() == expected_world
        and snapshot.group(2).lower() == commit.group(2).lower()
        and int(snapshot.group(4)) == int(intent.group(1)) == int(gate.group(1)) == int(release.group(1))
        and int(gate.group(2)) == int(release.group(2)) == operation_sequence
        and int(gate.group(3)) == int(release.group(3)) == generation
        and int(commit.group(3)) == int(intent.group(3))
        and int(world_change.group(1)) == generation
        and int(snapshot.group(5)) == generation
        and int(intent.group(9)) == registry["stoneStateId"]
        and int(staged.group(1)) == tick_sequence
        and int(staged.group(2)) == revision
        and int(staged.group(3)) == operation_sequence
        and staged.group(4).lower() == action_key
        and staged.group(5).lower() == intent_tick_key
        and staged.groups()[:8] == intent.groups()[:8]
        and staged.group(9) == intent.group(10)
        and int(accepted.group(1)) == int(scope.group(1)) == int(durable_receipt.group(2)) == tick_sequence
        and int(accepted.group(2)) == int(scope.group(2)) == int(durable_receipt.group(3)) == revision
        and int(accepted.group(3)) == revision
        and durable_receipt.group(7) == intent.group(10) == staged.group(9)
        and java_playerdata.group(1).lower() == expected_world
        and java_playerdata.group(2).lower() == commit.group(2).lower()
        and int(java_playerdata.group(3)) == operation_sequence
        and java_playerdata.group(4).lower() == action_key
        and int(java_playerdata.group(5)) == generation
        and java_playerdata.group(6).lower() == expected_player
        and int(java_playerdata.group(7)) == tick_sequence
        and byte_length > 0
        and java_playerdata.group(9) == rust_playerdata.group(6)
        and int(rust_playerdata.group(1)) == tick_sequence
        and int(rust_playerdata.group(2)) == operation_sequence
        and int(rust_playerdata.group(3)) == generation
        and rust_playerdata.group(4).lower() == expected_player
        and int(rust_playerdata.group(5)) == byte_length
    ):
        raise RuntimeError("placement action, durable world receipt, or playerdata receipt identities do not match")

    event_markers = (
        "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_VERIFIED ",
        "RS_FABRIC_M3_MUTATION_BASELINE_VERIFIED ",
        PLAYER_ACTION_DURABLE_INTENT,
        PLAYER_ACTION_DURABILITY_GATE_ARMED,
        "RS_FABRIC_M3_PLAYER_BLOCK_PLACEMENT_AUTHORIZED ",
        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
        PLAYER_ACTION_WORLD_CHANGE,
        PLAYER_ACTION_WORLD_SNAPSHOT,
        PLAYER_ACTION_DURABLE_COMMIT_STAGED,
        WORLD_COMMIT_DURABLE_ACCEPTED,
        WORLD_DURABLE_RECEIPT_SCOPE,
        WORLD_DURABLE_RECEIPT,
        "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
        "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ",
        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
    )
    offsets = {marker: runtime_output.index(one(marker, "ordered placement event")) for marker in event_markers}
    if not (
        offsets["RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_VERIFIED "]
        < offsets["RS_FABRIC_M3_MUTATION_BASELINE_VERIFIED "]
        < offsets[PLAYER_ACTION_DURABLE_INTENT]
        < offsets[PLAYER_ACTION_DURABILITY_GATE_ARMED]
        < offsets["RS_FABRIC_M3_PLAYER_BLOCK_PLACEMENT_AUTHORIZED "]
        < offsets["RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "]
        < offsets[PLAYER_ACTION_WORLD_CHANGE]
        < min(offsets[PLAYER_ACTION_WORLD_SNAPSHOT], offsets[PLAYER_ACTION_DURABLE_COMMIT_STAGED])
        < max(offsets[PLAYER_ACTION_WORLD_SNAPSHOT], offsets[PLAYER_ACTION_DURABLE_COMMIT_STAGED])
        < offsets[WORLD_COMMIT_DURABLE_ACCEPTED]
        < offsets[WORLD_DURABLE_RECEIPT_SCOPE]
        < offsets[WORLD_DURABLE_RECEIPT]
        and offsets["RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED "]
        < offsets["RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK "]
        < offsets[PLAYER_ACTION_DURABILITY_GATE_RELEASED]
        and offsets[WORLD_DURABLE_RECEIPT] < offsets[PLAYER_ACTION_DURABILITY_GATE_RELEASED]
    ):
        raise RuntimeError("Vanilla packets were not held until both exact Rust world and playerdata receipts")

    summaries = [line for line in runtime_output.splitlines() if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ")]
    accepted_action_rows = [
        line for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED ")
    ]
    if summaries != [
        "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=0 stop_packets=0 "
        "world_change=true action_transaction_committed=true"
    ] or accepted_action_rows != [PLAYER_ACTION_RECEIPTS_ACCEPTED]:
        raise RuntimeError("placement did not finish as exactly one accepted action with no unrelated dig packets")

    return {
        "operationSequence": operation_sequence,
        "sessionGeneration": generation,
        "tickSequence": tick_sequence,
        "worldRevision": revision,
        "actionIdempotencyKey": action_key,
        "tickIdempotencyKey": intent_tick_key,
        "stoneStateId": registry["stoneStateId"],
        "durableWorldReceipt": durable_receipt.group(0),
        "playerdataSha256": java_playerdata.group(9),
        "playerdataBytes": byte_length,
        "packetGateReleasedAfterBothReceipts": True,
    }


def verify_uncommitted_stone_placement_wal_recovery(runtime_output, *, world_id, target, stone_state_id):
    """Require the pending Air-to-Stone transaction to be durably discarded before read-only reload."""
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    position = tuple(target)
    if (
        len(position) != 3
        or any(type(value) is not int for value in position)
        or type(stone_state_id) is not int
        or stone_state_id <= 0
    ):
        raise RuntimeError("Stone placement WAL recovery requires an exact position and live Stone state ID")
    x, y, z = position
    intents = _marker_lines(runtime_output, WORLD_COMMIT_INTENT_RECOVERED)
    resolutions = _marker_lines(runtime_output, WORLD_COMMIT_RECOVERY_RESOLVED)
    if len(intents) != 1 or len(resolutions) != 1:
        raise RuntimeError("Stone placement recovery requires exactly one intent and durable WAL resolution")
    intent = re.fullmatch(
        rf"{re.escape(WORLD_COMMIT_INTENT_RECOVERED)}outcome=discarded revision=(\d+) "
        rf"live_matches=initial-before world_id=({uuid_pattern}) sequence=(\d+) "
        rf"dimension=minecraft:overworld position={x},{y},{z} "
        rf"before=minecraft:air before_state_id=0 after=minecraft:stone after_state_id={stone_state_id} "
        r"digest=([0-9a-f]{64})",
        intents[0],
    )
    resolved = re.fullmatch(
        rf"{re.escape(WORLD_COMMIT_RECOVERY_RESOLVED)}outcome=discarded revision=(\d+) "
        r"block=minecraft:air region_file_force=true region_directory_force=true "
        r"participant_readback=true participant_file_force=true participant_directory_force=true "
        rf"region_file_absent=false digest=([0-9a-f]{{64}}) world_id=({uuid_pattern}) sequence=(\d+) "
        rf"dimension=minecraft:overworld position={x},{y},{z} "
        rf"before=minecraft:air before_state_id=0 after=minecraft:stone after_state_id={stone_state_id}",
        resolutions[0],
    )
    expected_world = str(world_id).lower()
    if (
        intent is None
        or resolved is None
        or int(intent.group(1)) != 1
        or intent.group(2).lower() != expected_world
        or int(resolved.group(1)) != int(intent.group(1))
        or resolved.group(2) != intent.group(4)
        or resolved.group(3).lower() != expected_world
        or int(resolved.group(4)) != int(intent.group(3))
    ):
        raise RuntimeError(
            "Stone placement WAL recovery did not durably discard the exact revision-one Air-to-Stone intent"
        )
    if _marker_lines(runtime_output, "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED "):
        raise RuntimeError("uncommitted Stone placement recovery unexpectedly restored a committed world checkpoint")
    return {
        "outcome": "discarded",
        "revision": int(intent.group(1)),
        "worldId": expected_world,
        "worldSequence": int(intent.group(3)),
        "position": list(position),
        "beforeBlock": "minecraft:air",
        "afterBlock": "minecraft:stone",
        "stoneStateId": stone_state_id,
        "digest": intent.group(4),
        "regionFileForce": True,
        "regionDirectoryForce": True,
        "participantReadback": True,
        "participantFileForce": True,
        "participantDirectoryForce": True,
        "checkpointRestored": False,
    }


def verify_exact_stone_inventory_syncs(inventory_updates, *, packet_id, item_id):
    """Require an exact latest Stone sync and validate every observed full inventory sync."""
    if not isinstance(inventory_updates, list) or not inventory_updates:
        raise RuntimeError("recovery client did not receive a full Stone inventory sync")
    previous_revision = None
    stone_packet_count = 0
    empty_packet_count = 0
    latest_stone_revision = None
    for update in inventory_updates:
        if not isinstance(update, dict):
            raise RuntimeError("recovery client received an invalid Stone inventory sync record")
        revision = update.get("revision")
        if (
            update.get("packetId") != packet_id
            or update.get("windowId") != 0
            or update.get("slotCount") != 46
            or type(revision) is not int
            or revision < 0
            or (previous_revision is not None and revision <= previous_revision)
        ):
            raise RuntimeError(
                "recovery client received a mismatched, non-exact, or out-of-order Stone inventory sync"
            )
        if update.get("allEmpty") is True:
            if (
                update.get("screenSlot") is not None
                or update.get("itemId") is not None
                or update.get("itemCount") != 0
            ):
                raise RuntimeError("recovery client received an invalid empty full inventory sync")
            empty_packet_count += 1
        elif (
            update.get("allEmpty") is not None
            or update.get("screenSlot") != 36
            or update.get("itemId") != item_id
            or update.get("itemCount") != 1
        ):
            raise RuntimeError(
                "recovery client received a mismatched, non-exact, or out-of-order Stone inventory sync"
            )
        else:
            stone_packet_count += 1
            latest_stone_revision = revision
        previous_revision = revision
    if not stone_packet_count:
        raise RuntimeError("recovery client did not receive a full Stone inventory sync")
    if inventory_updates[-1].get("allEmpty") is True:
        raise RuntimeError("recovery client's latest full inventory sync was empty after the Stone sync")
    return {
        "packetCount": len(inventory_updates),
        "stonePacketCount": stone_packet_count,
        "emptyPacketCount": empty_packet_count,
        "latestRevision": previous_revision,
        "latestStoneRevision": latest_stone_revision,
        "screenSlot": 36,
        "itemId": item_id,
        "itemCount": 1,
        "allObservedSyncsExact": True,
    }


def run_offline_stone_placement_profile(
    *, runtime, source, fixture, evidence, environment, frontend_jar, run_id,
    java_port, keep_fixture, runtime_artifacts, gradle_log, cargo_log, source_revision,
    crash_after_playerdata_force_before_region=False,
    save_timing_probe=False,
):
    """Exercise bounded Vanilla Stone placement and same-world recovery headlessly."""
    child_processes = []
    properties_sha256 = None
    server_properties_template = None

    def run_phase(
        name, rust_port, command, client_arguments, *, wait_markers=(), report_path=None,
        prepare_java_domains=False, expected_exit_code=0, expected_process_halt=False,
    ):
        runtime_log = evidence / f"{name}-runtime.log"
        client_log = evidence / f"{name}-client.log"
        phase_environment = installed_m3_phase_environment(
            environment, save_timing_probe=save_timing_probe
        )
        phase_environment.update({
            "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
            "RS_FABRIC_OFFLINE_AUTH": "1",
        })
        process = None
        try:
            properties_path = fixture / "server.properties"
            if (
                properties_sha256 is None
                or server_properties_template is None
                or properties_path.is_symlink()
                or not properties_path.is_file()
            ):
                raise RuntimeError("stone-placement fixture lost its exact regular server.properties baseline")
            properties_path.write_bytes(server_properties_template)
            if sha256(properties_path) != properties_sha256:
                raise RuntimeError("stone-placement fixture failed to restore the exact server.properties baseline")
            with runtime_log.open("wb") as log:
                process = subprocess.Popen(
                    [runtime, command[0], str(fixture), *command[1:]],
                    cwd=fixture,
                    env=phase_environment,
                    stdout=log,
                    stderr=subprocess.STDOUT,
                    start_new_session=True,
                )
            child_processes.append(process)
            wait_for_markers(
                process,
                runtime_log,
                [WORLD_READY, SERVER_PROPERTIES_SNAPSHOT_APPLIED, JAVA_LISTENER_VERIFIED, TRANSPORT_READY, *wait_markers],
                timeout=900,
            )
            startup_output = runtime_log.read_text(encoding="utf-8", errors="replace")
            arguments = list(
                client_arguments(startup_output)
                if callable(client_arguments)
                else client_arguments
            )
            if report_path is not None:
                arguments.extend(("--report", str(report_path)))
            with client_log.open("wb") as log:
                subprocess.run(
                    make_protocol_client_command(rust_port, *arguments),
                    cwd=REPOSITORY,
                    env=phase_environment,
                    stdout=log,
                    stderr=subprocess.STDOUT,
                    check=True,
                    timeout=120,
                )
            status = process.wait(timeout=300)
            if not terminate_profile_runtime_group(process):
                raise TimeoutError(f"{name} runtime process group PGID={process.pid} did not stop after SIGKILL")
            child_processes.remove(process)
            output = runtime_log.read_text(encoding="utf-8", errors="replace")
            client_output = client_log.read_text(encoding="utf-8", errors="replace")
            if status != expected_exit_code:
                raise RuntimeError(
                    f"{name} installed runtime exited with {status}, expected {expected_exit_code}:\n"
                    f"{output[-16000:]}"
                )
            if "LOGIN_AND_CHUNKS_OK" not in client_output:
                raise RuntimeError(f"{name} headless Protocol 763 client did not finish login: {client_output[-10000:]}")
            if expected_process_halt:
                if "M3_CLIENT_PLACEMENT_CRASH_DISCONNECT" not in client_output:
                    raise RuntimeError(
                        f"{name} headless client did not observe the placement crash disconnect: "
                        f"{client_output[-10000:]}"
                    )
                for marker in (
                    SESSION_COMPLETE,
                    PROFILE_COMPLETE,
                    "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED",
                    "All dimensions are saved",
                ):
                    if marker in output:
                        raise RuntimeError(f"{name} intentional halt crossed graceful completion marker {marker}")
                intent_lines = [
                    line for line in output.splitlines()
                    if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
                ]
                intent_match = re.search(r"uuid=([^ ]+)", intent_lines[0]) if len(intent_lines) == 1 else None
                if intent_match is None:
                    raise RuntimeError(f"{name} crash runtime omitted its exact Rust placement player intent")
                player_uuid = intent_match.group(1)
                observer = None
            else:
                if "M3_CLIENT_HOLD_OPEN_COMPLETE" not in client_output:
                    raise RuntimeError(f"{name} headless Protocol 763 client did not finish: {client_output[-10000:]}")
                for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED", "All dimensions are saved"):
                    if marker not in output:
                        raise RuntimeError(f"{name} runtime is missing {marker}:\n{output[-16000:]}")
            ticks = re.search(
                r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
                r"rust_grants=(\d+) java_acks=(\d+) failure=None",
                output,
            )
            if not expected_process_halt and (ticks is None or ticks.group(1) != ticks.group(2)):
                raise RuntimeError(f"{name} runtime ended without matching Rust grants and Java ACKs")
            world_id, level = installed_world_identity(output, name)
            if not expected_process_halt:
                completed = [line for line in output.splitlines() if line.startswith(SESSION_COMPLETE)]
                if len(completed) != 1 or "rust_disconnect=true java_close=true" not in completed[0]:
                    raise RuntimeError(f"{name} runtime did not complete exactly one Rust/Java player session")
                player_match = re.search(r"uuid=([^ ]+)", completed[0])
                if player_match is None:
                    raise RuntimeError(f"{name} session completion omitted its player UUID")
                player_uuid = player_match.group(1)
            if "marker_prepared=false marker_registered=false owner=java" not in output:
                raise RuntimeError(f"{name} runtime did not prove marker-free Java world ownership")
            world_domain = None
            if not expected_process_halt:
                world_domain = (
                    verify_m3_prepare_java_world_domain_ownership(output, label=name)
                    if prepare_java_domains
                    else verify_m3_world_domain_ownership(output, label=name)
                )
            verify_m3_java_listener(
                output,
                properties_sha256=properties_sha256,
                java_port=java_port,
                online_mode=False,
            )
            snapshots = [line for line in output.splitlines() if line.startswith(SERVER_PROPERTIES_SNAPSHOT_APPLIED)]
            if len(snapshots) != 1 or f"sha256={properties_sha256}" not in snapshots[0]:
                raise RuntimeError(f"{name} runtime did not apply the exact isolated server.properties snapshot")
            if not expected_process_halt:
                observer = capture_observer_report(output, evidence, name)
            return {
                "runtimeExitCode": status,
                "worldId": world_id,
                "worldName": level,
                "playerUuid": player_uuid,
                "rustGrants": int(ticks.group(1)) if ticks else None,
                "javaAcknowledgements": int(ticks.group(2)) if ticks else None,
                "worldDomainOwnership": world_domain,
                "runtimeOutput": output,
                "clientOutput": client_output,
                "runtimeLog": {"path": runtime_log.name, "bytes": runtime_log.stat().st_size, "sha256": sha256(runtime_log)},
                "clientLog": {"path": client_log.name, "bytes": client_log.stat().st_size, "sha256": sha256(client_log)},
                "observer": observer,
                "clientReport": (
                    {"path": report_path.name, "bytes": report_path.stat().st_size, "sha256": sha256(report_path)}
                    if report_path is not None else None
                ),
            }
        finally:
            if process is not None and process_group_is_alive(process.pid):
                terminate_profile_runtime_group(process)
                if process in child_processes:
                    child_processes.remove(process)

    try:
        install_fixture(source, fixture, frontend_jar, java_port, run_id)
        properties_path = fixture / "server.properties"
        if properties_path.is_symlink() or not properties_path.is_file():
            raise RuntimeError("stone-placement fixture did not create a regular server.properties baseline")
        server_properties_template = properties_path.read_bytes()
        properties_sha256 = sha256(properties_path)
        level_match = re.search(
            r"^level-name=(.+)$", (fixture / "server.properties").read_text(encoding="ascii"), re.M
        )
        if level_match is None:
            raise RuntimeError("stone-placement fixture omitted its exact world level name")
        level = level_match.group(1)

        ports = set()
        def next_port():
            while True:
                port = reserve_port()
                if port != java_port and port not in ports:
                    ports.add(port)
                    return port

        baseline = run_phase(
            "placement-baseline",
            next_port(),
            ["--m3-player-action-smoke-prepare-glass"],
            ["--expect-block-update", "auto", "--hold-open-seconds", "1"],
            prepare_java_domains=True,
        )
        baseline_prepared = [
            line for line in baseline["runtimeOutput"].splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_PREPARED ")
        ]
        prepared = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_PREPARED "
            r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
            r"block=minecraft:glass state_id=(\d+) loaded=true write=true exact_player=true player_uuid=([^ ]+)",
            baseline_prepared[0] if len(baseline_prepared) == 1 else "",
        )
        if prepared is None or prepared.group(5) != baseline["playerUuid"]:
            raise RuntimeError("baseline did not prepare one exact saved Glass support for the offline identity")
        support = tuple(map(int, prepared.groups()[:3]))
        glass_state = int(prepared.group(4))
        if not any(
            line.startswith(f"BLOCK_UPDATE_RECEIVED position={support} ") and f"state_id={glass_state}" in line
            for line in baseline["clientOutput"].splitlines()
        ):
            raise RuntimeError("baseline headless client did not observe the exact Glass support update")
        player_data_file = fixture / level / "playerdata" / f"{baseline['playerUuid']}.dat"
        if not player_data_file.is_file() or player_data_file.is_symlink() or player_data_file.stat().st_size <= 0:
            raise RuntimeError("baseline did not save a regular exact-player playerdata file")

        placement_registry = {}

        def placement_client_arguments(startup_output):
            rows = [
                line for line in startup_output.splitlines()
                if line.startswith("RS_FABRIC_M3_PLAYER_PLACEMENT_REGISTRY ")
            ]
            match = re.fullmatch(
                r"RS_FABRIC_M3_PLAYER_PLACEMENT_REGISTRY item_id=(\d+) inventory_packet_id=(\d+) "
                r"slot_update_packet_id=(\d+) stone_state_id=(\d+) protocol=763",
                rows[0] if len(rows) == 1 else "",
            )
            if match is None:
                raise RuntimeError("placement server did not report one exact live Protocol 763 registry")
            placement_registry.update(zip(
                ("stoneItemId", "inventoryPacketId", "slotUpdatePacketId", "stoneStateId"),
                map(int, match.groups()),
            ))
            arguments = [
                "--expect-block-update", "auto",
                "--expect-inventory-packet-id", str(placement_registry["inventoryPacketId"]),
                "--expect-inventory-item-id", str(placement_registry["stoneItemId"]),
                "--expect-inventory-item-count", "1",
                "--m3-place-block", "auto",
                "--m3-place-final-state-id", str(placement_registry["stoneStateId"]),
                "--m3-place-face", "up",
                "--m3-place-slot-update-packet-id", str(placement_registry["slotUpdatePacketId"]),
            ]
            if crash_after_playerdata_force_before_region:
                arguments.extend((
                    "--expect-block-in-chunk",
                    f"{support[0]},{support[1] + 1},{support[2]}:0",
                    "--m3-place-await-disconnect",
                ))
            else:
                arguments.extend(("--hold-open-seconds", "1"))
            return arguments

        target = (support[0], support[1] + 1, support[2])
        uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
        if crash_after_playerdata_force_before_region:
            crash_client_report = evidence / "placement-crash-client-report.json"
            action = run_phase(
                "stone-placement-playerdata-force-crash",
                next_port(),
                [
                    "--m3-player-action-offline-durable-stone-placement-after-playerdata-force-crash-smoke",
                    f"{support[0]},{support[1]},{support[2]}",
                ],
                placement_client_arguments,
                wait_markers=(
                    "RS_FABRIC_M3_PLAYER_PLACEMENT_REGISTRY ",
                    PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY,
                ),
                report_path=crash_client_report,
                expected_exit_code=86,
                expected_process_halt=True,
            )
            if action["worldId"] != baseline["worldId"] or action["worldName"] != baseline["worldName"]:
                raise RuntimeError("placement crash changed the exact installed world identity")
            if action["playerUuid"] != baseline["playerUuid"]:
                raise RuntimeError("placement crash changed the exact offline player UUID")
            crash_output = action["runtimeOutput"]
            injected_rows = [
                line for line in crash_output.splitlines()
                if line.startswith("RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED ")
            ]
            injected = re.fullmatch(
                r"RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED sequence=(\d+) "
                r"operation_sequence=(\d+) file_force=true directory_force=true rust_receipt_accepted=true",
                injected_rows[0] if len(injected_rows) == 1 else "",
            )
            intent_rows = [
                line for line in crash_output.splitlines()
                if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
            ]
            intent = _player_action_intent_match(
                intent_rows[0] if len(intent_rows) == 1 else "",
                phase="place",
            )
            readback_rows = [
                line for line in crash_output.splitlines()
                if line.startswith("RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ")
            ]
            if (
                injected is None
                or intent is None
                or intent.group(1) != action["worldId"]
                or intent.group(6) != action["playerUuid"]
                or tuple(map(int, intent.groups()[6:9])) != target
                or injected.group(2) != intent.group(3)
                or len(readback_rows) != 1
                or f"operation_sequence={intent.group(3)}" not in readback_rows[0]
                or "normal_save_readback=true file_force=true directory_force=true rust_receipt_accepted=true" not in readback_rows[0]
            ):
                raise RuntimeError(
                    "placement crash did not halt after the exact player's forced playerdata readback "
                    "for the exact Air-to-Stone transaction"
                )
            forbidden_crash_markers = (
                WORLD_DURABLE_RECEIPT,
                "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED ",
                "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED ",
                PLAYER_ACTION_DURABILITY_GATE_RELEASED,
            )
            if any(marker in crash_output for marker in forbidden_crash_markers):
                raise RuntimeError(
                    "placement crash crossed the durable world-receipt or outbound packet-release boundary"
                )
            client_data = json.loads(crash_client_report.read_text(encoding="utf-8"))
            login = client_data.get("login") if isinstance(client_data, dict) else None
            player_action = login.get("playerAction") if isinstance(login, dict) else None
            initial_inventory = login.get("inventoryUpdates") if isinstance(login, dict) else None
            if (
                not isinstance(player_action, dict)
                or player_action.get("crashDisconnectObserved") is not True
                or player_action.get("acknowledgedSequences") != []
                or player_action.get("blockUpdates") != []
                or player_action.get("inventoryUpdates") != []
                or not isinstance(initial_inventory, list)
                or len(initial_inventory) != 1
                or initial_inventory[0].get("itemId") != placement_registry["stoneItemId"]
                or initial_inventory[0].get("itemCount") != 1
            ):
                raise RuntimeError(
                    "headless client observed an action acknowledgement or post-action world/inventory update "
                    "before the injected process crash"
                )
            initial_air = target_chunk_block_state(
                client_data,
                target,
                0,
                "pre-placement Air observed before the playerdata-force crash",
            )
            player_data_file = fixture / level / "playerdata" / f"{action['playerUuid']}.dat"
            if (
                player_data_file.is_symlink()
                or not player_data_file.is_file()
                or player_data_file.stat().st_size <= 0
            ):
                raise RuntimeError("crash did not leave a regular forced playerdata file for the exact UUID")
            crash_player_data = {
                "path": str(player_data_file.relative_to(fixture)),
                "bytes": player_data_file.stat().st_size,
                "sha256": sha256(player_data_file),
            }

            reload_report = evidence / "placement-crash-recovery-client-report.json"
            reload = run_phase(
                "stone-placement-playerdata-force-crash-recovery",
                next_port(),
                [
                    "--m3-player-action-offline-air-stone-inventory-durable-recovery-smoke-reload",
                    f"{target[0]},{target[1]},{target[2]}",
                ],
                [
                    "--expect-block-update", f"{target[0]},{target[1]},{target[2]}",
                    "--expect-block-in-chunk", f"{target[0]},{target[1]},{target[2]}:0",
                    "--expect-inventory-packet-id", str(placement_registry["inventoryPacketId"]),
                    "--expect-inventory-item-id", str(placement_registry["stoneItemId"]),
                    "--expect-inventory-item-count", "1",
                    "--record-empty-inventory-updates",
                    "--hold-open-seconds", "1",
                ],
                wait_markers=(
                    *STONE_PLACEMENT_CRASH_RECOVERY_READY_MARKERS,
                ),
                report_path=reload_report,
            )
            if (
                reload["worldId"] != action["worldId"]
                or reload["worldName"] != action["worldName"]
                or reload["playerUuid"] != action["playerUuid"]
            ):
                raise RuntimeError("placement crash recovery changed the exact world or player identity")
            world_wal_resolution = verify_uncommitted_stone_placement_wal_recovery(
                reload["runtimeOutput"],
                world_id=action["worldId"],
                target=target,
                stone_state_id=placement_registry["stoneStateId"],
            )
            recovery_forbidden_markers = (
                "RS_FABRIC_M3_PLAYER_ACTION_INTENT ",
                WORLD_DURABLE_RECEIPT,
                PLAYER_ACTION_DURABILITY_GATE_RELEASED,
            )
            if any(marker in reload["runtimeOutput"] for marker in recovery_forbidden_markers):
                raise RuntimeError("read-only startup recovery issued a new action or durable world receipt")
            recovered_world_intents = [
                line for line in reload["runtimeOutput"].splitlines()
                if line.startswith("RS_FABRIC_M3_WORLD_COMMIT_INTENT_RECOVERED ")
                and "outcome=discarded" in line
                and f"position={target[0]},{target[1]},{target[2]}" in line
                and "before=minecraft:air before_state_id=0 after=minecraft:stone " in line
            ]
            recovered_playerdata = [
                line for line in reload["runtimeOutput"].splitlines()
                if line.startswith("RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED ")
                and f"world_id={action['worldId']}" in line
                and f"operation_sequence={intent.group(3)}" in line
                and f"player_uuid={action['playerUuid']}" in line
                and "outcome=discarded inventory_state=minecraft:stonex1 " in line
                and "file_force=true directory_force=true exact_readback=true" in line
            ]
            if len(recovered_world_intents) != 1 or len(recovered_playerdata) != 1:
                raise RuntimeError(
                    "startup WAL did not discard the exact Air-to-Stone intent and durably restore Stone x1"
                )
            air_rows = [
                line for line in reload["runtimeOutput"].splitlines()
                if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED ")
            ]
            air = re.fullmatch(
                rf"RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED position=(?:BlockPos|class_2338)"
                rf"\{{x={target[0]}, y={target[1]}, z={target[2]}\}} block=minecraft:air state_id=0 "
                rf"loaded=true write=false view_match=false exact_player=true "
                rf"player_uuid={re.escape(action['playerUuid'])}",
                air_rows[0] if len(air_rows) == 1 else "",
            )
            inventory_rows = [
                line for line in reload["runtimeOutput"].splitlines()
                if line.startswith("RS_FABRIC_M3_PLAYER_PERSISTENCE_STONE_INVENTORY phase=verify-stone ")
            ]
            if (
                air is None
                or len(inventory_rows) != 1
                or f"uuid={action['playerUuid']}" not in inventory_rows[0]
                or f"item_id={placement_registry['stoneItemId']}" not in inventory_rows[0]
                or "count=1 empty_other_slots=true exact_player=true" not in inventory_rows[0]
            ):
                raise RuntimeError(
                    "WAL recovery did not restore saved Air and exactly one Stone to the same player"
                )
            recovered_inventory = verify_exact_stone_inventory_syncs(
                json.loads(reload_report.read_text(encoding="utf-8"))["login"]["inventoryUpdates"],
                packet_id=placement_registry["inventoryPacketId"],
                item_id=placement_registry["stoneItemId"],
            )
            chunk_state = target_chunk_block_state(
                json.loads(reload_report.read_text(encoding="utf-8")),
                target,
                0,
                "pre-region-force Stone placement recovery",
            )
            if not any(
                line.startswith(f"BLOCK_UPDATE_RECEIVED position={target} ") and "state_id=0" in line
                for line in reload["clientOutput"].splitlines()
            ):
                raise RuntimeError("recovery client did not read Air from both Chunk Data and the live Block Update")
            if not any(
                line.startswith(INVENTORY_SYNC_RECEIVED)
                and f"packet_id={placement_registry['inventoryPacketId']}" in line
                and f"item_id={placement_registry['stoneItemId']}" in line
                and "count=1" in line
                for line in reload["clientOutput"].splitlines()
            ):
                raise RuntimeError("recovery client did not read exactly one Stone inventory item")
            crash_report = {
                "schemaVersion": 1,
                **({"sourceRevision": source_revision} if source_revision is not None else {}),
                "profile": "offline-durable-stone-placement-playerdata-force-before-region-crash-recovery",
                "fixtureWorld": level,
                "serverPropertiesSha256": properties_sha256,
                "runtimeArtifacts": runtime_artifacts,
                "baseline": {
                    "worldId": baseline["worldId"],
                    "worldName": baseline["worldName"],
                    "playerUuid": baseline["playerUuid"],
                    "support": list(support),
                    "glassStateId": glass_state,
                    "runtimeLog": baseline["runtimeLog"],
                    "clientLog": baseline["clientLog"],
                    "observer": baseline["observer"],
                },
                "crashBoundary": {
                    "runtimeExitCode": action["runtimeExitCode"],
                    "worldId": action["worldId"],
                    "worldName": action["worldName"],
                    "playerUuid": action["playerUuid"],
                    "support": list(support),
                    "position": list(target),
                    "operationSequence": int(intent.group(3)),
                    "forcedPlayerdataReadback": readback_rows[0],
                    "crashInjection": injected.group(0),
                    "durableWorldReceiptWritten": False,
                    "durablePacketGateReleased": False,
                    "clientObservedActionAcknowledgement": False,
                    "clientObservedTargetBlockUpdate": False,
                    "clientObservedPostActionInventoryUpdate": False,
                    "clientObservedInitialAirFromChunkData": initial_air,
                    "forcedPlayerdataFile": crash_player_data,
                    "runtimeLog": action["runtimeLog"],
                    "clientLog": action["clientLog"],
                    "clientReport": action["clientReport"],
                },
                "sameWorldRecovery": {
                    "runtimeExitCode": reload["runtimeExitCode"],
                    "worldId": reload["worldId"],
                    "worldName": reload["worldName"],
                    "playerUuid": reload["playerUuid"],
                    "position": list(target),
                    "serverReadSavedAirWithoutWrite": True,
                    "serverReadExactlyOneStoneForSamePlayer": True,
                    "discardedWorldIntent": recovered_world_intents[0],
                    "restoredPlayerdataWal": recovered_playerdata[0],
                    "chunkStateFromChunkData": chunk_state,
                    "clientObservedAirBlockUpdate": True,
                    "clientObservedOneStoneInSlotZero": True,
                    "clientStoneInventorySyncs": recovered_inventory,
                    "worldWalResolution": world_wal_resolution,
                    "runtimeLog": reload["runtimeLog"],
                    "clientLog": reload["clientLog"],
                    "clientReport": reload["clientReport"],
                    "observer": reload["observer"],
                },
                "buildLogs": {
                    "gradle": {"path": gradle_log.name, "bytes": gradle_log.stat().st_size, "sha256": sha256(gradle_log)},
                    "cargo": {"path": cargo_log.name, "bytes": cargo_log.stat().st_size, "sha256": sha256(cargo_log)},
                } if gradle_log.is_file() and cargo_log.is_file() else None,
                "scope": (
                    "One headless Protocol 763 client exercised the exact Vanilla Stone placement boundary. "
                    "The Java process halted after forcing and reading back the consumed playerdata but before "
                    "the durable region receipt or packet-gate release. A fresh Rust/Fabric runtime recovered "
                    "the same world and player, retained Air in the target chunk, and restored exactly one Stone "
                    "to inventory slot zero. This proves this named crash boundary only."
                ),
            }
            result_path = evidence / "result.json"
            result_path.write_text(json.dumps(crash_report, indent=2) + "\n", encoding="utf-8")
            print(
                "M3_INSTALLED_OFFLINE_DURABLE_STONE_PLACEMENT_PLAYERDATA_CRASH_RECOVERY_OK "
                f"report={result_path} sha256={sha256(result_path)}"
            )
            return

        action = run_phase(
            "stone-placement",
            next_port(),
            ["--m3-player-action-offline-durable-stone-placement-smoke", f"{support[0]},{support[1]},{support[2]}"],
            placement_client_arguments,
            wait_markers=(
                "RS_FABRIC_M3_PLAYER_PLACEMENT_REGISTRY ",
                PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY,
            ),
        )
        if action["playerUuid"] != baseline["playerUuid"]:
            raise RuntimeError("placement runtime changed the exact offline player UUID")
        action_line = next(
            (line for line in action["clientOutput"].splitlines() if line.startswith("M3_PLAYER_BLOCK_PLACEMENT_OK ")),
            None,
        )
        if action_line is None or f"target={target}" not in action_line or f"stone_state_id={placement_registry['stoneStateId']}" not in action_line:
            raise RuntimeError("headless client did not confirm the exact single Stone placement result")
        intent_rows = [line for line in action["runtimeOutput"].splitlines() if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_INTENT ")]
        intent = _player_action_intent_match(
            intent_rows[0] if len(intent_rows) == 1 else "",
            phase="place",
        )
        if intent is None or intent.group(6) != action["playerUuid"] or tuple(map(int, intent.groups()[6:9])) != target:
            raise RuntimeError("Rust placement intent was missing or mismatched with the live player target")
        world_snapshots = [line for line in action["runtimeOutput"].splitlines() if line.startswith("RS_FABRIC_M3_WORLD_SNAPSHOT ")]
        if len(world_snapshots) != 1 or (
            f"player_uuid={action['playerUuid']}" not in world_snapshots[0]
            or f"position={target[0]},{target[1]},{target[2]}" not in world_snapshots[0]
            or f"block=minecraft:stone state_id={placement_registry['stoneStateId']}" not in world_snapshots[0]
            or "action_receipt=v2:" not in world_snapshots[0]
            or "inventory_callback_receipt=v2:" not in world_snapshots[0]
        ):
            raise RuntimeError("Rust did not observe one exact Stone world and inventory transition")
        required_action_markers = (
            "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count=1 required=1",
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
            "RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE ",
            "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED ",
            "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ",
        )
        if any(marker not in action["runtimeOutput"] for marker in required_action_markers):
            raise RuntimeError("placement did not pass every exact Rust world, playerdata, and packet-gate receipt")
        fixture_rows = [
            line for line in action["runtimeOutput"].splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_PLACEMENT_FIXTURE_PREPARED ")
        ]
        if len(fixture_rows) != 1 or (
            f"uuid={action['playerUuid']}" not in fixture_rows[0]
            or f"item_id={placement_registry['stoneItemId']}" not in fixture_rows[0]
            or f"inventory_packet_id={placement_registry['inventoryPacketId']}" not in fixture_rows[0]
            or f"slot_update_packet_id={placement_registry['slotUpdatePacketId']}" not in fixture_rows[0]
            or f"stone_state_id={placement_registry['stoneStateId']}" not in fixture_rows[0]
        ):
            raise RuntimeError("server placement seed did not bind the exact dynamic registry IDs and UUID")
        action_evidence = {
            "position": list(target),
            "support": list(support),
            "playerUuid": action["playerUuid"],
            "worldId": action["worldId"],
            "worldName": action["worldName"],
            "operationSequence": int(intent.group(3)),
            "stoneItemId": placement_registry["stoneItemId"],
            "inventoryPacketId": placement_registry["inventoryPacketId"],
            "slotUpdatePacketId": placement_registry["slotUpdatePacketId"],
            "stoneStateId": placement_registry["stoneStateId"],
            "rustWorldSnapshot": world_snapshots[0],
        }
        action_evidence["durability"] = verify_offline_durable_stone_placement(
            action["runtimeOutput"],
            world_id=action["worldId"],
            player_uuid=action["playerUuid"],
            support=support,
            target=target,
            registry=placement_registry,
        )

        reload_report = evidence / "reload-client-report.json"
        reload = run_phase(
            "stone-placement-recovery",
            next_port(),
            ["--m3-player-action-offline-stone-durable-recovery-smoke-reload", f"{target[0]},{target[1]},{target[2]}"],
            [
                "--expect-block-update", f"{target[0]},{target[1]},{target[2]}",
                "--expect-block-in-chunk", f"{target[0]},{target[1]},{target[2]}:{placement_registry['stoneStateId']}",
                "--expect-empty-inventory-packet-id", str(placement_registry["inventoryPacketId"]),
                "--hold-open-seconds", "1",
            ],
            wait_markers=(PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY, "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED "),
            report_path=reload_report,
        )
        if (
            reload["worldId"] != action["worldId"]
            or reload["worldName"] != action["worldName"]
            or reload["playerUuid"] != action["playerUuid"]
        ):
            raise RuntimeError("Stone recovery changed the world or offline player identity")
        restored = [
            line for line in reload["runtimeOutput"].splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED ")
        ]
        restored_match = re.fullmatch(
            rf"RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
            + rf"position=(?:BlockPos|class_2338)\{{x={target[0]}, y={target[1]}, z={target[2]}\}} "
            + rf"block=minecraft:stone state_id={placement_registry['stoneStateId']} "
            + rf"loaded=true write=false view_match=false exact_player=true "
            + rf"player_uuid={re.escape(action['playerUuid'])}",
            restored[0] if len(restored) == 1 else "",
        )
        if restored_match is None:
            raise RuntimeError("fresh runtime did not read the exact saved Stone block without writing it")
        recovered_inventory = [
            line for line in reload["runtimeOutput"].splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY phase=verify-empty ")
        ]
        if len(recovered_inventory) != 1 or f"uuid={action['playerUuid']}" not in recovered_inventory[0]:
            raise RuntimeError("fresh runtime did not read back empty saved inventory for the exact player")
        chunk_state = target_chunk_block_state(
            json.loads(reload_report.read_text(encoding="utf-8")),
            target,
            placement_registry["stoneStateId"],
            "durable Stone placement recovery",
        )
        if not any(
            line.startswith(f"BLOCK_UPDATE_RECEIVED position={target} ")
            and f"state_id={placement_registry['stoneStateId']}" in line
            for line in reload["clientOutput"].splitlines()
        ):
            raise RuntimeError("recovery client did not observe Stone in both Chunk Data and the live Block Update")
        if not any(
            line.startswith(INVENTORY_SYNC_RECEIVED) and "all_slots_empty=true" in line
            and f"packet_id={placement_registry['inventoryPacketId']}" in line
            for line in reload["clientOutput"].splitlines()
        ):
            raise RuntimeError("recovery client did not observe the exact empty player inventory packet")
        checkpoint = [
            line for line in reload["runtimeOutput"].splitlines()
            if line.startswith("RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED ")
        ]
        if len(checkpoint) != 1 or "complete=true" not in checkpoint[0] or "cells=1" not in checkpoint[0]:
            raise RuntimeError("fresh Rust authority did not restore the exact one-cell durable checkpoint")

        report = {
            "schemaVersion": 1,
            **({"sourceRevision": source_revision} if source_revision is not None else {}),
            "profile": "offline-durable-single-stone-placement-and-same-world-recovery",
            "fixtureWorld": level,
            "serverPropertiesSha256": properties_sha256,
            "runtimeArtifacts": runtime_artifacts,
            "baseline": {
                "worldId": baseline["worldId"],
                "worldName": baseline["worldName"],
                "playerUuid": baseline["playerUuid"],
                "support": list(support),
                "glassStateId": glass_state,
                "runtimeLog": baseline["runtimeLog"],
                "clientLog": baseline["clientLog"],
                "observer": baseline["observer"],
            },
            "placement": {
                **action_evidence,
                "runtimeExitCode": action["runtimeExitCode"],
                "vanillaAcknowledgement": True,
                "clientObservedStoneBlockUpdate": True,
                "clientObservedOneStoneConsumed": True,
                "rustWorldReceiptAccepted": True,
                "vanillaPlayerDataForceAndReadbackAccepted": True,
                "durablePacketGateReleasedAfterReceipts": True,
                "runtimeLog": action["runtimeLog"],
                "clientLog": action["clientLog"],
                "observer": action["observer"],
            },
            "sameWorldRecovery": {
                "runtimeExitCode": reload["runtimeExitCode"],
                "worldId": reload["worldId"],
                "worldName": reload["worldName"],
                "playerUuid": reload["playerUuid"],
                "position": list(target),
                "serverReadSavedStoneWithoutWrite": True,
                "rustAuthorityCheckpoint": checkpoint[0],
                "chunkStateFromChunkData": chunk_state,
                "clientObservedStoneBlockUpdate": True,
                "clientObservedEmptyInventory": True,
                "runtimeLog": reload["runtimeLog"],
                "clientLog": reload["clientLog"],
                "clientReport": reload["clientReport"],
                "observer": reload["observer"],
            },
            "buildLogs": (
                {
                    "gradle": {"path": gradle_log.name, "bytes": gradle_log.stat().st_size, "sha256": sha256(gradle_log)},
                    "cargo": {"path": cargo_log.name, "bytes": cargo_log.stat().st_size, "sha256": sha256(cargo_log)},
                }
                if gradle_log.is_file() and cargo_log.is_file()
                else None
            ),
            "scope": (
                "One headless Protocol 763 client placed exactly one Stone in an installed Fabric 1.20.1 world. "
                "Rust validated the placement packet and world receipt, Vanilla consumed the selected Stone, "
                "the exact playerdata force/readback and durable packet gate completed, and a fresh Rust/Fabric "
                "runtime recovered the same world, player UUID, Stone block, and empty inventory. This proves "
                "this bounded Vanilla placement path only; it does not claim arbitrary Mod or Create placement compatibility."
            ),
        }
        report_path = evidence / "result.json"
        report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"M3_INSTALLED_OFFLINE_DURABLE_STONE_PLACEMENT_AND_RECOVERY_OK report={report_path} sha256={sha256(report_path)}")
    finally:
        for process in child_processes:
            if process_group_is_alive(process.pid):
                terminate_profile_runtime_group(process)
        if not keep_fixture and fixture.is_dir():
            remove_owned_fixture(fixture)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-directory", type=Path, required=True)
    parser.add_argument("--cache-root", type=Path, default=DEFAULT_CACHE_ROOT)
    parser.add_argument(
        "--jdk17-home",
        type=Path,
        default=REPOSITORY.parent / "rs-fabric-cache" / "toolchains" / "jdk-17",
    )
    parser.add_argument(
        "--gradle-jdk-home", type=Path, default=Path("/usr/lib/jvm/java-25-openjdk-amd64")
    )
    parser.add_argument(
        "--gradle-home",
        type=Path,
        default=REPOSITORY.parent / "rs-fabric-cache" / "gradle-home",
    )
    parser.add_argument("--skip-build", action="store_true")
    parser.add_argument("--keep-fixture", action="store_true")
    parser.add_argument(
        "--online-auth-real-client",
        action="store_true",
        help="authenticate the marked Prism client against the Rust Online-mode M3 transport and verify the exact Java player session",
    )
    parser.add_argument(
        "--online-auth-player-action",
        action="store_true",
        help=(
            "authenticate the marked Prism client through Valence Online, break the fixture Glass block "
            "with the real Minecraft window, and verify the exact Rust receipt and Java projection"
        ),
    )
    parser.add_argument(
        "--online-auth-durable-player-action",
        action="store_true",
        help=(
            "authenticate the marked Prism client through Valence Online, break one fixture Glass block, "
            "and require the exact Rust durable receipt before releasing action packets"
        ),
    )
    parser.add_argument(
        "--online-auth-durable-player-action-and-reload",
        action="store_true",
        help=(
            "perform one online-authenticated durable Glass break, restart the same saved fixture world, "
            "and verify exact Air readback after the same licensed Prism identity reconnects"
        ),
    )
    parser.add_argument(
        "--online-auth-durable-unknown-callback-handoff-and-reload",
        action="store_true",
        help=(
            "perform one licensed durable Glass break, then let a separately loaded unrecognized Fabric callback "
            "write the Rust-owned cell through ServerWorld.setBlockState and verify same-world reload"
        ),
    )
    parser.add_argument(
        "--unknown-callback-handoff-failure",
        choices=("participant-readback-mismatch",),
        help=(
            "inject a committed-receipt mismatch into the successfully decoded participant readback "
            "immediately before its exact comparison during the unrecognized callback's Java ownership transfer; "
            "requires --online-auth-durable-unknown-callback-handoff-and-reload"
        ),
    )
    parser.add_argument(
        "--online-auth-durable-fabric-callback-and-reload",
        action="store_true",
        help=(
            "authenticate the licensed Prism client, break Glass through Fabric's AFTER callback, "
            "force and accept the Rust-authorized Gold result, then verify Gold after restarting "
            "the same saved world and reconnecting the same identity"
        ),
    )
    parser.add_argument(
        "--online-auth-durable-fabric-callback-after-write-crash-and-reload",
        action="store_true",
        help=(
            "break fixture Glass with the licensed online client, require exit 84 after the Fabric Gold setter "
            "returns but before region force or receipt, then restart the same world and prove Glass with the same identity"
        ),
    )
    parser.add_argument(
        "--online-auth-player-inventory-callback-and-reload",
        action="store_true",
        help=(
            "authenticate the licensed Prism client through Valence Online, trigger one real Fabric "
            "inventory callback, then restart the same world and verify the same identity loaded its saved Diamond"
        ),
    )
    parser.add_argument(
        "--online-auth-durable-player-inventory-callback-and-reload",
        action="store_true",
        help=(
            "authenticate the licensed Prism client, durably commit one Fabric inventory callback "
            "with its block action, restart the same world, and verify Air plus the same saved Diamond"
        ),
    )
    parser.add_argument(
        "--online-auth-durable-player-inventory-callback-after-playerdata-force-crash-and-reload",
        action="store_true",
        help=(
            "halt after the exact vanilla playerdata file and directory are forced and read back but "
            "before region force, then restart and prove WAL recovery restored Glass plus empty inventory"
        ),
    )
    parser.add_argument(
        "--inject-partial-vanilla-playerdata-temp-before-reload",
        action="store_true",
        help=(
            "with the playerdata-force crash profile, add and force an incomplete UUID-prefixed vanilla temp "
            "beside the canonical .dat before restart to verify recovery ignores uninstalled save data"
        ),
    )
    parser.add_argument(
        "--online-auth-durable-player-inventory-callback-after-vanilla-playerdata-backup-crash-and-reload",
        action="store_true",
        help=(
            "halt after vanilla moves the exact callback player's dat file to dat_old but before it installs "
            "the incoming save, then restart the same world and prove WAL recovery restores Glass and empty inventory"
        ),
    )
    parser.add_argument(
        "--prism-root",
        type=Path,
        default=Path.home() / ".var/app/org.prismlauncher.PrismLauncher/data/PrismLauncher",
        help="existing Prism data root containing the marked licensed Minecraft 1.20.1 instance",
    )
    parser.add_argument("--prism-instance", default="rs-fabric-m1-client")
    parser.add_argument("--prism-app-id", default="org.prismlauncher.PrismLauncher")
    parser.add_argument("--flatpak", default="flatpak")
    parser.add_argument(
        "--player-action-and-reload",
        action="store_true",
        help="break one real glass block through Rust and verify the saved Air state after a same-world restart",
    )
    parser.add_argument(
        "--player-action-reconnect-and-reload",
        action="store_true",
        help=(
            "break one real glass block, reconnect the same player to the same live server and observe Air, "
            "then verify the saved state after a same-world restart"
        ),
    )
    parser.add_argument(
        "--player-concurrent-session-pair",
        action="store_true",
        help=(
            "connect two distinct headless Protocol 763 players concurrently and require both real Java player bindings "
            "to coexist through clean disconnect and retirement"
        ),
    )
    parser.add_argument(
        "--player-session-dimension-travel",
        action="store_true",
        help=(
            "keep one headless Protocol 763 player and Rust generation connected while the exact Java ServerPlayerEntity "
            "travels Overworld to Nether to End and verify both vanilla Respawn packets"
        ),
    )
    parser.add_argument(
        "--player-inventory-callback-and-reload",
        action="store_true",
        help="run an independent Fabric inventory callback through Rust, observe the packet, and verify saved playerdata after same-world restart",
    )
    parser.add_argument(
        "--player-durable-inventory-callback-and-reload",
        action="store_true",
        help=(
            "run the bounded loopback Protocol 763 client, force the exact Fabric inventory callback playerdata, "
            "require its Rust receipt before releasing world packets, and verify the same world after restart"
        ),
    )
    parser.add_argument(
        "--player-durable-sequential-break-and-reload",
        action="store_true",
        help=(
            "run two adjacent headless Protocol 763 Glass breaks through separate Rust durable receipts, "
            "then verify both Air cells after same-world recovery"
        ),
    )
    parser.add_argument(
        "--player-durable-sequential-break-after-dimension-travel-and-reload",
        action="store_true",
        help=(
            "keep one headless Protocol 763/Rust player session through Overworld → Nether → End, "
            "then break two adjacent End cells through separate durable Rust receipts and verify both "
            "cells after same-world recovery"
        ),
    )
    parser.add_argument(
        "--player-action-dimension",
        choices=("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"),
        default="minecraft:overworld",
        help="run the durable sequential action/recovery profile in one exact vanilla dimension",
    )
    parser.add_argument(
        "--player-durable-sequential-player-break-callback-fallback-and-reload",
        action="store_true",
        help=(
            "durably break one Glass cell, register a real AFTER callback, route the next Glass break through "
            "Java before START, then verify both callback writes after same-world reload"
        ),
    )
    parser.add_argument(
        "--player-durable-player-break-callback-fallback-replan-and-reload",
        action="store_true",
        help=(
            "register a real AFTER callback between the second action START and STOP, cancel that exact "
            "uncommitted Rust START, route through Java fallback, and verify both callback writes after reload"
        ),
    )
    parser.add_argument(
        "--player-durable-late-player-break-callback-write-fence-and-reload",
        action="store_true",
        help=(
            "register a real AFTER callback at tryBreakBlock entry after Rust action admission, attempt an "
            "untracked world write, and require the scoped fence plus same-world Glass recovery"
        ),
    )
    parser.add_argument(
        "--player-durable-java-fallback-break-and-reload",
        action="store_true",
        help=(
            "durably break Glass, let an independent Fabric callback transfer the same cell to Java and set Gold, "
            "then break that exact Gold baseline through the bounded Java fallback and verify Air after restart"
        ),
    )
    parser.add_argument(
        "--player-durable-java-fallback-after-write-crash-and-reload",
        action="store_true",
        help=(
            "crash immediately after the Java-owned version-three fallback setter returns but before region force or receipt, "
            "then require same-world recovery to preserve the forced Gold baseline and Java ownership"
        ),
    )
    parser.add_argument(
        "--player-duplicate-start-fail-closed-and-reload",
        action="store_true",
        help=(
            "send two coalesced Protocol 763 START packets without STOP, require Rust to fail closed "
            "before any world receipt, then verify the same Glass cell after same-world restart"
        ),
    )
    parser.add_argument(
        "--player-concurrent-action-start-timeout-and-reload",
        action="store_true",
        help=(
            "synchronize unmatched START packets from two distinct headless Protocol 763 players on the same Glass cell, "
            "require the second generation to queue behind the single owner and the owner deadline to fail closed, "
            "then verify same-world reload"
        ),
    )
    parser.add_argument(
        "--player-concurrent-action-start-promotion-and-reload",
        action="store_true",
        help=(
            "synchronize two distinct headless Protocol 763 players on one Glass cell, queue B's START behind A, "
            "consume A's matched ABORT in Java, promote and durably complete B's break, then verify the same-world reload"
        ),
    )
    parser.add_argument(
        "--player-concurrent-action-durable-receipt-promotion-and-reload",
        action="store_true",
        help=(
            "synchronize two distinct headless Protocol 763 players on one Glass cell, queue B's START behind A, "
            "commit A through the exact durable world and playerdata receipts, promote B only after A's receipt, "
            "consume B's safe ABORT against the now-Air cell, then verify same-world recovery"
        ),
    )
    parser.add_argument(
        "--player-concurrent-action-durable-receipt-delayed-save-promotion-and-reload",
        action="store_true",
        help=(
            "run the durable-receipt promotion pair with the exact region and participant durability forces "
            f"delayed by {7} seconds, so B's queued START waits behind A's real durable save for longer than "
            "the two-second action age, then require the same Hybrid runtime to keep running"
        ),
    )
    parser.add_argument(
        "--player-durable-stone-placement-and-reload",
        action="store_true",
        help=(
            "place one real Stone with a headless Protocol 763 client through the Rust durable gate, "
            "then verify Stone and empty player inventory after same-world recovery"
        ),
    )
    parser.add_argument(
        "--save-timing-probe",
        action="store_true",
        help="enable M3 action-correlated save timings through the verified Rust JVM launch options",
    )
    parser.add_argument(
        "--player-durable-stone-placement-after-playerdata-force-crash-and-reload",
        action="store_true",
        help=(
            "halt after the placed Stone's exact playerdata save is forced and read back but before region force, "
            "then prove same-world recovery restores the saved Air target and one Stone to that player"
        ),
    )
    parser.add_argument(
        "--player-durable-inventory-callback-after-playerdata-force-crash-and-reload",
        action="store_true",
        help=(
            "halt after the offline player's vanilla playerdata file and directory are forced and read back "
            "but before region force, then restart and verify WAL recovery restores Glass and empty inventory"
        ),
    )
    parser.add_argument(
        "--player-durable-inventory-callback-playerdata-file-force-failure-and-reload",
        action="store_true",
        help=(
            "inject failure at the offline player's playerdata file force, require the Rust receipt "
            "to stay withheld, then restart and verify WAL recovery restores Glass and empty inventory"
        ),
    )
    parser.add_argument(
        "--player-durable-inventory-callback-playerdata-receipt-rejection-and-reload",
        action="store_true",
        help=(
            "force and read back the exact playerdata file, have Rust reject a mismatched operation-sequence "
            "receipt, require fail-closed packet gating, then verify same-world WAL recovery"
        ),
    )
    parser.add_argument(
        "--player-durable-inventory-callback-region-force-failure-and-reload",
        action="store_true",
        help=(
            "inject a force failure in the exact asynchronous region durability worker, require withheld "
            "durable receipts and packet release, then verify same-world WAL recovery"
        ),
    )
    parser.add_argument(
        "--player-durable-inventory-callback-participant-force-failure-and-reload",
        action="store_true",
        help=(
            "inject a force failure in the exact participant file or directory boundary after region durability, "
            "withhold the Rust world receipt and packet release, then verify same-world WAL recovery"
        ),
    )
    parser.add_argument(
        "--participant-force-failure-boundary",
        choices=("participant-file", "participant-directory", "participant-published-directory"),
        help=(
            "exact asynchronous participant artifact force boundary used by the participant-force-failure profile; "
            "published-directory injects after the atomic replacement"
        ),
    )
    parser.add_argument(
        "--region-force-failure-boundary",
        choices=("region-file", "region-directory"),
        help="exact asynchronous region force boundary used by the region-force-failure profile",
    )
    parser.add_argument(
        "--player-durable-inventory-callback-close-during-playerdata-force-and-reload",
        action="store_true",
        help=(
            "disconnect the headless client after the server queues delayed playerdata force I/O, "
            "prove Java defers close through receipt and gate release, then verify same-world reload"
        ),
    )
    parser.add_argument(
        "--player-durable-inventory-callback-live-tick-save-delay-and-reload",
        action="store_true",
        help=(
            f"delay the exact region write by {M3_REGION_WRITE_DELAY_MS // 1000} seconds and participant "
            f"force/readback by {M3_PARTICIPANT_DURABILITY_DELAY_MS // 1000} seconds while the "
            "headless client stays connected, capture both live JVM thread dumps and KeepAlive responses, then verify same-world restart readback"
        ),
    )
    parser.add_argument(
        "--player-inventory-callback-off-thread-fault",
        action="store_true",
        help="inject a Fabric player inventory callback from a worker thread and prove fail-closed recovery after restart",
    )
    parser.add_argument(
        "--player-inventory-callback-post-ack-replay-fault",
        action="store_true",
        help="inject an off-thread callback after tick/fence acknowledgement but before deferred save replay and verify same-world recovery",
    )
    args = parser.parse_args()
    if args.player_concurrent_action_durable_receipt_delayed_save_promotion_and_reload:
        # The delayed variant is the durable-receipt promotion pair plus exact durability delays.
        # Setting the base flag lets every existing profile list (client break arguments, mode, and
        # verifiers) apply unchanged; the delayed flag alone selects the runtime delay environment.
        args.player_concurrent_action_durable_receipt_promotion_and_reload = True
    if args.inject_partial_vanilla_playerdata_temp_before_reload and not (
        args.online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload
    ):
        raise SystemExit(
            "partial vanilla playerdata temp injection requires the playerdata-force crash-and-reload profile"
        )
    selected_profiles = sum(
        (
            args.player_action_and_reload,
            args.player_action_reconnect_and_reload,
            args.player_concurrent_session_pair,
            args.player_session_dimension_travel,
            args.player_inventory_callback_and_reload,
            args.player_durable_inventory_callback_and_reload,
            args.player_durable_sequential_break_and_reload,
            args.player_durable_sequential_break_after_dimension_travel_and_reload,
            args.player_durable_sequential_player_break_callback_fallback_and_reload,
            args.player_durable_player_break_callback_fallback_replan_and_reload,
            args.player_durable_late_player_break_callback_write_fence_and_reload,
            args.player_durable_java_fallback_break_and_reload,
            args.player_durable_java_fallback_after_write_crash_and_reload,
            args.player_duplicate_start_fail_closed_and_reload,
            args.player_concurrent_action_start_timeout_and_reload,
            args.player_concurrent_action_start_promotion_and_reload,
            args.player_concurrent_action_durable_receipt_promotion_and_reload,
            args.player_durable_stone_placement_and_reload,
            args.player_durable_stone_placement_after_playerdata_force_crash_and_reload,
            args.player_durable_inventory_callback_after_playerdata_force_crash_and_reload,
            args.player_durable_inventory_callback_playerdata_file_force_failure_and_reload,
            args.player_durable_inventory_callback_playerdata_receipt_rejection_and_reload,
            args.player_durable_inventory_callback_region_force_failure_and_reload,
            args.player_durable_inventory_callback_participant_force_failure_and_reload,
            args.player_durable_inventory_callback_close_during_playerdata_force_and_reload,
            args.player_durable_inventory_callback_live_tick_save_delay_and_reload,
            args.player_inventory_callback_off_thread_fault,
            args.player_inventory_callback_post_ack_replay_fault,
            args.online_auth_real_client,
            args.online_auth_player_action,
            args.online_auth_durable_player_action,
            args.online_auth_durable_player_action_and_reload,
            args.online_auth_durable_unknown_callback_handoff_and_reload,
            args.online_auth_durable_fabric_callback_and_reload,
            args.online_auth_durable_fabric_callback_after_write_crash_and_reload,
            args.online_auth_player_inventory_callback_and_reload,
            args.online_auth_durable_player_inventory_callback_and_reload,
            args.online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload,
            args.online_auth_durable_player_inventory_callback_after_vanilla_playerdata_backup_crash_and_reload,
        )
    )
    if selected_profiles > 1:
        raise SystemExit("player-action, inventory-callback, and off-thread-fault profiles are mutually exclusive")
    dimension_travel_durable_action_profile = (
        args.player_durable_sequential_break_after_dimension_travel_and_reload
    )
    player_session_dimension_travel_profile = (
        args.player_session_dimension_travel or dimension_travel_durable_action_profile
    )
    if args.save_timing_probe and not (
        args.player_durable_stone_placement_and_reload
        or args.player_durable_stone_placement_after_playerdata_force_crash_and_reload
    ):
        raise SystemExit("--save-timing-probe requires a durable Stone placement profile")
    offline_region_force_failure_profile = (
        args.player_durable_inventory_callback_region_force_failure_and_reload
    )
    region_force_failure_boundary = args.region_force_failure_boundary
    if offline_region_force_failure_profile and region_force_failure_boundary is None:
        raise SystemExit("the region-force-failure profile requires --region-force-failure-boundary")
    if region_force_failure_boundary is not None and not offline_region_force_failure_profile:
        raise SystemExit("--region-force-failure-boundary requires the region-force-failure profile")
    offline_participant_force_failure_profile = (
        args.player_durable_inventory_callback_participant_force_failure_and_reload
    )
    participant_force_failure_boundary = args.participant_force_failure_boundary
    if offline_participant_force_failure_profile and participant_force_failure_boundary is None:
        raise SystemExit("the participant-force-failure profile requires --participant-force-failure-boundary")
    if participant_force_failure_boundary is not None and not offline_participant_force_failure_profile:
        raise SystemExit("--participant-force-failure-boundary requires the participant-force-failure profile")
    offline_after_image_force_failure_profile = (
        offline_region_force_failure_profile or offline_participant_force_failure_profile
    )
    source_revision = source_revision_for_profile(REPOSITORY, args)
    action_profile = (
        args.player_action_and_reload
        or args.player_action_reconnect_and_reload
        or args.player_inventory_callback_and_reload
        or args.player_durable_inventory_callback_and_reload
        or args.player_durable_sequential_break_and_reload
        or args.player_durable_sequential_break_after_dimension_travel_and_reload
        or args.player_durable_sequential_player_break_callback_fallback_and_reload
        or args.player_durable_player_break_callback_fallback_replan_and_reload
        or args.player_durable_late_player_break_callback_write_fence_and_reload
        or args.player_durable_java_fallback_break_and_reload
        or args.player_durable_java_fallback_after_write_crash_and_reload
        or args.player_duplicate_start_fail_closed_and_reload
        or args.player_concurrent_action_start_timeout_and_reload
        or args.player_concurrent_action_start_promotion_and_reload
        or args.player_concurrent_action_durable_receipt_promotion_and_reload
        or args.player_durable_stone_placement_and_reload
        or args.player_durable_stone_placement_after_playerdata_force_crash_and_reload
        or args.player_durable_inventory_callback_after_playerdata_force_crash_and_reload
        or args.player_durable_inventory_callback_playerdata_file_force_failure_and_reload
        or args.player_durable_inventory_callback_playerdata_receipt_rejection_and_reload
        or offline_region_force_failure_profile
        or offline_participant_force_failure_profile
        or args.player_durable_inventory_callback_close_during_playerdata_force_and_reload
        or args.player_durable_inventory_callback_live_tick_save_delay_and_reload
        or args.player_inventory_callback_off_thread_fault
        or args.player_inventory_callback_post_ack_replay_fault
        or args.online_auth_player_action
        or args.online_auth_durable_player_action
        or args.online_auth_durable_player_action_and_reload
        or args.online_auth_durable_unknown_callback_handoff_and_reload
        or args.online_auth_durable_fabric_callback_and_reload
        or args.online_auth_durable_fabric_callback_after_write_crash_and_reload
        or args.online_auth_player_inventory_callback_and_reload
        or args.online_auth_durable_player_inventory_callback_and_reload
        or args.online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload
        or args.online_auth_durable_player_inventory_callback_after_vanilla_playerdata_backup_crash_and_reload
    )
    live_tick_save_delay_profile = args.player_durable_inventory_callback_live_tick_save_delay_and_reload
    offline_durable_inventory_callback_and_reload = (
        args.player_durable_inventory_callback_and_reload
        or args.player_durable_inventory_callback_close_during_playerdata_force_and_reload
        or live_tick_save_delay_profile
        or args.player_concurrent_action_start_promotion_and_reload
        or args.player_concurrent_action_durable_receipt_promotion_and_reload
        or args.player_concurrent_action_durable_receipt_delayed_save_promotion_and_reload
    )
    player_break_callback_fallback_profile = (
        args.player_durable_sequential_player_break_callback_fallback_and_reload
    )
    player_break_callback_fallback_replan_profile = (
        args.player_durable_player_break_callback_fallback_replan_and_reload
    )
    player_break_callback_fallback_any_profile = (
        player_break_callback_fallback_profile or player_break_callback_fallback_replan_profile
    )
    late_callback_write_fence_profile = (
        args.player_durable_late_player_break_callback_write_fence_and_reload
    )
    offline_durable_sequential_break_profile = (
        args.player_durable_sequential_break_and_reload or dimension_travel_durable_action_profile
    )
    player_action_dimension = (
        "minecraft:the_end" if dimension_travel_durable_action_profile else args.player_action_dimension
    )
    if player_action_dimension != "minecraft:overworld" and not offline_durable_sequential_break_profile:
        raise SystemExit(
            "--player-action-dimension is restricted to --player-durable-sequential-break-and-reload"
        )
    offline_durable_sequential_cross_target_profile = (
        offline_durable_sequential_break_profile
        or player_break_callback_fallback_any_profile
    )
    offline_durable_java_fallback_after_write_crash_profile = (
        args.player_durable_java_fallback_after_write_crash_and_reload
    )
    offline_durable_java_fallback_profile = (
        args.player_durable_java_fallback_break_and_reload
        or offline_durable_java_fallback_after_write_crash_profile
    )
    offline_durable_two_action_profile = (
        offline_durable_sequential_cross_target_profile or offline_durable_java_fallback_profile
    )
    duplicate_start_failure_profile = args.player_duplicate_start_fail_closed_and_reload
    concurrent_action_start_timeout_profile = (
        args.player_concurrent_action_start_timeout_and_reload
    )
    concurrent_action_start_promotion_profile = (
        args.player_concurrent_action_start_promotion_and_reload
    )
    delayed_save_durable_receipt_promotion_profile = (
        args.player_concurrent_action_durable_receipt_delayed_save_promotion_and_reload
    )
    concurrent_action_durable_receipt_promotion_profile = (
        args.player_concurrent_action_durable_receipt_promotion_and_reload
        or delayed_save_durable_receipt_promotion_profile
    )
    concurrent_action_start_overlap_profile = (
        concurrent_action_start_timeout_profile
        or concurrent_action_start_promotion_profile
        or concurrent_action_durable_receipt_promotion_profile
    )
    fail_closed_action_profile = (
        duplicate_start_failure_profile
        or concurrent_action_start_timeout_profile
        or late_callback_write_fence_profile
    )
    offline_durable_stone_placement_profile = (
        args.player_durable_stone_placement_and_reload
        or args.player_durable_stone_placement_after_playerdata_force_crash_and_reload
    )
    offline_durable_stone_placement_after_playerdata_force_crash = (
        args.player_durable_stone_placement_after_playerdata_force_crash_and_reload
    )
    offline_durable_inventory_callback_after_playerdata_force_crash = (
        args.player_durable_inventory_callback_after_playerdata_force_crash_and_reload
    )
    offline_durable_inventory_callback_playerdata_file_force_failure = (
        args.player_durable_inventory_callback_playerdata_file_force_failure_and_reload
    )
    offline_durable_inventory_callback_playerdata_receipt_rejection = (
        args.player_durable_inventory_callback_playerdata_receipt_rejection_and_reload
    )
    offline_playerdata_close_deferral_profile = (
        args.player_durable_inventory_callback_close_during_playerdata_force_and_reload
    )
    offline_durable_receipt_failure_profile = (
        offline_durable_inventory_callback_after_playerdata_force_crash
        or offline_durable_inventory_callback_playerdata_file_force_failure
        or offline_durable_inventory_callback_playerdata_receipt_rejection
        or offline_region_force_failure_profile
        or offline_participant_force_failure_profile
    )
    offline_durable_inventory_callback_profile = (
        offline_durable_inventory_callback_and_reload
        or offline_durable_receipt_failure_profile
    )
    inventory_callback_profile = (
        args.player_inventory_callback_and_reload
        or offline_durable_inventory_callback_and_reload
    )
    reconnect_profile = args.player_action_reconnect_and_reload
    fault_profile = args.player_inventory_callback_off_thread_fault or args.player_inventory_callback_post_ack_replay_fault
    post_ack_replay_fault = args.player_inventory_callback_post_ack_replay_fault
    online_inventory_callback_and_reload = args.online_auth_player_inventory_callback_and_reload
    online_durable_inventory_callback_and_reload = (
        args.online_auth_durable_player_inventory_callback_and_reload
    )
    online_durable_inventory_callback_after_playerdata_force_crash = (
        args.online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload
    )
    online_durable_inventory_callback_after_vanilla_backup_crash = (
        args.online_auth_durable_player_inventory_callback_after_vanilla_playerdata_backup_crash_and_reload
    )
    online_durable_inventory_callback = (
        online_durable_inventory_callback_and_reload
        or online_durable_inventory_callback_after_playerdata_force_crash
        or online_durable_inventory_callback_after_vanilla_backup_crash
    )
    inventory_probe_profile = (
        inventory_callback_profile
        or offline_durable_receipt_failure_profile
        or fault_profile
        or online_inventory_callback_and_reload
        or online_durable_inventory_callback
    )
    online_durable_action_reload = args.online_auth_durable_player_action_and_reload
    online_fabric_callback_and_reload = args.online_auth_durable_fabric_callback_and_reload
    online_fabric_callback_after_write_crash = (
        args.online_auth_durable_fabric_callback_after_write_crash_and_reload
    )
    online_fabric_callback_profile = (
        online_fabric_callback_and_reload or online_fabric_callback_after_write_crash
    )
    online_unknown_callback_handoff = args.online_auth_durable_unknown_callback_handoff_and_reload
    unknown_callback_handoff_failure = args.unknown_callback_handoff_failure
    if unknown_callback_handoff_failure is not None and not online_unknown_callback_handoff:
        raise SystemExit(
            "--unknown-callback-handoff-failure requires "
            "--online-auth-durable-unknown-callback-handoff-and-reload"
        )
    callback_probe_mod_profile = (
        inventory_probe_profile
        or online_unknown_callback_handoff
        or offline_durable_java_fallback_profile
        or player_break_callback_fallback_any_profile
        or late_callback_write_fence_profile
    )
    online_auth_profile, durable_online_action_profile = online_player_action_profile_modes(args)

    if os.name != "posix":
        raise SystemExit("the installed M3 runtime smoke currently requires Linux")
    source = args.server_directory.resolve(strict=True)
    cache_root = args.cache_root.resolve()
    cache_root.mkdir(parents=True, exist_ok=True)
    temporary_root = cache_root / "tmp"
    temporary_root.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    evidence = cache_root / "evidence" / run_id
    evidence.mkdir(parents=True)
    fixture = cache_root / "fixtures" / run_id
    fixture.parent.mkdir(parents=True, exist_ok=True)
    runtime_log = evidence / ("action-runtime.log" if action_profile else "runtime.log")
    client_log = evidence / ("action-client.log" if action_profile else "client.log")
    action_client_report = (
        evidence / "action-client-report.json"
        if live_tick_save_delay_profile
        or offline_durable_java_fallback_after_write_crash_profile
        or offline_durable_receipt_failure_profile
        or player_break_callback_fallback_any_profile
        or offline_playerdata_close_deferral_profile
        or fail_closed_action_profile
        or player_session_dimension_travel_profile
        else None
    )
    dimension_travel_action_ready_file = (
        evidence / "dimension-travel-action-ready"
        if dimension_travel_durable_action_profile
        else None
    )
    dimension_travel_action_release_file = (
        evidence / "dimension-travel-action-release"
        if dimension_travel_durable_action_profile
        else None
    )
    callback_fallback_ready_file = (
        evidence / "callback-fallback-ready"
        if player_break_callback_fallback_any_profile
        else None
    )
    callback_fallback_replan_request_file = (
        evidence / "callback-fallback-replan-request"
        if player_break_callback_fallback_replan_profile
        else None
    )
    callback_fallback_replan_client_ready_file = (
        evidence / "callback-fallback-replan-client-ready"
        if player_break_callback_fallback_replan_profile
        else None
    )
    callback_fallback_replan_client_release_file = (
        evidence / "callback-fallback-replan-client-release"
        if player_break_callback_fallback_replan_profile
        else None
    )
    gradle_log = evidence / "gradle.log"
    cargo_log = evidence / "cargo.log"

    environment = os.environ.copy()
    environment.pop("RS_FABRIC_M3_TEST_CRASH_AFTER_JAVA_FALLBACK_WRITE", None)
    environment.update(
        {
            "TMPDIR": str(temporary_root),
            "GRADLE_USER_HOME": str(args.gradle_home.resolve()),
            "CARGO_TARGET_DIR": str((cache_root / "cargo-target").resolve()),
            "RS_FABRIC_JDK17_HOME": str(args.jdk17_home.resolve(strict=True)),
            "RS_FABRIC_GRADLE_JDK_HOME": str(args.gradle_jdk_home.resolve(strict=True)),
            "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str((FRONTEND / "build" / "libs").resolve()),
        }
    )
    environment.pop(M3_PLAYER_DIMENSION_TRAVEL_ENVIRONMENT, None)
    if player_session_dimension_travel_profile:
        environment[M3_PLAYER_DIMENSION_TRAVEL_ENVIRONMENT] = "overworld-nether-end"
    environment["PATH"] = (
        str(args.gradle_jdk_home.resolve(strict=True) / "bin")
        + os.pathsep
        + environment.get("PATH", "")
    )

    if not args.skip_build:
        gradle_command = [
            str(FRONTEND / "gradlew"),
            "--no-daemon",
            "--console=plain",
            "--warning-mode=all",
            f"-Dorg.gradle.java.home={args.gradle_jdk_home.resolve(strict=True)}",
            f"-Dorg.gradle.java.installations.paths={args.jdk17_home.resolve(strict=True)}",
            "bridgeJar",
            "observerAgentJar",
            "compileWorldAuthorityFdNativeAgent",
            "remapJar",
        ]
        if callback_probe_mod_profile:
            gradle_command.append("m3InventoryCallbackProbeModJar")
        run_checked(gradle_command, FRONTEND, environment, gradle_log, timeout=1200)
        cargo_command = [
            "cargo",
            "build",
            "--locked",
            "--features",
            "jvm-callback",
            "-p",
            "rs-fabric-runtime",
        ]
        run_checked(cargo_command, REPOSITORY, environment, cargo_log, timeout=1200)

    runtime = environment["CARGO_TARGET_DIR"] + "/debug/rs-fabric-runtime"
    frontend_jar = FRONTEND / "build" / "libs" / "rs-fabric-frontend-0.1.0.jar"
    bridge_jar = FRONTEND / "build" / "libs" / "rs-fabric-bridge.jar"
    observer_jar = FRONTEND / "build" / "libs" / "rs-fabric-frontend-agent.jar"
    native_agent = FRONTEND / "build" / "libs" / "librs-fabric-world-authority.so"
    for artifact in (Path(runtime), frontend_jar, bridge_jar, observer_jar, native_agent):
        if not artifact.is_file():
            raise RuntimeError(f"required runtime artifact is missing: {artifact}")
    runtime_artifacts = {
        "rustRuntime": artifact_fingerprint(runtime),
        "frontendJar": artifact_fingerprint(frontend_jar),
        "bridgeJar": artifact_fingerprint(bridge_jar),
        "observerAgentJar": artifact_fingerprint(observer_jar),
        "worldAuthorityNativeAgent": artifact_fingerprint(native_agent),
    }
    inventory_probe_mod = FRONTEND / "build" / "libs" / "rs-fabric-m3-inventory-callback-probe-mod.jar"
    if callback_probe_mod_profile and not inventory_probe_mod.is_file():
        raise RuntimeError(f"required independent M3 inventory probe Mod is missing: {inventory_probe_mod}")

    region_write_delay_original_environment = {}
    region_write_delay_arm_file = None
    region_write_delay_active_file = None
    if live_tick_save_delay_profile:
        region_write_delay_preload = build_m3_region_write_delay_preload(cache_root)
        runtime_artifacts["regionWriteDelayPreload"] = artifact_fingerprint(region_write_delay_preload)
        region_write_delay_arm_file = evidence / "region-write-delay.arm"
        region_write_delay_active_file = evidence / "region-write-delay.arm.active"
        if any(path.exists() or path.is_symlink() for path in (region_write_delay_arm_file, region_write_delay_active_file)):
            raise RuntimeError("refusing to reuse live-tick region-write delay arm files")
        for name in (
            "LD_PRELOAD",
            "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT",
            "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS",
            "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE",
            "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE",
        ):
            region_write_delay_original_environment[name] = environment.get(name)
        previous_preload = environment.get("LD_PRELOAD")
        environment["LD_PRELOAD"] = (
            str(region_write_delay_preload) + (os.pathsep + previous_preload if previous_preload else "")
        )
        environment["RS_FABRIC_M3_TEST_REGION_WRITE_FAULT"] = "delay"
        environment["RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS"] = str(M3_REGION_WRITE_DELAY_MS)
        environment["RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE"] = str(region_write_delay_arm_file)
        environment["RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE"] = str(region_write_delay_active_file)

    if fault_profile:
        run_off_thread_inventory_fault_profile(
            runtime=runtime,
            source=source,
            fixture=fixture,
            evidence=evidence,
            environment=environment,
            frontend_jar=frontend_jar,
            inventory_probe_mod=inventory_probe_mod,
            run_id=run_id,
            gradle_log=gradle_log,
            cargo_log=cargo_log,
            keep_fixture=args.keep_fixture,
            post_ack_replay_fault=post_ack_replay_fault,
        )
        return

    if offline_durable_stone_placement_profile:
        run_offline_stone_placement_profile(
            runtime=runtime,
            source=source,
            fixture=fixture,
            evidence=evidence,
            environment=environment,
            frontend_jar=frontend_jar,
            run_id=run_id,
            java_port=reserve_port(),
            keep_fixture=args.keep_fixture,
            runtime_artifacts=runtime_artifacts,
            gradle_log=gradle_log,
            cargo_log=cargo_log,
            source_revision=source_revision,
            crash_after_playerdata_force_before_region=(
                offline_durable_stone_placement_after_playerdata_force_crash
            ),
            save_timing_probe=args.save_timing_probe,
        )
        return

    rust_port = reserve_port()
    java_port = reserve_port()
    while java_port == rust_port:
        java_port = reserve_port()
    process = None
    vanilla_playerdata_backup_baseline = None
    concurrent_action_start_baseline = None
    try:
        install_fixture(
            source,
            fixture,
            frontend_jar,
            java_port,
            run_id,
            inventory_probe_mod if callback_probe_mod_profile else None,
            java_online_mode=online_auth_profile,
            world_seed=M3_LIVE_TICK_SAVE_DELAY_WORLD_SEED if live_tick_save_delay_profile else None,
        )
        if inventory_probe_profile:
            runtime_artifacts["inventoryCallbackProbeMod"] = inventory_probe_mod_artifacts(
                inventory_probe_mod,
                fixture,
                evidence,
            )
        elif (
            online_unknown_callback_handoff
            or offline_durable_java_fallback_profile
            or player_break_callback_fallback_any_profile
            or late_callback_write_fence_profile
        ):
            runtime_artifacts["unknownCallbackProbeMod"] = inventory_probe_mod_artifacts(
                inventory_probe_mod,
                fixture,
                evidence,
            )
        java_server_properties_sha256 = sha256(fixture / "server.properties")
        environment.update(
            {
                "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
            }
        )
        if online_auth_profile:
            environment.pop("RS_FABRIC_OFFLINE_AUTH", None)
        else:
            environment["RS_FABRIC_OFFLINE_AUTH"] = "1"
        if player_break_callback_fallback_any_profile:
            clear_m3_java_fallback_probe_environment(environment)
        environment.pop("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK", None)
        environment.pop("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN", None)
        environment.pop("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN_REQUEST_FILE", None)
        environment.pop("RS_FABRIC_PLAYER_BREAK_LATE_CALLBACK_WRITE_PROBE", None)
        environment.pop("RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP", None)
        if concurrent_action_start_overlap_profile:
            environment["RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP"] = "1"
        if (
            offline_durable_two_action_profile
            or player_break_callback_fallback_any_profile
            or late_callback_write_fence_profile
        ):
            environment["RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE"] = "1"
            environment.pop("RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION", None)
        environment.pop("RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION", None)
        if player_action_dimension != "minecraft:overworld":
            environment["RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION"] = player_action_dimension
        if player_break_callback_fallback_profile:
            environment["RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK"] = "1"
            environment["RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_READY_FILE"] = str(
                callback_fallback_ready_file
            )
        elif player_break_callback_fallback_replan_profile:
            environment["RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN"] = "1"
            environment["RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_READY_FILE"] = str(
                callback_fallback_ready_file
            )
            environment["RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN_REQUEST_FILE"] = str(
                callback_fallback_replan_request_file
            )
        else:
            environment.pop("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_READY_FILE", None)
        if late_callback_write_fence_profile:
            environment["RS_FABRIC_PLAYER_BREAK_LATE_CALLBACK_WRITE_PROBE"] = "1"
        if offline_durable_java_fallback_profile:
            environment["RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE"] = "1"
        if online_unknown_callback_handoff or offline_durable_java_fallback_profile:
            environment["RS_FABRIC_UNKNOWN_CALLBACK_WORLD_WRITE"] = "1"
            if online_unknown_callback_handoff and unknown_callback_handoff_failure is not None:
                environment["RS_FABRIC_UNKNOWN_CALLBACK_HANDOFF_FAILURE"] = (
                    unknown_callback_handoff_failure
                )
        if online_durable_inventory_callback_after_vanilla_backup_crash:
            vanilla_playerdata_backup_baseline = prepare_online_vanilla_playerdata_backup_source(
                runtime=runtime,
                fixture=fixture,
                environment=environment,
                evidence=evidence,
                prism_root=args.prism_root,
                prism_instance=args.prism_instance,
                prism_app_id=args.prism_app_id,
                flatpak=args.flatpak,
                excluded_ports={rust_port, java_port},
            )
            baseline_player_data = fixture / vanilla_playerdata_backup_baseline["playerDataRelativePath"]
            if (
                not baseline_player_data.is_file()
                or baseline_player_data.is_symlink()
                or baseline_player_data.stat().st_size != vanilla_playerdata_backup_baseline["playerDataBytes"]
                or sha256(baseline_player_data) != vanilla_playerdata_backup_baseline["playerDataSha256"]
            ):
                raise RuntimeError(
                    "exact licensed vanilla playerdata baseline changed before the crash-injection session"
                )
        if concurrent_action_start_overlap_profile:
            concurrent_action_start_baseline = prepare_concurrent_action_start_baseline(
                runtime=runtime,
                fixture=fixture,
                environment=environment,
                evidence=evidence,
                java_port=java_port,
                properties_sha256=java_server_properties_sha256,
            )
        runtime_environment = environment
        if delayed_save_durable_receipt_promotion_profile:
            runtime_environment = environment.copy()
            runtime_environment["RS_FABRIC_M3_TEST_REGION_DURABILITY_DELAY_MS"] = str(
                M3_REGION_DURABILITY_DELAY_MS
            )
            runtime_environment["RS_FABRIC_M3_TEST_PARTICIPANT_DURABILITY_DELAY_MS"] = str(
                M3_PARTICIPANT_DURABILITY_DELAY_MS
            )
        if live_tick_save_delay_profile:
            runtime_environment = environment.copy()
            runtime_environment["RS_FABRIC_M3_TEST_DURABLE_RECEIPT_REPLAY"] = "1"
            runtime_environment["RS_FABRIC_M3_TEST_REGION_DURABILITY_DELAY_MS"] = str(
                M3_REGION_DURABILITY_DELAY_MS
            )
            runtime_environment["RS_FABRIC_M3_TEST_PARTICIPANT_DURABILITY_DELAY_MS"] = str(
                M3_PARTICIPANT_DURABILITY_DELAY_MS
            )
        elif offline_durable_inventory_callback_playerdata_file_force_failure:
            runtime_environment = environment.copy()
            runtime_environment["RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE"] = "playerdata-file"
        elif offline_durable_inventory_callback_playerdata_receipt_rejection:
            runtime_environment = environment.copy()
            runtime_environment["RS_FABRIC_M3_TEST_REJECT_PLAYERDATA_READBACK_RECEIPT"] = "operation-sequence"
        elif offline_region_force_failure_profile:
            runtime_environment = environment.copy()
            runtime_environment["RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE"] = (
                region_force_failure_boundary
            )
        elif offline_participant_force_failure_profile:
            runtime_environment = environment.copy()
            runtime_environment["RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE"] = (
                participant_force_failure_boundary
            )
        elif offline_playerdata_close_deferral_profile:
            runtime_environment = environment.copy()
            runtime_environment["RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS"] = "5000"
        elif offline_durable_java_fallback_after_write_crash_profile:
            runtime_environment = environment.copy()
            runtime_environment["RS_FABRIC_M3_TEST_CRASH_AFTER_JAVA_FALLBACK_WRITE"] = "1"
        runtime_environment = installed_player_action_prepare_environment(
            runtime_environment,
            dimension=player_action_dimension,
        )
        with runtime_log.open("wb") as log:
            process = subprocess.Popen(
                [
                    runtime,
                    (
                        "--m3-player-action-online-durable-fabric-callback-after-write-crash-smoke"
                        if online_fabric_callback_after_write_crash
                        else "--m3-player-action-online-durable-inventory-callback-after-vanilla-playerdata-backup-crash-smoke"
                        if online_durable_inventory_callback_after_vanilla_backup_crash
                        else "--m3-player-action-offline-durable-inventory-callback-after-playerdata-force-crash-smoke"
                        if offline_durable_inventory_callback_after_playerdata_force_crash
                        else "--m3-player-action-offline-durable-inventory-callback-playerdata-file-force-failure-smoke"
                        if offline_durable_inventory_callback_playerdata_file_force_failure
                        else "--m3-player-action-offline-durable-inventory-callback-playerdata-receipt-rejection-smoke"
                        if offline_durable_inventory_callback_playerdata_receipt_rejection
                        else "--m3-player-action-online-durable-inventory-callback-after-playerdata-force-crash-smoke"
                        if online_durable_inventory_callback_after_playerdata_force_crash
                        else "--m3-player-action-online-durable-inventory-callback-smoke"
                        if online_durable_inventory_callback_and_reload
                        else "--m3-player-action-smoke"
                        if duplicate_start_failure_profile or concurrent_action_start_timeout_profile
                        else "--m3-player-action-offline-durable-sequential-smoke"
                        if late_callback_write_fence_profile
                        else "--m3-player-action-offline-durable-java-fallback-smoke"
                        if offline_durable_java_fallback_profile
                        else "--m3-player-action-offline-durable-sequential-smoke"
                        if offline_durable_sequential_cross_target_profile
                        else "--m3-player-action-offline-durable-inventory-callback-smoke"
                        if offline_participant_force_failure_profile
                        else "--m3-player-action-offline-durable-inventory-callback-smoke"
                        if offline_after_image_force_failure_profile
                        else "--m3-player-action-offline-durable-inventory-callback-smoke"
                        if offline_durable_inventory_callback_and_reload
                        else "--m3-player-inventory-callback-online-smoke"
                        if online_inventory_callback_and_reload
                        else "--m3-player-action-online-durable-fabric-callback-smoke"
                        if online_fabric_callback_profile
                        else "--m3-player-action-online-durable-smoke"
                        if durable_online_action_profile
                        else "--m3-player-action-online-smoke"
                        if args.online_auth_player_action
                        else "--m3-player-session-online"
                        if args.online_auth_real_client
                        else "--m3-player-inventory-callback-smoke"
                        if inventory_callback_profile
                        else "--m3-player-action-reconnect-smoke"
                        if reconnect_profile
                        else "--m3-player-action-smoke"
                        if args.player_action_and_reload
                        else "--m3-player-session-concurrent"
                        if args.player_concurrent_session_pair
                        else "--m3-player-session"
                    ),
                    str(fixture),
                ],
                cwd=fixture,
                env=runtime_environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        wait_for_markers(
            process,
            runtime_log,
            [
                WORLD_READY,
                SERVER_PROPERTIES_SNAPSHOT_APPLIED,
                JAVA_LISTENER_VERIFIED,
                TRANSPORT_READY,
                *([INVENTORY_CALLBACK_MOD_LOADED] if inventory_probe_profile else []),
                *(
                    [UNKNOWN_WORLD_CALLBACK_MOD_LOADED]
                    if online_unknown_callback_handoff
                    or offline_durable_java_fallback_profile
                    else []
                ),
                *(
                    ["RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_PROBE_MOD_LOADED "]
                    if player_break_callback_fallback_replan_profile
                    else []
                ),
                *(
                    ["RS_FABRIC_M3_FABRIC_MOD_EVENT_REGISTERED event=PlayerBlockBreakEvents.AFTER"]
                    if online_fabric_callback_profile
                    else []
                ),
            ],
            timeout=900,
        )

        if args.player_concurrent_session_pair:
            run_concurrent_transport_pair(
                port=rust_port,
                runtime_process=process,
                runtime_log=runtime_log,
                environment=environment,
                evidence=evidence,
                server_properties_sha256=java_server_properties_sha256,
            )
            return

        if online_auth_profile:
            client_report_path = evidence / "online-real-client.json"
            with client_log.open("w", encoding="utf-8") as log, redirect_stdout(log):
                client_report = run_online_real_client_probe(
                    args.prism_root,
                    args.prism_instance,
                    args.prism_app_id,
                    args.flatpak,
                    rust_port,
                    temporary_root,
                    client_report_path,
                    runtime_log,
                    process,
                    perform_player_action=(
                        args.online_auth_player_action
                        or durable_online_action_profile
                        or online_fabric_callback_after_write_crash
                        or online_inventory_callback_and_reload
                        or online_durable_inventory_callback
                    ),
                    durable_player_action=durable_online_action_profile,
                    player_action_hold_seconds=(
                        ONLINE_DURABLE_INVENTORY_CALLBACK_CRASH_ACTION_HOLD_SECONDS
                        if online_durable_inventory_callback_after_playerdata_force_crash
                        or online_durable_inventory_callback_after_vanilla_backup_crash
                        else ONLINE_DURABLE_INVENTORY_CALLBACK_ACTION_HOLD_SECONDS
                        if online_durable_inventory_callback
                        else ONLINE_INVENTORY_CALLBACK_ACTION_HOLD_SECONDS
                        if online_inventory_callback_and_reload
                        else ONLINE_UNKNOWN_WORLD_CALLBACK_ACTION_HOLD_SECONDS
                        if online_unknown_callback_handoff
                        else 1.0
                    ),
                    expected_runtime_exit_code=(
                        1
                        if online_unknown_callback_handoff
                        and unknown_callback_handoff_failure is not None
                        else 87
                        if online_durable_inventory_callback_after_vanilla_backup_crash
                        else 86
                        if online_durable_inventory_callback_after_playerdata_force_crash
                        else 84
                        if online_fabric_callback_after_write_crash
                        else None
                    ),
                )
            retained_client_log = retain_online_client_log(
                client_report,
                client_report_path,
                evidence,
                "online-real-client-minecraft.log",
            )
            status = process.wait(timeout=300)
            if not terminate_profile_runtime_group(process):
                raise TimeoutError(
                    f"online-authenticated M3 runtime process group PGID={process.pid} remained alive after SIGKILL"
                )
            expected_status = (
                1
                if online_unknown_callback_handoff
                and unknown_callback_handoff_failure is not None
                else 87
                if online_durable_inventory_callback_after_vanilla_backup_crash
                else 86
                if online_durable_inventory_callback_after_playerdata_force_crash
                else 84
                if online_fabric_callback_after_write_crash
                else 0
            )
            if status != expected_status:
                raise RuntimeError(
                    f"online-authenticated M3 runtime exited with {status}, expected {expected_status}:\n"
                    f"{read_recent(runtime_log)}"
                )
            output = runtime_log.read_text(encoding="utf-8", errors="replace")
            auth_evidence = verify_online_authenticated_player_session(
                output,
                client_report,
                player_action=(
                    args.online_auth_player_action
                    or durable_online_action_profile
                    or online_inventory_callback_and_reload
                    or online_durable_inventory_callback
                ),
                durable_player_action=durable_online_action_profile,
                unknown_world_callback_handoff=online_unknown_callback_handoff,
                world_handoff_failure=unknown_callback_handoff_failure is not None,
                fabric_callback_player_action=online_fabric_callback_profile,
                inventory_callback_player_action=online_inventory_callback_and_reload,
                callback_after_write_crash=online_fabric_callback_after_write_crash,
                durable_inventory_callback_player_action=online_durable_inventory_callback,
                playerdata_after_force_crash=online_durable_inventory_callback_after_playerdata_force_crash,
                playerdata_after_vanilla_backup_crash=online_durable_inventory_callback_after_vanilla_backup_crash,
            )
            action_evidence = (
                verify_online_authenticated_fabric_callback_after_write_crash(
                    output,
                    client_report,
                    auth_evidence,
                )
                if online_fabric_callback_after_write_crash
                else verify_online_authenticated_player_action(
                    output,
                    client_report,
                    auth_evidence,
                    durable=durable_online_action_profile,
                    fabric_callback=online_fabric_callback_profile,
                    inventory_callback=(online_inventory_callback_and_reload or online_durable_inventory_callback),
                    durable_inventory_callback=online_durable_inventory_callback,
                    unknown_world_callback=online_unknown_callback_handoff,
                    unknown_world_callback_failure=(unknown_callback_handoff_failure is not None),
                    playerdata_force_crash=online_durable_inventory_callback_after_playerdata_force_crash,
                    vanilla_playerdata_backup_crash=online_durable_inventory_callback_after_vanilla_backup_crash,
                )
                if args.online_auth_player_action
                or durable_online_action_profile
                or online_inventory_callback_and_reload
                or online_durable_inventory_callback
                else None
            )
            unknown_callback_handoff_evidence = (
                verify_unknown_callback_world_handoff(
                    output,
                    action_evidence,
                    failure_stage=unknown_callback_handoff_failure,
                )
                if online_unknown_callback_handoff
                else None
            )
            if unknown_callback_handoff_evidence is not None:
                action_evidence["unknownCallbackWorldHandoff"] = unknown_callback_handoff_evidence
            world_id, level = installed_world_identity(output, "online-authenticated")
            same_world_reload_evidence = None
            same_world_reload_logs = {}
            partial_vanilla_temp_injection = None
            if args.inject_partial_vanilla_playerdata_temp_before_reload:
                partial_vanilla_temp_injection = inject_incomplete_vanilla_playerdata_temporary(
                    fixture,
                    level,
                    action_evidence,
                )
            if (
                online_durable_action_reload
                or online_fabric_callback_and_reload
                or online_fabric_callback_after_write_crash
                or online_unknown_callback_handoff
                or online_inventory_callback_and_reload
                or online_durable_inventory_callback
            ):
                reload_rust_port = reserve_port()
                while reload_rust_port in (rust_port, java_port):
                    reload_rust_port = reserve_port()
                reload_runtime_log = evidence / "online-reload-runtime.log"
                reload_client_log = evidence / "online-reload-client.log"
                reload_client_report_path = evidence / "online-reload-real-client.json"
                reload_temp_directory = temporary_root / "same-world-online-reload"
                reload_temp_directory.mkdir(parents=True, exist_ok=True)
                environment["RS_FABRIC_BIND"] = f"127.0.0.1:{reload_rust_port}"
                environment.pop("RS_FABRIC_UNKNOWN_CALLBACK_WORLD_WRITE", None)
                environment.pop("RS_FABRIC_UNKNOWN_CALLBACK_HANDOFF_FAILURE", None)
                reload_environment = environment
                if (
                    online_fabric_callback_after_write_crash
                    or online_durable_inventory_callback_after_playerdata_force_crash
                    or online_durable_inventory_callback_after_vanilla_backup_crash
                ):
                    reload_command = "--m3-player-action-online-glass-smoke-reload"
                elif online_inventory_callback_and_reload:
                    reload_command = "--m3-player-inventory-callback-online-smoke-reload"
                elif online_durable_inventory_callback_and_reload:
                    reload_command = (
                        "--m3-player-inventory-callback-online-durable-recovery-smoke-reload"
                    )
                elif online_unknown_callback_handoff and unknown_callback_handoff_failure is None:
                    reload_command = (
                        "--m3-player-action-online-gold-durable-recovery-smoke-reload"
                    )
                elif online_unknown_callback_handoff:
                    reload_command = "--m3-player-action-online-air-durable-recovery-smoke-reload"
                elif online_fabric_callback_and_reload:
                    reload_command = "--m3-player-action-online-gold-smoke-reload"
                else:
                    reload_command = "--m3-player-action-online-smoke-reload"
                with reload_runtime_log.open("wb") as log:
                    process = subprocess.Popen(
                        [
                            runtime,
                            reload_command,
                            str(fixture),
                            ",".join(map(str, action_evidence["position"])),
                        ],
                        cwd=fixture,
                        env=reload_environment,
                        stdout=log,
                        stderr=subprocess.STDOUT,
                        start_new_session=True,
                    )
                wait_for_markers(
                    process,
                    reload_runtime_log,
                    [
                        WORLD_READY,
                        SERVER_PROPERTIES_SNAPSHOT_APPLIED,
                        JAVA_LISTENER_VERIFIED,
                        TRANSPORT_READY,
                        *(
                            [INVENTORY_CALLBACK_MOD_LOADED]
                            if online_inventory_callback_and_reload or online_durable_inventory_callback_and_reload
                            else []
                        ),
                    ],
                    timeout=900,
                )
                with reload_client_log.open("w", encoding="utf-8") as log, redirect_stdout(log):
                    reload_client_report = run_online_real_client_probe(
                        args.prism_root,
                        args.prism_instance,
                        args.prism_app_id,
                        args.flatpak,
                        reload_rust_port,
                        reload_temp_directory,
                        reload_client_report_path,
                        reload_runtime_log,
                        process,
                        perform_player_action=False,
                    )
                retained_reload_client_log = retain_online_client_log(
                    reload_client_report,
                    reload_client_report_path,
                    evidence,
                    "online-reload-real-client-minecraft.log",
                )
                reload_status = process.wait(timeout=300)
                if not terminate_profile_runtime_group(process):
                    raise TimeoutError(
                        f"online saved-world reload process group PGID={process.pid} remained alive after SIGKILL"
                    )
                reload_output = reload_runtime_log.read_text(encoding="utf-8", errors="replace")
                if reload_status != 0:
                    raise RuntimeError(
                        f"online saved-world reload runtime exited with {reload_status}:\n{reload_output}"
                    )
                reload_verifier = (
                    verify_online_authenticated_saved_glass_after_callback_fault_reload
                    if online_fabric_callback_after_write_crash
                    or online_durable_inventory_callback_after_playerdata_force_crash
                    or online_durable_inventory_callback_after_vanilla_backup_crash
                    else verify_online_authenticated_saved_air_and_inventory_reload
                    if online_inventory_callback_and_reload or online_durable_inventory_callback_and_reload
                    else verify_online_authenticated_saved_unknown_callback_reload
                    if online_unknown_callback_handoff
                    else verify_online_authenticated_saved_gold_reload
                    if online_fabric_callback_and_reload
                    else verify_online_authenticated_saved_air_reload
                )
                same_world_reload_evidence = reload_verifier(
                    reload_output,
                    reload_client_report,
                    previous_action=action_evidence,
                    previous_player_identity=auth_evidence["playerIdentity"],
                    **(
                        {"durable_startup_recovery": True}
                        if online_durable_inventory_callback_and_reload
                        else {}
                    ),
                )
                same_world_reload_evidence["runtimeExitCode"] = reload_status
                same_world_reload_evidence["rustBind"] = f"127.0.0.1:{reload_rust_port}"
                same_world_reload_logs = {
                    "reloadRuntime": {
                        "path": reload_runtime_log.name,
                        "bytes": reload_runtime_log.stat().st_size,
                        "sha256": sha256(reload_runtime_log),
                    },
                    "reloadClientHarness": {
                        "path": reload_client_log.name,
                        "bytes": reload_client_log.stat().st_size,
                        "sha256": sha256(reload_client_log),
                    },
                    "reloadRealClientReport": {
                        "path": reload_client_report_path.name,
                        "bytes": reload_client_report_path.stat().st_size,
                        "sha256": sha256(reload_client_report_path),
                    },
                    "reloadRealClientLog": retained_reload_client_log,
                }
                process = None

            if online_durable_inventory_callback_after_playerdata_force_crash:
                scope = (
                    "one licensed Prism Minecraft 1.20.1 client broke the fixture Glass block through the real "
                    "client. Rust forced the same-action world intent and Java accepted the exact Fabric inventory "
                    "callback only after vanilla playerdata file force, directory force, and bounded readback. The "
                    "runtime halted with exit 86 before region force or the durable world receipt. A fresh runtime "
                    "restarted the same world and the WAL reconciled the block to Glass and the inventory to empty, "
                    "then forced and read back both participants. This proves the named crash boundary on this local "
                    "filesystem; it does not claim arbitrary Mod/Create compatibility or M3 Exit."
                )
            elif online_durable_inventory_callback_after_vanilla_backup_crash:
                scope = (
                    "one licensed Prism Minecraft 1.20.1 client broke Glass through the real client and triggered "
                    "the exact Fabric inventory callback. The process halted immediately after vanilla moved the "
                    "matching player's old .dat to .dat_old, while the callback save remained in its UUID-prefixed "
                    "temporary file and the WAL was pending. A fresh runtime restarted the same world and recovered "
                    "Glass plus the empty inventory for the same identity. This proves this named process-halt "
                    "boundary only; it does not prove power-loss durability, arbitrary Mod/Create compatibility, or M3 Exit."
                )
            elif online_durable_inventory_callback_and_reload:
                scope = (
                    "one licensed Prism Minecraft 1.20.1 client broke Glass through the real client. The matching "
                    "Fabric inventory callback created one Diamond in slot zero; Java forced and read back playerdata, "
                    "Rust required that proof before the world durable receipt released packets, and a fresh runtime "
                    "reloaded Air plus the exact saved Diamond for the same licensed identity. This bounded run does "
                    "not prove arbitrary Mod/Create compatibility or M3 Exit."
                )
            elif online_fabric_callback_after_write_crash:
                scope = (
                    "one licensed Prism Minecraft 1.20.1 client authenticated through Valence Online and broke the "
                    "fixture Glass block through the actual Minecraft window. The same authenticated player was "
                    "bound to Fabric's registered PlayerBlockBreakEvents.AFTER callback; Rust forced the action "
                    "intent and authorized the Vanilla Glass-to-Air write plus the callback Air-to-Gold write. "
                    "The runtime halted with exit 84 immediately after the Gold setter returned, before region "
                    "force, durable receipt, or packet-gate release. A fresh runtime restarted the same saved world, "
                    "reauthenticated the same licensed identity, and read the exact original Glass with write=false. "
                    "This proves this named recovery boundary only; the exact target block is not visually correlated, "
                    "and the run does not prove arbitrary Mod/Create compatibility or M3 Exit."
                )
            elif online_inventory_callback_and_reload:
                scope = ONLINE_INVENTORY_CALLBACK_SCOPE
            elif online_fabric_callback_profile:
                scope = (
                    "one licensed Prism Minecraft 1.20.1 client authenticated through Valence Online, "
                    "then used the real Minecraft window to break the fixture Glass block. Fabric's "
                    "registered PlayerBlockBreakEvents.AFTER callback changed the exact Rust-authorized "
                    "Glass-to-Gold result; the callback player/world identity, one-shot Rust callback "
                    "write permit, durable intent, region and participant force/readback, and release of "
                    "the packet gate after the durable receipt were correlated on the same action. A fresh "
                    "runtime restarted the same saved world, reauthenticated the same licensed identity, "
                    "and proved loaded Gold at the exact position with write=false. The screenshot verdict "
                    "remains REQUIRED. This bounded run does not prove arbitrary Mod/Create compatibility "
                    "or M3 Exit."
                )
            elif online_unknown_callback_handoff:
                scope = (
                    "one licensed Prism Minecraft 1.20.1 client authenticated through Valence Online performed "
                    "a Rust-durable Glass-to-Air action. A separately loaded probe Mod, whose callback had no "
                    "Rust write permit, later called the ordinary ServerWorld.setBlockState setter from "
                    "ServerTickEvents.END_SERVER_TICK on that exact Rust-tracked cell. The successful profile "
                    "persisted and read back Java ownership before setting Gold, then restarted the same world "
                    "and verified Gold with the same licensed identity. The failure profile injected a committed-"
                    "receipt mismatch into the successfully decoded in-memory participant readback immediately "
                    "before the production exact comparison, then verified the setter was rejected and Air survived "
                    "restart. This bounded "
                    "proof covers this one callback, setter, and handoff failure boundary; it does not prove "
                    "arbitrary Mod/Create compatibility, ordinary Hybrid, or M3 Exit."
                )
            elif durable_online_action_profile:
                scope = (
                    "one licensed Prism Minecraft 1.20.1 client authenticated through Valence Online, "
                    "then used the real Minecraft window to break the fixture Glass block. The selected "
                    "licensed UUID matched Rust authentication, the Rust block receipt, and the exact Java "
                    "player/world projection; Rust persisted the pre-mutation intent, forced and read back "
                    "the exact participant and region state, then released the packet gate only after a "
                    "matching durable receipt. "
                    + (
                        "A second runtime restarted the same saved world, reauthenticated the same licensed "
                        "Prism identity, and proved loaded Air at the exact action position with write=false; "
                        "the server sent that saved state to the player. The screenshot verdict remains REQUIRED "
                        "and does not visually verify the target block. This bounded run does not prove arbitrary "
                        "Mod/Create compatibility or M3 Exit."
                        if online_durable_action_reload
                        else "The client screenshot verdict remains REQUIRED. This bounded run does not prove "
                        "same-world restart/reload, arbitrary Mod/Create compatibility, or M3 Exit."
                    )
                )
            elif args.online_auth_player_action:
                scope = (
                    "one licensed Prism Minecraft 1.20.1 client authenticated through Valence Online, "
                    "then used the real Minecraft window to break the fixture Glass block. The selected "
                    "licensed UUID matched Rust authentication, the Rust block receipt, and the exact Java "
                    "player/world projection; the Rust listener was loopback-only and Java remained the "
                    "sole physical world writer. The automated screenshot verdict remains REQUIRED. This "
                    "bounded run does not prove same-world restart/reload for the online identity, general "
                    "Hybrid, arbitrary Mod/Create compatibility, or M3 Exit."
                )
            else:
                scope = (
                    "one licensed Prism Minecraft 1.20.1 client authenticated through Valence Online on a "
                    "loopback-only M3 Rust transport; the exact authenticated UUID/username was admitted as "
                    "the Java ServerPlayerEntity, Rust and Java tick grants/ACKs matched, and both session "
                    "sides closed cleanly. The client screenshot was captured, but rendered-world acceptance "
                    "remains pending manual visual review. This proves one online-authenticated transport/session "
                    "path only, not world mutation, direct Java login authentication, arbitrary Mod compatibility, or M3 Exit."
                )
            scope += (
                " The isolated Java server's immutable properties and live listener were verified with "
                "online-mode=true and auxiliary listeners disabled. The Prism client authenticated through "
                "Valence Online; this run does not exercise a direct Java ServerLoginNetworkHandler/Mojang "
                "login handshake."
            )
            if partial_vanilla_temp_injection is not None:
                scope += (
                    " After the real action process halted, the harness created and forced a three-byte, "
                    "incomplete UUID-prefixed vanilla temporary beside the intact canonical playerdata .dat "
                    "before launching recovery. This is a post-halt filesystem-state injection, not a claim "
                    "that Minecraft itself was halted during its write call."
                )
            report = {
                "schema": 1,
                **({"sourceRevision": source_revision} if source_revision is not None else {}),
                "runtimeCommand": (
                    "--m3-player-action-online-durable-fabric-callback-after-write-crash-smoke"
                    if online_fabric_callback_after_write_crash
                    else "--m3-player-action-online-durable-inventory-callback-after-vanilla-playerdata-backup-crash-smoke"
                    if online_durable_inventory_callback_after_vanilla_backup_crash
                    else "--m3-player-action-online-durable-inventory-callback-after-playerdata-force-crash-smoke"
                    if online_durable_inventory_callback_after_playerdata_force_crash
                    else "--m3-player-inventory-callback-online-smoke"
                    if online_inventory_callback_and_reload
                    else "--m3-player-action-online-durable-fabric-callback-smoke"
                    if online_fabric_callback_profile
                    else "--m3-player-action-online-durable-smoke"
                    if online_unknown_callback_handoff
                    else "--m3-player-action-online-durable-smoke"
                    if durable_online_action_profile
                    else "--m3-player-action-online-smoke"
                    if args.online_auth_player_action
                    else "--m3-player-session-online"
                ),
                "sameWorldReloadCommand": (
                    "--m3-player-action-online-glass-smoke-reload"
                    if online_fabric_callback_after_write_crash
                    else "--m3-player-inventory-callback-online-smoke-reload"
                    if online_inventory_callback_and_reload
                    else "--m3-player-action-online-gold-smoke-reload"
                    if online_fabric_callback_and_reload
                    else "--m3-player-action-online-gold-durable-recovery-smoke-reload"
                    if online_unknown_callback_handoff and unknown_callback_handoff_failure is None
                    else "--m3-player-action-online-air-durable-recovery-smoke-reload"
                    if online_unknown_callback_handoff
                    else "--m3-player-action-online-smoke-reload"
                    if online_unknown_callback_handoff
                    else "--m3-player-action-online-smoke-reload"
                    if online_durable_action_reload
                    else None
                ),
                "serverSource": str(source),
                "fixture": str(fixture),
                "world": {"id": world_id, "level": level},
                "minecraftVersion": "1.20.1",
                "fabricLoaderVersion": "0.19.5",
                "rustBind": f"127.0.0.1:{rust_port}",
                "javaServerBind": f"127.0.0.1:{java_port}",
                "javaServerPropertiesSha256": java_server_properties_sha256,
                **m3_java_server_listener_evidence(
                    bind=f"127.0.0.1:{java_port}",
                    properties_sha256=java_server_properties_sha256,
                    online_mode=online_auth_profile,
                ),
                "rustAuthenticatedPlayerSession": auth_evidence,
                "rustAuthorizedWorldAction": action_evidence,
                "unknownCallbackWorldHandoff": unknown_callback_handoff_evidence,
                "vanillaPlayerDataBackupCrashBaseline": vanilla_playerdata_backup_baseline,
                "recoveryInputFilesystemInjection": partial_vanilla_temp_injection,
                "runtimeExitCode": status,
                "sameWorldReload": same_world_reload_evidence,
                "logs": {
                    "runtime": {
                        "path": runtime_log.name,
                        "bytes": runtime_log.stat().st_size,
                        "sha256": sha256(runtime_log),
                    },
                    "clientHarness": {
                        "path": client_log.name,
                        "bytes": client_log.stat().st_size,
                        "sha256": sha256(client_log),
                    },
                    "realClientReport": {
                        "path": client_report_path.name,
                        "bytes": client_report_path.stat().st_size,
                        "sha256": sha256(client_report_path),
                    },
                "realClientLog": retained_client_log,
                    **same_world_reload_logs,
                },
                "buildLogs": None if args.skip_build else {
                    "gradle": {"path": gradle_log.name, "bytes": gradle_log.stat().st_size, "sha256": sha256(gradle_log)},
                    "cargo": {"path": cargo_log.name, "bytes": cargo_log.stat().st_size, "sha256": sha256(cargo_log)},
                },
                "runtimeArtifacts": runtime_artifacts,
                "scope": scope,
            }
            report_path = evidence / "result.json"
            report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
            result_marker = (
                "M3_ONLINE_AUTHENTICATED_CALLBACK_AFTER_WRITE_CRASH_AND_GLASS_RECOVERY_OK"
                if online_fabric_callback_after_write_crash
                else "M3_ONLINE_AUTHENTICATED_UNKNOWN_CALLBACK_HANDOFF_AND_RELOAD_OK"
                if online_unknown_callback_handoff
                else "M3_ONLINE_AUTHENTICATED_PLAYER_INVENTORY_CALLBACK_AND_RELOAD_OK"
                if online_inventory_callback_and_reload
                else
                "M3_ONLINE_AUTHENTICATED_DURABLE_FABRIC_CALLBACK_AND_RELOAD_OK"
                if online_fabric_callback_profile
                else
                "M3_ONLINE_AUTHENTICATED_DURABLE_PLAYER_ACTION_AND_RELOAD_OK"
                if online_durable_action_reload
                else
                "M3_ONLINE_AUTHENTICATED_DURABLE_PLAYER_ACTION_OK"
                if durable_online_action_profile
                else "M3_ONLINE_AUTHENTICATED_PLAYER_ACTION_OK"
                if args.online_auth_player_action
                else "M3_ONLINE_AUTHENTICATED_PLAYER_SESSION_OK"
            )
            print(f"{result_marker} report={report_path} sha256={sha256(report_path)}")
            return

        client_command = [
            sys.executable,
            str(REPOSITORY / "scripts" / "phase1-smoke.py"),
            "--host",
            "127.0.0.1",
            "--port",
            str(rust_port),
            "--timeout",
            str(
                M3_LIVE_TICK_SAVE_DELAY_CLIENT_TIMEOUT_SECONDS
                if live_tick_save_delay_profile
                else 90
            ),
            "--username",
            "M3Installed",
            "--allow-variable-spawn",
            "--allow-uncompressed",
            "--fabric-server-budget",
        ]
        inventory_packet_ids = None
        live_tick_save_delay_run = None
        concurrent_action_pair_evidence = None
        if inventory_probe_profile:
            mod_loaded = [
                line for line in read_recent(runtime_log).splitlines()
                if line.startswith(INVENTORY_CALLBACK_MOD_LOADED)
            ]
            mod_match = re.search(r"item_id=(\d+) inventory_packet_id=(\d+)", mod_loaded[0]) if len(mod_loaded) == 1 else None
            if mod_match is None:
                raise RuntimeError("independent M3 inventory probe Mod did not report its exact item and packet IDs")
            inventory_packet_ids = (int(mod_match.group(2)), int(mod_match.group(1)))
        if action_profile:
            client_command.extend(("--m3-break-block", "auto", "--m3-break-block-state-id", "auto"))
            if player_action_dimension != "minecraft:overworld":
                client_command.extend(("--m3-player-action-dimension", player_action_dimension))
            if dimension_travel_durable_action_profile:
                if (
                    action_client_report is None
                    or dimension_travel_action_ready_file is None
                    or dimension_travel_action_release_file is None
                ):
                    raise RuntimeError("dimension-travel action profile did not reserve its headless barriers")
                client_command.extend((
                    "--expect-respawn-dimensions",
                    "minecraft:the_nether",
                    "minecraft:the_end",
                    "--report",
                    str(action_client_report),
                    "--m3-break-ready-file",
                    str(dimension_travel_action_ready_file),
                    "--m3-break-release-file",
                    str(dimension_travel_action_release_file),
                ))
            if offline_durable_sequential_cross_target_profile:
                client_command.append("--m3-break-second-block-forward")
            if player_break_callback_fallback_profile:
                if callback_fallback_ready_file is None:
                    raise RuntimeError("callback fallback did not reserve its second-action barrier")
                client_command.extend((
                    "--m3-break-second-action-wait-file",
                    str(callback_fallback_ready_file),
                ))
            if player_break_callback_fallback_replan_profile:
                if (
                    callback_fallback_ready_file is None
                    or callback_fallback_replan_client_ready_file is None
                    or callback_fallback_replan_client_release_file is None
                    or callback_fallback_replan_request_file is None
                    or action_client_report is None
                ):
                    raise RuntimeError("callback replan did not reserve its bounded barrier artifacts")
                client_command.extend((
                    "--m3-break-second-action-wait-file",
                    str(callback_fallback_ready_file),
                    "--m3-break-second-action-wait-for-replan",
                    "--m3-break-second-action-stop-ready-file",
                    str(callback_fallback_replan_client_ready_file),
                    "--m3-break-second-action-stop-release-file",
                    str(callback_fallback_replan_client_release_file),
                    "--report",
                    str(action_client_report),
                ))
            if player_break_callback_fallback_profile:
                if action_client_report is None:
                    raise RuntimeError("callback fallback profile did not reserve its Protocol 763 report")
                client_command.extend(("--report", str(action_client_report)))
            if offline_durable_java_fallback_profile:
                client_command.append("--m3-break-same-block-after-java-update")
                client_command.extend(("--m3-select-hotbar-slot", "0"))
            if offline_durable_java_fallback_after_write_crash_profile:
                if action_client_report is None:
                    raise RuntimeError("Java-fallback crash profile did not reserve its Protocol 763 client report")
                client_command.extend((
                    "--m3-break-fallback-second-action-allow-abrupt-disconnect",
                    "--report",
                    str(action_client_report),
                ))
            if duplicate_start_failure_profile:
                if action_client_report is None:
                    raise RuntimeError("duplicate-start profile did not reserve its Protocol 763 client report")
                client_command.extend((
                    "--m3-break-reject-duplicate-start",
                    "--report",
                    str(action_client_report),
                ))
            if late_callback_write_fence_profile:
                if action_client_report is None:
                    raise RuntimeError("late-callback profile did not reserve its Protocol 763 client report")
                client_command.extend((
                    "--m3-break-allow-abrupt-disconnect",
                    "--report",
                    str(action_client_report),
                ))
            if offline_durable_receipt_failure_profile:
                if action_client_report is None:
                    raise RuntimeError("offline playerdata force-boundary profile did not reserve its client report")
                client_command.extend((
                    "--m3-break-allow-abrupt-disconnect",
                    "--report",
                    str(action_client_report),
                ))
            elif offline_playerdata_close_deferral_profile:
                if action_client_report is None:
                    raise RuntimeError("close-deferral profile did not reserve its client report")
                client_command.extend((
                    "--m3-break-disconnect-after-stop-ms",
                    "250",
                    "--report",
                    str(action_client_report),
                ))
            if inventory_callback_profile:
                if not offline_playerdata_close_deferral_profile:
                    client_command.extend((
                        "--expect-inventory-packet-id", str(inventory_packet_ids[0]),
                        "--expect-inventory-item-id", str(inventory_packet_ids[1]),
                        "--expect-inventory-item-count", "1",
                        "--expect-inventory-after-m3-break",
                    ))
                if live_tick_save_delay_profile:
                    client_command.extend(("--report", str(action_client_report)))
        else:
            if player_session_dimension_travel_profile:
                if action_client_report is None:
                    raise RuntimeError("dimension-travel profile did not reserve its Protocol 763 client report")
                client_command.extend((
                    "--expect-respawn-dimensions",
                    "minecraft:the_nether",
                    "minecraft:the_end",
                    "--hold-open-seconds",
                    "4",
                    "--report",
                    str(action_client_report),
                ))
            else:
                client_command.extend(("--hold-open-seconds", "2"))
        if concurrent_action_start_promotion_profile or concurrent_action_durable_receipt_promotion_profile:
            concurrent_action_pair_evidence = run_concurrent_action_start_promotion_pair(
                base_command=client_command,
                runtime_process=process,
                runtime_log=runtime_log,
                environment=environment,
                evidence=evidence,
                combined_log=client_log,
                expected_inventory_packet_id=inventory_packet_ids[0],
                expected_inventory_item_id=inventory_packet_ids[1],
                expected_initial_state_id=concurrent_action_start_baseline["stateId"],
                owner_completion=(
                    "durable-receipt"
                    if concurrent_action_durable_receipt_promotion_profile
                    else "abort"
                ),
            )
        elif concurrent_action_start_timeout_profile:
            concurrent_action_pair_evidence = run_concurrent_action_start_pair(
                base_command=client_command,
                runtime_process=process,
                runtime_log=runtime_log,
                environment=environment,
                evidence=evidence,
                combined_log=client_log,
            )
        elif live_tick_save_delay_profile:
            live_tick_save_delay_run = run_client_during_live_tick_region_write_delay(
                client_command,
                environment,
                client_log,
                process,
                runtime_log,
            )
        elif dimension_travel_durable_action_profile:
            run_protocol_client_after_durable_baseline(
                client_command,
                environment,
                client_log,
                process,
                runtime_log,
                ready_file=dimension_travel_action_ready_file,
                release_file=dimension_travel_action_release_file,
            )
        elif player_break_callback_fallback_replan_profile:
            run_protocol_client_with_callback_replan_barrier(
                client_command,
                environment,
                client_log,
                process,
                runtime_log,
                client_ready_file=callback_fallback_replan_client_ready_file,
                callback_registration_request_file=callback_fallback_replan_request_file,
                stop_release_file=callback_fallback_replan_client_release_file,
            )
        else:
            with client_log.open("wb") as log:
                subprocess.run(
                    client_command,
                    cwd=REPOSITORY,
                    env=environment,
                    stdout=log,
                    stderr=subprocess.STDOUT,
                    check=True,
                    timeout=120,
                )

        reconnect_client_log = None
        reconnect_client_output = None
        reconnect_client_report = None
        reconnect_chunk_state = None
        if reconnect_profile:
            action_position = player_action_position_from_client_output(
                client_log.read_text(encoding="utf-8", errors="replace")
            )
            wait_for_markers(
                process,
                runtime_log,
                ["RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1 "],
                timeout=120,
            )
            reconnect_client_log = evidence / "reconnect-client.log"
            reconnect_client_report = evidence / "reconnect-client-report.json"
            reconnect_command = [
                sys.executable,
                str(REPOSITORY / "scripts" / "phase1-smoke.py"),
                "--host",
                "127.0.0.1",
                "--port",
                str(rust_port),
                "--timeout",
                "90",
                "--username",
                "M3Installed",
                "--allow-variable-spawn",
                "--allow-uncompressed",
                "--fabric-server-budget",
                "--expect-block-update",
                "auto",
                "--hold-open-seconds",
                "2",
                "--report",
                str(reconnect_client_report),
                "--expect-block-in-chunk",
                f"{action_position[0]},{action_position[1]},{action_position[2]}:0",
            ]
            with reconnect_client_log.open("wb") as log:
                subprocess.run(
                    reconnect_command,
                    cwd=REPOSITORY,
                    env=environment,
                    stdout=log,
                    stderr=subprocess.STDOUT,
                    check=True,
                    timeout=120,
                )
            reconnect_client_output = reconnect_client_log.read_text(encoding="utf-8", errors="replace")
            reconnect_chunk_state = target_chunk_block_state(
                json.loads(reconnect_client_report.read_text(encoding="utf-8")),
                action_position,
                0,
                "same-server reconnect",
            )

        status = process.wait(timeout=300)
        if not terminate_profile_runtime_group(process):
            raise TimeoutError(f"installed M3 runtime process group PGID={process.pid} did not stop after SIGKILL")
        expected_status = (
            1 if fail_closed_action_profile
            else 89 if offline_durable_java_fallback_after_write_crash_profile
            else 86 if offline_durable_inventory_callback_after_playerdata_force_crash
            else 0
        )
        if status != expected_status:
            raise RuntimeError(
                f"installed M3 runtime exited with {status}, expected {expected_status}:\n"
                f"{read_recent(runtime_log)}"
            )
        if live_tick_save_delay_profile:
            for name, original_value in region_write_delay_original_environment.items():
                if original_value is None:
                    environment.pop(name, None)
                else:
                    environment[name] = original_value
        output = runtime_log.read_text(encoding="utf-8", errors="replace")
        client_output = client_log.read_text(encoding="utf-8", errors="replace")
        if duplicate_start_failure_profile or concurrent_action_start_timeout_profile:
            if concurrent_action_start_timeout_profile:
                verify_concurrent_action_start_timeout_fail_closed(
                    output,
                    client_output,
                    concurrent_action_pair_evidence,
                )
            else:
                verify_duplicate_start_fail_closed_action(output, client_output)
            if any(
                marker in output
                for marker in (
                    SESSION_COMPLETE,
                    PROFILE_COMPLETE,
                    "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED",
                    *PLAYER_ACTION_DURABLE_ACCEPTANCE_MARKERS,
                )
            ):
                raise RuntimeError("rejected player-action START crossed an action receipt or graceful completion")
        elif late_callback_write_fence_profile:
            # The detailed late-callback verifier below distinguishes a forced
            # pre-write intent from an accepted durable receipt.
            pass
        elif player_break_callback_fallback_profile or player_break_callback_fallback_replan_profile:
            if _marker_lines(output, "RS_FABRIC_M3_PENDING_RUST_WORLD_CELL_WRITE_DENIED "):
                raise RuntimeError("callback fallback still rejected a Java-owned world write")
            for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED"):
                if marker not in output:
                    raise RuntimeError(f"callback fallback did not complete its runtime evidence: {marker}")
        elif offline_durable_java_fallback_after_write_crash_profile:
            crash_rows = _marker_lines(
                output, "RS_FABRIC_M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_HALT "
            )
            if len(crash_rows) != 1 or any(
                marker in output
                for marker in (
                    SESSION_COMPLETE,
                    PROFILE_COMPLETE,
                    "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED",
                )
            ):
                raise RuntimeError(
                    "fallback setter crash must occur exactly once before graceful session or runtime completion"
                )
        elif offline_durable_receipt_failure_profile:
            if offline_durable_inventory_callback_after_playerdata_force_crash:
                for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED"):
                    if marker in output:
                        raise RuntimeError(
                            f"intentional playerdata-force halt crossed graceful completion marker {marker}"
                        )
            elif offline_region_force_failure_profile:
                if (
                    len(_marker_lines(output, "RS_FABRIC_M3_REGION_FORCE_FAILURE_EXPECTED ")) != 1
                    or any(
                        marker in output
                        for marker in (
                            SESSION_COMPLETE,
                            PROFILE_COMPLETE,
                            WORLD_DURABLE_RECEIPT,
                            WORLD_COMMIT_DURABLE_ACCEPTED,
                            WORLD_DURABLE_RECEIPT_SCOPE,
                            PLAYER_ACTION_DURABILITY_GATE_RELEASED,
                            PLAYER_ACTION_RECEIPTS_ACCEPTED,
                        )
                    )
                ):
                    raise RuntimeError(
                        "region force failure must stop after one withheld action receipt before session or packet-gate release"
                    )
            elif offline_participant_force_failure_profile:
                if (
                    len(_marker_lines(output, "RS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED ")) != 1
                    or any(
                        marker in output
                        for marker in (
                            SESSION_COMPLETE,
                            PROFILE_COMPLETE,
                            WORLD_DURABLE_RECEIPT,
                            WORLD_COMMIT_DURABLE_ACCEPTED,
                            WORLD_DURABLE_RECEIPT_SCOPE,
                            PLAYER_ACTION_DURABILITY_GATE_RELEASED,
                            PLAYER_ACTION_RECEIPTS_ACCEPTED,
                        )
                    )
                ):
                    raise RuntimeError(
                        "participant force failure must stop after one withheld action receipt before session or packet-gate release"
                    )
            elif not _marker_lines(output, "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED "):
                raise RuntimeError("playerdata force-failure run did not report the failed exact readback")
        else:
            for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED"):
                if marker not in output:
                    raise RuntimeError(f"runtime evidence is missing {marker}:\n{output[-16000:]}")
        if "LOGIN_AND_CHUNKS_OK" not in client_output:
            raise RuntimeError(
                "Protocol 763 client did not complete login and chunk receipt:\n"
                f"{client_output[-8000:]}"
            )
        if action_profile:
            expected_client_action_marker = (
                "M3_PLAYER_BLOCK_BREAK_CLIENT_DISCONNECT_AFTER_STOP"
                if offline_playerdata_close_deferral_profile
                else "M3_PLAYER_BLOCK_BREAK_OVERLAP_FAIL_CLOSED_BEFORE_STOP"
                if concurrent_action_start_timeout_profile
                else "M3_PLAYER_BLOCK_BREAK_DUPLICATE_START_REJECTED"
                if duplicate_start_failure_profile
                else "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT"
                if late_callback_write_fence_profile
                else "M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_CRASHED"
                if offline_durable_java_fallback_after_write_crash_profile
                else "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT"
                if offline_durable_receipt_failure_profile
                else "M3_PLAYER_BLOCK_BREAK_OK"
            )
            if expected_client_action_marker not in client_output:
                raise RuntimeError(
                    f"Protocol 763 client did not complete expected action marker {expected_client_action_marker}:\n"
                    f"{client_output[-8000:]}"
                )
            if (
                not offline_durable_receipt_failure_profile
                and not offline_durable_java_fallback_after_write_crash_profile
                and not fail_closed_action_profile
                and (
                (
                    "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count=2 required=2"
                    if offline_durable_two_action_profile
                    else PLAYER_ACTION_RECEIPTS_ACCEPTED
                ) not in output
                or PLAYER_ACTION_WORLD_SNAPSHOT not in output
                or (
                    "action_receipt=v4:" not in output
                    if player_break_callback_fallback_any_profile
                    else "action_receipt=v1:" not in output
                )
                or "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED " not in output
                or "RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE " not in output
                or (inventory_callback_profile and INVENTORY_CALLBACK_COMMITTED not in output)
                )
            ):
                raise RuntimeError(
                    "the Rust action transaction, exact Java world snapshot, and receipt were not all accepted:\n"
                    f"{output[-16000:]}"
                )
        elif "M3_CLIENT_HOLD_OPEN_COMPLETE" not in client_output:
            raise RuntimeError(
                "Protocol 763 client did not complete its hold-open verification:\n"
                f"{client_output[-8000:]}"
            )
        dimension_travel_evidence = None
        if player_session_dimension_travel_profile:
            if action_client_report is None or not action_client_report.is_file():
                raise RuntimeError("dimension-travel run did not retain its Protocol 763 client report")
            dimension_travel_evidence = verify_m3_dimension_travel_session(
                output,
                client_output,
                json.loads(action_client_report.read_text(encoding="utf-8")),
                durable_end_action=dimension_travel_durable_action_profile,
            )
        if "marker_prepared=false marker_registered=false owner=java" not in output:
            raise RuntimeError("installed profile did not prove marker-free Java world ownership")
        java_listener_lines = [
            line for line in output.splitlines() if line.startswith(JAVA_LISTENER_VERIFIED)
        ]
        snapshot_lines = [
            line for line in output.splitlines() if line.startswith(SERVER_PROPERTIES_SNAPSHOT_APPLIED)
        ]
        minecraft_bind_lines = [
            line for line in output.splitlines() if "Starting Minecraft server on " in line
        ]
        expected_java_bind = f"127.0.0.1:{java_port}"
        expected_properties_sha256 = java_server_properties_sha256
        if len(snapshot_lines) != 1 or (
            f"sha256={expected_properties_sha256}" not in snapshot_lines[0]
        ):
            raise RuntimeError(
                "Minecraft did not load the exact immutable server.properties snapshot before binding"
            )
        if len(minecraft_bind_lines) != 1 or expected_java_bind not in minecraft_bind_lines[0]:
            raise RuntimeError(
                "Minecraft did not emit exactly one startup bind line for the expected loopback endpoint"
            )
        if output.index(snapshot_lines[0]) >= output.index(minecraft_bind_lines[0]):
            raise RuntimeError(
                "the immutable server.properties snapshot was not applied before Minecraft's listener bind"
            )
        if len(java_listener_lines) == 1 and output.index(minecraft_bind_lines[0]) >= output.index(
            java_listener_lines[0]
        ):
            raise RuntimeError("Minecraft listener bind verification was not emitted after startup")
        verify_m3_java_listener(
            output,
            properties_sha256=expected_properties_sha256,
            java_port=java_port,
            online_mode=online_auth_profile,
        )
        if duplicate_start_failure_profile or concurrent_action_start_timeout_profile:
            fail_closed_world_identity = verify_m3_fail_closed_java_world_authority(
                output,
                label=(
                    "concurrent START fail-closed action"
                    if concurrent_action_start_timeout_profile
                    else "duplicate-START fail-closed action"
                ),
                expected_sessions=2 if concurrent_action_start_timeout_profile else 1,
                expected_action_intents=1,
            )
            world_domain_ownership = fail_closed_world_identity["ownership"]
        elif late_callback_write_fence_profile:
            failed_world_id, failed_world_name = installed_world_identity(output, "late-callback failure")
            world_domain_ownership = verify_m3_world_domain_ownership(
                output,
                label="late-callback interrupted world tick",
                interrupted_action_failure=True,
            )
            fail_closed_world_identity = {
                "worldId": failed_world_id,
                "worldName": failed_world_name,
                "ownership": world_domain_ownership,
            }
        elif (
            offline_durable_receipt_failure_profile
            or offline_durable_java_fallback_after_write_crash_profile
            or player_break_callback_fallback_any_profile
        ):
            owner_rows = _marker_lines(
                output, "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY "
            )
            owner_match = re.fullmatch(
                r"RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY world_id=([^ ]+) level=([^ ]+) "
                r"marker_prepared=false marker_registered=false owner=java world_time_owner=rust",
                owner_rows[0] if len(owner_rows) == 1 else "",
            )
            if owner_match is None:
                raise RuntimeError(
                    "injected-failure profile did not start under one Java world owner and Rust time owner"
                )
            world_domain_ownership = {
                "worldAuthority": "java",
                "worldTimeAuthority": "rust",
                "ticks": None,
                "verifiedAt": "installed-server-startup-before-player-action",
            }
        else:
            world_domain_ownership = verify_m3_world_domain_ownership(
                output,
                label="installed runtime",
                active_player_dimension=player_action_dimension,
                dimension_travel_activity=(
                    dimension_travel_evidence["worldActivity"]
                    if dimension_travel_evidence is not None
                    else None
                ),
            )
        if (
            not offline_durable_receipt_failure_profile
            and not offline_durable_java_fallback_after_write_crash_profile
            and not fail_closed_action_profile
            and (
            "All dimensions are saved" not in output
            or "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE" not in output
            )
        ):
            raise RuntimeError("installed server did not save all dimensions and finish its stop callback")
        tick_summary = re.search(
            r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
            r"rust_grants=(\d+) java_acks=(\d+) failure=None",
            output,
        )
        if (
            offline_durable_receipt_failure_profile
            or offline_durable_java_fallback_after_write_crash_profile
            or fail_closed_action_profile
        ):
            if tick_summary is not None:
                raise RuntimeError("failed player-action profile unexpectedly emitted a graceful tick summary")
        elif tick_summary is None or tick_summary.group(1) != tick_summary.group(2):
            raise RuntimeError("installed runtime did not finish with matching Rust grants and Java ACKs")
        completed_sessions = [
            line for line in output.splitlines() if line.startswith(SESSION_COMPLETE)
        ]
        expected_completed_sessions = (
            0
            if offline_durable_receipt_failure_profile
            or offline_durable_java_fallback_after_write_crash_profile
            or fail_closed_action_profile
            else 2
            if reconnect_profile
            or concurrent_action_start_promotion_profile
            or concurrent_action_durable_receipt_promotion_profile
            else 1
        )
        if len(completed_sessions) != expected_completed_sessions or any(
            "rust_disconnect=true java_close=true" not in line for line in completed_sessions
        ):
            raise RuntimeError(
                f"installed runtime did not close exactly {expected_completed_sessions} complete Rust/Java player sessions"
            )
        observer_report_lines = [
            line for line in output.splitlines() if line.startswith(OBSERVER_REPORT_RESERVED)
        ]
        if len(observer_report_lines) != 1:
            raise RuntimeError("runtime did not reserve exactly one observer report path")
        observer_report_source = Path(observer_report_lines[0][len(OBSERVER_REPORT_RESERVED) :])
        observer_requirements = {
            "schemaVersion": 1,
            "capturePoint": "class-definition-input",
            "probeClass": "net/minecraft/server/MinecraftServer",
            "probeMarkerObserved": True,
            "inFlightClassObservationCount": 0,
            "droppedClassCount": 0,
            "oversizedClassFileCount": 0,
            "mixinMethodObservationsComplete": True,
        }
        observer_report = None
        observer_data = None
        observer_report_missing_reason = None
        if not observer_report_source.is_file() and (
            offline_durable_inventory_callback_after_playerdata_force_crash
            or offline_durable_java_fallback_after_write_crash_profile
        ):
            observer_report_missing_reason = (
                "intentional-Runtime.halt-bypassed-observer-shutdown-flush"
            )
        elif not observer_report_source.is_file():
            raise RuntimeError(f"M3 observer did not publish its report: {observer_report_source}")
        else:
            observer_report = evidence / "observer-report.json"
            shutil.copy2(observer_report_source, observer_report)
            observer_data = json.loads(observer_report.read_text(encoding="utf-8"))
            mismatched_observer_fields = {
                key: (observer_data.get(key), expected)
                for key, expected in observer_requirements.items()
                if observer_data.get(key) != expected
            }
            if mismatched_observer_fields or observer_data.get("capturedClassCount", 0) <= 0:
                raise RuntimeError(
                    f"post-Mixin observer report is incomplete: {mismatched_observer_fields}; "
                    f"capturedClassCount={observer_data.get('capturedClassCount')}"
                )

        action_evidence = None
        reconnect_evidence = None
        reload_evidence = None
        live_tick_save_delay_evidence = None
        if action_profile:
            if concurrent_action_start_timeout_profile:
                action_evidence = verify_concurrent_action_start_timeout_fail_closed(
                    output,
                    client_output,
                    concurrent_action_pair_evidence,
                )
            elif duplicate_start_failure_profile:
                if action_client_report is None or not action_client_report.is_file():
                    raise RuntimeError("duplicate-start profile did not retain its Protocol 763 client report")
                client_report_data = json.loads(action_client_report.read_text(encoding="utf-8"))
                action_evidence = verify_duplicate_start_fail_closed_action(output, client_output)
                action_evidence["clientReport"] = verify_duplicate_start_client_report(
                    client_report_data,
                    action_evidence,
                )
            elif late_callback_write_fence_profile:
                if action_client_report is None or not action_client_report.is_file():
                    raise RuntimeError("late-callback profile did not retain its Protocol 763 client report")
                action_evidence = verify_late_callback_write_fence_action(
                    output,
                    client_output,
                    json.loads(action_client_report.read_text(encoding="utf-8")),
                )
            elif player_break_callback_fallback_any_profile:
                if action_client_report is None or not action_client_report.is_file():
                    raise RuntimeError("callback fallback did not retain its Protocol 763 client report")
                action_evidence = verify_player_break_callback_fallback(
                    output,
                    client_output,
                    json.loads(action_client_report.read_text(encoding="utf-8")),
                    replanned=player_break_callback_fallback_replan_profile,
                )
            elif offline_durable_receipt_failure_profile:
                if action_client_report is None or not action_client_report.is_file():
                    raise RuntimeError("offline playerdata crash did not retain its Protocol 763 action report")
                action_evidence = verify_offline_playerdata_force_boundary_action_identity(
                    output,
                    client_output,
                    force_failure=offline_durable_inventory_callback_playerdata_file_force_failure,
                    receipt_rejection=offline_durable_inventory_callback_playerdata_receipt_rejection,
                    region_force_failure_boundary=(
                        region_force_failure_boundary if offline_region_force_failure_profile else None
                    ),
                    participant_force_failure_boundary=(
                        participant_force_failure_boundary if offline_participant_force_failure_profile else None
                    ),
                )
                action_evidence = verify_offline_playerdata_force_before_region_crash(
                    output,
                    action_evidence,
                    force_failure=offline_durable_inventory_callback_playerdata_file_force_failure,
                    receipt_rejection=offline_durable_inventory_callback_playerdata_receipt_rejection,
                    region_force_failure_boundary=(
                        region_force_failure_boundary if offline_region_force_failure_profile else None
                    ),
                    participant_force_failure_boundary=(
                        participant_force_failure_boundary if offline_participant_force_failure_profile else None
                    ),
                    process_exit_code=status,
                )
                action_client_report_data = json.loads(
                    action_client_report.read_text(encoding="utf-8")
                )
                action_evidence["clientDisconnect"].update(
                    verify_offline_durable_inventory_crash_client_report(
                        action_client_report_data,
                        action_evidence,
                    )
                )
            elif offline_playerdata_close_deferral_profile:
                if action_client_report is None or not action_client_report.is_file():
                    raise RuntimeError("close-deferral run did not retain its Protocol 763 action report")
                action_evidence = verify_offline_playerdata_close_deferral_action_identity(
                    output, client_output
                )
                action_client_report_data = json.loads(
                    action_client_report.read_text(encoding="utf-8")
                )
                action_evidence["clientDisconnect"].update(
                    verify_offline_durable_inventory_crash_client_report(
                        action_client_report_data,
                        action_evidence,
                        client_initiated_disconnect=True,
                    )
                )
            elif offline_durable_java_fallback_after_write_crash_profile:
                if action_client_report is None or not action_client_report.is_file():
                    raise RuntimeError("Java-fallback crash did not retain its Protocol 763 action report")
                action_evidence = verify_offline_java_fallback_after_write_crash(
                    output,
                    client_output,
                )
                action_evidence["clientReport"] = verify_offline_java_fallback_after_write_crash_client_report(
                    json.loads(action_client_report.read_text(encoding="utf-8")),
                    action_evidence,
                )
            else:
                action_evidence = verify_player_action_identity(
                    output,
                    client_output,
                    require_inventory_callback=inventory_callback_profile,
                    expected_completed_sessions=expected_completed_sessions,
                    expected_action_count=(2 if offline_durable_two_action_profile else 1),
                    fallback_sequence=offline_durable_java_fallback_profile,
                    expected_session_identities=(
                        concurrent_action_pair_evidence["sessionIdentities"]
                        if (
                            concurrent_action_start_promotion_profile
                            or concurrent_action_durable_receipt_promotion_profile
                        )
                        else None
                    ),
                    expected_action_generation=(
                        concurrent_action_pair_evidence.get(
                            "successfulActionGeneration",
                            concurrent_action_pair_evidence["players"]["M3OverlapB"]["identity"]["generation"],
                        )
                        if (
                            concurrent_action_start_promotion_profile
                            or concurrent_action_durable_receipt_promotion_profile
                        )
                        else None
                    ),
                    dimension=player_action_dimension,
                )
            if offline_durable_inventory_callback_and_reload:
                action_evidence = verify_offline_durable_inventory_callback(
                    output,
                    action_evidence,
                    playerdata_force_delay_millis=(
                        None
                        if offline_playerdata_close_deferral_profile
                        else environment.get("RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS")
                    ),
                )
            if offline_durable_sequential_break_profile:
                action_evidence = verify_offline_durable_sequential_break(
                    output,
                    action_evidence,
                    dimension=player_action_dimension,
                )
            if dimension_travel_durable_action_profile:
                if dimension_travel_evidence is None:
                    raise RuntimeError("durable End-action run did not retain its dimension-travel evidence")
                dimension_travel_evidence["durableAction"] = (
                    verify_m3_dimension_travel_durable_action(
                        output,
                        dimension_travel_evidence,
                        action_evidence,
                    )
                )
            if (
                offline_durable_java_fallback_profile
                and not offline_durable_java_fallback_after_write_crash_profile
            ):
                action_evidence = verify_offline_durable_java_fallback_break(
                    output,
                    client_output,
                    action_evidence,
                )
            if live_tick_save_delay_profile:
                client_report = json.loads(action_client_report.read_text(encoding="utf-8"))
                live_tick_save_delay_evidence = verify_live_tick_region_write_delay(output, client_report)
                live_tick_save_delay_evidence.update(live_tick_save_delay_run)
                live_tick_save_delay_evidence["durableReceiptReplay"] = verify_durable_receipt_replay(output)
                action_evidence["liveTickSaveDelay"] = live_tick_save_delay_evidence
            if reconnect_profile:
                if reconnect_client_output is None:
                    raise RuntimeError("same-player reconnect profile did not retain the second client transcript")
                reconnect_evidence = verify_same_player_reconnect(
                    output,
                    reconnect_client_output,
                    player_uuid=action_evidence["playerUuid"],
                    position=tuple(action_evidence["position"]),
                )
                if reconnect_chunk_state is None or reconnect_chunk_state["position"] != action_evidence["position"]:
                    raise RuntimeError("same-server reconnect Chunk Data did not prove the committed action position")
                reconnect_evidence["chunkStateFromChunkData"] = reconnect_chunk_state
            if concurrent_action_start_timeout_profile:
                if concurrent_action_start_baseline is None:
                    raise RuntimeError("concurrent START timeout profile has no persisted Glass baseline")
                if (
                    concurrent_action_start_baseline["worldId"] != action_evidence["worldId"]
                    or concurrent_action_start_baseline["worldName"] != action_evidence["worldName"]
                    or concurrent_action_start_baseline["playerUuid"] != action_evidence["playerUuid"]
                    or concurrent_action_start_baseline["position"] != action_evidence["position"]
                    or concurrent_action_start_baseline["stateId"] != action_evidence["initialGlassStateId"]
                    or action_evidence["username"] != "M3OverlapA"
                    or action_evidence["deferredStart"]["username"] != "M3OverlapB"
                ):
                    raise RuntimeError(
                        "concurrent START failure did not preserve the exact seeded owner's world, Glass cell, and identity"
                    )
                action_evidence["savedGlassBaseline"] = concurrent_action_start_baseline
            if concurrent_action_start_promotion_profile or concurrent_action_durable_receipt_promotion_profile:
                if concurrent_action_start_baseline is None or concurrent_action_pair_evidence is None:
                    raise RuntimeError("promoted concurrent START run lacks its durable Glass baseline or pair evidence")
                if delayed_save_durable_receipt_promotion_profile:
                    delayed_save_evidence = verify_delayed_save_durable_receipt_promotion(output)
                    concurrent_action_pair_evidence["delayedSave"] = delayed_save_evidence
                owner_identity = concurrent_action_pair_evidence["players"]["M3OverlapA"]["identity"]
                action_owner_identity = concurrent_action_pair_evidence["players"][action_evidence["username"]]["identity"]
                expected_action_username = (
                    "M3OverlapA"
                    if concurrent_action_durable_receipt_promotion_profile
                    else "M3OverlapB"
                )
                expected_action_generation = concurrent_action_pair_evidence.get(
                    "successfulActionGeneration", action_owner_identity["generation"]
                )
                action_identity_relation_mismatch = (
                    owner_identity["uuid"] != action_owner_identity["uuid"]
                    if concurrent_action_durable_receipt_promotion_profile
                    else owner_identity["uuid"] == action_owner_identity["uuid"]
                )
                if (
                    concurrent_action_start_baseline["worldId"] != action_evidence["worldId"]
                    or concurrent_action_start_baseline["worldName"] != action_evidence["worldName"]
                    or concurrent_action_start_baseline["playerUuid"].lower() != owner_identity["uuid"]
                    or action_identity_relation_mismatch
                    or action_evidence["playerUuid"].lower() != action_owner_identity["uuid"]
                    or action_evidence["username"] != expected_action_username
                    or action_evidence["actionGeneration"] != expected_action_generation
                    or concurrent_action_start_baseline["position"] != action_evidence["position"]
                    or concurrent_action_pair_evidence["sharedTarget"] != action_evidence["position"]
                    or concurrent_action_start_baseline["stateId"] != action_evidence["initialGlassStateId"]
                    or concurrent_action_pair_evidence["initialStateId"] != action_evidence["initialGlassStateId"]
                    or action_evidence["acceptedReceiptCount"] != 1
                ):
                    raise RuntimeError(
                        "promoted durable action does not match its exact owner, world, player, and saved Glass cell"
                    )
                action_evidence["savedGlassBaseline"] = concurrent_action_start_baseline
                action_evidence["concurrentActionStartPromotion"] = concurrent_action_pair_evidence
            action_world_id = action_evidence["worldId"]
            action_level = action_evidence["worldName"]
            action_uuid = action_evidence["playerUuid"]
            action_position = tuple(action_evidence["position"])
            if fail_closed_action_profile and (
                fail_closed_world_identity["worldId"] != action_world_id
                or fail_closed_world_identity["worldName"] != action_level
            ):
                raise RuntimeError(
                    "fail-closed world-domain owner map belongs to a different runtime world identity"
                )

            if observer_report_source.exists():
                observer_report_source.unlink()
                observer_report_source.with_name(observer_report_source.name + ".lock").unlink(missing_ok=True)
            process = None

            reload_rust_port = reserve_port()
            while reload_rust_port in (rust_port, java_port):
                reload_rust_port = reserve_port()
            reload_runtime_log = evidence / "reload-runtime.log"
            reload_client_log = evidence / "reload-client.log"
            reload_client_report = (
                evidence / "reload-client-report.json"
                if reconnect_profile
                or offline_durable_receipt_failure_profile
                or offline_playerdata_close_deferral_profile
                or concurrent_action_start_promotion_profile
                or concurrent_action_durable_receipt_promotion_profile
                or offline_durable_sequential_break_profile
                or offline_durable_java_fallback_profile
                or fail_closed_action_profile
                or player_break_callback_fallback_any_profile
                else None
            )
            reload_chunk_state = None
            reload_chunk_states = None
            reload_chunk_second_state = None
            reload_untracked_chunk_state = None
            reload_callback_target_chunk_state = None
            environment["RS_FABRIC_BIND"] = f"127.0.0.1:{reload_rust_port}"
            environment.pop("RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS", None)
            environment.pop("RS_FABRIC_PLAYER_BREAK_LATE_CALLBACK_WRITE_PROBE", None)
            reload_target_position = (
                tuple(action_evidence["positions"][1])
                if player_break_callback_fallback_any_profile
                else action_position
            )
            if offline_durable_sequential_break_profile:
                environment["RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION"] = ",".join(
                    map(str, action_evidence["positions"][1])
                )
            if player_break_callback_fallback_any_profile:
                environment.pop("RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE", None)
                environment.pop("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK", None)
                environment.pop("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_READY_FILE", None)
                environment.pop("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN", None)
                environment.pop("RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN_REQUEST_FILE", None)
            if offline_durable_java_fallback_profile:
                clear_m3_java_fallback_probe_environment(environment)
            reload_runtime_option = installed_player_reload_runtime_option(
                java_owner_gold_after_write_crash=(
                    offline_durable_java_fallback_after_write_crash_profile
                ),
                java_fallback=(offline_durable_java_fallback_profile or player_break_callback_fallback_any_profile),
                sequential_break=offline_durable_sequential_break_profile,
                duplicate_start_failure=duplicate_start_failure_profile,
                concurrent_action_start_timeout=concurrent_action_start_timeout_profile,
                late_callback_write_fence=late_callback_write_fence_profile,
                after_image_force_failure=offline_after_image_force_failure_profile,
                durable_receipt_failure=offline_durable_receipt_failure_profile,
                durable_inventory_callback=offline_durable_inventory_callback_and_reload,
                inventory_callback=inventory_callback_profile,
            )
            reload_runtime_command = [
                runtime,
                reload_runtime_option,
                str(fixture),
                ",".join(map(str, reload_target_position)),
            ]
            environment.pop("RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP", None)
            reload_environment = environment.copy()
            reload_environment.pop(M3_PLAYER_DIMENSION_TRAVEL_ENVIRONMENT, None)
            if late_callback_write_fence_profile:
                reload_environment = installed_m3_player_action_reload_environment(
                    environment,
                    bind=f"127.0.0.1:{reload_rust_port}",
                )
            with reload_runtime_log.open("wb") as log:
                process = subprocess.Popen(
                    reload_runtime_command,
                    cwd=fixture,
                    env=reload_environment,
                    stdout=log,
                    stderr=subprocess.STDOUT,
                    start_new_session=True,
                )
            wait_for_markers(
                process,
                reload_runtime_log,
                [
                    WORLD_READY,
                    SERVER_PROPERTIES_SNAPSHOT_APPLIED,
                    JAVA_LISTENER_VERIFIED,
                    TRANSPORT_READY,
                    *([INVENTORY_CALLBACK_MOD_LOADED] if inventory_probe_profile else []),
                    *(
                        [PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY]
                        if offline_durable_inventory_callback_and_reload
                        or offline_durable_sequential_break_profile
                        or offline_durable_java_fallback_profile
                        or offline_durable_receipt_failure_profile
                        or player_break_callback_fallback_any_profile
                        else []
                    ),
                ],
                timeout=900,
            )
            reload_client_command = [
                sys.executable,
                str(REPOSITORY / "scripts" / "phase1-smoke.py"),
                "--host",
                "127.0.0.1",
                "--port",
                str(reload_rust_port),
                "--timeout",
                "90",
                "--username",
                action_evidence.get("username", "M3Installed"),
                "--allow-variable-spawn",
                "--allow-uncompressed",
                "--fabric-server-budget",
            ]
            reload_client_command.extend((
                "--m3-player-action-dimension",
                player_action_dimension,
            ))
            if (
                not offline_durable_receipt_failure_profile
                and not offline_durable_java_fallback_profile
                and not player_break_callback_fallback_any_profile
                and not fail_closed_action_profile
            ):
                reload_client_command.extend((
                    "--expect-block-update", ",".join(map(str, reload_target_position)),
                ))
            if reload_client_report is not None:
                reload_client_command.extend((
                    "--report", str(reload_client_report),
                    "--expect-block-in-chunk",
                    f"{action_position[0]},{action_position[1]},{action_position[2]}:"
                    + str(
                        action_evidence["afterStateId"]
                        if offline_after_image_force_failure_profile
                        else action_evidence["initialGlassStateId"]
                        if offline_durable_receipt_failure_profile or fail_closed_action_profile
                        else action_evidence["fallbackBaselineStateId"]
                        if offline_durable_java_fallback_after_write_crash_profile
                        else action_evidence["callbackWorldWrites"]["previouslyRustOwnedCell"]["stateId"]
                        if player_break_callback_fallback_any_profile
                        else 0
                    ),
                ))
                if offline_durable_sequential_break_profile:
                    second_position = action_evidence["positions"][1]
                    reload_client_command.extend((
                        "--expect-second-block-in-chunk",
                        f"{second_position[0]},{second_position[1]},{second_position[2]}:0",
                    ))
                elif player_break_callback_fallback_any_profile:
                    second_position = action_evidence["positions"][1]
                    java_owned_write = action_evidence["callbackWorldWrites"]["javaOwnedCell"]
                    untracked_position = java_owned_write["position"]
                    reload_client_command.extend((
                        "--expect-second-block-in-chunk",
                        f"{second_position[0]},{second_position[1]},{second_position[2]}:0",
                        "--expect-additional-block-in-chunk",
                        f"{untracked_position[0]},{untracked_position[1]},{untracked_position[2]}:"
                        f"{java_owned_write['stateId']}",
                    ))
                elif late_callback_write_fence_profile:
                    callback_target = action_evidence["callbackWriteTarget"]
                    reload_client_command.extend((
                        "--expect-additional-block-in-chunk",
                        f"{callback_target[0]},{callback_target[1]},{callback_target[2]}:0",
                    ))
            if inventory_callback_profile or offline_after_image_force_failure_profile:
                reload_client_command.extend((
                    "--expect-inventory-packet-id", str(inventory_packet_ids[0]),
                    "--expect-inventory-item-id", str(inventory_packet_ids[1]),
                    "--expect-inventory-item-count", "1",
                ))
            if offline_durable_receipt_failure_profile and not offline_after_image_force_failure_profile:
                if inventory_packet_ids is None:
                    raise RuntimeError("playerdata crash recovery did not retain the callback packet registry IDs")
                reload_client_command.extend((
                    "--expect-empty-inventory-packet-id", str(inventory_packet_ids[0]),
                ))
            with reload_client_log.open("wb") as log:
                subprocess.run(
                    reload_client_command,
                    cwd=REPOSITORY,
                    env=reload_environment,
                    stdout=log,
                    stderr=subprocess.STDOUT,
                    check=True,
                    timeout=120,
                )
            reload_status = process.wait(timeout=300)
            if not terminate_profile_runtime_group(process):
                raise TimeoutError(f"installed M3 recovery process group PGID={process.pid} did not stop after SIGKILL")
            reload_output = reload_runtime_log.read_text(encoding="utf-8", errors="replace")
            reload_client_output = reload_client_log.read_text(encoding="utf-8", errors="replace")
            reload_fail_closed_world_identity = None
            if concurrent_action_start_timeout_profile:
                reload_world_domain_ownership = verify_m3_world_domain_ownership(
                    reload_output,
                    label="concurrent START same-world reload",
                )
                reload_identity_world_id, reload_identity_world_name = installed_world_identity(
                    reload_output,
                    "concurrent START same-world reload",
                )
                reload_fail_closed_world_identity = {
                    "worldId": reload_identity_world_id,
                    "worldName": reload_identity_world_name,
                    "ownership": reload_world_domain_ownership,
                }
            elif duplicate_start_failure_profile:
                reload_fail_closed_world_identity = verify_m3_fail_closed_java_world_authority(
                    reload_output,
                    label="duplicate-START same-world reload",
                    require_action_start=False,
                )
                reload_world_domain_ownership = reload_fail_closed_world_identity["ownership"]
            elif late_callback_write_fence_profile:
                reload_world_domain_ownership = verify_m3_world_domain_ownership(
                    reload_output,
                    label="late-callback same-world reload",
                )
            else:
                reload_world_domain_ownership = verify_m3_world_domain_ownership(
                    reload_output,
                    label="saved-world reload runtime",
                    active_player_dimension=player_action_dimension,
                )
            if (
                reconnect_profile
                or offline_durable_receipt_failure_profile
                or offline_playerdata_close_deferral_profile
                or concurrent_action_start_promotion_profile
                or concurrent_action_durable_receipt_promotion_profile
                or offline_durable_sequential_break_profile
                or offline_durable_java_fallback_profile
                or fail_closed_action_profile
                or player_break_callback_fallback_any_profile
            ):
                if reload_client_report is None:
                    raise RuntimeError("recovery profile did not retain its Protocol 763 chunk report")
                if reconnect_profile and reconnect_client_report is None:
                    raise RuntimeError("reconnect profile did not retain all Protocol 763 chunk reports")
                reload_chunk_state = target_chunk_block_state(
                    json.loads(reload_client_report.read_text(encoding="utf-8")),
                    action_position,
                    action_evidence["afterStateId"]
                    if offline_after_image_force_failure_profile
                    else action_evidence["initialGlassStateId"]
                    if offline_durable_receipt_failure_profile or fail_closed_action_profile
                    else action_evidence["fallbackBaselineStateId"]
                    if offline_durable_java_fallback_after_write_crash_profile
                    else action_evidence["callbackWorldWrites"]["previouslyRustOwnedCell"]["stateId"]
                    if player_break_callback_fallback_any_profile
                    else 0,
                    "offline durable-force promotion recovery"
                    if offline_after_image_force_failure_profile
                    else "offline playerdata force recovery"
                    if offline_durable_receipt_failure_profile or fail_closed_action_profile
                    else "saved-world reload",
                )
                if offline_durable_sequential_break_profile:
                    reload_chunk_states = [
                        reload_chunk_state,
                        target_chunk_block_state(
                            json.loads(reload_client_report.read_text(encoding="utf-8")),
                            action_evidence["positions"][1],
                            0,
                            "second sequential cell recovery",
                        ),
                    ]
                elif player_break_callback_fallback_any_profile:
                    reload_report = json.loads(reload_client_report.read_text(encoding="utf-8"))
                    reload_chunk_second_state = target_chunk_block_state(
                        reload_report,
                        action_evidence["positions"][1],
                        0,
                        "Java-fallback Glass break recovery",
                    )
                    reload_untracked_chunk_state = target_chunk_block_state(
                        reload_report,
                        action_evidence["callbackWorldWrites"]["javaOwnedCell"]["position"],
                        action_evidence["callbackWorldWrites"]["javaOwnedCell"]["stateId"],
                        "Java-owned callback cell recovery",
                    )
                    reload_chunk_states = [
                        reload_chunk_state,
                        reload_chunk_second_state,
                        reload_untracked_chunk_state,
                    ]
                elif late_callback_write_fence_profile:
                    reload_report = json.loads(reload_client_report.read_text(encoding="utf-8"))
                    reload_callback_target_chunk_state = target_chunk_block_state(
                        reload_report,
                        action_evidence["callbackWriteTarget"],
                        0,
                        "late callback Java-owned target recovery",
                    )
                    reload_chunk_states = [reload_chunk_state, reload_callback_target_chunk_state]
            process = None
            reload_world_id, reload_level = installed_world_identity(reload_output, "reload")
            if (duplicate_start_failure_profile or concurrent_action_start_timeout_profile) and (
                reload_fail_closed_world_identity["worldId"] != reload_world_id
                or reload_fail_closed_world_identity["worldName"] != reload_level
            ):
                raise RuntimeError(
                    "fail-closed reload owner map belongs to a different runtime world identity"
                )
            if late_callback_write_fence_profile and (
                reload_world_id != action_world_id or reload_level != action_level
            ):
                raise RuntimeError("late-callback recovery did not reload the same world identity")
            reload_completed_sessions = [
                line for line in reload_output.splitlines() if line.startswith(SESSION_COMPLETE)
            ]
            if len(reload_completed_sessions) != 1:
                raise RuntimeError("saved-world reload did not complete exactly one Rust/Java session")
            reload_uuid = reload_completed_sessions[0].split("uuid=", 1)[1].split()[0]
            reload_persistence_lines = [
                line
                for line in reload_output.splitlines()
                if line.startswith(PLAYER_ACTION_PERSISTENCE_RELOADED)
            ]
            persisted_position = (
                re.search(
                    r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}",
                    reload_persistence_lines[0],
                )
                if len(reload_persistence_lines) == 1
                else None
            )
            reload_air_update = any(
                line.startswith(f"BLOCK_UPDATE_RECEIVED position={action_position} ")
                and "state_id=0" in line
                for line in reload_client_output.splitlines()
            )
            reload_glass_readback = (
                (
                    offline_durable_receipt_failure_profile
                    or fail_closed_action_profile
                )
                and not offline_after_image_force_failure_profile
                and saved_glass_readback_matches(
                    reload_output,
                    action_evidence["initialGlassStateId"],
                    concurrent_action_start_timeout=concurrent_action_start_timeout_profile,
                    late_callback_write_fence=late_callback_write_fence_profile,
                )
            )
            reload_gold_readback = (
                offline_durable_java_fallback_after_write_crash_profile
                and f"block=minecraft:gold_block state_id={action_evidence['fallbackBaselineStateId']} "
                "loaded=true write=false view_match=false exact_player=true"
                in reload_output
            )
            reload_air_readback = (
                (
                    offline_after_image_force_failure_profile
                    or (
                        (offline_durable_java_fallback_profile or player_break_callback_fallback_any_profile)
                        and not offline_durable_java_fallback_after_write_crash_profile
                    )
                )
                and (
                    "block=minecraft:air state_id=0 loaded=true write=false view_match=false exact_player=true"
                )
                in reload_output
            )
            reload_inventory_readback = (
                (
                    "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
                    in reload_output
                    and "item=minecraft:diamond" in reload_output
                    and "count=1 empty_other_slots=true exact_player=true" in reload_output
                    and any(line.startswith(INVENTORY_SYNC_RECEIVED) for line in reload_client_output.splitlines())
                )
                if offline_after_image_force_failure_profile or inventory_callback_profile
                else (
                    "RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY phase=verify-empty "
                    in reload_output
                    and any(line.startswith(INVENTORY_SYNC_RECEIVED) for line in reload_client_output.splitlines())
                )
                if offline_durable_receipt_failure_profile
                else False
            )
            durable_reload_evidence = None
            if offline_durable_inventory_callback_and_reload:
                durable_reload_evidence = verify_offline_durable_inventory_callback_recovery(
                    reload_output,
                    reload_client_output,
                    action_evidence,
                )
            if offline_durable_sequential_break_profile:
                durable_reload_evidence = verify_offline_durable_sequential_break_recovery(
                    reload_output,
                    action_evidence,
                    reload_chunk_states,
                )
            if offline_durable_java_fallback_after_write_crash_profile:
                durable_reload_evidence = verify_offline_java_fallback_after_write_crash_recovery(
                    reload_output,
                    action_evidence,
                    reload_chunk_state,
                )
            elif offline_durable_java_fallback_profile:
                durable_reload_evidence = verify_offline_durable_java_fallback_recovery(
                    reload_output,
                    action_evidence,
                    reload_chunk_state,
                )
            if offline_durable_receipt_failure_profile:
                durable_reload_evidence = verify_offline_playerdata_force_crash_recovery(
                    reload_output,
                    reload_client_output,
                    json.loads(reload_client_report.read_text(encoding="utf-8")),
                    action_evidence,
                    force_failure=offline_durable_inventory_callback_playerdata_file_force_failure,
                    receipt_rejection=offline_durable_inventory_callback_playerdata_receipt_rejection,
                    region_force_failure_boundary=(
                        region_force_failure_boundary if offline_region_force_failure_profile else None
                    ),
                    participant_force_failure_boundary=(
                        participant_force_failure_boundary if offline_participant_force_failure_profile else None
                    ),
                )
            if fail_closed_action_profile:
                reload_callback_target_position = (
                    action_evidence["callbackWriteTarget"]
                    if late_callback_write_fence_profile
                    else None
                )
                durable_reload_evidence = verify_fail_closed_no_mutation_reload(
                    reload_output,
                    saved_glass_readback=reload_glass_readback,
                    same_world=reload_world_id == action_world_id,
                    same_player_identity=reload_uuid == action_uuid,
                    expected_recovery_only_profile=(
                        concurrent_action_start_timeout_profile
                        or late_callback_write_fence_profile
                    ),
                    callback_target_position=reload_callback_target_position,
                    callback_target_chunk_state=reload_callback_target_chunk_state,
                )
            if player_break_callback_fallback_any_profile:
                durable_reload_evidence = verify_player_break_callback_fallback_recovery(
                    reload_output,
                    action_evidence=action_evidence,
                    chunk_states=reload_chunk_states,
                    same_world=reload_world_id == action_world_id,
                    same_player_identity=reload_uuid == action_uuid,
                )
            if inventory_callback_profile:
                reload_mod_loaded = [
                    line for line in reload_output.splitlines()
                    if line.startswith(INVENTORY_CALLBACK_MOD_LOADED)
                ]
                reload_mod = re.fullmatch(
                    r"RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED enabled=true "
                    r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
                    r"domain=player_inventory slot=0 item_id=(\d+) inventory_packet_id=(\d+) "
                    r"off_thread_fault=false",
                    reload_mod_loaded[0] if len(reload_mod_loaded) == 1 else "",
                )
                if (
                    reload_mod is None
                    or (int(reload_mod.group(2)), int(reload_mod.group(1))) != inventory_packet_ids
                ):
                    raise RuntimeError(
                        "saved-world reload did not load the same enabled inventory callback Mod and Protocol 763 IDs"
                    )
            if reload_status != 0 or (
                reload_world_id != action_world_id
                or reload_level != action_level
                or reload_uuid != action_uuid
                or persisted_position is None
                or tuple(map(int, persisted_position.groups())) != reload_target_position
                or (
                    not reload_gold_readback
                    if offline_durable_java_fallback_after_write_crash_profile
                    else (not reload_air_readback or durable_reload_evidence is None)
                    if player_break_callback_fallback_any_profile
                    else not reload_air_readback or not reload_inventory_readback
                    if offline_after_image_force_failure_profile
                    else not reload_glass_readback or not reload_inventory_readback
                    if offline_durable_receipt_failure_profile
                    else not reload_glass_readback
                    if fail_closed_action_profile
                    else (
                        "block=minecraft:air state_id=0 loaded=true write=false view_match=false exact_player=true"
                        not in reload_output
                        or (
                            not offline_durable_java_fallback_profile
                            and not reload_air_update
                        )
                    )
                )
                or (inventory_callback_profile and not reload_inventory_readback)
                or (offline_durable_receipt_failure_profile and not reload_inventory_readback)
                or (offline_durable_sequential_break_profile and not reload_air_update)
                or (offline_durable_sequential_break_profile and durable_reload_evidence is None)
                or (
                    player_break_callback_fallback_any_profile
                    and (
                        reload_chunk_state is None
                        or reload_chunk_second_state is None
                        or reload_untracked_chunk_state is None
                    )
                )
                or (
                    offline_durable_java_fallback_profile
                    and not offline_durable_java_fallback_after_write_crash_profile
                    and not reload_air_readback
                )
                or (
                    offline_durable_java_fallback_after_write_crash_profile
                    and durable_reload_evidence is None
                )
                or (
                    offline_durable_java_fallback_profile
                    and not offline_durable_java_fallback_after_write_crash_profile
                    and durable_reload_evidence is None
                )
                or (fail_closed_action_profile and durable_reload_evidence is None)
                or (
                    late_callback_write_fence_profile
                    and reload_callback_target_chunk_state is None
                )
                or "All dimensions are saved" not in reload_output
            ):
                raise RuntimeError(
                    "same-world recovery did not read back the exact saved block and playerdata state for the same Protocol 763 identity:\n"
                    f"runtime exit={reload_status}\n{reload_output[-16000:]}\n{reload_client_output[-8000:]}"
                )
            reload_tick_summary = re.search(
                r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
                r"rust_grants=(\d+) java_acks=(\d+) failure=None",
                reload_output,
            )
            if reload_tick_summary is None or reload_tick_summary.group(1) != reload_tick_summary.group(2):
                raise RuntimeError("saved-world reload did not retain matching Rust grants and Java ACKs")
            reload_observer_lines = [
                line for line in reload_output.splitlines() if line.startswith(OBSERVER_REPORT_RESERVED)
            ]
            if len(reload_observer_lines) != 1:
                raise RuntimeError("saved-world reload did not reserve exactly one post-Mixin report")
            reload_observer_source = Path(reload_observer_lines[0][len(OBSERVER_REPORT_RESERVED) :])
            if not reload_observer_source.is_file():
                raise RuntimeError(f"saved-world reload observer did not publish its report: {reload_observer_source}")
            reload_observer_report = evidence / "reload-observer-report.json"
            shutil.copy2(reload_observer_source, reload_observer_report)
            reload_observer_data = json.loads(reload_observer_report.read_text(encoding="utf-8"))
            if any(
                reload_observer_data.get(key) != value
                for key, value in observer_requirements.items()
            ) or reload_observer_data.get("capturedClassCount", 0) <= 0:
                raise RuntimeError("saved-world reload post-Mixin observer report is incomplete")
            reload_observer_source.unlink()
            reload_observer_source.with_name(reload_observer_source.name + ".lock").unlink(missing_ok=True)
            reload_evidence = {
                "runtimeCommand": reload_runtime_command[1],
                "runtimeExitCode": reload_status,
                "worldId": reload_world_id,
                "worldName": reload_level,
                "playerUuid": reload_uuid,
                "worldDomainOwnership": reload_world_domain_ownership,
                "rustBind": f"127.0.0.1:{reload_rust_port}",
                "sameWorld": True,
                "position": list(action_position),
                "serverReadAirFromSavedWorld": (
                    offline_after_image_force_failure_profile
                    or not (
                        offline_durable_receipt_failure_profile
                        or offline_durable_java_fallback_after_write_crash_profile
                        or fail_closed_action_profile
                    )
                ),
                "serverReadGoldFromSavedWorld": (
                    reload_gold_readback
                    if offline_durable_java_fallback_after_write_crash_profile
                    else None
                ),
                "serverReadSavedGlassWithoutWrite": (
                    reload_glass_readback
                    if offline_durable_receipt_failure_profile or fail_closed_action_profile
                    else None
                ),
                "sameClientIdentitySawAir": (
                    offline_after_image_force_failure_profile
                    or not (
                        offline_durable_receipt_failure_profile
                        or offline_durable_java_fallback_after_write_crash_profile
                        or fail_closed_action_profile
                    )
                ),
                "sameClientIdentitySawGold": (
                    durable_reload_evidence.get("callbackWritesSurvivedReload") is True
                    if player_break_callback_fallback_any_profile and durable_reload_evidence is not None
                    else reload_gold_readback
                    if offline_durable_java_fallback_after_write_crash_profile
                    else None
                ),
                "sameClientIdentitySawEmptyInventory": (
                    reload_inventory_readback
                    if offline_durable_receipt_failure_profile and not offline_after_image_force_failure_profile
                    else None
                ),
                "chunkStateFromChunkData": reload_chunk_state,
                "chunkStatesFromChunkData": reload_chunk_states,
                "callbackTargetChunkDataReadback": reload_callback_target_chunk_state,
                "serverReadDiamondFromSavedPlayerdata": reload_inventory_readback if inventory_callback_profile or offline_after_image_force_failure_profile else None,
                "sameClientIdentitySawDiamond": reload_inventory_readback if inventory_callback_profile or offline_after_image_force_failure_profile else None,
                "durableStartupRecovery": (
                    None if fail_closed_action_profile else durable_reload_evidence
                ),
                "javaFallbackRecovery": (
                    durable_reload_evidence
                    if offline_durable_java_fallback_profile or player_break_callback_fallback_any_profile
                    else None
                ),
                "noMutationRecovery": (
                    durable_reload_evidence if fail_closed_action_profile else None
                ),
                "logs": {
                    "runtime": {"path": reload_runtime_log.name, "bytes": reload_runtime_log.stat().st_size, "sha256": sha256(reload_runtime_log)},
                    "client": {"path": reload_client_log.name, "bytes": reload_client_log.stat().st_size, "sha256": sha256(reload_client_log)},
                    "observerReport": {"path": reload_observer_report.name, "bytes": reload_observer_report.stat().st_size, "sha256": sha256(reload_observer_report)},
                    **reload_client_report_log_metadata(reload_client_report),
                },
            }

        report = {
            "schema": 1,
            **({"sourceRevision": source_revision} if source_revision is not None else {}),
            **(
                {"clientType": "headless Protocol 763; Prism and Minecraft GUI were not launched"}
                if concurrent_action_start_overlap_profile or player_session_dimension_travel_profile
                else {}
            ),
            "runtimeCommand": (
                "--m3-player-action-smoke"
                if duplicate_start_failure_profile or concurrent_action_start_timeout_profile
                else "--m3-player-action-offline-durable-sequential-smoke"
                if late_callback_write_fence_profile
                else "--m3-player-action-offline-durable-inventory-callback-after-playerdata-force-crash-smoke"
                if offline_durable_inventory_callback_after_playerdata_force_crash
                else "--m3-player-action-offline-durable-inventory-callback-playerdata-file-force-failure-smoke"
                if offline_durable_inventory_callback_playerdata_file_force_failure
                else "--m3-player-action-offline-durable-inventory-callback-playerdata-receipt-rejection-smoke"
                if offline_durable_inventory_callback_playerdata_receipt_rejection
                else "--m3-player-action-offline-durable-inventory-callback-smoke"
                if offline_playerdata_close_deferral_profile
                else "--m3-player-action-offline-durable-inventory-callback-live-tick-save-delay-smoke"
                if live_tick_save_delay_profile
                else
                "--m3-player-action-offline-durable-inventory-callback-smoke"
                if offline_durable_inventory_callback_and_reload
                else "--m3-player-action-offline-durable-sequential-smoke"
                if offline_durable_sequential_cross_target_profile
                else "--m3-player-action-offline-durable-java-fallback-smoke"
                if offline_durable_java_fallback_profile
                else "--m3-player-action-offline-durable-inventory-callback-smoke"
                if offline_participant_force_failure_profile or offline_region_force_failure_profile
                else "--m3-player-inventory-callback-smoke"
                if inventory_callback_profile
                else "--m3-player-action-reconnect-smoke"
                if reconnect_profile
                else "--m3-player-action-smoke"
                if args.player_action_and_reload
                else "--m3-player-session"
            ),
            "serverSource": str(source),
            "fixture": str(fixture),
            "world": f"rs-fabric-m3-{run_id}",
            "minecraftVersion": "1.20.1",
            "fabricLoaderVersion": "0.19.5",
            "rustBind": f"127.0.0.1:{rust_port}",
            "javaServerBind": f"127.0.0.1:{java_port}",
            "runtimeExitCode": status,
            "markers": [
                WORLD_READY,
                SERVER_PROPERTIES_SNAPSHOT_APPLIED,
                JAVA_LISTENER_VERIFIED,
                TRANSPORT_READY,
                *(
                    [
                        PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY,
                        PLAYER_ACTION_BASELINE_PREPARED,
                        PLAYER_ACTION_DURABLE_INTENT,
                        PLAYER_ACTION_DURABILITY_GATE_ARMED,
                        PLAYER_ACTION_WORLD_SNAPSHOT,
                        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED",
                        PLAYER_ACTION_WORLD_CHANGE,
                        PLAYER_ACTION_DURABLE_COMMIT_STAGED,
                        WORLD_COMMIT_DURABLE_ACCEPTED,
                        WORLD_DURABLE_RECEIPT_SCOPE,
                        WORLD_DURABLE_RECEIPT,
                        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
                        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED",
                        "RS_FABRIC_M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_HALT",
                        "M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_CRASHED",
                        "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT",
                    ]
                    if offline_durable_java_fallback_after_write_crash_profile
                    else
                    [
                        "RS_FABRIC_M3_PLAYER_ACTION_INTENT ",
                        "RS_FABRIC_M3_ACTION_BACKPRESSURE_DEFERRED ",
                        "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED ",
                        RUST_PLAYER_CLOSE_REQUEST_ACCEPTED,
                        RUST_PLAYER_OPENED,
                        RUST_PLAYER_BOUND,
                        "M3 player-action START expired before a matching completion packet",
                        "M3_PLAYER_BLOCK_BREAK_OVERLAP_FAIL_CLOSED_BEFORE_STOP",
                    ]
                    if concurrent_action_start_timeout_profile
                    else
                    [
                        "M3 Rust player-action transaction rejected",
                        "RS_FABRIC_M3_RUST_PLAYER_CLOSE_REQUEST_ACCEPTED generation=1",
                        "M3_PLAYER_BLOCK_BREAK_DUPLICATE_START_REJECTED",
                    ]
                    if duplicate_start_failure_profile
                    else
                    [
                        "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ",
                        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED ",
                        "RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_REGISTERED ",
                        "RS_FABRIC_M3_PENDING_RUST_WORLD_CELL_WRITE_DENIED ",
                        "RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_WRITE_RESULT ",
                    ]
                    if late_callback_write_fence_profile
                    else
                    [
                        PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY,
                        PLAYER_ACTION_BASELINE_PREPARED,
                        PLAYER_ACTION_DURABLE_INTENT,
                        PLAYER_ACTION_DURABILITY_GATE_ARMED,
                        INVENTORY_CALLBACK_COMMITTED,
                        PLAYER_ACTION_WORLD_SNAPSHOT,
                        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED",
                        PLAYER_ACTION_WORLD_CHANGE,
                        PLAYER_ACTION_DURABLE_COMMIT_STAGED,
                        *(
                            [
                                "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED",
                                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED",
                            ]
                            if offline_durable_inventory_callback_playerdata_file_force_failure
                            else [
                                "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION_INJECTED",
                                "RS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION",
                                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED",
                                "RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_FAILED_CLOSED",
                                "RS_FABRIC_M3_PLAYERDATA_RECEIPT_REJECTION_EXPECTED",
                            ]
                            if offline_durable_inventory_callback_playerdata_receipt_rejection
                            else [
                                "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED",
                                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK",
                                "RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED",
                                "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED",
                                "RS_FABRIC_M3_REGION_DURABILITY_FAILED",
                                "RS_FABRIC_M3_REGION_FORCE_FAILURE_EXPECTED",
                            ]
                            if offline_region_force_failure_profile
                            else [
                                "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED",
                                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK",
                                "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED",
                                "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED",
                                "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED",
                                "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED",
                                "RS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED",
                            ]
                            if offline_participant_force_failure_profile
                            else [
                                "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED",
                                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK",
                                "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED",
                            ]
                        ),
                    ]
                    if offline_durable_receipt_failure_profile
                    else [SESSION_COMPLETE, PROFILE_COMPLETE]
                ),
                *(
                    [
                        "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_STEP ",
                        "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_COMPLETE ",
                    ]
                    if player_session_dimension_travel_profile
                    else []
                ),
                *(
                    [
                        "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED ",
                        "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ",
                        "RS_FABRIC_M3_PLAYER_ACTION_ABORTED_START_CLEARED ",
                        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED ",
                        "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED ",
                        "RS_FABRIC_M3_PLAYER_ACTION_INTENT ",
                        "RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA ",
                        "RS_FABRIC_M3_PLAYER_ACTION_DURABILITY_GATE_RELEASED ",
                        SESSION_COMPLETE,
                        PROFILE_COMPLETE,
                    ]
                    if concurrent_action_start_promotion_profile
                    else []
                ),
                *(
                    [
                        "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED ",
                        "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED ",
                        "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED ",
                        "RS_FABRIC_M3_PLAYER_ACTION_INTENT ",
                        "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ",
                        "RS_FABRIC_M3_JAVA_PLAYER_ACTION ",
                        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
                        "RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA ",
                        "RS_FABRIC_M3_PLAYER_ACTION_ABORTED_START_CLEARED ",
                        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED ",
                        SESSION_COMPLETE,
                        PROFILE_COMPLETE,
                    ]
                    if concurrent_action_durable_receipt_promotion_profile
                    else []
                ),
                *(
                    [
                        PLAYER_ACTION_DURABLE_INTENT,
                        PLAYER_ACTION_WORLD_SNAPSHOT,
                        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED",
                        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED",
                        WORLD_DURABLE_RECEIPT,
                        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
                        "RS_FABRIC_M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_HALT",
                    ]
                    if offline_durable_java_fallback_after_write_crash_profile
                    else
                    [
                        (
                            "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count=2 required=2"
                            if offline_durable_sequential_break_profile
                            else PLAYER_ACTION_RECEIPTS_ACCEPTED
                        ),
                        PLAYER_ACTION_WORLD_SNAPSHOT,
                        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED",
                        PLAYER_ACTION_PERSISTENCE_RELOADED,
                    ]
                    if (
                        args.player_action_and_reload
                        or reconnect_profile
                        or offline_durable_inventory_callback_and_reload
                        or offline_durable_two_action_profile
                    )
                    else []
                ),
                *(
                    [
                        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PREPARED ",
                        "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED ",
                        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_RELOADED ",
                    ]
                    if offline_durable_sequential_break_profile
                    else []
                ),
                *(
                    [
                        "RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_FALLBACK_PREPARED ",
                        UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED,
                        UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT,
                        WORLD_AUTHORITY_JAVA_FALLBACK,
                        UNKNOWN_WORLD_CALLBACK_WRITE_RESULT,
                        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_TOOL_PREPARED ",
                        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=unsupported-block-baseline ",
                        "RS_FABRIC_M3_JAVA_OWNER_MUTATION_CONTINUITY_ADMITTED ",
                        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED ",
                    ]
                    if offline_durable_java_fallback_profile
                    else []
                ),
                *(
                    [INVENTORY_CALLBACK_COMMITTED, "inventory_callback_receipt=v1:", INVENTORY_SYNC_RECEIVED]
                    if inventory_callback_profile
                    else []
                ),
                *(
                    [M3_REGION_WRITE_DELAY_STARTED, M3_REGION_WRITE_DELAY_COMPLETED]
                    if live_tick_save_delay_profile
                    else []
                ),
                *(
                    [
                        PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY,
                        PLAYER_ACTION_BASELINE_PREPARED,
                        PLAYER_ACTION_DURABLE_INTENT,
                        PLAYER_ACTION_DURABILITY_GATE_ARMED,
                        PLAYER_ACTION_DURABLE_COMMIT_STAGED,
                        WORLD_COMMIT_DURABLE_ACCEPTED,
                        WORLD_DURABLE_RECEIPT_SCOPE,
                        WORLD_DURABLE_RECEIPT,
                        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
                    ]
                    if offline_durable_inventory_callback_and_reload
                    or offline_durable_two_action_profile
                    else []
                ),
                *(
                    [
                        "RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_QUEUED ",
                        "RS_FABRIC_M3_WORLD_SAVE_DEFERRED_FOR_PLAYERDATA ",
                        "RS_FABRIC_M3_TICK_DEFERRED reason=durable-commit-io-pending ",
                        "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_STARTED ",
                        "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED ",
                        "RS_FABRIC_M3_PLAYER_CLOSE_DEFERRED_FOR_DURABLE_COMMIT ",
                        "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED ",
                        "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
                        WORLD_COMMIT_DURABLE_ACCEPTED,
                        PLAYER_ACTION_DURABILITY_GATE_RELEASED,
                        "RS_FABRIC_M3_PLAYER_CLOSE_COMPLETED_AFTER_DURABLE_COMMIT ",
                        "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED ",
                    ]
                    if offline_playerdata_close_deferral_profile
                    else []
                ),
            ],
            **m3_java_server_listener_evidence(
                bind=expected_java_bind,
                properties_sha256=expected_properties_sha256,
                online_mode=online_auth_profile,
            ),
            "rustGrants": int(tick_summary.group(1)) if tick_summary is not None else None,
            "javaAcknowledgements": int(tick_summary.group(2)) if tick_summary is not None else None,
            "completedSessions": len(completed_sessions),
            "worldDomainOwnership": world_domain_ownership,
            "dimensionTravel": dimension_travel_evidence,
            "playerAction": action_evidence,
            "liveTickSaveDelay": live_tick_save_delay_evidence,
            "sameServerReconnect": reconnect_evidence,
            "savedWorldReload": reload_evidence,
            "observer": (
                {
                    "capturedClassCount": observer_data["capturedClassCount"],
                    "observedMixinMethodCount": observer_data["observedMixinMethodCount"],
                    "mixinMethodObservationsComplete": observer_data["mixinMethodObservationsComplete"],
                    "probeMarkerObserved": observer_data["probeMarkerObserved"],
                }
                if observer_data is not None
                else {
                    "report": "not-flushed",
                    "reason": observer_report_missing_reason,
                }
            ),
            "logs": {
                "runtime": {"path": runtime_log.name, "bytes": runtime_log.stat().st_size, "sha256": sha256(runtime_log)},
                "client": {"path": client_log.name, "bytes": client_log.stat().st_size, "sha256": sha256(client_log)},
                    **(
                        {
                            "clientProtocolReport": {
                                "path": action_client_report.name,
                                "bytes": action_client_report.stat().st_size,
                                "sha256": sha256(action_client_report),
                            }
                        }
                        if action_client_report is not None and action_client_report.is_file()
                        else {}
                    ),
                "observerReport": (
                    {"path": observer_report.name, "bytes": observer_report.stat().st_size, "sha256": sha256(observer_report)}
                    if observer_report is not None
                    else {"missingReason": observer_report_missing_reason}
                ),
                **(
                    {
                        "reconnectClient": {
                            "path": reconnect_client_log.name,
                            "bytes": reconnect_client_log.stat().st_size,
                            "sha256": sha256(reconnect_client_log),
                        }
                    }
                    if reconnect_client_log is not None
                    else {}
                ),
                **(
                    {
                        "reconnectClientChunkReport": {
                            "path": reconnect_client_report.name,
                            "bytes": reconnect_client_report.stat().st_size,
                            "sha256": sha256(reconnect_client_report),
                        },
                        "reloadClientChunkReport": {
                            "path": reload_client_report.name,
                            "bytes": reload_client_report.stat().st_size,
                            "sha256": sha256(reload_client_report),
                        },
                    }
                    if reconnect_client_report is not None and reload_client_report is not None
                    else {}
                ),
                **(
                    {
                        "reloadClientChunkReport": {
                            "path": reload_client_report.name,
                            "bytes": reload_client_report.stat().st_size,
                            "sha256": sha256(reload_client_report),
                        }
                    }
                    if (
                        offline_durable_inventory_callback_after_playerdata_force_crash
                        or offline_durable_inventory_callback_playerdata_receipt_rejection
                        or offline_after_image_force_failure_profile
                        or offline_playerdata_close_deferral_profile
                        or offline_durable_sequential_break_profile
                        or player_break_callback_fallback_any_profile
                        or duplicate_start_failure_profile
                        or concurrent_action_start_promotion_profile
                        or concurrent_action_durable_receipt_promotion_profile
                        or late_callback_write_fence_profile
                    )
                    and reload_client_report is not None
                    else {}
                ),
            },
            "buildLogs": None if args.skip_build else {
                "gradle": {"path": gradle_log.name, "bytes": gradle_log.stat().st_size, "sha256": sha256(gradle_log)},
                "cargo": {"path": cargo_log.name, "bytes": cargo_log.stat().st_size, "sha256": sha256(cargo_log)},
            },
            "runtimeArtifacts": runtime_artifacts,
            "scope": (
                "One offline headless Protocol 763 player retained the same Rust generation, Java player object, "
                "and network handler through Overworld → Nether → End. Only after the End Respawn and post-commit "
                "fixture preparation did that session break two adjacent End Glass cells, each through a separate "
                "forced Rust durable receipt and packet-gate release. A fresh recovery runtime and Protocol 763 "
                "Chunk Data verified both End cells as Air in the same saved world. Java remained the physical "
                "Minecraft world writer. This proves this bounded vanilla travel, two-action End mutation, and "
                "same-world recovery path only; it does not prove portals, arbitrary Mod/Create compatibility, "
                "power-loss behavior, licensed authentication, or M3 Exit. Prism and the Minecraft GUI were not launched."
                if dimension_travel_durable_action_profile
                else
                "One headless Protocol 763 session kept the same Rust generation and exact Java ServerPlayerEntity "
                "connected while the installed Fabric server teleported that player from the Overworld to the Nether "
                "and then the End. The client decoded both Protocol 763 Respawn packets in order, answered KeepAlive, "
                "and stayed connected through clean session close. This proves these bounded vanilla server-side "
                "dimension transitions only; it does not prove portal routing, arbitrary Mod dimension compatibility, "
                "Rust world mutation, or M3 Exit. Prism and the Minecraft GUI were not launched."
                if player_session_dimension_travel_profile
                else
                "Two distinct headless Protocol 763 players authenticated and sent START for the same forced Glass cell. "
                "Rust admitted A and held B's START behind the single world-action owner. A completed the Vanilla break, "
                "the independent Fabric inventory callback, exact playerdata force/readback, and exact durable world receipt. "
                "Only after that receipt released A's owner did Rust promote B's queued START; Java observed that target as Air, "
                "then consumed B's matching ABORT without a second world commit. A fresh runtime recovered the same world and "
                "A's identity, with Air and the exact Diamond inventory read back from server storage and Protocol 763 data. "
                "This proves this successful durable-receipt owner release, queued START promotion, safe stale-target ABORT, and "
                "recovery path only. It does not establish general Fabric/Mixin/Create compatibility or M3 completion. "
                "Prism and the Minecraft GUI were not launched."
                if concurrent_action_durable_receipt_promotion_profile
                else
                "Two headless Protocol 763 clients authenticated as distinct offline players and sent START for the same saved Glass cell. Rust admitted A and queued B behind the single world-action owner. A then sent a matching ABORT; Java cleared A's observed START, Rust released the owner only after Java consumed that exact ABORT, and Rust promoted B's queued START. B broke the cell through the installed Fabric server, received the exact Diamond inventory callback, and completed the durable world and playerdata receipts before packets were released. A fresh runtime reloaded the same world and B's identity; the server and Protocol 763 chunk data read back Air and the saved Diamond. This proves this two-session ABORT handoff, promotion, durable callback, and reload path only. It does not establish general Fabric/Mixin/Create compatibility or M3 completion. Prism and the Minecraft GUI were not launched."
                if concurrent_action_start_promotion_profile
                else "Two distinct headless Protocol 763 clients synchronized unmatched STARTs on the same saved Glass cell after both sessions were authenticated and bound as live Java players. Rust admitted one START and queued the other generation behind its single world-action owner. Because neither client sent STOP, the admitted action reached its bounded deadline; Rust then closed both sessions without issuing a world receipt or mutation. A fresh same-world runtime and the owner's headless client read back the original Glass state and the same offline UUID. This proves bounded queueing and fail-closed recovery for unmatched overlapping STARTs, not successful concurrent world actions, broad Mod/Create compatibility, or M3 Exit."
                if concurrent_action_start_timeout_profile
                else
                "one headless loopback Protocol 763 client sent two same-position START packets in one TCP write without STOP. Rust rejected the second START with its exact pending-action error, closed the session before any Java action receipt or world mutation, and a fresh same-world runtime plus client read back the original Glass state and same offline player UUID. This proves fail-closed handling and no-mutation recovery for this malformed action sequence only; it does not prove broad Mod/Create compatibility, power-loss behavior, or M3 Exit."
                if duplicate_start_failure_profile
                else "one offline headless Protocol 763 client admitted a Glass break through Rust START/STOP, then a test Mod registered PlayerBlockBreakEvents.AFTER at tryBreakBlock entry and attempted Gold on a separate, verified untracked Air cell. The scoped write fence rejected that setter before mutation, failed the admitted action closed, and a fresh same-world runtime plus Protocol 763 Chunk Data read back Glass at the action cell and Air at the Java-owned callback target for the same player identity. This demonstrates fail-closed safety and same-world recovery for this dynamic-registration race. It does not dynamically hand the admitted action to Java; that behavior remains an explicit compatibility gap, and this is not general Fabric/Mixin/Create compatibility or M3 completion."
                if late_callback_write_fence_profile
                else "one offline headless Protocol 763 client durably broke an adjacent Glass cell, then paused its second action after the exact Rust-authorized START. A separately loaded Fabric Mod registered PlayerBlockBreakEvents.AFTER during that START/STOP window; the bridge cancelled the matching uncommitted Rust START and selected reason-specific Java fallback before world commit. The real callback changed both the previously Rust-tracked cell and a distinct Java-owned cell to Gold while no Rust mutation was pending; Vanilla broke the second Glass cell and both actions received their durability receipts. A fresh same-world reload restored Java ownership without a Rust cell checkpoint; the server read back the fallback Air target and Protocol 763 Chunk Data showed Gold, Air, Gold for all three cells with the same synthetic player UUID. This proves this exact callback-registration race and persistence cut only; it does not prove arbitrary Mod/Create compatibility, physical power-loss behavior, or M3 Exit."
                if player_break_callback_fallback_replan_profile
                else "one offline headless Protocol 763 client durably broke an adjacent Glass cell, after which an independent Fabric Mod registered a real PlayerBlockBreakEvents.AFTER callback. The Fabric ArrayBackedEvent mixin observed that interest before the next action START, and Rust selected the reason-specific Java fallback receipt for the next exact Glass baseline. The Java callback successfully changed the earlier Rust-owned cell and a distinct Java-owned same-chunk cell to Gold while no Rust mutation was pending; Vanilla broke the second Glass cell and both actions received their durability receipts. A fresh same-world reload restored Java ownership without a Rust cell checkpoint; the server read back the fallback Air target and Protocol 763 chunk data showed Gold, Air, Gold for all three cells with the same synthetic player UUID. This proves this exact callback-interest routing and persistence cut only; it does not prove arbitrary Mod/Create compatibility, physical power-loss behavior, or M3 Exit."
                if player_break_callback_fallback_profile
                else "one offline, headless Protocol 763 player completed a forced Glass-to-Air receipt, then the exact unpermitted Fabric callback transferred that cell to Java and set the Gold baseline. The same client observed Gold and began a second break. The installed Fabric process halted immediately after Vanilla's Java-owned version-three Gold-to-Air setter returned, before region force, a second durable receipt, or packet-gate release. A recovery-only runtime discarded that unreceipted intent, kept Java ownership with an empty Rust checkpoint, and both the server and Protocol 763 Chunk Data read back forced Gold for the same world and player UUID. This proves this named software-halt boundary and recovery path only; it does not prove power-loss behavior, arbitrary Mod/Create compatibility, or M3 Exit."
                if offline_durable_java_fallback_after_write_crash_profile
                else f"one headless loopback Protocol 763 player broke fixture Glass while an opt-in libc shim delayed the exact region write by {M3_REGION_WRITE_DELAY_MS // 1000} seconds and the participant force/readback worker by {M3_PARTICIPANT_DURABILITY_DELAY_MS // 1000} seconds. The connected client answered a deferred-tick KeepAlive during the combined save I/O window; captured JVM dumps showed the Minecraft Server thread running or in its normal tick wait, the StorageIoWorker in the real pwrite path, and participant force/readback on its bounded worker. Rust withheld action packets until the exact participant readback and durable receipt, and the same world/player inventory and Air block were read back after restart. This one injected local storage delay does not prove licensed authentication, arbitrary Mod/Create compatibility, sustained production I/O behavior, visual world review, or M3 Exit"
                if live_tick_save_delay_profile
                else
                "one offline Protocol 763 session disconnected 250 ms after STOP while the exact playerdata force was delayed for five seconds. The live Fabric server deferred connection close and tick admission through the matching playerdata receipt and durable world receipt, released the gate, then retired the session; a recovery-only runtime and headless client read back Air and the Diamond callback inventory in the same world for the same player UUID. The action client's disconnect preceded its inventory packet, so same-world recovery supplies that inventory observation. Java remained the physical writer. This does not prove licensed Mojang account authentication, arbitrary Mod/Create compatibility, visual world review, power-loss behavior, or M3 Exit"
                if offline_playerdata_close_deferral_profile
                else
                "one offline Protocol 763 inventory-callback action reached the exact vanilla playerdata force/readback, then Rust deliberately rejected a receipt with a mismatched operation sequence. The action failed closed before world durability receipt or packet release; a fresh same-world recovery read back Glass and empty inventory for the same player UUID. Java remained the physical writer. This proves this injected receipt-refusal path only, not power-loss behavior, licensed authentication, arbitrary Mod/Create compatibility, or M3 Exit"
                if offline_durable_inventory_callback_playerdata_receipt_rejection
                else
                "one offline headless Protocol 763 session broke the same Glass cell twice. After the first Rust durable receipt, a separately loaded Fabric Mod with no Rust write permit used ServerWorld.setBlockState to replace the exact tracked Air cell with Gold; participant readback and Rust checkpoint invalidation transferred that cell to Java before the setter. The same client observed the exact Gold state and broke it through the bounded version 3 Java-fallback receipt, whose Vanilla Air write and second durable receipt were correlated. A same-world restart restored Java ownership with an empty Rust checkpoint and verified Air from the server and Protocol 763 Chunk Data without a Rust cell restore. This proves this named fallback and callback path only; it does not prove arbitrary Mod/Create compatibility, production authentication, power-loss behavior, or M3 Exit"
                if offline_durable_java_fallback_profile
                else
                "one offline, headless Protocol 763 player broke two adjacent Glass cells over one Rust-bridged Fabric session. Each cell received its own exact Rust durable world receipt before its action packets were released; after a same-world restart, Rust restored the complete two-cell authority checkpoint and Java plus Protocol 763 Chunk Data reported both cells as Air without fixture writes. Java remained the physical world writer. This bounded run proves the two-cell Vanilla break and recovery path only; it does not prove placement, arbitrary Mod/Create compatibility, power-loss behavior, licensed authentication, visual review, or M3 Exit"
                if offline_durable_sequential_break_profile
                else
                participant_force_failure_scope(participant_force_failure_boundary)
                if offline_participant_force_failure_profile
                else
                "one offline loopback Protocol 763 Fabric inventory callback reached the exact asynchronous region durability worker. Rust accepted the correlated action, inventory callback, and forced playerdata readback receipts, then the injected region-file or region-directory force failed before the durable world receipt or action packet gate released. A fresh same-world restart promoted and forced the retained WAL after-image, then independently verified Air in Protocol 763 chunk data and Diamond in the same player's saved inventory. This is local injected-force evidence only; it does not prove power-loss behavior, arbitrary Mod/Create compatibility, licensed authentication, visual review, or M3 Exit"
                if offline_region_force_failure_profile
                else
                "one offline loopback Protocol 763 session exercised a real installed Fabric 1.20.1 server and its separately loaded PlayerBlockBreakEvents.AFTER inventory Mod; Rust durably committed the exact callback playerdata readback and Glass-to-Air world receipt before releasing packets, then a fresh recovery-only runtime read back the same saved world, Air block, and Diamond inventory for the same synthetic player UUID. Java remained the physical world and inventory writer. This does not prove licensed Mojang account authentication, arbitrary Mod/Create compatibility, visual world review, or M3 Exit"
                if offline_durable_inventory_callback_and_reload
                else
                "one offline loopback Protocol 763 session reached the exact vanilla playerdata file-force call for a Fabric inventory callback. Rust accepted one correlated non-durable action/world snapshot and one inventory-callback receipt; the injected playerdata-file force failure occurred before playerdata readback, so no Rust playerdata participant receipt, durable world-commit receipt, or action packet was released. Same-world restart discarded the uncommitted WAL and restored Glass plus empty inventory for the same synthetic UUID. This demonstrates local error-path recovery only, not power-loss behavior, broad Mod/Create compatibility, or M3 Exit"
                if offline_durable_inventory_callback_playerdata_file_force_failure
                else
                "one offline Protocol 763 callback action halted after the exact canonical vanilla playerdata file and directory were forced and read back but before region durability or receipt release; a fresh recovery-only runtime discarded the unreceipted WAL intent, proved the same offline UUID's empty inventory and saved Glass state via chunk data from a headless client, while Java remained the physical world writer. This does not prove general Mod/Create compatibility or M3 Exit"
                if offline_durable_inventory_callback_after_playerdata_force_crash
                else
                "one separate Fabric Mod PlayerBlockBreakEvents.AFTER callback adding exactly one diamond to player slot zero under a versioned Rust permit, read-only Rust receipt, immediate Protocol 763 inventory packet, normal playerdata save, and same-world/same-player restart readback; Java remains the inventory writer and this does not claim arbitrary Mod compatibility or M3 Exit"
                if inventory_callback_profile
                else
                "one offline Protocol 763 Glass-to-Air action, same-UUID reconnect to the same live server, immediate Air readback, normal save, and same-world restart readback; Rust session generations advance 1→2, Java remains the physical world writer, and this does not claim general Hybrid or M3 Exit"
                if reconnect_profile
                else "one offline Protocol 763 Glass-to-Air action through Rust sequence and world-receipt validation, Java projection, same-client observation, normal save, same-world restart, and saved-state readback; Java remains the physical world writer and this does not claim general Hybrid or M3 Exit"
                if args.player_action_and_reload
                else "one offline Protocol 763 session through Rust transport into an installed Fabric 1.20.1 server; this does not claim Rust world mutation or M3 Exit"
            ),
        }
        report_path = evidence / "result.json"
        report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        result_marker = (
            "M3_INSTALLED_DURABLE_DIMENSION_TRAVEL_AND_ACTION_RELOAD_OK"
            if dimension_travel_durable_action_profile
            else "M3_INSTALLED_PLAYER_SESSION_DIMENSION_TRAVEL_OK"
            if player_session_dimension_travel_profile
            else "M3_INSTALLED_CONCURRENT_ACTION_DURABLE_RECEIPT_START_PROMOTION_AND_RELOAD_OK"
            if concurrent_action_durable_receipt_promotion_profile
            else "M3_INSTALLED_CONCURRENT_ACTION_START_PROMOTION_DURABLE_CALLBACK_AND_RELOAD_OK"
            if concurrent_action_start_promotion_profile
            else "M3_INSTALLED_CONCURRENT_ACTION_START_TIMEOUT_FAIL_CLOSED_AND_RECOVERY_OK"
            if concurrent_action_start_timeout_profile
            else "M3_INSTALLED_DUPLICATE_START_FAIL_CLOSED_AND_RECOVERY_OK"
            if duplicate_start_failure_profile
            else "M3_INSTALLED_LATE_CALLBACK_WRITE_FENCE_AND_RECOVERY_OK"
            if late_callback_write_fence_profile
            else "M3_INSTALLED_OFFLINE_PLAYERDATA_FILE_FORCE_FAILURE_RECOVERY_OK"
            if offline_durable_inventory_callback_playerdata_file_force_failure
            else "M3_INSTALLED_OFFLINE_PLAYERDATA_RECEIPT_REJECTION_RECOVERY_OK"
            if offline_durable_inventory_callback_playerdata_receipt_rejection
            else "M3_INSTALLED_OFFLINE_PARTICIPANT_FORCE_FAILURE_RECOVERY_OK"
            if offline_participant_force_failure_profile
            else "M3_INSTALLED_OFFLINE_REGION_FORCE_FAILURE_RECOVERY_OK"
            if offline_region_force_failure_profile
            else "M3_INSTALLED_OFFLINE_PLAYERDATA_CLOSE_DEFERRAL_RECOVERY_OK"
            if offline_playerdata_close_deferral_profile
            else "M3_INSTALLED_OFFLINE_PLAYERDATA_FORCE_CRASH_RECOVERY_OK"
            if offline_durable_inventory_callback_after_playerdata_force_crash
            else "M3_INSTALLED_OFFLINE_JAVA_FALLBACK_AFTER_WRITE_CRASH_RECOVERY_OK"
            if offline_durable_java_fallback_after_write_crash_profile
            else "M3_INSTALLED_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN_AND_RECOVERY_OK"
            if player_break_callback_fallback_replan_profile
            else "M3_INSTALLED_PLAYER_BREAK_CALLBACK_FALLBACK_AND_RECOVERY_OK"
            if player_break_callback_fallback_profile
            else "M3_INSTALLED_OFFLINE_DURABLE_SEQUENTIAL_BLOCK_BREAK_AND_RECOVERY_OK"
            if offline_durable_sequential_break_profile
            else "M3_INSTALLED_OFFLINE_DURABLE_JAVA_FALLBACK_BREAK_AND_RECOVERY_OK"
            if offline_durable_java_fallback_profile
            else "M3_INSTALLED_OFFLINE_DURABLE_INVENTORY_CALLBACK_AND_RELOAD_OK"
            if offline_durable_inventory_callback_and_reload
            else "M3_INSTALLED_PLAYER_SESSION_OK"
        )
        print(f"{result_marker} report={report_path} sha256={sha256(report_path)}")
        if observer_report_source.exists():
            observer_report_source.unlink()
            observer_report_source.with_name(observer_report_source.name + ".lock").unlink(missing_ok=True)
    finally:
        if process is not None and not terminate_profile_runtime_group(process):
            raise TimeoutError(f"installed M3 runtime process group PGID={process.pid} remained alive after SIGKILL")
        if not args.keep_fixture and fixture.is_dir():
            remove_owned_fixture(fixture)


if __name__ == "__main__":
    main()

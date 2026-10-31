#!/usr/bin/env python3
"""Run the opt-in M3 transport command against an isolated installed Fabric server."""

import argparse
from contextlib import redirect_stdout
import errno
import fcntl
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import shlex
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
OBSERVER_REPORT_RESERVED = "RS_FABRIC_M3_OBSERVER_REPORT_RESERVED path="
SERVER_PROPERTIES_SNAPSHOT_APPLIED = "RS_FABRIC_M3_SERVER_PROPERTIES_SNAPSHOT_APPLIED"
JAVA_LISTENER_VERIFIED = "RS_FABRIC_M3_JAVA_SERVER_LISTENER_VERIFIED"
PLAYER_ACTION_RECEIPTS_ACCEPTED = "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count=1 required=1"
M3_REGION_WRITE_DELAY_STARTED = "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED "
M3_REGION_WRITE_DELAY_COMPLETED = "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED "
M3_REGION_WRITE_DELAY_INTERRUPTED = "RS_FABRIC_M3_REGION_WRITE_DELAY_INTERRUPTED "
M3_REGION_WRITE_COMPLETED = "RS_FABRIC_M3_REGION_WRITE_COMPLETED "
M3_REGION_WRITE_DELAY_MS = 52000
M3_FUSE_WRITE_STARTED = "RS_FABRIC_M3_FUSE_KERNEL_WRITE_STARTED "
M3_FUSE_WRITE_COMPLETED = "RS_FABRIC_M3_FUSE_KERNEL_WRITE_COMPLETED "
M3_FUSE_WRITE_FORCED_ERROR = "RS_FABRIC_M3_FUSE_KERNEL_WRITE_FORCED_ERROR "
M3_CROSS_DIMENSION_CLIENT_HOLD_OPEN_SECONDS = 75
M3_CROSS_DIMENSION_TEST_POSITION = (512, 80, 0)
# Mirrors runtime-rust/src/m3_player_transport.rs::REQUIRED_ACKNOWLEDGED_TICKS.
M3_REQUIRED_ACKNOWLEDGED_TICKS = 40
PLAYER_ACTION_WORLD_SNAPSHOT = "RS_FABRIC_M3_RUST_WORLD_SNAPSHOT_ACCEPTED "
PLAYER_ACTION_WORLD_CHANGE = "RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE "
PLAYER_ACTION_DURABLE_INTENT = "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_INTENT_PERSISTED "
PLAYER_ACTION_BASELINE_PREPARED = "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED "
PLAYER_ACTION_DURABLE_COMMIT_STAGED = "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED "
PLAYER_ACTION_DURABILITY_GATE_ARMED = "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED "
PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY = "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY "
WORLD_COMMIT_DURABLE_ACCEPTED = "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED "
WORLD_DURABLE_RECEIPT = "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT "
WORLD_DURABLE_RECEIPT_SCOPE = "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT_SCOPE "
WORLD_AUTHORITY_CHECKPOINT_ENCODED = "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_ENCODED "
WORLD_AUTHORITY_JAVA_FALLBACK = "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK "
WORLD_COMMIT_INTENT_RECOVERED = "RS_FABRIC_M3_WORLD_COMMIT_INTENT_RECOVERED "
WORLD_COMMIT_RECOVERY_RESOLVED = "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED "
PLAYER_ACTION_DURABILITY_GATE_RELEASED = "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED "
PLAYER_ACTION_PERSISTENCE_RELOADED = "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
INVENTORY_CALLBACK_MOD_LOADED = "RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED "
INVENTORY_CALLBACK_COMMITTED = "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_COMMITTED "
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
RUST_PLAYER_COMPLETE = "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE "
RUST_PLAYER_RETIRED = "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED "
ONLINE_AUTH_MODE = "RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE "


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
                r"reason=tracked-rust-cell-java-write-could-not-be-transferred"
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
        r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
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
            r"dimension_worker_barrier_completed=true marker_write_included=true "
            r"participant_readback=true participant_wal_cleared=true participant_file_force=true "
            r"participant_directory_force=true region_file_force=true region_directory_force=true "
            r"receipt_participant_file_force=true receipt_participant_directory_force=true "
            r"receipt_region_file_force=true receipt_region_directory_force=true chunk_clean_at_region_save=true "
            r"digest=([0-9a-f]{64}) durable=true",
            durable_receipts[0].strip(),
        )
        receipt_scope = re.fullmatch(
            r"sequence=(\d+) revision=(\d+) receipt_scope=validated_exact_participants dimension_worker_scope=per_dimension "
            r"whole_world_flush_required=false global_flush=false dimension_worker_barrier_completed=true marker_write_included=true "
            r"world_commit_participant_and_region_forced=true playerdata_forced_if_transition=true "
            r"persisted_state_readback=true",
            receipt_scopes[0].strip(),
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
            and int(receipt_scope.group(1)) == int(durable_receipt.group(2))
            and int(receipt_scope.group(2)) == int(durable_receipt.group(3))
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
        receipt_scopes = _marker_payloads(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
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
            or receipt_scopes
            or releases
            or len(force_crashes) != 1
            or "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED" in runtime_output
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
        receipt_scopes = _marker_payloads(runtime_output, WORLD_DURABLE_RECEIPT_SCOPE)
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
            or receipt_scopes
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
            WORLD_DURABLE_RECEIPT_SCOPE,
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
            r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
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
            r"slot=0 item=minecraft:diamond count=1 entries=1 playerdata_uuid_match=true "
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
        r"dimension_worker_barrier_completed=true marker_write_included=true region_file_force=true region_directory_force=true exact_chunk_entry=true",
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
        WORLD_DURABLE_RECEIPT_SCOPE,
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
            if fault_boundary == "playerdata-force-before-region-force"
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
            rf"player_uuid=({uuid_pattern}) outcome=discarded inventory=empty "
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
                "exact player's empty inventory"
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
            "samePlayerUuid": True,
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


def verify_offline_playerdata_force_crash_recovery(runtime_output, client_output, client_report, previous_action):
    """Prove discarded playerdata/world intent recovery restored the same offline player's Glass state."""
    durable_intent = previous_action.get("durableIntent")
    callback = previous_action.get("inventoryCallback")
    if (
        not isinstance(durable_intent, dict)
        or previous_action.get("durableReceipt") is not False
        or previous_action.get("expectedFaultBoundary") != "playerdata-force-before-region-force"
        or previous_action.get("forcedPlayerDataReadback") is not True
        or previous_action.get("regionFileForce") is not False
        or previous_action.get("processExitCode") != 86
        or not isinstance(callback, dict)
    ):
        raise RuntimeError("offline playerdata recovery requires the exact verified pre-region crash boundary")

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
    expected_state = previous_action.get("initialGlassStateId")
    if (
        len(expected_position) != 3
        or any(type(value) is not int for value in expected_position)
        or type(expected_state) is not int
        or expected_state <= 0
        or re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", expected_player) is None
    ):
        raise RuntimeError("offline playerdata recovery has an invalid exact player or Glass state")
    readback = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        + rf"block=minecraft:glass state_id=({expected_state}) loaded=true write=false view_match=(true|false) "
        + rf"exact_player=true player_uuid=({re.escape(expected_player)})",
        readbacks[0] if len(readbacks) == 1 else "",
    )
    world_id, world_name = installed_world_identity(runtime_output, "offline playerdata crash recovery")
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
        or not any(line.startswith(INVENTORY_SYNC_RECEIVED) and "all_slots_empty=true" in line for line in client_output.splitlines())
        or any(marker in runtime_output for marker in forbidden)
    ):
        raise RuntimeError("offline crash recovery did not rejoin the same world/player with a read-only Glass reload")

    playerdata_recovery = _verify_discarded_callback_fault_wal_recovery(
        runtime_output,
        previous_action,
    )
    client_login = client_report.get("login") if isinstance(client_report, dict) else None
    client_inventory_updates = (
        client_login.get("inventoryUpdates") if isinstance(client_login, dict) else None
    )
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
        "offline crash recovery",
    )
    if client_chunk.get("position") != list(expected_position):
        raise RuntimeError("offline recovery client chunk report does not cover the exact interrupted action cell")
    return {
        "recoveryOnlyCapability": True,
        "sameWorld": True,
        "samePlayerUuid": True,
        "durableIntentOutcome": playerdata_recovery["outcome"],
        "playerdataRecovery": playerdata_recovery["playerdataRecovery"],
        "savedGlassReadbackWithoutWrite": True,
        "savedGlassReadbackViewMatch": readback.group(5) == "true",
        "emptyInventoryPacketsObserved": len(client_inventory_updates),
        "sameClientIdentitySawGlassInChunkData": True,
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
        WORLD_DURABLE_RECEIPT_SCOPE,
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
        + r"global_flush=false dimension_worker_barrier_completed=true marker_write_included=true participant_readback=true participant_wal_cleared=true "
        + r"participant_file_force=true participant_directory_force=true region_file_force=true "
        + r"region_directory_force=true receipt_participant_file_force=true "
        + r"receipt_participant_directory_force=true receipt_region_file_force=true "
        + r"receipt_region_directory_force=true chunk_clean_at_region_save=true digest=[0-9a-f]{64} "
        + r"durable=true",
        durable_receipts[0] if len(durable_receipts) == 1 else "",
    )
    receipt_scope_match = re.fullmatch(
        re.escape(WORLD_DURABLE_RECEIPT_SCOPE)
        + r"sequence=(\d+) revision=(\d+) receipt_scope=validated_exact_participants dimension_worker_scope=per_dimension "
        + r"whole_world_flush_required=false global_flush=false dimension_worker_barrier_completed=true marker_write_included=true "
        + r"world_commit_participant_and_region_forced=true playerdata_forced_if_transition=true "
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


def m3_observed_report_markers(candidates, log_contents):
    """Return profile markers actually present in the retained run logs."""
    return [
        marker
        for marker in dict.fromkeys(candidates)
        if any(marker in log_content for log_content in log_contents)
    ]


def m3_runtime_report_markers(
    runtime_output,
    *,
    include_session_completion,
    include_player_action,
    include_inventory_callback,
    include_region_write_delay,
    include_durable_inventory,
    after_receipt_crash,
    shutdown_deadline,
    playerdata_force_crash=False,
):
    """Summarize markers from the action runtime without conflating recovery logs."""
    candidates = [
        WORLD_READY,
        SERVER_PROPERTIES_SNAPSHOT_APPLIED,
        JAVA_LISTENER_VERIFIED,
        TRANSPORT_READY,
    ]
    if include_session_completion:
        candidates.extend((SESSION_COMPLETE, PROFILE_COMPLETE))
    if include_player_action:
        if not after_receipt_crash and not playerdata_force_crash:
            candidates.append(PLAYER_ACTION_RECEIPTS_ACCEPTED)
        candidates.extend(
            (
                PLAYER_ACTION_WORLD_SNAPSHOT,
                "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED",
                PLAYER_ACTION_PERSISTENCE_RELOADED,
            )
        )
    if include_inventory_callback:
        candidates.extend(
            (INVENTORY_CALLBACK_COMMITTED, "inventory_callback_receipt=v1:", INVENTORY_SYNC_RECEIVED)
        )
    if include_region_write_delay:
        candidates.extend((
            M3_REGION_WRITE_DELAY_STARTED,
            M3_REGION_WRITE_DELAY_COMPLETED,
            M3_FUSE_WRITE_STARTED,
            M3_FUSE_WRITE_COMPLETED,
            M3_FUSE_WRITE_FORCED_ERROR,
        ))
    if include_durable_inventory:
        candidates.extend((
            PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY,
            PLAYER_ACTION_BASELINE_PREPARED,
            PLAYER_ACTION_DURABLE_INTENT,
            PLAYER_ACTION_DURABILITY_GATE_ARMED,
            PLAYER_ACTION_DURABLE_COMMIT_STAGED,
        ))
        if playerdata_force_crash:
            candidates.extend((
                "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED",
                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK",
                "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED",
            ))
        else:
            candidates.extend((
                WORLD_COMMIT_DURABLE_ACCEPTED,
                WORLD_DURABLE_RECEIPT_SCOPE,
                WORLD_DURABLE_RECEIPT,
                (
                    "RS_FABRIC_M3_PLAYER_ACTION_AFTER_DURABLE_RECEIPT_CRASH_INJECTED"
                    if after_receipt_crash
                    else PLAYER_ACTION_DURABILITY_GATE_RELEASED
                ),
            ))
    if shutdown_deadline:
        candidates.extend(
            (
                "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED ",
                "RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED ",
                "[Server thread/INFO]: Saving chunks for level '",
                "RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED ",
            )
        )
    return m3_observed_report_markers(candidates, [runtime_output])


def m3_observer_report_missing_reason(*, after_receipt_crash, shutdown_deadline, playerdata_force_crash=False):
    if shutdown_deadline:
        return "the M3 server-stop deadline terminated the process before the startup observer shutdown flush"
    if after_receipt_crash:
        return "the intentional Runtime.halt bypassed the startup observer shutdown flush"
    if playerdata_force_crash:
        return "the intentional playerdata-force Runtime.halt bypassed the startup observer shutdown flush"
    raise ValueError("a missing observer report is only expected for an explicit abrupt-termination profile")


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


def inventory_probe_mod_artifacts(build_artifact, fixture_directory):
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
    return {
        "buildArtifact": build_fingerprint,
        "fixtureCopy": fixture_fingerprint,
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


def build_m3_region_fuse_kernel_stall(cache_root):
    if not sys.platform.startswith("linux"):
        raise RuntimeError("M3 FUSE kernel-stall verification requires Linux")
    if sys.maxsize <= 2**32 or os.uname().machine.lower() not in ("x86_64", "amd64"):
        raise RuntimeError("M3 FUSE kernel-stall verification requires 64-bit x86_64 Linux")
    compiler = shutil.which(os.environ.get("CC", "cc"))
    pkg_config = shutil.which("pkg-config")
    if compiler is None or pkg_config is None:
        raise RuntimeError("M3 FUSE kernel-stall verification requires cc, pkg-config, and libfuse3-dev")
    source = REPOSITORY / "scripts" / "test" / "m3-region-fuse-kernel-stall.c"
    if not source.is_file() or source.is_symlink():
        raise RuntimeError(f"M3 FUSE kernel-stall helper is missing or unsafe: {source}")
    package = subprocess.run(
        [pkg_config, "--cflags", "--libs", "fuse3"],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if package.returncode != 0:
        raise RuntimeError(
            "M3 FUSE kernel-stall verification requires libfuse3-dev discoverable by pkg-config: "
            f"{package.stdout.strip()}"
        )
    output_directory = Path(cache_root) / "m3-fuse-kernel-stall-build"
    output_directory.mkdir(parents=True, exist_ok=True)
    if output_directory.is_symlink():
        raise RuntimeError(f"M3 FUSE helper cache directory must not be a symlink: {output_directory}")
    output = output_directory / "m3-region-fuse-kernel-stall"
    temporary_output = output_directory / "m3-region-fuse-kernel-stall.tmp"
    if output.is_symlink() or temporary_output.is_symlink():
        raise RuntimeError("M3 FUSE helper artifacts must not be symlinks")
    temporary_output.unlink(missing_ok=True)
    completed = subprocess.run(
        [compiler, "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2", "-pthread", str(source),
         "-o", str(temporary_output), *shlex.split(package.stdout)],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if completed.returncode != 0:
        temporary_output.unlink(missing_ok=True)
        raise RuntimeError(f"M3 FUSE kernel-stall helper failed to compile: {completed.stdout.strip()}")
    temporary_output.chmod(0o700)
    temporary_output.replace(output)
    if output.is_symlink() or not output.is_file() or not os.access(output, os.X_OK):
        raise RuntimeError("M3 FUSE kernel-stall helper output is not an executable regular file")
    return output


def prepare_m3_fuse_kernel_stall_world(fixture, world_name):
    if (
        not isinstance(world_name, str)
        or not world_name
        or world_name in {".", ".."}
        or Path(world_name).is_absolute()
        or Path(world_name).name != world_name
        or "/" in world_name
        or "\\" in world_name
    ):
        raise RuntimeError("M3 FUSE kernel-stall fixture requires a single safe level name")
    fixture = Path(fixture)
    if fixture.is_symlink() or not fixture.is_dir():
        raise RuntimeError("M3 FUSE kernel-stall fixture root must be a real directory")
    world_root = fixture / world_name
    world_root.mkdir(mode=0o700, exist_ok=False)
    world_id = uuid.uuid4()
    identity = world_root / ".rs-fabric-world-identity.json"
    identity_bytes = json.dumps(
        {"schema_version": 1, "world_id": str(world_id)},
        separators=(",", ":"),
    ).encode("ascii")
    descriptor = os.open(
        identity,
        os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_CLOEXEC | getattr(os, "O_NOFOLLOW", 0),
        0o600,
    )
    try:
        remaining = memoryview(identity_bytes)
        while remaining:
            written = os.write(descriptor, remaining)
            if written <= 0:
                raise OSError("M3 world identity fixture write made no progress")
            remaining = remaining[written:]
        os.fsync(descriptor)
    finally:
        os.close(descriptor)
    region = world_root / "region"
    region.mkdir(mode=0o700, exist_ok=False)
    world_descriptor = os.open(
        world_root,
        os.O_RDONLY | getattr(os, "O_DIRECTORY", 0) | getattr(os, "O_NOFOLLOW", 0),
    )
    try:
        os.fsync(world_descriptor)
    finally:
        os.close(world_descriptor)
    return {"worldRoot": world_root, "regionDirectory": region, "worldId": str(world_id)}


def start_m3_fuse_region_mount(helper, mountpoint, backing, control_root, environment, runtime_log):
    helper = Path(helper)
    mountpoint = Path(mountpoint)
    backing = Path(backing)
    control_root = Path(control_root)
    if helper.is_symlink() or not helper.is_file() or not os.access(helper, os.X_OK):
        raise RuntimeError("M3 FUSE helper must be an executable regular file")
    if mountpoint.is_symlink() or not mountpoint.is_dir() or any(mountpoint.iterdir()):
        raise RuntimeError("M3 FUSE region mountpoint must be a real empty directory")
    if control_root.is_symlink() or not control_root.is_dir():
        raise RuntimeError("M3 FUSE control directory must be a real directory")
    helper = helper.resolve(strict=True)
    mountpoint = mountpoint.resolve(strict=True)
    control_root = Path(control_root).resolve(strict=True)
    backing.mkdir(mode=0o700, parents=False, exist_ok=False)
    if backing.is_symlink() or not backing.is_dir() or any(backing.iterdir()):
        raise RuntimeError("M3 FUSE region backing store must be a new empty directory")
    if runtime_log.is_symlink():
        raise RuntimeError("combined M3 runtime/FUSE log must not be a symlink")
    runtime_log.touch(exist_ok=False)
    fuse_environment = environment.copy()
    fuse_environment.update(
        {
            "RS_FABRIC_M3_FUSE_BACKING_ROOT": str(backing.resolve(strict=True)),
            "RS_FABRIC_M3_FUSE_MOUNTPOINT": str(mountpoint),
            "RS_FABRIC_M3_FUSE_CONTROL_ROOT": str(control_root),
            "RS_FABRIC_M3_FUSE_SECOND_WAIT_MS": "120000",
        }
    )
    with runtime_log.open("ab", buffering=0) as log:
        process = subprocess.Popen(
            [str(helper), str(mountpoint)],
            cwd=REPOSITORY,
            env=fuse_environment,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=log,
            start_new_session=True,
        )
    try:
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            if process.poll() is not None:
                raise RuntimeError(
                    f"M3 FUSE helper exited with {process.returncode} before mounting:\n"
                    f"{read_recent(runtime_log, limit=16000)}"
                )
            if os.path.ismount(mountpoint):
                return process
            time.sleep(0.05)
        raise TimeoutError(
            f"M3 FUSE region mount did not become active:\n{read_recent(runtime_log, limit=16000)}"
        )
    except BaseException:
        stop_m3_fuse_region_mount(process, mountpoint, control_root)
        raise


def verify_m3_fuse_region_mount_contract(mountpoint, backing, runtime_log):
    """Verify file reopen, directory fsync, and complete repeatable listings before server startup."""
    mountpoint = Path(mountpoint).resolve(strict=True)
    backing = Path(backing).resolve(strict=True)
    probe_name = f".rs-fabric-fuse-contract-{uuid.uuid4().hex}"
    mounted_probe = mountpoint / probe_name
    backing_probe = backing / probe_name
    payload = b"m3-fuse-region-contract-v1\n"
    listing_prefix = f".rs-fabric-fuse-readdir-{uuid.uuid4().hex}-"
    listing_names = tuple(f"{listing_prefix}{index:04d}" for index in range(2048))
    readdir_marker = "RS_FABRIC_M3_FUSE_READDIR "
    initial_sync_markers = re.findall(
        r"^RS_FABRIC_M3_FUSE_DIRECTORY_FSYNC path=(\S+) datasync=([01]) monotonic_ns=(\d+)$",
        read_recent(runtime_log, limit=256 * 1024),
        re.MULTILINE,
    )
    initial_forwarded_sync_count = sum(
        row[0] == str(mountpoint) and row[1] == "0" for row in initial_sync_markers
    )
    initial_readdir_count = read_recent(runtime_log, limit=256 * 1024).count(readdir_marker)
    file_descriptor = None
    directory_descriptor = None
    created_listing_paths = []
    try:
        file_descriptor = os.open(
            mounted_probe,
            os.O_CREAT | os.O_EXCL | os.O_RDWR | os.O_CLOEXEC,
            0o600,
        )
        if os.write(file_descriptor, payload) != len(payload):
            raise OSError("M3 FUSE contract probe did not write its full payload")
        os.fsync(file_descriptor)
        os.close(file_descriptor)
        file_descriptor = None

        file_descriptor = os.open(
            mounted_probe,
            os.O_CREAT | os.O_RDWR | os.O_CLOEXEC,
            0o600,
        )
        if os.pread(file_descriptor, len(payload), 0) != payload:
            raise RuntimeError("M3 FUSE create-without-exclusive reopen did not preserve the file")
        os.fsync(file_descriptor)
        os.close(file_descriptor)
        file_descriptor = None

        directory_descriptor = os.open(
            mountpoint,
            os.O_RDONLY | getattr(os, "O_DIRECTORY", 0) | os.O_CLOEXEC,
        )
        os.fsync(directory_descriptor)
        os.unlink(mounted_probe)
        os.fsync(directory_descriptor)
        os.close(directory_descriptor)
        directory_descriptor = None
        if backing_probe.exists():
            raise RuntimeError("M3 FUSE contract probe was not removed from its exact backing directory")
        sync_markers = re.findall(
            r"^RS_FABRIC_M3_FUSE_DIRECTORY_FSYNC path=(\S+) datasync=([01]) monotonic_ns=(\d+)$",
            read_recent(runtime_log, limit=256 * 1024),
            re.MULTILINE,
        )
        forwarded_syncs = [
            row for row in sync_markers
            if row[0] == str(mountpoint) and row[1] == "0"
        ]
        new_forwarded_sync_count = len(forwarded_syncs) - initial_forwarded_sync_count
        if new_forwarded_sync_count < 2:
            raise RuntimeError(
                "M3 FUSE did not report both forced region-directory fsync operations for the contract probe"
            )
        for name in listing_names:
            backing_entry = backing / name
            descriptor = os.open(
                backing_entry,
                os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_CLOEXEC,
                0o600,
            )
            created_listing_paths.append(backing_entry)
            os.close(descriptor)
        expected_listing = set(listing_names)
        for scan in range(2):
            observed_listing = set(os.listdir(mountpoint))
            if observed_listing != expected_listing:
                missing = sorted(expected_listing - observed_listing)[:5]
                unexpected = sorted(observed_listing - expected_listing)[:5]
                raise RuntimeError(
                    "M3 FUSE directory listing did not return the complete independent backing set "
                    f"on scan {scan + 1}: count={len(observed_listing)} missing={missing} unexpected={unexpected}"
                )
        readdir_lines = [
            line
            for line in read_recent(runtime_log, limit=256 * 1024).splitlines()
            if line.startswith(readdir_marker)
        ]
        new_readdir_lines = readdir_lines[initial_readdir_count:]
        continued_batches = [
            line for line in new_readdir_lines
            if re.search(r"\boffset=[1-9]\d*\b", line)
        ]
        if len(new_readdir_lines) < 4 or not continued_batches:
            raise RuntimeError(
                "M3 FUSE listing probe did not demonstrate repeated scans and a nonzero continuation cookie: "
                f"batches={len(new_readdir_lines)} continued={len(continued_batches)}"
            )
    finally:
        if file_descriptor is not None:
            os.close(file_descriptor)
        if directory_descriptor is not None:
            os.close(directory_descriptor)
        try:
            mounted_probe.unlink(missing_ok=True)
        except OSError:
            pass
        for listing_path in created_listing_paths:
            try:
                listing_path.unlink(missing_ok=True)
            except OSError:
                pass
    if any(backing.iterdir()):
        raise RuntimeError("M3 FUSE contract probe left an unexpected entry in the empty region backing directory")
    return {
        "existingFileReopenWithCreateFlag": True,
        "backingDirectoryFsyncForwarded": True,
        "backingDirectoryFsyncCount": len(forwarded_syncs) - initial_forwarded_sync_count,
        "repeatableDirectoryListing": True,
        "multiBatchDirectoryContinuation": True,
        "directoryListingEntryCount": len(listing_names),
        "directoryListingScans": 2,
        "directoryListingContinuationBatchCount": len(continued_batches),
        "probeRemovedFromBackingDirectory": True,
        "regionBackingEmptyBeforeRuntimeStartup": True,
    }


def release_m3_fuse_region_writes(control_root):
    marker = Path(control_root) / "release-all-writes"
    if marker.is_symlink():
        raise RuntimeError("M3 FUSE release marker must not be a symlink")
    if not marker.exists():
        descriptor = os.open(
            marker,
            os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_CLOEXEC | getattr(os, "O_NOFOLLOW", 0),
            0o600,
        )
        try:
            os.fsync(descriptor)
        finally:
            os.close(descriptor)


def stop_m3_fuse_region_mount(process, mountpoint, control_root):
    if process is None:
        return
    release_m3_fuse_region_writes(control_root)
    mountpoint = Path(mountpoint)
    if os.path.ismount(mountpoint):
        fusermount = shutil.which("fusermount3")
        if fusermount is None:
            raise RuntimeError("cannot safely unmount M3 FUSE region: fusermount3 is unavailable")
        completed = subprocess.run(
            [fusermount, "-u", str(mountpoint)],
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=15,
        )
        if completed.returncode != 0 and os.path.ismount(mountpoint):
            raise RuntimeError(f"cannot unmount M3 FUSE region: {completed.stdout.strip()}")
    try:
        process.wait(timeout=15)
    except subprocess.TimeoutExpired:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)
    if os.path.ismount(mountpoint):
        raise RuntimeError(f"M3 FUSE region is still mounted: {mountpoint}")


def finalize_m3_runtime_log(runtime_log, *, fuse_process=None, fuse_stall_seed=None, fuse_control_root=None):
    """Stop every FUSE log writer before recording the final runtime-log identity."""
    runtime_log = Path(runtime_log)
    if fuse_process is not None:
        if not isinstance(fuse_stall_seed, dict) or fuse_control_root is None:
            raise RuntimeError("cannot finalize the M3 runtime log while FUSE cleanup identity is incomplete")
        stop_m3_fuse_region_mount(
            fuse_process,
            fuse_stall_seed["regionDirectory"],
            fuse_control_root,
        )
    if runtime_log.is_symlink() or not runtime_log.is_file():
        raise RuntimeError(f"final M3 runtime log must be a regular file: {runtime_log}")
    return {
        "path": runtime_log.name,
        "bytes": runtime_log.stat().st_size,
        "sha256": sha256(runtime_log),
    }


def world_authority_lock_available(world_root):
    descriptor = os.open(
        world_root,
        os.O_RDONLY | getattr(os, "O_DIRECTORY", 0) | getattr(os, "O_NOFOLLOW", 0),
    )
    try:
        try:
            fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            if error.errno in (errno.EACCES, errno.EAGAIN):
                return False
            raise
        fcntl.flock(descriptor, fcntl.LOCK_UN)
        return True
    finally:
        os.close(descriptor)


def kernel_fuse_write_matches_waiting_thread(
    request,
    thread_id,
    *,
    expected_target,
    expected_size,
    expected_offset,
):
    return (
        isinstance(request, dict)
        and request.get("callerTid") == int(thread_id)
        and os.path.normpath(str(request.get("target", "")))
        == os.path.normpath(str(expected_target))
        and request.get("size") == int(expected_size)
        and request.get("offset") == int(expected_offset)
    )


def parse_m3_fuse_write_started(runtime_output, request_number):
    matches = re.findall(
        rf"^RS_FABRIC_M3_FUSE_KERNEL_WRITE_STARTED request={int(request_number)} "
        r"target=(\S+) size=(\d+) offset=(-?\d+) wait_limit_ms=(\d+) "
        r"caller_tid=(\d+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    if len(matches) != 1:
        raise RuntimeError(f"M3 FUSE evidence lacks exactly one write request {request_number}")
    target, size, offset, wait_limit, caller_tid, started_ns = matches[0]
    return {
        "request": int(request_number),
        "target": target,
        "size": int(size),
        "offset": int(offset),
        "waitLimitMilliseconds": int(wait_limit),
        "callerTid": int(caller_tid),
        "startedMonotonicNs": int(started_ns),
    }


def java_thread_dump_stacks_for_native_tid(runtime_output, thread_name_prefix):
    headers = list(re.finditer(r'(?m)^"([^"\n]+)" #[^\n]*\n', runtime_output))
    stacks = []
    for index, header in enumerate(headers):
        name = header.group(1)
        if not name.startswith(thread_name_prefix):
            continue
        native_tid = re.search(r"\bnid=0x([0-9a-fA-F]+)\b", header.group(0))
        if native_tid is None:
            continue
        end = headers[index + 1].start() if index + 1 < len(headers) else len(runtime_output)
        stacks.append({
            "name": name,
            "nativeTid": int(native_tid.group(1), 16),
            "stack": runtime_output[header.end():end],
        })
    return stacks


def wait_for_kernel_fuse_write_thread(
    process_id,
    *,
    request,
    require_d_state,
    timeout_seconds=5,
):
    caller_tid = request.get("callerTid") if isinstance(request, dict) else None
    expected_target = request.get("target") if isinstance(request, dict) else None
    expected_size = request.get("size") if isinstance(request, dict) else None
    expected_offset = request.get("offset") if isinstance(request, dict) else None
    if (
        type(caller_tid) is not int
        or caller_tid <= 0
        or not isinstance(expected_target, str)
        or not Path(expected_target).is_absolute()
        or type(expected_size) is not int
        or expected_size <= 0
        or type(expected_offset) is not int
        or expected_offset < 0
    ):
        raise RuntimeError("M3 FUSE write marker has an invalid caller TID, path, size, or offset")
    expected_target = os.path.normpath(expected_target)
    deadline = time.monotonic() + timeout_seconds
    while time.monotonic() < deadline:
        task = Path(f"/proc/{process_id}/task/{caller_tid}")
        try:
            status_text = (task / "status").read_text(encoding="ascii")
            state_line = next(
                line for line in status_text.splitlines() if line.startswith("State:")
            )
            process_line = next(
                line for line in status_text.splitlines() if line.startswith("Tgid:")
            )
            wchan = (task / "wchan").read_text(encoding="ascii").strip()
            is_d_state = "D (" in state_line
            if (
                int(process_line.split(":", 1)[1].strip()) == int(process_id)
                and kernel_fuse_write_matches_waiting_thread(
                    request,
                    int(task.name),
                    expected_target=expected_target,
                    expected_size=expected_size,
                    expected_offset=expected_offset,
                )
                and wchan == "request_wait_answer"
                and (is_d_state or not require_d_state)
            ):
                return {
                    "pid": int(process_id),
                    "tid": int(task.name),
                    "state": state_line.split(":", 1)[1].strip(),
                    "wchan": wchan,
                    "waitObject": "fuse_request_wait_answer",
                    "uninterruptible": is_d_state,
                    "requestTarget": expected_target,
                    "requestSize": int(expected_size),
                    "requestOffset": int(expected_offset),
                    "requestCallerTid": int(caller_tid),
                    "fuseRequest": int(request["request"]),
                    "exactFuseRequestThread": True,
                }
        except (FileNotFoundError, PermissionError, StopIteration, UnicodeDecodeError):
            pass
        time.sleep(0.02)
    requirement = "uninterruptible FUSE write" if require_d_state else "blocked FUSE write"
    raise TimeoutError(f"M3 worker did not expose the matching FUSE {requirement} in /proc/{process_id}/task")


def verify_live_tick_region_write_delay(
    runtime_output,
    client_report,
    startup_sigquit_sent_monotonic_ns=None,
    kernel_stall_evidence=None,
):
    isolated_groups = re.findall(
        r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_PROCESS_GROUP_ISOLATED "
        r"supervisor_pgid=(\d+) worker_pid=(\d+) worker_pgid=(\d+) "
        r"parent_death=SIGKILL stdin=supervisor-relay$",
        runtime_output,
        re.MULTILINE,
    )
    forwarded_thread_dumps = re.findall(
        r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED "
        r"signal=SIGQUIT worker_pid=(\d+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    ready_markers = re.findall(
        r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_JVM_SIGNAL_HANDLERS_READY "
        r"worker_pid=(\d+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    if (
        len(isolated_groups) != 1
        or isolated_groups[0][1] != isolated_groups[0][2]
        or isolated_groups[0][0] == isolated_groups[0][2]
    ):
        raise RuntimeError("M3 worker was not isolated from the supervisor foreground process group")
    if len(ready_markers) != 1 or ready_markers[0][0] != isolated_groups[0][1]:
        raise RuntimeError("supervisor did not report exactly one ready JVM signal handler for its worker")
    expected_forward_count = 2 if startup_sigquit_sent_monotonic_ns is not None else 1
    if (
        len(forwarded_thread_dumps) != expected_forward_count
        or any(row[0] != isolated_groups[0][1] for row in forwarded_thread_dumps)
    ):
        raise RuntimeError(
            "supervisor did not forward the expected queued-startup and live foreground SIGQUIT signals exactly once"
        )
    ready_ns = int(ready_markers[0][1])
    forwarded_ns = [int(row[1]) for row in forwarded_thread_dumps]
    if any(timestamp <= ready_ns for timestamp in forwarded_ns):
        raise RuntimeError("supervisor forwarded SIGQUIT before JVM signal handlers were ready")

    startup_window = None
    if startup_sigquit_sent_monotonic_ns is not None:
        startup_started = re.findall(
            r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_STARTED "
            r"delay_ms=(\d+) monotonic_ns=(\d+)$",
            runtime_output,
            re.MULTILINE,
        )
        startup_ended = re.findall(
            r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_ENDED "
            r"monotonic_ns=(\d+)$",
            runtime_output,
            re.MULTILINE,
        )
        startup_sent_ns = int(startup_sigquit_sent_monotonic_ns)
        startup_window_started_marker = (
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_STARTED "
        )
        startup_window_ended_marker = (
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_ENDED "
        )
        process_group_marker = "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_PROCESS_GROUP_ISOLATED "
        ready_marker = "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_JVM_SIGNAL_HANDLERS_READY "
        startup_forwarded_marker = (
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED signal=SIGQUIT "
        )
        marker_positions = [
            runtime_output.find(startup_window_started_marker),
            runtime_output.find(startup_window_ended_marker),
            runtime_output.find(process_group_marker),
            runtime_output.find(ready_marker),
            runtime_output.find(startup_forwarded_marker),
        ]
        if (
            len(startup_started) != 1
            or len(startup_ended) != 1
            or int(startup_started[0][0]) != 3000
            or not int(startup_started[0][1]) <= startup_sent_ns < int(startup_ended[0])
            or startup_sent_ns >= ready_ns
            or int(forwarded_ns[0]) < int(startup_ended[0])
            or any(position < 0 for position in marker_positions)
            or marker_positions != sorted(marker_positions)
        ):
            raise RuntimeError(
                "startup SIGQUIT was not sent before worker creation and held until JVM readiness: "
                f"started={startup_started}, ended={startup_ended}, sent={startup_sent_ns}, "
                f"ready={ready_ns}, forwarded={forwarded_ns}"
            )
        startup_window = {
            "signalSentMonotonicNs": startup_sent_ns,
            "jvmSignalHandlersReadyMonotonicNs": ready_ns,
            "forwardedMonotonicNs": forwarded_ns[0],
            "sentBeforeWorkerSpawn": True,
            "sentBeforeJVMReadiness": True,
            "forwardedAfterJVMReadiness": True,
        }

    client_session = client_report.get("login") if isinstance(client_report, dict) else None
    action = (
        client_session.get("playerAction")
        if isinstance(client_session, dict)
        else (client_report.get("playerAction") if isinstance(client_report, dict) else None)
    )
    if kernel_stall_evidence is not None:
        fuse_started = parse_m3_fuse_write_started(runtime_output, 1)
        fuse_completed = re.findall(
            r"^RS_FABRIC_M3_FUSE_KERNEL_WRITE_COMPLETED request=1 "
            r"target=(\S+) bytes=(\d+) monotonic_ns=(\d+)$",
            runtime_output,
            re.MULTILINE,
        )
        started = [(
            "fuse-write-request",
            str(fuse_started["waitLimitMilliseconds"]),
            fuse_started["target"],
            str(fuse_started["startedMonotonicNs"]),
        )]
        completed = [
            ("fuse-write-request", started[0][1], row[0], row[2])
            for row in fuse_completed
        ] if started else []
    else:
        started = re.findall(
            r"^RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD "
            r"interface=(write|pwrite|pwrite64|writev) delay_ms=(\d+) target=(\S+) monotonic_ns=(\d+)$",
            runtime_output,
            re.MULTILINE,
        )
        completed = re.findall(
            r"^RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD "
            r"interface=(write|pwrite|pwrite64|writev) delay_ms=(\d+) target=(\S+) monotonic_ns=(\d+)$",
            runtime_output,
            re.MULTILINE,
        )
    if len(started) != 1 or len(completed) != 1:
        raise RuntimeError("live-tick save-delay run did not produce exactly one started and completed region write")
    if started[0][:3] != completed[0][:3] or started[0][1] != str(M3_REGION_WRITE_DELAY_MS):
        raise RuntimeError("live-tick save-delay markers do not identify the same exact 52-second region write")
    if kernel_stall_evidence is not None:
        first_wait = kernel_stall_evidence.get("firstWriteThread")
        if (
            not isinstance(first_wait, dict)
            or first_wait.get("wchan") != "request_wait_answer"
            or first_wait.get("uninterruptible") is not False
            or first_wait.get("pid") != int(isolated_groups[0][1])
            or first_wait.get("tid") != fuse_started["callerTid"]
            or first_wait.get("requestCallerTid") != fuse_started["callerTid"]
            or first_wait.get("requestTarget") != fuse_started["target"]
            or first_wait.get("requestSize") != fuse_started["size"]
            or first_wait.get("requestOffset") != fuse_started["offset"]
            or first_wait.get("exactFuseRequestThread") is not True
        ):
            raise RuntimeError(
                "first exact FUSE write request was not correlated to its caller TID, path, size, and offset"
            )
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
        r"dimension_worker_barrier_completed=true marker_write_included=true region_file_force=true "
        r"region_directory_force=true server_thread_wait=false$",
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
            "with force/readback ordering for the action chunk"
        )

    started_ns, completed_ns = int(started[0][3]), int(completed[0][3])
    delayed_write_forwarded = [timestamp for timestamp in forwarded_ns if started_ns < timestamp < completed_ns]
    if len(delayed_write_forwarded) != 1:
        raise RuntimeError("live region-write SIGQUIT was not forwarded exactly once during the delayed write")
    elapsed_ns = completed_ns - started_ns
    if not 52_000_000_000 <= elapsed_ns <= 90_000_000_000:
        raise RuntimeError(f"exact region write delay lasted {elapsed_ns / 1e9:.3f}s, expected 52–90s")

    keep_alives = action.get("keepAliveResponseMonotonicNs") if isinstance(action, dict) else None
    if not isinstance(keep_alives, list) or any(type(value) is not int or value <= 0 for value in keep_alives):
        raise RuntimeError("Protocol 763 action report lacks valid monotonic KeepAlive response timestamps")
    live_responses = [value for value in keep_alives if started_ns < value < completed_ns]
    if not live_responses:
        raise RuntimeError("Protocol 763 client sent no KeepAlive response during the exact delayed region write")

    keep_alive_sends = re.findall(
        r"^RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=(\d+) id=(\d+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    live_sends = [
        (int(keep_alive_id), int(sent_ns))
        for _, keep_alive_id, sent_ns in keep_alive_sends
        if started_ns < int(sent_ns) < completed_ns
    ]
    responses = action.get("keepAliveResponses") if isinstance(action, dict) else None
    if not isinstance(responses, list):
        raise RuntimeError("Protocol 763 action report lacks KeepAlive response identifiers")
    matching_live_responses = []
    for response in responses:
        if not isinstance(response, dict):
            raise RuntimeError("Protocol 763 action report contains an invalid KeepAlive response")
        keep_alive_id = response.get("id")
        response_ns = response.get("monotonicNs")
        if type(keep_alive_id) is not int or type(response_ns) is not int or response_ns <= 0:
            raise RuntimeError("Protocol 763 action report contains invalid KeepAlive response evidence")
        if started_ns < response_ns < completed_ns and any(
            sent_id == keep_alive_id and sent_ns < response_ns for sent_id, sent_ns in live_sends
        ):
            matching_live_responses.append(response)
    if not matching_live_responses:
        raise RuntimeError("no client KeepAlive reply matched a server heartbeat during the delayed region write")

    started_marker = (
        "RS_FABRIC_M3_FUSE_KERNEL_WRITE_STARTED request=1 "
        if kernel_stall_evidence is not None
        else M3_REGION_WRITE_DELAY_STARTED
    )
    completed_marker = (
        "RS_FABRIC_M3_FUSE_KERNEL_WRITE_COMPLETED request=1 "
        if kernel_stall_evidence is not None
        else M3_REGION_WRITE_DELAY_COMPLETED
    )
    started_position = runtime_output.index(started_marker)
    completed_position = runtime_output.index(completed_marker)
    write_completed = re.search(
        rf"(?m)^{re.escape(M3_REGION_WRITE_COMPLETED)}"
        rf"chunk_x={expected_chunk[0]} chunk_z={expected_chunk[1]} "
        r"dimension_worker_barrier_completed=true marker_write_included=true region_file_force=true "
        r"region_directory_force=true server_thread_wait=false$",
        runtime_output,
    )
    if write_completed is None or write_completed.start() < completed_position:
        raise RuntimeError("exact StorageIoWorker region write did not complete after the injected delay")
    directory_sync = None
    if kernel_stall_evidence is not None:
        expected_directory = str(Path(started[0][2]).parent)
        sync_markers = re.finditer(
            r"(?m)^RS_FABRIC_M3_FUSE_DIRECTORY_FSYNC path=(\S+) datasync=([01]) monotonic_ns=(\d+)$",
            runtime_output,
        )
        matching_syncs = [
            marker
            for marker in sync_markers
            if marker.group(1) == expected_directory
            and marker.group(2) == "0"
            and int(marker.group(3)) > completed_ns
            and completed_position < marker.start() < write_completed.start()
        ]
        if not matching_syncs:
            raise RuntimeError(
                "the FUSE-backed region directory was not successfully fsynced after the exact region write"
            )
        directory_sync = {
            "path": expected_directory,
            "datasync": False,
            "monotonicNs": int(matching_syncs[-1].group(3)),
            "forwardedToBackingDirectory": True,
        }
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
    if kernel_stall_evidence is not None:
        matching_native_threads = [
            row
            for row in java_thread_dump_stacks_for_native_tid(window, "IO-Worker-")
            if row["nativeTid"] == fuse_started["callerTid"]
        ]
        if len(matching_native_threads) != 1:
            raise RuntimeError(
                "JVM thread dump did not identify the exact FUSE caller TID as one IO-Worker"
            )
        io_stacks = [matching_native_threads[0]["stack"]]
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
    return {
        "targetRegionFile": started[0][2],
        "writeInterface": started[0][0],
        "storageIoWorkerNativeTid": (
            fuse_started["callerTid"] if kernel_stall_evidence is not None else None
        ),
        "delayMilliseconds": int(started[0][1]),
        "delayStartedMonotonicNs": started_ns,
        "delayCompletedMonotonicNs": completed_ns,
        "delayElapsedMilliseconds": elapsed_ns // 1_000_000,
        "keepAliveResponsesDuringDelay": len(live_responses),
        "matchedDeferredWorldTickKeepAliveResponses": len(matching_live_responses),
        "deferredWorldTickKeepAlivePacketsSent": len(live_sends),
        "firstKeepAliveResponseMonotonicNs": min(live_responses),
        "lastKeepAliveResponseMonotonicNs": max(live_responses),
        "serverThreadRunnableDuringWrite": True,
        "storageIoWorkerBlockedInRegionWrite": True,
        "supervisorProcessGroupId": int(isolated_groups[0][0]),
        "workerProcessGroupId": int(isolated_groups[0][2]),
        "foregroundSigquitForwardedExactlyOnce": True,
        "startupSigquit": startup_window,
        "dimensionWorkerBarrierCompletedBeforePacketRelease": True,
        "durabilityGateReleasedAfterWrite": True,
        "kernelFUSERequestWaitVerified": kernel_stall_evidence is not None,
        "kernelFUSERegionDirectorySync": directory_sync,
    }


def verify_cross_dimension_flush_delay(
    runtime_output,
    client_output,
    client_report,
    action_evidence,
    runner_evidence,
    expected_region,
):
    """Prove Nether I/O is delayed while the exact Overworld receipt and packet gate complete."""
    if action_evidence.get("durableReceipt") is not True:
        raise RuntimeError("cross-dimension flush evidence requires the exact durable player-action receipt")
    if (
        f"M3_CLIENT_HOLD_OPEN seconds={M3_CROSS_DIMENSION_CLIENT_HOLD_OPEN_SECONDS}" not in client_output
        or "M3_CLIENT_HOLD_OPEN_COMPLETE" not in client_output
    ):
        raise RuntimeError("Protocol 763 client did not stay connected through the delayed Nether write")
    if _marker_lines(runtime_output, M3_REGION_WRITE_DELAY_INTERRUPTED) or any(
        marker in runtime_output
        for marker in (
            "RS_FABRIC_M3_REGION_WRITE_DELAY_REJECTED",
            "RS_FABRIC_M3_REGION_WRITE_FAULT_INJECTED",
        )
    ):
        raise RuntimeError("cross-dimension flush run contains an interrupted or rejected region-write probe")

    isolated_groups = re.findall(
        r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_PROCESS_GROUP_ISOLATED "
        r"supervisor_pgid=(\d+) worker_pid=(\d+) worker_pgid=(\d+) "
        r"parent_death=SIGKILL stdin=supervisor-relay$",
        runtime_output,
        re.MULTILINE,
    )
    ready_markers = re.findall(
        r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_JVM_SIGNAL_HANDLERS_READY "
        r"worker_pid=(\d+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    forwarded = re.findall(
        r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED "
        r"signal=SIGQUIT worker_pid=(\d+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    startup_started = re.findall(
        r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_STARTED "
        r"delay_ms=(\d+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    startup_ended = re.findall(
        r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_ENDED "
        r"monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    if (
        len(isolated_groups) != 1
        or isolated_groups[0][1] != isolated_groups[0][2]
        or isolated_groups[0][0] == isolated_groups[0][2]
        or len(ready_markers) != 1
        or ready_markers[0][0] != isolated_groups[0][1]
        or len(forwarded) != 2
        or any(row[0] != isolated_groups[0][1] for row in forwarded)
        or len(startup_started) != 1
        or len(startup_ended) != 1
        or startup_started[0][0] != "3000"
        or runner_evidence.get("startupSigquitSentMonotonicNs") is None
    ):
        raise RuntimeError("cross-dimension run did not prove isolated worker and both queued/live SIGQUIT forwarding")
    ready_ns = int(ready_markers[0][1])
    forwarded_ns = [int(row[1]) for row in forwarded]
    startup_sent_ns = int(runner_evidence["startupSigquitSentMonotonicNs"])
    startup_start_ns = int(startup_started[0][1])
    startup_end_ns = int(startup_ended[0])
    startup_markers = (
        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_STARTED ",
        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_ENDED ",
        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_PROCESS_GROUP_ISOLATED ",
        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_JVM_SIGNAL_HANDLERS_READY ",
        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED signal=SIGQUIT ",
    )
    startup_positions = [runtime_output.find(marker) for marker in startup_markers]
    if (
        not startup_start_ns <= startup_sent_ns < startup_end_ns
        or startup_sent_ns >= ready_ns
        or forwarded_ns[0] < startup_end_ns
        or any(timestamp <= ready_ns for timestamp in forwarded_ns)
        or any(position < 0 for position in startup_positions)
        or startup_positions != sorted(startup_positions)
    ):
        raise RuntimeError("queued startup SIGQUIT was not held until the isolated JVM handler was ready")

    started = re.findall(
        r"^RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD "
        r"interface=(write|pwrite|pwrite64|writev) delay_ms=(\d+) target=(\S+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    completed = re.findall(
        r"^RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD "
        r"interface=(write|pwrite|pwrite64|writev) delay_ms=(\d+) target=(\S+) monotonic_ns=(\d+)$",
        runtime_output,
        re.MULTILINE,
    )
    if (
        len(started) != 1
        or len(completed) != 1
        or started[0][:3] != completed[0][:3]
        or started[0][1] != str(M3_REGION_WRITE_DELAY_MS)
        or Path(started[0][2]) != Path(expected_region)
    ):
        raise RuntimeError("the sole 52-second delay did not target the exact Java-owned Nether region")
    started_ns, completed_ns = int(started[0][3]), int(completed[0][3])
    elapsed_ns = completed_ns - started_ns
    if not 52_000_000_000 <= elapsed_ns <= 90_000_000_000:
        raise RuntimeError(f"Nether region delay lasted {elapsed_ns / 1e9:.3f}s, expected 52–90s")
    if not started_ns < forwarded_ns[1] < completed_ns:
        raise RuntimeError("live JVM thread dump signal was not forwarded during the exact Nether region delay")

    test_position = M3_CROSS_DIMENSION_TEST_POSITION
    expected_chunk = (test_position[0] // 16, test_position[2] // 16)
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
    staged = _marker_lines(runtime_output, "RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_STAGED ")
    submitted = _marker_lines(
        runtime_output,
        "RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_WRITE_SUBMITTED ",
    )
    expected_stage = (
        "RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_STAGED "
        "dimension=minecraft:the_nether position=512,80,0 block=minecraft:stone "
        f"chunk_x={expected_chunk[0]} chunk_z={expected_chunk[1]} "
        "owner=java dirty=true exact_region_delay_armed=true"
    )
    expected_submission = (
        "RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_WRITE_SUBMITTED "
        f"dimension=minecraft:the_nether chunk_x={expected_chunk[0]} chunk_z={expected_chunk[1]} "
        "serialized=true storage_worker=nether"
    )
    if (
        len(armed) != 1
        or len(active) != 1
        or armed[0] != active[0]
        or armed[0][:2] != tuple(map(str, expected_chunk))
        or Path(armed[0][2]) != Path(expected_region)
        or staged != [expected_stage]
        or submitted != [expected_submission]
    ):
        raise RuntimeError("the exact dirty Java-owned Nether chunk was not queued to its own storage worker")

    action_position = action_evidence.get("position")
    if (
        not isinstance(action_position, (tuple, list))
        or len(action_position) != 3
        or any(type(value) is not int for value in action_position)
        or (action_position[0] // 16, action_position[2] // 16) == expected_chunk
    ):
        raise RuntimeError("the Overworld action does not identify an exact chunk distinct from the Nether probe")
    receipt_rows = _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT)
    gate_rows = _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
    if len(receipt_rows) != 1 or len(gate_rows) != 1:
        raise RuntimeError("cross-dimension proof needs one exact Overworld receipt and one packet-gate release")
    receipt = receipt_rows[0]
    if (
        f"world_id={action_evidence.get('worldId')} " not in receipt
        or "dimension=minecraft:overworld " not in receipt
        or f"position={action_position[0]},{action_position[1]},{action_position[2]} " not in receipt
        or "durable=true" not in receipt
    ):
        raise RuntimeError("the exact durable receipt does not identify the action's Java-owned Overworld target")
    delay_start_offset = runtime_output.index(M3_REGION_WRITE_DELAY_STARTED)
    durable_stage_rows = _marker_lines(runtime_output, PLAYER_ACTION_DURABLE_COMMIT_STAGED)
    if len(durable_stage_rows) != 1:
        raise RuntimeError("cross-dimension proof requires one exact staged Overworld commit")
    durable_stage_offset = runtime_output.index(durable_stage_rows[0])
    submission_offset = runtime_output.index(submitted[0])
    receipt_offset = runtime_output.index(receipt)
    gate_offset = runtime_output.index(gate_rows[0])
    delay_complete_offset = runtime_output.index(M3_REGION_WRITE_DELAY_COMPLETED)
    if not durable_stage_offset < submission_offset < delay_start_offset < receipt_offset < gate_offset < delay_complete_offset:
        raise RuntimeError(
            "the staged Nether chunk was not submitted before its write, or the Overworld receipt/gate waited for it"
        )

    keep_alives = (
        client_report.get("login", {}).get("playerAction", {}).get("keepAliveResponseMonotonicNs")
        if isinstance(client_report, dict)
        else None
    )
    responses = (
        client_report.get("login", {}).get("playerAction", {}).get("keepAliveResponses")
        if isinstance(client_report, dict)
        else None
    )
    if (
        not isinstance(keep_alives, list)
        or any(type(value) is not int or value <= 0 for value in keep_alives)
        or not isinstance(responses, list)
    ):
        raise RuntimeError("headless Protocol 763 report lacks exact monotonic KeepAlive response evidence")
    live_responses = []
    matching_responses = []
    for response in responses:
        if not isinstance(response, dict):
            raise RuntimeError("headless Protocol 763 report contains a malformed KeepAlive response")
        keep_alive_id = response.get("id")
        received_ns, response_ns = response.get("receivedMonotonicNs"), response.get("monotonicNs")
        if (
            type(keep_alive_id) is not int
            or type(received_ns) is not int
            or type(response_ns) is not int
            or received_ns <= 0
            or response_ns < received_ns
            or response_ns not in keep_alives
        ):
            raise RuntimeError("headless Protocol 763 report contains invalid KeepAlive response identifiers")
        if started_ns < received_ns <= response_ns < completed_ns:
            live_responses.append(response_ns)
            matching_responses.append(response)
    if not live_responses or not matching_responses:
        raise RuntimeError("the connected Protocol 763 client did not answer a matched KeepAlive during Nether I/O")

    window = runtime_output[delay_start_offset:delay_complete_offset]
    server_headers = list(re.finditer(r'(?m)^"Server thread" #[^\n]*\n', window))
    io_headers = list(re.finditer(r'(?m)^"IO-Worker-[^"\n]+" #[^\n]*\n', window))
    if len(server_headers) != 1 or not io_headers:
        raise RuntimeError("Nether delay thread dump lacks one Minecraft Server thread or a StorageIoWorker")

    def thread_stack(headers, index):
        header = headers[index]
        next_header = re.search(r'(?m)^"[^"\n]+" #[^\n]*\n', window[header.end():])
        end = header.end() + next_header.start() if next_header is not None else len(window)
        return window[header.end():end]

    server_stack = thread_stack(server_headers, 0)
    io_stacks = [thread_stack(io_headers, index) for index in range(len(io_headers))]
    server_thread_on_overworld_readback = (
        "M3WorldCommitPersistentState.verifyRegionChunkState" in server_stack
        and "M3WorldCommitPersistentState.forceCompletedRegionWrite" in server_stack
    )
    if (
        "java.lang.Thread.State: RUNNABLE" not in server_stack
        or any(token in server_stack for token in ("CompletableFuture.join", "completeAll(", "StorageIoWorker.write"))
    ):
        raise RuntimeError("Minecraft Server thread waited for the delayed Nether StorageIoWorker write")
    if "FileDispatcherImpl.pwrite0" in server_stack and not server_thread_on_overworld_readback:
        raise RuntimeError(
            "Minecraft Server thread performed an unscoped pwrite during the delayed Nether region write"
        )
    if not any(
        "FileDispatcherImpl.pwrite0" in stack
        and ("StorageIoWorker.write" in stack or "class_4698.method_23701" in stack)
        for stack in io_stacks
    ):
        raise RuntimeError("thread dump did not capture a StorageIoWorker inside the delayed region pwrite")

    return {
        "dimension": "minecraft:the_nether",
        "targetRegionFile": started[0][2],
        "targetChunk": list(expected_chunk),
        "writeInterface": started[0][0],
        "delayMilliseconds": int(started[0][1]),
        "delayStartedMonotonicNs": started_ns,
        "delayCompletedMonotonicNs": completed_ns,
        "delayElapsedMilliseconds": elapsed_ns // 1_000_000,
        "overworldReceiptBeforeNetherWriteComplete": True,
        "packetGateReleasedBeforeNetherWriteComplete": True,
        "keepAliveResponsesDuringDelay": len(live_responses),
        "matchedKeepAliveResponsesDuringDelay": len(matching_responses),
        "serverThreadRunnableDuringNetherWrite": True,
        "serverThreadOnOverworldDurabilityReadbackDuringNetherWrite": server_thread_on_overworld_readback,
        "storageIoWorkerBlockedInNetherRegionWrite": True,
        "supervisorProcessGroupId": int(isolated_groups[0][0]),
        "workerProcessGroupId": int(isolated_groups[0][2]),
        "foregroundSigquitForwardedExactlyOnceDuringDelay": True,
        "startupSigquitQueuedUntilJvmReadiness": True,
    }


def verify_cross_dimension_nether_chunk_restore(runtime_output):
    """Require the Nether fixture to be read back after restart without mutating it."""
    rows = _marker_lines(runtime_output, "RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_RESTORED ")
    if len(rows) != 1:
        raise RuntimeError("same-world recovery did not report exactly one Nether chunk readback")
    marker = re.fullmatch(
        r"RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_RESTORED "
        r"dimension=minecraft:the_nether position=512,80,0 block=minecraft:stone "
        r"chunk_x=32 chunk_z=0 owner=java loaded=true persisted=true read_only_probe=true "
        r"chunk_needs_saving_after_load=(true|false) write=false",
        rows[0],
    )
    if marker is None:
        raise RuntimeError(
            "same-world recovery did not read back the exact persisted Java-owned Nether Stone "
            "without mutating it during the probe"
        )
    return {"chunkNeedsSavingAfterRead": marker.group(1) == "true"}


def verify_m3_shutdown_deadline(
    runtime_output,
    action_evidence,
    client_output,
    runner_evidence,
    *,
    kernel_stall=False,
    kernel_stall_world_id=None,
):
    """Prove shutdown waited on a second exact region write already in flight until the deadline."""
    if action_evidence.get("durableReceipt") is not True:
        raise RuntimeError("shutdown deadline evidence requires the exact durable player-action receipt")
    if _marker_lines(runtime_output, M3_REGION_WRITE_DELAY_INTERRUPTED):
        raise RuntimeError("shutdown deadline evidence cannot accept an interrupted user-space write delay")
    if kernel_stall:
        supervisor_world_ids = re.findall(
            r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTED pid=\d+ world_id=([^ ]+) "
            r"worker=embedded-jvm lease=parent-and-worker$",
            runtime_output,
            re.MULTILINE,
        )
        action_world_id = action_evidence.get("worldId")
        kernel_evidence = runner_evidence.get("kernelStall")
        if (
            len(supervisor_world_ids) != 1
            or not isinstance(kernel_stall_world_id, str)
            or not kernel_stall_world_id
            or supervisor_world_ids[0] != kernel_stall_world_id
            or action_world_id != kernel_stall_world_id
            or not isinstance(kernel_evidence, dict)
            or kernel_evidence.get("worldId") != kernel_stall_world_id
        ):
            raise RuntimeError(
                "fixture, supervisor, kernel-stall evidence, and durable action World IDs do not match"
            )
        if (
            _marker_lines(runtime_output, "RS_FABRIC_M3_FUSE_KERNEL_WRITE_CANCELLED ")
            or _marker_lines(runtime_output, "RS_FABRIC_M3_FUSE_KERNEL_WRITE_TIMEOUT ")
        ):
            raise RuntimeError("kernel-stall proof cannot accept a canceled or expired FUSE request")
        fuse_started = [
            parse_m3_fuse_write_started(runtime_output, 1),
            parse_m3_fuse_write_started(runtime_output, 2),
        ]
        fuse_completed = re.findall(
            r"^RS_FABRIC_M3_FUSE_KERNEL_WRITE_COMPLETED request=1 "
            r"target=(\S+) bytes=(\d+) monotonic_ns=(\d+)$",
            runtime_output,
            re.MULTILINE,
        )
        fuse_errors = re.findall(
            r"^RS_FABRIC_M3_FUSE_KERNEL_WRITE_FORCED_ERROR request=2 target=(\S+) "
            r"errno=EIO monotonic_ns=(\d+)$",
            runtime_output,
            re.MULTILINE,
        )
        deadline_supervisor_notices = re.findall(
            r"^RS_FABRIC_M3_SERVER_STOP_DEADLINE_SUPERVISOR_SIGNAL_REQUESTED "
            r"pid=(\d+) signal=SIGUSR1$",
            runtime_output,
            re.MULTILINE,
        )
        detached_supervisors = re.findall(
            r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_M3_DEADLINE "
            r"action=force-stop-and-detach-worker pid=(\d+) "
            r"authority=inherited-descriptor parent_exit=required$",
            runtime_output,
            re.MULTILINE,
        )
        inherited_quarantines = re.findall(
            r"^RS_FABRIC_CHILD_WORLD_AUTHORITY_QUARANTINED "
            r"reason=forced_child_unreaped release=inherited_worker_descriptor "
            r"pid=(\d+) parent_exit=required$",
            runtime_output,
            re.MULTILINE,
        )
        started = [
            (
                "fuse-write-request",
                str(row["waitLimitMilliseconds"]),
                row["target"],
                str(row["startedMonotonicNs"]),
            )
            for row in fuse_started
        ]
        completed = [
            ("fuse-write-request", started[0][1], row[0], row[2])
            for row in fuse_completed
        ] if started else []
        blocked_thread = (
            kernel_evidence.get("workerWriteThread")
            if isinstance(kernel_evidence, dict)
            else None
        )
        if (
            len(_marker_lines(runtime_output, M3_FUSE_WRITE_STARTED)) != 2
            or len(fuse_errors) != 1
            or not isinstance(kernel_evidence, dict)
            or len(deadline_supervisor_notices) != 1
            or int(deadline_supervisor_notices[0]) != kernel_evidence.get("supervisorPid")
            or len(detached_supervisors) != 1
            or len(inherited_quarantines) != 1
            or int(detached_supervisors[0]) != kernel_evidence.get("workerPid")
            or int(inherited_quarantines[0]) != kernel_evidence.get("workerPid")
            or not isinstance(blocked_thread, dict)
            or blocked_thread.get("pid") != kernel_evidence.get("workerPid")
            or blocked_thread.get("tid") != fuse_started[1]["callerTid"]
            or blocked_thread.get("requestCallerTid") != fuse_started[1]["callerTid"]
            or blocked_thread.get("requestTarget") != fuse_started[1]["target"]
            or blocked_thread.get("requestSize") != fuse_started[1]["size"]
            or blocked_thread.get("requestOffset") != fuse_started[1]["offset"]
            or blocked_thread.get("fuseRequest") != 2
            or blocked_thread.get("exactFuseRequestThread") is not True
            or blocked_thread.get("state") != "D (disk sleep)"
            or blocked_thread.get("wchan") != "request_wait_answer"
            or blocked_thread.get("uninterruptible") is not True
            or kernel_evidence.get("workerWasStillAliveAfterSigkill") is not True
            or kernel_evidence.get("supervisorAliveAtDeadlineObservation") is not True
            or kernel_evidence.get("worldAuthorityUnavailableWhileWorkerBlocked") is not True
            or kernel_evidence.get("supervisorExitedBeforeFuseRelease") is not True
            or kernel_evidence.get("workerStillBlockedAfterSupervisorExit") is not True
            or kernel_evidence.get("worldAuthorityUnavailableAfterSupervisorExit") is not True
            or kernel_evidence.get("worldAuthorityReleasedAfterWorkerExit") is not True
            or kernel_evidence.get("quarantineMarkerObserved") is not True
            or kernel_evidence.get("fuseReleaseError") != "EIO"
            or kernel_evidence.get("releaseEioAfterDeadlineMarker") is not True
            or kernel_evidence.get("supervisorExitCode") != -signal.SIGKILL
        ):
            raise RuntimeError(
                "FUSE kernel-stall evidence does not correlate the exact write caller TID in D-state "
                "or prove held world authority"
            )
    else:
        started = re.findall(
            r"^RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD "
            r"interface=(write|pwrite|pwrite64|writev) delay_ms=(\d+) target=(\S+) monotonic_ns=(\d+)$",
            runtime_output,
            re.MULTILINE,
        )
        completed = re.findall(
            r"^RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD "
            r"interface=(write|pwrite|pwrite64|writev) delay_ms=(\d+) target=(\S+) monotonic_ns=(\d+)$",
            runtime_output,
            re.MULTILINE,
        )
    if len(started) != 2 or len(completed) != 1:
        raise RuntimeError(
            "shutdown deadline run must complete the action delay and retain one later same-region write through shutdown"
        )
    if kernel_stall:
        if (
            started[0][0] != started[1][0]
            or started[0][2] != started[1][2]
            or started[0][1] != str(M3_REGION_WRITE_DELAY_MS)
            or started[1][1] != "120000"
            or started[0][:3] != completed[0][:3]
            or int(completed[0][3]) <= int(started[0][3])
            or fuse_errors[0][0] != started[1][2]
            or int(fuse_errors[0][1]) <= int(started[1][3])
        ):
            raise RuntimeError(
                "the FUSE writes did not identify one exact region with request-specific wait limits and EIO release"
            )
        second_write_blocked_ms = (
            int(fuse_errors[0][1]) - int(started[1][3])
        ) // 1_000_000
    elif (
        started[0][:3] != completed[0][:3]
        or started[1][:3] != started[0][:3]
        or started[0][1] != str(M3_REGION_WRITE_DELAY_MS)
        or int(completed[0][3]) <= int(started[0][3])
    ):
        raise RuntimeError("the action and in-flight shutdown-wait delays did not target the same exact 52-second region write")
    else:
        second_write_blocked_ms = None

    action_position = action_evidence.get("position")
    if (
        not isinstance(action_position, (tuple, list))
        or len(action_position) != 3
        or any(type(value) is not int for value in action_position)
    ):
        raise RuntimeError("durable action evidence lacks the exact world position for shutdown-delay matching")
    expected_chunk = (action_position[0] // 16, action_position[2] // 16)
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
    if (
        len(armed) != 1
        or len(active) != 1
        or armed[0] != active[0]
        or armed[0][:2] != (str(expected_chunk[0]), str(expected_chunk[1]))
        or any(item[2] != started[0][2] for item in started)
    ):
        raise RuntimeError("the second in-flight delay did not target the exact region containing the committed player action")

    stop_requests = [
        line for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED ")
    ]
    retired_sessions = [
        line
        for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED ")
    ]
    deadline_lines = re.findall(
        r"^RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED phase=player-session "
        r"elapsed_ms=(\d+) limit_ms=30000 action=terminate-runtime restart=forbidden-in-process$",
        runtime_output,
        re.MULTILINE,
    )
    deadline_marker = "RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED phase=player-session "
    eio_marker = "RS_FABRIC_M3_FUSE_KERNEL_WRITE_FORCED_ERROR request=2 "
    deadline_offset = runtime_output.find(deadline_marker)
    supervisor_notice_marker = "RS_FABRIC_M3_SERVER_STOP_DEADLINE_SUPERVISOR_SIGNAL_REQUESTED "
    supervisor_notice_offset = runtime_output.find(supervisor_notice_marker)
    eio_offset = runtime_output.find(eio_marker) if kernel_stall else -1
    detach_marker = (
        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_M3_DEADLINE "
        "action=force-stop-and-detach-worker "
        if kernel_stall
        else ""
    )
    detach_offset = runtime_output.find(detach_marker) if kernel_stall else -1
    quarantine_marker = (
        "RS_FABRIC_CHILD_WORLD_AUTHORITY_QUARANTINED "
        "reason=forced_child_unreaped release=inherited_worker_descriptor "
        if kernel_stall
        else ""
    )
    quarantine_offset = runtime_output.find(quarantine_marker) if kernel_stall else -1
    second_start_marker = (
        "RS_FABRIC_M3_FUSE_KERNEL_WRITE_STARTED request=2 "
        if kernel_stall
        else M3_REGION_WRITE_DELAY_STARTED
    )
    second_start_offset = runtime_output.find(
        second_start_marker,
        runtime_output.find(second_start_marker) + len(second_start_marker),
    ) if not kernel_stall else runtime_output.find(second_start_marker)
    retired_offset = runtime_output.find("RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED ")
    stop_offset = runtime_output.find("RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED ")
    shutdown_save_offset = runtime_output.find(
        "[Server thread/INFO]: Saving chunks for level '",
        stop_offset,
    )
    first_complete_marker = (
        "RS_FABRIC_M3_FUSE_KERNEL_WRITE_COMPLETED request=1 "
        if kernel_stall
        else M3_REGION_WRITE_DELAY_COMPLETED
    )
    first_complete_offset = runtime_output.find(first_complete_marker)
    if (
        len(stop_requests) != 1
        or len(retired_sessions) != 1
        or len(deadline_lines) != 1
        or int(deadline_lines[0]) < 30_000
        or second_start_offset < 0
        or retired_offset <= second_start_offset
        or stop_offset <= retired_offset
        or shutdown_save_offset <= stop_offset
        or runtime_output.find("RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED ") <= second_start_offset
        or first_complete_offset < 0
        or first_complete_offset >= second_start_offset
        or "M3_CLIENT_HOLD_OPEN seconds=15" not in client_output
        or "M3_CLIENT_HOLD_OPEN_COMPLETE" not in client_output
    ):
        raise RuntimeError("server shutdown did not cross the 30-second stop deadline after the durable client action")
    if kernel_stall and (deadline_offset < 0 or eio_offset <= deadline_offset):
        raise RuntimeError("the FUSE request received EIO before the M3 stop deadline was observed")
    if kernel_stall and (
        deadline_offset < 0
        or supervisor_notice_offset <= deadline_offset
        or quarantine_offset <= supervisor_notice_offset
        or detach_offset <= quarantine_offset
        or eio_offset <= detach_offset
    ):
        raise RuntimeError(
            "M3 deadline escalation, inherited lease quarantine, supervisor detachment, and FUSE EIO were not observed in order"
        )
    if kernel_stall and (
        second_write_blocked_ms < int(deadline_lines[0])
        or runner_evidence["kernelStall"].get("secondWriteWaitLimitMilliseconds") != 120000
        or runner_evidence["kernelStall"].get("secondWriteBlockedMilliseconds") != second_write_blocked_ms
    ):
        raise RuntimeError("the second FUSE write request did not remain blocked through the measured stop deadline")

    if (
        not runner_evidence.get("secondActiveFileArmed")
        or not runner_evidence.get("shutdownSaveStartedObserved")
        or runner_evidence.get("shutdownThreadDumpSignalMonotonicNs") is None
    ):
        raise RuntimeError("the test harness did not capture Minecraft's shutdown save while the second region write was pending")
    shutdown_dump = runtime_output[shutdown_save_offset:]
    dump_header = re.search(r"(?m)^Full thread dump [^\n]*", shutdown_dump)
    if dump_header is None:
        raise RuntimeError("the shutdown save boundary has no captured JVM thread dump")
    dump = shutdown_dump[dump_header.start():]
    server_header = re.search(r'(?m)^"Server thread" #[^\n]*\n', dump)
    io_headers = list(re.finditer(r'(?m)^"IO-Worker-[^"\n]+" #[^\n]*\n', dump))
    if server_header is None or not io_headers:
        raise RuntimeError("the shutdown dump lacks the Minecraft Server thread or StorageIoWorker")

    def stack_for(header):
        next_header = re.search(r'(?m)^"[^"\n]+" #[^\n]*\n', dump[header.end():])
        end = header.end() + next_header.start() if next_header is not None else len(dump)
        return dump[header.end():end]

    all_headers = list(re.finditer(r'(?m)^"[^"\n]+" #[^\n]*\n', dump))
    server_stack = stack_for(server_header)
    io_stacks = [stack_for(header) for header in io_headers]
    if kernel_stall:
        second_request = fuse_started[1]
        matching_native_threads = [
            row
            for row in java_thread_dump_stacks_for_native_tid(dump, "IO-Worker-")
            if row["nativeTid"] == second_request["callerTid"]
        ]
        if len(matching_native_threads) != 1:
            raise RuntimeError(
                "shutdown JVM dump did not identify the exact second FUSE caller TID as one IO-Worker"
            )
        io_stacks = [matching_native_threads[0]["stack"]]
    if (
        "java.lang.Thread.State: WAITING" not in server_stack
        or "CompletableFuture.join" not in server_stack
        or not any(
            frame in server_stack
            for frame in (
                "VersionedChunkStorage.completeAll",
                "net.minecraft.class_3977.method_23697",
            )
        )
        or not any(
            frame in server_stack
            for frame in (
                "ThreadedAnvilChunkStorage.save",
                "net.minecraft.class_3898.method_17242",
            )
        )
        or not any(
            frame in server_stack
            for frame in (
                "MinecraftServer.shutdown",
                "net.minecraft.server.MinecraftServer.method_3782",
            )
        )
        or not any(
            "java.lang.Thread.State: RUNNABLE" in stack
            and "FileDispatcherImpl.pwrite0" in stack
            and any(
                frame in stack
                for frame in (
                    "RegionFile.writeChunk",
                    "writeChunk(",
                    "net.minecraft.class_2861.method_21874",
                )
            )
            for stack in io_stacks
        )
    ):
        raise RuntimeError(
            "shutdown thread dump does not show Minecraft waiting for the actual Anvil region pwrite"
        )
    if any(
        marker in runtime_output
        for marker in (
            "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE",
            "RS_FABRIC_M3_ERROR_SHUTDOWN_COMPLETE",
            SESSION_COMPLETE,
            PROFILE_COMPLETE,
        )
    ):
        raise RuntimeError("M3 emitted a graceful-stop completion marker after the stop deadline was exceeded")
    return {
        "stopRequestObserved": True,
        "worldAuthorityRestartForbiddenInProcess": True,
        "deadlineMilliseconds": int(deadline_lines[0]),
        "serverProcessExitCode": -signal.SIGKILL,
        "secondDelayStartedBeforeStopRequest": second_start_offset < stop_offset,
        "secondDelayPendingDuringShutdownSave": True,
        "regionWriteDelayInterrupted": False,
        "secondDelayCompleted": False,
        "targetRegionFile": started[1][2],
        "serverThreadWaitingForRegionSave": True,
        "storageIoWorkerInRegionPwrite": True,
        "gracefulStopAcknowledgementObserved": False,
        "kernelStall": runner_evidence.get("kernelStall") if kernel_stall else None,
    }


def capture_and_release_m3_kernel_stall(runtime, runtime_log, world_root, control_root):
    output = read_recent(runtime_log, limit=8 * 1024 * 1024)
    worker_rows = re.findall(
        r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTED pid=(\d+) world_id=([^ ]+) "
        r"worker=embedded-jvm lease=parent-and-worker$",
        output,
        re.MULTILINE,
    )
    deadline_rows = re.findall(
        r"^RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED phase=player-session "
        r"elapsed_ms=(\d+) limit_ms=30000 action=terminate-runtime restart=forbidden-in-process$",
        output,
        re.MULTILINE,
    )
    if len(worker_rows) != 1 or len(deadline_rows) != 1 or int(deadline_rows[0]) < 30_000:
        raise RuntimeError("kernel-stall proof requires one exact worker and an expired 30-second M3 stop deadline")
    worker_pid = int(worker_rows[0][0])
    second_start = parse_m3_fuse_write_started(output, 2)
    blocked = wait_for_kernel_fuse_write_thread(
        worker_pid,
        request=second_start,
        require_d_state=True,
        timeout_seconds=5,
    )
    if not Path(f"/proc/{worker_pid}").exists():
        raise RuntimeError("SIGKILL-pending M3 worker disappeared before the blocked pwrite was released")
    supervisor_alive_at_deadline_observation = runtime.poll() is None
    try:
        runtime.wait(timeout=5)
    except subprocess.TimeoutExpired as error:
        raise TimeoutError("M3 supervisor did not exit within the bounded post-SIGKILL reap window") from error
    if runtime.returncode != -signal.SIGKILL:
        raise RuntimeError(f"M3 supervisor exited with {runtime.returncode}, expected SIGKILL at the stop deadline")

    blocked_after_supervisor_exit = wait_for_kernel_fuse_write_thread(
        worker_pid,
        request=second_start,
        require_d_state=True,
        timeout_seconds=5,
    )
    if blocked_after_supervisor_exit != blocked:
        raise RuntimeError("the exact FUSE caller changed while the supervisor exited")
    if world_authority_lock_available(world_root):
        raise RuntimeError("world authority lock became available after the supervisor exited but before the worker left D state")

    release_m3_fuse_region_writes(control_root)
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline and not world_authority_lock_available(world_root):
        time.sleep(0.02)
    if not world_authority_lock_available(world_root):
        raise RuntimeError("world authority lock remained held after the FUSE request returned EIO")
    worker_proc_stat = Path(f"/proc/{worker_pid}/stat")
    if worker_proc_stat.exists():
        stat_text = worker_proc_stat.read_text(encoding="ascii")
        state_fields = stat_text[stat_text.rfind(")") + 1 :].split()
        if not state_fields or state_fields[0] != "Z":
            raise RuntimeError("world authority was released while the detached worker was still able to run")
    output = read_recent(runtime_log, limit=8 * 1024 * 1024)
    forced_errors = re.findall(
        r"^RS_FABRIC_M3_FUSE_KERNEL_WRITE_FORCED_ERROR request=2 target=(\S+) "
        r"errno=EIO monotonic_ns=(\d+)$",
        output,
        re.MULTILINE,
    )
    quarantine = re.findall(
        r"^RS_FABRIC_CHILD_WORLD_AUTHORITY_QUARANTINED "
        r"reason=forced_child_unreaped release=inherited_worker_descriptor "
        r"pid=(\d+) parent_exit=required$",
        output,
        re.MULTILINE,
    )
    deadline_supervisor_notice = re.findall(
        r"^RS_FABRIC_M3_SERVER_STOP_DEADLINE_SUPERVISOR_SIGNAL_REQUESTED "
        r"pid=(\d+) signal=SIGUSR1$",
        output,
        re.MULTILINE,
    )
    detached_supervisor = re.findall(
        r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_M3_DEADLINE "
        r"action=force-stop-and-detach-worker pid=(\d+) "
        r"authority=inherited-descriptor parent_exit=required$",
        output,
        re.MULTILINE,
    )
    if (
        len(forced_errors) != 1
        or len(quarantine) != 1
        or int(quarantine[0]) != worker_pid
        or len(deadline_supervisor_notice) != 1
        or int(deadline_supervisor_notice[0]) != runtime.pid
        or len(detached_supervisor) != 1
        or int(detached_supervisor[0]) != worker_pid
    ):
        raise RuntimeError("kernel-stall recovery lacks the exact deadline notification, inherited-lease quarantine, EIO, and bounded supervisor exit markers")
    deadline_offset = output.find("RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED phase=player-session ")
    notify_offset = output.find("RS_FABRIC_M3_SERVER_STOP_DEADLINE_SUPERVISOR_SIGNAL_REQUESTED ")
    quarantine_offset = output.find("RS_FABRIC_CHILD_WORLD_AUTHORITY_QUARANTINED reason=forced_child_unreaped ")
    supervisor_exit_offset = output.find("RS_FABRIC_M3_EXTERNAL_SUPERVISOR_M3_DEADLINE ")
    eio_offset = output.find("RS_FABRIC_M3_FUSE_KERNEL_WRITE_FORCED_ERROR request=2 ")
    if not (
        0 <= deadline_offset < notify_offset < quarantine_offset < supervisor_exit_offset < eio_offset
    ):
        raise RuntimeError("M3 deadline notification, supervisor quarantine, exit, and FUSE EIO were not observed in order")
    second_write_blocked_ms = (
        int(forced_errors[0][1]) - second_start["startedMonotonicNs"]
    ) // 1_000_000
    if second_write_blocked_ms < int(deadline_rows[0]):
        raise RuntimeError("the second FUSE write request was released before the measured M3 stop deadline")
    return {
        "workerPid": worker_pid,
        "supervisorPid": runtime.pid,
        "worldId": worker_rows[0][1],
        "workerWriteThread": blocked,
        "workerWasStillAliveAfterSigkill": True,
        "supervisorAliveAtDeadlineObservation": supervisor_alive_at_deadline_observation,
        "supervisorExitedBeforeFuseRelease": True,
        "workerStillBlockedAfterSupervisorExit": True,
        "worldAuthorityUnavailableWhileWorkerBlocked": True,
        "worldAuthorityUnavailableAfterSupervisorExit": True,
        "fuseReleaseError": "EIO",
        "releaseEioAfterDeadlineMarker": True,
        "supervisorExitCode": runtime.returncode,
        "worldAuthorityReleasedAfterWorkerExit": True,
        "quarantineMarkerObserved": True,
        "blockedRegionFile": second_start["target"],
        "serverStopDeadlineMilliseconds": int(deadline_rows[0]),
        "secondWriteWaitLimitMilliseconds": second_start["waitLimitMilliseconds"],
        "secondWriteBlockedMilliseconds": second_write_blocked_ms,
    }


def run_client_during_live_tick_region_write_delay(
    command,
    environment,
    client_log,
    runtime,
    runtime_log,
    *,
    second_active_file=None,
    active_file=None,
    kernel_stall=False,
    world_root=None,
    fuse_control_root=None,
):
    timeout_seconds = 115
    deadline = time.monotonic() + timeout_seconds
    signaled_at_ns = []
    client_process = None
    second_active_armed = False
    shutdown_save_started_observed = False
    first_kernel_pwrite = None
    kernel_stall_evidence = None
    if kernel_stall and (world_root is None or fuse_control_root is None):
        raise ValueError("kernel-stall runner requires the exact world root and FUSE control directory")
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
                started_count = (
                    len(re.findall(
                        r"^RS_FABRIC_M3_FUSE_KERNEL_WRITE_STARTED request=[12] ",
                        runtime_output,
                        re.MULTILINE,
                    ))
                    if kernel_stall
                    else runtime_output.count(M3_REGION_WRITE_DELAY_STARTED)
                )
                stop_requested = "RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED " in runtime_output
                shutdown_save_started = "[Server thread/INFO]: Saving chunks for level '" in runtime_output
                if shutdown_save_started and not shutdown_save_started_observed:
                    time.sleep(0.1)
                    runtime_output = read_recent(runtime_log, limit=8 * 1024 * 1024)
                    stop_requested = "RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED " in runtime_output
                    shutdown_save_started_observed = (
                        "[Server thread/INFO]: Saving chunks for level '" in runtime_output
                    )
                if second_active_file is None:
                    signal_limit = min(started_count, 1)
                elif started_count >= 2 and stop_requested and shutdown_save_started_observed:
                    signal_limit = 2
                else:
                    signal_limit = min(started_count, 1)
                while len(signaled_at_ns) < signal_limit:
                    if os.name != "posix" or not hasattr(signal, "SIGQUIT"):
                        raise RuntimeError("live JVM thread-dump signal is unavailable")
                    # Exercise the same foreground process-group delivery as
                    # Ctrl+\\. The supervisor must isolate its worker and
                    # forward SIGQUIT exactly once to the JVM.
                    os.killpg(runtime.pid, signal.SIGQUIT)
                    signaled_at_ns.append(time.monotonic_ns())
                if kernel_stall and started_count >= 1 and first_kernel_pwrite is None:
                    worker_rows = re.findall(
                        r"^RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTED pid=(\d+) ",
                        runtime_output,
                        re.MULTILINE,
                    )
                    if len(worker_rows) != 1:
                        raise RuntimeError("kernel-stall run lacks one exact external Java worker PID")
                    first_start = parse_m3_fuse_write_started(runtime_output, 1)
                    first_kernel_pwrite = wait_for_kernel_fuse_write_thread(
                        int(worker_rows[0]),
                        request=first_start,
                        require_d_state=False,
                        timeout_seconds=5,
                    )
                if (
                    second_active_file is not None
                    and active_file is not None
                    and not second_active_armed
                    and (
                        "RS_FABRIC_M3_FUSE_KERNEL_WRITE_COMPLETED request=1 " in runtime_output
                        if kernel_stall
                        else M3_REGION_WRITE_DELAY_COMPLETED in runtime_output
                    )
                    and "M3_CLIENT_HOLD_OPEN seconds=" in read_recent(client_log, limit=128 * 1024)
                ):
                    if active_file.is_symlink() or not active_file.is_file():
                        raise RuntimeError("first exact M3 region-write active file is missing or unsafe")
                    region_target = active_file.read_text(encoding="utf-8")
                    target_path = Path(region_target.rstrip("\n"))
                    if (
                        not region_target.endswith("\n")
                        or region_target.count("\n") != 1
                        or not target_path.is_absolute()
                        or second_active_file.exists()
                        or second_active_file.is_symlink()
                    ):
                        raise RuntimeError("second M3 region-write gate target is invalid or already exists")
                    with second_active_file.open("x", encoding="utf-8") as gate:
                        gate.write(region_target)
                        gate.flush()
                        os.fsync(gate.fileno())
                    second_active_armed = True
                if client_process.poll() is not None:
                    if second_active_file is not None:
                        shutdown_started = (
                            started_count >= 2
                            and stop_requested
                            and shutdown_save_started_observed
                            and len(signaled_at_ns) >= 2
                        )
                        if kernel_stall and shutdown_started:
                            if "RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED " in runtime_output:
                                kernel_stall_evidence = capture_and_release_m3_kernel_stall(
                                    runtime,
                                    runtime_log,
                                    world_root,
                                    fuse_control_root,
                                )
                                break
                        elif shutdown_started or runtime.poll() is not None:
                            break
                    elif M3_REGION_WRITE_DELAY_COMPLETED in runtime_output:
                        break
                    elif M3_REGION_WRITE_DELAY_STARTED not in runtime_output:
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
    completed_marker = (
        "RS_FABRIC_M3_FUSE_KERNEL_WRITE_COMPLETED request=1 "
        if kernel_stall
        else M3_REGION_WRITE_DELAY_COMPLETED
    )
    if not signaled_at_ns or completed_marker not in output:
        raise RuntimeError("live-tick save-delay run missed its thread-dump signal or completed-write marker")
    if kernel_stall and (first_kernel_pwrite is None or kernel_stall_evidence is None):
        raise RuntimeError("kernel-stall run did not prove both the live pwrite and post-deadline D-state")
    return {
        "threadDumpSignalMonotonicNs": signaled_at_ns[0],
        "shutdownThreadDumpSignalMonotonicNs": signaled_at_ns[1] if len(signaled_at_ns) > 1 else None,
        "secondActiveFileArmed": second_active_armed,
        "shutdownSaveStartedObserved": shutdown_save_started_observed,
        "firstKernelPwriteThread": first_kernel_pwrite,
        "kernelStall": (
            {**kernel_stall_evidence, "firstWriteThread": first_kernel_pwrite}
            if kernel_stall_evidence is not None
            else None
        ),
    }


def send_startup_sigquit_before_worker_spawn(runtime, runtime_log, timeout_seconds=10):
    if os.name != "posix" or not hasattr(signal, "SIGQUIT"):
        raise RuntimeError("startup SIGQUIT readiness regression requires POSIX SIGQUIT")
    deadline = time.monotonic() + timeout_seconds
    marker = "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_STARTED "
    while time.monotonic() < deadline:
        output = read_recent(runtime_log, limit=1024 * 1024)
        windows = [line for line in output.splitlines() if line.startswith(marker)]
        if windows:
            if len(windows) != 1 or runtime.poll() is not None:
                raise RuntimeError("supervisor startup signal window was duplicated or runtime exited")
            # The supervisor emits this marker after installing its signal
            # handler and before it creates the isolated JVM worker.
            os.killpg(runtime.pid, signal.SIGQUIT)
            return time.monotonic_ns()
        if runtime.poll() is not None:
            raise RuntimeError(
                "M3 supervisor exited before its pre-worker startup SIGQUIT window:\n"
                f"{output[-8000:]}"
            )
        time.sleep(0.01)
    raise TimeoutError(
        "M3 supervisor did not expose its pre-worker startup SIGQUIT window:\n"
        f"{read_recent(runtime_log, limit=8000)}"
    )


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
    allow_retired_only=False,
):
    accepted_snapshots = [
        line for line in output.splitlines() if line.startswith(PLAYER_ACTION_WORLD_SNAPSHOT)
    ]
    completed_sessions = [
        line for line in output.splitlines() if line.startswith(SESSION_COMPLETE)
    ]
    session_evidence_marker = (
        "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED "
        if allow_retired_only
        else f"{SESSION_COMPLETE} "
    )
    session_evidence = [
        line for line in output.splitlines() if line.startswith(session_evidence_marker)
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
        or len(session_evidence) != (1 if allow_retired_only else expected_completed_sessions)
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
        r"dimension=minecraft:overworld position=(?:BlockPos|class_2338)"
        r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"expected=minecraft:glass result=minecraft:air state_id=0 "
        r"vanilla_handler=true server_thread=true durable=false",
        committed_actions[0],
    )
    client_action = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_OK position=\((-?\d+), (-?\d+), (-?\d+)\) "
        r"glass_update=True initial_state_id=(\d+) unpaired_abort_sent=True "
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
            re.escape(session_evidence_marker) + r"generation=(\d+) uuid=([^ ]+) "
            r"username=([^ ]+) rust_packets_to_java=\d+ java_packets_to_rust=\d+ "
            r"java_outbound_bytes=\d+ rust_disconnect=true java_close=true",
            line,
        )
        for line in session_evidence
    ]
    session_generation = re.search(r"generation=(\d+)", session_evidence[0])
    if (
        any(value is None for value in (snapshot_generation, committed_generation, session_generation))
        or any(row is None for row in session_rows)
    ):
        raise RuntimeError("player-action evidence is missing its Rust session generation")
    action_position = tuple(map(int, snapshot.groups()[4:7]))
    action_receipt = snapshot.group(8)
    receipt = re.fullmatch(
        r"(\d+):([^:]+):(\d+):(\d+):([^:]+:[^:]+):(\d+)",
        action_receipt,
    )
    session_uuid = session_evidence[0].split("uuid=", 1)[1].split()[0]
    try:
        snapshot_idempotency_key = str(uuid.UUID(snapshot.group(3)))
        action_idempotency_key = str(uuid.UUID(receipt.group(2))) if receipt is not None else None
    except ValueError as error:
        raise RuntimeError("player-action snapshot or action idempotency key is not a UUID") from error

    identity_matches = (
        snapshot.group(1) == action_world_id
        and snapshot.group(2) == committed.group(2)
        and session_uuid == action_uuid == committed.group(5)
        and [int(row.group(1)) for row in session_rows]
        == ([1] if allow_retired_only else list(range(1, expected_completed_sessions + 1)))
        and all(row.group(2) == action_uuid and row.group(3) == "M3Installed" for row in session_rows)
        and all("rust_disconnect=true java_close=true" in line for line in session_evidence)
        and snapshot_generation.group(1) == committed_generation.group(1) == session_generation.group(1)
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
        expected_inventory_summaries = (
            []
            if allow_retired_only
            else ["RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false"]
        )
        if len(inventory_callback_receipts) != 1 or inventory_summaries != expected_inventory_summaries:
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
        "completedSessions": expected_completed_sessions,
        "sessionRetiredBeforeShutdown": allow_retired_only,
        "position": list(action_position),
        "worldReceipt": f"v1:{action_receipt}",
        "clientSawAirAfterBreak": True,
        "acceptedReceiptCount": 1,
    }
    if inventory_callback_evidence is not None:
        evidence["inventoryCallback"] = inventory_callback_evidence
    return evidence


def verify_player_action_identity_after_durable_receipt_crash(
    runtime_output, client_output, *, crash_boundary="after-durable-receipt"
):
    """Correlate an abrupt action disconnect with its selected forced-save crash cut."""
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"

    offline_auth_profile, offline_runtime_profile = (
        (
            "OfflineDurableInventoryCallbackAfterPlayerDataForceCrash",
            "offline-playerdata-force-before-region-force-crash",
        )
        if crash_boundary == "playerdata-force-before-region"
        else (
            "OfflineDurableInventoryCallbackAfterReceiptCrash",
            "offline-durable-fabric-inventory-callback-after-rust-receipt-crash",
        )
        if crash_boundary == "after-durable-receipt"
        else (None, None)
    )
    if offline_auth_profile is None:
        raise ValueError(f"unsupported offline durable action crash boundary: {crash_boundary}")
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
        raise RuntimeError("offline durable callback crash did not use its explicit Protocol 763 loopback profile")

    def one(lines, marker, label):
        rows = [line for line in lines.splitlines() if line.startswith(marker)]
        if len(rows) != 1:
            raise RuntimeError(f"post-receipt crash requires exactly one {label}; got {len(rows)}")
        return rows[0]

    for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED"):
        if any(line.startswith(marker) for line in runtime_output.splitlines()):
            raise RuntimeError(
                f"post-receipt hard halt must occur before graceful completion marker {marker}"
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
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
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
        raise RuntimeError("durable-action crash evidence contains a malformed snapshot, Java action, or client disconnect")
    action_world_id, action_level = installed_world_identity(runtime_output, "post-receipt crash")
    action_receipt = re.fullmatch(r"(\d+):([^:]+):(\d+):(\d+):minecraft:glass:(\d+)", snapshot.group(10))
    inventory_receipt = (
        "rsfabric_m3_inventory_probe:player_block_break_after:player_inventory:0:"
        "minecraft:air:0:minecraft:diamond:1"
    )
    snapshot_generation = int(snapshot.group(5))
    if (
        action_receipt is None
        or snapshot.group(1) != action_world_id
        or committed.group(1) != action_world_id
        or snapshot.group(2) != committed.group(2)
        or snapshot.group(6) != committed.group(6)
        or int(committed.group(5)) != snapshot_generation
        or committed.group(4) != action_receipt.group(2)
        or int(action_receipt.group(1)) != int(committed.group(3))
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
            "durable-action crash identities differ or the STOP acknowledgement escaped the packet gate"
        )
    if crash_boundary == "playerdata-force-before-region":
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
            or _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
            or _marker_lines(runtime_output, PLAYER_ACTION_RECEIPTS_ACCEPTED)
        ):
            raise RuntimeError(
                "playerdata crash must stop after playerdata force/readback and before world receipt or packet release"
            )
    elif crash_boundary == "after-durable-receipt":
        crash_markers = _marker_lines(
            runtime_output, "RS_FABRIC_M3_PLAYER_ACTION_AFTER_DURABLE_RECEIPT_CRASH_INJECTED "
        )
        if len(crash_markers) != 1 or not _marker_lines(runtime_output, WORLD_DURABLE_RECEIPT):
            raise RuntimeError("post-receipt crash lacks its accepted world receipt or exact hard-halt marker")
    else:
        raise ValueError(f"unsupported offline durable action crash boundary: {crash_boundary}")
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


def verify_offline_playerdata_force_before_region_crash(runtime_output, action_evidence):
    """Bind playerdata force/readback, missing region receipt, and the exact callback action."""
    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"

    def one(marker, label):
        rows = _marker_lines(runtime_output, marker)
        if len(rows) != 1:
            raise RuntimeError(f"playerdata force crash requires exactly one {label}; got {len(rows)}")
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
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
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
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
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
    playerdata = re.fullmatch(
        r"RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK "
        + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) operation_sequence=(\d+) "
        + rf"idempotency_key=({uuid_pattern}) generation=(\d+) uuid=({uuid_pattern}) "
        + r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after slot=0 "
        + r"item=minecraft:diamond count=1 entries=1 playerdata_uuid_match=true "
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
    )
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
        "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ",
        "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ",
    )
    if (
        any(value is None for value in (capability, baseline, intent, armed, callback, inventory_state, commit, snapshot, world_change, staged, playerdata, rust_playerdata, crash, mod))
        or any(marker in runtime_output for marker in forbidden)
    ):
        raise RuntimeError("offline playerdata force crash emitted malformed evidence or crossed region durability")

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
        and int(intent.group(1)) == int(snapshot.group(4)) == int(playerdata.group(7)) == int(crash.group(1))
        and int(intent.group(3)) == int(commit.group(3)) == int(callback.group(3)) == int(playerdata.group(3)) == int(crash.group(2))
        and intent.group(4) == commit.group(4) == callback.group(4) == playerdata.group(4)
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
    ordered = (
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
    if not identity_matches or any(
        runtime_output.index(left) >= runtime_output.index(right)
        for left, right in zip(ordered, ordered[1:])
    ):
        raise RuntimeError("offline action, forced playerdata readback, and crash boundary do not share one exact identity")

    action_evidence.update({
        "playerUuidSha256": hashlib.sha256(expected_player.encode("ascii")).hexdigest(),
        "initialGlassStateId": int(baseline.group(4)),
        "beforeBlock": "minecraft:glass",
        "beforeStateId": int(baseline.group(4)),
        "afterBlock": "minecraft:air",
        "afterStateId": 0,
        "expectedFaultBoundary": "playerdata-force-before-region-force",
        "durableReceipt": False,
        "forcedPlayerDataReadback": True,
        "regionFileForce": False,
        "processExitCode": 86,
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
    })
    action_evidence["inventoryCallback"].update({
        "playerUuid": expected_player,
        "expectedInventoryPacketId": int(mod.group(2)),
        "expectedInventoryItemId": int(mod.group(1)),
        "clientObservedInActionSession": False,
        "playerDataFileReadback": {
            "normalSaveReadback": True,
            "playerUuidMatch": True,
            "inventoryEntries": 1,
            "fileBytes": int(playerdata.group(8)),
            "sha256": playerdata.group(9),
            "fileForce": True,
            "directoryForce": True,
            "rustReceiptAccepted": True,
        },
    })
    action_evidence["durableCommit"] = {
        "durableReceipt": False,
        "forcedPlayerDataReadback": True,
        "regionFileForce": False,
        "packetGateReleased": False,
        "processExitCode": 86,
        "expectedFaultBoundary": action_evidence["expectedFaultBoundary"],
        "durableIntent": action_evidence["durableIntent"],
    }
    return action_evidence


def verify_offline_durable_inventory_crash_client_report(client_report, action_evidence):
    login = client_report.get("login") if isinstance(client_report, dict) else None
    action = login.get("playerAction") if isinstance(login, dict) else None
    protocol = (
        client_report.get("status", {}).get("version", {}).get("protocol")
        if isinstance(client_report, dict)
        else None
    )
    if protocol != 763 or not isinstance(action, dict):
        raise RuntimeError("post-receipt crash client report has no player action result")
    inventory_updates = login.get("inventoryUpdates") if isinstance(login, dict) else None
    if not isinstance(inventory_updates, list) or inventory_updates:
        raise RuntimeError("post-receipt crash client report observed an inventory packet")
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
            "post-receipt crash client acknowledged the STOP response or sequences differ from the action receipt"
        )
    initial_updates = action.get("initialBlockUpdates")
    if not isinstance(initial_updates, list) or not any(
        isinstance(update, dict)
        and update.get("position") == action_evidence["position"]
        and update.get("stateId") == action_evidence["initialGlassStateId"]
        for update in initial_updates
    ):
        raise RuntimeError("post-receipt crash client report lacks the exact initial Glass update")
    if (
        action.get("abruptDisconnect") is not True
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
        raise RuntimeError("post-receipt crash client observed a post-gate state update or malformed disconnect")
    return {
        "abruptDisconnect": True,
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


def verify_offline_durable_inventory_callback(
    runtime_output,
    action_evidence,
    *,
    after_receipt_crash=False,
    shutdown_deadline=False,
    cross_dimension_flush=False,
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
    auth_profile = (
        "OfflineDurableInventoryCallbackCrossDimensionFlush"
        if cross_dimension_flush
        else "OfflineDurableInventoryCallbackAfterReceiptCrash"
        if after_receipt_crash
        else "OfflineDurableInventoryCallback"
    )
    runtime_profile_name = (
        "offline-durable-cross-dimension-fabric-inventory-callback-with-rust-receipt"
        if cross_dimension_flush
        else "offline-durable-fabric-inventory-callback-after-rust-receipt-crash"
        if after_receipt_crash
        else "offline-durable-fabric-inventory-callback-with-rust-receipt"
    )
    auth_mode = re.fullmatch(
        rf"RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile={auth_profile} "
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
        f"profile={runtime_profile_name}" not in runtime_profile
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
        + r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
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
        + r"sequence=(\d+) revision=(\d+) receipt_scope=validated_exact_participants dimension_worker_scope=per_dimension "
        + r"whole_world_flush_required=false global_flush=false dimension_worker_barrier_completed=true marker_write_included=true "
        + r"world_commit_participant_and_region_forced=true playerdata_forced_if_transition=true "
        + r"persisted_state_readback=true",
        one(WORLD_DURABLE_RECEIPT_SCOPE, "scoped durability evidence"),
    )
    durable_receipt = re.fullmatch(
        re.escape(WORLD_DURABLE_RECEIPT)
        + rf"world_id=({uuid_pattern}) sequence=(\d+) revision=(\d+) "
        + r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        + r"after=minecraft:air after_state_id=0 global_flush=false dimension_worker_barrier_completed=true marker_write_included=true "
        + r"participant_readback=true participant_wal_cleared=true participant_file_force=true "
        + r"participant_directory_force=true region_file_force=true region_directory_force=true "
        + r"receipt_participant_file_force=true receipt_participant_directory_force=true "
        + r"receipt_region_file_force=true receipt_region_directory_force=true "
        + r"chunk_clean_at_region_save=true digest=([0-9a-f]{64}) durable=true",
        one(WORLD_DURABLE_RECEIPT, "scoped durable world receipt"),
    )
    release_rows = _marker_lines(runtime_output, PLAYER_ACTION_DURABILITY_GATE_RELEASED)
    crash = None
    if after_receipt_crash:
        crash = re.fullmatch(
            r"RS_FABRIC_M3_PLAYER_ACTION_AFTER_DURABLE_RECEIPT_CRASH_INJECTED "
            + r"exit=(\d+) tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
            + r"position=(-?\d+),(-?\d+),(-?\d+) "
            + rf"world_id=({uuid_pattern}) epoch=({uuid_pattern}) "
            + rf"action_idempotency_key=({uuid_pattern}) tick_idempotency_key=({uuid_pattern}) "
            + r"digest=([0-9a-f]{64}) durable_receipt_accepted=true packet_gate_released=false",
            one(
                "RS_FABRIC_M3_PLAYER_ACTION_AFTER_DURABLE_RECEIPT_CRASH_INJECTED ",
                "post-receipt hard-crash marker",
            ),
        )
        if release_rows:
            raise RuntimeError("post-receipt hard crash released the outbound packet gate")
        release = None
    else:
        if len(release_rows) != 1:
            raise RuntimeError(
                f"offline durable callback requires exactly one post-receipt FIFO gate release; got {len(release_rows)}"
            )
        release = re.fullmatch(
            re.escape(PLAYER_ACTION_DURABILITY_GATE_RELEASED)
            + r"tick_sequence=(\d+) operation_sequence=(\d+) generation=(\d+) "
            + r"position=(-?\d+),(-?\d+),(-?\d+) durable_receipt=true",
            release_rows[0],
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
        + r"item=minecraft:diamond count=1 entries=1 playerdata_uuid_match=true "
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

    parsed = (capability, baseline, intent, armed, callback, action_commit, snapshot, staged,
              accepted, scope, durable_receipt, mod, persistence, playerdata, rust_playerdata)
    summaries_match = (
        summaries == [] and callback_summaries == []
        if after_receipt_crash or shutdown_deadline
        else summaries == [
            "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=1 "
            "world_change=true action_transaction_committed=true"
        ]
        and callback_summaries == [
            "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false"
        ]
    )
    if (
        any(item is None for item in parsed)
        or (release is not None if after_receipt_crash else release is None)
        or (crash is None if after_receipt_crash else crash is not None)
        or not summaries_match
    ):
        raise RuntimeError("offline durable inventory action contains a malformed or duplicate receipt")

    expected_uuid = str(action_evidence["playerUuid"]).lower()
    expected_world = str(action_evidence["worldId"]).lower()
    expected_position = tuple(action_evidence["position"])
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
        and int(snapshot.group(5)) == int(action_commit.group(5)) == int(callback.group(5)) == 1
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
        and baseline.group(5).lower() == expected_uuid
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
        and (
            (
                int(crash.group(1)) == 88
                and int(crash.group(2)) == int(intent.group(1))
                and int(crash.group(3)) == int(intent.group(3))
                and int(crash.group(4)) == int(snapshot.group(5))
                and tuple(map(int, crash.groups()[4:7])) == expected_position
                and crash.group(8).lower() == expected_world
                and crash.group(9).lower() == snapshot.group(2).lower()
                and crash.group(10) == intent.group(4) == action_key
                and crash.group(11) == intent.group(5) == snapshot_key
                and crash.group(12) == intent.group(10) == durable_receipt.group(7)
            )
            if after_receipt_crash
            else (
                int(release.group(1)) == int(intent.group(1))
                and int(release.group(2)) == int(intent.group(3))
                and int(release.group(3)) == int(snapshot.group(5))
                and tuple(map(int, release.groups()[3:6])) == expected_position
            )
        )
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
    )
    order = (
        PLAYER_ACTION_BASELINE_PREPARED,
        PLAYER_ACTION_DURABLE_INTENT,
        PLAYER_ACTION_DURABILITY_GATE_ARMED,
        INVENTORY_CALLBACK_COMMITTED,
        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
        PLAYER_ACTION_DURABLE_COMMIT_STAGED,
        "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
        "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ",
        WORLD_COMMIT_DURABLE_ACCEPTED,
        WORLD_DURABLE_RECEIPT_SCOPE,
        WORLD_DURABLE_RECEIPT,
    )
    # The Rust snapshot acknowledgement and Java commit-stage marker are written by
    # separate runtimes into merged output, so their observed line order is not a
    # causal guarantee. The parsed snapshot is still bound to the exact world,
    # player, generation, receipt, and operation below.
    terminal_marker = (
        "RS_FABRIC_M3_PLAYER_ACTION_AFTER_DURABLE_RECEIPT_CRASH_INJECTED "
        if after_receipt_crash
        else PLAYER_ACTION_DURABILITY_GATE_RELEASED
    )
    terminal_rows = _marker_lines(runtime_output, terminal_marker)
    ordered_markers = (*order, terminal_marker)
    if (
        not world_action_matches
        or any(marker not in runtime_output for marker in order)
        or len(terminal_rows) != 1
        or any(
            runtime_output.index(left) >= runtime_output.index(right)
            for left, right in zip(ordered_markers, ordered_markers[1:])
        )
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
        "receiptAcceptedBeforeCrash": after_receipt_crash,
        "crashExitCode": 88 if after_receipt_crash else None,
        "clientPacketsReleasedAfterDurableReceipt": not after_receipt_crash,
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
    action_evidence["inventoryCallback"].update({
        "expectedInventoryPacketId": int(mod.group(2)),
        "expectedInventoryItemId": int(mod.group(1)),
        "clientObservedInActionSession": not after_receipt_crash,
        **({
            "clientObservedPacketId": int(mod.group(2)),
            "clientObservedItemId": int(mod.group(1)),
        } if not after_receipt_crash else {}),
    })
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
    return action_evidence


def verify_offline_durable_inventory_callback_recovery(runtime_output, client_output, action_evidence):
    """Verify same-world recovery-only startup and read-only Air/Diamond reload."""
    durable_commit = action_evidence.get("durableCommit")
    intent = durable_commit.get("durableIntent") if isinstance(durable_commit, dict) else None
    callback = action_evidence.get("inventoryCallback")
    if (
        action_evidence.get("durableReceipt") is not True
        or not isinstance(intent, dict)
        or not isinstance(callback, dict)
    ):
        raise RuntimeError("offline durable reload requires a previously verified callback receipt")

    uuid_pattern = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
    expected_world = str(action_evidence["worldId"]).lower()
    expected_uuid = str(action_evidence["playerUuid"]).lower()
    expected_position = tuple(action_evidence["position"])
    generation = action_evidence["sessionGenerations"][0]
    expected_packet = callback.get("expectedInventoryPacketId", callback.get("clientObservedPacketId"))
    expected_item = callback.get("expectedInventoryItemId", callback.get("clientObservedItemId"))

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
        + r"block=minecraft:air state_id=0 loaded=true write=false view_match=true "
        + rf"exact_player=true player_uuid=({uuid_pattern})",
        readback_rows[0] if len(readback_rows) == 1 else "",
    )
    session_rows = [
        line for line in runtime_output.splitlines()
        if line.startswith(SESSION_COMPLETE)
    ]
    session = re.fullmatch(
        rf"{re.escape(SESSION_COMPLETE)}\s+generation=(\d+) uuid=({uuid_pattern}) username=M3Installed "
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
    )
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
        or any(marker in runtime_output for marker in forbidden_markers)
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
            "offline durable restart did not recover the same world and player read-only with exact Air and Diamond state"
        )
    return {
        "recoveryOnlyCapability": True,
        "sameWorld": True,
        "samePlayerUuid": True,
        "baselineSequence": int(baseline.group(2)),
        "baselineRevision": int(baseline.group(3)),
        "savedAirReadbackWithoutWrite": True,
        "savedDiamondReadbackWithoutWrite": True,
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
        r"RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 required_sessions=2 "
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
    (destination / "server.properties").write_text(
        "\n".join(
            (
                f"level-name=rs-fabric-m3-{run_id}",
                "server-ip=127.0.0.1",
                f"server-port={java_port}",
                f"online-mode={str(java_online_mode).lower()}",
                "motd=RS-Fabric isolated M3 installed profile",
                "enable-rcon=false",
                "enable-query=false",
                "view-distance=3",
                "simulation-distance=3",
            )
        )
        + "\n",
        encoding="ascii",
    )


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


def inventory_probe_ids(output, *, expected_enabled, expected_off_thread_fault):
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
    if (
        match is None
        or (match.group(1) == "true") != expected_enabled
        or (match.group(4) == "true") != expected_off_thread_fault
    ):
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
        raise RuntimeError("M3 runtime did not verify the exact authorized loopback Java listener mode")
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


def verify_m3_world_domain_ownership(output, *, label):
    """Correlate the configured Rust/Java time owner with the emitted per-domain map."""
    ready_rows = _marker_lines(
        output, "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY "
    )
    ready = re.fullmatch(
        r"RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY world_id=([^ ]+) level=([^ ]+) "
        r"marker_prepared=false marker_registered=false owner=java world_time_owner=(rust|java)",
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
    if ready is None or tick is None or tick.group(1) != tick.group(2):
        raise RuntimeError(f"{label} lacks an exact world-time authority or matching tick-gate receipt")
    expected_ticks = int(tick.group(1))
    if expected_ticks <= 0:
        raise RuntimeError(f"{label} world-time ownership summary has no acknowledged ticks")

    if ready.group(3) == "java":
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
    expected_owners = {
        "minecraft:overworld": (4, 2043),
        "minecraft:the_end": (0, 2047),
        "minecraft:the_nether": (0, 2047),
    }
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
    # Pinned vanilla 1.20.1 skips entity and block-entity calls after 300 idle ticks.
    expected_domain_counts = {
        f"{dimension}/{domain_name}": (
            min(expected_ticks, 300)
            if dimension != "minecraft:overworld" and domain_name in {"entities", "block_entities"}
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
    return {
        "worldAuthority": "java-per-domain",
        "worldTimeAuthority": "rust-overworld-java-other-dimensions",
        "ticks": expected_ticks,
        "worldTicks": expected_ticks * len(dimensions),
        "owners": {dimension: list(masks) for dimension, masks in expected_owners.items()},
        "otherDimensionsUseJavaTimeFallback": True,
        "markerBlockWrites": 0,
    }


def verify_m3_world_domain_ownership_at_shutdown_deadline(output):
    """Verify configured owners, minimum startup ticks, and the stop-request tick count."""
    ready_rows = _marker_lines(output, "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY ")
    ready = re.fullmatch(
        r"RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY world_id=([^ ]+) level=([^ ]+) "
        r"marker_prepared=false marker_registered=false owner=java world_time_owner=rust",
        ready_rows[0] if len(ready_rows) == 1 else "",
    )
    transport_rows = _marker_lines(output, TRANSPORT_READY + " ")
    transport = re.fullmatch(
        r"RS_FABRIC_M3_RUST_TRANSPORT_READY rust_clock_opportunities=(\d+) "
        r"clock_matched_grants=(\d+) rust_grants=(\d+) java_acks=(\d+) address=127\.0\.0\.1:\d+",
        transport_rows[0] if len(transport_rows) == 1 else "",
    )
    stop_rows = _marker_lines(output, "RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED ")
    stop = re.fullmatch(
        r"RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED sessions=1 required_sessions=1 "
        r"acknowledged_ticks=(\d+) completion=runtime-profile",
        stop_rows[0] if len(stop_rows) == 1 else "",
    )
    if (
        ready is None
        or transport is None
        or stop is None
        or not (transport.group(1) == transport.group(2) == transport.group(3) == transport.group(4))
        or int(transport.group(4)) < M3_REQUIRED_ACKNOWLEDGED_TICKS
        or int(stop.group(1)) < int(transport.group(4))
    ):
        raise RuntimeError(
            "deadline run lacks its exact Java/Rust domain owner, minimum startup ticks, or valid stop-request tick count"
        )
    return {
        "worldAuthority": "java",
        "worldTimeAuthority": "rust-overworld-java-other-dimensions",
        "startupAcknowledgedTicks": int(transport.group(4)),
        "acknowledgedTicksBeforeShutdown": int(stop.group(1)),
        "finalTickSummary": False,
        "reason": "runtime process terminated at the M3 server-stop deadline",
    }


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


def make_protocol_client_command(port, *extra_arguments):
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
        "M3Installed",
        "--allow-variable-spawn",
        "--allow-uncompressed",
        "--fabric-server-budget",
        *extra_arguments,
    ]


def run_off_thread_inventory_fault_profile(
    *, runtime, source, fixture, evidence, environment, frontend_jar, inventory_probe_mod,
    run_id, gradle_log, cargo_log, keep_fixture, post_ack_replay_fault=False,
):
    java_port = reserve_port()
    child_processes = []

    def run_clean_phase(
        name,
        command,
        rust_port,
        *,
        expected_inventory_probe_enabled,
        target_position=None,
    ):
        runtime_log = evidence / f"{name}-runtime.log"
        client_log = evidence / f"{name}-client.log"
        phase_properties_hash = sha256(fixture / "server.properties")
        process, child_environment = start_profile_runtime(
            runtime, fixture, environment, runtime_log, rust_port, command, child_processes
        )
        output_at_start = read_recent(runtime_log)
        mod_ids = inventory_probe_ids(
            output_at_start,
            expected_enabled=expected_inventory_probe_enabled,
            expected_off_thread_fault=False,
        )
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
            expected_inventory_probe_enabled=False,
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
        fault_mod_ids = inventory_probe_ids(
            fault_startup,
            expected_enabled=True,
            expected_off_thread_fault=True,
        )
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
        reload_mod_ids = inventory_probe_ids(
            reload_startup,
            expected_enabled=False,
            expected_off_thread_fault=False,
        )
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
        marker_logs = [output]
        if reload_evidence is not None:
            marker_logs.append(reload_output)
        marker_candidates = [
            WORLD_READY,
            SERVER_PROPERTIES_SNAPSHOT_APPLIED,
            JAVA_LISTENER_VERIFIED,
            TRANSPORT_READY,
            *(
                []
                if offline_durable_inventory_callback_after_receipt_crash and reload_evidence is None
                else [SESSION_COMPLETE, PROFILE_COMPLETE]
            ),
            *(
                [
                    *(
                        []
                        if offline_durable_inventory_callback_profile
                        else [PLAYER_ACTION_RECEIPTS_ACCEPTED]
                    ),
                    PLAYER_ACTION_WORLD_SNAPSHOT,
                    "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED",
                    PLAYER_ACTION_PERSISTENCE_RELOADED,
                ]
                if (
                    args.player_action_and_reload
                    or reconnect_profile
                    or offline_durable_inventory_callback_profile
                )
                else []
            ),
            *(
                [INVENTORY_CALLBACK_COMMITTED, "inventory_callback_receipt=v1:", INVENTORY_SYNC_RECEIVED]
                if inventory_callback_profile
                else []
            ),
            *(
                [M3_REGION_WRITE_DELAY_STARTED, M3_REGION_WRITE_DELAY_COMPLETED]
                if live_tick_save_delay_profile or shutdown_deadline_profile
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
                    (
                        "RS_FABRIC_M3_PLAYER_ACTION_AFTER_DURABLE_RECEIPT_CRASH_INJECTED"
                        if offline_durable_inventory_callback_after_receipt_crash
                        else PLAYER_ACTION_DURABILITY_GATE_RELEASED
                    ),
                ]
                if offline_durable_inventory_callback_profile
                else []
            ),
            *(
                [
                    "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED ",
                    "RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED ",
                    "[Server thread/INFO]: Saving chunks for level '",
                    "RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED ",
                ]
                if shutdown_deadline_profile
                else []
            ),
        ]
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
        "--player-durable-inventory-callback-live-tick-save-delay-and-reload",
        action="store_true",
        help=(
            "delay the exact durable player-action region write by 52 seconds while the headless client stays connected, "
            "capture the live JVM thread dump and KeepAlive responses, then verify same-world restart readback"
        ),
    )
    parser.add_argument(
        "--player-durable-inventory-callback-cross-dimension-flush-and-reload",
        action="store_true",
        help=(
            "delay one exact Java-owned Nether Anvil write by 52 seconds during a durable Overworld player action; "
            "prove the Overworld receipt and packet gate release before the Nether write completes, then verify "
            "both dimensions after restarting the same world"
        ),
    )
    parser.add_argument(
        "--player-durable-inventory-callback-shutdown-deadline-and-reload",
        action="store_true",
        help=(
            "after the exact durable player action receipt, keep a second exact Anvil-region write in flight as "
            "the headless session retires and Minecraft shutdown waits for it; require process termination at "
            "the 30-second deadline, then recover and read the same world and player state"
        ),
    )
    parser.add_argument(
        "--m3-fuse-kernel-stall",
        action="store_true",
        help=(
            "with the shutdown-deadline profile, route the exact Overworld region through a local FUSE backend, "
            "prove SIGKILL leaves the Java pwrite thread in D state and the supervisor retains world authority, "
            "then release it with EIO and verify same-world recovery"
        ),
    )
    parser.add_argument(
        "--player-durable-inventory-callback-after-receipt-crash-and-reload",
        action="store_true",
        help=(
            "halt immediately after Rust accepts the exact durable inventory/world receipt but before "
            "releasing queued client packets, then recover the same world/player read-only"
        ),
    )
    parser.add_argument(
        "--player-durable-inventory-callback-after-playerdata-force-crash-and-reload",
        action="store_true",
        help=(
            "halt after the exact playerdata file and directory are forced and read back but before region force, "
            "then recover the same world and player to Glass with empty inventory"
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
    if args.inject_partial_vanilla_playerdata_temp_before_reload and not (
        args.online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload
    ):
        raise SystemExit(
            "partial vanilla playerdata temp injection requires the playerdata-force crash-and-reload profile"
        )
    source_revision = (
        verified_source_revision(REPOSITORY)
        if args.online_auth_player_inventory_callback_and_reload
        else None
    )

    selected_profiles = sum(
        (
            args.player_action_and_reload,
            args.player_action_reconnect_and_reload,
            args.player_inventory_callback_and_reload,
            args.player_durable_inventory_callback_and_reload,
            args.player_durable_inventory_callback_live_tick_save_delay_and_reload,
            args.player_durable_inventory_callback_cross_dimension_flush_and_reload,
            args.player_durable_inventory_callback_shutdown_deadline_and_reload,
            args.player_durable_inventory_callback_after_receipt_crash_and_reload,
            args.player_durable_inventory_callback_after_playerdata_force_crash_and_reload,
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
    action_profile = (
        args.player_action_and_reload
        or args.player_action_reconnect_and_reload
        or args.player_inventory_callback_and_reload
        or args.player_durable_inventory_callback_and_reload
        or args.player_durable_inventory_callback_live_tick_save_delay_and_reload
        or args.player_durable_inventory_callback_cross_dimension_flush_and_reload
        or args.player_durable_inventory_callback_shutdown_deadline_and_reload
        or args.player_durable_inventory_callback_after_receipt_crash_and_reload
        or args.player_durable_inventory_callback_after_playerdata_force_crash_and_reload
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
    cross_dimension_flush_profile = args.player_durable_inventory_callback_cross_dimension_flush_and_reload
    region_write_delay_profile = live_tick_save_delay_profile or cross_dimension_flush_profile
    shutdown_deadline_profile = args.player_durable_inventory_callback_shutdown_deadline_and_reload
    kernel_stall_profile = args.m3_fuse_kernel_stall
    if kernel_stall_profile and not shutdown_deadline_profile:
        raise SystemExit("--m3-fuse-kernel-stall requires --player-durable-inventory-callback-shutdown-deadline-and-reload")
    offline_durable_inventory_callback_and_reload = (
        args.player_durable_inventory_callback_and_reload
        or region_write_delay_profile
        or shutdown_deadline_profile
    )
    offline_durable_inventory_callback_after_receipt_crash = (
        args.player_durable_inventory_callback_after_receipt_crash_and_reload
    )
    offline_durable_inventory_callback_after_playerdata_force_crash = (
        args.player_durable_inventory_callback_after_playerdata_force_crash_and_reload
    )
    offline_durable_inventory_callback_profile = (
        offline_durable_inventory_callback_and_reload
        or offline_durable_inventory_callback_after_receipt_crash
        or offline_durable_inventory_callback_after_playerdata_force_crash
    )
    offline_durable_inventory_callback_crash = (
        offline_durable_inventory_callback_after_receipt_crash
        or offline_durable_inventory_callback_after_playerdata_force_crash
    )
    inventory_callback_profile = (
        args.player_inventory_callback_and_reload
        or offline_durable_inventory_callback_profile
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
    callback_probe_mod_profile = inventory_probe_profile or online_unknown_callback_handoff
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
        if offline_durable_inventory_callback_after_receipt_crash
        or offline_durable_inventory_callback_after_playerdata_force_crash
        or live_tick_save_delay_profile
        or cross_dimension_flush_profile
        or shutdown_deadline_profile
        else None
    )
    gradle_log = evidence / "gradle.log"
    cargo_log = evidence / "cargo.log"

    environment = os.environ.copy()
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
    region_write_delay_second_active_file = None
    startup_signal_window_original = environment.get("RS_FABRIC_M3_TEST_SUPERVISOR_STARTUP_WINDOW_MS")
    fuse_stall_process = None
    fuse_stall_world = None
    fuse_stall_control_root = None
    fuse_stall_helper = None
    fuse_stall_seed = None
    fuse_stall_contract = None
    if region_write_delay_profile or shutdown_deadline_profile:
        if kernel_stall_profile:
            fuse_stall_helper = build_m3_region_fuse_kernel_stall(cache_root)
            runtime_artifacts["regionWriteFuseKernelStallHelper"] = artifact_fingerprint(fuse_stall_helper)
            # This profile must exercise the kernel FUSE wait without an LD_PRELOAD delay.
            region_write_delay_original_environment["LD_PRELOAD"] = environment.get("LD_PRELOAD")
            environment.pop("LD_PRELOAD", None)
        else:
            region_write_delay_preload = build_m3_region_write_delay_preload(cache_root)
            runtime_artifacts["regionWriteDelayPreload"] = artifact_fingerprint(region_write_delay_preload)
        region_write_delay_arm_file = evidence / "region-write-delay.arm"
        region_write_delay_active_file = evidence / "region-write-delay.arm.active"
        if shutdown_deadline_profile:
            region_write_delay_second_active_file = evidence / "region-write-delay.second-active"
        region_write_delay_paths = [region_write_delay_arm_file, region_write_delay_active_file]
        if region_write_delay_second_active_file is not None:
            region_write_delay_paths.append(region_write_delay_second_active_file)
        if any(path.exists() or path.is_symlink() for path in region_write_delay_paths):
            raise RuntimeError("refusing to reuse live-tick region-write delay arm files")
        for name in (
            "LD_PRELOAD",
            "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT",
            "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS",
            "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_COUNT",
            "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE",
            "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE",
            "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_SECOND_ACTIVE_FILE",
            "RS_FABRIC_M3_TEST_CROSS_DIMENSION_FLUSH",
        ):
            region_write_delay_original_environment.setdefault(name, environment.get(name))
        if not kernel_stall_profile:
            previous_preload = environment.get("LD_PRELOAD")
            environment["LD_PRELOAD"] = (
                str(region_write_delay_preload) + (os.pathsep + previous_preload if previous_preload else "")
            )
        environment["RS_FABRIC_M3_TEST_REGION_WRITE_FAULT"] = "delay"
        environment["RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS"] = str(M3_REGION_WRITE_DELAY_MS)
        if shutdown_deadline_profile:
            environment["RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_COUNT"] = "2"
        environment["RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE"] = str(region_write_delay_arm_file)
        environment["RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE"] = str(region_write_delay_active_file)
        if region_write_delay_second_active_file is not None:
            environment["RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_SECOND_ACTIVE_FILE"] = str(
                region_write_delay_second_active_file
            )
        if cross_dimension_flush_profile:
            environment["RS_FABRIC_M3_TEST_CROSS_DIMENSION_FLUSH"] = "prepare"
    if region_write_delay_profile:
        environment["RS_FABRIC_M3_TEST_SUPERVISOR_STARTUP_WINDOW_MS"] = "3000"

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

    rust_port = reserve_port()
    java_port = reserve_port()
    while java_port == rust_port:
        java_port = reserve_port()
    process = None
    startup_sigquit_sent_monotonic_ns = None
    observer_report_source = None
    vanilla_playerdata_backup_baseline = None
    try:
        install_fixture(
            source,
            fixture,
            frontend_jar,
            java_port,
            run_id,
            inventory_probe_mod if callback_probe_mod_profile else None,
            java_online_mode=online_auth_profile,
        )
        if kernel_stall_profile:
            level_match = re.search(
                r"^level-name=(.+)$",
                (fixture / "server.properties").read_text(encoding="ascii"),
                re.MULTILINE,
            )
            if level_match is None:
                raise RuntimeError("kernel-stall fixture lacks its exact world level name")
            fuse_stall_seed = prepare_m3_fuse_kernel_stall_world(fixture, level_match.group(1))
            fuse_stall_world = fuse_stall_seed["worldRoot"]
            fuse_stall_control_root = evidence / "fuse-control"
            fuse_stall_control_root.mkdir(mode=0o700, exist_ok=False)
            fuse_backing = evidence / "fuse-region-backing"
            fuse_stall_process = start_m3_fuse_region_mount(
                fuse_stall_helper,
                fuse_stall_seed["regionDirectory"],
                fuse_backing,
                fuse_stall_control_root,
                environment,
                runtime_log,
            )
            fuse_stall_contract = verify_m3_fuse_region_mount_contract(
                fuse_stall_seed["regionDirectory"],
                fuse_backing,
                runtime_log,
            )
        if inventory_probe_profile:
            runtime_artifacts["inventoryCallbackProbeMod"] = inventory_probe_mod_artifacts(
                inventory_probe_mod,
                fixture,
            )
        elif online_unknown_callback_handoff:
            runtime_artifacts["unknownCallbackProbeMod"] = inventory_probe_mod_artifacts(
                inventory_probe_mod,
                fixture,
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
        if online_unknown_callback_handoff:
            environment["RS_FABRIC_UNKNOWN_CALLBACK_WORLD_WRITE"] = "1"
            if unknown_callback_handoff_failure is not None:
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
        runtime_log_mode = "ab" if fuse_stall_process is not None else "wb"
        with runtime_log.open(runtime_log_mode) as log:
            process = subprocess.Popen(
                [
                    runtime,
                    (
                        "--m3-player-action-online-durable-fabric-callback-after-write-crash-smoke"
                        if online_fabric_callback_after_write_crash
                        else "--m3-player-action-online-durable-inventory-callback-after-vanilla-playerdata-backup-crash-smoke"
                        if online_durable_inventory_callback_after_vanilla_backup_crash
                        else "--m3-player-action-online-durable-inventory-callback-after-playerdata-force-crash-smoke"
                        if online_durable_inventory_callback_after_playerdata_force_crash
                        else "--m3-player-action-online-durable-inventory-callback-smoke"
                        if online_durable_inventory_callback_and_reload
                        else "--m3-player-action-offline-durable-inventory-callback-cross-dimension-flush-smoke"
                        if cross_dimension_flush_profile
                        else "--m3-player-action-offline-durable-inventory-callback-smoke"
                        if region_write_delay_profile
                        else "--m3-player-action-offline-durable-inventory-callback-smoke"
                        if offline_durable_inventory_callback_and_reload
                        else "--m3-player-action-offline-durable-inventory-callback-after-receipt-crash-smoke"
                        if offline_durable_inventory_callback_after_receipt_crash
                        else "--m3-player-action-offline-durable-inventory-callback-after-playerdata-force-crash-smoke"
                        if offline_durable_inventory_callback_after_playerdata_force_crash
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
                        else "--m3-player-action-smoke" if args.player_action_and_reload else "--m3-player-session"
                    ),
                    str(fixture),
                ],
                cwd=fixture,
                env=environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        if region_write_delay_profile:
            startup_sigquit_sent_monotonic_ns = send_startup_sigquit_before_worker_spawn(
                process,
                runtime_log,
            )
            if startup_signal_window_original is None:
                environment.pop("RS_FABRIC_M3_TEST_SUPERVISOR_STARTUP_WINDOW_MS", None)
            else:
                environment["RS_FABRIC_M3_TEST_SUPERVISOR_STARTUP_WINDOW_MS"] = (
                    startup_signal_window_original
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
                *([UNKNOWN_WORLD_CALLBACK_MOD_LOADED] if online_unknown_callback_handoff else []),
                *(
                    ["RS_FABRIC_M3_FABRIC_MOD_EVENT_REGISTERED event=PlayerBlockBreakEvents.AFTER"]
                    if online_fabric_callback_profile
                    else []
                ),
            ],
            timeout=900,
        )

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
            "90",
            "--username",
            "M3Installed",
            "--allow-variable-spawn",
            "--allow-uncompressed",
            "--fabric-server-budget",
        ]
        inventory_packet_ids = None
        live_tick_save_delay_run = None
        cross_dimension_flush_evidence = None
        if inventory_callback_profile:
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
            if offline_durable_inventory_callback_crash:
                client_command.extend(("--m3-break-allow-abrupt-disconnect", "--report", str(action_client_report)))
            elif inventory_callback_profile:
                client_command.extend((
                    "--expect-inventory-packet-id", str(inventory_packet_ids[0]),
                    "--expect-inventory-item-id", str(inventory_packet_ids[1]),
                    "--expect-inventory-item-count", "1",
                    "--expect-inventory-after-m3-break",
                ))
                if region_write_delay_profile:
                    client_command.extend(("--report", str(action_client_report)))
                if cross_dimension_flush_profile:
                    client_command.extend(
                        ("--hold-open-seconds", str(M3_CROSS_DIMENSION_CLIENT_HOLD_OPEN_SECONDS))
                    )
                if shutdown_deadline_profile:
                    client_command.extend((
                        "--report", str(action_client_report),
                        "--hold-open-seconds", "15",
                    ))
        else:
            client_command.extend(("--hold-open-seconds", "2"))
        if region_write_delay_profile or shutdown_deadline_profile:
            live_tick_save_delay_run = run_client_during_live_tick_region_write_delay(
                client_command,
                environment,
                client_log,
                process,
                runtime_log,
                second_active_file=region_write_delay_second_active_file,
                active_file=region_write_delay_active_file,
                kernel_stall=kernel_stall_profile,
                world_root=fuse_stall_world,
                fuse_control_root=fuse_stall_control_root,
            )
            if startup_sigquit_sent_monotonic_ns is not None:
                live_tick_save_delay_run["startupSigquitSentMonotonicNs"] = (
                    startup_sigquit_sent_monotonic_ns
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
        expected_runtime_status = (
            86
            if offline_durable_inventory_callback_after_playerdata_force_crash
            else 88
            if offline_durable_inventory_callback_after_receipt_crash
            else -signal.SIGKILL
            if shutdown_deadline_profile
            else 0
        )
        if status != expected_runtime_status:
            raise RuntimeError(
                f"installed M3 runtime exited with {status}, expected {expected_runtime_status}:\n"
                f"{read_recent(runtime_log)}"
            )
        if region_write_delay_profile or shutdown_deadline_profile:
            for name, original_value in region_write_delay_original_environment.items():
                if original_value is None:
                    environment.pop(name, None)
                else:
                    environment[name] = original_value
        output = runtime_log.read_text(encoding="utf-8", errors="replace")
        client_output = client_log.read_text(encoding="utf-8", errors="replace")
        if offline_durable_inventory_callback_crash:
            if any(marker in output for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED")):
                raise RuntimeError("post-receipt hard halt unexpectedly completed the player-session profile")
        elif shutdown_deadline_profile:
            retired_sessions = [
                line
                for line in output.splitlines()
                if line.startswith("RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED ")
            ]
            if (
                PROFILE_COMPLETE in output
                or "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED" in output
                or SESSION_COMPLETE in output
                or len(retired_sessions) != 1
            ):
                raise RuntimeError(
                    "shutdown deadline run must retire exactly one player before terminating without a graceful session completion"
                )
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
            if offline_durable_inventory_callback_crash:
                if "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT" not in client_output:
                    raise RuntimeError(
                        "Protocol 763 client did not observe the expected abrupt disconnect at the selected durability boundary:\n"
                        f"{client_output[-8000:]}"
                    )
            elif "M3_PLAYER_BLOCK_BREAK_OK" not in client_output:
                raise RuntimeError(
                    "Protocol 763 client did not complete the real M3 block break:\n"
                    f"{client_output[-8000:]}"
                )
            action_receipt_marker = (
                WORLD_DURABLE_RECEIPT
                if offline_durable_inventory_callback_profile
                and not offline_durable_inventory_callback_after_playerdata_force_crash
                else PLAYER_ACTION_RECEIPTS_ACCEPTED
            )
            if (
                (action_receipt_marker not in output if not offline_durable_inventory_callback_after_playerdata_force_crash else False)
                or PLAYER_ACTION_WORLD_SNAPSHOT not in output
                or "action_receipt=v1:" not in output
                or "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED " not in output
                or "RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE " not in output
                or (inventory_callback_profile and INVENTORY_CALLBACK_COMMITTED not in output)
                or (
                    offline_durable_inventory_callback_after_playerdata_force_crash
                    and "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED" not in output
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
        if offline_durable_inventory_callback_crash:
            runtime_world_ready_rows = _marker_lines(
                output, "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY "
            )
            runtime_world_ready = re.fullmatch(
                r"RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY world_id=([^ ]+) level=([^ ]+) "
                r"marker_prepared=false marker_registered=false owner=java world_time_owner=rust",
                runtime_world_ready_rows[0] if len(runtime_world_ready_rows) == 1 else "",
            )
            if runtime_world_ready is None:
                raise RuntimeError("abrupt crash runtime did not retain Java as the configured physical world writer")
            world_domain_ownership = {
                "worldAuthority": "java",
                "worldTimeAuthority": "rust-overworld-java-other-dimensions",
                "startupConfigurationVerified": True,
                "tickOwnershipSummaryCompleted": False,
                "reason": "Runtime.halt intentionally prevents graceful tick and shutdown summaries",
            }
        elif shutdown_deadline_profile:
            world_domain_ownership = verify_m3_world_domain_ownership_at_shutdown_deadline(output)
        else:
            world_domain_ownership = verify_m3_world_domain_ownership(
                output,
                label="installed runtime",
            )
        if not offline_durable_inventory_callback_crash and not shutdown_deadline_profile and (
            "All dimensions are saved" not in output or "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE" not in output
        ):
            raise RuntimeError("installed server did not save all dimensions and finish its stop callback")
        tick_summary = re.search(
            r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
            r"rust_grants=(\d+) java_acks=(\d+) failure=None",
            output,
        )
        if offline_durable_inventory_callback_crash or shutdown_deadline_profile:
            if tick_summary is not None:
                raise RuntimeError("abrupt M3 process termination unexpectedly emitted a completed tick summary")
        elif tick_summary is None or tick_summary.group(1) != tick_summary.group(2):
            raise RuntimeError("installed runtime did not finish with matching Rust grants and Java ACKs")
        completed_sessions = [
            line for line in output.splitlines() if line.startswith(SESSION_COMPLETE)
        ]
        expected_completed_sessions = (
            0
            if offline_durable_inventory_callback_crash or shutdown_deadline_profile
            else 2
            if reconnect_profile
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
        if (
            not offline_durable_inventory_callback_crash
            and not shutdown_deadline_profile
            and not observer_report_source.is_file()
        ):
            raise RuntimeError(f"M3 observer did not publish its report: {observer_report_source}")
        observer_report = None
        observer_data = None
        if observer_report_source.is_file():
            observer_report = evidence / "observer-report.json"
            shutil.copy2(observer_report_source, observer_report)
            observer_data = json.loads(observer_report.read_text(encoding="utf-8"))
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
        mismatched_observer_fields = (
            {
                key: (observer_data.get(key), expected)
                for key, expected in observer_requirements.items()
                if observer_data.get(key) != expected
            }
            if observer_data is not None
            else {}
        )
        if observer_data is not None and (mismatched_observer_fields or observer_data.get("capturedClassCount", 0) <= 0):
            raise RuntimeError(
                f"post-Mixin observer report is incomplete: {mismatched_observer_fields}; "
                f"capturedClassCount={observer_data.get('capturedClassCount')}"
            )

        action_evidence = None
        reconnect_evidence = None
        reload_evidence = None
        live_tick_save_delay_evidence = None
        if action_profile:
            if offline_durable_inventory_callback_crash:
                crash_boundary = (
                    "playerdata-force-before-region"
                    if offline_durable_inventory_callback_after_playerdata_force_crash
                    else "after-durable-receipt"
                )
                action_evidence = verify_player_action_identity_after_durable_receipt_crash(
                    output,
                    client_output,
                    crash_boundary=crash_boundary,
                )
                if offline_durable_inventory_callback_after_playerdata_force_crash:
                    action_evidence = verify_offline_playerdata_force_before_region_crash(
                        output,
                        action_evidence,
                    )
                client_report = json.loads(action_client_report.read_text(encoding="utf-8"))
                action_evidence["clientDisconnect"].update(
                    verify_offline_durable_inventory_crash_client_report(client_report, action_evidence)
                )
            else:
                action_evidence = verify_player_action_identity(
                    output,
                    client_output,
                    require_inventory_callback=inventory_callback_profile,
                    expected_completed_sessions=expected_completed_sessions,
                    allow_retired_only=shutdown_deadline_profile,
                )
            if offline_durable_inventory_callback_profile and not offline_durable_inventory_callback_after_playerdata_force_crash:
                action_evidence = verify_offline_durable_inventory_callback(
                    output,
                    action_evidence,
                    after_receipt_crash=offline_durable_inventory_callback_after_receipt_crash,
                    shutdown_deadline=shutdown_deadline_profile,
                    cross_dimension_flush=cross_dimension_flush_profile,
                )
            if region_write_delay_profile or shutdown_deadline_profile:
                client_report = json.loads(action_client_report.read_text(encoding="utf-8"))
                delay_starts = list(re.finditer(
                    (
                        r"^RS_FABRIC_M3_FUSE_KERNEL_WRITE_STARTED request=[12] "
                        if kernel_stall_profile
                        else r"^RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD "
                    ),
                    output,
                    re.MULTILINE,
                ))
                if shutdown_deadline_profile and len(delay_starts) != 2:
                    raise RuntimeError(
                        f"M3 shutdown-deadline profile requires two exact delayed region writes; got {len(delay_starts)}"
                    )
                if cross_dimension_flush_profile and len(delay_starts) != 1:
                    raise RuntimeError(
                        "M3 cross-dimension flush profile requires exactly one delayed Nether write; "
                        f"got {len(delay_starts)}"
                    )
                second_shutdown_delay_start = delay_starts[1] if shutdown_deadline_profile else None
                first_delay_output = (
                    output[:second_shutdown_delay_start.start()]
                    if second_shutdown_delay_start is not None
                    else output
                )
                if cross_dimension_flush_profile:
                    position = M3_CROSS_DIMENSION_TEST_POSITION
                    region_x = (position[0] >> 4) >> 5
                    region_z = (position[2] >> 4) >> 5
                    expected_nether_region = (
                        fixture
                        / f"rs-fabric-m3-{run_id}"
                        / "DIM-1"
                        / "region"
                        / f"r.{region_x}.{region_z}.mca"
                    ).resolve()
                    cross_dimension_flush_evidence = verify_cross_dimension_flush_delay(
                        first_delay_output,
                        client_output,
                        client_report,
                        action_evidence,
                        live_tick_save_delay_run,
                        expected_nether_region,
                    )
                    action_evidence["crossDimensionFlush"] = cross_dimension_flush_evidence
                else:
                    live_tick_save_delay_evidence = verify_live_tick_region_write_delay(
                        first_delay_output,
                        client_report,
                        startup_sigquit_sent_monotonic_ns=(
                            live_tick_save_delay_run.get("startupSigquitSentMonotonicNs")
                            if live_tick_save_delay_run is not None
                            else None
                        ),
                        kernel_stall_evidence=(
                            live_tick_save_delay_run.get("kernelStall")
                            if kernel_stall_profile and live_tick_save_delay_run is not None
                            else None
                        ),
                    )
                    live_tick_save_delay_evidence["threadDumpSignalMonotonicNs"] = (
                        live_tick_save_delay_run["threadDumpSignalMonotonicNs"]
                    )
                    action_evidence["liveTickSaveDelay"] = live_tick_save_delay_evidence
                if shutdown_deadline_profile:
                    shutdown_deadline_evidence = verify_m3_shutdown_deadline(
                        output,
                        action_evidence,
                        client_output,
                        live_tick_save_delay_run,
                        kernel_stall=kernel_stall_profile,
                        kernel_stall_world_id=(
                            fuse_stall_seed["worldId"] if kernel_stall_profile else None
                        ),
                    )
                    action_evidence["shutdownDeadline"] = shutdown_deadline_evidence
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
            action_world_id = action_evidence["worldId"]
            action_level = action_evidence["worldName"]
            action_uuid = action_evidence["playerUuid"]
            action_position = tuple(action_evidence["position"])

            if observer_report_source.is_file():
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
                if reconnect_profile or offline_durable_inventory_callback_after_playerdata_force_crash
                else None
            )
            reload_chunk_state = None
            if cross_dimension_flush_profile:
                environment["RS_FABRIC_M3_TEST_CROSS_DIMENSION_FLUSH"] = "verify"
            environment["RS_FABRIC_BIND"] = f"127.0.0.1:{reload_rust_port}"
            with reload_runtime_log.open("wb") as log:
                process = subprocess.Popen(
                    [
                        runtime,
                        (
                            "--m3-player-action-glass-durable-recovery-smoke-reload"
                            if offline_durable_inventory_callback_after_playerdata_force_crash
                            else "--m3-player-inventory-callback-offline-durable-recovery-smoke-reload"
                            if offline_durable_inventory_callback_profile
                            else "--m3-player-inventory-callback-smoke-reload"
                            if inventory_callback_profile
                            else "--m3-player-action-smoke-reload"
                        ),
                        str(fixture),
                        ",".join(map(str, action_position)),
                    ],
                    cwd=fixture,
                    env=environment,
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
                    *([INVENTORY_CALLBACK_MOD_LOADED] if inventory_callback_profile else []),
                    *([PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY] if offline_durable_inventory_callback_profile else []),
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
                "M3Installed",
                "--allow-variable-spawn",
                "--allow-uncompressed",
                "--fabric-server-budget",
            ]
            if not offline_durable_inventory_callback_after_playerdata_force_crash:
                reload_client_command.extend(("--expect-block-update", "auto"))
            if reload_client_report is not None:
                reload_client_command.extend((
                    "--report", str(reload_client_report),
                    "--expect-block-in-chunk",
                    f"{action_position[0]},{action_position[1]},{action_position[2]}:"
                    f"{action_evidence['initialGlassStateId'] if offline_durable_inventory_callback_after_playerdata_force_crash else 0}",
                ))
            if offline_durable_inventory_callback_after_playerdata_force_crash:
                recovery_mod_ids = inventory_probe_ids(
                    read_recent(reload_runtime_log),
                    expected_enabled=False,
                    expected_off_thread_fault=False,
                )
                reload_client_command.extend((
                    "--expect-empty-inventory-packet-id",
                    str(recovery_mod_ids["packetId"]),
                ))
            if inventory_callback_profile and not offline_durable_inventory_callback_after_playerdata_force_crash:
                reload_client_command.extend((
                    "--expect-inventory-packet-id", str(inventory_packet_ids[0]),
                    "--expect-inventory-item-id", str(inventory_packet_ids[1]),
                    "--expect-inventory-item-count", "1",
                ))
            with reload_client_log.open("wb") as log:
                subprocess.run(
                    reload_client_command,
                    cwd=REPOSITORY,
                    env=environment,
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
            if cross_dimension_flush_profile:
                cross_dimension_flush_evidence["netherChunkRestore"] = (
                    verify_cross_dimension_nether_chunk_restore(reload_output)
                )
                cross_dimension_flush_evidence["netherChunkRestoredAfterSameWorldRestart"] = True
            reload_world_domain_ownership = verify_m3_world_domain_ownership(
                reload_output,
                label="saved-world reload runtime",
            )
            if reconnect_profile:
                if reconnect_client_report is None or reload_client_report is None:
                    raise RuntimeError("reconnect profile did not retain both Protocol 763 chunk reports")
                reload_chunk_state = target_chunk_block_state(
                    json.loads(reload_client_report.read_text(encoding="utf-8")),
                    action_position,
                    0,
                    "same-server reconnect",
                )
            elif offline_durable_inventory_callback_after_playerdata_force_crash:
                if reload_client_report is None:
                    raise RuntimeError("playerdata crash profile did not retain recovery Protocol 763 Chunk Data")
                reload_chunk_state = target_chunk_block_state(
                    json.loads(reload_client_report.read_text(encoding="utf-8")),
                    action_position,
                    action_evidence["initialGlassStateId"],
                    "saved-world reload",
                )
            process = None
            reload_world_id, reload_level = installed_world_identity(reload_output, "reload")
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
            reload_inventory_readback = (
                "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
                in reload_output
                and "item=minecraft:diamond" in reload_output
                and "count=1 empty_other_slots=true exact_player=true" in reload_output
                and any(line.startswith(INVENTORY_SYNC_RECEIVED) for line in reload_client_output.splitlines())
            )
            durable_reload_evidence = None
            if offline_durable_inventory_callback_after_playerdata_force_crash:
                durable_reload_evidence = verify_offline_playerdata_force_crash_recovery(
                    reload_output,
                    reload_client_output,
                    json.loads(reload_client_report.read_text(encoding="utf-8")),
                    action_evidence,
                )
            elif offline_durable_inventory_callback_profile:
                durable_reload_evidence = verify_offline_durable_inventory_callback_recovery(
                    reload_output,
                    reload_client_output,
                    action_evidence,
                )
            if inventory_callback_profile:
                reload_mod_ids = inventory_probe_ids(
                    reload_output,
                    expected_enabled=not offline_durable_inventory_callback_after_playerdata_force_crash,
                    expected_off_thread_fault=False,
                )
                if (
                    reload_mod_ids["packetId"],
                    reload_mod_ids["itemId"],
                ) != inventory_packet_ids:
                    raise RuntimeError(
                        "saved-world reload did not load the same enabled inventory callback Mod and Protocol 763 IDs"
                    )
            reload_expected_block = (
                f"block=minecraft:glass state_id={action_evidence['initialGlassStateId']} "
                "loaded=true write=false"
                if offline_durable_inventory_callback_after_playerdata_force_crash
                else "block=minecraft:air state_id=0 loaded=true write=false view_match=true exact_player=true"
            )
            reload_block_readback_matches = (
                any(
                    f"block=minecraft:glass state_id={action_evidence['initialGlassStateId']} "
                    f"loaded=true write=false view_match={value} exact_player=true" in reload_output
                    for value in ("true", "false")
                )
                if offline_durable_inventory_callback_after_playerdata_force_crash
                else reload_expected_block in reload_output
            )
            reload_expected_chunk_state = (
                reload_chunk_state is not None
                and reload_chunk_state.get("stateId")
                == (
                    action_evidence["initialGlassStateId"]
                    if offline_durable_inventory_callback_after_playerdata_force_crash
                    else 0
                )
            )
            if reload_status != 0 or (
                reload_world_id != action_world_id
                or reload_level != action_level
                or reload_uuid != action_uuid
                or persisted_position is None
                or tuple(map(int, persisted_position.groups())) != action_position
                or not reload_block_readback_matches
                or not (reload_expected_chunk_state if offline_durable_inventory_callback_after_playerdata_force_crash else reload_air_update)
                or (
                    inventory_callback_profile
                    and not offline_durable_inventory_callback_after_playerdata_force_crash
                    and not reload_inventory_readback
                )
                or "All dimensions are saved" not in reload_output
            ):
                raise RuntimeError(
                    "same-world reload did not read back the exact recovered block state for the same Protocol 763 identity:\n"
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
                "runtimeCommand": (
                    "--m3-player-action-glass-durable-recovery-smoke-reload"
                    if offline_durable_inventory_callback_after_playerdata_force_crash
                    else "--m3-player-inventory-callback-offline-durable-recovery-smoke-reload"
                    if offline_durable_inventory_callback_profile
                    else "--m3-player-inventory-callback-smoke-reload"
                    if inventory_callback_profile
                    else "--m3-player-action-smoke-reload"
                ),
                "runtimeExitCode": reload_status,
                "worldId": reload_world_id,
                "worldName": reload_level,
                "playerUuid": reload_uuid,
                "worldDomainOwnership": reload_world_domain_ownership,
                "rustBind": f"127.0.0.1:{reload_rust_port}",
                "sameWorld": True,
                "position": list(action_position),
                "serverReadRecoveredBlockFromSavedWorld": True,
                "sameClientIdentitySawRecoveredBlock": True,
                "serverReadAirFromSavedWorld": not offline_durable_inventory_callback_after_playerdata_force_crash,
                "sameClientIdentitySawAir": not offline_durable_inventory_callback_after_playerdata_force_crash,
                "serverReadGlassFromRecoveredWorld": offline_durable_inventory_callback_after_playerdata_force_crash,
                "sameClientIdentitySawGlass": offline_durable_inventory_callback_after_playerdata_force_crash,
                "chunkStateFromChunkData": reload_chunk_state,
                "serverReadDiamondFromSavedPlayerdata": reload_inventory_readback if inventory_callback_profile else None,
                "sameClientIdentitySawDiamond": reload_inventory_readback if inventory_callback_profile else None,
                "durableStartupRecovery": durable_reload_evidence,
                "logs": {
                    "runtime": {"path": reload_runtime_log.name, "bytes": reload_runtime_log.stat().st_size, "sha256": sha256(reload_runtime_log)},
                    "client": {"path": reload_client_log.name, "bytes": reload_client_log.stat().st_size, "sha256": sha256(reload_client_log)},
                    "observerReport": {"path": reload_observer_report.name, "bytes": reload_observer_report.stat().st_size, "sha256": sha256(reload_observer_report)},
                },
            }

        final_runtime_log = finalize_m3_runtime_log(
            runtime_log,
            fuse_process=fuse_stall_process,
            fuse_stall_seed=fuse_stall_seed,
            fuse_control_root=fuse_stall_control_root,
        )
        fuse_stall_process = None
        report = {
            "schema": 1,
            "runtimeCommand": (
                "--m3-player-action-offline-durable-inventory-callback-cross-dimension-flush-smoke"
                if cross_dimension_flush_profile
                else "--m3-player-action-offline-durable-inventory-callback-smoke"
                if region_write_delay_profile
                else
                "--m3-player-action-offline-durable-inventory-callback-smoke"
                if offline_durable_inventory_callback_and_reload
                else "--m3-player-action-offline-durable-inventory-callback-after-receipt-crash-smoke"
                if offline_durable_inventory_callback_after_receipt_crash
                else "--m3-player-action-offline-durable-inventory-callback-after-playerdata-force-crash-smoke"
                if offline_durable_inventory_callback_after_playerdata_force_crash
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
            "markers": m3_runtime_report_markers(
                output,
                include_session_completion=not offline_durable_inventory_callback_crash,
                include_player_action=(
                    args.player_action_and_reload
                    or reconnect_profile
                    or offline_durable_inventory_callback_profile
                ),
                include_inventory_callback=inventory_callback_profile,
                include_region_write_delay=region_write_delay_profile or shutdown_deadline_profile,
                include_durable_inventory=offline_durable_inventory_callback_profile,
                after_receipt_crash=offline_durable_inventory_callback_after_receipt_crash,
                shutdown_deadline=shutdown_deadline_profile,
                playerdata_force_crash=offline_durable_inventory_callback_after_playerdata_force_crash,
            ),
            **m3_java_server_listener_evidence(
                bind=expected_java_bind,
                properties_sha256=expected_properties_sha256,
                online_mode=online_auth_profile,
            ),
            "rustGrants": int(tick_summary.group(1)) if tick_summary is not None else None,
            "javaAcknowledgements": int(tick_summary.group(2)) if tick_summary is not None else None,
            "completedSessions": len(completed_sessions),
            "worldDomainOwnership": world_domain_ownership,
            "playerAction": action_evidence,
            "liveTickSaveDelay": live_tick_save_delay_evidence,
            "crossDimensionFlush": cross_dimension_flush_evidence,
            "kernelStall": (
                action_evidence.get("shutdownDeadline", {}).get("kernelStall")
                if kernel_stall_profile and isinstance(action_evidence, dict)
                else None
            ),
            "kernelStallFixture": (
                {
                    "worldId": fuse_stall_seed["worldId"],
                    "worldIdentityForcedBeforeRuntimeStartup": True,
                    "regionDirectoryMountedBeforeRuntimeStartup": True,
                    "fuseContractProbe": fuse_stall_contract,
                }
                if fuse_stall_seed is not None
                else None
            ),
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
                    "complete": False,
                    "reason": m3_observer_report_missing_reason(
                        after_receipt_crash=offline_durable_inventory_callback_after_receipt_crash,
                        shutdown_deadline=shutdown_deadline_profile,
                        playerdata_force_crash=offline_durable_inventory_callback_after_playerdata_force_crash,
                    ),
                }
            ),
            "logs": {
                "runtime": final_runtime_log,
                "client": {"path": client_log.name, "bytes": client_log.stat().st_size, "sha256": sha256(client_log)},
                **(
                    {"observerReport": {"path": observer_report.name, "bytes": observer_report.stat().st_size, "sha256": sha256(observer_report)}}
                    if observer_report is not None
                    else {}
                ),
                **(
                    {
                        "actionClientReport": {
                            "path": action_client_report.name,
                            "bytes": action_client_report.stat().st_size,
                            "sha256": sha256(action_client_report),
                        }
                    }
                    if action_client_report is not None and action_client_report.is_file()
                    else {}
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
                    }
                    if reconnect_client_report is not None
                    else {}
                ),
                **(
                    {
                        "reloadClientChunkReport": {
                            "path": reload_client_report.name,
                            "bytes": reload_client_report.stat().st_size,
                            "sha256": sha256(reload_client_report),
                        },
                    }
                    if reload_client_report is not None and reload_client_report.is_file()
                    else {}
                ),
            },
            "buildLogs": None if args.skip_build else {
                "gradle": {"path": gradle_log.name, "bytes": gradle_log.stat().st_size, "sha256": sha256(gradle_log)},
                "cargo": {"path": cargo_log.name, "bytes": cargo_log.stat().st_size, "sha256": sha256(cargo_log)},
            },
            "runtimeArtifacts": runtime_artifacts,
            "scope": (
                "one headless loopback Protocol 763 client performed the real installed-Fabric player action and inventory callback, then the Minecraft process halted immediately after the exact vanilla playerdata file and directory were forced and Rust read the saved file back, before region force, durable world receipt, or packet-gate release. A fresh recovery-only runtime discarded the pending world/playerdata intent, restored the same world cell to Glass and the same synthetic player's inventory to empty, and the same offline client decoded that exact Glass state from Chunk Data. Java remained the physical world and inventory writer. This proves this named crash boundary only; it does not prove licensed Mojang authentication, arbitrary Mod/Create compatibility, visual review, or M3 Exit"
                if offline_durable_inventory_callback_after_playerdata_force_crash
                else
                "one offline loopback Protocol 763 session halted the real installed Fabric 1.20.1 process immediately after Rust accepted the exact scoped world/playerdata durability receipt and before the outbound packet gate released. The client saw no post-action block or inventory packet; a fresh recovery-only runtime then read back the same saved world, Air block, and Diamond inventory for the same synthetic player UUID. Java remained the physical world and inventory writer. This does not prove licensed Mojang account authentication, arbitrary Mod/Create compatibility, visual world review, tick-summary completion, or M3 Exit"
                if offline_durable_inventory_callback_after_receipt_crash
                else
                "one headless loopback Protocol 763 player broke fixture Glass while an opt-in libc shim delayed the exact durable M3 region write by 52 seconds. The connected client answered KeepAlive during the delay; a captured JVM dump showed the Minecraft Server thread RUNNABLE and the StorageIoWorker in the real pwrite path. Rust withheld action packets until the exact durable receipt, and the same world/player inventory and Air block were read back after restart. This one injected local storage delay does not prove licensed authentication, arbitrary Mod/Create compatibility, sustained production I/O behavior, visual world review, or M3 Exit"
                if live_tick_save_delay_profile
                else
                "one headless Protocol 763 player committed a durable Overworld action while the exact Java-owned Nether region pwrite was delayed for 52 seconds. The Overworld receipt and packet gate completed during that Nether delay, KeepAlive remained matched, the Server thread stayed runnable while a StorageIoWorker was in pwrite, and the same Nether Stone plus Overworld Air and player inventory were read back after restarting the same world. The delay is injected at the local libc boundary; this does not model device-level stalls, licensed authentication, arbitrary Mod/Create compatibility, long-term production stability, visual review, or M3 Exit"
                if cross_dimension_flush_profile
                else
                "one headless Protocol 763 player committed the exact callback/world receipt through real installed Fabric, then a FUSE backend held the exact Anvil pwrite through Minecraft shutdown. At the M3 deadline, the worker notified its external supervisor; the supervisor sent SIGKILL, detached after a bounded reap window, and exited while /proc still showed the Java writer in D state at request_wait_answer. The inherited world lease kept the flock unavailable until the backend returned EIO and the worker exited. A fresh same-world runtime then read the committed Air block and Diamond inventory for the same player. This proves the injected local FUSE kernel-wait path on this Linux host; it does not prove a physical storage device failure, general Mod/Create compatibility, production endurance, or M3 Exit"
                if kernel_stall_profile
                else
                "one headless loopback Protocol 763 player committed the exact callback/world receipt, then held the connection while a second controlled 52-second same-region write was already in flight before session retirement and remained pending when real Fabric shutdown tried to drain it. A JVM thread dump correlated Minecraft's shutdown save wait with StorageIoWorker pwrite; the Rust runtime terminated at the 30-second deadline without a stop acknowledgement, and the explicit recovery-only runtime read the same world, Air block, and Diamond inventory for the same player UUID. The delay is injected at the local libc boundary and does not model an uninterruptible kernel/device failure, production restart supervision, licensed authentication, general Mod/Create compatibility, or M3 Exit"
                if shutdown_deadline_profile
                else
                "one offline loopback Protocol 763 session exercised a real installed Fabric 1.20.1 server and its separately loaded PlayerBlockBreakEvents.AFTER inventory Mod; Rust durably committed the exact callback playerdata readback and Glass-to-Air world receipt before releasing packets, then a fresh recovery-only runtime read back the same saved world, Air block, and Diamond inventory for the same synthetic player UUID. Java remained the physical world and inventory writer. This does not prove licensed Mojang account authentication, arbitrary Mod/Create compatibility, visual world review, or M3 Exit"
                if offline_durable_inventory_callback_and_reload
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
            "M3_INSTALLED_OFFLINE_DURABLE_INVENTORY_CALLBACK_AFTER_PLAYERDATA_FORCE_CRASH_AND_RELOAD_OK"
            if offline_durable_inventory_callback_after_playerdata_force_crash
            else "M3_INSTALLED_OFFLINE_DURABLE_INVENTORY_CALLBACK_AFTER_RECEIPT_CRASH_AND_RELOAD_OK"
            if offline_durable_inventory_callback_after_receipt_crash
            else "M3_INSTALLED_OFFLINE_DURABLE_INVENTORY_CALLBACK_FUSE_KERNEL_STALL_AND_RELOAD_OK"
            if kernel_stall_profile
            else "M3_INSTALLED_OFFLINE_DURABLE_INVENTORY_CALLBACK_SHUTDOWN_DEADLINE_AND_RELOAD_OK"
            if shutdown_deadline_profile
            else "M3_INSTALLED_OFFLINE_DURABLE_CROSS_DIMENSION_FLUSH_AND_RELOAD_OK"
            if cross_dimension_flush_profile
            else "M3_INSTALLED_OFFLINE_DURABLE_INVENTORY_CALLBACK_AND_RELOAD_OK"
            if offline_durable_inventory_callback_and_reload
            else "M3_INSTALLED_PLAYER_SESSION_OK"
        )
        print(f"{result_marker} report={report_path} sha256={sha256(report_path)}")
        if observer_report_source is not None and observer_report_source.exists():
            observer_report_source.unlink()
            observer_report_source.with_name(observer_report_source.name + ".lock").unlink(missing_ok=True)
    finally:
        if fuse_stall_process is not None:
            release_m3_fuse_region_writes(fuse_stall_control_root)
        if process is not None and not terminate_profile_runtime_group(process):
            raise TimeoutError(f"installed M3 runtime process group PGID={process.pid} remained alive after SIGKILL")
        if fuse_stall_process is not None:
            stop_m3_fuse_region_mount(
                fuse_stall_process,
                fuse_stall_seed["regionDirectory"],
                fuse_stall_control_root,
            )
        if not args.keep_fixture and fixture.is_dir():
            remove_owned_fixture(fixture)


if __name__ == "__main__":
    main()

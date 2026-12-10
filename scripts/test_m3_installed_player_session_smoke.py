#!/usr/bin/env python3
"""Unit tests for exact installed M3 player-action evidence correlation."""

import importlib.util
import hashlib
import json
from collections.abc import Callable
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from typing import Any
from unittest import mock


SCRIPT = Path(__file__).with_name("m3-installed-player-session-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_installed_player_session_smoke", SCRIPT)
smoke = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(smoke)


WORLD_ID = "1d1e1bec-198f-42ea-afd9-27554ae28bc0"
EPOCH = "010c24a7-4dbc-44aa-8c94-edd24354743f"
SNAPSHOT_IDEMPOTENCY_KEY = "27c92735-fb96-4032-a3ec-f6d6aaf090e7"
ACTION_IDEMPOTENCY_KEY = "437b6687-bc5b-4f2f-8ed8-88bb6808538a"
PLAYER_UUID = "0b3b0760-e994-7486-2655-b73835a0ddb2"
POSITION = (39, 70, -53)


def replace_marker_field(output, marker, old_value, new_value):
    lines = output.splitlines()
    indices = [index for index, line in enumerate(lines) if line.startswith(marker)]
    if len(indices) != 1:
        raise AssertionError(f"expected one marker {marker!r}, got {len(indices)}")
    index = indices[0]
    if old_value not in lines[index]:
        raise AssertionError(f"marker {marker!r} lacks field value {old_value!r}")
    lines[index] = lines[index].replace(old_value, new_value, 1)
    return "\n".join(lines) + "\n"


def move_marker_after(output, marker, after_marker):
    lines = output.splitlines()
    marker_indices = [index for index, line in enumerate(lines) if line.startswith(marker)]
    if len(marker_indices) != 1:
        raise AssertionError(f"expected one marker {marker!r}, got {len(marker_indices)}")
    moved = lines.pop(marker_indices[0])
    after_indices = [index for index, line in enumerate(lines) if line.startswith(after_marker)]
    if len(after_indices) != 1:
        raise AssertionError(f"expected one marker {after_marker!r}, got {len(after_indices)}")
    lines.insert(after_indices[0] + 1, moved)
    return "\n".join(lines) + "\n"


def action_evidence(client_ack_sequences="2,3", before_state_id=519, with_inventory_callback=False):
    inventory_receipt = (
        " inventory_callback_receipt=v1:rsfabric_m3_inventory_probe:player_block_break_after:"
        "player_inventory:0:minecraft:air:0:minecraft:diamond:1"
        if with_inventory_callback
        else ""
    )
    inventory_lines = (
        (
            f"{smoke.INVENTORY_CALLBACK_MOD_LOADED}enabled=true "
            "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            "domain=player_inventory slot=0 item_id=977 inventory_packet_id=19",
            f"{smoke.INVENTORY_CALLBACK_COMMITTED}world_id={WORLD_ID} epoch={EPOCH} operation_sequence=1 "
            f"idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 uuid={PLAYER_UUID} "
            "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            "domain=player_inventory slot=0 before=minecraft:air:0 after=minecraft:diamond:1 "
            "inventory_packet_id=19 item_id=977 callback_mod=rsfabric_m3_inventory_probe "
            "server_thread=true exact_player=true exact_world=true other_slots_unchanged=true",
            "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false",
        )
        if with_inventory_callback
        else ()
    )
    runtime_output = "\n".join(
        (
            f"{smoke.WORLD_READY} world_id={WORLD_ID} level=action-world "
            "marker_prepared=false marker_registered=false owner=java",
            f"{smoke.SESSION_COMPLETE} generation=1 uuid={PLAYER_UUID} username=M3Installed "
            "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
            f"{smoke.PLAYER_ACTION_WORLD_SNAPSHOT}world_id={WORLD_ID} epoch={EPOCH} "
            f"idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} sequence=374 generation=1 "
            f"player_uuid={PLAYER_UUID} dimension=minecraft:overworld "
            f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} block=minecraft:air state_id=0 "
            f"action_receipt=v1:1:{ACTION_IDEMPOTENCY_KEY}:2:3:minecraft:glass:{before_state_id}{inventory_receipt}",
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
            f"world_id={WORLD_ID} epoch={EPOCH} operation_sequence=1 "
            f"idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 uuid={PLAYER_UUID} "
            "dimension=minecraft:overworld "
            f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
            "expected=minecraft:glass result=minecraft:air state_id=0 "
            "vanilla_handler=true server_thread=true durable=false",
            *inventory_lines,
        )
    )
    client_output = (
        "M3_PLAYER_BLOCK_BREAK_OK "
        f"position=({POSITION[0]}, {POSITION[1]}, {POSITION[2]}) "
        f"glass_update=True initial_state_id=519 unpaired_abort_sent=True "
        f"acknowledged_abort_handoff=False "
        f"start_ack=True stop_ack=True sequence_start=1 sequence_end=3 "
        f"ack_sequences={client_ack_sequences} air_update=True final_state_id=0 packets=122\n"
        + (
            "INVENTORY_SYNC_RECEIVED packet_id=19 window_id=0 revision=3 slot_count=46 "
            "slot=36 item_id=977 count=1 observations=1\n"
            if with_inventory_callback
            else ""
        )
        + "LOGIN_AND_CHUNKS_OK login_success=1 game_join=1 chunk_data=77\n"
    )
    return runtime_output, client_output


def sequential_durable_action_evidence(dimension="minecraft:overworld"):
    second_position = (POSITION[0] + 1, POSITION[1], POSITION[2])
    second_snapshot_key = "7d8af681-c8e2-4e4c-b550-4d33f154a2d1"
    second_action_key = "4c0bb886-86f2-41d5-a23e-88d3d6e5c744"
    runtime_lines = [
        f"{smoke.WORLD_READY} world_id={WORLD_ID} level=action-world "
        "marker_prepared=false marker_registered=false owner=java",
        "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
        "authority=one-leased-world owner=java transport=Rust "
        "profile=offline-durable-sequential-two-cell-glass-break-with-rust-receipts",
        f"{smoke.ONLINE_AUTH_MODE}profile=OfflineDurableSequentialBlockBreak "
        "mode=OFFLINE bind=127.0.0.1:25565 proxy_ip_validation=false",
        "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address=127.0.0.1:25565 protocol=763 "
        "authentication=valence active_java_players=1 required_sessions=1",
        f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}java_policy_enabled=true recovery_only=false",
        f"{smoke.PLAYER_ACTION_BASELINE_PREPARED}position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
        "block=minecraft:glass state_id=519 region_file_force=true region_directory_force=true "
        f"region_readback=true pre_mutation=true exact_player=true player_uuid={PLAYER_UUID}",
        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PREPARED "
        f"position=BlockPos{{x={second_position[0]}, y={second_position[1]}, z={second_position[2]}}} "
        "block=minecraft:glass state_id=519 loaded=true write=true exact_player=true "
        f"player_uuid={PLAYER_UUID}",
        f"{smoke.SESSION_COMPLETE} generation=1 uuid={PLAYER_UUID} username=M3Installed "
        "rust_packets_to_java=80 java_packets_to_rust=40 java_outbound_bytes=1600 "
        "rust_disconnect=true java_close=true",
    ]
    if dimension != "minecraft:overworld":
        dimension_directory = "DIM-1" if dimension == "minecraft:the_nether" else "DIM1"
        runtime_lines.extend(
            (
                f"RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_BOUND dimension={dimension} "
                "exact_server_world=true exact_player=true rust_session_retained=true test_profile=true",
                f"RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_CHUNK_PRELOADED dimension={dimension} "
                "chunk=-4,0 loaded=true exact_player=true test_profile=true",
                "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_DIMENSION_BOUND "
                f"dimension={dimension} position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
                f"region_path=/fixture/{dimension_directory}/region/r.{POSITION[0] >> 9}.{POSITION[2] >> 9}.mca "
                "exact_world=true exact_player=true",
            )
        )
    actions = (
        (POSITION, ACTION_IDEMPOTENCY_KEY, SNAPSHOT_IDEMPOTENCY_KEY, 1, 2, 3),
        (second_position, second_action_key, second_snapshot_key, 2, 5, 6),
    )
    for index, (position, action_key, snapshot_key, operation, first_ack, stop_ack) in enumerate(actions, start=1):
        x, y, z = position
        tick_sequence = 373 + index
        digest = str(index) * 64
        runtime_lines.extend(
            (
                f"{smoke.PLAYER_ACTION_DURABLE_INTENT}sequence={tick_sequence} revision={index} "
                f"operation_sequence={operation} action_idempotency_key={action_key} "
                f"tick_idempotency_key={snapshot_key} dimension={dimension} position={x},{y},{z} "
                "before=minecraft:glass before_state_id=519 after=minecraft:air after_state_id=0 "
                "revision_authority=rust participant_readback=true file_force=true directory_force=true "
                f"chunk_save_held_until_ack=true before_vanilla_write=true digest={digest}",
                f"{smoke.PLAYER_ACTION_DURABILITY_GATE_ARMED}tick_sequence={tick_sequence} "
                f"operation_sequence={operation} generation=1 position={x},{y},{z}",
                "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
                f"world_id={WORLD_ID} epoch={EPOCH} operation_sequence={operation} "
                f"idempotency_key={action_key} generation=1 uuid={PLAYER_UUID} "
                f"dimension={dimension} position=class_2338{{x={x}, y={y}, z={z}}} "
                "expected=minecraft:glass result=minecraft:air state_id=0 "
                "vanilla_handler=true server_thread=true durable=false",
                f"{smoke.PLAYER_ACTION_WORLD_SNAPSHOT}world_id={WORLD_ID} epoch={EPOCH} "
                f"idempotency_key={snapshot_key} sequence={374 + index} generation=1 "
                f"player_uuid={PLAYER_UUID} dimension={dimension} position={x},{y},{z} "
                f"block=minecraft:air state_id=0 action_receipt=v1:{operation}:{action_key}:"
                f"{first_ack}:{stop_ack}:minecraft:glass:519 inventory_callback_receipt=none",
                f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_STAGED}sequence={tick_sequence} "
                f"revision={index} operation_sequence={operation} action_idempotency_key={action_key} "
                f"tick_idempotency_key={snapshot_key} dimension={dimension} position={x},{y},{z} "
                "before=minecraft:glass before_state_id=519 after=minecraft:air after_state_id=0 "
                f"rust_accepted=true intent_forced_before_mutation=true chunk_save_held_until_ack=true "
                f"durable=false digest={digest}",
                f"{smoke.WORLD_COMMIT_DURABLE_ACCEPTED}sequence={tick_sequence} "
                f"revision={index} durable_revision={index}",
                f"{smoke.WORLD_DURABLE_RECEIPT_SCOPE}sequence={tick_sequence} revision={index} "
                "receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier "
                "whole_world_flush_required=false global_flush=false "
                "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
                "participant_and_region_forced=true playerdata_forced_if_transition=true "
                "persisted_state_readback=true",
                f"{smoke.WORLD_DURABLE_RECEIPT}world_id={WORLD_ID} sequence={tick_sequence} "
                f"revision={index} dimension={dimension} position={x},{y},{z} "
                "after=minecraft:air after_state_id=0 global_flush=false "
                "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
                "participant_readback=true participant_wal_cleared=true participant_file_force=true "
                "participant_directory_force=true region_file_force=true region_directory_force=true "
                "receipt_participant_file_force=true receipt_participant_directory_force=true "
                f"receipt_region_file_force=true receipt_region_directory_force=true "
                f"chunk_clean_at_region_save=true digest={digest} durable=true",
                f"{smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED}tick_sequence={tick_sequence} "
                f"operation_sequence={operation} generation=1 position={x},{y},{z} durable_receipt=true",
                "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_IDENTITY "
                f"tick_sequence={tick_sequence} world_id={WORLD_ID} operation_sequence={operation} "
                f"generation=1 position={x},{y},{z} durable_receipt=true",
            )
        )
    runtime_lines.extend(
        (
            "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count=2 required=2",
            "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=2 stop_packets=2 "
            "world_change=true action_transaction_committed=true",
            "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
            "rust_grants=375 java_acks=375 failure=None",
        )
    )
    client_lines = []
    for position, initial, start, end, first_ack, stop_ack in (
        (POSITION, POSITION, 1, 3, 2, 3),
        (second_position, POSITION, 4, 6, 5, 6),
    ):
        del initial
        x, y, z = position
        client_lines.append(
            f"M3_PLAYER_BLOCK_BREAK_OK position=({x}, {y}, {z}) glass_update=True "
            f"initial_state_id=519 unpaired_abort_sent=True acknowledged_abort_handoff=False "
            f"start_ack=True stop_ack=True "
            f"sequence_start={start} sequence_end={end} ack_sequences={first_ack},{stop_ack} "
            "air_update=True final_state_id=0 packets=122"
        )
    client_lines.extend(
        (
            "M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK actions=2 "
            f"first=({POSITION[0]}, {POSITION[1]}, {POSITION[2]}) "
            f"second=({second_position[0]}, {second_position[1]}, {second_position[2]}) "
            "final_state_ids=0 second_final_state_id=0 second_handoff_failure_disconnect=false "
            "same_connection=true sequence_ranges=1-3,4-6",
            "LOGIN_AND_CHUNKS_OK login_success=1 game_join=1 chunk_data=77",
        )
    )
    return "\n".join(runtime_lines), "\n".join(client_lines)


def player_break_callback_fallback_evidence():
    runtime_output, client_output = sequential_durable_action_evidence()
    first_position = POSITION
    second_position = (POSITION[0] + 1, POSITION[1], POSITION[2])
    java_owned_position = (POSITION[0], POSITION[1], POSITION[2] + 1)
    second_action_key = "4c0bb886-86f2-41d5-a23e-88d3d6e5c744"
    lines = runtime_output.splitlines()
    second_snapshot = next(
        index
        for index, line in enumerate(lines)
        if line.startswith(smoke.PLAYER_ACTION_WORLD_SNAPSHOT) and "sequence=376 " in line
    )
    lines[second_snapshot] = lines[second_snapshot].replace("action_receipt=v1:2:", "action_receipt=v4:2:", 1)

    first_intent = next(
        index
        for index, line in enumerate(lines)
        if line.startswith(smoke.PLAYER_ACTION_DURABLE_INTENT) and "operation_sequence=1 " in line
    )
    first_start_authorization = (
        "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED "
        f"world_id={WORLD_ID} epoch={EPOCH} operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} "
        f"generation=1 uuid={PLAYER_UUID} phase=start packet_sequence=2 "
        f"position=BlockPos{{x={first_position[0]}, y={first_position[1]}, z={first_position[2]}}} "
        "expected=minecraft:glass vanilla_handler=true"
    )
    first_stop_authorization = first_start_authorization.replace(
        "phase=start packet_sequence=2",
        "phase=stop packet_sequence=3",
        1,
    )
    lines.insert(first_intent, first_start_authorization)
    first_commit = next(
        index
        for index, line in enumerate(lines)
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
        and "operation_sequence=1 " in line
    )
    lines.insert(first_commit, first_stop_authorization)

    first_release = next(
        index
        for index, line in enumerate(lines)
        if line.startswith(smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        and "tick_sequence=374 " in line
    )
    interest_logs = [
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED event=AFTER "
        "pending_player_action_start=false pending_rust_mutation=false player_break_scope=false",
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_TEST_REGISTERED_AFTER_RUST_ACTION "
        f"position={first_position[0]},{first_position[1]},{first_position[2]} "
        f"player_uuid={PLAYER_UUID} snapshot_present=true pending_rust_mutation=false listener_registered=true",
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_SECOND_ACTION_BARRIER_RELEASED "
        "first_action_rust_committed=true listener_registered=true ready_file_created=true",
    ]
    lines[first_release + 1 : first_release + 1] = interest_logs

    second_intent = next(
        index
        for index, line in enumerate(lines)
        if line.startswith(smoke.PLAYER_ACTION_DURABLE_INTENT) and "operation_sequence=2 " in line
    )
    fallback_start_logs = [
        "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED "
        f"world_id={WORLD_ID} epoch={EPOCH} operation_sequence=2 idempotency_key={second_action_key} "
        f"generation=1 uuid={PLAYER_UUID} phase=start packet_sequence=5 "
        f"position=BlockPos{{x={second_position[0]}, y={second_position[1]}, z={second_position[2]}}} "
        "expected=minecraft:glass vanilla_handler=true",
        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=player-block-break-callback-interest "
        f"position=BlockPos{{x={second_position[0]}, y={second_position[1]}, z={second_position[2]}}} "
        "before=minecraft:glass before_state_id=519 durable_handoff_required=true",
    ]
    lines[second_intent:second_intent] = fallback_start_logs
    second_commit = next(
        index
        for index, line in enumerate(lines)
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
        and "operation_sequence=2 " in line
    )
    lines.insert(
        second_commit,
        fallback_start_logs[0].replace(
            "phase=start packet_sequence=5",
            "phase=stop packet_sequence=6",
            1,
        ),
    )
    second_gate = next(
        index
        for index, line in enumerate(lines)
        if line.startswith(smoke.PLAYER_ACTION_DURABILITY_GATE_ARMED) and "operation_sequence=2 " in line
    )
    fallback_write_logs = [
        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED generation=1 "
        f"operation_sequence=2 idempotency_key={second_action_key} dimension=minecraft:overworld "
        f"position=BlockPos{{x={second_position[0]}, y={second_position[1]}, z={second_position[2]}}} "
        "before=minecraft:glass before_state_id=519 after=minecraft:air after_state_id=0 "
        "ownership_handoff_before_write=true vanilla_writer=true",
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_WRITE_RESULT "
        f"action={second_position[0]},{second_position[1]},{second_position[2]} "
        f"tracked={first_position[0]},{first_position[1]},{first_position[2]} "
        "tracked_setter_result=true tracked_after=minecraft:gold_block tracked_state_id=2091 "
        f"java_owned={java_owned_position[0]},{java_owned_position[1]},{java_owned_position[2]} "
        "java_owned_setter_result=true java_owned_after=minecraft:gold_block "
        "java_owned_state_id=2091 pending_rust_mutation=false",
    ]
    lines[second_gate + 1 : second_gate + 1] = fallback_write_logs
    lines.insert(
        0,
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_PROBE_MOD_LOADED enabled=true "
        "delayed_registration=true late_registration_write_probe=false",
    )
    client_output = client_output.replace(
        "M3_PLAYER_BLOCK_BREAK_OK position=(" + ", ".join(map(str, second_position)) + ")",
        "M3_PLAYER_BREAK_SECOND_ACTION_BARRIER_RELEASED "
        "callback_registered_after_first_rust_action=true\n"
        "M3_PLAYER_BLOCK_BREAK_OK position=(" + ", ".join(map(str, second_position)) + ")",
        1,
    )
    completion = next(
        index for index, line in enumerate(lines) if line.startswith("RS_FABRIC_M3_TICK_GATE_COMPLETE ")
    )
    lines.insert(completion, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED")
    client_report = {
        "status": {"version": {"name": "1.20.1", "protocol": 763}},
        "login": {
            "loginSuccessPackets": 1,
            "gameJoinPackets": 1,
            "playerActions": [
                {
                    "position": list(first_position),
                    "finalStateId": 0,
                    "postStopObservedBlockUpdates": [],
                },
                {
                    "position": list(second_position),
                    "finalStateId": 0,
                    "postStopObservedBlockUpdates": [
                        {"packetId": 10, "position": list(first_position), "stateId": 2091},
                        {"packetId": 10, "position": list(java_owned_position), "stateId": 2091},
                        {"packetId": 10, "position": list(second_position), "stateId": 0},
                    ],
                },
            ]
        },
    }
    return "\n".join(lines), client_output, client_report


def player_break_callback_fallback_replan_evidence():
    runtime_output, client_output, client_report = player_break_callback_fallback_evidence()
    first_position = POSITION
    second_position = (POSITION[0] + 1, POSITION[1], POSITION[2])
    second_action_key = "4c0bb886-86f2-41d5-a23e-88d3d6e5c744"
    lines = runtime_output.splitlines()
    lines = [
        line.replace("enabled=true", "enabled=false", 1)
        if line.startswith("RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_PROBE_MOD_LOADED ")
        else line
        for line in lines
    ]
    lines.insert(
        1,
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_PROBE_MOD_LOADED "
        "enabled=true exact_second_action=true registration_request_required=true",
    )

    first_action_marker = (
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_FIRST_ACTION_COMMITTED "
        f"position={first_position[0]},{first_position[1]},{first_position[2]} "
        f"player_uuid={PLAYER_UUID} snapshot_present=true pending_rust_mutation=false "
        "listener_registered=false ready_file_created=true"
    )
    lines = [
        first_action_marker
        if line.startswith("RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_SECOND_ACTION_BARRIER_RELEASED ")
        else line
        for line in lines
        if not line.startswith("RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED ")
        and not line.startswith(
            "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_TEST_REGISTERED_AFTER_RUST_ACTION "
        )
    ]

    second_start_authorization = next(
        line
        for line in lines
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ")
        and "operation_sequence=2 " in line
        and " phase=start " in line
    )
    second_stop_authorization = next(
        line
        for line in lines
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ")
        and "operation_sequence=2 " in line
        and " phase=stop " in line
    )
    callback_interest = (
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED event=AFTER "
        "pending_player_action_start=true pending_rust_mutation=false player_break_scope=false"
    )
    callback_registration = (
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_TEST_REGISTERED "
        f"first_action={first_position[0]},{first_position[1]},{first_position[2]} "
        f"player_uuid={PLAYER_UUID} request_file=true listener_registered=true"
    )
    replan_marker = (
        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_REPLANNED "
        "reason=player-block-break-callback-interest operation_sequence=2 "
        f"idempotency_key={second_action_key} generation=1 uuid={PLAYER_UUID} "
        f"position={second_position[0]},{second_position[1]},{second_position[2]} "
        "start_packet_sequence=5 stop_packet_sequence=6 before=minecraft:glass "
        "before_state_id=519 rust_start_cancelled=true before_world_commit=true"
    )
    lines = [
        line
        for line in lines
        if line not in (second_start_authorization, second_stop_authorization)
        and not line.startswith("RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK ")
    ]
    second_intent = next(
        index
        for index, line in enumerate(lines)
        if line.startswith(smoke.PLAYER_ACTION_DURABLE_INTENT)
        and "operation_sequence=2 " in line
    )
    lines[second_intent:second_intent] = [
        second_start_authorization,
        callback_interest,
        callback_registration,
        second_stop_authorization,
        replan_marker,
    ]

    client_output = client_output.replace(
        "M3_PLAYER_BREAK_SECOND_ACTION_BARRIER_RELEASED "
        "callback_registered_after_first_rust_action=true",
        "M3_PLAYER_BREAK_SECOND_ACTION_BARRIER_RELEASED "
        "first_action_rust_committed=true callback_registered=false",
        1,
    )
    second_action_barrier = (
        "M3_PLAYER_BREAK_SECOND_ACTION_BARRIER_RELEASED "
        "first_action_rust_committed=true callback_registered=false\n"
    )
    if second_action_barrier not in client_output:
        raise AssertionError("replan client fixture lost the first-action barrier release")
    client_output = client_output.replace(
        second_action_barrier,
        second_action_barrier
        + "M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_READY position=second start_sequence=5 stop_sequence=6\n"
        + "M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_RELEASED position=second start_sequence=5 stop_sequence=6\n",
        1,
    )
    return "\n".join(lines), client_output, client_report


def late_callback_write_fence_evidence():
    x, y, z = POSITION
    target = (x + 2, y, z)
    action_key = ACTION_IDEMPOTENCY_KEY
    runtime_lines = [
        f"{smoke.WORLD_READY} world_id={WORLD_ID} level=action-world "
        "marker_prepared=false marker_registered=false owner=java",
        f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=1 uuid={PLAYER_UUID} username=M3Installed",
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_PROBE_MOD_LOADED enabled=false "
        "delayed_registration=true late_registration_write_probe=true",
    ]
    authorization = (
        "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED "
        f"world_id={WORLD_ID} epoch={EPOCH} operation_sequence=1 idempotency_key={action_key} "
        f"generation=1 uuid={PLAYER_UUID} phase=start packet_sequence=2 "
        f"position=BlockPos{{x={x}, y={y}, z={z}}} expected=minecraft:glass vanilla_handler=true"
    )
    runtime_lines.extend((
        authorization,
        authorization.replace("phase=start packet_sequence=2", "phase=stop packet_sequence=3", 1),
        f"{smoke.PLAYER_ACTION_DURABLE_INTENT}sequence=373 revision=1 operation_sequence=1 "
        f"action_idempotency_key={action_key} tick_idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} "
        f"dimension=minecraft:overworld position={x},{y},{z} before=minecraft:glass "
        "before_state_id=519 after=minecraft:air after_state_id=0 revision_authority=rust "
        "participant_readback=true file_force=true directory_force=true "
        f"chunk_save_held_until_ack=true before_vanilla_write=true digest={'c' * 64}",
        "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED event=AFTER "
        "pending_player_action_start=false pending_rust_mutation=true player_break_scope=true",
        "RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_REGISTERED "
        f"action={x},{y},{z} target={target[0]},{target[1]},{target[2]} "
        "target_tracked_cell=false pending_rust_mutation=true registered_at_try_break_head=true",
        "RS_FABRIC_M3_PENDING_RUST_WORLD_CELL_WRITE_DENIED operation_sequence=1 "
        f"position={target[0]},{target[1]},{target[2]} current=minecraft:air requested=minecraft:gold_block "
        "pending_rust_mutation=true tracked_cell=false player_break_scope=true "
        "reason=world-write-would-race-rust-commit",
        "RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_WRITE_RESULT "
        f"action={x},{y},{z} target={target[0]},{target[1]},{target[2]} "
        "pending_rust_mutation=true setter_result=false after=minecraft:air after_state_id=0",
    ))
    client_output = "\n".join((
        "LOGIN_AND_CHUNKS_OK login_success=1 game_join=1 chunk_data=77",
        f"M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT position=({x}, {y}, {z}) "
        "glass_update=True initial_state_id=519 unpaired_abort_sent=True "
        "start_sent=True stop_sent=True start_ack=False stop_ack=False packets=23",
    ))
    client_report = {
        "status": {"version": {"name": "1.20.1", "protocol": 763}},
        "login": {
            "loginSuccessPackets": 1,
            "gameJoinPackets": 1,
            "playerAction": {
                "position": list(POSITION),
                "abruptDisconnect": True,
                "expectedInitialStateId": 519,
                "glassUpdateObserved": True,
                "initialBlockUpdates": [{"position": list(POSITION), "stateId": 519}],
            },
        },
    }
    return "\n".join(runtime_lines), client_output, client_report


def _first_index(lines: list[str], prefix: str) -> int:
    return next(index for index, line in enumerate(lines) if line.startswith(prefix))


def _remove_line(prefix: str) -> Callable[[list[str]], None]:
    def mutate(lines: list[str]) -> None:
        del lines[_first_index(lines, prefix)]

    return mutate


def _insert_line_before(prefix: str, row: str) -> Callable[[list[str]], None]:
    def mutate(lines: list[str]) -> None:
        lines.insert(_first_index(lines, prefix), row)

    return mutate


def _insert_line_after(prefix: str, row: str) -> Callable[[list[str]], None]:
    def mutate(lines: list[str]) -> None:
        lines.insert(_first_index(lines, prefix) + 1, row)

    return mutate


def _move_line_before(prefix: str, target: str) -> Callable[[list[str]], None]:
    def mutate(lines: list[str]) -> None:
        row = lines.pop(_first_index(lines, prefix))
        lines.insert(_first_index(lines, target), row)

    return mutate


def _duplicate_line(prefix: str) -> Callable[[list[str]], None]:
    def mutate(lines: list[str]) -> None:
        index = _first_index(lines, prefix)
        lines.insert(index + 1, lines[index])

    return mutate


def _move_lines_after(target: str, *prefixes: str) -> Callable[[list[str]], None]:
    def mutate(lines: list[str]) -> None:
        moved = [lines.pop(_first_index(lines, prefix)) for prefix in prefixes]
        index = _first_index(lines, target) + 1
        lines[index:index] = moved

    return mutate


def java_fallback_after_write_crash_evidence():
    fallback_action_key = "b28f3d73-8a87-4817-b06d-6f377aab9891"
    fallback_tick_key = "fe4d8b2a-94dd-4758-a5ce-12ef35db6795"
    first_digest = "a" * 64
    fallback_digest = "b" * 64
    x, y, z = POSITION
    gold_state = 2091
    runtime_lines = [
        f"{smoke.WORLD_READY} world_id={WORLD_ID} level=action-world "
        "marker_prepared=false marker_registered=false owner=java",
        "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
        "authority=one-leased-world owner=java transport=Rust "
        "profile=offline-durable-glass-callback-java-gold-fallback-break-with-rust-receipts",
        f"{smoke.ONLINE_AUTH_MODE}profile=OfflineDurableJavaFallbackBlockBreak "
        "mode=OFFLINE bind=127.0.0.1:25565 proxy_ip_validation=false",
        "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address=127.0.0.1:25565 protocol=763 "
        "authentication=valence active_java_players=1 required_sessions=1",
        f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}java_policy_enabled=true recovery_only=false",
        f"{smoke.PLAYER_ACTION_BASELINE_PREPARED}position={x},{y},{z} block=minecraft:glass "
        f"state_id=519 region_file_force=true region_directory_force=true region_readback=true "
        f"pre_mutation=true exact_player=true player_uuid={PLAYER_UUID}",
        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=player-block-break-callback-interest "
        f"position=class_2338{{x={x}, y={y}, z={z}}} before=minecraft:glass before_state_id=519 "
        "durable_handoff_required=true",
        f"{smoke.PLAYER_ACTION_DURABLE_INTENT}sequence=374 revision=1 operation_sequence=1 "
        f"action_idempotency_key={ACTION_IDEMPOTENCY_KEY} tick_idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} "
        f"dimension=minecraft:overworld position={x},{y},{z} before=minecraft:glass before_state_id=519 "
        "after=minecraft:air after_state_id=0 revision_authority=rust participant_readback=true "
        f"file_force=true directory_force=true chunk_save_held_until_ack=true before_vanilla_write=true digest={first_digest}",
        f"{smoke.PLAYER_ACTION_DURABILITY_GATE_ARMED}tick_sequence=374 operation_sequence=1 "
        f"generation=1 position={x},{y},{z}",
        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED generation=1 operation_sequence=1 "
        f"idempotency_key={ACTION_IDEMPOTENCY_KEY} dimension=minecraft:overworld "
        f"position=class_2338{{x={x}, y={y}, z={z}}} before=minecraft:glass before_state_id=519 "
        "after=minecraft:air after_state_id=0 ownership_handoff_before_write=true vanilla_writer=true",
        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
        f"world_id={WORLD_ID} epoch={EPOCH} operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} "
        f"generation=1 uuid={PLAYER_UUID} dimension=minecraft:overworld "
        f"position=class_2338{{x={x}, y={y}, z={z}}} expected=minecraft:glass result=minecraft:air "
        "state_id=0 vanilla_handler=true server_thread=true durable=false",
        f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_STAGED}sequence=374 revision=1 operation_sequence=1 "
        f"action_idempotency_key={ACTION_IDEMPOTENCY_KEY} tick_idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} "
        f"dimension=minecraft:overworld position={x},{y},{z} before=minecraft:glass before_state_id=519 "
        "after=minecraft:air after_state_id=0 rust_accepted=true intent_forced_before_mutation=true "
        f"chunk_save_held_until_ack=true durable=false digest={first_digest}",
        f"{smoke.PLAYER_ACTION_WORLD_SNAPSHOT}world_id={WORLD_ID} epoch={EPOCH} "
        f"idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} sequence=375 generation=1 player_uuid={PLAYER_UUID} "
        f"dimension=minecraft:overworld position={x},{y},{z} block=minecraft:air state_id=0 "
        f"action_receipt=v4:1:{ACTION_IDEMPOTENCY_KEY}:2:3:minecraft:glass:519 "
        "inventory_callback_receipt=none",
        f"{smoke.PLAYER_ACTION_WORLD_CHANGE}generation=1 uuid={PLAYER_UUID} "
        f"position=class_2338{{x={x}, y={y}, z={z}}} from=minecraft:glass from_state_id=519 "
        "to=minecraft:air to_state_id=0 same_world=true players=1",
        f"{smoke.WORLD_COMMIT_DURABLE_ACCEPTED}sequence=374 revision=1 durable_revision=1",
        f"{smoke.WORLD_DURABLE_RECEIPT_SCOPE}sequence=374 revision=1 "
        "receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier "
        "whole_world_flush_required=false global_flush=false dimension_storage_io_barrier_completed=true "
        "exact_marker_chunk_forced=true participant_and_region_forced=true "
        "playerdata_forced_if_transition=true persisted_state_readback=true",
        f"{smoke.WORLD_DURABLE_RECEIPT}world_id={WORLD_ID} sequence=374 revision=1 "
        f"dimension=minecraft:overworld position={x},{y},{z} after=minecraft:air after_state_id=0 "
        "global_flush=false dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
        "participant_readback=true participant_wal_cleared=true participant_file_force=true "
        "participant_directory_force=true region_file_force=true region_directory_force=true "
        "receipt_participant_file_force=true receipt_participant_directory_force=true "
        f"receipt_region_file_force=true receipt_region_directory_force=true chunk_clean_at_region_save=true "
        f"digest={first_digest} durable=true",
        f"{smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED}tick_sequence=374 operation_sequence=1 "
        f"generation=1 position={x},{y},{z} durable_receipt=true",
        f"{smoke.UNKNOWN_WORLD_CALLBACK_MOD_LOADED}enabled=true "
        "callback_id=rsfabric_m3_inventory_probe:unknown_server_tick_world_write "
        "handoff_failure=none deferred_ticks=12",
        "RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_FALLBACK_PREPARED "
        f"position=BlockPos{{x={x}, y={y}, z={z}}} adjacent_fixture=false "
        f"exact_player=true player_uuid={PLAYER_UUID}",
        f"{smoke.UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED}"
        "callback_id=rsfabric_m3_inventory_probe:unknown_server_tick_world_write "
        "event=PlayerBlockBreakEvents.AFTER "
        f"position={x},{y},{z} before=minecraft:glass after=minecraft:air "
        "setter_deferred=true rust_write_permit=none",
        f"{smoke.UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT}"
        "callback_id=rsfabric_m3_inventory_probe:unknown_server_tick_world_write "
        "event=ServerTickEvents.END_SERVER_TICK setter=ServerWorld.setBlockState "
        f"position={x},{y},{z} before=minecraft:air after=minecraft:gold_block delay_ticks=12 "
        "handoff_failure=none rust_write_permit=none",
        f"{smoke.UNKNOWN_WORLD_CALLBACK_WRITE_RESULT}"
        "callback_id=rsfabric_m3_inventory_probe:unknown_server_tick_world_write "
        f"setter_result=true applied=true after=minecraft:gold_block state_id={gold_state} failure_expected=false",
        "RS_FABRIC_M3_PLAYER_ACTION_POST_ACK_TASK_QUEUED "
        "task=java-fallback-crash-baseline run_after_tick_ack=true",
        "RS_FABRIC_M3_JAVA_FALLBACK_CRASH_BASELINE_FORCED "
        f"world_id={WORLD_ID} revision=1 position={x},{y},{z} block=minecraft:gold_block "
        f"state_id={gold_state} owner=java rust_checkpoint_empty=true chunk_save_completed=true "
        "region_file_force=true region_directory_force=true exact_region_readback=true run_after_tick_ack=true",
        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_TOOL_PREPARED "
        f"item=minecraft:diamond_pickaxe count=1 hotbar_slot=0 selected_slot=0 exact_player=true player_uuid={PLAYER_UUID}",
        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=unsupported-block-baseline "
        f"position=BlockPos{{x={x}, y={y}, z={z}}} before=minecraft:gold_block "
        f"before_state_id={gold_state} durable_handoff_required=true",
        "RS_FABRIC_M3_JAVA_OWNER_MUTATION_CONTINUITY_ADMITTED revision=1 candidate_revision=2 "
        f"position={x},{y},{z} previous_after=minecraft:air previous_after_state_id=0 "
        f"before=minecraft:gold_block before_state_id={gold_state} "
        "participant_owner=java rust_checkpoint_empty=true same_target=true",
        f"{smoke.PLAYER_ACTION_DURABLE_INTENT}sequence=421 revision=2 operation_sequence=2 "
        f"action_idempotency_key={fallback_action_key} tick_idempotency_key={fallback_tick_key} "
        f"dimension=minecraft:overworld position={x},{y},{z} before=minecraft:gold_block "
        f"before_state_id={gold_state} after=minecraft:air after_state_id=0 revision_authority=rust "
        f"participant_readback=true file_force=true directory_force=true chunk_save_held_until_ack=true "
        f"before_vanilla_write=true digest={fallback_digest}",
        f"{smoke.PLAYER_ACTION_DURABILITY_GATE_ARMED}tick_sequence=421 operation_sequence=2 "
        f"generation=1 position={x},{y},{z}",
        "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED generation=1 "
        f"operation_sequence=2 idempotency_key={fallback_action_key} dimension=minecraft:overworld "
        f"position=BlockPos{{x={x}, y={y}, z={z}}} before=minecraft:gold_block "
        f"before_state_id={gold_state} after=minecraft:air after_state_id=0 "
        "ownership_handoff_before_write=true vanilla_writer=true",
        "RS_FABRIC_M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_HALT exit=89 tick_sequence=421 "
        f"operation_sequence=2 world_id={WORLD_ID} epoch={EPOCH} generation=1 "
        f"dimension=minecraft:overworld position={x},{y},{z} before=minecraft:gold_block "
        f"before_state_id={gold_state} after=minecraft:air after_state_id=0 "
        "setter_return=true region_file_force=false durable_receipt=false packet_gate_released=false",
    ]
    client_output = "\n".join(
        (
            f"M3_PLAYER_ACTION_TARGET_DISCOVERED_FROM_SERVER_UPDATE position=({x}, {y}, {z}) "
            "state_id=519 ray_entry_distance=1.25 candidate_update_count=2 source=block-update",
            "M3_CLIENT_HOTBAR_SLOT_SELECTED slot=0 packet_id=40 exact_protocol=true",
            f"M3_PLAYER_BLOCK_BREAK_OK position=({x}, {y}, {z}) glass_update=True initial_state_id=519 "
            "unpaired_abort_sent=True acknowledged_abort_handoff=False "
            "start_ack=True stop_ack=True sequence_start=1 sequence_end=3 "
            "ack_sequences=2,3 air_update=True final_state_id=0 packets=122",
            f"M3_PLAYER_BLOCK_FALLBACK_BASELINE_OBSERVED position=({x}, {y}, {z}) "
            f"previous_state_id=519 state_id={gold_state} packets=3",
            "M3_CLIENT_HOTBAR_SLOT_SELECTED slot=0 packet_id=40 exact_protocol=true",
            f"M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT position=({x}, {y}, {z}) "
            f"glass_update=True initial_state_id={gold_state} unpaired_abort_sent=True "
            "start_sent=True stop_sent=True start_ack=False stop_ack=False packets=3",
            f"M3_PLAYER_BLOCK_BREAK_FALLBACK_SEQUENCE_CRASHED actions_started=2 position=({x}, {y}, {z}) "
            "initial_state_ids=519,2091 same_connection=true sequence_ranges=1-3,4-6 "
            "crash_after_second_stop=true",
            "LOGIN_AND_CHUNKS_OK login_success=1 game_join=1 chunk_data=77",
        )
    )
    client_report = {
        "status": {"version": {"protocol": 763}},
        "login": {
            "loginSuccessPackets": 1,
            "gameJoinPackets": 1,
            "playerActions": [
                {
                    "position": list(POSITION),
                    "initialBlockId": "minecraft:glass",
                    "unmatchedAbortSequence": 1,
                    "expectedInitialStateId": 519,
                    "startSequence": 2,
                    "stopSequence": 3,
                    "acknowledgedSequences": [2, 3],
                    "initialBlockUpdates": [
                        {"position": list(POSITION), "stateId": 519},
                    ],
                    "glassUpdateObserved": True,
                    "abruptDisconnect": False,
                    "finalStateId": 0,
                },
                {
                    "position": list(POSITION),
                    "initialBlockId": None,
                    "unmatchedAbortSequence": 4,
                    "expectedInitialStateId": gold_state,
                    "startSequence": 5,
                    "stopSequence": 6,
                    "acknowledgedSequences": [5],
                    "initialBlockUpdates": [
                        {"position": list(POSITION), "stateId": gold_state},
                    ],
                    "abruptDisconnect": True,
                    "glassUpdateObserved": True,
                },
            ],
            "playerAction": None,
            "fallbackBaselineUpdates": [
                {"position": list(POSITION), "stateId": gold_state},
            ],
        },
    }
    client_report["login"]["playerAction"] = client_report["login"]["playerActions"][0]
    return "\n".join(runtime_lines), client_output, client_report


def durable_action_evidence():
    runtime_output, client_output = action_evidence()
    digest = "a" * 64
    baseline = (
        f"{smoke.PLAYER_ACTION_BASELINE_PREPARED}position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
        f"block=minecraft:glass state_id=519 region_file_force=true region_directory_force=true "
        f"region_readback=true pre_mutation=true exact_player=true player_uuid={PLAYER_UUID}"
    )
    runtime_output = baseline + "\n" + runtime_output
    intent = (
        f"{smoke.PLAYER_ACTION_DURABLE_INTENT}sequence=374 revision=1 operation_sequence=1 "
        f"action_idempotency_key={ACTION_IDEMPOTENCY_KEY} tick_idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} "
        f"dimension=minecraft:overworld position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
        "before=minecraft:glass before_state_id=519 after=minecraft:air after_state_id=0 "
        "revision_authority=rust participant_readback=true file_force=true directory_force=true "
        f"chunk_save_held_until_ack=true before_vanilla_write=true digest={digest}"
    )
    armed = (
        f"{smoke.PLAYER_ACTION_DURABILITY_GATE_ARMED}tick_sequence=374 operation_sequence=1 "
        f"generation=1 position={POSITION[0]},{POSITION[1]},{POSITION[2]}"
    )
    committed = next(
        line
        for line in runtime_output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
    )
    runtime_output = runtime_output.replace(
        committed,
        "\n".join(
            (
                f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}"
                "java_policy_enabled=true recovery_only=false",
                intent,
                armed,
                committed,
            )
        ),
        1,
    )
    runtime_output += "\n" + "\n".join(
        (
            f"{smoke.PLAYER_ACTION_WORLD_CHANGE}generation=1 uuid={PLAYER_UUID} "
            f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
            "from=minecraft:glass from_state_id=519 to=minecraft:air to_state_id=0 "
            "same_world=true players=1",
            smoke.PLAYER_ACTION_RECEIPTS_ACCEPTED,
            "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=1 "
            "world_change=true action_transaction_committed=true",
            f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_STAGED}sequence=374 revision=1 "
            "operation_sequence=1 "
            f"action_idempotency_key={ACTION_IDEMPOTENCY_KEY} "
            f"tick_idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} dimension=minecraft:overworld "
            f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} before=minecraft:glass "
            "before_state_id=519 after=minecraft:air after_state_id=0 "
            f"rust_accepted=true intent_forced_before_mutation=true chunk_save_held_until_ack=true durable=false digest={digest}",
            f"{smoke.WORLD_COMMIT_DURABLE_ACCEPTED}sequence=374 revision=1 durable_revision=1",
            f"{smoke.WORLD_DURABLE_RECEIPT_SCOPE}sequence=374 revision=1 "
            "receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier "
            "whole_world_flush_required=false global_flush=false "
            "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
            "participant_and_region_forced=true "
            "playerdata_forced_if_transition=true persisted_state_readback=true",
            f"{smoke.WORLD_DURABLE_RECEIPT}world_id={WORLD_ID} sequence=374 revision=1 "
            f"dimension=minecraft:overworld position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
            "after=minecraft:air after_state_id=0 global_flush=false "
            "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true participant_readback=true "
            "participant_wal_cleared=true participant_file_force=true participant_directory_force=true "
            "region_file_force=true region_directory_force=true receipt_participant_file_force=true "
            "receipt_participant_directory_force=true receipt_region_file_force=true "
            f"receipt_region_directory_force=true chunk_clean_at_region_save=true digest={digest} durable=true",
            f"{smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED}tick_sequence=374 "
            f"operation_sequence=1 generation=1 position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
            "durable_receipt=true",
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_IDENTITY "
            f"tick_sequence=374 world_id={WORLD_ID} operation_sequence=1 generation=1 "
            f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} durable_receipt=true",
        )
    )
    client_report = {
        "playerAction": {
            "performed": True,
            "button": "left",
            "target": "window-center",
            "holdSeconds": 1.0,
        },
    }
    auth_evidence = {
        "playerIdentity": {
            "generation": 1,
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
        }
    }
    return runtime_output, client_output, client_report, auth_evidence


def durable_fabric_callback_action_evidence():
    runtime_output, client_output, client_report, auth_evidence = durable_action_evidence()
    runtime_output = runtime_output.replace("username=M3Installed", "username=M3Online")
    runtime_output = runtime_output.replace(
        "block=minecraft:air state_id=0", "block=minecraft:gold_block state_id=2091"
    ).replace(
        "result=minecraft:air state_id=0", "result=minecraft:gold_block state_id=2091"
    ).replace(
        "to=minecraft:air to_state_id=0", "to=minecraft:gold_block to_state_id=2091"
    ).replace(
        "after=minecraft:air after_state_id=0", "after=minecraft:gold_block after_state_id=2091"
    )
    callback_grant = (
        "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED sequence=374 "
        f"world_id={WORLD_ID} epoch={EPOCH} dimension=minecraft:overworld "
        f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
        "callback=rsfabric:player-block-break-after before=minecraft:air state_id=0 "
        "after=minecraft:gold_block state_id=2091 one_shot=true"
    )
    callback_mutation = (
        "RS_FABRIC_M3_FABRIC_MOD_MUTATION event=PlayerBlockBreakEvents.AFTER "
        f"generation=1 uuid={PLAYER_UUID} dimension=minecraft:overworld "
        f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
        "from=minecraft:glass from_state_id=519 to=minecraft:gold_block to_state_id=2091 "
        "exact_player=true exact_world=true server_thread=true callback_block_entity=none"
    )
    action_commit_marker = "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
    runtime_output = runtime_output.replace(
        action_commit_marker,
        f"{callback_grant}\n{callback_mutation}\n{action_commit_marker}",
        1,
    )
    runtime_output = (
        "RS_FABRIC_M3_FABRIC_MOD_EVENT_REGISTERED event=PlayerBlockBreakEvents.AFTER\n"
        + runtime_output
        + "\nRS_FABRIC_M3_FABRIC_MOD_MUTATION_SUMMARY count=1 world_change=true"
    )
    return runtime_output, client_output, client_report, auth_evidence


def online_callback_after_write_crash_evidence():
    digest = "b" * 64
    gold_state_id = 2091
    port = 25576
    lines = [
        f"{smoke.ONLINE_AUTH_MODE}profile=OnlineDurableFabricCallbackAfterWriteCrash "
        f"mode=ONLINE bind=127.0.0.1:{port} proxy_ip_validation=false",
        "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
        "authority=one-leased-world owner=java transport=Rust "
        "profile=online-authenticated-durable-fabric-callback-after-write-crash",
        f"{smoke.WORLD_READY} world_id={WORLD_ID} level=online-action-world "
        "marker_prepared=false marker_registered=false owner=java",
        f"{smoke.TRANSPORT_READY} rust_clock_opportunities=40 clock_matched_grants=40 "
        "rust_grants=40 java_acks=40 address=127.0.0.1:25576",
        f"{smoke.RUST_AUTHENTICATED}generation=1 uuid={PLAYER_UUID} username=M3Online remote=127.0.0.1",
        f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid={PLAYER_UUID} username=M3Online",
        f"{smoke.RUST_PLAYER_BOUND}generation=1 uuid={PLAYER_UUID} username=M3Online "
        "players=1 remote=/127.0.0.1:0 handler=net.minecraft.class_3244",
        f"{smoke.PLAYER_ACTION_BASELINE_PREPARED}position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
        f"block=minecraft:glass state_id=519 region_file_force=true region_directory_force=true "
        f"region_readback=true pre_mutation=true exact_player=true player_uuid={PLAYER_UUID}",
        f"RS_FABRIC_M3_MUTATION_BASELINE_VERIFIED dimension=minecraft:overworld "
        f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} block=minecraft:glass state_id=519 "
        "chunk_worker_joined=true region_file_force=true region_directory_force=true exact_chunk_entry=true",
        smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY + "java_policy_enabled=true recovery_only=false",
        "RS_FABRIC_M3_FABRIC_MOD_EVENT_REGISTERED event=PlayerBlockBreakEvents.AFTER",
        f"RS_FABRIC_M3_RUST_WORLD_BLOCK_MUTATION_PREPARED sequence=374 revision=1 "
        f"operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 "
        f"player_uuid={PLAYER_UUID} dimension=minecraft:overworld "
        f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} before=minecraft:glass "
        f"intermediate_after=minecraft:air intermediate_state_id=0 after=minecraft:gold_block "
        f"after_state_id={gold_state_id} writer=vanilla-setter-plus-fabric-callback",
        f"{smoke.PLAYER_ACTION_DURABLE_INTENT}sequence=374 revision=1 operation_sequence=1 "
        f"action_idempotency_key={ACTION_IDEMPOTENCY_KEY} tick_idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} "
        f"dimension=minecraft:overworld position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
        f"before=minecraft:glass before_state_id=519 after=minecraft:gold_block after_state_id={gold_state_id} "
        "revision_authority=rust participant_readback=true file_force=true directory_force=true "
        f"chunk_save_held_until_ack=true before_vanilla_write=true digest={digest}",
        f"{smoke.PLAYER_ACTION_DURABILITY_GATE_ARMED}tick_sequence=374 operation_sequence=1 "
        f"generation=1 position={POSITION[0]},{POSITION[1]},{POSITION[2]}",
        f"RS_FABRIC_M3_RUST_WORLD_MUTATION_COMMITTED sequence=374 operation_sequence=1 "
        f"idempotency_key={ACTION_IDEMPOTENCY_KEY} world_id={WORLD_ID} epoch={EPOCH} "
        f"dimension=minecraft:overworld position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
        f"before=minecraft:glass before_state_id=519 vanilla_write_after=minecraft:air "
        f"vanilla_write_state_id=0 rust_committed_after=minecraft:gold_block rust_committed_state_id={gold_state_id} "
        "revision=1 projection_pending=true authority=rust",
        f"RS_FABRIC_M3_RUST_WORLD_BLOCK_WRITE_AUTHORIZED sequence=374 world_id={WORLD_ID} epoch={EPOCH} "
        f"dimension=minecraft:overworld position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
        "before=minecraft:glass state_id=519 after=minecraft:air state_id=0 one_shot=true",
        f"RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=1 operation_sequence=1 "
        f"idempotency_key={ACTION_IDEMPOTENCY_KEY} dimension=minecraft:overworld "
        f"position=BlockPos{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} phase=vanilla_break "
        "before=minecraft:glass before_state_id=519 after=minecraft:air after_state_id=0 "
        "single_use=true physical_writer=vanilla-server-world wal_forced_before_write=true",
        f"RS_FABRIC_M3_RUST_WORLD_MUTATION_PROJECTED world_id={WORLD_ID} epoch={EPOCH} sequence=374 "
        f"operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} dimension=minecraft:overworld "
        f"position=BlockPos{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
        "phase=vanilla_break after=minecraft:air after_state_id=0 "
        "projection_adapter=true setter_body_count=1 physical_writer=java",
        f"RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED sequence=374 world_id={WORLD_ID} epoch={EPOCH} "
        f"dimension=minecraft:overworld position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
        "callback=rsfabric:player-block-break-after before=minecraft:air state_id=0 "
        f"after=minecraft:gold_block state_id={gold_state_id} one_shot=true",
        f"RS_FABRIC_M3_RUST_WORLD_CALLBACK_WRITE_AUTHORIZED sequence=374 world_id={WORLD_ID} epoch={EPOCH} "
        f"dimension=minecraft:overworld position=BlockPos{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
        "callback=rsfabric:player-block-break-after before=minecraft:air state_id=0 "
        f"after=minecraft:gold_block state_id={gold_state_id} one_shot=true",
        f"RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=1 operation_sequence=1 "
        f"idempotency_key={ACTION_IDEMPOTENCY_KEY} dimension=minecraft:overworld "
        f"position=BlockPos{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} phase=fabric_callback "
        f"before=minecraft:air before_state_id=0 after=minecraft:gold_block after_state_id={gold_state_id} "
        "single_use=true callback=PlayerBlockBreakEvents.AFTER "
        "physical_writer=vanilla-server-world wal_forced_before_write=true",
        f"RS_FABRIC_M3_FABRIC_CALLBACK_AFTER_WRITE_CRASH_HALT exit=84 tick_sequence=374 "
        f"operation_sequence=1 world_id={WORLD_ID} epoch={EPOCH} dimension=minecraft:overworld "
        f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} callback=rsfabric:player-block-break-after "
        f"before=minecraft:air before_state_id=0 after=minecraft:gold_block after_state_id={gold_state_id} "
        "setter_return=true region_file_force=false durable_receipt=false",
    ]
    licensed_uuid_hash = hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest()
    licensed_username_hash = hashlib.sha256(b"M3Online").hexdigest()
    client_report = {
        "serverAddress": f"127.0.0.1:{port}",
        "clientConnectionObserved": True,
        "connectionLogMarker": f"Connecting to 127.0.0.1, {port}",
        "screenshot": "client.xwd",
        "screenshotSha256": "c" * 64,
        "clientLogSha256": "d" * 64,
        "visualWorldLoadReview": "REQUIRED",
        "expectedRuntimeExitCode": 84,
        "runtimeExitCodeAfterAction": 84,
        "playerAction": {
            "performed": True,
            "button": "left",
            "target": "window-center",
            "holdSeconds": 1.0,
        },
        "licensedProfileUsernameSha256": licensed_username_hash,
        "licensedProfileUuidSha256": licensed_uuid_hash,
    }
    return "\n".join(lines), client_report


def online_saved_air_reload_evidence(
    *,
    world_id=WORLD_ID,
    world_name="online-action-world",
    position=POSITION,
    block="minecraft:air",
    state_id=0,
    profile="OnlineVerifySavedAir",
    write="false",
    view_match=True,
    player_uuid=PLAYER_UUID,
    include_readback=True,
    recovery_action=None,
    inventory_callback=False,
    durable_recovery_action=None,
):
    port = 25572
    lines = [
        f"{smoke.ONLINE_AUTH_MODE}profile={profile} mode=ONLINE "
        f"bind=127.0.0.1:{port} proxy_ip_validation=false",
        "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
        "authority=one-leased-world owner=java transport=Rust "
        "profile="
        + (
            "online-authenticated-air-durable-recovery"
            if durable_recovery_action is not None
            and durable_recovery_action.get("authorityOwner") == "java"
            and block == "minecraft:air"
            else "online-authenticated-gold-durable-recovery"
            if durable_recovery_action is not None
            and durable_recovery_action.get("authorityOwner") == "java"
            else
            "online-authenticated-durable-callback-recovery"
            if durable_recovery_action is not None
            else
            "online-authenticated-saved-air-and-player-inventory-readback"
            if inventory_callback
            else "online-authenticated-transport-only"
        ),
        f"{smoke.WORLD_READY} world_id={world_id} level={world_name} "
        "marker_prepared=false marker_registered=false owner=java",
        f"{smoke.RUST_AUTHENTICATED}generation=1 uuid={player_uuid} "
        "username=M3Online remote=127.0.0.1:50123",
        f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid={player_uuid} username=M3Online",
        f"{smoke.RUST_PLAYER_BOUND}generation=1 uuid={player_uuid} username=M3Online "
        "players=1 remote=/127.0.0.1:0 handler=net.minecraft.class_3244",
        f"{smoke.RUST_PLAYER_COMPLETE}generation=1 uuid={player_uuid} username=M3Online "
        "rust_packets_to_java=31 java_packets_to_rust=10 java_outbound_bytes=4096 "
        "rust_disconnect=true java_close=true",
        f"{smoke.RUST_PLAYER_RETIRED}generation=1 uuid={player_uuid} username=M3Online "
        "rust_packets_to_java=31 java_packets_to_rust=10 java_outbound_bytes=4096 "
        "rust_disconnect=true java_close=true",
        "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
        "rust_grants=12 java_acks=12 failure=None driver=rust-tick-permit-scheduler",
    ]
    if recovery_action is not None:
        intent = recovery_action["durableIntent"]
        recovery_position = tuple(intent["position"])
        recovery_position_text = ",".join(map(str, recovery_position))
        recovery_markers = []
        callback = recovery_action.get("inventoryCallback")
        if isinstance(callback, dict):
            fault_boundary = recovery_action.get("expectedFaultBoundary")
            recovery_source = {
                "vanilla-playerdata-dat-to-dat_old-before-temp-install": "vanilla-backup",
                "playerdata-force-before-region-force": "canonical",
            "playerdata-readback-receipt-rejection": "canonical",
            }.get(fault_boundary)
            if recovery_source is None:
                raise AssertionError("playerdata WAL recovery fixture requires a known source boundary")
            player_uuid = callback["playerUuid"]
            recovery_source_file = (
                f"{player_uuid}.dat_old" if recovery_source == "vanilla-backup" else f"{player_uuid}.dat"
            )
            recovery_markers.extend(
                (
                    "RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE "
                    f"uuid={player_uuid} source={recovery_source} file={recovery_source_file}",
                    "RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED "
                    f"world_id={recovery_action['worldId']} sequence={intent['sequence']} "
                    f"revision={intent['revision']} operation_sequence={intent['operationSequence']} "
                    f"player_uuid={player_uuid} outcome=discarded inventory_state=empty "
                    "file_force=true directory_force=true exact_readback=true",
                )
            )
        lines[3:3] = recovery_markers + [
            f"{smoke.WORLD_COMMIT_INTENT_RECOVERED}outcome=discarded "
            f"revision={intent['revision']} live_matches=initial-before "
            f"world_id={recovery_action['worldId']} sequence={intent['sequence']} "
            f"dimension={intent['dimension']} position={recovery_position_text} "
            f"before={intent['beforeBlock']} before_state_id={intent['beforeStateId']} "
            f"after={intent['afterBlock']} after_state_id={intent['afterStateId']} digest={intent['digest']}",
            f"{smoke.WORLD_COMMIT_RECOVERY_RESOLVED}outcome=discarded revision={intent['revision']} "
            "block=minecraft:glass region_file_force=true region_directory_force=true "
            "participant_readback=true participant_file_force=true participant_directory_force=true "
            f"region_file_absent=false digest={intent['digest']} world_id={recovery_action['worldId']} "
            f"sequence={intent['sequence']} dimension={intent['dimension']} "
            f"position={recovery_position_text} before={intent['beforeBlock']} "
            f"before_state_id={intent['beforeStateId']} after={intent['afterBlock']} "
            f"after_state_id={intent['afterStateId']}",
        ]
        if isinstance(callback, dict):
            lines.append(
                "RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY phase=verify-empty "
                f"uuid={callback['playerUuid']} packet_id=18 window_id=0 slot_count=46 "
                "all_slots_empty=true exact_player=true"
            )
    if durable_recovery_action is not None:
        intent = durable_recovery_action.get("durableIntent")
        if intent is None:
            intent = durable_recovery_action["durableCommit"]["durableIntent"]
        position_text = ",".join(map(str, intent["position"]))
        if durable_recovery_action.get("authorityOwner") == "java":
            recovery_markers = [
                f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}"
                "java_policy_enabled=false recovery_only=true",
                f"RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED "
                f"world_id={durable_recovery_action['worldId']} "
                f"sequence={intent['sequence']} revision={intent['revision']} "
                f"dimension=minecraft:overworld position={position_text} "
                "after=minecraft:air after_state_id=0 checkpoint_present=false "
                f"baseline_route=java-owner-revision digest={intent['digest']}",
                "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED "
                f"revision={intent['revision']} revision_baseline_restored=true "
                "rust_cells_restored=false rust_map_invalidated=true "
                "live_receipt_match_required=false",
            ]
        else:
            recovery_markers = [
                f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}"
                "java_policy_enabled=false recovery_only=true",
                f"RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED "
                f"world_id={durable_recovery_action['worldId']} "
                f"sequence={intent['sequence']} revision={intent['revision']} "
                f"dimension=minecraft:overworld position={position_text} "
                "after=minecraft:air after_state_id=0 checkpoint_present=true "
                f"digest={intent['digest']}",
            ]
        lines[3:3] = recovery_markers
    if include_readback:
        lines.append(
            f"{smoke.PLAYER_ACTION_PERSISTENCE_RELOADED}"
            f"position=BlockPos{{x={position[0]}, y={position[1]}, z={position[2]}}} "
            f"block={block} state_id={state_id} loaded=true write={write} "
            f"view_match={str(view_match).lower()} "
            f"exact_player=true player_uuid={player_uuid}"
        )
    if inventory_callback:
        callback = (
            durable_recovery_action.get("inventoryCallback")
            if durable_recovery_action is not None
            else None
        )
        packet_id = (
            callback["serverObservedInventoryPacketId"] if callback is not None else 18
        )
        diamond_item_id = (
            callback["serverObservedDiamondItemId"] if callback is not None else 764
        )
        lines.extend(
            (
                f"{smoke.INVENTORY_CALLBACK_MOD_LOADED}enabled=true "
                "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
                "domain=player_inventory slot=0 "
                f"item_id={diamond_item_id} inventory_packet_id={packet_id} off_thread_fault=false",
                "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
                f"uuid={player_uuid} packet_id={packet_id} inventory_slot=0 screen_slot=36 "
                f"item=minecraft:diamond item_id={diamond_item_id} count=1 "
                "empty_other_slots=true exact_player=true",
            )
        )
    client_report = {
        "serverAddress": f"127.0.0.1:{port}",
        "realClientLoginAndWorldLoadPassed": False,
        "clientConnectionObserved": True,
        "connectionLogMarker": f"Connecting to 127.0.0.1, {port}",
        "visualWorldLoadReview": "REQUIRED",
        "licensedProfileUsernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        "licensedProfileUuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
        "screenshot": "/persistent/real-client.xwd",
        "screenshotSha256": "a" * 64,
        "clientLogSha256": "b" * 64,
        "playerAction": None,
    }
    return "\n".join(lines), client_report


def online_inventory_callback_action_evidence():
    port = 25573
    inventory_receipt = (
        "v1:rsfabric_m3_inventory_probe:player_block_break_after:"
        "player_inventory:0:minecraft:air:0:minecraft:diamond:1"
    )
    lines = [
        f"{smoke.ONLINE_AUTH_MODE}profile=OnlineInventoryCallback mode=ONLINE "
        f"bind=127.0.0.1:{port} proxy_ip_validation=false",
        "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
        "authority=one-leased-world owner=java transport=Rust "
        "profile=online-authenticated-fabric-inventory-callback-with-rust-receipt",
        f"{smoke.WORLD_READY} world_id={WORLD_ID} level=online-action-world "
        "marker_prepared=false marker_registered=false owner=java",
        f"{smoke.RUST_AUTHENTICATED}generation=1 uuid={PLAYER_UUID} "
        "username=M3Online remote=127.0.0.1:50123",
        f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid={PLAYER_UUID} username=M3Online",
        f"{smoke.RUST_PLAYER_BOUND}generation=1 uuid={PLAYER_UUID} username=M3Online "
        "players=1 remote=/127.0.0.1:0 handler=net.minecraft.class_3244",
        f"{smoke.RUST_PLAYER_COMPLETE}generation=1 uuid={PLAYER_UUID} username=M3Online "
        "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 "
        "rust_disconnect=true java_close=true",
        f"{smoke.RUST_PLAYER_RETIRED}generation=1 uuid={PLAYER_UUID} username=M3Online "
        "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 "
        "rust_disconnect=true java_close=true",
        "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
        "rust_grants=12 java_acks=12 failure=None driver=rust-tick-permit-scheduler",
        f"{smoke.INVENTORY_CALLBACK_MOD_LOADED}enabled=true "
        "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        "domain=player_inventory slot=0 item_id=764 inventory_packet_id=18 off_thread_fault=false",
        "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=fabric-callback "
        f"uuid={PLAYER_UUID} packet_id=18 inventory_slot=0 screen_slot=36 "
        "item=minecraft:diamond item_id=764 count=1 empty_other_slots=true exact_player=true",
        f"{smoke.INVENTORY_CALLBACK_COMMITTED}world_id={WORLD_ID} epoch={EPOCH} "
        f"operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 uuid={PLAYER_UUID} "
        "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        "domain=player_inventory slot=0 before=minecraft:air:0 after=minecraft:diamond:1 "
        "inventory_packet_id=18 item_id=764 callback_mod=rsfabric_m3_inventory_probe "
        "server_thread=true exact_player=true exact_world=true other_slots_unchanged=true",
        f"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id={WORLD_ID} epoch={EPOCH} "
        f"operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 uuid={PLAYER_UUID} "
        "dimension=minecraft:overworld "
        f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
        "expected=minecraft:glass result=minecraft:air state_id=0 "
        "vanilla_handler=true server_thread=true durable=false",
        f"{smoke.PLAYER_ACTION_WORLD_CHANGE}generation=1 uuid={PLAYER_UUID} "
        f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
        "from=minecraft:glass from_state_id=519 to=minecraft:air to_state_id=0 "
        "same_world=true players=1",
        f"{smoke.PLAYER_ACTION_WORLD_SNAPSHOT}world_id={WORLD_ID} epoch={EPOCH} "
        f"idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} sequence=374 generation=1 "
        f"player_uuid={PLAYER_UUID} dimension=minecraft:overworld "
        f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} block=minecraft:air state_id=0 "
        f"action_receipt=v1:1:{ACTION_IDEMPOTENCY_KEY}:2:3:minecraft:glass:519 "
        f"inventory_callback_receipt={inventory_receipt}",
        f"RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK world_id={WORLD_ID} epoch={EPOCH} "
        f"operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 uuid={PLAYER_UUID} "
        "callback_id=rsfabric_m3_inventory_probe:player_block_break_after slot=0 "
        "before=minecraft:air:0 after=minecraft:diamond:1 entries=1 playerdata_uuid_match=true "
        f"normal_save_readback=true file_bytes=256 sha256={'c' * 64}",
        smoke.PLAYER_ACTION_RECEIPTS_ACCEPTED,
        "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=1 "
        "world_change=true action_transaction_committed=true",
        "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false",
    ]
    client_report = {
        "serverAddress": f"127.0.0.1:{port}",
        "clientConnectionObserved": True,
        "connectionLogMarker": f"Connecting to 127.0.0.1, {port}",
        "visualWorldLoadReview": "REQUIRED",
        "licensedProfileUsernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        "licensedProfileUuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
        "screenshot": "/persistent/real-client.xwd",
        "screenshotSha256": "a" * 64,
        "clientLogSha256": "b" * 64,
        "playerAction": {
            "performed": True,
            "button": "left",
            "target": "window-center",
            "holdSeconds": smoke.ONLINE_INVENTORY_CALLBACK_ACTION_HOLD_SECONDS,
        },
    }
    return "\n".join(lines), client_report


def durable_inventory_callback_action_evidence(
    *, playerdata_force_crash=False, vanilla_playerdata_backup_crash=False
):
    if playerdata_force_crash and vanilla_playerdata_backup_crash:
        raise ValueError("playerdata crash fixtures select exactly one crash boundary")
    runtime_output, _, client_report, auth_evidence = durable_action_evidence()
    runtime_output = runtime_output.replace("username=M3Installed", "username=M3Online")
    inventory_receipt = (
        "v1:rsfabric_m3_inventory_probe:player_block_break_after:"
        "player_inventory:0:minecraft:air:0:minecraft:diamond:1"
    )
    snapshot_marker = "RS_FABRIC_M3_RUST_WORLD_SNAPSHOT_ACCEPTED "
    snapshot_lines = [line for line in runtime_output.splitlines() if line.startswith(snapshot_marker)]
    if len(snapshot_lines) != 1:
        raise AssertionError("durable inventory fixture requires one accepted Rust snapshot")
    runtime_output = runtime_output.replace(
        snapshot_lines[0],
        snapshot_lines[0] + f" inventory_callback_receipt={inventory_receipt}",
        1,
    )
    callback = (
        f"{smoke.INVENTORY_CALLBACK_COMMITTED}world_id={WORLD_ID} epoch={EPOCH} "
        f"operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 uuid={PLAYER_UUID} "
        "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        "domain=player_inventory slot=0 before=minecraft:air:0 after=minecraft:diamond:1 "
        "inventory_packet_id=19 item_id=977 callback_mod=rsfabric_m3_inventory_probe "
        "server_thread=true exact_player=true exact_world=true other_slots_unchanged=true"
    )
    persistence = (
        "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=fabric-callback "
        f"uuid={PLAYER_UUID} packet_id=19 inventory_slot=0 screen_slot=36 "
        "item=minecraft:diamond item_id=977 count=1 empty_other_slots=true exact_player=true"
    )
    mod = (
        f"{smoke.INVENTORY_CALLBACK_MOD_LOADED}enabled=true "
        "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
        "domain=player_inventory slot=0 item_id=977 inventory_packet_id=19 off_thread_fault=false"
    )
    action_marker = "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
    action_index = runtime_output.index(action_marker)
    runtime_output = runtime_output[:action_index] + "\n".join((mod, persistence, callback)) + "\n" + runtime_output[action_index:]
    runtime_output = smoke_test_move_marker_after(runtime_output, snapshot_marker, action_marker)

    digest = "d" * 64
    readback = (
        "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK "
        f"world_id={WORLD_ID} epoch={EPOCH} operation_sequence=1 "
        f"idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 uuid={PLAYER_UUID} "
        "callback_id=rsfabric_m3_inventory_probe:player_block_break_after slot=0 "
        "before=minecraft:air:0 after=minecraft:diamond:1 entries=1 playerdata_uuid_match=true "
        f"normal_save_readback=true file_force=true directory_force=true rust_receipt_accepted=true "
        f"sequence=374 file_bytes=256 sha256={digest}"
    )
    rust_readback = (
        "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED sequence=374 operation_sequence=1 "
        f"generation=1 player_uuid={PLAYER_UUID} file_bytes=256 sha256={digest} "
        "file_force=true directory_force=true exact_readback=true"
    )
    duplicate_player_save = (
        f"RS_FABRIC_M3_PLAYER_SAVE_DUPLICATE_SUPPRESSED scope=single:{PLAYER_UUID} "
        "reason=exact-playerdata-file-readback-owned"
    )
    durable_acceptance_marker = smoke.WORLD_COMMIT_DURABLE_ACCEPTED
    durable_acceptance_offset = runtime_output.index(durable_acceptance_marker)
    playerdata_readback_events = [rust_readback, readback]
    if not playerdata_force_crash and not vanilla_playerdata_backup_crash:
        playerdata_readback_events.append(duplicate_player_save)
    runtime_output = (
        runtime_output[:durable_acceptance_offset]
        + "\n".join(playerdata_readback_events)
        + "\n"
        + runtime_output[durable_acceptance_offset:]
    )
    port = 25574
    runtime_prefix = "\n".join(
        (
            f"{smoke.ONLINE_AUTH_MODE}profile="
            + (
                "OnlineDurableInventoryCallbackAfterPlayerDataForceCrash"
                if playerdata_force_crash
                else "OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash"
                if vanilla_playerdata_backup_crash
                else "OnlineDurableInventoryCallback"
            )
            + " mode=ONLINE "
            f"bind=127.0.0.1:{port} proxy_ip_validation=false",
            "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
            "authority=one-leased-world owner=java transport=Rust "
            "profile="
            + (
                "online-authenticated-playerdata-force-before-region-force-crash"
                if playerdata_force_crash
                else "online-authenticated-vanilla-playerdata-backup-before-install-crash"
                if vanilla_playerdata_backup_crash
                else "online-authenticated-durable-fabric-inventory-callback-with-rust-receipt"
            ),
            f"{smoke.RUST_AUTHENTICATED}generation=1 uuid={PLAYER_UUID} username=M3Online remote=127.0.0.1:50123",
            f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid={PLAYER_UUID} username=M3Online",
            f"{smoke.RUST_PLAYER_BOUND}generation=1 uuid={PLAYER_UUID} username=M3Online "
            "players=1 remote=/127.0.0.1:0 handler=net.minecraft.class_3244",
            f"{smoke.TRANSPORT_READY} rust_clock_opportunities=40 clock_matched_grants=40 "
            "rust_grants=40 java_acks=40 address=127.0.0.1:25574",
        )
    )
    runtime_output = runtime_prefix + "\n" + runtime_output
    if playerdata_force_crash:
        forbidden = {
            smoke.WORLD_COMMIT_DURABLE_ACCEPTED,
            smoke.WORLD_DURABLE_RECEIPT,
            smoke.WORLD_DURABLE_RECEIPT_SCOPE,
            smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED,
            smoke.PLAYER_ACTION_RECEIPTS_ACCEPTED,
            smoke.PROFILE_COMPLETE,
            smoke.RUST_PLAYER_COMPLETE,
            smoke.RUST_PLAYER_RETIRED,
            "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ",
            "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ",
            "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED",
        }
        runtime_output = "\n".join(
            line for line in runtime_output.splitlines()
            if not any(line.startswith(marker) for marker in forbidden)
        )
        runtime_output += (
            "\nRS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED "
            "sequence=374 operation_sequence=1 file_force=true directory_force=true "
            "rust_receipt_accepted=true\n"
        )
        client_report.update(
            {
                "serverAddress": f"127.0.0.1:{port}",
                "clientConnectionObserved": True,
                "connectionLogMarker": f"Connecting to 127.0.0.1, {port}",
                "visualWorldLoadReview": "REQUIRED",
                "licensedProfileUsernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
                "licensedProfileUuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
                "screenshot": "/persistent/real-client.xwd",
                "screenshotSha256": "e" * 64,
                "clientLogSha256": "f" * 64,
                "expectedRuntimeExitCode": 86,
                "runtimeExitCodeAfterAction": 86,
                "playerAction": {
                    "performed": True,
                    "button": "left",
                    "target": "window-center",
                    "holdSeconds": smoke.ONLINE_DURABLE_INVENTORY_CALLBACK_CRASH_ACTION_HOLD_SECONDS,
                },
            }
        )
    elif vanilla_playerdata_backup_crash:
        forbidden = {
            smoke.WORLD_COMMIT_DURABLE_ACCEPTED,
            smoke.WORLD_DURABLE_RECEIPT,
            smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED,
            smoke.PLAYER_ACTION_RECEIPTS_ACCEPTED,
            smoke.PROFILE_COMPLETE,
            smoke.RUST_PLAYER_COMPLETE,
            smoke.RUST_PLAYER_RETIRED,
            "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ",
            "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ",
            "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ",
            "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
        }
        runtime_output = "\n".join(
            line for line in runtime_output.splitlines()
            if not any(line.startswith(marker) for marker in forbidden)
        )
        runtime_output += (
            f"\nRS_FABRIC_M3_VANILLA_PLAYERDATA_BACKUP_CRASH_HALT exit=87 uuid={PLAYER_UUID} "
            f"incoming_temp={PLAYER_UUID}-123456789.dat "
            "dat_exists=false dat_old_exists=true incoming_callback_temp=true "
            "incomplete_temp_injected=true unverified_sidecar_injected=true wal_pending=true\n"
        )
        client_report.update(
            {
                "serverAddress": f"127.0.0.1:{port}",
                "clientConnectionObserved": True,
                "connectionLogMarker": f"Connecting to 127.0.0.1, {port}",
                "visualWorldLoadReview": "REQUIRED",
                "licensedProfileUsernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
                "licensedProfileUuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
                "screenshot": "/persistent/real-client.xwd",
                "screenshotSha256": "e" * 64,
                "clientLogSha256": "f" * 64,
                "expectedRuntimeExitCode": 87,
                "runtimeExitCodeAfterAction": 87,
                "playerAction": {
                    "performed": True,
                    "button": "left",
                    "target": "window-center",
                    "holdSeconds": smoke.ONLINE_DURABLE_INVENTORY_CALLBACK_CRASH_ACTION_HOLD_SECONDS,
                },
            }
        )
    else:
        runtime_output += "\n" + smoke.RUST_PLAYER_RETIRED + (
            f"generation=1 uuid={PLAYER_UUID} username=M3Online rust_packets_to_java=40 "
            "java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true\n"
        )
        runtime_output += smoke.PROFILE_COMPLETE + (
            " rust_grants=12 java_acks=12 failure=None driver=rust-tick-permit-scheduler\n"
        )
        runtime_output += "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false\n"
        client_report.update(
            {
                "serverAddress": f"127.0.0.1:{port}",
                "clientConnectionObserved": True,
                "connectionLogMarker": f"Connecting to 127.0.0.1, {port}",
                "visualWorldLoadReview": "REQUIRED",
                "licensedProfileUsernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
                "licensedProfileUuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
                "screenshot": "/persistent/real-client.xwd",
                "screenshotSha256": "e" * 64,
                "clientLogSha256": "f" * 64,
                "playerAction": {
                    "performed": True,
                    "button": "left",
                    "target": "window-center",
                    "holdSeconds": smoke.ONLINE_DURABLE_INVENTORY_CALLBACK_ACTION_HOLD_SECONDS,
                },
            }
        )
    auth_evidence = {
        "playerIdentity": {
            "generation": 1,
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "usernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        }
    }
    return runtime_output, "", client_report, auth_evidence


def offline_durable_inventory_callback_action_evidence(
    *,
    playerdata_force_crash=False,
    playerdata_file_force_failure=False,
    region_force_failure_boundary=None,
    participant_force_failure_boundary=None,
):
    if sum((
        playerdata_force_crash,
        playerdata_file_force_failure,
        region_force_failure_boundary is not None,
        participant_force_failure_boundary is not None,
    )) > 1:
        raise ValueError("offline callback fixtures select exactly one durability failure boundary")
    if region_force_failure_boundary not in (None, "region-file", "region-directory"):
        raise ValueError("region callback fixture requires an exact region-file or region-directory boundary")
    if participant_force_failure_boundary not in (
        None,
        "participant-file",
        "participant-directory",
        "participant-published-directory",
    ):
        raise ValueError("participant callback fixture requires one exact participant force boundary")
    durable_force_failure = (
        region_force_failure_boundary is not None or participant_force_failure_boundary is not None
    )
    playerdata_force_crash = playerdata_force_crash or durable_force_failure
    runtime_output, _, _, _ = durable_inventory_callback_action_evidence(
        playerdata_force_crash=playerdata_force_crash or playerdata_file_force_failure
    )
    runtime_output = "\n".join(
        "[04:00:00] [Server thread/INFO]: [STDOUT]: " + line
        if line.startswith(smoke.PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        else line
        for line in runtime_output.splitlines()
    )
    baseline_rows = [
        line for line in runtime_output.splitlines()
        if line.startswith(smoke.PLAYER_ACTION_BASELINE_PREPARED)
    ]
    if len(baseline_rows) != 1:
        raise AssertionError("offline callback fixture requires one exact-player Glass baseline")
    baseline_update = (
        f"{smoke.PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT}"
        f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} block=minecraft:glass state_id=519 "
        f"after_region_readback=true exact_player=true player_uuid={PLAYER_UUID}"
    )
    runtime_output = runtime_output.replace(
        baseline_rows[0], baseline_update + "\n" + baseline_rows[0], 1
    )
    runtime_output = runtime_output.replace("M3Online", "M3Installed")
    if durable_force_failure:
        runtime_output = runtime_output.replace(
            "profile=online-authenticated-playerdata-force-before-region-force-crash",
            "profile=offline-durable-fabric-inventory-callback-with-rust-receipt",
        ).replace(
            "profile=OfflineDurableInventoryCallbackAfterPlayerDataForceCrash mode=OFFLINE",
            "profile=OfflineDurableInventoryCallback mode=OFFLINE",
        )
        runtime_output = "\n".join(
            line for line in runtime_output.splitlines()
            if not line.startswith("RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED ")
        )
        snapshot_rows = [
            line for line in runtime_output.splitlines()
            if line.startswith(smoke.PLAYER_ACTION_WORLD_SNAPSHOT)
        ]
        intent_rows = [
            line for line in runtime_output.splitlines()
            if line.startswith(smoke.PLAYER_ACTION_DURABLE_INTENT)
        ]
        ready_rows = [
            line for line in runtime_output.splitlines()
            if line.startswith(smoke.TRANSPORT_READY + " ")
        ]
        snapshot = re.search(r"sequence=(\d+) generation=(\d+)", snapshot_rows[0]) if len(snapshot_rows) == 1 else None
        intent = re.search(
            r"sequence=(\d+) revision=(\d+).*?dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+).*?digest=([0-9a-f]{64})",
            intent_rows[0],
        ) if len(intent_rows) == 1 else None
        ticks = re.search(r"rust_grants=(\d+) java_acks=(\d+)", ready_rows[0]) if len(ready_rows) == 1 else None
        if snapshot is None or intent is None or ticks is None or snapshot.group(1) != intent.group(1):
            raise AssertionError("offline region failure fixture lacks exact WAL, chunk, and tick identities")
        sequence, generation = snapshot.group(1), snapshot.group(2)
        revision = intent.group(2)
        block_x, chunk_z = int(intent.group(3)), int(intent.group(5)) >> 4
        chunk_x = block_x >> 4
        region_x, region_z = chunk_x >> 5, chunk_z >> 5
        if region_force_failure_boundary is not None:
            boundary = region_force_failure_boundary.removeprefix("region-")
            cause_point = f"region-{boundary}"
            runtime_output += (
                f"\nRS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED revision={revision} chunk_x={chunk_x} "
                f"chunk_z={chunk_z} region_file=r.{region_x}.{region_z}.mca "
                f"force_and_readback_worker=true server_thread_wait=false digest={intent.group(6)}"
                f"\nRS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=region boundary={boundary}"
                f"\nRS_FABRIC_M3_DURABILITY_FORCE_FAILED artifact=region boundary={boundary} error=java.io.IOException"
                f"\nRS_FABRIC_M3_REGION_WRITE_FAILURE_LATCHED revision={revision} chunk_x={chunk_x} "
                f"chunk_z={chunk_z} error=java.lang.IllegalStateException"
                f"\nRS_FABRIC_M3_REGION_DURABILITY_FAILED chunk_x={chunk_x} chunk_z={chunk_z} "
                "error=java.lang.IllegalStateException message=M3 asynchronous region force/readback failed "
                f"cause=java.io.IOException:injected M3 durability force failure at {cause_point} "
                "durable_receipt=false restart_reconciliation_required=true"
                f"\nRS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation={generation} "
                "start_packets=1 stop_packets=1 world_change=true action_transaction_committed=true"
                "\nRS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false"
                f"\nRS_FABRIC_M3_REGION_FORCE_FAILURE_EXPECTED generation={generation} "
                f"world_snapshot_sequence={sequence} accepted_action_receipts=1 "
                f"rust_grants={ticks.group(1)} java_acks={ticks.group(2)} "
                "durable_receipt=false packet_gate_released=false\n"
            )
        else:
            boundary = participant_force_failure_boundary.removeprefix("participant-")
            injected_boundary = (
                "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=participant "
                "boundary=published-directory stage=canonical-directory-after-atomic-replace candidate_published=true"
                if boundary == "published-directory"
                else f"RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=participant boundary={boundary}"
            )
            failed_boundary = "directory" if boundary == "published-directory" else boundary
            publication_failure = (
                "\nRS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED "
                "stage=canonical-directory-force candidate_published=true "
                "canonical_directory_force=false canonical_path_readback_pending=true"
                if boundary == "published-directory"
                else ""
            )
            runtime_output += (
                f"\nRS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED revision={revision} "
                f"chunk_x={chunk_x} chunk_z={chunk_z} region_file=r.{region_x}.{region_z}.mca "
                f"force_and_readback_worker=true server_thread_wait=false digest={intent.group(6)}"
                f"\nRS_FABRIC_M3_REGION_WRITE_FORCED revision={revision} chunk_x={chunk_x} chunk_z={chunk_z} "
                "file_force=true directory_force=true exact_chunk_readback=true "
                f"force_and_readback_worker=true server_thread_wait=false digest={intent.group(6)}"
                f"\nRS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x={chunk_x} chunk_z={chunk_z} "
                "storage_worker_batch_future_completed=true region_file_force=true region_directory_force=true "
                "region_readback=true region_durability_worker=true final_storage_worker_batch_future_completed=true "
                "server_thread_wait=false"
                f"\nRS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED revision={revision} "
                f"chunk_x={chunk_x} chunk_z={chunk_z} region_worker_complete=true "
                "region_file_force=true region_directory_force=true candidate_serialized=true "
                "candidate_wal_cleared=true canonical_wal_preserved=true "
                f"participant_file_force_pending=true digest={intent.group(6)}"
                f"\nRS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED sequence={sequence} revision={revision} "
                "participant_file=rsfabric_m3_world_commit.dat candidate_bytes=420 "
                "candidate_write_force_readback_worker=true atomic_publish_after_candidate_force=true "
                "canonical_wal_preserved=true server_thread_wait=false receipt_deferred=true"
                f"\n{injected_boundary}"
                f"\nRS_FABRIC_M3_DURABILITY_FORCE_FAILED artifact=participant boundary={failed_boundary} error=java.io.IOException"
                f"{publication_failure}"
                f"\nRS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED revision={revision} "
                "tick_fence_held=true receipt_retry_blocked=true restart_reconciliation_required=true"
                f"\nRS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED revision={revision} "
                "error=java.lang.IllegalStateException message=M3 participant force/readback worker failed "
                "durable_receipt=false restart_reconciliation_required=true"
                f"\nRS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation={generation} "
                "start_packets=1 stop_packets=1 world_change=true action_transaction_committed=true"
                "\nRS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false"
                f"\nRS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED generation={generation} "
                f"world_snapshot_sequence={sequence} accepted_action_receipts=1 "
                f"rust_grants={ticks.group(1)} java_acks={ticks.group(2)} "
                "durable_receipt=false packet_gate_released=false\n"
            )
    elif playerdata_force_crash:
        runtime_output = runtime_output.replace(
            "profile=online-authenticated-playerdata-force-before-region-force-crash",
            "profile=offline-playerdata-force-before-region-force-crash",
        ).replace(
            "profile=OnlineDurableInventoryCallbackAfterPlayerDataForceCrash mode=ONLINE",
            "profile=OfflineDurableInventoryCallbackAfterPlayerDataForceCrash mode=OFFLINE",
        )
    elif playerdata_file_force_failure:
        runtime_output = runtime_output.replace(
            "profile=online-authenticated-playerdata-force-before-region-force-crash",
            "profile=offline-playerdata-file-force-failure",
        ).replace(
            "profile=OfflineDurableInventoryCallbackAfterPlayerDataForceCrash mode=OFFLINE",
            "profile=OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure mode=OFFLINE",
        )
        playerdata_readback_markers = (
            "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
            "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ",
            "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED ",
        )
        runtime_output = "\n".join(
            line for line in runtime_output.splitlines()
            if not any(line.startswith(marker) for marker in playerdata_readback_markers)
        )
        runtime_output += (
            "\nRS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=playerdata-file"
            f"\nRS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED uuid={PLAYER_UUID} "
            "error=java.io.IOException\n"
        )
        snapshot_rows = [
            line for line in runtime_output.splitlines()
            if line.startswith(smoke.PLAYER_ACTION_WORLD_SNAPSHOT)
        ]
        snapshot = re.search(
            r"sequence=(\d+) generation=(\d+)", snapshot_rows[0]
        ) if len(snapshot_rows) == 1 else None
        ready_rows = [
            line for line in runtime_output.splitlines()
            if line.startswith(smoke.TRANSPORT_READY + " ")
        ]
        ticks = re.search(
            r"rust_grants=(\d+) java_acks=(\d+)", ready_rows[0]
        ) if len(ready_rows) == 1 else None
        if snapshot is None or ticks is None:
            raise AssertionError("offline playerdata failure fixture lacks its action and tick identities")
        runtime_output += (
            "\nRS_FABRIC_M3_PLAYERDATA_FILE_FORCE_FAILURE_EXPECTED "
            f"generation={snapshot.group(2)} world_snapshot_sequence={snapshot.group(1)} "
            f"accepted_action_receipts=1 rust_grants={ticks.group(1)} java_acks={ticks.group(2)} "
            "durable_receipt=false packet_gate_released=false"
            f"\nRS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_FAILED_CLOSED sequence={snapshot.group(1)} "
            "operation_sequence=1 error=java.io.IOException "
            "message=injected_M3_durability_force_failure_at_playerdata-file "
            "durable_receipt=false packet_gate_released=false server_stop_requested=true"
            f"\nRS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation={snapshot.group(2)} "
            "start_packets=1 stop_packets=1 world_change=true action_transaction_committed=true"
            "\nRS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false\n"
        )
    else:
        runtime_output = runtime_output.replace(
            "profile=online-authenticated-durable-fabric-inventory-callback-with-rust-receipt",
            "profile=offline-durable-fabric-inventory-callback-with-rust-receipt",
        )
    offline_profile = (
        "OfflineDurableInventoryCallback"
        if durable_force_failure
        else "OfflineDurableInventoryCallbackAfterPlayerDataForceCrash"
        if playerdata_force_crash
        else "OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure"
        if playerdata_file_force_failure
        else "OfflineDurableInventoryCallback"
    )
    runtime_output = "\n".join(
        line for line in runtime_output.splitlines()
        if not line.startswith(smoke.ONLINE_AUTH_MODE)
    ) + "\n" + "\n".join(
        (
            f"RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile={offline_profile} "
            "mode=OFFLINE bind=127.0.0.1:25565 proxy_ip_validation=false",
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address=127.0.0.1:25565 protocol=763 "
            "authentication=valence active_java_players=1 authenticated_client_limit=1 "
            "required_sessions=1 inbound_queue_max_frames=128 inbound_queue_max_bytes=8388608 "
            "queue_probe_book_update_packet_id=14 compression=disabled",
        )
    ) + "\n"
    _, client_output = action_evidence(with_inventory_callback=True)
    if playerdata_force_crash or playerdata_file_force_failure:
        action_line = next(
            line for line in client_output.splitlines()
            if line.startswith("M3_PLAYER_BLOCK_BREAK_OK ")
        )
        crash_client_line = (
            f"M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT position=({POSITION[0]}, {POSITION[1]}, {POSITION[2]}) "
            "glass_update=True initial_state_id=519 unpaired_abort_sent=True start_sent=True stop_sent=True "
            "start_ack=True stop_ack=False packets=3"
        )
        client_output = "\n".join(
            crash_client_line if line == action_line else line
            for line in client_output.splitlines()
            if not line.startswith(smoke.INVENTORY_SYNC_RECEIVED)
        ) + "\n"
    return runtime_output, client_output


def offline_playerdata_force_crash_recovery_evidence(action):
    intent = action["durableIntent"]
    world_id = action["worldId"]
    world_name = action["worldName"]
    player_uuid = action["playerUuid"]
    position = action["position"]
    position_text = ",".join(map(str, position))
    state_id = intent["beforeStateId"]
    runtime_output = "\n".join(
        (
            f"{smoke.WORLD_READY} world_id={world_id} level={world_name} "
            "marker_prepared=false marker_registered=false owner=java",
            "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
            "authority=one-leased-world owner=java transport=Rust "
            "profile=offline-playerdata-force-durable-recovery",
            f"{smoke.ONLINE_AUTH_MODE}profile=VerifySavedGlassDurableRecovery "
            f"{{ position: ({position[0]}, {position[1]}, {position[2]}) }} "
            "mode=OFFLINE bind=127.0.0.1:54621 proxy_ip_validation=false",
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address=127.0.0.1:54621 protocol=763 "
            "authentication=valence active_java_players=1 authenticated_client_limit=1 "
            "required_sessions=1 inbound_queue_max_frames=4096 inbound_queue_max_bytes=8388608 "
            "queue_probe_book_update_packet_id=14 compression=disabled",
            f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}"
            "java_policy_enabled=false recovery_only=true",
            "RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE "
            f"uuid={player_uuid} source=canonical file={player_uuid}.dat",
            "RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED "
            f"world_id={world_id} sequence={intent['sequence']} revision={intent['revision']} "
            f"operation_sequence={intent['operationSequence']} player_uuid={player_uuid} "
            "outcome=discarded inventory_state=empty file_force=true directory_force=true exact_readback=true",
            "RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY phase=verify-empty "
            f"uuid={player_uuid} packet_id=18 window_id=0 slot_count=46 "
            "all_slots_empty=true exact_player=true",
            f"{smoke.WORLD_COMMIT_INTENT_RECOVERED}outcome=discarded "
            f"revision={intent['revision']} live_matches=initial-before world_id={world_id} "
            f"sequence={intent['sequence']} dimension={intent['dimension']} position={position_text} "
            f"before={intent['beforeBlock']} before_state_id={intent['beforeStateId']} "
            f"after={intent['afterBlock']} after_state_id={intent['afterStateId']} digest={intent['digest']}",
            f"{smoke.WORLD_COMMIT_RECOVERY_RESOLVED}outcome=discarded revision={intent['revision']} "
            "block=minecraft:glass region_file_force=true region_directory_force=true "
            "participant_readback=true participant_file_force=true participant_directory_force=true "
            f"region_file_absent=false digest={intent['digest']} world_id={world_id} "
            f"sequence={intent['sequence']} dimension={intent['dimension']} position={position_text} "
            f"before={intent['beforeBlock']} before_state_id={intent['beforeStateId']} "
            f"after={intent['afterBlock']} after_state_id={intent['afterStateId']}",
            f"{smoke.SESSION_COMPLETE} generation={action['sessionGenerations'][0]} "
            f"uuid={player_uuid} username=M3Installed rust_packets_to_java=20 "
            "java_packets_to_rust=12 java_outbound_bytes=1024 rust_disconnect=true java_close=true",
            f"{smoke.PLAYER_ACTION_PERSISTENCE_RELOADED}"
            f"position=class_2338{{x={position[0]}, y={position[1]}, z={position[2]}}} "
            f"block=minecraft:glass state_id={state_id} loaded=true write=false view_match=true "
            f"exact_player=true player_uuid={player_uuid}",
        )
    )
    client_output = (
        "INVENTORY_SYNC_RECEIVED packet_id=18 window_id=0 revision=3 slot_count=46 "
        "all_slots_empty=true observations=1\n"
    )
    chunk_x, chunk_z = position[0] // 16, position[2] // 16
    client_report = {
        "status": {"version": {"protocol": 763}},
        "login": {
            "inventoryUpdates": [
                {
                    "packetId": 18,
                    "windowId": 0,
                    "revision": 3,
                    "slotCount": 46,
                    "screenSlot": None,
                    "itemId": None,
                    "itemCount": 0,
                    "allEmpty": True,
                },
            ],
            "uniqueChunkCoordinates": [[chunk_x, chunk_z]],
            "chunkBlockStates": [
                {
                    "position": position,
                    "chunk": [chunk_x, chunk_z],
                    "stateId": state_id,
                    "packetBodySha256": "a" * 64,
                },
            ],
        },
    }
    return runtime_output, client_output, client_report


def offline_region_force_failure_recovery_evidence(action):
    intent = action["durableIntent"]
    callback = action["inventoryCallback"]
    world_id = action["worldId"]
    world_name = action["worldName"]
    player_uuid = action["playerUuid"]
    position = action["position"]
    position_text = ",".join(map(str, position))
    chunk_x, chunk_z = position[0] >> 4, position[2] >> 4
    packet_id = callback["expectedInventoryPacketId"]
    item_id = callback["expectedInventoryItemId"]
    runtime_output = "\n".join(
        (
            f"{smoke.WORLD_READY} world_id={world_id} level={world_name} "
            "marker_prepared=false marker_registered=false owner=java",
            "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
            "authority=one-leased-world owner=java transport=Rust "
            "profile=offline-durable-callback-recovery",
            f"{smoke.ONLINE_AUTH_MODE}profile=VerifySavedAirAndInventoryDurableRecovery "
            f"{{ position: ({position[0]}, {position[1]}, {position[2]}) }} "
            "mode=OFFLINE bind=127.0.0.1:54621 proxy_ip_validation=false",
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address=127.0.0.1:54621 protocol=763 "
            "authentication=valence active_java_players=1 authenticated_client_limit=1 "
            "required_sessions=1 inbound_queue_max_frames=4096 inbound_queue_max_bytes=8388608 "
            "queue_probe_book_update_packet_id=14 compression=disabled",
            f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}"
            "java_policy_enabled=false recovery_only=true",
            "RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED enabled=true "
            "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            f"domain=player_inventory slot=0 item_id={item_id} inventory_packet_id={packet_id} "
            "off_thread_fault=false",
            "RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE "
            f"uuid={player_uuid} source=canonical file={player_uuid}.dat",
            "RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED "
            f"world_id={world_id} sequence={intent['sequence']} revision={intent['revision']} "
            f"operation_sequence={intent['operationSequence']} player_uuid={player_uuid} "
            "outcome=promoted inventory_state=minecraft:diamondx1 "
            "file_force=true directory_force=true exact_readback=true",
            "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
            f"uuid={player_uuid} packet_id={packet_id} inventory_slot=0 screen_slot=36 "
            f"item=minecraft:diamond item_id={item_id} count=1 empty_other_slots=true exact_player=true",
            f"{smoke.WORLD_COMMIT_INTENT_RECOVERED}outcome=promoted "
            f"revision={intent['revision']} live_matches=pending",
            f"{smoke.WORLD_COMMIT_RECOVERY_RESOLVED}outcome=promoted revision={intent['revision']} "
            f"block={intent['afterBlock']} region_file_force=true region_directory_force=true "
            "participant_readback=true participant_file_force=true participant_directory_force=true "
            f"region_file_absent=false digest={intent['digest']} world_id={world_id} "
            f"sequence={intent['sequence']} dimension={intent['dimension']} position={position_text} "
            f"before={intent['beforeBlock']} before_state_id={intent['beforeStateId']} "
            f"after={intent['afterBlock']} after_state_id={intent['afterStateId']}",
            f"{smoke.SESSION_COMPLETE} generation={action['sessionGenerations'][0]} "
            f"uuid={player_uuid} username=M3Installed rust_packets_to_java=20 "
            "java_packets_to_rust=12 java_outbound_bytes=1024 rust_disconnect=true java_close=true",
            f"{smoke.PLAYER_ACTION_PERSISTENCE_RELOADED}"
            f"position=class_2338{{x={position[0]}, y={position[1]}, z={position[2]}}} "
            "block=minecraft:air state_id=0 loaded=true write=false view_match=false "
            f"exact_player=true player_uuid={player_uuid}",
        )
    )
    client_output = (
        f"INVENTORY_SYNC_RECEIVED packet_id={packet_id} window_id=0 revision=2 slot_count=46 "
        f"slot=36 item_id={item_id} count=1 observations=2\n"
    )
    client_report = {
        "status": {"version": {"protocol": 763}},
        "login": {
            "inventoryUpdates": [
                {
                    "packetId": packet_id,
                    "windowId": 0,
                    "revision": 1,
                    "slotCount": 46,
                    "screenSlot": 36,
                    "itemId": item_id,
                    "itemCount": 1,
                },
                {
                    "packetId": packet_id,
                    "windowId": 0,
                    "revision": 2,
                    "slotCount": 46,
                    "screenSlot": 36,
                    "itemId": item_id,
                    "itemCount": 1,
                },
            ],
            "uniqueChunkCoordinates": [[chunk_x, chunk_z]],
            "chunkBlockStates": [
                {
                    "position": position,
                    "chunk": [chunk_x, chunk_z],
                    "stateId": 0,
                    "packetBodySha256": "b" * 64,
                },
            ],
        },
    }
    final_durability = action.get("participantFinalDurability")
    if isinstance(final_durability, dict) and final_durability.get("candidatePublished") is True:
        removed = (
            "RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE ",
            "RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED ",
            smoke.WORLD_COMMIT_INTENT_RECOVERED,
            smoke.WORLD_COMMIT_RECOVERY_RESOLVED,
        )
        runtime_lines = [
            line for line in runtime_output.splitlines()
            if not any(line.startswith(marker) for marker in removed)
        ]
        baseline = (
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED "
            f"world_id={world_id} sequence={intent['sequence']} revision={intent['revision']} "
            f"dimension={intent['dimension']} position={position_text} after=minecraft:air "
            f"after_state_id=0 checkpoint_present=true digest={intent['digest']}"
        )
        inventory_index = next(
            index for index, line in enumerate(runtime_lines)
            if line.startswith("RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload ")
        )
        runtime_lines.insert(inventory_index, baseline)
        runtime_output = "\n".join(runtime_lines)
    return runtime_output, client_output, client_report


def offline_playerdata_receipt_rejection_evidence():
    runtime_output, client_output = offline_durable_inventory_callback_action_evidence(
        playerdata_force_crash=True
    )
    runtime_output = runtime_output.replace(
        "profile=offline-playerdata-force-before-region-force-crash",
        "profile=offline-playerdata-readback-receipt-rejection",
    ).replace(
        "profile=OfflineDurableInventoryCallbackAfterPlayerDataForceCrash mode=OFFLINE",
        "profile=OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection mode=OFFLINE",
    )
    removed_markers = (
        "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ",
        "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ",
        "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED ",
    )
    runtime_output = "\n".join(
        line for line in runtime_output.splitlines()
        if not any(line.startswith(marker) for marker in removed_markers)
    )
    snapshot_rows = [
        line for line in runtime_output.splitlines()
        if line.startswith(smoke.PLAYER_ACTION_WORLD_SNAPSHOT)
    ]
    snapshot = re.search(r"sequence=(\d+) generation=(\d+)", snapshot_rows[0]) if len(snapshot_rows) == 1 else None
    ready_rows = [
        line for line in runtime_output.splitlines()
        if line.startswith(smoke.TRANSPORT_READY + " ")
    ]
    ticks = re.search(r"rust_grants=(\d+) java_acks=(\d+)", ready_rows[0]) if len(ready_rows) == 1 else None
    if snapshot is None or ticks is None:
        raise AssertionError("receipt-rejection fixture lacks action or tick identities")
    runtime_output += (
        "\nRS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION_INJECTED "
        f"sequence={snapshot.group(1)} expected_operation_sequence=1 "
        "received_operation_sequence=2 mutation=operation-sequence"
        "\nRS_FABRIC_M3_TEST_PLAYERDATA_READBACK_RECEIPT_REJECTION observed=true "
        "error=M3 playerdata readback receipt rejected: InvalidPlayerDataReadbackReceipt"
        f"\nRS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED uuid={PLAYER_UUID} "
        "error=java.lang.IllegalStateException"
        f"\nRS_FABRIC_M3_PLAYERDATA_RECEIPT_REJECTION_EXPECTED generation={snapshot.group(2)} "
        f"world_snapshot_sequence={snapshot.group(1)} accepted_action_receipts=1 "
        f"rust_grants={ticks.group(1)} java_acks={ticks.group(2)} "
        "durable_receipt=false packet_gate_released=false"
        f"\nRS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_FAILED_CLOSED sequence={snapshot.group(1)} "
        "operation_sequence=1 error=java.lang.IllegalStateException "
        "message=Rust_rejected_the_exact_forced_M3_playerdata_readback_receipt "
        "durable_receipt=false packet_gate_released=false server_stop_requested=true"
        f"\nRS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation={snapshot.group(2)} "
        "start_packets=1 stop_packets=1 world_change=true action_transaction_committed=true"
        "\nRS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false\n"
    )
    return runtime_output, client_output


def offline_playerdata_close_deferral_evidence() -> tuple[str, str]:
    runtime_output, client_output = offline_durable_inventory_callback_action_evidence()
    initial_disconnect_line = (
        f"M3_PLAYER_BLOCK_BREAK_CLIENT_DISCONNECT_AFTER_STOP position={POSITION} "
        "initial_state_id=519 unpaired_abort_sent=True start_sent=True stop_sent=True "
        "start_ack=True stop_ack=False wait_after_stop_ms=250 packets=3"
    )
    client_lines = [
        line for line in client_output.splitlines()
        if not line.startswith("M3_PLAYER_BLOCK_BREAK_OK ")
        and not line.startswith(smoke.INVENTORY_SYNC_RECEIVED)
    ]
    client_lines.insert(0, initial_disconnect_line)
    runtime_lines = [
        line for line in runtime_output.splitlines()
        if not line.startswith(smoke.SESSION_COMPLETE)
        and not line.startswith(smoke.RUST_PLAYER_RETIRED)
        and not line.startswith("RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED ")
    ]
    accepted_index = next(
        index for index, line in enumerate(runtime_lines)
        if line.startswith("RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED ")
    )
    runtime_lines[accepted_index:accepted_index] = [
        "RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_QUEUED sequence=374 operation_sequence=1 "
        "server_thread_wait=false bounded_executor=true world_save_deferred=true",
        "RS_FABRIC_M3_WORLD_SAVE_DEFERRED_FOR_PLAYERDATA sequence=374 operation_sequence=1 "
        "reason=playerdata-force-readback-pending",
        "RS_FABRIC_M3_TICK_DEFERRED reason=durable-commit-io-pending "
        "region_write_pending=false playerdata_readback_pending=true participant_readback_pending=false revision=1",
        "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_STARTED boundary=playerdata-file delay_ms=5000 "
        "thread=rsfabric-m3-playerdata-readback",
        "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation=1 dropped_java_frames=0 dropped_java_bytes=0 "
        "dropped_rust_frames=0 dropped_rust_bytes=0",
        "RS_FABRIC_M3_PLAYER_CLOSE_DEFERRED_FOR_DURABLE_COMMIT sequence=374 operation_sequence=1 generation=1",
        "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED boundary=playerdata-file elapsed_ms=5001 "
        "thread=rsfabric-m3-playerdata-readback",
    ]
    runtime_lines.extend(
        (
            "RS_FABRIC_M3_PLAYER_CLOSE_COMPLETED_AFTER_DURABLE_COMMIT sequence=374 "
            "operation_sequence=1 generation=1 durable_receipt=true",
            f"{smoke.SESSION_COMPLETE} generation=1 uuid={PLAYER_UUID} username=M3Installed "
            "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 "
            "rust_disconnect=true java_close=true",
            f"{smoke.RUST_PLAYER_RETIRED}generation=1 uuid={PLAYER_UUID} username=M3Installed "
            "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 "
            "rust_disconnect=true java_close=true",
        )
    )
    return "\n".join(runtime_lines) + "\n", "\n".join(client_lines) + "\n"




def offline_durable_inventory_callback_recovery_evidence(action):
    intent = action["durableCommit"]["durableIntent"]
    world_id = action["worldId"]
    world_name = action["worldName"]
    player_uuid = action["playerUuid"]
    position = action["position"]
    callback = action["inventoryCallback"]
    username = action.get("username", "M3Installed")
    runtime_output = "\n".join(
        (
            f"{smoke.WORLD_READY} world_id={world_id} level={world_name} "
            "marker_prepared=false marker_registered=false owner=java",
            "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
            "authority=one-leased-world owner=java transport=Rust "
            "profile=offline-durable-callback-recovery",
            f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}"
            "java_policy_enabled=false recovery_only=true",
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED "
            f"world_id={world_id} sequence={intent['sequence']} revision={intent['revision']} "
            f"dimension=minecraft:overworld position={position[0]},{position[1]},{position[2]} "
            "after=minecraft:air after_state_id=0 checkpoint_present=true "
            f"digest={intent['digest']}",
            f"{smoke.SESSION_COMPLETE} generation=1 uuid={player_uuid} username={username} "
            "rust_packets_to_java=20 java_packets_to_rust=12 java_outbound_bytes=1024 "
            "rust_disconnect=true java_close=true",
            f"{smoke.PLAYER_ACTION_PERSISTENCE_RELOADED}"
            f"position=class_2338{{x={position[0]}, y={position[1]}, z={position[2]}}} "
            f"block=minecraft:air state_id=0 loaded=true write=false view_match=false "
            f"exact_player=true player_uuid={player_uuid}",
            "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
            f"uuid={player_uuid} packet_id={callback['clientObservedPacketId']} "
            f"inventory_slot=0 screen_slot=36 item=minecraft:diamond "
            f"item_id={callback['clientObservedItemId']} count=1 "
            "empty_other_slots=true exact_player=true",
            f"{smoke.INVENTORY_CALLBACK_MOD_LOADED}enabled=true "
            "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            "domain=player_inventory slot=0 "
            f"item_id={callback['clientObservedItemId']} "
            f"inventory_packet_id={callback['clientObservedPacketId']} off_thread_fault=false",
            "[14:58:17] [Server thread/INFO]: Saving players",
            "[14:58:17] [Server thread/INFO]: Saving worlds",
            f"[14:58:18] [Server thread/INFO]: Saving chunks for level 'ServerLevel[{world_name}]'/minecraft:overworld",
            f"[14:58:25] [Server thread/INFO]: Saving chunks for level 'ServerLevel[{world_name}]'/minecraft:the_end",
            f"[14:58:25] [Server thread/INFO]: Saving chunks for level 'ServerLevel[{world_name}]'/minecraft:the_nether",
            "[14:58:25] [Server thread/INFO]: ThreadedAnvilChunkStorage: All dimensions are saved",
            f"{smoke.INVENTORY_CALLBACK_SUMMARY}count=0 receipt_pending=false",
        )
    )
    client_output = "\n".join(
        (
            f"BLOCK_UPDATE_RECEIVED position=({position[0]}, {position[1]}, {position[2]}) state_id=0",
            f"INVENTORY_SYNC_RECEIVED packet_id={callback['clientObservedPacketId']} "
            "window_id=0 revision=4 slot_count=46 slot=36 "
            f"item_id={callback['clientObservedItemId']} count=1 observations=1",
        )
    )
    return runtime_output, client_output


def rust_time_world_ownership_evidence(ticks=5, active_player_dimension="minecraft:overworld"):
    dimensions = ("minecraft:overworld", "minecraft:the_end", "minecraft:the_nether")
    domains = (
        "world_border", "weather", "time", "block_ticks", "fluid_ticks", "raids",
        "chunk_management", "block_events", "entities", "block_entities", "entity_management",
    )
    domain_counts = "|".join(
        f"{dimension}/{domain}={min(ticks, 300) if dimension != active_player_dimension and domain in {'entities', 'block_entities'} else ticks}"
        for dimension in dimensions
        for domain in domains
    )
    dimension_counts = "|".join(f"{dimension}={ticks}" for dimension in dimensions)
    return "\n".join(
        (
            f"{smoke.WORLD_READY} world_id={WORLD_ID} level=m3-domain-owner-test "
            "marker_prepared=false marker_registered=false owner=java world_time_owner=rust",
            "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:overworld rust_mask=4 java_mask=2043",
            "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:the_end rust_mask=0 java_mask=2047",
            "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:the_nether rust_mask=0 java_mask=2047",
            "RS_FABRIC_M3_WORLD_OWNER_MAP_ADMITTED sequence=1 dimensions=3 native_time_dimensions=minecraft:overworld",
            f"RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY rust_time_ticks={ticks} "
            f"domain_world_ticks={ticks * 3} domain_server_ticks={ticks} "
            "all_other_domain_masks=java marker_block_writes=0 "
            f"java_time_fallback_ticks=minecraft:the_end={ticks}|minecraft:the_nether={ticks}",
            f"RS_FABRIC_M3_WORLD_OWNER_FINAL dimension=minecraft:overworld rust_mask=4 java_mask=2043",
            f"RS_FABRIC_M3_WORLD_OWNER_FINAL dimension=minecraft:the_end rust_mask=0 java_mask=2047",
            f"RS_FABRIC_M3_WORLD_OWNER_FINAL dimension=minecraft:the_nether rust_mask=0 java_mask=2047",
            f"RS_FABRIC_M3_WORLD_DOMAIN_SUMMARY server_ticks={ticks} "
            f"world_ticks={ticks * 3} dimension_domain_counts={domain_counts}",
            f"RS_FABRIC_M3_WORLD_DISPATCH_SUMMARY server_ticks={ticks} "
            f"world_ticks={ticks * 3} dimension_counts={dimension_counts}",
            "RS_FABRIC_M3_WORLD_OWNER_FINAL_MAP dimensions=3 assignments="
            "minecraft:overworld,4,2043|minecraft:the_end,0,2047|minecraft:the_nether,0,2047",
            "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
            f"rust_grants={ticks} java_acks={ticks} failure=None driver=rust-tick-permit-scheduler",
        )
    )


def interrupted_rust_time_world_ownership_evidence(ticks=373):
    lines = rust_time_world_ownership_evidence(ticks).splitlines()
    lines = [
        line for line in lines
        if not line.startswith("RS_FABRIC_M3_TICK_GATE_COMPLETE ")
    ]
    summary_index = next(
        index for index, line in enumerate(lines)
        if line.startswith("RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY ")
    )
    lines[summary_index:summary_index] = [
        f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=1 uuid={PLAYER_UUID} username=M3Installed",
        "RS_FABRIC_M3_RUST_PLAYER_SESSION_FAILED generation=1 error=java.lang.IllegalStateException "
        "message=Rust rejected a Java player-session outbound frame "
        "mailboxFailure=durable player-action outbound gate rejected: java-world-cell-write-could-not-be-admitted",
        "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=1 "
        "world_change=false action_transaction_committed=false",
    ]
    return "\n".join(lines)


def smoke_test_move_marker_after(output, marker, after_marker):
    lines = output.splitlines()
    source = [index for index, line in enumerate(lines) if marker in line]
    target = [index for index, line in enumerate(lines) if after_marker in line]
    if len(source) != 1 or len(target) != 1:
        raise AssertionError("durable inventory fixture must contain one snapshot and one action commit")
    line = lines.pop(source[0])
    target = [index for index, item in enumerate(lines) if after_marker in item]
    lines.insert(target[0] + 1, line)
    return "\n".join(lines) + "\n"


def java_fallback_break_logs() -> tuple[str, str]:
    """Rows of one passing non-crash java-fallback run, reduced to what its verifiers read."""
    testdata = Path(__file__).resolve().parent / "testdata"
    runtime_output, client_output = (
        (testdata / f"m3-java-fallback-break-{name}.txt").read_text(encoding="utf-8")
        for name in ("runtime", "client")
    )
    return runtime_output, client_output


def edit_row(output: str, marker: str, old: str, new: str) -> str:
    """Change one field of the first row carrying `marker`, leaving every other row alone."""
    rows = output.splitlines()
    index = next(index for index, row in enumerate(rows) if marker in row)
    if old not in rows[index]:
        raise AssertionError(f"{marker} row has no {old}")
    rows[index] = rows[index].replace(old, new, 1)
    return "\n".join(rows) + "\n"


class JavaFallbackBreakEvidenceTests(unittest.TestCase):
    AUTHORIZED = "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED "
    FIRST_ROUTE = "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=player-block-break-callback-interest "

    def identity(self, output: str) -> dict[str, Any]:
        _, client_output = java_fallback_break_logs()
        evidence: dict[str, Any] = smoke.verify_player_action_identity(
            output, client_output, expected_action_count=2, fallback_sequence=True
        )
        return evidence

    def verify(self, output: str, action: dict[str, Any]) -> dict[str, dict[str, object]]:
        _, client_output = java_fallback_break_logs()
        evidence: dict[str, dict[str, object]] = smoke.verify_offline_durable_java_fallback_break(
            output, client_output, action
        )
        return evidence

    def test_both_java_routes_bind_their_receipts_without_a_tracked_cell_handoff(self) -> None:
        output, _ = java_fallback_break_logs()
        action = self.identity(output)
        self.assertEqual(["v4:", "v3:"], [receipt[:3] for receipt in action["worldReceipts"]])
        evidence = self.verify(output, action)["unknownCallbackWorldHandoff"]
        self.assertEqual("player-block-break-callback-interest", evidence["firstActionJavaFallbackReason"])
        self.assertTrue(evidence["javaOwnedSameCellContinuityAdmitted"])

    def test_first_route_and_authorization_identity_mutations_fail_closed(self) -> None:
        output, _ = java_fallback_break_logs()
        action = self.identity(output)
        key = action["actionIdempotencyKeys"][0]
        x, y, z = action["position"]
        position, moved = f"x={x}, y={y}, z={z}", f"x={x + 1}, y={y}, z={z}"
        mutations = {
            "authorization key": edit_row(
                output, self.AUTHORIZED, f"idempotency_key={key}",
                "idempotency_key=00000000-0000-4000-8000-000000000000",
            ),
            "authorization position": edit_row(output, self.AUTHORIZED, position, moved),
            "authorization before state": edit_row(
                output, self.AUTHORIZED, "before_state_id=519", "before_state_id=520"
            ),
            "route position": edit_row(output, self.FIRST_ROUTE, position, moved),
        }
        for name, mutated in mutations.items():
            with self.subTest(name), self.assertRaises(RuntimeError):
                self.verify(mutated, action)

    def test_route_order_and_ownership_mutations_fail_closed(self) -> None:
        output, _ = java_fallback_break_logs()
        action = self.identity(output)
        rows = output.splitlines()
        route = next(row for row in rows if self.FIRST_ROUTE in row)
        first_write, second_write = (row for row in rows if self.AUTHORIZED in row)
        commit = next(row for row in rows if "TRANSACTION_COMMITTED " in row)
        mutations = {
            "missing first route": output.replace(route + "\n", ""),
            "unexpected tracked-cell handoff": output + smoke.WORLD_AUTHORITY_JAVA_FALLBACK
            + "revision=1 reason=tracked-cell-java-write participant_readback=true "
            "rust_map_invalidated=true before_write=true\n",
            "missing first write": output.replace(first_write + "\n", ""),
            "missing second write": output.replace(second_write + "\n", ""),
            "extra write authorization": output + first_write + "\n",
            "write after its commit": output.replace(first_write + "\n", "").replace(
                commit + "\n", commit + "\n" + first_write + "\n", 1
            ),
            "write before its route": output.replace(first_write + "\n", "").replace(
                route + "\n", first_write + "\n" + route + "\n", 1
            ),
            "participant not Java-owned": output.replace("participant_owner=java", "participant_owner=rust"),
        }
        for name, mutated in mutations.items():
            self.assertNotEqual(output, mutated, name)
            with self.subTest(name), self.assertRaises(RuntimeError):
                self.verify(mutated, action)

    def test_receipt_versions_are_those_of_the_two_java_routes(self) -> None:
        output, _ = java_fallback_break_logs()
        action = self.identity(output)
        for version in ("v4:", "v3:"):
            mutated = output.replace(f"action_receipt={version}", "action_receipt=v1:")
            self.assertNotEqual(output, mutated)
            with self.subTest(identity=version), self.assertRaises(RuntimeError):
                self.identity(mutated)
            with self.subTest(durability=version), self.assertRaisesRegex(RuntimeError, "receipt_version"):
                smoke.verify_offline_durable_sequential_break(mutated, dict(action), java_fallback=True)


class InstalledM3PlayerActionEvidenceTests(unittest.TestCase):
    def test_promoted_action_durable_release_matches_the_packet_gate_marker(self):
        marker = (
            f"{smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED}tick_sequence=674 "
            "operation_sequence=2 generation=2 position=5,71,-8 durable_receipt=true"
        )
        self.assertIsNotNone(
            smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASE_PATTERN.fullmatch(marker)
        )
        self.assertIsNone(
            smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASE_PATTERN.fullmatch(
                marker.replace("PACKET_", "", 1)
            )
        )

    def test_player_action_marker_accepts_named_and_intermediary_block_positions(self):
        pattern = re.compile(
            rf"position={smoke.M3_BLOCK_POSITION_MARKER_PATTERN}"
            r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}"
        )
        for position_type in ("BlockPos", "class_2338", "class_2339"):
            with self.subTest(position_type=position_type):
                self.assertIsNotNone(
                    pattern.fullmatch(
                        f"position={position_type}{{x=7, y=73, z=-31}}"
                    )
                )

    def test_stale_air_start_marker_accepts_java_block_position_rendering(self):
        pattern = smoke.m3_stale_target_start_abort_only_pattern(
            uuid_pattern=r"[0-9a-fA-F-]{36}",
            generation=2,
            operation_sequence=2,
        )
        for position_type in ("BlockPos", "class_2338", "class_2339"):
            with self.subTest(position_type=position_type):
                marker = (
                    "RS_FABRIC_M3_PLAYER_ACTION_STALE_TARGET_START_ABORT_ONLY generation=2 "
                    f"uuid={PLAYER_UUID} operation_sequence=2 "
                    f"position={position_type}{{x=-183, y=73, z=-204}} "
                    "observed=minecraft:air state_id=0 commit_allowed=false"
                )
                match = pattern.fullmatch(marker)
                self.assertIsNotNone(match)
                self.assertEqual(PLAYER_UUID, match.group(1))
                self.assertEqual(("-183", "73", "-204"), match.groups()[1:4])

    def test_durable_receipt_idempotency_key_belongs_only_to_the_committed_owner(self):
        self.assertTrue(smoke.m3_receipt_matches_owner_action_only("owner", "OWNER", "promoted"))
        self.assertFalse(smoke.m3_receipt_matches_owner_action_only("promoted", "owner", "PROMOTED"))
        self.assertFalse(smoke.m3_receipt_matches_owner_action_only("owner", "owner", "owner"))

    def test_durable_receipt_action_chain_rejects_an_unparseable_extra_intent(self):
        def intent(generation, operation_sequence, phase, packet_sequence):
            return (
                f"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id={WORLD_ID} epoch={EPOCH} "
                f"operation_sequence={operation_sequence} idempotency_key={ACTION_IDEMPOTENCY_KEY} "
                f"generation={generation} uuid={PLAYER_UUID} phase={phase} "
                f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} packet_sequence={packet_sequence}"
            )

        valid_chain = "\n".join((
            intent(1, 1, "start", 2),
            intent(1, 1, "stop", 3),
            intent(2, 2, "start", 2),
            intent(2, 2, "abort", 3),
        ))
        self.assertEqual(
            [(1, "start", 1, 2), (1, "stop", 1, 3), (2, "start", 2, 2), (2, "abort", 2, 3)],
            smoke._m3_player_action_intent_chain(valid_chain),
        )
        with self.assertRaisesRegex(RuntimeError, "malformed M3 player-action intent marker"):
            smoke._m3_player_action_intent_chain(
                valid_chain + "\nRS_FABRIC_M3_PLAYER_ACTION_INTENT malformed=unexpected"
            )

    def test_stone_placement_intent_parser_matches_runtime_position_field(self):
        intent = (
            f"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id={WORLD_ID} epoch={EPOCH} "
            f"operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 "
            f"uuid={PLAYER_UUID} phase=place position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
            "packet_sequence=4"
        )

        match = smoke._player_action_intent_match(intent, phase="place")

        self.assertIsNotNone(match)
        self.assertEqual(tuple(map(str, POSITION)), match.groups()[6:9])
        self.assertEqual("4", match.group(10))
        self.assertIsNone(
            smoke._player_action_intent_match(
                intent.replace(" position=", " target="),
                phase="place",
            )
        )

    def test_callback_replan_start_wait_matches_named_and_intermediary_block_position_logs(self):
        process = SimpleNamespace(poll=lambda: None)
        identity = (
            f"world_id={WORLD_ID} epoch={EPOCH} operation_sequence=2 "
            f"idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 uuid={PLAYER_UUID} "
            "phase=start packet_sequence=5"
        )
        for position_type in ("BlockPos", "class_2338"):
            with self.subTest(position_type=position_type):
                line = (
                    "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED "
                    f"{identity} position={position_type}{{x=50, y=83, z=73}} "
                    "expected=minecraft:glass vanilla_handler=true"
                )
                with mock.patch.object(smoke, "read_recent", return_value=line):
                    match = smoke.wait_for_second_action_start(process, "runtime.log", 0.1)
                self.assertEqual(("50", "83", "73"), match.groups()[-3:])

    def test_save_timing_probe_is_forwarded_only_as_an_explicit_safe_profile_option(self):
        parent_environment = {
            "RS_FABRIC_M3_TEST_UNRELATED": "1",
            "TMPDIR": "/persistent/task/tmp",
        }

        disabled = smoke.installed_m3_phase_environment(parent_environment)
        self.assertEqual({"TMPDIR": "/persistent/task/tmp"}, disabled)

        enabled = smoke.installed_m3_phase_environment(
            parent_environment, save_timing_probe=True
        )
        self.assertEqual(
            {
                "TMPDIR": "/persistent/task/tmp",
                "RS_FABRIC_M3_SAVE_TIMING_PROBE": "1",
            },
            enabled,
        )

    def test_end_action_prepare_uses_a_seed_independent_air_height_without_mutating_parent(self):
        parent_environment = {
            "JAVA_TOOL_OPTIONS": "-Dexample=retained",
            "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION": "minecraft:the_end",
        }
        original_environment = parent_environment.copy()

        prepared_environment = smoke.installed_player_action_prepare_environment(
            parent_environment,
            dimension="minecraft:the_end",
        )

        self.assertEqual(parent_environment, original_environment)
        self.assertEqual("-Dexample=retained", prepared_environment["JAVA_TOOL_OPTIONS"])
        self.assertEqual(
            "minecraft:the_end",
            prepared_environment["RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION"],
        )
        self.assertEqual(
            "100,200,0",
            prepared_environment[smoke.M3_PLAYER_ACTION_PREPARE_POSITION_ENVIRONMENT],
        )

    def test_other_dimensions_keep_their_existing_view_selection(self):
        environment = {"JAVA_TOOL_OPTIONS": "-Dexample=retained"}

        prepared_environment = smoke.installed_player_action_prepare_environment(
            environment,
            dimension="minecraft:the_nether",
        )

        self.assertEqual(environment, prepared_environment)
        self.assertIsNot(environment, prepared_environment)

    def test_end_action_prepare_rejects_a_conflicting_position(self):
        with self.assertRaisesRegex(RuntimeError, "conflicting fixed player-action prepare position"):
            smoke.installed_player_action_prepare_environment(
                {
                    smoke.M3_PLAYER_ACTION_PREPARE_POSITION_ENVIRONMENT: "10,64,10"
                },
                dimension="minecraft:the_end",
            )

    def test_late_callback_recovery_environment_strips_probe_settings_without_mutating_parent(
        self,
    ):
        parent_environment = {
            "PATH": "/usr/bin",
            "JAVA_HOME": "/opt/jdk",
            "TMPDIR": "/persistent/task/tmp",
            "RS_FABRIC_BIND": "127.0.0.1:25565",
            "RS_FABRIC_OFFLINE_AUTH": "1",
            "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE": "1",
            "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION": "1,70,2",
            "RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS": "5000",
            "RS_FABRIC_PHASE4_MODE": "tick",
            "RS_FABRIC_PHASE4_PROTOCOL_GATE": "/persistent/task/phase4-gate",
            "RS_FABRIC_EMBEDDED_RUNTIME_CONFIG": "/persistent/task/runtime-config",
            "RS_FABRIC_JVM_CALLBACK_JAR": "/persistent/task/callback.jar",
            "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK": "1",
            "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_READY_FILE": "/persistent/task/ready",
            "RS_FABRIC_PLAYER_BREAK_LATE_CALLBACK_WRITE_PROBE": "1",
            "RS_FABRIC_UNKNOWN_CALLBACK_WORLD_WRITE": "1",
            "RS_FABRIC_UNKNOWN_CALLBACK_HANDOFF_FAILURE": "callback-rejected",
        }
        original_environment = parent_environment.copy()

        reload_environment = smoke.installed_m3_player_action_reload_environment(
            parent_environment, bind="127.0.0.1:25566"
        )

        self.assertEqual(parent_environment, original_environment)
        self.assertEqual(
            {
                "PATH": "/usr/bin",
                "JAVA_HOME": "/opt/jdk",
                "TMPDIR": "/persistent/task/tmp",
                "RS_FABRIC_BIND": "127.0.0.1:25566",
                "RS_FABRIC_OFFLINE_AUTH": "1",
            },
            reload_environment,
        )

    def test_java_fallback_probe_environment_is_removed_before_saved_world_reload(self):
        environment = {
            "RS_FABRIC_BIND": "127.0.0.1:25565",
            "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE": "1",
            "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION": "1,70,2",
            "RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE": "1",
            "RS_FABRIC_UNKNOWN_CALLBACK_WORLD_WRITE": "1",
            "RS_FABRIC_UNKNOWN_CALLBACK_HANDOFF_FAILURE": "callback-rejected",
        }

        smoke.clear_m3_java_fallback_probe_environment(environment)

        self.assertEqual({"RS_FABRIC_BIND": "127.0.0.1:25565"}, environment)

    def test_java_fallback_uses_exact_coordinate_air_readback_reload_profile(self):
        self.assertEqual(
            "--m3-player-action-smoke-reload-air-readback",
            smoke.installed_player_reload_runtime_option(java_fallback=True),
        )
        self.assertEqual(
            "--m3-player-action-java-owner-gold-durable-recovery-smoke-reload",
            smoke.installed_player_reload_runtime_option(java_owner_gold_after_write_crash=True),
        )
        self.assertEqual(
            "--m3-player-action-smoke-reload",
            smoke.installed_player_reload_runtime_option(),
        )
        self.assertEqual(
            "--m3-player-action-offline-sequential-air-durable-recovery-smoke-reload",
            smoke.installed_player_reload_runtime_option(sequential_break=True),
        )
        self.assertEqual(
            "--m3-player-action-glass-durable-recovery-smoke-reload",
            smoke.installed_player_reload_runtime_option(durable_receipt_failure=True),
        )
        self.assertEqual(
            "--m3-player-action-smoke-reload-glass",
            smoke.installed_player_reload_runtime_option(duplicate_start_failure=True),
        )
        self.assertEqual(
            "--m3-player-action-smoke-reload-glass-readback",
            smoke.installed_player_reload_runtime_option(concurrent_action_start_timeout=True),
        )
        self.assertEqual(
            "--m3-player-action-smoke-reload-glass-readback",
            smoke.installed_player_reload_runtime_option(late_callback_write_fence=True),
        )

    def test_reload_client_chunk_report_is_hash_bound_when_present(self):
        self.assertEqual({}, smoke.reload_client_report_log_metadata(None))
        with tempfile.TemporaryDirectory(prefix="m3-reload-client-report-missing-") as directory:
            missing_report = Path(directory) / "reload-client-report.json"
            with self.assertRaisesRegex(RuntimeError, "client report is missing"):
                smoke.reload_client_report_log_metadata(missing_report)

        payload = b'{"chunkStates":[{"stateId":0},{"stateId":519}]}\n'
        with tempfile.TemporaryDirectory(prefix="m3-reload-client-report-") as directory:
            report = Path(directory) / "reload-client-report.json"
            report.write_bytes(payload)

            self.assertEqual(
                {
                    "clientChunkReport": {
                        "path": "reload-client-report.json",
                        "bytes": len(payload),
                        "sha256": hashlib.sha256(payload).hexdigest(),
                    }
                },
                smoke.reload_client_report_log_metadata(report),
            )

    def test_java_fallback_recovery_accepts_view_mismatch_only_with_exact_chunk_readback(self):
        x, y, z = POSITION
        digest = "a" * 64
        runtime_output = "\n".join(
            (
                f"{smoke.WORLD_READY} world_id={WORLD_ID} level=action-world",
                f"{smoke.SESSION_COMPLETE} generation=1 uuid={PLAYER_UUID} username=M3Installed "
                "rust_packets_to_java=1 java_packets_to_rust=1 java_outbound_bytes=1 "
                "rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED "
                f"world_id={WORLD_ID} sequence=421 revision=2 dimension=minecraft:overworld "
                f"position={x},{y},{z} after=minecraft:air after_state_id=0 checkpoint_present=false "
                f"baseline_route=java-owner-revision digest={digest}",
                "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=2 "
                "revision_baseline_restored=true rust_cells_restored=false "
                "rust_map_invalidated=true live_receipt_match_required=false",
                f"{smoke.PLAYER_ACTION_PERSISTENCE_RELOADED}"
                f"position=BlockPos{{x={x}, y={y}, z={z}}} block=minecraft:air state_id=0 "
                f"loaded=true write=false view_match=false exact_player=true player_uuid={PLAYER_UUID}",
                "All dimensions are saved",
            )
        )
        action = {
            "worldId": WORLD_ID,
            "worldName": "action-world",
            "playerUuid": PLAYER_UUID,
            "position": list(POSITION),
            "durableCommit": {
                "durableActions": [
                    {"revision": 1, "durableSequence": 420},
                    {"revision": 2, "durableSequence": 421},
                ]
            },
        }

        recovered = smoke.verify_offline_durable_java_fallback_recovery(
            runtime_output,
            action,
            {"position": list(POSITION), "stateId": 0},
        )

        self.assertTrue(recovered["sameWorldAndPlayer"])
        self.assertTrue(recovered["serverReadWithoutWrite"])
        self.assertEqual({"position": list(POSITION), "stateId": 0}, recovered["clientChunkDataReadback"])

    def test_java_fallback_setter_crash_requires_exact_unreceipted_intent_and_saved_gold(self):
        runtime_output, client_output, client_report = java_fallback_after_write_crash_evidence()
        action = smoke.verify_offline_java_fallback_after_write_crash(runtime_output, client_output)
        action["clientReport"] = smoke.verify_offline_java_fallback_after_write_crash_client_report(
            client_report,
            action,
        )
        self.assertEqual(2, action["pendingFallbackIntent"]["operationSequence"])
        self.assertEqual(374, action["firstActionDurableReceipt"]["sequence"])
        self.assertFalse(action["fallbackWrite"]["durableReceipt"])
        self.assertTrue(action["fallbackBaselineForced"]["afterAcknowledgedTick"])
        self.assertTrue(action["clientReport"]["actions"][1]["abruptDisconnect"])

        missing_baseline_output = runtime_output.replace(
            next(
                line
                for line in runtime_output.splitlines()
                if line.startswith("RS_FABRIC_M3_JAVA_FALLBACK_CRASH_BASELINE_FORCED ")
            ),
            "",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "forced Java-owned Gold crash baseline"):
            smoke.verify_offline_java_fallback_after_write_crash(missing_baseline_output, client_output)

        missing_post_ack_task_output = runtime_output.replace(
            "RS_FABRIC_M3_PLAYER_ACTION_POST_ACK_TASK_QUEUED "
            "task=java-fallback-crash-baseline run_after_tick_ack=true\n",
            "",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "post-ACK Java fallback baseline task"):
            smoke.verify_offline_java_fallback_after_write_crash(missing_post_ack_task_output, client_output)

        wrong_post_ack_task_output = runtime_output.replace(
            "task=java-fallback-crash-baseline run_after_tick_ack=true",
            "task=java-fallback-crash-baseline run_after_tick_ack=false",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "forced Java-owned Gold crash baseline does not prove"):
            smoke.verify_offline_java_fallback_after_write_crash(wrong_post_ack_task_output, client_output)

        for label, mutate in (
            (
                "wrong start sequence",
                lambda report: report["login"]["playerActions"][1].__setitem__("startSequence", 4),
            ),
            (
                "missing observed Gold baseline",
                lambda report: report["login"]["playerActions"][1].__setitem__("initialBlockUpdates", []),
            ),
            (
                "wrong acknowledged packet",
                lambda report: report["login"]["playerActions"][1].__setitem__("acknowledgedSequences", [6]),
            ),
        ):
            with self.subTest(report_corruption=label):
                corrupted_report = json.loads(json.dumps(client_report))
                mutate(corrupted_report)
                with self.assertRaisesRegex(RuntimeError, "fallback crash JSON report"):
                    smoke.verify_offline_java_fallback_after_write_crash_client_report(
                        corrupted_report,
                        action,
                    )

        recovery_lines = [
            f"{smoke.WORLD_READY} world_id={WORLD_ID} level=action-world",
            f"{smoke.WORLD_COMMIT_INTENT_RECOVERED}outcome=discarded revision=2 "
            f"live_matches=saved-before world_id={WORLD_ID} sequence=421 "
            f"dimension=minecraft:overworld position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
            "before=minecraft:gold_block before_state_id=2091 after=minecraft:air after_state_id=0 "
            f"digest={'b' * 64}",
            f"{smoke.WORLD_COMMIT_RECOVERY_RESOLVED}outcome=discarded revision=2 block=minecraft:air "
            "region_file_force=true region_directory_force=true participant_readback=true "
            "participant_file_force=true participant_directory_force=true region_file_absent=false "
            f"digest={'b' * 64} world_id={WORLD_ID} sequence=421 dimension=minecraft:overworld "
            f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} before=minecraft:gold_block "
            "before_state_id=2091 after=minecraft:air after_state_id=0",
            "RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED "
            f"world_id={WORLD_ID} sequence=374 revision=1 dimension=minecraft:overworld "
            f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} after=minecraft:air "
            f"after_state_id=0 checkpoint_present=false baseline_route=java-owner-revision digest={'a' * 64}",
            "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=1 "
            "revision_baseline_restored=true rust_cells_restored=false "
            "rust_map_invalidated=true live_receipt_match_required=false",
            f"{smoke.PLAYER_ACTION_PERSISTENCE_RELOADED}"
            f"position=BlockPos{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
            "block=minecraft:gold_block state_id=2091 loaded=true write=false view_match=false "
            f"exact_player=true player_uuid={PLAYER_UUID}",
            f"RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY phase=verify-empty uuid={PLAYER_UUID} "
            "packet_id=18 window_id=0 slot_count=46 all_slots_empty=true exact_player=true",
            f"{smoke.SESSION_COMPLETE} generation=1 uuid={PLAYER_UUID} username=M3Installed "
            "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 "
            "rust_disconnect=true java_close=true",
            "All dimensions are saved",
        ]
        chunk_state = {"position": list(POSITION), "stateId": 2091}
        recovery = smoke.verify_offline_java_fallback_after_write_crash_recovery(
            "\n".join(recovery_lines), action, chunk_state
        )
        self.assertTrue(recovery["sameWorldAndPlayer"])
        self.assertEqual("minecraft:gold_block", recovery["savedBlock"])
        self.assertFalse(recovery["rustCellsRestored"])

        for label, mutate in (
            (
                "Gold baseline not forced",
                lambda output: output.replace(
                    "owner=java rust_checkpoint_empty=true chunk_save_completed=true "
                    "region_file_force=true region_directory_force=true exact_region_readback=true",
                    "owner=java rust_checkpoint_empty=true chunk_save_completed=true "
                    "region_file_force=false region_directory_force=true exact_region_readback=true",
                    1,
                ),
            ),
            (
                "wrong Gold owner",
                lambda output: output.replace(
                    "owner=java rust_checkpoint_empty=true chunk_save_completed=true",
                    "owner=rust rust_checkpoint_empty=true chunk_save_completed=true",
                    1,
                ),
            ),
        ):
            with self.subTest(runtime_corruption=label):
                corrupted_output = mutate(runtime_output)
                with self.assertRaisesRegex(RuntimeError, "forced Java-owned Gold crash baseline"):
                    smoke.verify_offline_java_fallback_after_write_crash(corrupted_output, client_output)

        with self.assertRaisesRegex(RuntimeError, "same-world crash recovery"):
            smoke.verify_offline_java_fallback_after_write_crash_recovery(
                "\n".join(
                    line for line in recovery_lines
                    if not line.startswith("RS_FABRIC_M3_PLAYER_PERSISTENCE_EMPTY_INVENTORY ")
                ),
                action,
                chunk_state,
            )

        misordered_recovery_lines = list(recovery_lines)
        owner_marker = next(
            line for line in misordered_recovery_lines
            if line.startswith("RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED ")
        )
        baseline_marker = next(
            line for line in misordered_recovery_lines
            if line.startswith("RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED ")
        )
        owner_index = misordered_recovery_lines.index(owner_marker)
        baseline_index = misordered_recovery_lines.index(baseline_marker)
        misordered_recovery_lines[baseline_index], misordered_recovery_lines[owner_index] = (
            misordered_recovery_lines[owner_index],
            misordered_recovery_lines[baseline_index],
        )
        with self.assertRaisesRegex(RuntimeError, "same-world crash recovery"):
            smoke.verify_offline_java_fallback_after_write_crash_recovery(
                "\n".join(misordered_recovery_lines), action, chunk_state
            )

        receipt = next(
            line for line in runtime_output.splitlines()
            if line.startswith(smoke.WORLD_DURABLE_RECEIPT)
        )
        with self.assertRaisesRegex(RuntimeError, "missing, malformed, or premature durable receipt"):
            smoke.verify_offline_java_fallback_after_write_crash(
                runtime_output + "\n" + receipt, client_output
            )
        with self.assertRaisesRegex(RuntimeError, "same-world crash recovery"):
            smoke.verify_offline_java_fallback_after_write_crash_recovery(
                "\n".join(recovery_lines),
                action,
                {"position": list(POSITION), "stateId": 0},
            )

    def test_java_fallback_crash_route_mutations_fail_closed(self) -> None:
        fallback = "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=player-block-break-callback-interest"
        first_auth = "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED generation=1 operation_sequence=1"
        attempt = smoke.UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT
        handoff = (
            f"{smoke.WORLD_AUTHORITY_JAVA_FALLBACK}revision=1 reason=tracked-cell-java-write "
            "participant_readback=true rust_map_invalidated=true before_write="
        )
        mutations = [
            ("drop the first fallback route row", _remove_line(fallback)),
            ("drop the first Glass write authorization", _remove_line(first_auth)),
            ("handoff row with before_write=false before the setter",
             _insert_line_before(attempt, handoff + "false")),
            ("setter write moved before the Java-owned route", _move_line_before(attempt, fallback)),
            ("handoff row after the setter write", _insert_line_after(attempt, handoff + "true")),
            ("extra Glass write authorization", _duplicate_line(first_auth)),
            ("fallback route and authorization moved after the durable receipt",
             _move_lines_after(smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED, fallback, first_auth)),
        ]
        evidence: Callable[[], tuple[str, str, object]] = java_fallback_after_write_crash_evidence
        verify: Callable[[str, str], object] = smoke.verify_offline_java_fallback_after_write_crash
        for name, mutate in mutations:
            with self.subTest(mutation=name):
                runtime_output, client_output, _client_report = evidence()
                lines = runtime_output.splitlines()
                mutate(lines)
                with self.assertRaises(RuntimeError):
                    verify("\n".join(lines), client_output)

    def test_java_fallback_crash_rejects_missing_or_mismatched_authorization_identity(self) -> None:
        first_auth = "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED generation=1 operation_sequence=1"
        second_auth = "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED generation=1 operation_sequence=2"
        x, y, z = POSITION

        def drop_second(lines: list[str]) -> None:
            del lines[_first_index(lines, second_auth)]

        def other_key(lines: list[str]) -> None:
            index = _first_index(lines, first_auth)
            lines[index] = lines[index].replace(
                f"idempotency_key={ACTION_IDEMPOTENCY_KEY}",
                "idempotency_key=00000000-0000-4000-8000-000000000000",
            )

        def other_position(lines: list[str]) -> None:
            index = _first_index(lines, first_auth)
            lines[index] = lines[index].replace(f"x={x}, y={y}, z={z}", f"x={x + 1}, y={y}, z={z}")

        cases = [
            ("missing operation 2 Gold authorization", drop_second, "did not follow one exact forced receipt"),
            ("operation 1 authorization with another action key",
             other_key, "did not bind the unreceipted v3 Gold-to-Air write"),
            ("operation 1 authorization at another position",
             other_position, "did not bind the unreceipted v3 Gold-to-Air write"),
        ]
        evidence: Callable[[], tuple[str, str, object]] = java_fallback_after_write_crash_evidence
        verify: Callable[[str, str], object] = smoke.verify_offline_java_fallback_after_write_crash
        for name, mutate, message in cases:
            with self.subTest(case=name):
                runtime_output, client_output, _client_report = evidence()
                lines = runtime_output.splitlines()
                mutate(lines)
                with self.assertRaisesRegex(RuntimeError, message):
                    verify("\n".join(lines), client_output)

    def test_uncommitted_stone_crash_recovery_waits_for_wal_reconciliation_not_checkpoint_restore(self):
        self.assertEqual(
            (
                smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY,
                smoke.WORLD_COMMIT_RECOVERY_RESOLVED,
            ),
            smoke.STONE_PLACEMENT_CRASH_RECOVERY_READY_MARKERS,
        )

    def test_stone_crash_recovery_accepts_repeated_exact_inventory_syncs(self):
        updates = [
            {
                "packetId": 18,
                "windowId": 0,
                "revision": revision,
                "slotCount": 46,
                "screenSlot": 36,
                "itemId": 1,
                "itemCount": 1,
            }
            for revision in (1, 2)
        ]

        evidence = smoke.verify_exact_stone_inventory_syncs(updates, packet_id=18, item_id=1)

        self.assertEqual(2, evidence["packetCount"])
        self.assertEqual(2, evidence["latestRevision"])
        self.assertTrue(evidence["allObservedSyncsExact"])

        duplicate_revision = [updates[0], {**updates[1], "revision": 1}]
        with self.assertRaisesRegex(RuntimeError, "out-of-order Stone inventory sync"):
            smoke.verify_exact_stone_inventory_syncs(duplicate_revision, packet_id=18, item_id=1)

        mismatched_item = [{**updates[0], "itemId": 2}]
        with self.assertRaisesRegex(RuntimeError, "mismatched.*Stone inventory sync"):
            smoke.verify_exact_stone_inventory_syncs(mismatched_item, packet_id=18, item_id=1)

    def test_stone_crash_recovery_requires_latest_full_inventory_sync_to_remain_stone(self):
        empty = {
            "packetId": 18,
            "windowId": 0,
            "revision": 1,
            "slotCount": 46,
            "screenSlot": None,
            "itemId": None,
            "itemCount": 0,
            "allEmpty": True,
        }
        stone = {
            "packetId": 18,
            "windowId": 0,
            "revision": 2,
            "slotCount": 46,
            "screenSlot": 36,
            "itemId": 1,
            "itemCount": 1,
        }

        evidence = smoke.verify_exact_stone_inventory_syncs(
            [empty, stone, {**stone, "revision": 3}],
            packet_id=18,
            item_id=1,
        )

        self.assertEqual(3, evidence["packetCount"])
        self.assertEqual(2, evidence["stonePacketCount"])
        self.assertEqual(1, evidence["emptyPacketCount"])
        self.assertEqual(3, evidence["latestRevision"])
        self.assertEqual(3, evidence["latestStoneRevision"])
        with self.assertRaisesRegex(RuntimeError, "latest full inventory sync was empty"):
            smoke.verify_exact_stone_inventory_syncs(
                [empty, stone, {**empty, "revision": 3}],
                packet_id=18,
                item_id=1,
            )
        with self.assertRaisesRegex(RuntimeError, "invalid empty"):
            smoke.verify_exact_stone_inventory_syncs(
                [empty, {**empty, "revision": 2, "itemCount": 1}],
                packet_id=18,
                item_id=1,
            )

    def test_stone_crash_recovery_requires_matching_durable_air_to_stone_wal_discard(self):
        world_id = "99fca097-4020-43aa-baf9-16d9c692e9ab"
        target = (73, 96, 7)
        digest = "4eb5da74483430572bd0ab6c6865c6e48d4a9379eff4b6b6ebe8f3591cffdf5e"
        intent = (
            f"{smoke.WORLD_COMMIT_INTENT_RECOVERED}outcome=discarded revision=1 "
            f"live_matches=initial-before world_id={world_id} sequence=342 "
            "dimension=minecraft:overworld position=73,96,7 "
            f"before=minecraft:air before_state_id=0 after=minecraft:stone after_state_id=1 digest={digest}"
        )
        resolution = (
            f"{smoke.WORLD_COMMIT_RECOVERY_RESOLVED}outcome=discarded revision=1 block=minecraft:air "
            "region_file_force=true region_directory_force=true participant_readback=true "
            f"participant_file_force=true participant_directory_force=true region_file_absent=false digest={digest} "
            f"world_id={world_id} sequence=342 dimension=minecraft:overworld position=73,96,7 "
            "before=minecraft:air before_state_id=0 after=minecraft:stone after_state_id=1"
        )
        output = f"{intent}\n{resolution}\n"

        recovered = smoke.verify_uncommitted_stone_placement_wal_recovery(
            output,
            world_id=world_id,
            target=target,
            stone_state_id=1,
        )

        self.assertEqual("discarded", recovered["outcome"])
        self.assertEqual(342, recovered["worldSequence"])
        self.assertEqual(list(target), recovered["position"])
        self.assertTrue(recovered["regionFileForce"])
        self.assertTrue(recovered["participantReadback"])
        self.assertFalse(recovered["checkpointRestored"])

        wrong_sequence = output.replace("sequence=342", "sequence=343", 1)
        with self.assertRaisesRegex(RuntimeError, "exact revision-one Air-to-Stone intent"):
            smoke.verify_uncommitted_stone_placement_wal_recovery(
                wrong_sequence,
                world_id=world_id,
                target=target,
                stone_state_id=1,
            )

        unforced_resolution = output.replace("region_file_force=true", "region_file_force=false", 1)
        with self.assertRaisesRegex(RuntimeError, "exact revision-one Air-to-Stone intent"):
            smoke.verify_uncommitted_stone_placement_wal_recovery(
                unforced_resolution,
                world_id=world_id,
                target=target,
                stone_state_id=1,
            )

        unexpected_checkpoint = output + "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED revision=1\n"
        with self.assertRaisesRegex(RuntimeError, "unexpectedly restored a committed world checkpoint"):
            smoke.verify_uncommitted_stone_placement_wal_recovery(
                unexpected_checkpoint,
                world_id=world_id,
                target=target,
                stone_state_id=1,
            )

    def test_rust_overworld_time_ownership_accepts_the_exact_three_dimension_contract(self):
        evidence = rust_time_world_ownership_evidence(ticks=5)

        result = smoke.verify_m3_world_domain_ownership(evidence, label="fixture")

        self.assertEqual("java-per-domain", result["worldAuthority"])
        self.assertEqual("rust-overworld-java-other-dimensions", result["worldTimeAuthority"])
        self.assertEqual(5, result["ticks"])
        self.assertEqual(15, result["worldTicks"])
        self.assertEqual(
            {
                "minecraft:overworld": [4, 2043],
                "minecraft:the_end": [0, 2047],
                "minecraft:the_nether": [0, 2047],
            },
            result["owners"],
        )

    def test_nether_player_keeps_nether_entities_active_after_other_dimensions_idle(self):
        evidence = rust_time_world_ownership_evidence(
            ticks=550,
            active_player_dimension="minecraft:the_nether",
        )

        result = smoke.verify_m3_world_domain_ownership(
            evidence,
            label="Nether player fixture",
            active_player_dimension="minecraft:the_nether",
        )

        self.assertEqual(550, result["ticks"])
        domain_summary = next(
            line for line in evidence.splitlines()
            if line.startswith("RS_FABRIC_M3_WORLD_DOMAIN_SUMMARY ")
        )
        self.assertIn("minecraft:overworld/entities=300", domain_summary)
        self.assertIn("minecraft:the_end/entities=300", domain_summary)
        self.assertIn("minecraft:the_nether/entities=550", domain_summary)

    def test_dimension_travel_world_activity_bounds_each_vanilla_idle_entity_domain(self):
        evidence = rust_time_world_ownership_evidence(
            ticks=475,
            active_player_dimension="minecraft:the_end",
        )
        evidence = evidence.replace("minecraft:overworld/entities=300", "minecraft:overworld/entities=366")
        evidence = evidence.replace(
            "minecraft:overworld/block_entities=300", "minecraft:overworld/block_entities=366"
        )
        evidence = evidence.replace("minecraft:the_nether/entities=300", "minecraft:the_nether/entities=386")
        evidence = evidence.replace(
            "minecraft:the_nether/block_entities=300", "minecraft:the_nether/block_entities=386"
        )
        activity = {
            "sampledTicks": 475,
            "activityRanges": {
                "minecraft:overworld": [[1, 66]],
                "minecraft:the_end": [[84, 475]],
                "minecraft:the_nether": [[64, 86]],
            },
        }

        result = smoke.verify_m3_world_domain_ownership(
            evidence,
            label="dimension-travel world activity fixture",
            active_player_dimension="minecraft:the_end",
            dimension_travel_activity=activity,
        )

        self.assertEqual(activity, result["dimensionTravelActivity"])

        divergent = evidence.replace("minecraft:the_nether/entities=386", "minecraft:the_nether/entities=385")
        with self.assertRaisesRegex(RuntimeError, "domain counts diverged"):
            smoke.verify_m3_world_domain_ownership(
                divergent,
                label="dimension-travel domain count mismatch",
                active_player_dimension="minecraft:the_end",
                dimension_travel_activity=activity,
            )

        with self.assertRaisesRegex(RuntimeError, "minecraft:the_nether activity intervals are invalid"):
            smoke.verify_m3_world_domain_ownership(
                evidence,
                label="dimension-travel overlapping activity intervals",
                active_player_dimension="minecraft:the_end",
                dimension_travel_activity={
                    **activity,
                    "activityRanges": {
                        **activity["activityRanges"],
                        "minecraft:the_nether": [[64, 86], [86, 100]],
                    },
                },
            )

    def test_interrupted_late_callback_tick_retains_exact_java_world_and_rust_time_owners(self):
        evidence = interrupted_rust_time_world_ownership_evidence()

        result = smoke.verify_m3_world_domain_ownership(
            evidence,
            label="late callback failure fixture",
            interrupted_action_failure=True,
        )

        self.assertEqual("java-per-domain", result["worldAuthority"])
        self.assertEqual("rust-overworld-java-other-dimensions", result["worldTimeAuthority"])
        self.assertEqual(373, result["ticks"])
        self.assertEqual(1119, result["worldTicks"])

        with self.assertRaisesRegex(RuntimeError, "interrupted Rust-owned world time"):
            smoke.verify_m3_world_domain_ownership(
                evidence.replace("native_time_dimensions=minecraft:overworld", "native_time_dimensions=minecraft:the_end"),
                label="wrong interrupted time owner",
                interrupted_action_failure=True,
            )

        with self.assertRaisesRegex(RuntimeError, "interrupted Rust-owned world time"):
            smoke.verify_m3_world_domain_ownership(
                evidence + "\n" + "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session rust_grants=373 java_acks=373 failure=None",
                label="interrupted profile that completed unexpectedly",
                interrupted_action_failure=True,
            )

    def test_rust_overworld_time_ownership_rejects_incomplete_or_divergent_receipts(self):
        evidence = rust_time_world_ownership_evidence(ticks=5)
        lines = evidence.splitlines()
        nether_row = next(
            line for line in lines
            if line.startswith("RS_FABRIC_M3_WORLD_OWNER_FINAL dimension=minecraft:the_nether ")
        )
        without_nether = "\n".join(line for line in lines if line != nether_row) + "\n"
        malformed = (
            (
                "wrong Overworld owner mask",
                evidence.replace(
                    "RS_FABRIC_M3_WORLD_OWNER_FINAL dimension=minecraft:overworld rust_mask=4 java_mask=2043",
                    "RS_FABRIC_M3_WORLD_OWNER_FINAL dimension=minecraft:overworld rust_mask=0 java_mask=2047",
                    1,
                ),
                "diverged",
            ),
            ("missing dimension", without_nether, "diverged"),
            ("duplicate dimension", evidence + nether_row + "\n", "malformed or duplicate"),
            (
                "wrong world-domain count",
                evidence.replace("minecraft:overworld/time=5", "minecraft:overworld/time=4", 1),
                "diverged",
            ),
            (
                "wrong Java fallback count",
                evidence.replace("minecraft:the_end=5|minecraft:the_nether=5", "minecraft:the_end=4|minecraft:the_nether=5", 1),
                "diverged",
            ),
            (
                "wrong dispatch count",
                evidence.replace(
                    "dimension_counts=minecraft:overworld=5",
                    "dimension_counts=minecraft:overworld=4",
                    1,
                ),
                "diverged",
            ),
            (
                "wrong final owner map",
                evidence.replace("minecraft:overworld,4,2043", "minecraft:overworld,4,2047", 1),
                "diverged",
            ),
        )
        for label, output, expected_error in malformed:
            with self.subTest(label=label):
                with self.assertRaisesRegex(RuntimeError, expected_error):
                    smoke.verify_m3_world_domain_ownership(output, label="fixture")

    def test_java_owned_world_time_requires_a_zero_rust_mask_summary(self):
        java_only_rows = (
            "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY ",
            "RS_FABRIC_M3_WORLD_OWNER_FINAL ",
            "RS_FABRIC_M3_WORLD_DOMAIN_SUMMARY ",
            "RS_FABRIC_M3_WORLD_DISPATCH_SUMMARY ",
            "RS_FABRIC_M3_WORLD_OWNER_FINAL_MAP ",
        )
        for world_time_owner_field in (" world_time_owner=java", ""):
            with self.subTest(world_time_owner_field=world_time_owner_field):
                evidence = rust_time_world_ownership_evidence(ticks=5).replace(
                    " world_time_owner=rust", world_time_owner_field, 1
                )
                evidence = "\n".join(
                    line for line in evidence.splitlines()
                    if not line.startswith(java_only_rows)
                ) + "\nRS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY owner_map_ticks=5 " \
                    "rust_owned_domain_mask=0 java_owned_domain_mask=2047\n"

                result = smoke.verify_m3_world_domain_ownership(evidence, label="fixture")

                self.assertEqual("java", result["worldAuthority"])
                self.assertEqual("java", result["worldTimeAuthority"])
                self.assertEqual(5, result["ticks"])

    def test_non_inventory_profile_allows_only_a_registered_but_disabled_inventory_probe(self):
        disabled = (
            f"{smoke.INVENTORY_CALLBACK_MOD_LOADED}enabled=false "
            "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            "domain=player_inventory slot=0 item_id=501 inventory_packet_id=33 off_thread_fault=false"
        )
        smoke._verify_no_inventory_callback_evidence(disabled)
        smoke._verify_no_inventory_callback_evidence(f"[server] {disabled}")
        smoke._verify_no_inventory_callback_evidence("")

        enabled = disabled.replace("enabled=false", "enabled=true")
        with self.assertRaisesRegex(RuntimeError, "enabled or malformed"):
            smoke._verify_no_inventory_callback_evidence(enabled)
        for malformed in (
            disabled.replace("slot=0", "slot=1"),
            disabled.replace("item_id=501", "item_id=0"),
            disabled.replace("inventory_packet_id=33", "inventory_packet_id=256"),
            disabled.replace("off_thread_fault=false", "off_thread_fault=true"),
            disabled + "\n" + disabled,
        ):
            with self.subTest(malformed=malformed):
                with self.assertRaisesRegex(RuntimeError, "enabled or malformed"):
                    smoke._verify_no_inventory_callback_evidence(malformed)
        with self.assertRaisesRegex(RuntimeError, "emitted Fabric inventory callback evidence"):
            smoke._verify_no_inventory_callback_evidence(
                disabled + "\nRS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1"
            )

    def test_online_authenticated_durable_action_rejects_global_flush_scope(self):
        runtime_output, _, client_report, auth_evidence = durable_action_evidence()
        for wrong_scope in (
            runtime_output.replace("whole_world_flush_required=false", "whole_world_flush_required=true", 1),
            runtime_output.replace("global_flush=false", "global_flush=true", 1),
            runtime_output.replace(
                "completion_scope=dimension_storage_io_barrier",
                "completion_scope=exact_marker_chunk_only",
                1,
            ),
        ):
            with self.subTest(scope=wrong_scope.splitlines()[0]):
                with self.assertRaisesRegex(RuntimeError, "malformed WAL, receipt"):
                    smoke.verify_online_authenticated_player_action(
                        wrong_scope, client_report, auth_evidence, durable=True
                    )

    def unknown_callback_handoff_output(self, *, failure=False):
        callback_id = "rsfabric_m3_inventory_probe:unknown_server_tick_world_write"
        failure_stage = "participant-readback-mismatch" if failure else "none"
        lines = [
            f"{smoke.UNKNOWN_WORLD_CALLBACK_MOD_LOADED}enabled=true callback_id={callback_id} "
            f"handoff_failure={failure_stage} deferred_ticks=12",
            f"{smoke.UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED}callback_id={callback_id} "
            f"event=PlayerBlockBreakEvents.AFTER position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
            "before=minecraft:glass after=minecraft:air setter_deferred=true rust_write_permit=none",
            f"{smoke.WORLD_AUTHORITY_CHECKPOINT_ENCODED}revision=1 cells=1 bytes=162",
            f"{smoke.WORLD_DURABLE_RECEIPT_SCOPE}sequence=374 revision=1 "
            "receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier "
            "whole_world_flush_required=false global_flush=false "
            "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
            "participant_and_region_forced=true "
            "playerdata_forced_if_transition=true persisted_state_readback=true",
            f"{smoke.WORLD_DURABLE_RECEIPT}world_id={WORLD_ID} sequence=374 revision=1 "
            f"dimension=minecraft:overworld position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
            "after=minecraft:air after_state_id=0 global_flush=false "
            "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true participant_readback=true "
            "participant_wal_cleared=true participant_file_force=true participant_directory_force=true "
            "region_file_force=true region_directory_force=true receipt_participant_file_force=true "
            "receipt_participant_directory_force=true receipt_region_file_force=true "
            "receipt_region_directory_force=true chunk_clean_at_region_save=true "
            f"digest={'a' * 64} durable=true",
            f"{smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED}tick_sequence=374 operation_sequence=2 "
            f"generation=1 position={POSITION[0]},{POSITION[1]},{POSITION[2]} durable_receipt=true",
            f"{smoke.UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT}callback_id={callback_id} "
            "event=ServerTickEvents.END_SERVER_TICK setter=ServerWorld.setBlockState "
            f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} before=minecraft:air "
            f"after=minecraft:gold_block delay_ticks=12 handoff_failure={failure_stage} rust_write_permit=none",
        ]
        if failure:
            lines.extend(
                (
                    "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_INJECTED "
                    "stage=participant-readback-mismatch field=encoded-committed-receipt",
                    "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_READBACK_MISMATCH_REJECTED "
                    "field=encoded-committed-receipt",
                    f"RS_FABRIC_M3_TRACKED_CELL_JAVA_HANDOFF_FAILED "
                    f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} cause=java.lang.IllegalStateException",
                    f"{smoke.UNKNOWN_WORLD_CALLBACK_WRITE_RESULT}callback_id={callback_id} "
                    "setter_result=false applied=false after=minecraft:air state_id=0 failure_expected=true",
                )
            )
        else:
            lines.extend(
                (
                    f"{smoke.WORLD_AUTHORITY_JAVA_FALLBACK}revision=1 "
                    "reason=tracked-cell-java-write participant_readback=true "
                    "rust_map_invalidated=true before_write=true",
                    f"{smoke.UNKNOWN_WORLD_CALLBACK_WRITE_RESULT}callback_id={callback_id} "
                    "setter_result=true applied=true after=minecraft:gold_block "
                    "state_id=2091 failure_expected=false",
                )
            )
        return "\n".join(lines) + "\n"

    def unknown_callback_action_evidence(self):
        return {
            "worldId": WORLD_ID,
            "position": list(POSITION),
            "afterBlock": "minecraft:air",
            "durableReceipt": True,
            "durableCommit": {
                "durableIntent": {
                    "position": list(POSITION),
                    "afterBlock": "minecraft:air",
                    "sequence": 374,
                    "revision": 1,
                }
            },
        }

    def test_unknown_callback_world_handoff_requires_receipt_and_reports_setter_outcome(self):
        success = smoke.verify_unknown_callback_world_handoff(
            self.unknown_callback_handoff_output(),
            self.unknown_callback_action_evidence(),
        )
        self.assertFalse(success["rustCallbackWritePermit"])
        self.assertTrue(success["durableReceiptAndGateReleasePrecededSetter"])
        self.assertEqual("minecraft:gold_block", success["resultingBlock"])
        self.assertEqual(2091, success["resultingStateId"])

        failure = smoke.verify_unknown_callback_world_handoff(
            self.unknown_callback_handoff_output(failure=True),
            self.unknown_callback_action_evidence(),
            failure_stage="participant-readback-mismatch",
        )
        self.assertEqual("rejected", failure["setterResult"])
        self.assertEqual("minecraft:air", failure["resultingBlock"])
        self.assertEqual(0, failure["resultingStateId"])

    def test_unknown_callback_readback_mismatch_requires_comparison_rejection_marker(self):
        output = self.unknown_callback_handoff_output(failure=True).replace(
            "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_READBACK_MISMATCH_REJECTED "
            "field=encoded-committed-receipt\n",
            "",
        )
        with self.assertRaisesRegex(RuntimeError, "readback mismatch"):
            smoke.verify_unknown_callback_world_handoff(
                output,
                self.unknown_callback_action_evidence(),
                failure_stage="participant-readback-mismatch",
            )

    def test_unknown_callback_world_handoff_rejects_early_setter_and_position_drift(self):
        output = self.unknown_callback_handoff_output()
        lines = output.splitlines()
        attempt = next(line for line in lines if line.startswith(smoke.UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT))
        lines.remove(attempt)
        lines.insert(0, attempt)
        with self.assertRaisesRegex(RuntimeError, "after the exact Rust durable world receipt"):
            smoke.verify_unknown_callback_world_handoff(
                "\n".join(lines), self.unknown_callback_action_evidence()
            )

        with self.assertRaisesRegex(RuntimeError, "exact deferred ServerWorld setter"):
            smoke.verify_unknown_callback_world_handoff(
                output.replace(
                    f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} before=minecraft:air",
                    "position=1,2,3 before=minecraft:air",
                    1,
                ),
                self.unknown_callback_action_evidence(),
            )

    def test_unknown_callback_world_handoff_requires_checkpoint_transfer_before_write(self):
        output = self.unknown_callback_handoff_output()
        lines = [
            line
            for line in output.splitlines()
            if not line.startswith(smoke.WORLD_AUTHORITY_JAVA_FALLBACK)
        ]
        with self.assertRaisesRegex(RuntimeError, "Rust-to-Java handoff before mutation"):
            smoke.verify_unknown_callback_world_handoff(
                "\n".join(lines) + "\n", self.unknown_callback_action_evidence()
            )

    def test_online_m3_result_evidence_reports_the_authorized_java_listener_mode(self):
        digest = "b" * 64

        online = smoke.m3_java_server_listener_evidence(
            bind="127.0.0.1:25566",
            properties_sha256=digest,
            online_mode=True,
        )
        self.assertTrue(online["javaServerOnlineMode"])
        self.assertEqual(
            {
                "bind": "127.0.0.1:25566",
                "serverPropertiesSha256": digest,
                "verifiedByJavaRuntime": True,
                "onlineMode": True,
                "sessionAuthenticationOwner": "valence-online",
                "rconListener": "disabled",
                "queryListener": "disabled",
            },
            online["javaServerListener"],
        )

        offline = smoke.m3_java_server_listener_evidence(
            bind="127.0.0.1:25567",
            properties_sha256=digest,
            online_mode=False,
        )
        self.assertFalse(offline["javaServerOnlineMode"])
        self.assertFalse(offline["javaServerListener"]["onlineMode"])
        self.assertEqual(
            "loopback-offline-test-only",
            offline["javaServerListener"]["sessionAuthenticationOwner"],
        )

    def test_java_listener_verification_binds_the_exact_online_mode_and_snapshot(self):
        digest = "a" * 64
        marker = (
            f"{smoke.JAVA_LISTENER_VERIFIED} bind=127.0.0.1:25566 properties_sha256={digest} "
            "online_mode=true rcon_listener=disabled query_listener=disabled"
        )

        self.assertEqual(
            marker,
            smoke.verify_m3_java_listener(
                marker,
                properties_sha256=digest,
                java_port=25566,
                online_mode=True,
            ),
        )
        with self.assertRaisesRegex(RuntimeError, "authorized loopback Java listener mode"):
            smoke.verify_m3_java_listener(
                marker,
                properties_sha256=digest,
                java_port=25566,
                online_mode=False,
            )
        with self.assertRaisesRegex(RuntimeError, "authorized loopback Java listener mode"):
            smoke.verify_m3_java_listener(
                marker + " online_mode=false",
                properties_sha256=digest,
                java_port=25566,
                online_mode=True,
            )

    def test_fixture_sets_java_online_mode_from_the_authenticated_transport_profile(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "source"
            (source / "libraries").mkdir(parents=True)
            (source / "mods").mkdir()
            for name in (
                "fabric-server-launch.jar",
                "fabric-server-launcher.properties",
                "server.jar",
                "eula.txt",
            ):
                (source / name).write_text("fixture\n", encoding="ascii")
            frontend = root / "rs-fabric-frontend.jar"
            frontend.write_text("frontend\n", encoding="ascii")

            online_fixture = root / "online-fixture"
            smoke.install_fixture(
                source,
                online_fixture,
                frontend,
                25566,
                "online-test",
                java_online_mode=True,
            )
            offline_fixture = root / "offline-fixture"
            smoke.install_fixture(
                source,
                offline_fixture,
                frontend,
                25567,
                "offline-test",
            )

            online_properties = (online_fixture / "server.properties").read_text(encoding="ascii")
            offline_properties = (offline_fixture / "server.properties").read_text(encoding="ascii")
            self.assertIn("online-mode=true\n", online_properties)
            self.assertIn("online-mode=false\n", offline_properties)

    def test_runtime_artifact_fingerprint_records_exact_regular_file(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            artifact = Path(temporary_directory) / "runtime.bin"
            artifact.write_bytes(b"pinned runtime artifact")

            fingerprint = smoke.artifact_fingerprint(artifact)

            self.assertEqual(str(artifact.resolve()), fingerprint["path"])
            self.assertEqual(artifact.stat().st_size, fingerprint["bytes"])
            self.assertEqual(hashlib.sha256(artifact.read_bytes()).hexdigest(), fingerprint["sha256"])

    def test_inventory_probe_mod_report_retains_exact_installed_fixture_artifact(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            build_artifact = root / "rs-fabric-m3-inventory-callback-probe-mod.jar"
            build_artifact.write_bytes(b"registered inventory callback mod")
            fixture_mods = root / "fixture" / "mods"
            fixture_mods.mkdir(parents=True)
            fixture_copy = fixture_mods / build_artifact.name
            fixture_copy.write_bytes(build_artifact.read_bytes())

            fingerprints = smoke.inventory_probe_mod_artifacts(
                build_artifact,
                fixture_mods.parent,
                root / "evidence",
            )

            expected_sha256 = hashlib.sha256(build_artifact.read_bytes()).hexdigest()
            self.assertEqual(expected_sha256, fingerprints["buildArtifact"]["sha256"])
            self.assertEqual(str(build_artifact.resolve()), fingerprints["buildArtifact"]["path"])
            self.assertEqual(str(fixture_copy.resolve()), fingerprints["fixtureInstallation"]["sourcePath"])
            self.assertFalse(fingerprints["fixtureInstallation"]["retained"])
            retained = Path(fingerprints["retainedFixtureCopy"]["path"])
            self.assertTrue(retained.is_file())
            self.assertEqual(expected_sha256, fingerprints["retainedFixtureCopy"]["sha256"])

            fixture_copy.unlink()
            fixture_mods.rmdir()
            fixture_mods.parent.rmdir()
            self.assertTrue(retained.is_file())
            self.assertEqual(expected_sha256, hashlib.sha256(retained.read_bytes()).hexdigest())

    def test_inventory_probe_mod_report_rejects_a_changed_fixture_copy(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            build_artifact = root / "rs-fabric-m3-inventory-callback-probe-mod.jar"
            build_artifact.write_bytes(b"registered inventory callback mod")
            fixture_mods = root / "fixture" / "mods"
            fixture_mods.mkdir(parents=True)
            (fixture_mods / build_artifact.name).write_bytes(b"different callback mod")

            with self.assertRaisesRegex(RuntimeError, "differs from its verified build artifact"):
                smoke.inventory_probe_mod_artifacts(build_artifact, fixture_mods.parent, root / "evidence")

    def test_streamed_marker_wait_finds_evidence_outside_the_recent_log_tail(self):
        marker = "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED "

        class RunningProcess:
            returncode = None

            def poll(self):
                return None

        with tempfile.TemporaryDirectory() as directory:
            log_path = Path(directory) / "runtime.log"
            marker_bytes = marker.encode("ascii")
            boundary_prefix = b"x" * (64 * 1024 - 8)
            log_path.write_bytes(boundary_prefix + marker_bytes + b"x" * (512 * 1024))
            self.assertNotIn(marker, smoke.read_recent(log_path))

            self.assertIsNone(
                smoke.wait_for_markers_in_log(
                    RunningProcess(),
                    log_path,
                    [marker],
                    timeout=1,
                )
            )

    def test_verified_source_revision_records_clean_commit_and_rejects_untracked_changes(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            repository = Path(temporary_directory)
            subprocess.run(["git", "init", "-q"], cwd=repository, check=True)
            subprocess.run(
                ["git", "config", "user.name", "M3 smoke test"],
                cwd=repository,
                check=True,
            )
            subprocess.run(
                ["git", "config", "user.email", "m3-smoke@example.invalid"],
                cwd=repository,
                check=True,
            )
            (repository / "tracked.txt").write_text("verified source\n", encoding="ascii")
            subprocess.run(["git", "add", "tracked.txt"], cwd=repository, check=True)
            subprocess.run(
                ["git", "commit", "--no-gpg-sign", "-m", "test source"],
                cwd=repository,
                check=True,
                capture_output=True,
                text=True,
            )

            revision = smoke.verified_source_revision(repository)

            self.assertEqual(
                subprocess.run(
                    ["git", "rev-parse", "HEAD"],
                    cwd=repository,
                    check=True,
                    capture_output=True,
                    text=True,
                ).stdout.strip(),
                revision["commit"],
            )
            self.assertEqual(
                subprocess.run(
                    ["git", "rev-parse", "HEAD^{tree}"],
                    cwd=repository,
                    check=True,
                    capture_output=True,
                    text=True,
                ).stdout.strip(),
                revision["tree"],
            )
            self.assertTrue(revision["workingTreeClean"])

            (repository / "untracked.txt").write_text("uncommitted\n", encoding="ascii")
            with self.assertRaisesRegex(RuntimeError, "requires a clean source tree"):
                smoke.verified_source_revision(repository)

    def test_evidence_profiles_bind_reports_to_clean_source_revision(self):
        profile_flags = (
            "online_auth_player_inventory_callback_and_reload",
            "player_durable_inventory_callback_and_reload",
            "player_durable_sequential_break_and_reload",
            "player_durable_sequential_break_after_dimension_travel_and_reload",
            "player_durable_sequential_player_break_callback_fallback_and_reload",
            "player_durable_player_break_callback_fallback_replan_and_reload",
            "player_durable_java_fallback_after_write_crash_and_reload",
            "player_duplicate_start_fail_closed_and_reload",
            "player_concurrent_action_start_timeout_and_reload",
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
            "player_session_dimension_travel",
        )
        with tempfile.TemporaryDirectory() as temporary_directory:
            repository = Path(temporary_directory)
            subprocess.run(["git", "init", "-q"], cwd=repository, check=True)
            subprocess.run(["git", "config", "user.name", "M3 smoke test"], cwd=repository, check=True)
            subprocess.run(
                ["git", "config", "user.email", "m3-smoke@example.invalid"],
                cwd=repository,
                check=True,
            )
            (repository / "tracked.txt").write_text("verified source\n", encoding="ascii")
            subprocess.run(["git", "add", "tracked.txt"], cwd=repository, check=True)
            subprocess.run(
                ["git", "commit", "--no-gpg-sign", "-m", "test source"],
                cwd=repository,
                check=True,
                capture_output=True,
                text=True,
            )

            for flag in profile_flags:
                args = SimpleNamespace(**{name: name == flag for name in profile_flags})
                revision = smoke.source_revision_for_profile(repository, args)
                self.assertTrue(revision["workingTreeClean"], flag)
                self.assertRegex(revision["commit"], r"^[0-9a-f]{40}$", flag)
                self.assertRegex(revision["tree"], r"^[0-9a-f]{40}$", flag)

            (repository / "untracked.txt").write_text("dirty source\n", encoding="ascii")
            for flag in profile_flags:
                args = SimpleNamespace(**{name: name == flag for name in profile_flags})
                with self.subTest(profile=flag):
                    with self.assertRaisesRegex(RuntimeError, "requires a clean source tree"):
                        smoke.source_revision_for_profile(repository, args)

    def test_online_client_log_is_retained_before_mutable_prism_log_rotates(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            source_log = root / "latest.log"
            report_path = root / "client-report.json"
            evidence = root / "evidence"
            evidence.mkdir()
            original_log = b"action client log before Prism rotates latest.log\n"
            source_log.write_bytes(original_log)
            report = {
                "clientLogPath": str(source_log),
                "clientLogSha256": hashlib.sha256(original_log).hexdigest(),
            }

            retained = smoke.retain_online_client_log(
                report, report_path, evidence, "action-client.log"
            )
            source_log.write_bytes(b"reload client replaced latest.log\n")

            retained_path = evidence / "action-client.log"
            self.assertEqual(hashlib.sha256(original_log).hexdigest(), retained["sha256"])
            self.assertEqual(original_log, retained_path.read_bytes())
            self.assertEqual(str(retained_path), report["clientLogPath"])
            self.assertEqual(str(source_log), report["clientLogSourcePath"])
            persisted_report = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertEqual(str(retained_path), persisted_report["clientLogPath"])

    def test_online_fabric_callback_reload_selects_online_durable_action_profile(self):
        args = SimpleNamespace(
            online_auth_real_client=False,
            online_auth_player_action=False,
            online_auth_durable_player_action=False,
            online_auth_durable_player_action_and_reload=False,
            online_auth_durable_unknown_callback_handoff_and_reload=False,
            online_auth_durable_fabric_callback_and_reload=True,
            online_auth_durable_fabric_callback_after_write_crash_and_reload=False,
            online_auth_player_inventory_callback_and_reload=False,
            online_auth_durable_player_inventory_callback_and_reload=False,
            online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload=False,
            online_auth_durable_player_inventory_callback_after_vanilla_playerdata_backup_crash_and_reload=False,
        )

        self.assertEqual(
            (True, True), smoke.online_player_action_profile_modes(args)
        )

    def test_unknown_callback_handoff_selects_online_durable_action_profile(self):
        args = SimpleNamespace(
            online_auth_real_client=False,
            online_auth_player_action=False,
            online_auth_durable_player_action=False,
            online_auth_durable_player_action_and_reload=False,
            online_auth_durable_unknown_callback_handoff_and_reload=True,
            online_auth_durable_fabric_callback_and_reload=False,
            online_auth_durable_fabric_callback_after_write_crash_and_reload=False,
            online_auth_player_inventory_callback_and_reload=False,
            online_auth_durable_player_inventory_callback_and_reload=False,
            online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload=False,
            online_auth_durable_player_inventory_callback_after_vanilla_playerdata_backup_crash_and_reload=False,
        )

        self.assertEqual((True, True), smoke.online_player_action_profile_modes(args))

    def test_online_callback_after_write_crash_correlates_authority_halt_and_glass_recovery(self):
        runtime_output, client_report = online_callback_after_write_crash_evidence()
        auth = smoke.verify_online_authenticated_player_session(
            runtime_output,
            client_report,
            player_action=True,
            durable_player_action=True,
            fabric_callback_player_action=True,
            callback_after_write_crash=True,
        )
        action = smoke.verify_online_authenticated_fabric_callback_after_write_crash(
            runtime_output, client_report, auth
        )

        self.assertTrue(auth["expectedProcessHaltAfterAction"])
        self.assertFalse(auth["sessionClosedOnBothSides"])
        self.assertEqual(40, auth["rustTickGrantsAtTransportReady"])
        self.assertEqual(40, auth["javaTickAcknowledgementsAtTransportReady"])
        self.assertNotIn("rustTickGrantsAtSessionComplete", auth)
        self.assertEqual(84, action["processExitCode"])
        self.assertEqual(374, action["callbackTickSequence"])
        self.assertTrue(action["setterReturned"])
        self.assertFalse(action["regionFileForce"])
        self.assertFalse(action["durableReceipt"])
        self.assertFalse(action["packetGateReleased"])
        self.assertEqual("minecraft:glass", action["recoveryBlock"])
        self.assertEqual(519, action["recoveryStateId"])

        reload_output, reload_report = online_saved_air_reload_evidence(
            block="minecraft:glass",
            state_id=519,
            view_match=False,
            profile="OnlineVerifySavedGlass",
            recovery_action=action,
        )
        recovery = smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
            reload_output,
            reload_report,
            previous_action=action,
            previous_player_identity=auth["playerIdentity"],
        )
        self.assertTrue(recovery["sameWorldAsInterruptedAction"])
        self.assertTrue(recovery["sameLicensedPrismIdentity"])
        self.assertEqual("minecraft:glass", recovery["block"])
        self.assertEqual(519, recovery["stateId"])
        self.assertFalse(recovery["write"])
        self.assertFalse(recovery["playerViewTargetsSavedBlock"])
        self.assertEqual("discarded", recovery["durableIntentRecovery"]["outcome"])
        self.assertTrue(recovery["durableIntentRecovery"]["resolvedBeforeSavedGlassReadback"])
        self.assertEqual(
            action["durableIntent"]["digest"],
            recovery["durableIntentRecovery"]["digest"],
        )
        self.assertEqual(
            "UNVERIFIED_BY_AUTOMATION",
            recovery["authenticatedSession"]["licensedClient"]["automatedLoginWorldLoadVerdict"],
        )

        missing_recovery_output, missing_recovery_report = online_saved_air_reload_evidence(
            block="minecraft:glass",
            state_id=519,
            view_match=False,
            profile="OnlineVerifySavedGlass",
        )
        with self.assertRaisesRegex(RuntimeError, "exactly one discarded WAL intent recovery marker"):
            smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
                missing_recovery_output,
                missing_recovery_report,
                previous_action=action,
                previous_player_identity=auth["playerIdentity"],
            )

        missing_resolution = reload_output.replace(
            next(
                line
                for line in reload_output.splitlines()
                if line.startswith(smoke.WORLD_COMMIT_RECOVERY_RESOLVED)
            )
            + "\n",
            "",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "exactly one durable WAL recovery resolution marker"):
            smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
                missing_resolution,
                reload_report,
                previous_action=action,
                previous_player_identity=auth["playerIdentity"],
            )

        reordered_recovery = move_marker_after(
            reload_output,
            smoke.WORLD_COMMIT_INTENT_RECOVERED,
            smoke.WORLD_COMMIT_RECOVERY_RESOLVED,
        )
        with self.assertRaisesRegex(RuntimeError, "before the saved Glass readback"):
            smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
                reordered_recovery,
                reload_report,
                previous_action=action,
                previous_player_identity=auth["playerIdentity"],
            )

        for old_flag, new_flag in (
            ("region_file_force=true", "region_file_force=false"),
            ("participant_readback=true", "participant_readback=false"),
        ):
            with self.subTest(recovery_flag=new_flag):
                unforced_recovery = replace_marker_field(
                    reload_output,
                    smoke.WORLD_COMMIT_RECOVERY_RESOLVED,
                    old_flag,
                    new_flag,
                )
                with self.assertRaisesRegex(RuntimeError, "lacks durable force/readback"):
                    smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
                        unforced_recovery,
                        reload_report,
                        previous_action=action,
                        previous_player_identity=auth["playerIdentity"],
                    )

        changed_recovery_sequence = reload_output.replace(
            f"sequence={action['durableIntent']['sequence']} ",
            f"sequence={action['durableIntent']['sequence'] + 1} ",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "differs from the durable intent"):
            smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
                changed_recovery_sequence,
                reload_report,
                previous_action=action,
                previous_player_identity=auth["playerIdentity"],
            )

        changed_recovery_digest = reload_output.replace(
            f"digest={action['durableIntent']['digest']}",
            f"digest={'f' * 64}",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "differs from the durable intent"):
            smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
                changed_recovery_digest,
                reload_report,
                previous_action=action,
                previous_player_identity=auth["playerIdentity"],
            )

        recovery_position = ",".join(map(str, action["durableIntent"]["position"]))
        altered_recovery_markers = (
            (
                "intent world",
                smoke.WORLD_COMMIT_INTENT_RECOVERED,
                f"world_id={WORLD_ID}",
                "world_id=2d1e1bec-198f-42ea-afd9-27554ae28bc0",
            ),
            (
                "intent position",
                smoke.WORLD_COMMIT_INTENT_RECOVERED,
                f"position={recovery_position}",
                "position=1,2,3",
            ),
            (
                "intent revision",
                smoke.WORLD_COMMIT_INTENT_RECOVERED,
                f"revision={action['durableIntent']['revision']} ",
                f"revision={action['durableIntent']['revision'] + 1} ",
            ),
            (
                "intent state",
                smoke.WORLD_COMMIT_INTENT_RECOVERED,
                f"after_state_id={action['durableIntent']['afterStateId']}",
                "after_state_id=2092",
            ),
            (
                "resolution world",
                smoke.WORLD_COMMIT_RECOVERY_RESOLVED,
                f"world_id={WORLD_ID}",
                "world_id=2d1e1bec-198f-42ea-afd9-27554ae28bc0",
            ),
            (
                "resolution position",
                smoke.WORLD_COMMIT_RECOVERY_RESOLVED,
                f"position={recovery_position}",
                "position=1,2,3",
            ),
            (
                "resolution sequence",
                smoke.WORLD_COMMIT_RECOVERY_RESOLVED,
                f"sequence={action['durableIntent']['sequence']} ",
                f"sequence={action['durableIntent']['sequence'] + 1} ",
            ),
            (
                "resolution revision",
                smoke.WORLD_COMMIT_RECOVERY_RESOLVED,
                f"revision={action['durableIntent']['revision']} ",
                f"revision={action['durableIntent']['revision'] + 1} ",
            ),
            (
                "resolution digest",
                smoke.WORLD_COMMIT_RECOVERY_RESOLVED,
                f"digest={action['durableIntent']['digest']}",
                f"digest={'f' * 64}",
            ),
            (
                "resolution state",
                smoke.WORLD_COMMIT_RECOVERY_RESOLVED,
                f"after_state_id={action['durableIntent']['afterStateId']}",
                "after_state_id=2092",
            ),
        )
        for label, marker, old_value, new_value in altered_recovery_markers:
            with self.subTest(altered_marker=label):
                altered_output = replace_marker_field(
                    reload_output, marker, old_value, new_value
                )
                with self.assertRaisesRegex(RuntimeError, "differs from the durable intent"):
                    smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
                        altered_output,
                        reload_report,
                        previous_action=action,
                        previous_player_identity=auth["playerIdentity"],
                    )

    def test_callback_after_write_crash_accepts_logger_prefix_on_exact_fabric_registration(self):
        runtime_output, client_report = online_callback_after_write_crash_evidence()
        auth = smoke.verify_online_authenticated_player_session(
            runtime_output,
            client_report,
            player_action=True,
            durable_player_action=True,
            fabric_callback_player_action=True,
            callback_after_write_crash=True,
        )
        registration = "RS_FABRIC_M3_FABRIC_MOD_EVENT_REGISTERED event=PlayerBlockBreakEvents.AFTER"
        logged_runtime_output = runtime_output.replace(
            registration,
            "[04:17:31] [rs-fabric-embedded-server/INFO]: [STDOUT]: " + registration,
            1,
        )

        action = smoke.verify_online_authenticated_fabric_callback_after_write_crash(
            logged_runtime_output,
            client_report,
            auth,
        )

        self.assertTrue(action["registeredFabricAfterCallback"])
        self.assertTrue(action["setterReturned"])

    def test_online_callback_after_write_crash_rejects_wrong_exit_receipt_and_identity(self):
        runtime_output, client_report = online_callback_after_write_crash_evidence()
        bad_exit = {**client_report, "runtimeExitCodeAfterAction": 0}
        with self.assertRaisesRegex(RuntimeError, "exact expected runtime halt"):
            smoke.verify_online_authenticated_player_session(
                runtime_output,
                bad_exit,
                player_action=True,
                durable_player_action=True,
                fabric_callback_player_action=True,
                callback_after_write_crash=True,
            )

        auth = smoke.verify_online_authenticated_player_session(
            runtime_output,
            client_report,
            player_action=True,
            durable_player_action=True,
            fabric_callback_player_action=True,
            callback_after_write_crash=True,
        )
        with self.assertRaisesRegex(RuntimeError, "durable receipt"):
            smoke.verify_online_authenticated_fabric_callback_after_write_crash(
                runtime_output + f"\n{smoke.WORLD_DURABLE_RECEIPT}invalid durable=true",
                client_report,
                auth,
            )

        changed_position = runtime_output.replace(
            f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} callback=rsfabric:player-block-break-after",
            "position=0,0,0 callback=rsfabric:player-block-break-after",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "diverged"):
            smoke.verify_online_authenticated_fabric_callback_after_write_crash(
                changed_position, client_report, auth
            )

    def test_callback_fault_recovery_rejects_unproven_fault_or_changed_saved_state(self):
        runtime_output, client_report = online_callback_after_write_crash_evidence()
        auth = smoke.verify_online_authenticated_player_session(
            runtime_output,
            client_report,
            player_action=True,
            durable_player_action=True,
            fabric_callback_player_action=True,
            callback_after_write_crash=True,
        )
        action = smoke.verify_online_authenticated_fabric_callback_after_write_crash(
            runtime_output, client_report, auth
        )
        reload_output, reload_report = online_saved_air_reload_evidence(
            block="minecraft:glass",
            state_id=519,
            view_match=False,
            profile="OnlineVerifySavedGlass",
            recovery_action=action,
        )
        with self.assertRaisesRegex(RuntimeError, "previously verified durable action"):
            smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
                reload_output,
                reload_report,
                previous_action={**action, "expectedFaultBoundary": "unknown"},
                previous_player_identity=auth["playerIdentity"],
            )
        changed_saved_state = replace_marker_field(
            reload_output,
            smoke.PLAYER_ACTION_PERSISTENCE_RELOADED,
            "state_id=519",
            "state_id=520",
        )
        with self.assertRaisesRegex(RuntimeError, "readback differs"):
            smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
                changed_saved_state,
                reload_report,
                previous_action=action,
                previous_player_identity=auth["playerIdentity"],
            )

    def test_online_callback_after_write_crash_selects_authenticated_durable_profile(self):
        args = SimpleNamespace(
            online_auth_real_client=False,
            online_auth_player_action=False,
            online_auth_durable_player_action=False,
            online_auth_durable_player_action_and_reload=False,
            online_auth_durable_unknown_callback_handoff_and_reload=False,
            online_auth_durable_fabric_callback_and_reload=False,
            online_auth_durable_fabric_callback_after_write_crash_and_reload=True,
            online_auth_player_inventory_callback_and_reload=False,
            online_auth_durable_player_inventory_callback_and_reload=False,
            online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload=False,
            online_auth_durable_player_inventory_callback_after_vanilla_playerdata_backup_crash_and_reload=False,
        )

        self.assertEqual((True, True), smoke.online_player_action_profile_modes(args))

    def test_online_vanilla_playerdata_backup_crash_selects_authenticated_durable_profile(self):
        args = SimpleNamespace(
            online_auth_real_client=False,
            online_auth_player_action=False,
            online_auth_durable_player_action=False,
            online_auth_durable_player_action_and_reload=False,
            online_auth_durable_unknown_callback_handoff_and_reload=False,
            online_auth_durable_fabric_callback_and_reload=False,
            online_auth_durable_fabric_callback_after_write_crash_and_reload=False,
            online_auth_player_inventory_callback_and_reload=False,
            online_auth_durable_player_inventory_callback_and_reload=False,
            online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload=False,
            online_auth_durable_player_inventory_callback_after_vanilla_playerdata_backup_crash_and_reload=True,
        )

        self.assertEqual((True, True), smoke.online_player_action_profile_modes(args))

    def test_partial_vanilla_playerdata_temp_injection_preserves_canonical_file(self):
        with tempfile.TemporaryDirectory() as temporary:
            fixture = Path(temporary)
            world = fixture / "test-world"
            playerdata = world / "playerdata"
            playerdata.mkdir(parents=True)
            canonical = playerdata / f"{PLAYER_UUID}.dat"
            canonical.write_bytes(b"canonical-playerdata")

            injection = smoke.inject_incomplete_vanilla_playerdata_temporary(
                fixture,
                "test-world",
                {"inventoryCallback": {"playerUuid": PLAYER_UUID}},
            )

            partial = fixture / injection["playerDataRelativePath"]
            self.assertEqual(PLAYER_UUID, injection["playerUuid"])
            self.assertEqual(3, injection["bytes"])
            self.assertEqual(hashlib.sha256(b"\x1f\x8b\x08").hexdigest(), injection["sha256"])
            self.assertEqual(b"\x1f\x8b\x08", partial.read_bytes())
            self.assertEqual(b"canonical-playerdata", canonical.read_bytes())
            self.assertTrue(injection["canonicalDatPresentBeforeInjection"])
            self.assertTrue(injection["fileForce"])
            self.assertTrue(injection["directoryForce"])
            self.assertTrue(injection["injectedAfterActionProcessHalt"])

    def test_partial_vanilla_playerdata_temp_injection_rejects_world_path_escape(self):
        with tempfile.TemporaryDirectory() as temporary:
            fixture = Path(temporary)
            action = {"inventoryCallback": {"playerUuid": PLAYER_UUID}}

            for world_level in ("../outside", "/tmp/outside", "nested/world", "nested\\world"):
                with self.subTest(world_level=world_level):
                    with self.assertRaisesRegex(RuntimeError, "single safe world-level directory name"):
                        smoke.inject_incomplete_vanilla_playerdata_temporary(fixture, world_level, action)

    def test_online_inventory_callback_selects_online_non_durable_profile(self):
        args = SimpleNamespace(
            online_auth_real_client=False,
            online_auth_player_action=False,
            online_auth_durable_player_action=False,
            online_auth_durable_player_action_and_reload=False,
            online_auth_durable_unknown_callback_handoff_and_reload=False,
            online_auth_durable_fabric_callback_and_reload=False,
            online_auth_durable_fabric_callback_after_write_crash_and_reload=False,
            online_auth_player_inventory_callback_and_reload=True,
            online_auth_durable_player_inventory_callback_and_reload=False,
            online_auth_durable_player_inventory_callback_after_playerdata_force_crash_and_reload=False,
            online_auth_durable_player_inventory_callback_after_vanilla_playerdata_backup_crash_and_reload=False,
        )

        self.assertEqual((True, False), smoke.online_player_action_profile_modes(args))

    def test_online_durable_inventory_callback_correlates_playerdata_and_world_receipts(self):
        output, _, client_report, _ = durable_inventory_callback_action_evidence()
        auth = smoke.verify_online_authenticated_player_session(
            output,
            client_report,
            player_action=True,
            durable_player_action=True,
            durable_inventory_callback_player_action=True,
        )
        action = smoke.verify_online_authenticated_player_action(
            output,
            client_report,
            auth,
            durable=True,
            inventory_callback=True,
            durable_inventory_callback=True,
        )

        self.assertTrue(action["durableReceipt"])
        self.assertTrue(action["inventoryCallback"]["sameActionIdentity"])
        self.assertTrue(action["inventoryCallback"]["playerDataFileReadback"]["fileForce"])
        self.assertTrue(action["inventoryCallback"]["playerDataFileReadback"]["directoryForce"])
        self.assertTrue(action["inventoryCallback"]["playerDataFileReadback"]["rustReceiptAccepted"])
        self.assertEqual(
            smoke.ONLINE_DURABLE_INVENTORY_CALLBACK_ACTION_HOLD_SECONDS,
            client_report["playerAction"]["holdSeconds"],
        )

        without_rust_receipt = output.replace("rust_receipt_accepted=true", "rust_receipt_accepted=false")
        with self.assertRaisesRegex(RuntimeError, "inventory receipt"):
            smoke.verify_online_authenticated_player_action(
                without_rust_receipt,
                client_report,
                auth,
                durable=True,
                inventory_callback=True,
                durable_inventory_callback=True,
            )

    def test_playerdata_force_crash_correlates_exact_pre_region_boundary(self):
        output, _, client_report, _ = durable_inventory_callback_action_evidence(
            playerdata_force_crash=True
        )
        auth = smoke.verify_online_authenticated_player_session(
            output,
            client_report,
            player_action=True,
            durable_player_action=True,
            durable_inventory_callback_player_action=True,
            playerdata_after_force_crash=True,
        )
        action = smoke.verify_online_authenticated_player_action(
            output,
            client_report,
            auth,
            durable=True,
            inventory_callback=True,
            durable_inventory_callback=True,
            playerdata_force_crash=True,
        )

        self.assertFalse(action["durableReceipt"])
        self.assertTrue(action["forcedPlayerDataReadback"])
        self.assertFalse(action["regionFileForce"])
        self.assertEqual("playerdata-force-before-region-force", action["expectedFaultBoundary"])
        self.assertEqual(
            smoke.ONLINE_DURABLE_INVENTORY_CALLBACK_CRASH_ACTION_HOLD_SECONDS,
            client_report["playerAction"]["holdSeconds"],
        )

        reload_output, reload_client_report = online_saved_air_reload_evidence(
            world_name=action["worldName"],
            block="minecraft:glass",
            state_id=519,
            view_match=False,
            profile="OnlineVerifySavedGlass",
            recovery_action=action,
        )
        recovery = smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
            reload_output,
            reload_client_report,
            previous_action=action,
            previous_player_identity=auth["playerIdentity"],
        )
        playerdata_recovery = recovery["durableIntentRecovery"]["playerdataRecovery"]
        self.assertEqual("canonical", playerdata_recovery["recoverySource"])
        self.assertEqual(f"{PLAYER_UUID}.dat", playerdata_recovery["recoverySourceFile"])
        self.assertTrue(playerdata_recovery["sameAuthenticatedPlayer"])
        self.assertTrue(playerdata_recovery["exactReadback"])

        prematurely_released = output + "\n" + smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED + (
            "tick_sequence=374 operation_sequence=1 generation=1 "
            f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} durable_receipt=true"
        )
        with self.assertRaisesRegex(RuntimeError, "before region durability or gate release"):
            smoke.verify_online_authenticated_player_action(
                prematurely_released,
                client_report,
                auth,
                durable=True,
                inventory_callback=True,
                durable_inventory_callback=True,
                playerdata_force_crash=True,
            )

    def test_offline_playerdata_force_crash_correlates_file_force_before_region_and_recovers_same_player(self):
        output, client_output = offline_durable_inventory_callback_action_evidence(
            playerdata_force_crash=True
        )
        action = smoke.verify_offline_playerdata_force_before_region_crash_action_identity(
            output,
            client_output,
        )
        with self.assertRaisesRegex(RuntimeError, "explicit Protocol 763 loopback profile"):
            smoke.verify_offline_playerdata_force_before_region_crash_action_identity(
                output.replace("mode=OFFLINE", "mode=ONLINE", 1),
                client_output,
            )
        offline_client_report = {
            "status": {"version": {"protocol": 763}},
            "login": {
                "inventoryUpdates": [],
                "playerAction": {
                    "startSequence": 2,
                    "stopSequence": 3,
                    "acknowledgedSequences": [2],
                    "initialBlockUpdates": [
                        {"position": list(POSITION), "stateId": 519},
                    ],
                    "glassUpdateObserved": True,
                    "expectedInitialStateId": 519,
                    "expectedFinalStateId": 0,
                    "finalStateId": None,
                    "postStopBlockUpdates": [],
                    "inventoryUpdates": [],
                    "abruptDisconnect": True,
                    "stopSent": True,
                    "unpairedAbortSent": True,
                    "position": list(POSITION),
                    "packetsObserved": 3,
                },
            },
        }
        action = smoke.verify_offline_playerdata_force_before_region_crash(output, action)
        action["clientDisconnect"].update(
            smoke.verify_offline_durable_inventory_crash_client_report(
                offline_client_report,
                action,
            )
        )

        self.assertFalse(action["durableReceipt"])
        self.assertTrue(action["forcedPlayerDataReadback"])
        self.assertFalse(action["regionFileForce"])
        self.assertEqual("playerdata-force-before-region-force", action["expectedFaultBoundary"])
        self.assertTrue(action["inventoryCallback"]["playerDataFileReadback"]["rustReceiptAccepted"])
        self.assertEqual(86, action["processExitCode"])
        self.assertFalse(action["packetGateReleased"])

        recovery_output, recovery_client_output, recovery_report = (
            offline_playerdata_force_crash_recovery_evidence(action)
        )
        recovery = smoke.verify_offline_playerdata_force_crash_recovery(
            recovery_output,
            recovery_client_output,
            recovery_report,
            action,
        )
        self.assertTrue(recovery["recoveryOnlyCapability"])
        self.assertTrue(recovery["sameWorld"])
        self.assertTrue(recovery["samePlayerUuid"])
        self.assertEqual("discarded", recovery["durableIntentOutcome"])
        self.assertTrue(recovery["savedGlassReadbackWithoutWrite"])
        self.assertTrue(recovery["savedGlassReadbackViewMatch"])
        self.assertTrue(recovery["sameClientIdentitySawGlassInChunkData"])
        self.assertEqual("canonical", recovery["playerdataRecovery"]["recoverySource"])
        self.assertEqual(1, recovery["emptyInventoryPacketsObserved"])

        wrong_recovery_profiles = (
            recovery_output.replace(
                "profile=offline-playerdata-force-durable-recovery",
                "profile=offline-playerdata-force-recovery-unverified",
                1,
            ),
            recovery_output.replace(
                "VerifySavedGlassDurableRecovery",
                "VerifySavedGlass",
                1,
            ),
            recovery_output.replace("mode=OFFLINE", "mode=ONLINE", 1),
            recovery_output.replace("bind=127.0.0.1:54621", "bind=0.0.0.0:54621", 1),
            recovery_output.replace(
                "address=127.0.0.1:54621", "address=127.0.0.1:54622", 1
            ),
        )
        for invalid_recovery_profile in wrong_recovery_profiles:
            with self.assertRaisesRegex(RuntimeError, "exact recovery-only Protocol 763"):
                smoke.verify_offline_playerdata_force_crash_recovery(
                    invalid_recovery_profile,
                    recovery_client_output,
                    recovery_report,
                    action,
                )

        readback_without_view_match = recovery_output.replace(
            "view_match=true", "view_match=false", 1
        )
        readback_without_view_match_result = smoke.verify_offline_playerdata_force_crash_recovery(
            readback_without_view_match,
            recovery_client_output,
            recovery_report,
            action,
        )
        self.assertFalse(readback_without_view_match_result["savedGlassReadbackViewMatch"])
        self.assertTrue(readback_without_view_match_result["sameClientIdentitySawGlassInChunkData"])

        nonempty_inventory_report = {
            **recovery_report,
            "login": {
                **recovery_report["login"],
                "inventoryUpdates": [
                    {
                        **recovery_report["login"]["inventoryUpdates"][0],
                        "itemId": 764,
                        "itemCount": 1,
                        "allEmpty": False,
                    },
                ],
            },
        }
        with self.assertRaisesRegex(RuntimeError, "non-empty or mismatched Protocol 763 player inventory"):
            smoke.verify_offline_playerdata_force_crash_recovery(
                recovery_output,
                recovery_client_output,
                nonempty_inventory_report,
                action,
            )

        leaked_receipt = output + "\n" + smoke.WORLD_DURABLE_RECEIPT + "world_id=bad"
        with self.assertRaisesRegex(RuntimeError, "before world receipt"):
            smoke.verify_offline_playerdata_force_before_region_crash_action_identity(
                leaked_receipt,
                client_output,
            )
        wrong_playerdata_hash = output.replace("sha256=" + "d" * 64, "sha256=" + "e" * 64, 1)
        with self.assertRaisesRegex(RuntimeError, "do not share one exact identity"):
            smoke.verify_offline_playerdata_force_before_region_crash(
                wrong_playerdata_hash,
                smoke.verify_offline_playerdata_force_before_region_crash_action_identity(
                    wrong_playerdata_hash,
                    client_output,
                ),
            )

    def test_region_force_failure_accepts_mutable_block_pos_rendering_of_the_committed_action(self):
        # Java may render the same exact cell as BlockPos$Mutable (class_2339) on the force-failure path.
        output, client_output = offline_durable_inventory_callback_action_evidence(
            region_force_failure_boundary="region-file"
        )
        committed_mutable = output.replace("position=class_2338{", "position=class_2339{")  # committed and world-change lines
        self.assertIn("TRANSACTION_COMMITTED", committed_mutable)
        self.assertIn("position=class_2339{x=", committed_mutable)
        self.assertIn("WORLD_CHANGE generation=1 uuid=", committed_mutable)
        action = smoke.verify_offline_playerdata_force_boundary_action_identity(
            committed_mutable,
            client_output,
            region_force_failure_boundary="region-file",
        )
        self.assertIsInstance(action, dict)
        # Only the exact BlockPos renderings are accepted; an unrelated class name still fails closed.
        with self.assertRaisesRegex(RuntimeError, "malformed snapshot, Java action"):
            smoke.verify_offline_playerdata_force_boundary_action_identity(
                output.replace("position=class_2338{", "position=class_2340{", 1),
                client_output,
                region_force_failure_boundary="region-file",
            )

    def test_offline_playerdata_file_force_failure_withholds_receipts_and_recovers_same_player(self):
        output, client_output = offline_durable_inventory_callback_action_evidence(
            playerdata_file_force_failure=True
        )
        action = smoke.verify_offline_playerdata_force_boundary_action_identity(
            output,
            client_output,
            force_failure=True,
        )
        action = smoke.verify_offline_playerdata_force_before_region_crash(
            output,
            action,
            force_failure=True,
            process_exit_code=0,
        )
        self.assertEqual("playerdata-file-force-failure", action["expectedFaultBoundary"])
        self.assertFalse(action["forcedPlayerDataReadback"])
        self.assertFalse(action["durableReceipt"])
        self.assertFalse(action["packetGateReleased"])
        self.assertEqual(0, action["processExitCode"])
        self.assertEqual(1, action["acceptedActionReceiptCount"])
        self.assertTrue(action["nonDurableActionWorldSnapshotAccepted"])
        self.assertFalse(action["playerDataParticipantReceiptAccepted"])
        self.assertFalse(action["durableWorldCommitReceiptAccepted"])
        self.assertFalse(action["inventoryCallback"]["playerDataFileReadback"]["playerDataReadbackAttempted"])
        self.assertIsNone(action["inventoryCallback"]["playerDataFileReadback"]["playerUuidMatch"])
        self.assertIsNone(action["inventoryCallback"]["playerDataFileReadback"]["inventoryEntries"])
        self.assertFalse(action["inventoryCallback"]["playerDataFileReadback"]["fileForce"])
        self.assertFalse(action["inventoryCallback"]["playerDataFileReadback"]["rustReceiptAccepted"])

        async_failure_marker = (
            f"RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_FAILED_CLOSED sequence="
            f"{action['durableIntent']['sequence']} operation_sequence=1 error=java.io.IOException "
            "message=injected_M3_durability_force_failure_at_playerdata-file durable_receipt=false "
            "packet_gate_released=false server_stop_requested=true\n"
        )
        without_async_failure_marker = output.replace(async_failure_marker, "")
        with self.assertRaisesRegex(RuntimeError, "asynchronous fail-closed server-stop boundary"):
            smoke.verify_offline_playerdata_force_before_region_crash(
                without_async_failure_marker,
                action,
                force_failure=True,
                process_exit_code=0,
            )

        client_report = {
            "status": {"version": {"protocol": 763}},
            "login": {
                "inventoryUpdates": [],
                "playerAction": {
                    "startSequence": 2,
                    "stopSequence": 3,
                    "acknowledgedSequences": [2],
                    "initialBlockUpdates": [
                        {"position": list(POSITION), "stateId": 519},
                    ],
                    "glassUpdateObserved": True,
                    "expectedInitialStateId": 519,
                    "expectedFinalStateId": 0,
                    "finalStateId": None,
                    "postStopBlockUpdates": [],
                    "inventoryUpdates": [],
                    "abruptDisconnect": True,
                    "stopSent": True,
                    "unpairedAbortSent": True,
                    "position": list(POSITION),
                    "packetsObserved": 3,
                },
            },
        }
        action["clientDisconnect"].update(
            smoke.verify_offline_durable_inventory_crash_client_report(client_report, action)
        )

        recovery_output, recovery_client_output, recovery_report = (
            offline_playerdata_force_crash_recovery_evidence(action)
        )
        recovery = smoke.verify_offline_playerdata_force_crash_recovery(
            recovery_output,
            recovery_client_output,
            recovery_report,
            action,
            force_failure=True,
        )
        self.assertEqual("discarded", recovery["durableIntentOutcome"])
        self.assertEqual("canonical", recovery["playerdataRecovery"]["recoverySource"])
        self.assertTrue(recovery["sameWorld"])
        self.assertTrue(recovery["samePlayerUuid"])
        self.assertTrue(recovery["savedGlassReadbackWithoutWrite"])
        self.assertEqual(1, recovery["emptyInventoryPacketsObserved"])

        wrong_inventory = recovery_output.replace(
            "outcome=discarded inventory_state=empty ",
            "outcome=discarded inventory_state=minecraft:diamondx1 ",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "exact authenticated player's empty inventory"):
            smoke.verify_offline_playerdata_force_crash_recovery(
                wrong_inventory,
                recovery_client_output,
                recovery_report,
                action,
                force_failure=True,
            )

        missing_injection = output.replace(
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=playerdata-file\n",
            "",
        )
        with self.assertRaisesRegex(RuntimeError, "every readback receipt, world receipt, and packet release"):
            smoke.verify_offline_playerdata_force_boundary_action_identity(
                missing_injection,
                client_output,
                force_failure=True,
            )
        leaked_readback = output + (
            "\nRS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED sequence=374 operation_sequence=1 "
            f"generation=1 player_uuid={PLAYER_UUID} file_bytes=256 sha256={'d' * 64} "
            "file_force=true directory_force=true exact_readback=true\n"
        )
        with self.assertRaisesRegex(RuntimeError, "every readback receipt, world receipt, and packet release"):
            smoke.verify_offline_playerdata_force_boundary_action_identity(
                leaked_readback,
                client_output,
                force_failure=True,
            )

    def test_offline_durable_action_requires_exact_glass_update_after_forced_baseline(self):
        output, client_output = offline_durable_inventory_callback_action_evidence(
            playerdata_file_force_failure=True
        )
        smoke.verify_offline_playerdata_force_boundary_action_identity(
            output,
            client_output,
            force_failure=True,
        )
        update_line = next(
            line for line in output.splitlines()
            if line.startswith(smoke.PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT)
        )
        prepared_line = next(
            line for line in output.splitlines()
            if line.startswith(smoke.PLAYER_ACTION_BASELINE_PREPARED)
        )
        invalid_evidence = (
            output.replace(update_line + "\n", "", 1),
            output.replace(
                update_line,
                update_line.replace("state_id=519 after_region_readback=true", "state_id=5772 after_region_readback=true"),
                1,
            ),
            output.replace(
                update_line,
                update_line.replace(f"player_uuid={PLAYER_UUID}", f"player_uuid={WORLD_ID}"),
                1,
            ),
            output.replace(
                update_line + "\n" + prepared_line,
                prepared_line + "\n" + update_line,
                1,
            ),
        )
        for invalid in invalid_evidence:
            with self.subTest(invalid=invalid != output):
                with self.assertRaisesRegex(RuntimeError, "Glass client update|identities differ"):
                    smoke.verify_offline_playerdata_force_boundary_action_identity(
                        invalid,
                        client_output,
                        force_failure=True,
                    )

    def test_offline_playerdata_receipt_rejection_is_exact_fail_closed_and_recovers_same_player(self):
        output, client_output = offline_playerdata_receipt_rejection_evidence()
        action = smoke.verify_offline_playerdata_force_boundary_action_identity(
            output,
            client_output,
            receipt_rejection=True,
        )
        action = smoke.verify_offline_playerdata_force_before_region_crash(
            output,
            action,
            receipt_rejection=True,
            process_exit_code=0,
        )
        self.assertEqual("playerdata-readback-receipt-rejection", action["expectedFaultBoundary"])
        self.assertTrue(action["forcedPlayerDataReadback"])
        self.assertFalse(action["playerDataParticipantReceiptAccepted"])
        self.assertFalse(action["durableWorldCommitReceiptAccepted"])
        self.assertFalse(action["packetGateReleased"])
        self.assertEqual("InvalidPlayerDataReadbackReceipt", action["inventoryCallback"]["playerDataFileReadback"]["rustReceiptRejected"])

        recovery_output, recovery_client_output, recovery_report = (
            offline_playerdata_force_crash_recovery_evidence(action)
        )
        recovery = smoke.verify_offline_playerdata_force_crash_recovery(
            recovery_output,
            recovery_client_output,
            recovery_report,
            action,
            receipt_rejection=True,
        )
        self.assertTrue(recovery["sameWorld"])
        self.assertTrue(recovery["samePlayerUuid"])
        self.assertEqual("canonical", recovery["playerdataRecovery"]["recoverySource"])
        self.assertEqual(1, recovery["emptyInventoryPacketsObserved"])

        wrong_sequence = output.replace(
            "received_operation_sequence=2 mutation=operation-sequence",
            "received_operation_sequence=3 mutation=operation-sequence",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "receipt rejection must fail closed"):
            smoke.verify_offline_playerdata_force_boundary_action_identity(
                wrong_sequence,
                client_output,
                receipt_rejection=True,
            )

    def test_region_force_failures_promote_exact_after_image_and_playerdata_on_restart(self):
        for boundary in ("region-file", "region-directory"):
            with self.subTest(boundary=boundary):
                output, client_output = offline_durable_inventory_callback_action_evidence(
                    region_force_failure_boundary=boundary
                )
                wrong_region = re.sub(
                    r"(RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED .*?region_file=)[^ ]+",
                    r"\1r.999.999.mca",
                    output,
                    count=1,
                )
                self.assertNotEqual(output, wrong_region)
                with self.assertRaisesRegex(RuntimeError, "region force failure must occur"):
                    smoke.verify_offline_playerdata_force_boundary_action_identity(
                        wrong_region,
                        client_output,
                        region_force_failure_boundary=boundary,
                    )
                action = smoke.verify_offline_playerdata_force_boundary_action_identity(
                    output,
                    client_output,
                    region_force_failure_boundary=boundary,
                )
                action = smoke.verify_offline_playerdata_force_before_region_crash(
                    output,
                    action,
                    region_force_failure_boundary=boundary,
                    process_exit_code=0,
                )

                self.assertEqual(f"{boundary}-force-failure", action["expectedFaultBoundary"])
                self.assertTrue(action["playerDataParticipantReceiptAccepted"])
                self.assertFalse(action["durableWorldCommitReceiptAccepted"])
                self.assertFalse(action["packetGateReleased"])
                self.assertEqual(boundary == "region-directory", action["regionFileForce"])
                self.assertFalse(action["regionDirectoryForce"])
                self.assertTrue(action["forcedPlayerDataReadback"])

                recovery_output, recovery_client_output, recovery_report = (
                    offline_region_force_failure_recovery_evidence(action)
                )
                recovery = smoke.verify_offline_playerdata_force_crash_recovery(
                    recovery_output,
                    recovery_client_output,
                    recovery_report,
                    action,
                    region_force_failure_boundary=boundary,
                )
                self.assertEqual("promoted", recovery["durableIntentOutcome"])
                self.assertEqual("promoted", recovery["playerdataRecovery"]["outcome"])
                self.assertEqual("canonical", recovery["playerdataRecovery"]["recoverySource"])
                self.assertTrue(recovery["sameWorld"])
                self.assertTrue(recovery["samePlayerUuid"])
                self.assertTrue(recovery["sameClientIdentitySawAirInChunkData"])
                self.assertEqual(2, recovery["diamondInventoryPacketsObserved"])
                self.assertFalse(recovery["savedGlassReadbackWithoutWrite"])

                partial_recovery = recovery_output.replace(
                    f"{smoke.WORLD_COMMIT_RECOVERY_RESOLVED}outcome=promoted",
                    f"{smoke.WORLD_COMMIT_RECOVERY_RESOLVED}outcome=discarded",
                    1,
                )
                with self.assertRaisesRegex(RuntimeError, "promote and force the exact WAL after-image"):
                    smoke.verify_offline_playerdata_force_crash_recovery(
                        partial_recovery,
                        recovery_client_output,
                        recovery_report,
                        action,
                        region_force_failure_boundary=boundary,
                    )

                wrong_inventory = recovery_output.replace(
                    "inventory_state=minecraft:diamondx1",
                    "inventory_state=minecraft:glassx1",
                    1,
                )
                with self.assertRaisesRegex(RuntimeError, "canonical Diamond playerdata"):
                    smoke.verify_offline_playerdata_force_crash_recovery(
                        wrong_inventory,
                        recovery_client_output,
                        recovery_report,
                        action,
                        region_force_failure_boundary=boundary,
                    )

                mixed_inventory = json.loads(json.dumps(recovery_report))
                mixed_inventory["login"]["inventoryUpdates"][1]["itemId"] += 1
                with self.assertRaisesRegex(RuntimeError, "only the exact promoted Diamond inventory"):
                    smoke.verify_offline_playerdata_force_crash_recovery(
                        recovery_output,
                        recovery_client_output,
                        mixed_inventory,
                        action,
                        region_force_failure_boundary=boundary,
                    )

    def test_participant_force_failures_preserve_wal_and_promote_exact_after_image_on_restart(self):
        for boundary in (
            "participant-file",
            "participant-directory",
            "participant-published-directory",
        ):
            with self.subTest(boundary=boundary):
                output, client_output = offline_durable_inventory_callback_action_evidence(
                    participant_force_failure_boundary=boundary
                )
                action = smoke.verify_offline_playerdata_force_boundary_action_identity(
                    output,
                    client_output,
                    participant_force_failure_boundary=boundary,
                )
                action = smoke.verify_offline_playerdata_force_before_region_crash(
                    output,
                    action,
                    participant_force_failure_boundary=boundary,
                    process_exit_code=0,
                )
                self.assertFalse(action["durableWorldCommitReceiptAccepted"])
                self.assertFalse(action["packetGateReleased"])
                self.assertTrue(action["regionFileForce"])
                self.assertTrue(action["regionDirectoryForce"])

                recovery_output, recovery_client_output, recovery_report = (
                    offline_region_force_failure_recovery_evidence(action)
                )
                recovery = smoke.verify_offline_playerdata_force_crash_recovery(
                    recovery_output,
                    recovery_client_output,
                    recovery_report,
                    action,
                    participant_force_failure_boundary=boundary,
                )
                self.assertTrue(recovery["protocol763ChunkDataReadback"]["allObservationsMatched"])
                self.assertTrue(recovery["failedFinalParticipantForceReconciledAfterRestart"])
                if boundary == "participant-published-directory":
                    self.assertEqual("candidate-already-committed", recovery["outcome"])
                    self.assertTrue(recovery["participantCandidatePublishedBeforeFailure"])
                    self.assertTrue(recovery["committedCandidateRestoredWithoutWalPromotion"])
                    self.assertFalse(recovery["participantCanonicalDirectoryForceSucceeded"])
                    reordered_lines = recovery_output.splitlines()
                    readback_index = next(
                        index for index, line in enumerate(reordered_lines)
                        if line.startswith(smoke.PLAYER_ACTION_PERSISTENCE_RELOADED)
                    )
                    readback_line = reordered_lines.pop(readback_index)
                    inventory_index = next(
                        index for index, line in enumerate(reordered_lines)
                        if line.startswith(
                            "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
                        )
                    )
                    reordered_lines.insert(inventory_index, readback_line)
                    reordered_recovery = smoke._verify_published_participant_candidate_recovery(
                        "\n".join(reordered_lines),
                        recovery_client_output,
                        recovery_report,
                        action,
                    )
                    self.assertEqual("candidate-already-committed", reordered_recovery["outcome"])
                    failed_publish_proof = output.replace(
                        "stage=canonical-directory-after-atomic-replace candidate_published=true",
                        "stage=canonical-directory-after-atomic-replace candidate_published=false",
                        1,
                    )
                    with self.assertRaisesRegex(RuntimeError, "withhold readback, world receipt, and packet release"):
                        smoke.verify_offline_playerdata_force_boundary_action_identity(
                            failed_publish_proof,
                            client_output,
                            participant_force_failure_boundary=boundary,
                        )
                    mismatched_candidate = recovery_output.replace(
                        "after=minecraft:air after_state_id=0 checkpoint_present=true",
                        "after=minecraft:stone after_state_id=0 checkpoint_present=true",
                        1,
                    )
                    with self.assertRaisesRegex(RuntimeError, "already-published participant candidate"):
                        smoke._verify_published_participant_candidate_recovery(
                            mismatched_candidate,
                            recovery_client_output,
                            recovery_report,
                            action,
                        )
                else:
                    self.assertEqual("promoted", recovery["outcome"])
                    missing_wal_proof = output.replace(
                        "candidate_wal_cleared=true canonical_wal_preserved=true",
                        "candidate_wal_cleared=true canonical_wal_preserved=false",
                        1,
                    )
                    with self.assertRaisesRegex(RuntimeError, "canonical WAL"):
                        smoke.verify_offline_playerdata_force_boundary_action_identity(
                            missing_wal_proof,
                            client_output,
                            participant_force_failure_boundary=boundary,
                        )

                    discarded = recovery_output.replace(
                        f"{smoke.WORLD_COMMIT_INTENT_RECOVERED}outcome=promoted",
                        f"{smoke.WORLD_COMMIT_INTENT_RECOVERED}outcome=discarded",
                        1,
                    )
                    with self.assertRaisesRegex(RuntimeError, "promote and force the exact WAL after-image"):
                        smoke.verify_offline_playerdata_force_crash_recovery(
                            discarded,
                            recovery_client_output,
                            recovery_report,
                            action,
                            participant_force_failure_boundary=boundary,
                        )

    def test_participant_force_failure_scope_matches_the_publication_boundary(self):
        before_publication = smoke.participant_force_failure_scope("participant-file")
        directory_before_publication = smoke.participant_force_failure_scope("participant-directory")
        after_publication = smoke.participant_force_failure_scope("participant-published-directory")

        self.assertIn("before canonical publication", before_publication)
        self.assertIn("WAL was promoted", before_publication)
        self.assertIn("before canonical publication", directory_before_publication)
        self.assertIn("WAL was promoted", directory_before_publication)
        self.assertIn("already-committed candidate without WAL promotion", after_publication)
        self.assertNotIn("WAL was promoted", after_publication)
        with self.assertRaisesRegex(ValueError, "exact supported boundary"):
            smoke.participant_force_failure_scope("unknown")

    def test_participant_force_failure_profile_records_exact_source_revision(self):
        repository = Path("/repo")
        args = SimpleNamespace(player_durable_inventory_callback_participant_force_failure_and_reload=True)
        source_revision = {"commit": "a" * 40, "tree": "b" * 40, "workingTreeClean": True}

        with mock.patch.object(smoke, "verified_source_revision", return_value=source_revision) as verify:
            self.assertEqual(source_revision, smoke.source_revision_for_profile(repository, args))

        verify.assert_called_once_with(repository)

    def test_offline_player_close_waits_for_receipt_gate_before_retiring_the_session(self):
        output, client_output = offline_playerdata_close_deferral_evidence()
        action = smoke.verify_offline_playerdata_close_deferral_action_identity(
            output,
            client_output,
        )
        self.assertTrue(action["closeDeferral"]["requestedWhileReadbackPending"])
        self.assertTrue(action["closeDeferral"]["completedAfterDurableReceipt"])
        self.assertTrue(action["closeDeferral"]["worldSaveDeferred"])
        self.assertTrue(action["closeDeferral"]["tickDeferredForDurableIo"])
        self.assertEqual(5000, action["closeDeferral"]["delayMillis"])
        self.assertGreaterEqual(action["closeDeferral"]["elapsedMillis"], 5000)
        self.assertEqual(19, action["inventoryCallback"]["expectedInventoryPacketId"])
        self.assertEqual(977, action["inventoryCallback"]["expectedInventoryItemId"])

        deferred_line = next(
            line for line in output.splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_CLOSE_DEFERRED_FOR_DURABLE_COMMIT ")
        )
        with self.assertRaisesRegex(RuntimeError, "exactly one deferred Java close; got 2"):
            smoke.verify_offline_playerdata_close_deferral_action_identity(
                output + deferred_line + "\n",
                client_output,
            )

        client_report = {
            "status": {"version": {"protocol": 763}},
            "login": {
                "inventoryUpdates": [],
                "playerAction": {
                    "startSequence": 2,
                    "stopSequence": 3,
                    "acknowledgedSequences": [2],
                    "initialBlockUpdates": [
                        {"position": list(POSITION), "stateId": 519},
                    ],
                    "glassUpdateObserved": True,
                    "expectedInitialStateId": 519,
                    "expectedFinalStateId": 0,
                    "finalStateId": None,
                    "postStopBlockUpdates": [],
                    "inventoryUpdates": [],
                    "abruptDisconnect": True,
                    "clientInitiatedDisconnect": True,
                    "stopSent": True,
                    "unpairedAbortSent": True,
                    "position": list(POSITION),
                    "packetsObserved": 3,
                },
            },
        }
        action["clientDisconnect"].update(
            smoke.verify_offline_durable_inventory_crash_client_report(
                client_report,
                action,
                client_initiated_disconnect=True,
            )
        )
        self.assertTrue(action["clientDisconnect"]["clientInitiated"])
        self.assertEqual([2], action["clientDisconnect"]["acknowledgedSequences"])

        lines = output.splitlines()
        deferred_index = next(
            index for index, line in enumerate(lines)
            if line.startswith("RS_FABRIC_M3_PLAYER_CLOSE_DEFERRED_FOR_DURABLE_COMMIT ")
        )
        delay_completed_index = next(
            index for index, line in enumerate(lines)
            if line.startswith("RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED ")
        )
        lines[deferred_index], lines[delay_completed_index] = lines[delay_completed_index], lines[deferred_index]
        with self.assertRaisesRegex(RuntimeError, "player close did not remain deferred"):
            smoke.verify_offline_playerdata_close_deferral_action_identity(
                "\n".join(lines) + "\n",
                client_output,
            )


    def test_close_that_overtakes_the_durable_intent_is_verified_only_in_its_own_mode(self) -> None:
        verify = smoke.verify_offline_playerdata_close_deferral_action_identity
        output, client_output = offline_playerdata_close_deferral_evidence()
        closed = "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED "
        deferred = "RS_FABRIC_M3_PLAYER_CLOSE_DEFERRED_FOR_DURABLE_COMMIT "
        started = "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_STARTED "
        armed = smoke.PLAYER_ACTION_DURABILITY_GATE_ARMED
        rows: list[str] = output.splitlines()

        def take(marker: str) -> str:
            return rows.pop(next(index for index, row in enumerate(rows) if marker in row))

        def put(row: str, before: str) -> None:
            rows.insert(next(index for index, other in enumerate(rows) if before in other), row)

        # The window's real order: close, gate, readback deferrals, Java deferral, playerdata force.
        close_row, deferred_row, started_row = take(closed), take(deferred), take(started)
        put(close_row, armed)
        put(deferred_row, "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED ")
        put(started_row, "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED ")
        overtaking = "\n".join(rows) + "\n"

        action = verify(overtaking, client_output, close_before_gate=True)
        self.assertTrue(action["closeDeferral"]["requestedBeforeDurableGate"])
        self.assertFalse(action["closeDeferral"]["requestedWhileReadbackPending"])
        for name, evidence, before_gate in (
            ("overtaking close in the default mode", overtaking, False),
            ("late close in the before-gate mode", output, True),
        ):
            with self.subTest(name), self.assertRaisesRegex(RuntimeError, "did not remain deferred"):
                verify(evidence, client_output, close_before_gate=before_gate)

        armed_row = next(row for row in overtaking.splitlines() if armed in row)
        other_gate = re.sub(r"generation=\d+", "generation=99", armed_row)
        for name, mutated, message in (
            ("no armed gate", overtaking.replace(armed_row + "\n", ""), "armed durable gate"),
            ("another session's gate", overtaking.replace(armed_row, other_gate), "one session identity"),
        ):
            self.assertNotEqual(overtaking, mutated, name)
            with self.subTest(name), self.assertRaisesRegex(RuntimeError, message):
                verify(mutated, client_output, close_before_gate=True)

    def test_vanilla_playerdata_backup_crash_correlates_exact_backup_rename_boundary(self):
        output, _, client_report, _ = durable_inventory_callback_action_evidence(
            vanilla_playerdata_backup_crash=True
        )
        auth = smoke.verify_online_authenticated_player_session(
            output,
            client_report,
            player_action=True,
            durable_player_action=True,
            durable_inventory_callback_player_action=True,
            playerdata_after_vanilla_backup_crash=True,
        )
        action = smoke.verify_online_authenticated_player_action(
            output,
            client_report,
            auth,
            durable=True,
            inventory_callback=True,
            durable_inventory_callback=True,
            vanilla_playerdata_backup_crash=True,
        )

        self.assertFalse(action["durableReceipt"])
        self.assertFalse(action["forcedPlayerDataReadback"])
        self.assertFalse(action["regionFileForce"])
        self.assertEqual(
            "vanilla-playerdata-dat-to-dat_old-before-temp-install",
            action["expectedFaultBoundary"],
        )
        self.assertTrue(action["playerDataFinalMissingAtHalt"])
        self.assertTrue(action["vanillaBackupPresentAtHalt"])
        self.assertTrue(action["callbackTemporaryFileExactAndBounded"])

        reload_output, reload_client_report = online_saved_air_reload_evidence(
            world_name=action["worldName"],
            block="minecraft:glass",
            state_id=519,
            view_match=False,
            profile="OnlineVerifySavedGlass",
            recovery_action=action,
        )
        recovery = smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
            reload_output,
            reload_client_report,
            previous_action=action,
            previous_player_identity=auth["playerIdentity"],
        )
        playerdata_recovery = recovery["durableIntentRecovery"]["playerdataRecovery"]
        self.assertEqual("vanilla-backup", playerdata_recovery["recoverySource"])
        self.assertEqual(f"{PLAYER_UUID}.dat_old", playerdata_recovery["recoverySourceFile"])
        self.assertTrue(playerdata_recovery["sameAuthenticatedPlayer"])
        self.assertTrue(playerdata_recovery["exactReadback"])

        recovery_source_line = next(
            line
            for line in reload_output.splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE ")
        )
        missing_source = reload_output.replace(recovery_source_line + "\n", "", 1)
        with self.assertRaisesRegex(RuntimeError, "canonical or vanilla backup source"):
            smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
                missing_source,
                reload_client_report,
                previous_action=action,
                previous_player_identity=auth["playerIdentity"],
            )
        wrong_source = reload_output.replace(
            "source=vanilla-backup file=" + f"{PLAYER_UUID}.dat_old",
            "source=canonical file=" + f"{PLAYER_UUID}.dat",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "canonical or vanilla backup source"):
            smoke.verify_online_authenticated_saved_glass_after_callback_fault_reload(
                wrong_source,
                reload_client_report,
                previous_action=action,
                previous_player_identity=auth["playerIdentity"],
            )

        short_crash_action = dict(client_report)
        short_crash_action["playerAction"] = {
            **client_report["playerAction"],
            "holdSeconds": smoke.ONLINE_DURABLE_INVENTORY_CALLBACK_ACTION_HOLD_SECONDS,
        }
        with self.assertRaisesRegex(RuntimeError, "Prism identity, Rust snapshot/receipt"):
            smoke.verify_online_authenticated_player_action(
                output,
                short_crash_action,
                auth,
                durable=True,
                inventory_callback=True,
                durable_inventory_callback=True,
                playerdata_force_crash=True,
            )

        prematurely_accepted_action = output + "\n" + smoke.PLAYER_ACTION_RECEIPTS_ACCEPTED
        with self.assertRaisesRegex(RuntimeError, "Rust receipt/completion counts"):
            smoke.verify_online_authenticated_player_action(
                prematurely_accepted_action,
                client_report,
                auth,
                durable=True,
                inventory_callback=True,
                durable_inventory_callback=True,
                playerdata_force_crash=True,
            )

    def test_online_inventory_callback_scope_separates_machine_and_human_visual_review(self):
        self.assertIn(
            "does not encode human visual review",
            smoke.ONLINE_INVENTORY_CALLBACK_SCOPE,
        )
        self.assertIn(
            "automated visual verdict remains unverified",
            smoke.ONLINE_INVENTORY_CALLBACK_SCOPE,
        )
        self.assertNotIn(
            "remains subject to visual review",
            smoke.ONLINE_INVENTORY_CALLBACK_SCOPE,
        )

    def test_online_action_captures_after_projection_before_final_receipt_acceptance(self):
        marker = smoke.online_player_action_capture_marker()

        self.assertEqual(smoke.PLAYER_ACTION_WORLD_CHANGE, marker)
        self.assertNotEqual(smoke.PLAYER_ACTION_RECEIPTS_ACCEPTED, marker)

    def test_online_durable_action_keeps_client_connected_until_gate_release(self):
        marker = smoke.online_player_action_capture_marker(durable=True)

        self.assertEqual(smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED, marker)
        self.assertNotEqual(smoke.PLAYER_ACTION_WORLD_CHANGE, marker)

    def test_unknown_world_callback_handoff_uses_bounded_single_action_hold(self):
        runtime_output, client_output, client_report, auth = durable_action_evidence()
        self.assertEqual(0.45, smoke.ONLINE_UNKNOWN_WORLD_CALLBACK_ACTION_HOLD_SECONDS)
        client_report["playerAction"]["holdSeconds"] = (
            smoke.ONLINE_UNKNOWN_WORLD_CALLBACK_ACTION_HOLD_SECONDS
        )

        action = smoke.verify_online_authenticated_player_action(
            runtime_output,
            client_report,
            auth,
            durable=True,
            unknown_world_callback=True,
        )

        self.assertTrue(action["durableReceipt"])
        self.assertEqual([*POSITION], action["position"])
        with self.assertRaisesRegex(RuntimeError, "requires its durable world-action profile"):
            smoke.verify_online_authenticated_player_action(
                runtime_output,
                client_report,
                auth,
                unknown_world_callback=True,
            )

    def test_correlates_two_sequential_actions_each_with_its_own_durable_receipt(self):
        runtime_output, client_output = sequential_durable_action_evidence()
        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            expected_action_count=2,
        )

        self.assertEqual([list(POSITION), [POSITION[0] + 1, POSITION[1], POSITION[2]]], action["positions"])
        self.assertEqual(2, action["acceptedReceiptCount"])
        self.assertTrue(action["sameConnectionSequentialActions"])

        action = smoke.verify_offline_durable_sequential_break(runtime_output, action)

        self.assertTrue(action["durableReceipt"])
        self.assertEqual(2, action["durableCommit"]["durableReceiptCount"])
        self.assertEqual([1, 2], [row["revision"] for row in action["durableCommit"]["durableActions"]])
        self.assertTrue(all(row["gateReleasedAfterReceipt"] for row in action["durableCommit"]["durableActions"]))

    def test_sequential_durable_actions_bind_nether_and_end_region_paths_exactly(self):
        for dimension in ("minecraft:the_nether", "minecraft:the_end"):
            with self.subTest(dimension=dimension):
                runtime_output, client_output = sequential_durable_action_evidence(dimension)
                action = smoke.verify_player_action_identity(
                    runtime_output,
                    client_output,
                    expected_action_count=2,
                    dimension=dimension,
                )
                action = smoke.verify_offline_durable_sequential_break(
                    runtime_output,
                    action,
                    dimension=dimension,
                )
                self.assertEqual(dimension, action["dimension"])
                self.assertTrue(action["durableReceipt"])

                wrong_region = runtime_output.replace(
                    f"/{'DIM-1' if dimension == 'minecraft:the_nether' else 'DIM1'}/region/",
                    "/region/",
                    1,
                )
                with self.assertRaisesRegex(RuntimeError, "native Minecraft dimension region file"):
                    smoke.verify_offline_durable_sequential_break(
                        wrong_region,
                        smoke.verify_player_action_identity(
                            runtime_output,
                            client_output,
                            expected_action_count=2,
                            dimension=dimension,
                        ),
                        dimension=dimension,
                    )

    def test_sequential_durable_action_rejects_each_gate_release_before_its_receipt(self):
        runtime_output, client_output = sequential_durable_action_evidence()
        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            expected_action_count=2,
        )
        action = smoke.verify_offline_durable_sequential_break(runtime_output, action)
        lines = runtime_output.splitlines()
        release_indexes = [
            index
            for index, line in enumerate(lines)
            if line.startswith(smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        ]
        receipt_indexes = [
            index
            for index, line in enumerate(lines)
            if line.startswith(smoke.WORLD_DURABLE_RECEIPT)
        ]
        self.assertEqual(2, len(release_indexes))
        self.assertEqual(2, len(receipt_indexes))

        for action_index in range(2):
            with self.subTest(action=action_index + 1):
                mutated = list(lines)
                released_line = mutated.pop(release_indexes[action_index])
                matching_receipt = action["durableCommit"]["durableActions"][action_index]["durableSequence"]
                receipt_index = next(
                    index
                    for index, line in enumerate(mutated)
                    if line.startswith(smoke.WORLD_DURABLE_RECEIPT)
                    and re.search(rf"\bsequence={matching_receipt}\b", line)
                )
                mutated.insert(receipt_index, released_line)
                with self.assertRaisesRegex(
                    RuntimeError,
                    f"durable action {action_index + 1} released its client gate before its exact receipt",
                ):
                    smoke.verify_offline_durable_sequential_break("\n".join(mutated), action)

    def test_sequential_durable_action_rejects_second_intent_before_first_gate_release(self):
        runtime_output, client_output = sequential_durable_action_evidence()
        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            expected_action_count=2,
        )
        lines = runtime_output.splitlines()
        intent_indexes = [
            index
            for index, line in enumerate(lines)
            if line.startswith(smoke.PLAYER_ACTION_DURABLE_INTENT)
        ]
        self.assertEqual(2, len(intent_indexes))
        second_intent = lines.pop(intent_indexes[1])
        first_release_index = next(
            index
            for index, line in enumerate(lines)
            if line.startswith(smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED)
        )
        lines.insert(first_release_index, second_intent)

        with self.assertRaisesRegex(
            RuntimeError,
            "the second block action started before the first durable gate was released",
        ):
            smoke.verify_offline_durable_sequential_break("\n".join(lines), action)

    def test_sequential_action_identity_rejects_wrong_second_receipt_position(self):
        runtime_output, client_output = sequential_durable_action_evidence()
        second = (POSITION[0] + 1, POSITION[1], POSITION[2])
        runtime_output = runtime_output.replace(
            f"position={second[0]},{second[1]},{second[2]} block=minecraft:air state_id=0 action_receipt=",
            f"position={second[0] + 1},{second[1]},{second[2]} block=minecraft:air state_id=0 action_receipt=",
            1,
        )

        with self.assertRaisesRegex(RuntimeError, "Java commit, Rust receipt, session, and real client action diverged"):
            smoke.verify_player_action_identity(
                runtime_output,
                client_output,
                expected_action_count=2,
            )

    def test_sequential_action_identity_requires_the_reported_abort_handoff_state(self):
        runtime_output, client_output = sequential_durable_action_evidence()
        malformed_client_output = client_output.replace(
            "acknowledged_abort_handoff=False ",
            "",
            1,
        )

        with self.assertRaisesRegex(RuntimeError, "malformed snapshot, commit, or client record"):
            smoke.verify_player_action_identity(
                runtime_output,
                malformed_client_output,
                expected_action_count=2,
            )

    def test_sequential_durable_recovery_requires_exact_two_cell_checkpoint_and_client_chunk_data(self):
        runtime_output, client_output = sequential_durable_action_evidence()
        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            expected_action_count=2,
        )
        action = smoke.verify_offline_durable_sequential_break(runtime_output, action)
        second = [POSITION[0] + 1, POSITION[1], POSITION[2]]
        recovery_output = "\n".join(
            (
                f"{smoke.WORLD_READY} world_id={WORLD_ID} level=action-world "
                "marker_prepared=false marker_registered=false owner=java",
                "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
                "authority=one-leased-world owner=java transport=Rust "
                "profile=offline-sequential-two-cell-durable-recovery",
                "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED revision=2 cells=2 bytes=128 complete=true",
                f"RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED world_id={WORLD_ID} sequence=375 revision=2 "
                f"dimension=minecraft:overworld position={second[0]},{second[1]},{second[2]} "
                "after=minecraft:air after_state_id=0 checkpoint_present=true digest=" + "2" * 64,
                f"{smoke.PLAYER_ACTION_PERSISTENCE_RELOADED}position=BlockPos{{x={POSITION[0]}, "
                f"y={POSITION[1]}, z={POSITION[2]}}} block=minecraft:air state_id=0 loaded=true "
                f"write=false view_match=false exact_player=true player_uuid={PLAYER_UUID}",
                "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_RELOADED "
                f"position=BlockPos{{x={second[0]}, y={second[1]}, z={second[2]}}} "
                f"block=minecraft:air state_id=0 loaded=true write=false view_match=true exact_player=true "
                f"player_uuid={PLAYER_UUID}",
            )
        )
        chunk_states = [
            {"position": second, "stateId": 0},
            {"position": list(POSITION), "stateId": 0},
        ]

        result = smoke.verify_offline_durable_sequential_break_recovery(
            recovery_output,
            action,
            chunk_states,
        )

        self.assertEqual(2, result["checkpointCellCount"])
        self.assertEqual([list(POSITION), second], [row["position"] for row in result["protocol763ChunkDataReadback"]])
        wrong_view_match = recovery_output.replace(
            "block=minecraft:air state_id=0 loaded=true write=false view_match=false exact_player=true",
            "block=minecraft:air state_id=0 loaded=true write=false view_match=true exact_player=true",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "read both saved Air states"):
            smoke.verify_offline_durable_sequential_break_recovery(
                wrong_view_match,
                action,
                chunk_states,
            )
        with self.assertRaisesRegex(RuntimeError, "both prior durable receipts and both client chunk readbacks"):
            smoke.verify_offline_durable_sequential_break_recovery(recovery_output, action, chunk_states[:1])

    def test_sequential_durable_recovery_restores_the_exact_nether_or_end_cells(self):
        second = [POSITION[0] + 1, POSITION[1], POSITION[2]]
        for dimension in ("minecraft:the_nether", "minecraft:the_end"):
            with self.subTest(dimension=dimension):
                runtime_output, client_output = sequential_durable_action_evidence(dimension)
                action = smoke.verify_player_action_identity(
                    runtime_output,
                    client_output,
                    expected_action_count=2,
                    dimension=dimension,
                )
                action = smoke.verify_offline_durable_sequential_break(
                    runtime_output,
                    action,
                    dimension=dimension,
                )
                recovery_output = "\n".join(
                    (
                        f"{smoke.WORLD_READY} world_id={WORLD_ID} level=action-world "
                        "marker_prepared=false marker_registered=false owner=java",
                        "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
                        "authority=one-leased-world owner=java transport=Rust "
                        "profile=offline-sequential-two-cell-durable-recovery",
                        "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED "
                        "revision=2 cells=2 bytes=128 complete=true",
                        f"RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED world_id={WORLD_ID} "
                        f"sequence=375 revision=2 dimension={dimension} "
                        f"position={second[0]},{second[1]},{second[2]} after=minecraft:air "
                        "after_state_id=0 checkpoint_present=true digest=" + "2" * 64,
                        f"RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_BOUND dimension={dimension} "
                        "exact_server_world=true exact_player=true rust_session_retained=true test_profile=true",
                        f"{smoke.PLAYER_ACTION_PERSISTENCE_RELOADED}position=BlockPos{{x={POSITION[0]}, "
                        f"y={POSITION[1]}, z={POSITION[2]}}} block=minecraft:air state_id=0 loaded=true "
                        f"write=false view_match=false exact_player=true player_uuid={PLAYER_UUID}",
                        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_RELOADED "
                        f"position=BlockPos{{x={second[0]}, y={second[1]}, z={second[2]}}} "
                        "block=minecraft:air state_id=0 loaded=true write=false view_match=true "
                        f"exact_player=true player_uuid={PLAYER_UUID}",
                    )
                )
                result = smoke.verify_offline_durable_sequential_break_recovery(
                    recovery_output,
                    action,
                    [
                        {"position": second, "stateId": 0},
                        {"position": list(POSITION), "stateId": 0},
                    ],
                )
                self.assertEqual(dimension, result["dimension"])

                wrong_dimension = recovery_output.replace(
                    f"dimension={dimension} position={second[0]}",
                    f"dimension=minecraft:overworld position={second[0]}",
                    1,
                )
                with self.assertRaisesRegex(RuntimeError, "same-world recovery"):
                    smoke.verify_offline_durable_sequential_break_recovery(
                        wrong_dimension,
                        action,
                        [
                            {"position": second, "stateId": 0},
                            {"position": list(POSITION), "stateId": 0},
                        ],
                    )




    def test_late_callback_registration_fails_closed_before_untracked_world_write(self):
        runtime_output, client_output, client_report = late_callback_write_fence_evidence()

        action = smoke.verify_late_callback_write_fence_action(
            runtime_output,
            client_output,
            client_report,
        )

        self.assertEqual(0, action["acceptedReceiptCount"])
        self.assertTrue(action["durableIntentPersisted"])
        self.assertFalse(action["worldMutationReceiptIssued"])
        self.assertTrue(action["callbackWriteTargetWasUntracked"])
        self.assertTrue(action["callbackSetterRejectedWithoutMutation"])
        self.assertTrue(action["playerBreakScopeDeniedWrite"])
        self.assertEqual(
            [POSITION[0] + 2, POSITION[1], POSITION[2]],
            action["callbackWriteTarget"],
        )

    def test_late_callback_write_fence_rejects_wrong_scope_receipt_or_protocol(self):
        runtime_output, client_output, client_report = late_callback_write_fence_evidence()

        with self.assertRaisesRegex(RuntimeError, "late callback registration did not prove"):
            smoke.verify_late_callback_write_fence_action(
                runtime_output.replace(
                    "tracked_cell=false player_break_scope=true",
                    "tracked_cell=false player_break_scope=false",
                    1,
                ),
                client_output,
                client_report,
            )

        with self.assertRaisesRegex(RuntimeError, "late callback registration did not prove"):
            smoke.verify_late_callback_write_fence_action(
                runtime_output + "\n" + smoke.PLAYER_ACTION_DURABLE_RECEIPT_MARKERS[0],
                client_output,
                client_report,
            )

        mismatched_intent = runtime_output.replace(
            f"action_idempotency_key={ACTION_IDEMPOTENCY_KEY}",
            f"action_idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY}",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "late callback registration did not prove"):
            smoke.verify_late_callback_write_fence_action(
                mismatched_intent,
                client_output,
                client_report,
            )

        wrong_protocol = json.loads(json.dumps(client_report))
        wrong_protocol["status"]["version"]["protocol"] = 762
        with self.assertRaisesRegex(RuntimeError, "late callback registration did not prove"):
            smoke.verify_late_callback_write_fence_action(runtime_output, client_output, wrong_protocol)

    def test_player_break_callback_interest_routes_second_action_through_version_four_java_fallback(self):
        runtime_output, client_output, client_report = player_break_callback_fallback_evidence()

        action = smoke.verify_player_break_callback_fallback(
            runtime_output,
            client_output,
            client_report,
        )

        self.assertEqual("player-block-break-callback-interest", action["javaFallbackReason"])
        self.assertEqual(["v1:", "v4:"], [receipt[:3] for receipt in action["worldReceipts"]])
        self.assertTrue(action["callbackInterest"]["registeredAfterFirstRustAction"])
        self.assertTrue(action["callbackInterest"]["selectedBeforeSecondActionStart"])
        self.assertTrue(action["callbackWorldWrites"]["bothWritesOutsidePendingRustMutation"])
        self.assertTrue(action["callbackWorldWrites"]["sameConnectionLiveClientObserved"])
        self.assertEqual(
            2091,
            action["callbackWorldWrites"]["previouslyRustOwnedCell"]["liveProtocol763Updates"][-1]["stateId"],
        )
        self.assertEqual(
            2091,
            action["callbackWorldWrites"]["javaOwnedCell"]["liveProtocol763Updates"][-1]["stateId"],
        )
        self.assertEqual(
            [POSITION[0], POSITION[1], POSITION[2] + 1],
            action["callbackWorldWrites"]["javaOwnedCell"]["position"],
        )
        self.assertTrue(action["durableCommit"]["javaFallbackTransferredWorldToJava"])

    def test_player_break_callback_registered_between_start_and_stop_cancels_exact_rust_start(self):
        runtime_output, client_output, client_report = player_break_callback_fallback_replan_evidence()

        action = smoke.verify_player_break_callback_fallback(
            runtime_output,
            client_output,
            client_report,
            replanned=True,
        )

        self.assertEqual("player-block-break-callback-interest", action["javaFallbackReason"])
        self.assertEqual(["v1:", "v4:"], [receipt[:3] for receipt in action["worldReceipts"]])
        self.assertTrue(action["callbackInterest"]["registeredAfterFirstRustAction"])
        self.assertFalse(action["callbackInterest"]["selectedBeforeSecondActionStart"])
        self.assertTrue(action["callbackInterest"]["registeredDuringSecondActionStartStop"])
        self.assertTrue(action["callbackInterest"]["rustStartCancelledBeforeWorldCommit"])
        self.assertTrue(action["callbackWorldWrites"]["bothWritesOutsidePendingRustMutation"])
        self.assertTrue(action["callbackWorldWrites"]["sameConnectionLiveClientObserved"])
        self.assertTrue(action["durableCommit"]["javaFallbackTransferredWorldToJava"])

    def test_player_break_callback_fallback_requires_live_client_observation_of_both_callback_writes(self):
        runtime_output, client_output, client_report = player_break_callback_fallback_replan_evidence()

        missing_callback_update = json.loads(json.dumps(client_report))
        missing_callback_update["login"]["playerActions"][1]["postStopObservedBlockUpdates"] = [
            update
            for update in missing_callback_update["login"]["playerActions"][1]["postStopObservedBlockUpdates"]
            if update["position"] != list(POSITION)
        ]
        with self.assertRaisesRegex(RuntimeError, "same-connection Protocol 763 client did not observe"):
            smoke.verify_player_break_callback_fallback(
                runtime_output,
                client_output,
                missing_callback_update,
                replanned=True,
            )

        wrong_callback_state = json.loads(json.dumps(client_report))
        wrong_callback_state["login"]["playerActions"][1]["postStopObservedBlockUpdates"][0]["stateId"] = 0
        with self.assertRaisesRegex(RuntimeError, "same-connection Protocol 763 client did not observe"):
            smoke.verify_player_break_callback_fallback(
                runtime_output,
                client_output,
                wrong_callback_state,
                replanned=True,
            )

    def test_player_break_callback_replan_rejects_registration_outside_start_stop_window(self):
        runtime_output, client_output, client_report = player_break_callback_fallback_replan_evidence()
        registration_before_start = move_marker_after(
            runtime_output,
            "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_TEST_REGISTERED ",
            "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_FIRST_ACTION_COMMITTED ",
        )

        with self.assertRaisesRegex(RuntimeError, "not registered during the exact pending START/STOP window"):
            smoke.verify_player_break_callback_fallback(
                registration_before_start,
                client_output,
                client_report,
                replanned=True,
            )

        mismatched_start = runtime_output.replace(
            "start_packet_sequence=5 stop_packet_sequence=6",
            "start_packet_sequence=4 stop_packet_sequence=6",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "did not match its exact action and callback receipt identities"):
            smoke.verify_player_break_callback_fallback(
                mismatched_start,
                client_output,
                client_report,
                replanned=True,
            )

        legacy_fallback_enabled_early = runtime_output.replace(
            "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_PROBE_MOD_LOADED enabled=false",
            "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_PROBE_MOD_LOADED enabled=true",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "wrong registration mode"):
            smoke.verify_player_break_callback_fallback(
                legacy_fallback_enabled_early,
                client_output,
                client_report,
                replanned=True,
            )

    def test_player_break_callback_fallback_rejects_late_interest_failed_writes_and_client_failure(self):
        runtime_output, client_output, client_report = player_break_callback_fallback_evidence()
        late_registration = runtime_output.splitlines()
        interest_index = next(
            index
            for index, line in enumerate(late_registration)
            if line.startswith("RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED event=AFTER ")
        )
        interest_log = late_registration.pop(interest_index)
        registration_index = next(
            index
            for index, line in enumerate(late_registration)
            if line.startswith("RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_TEST_REGISTERED_AFTER_RUST_ACTION ")
        )
        registration_log = late_registration.pop(registration_index)
        second_authorization_index = next(
            index
            for index, line in enumerate(late_registration)
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED ") and "operation_sequence=2 " in line
        )
        late_registration[second_authorization_index + 1 : second_authorization_index + 1] = [
            interest_log,
            registration_log,
        ]

        with self.assertRaisesRegex(RuntimeError, "Fabric callback interest was not observed after the first receipt"):
            smoke.verify_player_break_callback_fallback(
                "\n".join(late_registration),
                client_output,
                client_report,
            )

        with self.assertRaisesRegex(RuntimeError, "did not match its exact action and callback receipt identities"):
            smoke.verify_player_break_callback_fallback(
                runtime_output.replace("tracked_setter_result=true", "tracked_setter_result=false", 1),
                client_output,
                client_report,
            )

        failed_client = json.loads(json.dumps(client_report))
        failed_client["login"]["playerActions"][1]["handoffFailureDisconnect"] = True
        with self.assertRaisesRegex(RuntimeError, "two successful same-connection block breaks"):
            smoke.verify_player_break_callback_fallback(runtime_output, client_output, failed_client)

        wrong_protocol_client = json.loads(json.dumps(client_report))
        wrong_protocol_client["status"]["version"]["protocol"] = 762
        with self.assertRaisesRegex(RuntimeError, "two successful same-connection block breaks"):
            smoke.verify_player_break_callback_fallback(
                runtime_output,
                client_output,
                wrong_protocol_client,
            )

    def test_player_break_callback_fallback_recovery_preserves_rust_and_java_owned_callback_writes(self):
        runtime_output, client_output, client_report = player_break_callback_fallback_evidence()
        action = smoke.verify_player_break_callback_fallback(runtime_output, client_output, client_report)
        first, second = action["positions"]
        java_owned = action["callbackWorldWrites"]["javaOwnedCell"]["position"]
        recovery_output = "\n".join(
            (
                f"{smoke.WORLD_READY} world_id={WORLD_ID} level=action-world "
                "marker_prepared=false marker_registered=false owner=java",
                f"{smoke.SESSION_COMPLETE} generation=1 uuid={PLAYER_UUID} username=M3Installed "
                "rust_packets_to_java=80 java_packets_to_rust=40 java_outbound_bytes=1600 "
                "rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=2 "
                "revision_baseline_restored=true rust_cells_restored=false "
                "rust_map_invalidated=true live_receipt_match_required=false",
                "RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED "
                f"world_id={WORLD_ID} sequence=375 revision=2 dimension=minecraft:overworld "
                f"position={second[0]},{second[1]},{second[2]} after=minecraft:air after_state_id=0 "
                "checkpoint_present=false baseline_route=java-owner-revision digest=" + "2" * 64,
                f"{smoke.PLAYER_ACTION_PERSISTENCE_RELOADED}"
                f"position=BlockPos{{x={second[0]}, y={second[1]}, z={second[2]}}} "
                "block=minecraft:air state_id=0 loaded=true write=false view_match=false "
                f"exact_player=true player_uuid={PLAYER_UUID}",
                "All dimensions are saved",
            )
        )
        chunk_states = [
            {"position": second, "stateId": 0},
            {"position": java_owned, "stateId": 2091},
            {"position": first, "stateId": 2091},
        ]

        result = smoke.verify_player_break_callback_fallback_recovery(
            recovery_output,
            action_evidence=action,
            chunk_states=chunk_states,
            same_world=True,
            same_player_identity=True,
        )

        self.assertTrue(result["callbackWritesSurvivedReload"])
        self.assertTrue(result["rustCheckpointEmpty"])
        self.assertEqual(
            {tuple(first), tuple(second), tuple(java_owned)},
            {tuple(item["position"]) for item in result["protocol763ChunkDataReadback"]},
        )
        wrong_chunk_states = [
            {**item, "stateId": 0} if item["position"] == java_owned else item
            for item in chunk_states
        ]
        with self.assertRaisesRegex(RuntimeError, "did not retain the Rust-owned and Java-owned callback writes"):
            smoke.verify_player_break_callback_fallback_recovery(
                recovery_output,
                action_evidence=action,
                chunk_states=wrong_chunk_states,
                same_world=True,
                same_player_identity=True,
            )

    def test_correlates_distinct_snapshot_and_action_keys_on_intermediary_block_pos(self):
        runtime_output, client_output = action_evidence()

        result = smoke.verify_player_action_identity(runtime_output, client_output)

        self.assertEqual(WORLD_ID, result["worldId"])
        self.assertEqual("action-world", result["worldName"])
        self.assertEqual(SNAPSHOT_IDEMPOTENCY_KEY, result["snapshotIdempotencyKey"])
        self.assertEqual(PLAYER_UUID, result["playerUuid"])
        self.assertEqual(list(POSITION), result["position"])
        self.assertEqual(
            f"v1:1:{ACTION_IDEMPOTENCY_KEY}:2:3:minecraft:glass:519",
            result["worldReceipt"],
        )

    def test_rejects_a_client_action_sequence_or_before_state_mismatch(self):
        runtime_output, client_output = action_evidence(client_ack_sequences="2,4")
        with self.assertRaisesRegex(RuntimeError, "do not share one world/player/action identity"):
            smoke.verify_player_action_identity(runtime_output, client_output)

    def test_correlates_same_player_reconnect_with_live_air_readback(self):
        runtime_output, client_output = action_evidence()
        runtime_output += "\n" + "\n".join(
            (
                f"{smoke.SESSION_COMPLETE} generation=2 uuid={PLAYER_UUID} username=M3Installed "
                "rust_packets_to_java=0 java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_PLAYER_INTERACTION_TARGET_RETAINED "
                f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
                f"block=minecraft:air state_id=0 loaded=true write=false exact_player=true player_uuid={PLAYER_UUID}",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1 uuid={PLAYER_UUID} username=M3Installed "
                "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=2 uuid={PLAYER_UUID} username=M3Installed "
                "rust_packets_to_java=0 java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session rust_grants=375 java_acks=375 failure=None",
                "RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 session_limit=2 generations=1,2 rust_grants=375 java_acks=375 failure=None",
            )
        )
        reconnect_client_output = (
            "LOGIN_AND_CHUNKS_OK login_success=1 game_join=1 chunk_data=49\n"
            f"BLOCK_UPDATE_RECEIVED position=({POSITION[0]}, {POSITION[1]}, {POSITION[2]}) "
            "packet_id=11 state_id=0 observations=1 packet_ids=11 state_ids=0\n"
            "M3_CLIENT_HOLD_OPEN_COMPLETE seconds=2\n"
        )

        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            expected_completed_sessions=2,
        )
        reconnect = smoke.verify_same_player_reconnect(
            runtime_output,
            reconnect_client_output,
            player_uuid=PLAYER_UUID,
            position=POSITION,
        )

        self.assertEqual([1, 2], action["sessionGenerations"])
        self.assertEqual(2, action["completedSessions"])
        self.assertEqual(PLAYER_UUID, reconnect["samePlayerUuid"])
        self.assertEqual([1, 2], reconnect["generations"])
        self.assertTrue(reconnect["serverRetainedAirWithoutWrite"])
        self.assertTrue(reconnect["secondSessionPerformedNoBlockAction"])
        self.assertEqual(375, reconnect["rustGrants"])

    def test_rejects_reconnect_that_does_not_observe_the_prior_air_state(self):
        runtime_output, _ = action_evidence()
        runtime_output += "\n" + "\n".join(
            (
                f"{smoke.SESSION_COMPLETE} generation=2 uuid={PLAYER_UUID} username=M3Installed "
                "rust_packets_to_java=0 java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_PLAYER_INTERACTION_TARGET_RETAINED "
                f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
                f"block=minecraft:air state_id=0 loaded=true write=false exact_player=true player_uuid={PLAYER_UUID}",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1 uuid={PLAYER_UUID} username=M3Installed "
                "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=2 uuid={PLAYER_UUID} username=M3Installed "
                "rust_packets_to_java=0 java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session rust_grants=375 java_acks=375 failure=None",
                "RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 session_limit=2 generations=1,2 rust_grants=375 java_acks=375 failure=None",
            )
        )
        reconnect_client_output = "LOGIN_AND_CHUNKS_OK\nM3_CLIENT_HOLD_OPEN_COMPLETE seconds=2\n"

        with self.assertRaisesRegex(RuntimeError, "did not observe the prior Air state"):
            smoke.verify_same_player_reconnect(
                runtime_output,
                reconnect_client_output,
                player_uuid=PLAYER_UUID,
                position=POSITION,
            )

    def test_rejects_reconnect_fixture_that_rewrites_the_world_target(self):
        runtime_output, _ = action_evidence()
        runtime_output += "\n" + "\n".join(
            (
                f"{smoke.SESSION_COMPLETE} generation=2 uuid={PLAYER_UUID} username=M3Installed "
                "rust_packets_to_java=0 java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_PLAYER_INTERACTION_TARGET_RETAINED "
                f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
                f"block=minecraft:glass state_id=519 loaded=true write=false exact_player=true player_uuid={PLAYER_UUID}",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1 uuid={PLAYER_UUID} username=M3Installed "
                "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=2 uuid={PLAYER_UUID} username=M3Installed "
                "rust_packets_to_java=0 java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session rust_grants=375 java_acks=375 failure=None",
                "RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 session_limit=2 generations=1,2 rust_grants=375 java_acks=375 failure=None",
            )
        )
        reconnect_client_output = "LOGIN_AND_CHUNKS_OK\nM3_CLIENT_HOLD_OPEN_COMPLETE seconds=2\n"

        with self.assertRaisesRegex(RuntimeError, "did not retain the exact server-side Air target"):
            smoke.verify_same_player_reconnect(
                runtime_output,
                reconnect_client_output,
                player_uuid=PLAYER_UUID,
                position=POSITION,
            )

    def test_correlates_reconnect_and_saved_reload_block_states_semantically(self):
        chunk = [POSITION[0] // 16, POSITION[2] // 16]
        report = {
            "status": {"version": {"protocol": 763}},
            "login": {
                "uniqueChunkCoordinates": [chunk],
                "chunkBlockStates": [{
                    "position": list(POSITION),
                    "chunk": chunk,
                    "stateId": 0,
                    "packetBodySha256": "c" * 64,
                }],
            },
        }

        evidence = smoke.target_chunk_block_state(report, POSITION, 0, "saved-world reload")

        self.assertEqual(list(POSITION), evidence["position"])
        self.assertEqual(chunk, evidence["chunk"])
        self.assertEqual(0, evidence["stateId"])
        self.assertEqual(1, evidence["observations"])
        self.assertTrue(evidence["allObservationsMatched"])

    def test_rejects_missing_wrong_or_malformed_chunk_state_evidence(self):
        chunk = [POSITION[0] // 16, POSITION[2] // 16]
        valid = {
            "position": list(POSITION),
            "chunk": chunk,
            "stateId": 0,
            "packetBodySha256": "d" * 64,
        }
        report = {
            "status": {"version": {"protocol": 763}},
            "login": {"uniqueChunkCoordinates": [chunk], "chunkBlockStates": []},
        }

        with self.assertRaisesRegex(RuntimeError, "did not decode the target position"):
            smoke.target_chunk_block_state(report, POSITION, 0, "reconnect")

        report["login"]["chunkBlockStates"] = [{**valid, "stateId": 519}]
        with self.assertRaisesRegex(RuntimeError, "do not all prove state 0"):
            smoke.target_chunk_block_state(report, POSITION, 0, "reconnect")

        report["login"]["chunkBlockStates"] = [{**valid, "packetBodySha256": "not-a-digest"}]
        with self.assertRaisesRegex(RuntimeError, "do not all prove state 0"):
            smoke.target_chunk_block_state(report, POSITION, 0, "reconnect")

        report["login"]["chunkBlockStates"] = [valid]
        report["login"]["uniqueChunkCoordinates"] = []
        with self.assertRaisesRegex(RuntimeError, "did not report the target chunk"):
            smoke.target_chunk_block_state(report, POSITION, 0, "reconnect")

    def test_extracts_exactly_one_player_action_position_from_client_evidence(self):
        output = (
            f"M3_PLAYER_BLOCK_BREAK_OK position=({POSITION[0]}, {POSITION[1]}, {POSITION[2]}) "
            "glass_update=True initial_state_id=519 unpaired_abort_sent=True "
            "acknowledged_abort_handoff=False start_ack=True stop_ack=True "
            "sequence_start=1 sequence_end=3 ack_sequences=2,3 air_update=True final_state_id=0 packets=4\n"
        )

        self.assertEqual(POSITION, smoke.player_action_position_from_client_output(output))
        with self.assertRaisesRegex(RuntimeError, "exactly one exact M3 block-action position"):
            smoke.player_action_position_from_client_output(output + output)

    def test_duplicate_start_failure_requires_exact_rust_rejection_and_no_world_receipt(self):
        runtime_output = "\n".join(
            (
                f"{smoke.WORLD_READY} world_id={WORLD_ID} level=world "
                "marker_prepared=false marker_registered=false owner=java",
                "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:overworld rust_mask=0 java_mask=2047",
                "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:the_nether rust_mask=0 java_mask=2047",
                "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:the_end rust_mask=0 java_mask=2047",
                "RS_FABRIC_M3_WORLD_OWNER_MAP_ADMITTED sequence=1 dimensions=3 "
                "ids=minecraft:overworld|minecraft:the_nether|minecraft:the_end rust_mask=0 java_mask=2047",
                "RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY owner_map_ticks=334 "
                "rust_owned_domain_mask=0 java_owned_domain_mask=2047",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=1 uuid={PLAYER_UUID} username=M3Installed",
                f"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id={WORLD_ID} epoch={EPOCH} "
                f"operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 "
                f"uuid={PLAYER_UUID} phase=start position={POSITION[0]},{POSITION[1]},{POSITION[2]} packet_sequence=1",
                "RS_FABRIC_M3_RUST_PLAYER_CLOSE_REQUEST_ACCEPTED generation=1",
                f"M3 Rust player-action transaction rejected generation=1 uuid={PLAYER_UUID}: "
                "M3 player-action START arrived before the prior action completed and was read back",
            )
        )
        client_output = (
            f"M3_PLAYER_BLOCK_BREAK_DUPLICATE_START_REJECTED position=({POSITION[0]}, {POSITION[1]}, {POSITION[2]}) "
            "initial_state_id=519 first_sequence=1 duplicate_sequence=2 duplicate_ack=false "
            "target_unchanged=true server_closed=true coalesced_write=true packets=1\n"
        )

        result = smoke.verify_duplicate_start_fail_closed_action(runtime_output, client_output)

        self.assertEqual(WORLD_ID, result["worldId"])
        self.assertEqual(PLAYER_UUID, result["playerUuid"])
        self.assertEqual(list(POSITION), result["position"])
        self.assertEqual(0, result["acceptedReceiptCount"])
        self.assertFalse(result["worldMutationReceiptIssued"])
        ownership = smoke.verify_m3_fail_closed_java_world_authority(
            runtime_output,
            label="duplicate-start unit fixture",
        )
        self.assertEqual(WORLD_ID, ownership["worldId"])
        self.assertEqual("java", ownership["ownership"]["worldAuthority"])
        self.assertEqual(0, ownership["ownership"]["rustDomainMask"])
        self.assertEqual(2047, ownership["ownership"]["javaDomainMask"])
        self.assertEqual(
            "exact-three-dimension-owner-map-before-runtime-shutdown",
            ownership["ownership"]["verifiedAt"],
        )
        reload_like_output = "\n".join(
            row
            for row in runtime_output.splitlines()
            if not row.startswith("RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
        )
        reload_ownership = smoke.verify_m3_fail_closed_java_world_authority(
            reload_like_output,
            label="duplicate-start reload fixture",
            require_action_start=False,
        )
        self.assertEqual(WORLD_ID, reload_ownership["worldId"])
        with self.assertRaisesRegex(RuntimeError, "reload must not contain a player action START"):
            smoke.verify_m3_fail_closed_java_world_authority(
                runtime_output,
                label="duplicate-start reload fixture with unexpected action",
                require_action_start=False,
            )
        admitted_row = next(
            row
            for row in runtime_output.splitlines()
            if row.startswith("RS_FABRIC_M3_WORLD_OWNER_MAP_ADMITTED ")
        )
        late_owner_map_rows = runtime_output.splitlines()
        late_owner_map_rows.remove(admitted_row)
        action_intent_index = next(
            index
            for index, row in enumerate(late_owner_map_rows)
            if row.startswith("RS_FABRIC_M3_PLAYER_ACTION_INTENT ")
        )
        late_owner_map_rows.insert(action_intent_index + 1, admitted_row)
        with self.assertRaisesRegex(RuntimeError, "must precede player session and action START"):
            smoke.verify_m3_fail_closed_java_world_authority(
                "\n".join(late_owner_map_rows),
                label="duplicate-start unit fixture with late owner-map admission",
            )
        with self.assertRaisesRegex(RuntimeError, "non-Java world-domain owner assignment"):
            smoke.verify_m3_fail_closed_java_world_authority(
                runtime_output.replace(
                    "dimension=minecraft:overworld rust_mask=0 java_mask=2047",
                    "dimension=minecraft:overworld rust_mask=1 java_mask=2046",
                    1,
                ),
                label="duplicate-start unit fixture with a Rust-owned domain",
            )
        report = {
            "status": {"version": {"protocol": 763}},
            "login": {
                "loginSuccessPackets": 1,
                "gameJoinPackets": 1,
                "playerAction": {
                    "position": list(POSITION),
                    "firstStartSequence": 1,
                    "duplicateStartSequence": 2,
                    "duplicateStartRejected": True,
                    "serverClosed": True,
                    "acknowledgedSequences": [],
                    "targetUpdates": [],
                    "targetUnchanged": True,
                },
            },
        }
        client_report = smoke.verify_duplicate_start_client_report(report, result)
        self.assertEqual(763, client_report["protocol"])
        with self.assertRaisesRegex(RuntimeError, "duplicate ACK"):
            duplicate_ack_report = {
                **report,
                "login": {
                    **report["login"],
                    "playerAction": {
                        **report["login"]["playerAction"],
                        "acknowledgedSequences": [2],
                    },
                },
            }
            smoke.verify_duplicate_start_client_report(duplicate_ack_report, result)

        for marker in (
            smoke.WORLD_COMMIT_DURABLE_ACCEPTED,
            smoke.WORLD_DURABLE_RECEIPT,
            smoke.WORLD_DURABLE_RECEIPT_SCOPE,
        ):
            with self.subTest(durable_marker=marker.strip()), self.assertRaisesRegex(
                RuntimeError, "crossed into Java world mutation or a durable receipt"
            ):
                smoke.verify_duplicate_start_fail_closed_action(
                    runtime_output + f"\n{marker}forged=true",
                    client_output,
                )

    def test_two_concurrent_unmatched_action_starts_queue_then_timeout_without_world_write(self):
        first_uuid = "11111111-2222-3333-4444-555555555555"
        second_uuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        x, y, z = POSITION
        runtime_output = "\n".join(
            (
                f"{smoke.WORLD_READY} world_id={WORLD_ID} level=world "
                "marker_prepared=false marker_registered=false owner=java",
                "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:overworld rust_mask=0 java_mask=2047",
                "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:the_nether rust_mask=0 java_mask=2047",
                "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:the_end rust_mask=0 java_mask=2047",
                "RS_FABRIC_M3_WORLD_OWNER_MAP_ADMITTED sequence=1 dimensions=3 "
                "ids=minecraft:overworld|minecraft:the_nether|minecraft:the_end rust_mask=0 java_mask=2047",
                "RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY owner_map_ticks=20 "
                "rust_owned_domain_mask=0 java_owned_domain_mask=2047",
                f"{smoke.RUST_AUTHENTICATED}generation=1 uuid={first_uuid} username=M3OverlapA remote=127.0.0.1:50001",
                f"{smoke.RUST_AUTHENTICATED}generation=2 uuid={second_uuid} username=M3OverlapB remote=127.0.0.1:50002",
                f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid={first_uuid} username=M3OverlapA",
                f"{smoke.RUST_PLAYER_OPENED}generation=2 uuid={second_uuid} username=M3OverlapB",
                f"{smoke.RUST_PLAYER_BOUND}generation=1 uuid={first_uuid} username=M3OverlapA "
                "players=1 remote=127.0.0.1:50001 handler=net.minecraft.server.network.ServerPlayNetworkHandler",
                f"{smoke.RUST_PLAYER_BOUND}generation=2 uuid={second_uuid} username=M3OverlapB "
                "players=2 remote=127.0.0.1:50002 handler=net.minecraft.server.network.ServerPlayNetworkHandler",
                "RS_FABRIC_M3_CONCURRENT_ACTION_PLAYER_VIEW_ALIGNED "
                f"first_uuid={first_uuid} second_uuid={second_uuid} position=1.000,2.000,3.000 "
                f"yaw=0.000 pitch=0.000 exact_target=class_2338{{x={x}, y={y}, z={z}}}",
                f"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id={WORLD_ID} epoch={EPOCH} "
                f"operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 "
                f"uuid={first_uuid} phase=start position={x},{y},{z} packet_sequence=1",
                f"RS_FABRIC_M3_ACTION_BACKPRESSURE_DEFERRED generation=2 owner=1 frame_bytes=11",
                "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED generation=2 owner=1 "
                "packet_sequence=1 frame_bytes=11",
                "RS_FABRIC_M3_PLAYER_ACTION_SESSION_REJECTED generation=1 "
                "reason=unmatched-start-expired runtime=running",
                "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation=1 dropped_java_frames=0 "
                "dropped_java_bytes=0 dropped_rust_frames=0 dropped_rust_bytes=0",
                "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED generation=1 "
                "reason=session-closed-before-commit-dispatch",
                "RS_FABRIC_M3_RUST_PLAYER_CLOSE_REQUEST_ACCEPTED generation=1",
                "RS_FABRIC_M3_RUST_PLAYER_CLOSE_REQUEST_ACCEPTED generation=2",
                f"PHASE4_SMOKE_FAILED M3 Rust player-action transaction rejected generation=2 "
                f"uuid={second_uuid}: M3 player-action exceeded its configured operation limit; "
                "M3 server shutdown=saved-and-stopped",
            )
        )
        client_rows = []
        clients = {}
        for username in ("M3OverlapA", "M3OverlapB"):
            client_rows.extend(
                (
                    f"===== {username} =====",
                    "LOGIN_AND_CHUNKS_OK login_success=1 game_join=1 chunk_data=7",
                    "M3_PLAYER_BLOCK_BREAK_OVERLAP_FAIL_CLOSED_BEFORE_STOP "
                    f"position=({x}, {y}, {z}) start_sequence=1 stop_sent=false "
                    "initial_state_id=519 changed_target_updates=0 server_closed=true packets=18",
                )
            )
            clients[username] = {
                "action": {
                    "position": list(POSITION),
                    "startSequence": 1,
                    "startSent": True,
                    "stopSent": False,
                    "serverClosed": True,
                    "targetUnchanged": True,
                    "expectedInitialStateId": 519,
                    "startBarrier": {"keepAliveResponses": 0, "packetsObserved": 0},
                }
            }
        pair_evidence = {
            "players": clients,
            "sharedTarget": list(POSITION),
            "initialStateId": 519,
            "readyBarriers": {
                username: {
                    "path": f"{username.lower()}-target.ready",
                    "bytes": len(b"ready\n"),
                    "sha256": hashlib.sha256(b"ready\n").hexdigest(),
                }
                for username in clients
            },
            "sharedRelease": {
                "path": "concurrent-action-start.release",
                "bytes": len(b"release\n"),
                "sha256": hashlib.sha256(b"release\n").hexdigest(),
            },
        }

        result = smoke.verify_concurrent_action_start_timeout_fail_closed(
            runtime_output,
            "\n".join(client_rows),
            pair_evidence,
        )

        self.assertEqual(WORLD_ID, result["worldId"])
        self.assertEqual(first_uuid, result["playerUuid"])
        self.assertEqual("M3OverlapA", result["username"])
        self.assertEqual([1, 2], result["sessionGenerations"])
        self.assertEqual(2, len(result["sessionIdentities"]))
        self.assertEqual("M3OverlapB", result["deferredStart"]["username"])
        self.assertEqual(1, result["deferredStart"]["packetSequence"])
        self.assertEqual(11, result["deferredStart"]["frameBytes"])
        self.assertIn(
            "M3 player-action exceeded its configured operation limit",
            result["deadlineFailure"],
        )
        self.assertFalse(result["worldMutationReceiptIssued"])
        self.assertEqual(0, result["acceptedReceiptCount"])
        ownership = smoke.verify_m3_fail_closed_java_world_authority(
            runtime_output,
            label="concurrent START unit fixture",
            expected_sessions=2,
            expected_action_intents=1,
        )
        self.assertEqual(WORLD_ID, ownership["worldId"])

        start_marker = (
            "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED generation=2 owner=1 "
            "packet_sequence=1 frame_bytes=11"
        )
        with self.assertRaisesRegex(RuntimeError, "defer the other generation"):
            smoke.verify_concurrent_action_start_timeout_fail_closed(
                runtime_output.replace(f"\n{start_marker}", ""),
                "\n".join(client_rows),
                pair_evidence,
            )
        with self.assertRaisesRegex(RuntimeError, "owner and queued START identities"):
            smoke.verify_concurrent_action_start_timeout_fail_closed(
                runtime_output.replace(start_marker, start_marker.replace("packet_sequence=1", "packet_sequence=2")),
                "\n".join(client_rows),
                pair_evidence,
            )

        with self.assertRaisesRegex(RuntimeError, "world mutation"):
            smoke.verify_concurrent_action_start_timeout_fail_closed(
                runtime_output + f"\n{smoke.WORLD_DURABLE_RECEIPT}forged=true",
                "\n".join(client_rows),
                pair_evidence,
            )

    def test_fail_closed_reload_rejects_durable_receipts_and_stale_checkpoint(self):
        valid = smoke.verify_fail_closed_no_mutation_reload(
            "",
            saved_glass_readback=True,
            same_world=True,
            same_player_identity=True,
        )
        self.assertEqual("fail-closed-no-mutation-recovery", valid["mode"])
        self.assertFalse(valid["staleWorldCheckpointPresent"])

        callback_position = [POSITION[0] + 2, POSITION[1], POSITION[2]]
        callback_readback = {"position": callback_position, "stateId": 0}
        callback_valid = smoke.verify_fail_closed_no_mutation_reload(
            "",
            saved_glass_readback=True,
            same_world=True,
            same_player_identity=True,
            callback_target_position=callback_position,
            callback_target_chunk_state=callback_readback,
        )
        self.assertEqual(callback_readback, callback_valid["unchangedCallbackTargetChunkDataReadback"])
        recovery_only_profile = smoke.verify_fail_closed_no_mutation_reload(
            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY "
            "java_policy_enabled=false recovery_only=true",
            saved_glass_readback=True,
            same_world=True,
            same_player_identity=True,
            expected_recovery_only_profile=True,
        )
        self.assertTrue(recovery_only_profile["recoveryOnlyProfileEnabled"])
        with self.assertRaisesRegex(RuntimeError, "does not match the selected readback profile"):
            smoke.verify_fail_closed_no_mutation_reload(
                "",
                saved_glass_readback=True,
                same_world=True,
                same_player_identity=True,
                expected_recovery_only_profile=True,
            )
        with self.assertRaisesRegex(RuntimeError, "preserve Air at its exact target"):
            smoke.verify_fail_closed_no_mutation_reload(
                "",
                saved_glass_readback=True,
                same_world=True,
                same_player_identity=True,
                callback_target_position=callback_position,
                callback_target_chunk_state={"position": callback_position, "stateId": 41},
            )
        with self.assertRaisesRegex(RuntimeError, "omitted its paired exact chunk-data target"):
            smoke.verify_fail_closed_no_mutation_reload(
                "",
                saved_glass_readback=True,
                same_world=True,
                same_player_identity=True,
                callback_target_position=callback_position,
            )

        forbidden_markers = tuple(dict.fromkeys((
            *smoke.PLAYER_ACTION_DURABLE_ACCEPTANCE_MARKERS,
            smoke.WORLD_AUTHORITY_CHECKPOINT_RESTORED,
        )))
        for marker in forbidden_markers:
            with self.subTest(reload_marker=marker.strip()), self.assertRaisesRegex(
                RuntimeError, "replayed a world mutation, receipt, or stale checkpoint"
            ):
                smoke.verify_fail_closed_no_mutation_reload(
                    marker + "forged=true",
                    saved_glass_readback=True,
                    same_world=True,
                    same_player_identity=True,
                )

    def test_saved_glass_readback_matches_profile_specific_view_expectation(self):
        saved_glass = (
            "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
            "position=class_2338{x=4, y=72, z=11} block=minecraft:glass "
            "state_id=519 loaded=true write=false view_match=false exact_player=true "
            "player_uuid=14f5c240-76b0-3445-9404-84b84f4ec50c"
        )
        self.assertTrue(
            smoke.saved_glass_readback_matches(
                saved_glass,
                519,
                concurrent_action_start_timeout=True,
            )
        )
        self.assertTrue(
            smoke.saved_glass_readback_matches(
                saved_glass,
                519,
                late_callback_write_fence=True,
            )
        )
        self.assertFalse(
            smoke.saved_glass_readback_matches(saved_glass, 519)
        )
        aimed_readback = saved_glass.replace("view_match=false", "view_match=true")
        self.assertTrue(
            smoke.saved_glass_readback_matches(aimed_readback, 519)
        )
        self.assertFalse(
            smoke.saved_glass_readback_matches(aimed_readback, 0)
        )

    def test_correlates_separate_mod_callback_rust_receipt_and_protocol_inventory_packet(self):
        runtime_output, client_output = action_evidence(with_inventory_callback=True)

        result = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            require_inventory_callback=True,
        )

        self.assertEqual(
            "rsfabric_m3_inventory_probe:player_block_break_after",
            result["inventoryCallback"]["callbackId"],
        )
        self.assertEqual(0, result["inventoryCallback"]["slot"])
        self.assertEqual(19, result["inventoryCallback"]["clientObservedPacketId"])
        self.assertEqual(977, result["inventoryCallback"]["clientObservedItemId"])

    def test_promoted_distinct_player_action_owns_durable_callback_and_same_world_reload(self):
        owner_uuid = "4d414d3e-4543-4b91-9947-7b304fbb3d61"
        action_uuid = "c7bb1001-5b74-43f3-8ea7-610f76dc3654"
        runtime_output, client_output = offline_durable_inventory_callback_action_evidence()
        owner_session = (
            f"{smoke.SESSION_COMPLETE} generation=1 uuid={owner_uuid} username=M3OverlapA "
            "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 "
            "rust_disconnect=true java_close=true"
        )
        runtime_output = runtime_output.replace(
            f"{smoke.SESSION_COMPLETE} generation=1 uuid={PLAYER_UUID} username=M3Installed",
            f"{smoke.SESSION_COMPLETE} generation=2 uuid={action_uuid} username=M3OverlapB",
            1,
        )
        runtime_output = runtime_output.replace("generation=1", "generation=2")
        runtime_output = runtime_output.replace(PLAYER_UUID, action_uuid)
        runtime_output = runtime_output.replace("position=class_2338{", "position=class_2339{", 1)
        runtime_output = runtime_output.replace(
            f"{smoke.WORLD_READY} world_id={WORLD_ID} level=",
            owner_session + f"\n{smoke.WORLD_READY} world_id={WORLD_ID} level=",
            1,
        )
        identities = [
            {"generation": 1, "uuid": owner_uuid, "username": "M3OverlapA"},
            {"generation": 2, "uuid": action_uuid, "username": "M3OverlapB"},
        ]

        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            require_inventory_callback=True,
            expected_completed_sessions=2,
            expected_session_identities=identities,
            expected_action_generation=2,
        )
        action = smoke.verify_offline_durable_inventory_callback(runtime_output, action)
        self.assertEqual("M3OverlapB", action["username"])
        self.assertEqual(2, action["actionGeneration"])

        reload_output, reload_client_output = offline_durable_inventory_callback_recovery_evidence(action)
        reloaded = smoke.verify_offline_durable_inventory_callback_recovery(
            reload_output,
            reload_client_output,
            action,
        )
        self.assertTrue(reloaded["sameWorld"])
        self.assertTrue(reloaded["samePlayerUuid"])
        self.assertTrue(reloaded["inventoryReadbackMatchesSavedPlayerdata"])

        with self.assertRaisesRegex(RuntimeError, "do not share one world/player/action identity"):
            smoke.verify_player_action_identity(
                runtime_output,
                client_output,
                require_inventory_callback=True,
                expected_completed_sessions=2,
                expected_session_identities=identities,
                expected_action_generation=1,
            )

    def test_offline_durable_inventory_callback_requires_playerdata_and_world_receipt(self):
        runtime_output, client_output = offline_durable_inventory_callback_action_evidence()
        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            require_inventory_callback=True,
        )

        result = smoke.verify_offline_durable_inventory_callback(runtime_output, action)

        self.assertTrue(result["durableReceipt"])
        self.assertEqual(1, result["durableCommit"]["durableRevision"])
        self.assertEqual(256, result["inventoryCallback"]["playerDataFileReadback"]["fileBytes"])
        self.assertTrue(result["inventoryCallback"]["playerDataFileReadback"]["rustReceiptAccepted"])

        without_duplicate_save_suppression = runtime_output.replace(
            f"RS_FABRIC_M3_PLAYER_SAVE_DUPLICATE_SUPPRESSED scope=single:{PLAYER_UUID} "
            "reason=exact-playerdata-file-readback-owned\n",
            "",
        )
        with self.assertRaisesRegex(RuntimeError, "post-force playerdata save suppression"):
            smoke.verify_offline_durable_inventory_callback(without_duplicate_save_suppression, action)

    def test_playerdata_force_delay_requires_worker_tick_fence_and_keepalive(self):
        runtime_output = "\n".join((
            "RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_QUEUED sequence=367 operation_sequence=1 "
            "server_thread_wait=false bounded_executor=true world_save_deferred=true",
            "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_STARTED boundary=playerdata-file "
            "delay_ms=52000 thread=rsfabric-m3-playerdata-readback",
            "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED boundary=playerdata-file "
            "elapsed_ms=52001 thread=rsfabric-m3-playerdata-readback",
            "RS_FABRIC_M3_WORLD_SAVE_DEFERRED_FOR_PLAYERDATA sequence=367 "
            "operation_sequence=1 reason=playerdata-force-readback-pending",
            "RS_FABRIC_M3_TICK_DEFERRED reason=durable-commit-io-pending "
            "region_write_pending=false playerdata_readback_pending=true participant_readback_pending=false revision=1",
            "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=1 id=52000 monotonic_ns=1",
        ))

        evidence = smoke.verify_playerdata_force_delay(runtime_output, "52000")

        self.assertEqual(52_000, evidence["delayMillis"])
        self.assertGreaterEqual(evidence["elapsedMillis"], 52_000)
        self.assertFalse(evidence["serverThreadWait"])
        self.assertTrue(evidence["worldSaveDeferred"])
        self.assertTrue(evidence["tickDeferred"])
        self.assertEqual(1, evidence["keepAlivePacketsSent"])

        with self.assertRaisesRegex(RuntimeError, "keepalives"):
            smoke.verify_playerdata_force_delay(
                runtime_output.replace(
                    "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT", "KEEPALIVE_REMOVED"
                ),
                "52000",
            )

    def test_playerdata_force_delay_rejects_noncanonical_or_unbounded_duration(self):
        for invalid in ("", "0", "052000", "120001", "+1", "1s"):
            with self.subTest(invalid=invalid):
                with self.assertRaises(RuntimeError):
                    smoke.verify_playerdata_force_delay("", invalid)

    def test_durable_receipt_replay_requires_one_matching_release_and_original_receipt(self):
        world_ack = "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence=31 revision=1 durable_revision=1"
        gate_release = (
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED tick_sequence=31 "
            "operation_sequence=1 generation=1 position=-543,64,-127 durable_receipt=true"
        )
        native_replay = "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_REPLAYED sequence=31 revision=1"
        java_replay = (
            "[Server thread/INFO]: [STDOUT]: RS_FABRIC_M3_TEST_DURABLE_RECEIPT_REPLAYED "
            "sequence=31 revision=1 original_receipt=true server_thread=true"
        )
        rows = [world_ack, gate_release, native_replay, java_replay]
        self.assertEqual(
            {"sequence": 31, "revision": 1, "replayedOriginal": True, "packetGateReleases": 1},
            smoke.verify_durable_receipt_replay("\n".join(rows)),
        )
        for invalid in (
            [*rows, gate_release],
            [world_ack, native_replay, gate_release, java_replay],
            [world_ack, gate_release, native_replay.replace("sequence=31", "sequence=32"), java_replay],
            [world_ack, gate_release, native_replay, java_replay.replace("original_receipt=true", "original_receipt=false")],
        ):
            with self.subTest(rows=invalid), self.assertRaises(RuntimeError):
                smoke.verify_durable_receipt_replay("\n".join(invalid))

    def test_live_tick_save_delay_requires_keepalive_and_real_io_worker_dump(self):
        started_ns = 8_000_000_000
        completed_ns = started_ns + smoke.M3_REGION_WRITE_DELAY_MS * 1_000_000
        durability_started_ns = completed_ns + 1_000_000_000
        durability_completed_ns = durability_started_ns + smoke.M3_REGION_DURABILITY_DELAY_MS * 1_000_000
        participant_started_ns = durability_completed_ns + 1_000_000_000
        participant_completed_ns = participant_started_ns + smoke.M3_PARTICIPANT_DURABILITY_DELAY_MS * 1_000_000
        digest = "a" * 64
        injected_delay_budget_ms = (
            smoke.M3_REGION_WRITE_DELAY_MS
            + smoke.M3_REGION_DURABILITY_DELAY_MS
            + smoke.M3_PARTICIPANT_DURABILITY_DELAY_MS
        )
        self.assertGreater(
            smoke.M3_LIVE_TICK_SAVE_DELAY_CLIENT_TIMEOUT_SECONDS * 1000,
            injected_delay_budget_ms,
        )
        output = (
            "RS_FABRIC_M3_REGION_WRITE_FAULT_ARMED chunk_x=2 chunk_z=3 region=/fixture/world/region/r.0.0.mca\n"
            "RS_FABRIC_M3_REGION_WRITE_FAULT_TARGET_CHUNK_ACTIVE chunk_x=2 chunk_z=3 "
            "region=/fixture/world/region/r.0.0.mca\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms={smoke.M3_REGION_WRITE_DELAY_MS} target=/fixture/world/region/r.0.0.mca monotonic_ns={started_ns}\n"
            "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=1 id=123 "
            f"monotonic_ns={started_ns + 1_000_000_000}\n"
            "2026-10-31 00:00:00\nFull thread dump OpenJDK\n"
            '"Server thread" #1\njava.lang.Thread.State: RUNNABLE\n'
            "at net.minecraft.server.MinecraftServer.tick(MinecraftServer.java:1)\n"
            '"IO-Worker-1" #2\njava.lang.Thread.State: RUNNABLE\n'
            "at sun.nio.ch.FileDispatcherImpl.pwrite0(Native Method)\n"
            "at net.minecraft.class_4698.method_23701(class_4698.java:1)\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms={smoke.M3_REGION_WRITE_DELAY_MS} target=/fixture/world/region/r.0.0.mca monotonic_ns={completed_ns}\n"
            "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_QUEUED chunk_x=2 chunk_z=3 "
            "storage_worker_batch_future=true server_thread_wait=false\n"
            "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_COMPLETED chunk_x=2 chunk_z=3 "
            "worker_future_completed=true server_thread_wait=false\n"
            "RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED revision=1 chunk_x=2 chunk_z=3 "
            f"region_file=r.0.0.mca force_and_readback_worker=true server_thread_wait=false digest={digest}\n"
            "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=1 id=456 "
            f"monotonic_ns={durability_started_ns + 1_000_000_000}\n"
            f"RS_FABRIC_M3_REGION_DURABILITY_DELAY_STARTED source=test-delay delay_ms={smoke.M3_REGION_DURABILITY_DELAY_MS} "
            "region_file=r.0.0.mca thread=rsfabric-m3-region-durability "
            f"monotonic_ns={durability_started_ns}\n"
            f"RS_FABRIC_M3_REGION_DURABILITY_DELAY_COMPLETED source=test-delay delay_ms={smoke.M3_REGION_DURABILITY_DELAY_MS} "
            "region_file=r.0.0.mca thread=rsfabric-m3-region-durability "
            f"monotonic_ns={durability_completed_ns} elapsed_ns={smoke.M3_REGION_DURABILITY_DELAY_MS * 1_000_000}\n"
            "RS_FABRIC_M3_REGION_WRITE_FORCED revision=1 chunk_x=2 chunk_z=3 "
            "file_force=true directory_force=true exact_chunk_readback=true "
            f"force_and_readback_worker=true server_thread_wait=false digest={digest}\n"
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=2 chunk_z=3 "
            "storage_worker_batch_future_completed=true region_file_force=true "
            "region_directory_force=true region_readback=true region_durability_worker=true "
            "final_storage_worker_batch_future_completed=true "
            "server_thread_wait=false\n"
            "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED revision=1 "
            "chunk_x=2 chunk_z=3 region_worker_complete=true region_file_force=true "
            "region_directory_force=true candidate_serialized=true candidate_wal_cleared=true "
            f"canonical_wal_preserved=true participant_file_force_pending=true digest={digest}\n"
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED sequence=1 revision=1 "
            "participant_file=rsfabric_m3_world_commit.dat candidate_bytes=420 "
            "candidate_write_force_readback_worker=true atomic_publish_after_candidate_force=true "
            "canonical_wal_preserved=true server_thread_wait=false receipt_deferred=true\n"
            f"RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_STARTED source=test-delay delay_ms={smoke.M3_PARTICIPANT_DURABILITY_DELAY_MS} "
            "participant_file=rsfabric_m3_world_commit.dat thread=rsfabric-m3-participant-durability "
            f"monotonic_ns={participant_started_ns}\n"
            '"Server thread" #3\njava.lang.Thread.State: RUNNABLE\n'
            "at net.minecraft.server.MinecraftServer.runTasks(MinecraftServer.java:1)\n"
            '"rsfabric-m3-participant-durability" #4\n'
            "java.lang.Thread.State: TIMED_WAITING (sleeping)\n"
            "at dev.rsfabric.frontend.M3ParticipantDurabilityIo.applyTestDelay(M3ParticipantDurabilityIo.java:1)\n"
            "at java.lang.Thread.sleep(Thread.java:1)\n"
            "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=1 id=789 "
            f"monotonic_ns={participant_started_ns + 1_000_000_000}\n"
            f"RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_COMPLETED source=test-delay delay_ms={smoke.M3_PARTICIPANT_DURABILITY_DELAY_MS} "
            "participant_file=rsfabric_m3_world_commit.dat thread=rsfabric-m3-participant-durability "
            f"monotonic_ns={participant_completed_ns} elapsed_ns={smoke.M3_PARTICIPANT_DURABILITY_DELAY_MS * 1_000_000}\n"
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED sequence=1 revision=1 "
            "participant_file_force=true participant_directory_force=true persisted_state_readback=true "
            "participant_wal_cleared=true candidate_atomic_publish=true canonical_path_readback=true "
            "region_file_force=true region_directory_force=true "
            "worker_thread=rsfabric-m3-participant-durability\n"
            "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED revision=1 chunk_x=2 chunk_z=3 "
            "region_worker_complete=true region_file_force=true region_directory_force=true "
            "participant_file_force=true participant_directory_force=true participant_readback=true "
            f"pending_wal_cleared=true digest={digest}\n"
            "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED revision=1 "
            "participant_file_force=true participant_directory_force=true "
            "region_file_force=true region_directory_force=true "
            "region_force_worker_completed=true exact_region_chunk_readback=true "
            f"digest={digest}\n"
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT sequence=1 revision=1\n"
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED sequence=1\n"
        )
        report = {
            "status": "ok",
            "login": {
                "playerAction": {
                    "position": [39, 70, 53],
                    "keepAliveResponseMonotonicNs": [
                        started_ns - 1,
                        started_ns + 2_000_000_000,
                        durability_started_ns + 2_000_000_000,
                        participant_started_ns + 2_000_000_000,
                    ],
                    "keepAliveResponses": [
                        {"id": 123, "monotonicNs": started_ns + 2_000_000_000},
                        {"id": 456, "monotonicNs": durability_started_ns + 2_000_000_000},
                        {"id": 789, "monotonicNs": participant_started_ns + 2_000_000_000},
                    ],
                }
            },
        }

        result = smoke.verify_live_tick_region_write_delay(output, report)

        self.assertEqual("/fixture/world/region/r.0.0.mca", result["targetRegionFile"])
        self.assertEqual(3, result["matchedDeferredWorldTickKeepAliveResponses"])
        self.assertEqual(23000, result["saveDelaySpanMilliseconds"])
        self.assertTrue(result["storageIoWorkerBlockedInRegionWrite"])
        self.assertEqual(
            "rsfabric-m3-participant-durability",
            result["participantForceAndReadbackWorker"]["workerThread"],
        )
        self.assertTrue(result["participantForceAndReadbackWorker"]["serverThreadNotBlockedDuringDelay"])
        self.assertTrue(result["durabilityGateReleasedAfterWrite"])

        interleaved_start = output.replace(
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD",
            "RS_FABRIC_M3_REGION_WRITE_ASYNC_QUEUED chunk_x=2"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD",
            1,
        )
        interleaved_result = smoke.verify_live_tick_region_write_delay(interleaved_start, report)
        self.assertEqual(3, interleaved_result["matchedDeferredWorldTickKeepAliveResponses"])

        normal_tick_wait = output.replace(
            '"Server thread" #3\njava.lang.Thread.State: RUNNABLE\n'
            "at net.minecraft.server.MinecraftServer.runTasks(MinecraftServer.java:1)\n",
            '"Server thread" #3\njava.lang.Thread.State: TIMED_WAITING (parking)\n'
            "at jdk.internal.misc.Unsafe.park(Native Method)\n"
            "at java.util.concurrent.locks.LockSupport.parkNanos(LockSupport.java:252)\n"
            "at net.minecraft.server.MinecraftServer.method_16208(MinecraftServer.java:743)\n",
            1,
        )
        normal_wait_result = smoke.verify_live_tick_region_write_delay(normal_tick_wait, report)
        self.assertTrue(
            normal_wait_result["participantForceAndReadbackWorker"]["serverThreadNotBlockedDuringDelay"]
        )

        readback_line = (
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED sequence=1 revision=1 "
            "participant_file_force=true participant_directory_force=true persisted_state_readback=true "
            "participant_wal_cleared=true candidate_atomic_publish=true canonical_path_readback=true "
            "region_file_force=true region_directory_force=true "
            "worker_thread=rsfabric-m3-participant-durability\n"
        )
        saved_line = (
            "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED revision=1 chunk_x=2 chunk_z=3 "
            "region_worker_complete=true region_file_force=true region_directory_force=true "
            "participant_file_force=true participant_directory_force=true participant_readback=true "
            f"pending_wal_cleared=true digest={digest}\n"
        )
        saved_before_readback = output.replace(readback_line + saved_line, saved_line + readback_line)
        with self.assertRaisesRegex(RuntimeError, "participant readback, chunk save"):
            smoke.verify_live_tick_region_write_delay(saved_before_readback, report)

        missing_worker_completion = output.replace(
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=2 chunk_z=3 "
            "storage_worker_batch_future_completed=true region_file_force=true "
            "region_directory_force=true region_readback=true region_durability_worker=true "
            "final_storage_worker_batch_future_completed=true "
            "server_thread_wait=false\n",
            "",
        )
        with self.assertRaisesRegex(RuntimeError, "completed StorageIoWorker region write"):
            smoke.verify_live_tick_region_write_delay(missing_worker_completion, report)

        action = report["login"]["playerAction"]
        action["keepAliveResponseMonotonicNs"] = [durability_started_ns + 2_000_000_000]
        action["keepAliveResponses"] = [action["keepAliveResponses"][1]]
        one_response = smoke.verify_live_tick_region_write_delay(output, report)
        self.assertEqual(1, one_response["matchedDeferredWorldTickKeepAliveResponses"])
        with self.assertRaisesRegex(RuntimeError, "no KeepAlive response"):
            smoke.verify_live_tick_region_write_delay(output.replace("generation=1 id=456", "generation=2 id=456"), report)

        action["keepAliveResponseMonotonicNs"] = [started_ns - 1]
        with self.assertRaisesRegex(RuntimeError, "no KeepAlive response"):
            smoke.verify_live_tick_region_write_delay(output, report)

        deadline_exceeded = output.replace(
            f"monotonic_ns={participant_completed_ns} ",
            f"monotonic_ns={participant_completed_ns + 7_000_000_000} ",
        ).replace(
            f"monotonic_ns={participant_started_ns}\n",
            f"monotonic_ns={participant_started_ns + 7_000_000_000}\n",
        )
        with self.assertRaisesRegex(RuntimeError, "spanned the transaction save deadline"):
            smoke.verify_live_tick_region_write_delay(deadline_exceeded, report)

    def test_live_tick_save_delay_rejects_server_thread_join_and_early_gate_release(self):
        started_ns = 8_000_000_000
        completed_ns = started_ns + smoke.M3_REGION_WRITE_DELAY_MS * 1_000_000
        durability_started_ns = completed_ns + 1_000_000_000
        durability_completed_ns = durability_started_ns + smoke.M3_REGION_DURABILITY_DELAY_MS * 1_000_000
        participant_started_ns = durability_completed_ns + 1_000_000_000
        participant_completed_ns = participant_started_ns + smoke.M3_PARTICIPANT_DURABILITY_DELAY_MS * 1_000_000
        digest = "a" * 64
        output = (
            "RS_FABRIC_M3_REGION_WRITE_FAULT_ARMED chunk_x=2 chunk_z=3 region=/fixture/world/region/r.0.0.mca\n"
            "RS_FABRIC_M3_REGION_WRITE_FAULT_TARGET_CHUNK_ACTIVE chunk_x=2 chunk_z=3 "
            "region=/fixture/world/region/r.0.0.mca\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms={smoke.M3_REGION_WRITE_DELAY_MS} target=/fixture/world/region/r.0.0.mca monotonic_ns={started_ns}\n"
            "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=1 id=123 "
            f"monotonic_ns={started_ns + 1}\n"
            '"Server thread" #1\njava.lang.Thread.State: WAITING\n'
            "at java.util.concurrent.CompletableFuture.join(CompletableFuture.java:1)\n"
            '"IO-Worker-1" #2\njava.lang.Thread.State: RUNNABLE\n'
            "at sun.nio.ch.FileDispatcherImpl.pwrite0(Native Method)\n"
            "at net.minecraft.world.storage.StorageIoWorker.write(StorageIoWorker.java:1)\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms={smoke.M3_REGION_WRITE_DELAY_MS} target=/fixture/world/region/r.0.0.mca monotonic_ns={completed_ns}\n"
            "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_QUEUED chunk_x=2 chunk_z=3 "
            "storage_worker_batch_future=true server_thread_wait=false\n"
            "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_COMPLETED chunk_x=2 chunk_z=3 "
            "worker_future_completed=true server_thread_wait=false\n"
            "RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED revision=1 chunk_x=2 chunk_z=3 "
            f"region_file=r.0.0.mca force_and_readback_worker=true server_thread_wait=false digest={digest}\n"
            "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=1 id=456 "
            f"monotonic_ns={durability_started_ns + 1_000_000_000}\n"
            f"RS_FABRIC_M3_REGION_DURABILITY_DELAY_STARTED source=test-delay delay_ms={smoke.M3_REGION_DURABILITY_DELAY_MS} "
            "region_file=r.0.0.mca thread=rsfabric-m3-region-durability "
            f"monotonic_ns={durability_started_ns}\n"
            f"RS_FABRIC_M3_REGION_DURABILITY_DELAY_COMPLETED source=test-delay delay_ms={smoke.M3_REGION_DURABILITY_DELAY_MS} "
            "region_file=r.0.0.mca thread=rsfabric-m3-region-durability "
            f"monotonic_ns={durability_completed_ns} elapsed_ns={smoke.M3_REGION_DURABILITY_DELAY_MS * 1_000_000}\n"
            "RS_FABRIC_M3_REGION_WRITE_FORCED revision=1 chunk_x=2 chunk_z=3 "
            "file_force=true directory_force=true exact_chunk_readback=true "
            f"force_and_readback_worker=true server_thread_wait=false digest={digest}\n"
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=2 chunk_z=3 "
            "storage_worker_batch_future_completed=true region_file_force=true "
            "region_directory_force=true region_readback=true region_durability_worker=true "
            "final_storage_worker_batch_future_completed=true "
            "server_thread_wait=false\n"
            "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED revision=1 "
            "chunk_x=2 chunk_z=3 region_worker_complete=true region_file_force=true "
            "region_directory_force=true candidate_serialized=true candidate_wal_cleared=true "
            f"canonical_wal_preserved=true participant_file_force_pending=true digest={digest}\n"
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED sequence=1 revision=1 "
            "participant_file=rsfabric_m3_world_commit.dat candidate_bytes=420 "
            "candidate_write_force_readback_worker=true atomic_publish_after_candidate_force=true "
            "canonical_wal_preserved=true server_thread_wait=false receipt_deferred=true\n"
            f"RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_STARTED source=test-delay delay_ms={smoke.M3_PARTICIPANT_DURABILITY_DELAY_MS} "
            "participant_file=rsfabric_m3_world_commit.dat thread=rsfabric-m3-participant-durability "
            f"monotonic_ns={participant_started_ns}\n"
            '"Server thread" #3\njava.lang.Thread.State: RUNNABLE\n'
            "at net.minecraft.server.MinecraftServer.runTasks(MinecraftServer.java:1)\n"
            '"rsfabric-m3-participant-durability" #4\n'
            "java.lang.Thread.State: TIMED_WAITING (sleeping)\n"
            "at dev.rsfabric.frontend.M3ParticipantDurabilityIo.applyTestDelay(M3ParticipantDurabilityIo.java:1)\n"
            "at java.lang.Thread.sleep(Thread.java:1)\n"
            "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=1 id=789 "
            f"monotonic_ns={participant_started_ns + 1_000_000_000}\n"
            f"RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_COMPLETED source=test-delay delay_ms={smoke.M3_PARTICIPANT_DURABILITY_DELAY_MS} "
            "participant_file=rsfabric_m3_world_commit.dat thread=rsfabric-m3-participant-durability "
            f"monotonic_ns={participant_completed_ns} elapsed_ns={smoke.M3_PARTICIPANT_DURABILITY_DELAY_MS * 1_000_000}\n"
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED sequence=1 revision=1 "
            "participant_file_force=true participant_directory_force=true persisted_state_readback=true "
            "participant_wal_cleared=true candidate_atomic_publish=true canonical_path_readback=true "
            "region_file_force=true region_directory_force=true "
            "worker_thread=rsfabric-m3-participant-durability\n"
            "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED revision=1 chunk_x=2 chunk_z=3 "
            "region_worker_complete=true region_file_force=true region_directory_force=true "
            "participant_file_force=true participant_directory_force=true participant_readback=true "
            f"pending_wal_cleared=true digest={digest}\n"
            "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED revision=1 "
            "participant_file_force=true participant_directory_force=true "
            "region_file_force=true region_directory_force=true "
            "region_force_worker_completed=true exact_region_chunk_readback=true "
            f"digest={digest}\n"
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT sequence=1 revision=1\n"
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED sequence=1\n"
        )
        report = {
            "status": "ok",
            "login": {
                "playerAction": {
                    "position": [39, 70, 53],
                    "keepAliveResponseMonotonicNs": [
                        started_ns + 2,
                        durability_started_ns + 2_000_000_000,
                        participant_started_ns + 2_000_000_000,
                    ],
                    "keepAliveResponses": [
                        {"id": 123, "monotonicNs": started_ns + 2},
                        {"id": 456, "monotonicNs": durability_started_ns + 2_000_000_000},
                        {"id": 789, "monotonicNs": participant_started_ns + 2_000_000_000},
                    ],
                }
            },
        }

        with self.assertRaisesRegex(RuntimeError, "Server thread was blocked"):
            smoke.verify_live_tick_region_write_delay(output, report)

        output = output.replace("java.lang.Thread.State: WAITING", "java.lang.Thread.State: RUNNABLE")
        output = output.replace("at java.util.concurrent.CompletableFuture.join(CompletableFuture.java:1)\n", "")

        release_line = "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED sequence=1\n"
        participant_readback_line = (
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED sequence=1 revision=1 "
            "participant_file_force=true participant_directory_force=true persisted_state_readback=true "
            "participant_wal_cleared=true candidate_atomic_publish=true canonical_path_readback=true "
            "region_file_force=true region_directory_force=true "
            "worker_thread=rsfabric-m3-participant-durability\n"
        )
        chunk_saved_line = (
            "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED revision=1 chunk_x=2 chunk_z=3 "
            "region_worker_complete=true region_file_force=true region_directory_force=true "
            "participant_file_force=true participant_directory_force=true participant_readback=true "
            f"pending_wal_cleared=true digest={digest}\n"
        )
        receipt_artifact_line = (
            "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED revision=1 "
            "participant_file_force=true participant_directory_force=true "
            "region_file_force=true region_directory_force=true "
            "region_force_worker_completed=true exact_region_chunk_readback=true "
            f"digest={digest}\n"
        )
        durable_receipt_line = "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT sequence=1 revision=1\n"
        completed_receipt_lines = (
            participant_readback_line + chunk_saved_line + receipt_artifact_line + durable_receipt_line + release_line
        )
        output = output.replace(
            completed_receipt_lines,
            release_line + participant_readback_line + chunk_saved_line + receipt_artifact_line + durable_receipt_line,
        )
        with self.assertRaisesRegex(RuntimeError, "packet release were out of order"):
            smoke.verify_live_tick_region_write_delay(output, report)

    def test_offline_durable_inventory_callback_rejects_snapshot_before_java_action_commit(self):
        runtime_output, client_output = offline_durable_inventory_callback_action_evidence()
        runtime_output = smoke_test_move_marker_after(
            runtime_output,
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
            smoke.PLAYER_ACTION_WORLD_SNAPSHOT,
        )
        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            require_inventory_callback=True,
        )

        with self.assertRaisesRegex(RuntimeError, "ordered Rust/Java action"):
            smoke.verify_offline_durable_inventory_callback(runtime_output, action)

    def test_offline_durable_inventory_callback_requires_matching_loopback_auth_and_transport(self):
        for auth_mode, transport_address in (
            ("mode=ONLINE", "address=127.0.0.1:25565"),
            ("mode=OFFLINE", "address=127.0.0.1:25566"),
            ("mode=OFFLINE", "address=0.0.0.0:25565"),
        ):
            runtime_output, client_output = offline_durable_inventory_callback_action_evidence()
            runtime_output = runtime_output.replace("mode=OFFLINE", auth_mode, 1)
            runtime_output = runtime_output.replace("address=127.0.0.1:25565", transport_address, 1)
            action = smoke.verify_player_action_identity(
                runtime_output,
                client_output,
                require_inventory_callback=True,
            )
            with self.subTest(auth_mode=auth_mode, transport_address=transport_address):
                with self.assertRaisesRegex(RuntimeError, "explicit loopback profile"):
                    smoke.verify_offline_durable_inventory_callback(runtime_output, action)

    def test_offline_durable_inventory_callback_rejects_cross_player_playerdata(self):
        runtime_output, client_output = offline_durable_inventory_callback_action_evidence()
        runtime_output = runtime_output.replace(
            f"player_uuid={PLAYER_UUID} file_bytes=256",
            f"player_uuid={WORLD_ID} file_bytes=256",
            1,
        )
        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            require_inventory_callback=True,
        )

        with self.assertRaisesRegex(RuntimeError, "do not share one ordered Rust/Java action"):
            smoke.verify_offline_durable_inventory_callback(runtime_output, action)

    def test_offline_durable_inventory_callback_rejects_global_flush_or_mismatched_digest(self):
        for old, new in (
            ("global_flush=false", "global_flush=true"),
            (f"digest={'a' * 64} durable=true", f"digest={'b' * 64} durable=true"),
        ):
            runtime_output, client_output = offline_durable_inventory_callback_action_evidence()
            runtime_output = runtime_output.replace(old, new, 1)
            action = smoke.verify_player_action_identity(
                runtime_output,
                client_output,
                require_inventory_callback=True,
            )
            with self.assertRaisesRegex(RuntimeError, "malformed|ordered Rust/Java action"):
                smoke.verify_offline_durable_inventory_callback(runtime_output, action)

    def test_offline_durable_inventory_callback_accepts_either_stage_snapshot_log_order(self):
        for move_snapshot_after_stage in (False, True):
            with self.subTest(move_snapshot_after_stage=move_snapshot_after_stage):
                runtime_output, client_output = offline_durable_inventory_callback_action_evidence()
                if move_snapshot_after_stage:
                    runtime_output = smoke_test_move_marker_after(
                        runtime_output,
                        smoke.PLAYER_ACTION_WORLD_SNAPSHOT,
                        smoke.PLAYER_ACTION_DURABLE_COMMIT_STAGED,
                    )
                else:
                    runtime_output = smoke_test_move_marker_after(
                        runtime_output,
                        smoke.PLAYER_ACTION_DURABLE_COMMIT_STAGED,
                        smoke.PLAYER_ACTION_WORLD_SNAPSHOT,
                    )
                action = smoke.verify_player_action_identity(
                    runtime_output,
                    client_output,
                    require_inventory_callback=True,
                )
                self.assertTrue(
                    smoke.verify_offline_durable_inventory_callback(runtime_output, action)[
                        "durableReceipt"
                    ]
                )

    def test_offline_durable_inventory_reload_requires_same_world_player_and_recovery_only_mode(self):
        action_runtime, action_client = offline_durable_inventory_callback_action_evidence()
        action = smoke.verify_player_action_identity(
            action_runtime,
            action_client,
            require_inventory_callback=True,
        )
        action = smoke.verify_offline_durable_inventory_callback(action_runtime, action)
        reload_runtime, reload_client = offline_durable_inventory_callback_recovery_evidence(action)

        result = smoke.verify_offline_durable_inventory_callback_recovery(
            reload_runtime,
            reload_client,
            action,
        )

        self.assertTrue(result["recoveryOnlyCapability"])
        self.assertTrue(result["sameWorld"])
        self.assertTrue(result["worldReadbackWriteFlagFalse"])
        self.assertTrue(result["inventoryReadbackMatchesSavedPlayerdata"])
        self.assertTrue(result["newM3ActionWriteMarkersAbsent"])
        self.assertTrue(result["normalVanillaShutdownSaveCompletedAfterReadback"])

    def test_offline_durable_inventory_reload_accepts_either_dimension_save_order(self):
        action_runtime, action_client = offline_durable_inventory_callback_action_evidence()
        action = smoke.verify_player_action_identity(
            action_runtime,
            action_client,
            require_inventory_callback=True,
        )
        action = smoke.verify_offline_durable_inventory_callback(action_runtime, action)
        reload_runtime, reload_client = offline_durable_inventory_callback_recovery_evidence(action)
        end_save = next(
            line for line in reload_runtime.splitlines()
            if "Saving chunks for level" in line and "/minecraft:the_end" in line
        )
        nether_save = next(
            line for line in reload_runtime.splitlines()
            if "Saving chunks for level" in line and "/minecraft:the_nether" in line
        )
        reload_runtime = reload_runtime.replace(
            f"{end_save}\n{nether_save}",
            f"{nether_save}\n{end_save}",
            1,
        )

        result = smoke.verify_offline_durable_inventory_callback_recovery(
            reload_runtime,
            reload_client,
            action,
        )

        self.assertTrue(result["normalVanillaShutdownSaveCompletedAfterReadback"])

    def test_offline_durable_inventory_reload_requires_completion_after_every_save_event(self):
        action_runtime, action_client = offline_durable_inventory_callback_action_evidence()
        action = smoke.verify_player_action_identity(
            action_runtime,
            action_client,
            require_inventory_callback=True,
        )
        action = smoke.verify_offline_durable_inventory_callback(action_runtime, action)
        reload_runtime, reload_client = offline_durable_inventory_callback_recovery_evidence(action)
        save_markers = (
            "Saving players",
            "Saving worlds",
            "Saving chunks for level",
            "ThreadedAnvilChunkStorage: All dimensions are saved",
        )
        save_lines = [
            line for line in reload_runtime.splitlines()
            if any(marker in line for marker in save_markers)
        ]
        by_marker = {
            marker: next(line for line in save_lines if marker in line)
            for marker in (
                "Saving players",
                "Saving worlds",
                "/minecraft:overworld",
                "/minecraft:the_end",
                "/minecraft:the_nether",
                "ThreadedAnvilChunkStorage: All dimensions are saved",
            )
        }
        reordered_save_lines = [
            by_marker["/minecraft:the_end"],
            by_marker["/minecraft:the_nether"],
            by_marker["ThreadedAnvilChunkStorage: All dimensions are saved"],
            by_marker["Saving players"],
            by_marker["Saving worlds"],
            by_marker["/minecraft:overworld"],
        ]
        non_save_lines = [line for line in reload_runtime.splitlines() if line not in save_lines]
        readback_prefixes = (
            smoke.PLAYER_ACTION_PERSISTENCE_RELOADED,
            "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload ",
        )
        readback_indices = [
            index for index, line in enumerate(non_save_lines)
            if line.startswith(readback_prefixes)
        ]
        self.assertEqual(len(readback_indices), 2)
        readback_index = max(readback_indices)
        non_save_lines[readback_index + 1:readback_index + 1] = reordered_save_lines

        with self.assertRaisesRegex(RuntimeError, "normal vanilla shutdown save"):
            smoke.verify_offline_durable_inventory_callback_recovery(
                "\n".join(non_save_lines),
                reload_client,
                action,
            )

    def test_offline_durable_inventory_reload_requires_normal_save_after_readback(self):
        action_runtime, action_client = offline_durable_inventory_callback_action_evidence()
        action = smoke.verify_player_action_identity(
            action_runtime,
            action_client,
            require_inventory_callback=True,
        )
        action = smoke.verify_offline_durable_inventory_callback(action_runtime, action)
        reload_runtime, reload_client = offline_durable_inventory_callback_recovery_evidence(action)

        missing_save = "\n".join(
            line for line in reload_runtime.splitlines()
            if "Saving players" not in line
        )
        with self.assertRaisesRegex(RuntimeError, "normal vanilla shutdown save"):
            smoke.verify_offline_durable_inventory_callback_recovery(
                missing_save,
                reload_client,
                action,
            )

        save_lines = [
            line for line in reload_runtime.splitlines()
            if any(
                marker in line
                for marker in (
                    "Saving players",
                    "Saving worlds",
                    "Saving chunks for level",
                    "ThreadedAnvilChunkStorage: All dimensions are saved",
                )
            )
        ]
        reordered = [
            line for line in reload_runtime.splitlines()
            if line not in save_lines
        ]
        readback_index = next(
            index for index, line in enumerate(reordered)
            if line.startswith(smoke.PLAYER_ACTION_PERSISTENCE_RELOADED)
        )
        reordered[readback_index:readback_index] = save_lines
        with self.assertRaisesRegex(RuntimeError, "normal vanilla shutdown save"):
            smoke.verify_offline_durable_inventory_callback_recovery(
                "\n".join(reordered),
                reload_client,
                action,
            )

    def test_offline_durable_inventory_reload_rejects_new_callback_mutation(self):
        action_runtime, action_client = offline_durable_inventory_callback_action_evidence()
        action = smoke.verify_player_action_identity(
            action_runtime,
            action_client,
            require_inventory_callback=True,
        )
        action = smoke.verify_offline_durable_inventory_callback(action_runtime, action)
        reload_runtime, reload_client = offline_durable_inventory_callback_recovery_evidence(action)
        callback_commit = next(
            line for line in action_runtime.splitlines()
            if line.startswith(smoke.INVENTORY_CALLBACK_COMMITTED)
        )
        valid_summary = f"{smoke.INVENTORY_CALLBACK_SUMMARY}count=0 receipt_pending=false"
        invalid_outputs = {
            "incorrect Air view match": reload_runtime.replace(
                "block=minecraft:air state_id=0 loaded=true write=false view_match=false",
                "block=minecraft:air state_id=0 loaded=true write=false view_match=true",
                1,
            ),
            "nonzero mutation count": reload_runtime.replace(
                valid_summary,
                f"{smoke.INVENTORY_CALLBACK_SUMMARY}count=1 receipt_pending=false",
                1,
            ),
            "pending callback receipt": reload_runtime.replace(
                valid_summary,
                f"{smoke.INVENTORY_CALLBACK_SUMMARY}count=0 receipt_pending=true",
                1,
            ),
            "committed callback marker": f"{reload_runtime}\n{callback_commit}",
            "missing callback summary": reload_runtime.replace(f"\n{valid_summary}", "", 1),
        }
        for reason, runtime_output in invalid_outputs.items():
            with self.subTest(reason=reason):
                with self.assertRaisesRegex(RuntimeError, "offline durable restart"):
                    smoke.verify_offline_durable_inventory_callback_recovery(
                        runtime_output,
                        reload_client,
                        action,
                    )

    def test_offline_durable_inventory_reload_rejects_wrong_revision_or_new_write(self):
        action_runtime, action_client = offline_durable_inventory_callback_action_evidence()
        action = smoke.verify_player_action_identity(
            action_runtime,
            action_client,
            require_inventory_callback=True,
        )
        action = smoke.verify_offline_durable_inventory_callback(action_runtime, action)
        reload_runtime, reload_client = offline_durable_inventory_callback_recovery_evidence(action)
        wrong_revision = reload_runtime.replace("sequence=374 revision=1", "sequence=374 revision=2")
        with self.assertRaisesRegex(RuntimeError, "offline durable restart"):
            smoke.verify_offline_durable_inventory_callback_recovery(
                wrong_revision,
                reload_client,
                action,
            )
        with self.assertRaisesRegex(RuntimeError, "offline durable restart"):
            smoke.verify_offline_durable_inventory_callback_recovery(
                reload_runtime + f"\n{smoke.PLAYER_ACTION_WORLD_SNAPSHOT}unexpected\n",
                reload_client,
                action,
            )
        malformed_session = reload_runtime.replace(
            f"{smoke.SESSION_COMPLETE} generation=",
            f"{smoke.SESSION_COMPLETE}generation=",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "exact Air/Diamond readbacks"):
            smoke.verify_offline_durable_inventory_callback_recovery(
                malformed_session,
                reload_client,
                action,
            )

    def test_offline_durable_inventory_cli_profiles_are_mutually_exclusive(self):
        result = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--server-directory",
                "/fixture-not-read",
                "--player-inventory-callback-and-reload",
                "--player-durable-inventory-callback-and-reload",
            ],
            capture_output=True,
            text=True,
            check=False,
        )

        self.assertNotEqual(0, result.returncode)
        self.assertIn("profiles are mutually exclusive", result.stderr)

        delay_and_success = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--server-directory",
                "/fixture-not-read",
                "--player-durable-inventory-callback-and-reload",
                "--player-durable-inventory-callback-live-tick-save-delay-and-reload",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertNotEqual(0, delay_and_success.returncode)
        self.assertIn("profiles are mutually exclusive", delay_and_success.stderr)

    def test_offline_region_force_failure_cli_requires_its_exact_profile_boundary(self):
        missing_boundary = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--server-directory",
                "/fixture-not-read",
                "--player-durable-inventory-callback-region-force-failure-and-reload",
            ],
            capture_output=True,
            text=True,
            check=False,
        )

        self.assertNotEqual(0, missing_boundary.returncode)
        self.assertIn("requires --region-force-failure-boundary", missing_boundary.stderr)

        boundary_without_profile = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--server-directory",
                "/fixture-not-read",
                "--region-force-failure-boundary",
                "region-file",
            ],
            capture_output=True,
            text=True,
            check=False,
        )

        self.assertNotEqual(0, boundary_without_profile.returncode)
        self.assertIn("requires the region-force-failure profile", boundary_without_profile.stderr)

    def test_rejects_a_client_inventory_packet_with_a_different_item_id(self):
        runtime_output, client_output = action_evidence(with_inventory_callback=True)
        client_output = client_output.replace("item_id=977 count=1", "item_id=978 count=1")

        with self.assertRaisesRegex(RuntimeError, "differ"):
            smoke.verify_player_action_identity(
                runtime_output,
                client_output,
                require_inventory_callback=True,
            )

        runtime_output, client_output = action_evidence(before_state_id=518)
        with self.assertRaisesRegex(RuntimeError, "do not share one world/player/action identity"):
            smoke.verify_player_action_identity(runtime_output, client_output)

    def test_online_auth_requires_exact_rust_and_java_identity_and_clean_session_close(self):
        output = "\n".join(
            (
                "RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile=OnlineTransportOnly "
                "mode=ONLINE bind=127.0.0.1:25565 proxy_ip_validation=false",
                "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
                "authority=one-leased-world owner=java transport=Rust "
                "profile=online-authenticated-transport-only",
                f"{smoke.RUST_AUTHENTICATED}generation=1 uuid={PLAYER_UUID} "
                "username=M3Online remote=127.0.0.1:50123",
                f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid={PLAYER_UUID} username=M3Online",
                f"{smoke.RUST_PLAYER_BOUND}generation=1 uuid={PLAYER_UUID} username=M3Online "
                "players=1 remote=/127.0.0.1:0 handler=net.minecraft.class_3244",
                f"{smoke.RUST_PLAYER_COMPLETE}generation=1 uuid={PLAYER_UUID} username=M3Online "
                "rust_packets_to_java=31 java_packets_to_rust=10 java_outbound_bytes=4096 "
                "rust_disconnect=true java_close=true",
                f"{smoke.RUST_PLAYER_RETIRED}generation=1 uuid={PLAYER_UUID} username=M3Online "
                "rust_packets_to_java=31 java_packets_to_rust=10 java_outbound_bytes=4096 "
                "rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
                "rust_grants=12 java_acks=12 failure=None driver=rust-tick-permit-scheduler",
            )
        )
        client_report = {
            "serverAddress": "127.0.0.1:25565",
            "realClientLoginAndWorldLoadPassed": False,
            "clientConnectionObserved": True,
            "connectionLogMarker": "Connecting to 127.0.0.1, 25565",
            "visualWorldLoadReview": "REQUIRED",
            "licensedProfileUsernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
            "licensedProfileUuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "screenshot": "/persistent/real-client.xwd",
            "screenshotSha256": "a" * 64,
            "clientLogSha256": "b" * 64,
        }

        evidence = smoke.verify_online_authenticated_player_session(output, client_report)

        self.assertTrue(evidence["authenticatedRustProfileOpenedAsExactJavaPlayer"])
        self.assertTrue(evidence["playerIdentity"]["rustJavaSessionIdentityMatched"])
        self.assertEqual(1, evidence["playerIdentity"]["generation"])
        self.assertEqual(12, evidence["rustTickGrantsAtSessionComplete"])
        self.assertTrue(evidence["sessionClosedOnBothSides"])
        self.assertTrue(evidence["playerIdentity"]["licensedProfileUsernameMatched"])
        self.assertTrue(evidence["playerIdentity"]["licensedProfileUuidMatched"])

    def test_unknown_callback_readback_mismatch_requires_exact_fail_closed_shutdown(self):
        sequence = 816
        runtime_output = "\n".join(
            (
                "RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile=OnlineDurableGlassBreak "
                "mode=ONLINE bind=127.0.0.1:25565 proxy_ip_validation=false",
                "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
                "authority=one-leased-world owner=java transport=Rust "
                "profile=online-authenticated-durable-one-glass-break-with-rust-receipt",
                f"{smoke.RUST_AUTHENTICATED}generation=1 uuid={PLAYER_UUID} "
                "username=M3Online remote=127.0.0.1:50123",
                f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid={PLAYER_UUID} username=M3Online",
                f"{smoke.RUST_PLAYER_BOUND}generation=1 uuid={PLAYER_UUID} username=M3Online "
                "players=1 remote=/127.0.0.1:0 handler=net.minecraft.class_3244",
                f"{smoke.TRANSPORT_READY} rust_clock_opportunities=40 clock_matched_grants=40 "
                "rust_grants=40 java_acks=40 address=127.0.0.1:25565",
                "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED "
                f"tick_sequence=805 operation_sequence=1 generation=1 "
                f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} durable_receipt=true",
                "RS_FABRIC_M3_WORLD_TIME_PERSISTENCE_QUARANTINED "
                f"sequence={sequence} reason=java-world-cell-write-could-not-be-admitted",
                "RS_FABRIC_M3_TICK_STOPPED reason=post-commit-save-fence-rejected "
                f"sequence={sequence}",
                f"RS_FABRIC_M3_PLAYER_SAVE_QUARANTINED scope=all sequence={sequence}",
                f"RS_FABRIC_M3_PLAYER_SAVE_QUARANTINED scope=single:{PLAYER_UUID} sequence={sequence}",
                "RS_FABRIC_M3_SERVER_SAVE_QUARANTINED "
                f"sequence={sequence} flush=true reason=unacknowledged-world-time",
                "RS_FABRIC_M3_QUARANTINED_SHUTDOWN_CHUNK_DRAIN_SKIPPED "
                f"sequence={sequence} pending_chunks=true chunk_serialization=blocked",
                "RS_FABRIC_M3_QUARANTINED_CHUNK_BATCH_SAVE_SKIPPED "
                f"sequence={sequence} flush=true dimension=minecraft:overworld "
                "chunks=all persistence=blocked",
                "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=0 "
                "reason=Minecraft_server_stopped",
                "RS_FABRIC_M3_ERROR_SHUTDOWN_COMPLETE server_stopped=true "
                f"shutdown=already-stopped acknowledged_ticks=Some({sequence}) "
                "stop_error=None observation_error=None",
                "PHASE4_SMOKE_FAILED M3 Rust player sessions ended outside the accepted boundary: "
                "ready=true stop_requested=false active_session=true completed_sessions=0 required_sessions=1 "
                f"clock_opportunities={sequence} clock_matched_grants={sequence} grants={sequence} "
                f"acknowledgements={sequence} minimum_grant_interval_micros=Some(50078) "
                "required_interval_micros=50000 accepted_action_receipts=1 "
                "required_action_receipts=Some(1) tick_failure=None; M3 server shutdown=already-stopped, "
                f"acknowledged_ticks=Some({sequence}), stop_error=None, observation_error=None",
            )
        ) + "\n"
        client_report = {
            "serverAddress": "127.0.0.1:25565",
            "clientConnectionObserved": True,
            "connectionLogMarker": "Connecting to 127.0.0.1, 25565",
            "visualWorldLoadReview": "REQUIRED",
            "licensedProfileUsernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
            "licensedProfileUuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "screenshot": "/persistent/real-client.xwd",
            "screenshotSha256": "a" * 64,
            "clientLogSha256": "b" * 64,
            "expectedRuntimeExitCode": 1,
            "runtimeExitCodeAfterAction": 1,
            "playerAction": {"performed": True},
        }

        evidence = smoke.verify_online_authenticated_player_session(
            runtime_output,
            client_report,
            player_action=True,
            durable_player_action=True,
            unknown_world_callback_handoff=True,
            world_handoff_failure=True,
        )

        self.assertFalse(evidence["sessionClosedOnBothSides"])
        self.assertTrue(evidence["expectedProcessHaltAfterAction"])
        self.assertEqual(40, evidence["rustTickGrantsAtTransportReady"])
        self.assertEqual(40, evidence["javaTickAcknowledgementsAtTransportReady"])
        with self.assertRaisesRegex(RuntimeError, "exact post-receipt tick boundary"):
            smoke.verify_online_authenticated_player_session(
                runtime_output.replace(
                    f"sequence={sequence} flush=true reason=unacknowledged-world-time",
                    f"sequence={sequence + 1} flush=true reason=unacknowledged-world-time",
                ),
                client_report,
                player_action=True,
                durable_player_action=True,
                unknown_world_callback_handoff=True,
                world_handoff_failure=True,
            )
        with self.assertRaisesRegex(RuntimeError, "fail-closed runtime exit"):
            smoke.verify_online_authenticated_player_session(
                runtime_output,
                {**client_report, "runtimeExitCodeAfterAction": 0},
                player_action=True,
                durable_player_action=True,
                unknown_world_callback_handoff=True,
                world_handoff_failure=True,
            )

    def test_online_authenticated_prism_break_matches_rust_receipt_and_java_projection(self):
        output = "\n".join(
            (
                "RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile=OnlineGlassBreak "
                "mode=ONLINE bind=127.0.0.1:25565 proxy_ip_validation=false",
                "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
                "authority=one-leased-world owner=java transport=Rust "
                "profile=online-authenticated-one-glass-break-with-rust-receipt",
                f"{smoke.WORLD_READY} world_id={WORLD_ID} level=online-action-world marker_prepared=false "
                "marker_registered=false owner=java",
                f"{smoke.RUST_AUTHENTICATED}generation=1 uuid={PLAYER_UUID} "
                "username=M3Online remote=127.0.0.1:50123",
                f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid={PLAYER_UUID} username=M3Online",
                f"{smoke.RUST_PLAYER_BOUND}generation=1 uuid={PLAYER_UUID} username=M3Online players=1 "
                "remote=/127.0.0.1:0 handler=net.minecraft.class_3244",
                f"{smoke.SESSION_COMPLETE} generation=1 uuid={PLAYER_UUID} username=M3Online "
                "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 "
                "rust_disconnect=true java_close=true",
                f"{smoke.RUST_PLAYER_RETIRED}generation=1 uuid={PLAYER_UUID} username=M3Online "
                "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 "
                "rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
                "rust_grants=12 java_acks=12 failure=None driver=rust-tick-permit-scheduler",
                f"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id={WORLD_ID} epoch={EPOCH} "
                f"operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 uuid={PLAYER_UUID} "
                "dimension=minecraft:overworld "
                f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
                "expected=minecraft:glass result=minecraft:air state_id=0 "
                "vanilla_handler=true server_thread=true durable=false",
                f"RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE generation=1 uuid={PLAYER_UUID} "
                f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
                "from=minecraft:glass from_state_id=519 to=minecraft:air to_state_id=0 "
                "same_world=true players=1",
                f"{smoke.PLAYER_ACTION_WORLD_SNAPSHOT}world_id={WORLD_ID} epoch={EPOCH} "
                f"idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} sequence=374 generation=1 "
                f"player_uuid={PLAYER_UUID} dimension=minecraft:overworld "
                f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} block=minecraft:air state_id=0 "
                f"action_receipt=v1:1:{ACTION_IDEMPOTENCY_KEY}:2:3:minecraft:glass:519 "
                "inventory_callback_receipt=none",
                smoke.PLAYER_ACTION_RECEIPTS_ACCEPTED,
                "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=1 "
                "world_change=true action_transaction_committed=true",
            )
        )
        client_report = {
            "serverAddress": "127.0.0.1:25565",
            "realClientLoginAndWorldLoadPassed": False,
            "clientConnectionObserved": True,
            "connectionLogMarker": "Connecting to 127.0.0.1, 25565",
            "visualWorldLoadReview": "REQUIRED",
            "licensedProfileUsernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
            "licensedProfileUuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "screenshot": "/persistent/real-client.xwd",
            "screenshotSha256": "a" * 64,
            "clientLogSha256": "b" * 64,
            "playerAction": {
                "performed": True,
                "button": "left",
                "target": "window-center",
                "holdSeconds": 1.0,
            },
        }

        auth_evidence = smoke.verify_online_authenticated_player_session(
            output, client_report, player_action=True
        )
        action_evidence = smoke.verify_online_authenticated_player_action(
            output, client_report, auth_evidence
        )

        self.assertEqual([*POSITION], action_evidence["position"])
        self.assertEqual(hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(), action_evidence["playerUuidSha256"])
        self.assertEqual("minecraft:glass", action_evidence["beforeBlock"])
        self.assertEqual("minecraft:air", action_evidence["afterBlock"])
        self.assertFalse(action_evidence["durableReceipt"])

        durable_profile_output = output.replace(
            "profile=OnlineGlassBreak", "profile=OnlineDurableGlassBreak"
        ).replace(
            "profile=online-authenticated-one-glass-break-with-rust-receipt",
            "profile=online-authenticated-durable-one-glass-break-with-rust-receipt",
        )
        durable_auth = smoke.verify_online_authenticated_player_session(
            durable_profile_output,
            client_report,
            player_action=True,
            durable_player_action=True,
        )
        self.assertTrue(durable_auth["authenticatedRustProfileOpenedAsExactJavaPlayer"])

    def test_online_authenticated_inventory_callback_correlates_exact_rust_java_and_playerdata_receipts(self):
        output, client_report = online_inventory_callback_action_evidence()
        auth = smoke.verify_online_authenticated_player_session(
            output,
            client_report,
            player_action=True,
            inventory_callback_player_action=True,
        )
        action = smoke.verify_online_authenticated_player_action(
            output,
            client_report,
            auth,
            inventory_callback=True,
        )

        self.assertEqual("minecraft:air", action["afterBlock"])
        self.assertFalse(action["durableReceipt"])
        self.assertTrue(action["inventoryCallback"]["sameActionIdentity"])
        self.assertTrue(action["inventoryCallback"]["exactAuthenticatedPlayerAndWorld"])
        self.assertEqual("minecraft:diamond", action["inventoryCallback"]["after"]["item"])
        self.assertEqual(1, action["inventoryCallback"]["after"]["count"])
        self.assertTrue(action["inventoryCallback"]["playerDataFileReadback"]["normalSaveReadback"])
        self.assertTrue(action["inventoryCallback"]["playerDataFileReadback"]["playerUuidMatch"])
        self.assertEqual(64, len(action["inventoryCallback"]["playerDataFileReadback"]["sha256"]))
        self.assertNotIn("clientObservedPacketId", action["inventoryCallback"])

        with self.assertRaisesRegex(RuntimeError, "exact single-diamond inventory callback receipt"):
            smoke.verify_online_authenticated_player_action(
                output.replace("minecraft:diamond:1", "minecraft:emerald:1"),
                client_report,
                auth,
                inventory_callback=True,
            )
        with self.assertRaisesRegex(RuntimeError, "inventory durability profile"):
            smoke.verify_online_authenticated_player_action(
                output,
                client_report,
                auth,
                durable=True,
                inventory_callback=True,
            )

    def test_online_authenticated_inventory_callback_rejects_mismatched_action_identity_and_registry_ids(self):
        output, client_report = online_inventory_callback_action_evidence()
        auth = smoke.verify_online_authenticated_player_session(
            output,
            client_report,
            player_action=True,
            inventory_callback_player_action=True,
        )
        callback_row = next(
            line
            for line in output.splitlines()
            if line.startswith(smoke.INVENTORY_CALLBACK_COMMITTED)
        )
        callback_id = "rsfabric_m3_inventory_probe:player_block_break_after"
        cases = (
            ("world", f"world_id={WORLD_ID}", "world_id=other-world"),
            ("epoch", f"epoch={EPOCH}", "epoch=other-epoch"),
            ("operation sequence", "operation_sequence=1", "operation_sequence=2"),
            (
                "idempotency key",
                f"idempotency_key={ACTION_IDEMPOTENCY_KEY}",
                "idempotency_key=other-action-key",
            ),
            ("generation", "generation=1", "generation=2"),
            (
                "player UUID",
                f"uuid={PLAYER_UUID}",
                "uuid=00000000-0000-0000-0000-000000000001",
            ),
            ("callback ID", f"callback_id={callback_id}", "callback_id=other:callback"),
            ("inventory packet ID", "inventory_packet_id=18", "inventory_packet_id=19"),
            ("Diamond item ID", "item_id=764", "item_id=765"),
        )

        for label, before, after in cases:
            with self.subTest(mismatch=label):
                self.assertIn(before, callback_row)
                malformed_callback = callback_row.replace(before, after, 1)
                malformed_output = output.replace(callback_row, malformed_callback, 1)
                with self.assertRaisesRegex(
                    RuntimeError,
                    "online Rust inventory receipt, Fabric callback, exact player inventory, and registered Mod evidence diverged",
                ):
                    smoke.verify_online_authenticated_player_action(
                        malformed_output,
                        client_report,
                        auth,
                        inventory_callback=True,
                    )

    def test_online_authenticated_inventory_callback_requires_exact_playerdata_file_readback(self):
        output, client_report = online_inventory_callback_action_evidence()
        auth = smoke.verify_online_authenticated_player_session(
            output,
            client_report,
            player_action=True,
            inventory_callback_player_action=True,
        )
        marker = "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK "
        row = next(line for line in output.splitlines() if line.startswith(marker))
        for label, bad in (
            ("missing", output.replace(row + "\n", "", 1)),
            ("wrong player", output.replace(row, row.replace(f"uuid={PLAYER_UUID}", "uuid=00000000-0000-0000-0000-000000000001", 1), 1)),
            ("wrong operation", output.replace(row, row.replace("operation_sequence=1", "operation_sequence=2", 1), 1)),
            ("bad digest", output.replace(row, row.replace("sha256=" + "c" * 64, "sha256=invalid", 1), 1)),
        ):
            with self.subTest(readback=label):
                with self.assertRaisesRegex(
                    RuntimeError,
                    "online Rust inventory receipt, Fabric callback, exact player inventory, and registered Mod evidence diverged",
                ):
                    smoke.verify_online_authenticated_player_action(
                        bad,
                        client_report,
                        auth,
                        inventory_callback=True,
                    )

    def test_online_inventory_callback_rejects_action_commit_before_callback_order(self):
        output, client_report = online_inventory_callback_action_evidence()
        auth = smoke.verify_online_authenticated_player_session(
            output,
            client_report,
            player_action=True,
            inventory_callback_player_action=True,
        )
        lines = output.splitlines()
        callback_line = next(
            line for line in lines if line.startswith(smoke.INVENTORY_CALLBACK_COMMITTED)
        )
        lines.remove(callback_line)
        commit_index = next(
            index
            for index, line in enumerate(lines)
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
        )
        lines.insert(commit_index + 1, callback_line)

        with self.assertRaisesRegex(
            RuntimeError,
            "online inventory callback must precede its Java action commit, accepted Rust snapshot",
        ):
            smoke.verify_online_authenticated_player_action(
                "\n".join(lines),
                client_report,
                auth,
                inventory_callback=True,
            )

    def test_online_inventory_callback_rejects_playerdata_readback_before_rust_acceptance(self):
        output, client_report = online_inventory_callback_action_evidence()
        auth = smoke.verify_online_authenticated_player_session(
            output,
            client_report,
            player_action=True,
            inventory_callback_player_action=True,
        )
        lines = output.splitlines()
        readback_line = next(
            line
            for line in lines
            if line.startswith("RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK ")
        )
        lines.remove(readback_line)
        snapshot_index = next(
            index
            for index, line in enumerate(lines)
            if line.startswith(smoke.PLAYER_ACTION_WORLD_SNAPSHOT)
        )
        lines.insert(snapshot_index, readback_line)

        with self.assertRaisesRegex(
            RuntimeError,
            "online inventory callback must precede its Java action commit, accepted Rust snapshot",
        ):
            smoke.verify_online_authenticated_player_action(
                "\n".join(lines),
                client_report,
                auth,
                inventory_callback=True,
            )

    def test_online_authenticated_inventory_callback_rejects_profile_confusion(self):
        output, client_report = online_inventory_callback_action_evidence()
        with self.assertRaisesRegex(RuntimeError, "loopback binding"):
            smoke.verify_online_authenticated_player_session(
                output, client_report, player_action=True
            )
        with self.assertRaisesRegex(RuntimeError, "non-durable client action"):
            smoke.verify_online_authenticated_player_session(
                output,
                client_report,
                player_action=True,
                durable_player_action=True,
                inventory_callback_player_action=True,
            )

    def test_online_authenticated_prism_break_rejects_java_or_account_identity_divergence(self):
        output = "\n".join(
            (
                f"{smoke.WORLD_READY} world_id={WORLD_ID} level=online-action-world "
                "marker_prepared=false marker_registered=false owner=java",
                f"{smoke.PLAYER_ACTION_WORLD_SNAPSHOT}"
                f"world_id={WORLD_ID} epoch={EPOCH} idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} "
                f"sequence=374 generation=1 player_uuid={PLAYER_UUID} dimension=minecraft:overworld "
                f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} block=minecraft:air state_id=0 "
                f"action_receipt=v1:1:{ACTION_IDEMPOTENCY_KEY}:2:3:minecraft:glass:519",
                f"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id={WORLD_ID} epoch={EPOCH} "
                f"operation_sequence=1 idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 uuid={PLAYER_UUID} "
                "dimension=minecraft:overworld "
                f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
                "expected=minecraft:glass result=minecraft:air state_id=0 vanilla_handler=true "
                "server_thread=true durable=false",
                f"RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE generation=1 uuid={PLAYER_UUID} "
                f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
                "from=minecraft:glass from_state_id=519 to=minecraft:air to_state_id=0 "
                "same_world=true players=1",
                smoke.PLAYER_ACTION_RECEIPTS_ACCEPTED,
                "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=1 "
                "world_change=true action_transaction_committed=true",
            )
        )
        client_report = {
            "playerAction": {
                "performed": True,
                "button": "left",
                "target": "window-center",
                "holdSeconds": 1.0,
            },
        }
        auth_evidence = {
            "playerIdentity": {
                "generation": 1,
                "uuidSha256": "0" * 64,
            }
        }
        with self.assertRaisesRegex(RuntimeError, "online Prism identity"):
            smoke.verify_online_authenticated_player_action(output, client_report, auth_evidence)

    def test_online_authenticated_durable_prism_break_correlates_forced_receipt_and_gate_release(self):
        runtime_output, _, client_report, auth_evidence = durable_action_evidence()

        evidence = smoke.verify_online_authenticated_player_action(
            runtime_output, client_report, auth_evidence, durable=True
        )

        self.assertTrue(evidence["durableReceipt"])
        self.assertTrue(evidence["durableCommit"]["initialBaselineForcedAndReadBack"])
        self.assertEqual(1, evidence["durableCommit"]["durableRevision"])
        self.assertTrue(evidence["durableCommit"]["regionAndParticipantReadback"])
        self.assertTrue(evidence["durableCommit"]["clientPacketsReleasedAfterDurableReceipt"])

    def test_unknown_callback_failure_accepts_durable_world_receipt_without_session_completion_receipt(self):
        runtime_output, _, client_report, auth_evidence = durable_action_evidence()
        runtime_output = runtime_output.replace(smoke.PLAYER_ACTION_RECEIPTS_ACCEPTED, "")
        client_report["playerAction"]["holdSeconds"] = smoke.ONLINE_UNKNOWN_WORLD_CALLBACK_ACTION_HOLD_SECONDS

        evidence = smoke.verify_online_authenticated_player_action(
            runtime_output,
            client_report,
            auth_evidence,
            durable=True,
            unknown_world_callback=True,
            unknown_world_callback_failure=True,
        )

        self.assertTrue(evidence["durableReceipt"])
        self.assertEqual("minecraft:air", evidence["afterBlock"])
        self.assertEqual(1, evidence["durableCommit"]["durableRevision"])
        with self.assertRaisesRegex(RuntimeError, "requires its matching durable world-action profile"):
            smoke.verify_online_authenticated_player_action(
                runtime_output,
                client_report,
                auth_evidence,
                durable=True,
                unknown_world_callback_failure=True,
            )

    def test_online_authenticated_durable_fabric_callback_correlates_exact_gold_route(self):
        runtime_output, _, client_report, auth_evidence = durable_fabric_callback_action_evidence()
        port = 25565
        auth_lines = (
            f"{smoke.ONLINE_AUTH_MODE}profile=OnlineDurableFabricCallbackGlassBreak "
            f"mode=ONLINE bind=127.0.0.1:{port} proxy_ip_validation=false",
            "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED launch=FabricInstaller "
            "authority=one-leased-world owner=java transport=Rust "
            "profile=online-authenticated-durable-fabric-callback-glass-break-with-rust-receipt",
            f"{smoke.RUST_AUTHENTICATED}generation=1 uuid={PLAYER_UUID} "
            "username=M3Online remote=127.0.0.1:50123",
            f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid={PLAYER_UUID} username=M3Online",
            f"{smoke.RUST_PLAYER_BOUND}generation=1 uuid={PLAYER_UUID} username=M3Online "
            "players=1 remote=/127.0.0.1:0 handler=net.minecraft.class_3244",
            f"{smoke.RUST_PLAYER_RETIRED}generation=1 uuid={PLAYER_UUID} username=M3Online "
            "rust_packets_to_java=40 java_packets_to_rust=20 java_outbound_bytes=800 "
            "rust_disconnect=true java_close=true",
            "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
            "rust_grants=12 java_acks=12 failure=None driver=rust-tick-permit-scheduler",
        )
        runtime_output = "\n".join(auth_lines) + "\n" + runtime_output
        client_report.update(
            {
                "serverAddress": f"127.0.0.1:{port}",
                "realClientLoginAndWorldLoadPassed": False,
                "clientConnectionObserved": True,
                "connectionLogMarker": f"Connecting to 127.0.0.1, {port}",
                "visualWorldLoadReview": "REQUIRED",
                "licensedProfileUsernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
                "licensedProfileUuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
                "screenshot": "/persistent/real-client.xwd",
                "screenshotSha256": "a" * 64,
                "clientLogSha256": "b" * 64,
            }
        )

        auth = smoke.verify_online_authenticated_player_session(
            runtime_output,
            client_report,
            player_action=True,
            durable_player_action=True,
            fabric_callback_player_action=True,
        )
        evidence = smoke.verify_online_authenticated_player_action(
            runtime_output,
            client_report,
            auth,
            durable=True,
            fabric_callback=True,
        )

        self.assertTrue(auth["authenticatedRustProfileOpenedAsExactJavaPlayer"])
        self.assertEqual("minecraft:gold_block", evidence["afterBlock"])
        self.assertGreater(evidence["afterStateId"], 0)
        self.assertTrue(evidence["durableCommit"]["clientPacketsReleasedAfterDurableReceipt"])
        self.assertEqual("PlayerBlockBreakEvents.AFTER", evidence["fabricCallback"]["registeredEvent"])
        self.assertEqual(1, evidence["fabricCallback"]["callbackMutationCount"])
        self.assertTrue(evidence["fabricCallback"]["rustOneShotGoldWriteAuthorized"])

    def test_online_durable_fabric_callback_requires_exact_registered_rust_authority_and_order(self):
        runtime_output, _, client_report, auth_evidence = durable_fabric_callback_action_evidence()
        missing_grant = runtime_output.replace(
            next(line for line in runtime_output.splitlines()
                 if line.startswith("RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED ")),
            "",
        )
        with self.assertRaisesRegex(RuntimeError, "exact registered Fabric AFTER callback"):
            smoke.verify_online_authenticated_player_action(
                missing_grant, client_report, auth_evidence, durable=True, fabric_callback=True
            )

        wrong_event = runtime_output.replace(
            "event=PlayerBlockBreakEvents.AFTER",
            "event=PlayerBlockBreakEvents.BEFORE",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "exact registered Fabric AFTER callback"):
            smoke.verify_online_authenticated_player_action(
                wrong_event, client_report, auth_evidence, durable=True, fabric_callback=True
            )

        mutation = next(line for line in runtime_output.splitlines()
                        if line.startswith("RS_FABRIC_M3_FABRIC_MOD_MUTATION event="))
        reordered = runtime_output.replace(f"{mutation}\n", "", 1)
        commit_end = reordered.index("\n", reordered.index("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "))
        reordered = reordered[:commit_end] + f"\n{mutation}" + reordered[commit_end:]
        with self.assertRaisesRegex(RuntimeError, "out of order"):
            smoke.verify_online_authenticated_player_action(
                reordered, client_report, auth_evidence, durable=True, fabric_callback=True
            )

    def test_online_durable_fabric_callback_auth_profile_is_not_confused_with_air_action(self):
        runtime_output, _, client_report, _ = durable_fabric_callback_action_evidence()
        runtime_output += "\n" + "\n".join(
            (
                f"{smoke.ONLINE_AUTH_MODE}profile=OnlineDurableFabricCallbackGlassBreak "
                "mode=ONLINE bind=127.0.0.1:25565 proxy_ip_validation=false",
                "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED profile="
                "online-authenticated-durable-one-glass-break-with-rust-receipt",
            )
        )
        with self.assertRaisesRegex(RuntimeError, "requested online-authenticated profile"):
            smoke.verify_online_authenticated_player_session(
                runtime_output,
                client_report,
                player_action=True,
                durable_player_action=True,
                fabric_callback_player_action=True,
            )

    def test_online_authenticated_durable_prism_break_requires_exact_saved_before_state(self):
        runtime_output, _, client_report, auth_evidence = durable_action_evidence()
        missing_baseline = runtime_output.replace(
            next(line for line in runtime_output.splitlines()
                 if line.startswith(smoke.PLAYER_ACTION_BASELINE_PREPARED)),
            "",
        )
        with self.assertRaisesRegex(RuntimeError, "requires one exact-player Glass baseline"):
            smoke.verify_online_authenticated_player_action(
                missing_baseline, client_report, auth_evidence, durable=True
            )

        wrong_before_state = runtime_output.replace(
            "block=minecraft:glass state_id=519 region_file_force=true",
            "block=minecraft:glass state_id=518 region_file_force=true",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "identities do not match"):
            smoke.verify_online_authenticated_player_action(
                wrong_before_state, client_report, auth_evidence, durable=True
            )

    def test_online_authenticated_durable_action_rejects_receipt_digest_mismatch_and_duplicate_gate(self):
        runtime_output, _, client_report, auth_evidence = durable_action_evidence()
        mismatched_digest = runtime_output.replace(
            f"digest={'a' * 64} durable=true", f"digest={'b' * 64} durable=true", 1
        )
        with self.assertRaisesRegex(RuntimeError, "durable receipt/gate identities"):
            smoke.verify_online_authenticated_player_action(
                mismatched_digest, client_report, auth_evidence, durable=True
            )

        duplicate_gate = runtime_output + "\n" + next(
            line
            for line in runtime_output.splitlines()
            if line.startswith(smoke.PLAYER_ACTION_DURABILITY_GATE_ARMED)
        )
        with self.assertRaisesRegex(RuntimeError, "exactly one armed packet gate"):
            smoke.verify_online_authenticated_player_action(
                duplicate_gate, client_report, auth_evidence, durable=True
            )

        missing_capability = runtime_output.replace(
            f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}"
            "java_policy_enabled=true recovery_only=false\n",
            "",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "explicitly enable the durable"):
            smoke.verify_online_authenticated_player_action(
                missing_capability, client_report, auth_evidence, durable=True
            )

    def test_online_authenticated_durable_action_rejects_receipt_before_region_acceptance(self):
        runtime_output, _, client_report, auth_evidence = durable_action_evidence()
        accepted = (
            f"{smoke.WORLD_COMMIT_DURABLE_ACCEPTED}sequence=374 revision=1 durable_revision=1"
        )
        receipt_scope = next(
            line for line in runtime_output.splitlines() if line.startswith(smoke.WORLD_DURABLE_RECEIPT_SCOPE)
        )
        receipt = next(
            line for line in runtime_output.splitlines() if line.startswith(smoke.WORLD_DURABLE_RECEIPT)
        )
        reordered = runtime_output.replace(
            f"{accepted}\n{receipt_scope}\n{receipt}",
            f"{receipt}\n{receipt_scope}\n{accepted}",
            1,
        )

        with self.assertRaisesRegex(RuntimeError, "out of order"):
            smoke.verify_online_authenticated_player_action(
                reordered, client_report, auth_evidence, durable=True
            )

    def test_online_auth_fails_closed_on_identity_auth_mode_tick_or_client_evidence_mismatch(self):
        client_report = {
            "serverAddress": "127.0.0.1:25565",
            "realClientLoginAndWorldLoadPassed": True,
            "clientConnectionObserved": True,
            "connectionLogMarker": "Connecting to 127.0.0.1, 25565",
            "visualWorldLoadReview": "REQUIRED",
            "licensedProfileUsernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
            "licensedProfileUuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "screenshot": "/persistent/real-client.xwd",
            "screenshotSha256": "a" * 64,
            "clientLogSha256": "b" * 64,
        }
        output = "\n".join(
            (
                "RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE profile=OnlineTransportOnly "
                "mode=ONLINE bind=127.0.0.1:25565 proxy_ip_validation=false",
                "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_STARTED profile=online-authenticated-transport-only",
                f"{smoke.RUST_AUTHENTICATED}generation=1 uuid={PLAYER_UUID} username=M3Online remote=127.0.0.1:50123",
                f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid={PLAYER_UUID} username=M3Online",
                f"{smoke.RUST_PLAYER_BOUND}generation=1 uuid={PLAYER_UUID} username=M3Online players=1",
                f"{smoke.RUST_PLAYER_COMPLETE}generation=1 uuid={PLAYER_UUID} username=M3Online rust_disconnect=true java_close=true",
                f"{smoke.RUST_PLAYER_RETIRED}generation=1 uuid={PLAYER_UUID} username=M3Online rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session rust_grants=12 java_acks=11",
            )
        )

        with self.assertRaisesRegex(RuntimeError, "Rust and Java session identities diverged"):
            smoke.verify_online_authenticated_player_session(
                output.replace(f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid={PLAYER_UUID}",
                               f"{smoke.RUST_PLAYER_OPENED}generation=1 uuid=11111111-2222-3333-4444-555555555555"),
                client_report,
            )
        with self.assertRaisesRegex(RuntimeError, "authenticated loopback binding"):
            smoke.verify_online_authenticated_player_session(output.replace("mode=ONLINE", "mode=OFFLINE"), client_report)
        with self.assertRaisesRegex(RuntimeError, "one-to-one Rust tick grants"):
            smoke.verify_online_authenticated_player_session(output, client_report)

        balanced_output = output.replace("java_acks=11", "java_acks=12")
        with self.assertRaisesRegex(RuntimeError, "captured screenshot, client-log digest"):
            smoke.verify_online_authenticated_player_session(
                balanced_output, {**client_report, "screenshotSha256": "short"}
            )

        with self.assertRaisesRegex(RuntimeError, "expected loopback target"):
            smoke.verify_online_authenticated_player_session(
                balanced_output, {**client_report, "serverAddress": "127.0.0.1:25566"}
            )
        with self.assertRaisesRegex(RuntimeError, "selected licensed Prism profile"):
            smoke.verify_online_authenticated_player_session(
                balanced_output,
                {**client_report, "licensedProfileUsernameSha256": "0" * 64},
            )
        with self.assertRaisesRegex(RuntimeError, "authenticated UUID does not match"):
            smoke.verify_online_authenticated_player_session(
                balanced_output,
                {**client_report, "licensedProfileUuidSha256": "0" * 64},
            )

        # This helper can capture an attempted connection and screenshot, but it
        # cannot decide whether a human-reviewed screenshot shows a loaded world.
        # Keep that visual acceptance explicitly pending instead of fabricating it.
        pending_visual_review = {
            **client_report,
            "realClientLoginAndWorldLoadPassed": False,
        }
        evidence = smoke.verify_online_authenticated_player_session(
            balanced_output, pending_visual_review
        )
        self.assertEqual(
            "REQUIRED", evidence["licensedClient"]["visualWorldLoadReview"]
        )
        self.assertEqual(
            "UNVERIFIED_BY_AUTOMATION",
            evidence["licensedClient"]["automatedLoginWorldLoadVerdict"],
        )
        self.assertNotIn(
            "realClientLoginAndWorldLoadPassed", evidence["licensedClient"]
        )

    def test_online_durable_action_reload_proves_same_saved_air_and_same_licensed_identity(self):
        runtime_output, client_report = online_saved_air_reload_evidence()
        previous_action = {
            "durableReceipt": True,
            "worldId": WORLD_ID,
            "worldName": "online-action-world",
            "position": list(POSITION),
        }
        previous_identity = {
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "usernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        }

        evidence = smoke.verify_online_authenticated_saved_air_reload(
            runtime_output,
            client_report,
            previous_action=previous_action,
            previous_player_identity=previous_identity,
        )

        self.assertEqual("PASS", evidence["result"])
        self.assertTrue(evidence["sameWorldAsDurableAction"])
        self.assertTrue(evidence["sameLicensedPrismIdentity"])
        self.assertEqual(list(POSITION), evidence["position"])
        self.assertTrue(evidence["serverSentExactSavedBlockUpdate"])
        self.assertTrue(evidence["noTrackedM3PlayerActionOrDurableCommitMarkers"])
        self.assertFalse(evidence["licensedClientActionPerformed"])
        self.assertFalse(evidence["licensedClient"]["targetBlockVisuallyVerified"])

        client_report["playerAction"] = {"performed": False}
        explicit_no_action = smoke.verify_online_authenticated_saved_air_reload(
            runtime_output,
            client_report,
            previous_action=previous_action,
            previous_player_identity=previous_identity,
        )
        self.assertFalse(explicit_no_action["licensedClientActionPerformed"])

    def test_online_inventory_callback_reload_proves_same_saved_world_identity_and_diamond(self):
        action_output, action_client_report = online_inventory_callback_action_evidence()
        auth = smoke.verify_online_authenticated_player_session(
            action_output,
            action_client_report,
            player_action=True,
            inventory_callback_player_action=True,
        )
        previous_action = smoke.verify_online_authenticated_player_action(
            action_output,
            action_client_report,
            auth,
            inventory_callback=True,
        )
        reload_output, reload_client_report = online_saved_air_reload_evidence(
            profile="OnlineVerifySavedAirAndInventory",
            inventory_callback=True,
        )

        evidence = smoke.verify_online_authenticated_saved_air_and_inventory_reload(
            reload_output,
            reload_client_report,
            previous_action=previous_action,
            previous_player_identity=auth["playerIdentity"],
        )

        self.assertTrue(evidence["sameWorldAsInventoryCallbackAction"])
        self.assertTrue(evidence["sameLicensedPrismIdentity"])
        self.assertEqual("minecraft:air", evidence["block"])
        self.assertEqual(
            {
                "sameAuthenticatedPlayer": True,
                "inventorySlot": 0,
                "screenSlot": 36,
                "item": "minecraft:diamond",
                "count": 1,
                "emptyOtherSlots": True,
                "write": False,
                "serverSentInventoryPacketId": 18,
                "serverDiamondItemId": 764,
            },
            evidence["playerInventoryReadback"],
        )

        changed_inventory = reload_output.replace("count=1 empty_other_slots=true", "count=2 empty_other_slots=true")
        with self.assertRaisesRegex(RuntimeError, "same-world online reload did not prove"):
            smoke.verify_online_authenticated_saved_air_and_inventory_reload(
                changed_inventory,
                reload_client_report,
                previous_action=previous_action,
                previous_player_identity=auth["playerIdentity"],
            )
        inventory_marker = next(
            line
            for line in reload_output.splitlines()
            if line.startswith(
                "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
            )
        )
        for old, new, label in (
            (
                f"uuid={PLAYER_UUID}",
                "uuid=00000000-0000-0000-0000-000000000001",
                "player UUID",
            ),
            ("packet_id=18", "packet_id=19", "inventory packet ID"),
            ("item_id=764", "item_id=765", "diamond registry ID"),
        ):
            with self.subTest(mismatched_reload_evidence=label):
                changed_marker = inventory_marker.replace(old, new, 1)
                changed_output = reload_output.replace(inventory_marker, changed_marker, 1)
                with self.assertRaisesRegex(
                    RuntimeError,
                    "same-world online reload did not prove the exact saved Diamond inventory",
                ):
                    smoke.verify_online_authenticated_saved_air_and_inventory_reload(
                        changed_output,
                        reload_client_report,
                        previous_action=previous_action,
                        previous_player_identity=auth["playerIdentity"],
                    )
        with self.assertRaisesRegex(RuntimeError, "exact preceding Rust-authorized Fabric inventory callback"):
            smoke.verify_online_authenticated_saved_air_and_inventory_reload(
                reload_output,
                reload_client_report,
                previous_action={**previous_action, "inventoryCallback": None},
                previous_player_identity=auth["playerIdentity"],
            )

    def test_durable_inventory_callback_reload_uses_explicit_recovery_only_profile(self):
        action_output, _, action_client_report, _ = durable_inventory_callback_action_evidence()
        action_auth = smoke.verify_online_authenticated_player_session(
            action_output,
            action_client_report,
            player_action=True,
            durable_player_action=True,
            durable_inventory_callback_player_action=True,
        )
        previous_action = smoke.verify_online_authenticated_player_action(
            action_output,
            action_client_report,
            action_auth,
            durable=True,
            inventory_callback=True,
            durable_inventory_callback=True,
        )
        reload_output, reload_client_report = online_saved_air_reload_evidence(
            world_name=previous_action["worldName"],
            profile="OnlineVerifySavedAirAndInventoryDurableRecovery",
            inventory_callback=True,
            durable_recovery_action=previous_action,
        )

        evidence = smoke.verify_online_authenticated_saved_air_and_inventory_reload(
            reload_output,
            reload_client_report,
            previous_action=previous_action,
            previous_player_identity=action_auth["playerIdentity"],
            durable_startup_recovery=True,
        )

        self.assertEqual("PASS", evidence["result"])
        self.assertTrue(evidence["playerInventoryReadback"]["write"] is False)
        self.assertTrue(evidence["sameWorldAsInventoryCallbackAction"])

        altered_capability = reload_output.replace(
            "java_policy_enabled=false recovery_only=true",
            "java_policy_enabled=true recovery_only=false",
        )
        with self.assertRaisesRegex(RuntimeError, "recovery-only capability"):
            smoke.verify_online_authenticated_saved_air_and_inventory_reload(
                altered_capability,
                reload_client_report,
                previous_action=previous_action,
                previous_player_identity=action_auth["playerIdentity"],
                durable_startup_recovery=True,
            )
    def test_online_durable_fabric_callback_reload_proves_same_saved_gold_and_same_identity(self):
        runtime_output, client_report = online_saved_air_reload_evidence(
            block="minecraft:gold_block",
            state_id=2091,
            profile="OnlineVerifySavedGold",
        )
        previous_action = {
            "durableReceipt": True,
            "worldId": WORLD_ID,
            "worldName": "online-action-world",
            "position": list(POSITION),
            "afterBlock": "minecraft:gold_block",
            "afterStateId": 2091,
        }
        previous_identity = {
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "usernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        }

        evidence = smoke.verify_online_authenticated_saved_gold_reload(
            runtime_output,
            client_report,
            previous_action=previous_action,
            previous_player_identity=previous_identity,
        )

        self.assertEqual("PASS", evidence["result"])
        self.assertEqual("minecraft:gold_block", evidence["block"])
        self.assertEqual(2091, evidence["stateId"])
        self.assertTrue(evidence["sameWorldAsDurableAction"])
        self.assertTrue(evidence["sameLicensedPrismIdentity"])
        self.assertFalse(evidence["write"])

    def test_unknown_callback_gold_reload_uses_java_owner_revision_only_recovery(self):
        digest = "d" * 64
        durable_intent = {
            "sequence": 374,
            "revision": 1,
            "position": list(POSITION),
            "digest": digest,
        }
        previous_action = {
            "durableReceipt": True,
            "worldId": WORLD_ID,
            "worldName": "online-action-world",
            "position": list(POSITION),
            "afterBlock": "minecraft:air",
            "afterStateId": 0,
            "authorityOwner": "java",
            "durableCommit": {"durableIntent": durable_intent},
            "unknownCallbackWorldHandoff": {
                "position": list(POSITION),
                "rustCallbackWritePermit": False,
                "resultingBlock": "minecraft:gold_block",
                "resultingStateId": 2091,
                "setterResult": "applied",
            },
        }
        runtime_output, client_report = online_saved_air_reload_evidence(
            block="minecraft:gold_block",
            state_id=2091,
            profile="OnlineVerifySavedGoldDurableRecovery",
            durable_recovery_action=previous_action,
        )
        previous_identity = {
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "usernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        }

        evidence = smoke.verify_online_authenticated_saved_unknown_callback_reload(
            runtime_output,
            client_report,
            previous_action=previous_action,
            previous_player_identity=previous_identity,
        )

        self.assertEqual("PASS", evidence["result"])
        self.assertEqual("minecraft:gold_block", evidence["block"])
        self.assertTrue(evidence["javaAuthorityHandoff"]["rustCellsRestored"] is False)
        self.assertTrue(evidence["javaAuthorityHandoff"]["rustMapInvalidated"])

        stale_rust_baseline = runtime_output.replace(
            "RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED ",
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED ",
        ).replace("checkpoint_present=false baseline_route=java-owner-revision", "checkpoint_present=true", 1)
        with self.assertRaisesRegex(RuntimeError, "Java-owned startup recovery"):
            smoke.verify_online_authenticated_saved_unknown_callback_reload(
                stale_rust_baseline,
                client_report,
                previous_action=previous_action,
                previous_player_identity=previous_identity,
            )

    def test_unknown_callback_readback_mismatch_recovers_java_owned_air_without_restoring_cells(self):
        digest = "e" * 64
        durable_intent = {
            "sequence": 375,
            "revision": 1,
            "position": list(POSITION),
            "digest": digest,
        }
        previous_action = {
            "durableReceipt": True,
            "worldId": WORLD_ID,
            "worldName": "online-action-world",
            "position": list(POSITION),
            "afterBlock": "minecraft:air",
            "afterStateId": 0,
            "authorityOwner": "java",
            "durableCommit": {"durableIntent": durable_intent},
            "unknownCallbackWorldHandoff": {
                "position": list(POSITION),
                "rustCallbackWritePermit": False,
                "resultingBlock": "minecraft:air",
                "resultingStateId": 0,
                "setterResult": "rejected",
                "handoffFailureStage": "participant-readback-mismatch",
            },
        }
        runtime_output, client_report = online_saved_air_reload_evidence(
            block="minecraft:air",
            state_id=0,
            profile="OnlineVerifySavedAirDurableRecovery",
            durable_recovery_action=previous_action,
        )
        previous_identity = {
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "usernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        }

        evidence = smoke.verify_online_authenticated_saved_unknown_callback_reload(
            runtime_output,
            client_report,
            previous_action=previous_action,
            previous_player_identity=previous_identity,
        )

        self.assertEqual("PASS", evidence["result"])
        self.assertEqual("minecraft:air", evidence["block"])
        self.assertFalse(evidence["write"])
        self.assertFalse(evidence["javaAuthorityHandoff"]["rustCellsRestored"])
        self.assertTrue(evidence["javaAuthorityHandoff"]["rustMapInvalidated"])

    def test_online_durable_fabric_callback_reload_rejects_state_or_profile_mismatch(self):
        runtime_output, client_report = online_saved_air_reload_evidence(
            block="minecraft:gold_block",
            state_id=2091,
            profile="OnlineVerifySavedGold",
        )
        previous_action = {
            "durableReceipt": True,
            "worldId": WORLD_ID,
            "worldName": "online-action-world",
            "position": list(POSITION),
            "afterBlock": "minecraft:gold_block",
            "afterStateId": 2091,
        }
        previous_identity = {
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "usernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        }
        with self.assertRaisesRegex(RuntimeError, "prove loaded Gold"):
            smoke.verify_online_authenticated_saved_gold_reload(
                runtime_output.replace("state_id=2091", "state_id=0"),
                client_report,
                previous_action=previous_action,
                previous_player_identity=previous_identity,
            )
        with self.assertRaisesRegex(RuntimeError, "requested online-authenticated profile"):
            smoke.verify_online_authenticated_saved_gold_reload(
                runtime_output.replace(
                    "profile=online-authenticated-transport-only",
                    "profile=online-authenticated-one-glass-break-with-rust-receipt",
                ),
                client_report,
                previous_action=previous_action,
                previous_player_identity=previous_identity,
            )

    def test_online_durable_action_reload_rejects_missing_player_action_evidence(self):
        runtime_output, client_report = online_saved_air_reload_evidence()
        del client_report["playerAction"]
        previous_action = {
            "durableReceipt": True,
            "worldId": WORLD_ID,
            "worldName": "online-action-world",
            "position": list(POSITION),
        }
        previous_identity = {
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "usernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        }

        with self.assertRaisesRegex(RuntimeError, "lacks playerAction evidence"):
            smoke.verify_online_authenticated_saved_air_reload(
                runtime_output,
                client_report,
                previous_action=previous_action,
                previous_player_identity=previous_identity,
            )

    def test_online_durable_action_reload_rejects_client_report_that_performed_action(self):
        runtime_output, client_report = online_saved_air_reload_evidence()
        client_report["playerAction"] = {"performed": True}
        previous_action = {
            "durableReceipt": True,
            "worldId": WORLD_ID,
            "worldName": "online-action-world",
            "position": list(POSITION),
        }
        previous_identity = {
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "usernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        }

        with self.assertRaisesRegex(RuntimeError, "client report records a player action"):
            smoke.verify_online_authenticated_saved_air_reload(
                runtime_output,
                client_report,
                previous_action=previous_action,
                previous_player_identity=previous_identity,
            )

    def test_online_durable_action_reload_rejects_world_position_uuid_or_state_mismatch(self):
        previous_action = {
            "durableReceipt": True,
            "worldId": WORLD_ID,
            "worldName": "online-action-world",
            "position": list(POSITION),
        }
        previous_identity = {
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "usernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        }
        cases = (
            (online_saved_air_reload_evidence(world_id="different-world"), "different saved world"),
            (online_saved_air_reload_evidence(position=(POSITION[0] + 1, *POSITION[1:])), "position or exact player UUID"),
            (online_saved_air_reload_evidence(state_id=1), "prove loaded Air"),
            (online_saved_air_reload_evidence(block="minecraft:stone"), "prove loaded Air"),
            (online_saved_air_reload_evidence(write="true"), "prove loaded Air"),
        )
        for (runtime_output, client_report), message in cases:
            with self.subTest(message=message), self.assertRaisesRegex(RuntimeError, message):
                smoke.verify_online_authenticated_saved_air_reload(
                    runtime_output,
                    client_report,
                    previous_action=previous_action,
                    previous_player_identity=previous_identity,
                )

        runtime_output, client_report = online_saved_air_reload_evidence()
        lines = runtime_output.splitlines()
        lines[-1] = lines[-1].replace(
            PLAYER_UUID,
            "11111111-2222-3333-4444-555555555555",
        )
        with self.assertRaisesRegex(RuntimeError, "readback position or exact player UUID"):
            smoke.verify_online_authenticated_saved_air_reload(
                "\n".join(lines),
                client_report,
                previous_action=previous_action,
                previous_player_identity=previous_identity,
            )

    def test_online_durable_action_reload_requires_the_distinct_reload_profile_and_durable_receipt(self):
        runtime_output, client_report = online_saved_air_reload_evidence()
        previous_action = {
            "durableReceipt": True,
            "worldId": WORLD_ID,
            "worldName": "online-action-world",
            "position": list(POSITION),
        }
        previous_identity = {
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "usernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        }

        with self.assertRaisesRegex(RuntimeError, "explicit authenticated loopback binding"):
            smoke.verify_online_authenticated_saved_air_reload(
                runtime_output.replace("profile=OnlineVerifySavedAir", "profile=OnlineTransportOnly"),
                client_report,
                previous_action=previous_action,
                previous_player_identity=previous_identity,
            )
        with self.assertRaisesRegex(RuntimeError, "previously verified durable action"):
            smoke.verify_online_authenticated_saved_air_reload(
                runtime_output,
                client_report,
                previous_action={**previous_action, "durableReceipt": False},
                previous_player_identity=previous_identity,
            )

    def test_online_durable_action_reload_rejects_missing_duplicate_or_m3_action_evidence(self):
        runtime_output, client_report = online_saved_air_reload_evidence(include_readback=False)
        previous_action = {
            "durableReceipt": True,
            "worldId": WORLD_ID,
            "worldName": "online-action-world",
            "position": list(POSITION),
        }
        previous_identity = {
            "uuidSha256": hashlib.sha256(PLAYER_UUID.encode("ascii")).hexdigest(),
            "usernameSha256": hashlib.sha256(b"M3Online").hexdigest(),
        }

        with self.assertRaisesRegex(RuntimeError, "exactly one saved block readback"):
            smoke.verify_online_authenticated_saved_air_reload(
                runtime_output,
                client_report,
                previous_action=previous_action,
                previous_player_identity=previous_identity,
            )

        valid_output, client_report = online_saved_air_reload_evidence()
        readback = valid_output.splitlines()[-1]
        duplicate = valid_output + "\n" + readback
        with self.assertRaisesRegex(RuntimeError, "exactly one saved block readback"):
            smoke.verify_online_authenticated_saved_air_reload(
                duplicate,
                client_report,
                previous_action=previous_action,
                previous_player_identity=previous_identity,
            )

        mutated = online_saved_air_reload_evidence()[0] + "\n" + (
            f"{smoke.WORLD_DURABLE_RECEIPT}world_id={WORLD_ID} sequence=1 revision=2"
        )
        with self.assertRaisesRegex(RuntimeError, "emitted a tracked M3 player-action or durable-commit marker"):
            smoke.verify_online_authenticated_saved_air_reload(
                mutated,
                client_report,
                previous_action=previous_action,
                previous_player_identity=previous_identity,
            )


class InstalledM3DimensionTravelEvidenceTests(unittest.TestCase):
    generation = 1
    player_uuid = "b36c7b32-e705-4da4-a1e0-409343d3c9fd"

    def evidence(self):
        generation = self.generation
        player_uuid = self.player_uuid
        runtime_output = "\n".join(
            (
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation={generation} "
                f"uuid={player_uuid} username=M3Installed",
                f"RS_FABRIC_M3_RUST_PLAYER_BOUND generation={generation} uuid={player_uuid} "
                "username=M3Installed players=1 remote=/127.0.0.1 handler=NetworkHandler",
                "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_STEP index=0 from_dimension=none "
                f"dimension=minecraft:overworld tick_sequence=1 generation={generation} "
                f"player_uuid={player_uuid} exact_server_player=true same_java_player_object=true "
                "same_network_handler=true",
                "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_STEP index=1 from_dimension=minecraft:overworld "
                f"dimension=minecraft:the_nether tick_sequence=21 generation={generation} "
                f"player_uuid={player_uuid} exact_server_player=true same_java_player_object=true "
                "same_network_handler=true",
                "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_STEP index=2 from_dimension=minecraft:the_nether "
                f"dimension=minecraft:the_end tick_sequence=41 generation={generation} "
                f"player_uuid={player_uuid} exact_server_player=true same_java_player_object=true "
                "same_network_handler=true",
                "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_COMPLETE "
                "dimensions=minecraft:overworld,minecraft:the_nether,minecraft:the_end "
                "transitions=2 same_player_object=true same_network_handler=true "
                f"same_rust_generation=true generation={generation} player_uuid={player_uuid} "
                "exact_server_player=true",
                f"RS_FABRIC_M3_RUST_PLAYER_CLOSED generation={generation} players=1 "
                "reason=Rust_transport_closed",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation={generation} "
                f"uuid={player_uuid} username=M3Installed rust_packets_to_java=40 "
                "java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
                f"RS_FABRIC_M3_PLAYER_REMOVAL_REPLAYED sequence=42 uuid={player_uuid} "
                "mounted=false vehicle=none",
                "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
                "rust_grants=41 java_acks=41 failure=None rust_clock_opportunities=41 "
                "clock_matched_grants=41 minimum_grant_interval_micros=50000 "
                "target_interval_micros=50000 driver=rust-tick-permit-scheduler",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation={generation} "
                f"uuid={player_uuid} username=M3Installed rust_packets_to_java=40 "
                "java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
                "RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=1 session_limit=1 "
                f"generations={generation} rust_grants=41 java_acks=41 failure=None",
                "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_WORLD_ACTIVITY sampled_ticks=41 dimensions=3 "
                "activity_ranges=minecraft:overworld=1-21|minecraft:the_end=41-41|minecraft:the_nether=21-41",
            )
        )
        client_output = "\n".join(
            (
                "LOGIN_AND_CHUNKS_OK",
                "PLAYER_RESPAWN_DIMENSION_OBSERVED index=0 dimension=minecraft:the_nether "
                "dimension_type=minecraft:the_nether",
                "PLAYER_RESPAWN_DIMENSION_OBSERVED index=1 dimension=minecraft:the_end "
                "dimension_type=minecraft:the_end",
                "M3_CLIENT_HOLD_OPEN_COMPLETE",
            )
        )
        client_report = {
            "login": {
                "respawnDimensions": ["minecraft:the_nether", "minecraft:the_end"],
                "loginSuccessPackets": 1,
                "gameJoinPackets": 1,
                "keepAliveResponses": 2,
            },
        }
        return runtime_output, client_output, client_report

    def test_dimension_travel_requires_one_exact_cross_dimension_player_session(self):
        runtime_output, client_output, client_report = self.evidence()

        result = smoke.verify_m3_dimension_travel_session(
            runtime_output,
            client_output,
            client_report,
        )

        self.assertEqual(
            ["minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"],
            result["dimensions"],
        )
        self.assertEqual(self.generation, result["rustGeneration"])
        self.assertEqual(self.player_uuid, result["playerUuid"])
        self.assertEqual(41, result["rustTickGrants"])
        self.assertEqual(41, result["javaTickAcks"])
        self.assertTrue(result["sameJavaPlayerObject"])
        self.assertTrue(result["sameNetworkHandler"])
        self.assertEqual(1, result["javaPlayerCountAtClose"])
        self.assertTrue(result["javaPlayerRemovalReplayedAfterClose"])

    def test_dimension_travel_requires_one_ordered_uuid_matched_player_removal_replay(self):
        runtime_output, client_output, client_report = self.evidence()
        removal_line = (
            f"RS_FABRIC_M3_PLAYER_REMOVAL_REPLAYED sequence=42 uuid={self.player_uuid} "
            "mounted=false vehicle=none"
        )
        with self.assertRaisesRegex(RuntimeError, "deferred Java player removal"):
            smoke.verify_m3_dimension_travel_session(
                runtime_output.replace(removal_line + "\n", ""),
                client_output,
                client_report,
            )

        with self.assertRaisesRegex(RuntimeError, "deferred Java player removal"):
            smoke.verify_m3_dimension_travel_session(
                runtime_output.replace(
                    removal_line,
                    removal_line.replace(self.player_uuid, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
                ),
                client_output,
                client_report,
            )

        reordered = runtime_output.replace(
            "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=1 reason=Rust_transport_closed\n"
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1 "
            f"uuid={self.player_uuid} username=M3Installed rust_packets_to_java=40 "
            "java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true\n"
            + removal_line,
            removal_line
            + "\nRS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=1 reason=Rust_transport_closed\n"
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1 "
            f"uuid={self.player_uuid} username=M3Installed rust_packets_to_java=40 "
            "java_packets_to_rust=20 java_outbound_bytes=800 rust_disconnect=true java_close=true",
        )
        with self.assertRaisesRegex(RuntimeError, "were reordered"):
            smoke.verify_m3_dimension_travel_session(reordered, client_output, client_report)

    def test_dimension_travel_rejects_reordered_respawns_and_changed_java_player(self):
        runtime_output, client_output, client_report = self.evidence()
        reordered_client_output = client_output.replace(
            "index=0 dimension=minecraft:the_nether dimension_type=minecraft:the_nether",
            "index=0 dimension=minecraft:the_end dimension_type=minecraft:the_end",
        ).replace(
            "index=1 dimension=minecraft:the_end dimension_type=minecraft:the_end",
            "index=1 dimension=minecraft:the_nether dimension_type=minecraft:the_nether",
        )
        with self.assertRaisesRegex(RuntimeError, "wrong Respawn sequence"):
            smoke.verify_m3_dimension_travel_session(
                runtime_output,
                reordered_client_output,
                {
                    **client_report,
                    "login": {
                        **client_report["login"],
                        "respawnDimensions": ["minecraft:the_end", "minecraft:the_nether"],
                    },
                },
            )

        changed_generation = runtime_output.replace(
            "index=2 from_dimension=minecraft:the_nether dimension=minecraft:the_end tick_sequence=41 generation=1",
            "index=2 from_dimension=minecraft:the_nether dimension=minecraft:the_end tick_sequence=41 generation=2",
        )
        with self.assertRaisesRegex(RuntimeError, "changed Rust generation or player UUID"):
            smoke.verify_m3_dimension_travel_session(changed_generation, client_output, client_report)

    def test_dimension_travel_rejects_missing_tick_ack_or_java_close_evidence(self):
        runtime_output, client_output, client_report = self.evidence()
        with self.assertRaisesRegex(RuntimeError, "matching Rust/Java tick session"):
            smoke.verify_m3_dimension_travel_session(
                runtime_output.replace("java_acks=41 failure=None", "java_acks=40 failure=None", 1),
                client_output,
                client_report,
            )

        with self.assertRaisesRegex(RuntimeError, "session lifecycle"):
            smoke.verify_m3_dimension_travel_session(
                runtime_output.replace(
                    "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=1 reason=Rust_transport_closed\n",
                    "",
                ),
                client_output,
                client_report,
            )

    def test_durable_end_action_is_bound_to_the_traveled_session(self):
        runtime_output, client_output, client_report = self.evidence()
        runtime_output = runtime_output.replace(
            "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_STEP index=0 from_dimension=none "
            "dimension=minecraft:overworld tick_sequence=1 "
            f"generation={self.generation} player_uuid={self.player_uuid} exact_server_player=true "
            "same_java_player_object=true same_network_handler=true",
            "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_STEP index=0 from_dimension=none "
            "dimension=minecraft:overworld tick_sequence=1 "
            f"generation={self.generation} player_uuid={self.player_uuid} exact_server_player=true "
            "same_java_player_object=true same_network_handler=true\n"
            "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PROFILE "
            "action_dimension=minecraft:the_end durable_action_after_travel=true "
            f"transaction_probe=true durable_commit=true generation={self.generation} "
            f"player_uuid={self.player_uuid}",
        )
        runtime_output += (
            "\nRS_FABRIC_M3_PLAYER_ACTION_DIMENSION_BOUND dimension=minecraft:the_end "
            "exact_server_world=true exact_player=true rust_session_retained=true test_profile=true"
            "\nRS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PREPARED "
            "action_dimension=minecraft:the_end after_travel_complete=true after_tick_commit=true "
            f"generation={self.generation} player_uuid={self.player_uuid}"
        )
        client_output = client_output.replace(
            "M3_CLIENT_HOLD_OPEN_COMPLETE",
            "M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK actions=2",
        )

        evidence = smoke.verify_m3_dimension_travel_session(
            runtime_output,
            client_output,
            client_report,
            durable_end_action=True,
        )

        self.assertEqual("minecraft:the_end", evidence["actionDimension"])
        self.assertTrue(evidence["durableActionAfterTravel"])

        changed_player = runtime_output.replace(
            f"durable_commit=true generation={self.generation} player_uuid={self.player_uuid}",
            f"durable_commit=true generation={self.generation} "
            "player_uuid=aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        )
        with self.assertRaisesRegex(RuntimeError, "exact traveled player session"):
            smoke.verify_m3_dimension_travel_session(
                changed_player,
                client_output,
                client_report,
                durable_end_action=True,
            )

    def test_durable_end_action_requires_two_receipts_after_post_commit_fixture_setup(self):
        runtime_output, client_output, client_report = self.evidence()
        runtime_output += (
            "\nRS_FABRIC_M3_PLAYER_ACTION_DIMENSION_BOUND dimension=minecraft:the_end "
            "exact_server_world=true exact_player=true rust_session_retained=true test_profile=true"
            "\nRS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PREPARED "
            "action_dimension=minecraft:the_end after_travel_complete=true after_tick_commit=true "
            f"generation={self.generation} player_uuid={self.player_uuid}"
            "\nRS_FABRIC_M3_PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT position=100,200,0 "
            "block=minecraft:glass state_id=95 after_region_readback=true exact_player=true "
            f"player_uuid={self.player_uuid}"
            "\nRS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED position=100,200,0 "
            "block=minecraft:glass state_id=95 region_file_force=true region_directory_force=true "
            "region_readback=true pre_mutation=true exact_player=true "
            f"player_uuid={self.player_uuid}"
            "\nRS_FABRIC_M3_PLAYER_ACTION_BASELINE_DIMENSION_BOUND dimension=minecraft:the_end "
            "position=100,200,0 region_path=/fixture/DIM1/region/r.0.0.mca exact_world=true exact_player=true"
            f"\n{smoke.PLAYER_ACTION_DURABLE_INTENT}dimension=minecraft:the_end position=100,200,0"
            f"\n{smoke.WORLD_DURABLE_RECEIPT}dimension=minecraft:the_end position=100,200,0"
            f"\n{smoke.PLAYER_ACTION_DURABLE_INTENT}dimension=minecraft:the_end position=101,200,0"
            f"\n{smoke.WORLD_DURABLE_RECEIPT}dimension=minecraft:the_end position=101,200,0"
        )
        dimension_travel = {
            "actionDimension": "minecraft:the_end",
            "durableActionAfterTravel": True,
            "rustGeneration": self.generation,
            "playerUuid": self.player_uuid,
        }
        action_evidence = {
            "actionGeneration": self.generation,
            "playerUuid": self.player_uuid,
            "dimension": "minecraft:the_end",
            "acceptedReceiptCount": 2,
            "positions": [[100, 200, 0], [101, 200, 0]],
            "sameConnectionSequentialActions": True,
        }

        result = smoke.verify_m3_dimension_travel_durable_action(
            runtime_output,
            dimension_travel,
            action_evidence,
        )

        self.assertEqual(2, result["separateDurableReceipts"])
        self.assertTrue(result["fixturePreparedAfterTravelAndPostCommit"])
        action_prepared_line = (
            "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PREPARED "
            "action_dimension=minecraft:the_end after_travel_complete=true after_tick_commit=true "
            f"generation={self.generation} player_uuid={self.player_uuid}"
        )
        baseline_client_update_line = (
            "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT position=100,200,0 "
            "block=minecraft:glass state_id=95 after_region_readback=true exact_player=true "
            f"player_uuid={self.player_uuid}"
        )
        reordered = runtime_output.replace(
            action_prepared_line + "\n" + baseline_client_update_line,
            baseline_client_update_line + "\n" + action_prepared_line,
        )
        with self.assertRaisesRegex(RuntimeError, "post-travel durable baseline"):
            smoke.verify_m3_dimension_travel_durable_action(
                reordered,
                dimension_travel,
                action_evidence,
            )


if __name__ == "__main__":
    unittest.main()

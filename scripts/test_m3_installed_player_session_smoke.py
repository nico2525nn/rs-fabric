#!/usr/bin/env python3
"""Unit tests for exact installed M3 player-action evidence correlation."""

import importlib.util
import hashlib
import json
import re
from pathlib import Path
import subprocess
import signal
import sys
import tempfile
from types import SimpleNamespace
import unittest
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
            "receipt_scope=validated_exact_participants dimension_worker_scope=per_dimension whole_world_flush_required=false global_flush=false dimension_worker_barrier_completed=true marker_write_included=true "
            "world_commit_participant_and_region_forced=true playerdata_forced_if_transition=true "
            "persisted_state_readback=true",
            f"{smoke.WORLD_DURABLE_RECEIPT}world_id={WORLD_ID} sequence=374 revision=1 "
            f"dimension=minecraft:overworld position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
            "after=minecraft:air after_state_id=0 global_flush=false dimension_worker_barrier_completed=true marker_write_included=true "
            "participant_readback=true "
            "participant_wal_cleared=true participant_file_force=true participant_directory_force=true "
            "region_file_force=true region_directory_force=true receipt_participant_file_force=true "
            "receipt_participant_directory_force=true receipt_region_file_force=true "
            f"receipt_region_directory_force=true chunk_clean_at_region_save=true digest={digest} durable=true",
            f"{smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED}tick_sequence=374 "
            f"operation_sequence=1 generation=1 position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
            "durable_receipt=true",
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
        "dimension_worker_barrier_completed=true marker_write_included=true region_file_force=true region_directory_force=true exact_chunk_entry=true",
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
                    f"player_uuid={player_uuid} outcome=discarded inventory=empty "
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
        "item=minecraft:diamond count=1 entries=1 playerdata_uuid_match=true "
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
        "item=minecraft:diamond count=1 entries=1 playerdata_uuid_match=true "
        f"normal_save_readback=true file_force=true directory_force=true rust_receipt_accepted=true "
        f"sequence=374 file_bytes=256 sha256={digest}"
    )
    rust_readback = (
        "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED sequence=374 operation_sequence=1 "
        f"generation=1 player_uuid={PLAYER_UUID} file_bytes=256 sha256={digest} "
        "file_force=true directory_force=true exact_readback=true"
    )
    durable_acceptance_marker = smoke.WORLD_COMMIT_DURABLE_ACCEPTED
    durable_acceptance_offset = runtime_output.index(durable_acceptance_marker)
    runtime_output = (
        runtime_output[:durable_acceptance_offset]
        + rust_readback
        + "\n"
        + readback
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
            smoke.WORLD_DURABLE_RECEIPT_SCOPE,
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


def offline_durable_inventory_callback_action_evidence(*, playerdata_force_crash=False):
    runtime_output, _, _, _ = durable_inventory_callback_action_evidence(
        playerdata_force_crash=playerdata_force_crash
    )
    runtime_output = "\n".join(
        "[04:00:00] [Server thread/INFO]: [STDOUT]: " + line
        if line.startswith(smoke.PLAYER_ACTION_DURABLE_COMMIT_STAGED)
        else line
        for line in runtime_output.splitlines()
    )
    runtime_output = runtime_output.replace("M3Online", "M3Installed")
    if playerdata_force_crash:
        runtime_output = runtime_output.replace(
            "profile=online-authenticated-playerdata-force-before-region-force-crash",
            "profile=offline-playerdata-force-before-region-force-crash",
        ).replace(
            "profile=OnlineDurableInventoryCallbackAfterPlayerDataForceCrash mode=ONLINE",
            "profile=OfflineDurableInventoryCallbackAfterPlayerDataForceCrash mode=OFFLINE",
        )
    else:
        runtime_output = runtime_output.replace(
            "profile=online-authenticated-durable-fabric-inventory-callback-with-rust-receipt",
            "profile=offline-durable-fabric-inventory-callback-with-rust-receipt",
        )
    offline_profile = (
        "OfflineDurableInventoryCallbackAfterPlayerDataForceCrash"
        if playerdata_force_crash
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
    if playerdata_force_crash:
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
            f"{smoke.PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY}"
            "java_policy_enabled=false recovery_only=true",
            "RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE "
            f"uuid={player_uuid} source=canonical file={player_uuid}.dat",
            "RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED "
            f"world_id={world_id} sequence={intent['sequence']} revision={intent['revision']} "
            f"operation_sequence={intent['operationSequence']} player_uuid={player_uuid} "
            "outcome=discarded inventory=empty file_force=true directory_force=true exact_readback=true",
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


def offline_durable_inventory_callback_after_receipt_crash_evidence():
    runtime_output, client_output = offline_durable_inventory_callback_action_evidence()
    removed_markers = (
        smoke.SESSION_COMPLETE,
        smoke.PROFILE_COMPLETE,
        "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED",
        smoke.PLAYER_ACTION_RECEIPTS_ACCEPTED,
        "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ",
        "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ",
        smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED,
        "RS_FABRIC_M3_TICK_GATE_COMPLETE ",
    )
    lines = [
        line for line in runtime_output.splitlines()
        if not any(marker in line for marker in removed_markers)
    ]
    runtime_output = "\n".join(lines) + "\n"
    runtime_output = runtime_output.replace(
        "profile=offline-durable-fabric-inventory-callback-with-rust-receipt",
        "profile=offline-durable-fabric-inventory-callback-after-rust-receipt-crash",
        1,
    ).replace(
        "profile=OfflineDurableInventoryCallback mode=OFFLINE",
        "profile=OfflineDurableInventoryCallbackAfterReceiptCrash mode=OFFLINE",
        1,
    )
    # Mirror merged Rust/Java output where the Rust acknowledgement may be
    # observed after Java has staged the correlated commit.
    runtime_output = smoke_test_move_marker_after(
        runtime_output,
        smoke.PLAYER_ACTION_WORLD_SNAPSHOT,
        smoke.PLAYER_ACTION_DURABLE_COMMIT_STAGED,
    )
    intent_rows = smoke._marker_lines(runtime_output, smoke.PLAYER_ACTION_DURABLE_INTENT)
    if len(intent_rows) != 1:
        raise AssertionError("post-receipt crash fixture requires one durable intent")
    intent = re.search(
        r"sequence=(\d+) revision=(\d+) operation_sequence=(\d+) "
        r"action_idempotency_key=([^ ]+) tick_idempotency_key=([^ ]+) "
        r"dimension=minecraft:overworld position=(-?\d+),(-?\d+),(-?\d+) "
        r"before=minecraft:glass before_state_id=(\d+) after=minecraft:air after_state_id=0 "
        r".* digest=([0-9a-f]{64})$",
        intent_rows[0],
    )
    if intent is None:
        raise AssertionError("post-receipt crash fixture durable intent is malformed")
    crash_marker = (
        "RS_FABRIC_M3_PLAYER_ACTION_AFTER_DURABLE_RECEIPT_CRASH_INJECTED "
        f"exit=88 tick_sequence={intent.group(1)} operation_sequence={intent.group(3)} generation=1 "
        f"position={intent.group(6)},{intent.group(7)},{intent.group(8)} "
        f"world_id={WORLD_ID} epoch={EPOCH} action_idempotency_key={intent.group(4)} "
        f"tick_idempotency_key={intent.group(5)} digest={intent.group(10)} "
        "durable_receipt_accepted=true packet_gate_released=false"
    )
    runtime_output += crash_marker + "\n"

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
        crash_client_line if line == action_line
        else line for line in client_output.splitlines()
        if not line.startswith(smoke.INVENTORY_SYNC_RECEIVED)
    ) + "\n"
    client_report = {
        "status": {"version": {"protocol": 763}},
        "login": {
            "inventoryUpdates": [],
            "playerAction": {
                "abruptDisconnect": True,
                "glassUpdateObserved": True,
                "finalStateId": None,
                "expectedFinalStateId": 0,
                "postStopBlockUpdates": [],
                "acknowledgedSequences": [2],
                "startSequence": 2,
                "stopSequence": 3,
                "stopSent": True,
                "unpairedAbortSent": True,
                "expectedInitialStateId": 519,
                "initialBlockUpdates": [
                    {"position": list(POSITION), "stateId": 519},
                ],
                "position": list(POSITION),
                "packetsObserved": 3,
            },
        },
    }
    return runtime_output, client_output, client_report


def offline_durable_inventory_callback_recovery_evidence(action):
    intent = action["durableCommit"]["durableIntent"]
    world_id = action["worldId"]
    world_name = action["worldName"]
    player_uuid = action["playerUuid"]
    position = action["position"]
    callback = action["inventoryCallback"]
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
            f"{smoke.SESSION_COMPLETE} generation=1 uuid={player_uuid} username=M3Installed "
            "rust_packets_to_java=20 java_packets_to_rust=12 java_outbound_bytes=1024 "
            "rust_disconnect=true java_close=true",
            f"{smoke.PLAYER_ACTION_PERSISTENCE_RELOADED}"
            f"position=class_2338{{x={position[0]}, y={position[1]}, z={position[2]}}} "
            f"block=minecraft:air state_id=0 loaded=true write=false view_match=true "
            f"exact_player=true player_uuid={player_uuid}",
            "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
            f"uuid={player_uuid} packet_id={callback.get('expectedInventoryPacketId', callback.get('clientObservedPacketId'))} "
            f"inventory_slot=0 screen_slot=36 item=minecraft:diamond "
            f"item_id={callback.get('expectedInventoryItemId', callback.get('clientObservedItemId'))} count=1 "
            "empty_other_slots=true exact_player=true",
            f"{smoke.INVENTORY_CALLBACK_MOD_LOADED}enabled=true "
            "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            "domain=player_inventory slot=0 "
            f"item_id={callback.get('expectedInventoryItemId', callback.get('clientObservedItemId'))} "
            f"inventory_packet_id={callback.get('expectedInventoryPacketId', callback.get('clientObservedPacketId'))} off_thread_fault=false",
        )
    )
    client_output = "\n".join(
        (
            f"BLOCK_UPDATE_RECEIVED position=({position[0]}, {position[1]}, {position[2]}) state_id=0",
            f"INVENTORY_SYNC_RECEIVED packet_id={callback.get('expectedInventoryPacketId', callback.get('clientObservedPacketId'))} "
            "window_id=0 revision=4 slot_count=46 slot=36 "
            f"item_id={callback.get('expectedInventoryItemId', callback.get('clientObservedItemId'))} count=1 observations=1",
        )
    )
    return runtime_output, client_output


def rust_time_world_ownership_evidence(ticks=5):
    dimensions = ("minecraft:overworld", "minecraft:the_end", "minecraft:the_nether")
    domains = (
        "world_border", "weather", "time", "block_ticks", "fluid_ticks", "raids",
        "chunk_management", "block_events", "entities", "block_entities", "entity_management",
    )
    domain_counts = "|".join(
        f"{dimension}/{domain}={min(ticks, 300) if dimension != 'minecraft:overworld' and domain in {'entities', 'block_entities'} else ticks}"
        for dimension in dimensions
        for domain in domains
    )
    dimension_counts = "|".join(f"{dimension}={ticks}" for dimension in dimensions)
    return "\n".join(
        (
            f"{smoke.WORLD_READY} world_id={WORLD_ID} level=m3-domain-owner-test "
            "marker_prepared=false marker_registered=false owner=java world_time_owner=rust",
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


def smoke_test_move_marker_after(output, marker, after_marker):
    lines = output.splitlines()
    source = [index for index, line in enumerate(lines) if line.startswith(marker)]
    target = [index for index, line in enumerate(lines) if line.startswith(after_marker) or after_marker in line]
    if len(source) != 1 or len(target) != 1:
        raise AssertionError("durable inventory fixture must contain one snapshot and one target marker")
    line = lines.pop(source[0])
    target = [index for index, item in enumerate(lines) if item.startswith(after_marker) or after_marker in item]
    lines.insert(target[0] + 1, line)
    return "\n".join(lines) + "\n"


class InstalledM3PlayerActionEvidenceTests(unittest.TestCase):
    def test_kernel_fuse_request_matches_exact_caller_tid_target_size_and_offset(self):
        request = {
            "callerTid": 201,
            "target": "/fixture/world/region/r.0.0.mca",
            "size": 8192,
            "offset": 4096,
        }

        self.assertTrue(smoke.kernel_fuse_write_matches_waiting_thread(
            request,
            201,
            expected_target="/fixture/world/region/r.0.0.mca",
            expected_size=8192,
            expected_offset=4096,
        ))
        parsed = smoke.parse_m3_fuse_write_started(
            "RS_FABRIC_M3_FUSE_KERNEL_WRITE_STARTED request=1 "
            "target=/fixture/world/region/r.0.0.mca size=8192 offset=4096 "
            "wait_limit_ms=52000 caller_tid=201 monotonic_ns=123456789\n",
            1,
        )
        self.assertEqual(201, parsed["callerTid"])
        self.assertEqual(4096, parsed["offset"])
        for wrong_request, wrong_tid in (
            ({**request, "callerTid": 202}, 201),
            ({**request, "target": "/fixture/world/region/r.1.0.mca"}, 201),
            ({**request, "size": 4096}, 201),
            ({**request, "offset": 8192}, 201),
            (request, 202),
        ):
            self.assertFalse(smoke.kernel_fuse_write_matches_waiting_thread(
                wrong_request,
                wrong_tid,
                expected_target="/fixture/world/region/r.0.0.mca",
                expected_size=8192,
                expected_offset=4096,
            ))

    def test_world_domain_authority_correlates_rust_time_and_java_fallbacks(self):
        output = rust_time_world_ownership_evidence()

        evidence = smoke.verify_m3_world_domain_ownership(output, label="test world")

        self.assertEqual("java-per-domain", evidence["worldAuthority"])
        self.assertEqual("rust-overworld-java-other-dimensions", evidence["worldTimeAuthority"])
        self.assertEqual(5, evidence["ticks"])
        self.assertEqual(15, evidence["worldTicks"])
        self.assertTrue(evidence["otherDimensionsUseJavaTimeFallback"])

    def test_world_domain_authority_rejects_mask_or_tick_divergence(self):
        valid = rust_time_world_ownership_evidence()
        wrong_owner = valid.replace(
            "dimension=minecraft:overworld rust_mask=4 java_mask=2043",
            "dimension=minecraft:overworld rust_mask=0 java_mask=2047",
        )
        wrong_ticks = valid.replace("domain_world_ticks=15", "domain_world_ticks=14")
        for output in (wrong_owner, wrong_ticks):
            with self.assertRaisesRegex(RuntimeError, "diverged"):
                smoke.verify_m3_world_domain_ownership(output, label="test world")

    def test_world_domain_authority_accounts_for_vanilla_idle_entity_skip(self):
        output = rust_time_world_ownership_evidence(ticks=375)

        evidence = smoke.verify_m3_world_domain_ownership(output, label="test world")

        self.assertEqual(375, evidence["ticks"])
        wrong_idle_count = output.replace("minecraft:the_end/entities=300", "minecraft:the_end/entities=299")
        with self.assertRaisesRegex(RuntimeError, "diverged"):
            smoke.verify_m3_world_domain_ownership(wrong_idle_count, label="test world")

    def test_world_domain_authority_preserves_explicit_java_owned_profile(self):
        output = "\n".join(
            (
                f"{smoke.WORLD_READY} world_id={WORLD_ID} level=m3-java-domain-owner-test "
                "marker_prepared=false marker_registered=false owner=java world_time_owner=java",
                "RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY owner_map_ticks=5 "
                "rust_owned_domain_mask=0 java_owned_domain_mask=2047",
                "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
                "rust_grants=5 java_acks=5 failure=None driver=rust-tick-permit-scheduler",
            )
        )

        evidence = smoke.verify_m3_world_domain_ownership(output, label="test Java world")

        self.assertEqual("java", evidence["worldAuthority"])
        self.assertEqual("java", evidence["worldTimeAuthority"])
        self.assertEqual(5, evidence["ticks"])

    def test_inventory_probe_id_validation_checks_state_and_complete_marker(self):
        enabled_marker = (
            f"{smoke.INVENTORY_CALLBACK_MOD_LOADED}enabled=true "
            "callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            "domain=player_inventory slot=0 item_id=764 inventory_packet_id=18 "
            "off_thread_fault=false"
        )
        disabled_marker = enabled_marker.replace("enabled=true", "enabled=false")

        self.assertEqual(
            {"itemId": 764, "packetId": 18},
            smoke.inventory_probe_ids(
                enabled_marker,
                expected_enabled=True,
                expected_off_thread_fault=False,
            ),
        )
        self.assertEqual(
            {"itemId": 764, "packetId": 18},
            smoke.inventory_probe_ids(
                disabled_marker,
                expected_enabled=False,
                expected_off_thread_fault=False,
            ),
        )
        self.assertEqual(
            {"itemId": 764, "packetId": 18},
            smoke.inventory_probe_ids(
                enabled_marker.replace("off_thread_fault=false", "off_thread_fault=true"),
                expected_enabled=True,
                expected_off_thread_fault=True,
            ),
        )
        with self.assertRaisesRegex(RuntimeError, "startup evidence is malformed"):
            smoke.inventory_probe_ids(
                enabled_marker.replace("off_thread_fault=false", "off_thread_fault=true"),
                expected_enabled=True,
                expected_off_thread_fault=False,
            )
        with self.assertRaisesRegex(RuntimeError, "startup evidence is malformed"):
            smoke.inventory_probe_ids(
                enabled_marker.replace(" off_thread_fault=false", ""),
                expected_enabled=True,
                expected_off_thread_fault=False,
            )
        with self.assertRaisesRegex(RuntimeError, "startup evidence is malformed"):
            smoke.inventory_probe_ids(
                disabled_marker,
                expected_enabled=True,
                expected_off_thread_fault=False,
            )
        with self.assertRaisesRegex(RuntimeError, "startup evidence is malformed"):
            smoke.inventory_probe_ids(
                enabled_marker,
                expected_enabled=False,
                expected_off_thread_fault=False,
            )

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
            "receipt_scope=validated_exact_participants dimension_worker_scope=per_dimension whole_world_flush_required=false global_flush=false dimension_worker_barrier_completed=true marker_write_included=true "
            "world_commit_participant_and_region_forced=true playerdata_forced_if_transition=true "
            "persisted_state_readback=true",
            f"{smoke.WORLD_DURABLE_RECEIPT}world_id={WORLD_ID} sequence=374 revision=1 "
            f"dimension=minecraft:overworld position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
            "after=minecraft:air after_state_id=0 global_flush=false dimension_worker_barrier_completed=true marker_write_included=true "
            "participant_readback=true "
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

        scope = next(
            line for line in output.splitlines() if line.startswith(smoke.WORLD_DURABLE_RECEIPT_SCOPE)
        )
        without_scope = output.replace(f"{scope}\n", "", 1)
        with self.assertRaisesRegex(RuntimeError, "exact one-cell Rust checkpoint, receipt"):
            smoke.verify_unknown_callback_world_handoff(
                without_scope, self.unknown_callback_action_evidence()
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

    def test_result_report_markers_only_claim_observed_run_evidence(self):
        markers = smoke.m3_observed_report_markers(
            ["WORLD_READY", "SESSION_COMPLETE", "SESSION_COMPLETE", "PLAYER_ACTION_RECEIPTS_ACCEPTED"],
            [
                "WORLD_READY owner=java SERVER_STOP_DEADLINE_EXCEEDED",
                "SESSION_COMPLETE generation=1 after-reload",
            ],
        )

        self.assertEqual(["WORLD_READY", "SESSION_COMPLETE"], markers)

    def test_shutdown_deadline_report_markers_are_bound_to_action_runtime(self):
        action_output = "\n".join(
            (
                f"{smoke.WORLD_READY} world_id=world level=test",
                f"{smoke.SERVER_PROPERTIES_SNAPSHOT_APPLIED} sha256=properties",
                f"{smoke.JAVA_LISTENER_VERIFIED} bind=127.0.0.1:25565",
                f"{smoke.TRANSPORT_READY} rust_grants=40 java_acks=40",
                f"{smoke.PLAYER_ACTION_WORLD_SNAPSHOT} world_id=world sequence=1",
                "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id=world operation_sequence=1",
                f"{smoke.INVENTORY_CALLBACK_COMMITTED} callback_id=test",
                f"{smoke.WORLD_DURABLE_RECEIPT} world_id=world revision=1",
                f"{smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED} revision=1",
                f"{smoke.M3_REGION_WRITE_DELAY_STARTED} source=LD_PRELOAD delay_ms=52000",
                f"{smoke.M3_REGION_WRITE_DELAY_COMPLETED} source=LD_PRELOAD delay_ms=52000",
                "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1",
                "RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED sessions=1",
                "[Server thread/INFO]: Saving chunks for level 'ServerLevel[test]'",
                "RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED elapsed_ms=30000",
            )
        )
        recovery_output = f"{smoke.SESSION_COMPLETE} generation=1 recovered=true\n{smoke.PROFILE_COMPLETE}"

        markers = smoke.m3_runtime_report_markers(
            action_output,
            include_session_completion=True,
            include_player_action=True,
            include_inventory_callback=True,
            include_region_write_delay=True,
            include_durable_inventory=True,
            after_receipt_crash=False,
            shutdown_deadline=True,
        )

        self.assertIn(smoke.WORLD_DURABLE_RECEIPT, markers)
        self.assertIn(smoke.M3_REGION_WRITE_DELAY_STARTED, markers)
        self.assertIn(smoke.M3_REGION_WRITE_DELAY_COMPLETED, markers)
        self.assertIn("RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED ", markers)
        self.assertNotIn(smoke.SESSION_COMPLETE, markers)
        self.assertNotIn(smoke.PROFILE_COMPLETE, markers)
        self.assertNotIn(smoke.PLAYER_ACTION_RECEIPTS_ACCEPTED, markers)
        self.assertIn(smoke.SESSION_COMPLETE, recovery_output)

    def test_missing_observer_reason_matches_the_abrupt_termination_boundary(self):
        self.assertIn(
            "server-stop deadline terminated the process",
            smoke.m3_observer_report_missing_reason(
                after_receipt_crash=False,
                shutdown_deadline=True,
            ),
        )
        self.assertIn(
            "Runtime.halt bypassed",
            smoke.m3_observer_report_missing_reason(
                after_receipt_crash=True,
                shutdown_deadline=False,
            ),
        )
        with self.assertRaises(ValueError):
            smoke.m3_observer_report_missing_reason(
                after_receipt_crash=False,
                shutdown_deadline=False,
            )

    def test_inventory_probe_mod_report_pins_build_and_verified_fixture_copy(self):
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
            )

            expected_sha256 = hashlib.sha256(build_artifact.read_bytes()).hexdigest()
            self.assertEqual(expected_sha256, fingerprints["buildArtifact"]["sha256"])
            self.assertEqual(expected_sha256, fingerprints["fixtureCopy"]["sha256"])
            self.assertEqual(str(build_artifact.resolve()), fingerprints["buildArtifact"]["path"])
            self.assertEqual(str(fixture_copy.resolve()), fingerprints["fixtureCopy"]["path"])

    def test_inventory_probe_mod_report_rejects_a_changed_fixture_copy(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            build_artifact = root / "rs-fabric-m3-inventory-callback-probe-mod.jar"
            build_artifact.write_bytes(b"registered inventory callback mod")
            fixture_mods = root / "fixture" / "mods"
            fixture_mods.mkdir(parents=True)
            (fixture_mods / build_artifact.name).write_bytes(b"different callback mod")

            with self.assertRaisesRegex(RuntimeError, "differs from its verified build artifact"):
                smoke.inventory_probe_mod_artifacts(build_artifact, fixture_mods.parent)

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
        self.assertTrue(playerdata_recovery["samePlayerUuid"])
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
        action = smoke.verify_player_action_identity_after_durable_receipt_crash(
            output,
            client_output,
            crash_boundary="playerdata-force-before-region",
        )
        with self.assertRaisesRegex(RuntimeError, "explicit Protocol 763 loopback profile"):
            smoke.verify_player_action_identity_after_durable_receipt_crash(
                output.replace("mode=OFFLINE", "mode=ONLINE", 1),
                client_output,
                crash_boundary="playerdata-force-before-region",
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
        self.assertTrue(recovery["playerdataRecovery"]["samePlayerUuid"])
        self.assertNotIn("sameAuthenticatedPlayer", recovery["playerdataRecovery"])
        self.assertEqual("discarded", recovery["durableIntentOutcome"])
        self.assertTrue(recovery["savedGlassReadbackWithoutWrite"])
        self.assertTrue(recovery["savedGlassReadbackViewMatch"])
        self.assertTrue(recovery["sameClientIdentitySawGlassInChunkData"])
        self.assertEqual("canonical", recovery["playerdataRecovery"]["recoverySource"])
        self.assertEqual(1, recovery["emptyInventoryPacketsObserved"])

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
            smoke.verify_player_action_identity_after_durable_receipt_crash(
                leaked_receipt,
                client_output,
                crash_boundary="playerdata-force-before-region",
            )
        wrong_playerdata_hash = output.replace("sha256=" + "d" * 64, "sha256=" + "e" * 64, 1)
        with self.assertRaisesRegex(RuntimeError, "do not share one exact identity"):
            smoke.verify_offline_playerdata_force_before_region_crash(
                wrong_playerdata_hash,
                smoke.verify_player_action_identity_after_durable_receipt_crash(
                    wrong_playerdata_hash,
                    client_output,
                    crash_boundary="playerdata-force-before-region",
                ),
            )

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
        self.assertTrue(playerdata_recovery["samePlayerUuid"])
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

    def test_correlates_action_with_retired_session_after_forced_shutdown(self):
        runtime_output, client_output = action_evidence()
        completed = next(
            line for line in runtime_output.splitlines()
            if line.startswith(smoke.SESSION_COMPLETE)
        )
        retired = completed.replace(
            smoke.SESSION_COMPLETE,
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED",
            1,
        )
        runtime_output = runtime_output.replace(completed, retired, 1)

        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            expected_completed_sessions=0,
            allow_retired_only=True,
        )

        self.assertEqual([1], action["sessionGenerations"])
        self.assertEqual(0, action["completedSessions"])
        self.assertTrue(action["sessionRetiredBeforeShutdown"])

    def test_forced_shutdown_requires_inventory_commit_but_no_graceful_summary(self):
        runtime_output, client_output = action_evidence(with_inventory_callback=True)
        completed = next(
            line for line in runtime_output.splitlines()
            if line.startswith(smoke.SESSION_COMPLETE)
        )
        retired = completed.replace(
            smoke.SESSION_COMPLETE,
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED",
            1,
        )
        runtime_output = runtime_output.replace(completed, retired, 1)
        runtime_output = "\n".join(
            line
            for line in runtime_output.splitlines()
            if not line.startswith("RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ")
        )

        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            require_inventory_callback=True,
            expected_completed_sessions=0,
            allow_retired_only=True,
        )

        self.assertEqual(977, action["inventoryCallback"]["clientObservedItemId"])
        self.assertTrue(action["sessionRetiredBeforeShutdown"])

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
                "RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 required_sessions=2 generations=1,2 rust_grants=375 java_acks=375 failure=None",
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
                "RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 required_sessions=2 generations=1,2 rust_grants=375 java_acks=375 failure=None",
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
                "RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 required_sessions=2 generations=1,2 rust_grants=375 java_acks=375 failure=None",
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
            "glass_update=True initial_state_id=519 unpaired_abort_sent=True start_ack=True stop_ack=True "
            "sequence_start=1 sequence_end=3 ack_sequences=2,3 air_update=True final_state_id=0 packets=4\n"
        )

        self.assertEqual(POSITION, smoke.player_action_position_from_client_output(output))
        with self.assertRaisesRegex(RuntimeError, "exactly one exact M3 block-action position"):
            smoke.player_action_position_from_client_output(output + output)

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

    def test_cross_dimension_durable_callback_requires_its_exact_loopback_profile(self):
        runtime_output, client_output = offline_durable_inventory_callback_action_evidence()
        runtime_output = runtime_output.replace(
            "profile=OfflineDurableInventoryCallback mode=OFFLINE",
            "profile=OfflineDurableInventoryCallbackCrossDimensionFlush mode=OFFLINE",
        ).replace(
            "profile=offline-durable-fabric-inventory-callback-with-rust-receipt",
            "profile=offline-durable-cross-dimension-fabric-inventory-callback-with-rust-receipt",
        )
        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            require_inventory_callback=True,
        )

        result = smoke.verify_offline_durable_inventory_callback(
            runtime_output,
            action,
            cross_dimension_flush=True,
        )

        self.assertTrue(result["durableReceipt"])
        self.assertEqual(1, result["durableCommit"]["durableRevision"])

    def test_offline_durable_inventory_shutdown_deadline_omits_graceful_summaries(self):
        runtime_output, client_output = offline_durable_inventory_callback_action_evidence()
        output_lines = []
        for line in runtime_output.splitlines():
            if line.startswith(smoke.SESSION_COMPLETE):
                continue
            if line.startswith((
                "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ",
                "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ",
            )):
                continue
            output_lines.append(line)
        runtime_output = "\n".join(output_lines) + "\n"
        action = smoke.verify_player_action_identity(
            runtime_output,
            client_output,
            require_inventory_callback=True,
            expected_completed_sessions=0,
            allow_retired_only=True,
        )

        result = smoke.verify_offline_durable_inventory_callback(
            runtime_output,
            action,
            shutdown_deadline=True,
        )

        self.assertTrue(result["durableReceipt"])
        self.assertEqual(1, result["durableCommit"]["durableRevision"])
        self.assertTrue(result["sessionRetiredBeforeShutdown"])

    def test_live_tick_save_delay_requires_keepalive_and_real_io_worker_dump(self):
        started_ns = 8_000_000_000
        completed_ns = started_ns + 52_000_000_000
        output = (
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_STARTED "
            "delay_ms=3000 monotonic_ns=1000000000\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_ENDED monotonic_ns=4000000000\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_PROCESS_GROUP_ISOLATED "
            "supervisor_pgid=100 worker_pid=200 worker_pgid=200 "
            "parent_death=SIGKILL stdin=supervisor-relay\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_JVM_SIGNAL_HANDLERS_READY "
            "worker_pid=200 monotonic_ns=7000000000\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED signal=SIGQUIT "
            "worker_pid=200 monotonic_ns=7500000000\n"
            "RS_FABRIC_M3_REGION_WRITE_FAULT_ARMED chunk_x=2 chunk_z=3 region=/fixture/world/region/r.0.0.mca\n"
            "RS_FABRIC_M3_REGION_WRITE_FAULT_TARGET_CHUNK_ACTIVE chunk_x=2 chunk_z=3 "
            "region=/fixture/world/region/r.0.0.mca\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms=52000 target=/fixture/world/region/r.0.0.mca monotonic_ns={started_ns}\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED signal=SIGQUIT "
            f"worker_pid=200 monotonic_ns={started_ns + 1_000_000_000}\n"
            "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=1 id=123 "
            f"monotonic_ns={started_ns + 8_000_000_000}\n"
            "2026-10-31 00:00:00\nFull thread dump OpenJDK\n"
            '"Server thread" #1\njava.lang.Thread.State: RUNNABLE\n'
            "at net.minecraft.server.MinecraftServer.tick(MinecraftServer.java:1)\n"
            '"IO-Worker-1" #2\njava.lang.Thread.State: RUNNABLE\n'
            "at sun.nio.ch.FileDispatcherImpl.pwrite0(Native Method)\n"
            "at net.minecraft.class_4698.method_23701(class_4698.java:1)\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms=52000 target=/fixture/world/region/r.0.0.mca monotonic_ns={completed_ns}\n"
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=2 chunk_z=3 "
            "dimension_worker_barrier_completed=true marker_write_included=true region_file_force=true "
            "region_directory_force=true server_thread_wait=false\n"
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED sequence=1\n"
        )
        report = {
            "status": "ok",
            "login": {
                "playerAction": {
                    "position": [39, 70, 53],
                    "keepAliveResponseMonotonicNs": [started_ns - 1, started_ns + 9_000_000_000],
                    "keepAliveResponses": [
                        {"id": 123, "monotonicNs": started_ns + 9_000_000_000}
                    ],
                }
            },
        }

        result = smoke.verify_live_tick_region_write_delay(
            output,
            report,
            startup_sigquit_sent_monotonic_ns=2_000_000_000,
        )

        self.assertEqual("/fixture/world/region/r.0.0.mca", result["targetRegionFile"])
        self.assertEqual(1, result["keepAliveResponsesDuringDelay"])
        self.assertTrue(result["storageIoWorkerBlockedInRegionWrite"])
        self.assertTrue(result["durabilityGateReleasedAfterWrite"])
        self.assertEqual(200, result["workerProcessGroupId"])
        self.assertTrue(result["foregroundSigquitForwardedExactlyOnce"])
        self.assertTrue(result["startupSigquit"]["sentBeforeWorkerSpawn"])
        self.assertTrue(result["startupSigquit"]["sentBeforeJVMReadiness"])
        self.assertTrue(result["startupSigquit"]["forwardedAfterJVMReadiness"])

        fuse_output = output.replace(
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite64 "
            "delay_ms=52000 target=/fixture/world/region/r.0.0.mca monotonic_ns=8000000000\n",
            "RS_FABRIC_M3_FUSE_KERNEL_WRITE_STARTED request=1 "
            "target=/fixture/world/region/r.0.0.mca size=8192 offset=4096 "
            "wait_limit_ms=52000 caller_tid=201 monotonic_ns=8000000000\n",
        ).replace(
            "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD interface=pwrite64 "
            "delay_ms=52000 target=/fixture/world/region/r.0.0.mca monotonic_ns=60000000000\n",
            "RS_FABRIC_M3_FUSE_KERNEL_WRITE_COMPLETED request=1 "
            "target=/fixture/world/region/r.0.0.mca bytes=8192 monotonic_ns=60000000000\n",
        ).replace(
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=2 chunk_z=3 ",
            "RS_FABRIC_M3_FUSE_DIRECTORY_FSYNC path=/fixture/world/region datasync=0 "
            "monotonic_ns=61000000000\n"
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=2 chunk_z=3 ",
        ).replace(
            '"IO-Worker-1" #2\n',
            '"IO-Worker-1" #2 nid=0xc9\n',
        )
        fuse_result = smoke.verify_live_tick_region_write_delay(
            fuse_output,
            report,
            startup_sigquit_sent_monotonic_ns=2_000_000_000,
            kernel_stall_evidence={
                "firstWriteThread": {
                    "pid": 200,
                    "tid": 201,
                    "wchan": "request_wait_answer",
                    "uninterruptible": False,
                    "waitObject": "fuse_request_wait_answer",
                    "requestCallerTid": 201,
                    "requestTarget": "/fixture/world/region/r.0.0.mca",
                    "requestSize": 8192,
                    "requestOffset": 4096,
                    "exactFuseRequestThread": True,
                }
            },
        )
        self.assertTrue(fuse_result["kernelFUSERequestWaitVerified"])
        self.assertTrue(fuse_result["kernelFUSERegionDirectorySync"]["forwardedToBackingDirectory"])
        self.assertEqual(52_000, fuse_result["delayMilliseconds"])
        for mismatch in (
            {"requestCallerTid": 202, "tid": 202},
            {"requestTarget": "/fixture/world/region/r.1.0.mca"},
            {"requestSize": 4096},
            {"requestOffset": 8192},
        ):
            wrong_syscall_evidence = {
                "firstWriteThread": {
                    "pid": 200,
                    "tid": 201,
                    "wchan": "request_wait_answer",
                    "uninterruptible": False,
                    "requestCallerTid": 201,
                    "requestTarget": "/fixture/world/region/r.0.0.mca",
                    "requestSize": 8192,
                    "requestOffset": 4096,
                    "exactFuseRequestThread": True,
                    **mismatch,
                }
            }
            with self.assertRaisesRegex(RuntimeError, "correlated to its caller TID, path, size, and offset"):
                smoke.verify_live_tick_region_write_delay(
                    fuse_output,
                    report,
                    startup_sigquit_sent_monotonic_ns=2_000_000_000,
                    kernel_stall_evidence=wrong_syscall_evidence,
                )

        with self.assertRaisesRegex(RuntimeError, "not isolated"):
            smoke.verify_live_tick_region_write_delay(
                output.replace("worker_pgid=200", "worker_pgid=100"), report
            )
        with self.assertRaisesRegex(RuntimeError, "exactly once"):
            smoke.verify_live_tick_region_write_delay(
                output.replace(
                    "worker_pid=200 monotonic_ns=9000000000\n",
                    "worker_pid=200 monotonic_ns=9000000000\n"
                    "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED signal=SIGQUIT "
                    "worker_pid=200 monotonic_ns=10000000000\n",
                ),
                report,
                startup_sigquit_sent_monotonic_ns=2_000_000_000,
            )

        early_startup_forward = output.replace(
            "worker_pid=200 monotonic_ns=7500000000\n",
            "worker_pid=200 monotonic_ns=6500000000\n",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "before JVM signal handlers"):
            smoke.verify_live_tick_region_write_delay(
                early_startup_forward,
                report,
                startup_sigquit_sent_monotonic_ns=2_000_000_000,
            )

        worker_spawned_during_startup_window = move_marker_after(
            output,
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_PROCESS_GROUP_ISOLATED ",
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_STARTED ",
        )
        with self.assertRaisesRegex(RuntimeError, "before worker creation"):
            smoke.verify_live_tick_region_write_delay(
                worker_spawned_during_startup_window,
                report,
                startup_sigquit_sent_monotonic_ns=2_000_000_000,
            )

        missing_worker_completion = output.replace(
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=2 chunk_z=3 "
            "dimension_worker_barrier_completed=true marker_write_included=true region_file_force=true "
            "region_directory_force=true server_thread_wait=false\n",
            "",
        )
        with self.assertRaisesRegex(RuntimeError, "completed StorageIoWorker region write"):
            smoke.verify_live_tick_region_write_delay(
                missing_worker_completion,
                report,
                startup_sigquit_sent_monotonic_ns=2_000_000_000,
            )

        report["login"]["playerAction"]["keepAliveResponseMonotonicNs"] = [started_ns - 1]
        report["login"]["playerAction"]["keepAliveResponses"][0]["monotonicNs"] = started_ns - 1
        with self.assertRaisesRegex(RuntimeError, "no KeepAlive response"):
            smoke.verify_live_tick_region_write_delay(
                output,
                report,
                startup_sigquit_sent_monotonic_ns=2_000_000_000,
            )

    def test_live_tick_save_delay_rejects_server_thread_join_and_early_gate_release(self):
        started_ns = 8_000_000_000
        completed_ns = started_ns + 52_000_000_000
        output = (
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_PROCESS_GROUP_ISOLATED "
            "supervisor_pgid=100 worker_pid=200 worker_pgid=200 "
            "parent_death=SIGKILL stdin=supervisor-relay\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_JVM_SIGNAL_HANDLERS_READY "
            "worker_pid=200 monotonic_ns=7000000000\n"
            "RS_FABRIC_M3_REGION_WRITE_FAULT_ARMED chunk_x=2 chunk_z=3 region=/fixture/world/region/r.0.0.mca\n"
            "RS_FABRIC_M3_REGION_WRITE_FAULT_TARGET_CHUNK_ACTIVE chunk_x=2 chunk_z=3 "
            "region=/fixture/world/region/r.0.0.mca\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms=52000 target=/fixture/world/region/r.0.0.mca monotonic_ns={started_ns}\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED signal=SIGQUIT "
            f"worker_pid=200 monotonic_ns={started_ns + 1_000_000_000}\n"
            "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=1 id=123 "
            f"monotonic_ns={started_ns + 1}\n"
            '"Server thread" #1\njava.lang.Thread.State: WAITING\n'
            "at java.util.concurrent.CompletableFuture.join(CompletableFuture.java:1)\n"
            '"IO-Worker-1" #2\njava.lang.Thread.State: RUNNABLE\n'
            "at sun.nio.ch.FileDispatcherImpl.pwrite0(Native Method)\n"
            "at net.minecraft.world.storage.StorageIoWorker.write(StorageIoWorker.java:1)\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms=52000 target=/fixture/world/region/r.0.0.mca monotonic_ns={completed_ns}\n"
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=2 chunk_z=3 "
            "dimension_worker_barrier_completed=true marker_write_included=true region_file_force=true "
            "region_directory_force=true server_thread_wait=false\n"
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED sequence=1\n"
        )
        report = {
            "status": "ok",
            "login": {
                "playerAction": {
                    "position": [39, 70, 53],
                    "keepAliveResponseMonotonicNs": [started_ns + 2],
                    "keepAliveResponses": [{"id": 123, "monotonicNs": started_ns + 2}],
                }
            },
        }

        with self.assertRaisesRegex(RuntimeError, "Server thread was blocked"):
            smoke.verify_live_tick_region_write_delay(output, report)

        output = output.replace("java.lang.Thread.State: WAITING", "java.lang.Thread.State: RUNNABLE")
        output = output.replace("at java.util.concurrent.CompletableFuture.join(CompletableFuture.java:1)\n", "")

        completion_line = (
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=2 chunk_z=3 "
            "dimension_worker_barrier_completed=true marker_write_included=true region_file_force=true "
            "region_directory_force=true server_thread_wait=false\n"
        )
        release_line = "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED sequence=1\n"
        output = output.replace(completion_line + release_line, release_line + completion_line)
        with self.assertRaisesRegex(RuntimeError, "released before"):
            smoke.verify_live_tick_region_write_delay(output, report)

    def test_cross_dimension_flush_requires_overworld_receipt_before_exact_nether_write_completes(self):
        started_ns = 8_000_000_000
        completed_ns = started_ns + 52_000_000_000
        region = "/fixture/world/DIM-1/region/r.1.0.mca"
        output = (
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_STARTED "
            "delay_ms=3000 monotonic_ns=1000000000\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_ENDED monotonic_ns=4000000000\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_PROCESS_GROUP_ISOLATED "
            "supervisor_pgid=100 worker_pid=200 worker_pgid=200 "
            "parent_death=SIGKILL stdin=supervisor-relay\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_JVM_SIGNAL_HANDLERS_READY "
            "worker_pid=200 monotonic_ns=7000000000\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED signal=SIGQUIT "
            "worker_pid=200 monotonic_ns=7500000000\n"
            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED sequence=7 revision=1\n"
            "RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_STAGED "
            "dimension=minecraft:the_nether position=512,80,0 block=minecraft:stone "
            "chunk_x=32 chunk_z=0 owner=java dirty=true exact_region_delay_armed=true\n"
            f"RS_FABRIC_M3_REGION_WRITE_FAULT_ARMED chunk_x=32 chunk_z=0 region={region}\n"
            f"RS_FABRIC_M3_REGION_WRITE_FAULT_TARGET_CHUNK_ACTIVE chunk_x=32 chunk_z=0 region={region}\n"
            "RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_WRITE_SUBMITTED "
            "dimension=minecraft:the_nether chunk_x=32 chunk_z=0 serialized=true storage_worker=nether\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms=52000 target={region} monotonic_ns={started_ns}\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED signal=SIGQUIT "
            f"worker_pid=200 monotonic_ns={started_ns + 1_000_000_000}\n"
            '"Server thread" #1\njava.lang.Thread.State: RUNNABLE\n'
            "at sun.nio.ch.FileDispatcherImpl.pwrite0(Native Method)\n"
            "at dev.rsfabric.frontend.M3WorldCommitPersistentState.verifyRegionChunkState(M3WorldCommitPersistentState.java:1)\n"
            "at dev.rsfabric.frontend.M3WorldCommitPersistentState.forceCompletedRegionWrite(M3WorldCommitPersistentState.java:1)\n"
            "at net.minecraft.server.MinecraftServer.tick(MinecraftServer.java:1)\n"
            '"IO-Worker-1" #2\njava.lang.Thread.State: RUNNABLE\n'
            "at sun.nio.ch.FileDispatcherImpl.pwrite0(Native Method)\n"
            "at net.minecraft.world.storage.StorageIoWorker.write(StorageIoWorker.java:1)\n"
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=world-1 sequence=7 revision=1 "
            "dimension=minecraft:overworld position=39,70,53 after=minecraft:air durable=true\n"
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED tick_sequence=7 "
            "durable_receipt=true\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms=52000 target={region} monotonic_ns={completed_ns}\n"
        )
        client_report = {
            "login": {
                "playerAction": {
                    "keepAliveResponseMonotonicNs": [started_ns + 9_000_000_000],
                    "keepAliveResponses": [
                        {
                            "id": 123,
                            "receivedMonotonicNs": started_ns + 8_000_000_000,
                            "monotonicNs": started_ns + 9_000_000_000,
                        }
                    ],
                }
            }
        }

        evidence = smoke.verify_cross_dimension_flush_delay(
            output,
            "M3_CLIENT_HOLD_OPEN seconds=75\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
            client_report,
            {"durableReceipt": True, "worldId": "world-1", "position": [39, 70, 53]},
            {"startupSigquitSentMonotonicNs": 2_000_000_000},
            Path(region),
        )

        self.assertTrue(evidence["overworldReceiptBeforeNetherWriteComplete"])
        self.assertTrue(evidence["packetGateReleasedBeforeNetherWriteComplete"])
        self.assertTrue(evidence["serverThreadRunnableDuringNetherWrite"])
        self.assertTrue(evidence["serverThreadOnOverworldDurabilityReadbackDuringNetherWrite"])
        self.assertEqual(1, evidence["matchedKeepAliveResponsesDuringDelay"])

        unscoped_server_write = output.replace(
            "M3WorldCommitPersistentState.verifyRegionChunkState",
            "unrelated.WorldStorage.write",
        )
        with self.assertRaisesRegex(RuntimeError, "unscoped pwrite"):
            smoke.verify_cross_dimension_flush_delay(
                unscoped_server_write,
                "M3_CLIENT_HOLD_OPEN seconds=75\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                client_report,
                {"durableReceipt": True, "worldId": "world-1", "position": [39, 70, 53]},
                {"startupSigquitSentMonotonicNs": 2_000_000_000},
                Path(region),
            )

        gate_line = (
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED tick_sequence=7 "
            "durable_receipt=true"
        )
        completion_line = next(
            line for line in output.splitlines() if line.startswith(smoke.M3_REGION_WRITE_DELAY_COMPLETED)
        )
        reordered = output.replace(
            gate_line + "\n" + completion_line + "\n",
            completion_line + "\n" + gate_line + "\n",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "receipt/gate waited for it"):
            smoke.verify_cross_dimension_flush_delay(
                reordered,
                "M3_CLIENT_HOLD_OPEN seconds=75\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                client_report,
                {"durableReceipt": True, "worldId": "world-1", "position": [39, 70, 53]},
                {"startupSigquitSentMonotonicNs": 2_000_000_000},
                Path(region),
            )

    def test_cross_dimension_nether_restore_accepts_dirty_load_without_probe_write(self):
        output = (
            "RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_RESTORED "
            "dimension=minecraft:the_nether position=512,80,0 block=minecraft:stone "
            "chunk_x=32 chunk_z=0 owner=java loaded=true persisted=true read_only_probe=true "
            "chunk_needs_saving_after_load=true write=false\n"
        )
        self.assertEqual(
            {"chunkNeedsSavingAfterRead": True},
            smoke.verify_cross_dimension_nether_chunk_restore(output),
        )
        with self.assertRaisesRegex(RuntimeError, "without mutating it"):
            smoke.verify_cross_dimension_nether_chunk_restore(output.replace("write=false", "write=true"))

    def test_shutdown_deadline_requires_exact_inflight_second_write_and_termination_boundary(self):
        region = "/fixture/world/region/r.2.3.mca"
        output = (
            f"RS_FABRIC_M3_REGION_WRITE_FAULT_ARMED chunk_x=2 chunk_z=3 region={region}\n"
            f"RS_FABRIC_M3_REGION_WRITE_FAULT_TARGET_CHUNK_ACTIVE chunk_x=2 chunk_z=3 region={region}\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms=52000 target={region} monotonic_ns=1000000000\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms=52000 target={region} monotonic_ns=53000000000\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite64 "
            f"delay_ms=52000 target={region} monotonic_ns=54000000000\n"
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1 uuid=00000000-0000-0000-0000-000000000001 "
            "username=M3Installed rust_packets_to_java=9 java_packets_to_rust=6212 "
            "java_outbound_bytes=4643275 rust_disconnect=true java_close=true\n"
            "RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED sessions=1 required_sessions=1 acknowledged_ticks=400\n"
            "[Server thread/INFO]: Saving chunks for level 'ServerLevel[fixture]'/minecraft:overworld\n"
            "Full thread dump OpenJDK 64-Bit Server VM\n"
            '"Server thread" #84\n'
            "java.lang.Thread.State: WAITING (parking)\n"
            "at java.util.concurrent.CompletableFuture.join(CompletableFuture.java:2117)\n"
            "at net.minecraft.world.storage.VersionedChunkStorage.completeAll(VersionedChunkStorage.java:107)\n"
            "at net.minecraft.server.world.ThreadedAnvilChunkStorage.save(ThreadedAnvilChunkStorage.java:473)\n"
            "at net.minecraft.server.MinecraftServer.shutdown(MinecraftServer.java:602)\n"
            '"IO-Worker-17" #89\n'
            "java.lang.Thread.State: RUNNABLE\n"
            "at sun.nio.ch.FileDispatcherImpl.pwrite0(Native Method)\n"
            "at net.minecraft.world.storage.RegionFile.writeChunk(RegionFile.java:396)\n"
            "RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED phase=player-session "
            "elapsed_ms=30004 limit_ms=30000 action=terminate-runtime restart=forbidden-in-process\n"
        )
        evidence = smoke.verify_m3_shutdown_deadline(
            output,
            {"durableReceipt": True, "position": [39, 70, 53]},
            "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
            {
                "secondActiveFileArmed": True,
                "shutdownThreadDumpSignalMonotonicNs": 55,
                "shutdownSaveStartedObserved": True,
            },
        )
        self.assertEqual(region, evidence["targetRegionFile"])
        self.assertEqual(-signal.SIGKILL, evidence["serverProcessExitCode"])
        self.assertTrue(evidence["secondDelayStartedBeforeStopRequest"])
        self.assertTrue(evidence["secondDelayPendingDuringShutdownSave"])
        self.assertFalse(evidence["regionWriteDelayInterrupted"])
        self.assertFalse(evidence["secondDelayCompleted"])
        self.assertTrue(evidence["serverThreadWaitingForRegionSave"])
        self.assertTrue(evidence["storageIoWorkerInRegionPwrite"])

        interrupted_output = (
            output
            + f"\n{smoke.M3_REGION_WRITE_DELAY_INTERRUPTED}source=LD_PRELOAD interface=pwrite64 "
            + f"delay_ms=52000 target={region} monotonic_ns=85000000000\n"
        )
        with self.assertRaisesRegex(RuntimeError, "cannot accept an interrupted user-space write delay"):
            smoke.verify_m3_shutdown_deadline(
                interrupted_output,
                {"durableReceipt": True, "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                {
                    "secondActiveFileArmed": True,
                    "shutdownThreadDumpSignalMonotonicNs": 55,
                    "shutdownSaveStartedObserved": True,
                },
            )

        reordered_lines = output.splitlines()
        delay_indices = [
            index
            for index, line in enumerate(reordered_lines)
            if line.startswith(smoke.M3_REGION_WRITE_DELAY_STARTED)
        ]
        second_delay_line = reordered_lines.pop(delay_indices[1])
        stop_request_index = next(
            index
            for index, line in enumerate(reordered_lines)
            if line.startswith("RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED ")
        )
        reordered_lines.insert(stop_request_index + 1, second_delay_line)
        with self.assertRaisesRegex(RuntimeError, "server shutdown did not cross"):
            smoke.verify_m3_shutdown_deadline(
                "\n".join(reordered_lines),
                {"durableReceipt": True, "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                {
                    "secondActiveFileArmed": True,
                    "shutdownThreadDumpSignalMonotonicNs": 55,
                    "shutdownSaveStartedObserved": True,
                },
            )

        intermediary_output = (
            output
            .replace(
                "net.minecraft.world.storage.VersionedChunkStorage.completeAll(VersionedChunkStorage.java:107)",
                "net.minecraft.class_3977.method_23697(class_3977.java:107)",
            )
            .replace(
                "net.minecraft.server.world.ThreadedAnvilChunkStorage.save(ThreadedAnvilChunkStorage.java:473)",
                "net.minecraft.class_3898.method_17242(class_3898.java:473)",
            )
            .replace(
                "net.minecraft.server.MinecraftServer.shutdown(MinecraftServer.java:602)",
                "net.minecraft.server.MinecraftServer.method_3782(MinecraftServer.java:602)",
            )
            .replace(
                "net.minecraft.world.storage.RegionFile.writeChunk(RegionFile.java:396)",
                "net.minecraft.class_2861.method_21874(class_2861.java:396)",
            )
        )
        intermediary_evidence = smoke.verify_m3_shutdown_deadline(
            intermediary_output,
            {"durableReceipt": True, "position": [39, 70, 53]},
            "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
            {
                "secondActiveFileArmed": True,
                "shutdownThreadDumpSignalMonotonicNs": 55,
                "shutdownSaveStartedObserved": True,
            },
        )
        self.assertTrue(intermediary_evidence["serverThreadWaitingForRegionSave"])

        with self.assertRaisesRegex(RuntimeError, "graceful-stop completion marker"):
            smoke.verify_m3_shutdown_deadline(
                output + f"{smoke.SESSION_COMPLETE} generation=1 uuid=00000000-0000-0000-0000-000000000001\n",
                {"durableReceipt": True, "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                {
                    "secondActiveFileArmed": True,
                    "shutdownThreadDumpSignalMonotonicNs": 55,
                    "shutdownSaveStartedObserved": True,
                },
            )

        with self.assertRaisesRegex(RuntimeError, "same exact 52-second region write"):
            smoke.verify_m3_shutdown_deadline(
                output.replace(f"target={region} monotonic_ns=54000000000", "target=/wrong/r.mca monotonic_ns=54000000000"),
                {"durableReceipt": True, "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                {
                    "secondActiveFileArmed": True,
                    "shutdownThreadDumpSignalMonotonicNs": 55,
                    "shutdownSaveStartedObserved": True,
                },
            )

        kernel_output = output.replace(
            f"RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite64 delay_ms=52000 target={region} monotonic_ns=1000000000",
            f"RS_FABRIC_M3_FUSE_KERNEL_WRITE_STARTED request=1 target={region} size=8192 offset=4096 wait_limit_ms=52000 caller_tid=201 monotonic_ns=1000000000",
            1,
        ).replace(
            f"RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD interface=pwrite64 delay_ms=52000 target={region} monotonic_ns=53000000000",
            f"RS_FABRIC_M3_FUSE_KERNEL_WRITE_COMPLETED request=1 target={region} bytes=8192 monotonic_ns=53000000000",
            1,
        ).replace(
            f"RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite64 delay_ms=52000 target={region} monotonic_ns=54000000000",
            f"RS_FABRIC_M3_FUSE_KERNEL_WRITE_STARTED request=2 target={region} size=8192 offset=8192 wait_limit_ms=120000 caller_tid=201 monotonic_ns=54000000000",
            1,
        )
        kernel_output = kernel_output.replace(
            '"IO-Worker-17" #89\n',
            '"IO-Worker-17" #89 nid=0xc9\n',
            1,
        )
        kernel_output = (
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTED pid=200 world_id=fixture-world "
            "worker=embedded-jvm lease=parent-and-worker\n"
            + kernel_output
        )
        kernel_output += (
            "RS_FABRIC_M3_SERVER_STOP_DEADLINE_SUPERVISOR_SIGNAL_REQUESTED pid=199 signal=SIGUSR1\n"
            "RS_FABRIC_CHILD_WORLD_AUTHORITY_QUARANTINED "
            "reason=forced_child_unreaped release=inherited_worker_descriptor "
            "pid=200 parent_exit=required\n"
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_M3_DEADLINE "
            "action=force-stop-and-detach-worker pid=200 "
            "authority=inherited-descriptor parent_exit=required\n"
        )
        kernel_output += (
            f"RS_FABRIC_M3_FUSE_KERNEL_WRITE_FORCED_ERROR request=2 target={region} "
            "errno=EIO monotonic_ns=85000000000\n"
        )
        kernel_evidence = {
            "workerPid": 200,
            "supervisorPid": 199,
            "worldId": "fixture-world",
            "workerWriteThread": {
                "pid": 200,
                "tid": 201,
                "state": "D (disk sleep)",
                "wchan": "request_wait_answer",
                "waitObject": "fuse_request_wait_answer",
                "requestCallerTid": 201,
                "requestTarget": region,
                "requestSize": 8192,
                "requestOffset": 8192,
                "fuseRequest": 2,
                "exactFuseRequestThread": True,
                "uninterruptible": True,
            },
            "workerWasStillAliveAfterSigkill": True,
            "supervisorAliveAtDeadlineObservation": True,
            "supervisorExitedBeforeFuseRelease": True,
            "workerStillBlockedAfterSupervisorExit": True,
            "worldAuthorityUnavailableWhileWorkerBlocked": True,
            "worldAuthorityUnavailableAfterSupervisorExit": True,
            "fuseReleaseError": "EIO",
            "releaseEioAfterDeadlineMarker": True,
            "supervisorExitCode": -signal.SIGKILL,
            "worldAuthorityReleasedAfterWorkerExit": True,
            "quarantineMarkerObserved": True,
            "secondWriteWaitLimitMilliseconds": 120000,
            "secondWriteBlockedMilliseconds": 31000,
        }
        kernel_runner = {
            "secondActiveFileArmed": True,
            "shutdownThreadDumpSignalMonotonicNs": 55,
            "shutdownSaveStartedObserved": True,
            "kernelStall": kernel_evidence,
        }
        kernel_result = smoke.verify_m3_shutdown_deadline(
            kernel_output,
            {"durableReceipt": True, "worldId": "fixture-world", "position": [39, 70, 53]},
            "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
            kernel_runner,
            kernel_stall=True,
            kernel_stall_world_id="fixture-world",
        )
        self.assertEqual(120000, kernel_result["kernelStall"]["secondWriteWaitLimitMilliseconds"])
        self.assertEqual(31000, kernel_result["kernelStall"]["secondWriteBlockedMilliseconds"])

        for field in (
            "supervisorExitedBeforeFuseRelease",
            "workerStillBlockedAfterSupervisorExit",
            "worldAuthorityUnavailableAfterSupervisorExit",
            "worldAuthorityReleasedAfterWorkerExit",
        ):
            invalid_kernel_runner = {
                **kernel_runner,
                "kernelStall": {**kernel_evidence, field: False},
            }
            with self.assertRaisesRegex(RuntimeError, "FUSE kernel-stall evidence"):
                smoke.verify_m3_shutdown_deadline(
                    kernel_output,
                    {"durableReceipt": True, "worldId": "fixture-world", "position": [39, 70, 53]},
                    "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                    invalid_kernel_runner,
                    kernel_stall=True,
                    kernel_stall_world_id="fixture-world",
                )

        with self.assertRaisesRegex(RuntimeError, "World IDs do not match"):
            smoke.verify_m3_shutdown_deadline(
                kernel_output.replace("world_id=fixture-world", "world_id=other-world", 1),
                {"durableReceipt": True, "worldId": "fixture-world", "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                kernel_runner,
                kernel_stall=True,
                kernel_stall_world_id="fixture-world",
            )
        with self.assertRaisesRegex(RuntimeError, "World IDs do not match"):
            smoke.verify_m3_shutdown_deadline(
                kernel_output,
                {"durableReceipt": True, "worldId": "fixture-world", "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                kernel_runner,
                kernel_stall=True,
                kernel_stall_world_id="other-world",
            )
        with self.assertRaisesRegex(RuntimeError, "World IDs do not match"):
            smoke.verify_m3_shutdown_deadline(
                kernel_output,
                {"durableReceipt": True, "worldId": "other-world", "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                kernel_runner,
                kernel_stall=True,
                kernel_stall_world_id="fixture-world",
            )

        wrong_native_tid_dump = kernel_output.replace("nid=0xc9", "nid=0xca", 1)
        with self.assertRaisesRegex(RuntimeError, "exact second FUSE caller TID"):
            smoke.verify_m3_shutdown_deadline(
                wrong_native_tid_dump,
                {"durableReceipt": True, "worldId": "fixture-world", "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                kernel_runner,
                kernel_stall=True,
                kernel_stall_world_id="fixture-world",
            )

        mislabeled_wait_limit = kernel_output.replace(
            "wait_limit_ms=120000 caller_tid=201 monotonic_ns=54000000000",
            "wait_limit_ms=52000 caller_tid=201 monotonic_ns=54000000000",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "request-specific wait limits"):
            smoke.verify_m3_shutdown_deadline(
                mislabeled_wait_limit,
                {"durableReceipt": True, "worldId": "fixture-world", "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                kernel_runner,
                kernel_stall=True,
                kernel_stall_world_id="fixture-world",
            )

        released_before_deadline = kernel_output.replace(
            "errno=EIO monotonic_ns=85000000000",
            "errno=EIO monotonic_ns=60000000000",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "remain blocked through the measured stop deadline"):
            smoke.verify_m3_shutdown_deadline(
                released_before_deadline,
                {"durableReceipt": True, "worldId": "fixture-world", "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                kernel_runner,
                kernel_stall=True,
                kernel_stall_world_id="fixture-world",
            )

        eio_before_deadline_marker = kernel_output.splitlines()
        forced_error_line = next(
            line
            for line in eio_before_deadline_marker
            if line.startswith("RS_FABRIC_M3_FUSE_KERNEL_WRITE_FORCED_ERROR request=2 ")
        )
        eio_before_deadline_marker.remove(forced_error_line)
        deadline_marker_index = next(
            index
            for index, line in enumerate(eio_before_deadline_marker)
            if line.startswith("RS_FABRIC_M3_SERVER_STOP_DEADLINE_EXCEEDED phase=player-session ")
        )
        eio_before_deadline_marker.insert(deadline_marker_index, forced_error_line)
        with self.assertRaisesRegex(RuntimeError, "received EIO before the M3 stop deadline"):
            smoke.verify_m3_shutdown_deadline(
                "\n".join(eio_before_deadline_marker) + "\n",
                {"durableReceipt": True, "worldId": "fixture-world", "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                kernel_runner,
                kernel_stall=True,
                kernel_stall_world_id="fixture-world",
            )

        wrong_eio_target = kernel_output.replace(
            f"FORCED_ERROR request=2 target={region}",
            "FORCED_ERROR request=2 target=/wrong/r.mca",
            1,
        )
        with self.assertRaisesRegex(RuntimeError, "request-specific wait limits and EIO release"):
            smoke.verify_m3_shutdown_deadline(
                wrong_eio_target,
                {"durableReceipt": True, "worldId": "fixture-world", "position": [39, 70, 53]},
                "M3_CLIENT_HOLD_OPEN seconds=15\nM3_CLIENT_HOLD_OPEN_COMPLETE\n",
                kernel_runner,
                kernel_stall=True,
                kernel_stall_world_id="fixture-world",
            )

    def test_shutdown_deadline_owner_check_pins_minimum_acknowledged_ticks(self):
        output = (
            f"{smoke.WORLD_READY} world_id={WORLD_ID} level=deadline-world "
            "marker_prepared=false marker_registered=false owner=java world_time_owner=rust\n"
            f"{smoke.TRANSPORT_READY} rust_clock_opportunities=40 clock_matched_grants=40 "
            "rust_grants=40 java_acks=40 address=127.0.0.1:25565\n"
            "RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED sessions=1 required_sessions=1 "
            "acknowledged_ticks=670 completion=runtime-profile\n"
        )

        evidence = smoke.verify_m3_world_domain_ownership_at_shutdown_deadline(output)

        self.assertEqual(smoke.M3_REQUIRED_ACKNOWLEDGED_TICKS, evidence["startupAcknowledgedTicks"])
        self.assertEqual(670, evidence["acknowledgedTicksBeforeShutdown"])
        with self.assertRaisesRegex(RuntimeError, "valid stop-request tick count"):
            smoke.verify_m3_world_domain_ownership_at_shutdown_deadline(
                output.replace("acknowledged_ticks=670", "acknowledged_ticks=39")
            )
        with self.assertRaisesRegex(RuntimeError, "lacks its exact Java/Rust domain owner"):
            smoke.verify_m3_world_domain_ownership_at_shutdown_deadline(
                output.replace("java_acks=40", "java_acks=39")
            )

    def test_offline_durable_inventory_post_receipt_crash_recovers_same_world_and_player(self):
        runtime_output, client_output, client_report = (
            offline_durable_inventory_callback_after_receipt_crash_evidence()
        )
        action = smoke.verify_player_action_identity_after_durable_receipt_crash(
            runtime_output,
            client_output,
        )
        action["clientDisconnect"].update(
            smoke.verify_offline_durable_inventory_crash_client_report(client_report, action)
        )
        action = smoke.verify_offline_durable_inventory_callback(
            runtime_output,
            action,
            after_receipt_crash=True,
        )

        self.assertEqual(88, action["durableCommit"]["crashExitCode"])
        self.assertTrue(action["durableCommit"]["receiptAcceptedBeforeCrash"])
        self.assertFalse(action["durableCommit"]["clientPacketsReleasedAfterDurableReceipt"])
        self.assertTrue(action["clientDisconnect"]["startAcknowledged"])
        self.assertFalse(action["clientDisconnect"]["stopAcknowledged"])
        self.assertEqual(
            [action["clientDisconnect"]["startSequence"]],
            action["clientDisconnect"]["acknowledgedSequences"],
        )
        self.assertFalse(action["clientDisconnect"]["inventoryPackets"])
        self.assertEqual(0, action["clientDisconnect"]["postStopBlockUpdates"])

        recovery_runtime, recovery_client = offline_durable_inventory_callback_recovery_evidence(action)
        recovery = smoke.verify_offline_durable_inventory_callback_recovery(
            recovery_runtime,
            recovery_client,
            action,
        )
        self.assertTrue(recovery["sameWorld"])
        self.assertTrue(recovery["samePlayerUuid"])
        self.assertTrue(recovery["savedAirReadbackWithoutWrite"])
        self.assertTrue(recovery["savedDiamondReadbackWithoutWrite"])

    def test_offline_durable_inventory_post_receipt_crash_rejects_gate_release_and_client_packets(self):
        runtime_output, client_output, client_report = (
            offline_durable_inventory_callback_after_receipt_crash_evidence()
        )
        action = smoke.verify_player_action_identity_after_durable_receipt_crash(
            runtime_output,
            client_output,
        )
        bad_report = {
            **client_report,
            "login": {
                **client_report["login"],
                "inventoryUpdates": [{"itemId": 977}],
            },
        }
        with self.assertRaisesRegex(RuntimeError, "observed an inventory packet"):
            smoke.verify_offline_durable_inventory_crash_client_report(bad_report, action)

        escaped_stop_ack = {
            **client_report,
            "login": {
                **client_report["login"],
                "playerAction": {
                    **client_report["login"]["playerAction"],
                    "acknowledgedSequences": [2, 3],
                },
            },
        }
        with self.assertRaisesRegex(RuntimeError, "acknowledged the STOP response"):
            smoke.verify_offline_durable_inventory_crash_client_report(escaped_stop_ack, action)

        mismatched_stop_sequence = {
            **client_report,
            "login": {
                **client_report["login"],
                "playerAction": {
                    **client_report["login"]["playerAction"],
                    "stopSequence": 4,
                },
            },
        }
        with self.assertRaisesRegex(RuntimeError, "sequences differ from the action receipt"):
            smoke.verify_offline_durable_inventory_crash_client_report(
                mismatched_stop_sequence,
                action,
            )

        with self.assertRaisesRegex(RuntimeError, "STOP acknowledgement escaped the packet gate"):
            smoke.verify_player_action_identity_after_durable_receipt_crash(
                runtime_output,
                client_output.replace("stop_ack=False", "stop_ack=True", 1),
            )

        for completion_marker in (
            smoke.PROFILE_COMPLETE,
            "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED",
        ):
            with self.subTest(completion_marker=completion_marker):
                with self.assertRaisesRegex(RuntimeError, "before graceful completion marker"):
                    smoke.verify_player_action_identity_after_durable_receipt_crash(
                        runtime_output + f"\n{completion_marker} injected=true\n",
                        client_output,
                    )

        released = runtime_output + (
            f"\n{smoke.PLAYER_ACTION_DURABILITY_GATE_RELEASED}tick_sequence=374 "
            f"operation_sequence=1 generation=1 position={POSITION[0]},{POSITION[1]},{POSITION[2]} "
            "durable_receipt=true\n"
        )
        with self.assertRaisesRegex(RuntimeError, "released the outbound packet gate"):
            smoke.verify_offline_durable_inventory_callback(
                released,
                action,
                after_receipt_crash=True,
            )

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
        self.assertTrue(result["savedAirReadbackWithoutWrite"])
        self.assertTrue(result["savedDiamondReadbackWithoutWrite"])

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
        with self.assertRaisesRegex(RuntimeError, "recovery-only|same world"):
            smoke.verify_offline_durable_inventory_callback_recovery(
                wrong_revision,
                reload_client,
                action,
            )
        with self.assertRaisesRegex(RuntimeError, "recovery-only|same world"):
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
        with self.assertRaisesRegex(RuntimeError, "same world and player read-only"):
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

        crash_and_success = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--server-directory",
                "/fixture-not-read",
                "--player-durable-inventory-callback-and-reload",
                "--player-durable-inventory-callback-after-receipt-crash-and-reload",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertNotEqual(0, crash_and_success.returncode)
        self.assertIn("profiles are mutually exclusive", crash_and_success.stderr)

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
                f"sequence={sequence} reason=tracked-rust-cell-java-write-could-not-be-transferred",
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
        receipt = next(
            line for line in runtime_output.splitlines() if line.startswith(smoke.WORLD_DURABLE_RECEIPT)
        )
        receipt_scope = next(
            line
            for line in runtime_output.splitlines()
            if line.startswith(smoke.WORLD_DURABLE_RECEIPT_SCOPE)
        )
        reordered = runtime_output.replace(
            f"{accepted}\n{receipt_scope}\n{receipt}",
            f"{receipt}\n{accepted}\n{receipt_scope}",
            1,
        )

        with self.assertRaisesRegex(RuntimeError, "out of order"):
            smoke.verify_online_authenticated_player_action(
                reordered, client_report, auth_evidence, durable=True
            )

    def test_online_authenticated_durable_action_rejects_global_flush_scope(self):
        runtime_output, _, client_report, auth_evidence = durable_action_evidence()
        durable_receipt_start = runtime_output.index(smoke.WORLD_DURABLE_RECEIPT + "world_id=")
        receipt_flush_offset = runtime_output.index("global_flush=false", durable_receipt_start)
        wrong_receipt_marker = (
            runtime_output[:receipt_flush_offset]
            + "global_flush=true"
            + runtime_output[receipt_flush_offset + len("global_flush=false") :]
        )
        for marker, malformed_output in (
            (
                "receipt_scope",
                runtime_output.replace("global_flush=false", "global_flush=true", 1),
            ),
            ("durable_receipt", wrong_receipt_marker),
            (
                "whole_world_flush_required",
                runtime_output.replace("whole_world_flush_required=false", "whole_world_flush_required=true", 1),
            ),
            (
                "receipt_scope",
                runtime_output.replace(
                    "receipt_scope=validated_exact_participants",
                    "receipt_scope=per_dimension",
                    1,
                ),
            ),
            (
                "dimension_worker_scope",
                runtime_output.replace(
                    "dimension_worker_scope=per_dimension",
                    "dimension_worker_scope=exact_participants",
                    1,
                ),
            ),
        ):
            with self.subTest(marker=marker):
                with self.assertRaisesRegex(RuntimeError, "malformed WAL, receipt"):
                    smoke.verify_online_authenticated_player_action(
                        malformed_output, client_report, auth_evidence, durable=True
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


class M3RuntimeLogFinalizationTests(unittest.TestCase):
    def test_fuse_cleanup_finishes_before_final_runtime_log_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            runtime_log = Path(directory) / "runtime.log"
            runtime_log.write_bytes(b"runtime output\n")
            mountpoint = Path(directory) / "region"
            control_root = Path(directory) / "control"
            fuse_process = object()
            seed = {"regionDirectory": mountpoint}

            def stop_and_append(process, stopped_mountpoint, stopped_control_root):
                self.assertIs(process, fuse_process)
                self.assertEqual(stopped_mountpoint, mountpoint)
                self.assertEqual(stopped_control_root, control_root)
                with runtime_log.open("ab") as log:
                    log.write(b"RS_FABRIC_M3_FUSE_MOUNT_STOP result=0\n")

            with mock.patch.object(
                smoke,
                "stop_m3_fuse_region_mount",
                side_effect=stop_and_append,
            ):
                evidence = smoke.finalize_m3_runtime_log(
                    runtime_log,
                    fuse_process=fuse_process,
                    fuse_stall_seed=seed,
                    fuse_control_root=control_root,
                )

            final_bytes = runtime_log.read_bytes()
            self.assertIn(b"RS_FABRIC_M3_FUSE_MOUNT_STOP", final_bytes)
            self.assertEqual(evidence["path"], runtime_log.name)
            self.assertEqual(evidence["bytes"], len(final_bytes))
            self.assertEqual(evidence["sha256"], hashlib.sha256(final_bytes).hexdigest())

    def test_fuse_cleanup_failure_does_not_return_a_partial_log_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            runtime_log = Path(directory) / "runtime.log"
            runtime_log.write_bytes(b"runtime output\n")
            with mock.patch.object(
                smoke,
                "stop_m3_fuse_region_mount",
                side_effect=RuntimeError("injected FUSE cleanup failure"),
            ):
                with self.assertRaisesRegex(RuntimeError, "injected FUSE cleanup failure"):
                    smoke.finalize_m3_runtime_log(
                        runtime_log,
                        fuse_process=object(),
                        fuse_stall_seed={"regionDirectory": Path(directory) / "region"},
                        fuse_control_root=Path(directory) / "control",
                    )


if __name__ == "__main__":
    unittest.main()

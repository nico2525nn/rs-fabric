import gzip
import hashlib
import importlib.util
import json
import os
import queue
import struct
import sys
import tempfile
import unittest
import zlib
from pathlib import Path
from unittest import mock


smoke_module_path = Path(__file__).with_name("phase4-smoke.py")
smoke_module_spec = importlib.util.spec_from_file_location("phase4_smoke_module", smoke_module_path)
smoke_module = importlib.util.module_from_spec(smoke_module_spec)
smoke_module_spec.loader.exec_module(smoke_module)
selected_smoke_modes = smoke_module.selected_smoke_modes
expected_m3_world_time_divergence_failure = smoke_module.expected_m3_world_time_divergence_failure
expected_m3_player_action_world_write_failure = smoke_module.expected_m3_player_action_world_write_failure
expected_m3_unknown_callback_readback_mismatch_shutdown = (
    smoke_module.expected_m3_unknown_callback_readback_mismatch_shutdown
)
read_until = smoke_module.read_until
wait_for_m3_shutdown_region_write_probe_completion = (
    smoke_module.wait_for_m3_shutdown_region_write_probe_completion
)
m3_java_world_authority_mode_sequence_supported = smoke_module.m3_java_world_authority_mode_sequence_supported
read_compressed_nbt = smoke_module.read_compressed_nbt
write_m3_participant_fixture = smoke_module.write_m3_participant_fixture
m3_persisted_receipt_fields = smoke_module.m3_persisted_receipt_fields
m3_persisted_commit_matches = smoke_module.m3_persisted_commit_matches
m3_nondurable_rust_world_time_startup_evidence = smoke_module.m3_nondurable_rust_world_time_startup_evidence
m3_requires_pristine_no_receipt_startup_assertion = (
    smoke_module.m3_requires_pristine_no_receipt_startup_assertion
)
m3_nondurable_rust_owner_expected_receipt = smoke_module.m3_nondurable_rust_owner_expected_receipt
m3_nondurable_rust_world_time_java_owner_participant_matches = (
    smoke_module.m3_nondurable_rust_world_time_java_owner_participant_matches
)
validate_m3_cross_target_crash_receipts = smoke_module.validate_m3_cross_target_crash_receipts
m3_cross_target_candidate_revision_matches_prior = smoke_module.m3_cross_target_candidate_revision_matches_prior
m3_cross_target_first_receipt_matches = smoke_module.m3_cross_target_first_receipt_matches
m3_cross_target_marker_is_remote = smoke_module.m3_cross_target_marker_is_remote
validate_m3_cross_target_prior_chunk = smoke_module.validate_m3_cross_target_prior_chunk
m3_failure_drain_is_bounded = smoke_module.m3_failure_drain_is_bounded
m3_player_clock_counts_match = smoke_module.m3_player_clock_counts_match
markers_are_ordered = smoke_module.markers_are_ordered
phase4_cargo_target_directory = smoke_module.phase4_cargo_target_directory
m3_delay_server_thread_dump_captured = smoke_module.m3_delay_server_thread_dump_captured
m3_tcp_write_observation_matches = smoke_module.m3_tcp_write_observation_matches
m3_region_worker_delay_probe_matches = smoke_module.m3_region_worker_delay_probe_matches
m3_durable_distinct_session_keepalive_matches = (
    smoke_module.m3_durable_distinct_session_keepalive_matches
)
m3_durable_distinct_session_action_matches = smoke_module.m3_durable_distinct_session_action_matches
m3_tick_gate_protocol_probe_should_run = smoke_module.m3_tick_gate_protocol_probe_should_run
m3_shutdown_region_write_delay_probe_matches = smoke_module.m3_shutdown_region_write_delay_probe_matches
m3_world_commit_durable_receipt_scope_matches = smoke_module.m3_world_commit_durable_receipt_scope_matches
m3_world_commit_durable_receipt_chain_matches = smoke_module.m3_world_commit_durable_receipt_chain_matches
m3_world_commit_seed_receipt_chain_matches = smoke_module.m3_world_commit_seed_receipt_chain_matches
run_cleanup_actions = smoke_module.run_cleanup_actions
raise_cleanup_errors = smoke_module.raise_cleanup_errors
MultipleCleanupActionsFailed = smoke_module.MultipleCleanupActionsFailed
m3_disconnect_root_vehicle_restore_matches = smoke_module.m3_disconnect_root_vehicle_restore_matches
m3_region_write_crash_evidence_matches = smoke_module.m3_region_write_crash_evidence_matches
m3_should_validate_generic_region_write_crash = smoke_module.m3_should_validate_generic_region_write_crash
server_properties = smoke_module.server_properties
validate_m3_world_time_failure_reload_server_properties = (
    smoke_module.validate_m3_world_time_failure_reload_server_properties
)
m3_failure_reload_loaded_level_matches = smoke_module.m3_failure_reload_loaded_level_matches
m3_marker_position = smoke_module.m3_marker_position
parse_m3_block_position = smoke_module.parse_m3_block_position
m3_registered_marker_position = smoke_module.m3_registered_marker_position
m3_applied_marker_positions = smoke_module.m3_applied_marker_positions
parse_m3_transaction_summary = smoke_module.parse_m3_transaction_summary
parse_m3_java_world_tick_summary = smoke_module.parse_m3_java_world_tick_summary
parse_m3_world_owner_map_admitted = smoke_module.parse_m3_world_owner_map_admitted
parse_m3_world_owner_map_summary = smoke_module.parse_m3_world_owner_map_summary
parse_m3_world_owner_final_map = smoke_module.parse_m3_world_owner_final_map
m3_world_owner_map_evidence_matches = smoke_module.m3_world_owner_map_evidence_matches
parse_m3_world_domain_summary = smoke_module.parse_m3_world_domain_summary
m3_world_domain_evidence_matches = smoke_module.m3_world_domain_evidence_matches
parse_m3_world_dispatch_summary = smoke_module.parse_m3_world_dispatch_summary
m3_world_dispatch_evidence_matches = smoke_module.m3_world_dispatch_evidence_matches
parse_m3_rust_world_time_summary = smoke_module.parse_m3_rust_world_time_summary
m3_rust_world_time_evidence_matches = smoke_module.m3_rust_world_time_evidence_matches
m3_rust_world_time_mode_sequence_supported = smoke_module.m3_rust_world_time_mode_sequence_supported
m3_player_action_durable_transport_ready = smoke_module.m3_player_action_durable_transport_ready
m3_minecraft_stop_cleanup_required = smoke_module.m3_minecraft_stop_cleanup_required
wait_for_completed_tick_gate_exit = smoke_module.wait_for_completed_tick_gate_exit
phase4_runtime_mode = smoke_module.phase4_runtime_mode
primary_world_authority_capture_marker = smoke_module.primary_world_authority_capture_marker
read_until_or_previously_seen = smoke_module.read_until_or_previously_seen
m3_player_action_expected_result = smoke_module.m3_player_action_expected_result
m3_durable_fabric_callback_enabled = smoke_module.m3_durable_fabric_callback_enabled
m3_durable_player_action_runtime_flags = smoke_module.m3_durable_player_action_runtime_flags
m3_player_action_cross_target_transport_probe_enabled = (
    smoke_module.m3_player_action_cross_target_transport_probe_enabled
)
m3_rust_world_time_enabled_for_scenario = smoke_module.m3_rust_world_time_enabled_for_scenario
m3_java_world_authority_enabled_for_scenario = smoke_module.m3_java_world_authority_enabled_for_scenario
m3_startup_authority_rejection_for_scenario = smoke_module.m3_startup_authority_rejection_for_scenario
m3_ungated_authority_startup_for_scenario = smoke_module.m3_ungated_authority_startup_for_scenario
m3_player_action_reload_client_compression_arguments = (
    smoke_module.m3_player_action_reload_client_compression_arguments
)
m3_player_action_durable_rust_mutation_enabled = (
    smoke_module.m3_player_action_durable_rust_mutation_enabled
)
m3_player_action_persistence_expected_block = smoke_module.m3_player_action_persistence_expected_block
m3_player_action_persistence_probe_phase = smoke_module.m3_player_action_persistence_probe_phase
m3_initial_crash_recovery_view_reset_enabled = smoke_module.m3_initial_crash_recovery_view_reset_enabled
m3_require_player_uuid_continuity = smoke_module.m3_require_player_uuid_continuity
m3_require_empty_hotbar_slot = smoke_module.m3_require_empty_hotbar_slot
m3_player_action_expected_result_state_id = smoke_module.m3_player_action_expected_result_state_id
run_smoke = smoke_module.run_smoke
parse_m3_world_phase_count = smoke_module.parse_m3_world_phase_count
m3_player_expected_glass_state_id = smoke_module.m3_player_expected_glass_state_id
m3_player_action_result_state_id = smoke_module.m3_player_action_result_state_id
m3_player_action_crash_client_final_state_id = smoke_module.m3_player_action_crash_client_final_state_id
m3_player_action_crash_precedes_transport_ready = smoke_module.m3_player_action_crash_precedes_transport_ready
m3_player_fabric_result_state_id = smoke_module.m3_player_fabric_result_state_id
m3_player_persistence_probe = smoke_module.m3_player_persistence_probe
m3_player_persistence_expected_item_id = smoke_module.m3_player_persistence_expected_item_id
m3_player_persistence_expected_packet_id = smoke_module.m3_player_persistence_expected_packet_id
m3_player_persistence_player = smoke_module.m3_player_persistence_player
m3_player_persistence_client_inventory = smoke_module.m3_player_persistence_client_inventory
m3_player_persistence_client_state = smoke_module.m3_player_persistence_client_state
m3_player_block_update_state = smoke_module.m3_player_block_update_state
m3_java_owner_reload_client_state = smoke_module.m3_java_owner_reload_client_state
m3_persistence_region_file = smoke_module.m3_persistence_region_file
m3_entity_region_file = smoke_module.m3_entity_region_file
validate_m3_entity_save_quarantine_manifest = smoke_module.validate_m3_entity_save_quarantine_manifest
validate_m3_world_time_failure_reload_manifest = smoke_module.validate_m3_world_time_failure_reload_manifest
read_m3_world_time_failure_reload_manifest = smoke_module.read_m3_world_time_failure_reload_manifest
validate_m3_rust_world_time_persistence_manifest = smoke_module.validate_m3_rust_world_time_persistence_manifest
read_m3_rust_world_time_persistence_manifest = smoke_module.read_m3_rust_world_time_persistence_manifest
parse_m3_rust_world_time_persistence_observations = (
    smoke_module.parse_m3_rust_world_time_persistence_observations
)
read_m3_saved_level_times = smoke_module.read_m3_saved_level_times
validate_m3_player_persistence_manifest = smoke_module.validate_m3_player_persistence_manifest
read_m3_player_persistence_manifest = smoke_module.read_m3_player_persistence_manifest
validate_m3_player_action_persistence_manifest = smoke_module.validate_m3_player_action_persistence_manifest
read_m3_player_action_persistence_manifest = smoke_module.read_m3_player_action_persistence_manifest
m3_region_file_contains_chunk = smoke_module.m3_region_file_contains_chunk
m3_region_chunk_payload_sha256 = smoke_module.m3_region_chunk_payload_sha256
m3_region_chunk_block_state = smoke_module.m3_region_chunk_block_state
m3_region_chunk_block_name = smoke_module.m3_region_chunk_block_name
m3_region_chunk_stable_sha256 = smoke_module.m3_region_chunk_stable_sha256
m3_player_action_region_chunk_matches_manifest = smoke_module.m3_player_action_region_chunk_matches_manifest
m3_player_action_persistence_java_evidence = smoke_module.m3_player_action_persistence_java_evidence
m3_player_action_durable_commit_evidence = smoke_module.m3_player_action_durable_commit_evidence
m3_rust_world_projection_evidence = smoke_module.m3_rust_world_projection_evidence
m3_player_action_durable_commit_sequence_evidence = (
    smoke_module.m3_player_action_durable_commit_sequence_evidence
)
m3_player_action_packet_gate_release_marker_matches = (
    smoke_module.m3_player_action_packet_gate_release_marker_matches
)
m3_player_action_distinct_session_view_evidence = (
    smoke_module.m3_player_action_distinct_session_view_evidence
)
m3_player_action_distinct_session_target_ready_evidence = (
    smoke_module.m3_player_action_distinct_session_target_ready_evidence
)
m3_player_action_world_authority_checkpoint_evidence = (
    smoke_module.m3_player_action_world_authority_checkpoint_evidence
)
m3_initial_crash_java_fallback_evidence = smoke_module.m3_initial_crash_java_fallback_evidence
m3_player_action_initial_java_fallback_durable_state = (
    smoke_module.m3_player_action_initial_java_fallback_durable_state
)
m3_player_action_durable_baseline_evidence = smoke_module.m3_player_action_durable_baseline_evidence
m3_java_owner_world_commit_baseline_evidence = smoke_module.m3_java_owner_world_commit_baseline_evidence
m3_player_action_cross_target_evidence = smoke_module.m3_player_action_cross_target_evidence
m3_player_action_targets_are_adjacent = smoke_module.m3_player_action_targets_are_adjacent
m3_player_action_runtime_disable_handoff_evidence = (
    smoke_module.m3_player_action_runtime_disable_handoff_evidence
)
m3_player_action_startup_disable_handoff_evidence = (
    smoke_module.m3_player_action_startup_disable_handoff_evidence
)
m3_ungated_authority_startup_completion_evidence = (
    smoke_module.m3_ungated_authority_startup_completion_evidence
)
m3_player_action_runtime_disable_handoff_failure_evidence = (
    smoke_module.m3_player_action_runtime_disable_handoff_failure_evidence
)
m3_player_action_reload_handoff_marker_seen = smoke_module.m3_player_action_reload_handoff_marker_seen
m3_player_action_client_sequence_summary_matches = (
    smoke_module.m3_player_action_client_sequence_summary_matches
)
m3_player_action_expected_cross_target_block = smoke_module.m3_player_action_expected_cross_target_block
m3_player_action_prepare_target_expectation = smoke_module.m3_player_action_prepare_target_expectation
m3_player_action_reject_unrequested_runtime_handoff = (
    smoke_module.m3_player_action_reject_unrequested_runtime_handoff
)
m3_player_action_durable_crash_evidence = smoke_module.m3_player_action_durable_crash_evidence
m3_player_action_intermediate_air_crash_evidence = smoke_module.m3_player_action_intermediate_air_crash_evidence
m3_player_action_fabric_callback_after_write_crash_evidence = (
    smoke_module.m3_player_action_fabric_callback_after_write_crash_evidence
)
m3_player_action_fabric_callback_write_failure_evidence = (
    smoke_module.m3_player_action_fabric_callback_write_failure_evidence
)
m3_player_action_world_write_failure_marker_matches = (
    smoke_module.m3_player_action_world_write_failure_marker_matches
)
m3_durable_commit_property_toggle_rejection_matches = (
    smoke_module.m3_durable_commit_property_toggle_rejection_matches
)
m3_rust_fabric_callback_write_authorizations_match = (
    smoke_module.m3_rust_fabric_callback_write_authorizations_match
)
phase4_orderly_observation_report_required = smoke_module.phase4_orderly_observation_report_required
m3_player_action_crash_client_evidence_matches = smoke_module.m3_player_action_crash_client_evidence_matches
m3_player_action_startup_rollback_crash_evidence = smoke_module.m3_player_action_startup_rollback_crash_evidence
m3_player_action_startup_rollback_reload_evidence = (
    smoke_module.m3_player_action_startup_rollback_reload_evidence
)
m3_startup_rollback_candidate_source = smoke_module.m3_startup_rollback_candidate_source
m3_startup_rollback_receipts_match = smoke_module.m3_startup_rollback_receipts_match
m3_startup_rollback_source_marker_fields = smoke_module.m3_startup_rollback_source_marker_fields
m3_startup_rollback_source_recovery_fields = smoke_module.m3_startup_rollback_source_recovery_fields
m3_player_action_durable_recovery_resolution = smoke_module.m3_player_action_durable_recovery_resolution
m3_queued_crash_evidence_matches = smoke_module.m3_queued_crash_evidence_matches
m3_missing_region_discard_evidence_matches = smoke_module.m3_missing_region_discard_evidence_matches
m3_player_action_durable_baseline_evidence = smoke_module.m3_player_action_durable_baseline_evidence
reject_symlink_path = smoke_module.reject_symlink_path
m3_player_persistence_snapshot = smoke_module.m3_player_persistence_snapshot
m3_player_interaction_target = smoke_module.m3_player_interaction_target
m3_player_interaction_target_position = smoke_module.m3_player_interaction_target_position
m3_player_action_identity_matches = smoke_module.m3_player_action_identity_matches
m3_player_action_transaction_matches = smoke_module.m3_player_action_transaction_matches
m3_player_action_target_transaction_lines = smoke_module.m3_player_action_target_transaction_lines
m3_reconnect_session_evidence = smoke_module.m3_reconnect_session_evidence
m3_concurrent_player_session_evidence = smoke_module.m3_concurrent_player_session_evidence


def m3_startup_rollback_fixture():
    world_id = "00000000-0000-0000-0000-000000000001"
    epoch = "00000000-0000-0000-0000-000000000002"
    idempotency_key = "00000000-0000-0000-0000-000000000003"
    payload = (
        f"RSFCP|1|{world_id}|{epoch}|{idempotency_key}|41|1|minecraft:overworld|3|64|32|"
        "minecraft:glass|519|minecraft:gold_block|2091"
    )
    digest = hashlib.sha256(payload.encode("ascii")).hexdigest()
    participant_digest = "e" * 64
    candidate = {
        "schema": 4,
        "position": [3, 64, 32],
        "block": "minecraft:air",
        "state_id": 0,
        "world_identity_sha256": "a" * 64,
        "region_file": "r.0.1.mca",
        "region_sha256": "b" * 64,
        "region_chunk_sha256": "f" * 64,
        "player_uuid": "00000000-0000-0000-0000-000000000004",
        "playerdata_file": "00000000-0000-0000-0000-000000000004.dat",
        "playerdata_sha256": "c" * 64,
        "commit_sequence": 41,
        "commit_revision": 1,
        "commit_digest": digest,
        "participant_sha256": participant_digest,
        "commit_world_id": world_id,
        "commit_dimension": "minecraft:overworld",
        "commit_before_block": "minecraft:glass",
        "commit_before_state_id": 519,
        "commit_after_block": "minecraft:gold_block",
        "commit_after_state_id": 2091,
    }
    source = m3_startup_rollback_candidate_source(candidate)
    rollback = {
        "schema": 4,
        "position": [3, 64, 32],
        "block": "minecraft:glass",
        "state_id": 519,
        "world_identity_sha256": "a" * 64,
        "region_file": "r.0.1.mca",
        "region_sha256": "d" * 64,
        "region_chunk_sha256": "f" * 64,
        "player_uuid": candidate["player_uuid"],
        "playerdata_file": candidate["playerdata_file"],
        "playerdata_sha256": candidate["playerdata_sha256"],
        "recovery_source": source,
    }
    receipt_fields = m3_persisted_receipt_fields(payload + "|" + digest)
    return candidate, rollback, source, receipt_fields


def m3_world_domain_summary_line(server_ticks, dimension_ticks, overrides=None):
    overrides = overrides or {}
    entries = []
    for dimension, world_ticks in sorted(dimension_ticks.items()):
        for domain in smoke_module.M3_WORLD_TICK_DOMAIN_IDS:
            count = overrides.get((dimension, domain), world_ticks)
            entries.append(f"{dimension}/{domain}={count}")
    return (
        f"RS_FABRIC_M3_WORLD_DOMAIN_SUMMARY server_ticks={server_ticks} "
        f"world_ticks={sum(dimension_ticks.values())} dimension_domain_counts="
        + "|".join(entries)
    )


def m3_world_dispatch_expected_line(dimensions):
    return (
        f"RS_FABRIC_M3_WORLD_DISPATCH_EXPECTED sequence=1 count={len(dimensions)} "
        f"dimensions={'|'.join(dimensions)}"
    )


def m3_world_dispatch_summary_line(server_ticks, dimension_ticks):
    return (
        f"RS_FABRIC_M3_WORLD_DISPATCH_SUMMARY server_ticks={server_ticks} "
        f"world_ticks={sum(dimension_ticks.values())} dimension_counts="
        + "|".join(f"{dimension}={count}" for dimension, count in dimension_ticks.items())
    )


def m3_world_domain_phase_lines(dimensions):
    return [
        f"RS_FABRIC_M3_WORLD_DOMAIN_PHASE sequence=1 dimension={dimension} "
        f"domain={domain} boundary={boundary}"
        for dimension in dimensions
        for domain in smoke_module.M3_WORLD_TICK_DOMAIN_IDS
        for boundary in ("begin", "end")
    ]


def nbt_string(value):
    return struct.pack(">H", len(value)) + value


def nbt_named(tag_id, name, payload):
    return bytes([tag_id]) + nbt_string(name) + payload


def valid_world_state_nbt():
    data = b"".join(
        (
            nbt_named(3, b"schema", struct.pack(">i", 1)),
            nbt_named(4, b"rust_event_sequence", struct.pack(">q", 40)),
            nbt_named(8, b"mod_state", nbt_string(b"phase8-world-state-probe-v1")),
            b"\x00",
        )
    )
    return b"\x0a" + nbt_string(b"") + nbt_named(10, b"data", data) + b"\x00"


class Phase4CargoTargetDirectoryTest(unittest.TestCase):
    def test_default_and_explicit_cargo_targets_stay_under_the_persistent_cache(self):
        with tempfile.TemporaryDirectory() as temp:
            cache = Path(temp) / "cache"
            nested = cache / "goal" / "cargo-target"

            self.assertEqual(
                cache / "phase4-cargo-target",
                phase4_cargo_target_directory({}, cache),
            )
            self.assertEqual(
                nested,
                phase4_cargo_target_directory({"CARGO_TARGET_DIR": str(nested)}, cache),
            )
            with self.assertRaisesRegex(ValueError, "RS_FABRIC_CACHE_ROOT"):
                phase4_cargo_target_directory({"CARGO_TARGET_DIR": "/tmp/phase4-target"}, cache)
            with self.assertRaisesRegex(ValueError, "dedicated child"):
                phase4_cargo_target_directory({"CARGO_TARGET_DIR": str(cache)}, cache)

    def test_cargo_target_symlink_cannot_escape_the_persistent_cache(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            cache = root / "cache"
            cache.mkdir()
            outside = root / "outside"
            outside.mkdir()
            (cache / "escape").symlink_to(outside, target_is_directory=True)

            with self.assertRaisesRegex(ValueError, "RS_FABRIC_CACHE_ROOT"):
                phase4_cargo_target_directory(
                    {"CARGO_TARGET_DIR": str(cache / "escape" / "cargo-target")}, cache
                )


class Phase4CleanupTest(unittest.TestCase):
    def test_all_cleanup_actions_run_and_first_error_is_preserved(self):
        calls = []
        marker_error = RuntimeError("fault marker changed during cleanup")
        shutdown_error = RuntimeError("child shutdown failed")

        def cleanup_markers():
            calls.append("cleanup-markers")
            raise marker_error

        def shutdown_child():
            calls.append("shutdown-child")
            raise shutdown_error

        def close_reader():
            calls.append("close-reader")

        cleanup_errors = run_cleanup_actions(cleanup_markers, shutdown_child, close_reader)

        self.assertEqual(2, len(cleanup_errors))
        self.assertIs(cleanup_errors[0], marker_error)
        self.assertIs(cleanup_errors[1], shutdown_error)
        self.assertEqual(["cleanup-markers", "shutdown-child", "close-reader"], calls)

        with self.assertRaises(MultipleCleanupActionsFailed) as raised:
            raise_cleanup_errors(cleanup_errors)
        self.assertIs(raised.exception.primary_error, marker_error)
        self.assertEqual((shutdown_error,), raised.exception.additional_errors)
        self.assertIs(raised.exception.__cause__, marker_error)
        self.assertIn("child shutdown failed", str(raised.exception))

    def test_single_cleanup_error_keeps_its_original_type_and_identity(self):
        expected_error = TimeoutError("child shutdown timed out")

        with self.assertRaises(TimeoutError) as raised:
            raise_cleanup_errors([expected_error])

        self.assertIs(raised.exception, expected_error)

    def test_completed_tick_gate_gets_a_bounded_natural_exit_window_before_signal(self):
        process = mock.Mock()
        process.wait.return_value = 0

        status = wait_for_completed_tick_gate_exit(
            process,
            "RS_FABRIC_M3_TICK_GATE_COMPLETE",
            timeout_seconds=0.25,
        )

        self.assertEqual(0, status)
        process.wait.assert_called_once_with(timeout=0.25)

    def test_tick_gate_exit_timeout_falls_back_to_existing_signal_cleanup(self):
        process = mock.Mock()
        process.wait.side_effect = smoke_module.subprocess.TimeoutExpired("rs-fabric-runtime", 0.25)

        status = wait_for_completed_tick_gate_exit(
            process,
            "RS_FABRIC_M3_TICK_GATE_COMPLETE",
            timeout_seconds=0.25,
        )

        self.assertIsNone(status)
        process.wait.assert_called_once_with(timeout=0.25)

    def test_other_modes_keep_their_explicit_signal_cleanup(self):
        process = mock.Mock()

        self.assertIsNone(wait_for_completed_tick_gate_exit(process, "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE"))
        process.wait.assert_not_called()


class CompressedNbtReaderTest(unittest.TestCase):
    def setUp(self):
        self.temp_directory = tempfile.TemporaryDirectory()
        self.root = Path(self.temp_directory.name)

    def tearDown(self):
        self.temp_directory.cleanup()

    def write_compressed(self, name, nbt_bytes):
        path = self.root / name
        path.write_bytes(gzip.compress(nbt_bytes))
        return path

    def test_reads_phase8_world_state_schema(self):
        path = self.write_compressed("world-state.dat", valid_world_state_nbt())

        self.assertEqual(
            {
                "data": {
                    "schema": 1,
                    "rust_event_sequence": 40,
                    "mod_state": "phase8-world-state-probe-v1",
                }
            },
            read_compressed_nbt(path),
        )

    def test_typed_nbt_reader_preserves_float_payload_bits(self):
        raw_nan = bytes.fromhex("7f800001")
        nbt = b"\x0a" + nbt_string(b"") + nbt_named(5, b"sample", raw_nan) + b"\x00"
        path = self.write_compressed("typed-float.dat", nbt)

        self.assertEqual(
            ("", (10, {"sample": (5, raw_nan)})),
            read_compressed_nbt(path, preserve_tag_types=True),
        )

    def test_m3_participant_fixture_writer_round_trips_string_and_int_tags(self):
        path = self.root / "world" / "data" / "rsfabric_m3_world_commit.dat"
        path.parent.mkdir(parents=True)
        expected = {
            "data": {
                "schema": 6,
                "committed_receipt": "RSFCP|1|receipt",
                "pending_receipt": "",
                "world_authority_checkpoint": "RSFWA|1|checkpoint",
            },
            "DataVersion": 3465,
        }

        write_m3_participant_fixture(path, expected, self.root)

        self.assertEqual(expected, read_compressed_nbt(path))
        self.assertFalse(path.with_name(path.name + ".startup-test-tmp").exists())


    def test_rejects_invalid_empty_list_element_type(self):
        invalid_list = nbt_named(9, b"invalid", b"\x0d" + struct.pack(">i", 0))
        path = self.write_compressed("invalid-list.dat", b"\x0a" + nbt_string(b"") + invalid_list + b"\x00")

        with self.assertRaisesRegex(ValueError, "invalid NBT list"):
            read_compressed_nbt(path)

    def test_rejects_nul_in_ascii_nbt_string(self):
        path = self.write_compressed("nul-string.dat", b"\x0a" + nbt_string(b"\x00") + b"\x00")

        with self.assertRaisesRegex(ValueError, "NUL NBT string"):
            read_compressed_nbt(path)

    def test_rejects_invalid_gzip_header(self):
        path = self.root / "invalid-gzip.dat"
        path.write_bytes(b"not a gzip stream")

        with self.assertRaisesRegex(ValueError, "invalid compressed NBT"):
            read_compressed_nbt(path)

    def test_converts_zlib_deflate_errors_to_validation_errors(self):
        broken_stream = bytearray(gzip.compress(valid_world_state_nbt()))
        broken_stream[10] = 0xFF
        path = self.root / "invalid-deflate.dat"
        path.write_bytes(broken_stream)

        with self.assertRaisesRegex(ValueError, "invalid compressed NBT"):
            read_compressed_nbt(path)

    def test_rejects_compressed_input_over_one_mib(self):
        path = self.root / "oversized.dat"
        path.write_bytes(b"x" * (1024 * 1024 + 1))

        with self.assertRaisesRegex(ValueError, "exceeds 1048576 bytes"):
            read_compressed_nbt(path)

    def test_rejects_uncompressed_input_over_one_mib(self):
        path = self.write_compressed("oversized-expanded.dat", b"x" * (1024 * 1024 + 1))

        with self.assertRaisesRegex(ValueError, "uncompressed NBT exceeds 1048576 bytes"):
            read_compressed_nbt(path)

    @unittest.skipUnless(
        sys.platform == "linux" and hasattr(os, "O_NOFOLLOW") and hasattr(os, "O_NONBLOCK"),
        "Phase 8 saved-state reader is Linux-only",
    )
    def test_refuses_symlink_input(self):
        target = self.write_compressed("target.dat", valid_world_state_nbt())
        link = self.root / "world-state-link.dat"
        link.symlink_to(target)

        with self.assertRaises(OSError):
            read_compressed_nbt(link)

    def test_fails_closed_outside_supported_platform(self):
        path = self.write_compressed("world-state.dat", valid_world_state_nbt())

        with mock.patch.object(smoke_module.sys, "platform", "win32"):
            with self.assertRaisesRegex(ValueError, "requires Linux"):
                read_compressed_nbt(path)


class M3PersistedReceiptTest(unittest.TestCase):
    def test_decodes_checksummed_receipt_fields(self):
        payload = "RSFCP|1|00000000-0000-0000-0000-000000000001|00000000-0000-0000-0000-000000000002"
        payload += "|00000000-0000-0000-0000-000000000003|1|1|minecraft:overworld|1|80|0"
        payload += "|minecraft:air|0|minecraft:gold_block|2091"
        encoded = payload + "|" + smoke_module.hashlib.sha256(payload.encode("ascii")).hexdigest()

        fields = m3_persisted_receipt_fields(encoded)

        self.assertEqual("1", fields[5])
        self.assertEqual("minecraft:air", fields[11])
        self.assertEqual("minecraft:gold_block", fields[13])

    def test_rejects_receipt_checksum_mismatch(self):
        payload = "RSFCP|1|00000000-0000-0000-0000-000000000001|00000000-0000-0000-0000-000000000002"
        payload += "|00000000-0000-0000-0000-000000000003|1|1|minecraft:overworld|1|80|0"
        payload += "|minecraft:air|0|minecraft:gold_block|2091"
        with self.assertRaisesRegex(ValueError, "checksum"):
            m3_persisted_receipt_fields(payload + "|" + "0" * 64)

    def test_durable_recovery_requires_empty_or_exactly_promoted_disk_participant(self):
        world_id = "00000000-0000-0000-0000-000000000001"
        position = [-8, 72, -7]
        digest = "a" * 64
        candidate = {
            "commit_sequence": 351,
            "commit_revision": 1,
            "position": position,
            "block": "minecraft:air",
            "state_id": 0,
            "commit_digest": digest,
        }
        empty_participant = {
            "schema": 4,
            "committed_receipt": "",
            "pending_receipt": "",
            "rollback_receipt": "",
        }
        self.assertEqual(
            "discarded",
            m3_player_action_durable_recovery_resolution(
                empty_participant,
                phase="queued-reload",
                world_id=world_id,
                candidate_manifest={},
                baseline_state_id=519,
            ),
        )
        self.assertEqual(
            "discarded",
            m3_player_action_durable_recovery_resolution(
                empty_participant,
                phase="world-write-failure-reload",
                world_id=world_id,
                candidate_manifest={},
                baseline_state_id=519,
            ),
        )
        for phase in ("callback-world-write-failure-reload", "callback-after-write-reload"):
            with self.subTest(phase=phase):
                self.assertEqual(
                    "discarded",
                    m3_player_action_durable_recovery_resolution(
                        empty_participant,
                        phase=phase,
                        world_id=world_id,
                        candidate_manifest={},
                        baseline_state_id=519,
                    ),
                )
        stale_participant = {**empty_participant, "pending_receipt": "stale"}
        with self.assertRaisesRegex(ValueError, "stale WAL"):
            m3_player_action_durable_recovery_resolution(
                stale_participant,
                phase="queued-reload",
                world_id=world_id,
                candidate_manifest={},
                baseline_state_id=519,
            )

        receipt_fields = [
            "RSFCP",
            "1",
            world_id,
            "00000000-0000-0000-0000-000000000002",
            "00000000-0000-0000-0000-000000000003",
            "351",
            "1",
            "minecraft:overworld",
            *map(str, position),
            "minecraft:glass",
            "519",
            "minecraft:air",
            "0",
        ]
        receipt_payload = "|".join(receipt_fields)
        candidate["commit_digest"] = hashlib.sha256(receipt_payload.encode("ascii")).hexdigest()
        receipt = receipt_payload + "|" + candidate["commit_digest"]
        promoted_participant = {
            "schema": 4,
            "committed_receipt": receipt,
            "pending_receipt": "",
            "rollback_receipt": "",
        }
        self.assertEqual(
            "promoted",
            m3_player_action_durable_recovery_resolution(
                promoted_participant,
                phase="region-write-reload",
                world_id=world_id,
                candidate_manifest=candidate,
                baseline_state_id=519,
            ),
        )
        callback_candidate = {
            **candidate,
            "block": "minecraft:gold_block",
            "state_id": 2091,
        }
        callback_fields = [
            *receipt_fields[:-2],
            "minecraft:gold_block",
            "2091",
        ]
        callback_payload = "|".join(callback_fields)
        callback_digest = hashlib.sha256(callback_payload.encode("ascii")).hexdigest()
        callback_candidate["commit_digest"] = callback_digest
        callback_participant = {
            **promoted_participant,
            "committed_receipt": callback_payload + "|" + callback_digest,
        }
        self.assertEqual(
            "promoted",
            m3_player_action_durable_recovery_resolution(
                callback_participant,
                phase="callback-region-write-reload",
                world_id=world_id,
                candidate_manifest=callback_candidate,
                baseline_state_id=519,
            ),
        )
        with self.assertRaisesRegex(ValueError, "exact promoted receipt"):
            m3_player_action_durable_recovery_resolution(
                promoted_participant,
                phase="region-write-reload",
                world_id=world_id,
                candidate_manifest={**candidate, "commit_digest": "b" * 64},
                baseline_state_id=519,
            )
        with self.assertRaisesRegex(ValueError, "invalid schema"):
            m3_player_action_durable_recovery_resolution(
                {**promoted_participant, "schema": 3},
                phase="region-write-reload",
                world_id=world_id,
                candidate_manifest=candidate,
                baseline_state_id=519,
            )


class M3PlayerPersistenceSnapshotTest(unittest.TestCase):
    def test_snapshots_playerdata_stats_and_advancements_by_path_and_content(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            world = root / "world"
            (world / "playerdata").mkdir(parents=True)
            (world / "stats").mkdir()
            (world / "advancements").mkdir()
            (world / "playerdata" / "player.dat").write_bytes(b"player")
            (world / "stats" / "player.json").write_bytes(b"stats")
            (world / "advancements" / "player.json").write_bytes(b"advancements")

            baseline = m3_player_persistence_snapshot(root, world)
            self.assertEqual(
                {"playerdata/player.dat", "stats/player.json", "advancements/player.json"},
                set(baseline),
            )
            self.assertEqual(baseline, m3_player_persistence_snapshot(root, world))
            (world / "playerdata" / "player.dat").write_bytes(b"changed")
            self.assertNotEqual(baseline, m3_player_persistence_snapshot(root, world))

    @unittest.skipUnless(os.name == "posix", "symlink fixture requires POSIX test privileges")
    def test_snapshot_rejects_playerdata_symlinks(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            world = root / "world"
            playerdata = world / "playerdata"
            playerdata.mkdir(parents=True)
            outside = root / "outside.dat"
            outside.write_bytes(b"outside")
            (playerdata / "linked.dat").symlink_to(outside)

            with self.assertRaisesRegex(RuntimeError, "symbolic link"):
                m3_player_persistence_snapshot(root, world)


class M3PlayerIdentityContinuityTest(unittest.TestCase):
    def test_restart_requires_the_same_player_uuid_in_every_startup_mode(self):
        player_uuid = "8d0c12d3-b23f-3fb5-8c8f-0685cf229bf0"
        self.assertIsNone(m3_require_player_uuid_continuity(player_uuid, player_uuid))
        with self.assertRaisesRegex(AssertionError, "seed=.*reload="):
            m3_require_player_uuid_continuity(
                "a108ec20-9362-48ed-21f2-12afa5564208",
                player_uuid,
            )


class M3EntitySaveQuarantineManifestTest(unittest.TestCase):
    def test_baseline_manifest_binds_entity_region_to_the_exact_marker_chunk(self):
        position = [-206, 80, 388]
        manifest = {
            "schema": 1,
            "position": position,
            "chunk": [-13, 24],
            "entity_uuid": "00000000-0000-0000-0000-000000000001",
            "custom_name": "RS_FABRIC_M3_ENTITY_BASELINE",
            "region_file": "r.-1.0.mca",
            "chunk_sha256": "a" * 64,
        }

        self.assertEqual(manifest, validate_m3_entity_save_quarantine_manifest(manifest))
        self.assertEqual(
            Path("run/phase8-custom-world/entities/r.-1.0.mca"),
            m3_entity_region_file("run", position),
        )

    def test_baseline_manifest_rejects_other_chunks_and_regions(self):
        manifest = {
            "schema": 1,
            "position": [-206, 80, 388],
            "chunk": [-13, 24],
            "entity_uuid": "00000000-0000-0000-0000-000000000001",
            "custom_name": "RS_FABRIC_M3_ENTITY_BASELINE",
            "region_file": "r.-1.0.mca",
            "chunk_sha256": "a" * 64,
        }

        with self.assertRaisesRegex(ValueError, "chunk"):
            validate_m3_entity_save_quarantine_manifest({**manifest, "chunk": [0, 0]})
        with self.assertRaisesRegex(ValueError, "region path"):
            validate_m3_entity_save_quarantine_manifest({**manifest, "region_file": "r.0.0.mca"})


class M3DurableDistinctSessionActionResultTest(unittest.TestCase):
    def test_only_the_client_configured_for_acknowledged_abort_must_report_it(self):
        alpha = (
            "M3_PLAYER_BLOCK_BREAK_OK position=(1, 2, 3) glass_update=True "
            "unpaired_abort_sent=True acknowledged_abort_handoff=False final_state_id=0"
        )
        beta = (
            "M3_PLAYER_BLOCK_BREAK_OK position=(4, 5, 6) glass_update=True "
            "unpaired_abort_sent=True acknowledged_abort_handoff=True final_state_id=0"
        )

        self.assertTrue(m3_durable_distinct_session_action_matches(alpha, (1, 2, 3), 0, False))
        self.assertTrue(m3_durable_distinct_session_action_matches(beta, (4, 5, 6), 0, True))
        self.assertFalse(m3_durable_distinct_session_action_matches(alpha, (1, 2, 3), 0, True))
        self.assertFalse(m3_durable_distinct_session_action_matches(beta, (4, 5, 6), 0, False))


class M3DurableHotbarSelectionTest(unittest.TestCase):
    def test_requires_the_exact_selected_hotbar_slot_to_be_empty(self):
        with mock.patch.object(
            smoke_module,
            "read_compressed_nbt",
            return_value={"Inventory": [{"Slot": 0, "id": "minecraft:wheat_seeds", "Count": 1}]},
        ):
            self.assertTrue(m3_require_empty_hotbar_slot(Path("player.dat"), 1))

    def test_rejects_an_occupied_or_malformed_hotbar_slot(self):
        for inventory in (
            [{"Slot": 1, "id": "minecraft:stone", "Count": 1}],
            [{"Slot": "1", "id": "minecraft:stone", "Count": 1}],
        ):
            with self.subTest(inventory=inventory), mock.patch.object(
                smoke_module,
                "read_compressed_nbt",
                return_value={"Inventory": inventory},
            ):
                with self.assertRaises(AssertionError):
                    m3_require_empty_hotbar_slot(Path("player.dat"), 1)

    def test_rejects_invalid_hotbar_indices(self):
        for slot in (-1, 9, True):
            with self.subTest(slot=slot), self.assertRaisesRegex(ValueError, "between 0 and 8"):
                m3_require_empty_hotbar_slot(Path("player.dat"), slot)


class M3UnknownCallbackProbeModStagingTest(unittest.TestCase):
    def setUp(self):
        self.temp_directory = tempfile.TemporaryDirectory()
        self.root = Path(self.temp_directory.name)
        self.cache_root = self.root / "cache"
        self.cache_root.mkdir()
        self.scenario = self.cache_root / "phase4-runs" / "m3-player-action-persistence-prepare-test"
        self.scenario.mkdir(parents=True)
        (self.scenario / smoke_module.SCENARIO_DIRECTORY_MARKER).write_text(
            smoke_module.SCENARIO_DIRECTORY_MARKER_CONTENT,
            encoding="utf-8",
        )
        (self.scenario / "mods").mkdir()
        self.mod_jar = self.root / "rs-fabric-m3-inventory-callback-probe-mod.jar"
        self.mod_jar.write_bytes(b"test-only M3 callback Mod artifact")

    def tearDown(self):
        self.temp_directory.cleanup()

    def test_stages_exact_probe_mod_into_existing_prepared_scenario_idempotently(self):
        destination = self.scenario / "mods" / self.mod_jar.name
        expected = hashlib.sha256(self.mod_jar.read_bytes()).hexdigest()

        self.assertEqual(
            expected,
            smoke_module.stage_m3_unknown_callback_probe_mod(
                self.scenario,
                self.cache_root,
                self.mod_jar,
            ),
        )
        self.assertEqual(self.mod_jar.read_bytes(), destination.read_bytes())
        self.assertEqual(
            expected,
            smoke_module.stage_m3_unknown_callback_probe_mod(
                self.scenario,
                self.cache_root,
                self.mod_jar,
            ),
        )

    def test_refuses_unowned_scenarios_symlinks_and_conflicting_existing_mods(self):
        destination = self.scenario / "mods" / self.mod_jar.name
        destination.write_bytes(b"different artifact")
        with self.assertRaisesRegex(RuntimeError, "different bytes"):
            smoke_module.stage_m3_unknown_callback_probe_mod(
                self.scenario,
                self.cache_root,
                self.mod_jar,
            )

        destination.unlink()
        marker = self.scenario / smoke_module.SCENARIO_DIRECTORY_MARKER
        marker.unlink()
        with self.assertRaisesRegex(RuntimeError, "unowned scenario"):
            smoke_module.stage_m3_unknown_callback_probe_mod(
                self.scenario,
                self.cache_root,
                self.mod_jar,
            )

        marker.write_text(smoke_module.SCENARIO_DIRECTORY_MARKER_CONTENT, encoding="utf-8")
        outside_mods = self.root / "outside-mods"
        outside_mods.mkdir()
        (self.scenario / "mods").rmdir()
        (self.scenario / "mods").symlink_to(outside_mods, target_is_directory=True)
        with self.assertRaisesRegex(RuntimeError, "symbolic link"):
            smoke_module.stage_m3_unknown_callback_probe_mod(
                self.scenario,
                self.cache_root,
                self.mod_jar,
            )


class SmokeModeSelectionTest(unittest.TestCase):
    def test_m3_save_timing_probe_is_scoped_to_distinct_session_crash_recovery(self):
        smoke_module.validate_m3_save_timing_probe_scope(False, False)
        smoke_module.validate_m3_save_timing_probe_scope(True, True)
        with self.assertRaisesRegex(ValueError, "distinct-session durable crash-recovery"):
            smoke_module.validate_m3_save_timing_probe_scope(True, False)

    def test_m3_save_timing_probe_is_enabled_only_during_live_region_write_action(self):
        mode = smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_WRITE_CRASH_MODE
        self.assertTrue(smoke_module.m3_save_timing_probe_enabled_for_mode(True, mode))
        self.assertFalse(smoke_module.m3_save_timing_probe_enabled_for_mode(False, mode))
        self.assertFalse(
            smoke_module.m3_save_timing_probe_enabled_for_mode(
                True,
                smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_WRITE_RELOAD_MODE,
            )
        )
        self.assertFalse(
            smoke_module.m3_save_timing_probe_enabled_for_mode(True, "phase4-smoke")
        )

    def test_fixed_player_action_position_accepts_bounded_exact_coordinates(self):
        self.assertEqual((-73, 70, 138), parse_m3_block_position("-73,70,138"))
        self.assertEqual((-29_999_984, -64, 29_999_983), parse_m3_block_position("-29999984,-64,29999983"))
        self.assertEqual((29_999_983, 319, -29_999_984), parse_m3_block_position("29999983,319,-29999984"))

    def test_fixed_player_action_position_rejects_malformed_or_out_of_world_coordinates(self):
        for value in ("-73,70", "-73,70,138,1", "-73, 70,138", "x,70,138", "-73,+70,138"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                parse_m3_block_position(value)
        for value in (
            "-29999985,70,0",
            "29999984,70,0",
            "0,-65,0",
            "0,320,0",
            "0,70,-29999985",
            "0,70,29999984",
        ):
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "outside"):
                parse_m3_block_position(value)

    def test_m3_diagnostic_level_seed_accepts_signed_64_bit_values(self):
        self.assertEqual(-(1 << 63), smoke_module.validate_m3_level_seed(-(1 << 63)))
        self.assertEqual((1 << 63) - 1, smoke_module.validate_m3_level_seed((1 << 63) - 1))
        self.assertIn(
            "level-seed=-2601013356324841465",
            server_properties(25566, level_seed=-2601013356324841465).splitlines(),
        )

    def test_m3_diagnostic_level_seed_rejects_non_integer_or_out_of_range_values(self):
        for value in (True, False, "1", 1.0, -(1 << 63) - 1, 1 << 63):
            with self.subTest(value=value), self.assertRaises(ValueError):
                smoke_module.validate_m3_level_seed(value)

    def test_fixed_target_trace_control_can_run_with_or_without_instrumentation(self):
        target = (-73, 70, 138)
        seed_mode = smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE
        prepare_mode = smoke_module.M3_PLAYER_ACTION_PERSISTENCE_PREPARE_MODE

        self.assertTrue(smoke_module.m3_fixed_target_outbound_trace_enabled(target, seed_mode, False))
        self.assertFalse(smoke_module.m3_fixed_target_outbound_trace_enabled(target, seed_mode, True))
        self.assertFalse(smoke_module.m3_fixed_target_outbound_trace_enabled(target, prepare_mode, False))
        with self.assertRaisesRegex(ValueError, "fixed-target"):
            smoke_module.m3_fixed_target_outbound_trace_enabled(None, seed_mode, True)
        with self.assertRaisesRegex(ValueError, "shutdown region-write-delay"):
            smoke_module.m3_fixed_target_outbound_trace_enabled(target, seed_mode, True, True)

    def test_pristine_no_receipt_assertion_excludes_persisted_receipt_restarts(self):
        self.assertTrue(
            m3_requires_pristine_no_receipt_startup_assertion(
                "m3-tick-gate", True, False, False, False
            )
        )
        self.assertFalse(
            m3_requires_pristine_no_receipt_startup_assertion(
                "m3-tick-gate", True, False, True, False
            )
        )
        self.assertFalse(
            m3_requires_pristine_no_receipt_startup_assertion(
                "m3-tick-gate", True, False, False, True
            )
        )

    def test_cross_target_client_sequence_summary_requires_both_durable_actions(self):
        primary = (31, 70, -64)
        secondary = (31, 70, -63)
        success = (
            "M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK actions=2 first=(31, 70, -64) second=(31, 70, -63) "
            "final_state_ids=0 second_final_state_id=0 second_handoff_failure_disconnect=False "
            "same_connection=true sequence_ranges=1-3,4-6"
        )
        fenced_failure = (
            "M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK actions=2 first=(31, 70, -64) second=(31, 70, -63) "
            "final_state_ids=0 second_final_state_id=None second_handoff_failure_disconnect=True "
            "same_connection=true sequence_ranges=1-3,4-6"
        )
        legacy_success_summary = (
            "M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK actions=2 first=(31, 70, -64) second=(31, 70, -63) "
            "final_state_ids=0,0 same_connection=true sequence_ranges=1-3,4-6"
        )
        self.assertTrue(
            m3_player_action_client_sequence_summary_matches(success, primary, secondary, 0)
        )
        self.assertFalse(
            m3_player_action_client_sequence_summary_matches(fenced_failure, primary, secondary, 0)
        )
        self.assertFalse(
            m3_player_action_client_sequence_summary_matches(legacy_success_summary, primary, secondary, 0)
        )

    def test_cross_target_persisted_state_tracks_runtime_handoff_outcome(self):
        self.assertEqual(
            "minecraft:glass",
            m3_player_action_expected_cross_target_block(
                "m3-player-action-persistence-prepare", "minecraft:glass", True, False, None
            ),
        )
        for mode in ("m3-player-action-persistence-seed", "m3-player-action-persistence-reload"):
            with self.subTest(mode=mode):
                self.assertEqual(
                    "minecraft:air",
                    m3_player_action_expected_cross_target_block(
                        mode, "minecraft:glass", True, False, "participant-force"
                    ),
                )
        self.assertEqual(
            "minecraft:air",
            m3_player_action_expected_cross_target_block(
                "m3-player-action-persistence-seed", "minecraft:glass", True, True, None
            ),
        )
        self.assertEqual(
            "minecraft:stone",
            m3_player_action_expected_cross_target_block(
                "m3-player-action-persistence-reload", "minecraft:air", True, True, None
            ),
        )
        self.assertEqual(
            "minecraft:stone",
            m3_player_action_expected_cross_target_block(
                "m3-player-action-persistence-seed", "minecraft:glass", True, False, None
            ),
        )

    def test_distinct_session_restart_keeps_both_durable_air_mutations(self):
        for mode in ("m3-player-action-persistence-seed", "m3-player-action-persistence-reload"):
            with self.subTest(mode=mode):
                self.assertEqual(
                    "minecraft:air",
                    m3_player_action_expected_cross_target_block(
                        mode,
                        "minecraft:air",
                        True,
                        False,
                        None,
                        distinct_session_actions=True,
                    ),
                )
                self.assertEqual(
                    "minecraft:gold_block",
                    m3_player_action_expected_cross_target_block(
                        mode,
                        "minecraft:gold_block",
                        True,
                        False,
                        None,
                        distinct_session_actions=True,
                        durable_fabric_mod_commit=True,
                    ),
                )
        m3_player_action_reject_unrequested_runtime_handoff([
            "M3_PLAYER_ACTION_PERSISTENCE_RELOADED position=(1, 73, -8) block=minecraft:air"
        ])
        with self.assertRaisesRegex(AssertionError, "before verifying both player mutations"):
            m3_player_action_reject_unrequested_runtime_handoff([
                "RS_FABRIC_M3_PLAYER_ACTION_AUTHORITY_HANDOFF_AFTER_DISABLE revision=2"
            ])

    def test_rust_player_close_evidence_selects_the_expected_transport_boundary(self):
        output = "\n".join(
            (
                "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=0 reason=Minecraft_server_stopped",
                "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=0 reason=Rust_transport_closed",
            )
        )
        transport_close = smoke_module.m3_rust_player_session_closed_match(
            output, "Rust_transport_closed"
        )
        self.assertIsNotNone(transport_close)
        self.assertEqual("Rust_transport_closed", transport_close.group(3))
        bridge_close = smoke_module.m3_rust_player_session_closed_match(
            output, "Rust_player-session_bridge_failed"
        )
        self.assertIsNone(bridge_close)

    def test_player_close_deferred_only_matches_the_exact_unresolved_durable_gate(self):
        deferred_marker = (
            "RS_FABRIC_M3_RUST_PLAYER_CLOSE_FAILED generation=1 terminal=false error="
            + smoke_module.M3_PLAYER_SESSION_DEFERRED_DURABLE_GATE_ERROR
        )
        terminal_retry_marker = deferred_marker.replace("terminal=false", "terminal=true")
        tick_stopped = "RS_FABRIC_M3_TICK_STOPPED reason=acknowledgement-failed ticks=370"
        action_summary = (
            "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=1 "
            "world_change=false action_transaction_committed=false"
        )
        shutdown_complete = (
            "RS_FABRIC_M3_ERROR_SHUTDOWN_COMPLETE server_stopped=true "
            "shutdown=saved-and-stopped acknowledged_ticks=Some(369) "
            "stop_error=None observation_error=None"
        )
        lifecycle = "\n".join(
            (deferred_marker, tick_stopped, action_summary, terminal_retry_marker, shutdown_complete)
        )
        matches = smoke_module.m3_rust_player_session_close_deferred_matches(
            lifecycle,
            smoke_module.M3_PLAYER_SESSION_DEFERRED_DURABLE_GATE_ERROR,
        )
        self.assertEqual(2, len(matches))
        self.assertEqual(("1", "false"), matches[0].groups()[:2])
        self.assertEqual(("1", "true"), matches[1].groups()[:2])

        self.assertEqual(
            (),
            smoke_module.m3_rust_player_session_close_deferred_matches(
                deferred_marker,
                smoke_module.M3_PLAYER_SESSION_DEFERRED_DURABLE_GATE_ERROR,
            )
        )
        self.assertEqual(
            (),
            smoke_module.m3_rust_player_session_close_deferred_matches(
                lifecycle.replace(
                    "unresolved durable world gate", "other reason"
                ),
                smoke_module.M3_PLAYER_SESSION_DEFERRED_DURABLE_GATE_ERROR,
            )
        )
        self.assertEqual(
            (),
            smoke_module.m3_rust_player_session_close_deferred_matches(
                deferred_marker + "\n" + deferred_marker,
                smoke_module.M3_PLAYER_SESSION_DEFERRED_DURABLE_GATE_ERROR,
            )
        )
        self.assertEqual(
            (),
            smoke_module.m3_rust_player_session_close_deferred_matches(
                "\n".join(
                    (deferred_marker, terminal_retry_marker, tick_stopped, action_summary, shutdown_complete)
                ),
                smoke_module.M3_PLAYER_SESSION_DEFERRED_DURABLE_GATE_ERROR,
            ),
        )
        self.assertEqual(
            (),
            smoke_module.m3_rust_player_session_close_deferred_matches(
                lifecycle + "\nRS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=0 reason=Minecraft_server_stopped",
                smoke_module.M3_PLAYER_SESSION_DEFERRED_DURABLE_GATE_ERROR,
            ),
        )

    def test_cross_target_storage_marker_is_not_expected_in_the_players_spawn_view(self):
        for phase in (
            "cross-target-queued-crash",
            "cross-target-queued-crash-reload",
            "cross-target-region-write-crash",
            "cross-target-region-write-crash-reload",
        ):
            with self.subTest(phase=phase):
                self.assertTrue(m3_cross_target_marker_is_remote(phase))
        self.assertFalse(m3_cross_target_marker_is_remote(None))
        self.assertFalse(m3_cross_target_marker_is_remote("seed"))

    def test_world_authority_probe_waits_for_mode_specific_server_capture(self):
        self.assertEqual(
            "RS_FABRIC_PHASE4_SERVER_CAPTURE stage=starting",
            primary_world_authority_capture_marker("m3-player-action-persistence-prepare"),
        )
        self.assertEqual(
            "RS_FABRIC_PHASE4_SERVER_CAPTURE bridge_class=",
            primary_world_authority_capture_marker("noop"),
        )

    def test_world_authority_wait_preserves_registration_marker_seen_before_capture(self):
        for marker in (
            "RS_FABRIC_M3_TICK_OBSERVER_REGISTERED",
            "RS_FABRIC_PHASE4_EVENT_INTEREST_ZERO",
            "RS_FABRIC_PHASE4_TICK_LISTENER_REGISTERED",
        ):
            with self.subTest(marker=marker):
                seen_marker = f"[Server thread/INFO]: {marker}\n"
                self.assertEqual(
                    seen_marker.rstrip(),
                    read_until_or_previously_seen(
                        None,
                        None,
                        None,
                        ["RS_FABRIC_PHASE2_MIXIN_OK\n", seen_marker],
                        lambda line: marker in line,
                        0,
                        f"registration marker {marker}",
                    ),
                )

    def test_only_the_exact_injected_world_time_divergence_failure_is_tolerated(self):
        expected = (
            "PHASE4_SMOKE_FAILED M3 JNI callback failed: "
            "M3 world-time state validation rejected: WorldTimeStateDiverged\n"
        )
        self.assertTrue(expected_m3_world_time_divergence_failure(expected, True))
        self.assertFalse(expected_m3_world_time_divergence_failure(expected, False))
        self.assertFalse(
            expected_m3_world_time_divergence_failure(
                expected.replace("WorldTimeStateDiverged", "InvalidWorldOwnerMap"), True
            )
        )
        self.assertFalse(
            expected_m3_world_time_divergence_failure(
                expected.rstrip() + " with extra context", True
            )
        )

    def test_only_the_exact_m3_world_writer_failure_is_tolerated(self):
        expected = (
            "PHASE4_SMOKE_FAILED M3 Java server callback failed: "
            "M3 Java tick acknowledgement failed: sequence=349, tick_after=349, "
            "coordinator_failure=Some(InvalidWorldSnapshot); "
            "M3 server shutdown=saved-and-stopped, acknowledged_ticks=Some(348), "
            "stop_error=None, observation_error=None\n"
        )
        self.assertTrue(expected_m3_player_action_world_write_failure(expected, True))
        self.assertFalse(expected_m3_player_action_world_write_failure(expected, False))
        for invalid in (
            expected.replace("InvalidWorldSnapshot", "InvalidWorldOwnerMap"),
            expected.replace("sequence=349, tick_after=349", "sequence=349, tick_after=348"),
            expected.replace("acknowledged_ticks=Some(348)", "acknowledged_ticks=Some(347)"),
            expected.replace("saved-and-stopped", "stop-failed"),
            expected.rstrip() + " with extra context",
        ):
            with self.subTest(invalid=invalid):
                self.assertFalse(expected_m3_player_action_world_write_failure(invalid, True))

    def test_terminal_m3_world_writer_failure_returns_after_runtime_exit(self):
        expected = (
            "PHASE4_SMOKE_FAILED M3 Java server callback failed: "
            "M3 Java tick acknowledgement failed: sequence=349, tick_after=349, "
            "coordinator_failure=Some(InvalidWorldSnapshot); "
            "M3 server shutdown=saved-and-stopped, acknowledged_ticks=Some(348), "
            "stop_error=None, observation_error=None\n"
        )
        lines = queue.Queue()
        lines.put(expected)
        seen = []

        class ExitedRuntime:
            def wait(self, timeout):
                self.wait_timeout = timeout
                self.returncode = 1
                return self.returncode

        process = ExitedRuntime()
        self.assertEqual(
            expected.rstrip(),
            read_until(
                process,
                reader=None,
                lines=lines,
                seen=seen,
                predicate=lambda line: False,
                timeout=1,
                description="world writer failure",
                expected_failure=lambda line: expected_m3_player_action_world_write_failure(line, True),
                expected_failure_is_terminal=True,
            ),
        )
        self.assertEqual([expected], seen)
        self.assertEqual(30, process.wait_timeout)
        self.assertEqual(1, process.returncode)

    def test_only_the_exact_unknown_callback_readback_mismatch_shutdown_is_tolerated(self):
        expected = (
            "PHASE4_SMOKE_FAILED M3 Rust player sessions ended outside the accepted boundary: "
            "ready=true stop_requested=false active_session=true completed_sessions=0 required_sessions=1 "
            "clock_opportunities=379 clock_matched_grants=379 grants=379 acknowledgements=379 "
            "minimum_grant_interval_micros=Some(50069) required_interval_micros=50000 "
            "accepted_action_receipts=1 required_action_receipts=None tick_failure=None; "
            "M3 server shutdown=already-stopped, acknowledged_ticks=Some(379), "
            "stop_error=None, observation_error=None\n"
        )
        match = expected_m3_unknown_callback_readback_mismatch_shutdown(expected, True)
        self.assertIsNotNone(match)
        self.assertEqual("379", match.group("ticks"))
        self.assertIsNone(expected_m3_unknown_callback_readback_mismatch_shutdown(expected, False))
        for invalid in (
            expected.replace("grants=379", "grants=378"),
            expected.replace("minimum_grant_interval_micros=Some(50069)",
                             "minimum_grant_interval_micros=Some(49999)"),
            expected.replace("accepted_action_receipts=1", "accepted_action_receipts=2"),
            expected.replace("acknowledged_ticks=Some(379)", "acknowledged_ticks=Some(378)"),
            expected.rstrip() + " with extra context",
        ):
            with self.subTest(invalid=invalid):
                self.assertIsNone(
                    expected_m3_unknown_callback_readback_mismatch_shutdown(invalid, True)
                )

    def test_action_persistence_selects_seed_and_same_world_reload(self):
        modes = selected_smoke_modes(m3_player_action_persistence=True)

        self.assertEqual(
            (
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_PREPARE_MODE,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
            ),
            modes,
        )
        self.assertTrue(m3_java_world_authority_mode_sequence_supported(modes))
        self.assertFalse(
            m3_java_world_authority_mode_sequence_supported(
                (*modes, smoke_module.M3_PLAYER_ACTION_MODE)
            )
        )

    def test_rust_player_action_durable_commit_selects_isolated_rust_owned_sequence(self):
        modes = selected_smoke_modes(m3_rust_player_action_durable_commit=True)

        self.assertEqual(
            (
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_PREPARE_MODE,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
            ),
            modes,
        )
        self.assertTrue(m3_java_world_authority_mode_sequence_supported(modes))
        self.assertTrue(m3_rust_world_time_mode_sequence_supported(modes))

    def test_rust_player_action_live_tcp_write_failure_selects_only_its_durable_sequence(self):
        expected = (
            smoke_module.M3_PLAYER_ACTION_PERSISTENCE_PREPARE_MODE,
            smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
            smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
        )
        self.assertEqual(
            expected,
            selected_smoke_modes(m3_rust_player_action_live_tcp_write_failure=True),
        )
        with self.assertRaisesRegex(ValueError, "isolated durable player-action scenario"):
            selected_smoke_modes(
                m3_rust_player_action_live_tcp_write_failure=True,
                m3_rust_player_action_durable_crash_recovery=True,
            )
        with self.assertRaisesRegex(ValueError, "M3 tick-gate modes run as isolated scenarios"):
            selected_smoke_modes(
                m3_rust_player_action_live_tcp_write_failure=True,
                include_phase5=True,
            )

    def test_m3_tcp_write_observation_requires_exact_successful_ordered_frame(self):
        world_id = "11111111-1111-4111-8111-111111111111"
        other_world_id = "22222222-2222-4222-8222-222222222222"
        receipt = (
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT "
            f"world_id={world_id} sequence=1 revision=1 dimension=minecraft:overworld "
            "position=-73,70,138 after=minecraft:air after_state_id=0 durable=true"
        )
        gate = (
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED "
            "tick_sequence=1 operation_sequence=1 generation=1 position=-73,70,138 "
            "durable_receipt=true"
        )
        identity = (
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_IDENTITY "
            f"tick_sequence=1 world_id={world_id} operation_sequence=1 generation=1 "
            "position=-73,70,138 durable_receipt=true"
        )
        prefix = f"{receipt}\n{gate}\n{identity}\n"
        observed = (
            "RS_FABRIC_M3_TCP_WRITE_OBSERVED source=LD_PRELOAD fd=7 local_port=43210 "
            "position=-73,70,138 state_id=0 packet_id=10 frame_offset=3 frame_bytes=11 "
            "actual_bytes=20 frame_fully_written=true frame_hex=0a0affffedc00008a04600"
        )
        self.assertTrue(m3_tcp_write_observation_matches(prefix + observed, 43210, (-73, 70, 138)))
        self.assertFalse(m3_tcp_write_observation_matches(prefix + observed, 43211, (-73, 70, 138)))
        self.assertFalse(m3_tcp_write_observation_matches(prefix + observed, 43210, (-72, 70, 138)))
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix + observed.replace("frame_hex=0a0affffedc00008a04600", "frame_hex=0a0affffedc00008a04601"),
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix + observed.replace("frame_fully_written=true", "frame_fully_written=false"),
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix + observed.replace("actual_bytes=20", "actual_bytes=13"),
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(m3_tcp_write_observation_matches(prefix + observed + "\n" + observed, 43210, (-73, 70, 138)))
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix + "RS_FABRIC_M3_TCP_WRITE_FAULT_KERNEL_EPIPE\n" + observed,
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                observed + "\n" + prefix,
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix.replace("tick_sequence=1", "tick_sequence=2") + observed,
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix.replace(
                    f"tick_sequence=1 world_id={world_id}",
                    f"tick_sequence=1 world_id={other_world_id}",
                ) + observed,
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix.replace(
                    "position=-73,70,138 after=minecraft:air",
                    "position=-72,70,138 after=minecraft:air",
                ) + observed,
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix.replace(
                    "position=-73,70,138 durable_receipt=true",
                    "position=-72,70,138 durable_receipt=true",
                ) + observed,
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix + receipt + "\n" + observed,
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix + gate + "\n" + observed,
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix + identity + "\n" + observed,
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix.replace(
                    identity,
                    identity.replace("durable_receipt=true", "durable_receipt=false"),
                ) + observed,
                43210,
                (-73, 70, 138),
            )
        )
        self.assertFalse(
            m3_tcp_write_observation_matches(
                prefix.replace(
                    identity,
                    identity.replace(" durable_receipt=true", ""),
                ) + observed,
                43210,
                (-73, 70, 138),
            )
        )

    def test_headless_unknown_callback_readback_mismatch_requires_exact_ordered_failure_evidence(self):
        position = (-31, 80, 1)
        coordinates = ",".join(map(str, position))
        callback_id = smoke_module.M3_UNKNOWN_CALLBACK_ID
        failure_stage = smoke_module.M3_UNKNOWN_CALLBACK_HANDOFF_FAILURE
        lines = [
            f"RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_PROBE_MOD_LOADED enabled=true callback_id={callback_id} "
            f"handoff_failure={failure_stage} deferred_ticks=12",
            f"RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED callback_id={callback_id} "
            f"event=PlayerBlockBreakEvents.AFTER position={coordinates} before=minecraft:glass "
            "after=minecraft:air setter_deferred=true rust_write_permit=none",
            f"RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT callback_id={callback_id} "
            f"event=ServerTickEvents.END_SERVER_TICK setter=ServerWorld.setBlockState position={coordinates} "
            f"before=minecraft:air after=minecraft:gold_block delay_ticks=12 handoff_failure={failure_stage} "
            "rust_write_permit=none",
            "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_INJECTED "
            "stage=participant-readback-mismatch field=encoded-committed-receipt",
            "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_READBACK_MISMATCH_REJECTED "
            "field=encoded-committed-receipt",
            f"RS_FABRIC_M3_TRACKED_CELL_JAVA_HANDOFF_FAILED position={coordinates} "
            "cause=java.lang.IllegalStateException",
            f"RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_WRITE_RESULT callback_id={callback_id} "
            "setter_result=false applied=false after=minecraft:air state_id=0 failure_expected=true",
        ]

        self.assertEqual(
            {
                "callbackId": callback_id,
                "position": list(position),
                "failureStage": failure_stage,
                "setterResult": "rejected",
                "resultingBlock": "minecraft:air",
                "resultingStateId": 0,
            },
            smoke_module.m3_unknown_callback_readback_mismatch_evidence(lines, position),
        )

    def test_headless_unknown_callback_readback_mismatch_rejects_missing_or_reordered_proof(self):
        position = (-31, 80, 1)
        coordinates = ",".join(map(str, position))
        callback_id = smoke_module.M3_UNKNOWN_CALLBACK_ID
        failure_stage = smoke_module.M3_UNKNOWN_CALLBACK_HANDOFF_FAILURE
        lines = [
            f"RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_PROBE_MOD_LOADED enabled=true callback_id={callback_id} "
            f"handoff_failure={failure_stage} deferred_ticks=12",
            f"RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED callback_id={callback_id} "
            f"event=PlayerBlockBreakEvents.AFTER position={coordinates} before=minecraft:glass "
            "after=minecraft:air setter_deferred=true rust_write_permit=none",
            f"RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT callback_id={callback_id} "
            f"event=ServerTickEvents.END_SERVER_TICK setter=ServerWorld.setBlockState position={coordinates} "
            f"before=minecraft:air after=minecraft:gold_block delay_ticks=12 handoff_failure={failure_stage} "
            "rust_write_permit=none",
            "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_INJECTED "
            "stage=participant-readback-mismatch field=encoded-committed-receipt",
            "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_READBACK_MISMATCH_REJECTED "
            "field=encoded-committed-receipt",
            f"RS_FABRIC_M3_TRACKED_CELL_JAVA_HANDOFF_FAILED position={coordinates} "
            "cause=java.lang.IllegalStateException",
            f"RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_WRITE_RESULT callback_id={callback_id} "
            "setter_result=false applied=false after=minecraft:air state_id=0 failure_expected=true",
        ]
        without_comparison_rejection = [
            line for line in lines if "READBACK_MISMATCH_REJECTED" not in line
        ]
        with self.assertRaisesRegex(AssertionError, "readback-mismatch evidence"):
            smoke_module.m3_unknown_callback_readback_mismatch_evidence(
                without_comparison_rejection, position
            )

        reordered = list(lines)
        rejected = reordered.pop(4)
        reordered.insert(2, rejected)
        with self.assertRaisesRegex(AssertionError, "out of order"):
            smoke_module.m3_unknown_callback_readback_mismatch_evidence(reordered, position)

        with self.assertRaisesRegex(AssertionError, "success fallback"):
            smoke_module.m3_unknown_callback_readback_mismatch_evidence(
                lines + [
                    "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK revision=2 reason=tracked-cell-java-write "
                    "participant_readback=true rust_map_invalidated=true before_write=true"
                ],
                position,
            )

    def test_rust_player_action_cross_target_durable_commit_selects_the_same_isolated_world_sequence(self):
        modes = selected_smoke_modes(m3_rust_player_action_durable_cross_target_commit=True)

        self.assertEqual(
            (
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_PREPARE_MODE,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
            ),
            modes,
        )
        with self.assertRaisesRegex(ValueError, "cross-target durable player-action commit is isolated"):
            selected_smoke_modes(
                m3_rust_player_action_durable_cross_target_commit=True,
                m3_rust_player_action_durable_crash_recovery=True,
            )

    def test_fixed_player_action_prepare_target_uses_an_exact_client_expectation(self):
        self.assertEqual("auto", m3_player_action_prepare_target_expectation(None))
        self.assertEqual("511,80,511", m3_player_action_prepare_target_expectation((511, 80, 511)))

    def test_ungated_startup_authority_uses_the_dedicated_runtime_profile(self):
        modes = selected_smoke_modes(m3_rust_player_action_durable_cross_target_commit=True)
        self.assertEqual(
            (
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_PREPARE_MODE,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
            ),
            modes,
        )
        self.assertEqual(
            smoke_module.M3_STARTUP_AUTHORITY_MODE,
            phase4_runtime_mode(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                disabled_authority_startup=True,
            ),
        )
        self.assertEqual(
            smoke_module.M3_STARTUP_AUTHORITY_REJECTION_MODE,
            phase4_runtime_mode(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                m3_startup_preflight_rejection=True,
            ),
        )
        with self.assertRaisesRegex(ValueError, "startup preflight rejection requires the isolated reload"):
            phase4_runtime_mode(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                m3_startup_preflight_rejection=True,
            )
        self.assertEqual(
            smoke_module.M3_STARTUP_AUTHORITY_REJECTION_MODE,
            phase4_runtime_mode(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                disabled_authority_startup=True,
                m3_live_startup_checkpoint_mismatch=True,
            ),
        )
        self.assertTrue(
            m3_startup_authority_rejection_for_scenario(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                corrupt_authority_checkpoint=True,
            )
        )
        self.assertFalse(
            m3_startup_authority_rejection_for_scenario(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                corrupt_authority_checkpoint=True,
            )
        )
        self.assertFalse(
            m3_startup_authority_rejection_for_scenario(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
            )
        )
        self.assertFalse(
            m3_java_world_authority_enabled_for_scenario(
                True,
                startup_authority_rejection=True,
            )
        )
        self.assertFalse(
            m3_rust_world_time_enabled_for_scenario(
                True,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                startup_authority_rejection=True,
            )
        )
        with self.assertRaisesRegex(ValueError, "isolated disabled-authority reload"):
            phase4_runtime_mode(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                disabled_authority_startup=True,
                m3_live_startup_checkpoint_mismatch=True,
            )
        self.assertTrue(
            m3_ungated_authority_startup_for_scenario(
                True,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
            )
        )
        self.assertFalse(
            m3_ungated_authority_startup_for_scenario(
                True,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
            )
        )
        self.assertEqual(
            (),
            m3_player_action_reload_client_compression_arguments(True),
        )
        self.assertEqual(
            ("--allow-uncompressed",),
            m3_player_action_reload_client_compression_arguments(False),
        )
        self.assertFalse(
            m3_rust_world_time_enabled_for_scenario(
                True,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                disabled_authority_startup=True,
            )
        )
        self.assertFalse(
            m3_java_world_authority_enabled_for_scenario(
                True,
                disabled_authority_startup=True,
            )
        )
        self.assertTrue(
            m3_java_world_authority_enabled_for_scenario(
                True,
                disabled_authority_startup=False,
            )
        )
        self.assertTrue(
            m3_rust_world_time_enabled_for_scenario(
                True,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                disabled_authority_startup=True,
            )
        )

    def test_durable_player_action_crash_recovery_selects_both_exact_world_sequences(self):
        modes = selected_smoke_modes(m3_rust_player_action_durable_crash_recovery=True)

        self.assertEqual(
            (
                smoke_module.M3_PLAYER_ACTION_DURABLE_QUEUED_PREPARE_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_QUEUED_CRASH_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_QUEUED_RELOAD_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_WORLD_WRITE_FAILURE_PREPARE_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_WORLD_WRITE_FAILURE_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_WORLD_WRITE_FAILURE_RELOAD_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_PREPARE_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_WRITE_CRASH_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_WRITE_RELOAD_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_INTERMEDIATE_PREPARE_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_INTERMEDIATE_AIR_CRASH_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_ROLLBACK_MEMORY_CRASH_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_ROLLBACK_REGION_CRASH_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_ROLLBACK_RELOAD_MODE,
            ),
            modes,
        )
        self.assertTrue(m3_java_world_authority_mode_sequence_supported(modes))
        self.assertTrue(m3_rust_world_time_mode_sequence_supported(modes))

    def test_initial_durable_player_action_crash_recovery_includes_java_fallback_restart(self):
        modes = selected_smoke_modes(m3_rust_player_action_durable_initial_crash_recovery=True)

        expected = (
            smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_PREPARE_MODE,
            smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_WRITE_CRASH_MODE,
            smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_WRITE_RELOAD_MODE,
            smoke_module.M3_PLAYER_ACTION_DURABLE_INITIAL_JAVA_FALLBACK_MODE,
            smoke_module.M3_PLAYER_ACTION_DURABLE_INITIAL_JAVA_FALLBACK_RELOAD_MODE,
            smoke_module.M3_PLAYER_ACTION_DURABLE_INITIAL_JAVA_FALLBACK_FINAL_RELOAD_MODE,
        )
        self.assertEqual(expected, modes)
        self.assertTrue(m3_java_world_authority_mode_sequence_supported(modes))
        self.assertTrue(m3_rust_world_time_mode_sequence_supported(modes))
        for mode in expected:
            self.assertEqual(
                (True, False),
                m3_durable_player_action_runtime_flags(
                    mode,
                    smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                    durable_commit=False,
                    durable_crash_recovery=True,
                    durable_fabric_mod_commit=False,
                ),
            )
        self.assertEqual(
            "reload-next-rust",
            smoke_module.m3_player_action_persistence_probe_phase("region-write-reload", False),
        )
        self.assertTrue(
            m3_initial_crash_recovery_view_reset_enabled(
                True,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                "region-write-reload",
            )
        )
        for distinct_sessions, mode, crash_phase in (
            (False, smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE, "region-write-reload"),
            (True, smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE, "region-write-reload"),
            (True, smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE, "region-write-crash"),
        ):
            self.assertFalse(m3_initial_crash_recovery_view_reset_enabled(distinct_sessions, mode, crash_phase))
        self.assertEqual(
            "reload-java-fallback-write",
            smoke_module.m3_player_action_persistence_probe_phase("java-fallback-write", False),
        )
        self.assertEqual(
            "reload-java-fallback",
            smoke_module.m3_player_action_persistence_probe_phase("java-fallback-reload", False),
        )
        self.assertEqual(
            "minecraft:air",
            smoke_module.m3_player_action_persistence_expected_block(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                durable_commit=True,
                durable_crash_phase="java-fallback-write",
            ),
        )
        self.assertEqual(
            "minecraft:stone",
            smoke_module.m3_player_action_persistence_expected_block(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                durable_commit=True,
                durable_crash_phase="java-fallback-reload",
            ),
        )

    def test_java_owner_commit_only_restart_disables_rust_mutation_only_after_handoff(self):
        self.assertTrue(
            m3_player_action_durable_rust_mutation_enabled(
                True, False, "java-fallback-reload"
            )
        )
        self.assertTrue(
            m3_player_action_durable_rust_mutation_enabled(
                True, True, "java-fallback-write"
            )
        )
        self.assertFalse(
            m3_player_action_durable_rust_mutation_enabled(
                True, True, "java-fallback-reload"
            )
        )
        self.assertFalse(
            m3_player_action_durable_rust_mutation_enabled(
                True, True, "java-fallback-final-reload"
            )
        )
        self.assertFalse(
            m3_player_action_durable_rust_mutation_enabled(
                False, True, "java-fallback-reload"
            )
        )
        self.assertEqual(
            (
                smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_PREPARE_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_WRITE_CRASH_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_WRITE_RELOAD_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_INITIAL_JAVA_FALLBACK_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_INITIAL_JAVA_FALLBACK_RELOAD_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_INITIAL_JAVA_FALLBACK_FINAL_RELOAD_MODE,
            ),
            selected_smoke_modes(
                m3_rust_player_action_durable_initial_crash_recovery=True,
                m3_rust_player_action_commit_only_java_owner_restart=True,
            ),
        )
        with self.assertRaisesRegex(ValueError, "requires initial durable player-action crash recovery"):
            selected_smoke_modes(m3_rust_player_action_commit_only_java_owner_restart=True)

    def test_initial_crash_recovery_target_allows_nearby_terrain_height(self):
        marker = (
            "RS_FABRIC_M3_INITIAL_CRASH_RECOVERY_TARGET_READY receipt_revision=1 "
            "receipt_position=BlockPos{x=-3, y=77, z=2} "
            "next_position=BlockPos{x=-17, y=68, z=2} "
            "block=minecraft:glass state_id=519 checkpoint_restored=true checkpoint_cells=1 "
            "different_chunk=true target_untracked=true loaded=true write=true exact_player=true "
            "player_uuid=00000000-0000-0000-0000-000000000001"
        )

        self.assertEqual(
            ((-3, 77, 2), (-17, 68, 2), 519, "00000000-0000-0000-0000-000000000001"),
            smoke_module.m3_player_action_initial_crash_recovery_target([marker]),
        )
        with self.assertRaisesRegex(AssertionError, "did not prepare exactly one"):
            smoke_module.m3_player_action_initial_crash_recovery_target([marker, marker])

    def test_initial_crash_java_fallback_requires_the_exact_second_revision_handoff(self):
        transfer = (
            "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK revision=2 reason=tracked-cell-java-write "
            "participant_readback=true rust_map_invalidated=true before_write=true"
        )
        marker = (
            "RS_FABRIC_M3_INITIAL_CRASH_JAVA_FALLBACK_APPLIED revision=2 "
            "position=-3,77,2 previous=minecraft:air result=minecraft:stone state_id=1 "
            "different_chunk=true participant_checkpoint_empty=true rust_map_invalidated=true "
            "rust_authority_quarantined=false "
            "region_force=true region_readback=true before_write=true"
        )
        self.assertEqual(
            (2, (-3, 77, 2), 1),
            m3_initial_crash_java_fallback_evidence([transfer, marker]),
        )
        with self.assertRaisesRegex(AssertionError, "exact tracked-cell handoff"):
            m3_initial_crash_java_fallback_evidence(
                [transfer, marker.replace("previous=minecraft:air", "previous=minecraft:stone")]
            )

    def test_initial_crash_nplus1_region_write_keeps_old_checkpoint_and_pending_rust_receipt(self):
        world_id = "00000000-0000-0000-0000-000000000001"
        epoch = "00000000-0000-0000-0000-000000000002"

        def receipt(sequence, revision, position):
            fields = [
                "RSFCP", "1", world_id, epoch, "1", str(sequence), str(revision),
                "minecraft:overworld", str(position[0]), str(position[1]), str(position[2]),
                "minecraft:glass", "519", "minecraft:air", "0", "",
            ]
            fields[-1] = hashlib.sha256("|".join(fields[:-1]).encode("ascii")).hexdigest()
            return "|".join(fields)

        old_position = (-3, 77, 2)
        next_position = (-17, 77, 2)
        committed = receipt(1, 1, old_position)
        pending = receipt(2, 2, next_position)
        checkpoint_fields = [
            "RSFWA", "1", world_id, "1", "1", "1",
            f"minecraft:overworld,{old_position[0]},{old_position[1]},{old_position[2]},minecraft:air,0,1",
        ]
        checkpoint = "|".join(checkpoint_fields + [
            hashlib.sha256("|".join(checkpoint_fields).encode("ascii")).hexdigest()
        ])
        participant = {
            "schema": 6,
            "committed_receipt": committed,
            "pending_receipt": pending,
            "rollback_receipt": pending,
            "world_authority_checkpoint": checkpoint,
            "committed_authority_owner": "rust",
            "pending_authority_owner": "rust",
        }
        result = smoke_module.m3_player_action_initial_crash_recovery_pending_nplus1_state(
            [
                "RS_FABRIC_M3_REGION_WRITE_CRASH_HALT exit=76 region_write_complete=true "
                "region_file_force=true region_directory_force=true participant_commit_recorded=false "
                "chunk_x=-2 chunk_z=4"
            ],
            participant,
            world_id=world_id,
            receipt_position=old_position,
            next_position=next_position,
            baseline_state_id=519,
        )
        self.assertEqual((2, 2, pending.split("|")[-1]), result)
        with self.assertRaisesRegex(AssertionError, "pending rollback baseline"):
            smoke_module.m3_player_action_initial_crash_recovery_pending_nplus1_state(
                [
                    "RS_FABRIC_M3_REGION_WRITE_CRASH_HALT exit=76 region_write_complete=true "
                    "region_file_force=true region_directory_force=true participant_commit_recorded=false "
                    "chunk_x=-2 chunk_z=4"
                ],
                {**participant, "rollback_receipt": committed},
                world_id=world_id,
                receipt_position=old_position,
                next_position=next_position,
                baseline_state_id=519,
            )

    def test_initial_crash_java_fallback_allows_quarantined_latest_receipt_cell(self):
        world_id = "00000000-0000-0000-0000-000000000001"
        position = (-17, 77, 2)
        fields = [
            "RSFCP", "1", world_id, "00000000-0000-0000-0000-000000000002",
            "1", "2", "2", "minecraft:overworld", str(position[0]), str(position[1]), str(position[2]),
            "minecraft:glass", "519", "minecraft:air", "0", "",
        ]
        fields[-1] = hashlib.sha256("|".join(fields[:-1]).encode("ascii")).hexdigest()
        participant = {
            "schema": 6,
            "committed_receipt": "|".join(fields),
            "pending_receipt": "",
            "rollback_receipt": "",
            "world_authority_checkpoint": "",
            "committed_authority_owner": "java",
            "pending_authority_owner": "unknown",
        }
        quarantine = (
            "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_QUARANTINED revision=2 "
            "reason=checkpoint-revision-mismatch future_owner=java"
        )
        participant_published = (
            "RS_FABRIC_M3_JAVA_OWNER_PARTICIPANT_PUBLISHED revision=2 participant_atomic_publish=true "
            "participant_file_force=true participant_directory_force=true participant_readback=true"
        )
        java_owner_restored = (
            "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=2 "
            "revision_baseline_restored=true rust_cells_restored=false "
            "rust_map_invalidated=true live_receipt_match_required=false"
        )
        applied = (
            "RS_FABRIC_M3_INITIAL_CRASH_JAVA_FALLBACK_APPLIED revision=2 "
            f"position={position[0]},{position[1]},{position[2]} previous=minecraft:air "
            "result=minecraft:stone state_id=1 different_chunk=false participant_checkpoint_empty=true "
            "rust_map_invalidated=true rust_authority_quarantined=true "
            "region_force=true region_readback=true before_write=true"
        )
        reloaded = (
            "RS_FABRIC_M3_INITIAL_CRASH_JAVA_FALLBACK_RELOADED "
            f"position=BlockPos{{x={position[0]}, y={position[1]}, z={position[2]}}} "
            "block=minecraft:stone state_id=1 checkpoint_empty=true "
            "rust_authority_available=false loaded=true exact_player=true"
        )
        java_owner_reloaded = java_owner_restored
        startup_lines = [participant_published, quarantine, java_owner_restored, applied]
        self.assertEqual(
            (2, position, 1),
            m3_initial_crash_java_fallback_evidence(startup_lines, position),
        )
        self.assertEqual(
            (2, 2, fields[-1], 1),
            m3_player_action_initial_java_fallback_durable_state(
                startup_lines,
                participant,
                world_id=world_id,
                receipt_position=position,
                next_position=position,
                baseline_state_id=519,
            ),
        )
        self.assertEqual(
            (2, 2, fields[-1], 1),
            m3_player_action_initial_java_fallback_durable_state(
                [java_owner_reloaded, reloaded],
                participant,
                world_id=world_id,
                receipt_position=position,
                next_position=position,
                baseline_state_id=519,
                reloaded=True,
            ),
        )

    def test_initial_crash_java_fallback_restart_keeps_revision_two_and_clears_authority(self):
        world_id = "00000000-0000-0000-0000-000000000001"
        receipt_fields = [
            "RSFCP", "1", world_id, "00000000-0000-0000-0000-000000000002",
            "1", "2", "2", "minecraft:overworld", "-17", "77", "2",
            "minecraft:glass", "519", "minecraft:air", "0", "",
        ]
        receipt_fields[-1] = hashlib.sha256("|".join(receipt_fields[:-1]).encode("ascii")).hexdigest()
        participant = {
            "schema": 6,
            "committed_receipt": "|".join(receipt_fields),
            "pending_receipt": "",
            "rollback_receipt": "",
            "world_authority_checkpoint": "",
            "committed_authority_owner": "java",
            "pending_authority_owner": "unknown",
        }
        applied = (
            "RS_FABRIC_M3_INITIAL_CRASH_JAVA_FALLBACK_APPLIED revision=2 "
            "position=-3,77,2 previous=minecraft:air result=minecraft:stone state_id=1 "
            "different_chunk=true participant_checkpoint_empty=true rust_map_invalidated=true "
            "rust_authority_quarantined=false "
            "region_force=true region_readback=true before_write=true"
        )
        transfer = (
            "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK revision=2 reason=tracked-cell-java-write "
            "participant_readback=true rust_map_invalidated=true before_write=true"
        )
        reloaded = (
            "RS_FABRIC_M3_INITIAL_CRASH_JAVA_FALLBACK_RELOADED "
            "position=BlockPos{x=-3, y=77, z=2} "
            "block=minecraft:stone state_id=1 checkpoint_empty=true "
            "rust_authority_available=false loaded=true exact_player=true"
        )
        java_owner_reloaded = (
            "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=2 "
            "revision_baseline_restored=true rust_cells_restored=false "
            "rust_map_invalidated=true live_receipt_match_required=false"
        )

        self.assertEqual(
            (2, 2, receipt_fields[-1], 1),
            m3_player_action_initial_java_fallback_durable_state(
                [transfer, applied], participant, world_id=world_id,
                receipt_position=(-3, 77, 2), next_position=(-17, 77, 2),
                baseline_state_id=519,
            ),
        )
        self.assertEqual(
            (2, 2, receipt_fields[-1], 1),
            m3_player_action_initial_java_fallback_durable_state(
                [java_owner_reloaded, reloaded], participant, world_id=world_id,
                receipt_position=(-3, 77, 2), next_position=(-17, 77, 2),
                baseline_state_id=519, reloaded=True,
            ),
        )
        with self.assertRaisesRegex(AssertionError, "checkpoint"):
            m3_player_action_initial_java_fallback_durable_state(
                [java_owner_reloaded, reloaded],
                {**participant, "world_authority_checkpoint": "stale"},
                world_id=world_id, receipt_position=(-3, 77, 2),
                next_position=(-17, 77, 2), baseline_state_id=519, reloaded=True,
            )

    def test_player_action_reload_parser_accepts_exact_java_fallback_stone(self):
        player_uuid = "00000000-0000-0000-0000-000000000001"
        marker = (
            "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
            "position=BlockPos{x=-3, y=77, z=2} block=minecraft:stone state_id=1 "
            f"loaded=true write=false view_match=true exact_player=true player_uuid={player_uuid}"
        )
        self.assertEqual(
            ((-3, 77, 2), 1, player_uuid),
            m3_player_action_persistence_java_evidence(
                [marker], "reload", expected_result_block="minecraft:stone"
            ),
        )

    def test_rust_player_bound_identity_is_parsed_from_captured_markers(self):
        marker = (
            "[Server thread/INFO] [STDOUT]: RS_FABRIC_M3_RUST_PLAYER_BOUND generation=1 "
            "uuid=00000000-0000-0000-0000-000000000001 username=Phase1Smoke players=1 "
            "remote=/127.0.0.1:0 handler=net.minecraft.server.network.ServerPlayNetworkHandler"
        )

        self.assertEqual(
            (
                "1",
                "00000000-0000-0000-0000-000000000001",
                "Phase1Smoke",
                "1",
                "/127.0.0.1:0",
                "net.minecraft.server.network.ServerPlayNetworkHandler",
            ),
            smoke_module.m3_rust_player_bound_identity([marker]),
        )
        with self.assertRaisesRegex(AssertionError, "did not bind exactly one"):
            smoke_module.m3_rust_player_bound_identity([marker, marker])

    def test_initial_crash_recovery_uses_distinct_identities_across_the_hard_restart(self):
        alpha_uuid = "00000000-0000-0000-0000-000000000001"
        beta_uuid = "00000000-0000-0000-0000-000000000002"
        self.assertEqual(
            "SessionAlpha",
            smoke_module.m3_player_action_crash_recovery_username(True, "region-write-crash"),
        )
        self.assertEqual(
            "SessionBeta",
            smoke_module.m3_player_action_crash_recovery_username(True, "region-write-reload"),
        )
        self.assertEqual(
            "SessionBeta",
            smoke_module.m3_player_action_crash_recovery_username(True, "java-fallback-write"),
        )
        self.assertIsNone(
            smoke_module.m3_player_action_crash_recovery_username(False, "region-write-crash")
        )

        def session_action_lines(player_uuid, username):
            return [
                "RS_FABRIC_M3_RUST_PLAYER_BOUND generation=1 "
                f"uuid={player_uuid} username={username} players=1 remote=/127.0.0.1:0 "
                "handler=net.minecraft.server.network.ServerPlayNetworkHandler",
                "RS_FABRIC_M3_PLAYER_ACTION_WORLD_COMMIT_BEGUN tick_sequence=7 revision=2 "
                "operation_sequence=41 idempotency_key=00000000-0000-0000-0000-000000000003 "
                f"generation=1 player_uuid={player_uuid} position=-3,77,2 "
                "start_packet_sequence=10 completion_packet_sequence=11",
            ]

        alpha_bound_uuid = smoke_module.m3_player_action_bound_commit_identity(
            session_action_lines(alpha_uuid, "SessionAlpha"),
            "SessionAlpha",
        )
        beta_bound_uuid = smoke_module.m3_player_action_bound_commit_identity(
            session_action_lines(beta_uuid, "SessionBeta"),
            "SessionBeta",
        )
        self.assertNotEqual(alpha_bound_uuid, beta_bound_uuid)
        with self.assertRaisesRegex(AssertionError, "unexpected Rust-authenticated player"):
            smoke_module.m3_player_action_bound_commit_identity(
                session_action_lines(alpha_uuid, "SessionAlpha"),
                "SessionBeta",
            )
        with self.assertRaisesRegex(AssertionError, "not bound to its exact authenticated player"):
            mismatched_reservation = session_action_lines(alpha_uuid, "SessionAlpha")
            mismatched_reservation[1] = mismatched_reservation[1].replace(
                f"player_uuid={alpha_uuid}",
                f"player_uuid={beta_uuid}",
            )
            smoke_module.m3_player_action_bound_commit_identity(
                mismatched_reservation,
                "SessionAlpha",
            )

    def test_cumulative_minecraft_markers_are_scoped_to_one_exact_recovery_boundary(self):
        before = "RS_FABRIC_M3_PLAYER_ACTION_WORLD_COMMIT_BEGUN revision=1"
        boundary = "RS_FABRIC_M3_INITIAL_CRASH_RECOVERY_TARGET_READY receipt_revision=1"
        after = "RS_FABRIC_M3_PLAYER_ACTION_WORLD_COMMIT_BEGUN revision=2"

        self.assertEqual(
            [boundary, after],
            smoke_module.m3_lines_after_marker([before, boundary, after], boundary),
        )
        with self.assertRaisesRegex(AssertionError, "expected one exact scenario boundary"):
            smoke_module.m3_lines_after_marker([before, after], boundary)
        self.assertEqual(
            [before],
            smoke_module.m3_lines_before_marker([before, boundary, after], boundary),
        )

    def test_initial_crash_recovery_runs_cross_chunk_java_fallback_and_restart(self):
        modes = selected_smoke_modes(m3_rust_player_action_durable_initial_crash_recovery=True)
        self.assertEqual(
            (
                smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_PREPARE_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_WRITE_CRASH_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_REGION_WRITE_RELOAD_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_INITIAL_JAVA_FALLBACK_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_INITIAL_JAVA_FALLBACK_RELOAD_MODE,
                smoke_module.M3_PLAYER_ACTION_DURABLE_INITIAL_JAVA_FALLBACK_FINAL_RELOAD_MODE,
            ),
            modes,
        )
        self.assertTrue(m3_java_world_authority_mode_sequence_supported(modes))
        self.assertTrue(m3_rust_world_time_mode_sequence_supported(modes))

    def test_durable_crash_client_reuses_preconsumed_transport_readiness(self):
        ready = "RS_FABRIC_M3_RUST_TRANSPORT_READY rust_grants=40 java_acks=40"
        read_ready = mock.Mock(side_effect=AssertionError("the READY line was already consumed"))

        self.assertEqual(ready, m3_player_action_durable_transport_ready(ready, read_ready))
        read_ready.assert_not_called()

        later_ready = "RS_FABRIC_M3_RUST_TRANSPORT_READY rust_grants=41 java_acks=41"
        read_ready.reset_mock(side_effect=True)
        read_ready.return_value = later_ready
        self.assertEqual(later_ready, m3_player_action_durable_transport_ready(None, read_ready))
        read_ready.assert_called_once_with()

        with self.assertRaisesRegex(ValueError, "not the M3 Rust transport READY marker"):
            m3_player_action_durable_transport_ready("RS_FABRIC_M3_RUST_TRANSPORT_LISTENING", read_ready)

    def test_forced_player_action_halts_do_not_require_normal_stop_cleanup(self):
        for phase in (
            "queued-crash",
            "region-write-crash",
            "intermediate-air-crash",
            "startup-rollback-memory-crash",
            "startup-rollback-region-crash",
        ):
            with self.subTest(phase=phase):
                self.assertFalse(
                    m3_minecraft_stop_cleanup_required(
                        smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                        player_action_crash_phase=phase,
                    )
                )
        self.assertTrue(m3_minecraft_stop_cleanup_required("m3-tick-gate"))
        self.assertFalse(m3_minecraft_stop_cleanup_required("m3-tick-gate", chunk_region_write_crash=True))
        self.assertFalse(m3_minecraft_stop_cleanup_required("tick"))

    def test_fabric_intermediate_air_crash_requires_forced_region_write_before_halt(self):
        world_id = "00000000-0000-0000-0000-000000000001"
        action_id = "00000000-0000-0000-0000-000000000003"
        tick_id = "00000000-0000-0000-0000-000000000005"
        digest = "a" * 64
        lines = [
            "RS_FABRIC_M3_PLAYER_ACTION_WORLD_COMMIT_BEGUN tick_sequence=2 revision=1 operation_sequence=7 "
            f"idempotency_key={action_id} generation=1 player_uuid=00000000-0000-0000-0000-000000000004 "
            "position=3,64,32 start_packet_sequence=10 completion_packet_sequence=11",
            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_INTENT_PERSISTED sequence=2 revision=1 "
            f"operation_sequence=7 action_idempotency_key={action_id} tick_idempotency_key={tick_id} "
            "dimension=minecraft:overworld position=3,64,32 before=minecraft:glass before_state_id=519 "
            "after=minecraft:gold_block after_state_id=2091 revision_authority=rust "
            "participant_readback=true file_force=true "
            f"directory_force=true chunk_save_held_until_ack=true before_vanilla_write=true digest={digest}",
            "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=1 operation_sequence=7 "
            f"idempotency_key={action_id} dimension=minecraft:overworld "
            "position=BlockPos{x=3, y=64, z=32} phase=vanilla_break before=minecraft:glass "
            "before_state_id=519 after=minecraft:air after_state_id=0 single_use=true "
            "physical_writer=vanilla-server-world wal_forced_before_write=true",
            "RS_FABRIC_M3_FABRIC_INTERMEDIATE_AIR_CRASH_PROBE_READY revision=1 "
            "pending_after=minecraft:gold_block live=minecraft:air wal_retained=true",
            "RS_FABRIC_M3_FABRIC_INTERMEDIATE_AIR_INTENT "
            f"world_id={world_id} sequence=2 revision=1 position=3,64,32 "
            f"before=minecraft:glass before_state_id=519 pending_after=minecraft:gold_block "
            f"pending_after_state_id=2091 digest={digest}",
            "RS_FABRIC_M3_REGION_WRITE_FORCED revision=1 chunk_x=0 chunk_z=2 "
            f"file_force=true directory_force=true digest={digest}",
            "RS_FABRIC_M3_FABRIC_INTERMEDIATE_AIR_CRASH_HALT exit=80 region_write_complete=true "
            "region_file_force=true wal_gold_retained=true",
        ]

        evidence = m3_player_action_intermediate_air_crash_evidence(lines, 80)

        self.assertEqual((world_id, 2, 1, (3, 64, 32), 2091, digest), evidence)
        with self.assertRaisesRegex(AssertionError, "before the Fabric Gold callback write"):
            m3_player_action_intermediate_air_crash_evidence(
                [*lines[:5], lines[6], lines[5], *lines[7:]],
                80,
            )
        with self.assertRaisesRegex(AssertionError, "one exact Gold intent or exit 80"):
            m3_player_action_intermediate_air_crash_evidence(lines, 76)
        mismatched_intent = list(lines)
        mismatched_intent[1] = mismatched_intent[1].replace("after_state_id=2091", "after_state_id=2092")
        with self.assertRaisesRegex(AssertionError, "changed its exact forced player-action identity"):
            m3_player_action_intermediate_air_crash_evidence(mismatched_intent, 80)
        mismatched_reservation = list(lines)
        mismatched_reservation[0] = mismatched_reservation[0].replace("revision=1", "revision=2")
        with self.assertRaisesRegex(AssertionError, "changed its exact forced player-action identity"):
            m3_player_action_intermediate_air_crash_evidence(mismatched_reservation, 80)

    def test_intermediate_air_crash_accepts_only_exact_client_boundary_outcomes(self):
        target = (8, 67, -9)
        completed_after_air_force = (
            "M3_PLAYER_BLOCK_BREAK_OK position=(8, 67, -9) glass_update=True initial_state_id=519 "
            "unpaired_abort_sent=True start_ack=True stop_ack=True air_update=True final_state_id=0 packets=109"
        )
        self.assertTrue(
            m3_player_action_crash_client_evidence_matches(
                completed_after_air_force,
                0,
                "intermediate-air-crash",
                target,
            )
        )
        halted_before_air_update = (
            "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT position=(8, 67, -9) glass_update=True initial_state_id=519 "
            "unpaired_abort_sent=True start_sent=True stop_sent=True start_ack=True stop_ack=False packets=109"
        )
        self.assertTrue(
            m3_player_action_crash_client_evidence_matches(
                halted_before_air_update,
                0,
                "intermediate-air-crash",
                target,
            )
        )
        for invalid in (
            completed_after_air_force.replace("position=(8, 67, -9)", "position=(7, 67, -9)"),
            completed_after_air_force.replace("glass_update=True", "glass_update=False"),
            completed_after_air_force.replace("air_update=True", "air_update=False"),
            completed_after_air_force.replace("final_state_id=0", "final_state_id=519"),
            completed_after_air_force.replace("stop_ack=True", "stop_ack=False"),
            halted_before_air_update.replace("start_sent=True", "start_sent=False"),
            halted_before_air_update.replace("stop_ack=False", "stop_ack=True"),
        ):
            with self.subTest(invalid=invalid):
                self.assertFalse(
                    m3_player_action_crash_client_evidence_matches(
                        invalid,
                        0,
                        "intermediate-air-crash",
                        target,
                    )
                )

    def test_player_action_crash_client_waits_for_the_state_at_its_halt_boundary(self):
        air = ["RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT block=minecraft:air state_id=0"]
        gold = ["RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT block=minecraft:gold_block state_id=2091"]

        self.assertEqual(0, m3_player_action_crash_client_final_state_id(air, "queued-crash"))
        self.assertEqual(0, m3_player_action_crash_client_final_state_id(air, "region-write-crash"))
        self.assertEqual(0, m3_player_action_crash_client_final_state_id(air, "region-write-reload"))
        self.assertEqual(0, m3_player_action_crash_client_final_state_id(gold, "intermediate-air-crash"))
        with self.assertRaisesRegex(AssertionError, "malformed"):
            m3_player_action_crash_client_final_state_id(gold, "queued-crash")
        with self.assertRaisesRegex(AssertionError, "malformed"):
            m3_player_action_crash_client_final_state_id(air, "intermediate-air-crash")
        with self.assertRaisesRegex(ValueError, "unsupported"):
            m3_player_action_crash_client_final_state_id(air, "startup-rollback-memory-crash")

    def test_startup_rollback_crash_does_not_wait_for_a_transport_that_never_starts(self):
        self.assertTrue(m3_player_action_crash_precedes_transport_ready("startup-rollback-memory-crash"))
        self.assertTrue(m3_player_action_crash_precedes_transport_ready("startup-rollback-region-crash"))
        self.assertFalse(m3_player_action_crash_precedes_transport_ready("intermediate-air-crash"))
        self.assertFalse(m3_player_action_crash_precedes_transport_ready("queued-crash"))

    def test_region_crash_requires_abrupt_disconnect_before_final_air_update(self):
        target = (7, 176, -9)
        abrupt = (
            "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT position=(7, 176, -9) glass_update=True initial_state_id=519 "
            "unpaired_abort_sent=True start_sent=True stop_sent=True start_ack=True stop_ack=True packets=135"
        )
        self.assertTrue(
            m3_player_action_crash_client_evidence_matches(abrupt, 0, "region-write-crash", target)
        )
        self.assertFalse(
            m3_player_action_crash_client_evidence_matches(abrupt, 0, "intermediate-air-crash", target)
        )

    def test_region_write_crash_can_disconnect_before_the_stop_ack_after_stop_was_sent(self):
        target = (-7, 72, 272)
        halted_before_stop_ack = (
            "M3_PLAYER_BLOCK_BREAK_CRASH_DISCONNECT position=(-7, 72, 272) glass_update=True "
            "initial_state_id=519 unpaired_abort_sent=True start_sent=True stop_sent=True "
            "start_ack=True stop_ack=False packets=379"
        )

        self.assertFalse(
            m3_player_action_crash_client_evidence_matches(
                halted_before_stop_ack,
                0,
                "region-write-crash",
                target,
            )
        )
        for phase in ("region-write-crash", "region-write-reload"):
            with self.subTest(phase=phase):
                self.assertTrue(
                    m3_player_action_crash_client_evidence_matches(
                        halted_before_stop_ack,
                        0,
                        phase,
                        target,
                        allow_unacknowledged_stop=True,
                    )
                )
        for invalid in (
            halted_before_stop_ack.replace("stop_sent=True", "stop_sent=False"),
            halted_before_stop_ack.replace("start_ack=True", "start_ack=False"),
            halted_before_stop_ack.replace("position=(-7, 72, 272)", "position=(-8, 72, 272)"),
            halted_before_stop_ack.replace("glass_update=True", "glass_update=False"),
            halted_before_stop_ack.replace("packets=379", "packets=0"),
        ):
            with self.subTest(invalid=invalid):
                self.assertFalse(
                    m3_player_action_crash_client_evidence_matches(
                        invalid,
                        0,
                        "region-write-crash",
                        target,
                        allow_unacknowledged_stop=True,
                    )
                )
        self.assertFalse(
            m3_player_action_crash_client_evidence_matches(
                halted_before_stop_ack,
                0,
                "queued-crash",
                target,
                allow_unacknowledged_stop=True,
            )
        )

    def test_startup_rollback_crashes_prove_wal_retention_at_both_save_boundaries(self):
        candidate, _, source, _ = m3_startup_rollback_fixture()
        identity = m3_startup_rollback_source_marker_fields(source)
        recovery_fields = m3_startup_rollback_source_recovery_fields(source)
        memory_lines = [
            "RS_FABRIC_M3_WORLD_COMMIT_INTENT_RECOVERED outcome=rollback-save-required revision=1 "
            "live_matches=air restored=minecraft:glass state_id=519 wal_retained=true chunk_save_required=true "
            + recovery_fields,
            "RS_FABRIC_M3_STARTUP_ROLLBACK_MEMORY_CRASH_HALT exit=81 "
            "live_glass=true region_saved=false wal_gold_retained=true " + identity,
        ]
        self.assertEqual(
            "memory-restored-wal-retained",
            m3_player_action_startup_rollback_crash_evidence(
                memory_lines, "startup-rollback-memory-crash", 81, candidate
            ),
        )
        with self.assertRaisesRegex(AssertionError, "did not halt after exact memory restore"):
            m3_player_action_startup_rollback_crash_evidence(
                memory_lines, "startup-rollback-memory-crash", 0, candidate
            )
        with self.assertRaisesRegex(AssertionError, "did not halt after exact memory restore"):
            m3_player_action_startup_rollback_crash_evidence(
                memory_lines + [memory_lines[1]], "startup-rollback-memory-crash", 81, candidate
            )
        with self.assertRaisesRegex(AssertionError, "did not halt after exact memory restore"):
            m3_player_action_startup_rollback_crash_evidence(
                [memory_lines[0], memory_lines[1].replace("revision=1", "revision=2")],
                "startup-rollback-memory-crash",
                81,
                candidate,
            )

        region_lines = [
            memory_lines[0],
            "RS_FABRIC_M3_ROLLBACK_REGION_READBACK position=3,64,32 block=minecraft:glass state_id=519 "
            "region_file=r.0.1.mca exact_chunk_entry=true purpose=startup-rollback",
            "RS_FABRIC_M3_STARTUP_ROLLBACK_REGION_CRASH_HALT exit=82 "
            "region_file_force=true region_readback=true wal_gold_retained=true " + identity,
        ]
        self.assertEqual(
            ((3, 64, 32), 519),
            m3_player_action_startup_rollback_crash_evidence(
                region_lines, "startup-rollback-region-crash", 82, candidate
            ),
        )
        with self.assertRaisesRegex(AssertionError, "lacks exact, ordered region readback"):
            m3_player_action_startup_rollback_crash_evidence(
                [region_lines[0], region_lines[2]],
                "startup-rollback-region-crash",
                82,
                candidate,
            )
        with self.assertRaisesRegex(AssertionError, "lacks exact, ordered region readback"):
            m3_player_action_startup_rollback_crash_evidence(
                [region_lines[0], region_lines[2], region_lines[1]],
                "startup-rollback-region-crash",
                82,
                candidate,
            )
        with self.assertRaisesRegex(AssertionError, "lacks exact, ordered region readback"):
            m3_player_action_startup_rollback_crash_evidence(
                [region_lines[0], region_lines[1].replace("purpose=startup-rollback", "purpose=other"), region_lines[2]],
                "startup-rollback-region-crash",
                82,
                candidate,
            )

    def test_startup_rollback_reload_requires_durable_glass_discard_without_baseline_acceptance(self):
        _, rollback, source, _ = m3_startup_rollback_fixture()
        recovery_fields = m3_startup_rollback_source_recovery_fields(source)
        resolved_identity = recovery_fields.rsplit(" digest=", 1)[0]
        lines = [
            "RS_FABRIC_M3_WORLD_COMMIT_INTENT_RECOVERED outcome=discarded revision=1 "
            "live_matches=initial-before " + recovery_fields,
            "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED outcome=discarded revision=1 "
            "block=minecraft:glass region_file_force=true region_directory_force=true "
            "participant_readback=true participant_file_force=true participant_directory_force=true "
            "region_file_absent=false digest=" + source["digest"] + " " + resolved_identity,
        ]
        self.assertEqual("discarded", m3_player_action_startup_rollback_reload_evidence(lines, rollback))
        with self.assertRaisesRegex(AssertionError, "durably discard the exact candidate WAL"):
            m3_player_action_startup_rollback_reload_evidence(
                lines + ["RS_FABRIC_M3_WORLD_COMMIT_BASELINE_ACCEPTED revision=1"], rollback
            )
        with self.assertRaisesRegex(AssertionError, "durably discard the exact candidate WAL"):
            m3_player_action_startup_rollback_reload_evidence(
                [lines[0].replace("outcome=discarded", "outcome=promoted"), lines[1]], rollback
            )
        with self.assertRaisesRegex(AssertionError, "durably discard the exact candidate WAL"):
            m3_player_action_startup_rollback_reload_evidence(lines[:1], rollback)
        with self.assertRaisesRegex(AssertionError, "durably discard the exact candidate WAL"):
            m3_player_action_startup_rollback_reload_evidence(
                [lines[0].replace("sequence=41", "sequence=42"), lines[1]], rollback
            )
        with self.assertRaisesRegex(AssertionError, "durably discard the exact candidate WAL"):
            m3_player_action_startup_rollback_reload_evidence(
                [lines[0], lines[1].replace(source["digest"], "0" * 64)], rollback
            )
        with self.assertRaisesRegex(AssertionError, "durably discard the exact candidate WAL"):
            m3_player_action_startup_rollback_reload_evidence([lines[1], lines[0]], rollback)

    def test_startup_rollback_wal_receipts_match_full_candidate_identity(self):
        candidate, _, source, fields = m3_startup_rollback_fixture()
        self.assertEqual(
            source,
            m3_startup_rollback_receipts_match(fields, fields, source["world_id"], candidate),
        )

        def encode_receipt(changed_fields):
            payload = "|".join(changed_fields[:15])
            return m3_persisted_receipt_fields(
                payload + "|" + hashlib.sha256(payload.encode("ascii")).hexdigest()
            )

        for index, value in ((5, "42"), (6, "2"), (4, "00000000-0000-0000-0000-000000000009")):
            changed = list(fields)
            changed[index] = value
            changed = encode_receipt(changed)
            with self.subTest(index=index, value=value), self.assertRaisesRegex(ValueError, "exact Glass-to-Gold"):
                m3_startup_rollback_receipts_match(changed, changed, source["world_id"], candidate)

        other_rollback_fields = list(fields)
        other_rollback_fields[5] = "42"
        other_rollback = encode_receipt(other_rollback_fields)
        with self.assertRaisesRegex(ValueError, "exact Glass-to-Gold"):
            m3_startup_rollback_receipts_match(fields, other_rollback, source["world_id"], candidate)

    def test_queued_chunk_crash_allows_probe_readiness_after_the_two_tick_minimum(self):
        prefix = [
            "RS_FABRIC_M3_CHUNK_QUEUED_CRASH_PROBE_WAITING acknowledged_ticks=1 required_ticks=2",
            "RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision=1 chunk_x=0 chunk_z=1 "
            "file_force=true directory_force=true digest=" + "a" * 64,
            "RS_FABRIC_M3_CHUNK_WRITE_QUEUED crash_probe_armed=true chunk_x=0 chunk_z=1",
            "[23:54:22] [IO-Worker-18/INFO] (Minecraft) [STDOUT]: "
            "RS_FABRIC_M3_CHUNK_WRITE_WORKER_BLOCKED region_write_started=false forced_halt_pending=true",
            "[23:54:22] [rsfabric-m3-queued-write-crash-watchdog/INFO] (Minecraft) [STDOUT]: "
            "RS_FABRIC_M3_CHUNK_WRITE_QUEUED_CRASH_HALT exit=74 storage_worker_blocked=true "
            "region_write_complete=false",
        ]
        for acknowledged_ticks in ("2", "351"):
            with self.subTest(acknowledged_ticks=acknowledged_ticks):
                evidence = [
                    prefix[0],
                    f"RS_FABRIC_M3_CHUNK_QUEUED_CRASH_PROBE_READY "
                    f"acknowledged_ticks={acknowledged_ticks} required_ticks=2",
                    *prefix[1:],
                ]
                self.assertTrue(m3_queued_crash_evidence_matches("\n".join(evidence), 74))

        too_early = [
            prefix[0],
            "RS_FABRIC_M3_CHUNK_QUEUED_CRASH_PROBE_READY acknowledged_ticks=1 required_ticks=2",
            *prefix[1:],
        ]
        self.assertFalse(m3_queued_crash_evidence_matches("\n".join(too_early), 74))
        self.assertFalse(m3_queued_crash_evidence_matches("\n".join(prefix), 73))

        reordered = [
            prefix[0],
            "RS_FABRIC_M3_CHUNK_QUEUED_CRASH_PROBE_READY acknowledged_ticks=351 required_ticks=2",
            prefix[2],
            prefix[1],
            *prefix[3:],
        ]
        self.assertFalse(m3_queued_crash_evidence_matches("\n".join(reordered), 74))

    def test_cross_target_queued_crash_accepts_a_one_tick_probe_without_weakening_order(self):
        digest = "a" * 64
        evidence = "\n".join(
            (
                "RS_FABRIC_M3_CHUNK_QUEUED_CRASH_PROBE_READY acknowledged_ticks=1 required_ticks=1",
                f"RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision=42 chunk_x=32 chunk_z=0 "
                f"file_force=true directory_force=true digest={digest}",
                "RS_FABRIC_M3_CHUNK_WRITE_QUEUED crash_probe_armed=true chunk_x=32 chunk_z=0",
                "RS_FABRIC_M3_CHUNK_WRITE_WORKER_BLOCKED region_write_started=false forced_halt_pending=true",
                "RS_FABRIC_M3_CHUNK_WRITE_QUEUED_CRASH_HALT exit=74 storage_worker_blocked=true "
                "region_write_complete=false",
            )
        )
        self.assertTrue(m3_queued_crash_evidence_matches(evidence, 74, required_ticks=1))
        self.assertFalse(
            m3_queued_crash_evidence_matches(
                evidence.replace("CHUNK_WRITE_QUEUED crash_probe_armed=true", "WORLD_COMMIT_INTENT_PERSISTED"),
                74,
                required_ticks=1,
            )
        )

    def test_cross_target_region_write_crash_accepts_one_tick_and_forced_readback_order(self):
        digest = "b" * 64
        evidence = "\n".join(
            (
                "RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_READY acknowledged_ticks=1 required_ticks=1",
                f"RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision=42 chunk_x=32 chunk_z=0 "
                f"file_force=true directory_force=true digest={digest}",
                f"RS_FABRIC_M3_REGION_WRITE_FORCED revision=42 chunk_x=32 chunk_z=0 "
                f"file_force=true directory_force=true digest={digest}",
                "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=32 chunk_z=0 "
                "region_file_force=true region_directory_force=true",
                "RS_FABRIC_M3_REGION_WRITE_CRASH_HALT exit=76 region_write_complete=true "
                "region_file_force=true region_directory_force=true participant_commit_recorded=false "
                "chunk_x=32 chunk_z=0",
            )
        )
        self.assertTrue(m3_region_write_crash_evidence_matches(evidence, 76, required_ticks=1))
        self.assertFalse(
            m3_region_write_crash_evidence_matches(
                evidence.replace("revision=42 chunk_x=32", "revision=41 chunk_x=32", 1),
                76,
                required_ticks=1,
            )
        )

    def test_cross_target_crash_receipts_preserve_a_and_journal_b(self):
        def receipt(sequence, revision, position, before_block, before_state, after_block, after_state):
            payload = "|".join(
                (
                    "RSFCP", "1", "00000000-0000-0000-0000-000000000001",
                    "00000000-0000-0000-0000-000000000002",
                    f"00000000-0000-0000-0000-{sequence:012d}", str(sequence), str(revision),
                    "minecraft:overworld", *(str(value) for value in position), before_block,
                    str(before_state), after_block, str(after_state),
                )
            )
            return payload + "|" + hashlib.sha256(payload.encode("ascii")).hexdigest()

        prior_manifest = {
            "world_id": "00000000-0000-0000-0000-000000000001",
            "sequence": 40,
            "revision": 40,
            "dimension": "minecraft:overworld",
            "position": [4, 80, 2],
            "after_block_id": "minecraft:iron_block",
            "after_state_id": 7,
        }
        target = (516, 80, 2)
        committed = receipt(
            40, 40, prior_manifest["position"], "minecraft:gold_block", 6, "minecraft:iron_block", 7
        )
        pending = receipt(1, 41, target, "minecraft:glass", 1, "minecraft:gold_block", 6)
        participant = {
            "schema": 4,
            "committed_receipt": committed,
            "pending_receipt": pending,
            "rollback_receipt": pending,
        }
        self.assertEqual(
            {
                "world_id": prior_manifest["world_id"],
                "sequence": 1,
                "revision": 41,
                "position": target,
                "before_block_id": "minecraft:glass",
                "before_state_id": 1,
                "after_block_id": "minecraft:gold_block",
                "after_state_id": 6,
            },
            validate_m3_cross_target_crash_receipts(participant, prior_manifest, target),
        )
        with self.assertRaisesRegex(ValueError, "prior committed receipt"):
            validate_m3_cross_target_crash_receipts(
                {**participant, "committed_receipt": ""}, prior_manifest, target
            )
        with self.assertRaisesRegex(ValueError, "target WAL"):
            validate_m3_cross_target_crash_receipts(participant, prior_manifest, (target[0] + 1, *target[1:]))
        with self.assertRaisesRegex(ValueError, "prior committed receipt"):
            validate_m3_cross_target_crash_receipts(
                participant, {**prior_manifest, "revision": 39}, target
            )

    def test_cross_target_crash_manifest_tracks_the_successor_revision(self):
        self.assertTrue(m3_cross_target_candidate_revision_matches_prior(235, 236))
        self.assertFalse(m3_cross_target_candidate_revision_matches_prior(235, 235))
        self.assertFalse(m3_cross_target_candidate_revision_matches_prior(235, 237))
        self.assertFalse(m3_cross_target_candidate_revision_matches_prior(True, 236))

    def test_persisted_world_commit_matches_exact_receipt_with_empty_wal(self):
        payload = "|".join(
            (
                "RSFCP", "1", "00000000-0000-0000-0000-000000000001",
                "00000000-0000-0000-0000-000000000002",
                "00000000-0000-0000-0000-000000000003", "7", "19", "minecraft:overworld",
                "513", "80", "0", "minecraft:iron_block", "2092", "minecraft:gold_block", "2091",
            )
        )
        encoded = payload + "|" + hashlib.sha256(payload.encode("ascii")).hexdigest()
        participant = {
            "schema": 4,
            "committed_receipt": encoded,
            "pending_receipt": "",
            "rollback_receipt": "",
        }
        expected = {
            "world_id": "00000000-0000-0000-0000-000000000001",
            "sequence": 7,
            "revision": 19,
            "dimension": "minecraft:overworld",
            "position": [513, 80, 0],
            "before_block_id": "minecraft:iron_block",
            "before_state_id": 2092,
            "after_block_id": "minecraft:gold_block",
            "after_state_id": 2091,
        }
        self.assertTrue(m3_persisted_commit_matches(participant, expected))
        self.assertFalse(m3_persisted_commit_matches(participant, {**expected, "revision": 18}))
        self.assertFalse(m3_persisted_commit_matches(participant, {**expected, "position": [512, 80, 0]}))
        self.assertFalse(
            m3_persisted_commit_matches({**participant, "pending_receipt": encoded}, expected)
        )
        self.assertFalse(
            m3_persisted_commit_matches({**participant, "rollback_receipt": encoded}, expected)
        )

    def test_persisted_world_commit_matches_exact_air_receipt_at_state_zero(self):
        payload = "|".join(
            (
                "RSFCP", "1", "00000000-0000-0000-0000-000000000001",
                "00000000-0000-0000-0000-000000000002",
                "00000000-0000-0000-0000-000000000003", "7", "1", "minecraft:overworld",
                "8", "65", "4", "minecraft:glass", "519", "minecraft:air", "0",
            )
        )
        encoded = payload + "|" + hashlib.sha256(payload.encode("ascii")).hexdigest()
        participant = {
            "schema": 6,
            "committed_receipt": encoded,
            "pending_receipt": "",
            "rollback_receipt": "",
        }
        expected = {
            "world_id": "00000000-0000-0000-0000-000000000001",
            "sequence": 7,
            "revision": 1,
            "dimension": "minecraft:overworld",
            "position": [8, 65, 4],
            "before_block_id": "minecraft:glass",
            "before_state_id": 519,
            "after_block_id": "minecraft:air",
            "after_state_id": 0,
        }
        self.assertTrue(m3_persisted_commit_matches(participant, expected))
        self.assertFalse(
            m3_persisted_commit_matches(participant, {**expected, "after_state_id": 1})
        )
        self.assertFalse(
            m3_persisted_commit_matches(participant, {**expected, "after_block_id": "minecraft:stone"})
        )

    def test_non_durable_rust_time_java_owner_restart_requires_exact_clean_receipt(self):
        payload = "|".join(
            (
                "RSFCP", "1", "00000000-0000-0000-0000-000000000001",
                "00000000-0000-0000-0000-000000000002",
                "00000000-0000-0000-0000-000000000003", "7", "19", "minecraft:overworld",
                "513", "80", "0", "minecraft:iron_block", "2092", "minecraft:gold_block", "2091",
            )
        )
        encoded = payload + "|" + hashlib.sha256(payload.encode("ascii")).hexdigest()
        participant = {
            "schema": 6,
            "committed_authority_owner": "java",
            "pending_authority_owner": "unknown",
            "world_authority_checkpoint": "",
            "committed_receipt": encoded,
            "pending_receipt": "",
            "rollback_receipt": "",
        }
        manifest = {
            "world_id": "00000000-0000-0000-0000-000000000001",
            "sequence": 7,
            "revision": 19,
            "dimension": "minecraft:overworld",
            "position": [513, 80, 0],
            "after_block_id": "minecraft:gold_block",
            "after_state_id": 2091,
        }
        self.assertTrue(m3_nondurable_rust_world_time_java_owner_participant_matches(participant, manifest))
        self.assertFalse(
            m3_nondurable_rust_world_time_java_owner_participant_matches(
                participant, {**manifest, "revision": 18}
            )
        )
        self.assertFalse(
            m3_nondurable_rust_world_time_java_owner_participant_matches(
                {**participant, "world_authority_checkpoint": "stale"}, manifest
            )
        )
        self.assertFalse(
            m3_nondurable_rust_world_time_java_owner_participant_matches(
                {**participant, "pending_receipt": encoded}, manifest
            )
        )
        self.assertFalse(
            m3_nondurable_rust_world_time_java_owner_participant_matches(
                {**participant, "committed_authority_owner": "rust"}, manifest
            )
        )

    def test_non_durable_rust_time_startup_evidence_identifies_prior_owner(self):
        line = (
            "RS_FABRIC_M3_JAVA_WORLD_RUST_TIME_STARTUP_RECONCILED revision=19 "
            "owner=java checkpoint_empty=true checkpoint_live_match=true live_receipt_match=true "
            "rust_map=discarded baseline_restore=skipped"
        )
        self.assertEqual(
            line,
            m3_nondurable_rust_world_time_startup_evidence([line], "rust", 19),
        )
        with self.assertRaisesRegex(AssertionError, "prior owner safely"):
            m3_nondurable_rust_world_time_startup_evidence([line], "java", 19)
        java_owned_line = line.replace(
            "checkpoint_live_match=true live_receipt_match=true rust_map=discarded",
            "checkpoint_live_match=not-applicable live_receipt_match=true rust_map=already-empty",
        )
        self.assertEqual(
            java_owned_line,
            m3_nondurable_rust_world_time_startup_evidence([java_owned_line], "java", 19),
        )

    def test_non_durable_rust_owner_restart_rebuilds_full_receipt_from_seed_manifests(self):
        identity_hash = "a" * 64
        position = [8, 69, -4]
        durable_manifest = {
            "schema": 3,
            "position": position,
            "block": "minecraft:air",
            "state_id": 0,
            "world_identity_sha256": identity_hash,
            "region_file": "r.0.-1.mca",
            "region_sha256": "b" * 64,
            "region_chunk_sha256": "c" * 64,
            "player_uuid": "00000000-0000-0000-0000-000000000002",
            "playerdata_file": "00000000-0000-0000-0000-000000000002.dat",
            "playerdata_sha256": "d" * 64,
            "commit_sequence": 41,
            "commit_revision": 1,
            "commit_digest": "e" * 64,
            "participant_sha256": "f" * 64,
        }
        baseline_manifest = {
            "schema": 2,
            "position": position,
            "block": "minecraft:glass",
            "state_id": 519,
            "world_identity_sha256": identity_hash,
            "region_file": "r.0.-1.mca",
            "region_sha256": "1" * 64,
            "region_chunk_sha256": "2" * 64,
            "player_uuid": "00000000-0000-0000-0000-000000000002",
            "playerdata_file": "00000000-0000-0000-0000-000000000002.dat",
            "playerdata_sha256": "3" * 64,
        }
        expected = {
            "world_id": "00000000-0000-0000-0000-000000000001",
            "sequence": 41,
            "revision": 1,
            "dimension": "minecraft:overworld",
            "position": (8, 69, -4),
            "before_block_id": "minecraft:glass",
            "before_state_id": 519,
            "after_block_id": "minecraft:air",
            "after_state_id": 0,
            "digest": "e" * 64,
        }
        self.assertEqual(
            expected,
            m3_nondurable_rust_owner_expected_receipt(
                expected["world_id"],
                durable_manifest,
                baseline_manifest,
            ),
        )
        with self.assertRaisesRegex(ValueError, "exact glass baseline"):
            m3_nondurable_rust_owner_expected_receipt(
                expected["world_id"],
                {**durable_manifest, "position": [9, 69, -4]},
                baseline_manifest,
            )

    def test_cross_target_first_receipt_matches_every_named_wal_field(self):
        pending = {
            "world_id": "00000000-0000-0000-0000-000000000001",
            "revision": 41,
            "position": (516, 80, 2),
            "before_block_id": "minecraft:glass",
            "before_state_id": 1,
            "after_block_id": "minecraft:gold_block",
            "after_state_id": 6,
        }
        evidence = (
            "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT "
            "world_id=00000000-0000-0000-0000-000000000001 epoch=epoch idempotency_key=key "
            "sequence=1 revision=41 dimension=minecraft:overworld position=516,80,2 "
            "before=minecraft:glass before_state_id=1 after=minecraft:gold_block after_state_id=6 "
            "live_applied=true physical_writer=java durable=false"
        )
        self.assertTrue(m3_cross_target_first_receipt_matches(evidence, pending, (516, 80, 2)))
        self.assertFalse(m3_cross_target_first_receipt_matches(evidence, pending, (517, 80, 2)))
        self.assertFalse(
            m3_cross_target_first_receipt_matches(
                evidence.replace("before_state_id=1", "before_state_id=2"), pending, (516, 80, 2)
            )
        )

    def test_cross_target_prior_chunk_allows_unrelated_vanilla_nbt_rewrites(self):
        prior = {"position": [4, 80, 2], "after_block_id": "minecraft:iron_block"}
        with tempfile.TemporaryDirectory() as temporary_directory:
            prior_region = Path(temporary_directory) / "r.0.0.mca"
            target_region = Path(temporary_directory) / "r.1.0.mca"
            with (
                mock.patch.object(smoke_module, "m3_region_chunk_block_name", return_value="minecraft:iron_block"),
                mock.patch.object(smoke_module, "m3_region_chunk_payload_sha256", return_value="b" * 64),
            ):
                self.assertEqual(
                    "b" * 64,
                    validate_m3_cross_target_prior_chunk(prior_region, target_region, prior),
                )
            with mock.patch.object(
                smoke_module, "m3_region_chunk_block_name", return_value="minecraft:gold_block"
            ):
                with self.assertRaisesRegex(ValueError, "exact committed block state"):
                    validate_m3_cross_target_prior_chunk(prior_region, target_region, prior)

    def test_missing_region_wal_discard_forces_only_directory_and_participant(self):
        digest = "b" * 64
        valid = (
            "[00:00:01] [Server thread/INFO] (Minecraft) [STDOUT]: "
            "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED outcome=discarded revision=2 "
            "block=minecraft:iron_block region_file_force=false region_directory_force=true "
            "participant_readback=true participant_file_force=true participant_directory_force=true "
            f"region_file_absent=true digest={digest}"
        )
        self.assertTrue(m3_missing_region_discard_evidence_matches(valid, 2, "minecraft:iron_block"))
        for invalid in (
            valid.replace("region_file_force=false", "region_file_force=true"),
            valid.replace("region_directory_force=true", "region_directory_force=false"),
            valid.replace("participant_readback=true", "participant_readback=false"),
            valid.replace("outcome=discarded", "outcome=promoted"),
            valid.replace(f"digest={digest}", "digest=invalid"),
            valid + "\n" + valid,
        ):
            with self.subTest(invalid=invalid):
                self.assertFalse(
                    m3_missing_region_discard_evidence_matches(invalid, 2, "minecraft:iron_block")
                )

    def test_durable_player_action_crash_evidence_requires_the_exact_side_of_region_io(self):
        digest = "a" * 64
        x, y, z = -206, 80, 388
        chunk_x, chunk_z = x >> 4, z >> 4
        common = [
            "RS_FABRIC_M3_PLAYER_ACTION_WORLD_COMMIT_BEGUN tick_sequence=41 revision=1 "
            "operation_sequence=7 idempotency_key=00000000-0000-0000-0000-000000000003 "
            "generation=1 player_uuid=00000000-0000-0000-0000-000000000004 "
            "position=-206,80,388 start_packet_sequence=10 completion_packet_sequence=11",
            "RS_FABRIC_M3_RUST_WORLD_BLOCK_MUTATION_PREPARED sequence=41 revision=1 "
            "operation_sequence=7 idempotency_key=00000000-0000-0000-0000-000000000003 "
            "generation=1 player_uuid=00000000-0000-0000-0000-000000000004 "
            "dimension=minecraft:overworld position=-206,80,388 before=minecraft:glass "
            "intermediate_after=minecraft:air intermediate_state_id=0 "
            "after=minecraft:air after_state_id=0 writer=vanilla-setter-adapter",
            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_INTENT_PERSISTED sequence=41 revision=1 "
            "operation_sequence=7 action_idempotency_key=00000000-0000-0000-0000-000000000003 "
            "tick_idempotency_key=00000000-0000-0000-0000-000000000005 "
            "dimension=minecraft:overworld position=-206,80,388 before=minecraft:glass "
            "before_state_id=95 after=minecraft:air after_state_id=0 revision_authority=rust "
            "participant_readback=true "
            "file_force=true directory_force=true chunk_save_held_until_ack=true "
            f"before_vanilla_write=true digest={digest}",
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED tick_sequence=41 "
            "operation_sequence=7 generation=1 position=-206,80,388",
            "RS_FABRIC_M3_RUST_WORLD_MUTATION_COMMITTED sequence=41 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 "
            "dimension=minecraft:overworld position=-206,80,388 before=minecraft:glass "
            "before_state_id=95 vanilla_write_after=minecraft:air vanilla_write_state_id=0 "
            "rust_committed_after=minecraft:air rust_committed_state_id=0 revision=1 "
            "projection_pending=true authority=rust",
            "RS_FABRIC_M3_RUST_WORLD_BLOCK_WRITE_AUTHORIZED sequence=41 "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 dimension=minecraft:overworld "
            "position=-206,80,388 before=minecraft:glass state_id=95 "
            "after=minecraft:air state_id=0 one_shot=true",
            "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=1 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 dimension=minecraft:overworld "
            "position=BlockPos{x=-206, y=80, z=388} before=minecraft:glass before_state_id=95 after=minecraft:air "
            "after_state_id=0 single_use=true physical_writer=vanilla-server-world "
            "wal_forced_before_write=true",
            "RS_FABRIC_M3_RUST_WORLD_MUTATION_PROJECTED "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 sequence=41 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 dimension=minecraft:overworld "
            "position=BlockPos{x=-206, y=80, z=388} phase=vanilla_break "
            "after=minecraft:air after_state_id=0 projection_adapter=true setter_body_count=1 physical_writer=java",
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 generation=1 "
            "uuid=00000000-0000-0000-0000-000000000004 dimension=minecraft:overworld "
            "position=BlockPos{x=-206, y=80, z=388} expected=minecraft:glass "
            "result=minecraft:air state_id=0 vanilla_handler=true server_thread=true durable=false",
            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED sequence=41 revision=1 "
            "operation_sequence=7 action_idempotency_key=00000000-0000-0000-0000-000000000003 "
            "tick_idempotency_key=00000000-0000-0000-0000-000000000005 "
            "dimension=minecraft:overworld position=-206,80,388 before=minecraft:glass "
            "before_state_id=95 after=minecraft:air after_state_id=0 "
            f"rust_accepted=true intent_forced_before_mutation=true "
            f"chunk_save_held_until_ack=true durable=false digest={digest}",
            "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ACCEPTED sequence=41 revision=1 "
            "live_applied=true durable=false",
            f"RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision=1 chunk_x={chunk_x} "
            f"chunk_z={chunk_z} file_force=true directory_force=true digest={digest}",
        ]

        queued = common[:-1] + [
            "RS_FABRIC_M3_CHUNK_QUEUED_CRASH_PROBE_WAITING acknowledged_ticks=1 required_ticks=2",
            "RS_FABRIC_M3_CHUNK_QUEUED_CRASH_PROBE_READY acknowledged_ticks=350 required_ticks=2",
            common[-1],
            f"RS_FABRIC_M3_CHUNK_WRITE_QUEUED crash_probe_armed=true chunk_x={chunk_x} chunk_z={chunk_z}",
            "[23:54:22] [IO-Worker-18/INFO] (Minecraft) [STDOUT]: "
            "RS_FABRIC_M3_CHUNK_WRITE_WORKER_BLOCKED region_write_started=false forced_halt_pending=true",
            "[23:54:22] [rsfabric-m3-queued-write-crash-watchdog/INFO] (Minecraft) [STDOUT]: "
            "RS_FABRIC_M3_CHUNK_WRITE_QUEUED_CRASH_HALT exit=74 storage_worker_blocked=true "
            "region_write_complete=false",
        ]
        self.assertEqual(
            (41, 1, digest, (x, y, z), 0),
            m3_player_action_durable_crash_evidence(queued, "queued-crash", 74),
        )
        with self.assertRaisesRegex(AssertionError, "expected candidate"):
            m3_player_action_durable_crash_evidence(queued, "queued-crash", 76)
        reordered_queued = list(queued)
        ready_index = next(i for i, line in enumerate(reordered_queued) if "QUEUED_CRASH_PROBE_READY" in line)
        write_index = next(i for i, line in enumerate(reordered_queued) if "CHUNK_WRITE_QUEUED crash_probe" in line)
        reordered_queued[ready_index], reordered_queued[write_index] = (
            reordered_queued[write_index],
            reordered_queued[ready_index],
        )
        with self.assertRaisesRegex(AssertionError, "exact queued-crash boundary"):
            m3_player_action_durable_crash_evidence(reordered_queued, "queued-crash", 74)

        wal_after_queue = list(queued)
        intent_index = next(i for i, line in enumerate(wal_after_queue) if "WORLD_COMMIT_INTENT_PERSISTED" in line)
        write_index = next(i for i, line in enumerate(wal_after_queue) if "CHUNK_WRITE_QUEUED crash_probe" in line)
        wal_after_queue[intent_index], wal_after_queue[write_index] = (
            wal_after_queue[write_index],
            wal_after_queue[intent_index],
        )
        with self.assertRaisesRegex(AssertionError, "exact queued-crash boundary"):
            m3_player_action_durable_crash_evidence(wal_after_queue, "queued-crash", 74)

        region_write = common[:-1] + [
            "RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_WAITING acknowledged_ticks=1 required_ticks=2",
            "RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_READY acknowledged_ticks=350 required_ticks=2",
            common[-1],
            f"[23:54:22] [IO-Worker-18/INFO] (Minecraft) [STDOUT]: "
            f"RS_FABRIC_M3_REGION_WRITE_FORCED revision=1 chunk_x={chunk_x} chunk_z={chunk_z} "
            f"file_force=true directory_force=true digest={digest}",
            f"[23:54:22] [IO-Worker-18/INFO] (Minecraft) [STDOUT]: "
            f"RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x={chunk_x} chunk_z={chunk_z} "
            "storage_worker_batch_future_completed=true region_file_force=true "
            "region_directory_force=true region_readback=true region_durability_worker=true "
            "final_storage_worker_batch_future_completed=true server_thread_wait=false",
            "[23:54:22] [rsfabric-m3-region-write-crash-watchdog/INFO] (Minecraft) [STDOUT]: "
            "RS_FABRIC_M3_REGION_WRITE_CRASH_HALT exit=76 region_write_complete=true "
            "region_file_force=true region_directory_force=true participant_commit_recorded=false "
            f"chunk_x={chunk_x} chunk_z={chunk_z}",
        ]
        self.assertEqual(
            (41, 1, digest, (x, y, z), 0),
            m3_player_action_durable_crash_evidence(region_write, "region-write-crash", 76),
        )
        self.assertEqual(
            (41, 1, digest, (x, y, z), 0),
            m3_player_action_durable_crash_evidence(region_write, "region-write-reload", 76),
        )
        reordered = list(region_write)
        forced_index = next(i for i, line in enumerate(reordered) if "REGION_WRITE_FORCED " in line)
        completed_index = next(i for i, line in enumerate(reordered) if "REGION_WRITE_COMPLETED " in line)
        reordered[forced_index], reordered[completed_index] = reordered[completed_index], reordered[forced_index]
        with self.assertRaisesRegex(AssertionError, "exact region-write-crash boundary"):
            m3_player_action_durable_crash_evidence(reordered, "region-write-crash", 76)

        for invalid_completion in (
            region_write[-2].replace("region_readback=true", "region_readback=false"),
            region_write[-2].replace(
                "final_storage_worker_batch_future_completed=true",
                "final_storage_worker_batch_future_completed=false",
            ),
            region_write[-2] + "\n" + region_write[-2],
        ):
            with self.subTest(invalid_completion=invalid_completion):
                invalid = list(region_write)
                invalid[-2] = invalid_completion
                with self.assertRaisesRegex(AssertionError, "exact region-write-crash boundary"):
                    m3_player_action_durable_crash_evidence(invalid, "region-write-crash", 76)

    def test_durable_player_action_runs_the_rust_player_transport_with_rust_world_time(self):
        for mode in smoke_module.M3_PLAYER_ACTION_PERSISTENCE_MODES:
            with self.subTest(mode=mode):
                self.assertEqual(
                    "m3-rust-player-session",
                    phase4_runtime_mode(
                        mode,
                        rust_world_time_domain=True,
                        m3_rust_player_action_durable_commit=True,
                    ),
                )

        self.assertEqual(
            "m3-rust-world-time",
            phase4_runtime_mode(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_PREPARE_MODE,
                rust_world_time_domain=True,
            ),
        )
        self.assertEqual(
            "m3-rust-player-session",
            phase4_runtime_mode(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                rust_world_time_domain=True,
                m3_rust_player_action_startup_disable_handoff=True,
            ),
        )
        self.assertEqual(
            "m3-rust-world-time",
            phase4_runtime_mode(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                rust_world_time_domain=True,
            ),
        )
        self.assertTrue(
            m3_player_action_cross_target_transport_probe_enabled(
                True,
                True,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
            )
        )
        self.assertFalse(
            m3_player_action_cross_target_transport_probe_enabled(
                True,
                True,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
            )
        )
        self.assertTrue(
            m3_player_action_cross_target_transport_probe_enabled(
                True,
                False,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
            )
        )
        self.assertEqual(
            smoke_module.M3_RUST_WORLD_TIME_FINISH_FAILURE_MODE,
            phase4_runtime_mode(
                smoke_module.M3_RUST_WORLD_TIME_FINISH_FAILURE_MODE,
                rust_world_time_unknown_scheduled_event_write=True,
            ),
        )

        fabric_modes = selected_smoke_modes(m3_rust_player_action_durable_fabric_mod_commit=True)
        self.assertEqual(
            smoke_module.M3_RUST_DURABLE_FABRIC_CALLBACK_MODE_SEQUENCE,
            fabric_modes,
        )
        fixed_target_callback_modes = selected_smoke_modes(
            m3_rust_player_action_durable_commit=True,
            m3_rust_player_action_durable_fabric_mod_commit=True,
        )
        self.assertEqual(
            smoke_module.M3_RUST_DURABLE_FABRIC_CALLBACK_MODE_SEQUENCE,
            fixed_target_callback_modes,
        )
        self.assertTrue(smoke_module.m3_rust_world_time_mode_sequence_supported(fabric_modes))
        self.assertTrue(smoke_module.m3_java_world_authority_mode_sequence_supported(fabric_modes))
        combined_modes = selected_smoke_modes(
            m3_rust_player_action_durable_fabric_mod_commit=True,
            m3_rust_player_action_durable_distinct_sessions=True,
        )
        self.assertEqual(
            (
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_PREPARE_MODE,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
            ),
            combined_modes,
        )
        self.assertTrue(smoke_module.m3_rust_world_time_mode_sequence_supported(combined_modes))
        self.assertTrue(smoke_module.m3_java_world_authority_mode_sequence_supported(combined_modes))

    def test_fabric_callback_crash_modes_select_their_durable_player_launch_runtime(self):
        launch_modes = {
            smoke_module.M3_PLAYER_ACTION_DURABLE_FABRIC_CALLBACK_WORLD_WRITE_FAILURE_MODE:
                (smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE, "callback-world-write-failure"),
            smoke_module.M3_PLAYER_ACTION_DURABLE_FABRIC_CALLBACK_WORLD_WRITE_FAILURE_RELOAD_MODE:
                (smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE, "callback-world-write-failure-reload"),
            smoke_module.M3_PLAYER_ACTION_DURABLE_FABRIC_COMMIT_PROPERTY_TOGGLE_MODE:
                (smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE, "callback-world-write-failure"),
            smoke_module.M3_PLAYER_ACTION_DURABLE_FABRIC_COMMIT_PROPERTY_TOGGLE_RELOAD_MODE:
                (smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE, "callback-world-write-failure-reload"),
            smoke_module.M3_PLAYER_ACTION_DURABLE_FABRIC_CALLBACK_AFTER_WRITE_CRASH_MODE:
                (smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE, "callback-after-write-crash"),
            smoke_module.M3_PLAYER_ACTION_DURABLE_FABRIC_CALLBACK_AFTER_WRITE_RELOAD_MODE:
                (smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE, "callback-after-write-reload"),
            smoke_module.M3_PLAYER_ACTION_DURABLE_FABRIC_CALLBACK_REGION_WRITE_CRASH_MODE:
                (smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE, "callback-region-write-crash"),
            smoke_module.M3_PLAYER_ACTION_DURABLE_FABRIC_CALLBACK_REGION_WRITE_RELOAD_MODE:
                (smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE, "callback-region-write-reload"),
        }
        self.assertEqual(
            set(smoke_module.M3_PLAYER_ACTION_DURABLE_FABRIC_CALLBACK_MODES),
            set(launch_modes),
        )

        for mode, (launch_mode, crash_phase) in launch_modes.items():
            with self.subTest(mode=mode):
                durable_commit, fabric_mod_commit = m3_durable_player_action_runtime_flags(
                    mode,
                    launch_mode,
                    durable_commit=False,
                    durable_crash_recovery=False,
                    durable_fabric_mod_commit=True,
                )
                self.assertTrue(durable_commit)
                self.assertTrue(fabric_mod_commit)
                self.assertEqual(
                    launch_mode == smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                    m3_durable_fabric_callback_enabled(
                        launch_mode,
                        durable_fabric_mod_commit=True,
                        crash_phase=crash_phase,
                    ),
                )
                self.assertEqual(
                    "m3-rust-player-session",
                    phase4_runtime_mode(
                        launch_mode,
                        rust_world_time_domain=True,
                        m3_rust_player_action_durable_commit=durable_commit,
                    ),
                )

    def test_player_action_write_failure_marker_binds_the_exact_unmutated_setter_boundary(self):
        callback_marker = (
            "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_FAILURE_INJECTED operation_sequence=7 "
            "tick_sequence=54 dimension=minecraft:overworld position=-206,80,388 "
            "boundary=World.setBlockState.head live_mutation=absent callback=true "
            "before=minecraft:air before_state_id=0 after=minecraft:gold_block after_state_id=2091 "
            "reported_result=false wal_forced=true shutdown_chunk_batch_dirty_probe=true"
        )
        vanilla_marker = (
            "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_FAILURE_INJECTED operation_sequence=8 "
            "tick_sequence=1 dimension=minecraft:overworld position=105,68,150 "
            "boundary=World.setBlockState.head live_mutation=absent callback=false "
            "before=minecraft:glass before_state_id=519 after=minecraft:air after_state_id=0 "
            "reported_result=false wal_forced=true shutdown_chunk_batch_dirty_probe=true"
        )

        self.assertTrue(m3_player_action_world_write_failure_marker_matches(
            callback_marker,
            operation_sequence=7,
            callback=True,
            position=(-206, 80, 388),
            before_block="minecraft:air",
            before_state_id=0,
            after_block="minecraft:gold_block",
            after_state_id=2091,
        ))
        self.assertTrue(m3_player_action_world_write_failure_marker_matches(
            vanilla_marker,
            operation_sequence=8,
            callback=False,
            position=(105, 68, 150),
            before_block="minecraft:glass",
            before_state_id=519,
            after_block="minecraft:air",
            after_state_id=0,
        ))

        for field_change in (
            ("operation_sequence=7", "operation_sequence=9"),
            ("position=-206,80,388", "position=-205,80,388"),
            ("live_mutation=absent", "live_mutation=present"),
            ("callback=true", "callback=false"),
            ("after_state_id=2091", "after_state_id=2092"),
            ("boundary=World.setBlockState.head", "boundary=World.setBlockState.return"),
        ):
            with self.subTest(field_change=field_change):
                self.assertFalse(m3_player_action_world_write_failure_marker_matches(
                    callback_marker.replace(*field_change),
                    operation_sequence=7,
                    callback=True,
                    position=(-206, 80, 388),
                    before_block="minecraft:air",
                    before_state_id=0,
                    after_block="minecraft:gold_block",
                    after_state_id=2091,
                ))

    def test_runtime_disabled_durable_guard_rejects_the_exact_callback_before_setter_entry(self):
        cleared = (
            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY_CLEARED_AFTER_RUST_COMMIT "
            "operation_sequence=7 tick_sequence=54 phase=fabric_callback "
            "dimension=minecraft:overworld position=-206,80,388 "
            "before=minecraft:air before_state_id=0 after=minecraft:gold_block after_state_id=2091 "
            "property_enabled=false guard_installed=true"
        )
        rejected = (
            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_PROJECTION_GUARD_REJECTED "
            "operation_sequence=7 tick_sequence=54 phase=fabric_callback "
            "dimension=minecraft:overworld position=-206,80,388 "
            "before=minecraft:air before_state_id=0 after=minecraft:gold_block after_state_id=2091 "
            "property_enabled=false guard_installed=true setter_body_count=0"
        )
        projection_rejected = (
            "RS_FABRIC_M3_RUST_WORLD_PROJECTION_REJECTED "
            "world_id=aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa "
            "epoch=bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb sequence=54 operation_sequence=7 "
            "phase=fabric_callback durable_property_enabled=false guard_installed=true "
            "setter_body_count=0 reason=durable-guard-unavailable"
        )

        self.assertTrue(m3_durable_commit_property_toggle_rejection_matches(
            [cleared, rejected, projection_rejected],
            operation_sequence=7,
            position=(-206, 80, 388),
            after_state_id=2091,
        ))
        for invalid in (
            rejected.replace("setter_body_count=0", "setter_body_count=1"),
            rejected.replace("guard_installed=true", "guard_installed=false"),
            rejected.replace("position=-206,80,388", "position=-205,80,388"),
            rejected.replace("tick_sequence=54", "tick_sequence=55"),
        ):
            with self.subTest(invalid=invalid):
                self.assertFalse(m3_durable_commit_property_toggle_rejection_matches(
                    [cleared, invalid, projection_rejected],
                    operation_sequence=7,
                    position=(-206, 80, 388),
                    after_state_id=2091,
                ))

        rust_grant = (
            "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED sequence=54 "
            "world_id=aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa "
            "epoch=bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb "
            "dimension=minecraft:overworld position=-206,80,388 "
            "callback=rsfabric:player-block-break-after before=minecraft:air state_id=0 "
            "after=minecraft:gold_block state_id=2091 one_shot=true"
        )
        java_grant = (
            "RS_FABRIC_M3_RUST_WORLD_CALLBACK_WRITE_AUTHORIZED sequence=54 "
            "world_id=aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa "
            "epoch=bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb dimension=minecraft:overworld "
            "position=BlockPos{x=-206, y=80, z=388} callback=rsfabric:player-block-break-after "
            "before=minecraft:air state_id=0 after=minecraft:gold_block state_id=2091 one_shot=true"
        )
        callback_authorization_evidence = [rust_grant, java_grant, projection_rejected]
        self.assertTrue(m3_rust_fabric_callback_write_authorizations_match(
            callback_authorization_evidence,
            operation_sequence=7,
            position=(-206, 80, 388),
            after_state_id=2091,
        ))
        invalid_callback_evidence = (
            [
                rust_grant.replace("sequence=54", "sequence=53"),
                java_grant.replace("sequence=54", "sequence=53"),
                projection_rejected,
            ],
            [rust_grant, java_grant, projection_rejected.replace("sequence=54", "sequence=53")],
            [rust_grant, java_grant.replace("z=388", "z=389"), projection_rejected],
            [rust_grant, java_grant, projection_rejected.replace("operation_sequence=7", "operation_sequence=8")],
            [
                rust_grant,
                java_grant.replace(
                    "world_id=aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    "world_id=cccccccc-cccc-4ccc-8ccc-cccccccccccc",
                ),
                projection_rejected,
            ],
            [
                rust_grant,
                java_grant.replace(
                    "epoch=bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                    "epoch=dddddddd-dddd-4ddd-8ddd-dddddddddddd",
                ),
                projection_rejected,
            ],
        )
        for invalid in invalid_callback_evidence:
            with self.subTest(invalid=invalid):
                self.assertFalse(m3_rust_fabric_callback_write_authorizations_match(
                    invalid,
                    operation_sequence=7,
                    position=(-206, 80, 388),
                    after_state_id=2091,
                ))

    def test_forced_crashes_require_report_absence_and_graceful_failures_require_the_report(self):
        self.assertTrue(phase4_orderly_observation_report_required(None, None))
        for phase in (
            "crash",
            "queued-crash",
            "region-write-crash",
            "cross-target-queued-crash",
            "cross-target-region-write-crash",
        ):
            with self.subTest(world_commit_phase=phase):
                self.assertFalse(phase4_orderly_observation_report_required(phase, None))
        for phase in (
            "queued-crash",
            "region-write-crash",
            "intermediate-air-crash",
            "startup-rollback-memory-crash",
            "startup-rollback-region-crash",
            "callback-after-write-crash",
            "callback-region-write-crash",
        ):
            with self.subTest(player_action_crash_phase=phase):
                self.assertFalse(phase4_orderly_observation_report_required(None, phase))
        self.assertTrue(
            phase4_orderly_observation_report_required(None, "callback-world-write-failure")
        )
        self.assertTrue(
            phase4_orderly_observation_report_required(None, "callback-world-write-failure-reload")
        )

    def test_durable_player_action_seed_expects_air_after_the_vanilla_mutation(self):
        self.assertEqual(
            "minecraft:air",
            m3_player_action_expected_result(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                durable_commit=True,
            ),
        )
        self.assertEqual(
            "minecraft:air",
            m3_player_action_expected_result(smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE),
        )
        self.assertEqual(
            "minecraft:gold_block",
            m3_player_action_expected_result(smoke_module.M3_PLAYER_FABRIC_MOD_MODE),
        )
        self.assertEqual(
            "minecraft:gold_block",
            m3_player_action_expected_result(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                durable_commit=True,
                fabric_mod=True,
            ),
        )

    def test_player_action_client_result_state_matches_durable_fabric_callback(self):
        air_registry = [
            "RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT block=minecraft:air state_id=0"
        ]
        gold_registry = [
            "RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT "
            "block=minecraft:gold_block state_id=1729"
        ]

        self.assertEqual(
            0,
            m3_player_action_expected_result_state_id(
                air_registry,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                durable_commit=True,
            ),
        )
        self.assertEqual(
            1729,
            m3_player_action_expected_result_state_id(
                gold_registry,
                smoke_module.M3_PLAYER_FABRIC_MOD_MODE,
            ),
        )
        self.assertEqual(
            1729,
            m3_player_action_expected_result_state_id(
                gold_registry,
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                durable_commit=True,
                durable_fabric_mod_commit=True,
            ),
        )
        self.assertTrue(
            m3_durable_fabric_callback_enabled(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                durable_fabric_mod_commit=True,
            )
        )
        self.assertFalse(
            m3_durable_fabric_callback_enabled(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                durable_fabric_mod_commit=True,
            )
        )
        self.assertTrue(
            m3_durable_fabric_callback_enabled(
                smoke_module.M3_PLAYER_ACTION_DURABLE_INTERMEDIATE_AIR_CRASH_MODE,
                durable_fabric_mod_commit=False,
                crash_phase="intermediate-air-crash",
            )
        )
        self.assertFalse(
            m3_durable_fabric_callback_enabled(
                smoke_module.M3_PLAYER_ACTION_DURABLE_INTERMEDIATE_AIR_CRASH_MODE,
                durable_fabric_mod_commit=False,
                crash_phase="region-write-crash",
            )
        )
        self.assertEqual(
            "minecraft:gold_block",
            m3_player_action_persistence_expected_block(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                durable_commit=True,
                durable_fabric_mod_commit=True,
            ),
        )
        self.assertEqual(
            "minecraft:air",
            m3_player_action_persistence_expected_block(
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_RELOAD_MODE,
                durable_commit=True,
            ),
        )
        self.assertEqual(
            "minecraft:glass",
            m3_player_action_persistence_expected_block(
                smoke_module.M3_PLAYER_ACTION_DURABLE_QUEUED_RELOAD_MODE,
                durable_commit=True,
                durable_crash_phase="queued-reload",
            ),
        )
        self.assertEqual(
            "reload-gold",
            m3_player_action_persistence_probe_phase(
                None,
                durable_fabric_mod_commit=True,
            ),
        )
        self.assertEqual(
            "reload",
            m3_player_action_persistence_probe_phase(
                None,
                durable_fabric_mod_commit=False,
            ),
        )
        self.assertEqual(
            "reload-glass",
            m3_player_action_persistence_probe_phase(
                "queued-reload",
                durable_fabric_mod_commit=True,
            ),
        )
        self.assertEqual(
            "reload-glass",
            m3_player_action_persistence_probe_phase(
                "world-write-failure-reload",
                durable_fabric_mod_commit=True,
            ),
        )

    def test_action_persistence_manifest_requires_exact_bounded_saved_state_identity(self):
        manifest = {
            "schema": 2,
            "position": [-206, 80, 388],
            "block": "minecraft:air",
            "state_id": 0,
            "world_identity_sha256": "a" * 64,
            "region_file": "r.-1.0.mca",
            "region_sha256": "b" * 64,
            "region_chunk_sha256": "d" * 64,
            "player_uuid": "00000000-0000-0000-0000-000000000001",
            "playerdata_file": "00000000-0000-0000-0000-000000000001.dat",
            "playerdata_sha256": "c" * 64,
        }
        self.assertIs(
            manifest,
            validate_m3_player_action_persistence_manifest(manifest),
        )
        baseline_manifest = dict(manifest, block="minecraft:glass", state_id=95)
        self.assertIs(
            baseline_manifest,
            validate_m3_player_action_persistence_manifest(
                baseline_manifest,
                expected_block="minecraft:glass",
            ),
        )
        with self.assertRaisesRegex(ValueError, "invalid data"):
            validate_m3_player_action_persistence_manifest(
                dict(baseline_manifest, schema=3),
                expected_block="minecraft:glass",
            )
        for key, value in (
            ("state_id", True),
            ("block", "minecraft:dirt"),
            ("position", [30_000_001, 80, 0]),
            ("position", [0, 320, 0]),
            ("region_file", "../r.0.0.mca"),
            ("region_chunk_sha256", "bad"),
            ("playerdata_file", "other-player.dat"),
        ):
            invalid = dict(manifest, **{key: value})
            with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                validate_m3_player_action_persistence_manifest(invalid)
        with self.assertRaisesRegex(ValueError, "unsupported expected block"):
            validate_m3_player_action_persistence_manifest(manifest, expected_block="minecraft:dirt")

    def test_durable_action_manifest_binds_rust_receipt_and_participant_file(self):
        manifest = {
            "schema": 3,
            "position": [-206, 80, 388],
            "block": "minecraft:air",
            "state_id": 0,
            "world_identity_sha256": "a" * 64,
            "region_file": "r.-1.0.mca",
            "region_sha256": "b" * 64,
            "region_chunk_sha256": "f" * 64,
            "player_uuid": "00000000-0000-0000-0000-000000000001",
            "playerdata_file": "00000000-0000-0000-0000-000000000001.dat",
            "playerdata_sha256": "c" * 64,
            "commit_sequence": 41,
            "commit_revision": 1,
            "commit_digest": "d" * 64,
            "participant_sha256": "e" * 64,
        }
        self.assertIs(
            manifest,
            validate_m3_player_action_persistence_manifest(manifest, expected_block="minecraft:air"),
        )
        for key, value in (("commit_sequence", 0), ("commit_revision", True), ("commit_digest", "x" * 64)):
            invalid = dict(manifest, **{key: value})
            with self.subTest(key=key), self.assertRaises(ValueError):
                validate_m3_player_action_persistence_manifest(invalid, expected_block="minecraft:air")
        with self.assertRaisesRegex(ValueError, "invalid data"):
            validate_m3_player_action_persistence_manifest(manifest, expected_block="minecraft:gold_block")

    def test_cross_target_durable_manifest_allows_adjacent_chunk_and_mca_region_boundary(self):
        manifest = {
            "schema": 3,
            "position": [-17, 80, 388],
            "block": "minecraft:air",
            "state_id": 0,
            "world_identity_sha256": "a" * 64,
            "region_file": "r.-1.0.mca",
            "region_sha256": "b" * 64,
            "region_chunk_sha256": "f" * 64,
            "player_uuid": "00000000-0000-0000-0000-000000000001",
            "playerdata_file": "00000000-0000-0000-0000-000000000001.dat",
            "playerdata_sha256": "c" * 64,
            "commit_sequence": 42,
            "commit_revision": 2,
            "commit_digest": "d" * 64,
            "participant_sha256": "e" * 64,
            "cross_target_position": [-16, 80, 388],
        }
        self.assertIs(
            manifest,
            validate_m3_player_action_persistence_manifest(manifest, expected_block="minecraft:air"),
        )
        for position in (
            [-17, 80, 404],
            [-16, 80, 387],
            [0, 320, 0],
        ):
            invalid = dict(manifest, cross_target_position=position)
            with self.subTest(position=position), self.assertRaises(ValueError):
                validate_m3_player_action_persistence_manifest(invalid, expected_block="minecraft:air")
        crosses_region = dict(
            manifest,
            schema=5,
            position=[-513, 80, 388],
            cross_target_position=[-512, 80, 388],
            region_file="r.-2.0.mca",
            cross_target_region_file="r.-1.0.mca",
            cross_target_region_sha256="1" * 64,
            cross_target_region_chunk_sha256="2" * 64,
        )
        self.assertIs(
            crosses_region,
            validate_m3_player_action_persistence_manifest(crosses_region, expected_block="minecraft:air"),
        )
        for key, value in (
            ("cross_target_region_file", "r.-2.0.mca"),
            ("cross_target_region_sha256", "not-a-digest"),
            ("cross_target_region_chunk_sha256", "not-a-digest"),
        ):
            invalid = dict(crosses_region, **{key: value})
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "invalid data"):
                validate_m3_player_action_persistence_manifest(invalid, expected_block="minecraft:air")

    def test_cross_target_reload_baseline_matches_the_latest_secondary_receipt(self):
        manifest = {
            "schema": 3,
            "position": [-2, 69, 8],
            "block": "minecraft:air",
            "state_id": 0,
            "world_identity_sha256": "a" * 64,
            "region_file": "r.-1.0.mca",
            "region_sha256": "b" * 64,
            "region_chunk_sha256": "c" * 64,
            "player_uuid": "00000000-0000-0000-0000-000000000001",
            "playerdata_file": "00000000-0000-0000-0000-000000000001.dat",
            "playerdata_sha256": "d" * 64,
            "commit_sequence": 361,
            "commit_revision": 2,
            "commit_digest": "e" * 64,
            "participant_sha256": "f" * 64,
            "cross_target_position": [-2, 69, 9],
        }
        lines = [
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED world_id=00000000-0000-0000-0000-000000000002 "
            "sequence=361 revision=2 dimension=minecraft:overworld position=-2,69,9 "
            "after=minecraft:air after_state_id=0 checkpoint_present=true digest=" + "e" * 64,
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_ACCEPTED revision=2",
        ]

        self.assertEqual((361, 2), m3_player_action_durable_baseline_evidence(lines, manifest))

    def test_world_authority_checkpoint_evidence_requires_both_cells_and_exact_restart_restore(self):
        seed = [
            "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_ENCODED revision=1 cells=1 bytes=132",
            "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_ENCODED revision=2 cells=2 bytes=201",
        ]
        self.assertEqual(
            ((1, 1), (2, 2)),
            m3_player_action_world_authority_checkpoint_evidence(seed, "seed", 2),
        )
        restored = [
            "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED "
            "revision=2 cells=2 bytes=201 complete=true"
        ]
        self.assertEqual(
            (2, 2),
            m3_player_action_world_authority_checkpoint_evidence(restored, "reload", 2),
        )
        with self.assertRaisesRegex(AssertionError, "did not retain each Rust-owned cell"):
            m3_player_action_world_authority_checkpoint_evidence(
                [seed[0], seed[1].replace("cells=2", "cells=1")], "seed", 2
            )
        with self.assertRaisesRegex(AssertionError, "exact complete multi-cell"):
            m3_player_action_world_authority_checkpoint_evidence(
                [restored[0].replace("cells=2", "cells=1")], "reload", 2
            )
        with self.assertRaisesRegex(AssertionError, "exact complete multi-cell"):
            m3_player_action_world_authority_checkpoint_evidence([], "reload", 2)

    def test_cross_target_java_evidence_binds_fixture_and_read_only_reload(self):
        player_uuid = "00000000-0000-0000-0000-000000000001"
        prepared = (
            "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PREPARED "
            "position=BlockPos{x=-205, y=80, z=388} block=minecraft:glass state_id=95 "
            f"loaded=true write=true exact_player=true player_uuid={player_uuid}"
        )
        self.assertEqual(
            ((-205, 80, 388), 95, player_uuid),
            m3_player_action_cross_target_evidence([prepared], "seed"),
        )
        reloaded = (
            "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_RELOADED "
            "position=BlockPos{x=-205, y=80, z=388} block=minecraft:air state_id=0 "
            f"loaded=true write=false view_match=true exact_player=true player_uuid={player_uuid}"
        )
        self.assertEqual(
            ((-205, 80, 388), 0, player_uuid),
            m3_player_action_cross_target_evidence([reloaded], "reload"),
        )
        stone_reload = reloaded.replace("minecraft:air state_id=0", "minecraft:stone state_id=1")
        self.assertEqual(
            ((-205, 80, 388), 1, player_uuid),
            m3_player_action_cross_target_evidence(
                [stone_reload], "reload", expected_reload_block="minecraft:stone"
            ),
        )
        gold_reload = reloaded.replace("minecraft:air state_id=0", "minecraft:gold_block state_id=42")
        self.assertEqual(
            ((-205, 80, 388), 42, player_uuid),
            m3_player_action_cross_target_evidence(
                [gold_reload], "reload", expected_reload_block="minecraft:gold_block"
            ),
        )
        with self.assertRaisesRegex(AssertionError, "exact Java fixture observation"):
            m3_player_action_cross_target_evidence([prepared, prepared], "seed")

    def test_cross_target_adjacency_allows_positive_and_negative_mca_boundaries(self):
        self.assertTrue(m3_player_action_targets_are_adjacent((511, 80, 511), (511, 80, 512)))
        self.assertTrue(m3_player_action_targets_are_adjacent((-1, 80, 0), (0, 80, 0)))
        self.assertTrue(m3_player_action_targets_are_adjacent((12, 80, 12), (13, 80, 12)))
        self.assertFalse(m3_player_action_targets_are_adjacent((511, 80, 511), (512, 81, 511)))
        self.assertFalse(m3_player_action_targets_are_adjacent((511, 80, 511), (511, 80, 511)))
        self.assertFalse(m3_player_action_targets_are_adjacent((511, 80, 511), (513, 80, 511)))
        self.assertFalse(m3_player_action_targets_are_adjacent((True, 80, 511), (511, 80, 512)))

    def test_distinct_session_target_is_the_exact_pre_action_pair_of_glass_cells(self):
        player_uuid = "123e4567-e89b-12d3-a456-426614174000"
        primary = (-4, 71, 6)
        secondary = (-3, 71, 6)
        ready = (
            "RS_FABRIC_M3_PLAYER_ACTION_DISTINCT_SESSION_TARGET_READY "
            "primary_position=BlockPos{x=-4, y=71, z=6} primary_block=minecraft:glass primary_state_id=519 "
            "secondary_position=BlockPos{x=-3, y=71, z=6} secondary_block=minecraft:glass "
            f"secondary_state_id=519 step=0 loaded=true view_match=true exact_player=true player_uuid={player_uuid}"
        )
        self.assertEqual(
            (519, 519),
            m3_player_action_distinct_session_target_ready_evidence(
                [ready], primary, secondary, player_uuid
            ),
        )
        with self.assertRaisesRegex(AssertionError, "pre-action view"):
            m3_player_action_distinct_session_target_ready_evidence(
                [ready.replace("step=0", "step=1")], primary, secondary, player_uuid
            )
        with self.assertRaisesRegex(AssertionError, "exact shared-world Glass targets"):
            m3_player_action_distinct_session_target_ready_evidence(
                [ready.replace("primary_position=BlockPos{x=-4", "primary_position=BlockPos{x=-5")],
                primary,
                secondary,
                player_uuid,
            )
        with self.assertRaisesRegex(AssertionError, "exact shared-world Glass targets"):
            m3_player_action_distinct_session_target_ready_evidence(
                [ready.replace("secondary_state_id=519", "secondary_state_id=0")],
                primary,
                secondary,
                player_uuid,
            )

    def test_distinct_session_view_restores_head_and_body_yaw_separately(self):
        first_uuid = "00000000-0000-0000-0000-000000000001"
        second_uuid = "00000000-0000-0000-0000-000000000002"
        captured = (
            "RS_FABRIC_M3_PLAYER_ACTION_DISTINCT_SESSION_VIEW_CAPTURED "
            "primary_position=BlockPos{x=-3, y=71, z=9} "
            f"player_uuid={first_uuid} x=-2.500 y=70.000 z=8.500 "
            "yaw=180.000 pitch=0.000 head_yaw=90.000 body_yaw=180.000 "
            "primary_ray_match=true exact_player=true"
        )
        restored = (
            "RS_FABRIC_M3_PLAYER_ACTION_DISTINCT_SESSION_VIEW_RESTORED "
            "primary_position=BlockPos{x=-3, y=71, z=9} "
            f"source_uuid={first_uuid} player_uuid={second_uuid} "
            "x=-2.500 y=70.000 z=8.500 yaw=180.000 pitch=0.000 "
            "head_yaw=90.000 body_yaw=180.000 primary_ray_match=true exact_player=true"
        )
        self.assertEqual(
            ("-2.500", "70.000", "8.500", "180.000", "0.000", "90.000", "180.000"),
            m3_player_action_distinct_session_view_evidence(
                [captured, restored], (-3, 71, 9), first_uuid, second_uuid
            ),
        )
        with self.assertRaisesRegex(AssertionError, "exact position, yaw, pitch, head yaw, and body yaw"):
            m3_player_action_distinct_session_view_evidence(
                [captured, restored.replace("head_yaw=90.000", "head_yaw=0.000")],
                (-3, 71, 9),
                first_uuid,
                second_uuid,
            )

    def test_distinct_session_fabric_callback_view_is_repositioned_and_ray_verified(self):
        first_uuid = "00000000-0000-0000-0000-000000000001"
        second_uuid = "00000000-0000-0000-0000-000000000002"
        captured = (
            "RS_FABRIC_M3_PLAYER_ACTION_DISTINCT_SESSION_VIEW_CAPTURED "
            "primary_position=BlockPos{x=-7, y=71, z=-6} "
            f"player_uuid={first_uuid} x=-6.500 y=70.000 z=-6.500 "
            "yaw=0.000 pitch=0.000 head_yaw=0.000 body_yaw=0.000 "
            "primary_ray_match=true exact_player=true"
        )
        repositioned = (
            "RS_FABRIC_M3_PLAYER_ACTION_DISTINCT_SESSION_VIEW_REPOSITIONED "
            "primary_position=BlockPos{x=-7, y=71, z=-6} "
            "secondary_position=BlockPos{x=-7, y=71, z=-5} "
            f"source_uuid={first_uuid} player_uuid={second_uuid} "
            "x=-8.500 y=70.000 z=-4.500 yaw=-90.000 pitch=0.000 "
            "head_yaw=-90.000 body_yaw=-90.000 "
            "primary_ray_match=false secondary_ray_match=true primary_occluded=false exact_player=true"
        )
        self.assertEqual(
            ("-6.500", "70.000", "-6.500", "0.000", "0.000", "0.000", "0.000"),
            m3_player_action_distinct_session_view_evidence(
                [captured, repositioned],
                (-7, 71, -6),
                first_uuid,
                second_uuid,
                expected_secondary_position=(-7, 71, -5),
                repositioned=True,
            ),
        )
        with self.assertRaisesRegex(AssertionError, "one verified side-view reposition"):
            m3_player_action_distinct_session_view_evidence(
                [captured, repositioned.replace("primary_occluded=false", "primary_occluded=true")],
                (-7, 71, -6),
                first_uuid,
                second_uuid,
                expected_secondary_position=(-7, 71, -5),
                repositioned=True,
            )

    def test_runtime_disable_handoff_evidence_requires_post_ack_transfer_and_durable_readback(self):
        seed = [
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=00000000-0000-0000-0000-000000000001 "
            "sequence=1 revision=1 dimension=minecraft:overworld position=-2,69,9 after=minecraft:air "
            "after_state_id=0 durable=true",
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=-1 chunk_z=0 "
            "storage_worker_batch_future_completed=true region_file_force=true "
            "region_directory_force=true region_readback=true region_durability_worker=true "
            "final_storage_worker_batch_future_completed=true server_thread_wait=false",
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=00000000-0000-0000-0000-000000000001 "
            "sequence=2 revision=2 dimension=minecraft:overworld position=-2,69,9 after=minecraft:air "
            "after_state_id=0 durable=true",
            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY_CLEARED_AFTER_RUST_DURABLE_ACK "
            "revision=2 position=-2,69,9 property_enabled=false guard_installed=true "
            "exact_write_future_pending=false tick_fence_held=true",
            "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK revision=2 reason=tracked-cell-java-write "
            "participant_readback=true rust_map_invalidated=true before_write=true",
            "RS_FABRIC_M3_REGION_CHUNK_READBACK position=-2,69,9 block=minecraft:stone state_id=1 "
            "region_file=r.-1.0.mca exact_chunk_entry=true purpose=runtime-disable-authority-handoff",
            "RS_FABRIC_M3_PLAYER_ACTION_AUTHORITY_HANDOFF_AFTER_DISABLE revision=2 position=-2,69,9 "
            "block=minecraft:stone state_id=1 participant_owner=java participant_readback=true "
            "checkpoint_empty=true rust_map_invalidated=true setter_result=true region_force=true "
            "region_readback=true tick_fence_held=true",
        ]
        self.assertEqual(
            ((-2, 69, 9), 1),
            m3_player_action_runtime_disable_handoff_evidence(seed, "seed", expected_position=(-2, 69, 9)),
        )
        pending_write = list(seed)
        pending_write[3] = pending_write[3].replace(
            "exact_write_future_pending=false", "exact_write_future_pending=true"
        )
        with self.assertRaisesRegex(AssertionError, "post-ack Java ownership handoff"):
            m3_player_action_runtime_disable_handoff_evidence(
                pending_write, "seed", expected_position=(-2, 69, 9)
            )
        missing_completion = list(seed)
        del missing_completion[1]
        with self.assertRaisesRegex(AssertionError, "completed forced region write"):
            m3_player_action_runtime_disable_handoff_evidence(
                missing_completion, "seed", expected_position=(-2, 69, 9)
            )
        incomplete_completion = list(seed)
        incomplete_completion[1] = incomplete_completion[1].replace(
            "final_storage_worker_batch_future_completed=true",
            "final_storage_worker_batch_future_completed=false",
        )
        with self.assertRaisesRegex(AssertionError, "completed forced region write"):
            m3_player_action_runtime_disable_handoff_evidence(
                incomplete_completion, "seed", expected_position=(-2, 69, 9)
            )
        wrong_readback_position = list(seed)
        wrong_readback_position[5] = wrong_readback_position[5].replace(
            "position=-2,69,9", "position=-1,69,9"
        )
        with self.assertRaisesRegex(AssertionError, "ownership transfer, and region readback"):
            m3_player_action_runtime_disable_handoff_evidence(
                wrong_readback_position, "seed", expected_position=(-2, 69, 9)
            )
        wrong_readback_state_id = list(seed)
        wrong_readback_state_id[5] = wrong_readback_state_id[5].replace("state_id=1", "state_id=2")
        with self.assertRaisesRegex(AssertionError, "ownership transfer, and region readback"):
            m3_player_action_runtime_disable_handoff_evidence(
                wrong_readback_state_id, "seed", expected_position=(-2, 69, 9)
            )
        reloaded = [
            "RS_FABRIC_M3_PLAYER_ACTION_AUTHORITY_HANDOFF_RELOADED revision=2 "
            "position=BlockPos{x=-2, y=69, z=9} block=minecraft:stone state_id=1 participant_owner=java "
            "checkpoint_empty=true rust_authority_available=false loaded=true"
        ]
        self.assertEqual(
            ((-2, 69, 9), 1),
            m3_player_action_runtime_disable_handoff_evidence(
                reloaded, "reload", expected_position=(-2, 69, 9)
            ),
        )
        with self.assertRaisesRegex(AssertionError, "post-ack Java ownership handoff"):
            m3_player_action_runtime_disable_handoff_evidence([*seed[:2], *seed[3:]], "seed")

    def test_startup_disabled_handoff_binds_transfer_and_region_readback_to_exact_cell(self):
        position = (-2, 69, 9)
        lines = [
            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_CAPABILITY "
            "java_policy_enabled=false recovery_only=true",
            "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK revision=2 "
            "reason=durable-player-action-disabled-at-startup participant_readback=true "
            "rust_map_invalidated=true before_write=true",
            "RS_FABRIC_M3_REGION_CHUNK_READBACK position=-2,69,9 block=minecraft:stone state_id=1 "
            "region_file=r.-1.0.mca exact_chunk_entry=true "
            "purpose=startup-runtime-disable-authority-handoff",
            "RS_FABRIC_M3_PLAYER_ACTION_STARTUP_DISABLE_HANDOFF revision=2 position=-2,69,9 "
            "durable_property=false guard_installed=true participant_owner=java "
            "rust_checkpoint_transferred=true setter_result=true region_force=true region_readback=true",
        ]
        self.assertEqual(
            (position, 1),
            m3_player_action_startup_disable_handoff_evidence(lines, expected_position=position),
        )
        wrong_position = list(lines)
        wrong_position[2] = wrong_position[2].replace("position=-2,69,9", "position=-1,69,9")
        with self.assertRaisesRegex(AssertionError, "exact Rust cell"):
            m3_player_action_startup_disable_handoff_evidence(
                wrong_position, expected_position=position
            )
        with self.assertRaisesRegex(AssertionError, "transfer before its exact forced Java write"):
            m3_player_action_startup_disable_handoff_evidence(
                lines[1:], expected_position=position
            )

        java_world_authority_lines = [
            "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK revision=2 "
            "reason=java-world-authority-without-rust-time-startup participant_readback=true "
            "rust_map_invalidated=true before_write=true",
            "RS_FABRIC_M3_JAVA_WORLD_AUTHORITY_STARTUP_RECONCILED revision=2 "
            "owner=java checkpoint_empty=true rust_map_invalidated=true "
            "checkpoint_live_match=true baseline_restore=skipped",
            lines[2],
            lines[3],
        ]
        self.assertEqual(
            (position, 1),
            m3_player_action_startup_disable_handoff_evidence(
                java_world_authority_lines,
                expected_position=position,
                java_world_authority_without_rust_time=True,
            ),
        )
        with self.assertRaisesRegex(AssertionError, "transfer before its exact forced Java write"):
            m3_player_action_startup_disable_handoff_evidence(
                java_world_authority_lines[:1],
                expected_position=position,
                java_world_authority_without_rust_time=True,
            )
        mismatched_checkpoint = list(java_world_authority_lines)
        mismatched_checkpoint[1] = mismatched_checkpoint[1].replace(
            "checkpoint_live_match=true", "checkpoint_live_match=false"
        )
        with self.assertRaisesRegex(AssertionError, "transfer before its exact forced Java write"):
            m3_player_action_startup_disable_handoff_evidence(
                mismatched_checkpoint,
                expected_position=position,
                java_world_authority_without_rust_time=True,
            )

    def test_ungated_startup_handoff_requires_identity_preflight_and_client_updates(self):
        position = (-2, 69, 9)
        lines = [
            "RS_FABRIC_M3_STARTUP_WORLD_IDENTITY_VALIDATED before_world_load=true "
            "world_id=00000000-0000-0000-0000-000000000001 checkpoint_preflight=true",
            "RS_FABRIC_M3_STARTUP_AUTHORITY_PROFILE startup_authority=true tick_gate=false "
            "java_world_authority=false rust_world_time=false durable_player_action=false",
            "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK revision=2 "
            "reason=durable-player-action-disabled-at-startup participant_readback=true "
            "rust_map_invalidated=true before_write=true",
            "RS_FABRIC_M3_UNGATED_JAVA_OWNER_BASELINE_VERIFIED revision=2 "
            "live_receipt_match=true rust_baseline_restore=skipped tick_gate=false",
            "RS_FABRIC_M3_PLAYER_ACTION_STARTUP_DISABLED_AUTHORITY_HANDOFF revision=2 "
            "position=-2,69,9 block=minecraft:stone state_id=1 durable_property=false "
            "guard_installed=false participant_owner=java rust_checkpoint_transferred=true "
            "setter_result=true region_force=deferred-to-shutdown region_readback=external-post-shutdown",
            "RS_FABRIC_M3_STARTUP_AUTHORITY_CLIENT_UPDATES revision=2 primary=-3,69,9 "
            "primary_block=minecraft:air primary_state_id=0 cross_target=-2,69,9 "
            "cross_block=minecraft:stone cross_state_id=1 participant_owner=java checkpoint_empty=true "
            "rust_cells=0 exact_player=true player_uuid=00000000-0000-0000-0000-000000000002",
        ]
        self.assertEqual(
            (position, 1),
            m3_player_action_startup_disable_handoff_evidence(
                lines,
                expected_position=position,
                ungated_authority_startup=True,
            ),
        )

        reordered = list(lines)
        reordered[0], reordered[1] = reordered[1], reordered[0]
        with self.assertRaisesRegex(AssertionError, "did not preflight identity"):
            m3_player_action_startup_disable_handoff_evidence(
                reordered,
                expected_position=position,
                ungated_authority_startup=True,
            )
        with self.assertRaisesRegex(AssertionError, "did not preflight identity"):
            m3_player_action_startup_disable_handoff_evidence(
                lines[:3],
                expected_position=position,
                ungated_authority_startup=True,
            )

    def test_ungated_startup_completion_requires_zero_dispatch_compressed_client_and_saved_stop(self):
        identity = 1747076216
        lines = [
            "RS_FABRIC_M3_STARTUP_AUTHORITY_PROFILE startup_authority=true tick_gate=false "
            "java_world_authority=false rust_world_time=false durable_player_action=false",
            f"RS_FABRIC_M3_STARTUP_AUTHORITY_READY runtime_ticks=60 rust_event_dispatches=0 identity={identity}",
            "RS_FABRIC_M3_STARTUP_AUTHORITY_CLIENT_UPDATES revision=2 primary=-3,69,9 "
            "primary_block=minecraft:air primary_state_id=0 cross_target=-2,69,9 "
            "cross_block=minecraft:stone cross_state_id=1 participant_owner=java checkpoint_empty=true "
            "rust_cells=0 exact_player=true player_uuid=00000000-0000-0000-0000-000000000002",
            "RS_FABRIC_M3_STARTUP_AUTHORITY_STOP_REQUESTED tick_gate=false",
            "ThreadedAnvilChunkStorage: All dimensions are saved",
            "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=true server_thread=true "
            "rust_dispatcher=false java_materializer=false",
            "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE",
            "RS_FABRIC_M3_STARTUP_AUTHORITY_OBSERVATION_FLUSH_REQUESTED",
            "RS_FABRIC_M3_STARTUP_AUTHORITY_OBSERVATION_FLUSHED",
            "RS_FABRIC_M3_STARTUP_AUTHORITY_COMPLETE mode=ungated-java tick_gate=false "
            f"server_stopped=true identity={identity}",
        ]
        client_output = "\n".join(
            (
                "LOGIN_AND_CHUNKS_OK login_success=1 game_join=1 chunk_data=77 spawn_y=82 "
                "spawn=(-1.5, 82.0, 26.5) compression=1/compressed_packets=120 keepalive=1",
                "BLOCK_UPDATE_RECEIVED position=(-3, 69, 9) packet_id=10 state_id=0 observations=1 "
                "packet_ids=10 state_ids=0",
                "BLOCK_UPDATE_RECEIVED position=(-2, 69, 9) packet_id=10 state_id=1 observations=1 "
                "packet_ids=10 state_ids=1",
            )
        )
        self.assertEqual(
            (60, 77, 120, "00000000-0000-0000-0000-000000000002"),
            m3_ungated_authority_startup_completion_evidence(lines, client_output),
        )

        dispatched = list(lines)
        dispatched[1] = dispatched[1].replace("rust_event_dispatches=0", "rust_event_dispatches=1")
        with self.assertRaisesRegex(AssertionError, "zero-dispatch readiness"):
            m3_ungated_authority_startup_completion_evidence(dispatched, client_output)

        uncompressed = client_output.replace("compression=1/compressed_packets=120", "compression=0/compressed_packets=0")
        with self.assertRaisesRegex(AssertionError, "compressed Protocol 763 login"):
            m3_ungated_authority_startup_completion_evidence(lines, uncompressed)

        missing_completion = lines[:-1]
        with self.assertRaisesRegex(AssertionError, "orderly stop lifecycle"):
            m3_ungated_authority_startup_completion_evidence(missing_completion, client_output)

        missing_save = lines.copy()
        missing_save[4] = "ThreadedAnvilChunkStorage: All chunks are saved"
        with self.assertRaisesRegex(AssertionError, "save the world"):
            m3_ungated_authority_startup_completion_evidence(missing_save, client_output)

        missing_flush = [
            line for line in lines
            if line != "RS_FABRIC_M3_STARTUP_AUTHORITY_OBSERVATION_FLUSHED"
        ]
        with self.assertRaisesRegex(AssertionError, "explicit post-Mixin evidence flush"):
            m3_ungated_authority_startup_completion_evidence(missing_flush, client_output)

        tick_gated = [*lines, "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-tick-gate rust_grants=60"]
        with self.assertRaisesRegex(AssertionError, "zero-dispatch readiness"):
            m3_ungated_authority_startup_completion_evidence(tick_gated, client_output)

    def test_runtime_disable_handoff_failure_evidence_requires_on_and_off_thread_rejection(self):
        position = (-2, 69, 9)
        client = "\n".join(
            (
                "M3_PLAYER_BLOCK_BREAK_OK position=(-3, 69, 9) glass_update=True initial_state_id=519 "
                "unpaired_abort_sent=True start_ack=True stop_ack=True sequence_start=1 sequence_end=3 "
                "ack_sequences=2,3 air_update=True final_state_id=0 packets=120",
                "M3_PLAYER_BLOCK_BREAK_OK position=(-2, 69, 9) glass_update=True initial_state_id=519 "
                "unpaired_abort_sent=True start_ack=True stop_ack=True sequence_start=4 sequence_end=6 "
                "ack_sequences=5,6 air_update=True final_state_id=0 packets=120",
                "M3_PLAYER_BLOCK_BREAK_SEQUENCE_OK actions=2 first=(-3, 69, 9) second=(-2, 69, 9) "
                "final_state_ids=0 second_final_state_id=0 second_handoff_failure_disconnect=False "
                "same_connection=true sequence_ranges=1-3,4-6",
            )
        )
        for stage in ("participant-force", "participant-readback", "rust-invalidation"):
            seed = [
                "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=00000000-0000-0000-0000-000000000001 "
                "sequence=1 revision=1 dimension=minecraft:overworld position=-2,69,9 after=minecraft:air "
                "after_state_id=0 durable=true",
                "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=-1 chunk_z=0 "
                "storage_worker_batch_future_completed=true region_file_force=true "
                "region_directory_force=true region_readback=true region_durability_worker=true "
                "final_storage_worker_batch_future_completed=true server_thread_wait=false",
                "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=00000000-0000-0000-0000-000000000001 "
                "sequence=2 revision=2 dimension=minecraft:overworld position=-2,69,9 after=minecraft:air "
                "after_state_id=0 durable=true",
                "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY_CLEARED_AFTER_RUST_DURABLE_ACK "
                "revision=2 position=-2,69,9 property_enabled=false guard_installed=true "
                "exact_write_future_pending=false tick_fence_held=true",
                f"RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_INJECTED stage={stage}",
                "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_RETRY_BLOCKED revision=2 position=-2,69,9 "
                f"failure_stage={stage} server_setter_attempts=2 server_setter_results=false,false "
                "off_thread_attempts=1 off_thread_result=false off_thread_latch_observed=true "
                "participant_owner=java checkpoint_empty=true handoff_latched=true "
                "rust_authority_available=false world_after=minecraft:air tick_fence_held=true",
                "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation=1 dropped_java_frames=0 dropped_java_bytes=0",
            ]
            self.assertEqual(
                (position, 0),
                m3_player_action_runtime_disable_handoff_failure_evidence(
                    seed, "seed", stage, expected_position=position, client_output=client
                ),
            )
            with self.assertRaisesRegex(AssertionError, "preserve the durable client result"):
                m3_player_action_runtime_disable_handoff_failure_evidence(
                    seed[:-1], "seed", stage, expected_position=position, client_output=client
                )
            invalid_client = client.replace("start_ack=True stop_ack=True", "start_ack=True stop_ack=False")
            with self.assertRaisesRegex(AssertionError, "preserve the durable client result"):
                m3_player_action_runtime_disable_handoff_failure_evidence(
                    seed, "seed", stage, expected_position=position, client_output=invalid_client
                )
        reloaded = [
            "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_RELOADED revision=2 "
            "position=BlockPos{x=-2, y=69, z=9} block=minecraft:air state_id=0 participant_owner=java "
            "checkpoint_empty=true rust_authority_available=false loaded=true"
        ]
        self.assertEqual(
            (position, 0),
            m3_player_action_runtime_disable_handoff_failure_evidence(
                reloaded, "reload", "rust-invalidation", expected_position=position
            ),
        )

    def test_reload_handoff_wait_matches_failure_or_success_state(self):
        failure_marker = (
            "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_RELOADED revision=2 "
            "position=BlockPos{x=-2, y=69, z=9} block=minecraft:air state_id=0 "
            "participant_owner=java checkpoint_empty=true rust_authority_available=false loaded=true"
        )
        success_marker = (
            "RS_FABRIC_M3_PLAYER_ACTION_AUTHORITY_HANDOFF_RELOADED revision=2 "
            "position=BlockPos{x=-2, y=69, z=9} block=minecraft:stone state_id=1 "
            "participant_owner=java checkpoint_empty=true rust_authority_available=false loaded=true"
        )
        self.assertTrue(m3_player_action_reload_handoff_marker_seen([failure_marker], "participant-force"))
        self.assertFalse(m3_player_action_reload_handoff_marker_seen([success_marker], "participant-force"))
        self.assertTrue(m3_player_action_reload_handoff_marker_seen([success_marker], None))
        self.assertFalse(m3_player_action_reload_handoff_marker_seen([failure_marker], None))

    def test_durable_action_evidence_binds_action_rust_receipt_and_durable_flush(self):
        lines = [
            "RS_FABRIC_M3_PLAYER_ACTION_WORLD_COMMIT_BEGUN tick_sequence=41 revision=1 "
            "operation_sequence=7 idempotency_key=00000000-0000-0000-0000-000000000003 "
            "generation=1 player_uuid=00000000-0000-0000-0000-000000000004 "
            "position=-206,80,388 start_packet_sequence=10 completion_packet_sequence=11",
            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_INTENT_PERSISTED sequence=41 revision=1 "
            "operation_sequence=7 action_idempotency_key=00000000-0000-0000-0000-000000000003 "
            "tick_idempotency_key=00000000-0000-0000-0000-000000000005 "
            "dimension=minecraft:overworld position=-206,80,388 before=minecraft:glass "
            "before_state_id=95 after=minecraft:air after_state_id=0 revision_authority=rust "
            "participant_readback=true "
            "file_force=true directory_force=true chunk_save_held_until_ack=true "
            "before_vanilla_write=true digest=" + "a" * 64,
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED tick_sequence=41 "
            "operation_sequence=7 generation=1 position=-206,80,388",
            "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=1 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 dimension=minecraft:overworld "
            "position=BlockPos{x=-206, y=80, z=388} before=minecraft:glass before_state_id=95 after=minecraft:air "
            "after_state_id=0 single_use=true physical_writer=vanilla-server-world "
            "wal_forced_before_write=true",
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 generation=1 "
            "uuid=00000000-0000-0000-0000-000000000004 dimension=minecraft:overworld "
            "position=BlockPos{x=-206, y=80, z=388} expected=minecraft:glass "
            "result=minecraft:air state_id=0 vanilla_handler=true server_thread=true durable=false",
            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED sequence=41 revision=1 "
            "operation_sequence=7 action_idempotency_key=00000000-0000-0000-0000-000000000003 "
            "tick_idempotency_key=00000000-0000-0000-0000-000000000005 "
            "dimension=minecraft:overworld position=-206,80,388 before=minecraft:glass "
            "before_state_id=95 after=minecraft:air after_state_id=0 "
            "rust_accepted=true intent_forced_before_mutation=true "
            "chunk_save_held_until_ack=true durable=false digest=" + "a" * 64,
            "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ACCEPTED sequence=41 revision=1 live_applied=true durable=false",
            "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence=41 revision=1 durable_revision=1",
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT_SCOPE sequence=41 revision=1 "
            "receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier "
            "whole_world_flush_required=false global_flush=false "
            "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
            "participant_and_region_forced=true "
            "playerdata_forced_if_transition=true persisted_state_readback=true",
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=00000000-0000-0000-0000-000000000001 "
            "sequence=41 revision=1 dimension=minecraft:overworld position=-206,80,388 "
            "after=minecraft:air after_state_id=0 global_flush=false "
            "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true participant_readback=true "
            "participant_wal_cleared=true participant_file_force=true participant_directory_force=true "
            "region_file_force=true region_directory_force=true receipt_participant_file_force=true "
            "receipt_participant_directory_force=true receipt_region_file_force=true "
            "receipt_region_directory_force=true chunk_clean_at_region_save=true digest=" + "a" * 64 + " durable=true",
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED tick_sequence=41 "
            "operation_sequence=7 generation=1 position=-206,80,388 durable_receipt=true",
            "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED revision=1 chunk_x=-13 chunk_z=24 "
            "region_worker_complete=true region_file_force=true region_directory_force=true "
            "participant_file_force=true participant_directory_force=true participant_readback=true "
            "pending_wal_cleared=true digest=" + "a" * 64,
            "RS_FABRIC_M3_REGION_WRITE_FORCED revision=1 chunk_x=-13 chunk_z=24 "
            "file_force=true directory_force=true exact_chunk_readback=true "
            "force_and_readback_worker=true server_thread_wait=false digest=" + "a" * 64,
        ]
        identity_gate = (
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_IDENTITY tick_sequence=41 "
            "world_id=00000000-0000-0000-0000-000000000001 operation_sequence=7 generation=1 "
            "position=-206,80,388 durable_receipt=true"
        )
        self.assertEqual((41, 1, "a" * 64), m3_player_action_durable_commit_evidence(lines))
        identity_only_gate = [
            line for line in lines
            if not line.startswith("RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ")
        ] + [identity_gate]
        self.assertEqual((41, 1, "a" * 64), m3_player_action_durable_commit_evidence(identity_only_gate))
        self.assertTrue(
            m3_player_action_packet_gate_release_marker_matches(
                f"[Server thread/INFO]: {identity_gate}",
                1,
                (-206, 80, 388),
            )
        )
        self.assertFalse(
            m3_player_action_packet_gate_release_marker_matches(
                "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_IDENTITY "
                "tick_sequence=41 world_id=00000000-0000-0000-0000-000000000001 "
                "operation_sequence=7 generation=2 position=-206,80,388 durable_receipt=true",
                1,
                (-206, 80, 388),
            )
        )
        with self.assertRaisesRegex(AssertionError, "one receipt and one packet gate release"):
            m3_player_action_durable_commit_evidence([
                line for line in lines
                if not line.startswith((
                    "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ",
                    "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_IDENTITY ",
                ))
            ])
        reordered_gate_release = list(lines)
        gate_release = next(
            line for line in reordered_gate_release
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ")
        )
        reordered_gate_release.remove(gate_release)
        durable_receipt_index = next(
            index for index, line in enumerate(reordered_gate_release)
            if line.startswith("RS_FABRIC_M3_WORLD_DURABLE_RECEIPT ")
        )
        reordered_gate_release.insert(durable_receipt_index, gate_release)
        with self.assertRaisesRegex(AssertionError, "outside its exact receipt order"):
            m3_player_action_durable_commit_evidence(reordered_gate_release)
        gate_armed_after_write = list(lines)
        gate_armed = next(
            line for line in gate_armed_after_write
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED ")
        )
        gate_armed_after_write.remove(gate_armed)
        write_index = next(
            index for index, line in enumerate(gate_armed_after_write)
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED ")
        )
        gate_armed_after_write.insert(write_index + 1, gate_armed)
        with self.assertRaisesRegex(AssertionError, "armed after its world write"):
            m3_player_action_durable_commit_evidence(gate_armed_after_write)
        self.assertEqual(
            (41, 1, "a" * 64),
            m3_player_action_durable_commit_evidence([line + "\r\n" for line in lines]),
        )
        minecraft_stdout_lines = [
            "[07:11:08] [Server thread/INFO] (Minecraft) [STDOUT]: " + line
            for line in lines
        ]
        self.assertEqual(
            (41, 1, "a" * 64),
            m3_player_action_durable_commit_evidence(minecraft_stdout_lines),
        )
        rust_mutation_lines = list(lines)
        rust_mutation_lines.insert(
            1,
            "RS_FABRIC_M3_RUST_WORLD_BLOCK_MUTATION_PREPARED sequence=41 revision=1 "
            "operation_sequence=7 idempotency_key=00000000-0000-0000-0000-000000000003 "
            "generation=1 player_uuid=00000000-0000-0000-0000-000000000004 "
            "dimension=minecraft:overworld position=-206,80,388 before=minecraft:glass "
            "intermediate_after=minecraft:air intermediate_state_id=0 "
            "after=minecraft:air after_state_id=0 writer=vanilla-setter-adapter",
        )
        rust_mutation_lines.insert(
            3,
            "RS_FABRIC_M3_RUST_WORLD_MUTATION_COMMITTED sequence=41 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 dimension=minecraft:overworld "
            "position=-206,80,388 before=minecraft:glass before_state_id=95 "
            "vanilla_write_after=minecraft:air vanilla_write_state_id=0 "
            "rust_committed_after=minecraft:air rust_committed_state_id=0 revision=1 "
            "projection_pending=true authority=rust",
        )
        rust_mutation_lines.insert(
            4,
            "RS_FABRIC_M3_RUST_WORLD_BLOCK_WRITE_AUTHORIZED sequence=41 "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 dimension=minecraft:overworld "
            "position=-206,80,388 before=minecraft:glass state_id=95 "
            "after=minecraft:air state_id=0 one_shot=true",
        )
        rust_mutation_lines.insert(
            6,
            "RS_FABRIC_M3_RUST_WORLD_MUTATION_PROJECTED "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 sequence=41 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 dimension=minecraft:overworld "
            "position=BlockPos{x=-206, y=80, z=388} phase=vanilla_break "
            "after=minecraft:air after_state_id=0 projection_adapter=true setter_body_count=1 physical_writer=java",
        )
        self.assertEqual(
            (41, 1, "a" * 64),
            m3_player_action_durable_commit_evidence(
                rust_mutation_lines,
                rust_mutation_required=True,
            ),
        )
        self.assertEqual(
            "minecraft:air",
            m3_rust_world_projection_evidence(
                rust_mutation_lines,
                [("vanilla_break", "minecraft:air", 0)],
            )[0]["after"],
        )
        projection_before_commit = list(rust_mutation_lines)
        commit_index = next(
            index for index, line in enumerate(projection_before_commit)
            if line.startswith("RS_FABRIC_M3_RUST_WORLD_MUTATION_COMMITTED ")
        )
        projection_index = next(
            index for index, line in enumerate(projection_before_commit)
            if line.startswith("RS_FABRIC_M3_RUST_WORLD_MUTATION_PROJECTED ")
        )
        projection_line = projection_before_commit.pop(projection_index)
        projection_before_commit.insert(commit_index, projection_line)
        with self.assertRaisesRegex(AssertionError, "projection preceded"):
            m3_rust_world_projection_evidence(
                projection_before_commit,
                [("vanilla_break", "minecraft:air", 0)],
            )
        second_lines = []
        replacements = (
            ("sequence=41 ", "sequence=42 "),
            ("revision=1", "revision=2"),
            ("operation_sequence=7", "operation_sequence=8"),
            ("idempotency_key=00000000-0000-0000-0000-000000000003",
             "idempotency_key=00000000-0000-0000-0000-000000000006"),
            ("action_idempotency_key=00000000-0000-0000-0000-000000000003",
             "action_idempotency_key=00000000-0000-0000-0000-000000000006"),
            ("tick_idempotency_key=00000000-0000-0000-0000-000000000005",
             "tick_idempotency_key=00000000-0000-0000-0000-000000000007"),
            ("position=-206,80,388", "position=-205,80,388"),
            ("BlockPos{x=-206, y=80, z=388}", "BlockPos{x=-205, y=80, z=388}"),
            ("digest=" + "a" * 64, "digest=" + "b" * 64),
        )
        for line in rust_mutation_lines:
            for old, new in replacements:
                line = line.replace(old, new)
            second_lines.append(line)
        primary_start = (
            "RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=1 "
            "action=START_DESTROY_BLOCK sequence=10 position=BlockPos{x=-206, y=80, z=388} "
            "block=minecraft:glass state_id=95 exact_handler=true players=1"
        )
        secondary_start = (
            "RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=1 "
            "action=START_DESTROY_BLOCK sequence=13 position=BlockPos{x=-205, y=80, z=388} "
            "block=minecraft:glass state_id=95 exact_handler=true players=1"
        )
        sequence_lines = [primary_start] + rust_mutation_lines + [secondary_start] + second_lines
        expected_sequence = (
            (41, 1, "a" * 64, (-206, 80, 388)),
            (42, 2, "b" * 64, (-205, 80, 388)),
        )
        self.assertEqual(
            expected_sequence,
            m3_player_action_durable_commit_sequence_evidence(
                sequence_lines,
                ((-206, 80, 388), (-205, 80, 388)),
            ),
        )
        session_alpha_uuid = "00000000-0000-0000-0000-000000000011"
        session_beta_uuid = "00000000-0000-0000-0000-000000000022"
        session_primary_start = (
            "RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=1 "
            f"uuid={session_alpha_uuid} action=START_DESTROY_BLOCK sequence=10 "
            "position=BlockPos{x=-206, y=80, z=388} block=minecraft:glass "
            "state_id=95 exact_handler=true players=1"
        )
        session_primary_stop = session_primary_start.replace(
            "action=START_DESTROY_BLOCK sequence=10",
            "action=STOP_DESTROY_BLOCK sequence=11",
        )
        session_secondary_start = (
            "RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=2 "
            f"uuid={session_beta_uuid} action=START_DESTROY_BLOCK sequence=1 "
            "position=BlockPos{x=-205, y=80, z=388} block=minecraft:glass "
            "state_id=95 exact_handler=true players=1"
        )
        session_secondary_stop = session_secondary_start.replace(
            "action=START_DESTROY_BLOCK sequence=1",
            "action=STOP_DESTROY_BLOCK sequence=2",
        )
        session_second_lines = [line.replace("operation_sequence=8", "operation_sequence=1") for line in second_lines]
        two_session_lines = [
            session_primary_start,
            session_primary_stop,
            *rust_mutation_lines,
            "RS_FABRIC_M3_PLAYER_ACTION_SESSION_GENERATION_ADVANCED "
            f"previous_generation=1 generation=2 serialized=true exact_player_uuid={session_beta_uuid}",
            session_secondary_start,
            session_secondary_stop,
            *session_second_lines,
        ]
        self.assertEqual(
            expected_sequence,
            m3_player_action_durable_commit_sequence_evidence(
                two_session_lines,
                ((-206, 80, 388), (-205, 80, 388)),
                expected_generations=(1, 2),
            ),
        )
        concurrent_session_lines = [
            line.replace("exact_handler=true players=1", "exact_handler=true players=2")
            if line.startswith("RS_FABRIC_M3_JAVA_PLAYER_ACTION ")
            else line
            for line in two_session_lines
        ]
        self.assertEqual(
            expected_sequence,
            m3_player_action_durable_commit_sequence_evidence(
                concurrent_session_lines,
                ((-206, 80, 388), (-205, 80, 388)),
                expected_generations=(1, 2),
                expected_active_player_counts=(2, 2),
            ),
        )
        cancelled_operation_key = "00000000-0000-0000-0000-000000000099"
        cancelled_start = (
            "RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=2 "
            f"uuid={session_beta_uuid} action=START_DESTROY_BLOCK sequence=10 "
            "position=BlockPos{x=-205, y=80, z=388} block=minecraft:glass "
            "state_id=95 exact_handler=true players=2"
        )
        committed_start = session_secondary_start.replace(
            "sequence=1", "sequence=12"
        ).replace("players=1", "players=2")
        committed_stop = session_secondary_stop.replace(
            "sequence=2", "sequence=13"
        ).replace("players=1", "players=2")
        canceled_action_markers = (
            "RS_FABRIC_M3_ACTION_ABORT_ENQUEUED_AWAITING_JAVA_CONSUMPTION generation=2 "
            f"operation_sequence=7 idempotency_key={cancelled_operation_key}",
            "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 operation_sequence=7 "
            f"idempotency_key={cancelled_operation_key} generation=2 uuid={session_beta_uuid} "
            "phase=start packet_sequence=10 position=BlockPos{x=-205, y=80, z=388} "
            "expected=minecraft:glass vanilla_handler=true",
            cancelled_start,
            "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 operation_sequence=7 "
            f"idempotency_key={cancelled_operation_key} generation=2 uuid={session_beta_uuid} "
            "phase=abort packet_sequence=11 position=BlockPos{x=-205, y=80, z=388} "
            "expected=minecraft:glass vanilla_handler=true",
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED generation=2 "
            f"uuid={session_beta_uuid} operation_sequence=7 idempotency_key={cancelled_operation_key} "
            "position=BlockPos{x=-205, y=80, z=388}",
            "RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA generation=2 operation_sequence=7 "
            f"idempotency_key={cancelled_operation_key}",
            "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 operation_sequence=1 "
            "idempotency_key=00000000-0000-0000-0000-000000000006 generation=2 "
            f"uuid={session_beta_uuid} phase=start packet_sequence=12 "
            "position=BlockPos{x=-205, y=80, z=388} expected=minecraft:glass vanilla_handler=true",
            committed_start,
        )
        committed_stop_authorization = (
            "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 operation_sequence=1 "
            "idempotency_key=00000000-0000-0000-0000-000000000006 generation=2 "
            f"uuid={session_beta_uuid} phase=stop packet_sequence=13 "
            "position=BlockPos{x=-205, y=80, z=388} expected=minecraft:glass vanilla_handler=true"
        )
        concurrent_secondary_start = session_secondary_start.replace("players=1", "players=2")
        concurrent_secondary_stop = session_secondary_stop.replace("players=1", "players=2")
        acknowledged_abort_lines = []
        for line in concurrent_session_lines:
            if line == concurrent_secondary_start:
                acknowledged_abort_lines.extend(canceled_action_markers)
            elif line == concurrent_secondary_stop:
                acknowledged_abort_lines.extend((committed_stop_authorization, committed_stop))
            else:
                acknowledged_abort_lines.append(line)
        self.assertEqual(
            expected_sequence,
            m3_player_action_durable_commit_sequence_evidence(
                acknowledged_abort_lines,
                ((-206, 80, 388), (-205, 80, 388)),
                expected_generations=(1, 2),
                expected_active_player_counts=(2, 2),
            ),
        )
        with self.assertRaisesRegex(AssertionError, "one exact vanilla-handler packet"):
            m3_player_action_durable_commit_sequence_evidence(
                [
                    line
                    for line in acknowledged_abort_lines
                    if not line.startswith("RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA ")
                ],
                ((-206, 80, 388), (-205, 80, 388)),
                expected_generations=(1, 2),
                expected_active_player_counts=(2, 2),
            )
        with self.assertRaisesRegex(AssertionError, "one exact vanilla-handler packet"):
            m3_player_action_durable_commit_sequence_evidence(
                two_session_lines,
                ((-206, 80, 388), (-205, 80, 388)),
                expected_generations=(1, 2),
                expected_active_player_counts=(2, 2),
            )
        wrong_generation_stop = [
            line.replace(session_beta_uuid, session_alpha_uuid)
            if line == session_secondary_stop
            else line
            for line in two_session_lines
        ]
        with self.assertRaisesRegex(AssertionError, "START and STOP changed player identity"):
            m3_player_action_durable_commit_sequence_evidence(
                wrong_generation_stop,
                ((-206, 80, 388), (-205, 80, 388)),
                expected_generations=(1, 2),
            )
        reordered_sequence_lines = list(sequence_lines)
        reordered_sequence_lines.remove(secondary_start)
        first_durable_receipt = next(
            index
            for index, line in enumerate(reordered_sequence_lines)
            if line.startswith("RS_FABRIC_M3_WORLD_DURABLE_RECEIPT ")
            and "position=-206,80,388 " in line
        )
        reordered_sequence_lines.insert(first_durable_receipt, secondary_start)
        with self.assertRaisesRegex(AssertionError, "receipt must precede the next target START"):
            m3_player_action_durable_commit_sequence_evidence(
                reordered_sequence_lines,
                ((-206, 80, 388), (-205, 80, 388)),
            )
        start_before_gate_release = list(sequence_lines)
        start_before_gate_release.remove(secondary_start)
        first_gate_release = next(
            index for index, line in enumerate(start_before_gate_release)
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ")
            and "tick_sequence=41 " in line
        )
        start_before_gate_release.insert(first_gate_release, secondary_start)
        with self.assertRaisesRegex(AssertionError, "packet gate must release before the next target START"):
            m3_player_action_durable_commit_sequence_evidence(
                start_before_gate_release,
                ((-206, 80, 388), (-205, 80, 388)),
            )
        with self.assertRaisesRegex(AssertionError, "strictly ordered"):
            m3_player_action_durable_commit_sequence_evidence(
                sequence_lines,
                ((-205, 80, 388), (-206, 80, 388)),
            )
        second_stage = next(
            line for line in second_lines
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED ")
        )
        with self.assertRaisesRegex(AssertionError, "one exact staged receipt"):
            m3_player_action_durable_commit_sequence_evidence(
                sequence_lines + [second_stage],
                ((-206, 80, 388), (-205, 80, 388)),
            )
        missing_second_receipt = [
            line for line in sequence_lines
            if not (
                line.startswith("RS_FABRIC_M3_WORLD_DURABLE_RECEIPT ")
                and "position=-205,80,388" in line
            )
        ]
        with self.assertRaisesRegex(AssertionError, "one receipt and one packet gate release"):
            m3_player_action_durable_commit_sequence_evidence(
                missing_second_receipt,
                ((-206, 80, 388), (-205, 80, 388)),
            )
        with self.assertRaisesRegex(AssertionError, "one Rust-computed block transition"):
            m3_player_action_durable_commit_evidence(
                [
                    line
                    for line in rust_mutation_lines
                    if not line.startswith("RS_FABRIC_M3_RUST_WORLD_BLOCK_MUTATION_PREPARED ")
                ],
                rust_mutation_required=True,
            )
        mismatched_rust_write = list(rust_mutation_lines)
        rust_write_index = next(
            index
            for index, line in enumerate(mismatched_rust_write)
            if line.startswith("RS_FABRIC_M3_RUST_WORLD_BLOCK_WRITE_AUTHORIZED ")
        )
        mismatched_rust_write[rust_write_index] = mismatched_rust_write[rust_write_index].replace(
            "world_id=00000000-0000-0000-0000-000000000001",
            "world_id=00000000-0000-0000-0000-000000000009",
        )
        with self.assertRaisesRegex(AssertionError, "detached from the committed action"):
            m3_player_action_durable_commit_evidence(
                mismatched_rust_write,
                rust_mutation_required=True,
            )
        duplicate_receipt = next(
            line for line in lines if line.startswith("RS_FABRIC_M3_WORLD_DURABLE_RECEIPT ")
        )
        duplicate = lines + [duplicate_receipt]
        with self.assertRaisesRegex(AssertionError, "one receipt and one packet gate release"):
            m3_player_action_durable_commit_evidence(duplicate)

        without_reservation = [
            line
            for line in lines
            if not line.startswith("RS_FABRIC_M3_PLAYER_ACTION_WORLD_COMMIT_BEGUN ")
        ]
        with self.assertRaisesRegex(AssertionError, "one exact Rust revision reservation"):
            m3_player_action_durable_commit_evidence(without_reservation)
        for old, new in (
            ("revision=1", "revision=2"),
            ("operation_sequence=7", "operation_sequence=8"),
            ("generation=1", "generation=2"),
            ("player_uuid=00000000-0000-0000-0000-000000000004",
             "player_uuid=00000000-0000-0000-0000-000000000006"),
            ("position=-206,80,388", "position=-205,80,388"),
        ):
            mismatched_reservation = list(lines)
            mismatched_reservation[0] = mismatched_reservation[0].replace(old, new, 1)
            with self.subTest(reservation_field=old), self.assertRaisesRegex(
                AssertionError, "detached from"
            ):
                m3_player_action_durable_commit_evidence(mismatched_reservation)
        reservation_out_of_order = list(lines[1:]) + [lines[0]]
        with self.assertRaisesRegex(AssertionError, "out of order"):
            m3_player_action_durable_commit_evidence(reservation_out_of_order)

        gold_lines = []
        for line in lines:
            if line.startswith((
                "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_INTENT_PERSISTED ",
                "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED ",
                "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT ",
            )):
                line = line.replace(
                    "after=minecraft:air after_state_id=0",
                    "after=minecraft:gold_block after_state_id=2091",
                )
            elif line.startswith("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "):
                line = line.replace(
                    "result=minecraft:air state_id=0",
                    "result=minecraft:gold_block state_id=2091",
                )
            elif line.startswith("RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED "):
                line = line.replace(
                    "position=BlockPos{x=-206, y=80, z=388} before=",
                    "position=BlockPos{x=-206, y=80, z=388} phase=vanilla_break before=",
                )
            gold_lines.append(line)
        callback_write = (
            "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=1 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 dimension=minecraft:overworld "
            "position=BlockPos{x=-206, y=80, z=388} phase=fabric_callback before=minecraft:air "
            "before_state_id=0 after=minecraft:gold_block after_state_id=2091 single_use=true "
            "callback=PlayerBlockBreakEvents.AFTER physical_writer=vanilla-server-world "
            "wal_forced_before_write=true"
        )
        rust_prepared = (
            "RS_FABRIC_M3_RUST_WORLD_BLOCK_MUTATION_PREPARED sequence=41 revision=1 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 generation=1 "
            "player_uuid=00000000-0000-0000-0000-000000000004 dimension=minecraft:overworld "
            "position=-206,80,388 before=minecraft:glass intermediate_after=minecraft:air "
            "intermediate_state_id=0 after=minecraft:gold_block after_state_id=2091 "
            "writer=vanilla-setter-plus-fabric-callback"
        )
        rust_vanilla = (
            "RS_FABRIC_M3_RUST_WORLD_BLOCK_WRITE_AUTHORIZED sequence=41 "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 dimension=minecraft:overworld "
            "position=-206,80,388 before=minecraft:glass state_id=95 after=minecraft:air state_id=0 one_shot=true"
        )
        rust_commit = (
            "RS_FABRIC_M3_RUST_WORLD_MUTATION_COMMITTED sequence=41 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 dimension=minecraft:overworld "
            "position=-206,80,388 before=minecraft:glass before_state_id=95 "
            "vanilla_write_after=minecraft:air vanilla_write_state_id=0 "
            "rust_committed_after=minecraft:gold_block rust_committed_state_id=2091 revision=1 "
            "projection_pending=true authority=rust"
        )
        vanilla_projection = (
            "RS_FABRIC_M3_RUST_WORLD_MUTATION_PROJECTED "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 sequence=41 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 dimension=minecraft:overworld "
            "position=BlockPos{x=-206, y=80, z=388} phase=vanilla_break "
            "after=minecraft:air after_state_id=0 projection_adapter=true setter_body_count=1 physical_writer=java"
        )
        callback_projection = (
            "RS_FABRIC_M3_RUST_WORLD_MUTATION_PROJECTED "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 sequence=41 operation_sequence=7 "
            "idempotency_key=00000000-0000-0000-0000-000000000003 dimension=minecraft:overworld "
            "position=BlockPos{x=-206, y=80, z=388} phase=fabric_callback "
            "after=minecraft:gold_block after_state_id=2091 projection_adapter=true "
            "setter_body_count=1 physical_writer=java"
        )
        rust_callback = (
            "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED sequence=41 "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 dimension=minecraft:overworld "
            "position=-206,80,388 callback=rsfabric:player-block-break-after "
            "before=minecraft:air state_id=0 after=minecraft:gold_block state_id=2091 one_shot=true"
        )
        java_callback = (
            "RS_FABRIC_M3_RUST_WORLD_CALLBACK_WRITE_AUTHORIZED sequence=41 "
            "world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 dimension=minecraft:overworld "
            "position=BlockPos{x=-206, y=80, z=388} callback=rsfabric:player-block-break-after "
            "before=minecraft:air state_id=0 after=minecraft:gold_block state_id=2091 one_shot=true"
        )
        intent_index = next(
            index
            for index, line in enumerate(gold_lines)
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_DURABLE_INTENT_PERSISTED ")
        )
        gold_lines.insert(intent_index, rust_prepared)
        vanilla_index = next(
            index
            for index, line in enumerate(gold_lines)
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED ")
            and "phase=vanilla_break " in line
        )
        gold_lines.insert(vanilla_index, rust_commit)
        gold_lines.insert(vanilla_index + 1, rust_vanilla)
        vanilla_write_index = next(
            index for index, line in enumerate(gold_lines)
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED ")
            and "phase=vanilla_break " in line
        )
        gold_lines.insert(vanilla_write_index + 1, vanilla_projection)
        committed_index = next(
            index
            for index, line in enumerate(gold_lines)
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
        )
        gold_lines[committed_index:committed_index] = [
            rust_callback,
            java_callback,
            callback_write,
            callback_projection,
        ]
        self.assertEqual(
            (41, 1, "a" * 64),
            m3_player_action_durable_commit_evidence(
                gold_lines,
                expected_result_block="minecraft:gold_block",
            ),
        )
        callback_failure_lines = [
            line for line in gold_lines
            if not line.startswith((
                "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
                "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED ",
                "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ACCEPTED ",
                "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED ",
                "RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED ",
                "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT ",
                "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED ",
                "RS_FABRIC_M3_REGION_WRITE_FORCED ",
                "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ",
            ))
        ]
        callback_failure_lines.append(
            "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_FAILURE_INJECTED operation_sequence=7 "
            "tick_sequence=54 dimension=minecraft:overworld position=-206,80,388 "
            "boundary=World.setBlockState.head live_mutation=absent callback=true "
            "before=minecraft:air before_state_id=0 after=minecraft:gold_block after_state_id=2091 "
            "reported_result=false wal_forced=true shutdown_chunk_batch_dirty_probe=true"
        )
        callback_failure_identity = m3_player_action_fabric_callback_write_failure_evidence(
            callback_failure_lines
        )
        self.assertEqual(41, callback_failure_identity["sequence"])
        self.assertEqual(1, callback_failure_identity["revision"])
        self.assertEqual(7, callback_failure_identity["operation_sequence"])
        self.assertEqual(1, callback_failure_identity["generation"])
        self.assertEqual("00000000-0000-0000-0000-000000000004", callback_failure_identity["player_uuid"])
        self.assertEqual("00000000-0000-0000-0000-000000000001", callback_failure_identity["world_id"])
        self.assertEqual("00000000-0000-0000-0000-000000000002", callback_failure_identity["epoch"])
        self.assertEqual((-206, 80, 388), callback_failure_identity["position"])
        self.assertEqual(95, callback_failure_identity["before_state_id"])
        self.assertEqual(2091, callback_failure_identity["after_state_id"])
        self.assertEqual("a" * 64, callback_failure_identity["digest"])
        mismatched_callback_failure = [
            line.replace("sequence=41", "sequence=42")
            if line.startswith("RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED ")
            else line
            for line in callback_failure_lines
        ]
        with self.assertRaisesRegex(AssertionError, "detached from its exact forced Gold action"):
            m3_player_action_fabric_callback_write_failure_evidence(mismatched_callback_failure)
        callback_region_crash = [
            line for line in gold_lines
            if not line.startswith((
                "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT ",
                "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED ",
                "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED ",
                "RS_FABRIC_M3_REGION_WRITE_FORCED ",
                "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ",
            ))
        ]
        callback_region_crash.extend((
            "RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT "
            "block=minecraft:gold_block state_id=2091",
            "RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_WAITING acknowledged_ticks=1 required_ticks=2",
            "RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_READY acknowledged_ticks=350 required_ticks=2",
            "RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision=1 chunk_x=-13 chunk_z=24 "
            "file_force=true directory_force=true digest=" + "a" * 64,
            "RS_FABRIC_M3_REGION_WRITE_FORCED revision=1 chunk_x=-13 chunk_z=24 "
            "file_force=true directory_force=true digest=" + "a" * 64,
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=-13 chunk_z=24 "
            "storage_worker_batch_future_completed=true region_file_force=true "
            "region_directory_force=true region_readback=true region_durability_worker=true "
            "final_storage_worker_batch_future_completed=true server_thread_wait=false",
            "RS_FABRIC_M3_REGION_WRITE_CRASH_HALT exit=76 region_write_complete=true "
            "region_file_force=true region_directory_force=true participant_commit_recorded=false "
            "chunk_x=-13 chunk_z=24",
        ))
        self.assertEqual(
            (41, 1, "a" * 64, (-206, 80, 388), 2091),
            m3_player_action_durable_crash_evidence(
                callback_region_crash,
                "callback-region-write-crash",
                76,
            ),
        )
        setter_return_halt = (
            "RS_FABRIC_M3_FABRIC_CALLBACK_AFTER_WRITE_CRASH_HALT exit=84 tick_sequence=54 "
            "operation_sequence=7 world_id=00000000-0000-0000-0000-000000000001 "
            "epoch=00000000-0000-0000-0000-000000000002 dimension=minecraft:overworld "
            "position=-206,80,388 callback=rsfabric:player-block-break-after "
            "before=minecraft:air before_state_id=0 after=minecraft:gold_block after_state_id=2091 "
            "setter_return=true region_file_force=false durable_receipt=false"
        )
        setter_return_lines = [
            line for line in gold_lines
            if not line.startswith((
                "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ",
                "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED ",
                "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT ",
                "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED ",
                "RS_FABRIC_M3_REGION_WRITE_FORCED ",
                "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ",
            ))
        ]
        setter_return_lines.append(setter_return_halt)
        expected_setter_return = (
            "00000000-0000-0000-0000-000000000001", 41, 1, (-206, 80, 388), 2091, "a" * 64
        )
        self.assertEqual(
            expected_setter_return,
            m3_player_action_fabric_callback_after_write_crash_evidence(setter_return_lines, 84),
        )
        with self.assertRaisesRegex(AssertionError, "callback grants, setter and halt"):
            m3_player_action_fabric_callback_after_write_crash_evidence(
                [line for line in setter_return_lines if line != rust_callback], 84
            )
        wrong_setter_state = [
            line.replace("after_state_id=2091", "after_state_id=2092")
            if line == setter_return_halt else line
            for line in setter_return_lines
        ]
        with self.assertRaisesRegex(AssertionError, "exact Gold mutation"):
            m3_player_action_fabric_callback_after_write_crash_evidence(wrong_setter_state, 84)
        reordered_setter_return = list(setter_return_lines)
        reordered_setter_return.remove(setter_return_halt)
        callback_setter_index = next(
            index for index, line in enumerate(reordered_setter_return)
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED ")
            and "phase=fabric_callback " in line
        )
        reordered_setter_return.insert(callback_setter_index, setter_return_halt)
        with self.assertRaisesRegex(AssertionError, "after exact Gold mutation"):
            m3_player_action_fabric_callback_after_write_crash_evidence(reordered_setter_return, 84)
        receipt_before_halt = [
            *setter_return_lines,
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT forbidden=true",
        ]
        with self.assertRaisesRegex(AssertionError, "before region force"):
            m3_player_action_fabric_callback_after_write_crash_evidence(receipt_before_halt, 84)
        with self.assertRaisesRegex(AssertionError, "exit 84"):
            m3_player_action_fabric_callback_after_write_crash_evidence(setter_return_lines, 76)
        mismatched_reservation = list(gold_lines)
        mismatched_reservation[0] = mismatched_reservation[0].replace("revision=1", "revision=2")
        with self.assertRaisesRegex(AssertionError, "Rust revision reservation"):
            m3_player_action_durable_commit_evidence(
                mismatched_reservation,
                expected_result_block="minecraft:gold_block",
            )
        without_reservation = [
            line for line in gold_lines if not line.startswith("RS_FABRIC_M3_PLAYER_ACTION_WORLD_COMMIT_BEGUN ")
        ]
        with self.assertRaisesRegex(AssertionError, "one exact Rust revision reservation"):
            m3_player_action_durable_commit_evidence(
                without_reservation,
                expected_result_block="minecraft:gold_block",
            )
        with self.assertRaisesRegex(AssertionError, "both writes"):
            m3_player_action_durable_commit_evidence(
                [line for line in gold_lines if line != callback_write],
                expected_result_block="minecraft:gold_block",
            )
        for invalid_lines, reason in (
            (
                [line for line in gold_lines if line != rust_callback],
                "exact Rust and Java grants",
            ),
            (
                [
                    line.replace("callback=rsfabric:player-block-break-after", "callback=modded:forged")
                    if line == rust_callback
                    else line
                    for line in gold_lines
                ],
                "malformed or noncanonical",
            ),
            (
                [
                    line.replace("epoch=00000000-0000-0000-0000-000000000002", "epoch=00000000-0000-0000-0000-000000000009")
                    if line == java_callback
                    else line
                    for line in gold_lines
                ],
                "detached from the exact forced world transaction",
            ),
            (
                [
                    line.replace("after=minecraft:gold_block state_id=2091", "after=minecraft:gold_block state_id=2092")
                    if line == rust_callback
                    else line
                    for line in gold_lines
                ],
                "detached from the exact forced world transaction",
            ),
        ):
            with self.subTest(invalid_callback_evidence=reason), self.assertRaisesRegex(AssertionError, reason):
                m3_player_action_durable_commit_evidence(
                    invalid_lines,
                    expected_result_block="minecraft:gold_block",
                )
        callback_reordered = list(gold_lines)
        callback_reordered.remove(rust_callback)
        callback_write_index = callback_reordered.index(callback_write)
        callback_reordered.insert(callback_write_index + 1, rust_callback)
        with self.assertRaisesRegex(AssertionError, "Vanilla/event order"):
            m3_player_action_durable_commit_evidence(
                callback_reordered,
                expected_result_block="minecraft:gold_block",
            )

    def test_durable_action_reload_restores_exact_rust_revision_before_tick(self):
        manifest = {
            "position": [-206, 80, 388],
            "block": "minecraft:air",
            "state_id": 0,
            "commit_sequence": 41,
            "commit_revision": 1,
            "commit_digest": "a" * 64,
        }
        lines = [
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED "
            "world_id=00000000-0000-0000-0000-000000000001 sequence=41 revision=1 "
            "dimension=minecraft:overworld position=-206,80,388 after=minecraft:air "
            "after_state_id=0 checkpoint_present=true digest=" + "a" * 64,
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_ACCEPTED revision=1",
        ]
        self.assertEqual((41, 1), m3_player_action_durable_baseline_evidence(lines, manifest))
        self.assertEqual(
            (41, 1),
            m3_player_action_durable_baseline_evidence([line + "\n" for line in lines], manifest),
        )
        with self.assertRaisesRegex(AssertionError, "before ticking"):
            m3_player_action_durable_baseline_evidence(lines[:1], manifest)
        with self.assertRaisesRegex(AssertionError, "already-reconciled baseline"):
            m3_player_action_durable_baseline_evidence(
                lines + [
                    "RS_FABRIC_M3_WORLD_DURABILITY_DEFERRED revision=1 "
                    "reason=matching-file-force-proof-missing"
                ],
                manifest,
            )

    def test_durable_action_reload_keeps_java_owned_revision_without_restoring_rust_cells(self):
        manifest = {
            "position": [52, 74, 43],
            "cross_target_position": [52, 74, 44],
            "block": "minecraft:air",
            "state_id": 0,
            "commit_sequence": 397,
            "commit_revision": 2,
            "commit_digest": "b" * 64,
        }
        lines = [
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_ACCEPTED revision=2",
            "RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED "
            "world_id=00000000-0000-0000-0000-000000000002 sequence=397 revision=2 "
            "dimension=minecraft:overworld position=52,74,44 after=minecraft:air after_state_id=0 "
            "checkpoint_present=false baseline_route=java-owner-revision digest=" + "b" * 64,
            "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=2 "
            "revision_baseline_restored=true rust_cells_restored=false "
            "rust_map_invalidated=true live_receipt_match_required=false",
        ]
        self.assertEqual(
            (397, 2),
            m3_player_action_durable_baseline_evidence(
                lines, manifest, expected_authority_owner="java"
            ),
        )
        self.assertEqual(
            {
                "world_id": "00000000-0000-0000-0000-000000000002",
                "sequence": 397,
                "revision": 2,
                "dimension": "minecraft:overworld",
                "position": (52, 74, 44),
                "after_block_id": "minecraft:air",
                "after_state_id": 0,
                "baseline_route": "java-owner-revision",
                "digest": "b" * 64,
            },
            m3_java_owner_world_commit_baseline_evidence(
                lines, manifest, expected_route="java-owner-revision"
            ),
        )
        marker_restart_manifest = {
            "world_id": "00000000-0000-0000-0000-000000000002",
            "sequence": 240,
            "revision": 240,
            "dimension": "minecraft:overworld",
            "position": [-16, 80, -48],
            "after_block_id": "minecraft:iron_block",
            "after_state_id": 2092,
        }
        marker_restart_lines = [
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_ACCEPTED revision=240",
            "RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED "
            "world_id=00000000-0000-0000-0000-000000000002 sequence=240 revision=240 "
            "dimension=minecraft:overworld position=-16,80,-48 after=minecraft:iron_block "
            "after_state_id=2092 checkpoint_present=false baseline_route=rust-world-commit "
            "digest=" + "c" * 64,
            "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=240 "
            "revision_baseline_restored=true rust_cells_restored=false "
            "rust_map_invalidated=true live_receipt_match_required=false",
        ]
        self.assertEqual(
            "rust-world-commit",
            m3_java_owner_world_commit_baseline_evidence(
                marker_restart_lines,
                marker_restart_manifest,
                expected_route="rust-world-commit",
            )["baseline_route"],
        )
        self.assertEqual(
            "rust-world-commit",
            m3_java_owner_world_commit_baseline_evidence(
                "\n".join(marker_restart_lines),
                marker_restart_manifest,
                expected_route="rust-world-commit",
            )["baseline_route"],
        )
        with self.assertRaisesRegex(AssertionError, "selected route"):
            m3_java_owner_world_commit_baseline_evidence(
                marker_restart_lines,
                marker_restart_manifest,
                expected_route="java-owner-revision",
            )
        wrong_route = list(lines)
        wrong_route[1] = wrong_route[1].replace(
            "baseline_route=java-owner-revision", "baseline_route=rust-world-commit"
        )
        with self.assertRaisesRegex(AssertionError, "without restoring or quarantining Rust cells"):
            m3_player_action_durable_baseline_evidence(
                wrong_route, manifest, expected_authority_owner="java"
            )
        with self.assertRaisesRegex(AssertionError, "without restoring or quarantining Rust cells"):
            m3_player_action_durable_baseline_evidence(
                lines
                + [
                    "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED "
                    "revision=2 cells=2 bytes=209 complete=true"
                ],
                manifest,
                expected_authority_owner="java",
            )
        with self.assertRaisesRegex(AssertionError, "without restoring or quarantining Rust cells"):
            m3_player_action_durable_baseline_evidence(
                [
                    "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_ACCEPTED revision=1",
                    lines[1],
                ],
                manifest,
                expected_authority_owner="java",
            )

    def test_durable_fabric_reload_restores_exact_gold_revision_before_tick(self):
        manifest = {
            "position": [-206, 80, 388],
            "block": "minecraft:gold_block",
            "state_id": 2091,
            "commit_sequence": 41,
            "commit_revision": 1,
            "commit_digest": "a" * 64,
        }
        lines = [
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED "
            "world_id=00000000-0000-0000-0000-000000000001 sequence=41 revision=1 "
            "dimension=minecraft:overworld position=-206,80,388 after=minecraft:gold_block "
            "after_state_id=2091 checkpoint_present=true digest=" + "a" * 64,
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_ACCEPTED revision=1",
        ]
        self.assertEqual((41, 1), m3_player_action_durable_baseline_evidence(lines, manifest))

    def test_action_persistence_manifest_reader_rejects_duplicate_keys_and_symlinks(self):
        manifest = {
            "schema": 2,
            "position": [-206, 80, 388],
            "block": "minecraft:air",
            "state_id": 0,
            "world_identity_sha256": "a" * 64,
            "region_file": "r.-1.0.mca",
            "region_sha256": "b" * 64,
            "region_chunk_sha256": "d" * 64,
            "player_uuid": "00000000-0000-0000-0000-000000000001",
            "playerdata_file": "00000000-0000-0000-0000-000000000001.dat",
            "playerdata_sha256": "c" * 64,
        }
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            path = root / "manifest.json"
            path.write_text(
                json.dumps(manifest).replace('"schema": 2,', '"schema": 2, "schema": 2,'),
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "duplicate key"):
                read_m3_player_action_persistence_manifest(path)

            path.write_text(json.dumps(manifest), encoding="utf-8")
            self.assertEqual(manifest, read_m3_player_action_persistence_manifest(path))
            baseline_manifest = dict(manifest, block="minecraft:glass", state_id=95)
            path.write_text(json.dumps(baseline_manifest), encoding="utf-8")
            self.assertEqual(
                baseline_manifest,
                read_m3_player_action_persistence_manifest(path, expected_block="minecraft:glass"),
            )
            if hasattr(os, "O_NOFOLLOW"):
                link = root / "manifest-link.json"
                link.symlink_to(path)
                with self.assertRaises(OSError):
                    read_m3_player_action_persistence_manifest(link)
            if hasattr(os, "mkfifo") and hasattr(os, "O_NONBLOCK"):
                fifo = root / "manifest-fifo.json"
                os.mkfifo(fifo)
                with self.assertRaisesRegex(ValueError, "bounded regular file"):
                    read_m3_player_action_persistence_manifest(fifo)

    def test_action_persistence_java_evidence_binds_exact_phase_player_and_block(self):
        player_uuid = "00000000-0000-0000-0000-000000000001"
        prepare = (
            "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_PREPARED "
            "position=BlockPos{x=-206, y=80, z=388} block=minecraft:glass state_id=95 "
            f"loaded=true write=true exact_player=true player_uuid={player_uuid}"
        )
        seed = (
            "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_VERIFIED "
            "position=BlockPos{x=-206, y=80, z=388} block=minecraft:glass state_id=95 "
            f"loaded=true write=false view_match=true exact_player=true player_uuid={player_uuid}"
        )
        reload = (
            "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
            "position=BlockPos{x=-206, y=80, z=388} block=minecraft:air state_id=0 "
            f"loaded=true write=false view_match=true exact_player=true player_uuid={player_uuid}"
        )
        durable_reload = (
            "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
            "position=BlockPos{x=-206, y=80, z=388} block=minecraft:air state_id=0 "
            f"loaded=true write=false view_match=false exact_player=true player_uuid={player_uuid}"
        )
        self.assertEqual(((-206, 80, 388), 95, player_uuid),
                         m3_player_action_persistence_java_evidence([prepare], "prepare"))
        self.assertEqual(((-206, 80, 388), 95, player_uuid),
                         m3_player_action_persistence_java_evidence([seed], "seed"))
        self.assertEqual(((-206, 80, 388), 0, player_uuid),
                         m3_player_action_persistence_java_evidence([reload], "reload"))
        self.assertEqual(
            ((-206, 80, 388), 0, player_uuid),
            m3_player_action_persistence_java_evidence(
                [durable_reload], "reload", expected_result_block="minecraft:air"
            ),
        )
        with self.assertRaisesRegex(AssertionError, "malformed"):
            m3_player_action_persistence_java_evidence(
                [durable_reload.replace("block=minecraft:air state_id=0", "block=minecraft:gold_block state_id=41")],
                "reload",
                expected_result_block="minecraft:gold_block",
            )
        with self.assertRaisesRegex(AssertionError, "requires one exact"):
            m3_player_action_persistence_java_evidence([seed, seed], "seed")
        with self.assertRaisesRegex(AssertionError, "malformed"):
            m3_player_action_persistence_java_evidence([seed.replace("write=false", "write=true")], "seed")
        with self.assertRaisesRegex(AssertionError, "malformed"):
            m3_player_action_persistence_java_evidence([reload.replace("write=false", "write=true")], "reload")

    def test_action_persistence_requires_the_exact_mca_chunk_location_entry(self):
        position = (137, 80, -28)
        same_region_sibling = (position[0] + 16, position[1], position[2])
        header = bytearray(8192)
        entry = ((((position[0] >> 4) & 31) + ((position[2] >> 4) & 31) * 32) * 4)
        sibling_entry = (
            (((same_region_sibling[0] >> 4) & 31) + ((same_region_sibling[2] >> 4) & 31) * 32) * 4
        )
        header[entry : entry + 4] = (2).to_bytes(3, "big") + bytes((1,))
        header[sibling_entry : sibling_entry + 4] = (3).to_bytes(3, "big") + bytes((1,))
        with tempfile.TemporaryDirectory() as temporary_directory:
            region_file = Path(temporary_directory) / "r.0.-1.mca"

            def record_sector(record):
                return len(record).to_bytes(4, "big") + record + bytes(4092 - len(record))

            target_record = b"\x02first-target-chunk"
            sibling_record = b"\x02first-sibling-chunk"
            region_file.write_bytes(
                header + record_sector(target_record) + record_sector(sibling_record)
            )

            self.assertTrue(m3_region_file_contains_chunk(region_file, position))
            self.assertFalse(m3_region_file_contains_chunk(region_file, (0, 80, 0)))
            target_digest = m3_region_chunk_payload_sha256(region_file, position)
            region_file.write_bytes(
                header + record_sector(target_record) + record_sector(b"\x02updated-sibling")
            )
            self.assertEqual(target_digest, m3_region_chunk_payload_sha256(region_file, position))
            region_file.write_bytes(
                header + record_sector(b"\x02changed-target") + record_sector(b"\x02updated-sibling")
            )
            self.assertNotEqual(target_digest, m3_region_chunk_payload_sha256(region_file, position))
            header[entry : entry + 4] = (255).to_bytes(3, "big") + bytes((1,))
            region_file.write_bytes(
                header + record_sector(target_record) + record_sector(sibling_record)
            )
            self.assertFalse(m3_region_file_contains_chunk(region_file, position))

    def test_action_persistence_accepts_a_complete_last_record_without_sector_padding(self):
        position = (-654, 66, -231)
        header = bytearray(8192)
        entry = (((position[0] >> 4) & 31) + (((position[2] >> 4) & 31) * 32)) * 4
        header[entry : entry + 4] = (2).to_bytes(3, "big") + bytes((2,))
        record = b"\x02" + b"x" * 5000
        with tempfile.TemporaryDirectory() as temporary_directory:
            region_file = Path(temporary_directory) / "r.-2.-1.mca"
            region_file.write_bytes(header + len(record).to_bytes(4, "big") + record)

            self.assertLess(region_file.stat().st_size, (2 + 2) * 4096)
            self.assertTrue(m3_region_file_contains_chunk(region_file, position))
            digest = m3_region_chunk_payload_sha256(region_file, position)
            self.assertEqual(hashlib.sha256(record).hexdigest(), digest)

            region_file.write_bytes(region_file.read_bytes()[:-1])
            self.assertFalse(m3_region_file_contains_chunk(region_file, position))
            with self.assertRaisesRegex(ValueError, "chunk length is invalid"):
                m3_region_chunk_payload_sha256(region_file, position)

    def test_action_crash_reads_the_exact_persisted_block_from_chunk_nbt(self):
        position = (2, 96, 3)

        def nbt_string(value):
            encoded = value.encode("ascii")
            return len(encoded).to_bytes(2, "big") + encoded

        def named_tag(tag_id, name, payload):
            return bytes((tag_id,)) + nbt_string(name) + payload

        def compound(tags):
            return b"".join(tags) + b"\x00"

        def chunk_nbt(target_palette_index, inhabited_time, last_update, neighbor_palette_index):
            packed = bytearray(256 * 8)
            values_per_long = 16

            def set_block(block_x, palette_index):
                block_index = (
                    ((position[1] & 15) << 8)
                    | ((position[2] & 15) << 4)
                    | (block_x & 15)
                )
                long_index = block_index // values_per_long
                shift = (block_index % values_per_long) * 4
                current = int.from_bytes(packed[long_index * 8 : long_index * 8 + 8], "big")
                current = (current & ~(0xF << shift)) | (palette_index << shift)
                packed[long_index * 8 : long_index * 8 + 8] = current.to_bytes(8, "big")

            set_block(position[0], target_palette_index)
            set_block(position[0] + 1, neighbor_palette_index)
            palette = named_tag(
                9,
                "palette",
                b"\x0a" + (2).to_bytes(4, "big", signed=True)
                + compound((named_tag(8, "Name", nbt_string("minecraft:glass")),))
                + compound((named_tag(8, "Name", nbt_string("minecraft:gold_block")),)),
            )
            data = named_tag(12, "data", (len(packed) // 8).to_bytes(4, "big", signed=True) + packed)
            block_states = named_tag(10, "block_states", compound((palette, data)))
            section = compound((named_tag(1, "Y", b"\x06"), block_states))
            sections = named_tag(
                9,
                "sections",
                b"\x0a" + (1).to_bytes(4, "big", signed=True) + section,
            )
            counters = []
            if inhabited_time is not None:
                counters.append(
                    named_tag(4, "InhabitedTime", inhabited_time.to_bytes(8, "big", signed=True))
                )
            if last_update is not None:
                counters.append(named_tag(4, "LastUpdate", last_update.to_bytes(8, "big", signed=True)))
            return b"\x0a" + nbt_string("") + compound((
                *counters,
                named_tag(3, "xPos", (position[0] >> 4).to_bytes(4, "big", signed=True)),
                named_tag(3, "zPos", (position[2] >> 4).to_bytes(4, "big", signed=True)),
                sections,
            ))

        with tempfile.TemporaryDirectory() as temporary_directory:
            region_file = Path(temporary_directory) / "r.0.0.mca"
            header = bytearray(8192)
            location_entry = (((position[0] >> 4) & 31) + ((position[2] >> 4) & 31) * 32) * 4
            header[location_entry : location_entry + 4] = (2).to_bytes(3, "big") + b"\x01"

            def write_chunk(target_palette_index, inhabited_time, last_update, neighbor_palette_index=0):
                compressed = zlib.compress(
                    chunk_nbt(target_palette_index, inhabited_time, last_update, neighbor_palette_index)
                )
                record = b"\x02" + compressed
                sector = len(record).to_bytes(4, "big") + record + bytes(4092 - len(record))
                region_file.write_bytes(header + sector)

            write_chunk(0, 1000, 1200)
            self.assertEqual("minecraft:glass", m3_region_chunk_block_name(region_file, position))
            baseline_chunk_digest = m3_region_chunk_payload_sha256(region_file, position)
            baseline_stable_digest = m3_region_chunk_stable_sha256(region_file, position)
            baseline_block_state = m3_region_chunk_block_state(region_file, position)
            self.assertEqual(("minecraft:glass", ()), baseline_block_state)
            glass_manifest = {
                "block": "minecraft:glass",
                "region_chunk_sha256": baseline_chunk_digest,
                "region_chunk_stable_sha256": baseline_stable_digest,
            }
            self.assertTrue(
                m3_player_action_region_chunk_matches_manifest(
                    region_file,
                    position,
                    glass_manifest,
                    durable_crash_phase="callback-after-write-reload",
                )
            )

            # Vanilla updates InhabitedTime independently of the block state. The chunk record
            # hash therefore changes even though the exact target state remains untouched.
            write_chunk(0, 1351, 1700)
            self.assertNotEqual(
                baseline_chunk_digest,
                m3_region_chunk_payload_sha256(region_file, position),
            )
            self.assertEqual(baseline_stable_digest, m3_region_chunk_stable_sha256(region_file, position))
            self.assertEqual(baseline_block_state, m3_region_chunk_block_state(region_file, position))
            self.assertTrue(
                m3_player_action_region_chunk_matches_manifest(
                    region_file,
                    position,
                    glass_manifest,
                    durable_crash_phase="callback-after-write-reload",
                )
            )
            self.assertFalse(
                m3_player_action_region_chunk_matches_manifest(
                    region_file,
                    position,
                    glass_manifest,
                    durable_crash_phase="callback-region-write-reload",
                )
            )

            # Counter values may change, but the baseline's tag-presence shape is part of the
            # chunk state: deleting either counter must fail the full-chunk verifier.
            write_chunk(0, None, 1700)
            self.assertNotEqual(baseline_stable_digest, m3_region_chunk_stable_sha256(region_file, position))
            self.assertFalse(
                m3_player_action_region_chunk_matches_manifest(
                    region_file,
                    position,
                    glass_manifest,
                    durable_crash_phase="callback-after-write-reload",
                )
            )
            write_chunk(0, 1351, None)
            self.assertFalse(
                m3_player_action_region_chunk_matches_manifest(
                    region_file,
                    position,
                    glass_manifest,
                    durable_crash_phase="callback-after-write-reload",
                )
            )

            # The reverse transition is also rejected: a counter absent at capture cannot be
            # introduced during callback recovery, even though its value would be normalized.
            write_chunk(0, None, None)
            absent_counters_manifest = {
                **glass_manifest,
                "region_chunk_stable_sha256": m3_region_chunk_stable_sha256(region_file, position),
            }
            self.assertTrue(
                m3_player_action_region_chunk_matches_manifest(
                    region_file,
                    position,
                    absent_counters_manifest,
                    durable_crash_phase="callback-after-write-reload",
                )
            )
            write_chunk(0, 1351, None)
            self.assertFalse(
                m3_player_action_region_chunk_matches_manifest(
                    region_file,
                    position,
                    absent_counters_manifest,
                    durable_crash_phase="callback-after-write-reload",
                )
            )
            write_chunk(0, None, 1700)
            self.assertFalse(
                m3_player_action_region_chunk_matches_manifest(
                    region_file,
                    position,
                    absent_counters_manifest,
                    durable_crash_phase="callback-after-write-reload",
                )
            )

            # A neighboring block is part of the same chunk's canonical data and must remain exact.
            write_chunk(0, 1351, 1700, neighbor_palette_index=1)
            self.assertEqual(("minecraft:glass", ()), m3_region_chunk_block_state(region_file, position))
            self.assertNotEqual(baseline_stable_digest, m3_region_chunk_stable_sha256(region_file, position))
            self.assertFalse(
                m3_player_action_region_chunk_matches_manifest(
                    region_file,
                    position,
                    glass_manifest,
                    durable_crash_phase="callback-after-write-reload",
                )
            )

            write_chunk(1, 1351, 1700)
            self.assertEqual("minecraft:gold_block", m3_region_chunk_block_name(region_file, position))
            self.assertEqual(
                ("minecraft:gold_block", ()),
                m3_region_chunk_block_state(region_file, position),
            )
            self.assertFalse(
                m3_player_action_region_chunk_matches_manifest(
                    region_file,
                    position,
                    glass_manifest,
                    durable_crash_phase="callback-after-write-reload",
                )
            )

    @unittest.skipUnless(os.name == "posix", "symlink fixture requires POSIX test privileges")
    def test_owned_scenario_reuse_paths_reject_symlink_components(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            owned = root / "owned"
            owned.mkdir()
            target = root / "outside"
            target.write_text("fixture", encoding="utf-8")
            link = owned / "level.dat"
            link.symlink_to(target)

            with self.assertRaisesRegex(RuntimeError, "symbolic link"):
                reject_symlink_path(root, link)

    def test_m3_marker_uses_the_live_world_spawn_chunk_and_accepts_negative_coordinates(self):
        self.assertEqual(
            (206, 80, -388),
            m3_marker_position(
                ["RS_FABRIC_M3_MARKER_CHUNK_PREPARED chunk_x=12 chunk_z=-25 "
                 "position=BlockPos{x=206, y=80, z=-388} loaded=true"]
            ),
        )

    def test_m3_player_clock_requires_exact_opportunity_grant_and_ack_counts(self):
        self.assertTrue(m3_player_clock_counts_match(334, 334, 334, 334))
        self.assertFalse(m3_player_clock_counts_match(335, 334, 334, 334))
        self.assertFalse(m3_player_clock_counts_match(333, 334, 334, 334))
        self.assertFalse(m3_player_clock_counts_match(334, 333, 334, 334))
        self.assertFalse(m3_player_clock_counts_match(334, 334, 333, 334))
        self.assertFalse(m3_player_clock_counts_match(334, 334, 334, 333))

    def test_m3_marker_rejects_wrong_chunk_evidence(self):
        with self.assertRaisesRegex(AssertionError, "does not contain"):
            m3_marker_position(
                ["RS_FABRIC_M3_MARKER_CHUNK_PREPARED chunk_x=0 chunk_z=0 "
                 "position=BlockPos{x=206, y=80, z=-388} loaded=true"]
            )

    def test_m3_registered_marker_position_parses_nonzero_negative_coordinates(self):
        self.assertEqual(
            (206, 80, -388),
            m3_registered_marker_position(
                ["RS_FABRIC_M3_MARKER_POSITION_REGISTERED x=206 y=80 z=-388"]
            ),
        )

    def test_m3_live_marker_parser_rejects_origin_fixture(self):
        with self.assertRaisesRegex(AssertionError, r"hardcoded \(0,80,0\)"):
            m3_marker_position(
                ["RS_FABRIC_M3_MARKER_CHUNK_PREPARED chunk_x=0 chunk_z=0 "
                 "position=BlockPos{x=0, y=80, z=0} loaded=true"]
            )

    def test_m3_registered_marker_position_requires_exactly_one_well_formed_record(self):
        with self.assertRaisesRegex(AssertionError, "exactly one"):
            m3_registered_marker_position([])
        with self.assertRaisesRegex(AssertionError, "malformed"):
            m3_registered_marker_position(["RS_FABRIC_M3_MARKER_POSITION_REGISTERED x=bad y=80 z=0"])

    def test_m3_applied_marker_position_must_match_the_decoded_transaction(self):
        self.assertEqual(
            [(206, 80, -388)],
            m3_applied_marker_positions(
                ["RS_FABRIC_M3_TRANSACTION_APPLIED count=1 sequence=1 dimension=minecraft:overworld "
                 "transaction_position=BlockPos{x=206, y=80, z=-388} "
                 "applied_position=BlockPos{x=206, y=80, z=-388} block=minecraft:gold_block"]
            ),
        )
        with self.assertRaisesRegex(AssertionError, "different position"):
            m3_applied_marker_positions(
                ["RS_FABRIC_M3_TRANSACTION_APPLIED count=1 sequence=1 dimension=minecraft:overworld "
                 "transaction_position=BlockPos{x=206, y=80, z=-388} "
                 "applied_position=BlockPos{x=0, y=80, z=0} block=minecraft:gold_block"]
            )

    def test_m3_applied_marker_positions_can_require_an_empty_java_authority_path(self):
        with self.assertRaisesRegex(AssertionError, "did not log any applied transaction"):
            m3_applied_marker_positions([])
        self.assertEqual([], m3_applied_marker_positions([], require_any=False))

    def test_m3_player_target_matches_the_bound_player_view_ray(self):
        self.assertEqual(
            (-3, 155, 7),
            m3_player_interaction_target_position(
                ["RS_FABRIC_M3_PLAYER_INTERACTION_TARGET "
                 "position=BlockPos{x=-3, y=155, z=7} block=minecraft:glass state_id=95 "
                 "player_x=-2.500 player_y=154.000 player_z=6.500 yaw=0.000 pitch=0.000 loaded=true"]
            ),
        )
        self.assertEqual(
            ((-3, 155, 7), 95),
            m3_player_interaction_target(
                ["RS_FABRIC_M3_PLAYER_INTERACTION_TARGET "
                 "position=BlockPos{x=-3, y=155, z=7} block=minecraft:glass state_id=95 "
                 "player_x=-2.500 player_y=154.000 player_z=6.500 yaw=0.000 pitch=0.000 loaded=true"]
            ),
        )

    def test_m3_player_expected_glass_state_id_requires_exact_startup_evidence(self):
        self.assertEqual(
            95,
            m3_player_expected_glass_state_id(
                ["RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_STATE block=minecraft:glass state_id=95"]
            ),
        )
        with self.assertRaisesRegex(AssertionError, "invalid"):
            m3_player_expected_glass_state_id(
                ["RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_STATE block=minecraft:glass state_id=0"]
            )
        with self.assertRaisesRegex(AssertionError, "did not report"):
            m3_player_expected_glass_state_id([])

    def test_m3_player_persistence_probe_requires_exact_seed_and_read_only_reload_evidence(self):
        self.assertEqual(
            ((-530, 80, 1025), 95),
            m3_player_persistence_probe(
                [
                    "RS_FABRIC_M3_PLAYER_PERSISTENCE_PROBE phase=seed "
                    "position=BlockPos{x=-530, y=80, z=1025} previous=Block{minecraft:stone} "
                    "block=minecraft:glass state_id=95 changed=true"
                ],
                "seed",
            ),
        )
        self.assertEqual(
            ((-530, 80, 1025), 95),
            m3_player_persistence_probe(
                [
                    "RS_FABRIC_M3_PLAYER_PERSISTENCE_PROBE phase=reload "
                    "position=BlockPos{x=-530, y=80, z=1025} "
                    "block=minecraft:glass state_id=95 loaded=true write=false"
                ],
                "reload",
            ),
        )
        with self.assertRaisesRegex(AssertionError, "found 0"):
            m3_player_persistence_probe([], "reload")
        with self.assertRaisesRegex(AssertionError, "found 2"):
            line = (
                "RS_FABRIC_M3_PLAYER_PERSISTENCE_PROBE phase=seed "
                "position=BlockPos{x=0, y=80, z=0} previous=Block{minecraft:air} "
                "block=minecraft:glass state_id=95 changed=true"
            )
            m3_player_persistence_probe([line, line], "seed")
        with self.assertRaisesRegex(AssertionError, "malformed"):
            m3_player_persistence_probe(
                ["RS_FABRIC_M3_PLAYER_PERSISTENCE_PROBE phase=reload write=true"],
                "reload",
            )

    def test_m3_player_persistence_expected_item_and_java_player_evidence_are_exact(self):
        expected = (
            "RS_FABRIC_M3_PLAYER_PERSISTENCE_EXPECTED_DIAMOND packet_id=18 item_id=731 count=3 "
            "inventory_slot=0 screen_slot=36"
        )
        player = (
            "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=seed "
            "uuid=12345678-1234-1234-1234-123456789abc packet_id=18 inventory_slot=0 screen_slot=36 "
            "item=minecraft:diamond item_id=731 count=3 empty_other_slots=true exact_player=true"
        )
        lines = [expected, player]

        self.assertEqual(731, m3_player_persistence_expected_item_id(lines))
        self.assertEqual(18, m3_player_persistence_expected_packet_id(lines))
        self.assertEqual(
            {
                "player_uuid": "12345678-1234-1234-1234-123456789abc",
                "packet_id": 18,
                "item_id": 731,
                "item_count": 3,
                "inventory_slot": 0,
                "screen_slot": 36,
            },
            m3_player_persistence_player(lines, "seed"),
        )
        with self.assertRaisesRegex(AssertionError, "found 2"):
            m3_player_persistence_expected_item_id([expected, expected])
        with self.assertRaisesRegex(AssertionError, "malformed"):
            m3_player_persistence_expected_item_id([expected.replace("count=3", "count=2")])
        with self.assertRaisesRegex(AssertionError, "malformed UUID"):
            m3_player_persistence_player(
                [expected, player.replace("12345678-1234-1234-1234-123456789abc", "1234567-81234-1234-1234-123456789abc")],
                "seed",
            )
        with self.assertRaisesRegex(AssertionError, "found 2"):
            m3_player_persistence_player([expected, player, player], "seed")

    def test_m3_player_persistence_client_requires_exact_inventory_packet_evidence(self):
        output = (
            "INVENTORY_SYNC_RECEIVED packet_id=18 window_id=0 revision=7 slot_count=46 "
            "slot=36 item_id=731 count=3 observations=1\n"
        )
        self.assertEqual(
            {
                "packet_id": 18,
                "window_id": 0,
                "revision": 7,
                "slot_count": 46,
                "slot": 36,
                "item_id": 731,
                "count": 3,
                "observations": 1,
            },
            m3_player_persistence_client_inventory(output, 18, 731, 3),
        )
        for wrong in (
            output.replace("packet_id=18", "packet_id=19"),
            output.replace("window_id=0", "window_id=1"),
            output.replace("slot_count=46", "slot_count=45"),
            output.replace("slot=36", "slot=35"),
            output.replace("item_id=731", "item_id=732"),
            output.replace("count=3", "count=2"),
            output.replace("observations=1", "observations=0"),
        ):
            with self.subTest(line=wrong), self.assertRaisesRegex(AssertionError, "exact Protocol 763"):
                m3_player_persistence_client_inventory(wrong, 18, 731, 3)
        with self.assertRaisesRegex(AssertionError, "did not observe"):
            m3_player_persistence_client_inventory("LOGIN_AND_CHUNKS_OK\n", 18, 731, 3)

    def test_m3_player_persistence_manifest_binds_world_and_player_artifacts(self):
        manifest = {
            "schema": 2,
            "position": [-530, 80, 1025],
            "block": "minecraft:glass",
            "state_id": 95,
            "world_identity_sha256": "a" * 64,
            "region_file": "r.-2.2.mca",
            "region_sha256": "b" * 64,
            "player_uuid": "12345678-1234-1234-1234-123456789abc",
            "playerdata_file": "12345678-1234-1234-1234-123456789abc.dat",
            "playerdata_sha256": "c" * 64,
            "diamond_packet_id": 18,
            "diamond_item_id": 731,
            "diamond_count": 3,
            "inventory_slot": 0,
            "screen_slot": 36,
        }
        self.assertEqual(manifest, validate_m3_player_persistence_manifest(manifest.copy()))
        for field, value, message in (
            ("schema", 1, "invalid data"),
            ("playerdata_file", "other.dat", "does not match"),
            ("playerdata_sha256", "not-a-hash", "invalid data"),
            ("diamond_item_id", True, "integer fields"),
            ("diamond_count", 2, "invalid data"),
            ("diamond_packet_id", 256, "invalid data"),
            ("screen_slot", 35, "invalid data"),
            ("player_uuid", "not-a-uuid", "player UUID is invalid"),
        ):
            invalid = manifest.copy()
            invalid[field] = value
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, message):
                validate_m3_player_persistence_manifest(invalid)

    def test_m3_player_persistence_manifest_reader_rejects_duplicate_keys_and_symlinks(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            manifest_path = root / "manifest.json"
            manifest_path.write_text('{"schema": 2, "schema": 2}\n', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "duplicate key"):
                read_m3_player_persistence_manifest(manifest_path)

            target = root / "target.json"
            target.write_text("{}\n", encoding="utf-8")
            link = root / "linked.json"
            link.symlink_to(target)
            if hasattr(os, "O_NOFOLLOW"):
                with self.assertRaises(OSError):
                    read_m3_player_persistence_manifest(link)

    def test_m3_player_persistence_client_state_and_region_file_are_position_specific(self):
        self.assertEqual(
            95,
            m3_player_persistence_client_state(
                "BLOCK_UPDATE_RECEIVED position=(-530, 80, 1025) packet_id=10 state_id=95 observations=1",
                (-530, 80, 1025),
            ),
        )
        for packet_id, observations in ((11, 1), (10, 2)):
            with self.subTest(packet_id=packet_id, observations=observations):
                with self.assertRaisesRegex(AssertionError, "exact Protocol 763"):
                    m3_player_persistence_client_state(
                        f"BLOCK_UPDATE_RECEIVED position=(-530, 80, 1025) "
                        f"packet_id={packet_id} state_id=95 observations={observations}",
                        (-530, 80, 1025),
                    )
        self.assertEqual(
            95,
            m3_player_block_update_state(
                "BLOCK_UPDATE_RECEIVED position=(-530, 80, 1025) packet_id=10 state_id=95 "
                "observations=2 packet_ids=10,10 state_ids=95,95",
                (-530, 80, 1025),
                allow_repeated_same_state=True,
                expected_state_id=95,
            ),
        )
        for packet_ids, state_ids in (("10,11", "95,95"), ("10,10", "95,0")):
            with self.subTest(packet_ids=packet_ids, state_ids=state_ids):
                with self.assertRaisesRegex(AssertionError, "exact Protocol 763"):
                    m3_player_block_update_state(
                        "BLOCK_UPDATE_RECEIVED position=(-530, 80, 1025) packet_id=10 state_id=95 "
                        f"observations=2 packet_ids={packet_ids} state_ids={state_ids}",
                        (-530, 80, 1025),
                        allow_repeated_same_state=True,
                        expected_state_id=95,
                    )
        java_owner_manifest = {"state_id": 1}
        air_updates = (
            "BLOCK_UPDATE_RECEIVED position=(-530, 80, 1025) packet_id=10 state_id=0 "
            "observations=2 packet_ids=10,10 state_ids=0,0"
        )
        self.assertEqual(
            0,
            m3_java_owner_reload_client_state(
                air_updates,
                (-530, 80, 1025),
                "java-fallback-final-reload",
                java_owner_manifest,
            ),
        )
        self.assertEqual(
            0,
            m3_java_owner_reload_client_state(
                air_updates,
                (-530, 80, 1025),
                "java-fallback-reload",
                java_owner_manifest,
                next_action_position=(-530, 80, 1025),
            ),
        )
        self.assertEqual(
            1,
            m3_java_owner_reload_client_state(
                "BLOCK_UPDATE_RECEIVED position=(-530, 80, 1025) packet_id=10 state_id=1 observations=1",
                (-530, 80, 1025),
                "java-fallback-reload",
                java_owner_manifest,
                next_action_position=(-529, 80, 1025),
            ),
        )
        with self.assertRaisesRegex(AssertionError, "omitted its exact next-action target"):
            m3_java_owner_reload_client_state(
                air_updates,
                (-530, 80, 1025),
                "java-fallback-reload",
                java_owner_manifest,
            )
        self.assertEqual(
            Path("/cache/run/phase8-custom-world/region/r.-2.2.mca"),
            m3_persistence_region_file("/cache/run", (-530, 80, 1025)),
        )
        with self.assertRaisesRegex(AssertionError, "did not observe"):
            m3_player_persistence_client_state(
                "BLOCK_UPDATE_RECEIVED position=(-529, 80, 1025) packet_id=12 state_id=95 observations=1",
                (-530, 80, 1025),
            )

    def test_m3_player_target_rejects_wrong_position_or_malformed_evidence(self):
        with self.assertRaisesRegex(AssertionError, "bound player's view ray"):
            m3_player_interaction_target_position(
                ["RS_FABRIC_M3_PLAYER_INTERACTION_TARGET "
                 "position=BlockPos{x=0, y=154, z=2} block=minecraft:glass state_id=95 "
                 "player_x=-2.500 player_y=154.000 player_z=6.500 yaw=0.000 pitch=0.000 loaded=true"]
            )
        with self.assertRaisesRegex(AssertionError, "malformed"):
            m3_player_interaction_target_position(["RS_FABRIC_M3_PLAYER_INTERACTION_TARGET broken"])
        with self.assertRaisesRegex(AssertionError, "invalid glass state ID"):
            m3_player_interaction_target(
                ["RS_FABRIC_M3_PLAYER_INTERACTION_TARGET "
                 "position=BlockPos{x=-3, y=155, z=8} block=minecraft:glass state_id=0 "
                 "player_x=-2.500 player_y=154.000 player_z=6.500 yaw=0.000 pitch=0.000 loaded=true"]
            )

    def test_m3_player_action_trace_requires_one_uuid_and_session_generation(self):
        start = "RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=7 uuid=12345678-1234-1234-1234-123456789abc action=START_DESTROY_BLOCK"
        stop = "RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=7 uuid=12345678-1234-1234-1234-123456789abc action=STOP_DESTROY_BLOCK"
        change = "RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE generation=7 uuid=12345678-1234-1234-1234-123456789abc"
        summary = "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=7 start_packets=1 stop_packets=1 world_change=true"

        self.assertTrue(m3_player_action_identity_matches(start, stop, change, summary))
        self.assertFalse(
            m3_player_action_identity_matches(
                start,
                stop.replace("generation=7", "generation=8"),
                change,
                summary,
            )
        )
        self.assertFalse(
            m3_player_action_identity_matches(
                start,
                stop,
                change.replace("12345678", "87654321"),
                summary,
            )
        )

    def test_m3_player_action_transaction_requires_one_exact_rust_to_java_commit(self):
        world = "a3dc97a6-00bb-49b6-a8b2-30c723400001"
        epoch = "a3dc97a6-00bb-49b6-a8b2-30c723400002"
        key = "a3dc97a6-00bb-49b6-a8b2-30c723400003"
        player = "a3dc97a6-00bb-49b6-a8b2-30c723400004"
        prefix = (
            f"world_id={world} epoch={epoch} operation_sequence=1 idempotency_key={key} "
            f"generation=7 uuid={player}"
        )
        start = (
            "RS_FABRIC_M3_PLAYER_ACTION_INTENT " + prefix
            + " phase=start position=-16,70,32 packet_sequence=1"
        )
        stop = (
            "RS_FABRIC_M3_PLAYER_ACTION_INTENT " + prefix
            + " phase=stop position=-16,70,32 packet_sequence=2"
        )
        authorized_start = (
            "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED " + prefix
            + " phase=start packet_sequence=1 position=BlockPos{x=-16, y=70, z=32} "
            + "expected=minecraft:glass vanilla_handler=true"
        )
        authorized_stop = (
            "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED " + prefix
            + " phase=stop packet_sequence=2 position=BlockPos{x=-16, y=70, z=32} "
            + "expected=minecraft:glass vanilla_handler=true"
        )
        commit = (
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED " + prefix
            + " dimension=minecraft:overworld position=BlockPos{x=-16, y=70, z=32} "
            + "expected=minecraft:glass result=minecraft:air state_id=0 "
            + "vanilla_handler=true server_thread=true durable=false"
        )
        snapshot = (
            f"RS_FABRIC_M3_WORLD_SNAPSHOT world_id={world} epoch={epoch} "
            + f"idempotency_key={key} sequence=4 generation=7 player_uuid={player} "
            + "dimension=minecraft:overworld position=-16,70,32 block=minecraft:air state_id=0"
        )
        lines = [start, stop, authorized_start, authorized_stop, commit]

        self.assertTrue(m3_player_action_transaction_matches(lines, snapshot, "minecraft:air", (-16, 70, 32)))
        lines[-1] = commit.replace(key, "a3dc97a6-00bb-49b6-a8b2-30c723400009")
        self.assertFalse(m3_player_action_transaction_matches(lines, snapshot, "minecraft:air", (-16, 70, 32)))

    def test_m3_player_action_transaction_keeps_exact_positionless_abort_handoffs(self):
        world = "a3dc97a6-00bb-49b6-a8b2-30c723400101"
        epoch = "a3dc97a6-00bb-49b6-a8b2-30c723400102"
        cancelled_key = "a3dc97a6-00bb-49b6-a8b2-30c723400103"
        committed_key = "a3dc97a6-00bb-49b6-a8b2-30c723400104"
        snapshot_key = "a3dc97a6-00bb-49b6-a8b2-30c723400105"
        player = "a3dc97a6-00bb-49b6-a8b2-30c723400106"
        position = (-8, 69, -6)

        def action_prefix(operation_sequence, key):
            return (
                f"world_id={world} epoch={epoch} operation_sequence={operation_sequence} "
                f"idempotency_key={key} generation=7 uuid={player}"
            )

        def intent(operation_sequence, key, phase, packet_sequence):
            return (
                "RS_FABRIC_M3_PLAYER_ACTION_INTENT "
                + action_prefix(operation_sequence, key)
                + f" phase={phase} position={position[0]},{position[1]},{position[2]} "
                + f"packet_sequence={packet_sequence}"
            )

        def authorized(operation_sequence, key, phase, packet_sequence):
            return (
                "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED "
                + action_prefix(operation_sequence, key)
                + f" phase={phase} packet_sequence={packet_sequence} "
                + "position=BlockPos{x=-8, y=69, z=-6} "
                + "expected=minecraft:glass vanilla_handler=true"
            )

        committed_prefix = action_prefix(3, committed_key)
        lines = [
            intent(2, cancelled_key, "start", 2),
            intent(2, cancelled_key, "abort", 3),
            authorized(2, cancelled_key, "start", 2),
            authorized(2, cancelled_key, "abort", 3),
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED generation=7 "
            f"uuid={player} operation_sequence=2 idempotency_key={cancelled_key} "
            "position=BlockPos{x=-8, y=69, z=-6}",
            "RS_FABRIC_M3_ACTION_ABORT_ENQUEUED_AWAITING_JAVA_CONSUMPTION "
            f"generation=7 operation_sequence=2 idempotency_key={cancelled_key}",
            "RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA "
            f"generation=7 operation_sequence=2 idempotency_key={cancelled_key}",
            "RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=7 "
            f"uuid={player} action=START_DESTROY_BLOCK sequence=2 "
            "position=BlockPos{x=-8, y=69, z=-6} block=minecraft:glass state_id=519 "
            "exact_handler=true players=2",
            intent(3, committed_key, "start", 4),
            intent(3, committed_key, "stop", 5),
            authorized(3, committed_key, "start", 4),
            authorized(3, committed_key, "stop", 5),
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
            + committed_prefix
            + " dimension=minecraft:overworld position=BlockPos{x=-8, y=69, z=-6} "
            "expected=minecraft:glass result=minecraft:air state_id=0 "
            "vanilla_handler=true server_thread=true durable=false",
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT_SCOPE sequence=411 revision=2 "
            "receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier "
            "whole_world_flush_required=false global_flush=false dimension_storage_io_barrier_completed=true "
            "exact_marker_chunk_forced=true participant_and_region_forced=true "
            "playerdata_forced_if_transition=true persisted_state_readback=true",
            f"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id={world} sequence=411 revision=2 "
            "dimension=minecraft:overworld position=-8,69,-6 after=minecraft:air after_state_id=0 "
            "global_flush=false dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
            "participant_readback=true participant_wal_cleared=true participant_file_force=true "
            "participant_directory_force=true region_file_force=true region_directory_force=true "
            "receipt_participant_file_force=true receipt_participant_directory_force=true "
            "receipt_region_file_force=true receipt_region_directory_force=true chunk_clean_at_region_save=true "
            "digest=2e9eb38ab73263e86914584991a828b98a8549fe96680e1ca5ad081b52f71435 durable=true",
        ]
        snapshot = (
            f"RS_FABRIC_M3_WORLD_SNAPSHOT world_id={world} epoch={epoch} "
            f"idempotency_key={snapshot_key} sequence=411 generation=7 player_uuid={player} "
            "dimension=minecraft:overworld position=-8,69,-6 block=minecraft:air state_id=0"
        )

        target_lines = m3_player_action_target_transaction_lines(lines, position)
        self.assertIn(lines[5], target_lines)
        self.assertIn(lines[6], target_lines)
        self.assertTrue(
            m3_player_action_transaction_matches(target_lines, snapshot, "minecraft:air", position)
        )

        without_ack = [line for line in lines if line != lines[6]]
        self.assertFalse(
            m3_player_action_transaction_matches(
                m3_player_action_target_transaction_lines(without_ack, position),
                snapshot,
                "minecraft:air",
                position,
            )
        )

    def test_m3_transaction_summary_parses_dynamic_position_and_final_block(self):
        self.assertEqual(
            (350, 350, (206, 80, -388), "minecraft:iron_block"),
            parse_m3_transaction_summary(
                "RS_FABRIC_M3_TRANSACTION_SUMMARY applied=350 last_sequence=350 "
                "position=BlockPos{x=206, y=80, z=-388} block=minecraft:iron_block"
            ),
        )
        self.assertIsNone(parse_m3_transaction_summary("malformed M3 transaction summary"))

    def test_m3_java_world_tick_summary_requires_zero_tick_batch_writes_and_canonical_counts(self):
        self.assertEqual(
            (350, 350, 0, (206, 80, -388)),
            parse_m3_java_world_tick_summary(
                "RS_FABRIC_M3_JAVA_WORLD_TICK_SUMMARY no_op_ticks=350 world_phases=350 "
                "tick_batch_block_writes=0 marker_position=BlockPos{x=206, y=80, z=-388}"
            ),
        )
        self.assertIsNone(
            parse_m3_java_world_tick_summary(
                "RS_FABRIC_M3_JAVA_WORLD_TICK_SUMMARY no_op_ticks=0350 world_phases=350 "
                "tick_batch_block_writes=0 marker_position=BlockPos{x=206, y=80, z=-388}"
            )
        )
        self.assertIsNone(
            parse_m3_java_world_tick_summary(
                "RS_FABRIC_M3_JAVA_WORLD_TICK_SUMMARY no_op_ticks=350 world_phases=350 "
                "tick_batch_block_writes=1 marker_position=BlockPos{x=206, y=80, z=-388}"
            )
        )
        self.assertIsNone(
            parse_m3_java_world_tick_summary(
                "RS_FABRIC_M3_JAVA_WORLD_TICK_SUMMARY no_op_ticks=350 world_phases=350 "
                "world_mutations=0 marker_position=BlockPos{x=206, y=80, z=-388}"
            )
        )

    def test_m3_world_owner_map_requires_exact_loaded_worlds_and_java_single_writer_masks(self):
        dimensions = smoke_module.M3_WORLD_TICK_DISPATCH_IDS
        admitted = (
            f"RS_FABRIC_M3_WORLD_OWNER_MAP_ADMITTED sequence=1 dimensions={len(dimensions)} "
            f"ids={'|'.join(dimensions)} rust_mask=0 java_mask=2047"
        )
        summary = (
            "RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY owner_map_ticks=2 "
            "rust_owned_domain_mask=0 java_owned_domain_mask=2047"
        )
        expected = m3_world_dispatch_expected_line(dimensions)

        self.assertEqual((dimensions, 0, 2047), parse_m3_world_owner_map_admitted(admitted))
        self.assertEqual((2, 0, 2047), parse_m3_world_owner_map_summary(summary))
        self.assertTrue(m3_world_owner_map_evidence_matches([admitted, summary, expected], 2))
        self.assertEqual(
            (dimensions, 0, 2047),
            parse_m3_world_owner_map_admitted(
                f"[19:18:59] [Server thread/INFO] (Minecraft) [STDOUT]: {admitted}"
            ),
        )
        self.assertIsNone(parse_m3_world_owner_map_admitted(admitted.replace("rust_mask=0", "rust_mask=1")))
        self.assertIsNone(parse_m3_world_owner_map_admitted(admitted.replace("java_mask=2047", "java_mask=2046")))
        self.assertFalse(m3_world_owner_map_evidence_matches([admitted, summary, expected], 3))
        self.assertFalse(m3_world_owner_map_evidence_matches([admitted, expected], 2))
        self.assertFalse(
            m3_world_owner_map_evidence_matches(
                [admitted.replace("minecraft:the_end", "minecraft:overworld", 1), summary, expected], 2
            )
        )

    def test_m3_rust_world_time_summary_requires_canonical_dimension_fallback_counts(self):
        line = (
            "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY rust_time_ticks=2 domain_world_ticks=6 "
            "domain_server_ticks=2 all_other_domain_masks=java marker_block_writes=0 "
            "java_time_fallback_ticks=minecraft:the_end=2|minecraft:the_nether=2"
        )
        self.assertEqual(
            (
                2,
                6,
                2,
                {"minecraft:the_end": 2, "minecraft:the_nether": 2},
            ),
            parse_m3_rust_world_time_summary(line),
        )
        self.assertIsNone(parse_m3_rust_world_time_summary(line.replace("=2|minecraft:the_nether", "=02|minecraft:the_nether")))
        self.assertIsNone(parse_m3_rust_world_time_summary(line + "|minecraft:the_end=2"))
        self.assertIsNone(parse_m3_rust_world_time_summary(line.replace("marker_block_writes=0", "marker_block_writes=1")))

    def test_m3_rust_world_time_evidence_requires_exact_overworld_owner_and_java_fallback(self):
        dimensions = smoke_module.M3_WORLD_TICK_DISPATCH_IDS
        final_owner_map = (
            "RS_FABRIC_M3_WORLD_OWNER_FINAL_MAP dimensions=3 "
            "assignments=minecraft:overworld,4,2043|minecraft:the_end,0,2047|"
            "minecraft:the_nether,0,2047"
        )
        lines = [
            m3_world_dispatch_expected_line(dimensions),
            "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY rust_time_ticks=2 domain_world_ticks=6 "
            "domain_server_ticks=2 all_other_domain_masks=java marker_block_writes=0 "
            "java_time_fallback_ticks=minecraft:the_end=2|minecraft:the_nether=2",
            "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:overworld rust_mask=4 java_mask=2043",
            "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:the_end rust_mask=0 java_mask=2047",
            "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=minecraft:the_nether rust_mask=0 java_mask=2047",
            final_owner_map,
            "RS_FABRIC_M3_RUST_WORLD_TIME_APPLIED count=1 sequence=1 dimension=minecraft:overworld "
            "should_tick_time=true game_before=0 game_after=1 day_before=0 day_after=1 "
            "daylight_cycle=true owner=rust java_commit_adapter=true",
        ]

        self.assertTrue(m3_rust_world_time_evidence_matches(lines, 2))
        self.assertEqual(
            {
                "minecraft:overworld": (4, 2043),
                "minecraft:the_end": (0, 2047),
                "minecraft:the_nether": (0, 2047),
            },
            parse_m3_world_owner_final_map(final_owner_map),
        )
        self.assertFalse(
            m3_rust_world_time_evidence_matches(
                [
                    line.replace("assignments=minecraft:overworld,4,2043", "assignments=minecraft:overworld,0,2047")
                    if line == final_owner_map
                    else line
                    for line in lines
                ],
                2,
            )
        )
        self.assertFalse(
            m3_rust_world_time_evidence_matches(
                [entry.replace("minecraft:the_nether=2", "minecraft:the_nether=1") for entry in lines],
                2,
            )
        )
        self.assertFalse(
            m3_rust_world_time_evidence_matches(
                [entry.replace("rust_mask=4", "rust_mask=0") for entry in lines],
                2,
            )
        )
        self.assertFalse(
            m3_rust_world_time_evidence_matches(
                [entry.replace("day_after=1", "day_after=2") for entry in lines],
                2,
            )
        )

    def test_m3_world_domain_summary_parses_all_dimensions_and_optional_phase_counts(self):
        dimensions = {
            "minecraft:overworld": 350,
            "minecraft:the_end": 350,
            "minecraft:the_nether": 350,
        }
        overrides = {
            ("minecraft:the_end", "entities"): 300,
            ("minecraft:the_end", "block_entities"): 300,
        }
        line = m3_world_domain_summary_line(350, dimensions, overrides)
        parsed = parse_m3_world_domain_summary(line)
        self.assertIsNotNone(parsed)
        self.assertEqual((350, 1050), parsed[:2])
        self.assertEqual(
            350,
            parsed[2][("minecraft:overworld", "world_border")],
        )
        self.assertEqual(
            300,
            parsed[2][("minecraft:the_end", "entities")],
        )
        self.assertEqual(
            parsed,
            parse_m3_world_domain_summary(
                f"[19:18:59] [Server thread/INFO] (Minecraft) [STDOUT]: {line}"
            ),
        )
        self.assertIsNone(parse_m3_world_domain_summary(f"untrusted-prefix [STDOUT]: {line}"))
        self.assertIsNone(parse_m3_world_domain_summary(line.replace("world_border=350", "unknown=350")))
        self.assertIsNone(parse_m3_world_domain_summary(line.replace("entities=300", "entities=0300")))
        self.assertIsNone(parse_m3_world_domain_summary(line + "|minecraft:overworld/world_border=350"))
        self.assertIsNone(
            parse_m3_world_domain_summary(
                line.replace(
                    "minecraft:overworld/world_border=350|minecraft:overworld/weather=350",
                    "minecraft:overworld/weather=350|minecraft:overworld/world_border=350",
                )
            )
        )

    def test_m3_world_domain_evidence_requires_each_dimension_phase_and_matching_dispatch(self):
        dimensions = smoke_module.M3_WORLD_TICK_DISPATCH_IDS
        dimension_ticks = {dimension: 2 for dimension in dimensions}
        domain_summary = m3_world_domain_summary_line(2, dimension_ticks)
        dispatch_summary = m3_world_dispatch_summary_line(2, dimension_ticks)
        phases = m3_world_domain_phase_lines(dimensions)
        expected = m3_world_dispatch_expected_line(dimensions)
        evidence = [domain_summary, dispatch_summary, expected, *phases]

        self.assertTrue(m3_world_domain_evidence_matches(evidence, 2))
        self.assertFalse(m3_world_domain_evidence_matches([domain_summary, dispatch_summary, *phases], 2))
        self.assertFalse(m3_world_domain_evidence_matches([domain_summary, dispatch_summary, expected, *phases[:-1]], 2))
        self.assertFalse(m3_world_domain_evidence_matches([domain_summary, dispatch_summary, expected, *reversed(phases)], 2))
        self.assertFalse(m3_world_domain_evidence_matches(evidence, 3))
        self.assertFalse(
            m3_world_domain_evidence_matches(
                [domain_summary.replace("minecraft:overworld/world_border=2", "minecraft:overworld/weather=2"),
                 dispatch_summary, expected, *phases],
                2,
            )
        )
        self.assertFalse(
            m3_world_domain_evidence_matches(
                [domain_summary, dispatch_summary.replace("minecraft:the_end=2", "minecraft:the_end=1"), expected, *phases],
                2,
            )
        )

    def test_m3_world_domain_evidence_allows_only_idle_timeout_entity_omissions(self):
        dimensions = smoke_module.M3_WORLD_TICK_DISPATCH_IDS
        dimension_ticks = {dimension: 350 for dimension in dimensions}
        summary = m3_world_domain_summary_line(
            350,
            dimension_ticks,
            {
                ("minecraft:the_end", "entities"): 300,
                ("minecraft:the_end", "block_entities"): 300,
                ("minecraft:the_nether", "entities"): 300,
                ("minecraft:the_nether", "block_entities"): 300,
            },
        )
        dispatch = m3_world_dispatch_summary_line(350, dimension_ticks)
        phases = m3_world_domain_phase_lines(dimensions)
        expected = m3_world_dispatch_expected_line(dimensions)
        self.assertTrue(m3_world_domain_evidence_matches([summary, dispatch, expected, *phases], 350))

        required_omission = summary.replace("minecraft:the_end/raids=350", "minecraft:the_end/raids=349")
        self.assertFalse(
            m3_world_domain_evidence_matches([required_omission, dispatch, expected, *phases], 350)
        )
        optional_overcount = summary.replace("minecraft:the_end/entities=300", "minecraft:the_end/entities=351")
        self.assertFalse(
            m3_world_domain_evidence_matches([optional_overcount, dispatch, expected, *phases], 350)
        )

        unproven_debug_omission = summary.replace(
            "minecraft:the_nether/block_ticks=350", "minecraft:the_nether/block_ticks=0"
        )
        self.assertFalse(
            m3_world_domain_evidence_matches([unproven_debug_omission, dispatch, expected, *phases], 350)
        )

        unpaired_debug_omission = summary.replace(
            "minecraft:the_nether/fluid_ticks=350", "minecraft:the_nether/fluid_ticks=0"
        )
        self.assertFalse(
            m3_world_domain_evidence_matches([unpaired_debug_omission, dispatch, expected, *phases], 350)
        )

        unpaired_idle_omission = summary.replace("minecraft:the_end/entities=300", "minecraft:the_end/entities=299")
        self.assertFalse(
            m3_world_domain_evidence_matches([unpaired_idle_omission, dispatch, expected, *phases], 350)
        )

    def test_m3_world_domain_and_dispatch_evidence_follow_captured_vanilla_world_order(self):
        dimensions = (
            "minecraft:overworld",
            "minecraft:the_nether",
            "minecraft:the_end",
        )
        dimension_ticks = {dimension: 2 for dimension in dimensions}
        expected = m3_world_dispatch_expected_line(dimensions)
        dispatch = m3_world_dispatch_summary_line(2, dimension_ticks)
        domains = m3_world_domain_summary_line(2, dimension_ticks)
        phases = m3_world_domain_phase_lines(dimensions)
        dispatch_boundaries = [
            f"RS_FABRIC_M3_WORLD_DISPATCH sequence=1 index={index} boundary={boundary} dimension={dimension}"
            for index, dimension in enumerate(dimensions)
            for boundary in ("begin", "end")
        ]
        evidence = [domains, dispatch, expected, *dispatch_boundaries, *phases]

        self.assertTrue(m3_world_dispatch_evidence_matches(evidence, 2))
        self.assertTrue(m3_world_domain_evidence_matches(evidence, 2))
        self.assertFalse(
            m3_world_dispatch_evidence_matches(
                [domains, dispatch, m3_world_dispatch_expected_line(dimensions[::-1]), *dispatch_boundaries, *phases],
                2,
            )
        )

    def test_m3_world_dispatch_summary_requires_canonical_counts_and_trusted_prefix(self):
        line = (
            "RS_FABRIC_M3_WORLD_DISPATCH_SUMMARY server_ticks=2 world_ticks=6 "
            "dimension_counts=minecraft:the_end=2|minecraft:the_nether=2|minecraft:overworld=2"
        )
        expected = (
            2,
            6,
            {
                "minecraft:the_end": 2,
                "minecraft:the_nether": 2,
                "minecraft:overworld": 2,
            },
        )
        self.assertEqual(expected, parse_m3_world_dispatch_summary(line))
        self.assertEqual(
            expected,
            parse_m3_world_dispatch_summary(
                f"[19:18:59] [Server thread/INFO] (Minecraft) [STDOUT]: {line}"
            ),
        )
        self.assertIsNone(
            parse_m3_world_dispatch_summary(f"untrusted-prefix [STDOUT]: {line}")
        )
        self.assertIsNone(parse_m3_world_dispatch_summary(line.replace("server_ticks=2", "server_ticks=02")))
        self.assertIsNone(parse_m3_world_dispatch_summary(line.replace("the_end=2", "the_end=02")))
        self.assertIsNone(parse_m3_world_dispatch_summary(line.replace("minecraft:overworld=2", "minecraft:the_end=2")))

    def test_m3_world_dispatch_evidence_requires_all_default_worlds_in_exact_order(self):
        dimensions = smoke_module.M3_WORLD_TICK_DISPATCH_IDS
        summary = (
            "RS_FABRIC_M3_WORLD_DISPATCH_SUMMARY server_ticks=2 world_ticks=6 "
            "dimension_counts=minecraft:the_end=2|minecraft:the_nether=2|minecraft:overworld=2"
        )
        expected = (
            "RS_FABRIC_M3_WORLD_DISPATCH_EXPECTED sequence=1 count=3 "
            "dimensions=minecraft:overworld|minecraft:the_end|minecraft:the_nether"
        )
        dispatch = [
            f"RS_FABRIC_M3_WORLD_DISPATCH sequence=1 index={index} boundary={boundary} dimension={dimension}"
            for index, dimension in enumerate(dimensions)
            for boundary in ("begin", "end")
        ]
        evidence = [summary, expected, *dispatch]
        self.assertTrue(m3_world_dispatch_evidence_matches(evidence, 2))
        self.assertFalse(m3_world_dispatch_evidence_matches([summary, expected, *dispatch[:-1]], 2))
        self.assertFalse(m3_world_dispatch_evidence_matches([summary, expected, *reversed(dispatch)], 2))
        self.assertFalse(m3_world_dispatch_evidence_matches(evidence, 3))
        self.assertFalse(
            m3_world_dispatch_evidence_matches(
                [summary.replace("world_ticks=6", "world_ticks=5"), expected, *dispatch], 2
            )
        )
        self.assertFalse(
            m3_world_dispatch_evidence_matches(
                [summary.replace("minecraft:the_end=2", "minecraft:the_end=1"), expected, *dispatch], 2
            )
        )
        self.assertFalse(
            m3_world_dispatch_evidence_matches(
                [summary, expected.replace("minecraft:the_nether", "minecraft:custom_dimension"), *dispatch], 2
            )
        )

    def test_java_world_authority_smoke_rejects_mixed_modes(self):
        with self.assertRaisesRegex(ValueError, "requires only --m3-player-action"):
            run_smoke(
                m3_tick_gate=True,
                m3_player_action=True,
                m3_java_world_authority_ticks=True,
            )

    def test_java_world_authority_supports_only_action_or_full_persistence_sequence(self):
        action_modes = selected_smoke_modes(m3_player_action=True)
        persistence_modes = selected_smoke_modes(m3_player_persistence=True)
        mixed_modes = selected_smoke_modes(m3_player_action=True, m3_player_persistence=True)
        self.assertTrue(m3_java_world_authority_mode_sequence_supported(action_modes))
        self.assertEqual(
            ("m3-player-persistence-seed", "m3-player-persistence-reload"),
            persistence_modes,
        )
        self.assertTrue(m3_java_world_authority_mode_sequence_supported(persistence_modes))
        self.assertFalse(m3_java_world_authority_mode_sequence_supported(mixed_modes))
        self.assertFalse(
            m3_java_world_authority_mode_sequence_supported(("m3-player-persistence-seed",))
        )

    def test_m3_world_phase_count_requires_one_canonical_decimal_value(self):
        self.assertEqual(971, parse_m3_world_phase_count("RS_FABRIC_M3_TICK_PHASE_COUNTS world=971"))
        self.assertIsNone(parse_m3_world_phase_count("RS_FABRIC_M3_TICK_PHASE_COUNTS world=0971"))
        self.assertIsNone(parse_m3_world_phase_count("RS_FABRIC_M3_TICK_PHASE_COUNTS world=one"))

    def test_m3_stop_completion_follows_java_release_and_rust_cleanup(self):
        self.assertTrue(
            markers_are_ordered(
                "java refs released rust callback complete scenario complete",
                ("java refs released", "rust callback complete", "scenario complete"),
            )
        )
        self.assertFalse(
            markers_are_ordered(
                "rust callback complete java refs released scenario complete",
                ("java refs released", "rust callback complete", "scenario complete"),
            )
        )
        self.assertFalse(
            markers_are_ordered(
                "java refs released scenario complete",
                ("java refs released", "rust callback complete", "scenario complete"),
            )
        )

    def test_m3_disconnect_reload_matches_mount_tree_in_relaunched_jvm(self):
        manifest = {
            "player_uuid": "8d0c12d3-b23f-3fb5-8c8f-0685cf229bf0",
            "vehicle_uuid": "74fd278e-12c8-43aa-bd4c-496a7e071d93",
            "passenger_uuid": "5c0d703f-03fe-4286-a5da-382c059e2408",
        }
        launch = "RS_FABRIC_PHASE4_JVM_STARTED mode=m3-rust-world-time"
        restored = (
            "RS_FABRIC_M3_ROOT_VEHICLE_RESTORED "
            "uuid=8d0c12d3-b23f-3fb5-8c8f-0685cf229bf0 mounted=true "
            "vehicle=minecraft:boat vehicle_uuid=74fd278e-12c8-43aa-bd4c-496a7e071d93 "
            "attached_uuid=74fd278e-12c8-43aa-bd4c-496a7e071d93 "
            "pig_passenger_uuid=5c0d703f-03fe-4286-a5da-382c059e2408"
        )

        self.assertTrue(m3_disconnect_root_vehicle_restore_matches(f"{launch} {restored}", manifest))
        self.assertFalse(m3_disconnect_root_vehicle_restore_matches(f"{restored} {launch}", manifest))
        self.assertFalse(
            m3_disconnect_root_vehicle_restore_matches(
                f"{launch} {restored.replace(manifest['passenger_uuid'], '00000000-0000-0000-0000-000000000000')}",
                manifest,
            )
        )

    def test_m3_failure_allows_only_one_already_granted_tick_to_drain(self):
        self.assertTrue(m3_failure_drain_is_bounded(80, 80))
        self.assertTrue(m3_failure_drain_is_bounded(80, 81))
        self.assertFalse(m3_failure_drain_is_bounded(80, 79))
        self.assertFalse(m3_failure_drain_is_bounded(80, 82))

    def test_m3_region_write_crash_requires_exact_write_before_halt_and_no_durable_receipt(self):
        digest = "c" * 64
        intent = (
            "RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision=2 chunk_x=0 chunk_z=0 "
            f"file_force=true directory_force=true digest={digest}"
        )
        forced_region = (
            "RS_FABRIC_M3_REGION_WRITE_FORCED revision=2 chunk_x=0 chunk_z=0 "
            f"file_force=true directory_force=true digest={digest}"
        )
        target_write = (
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=0 chunk_z=0 "
            "region_file_force=true region_directory_force=true"
        )
        halt = (
            "RS_FABRIC_M3_REGION_WRITE_CRASH_HALT exit=76 region_write_complete=true "
            "region_file_force=true region_directory_force=true participant_commit_recorded=false "
            "chunk_x=0 chunk_z=0"
        )
        valid = "\n".join(
            (
                "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=4 chunk_z=5",
                "RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_WAITING acknowledged_ticks=1 required_ticks=2",
                "RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_READY acknowledged_ticks=2 required_ticks=2",
                intent,
                forced_region,
                target_write,
                halt,
            )
        )
        self.assertTrue(m3_region_write_crash_evidence_matches(valid, 76))
        self.assertFalse(m3_region_write_crash_evidence_matches(valid, 0))
        self.assertFalse(
            m3_region_write_crash_evidence_matches(
                valid.replace("acknowledged_ticks=1 required_ticks=2", "acknowledged_ticks=0 required_ticks=2"),
                76,
            )
        )
        self.assertFalse(m3_region_write_crash_evidence_matches(valid.replace(forced_region, ""), 76))
        volatile_receipt = valid.replace(
            halt,
            "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ACCEPTED sequence=1 revision=42 "
            "live_applied=true durable=false\n" + halt,
        )
        self.assertTrue(m3_region_write_crash_evidence_matches(volatile_receipt, 76))
        durable_receipt = valid.replace(
            halt,
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=world sequence=1 revision=2 "
            "dimension=minecraft:overworld position=0,80,0 after=minecraft:gold_block "
            "after_state_id=2091 flush=true durable=true\n" + halt,
        )
        self.assertFalse(m3_region_write_crash_evidence_matches(durable_receipt, 76))
        self.assertFalse(
            m3_region_write_crash_evidence_matches(
                valid.replace(
                    halt,
                    "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence=1 revision=42 "
                    "durable_revision=42\n" + halt,
                ),
                76,
            )
        )

    def test_player_action_region_crashes_use_their_action_specific_validator(self):
        self.assertTrue(m3_should_validate_generic_region_write_crash(True, None))
        self.assertFalse(m3_should_validate_generic_region_write_crash(False, None))
        self.assertFalse(m3_should_validate_generic_region_write_crash(True, "region-write-crash"))
        self.assertFalse(
            m3_should_validate_generic_region_write_crash(True, "callback-region-write-crash")
        )
        self.assertFalse(m3_should_validate_generic_region_write_crash(True, "region-write-reload"))

    def test_m3_success_and_denial_are_isolated_scenarios(self):
        self.assertTrue(
            m3_rust_world_time_mode_sequence_supported(
                (smoke_module.M3_PLAYER_FABRIC_MOD_MODE,)
            )
        )
        self.assertFalse(
            m3_rust_world_time_mode_sequence_supported((smoke_module.M3_PLAYER_ACTION_MODE,))
        )
        self.assertFalse(
            m3_rust_world_time_mode_sequence_supported(
                (smoke_module.M3_PLAYER_FABRIC_MOD_MODE, "m3-tick-gate")
            )
        )
        self.assertEqual(("m3-tick-gate",), selected_smoke_modes(m3_tick_gate=True))
        self.assertEqual(
            ("m3-tick-gate",),
            selected_smoke_modes(m3_rust_world_time_scheduled_event_write=True),
        )
        self.assertEqual(
            (smoke_module.M3_RUST_WORLD_TIME_FINISH_FAILURE_MODE,),
            selected_smoke_modes(m3_rust_world_time_unknown_scheduled_event_write=True),
        )
        with self.assertRaisesRegex(ValueError, "unknown scheduled-event world-time callback write"):
            selected_smoke_modes(
                m3_rust_world_time_unknown_scheduled_event_write=True,
                m3_player_action=True,
            )
        with self.assertRaisesRegex(ValueError, "scheduled-event world-time callback write"):
            selected_smoke_modes(
                m3_rust_world_time_scheduled_event_write=True,
                m3_player_action=True,
            )
        self.assertEqual(
            ("m3-tick-gate",),
            selected_smoke_modes(m3_chunk_serializer_failure=True),
        )
        self.assertEqual(
            ("m3-tick-gate",),
            selected_smoke_modes(m3_tick_gate=True, m3_chunk_serializer_failure=True),
        )
        self.assertEqual(("m3-tick-gate-deny",), selected_smoke_modes(m3_tick_gate_deny=True))
        self.assertEqual(
            (smoke_module.M3_RUST_WORLD_TIME_FINISH_FAILURE_MODE,),
            selected_smoke_modes(
                m3_tick_gate=True,
                m3_rust_world_time_finish_failure=True,
            ),
        )
        self.assertEqual(
            (smoke_module.M3_RUST_WORLD_TIME_FINISH_FAILURE_MODE,),
            selected_smoke_modes(m3_rust_world_time_disconnect_failure=True),
        )
        self.assertEqual(
            (smoke_module.M3_RUST_WORLD_TIME_FINISH_FAILURE_MODE,),
            selected_smoke_modes(m3_rust_world_time_callback_write=True),
        )
        self.assertEqual(
            (
                smoke_module.M3_RUST_WORLD_TIME_FINISH_FAILURE_MODE,
                smoke_module.M3_RUST_WORLD_TIME_FAILURE_RELOAD_MODE,
            ),
            selected_smoke_modes(m3_rust_world_time_failure_reload=True),
        )
        self.assertEqual(
            (
                smoke_module.M3_RUST_WORLD_TIME_FINISH_FAILURE_MODE,
                smoke_module.M3_RUST_WORLD_TIME_FAILURE_RELOAD_MODE,
            ),
            selected_smoke_modes(m3_rust_world_time_state_divergence=True),
        )
        persistence_modes = (
            smoke_module.M3_RUST_WORLD_TIME_PERSISTENCE_SEED_MODE,
            smoke_module.M3_RUST_WORLD_TIME_PERSISTENCE_RELOAD_MODE,
        )
        self.assertEqual(persistence_modes, selected_smoke_modes(m3_rust_world_time_persistence=True))
        self.assertEqual(
            persistence_modes,
            selected_smoke_modes(m3_tick_gate=True, m3_rust_world_time_persistence=True),
        )
        with self.assertRaisesRegex(ValueError, "isolated M3 success/reload probe"):
            selected_smoke_modes(m3_rust_world_time_persistence=True, m3_player_action=True)
        with self.assertRaisesRegex(ValueError, "isolated M3 success/reload probe"):
            selected_smoke_modes(m3_rust_world_time_persistence=True, m3_tick_gate_deny=True)
        with self.assertRaisesRegex(ValueError, "require --m3-rust-world-time-domain"):
            run_smoke(m3_rust_world_time_persistence=True)
        with self.assertRaisesRegex(ValueError, "isolated M3 scenario"):
            selected_smoke_modes(m3_rust_world_time_failure_reload=True, m3_player_action=True)
        with self.assertRaisesRegex(ValueError, "require --m3-rust-world-time-domain"):
            run_smoke(m3_rust_world_time_failure_reload=True)
        with self.assertRaisesRegex(ValueError, "require --m3-rust-world-time-domain"):
            run_smoke(m3_rust_world_time_state_divergence=True)
        with self.assertRaisesRegex(ValueError, "require --m3-rust-world-time-domain"):
            run_smoke(m3_rust_world_time_callback_write=True)
        with self.assertRaisesRegex(ValueError, "isolated failure-reload probe"):
            selected_smoke_modes(
                m3_rust_world_time_state_divergence=True,
                m3_rust_world_time_finish_failure=True,
            )
        self.assertEqual(
            ("m3-tick-gate", smoke_module.M3_RUST_WORLD_TIME_DISCONNECT_RELOAD_MODE),
            selected_smoke_modes(
                m3_tick_gate=True,
                m3_rust_world_time_disconnect_save=True,
            ),
        )
        with self.assertRaisesRegex(ValueError, "mutually exclusive"):
            selected_smoke_modes(
                m3_rust_world_time_finish_failure=True,
                m3_rust_world_time_disconnect_save=True,
            )
        self.assertEqual(
            ("m3-tick-gate", "m3-tick-gate-deny"),
            selected_smoke_modes(m3_tick_gate=True, m3_tick_gate_deny=True),
        )
        self.assertEqual(
            (smoke_module.M3_WORLD_COMMIT_RESTART_SEED_MODE, smoke_module.M3_WORLD_COMMIT_RESTART_RELOAD_MODE),
            selected_smoke_modes(m3_world_commit_restart=True),
        )
        self.assertEqual(
            (
                smoke_module.M3_WORLD_COMMIT_FORCE_FAILURE_MODE,
                smoke_module.M3_WORLD_COMMIT_FORCE_FAILURE_RELOAD_MODE,
            ),
            selected_smoke_modes(m3_region_force_failure_restart=True),
        )
        self.assertEqual(
            (
                smoke_module.M3_WORLD_COMMIT_WORKER_FAILURE_MODE,
                smoke_module.M3_WORLD_COMMIT_WORKER_FAILURE_RELOAD_MODE,
            ),
            selected_smoke_modes(m3_region_worker_failure_restart=True),
        )
        self.assertEqual(
            (
                smoke_module.M3_WORLD_COMMIT_RESTART_SEED_MODE,
                smoke_module.M3_WORLD_COMMIT_RESTART_RELOAD_MODE,
            ),
            selected_smoke_modes(m3_region_worker_delay_restart=True),
        )
        self.assertFalse(
            m3_tick_gate_protocol_probe_should_run("m3-tick-gate", region_worker_delay=True)
        )
        self.assertTrue(
            m3_tick_gate_protocol_probe_should_run("m3-tick-gate", region_worker_delay=False)
        )
        self.assertTrue(
            m3_tick_gate_protocol_probe_should_run("m3-tick-gate-deny", region_worker_delay=True)
        )
        with self.assertRaisesRegex(ValueError, "isolated"):
            selected_smoke_modes(m3_region_worker_delay_restart=True, m3_world_commit_restart=True)
        self.assertEqual(
            (
                smoke_module.M3_WORLD_COMMIT_CRASH_MODE,
                smoke_module.M3_WORLD_COMMIT_CRASH_RELOAD_MODE,
                smoke_module.M3_WORLD_COMMIT_QUEUED_CRASH_MODE,
                smoke_module.M3_WORLD_COMMIT_QUEUED_CRASH_RELOAD_MODE,
                smoke_module.M3_WORLD_COMMIT_REGION_WRITE_CRASH_MODE,
                smoke_module.M3_WORLD_COMMIT_REGION_WRITE_CRASH_RELOAD_MODE,
            ),
            selected_smoke_modes(m3_chunk_serializer_crash_restart=True),
        )
        self.assertEqual(
            (
                smoke_module.M3_WORLD_COMMIT_RESTART_SEED_MODE,
                smoke_module.M3_WORLD_COMMIT_CROSS_TARGET_QUEUED_CRASH_MODE,
                smoke_module.M3_WORLD_COMMIT_CROSS_TARGET_QUEUED_RELOAD_MODE,
                smoke_module.M3_WORLD_COMMIT_RESTART_SEED_MODE,
                smoke_module.M3_WORLD_COMMIT_CROSS_TARGET_REGION_WRITE_CRASH_MODE,
                smoke_module.M3_WORLD_COMMIT_CROSS_TARGET_REGION_WRITE_RELOAD_MODE,
            ),
            selected_smoke_modes(m3_tick_gate=True, m3_world_commit_cross_target_crash_recovery=True),
        )
        with self.assertRaises(ValueError):
            selected_smoke_modes(m3_tick_gate=True, include_phase5=True)

    def test_m3_region_worker_delay_binds_exact_async_write_and_rejects_server_thread_join(self):
        region = "/fixture/world/region/r.-1.0.mca"
        text = (
            "RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision=1\n"
            "RS_FABRIC_M3_REGION_WRITE_FAULT_ARMED chunk_x=-13 chunk_z=24 region=" + region + "\n"
            "RS_FABRIC_M3_REGION_WRITE_FAULT_TARGET_CHUNK_ACTIVE chunk_x=-13 chunk_z=24 region="
            + region
            + "\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite "
            "delay_ms=52000 target=" + region + " monotonic_ns=1000000000\n"
            '"Server thread" #82 prio=8 elapsed=40s runnable\n'
            "   java.lang.Thread.State: RUNNABLE\n"
            "\tat net.minecraft.server.MinecraftServer.tick(MinecraftServer.java:847)\n\n"
            '"IO-Worker-1" #83 prio=8 elapsed=40s runnable\n'
            "   java.lang.Thread.State: RUNNABLE\n"
            "\tat sun.nio.ch.FileDispatcherImpl.pwrite0(Native Method)\n"
            "RS_FABRIC_M3_REGION_WRITE_ASYNC_QUEUED chunk_x=-13 chunk_z=24 "
            "storage_worker_batch_future=true exact_marker_included=true server_thread_wait=false\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD interface=pwrite "
            "delay_ms=52000 target=" + region + " monotonic_ns=53000000000\n"
            "RS_FABRIC_M3_REGION_WRITE_FORCED revision=1\n"
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=-13 chunk_z=24 "
            "storage_worker_batch_future_completed=true region_file_force=true "
            "region_directory_force=true region_readback=true region_durability_worker=true "
            "final_storage_worker_batch_future_completed=true server_thread_wait=false\n"
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT sequence=2 revision=1 durable=true\n"
        )

        self.assertTrue(m3_delay_server_thread_dump_captured(text))
        self.assertTrue(m3_region_worker_delay_probe_matches(text, region, (-13, 24)))
        self.assertFalse(m3_region_worker_delay_probe_matches(text, "/fixture/world/region/r.0.0.mca", (-13, 24)))
        self.assertFalse(m3_region_worker_delay_probe_matches(text, region, (0, 0)))
        self.assertFalse(m3_region_worker_delay_probe_matches(text.replace("delay_ms=52000", "delay_ms=51999"), region, (-13, 24)))
        self.assertFalse(
            m3_region_worker_delay_probe_matches(
                text.replace("monotonic_ns=53000000000", "monotonic_ns=999999999"), region, (-13, 24)
            )
        )
        self.assertFalse(
            m3_region_worker_delay_probe_matches(
                text.replace("monotonic_ns=1000000000", "monotonic_ns=0"), region, (-13, 24)
            )
        )
        self.assertFalse(m3_region_worker_delay_probe_matches(text + "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED\n", region, (-13, 24)))
        joined = text.replace(
            '"Server thread" #82 prio=8 elapsed=40s runnable',
            '"Server thread" #82 prio=8 elapsed=40s waiting',
        ).replace(
            "   java.lang.Thread.State: RUNNABLE\n"
            "\tat net.minecraft.server.MinecraftServer.tick(MinecraftServer.java:847)",
            "   java.lang.Thread.State: WAITING (parking)\n"
            "\tat java.util.concurrent.CompletableFuture.join(CompletableFuture.java:2117)\n"
            "\tat net.minecraft.world.storage.StorageIoWorker.completeAll(StorageIoWorker.java:107)",
        )
        self.assertFalse(m3_region_worker_delay_probe_matches(joined, region, (-13, 24)))

    def test_m3_distinct_durable_sessions_require_owner_and_peer_keepalives_during_delay(self):
        text = (
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=JAVA_REGION_WORKER "
            "interface=RegionFile.writeChunk delay_ms=52000 "
            "target=/fixture/world/region/r.0.0.mca monotonic_ns=1000000000\n"
            "RS_FABRIC_M3_KEEPALIVE_BYPASS_FORWARDED generation=1 owner=1 frame_bytes=10\n"
            "RS_FABRIC_M3_KEEPALIVE_BYPASS_FORWARDED generation=2 owner=1 frame_bytes=10\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=JAVA_REGION_WORKER "
            "interface=RegionFile.writeChunk delay_ms=52000 "
            "target=/fixture/world/region/r.0.0.mca monotonic_ns=54000000000\n"
        )
        client_outputs = (
            "LOGIN_AND_CHUNKS_OK login_success=1\n"
            "M3_PLAYER_BLOCK_BREAK_OK position=(1, 2, 3)\n",
            "LOGIN_AND_CHUNKS_OK login_success=1\n"
            "M3_PLAYER_BLOCK_BREAK_OK position=(2, 2, 3)\n",
        )
        self.assertTrue(m3_durable_distinct_session_keepalive_matches(text, client_outputs))
        self.assertFalse(
            m3_durable_distinct_session_keepalive_matches(
                text.replace("generation=2 owner=1", "generation=3 owner=1"), client_outputs
            )
        )
        self.assertFalse(
            m3_durable_distinct_session_keepalive_matches(
                text, (client_outputs[0], "LOGIN_AND_CHUNKS_OK login_success=1\n")
            )
        )
        self.assertFalse(m3_durable_distinct_session_keepalive_matches(text, None))

    def test_m3_shutdown_region_delay_binds_exact_durable_chunk_and_completed_shutdown(self):
        region = "/fixture/world/region/r.0.0.mca"
        text = (
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=fixture sequence=369 revision=1 "
            "dimension=minecraft:overworld position=154,65,9 after=minecraft:air after_state_id=0 "
            "digest=fixture durable=true\n"
            "RS_FABRIC_M3_SHUTDOWN_REGION_WRITE_PROBE_BEGIN\n"
            "RS_FABRIC_M3_SHUTDOWN_REGION_CHUNK_SAVE_REQUESTED sequence=369 revision=1 "
            "position=154,65,9 chunk_x=9 chunk_z=0 block=minecraft:air previously_dirty=false "
            "forced_shutdown_serialization=true\n"
            "RS_FABRIC_M3_SHUTDOWN_REGION_WRITE_FAULT_ARMED sequence=369 revision=1 "
            "position=154,65,9 chunk_x=9 chunk_z=0 region=" + region + "\n"
            "RS_FABRIC_M3_REGION_WRITE_FAULT_TARGET_CHUNK_ACTIVE chunk_x=9 chunk_z=0 region="
            + region
            + "\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=pwrite64 "
            "delay_ms=52000 target=" + region + " monotonic_ns=1000000000\n"
            '"Server thread" #82 prio=8 elapsed=40s runnable\n'
            "   java.lang.Thread.State: RUNNABLE\n"
            "\tat net.minecraft.world.ChunkSerializer.serialize(ChunkSerializer.java:300)\n"
            "\tat net.minecraft.server.world.ThreadedAnvilChunkStorage.save(ThreadedAnvilChunkStorage.java:700)\n"
            "\tat net.minecraft.server.world.ThreadedAnvilChunkStorage.unloadChunks(ThreadedAnvilChunkStorage.java:520)\n"
            "\tat net.minecraft.server.world.ServerChunkManager.tick(ServerChunkManager.java:329)\n"
            "\tat net.minecraft.server.MinecraftServer.shutdown(MinecraftServer.java:234)\n\n"
            '"IO-Worker-1" #83 prio=8 elapsed=40s runnable\n'
            "   java.lang.Thread.State: RUNNABLE\n"
            "\tat sun.nio.ch.FileDispatcherImpl.pwrite0(Native Method)\n"
            "\tat net.minecraft.world.storage.RegionFile.writeChunk(RegionFile.java:500)\n"
            "\tat net.minecraft.world.storage.StorageIoWorker.write(StorageIoWorker.java:300)\n"
            "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD interface=pwrite64 "
            "delay_ms=52000 target=" + region + " monotonic_ns=53000000000\n"
            "ThreadedAnvilChunkStorage: All dimensions are saved\n"
            "RS_FABRIC_M3_SHUTDOWN_REGION_WRITE_PROBE_COMPLETE\n"
            "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=true server_thread=true\n"
        )

        self.assertTrue(m3_shutdown_region_write_delay_probe_matches(text, region, (154, 65, 9)))
        ticking_stack = text.replace(
            "\tat net.minecraft.world.ChunkSerializer.serialize(ChunkSerializer.java:300)\n"
            "\tat net.minecraft.server.world.ThreadedAnvilChunkStorage.save(ThreadedAnvilChunkStorage.java:700)\n"
            "\tat net.minecraft.server.world.ThreadedAnvilChunkStorage.unloadChunks(ThreadedAnvilChunkStorage.java:520)\n"
            "\tat net.minecraft.server.world.ServerChunkManager.tick(ServerChunkManager.java:329)\n"
            "\tat net.minecraft.server.MinecraftServer.shutdown(MinecraftServer.java:234)\n\n",
            "\tat net.minecraft.server.world.ThreadedAnvilChunkStorage.unloadChunks(ThreadedAnvilChunkStorage.java:520)\n"
            "\tat net.minecraft.server.world.ThreadedAnvilChunkStorage.tick(ThreadedAnvilChunkStorage.java:600)\n"
            "\tat net.minecraft.server.world.ServerChunkManager.tick(ServerChunkManager.java:329)\n"
            "\tat net.minecraft.server.MinecraftServer.shutdown(MinecraftServer.java:234)\n\n",
        )
        self.assertTrue(m3_shutdown_region_write_delay_probe_matches(ticking_stack, region, (154, 65, 9)))
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                ticking_stack.replace(
                    "net.minecraft.server.world.ThreadedAnvilChunkStorage.tick",
                    "other.ThreadedAnvilChunkStorage.tick",
                ),
                region,
                (154, 65, 9),
            )
        )
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                ticking_stack.replace(
                    "net.minecraft.server.world.ThreadedAnvilChunkStorage.tick(ThreadedAnvilChunkStorage.java:600)\n"
                    "\tat net.minecraft.server.world.ServerChunkManager.tick(ServerChunkManager.java:329)",
                    "net.minecraft.server.world.ServerChunkManager.tick(ServerChunkManager.java:329)\n"
                    "\tat net.minecraft.server.world.ThreadedAnvilChunkStorage.tick(ThreadedAnvilChunkStorage.java:600)",
                ),
                region,
                (154, 65, 9),
            )
        )
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                text.replace("previously_dirty=false", "previously_dirty=true", 1),
                region,
                (154, 65, 9),
            )
        )
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(text, "/fixture/world/region/r.1.0.mca", (154, 65, 9))
        )
        self.assertFalse(m3_shutdown_region_write_delay_probe_matches(text, region, (153, 65, 9)))
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                text.replace("monotonic_ns=53000000000", "monotonic_ns=52999999999"), region, (154, 65, 9)
            )
        )
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                text.replace("chunk_x=9 chunk_z=0", "chunk_x=8 chunk_z=0", 1), region, (154, 65, 9)
            )
        )
        saved_before_delay_only = text.replace(
            "ThreadedAnvilChunkStorage: All dimensions are saved\n", ""
        ).replace(
            "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED ",
            "ThreadedAnvilChunkStorage: All dimensions are saved\nRS_FABRIC_M3_REGION_WRITE_DELAY_STARTED ",
        )
        self.assertFalse(m3_shutdown_region_write_delay_probe_matches(saved_before_delay_only, region, (154, 65, 9)))
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                text.replace("net.minecraft.world.storage.RegionFile.writeChunk", "other.Write"), region, (154, 65, 9)
            )
        )
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                text.replace("net.minecraft.server.MinecraftServer.shutdown", "other.Server.shutdown"),
                region,
                (154, 65, 9),
            )
        )
        joining_stack = (
            '"Server thread" #82 prio=8 elapsed=40s waiting\n'
            "   java.lang.Thread.State: WAITING (parking)\n"
            "\tat java.util.concurrent.CompletableFuture.join(CompletableFuture.java:2117)\n"
            "\tat net.minecraft.world.storage.VersionedChunkStorage.completeAll(VersionedChunkStorage.java:107)\n"
            "\tat net.minecraft.server.world.ThreadedAnvilChunkStorage.save(ThreadedAnvilChunkStorage.java:473)\n"
            "\tat net.minecraft.server.world.ServerChunkManager.save(ServerChunkManager.java:309)\n"
            "\tat net.minecraft.server.world.ServerWorld.save(ServerWorld.java:789)\n"
            "\tat net.minecraft.server.MinecraftServer.save(MinecraftServer.java:536)\n"
            "\tat net.minecraft.server.MinecraftServer.shutdown(MinecraftServer.java:602)\n\n"
        )
        joined_worker_dump = text.replace(
            '"Server thread" #82 prio=8 elapsed=40s runnable\n'
            "   java.lang.Thread.State: RUNNABLE\n"
            "\tat net.minecraft.world.ChunkSerializer.serialize(ChunkSerializer.java:300)\n"
            "\tat net.minecraft.server.world.ThreadedAnvilChunkStorage.save(ThreadedAnvilChunkStorage.java:700)\n"
            "\tat net.minecraft.server.world.ThreadedAnvilChunkStorage.unloadChunks(ThreadedAnvilChunkStorage.java:520)\n"
            "\tat net.minecraft.server.world.ServerChunkManager.tick(ServerChunkManager.java:329)\n"
            "\tat net.minecraft.server.MinecraftServer.shutdown(MinecraftServer.java:234)\n\n",
            joining_stack,
        )
        self.assertTrue(m3_shutdown_region_write_delay_probe_matches(joined_worker_dump, region, (154, 65, 9)))
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                joined_worker_dump.replace(
                    "net.minecraft.server.MinecraftServer.shutdown",
                    "other.MinecraftServer.shutdown",
                ),
                region,
                (154, 65, 9),
            )
        )
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                joined_worker_dump.replace(
                    "net.minecraft.world.storage.VersionedChunkStorage.completeAll",
                    "other.VersionedChunkStorage.completeAll",
                ),
                region,
                (154, 65, 9),
            )
        )
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                text.replace("net.minecraft.world.ChunkSerializer.serialize", "other.ChunkSerializer.serialize"),
                region,
                (154, 65, 9),
            )
        )
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                text.replace(
                    "net.minecraft.server.world.ThreadedAnvilChunkStorage.unloadChunks",
                    "other.ThreadedAnvilChunkStorage.unloadChunks",
                ),
                region,
                (154, 65, 9),
            )
        )
        out_of_order_shutdown = text.replace(
            "\tat net.minecraft.server.world.ServerChunkManager.tick(ServerChunkManager.java:329)\n"
            "\tat net.minecraft.server.MinecraftServer.shutdown(MinecraftServer.java:234)",
            "\tat net.minecraft.server.MinecraftServer.shutdown(MinecraftServer.java:234)\n"
            "\tat net.minecraft.server.world.ServerChunkManager.tick(ServerChunkManager.java:329)",
        )
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(out_of_order_shutdown, region, (154, 65, 9))
        )
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                text.replace("net.minecraft.world.storage.StorageIoWorker.write", "other.StorageIoWorker.write"),
                region,
                (154, 65, 9),
            )
        )
        self.assertFalse(
            m3_shutdown_region_write_delay_probe_matches(
                text.replace("ThreadedAnvilChunkStorage: All dimensions are saved\n", ""), region, (154, 65, 9)
            )
        )

    def test_m3_shutdown_region_probe_waits_after_player_session_completion(self):
        process = mock.Mock()
        process.poll.return_value = None
        reader = mock.Mock()
        reader.is_alive.return_value = True
        lines = queue.Queue()
        session_complete = "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE\n"
        probe_complete = "RS_FABRIC_M3_SHUTDOWN_REGION_WRITE_PROBE_COMPLETE\n"
        lines.put(session_complete)
        lines.put(probe_complete)
        seen = []

        result = wait_for_m3_shutdown_region_write_probe_completion(
            process,
            reader,
            lines,
            seen,
            smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
            enabled=True,
        )

        self.assertEqual(probe_complete.rstrip(), result)
        self.assertEqual([session_complete, probe_complete], seen)
        self.assertTrue(lines.empty())

    def test_m3_shutdown_region_probe_does_not_wait_if_completion_was_already_seen(self):
        probe_complete = "RS_FABRIC_M3_SHUTDOWN_REGION_WRITE_PROBE_COMPLETE\n"
        lines = queue.Queue()
        seen = [probe_complete]

        result = wait_for_m3_shutdown_region_write_probe_completion(
            None,
            None,
            lines,
            seen,
            smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
            enabled=True,
        )

        self.assertEqual(probe_complete.rstrip(), result)
        self.assertTrue(lines.empty())

    def test_m3_durable_receipt_scope_matches_the_actual_save_flush_argument(self):
        def evidence(global_flush, whole_world_flush_required="false"):
            return (
                "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT_SCOPE sequence=247 revision=247 "
                "receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier "
                f"whole_world_flush_required={whole_world_flush_required} global_flush={global_flush} "
                "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
                "participant_and_region_forced=true\n"
                "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=01234567-89ab-cdef-0123-456789abcdef "
                "sequence=247 revision=247 dimension=minecraft:overworld position=1,80,0 "
                "after=minecraft:gold_block after_state_id=2091 "
                f"global_flush={global_flush} dimension_storage_io_barrier_completed=true "
                "exact_marker_chunk_forced=true participant_readback=true participant_wal_cleared=true "
                "participant_file_force=true participant_directory_force=true region_file_force=true "
                "region_directory_force=true receipt_participant_file_force=true "
                "receipt_participant_directory_force=true receipt_region_file_force=true "
                "receipt_region_directory_force=true chunk_clean_at_region_save=true "
                "digest=" + "a" * 64 + " durable=true\n"
            )

        self.assertTrue(m3_world_commit_durable_receipt_scope_matches(evidence("false"), 247, 247))
        self.assertTrue(m3_world_commit_durable_receipt_scope_matches(evidence("true"), 247, 247))
        self.assertFalse(m3_world_commit_durable_receipt_scope_matches(evidence("true"), 247, 246))
        self.assertFalse(
            m3_world_commit_durable_receipt_scope_matches(evidence("true", "true"), 247, 247)
        )
        self.assertFalse(
            m3_world_commit_durable_receipt_scope_matches(
                evidence("true").replace("global_flush=true", "global_flush=false", 1), 247, 247
            )
        )

    def test_m3_restart_accepts_multiple_exact_monotonic_durable_receipts(self):
        world_id = "01234567-89ab-cdef-0123-456789abcdef"
        position = (1, 80, 0)
        records = ((46, 283), (170, 407), (228, 465))
        lines = []
        for sequence, revision in records:
            digest = "a" * 64
            lines.extend((
                f"RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision={revision} chunk_x=0 chunk_z=0 "
                f"file_force=true directory_force=true digest={digest}",
                f"RS_FABRIC_M3_REGION_WRITE_FORCED revision={revision} chunk_x=0 chunk_z=0 "
                f"file_force=true directory_force=true exact_chunk_readback=true "
                f"force_and_readback_worker=true server_thread_wait=false digest={digest}",
                f"RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED revision={revision} chunk_x=0 chunk_z=0 "
                "region_worker_complete=true region_file_force=true region_directory_force=true "
                "participant_file_force=true participant_directory_force=true participant_readback=true "
                f"pending_wal_cleared=true digest={digest}",
                f"RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED revision={revision} "
                f"participant_file_force=true participant_directory_force=true region_file_force=true "
                f"region_directory_force=true region_force_worker_completed=true "
                f"exact_region_chunk_readback=true digest={digest}",
                f"RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence={sequence} revision={revision} "
                f"durable_revision={revision}",
                f"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT_SCOPE sequence={sequence} revision={revision} "
                "receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier "
                "whole_world_flush_required=false global_flush=false "
                "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
                "participant_and_region_forced=true",
                f"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id={world_id} sequence={sequence} "
                f"revision={revision} dimension=minecraft:overworld position=1,80,0 "
                "after=minecraft:iron_block after_state_id=2092 global_flush=false "
                "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
                "participant_readback=true participant_wal_cleared=true participant_file_force=true "
                "participant_directory_force=true region_file_force=true region_directory_force=true "
                "receipt_participant_file_force=true receipt_participant_directory_force=true "
                "receipt_region_file_force=true receipt_region_directory_force=true "
                f"chunk_clean_at_region_save=true digest={digest} durable=true",
            ))

        evidence = "\n".join(lines)
        expected = {
            "expected_world_id": world_id,
            "expected_dimension": "minecraft:overworld",
            "expected_position": position,
            "baseline_revision": 237,
            "final_sequence": 228,
            "final_revision": 465,
        }
        self.assertTrue(m3_world_commit_durable_receipt_chain_matches(evidence, **expected))
        self.assertFalse(
            m3_world_commit_durable_receipt_chain_matches(
                evidence.replace("sequence=170 revision=407", "sequence=46 revision=407", 1), **expected
            )
        )
        self.assertFalse(
            m3_world_commit_durable_receipt_chain_matches(
                evidence.replace("durable_revision=407", "durable_revision=406", 1), **expected
            )
        )
        self.assertFalse(
            m3_world_commit_durable_receipt_chain_matches(
                evidence.replace("whole_world_flush_required=false", "whole_world_flush_required=true", 1),
                **expected,
            )
        )
        self.assertFalse(
            m3_world_commit_durable_receipt_chain_matches(
                evidence.replace("revision=407", "revision=408", 1), **expected
            )
        )
        self.assertFalse(
            m3_world_commit_durable_receipt_chain_matches(
                evidence.replace("minecraft:iron_block after_state_id=2092", "minecraft:air after_state_id=2092", 1),
                **expected,
            )
        )
        self.assertFalse(
            m3_world_commit_durable_receipt_chain_matches(
                evidence.replace("digest=" + "a" * 64, "digest=" + "g" * 64, 1), **expected
            )
        )
        self.assertFalse(
            m3_world_commit_durable_receipt_chain_matches(
                evidence + "\nRS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=malformed", **expected
            )
        )

    def test_m3_world_commit_seed_accepts_multiple_durable_receipts(self):
        world_id = "e9237a31-7475-46a3-8d81-c32f6f096b58"
        position = (1, 80, 0)
        records = (
            (56, "minecraft:iron_block", 2092),
            (180, "minecraft:iron_block", 2092),
            (235, "minecraft:gold_block", 2091),
        )
        lines = []
        for sequence, block_id, state_id in records:
            digest = f"{sequence:064x}"
            lines.extend((
                f"RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision={sequence} chunk_x=0 chunk_z=0 "
                f"file_force=true directory_force=true digest={digest}",
                f"RS_FABRIC_M3_REGION_WRITE_FORCED revision={sequence} chunk_x=0 chunk_z=0 "
                f"file_force=true directory_force=true exact_chunk_readback=true "
                f"force_and_readback_worker=true server_thread_wait=false digest={digest}",
                f"RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED revision={sequence} chunk_x=0 chunk_z=0 "
                "region_worker_complete=true region_file_force=true region_directory_force=true "
                "participant_file_force=true participant_directory_force=true participant_readback=true "
                f"pending_wal_cleared=true digest={digest}",
                f"RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED revision={sequence} "
                f"participant_file_force=true participant_directory_force=true region_file_force=true "
                f"region_directory_force=true region_force_worker_completed=true "
                f"exact_region_chunk_readback=true digest={digest}",
                f"RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence={sequence} revision={sequence} "
                f"durable_revision={sequence}",
                f"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT_SCOPE sequence={sequence} revision={sequence} "
                "receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier "
                "whole_world_flush_required=false global_flush=false "
                "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
                "participant_and_region_forced=true",
                f"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id={world_id} sequence={sequence} "
                f"revision={sequence} dimension=minecraft:overworld position=1,80,0 "
                f"after={block_id} after_state_id={state_id} global_flush=false "
                "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
                "participant_readback=true participant_wal_cleared=true participant_file_force=true "
                "participant_directory_force=true region_file_force=true region_directory_force=true "
                "receipt_participant_file_force=true receipt_participant_directory_force=true "
                f"receipt_region_file_force=true receipt_region_directory_force=true "
                f"chunk_clean_at_region_save=true digest={digest} durable=true",
            ))

        evidence = "\n".join(lines)
        expected = {
            "expected_world_id": world_id,
            "expected_position": position,
            "final_sequence": 235,
            "final_revision": 235,
            "final_block_id": "minecraft:gold_block",
            "final_state_id": 2091,
        }
        self.assertTrue(m3_world_commit_seed_receipt_chain_matches(evidence, **expected))
        self.assertFalse(
            m3_world_commit_seed_receipt_chain_matches(
                evidence, **{**expected, "final_block_id": "minecraft:iron_block"}
            )
        )
        self.assertFalse(
            m3_world_commit_seed_receipt_chain_matches(
                evidence, **{**expected, "final_sequence": 234}
            )
        )

    def test_m3_world_time_failure_reload_manifest_requires_exact_persisted_file_identity(self):
        valid = {
            "schema": 1,
            "level_name": smoke_module.M3_RUST_WORLD_TIME_FAILURE_LEVEL_NAME,
            "world_identity_sha256": "a" * 64,
            "level_data_sha256": "b" * 64,
            "region_file": "r.0.0.mca",
            "region_exists": True,
            "region_sha256": "c" * 64,
        }
        self.assertEqual(valid, validate_m3_world_time_failure_reload_manifest(valid))
        without_region = {**valid, "region_exists": False, "region_sha256": None}
        self.assertEqual(without_region, validate_m3_world_time_failure_reload_manifest(without_region))
        for invalid in (
            {**valid, "schema": True},
            {**valid, "region_exists": False},
            {**valid, "region_file": "r.1.0.mca"},
            {**valid, "region_sha256": None},
            {**valid, "level_name": "another-world"},
            {key: value for key, value in valid.items() if key != "level_name"},
            {**valid, "extra": "not allowed"},
        ):
            with self.subTest(invalid=invalid), self.assertRaisesRegex(ValueError, "invalid fields"):
                validate_m3_world_time_failure_reload_manifest(invalid)
        with tempfile.TemporaryDirectory() as temporary_directory:
            valid_path = Path(temporary_directory) / "valid.json"
            valid_path.write_text(json.dumps(valid), encoding="utf-8")
            self.assertEqual(valid, read_m3_world_time_failure_reload_manifest(valid_path))

            oversized_path = Path(temporary_directory) / "oversized.json"
            oversized_path.write_text(
                "x" * (smoke_module.MAX_M3_WORLD_TIME_FAILURE_RELOAD_MANIFEST_BYTES + 1),
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "bounded stable regular file"):
                read_m3_world_time_failure_reload_manifest(oversized_path)

            directory_path = Path(temporary_directory) / "directory"
            directory_path.mkdir()
            with self.assertRaisesRegex(ValueError, "not a regular file"):
                read_m3_world_time_failure_reload_manifest(directory_path)

            if hasattr(os, "mkfifo"):
                fifo_path = Path(temporary_directory) / "manifest.fifo"
                os.mkfifo(fifo_path)
                with self.assertRaisesRegex(ValueError, "not a regular file"):
                    read_m3_world_time_failure_reload_manifest(fifo_path)

            stable_path = Path(temporary_directory) / "stable.json"
            stable_path.write_text(json.dumps(valid), encoding="utf-8")
            replacement_path = Path(temporary_directory) / "replacement.json"
            replacement_path.write_text(json.dumps(valid), encoding="utf-8")
            original_read = smoke_module.os.read
            replaced = False

            def replace_manifest_after_open(descriptor, length):
                nonlocal replaced
                data = original_read(descriptor, length)
                if not replaced:
                    os.replace(replacement_path, stable_path)
                    replaced = True
                return data

            with mock.patch.object(smoke_module.os, "read", side_effect=replace_manifest_after_open):
                with self.assertRaisesRegex(ValueError, "changed or exceeded its bound"):
                    read_m3_world_time_failure_reload_manifest(stable_path)

            if hasattr(os, "symlink"):
                symlink_path = Path(temporary_directory) / "manifest.symlink"
                try:
                    os.symlink(valid_path, symlink_path)
                except OSError:
                    pass
                else:
                    with self.assertRaisesRegex(ValueError, "not a regular file"):
                        read_m3_world_time_failure_reload_manifest(symlink_path)

            duplicate_path = Path(temporary_directory) / "duplicate.json"
            duplicate_path.write_text(
                '{"schema":1,"schema":1,"world_identity_sha256":"'
                + "a" * 64
                + '","level_data_sha256":"'
                + "b" * 64
                + '","region_file":"r.0.0.mca","region_exists":true,"region_sha256":"'
                + "c" * 64
                + '"}',
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "duplicate key"):
                read_m3_world_time_failure_reload_manifest(duplicate_path)

    def test_m3_rust_world_time_persistence_manifest_and_observations_are_exact(self):
        valid = {
            "schema": 1,
            "level_name": smoke_module.M3_RUST_WORLD_TIME_FAILURE_LEVEL_NAME,
            "world_identity_sha256": "a" * 64,
            "level_data_sha256": "b" * 64,
            "loaded_game_time": 12,
            "loaded_day_time": 42,
            "saved_game_time": 62,
            "saved_day_time": 92,
            "rust_time_ticks": 50,
        }
        self.assertEqual(valid, validate_m3_rust_world_time_persistence_manifest(valid))
        for invalid in (
            {**valid, "schema": True},
            {**valid, "level_name": "another-world"},
            {**valid, "world_identity_sha256": "z" * 64},
            {**valid, "saved_game_time": 61},
            {**valid, "saved_day_time": 91},
            {**valid, "rust_time_ticks": 39},
            {**valid, "saved_game_time": 1 << 63, "loaded_game_time": 0, "rust_time_ticks": 1 << 63},
            {**valid, "extra": "not allowed"},
        ):
            with self.subTest(invalid=invalid), self.assertRaisesRegex(ValueError, "invalid fields"):
                validate_m3_rust_world_time_persistence_manifest(invalid)

        output = (
            "RS_FABRIC_M3_WORLD_TIME_PERSISTENCE phase=loaded dimension=minecraft:overworld "
            "game_time=12 day_time=42 server_thread=true\n"
            "RS_FABRIC_M3_WORLD_TIME_PERSISTENCE phase=saved dimension=minecraft:overworld "
            "game_time=62 day_time=92 server_thread=true\n"
        )
        self.assertEqual({"loaded": (12, 42), "saved": (62, 92)},
                         parse_m3_rust_world_time_persistence_observations(output))
        self.assertIsNone(parse_m3_rust_world_time_persistence_observations(
            output + output.splitlines()[0] + "\n"
        ))
        self.assertIsNone(parse_m3_rust_world_time_persistence_observations(
            output.replace("server_thread=true", "server_thread=false")
        ))

        with tempfile.TemporaryDirectory() as temporary_directory:
            level_path = Path(temporary_directory) / "level.dat"
            nbt_string = lambda value: len(value).to_bytes(2, "big") + value.encode("ascii")
            level_nbt = (
                b"\x0a" + nbt_string("")
                + b"\x0a" + nbt_string("Data")
                + b"\x04" + nbt_string("Time") + struct.pack(">q", 62)
                + b"\x04" + nbt_string("DayTime") + struct.pack(">q", 92)
                + b"\x00\x00"
            )
            level_path.write_bytes(gzip.compress(level_nbt))
            self.assertEqual((62, 92), read_m3_saved_level_times(level_path))

            valid_path = Path(temporary_directory) / "valid.json"
            valid_path.write_text(json.dumps(valid), encoding="utf-8")
            self.assertEqual(valid, read_m3_rust_world_time_persistence_manifest(valid_path))
            duplicate_path = Path(temporary_directory) / "duplicate.json"
            duplicate_path.write_text(
                json.dumps(valid).replace('"schema": 1,', '"schema": 1, "schema": 1,'),
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "duplicate key"):
                read_m3_rust_world_time_persistence_manifest(duplicate_path)
            oversized_path = Path(temporary_directory) / "oversized.json"
            oversized_path.write_text(
                "x" * (smoke_module.MAX_M3_WORLD_TIME_PERSISTENCE_MANIFEST_BYTES + 1),
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "bounded regular file"):
                read_m3_rust_world_time_persistence_manifest(oversized_path)
            directory_path = Path(temporary_directory) / "directory"
            directory_path.mkdir()
            with self.assertRaisesRegex(ValueError, "bounded regular file"):
                read_m3_rust_world_time_persistence_manifest(directory_path)

    def test_m3_player_action_selects_only_its_real_protocol_scenario(self):
        self.assertEqual(
            ("m3-player-action",),
            selected_smoke_modes(m3_player_action=True),
        )
        with self.assertRaises(ValueError):
            selected_smoke_modes(m3_player_action=True, include_phase5=True)

    def test_m3_player_fabric_mod_selects_only_its_event_mutation_scenario(self):
        self.assertEqual(
            (smoke_module.M3_PLAYER_FABRIC_MOD_MODE,),
            selected_smoke_modes(m3_player_fabric_mod=True),
        )
        with self.assertRaisesRegex(ValueError, "isolated scenarios"):
            selected_smoke_modes(m3_player_fabric_mod=True, include_phase5=True)

    def test_m3_player_fabric_result_state_uses_the_live_registry_id(self):
        self.assertEqual(
            1729,
            m3_player_fabric_result_state_id(
                ["RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT block=minecraft:gold_block state_id=1729"]
            ),
        )
        with self.assertRaisesRegex(AssertionError, "expected one result-state"):
            m3_player_fabric_result_state_id([])
        with self.assertRaisesRegex(AssertionError, "bounded protocol range"):
            m3_player_fabric_result_state_id(
                [
                    "RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT "
                    "block=minecraft:gold_block state_id=1048576"
                ]
            )

    def test_m3_durable_player_action_result_requires_canonical_air_state_id(self):
        self.assertEqual(
            0,
            m3_player_action_result_state_id(
                ["RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT block=minecraft:air state_id=0"],
                "minecraft:air",
            ),
        )
        with self.assertRaisesRegex(AssertionError, "canonical"):
            m3_player_action_result_state_id(
                ["RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT block=minecraft:air state_id=1"],
                "minecraft:air",
            )
        with self.assertRaisesRegex(AssertionError, "malformed"):
            m3_player_action_result_state_id(
                ["RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT block=minecraft:gold_block state_id=41"],
                "minecraft:air",
            )
        self.assertEqual(
            0,
            m3_player_action_expected_result_state_id(
                [],
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
            ),
        )
        with self.assertRaisesRegex(AssertionError, "expected one result-state"):
            m3_player_action_expected_result_state_id(
                [],
                smoke_module.M3_PLAYER_ACTION_PERSISTENCE_SEED_MODE,
                durable_commit=True,
            )

    def test_m3_player_world_snapshot_failure_selects_only_its_fault_injection_scenario(self):
        self.assertEqual(
            (smoke_module.M3_PLAYER_WORLD_SNAPSHOT_FAILURE_MODE,),
            selected_smoke_modes(m3_player_world_snapshot_failure=True),
        )
        with self.assertRaisesRegex(ValueError, "isolated scenarios"):
            selected_smoke_modes(m3_player_world_snapshot_failure=True, include_phase5=True)

    def test_m3_player_persistence_requires_seed_then_process_restart_scenarios(self):
        self.assertEqual(
            ("m3-player-persistence-seed", "m3-player-persistence-reload"),
            selected_smoke_modes(m3_player_persistence=True),
        )
        with self.assertRaises(ValueError):
            selected_smoke_modes(m3_player_persistence=True, include_phase10=True)

    def test_m3_player_reconnect_selects_only_its_real_protocol_scenario(self):
        self.assertEqual(
            ("m3-player-reconnect",),
            selected_smoke_modes(m3_player_reconnect=True),
        )
        with self.assertRaises(ValueError):
            selected_smoke_modes(m3_player_reconnect=True, include_phase5=True)

    def test_m3_player_queue_recovery_selects_only_its_bounded_protocol_scenario(self):
        self.assertEqual(
            ("m3-player-queue-recovery",),
            selected_smoke_modes(m3_player_queue_recovery=True),
        )
        with self.assertRaises(ValueError):
            selected_smoke_modes(m3_player_queue_recovery=True, include_phase5=True)

    def test_m3_player_queue_overflow_selects_only_its_fault_injection_scenario(self):
        self.assertEqual(
            (smoke_module.M3_PLAYER_QUEUE_OVERFLOW_MODE,),
            selected_smoke_modes(m3_player_queue_overflow=True),
        )
        with self.assertRaisesRegex(ValueError, "isolated scenarios"):
            selected_smoke_modes(m3_player_queue_overflow=True, include_phase5=True)

    def test_m3_player_queue_byte_overflow_selects_only_its_fault_injection_scenario(self):
        self.assertEqual(
            (smoke_module.M3_PLAYER_QUEUE_BYTE_OVERFLOW_MODE,),
            selected_smoke_modes(m3_player_queue_byte_overflow=True),
        )
        with self.assertRaisesRegex(ValueError, "isolated scenarios"):
            selected_smoke_modes(m3_player_queue_byte_overflow=True, include_phase5=True)

    def test_m3_player_queue_frame_limit_comes_from_the_runtime_readiness_log(self):
        self.assertEqual(
            (128, 8 * 1024 * 1024),
            smoke_module.m3_player_packet_queue_frame_limit(
                [
                    "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address=127.0.0.1:12345 "
                    "inbound_queue_max_frames=128 inbound_queue_max_bytes=8388608 compression=disabled"
                ]
            ),
        )
        with self.assertRaisesRegex(AssertionError, "did not advertise"):
            smoke_module.m3_player_packet_queue_frame_limit([])

    def test_m3_byte_limit_probe_uses_the_live_valence_packet_registry_id(self):
        self.assertEqual(
            47,
            smoke_module.m3_player_queue_probe_book_update_packet_id(
                [
                    "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address=127.0.0.1:12345 "
                    "inbound_queue_max_frames=128 inbound_queue_max_bytes=8388608 "
                    "queue_probe_book_update_packet_id=47 compression=disabled"
                ]
            ),
        )
        with self.assertRaisesRegex(AssertionError, "did not advertise"):
            smoke_module.m3_player_queue_probe_book_update_packet_id([])

    def test_m3_player_reconnect_evidence_requires_fresh_fully_cleaned_generations(self):
        first_uuid = "123e4567-e89b-12d3-a456-426614174000"
        second_uuid = "223e4567-e89b-12d3-a456-426614174000"
        lines = [
            "RS_FABRIC_PHASE4_SERVER_CAPTURE stage=starting runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer identity=17 thread=Server_thread",
            "RS_FABRIC_PHASE4_SERVER_CAPTURE runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer identity=17",
        ]
        lines.extend(
            (
                f"RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED generation=1 uuid={first_uuid} username=SessionAlpha",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=1 uuid={first_uuid} username=SessionAlpha",
                f"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=1 uuid={first_uuid} username=SessionAlpha players=1 remote=127.0.0.1:0 handler=net.minecraft.server.network.ServerPlayNetworkHandler",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_QUEUED waiting_for_generation=1 uuid={second_uuid} username=SessionBeta",
                "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation=1",
                "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=0 reason=Rust_transport_closed",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1 uuid={first_uuid} username=SessionAlpha rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 rust_disconnect=true java_close=true",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_DEQUEUED queued_behind_generation=1 generation=2 uuid={second_uuid} username=SessionBeta",
                f"RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED generation=2 uuid={second_uuid} username=SessionBeta",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=2 uuid={second_uuid} username=SessionBeta",
                f"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=2 uuid={second_uuid} username=SessionBeta players=1 remote=127.0.0.1:0 handler=net.minecraft.server.network.ServerPlayNetworkHandler",
                "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation=2",
                "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=2 players=0 reason=Rust_transport_closed",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=2 uuid={second_uuid} username=SessionBeta rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 rust_disconnect=true java_close=true",
            )
        )
        for generation, player_uuid, username in (
            (1, first_uuid, "SessionAlpha"),
            (2, second_uuid, "SessionBeta"),
        ):
            lines.append(
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation={generation} uuid={player_uuid} username={username} rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 rust_disconnect=true java_close=true"
            )
        lines.extend(
            (
                "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=true server_thread=true rust_dispatcher=false java_materializer=false",
                "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE",
            )
        )
        lines.append(
            "RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 required_sessions=2 generations=1,2 rust_grants=40 java_acks=40 failure=None"
        )
        evidence = "\n".join(lines)

        self.assertTrue(m3_reconnect_session_evidence(evidence, 2))
        self.assertFalse(
            m3_reconnect_session_evidence(
                evidence.replace(second_uuid, first_uuid).replace("username=SessionBeta", "username=SessionAlpha"),
                2,
            )
        )
        self.assertFalse(m3_reconnect_session_evidence(evidence.replace(second_uuid, first_uuid), 2))
        self.assertFalse(
            m3_reconnect_session_evidence(
                evidence.replace("username=SessionBeta", "username=SessionAlpha"),
                2,
            )
        )
        self.assertFalse(m3_reconnect_session_evidence(evidence.replace("generations=1,2", "generations=1,1"), 2))
        self.assertFalse(m3_reconnect_session_evidence(evidence.replace("players=0", "players=1", 1), 2))
        deferred_removal_evidence = evidence.replace(
            "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=0 reason=Rust_transport_closed\n",
            "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=1 reason=Rust_transport_closed\n",
            1,
        ).replace(
            "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=2 players=0 reason=Rust_transport_closed\n",
            "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=2 players=1 reason=Rust_transport_closed\n",
            1,
        )
        deferred_removal_evidence = deferred_removal_evidence.replace(
            f"java_outbound_bytes=3 rust_disconnect=true java_close=true\n"
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_DEQUEUED queued_behind_generation=1 generation=2 uuid={second_uuid}",
            f"java_outbound_bytes=3 rust_disconnect=true java_close=true\n"
            f"RS_FABRIC_M3_PLAYER_REMOVAL_REPLAYED sequence=10 uuid={first_uuid} mounted=false vehicle=none\n"
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_DEQUEUED queued_behind_generation=1 generation=2 uuid={second_uuid}",
            1,
        )
        deferred_removal_evidence = deferred_removal_evidence.replace(
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=2 uuid={second_uuid} "
            "username=SessionBeta rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 "
            "rust_disconnect=true java_close=true\n",
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=2 uuid={second_uuid} "
            "username=SessionBeta rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 "
            "rust_disconnect=true java_close=true\n"
            f"RS_FABRIC_M3_PLAYER_REMOVAL_REPLAYED sequence=11 uuid={second_uuid} mounted=false vehicle=none\n",
            1,
        )
        self.assertTrue(m3_reconnect_session_evidence(deferred_removal_evidence, 2))
        self.assertFalse(
            m3_reconnect_session_evidence(
                deferred_removal_evidence.replace(
                    f"RS_FABRIC_M3_PLAYER_REMOVAL_REPLAYED sequence=10 uuid={first_uuid}",
                    f"RS_FABRIC_M3_PLAYER_REMOVAL_REPLAYED sequence=10 uuid={second_uuid}",
                    1,
                ),
                2,
            )
        )
        self.assertFalse(m3_reconnect_session_evidence(evidence.replace("java_packets_to_rust=2", "java_packets_to_rust=0", 1), 2))
        self.assertFalse(m3_reconnect_session_evidence(evidence.replace("identity=17", "identity=18", 1), 2))
        self.assertFalse(m3_reconnect_session_evidence(evidence.replace("RUST_PLAYER_SESSION_RETIRED generation=1", "RUST_PLAYER_SESSION_RETIRED generation=9"), 2))
        self.assertFalse(
            m3_reconnect_session_evidence(
                evidence.replace("RS_FABRIC_M3_RUST_PLAYER_SESSION_QUEUED waiting_for_generation=1", "QUEUED_MISSING"),
                2,
            )
        )
        dequeue = (
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_DEQUEUED queued_behind_generation=1 generation=2 "
            "uuid=223e4567-e89b-12d3-a456-426614174000 username=SessionBeta"
        )
        retired = "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1"
        moved_dequeue = evidence.replace(dequeue + "\n", "").replace(
            retired,
            dequeue + "\n" + retired,
            1,
        )
        self.assertFalse(
            m3_reconnect_session_evidence(moved_dequeue, 2)
        )

    def test_m3_concurrent_player_evidence_requires_overlapping_bindings_and_serial_cleanup(self):
        evidence = self._m3_concurrent_session_evidence()
        self.assertTrue(m3_concurrent_player_session_evidence(evidence))
        prior_run = (
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address=127.0.0.1:25565 protocol=763 "
            "active_java_player_limit=1 authenticated_client_limit=1 required_sessions=1\n"
            "RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED generation=1 "
            "uuid=123e4567-e89b-12d3-a456-426614174000 username=SessionAlpha\n"
        )
        self.assertTrue(m3_concurrent_player_session_evidence(prior_run + evidence))
        beta_uuid = "223e4567-e89b-12d3-a456-426614174000"
        cancelled_start = (
            f"RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=2 uuid={beta_uuid} "
            "action=START_DESTROY_BLOCK sequence=2 position=BlockPos{x=-205, y=80, z=388} "
            "block=minecraft:glass state_id=95 exact_handler=true players=2"
        )
        transaction_aborted = (
            f"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED generation=2 uuid={beta_uuid} "
            "operation_sequence=2 idempotency_key=323e4567-e89b-12d3-a456-426614174000 "
            "position=BlockPos{x=-205, y=80, z=388}"
        )
        abort_enqueued = (
            "RS_FABRIC_M3_ACTION_ABORT_ENQUEUED_AWAITING_JAVA_CONSUMPTION generation=2 "
            "operation_sequence=2 idempotency_key=323e4567-e89b-12d3-a456-426614174000"
        )
        abort_consumed = (
            "RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA generation=2 operation_sequence=2 "
            "idempotency_key=323e4567-e89b-12d3-a456-426614174000"
        )
        committed_start = (
            f"RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=2 uuid={beta_uuid} "
            "action=START_DESTROY_BLOCK sequence=4 position=BlockPos{x=-205, y=80, z=388} "
            "block=minecraft:glass state_id=95 exact_handler=true players=2"
        )
        original_start = next(
            line
            for line in evidence.splitlines()
            if line.startswith("RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=2 ")
        )
        acknowledged_abort_evidence = evidence.replace(
            original_start,
            "\n".join((abort_enqueued, cancelled_start, transaction_aborted, abort_consumed, committed_start)),
        )
        self.assertTrue(m3_concurrent_player_session_evidence(acknowledged_abort_evidence))
        enqueue_before_receipt = acknowledged_abort_evidence.splitlines()
        enqueue_before_receipt.remove(abort_enqueued)
        first_receipt_release = next(
            index
            for index, line in enumerate(enqueue_before_receipt)
            if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ")
            and "generation=1 " in line
        )
        enqueue_before_receipt.insert(first_receipt_release, abort_enqueued)
        self.assertTrue(
            m3_concurrent_player_session_evidence("\n".join(enqueue_before_receipt))
        )
        self.assertFalse(
            m3_concurrent_player_session_evidence(
                acknowledged_abort_evidence.replace(abort_enqueued + "\n", "", 1)
            )
        )
        self.assertFalse(
            m3_concurrent_player_session_evidence(
                acknowledged_abort_evidence.replace(abort_consumed, "MISSING_ABORT_CONSUMPTION_ACK")
            )
        )
        out_of_order_abort = acknowledged_abort_evidence.splitlines()
        abort_ack_index = out_of_order_abort.index(abort_consumed)
        committed_start_index = out_of_order_abort.index(committed_start)
        out_of_order_abort.pop(abort_ack_index)
        out_of_order_abort.insert(committed_start_index, abort_consumed)
        self.assertFalse(m3_concurrent_player_session_evidence("\n".join(out_of_order_abort)))
        self.assertFalse(
            m3_concurrent_player_session_evidence(
                evidence.replace("username=SessionBeta players=2", "username=SessionBeta players=1")
            )
        )
        self.assertFalse(
            m3_concurrent_player_session_evidence(
                evidence.replace(
                    "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED tick_sequence=41",
                    "MISSING_GATE_RELEASE tick_sequence=41",
                )
            )
        )
        out_of_order = evidence.splitlines()
        first_gate_release = next(
            index
            for index, line in enumerate(out_of_order)
            if "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED " in line
            and "generation=1 " in line
        )
        beta_action_start = next(
            index
            for index, line in enumerate(out_of_order)
            if line.startswith("RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=2 ")
        )
        beta_start_line = out_of_order.pop(beta_action_start)
        out_of_order.insert(first_gate_release, beta_start_line)
        self.assertFalse(m3_concurrent_player_session_evidence("\n".join(out_of_order)))
        self.assertFalse(
            m3_concurrent_player_session_evidence(
                evidence.replace(
                    "RS_FABRIC_M3_ACTION_BACKPRESSURE_DEFERRED generation=2 owner=1 frame_bytes=4\n",
                    "",
                )
            )
        )
        self.assertFalse(
            m3_concurrent_player_session_evidence(
                evidence.replace(
                    "RS_FABRIC_M3_PLAYER_REMOVAL_REPLAYED sequence=9 "
                    "uuid=223e4567-e89b-12d3-a456-426614174000 mounted=false vehicle=none\n",
                    "",
                )
            )
        )
        self.assertFalse(
            m3_concurrent_player_session_evidence(
                evidence
                + "\nRS_FABRIC_M3_RUST_PLAYER_SESSION_QUEUED waiting_for_generation=1 "
                "uuid=223e4567-e89b-12d3-a456-426614174000 username=SessionBeta"
            )
        )

    def test_m3_queue_recovery_requires_exact_stale_identity_cleanup_before_replacement(self):
        active_uuid = "123e4567-e89b-12d3-a456-426614174000"
        replacement_uuid = "223e4567-e89b-12d3-a456-426614174000"
        stale_uuid = "323e4567-e89b-12d3-a456-426614174000"
        stale_queue = (
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_QUEUED waiting_for_generation=1 "
            f"uuid={stale_uuid} username=QueueDrop"
        )
        cleaned = (
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_QUEUE_CLEANED waiting_for_generation=1 "
            f"uuid={stale_uuid} username=QueueDrop reason=client_disconnected"
        )
        replacement_queue = (
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_QUEUED waiting_for_generation=1 "
            f"uuid={replacement_uuid} username=QueueRecovery"
        )
        recovery_evidence = (
            self._m3_reconnect_evidence()
            .replace("username=SessionBeta", "username=QueueRecovery")
            .replace(
                "RS_FABRIC_M3_RUST_PLAYER_SESSION_QUEUED waiting_for_generation=1 "
                f"uuid={replacement_uuid} username=QueueRecovery\n",
                stale_queue + "\n" + cleaned + "\n" + replacement_queue + "\n",
                1,
            )
        )

        self.assertTrue(m3_reconnect_session_evidence(recovery_evidence, 2, 1))
        self.assertFalse(m3_reconnect_session_evidence(recovery_evidence, 2))
        self.assertFalse(m3_reconnect_session_evidence(recovery_evidence.replace(cleaned + "\n", "", 1), 2, 1))
        self.assertFalse(
            m3_reconnect_session_evidence(
                recovery_evidence.replace(cleaned, cleaned.replace("QueueDrop", "Player_1"), 1),
                2,
                1,
            )
        )
        self.assertFalse(
            m3_reconnect_session_evidence(
                recovery_evidence.replace(
                    cleaned + "\n" + replacement_queue,
                    replacement_queue + "\n" + cleaned,
                    1,
                ),
                2,
                1,
            )
        )
        self.assertFalse(m3_reconnect_session_evidence(recovery_evidence, 1, 1))

    @staticmethod
    def _m3_reconnect_evidence():
        first_uuid = "123e4567-e89b-12d3-a456-426614174000"
        second_uuid = "223e4567-e89b-12d3-a456-426614174000"
        lines = [
            "RS_FABRIC_PHASE4_SERVER_CAPTURE stage=starting runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer identity=17 thread=Server_thread",
            "RS_FABRIC_PHASE4_SERVER_CAPTURE runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer identity=17",
        ]
        lines.extend(
            (
                f"RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED generation=1 uuid={first_uuid} username=SessionAlpha",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=1 uuid={first_uuid} username=SessionAlpha",
                f"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=1 uuid={first_uuid} username=SessionAlpha players=1 remote=127.0.0.1:0 handler=net.minecraft.server.network.ServerPlayNetworkHandler",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_QUEUED waiting_for_generation=1 uuid={second_uuid} username=SessionBeta",
                "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation=1",
                "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=0 reason=Rust_transport_closed",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1 uuid={first_uuid} username=SessionAlpha rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 rust_disconnect=true java_close=true",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_DEQUEUED queued_behind_generation=1 generation=2 uuid={second_uuid} username=SessionBeta",
                f"RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED generation=2 uuid={second_uuid} username=SessionBeta",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=2 uuid={second_uuid} username=SessionBeta",
                f"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=2 uuid={second_uuid} username=SessionBeta players=1 remote=127.0.0.1:0 handler=net.minecraft.server.network.ServerPlayNetworkHandler",
                "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation=2",
                "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=2 players=0 reason=Rust_transport_closed",
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=2 uuid={second_uuid} username=SessionBeta rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 rust_disconnect=true java_close=true",
            )
        )
        for generation, player_uuid, username in (
            (1, first_uuid, "SessionAlpha"),
            (2, second_uuid, "SessionBeta"),
        ):
            lines.append(
                f"RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation={generation} uuid={player_uuid} username={username} rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 rust_disconnect=true java_close=true"
            )
        lines.extend(
            (
                "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=true server_thread=true rust_dispatcher=false java_materializer=false",
                "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE",
                "RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 required_sessions=2 generations=1,2 rust_grants=40 java_acks=40 failure=None",
            )
        )
        return "\n".join(lines)

    @staticmethod
    def _m3_concurrent_session_evidence():
        first_uuid = "123e4567-e89b-12d3-a456-426614174000"
        second_uuid = "223e4567-e89b-12d3-a456-426614174000"
        lines = [
            "RS_FABRIC_PHASE4_SERVER_CAPTURE stage=starting runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer identity=17 thread=Server_thread",
            "RS_FABRIC_PHASE4_SERVER_CAPTURE runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer identity=17",
            "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address=127.0.0.1:0 protocol=763 authentication=valence active_java_player_limit=2 authenticated_client_limit=2 required_sessions=2 inbound_queue_max_frames=4096 inbound_queue_max_bytes=8388608 queue_probe_book_update_packet_id=11 compression=disabled",
            f"RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED generation=1 uuid={first_uuid} username=SessionAlpha",
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=1 uuid={first_uuid} username=SessionAlpha",
            f"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=1 uuid={first_uuid} username=SessionAlpha players=1 remote=127.0.0.1:0 handler=net.minecraft.server.network.ServerPlayNetworkHandler",
            f"RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED generation=2 uuid={second_uuid} username=SessionBeta",
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=2 uuid={second_uuid} username=SessionBeta",
            f"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=2 uuid={second_uuid} username=SessionBeta players=2 remote=127.0.0.1:0 handler=net.minecraft.server.network.ServerPlayNetworkHandler",
            "RS_FABRIC_M3_ACTION_BACKPRESSURE_OWNER generation=1 uuid=123e4567-e89b-12d3-a456-426614174000 phase=start",
            "RS_FABRIC_M3_ACTION_BACKPRESSURE_DEFERRED generation=2 owner=1 frame_bytes=4",
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED tick_sequence=41 operation_sequence=7 generation=1 position=-206,80,388 durable_receipt=true",
            f"RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=2 uuid={second_uuid} action=START_DESTROY_BLOCK sequence=1 position=BlockPos{{x=-205, y=80, z=388}} block=minecraft:glass state_id=95 exact_handler=true players=2",
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED tick_sequence=42 operation_sequence=1 generation=2 position=-205,80,388 durable_receipt=true",
            "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation=2",
            "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=2 players=2 reason=Rust_transport_closed",
            f"RS_FABRIC_M3_PLAYER_REMOVAL_REPLAYED sequence=9 uuid={second_uuid} mounted=false vehicle=none",
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=2 uuid={second_uuid} username=SessionBeta rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 rust_disconnect=true java_close=true",
            "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation=1",
            "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=1 reason=Rust_transport_closed",
            f"RS_FABRIC_M3_PLAYER_REMOVAL_REPLAYED sequence=10 uuid={first_uuid} mounted=false vehicle=none",
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation=1 uuid={first_uuid} username=SessionAlpha rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 rust_disconnect=true java_close=true",
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation=2 uuid={second_uuid} username=SessionBeta rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 rust_disconnect=true java_close=true",
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation=1 uuid={first_uuid} username=SessionAlpha rust_packets_to_java=1 java_packets_to_rust=2 java_outbound_bytes=3 rust_disconnect=true java_close=true",
            "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=true server_thread=true rust_dispatcher=false java_materializer=false",
            "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE",
            "RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions=2 required_sessions=2 generations=2,1 rust_grants=40 java_acks=40 failure=None",
        ]
        return "\n".join(lines)

    def test_m3_failure_injection_scenarios_are_isolated(self):
        self.assertEqual(
            ("m3-player-session-failure",),
            selected_smoke_modes(m3_player_session_failure=True),
        )
        self.assertEqual(
            ("m3-player-session-setup-failure",),
            selected_smoke_modes(m3_player_session_setup_failure=True),
        )
        self.assertEqual(
            ("m3-player-session-bind-failure",),
            selected_smoke_modes(m3_player_session_bind_failure=True),
        )
        self.assertEqual(
            ("m3-rust-transport-failure",),
            selected_smoke_modes(m3_rust_transport_failure=True),
        )
        self.assertEqual(
            ("m3-whitelist-deny",),
            selected_smoke_modes(m3_whitelist_deny=True),
        )
        self.assertEqual(
            ("m3-prestart-transport-failure",),
            selected_smoke_modes(m3_prestart_transport_failure=True),
        )
        with self.assertRaises(ValueError):
            selected_smoke_modes(m3_player_session_failure=True, include_phase5=True)

    def test_whitelist_regression_scenario_enables_minecraft_whitelist(self):
        self.assertNotIn("white-list=true", server_properties(25566))
        self.assertIn("white-list=true", server_properties(25566, whitelist_enabled=True))

    def test_player_session_fixtures_bound_chunk_generation_and_save_cost(self):
        properties = server_properties(25566, view_distance=3)
        self.assertIn("view-distance=3", properties)
        self.assertIn("simulation-distance=3", properties)
        for invalid in (True, 2, 33, "3"):
            with self.subTest(view_distance=invalid), self.assertRaises(ValueError):
                server_properties(25566, view_distance=invalid)

    def test_m3_failure_reload_binds_exact_server_properties_and_loaded_level(self):
        properties = server_properties(25566)
        self.assertEqual(
            (25566, smoke_module.M3_RUST_WORLD_TIME_FAILURE_LEVEL_NAME),
            validate_m3_world_time_failure_reload_server_properties(properties),
        )
        minecraft_normalized_properties = (
            "#Minecraft server properties\n"
            + properties.replace(r"level\u002dname=phase8-custom\u002dworld", "level-name=phase8-custom-world")
            + "white-list=false\n"
        )
        self.assertEqual(
            (25566, smoke_module.M3_RUST_WORLD_TIME_FAILURE_LEVEL_NAME),
            validate_m3_world_time_failure_reload_server_properties(minecraft_normalized_properties),
        )
        level_property = r"level\u002dname=phase8-custom\u002dworld"
        invalid_properties = (
            properties.replace(level_property, ""),
            properties.replace(level_property, "level-name=another-world"),
            properties.replace(level_property, level_property + os.linesep + level_property),
            properties + r"level\u002dname=another-world" + os.linesep,
            properties.replace(level_property, r"level\u00zzname=phase8-custom-world"),
            properties + "server-port=25567" + os.linesep,
            properties.replace("server-port=25566", "server-port=0"),
            properties.replace("server-port=25566", "server-port=not-a-number"),
        )
        for invalid in invalid_properties:
            with self.subTest(properties=invalid), self.assertRaises(ValueError):
                validate_m3_world_time_failure_reload_server_properties(invalid)

        self.assertTrue(
            m3_failure_reload_loaded_level_matches(
                '[Server thread/INFO] Preparing level "phase8-custom-world"',
                smoke_module.M3_RUST_WORLD_TIME_FAILURE_LEVEL_NAME,
            )
        )
        self.assertFalse(
            m3_failure_reload_loaded_level_matches(
                '[Server thread/INFO] Preparing level "another-world"',
                smoke_module.M3_RUST_WORLD_TIME_FAILURE_LEVEL_NAME,
            )
        )
        self.assertFalse(
            m3_failure_reload_loaded_level_matches(
                '[Server thread/INFO] Preparing level "phase8-custom-world"\n'
                '[Server thread/INFO] Preparing level "phase8-custom-world"',
                smoke_module.M3_RUST_WORLD_TIME_FAILURE_LEVEL_NAME,
            )
        )

    def test_failure_client_uses_the_real_protocol_probe_and_holds_it_open(self):
        completed = mock.Mock(returncode=0, stdout="M3_FAILURE_CLIENT_DISCONNECTED after_login=true\n")
        with mock.patch.object(smoke_module.subprocess, "run", return_value=completed) as run:
            output = smoke_module.m3_failure_client("127.0.0.1", 25565, timeout=60)

        command = run.call_args.args[0]
        self.assertIn("phase1-smoke.py", command[1])
        self.assertIn("--hold-open-until-disconnect", command)
        self.assertIn("--allow-uncompressed", command)
        self.assertIn("M3_FAILURE_CLIENT_DISCONNECTED", output)

    def test_failure_client_can_break_a_block_before_the_injected_shutdown(self):
        completed = mock.Mock(
            returncode=0,
            stdout=(
                "M3_PLAYER_BLOCK_BREAK_OK unpaired_abort_sent=True glass_update=True\n"
                "M3_CLIENT_HOLD_OPEN_COMPLETE\n"
            ),
        )
        with mock.patch.object(smoke_module.subprocess, "run", return_value=completed) as run:
            output = smoke_module.m3_failure_client(
                "127.0.0.1", 25565, timeout=60, break_block_state_id=123
            )

        command = run.call_args.args[0]
        self.assertNotIn("--hold-open-until-disconnect", command)
        self.assertIn("--hold-open-seconds", command)
        self.assertIn("5", command)
        self.assertIn("--m3-break-block", command)
        self.assertIn("auto", command)
        self.assertIn("--m3-break-block-state-id", command)
        self.assertIn("123", command)
        self.assertIn("M3_PLAYER_BLOCK_BREAK_OK", output)

    def test_failure_client_accepts_only_protocol_ready_eof_during_snapshot_fail_closed(self):
        completed = mock.Mock(
            returncode=1,
            stdout=(
                "STATUS_OK version=1.20.1 protocol=763\n"
                "EOFError: closed after 0 of 1 bytes\n"
            ),
        )
        with mock.patch.object(smoke_module.subprocess, "run", return_value=completed):
            output = smoke_module.m3_failure_client(
                "127.0.0.1", 25565, timeout=60, break_block_state_id=123
            )

        self.assertIn("EOFError: closed after 0 of 1 bytes", output)

    def test_phase8_guard_includes_every_prior_phase_scenario(self):
        self.assertEqual(
            ("noop", "tick", "phase5", "phase6", "phase7", "phase8-guard"),
            selected_smoke_modes(include_phase8_runtime_guard=True),
        )

    def test_phase7_includes_its_phase5_and_phase6_prerequisites(self):
        self.assertEqual(
            ("noop", "tick", "phase5", "phase6", "phase7"),
            selected_smoke_modes(include_phase7=True),
        )

    def test_phase11_includes_all_prior_create_scenarios(self):
        self.assertEqual(
            ("noop", "tick", "phase5", "phase6", "phase7", "phase10", "phase10-restart", "phase11"),
            selected_smoke_modes(include_phase11=True),
        )

    def test_phase11_only_selects_the_benchmark_scenario(self):
        self.assertEqual(
            ("phase11",),
            selected_smoke_modes(include_phase11=True, phase11_only=True),
        )
        with self.assertRaises(ValueError):
            selected_smoke_modes(phase11_only=True)


if __name__ == "__main__":
    unittest.main()

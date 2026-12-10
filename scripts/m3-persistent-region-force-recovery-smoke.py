#!/usr/bin/env python3
"""Inject one persistent Rust action durability-force failure and verify same-world restart recovery."""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import shutil
import signal
import stat
import subprocess
import sys
import uuid
from typing import NamedTuple

import m3_scenario

from harness import (
    add_server_arguments,
    load_script,
    marker_fields,
    require_pinned,
    reserve_port,
    sha256_file,
    update_server_properties,
    wait_for_log,
)


FORCE_FAILURE_ENV = "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE"
PARTICIPANT_FORCE_FAILURE_ENV = "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE"
FORCE_FAILURE = "region-file"
FORCE_INJECTED = "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED "
FORCE_FAILED = "RS_FABRIC_M3_DURABILITY_FORCE_FAILED "
REGION_FAILED = "RS_FABRIC_M3_REGION_DURABILITY_FAILED "
PARTICIPANT_FAILED = "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED "
RECOVERY_RESOLVED = "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED "
ACTION_COMMITTED = "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
INTENT_PERSISTED = "RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED "
ACTION_SUMMARY = "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY "
ACTION_BASELINE_PREPARED = "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED "
WORLD_COMMIT_BASELINE_ACCEPTED = "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_ACCEPTED "
WORLD_AUTHORITY_CHECKPOINT_RESTORED = "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED "
WORLD_COMMIT_BASELINE_RESTORED = "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED "
FIXTURE_MARKER = ".m3-persistent-durability-force-recovery-fixture"
FIXTURE_MARKER_TEXT = "m3-persistent-durability-force-recovery-v1\n"
ACTION_FIXTURE_MARKER = ".rs-fabric-m3-installed-fixture"
ACTION_FIXTURE_MARKER_TEXT = "created by scripts/m3-installed-player-session-smoke.py\n"


action_smoke = load_script(
    "m3-persistent-rust-player-action-smoke.py", "m3_persistent_rust_player_action_smoke"
)
time_smoke = action_smoke.time_smoke
phase4_smoke = load_script("phase4-smoke.py", "m3_persistent_region_force_phase4")
wal_smoke = load_script("m3-end-callback-wal-recovery-smoke.py", "m3_persistent_region_force_wal")


def marker_rows(text: str, prefix: str) -> list[str]:
    return [line for line in text.splitlines() if line.startswith(prefix)]


def one_marker(text: str, prefix: str) -> str:
    rows = marker_rows(text, prefix)
    if len(rows) != 1:
        raise ValueError(f"expected one {prefix!r} marker, found {len(rows)}")
    return rows[0]


def failure_injection_environment(boundary: str) -> dict[str, str]:
    if boundary in {"region-file", "region-directory"}:
        return {FORCE_FAILURE_ENV: boundary}
    if boundary in {"participant-file", "participant-directory", "participant-published-directory"}:
        return {PARTICIPANT_FORCE_FAILURE_ENV: boundary}
    raise ValueError(f"unsupported persistent M3 force failure boundary: {boundary}")


def prepare_private_evidence_directory(path: Path) -> Path:
    if path.is_symlink():
        raise ValueError("M3 smoke evidence directory must not be a symbolic link")
    parent = path.parent
    parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    if parent.is_symlink() or not parent.is_dir():
        raise ValueError("M3 smoke evidence parent must be a regular directory")
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    if path.is_symlink() or not path.is_dir():
        raise ValueError("M3 smoke evidence path must be a regular directory")
    mode = stat.S_IMODE(path.stat(follow_symlinks=False).st_mode)
    if mode & 0o077:
        raise ValueError(
            f"M3 smoke evidence directory must be private (mode 0700 or stricter), got {mode:04o}"
        )
    for ancestor in (path, *path.parents):
        metadata = ancestor.stat(follow_symlinks=False)
        if ancestor.is_symlink() or not ancestor.is_dir():
            raise ValueError(f"M3 smoke evidence path has an unsafe ancestor: {ancestor}")
        if metadata.st_uid not in (0, os.geteuid()) or metadata.st_mode & 0o022:
            raise ValueError(
                f"M3 smoke evidence path has a parent not protected from other users: {ancestor}"
            )
    return path


def action_position(action_line: str) -> tuple[int, int, int]:
    match = re.search(r"\bposition=class_[^\s{]+\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}", action_line)
    if match is None:
        raise ValueError("persistent action marker has no canonical block position")
    return tuple(int(value) for value in match.groups())


def marker_chunk_coordinates(line: str) -> tuple[int, int]:
    matches = re.findall(r"\bchunk_x=(-?\d+)\s+chunk_z=(-?\d+)\b", line)
    if len(matches) != 1:
        raise ValueError(f"expected one region chunk coordinate pair in marker: {line}")
    return tuple(int(value) for value in matches[0])


def verify_faulted_action(
    log: str,
    world_id: str,
    failure_boundary: str = FORCE_FAILURE,
) -> dict[str, object]:
    if failure_boundary in {"region-file", "region-directory"}:
        injected = marker_fields(one_marker(log, FORCE_INJECTED), FORCE_INJECTED)
        expected_injection = {"artifact": "region", "boundary": failure_boundary.removeprefix("region-")}
        if injected != expected_injection:
            raise ValueError(f"the region force failure was not the exact injected fault: {injected}")
        force_failed = one_marker(log, FORCE_FAILED)
        expected_force_failure = {**expected_injection, "error": "java.io.IOException"}
        if marker_fields(force_failed, FORCE_FAILED) != expected_force_failure:
            raise ValueError("the region force operation did not fail at the exact injected boundary")
        failed = one_marker(log, REGION_FAILED)
        if "durable_receipt=false" not in failed or "restart_reconciliation_required=true" not in failed:
            raise ValueError("region force failure did not fail closed with restart reconciliation required")
        if marker_rows(log, "RS_FABRIC_M3_REGION_WRITE_FORCED "):
            raise ValueError("the region force success marker appeared after injected failure")
        failure_markers = [force_failed, failed]
        region_barrier = one_marker(
            log, "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_COMPLETED "
        )
        participant_sequence = None
        participant_state = None
    elif failure_boundary in {
        "participant-file",
        "participant-directory",
        "participant-published-directory",
    }:
        candidate_published = failure_boundary == "participant-published-directory"
        injected = marker_fields(one_marker(log, FORCE_INJECTED), FORCE_INJECTED)
        injected_boundary = failure_boundary.removeprefix("participant-")
        expected_injection = {"artifact": "participant", "boundary": injected_boundary}
        if candidate_published:
            expected_injection.update(
                {
                    "stage": "canonical-directory-after-atomic-replace",
                    "candidate_published": "true",
                }
            )
        if injected != expected_injection:
            stage = (
                "published candidate"
                if candidate_published
                else "staging directory"
                if failure_boundary == "participant-directory"
                else "staging file"
            )
            raise ValueError(f"participant {stage} force was not the exact injected fault: {injected}")
        force_failed = one_marker(log, FORCE_FAILED)
        expected_force_failure = {
            "artifact": "participant",
            "boundary": "file" if failure_boundary == "participant-file" else "directory",
            "error": "java.io.IOException",
        }
        if marker_fields(force_failed, FORCE_FAILED) != expected_force_failure:
            stage = (
                "canonical directory"
                if candidate_published
                else "staging directory"
                if failure_boundary == "participant-directory"
                else "staging file"
            )
            raise ValueError(f"participant force failed at the wrong {stage} boundary")
        publish_failed = None
        publish_failed_prefix = "RS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED "
        if candidate_published:
            publish_failed = one_marker(log, publish_failed_prefix)
            if marker_fields(publish_failed, publish_failed_prefix) != {
                "stage": "canonical-directory-force",
                "candidate_published": "true",
                "canonical_directory_force": "false",
                "canonical_path_readback_pending": "true",
            }:
                raise ValueError("participant candidate publication failure did not preserve its exact stage")
        elif marker_rows(log, publish_failed_prefix):
            stage = "directory" if failure_boundary == "participant-directory" else "file"
            raise ValueError(f"staging-{stage} force failure unexpectedly published a participant candidate")
        queue = marker_fields(
            one_marker(log, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED "),
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED ",
        )
        if (
            queue.get("revision") != "1"
            or queue.get("participant_file") != "rsfabric_m3_world_commit.dat"
            or queue.get("candidate_write_force_readback_worker") != "true"
            or queue.get("atomic_publish_after_candidate_force") != "true"
            or queue.get("canonical_wal_preserved") != "true"
            or queue.get("server_thread_wait") != "false"
            or queue.get("receipt_deferred") != "true"
            or not queue.get("sequence", "").isdigit()
            or not queue.get("candidate_bytes", "").isdigit()
            or not 1 <= int(queue["candidate_bytes"]) <= 65536
        ):
            raise ValueError("participant candidate was not prepared and queued on the bounded worker")
        failed = one_marker(log, PARTICIPANT_FAILED)
        expected_failed = (
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED revision=1 "
            "error=java.lang.IllegalStateException message=M3 participant force/readback worker failed "
            "durable_receipt=false restart_reconciliation_required=true"
        )
        if failed != expected_failed:
            raise ValueError("participant force failure did not fail closed with restart reconciliation required")
        latched = one_marker(log, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED ")
        if latched != (
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED revision=1 "
            "tick_fence_held=true receipt_retry_blocked=true restart_reconciliation_required=true"
        ):
            raise ValueError("participant failure did not hold its tick fence and block receipt retry")
        region_write = one_marker(log, "RS_FABRIC_M3_REGION_WRITE_COMPLETED ")
        region_fields = marker_fields(region_write, "RS_FABRIC_M3_REGION_WRITE_COMPLETED ")
        if any(
            region_fields.get(key) != "true"
            for key in (
                "storage_worker_batch_future_completed",
                "region_file_force",
                "region_directory_force",
                "region_readback",
                "region_durability_worker",
                "final_storage_worker_batch_future_completed",
            )
        ) or region_fields.get("server_thread_wait") != "false":
            raise ValueError("participant force failed before the exact region candidate was durable")
        if marker_rows(log, REGION_FAILED):
            raise ValueError("participant fault unexpectedly failed the region write")
        checkpoint_line = one_marker(log, "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_ENCODED ")
        checkpoint_fields = marker_fields(
            checkpoint_line, "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_ENCODED "
        )
        if (
            checkpoint_fields.get("revision") != "1"
            or checkpoint_fields.get("cells") != "1"
            or not checkpoint_fields.get("bytes", "").isdigit()
            or not 1 <= int(checkpoint_fields["bytes"]) <= 65536
        ):
            raise ValueError("published participant candidate lacks its exact one-cell Rust authority checkpoint")
        candidate_line = one_marker(log, "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED ")
        candidate_fields = marker_fields(
            candidate_line, "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED "
        )
        if candidate_fields.get("revision") != "1" or any(
            candidate_fields.get(key) != "true"
            for key in (
                "region_worker_complete",
                "region_file_force",
                "region_directory_force",
                "candidate_serialized",
                "candidate_wal_cleared",
                "canonical_wal_preserved",
                "participant_file_force_pending",
            )
        ):
            raise ValueError("participant candidate was not prepared from the exact completed region write")
        failure_markers = [force_failed, latched, failed]
        if publish_failed is not None:
            failure_markers.insert(1, publish_failed)
        region_barrier = region_write
        participant_sequence = int(queue["sequence"])
        participant_state = "published-committed-candidate" if candidate_published else "pending-wal"
    else:
        raise ValueError(f"unsupported persistent M3 force failure boundary: {failure_boundary}")

    for forbidden in (
        "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED ",
        "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED ",
        "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED ",
    ):
        if marker_rows(log, forbidden):
            raise ValueError(f"a durable success marker appeared despite the force failure: {forbidden}")
    action = one_marker(log, ACTION_COMMITTED)
    action_fields = marker_fields(action, ACTION_COMMITTED)
    position = action_position(action)
    if (
        action_fields.get("world_id") != world_id
        or action_fields.get("dimension") != "minecraft:overworld"
        or "expected=minecraft:glass" not in action
        or "result=minecraft:air state_id=0" not in action
        or "vanilla_handler=true server_thread=true" not in action
    ):
        raise ValueError("failed action was not the exact Rust-authorized Overworld Glass-to-Air transaction")
    intent_line = one_marker(log, INTENT_PERSISTED)
    intent = marker_fields(intent_line, INTENT_PERSISTED)
    if intent.get("revision") != "1" or not re.fullmatch(r"[0-9a-f]{64}", intent.get("digest", "")):
        raise ValueError("failure did not occur after the revision-one WAL intent was persisted")
    expected_chunk = (position[0] // 16, position[2] // 16)
    if failure_boundary in {
        "participant-file",
        "participant-directory",
        "participant-published-directory",
    } and (
        candidate_fields.get("digest") != intent["digest"]
        or marker_chunk_coordinates(candidate_line) != expected_chunk
    ):
        raise ValueError("participant candidate does not match the exact action digest and region chunk")
    injection = one_marker(log, FORCE_INJECTED)
    ordered_markers = [action, intent_line, region_barrier]
    if participant_state is not None:
        ordered_markers.append(checkpoint_line)
        ordered_markers.append(
            candidate_line
        )
        ordered_markers.append(
            one_marker(log, "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED ")
        )
    ordered_markers.extend((injection, *failure_markers))
    lines = log.splitlines()
    marker_positions = [lines.index(marker) for marker in ordered_markers]
    if marker_positions != sorted(marker_positions) or len(set(marker_positions)) != len(marker_positions):
        raise ValueError("fault boundary markers must be ordered by the exact action, durable region, injection, and failure")
    for label, line in (("WAL intent", intent_line), ("final storage barrier", region_barrier)):
        if marker_chunk_coordinates(line) != expected_chunk:
            raise ValueError(f"{label} chunk does not match the action's region {expected_chunk}")
    if failure_boundary.startswith("region-") and marker_chunk_coordinates(failed) != expected_chunk:
        raise ValueError(f"region force failure chunk does not match the action's region {expected_chunk}")
    result = {
        "position": list(position),
        "revision": int(intent["revision"]),
        "intentDigest": intent["digest"],
        "durableReceiptAccepted": False,
        "packetGateReleased": False,
    }
    if failure_boundary.startswith("region-"):
        result["regionForceFailure"] = injected
    else:
        result["participantForceFailure"] = injected
        result["participantSequence"] = participant_sequence
        result["participantState"] = participant_state
    return result


def prepared_baseline_position(log: str) -> list[int]:
    row = one_marker(log, ACTION_BASELINE_PREPARED)
    fields = marker_fields(row, ACTION_BASELINE_PREPARED)
    if fields.get("block") != "minecraft:glass" or fields.get("state_id") != "519":
        raise ValueError("preparation login did not produce the exact durable Glass baseline")
    match = re.search(r"\bposition=(-?\d+),(-?\d+),(-?\d+)\b", row)
    if match is None:
        raise ValueError("prepared Glass baseline has no canonical block position")
    return [int(value) for value in match.groups()]


def verify_client_action_attempt(client_log: str, server_log: str, position: list[int]) -> None:
    if "STATUS_OK version=1.20.1 protocol=763" not in client_log:
        raise ValueError("Protocol 763 client did not complete the server status handshake")
    action = one_marker(server_log, ACTION_COMMITTED)
    if (
        action_position(action) != tuple(position)
        or "expected=minecraft:glass" not in action
        or "result=minecraft:air state_id=0" not in action
    ):
        raise ValueError("server did not commit the exact client-sent Glass-to-Air action")
    summary = marker_fields(one_marker(server_log, ACTION_SUMMARY), ACTION_SUMMARY)
    expected = {
        "start_packets": "1",
        "stop_packets": "1",
        "world_change": "true",
        "action_transaction_committed": "true",
    }
    if any(summary.get(key) != value for key, value in expected.items()):
        raise ValueError(f"persistent server did not receive and commit the one client break action: {summary}")


# The injected fault fails closed and the runner stops with status 0; it is not a
# process failure. See #494 for the stop contract this relies on.
REGION_FAULT_EXPECTED_MARKER = "RS_FABRIC_M3_REGION_FORCE_FAILURE_EXPECTED"
PARTICIPANT_FAULT_EXPECTED_MARKER = "RS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED"
FAULT_FAILURE_PATTERN = re.compile(r"FAILED|FAILURE|REFUSED|Exception")
_DURABLE_FIELD = re.compile(r"\b(durable_receipt|packet_gate_released)=(\S+)")
_INJECTED_FAILURE_MARKERS = (
    "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED",
    "RS_FABRIC_M3_DURABILITY_FORCE_FAILED",
)
_REGION_FAILURE_MARKERS = (
    *_INJECTED_FAILURE_MARKERS,
    "RS_FABRIC_M3_REGION_WRITE_FAILURE_LATCHED",
    "RS_FABRIC_M3_REGION_DURABILITY_FAILED",
)
_PARTICIPANT_FAILURE_MARKERS = (
    *_INJECTED_FAILURE_MARKERS,
    "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED",
    "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED",
)
_PUBLISHED_DIRECTORY_FAILURE_MARKERS = (
    *_PARTICIPANT_FAILURE_MARKERS,
    "RS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED",
)


class FaultExpectation(NamedTuple):
    """What one failure boundary's faulted server must print.

    It prints exactly one expected marker, and the only failure text it may print is its own
    failure chain. The region and participant chains do not share markers.
    """

    expected_marker: str
    failure_markers: tuple[str, ...]


FAULT_EXPECTATIONS: dict[str, FaultExpectation] = {
    "region-file": FaultExpectation(REGION_FAULT_EXPECTED_MARKER, _REGION_FAILURE_MARKERS),
    "region-directory": FaultExpectation(REGION_FAULT_EXPECTED_MARKER, _REGION_FAILURE_MARKERS),
    "participant-file": FaultExpectation(PARTICIPANT_FAULT_EXPECTED_MARKER, _PARTICIPANT_FAILURE_MARKERS),
    "participant-directory": FaultExpectation(PARTICIPANT_FAULT_EXPECTED_MARKER, _PARTICIPANT_FAILURE_MARKERS),
    "participant-published-directory": FaultExpectation(
        PARTICIPANT_FAULT_EXPECTED_MARKER, _PUBLISHED_DIRECTORY_FAILURE_MARKERS
    ),
}


def fault_expectation(failure_boundary: str) -> FaultExpectation:
    try:
        return FAULT_EXPECTATIONS[failure_boundary]
    except KeyError:
        raise ValueError(f"unsupported persistent M3 force failure boundary: {failure_boundary}") from None


def verify_fault_server_exit_status(exit_status: int | None, log: str, failure_boundary: str) -> None:
    expectation = fault_expectation(failure_boundary)
    if exit_status != 0:
        raise ValueError(
            f"injected {failure_boundary} force failure must stop the faulted server cleanly, "
            f"got exit status {exit_status}"
        )
    lines = log.splitlines()
    expected = [index for index, line in enumerate(lines) if expectation.expected_marker in line]
    if len(expected) != 1:
        raise ValueError(f"expected exactly one {expectation.expected_marker} marker, found {len(expected)}")
    expected_index = expected[0]
    fields = dict(_DURABLE_FIELD.findall(lines[expected_index]))
    if fields.get("durable_receipt") != "false" or fields.get("packet_gate_released") != "false":
        raise ValueError("the injected fault must not release a durable receipt or the packet gate")
    late = [
        line
        for index, line in enumerate(lines)
        if index > expected_index and any(marker in line for marker in expectation.failure_markers)
    ]
    if late:
        raise ValueError(f"the expected marker printed before its failure markers: {late[0][:200]}")
    if any("durable_receipt=true" in line or "durable=true" in line for line in lines):
        raise ValueError("the faulted server printed a durable receipt for the injected write")
    allowed = (*expectation.failure_markers, expectation.expected_marker)
    for line in lines:
        if FAULT_FAILURE_PATTERN.search(line) and not any(marker in line for marker in allowed):
            raise ValueError(f"unexpected failure text in the faulted server log: {line[:200]}")


def verify_pending_participant(data: dict, world_id: str, action: dict[str, object]) -> list[str]:
    expected_keys = {
        "schema",
        "committed_receipt",
        "pending_receipt",
        "rollback_receipt",
        "world_authority_checkpoint",
        "committed_authority_owner",
        "pending_authority_owner",
    }
    if set(data) != expected_keys or data.get("schema") != 6:
        raise ValueError("pre-restart M3 participant is not the expected schema-six receipt state")
    pending_encoded = data.get("pending_receipt")
    pending = phase4_smoke.m3_persisted_receipt_fields(pending_encoded)
    position = action["position"]
    expected_state = (
        world_id,
        str(action["revision"]),
        "minecraft:overworld",
        *map(str, position),
        "minecraft:glass",
        "519",
        "minecraft:air",
        "0",
        str(action["intentDigest"]),
    )
    actual_state = (*pending[2:3], pending[6], pending[7], *pending[8:16])
    if (
        data.get("committed_receipt") != ""
        or data.get("rollback_receipt") != pending_encoded
        or data.get("world_authority_checkpoint") != ""
        or data.get("committed_authority_owner") != "unknown"
        or data.get("pending_authority_owner") != "rust"
        or actual_state != expected_state
    ):
        raise ValueError("pre-restart participant WAL does not match the exact first Rust action and region intent")
    return pending


def verify_no_participant_staging_candidates(participant_file: Path) -> dict[str, object]:
    if participant_file.is_symlink() or not participant_file.is_file():
        raise ValueError("participant staging cleanup check requires the exact canonical participant file")
    prefix = participant_file.name + ".pending-"
    leftovers = sorted(
        path.name
        for path in participant_file.parent.iterdir()
        if path.name.startswith(prefix) and path.name.endswith(".tmp")
    )
    if leftovers:
        raise ValueError(f"participant staging candidate remained after failed file force: {leftovers}")
    return {"checked": True, "remaining": 0}


def verify_participant_file_recovery_owners(data: dict[str, object]) -> None:
    if (
        data.get("committed_authority_owner") != "rust"
        or data.get("pending_authority_owner") != "unknown"
    ):
        raise ValueError("participant prepublication recovery did not promote the exact Rust authority owner")


def verify_published_candidate_participant(data: dict, world_id: str, action: dict[str, object]) -> list[str]:
    expected_keys = {
        "schema",
        "committed_receipt",
        "pending_receipt",
        "rollback_receipt",
        "world_authority_checkpoint",
        "committed_authority_owner",
        "pending_authority_owner",
    }
    if set(data) != expected_keys or data.get("schema") != 6:
        raise ValueError("pre-restart M3 participant is not the expected schema-six receipt state")
    committed = phase4_smoke.m3_persisted_receipt_fields(data.get("committed_receipt"))
    position = action["position"]
    expected_state = (
        world_id,
        str(action["participantSequence"]),
        str(action["revision"]),
        "minecraft:overworld",
        *map(str, position),
        "minecraft:glass",
        "519",
        "minecraft:air",
        "0",
        str(action["intentDigest"]),
    )
    actual_state = (committed[2], committed[5], committed[6], committed[7], *committed[8:16])
    checkpoint = data.get("world_authority_checkpoint")
    if (
        data.get("pending_receipt") != ""
        or data.get("rollback_receipt") != ""
        or not isinstance(checkpoint, str)
        or not checkpoint
        or data.get("committed_authority_owner") != "rust"
        or data.get("pending_authority_owner") != "unknown"
        or actual_state != expected_state
    ):
        raise ValueError("published participant candidate does not contain the exact committed Rust action")
    return committed


def verify_recovery(log: str, world_id: str, action: dict[str, object], pending: list[str]) -> dict[str, str]:
    recovery = marker_fields(one_marker(log, RECOVERY_RESOLVED), RECOVERY_RESOLVED)
    position = ",".join(map(str, action["position"]))
    expected = {
        "outcome": "promoted",
        "revision": str(action["revision"]),
        "block": "minecraft:air",
        "region_file_force": "true",
        "region_directory_force": "true",
        "participant_readback": "true",
        "participant_file_force": "true",
        "participant_directory_force": "true",
        "region_file_absent": "false",
        "digest": str(action["intentDigest"]),
        "world_id": world_id,
        "sequence": pending[5],
        "dimension": "minecraft:overworld",
        "position": position,
        "before": "minecraft:glass",
        "before_state_id": "519",
        "after": "minecraft:air",
        "after_state_id": "0",
    }
    if any(recovery.get(key) != value for key, value in expected.items()):
        raise ValueError(f"restart did not resolve the exact pending region-write WAL: {recovery}")
    return recovery


def verify_published_candidate_restart(
    log: str,
    world_id: str,
    action: dict[str, object],
    committed: list[str],
    encoded_checkpoint: str,
) -> dict[str, str]:
    if marker_rows(log, ACTION_COMMITTED):
        raise ValueError("recovery runtime replayed the one-shot player action")
    if marker_rows(log, RECOVERY_RESOLVED) or marker_rows(log, "RS_FABRIC_M3_WORLD_COMMIT_INTENT_RECOVERED "):
        raise ValueError("restart treated an already-published committed participant as a pending WAL")
    if (
        committed[2] != world_id
        or committed[5] != str(action["participantSequence"])
        or committed[6] != str(action["revision"])
        or committed[15] != str(action["intentDigest"])
    ):
        raise ValueError("restart candidate does not match the exact same-world action revision and digest")
    if not isinstance(encoded_checkpoint, str) or not encoded_checkpoint:
        raise ValueError("restart candidate has no encoded Rust authority checkpoint")
    baseline_accepted = one_marker(log, WORLD_COMMIT_BASELINE_ACCEPTED)
    checkpoint_restored = one_marker(log, WORLD_AUTHORITY_CHECKPOINT_RESTORED)
    baseline_restored = one_marker(log, WORLD_COMMIT_BASELINE_RESTORED)
    expected_position = ",".join(map(str, action["position"]))
    expected_markers = (
        (
            baseline_accepted,
            WORLD_COMMIT_BASELINE_ACCEPTED,
            {"revision": str(action["revision"])},
        ),
        (
            checkpoint_restored,
            WORLD_AUTHORITY_CHECKPOINT_RESTORED,
            {
                "revision": str(action["revision"]),
                "cells": "1",
                "bytes": str(len(encoded_checkpoint.encode("utf-8"))),
                "complete": "true",
            },
        ),
        (
            baseline_restored,
            WORLD_COMMIT_BASELINE_RESTORED,
            {
                "world_id": world_id,
                "sequence": committed[5],
                "revision": committed[6],
                "dimension": "minecraft:overworld",
                "position": expected_position,
                "after": "minecraft:air",
                "after_state_id": "0",
                "checkpoint_present": "true",
                "digest": str(action["intentDigest"]),
            },
        ),
    )
    marker_lines = []
    for line, prefix, expected_fields in expected_markers:
        actual_fields = marker_fields(line, prefix)
        if actual_fields != expected_fields:
            raise ValueError(
                f"restart did not restore the exact Rust authority baseline marker {prefix!r}: {actual_fields}"
            )
        marker_lines.append(line)
    positions = [log.splitlines().index(line) for line in marker_lines]
    if positions != sorted(positions) or len(set(positions)) != len(positions):
        raise ValueError("Rust durable baseline and authority checkpoint restore markers are out of order")
    return {
        "outcome": "accepted-already-published-candidate",
        "world_id": world_id,
        "sequence": committed[5],
        "revision": committed[6],
        "digest": committed[15],
    }


def _world_name(server_template: Path) -> str:
    entries = [
        line.split("=", 1)[1]
        for line in (server_template / "server.properties").read_text(encoding="utf-8").splitlines()
        if line.startswith("level-name=")
    ]
    if (
        len(entries) != 1
        or not entries[0]
        or entries[0] in {".", ".."}
        or Path(entries[0]).name != entries[0]
        or "/" in entries[0]
        or "\\" in entries[0]
    ):
        raise ValueError("server.properties must contain one local level-name")
    return entries[0]


def _client_command(
    run_directory: Path,
    number: int,
    port: int,
    timeout: float,
    username: str,
) -> tuple[list[str], Path, Path]:
    # One session both logs in (the server places the Glass baseline on that login)
    # and breaks it. The runtime admits exactly one session for this profile.
    report = run_directory / f"fault-client-{number}.json"
    log = run_directory / f"fault-client-{number}.log"
    command = [
        sys.executable,
        str(Path(__file__).with_name("phase1-smoke.py")),
        "--host", "127.0.0.1", "--port", str(port),
        "--timeout", str(action_smoke._client_timeout(timeout)),
        "--allow-variable-spawn", "--fabric-server-budget", "--allow-uncompressed",
        "--username", username, "--report", str(report),
        "--m3-break-block", "auto", "--m3-break-block-state-id", "auto",
        "--m3-break-final-state-id", "0",
    ]
    return command, report, log


def _recovery_server_command(runtime: Path, fixture: Path, position: list[int]) -> list[str]:
    return [
        str(runtime),
        "--m3-player-action-smoke-reload-air-readback",
        str(fixture),
        ",".join(map(str, position)),
    ]


def _mark_action_fixture(fixture: Path) -> Path:
    marker = fixture / ACTION_FIXTURE_MARKER
    if marker.exists() or marker.is_symlink():
        raise ValueError("recovery fixture already contains an unexpected M3 action ownership marker")
    marker.write_text(ACTION_FIXTURE_MARKER_TEXT, encoding="ascii")
    return marker


def _set_recovery_server_offline_mode(properties: Path) -> None:
    if properties.is_symlink() or not properties.is_file():
        raise ValueError("recovery server.properties must be a regular fixture file")
    lines = properties.read_text(encoding="utf-8").splitlines()
    matches = [index for index, line in enumerate(lines) if line.startswith("online-mode=")]
    if len(matches) != 1 or lines[matches[0]] != "online-mode=true":
        raise ValueError("recovery server.properties must have one online-mode=true setting")
    lines[matches[0]] = "online-mode=false"
    properties.write_text("\n".join(lines) + "\n", encoding="utf-8")


def _start_recovery_server(
    runtime: Path,
    fixture: Path,
    artifacts: Path,
    java_home: Path,
    directory: Path,
    timeout: float,
    username: str,
    position: list[int],
) -> dict[str, object]:
    java_port, rust_port = reserve_port(), reserve_port()
    while rust_port == java_port:
        rust_port = reserve_port()
    properties = fixture / "server.properties"
    update_server_properties(properties, java_port)
    _set_recovery_server_offline_mode(properties)
    temp, cache = directory / "tmp-recovery", directory / "xdg-cache-recovery"
    temp.mkdir(mode=0o700)
    cache.mkdir(mode=0o700)
    env = {
        "HOME": str(Path.home()),
        "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "TMPDIR": str(temp),
        "XDG_CACHE_HOME": str(cache),
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_OFFLINE_AUTH": "1",
        "RS_FABRIC_JDK17_HOME": str(java_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(artifacts),
        "PYTHONDONTWRITEBYTECODE": "1",
    }
    server_log = directory / "recovery-server.log"
    with server_log.open("xb") as output:
        scenario_command, scenario_environment = m3_scenario.rewrite(
            _recovery_server_command(runtime, fixture, position),
            env,
            log=output,
        )
        server = subprocess.Popen(
            scenario_command,
            cwd=fixture,
            env=scenario_environment,
            stdin=subprocess.PIPE,
            stdout=output,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        try:
            wait_for_log(server_log, server, ["RS_FABRIC_M3_RUST_TRANSPORT_LISTENING "], timeout, "runtime")
            wait_for_log(server_log, server, ["Done ("], timeout, "runtime")
            client = action_smoke._client(
                directory, 2, rust_port, timeout, username, position
            )
            server_status = action_smoke._stop(server, timeout)
        except BaseException:
            if server.poll() is None:
                action_smoke._stop(server, 10)
            raise
    log = server_log.read_text(encoding="utf-8", errors="replace")
    if server_status != 0 or "All dimensions are saved" not in log:
        raise RuntimeError(
            f"dedicated recovery server did not complete its clean shutdown "
            f"(exit={server_status}, log={server_log})"
        )
    return {
        "exitCode": server_status,
        "client": client,
        "log": server_log,
        "logSha256": sha256_file(server_log),
    }


def _wait_for_injection(
    server_log: Path,
    server: subprocess.Popen[bytes],
    client: subprocess.Popen[bytes],
    client_log: Path,
    timeout: float,
) -> None:
    try:
        wait_for_log(server_log, server, [FORCE_INJECTED], timeout, "runtime")
    except (RuntimeError, TimeoutError) as error:
        # A login failure leaves the server waiting for the injection; report the client, not a timeout.
        client_status = client.poll()
        if client_status not in (None, 0):
            raise RuntimeError(
                "baseline preparation Protocol 763 login failed; "
                f"see {client_log} (exit={client_status})"
            ) from error
        raise


def _start_faulted_server(
    runtime: Path,
    fixture: Path,
    artifacts: Path,
    java_home: Path,
    directory: Path,
    timeout: float,
    username: str,
    failure_boundary: str,
):
    java_port, rust_port = reserve_port(), reserve_port()
    while rust_port == java_port:
        rust_port = reserve_port()
    update_server_properties(fixture / "server.properties", java_port)
    temp, cache = directory / "tmp-fault", directory / "xdg-cache-fault"
    temp.mkdir(mode=0o700)
    cache.mkdir(mode=0o700)
    env = {
        "HOME": str(Path.home()),
        "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "TMPDIR": str(temp),
        "XDG_CACHE_HOME": str(cache),
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_JDK17_HOME": str(java_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(artifacts),
        "PYTHONDONTWRITEBYTECODE": "1",
    }
    if failure_boundary.startswith("region-"):
        env.update(failure_injection_environment(failure_boundary))
        failed_marker = REGION_FAILED
    else:
        env.update(failure_injection_environment(failure_boundary))
        failed_marker = PARTICIPANT_FAILED
    server_log = directory / "fault-server.log"
    with server_log.open("xb") as output:
        server = subprocess.Popen(
            action_smoke._server_command(runtime, fixture, action_once=True),
            cwd=fixture,
            env=env,
            stdin=subprocess.PIPE,
            stdout=output,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        client = None
        try:
            wait_for_log(server_log, server, ["RS_FABRIC_M3_RUST_TRANSPORT_LISTENING "], timeout, "runtime")
            wait_for_log(server_log, server, ["Done ("], timeout, "runtime")
            client_command, client_report, client_log = _client_command(
                directory, 1, rust_port, timeout, username
            )
            with client_log.open("xb") as client_output:
                client = subprocess.Popen(
                    client_command,
                    cwd=Path(__file__).resolve().parents[1],
                    env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"},
                    stdout=client_output,
                    stderr=subprocess.STDOUT,
                    start_new_session=True,
                )
            _wait_for_injection(server_log, server, client, client_log, timeout)
            wait_for_log(server_log, server, [failed_marker], timeout, "runtime")
            try:
                server_status = server.wait(timeout=timeout)
            except subprocess.TimeoutExpired as error:
                action_smoke._stop(server, 10)
                raise RuntimeError("injected durability force failure did not stop the persistent server") from error
            try:
                client_status = client.wait(timeout=10) if client is not None else None
            except subprocess.TimeoutExpired:
                if client is not None:
                    os.killpg(client.pid, signal.SIGTERM)
                    try:
                        client_status = client.wait(timeout=3)
                    except subprocess.TimeoutExpired:
                        os.killpg(client.pid, signal.SIGKILL)
                        client_status = client.wait(timeout=3)
            text = server_log.read_text(encoding="utf-8", errors="replace")
            return {
                "serverStatus": server_status,
                "clientStatus": client_status,
                "serverLog": server_log,
                "position": prepared_baseline_position(text),
                "clientLog": client_log,
                "clientReport": client_report,
                "text": text,
            }
        except BaseException:
            if client is not None and client.poll() is None:
                os.killpg(client.pid, signal.SIGTERM)
                try:
                    client.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    os.killpg(client.pid, signal.SIGKILL)
                    client.wait(timeout=3)
            if server.poll() is None:
                action_smoke._stop(server, 10)
            raise


def _client_saw_air(report_path: Path, position: list[int]) -> bool | None:
    if report_path.is_symlink():
        raise ValueError("Protocol 763 client report must not be a symbolic link")
    if not report_path.is_file() or report_path.stat().st_size == 0:
        return None
    report = json.loads(report_path.read_text(encoding="utf-8"))
    if not isinstance(report, dict):
        return None
    login = report.get("login", report)
    if not isinstance(login, dict):
        return None
    action = login.get("playerAction")
    if not isinstance(action, dict):
        return None
    action_position = action.get("position")
    if (
        not isinstance(action_position, list)
        or len(action_position) != 3
        or any(not isinstance(value, int) or isinstance(value, bool) for value in action_position)
    ):
        return None
    if action_position != position:
        raise ValueError(
            f"Protocol 763 client action position {action_position} differs from requested position {position}"
        )
    updates = action.get("postStopBlockUpdates")
    if not isinstance(updates, list):
        return None
    return any(
        isinstance(update, dict)
        and update.get("position") == position
        and update.get("stateId") == 0
        for update in updates
    )


def run(args: argparse.Namespace) -> dict[str, object]:
    for path in (args.runtime, args.server_template, args.artifact_directory, args.java_home):
        if path.is_symlink():
            raise ValueError(f"smoke input must not be a symlink: {path}")
    runtime, template = args.runtime.resolve(strict=True), args.server_template.resolve(strict=True)
    artifacts, java_home = args.artifact_directory.resolve(strict=True), args.java_home.resolve(strict=True)
    evidence = args.evidence_directory.expanduser()
    if evidence.is_symlink():
        raise ValueError("M3 smoke evidence directory must not be a symbolic link")
    evidence = evidence.resolve()
    if not runtime.is_file() or not os.access(runtime, os.X_OK) or not all(
        path.is_dir() for path in (template, artifacts, java_home)
    ):
        raise ValueError("runtime, server template, artifact directory, or JDK is invalid")
    expected = {
        "frontend": (template / "mods" / "rs-fabric-frontend-0.1.0.jar", time_smoke.FRONTEND_SHA256),
        "bridge": (artifacts / "rs-fabric-bridge.jar", time_smoke.BRIDGE_SHA256),
        "observerAgent": (artifacts / "rs-fabric-frontend-agent.jar", time_smoke.OBSERVER_AGENT_SHA256),
        "worldAuthorityAgent": (artifacts / "librs-fabric-world-authority.so", time_smoke.WORLD_AUTHORITY_AGENT_SHA256),
    }
    artifact_hashes = {name: require_pinned(path, digest, name) for name, (path, digest) in expected.items()}
    repository = Path(__file__).resolve().parents[1]
    if time_smoke.uncommitted_source_status(repository):
        raise ValueError("real-server smoke requires committed runtime and script sources")

    prepare_private_evidence_directory(evidence)
    run_id = uuid.uuid4().hex
    directory = evidence / f"m3-persistent-force-{run_id}"
    directory.mkdir(mode=0o700)
    marker = directory / FIXTURE_MARKER
    marker.write_text(FIXTURE_MARKER_TEXT, encoding="ascii")
    fixture = directory / "server"
    world_name = _world_name(template)
    username = "M3Frc" + run_id[:6]
    participant_rel = wal_smoke.PARTICIPANT_RELATIVE_PATH
    report_path = evidence / f"m3-persistent-force-{run_id}.json"
    try:
        shutil.copytree(template, fixture)
        faulted = _start_faulted_server(
            runtime,
            fixture,
            artifacts,
            java_home,
            directory,
            args.timeout,
            username,
            args.failure_boundary,
        )
        verify_fault_server_exit_status(faulted["serverStatus"], faulted["text"], args.failure_boundary)
        world_identity_path = fixture / world_name / ".rs-fabric-world-identity.json"
        if world_identity_path.is_symlink() or not world_identity_path.is_file():
            raise ValueError("faulted run did not retain its exact world identity")
        world_id = json.loads(world_identity_path.read_text(encoding="utf-8")).get("world_id")
        if not isinstance(world_id, str) or not re.fullmatch(r"[0-9a-f-]{36}", world_id):
            raise ValueError("faulted run world identity is malformed")
        action = verify_faulted_action(faulted["text"], world_id, args.failure_boundary)
        client_text = faulted["clientLog"].read_text(encoding="utf-8", errors="replace")
        position = action["position"]
        if position != faulted["position"]:
            raise ValueError("faulted action coordinate differs from the prepared Glass baseline")
        verify_client_action_attempt(client_text, faulted["text"], position)
        faulted_client_saw_air = _client_saw_air(faulted["clientReport"], action["position"])
        if faulted_client_saw_air is True:
            raise ValueError("Protocol 763 client observed Air before the durable packet gate was released")

        world_root = fixture / world_name
        participant = world_root / participant_rel
        pre_restart_data = wal_smoke._read_participant(phase4_smoke, participant)
        participant_staging_cleanup = None
        if args.failure_boundary.startswith("region-") or args.failure_boundary in {
            "participant-file",
            "participant-directory",
        }:
            pre_restart_state = "pending-wal"
            participant_receipt = verify_pending_participant(pre_restart_data, world_id, action)
            if args.failure_boundary in {"participant-file", "participant-directory"}:
                participant_staging_cleanup = verify_no_participant_staging_candidates(participant)
        else:
            pre_restart_state = "published-committed-candidate"
            participant_receipt = verify_published_candidate_participant(pre_restart_data, world_id, action)
        before_snapshot = wal_smoke.snapshot_participant(
            phase4_smoke, participant, directory, evidence, "participant-before-restart.dat"
        )
        _mark_action_fixture(fixture)
        restart = _start_recovery_server(
            runtime,
            fixture,
            artifacts,
            java_home,
            directory,
            args.timeout,
            username,
            position,
        )
        restart_log = restart["log"].read_text(encoding="utf-8", errors="replace")
        if args.failure_boundary.startswith("region-") or args.failure_boundary in {
            "participant-file",
            "participant-directory",
        }:
            recovery = verify_recovery(restart_log, world_id, action, participant_receipt)
        else:
            recovery = verify_published_candidate_restart(
                restart_log,
                world_id,
                action,
                participant_receipt,
                pre_restart_data["world_authority_checkpoint"],
            )
        blocks = restart["client"].get("chunkBlockStates")
        if not isinstance(blocks, list) or not any(
            isinstance(item, dict) and item.get("position") == position and item.get("stateId") == 0
            for item in blocks
        ):
            raise ValueError("Protocol 763 client did not read Air from the same world after restart")
        committed_data = wal_smoke._read_participant(phase4_smoke, participant)
        committed = phase4_smoke.m3_persisted_receipt_fields(committed_data.get("committed_receipt"))
        participant_reconciled = (
            committed == participant_receipt
            and committed_data.get("pending_receipt") == ""
            and committed_data.get("rollback_receipt") == ""
        )
        if args.failure_boundary == "participant-published-directory":
            participant_reconciled = participant_reconciled and (
                committed_data.get("world_authority_checkpoint")
                == pre_restart_data.get("world_authority_checkpoint")
                and committed_data.get("committed_authority_owner")
                == pre_restart_data.get("committed_authority_owner")
                and committed_data.get("pending_authority_owner")
                == pre_restart_data.get("pending_authority_owner")
            )
        elif args.failure_boundary in {"participant-file", "participant-directory"}:
            verify_participant_file_recovery_owners(committed_data)
        if not participant_reconciled:
            raise ValueError("restart changed the exact participant receipt or failed to clear its pending intent")
        after_snapshot = wal_smoke.snapshot_participant(
            phase4_smoke, participant, directory, evidence, "participant-after-restart.dat"
        )
        if json.loads(world_identity_path.read_text(encoding="utf-8")).get("world_id") != world_id:
            raise ValueError("same-world identity changed across WAL recovery restart")

        report = {
            "schemaVersion": 1,
            "result": "passed",
            "scope": (
                "one persistent offline-loopback Rust action with injected "
                f"{args.failure_boundary} force failure and exact same-world participant recovery"
            ),
            "sourceRevision": subprocess.run(
                ["git", "rev-parse", "HEAD"], cwd=repository, check=True, capture_output=True, text=True
            ).stdout.strip(),
            "sourceTree": subprocess.run(
                ["git", "rev-parse", "HEAD^{tree}"], cwd=repository, check=True, capture_output=True, text=True
            ).stdout.strip(),
            "sourceFilesClean": True,
            "worldId": world_id,
            "worldName": world_name,
            "action": action,
            "failureBoundary": args.failure_boundary,
            "faultedServerExitCode": faulted["serverStatus"],
            "faultedClientExitCode": faulted["clientStatus"],
            "faultedClientActionAttempted": True,
            "preparedGlassPosition": faulted["position"],
            "faultedClientSawAir": faulted_client_saw_air,
            "faultedClientObservationCompleted": faulted_client_saw_air is not None,
            "participantPreRestartState": pre_restart_state,
            "participantStagingCleanup": participant_staging_cleanup,
            "participantReceiptFields": participant_receipt,
            "participantBeforeRestart": before_snapshot,
            "recovery": recovery,
            "restartClientReadback": {"position": position, "stateId": 0},
            "restartServerExitCode": restart["exitCode"],
            "participantAfterRestart": after_snapshot,
            "runtimeSha256": sha256_file(runtime),
            "artifactSha256": artifact_hashes,
            "rawLogDirectory": directory.name,
            "logs": {
                "faultedServer": {"path": faulted["serverLog"].name, "sha256": sha256_file(faulted["serverLog"])},
                "faultedClient": {"path": faulted["clientLog"].name, "sha256": sha256_file(faulted["clientLog"])},
                "restartServer": {"path": restart["log"].name, "sha256": restart["logSha256"]},
            },
            "displayUsed": False,
            "audioUsed": False,
            "prismLaunched": False,
            "desktopInputUsed": False,
            "githubActionsDispatched": False,
        }
    finally:
        if fixture.exists():
            if marker.is_symlink() or not marker.is_file() or marker.read_text(encoding="ascii") != FIXTURE_MARKER_TEXT:
                raise ValueError("refusing to remove a fixture without the exact task-owned cleanup marker")
            if fixture.parent.resolve(strict=True) != directory.resolve(strict=True):
                raise ValueError("refusing to remove a fixture outside this exact task run directory")
            action_marker = fixture / ACTION_FIXTURE_MARKER
            if action_marker.exists() or action_marker.is_symlink():
                if (
                    action_marker.is_symlink()
                    or not action_marker.is_file()
                    or action_marker.read_text(encoding="ascii") != ACTION_FIXTURE_MARKER_TEXT
                ):
                    raise ValueError("refusing to remove a fixture with an unexpected M3 action marker")
            shutil.rmtree(fixture)
        if marker.is_symlink() or not marker.is_file() or marker.read_text(encoding="ascii") != FIXTURE_MARKER_TEXT:
            raise ValueError("refusing to remove an unexpected fixture cleanup marker")
        marker.unlink()
        for name in (
            "tmp-fault",
            "xdg-cache-fault",
            "tmp-recovery",
            "xdg-cache-recovery",
        ):
            path = directory / name
            if path.exists():
                action_smoke._remove_task_cache(directory, path)
    report["fixtureRemoved"] = not fixture.exists()
    report_path.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    report["reportPath"] = str(report_path)
    report["reportSha256"] = sha256_file(report_path)
    print("M3_PERSISTENT_DURABILITY_FORCE_RECOVERY_OK " + json.dumps(report, sort_keys=True))
    return report


def require_evidence_off_tmp(parser: argparse.ArgumentParser, evidence_directory: Path) -> None:
    evidence = evidence_directory.expanduser().resolve()
    if Path("/tmp") in (evidence, *evidence.parents):
        parser.error("M3 smoke output must remain off /tmp")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    add_server_arguments(parser)
    parser.add_argument("--timeout", type=float, default=90)
    parser.add_argument(
        "--failure-boundary",
        choices=(
            "region-file",
            "region-directory",
            "participant-file",
            "participant-directory",
            "participant-published-directory",
        ),
        default=FORCE_FAILURE,
    )
    args = parser.parse_args()
    if args.timeout <= 0 or args.timeout > 120:
        parser.error("--timeout must be greater than zero and no more than 120 seconds")
    require_evidence_off_tmp(parser, args.evidence_directory)
    run(args)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Focused fault-log, receipt, and recovery checks for the persistent M3 runner."""

import argparse
import hashlib
import importlib.util
from pathlib import Path
import json
import tempfile
import unittest
import unittest.mock
from typing import Any


SCRIPT = Path(__file__).with_name("m3-persistent-region-force-recovery-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_persistent_region_force_recovery_smoke", SCRIPT)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError(f"cannot load smoke runner {SCRIPT}")
SMOKE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SMOKE)


WORLD_ID = "11111111-2222-4333-8444-555555555555"
POSITION = (6, 76, 6)
REGION_EXPECTED = SMOKE.REGION_FAULT_EXPECTED_MARKER
PARTICIPANT_EXPECTED = SMOKE.PARTICIPANT_FAULT_EXPECTED_MARKER


def expected_line(marker: str, durable_receipt: str = "false", packet_gate_released: str = "false") -> str:
    return (
        f"{marker} generation=1 world_snapshot_sequence=1 accepted_action_receipts=0 rust_grants=1 "
        f"java_acks=1 durable_receipt={durable_receipt} packet_gate_released={packet_gate_released}"
    )


def successful_fault_log(boundary: str = "file") -> str:
    return "\n".join(
        (
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
            f"world_id={WORLD_ID} epoch=epoch operation_sequence=1 idempotency_key=key generation=1 "
            "uuid=player dimension=minecraft:overworld "
            "position=class_2338{x=6, y=76, z=6} expected=minecraft:glass result=minecraft:air "
            "state_id=0 vanilla_handler=true server_thread=true durable=false",
            "RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision=1 chunk_x=0 chunk_z=0 "
            "file_force=true directory_force=true digest=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_COMPLETED chunk_x=0 chunk_z=0 "
            "worker_future_completed=true server_thread_wait=false",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED "
            f"artifact=region boundary={boundary}",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILED "
            f"artifact=region boundary={boundary} error=java.io.IOException",
            "RS_FABRIC_M3_REGION_DURABILITY_FAILED chunk_x=0 chunk_z=0 error=java.io.IOException "
            "message=injected durable_receipt=false restart_reconciliation_required=true",
        )
    )


def successful_participant_fault_log() -> str:
    digest = "a" * 64
    return "\n".join(
        (
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
            f"world_id={WORLD_ID} epoch=epoch operation_sequence=1 idempotency_key=key generation=1 "
            "uuid=player dimension=minecraft:overworld "
            "position=class_2338{x=6, y=76, z=6} expected=minecraft:glass result=minecraft:air "
            "state_id=0 vanilla_handler=true server_thread=true durable=false",
            "RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision=1 chunk_x=0 chunk_z=0 "
            f"file_force=true directory_force=true digest={digest}",
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=0 chunk_z=0 "
            "storage_worker_batch_future_completed=true region_file_force=true region_directory_force=true "
            "region_readback=true region_durability_worker=true final_storage_worker_batch_future_completed=true "
            "server_thread_wait=false",
            "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_ENCODED revision=1 cells=1 bytes=164",
            "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED revision=1 chunk_x=0 chunk_z=0 "
            "region_worker_complete=true region_file_force=true region_directory_force=true "
            "candidate_serialized=true candidate_wal_cleared=true canonical_wal_preserved=true "
            f"participant_file_force_pending=true digest={digest}",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED sequence=7 revision=1 "
            "participant_file=rsfabric_m3_world_commit.dat candidate_bytes=516 "
            "candidate_write_force_readback_worker=true atomic_publish_after_candidate_force=true "
            "canonical_wal_preserved=true server_thread_wait=false receipt_deferred=true",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=participant "
            "boundary=published-directory stage=canonical-directory-after-atomic-replace candidate_published=true",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILED artifact=participant boundary=directory error=java.io.IOException",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED stage=canonical-directory-force "
            "candidate_published=true canonical_directory_force=false canonical_path_readback_pending=true",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED revision=1 "
            "tick_fence_held=true receipt_retry_blocked=true restart_reconciliation_required=true",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED revision=1 "
            "error=java.lang.IllegalStateException message=M3 participant force/readback worker failed "
            "durable_receipt=false restart_reconciliation_required=true",
        )
    )


def successful_participant_prepublication_fault_log(boundary: str) -> str:
    if boundary not in {"file", "directory"}:
        raise ValueError("unsupported participant prepublication fixture boundary")
    digest = pending_fields(WORLD_ID)[-1]
    return "\n".join(
        (
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
            f"world_id={WORLD_ID} epoch=epoch operation_sequence=1 idempotency_key=key generation=1 "
            "uuid=player dimension=minecraft:overworld "
            "position=class_2338{x=6, y=76, z=6} expected=minecraft:glass result=minecraft:air "
            "state_id=0 vanilla_handler=true server_thread=true durable=false",
            "RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision=1 chunk_x=0 chunk_z=0 "
            f"file_force=true directory_force=true digest={digest}",
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=0 chunk_z=0 "
            "storage_worker_batch_future_completed=true region_file_force=true region_directory_force=true "
            "region_readback=true region_durability_worker=true final_storage_worker_batch_future_completed=true "
            "server_thread_wait=false",
            "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_ENCODED revision=1 cells=1 bytes=164",
            "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED revision=1 chunk_x=0 chunk_z=0 "
            "region_worker_complete=true region_file_force=true region_directory_force=true "
            "candidate_serialized=true candidate_wal_cleared=true canonical_wal_preserved=true "
            f"participant_file_force_pending=true digest={digest}",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED sequence=7 revision=1 "
            "participant_file=rsfabric_m3_world_commit.dat candidate_bytes=516 "
            "candidate_write_force_readback_worker=true atomic_publish_after_candidate_force=true "
            "canonical_wal_preserved=true server_thread_wait=false receipt_deferred=true",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED "
            f"artifact=participant boundary={boundary}",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILED "
            f"artifact=participant boundary={boundary} error=java.io.IOException",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED revision=1 "
            "tick_fence_held=true receipt_retry_blocked=true restart_reconciliation_required=true",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED revision=1 "
            "error=java.lang.IllegalStateException message=M3 participant force/readback worker failed "
            "durable_receipt=false restart_reconciliation_required=true",
        )
    )


def successful_participant_file_fault_log() -> str:
    return successful_participant_prepublication_fault_log("file")


def successful_participant_directory_fault_log() -> str:
    return successful_participant_prepublication_fault_log("directory")


def pending_fields(world_id: str) -> list[str]:
    fields = [
        "RSFCP", "1", world_id, "epoch", "scope", "7", "1", "minecraft:overworld",
        "6", "76", "6", "minecraft:glass", "519", "minecraft:air", "0", "",
    ]
    fields[-1] = hashlib.sha256("|".join(fields[:-1]).encode("ascii")).hexdigest()
    return fields


def pending_data(encoded: str) -> dict:
    return {
        "schema": 6,
        "committed_receipt": "",
        "pending_receipt": encoded,
        "rollback_receipt": encoded,
        "world_authority_checkpoint": "",
        "committed_authority_owner": "unknown",
        "pending_authority_owner": "rust",
    }


def published_candidate_data(encoded: str) -> dict:
    return {
        "schema": 6,
        "committed_receipt": encoded,
        "pending_receipt": "",
        "rollback_receipt": "",
        "world_authority_checkpoint": "checkpoint-v1",
        "committed_authority_owner": "rust",
        "pending_authority_owner": "unknown",
    }


def published_candidate_restart_case():
    digest = "a" * 64
    action = {
        "revision": 1,
        "intentDigest": digest,
        "participantSequence": 7,
        "position": list(POSITION),
    }
    committed = [
        "RSFCP",
        "1",
        WORLD_ID,
        "epoch",
        "scope",
        "7",
        "1",
        "minecraft:overworld",
        "6",
        "76",
        "6",
        "minecraft:glass",
        "519",
        "minecraft:air",
        "0",
        digest,
    ]
    checkpoint = "checkpoint-v1"
    log = "\n".join(
        (
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_ACCEPTED revision=1",
            "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED "
            f"revision=1 cells=1 bytes={len(checkpoint.encode('utf-8'))} complete=true",
            "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED "
            f"world_id={WORLD_ID} sequence=7 revision=1 dimension=minecraft:overworld "
            f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} after=minecraft:air "
            f"after_state_id=0 checkpoint_present=true digest={digest}",
        )
    )
    return action, committed, checkpoint, log


class PersistentRegionForceRecoverySmokeTests(unittest.TestCase):
    def test_restart_uses_the_durable_readback_only_recovery_profile(self):
        self.assertEqual(
            [
                "runtime",
                "--m3-player-action-smoke-reload-air-readback",
                "world",
                "-9,71,6",
            ],
            SMOKE._recovery_server_command(
                Path("runtime"), Path("world"), [-9, 71, 6]
            ),
        )

    def test_prepared_baseline_parser_requires_exact_glass_and_position(self):
        self.assertEqual(
            [-9, 71, 6],
            SMOKE.prepared_baseline_position(
                "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED "
                "position=-9,71,6 block=minecraft:glass state_id=519 region_file_force=true"
            ),
        )
        with self.assertRaisesRegex(ValueError, "exact durable Glass"):
            SMOKE.prepared_baseline_position(
                "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED "
                "position=-9,71,6 block=minecraft:stone state_id=112"
            )

    def test_fault_run_is_one_client_session_that_logs_in_and_breaks_the_baseline(self) -> None:
        # The runtime admits one session for a region-force fault (the expected-failure
        # validator rejects a completed earlier session), so the baseline login and the
        # break must share one client. A second preparation client would be refused.
        launched = []
        baseline = (
            "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED "
            "position=-12,70,5 block=minecraft:glass state_id=519 region_file_force=true"
        )

        class FakeProcess:
            def __init__(self, command: list[str], **options: Any) -> None:
                launched.append(command)
                # Never a live group: the error path would otherwise signal a real process group.
                self.pid = 2_000_000_000
                self.is_server = command[0] == "runtime"
                if self.is_server:
                    options["stdout"].write((baseline + "\n").encode("ascii"))
                    options["stdout"].flush()

            def wait(self, **_options: Any) -> int:
                # The injected fault stops the server cleanly (exit 0); the client exits cleanly too.
                return 0

            def poll(self) -> int:
                return 0

        ports = iter((25001, 25002))
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            fixture = root / "fixture"
            fixture.mkdir()
            with (
                unittest.mock.patch.object(SMOKE, "reserve_port", lambda: next(ports)),
                unittest.mock.patch.object(SMOKE, "update_server_properties", lambda *_: None),
                unittest.mock.patch.object(SMOKE, "wait_for_log", lambda *_args, **_kwargs: None),
                unittest.mock.patch.object(SMOKE.subprocess, "Popen", FakeProcess),
                unittest.mock.patch.object(
                    SMOKE.subprocess,
                    "run",
                    side_effect=AssertionError("baseline preparation must not run as a second client"),
                ),
            ):
                result = SMOKE._start_faulted_server(
                    Path("runtime"),
                    fixture,
                    root,
                    root,
                    root,
                    30,
                    "player",
                    "region-file",
                )
        clients = [command for command in launched if "phase1-smoke.py" in " ".join(command)]
        self.assertEqual(1, len(clients))
        self.assertEqual(
            ["--m3-break-block", "auto", "--m3-break-block-state-id", "auto"],
            clients[0][clients[0].index("--m3-break-block") : clients[0].index("--m3-break-block") + 4],
        )
        self.assertEqual([-12, 70, 5], result["position"])

    def test_recovery_fixture_gets_the_required_owned_marker_without_overwrite(self):
        with tempfile.TemporaryDirectory() as temporary:
            fixture = Path(temporary) / "server"
            fixture.mkdir()
            marker = SMOKE._mark_action_fixture(fixture)
            self.assertEqual(SMOKE.ACTION_FIXTURE_MARKER_TEXT, marker.read_text(encoding="ascii"))
            with self.assertRaisesRegex(ValueError, "already contains"):
                SMOKE._mark_action_fixture(fixture)

    def test_recovery_server_uses_offline_auth_properties_exactly_once(self):
        with tempfile.TemporaryDirectory() as temporary:
            properties = Path(temporary) / "server.properties"
            properties.write_text("online-mode=true\nserver-port=25565\n", encoding="ascii")
            SMOKE._set_recovery_server_offline_mode(properties)
            self.assertEqual(
                "online-mode=false\nserver-port=25565\n",
                properties.read_text(encoding="ascii"),
            )
            properties.write_text(
                "online-mode=true\nonline-mode=true\n", encoding="ascii"
            )
            with self.assertRaisesRegex(ValueError, "one online-mode=true"):
                SMOKE._set_recovery_server_offline_mode(properties)

    def test_marker_parser_rejects_duplicate_fields(self):
        with self.assertRaisesRegex(ValueError, "duplicate"):
            SMOKE.marker_fields("MARKER one=1 one=2", "MARKER ")

    def test_evidence_directory_is_created_with_private_permissions(self):
        with tempfile.TemporaryDirectory(dir=Path.home() / ".cache") as temporary:
            evidence = Path(temporary) / "evidence"
            self.assertEqual(evidence, SMOKE.prepare_private_evidence_directory(evidence))
            self.assertEqual(0o700, evidence.stat().st_mode & 0o777)

    def test_evidence_directory_rejects_group_or_other_access(self):
        with tempfile.TemporaryDirectory(dir=Path.home() / ".cache") as temporary:
            evidence = Path(temporary) / "evidence"
            evidence.mkdir(mode=0o700)
            evidence.chmod(0o770)
            with self.assertRaisesRegex(ValueError, "must be private"):
                SMOKE.prepare_private_evidence_directory(evidence)

    def test_evidence_directory_rejects_group_or_other_writable_parent(self):
        with tempfile.TemporaryDirectory(dir=Path.home() / ".cache") as temporary:
            parent = Path(temporary) / "task"
            parent.mkdir(mode=0o700)
            parent.chmod(0o770)
            with self.assertRaisesRegex(ValueError, "parent not protected from other users"):
                SMOKE.prepare_private_evidence_directory(parent / "evidence")

    def test_fault_log_requires_region_file_force_failure_and_pending_commit(self):
        action = SMOKE.verify_faulted_action(successful_fault_log(), WORLD_ID)
        self.assertEqual(action["position"], list(POSITION))
        self.assertFalse(action["durableReceiptAccepted"])
        self.assertFalse(action["packetGateReleased"])

    def test_fault_log_accepts_region_directory_force_failure_only_when_requested(self):
        action = SMOKE.verify_faulted_action(
            successful_fault_log("directory"), WORLD_ID, "region-directory"
        )
        self.assertEqual(
            {"artifact": "region", "boundary": "directory"},
            action["regionForceFailure"],
        )
        with self.assertRaisesRegex(ValueError, "exact injected fault"):
            SMOKE.verify_faulted_action(
                successful_fault_log("directory"), WORLD_ID, "region-file"
            )

    def test_participant_published_directory_fault_selects_only_its_narrow_environment_variable(self):
        self.assertEqual(
            {SMOKE.PARTICIPANT_FORCE_FAILURE_ENV: "participant-published-directory"},
            SMOKE.failure_injection_environment("participant-published-directory"),
        )
        self.assertEqual(
            {SMOKE.FORCE_FAILURE_ENV: "region-directory"},
            SMOKE.failure_injection_environment("region-directory"),
        )
        self.assertEqual(
            {SMOKE.PARTICIPANT_FORCE_FAILURE_ENV: "participant-directory"},
            SMOKE.failure_injection_environment("participant-directory"),
        )

    def test_participant_file_fault_selects_the_participant_failure_variable(self):
        self.assertEqual(
            {SMOKE.PARTICIPANT_FORCE_FAILURE_ENV: "participant-file"},
            SMOKE.failure_injection_environment("participant-file"),
        )

    def test_participant_directory_fault_requires_staging_directory_failure_and_pending_wal(self):
        action = SMOKE.verify_faulted_action(
            successful_participant_directory_fault_log(), WORLD_ID, "participant-directory"
        )
        self.assertEqual("pending-wal", action["participantState"])
        self.assertEqual(7, action["participantSequence"])
        self.assertFalse(action["durableReceiptAccepted"])
        self.assertFalse(action["packetGateReleased"])
        encoded = "|".join(pending_fields(WORLD_ID))
        self.assertEqual(
            pending_fields(WORLD_ID),
            SMOKE.verify_pending_participant(pending_data(encoded), WORLD_ID, action),
        )

    def test_participant_directory_fault_rejects_wrong_stage_publication_or_boundary(self):
        log = successful_participant_directory_fault_log().replace(
            "boundary=directory", "boundary=published-directory stage=canonical-directory-after-atomic-replace "
            "candidate_published=true", 1
        )
        with self.assertRaisesRegex(ValueError, "exact injected fault"):
            SMOKE.verify_faulted_action(log, WORLD_ID, "participant-directory")
        log = successful_participant_directory_fault_log() + (
            "\nRS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED "
            "stage=canonical-directory-force candidate_published=true canonical_directory_force=false "
            "canonical_path_readback_pending=true"
        )
        with self.assertRaisesRegex(ValueError, "unexpectedly published"):
            SMOKE.verify_faulted_action(log, WORLD_ID, "participant-directory")

    def test_participant_fault_log_requires_published_candidate_then_directory_force_failure(self):
        action = SMOKE.verify_faulted_action(
            successful_participant_fault_log(), WORLD_ID, "participant-published-directory"
        )
        self.assertEqual("published-committed-candidate", action["participantState"])
        self.assertEqual(7, action["participantSequence"])
        self.assertFalse(action["durableReceiptAccepted"])
        self.assertFalse(action["packetGateReleased"])

    def test_participant_file_fault_requires_staging_force_failure_and_pending_wal(self):
        action = SMOKE.verify_faulted_action(
            successful_participant_file_fault_log(), WORLD_ID, "participant-file"
        )
        self.assertEqual("pending-wal", action["participantState"])
        self.assertEqual(7, action["participantSequence"])
        self.assertFalse(action["durableReceiptAccepted"])
        self.assertFalse(action["packetGateReleased"])
        encoded = "|".join(pending_fields(WORLD_ID))
        self.assertEqual(
            pending_fields(WORLD_ID),
            SMOKE.verify_pending_participant(pending_data(encoded), WORLD_ID, action),
        )

    def test_participant_file_fault_rejects_candidate_publication_or_wrong_boundary(self):
        log = successful_participant_file_fault_log().replace(
            "boundary=file", "boundary=published-directory stage=canonical-directory-after-atomic-replace "
            "candidate_published=true", 1
        )
        with self.assertRaisesRegex(ValueError, "exact injected fault"):
            SMOKE.verify_faulted_action(log, WORLD_ID, "participant-file")
        log = successful_participant_file_fault_log() + (
            "\nRS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED "
            "stage=canonical-directory-force candidate_published=true canonical_directory_force=false "
            "canonical_path_readback_pending=true"
        )
        with self.assertRaisesRegex(ValueError, "unexpectedly published"):
            SMOKE.verify_faulted_action(log, WORLD_ID, "participant-file")

    def test_staging_candidate_cleanup_verifier_rejects_leftover_temp(self):
        with tempfile.TemporaryDirectory() as temporary:
            participant = Path(temporary) / "rsfabric_m3_world_commit.dat"
            participant.write_bytes(b"canonical")
            self.assertEqual(
                {"checked": True, "remaining": 0},
                SMOKE.verify_no_participant_staging_candidates(participant),
            )
            staging = participant.with_name(participant.name + ".pending-test.tmp")
            staging.write_bytes(b"incomplete")
            with self.assertRaisesRegex(ValueError, "staging candidate remained"):
                SMOKE.verify_no_participant_staging_candidates(participant)

    def test_participant_file_restart_requires_rust_committed_authority_owner(self):
        recovered = {
            "committed_authority_owner": "rust",
            "pending_authority_owner": "unknown",
        }
        self.assertIsNone(SMOKE.verify_participant_file_recovery_owners(recovered))
        for changed in (
            {**recovered, "committed_authority_owner": "unknown"},
            {**recovered, "pending_authority_owner": "rust"},
        ):
            with self.assertRaisesRegex(ValueError, "exact Rust authority owner"):
                SMOKE.verify_participant_file_recovery_owners(changed)

    def test_participant_fault_log_rejects_candidate_not_published_or_gate_release(self):
        log = successful_participant_fault_log().replace("candidate_published=true", "candidate_published=false", 1)
        with self.assertRaisesRegex(ValueError, "exact injected fault"):
            SMOKE.verify_faulted_action(log, WORLD_ID, "participant-published-directory")
        log = successful_participant_fault_log() + (
            "\nRS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED tick=1"
        )
        with self.assertRaisesRegex(ValueError, "durable success marker"):
            SMOKE.verify_faulted_action(log, WORLD_ID, "participant-published-directory")

    def test_published_participant_candidate_must_match_exact_action_and_checkpoint(self):
        fields = pending_fields(WORLD_ID)
        fields[5] = "7"
        fields[-1] = hashlib.sha256("|".join(fields[:-1]).encode("ascii")).hexdigest()
        action = {
            "position": list(POSITION),
            "revision": 1,
            "participantSequence": 7,
            "intentDigest": fields[-1],
        }
        data = published_candidate_data("|".join(fields))
        self.assertEqual(
            fields, SMOKE.verify_published_candidate_participant(data, WORLD_ID, action)
        )
        data["world_authority_checkpoint"] = ""
        with self.assertRaisesRegex(ValueError, "exact committed Rust action"):
            SMOKE.verify_published_candidate_participant(data, WORLD_ID, action)

    def test_already_published_candidate_restart_requires_exact_rust_restore_markers(self):
        action, committed, checkpoint, log = published_candidate_restart_case()
        recovery = SMOKE.verify_published_candidate_restart(
            log, WORLD_ID, action, committed, checkpoint
        )
        self.assertEqual("accepted-already-published-candidate", recovery["outcome"])
        with self.assertRaisesRegex(ValueError, "expected one"):
            SMOKE.verify_published_candidate_restart("", WORLD_ID, action, committed, checkpoint)

    def test_already_published_candidate_restart_rejects_missing_or_duplicate_restore_markers(self):
        action, committed, checkpoint, log = published_candidate_restart_case()
        markers = (
            SMOKE.WORLD_COMMIT_BASELINE_ACCEPTED,
            SMOKE.WORLD_AUTHORITY_CHECKPOINT_RESTORED,
            SMOKE.WORLD_COMMIT_BASELINE_RESTORED,
        )
        for marker in markers:
            with self.subTest(marker=marker), self.assertRaisesRegex(ValueError, "expected one"):
                SMOKE.verify_published_candidate_restart(
                    "\n".join(line for line in log.splitlines() if not line.startswith(marker)),
                    WORLD_ID,
                    action,
                    committed,
                    checkpoint,
                )
            row = next(line for line in log.splitlines() if line.startswith(marker))
            with self.subTest(duplicate=marker), self.assertRaisesRegex(ValueError, "expected one"):
                SMOKE.verify_published_candidate_restart(
                    f"{log}\n{row}", WORLD_ID, action, committed, checkpoint
                )

    def test_already_published_candidate_restart_rejects_wrong_checkpoint_or_action_identity(self):
        action, committed, checkpoint, log = published_candidate_restart_case()
        for old, new in (
            ("sequence=7 revision=1", "sequence=8 revision=1"),
            ("world_id=" + WORLD_ID, "world_id=" + "3" * 36),
            ("dimension=minecraft:overworld", "dimension=minecraft:the_end"),
            ("position=6,76,6", "position=7,76,6"),
            ("after=minecraft:air", "after=minecraft:gold_block"),
            ("after_state_id=0", "after_state_id=2091"),
            ("checkpoint_present=true", "checkpoint_present=false"),
            ("digest=" + "a" * 64, "digest=" + "b" * 64),
        ):
            with self.subTest(old=old), self.assertRaisesRegex(
                ValueError, "exact Rust authority baseline"
            ):
                SMOKE.verify_published_candidate_restart(
                    log.replace(old, new), WORLD_ID, action, committed, checkpoint
                )
        for old, new in (
            ("revision=1 cells=1", "revision=2 cells=1"),
            ("revision=1 cells=1", "revision=1 cells=2"),
            ("complete=true", "complete=false"),
            ("bytes=13", "bytes=14"),
        ):
            with self.subTest(old=old), self.assertRaisesRegex(
                ValueError, "exact Rust authority baseline"
            ):
                SMOKE.verify_published_candidate_restart(
                    log.replace(old, new), WORLD_ID, action, committed, checkpoint
                )
        with self.assertRaisesRegex(ValueError, "out of order"):
            SMOKE.verify_published_candidate_restart(
                "\n".join(reversed(log.splitlines())),
                WORLD_ID,
                action,
                committed,
                checkpoint,
            )
        with self.assertRaisesRegex(ValueError, "encoded Rust authority checkpoint"):
            SMOKE.verify_published_candidate_restart(log, WORLD_ID, action, committed, "")

    def test_already_published_candidate_restart_rejects_replay_or_pending_wal_recovery(self):
        action, committed, checkpoint, log = published_candidate_restart_case()
        for marker in (
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED replay=true",
            "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED outcome=promoted",
        ):
            with self.subTest(marker=marker), self.assertRaisesRegex(ValueError, "replayed|pending WAL"):
                SMOKE.verify_published_candidate_restart(
                    f"{log}\n{marker}", WORLD_ID, action, committed, checkpoint
                )

    def test_fault_log_rejects_released_packet_gate(self):
        log = successful_fault_log() + "\nRS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED tick=7"
        with self.assertRaisesRegex(ValueError, "durable success marker"):
            SMOKE.verify_faulted_action(log, WORLD_ID)

    def test_fault_log_rejects_wrong_failure_boundary(self):
        log = successful_fault_log().replace("boundary=file", "boundary=directory")
        with self.assertRaisesRegex(ValueError, "exact injected fault"):
            SMOKE.verify_faulted_action(log, WORLD_ID)

    def test_fault_log_rejects_force_failure_at_a_different_boundary(self):
        log = successful_fault_log("directory").replace(
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILED artifact=region boundary=directory",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILED artifact=region boundary=file",
        )
        with self.assertRaisesRegex(ValueError, "exact injected boundary"):
            SMOKE.verify_faulted_action(log, WORLD_ID, "region-directory")

    def test_fault_log_rejects_reordered_boundary_events(self):
        lines = successful_fault_log().splitlines()
        lines[0], lines[1] = lines[1], lines[0]
        with self.assertRaisesRegex(ValueError, "must be ordered"):
            SMOKE.verify_faulted_action("\n".join(lines), WORLD_ID)

    def test_fault_log_rejects_duplicate_final_storage_barrier(self):
        barrier = (
            "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_COMPLETED chunk_x=0 chunk_z=0 "
            "worker_future_completed=true server_thread_wait=false"
        )
        with self.assertRaisesRegex(ValueError, "expected one"):
            SMOKE.verify_faulted_action(successful_fault_log() + "\n" + barrier, WORLD_ID)

    def test_fault_log_rejects_region_chunk_mismatch_at_each_failure_marker(self):
        prefixes = (
            SMOKE.INTENT_PERSISTED,
            "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_COMPLETED ",
            SMOKE.REGION_FAILED,
        )
        for prefix in prefixes:
            with self.subTest(marker=prefix):
                lines = successful_fault_log().splitlines()
                index = next(i for i, line in enumerate(lines) if line.startswith(prefix))
                lines[index] = lines[index].replace(
                    "chunk_x=0 chunk_z=0", "chunk_x=1 chunk_z=0", 1
                )
                with self.assertRaisesRegex(ValueError, "chunk does not match"):
                    SMOKE.verify_faulted_action("\n".join(lines), WORLD_ID)

    def test_fault_log_uses_floor_chunk_coordinates_for_negative_blocks(self):
        log = successful_fault_log().replace(
            "x=6, y=76, z=6", "x=-1, y=76, z=-1"
        ).replace("chunk_x=0 chunk_z=0", "chunk_x=-1 chunk_z=-1")
        self.assertEqual(
            [-1, 76, -1], SMOKE.verify_faulted_action(log, WORLD_ID)["position"]
        )

    def test_fault_server_stops_cleanly_with_only_the_injected_failure_text(self) -> None:
        fault_log = "\n".join(
            (
                "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=region boundary=file",
                "RS_FABRIC_M3_DURABILITY_FORCE_FAILED artifact=region boundary=file error=java.io.IOException",
                "RS_FABRIC_M3_REGION_DURABILITY_FAILED chunk_x=0 chunk_z=0 durable_receipt=false",
                expected_line(REGION_EXPECTED),
                "RS_FABRIC_M3_TICK_SUMMARY tick_failure=None",
            )
        )
        SMOKE.verify_fault_server_exit_status(0, fault_log, "region-file")

    def test_each_failure_boundary_accepts_its_own_expected_marker(self) -> None:
        logs = {
            "region-file": successful_fault_log("file"),
            "region-directory": successful_fault_log("directory"),
            "participant-file": successful_participant_file_fault_log(),
            "participant-directory": successful_participant_directory_fault_log(),
            "participant-published-directory": successful_participant_fault_log(),
        }
        self.assertEqual(set(logs), set(SMOKE.FAULT_EXPECTATIONS))
        for boundary, log in logs.items():
            with self.subTest(boundary=boundary):
                marker = SMOKE.fault_expectation(boundary).expected_marker
                SMOKE.verify_fault_server_exit_status(0, log + "\n" + expected_line(marker), boundary)

    def test_each_failure_boundary_rejects_the_other_familys_expected_marker(self) -> None:
        cases = (
            ("region-file", successful_fault_log("file"), PARTICIPANT_EXPECTED),
            ("region-directory", successful_fault_log("directory"), PARTICIPANT_EXPECTED),
            ("participant-file", successful_participant_file_fault_log(), REGION_EXPECTED),
            ("participant-directory", successful_participant_directory_fault_log(), REGION_EXPECTED),
            ("participant-published-directory", successful_participant_fault_log(), REGION_EXPECTED),
        )
        for boundary, log, marker in cases:
            with (
                self.subTest(boundary=boundary, marker=marker),
                self.assertRaisesRegex(ValueError, "expected exactly one"),
            ):
                SMOKE.verify_fault_server_exit_status(0, log + "\n" + expected_line(marker), boundary)

    def test_participant_boundary_rejects_region_failure_text(self) -> None:
        log = (
            successful_participant_file_fault_log()
            + "\nRS_FABRIC_M3_REGION_DURABILITY_FAILED chunk_x=0 chunk_z=0 durable_receipt=false"
            + "\n"
            + expected_line(PARTICIPANT_EXPECTED)
        )
        with self.assertRaisesRegex(ValueError, "unexpected failure text"):
            SMOKE.verify_fault_server_exit_status(0, log, "participant-file")

    def test_only_the_published_directory_boundary_may_print_the_publish_failure(self) -> None:
        publish = (
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED stage=canonical-directory-force "
            "candidate_published=true canonical_directory_force=false canonical_path_readback_pending=true"
        )
        log = successful_participant_file_fault_log() + "\n" + publish + "\n" + expected_line(PARTICIPANT_EXPECTED)
        with self.assertRaisesRegex(ValueError, "unexpected failure text"):
            SMOKE.verify_fault_server_exit_status(0, log, "participant-file")
        published = successful_participant_fault_log() + "\n" + expected_line(PARTICIPANT_EXPECTED)
        SMOKE.verify_fault_server_exit_status(0, published, "participant-published-directory")

    def test_expected_marker_must_be_printed_after_its_failure_markers(self) -> None:
        log = expected_line(REGION_EXPECTED) + "\n" + successful_fault_log("file")
        with self.assertRaisesRegex(ValueError, "printed before its failure markers"):
            SMOKE.verify_fault_server_exit_status(0, log, "region-file")

    def test_exactly_one_expected_marker_is_required_per_boundary(self) -> None:
        clean = successful_fault_log("file")
        for label, log in (
            ("none", clean),
            ("two", clean + "\n" + expected_line(REGION_EXPECTED) + "\n" + expected_line(REGION_EXPECTED)),
        ):
            with self.subTest(case=label), self.assertRaisesRegex(ValueError, "expected exactly one"):
                SMOKE.verify_fault_server_exit_status(0, log, "region-file")

    def test_expected_line_must_report_no_durable_receipt_or_packet_release(self) -> None:
        clean = successful_fault_log("file")
        for label, line in (
            ("durable receipt", expected_line(REGION_EXPECTED, durable_receipt="true")),
            ("packet gate", expected_line(REGION_EXPECTED, packet_gate_released="true")),
            ("missing fields", REGION_EXPECTED + " generation=1"),
        ):
            with self.subTest(case=label), self.assertRaisesRegex(ValueError, "must not release a durable receipt"):
                SMOKE.verify_fault_server_exit_status(0, clean + "\n" + line, "region-file")

    def test_any_durable_true_marker_fails_the_fault_run(self) -> None:
        log = successful_fault_log("file") + "\n" + expected_line(REGION_EXPECTED)
        with self.assertRaisesRegex(ValueError, "printed a durable receipt"):
            SMOKE.verify_fault_server_exit_status(
                0, log + "\nRS_FABRIC_M3_WORLD_COMMIT_FINAL revision=1 durable=true", "region-file"
            )

    def test_fault_server_rejects_non_clean_exit_missing_marker_durable_receipt_or_other_failures(self) -> None:
        clean = expected_line(REGION_EXPECTED)
        cases = (
            ("exactly one", "no marker here"),
            ("durable receipt", clean + "\nRS_FABRIC_M3_X durable_receipt=true"),
            ("durable arm", clean + "\nRS_FABRIC_M3_WORLD_COMMIT_FINAL durable=true"),
            ("unexpected failure", clean + "\nRS_FABRIC_M3_OTHER_FAILED reason=unknown"),
        )
        for label, log in cases:
            with self.subTest(case=label), self.assertRaises(ValueError):
                SMOKE.verify_fault_server_exit_status(0, log, "region-file")
        for boundary in SMOKE.FAULT_EXPECTATIONS:
            with (
                self.subTest(exit_status=1, boundary=boundary),
                self.assertRaisesRegex(ValueError, "must stop the faulted server cleanly"),
            ):
                SMOKE.verify_fault_server_exit_status(1, expected_line(REGION_EXPECTED), boundary)
        with self.assertRaisesRegex(ValueError, "unsupported persistent M3 force failure boundary"):
            SMOKE.verify_fault_server_exit_status(0, clean, "participant-everything")

    def run_faulted(self, boundary: str, *, status: int, log: str, prepared: list[int]) -> None:
        """Drive run() with a fake faulted server, so run's own call sites are what the test exercises."""
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            runtime = root / "runtime"
            runtime.write_text("", encoding="ascii")
            runtime.chmod(0o700)
            template = root / "template"
            (template / "world").mkdir(parents=True)
            (template / "server.properties").write_text("level-name=world\n", encoding="ascii")
            identity = {"world_id": WORLD_ID}
            (template / "world" / ".rs-fabric-world-identity.json").write_text(json.dumps(identity), encoding="ascii")
            artifacts, java_home = root / "artifacts", root / "jdk"
            artifacts.mkdir()
            java_home.mkdir()
            evidence = root / "evidence"
            evidence.mkdir(mode=0o700)
            client_log = root / "client.log"
            client_log.write_text("", encoding="utf-8")
            faulted = {
                "serverStatus": status,
                "clientStatus": 0,
                "serverLog": root / "fault-server.log",
                "position": prepared,
                "clientLog": client_log,
                "clientReport": root / "client-report.json",
                "text": log,
            }
            args = argparse.Namespace(
                runtime=runtime, server_template=template, artifact_directory=artifacts, java_home=java_home,
                evidence_directory=evidence, timeout=30, failure_boundary=boundary,
            )
            with (
                unittest.mock.patch.object(SMOKE, "require_pinned", lambda _path, digest, _label: digest),
                unittest.mock.patch.object(SMOKE.time_smoke, "uncommitted_source_status", lambda _path: False),
                unittest.mock.patch.object(SMOKE, "prepare_private_evidence_directory", lambda path: path),
                unittest.mock.patch.object(SMOKE, "_start_faulted_server", lambda *_args, **_kwargs: faulted),
            ):
                SMOKE.run(args)

    def test_run_rejects_a_faulted_server_that_does_not_stop_cleanly(self) -> None:
        log = successful_fault_log("file") + "\n" + expected_line(REGION_EXPECTED)
        with self.assertRaisesRegex(ValueError, "must stop the faulted server cleanly"):
            self.run_faulted("region-file", status=1, log=log, prepared=list(POSITION))

    def test_run_rejects_a_break_that_is_not_the_prepared_glass_position(self) -> None:
        log = successful_fault_log("file") + "\n" + expected_line(REGION_EXPECTED)
        with self.assertRaisesRegex(ValueError, "differs from the prepared Glass baseline"):
            self.run_faulted("region-file", status=0, log=log, prepared=[-9, 71, 6])

    def test_client_login_failure_is_reported_as_a_login_failure_not_a_timeout(self) -> None:
        class FailedLoginProcess:
            def __init__(self, command: list[str], **_options: Any) -> None:
                self.pid = 2_000_000_000
                self.exit_code = 0 if command[0] == "runtime" else 1

            def poll(self) -> int:
                return self.exit_code

            def wait(self, **_options: Any) -> int:
                return self.exit_code

        def wait_for_log(_path: Path, _process: object, markers: list[str], _timeout: float, _label: str) -> str:
            if list(markers) == [SMOKE.FORCE_INJECTED]:
                raise TimeoutError("runtime did not emit the injection")
            return ""

        ports = iter((25011, 25012))
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            fixture = root / "fixture"
            fixture.mkdir()
            with (
                unittest.mock.patch.object(SMOKE, "reserve_port", lambda: next(ports)),
                unittest.mock.patch.object(SMOKE, "update_server_properties", lambda *_: None),
                unittest.mock.patch.object(SMOKE, "wait_for_log", wait_for_log),
                unittest.mock.patch.object(SMOKE.subprocess, "Popen", FailedLoginProcess),
            ):
                with self.assertRaisesRegex(RuntimeError, "baseline preparation Protocol 763 login failed"):
                    SMOKE._start_faulted_server(
                        Path("runtime"), fixture, root, root, root, 30, "player", "region-file"
                    )

    def test_client_attempt_allows_connection_close_before_durability_gate_release(self):
        client_log = "STATUS_OK version=1.20.1 protocol=763\n"
        server_log = successful_fault_log() + (
            "\nRS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=1 "
            "world_change=true action_transaction_committed=true"
        )
        SMOKE.verify_client_action_attempt(client_log, server_log, list(POSITION))

    def test_client_attempt_requires_correlated_server_break(self):
        client_log = "STATUS_OK version=1.20.1 protocol=763\n"
        server_log = successful_fault_log() + (
            "\nRS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=0 "
            "world_change=false action_transaction_committed=false"
        )
        with self.assertRaisesRegex(ValueError, "did not receive and commit"):
            SMOKE.verify_client_action_attempt(client_log, server_log, list(POSITION))

    def test_client_attempt_rejects_a_neighboring_block_action(self):
        client_log = "STATUS_OK version=1.20.1 protocol=763\n"
        server_log = successful_fault_log().replace(
            "x=6, y=76, z=6", "x=6, y=76, z=7"
        ) + (
            "\nRS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=1 "
            "world_change=true action_transaction_committed=true"
        )
        with self.assertRaisesRegex(ValueError, "exact client-sent Glass-to-Air"):
            SMOKE.verify_client_action_attempt(client_log, server_log, list(POSITION))

    def test_empty_client_report_means_observation_is_incomplete(self):
        with tempfile.TemporaryDirectory() as temporary:
            report = Path(temporary) / "client.json"
            report.write_bytes(b"")
            self.assertIsNone(SMOKE._client_saw_air(report, list(POSITION)))

    def test_partial_client_reports_mean_observation_is_incomplete(self):
        with tempfile.TemporaryDirectory() as temporary:
            report = Path(temporary) / "client.json"
            for payload in ("{}", '{"login":{}}', '{"login":{"playerAction":{}}}'):
                report.write_text(payload, encoding="utf-8")
                self.assertIsNone(SMOKE._client_saw_air(report, list(POSITION)))

    def test_client_report_for_a_different_position_is_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            report = Path(temporary) / "client.json"
            report.write_text(
                '{"login":{"playerAction":{"position":[6,76,7],'
                '"postStopBlockUpdates":[]}}}',
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "differs from requested position"):
                SMOKE._client_saw_air(report, list(POSITION))

    def test_completed_client_report_can_prove_air_was_or_was_not_observed(self):
        with tempfile.TemporaryDirectory() as temporary:
            report = Path(temporary) / "client.json"
            report.write_text(
                '{"login":{"playerAction":{"position":[6,76,6],'
                '"postStopBlockUpdates":[]}}}',
                encoding="utf-8",
            )
            self.assertFalse(SMOKE._client_saw_air(report, list(POSITION)))
            report.write_text(
                '{"login":{"playerAction":{"position":[6,76,6],'
                '"postStopBlockUpdates":'
                '[{"position":[6,76,6],"stateId":0}]}}}',
                encoding="utf-8",
            )
            self.assertTrue(SMOKE._client_saw_air(report, list(POSITION)))

    def test_pending_participant_must_match_exact_glass_to_air_receipt(self):
        fields = pending_fields(WORLD_ID)
        digest = fields[-1]
        action = {"position": list(POSITION), "revision": 1, "intentDigest": digest}
        parsed = SMOKE.verify_pending_participant(pending_data("|".join(fields)), WORLD_ID, action)
        self.assertEqual(parsed[15], digest)

    def test_pending_participant_rejects_wrong_action_coordinate(self):
        fields = pending_fields(WORLD_ID)
        digest = fields[-1]
        action = {"position": [7, 76, 6], "revision": 1, "intentDigest": digest}
        with self.assertRaisesRegex(ValueError, "exact first Rust action"):
            SMOKE.verify_pending_participant(pending_data("|".join(fields)), WORLD_ID, action)

    def test_recovery_requires_same_wal_identity_and_durable_promotion(self):
        fields = pending_fields(WORLD_ID)
        digest = fields[-1]
        action = {"position": list(POSITION), "revision": 1, "intentDigest": digest}
        marker = (
            "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED outcome=promoted revision=1 block=minecraft:air "
            "region_file_force=true region_directory_force=true participant_readback=true "
            "participant_file_force=true participant_directory_force=true region_file_absent=false "
            f"digest={digest} world_id={WORLD_ID} sequence={fields[5]} dimension=minecraft:overworld "
            "position=6,76,6 before=minecraft:glass before_state_id=519 after=minecraft:air after_state_id=0"
        )
        self.assertEqual(
            SMOKE.verify_recovery(marker, WORLD_ID, action, fields)["outcome"], "promoted"
        )
        with self.assertRaisesRegex(ValueError, "exact pending region-write WAL"):
            SMOKE.verify_recovery(marker.replace("sequence=7", "sequence=8"), WORLD_ID, action, fields)


if __name__ == "__main__":
    unittest.main()

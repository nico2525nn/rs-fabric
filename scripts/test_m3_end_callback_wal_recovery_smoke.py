import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SMOKE_PATH = ROOT / "scripts" / "m3-end-callback-wal-recovery-smoke.py"
SPEC = importlib.util.spec_from_file_location("m3_end_callback_wal_recovery_smoke", SMOKE_PATH)
SMOKE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SMOKE)
PHASE4_PATH = ROOT / "scripts" / "phase4-smoke.py"
PHASE4_SPEC = importlib.util.spec_from_file_location("m3_phase4_smoke_for_nbt_tests", PHASE4_PATH)
PHASE4 = importlib.util.module_from_spec(PHASE4_SPEC)
PHASE4_SPEC.loader.exec_module(PHASE4)


WORLD_ID = "1c842385-d803-4fde-bc78-bfe34501d504"
DIGEST = hashlib.sha256(b"first end receipt").hexdigest()
POSITION_TEXT = "100,200,0"
RECEIPT_FIELDS = [
    "RSFCP",
    "1",
    WORLD_ID,
    "45db2966-b46a-4e9a-8f52-bf92f57f3649",
    "604c4a77-0c2f-4c1d-9a45-0d49e61516d2",
    "309",
    "1",
    "minecraft:the_end",
    "100",
    "200",
    "0",
    "minecraft:glass",
    "519",
    "minecraft:gold_block",
    "2091",
]
RECEIPT = "|".join([*RECEIPT_FIELDS, hashlib.sha256("|".join(RECEIPT_FIELDS).encode("ascii")).hexdigest()])
TARGET = {
    "world_id": WORLD_ID,
    "sequence": "309",
    "revision": "1",
    "dimension": "minecraft:the_end",
    "position": POSITION_TEXT,
    "before": "minecraft:glass",
    "after": "minecraft:gold_block",
    "digest": hashlib.sha256("|".join(RECEIPT_FIELDS).encode("ascii")).hexdigest(),
}
BASELINES = {
    SMOKE.DIMENSIONS[0]: {"block": "minecraft:air", "stateId": 0},
    SMOKE.DIMENSIONS[1]: {"block": "minecraft:air", "stateId": 0},
}


def participant_data(
    *, committed="", pending=RECEIPT, rollback=RECEIPT, checkpoint="",
    committed_owner="unknown", pending_owner="rust",
):
    return {
        "schema": 6,
        "committed_receipt": committed,
        "pending_receipt": pending,
        "rollback_receipt": rollback,
        "world_authority_checkpoint": checkpoint,
        "committed_authority_owner": committed_owner,
        "pending_authority_owner": pending_owner,
    }


def write_participant(path, root, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    PHASE4.write_m3_participant_fixture(
        path,
        {"data": data, "DataVersion": 3465},
        root,
    )


def recovery_log(*, checkpoint_cells=1, digest=None, nether_block="minecraft:air", nether_state="0"):
    receipt_digest = TARGET["digest"] if digest is None else digest
    lines = [
        f"{SMOKE.RECOVERY_MARKER}outcome=promoted revision=1 block=minecraft:gold_block "
        "region_file_force=true region_directory_force=true participant_readback=true "
        "participant_file_force=true participant_directory_force=true region_file_absent=false "
        f"digest={receipt_digest} world_id={WORLD_ID} sequence=309 dimension=minecraft:the_end "
        "position=100,200,0 before=minecraft:glass before_state_id=519 "
        "after=minecraft:gold_block after_state_id=2091",
        f"{SMOKE.CHECKPOINT_MARKER}revision=1 cells={checkpoint_cells} bytes=171 complete=true",
        f"{SMOKE.RECOVERED_MARKER}dimension=minecraft:overworld position={POSITION_TEXT} "
        "block=minecraft:air state_id=0 unchanged=true cell_setter_called=false",
        f"{SMOKE.RECOVERED_MARKER}dimension=minecraft:the_nether position={POSITION_TEXT} "
        f"block={nether_block} state_id={nether_state} unchanged=true cell_setter_called=false",
        f"{SMOKE.BASELINE_RESTORED_MARKER}world_id={WORLD_ID} sequence=309 revision=1 "
        "dimension=minecraft:the_end position=100,200,0 after=minecraft:gold_block "
        f"after_state_id=2091 checkpoint_present=true digest={receipt_digest}",
    ]
    return "\n".join(lines)


class M3EndCallbackWalRecoverySmokeTests(unittest.TestCase):
    def make_evidence_directory(self, root, run_id="a" * 32):
        evidence_root = root / "evidence"
        evidence_directory = evidence_root / run_id
        evidence_directory.mkdir(parents=True)
        return evidence_directory, evidence_root

    def test_baseline_reader_requires_exact_order_and_shared_position(self):
        log = "\n".join(
            f"{SMOKE.BASELINE_MARKER}dimension={dimension} position={POSITION_TEXT} "
            "block=minecraft:air state_id=0 cell_setter_called=false"
            for dimension in SMOKE.DIMENSIONS
        )
        self.assertEqual(SMOKE.dimension_baselines(log), BASELINES)
        self.assertEqual(
            SMOKE.encode_expectations(BASELINES),
            "minecraft:overworld=minecraft:air|0,minecraft:the_nether=minecraft:air|0",
        )

        reordered = "\n".join(reversed(log.splitlines()))
        with self.assertRaisesRegex(ValueError, "invalid pre-action baseline"):
            SMOKE.dimension_baselines(reordered)
        drifted = log.replace("position=100,200,0", "position=101,200,0", 1)
        with self.assertRaisesRegex(ValueError, "invalid pre-action baseline"):
            SMOKE.dimension_baselines(drifted)

    def test_pending_first_receipt_is_read_from_the_persisted_participant(self):
        with tempfile.TemporaryDirectory(prefix="m3-wal-") as temporary:
            root = Path(temporary)
            fixture = root / "fixtures" / "fixture-1"
            fixture.mkdir(parents=True)
            (fixture / "server.properties").write_text("level-name=world\n", encoding="ascii")
            world = fixture / "world"
            world.mkdir()
            (world / ".rs-fabric-world-identity.json").write_text(
                json.dumps({"world_id": WORLD_ID}), encoding="utf-8"
            )
            participant = world / SMOKE.PARTICIPANT_RELATIVE_PATH
            write_participant(participant, root, participant_data())
            evidence_directory, evidence_root = self.make_evidence_directory(root)

            pending = SMOKE.capture_pending_first_receipt(
                PHASE4, fixture, TARGET, evidence_directory, evidence_root
            )
            self.assertEqual(pending["worldId"], WORLD_ID)
            self.assertEqual(pending["position"], [100, 200, 0])
            self.assertTrue(pending["priorAuthorityCheckpointAbsent"])
            self.assertEqual(pending["participantSha256"], hashlib.sha256(participant.read_bytes()).hexdigest())
            snapshot = Path(pending["participantSnapshot"]["path"])
            self.assertEqual(snapshot.name, "participant-before-restart.dat")
            self.assertEqual(snapshot.read_bytes(), participant.read_bytes())
            self.assertEqual(pending["participantSnapshot"]["sha256"], hashlib.sha256(snapshot.read_bytes()).hexdigest())

            with self.assertRaisesRegex(ValueError, "first End receipt"):
                write_participant(participant, root, participant_data(checkpoint="old-checkpoint"))
                SMOKE.capture_pending_first_receipt(
                    PHASE4, fixture, TARGET, evidence_directory, evidence_root
                )

    def test_recovery_requires_exact_wal_checkpoint_and_unchanged_other_cells(self):
        result = SMOKE.verify_recovery_log(recovery_log(), TARGET, {
            "worldId": WORLD_ID,
            "sequence": 309,
            "revision": 1,
            "dimension": "minecraft:the_end",
            "position": [100, 200, 0],
            "digest": TARGET["digest"],
        }, BASELINES)
        self.assertTrue(result["participantWalPromotedAndForced"])
        self.assertEqual(result["completeCheckpoint"], {"revision": 1, "cells": 1})

        for bad_log in (
            recovery_log(checkpoint_cells=2),
            recovery_log(digest="0" * 64),
            recovery_log(nether_block="minecraft:stone", nether_state="1"),
        ):
            with self.subTest(log=bad_log):
                with self.assertRaises(ValueError):
                    SMOKE.verify_recovery_log(bad_log, TARGET, {
                        "worldId": WORLD_ID,
                        "sequence": 309,
                        "revision": 1,
                        "dimension": "minecraft:the_end",
                        "position": [100, 200, 0],
                        "digest": TARGET["digest"],
                    }, BASELINES)

    def test_final_participant_has_exact_commit_and_cleared_wal(self):
        with tempfile.TemporaryDirectory(prefix="m3-wal-final-") as temporary:
            root = Path(temporary)
            participant = root / "world" / "data" / "rsfabric_m3_world_commit.dat"
            write_participant(
                participant,
                root,
                participant_data(
                    committed=RECEIPT,
                    pending="",
                    rollback="",
                    checkpoint="bounded-checkpoint",
                    committed_owner="rust",
                    pending_owner="unknown",
                ),
            )
            pending = {"participantPath": participant, "receiptFields": PHASE4.m3_persisted_receipt_fields(RECEIPT)}
            evidence_directory, evidence_root = self.make_evidence_directory(root)
            committed = SMOKE.verify_committed_participant(
                PHASE4, pending, evidence_directory, evidence_root
            )
            self.assertEqual(committed["sha256"], hashlib.sha256(participant.read_bytes()).hexdigest())
            snapshot = Path(committed["snapshot"]["path"])
            self.assertEqual(snapshot.name, "participant-after-restart.dat")
            self.assertEqual(snapshot.read_bytes(), participant.read_bytes())

            write_participant(
                participant,
                root,
                participant_data(
                    committed=RECEIPT,
                    pending=RECEIPT,
                    rollback="",
                    checkpoint="bounded-checkpoint",
                    committed_owner="rust",
                    pending_owner="unknown",
                ),
            )
            with self.assertRaisesRegex(ValueError, "clear its pending"):
                SMOKE.verify_committed_participant(
                    PHASE4, pending, evidence_directory, evidence_root
                )

    def test_participant_snapshot_refuses_unsafe_or_existing_destinations(self):
        with tempfile.TemporaryDirectory(prefix="m3-wal-snapshot-") as temporary:
            root = Path(temporary)
            participant = root / "world" / "data" / "rsfabric_m3_world_commit.dat"
            write_participant(participant, root, participant_data())
            evidence_directory, evidence_root = self.make_evidence_directory(root)

            with self.assertRaisesRegex(ValueError, "allowlisted"):
                SMOKE.snapshot_participant(
                    PHASE4,
                    participant,
                    evidence_directory,
                    evidence_root,
                    "../../outside.dat",
                )

            snapshot = SMOKE.snapshot_participant(
                PHASE4,
                participant,
                evidence_directory,
                evidence_root,
                "participant-before-restart.dat",
            )
            self.assertEqual(snapshot["bytes"], participant.stat().st_size)
            self.assertEqual(snapshot["sha256"], hashlib.sha256(participant.read_bytes()).hexdigest())
            with self.assertRaisesRegex(ValueError, "already exists"):
                SMOKE.snapshot_participant(
                    PHASE4,
                    participant,
                    evidence_directory,
                    evidence_root,
                    "participant-before-restart.dat",
                )

    def test_partial_fixture_copy_is_removed_when_copy_fails(self):
        with tempfile.TemporaryDirectory(prefix="m3-wal-fixture-copy-") as temporary:
            root = Path(temporary)
            fixtures_root = root / "fixtures"
            fixtures_root.mkdir()
            destination = fixtures_root / ("b" * 32)
            state = {"fixture": None, "fixtureOwned": False, "evidenceDirectory": None}

            def partial_copy(_source, target, *_args):
                Path(target).mkdir()
                (Path(target) / "partial.bin").write_bytes(b"partial")
                raise OSError("injected copy failure")

            with self.assertRaisesRegex(OSError, "injected copy failure"):
                SMOKE.tracked_copy_fixture(
                    partial_copy,
                    root,
                    destination,
                    root / "frontend.jar",
                    25565,
                    destination.name,
                    fixtures_root,
                    state,
                    ".fixture-marker",
                    "fixture marker\n",
                )
            self.assertFalse(destination.exists())
            self.assertIsNone(state["fixture"])
            self.assertFalse(state["fixtureOwned"])
            self.assertIsNone(state["evidenceDirectory"])

    def test_fixture_cleanup_refuses_unowned_unmarked_directory(self):
        with tempfile.TemporaryDirectory(prefix="m3-wal-fixture-refusal-") as temporary:
            root = Path(temporary)
            fixtures_root = root / "fixtures"
            fixtures_root.mkdir()
            fixture = fixtures_root / ("c" * 32)
            fixture.mkdir()
            (fixture / "user-data").write_text("preserve", encoding="ascii")
            with self.assertRaisesRegex(ValueError, "not created by this runner"):
                SMOKE.cleanup_task_fixture(
                    fixture,
                    fixtures_root,
                    task_owned=False,
                    marker_name=".fixture-marker",
                    marker_text="fixture marker\n",
                )
            self.assertEqual((fixture / "user-data").read_text(encoding="ascii"), "preserve")


if __name__ == "__main__":
    unittest.main()

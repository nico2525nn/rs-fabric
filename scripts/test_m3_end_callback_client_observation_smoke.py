import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("m3-end-callback-client-observation-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_end_callback_client_observation_smoke", SCRIPT)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError(f"cannot load {SCRIPT}")
SMOKE = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = SMOKE
SPEC.loader.exec_module(SMOKE)


WORLD_ID = "406647e8-427d-4971-83b9-ce00ee06f58e"
EPOCH = "752216d9-2d72-405c-ba64-54efb689b533"
PLAYER_UUID = "f9695741-3d8d-38a9-8d5f-9e706436b83e"
ACTION_KEY = "84a118bf-90a0-4c16-a2ab-fd1a07bf1cee"
TICK_KEY = "ef8a2122-5fb8-4d7f-a54b-f2fd6e9590d8"
RECEIPT = f"v1:1:{ACTION_KEY}:2:3:minecraft:glass:519:minecraft:gold_block"
POSITION = [100, 200, 0]


def marker(marker_text, **fields):
    values = " ".join(f"{key}={value}" for key, value in fields.items())
    return marker_text + values


def valid_server_log():
    return "\n".join([
        marker(SMOKE.TRAVEL_COMPLETE,
               dimensions="minecraft:overworld,minecraft:the_nether,minecraft:the_end",
               transitions=2, same_player_object="true", same_network_handler="true",
               same_rust_generation="true", generation=7, player_uuid=PLAYER_UUID,
               exact_server_player="true"),
        SMOKE.CALLBACK_AUTHORIZED
        + f"sequence=239 world_id={WORLD_ID} epoch={EPOCH} dimension=minecraft:the_end "
        + "position=100,200,0 callback=rsfabric:player-block-break-after "
        + "before=minecraft:air state_id=0 after=minecraft:gold_block state_id=2091 one_shot=true",
        marker(SMOKE.FABRIC_MUTATION,
               event="PlayerBlockBreakEvents.AFTER", generation=7, uuid=PLAYER_UUID,
               dimension="minecraft:the_end", position="class_2338{x=100, y=200, z=0}",
               **{"from": "minecraft:glass", "from_state_id": 519,
                  "to": "minecraft:gold_block", "to_state_id": 2091,
                  "exact_player": "true", "exact_world": "true",
                  "server_thread": "true"}),
        marker(SMOKE.ACTION_COMMITTED,
               world_id=WORLD_ID, epoch=EPOCH, operation_sequence=1,
               idempotency_key=ACTION_KEY, generation=7, uuid=PLAYER_UUID,
               dimension="minecraft:the_end", position="class_2338{x=100, y=200, z=0}",
               expected="minecraft:glass", result="minecraft:gold_block", state_id=2091,
               server_thread="true"),
        marker(SMOKE.WORLD_SNAPSHOT,
               world_id=WORLD_ID, epoch=EPOCH, idempotency_key=TICK_KEY, sequence=239,
               generation=7, player_uuid=PLAYER_UUID, dimension="minecraft:the_end",
               position="100,200,0", block="minecraft:gold_block", state_id=2091,
               action_receipt=RECEIPT, inventory_callback_receipt="none"),
        marker(SMOKE.RUST_SNAPSHOT_ACCEPTED,
               world_id=WORLD_ID, epoch=EPOCH, idempotency_key=TICK_KEY, sequence=239,
               generation=7, player_uuid=PLAYER_UUID, dimension="minecraft:the_end",
               position="100,200,0", block="minecraft:gold_block", state_id=2091,
               action_receipt=RECEIPT, inventory_callback_receipt="none"),
        marker(SMOKE.DURABLE_RECEIPT_ACCEPTED,
               generation=7, operation_sequence=1, idempotency_key=ACTION_KEY,
               world_sequence=239, durable_revision=1, durable_receipt="true",
               packet_gate_released="true"),
    ])


def valid_client_report():
    return {
        "login": {
            "respawnDimensions": ["minecraft:the_nether", "minecraft:the_end"],
            "playerAction": {
                "position": POSITION,
                "initialBlockId": "minecraft:glass",
                "expectedInitialStateId": 519,
                "expectedFinalStateId": 2091,
                "finalStateId": 2091,
                "postStopBlockUpdates": [{"position": POSITION, "stateId": 2091}],
            },
        },
    }


CLIENT_LOG = (
    "STATUS_OK version=1.20.1 protocol=763\n"
    "M3_PLAYER_BLOCK_BREAK_OK position=(100, 200, 0) glass_update=true "
    "initial_state_id=519 final_state_id=2091 packets=120\n"
)


class EndCallbackClientObservationSmokeTests(unittest.TestCase):
    def test_client_timeout_stays_within_the_phase1_probe_limit(self):
        self.assertEqual(120, SMOKE._client_timeout(180))
        self.assertEqual(60, SMOKE._client_timeout(60))

    def test_fixture_copy_failures_at_each_creation_stage_are_cleaned(self):
        stages = ("empty-directory", "partial-marker", "invalid-marker", "partial-copy")
        for stage in stages:
            with self.subTest(stage=stage):
                with tempfile.TemporaryDirectory(
                    prefix="m3-fixture-copy-failure-",
                    dir=Path(__file__).resolve().parent,
                ) as temporary:
                    fixture = Path(temporary) / "partial-fixture"

                    def fail_during_copy(source, destination, frontend_jar, java_port, run_id):
                        destination.mkdir()
                        marker = destination / SMOKE.TRAVEL.FIXTURE_MARKER
                        if stage == "partial-marker":
                            marker.write_text("partial marker", encoding="ascii")
                        elif stage == "invalid-marker":
                            marker.write_bytes(b"\xff")
                        elif stage == "partial-copy":
                            marker.write_text(SMOKE.TRAVEL.FIXTURE_MARKER_TEXT, encoding="ascii")
                            (destination / "partial-copy.bin").write_bytes(b"partial fixture")
                        raise OSError("simulated fixture copy failure")

                    with patch.object(SMOKE.TRAVEL, "copy_fixture", side_effect=fail_during_copy):
                        with self.assertRaisesRegex(OSError, "simulated fixture copy failure"):
                            SMOKE._copy_fixture_with_cleanup(None, fixture, None, 0, "run-id")

                    self.assertFalse(fixture.exists())

    def test_existing_fixture_path_is_preserved(self):
        with tempfile.TemporaryDirectory(
            prefix="m3-fixture-copy-existing-",
            dir=Path(__file__).resolve().parent,
        ) as temporary:
            fixture = Path(temporary) / "fixture"
            fixture.mkdir()
            owned_content = fixture / "user-data"
            owned_content.write_text("preserve", encoding="utf-8")

            with patch.object(SMOKE.TRAVEL, "copy_fixture") as copy_fixture:
                with self.assertRaisesRegex(FileExistsError, "refusing to overwrite"):
                    SMOKE._copy_fixture_with_cleanup(None, fixture, None, 0, "run-id")

            copy_fixture.assert_not_called()
            self.assertEqual("preserve", owned_content.read_text(encoding="utf-8"))

    def test_accepts_matching_fabric_callback_rust_receipt_and_client_update(self):
        result = SMOKE.validate_success_run(valid_server_log(), CLIENT_LOG, valid_client_report())
        self.assertEqual(WORLD_ID, result["worldId"])
        self.assertEqual(239, result["sequence"])
        self.assertEqual(POSITION, result["position"])
        self.assertEqual(2091, result["stateId"])
        self.assertTrue(result["rustSnapshotAccepted"])
        self.assertTrue(result["durableReceiptAccepted"])
        self.assertTrue(result["protocol763ClientObservedBlockUpdate"])

    def test_rejects_rust_snapshot_for_a_different_block(self):
        log = valid_server_log().replace(
            "RS_FABRIC_M3_RUST_WORLD_SNAPSHOT_ACCEPTED world_id=" + WORLD_ID
            + " epoch=" + EPOCH + " idempotency_key=" + TICK_KEY
            + " sequence=239 generation=7 player_uuid=" + PLAYER_UUID
            + " dimension=minecraft:the_end position=100,200,0 block=minecraft:gold_block state_id=2091",
            "RS_FABRIC_M3_RUST_WORLD_SNAPSHOT_ACCEPTED world_id=" + WORLD_ID
            + " epoch=" + EPOCH + " idempotency_key=" + TICK_KEY
            + " sequence=239 generation=7 player_uuid=" + PLAYER_UUID
            + " dimension=minecraft:the_end position=100,200,0 block=minecraft:air state_id=0",
        )
        with self.assertRaisesRegex(ValueError, "snapshot/receipt"):
            SMOKE.validate_success_run(log, CLIENT_LOG, valid_client_report())

    def test_rejects_client_that_did_not_receive_end_gold_update(self):
        report = valid_client_report()
        report["login"]["playerAction"]["postStopBlockUpdates"] = []
        with self.assertRaisesRegex(ValueError, "snapshot/receipt"):
            SMOKE.validate_success_run(valid_server_log(), CLIENT_LOG, report)

    def test_rejects_receipt_that_does_not_match_the_committed_action(self):
        log = valid_server_log().replace(
            "idempotency_key=" + ACTION_KEY + " world_sequence=239 durable_revision=1",
            "idempotency_key=00000000-0000-0000-0000-000000000000 "
            "world_sequence=239 durable_revision=1",
        )
        with self.assertRaisesRegex(ValueError, "snapshot/receipt"):
            SMOKE.validate_success_run(log, CLIENT_LOG, valid_client_report())

    def test_rejects_out_of_order_client_and_server_state_markers(self):
        rows = valid_server_log().splitlines()
        rows[2], rows[3] = rows[3], rows[2]
        with self.assertRaisesRegex(ValueError, "out of order"):
            SMOKE.validate_success_run("\n".join(rows), CLIENT_LOG, valid_client_report())


if __name__ == "__main__":
    unittest.main()

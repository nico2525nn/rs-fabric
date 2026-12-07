import importlib.util
from pathlib import Path
import tempfile
import unittest

import rs_events


SCRIPT = Path(__file__).with_name("m3-persistent-rust-player-action-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_persistent_rust_player_action_smoke", SCRIPT)
smoke = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(smoke)

TIME_TEST = Path(__file__).with_name("test_m3_persistent_rust_time_smoke.py")
TIME_SPEC = importlib.util.spec_from_file_location("m3_persistent_rust_time_test", TIME_TEST)
time_test = importlib.util.module_from_spec(TIME_SPEC)
TIME_SPEC.loader.exec_module(time_test)

WORLD_ID = "f59eb009-77d6-44d0-9cc2-9914409b64f4"
EPOCH = "83c5f42f-2cf9-42f0-9581-c8479ce82a2a"
PLAYER = "482c0b54-e5d2-4d0b-b132-a04797cb6fbf"
IDEMPOTENCY = "b91e01f9-4d37-4ddc-9e83-3d7a65d39e0f"
POSITION = [1, 64, 2]


def accepted_action_log():
    return time_test.accepted_run().console + "\n" + "\n".join(
        (
            "RS_FABRIC_M3_HYBRID_AUTH_PROFILE mode=offline-loopback-test bind=127.0.0.1:40000",
            "RS_FABRIC_M3_HYBRID_PLAYER_ACTION_PROFILE mode=glass-break-once auth=offline-loopback-test",
            f"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id={WORLD_ID} epoch={EPOCH} operation_sequence=7 idempotency_key={IDEMPOTENCY} generation=3 uuid={PLAYER} phase=start position=1,64,2 packet_sequence=10",
            f"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id={WORLD_ID} epoch={EPOCH} operation_sequence=7 idempotency_key={IDEMPOTENCY} generation=3 uuid={PLAYER} phase=stop position=1,64,2 packet_sequence=11",
            f"RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id={WORLD_ID} epoch={EPOCH} operation_sequence=7 idempotency_key={IDEMPOTENCY} generation=3 uuid={PLAYER} dimension=minecraft:overworld position=BlockPos{{x=1, y=64, z=2}} expected=minecraft:glass result=minecraft:air state_id=0 vanilla_handler=true server_thread=true durable=false",
            f"RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=3 operation_sequence=7 idempotency_key={IDEMPOTENCY} dimension=minecraft:overworld position=BlockPos{{x=1, y=64, z=2}} phase=vanilla_break before=minecraft:glass before_state_id={smoke.GLASS_JAVA_STATE_ID} after=minecraft:air after_state_id=0 single_use=true physical_writer=vanilla-server-world wal_forced_before_write=true",
            f"RS_FABRIC_M3_PLAYER_ACTION_LIVE_WORLD_RECEIPT_ACCEPTED generation=3 operation_sequence=7 idempotency_key={IDEMPOTENCY} world_sequence=8 durable_receipt=false packet_gate_released=false",
            f"RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED generation=3 operation_sequence=7 idempotency_key={IDEMPOTENCY} world_sequence=8 durable_revision=1 durable_receipt=true packet_gate_released=true",
            "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count=1 required=1",
        )
    )


def action_run(console: str) -> rs_events.Run:
    return rs_events.Run(console, time_test.accepted_run().events)


def accepted_client():
    return {
        "playerAction": {
            "position": POSITION,
            "expectedInitialStateId": 535,
            "finalStateId": 0,
            "postStopBlockUpdates": [{"position": POSITION, "stateId": 0}],
        }
    }


class PersistentRustPlayerActionSmokeTests(unittest.TestCase):
    def test_client_timeout_respects_the_protocol_smoke_limit(self):
        self.assertEqual(120, smoke._client_timeout(180))
        self.assertEqual(90, smoke._client_timeout(90))
        self.assertEqual(519, smoke.GLASS_JAVA_STATE_ID)

    def test_task_cleanup_removes_read_only_snapshot_without_following_symlinks(self):
        with tempfile.TemporaryDirectory() as temporary:
            run_directory = Path(temporary) / "run"
            run_directory.mkdir(mode=0o700)
            cache = run_directory / "xdg-cache-1"
            readonly_snapshot = cache / "rs-fabric-launch-snapshots" / "snapshot"
            readonly_snapshot.mkdir(parents=True)
            (readonly_snapshot / "artifact").write_text("owned", encoding="utf-8")
            outside = Path(temporary) / "outside"
            outside.write_text("preserve", encoding="utf-8")
            (readonly_snapshot / "outside-link").symlink_to(outside)
            (readonly_snapshot / "artifact").chmod(0o400)
            readonly_snapshot.chmod(0o500)
            cache.chmod(0o500)

            smoke._remove_task_cache(run_directory, cache)

            self.assertFalse(cache.exists())
            self.assertEqual("preserve", outside.read_text(encoding="utf-8"))

    def test_execution_report_distinguishes_game_action_from_hosted_actions(self):
        fields = smoke._execution_environment_fields()
        self.assertFalse(fields["githubActionsDispatched"])
        self.assertFalse(fields["desktopInputUsed"])
        self.assertFalse(fields["prismLaunched"])
        self.assertNotIn("actionsUsed", fields)

    def test_both_runs_use_loopback_auth_but_only_first_authorizes_action(self):
        action_command = smoke._server_command(Path("runtime"), Path("world"), action_once=True)
        restart_command = smoke._server_command(Path("runtime"), Path("world"), action_once=False)
        self.assertIn("--offline-loopback", action_command)
        self.assertIn("--offline-loopback", restart_command)
        self.assertIn("--rust-player-action-once", action_command)
        self.assertNotIn("--rust-player-action-once", restart_command)

    def test_accepts_one_correlated_rust_glass_break_and_durable_vanilla_write(self):
        report = smoke.validate_action_run(action_run(accepted_action_log()), accepted_client(), WORLD_ID)
        self.assertEqual(report["worldId"], WORLD_ID)
        self.assertEqual(report["epoch"], EPOCH)
        self.assertEqual(report["position"], POSITION)
        self.assertEqual(report["rustGrants"], report["javaAcks"])

    def test_rejects_a_durable_receipt_for_a_different_action(self):
        log = accepted_action_log().replace(
            f"DURABLE_WORLD_RECEIPT_ACCEPTED generation=3 operation_sequence=7 idempotency_key={IDEMPOTENCY}",
            "DURABLE_WORLD_RECEIPT_ACCEPTED generation=3 operation_sequence=7 idempotency_key=00000000-0000-0000-0000-000000000000",
        )
        with self.assertRaisesRegex(ValueError, "did not match the committed action"):
            smoke.validate_action_run(action_run(log), accepted_client(), WORLD_ID)

    def test_rejects_missing_client_air_update(self):
        client = accepted_client()
        client["playerAction"]["postStopBlockUpdates"] = []
        with self.assertRaisesRegex(ValueError, "immediate Air Block Update"):
            smoke.validate_action_run(action_run(accepted_action_log()), client, WORLD_ID)


if __name__ == "__main__":
    unittest.main()

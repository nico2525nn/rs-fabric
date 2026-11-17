import importlib.util
from pathlib import Path
import tempfile
import uuid
import unittest


SCRIPT = Path(__file__).with_name("m3-terminal-stop-drain-live-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_terminal_stop_drain_live_smoke", SCRIPT)
smoke = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(smoke)


def accepted_log():
    return "\n".join(
        (
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=7 java_opened=true",
            "RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id=00000000-0000-0000-0000-000000000101 epoch=00000000-0000-0000-0000-000000000102 operation_sequence=1 idempotency_key=00000000-0000-0000-0000-000000000104 generation=7 uuid=00000000-0000-0000-0000-000000000103 phase=start position=1,70,2",
            "RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id=00000000-0000-0000-0000-000000000101 epoch=00000000-0000-0000-0000-000000000102 operation_sequence=1 idempotency_key=00000000-0000-0000-0000-000000000104 generation=7 uuid=00000000-0000-0000-0000-000000000103 phase=stop position=1,70,2",
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED tick_sequence=24 operation_sequence=1 generation=7 position=1,70,2",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=participant boundary=file",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILED artifact=participant boundary=file error=java.io.IOException",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED revision=1 tick_fence_held=true receipt_retry_blocked=true restart_reconciliation_required=true",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED revision=1 error=java.lang.IllegalStateException message=force-failed durable_receipt=false restart_reconciliation_required=true",
            "[04:00:00] [Server thread/INFO]: [STDOUT]: RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=7 players=0 reason=Minecraft_server_stopped",
            "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=true server_thread=true rust_dispatcher=false java_materializer=false",
            "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE",
            "RS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED generation=7 world_snapshot_sequence=24 accepted_action_receipts=1 rust_grants=60 java_acks=60 durable_receipt=false packet_gate_released=false",
            "RS_FABRIC_M3_RUST_TRANSPORT_STOP_CLIENT_DISCONNECTED generation=7 java_opened=true",
            "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=7 players=0 reason=Rust_transport_closed",
            "RS_FABRIC_M3_WORLD_ACTION_GATE_PRESERVED generation=7 world_id=00000000-0000-0000-0000-000000000101 epoch=00000000-0000-0000-0000-000000000102 world_sequence=24 operation_sequence=1 idempotency_key=00000000-0000-0000-0000-000000000104 receipt_pending=true packet_gate_released=false restart_reconciliation_required=true",
            "RS_FABRIC_M3_RUST_TRANSPORT_STOP_SESSION_RETIRED generation=7 java_opened=true rust_disconnect=true java_close=true",
            "RS_FABRIC_M3_RUST_TRANSPORT_STOP_DRAIN_COMPLETE retired_sessions=1 completed_sessions=1",
        )
    )


class TerminalStopDrainLiveSmokeTests(unittest.TestCase):
    def test_client_is_headless_loopback_only_and_uses_a_release_barrier(self):
        command = smoke.build_client_command(
            25565,
            "M3Stop1234567",
            90,
            Path("/evidence/ready"),
            Path("/evidence/release"),
            Path("/evidence/client.json"),
        )
        self.assertIn("127.0.0.1", command)
        self.assertIn("--m3-break-ready-file", command)
        self.assertIn("--m3-break-release-file", command)
        self.assertNotIn("flatpak", command)
        self.assertNotIn("Prism", " ".join(command))
        long_timeout_command = smoke.build_client_command(
            25565,
            "M3Stop1234567",
            600,
            Path("/evidence/ready"),
            Path("/evidence/release"),
            Path("/evidence/client.json"),
        )
        self.assertEqual("120.0", long_timeout_command[long_timeout_command.index("--timeout") + 1])

    def test_private_launch_cache_cleanup_handles_immutable_snapshot_directories(self):
        cache_home = Path.home() / ".cache" / f"rs-fabric-m3-terminal-stop-drain-{uuid.uuid4().hex}"
        snapshot = cache_home / "xdg-cache" / "rs-fabric-launch-snapshots" / "snapshot"
        snapshot.mkdir(parents=True, mode=0o700)
        (snapshot / "artifact.jar").write_bytes(b"evidence")
        snapshot.chmod(0o500)
        cache_home.chmod(0o500)
        smoke.cleanup_launch_cache(cache_home)
        self.assertFalse(cache_home.exists())

    def test_fixture_uses_online_mode_required_by_the_loopback_runtime_profile(self):
        with tempfile.TemporaryDirectory(dir=Path.home() / ".cache") as temporary:
            fixture = Path(temporary)
            properties = fixture / "server.properties"
            properties.write_text("online-mode=false\nserver-port=25565\n", encoding="ascii")
            smoke.configure_online_mode(fixture)
            self.assertEqual("online-mode=true\nserver-port=25565\n", properties.read_text(encoding="ascii"))

            properties.write_text("online-mode=false\nonline-mode=false\n", encoding="ascii")
            with self.assertRaisesRegex(ValueError, "exactly one online-mode"):
                smoke.configure_online_mode(fixture)

    def test_accepts_unresolved_receipt_then_real_stop_drain(self):
        result = smoke.validate_stop_drain(accepted_log(), 0)
        self.assertTrue(result["fabricServerStoppedReferencesReleased"])
        self.assertTrue(result["rustStopDrainCompleted"])
        self.assertFalse(result["durableReceiptAccepted"])
        self.assertFalse(result["packetGateReleased"])
        self.assertEqual(7, result["playerGeneration"])

    def test_rejects_unclean_runtime_exit_after_expected_failure(self):
        with self.assertRaisesRegex(ValueError, "did not complete.*cleanly"):
            smoke.validate_stop_drain(accepted_log(), 1)

    def test_rejects_missing_fabric_stop_event_completion(self):
        log = accepted_log().replace("RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED ", "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED_MISSING ")
        with self.assertRaisesRegex(ValueError, "Fabric stop callback completion"):
            smoke.validate_stop_drain(log, 0)

    def test_rejects_generation_mismatch_in_rust_stop_drain(self):
        log = accepted_log().replace(
            "RS_FABRIC_M3_RUST_TRANSPORT_STOP_SESSION_RETIRED generation=7",
            "RS_FABRIC_M3_RUST_TRANSPORT_STOP_SESSION_RETIRED generation=8",
        )
        with self.assertRaisesRegex(ValueError, "did not consume the Java-closed live session"):
            smoke.validate_stop_drain(log, 0)

    def test_rejects_stop_intent_with_a_different_action_identity(self):
        start = "RS_FABRIC_M3_PLAYER_ACTION_INTENT "
        fields = {
            "world_id": "00000000-0000-0000-0000-000000000201",
            "epoch": "00000000-0000-0000-0000-000000000202",
            "operation_sequence": "2",
            "idempotency_key": "00000000-0000-0000-0000-000000000204",
            "generation": "8",
            "uuid": "00000000-0000-0000-0000-000000000203",
            "position": "9,70,2",
        }
        lines = accepted_log().splitlines()
        stop_index = next(
            index for index, line in enumerate(lines)
            if line.startswith(start) and " phase=stop " in line
        )
        original_stop = lines[stop_index]
        for name, replacement in fields.items():
            with self.subTest(field=name):
                mutated = lines.copy()
                marker = f"{name}="
                start_value = original_stop.split(marker, 1)[1].split(" ", 1)[0]
                mutated[stop_index] = original_stop.replace(
                    f"{marker}{start_value}", f"{marker}{replacement}", 1
                )
                with self.assertRaisesRegex(ValueError, "START and STOP action intents changed identity"):
                    smoke.validate_stop_drain("\n".join(mutated), 0)

    def test_rejects_any_receipt_acceptance_or_gate_release(self):
        for marker in (
            "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED revision=1",
            "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT revision=1",
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED generation=7",
            "RS_FABRIC_M3_WORLD_ACTION_GATE_RELEASED generation=7",
        ):
            with self.subTest(marker=marker):
                with self.assertRaisesRegex(ValueError, "received a durable receipt"):
                    smoke.validate_stop_drain(accepted_log() + "\n" + marker, 0)

    def test_rejects_out_of_order_stop_callbacks(self):
        terminal_close = "[04:00:00] [Server thread/INFO]: [STDOUT]: RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=7 players=0 reason=Minecraft_server_stopped"
        log = accepted_log().replace(
            terminal_close + "\n",
            "",
        ).replace(
            "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=true server_thread=true rust_dispatcher=false java_materializer=false",
            "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=true server_thread=true rust_dispatcher=false java_materializer=false\n"
            + terminal_close,
        )
        with self.assertRaisesRegex(ValueError, "markers were reordered"):
            smoke.validate_stop_drain(log, 0)


if __name__ == "__main__":
    unittest.main()

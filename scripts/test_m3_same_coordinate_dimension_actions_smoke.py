import importlib.util
import hashlib
import json
from pathlib import Path
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("m3-same-coordinate-dimension-actions-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_same_coordinate_dimension_actions_smoke", SCRIPT)
SMOKE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SMOKE)

WORLD_ID = "406647e8-427d-4971-83b9-ce00ee06f58e"
PLAYER_ID = "39cb45fa-4e1c-3a4a-af8b-f1ae57570e91"


def action_log():
    rows = [
        f"{SMOKE.WORLD_READY}world_id={WORLD_ID} level=m3-fixture",
        f"{SMOKE.TRAVEL_COMPLETE}dimensions=minecraft:overworld,minecraft:the_nether,minecraft:the_end "
        f"transitions=2 same_player_object=true same_network_handler=true same_rust_generation=true "
        f"generation=1 player_uuid={PLAYER_ID} exact_server_player=true",
        f"{SMOKE.ACTIONS_COMPLETE}dimensions=minecraft:the_nether,minecraft:the_end "
        "position=100,100,0 receipts=2 revisions=1,2 same_world=true same_player_object=true "
        "same_network_handler=true same_rust_generation=true",
    ]
    for index, dimension in enumerate(SMOKE.DIMENSIONS, start=1):
        sequence = 100 + index
        rows.extend(
            [
                f"{SMOKE.MUTATION_PREPARED}sequence={sequence} revision={index} operation_sequence={index} "
                f"idempotency_key={PLAYER_ID} generation=1 player_uuid={PLAYER_ID} dimension={dimension} "
                "position=100,100,0 before=minecraft:glass intermediate_after=minecraft:air "
                "intermediate_state_id=0 after=minecraft:air after_state_id=0 "
                "writer=vanilla-setter-adapter",
                f"{SMOKE.ACTION_RECEIPT}dimension={dimension} position=100,100,0 revision={index} "
                f"receipt_count={index} same_world=true rust_receipt=true",
                f"{SMOKE.RECEIPT_SCOPE}sequence={sequence} revision={index} "
                "dimension_storage_io_barrier_completed=true whole_world_flush_required=false",
                f"{SMOKE.DURABLE_RECEIPT}world_id={WORLD_ID} sequence={sequence} revision={index} "
                f"dimension={dimension} position=100,100,0 after=minecraft:air after_state_id=0 "
                "durable=true participant_readback=true participant_wal_cleared=true "
                "region_file_force=true region_directory_force=true receipt_region_file_force=true "
                "receipt_region_directory_force=true",
                f"{SMOKE.GATE_RELEASE}tick_sequence={sequence} operation_sequence={index} generation=1 "
                "position=100,100,0 durable_receipt=true",
            ]
        )
    return "\n".join(rows)


def client_report():
    return {
        "protocol": 763,
        "dimensionRespawns": list(SMOKE.DIMENSIONS),
        "sameTcpConnection": True,
        "playerActions": [
            {
                "dimension": dimension,
                "position": list(SMOKE.POSITION),
                "initialStateId": 519,
                "finalStateId": 0,
                "sameConnection": True,
            }
            for dimension in SMOKE.DIMENSIONS
        ],
    }


def recovery_log():
    return "\n".join(
        [
            f"{SMOKE.WORLD_READY}world_id={WORLD_ID} level=m3-fixture",
            f"{SMOKE.CHECKPOINT_RESTORED}revision=2 cells=2 bytes=180 complete=true",
            f"{SMOKE.WORLD_BASELINE_RESTORED}world_id={WORLD_ID} sequence=102 revision=2 "
            "dimension=minecraft:the_end position=100,100,0 after=minecraft:air after_state_id=0 "
            "checkpoint_present=true digest=abc",
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation=1 "
            f"uuid={PLAYER_ID} username=M3DimAction rust_packets_to_java=1 java_packets_to_rust=1 "
            "java_outbound_bytes=1 rust_disconnect=true java_close=true",
        ]
    )


class SameCoordinateDimensionActionSmokeTests(unittest.TestCase):
    def test_removes_only_the_generated_empty_gradle_log(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            frontend = Path(temp_dir) / "frontend"
            generated_log = frontend / "logs" / "latest.log"
            self.assertFalse(SMOKE.remove_empty_gradle_log(frontend))

            generated_log.parent.mkdir(parents=True)
            generated_log.write_bytes(b"")
            self.assertTrue(SMOKE.remove_empty_gradle_log(frontend))
            self.assertFalse(generated_log.exists())
            self.assertFalse(generated_log.parent.exists())

            generated_log.parent.mkdir(parents=True)
            generated_log.write_text("unexpected log contents", encoding="utf-8")
            with self.assertRaisesRegex(RuntimeError, "preserving it"):
                SMOKE.remove_empty_gradle_log(frontend)
            self.assertEqual("unexpected log contents", generated_log.read_text(encoding="utf-8"))

    def test_frontend_pin_preflight_accepts_only_the_rust_pinned_jar(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            jar = root / "frontend.jar"
            pin_source = root / "fabric_install.rs"
            jar.write_bytes(b"reviewed frontend artifact")
            digest = hashlib.sha256(jar.read_bytes()).hexdigest()
            pin_source.write_text(
                f'const PINNED_M3_FRONTEND_MOD_SHA256: &str = "{digest}";\n',
                encoding="utf-8",
            )

            result = SMOKE.frontend_artifact_pin_preflight(jar, pin_source)

        self.assertEqual(digest, result["expectedSha256"])
        self.assertEqual(digest, result["actualSha256"])
        self.assertTrue(result["matched"])

    def test_frontend_pin_preflight_rejects_a_stale_digest(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            jar = root / "frontend.jar"
            pin_source = root / "fabric_install.rs"
            jar.write_bytes(b"rebuilt frontend artifact")
            pin_source.write_text(
                f'const PINNED_M3_FRONTEND_MOD_SHA256: &str = "{"0" * 64}";\n',
                encoding="utf-8",
            )

            with self.assertRaisesRegex(RuntimeError, "does not match the Rust pre-bind pin"):
                SMOKE.frontend_artifact_pin_preflight(jar, pin_source)

    def test_accepts_exact_nether_and_end_receipts_on_same_world_coordinate(self):
        result = SMOKE.verify_action_runtime(action_log(), client_report())

        self.assertEqual(WORLD_ID, result["worldId"])
        self.assertEqual(PLAYER_ID, result["playerUuid"])
        self.assertEqual(list(SMOKE.DIMENSIONS), [action["dimension"] for action in result["actions"]])
        self.assertEqual([1, 2], [action["revision"] for action in result["actions"]])

    def test_rejects_dimension_receipt_reordering(self):
        output = action_log().replace(
            "dimension=minecraft:the_nether position=100,100,0 after=",
            "dimension=minecraft:the_end position=100,100,0 after=",
            1,
        )

        with self.assertRaisesRegex(ValueError, "durable dimension action"):
            SMOKE.verify_action_runtime(output, client_report())

    def test_rejects_rust_mutation_prepared_for_the_wrong_dimension(self):
        output = action_log().replace(
            "dimension=minecraft:the_nether position=100,100,0 before=minecraft:glass",
            "dimension=minecraft:overworld position=100,100,0 before=minecraft:glass",
            1,
        )

        with self.assertRaisesRegex(ValueError, "durable dimension action"):
            SMOKE.verify_action_runtime(output, client_report())

    def test_rejects_packet_gate_release_before_its_durable_receipt(self):
        output = action_log()
        release = next(line for line in output.splitlines() if line.startswith(SMOKE.GATE_RELEASE))
        receipt = next(line for line in output.splitlines() if line.startswith(SMOKE.DURABLE_RECEIPT))
        output = output.replace(f"{receipt}\n{release}", f"{release}\n{receipt}")

        with self.assertRaisesRegex(ValueError, "released before"):
            SMOKE.verify_action_runtime(output, client_report())

    def test_rejects_a_different_world_id_between_dimension_receipts(self):
        output = action_log().replace(
            f"{WORLD_ID} sequence=102 revision=2 dimension=minecraft:the_end",
            "00000000-0000-0000-0000-000000000001 sequence=102 revision=2 dimension=minecraft:the_end",
        )

        with self.assertRaisesRegex(ValueError, "durable dimension action"):
            SMOKE.verify_action_runtime(output, client_report())

    def test_recovery_requires_the_exact_two_cell_checkpoint_and_same_player(self):
        result = SMOKE.verify_recovery(recovery_log(), WORLD_ID, "m3-fixture", PLAYER_ID)

        self.assertEqual(2, result["checkpointRevision"])
        self.assertEqual(2, result["checkpointCellCount"])

    def test_end_air_readback_uses_protocol_763_chunk_data(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            report_path = Path(temp_dir) / "client.json"
            report_path.write_text(
                json.dumps(
                    {
                        "status": {"version": {"protocol": 763}},
                        "login": {"chunkBlockStates": [{"position": list(SMOKE.POSITION), "stateId": 0}]},
                    }
                ),
                encoding="utf-8",
            )

            self.assertTrue(SMOKE.verify_recovery_client(report_path))


if __name__ == "__main__":
    unittest.main()

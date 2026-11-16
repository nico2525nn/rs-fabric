import gzip
import importlib.util
from pathlib import Path
import subprocess
import struct
import sys
import tempfile
import unittest


SCRIPTS = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPTS))
SPEC = importlib.util.spec_from_file_location(
    "m3_travel_fabric_callback_smoke", SCRIPTS / "m3-travel-fabric-callback-smoke.py"
)
SMOKE = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = SMOKE
SPEC.loader.exec_module(SMOKE)

WORLD_ID = "a92afe47-1324-4261-bcf9-416080d38370"


def action_runtime_log(*, sequence="311", world_id=WORLD_ID, receipt_overrides=None, scope_overrides=None):
    receipt = {
        "world_id": WORLD_ID,
        "sequence": "311",
        "revision": "1",
        "dimension": "minecraft:the_end",
        "position": "100,200,0",
        "after": "minecraft:gold_block",
        "after_state_id": str(SMOKE.GOLD_STATE_ID),
        "global_flush": "false",
        "dimension_storage_io_barrier_completed": "true",
        "exact_marker_chunk_forced": "true",
        "participant_readback": "true",
        "participant_wal_cleared": "true",
        "participant_file_force": "true",
        "participant_directory_force": "true",
        "region_file_force": "true",
        "region_directory_force": "true",
        "receipt_participant_file_force": "true",
        "receipt_participant_directory_force": "true",
        "receipt_region_file_force": "true",
        "receipt_region_directory_force": "true",
        "chunk_clean_at_region_save": "true",
        "durable": "true",
    }
    receipt.update(receipt_overrides or {})
    scope = {
        "sequence": "311",
        "revision": "1",
        "receipt_scope": "exact_participant_artifacts",
        "completion_scope": "dimension_storage_io_barrier",
        "whole_world_flush_required": "false",
        "global_flush": "false",
        "dimension_storage_io_barrier_completed": "true",
    }
    scope.update(scope_overrides or {})
    return "\n".join(
        (
            f"{SMOKE.WORLD_READY}world_id={WORLD_ID} level=callback-test",
            f"{SMOKE.TRAVEL_COMPLETE}dimensions=minecraft:overworld,minecraft:the_nether,minecraft:the_end "
            f"same_player_object=true same_network_handler=true same_rust_generation=true player_uuid={WORLD_ID}",
            "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED "
            f"sequence={sequence} world_id={world_id} dimension=minecraft:the_end position=100,200,0 "
            "callback=rsfabric:player-block-break-after before=minecraft:air state_id=0 "
            f"after=minecraft:gold_block state_id={SMOKE.GOLD_STATE_ID} one_shot=true",
            f"{SMOKE.RECEIPT_SCOPE}" + " ".join(f"{key}={value}" for key, value in scope.items()),
            f"{SMOKE.RECEIPT}" + " ".join(f"{key}={value}" for key, value in receipt.items()),
        )
    )


def nbt_string(value):
    return struct.pack(">H", len(value)) + value


class M3TravelFabricCallbackSmokeTest(unittest.TestCase):
    def test_exact_callback_and_durable_receipt_are_accepted(self):
        world_id, world_name, player_uuid = SMOKE.verify_action_runtime(action_runtime_log())
        self.assertEqual(WORLD_ID, world_id)
        self.assertEqual("callback-test", world_name)
        self.assertEqual(WORLD_ID, player_uuid)

    def test_receipt_must_report_every_durable_readback_and_force(self):
        required = (
            "exact_marker_chunk_forced",
            "global_flush",
            "participant_readback",
            "participant_wal_cleared",
            "participant_file_force",
            "participant_directory_force",
            "region_file_force",
            "region_directory_force",
            "receipt_participant_file_force",
            "receipt_participant_directory_force",
            "receipt_region_file_force",
            "receipt_region_directory_force",
            "chunk_clean_at_region_save",
            "durable",
        )
        for field in required:
            with self.subTest(field=field), self.assertRaisesRegex(RuntimeError, "durable"):
                invalid_value = "true" if field == "global_flush" else "false"
                SMOKE.verify_action_runtime(action_runtime_log(receipt_overrides={field: invalid_value}))

    def test_receipt_must_match_callback_world_and_sequence(self):
        with self.assertRaisesRegex(RuntimeError, "exact callback action"):
            SMOKE.verify_action_runtime(action_runtime_log(sequence="312"))
        with self.assertRaisesRegex(RuntimeError, "exact callback action"):
            SMOKE.verify_action_runtime(action_runtime_log(world_id="different-world"))

    def test_receipt_scope_sequence_and_revision_must_match_receipt(self):
        with self.assertRaisesRegex(RuntimeError, "scope does not match"):
            SMOKE.verify_action_runtime(action_runtime_log(scope_overrides={"sequence": "312"}))
        with self.assertRaisesRegex(RuntimeError, "scope does not match"):
            SMOKE.verify_action_runtime(action_runtime_log(scope_overrides={"revision": "2"}))

    def test_runner_rejects_skip_build_option(self):
        result = subprocess.run(
            [
                sys.executable,
                str(SCRIPTS / "m3-travel-fabric-callback-smoke.py"),
                "--server-directory",
                str(SCRIPTS / "unused-server-fixture"),
                "--skip-build",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(2, result.returncode)
        self.assertIn("unrecognized arguments: --skip-build", result.stderr)

    def test_reads_saved_player_dimension_from_compressed_nbt(self):
        dimension = b"minecraft:the_end"
        nested = b"\x0a" + nbt_string(b"Nested") + b"\x01" + nbt_string(b"Flag") + b"\x01\x00"
        contents = (
            b"\x0a" + nbt_string(b"") + b"\x08" + nbt_string(b"Dimension")
            + nbt_string(dimension) + nested + b"\x00"
        )
        with tempfile.TemporaryDirectory() as directory:
            playerdata = Path(directory) / "player.dat"
            with gzip.open(playerdata, "wb") as output:
                output.write(contents)
            self.assertEqual("minecraft:the_end", SMOKE.playerdata_dimension(playerdata))

    def test_rejects_truncated_playerdata_nbt(self):
        with tempfile.TemporaryDirectory() as directory:
            playerdata = Path(directory) / "player.dat"
            with gzip.open(playerdata, "wb") as output:
                output.write(b"\x0a\x00")
            with self.assertRaisesRegex(RuntimeError, "truncated NBT"):
                SMOKE.playerdata_dimension(playerdata)


if __name__ == "__main__":
    unittest.main()

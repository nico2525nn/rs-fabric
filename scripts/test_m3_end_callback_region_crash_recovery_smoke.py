import importlib.util
from pathlib import Path
import unittest


SCRIPT = Path(__file__).with_name("m3-end-callback-region-crash-recovery-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_end_callback_recovery", SCRIPT)
SMOKE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SMOKE)


def log_with_markers(dimension="minecraft:the_end"):
    return "\n".join(
        (
            "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_COMPLETE "
            "dimensions=minecraft:overworld,minecraft:the_nether,minecraft:the_end "
            "same_player_object=true same_network_handler=true same_rust_generation=true "
            "generation=1 player_uuid=00000000-0000-0000-0000-000000000042",
            f"RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED sequence=313 "
            "world_id=00000000-0000-0000-0000-000000000042 "
            f"dimension={dimension} position=100,200,0 callback=rsfabric:player-block-break-after "
            "before=minecraft:air state_id=0 after=minecraft:gold_block state_id=2091 one_shot=true",
            "RS_FABRIC_M3_FABRIC_MOD_MUTATION event=PlayerBlockBreakEvents.AFTER generation=1 "
            "uuid=00000000-0000-0000-0000-000000000042 "
            f"dimension={dimension} position=class_2338{{x=100, y=200, z=0}} "
            "from=minecraft:glass from_state_id=519 to=minecraft:gold_block to_state_id=2091 "
            "exact_player=true exact_world=true server_thread=true callback_block_entity=none",
            f"RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED sequence=313 revision=1 "
            f"dimension={dimension} position=100,200,0 before=minecraft:glass before_state_id=519 "
            "after=minecraft:gold_block after_state_id=2091 rust_accepted=true durable=false",
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=6 chunk_z=0 "
            "region_file_force=true region_directory_force=true",
            f"RS_FABRIC_M3_REGION_WRITE_CRASH_TARGET world_id=00000000-0000-0000-0000-000000000042 "
            f"sequence=313 revision=1 dimension={dimension} position=100,200,0 "
            "before=minecraft:glass after=minecraft:gold_block digest=" + "a" * 64,
            "RS_FABRIC_M3_REGION_WRITE_CRASH_HALT exit=76 region_write_complete=true "
            "region_file_force=true region_directory_force=true participant_commit_recorded=false",
        )
    )


class EndCallbackCrashCutTests(unittest.TestCase):
    def test_requires_live_end_travel_and_region_force_before_halt(self):
        target = SMOKE.verify_crash_cut(log_with_markers())
        self.assertEqual(target["dimension"], "minecraft:the_end")
        self.assertEqual(target["position"], "100,200,0")

    def test_requires_rust_authorization_and_exact_fabric_mutation(self):
        log = log_with_markers()
        for damaged in (
            log.replace("one_shot=true", "one_shot=false"),
            log.replace("server_thread=true", "server_thread=false"),
            log.replace("rust_accepted=true", "rust_accepted=false"),
        ):
            with self.subTest(damaged=damaged):
                self.assertRaises(ValueError, SMOKE.verify_crash_cut, damaged)

    def test_correlates_callback_authorization_with_receipt_and_travelling_player(self):
        log = log_with_markers()
        for damaged in (
            log.replace("sequence=313 world_id=", "sequence=314 world_id=", 1),
            log.replace(
                "uuid=00000000-0000-0000-0000-000000000042",
                "uuid=00000000-0000-0000-0000-000000000043",
                1,
            ),
        ):
            with self.subTest(damaged=damaged):
                self.assertRaises(ValueError, SMOKE.verify_crash_cut, damaged)

    def test_rejects_wrong_dimension_and_halt_before_region_force(self):
        self.assertRaises(ValueError, SMOKE.verify_crash_cut, log_with_markers("minecraft:overworld"))
        log = log_with_markers()
        halt = "RS_FABRIC_M3_REGION_WRITE_CRASH_HALT"
        region = "RS_FABRIC_M3_REGION_WRITE_COMPLETED"
        reordered = log.replace(region, "TEMP_REGION").replace(halt, region).replace("TEMP_REGION", halt)
        self.assertRaises(ValueError, SMOKE.verify_crash_cut, reordered)

    def test_rejects_missing_callback_authorization_or_mutation_marker(self):
        log = log_with_markers()
        for marker in (
            "RS_FABRIC_M3_RUST_CALLBACK_BLOCK_WRITE_AUTHORIZED",
            "RS_FABRIC_M3_FABRIC_MOD_MUTATION",
        ):
            with self.subTest(marker=marker):
                self.assertRaises(ValueError, SMOKE.verify_crash_cut, log.replace(marker, "MISSING_MARKER"))


if __name__ == "__main__":
    unittest.main()

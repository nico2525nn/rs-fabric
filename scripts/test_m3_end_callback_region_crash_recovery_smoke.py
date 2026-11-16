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
            "same_player_object=true same_network_handler=true same_rust_generation=true",
            f"RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED sequence=296 revision=1 "
            f"dimension={dimension} position=100,200,0 after=minecraft:gold_block durable=false",
            "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=6 chunk_z=0 "
            "region_file_force=true region_directory_force=true",
            f"RS_FABRIC_M3_REGION_WRITE_CRASH_TARGET world_id=00000000-0000-0000-0000-000000000042 "
            f"sequence=296 revision=1 dimension={dimension} position=100,200,0 "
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

    def test_rejects_wrong_dimension_and_halt_before_region_force(self):
        self.assertRaises(ValueError, SMOKE.verify_crash_cut, log_with_markers("minecraft:overworld"))
        log = log_with_markers()
        halt = "RS_FABRIC_M3_REGION_WRITE_CRASH_HALT"
        region = "RS_FABRIC_M3_REGION_WRITE_COMPLETED"
        reordered = log.replace(region, "TEMP_REGION").replace(halt, region).replace("TEMP_REGION", halt)
        self.assertRaises(ValueError, SMOKE.verify_crash_cut, reordered)


if __name__ == "__main__":
    unittest.main()

import gzip
import importlib.util
from pathlib import Path
import struct
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("m3-persistent-rust-time-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_persistent_rust_time_smoke", SCRIPT)
smoke = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(smoke)


def nbt_string(value):
    encoded = value.encode("utf-8")
    return struct.pack(">H", len(encoded)) + encoded


def level_dat(time_value, day_time):
    data = bytearray(b"\x0a" + nbt_string(""))
    data.extend(b"\x0a" + nbt_string("Data"))
    for name, value in (("Time", time_value), ("DayTime", day_time)):
        data.extend(b"\x04" + nbt_string(name) + struct.pack(">q", value))
    data.extend(b"\x0a" + nbt_string("GameRules"))
    data.extend(b"\x08" + nbt_string("doDaylightCycle") + nbt_string("true"))
    data.extend(b"\x00\x00\x00")
    return gzip.compress(bytes(data))


def accepted_log(grants=40, acknowledgements=40, rust_time_ticks=40, owner_masks="4,2043|0,2047|0,2047"):
    assignments = "|".join(
        f"{dimension},{masks}"
        for dimension, masks in zip(
            ("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"),
            owner_masks.split("|"),
        )
    )
    return "\n".join(
        (
            "RS_FABRIC_M3_HYBRID_PROFILE mode=online-fabric-world authority=single-per-domain "
            "rust-overworld-time=true java-other-domains=true rust-transport=valence",
            "All dimensions are saved",
            f"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session rust_grants={grants} java_acks={acknowledgements} failure=None",
            f"RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY rust_time_ticks={rust_time_ticks} domain_world_ticks=120 domain_server_ticks=40 all_other_domain_masks=java marker_block_writes=0 java_time_fallback_ticks=",
            f"RS_FABRIC_M3_WORLD_OWNER_FINAL_MAP dimensions=3 assignments={assignments}",
        )
    )


class PersistentRustTimeSmokeTests(unittest.TestCase):
    def test_reads_saved_game_and_day_time_from_level_dat(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "level.dat"
            path.write_bytes(level_dat(12345, 6789))
            self.assertEqual(
                smoke.read_level_times(path),
                {"Time": 12345, "DayTime": 6789, "doDaylightCycle": True},
            )

    def test_rejects_malformed_level_dat(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "level.dat"
            path.write_bytes(gzip.compress(b"not NBT"))
            with self.assertRaisesRegex(ValueError, "root is not an NBT compound"):
                smoke.read_level_times(path)

    def test_accepts_single_rust_time_domain_and_java_owned_remaining_domains(self):
        result = smoke.validate_run(accepted_log(), 0)
        self.assertEqual(result["rustGrants"], 40)
        self.assertEqual(result["rustOverworldTimeTicks"], 40)
        self.assertEqual(result["owners"]["minecraft:overworld"], {"rustMask": 4, "javaMask": 2043})

    def test_rejects_grant_ack_or_time_tick_mismatch(self):
        with self.assertRaisesRegex(ValueError, "did not match"):
            smoke.validate_run(accepted_log(40, 39, 40), 0)
        with self.assertRaisesRegex(ValueError, "did not match"):
            smoke.validate_run(accepted_log(40, 40, 39), 0)

    def test_rejects_java_owned_overworld_time(self):
        with self.assertRaisesRegex(ValueError, "owner map differs"):
            smoke.validate_run(accepted_log(owner_masks="0,2047|0,2047|0,2047"), 0)

    def test_rejects_incomplete_server_save_or_process_failure(self):
        with self.assertRaisesRegex(ValueError, "exited with 1"):
            smoke.validate_run(accepted_log(), 1)
        with self.assertRaisesRegex(ValueError, "did not complete"):
            smoke.validate_run(accepted_log().replace("All dimensions are saved", "Saving chunks"), 0)


if __name__ == "__main__":
    unittest.main()

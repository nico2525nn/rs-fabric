import dataclasses
import gzip
import importlib.util
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest

import rs_events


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


SUMMARY = rs_events.WorldTimeSummary(40, 120, 40, {"minecraft:the_end": 40, "minecraft:the_nether": 40})


def accepted_run(grants: int = 40, acknowledgements: int = 40) -> rs_events.Run:
    """One accepted run; tests replace single events with `replaced`."""
    console = "\n".join(
        (
            "All dimensions are saved",
            f"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session rust_grants={grants} java_acks={acknowledgements} failure=None",
        )
    )
    stream: list[rs_events.Event] = [
        smoke.EXPECTED_AUTHORITY,
        rs_events.RuntimeTimeAdmission(evidence_verified=True),
        SUMMARY,
        smoke.EXPECTED_OWNERS,
    ]
    return rs_events.Run(console, stream)


def replaced(event: rs_events.Event) -> rs_events.Run:
    run = accepted_run()
    return rs_events.Run(run.console, [event if type(item) is type(event) else item for item in run.events])


class CommittedSourceCheckTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.repository = Path(self.temporary.name)
        subprocess.run(["git", "init", "-q", str(self.repository)], check=True)
        subprocess.run(["git", "config", "user.name", "Smoke Test"], cwd=self.repository, check=True)
        subprocess.run(
            ["git", "config", "user.email", "smoke-test@example.invalid"],
            cwd=self.repository,
            check=True,
        )
        self.source_files = (
            "Cargo.toml",
            "Cargo.lock",
            "fabric-frontend/build.gradle",
            "fabric-frontend/src/Example.java",
            "runtime-rust/Cargo.toml",
            "runtime-rust/src/m3_tick_gate.rs",
            "runtime-rust/src/tick_authority.rs",
            "scripts/m3-persistent-rust-time-smoke.py",
        )
        for relative in self.source_files:
            path = self.repository / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("committed baseline\n")
        subprocess.run(["git", "add", "."], cwd=self.repository, check=True)
        subprocess.run(["git", "commit", "-qm", "baseline"], cwd=self.repository, check=True)

    def tearDown(self):
        self.temporary.cleanup()

    def test_clean_source_roots_have_no_uncommitted_status(self):
        self.assertEqual(smoke.uncommitted_source_status(self.repository), ())

    def test_rejects_changes_to_each_tick_authority_source(self):
        for relative in ("runtime-rust/src/m3_tick_gate.rs", "runtime-rust/src/tick_authority.rs"):
            path = self.repository / relative
            path.write_text("modified authority source\n")
            status = smoke.uncommitted_source_status(self.repository)
            self.assertTrue(any(line[3:] == relative for line in status), status)
            subprocess.run(["git", "checkout", "--", relative], cwd=self.repository, check=True)

    def test_rejects_untracked_runtime_sources_but_ignores_goal_document_edits(self):
        path = self.repository / "runtime-rust/src/new_authority.rs"
        path.write_text("untracked source\n")
        self.assertTrue(any("runtime-rust/src/new_authority.rs" in line for line in smoke.uncommitted_source_status(self.repository)))
        path.unlink()
        documentation = self.repository / "docs/goal/STATUS.md"
        documentation.parent.mkdir(parents=True)
        documentation.write_text("documentation-only change\n")
        self.assertEqual(smoke.uncommitted_source_status(self.repository), ())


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

    def test_rejects_oversized_decompressed_level_dat(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "level.dat"
            payload = b"\x00" * (smoke.MAX_LEVEL_DAT_BYTES + 1)
            path.write_bytes(gzip.compress(payload))
            self.assertLess(path.stat().st_size, smoke.MAX_LEVEL_DAT_BYTES)
            with self.assertRaisesRegex(ValueError, "decompressed level.dat exceeds"):
                smoke.read_level_times(path)

    def test_accepts_single_rust_time_domain_and_java_owned_remaining_domains(self):
        result = smoke.validate_run(accepted_run(), 0)
        self.assertEqual(result["rustGrants"], 40)
        self.assertEqual(result["rustOverworldTimeTicks"], 40)
        self.assertEqual(result["owners"]["rustMasks"]["minecraft:overworld"], 4)

    def test_rejects_grant_ack_or_time_tick_mismatch(self):
        for run in (accepted_run(40, 39), replaced(dataclasses.replace(SUMMARY, rust_time_ticks=39))):
            with self.assertRaisesRegex(ValueError, "did not match"):
                smoke.validate_run(run, 0)

    def test_rejects_java_world_domain_tick_mismatch(self):
        with self.assertRaisesRegex(ValueError, "every loaded dimension"):
            smoke.validate_run(replaced(dataclasses.replace(SUMMARY, domain_world_ticks=119)), 0)

    def test_rejects_missing_or_mismatched_java_time_fallback_ticks(self):
        for fallback in ({}, {"minecraft:the_end": 39, "minecraft:the_nether": 40}):
            with self.assertRaisesRegex(ValueError, "Java time fallback counts"):
                smoke.validate_run(replaced(dataclasses.replace(SUMMARY, java_time_fallback_ticks=fallback)), 0)

    def test_rejects_duplicate_or_missing_events(self):
        run = accepted_run()
        for stream in (run.events + [SUMMARY], run.events[:2]):
            with self.assertRaisesRegex(ValueError, "exactly one"):
                smoke.validate_run(rs_events.Run(run.console, stream), 0)

    def test_rejects_unadmitted_or_unpinned_rust_time_profile(self):
        for change in (
            {"rust_time_profile_admitted": False},
            {"modpack_fingerprint_sha256": "0" * 64},
            {"classpath_profile_sha256": "f" * 64},
            {"observer_agent_sha256": "f" * 64},
        ):
            with self.assertRaisesRegex(ValueError, "exact split-domain profile"):
                smoke.validate_run(replaced(dataclasses.replace(smoke.EXPECTED_AUTHORITY, **change)), 0)

    def test_rejects_failed_post_mixin_runtime_evidence(self):
        with self.assertRaisesRegex(ValueError, "admitted post-Mixin evidence"):
            smoke.validate_run(replaced(rs_events.RuntimeTimeAdmission(evidence_verified=False)), 0)

    def test_rejects_java_owned_overworld_time(self):
        owners = smoke.EXPECTED_OWNERS
        with self.assertRaisesRegex(ValueError, "owner map differs"):
            smoke.validate_run(replaced(dataclasses.replace(owners, rust_masks=dict.fromkeys(owners.rust_masks, 0))), 0)

    def test_rejects_incomplete_server_save_or_process_failure(self):
        with self.assertRaisesRegex(ValueError, "exited with 1"):
            smoke.validate_run(accepted_run(), 1)
        run = accepted_run()
        saving = rs_events.Run(run.console.replace("All dimensions are saved", "Saving chunks"), run.events)
        with self.assertRaisesRegex(ValueError, "did not complete"):
            smoke.validate_run(saving, 0)

if __name__ == "__main__":
    unittest.main()

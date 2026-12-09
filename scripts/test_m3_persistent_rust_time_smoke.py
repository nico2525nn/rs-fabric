import gzip
import importlib.util
from pathlib import Path
import struct
import subprocess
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


def accepted_log(
    grants: int = 40,
    acknowledgements: int = 40,
    rust_time_ticks: int = 40,
    owner_masks: str = "4,2043|0,2047|0,2047",
    world_ticks: int = 120,
    fallback_ticks: str = "minecraft:the_end=40|minecraft:the_nether=40",
    time_authority: str = "runtime_pending",
    transform_state: str = "verified",
    runtime_admission: str = "rust evidence_verified=true",
    profile_sha256: str = smoke.RUST_TIME_PROFILE_SHA256,
    classpath_profile_sha256: str = smoke.CLASSPATH_PROFILE_SHA256,
    observer_agent_sha256: str = smoke.OBSERVER_AGENT_SHA256,
    world_authority_agent_sha256: str = smoke.WORLD_AUTHORITY_AGENT_SHA256,
    server_jar_sha256: str = smoke.SERVER_JAR_SHA256,
) -> str:
    assignments = "|".join(
        f"{dimension},{masks}"
        for dimension, masks in zip(
            ("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"),
            owner_masks.split("|"),
            strict=True,
        )
    )
    return "\n".join(
        (
            "RS_FABRIC_M3_HYBRID_PROFILE mode=online-fabric-world authority=single-per-domain "
            "rust-overworld-time=profile-gated java-other-domains=java-unless-admitted "
            "rust-transport=valence max_active_sessions=1 bind=127.0.0.1:40000",
            f"RS_FABRIC_M3_HYBRID_TIME_AUTHORITY rust_overworld_time={time_authority} "
            f"modpack_fingerprint_sha256={profile_sha256} "
            f"classpath_profile_sha256={classpath_profile_sha256} "
            f"observer_agent_sha256={observer_agent_sha256} "
            f"world_authority_native_agent_sha256={world_authority_agent_sha256} "
            f"server_jar_sha256={server_jar_sha256}",
            "RS_FABRIC_M3_RUST_TIME_TRANSFORM_ADMISSION "
            f"state={transform_state} class_sha256={'a' * 64} "
            f"semantic_evidence_sha256={smoke.TIME_TRANSFORM_EVIDENCE_SHA256 if transform_state == 'verified' else 'none'} "
            "observed_methods=12",
            f"RS_FABRIC_M3_RUNTIME_TIME_ADMISSION mode={runtime_admission}",
            "All dimensions are saved",
            f"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session rust_grants={grants} java_acks={acknowledgements} failure=None",
            f"RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY rust_time_ticks={rust_time_ticks} domain_world_ticks={world_ticks} domain_server_ticks=40 all_other_domain_masks=java marker_block_writes=0 java_time_fallback_ticks={fallback_ticks}",
            f"RS_FABRIC_M3_WORLD_OWNER_FINAL_MAP dimensions=3 assignments={assignments}",
        )
    )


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
        result = smoke.validate_run(accepted_log(), 0)
        self.assertEqual(result["rustGrants"], 40)
        self.assertEqual(result["rustOverworldTimeTicks"], 40)
        self.assertEqual(result["owners"]["minecraft:overworld"], {"rustMask": 4, "javaMask": 2043})

    def test_quarantined_stop_requires_nonzero_exit_and_skipped_save(self) -> None:
        quarantined = accepted_log().replace(
            "All dimensions are saved", smoke.QUARANTINED_SAVE_MARKER + "sequence=1 flush=true"
        )
        self.assertEqual(smoke.validate_run(quarantined, 1, quarantined_stop=True)["rustGrants"], 40)
        with self.assertRaisesRegex(ValueError, "must exit non-zero"):
            smoke.validate_run(quarantined, 0, quarantined_stop=True)
        with self.assertRaisesRegex(ValueError, "must skip the Java save path"):
            smoke.validate_run(accepted_log(), 1, quarantined_stop=True)
        with self.assertRaisesRegex(ValueError, "exited with 1"):
            smoke.validate_run(quarantined, 1)

    def test_rejects_grant_ack_or_time_tick_mismatch(self):
        with self.assertRaisesRegex(ValueError, "did not match"):
            smoke.validate_run(accepted_log(40, 39, 40), 0)
        with self.assertRaisesRegex(ValueError, "did not match"):
            smoke.validate_run(accepted_log(40, 40, 39), 0)

    def test_rejects_java_world_domain_tick_mismatch(self):
        with self.assertRaisesRegex(ValueError, "every loaded dimension"):
            smoke.validate_run(accepted_log(world_ticks=119), 0)

    def test_rejects_missing_or_mismatched_java_time_fallback_ticks(self):
        with self.assertRaisesRegex(ValueError, "Java time fallback counts"):
            smoke.validate_run(accepted_log(fallback_ticks=""), 0)
        with self.assertRaisesRegex(ValueError, "Java time fallback counts"):
            smoke.validate_run(
                accepted_log(fallback_ticks="minecraft:the_end=39|minecraft:the_nether=40"),
                0,
            )

    def test_rejects_duplicate_world_time_summaries(self):
        log = accepted_log()
        summary = next(
            line for line in log.splitlines() if "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY " in line
        )
        with self.assertRaisesRegex(ValueError, "tick, world-time, or final owner evidence"):
            smoke.validate_run(log + "\n" + summary, 0)

    def test_rejects_unadmitted_or_unpinned_rust_time_profile(self):
        with self.assertRaisesRegex(ValueError, "exact split-domain profile"):
            smoke.validate_run(accepted_log(time_authority="java_fallback"), 0)
        with self.assertRaisesRegex(ValueError, "exact split-domain profile"):
            smoke.validate_run(accepted_log(profile_sha256="0" * 64), 0)
        with self.assertRaisesRegex(ValueError, "exact split-domain profile"):
            smoke.validate_run(accepted_log(classpath_profile_sha256="f" * 64), 0)
        with self.assertRaisesRegex(ValueError, "exact split-domain profile"):
            smoke.validate_run(accepted_log(observer_agent_sha256="f" * 64), 0)

    def test_rejects_missing_or_failed_post_mixin_runtime_evidence(self):
        with self.assertRaisesRegex(ValueError, "admitted post-Mixin evidence"):
            smoke.validate_run(accepted_log(transform_state="java_fallback"), 0)
        with self.assertRaisesRegex(ValueError, "admitted post-Mixin evidence"):
            smoke.validate_run(accepted_log(runtime_admission="java_fallback evidence_verified=false"), 0)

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

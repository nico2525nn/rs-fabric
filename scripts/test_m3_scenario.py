import json
import re
import tempfile
import unittest
from pathlib import Path

import m3_scenario

RUST_SCENARIO = Path(__file__).resolve().parents[1] / "runtime-rust" / "src" / "m3_scenario.rs"


class M3ScenarioTest(unittest.TestCase):
    def test_every_legacy_flag_names_a_runtime_profile(self) -> None:
        source = RUST_SCENARIO.read_text(encoding="utf-8")
        enum = source[source.index("pub enum Profile {"):]
        enum = enum[:enum.index("\n}\n")]
        variants = set(re.findall(r"^    ([A-Z]\w+)", enum, re.MULTILINE))
        self.assertEqual(variants, {name for name, _ in m3_scenario.PROFILES.values()})

    def test_reload_flag_becomes_a_positioned_profile(self) -> None:
        spec, consumed = m3_scenario.scenario(
            ["--m3-player-action-smoke-reload-glass", "/fixture", "1,80,-2"], {"PATH": "/bin"})
        self.assertEqual(spec["profile"], {"VerifySavedGlass": {"position": [1, 80, -2]}})
        self.assertEqual(spec["server_directory"], "/fixture")
        self.assertEqual(spec["fixture"], {})
        self.assertEqual(consumed, set())

    def test_probe_environment_moves_into_the_fixture(self) -> None:
        environment = {
            "RS_FABRIC_BIND": "127.0.0.1:1",
            "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT": "delay",
            "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS": "7000",
            "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE": "/run/arm",
            "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE": "/run/active",
            "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE": "participant-file",
            "RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS": "5",
            "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF": "1",
            "RS_FABRIC_M3_SAVE_TIMING_PROBE": "1",
        }
        spec, consumed = m3_scenario.scenario(
            ["--m3-player-action-offline-durable-inventory-callback-smoke", "/fixture"], environment)
        self.assertEqual(spec["profile"], "OfflineDurableInventoryCallback")
        self.assertEqual(spec["fixture"], {
            "force-failure": "participant-file",
            "playerdata-force-delay-ms": 5,
            "region-write-delay": {"delay-ms": 7000, "arm-file": "/run/arm", "active-file": "/run/active"},
            "switches": ["full-java-handoff", "save-timing"],
        })
        self.assertEqual(consumed, set(environment) - {"RS_FABRIC_BIND"})

    def test_implied_probes_are_dropped_and_must_match(self) -> None:
        environment = {
            "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL": "overworld-nether-end",
            "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION": "minecraft:the_end",
            "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION": "100,200,0",
        }
        flag = "--m3-player-action-offline-durable-fabric-callback-after-travel-smoke"
        spec, consumed = m3_scenario.scenario([flag, "/fixture"], environment)
        self.assertEqual(spec["fixture"], {"prepare-position": [100, 200, 0]})
        self.assertEqual(consumed, set(environment))
        with self.assertRaises(ValueError):
            m3_scenario.scenario(
                [flag, "/fixture"], {"RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION": "minecraft:the_nether"})

    def test_sequential_travel_keeps_its_explicit_dimension(self) -> None:
        spec, _ = m3_scenario.scenario(
            ["--m3-player-action-offline-durable-sequential-smoke", "/fixture"],
            {
                "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE": "1",
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION": "minecraft:the_end",
                "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL": "overworld-nether-end",
            },
        )
        self.assertEqual(spec["fixture"], {"action-dimension": "minecraft:the_end", "switches": ["dimension-travel"]})

    def test_unknown_probe_variables_stay_for_the_runtime_to_reject(self) -> None:
        environment = {"RS_FABRIC_M3_TEST_SOMETHING_NEW": "1"}
        _, consumed = m3_scenario.scenario(["--m3-player-action-smoke", "/fixture"], environment)
        self.assertEqual(consumed, set())

    def test_rewrite_writes_the_file_and_leaves_other_commands_alone(self) -> None:
        with (
            tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parent) as directory,
            (Path(directory) / "runtime.log").open("wb") as log,
        ):
            environment = {"TMPDIR": directory, "RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP": "1"}
            command, remaining = m3_scenario.rewrite(
                [Path("/bin/runtime"), "--m3-player-action-smoke", "/fixture"], environment, log=log)
            self.assertEqual(command[:2], ["/bin/runtime", "--m3-scenario"])
            self.assertTrue(command[2].startswith(directory))
            spec = json.loads(Path(command[2]).read_text(encoding="utf-8"))
            self.assertEqual(spec["profile"], "GlassBreak")
            self.assertEqual(spec["fixture"], {"switches": ["concurrent-action-start-overlap"]})
            self.assertEqual(remaining, {"TMPDIR": directory})
            # The spec stays in the run's evidence after the temporary file is gone.
            m3_scenario._remove_written()
            evidence = Path(directory) / "runtime.log.m3-scenario.json"
            self.assertEqual(json.loads(evidence.read_text(encoding="utf-8")), spec)
            hybrid = ["/bin/runtime", "--m3-hybrid-server", "/fixture", "1"]
            self.assertEqual(m3_scenario.rewrite(hybrid, {"A": "1"}, log=log), (hybrid, {"A": "1"}))

    def test_the_native_region_write_shim_keeps_its_environment(self) -> None:
        with (
            tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parent) as directory,
            (Path(directory) / "runtime.log").open("wb") as log,
        ):
            shim = {
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT": "delay",
                "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS": "7000",
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE": f"{directory}/arm",
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE": f"{directory}/arm.active",
            }
            environment = {"TMPDIR": directory, "RS_FABRIC_M3_TEST_DURABLE_RECEIPT_REPLAY": "1", **shim}
            command, remaining = m3_scenario.rewrite(
                ["/bin/runtime", "--m3-player-action-offline-durable-inventory-callback-smoke", "/fixture"],
                environment,
                log=log,
            )
            spec = json.loads(Path(command[2]).read_text(encoding="utf-8"))
            self.assertEqual(spec["fixture"]["region-write-delay"]["delay-ms"], 7000)
            self.assertEqual(remaining, {"TMPDIR": directory, **shim})

    def test_values_the_old_runtime_rejected_stay_rejected(self) -> None:
        for environment in (
            {"RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL": "overworld-end"},
            {"RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS": "05000"},
            {"RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS": "+5000"},
            {"RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS": " 5000"},
            {"RS_FABRIC_M3_TEST_REGION_DURABILITY_DELAY_MS": "0"},
        ):
            with self.assertRaises(ValueError, msg=str(environment)):
                m3_scenario.scenario(["--m3-player-session", "/fixture"], environment)

    def test_spec_files_avoid_tmp_and_are_removed_at_exit(self) -> None:
        with (
            tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parent) as directory,
            (Path(directory) / "runtime.log").open("wb") as log,
        ):
            for fixture, environment in (("/tmp/fixture", {"TMPDIR": "/tmp"}), ("/fixture", {})):
                with self.assertRaises(ValueError, msg=fixture):
                    m3_scenario.rewrite(["/bin/runtime", "--m3-player-action-smoke", fixture], environment, log=log)
            fixture = str(Path(directory) / "fixture")
            command, _ = m3_scenario.rewrite(["/bin/runtime", "--m3-player-action-smoke", fixture], {}, log=log)
            self.assertEqual(Path(command[2]).parent, Path(directory))
            self.assertEqual(Path(command[2]).stat().st_mode & 0o777, 0o600)
            m3_scenario._remove_written()
            self.assertFalse(Path(command[2]).exists())

    def test_wrong_argument_counts_are_rejected(self) -> None:
        with self.assertRaises(ValueError):
            m3_scenario.scenario(["--m3-player-action-smoke-reload", "/fixture"], {})
        with self.assertRaises(ValueError):
            m3_scenario.scenario(["--m3-player-action-smoke", "/fixture", "1,2,3"], {})
        with self.assertRaises(ValueError):
            m3_scenario.scenario(["--m3-player-action-smoke-reload", "/fixture", "1,2"], {})
        with self.assertRaises(ValueError):
            m3_scenario.scenario(
                ["--m3-player-action-offline-durable-inventory-callback-smoke", "/fixture"],
                {
                    "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE": "region-file",
                    "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE": "participant-file",
                },
            )


if __name__ == "__main__":
    unittest.main()

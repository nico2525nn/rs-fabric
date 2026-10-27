#!/usr/bin/env python3
"""Exercise the installed-player smoke's fixture cleanup after prelaunch failure."""

import importlib.util
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch


SCRIPT_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPT_DIR))
SMOKE_SCRIPT = SCRIPT_DIR / "m3-installed-player-session-smoke.py"
SPEC = importlib.util.spec_from_file_location("m3_installed_player_session_smoke", SMOKE_SCRIPT)
SMOKE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SMOKE)


class InstalledFixtureCleanupTests(unittest.TestCase):
    def test_off_thread_profile_removes_marked_partial_fixture_after_copy_failure(self):
        with TemporaryDirectory(prefix="rs-fabric-m3-partial-fixture-cleanup-") as temporary:
            root = Path(temporary)
            source = root / "installed-server"
            source.mkdir()
            for filename in (
                "fabric-server-launch.jar",
                "fabric-server-launcher.properties",
                "server.jar",
                "eula.txt",
            ):
                (source / filename).write_text("fixture input\n", encoding="ascii")
            for directory in ("libraries", "mods"):
                (source / directory).mkdir()

            fixture = root / "cache" / "fixtures" / "failed-run"
            fixture.parent.mkdir(parents=True)
            evidence = root / "evidence"
            evidence.mkdir()

            def fail_after_partial_library_copy(_source, destination):
                partial_destination = Path(destination)
                partial_destination.mkdir()
                (partial_destination / "partial-library.bin").write_bytes(b"partial fixture copy")
                raise OSError("injected fixture library copy failure")

            with (
                patch.object(SMOKE, "reserve_port", return_value=25565),
                patch.object(SMOKE.shutil, "copytree", side_effect=fail_after_partial_library_copy),
                self.assertRaisesRegex(OSError, "injected fixture library copy failure"),
            ):
                SMOKE.run_off_thread_inventory_fault_profile(
                    runtime=root / "runtime",
                    source=source,
                    fixture=fixture,
                    evidence=evidence,
                    environment={},
                    frontend_jar=root / "frontend.jar",
                    inventory_probe_mod=root / "inventory-probe.jar",
                    run_id="failed-run",
                    gradle_log=root / "gradle.log",
                    cargo_log=root / "cargo.log",
                    keep_fixture=False,
                )

            self.assertFalse(fixture.exists())

    def test_hash_failure_after_fixture_copy_removes_owned_fixture_before_launch(self):
        with TemporaryDirectory(prefix="rs-fabric-m3-fixture-cleanup-") as temporary:
            root = Path(temporary)
            server = root / "installed-server"
            server.mkdir()
            for filename in (
                "fabric-server-launch.jar",
                "fabric-server-launcher.properties",
                "server.jar",
                "eula.txt",
            ):
                (server / filename).write_text("fixture input\n", encoding="ascii")
            for directory in ("libraries", "mods"):
                (server / directory).mkdir()

            frontend = root / "frontend"
            libraries = frontend / "build" / "libs"
            libraries.mkdir(parents=True)
            for filename in (
                "rs-fabric-frontend-0.1.0.jar",
                "rs-fabric-bridge.jar",
                "rs-fabric-frontend-agent.jar",
                "librs-fabric-world-authority.so",
            ):
                (libraries / filename).write_bytes(b"test artifact\n")

            cache = root / "cache"
            runtime = cache / "cargo-target" / "debug" / "rs-fabric-runtime"
            runtime.parent.mkdir(parents=True)
            runtime.write_bytes(b"test runtime\n")
            jdk17 = root / "jdk17"
            jdk25 = root / "jdk25"
            jdk17.mkdir()
            jdk25.mkdir()

            real_sha256 = SMOKE.sha256

            def fail_properties_hash(path):
                if path.name == "server.properties" and path.parent.parent.name == "fixtures":
                    raise RuntimeError("injected prelaunch properties hash failure")
                return real_sha256(path)

            arguments = [
                str(SMOKE_SCRIPT),
                "--server-directory",
                str(server),
                "--cache-root",
                str(cache),
                "--jdk17-home",
                str(jdk17),
                "--gradle-jdk-home",
                str(jdk25),
                "--gradle-home",
                str(root / "gradle-home"),
                "--skip-build",
            ]
            with (
                patch.object(SMOKE, "FRONTEND", frontend),
                patch.object(SMOKE, "sha256", side_effect=fail_properties_hash),
                patch.object(SMOKE, "reserve_port", side_effect=(25565, 25566)),
                patch.object(sys, "argv", arguments),
                self.assertRaisesRegex(RuntimeError, "injected prelaunch properties hash failure"),
            ):
                SMOKE.main()

            fixtures = cache / "fixtures"
            self.assertTrue(fixtures.is_dir())
            self.assertEqual(list(fixtures.iterdir()), [])


if __name__ == "__main__":
    unittest.main()

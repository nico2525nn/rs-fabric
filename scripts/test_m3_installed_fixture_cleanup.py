#!/usr/bin/env python3
"""Exercise the installed-player smoke's fixture cleanup after prelaunch failure."""

import importlib.util
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from harness import sha256_file


SCRIPT_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPT_DIR))
SMOKE_SCRIPT = SCRIPT_DIR / "m3-installed-player-session-smoke.py"
SPEC = importlib.util.spec_from_file_location("m3_installed_player_session_smoke", SMOKE_SCRIPT)
SMOKE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SMOKE)


class InstalledFixtureCleanupTests(unittest.TestCase):
    def test_unreaped_child_keeps_its_fixture_and_reports_the_process_id(self):
        with TemporaryDirectory(prefix="rs-fabric-m3-unreaped-fixture-") as temporary:
            root = Path(temporary)
            fixture = root / "cache" / "fixtures" / "unreaped-run"
            evidence = root / "evidence"
            evidence.mkdir()
            child = SimpleNamespace(pid=4321)

            def install_owned_fixture(_source, destination, *_args, **_kwargs):
                destination.mkdir(parents=True)
                (destination / SMOKE.FIXTURE_MARKER_NAME).write_text(
                    SMOKE.FIXTURE_MARKER_CONTENT,
                    encoding="ascii",
                )
                (destination / "server.properties").write_text(
                    "level-name=rs-fabric-m3-unreaped\n",
                    encoding="ascii",
                )

            def fail_after_spawn(*args):
                args[-1].append(child)
                raise RuntimeError("injected startup-marker failure")

            with (
                patch.object(SMOKE, "reserve_port", side_effect=(25565, 25566)),
                patch.object(SMOKE, "install_fixture", side_effect=install_owned_fixture),
                patch.object(SMOKE, "start_profile_runtime", side_effect=fail_after_spawn),
                patch.object(SMOKE, "terminate_and_reap", return_value=False) as reap,
                self.assertRaisesRegex(
                    TimeoutError,
                    r"runtime process-group cleanup did not complete for leader PIDs=\[4321\].*fixture retained",
                ),
            ):
                SMOKE.run_off_thread_inventory_fault_profile(
                    runtime=root / "runtime",
                    source=root / "server",
                    fixture=fixture,
                    evidence=evidence,
                    environment={},
                    frontend_jar=root / "frontend.jar",
                    inventory_probe_mod=root / "inventory-probe.jar",
                    run_id="unreaped-run",
                    gradle_log=root / "gradle.log",
                    cargo_log=root / "cargo.log",
                    keep_fixture=False,
                )

            reap.assert_called_once()
            self.assertTrue(fixture.exists(), "do not remove files while the runtime process group may still use them")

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

            real_sha256 = sha256_file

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
                patch.object(SMOKE, "sha256_file", side_effect=fail_properties_hash),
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

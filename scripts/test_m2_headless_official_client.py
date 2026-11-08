import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from types import SimpleNamespace
from unittest import mock


SCRIPT = Path(__file__).with_name("m2-headless-official-client.py")
SPEC = importlib.util.spec_from_file_location("m2_headless_official_client", SCRIPT)
runner = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(runner)


def persistent_temporary_directory():
    root = Path(__file__).resolve().parents[1] / ".headless-client-test-tmp"
    root.mkdir(exist_ok=True)
    return tempfile.TemporaryDirectory(dir=root)


def safe_environment(display=":42", temp_directory="/persistent/task-tmp"):
    return {
        "DISPLAY": display,
        "TMPDIR": temp_directory,
        "ALSOFT_DRIVERS": "null",
        "SDL_AUDIODRIVER": "dummy",
        "PATH": "/usr/bin",
    }


def safe_command(temp_directory="/persistent/task-tmp", native_directory="/persistent/native"):
    return [
        f"-Djava.io.tmpdir={temp_directory}",
        f"-Djna.tmpdir={temp_directory}",
        f"-Dorg.lwjgl.system.SharedLibraryExtractPath={native_directory}",
    ]


class ClientDisplayIsolationTests(unittest.TestCase):
    def test_client_options_skip_first_run_prompt_mute_audio_and_limit_rendering(self):
        with persistent_temporary_directory() as temporary_directory:
            game_directory = Path(temporary_directory) / "game"
            game_directory.mkdir()
            result = runner.initialize_client_game_directory(game_directory)

            options_path = game_directory / "options.txt"
            self.assertEqual(Path(result["path"]), options_path)
            self.assertEqual(result["sha256"], runner.sha256_file(options_path))
            self.assertEqual(
                options_path.read_text(encoding="ascii"),
                "onboardAccessibility:true\n"
                "soundCategory_master:0.0\n"
                "enableVsync:true\n"
                "maxFps:30\n",
            )
            self.assertEqual(options_path.stat().st_mode & 0o777, 0o600)

            with self.assertRaisesRegex(RuntimeError, "not empty"):
                runner.initialize_client_game_directory(game_directory)

    def test_pinned_java_client_environment_is_proven_isolated(self):
        process = SimpleNamespace(pid=os.getpid(), returncode=None, poll=lambda: None)
        java_path = Path(f"/proc/{os.getpid()}/exe").resolve(strict=True)
        environment = safe_environment()
        with (
            mock.patch.object(runner, "child_environment", return_value=environment),
            mock.patch.object(runner, "process_command_line", return_value=safe_command()),
        ):
            result = runner.assert_isolated_client_process(
                process,
                java_path,
                ":42",
                Path("/persistent/task-tmp"),
                Path("/persistent/native"),
            )
        self.assertTrue(result["javaExecutableVerified"])
        self.assertTrue(result["hostDisplayRoutesAbsent"])
        self.assertTrue(result["audioDisabled"])
        self.assertTrue(result["javaTempPathsVerified"])

    def test_client_launch_fails_closed_for_host_display_audio_or_tmp_routes(self):
        process = SimpleNamespace(pid=os.getpid(), returncode=None, poll=lambda: None)
        java_path = Path(f"/proc/{os.getpid()}/exe").resolve(strict=True)
        invalid_environments = (
            {**safe_environment(), "WAYLAND_DISPLAY": "wayland-0"},
            {**safe_environment(), "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus"},
            {**safe_environment(), "XDG_RUNTIME_DIR": "/run/user/1000"},
            {**safe_environment(), "XDG_ACTIVATION_TOKEN": "token"},
            {**safe_environment(), "SESSION_MANAGER": "local/host:@/tmp/.ICE-unix/12345"},
            {**safe_environment(), "DISPLAY": ":0"},
            {**safe_environment(), "ALSOFT_DRIVERS": "pulse"},
            {**safe_environment(), "SDL_AUDIODRIVER": "pipewire"},
            {**safe_environment(), "TMPDIR": "/tmp"},
        )
        for environment in invalid_environments:
            with self.subTest(environment=environment):
                with (
                    mock.patch.object(runner, "child_environment", return_value=environment),
                    mock.patch.object(runner, "process_command_line", return_value=safe_command()),
                ):
                    with self.assertRaises(RuntimeError):
                        runner.assert_isolated_client_process(
                            process,
                            java_path,
                            ":42",
                            Path("/persistent/task-tmp"),
                            Path("/persistent/native"),
                        )

    def test_client_environment_drops_injected_jvm_options(self):
        source = {
            **safe_environment(),
            "WAYLAND_DISPLAY": "wayland-0",
            "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus",
            "JAVA_TOOL_OPTIONS": "-Djava.io.tmpdir=/tmp",
            "_JAVA_OPTIONS": "-Djava.awt.headless=false",
            "JDK_JAVA_OPTIONS": "-Djavax.net.debug=all",
            "CLASSPATH": "/tmp/untrusted.jar",
        }
        environment = runner.isolated_client_environment(source, ":42", Path("/persistent/task-tmp"))
        self.assertEqual(environment["DISPLAY"], ":42")
        self.assertEqual(environment["TMPDIR"], "/persistent/task-tmp")
        for name in (
            "WAYLAND_DISPLAY",
            "DBUS_SESSION_BUS_ADDRESS",
            "JAVA_TOOL_OPTIONS",
            "_JAVA_OPTIONS",
            "JDK_JAVA_OPTIONS",
            "CLASSPATH",
        ):
            self.assertNotIn(name, environment)

    def test_private_xvfb_must_be_alive_before_client_launch(self):
        process = SimpleNamespace(pid=os.getpid(), returncode=0, poll=lambda: 0)
        with self.assertRaisesRegex(RuntimeError, "Xvfb process is not alive"):
            runner.assert_private_xvfb_process(":42", process)

    def test_system_tmp_detection_allows_internal_tmpdir_but_rejects_tmp_paths(self):
        self.assertFalse(
            runner.contains_system_tmp_path(
                "-Djava.io.tmpdir=/home/nico/dev/rs-fabric-cache/goal/tmp"
            )
        )
        self.assertTrue(runner.contains_system_tmp_path("-Djava.io.tmpdir=/tmp/client"))
        self.assertTrue(runner.contains_system_tmp_path("/opt/java:/tmp/library.jar"))


class ClientShutdownTests(unittest.TestCase):
    def test_process_group_cleanup_reaps_client_and_descendants(self):
        with persistent_temporary_directory() as temporary_directory:
            root = Path(temporary_directory)
            manifest = root / "process-groups.txt"
            manifest.touch()
            process = runner.spawn_registered_process_group(
                [sys.executable, "-c", "import time; time.sleep(60)"],
                manifest,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            self.assertTrue(runner.process_group_members(process.pid))
            runner.stop_client_process(process, timeout=2)
            self.assertEqual(runner.process_group_members(process.pid), [])
            self.assertIsNotNone(process.returncode)


if __name__ == "__main__":
    unittest.main()

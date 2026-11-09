import importlib.util
import errno
import os
from pathlib import Path
import shutil
import socket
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


def safe_environment(display=":42", temp_directory="/persistent/task-tmp", guard_path="/persistent/guard.so"):
    return {
        "DISPLAY": display,
        "TMPDIR": temp_directory,
        "ALSOFT_DRIVERS": "null",
        "SDL_AUDIODRIVER": "dummy",
        "LD_PRELOAD": guard_path,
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
        with persistent_temporary_directory() as temporary_directory:
            guard = Path(temporary_directory) / "guard.so"
            guard.write_bytes(b"verified test guard")
            environment = safe_environment(guard_path=str(guard))
            with (
                mock.patch.object(runner, "child_environment", return_value=environment),
                mock.patch.object(
                    runner, "process_mapped_libraries", return_value=f"{guard}\n"
                ),
                mock.patch.object(runner, "process_command_line", return_value=safe_command()),
            ):
                result = runner.assert_isolated_client_process(
                    process,
                    java_path,
                    ":42",
                    Path("/persistent/task-tmp"),
                    Path("/persistent/native"),
                    guard,
                )
        self.assertTrue(result["javaExecutableVerified"])
        self.assertTrue(result["hostDisplayRoutesAbsent"])
        self.assertTrue(result["audioDisabled"])
        self.assertTrue(result["javaTempPathsVerified"])
        self.assertTrue(result["loopbackEgressGuardVerified"])

    def test_client_launch_fails_closed_for_host_display_audio_or_tmp_routes(self):
        process = SimpleNamespace(pid=os.getpid(), returncode=None, poll=lambda: None)
        java_path = Path(f"/proc/{os.getpid()}/exe").resolve(strict=True)
        with persistent_temporary_directory() as temporary_directory:
            guard = Path(temporary_directory) / "guard.so"
            guard.write_bytes(b"verified test guard")
            invalid_environments = [
                {**safe_environment(guard_path=str(guard)), "WAYLAND_DISPLAY": "wayland-0"},
                {**safe_environment(guard_path=str(guard)), "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus"},
                {**safe_environment(guard_path=str(guard)), "XDG_RUNTIME_DIR": "/run/user/1000"},
                {**safe_environment(guard_path=str(guard)), "XDG_ACTIVATION_TOKEN": "token"},
                {**safe_environment(guard_path=str(guard)), "SESSION_MANAGER": "local/host:@/tmp/.ICE-unix/12345"},
                {**safe_environment(guard_path=str(guard)), "DISPLAY": ":0"},
                {**safe_environment(guard_path=str(guard)), "ALSOFT_DRIVERS": "pulse"},
                {**safe_environment(guard_path=str(guard)), "SDL_AUDIODRIVER": "pipewire"},
                {**safe_environment(guard_path=str(guard)), "TMPDIR": "/tmp"},
                {**safe_environment(guard_path=str(guard)), "HTTPS_PROXY": "http://127.0.0.1:8080"},
                {**safe_environment(guard_path=str(guard)), "LD_AUDIT": "/tmp/injected.so"},
                {**safe_environment(guard_path=str(guard)), "LD_LIBRARY_PATH": "/tmp/injected"},
            ]
            missing_guard = safe_environment(guard_path=str(guard))
            missing_guard.pop("LD_PRELOAD")
            invalid_environments.append(missing_guard)
            invalid_environments.append(
                {**safe_environment(guard_path=str(guard)), "LD_PRELOAD": "/another/guard.so"}
            )
            for environment in invalid_environments:
                with self.subTest(environment=environment):
                    with (
                        mock.patch.object(runner, "child_environment", return_value=environment),
                        mock.patch.object(runner, "process_mapped_libraries", return_value=f"{guard}\n"),
                        mock.patch.object(runner, "process_command_line", return_value=safe_command()),
                    ):
                        with self.assertRaises(RuntimeError):
                            runner.assert_isolated_client_process(
                                process,
                                java_path,
                                ":42",
                                Path("/persistent/task-tmp"),
                                Path("/persistent/native"),
                                guard,
                            )

    def test_client_environment_drops_injected_jvm_options(self):
        with persistent_temporary_directory() as temporary_directory:
            guard = Path(temporary_directory) / "guard.so"
            guard.write_bytes(b"verified test guard")
            source = {
                **safe_environment(),
                "WAYLAND_DISPLAY": "wayland-0",
                "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus",
                "JAVA_TOOL_OPTIONS": "-Djava.io.tmpdir=/tmp",
                "_JAVA_OPTIONS": "-Djava.awt.headless=false",
                "JDK_JAVA_OPTIONS": "-Djavax.net.debug=all",
                "CLASSPATH": "/tmp/untrusted.jar",
                "LD_AUDIT": "/tmp/audit.so",
                "LD_LIBRARY_PATH": "/tmp/untrusted",
                "HTTPS_PROXY": "http://127.0.0.1:8080",
                "http_proxy": "http://127.0.0.1:8080",
            }
            environment = runner.isolated_client_environment(
                source, ":42", Path("/persistent/task-tmp"), guard
            )
            self.assertEqual(environment["DISPLAY"], ":42")
            self.assertEqual(environment["TMPDIR"], "/persistent/task-tmp")
            self.assertEqual(environment["LD_PRELOAD"], str(guard))
            for name in (
                "WAYLAND_DISPLAY",
                "DBUS_SESSION_BUS_ADDRESS",
                "JAVA_TOOL_OPTIONS",
                "_JAVA_OPTIONS",
                "JDK_JAVA_OPTIONS",
                "CLASSPATH",
                "LD_AUDIT",
                "LD_LIBRARY_PATH",
                "HTTPS_PROXY",
                "http_proxy",
            ):
                self.assertNotIn(name, environment)

    @unittest.skipUnless(shutil.which("cc"), "a C compiler is required")
    def test_compiled_egress_guard_allows_loopback_and_blocks_remote_sockets(self):
        with persistent_temporary_directory() as temporary_directory:
            output_path = Path(temporary_directory) / "loopback-egress-guard.so"
            build = runner.compile_loopback_egress_guard(output_path)
            self.assertEqual(build["librarySha256"], runner.sha256_file(output_path))
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
                listener.bind(("127.0.0.1", 0))
                listener.listen(1)
                listener.settimeout(5)
                port = listener.getsockname()[1]
                script = (
                    "import errno, socket, sys\n"
                    "with socket.create_connection(('127.0.0.1', int(sys.argv[1])), timeout=3): pass\n"
                    "remote = socket.socket(socket.AF_INET, socket.SOCK_STREAM)\n"
                    "try:\n"
                    "    remote.connect(('1.1.1.1', 443))\n"
                    "    raise AssertionError('remote TCP connect was allowed')\n"
                    "except OSError as error:\n"
                    "    assert error.errno == errno.EACCES, error\n"
                    "try:\n"
                    "    socket.create_connection(('authserver.mojang.com', 443), timeout=3)\n"
                    "    raise AssertionError('external hostname resolution was allowed')\n"
                    "except socket.gaierror:\n"
                    "    pass\n"
                    "dns = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)\n"
                    "try:\n"
                    "    dns.sendto(b'x', ('8.8.8.8', 53))\n"
                    "    raise AssertionError('external DNS send was allowed')\n"
                    "except OSError as error:\n"
                    "    assert error.errno == errno.EACCES, error\n"
                    "try:\n"
                    "    socket.socket(socket.AF_INET, socket.SOCK_RAW, socket.IPPROTO_ICMP)\n"
                    "    raise AssertionError('raw socket was allowed')\n"
                    "except OSError as error:\n"
                    "    assert error.errno == errno.EACCES, error\n"
                )
                environment = {
                    "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
                    "LD_PRELOAD": str(output_path),
                    "ALSOFT_DRIVERS": "null",
                    "SDL_AUDIODRIVER": "dummy",
                }
                child = subprocess.Popen(
                    [sys.executable, "-c", script, str(port)],
                    env=environment,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                connection, _address = listener.accept()
                connection.close()
                stdout, stderr = child.communicate(timeout=10)
                self.assertEqual(child.returncode, 0, f"stdout={stdout}\nstderr={stderr}")
                self.assertIn("M2_LOOPBACK_EGRESS_GUARD_ACTIVE pid=", stderr)
                self.assertIn("version=1", stderr)
                blocked_events = [
                    line for line in stderr.splitlines()
                    if "M2_LOOPBACK_EGRESS_GUARD_BLOCKED " in line
                ]
                self.assertEqual(len(blocked_events), 4)
                self.assertTrue(all(f"pid={child.pid} " in line for line in blocked_events))
                self.assertIn("operation=connect", stderr)
                self.assertIn("destination=1.1.1.1 port=443", stderr)
                self.assertIn("operation=resolve", stderr)
                self.assertIn("reason=dns-disabled", stderr)
                self.assertIn("operation=sendto", stderr)
                self.assertIn("destination=8.8.8.8 port=53", stderr)
                self.assertIn("operation=socket", stderr)

    def test_egress_guard_event_parser_correlates_active_marker_to_process_id(self):
        with persistent_temporary_directory() as temporary_directory:
            log_path = Path(temporary_directory) / "process.log"
            log_path.write_text(
                "M2_LOOPBACK_EGRESS_GUARD_ACTIVE pid=321 version=1\n"
                "M2_LOOPBACK_EGRESS_GUARD_ACTIVE pid=654 version=1\n"
                "M2_LOOPBACK_EGRESS_GUARD_BLOCKED pid=654 operation=resolve family=0 "
                "destination=hostname port=0 reason=dns-disabled\n"
                "M2_LOOPBACK_EGRESS_GUARD_BLOCKED pid=321 operation=connect family=2 "
                "destination=1.1.1.1 port=443 reason=non-loopback\n"
                "M2_LOOPBACK_EGRESS_GUARD_BLOCKED operation=sendto family=2 "
                "destination=8.8.8.8 port=53 reason=dns-disabled\n",
                encoding="ascii",
            )
            events = runner.loopback_egress_guard_events(log_path)
        self.assertEqual(events["activeMarkerCount"], 2)
        self.assertEqual(events["activeProcessIds"], [321, 654])
        self.assertEqual(events["blockedAttemptCount"], 2)
        self.assertEqual(events["blockedAttemptProcessIds"], [321, 654])
        self.assertEqual(events["blockedAttemptCountsByPid"], {"321": 1, "654": 1})
        self.assertEqual(events["unattributedBlockedAttemptCount"], 1)
        self.assertTrue(
            any("destination=1.1.1.1 port=443" in event for event in events["blockedAttempts"])
        )
        self.assertEqual(
            runner.blocked_guard_events_for_process(events, 321),
            [
                "M2_LOOPBACK_EGRESS_GUARD_BLOCKED pid=321 operation=connect family=2 "
                "destination=1.1.1.1 port=443 reason=non-loopback"
            ],
        )
        self.assertEqual(runner.blocked_guard_events_for_process(events, 987), [])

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

#!/usr/bin/env python3
"""Unit coverage for M2's isolated real-client display and fresh log evidence."""

import importlib.util
from pathlib import Path
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock

from prism_test_isolation import private_display_environment


SCRIPT = Path(__file__).with_name("m2-real-client-smoke.py")
SPEC = importlib.util.spec_from_file_location("m2_real_client_smoke", SCRIPT)
client = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(client)

M1_SCRIPT = Path(__file__).with_name("m1-official-client-smoke.py")
M1_SPEC = importlib.util.spec_from_file_location("m1_official_client_smoke", M1_SCRIPT)
m1_client = importlib.util.module_from_spec(M1_SPEC)
M1_SPEC.loader.exec_module(m1_client)


class RealClientIsolationTest(unittest.TestCase):
    def test_flatpak_host_process_has_no_desktop_display_or_activation_route(self):
        source = {
            "DISPLAY": ":0",
            "XAUTHORITY": "/home/user/.Xauthority",
            "WAYLAND_DISPLAY": "wayland-0",
            "WAYLAND_SOCKET": "42",
            "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus",
            "DBUS_STARTER_ADDRESS": "unix:path=/run/user/1000/bus",
            "DBUS_STARTER_BUS_TYPE": "session",
            "DESKTOP_STARTUP_ID": "desktop-startup-token",
            "XDG_ACTIVATION_TOKEN": "activation-token",
            "PATH": "/bin",
        }

        environment = client.private_flatpak_launcher_environment(
            source, Path("/persistent/tmp")
        )

        self.assertEqual(":0", source["DISPLAY"])
        self.assertEqual("/home/user/.Xauthority", source["XAUTHORITY"])
        self.assertEqual("/persistent/tmp", environment["TMPDIR"])
        for name in (
            "DISPLAY",
            "XAUTHORITY",
            "WAYLAND_DISPLAY",
            "WAYLAND_SOCKET",
            "DBUS_SESSION_BUS_ADDRESS",
            "DBUS_STARTER_ADDRESS",
            "DBUS_STARTER_BUS_TYPE",
            "DESKTOP_STARTUP_ID",
            "XDG_ACTIVATION_TOKEN",
        ):
            self.assertNotIn(name, environment)

    def test_displayfd_parser_accepts_one_bounded_numeric_line(self):
        self.assertEqual(99, client.parse_display_number(b"99\n"))
        self.assertEqual(0, client.parse_display_number(b"0\n"))

    def test_displayfd_parser_rejects_malformed_values(self):
        for value in (b"", b"9", b"9\n10\n", b"-1\n", b"65536\n", b"x\n"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                client.parse_display_number(value)

    def test_private_launcher_environment_does_not_reuse_user_display_credentials(self):
        source = {
            "DISPLAY": ":0",
            "XAUTHORITY": "/home/user/.Xauthority",
            "WAYLAND_DISPLAY": "wayland-0",
            "WAYLAND_SOCKET": "42",
            "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus",
            "DBUS_STARTER_ADDRESS": "unix:path=/run/user/1000/bus",
            "DBUS_STARTER_BUS_TYPE": "session",
            "DESKTOP_STARTUP_ID": "desktop-startup-token",
            "XDG_ACTIVATION_TOKEN": "activation-token",
            "XDG_SESSION_TYPE": "wayland",
            "QT_QPA_PLATFORM": "wayland",
            "GDK_BACKEND": "wayland",
            "SDL_VIDEODRIVER": "wayland",
            "PATH": "/bin",
        }
        environment = private_display_environment(source, ":99", Path("/persistent/tmp"))

        self.assertEqual(":0", source["DISPLAY"])
        self.assertEqual("/home/user/.Xauthority", source["XAUTHORITY"])
        self.assertEqual("wayland-0", source["WAYLAND_DISPLAY"])
        self.assertEqual("wayland", source["XDG_SESSION_TYPE"])
        self.assertEqual(":99", environment["DISPLAY"])
        self.assertEqual("/persistent/tmp", environment["TMPDIR"])
        self.assertEqual("x11", environment["XDG_SESSION_TYPE"])
        self.assertEqual("xcb", environment["QT_QPA_PLATFORM"])
        self.assertEqual("x11", environment["GDK_BACKEND"])
        self.assertEqual("x11", environment["SDL_VIDEODRIVER"])
        self.assertEqual("dummy", environment["SDL_AUDIODRIVER"])
        self.assertEqual("null", environment["ALSOFT_DRIVERS"])
        self.assertNotIn("XAUTHORITY", environment)
        self.assertNotIn("WAYLAND_DISPLAY", environment)
        self.assertNotIn("WAYLAND_SOCKET", environment)
        self.assertNotIn("DBUS_SESSION_BUS_ADDRESS", environment)
        self.assertNotIn("DBUS_STARTER_ADDRESS", environment)
        self.assertNotIn("DBUS_STARTER_BUS_TYPE", environment)
        self.assertNotIn("DESKTOP_STARTUP_ID", environment)
        self.assertNotIn("XDG_ACTIVATION_TOKEN", environment)

    def test_flatpak_command_uses_a_private_host_dbus_session(self):
        command = ["flatpak", "run", "--no-session-bus", "org.example.App"]
        self.assertEqual(
            ["dbus-run-session", "--", *command],
            client.private_dbus_session_command(command),
        )
        with self.assertRaises(ValueError):
            client.private_dbus_session_command([])

    def test_private_flatpak_display_forbids_wayland_and_forces_x11_backends(self):
        self.assertEqual(
            (
                "--nosocket=x11",
                "--nosocket=fallback-x11",
                "--nosocket=wayland",
                "--nosocket=pulseaudio",
                "--no-session-bus",
                "--no-documents-portal",
                "--no-a11y-bus",
                "--unset-env=WAYLAND_DISPLAY",
                "--unset-env=WAYLAND_SOCKET",
                "--unset-env=DISPLAY",
                "--unset-env=XAUTHORITY",
                "--unset-env=DBUS_SESSION_BUS_ADDRESS",
                "--unset-env=DBUS_STARTER_ADDRESS",
                "--unset-env=DBUS_STARTER_BUS_TYPE",
                "--unset-env=DESKTOP_STARTUP_ID",
                "--unset-env=XDG_ACTIVATION_TOKEN",
                "--env=XDG_SESSION_TYPE=x11",
                "--env=QT_QPA_PLATFORM=xcb",
                "--env=GDK_BACKEND=x11",
                "--env=SDL_VIDEODRIVER=x11",
                "--env=SDL_AUDIODRIVER=dummy",
                "--env=ALSOFT_DRIVERS=null",
            ),
            client.private_display_flatpak_arguments("127.0.0.1:10"),
        )
        for display in ("", ":99", "localhost:10", "127.0.0.1:", "127.0.0.1:65536", "127.0.0.1:10;--env=DISPLAY=:0"):
            with self.subTest(display=display), self.assertRaises(ValueError):
                client.private_display_flatpak_arguments(display)

    def test_private_x11_proxy_forwards_only_to_the_private_socket_on_loopback(self):
        with tempfile.TemporaryDirectory() as directory:
            socket_path = Path(directory) / "xvfb-socket"
            private_server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            private_server.bind(str(socket_path))
            private_server.listen(1)
            received = []

            def serve_one_request():
                connection, _address = private_server.accept()
                with connection:
                    received.append(connection.recv(4))
                    connection.sendall(b"ACK!")

            server_thread = threading.Thread(target=serve_one_request, daemon=True)
            server_thread.start()
            proxy = None
            proxy_thread = None
            try:
                proxy, proxy_thread, display = client.start_private_x11_tcp_proxy(
                    ":99", socket_path=socket_path
                )
                self.assertEqual("127.0.0.1", proxy.server_address[0])
                host, display_number = display.rsplit(":", 1)
                with socket.create_connection((host, 6000 + int(display_number)), timeout=3) as connection:
                    connection.sendall(b"PING")
                    self.assertEqual(b"ACK!", connection.recv(4))
                self.assertEqual([b"PING"], received)
                self.assertEqual("127.0.0.1", host)
            finally:
                if proxy is not None:
                    client.stop_private_x11_tcp_proxy(proxy, proxy_thread)
                private_server.close()
                server_thread.join(timeout=3)

    def test_prism_launch_denies_host_x11_and_uses_loopback_private_display(self):
        command = client.prism_launch_command(
            "flatpak",
            "org.prismlauncher.PrismLauncher",
            (
                Path("/persistent/prism-data-isolated"),
                Path("/persistent/tmp"),
            ),
            Path("/persistent/prism-data-isolated"),
            "rs-fabric-m1-client",
            "127.0.0.1",
            25565,
            "TestPlayer",
            display="127.0.0.1:10",
            temp_directory=Path("/persistent/tmp"),
            read_only_filesystem_paths=(
                Path("/persistent/jdk17"),
                Path("/persistent/prism/assets"),
                Path("/persistent/prism/libraries"),
            ),
        )

        self.assertIn("--launch", command)
        self.assertIn("rs-fabric-m1-client", command)
        self.assertNotIn("--show-window", command)
        self.assertIn("--filesystem=/persistent/jdk17:ro", command)
        self.assertIn("--filesystem=/persistent/prism/assets:ro", command)
        self.assertIn("--filesystem=/persistent/prism/libraries:ro", command)
        self.assertNotIn("--filesystem=/persistent/prism", command)
        self.assertIn("--filesystem=/persistent/prism-data-isolated", command)
        self.assertIn("--nosocket=x11", command)
        self.assertIn("--nosocket=fallback-x11", command)
        self.assertIn("--command=env", command)
        self.assertIn("DISPLAY=127.0.0.1:10", command)
        self.assertIn("TMPDIR=/persistent/tmp", command)
        self.assertIn("prismlauncher", command)
        self.assertEqual(["dbus-run-session", "--"], command[:2])
        self.assertEqual(
            "/persistent/prism-data-isolated", command[command.index("--dir") + 1]
        )

    def test_prism_data_root_copies_user_data_and_shares_only_read_only_game_assets(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "user-prism"
            source.mkdir()
            accounts = source / "accounts.json"
            accounts.write_text("{\"token\":\"private\"}\n", encoding="utf-8")
            (source / "instances").mkdir()
            instance = source / "instances" / "marked-instance"
            (instance / "minecraft" / "logs").mkdir(parents=True)
            (instance / "minecraft" / "saves" / "private-world").mkdir(parents=True)
            (instance / "instance.cfg").write_text("instance settings", encoding="utf-8")
            (instance / "minecraft" / "logs" / "latest.log").write_text(
                "old user log", encoding="utf-8"
            )
            (instance / "minecraft" / "saves" / "private-world" / "level.dat").write_text(
                "world data", encoding="utf-8"
            )
            (source / "assets").mkdir()
            (source / "libraries").mkdir()
            (source / "cache").mkdir()
            (source / "cache" / "cache.db").write_text("private cache", encoding="utf-8")
            (source / "prismlauncher.cfg").write_text("user settings", encoding="utf-8")
            (source / "logs").mkdir()
            (source / "logs" / "PrismLauncher-old.log").write_text(
                "old user launcher log", encoding="utf-8"
            )
            isolated = client.prepare_prism_ipc_isolated_data_root(
                source, root / "private-prism-data", private_instances=("marked-instance",)
            )

            self.assertTrue((isolated / "accounts.json").is_file())
            self.assertFalse((isolated / "accounts.json").is_symlink())
            self.assertEqual(0o700, isolated.stat().st_mode & 0o777)
            self.assertEqual(accounts.read_bytes(), (isolated / "accounts.json").read_bytes())
            (isolated / "accounts.json").write_text("changed", encoding="utf-8")
            self.assertIn(b"private", accounts.read_bytes())
            self.assertFalse((isolated / "instances").is_symlink())
            self.assertFalse((isolated / "instances" / "marked-instance").is_symlink())
            self.assertTrue((isolated / "instances" / "marked-instance" / "instance.cfg").is_file())
            self.assertFalse(
                (isolated / "instances" / "marked-instance" / "minecraft" / "logs").exists()
            )
            self.assertFalse(
                (isolated / "instances" / "marked-instance" / "minecraft" / "saves").exists()
            )
            self.assertEqual(source / "assets", (isolated / "assets").resolve())
            self.assertEqual(source / "libraries", (isolated / "libraries").resolve())
            self.assertTrue((isolated / "assets").is_symlink())
            self.assertTrue((isolated / "libraries").is_symlink())
            self.assertFalse((isolated / "cache").is_symlink())
            self.assertEqual("private cache", (isolated / "cache" / "cache.db").read_text())
            private_launcher_log = isolated / "logs" / "PrismLauncher-old.log"
            self.assertEqual("old user launcher log", private_launcher_log.read_text())
            private_launcher_log.write_text("changed private log", encoding="utf-8")
            self.assertEqual(
                "old user launcher log",
                (source / "logs" / "PrismLauncher-old.log").read_text(encoding="utf-8"),
            )
            self.assertEqual(
                (source / "assets", source / "libraries"),
                client.prism_shared_read_only_data_paths(source),
            )
            self.assertEqual(
                "user settings", (isolated / "prismlauncher.cfg").read_text(encoding="utf-8")
            )
            self.assertFalse((isolated / "prismlauncher.cfg").is_symlink())
            with self.assertRaisesRegex(FileExistsError, "refusing to reuse"):
                client.prepare_prism_ipc_isolated_data_root(source, isolated)

    def test_prism_data_root_rejects_symlinked_credentials_settings_and_instance_content(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            outside = root / "outside-accounts.json"
            outside.write_text('{"access_token":"private"}\n', encoding="utf-8")
            source = root / "user-prism"
            source.mkdir()
            (source / "accounts.json").symlink_to(outside)
            (source / "instances").mkdir()
            with self.assertRaisesRegex(RuntimeError, "requires accounts.json"):
                client.prepare_prism_ipc_isolated_data_root(source, root / "private-accounts")
            self.assertFalse((root / "private-accounts").exists())

            (source / "accounts.json").unlink()
            (source / "accounts.json").write_text("{}\n", encoding="utf-8")
            (source / "prismlauncher.cfg").symlink_to(outside)
            with self.assertRaisesRegex(RuntimeError, "settings through a symlink"):
                client.prepare_prism_ipc_isolated_data_root(source, root / "private-settings")
            self.assertFalse((root / "private-settings").exists())

            (source / "prismlauncher.cfg").unlink()
            instance = source / "instances" / "marked-instance"
            instance.mkdir()
            (instance / "instance.cfg").symlink_to(outside)
            with self.assertRaisesRegex(RuntimeError, "containing a symlink"):
                client.prepare_prism_ipc_isolated_data_root(
                    source,
                    root / "private-instance",
                    private_instances=("marked-instance",),
                )
            self.assertFalse((root / "private-instance").exists())

    def test_shared_prism_data_rejects_external_root_symlinks(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "user-prism"
            source.mkdir()
            outside = root / "outside-assets"
            outside.mkdir()
            (source / "assets").symlink_to(outside, target_is_directory=True)

            with self.assertRaisesRegex(RuntimeError, "share Prism data through a symlink"):
                client.prism_shared_read_only_data_paths(source)

    def test_prism_data_root_creation_rejects_shared_data_symlinks(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "user-prism"
            source.mkdir()
            (source / "accounts.json").write_text("{}\n", encoding="utf-8")
            (source / "instances").mkdir()
            outside = root / "outside-shared-data"
            outside.mkdir()

            for name in ("assets", "libraries"):
                with self.subTest(name=name):
                    (source / name).symlink_to(outside, target_is_directory=True)
                    isolated = root / f"private-{name}"
                    with self.assertRaisesRegex(RuntimeError, "share Prism data through a symlink"):
                        client.prepare_prism_ipc_isolated_data_root(source, isolated)
                    self.assertFalse(isolated.exists())
                    (source / name).unlink()

    def test_prism_data_root_rejects_a_symlinked_instance_root(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "user-prism"
            source.mkdir()
            (source / "accounts.json").write_text("{}\n", encoding="utf-8")
            outside_instances = root / "outside-instances"
            outside_instances.mkdir()
            (source / "instances").symlink_to(outside_instances, target_is_directory=True)

            with self.assertRaisesRegex(RuntimeError, "accounts.json and instances"):
                client.prepare_prism_ipc_isolated_data_root(source, root / "private")
            self.assertFalse((root / "private").exists())

    def test_private_prism_runtime_path_requires_owned_mode_0700_tmpfs(self):
        with tempfile.TemporaryDirectory() as directory:
            runtime = Path(directory)
            runtime.chmod(0o700)
            mountinfo = f"42 1 0:1 / {runtime} rw - tmpfs tmpfs rw\n"

            isolated = client.private_prism_runtime_path(
                "rs-fabric-test-prism",
                runtime_directory=runtime,
                mountinfo=mountinfo,
            )

            self.assertEqual(runtime / "rs-fabric-test-prism", isolated)
            with self.assertRaisesRegex(RuntimeError, "volatile tmpfs"):
                client.private_prism_runtime_path(
                    "rs-fabric-test-prism",
                    runtime_directory=runtime,
                    mountinfo=f"42 1 0:1 / {runtime} rw - ext4 /dev/test rw\n",
                )

    def test_sigterm_unwinds_python_finally_blocks(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "cleaned"
            ready = Path(directory) / "ready"
            helper_path = Path(__file__).with_name("prism_test_isolation.py").parent
            code = (
                "import pathlib,sys,time;"
                f"sys.path.insert(0, {str(helper_path)!r});"
                "from prism_test_isolation import sigterm_as_keyboard_interrupt\n"
                "try:\n"
                "  with sigterm_as_keyboard_interrupt():\n"
                "    try:\n"
                f"      pathlib.Path({str(ready)!r}).write_text('ready')\n"
                "      time.sleep(30)\n"
                "    finally:\n"
                f"      pathlib.Path({str(marker)!r}).write_text('cleaned')\n"
                "except KeyboardInterrupt:\n"
                "  pass\n"
            )
            process = subprocess.Popen([sys.executable, "-c", code])
            try:
                deadline = time.monotonic() + 5
                while not ready.exists() and process.poll() is None and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertTrue(ready.is_file(), "SIGTERM test child did not enter its handler scope")
                process.send_signal(signal.SIGTERM)
                self.assertEqual(0, process.wait(timeout=5))
                self.assertEqual("cleaned", marker.read_text(encoding="utf-8"))
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait(timeout=5)

    def assert_terminal_signal_during_cleanup_does_not_skip_later_steps(self, signum):
        with tempfile.TemporaryDirectory() as directory:
            cleanup_started = Path(directory) / "cleanup-started"
            cleanup_completed = Path(directory) / "cleanup-completed"
            helper_path = Path(__file__).with_name("prism_test_isolation.py").parent
            code = (
                "import pathlib,sys,time;"
                f"sys.path.insert(0, {str(helper_path)!r});"
                "from prism_test_isolation import ignore_terminal_interrupts_during_cleanup,sigterm_as_keyboard_interrupt\n"
                "try:\n"
                "  with sigterm_as_keyboard_interrupt():\n"
                "    try:\n"
                "      raise RuntimeError('start cleanup')\n"
                "    finally:\n"
                "      ignore_terminal_interrupts_during_cleanup()\n"
                f"      pathlib.Path({str(cleanup_started)!r}).write_text('started')\n"
                "      time.sleep(0.5)\n"
                f"      pathlib.Path({str(cleanup_completed)!r}).write_text('completed')\n"
                "except RuntimeError:\n"
                "  pass\n"
            )
            process = subprocess.Popen([sys.executable, "-c", code])
            try:
                deadline = time.monotonic() + 5
                while (
                    not cleanup_started.exists()
                    and process.poll() is None
                    and time.monotonic() < deadline
                ):
                    time.sleep(0.01)
                signal_name = signal.Signals(signum).name
                self.assertTrue(
                    cleanup_started.is_file(),
                    f"{signal_name} test child did not enter cleanup",
                )
                process.send_signal(signum)
                self.assertEqual(0, process.wait(timeout=5))
                self.assertEqual("completed", cleanup_completed.read_text(encoding="utf-8"))
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait(timeout=5)

    def test_sigterm_during_cleanup_does_not_skip_later_cleanup_steps(self):
        self.assert_terminal_signal_during_cleanup_does_not_skip_later_steps(signal.SIGTERM)

    def test_sigint_during_cleanup_does_not_skip_later_cleanup_steps(self):
        self.assert_terminal_signal_during_cleanup_does_not_skip_later_steps(signal.SIGINT)

    def test_prism_data_root_cleanup_requires_its_generated_marker(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "user-prism"
            source.mkdir()
            (source / "accounts.json").write_text("{}\n", encoding="utf-8")
            (source / "instances").mkdir()
            isolated = client.prepare_prism_ipc_isolated_data_root(source, root / "private")

            client.remove_prism_ipc_isolated_data_root(isolated)
            self.assertFalse(isolated.exists())

            unrelated = root / "unrelated"
            unrelated.mkdir()
            (unrelated / "keep.txt").write_text("user data", encoding="utf-8")
            with self.assertRaisesRegex(RuntimeError, "unmarked Prism IPC isolation root"):
                client.remove_prism_ipc_isolated_data_root(unrelated)
            self.assertEqual("user data", (unrelated / "keep.txt").read_text(encoding="utf-8"))

    def test_old_client_connection_log_does_not_count_as_current_attempt(self):
        with tempfile.TemporaryDirectory() as directory:
            log_path = Path(directory) / "latest.log"
            log_path.write_text("Connecting to 127.0.0.1, 25565\n", encoding="utf-8")
            checkpoint = client.log_checkpoint(log_path)

            with self.assertRaisesRegex(TimeoutError, "did not log its target loopback connection"):
                client.wait_for_connection_log(log_path, "127.0.0.1", 25565, 0.01, checkpoint)

    def test_external_runtime_marker_wait_requires_the_exact_line_prefix(self):
        with tempfile.TemporaryDirectory() as directory:
            log_path = Path(directory) / "runtime.log"
            log_path.write_text(
                "prefix RS_FABRIC_M3_RUST_PLAYER_BOUND\n"
                "RS_FABRIC_M3_RUST_PLAYER_BOUND generation=1 players=1\n",
                encoding="utf-8",
            )

            self.assertEqual(
                "RS_FABRIC_M3_RUST_PLAYER_BOUND",
                client.wait_for_runtime_log_marker(
                    log_path, "RS_FABRIC_M3_RUST_PLAYER_BOUND", 0.1
                ),
            )

            with self.assertRaisesRegex(TimeoutError, "did not emit"):
                client.wait_for_runtime_log_marker(
                    log_path, "RS_FABRIC_M3_RUST_PLAYER_CLOSED", 0.01
                )

    def test_external_runtime_marker_wait_fails_immediately_when_watched_runtime_exits(self):
        with tempfile.TemporaryDirectory() as directory:
            log_path = Path(directory) / "runtime.log"
            runtime_process = mock.Mock()
            runtime_process.poll.return_value = 1

            with self.assertRaisesRegex(RuntimeError, "runtime exited with 1 before emitting"):
                client.wait_for_runtime_log_marker(
                    log_path,
                    "RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE",
                    10,
                    runtime_process,
                )
            runtime_process.poll.assert_called_once_with()

    def test_external_runtime_marker_rejects_ambiguous_prefixes(self):
        with tempfile.TemporaryDirectory() as directory:
            log_path = Path(directory) / "runtime.log"
            with self.assertRaisesRegex(ValueError, "single-line prefix"):
                client.wait_for_runtime_log_marker(log_path, "\n", 0.01)

    def test_supervised_runtime_exit_wait_requires_exact_expected_status(self):
        runtime_process = mock.Mock()
        runtime_process.poll.return_value = 84

        self.assertEqual(84, client.wait_for_runtime_exit(runtime_process, 84, 1.0))
        runtime_process.poll.assert_called_once_with()

        wrong_status = mock.Mock()
        wrong_status.poll.return_value = 0
        with self.assertRaisesRegex(RuntimeError, "exited with 0, expected 84"):
            client.wait_for_runtime_exit(wrong_status, 84, 1.0)

    def test_supervised_runtime_exit_wait_rejects_invalid_or_missing_supervisor(self):
        with self.assertRaisesRegex(ValueError, "supervised M3 runtime process"):
            client.wait_for_runtime_exit(None, 84, 1.0)
        with self.assertRaisesRegex(ValueError, "between 0 and 255"):
            client.wait_for_runtime_exit(mock.Mock(), 256, 1.0)

    def test_supervised_runtime_exit_wait_times_out_without_stopping_runtime(self):
        runtime_process = mock.Mock()
        runtime_process.poll.return_value = None
        with mock.patch.object(client.time, "monotonic", side_effect=(0.0, 2.0)), mock.patch.object(
            client.time, "sleep"
        ):
            with self.assertRaisesRegex(TimeoutError, "did not exit with 84"):
                client.wait_for_runtime_exit(runtime_process, 84, 1.0)

    def test_minecraft_target_attack_clicks_center_and_releases_left_button(self):
        commands = []

        def run(command, **kwargs):
            commands.append(command)
            if command[1] == "getwindowgeometry":
                return subprocess.CompletedProcess(
                    command, 0, stdout="WINDOW=42\nX=10\nY=20\nWIDTH=801\nHEIGHT=601\n"
                )
            return subprocess.CompletedProcess(command, 0, stdout="")

        with mock.patch.object(client.subprocess, "run", side_effect=run), mock.patch.object(
            client.time, "sleep"
        ) as sleep:
            action = client.break_target_block_with_minecraft_window(":99", "42", 1.0)

        self.assertEqual(
            {
                "performed": True,
                "button": "left",
                "target": "window-center",
                "holdSeconds": 1.0,
            },
            action,
        )
        self.assertIn(
            ["xdotool", "mousemove", "--sync", "--window", "42", "400", "300"],
            commands,
        )
        self.assertEqual("mousedown", commands[-2][1])
        self.assertEqual("mouseup", commands[-1][1])
        sleep.assert_called_once_with(1.0)

    def test_minecraft_target_attack_releases_button_if_hold_wait_fails(self):
        commands = []

        def run(command, **kwargs):
            commands.append(command)
            if command[1] == "getwindowgeometry":
                return subprocess.CompletedProcess(
                    command, 0, stdout="WIDTH=800\nHEIGHT=600\n"
                )
            return subprocess.CompletedProcess(command, 0, stdout="")

        with mock.patch.object(client.subprocess, "run", side_effect=run), mock.patch.object(
            client.time, "sleep", side_effect=RuntimeError("interrupted")
        ):
            with self.assertRaisesRegex(RuntimeError, "interrupted"):
                client.break_target_block_with_minecraft_window(":99", "42", 1.0)

        self.assertEqual("mouseup", commands[-1][1])

    def test_minecraft_target_attack_rejects_invalid_window_dimensions_or_duration(self):
        with self.assertRaisesRegex(ValueError, "between 0.1 and 5 seconds"):
            client.break_target_block_with_minecraft_window(":99", "42", 0.01)

        with mock.patch.object(
            client.subprocess,
            "run",
            return_value=subprocess.CompletedProcess(
                ["xdotool"], 0, stdout="WIDTH=20\nHEIGHT=600\n"
            ),
        ):
            with self.assertRaisesRegex(RuntimeError, "invalid dimensions"):
                client.break_target_block_with_minecraft_window(":99", "42", 1.0)

    def test_launcher_cleanup_reaps_descendants_after_launcher_exit(self):
        sleeper = "import time; time.sleep(30)"
        parent = (
            "import subprocess,sys,time; "
            f"subprocess.Popen([sys.executable, '-c', {sleeper!r}]); "
            "time.sleep(0.2)"
        )
        process = subprocess.Popen(
            [sys.executable, "-c", parent],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
        )
        process_group_id = process.pid
        try:
            self.assertEqual(0, process.wait(timeout=10))
            self.assertTrue(client.process_group_members(process_group_id))
            client.stop_launcher_process_group(process, timeout=1)
            self.assertEqual([], client.process_group_members(process_group_id))
        finally:
            if client.process_group_members(process_group_id):
                client.stop_launcher_process_group(process, timeout=1)


class PrismInstanceSettingsTest(unittest.TestCase):
    def test_only_general_java_path_selects_the_runtime(self):
        settings = m1_client.parse_instance_general_settings(
            """
            [General]
            OverrideJavaLocation=true
            JavaPath=/home/nico/dev/rs-fabric-cache/toolchains/jdk-17/bin/java
            JavaVersion=17.0.15

            [UI]
            JavaPath=/run/media/nico/d/obsolete/jdk-17/bin/java
            """
        )

        self.assertEqual("true", settings["OverrideJavaLocation"])
        self.assertEqual(
            "/home/nico/dev/rs-fabric-cache/toolchains/jdk-17/bin/java",
            settings["JavaPath"],
        )

    def test_duplicate_general_section_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "multiple \\[General\\] sections"):
            m1_client.parse_instance_general_settings(
                "[General]\nJavaPath=/one\n[UI]\n[General]\nJavaPath=/two\n"
            )

    def test_duplicate_general_key_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "repeats 'JavaPath'"):
            m1_client.parse_instance_general_settings(
                "[General]\nJavaPath=/one\nJavaPath=/two\n"
            )


if __name__ == "__main__":
    unittest.main()

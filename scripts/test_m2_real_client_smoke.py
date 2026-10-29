#!/usr/bin/env python3
"""Unit coverage for M2's isolated real-client display and fresh log evidence."""

import importlib.util
import json
import os
from pathlib import Path
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import textwrap
import unittest
from unittest import mock


SCRIPT = Path(__file__).with_name("m2-real-client-smoke.py")
SPEC = importlib.util.spec_from_file_location("m2_real_client_smoke", SCRIPT)
client = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(client)

M1_SCRIPT = Path(__file__).with_name("m1-official-client-smoke.py")
M1_SPEC = importlib.util.spec_from_file_location("m1_official_client_smoke", M1_SCRIPT)
m1_client = importlib.util.module_from_spec(M1_SPEC)
M1_SPEC.loader.exec_module(m1_client)


class RealClientIsolationTest(unittest.TestCase):
    def test_prism_ui_is_offscreen_and_minecraft_uses_private_x11(self):
        command = client.prism_launch_command(
            "flatpak",
            "org.prismlauncher.PrismLauncher",
            Path("/jdk17"),
            Path("/prism"),
            Path("/run/user/1000/rs-fabric-prism-test"),
            "127.0.0.1:99",
            Path("/persistent/tmp"),
            "test-instance",
            "127.0.0.1",
            25565,
            "Tester",
            pulse_sink="rsfabric_silent_test",
            xauthority_path=Path("/run/user/1000/rs-fabric-prism-test/private.xauthority"),
            host_desktop_paths=(
                Path("/home/user/.Xauthority"),
                Path("/run/user/1000/at-spi/bus"),
                Path("/run/user/1000/bus"),
                Path("/run/user/1000/wayland-0"),
                Path("/tmp/.X11-unix/X0"),
            ),
        )

        self.assertEqual(
            [
                "flatpak",
                "run",
                "--no-session-bus",
                "--nosocket=session-bus",
                "--no-a11y-bus",
                "--nosocket=wayland",
                "--nosocket=x11",
                "--nosocket=fallback-x11",
                "--unset-env=DISPLAY",
                "--unset-env=WAYLAND_DISPLAY",
                "--unset-env=WAYLAND_SOCKET",
                "--unset-env=XDG_SESSION_TYPE",
                "--unset-env=XAUTHORITY",
                "--unset-env=XDG_ACTIVATION_TOKEN",
                "--unset-env=DESKTOP_STARTUP_ID",
                "--unset-env=GIO_LAUNCHED_DESKTOP_FILE",
                "--unset-env=GIO_LAUNCHED_DESKTOP_FILE_PID",
                "--unset-env=DBUS_SESSION_BUS_ADDRESS",
                "--unset-env=DBUS_STARTER_ADDRESS",
                "--unset-env=DBUS_STARTER_BUS_TYPE",
                "--unset-env=AT_SPI_BUS_ADDRESS",
                "--env=QT_QPA_PLATFORM=offscreen",
                "--env=PULSE_SINK=rsfabric_silent_test",
                "--env=ALSOFT_DRIVERS=null",
                "--filesystem=/jdk17",
                "--filesystem=/prism",
                "--filesystem=/run/user/1000/rs-fabric-prism-test",
                "--filesystem=/persistent/tmp",
                "--filesystem=/run/user/1000/rs-fabric-prism-test/private.xauthority:ro",
                "--nofilesystem=/home/user/.Xauthority",
                "--nofilesystem=/run/user/1000/at-spi/bus",
                "--nofilesystem=/run/user/1000/bus",
                "--nofilesystem=/run/user/1000/wayland-0",
                "--nofilesystem=/tmp/.X11-unix/X0",
                "--command=sh",
                "org.prismlauncher.PrismLauncher",
                "-c",
                'private_display=$1; private_xauthority=$2; shift 2; '
                'while [ "$#" -gt 0 ] && [ "$1" != "--" ]; do '
                'if [ -e "$1" ] || [ -S "$1" ]; then '
                'echo "host desktop endpoint remained visible in Prism sandbox" >&2; exit 125; '
                'fi; shift; done; '
                '[ "$#" -gt 0 ] || exit 126; shift; '
                'export DISPLAY="$private_display" XAUTHORITY="$private_xauthority"; '
                'unset DBUS_SESSION_BUS_ADDRESS DBUS_STARTER_ADDRESS DBUS_STARTER_BUS_TYPE AT_SPI_BUS_ADDRESS; '
                'exec "$@"',
                "rs-fabric-private-display",
                "127.0.0.1:99",
                "/run/user/1000/rs-fabric-prism-test/private.xauthority",
                "/home/user/.Xauthority",
                "/run/user/1000/at-spi/bus",
                "/run/user/1000/bus",
                "/run/user/1000/wayland-0",
                "/tmp/.X11-unix/X0",
                "--",
                "prismlauncher",
                "--dir",
                "/run/user/1000/rs-fabric-prism-test",
                "--launch",
                "test-instance",
                "--server",
                "127.0.0.1:25565",
                "--profile",
                "Tester",
            ],
            command,
        )
        self.assertNotIn("--show-window", command)
        self.assertNotIn("--socket=x11", command)

    def test_prism_launch_uses_loopback_display_without_host_x11_permission(self):
        command = client.prism_launch_command(
            "flatpak",
            "org.prismlauncher.PrismLauncher",
            Path("/jdk17"),
            Path("/prism"),
            Path("/run/user/1000/rs-fabric-prism-test"),
            "127.0.0.1:99",
            Path("/persistent/tmp"),
            "test-instance",
            "127.0.0.1",
            25565,
            "Tester",
            pulse_sink="rsfabric_silent_test",
            xauthority_path=Path("/run/user/1000/rs-fabric-prism-test/private.xauthority"),
            host_desktop_paths=(),
        )

        self.assertIn("--command=sh", command)
        self.assertIn("--nosocket=x11", command)
        self.assertIn("--nosocket=fallback-x11", command)
        self.assertIn("--unset-env=DISPLAY", command)
        self.assertNotIn("--socket=x11", command)
        command_index = command.index("--command=sh")
        self.assertEqual("rs-fabric-private-display", command[command_index + 4])
        self.assertEqual("127.0.0.1:99", command[command_index + 5])
        self.assertEqual(
            "/run/user/1000/rs-fabric-prism-test/private.xauthority",
            command[command_index + 6],
        )
        self.assertEqual("--", command[command_index + 7])
        self.assertEqual("prismlauncher", command[command_index + 8])

    def test_sigterm_during_main_cleans_real_launch_resources(self):
        repository_root = SCRIPT.resolve().parents[1]
        with tempfile.TemporaryDirectory(dir=repository_root) as directory:
            root = Path(directory)
            runtime_dir = root / "runtime"
            runtime_dir.mkdir(mode=0o700)
            prism_root = root / "PrismLauncher"
            instance = prism_root / "instances" / "test-instance"
            instance.mkdir(parents=True)
            (instance / "instance.cfg").write_text("fixture\n", encoding="utf-8")
            (instance / client.PRISM_INSTANCE_MARKER).write_text(
                client.PRISM_INSTANCE_MARKER_CONTENT, encoding="utf-8"
            )
            (instance / "mmc-pack.json").write_text(
                '{"components":[{"uid":"net.minecraft","version":"1.20.1"}]}\n',
                encoding="utf-8",
            )
            jdk17_home = root / "jdk17"
            java = jdk17_home / "bin" / "java"
            java.parent.mkdir(parents=True)
            java.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            java.chmod(0o700)
            (prism_root / "accounts.json").write_text("{}\n", encoding="utf-8")
            (prism_root / "prismlauncher.cfg").write_text(
                "[General]\nApplicationTheme=system\nIconTheme=icons\nLanguage=ja\n",
                encoding="utf-8",
            )
            report = root / "reports" / "sigterm-report.json"
            persistent_tmp = root / "persistent-tmp"
            script = textwrap.dedent(
                """
                import importlib.util, json, os, signal, sys
                from pathlib import Path
                from types import SimpleNamespace

                spec = importlib.util.spec_from_file_location("m2_real_client_smoke", __SCRIPT__)
                client = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(client)
                runtime_dir = Path(__RUNTIME_DIR__)
                prism_root = Path(__PRISM_ROOT__)
                instance = Path(__INSTANCE__)
                jdk17_home = Path(__JDK17_HOME__)
                report = Path(__REPORT__)
                os.environ["XDG_RUNTIME_DIR"] = str(runtime_dir)

                class Helpers:
                    @staticmethod
                    def active_prism_minecraft_profile(_root): return "Tester"
                    @staticmethod
                    def parse_instance_general_settings(_contents):
                        return {"OverrideJavaLocation": "true", "JavaPath": str(jdk17_home / "bin" / "java")}
                    @staticmethod
                    def capture_gui_screenshot(*_args, **_kwargs): return None
                    @staticmethod
                    def close_minecraft_window(*_args, **_kwargs): return None

                modules = set()
                unloaded = []
                def fake_run(command, **_kwargs):
                    if command[1] == "load-module":
                        modules.add("42")
                        return SimpleNamespace(stdout="42\\n")
                    if command[1] == "unload-module":
                        unloaded.append(command[2])
                        modules.discard(command[2])
                        return SimpleNamespace(stdout="")
                    raise AssertionError(f"unexpected pactl command: {command!r}")

                def fake_popen(*_args, **_kwargs):
                    os.kill(os.getpid(), signal.SIGTERM)
                    return SimpleNamespace(pid=123, wait=lambda **_kw: 0, poll=lambda: 0)

                client.load_client_helpers = lambda: Helpers()
                client.shutil.which = lambda name: f"/usr/bin/{name}"
                client.subprocess.run = fake_run
                client.subprocess.Popen = fake_popen
                client.start_private_xvfb = lambda *_a, **_kw: (object(), ":99")
                class FakeProxy:
                    port = 6099
                    listener = SimpleNamespace(getsockname=lambda: ("127.0.0.1", 6099))
                    failure = None
                    def start(self): return self
                    def stop(self, **_kwargs): return None
                client.PrivateX11TcpProxy = lambda *_a, **_kw: FakeProxy()
                client.stop_private_xvfb = lambda *_a, **_kw: None
                client.stop_launcher_process_group = lambda *_a, **_kw: None
                sys.argv = [
                    "m2-real-client-smoke.py", "--port", "25565", "--prism-root", str(prism_root),
                    "--prism-instance", instance.name, "--jdk17-home", str(jdk17_home),
                    "--temp-directory", __PERSISTENT_TMP__, "--report", str(report),
                    "--timeout", "2", "--post-connection-wait-seconds", "0",
                ]
                try:
                    client.main()
                except RuntimeError:
                    pass
                result = json.loads(report.read_text(encoding="utf-8"))
                print(json.dumps({"report": result, "modules": sorted(modules), "unloaded": unloaded}))
                """
            )
            replacements = {
                "__SCRIPT__": repr(str(SCRIPT)),
                "__RUNTIME_DIR__": repr(str(runtime_dir)),
                "__PRISM_ROOT__": repr(str(prism_root)),
                "__INSTANCE__": repr(str(instance)),
                "__JDK17_HOME__": repr(str(jdk17_home)),
                "__REPORT__": repr(str(report)),
                "__PERSISTENT_TMP__": repr(str(persistent_tmp)),
            }
            for marker, value in replacements.items():
                script = script.replace(marker, value)
            process = subprocess.Popen(
                [sys.executable, "-c", script],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                start_new_session=True,
                env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"},
            )
            try:
                stdout, stderr = process.communicate(timeout=10)
                self.assertEqual(0, process.returncode, f"stdout={stdout!r}; stderr={stderr!r}")
                result = json.loads(stdout)
                report_data = result["report"]
                self.assertTrue(report_data["prismSingleInstanceIsolation"]["dataRootRemovedAfterLaunch"])
                self.assertTrue(report_data["audioIsolation"]["sinkModuleUnloaded"])
                self.assertIn("KeyboardInterrupt: received SIGTERM", report_data["failure"])
                self.assertEqual([], result["modules"])
                self.assertEqual(["42"], result["unloaded"])
                self.assertEqual([], list(runtime_dir.glob("rs-fabric-prism-*")))
            finally:
                if process.poll() is None:
                    process.kill()
                process.communicate(timeout=5)

    def test_sigterm_during_sink_creation_unloads_module_by_name(self):
        repository_root = SCRIPT.resolve().parents[1]
        with tempfile.TemporaryDirectory(dir=repository_root) as directory:
            script = textwrap.dedent(
                """
                import importlib.util, json, os, signal
                from types import SimpleNamespace
                spec = importlib.util.spec_from_file_location("m2_real_client_smoke", __SCRIPT__)
                client = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(client)
                sink_name = "rsfabric_silent_sigterm_test"
                modules = set()
                unloaded = []
                def fake_run(command, **_kwargs):
                    if command[1] == "load-module":
                        modules.add("42")
                        os.kill(os.getpid(), signal.SIGTERM)
                        return SimpleNamespace(stdout="42\\n")
                    if command[1:4] == ["list", "short", "modules"]:
                        return SimpleNamespace(stdout=f"42\\tmodule-null-sink\\tsink_name={sink_name}\\n")
                    if command[1] == "unload-module":
                        unloaded.append(command[2])
                        modules.discard(command[2])
                        return SimpleNamespace(stdout="")
                    raise AssertionError(f"unexpected pactl command: {command!r}")
                client.shutil.which = lambda _name: "/usr/bin/pactl"
                client.subprocess.run = fake_run
                signal.signal(signal.SIGTERM, client.raise_on_sigterm)
                try:
                    client.start_silent_audio_sink(sink_name)
                except KeyboardInterrupt:
                    pass
                print(json.dumps({"modules": sorted(modules), "unloaded": unloaded}))
                """
            ).replace("__SCRIPT__", repr(str(SCRIPT)))
            process = subprocess.run(
                [sys.executable, "-c", script],
                capture_output=True,
                text=True,
                timeout=10,
                env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"},
            )
            self.assertEqual(0, process.returncode, process.stderr)
            result = json.loads(process.stdout)
            self.assertEqual([], result["modules"])
            self.assertEqual(["42"], result["unloaded"])

    def test_prism_run_root_is_private_and_only_reuses_selected_instance_data(self):
        with tempfile.TemporaryDirectory() as directory:
            runtime_dir = Path(directory) / "runtime"
            runtime_dir.mkdir(mode=0o700)
            prism_root = Path(directory) / "PrismLauncher"
            prism_instance = prism_root / "instances" / "rs-fabric-m1-client"
            prism_instance.mkdir(parents=True)
            (prism_instance / "instance.cfg").write_text("pinned fixture\n", encoding="utf-8")
            (prism_root / "accounts.json").write_text(
                '{"credential":"never-log-this"}\n', encoding="utf-8"
            )
            (prism_root / "prismlauncher.cfg").write_text(
                "[General]\n"
                "ApplicationTheme=system\n"
                "IconTheme=pe_colored\n"
                "Language=ja\n"
                "UseSystemLocale=true\n"
                "MSAClientIDOverride=never-copy-this\n"
                "[UI]\nPageGeometry=private\n",
                encoding="utf-8",
            )
            (prism_root / "assets").mkdir()
            (prism_root / "instances" / "unrelated-user-instance").mkdir()

            with mock.patch.dict(client.os.environ, {"XDG_RUNTIME_DIR": str(runtime_dir)}):
                isolated_root = client.create_isolated_prism_data_root(
                    prism_root, prism_instance, "unit-test"
                )
                try:
                    self.assertEqual(runtime_dir / "rs-fabric-prism-unit-test", isolated_root)
                    self.assertEqual(
                        '{"credential":"never-log-this"}\n',
                        (isolated_root / "accounts.json").read_text(encoding="utf-8"),
                    )
                    self.assertEqual(0o600, (isolated_root / "accounts.json").stat().st_mode & 0o777)
                    self.assertEqual(
                        "[General]\n"
                        "ApplicationTheme=system\n"
                        "IconTheme=pe_colored\n"
                        "Language=ja\n"
                        "UseSystemLocale=true\n"
                        "IgnoreJavaWizard=true\n",
                        (isolated_root / "prismlauncher.cfg").read_text(encoding="utf-8"),
                    )
                    self.assertNotIn(
                        "never-copy-this",
                        (isolated_root / "prismlauncher.cfg").read_text(encoding="utf-8"),
                    )
                    self.assertEqual(
                        0o600,
                        (isolated_root / "prismlauncher.cfg").stat().st_mode & 0o777,
                    )
                    self.assertTrue((isolated_root / "assets").is_symlink())
                    self.assertEqual(
                        prism_instance.resolve(),
                        (isolated_root / "instances" / prism_instance.name).resolve(),
                    )
                    self.assertFalse(
                        (isolated_root / "instances" / "unrelated-user-instance").exists()
                    )
                finally:
                    client.remove_isolated_prism_data_root(isolated_root)

            self.assertTrue((prism_instance / "instance.cfg").is_file())
            self.assertTrue((prism_root / "accounts.json").is_file())

    def test_displayfd_parser_accepts_one_bounded_numeric_line(self):
        self.assertEqual(99, client.parse_display_number(b"99\n"))
        self.assertEqual(0, client.parse_display_number(b"0\n"))

    def test_private_xauthority_is_a_user_only_wildcard_mit_cookie(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "private.xauthority"
            client.write_private_xauthority(path)

            data = path.read_bytes()
            self.assertEqual(0xFFFF, int.from_bytes(data[:2], "big"))
            offset = 2
            fields = []
            while offset < len(data):
                length = int.from_bytes(data[offset : offset + 2], "big")
                offset += 2
                fields.append(data[offset : offset + length])
                offset += length
            self.assertEqual([b"", b"", b"MIT-MAGIC-COOKIE-1"], fields[:3])
            self.assertEqual(16, len(fields[3]))
            self.assertEqual(0o600, path.stat().st_mode & 0o777)

    def test_displayfd_parser_rejects_malformed_values(self):
        for value in (b"", b"9", b"9\n10\n", b"-1\n", b"65536\n", b"x\n"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                client.parse_display_number(value)

    def test_flatpak_denies_host_desktop_endpoints_but_keeps_private_xvfb(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            runtime = root / "runtime"
            runtime.mkdir()
            (runtime / "at-spi").mkdir()
            for path in (runtime / "bus", runtime / "at-spi/bus", runtime / "wayland-0"):
                path.touch()
            host_xauthority = root / "host.Xauthority"
            host_xauthority.write_bytes(b"host cookie")
            sockets = root / "x11"
            sockets.mkdir()
            live_sockets = []
            try:
                for name in ("X0", "X2", "X3"):
                    client_socket = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                    client_socket.bind(str(sockets / name))
                    live_sockets.append(client_socket)
                environment = {
                    "XDG_RUNTIME_DIR": str(runtime),
                    "DBUS_SESSION_BUS_ADDRESS": f"unix:path={runtime / 'bus'}",
                    "AT_SPI_BUS_ADDRESS": f"unix:path={runtime / 'at-spi/bus'}",
                    "WAYLAND_DISPLAY": "wayland-0",
                    "XAUTHORITY": str(host_xauthority),
                }
                with mock.patch.object(client, "X11_SOCKET_DIRECTORY", sockets):
                    denied = client.host_desktop_paths_to_deny(environment, ":2")
            finally:
                for client_socket in live_sockets:
                    client_socket.close()

            self.assertEqual(
                {
                    runtime / "bus",
                    runtime / "at-spi/bus",
                    runtime / "wayland-0",
                    host_xauthority,
                    sockets / "X0",
                    sockets / "X3",
                },
                set(denied),
            )

    def test_private_x11_tcp_proxy_forwards_streams_only_on_loopback(self):
        with tempfile.TemporaryDirectory() as directory:
            socket_path = Path(directory) / "xvfb.sock"
            unix_listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            unix_listener.bind(str(socket_path))
            unix_listener.listen(1)
            received = []

            def echo_private_x11_stream():
                connection, _address = unix_listener.accept()
                with connection:
                    payload = connection.recv(4096)
                    received.append(payload)
                    connection.sendall(payload[::-1])

            server_thread = threading.Thread(target=echo_private_x11_stream, daemon=True)
            server_thread.start()
            proxy = client.PrivateX11TcpProxy(socket_path, 0).start()
            try:
                self.assertEqual("127.0.0.1", proxy.listener.getsockname()[0])
                with socket.create_connection(("127.0.0.1", proxy.port), timeout=5) as connection:
                    connection.sendall(b"private-display")
                    self.assertEqual(b"yalpsid-etavirp", connection.recv(64))
                server_thread.join(timeout=5)
                self.assertFalse(server_thread.is_alive())
                self.assertEqual([b"private-display"], received)
                self.assertIsNone(proxy.failure)
            finally:
                proxy.stop()
                unix_listener.close()

    def test_private_launcher_environment_cannot_reach_host_display_or_wayland(self):
        source = {
            "DISPLAY": ":0",
            "XAUTHORITY": "/home/user/.Xauthority",
            "WAYLAND_DISPLAY": "wayland-0",
            "WAYLAND_SOCKET": "17",
            "XDG_SESSION_TYPE": "wayland",
            "PULSE_SINK": "physical-output",
            "ALSOFT_DRIVERS": "pulse",
            "XDG_ACTIVATION_TOKEN": "host-activation-token",
            "DESKTOP_STARTUP_ID": "host-startup-id",
            "GIO_LAUNCHED_DESKTOP_FILE": "/usr/share/applications/prism.desktop",
            "GIO_LAUNCHED_DESKTOP_FILE_PID": "1234",
            "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus",
            "DBUS_STARTER_ADDRESS": "unix:path=/run/user/1000/bus",
            "DBUS_STARTER_BUS_TYPE": "session",
            "AT_SPI_BUS_ADDRESS": "unix:path=/run/user/1000/at-spi/bus",
            "PATH": "/bin",
        }
        environment = client.private_display_environment(
            source,
            ":99",
            Path("/persistent/tmp"),
            pulse_sink="rsfabric_silent_test",
            xauthority_path=Path("/runtime/private.xauthority"),
        )

        self.assertEqual(":0", source["DISPLAY"])
        self.assertEqual("/home/user/.Xauthority", source["XAUTHORITY"])
        self.assertEqual("wayland", source["XDG_SESSION_TYPE"])
        self.assertEqual(":99", environment["DISPLAY"])
        self.assertEqual("/persistent/tmp", environment["TMPDIR"])
        self.assertEqual("/runtime/private.xauthority", environment["XAUTHORITY"])
        self.assertNotIn("WAYLAND_DISPLAY", environment)
        self.assertNotIn("WAYLAND_SOCKET", environment)
        self.assertNotIn("XDG_SESSION_TYPE", environment)
        for name in client.FOCUS_ACTIVATION_ENVIRONMENT:
            self.assertNotIn(name, environment)
        for name in client.HOST_DESKTOP_BUS_ENVIRONMENT:
            self.assertNotIn(name, environment)
        self.assertEqual("offscreen", environment["QT_QPA_PLATFORM"])
        self.assertEqual("rsfabric_silent_test", environment["PULSE_SINK"])
        self.assertEqual("null", environment["ALSOFT_DRIVERS"])

    def test_silent_audio_sink_creation_and_cleanup_use_the_exact_module_id(self):
        with (
            mock.patch.object(client.shutil, "which", return_value="/usr/bin/pactl"),
            mock.patch.object(client.subprocess, "run", return_value=mock.Mock(stdout="42\n")) as run,
        ):
            sink = client.start_silent_audio_sink("rsfabric_silent_test")

        self.assertEqual(
            {"executable": "/usr/bin/pactl", "moduleId": 42, "sinkName": "rsfabric_silent_test"},
            sink,
        )
        run.assert_called_once_with(
            [
                "/usr/bin/pactl",
                "load-module",
                "module-null-sink",
                "sink_name=rsfabric_silent_test",
                "sink_properties=device.description=rsfabric_silent_test",
            ],
            check=True,
            capture_output=True,
            text=True,
            timeout=10,
        )

        with mock.patch.object(client.subprocess, "run") as run:
            client.stop_silent_audio_sink(sink)
        run.assert_called_once_with(
            ["/usr/bin/pactl", "unload-module", "42"],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            text=True,
            timeout=10,
        )

    def test_silent_audio_sink_refuses_missing_pactl_or_invalid_module_id(self):
        with mock.patch.object(client.shutil, "which", return_value=None):
            with self.assertRaisesRegex(RuntimeError, "pactl is required"):
                client.start_silent_audio_sink("rsfabric_silent_test")

        module_list = mock.Mock(
            stdout="42\tmodule-null-sink\tsink_name=rsfabric_silent_test "
            "sink_properties=device.description=rsfabric_silent_test\n"
        )
        with (
            mock.patch.object(client.shutil, "which", return_value="/usr/bin/pactl"),
            mock.patch.object(
                client.subprocess,
                "run",
                side_effect=(mock.Mock(stdout="not-an-id\n"), module_list, mock.Mock()),
            ) as run,
        ):
            with self.assertRaisesRegex(RuntimeError, "invalid silent-sink module id"):
                client.start_silent_audio_sink("rsfabric_silent_test")
        self.assertEqual(3, run.call_count)
        self.assertEqual(
            ["/usr/bin/pactl", "unload-module", "42"], run.call_args.args[0]
        )

    def test_silent_audio_sink_timeout_reclaims_module_created_before_timeout(self):
        module_list = mock.Mock(
            stdout="43\tmodule-null-sink\tsink_name=rsfabric_silent_timeout "
            "sink_properties=device.description=rsfabric_silent_timeout\n"
        )
        with (
            mock.patch.object(client.shutil, "which", return_value="/usr/bin/pactl"),
            mock.patch.object(
                client.subprocess,
                "run",
                side_effect=(subprocess.TimeoutExpired(["pactl", "load-module"], 10), module_list, mock.Mock()),
            ) as run,
        ):
            with self.assertRaisesRegex(RuntimeError, "failed while creating silent sink"):
                client.start_silent_audio_sink("rsfabric_silent_timeout")

        self.assertEqual(3, run.call_count)
        self.assertEqual(
            ["/usr/bin/pactl", "unload-module", "43"], run.call_args.args[0]
        )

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

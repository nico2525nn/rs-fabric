import importlib.util
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from process_group_registry import read_process_group_entries


script_path = Path(__file__).with_name("private_xvfb.py")
script_spec = importlib.util.spec_from_file_location("private_xvfb", script_path)
script_module = importlib.util.module_from_spec(script_spec)
script_spec.loader.exec_module(script_module)


class ParseDisplayNumberTest(unittest.TestCase):
    def test_accepts_one_display_number(self):
        self.assertEqual(script_module.parse_display_number(b"42\n"), 42)

    def test_rejects_malformed_or_out_of_range_output(self):
        for output in (b"", b"1", b"1\n2\n", b"nope\n", b"65536\n"):
            with self.subTest(output=output):
                with self.assertRaises(ValueError):
                    script_module.parse_display_number(output)


class PrivateDisplayEnvironmentTest(unittest.TestCase):
    def test_private_x11_helpers_drop_host_credentials_and_service_endpoints(self):
        source = {
            "DISPLAY": ":0",
            "XAUTHORITY": "/home/example/.Xauthority",
            "WAYLAND_DISPLAY": "wayland-0",
            "PULSE_SERVER": "unix:/run/user/1000/pulse/native",
            "PIPEWIRE_REMOTE": "pipewire-0",
            "PIPEWIRE_RUNTIME_DIR": "/run/user/1000",
            "ALSOFT_DRIVERS": "pulse",
            "SDL_AUDIODRIVER": "pulse",
            "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus",
            "DBUS_STARTER_ADDRESS": "unix:path=/run/user/1000/bus",
            "DBUS_STARTER_BUS_TYPE": "session",
            "XDG_RUNTIME_DIR": "/run/user/1000",
            "XDG_ACTIVATION_TOKEN": "private-session-token",
            "DESKTOP_STARTUP_ID": "private-session-startup-id",
            "SESSION_MANAGER": "local/host:@/tmp/.ICE-unix/12345",
            "KEEP_ME": "value",
        }

        environment = script_module.private_x11_environment(source, ":42")

        self.assertEqual(environment["DISPLAY"], ":42")
        self.assertEqual(environment["KEEP_ME"], "value")
        for variable in (
            "XAUTHORITY",
            "WAYLAND_DISPLAY",
            "PULSE_SERVER",
            "PIPEWIRE_REMOTE",
            "PIPEWIRE_RUNTIME_DIR",
            "DBUS_SESSION_BUS_ADDRESS",
            "DBUS_STARTER_ADDRESS",
            "DBUS_STARTER_BUS_TYPE",
            "XDG_RUNTIME_DIR",
            "XDG_ACTIVATION_TOKEN",
            "DESKTOP_STARTUP_ID",
            "SESSION_MANAGER",
        ):
            with self.subTest(variable=variable):
                self.assertNotIn(variable, environment)
        self.assertEqual(environment["ALSOFT_DRIVERS"], "null")
        self.assertEqual(environment["SDL_AUDIODRIVER"], "dummy")
        self.assertEqual(source["DISPLAY"], ":0")
        self.assertEqual(source["XAUTHORITY"], "/home/example/.Xauthority")

    def test_drops_host_display_and_audio_routes_and_preserves_the_source(self):
        source = {
            "DISPLAY": ":0",
            "WAYLAND_DISPLAY": "wayland-0",
            "XAUTHORITY": "/home/example/.Xauthority",
            "PULSE_SERVER": "unix:/run/user/1000/pulse/native",
            "PIPEWIRE_REMOTE": "pipewire-0",
            "PIPEWIRE_RUNTIME_DIR": "/run/user/1000",
            "ALSOFT_DRIVERS": "pulse",
            "SDL_AUDIODRIVER": "pipewire",
            "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus",
            "DBUS_STARTER_ADDRESS": "unix:path=/run/user/1000/bus",
            "DBUS_STARTER_BUS_TYPE": "session",
            "XDG_RUNTIME_DIR": "/run/user/1000",
            "XDG_ACTIVATION_TOKEN": "private-session-token",
            "DESKTOP_STARTUP_ID": "private-session-startup-id",
            "SESSION_MANAGER": "local/host:@/tmp/.ICE-unix/12345",
            "MESA_LOADER_DRIVER_OVERRIDE": "amdgpu",
            "GALLIUM_DRIVER": "radeonsi",
            "DRI_PRIME": "1",
            "TMPDIR": "/tmp",
            "KEEP_ME": "value",
        }

        environment = script_module.private_display_environment(
            source, ":42", Path("/persistent/test-tmp")
        )

        self.assertEqual(environment["DISPLAY"], ":42")
        self.assertNotIn("WAYLAND_DISPLAY", environment)
        self.assertNotIn("XAUTHORITY", environment)
        self.assertNotIn("PULSE_SERVER", environment)
        self.assertNotIn("PIPEWIRE_REMOTE", environment)
        self.assertNotIn("PIPEWIRE_RUNTIME_DIR", environment)
        self.assertEqual(environment["ALSOFT_DRIVERS"], "null")
        self.assertEqual(environment["SDL_AUDIODRIVER"], "dummy")
        self.assertNotIn("DBUS_SESSION_BUS_ADDRESS", environment)
        self.assertNotIn("DBUS_STARTER_ADDRESS", environment)
        self.assertNotIn("DBUS_STARTER_BUS_TYPE", environment)
        self.assertNotIn("XDG_RUNTIME_DIR", environment)
        self.assertNotIn("XDG_ACTIVATION_TOKEN", environment)
        self.assertNotIn("DESKTOP_STARTUP_ID", environment)
        self.assertNotIn("SESSION_MANAGER", environment)
        self.assertNotIn("MESA_LOADER_DRIVER_OVERRIDE", environment)
        self.assertNotIn("GALLIUM_DRIVER", environment)
        self.assertNotIn("DRI_PRIME", environment)
        self.assertEqual(environment["TMPDIR"], "/persistent/test-tmp")
        self.assertEqual(environment["QT_QPA_PLATFORM"], "xcb")
        self.assertEqual(environment["LIBGL_ALWAYS_SOFTWARE"], "1")
        self.assertEqual(environment["KEEP_ME"], "value")
        self.assertEqual(source["DISPLAY"], ":0")
        self.assertEqual(source["WAYLAND_DISPLAY"], "wayland-0")

    def test_flatpak_uses_private_x11_and_denies_host_buses_wayland_audio_devices_and_portals(self):
        self.assertEqual(
            script_module.isolated_flatpak_display_options(":42"),
            (
                "--no-session-bus",
                "--no-a11y-bus",
                "--socket=x11",
                "--nosocket=wayland",
                "--nosocket=pulseaudio",
                "--nodevice=all",
                "--no-documents-portal",
                "--env=QT_QPA_PLATFORM=xcb",
                "--env=ALSOFT_DRIVERS=null",
                "--env=SDL_AUDIODRIVER=dummy",
            ),
        )

    def test_flatpak_wrapper_sets_private_display_after_sandbox_initialization(self):
        command = script_module.flatpak_private_display_command(
            ":42",
            "org.prismlauncher.PrismLauncher",
            ("/app/bin/prismlauncher", "--launch", "m1-test"),
            pid_file=Path("/persistent/run/prism.pid"),
        )

        self.assertEqual(command[:3], ("--command=sh", "org.prismlauncher.PrismLauncher", "-c"))
        wrapper = command[3]
        self.assertIn('export DISPLAY="$private_display"', wrapper)
        self.assertIn('readlink /proc/self/ns/pid', wrapper)
        self.assertIn('printf "%s %s\\n" "$$" "$pid_namespace" > "$pid_file"', wrapper)
        self.assertIn('exec "$@"', wrapper)
        self.assertNotIn("--env=DISPLAY", command)
        self.assertEqual(
            command[4:7],
            ("rs-fabric-private-display-wrapper", ":42", "/persistent/run/prism.pid"),
        )
        self.assertEqual(command[7:], ("/app/bin/prismlauncher", "--launch", "m1-test"))

    def test_flatpak_wrapper_rejects_invalid_application_or_marker_arguments(self):
        with self.assertRaisesRegex(ValueError, "application id"):
            script_module.flatpak_private_display_command(
                ":42", "--socket=x11", ("env",), pid_file="/run/probe.pid"
            )
        with self.assertRaisesRegex(ValueError, "command"):
            script_module.flatpak_private_display_command(
                ":42", "org.example.App", (), pid_file="/run/probe.pid"
            )
        with self.assertRaisesRegex(ValueError, "absolute"):
            script_module.flatpak_private_display_command(
                ":42", "org.example.App", ("env",), pid_file="relative.pid"
            )

    def test_process_environment_parser_and_guard_require_private_muted_runtime(self):
        environment = script_module.parse_process_environment(
            b"DISPLAY=:42\0ALSOFT_DRIVERS=null\0SDL_AUDIODRIVER=dummy\0"
        )
        self.assertEqual(
            script_module.assert_private_process_environment(environment, ":42", ":0.0"),
            {
                "display": ":42",
                "privateDisplayVerified": True,
                "XAUTHORITY": "unset",
                "wayland": "unset",
                "sessionBus": "unset",
                "audio": "muted",
            },
        )
        with self.assertRaisesRegex(ValueError, "malformed"):
            script_module.parse_process_environment(b"MALFORMED\0")
        with self.assertRaisesRegex(RuntimeError, "host X11 display"):
            script_module.assert_private_process_environment(environment, ":0", ":0.0")
        with self.assertRaisesRegex(RuntimeError, "does not match private"):
            script_module.assert_private_process_environment(environment, ":41", ":0.0")
        with self.assertRaisesRegex(RuntimeError, "WAYLAND_DISPLAY"):
            script_module.assert_private_process_environment(
                {**environment, "WAYLAND_DISPLAY": "wayland-0"}, ":42", ":0.0"
            )
        with self.assertRaisesRegex(RuntimeError, "OpenAL driver"):
            script_module.assert_private_process_environment(
                {**environment, "ALSOFT_DRIVERS": "pulse"}, ":42", ":0.0"
            )

    def test_flatpak_pid_marker_binds_the_pid_to_its_namespace_inode(self):
        self.assertEqual(
            script_module.parse_pid_namespace_marker("2 pid:[4026533001]\n"),
            (2, 4026533001),
        )
        with self.assertRaisesRegex(ValueError, "malformed"):
            script_module.parse_pid_namespace_marker("2\n")

    def test_reads_environment_from_the_actual_process(self):
        environment = {
            "DISPLAY": ":42",
            "ALSOFT_DRIVERS": "null",
            "SDL_AUDIODRIVER": "dummy",
        }
        sleep_executable = shutil.which("sleep")
        self.assertIsNotNone(sleep_executable)
        process = subprocess.Popen(
            [sleep_executable, "10"],
            env=environment,
        )
        try:
            host_pid = script_module.find_host_process_id(
                process.pid, "sleep", namespace_anchor_pid=os.getpid()
            )
            self.assertEqual(host_pid, process.pid)
            report = script_module.inspect_private_process_environment(
                host_pid, ":42", ":0.0"
            )
            self.assertEqual(report["pid"], host_pid)
            self.assertEqual(report["display"], ":42")
            self.assertTrue(report["privateDisplayVerified"])
        finally:
            process.terminate()
            process.wait(timeout=5)

    def test_flatpak_display_option_rejects_non_allocated_display_values(self):
        for display in (None, "", ":0.0", "wayland-0", "--socket=x11"):
            with self.subTest(display=display):
                with self.assertRaises(ValueError):
                    script_module.isolated_flatpak_display_options(display)

    def test_refuses_to_launch_on_the_host_x11_display(self):
        script_module.assert_private_display(":42", ":0.0")
        with self.assertRaisesRegex(RuntimeError, "separate from the host"):
            script_module.assert_private_display(":42", "localhost:0")
        with self.assertRaisesRegex(RuntimeError, "host X11 display"):
            script_module.assert_private_display(":0", ":0.0")

    def test_prism_launch_does_not_request_its_window(self):
        self.assertEqual(
            script_module.prism_background_launch_options(
                Path("/private/prism"), "m1-test", "127.0.0.1:25565", "LicensedPlayer"
            ),
            (
                "--dir",
                "/private/prism",
                "--launch",
                "m1-test",
                "--server",
                "127.0.0.1:25565",
                "--profile",
                "LicensedPlayer",
            ),
        )


@unittest.skipUnless(shutil.which("Xvfb") and shutil.which("xdotool"), "Xvfb and xdotool are required")
class PrivateXvfbLifecycleTest(unittest.TestCase):
    def test_allocates_a_private_display_and_stops_it(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            log_path = Path(temporary_directory) / "xvfb.log"
            process, display = script_module.start_private_xvfb(log_path)
            try:
                script_module.assert_private_display(display, os.environ.get("DISPLAY"))
                script_module.assert_private_xvfb_process(display, process)
                environment = script_module.private_display_environment(
                    os.environ, display, Path(temporary_directory)
                )
                result = subprocess.run(
                    ["xdotool", "getdisplaygeometry"],
                    env=environment,
                    check=True,
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(result.stdout.strip(), "1280 720")
                self.assertIsNone(process.poll())
            finally:
                script_module.stop_private_xvfb(process)

            self.assertIsNotNone(process.poll())

    def test_allocates_registers_and_stops_a_manifest_tracked_display(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            directory = Path(temporary_directory)
            log_path = directory / "registered-xvfb.log"
            manifest_path = directory / "process-groups.manifest"
            manifest_path.touch(mode=0o600)
            process, display = script_module.start_private_xvfb(
                log_path, manifest_path=manifest_path
            )
            try:
                entries = read_process_group_entries(manifest_path)
                self.assertEqual(len(entries), 1)
                self.assertEqual(entries[0][0], process.pid)
                self.assertGreater(entries[0][1], 0)

                environment = script_module.private_display_environment(
                    os.environ, display, directory
                )
                result = subprocess.run(
                    ["xdotool", "getdisplaygeometry"],
                    env=environment,
                    check=True,
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(result.stdout.strip(), "1280 720")
                self.assertIsNone(process.poll())
            finally:
                script_module.stop_private_xvfb(process)

            self.assertIsNotNone(process.poll())
            self.assertEqual(read_process_group_entries(manifest_path), entries)


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""Unit checks for the reproducible Prism-only focus probe."""

import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("prism-isolated-focus-probe.py")
SPEC = importlib.util.spec_from_file_location("prism_isolated_focus_probe", SCRIPT)
probe = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(probe)


class PrismIsolatedFocusProbeTest(unittest.TestCase):
    def run_private_bus_guard(self, expected, address):
        environment = {
            "PATH": "/usr/bin:/bin",
            "EXPECTED_HOST_DBUS": expected,
            "DBUS_SESSION_BUS_ADDRESS": address,
        }
        return subprocess.run(
            [sys.executable, "-c", probe.PRIVATE_BUS_GUARD, "/usr/bin/true"],
            env=environment,
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=5,
        )

    def test_private_bus_guard_requires_both_addresses_and_rejects_the_same_bus(self):
        for expected, address in (
            ("", "unix:path=/private/bus"),
            ("unix:path=/desktop/bus", ""),
            ("unix:path=/desktop/bus", "unix:path=/desktop/bus"),
        ):
            with self.subTest(expected=bool(expected), address=bool(address)):
                result = self.run_private_bus_guard(expected, address)
                self.assertEqual(3, result.returncode)
                self.assertIn("PRIVATE_DBUS_DISTINCT_FROM_DESKTOP=0", result.stdout)

    def test_private_bus_guard_accepts_two_nonempty_distinct_addresses(self):
        result = self.run_private_bus_guard(
            "unix:path=/desktop/bus", "unix:path=/private/bus"
        )
        self.assertEqual(0, result.returncode)
        self.assertIn("PRIVATE_DBUS_DISTINCT_FROM_DESKTOP=1", result.stdout)

    def test_persistent_path_rejects_a_symlink_into_tmp(self):
        with tempfile.TemporaryDirectory() as temporary:
            tmp_alias = Path(temporary) / "tmp-alias"
            tmp_alias.symlink_to("/tmp", target_is_directory=True)
            with self.assertRaisesRegex(ValueError, "not /tmp"):
                probe.persistent_path(tmp_alias / "prism-evidence")

    def test_launcher_command_uses_only_loopback_xvfb_and_does_not_launch_minecraft(self):
        command = probe.launcher_command(
            "flatpak",
            "org.prismlauncher.PrismLauncher",
            (
                Path("/persistent/jdk17"),
            ),
            (
                Path("/persistent/prism-data-isolated"),
                Path("/persistent/tmp"),
            ),
            Path("/persistent/prism-data-isolated"),
            "127.0.0.1:599",
            Path("/persistent/tmp"),
        )

        self.assertEqual("dbus-run-session", command[0])
        self.assertEqual("--", command[1])
        self.assertIn("--nosocket=x11", command)
        self.assertIn("--nosocket=fallback-x11", command)
        self.assertIn("--nosocket=wayland", command)
        self.assertIn("--nosocket=pulseaudio", command)
        self.assertIn("--no-session-bus", command)
        self.assertIn("DISPLAY=127.0.0.1:599", command)
        self.assertIn("SDL_AUDIODRIVER=dummy", command)
        self.assertIn("ALSOFT_DRIVERS=null", command)
        self.assertIn("--filesystem=/persistent/jdk17:ro", command)
        self.assertIn("--filesystem=/persistent/prism-data-isolated", command)
        self.assertNotIn("--filesystem=/persistent/prism", command)
        self.assertNotIn("--launch", command)
        self.assertNotIn("--show-window", command)
        self.assertEqual(
            "/persistent/prism-data-isolated", command[command.index("--dir") + 1]
        )


if __name__ == "__main__":
    unittest.main()

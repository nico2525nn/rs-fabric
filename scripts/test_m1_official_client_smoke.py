import importlib.util
import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


script_path = Path(__file__).with_name("m1-official-client-smoke.py")
script_spec = importlib.util.spec_from_file_location("m1_official_client_smoke", script_path)
script_module = importlib.util.module_from_spec(script_spec)
script_spec.loader.exec_module(script_module)


class ActivePrismProfileTest(unittest.TestCase):
    def setUp(self):
        self.temporary_directory = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary_directory.name)

    def tearDown(self):
        self.temporary_directory.cleanup()

    def write_accounts(self, accounts):
        (self.root / "accounts.json").write_text(
            json.dumps({"formatVersion": 3, "accounts": accounts}),
            encoding="utf-8",
        )

    def test_reads_only_the_active_licensed_profile_metadata(self):
        self.write_accounts(
            [
                {
                    "active": True,
                    "type": "MSA",
                    "profile": {"name": "LicensedPlayer", "id": "12345678-1234-5678-1234-567812345678"},
                    "utoken": {"access_token": "fixture-token-not-returned"},
                }
            ]
        )

        self.assertEqual(
            script_module.active_prism_minecraft_profile(self.root), "LicensedPlayer"
        )

    def test_profile_identity_returns_canonical_uuid_without_account_tokens(self):
        profile_uuid = "ABCDEFAB-CDEF-ABCD-EFAB-CDEFABCDEFAB"
        self.write_accounts(
            [
                {
                    "active": True,
                    "type": "MSA",
                    "profile": {"name": "LicensedPlayer", "id": profile_uuid},
                    "utoken": {"access_token": "fixture-token-not-returned"},
                }
            ]
        )

        self.assertEqual(
            script_module.active_prism_minecraft_profile_identity(self.root),
            ("LicensedPlayer", profile_uuid.lower()),
        )

    def test_java_online_session_uses_the_authenticated_profile_uuid(self):
        profile_uuid = "abcdefab-cdef-abcd-efab-cdefabcdefab"

        self.assertEqual(
            str(
                script_module.java_session_player_uuid(
                    "LicensedPlayer", profile_uuid, online_mode=True
                )
            ),
            profile_uuid,
        )

    def test_offline_java_session_keeps_the_minecraft_offline_uuid(self):
        profile_uuid = "abcdefab-cdef-abcd-efab-cdefabcdefab"

        self.assertEqual(
            script_module.java_session_player_uuid(
                "LicensedPlayer", profile_uuid, online_mode=False
            ),
            script_module.smoke.offline_player_uuid("LicensedPlayer"),
        )

    def test_online_login_marker_pins_the_profile_and_report_hashes_the_uuid(self):
        profile_uuid = "ABCDEFAB-CDEF-ABCD-EFAB-CDEFABCDEFAB"

        self.assertEqual(
            script_module.java_online_login_marker("LicensedPlayer", profile_uuid),
            f"UUID of player LicensedPlayer is {profile_uuid.lower()}",
        )
        self.assertEqual(
            script_module.sha256_uuid(profile_uuid.lower()),
            hashlib.sha256(profile_uuid.lower().encode("ascii")).hexdigest(),
        )

    def test_rejects_ambiguous_or_non_microsoft_active_accounts(self):
        valid = {
            "active": True,
            "type": "MSA",
            "profile": {"name": "LicensedPlayer", "id": "12345678-1234-5678-1234-567812345678"},
        }
        for accounts in ([valid, valid], [{**valid, "type": "Offline"}], []):
            with self.subTest(accounts=accounts):
                self.write_accounts(accounts)
                with self.assertRaisesRegex(RuntimeError, "one existing active Microsoft account"):
                    script_module.active_prism_minecraft_profile(self.root)

    def test_rejects_invalid_minecraft_profile_identity(self):
        self.write_accounts(
            [
                {
                    "active": True,
                    "type": "MSA",
                    "profile": {"name": "invalid name", "id": "not-a-uuid"},
                }
            ]
        )

        with self.assertRaisesRegex(RuntimeError, "invalid player name"):
            script_module.active_prism_minecraft_profile(self.root)


class SharedProbePositionTest(unittest.TestCase):
    def test_server_block_acknowledgement_uses_the_shared_probe_position(self):
        self.assertEqual(
            "Changed the block at 512, 90, -768",
            script_module.SERVER_BLOCK_CHANGE_TEXT,
        )


class LauncherExitDetectionTest(unittest.TestCase):
    def test_window_discovery_does_not_pass_host_xauthority_to_xdotool(self):
        completed = script_module.subprocess.CompletedProcess(
            ["xdotool"], 1, stdout="", stderr=""
        )
        with patch.dict(
            script_module.os.environ,
            {
                "DISPLAY": ":0",
                "XAUTHORITY": "/home/example/.Xauthority",
                "WAYLAND_DISPLAY": "wayland-0",
                "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus",
            },
        ), patch.object(script_module.subprocess, "run", return_value=completed) as run:
            self.assertIsNone(script_module.find_minecraft_window(":42"))

        environment = run.call_args.kwargs["env"]
        self.assertEqual(environment["DISPLAY"], ":42")
        for variable in ("XAUTHORITY", "WAYLAND_DISPLAY", "DBUS_SESSION_BUS_ADDRESS"):
            self.assertNotIn(variable, environment)

    def test_does_not_wait_for_a_window_after_flatpak_exits(self):
        class ExitedLauncher:
            returncode = 1

            def poll(self):
                return self.returncode

        with patch.object(script_module, "find_minecraft_window", return_value=None):
            with self.assertRaisesRegex(RuntimeError, "exited with status 1"):
                script_module.wait_for_minecraft_window(
                    ":42", timeout=30, launcher_process=ExitedLauncher()
                )

    def test_maps_java_after_successful_prism_handoff_exits(self):
        class HandedOffLauncher:
            returncode = 0

            def poll(self):
                return self.returncode

        with (
            patch.object(script_module, "find_minecraft_window", side_effect=[None, "42"]),
            patch.object(script_module, "minecraft_window_process_id", return_value=1999),
            patch.object(
                script_module,
                "inspect_private_process_environment",
                return_value={"pid": 1999, "display": ":42", "privateDisplayVerified": True},
            ),
            patch.object(
                script_module, "find_host_process_id", return_value=1999
            ) as find_host_process,
            patch.object(
                script_module.subprocess,
                "run",
                return_value=type("Completed", (), {"stdout": "Minecraft"})(),
            ),
        ):
            self.assertEqual(
                script_module.wait_for_minecraft_window(
                    ":42",
                    timeout=30,
                    launcher_process=HandedOffLauncher(),
                    host_display=":0.0",
                    prism_pid_namespace_inode=4026533001,
                ),
                (
                    "42",
                    "Minecraft",
                    {
                        "pid": 1999,
                        "display": ":42",
                        "privateDisplayVerified": True,
                        "flatpakNamespacePid": 1999,
                        "flatpakPidNamespaceInode": 4026533001,
                    },
                ),
            )
        find_host_process.assert_called_once_with(
            1999, "java", namespace_inode=4026533001
        )

    def test_launcher_cleanup_reaps_java_child_after_flatpak_leader_exits(self):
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
            self.assertTrue(script_module.process_group_members(process_group_id))
            script_module.stop_launcher_processes([process])
            self.assertEqual([], script_module.process_group_members(process_group_id))
        finally:
            if script_module.process_group_members(process_group_id):
                script_module.stop_launcher_processes([process])

    def test_cycle_cleanup_reaps_handed_off_child_and_removes_completed_launcher(self):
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
        launchers = [process]
        try:
            self.assertEqual(0, process.wait(timeout=10))
            self.assertTrue(script_module.process_group_members(process_group_id))
            script_module.stop_launcher_process(process, launchers)
            self.assertEqual([], launchers)
            self.assertEqual([], script_module.process_group_members(process_group_id))
        finally:
            if script_module.process_group_members(process_group_id):
                script_module.stop_launcher_processes([process])

    def test_prism_process_is_verified_after_flatpak_wrapper_execs(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            pid_file = Path(temporary_directory) / "prism.pid"
            pid_file.write_text("4321 pid:[4026533001]\n", encoding="ascii")
            original_read_text = Path.read_text

            def read_text(path, *args, **kwargs):
                if str(path) == "/proc/4321/comm":
                    return "prismlauncher\n"
                return original_read_text(path, *args, **kwargs)

            with (
                patch.object(
                    script_module, "find_host_process_id", return_value=4321
                ) as find_host_process,
                patch.object(Path, "read_text", new=read_text),
                patch.object(
                    script_module,
                    "inspect_private_process_environment",
                    return_value={"pid": 4321, "display": ":42", "privateDisplayVerified": True},
                ) as inspect,
            ):
                report = script_module.wait_for_prism_process(pid_file, ":42", ":0.0", timeout=1)

        self.assertEqual(report["pid"], 4321)
        self.assertEqual(report["flatpakNamespacePid"], 4321)
        self.assertEqual(report["flatpakPidNamespaceInode"], 4026533001)
        inspect.assert_called_once_with(4321, ":42", ":0.0")
        find_host_process.assert_called_once_with(
            4321, "prism", namespace_inode=4026533001
        )


class PlayerDataInventoryProbeTest(unittest.TestCase):
    def test_first_cycle_seeds_and_confirms_known_inventory_state(self):
        commands, marker = script_module.playerdata_inventory_probe_commands(1)

        self.assertEqual(
            commands,
            [
                "/clear @s",
                "/give @s minecraft:emerald 3",
                '/execute if data entity @s Inventory[{id:"minecraft:emerald",Count:3b}] run say '
                "RS_FABRIC_M1_PLAYERDATA_INVENTORY_SEEDED",
            ],
        )
        self.assertEqual(marker, "RS_FABRIC_M1_PLAYERDATA_INVENTORY_SEEDED")

    def test_later_cycles_require_inventory_to_be_loaded_after_restart(self):
        for cycle in (2, 3):
            with self.subTest(cycle=cycle):
                commands, marker = script_module.playerdata_inventory_probe_commands(cycle)
                expected_marker = f"RS_FABRIC_M1_PLAYERDATA_INVENTORY_RESTORED_AFTER_RESTART_{cycle}"

                self.assertEqual(
                    commands,
                    [
                        '/execute if data entity @s Inventory[{id:"minecraft:emerald",Count:3b}] run say '
                        f"{expected_marker}"
                    ],
                )
                self.assertEqual(marker, expected_marker)

    def test_inventory_probe_rejects_cycles_outside_the_marked_run(self):
        for cycle in (0, 4):
            with self.subTest(cycle=cycle), self.assertRaisesRegex(ValueError, "exactly three"):
                script_module.playerdata_inventory_probe_commands(cycle)


if __name__ == "__main__":
    unittest.main()

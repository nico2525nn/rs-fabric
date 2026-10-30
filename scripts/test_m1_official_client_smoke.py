import importlib.util
import hashlib
import json
import tempfile
import unittest
from pathlib import Path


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

    def test_rejects_symlinked_account_metadata_before_reading_it(self):
        external = self.root / "external-accounts.json"
        external.write_text(
            json.dumps({"accounts": [{"active": True, "type": "MSA"}]}),
            encoding="utf-8",
        )
        (self.root / "accounts.json").symlink_to(external)

        with self.assertRaisesRegex(RuntimeError, "missing or symlinked"):
            script_module.active_prism_minecraft_profile(self.root)


class SharedProbePositionTest(unittest.TestCase):
    def test_server_block_acknowledgement_uses_the_shared_probe_position(self):
        self.assertEqual(
            "Changed the block at 512, 90, -768",
            script_module.SERVER_BLOCK_CHANGE_TEXT,
        )


class PrismDesktopIsolationTest(unittest.TestCase):
    def test_window_tools_cannot_reuse_the_desktop_display_or_authority(self):
        source = {
            "DISPLAY": ":0",
            "XAUTHORITY": "/home/user/.Xauthority",
            "WAYLAND_DISPLAY": "wayland-0",
            "WAYLAND_SOCKET": "42",
            "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus",
            "DESKTOP_STARTUP_ID": "desktop-startup-token",
            "XDG_ACTIVATION_TOKEN": "activation-token",
        }

        environment = script_module.isolated_display_environment(":99", source)

        self.assertEqual(":0", source["DISPLAY"])
        self.assertEqual("/home/user/.Xauthority", source["XAUTHORITY"])
        self.assertEqual(":99", environment["DISPLAY"])
        for name in (
            "XAUTHORITY",
            "WAYLAND_DISPLAY",
            "WAYLAND_SOCKET",
            "DBUS_SESSION_BUS_ADDRESS",
            "DESKTOP_STARTUP_ID",
            "XDG_ACTIVATION_TOKEN",
        ):
            self.assertNotIn(name, environment)

    def test_client_uses_a_private_display_and_private_prism_ipc_root(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source_root = root / "user-prism"
            source_root.mkdir()
            (source_root / "accounts.json").write_text("{}\n", encoding="utf-8")
            (source_root / "instances").mkdir()
            (source_root / "instances" / "marked-client").mkdir()
            isolated_root = script_module.prepare_prism_ipc_isolated_data_root(
                source_root,
                root / "private-prism-data",
                private_instances=("marked-client",),
            )
            command = script_module.prism_launch_command(
                "flatpak",
                "org.prismlauncher.PrismLauncher",
                (isolated_root, root / "tmp"),
                isolated_root,
                "marked-client",
                "127.0.0.1",
                25565,
                "LicensedPlayer",
                display="127.0.0.1:10",
                temp_directory=root / "tmp",
                read_only_filesystem_paths=(Path("/persistent/jdk17"),),
            )

            self.assertNotIn("--show-window", command)
            self.assertEqual(str(isolated_root), command[command.index("--dir") + 1])
            self.assertNotIn(str(source_root), command[command.index("--dir") + 1])
            self.assertIn("--filesystem=/persistent/jdk17:ro", command)
            self.assertIn(f"--filesystem={isolated_root}", command)
            self.assertIn("--no-session-bus", command)
            self.assertIn("--nosocket=x11", command)
            self.assertIn("--nosocket=fallback-x11", command)
            self.assertIn("--nosocket=wayland", command)
            self.assertIn("--nosocket=pulseaudio", command)
            self.assertIn("--command=env", command)
            self.assertIn("DISPLAY=127.0.0.1:10", command)
            self.assertIn("prismlauncher", command)
            self.assertEqual(["dbus-run-session", "--"], command[:2])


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

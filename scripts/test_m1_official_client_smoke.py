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


class SharedProbePositionTest(unittest.TestCase):
    def test_server_block_acknowledgement_uses_the_shared_probe_position(self):
        self.assertEqual(
            "Changed the block at 512, 90, -768",
            script_module.SERVER_BLOCK_CHANGE_TEXT,
        )


if __name__ == "__main__":
    unittest.main()

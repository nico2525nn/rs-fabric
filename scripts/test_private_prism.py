import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


script_path = Path(__file__).with_name("private_prism.py")
script_spec = importlib.util.spec_from_file_location("private_prism", script_path)
private_prism = importlib.util.module_from_spec(script_spec)
script_spec.loader.exec_module(private_prism)


class PrivatePrismDataRootTest(unittest.TestCase):
    def setUp(self):
        self.temporary_directory = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary_directory.name)
        self.source = self.root / "source"
        self.instance_id = "marked-test-client"
        self.instance = self.source / "instances" / self.instance_id
        self.instance.mkdir(parents=True)
        self.accounts = self.source / "accounts.json"
        self.accounts.parent.mkdir(parents=True, exist_ok=True)
        self.accounts.write_text(
            json.dumps(
                {
                    "formatVersion": 3,
                    "accounts": [
                        {
                            "active": True,
                            "type": "MSA",
                            "profile": {"name": "LicensedPlayer", "id": "12345678-1234-5678-1234-567812345678"},
                            "utoken": {"access_token": "active-token-fixture"},
                        },
                        {
                            "active": False,
                            "type": "MSA",
                            "profile": {"name": "OtherPlayer", "id": "22345678-1234-5678-1234-567812345678"},
                            "utoken": {"access_token": "inactive-token-must-not-be-copied"},
                        },
                    ],
                }
            ),
            encoding="utf-8",
        )
        (self.source / "prismlauncher.cfg").write_text(
            "[General]\nLanguage=ja\nProxyPass=private-source-secret\n",
            encoding="utf-8",
        )
        (self.instance / "instance.cfg").write_text("[General]\nName=fixture\n", encoding="utf-8")
        (self.instance / ".rs-fabric-goal-m1-instance").write_text("marked\n", encoding="utf-8")
        self.minecraft_data = self.instance / "minecraft"
        self.minecraft_data.mkdir()
        (self.minecraft_data / "config").mkdir()
        (self.minecraft_data / "config" / "required-mod-config.toml").write_text("keep", encoding="utf-8")
        for name in (
            "saves",
            "backups",
            "screenshots",
            "logs",
            "crash-reports",
            "server-resource-packs",
            "resourcepacks",
            "shaderpacks",
        ):
            excluded = self.minecraft_data / name
            excluded.mkdir()
            (excluded / "user-data-marker").write_text("exclude", encoding="utf-8")
        for name in ("options.txt", "optionsof.txt", "optionsshaders.txt", "servers.dat", "servers.dat_old"):
            (self.minecraft_data / name).write_text("exclude", encoding="utf-8")
        for name in ("assets", "libraries", "meta", "cache"):
            cache = self.source / name
            cache.mkdir()
            (cache / "cache-fixture").write_text(name, encoding="utf-8")
        asset_indexes = self.source / "assets" / "indexes"
        asset_indexes.mkdir()
        (asset_indexes / "5.json").write_text("source-index", encoding="utf-8")
        asset_object = self.source / "assets" / "objects" / "ab"
        asset_object.mkdir(parents=True)
        (asset_object / "asset-hash").write_text("source-asset", encoding="utf-8")
        library = self.source / "libraries" / "org" / "example"
        library.mkdir(parents=True)
        (library / "fixture.jar").write_text("source-library", encoding="utf-8")
        (self.source / "metacache").write_text("metacache", encoding="utf-8")
        self.destination = self.root / "persistent-cache" / "prism-data"

    def tearDown(self):
        self.temporary_directory.cleanup()

    def test_stages_only_active_account_and_test_instance_with_read_only_cache_links(self):
        original_accounts = self.accounts.read_bytes()

        staged = private_prism.stage_private_prism_root(
            self.source, self.instance_id, self.destination, "LicensedPlayer"
        )

        self.assertEqual(staged, self.destination)
        staged_accounts_path = staged / "accounts.json"
        self.assertEqual(staged_accounts_path.stat().st_mode & 0o777, 0o600)
        staged_accounts = json.loads(staged_accounts_path.read_text(encoding="utf-8"))
        self.assertEqual(len(staged_accounts["accounts"]), 1)
        self.assertEqual(staged_accounts["accounts"][0]["profile"]["name"], "LicensedPlayer")
        self.assertNotIn("inactive-token-must-not-be-copied", staged_accounts_path.read_text(encoding="utf-8"))
        settings_path = staged / "prismlauncher.cfg"
        self.assertEqual(settings_path.stat().st_mode & 0o777, 0o600)
        settings = settings_path.read_text(encoding="utf-8")
        self.assertEqual(settings, private_prism.PRIVATE_LAUNCHER_SETTINGS)
        self.assertNotIn("private-source-secret", settings)
        staged_instance = staged / "instances" / self.instance_id
        self.assertTrue((staged_instance / ".rs-fabric-goal-m1-instance").is_file())
        self.assertFalse(staged_instance.is_symlink())
        self.assertEqual((staged_instance / "instance.cfg").read_text(encoding="utf-8"), "[General]\nName=fixture\n")
        self.assertEqual(
            (staged_instance / "minecraft" / "config" / "required-mod-config.toml").read_text(
                encoding="utf-8"
            ),
            "keep",
        )
        for name in (
            "saves",
            "backups",
            "screenshots",
            "logs",
            "crash-reports",
            "server-resource-packs",
            "resourcepacks",
            "shaderpacks",
            "options.txt",
            "optionsof.txt",
            "optionsshaders.txt",
            "servers.dat",
            "servers.dat_old",
        ):
            with self.subTest(excluded_game_data=name):
                self.assertFalse((staged_instance / "minecraft" / name).exists())
        for name in ("assets", "libraries"):
            with self.subTest(name=name):
                self.assertTrue((staged / name).is_dir())
                self.assertFalse((staged / name).is_symlink())
                self.assertTrue((staged / name / "cache-fixture").is_symlink())
                self.assertEqual(
                    (staged / name / "cache-fixture").resolve(),
                    (self.source / name / "cache-fixture").resolve(),
                )
        staged_index = staged / "assets" / "indexes" / "5.json"
        self.assertFalse(staged_index.is_symlink())
        staged_index.write_text("private-index-update", encoding="utf-8")
        self.assertEqual((self.source / "assets" / "indexes" / "5.json").read_text(), "source-index")
        staged_asset = staged / "assets" / "objects" / "ab" / "asset-hash"
        self.assertTrue(staged_asset.is_symlink())
        staged_asset.unlink()
        staged_asset.write_text("private-asset-update", encoding="utf-8")
        self.assertEqual(
            (self.source / "assets" / "objects" / "ab" / "asset-hash").read_text(),
            "source-asset",
        )
        (staged / "assets" / "objects" / "ab" / "new-asset").write_text(
            "private-new-asset", encoding="utf-8"
        )
        self.assertFalse((self.source / "assets" / "objects" / "ab" / "new-asset").exists())
        staged_library = staged / "libraries" / "org" / "example" / "fixture.jar"
        self.assertTrue(staged_library.is_symlink())
        staged_library.unlink()
        staged_library.write_text("private-library-update", encoding="utf-8")
        self.assertEqual(
            (self.source / "libraries" / "org" / "example" / "fixture.jar").read_text(),
            "source-library",
        )
        for name in ("meta", "cache"):
            with self.subTest(name=name):
                self.assertFalse((staged / name).is_symlink())
                self.assertEqual(
                    (staged / name / "cache-fixture").read_text(encoding="utf-8"), name
                )
                self.assertNotEqual((staged / name).resolve(), (self.source / name).resolve())
        self.assertFalse((staged / "metacache").is_symlink())
        self.assertEqual((staged / "metacache").read_text(encoding="utf-8"), "metacache")
        self.assertNotEqual((staged / "metacache").resolve(), (self.source / "metacache").resolve())
        (staged / "meta" / "private-update-test").write_text("private", encoding="utf-8")
        self.assertFalse((self.source / "meta" / "private-update-test").exists())
        self.assertEqual(self.accounts.read_bytes(), original_accounts)

    def test_rejects_a_destination_inside_the_source_root(self):
        with self.assertRaisesRegex(ValueError, "outside the source Prism root"):
            private_prism.stage_private_prism_root(
                self.source,
                self.instance_id,
                self.source / "isolated",
                "LicensedPlayer",
            )

    def test_rejects_an_unexpected_profile_before_creating_the_private_root(self):
        with self.assertRaisesRegex(RuntimeError, "does not match"):
            private_prism.stage_private_prism_root(
                self.source, self.instance_id, self.destination, "DifferentPlayer"
            )
        self.assertFalse(self.destination.exists())

    def test_rejects_symlinks_inside_the_test_instance(self):
        outside = self.root / "outside"
        outside.write_text("must not be copied", encoding="utf-8")
        (self.instance / "outside-link").symlink_to(outside)
        with self.assertRaisesRegex(RuntimeError, "must not contain symlinks"):
            private_prism.stage_private_prism_root(
                self.source, self.instance_id, self.destination, "LicensedPlayer"
            )
        self.assertFalse(self.destination.exists())

    def test_rejects_nested_file_symlink_in_writable_cache(self):
        outside = self.root / "outside-cache-file"
        outside.write_text("must not be copied", encoding="utf-8")
        nested_cache = self.source / "meta" / "nested"
        nested_cache.mkdir()
        (nested_cache / "outside-link").symlink_to(outside)

        with self.assertRaisesRegex(RuntimeError, "writable Prism cache contains a symlink"):
            private_prism.stage_private_prism_root(
                self.source, self.instance_id, self.destination, "LicensedPlayer"
            )

        self.assertFalse(self.destination.exists())
        self.assertEqual(outside.read_text(encoding="utf-8"), "must not be copied")

    def test_rejects_nested_directory_symlink_in_writable_cache(self):
        outside = self.root / "outside-cache-directory"
        outside.mkdir()
        (outside / "private-data").write_text("must not be copied", encoding="utf-8")
        (self.source / "cache" / "outside-link").symlink_to(outside, target_is_directory=True)

        with self.assertRaisesRegex(RuntimeError, "writable Prism cache contains a symlink"):
            private_prism.stage_private_prism_root(
                self.source, self.instance_id, self.destination, "LicensedPlayer"
            )

        self.assertFalse(self.destination.exists())
        self.assertEqual((outside / "private-data").read_text(encoding="utf-8"), "must not be copied")

    def test_rejects_a_symlinked_account_file(self):
        real_accounts = self.root / "accounts-real.json"
        real_accounts.write_bytes(self.accounts.read_bytes())
        self.accounts.unlink()
        self.accounts.symlink_to(real_accounts)
        with self.assertRaisesRegex(RuntimeError, "source Prism root"):
            private_prism.stage_private_prism_root(
                self.source, self.instance_id, self.destination, "LicensedPlayer"
            )
        self.assertFalse(self.destination.exists())

    def test_rejects_a_symlinked_instance_directory(self):
        instances = self.source / "instances"
        moved_instances = self.source / "instances-real"
        instances.rename(moved_instances)
        instances.symlink_to(moved_instances, target_is_directory=True)
        with self.assertRaisesRegex(RuntimeError, "source Prism root"):
            private_prism.stage_private_prism_root(
                self.source, self.instance_id, self.destination, "LicensedPlayer"
            )
        self.assertFalse(self.destination.exists())

    def test_flatpak_mounts_source_read_only_and_private_data_root_writable(self):
        self.destination.mkdir(parents=True)
        options = private_prism.prism_filesystem_options(self.source, self.destination)
        self.assertEqual(
            options,
            (
                f"--filesystem={self.source.resolve() / 'assets'}:ro",
                f"--filesystem={self.source.resolve() / 'libraries'}:ro",
                f"--filesystem={self.destination.resolve()}",
            ),
        )

    def test_rejects_temporary_root_under_tmp(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            # Exercise the path guard without creating anything under /tmp.
            # resolve() resolves the non-existent leaf as well.
            target = Path("/tmp") / Path(temporary_directory).name / "prism-data"
            with self.assertRaisesRegex(ValueError, "persistent storage"):
                private_prism.stage_private_prism_root(
                    self.source, self.instance_id, target, "LicensedPlayer"
                )


if __name__ == "__main__":
    unittest.main()

import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
import zipfile
from contextlib import contextmanager
from unittest import mock


SCRIPT = Path(__file__).with_name("minecraft_1_20_1_client.py")
SPEC = importlib.util.spec_from_file_location("minecraft_1_20_1_client", SCRIPT)
client = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(client)


@contextmanager
def persistent_temporary_directory():
    base = Path(__file__).resolve().parent / ".minecraft-client-test-tmp"
    base.mkdir(exist_ok=True)
    try:
        with tempfile.TemporaryDirectory(dir=base) as temporary_directory:
            yield Path(temporary_directory)
    finally:
        try:
            base.rmdir()
        except OSError:
            pass


class MojangArtifactValidationTests(unittest.TestCase):
    def test_download_urls_must_use_an_allowed_https_origin(self):
        accepted = (
            "https://launchermeta.mojang.com/mc/game/version_manifest_v2.json",
            "https://resources.download.minecraft.net/ab/0123456789abcdef",
            "https://libraries.minecraft.net/org/example/example.jar",
        )
        for url in accepted:
            with self.subTest(url=url):
                self.assertEqual(client.checked_url(url), url)

        rejected = (
            "http://launchermeta.mojang.com/version_manifest_v2.json",
            "https://untrusted.example/version_manifest_v2.json",
            "https://launchermeta.mojang.com.evil.example/version_manifest_v2.json",
            "https://user@launchermeta.mojang.com/version_manifest_v2.json",
            "https://launchermeta.mojang.com:444/version_manifest_v2.json",
            "https://launchermeta.mojang.com/version_manifest_v2.json#fragment",
        )
        for url in rejected:
            with self.subTest(url=url), self.assertRaises(ValueError):
                client.checked_url(url)

    def test_artifact_paths_reject_traversal_and_symlink_escape(self):
        with persistent_temporary_directory() as temporary_directory:
            root = temporary_directory / "cache"
            root.mkdir()
            for relative in ("../escape", "/absolute", "", "nested/../../escape"):
                with self.subTest(relative=relative), self.assertRaises(ValueError):
                    client.safe_relative_path(root, relative)

            outside = temporary_directory / "outside"
            outside.mkdir()
            (root / "linked").symlink_to(outside, target_is_directory=True)
            with self.assertRaisesRegex(ValueError, "escaped its cache root"):
                client.safe_relative_path(root, "linked/artifact.jar")

    def test_persistent_directories_reject_tmp_and_symlink_roots(self):
        with persistent_temporary_directory() as temporary_directory:
            with self.assertRaisesRegex(ValueError, "persistent storage"):
                client.persistent_directory(Path("/tmp") / "rs-fabric-client-test", "cache")

            real = temporary_directory / "real"
            alias = temporary_directory / "alias"
            real.mkdir()
            alias.symlink_to(real, target_is_directory=True)
            with self.assertRaisesRegex(ValueError, "must not be a symlink"):
                client.persistent_directory(alias, "cache")

    def test_download_size_metadata_is_validated_before_network_access(self):
        with persistent_temporary_directory() as temporary_directory:
            destination = temporary_directory / "artifact.jar"
            with self.assertRaisesRegex(ValueError, "40 hexadecimal"):
                client.download_checked(
                    "https://libraries.minecraft.net/example.jar",
                    destination,
                    expected_sha1="bad",
                )
            with self.assertRaisesRegex(ValueError, "nonnegative integer"):
                client.download_checked(
                    "https://libraries.minecraft.net/example.jar",
                    destination,
                    expected_size=True,
                )


class MinecraftLauncherMetadataTests(unittest.TestCase):
    def test_offline_player_uuid_matches_minecraft_v3_uuid_construction(self):
        self.assertEqual(
            client.offline_player_uuid("RSFabricM2"),
            "6062fcb5-9f93-3bed-9390-35c764dfc579",
        )

    def test_launcher_rules_apply_in_order_and_match_linux(self):
        rules = [
            {"action": "allow", "os": {"name": "windows"}},
            {"action": "allow", "os": {"name": "linux", "arch": "x86_64"}},
            {"action": "disallow", "os": {"name": "linux", "arch": "aarch64"}},
        ]
        self.assertTrue(client.rules_allow(rules, {}))
        self.assertFalse(client.rules_allow(rules, {}, os_arch="aarch64"))
        self.assertFalse(
            client.rules_allow(
                [{"action": "allow", "features": {"has_custom_resolution": True}}],
                {"has_custom_resolution": False},
            )
        )
        self.assertTrue(client.rules_allow([], {}))

    def test_argument_substitution_rejects_unknown_placeholders(self):
        with self.assertRaisesRegex(ValueError, "unrecognized Minecraft launch placeholder"):
            client.substitute_arguments(["-Dnative=${unknown}"], {})

    def test_library_parser_separates_modern_linux_native_artifacts_from_classpath(self):
        def artifact(path):
            return {
                "path": path,
                "url": "https://libraries.minecraft.net/" + path,
                "sha1": "0" * 40,
                "size": 1,
            }

        linux_rule = [{"action": "allow", "os": {"name": "linux"}}]
        windows_rule = [{"action": "allow", "os": {"name": "windows"}}]
        libraries = [
            {
                "name": "org.example:base:1.0",
                "downloads": {"artifact": artifact("org/example/base/1.0/base-1.0.jar")},
            },
            {
                "name": "org.lwjgl:lwjgl:3.3.1:natives-linux",
                "rules": linux_rule,
                "downloads": {
                    "artifact": artifact("org/lwjgl/lwjgl/3.3.1/lwjgl-3.3.1-natives-linux.jar")
                },
            },
            {
                "name": "org.lwjgl:lwjgl:3.3.1:natives-linux-arm64",
                "rules": linux_rule,
                "downloads": {
                    "artifact": artifact(
                        "org/lwjgl/lwjgl/3.3.1/lwjgl-3.3.1-natives-linux-arm64.jar"
                    )
                },
            },
            {
                "name": "org.lwjgl:lwjgl:3.3.1:natives-windows",
                "rules": windows_rule,
                "downloads": {
                    "artifact": artifact("org/lwjgl/lwjgl/3.3.1/lwjgl-3.3.1-natives-windows.jar")
                },
            },
            {
                "name": "org.example:legacy:1.0",
                "natives": {"linux": "natives-linux-${arch}"},
                "downloads": {
                    "artifact": artifact("org/example/legacy/1.0/legacy-1.0.jar"),
                    "classifiers": {
                        "natives-linux-64": artifact(
                            "org/example/legacy/1.0/legacy-1.0-natives-linux-64.jar"
                        )
                    },
                },
            },
        ]
        version = {
            "libraries": libraries,
            "downloads": {
                "client": {
                    "url": "https://piston-data.mojang.com/client.jar",
                    "sha1": "1" * 40,
                    "size": 1,
                }
            },
        }
        with persistent_temporary_directory() as temporary_directory:
            with mock.patch.object(
                client,
                "download_checked",
                side_effect=lambda _url, destination, **_kwargs: Path(destination),
            ):
                artifact_paths, native_archives, client_jar = client.download_libraries(
                    temporary_directory / "cache", version
                )

        self.assertEqual(
            [path.name for path in artifact_paths],
            ["base-1.0.jar", "legacy-1.0.jar"],
        )
        self.assertEqual(
            [path.name for path in native_archives],
            ["lwjgl-3.3.1-natives-linux.jar", "legacy-1.0-natives-linux-64.jar"],
        )
        self.assertEqual(client_jar.name, "1.20.1.jar")

    def test_launch_command_is_offline_and_loopback_only(self):
        with persistent_temporary_directory() as root:
            jdk = root / "jdk"
            java = jdk / "bin" / "java"
            java.parent.mkdir(parents=True)
            java.write_text("#!/bin/sh\nexit 0\n", encoding="ascii")
            java.chmod(0o755)
            cache = root / "cache"
            cache.mkdir()
            temp_directory = root / "tmp"
            temp_directory.mkdir()
            natives = root / "natives"
            natives.mkdir()
            game = root / "game"
            library = root / "library.jar"
            jar = root / "client.jar"
            library.touch()
            jar.touch()
            version = {
                "assetIndex": {"id": "5"},
                "mainClass": "net.minecraft.client.main.Main",
                "arguments": {
                    "jvm": ["-Djava.library.path=${natives_directory}", "-cp", "${classpath}"],
                    "game": [
                        "--gameDir",
                        "${game_directory}",
                        "--username",
                        "${auth_player_name}",
                        "--uuid",
                        "${auth_uuid}",
                        {
                            "rules": [
                                {"action": "allow", "features": {"has_quick_plays_support": True}}
                            ],
                            "value": ["--quickPlayPath", "${quickPlayPath}"],
                        },
                        {
                            "rules": [
                                {"action": "allow", "features": {"is_quick_play_multiplayer": True}}
                            ],
                            "value": ["--quickPlayMultiplayer", "${quickPlayMultiplayer}"],
                        },
                    ],
                },
            }
            command = client.launch_command(
                jdk17_home=jdk,
                cache_root=cache,
                game_directory=game,
                temp_directory=temp_directory,
                native_directory=natives,
                version=version,
                artifact_paths=[library],
                client_jar=jar,
                username="RSFabricM2",
                host="127.0.0.1",
                port=25565,
            )
            self.assertEqual(command[0], str(java))
            self.assertIn(f"-Djava.io.tmpdir={temp_directory}", command)
            self.assertIn(f"-Djna.tmpdir={temp_directory}", command)
            self.assertIn("--uuid", command)
            self.assertIn("6062fcb5-9f93-3bed-9390-35c764dfc579", command)
            self.assertEqual(
                command[command.index("--quickPlayMultiplayer") + 1], "127.0.0.1:25565"
            )
            self.assertEqual(
                command[command.index("--quickPlayPath") + 1], str(game.resolve() / "quickPlayLog.json")
            )
            self.assertNotIn("--server", command)
            self.assertNotIn("--port", command)
            self.assertIn(str(jar), command[command.index("-cp") + 1])
            self.assertEqual(command[command.index("--gameDir") + 1], str(game.resolve()))

            for host, port in (("localhost", 25565), ("127.0.0.2", 25565), ("0.0.0.0", 25565)):
                with self.subTest(host=host), self.assertRaisesRegex(ValueError, "loopback"):
                    client.launch_command(
                        jdk17_home=jdk,
                        cache_root=cache,
                        game_directory=root / "game-invalid",
                        temp_directory=temp_directory,
                        native_directory=natives,
                        version=version,
                        artifact_paths=[library],
                        client_jar=jar,
                        username="RSFabricM2",
                        host=host,
                        port=port,
                    )

    def test_assets_with_duplicate_hashes_download_once(self):
        with persistent_temporary_directory() as temporary_directory:
            cache = temporary_directory / "cache"
            index_path = cache / "assets" / "indexes" / "5.json"
            index_path.parent.mkdir(parents=True)
            content = b"same official asset"
            digest = hashlib.sha1(content).hexdigest()
            index = {
                "objects": {
                    "sounds/a.ogg": {"hash": digest, "size": len(content)},
                    "sounds/b.ogg": {"hash": digest, "size": len(content)},
                }
            }
            index_bytes = (json.dumps(index) + "\n").encode("utf-8")
            index_path.write_bytes(index_bytes)
            descriptor = {
                "id": "5",
                "url": "https://piston-meta.mojang.com/index.json",
                "sha1": hashlib.sha1(index_bytes).hexdigest(),
                "size": len(index_bytes),
                "totalSize": 2 * len(content),
            }
            destinations = []

            def fake_download(_url, destination, **_kwargs):
                destinations.append(Path(destination))
                return Path(destination)

            with mock.patch.object(client, "download_checked", side_effect=fake_download):
                asset_index, result_path, logical_asset_count = client.prepare_assets(
                    cache, {"assetIndex": descriptor}
                )

            self.assertEqual(asset_index, "5")
            self.assertEqual(result_path, index_path)
            self.assertEqual(logical_asset_count, 2)
            self.assertEqual(len(destinations), 2)  # index plus one unique hash
            self.assertEqual(destinations[1].name, digest)

    def test_native_extraction_rejects_existing_symlink_destination(self):
        with persistent_temporary_directory() as root:
            archive = root / "native.jar"
            natives = root / "natives"
            natives.mkdir()
            outside = root / "outside.so"
            outside.write_bytes(b"leave unchanged")
            (natives / "libprobe.so").symlink_to(outside)
            with zipfile.ZipFile(archive, "w") as jar:
                jar.writestr("natives/libprobe.so", b"official library")

            with self.assertRaisesRegex(RuntimeError, "symlinked official native"):
                client.extract_natives([archive], natives)
            self.assertEqual(outside.read_bytes(), b"leave unchanged")


if __name__ == "__main__":
    unittest.main()

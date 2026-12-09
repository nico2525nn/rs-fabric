"""The helpers shared by the verification scripts."""

import argparse
import hashlib
import json
import os
import socket
import tempfile
import unittest
from pathlib import Path

import harness


class _Process:
    def __init__(self, returncode: int | None = None) -> None:
        self.returncode = returncode

    def poll(self) -> int | None:
        return self.returncode


class TemporaryDirectoryTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()


class HashTest(TemporaryDirectoryTest):
    def test_hashes_within_a_bound_and_checks_a_pin(self) -> None:
        path = self.root / "artifact.jar"
        path.write_bytes(b"x" * 10)
        digest = hashlib.sha256(b"x" * 10).hexdigest()
        self.assertEqual(digest, harness.sha256_file(path, 10))
        with self.assertRaisesRegex(RuntimeError, "evidence bound"):
            harness.sha256_file(path, 9)
        self.assertEqual(digest, harness.require_pinned(path, digest, "frontend"))
        self.assertEqual(digest, harness.require_pinned(path, None, "frontend"))
        with self.assertRaisesRegex(ValueError, "hash mismatch"):
            harness.require_pinned(path, "0" * 64, "frontend")
        (self.root / "link").symlink_to(path)
        for unsafe in (self.root / "link", self.root / "missing", self.root):
            with self.subTest(unsafe=unsafe), self.assertRaisesRegex(ValueError, "missing or unsafe"):
                harness.require_pinned(unsafe, None, "frontend")


class IdentityTest(unittest.TestCase):
    def test_offline_player_uuid_matches_minecraft_v3_construction(self) -> None:
        self.assertEqual("6062fcb5-9f93-3bed-9390-35c764dfc579", str(harness.offline_player_uuid("RSFabricM2")))

    def test_a_reserved_port_can_be_bound(self) -> None:
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", harness.reserve_port()))

    def test_loads_a_sibling_script_by_file_name(self) -> None:
        module = harness.load_script("create_artifact.py", "harness_loaded_create_artifact")
        self.assertEqual("harness_loaded_create_artifact", module.__name__)


class DirectoryTest(TemporaryDirectoryTest):
    def test_persistent_directories_reject_tmp_and_symlinks(self) -> None:
        with self.assertRaisesRegex(ValueError, "persistent storage"):
            harness.persistent_directory(Path("/tmp") / "rs-fabric-harness-test", "cache")
        (self.root / "real").mkdir()
        (self.root / "alias").symlink_to(self.root / "real", target_is_directory=True)
        with self.assertRaisesRegex(ValueError, "must not be a symlink"):
            harness.persistent_directory(self.root / "alias", "cache")

    def test_persistent_directories_are_created(self) -> None:
        base = Path(__file__).resolve().parent
        if Path("/tmp") in base.parents:
            self.skipTest("the checkout itself is under /tmp")
        with tempfile.TemporaryDirectory(dir=base) as directory:
            created = harness.persistent_directory(Path(directory) / "a" / "b", "cache")
            self.assertTrue(created.is_dir())


@unittest.skipUnless(Path("/proc/self/stat").exists(), "needs Linux /proc")
class ProcessGroupTest(unittest.TestCase):
    def test_lists_the_current_group(self) -> None:
        self.assertIn(os.getpid(), harness.process_group_members(os.getpgrp()))
        self.assertEqual([], harness.process_group_members(-1))


class LogTest(TemporaryDirectoryTest):
    def test_waits_for_every_marker(self) -> None:
        log = self.root / "server.log"
        self.assertEqual("", harness.read_log(log))
        log.write_text("READY one\nREADY two\n", encoding="utf-8")
        self.assertIn("two", harness.wait_for_log(log, _Process(), ["one", "two"], 1, "server"))

    def test_names_an_exit_or_a_timeout(self) -> None:
        log = self.root / "server.log"
        with self.assertRaisesRegex(RuntimeError, "server exited 3 before"):
            harness.wait_for_log(log, _Process(3), ["READY"], 1, "server")
        with self.assertRaisesRegex(TimeoutError, "did not emit"):
            harness.wait_for_log(log, _Process(), ["READY"], 0.01, "server")

    def test_waits_for_a_barrier_file(self) -> None:
        ready = self.root / "ready"
        with self.assertRaisesRegex(RuntimeError, "client exited 1 before creating"):
            harness.wait_for_file(ready, _Process(1), 1, "client")
        with self.assertRaisesRegex(TimeoutError, "did not create"):
            harness.wait_for_file(ready, _Process(), 0.01, "client")
        ready.touch()
        harness.wait_for_file(ready, _Process(1), 1, "client")

    def test_marker_fields_must_be_unique_pairs(self) -> None:
        self.assertEqual({"a": "1", "b": ""}, harness.marker_fields("M a=1 b=", "M "))
        for line in ("X a=1", "M a", "M a=1 a=2", "M =1"):
            with self.subTest(line=line), self.assertRaises(ValueError):
                harness.marker_fields(line, "M ")


class FixtureTest(TemporaryDirectoryTest):
    def test_server_properties_are_pinned_to_loopback(self) -> None:
        path = self.root / "server.properties"
        path.write_text("#c\nlevel-name=w\nserver-port=1\n\nenable-rcon=true\n", encoding="utf-8")
        harness.update_server_properties(path, 25000)
        lines = path.read_text(encoding="utf-8").splitlines()
        self.assertEqual(["#c", "level-name=w", "server-port=25000", "", "enable-rcon=false"], lines[:5])
        self.assertEqual({"online-mode=true", "enable-query=false", "server-ip=127.0.0.1"}, set(lines[5:]))
        path.write_text("server-ip=a\nserver-ip=b\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "duplicate"):
            harness.update_server_properties(path, 1)

    def test_copies_an_installed_server_with_the_new_frontend(self) -> None:
        source = self.root / "source"
        for name in harness.FIXTURE_INPUTS:
            if name in ("libraries", "mods"):
                (source / name).mkdir(parents=True)
            else:
                source.mkdir(exist_ok=True)
                (source / name).write_text(name, encoding="utf-8")
        (source / "mods" / "rs-fabric-frontend-0.0.1.jar").touch()
        jar = self.root / "rs-fabric-frontend-0.1.0.jar"
        jar.write_bytes(b"new")
        mods = harness.copy_server_fixture(source, self.root / "copy", ("marker", "mine\n"), jar)
        self.assertEqual(["rs-fabric-frontend-0.1.0.jar"], [path.name for path in mods.iterdir()])
        self.assertEqual("mine\n", (self.root / "copy" / "marker").read_text(encoding="ascii"))
        with self.assertRaisesRegex(ValueError, "missing required inputs"):
            harness.copy_server_fixture(self.root / "empty", self.root / "other", ("m", ""), jar)

    def test_new_reports_are_bounded_and_never_overwritten(self) -> None:
        path = self.root / "report.json"
        with self.assertRaisesRegex(RuntimeError, "byte bound"):
            harness.write_new_json(path, {"a": "x" * 100}, 10)
        self.assertFalse(path.exists())
        harness.write_new_json(path, {"a": 1}, 100)
        self.assertEqual({"a": 1}, json.loads(path.read_text(encoding="utf-8")))
        with self.assertRaises(FileExistsError):
            harness.write_new_json(path, {}, 100)

    def test_server_arguments_are_all_required_paths(self) -> None:
        parser = argparse.ArgumentParser()
        harness.add_server_arguments(parser)
        names = ("runtime", "server-template", "artifact-directory", "java-home", "evidence-directory")
        parsed = parser.parse_args([part for name in names for part in (f"--{name}", name)])
        self.assertEqual(Path("java-home"), parsed.java_home)


if __name__ == "__main__":
    unittest.main()

import contextlib
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest


script_path = Path(__file__).with_name("m1-full-java-smoke.py")
script_spec = importlib.util.spec_from_file_location("m1_full_java_smoke", script_path)
script_module = importlib.util.module_from_spec(script_spec)
script_spec.loader.exec_module(script_module)


class MarkedFrontendFixtureStagingTest(unittest.TestCase):
    def setUp(self):
        self.temporary_directory = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary_directory.name)
        self.fixture = self.root / "fixture"
        self.mods = self.fixture / "mods"
        self.mods.mkdir(parents=True)
        self.marker = self.fixture / script_module.FIXTURE_MARKER
        self.marker.write_text(script_module.FIXTURE_MARKER_CONTENT, encoding="utf-8")
        self.source = self.root / script_module.FRONTEND_MOD_FILENAME
        self.source.write_bytes(b"current frontend artifact")
        self.target = self.mods / script_module.FRONTEND_MOD_FILENAME

    def tearDown(self):
        self.temporary_directory.cleanup()

    def test_replaces_stale_frontend_jar_inside_the_marked_fixture(self):
        self.target.write_bytes(b"stale frontend artifact")

        digest = script_module.stage_marked_frontend_fixture_mod(
            self.source, self.fixture
        )

        self.assertEqual(self.target.read_bytes(), self.source.read_bytes())
        self.assertEqual(digest, script_module.sha256_file(self.source))

    def test_keeps_an_already_current_frontend_jar(self):
        self.target.write_bytes(self.source.read_bytes())

        digest = script_module.stage_marked_frontend_fixture_mod(
            self.source, self.fixture
        )

        self.assertEqual(self.target.read_bytes(), self.source.read_bytes())
        self.assertEqual(digest, script_module.sha256_file(self.source))

    def test_refuses_to_refresh_an_unmarked_fixture(self):
        self.target.write_bytes(b"stale frontend artifact")
        self.marker.write_text("unexpected fixture", encoding="utf-8")

        with self.assertRaisesRegex(RuntimeError, "outside the marked M1 fixture"):
            script_module.stage_marked_frontend_fixture_mod(self.source, self.fixture)

        self.assertEqual(self.target.read_bytes(), b"stale frontend artifact")

    def test_rejects_symlinks_and_unexpected_frontend_versions(self):
        self.target.symlink_to(self.source)
        with self.assertRaisesRegex(RuntimeError, "unsafe frontend mod path"):
            script_module.stage_marked_frontend_fixture_mod(self.source, self.fixture)
        self.target.unlink()

        unexpected = self.mods / "rs-fabric-frontend-0.2.0.jar"
        unexpected.write_bytes(b"another frontend version")
        self.target.write_bytes(b"stale frontend artifact")
        with self.assertRaisesRegex(RuntimeError, "unexpected frontend mod version"):
            script_module.stage_marked_frontend_fixture_mod(self.source, self.fixture)
        self.assertEqual(self.target.read_bytes(), b"stale frontend artifact")


class FakeStdin:
    def __init__(self, server):
        self.server = server
        self.commands = []
        self.load_checks = 0

    def write(self, value):
        command = value.rstrip("\n")
        self.commands.append(command)
        if command.startswith("forceload remove "):
            if self.server.unload_succeeds:
                self.server.force_loaded = False
        elif command.startswith("forceload add "):
            _prefix, _add, block_x, block_z = command.split()
            self.server.force_loaded = True
            self.server.lines.append(
                f"[Server thread/INFO]: Marked chunk [{int(block_x) // 16}, {int(block_z) // 16}] "
                "in minecraft:overworld to be force loaded"
            )
        elif command.startswith("execute unless loaded "):
            self.server.unloaded_checks += 1
            if not self.server.force_loaded:
                marker = command.rsplit(" ", 1)[1]
                self.server.lines.append(f"[Server thread/INFO]: {marker}")
        elif command.startswith("execute if loaded "):
            self.load_checks += 1
            if self.server.force_loaded and self.server.loaded_after_checks == self.load_checks:
                marker = command.rsplit(" ", 1)[1]
                self.server.lines.append(f"[Server thread/INFO]: {marker}")

    def flush(self):
        pass


class FakeProcess:
    def __init__(self, server):
        self.stdin = FakeStdin(server)

    def poll(self):
        return None


class FakeServer:
    def __init__(self, loaded_after_checks=3, unload_succeeds=True):
        self.lines = []
        self.loaded_after_checks = loaded_after_checks
        self.unload_succeeds = unload_succeeds
        self.force_loaded = True
        self.unloaded_checks = 0
        self.process = FakeProcess(self)


class ProbeChunkLoadingTest(unittest.TestCase):
    def test_loads_the_shared_invalid_protocol_probe_helpers(self):
        helpers = script_module.load_invalid_packet_probes()

        self.assertTrue(callable(helpers.run_invalid_packet_probes))

    def test_maps_negative_block_coordinates_to_minecraft_chunk_coordinates(self):
        self.assertEqual((9, -18), script_module.probe_chunk_coordinates("151 90 -279"))
        self.assertEqual((-1, 0), script_module.probe_chunk_coordinates("-16 90 15"))
        self.assertEqual((32, -48), script_module.probe_chunk_coordinates("512 90 -768"))

    def test_forceload_uses_the_chunk_origin_in_block_coordinates(self):
        self.assertEqual((144, -288), script_module.probe_chunk_origin_coordinates("151 90 -279"))

    def test_maps_probe_chunk_to_the_correct_region_file_including_negative_coordinates(self):
        self.assertEqual((1, -2), script_module.probe_region_coordinates("512 90 -768"))
        self.assertEqual("r.1.-2.mca", script_module.probe_region_file_name("512 90 -768"))
        self.assertEqual((-1, -1), script_module.probe_region_coordinates("-1 90 -1"))
        self.assertEqual("r.-1.-1.mca", script_module.probe_region_file_name("-1 90 -1"))
        self.assertEqual((-1, 0), script_module.probe_region_coordinates("-512 90 0"))

    def test_force_loads_then_retries_until_probe_position_is_loaded(self):
        server = FakeServer()
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            marker = script_module.ensure_probe_chunk_loaded(
                server,
                cycle=2,
                retry_interval=0.01,
                timeout=1,
            )

        self.assertEqual("RS_FABRIC_M1_PROBE_CHUNK_LOADED_2", marker)
        self.assertEqual("forceload remove 512 -768", server.process.stdin.commands[0])
        self.assertIn("execute unless loaded 512 90 -768", server.process.stdin.commands[1])
        self.assertEqual("forceload add 512 -768", server.process.stdin.commands[2])
        self.assertEqual(3, server.process.stdin.load_checks)
        self.assertIn(f"say {marker}", server.process.stdin.commands[-1])
        self.assertIn(marker, server.lines[-1])

    def test_refuses_to_reuse_a_probe_chunk_that_stays_loaded(self):
        server = FakeServer(unload_succeeds=False)
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            with self.assertRaisesRegex(TimeoutError, "was unloaded"):
                script_module.ensure_probe_chunk_loaded(
                    server,
                    cycle=1,
                    retry_interval=0.01,
                    timeout=0.12,
                )

        self.assertEqual(0, server.process.stdin.load_checks)
        self.assertGreaterEqual(server.unloaded_checks, 2)

    def test_does_not_report_loaded_when_the_chunk_never_loads(self):
        server = FakeServer(loaded_after_checks=None)
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            with self.assertRaisesRegex(TimeoutError, "did not confirm the persistence probe position was loaded"):
                script_module.ensure_probe_chunk_loaded(
                    server,
                    cycle=1,
                    retry_interval=0.01,
                    timeout=0.12,
                )

        self.assertGreaterEqual(server.process.stdin.load_checks, 2)
        self.assertNotIn("RS_FABRIC_M1_PROBE_CHUNK_LOADED_1", "\n".join(server.lines))


if __name__ == "__main__":
    unittest.main()

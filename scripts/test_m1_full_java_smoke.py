import contextlib
import importlib.util
import io
from pathlib import Path
import unittest


script_path = Path(__file__).with_name("m1-full-java-smoke.py")
script_spec = importlib.util.spec_from_file_location("m1_full_java_smoke", script_path)
script_module = importlib.util.module_from_spec(script_spec)
script_spec.loader.exec_module(script_module)


class FakeStdin:
    def __init__(self, server):
        self.server = server
        self.commands = []
        self.load_checks = 0

    def write(self, value):
        command = value.rstrip("\n")
        self.commands.append(command)
        if command.startswith("forceload add "):
            self.server.lines.append(
                "[Server thread/INFO]: Marked chunk [0, 0] in minecraft:overworld to be force loaded"
            )
        elif command.startswith("execute if loaded "):
            self.load_checks += 1
            if self.server.loaded_after_checks == self.load_checks:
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
    def __init__(self, loaded_after_checks=3):
        self.lines = []
        self.loaded_after_checks = loaded_after_checks
        self.process = FakeProcess(self)


class ProbeChunkLoadingTest(unittest.TestCase):
    def test_maps_negative_block_coordinates_to_minecraft_chunk_coordinates(self):
        self.assertEqual((9, -18), script_module.probe_chunk_coordinates("151 90 -279"))
        self.assertEqual((-1, 0), script_module.probe_chunk_coordinates("-16 90 15"))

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
        self.assertEqual("forceload add 0 0", server.process.stdin.commands[0])
        self.assertEqual(3, server.process.stdin.load_checks)
        self.assertIn(f"say {marker}", server.process.stdin.commands[-1])
        self.assertIn(marker, server.lines[-1])

    def test_does_not_report_loaded_when_the_chunk_never_loads(self):
        server = FakeServer(loaded_after_checks=None)
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            with self.assertRaisesRegex(TimeoutError, "did not load the persistence probe position"):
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

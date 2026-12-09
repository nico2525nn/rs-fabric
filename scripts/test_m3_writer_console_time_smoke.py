"""Unit checks for the console-time live runner's pure log parsing."""

import importlib.util
import sys
import unittest
from pathlib import Path
from types import ModuleType


def _load() -> ModuleType:
    path = Path(__file__).with_name("m3-writer-console-time-smoke.py")
    spec = importlib.util.spec_from_file_location(path.stem.replace("-", "_"), path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


smoke = _load()

APPLIED = (
    "RS_FABRIC_M3_RUST_WORLD_TIME_APPLIED count=1 sequence={seq} dimension=minecraft:overworld "
    "should_tick_time=true game_before={gb} game_after={ga} day_before={db} day_after={da} "
    "daylight_cycle=true owner=rust java_commit_adapter=true"
)


class ConsoleTimeSmokeParsingTest(unittest.TestCase):
    def test_parses_only_exact_rust_overworld_transitions(self) -> None:
        log = "\n".join(
            [
                APPLIED.format(seq=1, gb=5801, ga=5802, db=5801, da=5802),
                APPLIED.format(seq=2, gb=5802, ga=5803, db=5802, da=5803),
                "RS_FABRIC_M3_RUST_WORLD_TIME_APPLIED count=1 sequence=3 dimension=minecraft:the_nether",
            ]
        )
        rows = smoke.applied_transitions(log)
        self.assertEqual(
            rows,
            [
                {"sequence": 1, "gameBefore": 5801, "gameAfter": 5802, "dayBefore": 5801, "dayAfter": 5802},
                {"sequence": 2, "gameBefore": 5802, "gameAfter": 5803, "dayBefore": 5802, "dayAfter": 5803},
            ],
        )

    def test_console_command_is_the_reviewed_clock_write(self) -> None:
        self.assertEqual(smoke.CONSOLE_COMMAND, b"time add 6000\n")
        self.assertEqual(smoke.BLOCKED_MARKER, "RS_FABRIC_M3_WORLD_TIME_JAVA_WRITE_BLOCKED")


if __name__ == "__main__":
    unittest.main()

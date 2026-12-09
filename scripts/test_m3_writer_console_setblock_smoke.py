"""Unit checks for the setblock live runner's direct-chunk probe verdicts (pure log checks, no server)."""

import importlib.util
import sys
import unittest
from pathlib import Path
from types import ModuleType


def _load() -> ModuleType:
    path = Path(__file__).with_name("m3-writer-console-setblock-smoke.py")
    spec = importlib.util.spec_from_file_location(path.stem.replace("-", "_"), path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


smoke = _load()

CELL = (-10, 70, -2)
RETURNED = (
    "RS_FABRIC_M3_DIRECT_CHUNK_PROBE_RETURNED dimension=minecraft:overworld position=-10,70,-2 "
    "before=Block{minecraft:air} result=null on_server_thread=true"
)
REFUSED = (
    "RS_FABRIC_M3_DIRECT_CHUNK_BLOCK_WRITE_REFUSED dimension=minecraft:overworld position=-10,70,-2 "
    "verdict=REFUSE_TRACKED_CELL on_server_thread=true"
)
AUTHORIZED = "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=1 operation_sequence=3"


def _log(*lines: str) -> str:
    return "\n".join(lines) + "\n"


class DirectChunkProbeVerdictTest(unittest.TestCase):
    def test_accepts_one_refusal_on_the_committed_cell_with_a_stopped_server(self) -> None:
        log = _log(AUTHORIZED, RETURNED, REFUSED)
        verdict = smoke._check_probe_run({"exitCode": 1}, log, CELL)
        self.assertFalse(verdict["probeReturnLineInterleaved"])
        self.assertEqual(verdict["consoleRunExitCode"], 1)
        self.assertIn("REFUSE_TRACKED_CELL", verdict["refusalLine"])

    def test_rejects_a_write_that_was_applied(self) -> None:
        log = _log(AUTHORIZED, RETURNED.replace("result=null", "result=Block{minecraft:stone}"), REFUSED)
        with self.assertRaisesRegex(ValueError, "did not return null"):
            smoke._check_probe_run({"exitCode": 1}, log, CELL)

    def test_rejects_a_probe_aimed_at_another_cell(self) -> None:
        log = _log(AUTHORIZED, RETURNED, REFUSED)
        with self.assertRaisesRegex(ValueError, "exact Rust-committed cell"):
            smoke._check_probe_run({"exitCode": 1}, log, (0, 73, -4))

    def test_rejects_a_missing_or_duplicated_refusal(self) -> None:
        with self.assertRaisesRegex(ValueError, "exactly one tracked-cell refusal"):
            smoke._check_probe_run({"exitCode": 1}, _log(AUTHORIZED, RETURNED), CELL)
        with self.assertRaisesRegex(ValueError, "exactly one tracked-cell refusal"):
            smoke._check_probe_run({"exitCode": 1}, _log(AUTHORIZED, RETURNED, REFUSED, REFUSED), CELL)

    def test_rejects_a_handoff_or_a_second_rust_projection(self) -> None:
        handoff = "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK revision=3 reason=tracked-cell-java-write"
        with self.assertRaisesRegex(ValueError, "must not hand the cell"):
            smoke._check_probe_run({"exitCode": 1}, _log(AUTHORIZED, RETURNED, REFUSED, handoff), CELL)
        with self.assertRaisesRegex(ValueError, "projected through the Rust action path"):
            smoke._check_probe_run({"exitCode": 1}, _log(AUTHORIZED, AUTHORIZED, RETURNED, REFUSED), CELL)

    def test_accepts_a_return_line_cut_by_an_interleaved_session_failure(self) -> None:
        cut = (
            "RS_FABRIC_M3_DIRECT_CHUNK_PROBE_RETURNED dimension=minecraft:overworld position=4,75,"
            "RS_FABRIC_M3_JAVA_PLAYER_SESSION_FAILURE_OBSERVED generation=1"
        )
        refusal = (
            "RS_FABRIC_M3_DIRECT_CHUNK_BLOCK_WRITE_REFUSED dimension=minecraft:overworld "
            "position=class_2338{x=-10, y=70, z=-2} verdict=REFUSE_TRACKED_CELL on_server_thread=true"
        )
        verdict = smoke._check_probe_run({"exitCode": 1}, _log(AUTHORIZED, cut, refusal), CELL)
        self.assertTrue(verdict["probeReturnLineInterleaved"])

    def test_a_cut_return_line_still_needs_the_exact_cell_on_the_refusal(self) -> None:
        cut = "RS_FABRIC_M3_DIRECT_CHUNK_PROBE_RETURNED dimension=minecraft:overworld position=4,75,"
        refusal = (
            "RS_FABRIC_M3_DIRECT_CHUNK_BLOCK_WRITE_REFUSED dimension=minecraft:overworld "
            "position=class_2338{x=4, y=75, z=-2} verdict=REFUSE_TRACKED_CELL on_server_thread=true"
        )
        with self.assertRaisesRegex(ValueError, "exact Rust-committed cell"):
            smoke._check_probe_run({"exitCode": 1}, _log(AUTHORIZED, cut, refusal), CELL)

    def test_rejects_a_clean_exit_after_a_refusal(self) -> None:
        with self.assertRaisesRegex(ValueError, "non-zero exit"):
            smoke._check_probe_run({"exitCode": 0}, _log(AUTHORIZED, RETURNED, REFUSED), CELL)


if __name__ == "__main__":
    unittest.main()

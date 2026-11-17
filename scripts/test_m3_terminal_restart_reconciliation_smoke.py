from __future__ import annotations

import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("m3-terminal-restart-reconciliation-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_terminal_restart_reconciliation_under_test", SCRIPT)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError("cannot load the M3 terminal restart reconciliation runner")
RUNNER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RUNNER)


class RestartReadbackTests(unittest.TestCase):
    def test_accepts_air_at_the_action_coordinate(self):
        RUNNER.validate_air_readback(
            {"chunkBlockStates": [{"position": [-1, 74, 1], "stateId": 0}]},
            [-1, 74, 1],
        )

    def test_rejects_air_at_another_coordinate(self):
        with self.assertRaisesRegex(ValueError, "did not read recovered Air"):
            RUNNER.validate_air_readback(
                {"chunkBlockStates": [{"position": [0, 74, 1], "stateId": 0}]},
                [-1, 74, 1],
            )

    def test_rejects_non_air_at_the_action_coordinate(self):
        with self.assertRaisesRegex(ValueError, "did not read recovered Air"):
            RUNNER.validate_air_readback(
                {"chunkBlockStates": [{"position": [-1, 74, 1], "stateId": 519}]},
                [-1, 74, 1],
            )


class RuntimeBuildIdentityTests(unittest.TestCase):
    source = {"sourceRevision": "commit-a", "sourceTree": "tree-a"}
    record = {
        "schemaVersion": 1,
        "result": "passed",
        "command": RUNNER.RUNTIME_BUILD_COMMAND,
        "sourceRevision": "commit-a",
        "sourceTree": "tree-a",
        "runtimeSha256": "binary-hash",
    }

    def test_accepts_runtime_bound_to_exact_source_and_binary(self):
        self.assertEqual(
            RUNNER.validate_runtime_build_record(self.source, self.record, "binary-hash"),
            self.record,
        )

    def test_rejects_runtime_built_from_another_source(self):
        stale = {**self.record, "sourceRevision": "commit-old"}
        with self.assertRaisesRegex(ValueError, "does not match the exact clean test source"):
            RUNNER.validate_runtime_build_record(self.source, stale, "binary-hash")

    def test_rejects_runtime_binary_hash_mismatch(self):
        with self.assertRaisesRegex(ValueError, "does not match the exact clean test source"):
            RUNNER.validate_runtime_build_record(self.source, self.record, "different-hash")


class SingleSessionActionClientTests(unittest.TestCase):
    def test_first_player_session_performs_the_glass_break_action(self):
        with tempfile.TemporaryDirectory() as directory:
            command, report, log = RUNNER._fault_action_client_command(
                Path(directory), 40685, 60.0, "M3ReconcileTest"
            )

        self.assertEqual(command[command.index("--username") + 1], "M3ReconcileTest")
        self.assertEqual(command[command.index("--port") + 1], "40685")
        self.assertEqual(command[command.index("--m3-break-block") + 1], "auto")
        self.assertEqual(command[command.index("--m3-break-block-state-id") + 1], "auto")
        self.assertEqual(command[command.index("--m3-break-final-state-id") + 1], "0")
        self.assertNotIn("--hold-open-seconds", command)
        self.assertEqual(report.name, "fault-client-1.json")
        self.assertEqual(log.name, "fault-client-1.log")


class RecoveryFixtureOwnershipTests(unittest.TestCase):
    def test_accepts_the_marker_created_by_the_fixture_copy(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory) / "server"
            fixture.mkdir()
            marker = fixture / RUNNER.RECOVERY.ACTION_FIXTURE_MARKER
            marker.write_text(RUNNER.RECOVERY.ACTION_FIXTURE_MARKER_TEXT, encoding="ascii")

            self.assertEqual(RUNNER.validate_recovery_fixture_marker(fixture), marker)

    def test_rejects_a_missing_marker(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory) / "server"
            fixture.mkdir()

            with self.assertRaisesRegex(ValueError, "missing a regular action ownership marker"):
                RUNNER.validate_recovery_fixture_marker(fixture)

    def test_rejects_a_marker_from_another_fixture(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory) / "server"
            fixture.mkdir()
            (fixture / RUNNER.RECOVERY.ACTION_FIXTURE_MARKER).write_text(
                "wrong fixture\n", encoding="ascii"
            )

            with self.assertRaisesRegex(ValueError, "unexpected content"):
                RUNNER.validate_recovery_fixture_marker(fixture)


class CleanupTests(unittest.TestCase):
    def test_accepts_complete_fixture_and_temp_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertIsNone(RUNNER.validate_task_cleanup((Path(directory) / "removed",)))

    def test_rejects_a_fixture_that_remains(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory) / "fixture"
            fixture.mkdir()
            with self.assertRaisesRegex(RuntimeError, "refusing to report success"):
                RUNNER.validate_task_cleanup((fixture,))

    def test_rejects_remaining_task_directories(self):
        with tempfile.TemporaryDirectory() as directory:
            task_directory = Path(directory) / "task-cache"
            task_directory.mkdir()
            with self.assertRaisesRegex(RuntimeError, "refusing to report success"):
                RUNNER.validate_task_cleanup((task_directory,))

    def test_rejects_a_dangling_symlink(self):
        with tempfile.TemporaryDirectory() as directory:
            dangling = Path(directory) / "leftover"
            dangling.symlink_to(Path(directory) / "missing-target")
            self.assertFalse(dangling.exists())
            self.assertTrue(dangling.is_symlink())
            with self.assertRaisesRegex(RuntimeError, "refusing to report success"):
                RUNNER.validate_task_cleanup((dangling,))


class ReconciliationTests(unittest.TestCase):
    def _run_validated(self, *, before="world-a", after="world-a", committed=None, client=None):
        action = {"position": [-1, 74, 1], "revision": 1, "intentDigest": "digest"}
        pending = ["exact", "receipt"]
        participant_after = {
            "committed_receipt": "encoded",
            "pending_receipt": "",
            "rollback_receipt": "",
            "committed_authority_owner": "rust",
            "pending_authority_owner": "unknown",
        }
        if client is None:
            client = {"chunkBlockStates": [{"position": action["position"], "stateId": 0}]}
        with (
            patch.object(RUNNER.STOP_DRAIN, "validate_stop_drain", return_value={"passed": True}),
            patch.object(RUNNER.RECOVERY, "verify_faulted_action", return_value=action),
            patch.object(RUNNER.RECOVERY, "verify_client_action_attempt"),
            patch.object(RUNNER.RECOVERY, "verify_pending_participant", return_value=pending),
            patch.object(RUNNER.RECOVERY, "verify_recovery", return_value={"outcome": "promoted"}),
            patch.object(RUNNER.RECOVERY, "verify_participant_file_recovery_owners"),
            patch.object(
                RUNNER.RECOVERY.phase4_smoke,
                "m3_persisted_receipt_fields",
                return_value=pending if committed is None else committed,
            ),
        ):
            return RUNNER.validate_reconciliation(
                "All dimensions are saved",
                0,
                "Protocol 763 action attempted",
                "All dimensions are saved",
                0,
                before,
                after,
                {},
                participant_after,
                client,
            )

    def test_accepts_exact_world_and_receipt_reconciliation(self):
        result = self._run_validated()
        self.assertTrue(result["worldIdentityPreserved"])
        self.assertTrue(result["pendingReceiptPromotedExactly"])

    def test_rejects_a_different_world_after_restart(self):
        with self.assertRaisesRegex(ValueError, "different Minecraft world identity"):
            self._run_validated(after="world-b")

    def test_rejects_a_different_committed_receipt(self):
        with self.assertRaisesRegex(ValueError, "exact pending participant receipt"):
            self._run_validated(committed=["different", "receipt"])

    def test_rejects_recovery_readback_at_the_wrong_state(self):
        with self.assertRaisesRegex(ValueError, "did not read recovered Air"):
            self._run_validated(
                client={"chunkBlockStates": [{"position": [-1, 74, 1], "stateId": 519}]}
            )


if __name__ == "__main__":
    unittest.main()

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
            target_file = Path(directory) / "prepared-action-target.json"
            command, report, log = RUNNER._fault_action_client_command(
                Path(directory), target_file, 40685, 60.0, "M3ReconcileTest"
            )

        self.assertTrue(command[1].endswith("m3-terminal-restart-action-client.py"))
        self.assertEqual(command[command.index("--target-position-file") + 1], str(target_file))
        self.assertEqual(command[command.index("--username") + 1], "M3ReconcileTest")
        self.assertEqual(command[command.index("--port") + 1], "40685")
        self.assertEqual(command[command.index("--m3-break-block") + 1], "auto")
        self.assertEqual(command[command.index("--m3-break-block-state-id") + 1], "auto")
        self.assertEqual(command[command.index("--m3-break-final-state-id") + 1], "0")
        self.assertNotIn("--hold-open-seconds", command)
        self.assertEqual(report.name, "fault-client-1.json")
        self.assertEqual(log.name, "fault-client-1.log")


class PreparedActionTargetTests(unittest.TestCase):
    target = {
        "schemaVersion": 1,
        "worldId": "123e4567-e89b-12d3-a456-426614174000",
        "position": [-9, 103, -51],
        "stateId": 519,
    }

    def test_writes_an_atomic_world_bound_glass_target_record(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "prepared-target.json"
            record = RUNNER.write_prepared_action_target(
                path, self.target["worldId"], self.target["position"]
            )

            self.assertEqual(
                RUNNER.ACTION_CLIENT.read_target_record(path),
                {**record, "position": tuple(record["position"])},
            )
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertFalse(path.with_name(path.name + ".tmp").exists())

    def test_refuses_to_overwrite_an_existing_target_record(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "prepared-target.json"
            path.write_text("{}\n", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "must be new and regular"):
                RUNNER.write_prepared_action_target(
                    path, self.target["worldId"], self.target["position"]
                )

    def test_rejects_a_target_for_another_world_or_state(self):
        wrong_world = {**self.target, "worldId": "not-a-uuid"}
        wrong_state = {**self.target, "stateId": 284}
        boolean_version = {**self.target, "schemaVersion": True}
        for record in (wrong_world, wrong_state, boolean_version):
            with self.subTest(record=record):
                with self.assertRaises(ValueError):
                    RUNNER.ACTION_CLIENT.validate_target_record(record)

    def test_selects_only_the_server_prepared_glass_not_a_nearer_solid(self):
        class ProtocolHelpers:
            M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE = 4.5

            @staticmethod
            def decode_auto_player_action_observation(kind, observation, position, _dimension):
                if kind == "block-update" and tuple(observation["position"]) == position:
                    return observation
                return None

            @staticmethod
            def player_view_ray_block_intersection_distance(*_args, **_kwargs):
                return 3.5

        position = tuple(self.target["position"])
        selected = RUNNER.ACTION_CLIENT.select_prepared_glass_target(
            ProtocolHelpers,
            [
                ("block-update", {"position": [-9, 103, -50], "stateId": 284}),
                ("block-update", {"position": list(position), "stateId": 519}),
            ],
            (-8.5, 102.0, -54.5),
            (0.0, 0.0),
            "minecraft:overworld",
            {**self.target, "position": position},
        )
        self.assertEqual(selected["position"], position)
        self.assertEqual(selected["stateId"], 519)
        self.assertEqual(selected["source"], "server-prepared-glass-baseline")

    def test_rejects_a_prepared_glass_outside_the_view_ray(self):
        class ProtocolHelpers:
            M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE = 4.5
            decode_auto_player_action_observation = staticmethod(
                lambda kind, observation, position, _dimension: observation
                if kind == "block-update" and tuple(observation["position"]) == position
                else None
            )
            player_view_ray_block_intersection_distance = staticmethod(
                lambda *_args, **_kwargs: None
            )

        with self.assertRaisesRegex(ValueError, "outside the Protocol 763 player's view ray"):
            RUNNER.ACTION_CLIENT.select_prepared_glass_target(
                ProtocolHelpers,
                [("block-update", {"position": self.target["position"], "stateId": 519})],
                (-8.5, 102.0, -54.5),
                (0.0, 0.0),
                "minecraft:overworld",
                {**self.target, "position": tuple(self.target["position"])},
            )

    def test_waits_until_the_exact_glass_update_arrives(self):
        class ProtocolHelpers:
            M3_PLAYER_ACTION_RAYCAST_MAX_DISTANCE = 4.5
            decode_auto_player_action_observation = staticmethod(lambda *_args: None)
            player_view_ray_block_intersection_distance = staticmethod(lambda *_args, **_kwargs: 3.5)

        selected = RUNNER.ACTION_CLIENT.select_prepared_glass_target(
            ProtocolHelpers,
            [("block-update", {"position": [-9, 103, -50], "stateId": 284})],
            (-8.5, 102.0, -54.5),
            (0.0, 0.0),
            "minecraft:overworld",
            {**self.target, "position": tuple(self.target["position"])},
        )
        self.assertIsNone(selected)


class TaskFileEvidenceTests(unittest.TestCase):
    def test_hashes_a_regular_restart_client_report(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "client-2.json"
            path.write_text('{"login":{}}\n', encoding="utf-8")

            result = RUNNER.task_file_evidence(Path(directory), path.name)

        self.assertEqual(result["path"], "client-2.json")
        self.assertEqual(len(result["sha256"]), 64)

    def test_rejects_a_symbolic_link_as_evidence(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            (base / "actual.json").write_text("{}\n", encoding="utf-8")
            (base / "client-2.json").symlink_to(base / "actual.json")

            with self.assertRaisesRegex(ValueError, "regular run output"):
                RUNNER.task_file_evidence(base, "client-2.json")

    def test_rejects_a_nested_evidence_path(self):
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaisesRegex(ValueError, "immediate run-directory child"):
                RUNNER.task_file_evidence(Path(directory), "nested/client-2.json")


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


class RecoveryActionPositionTests(unittest.TestCase):
    def test_returns_the_exact_prepared_glass_position_for_restart(self):
        position = [-9, 103, -51]
        self.assertEqual(
            RUNNER.validate_recovery_action_position({"position": position}, position),
            position,
        )

    def test_rejects_an_action_at_a_different_position(self):
        with self.assertRaisesRegex(ValueError, "exact durable Glass baseline"):
            RUNNER.validate_recovery_action_position(
                {"position": [-9, 103, -50]}, [-9, 103, -51]
            )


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

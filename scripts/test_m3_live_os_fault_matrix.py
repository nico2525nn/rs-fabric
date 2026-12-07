"""Unit tests for scripts/m3_live_os_fault_matrix.py (pure logic; no live Minecraft run)."""

import importlib.util
import sys
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("m3_live_os_fault_matrix", SCRIPTS / "m3_live_os_fault_matrix.py")
matrix = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = matrix
spec.loader.exec_module(matrix)

REGION = "/x/runs/W03/smoke-cache/fixtures/abc/rs-fabric-m3-abc/region/r.0.0.mca"
PLAYERDATA = "/x/runs/W03/smoke-cache/fixtures/abc/rs-fabric-m3-abc/playerdata/0a1b.dat"
STAGING = "/x/runs/W03/smoke-cache/fixtures/abc/rs-fabric-m3-abc/data/rsfabric_m3_world_commit.dat.pending-1234.tmp"
CANONICAL = "/x/runs/W03/smoke-cache/fixtures/abc/rs-fabric-m3-abc/data/rsfabric_m3_world_commit.dat"
LEVEL = "/x/runs/W03/smoke-cache/fixtures/abc/rs-fabric-m3-abc/level.dat"
OTHER = "/x/runs/W03/smoke-cache/evidence/abc/action-client.log"


def trace_line(index, op, action, path, pid=100):
    return f"RS_FABRIC_OS_FAULT_TRACE pid={pid} index={index} op={op} action={action} path={path}"


class PlannedCasesTest(unittest.TestCase):
    def test_every_class_and_fault_kind_is_planned_for_the_first_action(self):
        cases = matrix.planned_cases()
        for file_class, spec in matrix.FILE_CLASSES.items():
            for op in spec["ops"]:
                for kind in matrix.FAULT_KINDS:
                    self.assertTrue(
                        any(c.file_class == file_class and c.op == op and c.kind == kind and c.action == 1 for c in cases),
                        f"{file_class}.{op}.{kind} action1 missing",
                    )
        ids = [c.case_id for c in cases]
        self.assertEqual(len(ids), len(set(ids)), "case ids must be unique")

    def test_region_and_playerdata_also_cover_the_second_action_on_the_sequential_profile(self):
        cases = matrix.planned_cases()
        for file_class in ("region", "playerdata"):
            second = [c for c in cases if c.file_class == file_class and c.action == 2]
            self.assertTrue(second, file_class)
            self.assertEqual({c.profile for c in second}, {"sequential"})

    def test_participant_staging_write_and_atomic_rename_are_targets(self):
        cases = matrix.planned_cases()
        staging_ops = {c.op for c in cases if c.file_class == "participant-staging"}
        self.assertTrue({"write", "rename"} <= staging_ops)

    def test_participant_canonical_is_forced_and_written_not_renamed(self):
        # The atomic rename of staging onto canonical counts under the staging class, because
        # the source endpoint is the staging file. The canonical class is written and forced.
        self.assertEqual(matrix.FILE_CLASSES["participant-canonical"]["ops"], ("write", "fsync"))

    def test_class_patterns_match_the_real_paths_they_target(self):
        expectations = {
            "region": REGION,
            "playerdata": PLAYERDATA,
            "participant-staging": STAGING,
            "participant-canonical": CANONICAL,
            "level-dat": LEVEL,
        }
        for file_class, path in expectations.items():
            self.assertEqual(matrix.file_class_of(path), file_class)
        self.assertIsNone(matrix.file_class_of(OTHER))


class ShimEnvironmentTest(unittest.TestCase):
    def test_inherited_shim_settings_are_stripped_and_the_shim_is_set(self):
        base = {"PATH": "/bin", "LD_PRELOAD": "/old/guard.so", "RS_FABRIC_OS_FAULT_KIND": "eio",
                "RS_FABRIC_OS_FAULT_PATTERN": "stale"}
        environment = matrix.shim_environment(
            base,
            shim=Path("/s/m3_os_fault_shim.so"),
            pattern="*/region/*",
            ops=("write", "fsync"),
            kind="enospc",
            nth=3,
            scope="once",
            state_path=Path("/s/state.bin"),
            trace_path=Path("/s/trace.log"),
        )
        self.assertEqual(environment["PATH"], "/bin")
        self.assertEqual(environment["LD_PRELOAD"], "/s/m3_os_fault_shim.so")
        self.assertEqual(environment["RS_FABRIC_OS_FAULT_KIND"], "enospc")
        self.assertEqual(environment["RS_FABRIC_OS_FAULT_OPS"], "write,fsync")
        self.assertEqual(environment["RS_FABRIC_OS_FAULT_NTH"], "3")
        self.assertNotIn("stale", environment.values())


class RestartEnvironmentTest(unittest.TestCase):
    def test_restart_environment_has_no_shim_and_no_phase_variables(self):
        import argparse

        args = argparse.Namespace(
            run_root=Path("/r"), gradle_home=Path("/g"), jdk17_home=Path("/j"), gradle_jdk_home=Path("/jj")
        )
        base = {
            "PATH": "/bin",
            "LD_PRELOAD": "/r/m3_os_fault_shim.so",
            "RS_FABRIC_OS_FAULT_PATTERN": "x",
            "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE": "region-file",
            "RS_FABRIC_SWARM_PORT_BASE": "26050",
        }
        environment = matrix.restart_environment(args, base, 45)
        self.assertNotIn("LD_PRELOAD", environment)
        self.assertFalse(any(key.startswith("RS_FABRIC_OS_FAULT_") for key in environment))
        self.assertFalse(any(key.startswith("RS_FABRIC_M3_") for key in environment))
        self.assertEqual(environment["RS_FABRIC_BIND"], "127.0.0.1:26095")


class TraceAndWindowTest(unittest.TestCase):
    def test_parses_records_in_log_order_with_line_numbers(self):
        text = "\n".join(
            [
                "noise before",
                trace_line(1, "write", "pass", REGION, pid=7),
                "RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED",
                trace_line(2, "fsync", "pass", REGION, pid=7),
            ]
        )
        records = matrix.parse_trace(text)
        self.assertEqual([r["line"] for r in records], [2, 4])
        self.assertEqual(records[0]["pid"], 7)
        self.assertEqual(records[1]["index"], 2)

    def test_path_with_spaces_is_kept_whole(self):
        records = matrix.parse_trace(trace_line(1, "open", "pass", "/a b/c d/region/r.1.1.mca"))
        self.assertEqual(records[0]["path"], "/a b/c d/region/r.1.1.mca")

    def test_malformed_trace_lines_are_ignored(self):
        self.assertEqual(matrix.parse_trace("RS_FABRIC_OS_FAULT_TRACE pid=1 op=write\n"), [])

    def test_nth_is_the_occurrence_after_the_anchor_line(self):
        records = matrix.parse_trace(
            "\n".join(
                [
                    trace_line(1, "write", "pass", REGION),
                    "ANCHOR",
                    trace_line(2, "write", "pass", REGION),
                    trace_line(3, "fsync", "pass", REGION),
                    trace_line(4, "write", "pass", REGION),
                ]
            )
        )
        # nth is the ordinal among the class+op calls the shim counts, not the global index.
        self.assertEqual(matrix.nth_for(records, "region", "write", 2, 1), 2)
        self.assertEqual(matrix.nth_for(records, "region", "write", 2, 2), 3)
        self.assertIsNone(matrix.nth_for(records, "region", "write", 2, 3))

    def test_action_windows_pair_intent_with_its_durable_acceptance(self):
        log = "\n".join(
            [
                "RS_FABRIC_M3_PLAYER_ACTION_INTENT a",
                "x",
                "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence=1",
                "RS_FABRIC_M3_PLAYER_ACTION_INTENT b",
                "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence=2",
            ]
        )
        self.assertEqual(matrix.action_windows(log), [(1, 3), (4, 5)])

    def test_repeated_intent_lines_of_one_action_do_not_create_extra_windows(self):
        log = "\n".join(
            [
                "RS_FABRIC_M3_PLAYER_ACTION_INTENT operation_sequence=1 a",
                "RS_FABRIC_M3_PLAYER_ACTION_INTENT operation_sequence=1 a",
                "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence=371",
                "RS_FABRIC_M3_PLAYER_ACTION_INTENT operation_sequence=2 b",
                "RS_FABRIC_M3_PLAYER_ACTION_INTENT operation_sequence=2 b",
                "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence=408",
            ]
        )
        self.assertEqual(matrix.action_windows(log), [(1, 3), (4, 6)])

    def test_calibration_table_gives_the_first_counted_call_inside_each_window(self):
        log = "\n".join(
            [
                trace_line(1, "write", "pass", REGION),
                "RS_FABRIC_M3_PLAYER_ACTION_INTENT a",
                trace_line(2, "write", "pass", REGION),
                trace_line(3, "write", "pass", REGION),
                "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence=1",
            ]
        )
        table = matrix.calibration_table(log, matrix.parse_trace(log))
        entry = table["table"]["region.write"]
        self.assertEqual(entry["total"], 3)
        self.assertEqual(entry["actions"][0], {"first_nth": 2, "count": 2})
        self.assertIsNone(table["table"]["region.fsync"]["actions"][0]["first_nth"])


class VerdictTest(unittest.TestCase):
    def case(self, kind="eio", op="write", file_class="region"):
        return matrix.Case(f"{file_class}.{op}.{kind}.action1", file_class, op, kind, 1, "inventory")

    def test_no_fault_on_the_intended_call_is_not_run(self):
        status, _, _ = matrix.classify_phase1(self.case("eio"), [], 1, "")
        self.assertEqual(status, "NOT-RUN")

    def test_a_fired_fault_with_a_successful_phase1_is_absorbed_not_a_pass(self):
        # The code under test absorbed the injected error (for example a vanilla retry). That is
        # recorded as ABSORBED: M3 did not fail closed, and it is never counted as a PASS.
        records = matrix.parse_trace(trace_line(1, "write", "eio", REGION))
        status, _, checks = matrix.classify_phase1(self.case("eio"), records, 0, "RS_FABRIC_OS_FAULT_SHIM_INJECTED")
        self.assertEqual(status, "ABSORBED")
        self.assertFalse(checks["phase1_nonzero_exit"])

    def test_a_fired_fault_with_failed_phase1_is_fail_closed_pending_restart(self):
        records = matrix.parse_trace(trace_line(1, "write", "eio", REGION))
        status, _, _ = matrix.classify_phase1(self.case("eio"), records, 1, "RS_FABRIC_OS_FAULT_SHIM_INJECTED")
        self.assertEqual(status, "PHASE1-FAIL-CLOSED")

    def test_durable_receipt_after_the_fault_is_a_failure(self):
        log = "\n".join(
            [
                trace_line(1, "write", "eio", REGION),
                "RS_FABRIC_OS_FAULT_SHIM_INJECTED",
                "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence=2",
            ]
        )
        records = matrix.parse_trace(log)
        status, _, checks = matrix.classify_phase1(self.case("eio"), records, 1, log)
        self.assertEqual(status, "FAIL")
        self.assertFalse(checks["no_durable_receipt_after_fault"])

    def test_receipt_logged_before_the_fault_belongs_to_an_earlier_action(self):
        # Regression: the receipt for the earlier, successful action (sequence 373) precedes the
        # injected fault in the runtime log. It must not be counted against the faulted action.
        log = "\n".join(
            [
                "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED sequence=373 revision=1",
                trace_line(1, "write", "eacces", REGION),
                "RS_FABRIC_OS_FAULT_SHIM_INJECTED",
                "RS_FABRIC_M3_REGION_DURABILITY_FAILED chunk_x=1 durable_receipt=false",
            ]
        )
        records = matrix.parse_trace(log)
        status, _, checks = matrix.classify_phase1(self.case("eacces"), records, 1, log)
        self.assertEqual(status, "PHASE1-FAIL-CLOSED")
        self.assertTrue(checks["fault_line_located"])
        self.assertTrue(checks["no_durable_receipt_after_fault"])

    def test_final_verdict_passes_only_for_the_prior_state_after_a_clean_restart(self):
        ok = {"started": True, "failure_markers": []}
        self.assertEqual(matrix.final_verdict("PHASE1-FAIL-CLOSED", ok, matrix.PRIOR_BLOCK, 0), "PASS")
        self.assertEqual(matrix.final_verdict("PHASE1-FAIL-CLOSED", ok, matrix.PROMOTED_BLOCK, 1), "FAIL")
        self.assertEqual(
            matrix.final_verdict("PHASE1-FAIL-CLOSED", ok, matrix.PROMOTED_BLOCK, 1, promotion_justified=True),
            "PASS-PROMOTED",
        )
        self.assertEqual(matrix.final_verdict("PHASE1-FAIL-CLOSED", ok, None, None), "FAIL")
        self.assertEqual(
            matrix.final_verdict("PHASE1-FAIL-CLOSED", {"started": False, "failure_markers": []}, matrix.PRIOR_BLOCK, 0),
            "FAIL",
        )
        self.assertEqual(
            matrix.final_verdict("PHASE1-FAIL-CLOSED", {"started": True, "failure_markers": ["panicked"]},
                                 matrix.PRIOR_BLOCK, 0),
            "FAIL",
        )
        self.assertEqual(matrix.final_verdict("NOT-RUN", ok, matrix.PRIOR_BLOCK, 0), "NOT-RUN")

    def test_action_position_is_per_action_not_the_first_break(self):
        # Regression: the sequential profile breaks a neighbouring cell for action 2.
        log = "\n".join(
            [
                "RS_FABRIC_M3_JAVA_PLAYER_ACTION action=START_DESTROY_BLOCK sequence=2 position=class_2338{x=22, y=65, z=22}",
                "RS_FABRIC_M3_JAVA_PLAYER_ACTION action=STOP_DESTROY_BLOCK sequence=3 position=class_2338{x=22, y=65, z=22}",
                "RS_FABRIC_M3_JAVA_PLAYER_ACTION action=START_DESTROY_BLOCK sequence=5 position=class_2338{x=22, y=65, z=23}",
            ]
        )
        self.assertEqual(matrix.action_position(log, 1), (22, 65, 22))
        self.assertEqual(matrix.action_position(log, 2), (22, 65, 23))
        self.assertIsNone(matrix.action_position(log, 3))

    def test_restart_verified_promotion_needs_region_force_and_participant_readback(self):
        verified = "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED outcome=promoted revision=2 block=minecraft:air region_file_force=true region_directory_force=true participant_readback=true"
        unverified = "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED outcome=promoted revision=2 block=minecraft:air region_file_force=false participant_readback=true"
        self.assertTrue(matrix.restart_verified_promotion(verified))
        self.assertFalse(matrix.restart_verified_promotion(unverified))
        self.assertFalse(matrix.restart_verified_promotion("RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED outcome=discarded"))

    def test_durable_before_fault_also_recognises_the_sigkill_marker(self):
        # Regression: a SIGKILL case logs SHIM_SIGKILL, not SHIM_INJECTED. The promoted-state
        # precondition must still find the markers logged before the kill.
        log = "\n".join(
            [
                "RS_FABRIC_M3_REGION_WRITE_FORCED revision=1",
                "RS_FABRIC_M3_RUST_PLAYERDATA_READBACK_ACCEPTED sequence=374",
                "RS_FABRIC_OS_FAULT_SHIM_SIGKILL",
            ]
        )
        self.assertTrue(
            matrix.durable_before_fault(log, ("RS_FABRIC_M3_REGION_WRITE_FORCED", "PLAYERDATA_READBACK_ACCEPTED"))
        )

    def test_durable_before_fault_requires_the_marker_ahead_of_the_injected_line(self):
        before = "RS_FABRIC_M3_REGION_WRITE_FORCED\nRS_FABRIC_OS_FAULT_SHIM_INJECTED\n"
        after = "RS_FABRIC_OS_FAULT_SHIM_INJECTED\nRS_FABRIC_M3_REGION_WRITE_FORCED\n"
        self.assertTrue(matrix.durable_before_fault(before, ("RS_FABRIC_M3_REGION_WRITE_FORCED",)))
        self.assertFalse(matrix.durable_before_fault(after, ("RS_FABRIC_M3_REGION_WRITE_FORCED",)))
        self.assertFalse(matrix.durable_before_fault("no fault here\n", ("RS_FABRIC_M3_REGION_WRITE_FORCED",)))


if __name__ == "__main__":
    unittest.main()

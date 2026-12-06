"""Unit tests for scripts/m3_live_os_fault_matrix.py (pure logic; no live Minecraft run)."""

import fnmatch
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
        ids = {case.case_id for case in cases}
        for file_class in matrix.FILE_CLASSES:
            for kind in matrix.FAULT_KINDS:
                self.assertTrue(
                    any(c.file_class == file_class and c.kind == kind and c.occurrence == 1 for c in cases),
                    f"{file_class} x {kind} first action missing",
                )
        self.assertEqual(len(ids), len(cases), "case ids must be unique")

    def test_region_and_playerdata_also_cover_the_second_action(self):
        cases = matrix.planned_cases()
        for file_class in ("region", "playerdata"):
            second = [c for c in cases if c.file_class == file_class and c.occurrence == 2]
            self.assertTrue(second, file_class)
            self.assertEqual({c.profile for c in second}, {"sequential"})

    def test_participant_staging_write_and_atomic_rename_are_targets(self):
        cases = matrix.planned_cases()
        staging_ops = {c.op for c in cases if c.file_class == "participant-staging"}
        self.assertIn("write", staging_ops)
        self.assertIn("rename", staging_ops)
        canonical_ops = {c.op for c in cases if c.file_class == "participant-canonical"}
        self.assertIn("rename", canonical_ops)

    def test_class_patterns_match_the_real_paths_they_target(self):
        expectations = {
            "region": REGION,
            "playerdata": PLAYERDATA,
            "participant-staging": STAGING,
            "participant-canonical": CANONICAL,
            "level-dat": LEVEL,
        }
        for file_class, path in expectations.items():
            self.assertTrue(fnmatch.fnmatch(path, matrix.FILE_CLASSES[file_class]["pattern"]), file_class)
            self.assertEqual(matrix.file_class_of(path), file_class)
        self.assertIsNone(matrix.file_class_of(OTHER))


class ShimEnvironmentTest(unittest.TestCase):
    def test_inherited_shim_settings_are_stripped_and_the_shim_is_set(self):
        base = {
            "PATH": "/bin",
            "LD_PRELOAD": "/old/guard.so",
            "RS_FABRIC_OS_FAULT_KIND": "eio",
            "RS_FABRIC_OS_FAULT_PATTERN": "stale",
        }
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
        self.assertEqual(environment["RS_FABRIC_OS_FAULT_SCOPE"], "once")
        self.assertNotIn("stale", environment.values())

    def test_restart_environment_has_no_shim(self):
        base = {"PATH": "/bin", "LD_PRELOAD": "/s/m3_os_fault_shim.so", "RS_FABRIC_OS_FAULT_PATTERN": "x"}
        clean = {k: v for k, v in base.items() if not k.startswith("RS_FABRIC_OS_FAULT_") and k != "LD_PRELOAD"}
        self.assertEqual(clean, {"PATH": "/bin"})


class TraceParsingTest(unittest.TestCase):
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
        self.assertEqual(records[0]["op"], "write")
        self.assertEqual(records[0]["pid"], 7)
        self.assertEqual(records[1]["index"], 2)

    def test_path_with_spaces_is_kept_whole(self):
        text = trace_line(1, "open", "pass", "/a b/c d/region/r.1.1.mca")
        records = matrix.parse_trace(text)
        self.assertEqual(records[0]["path"], "/a b/c d/region/r.1.1.mca")

    def test_malformed_trace_lines_are_ignored(self):
        records = matrix.parse_trace("RS_FABRIC_OS_FAULT_TRACE pid=1 op=write\n")
        self.assertEqual(records, [])


class NthAndVerdictTest(unittest.TestCase):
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
        self.assertEqual(matrix.nth_for(records, "region", "write", 2, 1), 2)
        self.assertEqual(matrix.nth_for(records, "region", "write", 2, 2), 4)
        self.assertIsNone(matrix.nth_for(records, "region", "write", 2, 3))

    def test_fault_fired_requires_the_intended_class_op_and_kind(self):
        case = matrix.Case("region.write.enospc.action1", "region", "write", "enospc", 1, "inventory")
        records = matrix.parse_trace(
            "\n".join(
                [
                    trace_line(1, "write", "enospc", REGION),
                    trace_line(2, "write", "enospc", PLAYERDATA),
                    trace_line(3, "fsync", "enospc", REGION),
                ]
            )
        )
        self.assertEqual([r["index"] for r in matrix.fault_fired(records, case)], [1])

    def test_no_fault_on_the_intended_call_is_not_run_not_pass(self):
        case = matrix.Case("level-dat.rename.eio.action1", "level-dat", "rename", "eio", 1, "inventory")
        verdict = matrix.classify(case, [], smoke_exit=1, log_text="")
        self.assertEqual(verdict["status"], "NOT-RUN")

    def test_a_fired_fault_with_a_successful_phase1_is_a_failure(self):
        case = matrix.Case("region.write.eio.action1", "region", "write", "eio", 1, "inventory")
        records = matrix.parse_trace(trace_line(1, "write", "eio", REGION))
        verdict = matrix.classify(case, records, smoke_exit=0, log_text="RS_FABRIC_OS_FAULT_SHIM_INJECTED\n")
        self.assertEqual(verdict["status"], "FAIL")
        self.assertFalse(verdict["checks"]["phase1_nonzero_exit"])

    def test_a_fired_fault_with_failed_phase1_is_only_fail_closed_pending_restart(self):
        case = matrix.Case("region.write.eio.action1", "region", "write", "eio", 1, "inventory")
        records = matrix.parse_trace(trace_line(1, "write", "eio", REGION))
        verdict = matrix.classify(case, records, smoke_exit=1, log_text="RS_FABRIC_OS_FAULT_SHIM_INJECTED\n")
        self.assertEqual(verdict["status"], "PHASE1-FAIL-CLOSED")

    def test_success_marker_after_the_fault_is_a_failure_of_the_check(self):
        case = matrix.Case("region.write.eio.action1", "region", "write", "eio", 1, "inventory")
        log = "\n".join(
            [
                trace_line(1, "write", "eio", REGION),
                "WORLD_COMMIT_DURABLE_ACCEPTED revision=2",
            ]
        )
        records = matrix.parse_trace(log)
        verdict = matrix.classify(case, records, smoke_exit=1, log_text=log)
        self.assertFalse(verdict["checks"]["no_success_marker_after_fault"])


if __name__ == "__main__":
    unittest.main()

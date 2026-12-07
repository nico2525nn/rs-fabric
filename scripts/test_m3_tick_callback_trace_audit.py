from __future__ import annotations

import importlib.util
from pathlib import Path
import unittest


SCRIPT = Path(__file__).with_name("m3-tick-callback-trace-audit.py")
SPEC = importlib.util.spec_from_file_location("m3_tick_callback_trace_audit", SCRIPT)
audit = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(audit)

OVERWORLD = "minecraft:overworld"
END = "minecraft:the_end"
NETHER = "minecraft:the_nether"
DIMENSIONS = (OVERWORLD, END, NETHER)
COW = "00000000-0000-0000-0000-00000000c0de"
ITEM = "00000000-0000-0000-0000-00000000177e"


class TraceBuilder:
    """Emits lines in the same order and format as M3TickCallbackTrace.java."""

    def __init__(self, dimensions=DIMENSIONS, ticks=0):
        self.dimensions = dimensions
        self.lines: list[str] = []
        self.time = {dimension: 1000 for dimension in dimensions}
        self.ages = {COW: 10, ITEM: 3}
        self.grant = 0
        self.ticks = ticks
        self.sequence = 0

    def _emit(self, kind, grant, fields=""):
        self.sequence += 1
        suffix = f" {fields}" if fields else ""
        self.lines.append(f"RS_FABRIC_M3_TICK_TRACE seq={self.sequence} kind={kind} grant={grant}{suffix}")

    def between(self, kind, fields=""):
        self._emit(kind, 0, fields)

    def grant_tick(self, *, chunk_loads=0, chunk_unloads=0, scenario_steps=(), scheduled=None,
                   skip_dimension=None, duplicate_dimension=None, ack_ticks=None, ages_delta=1,
                   time_delta=1, tick_order=None, scenario_chunk=None):
        self.grant += 1
        grant = self.grant
        before = self.ticks
        dims = self.dimensions
        self._emit("GRANT", grant, f"ticks_before={before} dimensions={'|'.join(dims)}")
        for dimension in dims:
            self._emit("GRANT_SAMPLE", grant, f"dim={dimension} time={self.time[dimension]}")
        for uuid, age in self.ages.items():
            self._emit("ENTITY_AGE", grant, f"dim={OVERWORLD} uuid={uuid} age={age} sample=GRANT_SAMPLE")
        self._emit("START_SERVER_TICK", grant)
        counts = {"chunk_loads": chunk_loads, "chunk_unloads": chunk_unloads}
        for step in scenario_steps:
            self._emit("SCENARIO_STEP", grant, f"step={step}")
        worlds = {}
        for dimension in tick_order or dims:
            if dimension == skip_dimension:
                continue
            times = (self.time[dimension], self.time[dimension] + 1)
            self._emit("START_WORLD_TICK", grant, f"dim={dimension} time={times[0]}")
            if dimension == OVERWORLD:
                if scenario_chunk is not None:
                    for _ in range(chunk_loads):
                        self._emit("CHUNK_LOAD", grant, f"dim={dimension} chunk={scenario_chunk} during_world={dimension}")
                    for _ in range(chunk_unloads):
                        self._emit("CHUNK_UNLOAD", grant, f"dim={dimension} chunk={scenario_chunk} during_world={dimension}")
                for index in range(0 if scenario_chunk is not None else chunk_loads):
                    self._emit("CHUNK_LOAD", grant, f"dim={dimension} chunk={index},0 during_world={dimension}")
                for index in range(0 if scenario_chunk is not None else chunk_unloads):
                    self._emit("CHUNK_UNLOAD", grant, f"dim={dimension} chunk={index},0 during_world={dimension}")
            self._emit("END_WORLD_TICK", grant, f"dim={dimension} time={times[1]}")
            worlds[dimension] = {"start": 1, "end": 1, **(scheduled or {})}
            if dimension == duplicate_dimension:
                self._emit("START_WORLD_TICK", grant, f"dim={dimension} time={times[0]}")
                self._emit("END_WORLD_TICK", grant, f"dim={dimension} time={times[1]}")
                worlds[dimension]["start"] += 1
                worlds[dimension]["end"] += 1
            self.time[dimension] += time_delta
        self._emit("END_SERVER_TICK", grant)
        for dimension in dims:
            self._emit("ACK_SAMPLE", grant, f"dim={dimension} time={self.time[dimension]}")
        for uuid, age in self.ages.items():
            self._emit("ENTITY_AGE", grant, f"dim={OVERWORLD} uuid={uuid} age={age + ages_delta} sample=ACK_SAMPLE")
            self.ages[uuid] = age + ages_delta
        after = before + 1 if ack_ticks is None else ack_ticks
        summary_worlds = "|".join(
            f"{dimension}:start={row['start']},end={row['end']},"
            f"scheduled_block={row.get('scheduled_block', 2)},scheduled_fluid={row.get('scheduled_fluid', 1)},"
            f"random_chunks=3,block_entity_passes=1,entity_ticks=2"
            for dimension, row in worlds.items()
        )
        self._emit(
            "GRANT_SUMMARY", grant,
            f"ticks_after={after} start_server=1 end_server=1 chunk_loads={counts['chunk_loads']} "
            f"chunk_unloads={counts['chunk_unloads']} entity_loads=0 entity_unloads=0 joins=0 "
            f"disconnects=0 world_changes=0 worlds={summary_worlds}",
        )
        self._emit("ACK_REQUEST", grant, f"ticks_after={after}")
        self._emit("ACK", grant, f"ticks_after={after}")
        self.ticks = after
        return grant

    def text(self) -> str:
        return "\n".join(self.lines) + "\n"


def valid_trace(grants=5, scenario=False) -> TraceBuilder:
    builder = TraceBuilder()
    for index in range(grants):
        steps = ()
        chunk_loads = chunk_unloads = 0
        if scenario and index == 0:
            steps = ("blocks_entities_fluid",)
        builder.grant_tick(scenario_steps=steps, chunk_loads=chunk_loads, chunk_unloads=chunk_unloads,
                           scheduled={"scheduled_block": 2, "scheduled_fluid": 1})
    return builder


def scenario_trace() -> TraceBuilder:
    builder = TraceBuilder()
    builder.between("ENTITY_LOAD", f"dim={OVERWORLD} uuid={COW} type=minecraft:cow during_world=none")
    builder.between("ENTITY_LOAD", f"dim={OVERWORLD} uuid={ITEM} type=minecraft:item during_world=none")
    builder.between("PLAYER_JOIN", "uuid=00000000-0000-0000-0000-00000000aaaa dim=minecraft:overworld")
    for index in range(1, 430):
        steps = ()
        chunk_loads = chunk_unloads = 0
        if index == 40:
            steps = ("blocks_entities_fluid",)
        if index == 60:
            steps = ("chunk_ticket_add",)
            chunk_loads = 1
        if index == 300:
            steps = ("chunk_ticket_remove",)
            chunk_unloads = 1
        if index == 420:
            steps = ("chunk_ticket_readd",)
            chunk_loads = 1
        builder.grant_tick(scenario_steps=steps, chunk_loads=chunk_loads, chunk_unloads=chunk_unloads,
                           scheduled={"scheduled_block": 2, "scheduled_fluid": 1},
                           scenario_chunk="20,20" if steps and steps[0].startswith("chunk") else None)
        if index == 200:
            builder.between("PLAYER_DISCONNECT", "uuid=00000000-0000-0000-0000-00000000aaaa")
            builder.between("PLAYER_JOIN", "uuid=00000000-0000-0000-0000-00000000aaaa dim=minecraft:overworld")
    return builder


class TraceAuditTests(unittest.TestCase):
    def audit(self, text, **overrides):
        options = {"require_scenario": False, "minimum_grants": 3}
        options.update(overrides)
        return audit.audit_text(text, **options)

    def assertFails(self, text, pattern, **overrides):
        with self.assertRaisesRegex(audit.AuditFailure, pattern):
            self.audit(text, **overrides)

    def test_accepts_a_valid_multi_grant_trace(self):
        report = self.audit(valid_trace(grants=5).text())
        self.assertEqual(report["result"], "passed")
        self.assertEqual(report["grants"], 5)
        self.assertEqual(report["lastTickCounter"], 5)
        self.assertEqual(report["worldsByDimension"][OVERWORLD], 5)
        self.assertEqual(report["entityAge"]["ticked"], 10)
        self.assertEqual(report["perWorldCounters"][OVERWORLD]["scheduled_fluid"], 5)

    def test_rejects_a_sequence_gap(self):
        builder = valid_trace(grants=3)
        del builder.lines[4]
        self.assertFails(builder.text(), "sequence")

    def test_rejects_a_duplicate_world_tick_in_one_grant(self):
        builder = TraceBuilder()
        builder.grant_tick()
        builder.grant_tick(duplicate_dimension=END)
        builder.grant_tick()
        self.assertFails(builder.text(), "ticked where|ticked")

    def test_rejects_a_missing_dimension_in_one_grant(self):
        builder = TraceBuilder()
        builder.grant_tick()
        builder.grant_tick(skip_dimension=NETHER)
        builder.grant_tick()
        self.assertFails(builder.text(), "granted worlds ticked|ticked where")

    def test_rejects_a_world_tick_reordered_against_grant_order(self):
        builder = TraceBuilder()
        builder.grant_tick()
        builder.grant_tick(tick_order=(OVERWORLD, NETHER, END))
        builder.grant_tick()
        self.assertFails(builder.text(), "ticked where")

    def test_rejects_a_callback_outside_any_grant(self):
        builder = valid_trace(grants=2)
        builder.between("START_SERVER_TICK")
        self.assertFails(builder.text(), "outside an admitted grant")

    def test_rejects_a_world_tick_callback_outside_any_grant(self):
        builder = valid_trace(grants=2)
        builder.between("END_WORLD_TICK", f"dim={OVERWORLD} time=1")
        self.assertFails(builder.text(), "outside an admitted grant")

    def test_rejects_a_skipped_grant_identifier(self):
        builder = valid_trace(grants=2)
        builder.grant = 3
        builder.grant_tick()
        self.assertFails(builder.text(), "grant 4 where 3")

    def test_rejects_a_tick_counter_that_does_not_continue(self):
        builder = valid_trace(grants=2)
        builder.ticks = 7
        builder.grant_tick()
        self.assertFails(builder.text(), "does not continue")

    def test_rejects_an_acknowledgement_that_advances_by_more_than_one(self):
        builder = TraceBuilder()
        builder.grant_tick(ack_ticks=2)
        self.assertFails(builder.text(), "not by one")

    def test_rejects_world_time_that_moves_outside_a_grant(self):
        builder = TraceBuilder()
        builder.grant_tick()
        builder.time[OVERWORLD] += 1
        builder.grant_tick()
        builder.grant_tick()
        self.assertFails(builder.text(), "changed between grant")

    def test_rejects_world_time_that_advances_twice_in_one_grant(self):
        builder = TraceBuilder()
        builder.grant_tick(time_delta=2)
        self.assertFails(builder.text(), "advanced by 2 in grant")

    def test_rejects_entity_age_that_moves_between_grants(self):
        builder = TraceBuilder()
        builder.grant_tick()
        builder.ages[COW] += 1
        builder.grant_tick()
        builder.grant_tick()
        self.assertFails(builder.text(), "age changed between grant")

    def test_rejects_entity_age_that_moves_twice_in_one_grant(self):
        builder = TraceBuilder()
        builder.grant_tick(ages_delta=2)
        self.assertFails(builder.text(), "age moved by 2")

    def test_rejects_a_chunk_loaded_twice_without_an_unload(self):
        builder = TraceBuilder()
        builder.grant_tick(chunk_loads=1)
        builder.grant_tick(chunk_loads=1)
        self.assertFails(builder.text(), "loaded twice")

    def test_accepts_a_chunk_unload_and_reload_cycle(self):
        builder = TraceBuilder()
        builder.grant_tick(chunk_loads=1)
        builder.grant_tick(chunk_unloads=1)
        builder.grant_tick(chunk_loads=1)
        builder.grant_tick()
        report = self.audit(builder.text())
        self.assertEqual(report["totals"]["chunk_load"], 2)
        self.assertEqual(report["totals"]["chunk_unload"], 1)

    def test_rejects_a_world_chunk_event_claiming_a_world_that_is_not_open(self):
        builder = TraceBuilder()
        builder.grant_tick()
        builder.between("CHUNK_LOAD", f"dim={OVERWORLD} chunk=9,9 during_world={OVERWORLD}")
        self.assertFails(builder.text(), "claims world", minimum_grants=1)

    def test_rejects_a_grant_summary_that_disagrees_with_the_trace(self):
        builder = TraceBuilder()
        builder.grant_tick(chunk_loads=1)
        text = builder.text().replace("chunk_loads=1", "chunk_loads=2")
        self.assertFails(text, "summary chunk_loads")

    def test_rejects_a_grant_that_aborts(self):
        builder = TraceBuilder()
        builder.grant_tick()
        builder.grant += 1
        builder._emit("GRANT", builder.grant, f"ticks_before={builder.ticks} dimensions={'|'.join(DIMENSIONS)}")
        builder._emit("GRANT_ABORT", builder.grant, "reason=transaction-rejected")
        self.assertFails(builder.text(), "aborted")

    def test_rejects_a_run_that_stops_inside_a_grant(self):
        builder = TraceBuilder()
        builder.grant_tick()
        builder.grant += 1
        builder._emit("GRANT", builder.grant, f"ticks_before={builder.ticks} dimensions={'|'.join(DIMENSIONS)}")
        self.assertFails(builder.text(), "before its ACK")

    def test_rejects_the_rust_basic_fixed_tick_clock_in_the_same_run(self):
        text = valid_trace(grants=3).text()
        rust_log = "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address=127.0.0.1:1\nRS_FABRIC_RUST_FIXED_TICK_CLOCK_INSTALLED\n"
        self.assertFails(text, "Rust basic fixed tick clock", rust_log=rust_log)

    def test_accepts_a_rust_log_without_the_fixed_clock(self):
        report = self.audit(valid_trace(grants=3).text(), rust_log="RS_FABRIC_M3_RUST_TRANSPORT_LISTENING\n")
        self.assertFalse(report["rustFixedTickClockInstalled"])

    def test_rejects_a_run_below_the_minimum_grant_count(self):
        self.assertFails(valid_trace(grants=2).text(), "only 2 admitted grants", minimum_grants=3)

    def test_rejects_a_trace_with_no_lines(self):
        self.assertFails("server started normally\n", "no RS_FABRIC_M3_TICK_TRACE")

    def test_rejects_an_unknown_trace_kind(self):
        builder = valid_trace(grants=1)
        builder.between("SOMETHING_NEW")
        self.assertFails(builder.text(), "unknown trace kind")

    def test_rejects_a_scenario_step_that_failed(self):
        builder = TraceBuilder()
        builder.grant_tick()
        builder.between("SCENARIO_FAILED", "step=grant_40 error=java.lang.IllegalStateException")
        self.assertFails(builder.text(), "scenario step failed")

    def test_scenario_requirement_accepts_the_full_live_profile(self):
        report = self.audit(scenario_trace().text(), require_scenario=True, minimum_grants=400)
        self.assertEqual(report["totals"]["scenario_steps"], 4)
        self.assertEqual(report["totals"]["scenario_chunk_unloaded"], 1)
        self.assertEqual(report["totals"]["scenario_chunk_loaded"], 2)
        self.assertEqual(report["totals"]["player_disconnect"], 1)
        self.assertEqual(report["totals"]["player_join"], 2)

    def test_scenario_requirement_rejects_a_run_without_the_scenario(self):
        self.assertFails(valid_trace(grants=400).text(), "required coverage", require_scenario=True,
                         minimum_grants=400)

    def test_coverage_rejects_a_run_without_scheduled_fluid_ticks(self):
        builder = TraceBuilder()
        for _ in range(3):
            builder.grant_tick(scheduled={"scheduled_fluid": 0})
        self.assertFails(builder.text(), "scheduled_fluid never observed")

    def test_dimension_travel_requirement_rejects_a_run_without_a_world_change(self):
        self.assertFails(valid_trace(grants=3).text(), "player_world_change observed 0",
                         require_dimension_travel=True)

    def test_accepts_a_dimension_change_between_grants(self):
        builder = valid_trace(grants=2)
        builder.between("PLAYER_WORLD_CHANGE", f"uuid=00000000-0000-0000-0000-00000000aaaa from={OVERWORLD} to={END}")
        builder.grant_tick()
        report = self.audit(builder.text(), require_dimension_travel=True)
        self.assertEqual(report["totals"]["player_world_change"], 1)


if __name__ == "__main__":
    unittest.main()

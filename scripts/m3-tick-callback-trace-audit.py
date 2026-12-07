#!/usr/bin/env python3
"""Audit one live M3 Hybrid run's tick-callback trace (RS_FABRIC_M3_TICK_TRACE lines).

The trace is produced only when the Fabric server runs with RS_FABRIC_M3_TEST_TICK_CALLBACK_TRACE=1.
Every line is `RS_FABRIC_M3_TICK_TRACE seq=N kind=K grant=G key=value...`. The audit fails closed on:

* a sequence gap, duplicate, or reorder in the process-wide trace;
* a grant that is not exactly one GRANT followed by one ACK with the same grant id;
* a Fabric server or world tick callback outside an admitted grant;
* a dimension whose world tick ran zero or more than once in a grant, or in a different order than GRANT;
* a tick counter that does not advance exactly once per grant;
* world time or entity age that moves outside a grant, or moves by more than one per grant;
* a chunk load or unload that duplicates its previous state;
* a Rust fixed-tick clock installed in the same run (tick.rs must not drive the M3 Hybrid world);
* a run whose required scenario or counters were never observed (no vacuous pass).

It does not prove mod compatibility, durability, or the M3 exit clause. It checks this one trace.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
import re
import sys


TRACE_PREFIX = "RS_FABRIC_M3_TICK_TRACE "
RUST_FIXED_CLOCK_MARKER = "RS_FABRIC_RUST_FIXED_TICK_CLOCK_INSTALLED"
DIMENSION_RE = re.compile(r"^minecraft:[a-z0-9_./-]+$")

# Kinds that may only appear while an admitted grant is open.
IN_GRANT_ONLY = {
    "GRANT_SAMPLE", "START_SERVER_TICK", "START_WORLD_TICK", "END_WORLD_TICK", "END_SERVER_TICK",
    "ACK_SAMPLE", "GRANT_SUMMARY", "ACK_REQUEST", "ACK", "GRANT_ABORT", "ENTITY_AGE",
}
# Kinds that may appear between grants, or inside a grant; they never carry a tick callback.
ANY_TIME = {
    "GRANT", "CHUNK_LOAD", "CHUNK_UNLOAD", "ENTITY_LOAD", "ENTITY_UNLOAD", "PLAYER_JOIN",
    "PLAYER_DISCONNECT", "PLAYER_WORLD_CHANGE", "SCENARIO_STEP", "SCENARIO_FAILED",
}
KNOWN_KINDS = IN_GRANT_ONLY | ANY_TIME
SUMMARY_WORLD_RE = re.compile(r"^(?P<dim>minecraft:[a-z0-9_./-]+):(?P<rest>.*)$")

# The live scenario is deterministic: these grants host the four scenario steps.
SCENARIO_GRANTS = {40: "blocks_entities_fluid", 60: "chunk_ticket_add", 300: "chunk_ticket_remove",
                   420: "chunk_ticket_readd"}
SCENARIO_CHUNK = "20,20"


class AuditFailure(ValueError):
    """Raised for every invariant violation; the message names the first failing line."""


def _int(event: dict, fields: dict[str, str], key: str) -> int:
    try:
        return int(fields[key])
    except (KeyError, ValueError) as error:
        raise AuditFailure(f"line {event['line']} ({event['kind']}): {key} must be an integer") from error


def parse_fields(tokens: list[str]) -> dict[str, str]:
    fields: dict[str, str] = {}
    for token in tokens:
        key, separator, value = token.partition("=")
        if not separator or not key:
            raise AuditFailure(f"malformed trace field {token!r}")
        if key in fields:
            raise AuditFailure(f"duplicate trace field {key!r}")
        fields[key] = value
    return fields


def parse_events(text: str) -> list[dict]:
    events = []
    for number, line in enumerate(text.splitlines(), 1):
        index = line.find(TRACE_PREFIX)
        if index < 0:
            continue
        tokens = line[index + len(TRACE_PREFIX):].split()
        if len(tokens) < 3:
            raise AuditFailure(f"line {number}: trace line lacks seq, kind, or grant")
        fields = parse_fields(tokens)
        for required in ("seq", "kind", "grant"):
            if required not in fields:
                raise AuditFailure(f"line {number}: trace line lacks {required}")
        if fields["kind"] not in KNOWN_KINDS:
            raise AuditFailure(f"line {number}: unknown trace kind {fields['kind']!r}")
        try:
            sequence = int(fields.pop("seq"))
            grant = int(fields.pop("grant"))
        except ValueError as error:
            raise AuditFailure(f"line {number}: seq and grant must be integers") from error
        kind = fields.pop("kind")
        events.append({"line": number, "seq": sequence, "grant": grant, "kind": kind, "fields": fields})
    return events


def check_sequence(events: list[dict]) -> None:
    for index, event in enumerate(events, 1):
        if event["seq"] != index:
            raise AuditFailure(
                f"line {event['line']}: trace sequence {event['seq']} where {index} was expected"
                " (gap, duplicate, or reorder)")


def dimensions_of(value: str) -> list[str]:
    dimensions = value.split("|") if value else []
    for dimension in dimensions:
        if not DIMENSION_RE.match(dimension):
            raise AuditFailure(f"invalid dimension id {dimension!r}")
    if len(set(dimensions)) != len(dimensions):
        raise AuditFailure("a grant lists the same dimension twice")
    return dimensions


def parse_worlds_summary(value: str) -> dict[str, dict[str, int]]:
    rows: dict[str, dict[str, int]] = {}
    if not value:
        return rows
    for item in value.split("|"):
        match = SUMMARY_WORLD_RE.match(item)
        if match is None:
            raise AuditFailure(f"malformed world summary {item!r}")
        counts = {}
        for pair in match.group("rest").split(","):
            key, _, number = pair.partition("=")
            counts[key] = int(number)
        rows[match.group("dim")] = counts
    return rows


def audit_grants(events: list[dict]) -> dict:
    """Walk the trace as a state machine: outside grants, or inside exactly one grant window."""
    counters: Counter = Counter()
    totals: dict = defaultdict(int)
    samples: dict[int, dict] = {}
    state = None
    previous_ack_ticks: int | None = None
    previous_grant: int | None = None
    expected_grant = 1
    grant_count = 0
    worlds_by_dimension: Counter = Counter()
    chunk_state: dict[str, str] = {}
    entity_ages: dict[str, dict] = {}

    def fail(event: dict, message: str) -> None:
        raise AuditFailure(f"line {event['line']} (grant {event['grant']}, {event['kind']}): {message}")

    for event in events:
        kind, grant, fields = event["kind"], event["grant"], event["fields"]
        if state is None:
            if grant != 0 and kind != "GRANT":
                fail(event, f"event names grant {grant} while no grant is open")
            if kind in IN_GRANT_ONLY:
                fail(event, "tick callback or sample outside an admitted grant")
            if kind == "GRANT":
                if grant != expected_grant:
                    fail(event, f"grant {grant} where {expected_grant} was expected (skipped or duplicate grant)")
                ticks_before = _int(event, fields, "ticks_before")
                if previous_ack_ticks is not None and ticks_before != previous_ack_ticks:
                    fail(event, f"tick counter {ticks_before} does not continue from {previous_ack_ticks}")
                dimensions = dimensions_of(fields.get("dimensions", ""))
                if not dimensions:
                    fail(event, "grant lists no loaded dimensions")
                state = {
                    "grant": grant, "ticks_before": ticks_before, "dimensions": dimensions,
                    "phase": "pre", "world_index": 0, "open_world": None, "started": 0, "ended": 0,
                    "worlds": Counter(), "counts": Counter(), "world_time_start": {},
                    "world_time_end": {},
                }
                counters["grants"] += 1
                grant_samples = {"time": {}, "ages": {}}
                samples[grant] = {"grant_start": grant_samples}
                continue
            if kind in ANY_TIME:
                if fields.get("during_world", "none") != "none":
                    fail(event, f"claims world {fields['during_world']} is ticking outside an admitted grant")
                _record_free_event(event, chunk_state, totals)
                continue
            fail(event, "unknown event between grants")

        # Inside a grant window.
        if grant != state["grant"]:
            fail(event, f"event belongs to grant {grant} but grant {state['grant']} is open")
        phase = state["phase"]
        if kind == "GRANT":
            fail(event, "a second GRANT opened before the previous grant was acknowledged")
        if kind in ("CHUNK_LOAD", "CHUNK_UNLOAD", "ENTITY_LOAD", "ENTITY_UNLOAD", "PLAYER_JOIN",
                    "PLAYER_DISCONNECT", "PLAYER_WORLD_CHANGE", "SCENARIO_STEP", "SCENARIO_FAILED"):
            _record_free_event(event, chunk_state, totals)
            state["counts"][kind] += 1
            if kind in ("CHUNK_LOAD", "CHUNK_UNLOAD", "ENTITY_LOAD", "ENTITY_UNLOAD"):
                world = fields.get("during_world", "none")
                if world != "none" and world != state["open_world"]:
                    fail(event, f"during_world={world} while {state['open_world']} is open")
                if world == "none" and state["open_world"] is not None:
                    fail(event, "during_world=none while a world tick is open")
            continue
        if kind == "GRANT_SAMPLE":
            if phase != "pre":
                fail(event, "grant sample after the server tick started")
            dimension = fields.get("dim", "")
            samples[grant]["grant_start"]["time"][dimension] = _int(event, fields, "time")
            continue
        if kind == "ENTITY_AGE":
            sample = fields.get("sample")
            if sample == "GRANT_SAMPLE":
                if phase != "pre":
                    fail(event, "grant-start entity sample after the server tick started")
                bucket = samples[grant]["grant_start"]["ages"]
            elif sample == "ACK_SAMPLE":
                if phase != "acknowledge":
                    fail(event, "acknowledge entity sample before END_SERVER_TICK")
                bucket = samples[grant].setdefault("ack", {"time": {}, "ages": {}})["ages"]
            else:
                fail(event, f"unknown entity sample {sample!r}")
            bucket[fields.get("uuid", "")] = _int(event, fields, "age")
            continue
        if kind == "START_SERVER_TICK":
            if phase != "pre":
                fail(event, "START_SERVER_TICK out of order")
            state["phase"] = "server"
            counters["start_server"] += 1
            continue
        if kind == "START_WORLD_TICK":
            if phase != "server" or state["open_world"] is not None:
                fail(event, "START_WORLD_TICK outside the server tick or inside another world tick")
            dimension = fields.get("dim", "")
            if state["world_index"] >= len(state["dimensions"]):
                fail(event, f"extra world tick for {dimension} beyond the granted dimension list")
            expected = state["dimensions"][state["world_index"]]
            if dimension != expected:
                fail(event, f"world {dimension} ticked where {expected} was expected (reorder or duplicate)")
            state["open_world"] = dimension
            state["worlds"][dimension] += 1
            state["world_time_start"][dimension] = _int(event, fields, "time")
            continue
        if kind == "END_WORLD_TICK":
            dimension = fields.get("dim", "")
            if state["open_world"] != dimension:
                fail(event, f"END_WORLD_TICK for {dimension} without its matching START")
            state["world_time_end"][dimension] = _int(event, fields, "time")
            state["open_world"] = None
            state["world_index"] += 1
            continue
        if kind == "END_SERVER_TICK":
            if phase != "server" or state["open_world"] is not None:
                fail(event, "END_SERVER_TICK before every world tick ended, or without START_SERVER_TICK")
            if state["world_index"] != len(state["dimensions"]):
                fail(event, f"server tick ended after {state['world_index']} of "
                            f"{len(state['dimensions'])} granted worlds ticked")
            state["phase"] = "acknowledge"
            counters["end_server"] += 1
            continue
        if kind == "ACK_SAMPLE":
            if phase != "acknowledge":
                fail(event, "acknowledge sample before END_SERVER_TICK")
            dimension = fields.get("dim", "")
            samples[grant].setdefault("ack", {"time": {}, "ages": {}})
            samples[grant]["ack"]["time"][dimension] = _int(event, fields, "time")
            continue
        if kind == "GRANT_SUMMARY":
            if phase != "acknowledge":
                fail(event, "summary before END_SERVER_TICK")
            _check_summary(event, state, fields)
            state["summary"] = True
            continue
        if kind == "ACK_REQUEST":
            if phase != "acknowledge" or not state.get("summary"):
                fail(event, "ACK_REQUEST without a grant summary after END_SERVER_TICK")
            state["phase"] = "ack_requested"
            state["ticks_after"] = _int(event, fields, "ticks_after")
            continue
        if kind == "ACK":
            if phase != "ack_requested":
                fail(event, "ACK without ACK_REQUEST")
            ticks_after = _int(event, fields, "ticks_after")
            if ticks_after != state["ticks_before"] + 1:
                fail(event, f"tick counter advanced from {state['ticks_before']} to {ticks_after}, not by one")
            _close_grant(event, state, samples, entity_ages, counters, totals, worlds_by_dimension)
            previous_ack_ticks = ticks_after
            previous_grant = grant
            grant_count += 1
            expected_grant = grant + 1
            state = None
            continue
        if kind == "GRANT_ABORT":
            fail(event, f"grant aborted ({fields.get('reason', 'unknown')}); a clean run must not abort")
        fail(event, "unexpected event inside a grant")

    if state is not None:
        raise AuditFailure(f"run ended inside grant {state['grant']} before its ACK")
    return {
        "grants": grant_count,
        "lastGrant": previous_grant or 0,
        "lastTickCounter": previous_ack_ticks,
        "counters": dict(counters),
        "totals": dict(totals),
        "worldsByDimension": dict(worlds_by_dimension),
        "entityAgeTicked": totals.get("entity_age_ticked", 0),
        "entityAgeUnchanged": totals.get("entity_age_unchanged", 0),
        "entityAgeChanged": totals.get("entity_age_changed", 0),
        "timeAdvancedPerGrant": totals.get("time_advanced", 0),
    }


def _record_free_event(event: dict, chunk_state: dict[str, str], totals: dict) -> None:
    kind, fields = event["kind"], event["fields"]
    if kind in ("CHUNK_LOAD", "CHUNK_UNLOAD"):
        key = f"{fields.get('dim', '')}@{fields.get('chunk', '')}"
        desired = "loaded" if kind == "CHUNK_LOAD" else "unloaded"
        if chunk_state.get(key) == desired:
            raise AuditFailure(f"line {event['line']}: {key} {desired} twice without the opposite event")
        chunk_state[key] = desired
        totals[kind.lower()] = totals.get(kind.lower(), 0) + 1
        if fields.get("chunk") == SCENARIO_CHUNK and fields.get("dim") == "minecraft:overworld":
            totals[f"scenario_chunk_{desired}"] = totals.get(f"scenario_chunk_{desired}", 0) + 1
    elif kind in ("ENTITY_LOAD", "ENTITY_UNLOAD"):
        totals[kind.lower()] = totals.get(kind.lower(), 0) + 1
        if fields.get("type") == "minecraft:cow":
            totals[f"{kind.lower()}_cow"] = totals.get(f"{kind.lower()}_cow", 0) + 1
        if fields.get("type") == "minecraft:item":
            totals[f"{kind.lower()}_item"] = totals.get(f"{kind.lower()}_item", 0) + 1
    elif kind == "PLAYER_JOIN":
        totals["player_join"] = totals.get("player_join", 0) + 1
    elif kind == "PLAYER_DISCONNECT":
        totals["player_disconnect"] = totals.get("player_disconnect", 0) + 1
    elif kind == "PLAYER_WORLD_CHANGE":
        totals["player_world_change"] = totals.get("player_world_change", 0) + 1
    elif kind == "SCENARIO_FAILED":
        raise AuditFailure(f"line {event['line']}: scenario step failed: {event['fields']}")
    elif kind == "SCENARIO_STEP":
        totals["scenario_steps"] = totals.get("scenario_steps", 0) + 1
        step = event["fields"].get("step", "")
        totals[f"scenario:{step}"] = totals.get(f"scenario:{step}", 0) + 1


def _check_summary(event: dict, state: dict, fields: dict[str, str]) -> None:
    counts = state["counts"]
    summary_worlds = parse_worlds_summary(fields.get("worlds", ""))
    if _int(event, fields, "start_server") != 1 or _int(event, fields, "end_server") != 1:
        raise AuditFailure(f"line {event['line']}: grant {state['grant']} ran "
                           f"{fields.get('start_server')} server starts and {fields.get('end_server')} server ends")
    if set(summary_worlds) != set(state["dimensions"]):
        raise AuditFailure(f"line {event['line']}: summary worlds {sorted(summary_worlds)} differ from the "
                           f"granted dimensions {state['dimensions']}")
    for dimension in state["dimensions"]:
        row = summary_worlds[dimension]
        if row.get("start") != 1 or row.get("end") != 1:
            raise AuditFailure(f"line {event['line']}: {dimension} ticked {row.get('start')} times, "
                               f"ended {row.get('end')} times in grant {state['grant']}")
    for key, count_kind in (("chunk_loads", "CHUNK_LOAD"), ("chunk_unloads", "CHUNK_UNLOAD"),
                            ("entity_loads", "ENTITY_LOAD"), ("entity_unloads", "ENTITY_UNLOAD"),
                            ("joins", "PLAYER_JOIN"), ("disconnects", "PLAYER_DISCONNECT"),
                            ("world_changes", "PLAYER_WORLD_CHANGE")):
        if _int(event, fields, key) != counts.get(count_kind, 0):
            raise AuditFailure(f"line {event['line']}: summary {key}={fields.get(key)} differs from "
                               f"{counts.get(count_kind, 0)} {count_kind} events in grant {state['grant']}")
    state["summary_worlds"] = summary_worlds


def _close_grant(event, state, samples, entity_ages, counters, totals, worlds_by_dimension) -> None:
    grant = state["grant"]
    start = samples[grant]["grant_start"]
    ack = samples[grant].get("ack", {"time": {}, "ages": {}})
    if set(start["time"]) != set(state["dimensions"]) or set(ack["time"]) != set(state["dimensions"]):
        raise AuditFailure(f"line {event['line']}: grant {grant} lacks world-time samples for every dimension")
    for dimension in state["dimensions"]:
        delta = ack["time"][dimension] - start["time"][dimension]
        if delta != 1:
            raise AuditFailure(f"line {event['line']}: {dimension} world time advanced by {delta} "
                               f"in grant {grant}; exactly one per admitted tick is required")
        totals["time_advanced"] = totals.get("time_advanced", 0) + 1
        worlds_by_dimension[dimension] += 1
    for uuid, age_before in start["ages"].items():
        if uuid not in ack["ages"]:
            continue
        delta = ack["ages"][uuid] - age_before
        if delta < 0 or delta > 1:
            raise AuditFailure(f"line {event['line']}: entity {uuid} age moved by {delta} in grant {grant}")
        totals["entity_age_ticked" if delta == 1 else "entity_age_unchanged"] = \
            totals.get("entity_age_ticked" if delta == 1 else "entity_age_unchanged", 0) + 1
    # Ages and time must stay still until the next grant. Keep the ACK samples for that check.
    entity_ages[grant] = ack
    samples[grant]["ack"] = ack
    counters["acks"] += 1


def check_no_progress_between_grants(events: list[dict], samples: dict[int, dict]) -> None:
    """Time and ages sampled at ACK must equal the next GRANT samples: no progress without a grant."""
    last_ack: dict | None = None
    last_grant = None
    for event in events:
        if event["kind"] == "GRANT":
            if last_ack is not None:
                start = samples[event["grant"]]["grant_start"]
                if start["time"] != last_ack["time"]:
                    raise AuditFailure(f"line {event['line']}: world time changed between grant {last_grant} "
                                       f"and grant {event['grant']} with no admitted tick")
                for uuid, age in last_ack["ages"].items():
                    if uuid in start["ages"] and start["ages"][uuid] != age:
                        raise AuditFailure(f"line {event['line']}: entity {uuid} age changed between grant "
                                           f"{last_grant} and grant {event['grant']} with no admitted tick")
            last_ack = samples[event["grant"]].get("ack")
            last_grant = event["grant"]


def scenario_requirements(totals: dict) -> list[str]:
    required = {
        "scenario_steps": 4,
        "scenario:blocks_entities_fluid": 1,
        "scenario:chunk_ticket_add": 1,
        "scenario:chunk_ticket_remove": 1,
        "scenario:chunk_ticket_readd": 1,
        "scenario_chunk_unloaded": 1,
        "scenario_chunk_loaded": 2,
        "entity_load_cow": 1,
        "entity_load_item": 1,
        "player_join": 2,
        "player_disconnect": 1,
    }
    missing = []
    for key, minimum in required.items():
        if totals.get(key, 0) < minimum:
            missing.append(f"{key} observed {totals.get(key, 0)} < {minimum}")
    return missing


def counter_requirements(counters: dict[str, int]) -> list[str]:
    missing = []
    for key in ("block_entity_passes", "random_chunks", "entity_ticks", "scheduled_block",
                "scheduled_fluid"):
        if counters.get(key, 0) < 1:
            missing.append(f"{key} never observed in the Overworld")
    return missing


def audit_text(text: str, *, require_scenario: bool, minimum_grants: int,
               rust_log: str | None = None, require_dimension_travel: bool = False) -> dict:
    events = parse_events(text)
    if not events:
        raise AuditFailure("no RS_FABRIC_M3_TICK_TRACE lines were found")
    check_sequence(events)
    result = audit_grants(events)
    samples = _collect_samples(events)
    check_no_progress_between_grants(events, samples)
    per_world = _per_world_totals(events)
    if result["grants"] < minimum_grants:
        raise AuditFailure(f"only {result['grants']} admitted grants; {minimum_grants} are required")
    if rust_log is not None and RUST_FIXED_CLOCK_MARKER in rust_log:
        raise AuditFailure("the Rust basic fixed tick clock was installed in this M3 Hybrid run")
    overworld_counters = per_world.get("minecraft:overworld", {})
    missing = counter_requirements(overworld_counters)
    if require_scenario:
        missing.extend(scenario_requirements(result["totals"]))
    if require_dimension_travel and result["totals"].get("player_world_change", 0) < 1:
        missing.append("player_world_change observed 0 < 1")
    if missing:
        raise AuditFailure("required coverage was not observed: " + "; ".join(missing))
    return {
        "result": "passed",
        "grants": result["grants"],
        "lastTickCounter": result["lastTickCounter"],
        "worldsByDimension": result["worldsByDimension"],
        "perWorldCounters": per_world,
        "totals": result["totals"],
        "entityAge": {
            "ticked": result["entityAgeTicked"],
            "unchangedWithinGrant": result["entityAgeUnchanged"],
        },
        "counterKinds": sorted(overworld_counters),
        "rustFixedTickClockInstalled": bool(rust_log is not None and RUST_FIXED_CLOCK_MARKER in rust_log),
        "invariants": [
            "sequence is gap-free and in order",
            "each grant has one GRANT, one START/END_SERVER_TICK, one START/END_WORLD_TICK per granted dimension in GRANT order, one ACK_REQUEST and one ACK",
            "no server or world tick callback happens outside an admitted grant",
            "the tick counter advances exactly once per grant with no skipped or duplicate grant",
            "world time advances exactly once per grant per dimension and never between grants",
            "entity age never moves between grants and moves at most once per grant",
            "chunk load and unload alternate per chunk",
            "the Rust basic fixed tick clock is absent from this run (when a Rust log is given)",
        ],
    }


def _collect_samples(events: list[dict]) -> dict[int, dict]:
    samples: dict[int, dict] = {}
    for event in events:
        grant = event["grant"]
        if grant == 0:
            continue
        bucket = samples.setdefault(grant, {"grant_start": {"time": {}, "ages": {}}})
        fields = event["fields"]
        if event["kind"] == "GRANT_SAMPLE":
            bucket["grant_start"]["time"][fields["dim"]] = int(fields["time"])
        elif event["kind"] == "ACK_SAMPLE":
            bucket.setdefault("ack", {"time": {}, "ages": {}})["time"][fields["dim"]] = int(fields["time"])
        elif event["kind"] == "ENTITY_AGE":
            key = "grant_start" if fields.get("sample") == "GRANT_SAMPLE" else "ack"
            bucket.setdefault(key, {"time": {}, "ages": {}})["ages"][fields["uuid"]] = int(fields["age"])
    return samples


def _per_world_totals(events: list[dict]) -> dict[str, dict[str, int]]:
    totals: dict[str, Counter] = defaultdict(Counter)
    for event in events:
        if event["kind"] != "GRANT_SUMMARY":
            continue
        for dimension, row in parse_worlds_summary(event["fields"].get("worlds", "")).items():
            totals[dimension]["start"] += row.get("start", 0)
            totals[dimension]["end"] += row.get("end", 0)
            for key in ("scheduled_block", "scheduled_fluid", "random_chunks", "block_entity_passes",
                        "entity_ticks"):
                totals[dimension][key] += row.get(key, 0)
    return {dimension: dict(counter) for dimension, counter in totals.items()}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--log", type=Path, required=True, help="server log that contains the trace lines")
    parser.add_argument("--rust-log", type=Path, help="runtime log to check the Rust fixed-clock marker")
    parser.add_argument("--output", type=Path, help="write the audit report as JSON")
    parser.add_argument("--minimum-grants", type=int, default=100)
    parser.add_argument("--require-scenario", action="store_true",
                        help="require the fixed live scenario (blocks, entities, chunk ticket cycle)")
    parser.add_argument("--require-dimension-travel", action="store_true")
    args = parser.parse_args(argv)
    try:
        raw = args.log.read_bytes()
        rust_log = args.rust_log.read_text(encoding="utf-8", errors="replace") if args.rust_log else None
        report = audit_text(
            raw.decode("utf-8", errors="replace"), require_scenario=args.require_scenario,
            minimum_grants=args.minimum_grants, rust_log=rust_log,
            require_dimension_travel=args.require_dimension_travel,
        )
    except (OSError, UnicodeDecodeError, ValueError) as error:
        sys.stderr.write(f"M3 tick-callback trace audit failed: {error}\n")
        return 2
    report["logSha256"] = hashlib.sha256(raw).hexdigest()
    report["logBytes"] = len(raw)
    output = json.dumps(report, ensure_ascii=False, sort_keys=True, indent=2) + "\n"
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(output, encoding="utf-8")
    else:
        sys.stdout.write(output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

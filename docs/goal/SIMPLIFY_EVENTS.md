# Typed event stream (step b)

**Problem.** Rust (303 distinct markers) and Java (549) print `RS_FABRIC_FOO key=value` lines to the console,
mixed with vanilla output, and Python verifiers regex them back. A field rename breaks a verifier silently,
and every consumer re-implements parsing and number validation.

**Design.**

- **One channel.** When `RS_FABRIC_EVENTS=<path>` is set, the runtime appends one JSON object per line to that
  file. Rust and Java run in one process; each opens the file in append mode and writes a whole line with one
  `write` call, so lines do not interleave. Unset means no events. Vanilla stdout is untouched.
- **One envelope.** `{"event": "<Kind>", ...snake_case fields}`. No version, no timestamp; file order is the order.
- **One schema: the Python dataclasses** in `scripts/rs_events.py`, joined as `Event = A | B | ...`. `parse`
  rejects unknown or non-string tags, duplicate, missing or extra keys, wrong value types (a `bool` is not an
  `int`) and negative integers (every integer is a count or a mask, as the old `\d+` regexes required).
  `one(events, Kind)` returns the single event of a kind or raises.
- **Generic emitters.** Rust keeps one `#[serde(tag = "event")]` enum, because it is the smallest form there.
  Java has no event types at all: `RsFabricEvents.emit("Kind", Map.of("field", value, ...))`.
- **Sync is one Python test** (`scripts/test_rs_events.py`). It reads the Rust enum variants with their field
  names and every Java `RsFabricEvents.emit("Kind", ...)` statement with its `Map.of` keys, and asserts that
  kind -> field names equals the dataclass union. A new kind, a renamed field or a non-literal kind on either side
  fails it. Value types are checked by `parse` at run time, not by the unit test. No generator, no golden file.
- **Absence is provable.** The Rust runtime's first line is `RuntimeStarted`. `rs_events.read(path, console)` and
  `Run.from_log` fail when the file is missing (the launch never attached it), when the last line is torn, when
  the stream does not start with `RuntimeStarted` (the runtime never saw the variable), or when the console
  contains `rs-fabric event stream write failed`, which both emitters print on any write error. So "no
  `WorldTimeSummary`" means Java did not emit one, not that the stream was lost.
- **Verifier input.** `rs_events.Run(console, events)` is what one runtime process left. Verifiers take one `Run`
  instead of the console text, so moving a domain onto events adds no parameters.

**Domain migrated: M3 world time.** Old paths are deleted, not kept.

| Event | Emitter | Replaces |
|---|---|---|
| `RuntimeStarted` | Rust `main` | new: proves the runtime saw `RS_FABRIC_EVENTS` |
| `HybridTimeAuthority` | Rust `java_bridge.rs` | `RS_FABRIC_M3_HYBRID_TIME_AUTHORITY` (`runtime_pending`/`java_fallback` became the bool `rust_time_profile_admitted`) |
| `RuntimeTimeAdmission` | Rust `m3_tick_gate.rs` | `RS_FABRIC_M3_RUNTIME_TIME_ADMISSION`; one bool, `evidence_verified` (`mode` was derived from it) |
| `WorldTimeSummary` | Java `M3TickTransactionApplier` | `RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY` (constant fields dropped) |
| `WorldOwnerFinalMap` | Java `M3TickTransactionApplier` | `RS_FABRIC_M3_WORLD_OWNER_FINAL` rows and `..._FINAL_MAP` (same data, printed twice) |
| (deleted) | Rust `main.rs` | `RS_FABRIC_M3_HYBRID_PROFILE`: constant prose plus the session count and bind address the harness passed in |
| (deleted) | Java agent | `RS_FABRIC_M3_RUST_TIME_TRANSFORM_ADMISSION`: Rust admits only the pinned evidence hash and reports it in `RuntimeTimeAdmission` |

**Check dropped.** `phase4-smoke.py` accepted the world-time summary and final owner map only when the console
prefix was `[hh:mm:ss] [Server thread/INFO] (Minecraft) [STDOUT]:`, i.e. printed on the server thread. Event lines
carry no thread, so that provenance check is gone. Both events are emitted from the server-stop callback.

Consumers moved: the persistent Rust time, player-action and repeat-stop-overlap smokes, `phase4-smoke.py` and
`m3-installed-player-session-smoke.py`. `m3-hybrid-tick-authority-audit.py` keeps the old format: it decodes one
archived, hash-pinned log.

**Left for the next steps, on purpose.**
- `RS_FABRIC_M3_TICK_GATE_COMPLETE` (tick-gate domain): two Rust emitters, about 30 consumer sites, and
  `phase4-smoke.py` waits on it to decide when a run has finished, so the wait loop must read the event file first.
- `RS_FABRIC_M3_WORLD_DOMAIN_SUMMARY` and `..._DISPATCH_SUMMARY` (Java world-dispatch domain): also emitted in
  Java-owned runs and checked together with per-tick dispatch markers that are not migrated.

**Size** (against `main` 45195618, excluding this doc and the lint baseline): production code +391 −394
(net −3), tests +209 −216 (net −7). The new modules (`rs_events.py` 121, `event_stream.rs` 47,
`RsFabricEvents.java` 31) cost almost all of what the consumers lost; later domains reuse them, so each further
migration should come out well below zero. The PR lists each file.

**Pins.** The frontend and observer agent jars changed; the bridge jar and the classpath profile did not.

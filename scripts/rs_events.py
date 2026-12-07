"""Typed RS_FABRIC event stream, one tagged JSON object per line (docs/goal/SIMPLIFY_EVENTS.md).

These dataclasses are the only schema; test_rs_events.py checks every Rust and Java emitter against them.
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any, get_args, get_origin, get_type_hints

ENV = "RS_FABRIC_EVENTS"
WRITE_FAILED = "rs-fabric event stream write failed"


@dataclass(frozen=True)
class RuntimeStarted:
    """The Rust runtime's first line, proving it saw ENV."""


@dataclass(frozen=True)
class HybridTimeAuthority:
    rust_time_profile_admitted: bool
    modpack_fingerprint_sha256: str
    classpath_profile_sha256: str
    observer_agent_sha256: str
    world_authority_native_agent_sha256: str
    server_jar_sha256: str


@dataclass(frozen=True)
class RuntimeTimeAdmission:
    evidence_verified: bool


@dataclass(frozen=True)
class WorldTimeSummary:
    rust_time_ticks: int
    domain_world_ticks: int
    domain_server_ticks: int
    java_time_fallback_ticks: dict[str, int]


@dataclass(frozen=True)
class WorldOwnerFinalMap:
    rust_masks: dict[str, int]
    java_masks: dict[str, int]


Event = RuntimeStarted | HybridTimeAuthority | RuntimeTimeAdmission | WorldTimeSummary | WorldOwnerFinalMap
KINDS: dict[str, type[Event]] = {kind.__name__: kind for kind in get_args(Event)}


def _valid(hint: object, value: object) -> bool:
    if get_origin(hint) is dict:
        item_hint = get_args(hint)[1]
        return isinstance(value, dict) and all(type(k) is str and _valid(item_hint, v) for k, v in value.items())
    if hint is int:
        return type(value) is int and value >= 0
    return type(value) is hint


def _unique(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    if len(dict(pairs)) != len(pairs):
        raise ValueError(f"duplicate keys: {pairs}")
    return dict(pairs)


def parse(line: str) -> Event:
    """Unknown or non-string tags, duplicate, missing or extra fields, and wrong value types are errors.

    Integers are non-negative counts or masks, and a bool is not an int.
    """
    fields: Any = json.loads(line, object_pairs_hook=_unique)
    tag = fields.pop("event", None) if isinstance(fields, dict) else None
    kind = KINDS.get(tag) if type(tag) is str else None
    hints = get_type_hints(kind) if kind else {}
    if kind is None or fields.keys() != hints.keys() or not all(_valid(hints[k], v) for k, v in fields.items()):
        raise ValueError(f"malformed event: {line}")
    return kind(**fields)


def read(path: Path, console: str) -> list[Event]:
    """One run's events. A missing file (FileNotFoundError), a torn last line, a stream that does not start with
    RuntimeStarted, or a write failure reported on the console fails, so absence checks cannot pass vacuously."""
    text = path.read_text(encoding="utf-8")
    events = [parse(line) for line in text.split("\n")[:-1]] if text.endswith("\n") else []
    if WRITE_FAILED in console or not events or events[0] != RuntimeStarted():
        raise ValueError(f"event stream {path} is incomplete")
    return events


def path_for(log_path: Path) -> Path:
    return log_path.with_name(f"{log_path.name}.events.jsonl")


def attach(environment: dict[str, str], log_path: Path) -> None:
    """Point the runtime at a fresh event stream beside its console log."""
    path_for(log_path).unlink(missing_ok=True)
    environment[ENV] = str(path_for(log_path))


@dataclass(frozen=True)
class Run:
    """What one runtime process left: its console text and its event stream."""

    console: str
    events: list[Event]

    @classmethod
    def from_log(cls, log_path: Path) -> Run:
        console = log_path.read_text(encoding="utf-8", errors="replace")
        return cls(console, read(path_for(log_path), console))


def one[E: Event](events: list[Event], kind: type[E]) -> E:
    matches = [event for event in events if isinstance(event, kind)]
    if len(matches) != 1:
        raise ValueError(f"expected exactly one {kind.__name__} event, found {len(matches)}")
    return matches[0]

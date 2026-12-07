"""The dataclasses in rs_events.py are the schema; every Rust and Java emitter must match them."""

import dataclasses
import re
import tempfile
import unittest
from pathlib import Path

import rs_events

ROOT = Path(__file__).resolve().parent.parent


def emitted_fields() -> dict[str, set[str]]:
    """Kind -> field names, from the Rust enum and from every Java `RsFabricEvents.emit("Kind", ...)` statement."""
    rust = (ROOT / "runtime-rust/src/event_stream.rs").read_text(encoding="utf-8")
    enum = rust.split("pub enum Event<'a> {", 1)[1].split("\n}", 1)[0]
    kinds = {name: set(re.findall(r"(\w+):", body)) for name, body in re.findall(r"(\w+) \{([^}]*)\}", enum)}
    kinds |= {name: set() for name in re.findall(r"^    (\w+),$", enum, re.MULTILINE)}
    for source in (ROOT / "fabric-frontend/src").rglob("*.java"):
        text = source.read_text(encoding="utf-8")
        calls = re.findall(r'RsFabricEvents\.emit\("(\w+)",(.*?);', text, re.DOTALL)
        if len(calls) != text.count("RsFabricEvents.emit("):
            raise AssertionError(f"{source}: emit must name its kind with a string literal")
        kinds |= {name: set(re.findall(r'"([a-z_]+)",', body)) for name, body in calls}
    return kinds


class SchemaTests(unittest.TestCase):
    def test_every_emitter_matches_the_dataclass_union(self) -> None:
        schema = {tag: {field.name for field in dataclasses.fields(kind)} for tag, kind in rs_events.KINDS.items()}
        self.assertEqual(emitted_fields(), schema)

    def test_rejects_malformed_lines(self) -> None:
        for line in (
            '{"event":"Unknown"}',
            '{"event":1}',
            "[1]",
            '{"event":"RuntimeTimeAdmission"}',
            '{"event":"RuntimeTimeAdmission","evidence_verified":true,"extra":1}',
            '{"event":"RuntimeTimeAdmission","evidence_verified":true,"evidence_verified":false}',
            '{"event":"WorldOwnerFinalMap","rust_masks":{"a":-1},"java_masks":{}}',
            '{"event":"WorldOwnerFinalMap","rust_masks":{"a":true},"java_masks":{}}',
        ):
            with self.subTest(line=line), self.assertRaises(ValueError):
                rs_events.parse(line)

    def test_read_rejects_a_stream_that_cannot_prove_absence(self) -> None:
        started = '{"event":"RuntimeStarted"}\n'
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "events.jsonl"
            with self.assertRaises(FileNotFoundError):
                rs_events.read(path, "")
            for text, console in (("", ""), (started, rs_events.WRITE_FAILED), (started + '{"event"', "")):
                path.write_text(text, encoding="utf-8")
                with self.subTest(text=text, console=console), self.assertRaises(ValueError):
                    rs_events.read(path, console)
            path.write_text(started, encoding="utf-8")
            self.assertEqual(rs_events.read(path, ""), [rs_events.RuntimeStarted()])


if __name__ == "__main__":
    unittest.main()

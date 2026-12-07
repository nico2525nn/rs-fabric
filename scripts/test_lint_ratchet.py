import importlib.util
import unittest
from pathlib import Path

_SPEC = importlib.util.spec_from_file_location("lint_ratchet", Path(__file__).with_name("lint_ratchet.py"))
assert _SPEC is not None
assert _SPEC.loader is not None
ratchet = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(ratchet)


class DiffTest(unittest.TestCase):
    def test_equal_counts_produce_no_changes(self) -> None:
        self.assertEqual(ratchet.diff({"ruff": {"E501": 3}}, {"ruff": {"E501": 3}}), [])

    def test_increase_and_new_rule_are_regressions(self) -> None:
        changes = ratchet.diff({"ruff": {"E501": 3}}, {"ruff": {"E501": 4, "F401": 1}})
        self.assertEqual(changes, ["REGRESSION ruff E501: 3 -> 4", "REGRESSION ruff F401: 0 -> 1"])

    def test_decrease_must_be_recorded_unless_increase_only(self) -> None:
        baseline: dict[str, dict[str, int]] = {"mypy": {"arg-type": 2}}
        current: dict[str, dict[str, int]] = {"mypy": {}}
        self.assertEqual(ratchet.diff(baseline, current), ["IMPROVED   mypy arg-type: 2 -> 0 (run with --update)"])
        self.assertEqual(ratchet.diff(baseline, current, increase_only=True), [])

    def test_config_change_fails_even_in_increase_only(self) -> None:
        changes = ratchet.diff({"config": {"aa": 1}}, {"config": {"bb": 1}}, increase_only=True)
        self.assertEqual(len(changes), 1)
        self.assertTrue(changes[0].startswith("CHANGED"))


class PatternTest(unittest.TestCase):
    def test_python_suppressions_are_recognised(self) -> None:
        text = "\n".join([
            "x = f()  # type: ignore[no-untyped-call]",
            "# mypy: ignore-errors",
            "@typing.no_type_check",
            "y = 1  # noqa: E501",
            "# ruff: noqa",
        ])  # fmt: skip
        found = {name: len(pattern.findall(text)) for name, pattern in ratchet.PY_SUPPRESSIONS.items()}
        self.assertEqual(found, {"type-ignore": 1, "mypy-comment": 1, "no-type-check": 1, "noqa": 2})

    def test_lookup_returns_only_the_lint_table(self) -> None:
        document: dict[str, object] = {"tool": {"ruff": {"line-length": 1}}, "project": {"name": "x"}}
        self.assertEqual(ratchet._lookup(document, ("tool", "ruff")), {"line-length": 1})
        self.assertIsNone(ratchet._lookup(document, ("tool", "mypy")))

    def test_one_site_with_and_without_a_note_is_one_key(self) -> None:
        def message(rendered: str) -> dict[str, object]:
            span = {"is_primary": True, "file_name": "a.rs", "byte_start": 5, "byte_end": 9}
            diagnostic = {"level": "warning", "code": {"code": "clippy::x"}, "message": "m", "rendered": rendered}
            return {"reason": "compiler-message", "message": {**diagnostic, "spans": [span]}}

        keys = {ratchet.diagnostic_key(message("w")), ratchet.diagnostic_key(message("w\n= note: force-warn"))}
        self.assertEqual(keys, {("clippy::x", "a.rs", 5, 9, "m", ())})
        self.assertIsNone(ratchet.diagnostic_key({"reason": "build-finished"}))

    def test_indirect_config_is_detected(self) -> None:
        self.assertTrue(ratchet.follows_other_files("pyproject.toml", '[tool.ruff]\nextend = "base.toml"'))
        self.assertTrue(ratchet.follows_other_files("pyproject.toml", '[tool]\nruff.extend = "base.toml"'))
        self.assertTrue(ratchet.follows_other_files("ruff.toml", 'extend = "base.toml"'))
        self.assertTrue(ratchet.follows_other_files("mypy.ini", "[mypy]\nplugins = x"))
        self.assertFalse(ratchet.follows_other_files("pyproject.toml", '[tool.ruff.lint]\nextend-select = ["E"]'))
        self.assertFalse(ratchet.follows_other_files("pyproject.toml", '[tool.coverage.run]\nplugins = ["x"]'))
        self.assertTrue(ratchet.follows_other_files("config.toml", 'include = ["extra.toml"]'))
        self.assertFalse(ratchet.follows_other_files("config.toml", "[build]\njobs = 4"))

    def test_msrv_attribute_is_counted(self) -> None:
        text = '#[clippy::msrv = "1.30.0"]\nfn f() {}\n#![clippy :: msrv = "1.40"]'
        self.assertEqual(len(ratchet.RUST_MSRV_ATTRIBUTE.findall(text)), 2)
        attribute_forms = '#[cfg_attr(all(), clippy::msrv = "1.0")]\n#![cfg_attr(not(test),clippy::\n msrv="1")]'
        self.assertEqual(len(ratchet.RUST_MSRV_ATTRIBUTE.findall(attribute_forms)), 2)
        self.assertEqual(ratchet.RUST_MSRV_ATTRIBUTE.findall("// see clippy::msrv in the docs"), [])
        self.assertEqual(ratchet.RUST_MSRV_ATTRIBUTE.findall('// #[clippy::msrv = "1"]'), [])
        bracket_forms = '#[cfg_attr(not(feature = "a]"), clippy::msrv = "1.0")]\n#[clippy::r#msrv = "1.0"]'
        self.assertEqual(len(ratchet.RUST_MSRV_ATTRIBUTE.findall(bracket_forms)), 2)

    def test_macro_call_sites_are_distinct_keys(self) -> None:
        def message(call_start: int) -> dict[str, object]:
            call = {"file_name": "b.rs", "byte_start": call_start, "byte_end": call_start + 1, "expansion": None}
            span = {
                "is_primary": True,
                "file_name": "a.rs",
                "byte_start": 5,
                "byte_end": 9,
                "expansion": {"span": call},
            }
            diagnostic = {"level": "warning", "code": {"code": "unused_variables"}, "message": "m", "rendered": ""}
            return {"reason": "compiler-message", "message": {**diagnostic, "spans": [span]}}

        self.assertNotEqual(ratchet.diagnostic_key(message(1)), ratchet.diagnostic_key(message(50)))

    def test_mypy_code_is_extracted(self) -> None:
        match = ratchet.MYPY_CODE.search("scripts/a.py:3: error: Missing return type  [no-untyped-def]")
        self.assertIsNotNone(match)
        assert match is not None
        self.assertEqual(match.group(1), "no-untyped-def")

    def test_tool_failure_raises(self) -> None:
        with self.assertRaises(ratchet.ToolError):
            ratchet._run(["python3", "-c", "import sys; sys.exit(2)"])
        with self.assertRaises(ratchet.ToolError):
            ratchet._run(["rs-fabric-no-such-tool"])


if __name__ == "__main__":
    unittest.main()

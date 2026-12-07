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
    def test_rust_suppressions_name_each_lint(self) -> None:
        text = '#[expect(clippy::unwrap_used, clippy::too_many_arguments)]\n#![allow(dead_code, reason = "a, b")]'
        groups = ratchet.RUST_SUPPRESSION.findall(text)
        lints = [lint for group in groups for lint in ratchet.suppressed_lints(group)]
        self.assertEqual(lints, ["clippy::unwrap_used", "clippy::too_many_arguments", "dead_code"])

    def test_mypy_code_is_extracted(self) -> None:
        match = ratchet.MYPY_CODE.search("scripts/a.py:3: error: Missing return type  [no-untyped-def]")
        self.assertIsNotNone(match)
        assert match is not None
        self.assertEqual(match.group(1), "no-untyped-def")

    def test_tool_failure_raises(self) -> None:
        with self.assertRaises(ratchet.ToolError):
            ratchet._run(["python3", "-c", "import sys; sys.exit(2)"])


if __name__ == "__main__":
    unittest.main()

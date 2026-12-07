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

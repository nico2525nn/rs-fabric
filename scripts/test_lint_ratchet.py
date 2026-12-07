import importlib.util
import unittest
from pathlib import Path

_SPEC = importlib.util.spec_from_file_location("lint_ratchet", Path(__file__).with_name("lint_ratchet.py"))
assert _SPEC is not None and _SPEC.loader is not None
ratchet = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(ratchet)


class DiffTest(unittest.TestCase):
    def test_equal_counts_produce_no_changes(self) -> None:
        self.assertEqual(ratchet.diff({"ruff": {"E501": 3}}, {"ruff": {"E501": 3}}), [])

    def test_increase_and_new_rule_are_regressions(self) -> None:
        changes = ratchet.diff({"ruff": {"E501": 3}}, {"ruff": {"E501": 4, "F401": 1}})
        self.assertEqual(changes, ["REGRESSION ruff E501: 3 -> 4", "REGRESSION ruff F401: 0 -> 1"])

    def test_decrease_must_be_recorded(self) -> None:
        changes = ratchet.diff({"mypy": {"arg-type": 2}}, {"mypy": {}})
        self.assertEqual(changes, ["IMPROVED   mypy arg-type: 2 -> 0 (run with --update)"])


if __name__ == "__main__":
    unittest.main()

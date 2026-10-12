import importlib.util
import unittest
from pathlib import Path


smoke_module_path = Path(__file__).with_name("phase4-smoke.py")
smoke_module_spec = importlib.util.spec_from_file_location("phase4_smoke_module", smoke_module_path)
smoke_module = importlib.util.module_from_spec(smoke_module_spec)
smoke_module_spec.loader.exec_module(smoke_module)
selected_smoke_modes = smoke_module.selected_smoke_modes


class SmokeModeSelectionTest(unittest.TestCase):
    def test_phase8_guard_includes_every_prior_phase_scenario(self):
        self.assertEqual(
            ("noop", "tick", "phase5", "phase6", "phase7", "phase8-guard"),
            selected_smoke_modes(include_phase8_runtime_guard=True),
        )

    def test_phase7_includes_its_phase5_and_phase6_prerequisites(self):
        self.assertEqual(
            ("noop", "tick", "phase5", "phase6", "phase7"),
            selected_smoke_modes(include_phase7=True),
        )


if __name__ == "__main__":
    unittest.main()

import importlib.util
import unittest
from pathlib import Path


SCRIPT = Path(__file__).with_name("m3-dimension-action-client.py")
SPEC = importlib.util.spec_from_file_location("m3_dimension_action_client", SCRIPT)
CLIENT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CLIENT)


def accepted_report():
    return {
        "protocol": 763,
        "dimensionRespawns": list(CLIENT.DIMENSIONS),
        "playerActions": [
            {
                "dimension": dimension,
                "position": list(CLIENT.POSITION),
                "initialStateId": CLIENT.GLASS_STATE_ID,
                "finalStateId": 0,
                "sameConnection": True,
            }
            for dimension in CLIENT.DIMENSIONS
        ],
    }


class DimensionActionClientTests(unittest.TestCase):
    def test_accepts_exact_same_coordinate_actions_in_nether_then_end(self):
        report = accepted_report()

        self.assertIs(CLIENT.validate_report(report), report)

    def test_rejects_wrong_respawn_order(self):
        report = accepted_report()
        report["dimensionRespawns"] = list(reversed(CLIENT.DIMENSIONS))

        with self.assertRaisesRegex(ValueError, "exact Nether-to-End"):
            CLIENT.validate_report(report)

    def test_rejects_actions_at_different_positions(self):
        report = accepted_report()
        report["playerActions"][1]["position"] = [101, 100, 0]

        with self.assertRaisesRegex(ValueError, "exact receipt target"):
            CLIENT.validate_report(report)

    def test_rejects_actions_from_different_connections(self):
        report = accepted_report()
        report["playerActions"][0]["sameConnection"] = False

        with self.assertRaisesRegex(ValueError, "exact receipt target"):
            CLIENT.validate_report(report)

    def test_rejects_non_air_final_state(self):
        report = accepted_report()
        report["playerActions"][1]["finalStateId"] = 2091

        with self.assertRaisesRegex(ValueError, "exact receipt target"):
            CLIENT.validate_report(report)


if __name__ == "__main__":
    unittest.main()

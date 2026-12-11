"""The exact prepared-cell selection an automatic action uses once the server names its cell."""

import unittest

from protocol763 import view
from protocol763.chunk import SeenBlock
from protocol763.prepared import select_prepared_target, validate_target_record
from protocol763.view import SelectionRequest
from protocol763_fixtures import SPAWN, update

WORLD_ID = "5f2b6f4e-1f3a-4d8e-9b8a-1c2d3e4f5a6b"


def record(position: tuple[int, int, int]) -> dict[str, object]:
    return {"schemaVersion": 1, "worldId": WORLD_ID, "position": list(position), "stateId": 519}


class PreparedTargetSelectionTest(unittest.TestCase):
    def request(self, yaw: float = 0.0) -> SelectionRequest:
        return SelectionRequest(view.View(SPAWN, (yaw, 0.0)))

    def test_selects_the_prepared_glass_and_ignores_nearer_solids(self) -> None:
        observations = [SeenBlock(update((0, 65, 3), 519)), SeenBlock(update((0, 65, 4), 519))]
        target = validate_target_record(record((0, 65, 4)))
        selected = select_prepared_target(observations, self.request(), target)
        self.assertIsNotNone(selected)
        assert selected is not None
        self.assertEqual((0, 65, 4), selected.position)
        self.assertEqual("server-prepared-glass-baseline", selected.source)

    def test_refuses_every_other_cell(self) -> None:
        target = validate_target_record(record((0, 65, 4)))
        only_nearer = [SeenBlock(update((0, 65, 3), 519))]
        self.assertIsNone(select_prepared_target(only_nearer, self.request(), target))

    def test_waits_while_the_prepared_cell_is_not_glass(self) -> None:
        target = validate_target_record(record((0, 65, 4)))
        air = [SeenBlock(update((0, 65, 3), 519)), SeenBlock(update((0, 65, 4), 0))]
        self.assertIsNone(select_prepared_target(air, self.request(), target))

    def test_refuses_a_prepared_cell_outside_the_view_ray(self) -> None:
        target = validate_target_record(record((0, 65, 4)))
        glass = [SeenBlock(update((0, 65, 4), 519))]
        with self.assertRaisesRegex(ValueError, "outside the Protocol 763 player's view ray"):
            select_prepared_target(glass, self.request(yaw=180.0), target)

    def test_validates_the_record_schema(self) -> None:
        with self.assertRaises(ValueError):
            validate_target_record({"schemaVersion": 1, "worldId": WORLD_ID, "position": [0, 65, 4]})
        bad_state = dict(record((0, 65, 4)), stateId=0)
        with self.assertRaisesRegex(ValueError, "pinned Minecraft 1.20.1 Glass state"):
            validate_target_record(bad_state)


if __name__ == "__main__":
    unittest.main()

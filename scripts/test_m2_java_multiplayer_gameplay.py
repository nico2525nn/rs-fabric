import importlib.util
import json
import math
from pathlib import Path
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("m2-java-multiplayer-gameplay.py")
SPEC = importlib.util.spec_from_file_location("m2_java_multiplayer_gameplay", SCRIPT)
multiplayer = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(multiplayer)


def readbacks_for_layout(positions):
    return {
        name: {"position": list(position[:3])}
        for name, position in positions.items()
    }


class M2JavaMultiplayerGameplayTests(unittest.TestCase):
    def test_shared_layout_keeps_both_players_block_cow_and_support_in_one_negative_chunk(self):
        layout = multiplayer.derive_shared_layout((-1.5, 64.0, -17.5))

        self.assertEqual(layout["chunk"], [-1, -2])
        self.assertEqual(layout["target"], [-8, 64, -24])
        self.assertEqual(layout["support"], [-8, 63, -24])
        all_positions = [
            layout["target"],
            layout["support"],
            layout["cowPosition"],
            *layout["blockPlayers"].values(),
            *layout["entityPlayers"].values(),
        ]
        for position in all_positions:
            x, y, z = position[:3]
            self.assertEqual((math.floor(x) >> 4, math.floor(z) >> 4), (-1, -2))

    def test_shared_layout_rejects_invalid_or_non_integral_floor_positions(self):
        with self.assertRaisesRegex(ValueError, "finite"):
            multiplayer.derive_shared_layout((0.5, float("nan"), 0.5))
        with self.assertRaisesRegex(ValueError, "integral"):
            multiplayer.derive_shared_layout((0.5, 64.5, 0.5))

    def test_entity_attack_layout_clears_sightline_and_aims_both_clients_at_cow(self):
        layout = multiplayer.derive_shared_layout((0.5, -60.0, 0.5), (0.5, -60.0, 0.5))
        player_a = layout["entityPlayers"][multiplayer.PLAYER_A]
        player_b = layout["entityPlayers"][multiplayer.PLAYER_B]
        cow = multiplayer.expected_cow_position(layout)
        dx = cow[0] - player_b[0]
        dz = cow[2] - player_b[2]
        ax = player_a[0] - player_b[0]
        az = player_a[2] - player_b[2]
        perpendicular_distance = abs(dx * az - dz * ax) / math.hypot(dx, dz)

        self.assertGreater(perpendicular_distance, 1.0)
        self.assertAlmostEqual(player_a[3], -90.0)
        self.assertAlmostEqual(player_b[3], math.degrees(math.atan2(2.0, 1.0)))
        self.assertAlmostEqual(player_a[4], math.degrees(math.atan2(0.92, 3.0)))
        self.assertAlmostEqual(player_b[4], math.degrees(math.atan2(0.92, math.sqrt(5.0))))

    def test_shared_cow_spawn_disables_ai_for_repeatable_physical_targeting(self):
        layout = multiplayer.derive_shared_layout((0.5, -60.0, 0.5), (0.5, -60.0, 0.5))
        command = multiplayer.shared_cow_summon_command(layout["cowPosition"])

        self.assertIn("NoAI:1b", command)
        self.assertIn(f'Tags:["{multiplayer.ENTITY_TAG}"]', command)

    def test_cow_attack_position_readback_rejects_entity_drift(self):
        layout = multiplayer.derive_shared_layout((0.5, -60.0, 0.5), (0.5, -60.0, 0.5))
        expected = multiplayer.expected_cow_position(layout)
        self.assertTrue(multiplayer.cow_position_matches_layout({"position": expected}, layout))
        self.assertFalse(
            multiplayer.cow_position_matches_layout(
                {"position": [expected[0], expected[1], expected[2] + 1.0]}, layout
            )
        )

    def test_shared_layout_uses_both_real_spawns_to_keep_teleports_close(self):
        spawn_a = (-5.5, -60.0, 2.5)
        spawn_b = (-1.5, -60.0, -3.5)
        layout = multiplayer.derive_shared_layout(spawn_a, spawn_b)

        self.assertEqual(layout["target"], [-4, -60, -2])
        self.assertEqual(layout["chunk"], [-1, -1])
        self.assertEqual(layout["spawnPositions"], {
            "M2MultiA": list(spawn_a),
            "M2MultiB": list(spawn_b),
        })
        for name, spawn in (("M2MultiA", spawn_a), ("M2MultiB", spawn_b)):
            for stage in ("blockPlayers", "entityPlayers"):
                position = layout[stage][name]
                self.assertLessEqual(math.dist((position[0], position[2]), (spawn[0], spawn[2])), 5)

    def test_shared_layout_rejects_players_on_different_world_floors(self):
        with self.assertRaisesRegex(ValueError, "share one integral flat-world floor"):
            multiplayer.derive_shared_layout((0.5, 64.0, 0.5), (1.5, 65.0, 0.5))

    def test_player_login_parser_is_name_bound_and_checks_world_bounds(self):
        line = (
            "[Server thread/INFO]: M2MultiA[/127.0.0.1:50100] logged in "
            "with entity id 1 at (-1.5, 64.0, -17.5)"
        )
        self.assertEqual(multiplayer.parse_named_player_login(line, "M2MultiA"), (-1.5, 64.0, -17.5))
        with self.assertRaisesRegex(ValueError, "not a M2MultiB"):
            multiplayer.parse_named_player_login(line, "M2MultiB")
        with self.assertRaisesRegex(ValueError, "unsafe"):
            multiplayer.parse_named_player_login(
                "[Server thread/INFO]: M2MultiA[/127.0.0.1:50100] logged in "
                "with entity id 1 at (40000000, 64.0, 0.5)",
                "M2MultiA",
            )

    def test_shared_cow_health_parser_rejects_missing_or_invalid_values(self):
        self.assertEqual(
            multiplayer.parse_entity_health(
                "[Server thread/INFO]: M2MultiA has the following entity data: 8.0f"
            ),
            8.0,
        )
        with self.assertRaisesRegex(ValueError, "Health"):
            multiplayer.parse_entity_health("[Server thread/INFO]: No entity was found")
        with self.assertRaisesRegex(ValueError, "invalid entity health"):
            multiplayer.parse_entity_health(
                "[Server thread/INFO]: M2MultiA has the following entity data: -1.0f"
            )

    def test_bossbar_health_updates_visible_name_and_checks_vanilla_value_readback(self):
        responses = iter(
            (
                "[Server thread/INFO]: Custom bossbar GP11 shared cow health has been renamed",
                "[Server thread/INFO]: Custom bossbar GP11 shared cow health has changed value to 7",
                "[Server thread/INFO]: Custom bossbar GP11 shared cow health has a value of 7",
            )
        )
        commands = []

        def capture(_server, command, expected):
            commands.append((command, expected))
            return next(responses)

        with patch.object(multiplayer.gameplay, "run_server_command_capture", side_effect=capture):
            result = multiplayer.set_bossbar_health(object(), 7.0)

        self.assertEqual(result["displayName"], "GP11 shared cow health 7/10")
        self.assertEqual(result["displayValue"], 7)
        self.assertEqual(commands[0][1], "has been renamed")
        self.assertEqual(commands[1][1], "has changed value to")
        self.assertEqual(commands[2][1], "has a value of")
        self.assertIn('"text":"GP11 shared cow health 7/10"', commands[0][0])
        self.assertIn("bossbar set", commands[1][0])

    def test_bossbar_audience_requires_both_concurrent_players(self):
        responses = iter(
            (
                "[Server thread/INFO]: Custom bossbar GP11 now has 2 player(s): M2MultiA, M2MultiB",
                "[Server thread/INFO]: Custom bossbar GP11 has 2 player(s) currently online: M2MultiA, M2MultiB",
            )
        )
        commands = []

        def capture(_server, command, expected):
            commands.append((command, expected))
            return next(responses)

        with patch.object(multiplayer.gameplay, "run_server_command_capture", side_effect=capture):
            result = multiplayer.set_bossbar_players(object())

        self.assertEqual(result["players"], ["M2MultiA", "M2MultiB"])
        self.assertEqual(commands[0][1], "now has 2 player(s):")
        self.assertEqual(commands[1][1], "currently online:")

    def test_bossbar_audience_rejects_wrong_player_set(self):
        responses = iter(
            (
                "[Server thread/INFO]: Custom bossbar GP11 now has 2 player(s): M2MultiA, Stranger",
            )
        )

        with patch.object(
            multiplayer.gameplay,
            "run_server_command_capture",
            side_effect=lambda *_args: next(responses),
        ):
            with self.assertRaisesRegex(RuntimeError, "omitted M2MultiB"):
                multiplayer.set_bossbar_players(object())

    def test_concurrency_audit_rejects_disconnects_inside_shared_action_window(self):
        server = SimpleNamespace(
            lines=[
                "M2MultiA logged in\n",
                "M2MultiB logged in\n",
                "M2MultiB left the game\n",
            ]
        )
        with self.assertRaisesRegex(RuntimeError, "disconnected during"):
            multiplayer.assert_clients_stayed_connected(server, multiplayer.PLAYER_NAMES, 1, 3)

    def test_teleport_audit_rejects_moved_too_quickly_corrections(self):
        server = SimpleNamespace(
            lines=["M2MultiB moved too quickly! -5.0,0.0,12.0\n"]
        )
        with self.assertRaisesRegex(RuntimeError, "rejected an authoritative player teleport"):
            multiplayer.assert_no_moved_too_quickly_warnings(
                server, multiplayer.PLAYER_NAMES, 0, 1
            )

    def test_online_player_readback_requires_exact_concurrent_player_set(self):
        response = (
            "[Server thread/INFO]: There are 2 of a max of 20 players online: "
            "M2MultiA, M2MultiB"
        )
        server = object()
        with patch.object(
            multiplayer.gameplay,
            "run_server_command_capture",
            return_value=response,
        ) as capture:
            result = multiplayer.assert_players_online_together(server, multiplayer.PLAYER_NAMES)

        self.assertEqual(result["players"], ["M2MultiA", "M2MultiB"])
        self.assertTrue(result["playersOnlineTogether"])
        capture.assert_called_once_with(server, "list", "players online:")

    def test_online_player_readback_rejects_missing_or_extra_players(self):
        response = (
            "[Server thread/INFO]: There are 2 of a max of 20 players online: "
            "M2MultiA, Stranger"
        )
        with patch.object(
            multiplayer.gameplay,
            "run_server_command_capture",
            return_value=response,
        ):
            with self.assertRaisesRegex(RuntimeError, "exactly the expected concurrent players"):
                multiplayer.assert_players_online_together(object(), multiplayer.PLAYER_NAMES)

    def test_layout_chunk_audit_checks_block_entity_and_both_players(self):
        layout = multiplayer.derive_shared_layout((0.5, -60.0, 0.5), (0.5, -60.0, 0.5))
        self.assertTrue(multiplayer.positions_share_layout_chunk(layout))

        layout["cowPosition"][0] = 16.5
        self.assertFalse(multiplayer.positions_share_layout_chunk(layout))

    def test_cow_position_query_uses_live_server_entity_readback(self):
        line = (
            "[Server thread/INFO]: GP11 shared cow has the following entity data: "
            "[3.0d, -60.0d, 1.5d]"
        )
        server = object()
        with patch.object(
            multiplayer.gameplay,
            "run_server_command_capture",
            return_value=line,
        ) as capture:
            result = multiplayer.query_cow_position(server)

        self.assertEqual(result["line"], line)
        self.assertEqual(result["position"], [3.0, -60.0, 1.5])
        capture.assert_called_once_with(
            server,
            f"data get entity @e[type=minecraft:cow,tag={multiplayer.ENTITY_TAG},limit=1] Pos",
            "has the following entity data:",
        )

    def test_partial_acceptance_preserves_proven_block_and_chunk_results_on_entity_failure(self):
        layout = multiplayer.derive_shared_layout(
            (0.5, -60.0, 0.5), (0.5, -60.0, 0.5)
        )
        block_stage = {
            "playersOnlineTogether": {"playersOnlineTogether": True},
            "afterPhysicalPlace": {"expectedState": "minecraft:dirt"},
            "afterPhysicalBreak": {"expectedState": "minecraft:air"},
            "inventoriesAfterBreak": {
                "M2MultiA": {"dirtCount": 0},
                "M2MultiB": {"dirtCount": 1},
            },
            "layout": layout,
            "playerReadbacks": readbacks_for_layout(layout["blockPlayers"]),
        }
        entity_stage = {
            "playersOnlineTogether": {"playersOnlineTogether": True},
            "initialCow": {"health": 10.0},
            "playerReadbacks": readbacks_for_layout(layout["entityPlayers"]),
        }

        acceptance = multiplayer.build_acceptance(block_stage, entity_stage, {})

        self.assertTrue(acceptance["twoOfficialClientsConnectedConcurrently"])
        self.assertTrue(acceptance["clientAPhysicallyPlacedSharedBlock"])
        self.assertTrue(acceptance["clientBPhysicallyBrokeSharedBlock"])
        self.assertTrue(acceptance["blockAndPerPlayerInventoriesWereReadBack"])
        self.assertTrue(multiplayer.positions_share_layout_chunk(layout))
        self.assertFalse(acceptance["playersEntityAndBlockUsedSameChunk"])
        self.assertFalse(acceptance["bothPlayersPhysicallyChangedSameEntityHealth"])
        self.assertFalse(acceptance["sharedChunkAndEntitySurvivedRestart"])

    def test_complete_acceptance_requires_both_distinct_entity_health_changes(self):
        layout = multiplayer.derive_shared_layout((0.5, -60.0, 0.5), (0.5, -60.0, 0.5))
        block_stage = {
            "playersOnlineTogether": {"playersOnlineTogether": True},
            "afterPhysicalPlace": {"expectedState": "minecraft:dirt"},
            "afterPhysicalBreak": {"expectedState": "minecraft:air"},
            "inventoriesAfterBreak": {
                "M2MultiA": {"dirtCount": 0},
                "M2MultiB": {"dirtCount": 1},
            },
            "layout": layout,
            "playerReadbacks": readbacks_for_layout(layout["blockPlayers"]),
        }
        entity_stage = {
            "playersOnlineTogether": {"playersOnlineTogether": True},
            "afterAttackA": {"health": 8.0},
            "afterAttackB": {"health": 6.0},
            "playerReadbacks": readbacks_for_layout(layout["entityPlayers"]),
            "cowPositionReadback": {"position": multiplayer.expected_cow_position(layout)},
            "cowPositionBeforeAttackA": {"position": multiplayer.expected_cow_position(layout)},
            "cowPositionAfterAttackA": {"position": multiplayer.expected_cow_position(layout)},
            "cowPositionBeforeAttackB": {"position": multiplayer.expected_cow_position(layout)},
            "cowPositionAfterAttackB": {"position": multiplayer.expected_cow_position(layout)},
        }
        persisted = {
            "restartBlockReadback": {"expectedState": "minecraft:air"},
            "restartCowReadback": {"health": 6.0},
            "restartCowPositionReadback": {"position": multiplayer.expected_cow_position(layout)},
            "chunkCoordinates": layout["chunk"],
            "taggedCowCount": 1,
            "cowNoAi": 1,
            "cowHealth": 6.0,
        }

        acceptance = multiplayer.build_acceptance(block_stage, entity_stage, persisted)

        self.assertTrue(all(acceptance.values()))

        expected_cow = multiplayer.expected_cow_position(layout)
        entity_stage["cowPositionAfterAttackB"] = {
            "position": [expected_cow[0] + 1.0, expected_cow[1], expected_cow[2]]
        }
        self.assertTrue(
            multiplayer.position_is_in_chunk(
                entity_stage["cowPositionAfterAttackB"]["position"], layout["chunk"]
            )
        )
        moved_after_attack = multiplayer.build_acceptance(block_stage, entity_stage, persisted)
        self.assertFalse(moved_after_attack["cowRemainedAtTargetForBothPhysicalAttacks"])

        entity_stage["cowPositionAfterAttackB"] = {
            "position": expected_cow
        }
        persisted["restartCowPositionReadback"] = {
            "position": [expected_cow[0] + 1.0, expected_cow[1], expected_cow[2]]
        }
        self.assertTrue(
            multiplayer.position_is_in_chunk(
                persisted["restartCowPositionReadback"]["position"], layout["chunk"]
            )
        )
        moved_after_restart = multiplayer.build_acceptance(block_stage, entity_stage, persisted)
        self.assertFalse(moved_after_restart["sharedChunkAndEntitySurvivedRestart"])

    def test_same_chunk_acceptance_requires_live_cow_position_readback(self):
        layout = multiplayer.derive_shared_layout((0.5, -60.0, 0.5), (0.5, -60.0, 0.5))
        block_stage = {
            "layout": layout,
            "playerReadbacks": readbacks_for_layout(layout["blockPlayers"]),
        }
        entity_stage = {
            "playerReadbacks": readbacks_for_layout(layout["entityPlayers"]),
            "cowPositionReadback": {"position": [16.5, -60.0, 0.5]},
        }

        acceptance = multiplayer.build_acceptance(block_stage, entity_stage, {})

        self.assertTrue(multiplayer.positions_share_layout_chunk(layout))
        self.assertFalse(acceptance["playersEntityAndBlockUsedSameChunk"])

    def test_collector_exclusion_uses_verified_same_chunk_position_outside_pickup_radius(self):
        layout = multiplayer.derive_shared_layout((0.5, -60.0, 0.5), (0.5, -60.0, 0.5))

        position, distance = multiplayer.collector_exclusion_position(layout)

        self.assertEqual(position, tuple(layout["entityPlayers"][multiplayer.PLAYER_A]))
        self.assertGreater(distance, 2.5)
        self.assertEqual(
            (math.floor(position[0]) >> 4, math.floor(position[2]) >> 4),
            tuple(layout["chunk"]),
        )

    def test_test_spawn_configuration_avoids_random_long_player_teleports(self):
        commands = []

        def capture(_server, command, expected):
            commands.append((command, expected))
            return f"[Server thread/INFO]: {expected}"

        with patch.object(multiplayer.gameplay, "run_server_command_capture", side_effect=capture):
            result = multiplayer.configure_test_spawn(object())

        self.assertEqual(commands, [
            (
                "gamerule doMobSpawning false",
                "Gamerule doMobSpawning is now set to: false",
            ),
            ("gamerule spawnRadius 0", "is now set to: 0"),
            ("setworldspawn 0 -60 0", "Set the world spawn point to 0, -60, 0"),
        ])
        self.assertFalse(result["naturalMobSpawning"])
        self.assertEqual(result["spawnRadius"], 0)
        self.assertEqual(result["worldSpawn"], [0, -60, 0])

    def test_drop_collection_decision_requires_the_breaking_player_to_receive_the_item(self):
        self.assertEqual(
            multiplayer.collection_decision_from_inventories(
                {"dirtCount": 0}, {"dirtCount": 0}
            ),
            "walk",
        )
        self.assertEqual(
            multiplayer.collection_decision_from_inventories(
                {"dirtCount": 0}, {"dirtCount": 1}
            ),
            "skip",
        )
        with self.assertRaisesRegex(RuntimeError, "A collected the shared Dirt drop"):
            multiplayer.collection_decision_from_inventories(
                {"dirtCount": 1}, {"dirtCount": 0}
            )

    def test_drop_readback_accepts_collection_during_the_physical_break_action(self):
        inventory_b = {"player": multiplayer.PLAYER_B, "dirtCount": 1}
        with patch.object(
            multiplayer.gameplay,
            "query_dropped_dirt",
            side_effect=AssertionError("collected item must not be queried on the ground"),
        ):
            decision, outcome = multiplayer.inspect_break_drop(
                object(), {"dirtCount": 0}, inventory_b
            )

        self.assertEqual(decision, "skip")
        self.assertEqual(outcome["status"], "collected_during_break_action")
        self.assertEqual(outcome["collector"], multiplayer.PLAYER_B)
        self.assertEqual(outcome["inventory"], inventory_b)

    def test_drop_readback_requires_ground_item_when_neither_player_collected_it(self):
        expected_item = {"count": 1, "item": "minecraft:dirt"}
        with patch.object(
            multiplayer.gameplay, "query_dropped_dirt", return_value=expected_item
        ) as query:
            decision, outcome = multiplayer.inspect_break_drop(
                object(), {"dirtCount": 0}, {"dirtCount": 0}
            )

        self.assertEqual(decision, "walk")
        self.assertEqual(outcome, {"status": "still_on_ground", "item": expected_item})
        query.assert_called_once()

    def test_client_report_rejects_focus_safety_claims_and_requires_private_action_evidence(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            screenshots = [root / name for name in ("final.xwd", "before.xwd")]
            for path in screenshots:
                path.write_bytes(b"x")
            report_path = root / "report.json"
            report_path.write_text(
                json.dumps(
                    {
                        "failure": None,
                        "playerName": "M2MultiA",
                        "prismUsed": False,
                        "audioDisabled": True,
                        "privateDisplayIsolationVerified": True,
                        "desktopFocusSafety": "UNVERIFIED",
                        "loopbackEgressGuard": {"externalHttp401Observed": False},
                        "clientEntityAction": {"status": "INPUT_SENT_OUTCOME_UNVERIFIED"},
                        "actionStartSignal": {"received": True},
                        "entityAttackGoSignal": {"received": True},
                        "screenshot": str(screenshots[0]),
                        "beforeActionScreenshot": str(screenshots[1]),
                    }
                ),
                encoding="utf-8",
            )
            self.assertEqual(
                multiplayer.validate_client_report(report_path, "M2MultiA", expected_action="entity_attack")["playerName"],
                "M2MultiA",
            )
            report = json.loads(report_path.read_text(encoding="utf-8"))
            report["desktopFocusSafety"] = "PASS_PRIVATE_XVFB_NO_HOST_DESKTOP_ROUTE"
            report_path.write_text(json.dumps(report), encoding="utf-8")
            with self.assertRaisesRegex(RuntimeError, "unsupported host focus safety"):
                multiplayer.validate_client_report(report_path, "M2MultiA", expected_action="entity_attack")

    def test_break_client_must_remain_connected_until_collection_inventory_readback(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            final_screenshot = root / "final.xwd"
            before_screenshot = root / "before.xwd"
            final_screenshot.write_bytes(b"x")
            before_screenshot.write_bytes(b"x")
            report_path = root / "report.json"
            report = {
                "failure": None,
                "playerName": "M2MultiB",
                "prismUsed": False,
                "audioDisabled": True,
                "privateDisplayIsolationVerified": True,
                "desktopFocusSafety": "UNVERIFIED",
                "loopbackEgressGuard": {"externalHttp401Observed": False},
                "clientAction": {"status": "INPUT_SENT_OUTCOME_UNVERIFIED"},
                "actionStartSignal": {"received": True},
                "collectionCompletionSignal": {"received": False},
                "screenshot": str(final_screenshot),
                "beforeActionScreenshot": str(before_screenshot),
            }
            report_path.write_text(json.dumps(report), encoding="utf-8")

            with self.assertRaisesRegex(RuntimeError, "disconnected before server-confirmed"):
                multiplayer.validate_client_report(
                    report_path,
                    "M2MultiB",
                    expected_action="break",
                    require_collection_completion=True,
                )

            report["collectionCompletionSignal"]["received"] = True
            report_path.write_text(json.dumps(report), encoding="utf-8")
            self.assertEqual(
                multiplayer.validate_client_report(
                    report_path,
                    "M2MultiB",
                    expected_action="break",
                    require_collection_completion=True,
                )["playerName"],
                "M2MultiB",
            )


if __name__ == "__main__":
    unittest.main()

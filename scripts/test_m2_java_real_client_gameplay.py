import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest import mock


SCRIPT = Path(__file__).with_name("m2-java-real-client-gameplay.py")
SPEC = importlib.util.spec_from_file_location("m2_java_real_client_gameplay", SCRIPT)
gameplay = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(gameplay)


class M2JavaRealClientGameplayTests(unittest.TestCase):
    def test_private_xvfb_does_not_claim_host_desktop_focus_safety(self):
        self.assertEqual(gameplay.desktop_focus_safety_status(), "UNVERIFIED")

    def test_gameplay_fixture_keeps_survival_and_disables_mob_interference(self):
        properties = gameplay.gameplay_server_properties(25565, "m2-test-world")

        self.assertEqual(properties["gamemode"], "survival")
        self.assertEqual(properties["difficulty"], "peaceful")
        self.assertEqual(properties["spawn-monsters"], "false")
        self.assertEqual(properties["spawn-animals"], "false")

    def test_gameplay_fixture_can_enable_summonable_animals_for_controlled_entity_test(self):
        properties = gameplay.gameplay_server_properties(
            25565, "m2-test-world", spawn_animals=True
        )

        self.assertEqual(properties["spawn-animals"], "true")

    def test_support_preparation_replaces_grass_with_unbreakable_bedrock(self):
        server = object()
        events = []

        def query_block(_server, position, state, marker, **_kwargs):
            events.append(("readback", tuple(position), state, marker))
            return {"expectedState": state, "marker": marker}

        with (
            mock.patch.object(gameplay, "query_block", side_effect=query_block),
            mock.patch.object(
                gameplay.m1,
                "send_server_command",
                side_effect=lambda _server, command: events.append(("command", command)),
            ),
        ):
            result = gameplay.prepare_unbreakable_support(server, (7, -61, 6))

        self.assertEqual(
            events,
            [
                ("readback", (7, -61, 6), gameplay.NATURAL_SUPPORT_STATE,
                 "M2_PHYSICAL_PLACE_SUPPORT_ORIGINAL_GRASS"),
                ("command", "setblock 7 -61 6 minecraft:bedrock"),
                ("readback", (7, -61, 6), gameplay.SUPPORT_STATE,
                 "M2_PHYSICAL_PLACE_SUPPORT_BEDROCK_READY"),
            ],
        )
        self.assertEqual(result["stateAfterReplacement"], "minecraft:bedrock")

    def test_player_login_line_supplies_spawn_and_nearby_target_coordinates(self):
        line = (
            "[Server thread/INFO]: M2PhysicalTester[/127.0.0.1:39448] logged in "
            "with entity id 1 at (10.5, -60.0, -6.5)"
        )
        spawn = gameplay.parse_player_spawn_position(line)
        target, player = gameplay.derive_break_layout(spawn)
        self.assertEqual(spawn, (10.5, -60.0, -6.5))
        self.assertEqual(target, (11, -60, -7))
        self.assertEqual(player, spawn)

    def test_spawn_targeting_rejects_uncentered_or_far_player_positions(self):
        with self.assertRaisesRegex(ValueError, "centered"):
            gameplay.derive_break_layout((10.0, -60.0, -6.5))
        with self.assertRaisesRegex(ValueError, "integer floor"):
            gameplay.derive_break_layout((10.5, -59.5, -6.5))
        with self.assertRaisesRegex(ValueError, "finite"):
            gameplay.derive_break_layout((10.5, float("nan"), -6.5))

    def test_player_position_readback_parses_double_nbt_and_rejects_other_data(self):
        line = (
            "[Server thread/INFO]: M2PhysicalTester has the following entity data: "
            "[10.65d, -60.0d, -6.5d]"
        )
        self.assertEqual(
            gameplay.parse_entity_position_from_server_line(line),
            (10.65, -60.0, -6.5),
        )
        with self.assertRaisesRegex(ValueError, "three-coordinate"):
            gameplay.parse_entity_position_from_server_line(
                "[Server thread/INFO]: M2PhysicalTester has the following entity data: []"
            )

    def test_player_rotation_readback_parses_float_nbt(self):
        line = (
            "[Server thread/INFO]: M2PhysicalTester has the following entity data: "
            "[-90.0f, 53.0f]"
        )
        self.assertEqual(gameplay.parse_player_rotation_from_server_line(line), (-90.0, 53.0))
        with self.assertRaisesRegex(ValueError, "two-coordinate"):
            gameplay.parse_player_rotation_from_server_line(
                "[Server thread/INFO]: M2PhysicalTester has the following entity data: []"
            )

    def test_saved_player_inventory_counts_matching_dirt_stacks(self):
        inventory = [
            {"Slot": 0, "id": "minecraft:dirt", "Count": 1},
            {"Slot": 1, "id": "minecraft:stone", "Count": 64},
            {"Slot": 2, "id": "minecraft:dirt", "Count": 1},
        ]
        self.assertEqual(
            gameplay.inventory_count_from_nbt(inventory, "minecraft:dirt"),
            2,
        )

    def test_live_server_inventory_readback_sums_stacks_and_ignores_other_items(self):
        line = (
            '[Server thread/INFO]: M2PhysicalTester has the following entity data: '
            '[{Slot: 0b, id: "minecraft:dirt", Count: 1b},'
            '{Slot: 1b, id: "minecraft:stone", Count: 64b},'
            '{Slot: 2b, id: "minecraft:dirt", Count: 1b}]'
        )
        self.assertEqual(
            gameplay.inventory_count_from_server_line(line, "minecraft:dirt"),
            2,
        )

    def test_inventory_readback_rejects_invalid_shapes_and_unverified_server_output(self):
        with self.assertRaisesRegex(ValueError, "not a list"):
            gameplay.inventory_count_from_nbt({}, "minecraft:dirt")
        with self.assertRaisesRegex(ValueError, "invalid.*Count"):
            gameplay.inventory_count_from_nbt(
                [{"id": "minecraft:dirt", "Count": -1}],
                "minecraft:dirt",
            )
        with self.assertRaisesRegex(ValueError, "did not return"):
            gameplay.inventory_count_from_server_line(
                "[Server thread/INFO]: No entity was found",
                "minecraft:dirt",
            )

    def test_client_probe_uses_direct_headless_client_and_records_bounded_commands(self):
        with tempfile.TemporaryDirectory() as temporary:
            report_directory = Path(temporary)
            command = gameplay.client_command(
                report_directory,
                port=25565,
                jdk17_home=Path("/jdk17"),
                cache_root=Path("/persistent/cache"),
                temp_directory=Path("/persistent/tmp"),
                commands=["/say M2_INPUT_PREPARED"],
                break_block=True,
                place_block=True,
                client_name="client",
                hold_before_action=3,
                hold_after_action=5,
                hold_after_place=7,
                collect_drop_forward_seconds=0.4,
                server_synchronized_actions=True,
                collection_completion_signal=True,
            )
        self.assertIn(str(gameplay.HEADLESS_CLIENT), command)
        self.assertIn("--chat-command", command)
        self.assertIn("/say M2_INPUT_PREPARED", command)
        self.assertIn("--attempt-crosshair-block-place", command)
        self.assertIn("--attempt-crosshair-block-break", command)
        self.assertEqual(
            command[command.index("--break-hold-seconds") + 1], "5.0"
        )
        self.assertIn("--pre-action-wait-seconds", command)
        self.assertIn("--post-action-wait-seconds", command)
        self.assertIn("--post-place-wait-seconds", command)
        self.assertIn("--collect-drop-forward-seconds", command)
        self.assertIn("--break-release-signal", command)
        self.assertIn("--collection-decision-signal", command)
        self.assertIn("--collection-completion-signal", command)
        self.assertIn(
            "/client/collection-complete",
            command[command.index("--collection-completion-signal") + 1],
        )
        self.assertIn("/client/tmp", command[command.index("--temp-directory") + 1])
        self.assertIn("/natives/client", command[command.index("--native-directory") + 1])
        self.assertNotIn("--prism-root", command)

    def test_client_probe_can_wait_for_server_login_without_operator_chat_commands(self):
        with tempfile.TemporaryDirectory() as temporary:
            command = gameplay.client_command(
                Path(temporary),
                port=25565,
                jdk17_home=Path("/jdk17"),
                cache_root=Path("/persistent/cache"),
                temp_directory=Path("/persistent/tmp"),
                commands=[],
                break_block=False,
                client_name="unprivileged-client",
            )

        self.assertIn("--username", command)
        self.assertNotIn("--chat-command", command)
        self.assertNotIn("/say", command)

    def test_client_command_supports_named_entity_attack_clients_and_start_barrier(self):
        with tempfile.TemporaryDirectory() as temporary:
            command = gameplay.client_command(
                Path(temporary),
                port=25565,
                jdk17_home=Path("/jdk17"),
                cache_root=Path("/persistent/cache"),
                temp_directory=Path("/persistent/tmp"),
                commands=["/say M2_ENTITY_READY_A"],
                break_block=False,
                client_name="entity-client-a",
                entity_attack=True,
                action_start_signal=True,
                entity_attack_go_signal=True,
                username="M2EntityA",
            )

        self.assertIn("--attempt-crosshair-entity-attack", command)
        self.assertIn("--action-start-signal", command)
        self.assertIn("--entity-attack-go-signal", command)
        self.assertIn(
            "/entity-client-a/action-start",
            command[command.index("--action-start-signal") + 1],
        )
        self.assertIn(
            "/entity-client-a/entity-attack-go",
            command[command.index("--entity-attack-go-signal") + 1],
        )
        self.assertEqual(command[command.index("--username") + 1], "M2EntityA")
        self.assertIn("/entity-client-a/tmp", command[command.index("--temp-directory") + 1])
        self.assertIn("/natives/entity-client-a", command[command.index("--native-directory") + 1])

    def test_physical_gameplay_control_signals_are_exclusive_and_bounded(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "break-release"
            self.assertEqual(gameplay.publish_control_signal(path, "release"), path)
            self.assertEqual(path.read_text(encoding="ascii"), "release\n")
            with self.assertRaisesRegex(RuntimeError, "overwrite"):
                gameplay.publish_control_signal(path, "skip")
            with self.assertRaisesRegex(ValueError, "invalid.*signal"):
                gameplay.publish_control_signal(Path(temporary) / "unexpected", "again")

            action_start = Path(temporary) / "action-start"
            self.assertEqual(gameplay.publish_control_signal(action_start, "start"), action_start)
            self.assertEqual(action_start.read_text(encoding="ascii"), "start\n")

            collection_complete = Path(temporary) / "collection-complete"
            self.assertEqual(
                gameplay.publish_control_signal(collection_complete, "complete"),
                collection_complete,
            )
            self.assertEqual(collection_complete.read_text(encoding="ascii"), "complete\n")

            entity_attack_go = Path(temporary) / "entity-attack-go"
            self.assertEqual(
                gameplay.publish_control_signal(entity_attack_go, "go"), entity_attack_go
            )
            self.assertEqual(entity_attack_go.read_text(encoding="ascii"), "go\n")

    def test_control_signal_is_atomically_visible_only_after_its_complete_payload(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "break-release"
            real_link = gameplay.os.link

            def observe_publish(source, destination, **kwargs):
                self.assertEqual(Path(destination), path)
                self.assertFalse(path.exists())
                self.assertEqual(Path(source).read_text(encoding="ascii"), "release\n")
                real_link(source, destination, **kwargs)

            with mock.patch.object(gameplay.os, "link", side_effect=observe_publish):
                gameplay.publish_control_signal(path, "release")
            self.assertEqual(path.read_text(encoding="ascii"), "release\n")
            self.assertEqual(sorted(item.name for item in path.parent.iterdir()), [path.name])

    def test_goal_plan_resolves_checkout_copy_and_prefers_root_user_plan(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            tracked_plan = root / "docs" / "goal" / "MASTER_PLAN.md"
            tracked_plan.parent.mkdir(parents=True)
            tracked_plan.write_text("tracked plan\n", encoding="utf-8")
            self.assertEqual(gameplay.resolve_goal_plan_path(root), tracked_plan.resolve())

            user_plan = root / "PLAN2.md"
            user_plan.write_text("user plan\n", encoding="utf-8")
            self.assertEqual(gameplay.resolve_goal_plan_path(root), user_plan.resolve())

    def test_goal_plan_resolution_rejects_missing_plan_and_symlink(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            with self.assertRaisesRegex(FileNotFoundError, "goal execution plan"):
                gameplay.resolve_goal_plan_path(root)

            target = root / "outside-plan.md"
            target.write_text("plan\n", encoding="utf-8")
            (root / "PLAN2.md").symlink_to(target)
            with self.assertRaisesRegex(RuntimeError, "must not be a symlink"):
                gameplay.resolve_goal_plan_path(root)

    def test_start_server_cleans_up_if_readiness_wait_fails(self):
        server = mock.Mock()
        server.lines = []
        server.wait_ready.side_effect = TimeoutError("readiness timeout")
        with mock.patch.object(gameplay.m1, "ServerRun", return_value=server):
            with self.assertRaisesRegex(TimeoutError, "readiness timeout"):
                gameplay.start_server(
                    Path("/runtime"),
                    Path("/fixture"),
                    Path("/artifacts"),
                    Path("/jdk17"),
                    Path("/jdk25"),
                    Path("/cache"),
                    Path("/tmp/task"),
                    Path("/reports/server.log"),
                )
        server.cleanup.assert_called_once_with()

    def test_break_cycle_releases_after_air_readback_and_skips_movement_when_picked_up(self):
        events = []
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            release_signal = directory / "break-release"
            decision_signal = directory / "collection-decision"

            def client_marker(_client, _log, marker, **_kwargs):
                events.append(marker)

            def block_state(_server, _position, state, marker, **_kwargs):
                events.append(("target-readback", state, marker))
                return {"expectedState": state}

            def support_block(_server, _position, state, marker):
                events.append(("support-readback", state, marker))
                return {"expectedState": state}

            def inventory(_server):
                events.append("inventory-readback")
                return {"dirtCount": gameplay.FINAL_INVENTORY_COUNT}

            with (
                mock.patch.object(gameplay, "wait_for_client_marker", side_effect=client_marker),
                mock.patch.object(gameplay, "wait_for_block_state", side_effect=block_state),
                mock.patch.object(gameplay, "query_block", side_effect=support_block),
                mock.patch.object(gameplay, "query_inventory", side_effect=inventory),
                mock.patch.object(
                    gameplay,
                    "wait_for_inventory_count",
                    return_value={"dirtCount": gameplay.FINAL_INVENTORY_COUNT},
                ),
            ):
                result = gameplay.complete_physical_break_cycle(
                    object(),
                    object(),
                    directory / "wrapper.log",
                    (1, 2, 3),
                    (1, 1, 3),
                    release_signal,
                    decision_signal,
                    0.4,
                )
            release_contents = release_signal.read_text(encoding="ascii")
            decision_contents = decision_signal.read_text(encoding="ascii")

        self.assertEqual(release_contents, "release\n")
        self.assertEqual(decision_contents, "skip\n")
        self.assertEqual(result["collectionMovement"]["inputSent"], False)
        self.assertEqual(events[0], "M2_HEADLESS_CLIENT_ACTION_INPUT_HELD")
        self.assertIn(
            ("target-readback", "minecraft:air", gameplay.BREAK_MARKER), events
        )
        self.assertLess(events.index("M2_HEADLESS_CLIENT_ACTION_INPUT_SENT"),
                        events.index(("support-readback", gameplay.SUPPORT_STATE,
                                      "M2_PHYSICAL_PLACE_SUPPORT_REMAINS_AFTER_BREAK")))
        self.assertIn("M2_HEADLESS_CLIENT_COLLECTION_SKIPPED", events)
        self.assertNotIn("M2_HEADLESS_CLIENT_COLLECTION_INPUT_SENT", events)

    def test_break_cycle_walks_only_when_server_inventory_still_lacks_dirt(self):
        events = []
        positions = iter(
            (
                {"position": [0.0, 64.0, 0.0]},
                {"position": [0.75, 64.0, 0.0]},
            )
        )
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            release_signal = directory / "break-release"
            decision_signal = directory / "collection-decision"

            def client_marker(_client, _log, marker, **_kwargs):
                events.append(marker)

            with (
                mock.patch.object(gameplay, "wait_for_client_marker", side_effect=client_marker),
                mock.patch.object(
                    gameplay,
                    "wait_for_block_state",
                    return_value={"expectedState": "minecraft:air"},
                ),
                mock.patch.object(
                    gameplay, "query_block", return_value={"expectedState": gameplay.SUPPORT_STATE}
                ),
                mock.patch.object(gameplay, "query_inventory", return_value={"dirtCount": 0}),
                mock.patch.object(
                    gameplay, "query_dropped_dirt", return_value={"position": [1, 64, 0]}
                ),
                mock.patch.object(gameplay, "query_player_position", side_effect=lambda _server: next(positions)),
                mock.patch.object(
                    gameplay,
                    "wait_for_inventory_count",
                    return_value={"dirtCount": gameplay.FINAL_INVENTORY_COUNT},
                ),
            ):
                result = gameplay.complete_physical_break_cycle(
                    object(),
                    object(),
                    directory / "wrapper.log",
                    (1, 64, 0),
                    (1, 63, 0),
                    release_signal,
                    decision_signal,
                    0.4,
                )
            decision_contents = decision_signal.read_text(encoding="ascii")

        self.assertEqual(decision_contents, "walk\n")
        self.assertEqual(result["collectionMovement"]["delta"], [0.75, 0.0, 0.0])
        self.assertTrue(result["collectionMovement"]["inputSent"])
        self.assertIn("M2_HEADLESS_CLIENT_COLLECTION_INPUT_SENT", events)
        self.assertNotIn("M2_HEADLESS_CLIENT_COLLECTION_SKIPPED", events)

    def test_client_report_must_match_server_controlled_release_and_collection_decision(self):
        report = {
            "prismUsed": False,
            "audioDisabled": True,
            "privateDisplayIsolationVerified": True,
            "clientPlacement": {"status": "INPUT_SENT_OUTCOME_UNVERIFIED"},
            "clientAction": {
                "status": "INPUT_SENT_OUTCOME_UNVERIFIED",
                "releaseControlledByServerReadback": True,
            },
            "clientCollectionMovement": {
                "status": "SKIPPED_SERVER_CONFIRMED_INVENTORY",
                "inputSent": False,
                "privateDisplay": ":91",
                "hostDesktopRoutesPresent": False,
            },
        }
        gameplay.validate_physical_client_action_report(report, {"inputSent": False})

        wrong_release = {**report, "clientAction": {**report["clientAction"],
                                                      "releaseControlledByServerReadback": False}}
        with self.assertRaisesRegex(RuntimeError, "client-action evidence"):
            gameplay.validate_physical_client_action_report(
                wrong_release, {"inputSent": False}
            )

        wrong_collection = {
            **report,
            "clientCollectionMovement": {
                **report["clientCollectionMovement"],
                "status": "INPUT_SENT_OUTCOME_UNVERIFIED",
            },
        }
        with self.assertRaisesRegex(RuntimeError, "inventory decision"):
            gameplay.validate_physical_client_action_report(
                wrong_collection, {"inputSent": False}
            )

    def test_fixture_preparation_rejects_an_unmarked_directory(self):
        with tempfile.TemporaryDirectory() as temporary:
            with self.assertRaisesRegex(RuntimeError, "unmarked"):
                gameplay.validate_fixture(Path(temporary))

    def test_fixture_copy_includes_launch_inputs_but_not_old_worlds_or_logs(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "source"
            destination = root / "destination"
            source.mkdir()
            (source / gameplay.m1.FIXTURE_MARKER).write_text(
                gameplay.m1.FIXTURE_MARKER_CONTENT, encoding="utf-8"
            )
            for name, contents in {
                "fabric-server-launch.jar": b"launch",
                "fabric-server-launcher.properties": b"serverJar=server.jar\n",
                "server.jar": b"server",
                "eula.txt": b"eula=true\n",
                "server.properties": b"level-name=world\n",
            }.items():
                (source / name).write_bytes(contents)
            for name in ("libraries", "mods"):
                (source / name).mkdir()
                (source / name / "input.jar").write_bytes(b"required")
            for name in ("versions", ".fabric", "logs", "old-world"):
                (source / name).mkdir()
                (source / name / "historical.dat").write_bytes(b"must not be copied")

            gameplay.validate_fixture(source)
            gameplay.copy_server_launch_inputs(source, destination)

            self.assertTrue((destination / "fabric-server-launch.jar").is_file())
            self.assertTrue((destination / "fabric-server-launcher.properties").is_file())
            self.assertTrue((destination / "server.jar").is_file())
            self.assertTrue((destination / "libraries" / "input.jar").is_file())
            self.assertTrue((destination / "mods" / "input.jar").is_file())
            for name in ("versions", ".fabric", "logs", "old-world"):
                self.assertFalse((destination / name).exists())

    def test_fixture_copy_rejects_symlink_inside_launch_inputs(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "source"
            destination = root / "destination"
            source.mkdir()
            (source / gameplay.m1.FIXTURE_MARKER).write_text(
                gameplay.m1.FIXTURE_MARKER_CONTENT, encoding="utf-8"
            )
            for name in ("fabric-server-launch.jar", "server.jar", "server.properties"):
                (source / name).write_bytes(b"fixture")
            (source / "eula.txt").write_text("eula=true\n", encoding="utf-8")
            for name in ("libraries", "mods"):
                (source / name).mkdir()
            external = root / "outside.jar"
            external.write_bytes(b"outside fixture")
            (source / "libraries" / "external.jar").symlink_to(external)

            gameplay.validate_fixture(source)
            with self.assertRaisesRegex(RuntimeError, "contains a symlink"):
                gameplay.copy_server_launch_inputs(source, destination)
            self.assertFalse(destination.exists())


if __name__ == "__main__":
    unittest.main()

import importlib.util
import errno
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from types import SimpleNamespace
from unittest import mock


SCRIPT = Path(__file__).with_name("m2-headless-official-client.py")
SPEC = importlib.util.spec_from_file_location("m2_headless_official_client", SCRIPT)
runner = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(runner)


def persistent_temporary_directory():
    root = Path(__file__).resolve().parents[1] / ".headless-client-test-tmp"
    root.mkdir(exist_ok=True)
    return tempfile.TemporaryDirectory(dir=root)


def safe_environment(display=":42", temp_directory="/persistent/task-tmp", guard_path="/persistent/guard.so"):
    return {
        "DISPLAY": display,
        "TMPDIR": temp_directory,
        "ALSOFT_DRIVERS": "null",
        "SDL_AUDIODRIVER": "dummy",
        "LD_PRELOAD": guard_path,
        "PATH": "/usr/bin",
    }


def safe_command(temp_directory="/persistent/task-tmp", native_directory="/persistent/native"):
    return [
        f"-Djava.io.tmpdir={temp_directory}",
        f"-Djna.tmpdir={temp_directory}",
        f"-Dorg.lwjgl.system.SharedLibraryExtractPath={native_directory}",
    ]


class ClientDisplayIsolationTests(unittest.TestCase):
    def test_private_chat_commands_are_typed_only_into_focused_private_minecraft_window(self):
        commands = []
        environment = {
            "DISPLAY": ":91",
            "ALSOFT_DRIVERS": "null",
            "SDL_AUDIODRIVER": "dummy",
        }

        def run(command, **kwargs):
            commands.append((command, kwargs))
            return SimpleNamespace(stdout="123\n" if command[1] == "getwindowfocus" else "")

        with (
            mock.patch.object(runner, "private_x11_environment", return_value=environment),
            mock.patch.object(runner, "subprocess") as subprocess_mock,
            mock.patch.object(runner.time, "sleep") as sleep_mock,
        ):
            subprocess_mock.run.side_effect = run
            result = runner.send_private_chat_commands(":91", "123", ["/tp M2Test 0.5 4 0.5 0 16"])

        self.assertEqual(len(result), 1)
        self.assertEqual(result[0]["status"], "CHAT_COMMAND_INPUT_SENT_OUTCOME_UNVERIFIED")
        self.assertEqual(result[0]["privateDisplay"], ":91")
        self.assertFalse(result[0]["hostDesktopRoutesPresent"])
        self.assertEqual([command for command, _kwargs in commands], [
            ["xdotool", "windowfocus", "--sync", "123"],
            ["xdotool", "getwindowfocus"],
            ["xdotool", "key", "--clearmodifiers", "t"],
            ["xdotool", "type", "--clearmodifiers", "--delay", "2", "--", "/tp M2Test 0.5 4 0.5 0 16"],
            ["xdotool", "key", "--clearmodifiers", "Return"],
        ])
        self.assertTrue(all(kwargs["env"] is environment for _command, kwargs in commands))
        self.assertEqual([call.args[0] for call in sleep_mock.call_args_list], [0.25, 0.5])

    def test_private_chat_commands_reject_unbounded_or_non_command_text_before_input(self):
        invalid = [
            ["tp M2Test 0 4 0 0 0"],
            ["/say contains\nnewline"],
            ["/say snowman \u2603"],
            ["/" + "x" * runner.MAX_CHAT_COMMAND_BYTES],
            ["/say ok"] * (runner.MAX_CHAT_COMMANDS + 1),
        ]
        for commands in invalid:
            with self.subTest(commands=commands), mock.patch.object(runner.subprocess, "run") as run_mock:
                with self.assertRaises(ValueError):
                    runner.send_private_chat_commands(":91", "123", commands)
                run_mock.assert_not_called()

    def test_private_chat_commands_reject_host_routes_before_input(self):
        with (
            mock.patch.object(
                runner,
                "private_x11_environment",
                return_value={"DISPLAY": ":91", "WAYLAND_DISPLAY": "wayland-0"},
            ),
            mock.patch.object(runner.subprocess, "run") as run_mock,
        ):
            with self.assertRaisesRegex(RuntimeError, "host desktop routes"):
                runner.send_private_chat_commands(":91", "123", ["/say isolated"])
            run_mock.assert_not_called()

    def test_private_mouse_capture_is_scoped_to_the_focused_minecraft_window(self):
        commands = []
        environment = {
            "DISPLAY": ":91",
            "ALSOFT_DRIVERS": "null",
            "SDL_AUDIODRIVER": "dummy",
        }

        def run(command, **kwargs):
            commands.append((command, kwargs))
            if command[1] == "getwindowgeometry":
                return SimpleNamespace(stdout="WINDOW=123\nX=0\nY=0\nWIDTH=1280\nHEIGHT=720\n")
            return SimpleNamespace(stdout="123\n" if command[1] == "getwindowfocus" else "")

        with (
            mock.patch.object(runner, "private_x11_environment", return_value=environment),
            mock.patch.object(runner, "subprocess") as subprocess_mock,
            mock.patch.object(runner.time, "sleep") as sleep_mock,
        ):
            subprocess_mock.run.side_effect = run
            result = runner.capture_private_minecraft_mouse(":91", "123")

        self.assertEqual(result["status"], "MOUSE_CAPTURE_CLICK_SENT")
        self.assertEqual(result["button"], 1)
        self.assertFalse(result["hostDesktopRoutesPresent"])
        self.assertEqual([command for command, _kwargs in commands], [
            ["xdotool", "getwindowgeometry", "--shell", "123"],
            ["xdotool", "windowfocus", "--sync", "123"],
            ["xdotool", "getwindowfocus"],
            ["xdotool", "mousemove", "--sync", "--window", "123", "640", "360"],
            ["xdotool", "click", "--clearmodifiers", "1"],
        ])
        self.assertTrue(all(kwargs["env"] is environment for _command, kwargs in commands))
        sleep_mock.assert_called_once_with(0.25)

    def test_entity_mouse_capture_uses_right_click_to_avoid_an_unmeasured_hit(self):
        commands = []
        environment = {
            "DISPLAY": ":91",
            "ALSOFT_DRIVERS": "null",
            "SDL_AUDIODRIVER": "dummy",
        }

        def run(command, **kwargs):
            commands.append((command, kwargs))
            if command[1] == "getwindowgeometry":
                return SimpleNamespace(stdout="WINDOW=123\nX=0\nY=0\nWIDTH=1280\nHEIGHT=720\n")
            return SimpleNamespace(stdout="123\n" if command[1] == "getwindowfocus" else "")

        with (
            mock.patch.object(runner, "private_x11_environment", return_value=environment),
            mock.patch.object(runner, "subprocess") as subprocess_mock,
            mock.patch.object(runner.time, "sleep"),
        ):
            subprocess_mock.run.side_effect = run
            result = runner.capture_private_minecraft_mouse(":91", "123", button=3)

        self.assertEqual(result["button"], 3)
        self.assertEqual(commands[-1][0], ["xdotool", "click", "--clearmodifiers", "3"])
        self.assertTrue(all(kwargs["env"] is environment for _command, kwargs in commands))

    def test_crosshair_break_is_sent_only_to_private_display_and_never_claims_success(self):
        commands = []
        environment = {
            "DISPLAY": ":91",
            "ALSOFT_DRIVERS": "null",
            "SDL_AUDIODRIVER": "dummy",
        }

        def run(command, **kwargs):
            commands.append((command, kwargs))
            if command[1] == "getwindowfocus":
                return SimpleNamespace(stdout="123\n")
            return SimpleNamespace(stdout="")

        with (
            mock.patch.object(runner, "private_x11_environment", return_value=environment),
            mock.patch.object(runner, "subprocess") as subprocess_mock,
            mock.patch.object(runner.time, "sleep") as sleep_mock,
        ):
            subprocess_mock.run.side_effect = run
            result = runner.attempt_crosshair_block_break(":91", "123", 1.5)

        self.assertEqual(result["status"], "INPUT_SENT_OUTCOME_UNVERIFIED")
        self.assertEqual(result["privateDisplay"], ":91")
        self.assertFalse(result["hostDesktopRoutesPresent"])
        self.assertEqual([command for command, _kwargs in commands], [
            ["xdotool", "windowfocus", "--sync", "123"],
            ["xdotool", "getwindowfocus"],
            ["xdotool", "mousedown", "--clearmodifiers", "1"],
            ["xdotool", "mouseup", "1"],
        ])
        self.assertTrue(all(kwargs["env"] is environment for _command, kwargs in commands))
        sleep_mock.assert_called_once_with(1.5)

    def test_crosshair_break_releases_only_after_server_signal_and_reports_held_phase(self):
        commands = []
        events = []
        environment = {"DISPLAY": ":91", "ALSOFT_DRIVERS": "null", "SDL_AUDIODRIVER": "dummy"}

        def run(command, **kwargs):
            commands.append(command)
            if command[1] == "getwindowfocus":
                return SimpleNamespace(stdout="123\n")
            return SimpleNamespace(stdout="")

        with tempfile.TemporaryDirectory() as temporary:
            release_signal = Path(temporary) / "break-release"
            release_signal.write_text("release\n", encoding="ascii")
            with (
                mock.patch.object(runner, "private_x11_environment", return_value=environment),
                mock.patch.object(runner, "subprocess") as subprocess_mock,
                mock.patch.object(
                    runner,
                    "wait_for_control_signal",
                    side_effect=lambda path, value, timeout: events.append(
                        (Path(path), value, timeout)
                    ),
                ),
            ):
                subprocess_mock.run.side_effect = run
                result = runner.attempt_crosshair_block_break(
                    ":91",
                    "123",
                    3.0,
                    release_signal_path=release_signal,
                    on_held=lambda: events.append("held"),
                )

        self.assertEqual(events[0], "held")
        self.assertEqual(events[1], (release_signal, "release", 3.0))
        self.assertEqual(commands[-2:], [
            ["xdotool", "mousedown", "--clearmodifiers", "1"],
            ["xdotool", "mouseup", "1"],
        ])
        self.assertTrue(result["releaseControlledByServerReadback"])

    def test_control_signal_wait_rejects_bad_values_and_collection_decision_is_explicit(self):
        with tempfile.TemporaryDirectory() as temporary:
            signal_path = Path(temporary) / "collection-decision"
            signal_path.write_text("skip\n", encoding="ascii")
            self.assertEqual(runner.await_collection_decision(signal_path, 0.4), "skip")
            signal_path.write_text("walk\n", encoding="ascii")
            self.assertEqual(runner.await_collection_decision(signal_path, 0.4), "walk")
            with self.assertRaisesRegex(RuntimeError, "without a bounded duration"):
                runner.await_collection_decision(signal_path, 0)
            signal_path.write_text("maybe\n", encoding="ascii")
            with self.assertRaisesRegex(RuntimeError, "one of"):
                runner.wait_for_control_signal(signal_path, ("walk", "skip"), 1)
            signal_path.write_text("start\n", encoding="ascii")
            self.assertEqual(runner.wait_for_control_signal(signal_path, "start", 1), "start")
            signal_path.write_text("complete\n", encoding="ascii")
            self.assertEqual(
                runner.wait_for_control_signal(signal_path, "complete", 1), "complete"
            )
            signal_path.write_text("go\n", encoding="ascii")
            self.assertEqual(runner.wait_for_control_signal(signal_path, "go", 1), "go")

    def test_control_signal_path_must_be_fresh_and_inside_report_directory(self):
        with tempfile.TemporaryDirectory() as temporary:
            report_directory = Path(temporary)
            path = report_directory / "break-release"
            self.assertEqual(
                runner.validate_control_signal_path(path, report_directory, "break-release"),
                path,
            )
            start_path = report_directory / "action-start"
            self.assertEqual(
                runner.validate_control_signal_path(start_path, report_directory, "action-start"),
                start_path,
            )
            completion_path = report_directory / "collection-complete"
            self.assertEqual(
                runner.validate_control_signal_path(
                    completion_path, report_directory, "collection-complete"
                ),
                completion_path,
            )
            entity_attack_path = report_directory / "entity-attack-go"
            self.assertEqual(
                runner.validate_control_signal_path(
                    entity_attack_path, report_directory, "entity-attack-go"
                ),
                entity_attack_path,
            )
            path.write_text("release\n", encoding="ascii")
            with self.assertRaisesRegex(ValueError, "existing"):
                runner.validate_control_signal_path(path, report_directory, "break-release")
            with self.assertRaisesRegex(ValueError, "report directory"):
                runner.validate_control_signal_path(
                    report_directory / "wrong-name", report_directory, "break-release"
                )

    def test_crosshair_block_place_is_one_right_click_on_private_display(self):
        commands = []
        environment = {
            "DISPLAY": ":91",
            "ALSOFT_DRIVERS": "null",
            "SDL_AUDIODRIVER": "dummy",
        }

        def run(command, **kwargs):
            commands.append((command, kwargs))
            if command[1] == "getwindowfocus":
                return SimpleNamespace(stdout="123\n")
            return SimpleNamespace(stdout="")

        with (
            mock.patch.object(runner, "private_x11_environment", return_value=environment),
            mock.patch.object(runner, "subprocess") as subprocess_mock,
        ):
            subprocess_mock.run.side_effect = run
            result = runner.attempt_crosshair_block_place(":91", "123")

        self.assertEqual(result["status"], "INPUT_SENT_OUTCOME_UNVERIFIED")
        self.assertEqual(result["privateDisplay"], ":91")
        self.assertFalse(result["hostDesktopRoutesPresent"])
        self.assertEqual([command for command, _kwargs in commands], [
            ["xdotool", "windowfocus", "--sync", "123"],
            ["xdotool", "getwindowfocus"],
            ["xdotool", "click", "--clearmodifiers", "3"],
        ])
        self.assertTrue(all(kwargs["env"] is environment for _command, kwargs in commands))

    def test_crosshair_entity_attack_is_one_left_click_on_private_display(self):
        commands = []
        environment = {
            "DISPLAY": ":91",
            "ALSOFT_DRIVERS": "null",
            "SDL_AUDIODRIVER": "dummy",
        }

        def run(command, **kwargs):
            commands.append((command, kwargs))
            if command[1] == "getwindowfocus":
                return SimpleNamespace(stdout="123\n")
            return SimpleNamespace(stdout="")

        with (
            mock.patch.object(runner, "private_x11_environment", return_value=environment),
            mock.patch.object(runner, "subprocess") as subprocess_mock,
        ):
            subprocess_mock.run.side_effect = run
            result = runner.attempt_crosshair_entity_attack(":91", "123")

        self.assertEqual(result["status"], "INPUT_SENT_OUTCOME_UNVERIFIED")
        self.assertEqual(result["privateDisplay"], ":91")
        self.assertFalse(result["hostDesktopRoutesPresent"])
        self.assertEqual([command for command, _kwargs in commands], [
            ["xdotool", "windowfocus", "--sync", "123"],
            ["xdotool", "getwindowfocus"],
            ["xdotool", "click", "--clearmodifiers", "1"],
        ])
        self.assertTrue(all(kwargs["env"] is environment for _command, kwargs in commands))

    def test_crosshair_is_aimed_down_inside_private_display_before_screenshot(self):
        commands = []
        environment = {
            "DISPLAY": ":91",
            "ALSOFT_DRIVERS": "null",
            "SDL_AUDIODRIVER": "dummy",
        }

        def run(command, **kwargs):
            commands.append((command, kwargs))
            if command[1] == "getwindowgeometry":
                return SimpleNamespace(stdout="WINDOW=123\nX=0\nY=0\nWIDTH=1280\nHEIGHT=720\n")
            if command[1] == "getwindowfocus":
                return SimpleNamespace(stdout="123\n")
            return SimpleNamespace(stdout="")

        with (
            mock.patch.object(runner, "private_x11_environment", return_value=environment),
            mock.patch.object(runner, "subprocess") as subprocess_mock,
            mock.patch.object(runner.time, "sleep") as sleep_mock,
        ):
            subprocess_mock.run.side_effect = run
            result = runner.aim_crosshair_at_nearby_ground(":91", "123", 35)

        self.assertEqual(result["status"], "AIM_INPUT_SENT_TARGET_REQUIRES_VISUAL_CONFIRMATION")
        self.assertEqual(result["windowDimensions"], {"width": 1280, "height": 720})
        self.assertEqual(result["aimMouseDeltaY"], 35)
        self.assertEqual(result["input"], "window-relative mouse movement down before targeted block interaction")
        self.assertFalse(result["hostDesktopRoutesPresent"])
        self.assertEqual([command for command, _kwargs in commands], [
            ["xdotool", "getwindowgeometry", "--shell", "123"],
            ["xdotool", "windowfocus", "--sync", "123"],
            ["xdotool", "getwindowfocus"],
            ["xdotool", "mousemove", "--sync", "--window", "123", "640", "395"],
        ])
        self.assertTrue(all(kwargs["env"] is environment for _command, kwargs in commands))
        sleep_mock.assert_called_once_with(0.25)

    def test_crosshair_break_rejects_host_routes_and_invalid_hold_before_input(self):
        with mock.patch.object(
            runner,
            "private_x11_environment",
            return_value={"DISPLAY": ":91", "WAYLAND_DISPLAY": "wayland-0"},
        ), mock.patch.object(runner.subprocess, "run") as run_mock:
            with self.assertRaisesRegex(RuntimeError, "host desktop routes"):
                runner.attempt_crosshair_block_break(":91", "123", 1.5)
            run_mock.assert_not_called()

        with mock.patch.object(runner.subprocess, "run") as run_mock:
            with self.assertRaisesRegex(ValueError, "between 0.1 and 5 seconds"):
                runner.attempt_crosshair_block_break(":91", "123", 10)
            run_mock.assert_not_called()

        with mock.patch.object(runner.subprocess, "run") as run_mock:
            with self.assertRaisesRegex(ValueError, "between 1 and 128 pixels"):
                runner.aim_crosshair_at_nearby_ground(":91", "123", 0)
            run_mock.assert_not_called()

    def test_crosshair_break_refuses_input_if_private_xvfb_focus_is_elsewhere(self):
        environment = {
            "DISPLAY": ":91",
            "ALSOFT_DRIVERS": "null",
            "SDL_AUDIODRIVER": "dummy",
        }
        with (
            mock.patch.object(runner, "private_x11_environment", return_value=environment),
            mock.patch.object(
                runner.subprocess,
                "run",
                side_effect=[SimpleNamespace(stdout=""), SimpleNamespace(stdout="456\n")],
            ) as run_mock,
        ):
            with self.assertRaisesRegex(RuntimeError, "expected Minecraft window '123'"):
                runner.attempt_crosshair_block_break(":91", "123", 1.5)
        self.assertEqual(run_mock.call_count, 2)

    def test_crosshair_block_place_refuses_host_routes_and_wrong_private_focus(self):
        with (
            mock.patch.object(
                runner,
                "private_x11_environment",
                return_value={"DISPLAY": ":91", "WAYLAND_DISPLAY": "wayland-0"},
            ),
            mock.patch.object(runner.subprocess, "run") as run_mock,
        ):
            with self.assertRaisesRegex(RuntimeError, "host desktop routes"):
                runner.attempt_crosshair_block_place(":91", "123")
            run_mock.assert_not_called()

        environment = {
            "DISPLAY": ":91",
            "ALSOFT_DRIVERS": "null",
            "SDL_AUDIODRIVER": "dummy",
        }
        with (
            mock.patch.object(runner, "private_x11_environment", return_value=environment),
            mock.patch.object(
                runner.subprocess,
                "run",
                side_effect=[SimpleNamespace(stdout=""), SimpleNamespace(stdout="456\n")],
            ) as run_mock,
        ):
            with self.assertRaisesRegex(RuntimeError, "expected Minecraft window '123'"):
                runner.attempt_crosshair_block_place(":91", "123")
        self.assertEqual(run_mock.call_count, 2)

    def test_drop_collection_walk_is_scoped_to_private_window_and_releases_key(self):
        commands = []
        environment = {
            "DISPLAY": ":91",
            "ALSOFT_DRIVERS": "null",
            "SDL_AUDIODRIVER": "dummy",
        }

        def run(command, **kwargs):
            commands.append((command, kwargs))
            if command[1] == "getwindowfocus":
                return SimpleNamespace(stdout="123\n")
            return SimpleNamespace(stdout="")

        with (
            mock.patch.object(runner, "private_x11_environment", return_value=environment),
            mock.patch.object(runner, "subprocess") as subprocess_mock,
            mock.patch.object(runner.time, "sleep") as sleep_mock,
        ):
            subprocess_mock.run.side_effect = run
            result = runner.walk_forward_private_window(":91", "123", 0.4)

        self.assertEqual(result["status"], "INPUT_SENT_OUTCOME_UNVERIFIED")
        self.assertFalse(result["hostDesktopRoutesPresent"])
        self.assertEqual([command for command, _kwargs in commands], [
            ["xdotool", "windowfocus", "--sync", "123"],
            ["xdotool", "getwindowfocus"],
            ["xdotool", "keydown", "--clearmodifiers", "w"],
            ["xdotool", "keyup", "w"],
        ])
        self.assertTrue(all(kwargs["env"] is environment for _command, kwargs in commands))
        sleep_mock.assert_called_once_with(0.4)

    def test_client_options_skip_first_run_prompt_mute_audio_and_limit_rendering(self):
        with persistent_temporary_directory() as temporary_directory:
            game_directory = Path(temporary_directory) / "game"
            game_directory.mkdir()
            result = runner.initialize_client_game_directory(game_directory)

            options_path = game_directory / "options.txt"
            self.assertEqual(Path(result["path"]), options_path)
            self.assertEqual(result["sha256"], runner.sha256_file(options_path))
            self.assertEqual(
                options_path.read_text(encoding="ascii"),
                "onboardAccessibility:true\n"
                "soundCategory_master:0.0\n"
                "enableVsync:true\n"
                "maxFps:30\n"
                "mouseSensitivity:0.5\n"
                "invertYMouse:false\n"
                "rawMouseInput:false\n"
                "tutorialStep:none\n",
            )
            self.assertEqual(options_path.stat().st_mode & 0o777, 0o600)

            with self.assertRaisesRegex(RuntimeError, "not empty"):
                runner.initialize_client_game_directory(game_directory)

    def test_pinned_java_client_environment_is_proven_isolated(self):
        process = SimpleNamespace(pid=os.getpid(), returncode=None, poll=lambda: None)
        java_path = Path(f"/proc/{os.getpid()}/exe").resolve(strict=True)
        with persistent_temporary_directory() as temporary_directory:
            guard = Path(temporary_directory) / "guard.so"
            guard.write_bytes(b"verified test guard")
            environment = safe_environment(guard_path=str(guard))
            with (
                mock.patch.object(runner, "child_environment", return_value=environment),
                mock.patch.object(
                    runner, "process_mapped_libraries", return_value=f"{guard}\n"
                ),
                mock.patch.object(runner, "process_command_line", return_value=safe_command()),
            ):
                result = runner.assert_isolated_client_process(
                    process,
                    java_path,
                    ":42",
                    Path("/persistent/task-tmp"),
                    Path("/persistent/native"),
                    guard,
                )
        self.assertTrue(result["javaExecutableVerified"])
        self.assertTrue(result["hostDisplayRoutesAbsent"])
        self.assertTrue(result["audioDisabled"])
        self.assertTrue(result["javaTempPathsVerified"])
        self.assertTrue(result["loopbackEgressGuardVerified"])

    def test_client_launch_fails_closed_for_host_display_audio_or_tmp_routes(self):
        process = SimpleNamespace(pid=os.getpid(), returncode=None, poll=lambda: None)
        java_path = Path(f"/proc/{os.getpid()}/exe").resolve(strict=True)
        with persistent_temporary_directory() as temporary_directory:
            guard = Path(temporary_directory) / "guard.so"
            guard.write_bytes(b"verified test guard")
            invalid_environments = [
                {**safe_environment(guard_path=str(guard)), "WAYLAND_DISPLAY": "wayland-0"},
                {**safe_environment(guard_path=str(guard)), "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus"},
                {**safe_environment(guard_path=str(guard)), "XDG_RUNTIME_DIR": "/run/user/1000"},
                {**safe_environment(guard_path=str(guard)), "XDG_ACTIVATION_TOKEN": "token"},
                {**safe_environment(guard_path=str(guard)), "SESSION_MANAGER": "local/host:@/tmp/.ICE-unix/12345"},
                {**safe_environment(guard_path=str(guard)), "DISPLAY": ":0"},
                {**safe_environment(guard_path=str(guard)), "ALSOFT_DRIVERS": "pulse"},
                {**safe_environment(guard_path=str(guard)), "SDL_AUDIODRIVER": "pipewire"},
                {**safe_environment(guard_path=str(guard)), "TMPDIR": "/tmp"},
                {**safe_environment(guard_path=str(guard)), "HTTPS_PROXY": "http://127.0.0.1:8080"},
                {**safe_environment(guard_path=str(guard)), "LD_AUDIT": "/tmp/injected.so"},
                {**safe_environment(guard_path=str(guard)), "LD_LIBRARY_PATH": "/tmp/injected"},
            ]
            missing_guard = safe_environment(guard_path=str(guard))
            missing_guard.pop("LD_PRELOAD")
            invalid_environments.append(missing_guard)
            invalid_environments.append(
                {**safe_environment(guard_path=str(guard)), "LD_PRELOAD": "/another/guard.so"}
            )
            for environment in invalid_environments:
                with self.subTest(environment=environment):
                    with (
                        mock.patch.object(runner, "child_environment", return_value=environment),
                        mock.patch.object(runner, "process_mapped_libraries", return_value=f"{guard}\n"),
                        mock.patch.object(runner, "process_command_line", return_value=safe_command()),
                    ):
                        with self.assertRaises(RuntimeError):
                            runner.assert_isolated_client_process(
                                process,
                                java_path,
                                ":42",
                                Path("/persistent/task-tmp"),
                                Path("/persistent/native"),
                                guard,
                            )

    def test_client_environment_drops_injected_jvm_options(self):
        with persistent_temporary_directory() as temporary_directory:
            guard = Path(temporary_directory) / "guard.so"
            guard.write_bytes(b"verified test guard")
            source = {
                **safe_environment(),
                "WAYLAND_DISPLAY": "wayland-0",
                "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/1000/bus",
                "JAVA_TOOL_OPTIONS": "-Djava.io.tmpdir=/tmp",
                "_JAVA_OPTIONS": "-Djava.awt.headless=false",
                "JDK_JAVA_OPTIONS": "-Djavax.net.debug=all",
                "CLASSPATH": "/tmp/untrusted.jar",
                "LD_AUDIT": "/tmp/audit.so",
                "LD_LIBRARY_PATH": "/tmp/untrusted",
                "HTTPS_PROXY": "http://127.0.0.1:8080",
                "http_proxy": "http://127.0.0.1:8080",
            }
            environment = runner.isolated_client_environment(
                source, ":42", Path("/persistent/task-tmp"), guard
            )
            self.assertEqual(environment["DISPLAY"], ":42")
            self.assertEqual(environment["TMPDIR"], "/persistent/task-tmp")
            self.assertEqual(environment["LD_PRELOAD"], str(guard))
            for name in (
                "WAYLAND_DISPLAY",
                "DBUS_SESSION_BUS_ADDRESS",
                "JAVA_TOOL_OPTIONS",
                "_JAVA_OPTIONS",
                "JDK_JAVA_OPTIONS",
                "CLASSPATH",
                "LD_AUDIT",
                "LD_LIBRARY_PATH",
                "HTTPS_PROXY",
                "http_proxy",
            ):
                self.assertNotIn(name, environment)

    @unittest.skipUnless(shutil.which("cc"), "a C compiler is required")
    def test_compiled_egress_guard_allows_loopback_and_blocks_remote_sockets(self):
        with persistent_temporary_directory() as temporary_directory:
            output_path = Path(temporary_directory) / "loopback-egress-guard.so"
            build = runner.compile_loopback_egress_guard(output_path)
            self.assertEqual(build["librarySha256"], runner.sha256_file(output_path))
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
                listener.bind(("127.0.0.1", 0))
                listener.listen(1)
                listener.settimeout(5)
                port = listener.getsockname()[1]
                script = (
                    "import errno, socket, sys\n"
                    "with socket.create_connection(('127.0.0.1', int(sys.argv[1])), timeout=3): pass\n"
                    "remote = socket.socket(socket.AF_INET, socket.SOCK_STREAM)\n"
                    "try:\n"
                    "    remote.connect(('1.1.1.1', 443))\n"
                    "    raise AssertionError('remote TCP connect was allowed')\n"
                    "except OSError as error:\n"
                    "    assert error.errno == errno.EACCES, error\n"
                    "try:\n"
                    "    socket.create_connection(('authserver.mojang.com', 443), timeout=3)\n"
                    "    raise AssertionError('external hostname resolution was allowed')\n"
                    "except socket.gaierror:\n"
                    "    pass\n"
                    "dns = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)\n"
                    "try:\n"
                    "    dns.sendto(b'x', ('8.8.8.8', 53))\n"
                    "    raise AssertionError('external DNS send was allowed')\n"
                    "except OSError as error:\n"
                    "    assert error.errno == errno.EACCES, error\n"
                    "try:\n"
                    "    socket.socket(socket.AF_INET, socket.SOCK_RAW, socket.IPPROTO_ICMP)\n"
                    "    raise AssertionError('raw socket was allowed')\n"
                    "except OSError as error:\n"
                    "    assert error.errno == errno.EACCES, error\n"
                )
                environment = {
                    "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
                    "LD_PRELOAD": str(output_path),
                    "ALSOFT_DRIVERS": "null",
                    "SDL_AUDIODRIVER": "dummy",
                }
                child = subprocess.Popen(
                    [sys.executable, "-c", script, str(port)],
                    env=environment,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                connection, _address = listener.accept()
                connection.close()
                stdout, stderr = child.communicate(timeout=10)
                self.assertEqual(child.returncode, 0, f"stdout={stdout}\nstderr={stderr}")
                self.assertIn("M2_LOOPBACK_EGRESS_GUARD_ACTIVE pid=", stderr)
                self.assertIn("version=1", stderr)
                blocked_events = [
                    line for line in stderr.splitlines()
                    if "M2_LOOPBACK_EGRESS_GUARD_BLOCKED " in line
                ]
                self.assertEqual(len(blocked_events), 4)
                self.assertTrue(all(f"pid={child.pid} " in line for line in blocked_events))
                self.assertIn("operation=connect", stderr)
                self.assertIn("destination=1.1.1.1 port=443", stderr)
                self.assertIn("operation=resolve", stderr)
                self.assertIn("reason=dns-disabled", stderr)
                self.assertIn("operation=sendto", stderr)
                self.assertIn("destination=8.8.8.8 port=53", stderr)
                self.assertIn("operation=socket", stderr)

    def test_egress_guard_event_parser_correlates_active_marker_to_process_id(self):
        with persistent_temporary_directory() as temporary_directory:
            log_path = Path(temporary_directory) / "process.log"
            log_path.write_text(
                "M2_LOOPBACK_EGRESS_GUARD_ACTIVE pid=321 version=1\n"
                "M2_LOOPBACK_EGRESS_GUARD_ACTIVE pid=654 version=1\n"
                "M2_LOOPBACK_EGRESS_GUARD_BLOCKED pid=654 operation=resolve family=0 "
                "destination=hostname port=0 reason=dns-disabled\n"
                "M2_LOOPBACK_EGRESS_GUARD_BLOCKED pid=321 operation=connect family=2 "
                "destination=1.1.1.1 port=443 reason=non-loopback\n"
                "M2_LOOPBACK_EGRESS_GUARD_BLOCKED operation=sendto family=2 "
                "destination=8.8.8.8 port=53 reason=dns-disabled\n",
                encoding="ascii",
            )
            events = runner.loopback_egress_guard_events(log_path)
        self.assertEqual(events["activeMarkerCount"], 2)
        self.assertEqual(events["activeProcessIds"], [321, 654])
        self.assertEqual(events["blockedAttemptCount"], 2)
        self.assertEqual(events["blockedAttemptProcessIds"], [321, 654])
        self.assertEqual(events["blockedAttemptCountsByPid"], {"321": 1, "654": 1})
        self.assertEqual(events["unattributedBlockedAttemptCount"], 1)
        self.assertTrue(
            any("destination=1.1.1.1 port=443" in event for event in events["blockedAttempts"])
        )
        self.assertEqual(
            runner.blocked_guard_events_for_process(events, 321),
            [
                "M2_LOOPBACK_EGRESS_GUARD_BLOCKED pid=321 operation=connect family=2 "
                "destination=1.1.1.1 port=443 reason=non-loopback"
            ],
        )
        self.assertEqual(runner.blocked_guard_events_for_process(events, 987), [])

    def test_private_xvfb_must_be_alive_before_client_launch(self):
        process = SimpleNamespace(pid=os.getpid(), returncode=0, poll=lambda: 0)
        with self.assertRaisesRegex(RuntimeError, "Xvfb process is not alive"):
            runner.assert_private_xvfb_process(":42", process)

    def test_system_tmp_detection_allows_internal_tmpdir_but_rejects_tmp_paths(self):
        self.assertFalse(
            runner.contains_system_tmp_path(
                "-Djava.io.tmpdir=/home/nico/dev/rs-fabric-cache/goal/tmp"
            )
        )
        self.assertTrue(runner.contains_system_tmp_path("-Djava.io.tmpdir=/tmp/client"))
        self.assertTrue(runner.contains_system_tmp_path("/opt/java:/tmp/library.jar"))


class ClientShutdownTests(unittest.TestCase):
    def test_process_group_cleanup_reaps_client_and_descendants(self):
        with persistent_temporary_directory() as temporary_directory:
            root = Path(temporary_directory)
            manifest = root / "process-groups.txt"
            manifest.touch()
            process = runner.spawn_registered_process_group(
                [sys.executable, "-c", "import time; time.sleep(60)"],
                manifest,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            self.assertTrue(runner.process_group_members(process.pid))
            runner.stop_client_process(process, timeout=2)
            self.assertEqual(runner.process_group_members(process.pid), [])
            self.assertIsNotNone(process.returncode)


if __name__ == "__main__":
    unittest.main()

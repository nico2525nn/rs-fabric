import importlib.util
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch


script_path = Path(__file__).with_name("observe_host_focus.py")
script_spec = importlib.util.spec_from_file_location("observe_host_focus", script_path)
observer = importlib.util.module_from_spec(script_spec)
script_spec.loader.exec_module(observer)


class HostFocusObserverTest(unittest.TestCase):
    def test_active_window_parser_keeps_only_a_normalized_id(self):
        self.assertEqual(
            observer.parse_active_window(
                "_NET_ACTIVE_WINDOW(WINDOW): window id # 0x400003"
            ),
            "0x400003",
        )
        self.assertIsNone(observer.parse_active_window("property not found"))

    def test_visible_window_parser_counts_nonempty_lines(self):
        self.assertEqual(observer.visible_window_count("4194307\n4194308\n"), 2)
        self.assertEqual(observer.visible_window_count(""), 0)

    def test_wayland_environment_overrides_an_x11_declaration(self):
        self.assertEqual(
            observer.resolve_host_session_type(
                "x11", {"XDG_SESSION_TYPE": "wayland", "WAYLAND_DISPLAY": "wayland-0"}
            ),
            ("wayland", "XDG_SESSION_TYPE"),
        )

    def test_unknown_session_uses_explicit_x11_environment_evidence(self):
        self.assertEqual(
            observer.resolve_host_session_type("unknown", {"XDG_SESSION_TYPE": "x11"}),
            ("x11", "XDG_SESSION_TYPE"),
        )

    def test_search_exit_one_without_output_means_no_matches(self):
        result = subprocess.CompletedProcess(
            ["xdotool"], 1, stdout="", stderr=""
        )
        self.assertEqual(observer.visible_window_count_from_result(result), 0)

    def test_search_exit_one_with_x11_error_is_a_failed_query(self):
        result = subprocess.CompletedProcess(
            ["xdotool"], 1, stdout="", stderr="X Error of failed request: BadWindow\n"
        )
        self.assertIsNone(observer.visible_window_count_from_result(result))

    def test_sample_records_focus_relation_without_window_identity_or_title(self):
        outputs = [
            subprocess.CompletedProcess(
                ["xprop"], 0, stdout="_NET_ACTIVE_WINDOW(WINDOW): window id # 0x400003\n", stderr=""
            ),
            subprocess.CompletedProcess(
                ["xdotool"], 1, stdout="", stderr=""
            ),
        ]
        with patch.object(observer.subprocess, "run", side_effect=outputs):
            active_window, record = observer.observe_sample(
                {"DISPLAY": ":0"}, "Minecraft|Prism", "0x400003", 0.0
            )

        self.assertEqual(active_window, "0x400003")
        self.assertTrue(record["activeWindowQuerySucceeded"])
        self.assertTrue(record["activeWindowMatchesBaseline"])
        self.assertEqual(record["visiblePrismMinecraftWindowCount"], 0)
        self.assertNotIn("0x400003", str(record))
        self.assertNotIn("windowTitle", record)

    def test_log_paths_must_not_resolve_under_tmp(self):
        with self.assertRaises(ValueError):
            observer.persistent_log_path(Path("/tmp/focus.jsonl"), "observation log")

    def test_persistent_log_path_creates_parent(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            path = observer.persistent_log_path(
                Path(temporary_directory) / "nested" / "focus.jsonl", "observation log"
            )
            self.assertTrue(path.parent.is_dir())

    def test_sampling_exception_stops_and_reaps_the_child_process(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            directory = Path(temporary_directory)
            argv = [
                "observe_host_focus.py",
                "--host-display",
                ":0",
                "--host-session-type",
                "x11",
                "--observation-log",
                str(directory / "observation.jsonl"),
                "--child-log",
                str(directory / "child.log"),
                "--baseline-samples",
                "1",
                "--post-samples",
                "0",
                "--",
                sys.executable,
                "-c",
                "import time; time.sleep(30)",
            ]
            real_popen = observer.subprocess.Popen
            launched = []

            def tracked_popen(*args, **kwargs):
                process = real_popen(*args, **kwargs)
                launched.append(process)
                return process

            sample_count = 0

            def fail_after_child_launch(*_args, **_kwargs):
                nonlocal sample_count
                sample_count += 1
                if sample_count == 3:
                    raise TimeoutError("injected focus-query timeout")
                return "0x400003", {
                    "elapsedMilliseconds": sample_count,
                    "activeWindowQuerySucceeded": True,
                    "activeWindowMatchesBaseline": True,
                    "visiblePrismMinecraftWindowCount": 0,
                }

            try:
                with patch.object(observer.sys, "argv", argv), patch.object(
                    observer, "observe_sample", side_effect=fail_after_child_launch
                ), patch.object(observer.subprocess, "Popen", side_effect=tracked_popen):
                    with self.assertRaisesRegex(TimeoutError, "injected focus-query timeout"):
                        observer.main()

                self.assertEqual(len(launched), 1)
                self.assertIsNotNone(launched[0].poll())
            finally:
                for process in launched:
                    if process.poll() is None:
                        observer.terminate_child(process)

    def test_x11_focus_change_fails_even_when_the_child_succeeds(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            directory = Path(temporary_directory)
            observation_log = directory / "observation.jsonl"
            child_log = directory / "child.log"
            record = {
                "elapsedMilliseconds": 0,
                "activeWindowQuerySucceeded": True,
                "activeWindowMatchesBaseline": False,
                "visiblePrismMinecraftWindowCount": 0,
            }
            argv = [
                "observe_host_focus.py",
                "--host-display",
                ":0",
                "--host-session-type",
                "x11",
                "--observation-log",
                str(observation_log),
                "--child-log",
                str(child_log),
                "--baseline-samples",
                "1",
                "--post-samples",
                "0",
                "--",
                sys.executable,
                "-c",
                "pass",
            ]
            with patch.object(observer.sys, "argv", argv), patch.object(
                observer, "observe_sample", return_value=("0x400003", record.copy())
            ), patch.object(
                observer, "resolve_host_session_type", return_value=("x11", "explicit")
            ), patch.object(
                observer,
                "persistent_log_path",
                side_effect=lambda path, _label: Path(path),
            ), patch.object(observer.time, "sleep"):
                exit_code = observer.main()

            self.assertEqual(exit_code, 4)
            summary = json.loads(
                observation_log.read_text(encoding="utf-8").splitlines()[-1]
            )
            self.assertTrue(summary["focusObservationComplete"])
            self.assertFalse(summary["activeWindowStable"])
            self.assertEqual(summary["result"], "fail: X11 active window changed or a focus query failed")

    def test_unobservable_session_refuses_child_before_launch(self):
        scenarios = (
            ("x11", {"WAYLAND_DISPLAY": "wayland-0"}, "wayland", "WAYLAND_DISPLAY"),
            ("unknown", {}, "unknown", "explicit"),
        )
        for declared_type, environment, effective_type, type_source in scenarios:
            with self.subTest(declared_type=declared_type, environment=environment):
                with tempfile.TemporaryDirectory() as temporary_directory:
                    directory = Path(temporary_directory)
                    observation_log = directory / "observation.jsonl"
                    child_log = directory / "child.log"
                    argv = [
                        "observe_host_focus.py",
                        "--host-display",
                        ":0",
                        "--host-session-type",
                        declared_type,
                        "--observation-log",
                        str(observation_log),
                        "--child-log",
                        str(child_log),
                        "--",
                        sys.executable,
                        "-c",
                        "pass",
                    ]
                    with patch.dict(observer.os.environ, environment, clear=True), patch.object(
                        observer.sys, "argv", argv
                    ), patch.object(
                        observer,
                        "observe_sample",
                        side_effect=AssertionError("must not query X11 when focus cannot be proven"),
                    ), patch.object(
                        observer.subprocess,
                        "Popen",
                        side_effect=AssertionError("must not launch a child when focus is unobservable"),
                    ), patch.object(
                        observer,
                        "persistent_log_path",
                        side_effect=lambda path, _label: Path(path),
                    ):
                        exit_code = observer.main()

                    self.assertEqual(exit_code, 3)
                    summary = json.loads(
                        observation_log.read_text(encoding="utf-8").splitlines()[-1]
                    )
                    self.assertEqual(summary["hostSessionType"], effective_type)
                    self.assertEqual(summary["hostSessionTypeSource"], type_source)
                    self.assertFalse(summary["focusObservationComplete"])
                    self.assertIsNone(summary["activeWindowStable"])
                    self.assertIsNone(summary["x11ActiveWindowStable"])
                    self.assertEqual(summary["sampleCount"], 0)
                    self.assertFalse(summary["childStarted"])
                    self.assertIn("refusing to launch child", summary["result"])
                    self.assertFalse(child_log.exists())

    def test_sigterm_to_observer_stops_and_reaps_the_child_process(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            directory = Path(temporary_directory)
            child_log = directory / "child.log"
            observer_log = directory / "observer.jsonl"
            helper = r"""
import importlib.util
import sys
script_path, observation_log, child_log = sys.argv[1:]
spec = importlib.util.spec_from_file_location("observer_under_sigterm_test", script_path)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
module.observe_sample = lambda *_args, **_kwargs: (
    "0x400003",
    {
        "elapsedMilliseconds": 0,
        "activeWindowQuerySucceeded": True,
        "activeWindowMatchesBaseline": True,
        "visiblePrismMinecraftWindowCount": 0,
    },
)
sys.argv = [
    script_path,
    "--host-display", ":99",
    "--host-session-type", "x11",
    "--observation-log", observation_log,
    "--child-log", child_log,
    "--interval-seconds", "0.05",
    "--baseline-samples", "1",
    "--post-samples", "0",
    "--",
    sys.executable,
    "-c",
    "import os,time; print(os.getpid(), flush=True); time.sleep(30)",
]
module.main()
"""
            process = subprocess.Popen(
                [
                    sys.executable,
                    "-c",
                    helper,
                    str(script_path),
                    str(observer_log),
                    str(child_log),
                ],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            child_pid = None
            try:
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline:
                    if child_log.is_file():
                        output = child_log.read_text(encoding="utf-8").strip()
                        if output:
                            child_pid = int(output.splitlines()[0])
                            break
                    if process.poll() is not None:
                        stdout, stderr = process.communicate()
                        self.fail(
                            "observer exited before its child started: "
                            f"status={process.returncode}, stdout={stdout!r}, stderr={stderr!r}"
                        )
                    time.sleep(0.02)
                self.assertIsNotNone(child_pid, "observer did not start its child in time")

                process.send_signal(signal.SIGTERM)
                process.communicate(timeout=10)
                self.assertNotEqual(process.returncode, 0)
                with self.assertRaises(ProcessLookupError):
                    os.kill(child_pid, 0)
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait(timeout=5)
                if child_pid is not None:
                    try:
                        os.killpg(child_pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass


if __name__ == "__main__":
    unittest.main()

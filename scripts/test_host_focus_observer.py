import importlib.util
from pathlib import Path
import subprocess
import tempfile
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


if __name__ == "__main__":
    unittest.main()

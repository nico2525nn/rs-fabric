#!/usr/bin/env python3
"""Unit coverage for M2's isolated real-client display and fresh log evidence."""

import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("m2-real-client-smoke.py")
SPEC = importlib.util.spec_from_file_location("m2_real_client_smoke", SCRIPT)
client = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(client)


class RealClientIsolationTest(unittest.TestCase):
    def test_displayfd_parser_accepts_one_bounded_numeric_line(self):
        self.assertEqual(99, client.parse_display_number(b"99\n"))
        self.assertEqual(0, client.parse_display_number(b"0\n"))

    def test_displayfd_parser_rejects_malformed_values(self):
        for value in (b"", b"9", b"9\n10\n", b"-1\n", b"65536\n", b"x\n"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                client.parse_display_number(value)

    def test_private_launcher_environment_does_not_reuse_user_display_credentials(self):
        source = {
            "DISPLAY": ":0",
            "XAUTHORITY": "/home/user/.Xauthority",
            "PATH": "/bin",
        }
        environment = client.private_display_environment(source, ":99", Path("/persistent/tmp"))

        self.assertEqual(":0", source["DISPLAY"])
        self.assertEqual("/home/user/.Xauthority", source["XAUTHORITY"])
        self.assertEqual(":99", environment["DISPLAY"])
        self.assertEqual("/persistent/tmp", environment["TMPDIR"])
        self.assertNotIn("XAUTHORITY", environment)

    def test_old_client_connection_log_does_not_count_as_current_attempt(self):
        with tempfile.TemporaryDirectory() as directory:
            log_path = Path(directory) / "latest.log"
            log_path.write_text("Connecting to 127.0.0.1, 25565\n", encoding="utf-8")
            checkpoint = client.log_checkpoint(log_path)

            with self.assertRaisesRegex(TimeoutError, "did not log its target loopback connection"):
                client.wait_for_connection_log(log_path, "127.0.0.1", 25565, 0.01, checkpoint)

    def test_launcher_cleanup_reaps_descendants_after_launcher_exit(self):
        sleeper = "import time; time.sleep(30)"
        parent = (
            "import subprocess,sys,time; "
            f"subprocess.Popen([sys.executable, '-c', {sleeper!r}]); "
            "time.sleep(0.2)"
        )
        process = subprocess.Popen(
            [sys.executable, "-c", parent],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
        )
        process_group_id = process.pid
        try:
            self.assertEqual(0, process.wait(timeout=10))
            self.assertTrue(client.process_group_members(process_group_id))
            client.stop_launcher_process_group(process, timeout=1)
            self.assertEqual([], client.process_group_members(process_group_id))
        finally:
            if client.process_group_members(process_group_id):
                client.stop_launcher_process_group(process, timeout=1)


if __name__ == "__main__":
    unittest.main()

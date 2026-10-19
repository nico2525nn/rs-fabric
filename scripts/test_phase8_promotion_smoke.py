#!/usr/bin/env python3
"""Focused tests for Phase 8 promotion smoke process cleanup."""

import importlib.util
from pathlib import Path
import signal
import subprocess
import tempfile
import unittest
from unittest import mock


SCRIPT = Path(__file__).with_name("phase8-promotion-smoke.py")
SPEC = importlib.util.spec_from_file_location("phase8_promotion_smoke", SCRIPT)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError(f"could not load Phase 8 promotion smoke helpers from {SCRIPT}")
SMOKE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SMOKE)


class _SupervisorThatExitsAtTheTimeoutBoundary:
    pid = 918273
    stdin = None

    def __init__(self, events):
        self.events = events
        self.signals = []
        self.wait_calls = 0
        self.returncode = None

    def poll(self):
        return self.returncode

    def send_signal(self, value):
        self.signals.append(value)
        if len(self.signals) == 2:
            self.events.append("second-signal-raced-with-exit")
            raise ProcessLookupError

    def wait(self, timeout):
        self.wait_calls += 1
        self.events.append(f"wait-{self.wait_calls}")
        if self.wait_calls == 1:
            raise subprocess.TimeoutExpired("supervisor", timeout)
        self.returncode = 0
        self.events.append("supervisor-reaped")
        return self.returncode


class PromotionSmokeCleanupTests(unittest.TestCase):
    def test_gradle_jdk_is_discovered_from_java_on_path(self):
        with tempfile.TemporaryDirectory() as directory:
            java_home = Path(directory)
            executable = java_home / "bin" / "java"
            executable.parent.mkdir()
            executable.touch()
            with mock.patch.object(SMOKE.shutil, "which", return_value=str(executable)):
                discovered = SMOKE.discover_gradle_java_home({"PATH": "/fixture/bin"})

        self.assertEqual(discovered, java_home.resolve())

    def test_player_login_callback_runs_after_game_join_and_holds_until_disconnect(self):
        events = []

        class _PlayerSocket:
            def __enter__(self):
                return self

            def __exit__(self, *_arguments):
                events.append("socket-closed")

            def settimeout(self, _timeout):
                pass

            def sendall(self, _payload):
                pass

            def recv(self, _length):
                if "game-join-callback" not in events:
                    raise AssertionError("player socket was read before the Game Join callback")
                if not hasattr(self, "sent_gameplay_packet"):
                    self.sent_gameplay_packet = True
                    return b"queued gameplay packets"
                return b""

        player_socket = _PlayerSocket()

        with (
            mock.patch.object(SMOKE.HELPER.socket, "create_connection", return_value=player_socket),
            mock.patch.object(SMOKE.HELPER, "handshake", return_value=b"handshake"),
            mock.patch.object(SMOKE.HELPER, "framed_packet", return_value=b"login"),
            mock.patch.object(SMOKE.HELPER, "read_login_packet", side_effect=[(2, None, None), (40, None, None)]),
        ):
            result = SMOKE.HELPER.verify_player_login(
                25565,
                username="Phase8Player",
                on_game_join=lambda username: events.append(
                    "game-join-callback" if username == "Phase8Player" else "wrong-player"
                ),
                hold_until_disconnect=True,
            )

        self.assertTrue(result["gameJoin"])
        self.assertTrue(result["disconnected"])
        self.assertEqual(events, ["game-join-callback", "socket-closed"])

    def test_second_signal_race_still_checks_residual_group_after_supervisor_reap(self):
        events = []
        process = _SupervisorThatExitsAtTheTimeoutBoundary(events)

        def cleanup(process_group):
            events.append("residual-group-cleanup")
            self.assertEqual(process_group, process.pid)

        with mock.patch.object(SMOKE, "terminate_residual_process_group", side_effect=cleanup) as clean:
            SMOKE.terminate_process_group(process, timeout=1)

        self.assertEqual(process.signals, [signal.SIGTERM, signal.SIGTERM])
        self.assertEqual(process.wait_calls, 2)
        self.assertEqual(clean.call_count, 1)
        self.assertLess(events.index("supervisor-reaped"), events.index("residual-group-cleanup"))


if __name__ == "__main__":
    unittest.main()

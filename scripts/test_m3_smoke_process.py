#!/usr/bin/env python3
"""Test race-safe termination and reaping for the M3 smoke processes."""

from subprocess import TimeoutExpired
import unittest

from m3_smoke_process import terminate_and_reap


class FakeProcess:
    def __init__(self, wait_actions):
        self.returncode = None
        self.wait_actions = list(wait_actions)

    def poll(self):
        return self.returncode

    def wait(self, timeout):
        action = self.wait_actions.pop(0)
        if action == "timeout-after-exit":
            self.returncode = 0
            raise TimeoutExpired("child", timeout)
        if action == "timeout":
            raise TimeoutExpired("child", timeout)
        self.returncode = action
        return action


class M3SmokeProcessCleanupTests(unittest.TestCase):
    def test_reaps_child_that_exits_between_wait_timeout_and_force_kill(self):
        process = FakeProcess(["timeout-after-exit", 0])
        events = []

        def kill():
            events.append("kill")
            raise ProcessLookupError("child exited before SIGKILL")

        self.assertTrue(
            terminate_and_reap(
                process,
                1,
                lambda: events.append("terminate"),
                kill,
            )
        )
        self.assertEqual(events, ["terminate", "kill"])

    def test_reaps_child_already_gone_when_graceful_signal_is_sent(self):
        process = FakeProcess([0])
        events = []

        def terminate():
            events.append("terminate")
            raise ProcessLookupError("child exited before SIGTERM")

        self.assertTrue(terminate_and_reap(process, 1, terminate, lambda: self.fail("unexpected kill")))
        self.assertEqual(events, ["terminate"])

    def test_reports_child_that_remains_after_force_kill_timeout(self):
        process = FakeProcess(["timeout", "timeout"])
        events = []

        self.assertFalse(
            terminate_and_reap(
                process,
                1,
                lambda: events.append("terminate"),
                lambda: events.append("kill"),
            )
        )
        self.assertEqual(events, ["terminate", "kill"])


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""Test race-safe termination and reaping for the M3 smoke processes."""

from subprocess import TimeoutExpired
import os
from pathlib import Path
import signal
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread
import time
import unittest

from m3_smoke_process import process_group_is_alive, terminate_and_reap


class FakeProcess:
    def __init__(self, wait_actions):
        self.returncode = None
        self.wait_actions = list(wait_actions)

    def poll(self):
        return self.returncode

    def wait(self, timeout):
        action = self.wait_actions.pop(0) if self.wait_actions else "timeout"
        if action == "timeout-after-exit":
            self.returncode = 0
            raise TimeoutExpired("child", timeout)
        if action == "timeout":
            time.sleep(timeout)
            raise TimeoutExpired("child", timeout)
        self.returncode = action
        return action


class M3SmokeProcessCleanupTests(unittest.TestCase):
    def test_exited_leader_does_not_allow_fixture_removal_while_group_descendant_runs(self):
        child_code = (
            "import signal,sys,time\n"
            "def stop_after_delay(signum, frame):\n"
            "    time.sleep(0.3)\n"
            "    raise SystemExit(0)\n"
            "signal.signal(signal.SIGTERM, stop_after_delay)\n"
            "print('ready', flush=True)\n"
            "time.sleep(30)\n"
        )
        leader_code = (
            "import subprocess,sys\n"
            "child=subprocess.Popen([sys.executable,'-u','-c',sys.argv[1]], "
            "stdout=subprocess.PIPE, text=True)\n"
            "print(str(child.pid)+' '+child.stdout.readline().strip(), flush=True)\n"
        )

        with TemporaryDirectory(prefix="rs-fabric-m3-process-group-cleanup-") as temporary:
            fixture = Path(temporary) / "fixture"
            fixture.mkdir()
            leader = subprocess.Popen(
                [sys.executable, "-c", leader_code, child_code],
                stdout=subprocess.PIPE,
                text=True,
                start_new_session=True,
            )
            group_id = leader.pid
            cleanup_thread = None
            try:
                child_pid, ready = leader.stdout.readline().split()
                self.assertEqual(ready, "ready")
                self.assertEqual(leader.wait(timeout=5), 0)
                leader.stdout.close()
                self.assertTrue(process_group_is_alive(group_id))

                result = {}

                def cleanup_group():
                    result["complete"] = terminate_and_reap(
                        leader,
                        2,
                        lambda: os.killpg(group_id, signal.SIGTERM),
                        lambda: os.killpg(group_id, signal.SIGKILL),
                        process_group_is_alive=lambda: process_group_is_alive(group_id),
                    )

                started = time.monotonic()
                cleanup_thread = Thread(target=cleanup_group)
                cleanup_thread.start()
                time.sleep(0.05)
                self.assertTrue(cleanup_thread.is_alive())
                self.assertTrue(fixture.exists())
                self.assertTrue(process_group_is_alive(group_id))

                cleanup_thread.join(timeout=3)
                self.assertFalse(cleanup_thread.is_alive())
                self.assertTrue(result["complete"])
                self.assertGreaterEqual(time.monotonic() - started, 0.2)
                self.assertFalse(process_group_is_alive(group_id))

                fixture.rmdir()
                self.assertFalse(fixture.exists())
                self.assertGreater(int(child_pid), 0)
            finally:
                try:
                    os.killpg(group_id, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                if cleanup_thread is not None:
                    cleanup_thread.join(timeout=3)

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
        self.assertEqual(events, ["terminate"])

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
                0.01,
                lambda: events.append("terminate"),
                lambda: events.append("kill"),
            )
        )
        self.assertEqual(events, ["terminate", "kill"])


if __name__ == "__main__":
    unittest.main()

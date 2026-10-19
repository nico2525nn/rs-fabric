#!/usr/bin/env python3
"""Pure-function coverage for M2's evidence classification."""

import importlib.util
from pathlib import Path
import signal
import subprocess
import sys
import unittest
from unittest import mock


SCRIPT = Path(__file__).with_name("m2-vanilla-matrix.py")
SPEC = importlib.util.spec_from_file_location("m2_vanilla_matrix", SCRIPT)
m2 = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(m2)


def passing_cycle():
    return {
        "status": {"version": {"name": "1.20.1", "protocol": 763}},
        "login": {
            "loginSuccessPackets": 1,
            "gameJoinPackets": 1,
            "setCompressionPackets": 1,
            "compressedPackets": 49,
            "keepAliveResponses": 1,
            "chunkDataPackets": 49,
            "clientInformationSent": True,
            "spawnChunk": [0, 0],
            "uniqueChunkCoordinates": [[0, 0]],
        },
    }


class VanillaMatrixEvidenceTest(unittest.TestCase):
    def test_java_wrapper_has_cleanup_margin_after_inner_server_timeout(self):
        self.assertGreater(m2.JAVA_RUNNER_TIMEOUT_SECONDS, m2.JAVA_SERVER_TIMEOUT_SECONDS)
        self.assertGreaterEqual(
            m2.JAVA_RUNNER_TIMEOUT_SECONDS - m2.JAVA_SERVER_TIMEOUT_SECONDS,
            120,
        )

    def test_java_runner_reaps_live_descendants_left_in_its_process_group(self):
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
            with self.assertRaisesRegex(RuntimeError, "child processes remained"):
                m2.wait_for_grouped_process(
                    process,
                    10,
                    1,
                    "test runner",
                    Path("test-runner.log"),
                )
            self.assertEqual([], m2.process_group_members(process_group_id))
        finally:
            if m2.process_group_members(process_group_id):
                m2.terminate_process_group(process_group_id, grace_seconds=1)

    def test_protocol_probe_requires_all_observed_milestones(self):
        cycle = passing_cycle()

        self.assertTrue(m2.probe_passed(cycle))
        cycle["login"]["compressedPackets"] = 0
        self.assertFalse(m2.probe_passed(cycle))

    def test_three_successful_cycles_get_native_and_java_statuses(self):
        result = m2.compare_protocol_probes(
            [passing_cycle() for _ in range(3)],
            [passing_cycle() for _ in range(3)],
        )

        self.assertEqual("PASS_JAVA", result["javaProbeStatus"])
        self.assertEqual("PASS_NATIVE", result["rustProbeStatus"])
        self.assertTrue(result["sameProtocolVersion"])
        self.assertEqual("UNPROVEN; raw packet hashes are diagnostic and do not prove block-state parity", result["terrainParity"])

    def test_missing_cycle_cannot_be_promoted_to_pass(self):
        result = m2.compare_protocol_probes(
            [passing_cycle() for _ in range(3)],
            [passing_cycle() for _ in range(2)],
        )

        self.assertEqual("PASS_JAVA", result["javaProbeStatus"])
        self.assertEqual("UNPROVEN", result["rustProbeStatus"])

    def test_requested_sigint_is_recorded_as_an_intentional_server_stop(self):
        process = mock.Mock()
        process.pid = 12345
        process.poll.return_value = None
        process.wait.return_value = -signal.SIGINT

        with mock.patch.object(m2.os, "killpg") as kill_group:
            result = m2.stop_rust_server(process, Path("rust-cycle.log"))

        kill_group.assert_called_once_with(process.pid, signal.SIGINT)
        self.assertEqual(
            {
                "requestedSignal": "SIGINT",
                "exitCode": -signal.SIGINT,
                "intentionalSignalExit": True,
            },
            result,
        )

    def test_unrequested_signal_exit_is_still_a_server_failure(self):
        process = mock.Mock()
        process.pid = 12345
        process.poll.return_value = -signal.SIGINT
        process.wait.return_value = -signal.SIGINT

        with mock.patch.object(m2.os, "killpg") as kill_group:
            with self.assertRaisesRegex(RuntimeError, "exited with status -2"):
                m2.stop_rust_server(process, Path("rust-cycle.log"))

        kill_group.assert_not_called()


if __name__ == "__main__":
    unittest.main()

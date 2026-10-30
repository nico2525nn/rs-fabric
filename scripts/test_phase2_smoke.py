import importlib.util
import signal
import unittest
from pathlib import Path
from unittest import mock


SCRIPT = Path(__file__).resolve().parents[1] / "fabric-frontend" / "scripts" / "phase2-smoke.py"
SPEC = importlib.util.spec_from_file_location("phase2_smoke", SCRIPT)
phase2 = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(phase2)


class Phase2CleanupTests(unittest.TestCase):
    def finished_gradle_process(self):
        process = mock.Mock()
        process.poll.return_value = 0
        process.wait.return_value = 0
        return process

    @mock.patch.object(phase2, "generated_run_server_pids", return_value=(4242,))
    @mock.patch.object(
        phase2,
        "wait_for_generated_run_servers",
        side_effect=[(4242,), ()],
    )
    @mock.patch.object(phase2.os, "kill")
    def test_orphan_server_is_escalated_after_gradle_exits(
        self, kill, _wait_for_servers, _server_pids
    ):
        process = self.finished_gradle_process()

        phase2.stop_phase2_processes(process, Path("/owned/phase2-run"))

        process.wait.assert_called_once_with(timeout=15)
        kill.assert_has_calls(
            [mock.call(4242, signal.SIGINT), mock.call(4242, signal.SIGTERM)]
        )
        self.assertEqual(kill.call_count, 2)

    @mock.patch.object(phase2, "generated_run_server_pids", return_value=(4242,))
    @mock.patch.object(
        phase2,
        "wait_for_generated_run_servers",
        side_effect=[(4242,), (4242,), (4242,)],
    )
    @mock.patch.object(phase2.os, "kill")
    def test_unstoppable_server_fails_cleanup_closed(
        self, kill, _wait_for_servers, _server_pids
    ):
        process = self.finished_gradle_process()

        with self.assertRaisesRegex(RuntimeError, "survived SIGKILL"):
            phase2.stop_phase2_processes(process, Path("/owned/phase2-run"))

        kill.assert_has_calls(
            [
                mock.call(4242, signal.SIGINT),
                mock.call(4242, signal.SIGTERM),
                mock.call(4242, signal.SIGKILL),
            ]
        )
        self.assertEqual(kill.call_count, 3)


if __name__ == "__main__":
    unittest.main()

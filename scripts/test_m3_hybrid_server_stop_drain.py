#!/usr/bin/env python3
"""Unit tests for the focused authenticated M3 shutdown acceptance check."""

import importlib.util
from pathlib import Path
import tempfile
from unittest import mock
import unittest


SCRIPT = Path(__file__).with_name("m3-hybrid-server-stop-drain-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_hybrid_server_stop_drain_smoke", SCRIPT)
smoke = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(smoke)


def accepted_runtime(grants=42, acknowledgements=42):
    return "\n".join(
        (
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=1 uuid=00000000-0000-0000-0000-000000000001 username=Probe",
            "RS_FABRIC_M3_RUST_TRANSPORT_STOP_CLIENT_DISCONNECTED generation=1 java_opened=true",
            "RS_FABRIC_M3_RUST_TRANSPORT_STOP_SESSION_RETIRED generation=1 java_opened=true rust_disconnect=true java_close=true",
            "RS_FABRIC_M3_RUST_TRANSPORT_STOP_DRAIN_COMPLETE retired_sessions=1 completed_sessions=1",
            "All dimensions are saved",
            f"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session rust_grants={grants} java_acks={acknowledgements} failure=None",
        )
    )


class M3HybridServerStopDrainTests(unittest.TestCase):
    def test_accepts_one_authenticated_session_that_is_saved_and_drained(self):
        result = smoke.validate_acceptance(
            accepted_runtime(), "Connecting to 127.0.0.1, 45123", 0
        )
        self.assertEqual(result["connectedGeneration"], 1)
        self.assertEqual(result["rustTickGrants"], 42)
        self.assertEqual(result["javaTickAcknowledgements"], 42)

    def test_rejects_non_loopback_client(self):
        with self.assertRaisesRegex(AssertionError, "client did not connect"):
            smoke.validate_acceptance(accepted_runtime(), "Connecting to example.invalid, 45123", 0)

    def test_rejects_runtime_failure(self):
        with self.assertRaisesRegex(AssertionError, "exit was 1"):
            smoke.validate_acceptance(accepted_runtime(), "Connecting to 127.0.0.1, 45123", 1)

    def test_rejects_multiple_authenticated_sessions(self):
        runtime = accepted_runtime() + "\nRS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=2 uuid=x username=Other"
        with self.assertRaisesRegex(AssertionError, "expected one authenticated"):
            smoke.validate_acceptance(runtime, "Connecting to 127.0.0.1, 45123", 0)

    def test_rejects_unretired_session(self):
        runtime = accepted_runtime().replace("rust_disconnect=true java_close=true", "rust_disconnect=false java_close=true")
        with self.assertRaisesRegex(AssertionError, "SESSION_RETIRED"):
            smoke.validate_acceptance(runtime, "Connecting to 127.0.0.1, 45123", 0)

    def test_rejects_missing_world_save(self):
        runtime = accepted_runtime().replace("All dimensions are saved", "Saving chunks for level")
        with self.assertRaisesRegex(AssertionError, "dimensions are saved"):
            smoke.validate_acceptance(runtime, "Connecting to 127.0.0.1, 45123", 0)

    def test_rejects_tick_gate_mismatch(self):
        with self.assertRaisesRegex(AssertionError, "did not match"):
            smoke.validate_acceptance(accepted_runtime(42, 41), "Connecting to 127.0.0.1, 45123", 0)

    def test_partial_fixture_copy_is_removed(self):
        with tempfile.TemporaryDirectory() as temporary_root:
            work_directory = Path(temporary_root) / "run"
            work_directory.mkdir()

            def fail_after_partial_copy(_source, destination):
                destination.mkdir()
                (destination / "partial").write_text("partial fixture", encoding="utf-8")
                raise OSError("injected fixture copy failure")

            with mock.patch.object(smoke.shutil, "copytree", side_effect=fail_after_partial_copy):
                with self.assertRaisesRegex(OSError, "injected fixture copy failure"):
                    smoke.prepare_run_fixture(
                        work_directory,
                        Path(temporary_root) / "template",
                        Path(temporary_root) / "prism",
                        "dedicated-instance",
                        "profile",
                    )
            self.assertFalse(work_directory.exists())


if __name__ == "__main__":
    unittest.main()

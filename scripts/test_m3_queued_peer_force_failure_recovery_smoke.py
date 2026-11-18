from __future__ import annotations

import importlib.util
from pathlib import Path
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("m3-queued-peer-force-failure-recovery-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_queued_peer_force_failure_runner", SCRIPT)
if SPEC is None or SPEC.loader is None:
    raise RuntimeError("cannot import queued-peer force-failure runner")
RUNNER = importlib.util.module_from_spec(SPEC)
import sys

sys.modules[SPEC.name] = RUNNER
SPEC.loader.exec_module(RUNNER)


OWNER = "M3QAabcdef"
PEER = "M3QBabcdef"


def valid_runtime_log() -> str:
    return "\n".join(
        (
            "Gamerule spawnRadius is now set to: 0",
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=1 uuid=00000000-0000-0000-0000-000000000001 username={OWNER}",
            f"RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=2 uuid=00000000-0000-0000-0000-000000000002 username={PEER}",
            f"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=1 uuid=00000000-0000-0000-0000-000000000001 username={OWNER}",
            f"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=2 uuid=00000000-0000-0000-0000-000000000002 username={PEER}",
            f"{OWNER} joined the game",
            f"{PEER} joined the game",
            "RS_FABRIC_M3_PLAYER_ACTION_INTENT generation=1 uuid=00000000-0000-0000-0000-000000000001 world_id=00000000-0000-0000-0000-000000000003 epoch=1 operation_sequence=7 idempotency_key=00000000-0000-0000-0000-000000000004 position=10,64,-3 phase=start",
            "RS_FABRIC_M3_ACTION_BACKPRESSURE_OWNER generation=1 uuid=00000000-0000-0000-0000-000000000001 phase=start",
            "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED generation=2 owner=1 packet_sequence=2 frame_bytes=6",
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED generation=1 operation_sequence=7 position=10,64,-3",
            "RS_FABRIC_M3_PLAYER_ACTION_INTENT generation=1 uuid=00000000-0000-0000-0000-000000000001 world_id=00000000-0000-0000-0000-000000000003 epoch=1 operation_sequence=7 idempotency_key=00000000-0000-0000-0000-000000000004 position=10,64,-3 phase=stop",
            "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=participant boundary=file",
            "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED durable_receipt=false restart_reconciliation_required=true",
            "RS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED generation=1 world_snapshot_sequence=1 accepted_action_receipts=1 rust_grants=40 java_acks=40 durable_receipt=false packet_gate_released=false",
            "[09:18:00] [Server thread/INFO]: [STDOUT]: RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=1 players=1 reason=Minecraft_server_stopped",
            "[09:18:00] [Server thread/INFO]: [STDOUT]: RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=2 players=0 reason=Minecraft_server_stopped",
            "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=true server_thread=true",
            "RS_FABRIC_M3_RUST_TRANSPORT_STOP_DRAIN_COMPLETE retired_sessions=2 completed_sessions=2",
        )
    )


def valid_peer_log() -> str:
    return "\n".join(
        (
            "STATUS_OK version=1.20.1 protocol=763",
            "M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_READY position=(10, 64, -3) start_sequence=2 stop_sequence=3",
            "Traceback (most recent call last):",
            "EOFError: closed after 0 of 1 bytes",
        )
    )


class QueuedPeerForceFailureTests(unittest.TestCase):
    def test_peer_start_stop_barrier_holds_stop_until_server_failure(self):
        owner = RUNNER._player_command(
            username=OWNER,
            port=25570,
            timeout=240.0,
            report=Path("owner.json"),
            ready=Path("owner-ready"),
            release=Path("owner-release"),
            owner=True,
            target_file=Path("target.json"),
            stop_ready=Path("owner-stop-ready"),
            stop_release=Path("owner-stop-release"),
        )
        peer = RUNNER._player_command(
            username=PEER,
            port=25570,
            timeout=120.0,
            report=Path("peer.json"),
            ready=Path("peer-ready"),
            release=Path("peer-release"),
            owner=False,
            position=[10, 64, -3],
            stop_ready=Path("peer-stop-ready"),
            stop_release=Path("peer-stop-release"),
        )
        self.assertEqual(owner[owner.index("--timeout") + 1], "120.0")
        self.assertEqual(peer[peer.index("--timeout") + 1], "120.0")
        self.assertIn("--m3-break-stop-ready-file", peer)
        self.assertNotIn("--m3-break-expect-disconnect-before-stop", peer)

    def test_exact_peer_start_stays_behind_owner_force_failure_and_both_sessions_retire(self):
        result = RUNNER.validate_queued_peer_failure(valid_runtime_log(), 0, OWNER, PEER, valid_peer_log())
        self.assertEqual(result["ownerGeneration"], 1)
        self.assertEqual(result["peerGeneration"], 2)
        self.assertTrue(result["onlyOwnerStartStopDispatched"])
        self.assertTrue(result["bothSessionsRetired"])

    def test_rejects_bound_generation_that_does_not_match_opened_session(self):
        log = valid_runtime_log().replace(
            f"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=2 uuid=00000000-0000-0000-0000-000000000002 username={PEER}",
            f"RS_FABRIC_M3_RUST_PLAYER_BOUND generation=3 uuid=00000000-0000-0000-0000-000000000002 username={PEER}",
        )
        with self.assertRaisesRegex(ValueError, "did not match its opened Rust session"):
            RUNNER.validate_queued_peer_failure(log, 0, OWNER, PEER, valid_peer_log())

    def test_rejects_bound_uuid_that_does_not_match_opened_session(self):
        log = valid_runtime_log().replace(
            "RS_FABRIC_M3_RUST_PLAYER_BOUND generation=2 uuid=00000000-0000-0000-0000-000000000002",
            "RS_FABRIC_M3_RUST_PLAYER_BOUND generation=2 uuid=00000000-0000-0000-0000-000000000099",
        )
        with self.assertRaisesRegex(ValueError, "did not match its opened Rust session"):
            RUNNER.validate_queued_peer_failure(log, 0, OWNER, PEER, valid_peer_log())

    def test_rejects_deferred_packet_sequence_that_differs_from_peer_start(self):
        log = valid_runtime_log().replace("packet_sequence=2", "packet_sequence=9")
        with self.assertRaisesRegex(ValueError, "peer START packet sequence"):
            RUNNER.validate_queued_peer_failure(log, 0, OWNER, PEER, valid_peer_log())

    def test_rejects_peer_start_promoted_to_java(self):
        log = valid_runtime_log().replace(
            "RS_FABRIC_M3_PLAYER_ACTION_INTENT generation=1 uuid=00000000-0000-0000-0000-000000000001 world_id=00000000-0000-0000-0000-000000000003 epoch=1 operation_sequence=7 idempotency_key=00000000-0000-0000-0000-000000000004 position=10,64,-3 phase=stop",
            "RS_FABRIC_M3_PLAYER_ACTION_INTENT generation=2 uuid=00000000-0000-0000-0000-000000000002 world_id=00000000-0000-0000-0000-000000000003 epoch=1 operation_sequence=8 idempotency_key=00000000-0000-0000-0000-000000000005 position=10,64,-3 phase=start",
        )
        with self.assertRaisesRegex(ValueError, "only dispatched action"):
            RUNNER.validate_queued_peer_failure(log, 0, OWNER, PEER, valid_peer_log())

    def test_rejects_peer_queued_after_owner_durability_gate(self):
        log = valid_runtime_log().replace(
            "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED generation=2 owner=1 packet_sequence=2 frame_bytes=6\n",
            "",
        ).replace(
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED generation=1 operation_sequence=7 position=10,64,-3\n",
            "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED generation=1 operation_sequence=7 position=10,64,-3\n"
            "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED generation=2 owner=1 packet_sequence=2 frame_bytes=6\n",
        )
        with self.assertRaisesRegex(ValueError, "not deferred before"):
            RUNNER.validate_queued_peer_failure(log, 0, OWNER, PEER, valid_peer_log())

    def test_rejects_released_gate_or_peer_stop_packet(self):
        log = valid_runtime_log().replace("packet_gate_released=false", "packet_gate_released=true")
        with self.assertRaisesRegex(ValueError, "failed force was accepted"):
            RUNNER.validate_queued_peer_failure(log, 0, OWNER, PEER, valid_peer_log())

    def test_rejects_peer_stop_release_or_missing_disconnect(self):
        for peer_log in (
            valid_peer_log().replace(
                "Traceback (most recent call last):",
                "M3_PLAYER_BLOCK_BREAK_START_STOP_BARRIER_RELEASED position=(10, 64, -3) "
                "start_sequence=2 stop_sequence=3\nTraceback (most recent call last):",
            ),
            valid_peer_log().replace("EOFError: closed after 0 of 1 bytes", "TimeoutError: still connected"),
        ):
            with self.subTest(peer_log=peer_log):
                with self.assertRaisesRegex(ValueError, "START sent while STOP remained held"):
                    RUNNER.validate_queued_peer_failure(valid_runtime_log(), 0, OWNER, PEER, peer_log)

    def test_rejects_incomplete_terminal_retirement(self):
        log = valid_runtime_log().replace(
            "retired_sessions=2 completed_sessions=2", "retired_sessions=1 completed_sessions=1"
        )
        with self.assertRaisesRegex(ValueError, "did not retire both"):
            RUNNER.validate_queued_peer_failure(log, 0, OWNER, PEER, valid_peer_log())

    def test_rejects_faulted_runtime_error_exit(self):
        with self.assertRaisesRegex(ValueError, "did not finish the terminal stop-drain"):
            RUNNER.validate_queued_peer_failure(valid_runtime_log(), 1, OWNER, PEER, valid_peer_log())

    def test_task_cleanup_reopens_snapshot_dirs_and_does_not_follow_symlinks(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            task = root / "task"
            task.mkdir()
            cache = task / "cache"
            launch_snapshot = cache / "launch-snapshot"
            launch_snapshot.mkdir(parents=True)
            (launch_snapshot / "artifact.jar").write_text("owned", encoding="ascii")
            external = root / "preserve"
            external.mkdir()
            (external / "keep.txt").write_text("preserve", encoding="ascii")
            (cache / "external-link").symlink_to(external, target_is_directory=True)
            launch_snapshot.chmod(0o500)
            cache.chmod(0o500)

            RUNNER._remove_private_tree(cache, task)

            self.assertFalse(cache.exists())
            self.assertEqual((external / "keep.txt").read_text(encoding="ascii"), "preserve")


if __name__ == "__main__":
    unittest.main()

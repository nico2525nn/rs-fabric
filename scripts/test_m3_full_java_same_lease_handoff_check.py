#!/usr/bin/env python3
"""Unit tests for the pure helpers of the same-lease Full Java handoff live check."""

from __future__ import annotations

import hashlib
from pathlib import Path
import socket
import sys
import tempfile
import unittest


SCRIPTS = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPTS))
import importlib.util  # noqa: E402

_SPEC = importlib.util.spec_from_file_location(
    "m3_full_java_same_lease_handoff_check", SCRIPTS / "m3-full-java-same-lease-handoff-check.py"
)
handoff = importlib.util.module_from_spec(_SPEC)
sys.modules[_SPEC.name] = handoff
_SPEC.loader.exec_module(handoff)


class LeaseRowTests(unittest.TestCase):
    LOCKS = (
        "1: FLOCK ADVISORY WRITE 1086377 103:02:14686936 0 EOF\n"
        "2: FLOCK ADVISORY WRITE 999 103:02:14686936 0 EOF\n"
        "3: POSIX  ADVISORY  WRITE 1086377 103:02:14686936 0 EOF\n"
    )

    def test_selects_only_the_runtime_pid_and_world_key(self) -> None:
        rows = handoff.lease_rows(1086377, "103:02:14686936", self.LOCKS)
        self.assertEqual(rows, ["FLOCK ADVISORY WRITE 1086377 103:02:14686936 0 EOF"])

    def test_other_world_or_pid_yields_no_rows(self) -> None:
        self.assertEqual(handoff.lease_rows(1086377, "103:02:1", self.LOCKS), [])
        self.assertEqual(handoff.lease_rows(42, "103:02:14686936", self.LOCKS), [])


class MarkerOrderTests(unittest.TestCase):
    def _log(self, markers: tuple[str, ...]) -> str:
        return "".join(marker + "\n" for marker in markers)

    def test_accepts_the_required_handoff_order(self) -> None:
        handoff.assert_markers_ordered(self._log(handoff.ORDERED_MARKERS))

    def test_rejects_a_missing_marker(self) -> None:
        markers = handoff.ORDERED_MARKERS[:-1]
        with self.assertRaisesRegex(RuntimeError, "missing marker"):
            handoff.assert_markers_ordered(self._log(markers))

    def test_rejects_a_reordered_marker(self) -> None:
        markers = list(handoff.ORDERED_MARKERS)
        markers[4], markers[5] = markers[5], markers[4]
        with self.assertRaisesRegex(RuntimeError, "not in the required order"):
            handoff.assert_markers_ordered(self._log(tuple(markers)))

    def test_rejects_a_skipped_server_thread_join_even_when_every_marker_is_present(self) -> None:
        skipped = (
            "RS_FABRIC_M3_CAPTURED_SERVER_THREAD_JOIN_SKIPPED "
            "reason=tick_gate_fault=InvalidWorldCommitReceipt stop_proof=incomplete "
            "server_thread_joined=false\n"
        )
        raw = self._log(handoff.ORDERED_MARKERS) + skipped
        with self.assertRaisesRegex(RuntimeError, "server-thread join was skipped"):
            handoff.assert_markers_ordered(raw)


class PortWindowTests(unittest.TestCase):
    def test_allocates_only_inside_the_swarm_window_and_skips_busy_ports(self) -> None:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as busy:
            busy.bind(("127.0.0.1", 0))
            busy.listen(1)
            busy_port = busy.getsockname()[1]
            base = busy_port  # the first candidate is busy, so the allocator must move on
            allocate = handoff.swarm_port_allocator(base, lambda: 1)
            first = allocate()
            second = allocate()
        self.assertTrue(base <= first < base + handoff.PORT_WINDOW_SIZE)
        self.assertNotEqual(first, busy_port)
        self.assertNotEqual(first, second)

    def test_without_a_window_the_original_reserver_is_used(self) -> None:
        sentinel = object()
        self.assertIs(handoff.swarm_port_allocator(None, sentinel), sentinel)


class ReleaseIdentityTests(unittest.TestCase):
    def test_accepts_a_release_whose_files_match_sha256sums(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            release = Path(directory)
            (release / "artifacts").mkdir()
            payload = b"runtime"
            (release / "rs-fabric-runtime").write_bytes(payload)
            digest = hashlib.sha256(payload).hexdigest()
            (release / "SHA256SUMS").write_text(f"{digest}  rs-fabric-runtime\n")
            (release / "source.txt").write_text("head=abc\ntree=def\n")
            identity = handoff.read_release_identity(release)
        self.assertEqual(identity, {"sourceHead": "abc", "sourceTree": "def"})

    def test_rejects_a_release_file_that_drifted_from_sha256sums(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            release = Path(directory)
            (release / "rs-fabric-runtime").write_bytes(b"changed")
            (release / "SHA256SUMS").write_text("0" * 64 + "  rs-fabric-runtime\n")
            (release / "source.txt").write_text("head=abc\ntree=def\n")
            with self.assertRaisesRegex(RuntimeError, "does not match SHA256SUMS"):
                handoff.read_release_identity(release)


if __name__ == "__main__":
    unittest.main()

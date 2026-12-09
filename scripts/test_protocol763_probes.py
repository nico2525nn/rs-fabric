"""Bounded malformed-input probes: the frame they build and what they observe."""

import contextlib
import socket
import threading
import unittest
import zlib
from collections.abc import Callable
from unittest import mock

from protocol763 import probes, wire
from protocol763.packets import client_settings_payload
from protocol763_fixtures import FakeSocket, compressed, plain


class MismatchFrameTest(unittest.TestCase):
    def open_frame(self, threshold: int) -> tuple[int, bytes, wire.Report]:
        frame, details = probes.build_compressed_length_mismatch_frame(threshold)
        length, offset = wire.decode_varint(frame)
        self.assertEqual(len(frame) - offset, length)
        declared, offset = wire.decode_varint(frame, offset)
        return declared, zlib.decompress(frame[offset:]), details

    def test_declares_one_more_byte_than_a_valid_brand_packet(self) -> None:
        for threshold in (0, 126, 127, 128, 144, 256, 16382, 16383, 16384):
            with self.subTest(threshold=threshold):
                declared, uncompressed, details = self.open_frame(threshold)
                self.assertGreater(len(uncompressed), threshold)
                self.assertEqual(len(uncompressed) + 1, declared)
                self.assertEqual(declared, details["declaredUncompressedBytes"])
                reader = wire.Reader(uncompressed)
                self.assertEqual(probes.PLAY_CUSTOM_PAYLOAD_PACKET_ID, reader.varint())
                self.assertEqual("minecraft:brand", reader.string(64))
                brand = reader.string(probes.MAX_CUSTOM_PAYLOAD_BYTES)
                self.assertEqual("A" * len(brand), brand)
                self.assertEqual(0, reader.remaining)

    def test_rejects_unbounded_thresholds(self) -> None:
        for threshold, message in (
            (-1, "nonnegative"),
            (wire.MAX_DECOMPRESSED_PACKET_BYTES, "bounded protocol probe size"),
            (32_784, "bounded custom-payload size"),
        ):
            with self.subTest(threshold=threshold), self.assertRaisesRegex(ValueError, message):
                probes.build_compressed_length_mismatch_frame(threshold)


class CloseObservationTest(unittest.TestCase):
    def serve(self, handle: Callable[[socket.socket], None]) -> tuple[int, threading.Thread]:
        listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.addCleanup(listener.close)
        listener.bind(("127.0.0.1", 0))
        listener.listen(1)

        def accept() -> None:
            with contextlib.suppress(OSError), listener.accept()[0] as peer:
                handle(peer)

        worker = threading.Thread(target=accept, daemon=True)
        worker.start()
        return listener.getsockname()[1], worker

    def test_drains_large_output_for_the_whole_timeout(self) -> None:
        def flood(peer: socket.socket) -> None:
            peer.sendall(b"x" * 70_000)
            peer.recv(1)

        port, worker = self.serve(flood)
        with socket.create_connection(("127.0.0.1", port), timeout=1.0) as sock:
            observed = probes._observe_close(sock, 0.15)
        worker.join(timeout=2)
        self.assertEqual((False, 70_000, "timeout"), (observed.closed, observed.response_bytes, observed.signal))
        self.assertGreaterEqual(observed.seconds, 0.12)

    def test_reports_a_server_close_after_the_malformed_input(self) -> None:
        received = bytearray()
        port, worker = self.serve(lambda peer: received.extend(peer.recv(16)))
        result = probes._probe_raw("127.0.0.1", port, 1.0, probes.RawProbe("test-close", b"malformed"))
        worker.join(timeout=2)
        self.assertEqual(b"malformed", bytes(received))
        self.assertEqual((True, "eof"), (result["serverClosedConnection"], result["closeSignal"]))

    def test_a_refused_connection_is_recorded_not_raised(self) -> None:
        with mock.patch("socket.create_connection", side_effect=ConnectionRefusedError("no server")):
            report = probes.run_invalid_packet_probes("127.0.0.1", 25565, 1.0, cycle=2)
        self.assertFalse(report["allRejected"])
        self.assertFalse(report["allOutcomesObserved"])
        cases = report["cases"]
        assert isinstance(cases, list)
        self.assertEqual(4, len(cases))
        self.assertTrue(all("ConnectionRefusedError" in case["error"] for case in cases))

    def test_refuses_non_loopback_targets_before_opening_a_socket(self) -> None:
        for host, port, cycle in (("example.com", 25565, 1), ("127.0.0.1", 0, 1), ("127.0.0.1", 1, 0)):
            with self.subTest(host=host, port=port, cycle=cycle), self.assertRaises(ValueError):
                probes.run_invalid_packet_probes(host, port, 1.0, cycle=cycle)


class CompressionSetupTest(unittest.TestCase):
    def login(self, incoming: bytes) -> tuple[int, FakeSocket]:
        sock = FakeSocket(incoming)
        threshold = probes._login_until_compression(wire.Connection(sock), "127.0.0.1", 25565, "M2Test1", 1.0)
        return threshold, sock

    def test_waits_for_game_join_before_sending_play_data(self) -> None:
        request = compressed(4, b"\x01" + wire.protocol_string("c"))
        incoming = plain(3, wire.encode_varint(256)) + request + compressed(2) + compressed(40)
        threshold, sock = self.login(incoming)
        self.assertEqual(256, threshold)
        settings = wire.encode_play_packet(8, client_settings_payload(), 256)
        self.assertEqual([wire.encode_play_packet(2, b"\x01\x00", 256), settings], sock.sent[1:])

    def test_names_a_broken_login(self) -> None:
        for incoming, message in (
            (plain(2), "without negotiating compression"),
            (plain(0), "disconnected during"),
            (plain(3, wire.encode_varint(0)) + compressed(9), "unexpected login packet 9"),
        ):
            with self.subTest(message=message), self.assertRaisesRegex(RuntimeError, message):
                self.login(incoming)


if __name__ == "__main__":
    unittest.main()

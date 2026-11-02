"""Unit coverage for bounded Protocol 763 malformed-packet probes."""

import importlib.util
from pathlib import Path
import socket
import threading
import unittest
from unittest.mock import patch
import zlib


SCRIPT_DIRECTORY = Path(__file__).parent


def load_script(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


probe = load_script("phase1_smoke_for_invalid_packet_tests", SCRIPT_DIRECTORY / "phase1-smoke.py")
invalid = load_script(
    "protocol763_invalid_packet_probes_for_tests",
    SCRIPT_DIRECTORY / "protocol763_invalid_packet_probes.py",
)


class CompressedLengthMismatchFrameTest(unittest.TestCase):
    def assert_valid_brand_payload_packet(self, uncompressed):
        packet_id, offset = probe.decode_varint(uncompressed)
        self.assertEqual(invalid.PLAY_CUSTOM_PAYLOAD_PACKET_ID, packet_id)
        channel_length, offset = probe.decode_varint(uncompressed, offset)
        channel = uncompressed[offset : offset + channel_length]
        self.assertEqual(invalid.CUSTOM_PAYLOAD_CHANNEL, channel)
        offset += channel_length
        brand_length, offset = probe.decode_varint(uncompressed, offset)
        brand = uncompressed[offset : offset + brand_length]
        self.assertEqual(brand_length, len(brand))
        self.assertEqual(offset + brand_length, len(uncompressed))
        self.assertTrue(all(byte == ord("A") for byte in brand))

    def test_frame_declares_one_more_byte_than_its_valid_zlib_payload(self):
        threshold = 256
        frame, details = invalid.build_compressed_length_mismatch_frame(probe, threshold)

        frame_length, offset = probe.decode_varint(frame)
        self.assertEqual(len(frame) - offset, frame_length)
        declared_length, offset = probe.decode_varint(frame, offset)
        uncompressed = zlib.decompress(frame[offset:])
        self.assertGreater(len(uncompressed), threshold)
        self.assertEqual(len(uncompressed), details["actualUncompressedBytes"])
        self.assertEqual(len(uncompressed) + 1, declared_length)
        self.assertEqual(declared_length, details["declaredUncompressedBytes"])
        self.assertEqual(len(zlib.compress(uncompressed)), details["compressedBytes"])
        self.assertEqual(threshold + 1, len(uncompressed))
        self.assertEqual("minecraft:brand", details["customPayloadChannel"])
        self.assertEqual(0x0D, details["playPacketId"])
        self.assert_valid_brand_payload_packet(uncompressed)

    def test_small_threshold_still_builds_a_valid_play_packet_body(self):
        frame, details = invalid.build_compressed_length_mismatch_frame(probe, 0)

        frame_length, offset = probe.decode_varint(frame)
        self.assertEqual(len(frame) - offset, frame_length)
        declared_length, offset = probe.decode_varint(frame, offset)
        uncompressed = zlib.decompress(frame[offset:])
        self.assertGreater(len(uncompressed), 0)
        self.assertEqual(len(uncompressed) + 1, declared_length)
        self.assertEqual(0, details["brandPayloadBytes"])
        self.assert_valid_brand_payload_packet(uncompressed)

    def test_brand_packet_length_stays_above_threshold_at_varint_boundaries(self):
        for threshold in (126, 127, 128, 143, 144, 145, 146, 16382, 16383, 16384):
            with self.subTest(threshold=threshold):
                frame, details = invalid.build_compressed_length_mismatch_frame(
                    probe, threshold
                )
                _frame_length, offset = probe.decode_varint(frame)
                _declared_length, offset = probe.decode_varint(frame, offset)
                uncompressed = zlib.decompress(frame[offset:])
                self.assertGreater(len(uncompressed), threshold)
                self.assertEqual(len(uncompressed), details["actualUncompressedBytes"])
                self.assertLessEqual(
                    details["customPayloadDataBytes"], invalid.MAX_CUSTOM_PAYLOAD_BYTES
                )
                self.assert_valid_brand_payload_packet(uncompressed)

    def test_rejects_invalid_or_unbounded_compression_thresholds(self):
        for threshold in (-1, True, "256"):
            with self.subTest(threshold=threshold):
                with self.assertRaises(ValueError):
                    invalid.build_compressed_length_mismatch_frame(probe, threshold)
        with self.assertRaisesRegex(ValueError, "bounded protocol probe size"):
            invalid.build_compressed_length_mismatch_frame(
                probe, probe.MAX_DECOMPRESSED_PACKET_BYTES
            )
        with self.assertRaisesRegex(ValueError, "bounded custom-payload size"):
            invalid.build_compressed_length_mismatch_frame(probe, 32_784)


class ConnectionCloseObservationTest(unittest.TestCase):
    def test_large_server_output_is_drained_until_the_full_timeout(self):
        listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        listener.bind(("127.0.0.1", 0))
        listener.listen(1)
        host, port = listener.getsockname()
        payload_size = 70_000

        def send_large_response():
            try:
                connection, _address = listener.accept()
                with connection:
                    connection.sendall(b"x" * payload_size)
                    connection.recv(1)
            finally:
                listener.close()

        worker = threading.Thread(target=send_large_response, daemon=True)
        worker.start()
        try:
            with socket.create_connection((host, port), timeout=1.0) as sock:
                closed, response_bytes, close_signal, observed_seconds = (
                    invalid._wait_for_server_close(sock, 0.15)
                )
            worker.join(timeout=2)

            self.assertFalse(worker.is_alive())
            self.assertFalse(closed)
            self.assertEqual(payload_size, response_bytes)
            self.assertEqual("timeout", close_signal)
            self.assertGreaterEqual(observed_seconds, 0.12)
        finally:
            listener.close()

    def test_waits_for_game_join_before_sending_play_state_data(self):
        class FakeSocket:
            def __init__(self):
                self.sent = []

            def settimeout(self, _timeout):
                pass

            def sendall(self, payload):
                self.sent.append(payload)

        fake_socket = FakeSocket()
        with patch.object(
            probe,
            "read_play_packet",
            side_effect=[
                (3, None, 256, False),
                (2, b"", None, False),
                (40, b"game-join", None, False),
            ],
        ), patch.object(probe, "send_play_packet") as send_packet:
            threshold = invalid._login_until_compression(
                probe, fake_socket, "127.0.0.1", 25565, "M2Test1", 1.0
            )

        self.assertEqual(256, threshold)
        send_packet.assert_called_once_with(
            fake_socket,
            8,
            probe.client_settings_payload(),
            True,
            256,
        )

    def test_reports_server_eof_after_sending_the_malformed_input(self):
        listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        listener.bind(("127.0.0.1", 0))
        listener.listen(1)
        host, port = listener.getsockname()
        received = bytearray()

        def close_after_receive():
            try:
                connection, _address = listener.accept()
                with connection:
                    received.extend(connection.recv(16))
            finally:
                listener.close()

        worker = threading.Thread(target=close_after_receive, daemon=True)
        worker.start()
        result = invalid._send_and_require_close(
            host, port, 1.0, "test-close", b"malformed"
        )
        worker.join(timeout=2)

        self.assertFalse(worker.is_alive())
        self.assertEqual(b"malformed", bytes(received))
        self.assertTrue(result["serverClosedConnection"])
        self.assertEqual("eof", result["closeSignal"])

    def test_refuses_non_loopback_targets_before_opening_a_socket(self):
        with self.assertRaisesRegex(ValueError, "loopback server"):
            invalid.run_invalid_packet_probes(probe, "example.com", 25565, 1.0)


if __name__ == "__main__":
    unittest.main()

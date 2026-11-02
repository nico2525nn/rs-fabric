"""Unit coverage for bounded Protocol 763 malformed-packet probes."""

import importlib.util
from pathlib import Path
import socket
import threading
import unittest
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

    def test_small_threshold_still_builds_a_valid_play_packet_body(self):
        frame, details = invalid.build_compressed_length_mismatch_frame(probe, 0)

        self.assertEqual(2, details["actualUncompressedBytes"])
        self.assertEqual(3, details["declaredUncompressedBytes"])
        self.assertEqual(frame, probe.packet(
            probe.encode_varint(details["declaredUncompressedBytes"])
            + zlib.compress(probe.encode_varint(0) + probe.encode_varint(0))
        ))

    def test_rejects_invalid_or_unbounded_compression_thresholds(self):
        for threshold in (-1, True, "256"):
            with self.subTest(threshold=threshold):
                with self.assertRaises(ValueError):
                    invalid.build_compressed_length_mismatch_frame(probe, threshold)
        with self.assertRaisesRegex(ValueError, "bounded protocol probe size"):
            invalid.build_compressed_length_mismatch_frame(
                probe, probe.MAX_DECOMPRESSED_PACKET_BYTES
            )


class ConnectionCloseObservationTest(unittest.TestCase):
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

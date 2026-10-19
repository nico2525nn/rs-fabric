#!/usr/bin/env python3
"""Unit coverage for the shared Protocol 763 comparison probe."""

import importlib.util
from pathlib import Path
import unittest


SCRIPT = Path(__file__).with_name("phase1-smoke.py")
SPEC = importlib.util.spec_from_file_location("phase1_smoke", SCRIPT)
phase1 = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(phase1)


class Phase1ProbeHelpersTest(unittest.TestCase):
    def test_expected_chunk_view_is_centered_on_rust_spawn(self):
        chunks = phase1.expected_chunks_around((0.5, 64.0, 0.5))

        self.assertEqual(49, len(chunks))
        self.assertIn((0, 0), chunks)
        self.assertIn((-4, 0), chunks)
        self.assertNotIn((5, 0), chunks)

    def test_negative_spawn_uses_floor_semantics_at_chunk_boundaries(self):
        chunks = phase1.expected_chunks_around((-16.1, 70.0, -0.1))

        self.assertIn((-2, -1), chunks)
        self.assertIn((-6, -1), chunks)
        self.assertNotIn((-7, -1), chunks)

    def test_client_information_packet_matches_protocol_763_field_order(self):
        payload = phase1.client_settings_payload(view_distance=2)

        self.assertEqual(
            b"\x05en_us\x02\x00\x01\x7f\x01\x00\x01",
            payload,
        )

    def test_login_plugin_request_is_decoded_for_a_negative_response(self):
        channel = b"fabric:registry/sync"
        body = (
            phase1.encode_varint(4)
            + phase1.encode_varint(23)
            + phase1.encode_varint(len(channel))
            + channel
            + b"request-payload"
        )

        self.assertEqual(
            {"messageId": 23, "channel": "fabric:registry/sync", "payloadBytes": 15},
            phase1.decode_login_plugin_request(body),
        )

    def test_login_plugin_request_rejects_a_truncated_channel(self):
        body = phase1.encode_varint(4) + phase1.encode_varint(1) + phase1.encode_varint(8) + b"abc"

        with self.assertRaisesRegex(ValueError, "invalid Login Plugin Request channel length"):
            phase1.decode_login_plugin_request(body)

    def test_login_plugin_decline_response_is_framed_for_compressed_login_state(self):
        class CaptureSocket:
            def __init__(self):
                self.frames = []

            def sendall(self, frame):
                self.frames.append(frame)

        sock = CaptureSocket()
        phase1.send_play_packet(
            sock,
            2,
            phase1.encode_varint(23) + b"\x00",
            compression_enabled=True,
            threshold=256,
        )

        self.assertEqual([b"\x04\x00\x02\x17\x00"], sock.frames)

    def test_phase1_fixed_spawn_profile_retains_49_chunk_set(self):
        self.assertEqual(
            {(x, z) for x in range(-4, 5) for z in range(-4, 5) if x * x + z * z <= 16},
            phase1.expected_chunks_around((0.5, 64.0, 0.5)),
        )


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""Protocol 763 live smoke check for the Phase 1 runtime."""

import argparse
import collections
import json
import socket
import struct
import time
import zlib


def encode_varint(value):
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            byte |= 0x80
        out.append(byte)
        if not value:
            return bytes(out)


def decode_varint(data, offset=0):
    value = shift = 0
    while True:
        if offset >= len(data):
            raise EOFError("short VarInt")
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return value, offset
        shift += 7
        if shift > 35:
            raise ValueError("VarInt too long")


def read_exact(sock, count):
    result = bytearray()
    while len(result) < count:
        block = sock.recv(count - len(result))
        if not block:
            raise EOFError(f"closed after {len(result)} of {count} bytes")
        result.extend(block)
    return bytes(result)


def read_socket_varint(sock):
    encoded = bytearray()
    while True:
        encoded.extend(read_exact(sock, 1))
        if not encoded[-1] & 0x80:
            return decode_varint(encoded)[0]
        if len(encoded) > 5:
            raise ValueError("VarInt too long")


def packet(body):
    return encode_varint(len(body)) + body


def handshake(host, port, next_state):
    hostname = host.encode("utf-8")
    body = (
        encode_varint(0)
        + encode_varint(763)
        + encode_varint(len(hostname))
        + hostname
        + port.to_bytes(2, "big")
        + encode_varint(next_state)
    )
    return packet(body)


def verify_status(host, port, timeout):
    request = packet(encode_varint(0))
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        # Deliberately coalesce handshake and status request into one TCP write.
        sock.sendall(handshake(host, port, 1) + request)
        frame = read_exact(sock, read_socket_varint(sock))
        packet_id, offset = decode_varint(frame)
        json_size, offset = decode_varint(frame, offset)
        status = json.loads(frame[offset : offset + json_size])
        assert packet_id == 0, f"unexpected status packet {packet_id}"
        assert status["version"]["name"] == "1.20.1", status
        assert status["version"]["protocol"] == 763, status
        print(f"STATUS_OK version={status['version']['name']} protocol=763")


def read_play_packet(sock, compression_enabled):
    wire = read_exact(sock, read_socket_varint(sock))
    first_id, offset = decode_varint(wire)
    if not compression_enabled and first_id == 3:
        threshold, _ = decode_varint(wire, offset)
        return first_id, None, threshold, False

    compressed_frame = False
    if compression_enabled:
        data_length, offset = decode_varint(wire)
        compressed_frame = data_length != 0
        body = wire[offset:] if data_length == 0 else zlib.decompress(wire[offset:])
        if data_length and len(body) != data_length:
            raise ValueError("invalid decompressed packet length")
    else:
        body = wire

    packet_id, _ = decode_varint(body)
    return packet_id, body, None, compressed_frame


def send_play_packet(sock, packet_id, payload, compression_enabled, threshold):
    body = encode_varint(packet_id) + payload
    if compression_enabled:
        if len(body) >= threshold:
            body = encode_varint(len(body)) + zlib.compress(body)
        else:
            body = b"\x00" + body
    sock.sendall(packet(body))


def verify_login_and_chunks(host, port, timeout):
    username = b"Phase1Smoke"
    login_start = packet(encode_varint(0) + encode_varint(len(username)) + username + b"\x00")
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        # Deliberately coalesce handshake and login start into one TCP write.
        sock.sendall(handshake(host, port, 2) + login_start)

        compression_enabled = False
        compression_threshold = None
        spawn_position = None
        compression_packets = 0
        compressed_packets = 0
        keep_alive_responses = 0
        chunk_coordinates = []
        packets = []
        idle_deadline = time.monotonic() + timeout
        while time.monotonic() < idle_deadline:
            try:
                packet_id, body, threshold, compressed_frame = read_play_packet(
                    sock, compression_enabled
                )
            except socket.timeout:
                break
            if packet_id == 3:
                compression_enabled = True
                compression_threshold = threshold
                compression_packets += 1
                packets.append((packet_id, None, threshold))
            else:
                compressed_packets += compressed_frame
                packets.append((packet_id, len(body), None))
                if packet_id == 36:
                    _, offset = decode_varint(body)
                    chunk_coordinates.append(struct.unpack_from(">ii", body, offset))
                elif packet_id == 60:
                    _, offset = decode_varint(body)
                    spawn_position = struct.unpack_from(">ddd", body, offset)
                    offset += 32  # Three doubles and two floats precede flags.
                    flags = body[offset]
                    assert not flags & 0b0000_0010, "spawn Y must be absolute"
                    teleport_id, _ = decode_varint(body, offset + 1)
                    send_play_packet(
                        sock,
                        0,
                        encode_varint(teleport_id),
                        compression_enabled,
                        compression_threshold,
                    )
                elif packet_id == 35:
                    _, offset = decode_varint(body)
                    keep_alive_id = body[offset : offset + 8]
                    assert len(keep_alive_id) == 8, "short keep-alive id"
                    send_play_packet(
                        sock,
                        18,
                        keep_alive_id,
                        compression_enabled,
                        compression_threshold,
                    )
                    keep_alive_responses += 1

        counts = collections.Counter(packet_id for packet_id, _, _ in packets)
        assert counts[2], f"Login Success missing; packets={packets[:12]}"
        assert counts[40], f"Game Join missing; packets={packets[:20]}"
        assert counts[36], f"Chunk Data missing; packets={packets[:40]}"
        assert counts[35], f"Keep Alive missing; packets={packets[:40]}"
        assert compression_packets, "Set Compression missing"
        assert compressed_packets, "no compressed packet frame received"
        assert keep_alive_responses, "no Keep Alive response sent"
        assert spawn_position == (0.5, 64.0, 0.5), (
            f"unexpected spawn position={spawn_position}; expected (0.5, 64.0, 0.5)"
        )
        expected_chunks = {
            (x, z)
            for x in range(-4, 5)
            for z in range(-4, 5)
            if x * x + z * z <= 16
        }
        assert len(chunk_coordinates) == 49 and set(chunk_coordinates) == expected_chunks, (
            f"visible chunk set mismatch: received={len(chunk_coordinates)}, "
            f"unique={len(set(chunk_coordinates))}, "
            f"missing={sorted(expected_chunks - set(chunk_coordinates))}, "
            f"unexpected={sorted(set(chunk_coordinates) - expected_chunks)}"
        )
        print(
            "LOGIN_AND_CHUNKS_OK "
            f"login_success={counts[2]} game_join={counts[40]} chunk_data={counts[36]} "
            f"spawn_y={spawn_position[1]:g} compression={compression_packets}/"
            f"compressed_packets={compressed_packets} keepalive={keep_alive_responses}"
        )


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=25565)
    parser.add_argument("--timeout", type=float, default=12.0)
    args = parser.parse_args()

    verify_status(args.host, args.port, args.timeout)
    verify_login_and_chunks(args.host, args.port, args.timeout)


if __name__ == "__main__":
    main()

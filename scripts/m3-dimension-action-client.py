#!/usr/bin/env python3
"""Drive two same-coordinate M3 actions across Nether and End on one Protocol 763 connection."""

import argparse
import importlib.util
import json
import socket
import struct
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DIMENSIONS = ("minecraft:the_nether", "minecraft:the_end")
POSITION = (100, 100, 0)
GLASS_STATE_ID = 519
PHASE1_PATH = ROOT / "scripts" / "phase1-smoke.py"


def phase1_module():
    spec = importlib.util.spec_from_file_location("rsfabric_phase1_smoke", PHASE1_PATH)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def validate_report(report):
    if report.get("protocol") != 763 or report.get("dimensionRespawns") != list(DIMENSIONS):
        raise ValueError("Protocol 763 client did not observe the exact Nether-to-End sequence")
    actions = report.get("playerActions")
    if not isinstance(actions, list) or len(actions) != 2:
        raise ValueError("client report must contain exactly two dimension actions")
    for dimension, action in zip(DIMENSIONS, actions, strict=True):
        if (
            action.get("dimension") != dimension
            or action.get("position") != list(POSITION)
            or action.get("initialStateId") != GLASS_STATE_ID
            or action.get("finalStateId") != 0
            or action.get("sameConnection") is not True
        ):
            raise ValueError(f"dimension action does not match its exact receipt target: {action}")
    return report


def client_login(phase1, sock, host, port, username):
    username_bytes = username.encode("ascii")
    login_start = phase1.packet(
        phase1.encode_varint(0)
        + phase1.encode_varint(len(username_bytes))
        + username_bytes
        + b"\x00"
    )
    sock.sendall(phase1.handshake(host, port, 2) + login_start)
    compression_enabled = False
    compression_threshold = None
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        packet_id, body, threshold, _ = phase1.read_play_packet(
            sock, compression_enabled, allow_set_compression=True
        )
        if packet_id == 3 and not compression_enabled:
            if threshold is None or threshold < 0:
                raise ValueError("server sent an invalid Protocol 763 compression threshold")
            compression_enabled = True
            compression_threshold = threshold
            continue
        if packet_id == 4:
            request = phase1.decode_login_plugin_request(body)
            phase1.send_play_packet(
                sock,
                2,
                phase1.encode_varint(request["messageId"]) + b"\x00",
                compression_enabled,
                compression_threshold,
            )
            continue
        if packet_id == 2:
            return compression_enabled, compression_threshold
    raise TimeoutError("Protocol 763 login did not complete")


def play_dimension_action_sequence(host, port, username, timeout):
    phase1 = phase1_module()
    phase1.validate_offline_username(username)
    if not 10 <= timeout <= 240:
        raise ValueError("client timeout must be between 10 and 240 seconds")

    actions = []
    dimensions = []
    current_dimension = "minecraft:overworld"
    current_updates = []
    spawn_position = None
    settings_sent = False
    packet_count = 0
    report = None
    deadline = time.monotonic() + timeout
    with socket.create_connection((host, port), timeout=min(timeout, 10)) as sock:
        sock.settimeout(1.0)
        compression_enabled, compression_threshold = client_login(phase1, sock, host, port, username)
        while time.monotonic() < deadline and len(actions) < len(DIMENSIONS):
            try:
                packet_id, body, threshold, _ = phase1.read_play_packet(
                    sock,
                    compression_enabled,
                    allow_set_compression=False,
                )
            except socket.timeout:
                continue
            if threshold is not None:
                raise ValueError("server changed compression state after login")
            packet_count += 1
            if packet_count > phase1.FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT:
                raise ValueError("Protocol 763 client exceeded its packet-count bound")

            if packet_id == 40 and not settings_sent:
                phase1.send_play_packet(
                    sock,
                    8,
                    phase1.client_settings_payload(),
                    compression_enabled,
                    compression_threshold,
                )
                settings_sent = True
            elif packet_id == phase1.PLAYER_RESPAWN_S2C_PACKET_ID:
                respawn = phase1.decode_player_respawn_dimension(body)
                dimension = respawn["dimension"]
                expected_index = len(dimensions)
                if expected_index >= len(DIMENSIONS) or dimension != DIMENSIONS[expected_index]:
                    raise ValueError(
                        "Protocol 763 Respawn dimension did not match the exact action sequence: "
                        f"observed={dimension} expected_index={expected_index}"
                    )
                dimensions.append(dimension)
                current_dimension = dimension
                current_updates.clear()
            elif packet_id == 60:
                _, offset = phase1.decode_varint(body)
                spawn_position = struct.unpack_from(">ddd", body, offset)
                teleport_id, _ = phase1.decode_varint(body, offset + 33)
                phase1.send_play_packet(
                    sock,
                    0,
                    phase1.encode_varint(teleport_id),
                    compression_enabled,
                    compression_threshold,
                )
            elif packet_id == 35:
                _, offset = phase1.decode_varint(body)
                keep_alive_id = body[offset : offset + 8]
                if len(keep_alive_id) != 8:
                    raise ValueError("Protocol 763 Keep Alive payload is truncated")
                phase1.send_play_packet(
                    sock, 18, keep_alive_id, compression_enabled, compression_threshold
                )
            elif packet_id == 36 and current_dimension in DIMENSIONS:
                _, offset = phase1.decode_varint(body)
                chunk_coordinates = struct.unpack_from(">ii", body, offset)
                target_chunk = (POSITION[0] // 16, POSITION[2] // 16)
                if chunk_coordinates == target_chunk:
                    state_id = phase1.decode_chunk_target_block_state(
                        body, POSITION, current_dimension
                    )
                    current_updates.append(
                        {"packetId": 36, "position": POSITION, "stateId": state_id}
                    )
            elif packet_id == phase1.BLOCK_UPDATE_PACKET_ID and current_dimension in DIMENSIONS:
                update = phase1.decode_block_update(body, POSITION)
                if update is not None:
                    current_updates.append(update)

            if (
                current_dimension in DIMENSIONS
                and current_dimension == DIMENSIONS[len(actions)]
                and spawn_position is not None
                and any(update.get("stateId") == GLASS_STATE_ID for update in current_updates)
            ):
                action = phase1.perform_m3_player_block_break(
                    sock,
                    POSITION,
                    spawn_position,
                    GLASS_STATE_ID,
                    timeout,
                    compression_enabled,
                    compression_threshold,
                    phase1.MAX_RESPONSE_PACKET_COUNT,
                    current_updates,
                    expected_final_state_id=0,
                    action_sequence_start=1 + 3 * len(actions),
                )
                if action.get("finalStateId") != 0:
                    raise ValueError(
                        f"player action failed to produce Air in {current_dimension}: {action}"
                    )
                actions.append(
                    {
                        "dimension": current_dimension,
                        "position": list(POSITION),
                        "initialStateId": GLASS_STATE_ID,
                        "finalStateId": action["finalStateId"],
                        "acknowledgedSequences": action.get("acknowledgedSequences", []),
                        "sameConnection": True,
                    }
                )
                current_updates.clear()

        if len(actions) != len(DIMENSIONS) or dimensions != list(DIMENSIONS):
            raise TimeoutError(
                "Protocol 763 client did not complete both dimension actions: "
                f"respawns={dimensions} actions={[entry['dimension'] for entry in actions]}"
            )
        report = validate_report(
            {
                "protocol": 763,
                "username": username,
                "dimensionRespawns": dimensions,
                "playerActions": actions,
                "sameTcpConnection": True,
                "observedPackets": packet_count,
            }
        )
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--username", default="M3DimAction")
    parser.add_argument("--timeout", type=float, default=120)
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    if args.host != "127.0.0.1":
        raise ValueError("the dimension-action client only connects to the loopback server")
    report = play_dimension_action_sequence(args.host, args.port, args.username, args.timeout)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("M3_DIMENSION_ACTION_SEQUENCE_CLIENT_OK " + json.dumps(report, sort_keys=True))


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
import argparse
import os
import shutil
import socket
import subprocess
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
TARGET = (-73, 70, 138)


def encode_varint(value):
    output = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            byte |= 0x80
        output.append(byte)
        if not value:
            return bytes(output)


def frame(packet_id, payload):
    body = encode_varint(packet_id) + payload
    return encode_varint(len(body)) + body


def block_update(position, state_id=0):
    x, y, z = position
    packed = ((x & 0x3FFFFFF) << 38) | ((z & 0x3FFFFFF) << 12) | (y & 0xFFF)
    return frame(10, packed.to_bytes(8, "big") + encode_varint(state_id))


def free_loopback_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def run_case(preload, fixture, payload, *, mode):
    port = free_loopback_port()
    environment = os.environ.copy()
    environment.pop("RS_FABRIC_M3_TEST_TCP_WRITE_FAULT", None)
    environment.pop("RS_FABRIC_M3_TEST_TCP_WRITE_OBSERVE", None)
    environment.update({
        "LD_PRELOAD": str(preload),
        "RS_FABRIC_M3_TEST_TCP_WRITE_FAULT_PORT": str(port),
        "RS_FABRIC_M3_TEST_TCP_WRITE_FAULT_X": str(TARGET[0]),
        "RS_FABRIC_M3_TEST_TCP_WRITE_FAULT_Y": str(TARGET[1]),
        "RS_FABRIC_M3_TEST_TCP_WRITE_FAULT_Z": str(TARGET[2]),
        "RS_FABRIC_M3_TEST_TCP_WRITE_FAULT_STATE_ID": "0",
    })
    if mode == "fault":
        environment["RS_FABRIC_M3_TEST_TCP_WRITE_FAULT"] = "once"
    elif mode == "observe":
        environment["RS_FABRIC_M3_TEST_TCP_WRITE_OBSERVE"] = "once"
    process = subprocess.Popen(
        [str(fixture), str(port), payload.hex()],
        cwd=ROOT,
        env=environment,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    try:
        ready = process.stdout.readline()
        if not ready.startswith("M3_TCP_FAULT_FIXTURE_READY "):
            raise AssertionError(f"TCP fault fixture did not become ready: {ready!r}")
        with socket.create_connection(("127.0.0.1", port), timeout=5) as client:
            client.settimeout(5)
            observed = bytearray()
            while True:
                chunk = client.recv(65536)
                if not chunk:
                    break
                observed.extend(chunk)
        stdout_tail, stderr = process.communicate(timeout=5)
    except BaseException:
        process.kill()
        process.communicate()
        raise

    target_frame = block_update(TARGET)
    target_start = payload.find(target_frame)
    target_matches = target_start >= 0
    if mode == "fault" and target_matches:
        preceding = payload[:target_start]
        frame_length = len(target_frame) - 1  # This fixture's Block Update body is shorter than 128 bytes.
        prefix_length = len(encode_varint(frame_length)) + len(encode_varint(10))
        # Block Update packet ID 10 is a single-byte VarInt in Protocol 763.
        expected_prefix = preceding + target_frame[:prefix_length]
        if bytes(observed) != expected_prefix:
            raise AssertionError(
                f"partial TCP frame mismatch: expected={expected_prefix.hex()} observed={bytes(observed).hex()}"
            )
        if "RS_FABRIC_M3_TCP_WRITE_FAULT_PARTIAL " not in stderr:
            raise AssertionError(f"partial-write marker missing from stderr: {stderr!r}")
        if "RS_FABRIC_M3_TCP_WRITE_FAULT_SHUTDOWN " not in stderr:
            raise AssertionError(f"partial-write TCP shutdown marker missing from stderr: {stderr!r}")
        if "RS_FABRIC_M3_TCP_WRITE_FAULT_KERNEL_EPIPE " not in stderr:
            raise AssertionError(f"fail-closed EPIPE marker missing from stderr: {stderr!r}")
        if "M3_TCP_FAULT_FIXTURE_EPIPE " not in stdout_tail:
            raise AssertionError(f"fixture did not observe EPIPE: {stdout_tail!r}")
        if process.returncode != 6:
            raise AssertionError(f"partial-write fixture exit code was {process.returncode}: {stdout_tail!r}")
    elif mode == "observe" and target_matches:
        markers = [
            line for line in stderr.splitlines()
            if line.startswith("RS_FABRIC_M3_TCP_WRITE_OBSERVED ")
        ]
        expected_fields = (
            f"position={TARGET[0]},{TARGET[1]},{TARGET[2]} state_id=0 packet_id=10 "
            f"frame_offset={target_start} frame_bytes={len(target_frame)} "
            f"actual_bytes={len(payload)} frame_fully_written=true frame_hex={target_frame.hex()}"
        )
        if bytes(observed) != payload:
            raise AssertionError(
                f"observed TCP write changed bytes: expected={payload.hex()} observed={bytes(observed).hex()}"
            )
        if len(markers) != 1 or expected_fields not in markers[0]:
            raise AssertionError(
                f"exact successful TCP Block Update observation missing or malformed: {markers!r}"
            )
        if "RS_FABRIC_M3_TCP_WRITE_FAULT_" in stderr:
            raise AssertionError(f"observation-only mode emitted a fault marker: {stderr!r}")
        if "M3_TCP_FAULT_FIXTURE_COMPLETE " not in stdout_tail or process.returncode != 0:
            raise AssertionError(f"observation fixture did not finish normally: {process.returncode} {stdout_tail!r}")
    else:
        if bytes(observed) != payload:
            raise AssertionError(f"pass-through TCP write was changed: expected={payload.hex()} observed={bytes(observed).hex()}")
        if "RS_FABRIC_M3_TCP_WRITE_FAULT_" in stderr:
            raise AssertionError(f"pass-through TCP write emitted a fault marker: {stderr!r}")
        if "RS_FABRIC_M3_TCP_WRITE_OBSERVED " in stderr:
            raise AssertionError(f"nonmatching TCP write emitted an observation marker: {stderr!r}")
        if "M3_TCP_FAULT_FIXTURE_COMPLETE " not in stdout_tail or process.returncode != 0:
            raise AssertionError(f"pass-through fixture did not finish normally: {process.returncode} {stdout_tail!r}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--build-dir", type=Path, required=True)
    arguments = parser.parse_args()
    build_dir = arguments.build_dir.resolve()
    build_dir.mkdir(parents=True, exist_ok=True)
    source = ROOT / "scripts" / "test" / "m3-player-block-update-write-fault-preload.c"
    fixture_source = ROOT / "scripts" / "test" / "m3-tcp-write-fault-fixture.c"
    preload = build_dir / "m3-player-block-update-write-fault-preload.so"
    fixture = build_dir / "m3-tcp-write-fault-fixture"
    compiler = shutil.which(os.environ.get("CC", "cc"))
    if compiler is None:
        raise RuntimeError("M3 TCP write-fault fixture requires a C compiler")
    subprocess.run(
        [compiler, "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror", "-fPIC", "-shared", str(source), "-o", str(preload)],
        check=True,
    )
    subprocess.run(
        [compiler, "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror", str(fixture_source), "-o", str(fixture)],
        check=True,
    )

    preceding = frame(1, b"fixture-prefix")
    matching_payload = preceding + block_update(TARGET)
    different_position = preceding + block_update((TARGET[0] + 1, TARGET[1], TARGET[2]))
    different_state = preceding + block_update(TARGET, state_id=1)
    different_packet = preceding + frame(11, b"not-a-block-update")
    run_case(preload, fixture, matching_payload, mode="fault")
    run_case(preload, fixture, different_position, mode="fault")
    run_case(preload, fixture, different_state, mode="fault")
    run_case(preload, fixture, different_packet, mode="fault")
    run_case(preload, fixture, matching_payload, mode="observe")
    run_case(preload, fixture, different_position, mode="observe")
    run_case(preload, fixture, different_state, mode="observe")
    run_case(preload, fixture, different_packet, mode="observe")
    print("M3_TCP_WRITE_PRELOAD_TESTS_PASSED cases=8 matched=2 nonmatching=6")


if __name__ == "__main__":
    main()

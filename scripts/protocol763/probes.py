"""Exercise bounded malformed Protocol 763 inputs against a live server."""

import contextlib
import hashlib
import socket
import time
import zlib
from dataclasses import dataclass

from protocol763.options import validate_offline_username
from protocol763.packets import (
    CLIENT_SETTINGS_PACKET_ID,
    LOGIN_PLUGIN_RESPONSE_PACKET_ID,
    client_settings_payload,
    decode_login_plugin_request,
)
from protocol763.wire import (
    MAX_DECOMPRESSED_PACKET_BYTES,
    Body,
    Connection,
    Report,
    SetCompression,
    encode_varint,
    handshake,
    login_start,
    packet,
    protocol_string,
    validate_probe_timeout,
)

MAX_DRAINED_RESPONSE_BYTES = 8 * 1024 * 1024
MAX_INVALID_PACKET_PROBE_SECONDS = 5.0
PLAY_CUSTOM_PAYLOAD_PACKET_ID = 0x0D
CUSTOM_PAYLOAD_CHANNEL = "minecraft:brand"
MAX_CUSTOM_PAYLOAD_BYTES = 32_767
# What a hostile or dead server can make the client raise; recorded as the case outcome.
PROBE_FAILURES = (OSError, EOFError, ValueError, RuntimeError)


def build_compressed_length_mismatch_frame(threshold: int) -> tuple[bytes, Report]:
    """A frame whose only defect is its declared uncompressed length.

    The custom-payload decoder consumes every remaining byte, so a valid brand string keeps the
    parser's trailing-data check from closing the connection for another reason.
    """
    if threshold < 0:
        raise ValueError("compression threshold must be a nonnegative integer")
    if threshold >= MAX_DECOMPRESSED_PACKET_BYTES:
        raise ValueError("compression threshold exceeds the bounded protocol probe size")
    prefix = encode_varint(PLAY_CUSTOM_PAYLOAD_PACKET_ID) + protocol_string(CUSTOM_PAYLOAD_CHANNEL)
    brand_length = max(0, threshold + 1 - len(prefix) - 5)
    while len(prefix) + len(encode_varint(brand_length)) + brand_length <= threshold:
        brand_length += 1
    brand = encode_varint(brand_length) + b"A" * brand_length
    uncompressed = prefix + brand
    if len(uncompressed) > MAX_DECOMPRESSED_PACKET_BYTES:
        raise ValueError("compression threshold exceeds the bounded protocol probe size")
    if len(brand) > MAX_CUSTOM_PAYLOAD_BYTES:
        raise ValueError("compression threshold exceeds the bounded custom-payload size")
    declared = len(uncompressed) + 1
    compressed = zlib.compress(uncompressed)
    return packet(encode_varint(declared) + compressed), {
        "compressionThreshold": threshold,
        "playPacketId": PLAY_CUSTOM_PAYLOAD_PACKET_ID,
        "customPayloadChannel": CUSTOM_PAYLOAD_CHANNEL,
        "brandPayloadBytes": brand_length,
        "customPayloadDataBytes": len(brand),
        "actualUncompressedBytes": len(uncompressed),
        "declaredUncompressedBytes": declared,
        "compressedBytes": len(compressed),
        "compressedSha256": hashlib.sha256(compressed).hexdigest(),
    }


@dataclass(frozen=True)
class CloseObservation:
    closed: bool
    response_bytes: int
    signal: str
    seconds: float

    def report(self) -> Report:
        return {
            "serverClosedConnection": self.closed,
            "closeSignal": self.signal,
            "responseBytesObserved": self.response_bytes,
            "observationSeconds": round(self.seconds, 3),
        }


def _observe_close(sock: socket.socket, timeout: float) -> CloseObservation:
    started = time.monotonic()
    deadline = started + timeout
    received = 0

    def observed(signal: str, *, closed: bool = False) -> CloseObservation:
        return CloseObservation(closed, received, signal, time.monotonic() - started)

    while time.monotonic() < deadline:
        sock.settimeout(max(0.001, deadline - time.monotonic()))
        try:
            block = sock.recv(4096)
        except (ConnectionResetError, ConnectionAbortedError):
            return observed("reset", closed=True)
        except TimeoutError:
            return observed("timeout")
        if not block:
            return observed("eof", closed=True)
        received += len(block)
        if received > MAX_DRAINED_RESPONSE_BYTES:
            return observed("response-volume-limit")
    return observed("timeout")


def _send_and_observe(sock: socket.socket, payload: bytes, timeout: float, *, half_close: bool = False) -> Report:
    try:
        sock.sendall(payload)
    except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError) as error:
        return {"error": f"{type(error).__name__}: {error}", "closeSignal": "send-error"}
    if half_close:
        with contextlib.suppress(OSError):
            sock.shutdown(socket.SHUT_WR)
    return _observe_close(sock, min(timeout, MAX_INVALID_PACKET_PROBE_SECONDS)).report()


@dataclass(frozen=True)
class RawProbe:
    name: str
    payload: bytes
    half_close: bool = False


def _probe_raw(host: str, port: int, timeout: float, probe: RawProbe) -> Report:
    result: Report = {
        "name": probe.name,
        "inputBytes": len(probe.payload),
        "inputSha256": hashlib.sha256(probe.payload).hexdigest(),
        "serverClosedConnection": False,
    }
    try:
        with socket.create_connection((host, port), timeout=timeout) as sock:
            sock.settimeout(timeout)
            result.update(_send_and_observe(sock, probe.payload, timeout, half_close=probe.half_close))
    except PROBE_FAILURES as error:
        result["error"] = f"{type(error).__name__}: {error}"
    return result


def _login_until_compression(sock: socket.socket, host: str, port: int, username: str) -> int:
    """Log in far enough that the next frame is a compressed Play packet; return the threshold."""
    validate_offline_username(username)
    timeout = sock.gettimeout() or MAX_INVALID_PACKET_PROBE_SECONDS
    conn = Connection(sock)
    sock.sendall(handshake(host, port, 2) + login_start(username))
    deadline = time.monotonic() + timeout
    logged_in = False
    while time.monotonic() < deadline:
        sock.settimeout(max(0.001, deadline - time.monotonic()))
        match conn.read_frame(allow_set_compression=conn.threshold is None):
            case SetCompression(threshold):
                if threshold < 0:
                    raise RuntimeError("server sent an invalid or duplicate Set Compression packet")
                conn.threshold = threshold
            case Body(packet_id=4, data=data):
                request = decode_login_plugin_request(data)
                conn.send(LOGIN_PLUGIN_RESPONSE_PACKET_ID, encode_varint(request.message_id) + b"\x00")
            case Body(packet_id=2):
                if conn.threshold is None:
                    raise RuntimeError("server completed login without negotiating compression")
                logged_in = True
            case Body(packet_id=40) if logged_in and conn.threshold is not None:
                # Wait for Game Join before writing a Play packet, so the server's login-thread
                # transition cannot race the malformed input.
                conn.send(CLIENT_SETTINGS_PACKET_ID, client_settings_payload())
                return conn.threshold
            case Body(packet_id=0):
                raise RuntimeError("server disconnected during malformed-compression setup")
            case Body(packet_id=other) if not logged_in:
                raise RuntimeError(f"unexpected login packet {other} during compression setup")
            case _:
                pass
    raise TimeoutError("server did not complete compression negotiation and enter Play for the invalid-length probe")


def _probe_compression(host: str, port: int, timeout: float, username: str) -> Report:
    result: Report = {
        "name": "compressed-packet-uncompressed-length-mismatch",
        "serverClosedConnection": False,
        "observationTimeoutSeconds": min(timeout, MAX_INVALID_PACKET_PROBE_SECONDS),
    }
    try:
        with socket.create_connection((host, port), timeout=timeout) as sock:
            sock.settimeout(timeout)
            frame, details = build_compressed_length_mismatch_frame(
                _login_until_compression(sock, host, port, username)
            )
            result.update(details, inputBytes=len(frame), inputSha256=hashlib.sha256(frame).hexdigest())
            result.update(_send_and_observe(sock, frame, timeout))
    except PROBE_FAILURES as error:
        result["error"] = f"{type(error).__name__}: {error}"
    return result


def run_invalid_packet_probes(host: str, port: int, timeout: float, *, cycle: int = 1) -> Report:
    validate_probe_timeout(timeout)
    if host != "127.0.0.1" or not 1 <= port <= 65535:
        raise ValueError("invalid-packet probes must target a valid loopback server")
    if cycle < 1:
        raise ValueError("probe cycle must be a positive integer")
    unknown_login = handshake(host, port, 2) + packet(encode_varint(3))
    raw = (
        RawProbe("overlong-frame-length-varint", b"\x80\x80\x80\x80\x80\x00"),
        RawProbe("truncated-frame-after-finite-length", b"\x05\x00", half_close=True),
        RawProbe("unknown-login-packet-id-3-before-login-start", unknown_login),
    )
    cases = [_probe_raw(host, port, timeout, probe) for probe in raw]
    cases.append(_probe_compression(host, port, timeout, f"M2Bad{cycle}Cmp"))
    return {
        "protocol": 763,
        "cycle": cycle,
        "timeoutSeconds": timeout,
        "cases": cases,
        "allRejected": all(case.get("serverClosedConnection") is True for case in cases),
        "allOutcomesObserved": all(
            case.get("closeSignal") in ("eof", "reset", "timeout") and not case.get("error") for case in cases
        ),
        "compressionMismatchObservationSeconds": min(timeout, MAX_INVALID_PACKET_PROBE_SECONDS),
        "scope": "connection rejection only; process health is verified by the caller's subsequent normal login",
    }

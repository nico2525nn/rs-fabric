"""Exercise bounded malformed Protocol 763 inputs against a live server."""

import hashlib
import socket
import time
import zlib


MAX_RECORDED_RESPONSE_BYTES = 64 * 1024
MAX_INVALID_PACKET_PROBE_SECONDS = 5.0


def build_compressed_length_mismatch_frame(probe, threshold):
    if not isinstance(threshold, int) or isinstance(threshold, bool) or threshold < 0:
        raise ValueError("compression threshold must be a nonnegative integer")
    # A Play Teleport Confirm packet needs a packet ID and one VarInt field.
    actual_length = max(threshold + 1, 2)
    if actual_length > probe.MAX_DECOMPRESSED_PACKET_BYTES:
        raise ValueError("compression threshold exceeds the bounded protocol probe size")

    # Play Teleport Confirm with harmless bounded padding. The declared
    # uncompressed size is deliberately one byte larger than the zlib payload.
    uncompressed = probe.encode_varint(0) + probe.encode_varint(0)
    uncompressed += bytes(actual_length - len(uncompressed))
    declared_length = len(uncompressed) + 1
    compressed = zlib.compress(uncompressed)
    wire_body = probe.encode_varint(declared_length) + compressed
    frame = probe.encode_varint(len(wire_body)) + wire_body
    return frame, {
        "compressionThreshold": threshold,
        "actualUncompressedBytes": len(uncompressed),
        "declaredUncompressedBytes": declared_length,
        "compressedBytes": len(compressed),
        "compressedSha256": hashlib.sha256(compressed).hexdigest(),
    }


def _wait_for_server_close(sock, timeout):
    deadline = time.monotonic() + timeout
    response_bytes = 0
    while time.monotonic() < deadline:
        remaining = deadline - time.monotonic()
        sock.settimeout(max(0.001, remaining))
        try:
            block = sock.recv(
                min(4096, MAX_RECORDED_RESPONSE_BYTES + 1 - response_bytes)
            )
        except (ConnectionResetError, ConnectionAbortedError):
            return True, response_bytes, "reset"
        except socket.timeout:
            return False, response_bytes, "timeout"
        if not block:
            return True, response_bytes, "eof"
        response_bytes += len(block)
        if response_bytes > MAX_RECORDED_RESPONSE_BYTES:
            return False, response_bytes, "response-limit-exceeded"
    return False, response_bytes, "timeout"


def _send_and_require_close(host, port, timeout, name, payload, *, shutdown_write=False):
    result = {
        "name": name,
        "inputBytes": len(payload),
        "inputSha256": hashlib.sha256(payload).hexdigest(),
        "serverClosedConnection": False,
    }
    try:
        with socket.create_connection((host, port), timeout=timeout) as sock:
            sock.settimeout(timeout)
            try:
                sock.sendall(payload)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError) as error:
                result["error"] = f"{type(error).__name__}: {error}"
                result["closeSignal"] = "send-error"
                return result
            if shutdown_write:
                try:
                    sock.shutdown(socket.SHUT_WR)
                except OSError:
                    pass
            closed, response_bytes, signal = _wait_for_server_close(
                sock, min(timeout, MAX_INVALID_PACKET_PROBE_SECONDS)
            )
            result["serverClosedConnection"] = closed
            result["closeSignal"] = signal
            result["responseBytesBeforeClose"] = response_bytes
    except Exception as error:
        result["error"] = f"{type(error).__name__}: {error}"
    return result


def _login_start(probe, username):
    probe.validate_offline_username(username)
    username_bytes = username.encode("ascii")
    return probe.packet(
        probe.encode_varint(0)
        + probe.encode_varint(len(username_bytes))
        + username_bytes
        + b"\x00"
    )


def _login_until_compression(probe, sock, host, port, username, timeout):
    sock.settimeout(timeout)
    sock.sendall(probe.handshake(host, port, 2) + _login_start(probe, username))
    compression_enabled = False
    compression_threshold = None
    deadline = time.monotonic() + timeout
    saw_compression = False
    while time.monotonic() < deadline:
        sock.settimeout(max(0.001, deadline - time.monotonic()))
        packet_id, body, threshold, _compressed = probe.read_play_packet(
            sock, compression_enabled
        )
        if packet_id == 3:
            if compression_enabled or threshold is None or threshold < 0:
                raise RuntimeError("server sent an invalid or duplicate Set Compression packet")
            compression_enabled = True
            compression_threshold = threshold
            saw_compression = True
        elif packet_id == 4:
            if body is None:
                raise RuntimeError("server sent an empty login plugin request")
            request = probe.decode_login_plugin_request(body)
            probe.send_play_packet(
                sock,
                2,
                probe.encode_varint(request["messageId"]) + b"\x00",
                compression_enabled,
                compression_threshold,
            )
        elif packet_id == 2:
            if not saw_compression:
                raise RuntimeError("server completed login without negotiating compression")
            return compression_threshold
        elif packet_id == 0:
            raise RuntimeError("server disconnected during malformed-compression setup")
        else:
            raise RuntimeError(f"unexpected login packet {packet_id} during compression setup")
    raise TimeoutError(
        "server did not complete compression negotiation for the invalid-length probe"
    )


def run_invalid_packet_probes(probe, host, port, timeout, *, cycle=1):
    probe.validate_probe_timeout(timeout)
    if (
        host != "127.0.0.1"
        or not isinstance(port, int)
        or isinstance(port, bool)
        or not 1 <= port <= 65535
    ):
        raise ValueError("invalid-packet probes must target a valid loopback server")
    if not isinstance(cycle, int) or isinstance(cycle, bool) or cycle < 1:
        raise ValueError("probe cycle must be a positive integer")
    prefix = f"M2Bad{cycle}"
    malformed_varint = _send_and_require_close(
        host,
        port,
        timeout,
        "overlong-frame-length-varint",
        b"\x80\x80\x80\x80\x80\x00",
    )
    truncated = _send_and_require_close(
        host,
        port,
        timeout,
        "truncated-frame-after-finite-length",
        b"\x05\x00",
        shutdown_write=True,
    )
    unexpected_login = _send_and_require_close(
        host,
        port,
        timeout,
        "login-acknowledgement-before-login-start",
        probe.handshake(host, port, 2) + probe.packet(probe.encode_varint(3)),
    )

    compression = {
        "name": "compressed-packet-uncompressed-length-mismatch",
        "serverClosedConnection": False,
    }
    try:
        with socket.create_connection((host, port), timeout=timeout) as sock:
            threshold = _login_until_compression(
                probe,
                sock,
                host,
                port,
                f"{prefix}Cmp",
                timeout,
            )
            frame, details = build_compressed_length_mismatch_frame(probe, threshold)
            compression.update(details)
            compression["inputBytes"] = len(frame)
            compression["inputSha256"] = hashlib.sha256(frame).hexdigest()
            try:
                sock.sendall(frame)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError) as error:
                compression["error"] = f"{type(error).__name__}: {error}"
                compression["closeSignal"] = "send-error"
            else:
                closed, response_bytes, signal = _wait_for_server_close(
                    sock, min(timeout, MAX_INVALID_PACKET_PROBE_SECONDS)
                )
                compression["serverClosedConnection"] = closed
                compression["closeSignal"] = signal
                compression["responseBytesBeforeClose"] = response_bytes
    except Exception as error:
        compression["error"] = f"{type(error).__name__}: {error}"

    cases = [malformed_varint, truncated, unexpected_login, compression]
    return {
        "protocol": 763,
        "cycle": cycle,
        "timeoutSeconds": timeout,
        "cases": cases,
        "allRejected": len(cases) == 4 and all(
            case.get("serverClosedConnection") is True for case in cases
        ),
        "scope": "connection rejection only; process health is verified by the caller's subsequent normal login",
    }

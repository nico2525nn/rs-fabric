#!/usr/bin/env python3
"""Exercise an installed Fabric server through the ordinary RS-Fabric launcher."""

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import queue
import re
import socket
import struct
import subprocess
import threading
import time
import uuid
import zlib
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SCRIPT_DIRECTORY = ROOT / "scripts"
FIXTURE_MARKER = ".rs-fabric-goal-m1-fixture"
FIXTURE_MARKER_CONTENT = "rs-fabric-goal-m1-fixture-v1\n"
PLAYER_NAME = "M1Player"
# Load the probe chunk explicitly; a generated world's spawn is seed-dependent.
BLOCK_POSITION = "512 90 -768"
BLOCK_ID = "minecraft:diamond_block"
BLOCK_RESET_ID = "minecraft:emerald_block"
BLOCK_OBSERVATION = "RS_FABRIC_M1_BLOCK_PRESENT"
FABRIC_API_VERSION = "0.92.12+1.20.1"
FABRIC_API_SHA256 = "4197ff4fbdac13cffccd267c1bc59e9fbabb2b5683a9d5f8023f4b5ea16a1c1e"
FRONTEND_MOD_FILENAME = "rs-fabric-frontend-0.1.0.jar"
MAX_PACKET_BYTES = 8 * 1024 * 1024


def encode_varint(value):
    value &= 0xFFFFFFFF
    encoded = bytearray()
    while True:
        part = value & 0x7F
        value >>= 7
        if value:
            part |= 0x80
        encoded.append(part)
        if not value:
            return bytes(encoded)


def decode_varint(data, offset=0):
    value = shift = 0
    while True:
        if offset >= len(data):
            raise EOFError("short Minecraft VarInt")
        part = data[offset]
        offset += 1
        value |= (part & 0x7F) << shift
        if not part & 0x80:
            if shift == 28 and part > 0x0F:
                raise ValueError("Minecraft VarInt exceeds 32 bits")
            return value, offset
        shift += 7
        if shift >= 35:
            raise ValueError("Minecraft VarInt is too long")


def read_exact(sock, size):
    if size < 0 or size > MAX_PACKET_BYTES:
        raise ValueError(f"invalid Minecraft packet length: {size}")
    data = bytearray()
    while len(data) < size:
        part = sock.recv(size - len(data))
        if not part:
            raise EOFError(f"Minecraft connection closed after {len(data)} of {size} bytes")
        data.extend(part)
    return bytes(data)


def read_socket_varint(sock):
    encoded = bytearray()
    while len(encoded) < 5:
        encoded.extend(read_exact(sock, 1))
        if not encoded[-1] & 0x80:
            return decode_varint(encoded)[0]
    raise ValueError("Minecraft frame length VarInt is too long")


def frame(payload):
    return encode_varint(len(payload)) + payload


def handshake(host, port, next_state):
    encoded_host = host.encode("utf-8")
    payload = (
        encode_varint(0)
        + encode_varint(763)
        + encode_varint(len(encoded_host))
        + encoded_host
        + struct.pack(">H", port)
        + encode_varint(next_state)
    )
    return frame(payload)


def read_status(sock, port):
    sock.sendall(handshake("127.0.0.1", port, 1) + frame(encode_varint(0)))
    response = read_exact(sock, read_socket_varint(sock))
    packet_id, offset = decode_varint(response)
    size, offset = decode_varint(response, offset)
    if packet_id != 0 or offset + size != len(response):
        raise RuntimeError("Minecraft status response has an invalid packet shape")
    status = json.loads(response[offset : offset + size].decode("utf-8"))
    if status.get("version", {}).get("name") != "1.20.1" or status["version"].get("protocol") != 763:
        raise RuntimeError(f"installed server did not report Minecraft 1.20.1 / protocol 763: {status}")
    return status


def read_packet(sock, compression_threshold):
    wire = read_exact(sock, read_socket_varint(sock))
    if compression_threshold is None:
        packet_id, offset = decode_varint(wire)
        if packet_id == 3:
            threshold, _ = decode_varint(wire, offset)
            return packet_id, None, threshold
        return packet_id, wire[offset:], None

    data_length, offset = decode_varint(wire)
    body = wire[offset:] if data_length == 0 else zlib.decompress(wire[offset:])
    if data_length and len(body) != data_length:
        raise RuntimeError("Minecraft compressed packet length did not match its frame")
    packet_id, offset = decode_varint(body)
    return packet_id, body[offset:], None


def send_packet(sock, packet_id, payload, compression_threshold):
    body = encode_varint(packet_id) + payload
    if compression_threshold is not None:
        body = (
            encode_varint(len(body)) + zlib.compress(body)
            if len(body) >= compression_threshold
            else b"\x00" + body
        )
    sock.sendall(frame(body))


def client_settings_payload():
    language = b"en_us"
    return (
        encode_varint(len(language))
        + language
        + struct.pack("b", 10)  # view distance
        + encode_varint(0)  # chat visibility: enabled
        + b"\x01"  # chat colors
        + b"\x7f"  # skin parts
        + encode_varint(1)  # main arm: right
        + b"\x00"  # text filtering
        + b"\x01"  # server listing
    )


def connect_client(host, port, username=PLAYER_NAME):
    sock = socket.create_connection((host, port), timeout=10)
    sock.settimeout(30)
    encoded_name = username.encode("utf-8")
    login_start = frame(
        encode_varint(0) + encode_varint(len(encoded_name)) + encoded_name + b"\x00"
    )
    sock.sendall(handshake(host, port, 2) + login_start)

    compression_threshold = None
    login_succeeded = False
    deadline = time.monotonic() + 45
    try:
        while time.monotonic() < deadline:
            packet_id, payload, threshold = read_packet(sock, compression_threshold)
            if packet_id == 3:
                compression_threshold = threshold
            elif packet_id == 0 and not login_succeeded:
                raise RuntimeError(
                    "Minecraft rejected the protocol-763 login: "
                    + (payload or b"").decode("utf-8", errors="replace")
                )
            elif packet_id == 4 and not login_succeeded:
                message_id, _ = decode_varint(payload or b"")
                send_packet(sock, 2, encode_varint(message_id) + b"\x00", compression_threshold)
            elif packet_id == 2 and not login_succeeded:
                login_succeeded = True
            elif packet_id == 40 and login_succeeded:
                send_packet(sock, 8, client_settings_payload(), compression_threshold)
                # The server does not accept gameplay commands until the client confirms its
                # initial server-authoritative position. Protocol 763 sends it as packet 0x3c.
                position_deadline = time.monotonic() + 15
                while time.monotonic() < position_deadline:
                    position_id, position_payload, _ = read_packet(sock, compression_threshold)
                    if position_id == 60:
                        if len(position_payload) < 33:
                            raise RuntimeError("Minecraft initial position packet is truncated")
                        teleport_id, _ = decode_varint(position_payload, 33)
                        send_packet(sock, 0, encode_varint(teleport_id), compression_threshold)
                        break
                else:
                    raise TimeoutError("Minecraft did not send the initial authoritative position")
                print(f"CLIENT_LOGIN_AND_GAME_JOIN_OK username={username}")
                return sock, compression_threshold
    except Exception:
        sock.close()
        raise
    sock.close()
    raise TimeoutError("Minecraft did not complete protocol-763 login and Game Join")


def send_server_command(server, command):
    if server.process.poll() is not None:
        raise RuntimeError(f"Minecraft exited before server command {command!r}")
    server.process.stdin.write(command + "\n")
    server.process.stdin.flush()


def run_server_command(server, command, expected_server_text, timeout=10):
    expected_values = (
        (expected_server_text,)
        if isinstance(expected_server_text, str)
        else tuple(expected_server_text)
    )
    first_new_line = len(server.lines)
    send_server_command(server, command)
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if any(
            expected in line
            for line in server.lines[first_new_line:]
            for expected in expected_values
        ):
            print(f"MINECRAFT_SERVER_COMMAND_OK command={command!r}")
            return
        if server.process.poll() is not None:
            raise RuntimeError(f"Minecraft exited while running server command {command!r}")
        time.sleep(0.05)
    raise TimeoutError(f"Minecraft did not confirm server command {command!r}")


def wait_for_probe_chunk_state(server, marker, loaded, retry_interval=0.5, timeout=30):
    if retry_interval <= 0:
        raise ValueError("probe chunk check retry interval must be positive")
    state = "loaded" if loaded else "unloaded"
    condition = "if" if loaded else "unless"
    command = f"execute {condition} loaded {BLOCK_POSITION} run say {marker}"
    first_new_line = len(server.lines)
    deadline = time.monotonic() + timeout
    next_attempt = 0.0
    while time.monotonic() < deadline:
        if any(marker in line for line in server.lines[first_new_line:]):
            print(f"MINECRAFT_PROBE_CHUNK_STATE_CONFIRMED state={state} position={BLOCK_POSITION}")
            return
        if server.process.poll() is not None:
            raise RuntimeError(f"Minecraft exited before the persistence probe chunk became {state}")
        now = time.monotonic()
        if now >= next_attempt:
            send_server_command(server, command)
            next_attempt = now + retry_interval
        time.sleep(0.05)
    raise TimeoutError(f"Minecraft did not confirm the persistence probe position was {state}: {BLOCK_POSITION!r}")


def probe_chunk_coordinates(block_position=BLOCK_POSITION):
    try:
        x, _y, z = (int(part) for part in block_position.split())
    except (AttributeError, TypeError, ValueError) as error:
        raise ValueError(f"invalid three-coordinate block position: {block_position!r}") from error
    return x // 16, z // 16


def probe_region_coordinates(block_position=BLOCK_POSITION):
    chunk_x, chunk_z = probe_chunk_coordinates(block_position)
    return chunk_x // 32, chunk_z // 32


def probe_region_file_name(block_position=BLOCK_POSITION):
    region_x, region_z = probe_region_coordinates(block_position)
    return f"r.{region_x}.{region_z}.mca"


def probe_chunk_origin_coordinates(block_position=BLOCK_POSITION):
    chunk_x, chunk_z = probe_chunk_coordinates(block_position)
    return chunk_x * 16, chunk_z * 16


def ensure_probe_chunk_loaded(server, cycle, retry_interval=0.5, timeout=30):
    chunk_x, chunk_z = probe_chunk_coordinates()
    block_x, block_z = probe_chunk_origin_coordinates()
    unloaded_marker = f"RS_FABRIC_M1_PROBE_CHUNK_UNLOADED_{cycle}"
    send_server_command(server, f"forceload remove {block_x} {block_z}")
    wait_for_probe_chunk_state(
        server,
        unloaded_marker,
        loaded=False,
        retry_interval=retry_interval,
        timeout=timeout,
    )
    send_server_command(server, f"forceload add {block_x} {block_z}")
    print(f"MINECRAFT_PROBE_CHUNK_FORCELOAD_REQUESTED chunk={chunk_x},{chunk_z}")
    loaded_marker = f"RS_FABRIC_M1_PROBE_CHUNK_LOADED_{cycle}"
    wait_for_probe_chunk_state(
        server,
        loaded_marker,
        loaded=True,
        retry_interval=retry_interval,
        timeout=timeout,
    )
    return loaded_marker


def free_loopback_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def set_properties(path, updates):
    lines = path.read_text(encoding="utf-8").splitlines()
    remaining = dict(updates)
    output = []
    for line in lines:
        key, separator, _ = line.partition("=")
        if separator and key in remaining:
            output.append(f"{key}={remaining.pop(key)}")
        else:
            output.append(line)
    output.extend(f"{key}={value}" for key, value in remaining.items())
    path.write_text("\n".join(output) + "\n", encoding="utf-8")


def offline_player_uuid(username):
    digest = hashlib.md5(f"OfflinePlayer:{username}".encode("utf-8")).digest()
    return uuid.UUID(bytes=digest, version=3)


def sha256_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as content:
        while chunk := content.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def stage_fixture_mod(source, mods_directory, target_name, expected_sha256=None):
    source = source.resolve(strict=True)
    digest = sha256_file(source)
    if expected_sha256 is not None and digest != expected_sha256:
        raise RuntimeError(f"pinned mod digest mismatch for {source}: {digest}")
    target = mods_directory / target_name
    if target.is_symlink():
        raise RuntimeError(f"refusing to use a symlinked fixture mod path: {target}")
    if target.exists():
        if not target.is_file() or sha256_file(target) != digest:
            raise RuntimeError(f"fixture mod already exists with different bytes: {target}")
        return digest
    target.write_bytes(source.read_bytes())
    if sha256_file(target) != digest:
        raise RuntimeError(f"staged fixture mod did not preserve the pinned bytes: {target}")
    return digest


def stage_marked_frontend_fixture_mod(source, game_directory):
    """Refresh the frontend only in an explicitly marked disposable fixture."""
    game_directory = Path(game_directory).resolve(strict=True)
    marker = game_directory / FIXTURE_MARKER
    if (
        marker.is_symlink()
        or not marker.is_file()
        or marker.read_text(encoding="utf-8") != FIXTURE_MARKER_CONTENT
    ):
        raise RuntimeError("refusing to refresh the frontend mod outside the marked M1 fixture")
    mods_directory = game_directory / "mods"
    if mods_directory.is_symlink() or not mods_directory.is_dir():
        raise RuntimeError("marked M1 fixture mods directory is missing or unsafe")

    target = mods_directory / FRONTEND_MOD_FILENAME
    for candidate in mods_directory.glob("rs-fabric-frontend-*.jar"):
        if candidate.is_symlink() or not candidate.is_file():
            raise RuntimeError(f"refusing unsafe frontend mod path in the M1 fixture: {candidate}")
        if candidate.name != FRONTEND_MOD_FILENAME:
            raise RuntimeError(f"unexpected frontend mod version in the M1 fixture: {candidate}")

    source = Path(source).resolve(strict=True)
    source_digest = sha256_file(source)
    if target.exists() and sha256_file(target) != source_digest:
        target.unlink()
    return stage_fixture_mod(source, mods_directory, FRONTEND_MOD_FILENAME)


def verify_mixin_observer_report(log_text):
    marker = "RS_FABRIC_CLASS_OBSERVATION_OUTPUT path="
    report_path = next(
        (Path(line.split(marker, 1)[1]) for line in log_text.splitlines() if marker in line),
        None,
    )
    if report_path is None or not report_path.is_file():
        raise RuntimeError("FullJava shutdown did not publish its post-Mixin observer report")
    report = json.loads(report_path.read_text(encoding="utf-8"))
    if report.get("schemaVersion") != 1 or report.get("observer") != "java.lang.instrument.ClassFileTransformer":
        raise RuntimeError(f"unexpected post-Mixin observer report schema: {report_path}")
    if report.get("probeClass") != "net/minecraft/server/MinecraftServer" or not report.get("probeMarkerObserved"):
        raise RuntimeError(f"the real MinecraftServer class did not carry the post-Mixin marker: {report_path}")
    if not report.get("capturedClassCount"):
        raise RuntimeError(f"the post-Mixin observer captured no Minecraft classes: {report_path}")
    print(f"REAL_FABRIC_MIXIN_OBSERVER_OK report={report_path}")
    return report_path, report


class ServerRun:
    def __init__(self, command, environment, cwd, log_path):
        self.log_path = log_path
        self.ready = threading.Event()
        self.lines = []
        self.process = subprocess.Popen(
            command,
            cwd=cwd,
            env=environment,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            bufsize=1,
        )
        self.reader = threading.Thread(target=self._read_output, daemon=True)
        self.reader.start()

    def _read_output(self):
        with self.log_path.open("w", encoding="utf-8") as log:
            for line in self.process.stdout:
                self.lines.append(line)
                log.write(line)
                log.flush()
                if "RS_FABRIC_FULL_JAVA_SERVER_READY" in line:
                    self.ready.set()

    def wait_ready(self, timeout=120):
        deadline = time.monotonic() + timeout
        while True:
            if self.ready.is_set():
                return
            return_code = self.process.poll()
            if return_code is not None:
                raise RuntimeError(
                    f"RS-Fabric exited before server readiness with code {return_code}; "
                    f"log={self.log_path}"
                )
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError(
                    f"RS-Fabric did not become ready within {timeout}s; log={self.log_path}"
                )
            self.ready.wait(min(0.1, remaining))

    def stop(self):
        if self.process.poll() is None:
            self.process.stdin.write("stop\n")
            self.process.stdin.flush()
        try:
            result = self.process.wait(timeout=180)
        except subprocess.TimeoutExpired:
            self.process.terminate()
            try:
                result = self.process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.process.kill()
                result = self.process.wait(timeout=10)
            raise TimeoutError(f"RS-Fabric server did not stop gracefully; log={self.log_path}")
        self.reader.join(timeout=5)
        if result != 0:
            raise RuntimeError(f"RS-Fabric exited with {result}; log={self.log_path}")
        if not any("RS_FABRIC_FULL_JAVA_LAUNCH_STOPPED exit_code=0" in line for line in self.lines):
            raise RuntimeError(f"Rust supervisor did not observe a clean Minecraft stop; log={self.log_path}")
        return "".join(self.lines)

    def cleanup(self):
        if self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(timeout=10)
        self.reader.join(timeout=5)


def check_duplicate_start(command, environment, cwd):
    try:
        result = subprocess.run(
            command,
            cwd=cwd,
            env=environment,
            capture_output=True,
            text=True,
            timeout=20,
        )
    except subprocess.TimeoutExpired as error:
        raise TimeoutError("duplicate installed-server launch did not promptly reject the active world") from error
    output = result.stdout + result.stderr
    if result.returncode == 0 or "RS_FABRIC_WORLD_AUTHORITY_BUSY" not in output:
        raise RuntimeError(f"duplicate launch did not fail on the active world lease: {output}")
    print("DUPLICATE_START_REFUSED_WORLD_AUTHORITY_BUSY")


def load_phase1_smoke():
    path = ROOT / "scripts" / "phase1-smoke.py"
    spec = importlib.util.spec_from_file_location("phase1_protocol_smoke", path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load the shared Protocol 763 probe from {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def load_invalid_packet_probes():
    path = SCRIPT_DIRECTORY / "protocol763_invalid_packet_probes.py"
    spec = importlib.util.spec_from_file_location("protocol763_invalid_packet_probes", path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load bounded invalid-packet probes from {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", type=Path, required=True, help="built rs-fabric-runtime executable")
    parser.add_argument("--server-directory", type=Path, required=True, help="marked disposable Fabric Installer fixture")
    parser.add_argument("--runtime-artifacts", type=Path, required=True, help="built frontend/native agent directory")
    parser.add_argument("--fabric-api-jar", type=Path, required=True, help="pinned Fabric API 1.20.1 mod jar")
    parser.add_argument("--jdk17-home", type=Path, required=True)
    parser.add_argument("--temp-directory", type=Path, required=True, help="persistent directory; never /tmp")
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--world-name", help="safe isolated world name for a disposable fixture")
    parser.add_argument("--world-seed", help="numeric Minecraft world seed for a disposable fixture")
    parser.add_argument("--phase1-probe-timeout", type=float, default=25.0)
    parser.add_argument(
        "--phase1-probe-report-directory",
        type=Path,
        help="also run the shared Phase 1 protocol probe each cycle and save per-cycle JSON reports",
    )
    parser.add_argument(
        "--phase1-fragmentation-probes",
        action="store_true",
        help="also run each shared Protocol 763 fragmentation profile on a fresh connection each cycle",
    )
    parser.add_argument(
        "--phase1-invalid-packet-probes",
        action="store_true",
        help="send four bounded malformed Protocol 763 cases and verify the server remains healthy",
    )
    args = parser.parse_args()

    if os.name != "posix" or not Path("/proc").is_dir():
        raise RuntimeError("this installed-server integration smoke currently requires Linux")
    runtime = args.runtime.resolve(strict=True)
    game_directory = args.server_directory.resolve(strict=True)
    artifacts = args.runtime_artifacts.resolve(strict=True)
    fabric_api_jar = args.fabric_api_jar.resolve(strict=True)
    jdk17_home = args.jdk17_home.resolve(strict=True)
    temp_directory = args.temp_directory.resolve()
    temp_directory.mkdir(parents=True, exist_ok=True)
    if temp_directory == Path("/tmp") or Path("/tmp") in temp_directory.parents:
        raise RuntimeError("test temporary files must stay on persistent storage, not /tmp")
    if args.world_name and not re.fullmatch(r"[A-Za-z0-9_-]{1,48}", args.world_name):
        raise RuntimeError("world name must contain only ASCII letters, digits, underscore, or hyphen")
    if args.world_seed is not None and not re.fullmatch(r"-?[0-9]+", args.world_seed):
        raise RuntimeError("world seed must be a signed decimal integer")
    if args.world_seed is not None and not -(2**63) <= int(args.world_seed) < 2**63:
        raise RuntimeError("world seed must fit a signed 64-bit Minecraft seed")
    phase1_report_directory = None
    phase1_smoke = None
    invalid_packet_probe_helpers = None
    if args.phase1_probe_report_directory:
        phase1_report_directory = args.phase1_probe_report_directory.resolve()
        if phase1_report_directory == Path("/tmp") or Path("/tmp") in phase1_report_directory.parents:
            raise RuntimeError("Protocol 763 reports must stay on persistent storage, not /tmp")
        phase1_report_directory.mkdir(parents=True, exist_ok=True)
        phase1_smoke = load_phase1_smoke()
        if args.phase1_invalid_packet_probes:
            invalid_packet_probe_helpers = load_invalid_packet_probes()
    elif args.phase1_fragmentation_probes or args.phase1_invalid_packet_probes:
        raise ValueError(
            "Protocol 763 fragmentation and invalid-packet probes require "
            "--phase1-probe-report-directory"
        )
    marker = game_directory / FIXTURE_MARKER
    if marker.read_text(encoding="utf-8") != FIXTURE_MARKER_CONTENT:
        raise RuntimeError(f"refusing to edit an unmarked disposable fixture: {game_directory}")
    for required in ("fabric-server-launch.jar", "server.jar", "libraries", "eula.txt", "server.properties"):
        if not (game_directory / required).exists():
            raise RuntimeError(f"Fabric Installer fixture is missing {required}")
    eula_path = game_directory / "eula.txt"
    eula_before = eula_path.read_bytes()
    if b"eula=true" not in eula_before:
        raise RuntimeError("disposable test fixture must contain the operator's explicit eula=true")

    mods_directory = game_directory / "mods"
    if not mods_directory.is_dir() or mods_directory.is_symlink():
        raise RuntimeError("disposable fixture mods directory is missing or unsafe")
    frontend_mod_jar = artifacts / FRONTEND_MOD_FILENAME
    with zipfile.ZipFile(fabric_api_jar) as archive:
        fabric_api_metadata = json.loads(archive.read("fabric.mod.json"))
    if fabric_api_metadata.get("id") != "fabric-api" or fabric_api_metadata.get("version") != FABRIC_API_VERSION:
        raise RuntimeError("pinned Fabric API fixture metadata does not match Minecraft 1.20.1")
    fabric_api_sha256 = stage_fixture_mod(
        fabric_api_jar,
        mods_directory,
        f"fabric-api-{FABRIC_API_VERSION}.jar",
        FABRIC_API_SHA256,
    )
    frontend_sha256 = stage_marked_frontend_fixture_mod(frontend_mod_jar, game_directory)

    port = free_loopback_port()
    world_name = args.world_name or "goal-m1-fulljava-world"
    server_properties = {
        "level-name": world_name,
        "server-ip": "127.0.0.1",
        "server-port": str(port),
        "online-mode": "false",
        "enforce-secure-profile": "false",
        "spawn-protection": "0",
        "motd": "RS-Fabric M1 installed Fabric smoke",
    }
    if args.world_seed is not None:
        server_properties["level-seed"] = args.world_seed
    set_properties(game_directory / "server.properties", server_properties)
    player_uuid = offline_player_uuid(PLAYER_NAME)
    (game_directory / "ops.json").write_text(
        json.dumps(
            [
                {
                    "uuid": str(player_uuid),
                    "name": PLAYER_NAME,
                    "level": 4,
                    "bypassesPlayerLimit": False,
                }
            ],
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )

    environment = os.environ.copy()
    environment["RS_FABRIC_RUNTIME_ARTIFACTS_DIR"] = str(artifacts)
    environment["RS_FABRIC_JDK17_HOME"] = str(jdk17_home)
    environment["TMPDIR"] = str(temp_directory)
    command = [str(runtime), "--select-launch", str(game_directory)]
    args.report.parent.mkdir(parents=True, exist_ok=True)
    runs = []
    phase1_runs = []
    duplicate_start_checked = False
    active_server = None
    try:
        for cycle in range(1, 4):
            server = ServerRun(
                command,
                environment,
                ROOT,
                args.report.parent / f"m1-server-run-{cycle}.log",
            )
            active_server = server
            server.wait_ready()
            if not any("Loading Minecraft 1.20.1 with Fabric Loader" in line for line in server.lines):
                raise RuntimeError(f"real Fabric Loader did not appear in server output; log={server.log_path}")
            if not any("SpongePowered MIXIN Subsystem Version=" in line for line in server.lines):
                raise RuntimeError(f"Mixin did not appear in server output; log={server.log_path}")
            if not any("RS_FABRIC_EXECUTION_MODE_SELECTED mode=FULL_JAVA" in line for line in server.lines):
                raise RuntimeError(f"ordinary selector did not choose FULL_JAVA; log={server.log_path}")
            ensure_probe_chunk_loaded(server, cycle)

            if phase1_smoke is not None:
                phase1_status = phase1_smoke.verify_status(
                    "127.0.0.1", port, args.phase1_probe_timeout
                )
                phase1_login = phase1_smoke.verify_login_and_chunks(
                    "127.0.0.1",
                    port,
                    args.phase1_probe_timeout,
                    require_fixed_spawn=False,
                )
                phase1_fragmentation_probes = []
                if args.phase1_fragmentation_probes:
                    for profile in phase1_smoke.FRAGMENTATION_PROFILES:
                        fragmented_login = phase1_smoke.verify_login_and_chunks(
                            "127.0.0.1",
                            port,
                            args.phase1_probe_timeout,
                            username=f"M2Frag{cycle}{len(phase1_fragmentation_probes)}",
                            require_fixed_spawn=False,
                            fragmentation_profile=profile,
                        )
                        phase1_fragmentation_probes.append(
                            {"profile": profile, "login": fragmented_login}
                        )
                        print(
                            f"M2_JAVA_FRAGMENTATION_PROBE_OK cycle={cycle} profile={profile}"
                        )
                invalid_packet_probes = None
                post_invalid_packet_health = None
                if args.phase1_invalid_packet_probes:
                    invalid_packet_probes = invalid_packet_probe_helpers.run_invalid_packet_probes(
                        phase1_smoke,
                        "127.0.0.1",
                        port,
                        args.phase1_probe_timeout,
                        cycle=cycle,
                    )
                    post_invalid_packet_health = {
                        "status": phase1_smoke.verify_status(
                            "127.0.0.1", port, args.phase1_probe_timeout
                        ),
                        "login": phase1_smoke.verify_login_and_chunks(
                            "127.0.0.1",
                            port,
                            args.phase1_probe_timeout,
                            username=f"M2Health{cycle}",
                            require_fixed_spawn=False,
                        ),
                    }
                    print(
                        "M2_JAVA_INVALID_PACKET_PROBE_CYCLE "
                        f"cycle={cycle} rejected={invalid_packet_probes['allRejected']}"
                    )
                phase1_report = {
                    "cycle": cycle,
                    "mode": "FULL_JAVA",
                    "worldName": world_name,
                    "worldSeed": args.world_seed,
                    "status": phase1_status,
                    "login": phase1_login,
                    "fragmentationProbes": phase1_fragmentation_probes,
                    "invalidPacketProbes": invalid_packet_probes,
                    "postInvalidPacketHealth": post_invalid_packet_health,
                }
                phase1_report_path = phase1_report_directory / f"java-cycle-{cycle}.json"
                phase1_report["report"] = str(phase1_report_path)
                phase1_report_path.write_text(
                    json.dumps(phase1_report, indent=2) + "\n", encoding="utf-8"
                )
                phase1_runs.append(phase1_report)
                print(f"M2_JAVA_PROTOCOL_PROBE_OK cycle={cycle} report={phase1_report_path}")

            with socket.create_connection(("127.0.0.1", port), timeout=10) as status_socket:
                status_socket.settimeout(10)
                status = read_status(status_socket, port)
            if status["version"]["protocol"] != 763:
                raise RuntimeError(f"client status did not report protocol 763: {status}")

            if cycle == 1:
                check_duplicate_start(command, environment, ROOT)
                duplicate_start_checked = True
                run_server_command(
                    server,
                    f"setblock {BLOCK_POSITION} {BLOCK_RESET_ID}",
                    ("Changed the block at", "Could not set the block"),
                )
                run_server_command(
                    server,
                    f"setblock {BLOCK_POSITION} {BLOCK_ID}",
                    "Changed the block at",
                )
                server_action = "server_console_setblock"
            else:
                server_action = "server_console_verify_saved_block"
            player, _ = connect_client("127.0.0.1", port)
            player.close()
            run_server_command(
                server,
                f"execute if block {BLOCK_POSITION} {BLOCK_ID} run say {BLOCK_OBSERVATION}",
                BLOCK_OBSERVATION,
            )
            log_text = server.stop()
            active_server = None
            if eula_path.read_bytes() != eula_before:
                raise RuntimeError("RS-Fabric changed the explicitly accepted eula.txt")
            if "Starting minecraft server version 1.20.1" not in log_text:
                raise RuntimeError(f"Minecraft 1.20.1 startup was not recorded; log={server.log_path}")
            observer_report_path, observer_report = verify_mixin_observer_report(log_text)

            world_root = game_directory / world_name
            region = world_root / "region" / probe_region_file_name()
            player_data = world_root / "playerdata" / f"{player_uuid}.dat"
            if not (world_root / "level.dat").is_file() or not region.is_file():
                raise RuntimeError(f"Minecraft did not persist the world after run {cycle}: {world_root}")
            if region.stat().st_size <= 4096:
                raise RuntimeError(f"Minecraft region data is empty after run {cycle}: {region}")
            if not player_data.is_file():
                raise RuntimeError(f"Minecraft did not save the connected player's data on run {cycle}")
            runs.append(
                {
                    "cycle": cycle,
                    "statusVersion": status["version"]["name"],
                    "statusProtocol": status["version"]["protocol"],
                    "playerUuid": str(player_uuid),
                    "playerDataBytes": player_data.stat().st_size,
                    "regionFile": str(region.relative_to(world_root)),
                    "regionBytes": region.stat().st_size,
                    "serverAction": server_action,
                    "clientAction": "protocol_login_then_disconnect",
                    "observerReport": str(observer_report_path),
                    "postMixinProbeObserved": observer_report["probeMarkerObserved"],
                    "launcherLog": str(server.log_path),
                }
            )
            print(
                f"M1_FULL_JAVA_CYCLE_OK cycle={cycle} "
                f"serverAction={server_action} clientAction=protocol_login_then_disconnect"
            )

        if not duplicate_start_checked:
            raise RuntimeError("duplicate-start refusal was not verified")
        if eula_path.read_bytes() != eula_before:
            raise RuntimeError("RS-Fabric changed the explicitly accepted eula.txt")
        report = {
            "mode": "FULL_JAVA",
            "minecraft": "1.20.1",
            "protocol": 763,
            "fabricLoader": "0.19.5",
            "mods": [
                {"id": "fabric-api", "version": FABRIC_API_VERSION, "sha256": fabric_api_sha256},
                {"id": "rs_fabric_frontend_probe", "version": "0.1.0", "sha256": frontend_sha256},
            ],
            "serverBundleSha256": hashlib.sha256((game_directory / "server.jar").read_bytes()).hexdigest(),
            "world": world_name,
            "worldBlock": {"position": BLOCK_POSITION, "id": BLOCK_ID},
            "probeChunkResetBeforeForceLoad": True,
            "probeChunkForceLoaded": True,
            "duplicateStartRefused": duplicate_start_checked,
            "eulaPreservedByteForByte": True,
            "threeStartStopRestartCycles": runs,
            "worldSeed": args.world_seed,
            "phase1ProtocolProbeCycles": phase1_runs,
        }
        args.report.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"M1_INSTALLED_FABRIC_FULL_JAVA_OK report={args.report}")
    except BaseException:
        if active_server is not None:
            active_server.cleanup()
        print("M1 smoke failed; server logs retained under", args.report.parent)
        raise


if __name__ == "__main__":
    main()

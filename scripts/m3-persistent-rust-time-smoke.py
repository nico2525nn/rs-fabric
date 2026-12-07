#!/usr/bin/env python3
"""Verify persistent Rust Overworld time ownership on the installed Fabric server path."""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import struct
import subprocess
import sys
import time
import uuid

import rs_events


FRONTEND_SHA256 = "2a489238ae9bf7a059e457e55e6a0a68b3ae33bb8731afafbaa739973bc82243"
BRIDGE_SHA256 = "522025db91d643926b24d6731e7f5089e1f50b23fe23282e9b16783722fcbac6"
RUST_TIME_PROFILE_SHA256 = "8c79847fe5b55b3c0b98150fef50988b0ab1f0b18281e619d727172cf87b14da"
CLASSPATH_PROFILE_SHA256 = "980d48439d765693afdd1351464bfc9e8387d88d77a7a072d9281aafdc2a5c46"
OBSERVER_AGENT_SHA256 = "59e3aa320b390fc08b2e3be0f50399ef3ac289be9079d705b04804906c82d28e"
WORLD_AUTHORITY_AGENT_SHA256 = "5b99b58acc40aadddcd9a4c5ecbd397e6727df667930fbca0fa119dc78973c4a"
SERVER_JAR_SHA256 = "3af73a9dc5a102e38147946360dd27d4d70bae7055bf91cf2151cd5d121b79e0"
MAX_LEVEL_DAT_BYTES = 16 * 1024 * 1024
SOURCE_STATUS_PATHS = ("Cargo.toml", "Cargo.lock", "fabric-frontend", "runtime-rust", "scripts")


class NbtReader:
    def __init__(self, payload: bytes):
        self.payload = payload
        self.offset = 0
        self.time_values: dict[tuple[str, ...], int] = {}
        self.string_values: dict[tuple[str, ...], str] = {}
        self.tag_count = 0

    def take(self, size: int) -> bytes:
        if size < 0 or self.offset + size > len(self.payload):
            raise ValueError("truncated or invalid level.dat NBT payload")
        start = self.offset
        self.offset += size
        return self.payload[start : self.offset]

    def u8(self) -> int:
        return self.take(1)[0]

    def i32(self) -> int:
        return struct.unpack(">i", self.take(4))[0]

    def string(self) -> str:
        size = struct.unpack(">H", self.take(2))[0]
        return self.take(size).decode("utf-8")

    def named_compound(self, path: tuple[str, ...], depth: int) -> None:
        if depth > 64:
            raise ValueError("level.dat NBT nesting exceeds the safe bound")
        while True:
            tag_id = self.u8()
            if tag_id == 0:
                return
            name = self.string()
            self.tag_count += 1
            if self.tag_count > 1_000_000:
                raise ValueError("level.dat NBT exceeds the safe tag bound")
            self.value(tag_id, path + (name,), depth + 1)

    def value(self, tag_id: int, path: tuple[str, ...], depth: int) -> None:
        if depth > 64:
            raise ValueError("level.dat NBT nesting exceeds the safe bound")
        if tag_id == 1:
            self.take(1)
        elif tag_id == 2:
            self.take(2)
        elif tag_id == 3:
            self.take(4)
        elif tag_id == 4:
            self.time_values[path] = struct.unpack(">q", self.take(8))[0]
        elif tag_id in (5, 6):
            self.take(4 if tag_id == 5 else 8)
        elif tag_id == 7:
            size = self.i32()
            if size < 0 or size > MAX_LEVEL_DAT_BYTES:
                raise ValueError("level.dat NBT byte array exceeds the safe bound")
            self.take(size)
        elif tag_id == 8:
            value = self.string()
            if path == ("Data", "GameRules", "doDaylightCycle"):
                self.string_values[path] = value
        elif tag_id == 9:
            child_type = self.u8()
            count = self.i32()
            if count < 0 or count > 1_000_000 or (count and child_type == 0):
                raise ValueError("level.dat NBT list exceeds the safe bound")
            for index in range(count):
                self.value(child_type, path + (str(index),), depth + 1)
        elif tag_id == 10:
            self.named_compound(path, depth + 1)
        elif tag_id in (11, 12):
            count = self.i32()
            element_size = 4 if tag_id == 11 else 8
            if count < 0 or count > MAX_LEVEL_DAT_BYTES // element_size:
                raise ValueError("level.dat NBT integer array exceeds the safe bound")
            self.take(count * element_size)
        else:
            raise ValueError(f"level.dat NBT contains unsupported tag type {tag_id}")


def read_level_times(path: Path) -> dict[str, int]:
    metadata = path.lstat()
    if path.is_symlink() or not path.is_file() or metadata.st_size > MAX_LEVEL_DAT_BYTES:
        raise ValueError(f"unsafe or oversized level.dat: {path}")
    with gzip.open(path, "rb") as compressed:
        raw = compressed.read(MAX_LEVEL_DAT_BYTES + 1)
    if len(raw) > MAX_LEVEL_DAT_BYTES:
        raise ValueError("decompressed level.dat exceeds the safe bound")
    reader = NbtReader(raw)
    if reader.u8() != 10:
        raise ValueError("level.dat root is not an NBT compound")
    reader.string()
    reader.named_compound((), 0)
    if reader.offset != len(raw):
        raise ValueError("level.dat contains trailing NBT bytes")
    result = {
        name: reader.time_values[("Data", name)]
        for name in ("Time", "DayTime")
        if ("Data", name) in reader.time_values
    }
    if set(result) != {"Time", "DayTime"} or reader.string_values.get(
        ("Data", "GameRules", "doDaylightCycle")
    ) != "true":
        raise ValueError("level.dat must contain Time, DayTime, and enabled doDaylightCycle")
    result["doDaylightCycle"] = True
    return result


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def uncommitted_source_status(repository: Path) -> tuple[str, ...]:
    result = subprocess.run(
        [
            "git",
            "status",
            "--porcelain",
            "--untracked-files=all",
            "--",
            *SOURCE_STATUS_PATHS,
        ],
        cwd=repository,
        check=True,
        capture_output=True,
        text=True,
    )
    return tuple(result.stdout.splitlines())


def reserve_port() -> int:
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def update_server_properties(path: Path, server_port: int) -> None:
    replacements = {
        "online-mode": "true",
        "enable-query": "false",
        "enable-rcon": "false",
        "server-ip": "127.0.0.1",
        "server-port": str(server_port),
    }
    lines = path.read_text(encoding="utf-8").splitlines()
    seen: set[str] = set()
    output: list[str] = []
    for line in lines:
        if not line or line.startswith("#") or "=" not in line:
            output.append(line)
            continue
        key = line.split("=", 1)[0]
        if key in replacements:
            if key in seen:
                raise ValueError(f"duplicate server.properties key: {key}")
            seen.add(key)
            output.append(f"{key}={replacements[key]}")
        else:
            output.append(line)
    output.extend(f"{key}={value}" for key, value in replacements.items() if key not in seen)
    path.write_text("\n".join(output) + "\n", encoding="utf-8")


def wait_for_log_marker(log_path: Path, marker: str, process: subprocess.Popen[bytes], timeout: float) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"runtime exited before {marker!r}; log={log_path}")
        if log_path.is_file() and marker in log_path.read_text(encoding="utf-8", errors="replace"):
            return
        time.sleep(0.1)
    raise TimeoutError(f"runtime did not emit {marker!r}; log={log_path}")


OVERWORLD = "minecraft:overworld"
EXPECTED_AUTHORITY = rs_events.HybridTimeAuthority(
    rust_time_profile_admitted=True, modpack_fingerprint_sha256=RUST_TIME_PROFILE_SHA256,
    classpath_profile_sha256=CLASSPATH_PROFILE_SHA256, observer_agent_sha256=OBSERVER_AGENT_SHA256,
    world_authority_native_agent_sha256=WORLD_AUTHORITY_AGENT_SHA256, server_jar_sha256=SERVER_JAR_SHA256,
)
EXPECTED_OWNERS = rs_events.WorldOwnerFinalMap(
    rust_masks={OVERWORLD: 4, "minecraft:the_nether": 0, "minecraft:the_end": 0},
    java_masks={OVERWORLD: 2043, "minecraft:the_nether": 2047, "minecraft:the_end": 2047},
)


def validate_run(run: rs_events.Run, exit_code: int) -> dict[str, object]:
    log_text, events = run.console, run.events
    if exit_code != 0:
        raise ValueError(f"persistent server exited with {exit_code}")
    if "All dimensions are saved" not in log_text:
        raise ValueError("persistent server did not complete the Java save path")
    authority = rs_events.one(events, rs_events.HybridTimeAuthority)
    admission = rs_events.one(events, rs_events.RuntimeTimeAdmission)
    if authority != EXPECTED_AUTHORITY or not admission.evidence_verified:
        raise ValueError("persistent server did not start the exact split-domain profile with admitted post-Mixin evidence")
    tick = re.search(
        r"RS_FABRIC_M3_TICK_GATE_COMPLETE [^\n]*rust_grants=(\d+) java_acks=(\d+) failure=None",
        log_text,
    )
    if tick is None:
        raise ValueError("persistent server omitted tick-gate evidence")
    grants, acknowledgements = (int(value) for value in tick.groups())
    summary = rs_events.one(events, rs_events.WorldTimeSummary)
    owners = rs_events.one(events, rs_events.WorldOwnerFinalMap)
    if owners != EXPECTED_OWNERS:
        raise ValueError(f"persistent world owner map differs from the one-domain policy: {owners}")
    expected_fallback_ticks = {
        dimension: summary.domain_server_ticks for dimension in owners.rust_masks if dimension != OVERWORLD
    }
    if not 20 <= grants == acknowledgements == summary.rust_time_ticks == summary.domain_server_ticks:
        raise ValueError("Rust grants, Java ACKs, and exactly-once Overworld time ticks did not match")
    if summary.domain_world_ticks != summary.domain_server_ticks * len(owners.rust_masks):
        raise ValueError("Java world-domain tick count did not match every loaded dimension per server tick")
    if summary.java_time_fallback_ticks != expected_fallback_ticks:
        raise ValueError(f"Java time fallback counts differ from the Java-owned dimensions: {summary}")
    return {
        "rustGrants": grants,
        "javaAcks": acknowledgements,
        "rustOverworldTimeTicks": summary.rust_time_ticks,
        "javaWorldDomainTicks": summary.domain_world_ticks,
        "javaServerTicks": summary.domain_server_ticks,
        "owners": {"rustMasks": owners.rust_masks, "javaMasks": owners.java_masks},
        "javaTimeFallbackTicks": summary.java_time_fallback_ticks,
        "modpackFingerprintSha256": authority.modpack_fingerprint_sha256,
    }


def run_server(
    runtime: Path,
    fixture: Path,
    artifacts: Path,
    java_home: Path,
    run_directory: Path,
    run_number: int,
    timeout: float,
    active_seconds: float,
) -> dict[str, object]:
    java_port = reserve_port()
    rust_port = reserve_port()
    while rust_port == java_port:
        rust_port = reserve_port()
    update_server_properties(fixture / "server.properties", java_port)
    log_path = run_directory / f"server-{run_number}.log"
    environment = {
        "HOME": str(Path.home()),
        "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "XDG_CACHE_HOME": str(Path.home() / ".cache"),
        "TMPDIR": str(run_directory / "tmp"),
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_JDK17_HOME": str(java_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(artifacts),
    }
    rs_events.attach(environment, log_path)
    Path(environment["TMPDIR"]).mkdir(exist_ok=True)
    with log_path.open("xb") as log:
        process = subprocess.Popen(
            [str(runtime), "--m3-hybrid-server", str(fixture), "1"],
            cwd=fixture,
            env=environment,
            stdin=subprocess.PIPE,
            stdout=log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        try:
            wait_for_log_marker(log_path, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ", process, timeout)
            wait_for_log_marker(log_path, "Done (", process, timeout)
            time.sleep(active_seconds)
            if process.stdin is None:
                raise RuntimeError("runtime did not expose the Java server console")
            process.stdin.write(b"stop\n")
            process.stdin.flush()
            exit_code = process.wait(timeout=timeout)
        except BaseException:
            if process.poll() is None:
                try:
                    if process.stdin is not None:
                        process.stdin.write(b"stop\n")
                        process.stdin.flush()
                    process.wait(timeout=30)
                except (BrokenPipeError, OSError, subprocess.TimeoutExpired):
                    os.killpg(process.pid, signal.SIGTERM)
                    try:
                        process.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        os.killpg(process.pid, signal.SIGKILL)
                        process.wait(timeout=5)
            raise
    return {
        **validate_run(rs_events.Run.from_log(log_path), exit_code),
        "log": log_path.name,
        "logSha256": sha256(log_path),
        "eventsSha256": sha256(rs_events.path_for(log_path)),
    }


def run(args: argparse.Namespace) -> dict[str, object]:
    runtime = args.runtime.resolve(strict=True)
    template = args.server_template.resolve(strict=True)
    artifacts = args.artifact_directory.resolve(strict=True)
    java_home = args.java_home.resolve(strict=True)
    evidence = args.evidence_directory.resolve()
    if runtime.is_symlink() or not runtime.is_file():
        raise ValueError("runtime must be a regular executable file")
    if template.is_symlink() or not template.is_dir():
        raise ValueError("server template must be a regular directory")
    if artifacts.is_symlink() or not artifacts.is_dir() or java_home.is_symlink() or not java_home.is_dir():
        raise ValueError("artifact directory and Java home must be regular directories")
    required = {
        "frontend": (template / "mods" / "rs-fabric-frontend-0.1.0.jar", FRONTEND_SHA256),
        "bridge": (artifacts / "rs-fabric-bridge.jar", BRIDGE_SHA256),
        "observerAgent": (artifacts / "rs-fabric-frontend-agent.jar", None),
        "worldAuthorityAgent": (artifacts / "librs-fabric-world-authority.so", None),
    }
    artifact_hashes = {}
    for name, (path, expected_hash) in required.items():
        if path.is_symlink() or not path.is_file():
            raise ValueError(f"required {name} artifact is missing or unsafe: {path}")
        actual_hash = sha256(path)
        if expected_hash is not None and actual_hash != expected_hash:
            raise ValueError(f"required {name} artifact hash mismatch: {actual_hash}")
        artifact_hashes[name] = actual_hash
    evidence.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    run_directory = evidence / f"m3-rust-time-{run_id}"
    run_directory.mkdir()
    fixture = run_directory / "server"
    temporary = run_directory / "tmp"
    report_path = evidence / f"m3-rust-time-{run_id}.json"
    try:
        repository = Path(__file__).resolve().parents[1]
        source_revision = subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=repository, check=True, capture_output=True, text=True
        ).stdout.strip()
        source_tree = subprocess.run(
            ["git", "rev-parse", "HEAD^{tree}"], cwd=repository, check=True, capture_output=True, text=True
        ).stdout.strip()
        if uncommitted_source_status(repository):
            raise ValueError("real-server verification requires committed runtime and smoke sources")
        shutil.copytree(template, fixture)
        properties = fixture / "server.properties"
        level_name = next(
            line.split("=", 1)[1]
            for line in properties.read_text(encoding="utf-8").splitlines()
            if line.startswith("level-name=")
        )
        level_dat = fixture / level_name / "level.dat"
        before_first = read_level_times(level_dat)
        first = run_server(runtime, fixture, artifacts, java_home, run_directory, 1, args.timeout, args.active_seconds)
        after_first = read_level_times(level_dat)
        before_second = read_level_times(level_dat)
        second = run_server(runtime, fixture, artifacts, java_home, run_directory, 2, args.timeout, args.active_seconds)
        after_second = read_level_times(level_dat)
        for name, before, run_result, after in (
            ("first", before_first, first, after_first),
            ("restart", before_second, second, after_second),
        ):
            expected_delta = run_result["rustOverworldTimeTicks"]
            if any(after[key] - before[key] != expected_delta for key in ("Time", "DayTime")):
                raise ValueError(f"{name} run did not persist exactly one game/day-time transition per Rust tick")
        if before_second != after_first:
            raise ValueError("same-world restart did not read back the exact saved time values")
        report = {
            "schemaVersion": 1,
            "result": "passed",
            "sourceRevision": source_revision,
            "sourceTree": source_tree,
            "sourceFilesClean": True,
            "minecraft": "1.20.1",
            "protocol": 763,
            "worldName": level_name,
            "timeBeforeFirst": before_first,
            "timeAfterFirst": after_first,
            "timeReadBackAfterRestart": before_second,
            "timeAfterRestart": after_second,
            "firstRun": first,
            "restartRun": second,
            "artifactSha256": {"runtime": sha256(runtime), **artifact_hashes},
            "rawLogDirectory": run_directory.name,
            "displayUsed": False,
            "audioUsed": False,
        }
    finally:
        if fixture.exists():
            shutil.rmtree(fixture)
        if temporary.exists():
            shutil.rmtree(temporary)
    report["fixtureRemoved"] = not fixture.exists()
    report_path.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    report["reportPath"] = str(report_path)
    report["reportSha256"] = sha256(report_path)
    print("M3_PERSISTENT_RUST_TIME_OK " + json.dumps(report, sort_keys=True))
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--server-template", type=Path, required=True)
    parser.add_argument("--artifact-directory", type=Path, required=True)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--evidence-directory", type=Path, required=True)
    parser.add_argument("--timeout", type=float, default=180)
    parser.add_argument("--active-seconds", type=float, default=3)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 600 or not 2 <= args.active_seconds <= 30:
        parser.error("timeout must be 30-600 seconds and active-seconds 2-30")
    try:
        run(args)
    except (OSError, RuntimeError, TimeoutError, ValueError, subprocess.SubprocessError) as error:
        print(f"M3_PERSISTENT_RUST_TIME_FAILED {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error


if __name__ == "__main__":
    main()

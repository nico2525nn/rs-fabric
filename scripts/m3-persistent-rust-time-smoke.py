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


FRONTEND_SHA256 = "f1c6baec983586c026a70120a65d6d806b8fac940c8c8871d915a0c77da033c4"
BRIDGE_SHA256 = "6c648fddec4b3aa123a42ed74b9e3425f381ab9eb2b0266f08307c2c041a5e00"
RUST_TIME_PROFILE_SHA256 = "9e4d19c04a6021d43cd9c54960c130dc0ceb38decb898fdbe9ad4566875cdfa5"
CLASSPATH_PROFILE_SHA256 = "c32fab360af0309aa754accafab897b1be4a63142e99a6a6785c4cf39b4d50a0"
OBSERVER_AGENT_SHA256 = "e4b04cd7bfb316af93499447d407f9da48cb8b19e1eb8c0a73bee45343b8445c"
WORLD_AUTHORITY_AGENT_SHA256 = "5b99b58acc40aadddcd9a4c5ecbd397e6727df667930fbca0fa119dc78973c4a"
SERVER_JAR_SHA256 = "3af73a9dc5a102e38147946360dd27d4d70bae7055bf91cf2151cd5d121b79e0"
TIME_TRANSFORM_EVIDENCE_SHA256 = "abb53ac3b24cb8fffc3cf091bea2f1c0149b54f5fc7fcd0ba5f6892fb02ab9c0"
MAX_LEVEL_DAT_BYTES = 16 * 1024 * 1024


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


def validate_run(log_text: str, exit_code: int) -> dict[str, object]:
    if exit_code != 0:
        raise ValueError(f"persistent server exited with {exit_code}")
    if "All dimensions are saved" not in log_text:
        raise ValueError("persistent server did not complete the Java save path")
    profile_rows = [
        line for line in log_text.splitlines() if "RS_FABRIC_M3_HYBRID_PROFILE " in line
    ]
    profile = re.fullmatch(
        r"RS_FABRIC_M3_HYBRID_PROFILE mode=online-fabric-world "
        r"authority=single-per-domain rust-overworld-time=profile-gated "
        r"java-other-domains=java-unless-admitted rust-transport=valence "
        r"max_active_sessions=1 bind=127\.0\.0\.1:\d+",
        profile_rows[0] if len(profile_rows) == 1 else "",
    )
    authority_rows = [
        line
        for line in log_text.splitlines()
        if "RS_FABRIC_M3_HYBRID_TIME_AUTHORITY " in line
    ]
    authority = re.fullmatch(
        r"RS_FABRIC_M3_HYBRID_TIME_AUTHORITY rust_overworld_time=(runtime_pending|java_fallback) "
        r"modpack_fingerprint_sha256=([0-9a-f]{64}) classpath_profile_sha256=([0-9a-f]{64}) "
        r"observer_agent_sha256=([0-9a-f]{64}) world_authority_native_agent_sha256=([0-9a-f]{64}) "
        r"server_jar_sha256=([0-9a-f]{64})",
        authority_rows[0] if len(authority_rows) == 1 else "",
    )
    transform_rows = [
        line for line in log_text.splitlines() if "RS_FABRIC_M3_RUST_TIME_TRANSFORM_ADMISSION " in line
    ]
    transform = re.fullmatch(
        r"RS_FABRIC_M3_RUST_TIME_TRANSFORM_ADMISSION state=verified class_sha256=[0-9a-f]{64} "
        rf"semantic_evidence_sha256={TIME_TRANSFORM_EVIDENCE_SHA256} observed_methods=(?:[1-9]\d*)",
        transform_rows[0] if len(transform_rows) == 1 else "",
    )
    runtime_admission_rows = [
        line for line in log_text.splitlines() if "RS_FABRIC_M3_RUNTIME_TIME_ADMISSION " in line
    ]
    runtime_admission = re.fullmatch(
        r"RS_FABRIC_M3_RUNTIME_TIME_ADMISSION mode=rust evidence_verified=true",
        runtime_admission_rows[0] if len(runtime_admission_rows) == 1 else "",
    )
    if (
        profile is None
        or authority is None
        or authority.group(1) != "runtime_pending"
        or authority.group(2) != RUST_TIME_PROFILE_SHA256
        or authority.group(3) != CLASSPATH_PROFILE_SHA256
        or authority.group(4) != OBSERVER_AGENT_SHA256
        or authority.group(5) != WORLD_AUTHORITY_AGENT_SHA256
        or authority.group(6) != SERVER_JAR_SHA256
        or transform is None
        or runtime_admission is None
    ):
        raise ValueError("persistent server did not start the exact split-domain profile with admitted post-Mixin evidence")
    tick = re.search(
        r"RS_FABRIC_M3_TICK_GATE_COMPLETE [^\n]*rust_grants=(\d+) java_acks=(\d+) failure=None",
        log_text,
    )
    summary_rows = [
        line
        for line in log_text.splitlines()
        if "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY " in line
    ]
    summary = re.fullmatch(
        r"RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY rust_time_ticks=(0|[1-9]\d*) "
        r"domain_world_ticks=(0|[1-9]\d*) domain_server_ticks=(0|[1-9]\d*) "
        r"all_other_domain_masks=java marker_block_writes=0 java_time_fallback_ticks=(.*)",
        summary_rows[0] if len(summary_rows) == 1 else "",
    )
    owner_line = re.search(r"RS_FABRIC_M3_WORLD_OWNER_FINAL_MAP dimensions=(\d+) assignments=([^\n]+)", log_text)
    if tick is None or summary is None or owner_line is None:
        raise ValueError("persistent server omitted tick, world-time, or final owner evidence")
    grants, acknowledgements = (int(value) for value in tick.groups())
    rust_time_ticks, domain_world_ticks, domain_server_ticks = (
        int(value) for value in summary.groups()[:3]
    )
    dimensions = int(owner_line.group(1))
    owners = {}
    for assignment in owner_line.group(2).split("|"):
        dimension, rust_mask, java_mask = assignment.split(",")
        owners[dimension] = {"rustMask": int(rust_mask), "javaMask": int(java_mask)}
    expected = {
        "minecraft:overworld": {"rustMask": 4, "javaMask": 2043},
        "minecraft:the_nether": {"rustMask": 0, "javaMask": 2047},
        "minecraft:the_end": {"rustMask": 0, "javaMask": 2047},
    }
    if dimensions != len(expected) or owners != expected:
        raise ValueError(f"persistent world owner map differs from the one-domain policy: {owners}")
    fallback_ticks: dict[str, int] = {}
    encoded_fallback = summary.group(4)
    if encoded_fallback:
        for entry in encoded_fallback.split("|"):
            fallback = re.fullmatch(r"([a-z0-9_.-]+:[a-z0-9_./-]+)=(0|[1-9]\d*)", entry)
            if fallback is None or fallback.group(1) in fallback_ticks:
                raise ValueError("persistent server emitted malformed Java time-fallback counts")
            fallback_ticks[fallback.group(1)] = int(fallback.group(2))
    expected_fallback_ticks = {
        dimension: domain_server_ticks
        for dimension in owners
        if dimension != "minecraft:overworld"
    }
    if (
        grants < 20
        or grants != acknowledgements
        or grants != rust_time_ticks
        or grants != domain_server_ticks
    ):
        raise ValueError("Rust grants, Java ACKs, and exactly-once Overworld time ticks did not match")
    if domain_world_ticks != domain_server_ticks * dimensions:
        raise ValueError("Java world-domain tick count did not match every loaded dimension per server tick")
    if fallback_ticks != expected_fallback_ticks:
        raise ValueError(
            f"Java time fallback counts differ from the Java-owned dimensions: {fallback_ticks}"
        )
    return {
        "rustGrants": grants,
        "javaAcks": acknowledgements,
        "rustOverworldTimeTicks": rust_time_ticks,
        "javaWorldDomainTicks": domain_world_ticks,
        "javaServerTicks": domain_server_ticks,
        "owners": owners,
        "javaTimeFallbackTicks": fallback_ticks,
        "modpackFingerprintSha256": authority.group(2),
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
    log_text = log_path.read_text(encoding="utf-8", errors="replace")
    return {**validate_run(log_text, exit_code), "log": log_path.name, "logSha256": sha256(log_path)}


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
        source_status = subprocess.run(
            ["git", "status", "--porcelain", "--untracked-files=all"],
            cwd=repository,
            check=True,
            capture_output=True,
            text=True,
        ).stdout
        source_files = (
            "Cargo.toml",
            "Cargo.lock",
            "runtime-rust/Cargo.toml",
            "runtime-rust/src/java_bridge.rs",
            "runtime-rust/src/main.rs",
            "runtime-rust/src/m3_world_owner.rs",
            "scripts/m3-persistent-rust-time-smoke.py",
            "scripts/test_m3_persistent_rust_time_smoke.py",
            "runtime-rust/src/execution_profile.rs",
            "runtime-rust/src/execution_profile/fabric_install.rs",
        )
        if any(line[3:] in source_files for line in source_status.splitlines()):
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

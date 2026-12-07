#!/usr/bin/env python3
"""Live check: Hybrid stop -> Full Java under the same retained M3 world lease -> console stop.

Flow (one installed Fabric fixture, one offline Protocol 763 player):
1. The Rust-owned M3 Hybrid session accepts a Glass-to-Air player break and the
   inventory callback probe grants one item, then the runtime stops cleanly.
2. The runtime hands the stopped fixture to a supervised Full Java child that
   inherits the same world-authority descriptor (same world, same /proc/locks row).
3. The same player logs back in to Full Java and reads Air and the item back.
4. The console `stop` line written to the runtime's stdin reaches the Full Java
   child (its stdin is inherited); the runtime exits 0 and releases the lease.
5. Independently of the runtime and the client, the stopped world's region/*.mca
   Anvil chunk and playerdata/<uuid>.dat are parsed from disk.

Ports come from the swarm port window when RS_FABRIC_SWARM_PORT_BASE is set.
"""

from __future__ import annotations

import argparse
from contextlib import redirect_stdout
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import signal
import socket
import subprocess
import sys
import uuid as uuid_module


SCRIPTS = Path(__file__).resolve().parent
ROOT = SCRIPTS.parent
sys.path.insert(0, str(SCRIPTS))
DEFAULT_FIXTURE_SOURCE = Path(
    "/home/nico/.cache/rs-fabric-m3-current-stop.rb6cHbAT/inventory-region-force.Ttp2FPHg/input-fixture"
)
DEFAULT_JDK17 = Path("/home/nico/dev/rs-fabric-cache/toolchains/jdk-17")
PORT_WINDOW_SIZE = 50
OFFLINE_PLAYER = "M3Installed"
ORDERED_MARKERS = (
    "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED ",
    "RS_FABRIC_M3_STOPPED_INVENTORY_ARTIFACTS_VERIFIED ",
    "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE",
    "RS_FABRIC_M3_CAPTURED_SERVER_THREAD_JOINED ",
    "RS_FABRIC_M3_FULL_JAVA_HANDOFF_AUTHORIZED ",
    "RS_FABRIC_FULL_JAVA_LAUNCH_STARTED ",
    "RS_FABRIC_FULL_JAVA_SERVER_READY",
    "RS_FABRIC_FULL_JAVA_LAUNCH_STOPPED exit_code=0",
)


def load_module(file_name: str, module_name: str):
    spec = importlib.util.spec_from_file_location(module_name, SCRIPTS / file_name)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot import {file_name}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = module
    spec.loader.exec_module(module)
    return module


def swarm_port_allocator(base: int | None, reserve_port):
    """Return a port source limited to the swarm window, or the original source."""
    if base is None:
        return reserve_port
    used: set[int] = set()

    def allocate() -> int:
        for port in range(base, base + PORT_WINDOW_SIZE):
            if port in used:
                continue
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
                try:
                    probe.bind(("127.0.0.1", port))
                except OSError:
                    continue
            used.add(port)
            return port
        raise RuntimeError(f"swarm port window {base}-{base + PORT_WINDOW_SIZE - 1} is exhausted")

    return allocate


def lease_rows(process_id: int, world_key: str, locks_text: str) -> list[str]:
    """Return the flock rows held by `process_id` on the world directory key."""
    rows = []
    for line in locks_text.splitlines():
        fields = line.split()
        if fields[1:6] == ["FLOCK", "ADVISORY", "WRITE", str(process_id), world_key]:
            rows.append(" ".join(fields[1:]))
    return rows


def world_key(world: Path) -> str:
    metadata = world.stat()
    return f"{os.major(metadata.st_dev):02x}:{os.minor(metadata.st_dev):02x}:{metadata.st_ino}"


# Printed by the runtime when the clean-stop attestation skips the captured server-thread join.
# The handoff proves the stop only with a real join, so a skipped join fails the check.
SKIPPED_SERVER_THREAD_JOIN_MARKER = "RS_FABRIC_M3_CAPTURED_SERVER_THREAD_JOIN_SKIPPED"


def assert_markers_ordered(raw: str, markers: tuple[str, ...] = ORDERED_MARKERS) -> None:
    if SKIPPED_SERVER_THREAD_JOIN_MARKER in raw:
        raise RuntimeError(
            "captured M3 server-thread join was skipped; the Full Java handoff has no stop proof"
        )
    offsets = []
    for marker in markers:
        offset = raw.find(marker)
        if offset < 0:
            raise RuntimeError(f"runtime log is missing marker: {marker.strip()}")
        offsets.append(offset)
    if offsets != sorted(offsets):
        raise RuntimeError("Full Java handoff markers are not in the required order")


def sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read_release_identity(release: Path) -> dict[str, str]:
    sums = {}
    for line in (release / "SHA256SUMS").read_text().splitlines():
        digest, name = line.split(maxsplit=1)
        sums[name.strip()] = digest
    for name, digest in sums.items():
        if sha256_file(release / name) != digest:
            raise RuntimeError(f"release file does not match SHA256SUMS: {name}")
    source = (release / "source.txt").read_text().splitlines()
    return {"sourceHead": source[0].removeprefix("head="), "sourceTree": source[1].removeprefix("tree=")}


def run(args: argparse.Namespace) -> dict:
    smoke = load_module("m3-installed-player-session-smoke.py", "m3_full_java_handoff_smoke")
    client = load_module("phase1-smoke.py", "m3_full_java_handoff_client")
    readback = load_module("m3-independent-world-readback.py", "m3_full_java_handoff_readback")

    release = args.release_directory.resolve(strict=True)
    release_identity = read_release_identity(release)
    runtime = release / "rs-fabric-runtime"
    artifacts = release / "artifacts"
    root = args.evidence_directory.resolve()
    if root.exists():
        raise RuntimeError(f"evidence directory must not already exist: {root}")
    root.mkdir(parents=True, mode=0o700)
    fixture = root / "fixture"

    port_base = int(os.environ["RS_FABRIC_SWARM_PORT_BASE"]) if "RS_FABRIC_SWARM_PORT_BASE" in os.environ else None
    reserve = swarm_port_allocator(port_base, smoke.reserve_port)
    java_port, rust_port = reserve(), reserve()
    assert java_port != rust_port

    smoke.install_fixture(
        args.fixture_source,
        fixture,
        artifacts / "rs-fabric-frontend-0.1.0.jar",
        java_port,
        root.name,
        artifacts / "rs-fabric-m3-inventory-callback-probe-mod.jar",
        world_seed=smoke.M3_LIVE_TICK_SAVE_DELAY_WORLD_SEED,
    )
    for path in (root / "xdg-cache", root / "tmp"):
        path.mkdir(mode=0o700)
    env = {
        "PATH": os.environ["PATH"],
        "HOME": str(Path.home()),
        "XDG_CACHE_HOME": str(root / "xdg-cache"),
        "TMPDIR": str(root / "tmp"),
        "RS_FABRIC_JDK17_HOME": str(args.jdk17_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(artifacts),
        "RS_FABRIC_OFFLINE_AUTH": "1",
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF": "1",
    }
    command = [str(runtime), "--m3-player-action-offline-durable-inventory-callback-smoke", str(fixture)]
    log = root / "runtime.log"
    with log.open("xb") as output:
        process = subprocess.Popen(
            command, cwd=fixture, env=env, stdin=subprocess.PIPE, stdout=output,
            stderr=subprocess.STDOUT, start_new_session=True,
        )

    def wait_for(*markers):
        return smoke.wait_for_markers(process, log, list(markers), timeout=110)

    def lease_line(world: Path) -> str:
        rows = lease_rows(process.pid, world_key(world), Path("/proc/locks").read_text())
        if len(rows) != 1:
            raise RuntimeError(f"expected one world lease row for pid {process.pid}, found {rows}")
        return rows[0]

    def stop() -> None:
        if process.poll() is None:
            try:
                process.stdin.write(b"stop\n")
                process.stdin.flush()
                process.wait(timeout=35)
            except (BrokenPipeError, subprocess.TimeoutExpired):
                os.killpg(process.pid, signal.SIGTERM)
                process.wait(timeout=10)

    try:
        startup = wait_for(smoke.WORLD_READY, smoke.TRANSPORT_READY, smoke.INVENTORY_CALLBACK_MOD_LOADED)
        inventory = smoke.inventory_probe_ids(startup, expected_off_thread_fault=False)
        world = fixture / ("rs-fabric-m3-" + root.name)
        world_uuid = json.loads((world / ".rs-fabric-world-identity.json").read_text())["world_id"]
        first_lease = lease_line(world)
        with (root / "rust-client.log").open("x") as client_log, redirect_stdout(client_log):
            client.verify_status("127.0.0.1", rust_port, 90)
            played = client.verify_login_and_chunks(
                "127.0.0.1", rust_port, 90, username=OFFLINE_PLAYER, require_fixed_spawn=False,
                allow_uncompressed=True, max_response_packet_count=client.FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT,
                break_block_position="auto", break_block_state_id="auto", break_block_final_state_id=0,
                expect_inventory_packet_id=inventory["packetId"], expect_inventory_item_id=inventory["itemId"],
                expect_inventory_item_count=1, expect_inventory_after_m3_break=True,
            )
        raw = wait_for("RS_FABRIC_FULL_JAVA_SERVER_READY")
        if lease_line(world) != first_lease:
            raise RuntimeError("world lease row changed across the Full Java handoff")
        if f"RS_FABRIC_WORLD_AUTHORITY_CLAIMED world_id={world_uuid} root={world}" not in raw:
            raise RuntimeError("Full Java did not claim the retained world authority")
        if "RS_FABRIC_FULL_JAVA_AUTHORITY_READINESS record=PROPERTIES" not in raw:
            raise RuntimeError("Full Java authority readiness record is missing")
        snapshot = next(line for line in raw.splitlines() if line.startswith("RS_FABRIC_M3_RUST_WORLD_SNAPSHOT_ACCEPTED "))
        point = tuple(map(int, re.search(r" position=(-?\d+),(-?\d+),(-?\d+) ", snapshot).groups()))
        player_uuid = re.search(r" player_uuid=([^ ]+) ", snapshot)[1]
        expected_uuid = uuid_module.UUID(bytes=hashlib.md5(f"OfflinePlayer:{OFFLINE_PLAYER}".encode()).digest(), version=3)
        if player_uuid != str(expected_uuid):
            raise RuntimeError("Rust snapshot player UUID does not match the offline UUID")
        with (root / "full-java-client.log").open("x") as client_log, redirect_stdout(client_log):
            client.verify_status("127.0.0.1", java_port, 90)
            reopened = client.verify_login_and_chunks(
                "127.0.0.1", java_port, 90, username=OFFLINE_PLAYER, require_fixed_spawn=False,
                max_response_packet_count=client.FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT,
                expect_block_in_chunk=(*point, 0),
                expect_inventory_packet_id=inventory["packetId"], expect_inventory_item_id=inventory["itemId"],
                expect_inventory_item_count=1,
            )
        if lease_line(world) != first_lease:
            raise RuntimeError("world lease row changed after the Full Java readback")
        stop()
        if process.returncode != 0:
            raise RuntimeError(f"runtime/Full Java exit code is {process.returncode}, expected 0")
        if Path(f"/proc/{process.pid}").exists():
            raise RuntimeError("runtime process is still alive after console stop")
        if any(first_lease in line for line in Path("/proc/locks").read_text().splitlines()):
            raise RuntimeError("world lease was not released after Full Java stop")
    finally:
        stop()

    raw = log.read_text(errors="replace")
    assert_markers_ordered(raw)
    if "PHASE4_SMOKE_FAILED " in raw:
        raise RuntimeError("runtime log contains PHASE4_SMOKE_FAILED")

    anvil = readback.run(argparse.Namespace(
        world_directory=world,
        block=list(point),
        expect_block="minecraft:air",
        player_uuid=player_uuid,
        expect_item=[(args.expect_item_id, args.expect_item_count)],
    ))
    result = {
        **release_identity,
        "headAtRun": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "runtimeSha256": sha256_file(runtime),
        "sameWorld": world_uuid,
        "samePlayer": player_uuid,
        "sameLease": first_lease,
        "savedBlock": list(point),
        "gameplay": played["playerAction"],
        "fullJavaChunkReadback": reopened["chunkBlockStates"],
        "fullJavaInventory": reopened["inventoryUpdates"],
        "independentAnvilReadback": anvil,
        "leaseReleasedAfterFullJavaStop": True,
        "runtimeExit": process.returncode,
        "runtimeLogSha256": sha256_file(log),
        "portsFromSwarmWindow": port_base is not None,
    }
    (root / "result.json").write_text(json.dumps(result, indent=2) + "\n")
    return result


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--release-directory", type=Path, required=True,
                        help="directory with rs-fabric-runtime, SHA256SUMS, source.txt and artifacts/")
    parser.add_argument("--evidence-directory", type=Path, required=True,
                        help="new directory for fixture, logs and result.json")
    parser.add_argument("--fixture-source", type=Path, default=DEFAULT_FIXTURE_SOURCE)
    parser.add_argument("--jdk17-home", type=Path, default=DEFAULT_JDK17)
    parser.add_argument("--expect-item-id", default="minecraft:diamond")
    parser.add_argument("--expect-item-count", type=int, default=1)
    return parser


def main() -> None:
    args = build_parser().parse_args()
    try:
        result = run(args)
    except Exception as error:  # noqa: BLE001 - report every live failure and exit non-zero
        print(f"M3_FULL_JAVA_SAME_LEASE_HANDOFF_FAILED {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error
    print("M3_STOPPED_INVENTORY_FULL_JAVA_SAME_LEASE_OK " + json.dumps(
        {"evidence": str(args.evidence_directory.resolve() / "result.json"), "sameWorld": result["sameWorld"]},
        sort_keys=True,
    ), flush=True)


if __name__ == "__main__":
    main()

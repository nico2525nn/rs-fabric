#!/usr/bin/env python3
"""Run the opt-in M3 transport command against an isolated installed Fabric server."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import subprocess
import sys
import time
import uuid

from m3_smoke_process import terminate_and_reap


REPOSITORY = Path(__file__).resolve().parents[1]
FRONTEND = REPOSITORY / "fabric-frontend"
DEFAULT_CACHE_ROOT = REPOSITORY.parent / "rs-fabric-cache" / "goal-m3-production-player-profile"
WORLD_READY = "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY"
TRANSPORT_READY = "RS_FABRIC_M3_RUST_TRANSPORT_READY"
SESSION_COMPLETE = "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE"
PROFILE_COMPLETE = "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session"
OBSERVER_REPORT_RESERVED = "RS_FABRIC_M3_OBSERVER_REPORT_RESERVED path="
SERVER_PROPERTIES_SNAPSHOT_APPLIED = "RS_FABRIC_M3_SERVER_PROPERTIES_SNAPSHOT_APPLIED"
JAVA_LISTENER_VERIFIED = "RS_FABRIC_M3_JAVA_SERVER_LISTENER_VERIFIED"
PLAYER_ACTION_RECEIPTS_ACCEPTED = "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count=1 required=1"
PLAYER_ACTION_WORLD_SNAPSHOT = "RS_FABRIC_M3_RUST_WORLD_SNAPSHOT_ACCEPTED "
PLAYER_ACTION_PERSISTENCE_RELOADED = "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED "
INVENTORY_CALLBACK_MOD_LOADED = "RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED "
INVENTORY_CALLBACK_COMMITTED = "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_COMMITTED "
INVENTORY_SYNC_RECEIVED = "INVENTORY_SYNC_RECEIVED "
FIXTURE_MARKER_NAME = ".rs-fabric-m3-installed-fixture"
FIXTURE_MARKER_CONTENT = "created by scripts/m3-installed-player-session-smoke.py\n"


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def read_recent(path, limit=256 * 1024):
    try:
        with path.open("rb") as source:
            source.seek(0, os.SEEK_END)
            size = source.tell()
            source.seek(max(0, size - limit))
            return source.read().decode("utf-8", errors="replace")
    except FileNotFoundError:
        return ""


def wait_for_markers(process, log_path, markers, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        output = read_recent(log_path)
        if all(marker in output for marker in markers):
            return output
        if process.poll() is not None:
            raise RuntimeError(
                f"runtime exited with {process.returncode} before markers {markers}:\n{output}"
            )
        time.sleep(0.25)
    raise TimeoutError(f"runtime did not emit {markers} within {timeout} seconds:\n{read_recent(log_path)}")


def installed_world_identity(output, label):
    lines = [line for line in output.splitlines() if line.startswith(WORLD_READY)]
    if len(lines) != 1:
        raise RuntimeError(f"{label} runtime must report exactly one loaded world identity")
    match = re.search(r"world_id=([^ ]+) level=([^ ]+)", lines[0])
    if match is None:
        raise RuntimeError(f"{label} runtime world identity marker is malformed: {lines[0]}")
    return match.group(1), match.group(2)


def verify_player_action_identity(output, client_output, *, require_inventory_callback=False):
    accepted_snapshots = [
        line for line in output.splitlines() if line.startswith(PLAYER_ACTION_WORLD_SNAPSHOT)
    ]
    completed_sessions = [
        line for line in output.splitlines() if line.startswith(SESSION_COMPLETE)
    ]
    committed_actions = [
        line
        for line in output.splitlines()
        if line.startswith("RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
    ]
    client_actions = [
        line for line in client_output.splitlines() if line.startswith("M3_PLAYER_BLOCK_BREAK_OK ")
    ]
    if any(len(lines) != 1 for lines in (accepted_snapshots, completed_sessions, committed_actions, client_actions)):
        raise RuntimeError(
            "player-action evidence must contain exactly one Rust snapshot, completed session, "
            "Java commit, and real client action"
        )

    snapshot = re.search(
        r"world_id=([^ ]+) epoch=([^ ]+) idempotency_key=([^ ]+) sequence=\d+ "
        r"generation=\d+ player_uuid=([^ ]+) dimension=minecraft:overworld "
        r"position=(-?\d+),(-?\d+),(-?\d+) block=minecraft:air state_id=0 "
        r"action_receipt=v1:([^ ]+)",
        accepted_snapshots[0],
    )
    committed = re.search(
        r"world_id=([^ ]+) epoch=([^ ]+) operation_sequence=(\d+) "
        r"idempotency_key=([^ ]+) generation=\d+ uuid=([^ ]+) "
        r"dimension=minecraft:overworld position=(?:BlockPos|class_2338)"
        r"\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\} "
        r"expected=minecraft:glass result=minecraft:air state_id=0 "
        r"vanilla_handler=true server_thread=true durable=false",
        committed_actions[0],
    )
    client_action = re.fullmatch(
        r"M3_PLAYER_BLOCK_BREAK_OK position=\((-?\d+), (-?\d+), (-?\d+)\) "
        r"glass_update=True initial_state_id=(\d+) unpaired_abort_sent=True "
        r"start_ack=True stop_ack=True sequence_start=\d+ sequence_end=\d+ "
        r"ack_sequences=(\d+),(\d+) air_update=True final_state_id=0 packets=\d+",
        client_actions[0],
    )
    if snapshot is None or committed is None or client_action is None:
        raise RuntimeError("player-action evidence contains a malformed world, receipt, commit, or client record")

    action_world_id, action_level = installed_world_identity(output, "action")
    action_uuid = snapshot.group(4)
    snapshot_generation = re.search(r"generation=(\d+)", accepted_snapshots[0])
    committed_generation = re.search(r"generation=(\d+)", committed_actions[0])
    session_generation = re.search(r"generation=(\d+)", completed_sessions[0])
    if any(value is None for value in (snapshot_generation, committed_generation, session_generation)):
        raise RuntimeError("player-action evidence is missing its Rust session generation")
    action_position = tuple(map(int, snapshot.groups()[4:7]))
    action_receipt = snapshot.group(8)
    receipt = re.fullmatch(
        r"(\d+):([^:]+):(\d+):(\d+):([^:]+:[^:]+):(\d+)",
        action_receipt,
    )
    session_uuid = completed_sessions[0].split("uuid=", 1)[1].split()[0]
    try:
        snapshot_idempotency_key = str(uuid.UUID(snapshot.group(3)))
        action_idempotency_key = str(uuid.UUID(receipt.group(2))) if receipt is not None else None
    except ValueError as error:
        raise RuntimeError("player-action snapshot or action idempotency key is not a UUID") from error

    identity_matches = (
        snapshot.group(1) == action_world_id
        and snapshot.group(2) == committed.group(2)
        and session_uuid == action_uuid == committed.group(5)
        and snapshot_generation.group(1) == committed_generation.group(1) == session_generation.group(1)
        and committed.group(1) == action_world_id
        and tuple(map(int, committed.groups()[5:8])) == action_position
        and receipt is not None
        and receipt.group(1) == committed.group(3)
        and receipt.group(2) == committed.group(4) == action_idempotency_key
        and receipt.group(5) == "minecraft:glass"
        and int(receipt.group(6)) == int(client_action.group(4))
        and tuple(map(int, client_action.groups()[0:3])) == action_position
        and receipt.group(3) == client_action.group(5)
        and receipt.group(4) == client_action.group(6)
        and "air_update=True" in client_output
        and "final_state_id=0" in client_output
    )
    if not identity_matches:
        raise RuntimeError(
            "Java commit, Rust receipt, completed session, and actual client action do not share one world/player/action identity"
        )

    inventory_callback_evidence = None
    if require_inventory_callback:
        inventory_callback_receipts = [
            line for line in output.splitlines() if line.startswith(INVENTORY_CALLBACK_COMMITTED)
        ]
        inventory_summaries = [
            line
            for line in output.splitlines()
            if line.startswith("RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY ")
        ]
        inventory_packets = [
            line for line in client_output.splitlines() if line.startswith(INVENTORY_SYNC_RECEIVED)
        ]
        expected_receipt = (
            "inventory_callback_receipt=v1:rsfabric_m3_inventory_probe:player_block_break_after:"
            "player_inventory:0:minecraft:air:0:minecraft:diamond:1"
        )
        if expected_receipt not in accepted_snapshots[0]:
            raise RuntimeError("Rust world snapshot did not preserve the exact inventory callback receipt")
        if len(inventory_callback_receipts) != 1 or inventory_summaries != [
            "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=1 receipt_pending=false"
        ]:
            raise RuntimeError("the separately loaded Fabric inventory callback did not commit exactly once")
        callback = re.search(
            r"world_id=([^ ]+) epoch=([^ ]+) operation_sequence=(\d+) "
            r"idempotency_key=([^ ]+) generation=(\d+) uuid=([^ ]+) "
            r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            r"domain=player_inventory slot=0 before=minecraft:air:0 after=minecraft:diamond:1 "
            r"inventory_packet_id=(\d+) item_id=(\d+) callback_mod=rsfabric_m3_inventory_probe "
            r"server_thread=true exact_player=true exact_world=true other_slots_unchanged=true",
            inventory_callback_receipts[0],
        )
        inventory_packet = re.fullmatch(
            r"INVENTORY_SYNC_RECEIVED packet_id=(\d+) window_id=0 revision=\d+ slot_count=46 "
            r"slot=36 item_id=(\d+) count=1 observations=\d+",
            inventory_packets[-1] if inventory_packets else "",
        )
        mod_loaded = [
            line for line in output.splitlines() if line.startswith(INVENTORY_CALLBACK_MOD_LOADED)
        ]
        mod = re.search(
            r"enabled=true callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
            r"domain=player_inventory slot=0 item_id=(\d+) inventory_packet_id=(\d+)",
            mod_loaded[0] if len(mod_loaded) == 1 else "",
        )
        if callback is None or inventory_packet is None or mod is None:
            raise RuntimeError("inventory callback, Fabric Mod registration, or actual client packet evidence is malformed")
        callback_matches = (
            callback.group(1) == action_world_id
            and callback.group(1) == committed.group(1)
            and callback.group(2) == committed.group(2)
            and callback.group(3) == committed.group(3)
            and callback.group(4) == committed.group(4)
            and callback.group(5) == snapshot_generation.group(1)
            and callback.group(6) == action_uuid == committed.group(5)
            and callback.group(7) == mod.group(2) == inventory_packet.group(1)
            and callback.group(8) == mod.group(1) == inventory_packet.group(2)
        )
        if not callback_matches:
            raise RuntimeError("Rust permit, independent Mod callback, Rust snapshot, and client inventory packet differ")
        inventory_callback_evidence = {
            "callbackId": "rsfabric_m3_inventory_probe:player_block_break_after",
            "domain": "player_inventory",
            "slot": 0,
            "before": {"item": "minecraft:air", "count": 0},
            "after": {"item": "minecraft:diamond", "count": 1},
            "sameActionIdentity": True,
            "clientObservedPacketId": int(inventory_packet.group(1)),
            "clientObservedItemId": int(inventory_packet.group(2)),
        }

    evidence = {
        "worldId": action_world_id,
        "worldName": action_level,
        "epoch": snapshot.group(2),
        "snapshotIdempotencyKey": snapshot_idempotency_key,
        "playerUuid": action_uuid,
        "position": list(action_position),
        "worldReceipt": f"v1:{action_receipt}",
        "clientSawAirAfterBreak": True,
        "acceptedReceiptCount": 1,
    }
    if inventory_callback_evidence is not None:
        evidence["inventoryCallback"] = inventory_callback_evidence
    return evidence


def reserve_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def remove_owned_fixture(fixture):
    if fixture.is_symlink() or not fixture.is_dir():
        return
    marker = fixture / FIXTURE_MARKER_NAME
    if marker.is_symlink() or not marker.is_file():
        return
    if marker.read_text(encoding="ascii") == FIXTURE_MARKER_CONTENT:
        shutil.rmtree(fixture)


def install_fixture(source, destination, frontend_jar, java_port, run_id, inventory_probe_mod=None):
    required = (
        "fabric-server-launch.jar",
        "fabric-server-launcher.properties",
        "server.jar",
        "libraries",
        "mods",
        "eula.txt",
    )
    missing = [name for name in required if not (source / name).exists()]
    if missing:
        raise ValueError(f"installed Fabric source is missing required inputs: {missing}")

    destination.mkdir(parents=True)
    try:
        (destination / FIXTURE_MARKER_NAME).write_text(FIXTURE_MARKER_CONTENT, encoding="ascii")
    except BaseException:
        shutil.rmtree(destination)
        raise
    for name in required:
        origin = source / name
        target = destination / name
        if origin.is_dir():
            shutil.copytree(origin, target)
        else:
            shutil.copy2(origin, target)

    mods = destination / "mods"
    for candidate in mods.glob("rs-fabric-frontend-*.jar"):
        candidate.unlink()
    shutil.copy2(frontend_jar, mods / frontend_jar.name)
    if inventory_probe_mod is not None:
        shutil.copy2(inventory_probe_mod, mods / inventory_probe_mod.name)
    (destination / "server.properties").write_text(
        "\n".join(
            (
                f"level-name=rs-fabric-m3-{run_id}",
                "server-ip=127.0.0.1",
                f"server-port={java_port}",
                "online-mode=false",
                "motd=RS-Fabric isolated M3 installed profile",
                "enable-rcon=false",
                "enable-query=false",
                "view-distance=3",
                "simulation-distance=3",
            )
        )
        + "\n",
        encoding="ascii",
    )


def run_checked(command, cwd, environment, log_path, timeout):
    with log_path.open("wb") as log:
        subprocess.run(
            command,
            cwd=cwd,
            env=environment,
            stdout=log,
            stderr=subprocess.STDOUT,
            check=True,
            timeout=timeout,
        )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-directory", type=Path, required=True)
    parser.add_argument("--cache-root", type=Path, default=DEFAULT_CACHE_ROOT)
    parser.add_argument(
        "--jdk17-home",
        type=Path,
        default=REPOSITORY.parent / "rs-fabric-cache" / "toolchains" / "jdk-17",
    )
    parser.add_argument(
        "--gradle-jdk-home", type=Path, default=Path("/usr/lib/jvm/java-25-openjdk-amd64")
    )
    parser.add_argument(
        "--gradle-home",
        type=Path,
        default=REPOSITORY.parent / "rs-fabric-cache" / "gradle-home",
    )
    parser.add_argument("--skip-build", action="store_true")
    parser.add_argument("--keep-fixture", action="store_true")
    parser.add_argument(
        "--player-action-and-reload",
        action="store_true",
        help="break one real glass block through Rust and verify the saved Air state after a same-world restart",
    )
    parser.add_argument(
        "--player-inventory-callback-and-reload",
        action="store_true",
        help="run an independent Fabric inventory callback through Rust, observe the packet, and verify saved playerdata after same-world restart",
    )
    args = parser.parse_args()

    if args.player_action_and_reload and args.player_inventory_callback_and_reload:
        raise SystemExit("player-action and player-inventory-callback profiles are mutually exclusive")
    action_profile = args.player_action_and_reload or args.player_inventory_callback_and_reload
    inventory_callback_profile = args.player_inventory_callback_and_reload

    if os.name != "posix":
        raise SystemExit("the installed M3 runtime smoke currently requires Linux")
    source = args.server_directory.resolve(strict=True)
    cache_root = args.cache_root.resolve()
    cache_root.mkdir(parents=True, exist_ok=True)
    temporary_root = cache_root / "tmp"
    temporary_root.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    evidence = cache_root / "evidence" / run_id
    evidence.mkdir(parents=True)
    fixture = cache_root / "fixtures" / run_id
    fixture.parent.mkdir(parents=True, exist_ok=True)
    runtime_log = evidence / ("action-runtime.log" if action_profile else "runtime.log")
    client_log = evidence / ("action-client.log" if action_profile else "client.log")
    gradle_log = evidence / "gradle.log"
    cargo_log = evidence / "cargo.log"

    environment = os.environ.copy()
    environment.update(
        {
            "TMPDIR": str(temporary_root),
            "GRADLE_USER_HOME": str(args.gradle_home.resolve()),
            "CARGO_TARGET_DIR": str((cache_root / "cargo-target").resolve()),
            "RS_FABRIC_JDK17_HOME": str(args.jdk17_home.resolve(strict=True)),
            "RS_FABRIC_GRADLE_JDK_HOME": str(args.gradle_jdk_home.resolve(strict=True)),
            "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str((FRONTEND / "build" / "libs").resolve()),
        }
    )
    environment["PATH"] = (
        str(args.gradle_jdk_home.resolve(strict=True) / "bin")
        + os.pathsep
        + environment.get("PATH", "")
    )

    if not args.skip_build:
        gradle_command = [
            str(FRONTEND / "gradlew"),
            "--no-daemon",
            "--console=plain",
            "--warning-mode=all",
            f"-Dorg.gradle.java.home={args.gradle_jdk_home.resolve(strict=True)}",
            f"-Dorg.gradle.java.installations.paths={args.jdk17_home.resolve(strict=True)}",
            "bridgeJar",
            "observerAgentJar",
            "compileWorldAuthorityFdNativeAgent",
            "remapJar",
        ]
        if inventory_callback_profile:
            gradle_command.append("m3InventoryCallbackProbeModJar")
        run_checked(gradle_command, FRONTEND, environment, gradle_log, timeout=1200)
        cargo_command = [
            "cargo",
            "build",
            "--locked",
            "--features",
            "jvm-callback",
            "-p",
            "rs-fabric-runtime",
        ]
        run_checked(cargo_command, REPOSITORY, environment, cargo_log, timeout=1200)

    runtime = environment["CARGO_TARGET_DIR"] + "/debug/rs-fabric-runtime"
    frontend_jar = FRONTEND / "build" / "libs" / "rs-fabric-frontend-0.1.0.jar"
    bridge_jar = FRONTEND / "build" / "libs" / "rs-fabric-bridge.jar"
    observer_jar = FRONTEND / "build" / "libs" / "rs-fabric-frontend-agent.jar"
    native_agent = FRONTEND / "build" / "libs" / "librs-fabric-world-authority.so"
    for artifact in (Path(runtime), frontend_jar, bridge_jar, observer_jar, native_agent):
        if not artifact.is_file():
            raise RuntimeError(f"required runtime artifact is missing: {artifact}")
    inventory_probe_mod = FRONTEND / "build" / "libs" / "rs-fabric-m3-inventory-callback-probe-mod.jar"
    if inventory_callback_profile and not inventory_probe_mod.is_file():
        raise RuntimeError(f"required independent M3 inventory probe Mod is missing: {inventory_probe_mod}")

    rust_port = reserve_port()
    java_port = reserve_port()
    while java_port == rust_port:
        java_port = reserve_port()
    process = None
    try:
        install_fixture(
            source,
            fixture,
            frontend_jar,
            java_port,
            run_id,
            inventory_probe_mod if inventory_callback_profile else None,
        )
        java_server_properties_sha256 = sha256(fixture / "server.properties")
        environment.update(
            {
                "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
                "RS_FABRIC_OFFLINE_AUTH": "1",
            }
        )
        with runtime_log.open("wb") as log:
            process = subprocess.Popen(
                [
                    runtime,
                    (
                        "--m3-player-inventory-callback-smoke"
                        if inventory_callback_profile
                        else "--m3-player-action-smoke" if args.player_action_and_reload else "--m3-player-session"
                    ),
                    str(fixture),
                ],
                cwd=fixture,
                env=environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        wait_for_markers(
            process,
            runtime_log,
            [
                WORLD_READY,
                SERVER_PROPERTIES_SNAPSHOT_APPLIED,
                JAVA_LISTENER_VERIFIED,
                TRANSPORT_READY,
                *([INVENTORY_CALLBACK_MOD_LOADED] if inventory_callback_profile else []),
            ],
            timeout=900,
        )

        client_command = [
            sys.executable,
            str(REPOSITORY / "scripts" / "phase1-smoke.py"),
            "--host",
            "127.0.0.1",
            "--port",
            str(rust_port),
            "--timeout",
            "90",
            "--username",
            "M3Installed",
            "--allow-variable-spawn",
            "--allow-uncompressed",
            "--fabric-server-budget",
        ]
        inventory_packet_ids = None
        if inventory_callback_profile:
            mod_loaded = [
                line for line in read_recent(runtime_log).splitlines()
                if line.startswith(INVENTORY_CALLBACK_MOD_LOADED)
            ]
            mod_match = re.search(r"item_id=(\d+) inventory_packet_id=(\d+)", mod_loaded[0]) if len(mod_loaded) == 1 else None
            if mod_match is None:
                raise RuntimeError("independent M3 inventory probe Mod did not report its exact item and packet IDs")
            inventory_packet_ids = (int(mod_match.group(2)), int(mod_match.group(1)))
        if action_profile:
            client_command.extend(("--m3-break-block", "auto", "--m3-break-block-state-id", "auto"))
            if inventory_callback_profile:
                client_command.extend((
                    "--expect-inventory-packet-id", str(inventory_packet_ids[0]),
                    "--expect-inventory-item-id", str(inventory_packet_ids[1]),
                    "--expect-inventory-item-count", "1",
                    "--expect-inventory-after-m3-break",
                ))
        else:
            client_command.extend(("--hold-open-seconds", "2"))
        with client_log.open("wb") as log:
            subprocess.run(
                client_command,
                cwd=REPOSITORY,
                env=environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                check=True,
                timeout=120,
            )

        status = process.wait(timeout=300)
        if status != 0:
            raise RuntimeError(f"installed M3 runtime exited with {status}:\n{read_recent(runtime_log)}")
        output = runtime_log.read_text(encoding="utf-8", errors="replace")
        client_output = client_log.read_text(encoding="utf-8", errors="replace")
        for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED"):
            if marker not in output:
                raise RuntimeError(f"runtime evidence is missing {marker}:\n{output[-16000:]}")
        if "LOGIN_AND_CHUNKS_OK" not in client_output:
            raise RuntimeError(
                "Protocol 763 client did not complete login and chunk receipt:\n"
                f"{client_output[-8000:]}"
            )
        if action_profile:
            if "M3_PLAYER_BLOCK_BREAK_OK" not in client_output:
                raise RuntimeError(
                    "Protocol 763 client did not complete the real M3 block break:\n"
                    f"{client_output[-8000:]}"
                )
            if (
                PLAYER_ACTION_RECEIPTS_ACCEPTED not in output
                or PLAYER_ACTION_WORLD_SNAPSHOT not in output
                or "action_receipt=v1:" not in output
                or "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED " not in output
                or "RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE " not in output
                or (inventory_callback_profile and INVENTORY_CALLBACK_COMMITTED not in output)
            ):
                raise RuntimeError(
                    "the Rust action transaction, exact Java world snapshot, and receipt were not all accepted:\n"
                    f"{output[-16000:]}"
                )
        elif "M3_CLIENT_HOLD_OPEN_COMPLETE" not in client_output:
            raise RuntimeError(
                "Protocol 763 client did not complete its hold-open verification:\n"
                f"{client_output[-8000:]}"
            )
        if "marker_prepared=false marker_registered=false owner=java" not in output:
            raise RuntimeError("installed profile did not prove marker-free Java world ownership")
        java_listener_lines = [
            line for line in output.splitlines() if line.startswith(JAVA_LISTENER_VERIFIED)
        ]
        snapshot_lines = [
            line for line in output.splitlines() if line.startswith(SERVER_PROPERTIES_SNAPSHOT_APPLIED)
        ]
        minecraft_bind_lines = [
            line for line in output.splitlines() if "Starting Minecraft server on " in line
        ]
        expected_java_bind = f"127.0.0.1:{java_port}"
        expected_properties_sha256 = java_server_properties_sha256
        if len(snapshot_lines) != 1 or (
            f"sha256={expected_properties_sha256}" not in snapshot_lines[0]
        ):
            raise RuntimeError(
                "Minecraft did not load the exact immutable server.properties snapshot before binding"
            )
        if len(minecraft_bind_lines) != 1 or expected_java_bind not in minecraft_bind_lines[0]:
            raise RuntimeError(
                "Minecraft did not emit exactly one startup bind line for the expected loopback endpoint"
            )
        if output.index(snapshot_lines[0]) >= output.index(minecraft_bind_lines[0]):
            raise RuntimeError(
                "the immutable server.properties snapshot was not applied before Minecraft's listener bind"
            )
        if len(java_listener_lines) == 1 and output.index(minecraft_bind_lines[0]) >= output.index(
            java_listener_lines[0]
        ):
            raise RuntimeError("Minecraft listener bind verification was not emitted after startup")
        if len(java_listener_lines) != 1 or (
            f"bind={expected_java_bind}" not in java_listener_lines[0]
            or f"properties_sha256={expected_properties_sha256}" not in java_listener_lines[0]
            or "online_mode=false" not in java_listener_lines[0]
            or "rcon_listener=disabled" not in java_listener_lines[0]
            or "query_listener=disabled" not in java_listener_lines[0]
        ):
            raise RuntimeError(
                "installed profile did not verify the exact loopback Java listener, snapshot, and disabled auxiliary listeners"
            )
        if "RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY owner_map_ticks=" not in output or (
            "rust_owned_domain_mask=0 java_owned_domain_mask=2047" not in output
        ):
            raise RuntimeError("installed runtime did not retain the Java-owned world-domain mask")
        if "All dimensions are saved" not in output or "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE" not in output:
            raise RuntimeError("installed server did not save all dimensions and finish its stop callback")
        tick_summary = re.search(
            r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
            r"rust_grants=(\d+) java_acks=(\d+) failure=None",
            output,
        )
        if tick_summary is None or tick_summary.group(1) != tick_summary.group(2):
            raise RuntimeError("installed runtime did not finish with matching Rust grants and Java ACKs")
        completed_sessions = [
            line for line in output.splitlines() if line.startswith(SESSION_COMPLETE)
        ]
        if len(completed_sessions) != 1 or "rust_disconnect=true java_close=true" not in completed_sessions[0]:
            raise RuntimeError("installed runtime did not close exactly one complete Rust/Java player session")
        observer_report_lines = [
            line for line in output.splitlines() if line.startswith(OBSERVER_REPORT_RESERVED)
        ]
        if len(observer_report_lines) != 1:
            raise RuntimeError("runtime did not reserve exactly one observer report path")
        observer_report_source = Path(observer_report_lines[0][len(OBSERVER_REPORT_RESERVED) :])
        if not observer_report_source.is_file():
            raise RuntimeError(f"M3 observer did not publish its report: {observer_report_source}")
        observer_report = evidence / "observer-report.json"
        shutil.copy2(observer_report_source, observer_report)
        observer_data = json.loads(observer_report.read_text(encoding="utf-8"))
        observer_requirements = {
            "schemaVersion": 1,
            "capturePoint": "class-definition-input",
            "probeClass": "net/minecraft/server/MinecraftServer",
            "probeMarkerObserved": True,
            "inFlightClassObservationCount": 0,
            "droppedClassCount": 0,
            "oversizedClassFileCount": 0,
            "mixinMethodObservationsComplete": True,
        }
        mismatched_observer_fields = {
            key: (observer_data.get(key), expected)
            for key, expected in observer_requirements.items()
            if observer_data.get(key) != expected
        }
        if mismatched_observer_fields or observer_data.get("capturedClassCount", 0) <= 0:
            raise RuntimeError(
                f"post-Mixin observer report is incomplete: {mismatched_observer_fields}; "
                f"capturedClassCount={observer_data.get('capturedClassCount')}"
            )

        action_evidence = None
        reload_evidence = None
        if action_profile:
            action_evidence = verify_player_action_identity(
                output,
                client_output,
                require_inventory_callback=inventory_callback_profile,
            )
            action_world_id = action_evidence["worldId"]
            action_level = action_evidence["worldName"]
            action_uuid = action_evidence["playerUuid"]
            action_position = tuple(action_evidence["position"])

            observer_report_source.unlink()
            observer_report_source.with_name(observer_report_source.name + ".lock").unlink(missing_ok=True)
            process = None

            reload_rust_port = reserve_port()
            while reload_rust_port in (rust_port, java_port):
                reload_rust_port = reserve_port()
            reload_runtime_log = evidence / "reload-runtime.log"
            reload_client_log = evidence / "reload-client.log"
            environment["RS_FABRIC_BIND"] = f"127.0.0.1:{reload_rust_port}"
            with reload_runtime_log.open("wb") as log:
                process = subprocess.Popen(
                    [
                        runtime,
                        (
                            "--m3-player-inventory-callback-smoke-reload"
                            if inventory_callback_profile
                            else "--m3-player-action-smoke-reload"
                        ),
                        str(fixture),
                        ",".join(map(str, action_position)),
                    ],
                    cwd=fixture,
                    env=environment,
                    stdout=log,
                    stderr=subprocess.STDOUT,
                    start_new_session=True,
                )
            wait_for_markers(
                process,
                reload_runtime_log,
                [
                    WORLD_READY,
                    SERVER_PROPERTIES_SNAPSHOT_APPLIED,
                    JAVA_LISTENER_VERIFIED,
                    TRANSPORT_READY,
                    *([INVENTORY_CALLBACK_MOD_LOADED] if inventory_callback_profile else []),
                ],
                timeout=900,
            )
            reload_client_command = [
                sys.executable,
                str(REPOSITORY / "scripts" / "phase1-smoke.py"),
                "--host",
                "127.0.0.1",
                "--port",
                str(reload_rust_port),
                "--timeout",
                "90",
                "--username",
                "M3Installed",
                "--allow-variable-spawn",
                "--allow-uncompressed",
                "--fabric-server-budget",
                "--expect-block-update",
                "auto",
            ]
            if inventory_callback_profile:
                reload_client_command.extend((
                    "--expect-inventory-packet-id", str(inventory_packet_ids[0]),
                    "--expect-inventory-item-id", str(inventory_packet_ids[1]),
                    "--expect-inventory-item-count", "1",
                ))
            with reload_client_log.open("wb") as log:
                subprocess.run(
                    reload_client_command,
                    cwd=REPOSITORY,
                    env=environment,
                    stdout=log,
                    stderr=subprocess.STDOUT,
                    check=True,
                    timeout=120,
                )
            reload_status = process.wait(timeout=300)
            reload_output = reload_runtime_log.read_text(encoding="utf-8", errors="replace")
            reload_client_output = reload_client_log.read_text(encoding="utf-8", errors="replace")
            process = None
            reload_world_id, reload_level = installed_world_identity(reload_output, "reload")
            reload_completed_sessions = [
                line for line in reload_output.splitlines() if line.startswith(SESSION_COMPLETE)
            ]
            if len(reload_completed_sessions) != 1:
                raise RuntimeError("saved-world reload did not complete exactly one Rust/Java session")
            reload_uuid = reload_completed_sessions[0].split("uuid=", 1)[1].split()[0]
            reload_persistence_lines = [
                line
                for line in reload_output.splitlines()
                if line.startswith(PLAYER_ACTION_PERSISTENCE_RELOADED)
            ]
            persisted_position = (
                re.search(
                    r"position=(?:BlockPos|class_2338)\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}",
                    reload_persistence_lines[0],
                )
                if len(reload_persistence_lines) == 1
                else None
            )
            reload_air_update = any(
                line.startswith(f"BLOCK_UPDATE_RECEIVED position={action_position} ")
                and "state_id=0" in line
                for line in reload_client_output.splitlines()
            )
            reload_inventory_readback = (
                "RS_FABRIC_M3_PLAYER_PERSISTENCE_PLAYER phase=inventory-callback-reload "
                in reload_output
                and "item=minecraft:diamond" in reload_output
                and "count=1 empty_other_slots=true exact_player=true" in reload_output
                and any(line.startswith(INVENTORY_SYNC_RECEIVED) for line in reload_client_output.splitlines())
            )
            if inventory_callback_profile:
                reload_mod_loaded = [
                    line for line in reload_output.splitlines()
                    if line.startswith(INVENTORY_CALLBACK_MOD_LOADED)
                ]
                reload_mod = re.fullmatch(
                    r"RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED enabled=true "
                    r"callback_id=rsfabric_m3_inventory_probe:player_block_break_after "
                    r"domain=player_inventory slot=0 item_id=(\d+) inventory_packet_id=(\d+)",
                    reload_mod_loaded[0] if len(reload_mod_loaded) == 1 else "",
                )
                if (
                    reload_mod is None
                    or (int(reload_mod.group(2)), int(reload_mod.group(1))) != inventory_packet_ids
                ):
                    raise RuntimeError(
                        "saved-world reload did not load the same enabled inventory callback Mod and Protocol 763 IDs"
                    )
            if reload_status != 0 or (
                reload_world_id != action_world_id
                or reload_level != action_level
                or reload_uuid != action_uuid
                or persisted_position is None
                or tuple(map(int, persisted_position.groups())) != action_position
                or "block=minecraft:air state_id=0 loaded=true write=false view_match=true exact_player=true"
                not in reload_output
                or not reload_air_update
                or (inventory_callback_profile and not reload_inventory_readback)
                or "All dimensions are saved" not in reload_output
            ):
                raise RuntimeError(
                    "same-world reload did not read back and send the exact saved Air state to the same Protocol 763 identity:\n"
                    f"runtime exit={reload_status}\n{reload_output[-16000:]}\n{reload_client_output[-8000:]}"
                )
            reload_tick_summary = re.search(
                r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
                r"rust_grants=(\d+) java_acks=(\d+) failure=None",
                reload_output,
            )
            if reload_tick_summary is None or reload_tick_summary.group(1) != reload_tick_summary.group(2):
                raise RuntimeError("saved-world reload did not retain matching Rust grants and Java ACKs")
            reload_observer_lines = [
                line for line in reload_output.splitlines() if line.startswith(OBSERVER_REPORT_RESERVED)
            ]
            if len(reload_observer_lines) != 1:
                raise RuntimeError("saved-world reload did not reserve exactly one post-Mixin report")
            reload_observer_source = Path(reload_observer_lines[0][len(OBSERVER_REPORT_RESERVED) :])
            if not reload_observer_source.is_file():
                raise RuntimeError(f"saved-world reload observer did not publish its report: {reload_observer_source}")
            reload_observer_report = evidence / "reload-observer-report.json"
            shutil.copy2(reload_observer_source, reload_observer_report)
            reload_observer_data = json.loads(reload_observer_report.read_text(encoding="utf-8"))
            if any(
                reload_observer_data.get(key) != value
                for key, value in observer_requirements.items()
            ) or reload_observer_data.get("capturedClassCount", 0) <= 0:
                raise RuntimeError("saved-world reload post-Mixin observer report is incomplete")
            reload_observer_source.unlink()
            reload_observer_source.with_name(reload_observer_source.name + ".lock").unlink(missing_ok=True)
            reload_evidence = {
                "runtimeCommand": (
                    "--m3-player-inventory-callback-smoke-reload"
                    if inventory_callback_profile
                    else "--m3-player-action-smoke-reload"
                ),
                "runtimeExitCode": reload_status,
                "worldId": reload_world_id,
                "worldName": reload_level,
                "playerUuid": reload_uuid,
                "rustBind": f"127.0.0.1:{reload_rust_port}",
                "sameWorld": True,
                "position": list(action_position),
                "serverReadAirFromSavedWorld": True,
                "sameClientIdentitySawAir": True,
                "serverReadDiamondFromSavedPlayerdata": reload_inventory_readback if inventory_callback_profile else None,
                "sameClientIdentitySawDiamond": reload_inventory_readback if inventory_callback_profile else None,
                "logs": {
                    "runtime": {"path": reload_runtime_log.name, "bytes": reload_runtime_log.stat().st_size, "sha256": sha256(reload_runtime_log)},
                    "client": {"path": reload_client_log.name, "bytes": reload_client_log.stat().st_size, "sha256": sha256(reload_client_log)},
                    "observerReport": {"path": reload_observer_report.name, "bytes": reload_observer_report.stat().st_size, "sha256": sha256(reload_observer_report)},
                },
            }

        report = {
            "schema": 1,
            "runtimeCommand": (
                "--m3-player-inventory-callback-smoke"
                if inventory_callback_profile
                else "--m3-player-action-smoke"
                if args.player_action_and_reload
                else "--m3-player-session"
            ),
            "serverSource": str(source),
            "fixture": str(fixture),
            "world": f"rs-fabric-m3-{run_id}",
            "minecraftVersion": "1.20.1",
            "fabricLoaderVersion": "0.19.5",
            "rustBind": f"127.0.0.1:{rust_port}",
            "javaServerBind": f"127.0.0.1:{java_port}",
            "runtimeExitCode": status,
            "markers": [
                WORLD_READY,
                SERVER_PROPERTIES_SNAPSHOT_APPLIED,
                JAVA_LISTENER_VERIFIED,
                TRANSPORT_READY,
                SESSION_COMPLETE,
                PROFILE_COMPLETE,
                *(
                    [
                        PLAYER_ACTION_RECEIPTS_ACCEPTED,
                        PLAYER_ACTION_WORLD_SNAPSHOT,
                        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED",
                        PLAYER_ACTION_PERSISTENCE_RELOADED,
                    ]
                    if args.player_action_and_reload
                    else []
                ),
                *(
                    [INVENTORY_CALLBACK_COMMITTED, "inventory_callback_receipt=v1:", INVENTORY_SYNC_RECEIVED]
                    if inventory_callback_profile
                    else []
                ),
            ],
            "javaServerListener": {
                "bind": expected_java_bind,
                "serverPropertiesSha256": expected_properties_sha256,
                "verifiedByJavaRuntime": True,
                "onlineMode": False,
                "rconListener": "disabled",
                "queryListener": "disabled",
            },
            "rustGrants": int(tick_summary.group(1)),
            "javaAcknowledgements": int(tick_summary.group(2)),
            "completedSessions": len(completed_sessions),
            "playerAction": action_evidence,
            "savedWorldReload": reload_evidence,
            "observer": {
                "capturedClassCount": observer_data["capturedClassCount"],
                "observedMixinMethodCount": observer_data["observedMixinMethodCount"],
                "mixinMethodObservationsComplete": observer_data["mixinMethodObservationsComplete"],
                "probeMarkerObserved": observer_data["probeMarkerObserved"],
            },
            "logs": {
                "runtime": {"path": runtime_log.name, "bytes": runtime_log.stat().st_size, "sha256": sha256(runtime_log)},
                "client": {"path": client_log.name, "bytes": client_log.stat().st_size, "sha256": sha256(client_log)},
                "observerReport": {"path": observer_report.name, "bytes": observer_report.stat().st_size, "sha256": sha256(observer_report)},
            },
            "buildLogs": None if args.skip_build else {
                "gradle": {"path": gradle_log.name, "bytes": gradle_log.stat().st_size, "sha256": sha256(gradle_log)},
                "cargo": {"path": cargo_log.name, "bytes": cargo_log.stat().st_size, "sha256": sha256(cargo_log)},
            },
            "scope": (
                "one separate Fabric Mod PlayerBlockBreakEvents.AFTER callback adding exactly one diamond to player slot zero under a versioned Rust permit, read-only Rust receipt, immediate Protocol 763 inventory packet, normal playerdata save, and same-world/same-player restart readback; Java remains the inventory writer and this does not claim arbitrary Mod compatibility or M3 Exit"
                if inventory_callback_profile
                else
                "one offline Protocol 763 Glass-to-Air action through Rust sequence and world-receipt validation, Java projection, same-client observation, normal save, same-world restart, and saved-state readback; Java remains the physical world writer and this does not claim general Hybrid or M3 Exit"
                if args.player_action_and_reload
                else "one offline Protocol 763 session through Rust transport into an installed Fabric 1.20.1 server; this does not claim Rust world mutation or M3 Exit"
            ),
        }
        report_path = evidence / "result.json"
        report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"M3_INSTALLED_PLAYER_SESSION_OK report={report_path} sha256={sha256(report_path)}")
        if observer_report_source.exists():
            observer_report_source.unlink()
            observer_report_source.with_name(observer_report_source.name + ".lock").unlink(missing_ok=True)
    finally:
        if process is not None and not terminate_and_reap(
            process,
            30,
            lambda: os.killpg(process.pid, signal.SIGTERM),
            lambda: os.killpg(process.pid, signal.SIGKILL),
        ):
            raise TimeoutError("installed M3 runtime child remained alive after SIGKILL")
        if not args.keep_fixture and fixture.is_dir():
            remove_owned_fixture(fixture)


if __name__ == "__main__":
    main()

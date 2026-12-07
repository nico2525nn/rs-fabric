#!/usr/bin/env python3
"""Check repeat STOP write admission on disposable offline Minecraft 1.20.1 worlds.

Use a pristine flat Fabric server template with Survival spawn near (100,-60,100),
Glass at (100,-60,102) and (101,-60,102), and the pinned frontend and Fabric API.
The runner makes separate copies for the cross-cell and same-cell Vanilla datapacks.
"""

from __future__ import annotations

import argparse
from contextlib import redirect_stdout
import importlib.util
import json
import math
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import time
from unittest.mock import patch

import rs_events


def load_smoke():
    path = Path(__file__).with_name("m3-persistent-rust-player-action-smoke.py")
    spec = importlib.util.spec_from_file_location("m3_persistent_action_smoke", path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load smoke helper {path}")
    smoke = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(smoke)
    return smoke


action_smoke = load_smoke()
phase1 = action_smoke.phase1_smoke
time_smoke = action_smoke.time_smoke
FIRST, SECOND = (100, -60, 102), (101, -60, 102)
GLASS, GOLD = 519, 2091
USERNAME = "M3StopOverlap"
SECOND_RECEIPT = "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED generation=1 operation_sequence=2 "
RETAINED = "M3_STOP_OVERLAP_GOLD_RETAINED"
DENIED = (
    "RS_FABRIC_M3_PENDING_RUST_WORLD_CELL_WRITE_DENIED operation_sequence=2 "
    "position=100,-60,102 current=minecraft:gold_block requested=minecraft:stone "
    "pending_rust_mutation=true tracked_cell=true player_break_scope=false "
    "reason=world-write-would-race-rust-commit"
)
QUARANTINED = "RS_FABRIC_M3_WORLD_TIME_PERSISTENCE_QUARANTINED"
WORLD_COMMIT = "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED "
COMMIT_BEGUN = "RS_FABRIC_M3_PLAYER_ACTION_WORLD_COMMIT_BEGUN "
ARTIFACTS_FORCED = "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED "
UUID = r"[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"
NIL_UUID = "00000000-0000-0000-0000-000000000000"


def install_datapack(fixture, world_name, target):
    pack = fixture / world_name / "datapacks" / "stop-overlap"
    tags = pack / "data" / "minecraft" / "tags" / "functions"
    functions = pack / "data" / "rsfabtest" / "functions"
    tags.mkdir(parents=True)
    functions.mkdir(parents=True)
    (pack / "pack.mcmeta").write_text(
        json.dumps({"pack": {"pack_format": 15, "description": "M3 repeat STOP overlap"}}), encoding="utf-8"
    )
    (tags / "tick.json").write_text(
        json.dumps({"values": ["rsfabtest:when_second_gold"]}), encoding="utf-8"
    )
    (functions / "when_second_gold.mcfunction").write_text(
        "execute in minecraft:overworld if block 100 -60 102 minecraft:gold_block "
        "if block 101 -60 102 minecraft:gold_block unless data storage rsfabtest:fixture attempted "
        "run function rsfabtest:try_tracked_write\n", encoding="utf-8"
    )
    x, y, z = target
    (functions / "try_tracked_write.mcfunction").write_text(
        "data modify storage rsfabtest:fixture attempted set value 1b\n"
        f"setblock {x} {y} {z} minecraft:stone\n"
        f"execute if block {x} {y} {z} minecraft:gold_block run say {RETAINED}\n", encoding="utf-8"
    )
    return {file.relative_to(pack).as_posix(): time_smoke.sha256(file) for file in sorted(pack.rglob("*")) if file.is_file()}


def run_client(port, timeout, readback):
    options = dict(username=USERNAME, require_fixed_spawn=False, allow_uncompressed=True,
                   max_response_packet_count=phase1.FABRIC_SERVER_MAX_RESPONSE_PACKET_COUNT)
    timeout = action_smoke._client_timeout(timeout)
    phase1.verify_status("127.0.0.1", port, timeout)
    if readback:
        return phase1.verify_login_and_chunks(
            "127.0.0.1", port, timeout, expect_block_in_chunk=(*FIRST, GOLD),
            expect_second_block_in_chunk=(*SECOND, GOLD), **options,
        )

    def select_target(observations, _position, _rotation, *, dimension, **_kwargs):
        latest = {}
        for kind, observation in observations:
            for target in (FIRST, SECOND):
                update = phase1.decode_auto_player_action_observation(kind, observation, target, dimension)
                if update is not None and update["stateId"] >= 0:
                    latest[target] = update["stateId"]
        if latest == {FIRST: GLASS, SECOND: GLASS}:
            return {"position": FIRST, "stateId": GLASS, "rayEntryDistance": 0.0,
                    "candidateUpdateCount": 2, "source": "chunk-data"}
        return None

    perform = phase1.perform_m3_player_block_break

    def aim_and_break(sock, target, spawn, initial, timeout, compression, threshold, maximum, *args, **kwargs):
        dx, dy, dz = (target[i] + 0.5 - spawn[i] for i in range(3))
        dy -= 1.62
        yaw = math.degrees(math.atan2(-dx, dz))
        pitch = -math.degrees(math.atan2(dy, math.hypot(dx, dz)))
        # Protocol 763 Set Player Rotation, in Survival at the fixture spawn.
        phase1.send_play_packet(sock, 22, struct.pack(">ff?", yaw, pitch, True), compression, threshold)
        time.sleep(0.15)
        return perform(sock, target, spawn, initial, timeout, compression, threshold, maximum, *args, **kwargs)

    with patch.multiple(
        phase1,
        select_m3_player_action_target_from_server_updates=select_target,
        player_view_ray_adjacent_block_after_target=lambda *_args: SECOND,
        perform_m3_player_block_break=aim_and_break,
    ):
        return phase1.verify_login_and_chunks(
            "127.0.0.1", port, timeout, break_block_position="auto", break_block_state_id="auto",
            break_block_final_state_id=GOLD, break_second_block=True, **options,
        )


def run_server(args, fixture, directory, label, *, readback=False, expect_rejection=False):
    java_port, rust_port = time_smoke.reserve_port(), time_smoke.reserve_port()
    while java_port == rust_port:
        rust_port = time_smoke.reserve_port()
    time_smoke.update_server_properties(fixture / "server.properties", java_port)
    cache = directory / f"{label}-cache"
    temp = directory / f"{label}-tmp"
    cache.mkdir(mode=0o700)
    temp.mkdir(mode=0o700)
    env = {
        "HOME": str(Path.home()), "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "XDG_CACHE_HOME": str(cache), "TMPDIR": str(temp),
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_JDK17_HOME": str(args.java_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(args.artifact_directory),
    }
    command = [str(args.runtime), "--m3-hybrid-server", str(fixture), "1", "--offline-loopback",
               "--rust-player-action-repeat-with-fabric-after"]
    log_path = directory / f"{label}-server.log"
    rs_events.attach(env, log_path)
    with log_path.open("xb") as log, (directory / f"{label}-client.log").open("x") as client_log:
        server = subprocess.Popen(command, cwd=fixture, env=env, stdin=subprocess.PIPE, stdout=log,
                                  stderr=subprocess.STDOUT, start_new_session=True)
        try:
            time_smoke.wait_for_log_marker(log_path, "Done (", server, args.timeout)
            with redirect_stdout(client_log):
                try:
                    client = run_client(rust_port, args.timeout, readback)
                except EOFError:
                    if not expect_rejection:
                        raise
                    client = None
                    print("Expected disconnect after the same-cell write rejection")
            if expect_rejection:
                exit_code = server.wait(timeout=args.timeout)
            else:
                exit_code = action_smoke._stop(server, args.timeout)
        finally:
            if server.poll() is None:
                action_smoke._stop(server, args.timeout)
    return rs_events.Run.from_log(log_path), {
        "exit": exit_code, "client": client, "serverLogSha256": time_smoke.sha256(log_path),
    }


def durable_world_commits(log, expected_revisions):
    commits = []
    forced = []
    for number, line in enumerate(log.splitlines(), 1):
        if line.startswith(ARTIFACTS_FORCED):
            match = re.fullmatch(
                rf"{ARTIFACTS_FORCED}revision=([1-9]\d*) participant_file_force=true "
                r"participant_directory_force=true region_file_force=true region_directory_force=true "
                r"region_force_worker_completed=true exact_region_chunk_readback=true digest=[0-9a-f]{64}",
                line,
            )
            if match is None:
                raise ValueError("malformed final force and readback record")
            forced.append((int(match[1]), number))
        elif line.startswith(WORLD_COMMIT):
            match = re.fullmatch(
                rf"{WORLD_COMMIT}sequence=([1-9]\d*) revision=([1-9]\d*) durable_revision=\2", line,
            )
            if match is None:
                raise ValueError("malformed durable world commit record")
            commits.append({"sequence": int(match[1]), "revision": int(match[2]), "rustAckLogLine": number})
    if (
        [record["revision"] for record in commits] != expected_revisions
        or [revision for revision, _ in forced] != expected_revisions
    ):
        raise ValueError("Java force/readback and Rust ACK did not cover the expected revisions")
    for commit, (revision, force_line) in zip(commits, forced):
        if force_line >= commit["rustAckLogLine"]:
            raise ValueError(f"Rust acknowledged revision {revision} before Java force/readback")
        commit["javaForceLogLine"] = force_line
    return commits


def fixture_commit_starts(log):
    rows = [line for line in log.splitlines() if line.startswith(COMMIT_BEGUN)]
    if len(rows) != 2:
        raise ValueError("expected two world commit starts in the same fixture session")
    starts = []
    for operation, (position, line) in enumerate(zip((FIRST, SECOND), rows), 1):
        cell = ",".join(map(str, position))
        match = re.fullmatch(
            rf"{COMMIT_BEGUN}tick_sequence=(?P<sequence>[1-9]\d*) revision={operation} "
            rf"operation_sequence={operation} idempotency_key=(?P<key>{UUID}) generation=1 "
            rf"player_uuid=(?P<player>{UUID}) position={cell} start_packet_sequence=[1-9]\d* "
            r"completion_packet_sequence=[1-9]\d*",
            line,
        )
        if match is None or match["key"] == NIL_UUID:
            raise ValueError("unexpected world commit start for fixture action")
        starts.append(match)
    if starts[0]["key"] == starts[1]["key"] or starts[0]["player"] != starts[1]["player"]:
        raise ValueError("the fixture starts must use fresh action keys for the same player")
    return starts


def prove_cross_cell(cross_run, first, restart_run, restart):
    log, restart_log = cross_run.console, restart_run.console
    receipt = re.search(
        rf"^{SECOND_RECEIPT}"
        rf"idempotency_key=(?P<key>{UUID}) world_sequence=(?P<sequence>[1-9]\d*) "
        r"durable_revision=2 durable_receipt=true packet_gate_released=true$",
        log, re.MULTILINE,
    )
    denied = re.search(rf"^{re.escape(DENIED)}$", log, re.MULTILINE)
    retained = log.find(RETAINED)
    if (
        denied is None or receipt is None or not denied.start() < retained < receipt.start()
        or QUARANTINED in log or "WORLD_AUTHORITY_JAVA_FALLBACK" in log
    ):
        raise ValueError("cross-cell test did not deny the write before the second durable receipt")
    starts = fixture_commit_starts(log)
    commits = durable_world_commits(log, [1, 2])
    if (
        [record["sequence"] for record in commits] != [int(start["sequence"]) for start in starts]
        or receipt.groupdict() != {"key": starts[1]["key"], "sequence": starts[1]["sequence"]}
    ):
        raise ValueError("cross-cell packet release did not match the second durable world commit")
    first["durableWorldCommits"] = commits
    first["receiptArtifactsForcedRevisions"] = [record["revision"] for record in commits]
    actions = first["client"]["playerActions"]
    if (
        [(action["position"], action["finalStateId"]) for action in actions]
        != [(list(FIRST), GOLD), (list(SECOND), GOLD)]
    ):
        raise ValueError("the client did not finish both fixture actions on one connection")
    if not re.search(
        r"^RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED revision=2 cells=2 bytes=[1-9]\d* complete=true$",
        restart_log, re.MULTILINE,
    ):
        raise ValueError("restart did not restore the two-cell revision-2 checkpoint")
    if {(tuple(cell["position"]), cell["stateId"]) for cell in restart["client"]["chunkBlockStates"]} != {
        (FIRST, GOLD), (SECOND, GOLD)
    }:
        raise ValueError("restart did not read both Gold blocks")
    first["ticks"] = time_smoke.validate_run(cross_run, first["exit"])
    restart["ticks"] = time_smoke.validate_run(restart_run, restart["exit"])


def prove_same_cell(log, run):
    starts = fixture_commit_starts(log)
    commits = durable_world_commits(log, [1])
    if (
        run["exit"] != 1 or run["client"] is not None
        or commits[0]["sequence"] != int(starts[0]["sequence"])
        or SECOND_RECEIPT in log or RETAINED not in log
        or not re.search(
            r"^RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_REJECTED generation=1 operation_sequence=2 "
            r"position=\S+\{x=101, y=-60, z=102\} current_state_id=2091 next_state_id=1$",
            log, re.MULTILINE,
        )
        or not re.search(
            rf"^{QUARANTINED} sequence=[1-9]\d+ reason=block-write-does-not-match-exact-player-action-intent$",
            log, re.MULTILINE,
        )
    ):
        raise ValueError("same-cell STOP did not fail closed at the exact Rust write guard")
    run["durableWorldCommits"] = commits
    run["receiptArtifactsForcedRevisions"] = [record["revision"] for record in commits]


def capture_provenance(repository, runtime):
    if time_smoke.uncommitted_source_status(repository):
        raise ValueError("runtime and smoke sources must remain clean for this test")
    source = subprocess.check_output(
        ["git", "rev-parse", "HEAD", "HEAD^{tree}"], text=True, cwd=repository,
    ).splitlines()
    return {"source": source, "runtimeSha256": time_smoke.sha256(runtime)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("runtime", "server-template", "artifact-directory", "java-home", "evidence-directory"):
        parser.add_argument(f"--{name}", type=Path, required=True)
    parser.add_argument("--timeout", type=float, default=90)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 120:
        parser.error("timeout must be 30 to 120 seconds")
    os.umask(0o077)
    for name in ("runtime", "server_template", "artifact_directory", "java_home"):
        setattr(args, name, getattr(args, name).resolve(strict=True))
    template = args.server_template
    evidence = args.evidence_directory.resolve()
    if template in (evidence, *evidence.parents) or Path("/tmp") in (evidence, *evidence.parents):
        parser.error("evidence must be outside the server template and /tmp")
    if any(path.is_symlink() for path in template.rglob("*")):
        parser.error("use a server template without symlinks")
    world_names = re.findall(r"^level-name=([\w.-]+)$", (template / "server.properties").read_text(), re.MULTILINE)
    if len(world_names) != 1 or world_names[0] in {".", ".."}:
        parser.error("server template must declare one local level-name")
    world_name = world_names[0]
    repository = Path(__file__).resolve().parents[1]
    provenance = capture_provenance(repository, args.runtime)

    evidence.mkdir(parents=True, exist_ok=True)
    directory = Path(tempfile.mkdtemp(prefix="m3-stop-overlap-", dir=evidence))
    print(f"M3_STOP_OVERLAP_RUN {directory}", flush=True)
    positive, negative = directory / "cross-cell", directory / "same-cell"
    pack_hashes = {}
    for name, fixture, target in (("crossCell", positive, FIRST), ("sameCell", negative, SECOND)):
        shutil.copytree(template, fixture)
        pack_hashes[name] = install_datapack(fixture, world_name, target)
    cross_run, cross = run_server(args, positive, directory, "cross-cell")
    restart_run, restart = run_server(args, positive, directory, "cross-cell-restart", readback=True)
    prove_cross_cell(cross_run, cross, restart_run, restart)
    same_run, same = run_server(args, negative, directory, "same-cell", expect_rejection=True)
    prove_same_cell(same_run.console, same)
    if capture_provenance(repository, args.runtime) != provenance:
        raise ValueError("source revision, source tree, or runtime digest changed during the test")
    report = {
        "result": "passed", **provenance, "datapackSha256": pack_hashes,
        "crossCell": cross, "restart": restart, "sameCell": same,
    }
    (directory / "result.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("M3_STOP_OVERLAP_OK", flush=True)


if __name__ == "__main__":
    main()

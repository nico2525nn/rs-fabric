#!/usr/bin/env python3
"""Verify one Rust-authorized Glass break survives a persistent Fabric-server restart."""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import time
import uuid
from pathlib import Path

from harness import (
    add_server_arguments,
    load_script,
    require_pinned,
    reserve_port,
    sha256_file,
    update_server_properties,
    wait_for_log,
)
from protocol763.wire import MAX_PROBE_TIMEOUT_SECONDS


time_smoke = load_script("m3-persistent-rust-time-smoke.py", "m3_persistent_rust_time_smoke")
GLASS_JAVA_STATE_ID = 519


def _one(log: str, marker: str) -> str:
    rows = [line for line in log.splitlines() if marker in line]
    if len(rows) != 1:
        raise ValueError(f"expected one {marker!r} log row; found {len(rows)}")
    return rows[0]


def _execution_environment_fields() -> dict[str, bool]:
    return {
        "displayUsed": False,
        "audioUsed": False,
        "prismLaunched": False,
        "desktopInputUsed": False,
        "githubActionsDispatched": False,
    }


def validate_action_run(
    log: str, client: dict, world_id: str, *, quarantined_exit_code: int | None = None
) -> dict[str, object]:
    """quarantined_exit_code: the run is expected to stop fail-closed after the durable action."""
    summary = (
        time_smoke.validate_run(log, 0)
        if quarantined_exit_code is None
        else time_smoke.validate_run(log, quarantined_exit_code, quarantined_stop=True)
    )
    _one(log, "RS_FABRIC_M3_HYBRID_AUTH_PROFILE mode=offline-loopback-test bind=127.0.0.1:")
    _one(log, "RS_FABRIC_M3_HYBRID_PLAYER_ACTION_PROFILE mode=glass-break-once auth=offline-loopback-test")
    action = client.get("playerAction")
    position = action.get("position") if isinstance(action, dict) else None
    updates = action.get("postStopBlockUpdates") if isinstance(action, dict) else None
    if (
        not isinstance(position, list)
        or len(position) != 3
        or any(not isinstance(value, int) or isinstance(value, bool) for value in position)
        or not isinstance(action.get("expectedInitialStateId"), int)
        or isinstance(action.get("expectedInitialStateId"), bool)
        or action.get("expectedInitialStateId") <= 0
        or action.get("finalStateId") != 0
        or not isinstance(updates, list)
        or not any(
            update.get("position") == position and update.get("stateId") == 0
            for update in updates
            if isinstance(update, dict)
        )
    ):
        raise ValueError("Protocol 763 client did not observe the exact Glass-to-Air immediate Air Block Update")

    intent_pattern = re.compile(
        r"RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id=(\S+) epoch=(\S+) operation_sequence=(\d+) "
        r"idempotency_key=(\S+) generation=(\d+) uuid=(\S+) phase=(start|stop) "
        r"position=(-?\d+),(-?\d+),(-?\d+) packet_sequence=\d+"
    )
    intents = [m for line in log.splitlines() if (m := intent_pattern.fullmatch(line))]
    identity = intents[0].groups()[:6] if len(intents) == 2 else ()
    if (
        len(intents) != 2
        or {m.group(7) for m in intents} != {"start", "stop"}
        or any(m.groups()[:6] != identity for m in intents)
        or [int(value) for value in intents[0].groups()[7:10]] != position
        or identity[0] != world_id
    ):
        raise ValueError("Rust START/STOP permits did not bind one exact persistent-world action")

    common = (
        f"world_id={identity[0]} epoch={identity[1]} operation_sequence={identity[2]} "
        f"idempotency_key={identity[3]} generation={identity[4]} uuid={identity[5]}"
    )
    committed = _one(log, "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED ")
    if not all(
        field in committed
        for field in (
            common,
            "dimension=minecraft:overworld",
            "expected=minecraft:glass result=minecraft:air state_id=0",
            "vanilla_handler=true server_thread=true durable=false",
        )
    ):
        raise ValueError("Java did not commit the correlated Glass-to-Air action")

    write = _one(log, "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED ")
    write_identity = (
        f"generation={identity[4]} operation_sequence={identity[2]} idempotency_key={identity[3]}"
    )
    if not all(
        field in write
        for field in (
            write_identity,
            "dimension=minecraft:overworld",
            f"phase=vanilla_break before=minecraft:glass before_state_id={GLASS_JAVA_STATE_ID} ",
            "after=minecraft:air after_state_id=0 single_use=true ",
            "physical_writer=vanilla-server-world wal_forced_before_write=true",
        )
    ):
        raise ValueError("world write was not a one-use WAL-forced Vanilla Glass break")
    for marker in (
        "RS_FABRIC_M3_PLAYER_ACTION_LIVE_WORLD_RECEIPT_ACCEPTED ",
        "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED ",
    ):
        if write_identity not in _one(log, marker):
            raise ValueError(f"{marker} did not match the committed action")
    _one(log, "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count=1 required=1")
    return {**summary, "worldId": world_id, "epoch": identity[1], "position": position}


def _stop(process: subprocess.Popen[bytes], timeout: float) -> int:
    if process.poll() is not None:
        return process.returncode or 0
    try:
        if process.stdin is not None:
            process.stdin.write(b"stop\n")
            process.stdin.flush()
        return process.wait(timeout=timeout)
    except (BrokenPipeError, OSError, subprocess.TimeoutExpired):
        os.killpg(process.pid, signal.SIGTERM)
        try:
            return process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGKILL)
            return process.wait(timeout=5)


def _client(run_directory: Path, number: int, port: int, timeout: float, username: str, position=None, server=None):
    """Run the Protocol 763 client. An automatic first break is pinned to the cell the server prepares."""
    report_path = run_directory / f"client-{number}.json"
    log_path = run_directory / f"client-{number}.log"
    target_file = run_directory / f"prepared-action-target-{number}.json"
    command = [
        sys.executable,
        str(Path(__file__).with_name("phase1-smoke.py")),
        "--host", "127.0.0.1", "--port", str(port), "--timeout", str(_client_timeout(timeout)),
        "--allow-variable-spawn",
        "--fabric-server-budget", "--allow-uncompressed",
        "--username", username, "--report", str(report_path),
    ]
    if position is None:
        command.extend(("--m3-break-block", "auto", "--m3-break-block-state-id", "auto",
                        "--m3-break-final-state-id", "0",
                        "--m3-break-prepared-target-file", str(target_file),
                        "--m3-break-prepared-target-timeout", str(max(1, int(_client_timeout(timeout))))))
    else:
        command.extend(("--expect-block-in-chunk", f"{position[0]},{position[1]},{position[2]}:0"))
    child = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        if position is None:
            _publish_prepared_target(server, target_file, timeout)
        stdout, stderr = child.communicate(timeout=timeout + 10)
    except BaseException:
        child.kill()
        child.communicate()
        raise
    log_path.write_text(stdout + stderr, encoding="utf-8")
    if child.returncode != 0:
        raise RuntimeError(f"Protocol 763 client failed; see {log_path}")
    return json.loads(report_path.read_text(encoding="utf-8"))["login"]


PREPARED_BASELINE = re.compile(
    r"RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED position=(-?\d+),(-?\d+),(-?\d+) "
    r"block=minecraft:glass state_id=519 "
)
WORLD_READY = re.compile(r"RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY world_id=([0-9a-f-]{36}) ")


def _publish_prepared_target(server: tuple[Path, subprocess.Popen[bytes]], target_file: Path, timeout: float) -> None:
    """Publish the exact Glass cell the server prepared, so the client targets it and no other."""
    log_path, process = server
    text = wait_for_log(log_path, process, ["RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED "], timeout, "runtime")
    baseline, world = PREPARED_BASELINE.search(text), WORLD_READY.search(text)
    if baseline is None or world is None:
        raise ValueError("server log lacks the prepared Glass cell or its world identity")
    record = {
        "schemaVersion": 1,
        "worldId": world[1],
        "position": [int(baseline[1]), int(baseline[2]), int(baseline[3])],
        "stateId": GLASS_JAVA_STATE_ID,
    }
    temporary = target_file.with_suffix(".tmp")
    temporary.write_text(json.dumps(record), encoding="utf-8")
    os.replace(temporary, target_file)


def _client_timeout(timeout: float) -> float:
    return min(timeout, MAX_PROBE_TIMEOUT_SECONDS)


def _server_command(runtime: Path, fixture: Path, action_once: bool) -> list[str]:
    command = [str(runtime), "--m3-hybrid-server", str(fixture), "1", "--offline-loopback"]
    if action_once:
        command.append("--rust-player-action-once")
    return command


def _remove_task_cache(run_directory: Path, cache: Path) -> None:
    if cache.parent != run_directory or cache.is_symlink() or not cache.is_dir():
        raise ValueError(f"refusing to remove a cache outside this smoke run: {cache}")
    for root, directories, files in os.walk(cache, topdown=True, followlinks=False):
        current = Path(root)
        os.chmod(current, 0o700)
        for name in directories:
            child = current / name
            if not child.is_symlink():
                os.chmod(child, 0o700)
        for name in files:
            child = current / name
            if not child.is_symlink():
                os.chmod(child, 0o600)
    shutil.rmtree(cache)


def run_server(runtime, fixture, artifacts, java_home, run_directory, number, timeout, username, position=None):
    java_port, rust_port = reserve_port(), reserve_port()
    while rust_port == java_port:
        rust_port = reserve_port()
    update_server_properties(fixture / "server.properties", java_port)
    log_path = run_directory / f"server-{number}.log"
    temp, cache = run_directory / f"tmp-{number}", run_directory / f"xdg-cache-{number}"
    temp.mkdir(mode=0o700)
    cache.mkdir(mode=0o700)
    env = {
        "HOME": str(Path.home()), "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "TMPDIR": str(temp), "XDG_CACHE_HOME": str(cache),
        "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
        "RS_FABRIC_JDK17_HOME": str(java_home),
        "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(artifacts),
    }
    command = _server_command(runtime, fixture, action_once=position is None)
    with log_path.open("xb") as log:
        process = subprocess.Popen(
            command, cwd=fixture, env=env, stdin=subprocess.PIPE, stdout=log,
            stderr=subprocess.STDOUT, start_new_session=True,
        )
        try:
            wait_for_log(log_path, process, ["RS_FABRIC_M3_RUST_TRANSPORT_LISTENING "], timeout, "runtime")
            wait_for_log(log_path, process, ["Done ("], timeout, "runtime")
            client = _client(run_directory, number, rust_port, timeout, username, position, (log_path, process))
            time.sleep(2)
        except BaseException as error:
            code = _stop(process, timeout)
            raise RuntimeError(f"server run {number} failed (exit={code}, log={log_path}): {error}") from error
        code = _stop(process, timeout)
    log = log_path.read_text(encoding="utf-8", errors="replace")
    return {"time": time_smoke.validate_run(log, code), "client": client, "log": log_path, "logSha256": sha256_file(log_path)}


def run(args: argparse.Namespace) -> dict[str, object]:
    for path in (args.runtime, args.server_template, args.artifact_directory, args.java_home):
        if path.is_symlink():
            raise ValueError(f"smoke input must not be a symlink: {path}")
    runtime, template = args.runtime.resolve(strict=True), args.server_template.resolve(strict=True)
    artifacts, java_home = args.artifact_directory.resolve(strict=True), args.java_home.resolve(strict=True)
    evidence = args.evidence_directory.expanduser().resolve()
    if Path("/tmp") in (evidence, *evidence.parents):
        raise ValueError("M3 smoke output must remain off /tmp")
    if not runtime.is_file() or not os.access(runtime, os.X_OK) or not all(p.is_dir() for p in (template, artifacts, java_home)):
        raise ValueError("runtime, server template, artifact directory, or JDK is invalid")
    expected = {
        "frontend": (template / "mods" / "rs-fabric-frontend-0.1.0.jar", time_smoke.FRONTEND_SHA256),
        "bridge": (artifacts / "rs-fabric-bridge.jar", time_smoke.BRIDGE_SHA256),
        "observerAgent": (artifacts / "rs-fabric-frontend-agent.jar", time_smoke.OBSERVER_AGENT_SHA256),
        "worldAuthorityAgent": (artifacts / "librs-fabric-world-authority.so", time_smoke.WORLD_AUTHORITY_AGENT_SHA256),
    }
    hashes = {name: require_pinned(path, digest, name) for name, (path, digest) in expected.items()}
    repository = Path(__file__).resolve().parents[1]
    if time_smoke.uncommitted_source_status(repository):
        raise ValueError("real-server smoke requires committed runtime and script sources")

    evidence.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    directory = evidence / f"m3-persistent-rust-action-{run_id}"
    directory.mkdir(mode=0o700)
    fixture = directory / "server"
    username = "M3RustAct" + run_id[:7]
    props = (template / "server.properties").read_text(encoding="utf-8").splitlines()
    names = [line.split("=", 1)[1] for line in props if line.startswith("level-name=")]
    if (
        len(names) != 1
        or not names[0]
        or names[0] in {".", ".."}
        or Path(names[0]).name != names[0]
        or "/" in names[0]
        or "\\" in names[0]
    ):
        raise ValueError("server.properties must contain one local level-name")
    world_name = names[0]
    report_path = evidence / f"m3-persistent-rust-action-{run_id}.json"
    try:
        shutil.copytree(template, fixture)
        first = run_server(runtime, fixture, artifacts, java_home, directory, 1, args.timeout, username)
        identity_path = fixture / world_name / ".rs-fabric-world-identity.json"
        identity = json.loads(identity_path.read_text(encoding="utf-8"))["world_id"]
        first_log = first["log"].read_text(encoding="utf-8", errors="replace")
        first["action"] = validate_action_run(first_log, first["client"], identity)
        position = first["action"]["position"]
        second = run_server(runtime, fixture, artifacts, java_home, directory, 2, args.timeout, username, position)
        blocks = second["client"].get("chunkBlockStates")
        if not isinstance(blocks, list) or not any(
            item.get("position") == position and item.get("stateId") == 0 for item in blocks if isinstance(item, dict)
        ):
            raise ValueError("restarted Protocol 763 client did not read Air at the saved action cell")
        if json.loads(identity_path.read_text(encoding="utf-8"))["world_id"] != identity:
            raise ValueError("world authority identity changed across restart")
        report = {
            "schemaVersion": 1, "result": "passed",
            "sourceRevision": subprocess.run(["git", "rev-parse", "HEAD"], cwd=repository, check=True, capture_output=True, text=True).stdout.strip(),
            "sourceTree": subprocess.run(["git", "rev-parse", "HEAD^{tree}"], cwd=repository, check=True, capture_output=True, text=True).stdout.strip(),
            "sourceFilesClean": True, "minecraft": "1.20.1", "protocol": 763,
            "worldName": world_name, "worldId": identity, "actionPosition": position,
            "firstRun": {"time": first["time"], "action": first["action"], "log": first["log"].name, "logSha256": first["logSha256"]},
            "restartRun": {"time": second["time"], "readback": blocks, "log": second["log"].name, "logSha256": second["logSha256"]},
            "artifactSha256": {"runtime": sha256_file(runtime), **hashes},
            "rawLogDirectory": directory.name, **_execution_environment_fields(),
        }
    finally:
        if fixture.exists():
            shutil.rmtree(fixture)
        for pattern in ("tmp-*", "xdg-cache-*"):
            for path in directory.glob(pattern):
                _remove_task_cache(directory, path)
    report["fixtureRemoved"] = not fixture.exists()
    report_path.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    report["reportPath"] = str(report_path)
    report["reportSha256"] = sha256_file(report_path)
    print("M3_PERSISTENT_RUST_PLAYER_ACTION_OK " + json.dumps(report, sort_keys=True))
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    add_server_arguments(parser)
    parser.add_argument("--timeout", type=float, default=90)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 600:
        parser.error("timeout must be 30-600 seconds")
    try:
        run(args)
    except (OSError, RuntimeError, TimeoutError, ValueError, subprocess.SubprocessError) as error:
        print(f"M3_PERSISTENT_RUST_PLAYER_ACTION_FAILED {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error


if __name__ == "__main__":
    main()

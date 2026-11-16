#!/usr/bin/env python3
"""Verify first-receipt End WAL promotion and cross-dimension cell preservation."""

import argparse
from contextlib import redirect_stdout
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import uuid


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
BASE_SMOKE = SCRIPTS / "m3-end-callback-region-crash-recovery-smoke.py"
PHASE4 = SCRIPTS / "phase4-smoke.py"
CAPTURE_ENV = "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_CAPTURE"
EXPECTATIONS_ENV = "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS"
BASELINE_MARKER = "RS_FABRIC_M3_DIMENSION_SCOPED_CELL_BASELINE "
RECOVERED_MARKER = "RS_FABRIC_M3_DIMENSION_SCOPED_CELL_RECOVERED "
RECOVERY_MARKER = "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED "
CHECKPOINT_MARKER = "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED "
BASELINE_RESTORED_MARKER = "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED "
POSITION = (100, 200, 0)
DIMENSIONS = ("minecraft:overworld", "minecraft:the_nether")
ACTION_MODE = "--m3-player-action-offline-durable-fabric-callback-after-travel-smoke"
RECOVERY_MODE = "--m3-player-action-offline-end-gold-durable-recovery-smoke-reload"
PARTICIPANT_RELATIVE_PATH = Path("data") / "rsfabric_m3_world_commit.dat"


def load_module(name, path):
    sys.path.insert(0, str(SCRIPTS))
    spec = importlib.util.spec_from_file_location(name, path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load required smoke helper: {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


def marker_rows(text, prefix):
    return [line for line in text.splitlines() if line.startswith(prefix)]


def marker_fields(line, prefix):
    if not line.startswith(prefix):
        raise ValueError(f"marker does not start with {prefix!r}")
    fields = {}
    for token in line[len(prefix):].split():
        key, separator, value = token.partition("=")
        if not separator or key in fields:
            raise ValueError(f"malformed or duplicate marker field: {token}")
        fields[key] = value
    return fields


def dimension_baselines(action_log):
    lines = marker_rows(action_log, BASELINE_MARKER)
    if len(lines) != len(DIMENSIONS):
        raise ValueError(f"expected exactly two pre-action dimension cells, found {len(lines)}")
    baselines = {}
    for index, line in enumerate(lines):
        fields = marker_fields(line, BASELINE_MARKER)
        dimension = DIMENSIONS[index]
        if (
            fields.get("dimension") != dimension
            or fields.get("position") != ",".join(map(str, POSITION))
            or fields.get("cell_setter_called") != "false"
            or not re.fullmatch(r"[a-z0-9_.-]+:[a-z0-9_./-]+", fields.get("block", ""))
            or not re.fullmatch(r"0|[1-9][0-9]*", fields.get("state_id", ""))
        ):
            raise ValueError(f"invalid pre-action baseline for {dimension}: {fields}")
        baselines[dimension] = {"block": fields["block"], "stateId": int(fields["state_id"])}
    return baselines


def encode_expectations(baselines):
    if tuple(baselines) != DIMENSIONS:
        raise ValueError("dimension baseline map is not in canonical Overworld/Nether order")
    return ",".join(
        f"{dimension}={baselines[dimension]['block']}|{baselines[dimension]['stateId']}"
        for dimension in DIMENSIONS
    )


def _world_root_from_fixture(fixture):
    fixture = Path(fixture)
    if fixture.is_symlink():
        raise ValueError(f"unsafe generated fixture path: {fixture}")
    fixture = fixture.resolve(strict=True)
    if fixture.name == "" or not fixture.is_dir():
        raise ValueError(f"unsafe generated fixture path: {fixture}")
    properties = fixture / "server.properties"
    if properties.is_symlink() or not properties.is_file():
        raise ValueError(f"generated fixture has no regular server.properties: {properties}")
    level_names = [
        line.split("=", 1)[1]
        for line in properties.read_text(encoding="ascii").splitlines()
        if line.startswith("level-name=")
    ]
    if len(level_names) != 1 or not re.fullmatch(r"[A-Za-z0-9_.-]{1,64}", level_names[0]):
        raise ValueError("generated fixture has a missing or unsafe level-name")
    world_root = fixture / level_names[0]
    if world_root.is_symlink() or not world_root.is_dir():
        raise ValueError(f"generated world directory is missing or unsafe: {world_root}")
    return world_root


def _read_participant(phase4, participant):
    if participant.is_symlink() or not participant.is_file() or participant.stat().st_size > 64 * 1024:
        raise ValueError(f"participant file is not a bounded regular file: {participant}")
    root = phase4.read_compressed_nbt(participant)
    if (
        set(root) not in ({"data"}, {"data", "DataVersion"})
        or ("DataVersion" in root and type(root["DataVersion"]) is not int)
        or not isinstance(root.get("data"), dict)
    ):
        raise ValueError("M3 participant NBT has an unsupported root compound")
    data = root["data"]
    if set(data) != {
        "schema",
        "committed_receipt",
        "pending_receipt",
        "rollback_receipt",
        "world_authority_checkpoint",
        "committed_authority_owner",
        "pending_authority_owner",
    } or type(data.get("schema")) is not int or any(
        not isinstance(value, str) for key, value in data.items() if key != "schema"
    ):
        raise ValueError("M3 participant NBT has an unsupported version-6 data schema")
    return data


def capture_pending_first_receipt(phase4, fixture, crash_target):
    world_root = _world_root_from_fixture(fixture)
    identity_path = world_root / ".rs-fabric-world-identity.json"
    participant = world_root / PARTICIPANT_RELATIVE_PATH
    if identity_path.is_symlink() or not identity_path.is_file():
        raise ValueError("world identity file is missing or unsafe before recovery")
    identity = json.loads(identity_path.read_text(encoding="utf-8"))
    data = _read_participant(phase4, participant)
    pending = phase4.m3_persisted_receipt_fields(data.get("pending_receipt"))
    rollback = phase4.m3_persisted_receipt_fields(data.get("rollback_receipt"))
    position = tuple(map(int, pending[8:11]))
    if (
        identity.get("world_id") != crash_target.get("world_id")
        or crash_target.get("revision") != "1"
        or crash_target.get("dimension") != "minecraft:the_end"
        or crash_target.get("position") != ",".join(map(str, POSITION))
        or crash_target.get("before") != "minecraft:glass"
        or crash_target.get("after") != "minecraft:gold_block"
        or data.get("schema") != 6
        or data.get("committed_receipt") != ""
        or data.get("world_authority_checkpoint") != ""
        or data.get("committed_authority_owner") != "unknown"
        or data.get("pending_authority_owner") != "rust"
        or pending != rollback
        or pending[2] != crash_target.get("world_id")
        or pending[5] != crash_target.get("sequence")
        or pending[6] != crash_target.get("revision")
        or pending[7] != crash_target.get("dimension")
        or position != POSITION
        or pending[11] != "minecraft:glass"
        or pending[12] != "519"
        or pending[13] != "minecraft:gold_block"
        or pending[14] != "2091"
        or pending[15] != crash_target.get("digest")
    ):
        raise ValueError(
            "pre-restart participant is not the exact uncommitted first End receipt with no prior authority checkpoint"
        )
    return {
        "worldRoot": world_root,
        "participantPath": participant,
        "receipt": data["pending_receipt"],
        "receiptFields": pending,
        "participantSha256": hashlib.sha256(participant.read_bytes()).hexdigest(),
        "worldId": identity["world_id"],
        "sequence": int(pending[5]),
        "revision": int(pending[6]),
        "dimension": pending[7],
        "position": list(position),
        "digest": pending[15],
        "priorCommittedReceiptAbsent": True,
        "priorAuthorityCheckpointAbsent": True,
    }


def verify_recovery_log(server_log, target, pending, baselines):
    recovered_rows = marker_rows(server_log, RECOVERED_MARKER)
    if len(recovered_rows) != len(DIMENSIONS):
        raise ValueError("restart did not read back both same-position non-End cells")
    for index, line in enumerate(recovered_rows):
        dimension = DIMENSIONS[index]
        fields = marker_fields(line, RECOVERED_MARKER)
        expected = baselines[dimension]
        if (
            fields.get("dimension") != dimension
            or fields.get("position") != ",".join(map(str, POSITION))
            or fields.get("block") != expected["block"]
            or fields.get("state_id") != str(expected["stateId"])
            or fields.get("unchanged") != "true"
            or fields.get("cell_setter_called") != "false"
        ):
            raise ValueError(f"same-position {dimension} cell changed during End recovery: {fields}")

    recovery_rows = marker_rows(server_log, RECOVERY_MARKER)
    if len(recovery_rows) != 1:
        raise ValueError("restart did not resolve exactly one participant WAL")
    recovery = marker_fields(recovery_rows[0], RECOVERY_MARKER)
    if (
        recovery.get("outcome") != "promoted"
        or recovery.get("revision") != "1"
        or recovery.get("block") != "minecraft:gold_block"
        or recovery.get("region_file_force") != "true"
        or recovery.get("region_directory_force") != "true"
        or recovery.get("participant_readback") != "true"
        or recovery.get("participant_file_force") != "true"
        or recovery.get("participant_directory_force") != "true"
        or recovery.get("region_file_absent") != "false"
        or recovery.get("digest") != pending["digest"]
        or recovery.get("world_id") != pending["worldId"]
        or recovery.get("sequence") != str(pending["sequence"])
        or recovery.get("dimension") != "minecraft:the_end"
        or recovery.get("position") != ",".join(map(str, POSITION))
        or recovery.get("before") != "minecraft:glass"
        or recovery.get("before_state_id") != "519"
        or recovery.get("after") != "minecraft:gold_block"
        or recovery.get("after_state_id") != "2091"
        or recovery.get("world_id") != target.get("world_id")
        or recovery.get("sequence") != target.get("sequence")
    ):
        raise ValueError(f"participant WAL recovery identity differs from the captured first receipt: {recovery}")

    checkpoint_rows = marker_rows(server_log, CHECKPOINT_MARKER)
    checkpoint_match = re.fullmatch(
        re.escape(CHECKPOINT_MARKER) + r"revision=1 cells=1 bytes=([1-9][0-9]*) complete=true",
        checkpoint_rows[0] if checkpoint_rows else "",
    )
    if len(checkpoint_rows) != 1 or checkpoint_match is None or int(checkpoint_match.group(1)) > 44 * 1024:
        raise ValueError("restart did not restore one complete revision-one Rust authority checkpoint")
    baseline_rows = marker_rows(server_log, BASELINE_RESTORED_MARKER)
    if len(baseline_rows) != 1:
        raise ValueError("restart did not restore exactly one durable world baseline")
    restored = marker_fields(baseline_rows[0], BASELINE_RESTORED_MARKER)
    if (
        restored.get("world_id") != pending["worldId"]
        or restored.get("sequence") != str(pending["sequence"])
        or restored.get("revision") != "1"
        or restored.get("dimension") != "minecraft:the_end"
        or restored.get("position") != ",".join(map(str, POSITION))
        or restored.get("after") != "minecraft:gold_block"
        or restored.get("after_state_id") != "2091"
        or restored.get("checkpoint_present") != "true"
        or restored.get("digest") != pending["digest"]
    ):
        raise ValueError(f"restored baseline differs from the captured End receipt: {restored}")
    checkpoint_offset = server_log.index(checkpoint_rows[0])
    recovered_offsets = [server_log.index(line) for line in recovered_rows]
    restored_baseline_offset = server_log.index(baseline_rows[0])
    if not checkpoint_offset < min(recovered_offsets) <= max(recovered_offsets) < restored_baseline_offset:
        raise ValueError("same-position cells were not read after checkpoint restore and before baseline admission")
    recovery_offset = server_log.index(recovery_rows[0])
    if not recovery_offset < checkpoint_offset:
        raise ValueError("participant WAL was not resolved before Rust restored its authority checkpoint")
    return {
        "participantWalPromotedAndForced": True,
        "walIdentity": {
            "worldId": pending["worldId"],
            "sequence": pending["sequence"],
            "revision": pending["revision"],
            "dimension": pending["dimension"],
            "position": pending["position"],
            "digest": pending["digest"],
        },
        "completeCheckpoint": {"revision": 1, "cells": 1},
        "otherDimensionCellsUnchanged": baselines,
    }


def verify_committed_participant(phase4, pending):
    data = _read_participant(phase4, pending["participantPath"])
    committed = phase4.m3_persisted_receipt_fields(data.get("committed_receipt"))
    if (
        data.get("pending_receipt") != ""
        or data.get("rollback_receipt") != ""
        or data.get("committed_authority_owner") != "rust"
        or data.get("pending_authority_owner") != "unknown"
        or committed != pending["receiptFields"]
        or not data.get("world_authority_checkpoint")
    ):
        raise ValueError("restart did not durably promote the exact WAL and clear its pending participant fields")
    return hashlib.sha256(pending["participantPath"].read_bytes()).hexdigest()


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-directory", type=Path, required=True)
    parser.add_argument(
        "--cache-root",
        type=Path,
        default=ROOT.parent / "rs-fabric-cache" / "goal-m3-end-callback-wal-recovery",
    )
    parser.add_argument("--jdk17-home", type=Path)
    parser.add_argument("--gradle-jdk-home", type=Path)
    return parser.parse_args()


def main():
    args = parse_args()
    smoke = load_module("m3_end_callback_region_crash_recovery_smoke", BASE_SMOKE)
    phase4 = load_module("m3_phase4_smoke_for_nbt_verification", PHASE4)
    state = {"target": None, "baselines": None, "pending": None, "fixture": None, "recovery": None}
    original_popen = smoke.subprocess.Popen
    original_crash_verifier = smoke.verify_crash_cut
    original_restart_verifier = smoke.verify_restart
    original_subprocess = smoke.subprocess
    original_argv = sys.argv

    def audited_crash_verifier(action_log):
        target = original_crash_verifier(action_log)
        state["target"] = target
        state["baselines"] = dimension_baselines(action_log)
        return target

    def audited_restart_verifier(server_log, client_log, world_id, world_name, player_uuid, fixture):
        dimension = original_restart_verifier(server_log, client_log, world_id, world_name, player_uuid, fixture)
        state["recovery"] = verify_recovery_log(
            server_log,
            state["target"],
            state["pending"],
            state["baselines"],
        )
        return dimension

    def intercepted_popen(command, *positional, **keywords):
        arguments = [str(part) for part in command]
        environment = dict(keywords.get("env") or os.environ)
        if ACTION_MODE in arguments:
            fixture = Path(arguments[-1])
            if fixture.is_symlink():
                raise ValueError("action runtime fixture path must not be a symbolic link")
            fixture = fixture.resolve(strict=True)
            if not fixture.is_relative_to((cache_root / "fixtures").resolve()):
                raise ValueError("action runtime fixture is outside the task-owned cache")
            state["fixture"] = fixture
            environment[CAPTURE_ENV] = "1"
            keywords["env"] = environment
        elif RECOVERY_MODE in arguments:
            fixture = Path(arguments[-2])
            if fixture.is_symlink():
                raise ValueError("recovery runtime fixture path must not be a symbolic link")
            fixture = fixture.resolve(strict=True)
            if not fixture.is_relative_to((cache_root / "fixtures").resolve()):
                raise ValueError("recovery runtime fixture is outside the task-owned cache")
            if state["target"] is None or state["baselines"] is None:
                raise RuntimeError("recovery started before the action's exact crash and dimension baselines were verified")
            state["fixture"] = fixture
            state["pending"] = capture_pending_first_receipt(phase4, fixture, state["target"])
            environment[EXPECTATIONS_ENV] = encode_expectations(state["baselines"])
            keywords["env"] = environment
        return original_popen(command, *positional, **keywords)

    class Proxy:
        def __getattr__(self, name):
            if name == "Popen":
                return intercepted_popen
            return getattr(original_subprocess, name)

    class Tee:
        def __init__(self, original):
            self.original = original
            self.buffer = io.StringIO()

        def write(self, value):
            self.original.write(value)
            return self.buffer.write(value)

        def flush(self):
            self.original.flush()

    smoke.subprocess = Proxy()
    smoke.verify_crash_cut = audited_crash_verifier
    smoke.verify_restart = audited_restart_verifier
    cache_root = args.cache_root.resolve()
    cache_root.mkdir(parents=True, exist_ok=True)
    argv = [
        str(BASE_SMOKE),
        "--server-directory", str(args.server_directory),
        "--cache-root", str(cache_root),
        "--keep-fixture",
    ]
    if args.jdk17_home is not None:
        argv.extend(("--jdk17-home", str(args.jdk17_home)))
    if args.gradle_jdk_home is not None:
        argv.extend(("--gradle-jdk-home", str(args.gradle_jdk_home)))
    try:
        sys.argv = argv
        output = Tee(sys.stdout)
        with redirect_stdout(output):
            smoke.main()
        if state["pending"] is None or state["recovery"] is None or state["fixture"] is None:
            raise RuntimeError("the dimension-scoped first-receipt recovery checks did not complete")
        base_reports = re.findall(
            r"M3_END_CALLBACK_REGION_CRASH_RECOVERY_OK report=(\S+)",
            output.buffer.getvalue(),
        )
        if len(base_reports) != 1:
            raise RuntimeError(f"expected one underlying End callback smoke report, found {len(base_reports)}")
        base_report = Path(base_reports[0])
        if not base_report.is_file() or base_report.is_symlink():
            raise RuntimeError(f"underlying End callback smoke report is missing or unsafe: {base_report}")
        base_report_hash = hashlib.sha256(base_report.read_bytes()).hexdigest()
        base_result = json.loads(base_report.read_text(encoding="utf-8"))
        source_identity = smoke.TRAVEL.clean_source_identity()
        if (
            base_result.get("result") != "passed"
            or base_result.get("sourceRevision") != source_identity["sourceRevision"]
            or base_result.get("sourceTree") != source_identity["sourceTree"]
            or base_result.get("workingTreeClean") is not True
        ):
            raise RuntimeError("underlying End callback smoke report is not bound to this exact clean source")
        final_participant_sha = verify_committed_participant(phase4, state["pending"])
        fixture = state["fixture"]
        smoke.TRAVEL.cleanup_fixture(fixture)
        if fixture.exists() or fixture.is_symlink():
            raise RuntimeError(f"task-owned recovery fixture could not be removed safely: {fixture}")
        state["fixture"] = None
        result = {
            "schema": 1,
            "result": "passed",
            "scope": "first durable End callback receipt WAL promotion, revision-one checkpoint reconstruction, same-position Overworld/Nether preservation, and Protocol 763 Gold after restart",
            "baseSmoke": str(BASE_SMOKE.relative_to(ROOT)),
            "baseSmokeSha256": hashlib.sha256(BASE_SMOKE.read_bytes()).hexdigest(),
            "baseSmokeReport": {"path": str(base_report), "sha256": base_report_hash},
            "baseAcceptanceChanged": False,
            "sourceRevision": source_identity,
            "action": {
                "worldId": state["pending"]["worldId"],
                "sequence": state["pending"]["sequence"],
                "revision": 1,
                "dimension": "minecraft:the_end",
                "position": list(POSITION),
                "block": "minecraft:gold_block",
                "stateId": 2091,
            },
            "preRestartParticipant": {
                "sha256": state["pending"]["participantSha256"],
                "committedReceiptAbsent": True,
                "pendingAndRollbackWalMatchAction": True,
                "priorAuthorityCheckpointAbsent": True,
            },
            "recovery": {
                **state["recovery"],
                "committedParticipantSha256": final_participant_sha,
                "walCleared": True,
                "protocol763EndGoldAfterRestart": True,
                "taskOwnedFixtureRemoved": True,
            },
        }
        evidence = cache_root / "evidence"
        evidence.mkdir(parents=True, exist_ok=True)
        report = evidence / f"first-receipt-end-wal-recovery-{uuid.uuid4().hex}.json"
        report.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
        digest = hashlib.sha256(report.read_bytes()).hexdigest()
        print(f"M3_END_CALLBACK_WAL_RECOVERY_OK report={report} sha256={digest}")
    finally:
        sys.argv = original_argv
        smoke.subprocess = original_subprocess
        smoke.verify_crash_cut = original_crash_verifier
        smoke.verify_restart = original_restart_verifier
        if state["fixture"] is not None and state["fixture"].exists():
            smoke.TRAVEL.cleanup_fixture(state["fixture"])
            if state["fixture"].exists() or state["fixture"].is_symlink():
                raise RuntimeError(f"task-owned recovery fixture could not be removed safely: {state['fixture']}")


if __name__ == "__main__":
    main()

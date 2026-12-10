#!/usr/bin/env python3
"""Verify first-receipt End WAL promotion and cross-dimension cell preservation."""

import argparse
from collections.abc import Sequence
from contextlib import redirect_stdout
import hashlib
import io
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
from typing import IO, Any
import uuid

from harness import load_script, marker_fields
import m3_scenario


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
BASE_SMOKE = SCRIPTS / "m3-end-callback-region-crash-recovery-smoke.py"
PHASE4 = SCRIPTS / "phase4-smoke.py"
CAPTURE_SWITCH = "dimension-scoped-recovery-capture"
EXPECTATIONS_FIELD = "dimension-scoped-recovery-expectations"
BASELINE_MARKER = "RS_FABRIC_M3_DIMENSION_SCOPED_CELL_BASELINE "
RECOVERED_MARKER = "RS_FABRIC_M3_DIMENSION_SCOPED_CELL_RECOVERED "
RECOVERY_MARKER = "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED "
CHECKPOINT_MARKER = "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_RESTORED "
BASELINE_RESTORED_MARKER = "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED "
POSITION = (100, 200, 0)
DIMENSIONS = ("minecraft:overworld", "minecraft:the_nether")
ACTION_PROFILE = "OfflineDurableFabricCallbackAfterTravel"
RECOVERY_PROFILE = "VerifySavedEndGoldDurableRecovery"
PARTICIPANT_RELATIVE_PATH = Path("data") / "rsfabric_m3_world_commit.dat"
PARTICIPANT_MAX_BYTES = 64 * 1024


def replace_scenario(command: Sequence[object], old_path: Path, spec: dict[str, Any], log: IO[bytes]) -> list[str]:
    """Write the edited spec to a fresh bounded file and point the command at it."""
    new_path = m3_scenario.write_spec(spec, old_path.parent, log)
    return [str(new_path) if str(part) == str(old_path) else str(part) for part in command]


def read_scenario(command: Sequence[object]) -> tuple[Path | None, dict[str, Any], str | None]:
    """Return the ``--m3-scenario`` path, its spec and profile name, or Nones."""
    arguments = [str(part) for part in command]
    if "--m3-scenario" not in arguments:
        return None, {}, None
    path = Path(arguments[arguments.index("--m3-scenario") + 1])
    spec = json.loads(path.read_text(encoding="utf-8"))
    profile = spec["profile"]
    return path, spec, profile if isinstance(profile, str) else next(iter(profile))


def marker_rows(text, prefix):
    return [line for line in text.splitlines() if line.startswith(prefix)]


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
    participant = Path(participant)
    if participant.is_symlink() or not participant.is_file() or participant.stat().st_size > PARTICIPANT_MAX_BYTES:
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


def snapshot_participant(phase4, participant, evidence_directory, evidence_root, filename):
    participant = Path(participant)
    evidence_directory = Path(evidence_directory)
    evidence_root = Path(evidence_root)
    if (
        participant.is_symlink()
        or not participant.is_file()
        or participant.stat().st_size > PARTICIPANT_MAX_BYTES
    ):
        raise ValueError(f"participant snapshot source is not a bounded regular file: {participant}")
    if Path(filename).name != filename or filename not in {
        "participant-before-restart.dat",
        "participant-after-restart.dat",
    }:
        raise ValueError(f"participant snapshot filename is not allowlisted: {filename}")
    if evidence_root.is_symlink() or evidence_directory.is_symlink():
        raise ValueError("participant snapshot evidence path must not traverse a symbolic link")
    resolved_root = evidence_root.resolve(strict=True)
    resolved_directory = evidence_directory.resolve(strict=True)
    if not resolved_directory.is_relative_to(resolved_root) or not resolved_directory.is_dir():
        raise ValueError("participant snapshot evidence directory escaped its task-owned evidence root")
    destination = resolved_directory / filename
    if destination.is_symlink() or destination.exists():
        raise ValueError(f"participant snapshot destination already exists or is unsafe: {destination}")
    content = participant.read_bytes()
    if len(content) > PARTICIPANT_MAX_BYTES:
        raise ValueError("participant snapshot source grew beyond the 64 KiB bound")
    with destination.open("xb") as output:
        output.write(content)
    parsed_snapshot = _read_participant(phase4, destination)
    if parsed_snapshot != _read_participant(phase4, participant):
        raise ValueError("retained participant snapshot does not parse identically to the source file")
    return {
        "path": str(destination),
        "bytes": len(content),
        "sha256": hashlib.sha256(content).hexdigest(),
    }


def cleanup_task_fixture(fixture, fixtures_root, task_owned, marker_name, marker_text):
    if fixture is None:
        return
    fixture = Path(fixture)
    fixtures_root = Path(fixtures_root)
    if fixture.is_symlink() or fixtures_root.is_symlink():
        raise ValueError("refusing to clean a task fixture through a symbolic link")
    if not fixture.exists():
        return
    resolved_root = fixtures_root.resolve(strict=True)
    resolved_fixture = fixture.resolve(strict=True)
    if (
        resolved_fixture.parent != resolved_root
        or resolved_fixture == resolved_root
        or not resolved_fixture.is_dir()
    ):
        raise ValueError(f"refusing to clean a fixture outside the exact task-owned root: {resolved_fixture}")
    marker = resolved_fixture / marker_name
    marked = (
        marker.is_file()
        and not marker.is_symlink()
        and marker.read_text(encoding="ascii") == marker_text
    )
    if not marked and not task_owned:
        raise ValueError(f"refusing to clean an unmarked fixture not created by this runner: {resolved_fixture}")
    shutil.rmtree(resolved_fixture)
    if resolved_fixture.exists() or resolved_fixture.is_symlink():
        raise RuntimeError(f"task-owned fixture could not be removed safely: {resolved_fixture}")


def tracked_copy_fixture(
    copy_function,
    source,
    destination,
    frontend_jar,
    java_port,
    run_id,
    fixtures_root,
    state,
    marker_name,
    marker_text,
):
    destination = Path(destination)
    fixtures_root = Path(fixtures_root)
    if destination.is_symlink() or destination.exists() or fixtures_root.is_symlink():
        raise ValueError(f"task fixture destination already exists or is unsafe: {destination}")
    resolved_root = fixtures_root.resolve(strict=True)
    if destination.parent.resolve(strict=True) != resolved_root:
        raise ValueError(f"task fixture destination is outside the exact fixture root: {destination}")
    if destination.name != run_id or not re.fullmatch(r"[0-9a-f]{32}", run_id):
        raise ValueError("task fixture name does not match the generated run identity")
    state["fixture"] = destination
    state["fixtureOwned"] = True
    state["evidenceDirectory"] = resolved_root.parent / "evidence" / run_id
    try:
        return copy_function(source, destination, frontend_jar, java_port, run_id)
    except BaseException:
        cleanup_task_fixture(
            destination,
            resolved_root,
            task_owned=True,
            marker_name=marker_name,
            marker_text=marker_text,
        )
        state["fixture"] = None
        state["fixtureOwned"] = False
        state["evidenceDirectory"] = None
        raise


def capture_pending_first_receipt(phase4, fixture, crash_target, evidence_directory, evidence_root):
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
    participant_snapshot = snapshot_participant(
        phase4,
        participant,
        evidence_directory,
        evidence_root,
        "participant-before-restart.dat",
    )
    return {
        "worldRoot": world_root,
        "participantPath": participant,
        "receipt": data["pending_receipt"],
        "receiptFields": pending,
        "participantSha256": hashlib.sha256(participant.read_bytes()).hexdigest(),
        "participantSnapshot": participant_snapshot,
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


def verify_committed_participant(phase4, pending, evidence_directory, evidence_root):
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
    participant_snapshot = snapshot_participant(
        phase4,
        pending["participantPath"],
        evidence_directory,
        evidence_root,
        "participant-after-restart.dat",
    )
    return {
        "sha256": hashlib.sha256(pending["participantPath"].read_bytes()).hexdigest(),
        "snapshot": participant_snapshot,
    }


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
    smoke = load_script(BASE_SMOKE, "m3_end_callback_region_crash_recovery_smoke")
    phase4 = load_script(PHASE4, "m3_phase4_smoke_for_nbt_verification")
    state = {
        "target": None,
        "baselines": None,
        "pending": None,
        "fixture": None,
        "fixtureOwned": False,
        "evidenceDirectory": None,
        "recovery": None,
    }
    original_popen = smoke.subprocess.Popen
    original_crash_verifier = smoke.verify_crash_cut
    original_restart_verifier = smoke.verify_restart
    original_copy_fixture = smoke.TRAVEL.copy_fixture
    original_subprocess = smoke.subprocess
    original_argv = sys.argv
    cache_root = args.cache_root.resolve()
    fixtures_root = cache_root / "fixtures"
    evidence_root = cache_root / "evidence"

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

    def audited_copy_fixture(source, destination, frontend_jar, java_port, run_id):
        return tracked_copy_fixture(
            original_copy_fixture,
            source,
            destination,
            frontend_jar,
            java_port,
            run_id,
            fixtures_root,
            state,
            smoke.TRAVEL.FIXTURE_MARKER,
            smoke.TRAVEL.FIXTURE_MARKER_TEXT,
        )

    def intercepted_popen(command, *positional, **keywords):
        scenario_path, spec, profile_name = read_scenario(command)
        if profile_name == ACTION_PROFILE:
            fixture = Path(spec["server_directory"])
            if fixture.is_symlink():
                raise ValueError("action runtime fixture path must not be a symbolic link")
            fixture = fixture.resolve(strict=True)
            if not fixture.is_relative_to((cache_root / "fixtures").resolve()):
                raise ValueError("action runtime fixture is outside the task-owned cache")
            if state["fixture"] != fixture or not state["fixtureOwned"]:
                raise RuntimeError("action runtime fixture differs from the tracked task-owned copy")
            fixture_inputs = spec.setdefault("fixture", {})
            fixture_inputs["switches"] = sorted({*fixture_inputs.get("switches", []), CAPTURE_SWITCH})
            command = replace_scenario(command, scenario_path, spec, keywords["stdout"])
        elif profile_name == RECOVERY_PROFILE:
            fixture = Path(spec["server_directory"])
            if fixture.is_symlink():
                raise ValueError("recovery runtime fixture path must not be a symbolic link")
            fixture = fixture.resolve(strict=True)
            if not fixture.is_relative_to((cache_root / "fixtures").resolve()):
                raise ValueError("recovery runtime fixture is outside the task-owned cache")
            if state["target"] is None or state["baselines"] is None:
                raise RuntimeError("recovery started before the action's exact crash and dimension baselines were verified")
            if state["fixture"] != fixture or not state["fixtureOwned"]:
                raise RuntimeError("recovery runtime fixture differs from the tracked task-owned copy")
            state["pending"] = capture_pending_first_receipt(
                phase4,
                fixture,
                state["target"],
                state["evidenceDirectory"],
                evidence_root,
            )
            spec.setdefault("fixture", {})[EXPECTATIONS_FIELD] = encode_expectations(state["baselines"])
            command = replace_scenario(command, scenario_path, spec, keywords["stdout"])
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
    smoke.TRAVEL.copy_fixture = audited_copy_fixture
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
        final_participant = verify_committed_participant(
            phase4,
            state["pending"],
            state["evidenceDirectory"],
            evidence_root,
        )
        fixture = state["fixture"]
        cleanup_task_fixture(
            fixture,
            fixtures_root,
            task_owned=state["fixtureOwned"],
            marker_name=smoke.TRAVEL.FIXTURE_MARKER,
            marker_text=smoke.TRAVEL.FIXTURE_MARKER_TEXT,
        )
        state["fixture"] = None
        state["fixtureOwned"] = False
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
                "snapshot": state["pending"]["participantSnapshot"],
                "committedReceiptAbsent": True,
                "pendingAndRollbackWalMatchAction": True,
                "priorAuthorityCheckpointAbsent": True,
            },
            "recovery": {
                **state["recovery"],
                "committedParticipantSha256": final_participant["sha256"],
                "committedParticipantSnapshot": final_participant["snapshot"],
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
        smoke.TRAVEL.copy_fixture = original_copy_fixture
        if state["fixture"] is not None and state["fixture"].exists():
            cleanup_task_fixture(
                state["fixture"],
                fixtures_root,
                task_owned=state["fixtureOwned"],
                marker_name=smoke.TRAVEL.FIXTURE_MARKER,
                marker_text=smoke.TRAVEL.FIXTURE_MARKER_TEXT,
            )


if __name__ == "__main__":
    main()

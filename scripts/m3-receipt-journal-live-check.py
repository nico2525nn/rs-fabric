#!/usr/bin/env python3
"""Verify M3 bounded receipt journal lifecycle across live persistent runs."""

from __future__ import annotations

import argparse
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import uuid


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
sys.dont_write_bytecode = True
sys.path.insert(0, str(SCRIPTS))

MAX_RECEIPT_JOURNAL_BYTES = 64 * 1024 * 1024
MAX_DEDUP_INDEX_BYTES = 4 * 1024 * 1024
RECORD_FRAMING_BYTES = 144
SUMMARY_PREFIX = "RS_FABRIC_M3_RECEIPT_JOURNAL_SUMMARY "
STARTUP_RECONCILED_PREFIX = "RS_FABRIC_M3_JAVA_WORLD_RUST_TIME_STARTUP_RECONCILED "
RUNTIME_BUILD_COMMAND = (
    "cargo build --locked --features jvm-callback -p rs-fabric-runtime --bin rs-fabric-runtime"
)
SUMMARY_FIELDS = frozenset(
    {
        "world_id",
        "epoch",
        "committed_high_water",
        "current_revision",
        "retained_records",
        "physical_bytes",
        "dedup_index_bytes",
        "evicted_records",
        "compactions",
        "backpressure_events",
        "admission_open",
        "quarantined",
    }
)
REQUIRED_STARTUP_RECONCILIATION_FIELDS = {
    "revision": "1",
    "owner": "java",
    "checkpoint_empty": "true",
    "checkpoint_live_match": "true",
    "live_receipt_match": "true",
    "rust_map": "discarded",
    "baseline_restore": "skipped",
}


def load_script(name: str, module_name: str):
    spec = importlib.util.spec_from_file_location(module_name, SCRIPTS / name)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot import local M3 helper {name}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = module
    spec.loader.exec_module(module)
    return module


TRAVEL = load_script(
    "m3-travel-fabric-callback-smoke.py", "m3_receipt_journal_travel_helpers"
)
STOP_DRAIN = load_script(
    "m3-terminal-stop-drain-live-smoke.py", "m3_receipt_journal_stop_drain_helpers"
)
RECOVERY = load_script(
    "m3-persistent-region-force-recovery-smoke.py",
    "m3_receipt_journal_recovery_helpers",
)
ACTION = RECOVERY.action_smoke
TIME = RECOVERY.time_smoke


def _parse_canonical_uuid(value: str, label: str) -> str:
    try:
        parsed = uuid.UUID(value)
    except ValueError as error:
        raise ValueError(f"{label} is not a valid UUID: {value!r}") from error
    if parsed.int == 0 or str(parsed) != value:
        raise ValueError(f"{label} must be a non-nil canonical lowercase UUID: {value!r}")
    return value


def _parse_nonneg_int(value: str, label: str) -> int:
    if not value or not value.isascii() or not value.isdigit():
        raise ValueError(f"{label} must be a non-negative base-10 integer: {value!r}")
    return int(value)


def _parse_bool(value: str, label: str) -> bool:
    if value == "true":
        return True
    if value == "false":
        return False
    raise ValueError(f"{label} must be 'true' or 'false': {value!r}")


def _task_path_exists(path: Path) -> bool:
    return path.exists() or path.is_symlink()


def validate_external_output_path(path_arg: Path, label: str) -> Path:
    if path_arg.is_symlink():
        raise ValueError(f"{label} must not be a symbolic link: {path_arg}")
    resolved = path_arg.expanduser().resolve()
    if Path("/tmp") in (resolved, *resolved.parents):
        raise ValueError(f"{label} must remain off /tmp: {resolved}")
    if ROOT in (resolved, *resolved.parents):
        raise ValueError(f"{label} must be outside the source worktree: {resolved}")
    return resolved


def validate_runtime_build_record(
    source_identity: dict[str, object],
    build_record: object,
    runtime_sha256: str,
) -> dict[str, object]:
    expected_keys = {
        "schemaVersion",
        "result",
        "command",
        "sourceRevision",
        "sourceTree",
        "runtimeSha256",
    }
    if not isinstance(build_record, dict) or set(build_record) != expected_keys:
        raise ValueError("runtime build record does not have the expected schema keys")
    if build_record.get("schemaVersion") != 1:
        raise ValueError("runtime build record must use schemaVersion 1")
    if (
        build_record.get("result") != "passed"
        or build_record.get("command") != RUNTIME_BUILD_COMMAND
        or build_record.get("sourceRevision") != source_identity.get("sourceRevision")
        or build_record.get("sourceTree") != source_identity.get("sourceTree")
        or build_record.get("runtimeSha256") != runtime_sha256
    ):
        raise ValueError(
            "runtime binary hash or build metadata does not match the clean source revision"
        )
    return build_record


def _parse_key_value_line(line: str, prefix: str, label: str) -> dict[str, str]:
    fields: dict[str, str] = {}
    for token in line[len(prefix) :].split():
        key, separator, value = token.partition("=")
        if not separator or not key or not value or key in fields:
            raise ValueError(f"malformed or duplicate {label} field: {token!r}")
        fields[key] = value
    return fields


def parse_and_validate_journal_summary(
    log_text: str,
    *,
    expected_world_id: str,
    expect_action_committed: bool,
    expected_epoch: str | None = None,
    forbidden_epoch: str | None = None,
) -> dict[str, object]:
    expected_world = _parse_canonical_uuid(expected_world_id, "expected world_id")
    line = STOP_DRAIN.one_line(log_text, SUMMARY_PREFIX, "M3 receipt journal summary")
    raw = _parse_key_value_line(line, SUMMARY_PREFIX, "M3 receipt journal summary")
    if set(raw) != SUMMARY_FIELDS:
        raise ValueError(
            f"unexpected M3 receipt journal summary fields: {sorted(raw)}"
        )

    world_id = _parse_canonical_uuid(raw["world_id"], "summary world_id")
    if world_id != expected_world:
        raise ValueError(
            f"journal summary world_id {world_id} != expected {expected_world}"
        )
    epoch = _parse_canonical_uuid(raw["epoch"], "summary epoch")
    if expected_epoch is not None and epoch != expected_epoch:
        raise ValueError(
            f"journal summary epoch {epoch} != expected {expected_epoch}"
        )
    if forbidden_epoch is not None and epoch == forbidden_epoch:
        raise ValueError(
            f"restarted process reused previous journal epoch {epoch}"
        )

    committed_high_water = _parse_nonneg_int(
        raw["committed_high_water"], "committed_high_water"
    )
    current_revision = _parse_nonneg_int(raw["current_revision"], "current_revision")
    retained_records = _parse_nonneg_int(raw["retained_records"], "retained_records")
    physical_bytes = _parse_nonneg_int(raw["physical_bytes"], "physical_bytes")
    dedup_index_bytes = _parse_nonneg_int(
        raw["dedup_index_bytes"], "dedup_index_bytes"
    )
    evicted_records = _parse_nonneg_int(raw["evicted_records"], "evicted_records")
    compactions = _parse_nonneg_int(raw["compactions"], "compactions")
    backpressure_events = _parse_nonneg_int(
        raw["backpressure_events"], "backpressure_events"
    )
    admission_open = _parse_bool(raw["admission_open"], "admission_open")
    quarantined = _parse_bool(raw["quarantined"], "quarantined")

    if admission_open:
        raise ValueError("journal admission_open remained true after runtime shutdown")
    if quarantined:
        raise ValueError("journal reported quarantined=true on clean run")
    if evicted_records != 0 or compactions != 0 or backpressure_events != 0:
        raise ValueError("unexpected eviction, compaction, or backpressure on single action run")

    if expect_action_committed:
        if (committed_high_water, current_revision, retained_records) != (1, 1, 1):
            raise ValueError(
                "Run 1 journal summary did not record committed_high_water=1 current_revision=1 retained_records=1"
            )
        if not (RECORD_FRAMING_BYTES < physical_bytes <= MAX_RECEIPT_JOURNAL_BYTES):
            raise ValueError(
                f"Run 1 physical_bytes {physical_bytes} out of expected bounds"
            )
        if not (0 < dedup_index_bytes <= MAX_DEDUP_INDEX_BYTES):
            raise ValueError(
                f"Run 1 dedup_index_bytes {dedup_index_bytes} out of expected bounds"
            )
    else:
        if (
            committed_high_water,
            current_revision,
            retained_records,
            physical_bytes,
            dedup_index_bytes,
        ) != (0, 0, 0, 0, 0):
            raise ValueError(
                "Run 2 skipped-baseline journal summary expected all-zero counters"
            )

    return {
        "worldId": world_id,
        "epoch": epoch,
        "committedHighWater": committed_high_water,
        "currentRevision": current_revision,
        "retainedRecords": retained_records,
        "physicalBytes": physical_bytes,
        "dedupIndexBytes": dedup_index_bytes,
        "evictedRecords": evicted_records,
        "compactions": compactions,
        "backpressureEvents": backpressure_events,
        "admissionOpen": admission_open,
        "quarantined": quarantined,
    }


def validate_restart_reconciliation(log_text: str) -> dict[str, str]:
    line = STOP_DRAIN.one_line(
        log_text, STARTUP_RECONCILED_PREFIX, "Run 2 startup reconciliation"
    )
    fields = _parse_key_value_line(
        line, STARTUP_RECONCILED_PREFIX, "Run 2 startup reconciliation"
    )
    for key, expected in REQUIRED_STARTUP_RECONCILIATION_FIELDS.items():
        if fields.get(key) != expected:
            raise ValueError(
                f"Run 2 startup reconciliation mismatch for {key}: {fields.get(key)!r} != {expected!r}"
            )
    return fields


def validate_air_readback(client: dict[str, object], position: list[int]) -> None:
    blocks = client.get("chunkBlockStates")
    if not isinstance(blocks, list) or not any(
        isinstance(item, dict)
        and item.get("position") == position
        and item.get("stateId") == 0
        for item in blocks
    ):
        raise ValueError(
            "restarted Protocol 763 client did not read Air at the saved action cell"
        )


def validate_no_leftover_journal_files(xdg_cache: Path) -> None:
    if xdg_cache.is_symlink() or not xdg_cache.is_dir():
        raise ValueError(f"XDG cache directory is missing or unsafe: {xdg_cache}")
    leftover: list[str] = []
    for root, directories, files in os.walk(xdg_cache, topdown=True, followlinks=False):
        directories[:] = [
            name for name in directories if not (Path(root) / name).is_symlink()
        ]
        for entry in (*directories, *files):
            if entry.endswith(".bin") or entry.endswith(".compact.tmp"):
                leftover.append(str(Path(root) / entry))
    if leftover:
        raise ValueError(
            f"leftover M3 receipt journal files remained after clean exit: {leftover}"
        )


def validate_task_cleanup(paths: tuple[Path, ...]) -> None:
    remaining = [str(path) for path in paths if _task_path_exists(path)]
    if remaining:
        raise RuntimeError(
            f"task fixture or temporary directories remain; refusing to report success: {remaining}"
        )


def _read_world_id(path: Path) -> str:
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"missing or unsafe world identity file: {path}")
    return _parse_canonical_uuid(
        json.loads(path.read_text(encoding="utf-8")).get("world_id", ""),
        "world_id",
    )


def _stage_pinned_artifacts(
    template: Path,
    artifacts: Path,
    destination: Path,
) -> tuple[dict[str, str], Path]:
    sources: dict[str, Path] = {}
    hashes: dict[str, str] = {}
    for name, expected_digest in STOP_DRAIN.ARTIFACTS.items():
        candidate = artifacts / name
        if not candidate.exists() and name == "rs-fabric-frontend-0.1.0.jar":
            candidate = template / "mods" / name
        if (
            candidate.is_symlink()
            or not candidate.is_file()
            or TIME.sha256(candidate) != expected_digest
        ):
            raise ValueError(f"M3 pinned artifact mismatch for {name}: {candidate}")
        sources[name] = candidate
        hashes[name] = expected_digest
    for name, src in sources.items():
        shutil.copy2(src, destination / name)
    return hashes, sources["rs-fabric-frontend-0.1.0.jar"]


def run(args: argparse.Namespace) -> dict[str, object]:
    for path in (
        args.runtime,
        args.fabric_template,
        args.artifact_directory,
        args.java_home,
        args.runtime_build_record,
        args.evidence_directory,
    ):
        if path.is_symlink():
            raise ValueError(f"smoke input/output must not be a symlink: {path}")

    source = TRAVEL.clean_source_identity()
    runtime = args.runtime.resolve(strict=True)
    template = args.fabric_template.resolve(strict=True)
    artifacts = args.artifact_directory.resolve(strict=True)
    java_home = args.java_home.resolve(strict=True)
    if not runtime.is_file() or not os.access(runtime, os.X_OK):
        raise ValueError("runtime must be an executable regular file")
    if not all(path.is_dir() for path in (template, artifacts, java_home)):
        raise ValueError("fabric-template, artifact-directory, and java-home must be directories")
    if TIME.sha256(template / "server.jar") != TIME.SERVER_JAR_SHA256:
        raise ValueError("fabric-template server.jar is not pinned to Minecraft 1.20.1")

    evidence_dir = validate_external_output_path(args.evidence_directory, "evidence directory")
    evidence = RECOVERY.prepare_private_evidence_directory(evidence_dir)
    build_record_path = validate_external_output_path(
        args.runtime_build_record, "runtime build record"
    )
    if not build_record_path.is_file():
        raise ValueError(f"runtime build record must be a regular file: {build_record_path}")
    build_record = json.loads(build_record_path.read_text(encoding="utf-8"))
    runtime_sha256 = TIME.sha256(runtime)
    validate_runtime_build_record(source, build_record, runtime_sha256)

    run_id = uuid.uuid4().hex[:12]
    directory = evidence / f"m3-receipt-journal-{run_id}"
    directory.mkdir(mode=0o700)
    directory.chmod(0o700)
    fixture = directory / "server"
    runtime_artifacts = directory / "runtime-artifacts"
    username = "M3Jrnl" + run_id[:6]
    disposable_paths = (
        fixture,
        runtime_artifacts,
        directory / "tmp-1",
        directory / "xdg-cache-1",
        directory / "tmp-2",
        directory / "xdg-cache-2",
    )

    result: dict[str, object] | None = None
    try:
        runtime_artifacts.mkdir(mode=0o700)
        artifact_hashes, frontend_jar = _stage_pinned_artifacts(
            template, artifacts, runtime_artifacts
        )
        TRAVEL.copy_fixture(template, fixture, frontend_jar, TIME.reserve_port(), run_id)
        STOP_DRAIN.configure_online_mode(fixture)
        world_name = RECOVERY._world_name(fixture)

        first = ACTION.run_server(
            runtime,
            fixture,
            runtime_artifacts,
            java_home,
            directory,
            1,
            args.timeout,
            username,
        )
        world_identity_path = fixture / world_name / ".rs-fabric-world-identity.json"
        world_id = _read_world_id(world_identity_path)
        first_log = first["log"].read_text(encoding="utf-8", errors="replace")
        first_action = ACTION.validate_action_run(first_log, first["client"], world_id)
        first_summary = parse_and_validate_journal_summary(
            first_log,
            expected_world_id=world_id,
            expect_action_committed=True,
            expected_epoch=first_action["epoch"],
        )
        validate_no_leftover_journal_files(directory / "xdg-cache-1")

        position = first_action["position"]
        second = ACTION.run_server(
            runtime,
            fixture,
            runtime_artifacts,
            java_home,
            directory,
            2,
            args.timeout,
            username,
            position,
        )
        validate_air_readback(second["client"], position)
        if _read_world_id(world_identity_path) != world_id:
            raise ValueError("world authority identity changed across restart")
        second_log = second["log"].read_text(encoding="utf-8", errors="replace")
        reconciled = validate_restart_reconciliation(second_log)
        second_summary = parse_and_validate_journal_summary(
            second_log,
            expected_world_id=world_id,
            expect_action_committed=False,
            forbidden_epoch=first_summary["epoch"],
        )
        validate_no_leftover_journal_files(directory / "xdg-cache-2")

        logs_meta = {}
        for key, path in (
            ("serverRun1", directory / "server-1.log"),
            ("clientRun1Log", directory / "client-1.log"),
            ("clientRun1Report", directory / "client-1.json"),
            ("serverRun2", directory / "server-2.log"),
            ("clientRun2Log", directory / "client-2.log"),
            ("clientRun2Report", directory / "client-2.json"),
        ):
            if path.is_file() and not path.is_symlink():
                logs_meta[key] = {"path": path.name, "sha256": TIME.sha256(path)}

        result = {
            "schemaVersion": 1,
            "result": "passed",
            **source,
            "minecraft": "1.20.1",
            "protocol": 763,
            "worldName": world_name,
            "worldId": world_id,
            "actionPosition": position,
            "runtimeSha256": runtime_sha256,
            "runtimeBuild": build_record,
            "serverJarSha256": TIME.SERVER_JAR_SHA256,
            "artifactSha256": artifact_hashes,
            "firstRun": {
                "time": first["time"],
                "action": first_action,
                "journalSummary": first_summary,
                "leftoverJournalFilesCleaned": True,
            },
            "restartRun": {
                "time": second["time"],
                "reconciled": reconciled,
                "readback": second["client"].get("chunkBlockStates"),
                "journalSummary": second_summary,
                "leftoverJournalFilesCleaned": True,
            },
            "logs": logs_meta,
            **ACTION._execution_environment_fields(),
        }
    finally:
        TRAVEL.cleanup_fixture(fixture)
        for temp_path in disposable_paths[1:]:
            if _task_path_exists(temp_path):
                ACTION._remove_task_cache(directory, temp_path)

    if result is None:
        raise RuntimeError("M3 receipt journal live check ended without a result")
    validate_task_cleanup(disposable_paths)
    if TRAVEL.clean_source_identity() != source:
        raise RuntimeError("source worktree identity changed during live verification")

    result["fixtureRemoved"] = True
    result["taskDirectoriesRemoved"] = True
    result_path = directory / "result.json"
    result_path.write_text(
        json.dumps(result, indent=2, sort_keys=True) + "\n", encoding="utf-8"
    )
    result["resultPath"] = str(result_path)
    result["resultSha256"] = TIME.sha256(result_path)
    print("M3_RECEIPT_JOURNAL_LIVE_CHECK_OK " + json.dumps(result, sort_keys=True))
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    for name in (
        "runtime",
        "fabric-template",
        "artifact-directory",
        "java-home",
        "evidence-directory",
        "runtime-build-record",
    ):
        parser.add_argument(f"--{name}", type=Path, required=True)
    parser.add_argument("--timeout", type=float, default=120)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 600:
        parser.error("timeout must be 30-600 seconds")
    try:
        run(args)
    except (
        OSError,
        RuntimeError,
        TimeoutError,
        ValueError,
        subprocess.SubprocessError,
    ) as error:
        print(
            f"M3_RECEIPT_JOURNAL_LIVE_CHECK_FAILED {type(error).__name__}: {error}",
            file=sys.stderr,
        )
        raise SystemExit(1) from error


if __name__ == "__main__":
    main()

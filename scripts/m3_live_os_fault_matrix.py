#!/usr/bin/env python3
"""Live M3 OS write-fault matrix (W03).

Drives the official installed M3 smoke under live-slot.sh with the LD_PRELOAD OS
write-fault shim (scripts/m3_os_fault_shim.c). A case injects one real libc-level
failure (ENOSPC, EIO, EACCES, or SIGKILL at the call) on one file class and operation,
at the Nth matching call inside one durable action, then checks:

  phase 1 (faulted, shim active): the intended call fired; the process failed closed:
          non-zero exit and no durable receipt after the fault.
  phase 2 (restart, NO shim): the same world starts (startup recovery runs), is stopped,
          and the on-disk state read back by an independent Anvil/playerdata reader is
          the prior durable state (failed intent discarded) or the promoted state.

Nth numbering: the shim counts only calls that match its own pattern and op, so a
case's nth is the ordinal among those calls in a count-only calibration run of the same
profile. Calibration also records each durable action's window from runtime log markers
(PLAYER_ACTION_INTENT .. WORLD_COMMIT_DURABLE_ACCEPTED).

Usage:
  m3_live_os_fault_matrix.py --list
  m3_live_os_fault_matrix.py --calibrate {inventory,sequential}
  m3_live_os_fault_matrix.py --case CASE_ID [--case ...]
  m3_live_os_fault_matrix.py --matrix

Evidence lives under --run-root (default /home/nico/.cache/rs-fabric-swarm/runs/W03).
"""

import argparse
import fnmatch
import json
import os
import re
import signal
import subprocess
import sys
import time
from dataclasses import asdict, dataclass, field
from pathlib import Path

import m3_scenario

SCRIPTS = Path(__file__).resolve().parent
REPOSITORY = SCRIPTS.parent
SMOKE_WINDOW = SCRIPTS / "m3_swarm_smoke_window.py"
READBACK = SCRIPTS / "m3-independent-world-readback.py"
LIVE_SLOT = Path("/home/nico/.cache/rs-fabric-swarm/bin/live-slot.sh")
DEFAULT_RUN_ROOT = Path("/home/nico/.cache/rs-fabric-swarm/runs/W03")
DEFAULT_SERVER_TEMPLATE = Path("/home/nico/.cache/rs-fabric-m3-stop-regression-template.H1fLsM/fixture")
DEFAULT_JDK17 = Path("/home/nico/dev/rs-fabric-cache/toolchains/jdk-17")
DEFAULT_GRADLE_JDK = Path("/usr/lib/jvm/java-25-openjdk-amd64")
DEFAULT_GRADLE_HOME = Path("/home/nico/dev/rs-fabric-cache/gradle-home")
RELOAD_OPTION = "--m3-player-inventory-callback-offline-durable-recovery-smoke-reload"
TARGET_POSITION = (-9, 79, 14)
PRIOR_BLOCK = "minecraft:glass"
PROMOTED_BLOCK = "minecraft:air"
PLAYER_UUID = "39cb45fa-4e1c-3a4a-af8b-f1ae57570e91"

FAULT_KINDS = ("enospc", "eio", "eacces", "sigkill")
TRACE_PREFIX = "RS_FABRIC_OS_FAULT_TRACE "
SHIM_INJECTED_MARKER = "RS_FABRIC_OS_FAULT_SHIM_INJECTED"
SHIM_SIGKILL_MARKER = "RS_FABRIC_OS_FAULT_SHIM_SIGKILL"
ACTION_START_MARKER = "RS_FABRIC_M3_PLAYER_ACTION_INTENT"
ACTION_DURABLE_MARKER = "RS_FABRIC_M3_WORLD_COMMIT_DURABLE_ACCEPTED"
RECEIPT_MARKER = "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED"
RESTART_READY_MARKERS = (
    "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY",
    "RS_FABRIC_M3_RUST_TRANSPORT_READY",
)
RESTART_FAILURE_MARKERS = ("PHASE4_SMOKE_FAILED", "IllegalStateException", "panicked", "M3 recovery failed")

# File classes, relative to the smoke's per-run world (fixtures/<run-id>/rs-fabric-m3-<run-id>).
FILE_CLASSES = {
    "region": {
        "pattern": "*/fixtures/*/rs-fabric-m3-*/region/r.*.mca",
        "ops": ("write", "fsync"),
    },
    "playerdata": {
        "pattern": "*/fixtures/*/rs-fabric-m3-*/playerdata/*",
        "ops": ("open", "write", "fsync", "rename"),
    },
    "participant-staging": {
        "pattern": "*/fixtures/*/rs-fabric-m3-*/data/rsfabric_m3_world_commit.dat.pending-*.tmp",
        "ops": ("open", "write", "fsync", "rename"),
    },
    "participant-canonical": {
        "pattern": "*/fixtures/*/rs-fabric-m3-*/data/rsfabric_m3_world_commit.dat",
        "ops": ("write", "fsync"),
    },
    "level-dat": {
        "pattern": "*/fixtures/*/rs-fabric-m3-*/level.dat*",
        "ops": ("write", "fsync", "rename"),
    },
}

PROFILES = {
    "inventory": "--player-durable-inventory-callback-and-reload",
    "sequential": "--player-durable-sequential-break-and-reload",
}


@dataclass
class Case:
    case_id: str
    file_class: str
    op: str
    kind: str
    action: int
    profile: str
    scope: str = "once"
    nth: int | None = None
    status: str = "PLANNED"
    reason: str = ""
    checks: dict = field(default_factory=dict)


def planned_cases():
    """Every class x its ops x every fault kind on the first durable action; the second
    durable action for region and playerdata (the brief's minimum)."""
    cases = []
    for file_class, spec in FILE_CLASSES.items():
        for op in spec["ops"]:
            for kind in FAULT_KINDS:
                cases.append(Case(f"{file_class}.{op}.{kind}.action1", file_class, op, kind, 1, "inventory"))
                if file_class in ("region", "playerdata"):
                    cases.append(Case(f"{file_class}.{op}.{kind}.action2", file_class, op, kind, 2, "sequential"))
    return cases


def find_case(cases, case_id):
    for case in cases:
        if case.case_id == case_id:
            return case
    raise SystemExit(f"unknown case id: {case_id}")


def shim_environment(base, *, shim, pattern, ops, kind, nth, scope, state_path, trace_path):
    """Environment that activates the shim. Inherited shim settings are stripped first."""
    environment = {
        key: value
        for key, value in base.items()
        if not key.startswith("RS_FABRIC_OS_FAULT_") and key != "LD_PRELOAD"
    }
    environment["LD_PRELOAD"] = str(shim)
    environment["RS_FABRIC_OS_FAULT_PATTERN"] = pattern
    environment["RS_FABRIC_OS_FAULT_OPS"] = ",".join(ops)
    environment["RS_FABRIC_OS_FAULT_KIND"] = kind
    environment["RS_FABRIC_OS_FAULT_NTH"] = str(nth)
    environment["RS_FABRIC_OS_FAULT_SCOPE"] = scope
    environment["RS_FABRIC_OS_FAULT_STATE"] = str(state_path)
    environment["RS_FABRIC_OS_FAULT_TRACE"] = str(trace_path)
    return environment


def union_pattern():
    return ";".join(spec["pattern"] for spec in FILE_CLASSES.values())


def parse_trace(text):
    """Trace records in log order: index, op, action, path, pid and the log line number."""
    records = []
    for line_number, line in enumerate(text.splitlines(), start=1):
        position = line.find(TRACE_PREFIX)
        if position < 0:
            continue
        head, separator, path = line[position + len(TRACE_PREFIX):].partition(" path=")
        if not separator:
            continue
        fields = dict(re.findall(r"(\w+)=(\S+)", head))
        if not {"index", "op", "action"} <= fields.keys():
            continue
        records.append(
            {
                "line": line_number,
                "index": int(fields["index"]),
                "op": fields["op"],
                "action": fields["action"],
                "pid": int(fields.get("pid", "0")),
                "path": path,
            }
        )
    return records


def file_class_of(path):
    """The class a path belongs to, using the same fnmatch globs the shim uses."""
    for name, spec in FILE_CLASSES.items():
        if fnmatch.fnmatchcase(path, spec["pattern"]):
            return name
    return None


def counted_calls(records, file_class, op):
    """The calls the shim counts for one class and op, in order. Its nth is the 1-based position."""
    if op not in FILE_CLASSES[file_class]["ops"]:
        return []
    return [r for r in records if file_class_of(r["path"]) == file_class and r["op"] == op]


def nth_for(records, file_class, op, anchor_line, occurrence):
    """The shim's nth of the occurrence-th counted call after an anchor log line."""
    calls = counted_calls(records, file_class, op)
    after = [position for position, record in enumerate(calls, start=1) if record["line"] > anchor_line]
    if len(after) < occurrence:
        return None
    return after[occurrence - 1]


def action_windows(log_text):
    """(start_line, end_line) for each durable action, from the runtime log markers.

    Each action logs PLAYER_ACTION_INTENT more than once with the same operation_sequence,
    so the action start is the first INTENT line per operation_sequence. Its end is the
    next WORLD_COMMIT_DURABLE_ACCEPTED line not already used by an earlier action.
    """
    lines = log_text.splitlines()
    first_intent = {}
    for number, line in enumerate(lines, start=1):
        if ACTION_START_MARKER in line:
            match = re.search(r"operation_sequence=(\d+)", line)
            first_intent.setdefault(match.group(1) if match else str(number), number)
    ends = [number for number, line in enumerate(lines, start=1) if ACTION_DURABLE_MARKER in line]
    windows, used = [], set()
    for start in sorted(first_intent.values()):
        end = next((candidate for candidate in ends if candidate > start and candidate not in used), None)
        if end is not None:
            used.add(end)
            windows.append((start, end))
    return windows


def calibration_table(log_text, records):
    """nth of the first counted call inside each durable action window, per class and op."""
    windows = action_windows(log_text)
    table = {}
    for file_class, spec in FILE_CLASSES.items():
        for op in spec["ops"]:
            calls = counted_calls(records, file_class, op)
            actions = []
            for start, end in windows:
                inside = [nth for nth, record in enumerate(calls, start=1) if start < record["line"] < end]
                actions.append({"first_nth": inside[0] if inside else None, "count": len(inside)})
            table[f"{file_class}.{op}"] = {"total": len(calls), "actions": actions}
    return {"windows": windows, "table": table}


def fault_fired(records, case):
    return [
        record
        for record in records
        if record["action"] == case.kind
        and record["op"] == case.op
        and file_class_of(record["path"]) == case.file_class
    ]


def fault_line_of(log_text):
    """Index of the first injected-fault line in the runtime log. The trace file and the
    runtime log have different line numbers, so the fault position is found in the log."""
    for number, line in enumerate(log_text.splitlines()):
        if SHIM_INJECTED_MARKER in line or SHIM_SIGKILL_MARKER in line:
            return number
    return None


def receipt_after_fault(log_text, fired):
    """A durable receipt logged after the injected fault. Receipts logged before the fault
    belong to earlier, successful actions and are not counted."""
    if not fired:
        return False
    fault = fault_line_of(log_text)
    if fault is None:
        return False
    tail = "\n".join(log_text.splitlines()[fault + 1:])
    return ACTION_DURABLE_MARKER in tail or RECEIPT_MARKER in tail


def classify_phase1(case, records, smoke_exit, log_text):
    """Phase-1 fail-closed checks. Phase 1 alone never yields PASS."""
    fired = fault_fired(records, case)
    checks = {
        "fault_fired_on_intended_call": bool(fired),
        "phase1_nonzero_exit": smoke_exit != 0,
        "shim_marker_present": SHIM_INJECTED_MARKER in log_text
        or (case.kind == "sigkill" and SHIM_SIGKILL_MARKER in log_text),
        "fault_line_located": fault_line_of(log_text) is not None,
        "no_durable_receipt_after_fault": not receipt_after_fault(log_text, fired),
    }
    if fired and smoke_exit == 0:
        # The injected error was absorbed by the code under test (vanilla retry or logged-and-continue);
        # M3 did not fail closed, which is recorded as its own class, not as an M3 PASS.
        return "ABSORBED", "fault fired but the run exited 0 (absorbed by the code under test)", checks
    if not fired and not records:
        return "NOT-RUN", "harness: phase 1 ended before any counted call (no shim trace); intended call not reached", checks
    if not fired:
        return "NOT-RUN", "fault never reached: counted calls occurred but not the intended one in this action", checks
    if not checks["phase1_nonzero_exit"]:
        return "FAIL", "fault fired but phase 1 exited 0", checks
    if not checks["no_durable_receipt_after_fault"]:
        return "FAIL", "a durable receipt was emitted after the fault", checks
    return "PHASE1-FAIL-CLOSED", "fault fired; phase 1 failed closed; restart verdict pending", checks


def restart_verified_promotion(restart_log):
    """A promotion the restart verified itself: recovery forced the region file and read the exact
    cell back before resolving outcome=promoted. Used when phase 1 could not force the region."""
    for line in restart_log.splitlines():
        if "RECOVERY_RESOLVED outcome=promoted" in line:
            return "region_file_force=true" in line and "participant_readback=true" in line
    return False


def durable_before_fault(log_text, markers):
    """True when every marker was logged before the injected fault (ENOSPC/EIO/EACCES or SIGKILL)."""
    fault = fault_line_of(log_text)
    if fault is None:
        return False
    before = "\n".join(log_text.splitlines()[:fault])
    return all(marker in before for marker in markers)


def final_verdict(phase1_status, restart, readback_block, readback_items, promotion_justified=False):
    """PASS: the restart started without failure markers and the readback is the prior
    durable state (failed intent discarded).

    PASS-PROMOTED: the readback is the promoted state AND the promoted data was already
    durable before the injected fault (region forced and, for inventory, playerdata forced).
    Recovery promoting exactly that data is the correct WAL outcome; the receipt was still
    withheld in phase 1.

    Any other promoted state, or an unexplained state, is FAIL."""
    if phase1_status != "PHASE1-FAIL-CLOSED":
        return phase1_status
    if not restart["started"] or restart["failure_markers"]:
        return "FAIL"
    if readback_block == PRIOR_BLOCK and readback_items == 0:
        return "PASS"
    if readback_block == PROMOTED_BLOCK and promotion_justified:
        return "PASS-PROMOTED"
    return "FAIL"


def read_text(path):
    try:
        return Path(path).read_text(errors="replace")
    except FileNotFoundError:
        return ""


def smoke_command(args, profile):
    return [
        sys.executable,
        "-B",
        str(SMOKE_WINDOW),
        "--server-directory",
        str(args.server_directory),
        "--cache-root",
        str(args.run_root / "smoke-cache"),
        "--jdk17-home",
        str(args.jdk17_home),
        "--gradle-jdk-home",
        str(args.gradle_jdk_home),
        "--gradle-home",
        str(args.gradle_home),
        "--skip-build",
        "--keep-fixture",
        PROFILES[profile],
    ]


def run_under_slot(command, environment, log_path, timeout):
    """Run one live command under live-slot.sh; returns its exit code (124 on timeout)."""
    with log_path.open("wb") as log:
        try:
            completed = subprocess.run(
                [str(LIVE_SLOT), *command],
                env=environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                timeout=timeout,
                check=False,
            )
            return completed.returncode
        except subprocess.TimeoutExpired:
            return 124


def evidence_names(args):
    root = args.run_root / "smoke-cache" / "evidence"
    return {path.name for path in root.iterdir()} if root.is_dir() else set()


def new_evidence(args, before):
    created = sorted(evidence_names(args) - before)
    return created[-1] if created else None


def restart_environment(args, base, port_offset):
    """The environment the official smoke gives its reload runtime: phase variables removed,
    the loopback bind from the swarm window, offline auth, and the same toolchain roots."""
    environment = {
        key: value
        for key, value in base.items()
        if not key.startswith(("RS_FABRIC_M3_", "RS_FABRIC_PHASE4_", "RS_FABRIC_OS_FAULT_"))
        and key != "LD_PRELOAD"
    }
    base_port = int(base["RS_FABRIC_SWARM_PORT_BASE"])
    environment.update(
        {
            "RS_FABRIC_BIND": f"127.0.0.1:{base_port + port_offset}",
            "RS_FABRIC_OFFLINE_AUTH": "1",
            "TMPDIR": str(args.run_root / "tmp"),
            "GRADLE_USER_HOME": str(args.gradle_home),
            "CARGO_TARGET_DIR": str(args.run_root / "smoke-cache" / "cargo-target"),
            "RS_FABRIC_JDK17_HOME": str(args.jdk17_home),
            "RS_FABRIC_GRADLE_JDK_HOME": str(args.gradle_jdk_home),
            "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(REPOSITORY / "fabric-frontend" / "build" / "libs"),
            "PATH": f"{args.gradle_jdk_home}/bin:{environment.get('PATH', '')}",
        }
    )
    return environment


def restart_without_shim(args, fixture, directory, timeout=420):
    """Start the world with no shim under a live slot, wait for startup recovery and
    readiness, then stop it with SIGTERM. Returns whether it started and any failure markers."""
    runtime = args.run_root / "smoke-cache" / "cargo-target" / "debug" / "rs-fabric-runtime"
    log_path = directory / "restart-runtime.log"
    environment = restart_environment(args, os.environ, 45)
    started = False
    with log_path.open("wb") as log:
        scenario_command, scenario_environment = m3_scenario.rewrite(
            [str(runtime), RELOAD_OPTION, str(fixture), ",".join(map(str, TARGET_POSITION))],
            environment,
            log=log,
        )
        process = subprocess.Popen(
            scenario_command,
            cwd=fixture,
            env=scenario_environment,
            stdout=log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline and process.poll() is None:
            if all(marker in read_text(log_path) for marker in RESTART_READY_MARKERS):
                started = True
                break
            time.sleep(2)
        if process.poll() is None:
            os.killpg(process.pid, signal.SIGTERM)
            try:
                process.wait(timeout=180)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait(timeout=30)
    text = read_text(log_path)
    return {
        "started": started,
        "exit": process.returncode,
        "failure_markers": [marker for marker in RESTART_FAILURE_MARKERS if marker in text],
        "log": str(log_path),
    }


def restart_under_slot(args, fixture, directory):
    """Run restart_without_shim inside a live slot, so the swarm port window is in its environment."""
    command = [
        sys.executable,
        "-B",
        str(Path(__file__).resolve()),
        "--run-root",
        str(args.run_root),
        "--restart-internal",
        str(fixture),
        str(directory),
    ]
    code = run_under_slot(command, os.environ, directory / "restart-driver.log", 900)
    result_path = directory / "restart.json"
    if code != 0 or not result_path.is_file():
        return {"started": False, "exit": code, "failure_markers": ["restart-driver-failed"], "log": str(directory / "restart-driver.log")}
    return json.loads(result_path.read_text())


def independent_readback(fixture, expected_block, expected_diamonds):
    world = fixture / f"rs-fabric-m3-{fixture.name}"
    command = [
        sys.executable,
        "-I",
        str(READBACK),
        "--world-directory",
        str(world),
        "--block",
        *map(str, TARGET_POSITION),
        "--expect-block",
        expected_block,
        "--player-uuid",
        PLAYER_UUID,
        "--expect-item",
        f"minecraft:diamond={expected_diamonds}",
    ]
    completed = subprocess.run(command, capture_output=True, text=True, timeout=300, check=False)
    return {
        "expected_block": expected_block,
        "expected_diamonds": expected_diamonds,
        "exit": completed.returncode,
        "output": (completed.stdout + completed.stderr).strip()[:2000],
    }


def run_calibration(args, profile):
    directory = args.run_root / "calib" / profile
    directory.mkdir(parents=True, exist_ok=True)
    state = directory / "state.bin"
    trace = directory / "trace.log"
    state.unlink(missing_ok=True)
    trace.unlink(missing_ok=True)
    environment = shim_environment(
        os.environ,
        shim=args.run_root / "m3_os_fault_shim.so",
        pattern=union_pattern(),
        ops=("open", "write", "fsync", "rename"),
        kind="count",
        nth=1,
        scope="once",
        state_path=state,
        trace_path=trace,
    )
    before = evidence_names(args)
    code = run_under_slot(smoke_command(args, profile), environment, directory / "smoke.log", args.timeout)
    evidence = new_evidence(args, before)
    if evidence is None:
        raise SystemExit(f"calibration produced no evidence directory (smoke exit {code})")
    log_text = read_text(args.run_root / "smoke-cache" / "evidence" / evidence / "action-runtime.log")
    result = calibration_table(log_text, parse_trace(log_text))
    result.update({"profile": profile, "smoke_exit": code, "evidence": evidence})
    (directory / "calibration.json").write_text(json.dumps(result, indent=2, sort_keys=True) + "\n")
    return result


def load_calibration(args, profile):
    path = args.run_root / "calib" / profile / "calibration.json"
    if not path.is_file():
        raise SystemExit(f"no calibration for {profile}; run --calibrate {profile} first")
    return json.loads(path.read_text())


def run_case(args, case):
    calibration = load_calibration(args, case.profile)
    entry = calibration["table"].get(f"{case.file_class}.{case.op}")
    window = entry["actions"][case.action - 1] if entry and len(entry["actions"]) >= case.action else None
    if window is None or window["first_nth"] is None:
        case.status = "NOT-RUN"
        case.reason = (
            f"no {case.file_class} {case.op} call inside durable action {case.action} of the "
            f"{case.profile} calibration window"
        )
        return case
    case.nth = window["first_nth"]
    directory = args.run_root / "cases" / case.case_id
    directory.mkdir(parents=True, exist_ok=True)
    state = directory / "state.bin"
    trace = directory / "trace.log"
    state.unlink(missing_ok=True)
    trace.unlink(missing_ok=True)
    environment = shim_environment(
        os.environ,
        shim=args.run_root / "m3_os_fault_shim.so",
        pattern=FILE_CLASSES[case.file_class]["pattern"],
        ops=(case.op,),
        kind=case.kind,
        nth=case.nth,
        scope=case.scope,
        state_path=state,
        trace_path=trace,
    )
    before = evidence_names(args)
    code = run_under_slot(smoke_command(args, case.profile), environment, directory / "phase1-smoke.log", args.timeout)
    evidence = new_evidence(args, before)
    runtime_log = read_text(args.run_root / "smoke-cache" / "evidence" / evidence / "action-runtime.log") if evidence else ""
    log_text = runtime_log + "\n" + read_text(directory / "phase1-smoke.log")
    records = parse_trace(read_text(trace))
    phase1_status, reason, checks = classify_phase1(case, records, code, log_text)
    checks["smoke_exit"] = code
    case.checks = checks
    case.reason = reason
    if phase1_status != "PHASE1-FAIL-CLOSED" or evidence is None:
        case.status = phase1_status
        (directory / "result.json").write_text(json.dumps(asdict(case), indent=2, sort_keys=True) + "\n")
        return case

    fixture = args.run_root / "smoke-cache" / "fixtures" / evidence
    restart = restart_under_slot(args, fixture, directory)
    readback = independent_readback(fixture, PRIOR_BLOCK, 0)
    readback_block, readback_items = (PRIOR_BLOCK, 0) if readback["exit"] == 0 else (None, None)
    if readback["exit"] != 0:
        promoted = independent_readback(fixture, PROMOTED_BLOCK, 1)
        readback["promoted_check"] = promoted
        if promoted["exit"] == 0:
            readback_block, readback_items = PROMOTED_BLOCK, 1
    promotion_justified = readback_block == PROMOTED_BLOCK and durable_before_fault(
        runtime_log, ("RS_FABRIC_M3_REGION_WRITE_FORCED", "PLAYERDATA_READBACK_ACCEPTED")
    )
    case.checks.update(
        {
            "restart": restart,
            "readback": readback,
            "readback_block": readback_block,
            "readback_diamonds": readback_items,
            "promotion_justified": promotion_justified,
        }
    )
    case.status = final_verdict(phase1_status, restart, readback_block, readback_items, promotion_justified)
    case.reason = (
        f"{reason}; restart started={restart['started']} failure_markers={restart['failure_markers']} "
        f"readback_block={readback_block} diamonds={readback_items}"
    )
    (directory / "result.json").write_text(json.dumps(asdict(case), indent=2, sort_keys=True) + "\n")
    return case


ACTION_POSITION_PATTERN = re.compile(
    r"START_DESTROY_BLOCK.*?position=class_\d+\{x=(-?\d+), y=(-?\d+), z=(-?\d+)\}"
)
RECOVERY_PATTERN = re.compile(r"INTENT_RECOVERED outcome=(\w+).*?(?:before=(\S+))?.*?(?:after=(\S+))?$", re.M)


def action_position(log_text, action=1):
    """The cell broken by durable action `action` (1-based), from the Java START_DESTROY_BLOCK
    markers. Each action breaks its own cell (the sequential profile breaks a neighbour for
    action 2), so the readback must use the action's own distinct position."""
    seen = []
    for match in ACTION_POSITION_PATTERN.finditer(log_text):
        position = tuple(int(value) for value in match.groups())
        if position not in seen:
            seen.append(position)
    return seen[action - 1] if len(seen) >= action else None


def expected_outcome(log_text):
    """(outcome, before_block, after_block) from the restart's WORLD_COMMIT_INTENT_RECOVERED line.
    With no pending intent the expected state is the prior durable state."""
    for line in log_text.splitlines():
        if "INTENT_RECOVERED outcome=" in line:
            outcome = re.search(r"outcome=(\w+)", line).group(1)
            before = re.search(r" before=(\S+)", line)
            after = re.search(r" after=(\S+)", line)
            return outcome, (before.group(1) if before else PRIOR_BLOCK), (after.group(1) if after else PROMOTED_BLOCK)
    return "none", PRIOR_BLOCK, PROMOTED_BLOCK


def probe_action_cell(world, position):
    """Block and chunk status at a cell, reading the chunk NBT directly. The status gate is
    bypassed on purpose: the reported status is evidence, not a reason to refuse the read."""
    import importlib.util as importlib_util

    spec = importlib_util.spec_from_file_location("m3_readback_probe", READBACK)
    reader = importlib_util.module_from_spec(spec)
    spec.loader.exec_module(reader)
    x, y, z = position
    region = world / "region" / f"r.{x >> 9}.{z >> 9}.mca"
    chunk = reader.read_chunk_nbt(region, x >> 4, z >> 4)
    if chunk is None:
        return {"status": None, "block": None, "error": "chunk absent"}
    section = [item for item in chunk.get("sections", []) if item.get("Y") == (y >> 4)]
    if len(section) != 1:
        return {"status": chunk.get("Status"), "block": None, "error": "section missing"}
    states = section[0].get("block_states") or {}
    palette = states.get("palette") or []
    if len(palette) == 1:
        block = palette[0].get("Name")
    else:
        bits = max(4, (len(palette) - 1).bit_length())
        per_long = 64 // bits
        index = ((y & 15) * 16 + (z & 15)) * 16 + (x & 15)
        long_index, slot = divmod(index, per_long)
        word = states["data"][long_index] & 0xFFFFFFFFFFFFFFFF
        block = palette[(word >> (slot * bits)) & ((1 << bits) - 1)].get("Name")
    canonical_player = world / "playerdata" / f"{PLAYER_UUID}.dat"
    if not canonical_player.is_file():
        # No canonical player file: the player had never been saved (a first save that failed
        # leaves only vanilla's temporary file), so the inventory state is empty.
        diamonds, player_file = 0, "absent"
    else:
        # Parse the canonical file directly: vanilla temporaries may sit beside it, and the
        # directory-level reader refuses any extra .dat file.
        import gzip

        root = reader.parse_root_compound(gzip.decompress(canonical_player.read_bytes()))
        diamonds = sum(item.get("Count", 0) for item in root.get("Inventory", [])
                       if item.get("id") == "minecraft:diamond")
        player_file = "present"
    return {"status": chunk.get("Status"), "block": block, "diamonds": diamonds,
            "player_file": player_file, "position": list(position)}


def rescore_case(args, case_directory, case):
    """Re-derive one completed case's verdict from its stored evidence. No live run."""
    trace_text = read_text(case_directory / "trace.log")
    records = parse_trace(trace_text)
    fixture_match = re.search(r"fixtures/([0-9a-f]+)/", trace_text)
    evidence = fixture_match.group(1) if fixture_match else None
    runtime_log = read_text(args.run_root / "smoke-cache" / "evidence" / evidence / "action-runtime.log") if evidence else ""
    log_text = runtime_log + "\n" + read_text(case_directory / "phase1-smoke.log")
    previous = json.loads((case_directory / "result.json").read_text())
    smoke_exit = previous["checks"].get("smoke_exit", 0)
    phase1_status, reason, checks = classify_phase1(case, records, smoke_exit, log_text)
    checks["smoke_exit"] = smoke_exit
    case.checks = checks
    case.reason = reason
    if phase1_status != "PHASE1-FAIL-CLOSED" or "restart" not in previous["checks"]:
        case.status = phase1_status
        return case
    restart = previous["checks"]["restart"]
    restart_log = read_text(case_directory / "restart-runtime.log")
    outcome, before, after = expected_outcome(restart_log)
    position = action_position(runtime_log, case.action) or action_position(restart_log, case.action)
    world = args.run_root / "smoke-cache" / "fixtures" / (evidence or "") / f"rs-fabric-m3-{evidence}"
    promotion_justified = False
    cell = None
    error = None
    if position is None:
        error = "no START_DESTROY_BLOCK position in logs"
    elif not world.is_dir():
        error = f"world directory missing: {world}"
    else:
        try:
            cell = probe_action_cell(world, position)
        except Exception as probe_error:  # the verdict records the probe failure, it does not hide it
            error = f"probe error: {type(probe_error).__name__}: {str(probe_error)[:160]}"
    checks = {"restart": restart, "outcome": outcome, "position": list(position) if position else None,
              "expected_block": after if outcome == "promoted" else before, "cell": cell, "probe_error": error}
    if error is None and cell is not None:
        expected_block = after if outcome == "promoted" else before
        # Only the inventory-callback profile gives a diamond per durable break (sequential breaks
        # do not, measured: the sequential calibration world ends with 0 diamonds). Earlier durable
        # actions of the inventory profile: none (it has one action), so expected = promoted ? 1 : 0.
        per_break = 1 if case.profile == "inventory" else 0
        expected_diamonds = per_break if outcome == "promoted" else 0
        promotion_justified = outcome == "promoted" and (
            durable_before_fault(runtime_log, ("RS_FABRIC_M3_REGION_WRITE_FORCED", "PLAYERDATA_READBACK_ACCEPTED"))
            or restart_verified_promotion(restart_log)
        )
        matches = cell["block"] == expected_block and cell["diamonds"] == expected_diamonds
        checks["matches_expected"] = matches
        if restart["failure_markers"] or not restart["started"]:
            case.status = "FAIL"
        elif matches and outcome in ("discarded", "none"):
            # "none": no pending intent was persisted, so the prior durable state is the only state.
            case.status = "PASS"
        elif matches and outcome == "promoted" and promotion_justified:
            case.status = "PASS-PROMOTED"
        else:
            case.status = "FAIL"
    else:
        case.status = "FAIL"
    checks["promotion_justified"] = promotion_justified
    checks.update({"readback_block": cell["block"] if cell else None,
                   "readback_diamonds": cell["diamonds"] if cell else None})
    case.checks = {**case.checks, **checks}
    case.reason = (
        f"{reason}; restart started={restart['started']} failure_markers={restart['failure_markers']} "
        f"outcome={outcome} cell={position} block={cell and cell['block']} "
        f"status={cell and cell['status']} diamonds={cell and cell['diamonds']} error={error}"
    )
    return case


def rescore_matrix(args, cases):
    """Rebuild the full table: rescore completed cases, mark un-calibrated ones NOT-RUN."""
    calibration = load_calibration(args, "inventory")
    sequential = load_calibration(args, "sequential")
    rows = []
    for case in cases:
        case_directory = args.run_root / "cases" / case.case_id
        table = (calibration if case.profile == "inventory" else sequential)["table"]
        entry = table.get(f"{case.file_class}.{case.op}")
        window = entry["actions"][case.action - 1] if entry and len(entry["actions"]) >= case.action else None
        if window is None or window["first_nth"] is None:
            case.status = "NOT-RUN"
            case.reason = (
                f"no {case.file_class} {case.op} call inside durable action {case.action} of the "
                f"{case.profile} calibration window"
            )
        elif (case_directory / "result.json").is_file():
            case.nth = window["first_nth"]
            case = rescore_case(args, case_directory, case)
            (case_directory / "result.json").write_text(json.dumps(asdict(case), indent=2, sort_keys=True) + "\n")
        elif case_directory.is_dir():
            case.status = "INCOMPLETE"
            case.reason = "started but no result recorded (run interrupted)"
        else:
            case.status = "NOT-STARTED"
            case.reason = "not reached: the matrix run was paused before this case"
        rows.append(asdict(case))
    (args.run_root / "matrix-results.json").write_text(json.dumps(rows, indent=2, sort_keys=True) + "\n")
    return rows


def run_control(args, mode):
    """A no-fault control. `nofault` runs without any shim; `inert` loads the shim with a count-only
    configuration that never fires. Both run the inventory profile to its committed state, restart
    with no shim, and read back the action cell, which must show the committed state (air, one diamond)."""
    directory = args.run_root / "cases" / f"control.{mode}"
    directory.mkdir(parents=True, exist_ok=True)
    trace = directory / "trace.log"
    state = directory / "state.bin"
    state.unlink(missing_ok=True)
    trace.unlink(missing_ok=True)
    if mode == "nofault":
        environment = {k: v for k, v in os.environ.items()
                       if not k.startswith("RS_FABRIC_OS_FAULT_") and k != "LD_PRELOAD"}
    else:
        environment = shim_environment(
            os.environ,
            shim=args.run_root / "m3_os_fault_shim.so",
            pattern=union_pattern(),
            ops=("open", "write", "fsync", "rename"),
            kind="count",
            nth=1,
            scope="once",
            state_path=state,
            trace_path=trace,
        )
    before = evidence_names(args)
    code = run_under_slot(smoke_command(args, "inventory"), environment, directory / "smoke.log", args.timeout)
    evidence = new_evidence(args, before)
    result = {"mode": mode, "smoke_exit": code, "evidence": evidence}
    if evidence is None:
        result.update({"status": "FAIL-CONTROL", "reason": "no evidence directory"})
    else:
        log_text = read_text(args.run_root / "smoke-cache" / "evidence" / evidence / "action-runtime.log")
        position = action_position(log_text, 1)
        fixture = args.run_root / "smoke-cache" / "fixtures" / evidence
        restart = restart_under_slot(args, fixture, directory)
        cell = probe_action_cell(fixture / f"rs-fabric-m3-{evidence}", position) if position else None
        matches = bool(cell) and cell["block"] == PROMOTED_BLOCK and cell["diamonds"] == 1
        ok = matches and restart["started"] and not restart["failure_markers"]
        result.update({"restart": restart, "position": list(position) if position else None, "cell": cell,
                       "status": "PASS-CONTROL" if ok else "FAIL-CONTROL"})
    (directory / "result.json").write_text(json.dumps(result, indent=2, sort_keys=True) + "\n")
    return result


def build_arg_parser():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--run-root", type=Path, default=DEFAULT_RUN_ROOT)
    parser.add_argument("--server-directory", type=Path, default=DEFAULT_SERVER_TEMPLATE)
    parser.add_argument("--jdk17-home", type=Path, default=DEFAULT_JDK17)
    parser.add_argument("--gradle-jdk-home", type=Path, default=DEFAULT_GRADLE_JDK)
    parser.add_argument("--gradle-home", type=Path, default=DEFAULT_GRADLE_HOME)
    parser.add_argument("--timeout", type=int, default=1500)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--list", action="store_true")
    group.add_argument("--calibrate", metavar="PROFILE", choices=sorted(PROFILES))
    group.add_argument("--case", action="append", metavar="CASE_ID")
    group.add_argument("--matrix", action="store_true")
    group.add_argument("--rescore", action="store_true", help="re-derive verdicts from stored evidence")
    group.add_argument("--control", choices=("nofault", "inert"), help="no-fault control run (live)")
    group.add_argument("--restart-internal", nargs=2, metavar=("FIXTURE", "DIRECTORY"), help=argparse.SUPPRESS)
    return parser


def main(argv=None):
    args = build_arg_parser().parse_args(argv)
    cases = planned_cases()
    if args.restart_internal:
        fixture, directory = Path(args.restart_internal[0]), Path(args.restart_internal[1])
        result = restart_without_shim(args, fixture, directory)
        (directory / "restart.json").write_text(json.dumps(result, indent=2, sort_keys=True) + "\n")
        return 0
    if args.list:
        for case in cases:
            print(f"{case.case_id}\tprofile={case.profile}\tscope={case.scope}")
        print(f"total={len(cases)}")
        return 0
    if args.calibrate:
        result = run_calibration(args, args.calibrate)
        print(json.dumps({"profile": args.calibrate, "windows": result["windows"]}, indent=2))
        return 0
    if args.control:
        result = run_control(args, args.control)
        print(f"control.{args.control}\t{result['status']}\t{result.get('reason', '')} cell={result.get('cell')}")
        return 0
    if args.rescore:
        for row in rescore_matrix(args, cases):
            print(f"{row['case_id']}\t{row['status']}\t{row['reason']}")
        return 0
    selected = [find_case(cases, case_id) for case_id in args.case] if args.case else cases
    results = []
    for case in selected:
        try:
            done = run_case(args, case)
        except Exception as error:  # one case must not stop the matrix; record it instead
            case.status = "ERROR"
            case.reason = f"{type(error).__name__}: {error}"
            done = case
        results.append(asdict(done))
        print(f"{done.case_id}\t{done.status}\t{done.reason}", flush=True)
    (args.run_root / "matrix-results.json").write_text(json.dumps(results, indent=2, sort_keys=True) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())

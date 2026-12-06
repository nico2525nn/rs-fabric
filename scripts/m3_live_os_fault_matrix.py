#!/usr/bin/env python3
"""Live M3 OS write-fault matrix (W03).

Drives the official installed M3 smoke under live-slot.sh with the LD_PRELOAD OS
write-fault shim (scripts/m3_os_fault_shim.c). Each case injects one real libc-level
failure (ENOSPC, EIO, EACCES, or SIGKILL at the call) on one file class and operation,
at one occurrence, then classifies the fail-closed evidence of that run.

Restart without the shim is a separate process with no LD_PRELOAD. The shim is also
inert after its single fire (scope=once and a shared counter file), so the official
smoke's own reload phase, if it runs, is clean as well.

Usage:
  m3_live_os_fault_matrix.py --list
  m3_live_os_fault_matrix.py --calibrate <profile>              # count-only run, learns nth
  m3_live_os_fault_matrix.py --case <case-id> [--case ...]      # run selected cases
  m3_live_os_fault_matrix.py --matrix [--profile <p>]           # run every planned case
  m3_live_os_fault_matrix.py --classify <case-dir>              # re-derive a verdict

Results are written under --run-root (default /home/nico/.cache/rs-fabric-swarm/runs/W03),
never in git.
"""

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import time
from dataclasses import asdict, dataclass, field
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
REPOSITORY = SCRIPTS.parent
SHIM_SOURCE = SCRIPTS / "m3_os_fault_shim.c"
SMOKE_WINDOW = SCRIPTS / "m3_swarm_smoke_window.py"
LIVE_SLOT = Path("/home/nico/.cache/rs-fabric-swarm/bin/live-slot.sh")
DEFAULT_RUN_ROOT = Path("/home/nico/.cache/rs-fabric-swarm/runs/W03")
DEFAULT_SERVER_TEMPLATE = Path("/home/nico/.cache/rs-fabric-m3-stop-regression-template.H1fLsM/fixture")
DEFAULT_JDK17 = Path("/home/nico/dev/rs-fabric-cache/toolchains/jdk-17")
DEFAULT_GRADLE_JDK = Path("/usr/lib/jvm/java-25-openjdk-amd64")
DEFAULT_GRADLE_HOME = Path("/home/nico/dev/rs-fabric-cache/gradle-home")

FAULT_KINDS = ("enospc", "eio", "eacces", "sigkill")
TRACE_PREFIX = "RS_FABRIC_OS_FAULT_TRACE "
SHIM_ACTIVE_PREFIX = "RS_FABRIC_OS_FAULT_SHIM_ACTIVE"
SHIM_INJECTED_MARKER = "RS_FABRIC_OS_FAULT_SHIM_INJECTED"
SHIM_SIGKILL_MARKER = "RS_FABRIC_OS_FAULT_SHIM_SIGKILL"

# File classes, relative to the smoke's per-run fixture (fixtures/<run-id>/world).
# Patterns are fnmatch globs on absolute paths, so '*' also crosses '/'.
FILE_CLASSES = {
    "region": {
        "pattern": "*/fixtures/*/rs-fabric-m3-*/region/r.*.mca",
        "ops": ("write", "fsync"),
        "description": "vanilla region .mca (written in place, then forced)",
    },
    "playerdata": {
        "pattern": "*/fixtures/*/rs-fabric-m3-*/playerdata/*",
        "ops": ("open", "write", "fsync", "rename"),
        "description": "vanilla playerdata .dat, backup and M3 replacement temporaries",
    },
    "participant-staging": {
        "pattern": "*/fixtures/*/rs-fabric-m3-*/data/rsfabric_m3_world_commit.dat.pending-*.tmp",
        "ops": ("open", "write", "fsync", "rename"),
        "description": "Java participant staging file (CREATE_NEW, write, force, Files.move source)",
    },
    "participant-canonical": {
        "pattern": "*/fixtures/*/rs-fabric-m3-*/data/rsfabric_m3_world_commit.dat",
        "ops": ("rename", "fsync"),
        "description": "Java participant canonical WAL file; also carries the RSFWA checkpoint text",
    },
    "level-dat": {
        "pattern": "*/fixtures/*/rs-fabric-m3-*/level.dat*",
        "ops": ("write", "fsync", "rename"),
        "description": "vanilla level.dat (forced after the durable receipt)",
    },
}

PROFILES = {
    "inventory": {
        "flag": "--player-durable-inventory-callback-and-reload",
        "actions": 1,
        "description": "one durable inventory callback action, then restart",
    },
    "sequential": {
        "flag": "--player-durable-sequential-break-and-reload",
        "actions": 2,
        "description": "two sequential durable breaks, then restart",
    },
}


@dataclass
class Case:
    case_id: str
    file_class: str
    op: str
    kind: str
    occurrence: int
    profile: str
    scope: str = "once"
    nth: int | None = None
    status: str = "PLANNED"
    reason: str = ""
    verdict: dict = field(default_factory=dict)


def planned_cases():
    """The matrix: every class x its ops x fault kinds x the first durable action,
    plus the second action for region and playerdata (as the brief requires)."""
    cases = []
    for file_class, spec in FILE_CLASSES.items():
        for op in spec["ops"]:
            for kind in FAULT_KINDS:
                occurrences = [(1, "inventory")]
                if file_class in ("region", "playerdata"):
                    occurrences.append((2, "sequential"))
                for occurrence, profile in occurrences:
                    case_id = f"{file_class}.{op}.{kind}.action{occurrence}"
                    cases.append(Case(case_id, file_class, op, kind, occurrence, profile))
    return cases


def find_case(cases, case_id):
    for case in cases:
        if case.case_id == case_id:
            return case
    raise SystemExit(f"unknown case id: {case_id}")


def shim_environment(base, *, shim, pattern, ops, kind, nth, scope, state_path, trace_path):
    """The environment that makes the shim active. Stripped of any inherited shim settings."""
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
    """Trace records in log order: index, op, action, path, and the line number in the log."""
    records = []
    for line_number, line in enumerate(text.splitlines(), start=1):
        position = line.find(TRACE_PREFIX)
        if position < 0:
            continue
        fields = dict(
            re.findall(r"(\w+)=(\S+)", line[position + len(TRACE_PREFIX):])
        )
        path_match = re.search(r" path=(.*)$", line)
        if not {"index", "op", "action"} <= fields.keys() or path_match is None:
            continue
        records.append(
            {
                "line": line_number,
                "index": int(fields["index"]),
                "op": fields["op"],
                "action": fields["action"],
                "pid": int(fields.get("pid", "0")),
                "path": path_match.group(1),
            }
        )
    return records


def file_class_of(path):
    for name, spec in FILE_CLASSES.items():
        if re.fullmatch(glob_to_regex(spec["pattern"]), path):
            return name
    return None


def glob_to_regex(pattern):
    """fnmatch-style glob without FNM_PATHNAME: '*' crosses '/'. Used for classification."""
    escaped = re.escape(pattern).replace(r"\*", ".*").replace(r"\?", ".")
    return escaped


def op_matches(record_op, spec_ops):
    return record_op in spec_ops


def nth_for(records, file_class, op, occurrence_start_line, occurrence):
    """The nth shim index of the occurrence-th matching (class, op) call after a given log line."""
    spec = FILE_CLASSES[file_class]
    matching = [
        record
        for record in records
        if record["line"] > occurrence_start_line
        and record["op"] == op
        and file_class_of(record["path"]) == file_class
        and op_matches(record["op"], spec["ops"])
    ]
    if len(matching) < occurrence:
        return None
    return matching[occurrence - 1]["index"]


def fault_fired(records, case):
    """The shim fired exactly the requested fault on the requested class and op."""
    expected = case.kind
    return [
        record
        for record in records
        if record["action"] == expected
        and record["op"] == case.op
        and file_class_of(record["path"]) == case.file_class
    ]


def classify(case, records, smoke_exit, log_text):
    """Fail-closed verdict for one fault case. Returns a dict with explicit sub-checks.

    A case is PASS only when the fault fired on the intended call, the process did not
    succeed, no durability marker for the failed revision was emitted, and the restart
    check (run separately) recovered. Phase 1 alone cannot PASS a case.
    """
    fired = fault_fired(records, case)
    checks = {
        "fault_fired_on_intended_call": bool(fired),
        "phase1_nonzero_exit": smoke_exit != 0,
        "shim_marker_present": SHIM_INJECTED_MARKER in log_text
        or (case.kind == "sigkill" and SHIM_SIGKILL_MARKER in log_text),
        "no_success_marker_after_fault": not success_after_fault(log_text, fired),
    }
    if not fired:
        status = "NOT-RUN"
        reason = "fault never reached: the intended call did not occur in this run"
    elif all(checks[name] for name in ("fault_fired_on_intended_call", "phase1_nonzero_exit")):
        status = "PHASE1-FAIL-CLOSED"
        reason = "fault fired and phase 1 failed closed; restart verdict pending"
    else:
        status = "FAIL"
        reason = "fault fired but phase 1 did not fail closed"
    return {"status": status, "reason": reason, "checks": checks}


SUCCESS_MARKERS = (
    "WORLD_COMMIT_DURABLE_ACCEPTED",
    "RS_FABRIC_M3_RUST_WORLD_MUTATION_COMMITTED",
)


def success_after_fault(log_text, fired):
    if not fired:
        return False
    fault_line = max(record["line"] for record in fired)
    tail = "\n".join(log_text.splitlines()[fault_line:])
    return any(marker in tail for marker in SUCCESS_MARKERS)


def read_text(path):
    try:
        return Path(path).read_text(errors="replace")
    except FileNotFoundError:
        return ""


def build_command(args, profile, window_mode=True):
    flag = PROFILES[profile]["flag"]
    command = [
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
        flag,
    ]
    return command


def run_live(command, environment, log_path, timeout):
    """Run one smoke invocation under live-slot.sh, capturing its log."""
    slot_command = [str(LIVE_SLOT), *command]
    with log_path.open("wb") as log:
        try:
            completed = subprocess.run(
                slot_command,
                env=environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                timeout=timeout,
                check=False,
            )
            return completed.returncode
        except subprocess.TimeoutExpired:
            return 124


def case_directory(args, case_id):
    directory = args.run_root / "cases" / case_id
    directory.mkdir(parents=True, exist_ok=True)
    return directory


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
    group.add_argument("--classify", metavar="CASE_DIR", type=Path)
    return parser


def main(argv=None):
    args = build_arg_parser().parse_args(argv)
    cases = planned_cases()
    if args.list:
        for case in cases:
            print(f"{case.case_id}\tprofile={case.profile}\tscope=once")
        print(f"total={len(cases)}")
        return 0
    raise SystemExit("live execution is wired in a later step of this worker")


if __name__ == "__main__":
    sys.exit(main())

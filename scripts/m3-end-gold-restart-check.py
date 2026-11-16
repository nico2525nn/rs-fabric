#!/usr/bin/env python3
"""Run the installed-server M3 check and require End Gold after restart."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import uuid


ROOT = Path(__file__).resolve().parents[1]
EXISTING_PROOF = ROOT / "scripts" / "m3-end-callback-wal-recovery-smoke.py"
CACHE_DEFAULT = ROOT.parent / "rs-fabric-cache" / "goal-m3-end-gold-restart-check"
SUCCESS_MARKER = "M3_END_CALLBACK_WAL_RECOVERY_OK report="


def verify_report(report, *, evidence_root, expected_sha256=None):
    report = Path(report)
    if report.is_symlink() or not report.is_file():
        raise ValueError(f"the real-server recovery report is missing or unsafe: {report}")
    if not report.resolve(strict=True).is_relative_to(Path(evidence_root).resolve(strict=True)):
        raise ValueError("the real-server recovery report is outside the task-owned evidence directory")
    digest = hashlib.sha256(report.read_bytes()).hexdigest()
    if expected_sha256 is not None and digest != expected_sha256:
        raise ValueError("the real-server recovery report hash does not match its completion marker")
    result = json.loads(report.read_text(encoding="utf-8"))
    action = result.get("action", {})
    recovery = result.get("recovery", {})
    source = result.get("sourceRevision")
    if not isinstance(source, dict):
        raise ValueError("the real-server recovery report is missing source identity")
    if (
        result.get("result") != "passed"
        or action.get("dimension") != "minecraft:the_end"
        or action.get("block") != "minecraft:gold_block"
        or recovery.get("protocol763EndGoldAfterRestart") is not True
        or source.get("workingTreeClean") is not True
    ):
        raise ValueError("the installed-server path did not leave End Gold readable after restart")
    return {
        "result": "passed",
        "dimension": action["dimension"],
        "block": action["block"],
        "protocol763EndGoldAfterRestart": True,
        "sourceRevision": source.get("sourceRevision"),
        "report": str(report),
        "reportSha256": digest,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-directory", type=Path, required=True)
    parser.add_argument("--cache-root", type=Path, default=CACHE_DEFAULT)
    parser.add_argument("--jdk17-home", type=Path)
    parser.add_argument("--gradle-jdk-home", type=Path)
    args = parser.parse_args()

    cache = args.cache_root.resolve()
    logs = cache / "logs"
    logs.mkdir(parents=True, exist_ok=True)
    log = logs / f"m3-end-gold-restart-{uuid.uuid4().hex}.log"
    command = [
        sys.executable,
        str(EXISTING_PROOF),
        "--server-directory",
        str(args.server_directory.resolve(strict=True)),
        "--cache-root",
        str(cache),
    ]
    if args.jdk17_home is not None:
        command.extend(("--jdk17-home", str(args.jdk17_home.resolve(strict=True))))
    if args.gradle_jdk_home is not None:
        command.extend(("--gradle-jdk-home", str(args.gradle_jdk_home.resolve(strict=True))))
    environment = os.environ.copy()
    environment["TMPDIR"] = str(cache / "tmp")
    Path(environment["TMPDIR"]).mkdir(parents=True, exist_ok=True)
    environment["PYTHONPYCACHEPREFIX"] = str(cache / "pycache")

    with log.open("x", encoding="utf-8") as output:
        completed = subprocess.run(
            command,
            cwd=ROOT,
            env=environment,
            stdout=output,
            stderr=subprocess.STDOUT,
            check=False,
        )
    if completed.returncode != 0:
        tail = log.read_text(encoding="utf-8", errors="replace").splitlines()[-40:]
        raise RuntimeError(
            f"installed-server M3 check failed with exit code {completed.returncode}; "
            f"log={log}\n" + "\n".join(tail)
        )

    markers = [line for line in log.read_text(encoding="utf-8").splitlines() if line.startswith(SUCCESS_MARKER)]
    if len(markers) != 1:
        raise ValueError(f"expected one existing real-server completion marker, found {len(markers)}; log={log}")
    report_and_hash = markers[0][len(SUCCESS_MARKER):]
    report_path, separator, report_hash = report_and_hash.rpartition(" sha256=")
    if not separator or re.fullmatch(r"[0-9a-f]{64}", report_hash) is None:
        raise ValueError(f"malformed real-server completion marker: {markers[0]}")
    summary = verify_report(
        report_path,
        evidence_root=cache / "evidence",
        expected_sha256=report_hash,
    )
    summary["log"] = str(log)
    print("M3_END_GOLD_RESTART_OK " + json.dumps(summary, sort_keys=True))


if __name__ == "__main__":
    main()

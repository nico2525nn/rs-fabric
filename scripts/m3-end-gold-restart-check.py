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
EXISTING_PROOF = ROOT / "scripts" / "m3-end-callback-region-crash-recovery-smoke.py"
CACHE_DEFAULT = ROOT.parent / "rs-fabric-cache" / "goal-m3-end-gold-restart-check"
SUCCESS_MARKER = "M3_END_CALLBACK_REGION_CRASH_RECOVERY_OK report="
REPORT_MAX_BYTES = 64 * 1024


def verify_report(report, *, evidence_root, expected_sha256=None):
    report = Path(report)
    if report.is_symlink() or not report.is_file() or report.stat().st_size > REPORT_MAX_BYTES:
        raise ValueError(f"the real-server recovery report is missing or unsafe: {report}")
    if not report.resolve(strict=True).is_relative_to(Path(evidence_root).resolve(strict=True)):
        raise ValueError("the real-server recovery report is outside the task-owned evidence directory")
    content = report.read_bytes()
    digest = hashlib.sha256(content).hexdigest()
    if expected_sha256 is not None and digest != expected_sha256:
        raise ValueError("the real-server recovery report hash does not match its completion marker")
    result = json.loads(content)
    if not isinstance(result, dict):
        raise ValueError("the real-server recovery report is not a JSON object")
    source_revision = result.get("sourceRevision")
    source_tree = result.get("sourceTree")
    if (
        result.get("result") != "passed"
        or result.get("dimension") != "minecraft:the_end"
        or result.get("block") != "minecraft:gold_block"
        or result.get("protocol") != 763
        or result.get("stateId") != 2091
        or result.get("rustCallbackWriteAuthorized") is not True
        or result.get("fabricCallbackMutationObserved") is not True
        or result.get("endGoldObservedAfterRestart") is not True
        or result.get("playerDimensionAfterRestart") != "minecraft:the_end"
        or not isinstance(source_revision, str)
        or re.fullmatch(r"[0-9a-f]{40}", source_revision) is None
        or not isinstance(source_tree, str)
        or re.fullmatch(r"[0-9a-f]{40}", source_tree) is None
        or result.get("workingTreeClean") is not True
    ):
        raise ValueError("the installed-server path did not leave End Gold readable after restart")
    return {
        "result": "passed",
        "dimension": result["dimension"],
        "position": result.get("position"),
        "block": result["block"],
        "stateId": result["stateId"],
        "rustCallbackWriteAuthorized": True,
        "fabricCallbackMutationObserved": True,
        "endGoldObservedAfterRestart": True,
        "playerDimensionAfterRestart": result["playerDimensionAfterRestart"],
        "sourceRevision": source_revision,
        "sourceTree": source_tree,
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
    report_path = markers[0][len(SUCCESS_MARKER):]
    if not report_path:
        raise ValueError(f"malformed real-server completion marker: {markers[0]}")
    summary = verify_report(
        report_path,
        evidence_root=cache / "evidence",
    )
    summary["log"] = str(log)
    print("M3_END_GOLD_RESTART_OK " + json.dumps(summary, sort_keys=True))


if __name__ == "__main__":
    main()

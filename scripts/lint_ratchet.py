#!/usr/bin/env python3
"""Ratchet lint counts against lint-baseline.json: a count per (tool, rule) may only go down.

Usage: lint_ratchet.py [--update]. Without --update, exit 1 when any count differs from the
baseline (an increase is a regression; a decrease must be recorded so it cannot come back).
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
from collections import Counter
from collections.abc import Callable
from pathlib import Path

Counts = dict[str, dict[str, int]]

ROOT = Path(__file__).resolve().parent.parent
BASELINE = ROOT / "lint-baseline.json"
MYPY_CODE = re.compile(r": error: .*\[([a-z-]+)\]$")


def _run(command: list[str]) -> str:
    result = subprocess.run(command, cwd=ROOT, capture_output=True, text=True, check=False)
    return result.stdout


def clippy_counts() -> Counter[str]:
    out = _run(
        [
            "cargo",
            "clippy",
            "--locked",
            "-p",
            "rs-fabric-runtime",
            "--features",
            "jvm-callback",
            "--lib",
            "--bins",
            "--message-format=json",
        ]
    )
    counts: Counter[str] = Counter()
    for line in out.splitlines():
        message = json.loads(line)
        if message.get("reason") != "compiler-message":
            continue
        diagnostic = message["message"]
        code = (diagnostic.get("code") or {}).get("code")
        if code and diagnostic["level"] == "warning":
            counts[code] += 1
    return counts


def ruff_counts() -> Counter[str]:
    out = _run(["ruff", "check", "scripts", "--output-format", "json", "--no-cache", "--exit-zero"])
    return Counter(str(item["code"]) for item in json.loads(out))


def mypy_counts() -> Counter[str]:
    out = _run(["mypy", "scripts", "--show-error-codes", "--no-error-summary"])
    return Counter(match.group(1) for line in out.splitlines() if (match := MYPY_CODE.search(line)))


COLLECTORS: dict[str, Callable[[], Counter[str]]] = {"clippy": clippy_counts, "ruff": ruff_counts, "mypy": mypy_counts}


def collect() -> Counts:
    return {tool: dict(sorted(collector().items())) for tool, collector in COLLECTORS.items()}


def diff(baseline: Counts, current: Counts) -> list[str]:
    lines: list[str] = []
    for tool in sorted(set(baseline) | set(current)):
        old, new = baseline.get(tool, {}), current.get(tool, {})
        for rule in sorted(set(old) | set(new)):
            before, after = old.get(rule, 0), new.get(rule, 0)
            if after > before:
                lines.append(f"REGRESSION {tool} {rule}: {before} -> {after}")
            elif after < before:
                lines.append(f"IMPROVED   {tool} {rule}: {before} -> {after} (run with --update)")
    return lines


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--update", action="store_true", help="write the current counts as the baseline")
    args = parser.parse_args()
    current = collect()
    if args.update:
        BASELINE.write_text(json.dumps(current, indent=2) + "\n", encoding="utf-8")
        return 0
    baseline: Counts = json.loads(BASELINE.read_text(encoding="utf-8"))
    changes = diff(baseline, current)
    print("\n".join(changes) or "lint counts match the baseline")
    return 1 if changes else 0


if __name__ == "__main__":
    sys.exit(main())

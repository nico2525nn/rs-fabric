#!/usr/bin/env python3
"""Ratchet lint counts against lint-baseline.json: a count per (tool, rule) may only go down.

Counted: clippy warnings on all targets, ruff with `# noqa` ignored, mypy errors, and every
suppression (`#[allow]`/`#[expect]` per lint, `# type: ignore`, `# noqa`). The lint
configuration files are hashed, so loosening a rule shows up as a baseline change.

Modes:
  (default)        fail on any difference: a rise is a regression, a fall must be recorded.
  --increase-only  fail only on rises (main pushes, where parallel fixes may land unrecorded).
  --update         write the current counts as the baseline.
A tool that fails to run (bad exit code) stops the ratchet with exit 2 instead of counting 0.
"""

from __future__ import annotations

import argparse
import hashlib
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
REQUIREMENTS = ROOT / "scripts" / "lint-requirements.txt"
RUST_TOOLCHAIN = "1.98.1"
CONFIG_FILES = ("clippy.toml", "pyproject.toml", "runtime-rust/Cargo.toml")
MYPY_CODE = re.compile(r": error: .*\[([a-z-]+)\]$")
RUST_SUPPRESSION = re.compile(r"#!?\[(?:allow|expect)\(([^\]]*)\)\]")
REASON = re.compile(r'reason\s*=\s*"(?:[^"\\]|\\.)*"')
PY_TYPE_IGNORE = re.compile(r"#\s*type:\s*ignore")
PY_NOQA = re.compile(r"#\s*noqa")


class ToolError(Exception):
    pass


def _run(command: list[str], ok: frozenset[int] = frozenset({0})) -> str:
    result = subprocess.run(command, cwd=ROOT, capture_output=True, text=True, check=False)
    if result.returncode not in ok:
        raise ToolError(
            f"{' '.join(command[:2])} exited {result.returncode}:\n{(result.stderr or result.stdout)[-4000:]}"
        )
    return result.stdout


def check_versions() -> None:
    pins = dict(line.split("==") for line in REQUIREMENTS.read_text(encoding="utf-8").split())
    found = {
        "ruff": _run(["ruff", "--version"]).split()[1],
        "mypy": _run(["mypy", "--version"]).split()[1],
        "rustc": _run(["rustc", "--version"]).split()[1],
    }
    wanted = {"ruff": pins["ruff"], "mypy": pins["mypy"], "rustc": RUST_TOOLCHAIN}
    if found != wanted:
        raise ToolError(f"lint tool versions {found} differ from the pins {wanted}")


def clippy_counts() -> Counter[str]:
    out = _run([
        "cargo", "clippy", "--locked", "-p", "rs-fabric-runtime", "--features", "jvm-callback",
        "--all-targets", "--message-format=json",
    ])  # fmt: skip
    seen: set[tuple[str, str, int, int]] = set()
    for line in out.splitlines():
        message = json.loads(line)
        diagnostic = message.get("message") if message.get("reason") == "compiler-message" else None
        if not diagnostic or diagnostic["level"] != "warning" or not diagnostic.get("code"):
            continue
        span = next((s for s in diagnostic["spans"] if s["is_primary"]), diagnostic["spans"][0])
        seen.add((diagnostic["code"]["code"], span["file_name"], span["line_start"], span["column_start"]))
    return Counter(code for code, *_ in seen)


def ruff_counts() -> Counter[str]:
    out = _run(["ruff", "check", "scripts", "--output-format", "json", "--no-cache", "--ignore-noqa", "--exit-zero"])
    return Counter(str(item["code"]) for item in json.loads(out))


def mypy_counts() -> Counter[str]:
    out = _run(["mypy", "scripts", "--show-error-codes", "--no-error-summary"], ok=frozenset({0, 1}))
    return Counter(match.group(1) for line in out.splitlines() if (match := MYPY_CODE.search(line)))


def suppressed_lints(group: str) -> list[str]:
    """Lint names inside one `#[allow(...)]`/`#[expect(...)]`, without the `reason = "..."` field."""
    return [lint.strip() for lint in REASON.sub("", group).split(",") if lint.strip()]


def suppression_counts() -> Counter[str]:
    counts: Counter[str] = Counter()
    for path in (ROOT / "runtime-rust").rglob("*.rs"):
        if "vendor" in path.parts:
            continue
        for group in RUST_SUPPRESSION.findall(path.read_text(encoding="utf-8")):
            counts.update(f"rust:{lint}" for lint in suppressed_lints(group))
    for path in (ROOT / "scripts").rglob("*.py"):
        text = path.read_text(encoding="utf-8")
        counts["python:type-ignore"] += len(PY_TYPE_IGNORE.findall(text))
        counts["python:noqa"] += len(PY_NOQA.findall(text))
    return +counts


def config_hash() -> Counter[str]:
    digest = hashlib.sha256()
    for name in CONFIG_FILES:
        digest.update(name.encode() + b"\0" + (ROOT / name).read_bytes() + b"\0")
    return Counter({digest.hexdigest()[:16]: 1})


COLLECTORS: dict[str, Callable[[], Counter[str]]] = {
    "clippy": clippy_counts,
    "ruff": ruff_counts,
    "mypy": mypy_counts,
    "suppressions": suppression_counts,
    "config": config_hash,
}


def collect() -> Counts:
    return {tool: dict(sorted(collector().items())) for tool, collector in COLLECTORS.items()}


def diff(baseline: Counts, current: Counts, *, increase_only: bool = False) -> list[str]:
    lines: list[str] = []
    for tool in sorted(set(baseline) | set(current)):
        old, new = baseline.get(tool, {}), current.get(tool, {})
        if tool == "config":
            if old != new:
                lines.append("CHANGED    lint configuration (review the config diff, then run with --update)")
            continue
        for rule in sorted(set(old) | set(new)):
            before, after = old.get(rule, 0), new.get(rule, 0)
            if after > before:
                lines.append(f"REGRESSION {tool} {rule}: {before} -> {after}")
            elif after < before and not increase_only:
                lines.append(f"IMPROVED   {tool} {rule}: {before} -> {after} (run with --update)")
    return lines


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--update", action="store_true", help="write the current counts as the baseline")
    mode.add_argument("--increase-only", action="store_true", help="fail only when a count rises")
    args = parser.parse_args()
    try:
        check_versions()
        current = collect()
    except ToolError as error:
        print(f"lint_ratchet: {error}", file=sys.stderr)
        return 2
    if args.update:
        BASELINE.write_text(json.dumps(current, indent=2) + "\n", encoding="utf-8")
        return 0
    baseline: Counts = json.loads(BASELINE.read_text(encoding="utf-8"))
    changes = diff(baseline, current, increase_only=args.increase_only)
    print("\n".join(changes) or "lint counts match the baseline")
    return 1 if changes else 0


if __name__ == "__main__":
    sys.exit(main())

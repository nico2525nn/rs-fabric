#!/usr/bin/env python3
"""Ratchet lint counts against lint-baseline.json: a count per (tool, rule) may only go down.

Counted:
- clippy on all targets, with every configured lint force-warned, so allow/expect attributes
  in any form (cfg_attr, crate level, macros) cannot hide a site;
- ruff with inline suppression comments ignored, and mypy errors, over git-tracked scripts;
- Python suppressions mypy cannot be told to ignore (type-ignore and mypy file comments,
  the no_type_check decorator, ruff/flake8 suppression comments);
- the lint sections of every lint configuration file, as one hash, so loosening a rule or
  adding an overriding config file shows up as a configuration change.

Modes:
  (default)        fail on any difference: a rise is a regression, a fall must be recorded.
  --increase-only  fail only on rises and config changes (main pushes, where parallel fixes
                   may land unrecorded).
  --update         write the current counts as the baseline.
A tool that cannot run, or exits with an unexpected code, stops the ratchet with exit 2.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tomllib
from collections import Counter
from collections.abc import Callable
from pathlib import Path

Counts = dict[str, dict[str, int]]

ROOT = Path(__file__).resolve().parent.parent
BASELINE = ROOT / "lint-baseline.json"
REQUIREMENTS = ROOT / "scripts" / "lint-requirements.txt"
RUST_TOOLCHAIN = "1.98.1"
MYPY_CODE = re.compile(r": error: .*\[([a-z-]+)\]$")
PY_SUPPRESSIONS = {
    "type-ignore": re.compile(r"#\s*type:\s*ignore"),
    "mypy-comment": re.compile(r"#\s*mypy:"),
    "no-type-check": re.compile(r"\bno_type_check\b"),
    "noqa": re.compile(r"#\s*(?:ruff:\s*)?noqa", re.IGNORECASE),
}
CONFIG_NAMES = frozenset({
    "Cargo.toml", "clippy.toml", ".clippy.toml", "ruff.toml", ".ruff.toml",
    "mypy.ini", ".mypy.ini", "setup.cfg", "pyproject.toml", "config", "config.toml",
})  # fmt: skip
LINT_TABLES = {
    "Cargo.toml": (("lints",), ("workspace", "lints")),
    "pyproject.toml": (("tool", "ruff"), ("tool", "mypy")),
}


class ToolError(Exception):
    pass


def _run(command: list[str], ok: frozenset[int] = frozenset({0})) -> str:
    try:
        result = subprocess.run(command, cwd=ROOT, capture_output=True, text=True, check=False)
    except OSError as error:
        raise ToolError(f"{command[0]} could not run: {error}") from error
    if result.returncode not in ok:
        detail = (result.stderr or result.stdout)[-4000:]
        raise ToolError(f"{' '.join(command[:2])} exited {result.returncode}:\n{detail}")
    return result.stdout


def tracked(*patterns: str) -> list[str]:
    """Tracked and untracked-but-not-ignored files, so local runs see what CI will see after a commit."""
    out = _run(["git", "ls-files", "--cached", "--others", "--exclude-standard", "--", *patterns])
    return sorted(path for path in out.splitlines() if (ROOT / path).is_file())


def check_environment() -> None:
    pins = dict(line.split("==") for line in REQUIREMENTS.read_text(encoding="utf-8").split())
    found = {
        "ruff": _run(["ruff", "--version"]).split()[1],
        "mypy": _run(["mypy", "--version"]).split()[1],
        "rustc": _run(["rustc", "--version"]).split()[1],
    }
    wanted = {"ruff": pins["ruff"], "mypy": pins["mypy"], "rustc": RUST_TOOLCHAIN}
    if found != wanted:
        raise ToolError(f"lint tool versions {found} differ from the pins {wanted}")
    flags = {name: os.environ[name] for name in ("RUSTFLAGS", "CARGO_ENCODED_RUSTFLAGS") if os.environ.get(name)}
    if flags:
        raise ToolError(f"unset {sorted(flags)}: rustflags can silence lints outside the counted config")


def configured_clippy_lints() -> list[str]:
    manifest = tomllib.loads((ROOT / "runtime-rust" / "Cargo.toml").read_text(encoding="utf-8"))
    return ["clippy::all", *(f"clippy::{name}" for name in manifest["lints"]["clippy"])]


def clippy_counts() -> Counter[str]:
    force = [flag for lint in configured_clippy_lints() for flag in ("--force-warn", lint)]
    out = _run([
        "cargo", "clippy", "--locked", "-p", "rs-fabric-runtime", "--features", "jvm-callback",
        "--all-targets", "--message-format=json", "--", *force,
    ])  # fmt: skip
    seen: set[tuple[str, str]] = set()
    for line in out.splitlines():
        message = json.loads(line)
        diagnostic = message.get("message") if message.get("reason") == "compiler-message" else None
        if diagnostic and diagnostic["level"] == "warning" and diagnostic.get("code"):
            seen.add((diagnostic["code"]["code"], diagnostic["rendered"]))
    return Counter(code for code, _ in seen)


def ruff_counts() -> Counter[str]:
    files = tracked("scripts/*.py")
    out = _run(["ruff", "check", "--output-format", "json", "--no-cache", "--ignore-noqa", "--exit-zero", *files])
    return Counter(str(item["code"]) for item in json.loads(out))


def mypy_counts() -> Counter[str]:
    out = _run(["mypy", "--show-error-codes", "--no-error-summary", *tracked("scripts/*.py")], ok=frozenset({0, 1}))
    return Counter(match.group(1) for line in out.splitlines() if (match := MYPY_CODE.search(line)))


def suppression_counts() -> Counter[str]:
    counts: Counter[str] = Counter()
    for path in tracked("*.py"):
        if path in {"scripts/lint_ratchet.py", "scripts/test_lint_ratchet.py"}:
            continue
        text = (ROOT / path).read_text(encoding="utf-8")
        for name, pattern in PY_SUPPRESSIONS.items():
            counts[f"python:{name}"] += len(pattern.findall(text))
    return +counts


def config_hash() -> Counter[str]:
    """Hash the lint-relevant part of every config file that rustc, clippy, ruff or mypy may read."""
    digest = hashlib.sha256()
    for path in tracked("*"):
        name = Path(path).name
        if name not in CONFIG_NAMES or (name.startswith("config") and Path(path).parent.name != ".cargo"):
            continue
        content: object = (ROOT / path).read_text(encoding="utf-8")
        if name in LINT_TABLES:
            document = tomllib.loads(str(content))
            content = [_lookup(document, keys) for keys in LINT_TABLES[name]]
        digest.update(json.dumps([path, content], sort_keys=True).encode())
    return Counter({digest.hexdigest()[:16]: 1})


def _lookup(document: dict[str, object], keys: tuple[str, ...]) -> object:
    value: object = document
    for key in keys:
        value = value.get(key) if isinstance(value, dict) else None
    return value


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
        check_environment()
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

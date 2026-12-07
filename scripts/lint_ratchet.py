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
import configparser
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
from typing import Any

Counts = dict[str, dict[str, int]]

ROOT = Path(__file__).resolve().parent.parent
BASELINE = ROOT / "lint-baseline.json"
REQUIREMENTS = ROOT / "scripts" / "lint-requirements.txt"
RUST_TOOLCHAIN = "1.98.1"
# rustc rejects `--force-warn warnings` (E0602), so every warn/deny-by-default lint is listed from
# `rustc -W help`. The others listed here are feature-gated on stable 1.98.1 (naming them only
# yields `unknown_lints`); re-check this set when the pinned toolchain changes.
NOT_FORCEABLE = frozenset({
    "warnings", "tail-call-track-caller", "default-overrides-default-fields", "test-unstable-lint",
})  # fmt: skip
# `#[clippy::msrv]` switches MSRV-gated clippy lints off, which --force-warn cannot override.
RUST_MSRV_ATTRIBUTE = re.compile(r"^(?![ \t]*//)[^\n]*?\bclippy\s*::\s*(?:r#)?msrv", re.MULTILINE)
LINT_ENV = re.compile(r"RUSTFLAGS$|^CLIPPY_CONF_DIR$|WRAPPER$|RUSTC$|^CLIPPY_DRIVER")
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
    # rust-version sets clippy's MSRV like #[clippy::msrv] does, so it is lint configuration too.
    "Cargo.toml": (
        ("lints",),
        ("workspace", "lints"),
        ("package", "rust-version"),
        ("workspace", "package", "rust-version"),
    ),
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
    flags = sorted(name for name, value in os.environ.items() if value and LINT_ENV.search(name))
    if flags:
        raise ToolError(f"unset {flags}: they can change lints outside the counted config")
    cargo_home = Path(os.environ.get("CARGO_HOME") or Path.home() / ".cargo")
    homes = [parent / ".cargo" for parent in ROOT.parents] + [cargo_home]
    outside = [home / name for home in homes for name in ("config", "config.toml")]
    if found_outside := [str(path) for path in outside if path.exists()]:
        raise ToolError(f"cargo config outside the repository can change lints: {found_outside}")


def forced_lints() -> list[str]:
    """Every lint whose sites must count even when allowed or expected in source."""
    manifest = tomllib.loads((ROOT / "runtime-rust" / "Cargo.toml").read_text(encoding="utf-8"))
    lints = manifest.get("lints", {})
    if not isinstance(lints.get("clippy"), dict) or not isinstance(lints.get("rust"), dict):
        raise ToolError("runtime-rust/Cargo.toml must define [lints.rust] and [lints.clippy] tables directly")
    return [*default_rustc_lints(), *lints["rust"], "clippy::all", *(f"clippy::{name}" for name in lints["clippy"])]


def default_rustc_lints() -> list[str]:
    """Every rustc lint that warns or denies by default, from the pinned toolchain's own table."""
    table = _run(["rustc", "-W", "help"]).split("Lint checks provided by rustc:")[1].split("Lint groups")[0]
    rows = (line.split() for line in table.splitlines())
    return [row[0] for row in rows if len(row) > 1 and row[1] in {"warn", "deny"} and row[0] not in NOT_FORCEABLE]


def clippy_counts() -> Counter[str]:
    force = [flag for lint in forced_lints() for flag in ("--force-warn", lint)]
    out = _run([
        "cargo", "clippy", "--locked", "-p", "rs-fabric-runtime", "--features", "jvm-callback",
        "--all-targets", "--message-format=json", "--", *force,
    ])  # fmt: skip
    keys = {diagnostic_key(json.loads(line)) for line in out.splitlines()}
    return Counter(key[0] for key in keys if key is not None)


def diagnostic_key(message: dict[str, Any]) -> tuple[str, str, int, int, str, tuple[object, ...]] | None:
    """One key per warning site: lib and test builds report the same site with different notes,
    and a site inside a macro is keyed by its chain of call sites."""
    diagnostic = message.get("message") if message.get("reason") == "compiler-message" else None
    if not diagnostic or diagnostic["level"] != "warning" or not diagnostic.get("code"):
        return None
    span: dict[str, Any] = next(
        (s for s in diagnostic["spans"] if s["is_primary"]), {"file_name": "", "byte_start": 0, "byte_end": 0}
    )
    code, message_text = diagnostic["code"]["code"], diagnostic["message"]
    return (code, span["file_name"], span["byte_start"], span["byte_end"], message_text, _call_sites(span))


def _call_sites(span: dict[str, Any]) -> tuple[object, ...]:
    expansion = span.get("expansion")
    if not expansion:
        return ()
    call = expansion["span"]
    return ((call["file_name"], call["byte_start"]), *_call_sites(call))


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
    for path in tracked("*.rs"):
        if "/vendor/" not in f"/{path}":
            counts["rust:clippy-msrv"] += len(RUST_MSRV_ATTRIBUTE.findall((ROOT / path).read_text(encoding="utf-8")))
    return +counts


def config_hash() -> Counter[str]:
    """Hash the lint-relevant part of every config file that rustc, clippy, ruff or mypy may read."""
    digest = hashlib.sha256()
    for path in tracked("*"):
        name = Path(path).name
        if name not in CONFIG_NAMES or (name.startswith("config") and Path(path).parent.name != ".cargo"):
            continue
        content: object = (ROOT / path).read_text(encoding="utf-8")
        try:
            if follows_other_files(name, str(content)):
                raise ToolError(f"{path}: extend/plugins/include pull in files the hash cannot follow")
            if name in LINT_TABLES:
                document = tomllib.loads(str(content))
                content = [_lookup(document, keys) for keys in LINT_TABLES[name]]
        except (configparser.Error, tomllib.TOMLDecodeError) as error:
            raise ToolError(f"{path} could not be parsed: {error}") from error
        digest.update(json.dumps([path, content], sort_keys=True).encode())
    return Counter({digest.hexdigest()[:16]: 1})


FOLLOW_KEYS: dict[str, tuple[tuple[str, ...], ...]] = {
    "pyproject.toml": (("tool", "ruff", "extend"), ("tool", "mypy", "plugins")),
    "config": (("include",),),
    "config.toml": (("include",),),
}


def follows_other_files(name: str, text: str) -> bool:
    """ruff `extend`, mypy `plugins` and cargo `include` read files the hash does not cover."""
    if name.endswith((".ini", ".cfg")):
        parser = configparser.ConfigParser()
        parser.read_string(text)
        return parser.has_option("mypy", "plugins")
    if name == "Cargo.toml" or not (name.endswith(".toml") or name == "config"):
        return False
    document = tomllib.loads(text)
    return any(_lookup(document, key) is not None for key in FOLLOW_KEYS.get(name, (("extend",),)))


def _lookup(document: dict[str, object], keys: tuple[str, ...]) -> object:
    value: object = document
    for key in keys:
        value = value.get(key) if isinstance(value, dict) else None
    return value


COLLECTORS: dict[str, Callable[[], Counter[str]]] = {
    "config": config_hash,  # first: refuses indirect config before the tools read it
    "clippy": clippy_counts,
    "ruff": ruff_counts,
    "mypy": mypy_counts,
    "suppressions": suppression_counts,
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
    parser.add_argument(
        "--against", type=Path, help="also fail when a count rises above this baseline (the target branch's)"
    )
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
    if args.against is not None and args.against.is_file():
        target: Counts = json.loads(args.against.read_text(encoding="utf-8"))
        counts_only = {tool: rules for tool, rules in current.items() if tool != "config"}
        if target.pop("config", None) != current["config"]:
            print(f"NOTE: lint configuration differs from {args.against.name}; review the config diff")
        changes += [f"{line} (against {args.against.name})" for line in diff(target, counts_only, increase_only=True)]
    print("\n".join(changes) or "lint counts match the baseline")
    return 1 if changes else 0


if __name__ == "__main__":
    sys.exit(main())

"""Helpers shared by the verification scripts: hashing, ports, processes, logs, fixtures and reports."""

import argparse
import hashlib
import importlib.util
import json
import os
import shutil
import socket
import sys
import time
import uuid
from collections.abc import Sequence
from pathlib import Path
from typing import Any, Protocol

SCRIPTS_DIRECTORY = Path(__file__).resolve().parent
FIXTURE_INPUTS = (
    "fabric-server-launch.jar",
    "fabric-server-launcher.properties",
    "server.jar",
    "libraries",
    "mods",
    "eula.txt",
)


class Process(Protocol):
    @property
    def returncode(self) -> int | None: ...

    def poll(self) -> int | None: ...


def sha256_file(path: str | Path, maximum_bytes: int | None = None) -> str:
    digest = hashlib.sha256()
    total = 0
    with Path(path).open("rb") as source:
        while block := source.read(1024 * 1024):
            total += len(block)
            if maximum_bytes is not None and total > maximum_bytes:
                raise RuntimeError(f"file exceeds its evidence bound: {path}")
            digest.update(block)
    return digest.hexdigest()


def require_pinned(path: Path, expected_sha256: str | None, label: str) -> str:
    """Hash a regular file and, when a pin is given, require it to match."""
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"required {label} artifact is missing or unsafe: {path}")
    actual = sha256_file(path)
    if expected_sha256 is not None and actual != expected_sha256:
        raise ValueError(f"required {label} artifact hash mismatch: {actual}")
    return actual


def reserve_port() -> int:
    """An ephemeral loopback port that was free a moment ago."""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        port: int = listener.getsockname()[1]
        return port


def load_script(script: str | Path, module_name: str) -> Any:
    """Import a sibling script whose file name is not a module name; its attributes are unknowable here."""
    path = SCRIPTS_DIRECTORY / script
    spec = importlib.util.spec_from_file_location(module_name, path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load script {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[module_name] = module
    spec.loader.exec_module(module)
    return module


def offline_player_uuid(username: str) -> uuid.UUID:
    digest = hashlib.md5(f"OfflinePlayer:{username}".encode(), usedforsecurity=False).digest()
    return uuid.UUID(bytes=digest, version=3)


def persistent_directory(path: str | Path, label: str) -> Path:
    """Create a directory that survives cleanup: not a symlink and not under /tmp."""
    chosen = Path(path).expanduser()
    if chosen.is_symlink():
        raise ValueError(f"{label} must not be a symlink: {chosen}")
    resolved = chosen.resolve()
    if resolved == Path("/tmp") or Path("/tmp") in resolved.parents:
        raise ValueError(f"{label} must stay on persistent storage, not /tmp: {resolved}")
    resolved.mkdir(parents=True, exist_ok=True)
    return resolved


def process_group_members(process_group_id: int) -> list[int]:
    """Live (not zombie) Linux processes of one process group."""
    members = []
    for entry in Path("/proc").iterdir():
        if not entry.name.isdecimal():
            continue
        try:
            stat = (entry / "stat").read_text(encoding="ascii")
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        # The command name may contain spaces, so the fields start after its closing parenthesis.
        fields = stat[stat.rfind(")") + 1 :].split()
        if len(fields) >= 3 and fields[2] == str(process_group_id) and fields[0] not in ("Z", "X"):
            members.append(int(entry.name))
    return members


def read_log(path: Path) -> str:
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except FileNotFoundError:
        return ""


def wait_for_log(path: Path, process: Process, markers: Sequence[str], timeout: float, label: str) -> str:
    """Return the log once it holds every marker, while the process is still alive."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        output = read_log(path)
        if all(marker in output for marker in markers):
            return output
        if process.poll() is not None:
            raise RuntimeError(
                f"{label} exited {process.returncode} before {list(markers)}; log={path}\n{output[-5000:]}"
            )
        time.sleep(0.1)
    raise TimeoutError(f"{label} did not emit {list(markers)} in {timeout}s; log={path}\n{read_log(path)[-5000:]}")


def wait_for_file(path: Path, process: Process, timeout: float, label: str) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if path.is_file():
            return
        if process.poll() is not None:
            raise RuntimeError(f"{label} exited {process.returncode} before creating {path}")
        time.sleep(0.05)
    raise TimeoutError(f"{label} did not create {path} in {timeout}s")


def marker_fields(line: str, prefix: str) -> dict[str, str]:
    """Parse the unique `key=value` tokens that follow a marker prefix."""
    if not line.startswith(prefix):
        raise ValueError(f"marker does not start with {prefix!r}")
    fields: dict[str, str] = {}
    for token in line[len(prefix) :].split():
        key, separator, value = token.partition("=")
        if not separator or not key or key in fields:
            raise ValueError(f"malformed or duplicate marker field: {token}")
        fields[key] = value
    return fields


def update_server_properties(path: Path, server_port: int) -> None:
    """Point a copied server at loopback with remote consoles off; refuse ambiguous duplicates."""
    replacements = {
        "online-mode": "true",
        "enable-query": "false",
        "enable-rcon": "false",
        "server-ip": "127.0.0.1",
        "server-port": str(server_port),
    }
    seen: set[str] = set()
    output: list[str] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        key = line.split("=", 1)[0]
        if line.startswith("#") or "=" not in line or key not in replacements:
            output.append(line)
            continue
        if key in seen:
            raise ValueError(f"duplicate server.properties key: {key}")
        seen.add(key)
        output.append(f"{key}={replacements[key]}")
    output.extend(f"{key}={value}" for key, value in replacements.items() if key not in seen)
    path.write_text("\n".join(output) + "\n", encoding="utf-8")


def copy_server_fixture(source: Path, destination: Path, marker: tuple[str, str], frontend_jar: Path) -> Path:
    """Copy an installed Fabric server into a new marked directory; return its `mods`."""
    missing = [name for name in FIXTURE_INPUTS if not (source / name).exists()]
    if missing:
        raise ValueError(f"installed Fabric source is missing required inputs: {missing}")
    destination.mkdir(parents=True)
    name, content = marker
    try:
        (destination / name).write_text(content, encoding="ascii")
    except BaseException:
        # Without its marker the directory could never be cleaned up safely.
        shutil.rmtree(destination)
        raise
    for entry in FIXTURE_INPUTS:
        if (source / entry).is_dir():
            shutil.copytree(source / entry, destination / entry)
        else:
            shutil.copy2(source / entry, destination / entry)
    mods = destination / "mods"
    for stale in mods.glob("rs-fabric-frontend-*.jar"):
        stale.unlink()
    shutil.copy2(frontend_jar, mods / frontend_jar.name)
    return mods


def write_new_json(path: Path, report: object, maximum_bytes: int) -> None:
    """Durably create a report that must not already exist, bounded in size."""
    payload = (json.dumps(report, indent=2) + "\n").encode("utf-8")
    if len(payload) > maximum_bytes:
        raise RuntimeError(f"evidence report exceeded its {maximum_bytes}-byte bound: {path}")
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_NOFOLLOW", 0)
    descriptor = os.open(path, flags, 0o600)
    try:
        with os.fdopen(descriptor, "wb") as output:
            output.write(payload)
            output.flush()
            os.fsync(output.fileno())
    except BaseException:
        path.unlink(missing_ok=True)
        raise


def add_server_arguments(parser: argparse.ArgumentParser) -> None:
    """The inputs of every run against a copied server template."""
    for name in ("--runtime", "--server-template", "--artifact-directory", "--java-home", "--evidence-directory"):
        parser.add_argument(name, type=Path, required=True)

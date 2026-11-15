"""Durably register separately-sessioned subprocess groups for their supervisor."""

import os
from pathlib import Path
import signal
import stat
import subprocess
import time

MAX_PROCESS_GROUPS = 16
MAX_MANIFEST_BYTES = 1024


def process_group_members(process_group_id):
    """Return live members of a process group from the host process table."""
    process_group_id = int(process_group_id)
    if process_group_id <= 1:
        raise ValueError("refusing to inspect an invalid process-group ID")
    members = []
    for entry in Path("/proc").iterdir():
        if not entry.name.isdecimal():
            continue
        try:
            stat_text = (entry / "stat").read_text(encoding="ascii")
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        command_end = stat_text.rfind(")")
        if command_end < 0:
            continue
        fields = stat_text[command_end + 2 :].split()
        if len(fields) < 3:
            continue
        try:
            group_id = int(fields[2])
        except ValueError:
            continue
        if group_id == process_group_id and fields[0] not in ("Z", "X"):
            members.append(int(entry.name))
    return members


def stop_process_group(process, *, timeout=10):
    """Terminate and reap a subprocess session, including children after leader exit."""
    if process is None or isinstance(process.pid, bool) or process.pid <= 1:
        raise ValueError("process must identify a separately-sessioned child")
    if isinstance(timeout, bool) or not isinstance(timeout, (int, float)) or timeout <= 0:
        raise ValueError("process-group cleanup timeout must be positive")
    process_group_id = process.pid
    if process_group_members(process_group_id):
        try:
            os.killpg(process_group_id, signal.SIGTERM)
        except ProcessLookupError:
            pass
    try:
        process.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        pass

    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline and process_group_members(process_group_id):
        time.sleep(0.05)
    if process_group_members(process_group_id):
        try:
            os.killpg(process_group_id, signal.SIGKILL)
        except ProcessLookupError:
            pass
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline and process_group_members(process_group_id):
            time.sleep(0.05)
    remaining = process_group_members(process_group_id)
    if remaining:
        raise TimeoutError(
            f"process group {process_group_id} remains active: {remaining}"
        )
    process.wait(timeout=timeout)


def block_termination_signals():
    """Block SIGINT/SIGTERM for the duration of a critical section."""
    signal.pthread_sigmask(signal.SIG_BLOCK, {signal.SIGINT, signal.SIGTERM})


class deferred_termination_signals:
    """Block termination signals over a critical section.

    Cleanup can opt to defer an interrupt that lands before the mask is acquired,
    so the critical cleanup body still runs before that interrupt is replayed.
    """

    def __init__(self, *, defer_entry_interrupts=False):
        self.defer_entry_interrupts = defer_entry_interrupts
        self.entry_interrupt = None

    def __enter__(self):
        previous_mask = None
        while True:
            try:
                if previous_mask is None:
                    # Query without changing the mask first. CPython can apply
                    # SIG_BLOCK and then raise KeyboardInterrupt before returning
                    # the old mask, so that syscall's return value is not safe to
                    # use as the only copy of the caller's mask.
                    previous_mask = signal.pthread_sigmask(signal.SIG_BLOCK, set())
                self.previous_mask = previous_mask
                block_termination_signals()
                break
            except KeyboardInterrupt as interrupt:
                if not self.defer_entry_interrupts:
                    if previous_mask is not None:
                        signal.pthread_sigmask(signal.SIG_SETMASK, previous_mask)
                    raise
                if self.entry_interrupt is None:
                    self.entry_interrupt = interrupt
        return self

    def __exit__(self, _exception_type, _exception, _traceback):
        signal.pthread_sigmask(signal.SIG_SETMASK, self.previous_mask)
        if self.entry_interrupt is not None:
            raise self.entry_interrupt
        return False

    def restore_child_mask(self):
        """Keep spawned tools responsive to termination after the guarded fork."""
        signal.pthread_sigmask(signal.SIG_SETMASK, self.previous_mask)


def process_group_start_ticks(process_group_id):
    """Read the process start identity for a fresh-session group leader."""
    process_group_id = int(process_group_id)
    try:
        stat_text = Path(f"/proc/{process_group_id}/stat").read_text(encoding="ascii")
    except (FileNotFoundError, ProcessLookupError, PermissionError) as error:
        raise RuntimeError(
            f"cannot identify process-group leader {process_group_id} in /proc"
        ) from error
    command_end = stat_text.rfind(")")
    if command_end < 0:
        raise RuntimeError(
            f"invalid /proc stat entry for process-group leader {process_group_id}"
        )
    fields = stat_text[command_end + 2 :].split()
    if len(fields) < 20:
        raise RuntimeError(f"short /proc stat entry for process-group leader {process_group_id}")
    try:
        process_group = int(fields[2])
        session_id = int(fields[3])
        start_ticks = int(fields[19])
    except ValueError as error:
        raise RuntimeError(
            f"invalid /proc identity for process-group leader {process_group_id}"
        ) from error
    if process_group != process_group_id or session_id != process_group_id:
        raise RuntimeError(
            f"process {process_group_id} is not the leader of its own isolated session"
        )
    return start_ticks


def append_process_group(manifest_path, process_group_id, start_ticks):
    """Append and sync one isolated process-group ID to a run-local manifest."""
    process_group_id = int(process_group_id)
    start_ticks = int(start_ticks)
    if process_group_id <= 1:
        raise ValueError(f"refusing to register invalid process-group ID {process_group_id}")
    if start_ticks <= 0:
        raise ValueError(f"refusing to register invalid process start time {start_ticks}")
    path = Path(manifest_path)
    if path.exists() and len(read_process_group_entries(path)) >= MAX_PROCESS_GROUPS:
        raise ValueError(f"process-group manifest exceeds {MAX_PROCESS_GROUPS} entries: {path}")
    flags = os.O_WRONLY | os.O_APPEND | os.O_CREAT
    flags |= (
        getattr(os, "O_CLOEXEC", 0)
        | getattr(os, "O_NOFOLLOW", 0)
        | getattr(os, "O_NONBLOCK", 0)
    )
    descriptor = os.open(path, flags, 0o600)
    try:
        metadata = os.fstat(descriptor)
        if not stat.S_ISREG(metadata.st_mode) or metadata.st_size > MAX_MANIFEST_BYTES:
            raise ValueError(f"process-group manifest is not a bounded regular file: {path}")
        remaining = memoryview(f"{process_group_id} {start_ticks}\n".encode("ascii"))
        while remaining:
            written = os.write(descriptor, remaining)
            if written <= 0:
                raise OSError("short write while registering a process group")
            remaining = remaining[written:]
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def spawn_registered_process_group(command, manifest_path, **popen_arguments):
    """Start a fresh session and durably register its PGID before signals resume."""
    if popen_arguments.pop("start_new_session", True) is not True:
        raise ValueError("registered subprocesses must start in a new session")
    if "preexec_fn" in popen_arguments:
        raise ValueError("registered subprocesses reserve preexec_fn for signal-mask restoration")
    with deferred_termination_signals() as signal_guard:
        process = subprocess.Popen(
            command,
            start_new_session=True,
            preexec_fn=signal_guard.restore_child_mask,
            **popen_arguments,
        )
        try:
            start_ticks = process_group_start_ticks(process.pid)
            append_process_group(manifest_path, process.pid, start_ticks)
        except BaseException:
            # The process may already have created descendants in its session.
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            process.wait()
            raise
    return process


def read_process_group_entries(manifest_path):
    """Read unique, validated (PGID, leader start time) entries from the manifest."""
    path = Path(manifest_path)
    flags = os.O_RDONLY | getattr(os, "O_CLOEXEC", 0)
    flags |= getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    try:
        descriptor = os.open(path, flags)
    except FileNotFoundError:
        return []
    try:
        metadata = os.fstat(descriptor)
        if not stat.S_ISREG(metadata.st_mode) or metadata.st_size > MAX_MANIFEST_BYTES:
            raise ValueError(f"process-group manifest is not a bounded regular file: {path}")
        chunks = []
        bytes_read = 0
        while True:
            block = os.read(descriptor, min(256, MAX_MANIFEST_BYTES + 1 - bytes_read))
            if not block:
                break
            chunks.append(block)
            bytes_read += len(block)
            if bytes_read > MAX_MANIFEST_BYTES:
                raise ValueError(f"process-group manifest is too large: {path}")
        contents = b"".join(chunks).decode("ascii")
    finally:
        os.close(descriptor)
    groups = []
    seen = {}
    for line_number, line in enumerate(contents.splitlines(), start=1):
        try:
            fields = line.split()
            if len(fields) != 2:
                raise ValueError("expected a PGID and process start time")
            process_group_id = int(fields[0])
            start_ticks = int(fields[1])
        except ValueError as error:
            raise ValueError(
                f"invalid process-group manifest entry at {path}:{line_number}"
            ) from error
        if process_group_id <= 1:
            raise ValueError(
                f"invalid process-group ID at {path}:{line_number}: {process_group_id}"
            )
        if start_ticks <= 0:
            raise ValueError(
                f"invalid process start time at {path}:{line_number}: {start_ticks}"
            )
        if process_group_id in seen and seen[process_group_id] != start_ticks:
            raise ValueError(
                f"conflicting process-group identity at {path}:{line_number}: {process_group_id}"
            )
        if process_group_id not in seen:
            groups.append((process_group_id, start_ticks))
            seen[process_group_id] = start_ticks
        if len(groups) > MAX_PROCESS_GROUPS:
            raise ValueError(f"process-group manifest exceeds {MAX_PROCESS_GROUPS} entries: {path}")
    return groups


def read_process_groups(manifest_path):
    return [
        process_group_id
        for process_group_id, _start_ticks in read_process_group_entries(manifest_path)
    ]

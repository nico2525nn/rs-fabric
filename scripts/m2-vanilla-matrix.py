#!/usr/bin/env python3
"""Run the same seed-0 Protocol 763 probe against Java and Rust candidates."""

import argparse
from contextlib import contextmanager, redirect_stdout
from datetime import datetime, timezone
import fcntl
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import platform
import re
import shutil
import signal
import socket
import subprocess
import sys
import time
import uuid


ROOT = Path(__file__).resolve().parents[1]
SCRIPT_DIRECTORY = ROOT / "scripts"
if str(SCRIPT_DIRECTORY) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIRECTORY))
from process_group_registry import (
    deferred_termination_signals,
    process_group_start_ticks,
    read_process_group_entries,
    read_process_groups,
    spawn_registered_process_group,
)
from protocol763_invalid_packet_probes import run_invalid_packet_probes

PROBE_PATH = ROOT / "scripts" / "phase1-smoke.py"
JAVA_RUNNER = ROOT / "scripts" / "m1-full-java-smoke.py"
REAL_CLIENT_RUNNER = ROOT / "scripts" / "m2-real-client-smoke.py"
HEADLESS_REAL_CLIENT_RUNNER = ROOT / "scripts" / "m2-headless-official-client.py"
PROBE_TIMEOUT_SECONDS = 25.0
JAVA_SERVER_TIMEOUT_SECONDS = 1800
JAVA_RUNNER_TIMEOUT_SECONDS = JAVA_SERVER_TIMEOUT_SECONDS + 120
RUST_SERVER_TIMEOUT_SECONDS = 60
RUST_STOP_TIMEOUT_SECONDS = 45
WORLD_SEED = 0
RUN_COUNT = 3
M2_RUN_DIRECTORY_PREFIX = "m2-run-"
M2_RUN_ACTIVE_LOCK = ".active.lock"
M2_RUN_RETENTION_LOCK = ".m2-run-retention.lock"
MAX_M2_RUN_DIRECTORIES = 8
JAVA_VERSION_LINE = re.compile(r'^(?:openjdk|java)\s+version\s+"[^"]+"', re.IGNORECASE)


def load_probe():
    spec = importlib.util.spec_from_file_location("phase1_protocol_smoke", PROBE_PATH)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load shared Protocol 763 probe from {PROBE_PATH}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


probe = load_probe()


def sha256_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def java_runtime_version(java_binary):
    result = subprocess.run(
        [str(java_binary), "-version"],
        check=True,
        capture_output=True,
        text=True,
    )
    output = "\n".join(part for part in (result.stderr, result.stdout) if part)
    for line in output.splitlines():
        line = line.strip()
        if JAVA_VERSION_LINE.match(line):
            return line
    raise RuntimeError(
        f"java -version did not report a recognizable runtime version for {java_binary}: {output.strip()!r}"
    )


def read_java_world_seed(level_dat_path):
    script_directory = ROOT / "scripts"
    if str(script_directory) not in sys.path:
        sys.path.insert(0, str(script_directory))
    path = script_directory / "phase4-smoke.py"
    spec = importlib.util.spec_from_file_location("phase4_smoke_for_m2", path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load bounded Minecraft NBT reader from {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    data = module.read_compressed_nbt(level_dat_path)
    try:
        seed = data["Data"]["WorldGenSettings"]["seed"]
    except (KeyError, TypeError) as error:
        raise RuntimeError(f"Java level.dat has no saved WorldGenSettings.seed: {level_dat_path}") from error
    if seed != WORLD_SEED:
        raise RuntimeError(
            f"Java level.dat seed {seed} does not match configured M2 seed {WORLD_SEED}: {level_dat_path}"
        )
    return seed


def free_loopback_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def assert_persistent_directory(path, label):
    resolved = path.resolve()
    if resolved == Path("/tmp") or Path("/tmp") in resolved.parents:
        raise RuntimeError(f"{label} must stay on persistent storage, not /tmp: {resolved}")
    resolved.mkdir(parents=True, exist_ok=True)
    return resolved


def list_m2_run_directories(report_root):
    run_directories = []
    for path in report_root.iterdir():
        suffix = path.name.removeprefix(M2_RUN_DIRECTORY_PREFIX)
        if (
            not path.name.startswith(M2_RUN_DIRECTORY_PREFIX)
            or len(suffix) != 12
            or any(character not in "0123456789abcdef" for character in suffix)
            or path.is_symlink()
            or not path.is_dir()
        ):
            continue
        run_directories.append(path)
    return sorted(run_directories, key=lambda path: path.stat().st_mtime_ns)


def acquire_m2_run_lock(run_directory):
    lock = (run_directory / M2_RUN_ACTIVE_LOCK).open("a+")
    try:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        lock.close()
        return None
    return lock


def create_m2_run_directory(report_root):
    """Reserve one of a bounded number of evidence directories.

    A per-run flock protects evidence while a matrix is active. A separate
    root flock serializes allocation and pruning across concurrent invocations.
    Stale evidence is removed only after its run lock can be acquired.
    """
    report_root = report_root.resolve(strict=True)
    retention_lock_path = report_root / M2_RUN_RETENTION_LOCK
    with retention_lock_path.open("a+") as retention_lock:
        fcntl.flock(retention_lock.fileno(), fcntl.LOCK_EX)
        run_directories = list_m2_run_directories(report_root)
        while len(run_directories) >= MAX_M2_RUN_DIRECTORIES:
            removed = False
            for stale_directory in run_directories:
                active_lock = acquire_m2_run_lock(stale_directory)
                if active_lock is None:
                    continue
                try:
                    shutil.rmtree(stale_directory)
                finally:
                    active_lock.close()
                run_directories.remove(stale_directory)
                removed = True
                break
            if not removed:
                raise RuntimeError(
                    f"cannot allocate an M2 evidence directory: all "
                    f"{MAX_M2_RUN_DIRECTORIES} retained run directories are active"
                )

        run_directory = report_root / f"{M2_RUN_DIRECTORY_PREFIX}{uuid.uuid4().hex[:12]}"
        run_directory.mkdir(parents=False, exist_ok=False)
        active_lock = acquire_m2_run_lock(run_directory)
        if active_lock is None:
            shutil.rmtree(run_directory)
            raise RuntimeError(f"could not reserve the new M2 evidence directory: {run_directory}")
        return run_directory, active_lock


@contextmanager
def active_m2_run_directory(report_root):
    run_directory, active_lock = create_m2_run_directory(report_root)
    try:
        yield run_directory
    finally:
        active_lock.close()


def source_identity():
    result = subprocess.run(
        ["git", "rev-parse", "HEAD"],
        cwd=ROOT,
        check=True,
        capture_output=True,
        text=True,
    )
    dirty = subprocess.run(
        ["git", "diff", "--quiet", "HEAD", "--"],
        cwd=ROOT,
        check=False,
    ).returncode != 0
    untracked = subprocess.run(
        ["git", "ls-files", "--others", "--exclude-standard"],
        cwd=ROOT,
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip()
    tracked_delta = subprocess.run(
        ["git", "diff", "--binary", "HEAD", "--"],
        cwd=ROOT,
        check=True,
        capture_output=True,
    ).stdout
    delta_digest = hashlib.sha256()
    delta_digest.update(tracked_delta)
    untracked_files = []
    for relative_path in sorted(filter(None, untracked.splitlines())):
        path = ROOT / relative_path
        file_digest = sha256_file(path)
        untracked_files.append({"path": relative_path, "sha256": file_digest})
        delta_digest.update(relative_path.encode("utf-8"))
        delta_digest.update(b"\x00")
        delta_digest.update(bytes.fromhex(file_digest))
    return {
        "commit": result.stdout.strip(),
        "workingTreeDirty": dirty or bool(untracked),
        "trackedDeltaSha256": hashlib.sha256(tracked_delta).hexdigest(),
        "untrackedFiles": untracked_files,
        "changeSetSha256": delta_digest.hexdigest(),
    }


def wait_for_listener(process, log_path, port, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(
                f"Rust candidate exited before binding port {port}; inspect {log_path}"
            )
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.25):
                return
        except OSError:
            time.sleep(0.1)
    raise TimeoutError(f"Rust candidate did not bind loopback port {port}; inspect {log_path}")


def stop_rust_server(process, log_path):
    requested_signal = None
    if process.poll() is None:
        requested_signal = signal.SIGINT
        try:
            os.killpg(process.pid, requested_signal)
        except ProcessLookupError:
            pass
    try:
        result = process.wait(timeout=RUST_STOP_TIMEOUT_SECONDS)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        try:
            result = process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            process.wait(timeout=5)
            raise TimeoutError(f"Rust candidate ignored SIGINT and SIGTERM; inspect {log_path}")
    if result == 0:
        return {"requestedSignal": "SIGINT" if requested_signal else None, "exitCode": 0}
    if requested_signal is not None and result == -requested_signal:
        return {
            "requestedSignal": "SIGINT",
            "exitCode": result,
            "intentionalSignalExit": True,
        }
    if result != 0:
        raise RuntimeError(f"Rust candidate exited with status {result}; inspect {log_path}")


def process_group_members(process_group_id):
    """Return live Linux processes that still belong to the isolated runner group."""
    members = []
    for entry in Path("/proc").iterdir():
        if not entry.name.isdecimal():
            continue
        try:
            stat = (entry / "stat").read_text(encoding="ascii")
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        command_end = stat.rfind(")")
        if command_end < 0:
            continue
        fields = stat[command_end + 2 :].split()
        if len(fields) < 3:
            continue
        state = fields[0]
        try:
            group_id = int(fields[2])
        except ValueError:
            continue
        if group_id == process_group_id and state not in ("Z", "X"):
            members.append(int(entry.name))
    return members


def process_session_id(process_id):
    try:
        stat = Path(f"/proc/{process_id}/stat").read_text(encoding="ascii")
    except (FileNotFoundError, ProcessLookupError, PermissionError):
        return None
    command_end = stat.rfind(")")
    if command_end < 0:
        return None
    fields = stat[command_end + 2 :].split()
    if len(fields) < 4:
        return None
    try:
        return int(fields[3])
    except ValueError:
        return None


def wait_for_process_group_exit(process_group_id, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if not process_group_members(process_group_id):
            return True
        time.sleep(0.05)
    return not process_group_members(process_group_id)


def terminate_process_group(process_group_id, *, grace_seconds=5):
    members = process_group_members(process_group_id)
    if not members:
        return {"terminated": False, "remainingPids": []}
    try:
        os.killpg(process_group_id, signal.SIGTERM)
    except ProcessLookupError:
        return {"terminated": True, "remainingPids": []}
    if not wait_for_process_group_exit(process_group_id, grace_seconds):
        try:
            os.killpg(process_group_id, signal.SIGKILL)
        except ProcessLookupError:
            pass
        if not wait_for_process_group_exit(process_group_id, grace_seconds):
            remaining = process_group_members(process_group_id)
            raise TimeoutError(
                f"runner process group {process_group_id} remains active after SIGKILL: {remaining}"
            )
    return {"terminated": True, "remainingPids": []}


def active_registered_process_groups(manifest_path):
    if manifest_path is None:
        return []
    active_groups = []
    for process_group_id, expected_start_ticks in read_process_group_entries(manifest_path):
        members = process_group_members(process_group_id)
        if not members:
            continue
        try:
            current_start_ticks = process_group_start_ticks(process_group_id)
        except RuntimeError:
            # A dead/reused leader PID can coexist with descendants from the
            # original session. Only those same-session members are ours.
            if any(process_session_id(member) == process_group_id for member in members):
                active_groups.append(process_group_id)
        else:
            if current_start_ticks == expected_start_ticks:
                active_groups.append(process_group_id)
    return active_groups


def terminate_registered_process_groups(manifest_path, *, grace_seconds=2):
    """Stop every still-live isolated group recorded by a nested runner."""
    active_groups = active_registered_process_groups(manifest_path)
    failures = []
    for process_group_id in reversed(active_groups):
        try:
            terminate_process_group(process_group_id, grace_seconds=grace_seconds)
        except Exception as error:
            failures.append(f"{process_group_id}: {type(error).__name__}: {error}")
    if failures:
        raise RuntimeError(
            "failed to terminate registered process groups: " + "; ".join(failures)
        )
    return active_groups


def stop_grouped_process(process, cleanup_timeout, nested_group_manifest=None):
    """Give a wrapper time to clean up, then reap its and its nested groups."""
    cleanup_errors = []

    def attempt_cleanup(description, action):
        try:
            return action()
        except Exception as error:
            cleanup_errors.append(f"{description}: {type(error).__name__}: {error}")
            return None

    def cleanup_nested_groups():
        return terminate_registered_process_groups(nested_group_manifest, grace_seconds=2)

    def cleanup_wrapper_group():
        return terminate_process_group(process.pid, grace_seconds=2)

    def reap_wrapper():
        try:
            process.wait(timeout=10)
            return
        except subprocess.TimeoutExpired:
            pass
        except Exception as error:
            cleanup_errors.append(f"wait for wrapper: {type(error).__name__}: {error}")

        try:
            process.kill()
        except ProcessLookupError:
            pass
        except Exception as error:
            cleanup_errors.append(f"kill wrapper: {type(error).__name__}: {error}")
        try:
            process.wait(timeout=10)
        except Exception as error:
            cleanup_errors.append(f"reap wrapper after kill: {type(error).__name__}: {error}")

    verification_errors = []
    verification_complete = False
    deferred_interrupt = None
    cleanup_failure = None
    try:
        with deferred_termination_signals(defer_entry_interrupts=True):
            try:
                wrapper_status = process.poll()
            except Exception as error:
                cleanup_errors.append(f"poll wrapper: {type(error).__name__}: {error}")
                wrapper_status = None
            if wrapper_status is None:
                try:
                    process.send_signal(signal.SIGINT)
                except ProcessLookupError:
                    pass
                except Exception as error:
                    cleanup_errors.append(f"send SIGINT to wrapper: {type(error).__name__}: {error}")
            try:
                process.wait(timeout=cleanup_timeout)
            except subprocess.TimeoutExpired:
                pass
            except Exception as error:
                cleanup_errors.append(f"initial wait for wrapper: {type(error).__name__}: {error}")

            # Try every nested group before stopping the wrapper. A failed group
            # must not prevent wrapper termination or reaping.
            attempt_cleanup("nested groups before wrapper stop", cleanup_nested_groups)
            attempt_cleanup("wrapper process group", cleanup_wrapper_group)
            reap_wrapper()

            # Once the wrapper is reaped, no new registrations can race this final
            # sweep. Retry both scopes because an earlier group may have been stuck.
            attempt_cleanup("wrapper process group retry", cleanup_wrapper_group)
            attempt_cleanup("nested groups after wrapper reap", cleanup_nested_groups)

            residual_groups = attempt_cleanup(
                "verify nested process groups",
                lambda: active_registered_process_groups(nested_group_manifest),
            )
            if residual_groups is None and nested_group_manifest is not None:
                verification_errors.append("could not verify nested process groups")
            if residual_groups:
                verification_errors.append(f"nested process groups remain active: {residual_groups}")
            wrapper_residuals = attempt_cleanup(
                "verify wrapper process group",
                lambda: process_group_members(process.pid),
            )
            if wrapper_residuals:
                verification_errors.append(f"wrapper process group remains active: {wrapper_residuals}")
            elif wrapper_residuals is None:
                verification_errors.append("could not verify wrapper process group")
            try:
                final_status = process.poll()
            except Exception as error:
                verification_errors.append(
                    f"cannot verify wrapper process {process.pid}: {type(error).__name__}: {error}"
                )
                final_status = "unknown"
            if final_status is None:
                verification_errors.append(f"wrapper process {process.pid} remains unreaped")
            verification_complete = True
            if verification_errors:
                details = cleanup_errors + verification_errors
                cleanup_failure = RuntimeError(
                    "grouped process cleanup incomplete: " + "; ".join(details)
                )
                # A pending SIGINT and SIGTERM are distinct standard signals and
                # can both be delivered as the prior mask is restored. Flush the
                # full diagnosis while both are still blocked so a later handler
                # exception cannot hide the cleanup failure.
                sys.stderr.write(f"{cleanup_failure}\n")
                sys.stderr.flush()
    except KeyboardInterrupt as interrupt:
        # Unmasking can deliver a termination signal from __exit__. Preserve the
        # residual-cleanup diagnosis first, then replay the interrupt if cleanup
        # actually completed.
        deferred_interrupt = interrupt

    if deferred_interrupt is not None and not verification_complete:
        verification_errors.append("cleanup verification was interrupted by a termination signal")

    if verification_errors:
        if cleanup_failure is None:
            details = cleanup_errors + verification_errors
            cleanup_failure = RuntimeError(
                "grouped process cleanup incomplete: " + "; ".join(details)
            )
            sys.stderr.write(f"{cleanup_failure}\n")
            sys.stderr.flush()
        if deferred_interrupt is not None:
            raise cleanup_failure from deferred_interrupt
        raise cleanup_failure
    if deferred_interrupt is not None:
        raise deferred_interrupt


def wait_for_grouped_process(
    process,
    timeout,
    cleanup_timeout,
    label,
    output_log,
    nested_group_manifest=None,
):
    try:
        return_code = process.wait(timeout=timeout)
    except subprocess.TimeoutExpired as error:
        stop_grouped_process(process, cleanup_timeout, nested_group_manifest)
        raise TimeoutError(
            f"{label} exceeded {timeout}s; its process group was stopped; inspect {output_log}"
        ) from error
    except BaseException as interrupted:
        try:
            stop_grouped_process(process, cleanup_timeout, nested_group_manifest)
        except KeyboardInterrupt:
            raise
        except BaseException as cleanup_error:
            raise RuntimeError(
                f"{label} cleanup failed after {type(interrupted).__name__}; "
                f"inspect {output_log}: {cleanup_error}"
            ) from cleanup_error
        raise
    orphaned_nested_groups = active_registered_process_groups(nested_group_manifest)
    if orphaned_nested_groups:
        terminate_registered_process_groups(nested_group_manifest, grace_seconds=2)
        raise RuntimeError(
            f"{label} exited while nested process groups remained; they were stopped: "
            f"{orphaned_nested_groups}; inspect {output_log}"
        )
    cleanup = terminate_process_group(process.pid, grace_seconds=5)
    if cleanup["terminated"]:
        raise RuntimeError(
            f"{label} exited while child processes remained; the process group was cleaned; "
            f"inspect {output_log}"
        )
    return return_code


def convert_sigterm_to_keyboard_interrupt(signum, _frame):
    raise KeyboardInterrupt(f"received {signal.Signals(signum).name}")


def wait_for_java_runner(process, output_log):
    return wait_for_grouped_process(
        process,
        JAVA_RUNNER_TIMEOUT_SECONDS,
        60,
        "Java baseline wrapper",
        output_log,
    )
    raise AssertionError("unreachable Rust stop classification")


def run_real_client_probe(port, report_directory, prism_root, prism_jdk17_home,
                          prism_instance, prism_app_id, temp_directory,
                          screenshot_tool):
    report_path = report_directory / "rust-real-client-report.json"
    wrapper_log = report_directory / "rust-real-client-wrapper.log"
    process_group_manifest = report_directory / "rust-real-client-process-groups.txt"
    with process_group_manifest.open("x", encoding="ascii"):
        pass
    command = [
        sys.executable,
        str(REAL_CLIENT_RUNNER),
        "--host",
        "127.0.0.1",
        "--port",
        str(port),
        "--prism-root",
        str(prism_root),
        "--prism-instance",
        prism_instance,
        "--prism-app-id",
        prism_app_id,
        "--jdk17-home",
        str(prism_jdk17_home),
        "--temp-directory",
        str(temp_directory),
        "--report",
        str(report_path),
        "--process-group-manifest",
        str(process_group_manifest),
        "--screenshot-tool",
        screenshot_tool,
    ]
    environment = os.environ.copy()
    environment["TMPDIR"] = str(temp_directory)
    environment["PYTHONPYCACHEPREFIX"] = str(temp_directory.parent / "pycache")
    with wrapper_log.open("w", encoding="utf-8") as output:
        process = subprocess.Popen(
            command,
            cwd=ROOT,
            env=environment,
            stdout=output,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        return_code = wait_for_grouped_process(
            process,
            600,
            30,
            "real Minecraft client harness",
            wrapper_log,
            process_group_manifest,
        )
    if not report_path.is_file():
        raise RuntimeError(
            f"real Minecraft client harness exited with {return_code} without a report; "
            f"inspect {wrapper_log}"
        )
    report = json.loads(report_path.read_text(encoding="utf-8"))
    report["wrapperExitCode"] = return_code
    report["wrapperLog"] = str(wrapper_log)
    return report


def run_headless_real_client_probe(port, report_directory, jdk17_home, temp_directory,
                                   cache_root, screenshot_tool,
                                   attempt_crosshair_block_break=False):
    if jdk17_home is None:
        raise ValueError("direct official Minecraft client mode requires the pinned Java 17 home")
    report_path = report_directory / "rust-real-client-report.json"
    wrapper_log = report_directory / "rust-real-client-wrapper.log"
    process_group_manifest = report_directory / "rust-real-client-process-groups.txt"
    official_cache = cache_root / "minecraft-1.20.1-official-client"
    command = [
        sys.executable,
        "-B",
        str(HEADLESS_REAL_CLIENT_RUNNER),
        "--host",
        "127.0.0.1",
        "--port",
        str(port),
        "--jdk17-home",
        str(jdk17_home),
        "--cache-root",
        str(official_cache),
        "--game-directory",
        str(report_directory / "official-minecraft-game"),
        "--native-directory",
        str(official_cache / "natives"),
        "--temp-directory",
        str(temp_directory),
        "--report",
        str(report_path),
        "--process-group-manifest",
        str(process_group_manifest),
        "--screenshot-tool",
        screenshot_tool,
    ]
    if attempt_crosshair_block_break:
        command.append("--attempt-crosshair-block-break")
    environment = os.environ.copy()
    for key in tuple(environment):
        if key.startswith("RS_FABRIC_"):
            environment.pop(key, None)
    environment["TMPDIR"] = str(temp_directory)
    environment["PYTHONPYCACHEPREFIX"] = str(temp_directory.parent / "pycache")
    with wrapper_log.open("w", encoding="utf-8") as output:
        process = subprocess.Popen(
            command,
            cwd=ROOT,
            env=environment,
            stdout=output,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        return_code = wait_for_grouped_process(
            process,
            900,
            30,
            "direct official Minecraft client harness",
            wrapper_log,
            process_group_manifest,
        )
    if not report_path.is_file():
        raise RuntimeError(
            f"direct official Minecraft client harness exited with {return_code} without a report; "
            f"inspect {wrapper_log}"
        )
    report = json.loads(report_path.read_text(encoding="utf-8"))
    report["wrapperExitCode"] = return_code
    report["wrapperLog"] = str(wrapper_log)
    return report


def run_rust_cycle(runtime, report_directory, temp_directory, cache_root, cycle,
                   prism_root, prism_jdk17_home, prism_instance, prism_app_id,
                   screenshot_tool, run_real_client=False,
                   run_headless_real_client=False,
                   headless_client_jdk17_home=None,
                   attempt_crosshair_block_break=False):
    port = free_loopback_port()
    log_path = report_directory / f"rust-cycle-{cycle}.log"
    probe_log_path = report_directory / f"rust-cycle-{cycle}-probe.log"
    run_directory = report_directory / f"rust-cycle-{cycle}-work"
    run_directory.mkdir(parents=True, exist_ok=False)

    environment = {
        key: value
        for key, value in os.environ.items()
        if not key.startswith("RS_FABRIC_")
    }
    environment.update(
        {
            "RS_FABRIC_BIND": f"127.0.0.1:{port}",
            "RS_FABRIC_OFFLINE_AUTH": "1",
            "RS_FABRIC_CACHE_ROOT": str(cache_root),
            "TMPDIR": str(temp_directory),
        }
    )
    with log_path.open("w", encoding="utf-8", buffering=1) as server_log:
        process = subprocess.Popen(
            [str(runtime)],
            cwd=run_directory,
            env=environment,
            stdout=server_log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        try:
            wait_for_listener(process, log_path, port, RUST_SERVER_TIMEOUT_SECONDS)
            captured = io.StringIO()
            with redirect_stdout(captured):
                status = probe.verify_status("127.0.0.1", port, PROBE_TIMEOUT_SECONDS)
                login = probe.verify_login_and_chunks(
                    "127.0.0.1", port, PROBE_TIMEOUT_SECONDS
                )
                fragmentation_probes = []
                for profile in probe.FRAGMENTATION_PROFILES:
                    fragmented_login = probe.verify_login_and_chunks(
                        "127.0.0.1",
                        port,
                        PROBE_TIMEOUT_SECONDS,
                        username=f"M2Frag{cycle}{len(fragmentation_probes)}",
                        fragmentation_profile=profile,
                    )
                    fragmentation_probes.append(
                        {"profile": profile, "login": fragmented_login}
                    )
                invalid_packet_probes = run_invalid_packet_probes(
                    probe, "127.0.0.1", port, PROBE_TIMEOUT_SECONDS, cycle=cycle
                )
                post_invalid_packet_health = {
                    "status": probe.verify_status(
                        "127.0.0.1", port, PROBE_TIMEOUT_SECONDS
                    ),
                    "login": probe.verify_login_and_chunks(
                        "127.0.0.1",
                        port,
                        PROBE_TIMEOUT_SECONDS,
                        username=f"M2Health{cycle}",
                    ),
                }
            probe_log_path.write_text(captured.getvalue(), encoding="utf-8")
            if cycle == 1 and run_real_client:
                real_client = run_real_client_probe(
                    port,
                    report_directory,
                    prism_root,
                    prism_jdk17_home,
                    prism_instance,
                    prism_app_id,
                    temp_directory,
                    screenshot_tool,
                )
            elif cycle == 1 and run_headless_real_client:
                real_client = run_headless_real_client_probe(
                    port,
                    report_directory,
                    headless_client_jdk17_home,
                    temp_directory,
                    cache_root,
                    screenshot_tool,
                    attempt_crosshair_block_break,
                )
            elif cycle == 1:
                real_client = {
                    "status": "SKIPPED_BY_REQUEST",
                    "launchAttempted": False,
                }
            else:
                real_client = None
        finally:
            stop = stop_rust_server(process, log_path)

    return {
        "cycle": cycle,
        "mode": "RUST_ONLY_candidate",
        "seed": WORLD_SEED,
        "seedSource": "Pumpkin 1.21.1 pinned generator hardcodes Seed(0)",
        "status": status,
        "login": login,
        "fragmentationProbes": fragmentation_probes,
        "invalidPacketProbes": invalid_packet_probes,
        "postInvalidPacketHealth": post_invalid_packet_health,
        "stop": stop,
        "realMinecraftClient": real_client,
        "serverLog": str(log_path),
        "probeLog": str(probe_log_path),
        "worldPersistence": "UNSUPPORTED by current candidate; process-local fixture only",
    }


def run_java_baseline(runtime, server_directory, artifacts, fabric_api, jdk17_home,
                      gradle_jdk_home, cache_root, temp_directory, report_directory):
    run_id = uuid.uuid4().hex[:12]
    world_name = f"m2-vanilla-seed0-{run_id}"
    report_path = report_directory / "java-baseline-report.json"
    probe_directory = report_directory / "java-protocol-probes"
    output_log = report_directory / "java-baseline-wrapper.log"
    command = [
        sys.executable,
        str(JAVA_RUNNER),
        "--runtime",
        str(runtime),
        "--server-directory",
        str(server_directory),
        "--runtime-artifacts",
        str(artifacts),
        "--fabric-api-jar",
        str(fabric_api),
        "--jdk17-home",
        str(jdk17_home),
        "--temp-directory",
        str(temp_directory),
        "--report",
        str(report_path),
        "--world-name",
        world_name,
        "--world-seed",
        str(WORLD_SEED),
        "--phase1-probe-timeout",
        str(PROBE_TIMEOUT_SECONDS),
        "--phase1-probe-report-directory",
        str(probe_directory),
        "--phase1-fragmentation-probes",
        "--phase1-invalid-packet-probes",
    ]
    environment = os.environ.copy()
    environment["TMPDIR"] = str(temp_directory)
    environment["RS_FABRIC_RUNTIME_ARTIFACTS_DIR"] = str(artifacts)
    environment["RS_FABRIC_JDK17_HOME"] = str(jdk17_home)
    environment["RS_FABRIC_GRADLE_JDK_HOME"] = str(gradle_jdk_home)
    environment["RS_FABRIC_CACHE_ROOT"] = str(cache_root)
    with output_log.open("w", encoding="utf-8") as output:
        process = subprocess.Popen(
            command,
            cwd=ROOT,
            env=environment,
            stdout=output,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        return_code = wait_for_java_runner(process, output_log)
    if return_code != 0:
        raise RuntimeError(f"Java baseline failed with {return_code}; inspect {output_log}")
    report = json.loads(report_path.read_text(encoding="utf-8"))
    cycles = report.get("phase1ProtocolProbeCycles")
    if report.get("worldSeed") != str(WORLD_SEED) or len(cycles or []) != RUN_COUNT:
        raise RuntimeError(f"Java baseline report lacks the fixed-seed three-cycle probe: {report_path}")
    world_root = server_directory / world_name
    level_dat_path = world_root / "level.dat"
    if not level_dat_path.is_file():
        raise RuntimeError(f"Java baseline did not persist level.dat: {level_dat_path}")
    saved_seed = read_java_world_seed(level_dat_path)
    return {
        "worldName": world_name,
        "worldSeed": WORLD_SEED,
        "worldSeedSource": "new isolated server.properties level-seed=0 world",
        "savedWorldGenSeed": saved_seed,
        "levelDat": {"path": str(level_dat_path), "sha256": sha256_file(level_dat_path)},
        "serverReport": str(report_path),
        "wrapperLog": str(output_log),
        "cycles": cycles,
        "modHashes": report["mods"],
        "serverBundleSha256": report["serverBundleSha256"],
    }


def login_passed(login):
    return (
        login.get("loginSuccessPackets", 0) > 0
        and login.get("gameJoinPackets", 0) > 0
        and login.get("setCompressionPackets", 0) > 0
        and login.get("compressedPackets", 0) > 0
        and login.get("keepAliveResponses", 0) > 0
        and login.get("chunkDataPackets", 0) > 0
        and login.get("clientInformationSent") is True
        and login.get("spawnChunk") in login.get("uniqueChunkCoordinates", [])
    )


def fragmentation_probe_passed(probe):
    profile = probe.get("profile")
    login = probe.get("login", {})
    writes = login.get("clientWriteFragmentation", {})
    sizes_by_frame = writes.get("writeSizesByFrame", [])
    frame_bytes = writes.get("frameBytes", [])
    if (
        profile not in ("one-byte", "uneven")
        or not login_passed(login)
        or writes.get("strategy") != "application_write_fragmentation"
        or writes.get("profile") != profile
        or writes.get("tcpNoDelay") is not True
        or writes.get("requestedInterWriteDelayMs") != 1
        or writes.get("frameCount") != 2
        or len(frame_bytes) != 2
        or len(sizes_by_frame) != 2
        or writes.get("writeCount") != sum(map(len, sizes_by_frame))
        or writes.get("bytesSent") != sum(frame_bytes)
        or any(sum(sizes) != frame_size for sizes, frame_size in zip(sizes_by_frame, frame_bytes))
        or any(not sizes for sizes in sizes_by_frame)
        or writes.get("wireSegmentBoundariesObserved") is not False
    ):
        return False
    if profile == "one-byte":
        return all(
            len(sizes) == frame_size and all(size == 1 for size in sizes)
            for sizes, frame_size in zip(sizes_by_frame, frame_bytes)
        )
    return all(len(sizes) > 1 and len(set(sizes)) > 1 for sizes in sizes_by_frame)


def fragmentation_cycle_passed(probe_cycle):
    probes = probe_cycle.get("fragmentationProbes", [])
    return (
        {probe.get("profile") for probe in probes} == {"one-byte", "uneven"}
        and len(probes) == 2
        and all(fragmentation_probe_passed(probe) for probe in probes)
    )


def invalid_packet_case_passed(case, expected_name, *, expect_closed=True, timeout_seconds=None):
    if not isinstance(case, dict):
        return False
    has_input_identity = (
        case.get("name") == expected_name
        and isinstance(case.get("inputBytes"), int)
        and case["inputBytes"] > 0
        and isinstance(case.get("inputSha256"), str)
        and re.fullmatch(r"[0-9a-f]{64}", case["inputSha256"]) is not None
    )
    if not has_input_identity:
        return False
    if expect_closed:
        return (
            case.get("serverClosedConnection") is True
            and case.get("closeSignal") in ("eof", "reset")
        )
    observation_seconds = case.get("observationSeconds")
    return (
        case.get("serverClosedConnection") is False
        and case.get("closeSignal") == "timeout"
        and isinstance(timeout_seconds, (int, float))
        and isinstance(observation_seconds, (int, float))
        and isinstance(case.get("responseBytesObserved"), int)
        and case["responseBytesObserved"] >= 0
        and timeout_seconds >= 1.0
        and observation_seconds >= timeout_seconds - 0.05
    )


def invalid_packet_cycle_passed(probe_cycle, *, candidate="rust"):
    if candidate not in ("java", "rust"):
        return False
    result = probe_cycle.get("invalidPacketProbes") or {}
    cases = result.get("cases") or []
    expected_names = (
        "overlong-frame-length-varint",
        "truncated-frame-after-finite-length",
        "unknown-login-packet-id-3-before-login-start",
        "compressed-packet-uncompressed-length-mismatch",
    )
    health = probe_cycle.get("postInvalidPacketHealth") or {}
    health_status = health.get("status") or {}
    expected_compression_close = candidate == "rust"
    compression_timeout = result.get("compressionMismatchObservationSeconds")
    return (
        result.get("protocol") == 763
        and result.get("allOutcomesObserved") is True
        and len(cases) == len(expected_names)
        and all(
            invalid_packet_case_passed(case, expected_name)
            for case, expected_name in zip(cases[:3], expected_names[:3])
        )
        and invalid_packet_case_passed(
            cases[3],
            expected_names[3],
            expect_closed=expected_compression_close,
            timeout_seconds=compression_timeout,
        )
        and health_status.get("version", {}).get("protocol") == 763
        and login_passed(health.get("login", {}))
    )


def probe_passed(probe_cycle):
    status = probe_cycle.get("status", {})
    login = probe_cycle.get("login", {})
    return (
        status.get("version", {}).get("name") == "1.20.1"
        and status.get("version", {}).get("protocol") == 763
        and login_passed(login)
        and fragmentation_cycle_passed(probe_cycle)
    )


def compare_protocol_probes(java_cycles, rust_cycles):
    java_pass = len(java_cycles) == RUN_COUNT and all(probe_passed(cycle) for cycle in java_cycles)
    rust_pass = len(rust_cycles) == RUN_COUNT and all(probe_passed(cycle) for cycle in rust_cycles)
    java_fragmentation_pass = len(java_cycles) == RUN_COUNT and all(
        fragmentation_cycle_passed(cycle) for cycle in java_cycles
    )
    rust_fragmentation_pass = len(rust_cycles) == RUN_COUNT and all(
        fragmentation_cycle_passed(cycle) for cycle in rust_cycles
    )
    java_invalid_packet_pass = len(java_cycles) == RUN_COUNT and all(
        invalid_packet_cycle_passed(cycle, candidate="java") for cycle in java_cycles
    )
    rust_invalid_packet_pass = len(rust_cycles) == RUN_COUNT and all(
        invalid_packet_cycle_passed(cycle, candidate="rust") for cycle in rust_cycles
    )
    java_protocols = {cycle.get("status", {}).get("version", {}).get("protocol") for cycle in java_cycles}
    rust_protocols = {cycle.get("status", {}).get("version", {}).get("protocol") for cycle in rust_cycles}
    same_protocol = java_protocols == {763} and rust_protocols == {763}
    return {
        "javaProbeStatus": "PASS_JAVA" if java_pass else "UNPROVEN",
        "rustProbeStatus": "PASS_NATIVE" if rust_pass else "UNPROVEN",
        "fragmentationProfiles": ["one-byte", "uneven"],
        "javaFragmentationProbeStatus": "PASS_JAVA" if java_fragmentation_pass else "UNPROVEN",
        "rustFragmentationProbeStatus": "PASS_NATIVE" if rust_fragmentation_pass else "UNPROVEN",
        "javaInvalidPacketProbeStatus": "PASS_JAVA" if java_invalid_packet_pass else "UNPROVEN",
        "rustInvalidPacketProbeStatus": "PASS_NATIVE" if rust_invalid_packet_pass else "UNPROVEN",
        "invalidPacketCases": [
            "overlong-frame-length-varint",
            "truncated-frame-after-finite-length",
            "unknown-login-packet-id-3-before-login-start",
            "compressed-packet-uncompressed-length-mismatch",
        ],
        "invalidPacketCompressionMismatchExpectedOutcome": {
            "java": "connection remains open for the full bounded observation window",
            "rust": "connection closes within the bounded observation window",
        },
        "sharedOperations": [
            "status request",
            "coalesced handshake plus login start",
            "one-byte and uneven application writes for separate handshake/login frames on fresh connections",
            "Protocol 763 Login Success and Game Join",
            "Client Information with view distance 2",
            "server-authoritative position acknowledgement",
            "compressed Chunk Data receive",
            "Keep Alive response",
            "disconnect and reconnect across three server cycles",
            "four bounded adversarial Protocol 763 inputs with candidate-specific outcomes, followed by status and login health checks",
        ],
        "invalidPacketEvidenceBoundary": (
            "The overlong VarInt, truncated frame, and unexpected Login packet must close within five seconds on both candidates. "
            "The structurally valid Play minecraft:brand packet with a declared uncompressed length one byte too large is "
            "observed for the bounded window (five seconds in this run): Java 1.20.1 is expected to keep the connection open while Rust rejects it. "
            "A fresh status and complete login/chunk probe then checks service health; this does not prove process-level recovery."
        ),
        "fragmentationEvidenceBoundary": (
            "Records client sendall call sizes with TCP_NODELAY and a requested 1 ms inter-write delay; TCP stream segmentation "
            "and server recv boundaries are not directly observed."
        ),
        "sameProtocolVersion": same_protocol,
        "seed": WORLD_SEED,
        "seedParity": "same configured seed; Rust source is fixed to Seed(0)",
        "chunkDataPacketsByCycle": {
            "java": [cycle.get("login", {}).get("chunkDataPackets") for cycle in java_cycles],
            "rust": [cycle.get("login", {}).get("chunkDataPackets") for cycle in rust_cycles],
            "parityRequired": False,
        },
        "javaLoginPluginChannelsByCycle": [
            [entry.get("channel") for entry in cycle.get("login", {}).get("loginPluginRequests", [])]
            for cycle in java_cycles
        ],
        "rustLoginPluginChannelsByCycle": [
            [entry.get("channel") for entry in cycle.get("login", {}).get("loginPluginRequests", [])]
            for cycle in rust_cycles
        ],
        "terrainParity": "UNPROVEN; raw packet hashes are diagnostic and do not prove block-state parity",
    }


def main():
    signal.signal(signal.SIGTERM, convert_sigterm_to_keyboard_interrupt)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", type=Path, required=True, help="release rs-fabric-runtime binary")
    parser.add_argument("--server-directory", type=Path, required=True, help="marked disposable Fabric fixture")
    parser.add_argument("--runtime-artifacts", type=Path, required=True, help="built Fabric frontend/native agents")
    parser.add_argument("--fabric-api-jar", type=Path, required=True, help="pinned Fabric API 1.20.1 jar")
    parser.add_argument("--jdk17-home", type=Path, required=True, help="Java 17 runtime home")
    parser.add_argument("--gradle-jdk-home", type=Path, required=True, help="pinned Gradle host JDK")
    parser.add_argument("--cache-root", type=Path, required=True, help="persistent RS-Fabric cache root")
    parser.add_argument("--temp-directory", type=Path, required=True, help="persistent TMPDIR; never /tmp")
    parser.add_argument("--report", type=Path, required=True, help="persistent M2 matrix JSON report")
    parser.add_argument("--prism-root", type=Path, help="existing Prism application data root")
    parser.add_argument("--prism-instance", help="marked Minecraft 1.20.1 Prism instance")
    client_options = parser.add_mutually_exclusive_group()
    client_options.add_argument(
        "--run-real-client",
        action="store_true",
        help="explicitly launch the configured Prism instance for the real-client check",
    )
    client_options.add_argument(
        "--run-headless-real-client",
        action="store_true",
        help="directly launch official Minecraft 1.20.1 in private Xvfb without Prism or host display access",
    )
    parser.add_argument(
        "--probe-player-block-break",
        action="store_true",
        help="with the headless official client, attempt one crosshair block break and retain before/after screenshots; does not assert server-side success",
    )
    parser.add_argument(
        "--prism-jdk17-home",
        type=Path,
        help="the exact Java 17 home explicitly selected by the marked Prism instance",
    )
    parser.add_argument("--prism-app-id", default="org.prismlauncher.PrismLauncher")
    parser.add_argument("--screenshot-tool", default="xwd")
    args = parser.parse_args()

    runtime = args.runtime.resolve(strict=True)
    server_directory = args.server_directory.resolve(strict=True)
    artifacts = args.runtime_artifacts.resolve(strict=True)
    fabric_api = args.fabric_api_jar.resolve(strict=True)
    jdk17_home = args.jdk17_home.resolve(strict=True)
    gradle_jdk_home = args.gradle_jdk_home.resolve(strict=True)
    if args.run_real_client and (
        args.prism_root is None
        or args.prism_instance is None
        or args.prism_jdk17_home is None
    ):
        parser.error(
            "--run-real-client requires --prism-root, --prism-instance, and --prism-jdk17-home"
        )
    if args.probe_player_block_break and not args.run_headless_real_client:
        parser.error("--probe-player-block-break requires --run-headless-real-client")
    prism_root = args.prism_root.resolve(strict=True) if args.prism_root else None
    prism_jdk17_home = (
        args.prism_jdk17_home.resolve(strict=True) if args.prism_jdk17_home else None
    )
    cache_root = assert_persistent_directory(args.cache_root, "cache root")
    temp_directory = assert_persistent_directory(args.temp_directory, "TMPDIR")
    report_path = args.report.resolve()
    assert_persistent_directory(report_path.parent, "report directory")
    with active_m2_run_directory(report_path.parent) as report_directory:
        run_m2_matrix(
            args,
            runtime,
            server_directory,
            artifacts,
            fabric_api,
            jdk17_home,
            gradle_jdk_home,
            prism_root,
            prism_jdk17_home,
            cache_root,
            temp_directory,
            report_path,
            report_directory,
        )


def run_m2_matrix(
    args,
    runtime,
    server_directory,
    artifacts,
    fabric_api,
    jdk17_home,
    gradle_jdk_home,
    prism_root,
    prism_jdk17_home,
    cache_root,
    temp_directory,
    report_path,
    report_directory,
):
    source = source_identity()
    rust_cycles = [
        run_rust_cycle(
            runtime,
            report_directory,
            temp_directory,
            cache_root,
            cycle,
            prism_root,
            prism_jdk17_home,
            args.prism_instance,
            args.prism_app_id,
            args.screenshot_tool,
            args.run_real_client,
            args.run_headless_real_client,
            jdk17_home,
            args.probe_player_block_break,
        )
        for cycle in range(1, RUN_COUNT + 1)
    ]
    java_baseline = run_java_baseline(
        runtime,
        server_directory,
        artifacts,
        fabric_api,
        jdk17_home,
        gradle_jdk_home,
        cache_root,
        temp_directory,
        report_directory,
    )
    comparison = compare_protocol_probes(java_baseline["cycles"], rust_cycles)
    protocol_probe_passed = (
        comparison["javaProbeStatus"] == "PASS_JAVA"
        and comparison["rustProbeStatus"] == "PASS_NATIVE"
        and comparison["sameProtocolVersion"]
    )
    invalid_packet_probe_passed = (
        comparison["javaInvalidPacketProbeStatus"] == "PASS_JAVA"
        and comparison["rustInvalidPacketProbeStatus"] == "PASS_NATIVE"
    )
    protocol_probe_passed = protocol_probe_passed and invalid_packet_probe_passed
    real_client_report = rust_cycles[0]["realMinecraftClient"]
    real_client_passed = bool(
        real_client_report and real_client_report.get("realClientLoginAndWorldLoadPassed")
    )
    report = {
        "schemaVersion": 1,
        "capturedAtUtc": datetime.now(timezone.utc).isoformat(),
        "source": source,
        "host": {"os": platform.platform(), "architecture": platform.machine()},
        "toolchain": {
            "python": platform.python_version(),
            "rustc": subprocess.run(
                ["rustc", "--version"], check=True, capture_output=True, text=True
            ).stdout.strip(),
            "runtimeSha256": sha256_file(runtime),
            "fabricApiSha256": sha256_file(fabric_api),
            "fabricRuntimeArtifacts": [
                {"path": path.name, "sha256": sha256_file(path)}
                for path in sorted(artifacts.iterdir())
                if path.is_file()
            ],
            "java17Version": java_runtime_version(jdk17_home / "bin" / "java"),
            "gradleHostJavaVersion": java_runtime_version(gradle_jdk_home / "bin" / "java"),
        },
        "environment": {
            "TMPDIR": str(temp_directory),
            "RS_FABRIC_CACHE_ROOT": str(cache_root),
            "RS_FABRIC_JDK17_HOME": str(jdk17_home),
            "RS_FABRIC_GRADLE_JDK_HOME": str(gradle_jdk_home),
        },
        "minecraft": {"version": "1.20.1", "protocol": 763, "worldSeed": WORLD_SEED},
        "javaBaseline": java_baseline,
        "rustCandidate": {
            "worldSeed": WORLD_SEED,
            "seedSource": "pinned Pumpkin 1.21.1 generator's Seed(0)",
            "threeServerRestarts": rust_cycles,
        },
        "comparison": comparison,
        "realMinecraftClient": real_client_report,
        "m2ProtocolProbePassed": protocol_probe_passed,
        "m2InvalidPacketProbePassed": invalid_packet_probe_passed,
        "m2RealMinecraftClientPassed": real_client_passed,
        "realMinecraftClientSkippedByRequest": not (
            args.run_real_client or args.run_headless_real_client
        ),
        "m2MatrixRunCompleted": True,
        "runDirectoryRetentionLimit": MAX_M2_RUN_DIRECTORIES,
        "limitations": [
            "This probe covers status/login/compression/keepalive/initial chunk streaming and explicit client-side fragmentation write profiles.",
            "Fragmentation evidence records client sendall calls, TCP_NODELAY, and a requested 1 ms inter-write delay; it does not observe wire segment or server recv boundaries.",
            "The Java baseline is a real Fabric server; the Rust candidate is the standalone Valence path.",
            "The candidate does not persist a Minecraft world or playerdata.",
            "Matching raw packet hashes is diagnostic only; this runner does not claim world-generation parity.",
            "Online authentication, gameplay packets, registry/state parity, and all non-probed features remain outside this run.",
            "The real Minecraft client runner retains a screenshot; world rendering is not promoted until that exact screenshot is visually reviewed.",
            "Neither client path runs by default. --run-real-client uses Prism; --run-headless-real-client directly launches the official offline client on a verified private Xvfb display and does not establish host-compositor focus behavior.",
        ],
        "runDirectory": str(report_directory),
    }
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(
        f"M2_VANILLA_MATRIX_COMPLETE "
        f"java={comparison['javaProbeStatus']} rust={comparison['rustProbeStatus']} "
        f"invalid_java={comparison['javaInvalidPacketProbeStatus']} "
        f"invalid_rust={comparison['rustInvalidPacketProbeStatus']} "
        f"protocol_match={comparison['sameProtocolVersion']} "
        f"real_client={'PASS_NATIVE' if real_client_passed else 'UNPROVEN'} report={report_path}"
    )
    if not protocol_probe_passed:
        raise RuntimeError(f"M2 protocol probes recorded a Java/Rust mismatch; report={report_path}")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        raise SystemExit(130)

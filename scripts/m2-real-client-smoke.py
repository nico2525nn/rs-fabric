#!/usr/bin/env python3
"""Connect the existing licensed Minecraft 1.20.1 GUI client to a live loopback server."""

import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import re
import select
import secrets
import signal
import shutil
import socket
import subprocess
import sys
import struct
import threading
import time
import uuid


ROOT = Path(__file__).resolve().parents[1]
SCRIPT_DIRECTORY = ROOT / "scripts"
if str(SCRIPT_DIRECTORY) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIRECTORY))
from process_group_registry import spawn_registered_process_group

CLIENT_RUNNER = ROOT / "scripts" / "m1-official-client-smoke.py"
PRISM_INSTANCE_MARKER = ".rs-fabric-goal-m1-instance"
PRISM_INSTANCE_MARKER_CONTENT = "rs-fabric-goal-m1-client-instance-v1\n"
MAX_CLIENT_TIMEOUT_SECONDS = 240.0
X11_SOCKET_DIRECTORY = Path("/tmp/.X11-unix")
FOCUS_ACTIVATION_ENVIRONMENT = (
    "XDG_ACTIVATION_TOKEN",
    "DESKTOP_STARTUP_ID",
    "GIO_LAUNCHED_DESKTOP_FILE",
    "GIO_LAUNCHED_DESKTOP_FILE_PID",
)
HOST_DESKTOP_BUS_ENVIRONMENT = (
    "DBUS_SESSION_BUS_ADDRESS",
    "DBUS_STARTER_ADDRESS",
    "DBUS_STARTER_BUS_TYPE",
    "AT_SPI_BUS_ADDRESS",
)


def raise_on_sigterm(_signum, _frame):
    """Convert SIGTERM into an exception so the launcher cleanup path runs."""
    signal.signal(signal.SIGTERM, signal.SIG_IGN)
    raise KeyboardInterrupt("received SIGTERM")


def load_client_helpers():
    spec = importlib.util.spec_from_file_location("m1_official_client_smoke", CLIENT_RUNNER)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load the marked Prism client helpers from {CLIENT_RUNNER}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def sha256_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def assert_persistent(path, label):
    resolved = path.resolve()
    if resolved == Path("/tmp") or Path("/tmp") in resolved.parents:
        raise RuntimeError(f"{label} must stay on persistent storage, not /tmp: {resolved}")
    resolved.mkdir(parents=True, exist_ok=True)
    return resolved


def parse_display_number(output):
    if not output.endswith(b"\n") or output.count(b"\n") != 1:
        raise ValueError(f"Xvfb returned an invalid -displayfd value: {output!r}")
    value = output[:-1]
    if not value.isdigit():
        raise ValueError(f"Xvfb returned a nonnumeric -displayfd value: {output!r}")
    display_number = int(value)
    if not 0 <= display_number <= 65535:
        raise ValueError(f"Xvfb returned an out-of-range display number: {display_number}")
    return display_number


def _unix_address_path(address):
    if not address:
        return None
    for transport in address.split(";"):
        if not transport.startswith("unix:"):
            continue
        parameters = {}
        for field in transport[5:].split(","):
            name, separator, value = field.partition("=")
            if separator:
                parameters[name] = value
        if parameters.get("path"):
            return Path(parameters["path"])
    return None


def _wayland_socket_path(host_environment):
    display = host_environment.get("WAYLAND_DISPLAY")
    if not display:
        return None
    path = Path(display)
    if not path.is_absolute():
        runtime_directory = host_environment.get("XDG_RUNTIME_DIR")
        if not runtime_directory:
            return None
        path = Path(runtime_directory) / path
    return path


def host_desktop_paths_to_deny(host_environment, private_display):
    """Mask host activation endpoints that a runtime-dir bind would expose."""
    runtime_directory_value = host_environment.get("XDG_RUNTIME_DIR")
    runtime_directory = Path(runtime_directory_value) if runtime_directory_value else None
    denied = set()
    for name in ("DBUS_SESSION_BUS_ADDRESS", "AT_SPI_BUS_ADDRESS"):
        path = _unix_address_path(host_environment.get(name))
        if path is not None:
            denied.add(path)
    if runtime_directory is not None:
        for suffix in ("bus", "at-spi/bus"):
            candidate = runtime_directory / suffix
            if candidate.exists():
                denied.add(candidate)
        wayland_path = _wayland_socket_path(host_environment)
        if wayland_path is not None and wayland_path.exists():
            denied.add(wayland_path)
    host_xauthority = host_environment.get("XAUTHORITY")
    if host_xauthority and Path(host_xauthority).exists():
        denied.add(Path(host_xauthority))

    display_match = re.fullmatch(r":([0-9]+)(?:\.[0-9]+)?", private_display)
    if display_match is None:
        raise ValueError(f"private Xvfb returned an unsupported DISPLAY value: {private_display!r}")
    private_socket_name = f"X{display_match.group(1)}"
    if X11_SOCKET_DIRECTORY.is_dir():
        denied.update(
            socket_path
            for socket_path in X11_SOCKET_DIRECTORY.glob("X*")
            if socket_path.name != private_socket_name and socket_path.is_socket()
        )
    return sorted(denied, key=lambda path: str(path))


def write_private_xauthority(path):
    """Write a private wildcard MIT cookie so only this Xvfb can use it."""
    path = Path(path)
    cookie = secrets.token_bytes(16)
    fields = (b"", b"", b"MIT-MAGIC-COOKIE-1", cookie)
    record = struct.pack(">H", 0xFFFF)
    for field in fields:
        record += struct.pack(">H", len(field)) + field
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(descriptor, "wb") as authority:
            descriptor = -1
            authority.write(record)
    finally:
        if descriptor >= 0:
            os.close(descriptor)
    return path


def start_private_xvfb(log_path, *, xauthority_path, manifest_path=None, startup_timeout=15):
    executable = shutil.which("Xvfb")
    if executable is None:
        raise RuntimeError("Xvfb is required for an isolated real-client display")
    xauthority_path = Path(xauthority_path).resolve(strict=True)
    if xauthority_path.stat().st_mode & 0o077:
        raise RuntimeError("private Xauthority file permissions must be limited to the current user")
    read_fd, write_fd = os.pipe()
    process = None
    try:
        command = [
            executable,
            "-displayfd",
            str(write_fd),
            "-auth",
            str(xauthority_path),
            "-screen",
            "0",
            "1280x720x24",
            "-nolisten",
            "tcp",
        ]
        with log_path.open("wb") as output:
            if manifest_path is None:
                process = subprocess.Popen(
                    command,
                    pass_fds=(write_fd,),
                    stdout=output,
                    stderr=subprocess.STDOUT,
                    start_new_session=True,
                )
            else:
                process = spawn_registered_process_group(
                    command,
                    manifest_path,
                    pass_fds=(write_fd,),
                    stdout=output,
                    stderr=subprocess.STDOUT,
                )
        os.close(write_fd)
        write_fd = -1
        deadline = time.monotonic() + startup_timeout
        received = bytearray()
        while time.monotonic() < deadline:
            if process.poll() is not None:
                raise RuntimeError(f"Xvfb exited during startup; inspect {log_path}")
            ready, _, _ = select.select([read_fd], [], [], min(0.1, deadline - time.monotonic()))
            if ready:
                block = os.read(read_fd, 32 - len(received))
                if not block:
                    raise RuntimeError(f"Xvfb closed its display number pipe; inspect {log_path}")
                received.extend(block)
                if b"\n" in received:
                    display_number = parse_display_number(bytes(received))
                    return process, f":{display_number}"
        raise TimeoutError(f"Xvfb did not allocate a private display within {startup_timeout}s")
    except BaseException:
        if process is not None:
            stop_private_xvfb(process)
        raise
    finally:
        os.close(read_fd)
        if write_fd >= 0:
            os.close(write_fd)


def stop_private_xvfb(process, *, timeout=5):
    if process.poll() is None:
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
    try:
        process.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait(timeout=timeout)


class PrivateX11TcpProxy:
    """Expose only a private Xvfb stream to Flatpak over host loopback TCP."""

    def __init__(self, unix_socket_path, port):
        self.unix_socket_path = Path(unix_socket_path)
        if not isinstance(port, int) or not 0 <= port <= 65535:
            raise ValueError(f"loopback proxy port is out of range: {port!r}")
        self.requested_port = port
        self.listener = None
        self.accept_thread = None
        self.stop_event = threading.Event()
        self.lock = threading.Lock()
        self.connections = set()
        self.workers = set()
        self.failure = None

    def start(self):
        if not self.unix_socket_path.is_socket():
            raise RuntimeError(f"private Xvfb socket is unavailable: {self.unix_socket_path}")
        listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind(("127.0.0.1", self.requested_port))
        listener.listen(16)
        listener.settimeout(0.25)
        self.listener = listener
        self.port = listener.getsockname()[1]
        self.accept_thread = threading.Thread(target=self._accept_connections, daemon=True)
        self.accept_thread.start()
        return self

    def _accept_connections(self):
        try:
            while not self.stop_event.is_set():
                try:
                    client, _address = self.listener.accept()
                except socket.timeout:
                    continue
                except OSError:
                    if not self.stop_event.is_set():
                        self.failure = "loopback listener stopped unexpectedly"
                    return
                worker = threading.Thread(
                    target=self._forward_connection,
                    args=(client,),
                    daemon=True,
                )
                with self.lock:
                    if self.stop_event.is_set():
                        client.close()
                        return
                    self.connections.add(client)
                    self.workers.add(worker)
                worker.start()
        except Exception as error:
            if not self.stop_event.is_set():
                self.failure = f"{type(error).__name__}: {error}"

    def _forward_connection(self, client):
        upstream = None
        try:
            upstream = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            with self.lock:
                self.connections.add(upstream)
            upstream.connect(str(self.unix_socket_path))
            peers = {client: upstream, upstream: client}
            while not self.stop_event.is_set():
                readable, _writable, _exceptional = select.select(
                    [client, upstream], [], [], 0.25
                )
                for source in readable:
                    payload = source.recv(65536)
                    if not payload:
                        return
                    peers[source].sendall(payload)
        except (OSError, ValueError):
            return
        finally:
            for connection in (client, upstream):
                if connection is None:
                    continue
                try:
                    connection.close()
                except OSError:
                    pass
            with self.lock:
                self.connections.discard(client)
                self.connections.discard(upstream)
                self.workers.discard(threading.current_thread())

    def stop(self, *, timeout=5):
        self.stop_event.set()
        if self.listener is not None:
            self.listener.close()
        with self.lock:
            connections = tuple(self.connections)
            workers = tuple(self.workers)
        for connection in connections:
            try:
                connection.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                connection.close()
            except OSError:
                pass
        deadline = time.monotonic() + timeout
        if self.accept_thread is not None:
            self.accept_thread.join(max(0, deadline - time.monotonic()))
        for worker in workers:
            worker.join(max(0, deadline - time.monotonic()))
        return self.failure


def process_group_members(process_group_id):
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
        try:
            group_id = int(fields[2])
        except ValueError:
            continue
        if group_id == process_group_id and fields[0] not in ("Z", "X"):
            members.append(int(entry.name))
    return members


def stop_launcher_process_group(process, *, timeout=10):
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
            f"Prism launcher process group {process_group_id} remains active: {remaining}"
        )
    process.wait(timeout=timeout)


def create_isolated_prism_data_root(prism_root, prism_instance, run_id):
    """Give this run a distinct Prism single-instance identity without copying its cache."""
    runtime_dir_value = os.environ.get("XDG_RUNTIME_DIR")
    if not runtime_dir_value:
        raise RuntimeError("XDG_RUNTIME_DIR is required for private Prism launch state")
    runtime_dir = Path(runtime_dir_value).resolve(strict=True)
    runtime_stat = runtime_dir.stat()
    if (
        not runtime_dir.is_dir()
        or runtime_stat.st_uid != os.getuid()
        or runtime_stat.st_mode & 0o077
    ):
        raise RuntimeError("XDG_RUNTIME_DIR must be a private directory owned by the current user")

    data_root = runtime_dir / f"rs-fabric-prism-{run_id}"
    data_root.mkdir(mode=0o700)
    try:
        if data_root.stat().st_mode & 0o077:
            raise RuntimeError("private Prism runtime directory permissions are too broad")
        (data_root / "instances").mkdir(mode=0o700)
        (data_root / "instances" / prism_instance.name).symlink_to(
            prism_instance, target_is_directory=True
        )

        # Prism's LocalPeer uses the resolved data root as its single-instance key.
        # Copy only the small account list into the private runtime directory so an
        # already-open desktop launcher cannot receive --launch through its IPC.
        accounts_path = prism_root / "accounts.json"
        accounts_copy = data_root / "accounts.json"
        descriptor = os.open(accounts_copy, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        try:
            with os.fdopen(descriptor, "wb") as destination:
                descriptor = -1
                with accounts_path.open("rb") as source:
                    shutil.copyfileobj(source, destination)
        finally:
            if descriptor >= 0:
                os.close(descriptor)

        # A fresh root otherwise opens Prism's first-run setup wizard. Copy only
        # non-secret UI preferences needed to mark language and themes configured.
        source_settings = prism_root / "prismlauncher.cfg"
        if not source_settings.is_file():
            raise RuntimeError("Prism root has no launcher settings for the private run")
        allowed_settings = {"ApplicationTheme", "IconTheme", "Language", "UseSystemLocale"}
        selected_settings = {}
        current_section = None
        for line in source_settings.read_text(encoding="utf-8").splitlines():
            stripped = line.strip()
            if stripped.startswith("[") and stripped.endswith("]"):
                current_section = stripped
                continue
            if current_section != "[General]":
                continue
            key, separator, value = stripped.partition("=")
            if separator and key in allowed_settings:
                selected_settings[key] = value
        if not {"ApplicationTheme", "IconTheme", "Language"}.issubset(selected_settings):
            raise RuntimeError("Prism settings do not define the language and themes for private startup")
        settings_copy = data_root / "prismlauncher.cfg"
        descriptor = os.open(settings_copy, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        try:
            with os.fdopen(descriptor, "w", encoding="utf-8") as settings:
                descriptor = -1
                settings.write("[General]\n")
                for key in sorted(selected_settings):
                    settings.write(f"{key}={selected_settings[key]}\n")
                settings.write("IgnoreJavaWizard=true\n")
        finally:
            if descriptor >= 0:
                os.close(descriptor)

        # Reuse large read-mostly installation data without duplicating it. Keep
        # logs and launcher settings private to this run.
        for name in (
            "assets",
            "cache",
            "catpacks",
            "icons",
            "iconthemes",
            "java",
            "libraries",
            "meta",
            "metacache",
            "skins",
            "themes",
            "translations",
        ):
            source = prism_root / name
            if source.exists():
                (data_root / name).symlink_to(source, target_is_directory=source.is_dir())
    except BaseException:
        shutil.rmtree(data_root)
        raise
    return data_root


def remove_isolated_prism_data_root(data_root):
    if data_root is None:
        return
    if data_root.is_symlink() or not data_root.is_dir():
        raise RuntimeError(f"refusing to remove an unexpected Prism data root: {data_root}")
    runtime_dir = Path(os.environ["XDG_RUNTIME_DIR"]).resolve(strict=True)
    if data_root.parent.resolve(strict=True) != runtime_dir:
        raise RuntimeError(f"refusing to remove a Prism data root outside XDG_RUNTIME_DIR: {data_root}")
    shutil.rmtree(data_root)


def _matching_silent_sink_module_ids(pactl, sink_name):
    modules = subprocess.run(
        [pactl, "list", "short", "modules"],
        check=True,
        capture_output=True,
        text=True,
        timeout=10,
    )
    matching_ids = []
    for line in modules.stdout.splitlines():
        fields = line.split("\t", 2)
        if (
            len(fields) == 3
            and fields[0].isdecimal()
            and fields[1] == "module-null-sink"
            and f"sink_name={sink_name}" in fields[2].split()
        ):
            matching_ids.append(fields[0])
    return matching_ids


def _unload_silent_sink_modules(pactl, module_ids):
    cleanup_errors = []
    for module_id in module_ids:
        try:
            subprocess.run(
                [pactl, "unload-module", module_id],
                check=True,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE,
                text=True,
                timeout=10,
            )
        except Exception as error:
            cleanup_errors.append(f"{module_id}: {type(error).__name__}: {error}")
    return cleanup_errors


def _cleanup_silent_sink_by_name(pactl, sink_name):
    try:
        matching_ids = _matching_silent_sink_module_ids(pactl, sink_name)
    except Exception as error:
        return [], [f"module lookup: {type(error).__name__}: {error}"]
    return matching_ids, _unload_silent_sink_modules(pactl, matching_ids)


def start_silent_audio_sink(sink_name):
    pactl = shutil.which("pactl")
    if pactl is None:
        raise RuntimeError("pactl is required to route Prism audio to a private silent sink")
    module_id = None
    invalid_module_id = False
    try:
        result = subprocess.run(
            [
                pactl,
                "load-module",
                "module-null-sink",
                f"sink_name={sink_name}",
                f"sink_properties=device.description={sink_name}",
            ],
            check=True,
            capture_output=True,
            text=True,
            timeout=10,
        )
        module_id = result.stdout.strip()
        if not module_id.isdecimal():
            invalid_module_id = True
            raise ValueError("pactl returned a nonnumeric module id")
        return {"executable": pactl, "moduleId": int(module_id), "sinkName": sink_name}
    except BaseException as error:
        matching_ids, cleanup_errors = _cleanup_silent_sink_by_name(pactl, sink_name)
        details = f"; cleanup errors: {', '.join(cleanup_errors)}" if cleanup_errors else ""
        if not isinstance(error, Exception):
            if cleanup_errors:
                raise RuntimeError(
                    f"interrupted while creating silent sink {sink_name!r}; "
                    f"matching modules unloaded: {matching_ids!r}{details}"
                ) from error
            raise
        if invalid_module_id:
            raise RuntimeError(
                f"pactl returned an invalid silent-sink module id: {module_id!r}; "
                f"matching modules unloaded: {matching_ids!r}{details}"
            ) from error
        raise RuntimeError(
            f"pactl failed while creating silent sink {sink_name!r} "
            f"({type(error).__name__}); matching modules unloaded: {matching_ids!r}{details}"
        ) from error


def stop_silent_audio_sink(sink):
    if sink is None:
        return
    if sink.get("moduleId") is None:
        matching_ids, cleanup_errors = _cleanup_silent_sink_by_name(
            sink["executable"], sink["sinkName"]
        )
        if cleanup_errors:
            raise RuntimeError(
                f"failed to clean pending silent sink {sink['sinkName']!r}; "
                f"matching modules unloaded: {matching_ids!r}; "
                f"cleanup errors: {', '.join(cleanup_errors)}"
            )
        return
    subprocess.run(
        [sink["executable"], "unload-module", str(sink["moduleId"])],
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
        text=True,
        timeout=10,
    )


def private_display_environment(source, display, temp_directory, *, pulse_sink, xauthority_path):
    environment = dict(source)
    environment["DISPLAY"] = display
    environment["XAUTHORITY"] = str(xauthority_path)
    environment["TMPDIR"] = str(temp_directory)
    # The Minecraft client still needs a GUI, so it uses the private Xvfb.
    # Prism itself only needs to orchestrate the launch; keep its Qt UI
    # offscreen so it cannot map a launcher window on any desktop display.
    environment.pop("WAYLAND_DISPLAY", None)
    environment.pop("WAYLAND_SOCKET", None)
    environment.pop("XDG_SESSION_TYPE", None)
    for name in FOCUS_ACTIVATION_ENVIRONMENT:
        environment.pop(name, None)
    for name in HOST_DESKTOP_BUS_ENVIRONMENT:
        environment.pop(name, None)
    environment["QT_QPA_PLATFORM"] = "offscreen"
    environment["PULSE_SINK"] = pulse_sink
    environment["ALSOFT_DRIVERS"] = "null"
    return environment


def prism_launch_command(
    flatpak,
    prism_app_id,
    jdk17_home,
    prism_root,
    prism_data_root,
    display,
    temp_directory,
    prism_instance,
    host,
    port,
    player_name,
    *,
    pulse_sink,
    xauthority_path,
    host_desktop_paths,
):
    """Launch Prism without host activation and route Minecraft to private Xvfb."""
    return [
        flatpak,
        "run",
        # Block host portals and session-bus activation paths. The Prism and
        # Minecraft processes use the private Xvfb and need no desktop bus.
        "--no-session-bus",
        "--nosocket=session-bus",
        "--no-a11y-bus",
        "--nosocket=wayland",
        "--nosocket=x11",
        "--nosocket=fallback-x11",
        "--unset-env=DISPLAY",
        "--unset-env=WAYLAND_DISPLAY",
        "--unset-env=WAYLAND_SOCKET",
        "--unset-env=XDG_SESSION_TYPE",
        "--unset-env=XAUTHORITY",
        *(f"--unset-env={name}" for name in FOCUS_ACTIVATION_ENVIRONMENT),
        *(f"--unset-env={name}" for name in HOST_DESKTOP_BUS_ENVIRONMENT),
        "--env=QT_QPA_PLATFORM=offscreen",
        f"--env=PULSE_SINK={pulse_sink}",
        "--env=ALSOFT_DRIVERS=null",
        f"--filesystem={jdk17_home}",
        f"--filesystem={prism_root}",
        f"--filesystem={prism_data_root}",
        f"--filesystem={temp_directory}",
        f"--filesystem={xauthority_path}:ro",
        *(f"--nofilesystem={path}" for path in host_desktop_paths),
        # Flatpak's shared network can reach abstract host X11 sockets despite
        # filesystem masks. Revoke X11 and point DISPLAY only at this run's
        # loopback TCP proxy to private Xvfb.
        "--command=sh",
        prism_app_id,
        "-c",
        'private_display=$1; private_xauthority=$2; shift 2; '
        'while [ "$#" -gt 0 ] && [ "$1" != "--" ]; do '
        'if [ -e "$1" ] || [ -S "$1" ]; then '
        'echo "host desktop endpoint remained visible in Prism sandbox" >&2; exit 125; '
        'fi; shift; done; '
        '[ "$#" -gt 0 ] || exit 126; shift; '
        'export DISPLAY="$private_display" XAUTHORITY="$private_xauthority"; '
        'unset DBUS_SESSION_BUS_ADDRESS DBUS_STARTER_ADDRESS DBUS_STARTER_BUS_TYPE AT_SPI_BUS_ADDRESS; '
        'exec "$@"',
        "rs-fabric-private-display",
        display,
        str(xauthority_path),
        *(str(path) for path in host_desktop_paths),
        "--",
        "prismlauncher",
        "--dir",
        str(prism_data_root),
        "--launch",
        prism_instance,
        "--server",
        f"{host}:{port}",
        "--profile",
        player_name,
    ]


def log_checkpoint(path):
    try:
        stat = path.stat()
    except FileNotFoundError:
        return None
    return {"device": stat.st_dev, "inode": stat.st_ino, "size": stat.st_size}


def wait_for_connection_log(log_path, host, port, timeout, checkpoint):
    connection_marker = f"Connecting to {host}, {port}"
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if log_path.is_file():
            try:
                stat = log_path.stat()
                data_start = 0
                if checkpoint is not None and (
                    stat.st_dev == checkpoint["device"]
                    and stat.st_ino == checkpoint["inode"]
                    and stat.st_size >= checkpoint["size"]
                ):
                    data_start = checkpoint["size"]
                with log_path.open("rb") as source:
                    source.seek(data_start)
                    data = source.read()
            except OSError:
                data = b""
            text = data[-2 * 1024 * 1024 :].decode("utf-8", errors="replace")
            connection_index = text.find(connection_marker)
            if connection_index >= 0:
                return connection_marker
        time.sleep(0.25)
    raise TimeoutError(
        "the real Minecraft client did not log its target loopback connection "
        f"within {timeout}s; client log={log_path}"
    )


def wait_for_runtime_log_marker(log_path, marker, timeout, runtime_process=None):
    if not marker or "\n" in marker:
        raise ValueError("runtime log marker must be a non-empty single-line prefix")
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            with Path(log_path).open("rb") as source:
                source.seek(0, os.SEEK_END)
                size = source.tell()
                source.seek(max(0, size - 2 * 1024 * 1024))
                lines = source.read().decode("utf-8", errors="replace").splitlines()
        except OSError:
            lines = []
        if any(line.startswith(marker) for line in lines):
            return marker
        if runtime_process is not None:
            exit_code = runtime_process.poll()
            if exit_code is not None:
                raise RuntimeError(
                    f"the M3 runtime exited with {exit_code} before emitting {marker!r}; runtime log={log_path}"
                )
        time.sleep(0.05)
    raise TimeoutError(
        f"the M3 runtime did not emit {marker!r} within {timeout}s; runtime log={log_path}"
    )


def wait_for_runtime_exit(runtime_process, expected_exit_code, timeout):
    if runtime_process is None:
        raise ValueError("expected runtime exit requires the supervised M3 runtime process")
    if type(expected_exit_code) is not int or not 0 <= expected_exit_code <= 255:
        raise ValueError("expected runtime exit code must be between 0 and 255")
    if not math.isfinite(timeout) or timeout <= 0:
        raise ValueError("runtime exit timeout must be finite and positive")
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        exit_code = runtime_process.poll()
        if exit_code is not None:
            if exit_code != expected_exit_code:
                raise RuntimeError(
                    f"the M3 runtime exited with {exit_code}, expected {expected_exit_code}"
                )
            return exit_code
        time.sleep(0.05)
    raise TimeoutError(
        f"the M3 runtime did not exit with {expected_exit_code} within {timeout}s"
    )


def break_target_block_with_minecraft_window(display, window, hold_seconds):
    if not math.isfinite(hold_seconds) or not 0.1 <= hold_seconds <= 5.0:
        raise ValueError("Minecraft target-block attack hold must be between 0.1 and 5 seconds")
    env = {**os.environ, "DISPLAY": display}
    geometry = subprocess.run(
        ["xdotool", "getwindowgeometry", "--shell", window],
        env=env,
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    dimensions = {}
    for line in geometry.splitlines():
        name, separator, value = line.partition("=")
        if separator and name in {"WIDTH", "HEIGHT"}:
            dimensions[name] = int(value)
    width = dimensions.get("WIDTH", 0)
    height = dimensions.get("HEIGHT", 0)
    if not 64 <= width <= 16384 or not 64 <= height <= 16384:
        raise RuntimeError(f"Minecraft window has invalid dimensions: {width}x{height}")
    subprocess.run(["xdotool", "windowfocus", "--sync", window], env=env, check=True)
    subprocess.run(
        ["xdotool", "mousemove", "--sync", "--window", window, str(width // 2), str(height // 2)],
        env=env,
        check=True,
    )
    subprocess.run(["xdotool", "mousedown", "--clearmodifiers", "1"], env=env, check=True)
    try:
        time.sleep(hold_seconds)
    finally:
        subprocess.run(["xdotool", "mouseup", "1"], env=env, check=True)
    return {
        "performed": True,
        "button": "left",
        "target": "window-center",
        "holdSeconds": hold_seconds,
    }


def main(runtime_process=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--prism-root", type=Path, required=True)
    parser.add_argument("--prism-instance", required=True)
    parser.add_argument("--prism-app-id", default="org.prismlauncher.PrismLauncher")
    parser.add_argument("--jdk17-home", type=Path, required=True)
    parser.add_argument("--temp-directory", type=Path, required=True)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument(
        "--process-group-manifest",
        type=Path,
        help="run-local registry used by the outer supervisor to reap Xvfb and Prism groups",
    )
    parser.add_argument("--screenshot-tool", default="xwd")
    parser.add_argument("--flatpak", default="flatpak")
    parser.add_argument("--timeout", type=float, default=180.0)
    parser.add_argument(
        "--wait-for-runtime-log-marker",
        nargs=2,
        metavar=("LOG_PATH", "MARKER_PREFIX"),
        help="after the client connection log, wait for an exact external server marker before capturing",
    )
    parser.add_argument(
        "--break-target-block",
        action="store_true",
        help="hold left mouse at the Minecraft crosshair after the selected player binds",
    )
    parser.add_argument(
        "--wait-for-runtime-log-after-action",
        nargs=2,
        metavar=("LOG_PATH", "MARKER_PREFIX"),
        help="after the configured target-block attack, wait for its exact server-side completion marker",
    )
    parser.add_argument(
        "--expect-runtime-exit-after-action",
        type=int,
        metavar="EXIT_CODE",
        help="after the configured target-block attack, require the supervised runtime to exit with this code",
    )
    parser.add_argument("--break-hold-seconds", type=float, default=1.0)
    parser.add_argument(
        "--post-connection-wait-seconds",
        type=float,
        default=10.0,
        help="seconds to wait after the connection and optional server marker before capture",
    )
    args = parser.parse_args()

    if args.host != "127.0.0.1" or not 1 <= args.port <= 65535:
        raise RuntimeError("M2 real-client probes must use a valid loopback server address")
    if not math.isfinite(args.timeout) or not 0 < args.timeout <= MAX_CLIENT_TIMEOUT_SECONDS:
        raise RuntimeError(
            f"real-client timeout must be positive and at most {MAX_CLIENT_TIMEOUT_SECONDS:g} seconds"
        )
    if (
        not math.isfinite(args.post_connection_wait_seconds)
        or not 0 <= args.post_connection_wait_seconds <= MAX_CLIENT_TIMEOUT_SECONDS
    ):
        raise RuntimeError(
            "post-connection wait must be finite and between zero and "
            f"{MAX_CLIENT_TIMEOUT_SECONDS:g} seconds"
        )
    if args.break_target_block:
        if args.wait_for_runtime_log_marker is None:
            raise RuntimeError("target-block attack requires the bound-player runtime marker")
        if (args.wait_for_runtime_log_after_action is None) == (
            args.expect_runtime_exit_after_action is None
        ):
            raise RuntimeError(
                "target-block attack requires exactly one post-action runtime marker or expected runtime exit"
            )
        if args.expect_runtime_exit_after_action is not None:
            if not 0 <= args.expect_runtime_exit_after_action <= 255:
                raise RuntimeError("expected runtime exit code must be between 0 and 255")
            if runtime_process is None:
                raise RuntimeError("expected runtime exit requires the supervised M3 runtime process")
        if not math.isfinite(args.break_hold_seconds) or not 0.1 <= args.break_hold_seconds <= 5.0:
            raise RuntimeError("target-block attack hold must be between 0.1 and 5 seconds")
    elif (
        args.wait_for_runtime_log_after_action is not None
        or args.expect_runtime_exit_after_action is not None
    ):
        raise RuntimeError("post-action runtime condition requires --break-target-block")
    for executable in ("xdotool", args.flatpak, args.screenshot_tool, "Xvfb", "pactl"):
        if shutil.which(executable) is None:
            raise RuntimeError(f"required GUI test executable is not on PATH: {executable}")

    prism_root = args.prism_root.resolve(strict=True)
    prism_instance = prism_root / "instances" / args.prism_instance
    if not (prism_root / "accounts.json").is_file():
        raise RuntimeError("Prism root has no configured account list")
    marker = prism_instance / PRISM_INSTANCE_MARKER
    if not marker.is_file() or marker.read_text(encoding="utf-8") != PRISM_INSTANCE_MARKER_CONTENT:
        raise RuntimeError(f"refusing to use an unmarked Prism instance: {prism_instance}")
    for required in ("instance.cfg", "mmc-pack.json"):
        if not (prism_instance / required).is_file():
            raise RuntimeError(f"Prism instance is missing {required}: {prism_instance}")

    client_helpers = load_client_helpers()
    player_name = client_helpers.active_prism_minecraft_profile(prism_root)
    instance_settings = client_helpers.parse_instance_general_settings(
        (prism_instance / "instance.cfg").read_text(encoding="utf-8")
    )
    jdk17_home = args.jdk17_home.resolve(strict=True)
    expected_java = jdk17_home / "bin" / "java"
    if (
        instance_settings.get("OverrideJavaLocation", "").lower() != "true"
        or Path(instance_settings.get("JavaPath", "")) != expected_java
        or not expected_java.is_file()
        or not os.access(expected_java, os.X_OK)
    ):
        raise RuntimeError("Prism instance does not select the pinned Java 17 executable")
    pack = json.loads((prism_instance / "mmc-pack.json").read_text(encoding="utf-8"))
    versions = {
        item.get("version")
        for item in pack.get("components", [])
        if item.get("uid") == "net.minecraft"
    }
    if versions != {"1.20.1"}:
        raise RuntimeError(f"Prism instance must pin exactly Minecraft 1.20.1, got {versions!r}")

    temp_directory = assert_persistent(args.temp_directory, "TMPDIR")
    report_path = args.report.resolve()
    assert_persistent(report_path.parent, "report directory")
    process_group_manifest = None
    if args.process_group_manifest is not None:
        process_group_manifest = args.process_group_manifest.resolve()
        if process_group_manifest.parent != report_path.parent:
            raise RuntimeError("process-group manifest must be inside the real-client report directory")
        if not process_group_manifest.is_file():
            raise RuntimeError("outer supervisor must create the process-group manifest before launch")
    run_id = uuid.uuid4().hex[:12]
    screenshot_path = report_path.parent / f"m2-real-client-{run_id}.xwd"
    xvfb_log_path = report_path.parent / f"m2-real-client-xvfb-{run_id}.log"
    log_path = prism_instance / "minecraft" / "logs" / "latest.log"
    connection_log_checkpoint = log_checkpoint(log_path)
    launcher = None
    xvfb = None
    display = None
    sandbox_display = None
    display_proxy = None
    display_proxy_stopped = False
    silent_sink = None
    prism_data_root = None
    private_xauthority = None
    silent_sink_unloaded = False
    original_display = os.environ.get("DISPLAY")
    original_xauthority = os.environ.get("XAUTHORITY")
    original_environment = dict(os.environ)
    host_desktop_paths = []
    window_title = None
    player_action = None
    runtime_exit_code = None
    connection_marker = None
    failure = None
    previous_sigterm_handler = signal.getsignal(signal.SIGTERM)
    try:
        signal.signal(signal.SIGTERM, raise_on_sigterm)
        silent_sink_name = f"rsfabric_silent_{run_id}"
        # Retain a name-based cleanup handle before pactl creates the
        # module, so SIGTERM cannot race the returned module-id assignment.
        silent_sink = {
            "executable": shutil.which("pactl"),
            "moduleId": None,
            "sinkName": silent_sink_name,
        }
        silent_sink.update(start_silent_audio_sink(silent_sink_name))
        prism_data_root = create_isolated_prism_data_root(
            prism_root, prism_instance, run_id
        )
        private_xauthority = write_private_xauthority(
            prism_data_root / "private.xauthority"
        )
        xvfb, display = start_private_xvfb(
            xvfb_log_path,
            xauthority_path=private_xauthority,
            manifest_path=process_group_manifest,
        )
        display_number = int(display[1:].split(".", 1)[0])
        display_proxy = PrivateX11TcpProxy(
            X11_SOCKET_DIRECTORY / f"X{display_number}",
            6000 + display_number,
        ).start()
        sandbox_display = f"127.0.0.1:{display_number}"
        host_desktop_paths = host_desktop_paths_to_deny(original_environment, display)
        os.environ["DISPLAY"] = display
        os.environ["XAUTHORITY"] = str(private_xauthority)
        launcher_environment = private_display_environment(
            os.environ,
            sandbox_display,
            temp_directory,
            pulse_sink=silent_sink["sinkName"],
            xauthority_path=private_xauthority,
        )
        command = prism_launch_command(
            args.flatpak,
            args.prism_app_id,
            jdk17_home,
            prism_root,
            prism_data_root,
            sandbox_display,
            temp_directory,
            args.prism_instance,
            args.host,
            args.port,
            player_name,
            pulse_sink=silent_sink["sinkName"],
            xauthority_path=private_xauthority,
            host_desktop_paths=host_desktop_paths,
        )
        if process_group_manifest is None:
            launcher = subprocess.Popen(
                command,
                env=launcher_environment,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
        else:
            launcher = spawn_registered_process_group(
                command,
                process_group_manifest,
                env=launcher_environment,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
        _window, window_title = client_helpers.wait_for_minecraft_window(
            display, timeout=args.timeout
        )
        connection_marker = wait_for_connection_log(
            log_path, args.host, args.port, args.timeout, connection_log_checkpoint
        )
        if args.wait_for_runtime_log_marker is not None:
            runtime_log_path, runtime_marker = args.wait_for_runtime_log_marker
            wait_for_runtime_log_marker(
                Path(runtime_log_path), runtime_marker, args.timeout, runtime_process
            )
        # Valence does not send the Java server's Advancements packet. Wait for
        # chunk rendering, then retain a screenshot for an explicit visual check.
        if args.post_connection_wait_seconds:
            time.sleep(args.post_connection_wait_seconds)
        if args.break_target_block:
            player_action = break_target_block_with_minecraft_window(
                display, _window, args.break_hold_seconds
            )
            if args.expect_runtime_exit_after_action is not None:
                runtime_exit_code = wait_for_runtime_exit(
                    runtime_process,
                    args.expect_runtime_exit_after_action,
                    args.timeout,
                )
            else:
                runtime_log_path, runtime_marker = args.wait_for_runtime_log_after_action
                wait_for_runtime_log_marker(
                    Path(runtime_log_path), runtime_marker, args.timeout, runtime_process
                )
        client_helpers.capture_gui_screenshot(
            display, args.screenshot_tool, screenshot_path
        )
    except BaseException as error:
        failure = f"{type(error).__name__}: {error}"
        try:
            client_helpers.capture_gui_screenshot(
                display, args.screenshot_tool, screenshot_path
            )
        except Exception:
            pass
    finally:
        # Avoid a second SIGTERM interrupting resource cleanup after the first
        # one has entered this finally block.
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        if display is not None:
            try:
                client_helpers.close_minecraft_window(display, timeout=20)
            except Exception as error:
                if failure is None:
                    failure = f"GUI close failed: {type(error).__name__}: {error}"
        if launcher is not None:
            try:
                stop_launcher_process_group(launcher)
            except Exception as error:
                if failure is None:
                    failure = f"launcher cleanup failed: {type(error).__name__}: {error}"
        if display_proxy is not None:
            try:
                proxy_failure = display_proxy.stop()
                display_proxy_stopped = proxy_failure is None
                if proxy_failure is not None and failure is None:
                    failure = f"private X11 TCP proxy failed: {proxy_failure}"
            except Exception as error:
                if failure is None:
                    failure = f"private X11 TCP proxy cleanup failed: {type(error).__name__}: {error}"
        if xvfb is not None:
            try:
                stop_private_xvfb(xvfb)
            except Exception as error:
                if failure is None:
                    failure = f"private Xvfb close failed: {type(error).__name__}: {error}"
        if silent_sink is not None:
            try:
                stop_silent_audio_sink(silent_sink)
                silent_sink_unloaded = True
            except Exception as error:
                if failure is None:
                    failure = f"silent audio sink cleanup failed: {type(error).__name__}: {error}"
        if prism_data_root is not None:
            try:
                remove_isolated_prism_data_root(prism_data_root)
            except Exception as error:
                if failure is None:
                    failure = f"isolated Prism data cleanup failed: {type(error).__name__}: {error}"
        try:
            if original_display is None:
                os.environ.pop("DISPLAY", None)
            else:
                os.environ["DISPLAY"] = original_display
            if original_xauthority is None:
                os.environ.pop("XAUTHORITY", None)
            else:
                os.environ["XAUTHORITY"] = original_xauthority
        except Exception as error:
            if failure is None:
                failure = f"environment restoration failed: {type(error).__name__}: {error}"
        finally:
            signal.signal(signal.SIGTERM, previous_sigterm_handler)

    report = {
        "schemaVersion": 1,
        "capturedAtUtc": datetime.now(timezone.utc).isoformat(),
        "minecraft": "1.20.1",
        "protocol": 763,
        "serverAddress": f"{args.host}:{args.port}",
        "clientWindowTitle": window_title,
        "playerAction": player_action,
        "expectedRuntimeExitCode": args.expect_runtime_exit_after_action,
        "runtimeExitCodeAfterAction": runtime_exit_code,
        "connectionAttemptObserved": bool(window_title),
        "connectionLogMarker": connection_marker,
        "clientConnectionObserved": connection_marker is not None,
        "visualWorldLoadReview": "REQUIRED",
        "realClientLoginAndWorldLoadPassed": False,
        "screenshot": str(screenshot_path) if screenshot_path.is_file() else None,
        "screenshotSha256": sha256_file(screenshot_path) if screenshot_path.is_file() else None,
        "clientLogSha256": sha256_file(log_path) if log_path.is_file() else None,
        "clientLogPath": str(log_path),
        "privateDisplay": display,
        "prismSingleInstanceIsolation": {
            "privateDataRoot": prism_data_root is not None,
            "isolatedFromConfiguredLauncherDataRoot": True,
            "credentialCopyInXdgRuntimeDir": prism_data_root is not None,
            "dataRootRemovedAfterLaunch": prism_data_root is not None
            and not prism_data_root.exists(),
        },
        "displayIsolation": {
            "xServer": "Xvfb",
            "privateXauthorityUsed": private_xauthority is not None,
            "privateXauthorityRemovedWithRunRoot": prism_data_root is not None
            and not (prism_data_root / "private.xauthority").exists(),
            "flatpakWaylandSocketDenied": True,
            "flatpakX11SocketPermissionDenied": True,
            "privateDisplayTcpEndpoint": sandbox_display,
            "privateDisplayTcpProxyBoundToLoopback": display_proxy is not None,
            "privateDisplayTcpProxyStopped": display_proxy_stopped,
            "hostDesktopFilesystemEndpointsMasked": True,
            "hostX11SocketCountMasked": sum(
                path.parent == X11_SOCKET_DIRECTORY for path in host_desktop_paths
            ),
            "hostXauthorityMasked": bool(
                original_xauthority and Path(original_xauthority) in host_desktop_paths
            ),
            "hostSessionBusMasked": bool(
                _unix_address_path(original_environment.get("DBUS_SESSION_BUS_ADDRESS"))
                in host_desktop_paths
            ),
            "hostWaylandSocketMasked": bool(
                _wayland_socket_path(original_environment) in host_desktop_paths
            ),
            "waylandEnvironmentVariablesUnset": [
                "WAYLAND_DISPLAY",
                "WAYLAND_SOCKET",
                "XDG_SESSION_TYPE",
            ],
            "qtPlatform": "offscreen",
            "minecraftWindowDisplay": display,
            "focusActivationEnvironmentRemoved": list(FOCUS_ACTIVATION_ENVIRONMENT),
        },
        "sessionBusIsolation": {
            "flatpakNoSessionBusRequested": True,
            "flatpakNoAccessibilityBusRequested": True,
        },
        "audioIsolation": {
            "pulseSink": silent_sink["sinkName"] if silent_sink is not None else None,
            "openAlDrivers": "null",
            "sinkModuleUnloaded": silent_sink_unloaded,
        },
        "privateDisplayLogPath": str(xvfb_log_path),
        "failure": failure,
    }
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    if failure is not None or not report["clientConnectionObserved"] or not report["screenshot"]:
        raise RuntimeError(f"real Minecraft client probe failed; report={report_path}; {failure}")
    print(f"M2_REAL_MINECRAFT_CLIENT_SCREENSHOT_CAPTURED report={report_path}")


if __name__ == "__main__":
    main()

"""Keep licensed Prism smoke clients outside the user's desktop session."""

from contextlib import contextmanager
import os
from pathlib import Path
import select
import shutil
import signal
import socket
import socketserver
import stat
import subprocess
import threading
import time


PRISM_SHARED_READ_ONLY_DATA = ("assets", "libraries")
PRISM_PRIVATE_DATA_COPIES = (
    "cache",
    "catpacks",
    "icons",
    "iconthemes",
    "logs",
    "meta",
    "metacache",
    "translations",
)
PRISM_INSTANCE_IGNORED_DIRECTORIES = frozenset(
    {"crash-reports", "logs", "saves", "screenshots", "server-resource-packs", "shaderpacks"}
)
ISOLATION_MARKER = ".rs-fabric-prism-ipc-isolation"
ISOLATION_MARKER_CONTENT = "rs-fabric-prism-ipc-isolation-v1\n"


def parse_display_number(output):
    if not output.endswith(b"\n") or output.count(b"\n") != 1:
        raise ValueError(f"Xvfb returned an invalid -displayfd value: {output!r}")
    value = output[:-1]
    if not value.isdigit():
        raise ValueError(f"Xvfb returned a nonnumeric -displayfd value: {value!r}")
    display_number = int(value)
    if not 0 <= display_number <= 65535:
        raise ValueError(f"Xvfb returned an out-of-range display number: {display_number}")
    return display_number


def start_private_xvfb(log_path, *, manifest_path=None, startup_timeout=15):
    executable = shutil.which("Xvfb")
    if executable is None:
        raise RuntimeError("Xvfb is required for an isolated real-client display")
    read_fd, write_fd = os.pipe()
    process = None
    try:
        command = [
            executable,
            "-displayfd",
            str(write_fd),
            "-screen",
            "0",
            "1280x720x24",
            "-nolisten",
            "tcp",
        ]
        with Path(log_path).open("wb") as output:
            if manifest_path is None:
                process = subprocess.Popen(
                    command,
                    pass_fds=(write_fd,),
                    stdout=output,
                    stderr=subprocess.STDOUT,
                    start_new_session=True,
                )
            else:
                from process_group_registry import spawn_registered_process_group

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
                    return process, f":{parse_display_number(bytes(received))}"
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


def private_display_environment(source, display, temp_directory):
    environment = dict(source)
    environment["DISPLAY"] = display
    environment["TMPDIR"] = str(temp_directory)
    environment["XDG_SESSION_TYPE"] = "x11"
    environment["QT_QPA_PLATFORM"] = "xcb"
    environment["GDK_BACKEND"] = "x11"
    environment["SDL_VIDEODRIVER"] = "x11"
    environment["SDL_AUDIODRIVER"] = "dummy"
    environment["ALSOFT_DRIVERS"] = "null"
    environment.pop("XAUTHORITY", None)
    environment.pop("WAYLAND_DISPLAY", None)
    environment.pop("WAYLAND_SOCKET", None)
    environment.pop("DBUS_SESSION_BUS_ADDRESS", None)
    environment.pop("DBUS_STARTER_ADDRESS", None)
    environment.pop("DBUS_STARTER_BUS_TYPE", None)
    environment.pop("DESKTOP_STARTUP_ID", None)
    environment.pop("XDG_ACTIVATION_TOKEN", None)
    return environment


def private_flatpak_launcher_environment(source, temp_directory):
    """Run the host Flatpak client without a display or desktop activation route."""
    environment = dict(source)
    environment["TMPDIR"] = str(temp_directory)
    for name in (
        "DISPLAY",
        "XAUTHORITY",
        "WAYLAND_DISPLAY",
        "WAYLAND_SOCKET",
        "DBUS_SESSION_BUS_ADDRESS",
        "DBUS_STARTER_ADDRESS",
        "DBUS_STARTER_BUS_TYPE",
        "DESKTOP_STARTUP_ID",
        "XDG_ACTIVATION_TOKEN",
    ):
        environment.pop(name, None)
    return environment


def private_dbus_session_command(command, executable="dbus-run-session"):
    """Keep Flatpak's host-side D-Bus calls away from the logged-in desktop bus."""
    if not command or any(not isinstance(argument, str) for argument in command):
        raise ValueError("private D-Bus launch requires a non-empty string command")
    if not isinstance(executable, str) or not executable:
        raise ValueError("private D-Bus launcher executable must be a non-empty string")
    return [executable, "--", *command]


class _X11TcpForwarder(socketserver.BaseRequestHandler):
    def handle(self):
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as private_display:
                private_display.connect(str(self.server.private_socket))
                client_to_display = threading.Thread(
                    target=self._forward,
                    args=(self.request, private_display),
                    daemon=True,
                )
                client_to_display.start()
                self._forward(private_display, self.request)
                client_to_display.join(timeout=2)
        except OSError:
            return

    @staticmethod
    def _forward(source, destination):
        try:
            while True:
                data = source.recv(65536)
                if not data:
                    break
                destination.sendall(data)
        except OSError:
            pass
        finally:
            try:
                destination.shutdown(socket.SHUT_WR)
            except OSError:
                pass


class _PrivateX11TcpProxy(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True
    block_on_close = False
    address_family = socket.AF_INET

    def __init__(self, server_address, private_socket):
        self.private_socket = Path(private_socket)
        super().__init__(server_address, _X11TcpForwarder)


def start_private_x11_tcp_proxy(display, *, socket_path=None):
    if not isinstance(display, str) or not display.startswith(":") or not display[1:].isdecimal():
        raise ValueError(f"expected an isolated X11 display number, got {display!r}")
    private_socket = (
        Path(socket_path)
        if socket_path is not None
        else Path("/tmp/.X11-unix") / f"X{display[1:]}"
    )
    if not private_socket.is_socket():
        raise RuntimeError(f"private Xvfb socket is missing: {private_socket}")
    server = _PrivateX11TcpProxy(("127.0.0.1", 0), private_socket)
    tcp_port = server.server_address[1]
    if tcp_port < 6000:
        server.server_close()
        raise RuntimeError(f"loopback X11 proxy received an unusable TCP port: {tcp_port}")
    flatpak_display = f"127.0.0.1:{tcp_port - 6000}"
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, thread, flatpak_display


def stop_private_x11_tcp_proxy(server, thread, *, timeout=5):
    if thread.is_alive():
        server.shutdown()
    server.server_close()
    thread.join(timeout=timeout)
    if thread.is_alive():
        raise TimeoutError("private X11 TCP proxy did not stop")


def private_display_flatpak_arguments(display):
    if not isinstance(display, str) or not display.startswith("127.0.0.1:"):
        raise ValueError(f"expected a loopback-only X11 display, got {display!r}")
    display_number = display.removeprefix("127.0.0.1:")
    if not display_number.isdecimal() or not 0 <= int(display_number) <= 65535:
        raise ValueError(f"expected a loopback-only X11 display, got {display!r}")
    return (
        "--nosocket=x11",
        "--nosocket=fallback-x11",
        "--nosocket=wayland",
        "--nosocket=pulseaudio",
        "--no-session-bus",
        "--no-documents-portal",
        "--no-a11y-bus",
        "--unset-env=WAYLAND_DISPLAY",
        "--unset-env=WAYLAND_SOCKET",
        "--unset-env=DISPLAY",
        "--unset-env=XAUTHORITY",
        "--unset-env=DBUS_SESSION_BUS_ADDRESS",
        "--unset-env=DBUS_STARTER_ADDRESS",
        "--unset-env=DBUS_STARTER_BUS_TYPE",
        "--unset-env=DESKTOP_STARTUP_ID",
        "--unset-env=XDG_ACTIVATION_TOKEN",
        "--env=XDG_SESSION_TYPE=x11",
        "--env=QT_QPA_PLATFORM=xcb",
        "--env=GDK_BACKEND=x11",
        "--env=SDL_VIDEODRIVER=x11",
        "--env=SDL_AUDIODRIVER=dummy",
        "--env=ALSOFT_DRIVERS=null",
    )


def _reject_symlinks_in_tree(root, label):
    for path in root.rglob("*"):
        if path.is_symlink():
            raise RuntimeError(f"refusing to copy {label} containing a symlink: {path}")


def _copy_private_prism_path(source, destination, *, ignore=None):
    if source.is_symlink():
        raise RuntimeError(f"refusing to copy Prism data through a symlink: {source}")
    if source.is_dir():
        _reject_symlinks_in_tree(source, "Prism data")
        shutil.copytree(source, destination, ignore=ignore)
    elif source.is_file():
        shutil.copy2(source, destination)


def _tmpfs_mount_for_path(path, mountinfo):
    path = Path(path).resolve(strict=True)
    matching_mounts = []
    for line in mountinfo.splitlines():
        before, separator, after = line.partition(" - ")
        if not separator:
            continue
        fields = before.split()
        filesystem_fields = after.split()
        if len(fields) < 5 or not filesystem_fields:
            continue
        mountpoint = Path(fields[4])
        for escaped, character in (("\\040", " "), ("\\011", "\t"), ("\\134", "\\")):
            mountpoint = Path(str(mountpoint).replace(escaped, character))
        if path == mountpoint or mountpoint in path.parents:
            matching_mounts.append((len(mountpoint.parts), filesystem_fields[0]))
    return max(matching_mounts, default=(0, None))[1]


def private_prism_runtime_path(name, *, runtime_directory=None, mountinfo=None):
    """Return a unique child path on the current user's private volatile runtime fs."""
    if (
        not isinstance(name, str)
        or not name
        or name in {".", ".."}
        or Path(name).name != name
        or "/" in name
        or "\\" in name
    ):
        raise ValueError(f"invalid private Prism runtime path name: {name!r}")
    raw_runtime_directory = runtime_directory or os.environ.get("XDG_RUNTIME_DIR")
    if not raw_runtime_directory:
        raise RuntimeError("XDG_RUNTIME_DIR is required for private Prism account data")
    runtime = Path(raw_runtime_directory)
    if not runtime.is_absolute() or runtime.is_symlink():
        raise RuntimeError("XDG_RUNTIME_DIR must be an absolute, non-symlink directory")
    try:
        runtime_stat = runtime.stat()
        resolved_runtime = runtime.resolve(strict=True)
    except OSError as error:
        raise RuntimeError("XDG_RUNTIME_DIR is unavailable") from error
    if resolved_runtime != runtime.absolute() or not stat.S_ISDIR(runtime_stat.st_mode):
        raise RuntimeError("XDG_RUNTIME_DIR must resolve directly to a directory")
    if runtime_stat.st_uid != os.geteuid() or stat.S_IMODE(runtime_stat.st_mode) & 0o077:
        raise RuntimeError("XDG_RUNTIME_DIR must be owned by the current user with mode 0700")
    if mountinfo is None:
        try:
            mountinfo = Path("/proc/self/mountinfo").read_text(encoding="utf-8")
        except OSError as error:
            raise RuntimeError("cannot verify the volatile XDG_RUNTIME_DIR filesystem") from error
    if _tmpfs_mount_for_path(runtime, mountinfo) != "tmpfs":
        raise RuntimeError("private Prism account data must stay on the volatile tmpfs runtime filesystem")
    candidate = runtime / name
    if candidate.exists() or candidate.is_symlink():
        raise FileExistsError(f"refusing to reuse private Prism runtime path: {candidate}")
    return candidate


@contextmanager
def sigterm_as_keyboard_interrupt():
    """Turn terminal interrupts into normal Python unwinding before cleanup starts."""
    signals = (signal.SIGINT, signal.SIGTERM)
    previous_handlers = {signum: signal.getsignal(signum) for signum in signals}

    def raise_keyboard_interrupt(signum, _frame):
        signal.signal(signum, signal.SIG_IGN)
        raise KeyboardInterrupt(f"received {signal.Signals(signum).name}")

    for signum in signals:
        signal.signal(signum, raise_keyboard_interrupt)
    try:
        yield
    finally:
        for signum, handler in previous_handlers.items():
            signal.signal(signum, handler)


def ignore_terminal_interrupts_during_cleanup():
    """Prevent SIGINT or SIGTERM from interrupting sequential resource cleanup."""
    signal.signal(signal.SIGINT, signal.SIG_IGN)
    signal.signal(signal.SIGTERM, signal.SIG_IGN)


def prism_shared_read_only_data_paths(source_root):
    """Return canonical asset/library roots that a smoke client may read but never mutate."""
    source_root = Path(source_root).resolve(strict=True)
    paths = []
    for name in PRISM_SHARED_READ_ONLY_DATA:
        source = source_root / name
        if source.exists() or source.is_symlink():
            if source.is_symlink():
                raise RuntimeError(f"refusing to share Prism data through a symlink: {source}")
            resolved = source.resolve(strict=True)
            if not resolved.is_dir():
                raise RuntimeError(f"shared Prism data path is not a directory: {resolved}")
            paths.append(resolved)
    return tuple(paths)


def prepare_prism_ipc_isolated_data_root(source_root, isolated_root, *, private_instances=()):
    """Create a private launcher/profile tree and share only immutable game data."""
    source_root = Path(source_root).resolve(strict=True)
    isolated_root = Path(isolated_root).absolute()
    parent = isolated_root.parent.resolve(strict=True)
    if isolated_root.parent != parent:
        isolated_root = parent / isolated_root.name
    if isolated_root.exists() or isolated_root.is_symlink():
        raise FileExistsError(f"refusing to reuse Prism IPC isolation root: {isolated_root}")
    accounts_path = source_root / "accounts.json"
    instances_path = source_root / "instances"
    if (
        accounts_path.is_symlink()
        or not accounts_path.is_file()
        or instances_path.is_symlink()
        or not instances_path.is_dir()
    ):
        raise RuntimeError("Prism IPC isolation requires accounts.json and instances")

    if isinstance(private_instances, (str, bytes)):
        raise ValueError("private Prism instances must be an iterable of instance IDs")
    instance_ids = tuple(private_instances)
    for instance_id in instance_ids:
        if (
            not isinstance(instance_id, str)
            or not instance_id
            or instance_id in {".", ".."}
            or Path(instance_id).name != instance_id
            or "/" in instance_id
            or "\\" in instance_id
        ):
            raise ValueError(f"invalid private Prism instance ID: {instance_id!r}")
    if len(set(instance_ids)) != len(instance_ids):
        raise ValueError("private Prism instance IDs must be unique")

    created_root = False
    try:
        isolated_root.mkdir(mode=0o700)
        created_root = True
        isolated_root.chmod(0o700)
        _copy_private_prism_path(accounts_path, isolated_root / "accounts.json")
        isolated_instances = isolated_root / "instances"
        isolated_instances.mkdir()
        for instance_id in instance_ids:
            source_instance = source_root / "instances" / instance_id
            if source_instance.is_symlink() or not source_instance.is_dir():
                raise RuntimeError(f"private Prism instance is missing or not a directory: {source_instance}")
            destination_instance = isolated_instances / instance_id
            _copy_private_prism_path(
                source_instance,
                destination_instance,
                ignore=shutil.ignore_patterns(*PRISM_INSTANCE_IGNORED_DIRECTORIES),
            )

        for name in PRISM_PRIVATE_DATA_COPIES:
            source = source_root / name
            if source.exists() or source.is_symlink():
                _copy_private_prism_path(source, isolated_root / name)

        for name in PRISM_SHARED_READ_ONLY_DATA:
            source = source_root / name
            if source.exists() or source.is_symlink():
                if source.is_symlink():
                    raise RuntimeError(f"refusing to share Prism data through a symlink: {source}")
                resolved = source.resolve(strict=True)
                if not resolved.is_dir():
                    raise RuntimeError(f"shared Prism data path is not a directory: {resolved}")
                (isolated_root / name).symlink_to(resolved, target_is_directory=True)

        settings = source_root / "prismlauncher.cfg"
        if settings.is_symlink():
            raise RuntimeError(f"refusing to copy Prism settings through a symlink: {settings}")
        if settings.is_file():
            _copy_private_prism_path(settings, isolated_root / settings.name)
        (isolated_root / ISOLATION_MARKER).write_text(ISOLATION_MARKER_CONTENT, encoding="utf-8")
    except BaseException:
        if created_root:
            shutil.rmtree(isolated_root)
        raise
    return isolated_root


def remove_prism_ipc_isolated_data_root(isolated_root):
    isolated_root = Path(isolated_root).absolute()
    if isolated_root.parent.resolve(strict=True) != isolated_root.parent:
        raise RuntimeError(f"refusing to remove Prism data through a symlinked parent: {isolated_root}")
    marker = isolated_root / ISOLATION_MARKER
    if isolated_root.is_symlink() or not isolated_root.is_dir() or marker.is_symlink() or not marker.is_file():
        raise RuntimeError(f"refusing to remove an unmarked Prism IPC isolation root: {isolated_root}")
    if marker.read_text(encoding="utf-8") != ISOLATION_MARKER_CONTENT:
        raise RuntimeError(f"Prism IPC isolation marker changed: {isolated_root}")
    shutil.rmtree(isolated_root)


def prism_launch_command(
    flatpak,
    prism_app_id,
    filesystem_paths,
    prism_root,
    prism_instance,
    host,
    port,
    player_name,
    *,
    display,
    temp_directory,
    read_only_filesystem_paths=(),
):
    command = [
        flatpak,
        "run",
        *(f"--filesystem={path}:ro" for path in read_only_filesystem_paths),
        *(f"--filesystem={path}" for path in filesystem_paths),
    ]
    command.extend(private_display_flatpak_arguments(display))
    command.extend(
        [
            "--command=env",
            prism_app_id,
            "-u",
            "DISPLAY",
            "-u",
            "XAUTHORITY",
            "-u",
            "WAYLAND_DISPLAY",
            "-u",
            "WAYLAND_SOCKET",
            "-u",
            "DBUS_SESSION_BUS_ADDRESS",
            "-u",
            "DBUS_STARTER_ADDRESS",
            "-u",
            "DBUS_STARTER_BUS_TYPE",
            "-u",
            "DESKTOP_STARTUP_ID",
            "-u",
            "XDG_ACTIVATION_TOKEN",
            f"DISPLAY={display}",
            f"TMPDIR={temp_directory}",
            "prismlauncher",
            "--dir",
            str(prism_root),
            "--launch",
            prism_instance,
            "--server",
            f"{host}:{port}",
            "--profile",
            player_name,
        ]
    )
    return private_dbus_session_command(command)

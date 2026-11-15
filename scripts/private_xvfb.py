"""Start a private X11 display for GUI smoke tests without touching the host desktop."""

import os
from pathlib import Path
import re
import select
import shutil
import signal
import subprocess
import time


def isolated_flatpak_display_options(display):
    if not isinstance(display, str) or re.fullmatch(r":[0-9]+", display) is None:
        raise ValueError("private Flatpak display must be an allocated local X11 display")
    return (
        "--no-session-bus",
        "--no-a11y-bus",
        "--socket=x11",
        "--nosocket=wayland",
        "--nosocket=pulseaudio",
        "--nodevice=all",
        "--no-documents-portal",
        "--env=QT_QPA_PLATFORM=xcb",
        "--env=ALSOFT_DRIVERS=null",
        "--env=SDL_AUDIODRIVER=dummy",
    )


def flatpak_private_display_command(
    display, application_id, application_command, *, pid_file=None
):
    """Run an app command after Flatpak has finished rewriting its environment."""
    if not isinstance(display, str) or re.fullmatch(r":[0-9]+", display) is None:
        raise ValueError("private Flatpak display must be an allocated local X11 display")
    if (
        not isinstance(application_id, str)
        or re.fullmatch(r"[A-Za-z0-9_.-]+", application_id) is None
    ):
        raise ValueError("Flatpak application id is invalid")
    if (
        not isinstance(application_command, (tuple, list))
        or not application_command
        or any(
            not isinstance(argument, str) or not argument or "\0" in argument
            for argument in application_command
        )
    ):
        raise ValueError("Flatpak application command must contain nonempty string arguments")
    if pid_file is None:
        pid_file_value = ""
    else:
        pid_file = Path(pid_file)
        if not pid_file.is_absolute() or "\0" in str(pid_file):
            raise ValueError("Flatpak process marker path must be absolute")
        pid_file_value = str(pid_file)
    wrapper = (
        'private_display="$1"\n'
        'pid_file="$2"\n'
        "shift 2\n"
        'export DISPLAY="$private_display"\n'
        "unset XAUTHORITY WAYLAND_DISPLAY WAYLAND_SOCKET XDG_SESSION_TYPE XDG_RUNTIME_DIR "
        "XDG_ACTIVATION_TOKEN DESKTOP_STARTUP_ID SESSION_MANAGER "
        "DBUS_SESSION_BUS_ADDRESS DBUS_STARTER_ADDRESS DBUS_STARTER_BUS_TYPE "
        "PULSE_SERVER PIPEWIRE_REMOTE PIPEWIRE_RUNTIME_DIR\n"
        "export QT_QPA_PLATFORM=xcb ALSOFT_DRIVERS=null SDL_AUDIODRIVER=dummy\n"
        'if [ -n "$pid_file" ]; then '
        'pid_namespace="$(readlink /proc/self/ns/pid)" || exit 125; '
        'printf "%s %s\\n" "$$" "$pid_namespace" > "$pid_file"; fi\n'
        'exec "$@"'
    )
    return (
        "--command=sh",
        application_id,
        "-c",
        wrapper,
        "rs-fabric-private-display-wrapper",
        display,
        pid_file_value,
        *application_command,
    )


def assert_private_display(display, host_display):
    if not isinstance(display, str) or re.fullmatch(r":[0-9]+", display) is None:
        raise ValueError("private display must be an allocated local X11 display")
    if host_display is None:
        return
    host_match = re.fullmatch(r":([0-9]+)(?:\.[0-9]+)?", host_display)
    if host_match is None:
        raise RuntimeError("cannot prove the allocated X11 display is separate from the host display")
    if int(host_match.group(1)) == int(display[1:]):
        raise RuntimeError("refusing to launch a GUI client on the host X11 display")


def parse_process_environment(contents):
    if not isinstance(contents, bytes):
        raise TypeError("process environment must be read as bytes")
    environment = {}
    for entry in contents.split(b"\0"):
        if not entry:
            continue
        name, separator, value = entry.partition(b"=")
        if not separator or not name:
            raise ValueError("process environment contains a malformed entry")
        key = os.fsdecode(name)
        if key in environment:
            raise ValueError("process environment contains a duplicate variable")
        environment[key] = os.fsdecode(value)
    return environment


def read_process_environment(pid):
    if isinstance(pid, bool) or not isinstance(pid, int) or pid <= 0:
        raise ValueError("process id must be a positive integer")
    try:
        contents = Path(f"/proc/{pid}/environ").read_bytes()
    except OSError as error:
        raise RuntimeError(f"cannot inspect environment for process {pid}") from error
    return parse_process_environment(contents)


def parse_pid_namespace_marker(contents):
    if not isinstance(contents, str):
        raise TypeError("Flatpak process marker must be text")
    match = re.fullmatch(r"([0-9]+) pid:\[([0-9]+)\]\s*", contents)
    if match is None:
        raise ValueError("Flatpak process marker is malformed")
    return int(match.group(1)), int(match.group(2))


def find_host_process_id(
    namespace_pid,
    expected_command_fragment,
    *,
    namespace_anchor_pid=None,
    namespace_inode=None,
):
    """Map a Flatpak PID written inside its PID namespace back to the host PID."""
    if isinstance(namespace_pid, bool) or not isinstance(namespace_pid, int) or namespace_pid <= 0:
        raise ValueError("namespace process id must be a positive integer")
    if not isinstance(expected_command_fragment, str) or not expected_command_fragment:
        raise ValueError("expected process name fragment must be nonempty")
    if namespace_inode is not None and (
        isinstance(namespace_inode, bool)
        or not isinstance(namespace_inode, int)
        or namespace_inode <= 0
    ):
        raise ValueError("process namespace inode must be a positive integer")
    anchor_inode = None
    if namespace_anchor_pid is not None:
        try:
            anchor_inode = os.stat(f"/proc/{namespace_anchor_pid}/ns/pid").st_ino
        except OSError as error:
            raise RuntimeError("cannot inspect the anchor process PID namespace") from error
    matches = []
    for entry in os.scandir("/proc"):
        if not entry.name.isdecimal():
            continue
        host_pid = int(entry.name)
        try:
            command_name = Path(entry.path, "comm").read_text(encoding="utf-8").strip()
            if expected_command_fragment.lower() not in command_name.lower():
                continue
            status = Path(entry.path, "status").read_text(encoding="utf-8")
            namespace_line = next(
                (line for line in status.splitlines() if line.startswith("NSpid:")), None
            )
            if namespace_line is None:
                continue
            namespace_ids = [int(value) for value in namespace_line.partition(":")[2].split()]
            if not namespace_ids or namespace_ids[-1] != namespace_pid:
                continue
            process_inode = os.stat(Path(entry.path, "ns/pid")).st_ino
            if namespace_inode is not None and process_inode != namespace_inode:
                continue
            if anchor_inode is not None:
                if process_inode != anchor_inode:
                    continue
            matches.append(host_pid)
        except (OSError, StopIteration, ValueError):
            continue
    if len(matches) > 1:
        raise RuntimeError("Flatpak namespace PID maps to multiple matching host processes")
    if matches:
        return matches[0]
    if anchor_inode is not None:
        try:
            direct_name = Path(f"/proc/{namespace_pid}/comm").read_text(encoding="utf-8").strip()
            direct_inode = os.stat(f"/proc/{namespace_pid}/ns/pid").st_ino
            if (
                expected_command_fragment.lower() in direct_name.lower()
                and direct_inode == anchor_inode
            ):
                return namespace_pid
        except OSError:
            pass
    return None


def assert_private_process_environment(environment, display, host_display):
    if not isinstance(environment, dict):
        raise TypeError("process environment must be a mapping")
    assert_private_display(display, host_display)
    actual_display = environment.get("DISPLAY")
    if actual_display != display:
        raise RuntimeError(
            f"process DISPLAY {actual_display!r} does not match private Xvfb display {display!r}"
        )
    forbidden = (
        "XAUTHORITY",
        "WAYLAND_DISPLAY",
        "WAYLAND_SOCKET",
        "XDG_SESSION_TYPE",
        "XDG_RUNTIME_DIR",
        "XDG_ACTIVATION_TOKEN",
        "DESKTOP_STARTUP_ID",
        "SESSION_MANAGER",
        "DBUS_SESSION_BUS_ADDRESS",
        "DBUS_STARTER_ADDRESS",
        "DBUS_STARTER_BUS_TYPE",
        "PULSE_SERVER",
        "PIPEWIRE_REMOTE",
        "PIPEWIRE_RUNTIME_DIR",
    )
    present = [name for name in forbidden if name in environment]
    if present:
        raise RuntimeError(
            "process environment still exposes host display/session/audio variables: "
            + ", ".join(present)
        )
    if environment.get("ALSOFT_DRIVERS") != "null":
        raise RuntimeError("process OpenAL driver is not muted")
    if environment.get("SDL_AUDIODRIVER") != "dummy":
        raise RuntimeError("process SDL audio driver is not muted")
    return {
        "display": actual_display,
        "privateDisplayVerified": True,
        "XAUTHORITY": "unset",
        "wayland": "unset",
        "sessionBus": "unset",
        "audio": "muted",
    }


def inspect_private_process_environment(pid, display, host_display):
    environment = read_process_environment(pid)
    deadline = time.monotonic() + 1
    while "DISPLAY" not in environment and time.monotonic() < deadline:
        time.sleep(0.01)
        environment = read_process_environment(pid)
    report = assert_private_process_environment(environment, display, host_display)
    return {"pid": pid, **report}


def assert_private_xvfb_process(display, process):
    """Prove the selected display belongs to this live, isolated Xvfb process."""
    if not isinstance(display, str) or re.fullmatch(r":[0-9]+", display) is None:
        raise ValueError("private display must be an allocated local X11 display")
    if process is None or process.poll() is not None:
        raise RuntimeError("private Xvfb process is not alive")
    executable = shutil.which("Xvfb")
    if executable is None:
        raise RuntimeError("cannot verify the private Xvfb executable")
    try:
        actual_executable = Path(f"/proc/{process.pid}/exe").resolve(strict=True)
        command = Path(f"/proc/{process.pid}/cmdline").read_bytes().split(b"\0")
    except OSError as error:
        raise RuntimeError("cannot inspect the private Xvfb process") from error
    command = [argument for argument in command if argument]
    if actual_executable != Path(executable).resolve(strict=True):
        raise RuntimeError("private display process is not the expected Xvfb executable")
    if b"-displayfd" not in command or b"-nolisten" not in command:
        raise RuntimeError("private Xvfb was not started with allocated display and TCP disabled")
    nolisten = command.index(b"-nolisten")
    if nolisten + 1 >= len(command) or command[nolisten + 1] != b"tcp":
        raise RuntimeError("private Xvfb has an unexpected TCP-listener setting")


def prism_background_launch_options(prism_data_root, prism_instance, server_address, player_name):
    """Launch from an isolated data root without requesting Prism's main window."""
    return (
        "--dir",
        str(prism_data_root),
        "--launch",
        prism_instance,
        "--server",
        server_address,
        "--profile",
        player_name,
    )


def parse_display_number(output):
    if not output.endswith(b"\n") or output.count(b"\n") != 1:
        raise ValueError(f"Xvfb returned an invalid -displayfd value: {output!r}")
    value = output[:-1]
    if not value.isdigit():
        raise ValueError(f"Xvfb returned a nonnumeric -displayfd value: {value!r}")
    display_number = int(value)
    if not 0 <= display_number <= 65535:
        raise ValueError(f"Xvfb returned an out-of-range -displayfd value: {display_number}")
    return display_number


def start_private_xvfb(log_path, *, manifest_path=None, startup_timeout=15):
    executable = shutil.which("Xvfb")
    if executable is None:
        raise RuntimeError("Xvfb is required for an isolated real-client display")
    log_path = Path(log_path)
    log_path.parent.mkdir(parents=True, exist_ok=True)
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


def private_x11_environment(source, display):
    environment = dict(source)
    environment["DISPLAY"] = display
    environment.pop("XAUTHORITY", None)
    environment.pop("WAYLAND_DISPLAY", None)
    environment.pop("PULSE_SERVER", None)
    environment.pop("PIPEWIRE_REMOTE", None)
    environment.pop("PIPEWIRE_RUNTIME_DIR", None)
    environment.pop("DBUS_SESSION_BUS_ADDRESS", None)
    environment.pop("DBUS_STARTER_ADDRESS", None)
    environment.pop("DBUS_STARTER_BUS_TYPE", None)
    environment.pop("XDG_RUNTIME_DIR", None)
    environment.pop("XDG_ACTIVATION_TOKEN", None)
    environment.pop("DESKTOP_STARTUP_ID", None)
    environment.pop("SESSION_MANAGER", None)
    environment["ALSOFT_DRIVERS"] = "null"
    environment["SDL_AUDIODRIVER"] = "dummy"
    return environment


def private_display_environment(source, display, temp_directory):
    environment = private_x11_environment(source, display)
    environment["TMPDIR"] = str(temp_directory)
    environment["QT_QPA_PLATFORM"] = "xcb"
    environment["LIBGL_ALWAYS_SOFTWARE"] = "1"
    environment.pop("MESA_LOADER_DRIVER_OVERRIDE", None)
    environment.pop("GALLIUM_DRIVER", None)
    environment.pop("DRI_PRIME", None)
    return environment

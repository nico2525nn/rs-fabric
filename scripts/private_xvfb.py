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
        "--no-documents-portal",
        f"--env=DISPLAY={display}",
        "--env=QT_QPA_PLATFORM=xcb",
        "--env=ALSOFT_DRIVERS=null",
        "--env=SDL_AUDIODRIVER=dummy",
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

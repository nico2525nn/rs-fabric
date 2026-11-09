#!/usr/bin/env python3
"""Launch the official Minecraft 1.20.1 client directly inside an isolated Xvfb."""

import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import re
import signal
import shutil
import subprocess
import sys
import time


ROOT = Path(__file__).resolve().parents[1]
SCRIPT_DIRECTORY = ROOT / "scripts"
if str(SCRIPT_DIRECTORY) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIRECTORY))

from minecraft_1_20_1_client import launch_command, offline_player_uuid, prepare_official_client
from private_xvfb import (
    assert_private_display,
    assert_private_xvfb_process,
    private_display_environment,
    private_x11_environment,
    start_private_xvfb,
    stop_private_xvfb,
)
from process_group_registry import spawn_registered_process_group


CLIENT_RUNNER = SCRIPT_DIRECTORY / "m1-official-client-smoke.py"
CONNECTION_MARKER_TEMPLATE = "Connecting to {host}, {port}"
MAX_SCREENSHOT_BYTES = 32 * 1024 * 1024
MAX_LOG_HASH_BYTES = 64 * 1024 * 1024
MAX_PROCESS_LOG_BYTES = 8 * 1024 * 1024
MAX_EGRESS_GUARD_BYTES = 1024 * 1024
MAX_TIMEOUT_SECONDS = 600
MIN_TIMEOUT_SECONDS = 30
MAX_CHAT_COMMANDS = 4
MAX_CHAT_COMMAND_BYTES = 256
CLIENT_OPTIONS = {
    "onboardAccessibility": "true",
    "soundCategory_master": "0.0",
    "enableVsync": "true",
    "maxFps": "30",
    "mouseSensitivity": "0.5",
    "invertYMouse": "false",
    "rawMouseInput": "false",
    "tutorialStep": "none",
}
EGRESS_GUARD_SOURCE = SCRIPT_DIRECTORY / "m2_loopback_egress_guard.c"
EGRESS_GUARD_MARKER = b"M2_LOOPBACK_EGRESS_GUARD_ACTIVE "
EGRESS_BLOCK_MARKER = b"M2_LOOPBACK_EGRESS_GUARD_BLOCKED "


def load_client_helpers():
    spec = importlib.util.spec_from_file_location("m1_official_client_smoke", CLIENT_RUNNER)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load the official Minecraft window helpers from {CLIENT_RUNNER}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def sha256_file(path, max_bytes=None):
    digest = hashlib.sha256()
    total = 0
    with Path(path).open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            total += len(block)
            if max_bytes is not None and total > max_bytes:
                raise RuntimeError(f"file exceeds its configured evidence bound: {path}")
            digest.update(block)
    return digest.hexdigest()


def compile_loopback_egress_guard(output_path):
    source = Path(EGRESS_GUARD_SOURCE)
    output_path = Path(output_path)
    if source.is_symlink() or not source.is_file() or source.stat().st_size > MAX_EGRESS_GUARD_BYTES:
        raise RuntimeError(f"loopback egress guard source is not a bounded regular file: {source}")
    if output_path.exists() or output_path.is_symlink():
        raise RuntimeError(f"refusing to overwrite a compiled loopback egress guard: {output_path}")
    compiler = shutil.which("cc")
    if compiler is None:
        raise RuntimeError("a C compiler is required to enforce Minecraft client loopback egress")
    result = subprocess.run(
        [
            compiler,
            "-std=gnu11",
            "-O2",
            "-Wall",
            "-Wextra",
            "-Werror",
            "-fPIC",
            "-shared",
            "-Wl,-z,relro,-z,now",
            str(source),
            "-o",
            str(output_path),
            "-ldl",
            "-pthread",
        ],
        check=False,
        capture_output=True,
        text=True,
        timeout=60,
    )
    if result.returncode != 0:
        output_path.unlink(missing_ok=True)
        diagnostic = (result.stdout + result.stderr)[-4096:]
        raise RuntimeError(f"loopback egress guard compilation failed: {diagnostic}")
    if output_path.is_symlink() or not output_path.is_file():
        raise RuntimeError("compiled loopback egress guard is not a regular file")
    if output_path.stat().st_size > MAX_EGRESS_GUARD_BYTES:
        raise RuntimeError("compiled loopback egress guard exceeds its configured size bound")
    return {
        "sourcePath": str(source),
        "sourceSha256": sha256_file(source, max_bytes=MAX_EGRESS_GUARD_BYTES),
        "libraryPath": str(output_path),
        "librarySha256": sha256_file(output_path, max_bytes=MAX_EGRESS_GUARD_BYTES),
        "compiler": str(Path(compiler).resolve(strict=True)),
        "compileFlags": [
            "-std=gnu11",
            "-O2",
            "-Wall",
            "-Wextra",
            "-Werror",
            "-fPIC",
            "-shared",
            "-Wl,-z,relro,-z,now",
            "-ldl",
            "-pthread",
        ],
    }


def assert_persistent(path, label):
    path = Path(path).expanduser()
    if path.is_symlink():
        raise RuntimeError(f"{label} must not be a symlink: {path}")
    resolved = path.resolve()
    if resolved == Path("/tmp") or Path("/tmp") in resolved.parents:
        raise RuntimeError(f"{label} must remain on persistent storage, not /tmp: {resolved}")
    resolved.mkdir(parents=True, exist_ok=True)
    return resolved


def child_environment(pid):
    try:
        contents = Path(f"/proc/{pid}/environ").read_bytes()
    except OSError as error:
        raise RuntimeError(f"cannot inspect the isolated Minecraft process environment: {pid}") from error
    environment = {}
    for entry in contents.split(b"\0"):
        if b"=" not in entry:
            continue
        key, value = entry.split(b"=", 1)
        environment[key.decode("utf-8", errors="strict")] = value.decode("utf-8", errors="strict")
    return environment


def process_command_line(pid):
    try:
        contents = Path(f"/proc/{pid}/cmdline").read_bytes()
    except OSError as error:
        raise RuntimeError("cannot inspect the official Minecraft JVM command line") from error
    return [argument.decode("utf-8", errors="strict") for argument in contents.split(b"\0") if argument]


def process_mapped_libraries(pid):
    try:
        contents = Path(f"/proc/{pid}/maps").read_bytes()
    except OSError as error:
        raise RuntimeError("cannot inspect the official Minecraft JVM loaded libraries") from error
    return contents.decode("utf-8", errors="replace")


def isolated_client_environment(source, display, temp_directory, egress_guard_path):
    environment = private_display_environment(source, display, temp_directory)
    for name in (
        "JAVA_TOOL_OPTIONS",
        "_JAVA_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "CLASSPATH",
        "LD_PRELOAD",
        "LD_AUDIT",
        "LD_LIBRARY_PATH",
        "HTTP_PROXY",
        "HTTPS_PROXY",
        "ALL_PROXY",
        "NO_PROXY",
        "http_proxy",
        "https_proxy",
        "all_proxy",
        "no_proxy",
    ):
        environment.pop(name, None)
    environment["LD_PRELOAD"] = str(Path(egress_guard_path).resolve(strict=True))
    return environment


def contains_system_tmp_path(argument):
    candidates = [argument]
    if "=" in argument:
        candidates.append(argument.split("=", 1)[1])
    for candidate in candidates:
        for value in candidate.split(os.pathsep):
            if not value.startswith("/"):
                continue
            path = Path(value)
            if path == Path("/tmp") or Path("/tmp") in path.parents:
                return True
    return False


def initialize_client_game_directory(game_directory):
    game_directory = Path(game_directory)
    if any(game_directory.iterdir()):
        raise RuntimeError(f"disposable game directory is not empty: {game_directory}")
    options_path = game_directory / "options.txt"
    payload = "".join(f"{name}:{value}\n" for name, value in CLIENT_OPTIONS.items()).encode("ascii")
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_CLOEXEC", 0)
    flags |= getattr(os, "O_NOFOLLOW", 0)
    descriptor = os.open(options_path, flags, 0o600)
    try:
        with os.fdopen(descriptor, "wb") as options:
            descriptor = -1
            options.write(payload)
            options.flush()
            os.fsync(options.fileno())
        directory_fd = os.open(game_directory, os.O_RDONLY | getattr(os, "O_DIRECTORY", 0))
        try:
            os.fsync(directory_fd)
        finally:
            os.close(directory_fd)
    finally:
        if descriptor >= 0:
            os.close(descriptor)
    return {
        "path": str(options_path),
        "sha256": hashlib.sha256(payload).hexdigest(),
        "bytes": len(payload),
        "settings": dict(CLIENT_OPTIONS),
    }


def assert_isolated_client_process(
    process, java_path, display, temp_directory, native_directory, egress_guard_path
):
    if process.poll() is not None:
        raise RuntimeError(f"Minecraft exited before its display isolation could be verified: {process.returncode}")
    try:
        executable = Path(f"/proc/{process.pid}/exe").resolve(strict=True)
    except OSError as error:
        raise RuntimeError("cannot inspect the official Minecraft JVM executable") from error
    if executable != Path(java_path).resolve(strict=True):
        raise RuntimeError(f"Minecraft is not running under the pinned Java executable: {executable}")
    command = process_command_line(process.pid)

    environment = child_environment(process.pid)
    if environment.get("DISPLAY") != display:
        raise RuntimeError("Minecraft did not inherit the allocated private Xvfb display")
    if environment.get("TMPDIR") != str(temp_directory):
        raise RuntimeError("Minecraft did not inherit the persistent task TMPDIR")
    if environment.get("ALSOFT_DRIVERS") != "null" or environment.get("SDL_AUDIODRIVER") != "dummy":
        raise RuntimeError("Minecraft audio output is not disabled")
    expected_guard = str(Path(egress_guard_path).resolve(strict=True))
    if environment.get("LD_PRELOAD") != expected_guard:
        raise RuntimeError("Minecraft did not inherit the pinned loopback egress guard")
    if expected_guard not in process_mapped_libraries(process.pid):
        raise RuntimeError("Minecraft did not load the pinned loopback egress guard library")
    forbidden = (
        "WAYLAND_DISPLAY",
        "XAUTHORITY",
        "PULSE_SERVER",
        "PIPEWIRE_REMOTE",
        "PIPEWIRE_RUNTIME_DIR",
        "DBUS_SESSION_BUS_ADDRESS",
        "DBUS_STARTER_ADDRESS",
        "DBUS_STARTER_BUS_TYPE",
        "XDG_RUNTIME_DIR",
        "XDG_ACTIVATION_TOKEN",
        "DESKTOP_STARTUP_ID",
        "SESSION_MANAGER",
        "LD_AUDIT",
        "LD_LIBRARY_PATH",
        "JAVA_TOOL_OPTIONS",
        "_JAVA_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "CLASSPATH",
        "HTTP_PROXY",
        "HTTPS_PROXY",
        "ALL_PROXY",
        "NO_PROXY",
        "http_proxy",
        "https_proxy",
        "all_proxy",
        "no_proxy",
    )
    present = [name for name in forbidden if name in environment]
    if present:
        raise RuntimeError(f"Minecraft inherited host desktop or audio routes: {present}")
    required_java_options = (
        f"-Djava.io.tmpdir={temp_directory}",
        f"-Djna.tmpdir={temp_directory}",
        f"-Dorg.lwjgl.system.SharedLibraryExtractPath={native_directory}",
    )
    if any(option not in command for option in required_java_options):
        raise RuntimeError("Minecraft JVM temporary and native extraction paths are not pinned to persistent storage")
    if any(contains_system_tmp_path(argument) for argument in command):
        raise RuntimeError("Minecraft JVM command line contains a temporary path under /tmp")
    return {
        "display": display,
        "persistentTmpdir": environment["TMPDIR"],
        "audioDisabled": True,
        "hostDisplayRoutesAbsent": True,
        "javaExecutableVerified": True,
        "javaTempPathsVerified": True,
        "loopbackEgressGuardVerified": True,
    }


def loopback_egress_guard_events(path):
    path = Path(path)
    if not path.is_file() or path.is_symlink():
        return {
            "activeMarkerCount": 0,
            "activeProcessIds": [],
            "blockedAttemptCount": 0,
            "blockedAttemptProcessIds": [],
            "blockedAttemptCountsByPid": {},
            "blockedAttempts": [],
            "blockedAttemptsByPid": {},
            "unattributedBlockedAttemptCount": 0,
            "logSha256": None,
            "logBytes": None,
        }
    size = path.stat().st_size
    if size > MAX_PROCESS_LOG_BYTES:
        raise RuntimeError(f"Minecraft process log exceeds its configured evidence bound: {path}")
    data = path.read_bytes()
    active_lines = [line for line in data.splitlines() if EGRESS_GUARD_MARKER in line]
    active_process_ids = []
    for line in active_lines:
        match = re.search(rb"\bpid=([1-9][0-9]*)\b", line)
        if match is not None:
            active_process_ids.append(int(match.group(1)))
    blocked_lines = []
    blocked_process_ids = []
    blocked_counts_by_pid = {}
    blocked_lines_by_pid = {}
    unattributed_blocked_count = 0
    for line in data.splitlines():
        if EGRESS_BLOCK_MARKER not in line:
            continue
        decoded = line.decode("ascii", errors="replace")
        match = re.search(rb"\bpid=([1-9][0-9]*)\b", line)
        if match is None:
            unattributed_blocked_count += 1
            continue
        process_id = int(match.group(1))
        process_id_key = str(process_id)
        blocked_process_ids.append(process_id)
        blocked_counts_by_pid[process_id_key] = blocked_counts_by_pid.get(process_id_key, 0) + 1
        blocked_lines_by_pid.setdefault(process_id_key, []).append(decoded)
        blocked_lines.append(decoded)
    return {
        "activeMarkerCount": len(active_lines),
        "activeProcessIds": sorted(set(active_process_ids)),
        "blockedAttemptCount": len(blocked_lines),
        "blockedAttemptProcessIds": sorted(set(blocked_process_ids)),
        "blockedAttemptCountsByPid": blocked_counts_by_pid,
        "blockedAttempts": blocked_lines[:64],
        "blockedAttemptsByPid": {
            process_id: events[:64] for process_id, events in blocked_lines_by_pid.items()
        },
        "unattributedBlockedAttemptCount": unattributed_blocked_count,
        "logSha256": hashlib.sha256(data).hexdigest(),
        "logBytes": len(data),
    }


def blocked_guard_events_for_process(events, process_id):
    """Return only block events emitted by the specified guarded process."""
    if events is None or type(process_id) is not int or process_id <= 0:
        return []
    return events.get("blockedAttemptsByPid", {}).get(str(process_id), [])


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


def stop_client_process(process, *, timeout=10):
    group_id = process.pid
    if process_group_members(group_id):
        try:
            os.killpg(group_id, signal.SIGTERM)
        except ProcessLookupError:
            pass
    try:
        process.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        pass

    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline and process_group_members(group_id):
        time.sleep(0.05)
    if process_group_members(group_id):
        try:
            os.killpg(group_id, signal.SIGKILL)
        except ProcessLookupError:
            pass
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline and process_group_members(group_id):
            time.sleep(0.05)
    remaining = process_group_members(group_id)
    if remaining:
        raise TimeoutError(f"isolated Minecraft process group remains active: {remaining}")
    process.wait(timeout=timeout)


def wait_for_window(display, process, timeout):
    helpers = load_client_helpers()
    deadline = time.monotonic() + timeout
    environment = private_x11_environment(os.environ, display)
    while time.monotonic() < deadline:
        window = helpers.find_minecraft_window(display)
        if window:
            title = subprocess.run(
                ["xdotool", "getwindowname", window],
                env=environment,
                check=True,
                capture_output=True,
                text=True,
            ).stdout.strip()
            if "Minecraft" not in title:
                raise RuntimeError(f"detected GUI window is not Minecraft: {title!r}")
            return title
        if process.poll() is not None:
            raise RuntimeError(
                f"official Minecraft exited with status {process.returncode} before creating a window"
            )
        time.sleep(0.25)
    raise TimeoutError(f"official Minecraft window did not appear within {timeout}s")


def wait_for_connection(log_path, host, port, process, timeout):
    marker = CONNECTION_MARKER_TEMPLATE.format(host=host, port=port)
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if log_path.is_file():
            try:
                data = log_path.read_bytes()[-2 * 1024 * 1024 :]
            except OSError:
                data = b""
            if marker in data.decode("utf-8", errors="replace"):
                return marker
        if process.poll() is not None:
            raise RuntimeError(
                f"official Minecraft exited with status {process.returncode} before logging its target connection"
            )
        time.sleep(0.25)
    raise TimeoutError(f"official Minecraft did not log its loopback connection within {timeout}s")


def client_input_environment(display):
    environment = private_x11_environment(os.environ, display)
    if environment.get("DISPLAY") != display:
        raise RuntimeError("Minecraft input was not restricted to its private Xvfb display")
    forbidden_routes = (
        "WAYLAND_DISPLAY",
        "XAUTHORITY",
        "PULSE_SERVER",
        "PIPEWIRE_REMOTE",
        "PIPEWIRE_RUNTIME_DIR",
        "DBUS_SESSION_BUS_ADDRESS",
        "DBUS_STARTER_ADDRESS",
        "DBUS_STARTER_BUS_TYPE",
        "XDG_RUNTIME_DIR",
        "XDG_ACTIVATION_TOKEN",
        "DESKTOP_STARTUP_ID",
        "SESSION_MANAGER",
    )
    present = [name for name in forbidden_routes if name in environment]
    if present:
        raise RuntimeError(f"Minecraft input environment exposes host desktop routes: {present}")
    return environment


def focus_private_minecraft_window(environment, window):
    subprocess.run(["xdotool", "windowfocus", "--sync", window], env=environment, check=True)
    focused = subprocess.run(
        ["xdotool", "getwindowfocus"],
        env=environment,
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip()
    if focused != window:
        raise RuntimeError(
            f"private Xvfb keyboard focus is {focused!r}, expected Minecraft window {window!r}"
        )


def validate_client_chat_commands(commands):
    if not isinstance(commands, (list, tuple)):
        raise ValueError("Minecraft chat commands must be provided as a list")
    if len(commands) > MAX_CHAT_COMMANDS:
        raise ValueError(f"no more than {MAX_CHAT_COMMANDS} Minecraft chat commands are allowed")
    validated = []
    for command in commands:
        if (
            not isinstance(command, str)
            or not command.startswith("/")
            or not command.isascii()
            or len(command.encode("ascii")) > MAX_CHAT_COMMAND_BYTES
            or any(ord(character) < 0x20 or ord(character) == 0x7f for character in command)
        ):
            raise ValueError(
                "each Minecraft chat command must be slash-prefixed printable ASCII "
                f"of at most {MAX_CHAT_COMMAND_BYTES} bytes"
            )
        validated.append(command)
    return tuple(validated)


def send_private_chat_commands(display, window, commands):
    commands = validate_client_chat_commands(commands)
    if not commands:
        return []
    environment = client_input_environment(display)
    sent = []
    for command in commands:
        focus_private_minecraft_window(environment, window)
        subprocess.run(
            ["xdotool", "key", "--clearmodifiers", "t"],
            env=environment,
            check=True,
        )
        time.sleep(0.25)
        subprocess.run(
            ["xdotool", "type", "--clearmodifiers", "--delay", "2", "--", command],
            env=environment,
            check=True,
        )
        subprocess.run(
            ["xdotool", "key", "--clearmodifiers", "Return"],
            env=environment,
            check=True,
        )
        sent.append(
            {
                "command": command,
                "status": "CHAT_COMMAND_INPUT_SENT_OUTCOME_UNVERIFIED",
                "windowId": window,
                "privateDisplay": display,
                "hostDesktopRoutesPresent": False,
            }
        )
        time.sleep(0.5)
    return sent


def capture_private_minecraft_mouse(display, window, *, button=1):
    if button not in (1, 2, 3):
        raise ValueError("Minecraft mouse-capture button must be left, middle, or right")
    environment = client_input_environment(display)
    geometry_output = subprocess.run(
        ["xdotool", "getwindowgeometry", "--shell", window],
        env=environment,
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    dimensions = {}
    for line in geometry_output.splitlines():
        name, separator, value = line.partition("=")
        if separator and name in {"WIDTH", "HEIGHT"}:
            dimensions[name] = int(value)
    width = dimensions.get("WIDTH", 0)
    height = dimensions.get("HEIGHT", 0)
    if not 64 <= width <= 16384 or not 64 <= height <= 16384:
        raise RuntimeError(f"Minecraft window has invalid dimensions: {width}x{height}")
    focus_private_minecraft_window(environment, window)
    x = width // 2
    y = height // 2
    subprocess.run(
        ["xdotool", "mousemove", "--sync", "--window", window, str(x), str(y)],
        env=environment,
        check=True,
    )
    subprocess.run(
        ["xdotool", "click", "--clearmodifiers", str(button)],
        env=environment,
        check=True,
    )
    time.sleep(0.25)
    return {
        "status": "MOUSE_CAPTURE_CLICK_SENT",
        "input": "single mouse click to acquire the in-game mouse before aiming",
        "button": button,
        "windowId": window,
        "windowDimensions": {"width": width, "height": height},
        "inputPosition": {"x": x, "y": y},
        "privateDisplay": display,
        "hostDesktopRoutesPresent": False,
    }


def aim_crosshair_at_nearby_ground(display, window, aim_mouse_delta_y):
    if (
        type(aim_mouse_delta_y) is not int
        or not 1 <= aim_mouse_delta_y <= 128
    ):
        raise ValueError("crosshair downward mouse Y delta must be between 1 and 128 pixels")
    environment = client_input_environment(display)

    geometry_output = subprocess.run(
        ["xdotool", "getwindowgeometry", "--shell", window],
        env=environment,
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    dimensions = {}
    for line in geometry_output.splitlines():
        name, separator, value = line.partition("=")
        if separator and name in {"WIDTH", "HEIGHT"}:
            dimensions[name] = int(value)
    width = dimensions.get("WIDTH", 0)
    height = dimensions.get("HEIGHT", 0)
    if not 64 <= width <= 16384 or not 64 <= height <= 16384:
        raise RuntimeError(f"Minecraft window has invalid dimensions: {width}x{height}")

    x = width // 2
    y = height // 2
    target_y = y + aim_mouse_delta_y
    if target_y >= height:
        raise ValueError(
            f"crosshair aim target {target_y} exceeds Minecraft window height {height}"
        )
    focus_private_minecraft_window(environment, window)
    subprocess.run(
        ["xdotool", "mousemove", "--sync", "--window", window, str(x), str(target_y)],
        env=environment,
        check=True,
    )
    time.sleep(0.25)
    return {
        "status": "AIM_INPUT_SENT_TARGET_REQUIRES_VISUAL_CONFIRMATION",
        "input": "window-relative mouse movement down before targeted block interaction",
        "windowId": window,
        "windowDimensions": {"width": width, "height": height},
        "aimMouseDeltaY": aim_mouse_delta_y,
        "privateDisplay": display,
        "hostDesktopRoutesPresent": False,
    }


def validate_control_signal_path(path, report_directory, expected_name):
    path = Path(path).expanduser()
    report_directory = Path(report_directory).resolve(strict=True)
    if path.name != expected_name or path.parent.resolve(strict=True) != report_directory:
        raise ValueError(
            f"Minecraft control signal must be {expected_name!r} in the report directory"
        )
    if path.is_symlink() or path.exists():
        raise ValueError(f"refusing to reuse an existing Minecraft control signal: {path}")
    return path


def wait_for_control_signal(path, expected_value, timeout):
    if not math.isfinite(timeout) or timeout <= 0:
        raise ValueError("Minecraft control signal timeout must be finite and positive")
    path = Path(path)
    deadline = time.monotonic() + timeout
    expected_values = (
        (expected_value,) if isinstance(expected_value, str) else tuple(expected_value)
    )
    while time.monotonic() < deadline:
        if path.is_symlink():
            raise RuntimeError(f"Minecraft control signal must not be a symlink: {path}")
        if path.exists():
            if not path.is_file():
                raise RuntimeError(f"Minecraft control signal is not a regular file: {path}")
            signal_value = path.read_text(encoding="ascii")
            value = signal_value.removesuffix("\n")
            if signal_value != value + "\n" or value not in expected_values:
                raise RuntimeError(
                    f"Minecraft control signal {path.name!r} must contain one of "
                    f"{expected_values!r}"
                )
            return value
        time.sleep(0.02)
    raise TimeoutError(
        f"Minecraft did not receive control signal {expected_value!r} within {timeout:g}s"
    )


def attempt_crosshair_block_break(
    display,
    window,
    hold_seconds,
    *,
    release_signal_path=None,
    on_held=None,
):
    if not math.isfinite(hold_seconds) or not 0.1 <= hold_seconds <= 5.0:
        raise ValueError("crosshair block-break hold must be between 0.1 and 5 seconds")
    environment = client_input_environment(display)
    focus_private_minecraft_window(environment, window)
    subprocess.run(["xdotool", "mousedown", "--clearmodifiers", "1"], env=environment, check=True)
    started = time.monotonic()
    try:
        if on_held is not None:
            on_held()
        if release_signal_path is None:
            time.sleep(hold_seconds)
        else:
            wait_for_control_signal(release_signal_path, "release", hold_seconds)
    finally:
        subprocess.run(["xdotool", "mouseup", "1"], env=environment, check=True)
    return {
        "status": "INPUT_SENT_OUTCOME_UNVERIFIED",
        "input": "left mouse held at the Minecraft crosshair",
        "windowId": window,
        "holdSeconds": round(time.monotonic() - started, 3),
        "releaseControlledByServerReadback": release_signal_path is not None,
        "privateDisplay": display,
        "hostDesktopRoutesPresent": False,
    }


def attempt_crosshair_block_place(display, window):
    environment = client_input_environment(display)
    focus_private_minecraft_window(environment, window)
    subprocess.run(
        ["xdotool", "click", "--clearmodifiers", "3"],
        env=environment,
        check=True,
    )
    return {
        "status": "INPUT_SENT_OUTCOME_UNVERIFIED",
        "input": "single right click at the Minecraft crosshair",
        "windowId": window,
        "privateDisplay": display,
        "hostDesktopRoutesPresent": False,
    }


def attempt_crosshair_entity_attack(display, window):
    environment = client_input_environment(display)
    focus_private_minecraft_window(environment, window)
    subprocess.run(
        ["xdotool", "click", "--clearmodifiers", "1"],
        env=environment,
        check=True,
    )
    return {
        "status": "INPUT_SENT_OUTCOME_UNVERIFIED",
        "input": "single left click at the Minecraft crosshair",
        "windowId": window,
        "privateDisplay": display,
        "hostDesktopRoutesPresent": False,
    }


def walk_forward_private_window(display, window, hold_seconds):
    if not math.isfinite(hold_seconds) or not 0.05 <= hold_seconds <= 2.0:
        raise ValueError("private Minecraft forward-walk input must be between 0.05 and 2 seconds")
    environment = client_input_environment(display)
    focus_private_minecraft_window(environment, window)
    subprocess.run(
        ["xdotool", "keydown", "--clearmodifiers", "w"],
        env=environment,
        check=True,
    )
    try:
        time.sleep(hold_seconds)
    finally:
        subprocess.run(["xdotool", "keyup", "w"], env=environment, check=True)
    return {
        "status": "INPUT_SENT_OUTCOME_UNVERIFIED",
        "input": "forward movement key held inside private Minecraft window",
        "windowId": window,
        "holdSeconds": hold_seconds,
        "privateDisplay": display,
        "hostDesktopRoutesPresent": False,
    }


def await_collection_decision(decision_signal_path, walk_seconds):
    decision = wait_for_control_signal(decision_signal_path, ("walk", "skip"), 30)
    if decision == "walk" and walk_seconds <= 0:
        raise RuntimeError("Minecraft collection decision requested walking without a bounded duration")
    return decision


def capture_screenshot(display, screenshot_tool, path):
    executable = shutil.which(screenshot_tool)
    if executable is None:
        raise RuntimeError(f"Minecraft screenshot tool is unavailable: {screenshot_tool}")
    path = Path(path)
    if path.exists() or path.is_symlink():
        raise RuntimeError(f"refusing to overwrite a Minecraft screenshot: {path}")
    environment = private_x11_environment(os.environ, display)
    subprocess.run(
        [executable, "-root", "-silent", "-out", str(path)],
        env=environment,
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
        timeout=20,
    )
    if path.is_symlink() or not path.is_file() or path.stat().st_size > MAX_SCREENSHOT_BYTES:
        raise RuntimeError(f"Minecraft screenshot is not a bounded regular file: {path}")
    return sha256_file(path, max_bytes=MAX_SCREENSHOT_BYTES)


def atomic_report(path, report):
    path = Path(path)
    temporary = path.with_name(f".{path.name}.{os.getpid()}.tmp")
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_CLOEXEC", 0)
    descriptor = os.open(temporary, flags, 0o600)
    try:
        payload = (json.dumps(report, indent=2) + "\n").encode("utf-8")
        with os.fdopen(descriptor, "wb") as output:
            descriptor = -1
            output.write(payload)
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, path)
        directory_fd = os.open(path.parent, os.O_RDONLY | getattr(os, "O_DIRECTORY", 0))
        try:
            os.fsync(directory_fd)
        finally:
            os.close(directory_fd)
    finally:
        if descriptor >= 0:
            os.close(descriptor)
        temporary.unlink(missing_ok=True)


def run_probe(args):
    timeout = float(args.timeout)
    post_wait = float(args.post_connection_wait_seconds)
    pre_action_wait = float(getattr(args, "pre_action_wait_seconds", 0.0))
    post_chat_wait = float(getattr(args, "post_chat_wait_seconds", 0.0))
    post_place_wait = float(getattr(args, "post_place_wait_seconds", 0.0))
    attempt_block_place = bool(getattr(args, "attempt_crosshair_block_place", False))
    attempt_block_break = bool(args.attempt_crosshair_block_break)
    attempt_entity_attack = bool(getattr(args, "attempt_crosshair_entity_attack", False))
    has_physical_action = attempt_block_place or attempt_block_break or attempt_entity_attack
    collect_drop_forward_seconds = float(getattr(args, "collect_drop_forward_seconds", 0.0))
    chat_commands = validate_client_chat_commands(getattr(args, "chat_command", []))
    if not math.isfinite(timeout) or not MIN_TIMEOUT_SECONDS <= timeout <= MAX_TIMEOUT_SECONDS:
        raise ValueError(f"client timeout must be between {MIN_TIMEOUT_SECONDS} and {MAX_TIMEOUT_SECONDS} seconds")
    if not math.isfinite(post_wait) or not 0 <= post_wait <= 60:
        raise ValueError("post-connection render wait must be between 0 and 60 seconds")
    if not math.isfinite(pre_action_wait) or not 0 <= pre_action_wait <= 60:
        raise ValueError("pre-action wait must be between 0 and 60 seconds")
    if not math.isfinite(post_chat_wait) or not 0 <= post_chat_wait <= 60:
        raise ValueError("post-chat wait must be between 0 and 60 seconds")
    if not math.isfinite(post_place_wait) or not 0 <= post_place_wait <= MAX_TIMEOUT_SECONDS:
        raise ValueError(
            "client post-place wait must be between 0 and "
            f"{MAX_TIMEOUT_SECONDS:g} seconds"
        )
    if pre_action_wait and not has_physical_action:
        raise ValueError("pre-action wait requires a physical gameplay action")
    if post_chat_wait and not chat_commands:
        raise ValueError("post-chat wait requires at least one --chat-command")
    if post_place_wait and not attempt_block_place:
        raise ValueError("post-place wait requires --attempt-crosshair-block-place")
    if not math.isfinite(collect_drop_forward_seconds) or not 0 <= collect_drop_forward_seconds <= 2.0:
        raise ValueError("drop-collection forward movement must be between 0 and 2 seconds")
    if collect_drop_forward_seconds and not attempt_block_break:
        raise ValueError("drop-collection movement requires --attempt-crosshair-block-break")
    if attempt_block_place or attempt_block_break:
        if (
            type(args.break_aim_mouse_delta_y) is not int
            or not 1 <= args.break_aim_mouse_delta_y <= 128
        ):
            raise ValueError("crosshair downward mouse Y delta must be between 1 and 128 pixels")
    if attempt_block_break:
        if not math.isfinite(args.break_hold_seconds) or not 0.1 <= args.break_hold_seconds <= 5.0:
            raise ValueError("crosshair block-break hold must be between 0.1 and 5 seconds")
    if attempt_block_break or attempt_entity_attack:
        if (
            not math.isfinite(args.post_action_wait_seconds)
            or not 0 <= args.post_action_wait_seconds <= MAX_TIMEOUT_SECONDS
        ):
            raise ValueError(
                "client post-action wait must be between 0 and "
                f"{MAX_TIMEOUT_SECONDS:g} seconds"
            )
    if attempt_entity_attack and (attempt_block_place or attempt_block_break):
        raise ValueError("entity attack must be run separately from a block action")
    if args.host != "127.0.0.1" or type(args.port) is not int or not 1 <= args.port <= 65535:
        raise ValueError("official-client probe is restricted to a valid 127.0.0.1 endpoint")

    report_path = Path(args.report).expanduser()
    if report_path.exists() or report_path.is_symlink():
        raise ValueError(f"refusing to overwrite a Minecraft report: {report_path}")
    report_path = report_path.resolve()
    report_directory = assert_persistent(report_path.parent, "report directory")
    action_start_signal = None
    if args.action_start_signal:
        if not has_physical_action:
            raise ValueError("an action-start signal requires a physical gameplay action")
        if pre_action_wait:
            raise ValueError("an action-start signal cannot be combined with a timed pre-action wait")
        action_start_signal = validate_control_signal_path(
            args.action_start_signal, report_directory, "action-start"
        )
    entity_attack_go_signal = None
    if args.entity_attack_go_signal:
        if not attempt_entity_attack:
            raise ValueError("an entity-attack go signal requires --attempt-crosshair-entity-attack")
        entity_attack_go_signal = validate_control_signal_path(
            args.entity_attack_go_signal, report_directory, "entity-attack-go"
        )
    break_release_signal = None
    collection_decision_signal = None
    collection_completion_signal = None
    collection_completion_signal_received = False
    if bool(args.break_release_signal) != bool(args.collection_decision_signal):
        raise ValueError("physical gameplay control requires both release and collection signals")
    if args.break_release_signal:
        if not args.attempt_crosshair_block_break:
            raise ValueError("physical gameplay control signals require a block-break attempt")
        break_release_signal = validate_control_signal_path(
            args.break_release_signal, report_directory, "break-release"
        )
        collection_decision_signal = validate_control_signal_path(
            args.collection_decision_signal, report_directory, "collection-decision"
        )
    if args.collection_completion_signal:
        if collection_decision_signal is None or not args.attempt_crosshair_block_break:
            raise ValueError("collection completion requires a server-synchronized block break")
        collection_completion_signal = validate_control_signal_path(
            args.collection_completion_signal, report_directory, "collection-complete"
        )
    temp_directory = assert_persistent(args.temp_directory, "TMPDIR")
    cache_root = assert_persistent(args.cache_root, "official Minecraft cache")
    game_directory = assert_persistent(args.game_directory, "disposable Minecraft game directory")
    native_directory = assert_persistent(args.native_directory, "Minecraft native library directory")

    manifest_path = Path(args.process_group_manifest).resolve() if args.process_group_manifest else (
        report_directory / "m2-official-client-process-groups.txt"
    )
    if manifest_path.parent != report_directory:
        raise RuntimeError("Minecraft process-group manifest must be inside the report directory")
    if manifest_path.exists() or manifest_path.is_symlink():
        raise RuntimeError(f"refusing to overwrite the process-group manifest: {manifest_path}")
    manifest_path.open("x", encoding="ascii").close()

    screenshot_path = report_directory / "m2-headless-official-client.xwd"
    client_log_path = game_directory / "logs" / "latest.log"
    xvfb_log_path = report_directory / "m2-headless-official-client-xvfb.log"
    host_display = os.environ.get("DISPLAY")
    host_wayland_was_set = bool(os.environ.get("WAYLAND_DISPLAY"))
    xvfb = None
    display = None
    client = None
    window_title = None
    connection_marker = None
    screenshot_hash = None
    before_action_screenshot_path = None
    before_action_screenshot_hash = None
    before_place_screenshot_path = None
    before_place_screenshot_hash = None
    after_place_screenshot_path = None
    after_place_screenshot_hash = None
    client_mouse_capture = None
    client_chat_command_results = []
    client_placement = None
    client_action = None
    client_entity_action = None
    action_start_signal_received = False
    entity_attack_go_signal_received = False
    client_collection_movement = None
    client_isolation = None
    client_options = None
    egress_guard = None
    egress_events = None
    cleanup_errors = []
    failure = None
    client_log_hash = None
    client_log_bytes = None
    client_http_401_observed = False
    openal_no_output_observed = False
    prepared = None
    xvfb_isolation_verified = False
    try:
        prepared = prepare_official_client(cache_root, native_directory, progress=lambda item: print(item, flush=True))
        egress_guard = compile_loopback_egress_guard(
            report_directory / "m2-loopback-egress-guard.so"
        )
        command = launch_command(
            jdk17_home=args.jdk17_home,
            cache_root=cache_root,
            game_directory=game_directory,
            temp_directory=temp_directory,
            native_directory=native_directory,
            version=prepared["version"],
            artifact_paths=prepared["artifactPaths"],
            client_jar=prepared["clientJarPath"],
            username=args.username,
            host=args.host,
            port=args.port,
            width=args.width,
            height=args.height,
        )
        client_options = initialize_client_game_directory(game_directory)

        xvfb, display = start_private_xvfb(xvfb_log_path, manifest_path=manifest_path)
        assert_private_display(display, host_display)
        assert_private_xvfb_process(display, xvfb)
        xvfb_isolation_verified = True
        client_environment = isolated_client_environment(
            os.environ, display, temp_directory, egress_guard["libraryPath"]
        )
        if client_environment.get("WAYLAND_DISPLAY") or client_environment.get("XDG_RUNTIME_DIR"):
            raise RuntimeError("private client environment still has a host Wayland/session route")

        game_log_output = report_directory / "m2-headless-official-client-process.log"
        with game_log_output.open("xb") as output:
            client = spawn_registered_process_group(
                command,
                manifest_path,
                cwd=game_directory,
                env=client_environment,
                stdout=output,
                stderr=subprocess.STDOUT,
            )
        client_isolation = assert_isolated_client_process(
            client,
            Path(args.jdk17_home).resolve(strict=True) / "bin" / "java",
            display,
            temp_directory,
            native_directory,
            egress_guard["libraryPath"],
        )

        window_title = wait_for_window(display, client, timeout)
        connection_marker = wait_for_connection(client_log_path, args.host, args.port, client, timeout)
        if post_wait:
            time.sleep(post_wait)
        if has_physical_action or chat_commands:
            helpers = load_client_helpers()
            window = helpers.find_minecraft_window(display)
            if window is None:
                raise RuntimeError("Minecraft window disappeared before the requested client input")
            client_chat_command_results = send_private_chat_commands(
                display, window, chat_commands
            )
            if chat_commands:
                print("M2_HEADLESS_CHAT_COMMANDS_SENT", flush=True)
            if has_physical_action and action_start_signal is not None:
                print("M2_HEADLESS_CLIENT_PRE_ACTION_READY", flush=True)
                wait_for_control_signal(action_start_signal, "start", timeout)
                action_start_signal_received = True
            elif has_physical_action and pre_action_wait:
                print("M2_HEADLESS_CLIENT_PRE_ACTION_READY", flush=True)
                time.sleep(pre_action_wait)
            if has_physical_action:
                if attempt_entity_attack:
                    before_action_screenshot_path = report_directory / "m2-official-client-before-action.xwd"
                    before_action_screenshot_hash = capture_screenshot(
                        display, args.screenshot_tool, before_action_screenshot_path
                    )
                client_mouse_capture = capture_private_minecraft_mouse(
                    display,
                    window,
                    button=3 if attempt_entity_attack or (attempt_block_break and not attempt_block_place) else 1,
                )
                client_aim = None
                if attempt_block_place or attempt_block_break:
                    client_aim = aim_crosshair_at_nearby_ground(
                        display, window, args.break_aim_mouse_delta_y
                    )
                if attempt_block_place:
                    before_place_screenshot_path = report_directory / "m2-official-client-before-place.xwd"
                    before_place_screenshot_hash = capture_screenshot(
                        display, args.screenshot_tool, before_place_screenshot_path
                    )
                    client_placement = attempt_crosshair_block_place(display, window)
                    client_placement["mouseCapture"] = client_mouse_capture
                    client_placement["aim"] = client_aim
                    print("M2_HEADLESS_CLIENT_PLACE_INPUT_SENT", flush=True)
                    if post_place_wait:
                        time.sleep(post_place_wait)
                    after_place_screenshot_path = report_directory / "m2-official-client-after-place.xwd"
                    after_place_screenshot_hash = capture_screenshot(
                        display, args.screenshot_tool, after_place_screenshot_path
                    )
                if attempt_block_break:
                    before_action_screenshot_path = report_directory / "m2-official-client-before-action.xwd"
                    before_action_screenshot_hash = capture_screenshot(
                        display, args.screenshot_tool, before_action_screenshot_path
                    )
                    client_action = attempt_crosshair_block_break(
                        display,
                        window,
                        args.break_hold_seconds,
                        release_signal_path=break_release_signal,
                        on_held=(
                            lambda: print(
                                "M2_HEADLESS_CLIENT_ACTION_INPUT_HELD", flush=True
                            )
                        )
                        if break_release_signal is not None
                        else None,
                    )
                    client_action["mouseCapture"] = client_mouse_capture
                    client_action["aim"] = client_aim
                    print("M2_HEADLESS_CLIENT_ACTION_INPUT_SENT", flush=True)
                    if args.post_action_wait_seconds:
                        time.sleep(args.post_action_wait_seconds)
                    if collection_decision_signal is not None:
                        collection_decision = await_collection_decision(
                            collection_decision_signal,
                            collect_drop_forward_seconds,
                        )
                        if collection_decision == "walk":
                            client_collection_movement = walk_forward_private_window(
                                display, window, collect_drop_forward_seconds
                            )
                            print(
                                "M2_HEADLESS_CLIENT_COLLECTION_INPUT_SENT", flush=True
                            )
                        else:
                            client_collection_movement = {
                                "status": "SKIPPED_SERVER_CONFIRMED_INVENTORY",
                                "inputSent": False,
                                "privateDisplay": display,
                                "hostDesktopRoutesPresent": False,
                            }
                            print(
                                "M2_HEADLESS_CLIENT_COLLECTION_SKIPPED", flush=True
                            )
                        if collection_completion_signal is not None:
                            wait_for_control_signal(collection_completion_signal, "complete", 30)
                            collection_completion_signal_received = True
                            print(
                                "M2_HEADLESS_CLIENT_COLLECTION_COMPLETE_SIGNAL_RECEIVED",
                                flush=True,
                            )
                    elif collect_drop_forward_seconds:
                        client_collection_movement = walk_forward_private_window(
                            display, window, collect_drop_forward_seconds
                        )
                        print("M2_HEADLESS_CLIENT_COLLECTION_INPUT_SENT", flush=True)
                if attempt_entity_attack:
                    if entity_attack_go_signal is not None:
                        print("M2_HEADLESS_CLIENT_ENTITY_ATTACK_READY", flush=True)
                        wait_for_control_signal(entity_attack_go_signal, "go", timeout)
                        entity_attack_go_signal_received = True
                    client_entity_action = attempt_crosshair_entity_attack(display, window)
                    client_entity_action["mouseCapture"] = client_mouse_capture
                    print("M2_HEADLESS_CLIENT_ENTITY_ATTACK_INPUT_SENT", flush=True)
                    if args.post_action_wait_seconds:
                        time.sleep(args.post_action_wait_seconds)
            elif post_chat_wait:
                time.sleep(post_chat_wait)
        screenshot_hash = capture_screenshot(display, args.screenshot_tool, screenshot_path)
    except BaseException as error:
        failure = f"{type(error).__name__}: {error}"
        print(f"M2_OFFICIAL_CLIENT_FAILURE {failure}", flush=True)
    finally:
        if client is not None:
            try:
                stop_client_process(client)
            except Exception as error:
                cleanup_errors.append(f"Minecraft process cleanup: {type(error).__name__}: {error}")
        try:
            egress_events = loopback_egress_guard_events(
                report_directory / "m2-headless-official-client-process.log"
            )
        except Exception as error:
            cleanup_errors.append(f"loopback egress guard evidence: {type(error).__name__}: {error}")
        if xvfb is not None:
            try:
                stop_private_xvfb(xvfb)
            except Exception as error:
                cleanup_errors.append(f"Xvfb cleanup: {type(error).__name__}: {error}")
        try:
            if client_log_path.is_file() and not client_log_path.is_symlink():
                client_log_bytes = client_log_path.stat().st_size
                if client_log_bytes <= MAX_LOG_HASH_BYTES:
                    client_log_contents = client_log_path.read_bytes()
                    client_log_hash = sha256_file(client_log_path, max_bytes=MAX_LOG_HASH_BYTES)
                    openal_no_output_observed = (
                        b"OpenAL initialized on device No Output" in client_log_contents
                    )
                    client_http_401_observed = b"Status: 401" in client_log_contents
        except Exception as error:
            cleanup_errors.append(f"Minecraft log hash: {type(error).__name__}: {error}")

    if cleanup_errors and failure is None:
        failure = "; ".join(cleanup_errors)
    elif cleanup_errors:
        failure = f"{failure}; cleanup: {'; '.join(cleanup_errors)}"
    minecraft_blocked_events = (
        blocked_guard_events_for_process(egress_events, client.pid)
        if client is not None and egress_events is not None
        else []
    )
    minecraft_blocked_count = (
        egress_events["blockedAttemptCountsByPid"].get(str(client.pid), 0)
        if client is not None and egress_events is not None
        else 0
    )
    if failure is None and client_isolation is not None and not openal_no_output_observed:
        failure = "Minecraft did not log OpenAL initialization on the No Output device"
    if failure is None and (egress_guard is None or egress_events is None):
        failure = "Minecraft loopback egress guard build or runtime evidence is missing"
    if failure is None and client is not None and client.pid not in egress_events["activeProcessIds"]:
        failure = "Minecraft's JVM PID did not emit the pinned loopback egress guard active marker"
    if failure is None and minecraft_blocked_count < 1:
        failure = "Minecraft's JVM PID did not emit a pinned loopback egress guard blocked event"
    if failure is None and client_http_401_observed:
        failure = "Minecraft received an HTTP 401, so the offline client attempted an external authentication request"
    report = {
        "schemaVersion": 1,
        "capturedAtUtc": datetime.now(timezone.utc).isoformat(),
        "minecraft": "1.20.1",
        "protocol": 763,
        "clientType": "official Mojang client, direct Java launch",
        "authentication": "offline synthetic identity",
        "playerName": args.username,
        "playerUuid": offline_player_uuid(args.username),
        "serverAddress": f"{args.host}:{args.port}",
        "clientWindowTitle": window_title,
        "connectionLogMarker": connection_marker,
        "connectionAttemptObserved": window_title is not None,
        "clientConnectionObserved": connection_marker is not None,
        "realClientLoginAndWorldLoadPassed": False,
        "visualWorldLoadReview": "REQUIRED",
        "screenshot": str(screenshot_path) if screenshot_path.is_file() else None,
        "screenshotSha256": screenshot_hash,
        "beforeActionScreenshot": (
            str(before_action_screenshot_path)
            if before_action_screenshot_path is not None
            else None
        ),
        "beforeActionScreenshotSha256": before_action_screenshot_hash,
        "beforePlaceScreenshot": (
            str(before_place_screenshot_path)
            if before_place_screenshot_path is not None
            else None
        ),
        "beforePlaceScreenshotSha256": before_place_screenshot_hash,
        "afterPlaceScreenshot": (
            str(after_place_screenshot_path)
            if after_place_screenshot_path is not None
            else None
        ),
        "afterPlaceScreenshotSha256": after_place_screenshot_hash,
        "clientChatCommands": client_chat_command_results,
        "clientPlacement": client_placement,
        "clientAction": client_action,
        "clientEntityAction": client_entity_action,
        "actionStartSignal": {
            "path": str(action_start_signal),
            "received": action_start_signal_received,
        } if action_start_signal is not None else None,
        "entityAttackGoSignal": {
            "path": str(entity_attack_go_signal),
            "received": entity_attack_go_signal_received,
        } if entity_attack_go_signal is not None else None,
        "clientCollectionMovement": client_collection_movement,
        "collectionCompletionSignal": {
            "path": str(collection_completion_signal),
            "received": collection_completion_signal_received,
        } if collection_completion_signal is not None else None,
        "clientLogSha256": client_log_hash,
        "clientLogBytes": client_log_bytes,
        "clientLogPath": str(client_log_path) if client_log_path.is_file() else None,
        "clientOptions": client_options,
        "openalNoOutputObserved": openal_no_output_observed,
        "privateDisplay": display,
        "desktopFocusSafety": "UNVERIFIED",
        "privateXvfbProcessVerified": xvfb_isolation_verified,
        "privateDisplayIsolationVerified": xvfb_isolation_verified and client_isolation is not None,
        "privateXvfbPid": xvfb.pid if xvfb is not None else None,
        "hostDisplayWasSet": host_display is not None,
        "hostWaylandWasSet": host_wayland_was_set,
        "clientDisplayIsolation": client_isolation,
        "audioDisabled": bool(
            client_isolation
            and client_isolation["audioDisabled"]
            and client_options
            and client_options["settings"].get("soundCategory_master") == "0.0"
            and openal_no_output_observed
        ),
        "loopbackEgressGuard": {
            "enforcement": "LD_PRELOAD libc socket interposer in the pinned official Minecraft JVM",
            "sourceSha256": egress_guard["sourceSha256"] if egress_guard else None,
            "libraryPath": egress_guard["libraryPath"] if egress_guard else None,
            "librarySha256": egress_guard["librarySha256"] if egress_guard else None,
            "compiler": egress_guard["compiler"] if egress_guard else None,
            "compileFlags": egress_guard["compileFlags"] if egress_guard else None,
            "loadedInClientProcess": bool(
                client_isolation and client_isolation["loopbackEgressGuardVerified"]
            ),
            "activeMarkerCount": egress_events["activeMarkerCount"] if egress_events else 0,
            "activeProcessIds": egress_events["activeProcessIds"] if egress_events else [],
            "activeInMinecraftJvm": bool(
                client and egress_events and client.pid in egress_events["activeProcessIds"]
            ),
            "blockedExternalAttemptCount": minecraft_blocked_count,
            "blockedExternalAttemptProcessIds": (
                [client.pid] if client is not None and minecraft_blocked_count else []
            ),
            "blockedExternalAttempts": minecraft_blocked_events,
            "blockedAttemptCountsByPid": (
                egress_events["blockedAttemptCountsByPid"] if egress_events else {}
            ),
            "unattributedBlockedAttemptCount": (
                egress_events["unattributedBlockedAttemptCount"] if egress_events else 0
            ),
            "eventLogSha256": egress_events["logSha256"] if egress_events else None,
            "eventLogBytes": egress_events["logBytes"] if egress_events else None,
            "externalHttp401Observed": client_http_401_observed,
        },
        "prismUsed": False,
        "desktopActivationRoutesPassedToClient": False,
        "officialVersionMetadataSha1": prepared["versionMetadataSha1"] if prepared else None,
        "officialClientJarSha256": prepared["clientJarSha256"] if prepared else None,
        "officialAssetIndex": prepared["assetIndex"] if prepared else None,
        "officialAssetCount": prepared["assetCount"] if prepared else None,
        "officialLibraryCount": prepared["libraryCount"] if prepared else None,
        "failure": failure,
        "cleanupErrors": cleanup_errors,
    }
    atomic_report(report_path, report)
    if (
        failure is not None
        or not report["privateXvfbProcessVerified"]
        or not report["privateDisplayIsolationVerified"]
        or not report["clientConnectionObserved"]
        or not report["audioDisabled"]
        or not report["loopbackEgressGuard"]["loadedInClientProcess"]
        or not report["loopbackEgressGuard"]["activeInMinecraftJvm"]
        or report["loopbackEgressGuard"]["blockedExternalAttemptCount"] < 1
        or client is None
        or client.pid not in report["loopbackEgressGuard"]["blockedExternalAttemptProcessIds"]
        or report["loopbackEgressGuard"]["externalHttp401Observed"]
        or not report["screenshot"]
    ):
        raise RuntimeError(f"headless official Minecraft client probe failed; report={report_path}; {failure}")
    print(f"M2_HEADLESS_OFFICIAL_CLIENT_CAPTURED report={report_path}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--jdk17-home", type=Path, required=True)
    parser.add_argument("--cache-root", type=Path, required=True)
    parser.add_argument("--game-directory", type=Path, required=True)
    parser.add_argument("--native-directory", type=Path, required=True)
    parser.add_argument("--temp-directory", type=Path, required=True)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--process-group-manifest", type=Path)
    parser.add_argument("--username", default="RSFabricM2")
    parser.add_argument("--width", type=int, default=1280)
    parser.add_argument("--height", type=int, default=720)
    parser.add_argument("--timeout", type=float, default=240)
    parser.add_argument("--post-connection-wait-seconds", type=float, default=12)
    parser.add_argument("--pre-action-wait-seconds", type=float, default=0)
    parser.add_argument("--post-chat-wait-seconds", type=float, default=0)
    parser.add_argument("--post-place-wait-seconds", type=float, default=0)
    parser.add_argument("--collect-drop-forward-seconds", type=float, default=0)
    parser.add_argument(
        "--break-release-signal",
        type=Path,
        help="wait for a server-side target-block readback before releasing the held left mouse",
    )
    parser.add_argument(
        "--collection-decision-signal",
        type=Path,
        help="wait for the server-side inventory readback to choose bounded movement or no movement",
    )
    parser.add_argument(
        "--collection-completion-signal",
        type=Path,
        help="remain connected until the server confirms the post-collection inventory readback",
    )
    parser.add_argument(
        "--attempt-crosshair-block-place",
        action="store_true",
        help="send one right click inside private Xvfb and retain pre/post placement screenshots",
    )
    parser.add_argument(
        "--attempt-crosshair-block-break",
        action="store_true",
        help="send a bounded left-mouse hold inside private Xvfb and retain before/after screenshots; target and server-side success still require confirmation",
    )
    parser.add_argument(
        "--attempt-crosshair-entity-attack",
        action="store_true",
        help="send one left click at the crosshair inside private Xvfb; the server must confirm the target entity changed",
    )
    parser.add_argument(
        "--action-start-signal",
        type=Path,
        help="wait for an atomic 'start' signal in this client's report directory before its physical action",
    )
    parser.add_argument(
        "--entity-attack-go-signal",
        type=Path,
        help="after the pre-attack screenshot, wait for an atomic 'go' signal before sending the attack click",
    )
    parser.add_argument(
        "--chat-command",
        action="append",
        default=[],
        help="send one bounded slash command through the focused window on the private Minecraft display before the physical action; repeat up to four times",
    )
    parser.add_argument("--break-aim-mouse-delta-y", type=int, default=35)
    parser.add_argument("--break-hold-seconds", type=float, default=1.5)
    parser.add_argument("--post-action-wait-seconds", type=float, default=3.0)
    parser.add_argument("--screenshot-tool", default="xwd")
    args = parser.parse_args()
    try:
        run_probe(args)
    except Exception as error:
        print(f"M2_HEADLESS_OFFICIAL_CLIENT_ERROR {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error


if __name__ == "__main__":
    main()

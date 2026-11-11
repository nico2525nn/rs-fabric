#!/usr/bin/env python3
"""Run three real Prism GUI client cycles on a private display against Fabric."""

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import uuid
import zipfile


ROOT = Path(__file__).resolve().parents[1]
SCRIPT_DIRECTORY = ROOT / "scripts"
if str(SCRIPT_DIRECTORY) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIRECTORY))
from private_xvfb import (
    assert_private_display,
    flatpak_private_display_command,
    find_host_process_id,
    inspect_private_process_environment,
    isolated_flatpak_display_options,
    parse_pid_namespace_marker,
    private_display_environment,
    private_x11_environment,
    prism_background_launch_options,
    start_private_xvfb,
    stop_private_xvfb,
)
from private_prism import prism_filesystem_options, stage_private_prism_root
from process_group_registry import process_group_members, stop_process_group

BLOCK_RESET_ID = "minecraft:emerald_block"
BLOCK_ID = "minecraft:diamond_block"
BLOCK_OBSERVATION = "RS_FABRIC_M1_GUI_CLIENT_BLOCK_OBSERVED"
PLAYERDATA_PROBE_ITEM_ID = "minecraft:emerald"
PLAYERDATA_PROBE_ITEM_COUNT = 3
PRISM_INSTANCE_MARKER = ".rs-fabric-goal-m1-instance"
PRISM_INSTANCE_MARKER_CONTENT = "rs-fabric-goal-m1-client-instance-v1\n"


def parse_instance_general_settings(contents):
    settings = {}
    section = None
    general_section_seen = False
    for line_number, line in enumerate(contents.splitlines(), start=1):
        entry = line.strip()
        if not entry or entry.startswith("#") or entry.startswith(";"):
            continue
        if entry.startswith("["):
            if not entry.endswith("]"):
                raise ValueError(f"malformed Prism instance section at line {line_number}")
            section = entry[1:-1]
            if section == "General":
                if general_section_seen:
                    raise ValueError("Prism instance contains multiple [General] sections")
                general_section_seen = True
            continue
        if section != "General":
            continue
        key, separator, value = entry.partition("=")
        if not separator:
            continue
        key = key.strip()
        if key in settings:
            raise ValueError(f"Prism instance [General] repeats {key!r}")
        settings[key] = value.strip()
    return settings


def load_full_java_smoke():
    script = ROOT / "scripts" / "m1-full-java-smoke.py"
    spec = importlib.util.spec_from_file_location("m1_full_java_smoke", script)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load the installed-server smoke helpers from {script}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


smoke = load_full_java_smoke()
BLOCK_POSITION = smoke.BLOCK_POSITION
SERVER_BLOCK_CHANGE_TEXT = f"Changed the block at {', '.join(BLOCK_POSITION.split())}"


def find_minecraft_window(display):
    result = subprocess.run(
        ["xdotool", "search", "--onlyvisible", "--name", "Minecraft"],
        env=private_x11_environment(os.environ, display),
        check=False,
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        return None
    windows = [line.strip() for line in result.stdout.splitlines() if line.strip()]
    return windows[-1] if windows else None


def minecraft_window_process_id(display, window):
    result = subprocess.run(
        ["xdotool", "getwindowpid", window],
        env=private_x11_environment(os.environ, display),
        check=True,
        capture_output=True,
        text=True,
    )
    value = result.stdout.strip()
    if not value.isdecimal() or int(value) <= 0:
        raise RuntimeError("the Minecraft X11 window did not expose a valid owning process id")
    return int(value)


def wait_for_prism_process(pid_file, display, host_display, timeout=30):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            value = Path(pid_file).read_text(encoding="ascii").strip()
        except FileNotFoundError:
            time.sleep(0.05)
            continue
        try:
            namespace_pid, namespace_inode = parse_pid_namespace_marker(value)
        except (TypeError, ValueError):
            raise RuntimeError("the private Prism wrapper wrote an invalid process id")
        pid = find_host_process_id(
            namespace_pid, "prism", namespace_inode=namespace_inode
        )
        if pid is None:
            time.sleep(0.05)
            continue
        report = inspect_private_process_environment(pid, display, host_display)
        report["flatpakNamespacePid"] = namespace_pid
        report["flatpakPidNamespaceInode"] = namespace_inode
        return report
    raise TimeoutError("the private Flatpak wrapper did not exec Prism within the bounded startup window")


def wait_for_minecraft_window(
    display,
    timeout=180,
    launcher_process=None,
    host_display=None,
    prism_pid_namespace_inode=None,
):
    deadline = time.monotonic() + timeout
    successful_handoff_deadline = None
    while time.monotonic() < deadline:
        window = find_minecraft_window(display)
        if window:
            title = subprocess.run(
                ["xdotool", "getwindowname", window],
                env=private_x11_environment(os.environ, display),
                check=True,
                capture_output=True,
                text=True,
            ).stdout.strip()
            if "Minecraft" not in title:
                raise RuntimeError(f"the detected GUI client window is not Minecraft: {title!r}")
            namespace_pid = minecraft_window_process_id(display, window)
            pid = find_host_process_id(
                namespace_pid, "java", namespace_inode=prism_pid_namespace_inode
            )
            if pid is None:
                raise RuntimeError("cannot map the Minecraft window owner to its host process")
            process_environment = inspect_private_process_environment(pid, display, host_display)
            process_environment["flatpakNamespacePid"] = namespace_pid
            process_environment["flatpakPidNamespaceInode"] = prism_pid_namespace_inode
            return window, title, process_environment
        if launcher_process is not None:
            exit_status = launcher_process.poll()
            if exit_status is not None:
                if exit_status != 0:
                    raise RuntimeError(
                        "Prism launcher exited with status "
                        f"{exit_status} before the Minecraft window appeared"
                    )
                if successful_handoff_deadline is None:
                    successful_handoff_deadline = min(deadline, time.monotonic() + 30)
                elif time.monotonic() >= successful_handoff_deadline:
                    raise TimeoutError(
                        "Prism accepted the launch request but no Minecraft window appeared within 30 seconds"
                    )
        time.sleep(0.25)
    raise TimeoutError("the Prism-launched Minecraft GUI window did not appear")


def send_client_command(display, command):
    window = find_minecraft_window(display)
    if window is None:
        raise RuntimeError("cannot send a Minecraft command because its GUI window is absent")
    env = private_x11_environment(os.environ, display)
    subprocess.run(["xdotool", "windowfocus", "--sync", window], env=env, check=True)
    subprocess.run(["xdotool", "key", "--clearmodifiers", "t"], env=env, check=True)
    time.sleep(0.25)
    subprocess.run(
        ["xdotool", "type", "--clearmodifiers", "--delay", "2", "--", command],
        env=env,
        check=True,
    )
    subprocess.run(["xdotool", "key", "Return"], env=env, check=True)
    # Allow the client to close its chat screen and process the server response
    # before the next command is sent through the same focused window.
    time.sleep(0.5)


def capture_gui_screenshot(display, screenshot_tool, path):
    if not screenshot_tool:
        return None
    subprocess.run(
        [screenshot_tool, "-root", "-silent", "-out", str(path)],
        env=private_x11_environment(os.environ, display),
        check=True,
    )
    return str(path)


def wait_for_server_line(server, marker, timeout=20):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if any(marker in line for line in server.lines):
            return
        if server.process.poll() is not None:
            raise RuntimeError(f"server exited before emitting client evidence {marker!r}")
        time.sleep(0.05)
    raise TimeoutError(f"Minecraft server did not emit client evidence {marker!r}")


def close_minecraft_window(display, timeout=30):
    env = private_x11_environment(os.environ, display)
    window = find_minecraft_window(display)
    if window is None:
        return
    subprocess.run(["xdotool", "windowfocus", "--sync", window], env=env, check=False)
    subprocess.run(["xdotool", "key", "--clearmodifiers", "alt+F4"], env=env, check=False)
    deadline = time.monotonic() + min(timeout, 3)
    while time.monotonic() < deadline:
        if find_minecraft_window(display) is None:
            return
        time.sleep(0.25)
    # Xvfb smoke runs have no window manager to translate Alt+F4 into a close
    # request. Send the X11 WM_DELETE_WINDOW request directly as the GUI fallback.
    window = find_minecraft_window(display)
    if window is None:
        return
    subprocess.run(["xdotool", "windowclose", window], env=env, check=False)
    deadline = time.monotonic() + max(timeout - 3, 1)
    while time.monotonic() < deadline:
        if find_minecraft_window(display) is None:
            return
        time.sleep(0.25)
    raise TimeoutError("Minecraft GUI client did not close after the server stopped")


def active_prism_minecraft_profile_identity(prism_root):
    accounts_path = prism_root / "accounts.json"
    try:
        accounts = json.loads(accounts_path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as error:
        raise RuntimeError("cannot read Prism account profile metadata") from error
    active = [account for account in accounts.get("accounts", []) if account.get("active")]
    if len(active) != 1 or active[0].get("type") != "MSA":
        raise RuntimeError("GUI acceptance requires one existing active Microsoft account in Prism")
    profile = active[0].get("profile")
    if not isinstance(profile, dict):
        raise RuntimeError("the active Prism Microsoft account has no Minecraft profile")
    name = profile.get("name")
    profile_id = profile.get("id")
    if not isinstance(name, str) or not re.fullmatch(r"[A-Za-z0-9_]{3,16}", name):
        raise RuntimeError("the active Prism Minecraft profile has an invalid player name")
    try:
        profile_uuid = str(uuid.UUID(profile_id))
    except (TypeError, ValueError, AttributeError) as error:
        raise RuntimeError("the active Prism Minecraft profile has an invalid profile ID") from error
    return name, profile_uuid


def active_prism_minecraft_profile(prism_root):
    return active_prism_minecraft_profile_identity(prism_root)[0]


def java_session_player_uuid(player_name, profile_uuid, *, online_mode):
    if online_mode:
        return uuid.UUID(profile_uuid)
    return smoke.offline_player_uuid(player_name)


def java_online_login_marker(player_name, profile_uuid):
    return f"UUID of player {player_name} is {uuid.UUID(profile_uuid)}"


def sha256_uuid(player_uuid):
    return hashlib.sha256(str(player_uuid).encode("ascii")).hexdigest()


def playerdata_inventory_probe_commands(cycle):
    if cycle not in (1, 2, 3):
        raise ValueError("playerdata inventory probe supports exactly three client cycles")
    nbt_match = f'Inventory[{{id:"{PLAYERDATA_PROBE_ITEM_ID}",Count:{PLAYERDATA_PROBE_ITEM_COUNT}b}}]'
    if cycle == 1:
        marker = "RS_FABRIC_M1_PLAYERDATA_INVENTORY_SEEDED"
        return [
            "/clear @s",
            f"/give @s {PLAYERDATA_PROBE_ITEM_ID} {PLAYERDATA_PROBE_ITEM_COUNT}",
            f"/execute if data entity @s {nbt_match} run say {marker}",
        ], marker
    marker = f"RS_FABRIC_M1_PLAYERDATA_INVENTORY_RESTORED_AFTER_RESTART_{cycle}"
    return [f"/execute if data entity @s {nbt_match} run say {marker}"], marker


def stop_launcher_processes(processes):
    failures = []
    for process in processes:
        try:
            stop_process_group(process, timeout=10)
        except (OSError, subprocess.TimeoutExpired, TimeoutError) as error:
            failures.append((process.pid, error))
    if failures:
        process_id, error = failures[0]
        raise RuntimeError(
            f"failed to stop {len(failures)} Prism launcher process group(s); "
            f"first failure was group {process_id}: {type(error).__name__}"
        ) from error


def stop_launcher_process(process, processes):
    """Reap one completed cycle before another Flatpak PID namespace starts."""
    stop_launcher_processes([process])
    processes.remove(process)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--server-directory", type=Path, required=True)
    parser.add_argument("--runtime-artifacts", type=Path, required=True)
    parser.add_argument("--fabric-api-jar", type=Path, required=True)
    parser.add_argument("--jdk17-home", type=Path, required=True)
    parser.add_argument("--temp-directory", type=Path, required=True)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--prism-root", type=Path, required=True, help="existing Prism application data root")
    parser.add_argument("--prism-instance", required=True, help="dedicated Minecraft 1.20.1 Prism instance ID")
    parser.add_argument("--prism-app-id", default="org.prismlauncher.PrismLauncher")
    parser.add_argument(
        "--prism-player-name",
        default=None,
        help="optional assertion that the active licensed Prism profile has this name",
    )
    parser.add_argument(
        "--java-online-auth",
        action="store_true",
        help="require the licensed Prism client to authenticate directly to Java online-mode",
    )
    parser.add_argument(
        "--verify-playerdata-reload",
        action="store_true",
        help="seed an emerald stack and require a matching Count:3b stack after same-world server restarts",
    )
    parser.add_argument("--flatpak", default="flatpak", help="Flatpak command used to launch Prism")
    parser.add_argument("--screenshot-tool", default="", help="optional xwd executable used to save GUI evidence")
    args = parser.parse_args()

    if os.name != "posix" or not Path("/proc").is_dir():
        raise RuntimeError("this installed-server GUI integration smoke currently requires Linux")
    for executable in ("xdotool", args.flatpak, "Xvfb"):
        if shutil.which(executable) is None:
            raise RuntimeError(f"required client-test executable is not on PATH: {executable}")
    if args.screenshot_tool and shutil.which(args.screenshot_tool) is None:
        raise RuntimeError(f"requested screenshot tool is not on PATH: {args.screenshot_tool}")
    runtime = args.runtime.resolve(strict=True)
    game_directory = args.server_directory.resolve(strict=True)
    artifacts = args.runtime_artifacts.resolve(strict=True)
    fabric_api_jar = args.fabric_api_jar.resolve(strict=True)
    jdk17_home = args.jdk17_home.resolve(strict=True)
    temp_directory = args.temp_directory.resolve()
    temp_directory.mkdir(parents=True, exist_ok=True)
    if temp_directory == Path("/tmp") or Path("/tmp") in temp_directory.parents:
        raise RuntimeError("test temporary files must stay on persistent storage, not /tmp")
    prism_root = args.prism_root.resolve(strict=True)
    prism_player_name, prism_profile_uuid = active_prism_minecraft_profile_identity(prism_root)
    if args.prism_player_name is not None and args.prism_player_name != prism_player_name:
        raise RuntimeError("requested Prism player name does not match the active licensed profile")
    prism_instance = prism_root / "instances" / args.prism_instance
    if not (prism_root / "accounts.json").is_file():
        raise RuntimeError("Prism root has no configured account list")
    for required in ("instance.cfg", "mmc-pack.json"):
        if not (prism_instance / required).is_file():
            raise RuntimeError(f"dedicated Prism instance is missing {required}: {prism_instance}")
    marker_path = prism_instance / PRISM_INSTANCE_MARKER
    if not marker_path.is_file() or marker_path.read_text(encoding="utf-8") != PRISM_INSTANCE_MARKER_CONTENT:
        raise RuntimeError(f"refusing to launch a Prism instance without the disposable-test marker: {prism_instance}")
    instance_settings = parse_instance_general_settings(
        (prism_instance / "instance.cfg").read_text(encoding="utf-8")
    )
    expected_java = jdk17_home / "bin" / "java"
    if (
        instance_settings.get("OverrideJavaLocation", "").lower() != "true"
        or Path(instance_settings.get("JavaPath", "")) != expected_java
        or not expected_java.is_file()
        or not os.access(expected_java, os.X_OK)
    ):
        raise RuntimeError("Prism instance must explicitly select the pinned Java 17 binary")
    pack = json.loads((prism_instance / "mmc-pack.json").read_text(encoding="utf-8"))
    versions = {
        item.get("version")
        for item in pack.get("components", [])
        if item.get("uid") == "net.minecraft"
    }
    if versions != {"1.20.1"}:
        raise RuntimeError(f"Prism instance must pin exactly Minecraft 1.20.1, got {versions!r}")
    if not game_directory.joinpath(smoke.FIXTURE_MARKER).is_file():
        raise RuntimeError(f"server fixture marker is missing: {game_directory}")
    if game_directory.joinpath(smoke.FIXTURE_MARKER).read_text(encoding="utf-8") != smoke.FIXTURE_MARKER_CONTENT:
        raise RuntimeError(f"server fixture marker has unexpected content: {game_directory}")
    eula_path = game_directory / "eula.txt"
    eula_before = eula_path.read_bytes()
    if b"eula=true" not in eula_before:
        raise RuntimeError("disposable test fixture must contain the operator's explicit eula=true")
    mods_directory = game_directory / "mods"
    if not mods_directory.is_dir() or mods_directory.is_symlink():
        raise RuntimeError("disposable fixture mods directory is missing or unsafe")

    with zipfile.ZipFile(fabric_api_jar) as archive:
        metadata = json.loads(archive.read("fabric.mod.json"))
    if metadata.get("id") != "fabric-api" or metadata.get("version") != smoke.FABRIC_API_VERSION:
        raise RuntimeError("pinned Fabric API fixture metadata does not match Minecraft 1.20.1")
    fabric_api_sha256 = smoke.stage_fixture_mod(
        fabric_api_jar,
        mods_directory,
        f"fabric-api-{smoke.FABRIC_API_VERSION}.jar",
        smoke.FABRIC_API_SHA256,
    )
    frontend_sha256 = smoke.stage_fixture_mod(
        artifacts / smoke.FRONTEND_MOD_FILENAME,
        mods_directory,
        smoke.FRONTEND_MOD_FILENAME,
    )

    port = smoke.free_loopback_port()
    world_name = f"m1-gui-{uuid.uuid4().hex[:12]}"
    smoke.set_properties(
        game_directory / "server.properties",
        {
            "level-name": world_name,
            "server-ip": "127.0.0.1",
            "server-port": str(port),
            "online-mode": str(args.java_online_auth).lower(),
            "enforce-secure-profile": "false",
            "spawn-protection": "0",
            "motd": "RS-Fabric M1 official GUI client smoke",
        },
    )
    player_uuid = java_session_player_uuid(
        prism_player_name,
        prism_profile_uuid,
        online_mode=args.java_online_auth,
    )
    (game_directory / "ops.json").write_text(
        json.dumps(
            [
                {
                    "uuid": str(player_uuid),
                    "name": prism_player_name,
                    "level": 4,
                    "bypassesPlayerLimit": False,
                }
            ],
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )
    expected_online_mode = f"online-mode={str(args.java_online_auth).lower()}"
    configured_properties = (game_directory / "server.properties").read_text(encoding="utf-8").splitlines()
    if expected_online_mode not in configured_properties:
        raise RuntimeError("the disposable Java server fixture does not match the requested authentication mode")

    server_environment = os.environ.copy()
    server_environment.pop("DISPLAY", None)
    server_environment.pop("WAYLAND_DISPLAY", None)
    server_environment.pop("XAUTHORITY", None)
    server_environment["RS_FABRIC_RUNTIME_ARTIFACTS_DIR"] = str(artifacts)
    server_environment["RS_FABRIC_JDK17_HOME"] = str(jdk17_home)
    server_environment["TMPDIR"] = str(temp_directory)
    server_command = [str(runtime), "--select-launch", str(game_directory)]
    launcher_environment = os.environ.copy()
    launcher_environment["TMPDIR"] = str(temp_directory)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    xvfb_log_path = args.report.parent / f"m1-private-xvfb-{uuid.uuid4().hex[:12]}.log"

    xvfb = None
    display = None
    launcher_processes = []
    runs = []
    active_server = None
    prism_data_temporary_directory = None
    private_prism_root = None
    try:
        prism_data_temporary_directory = tempfile.TemporaryDirectory(
            prefix="m1-prism-data-", dir=temp_directory
        )
        private_prism_root = stage_private_prism_root(
            prism_root,
            args.prism_instance,
            Path(prism_data_temporary_directory.name) / "data",
            prism_player_name,
        )
        host_display = os.environ.get("DISPLAY")
        xvfb, display = start_private_xvfb(xvfb_log_path)
        assert_private_display(display, host_display)
        launcher_environment = private_display_environment(launcher_environment, display, temp_directory)
        for cycle in range(1, 4):
            server = smoke.ServerRun(
                server_command,
                server_environment,
                ROOT,
                args.report.parent / f"m1-gui-server-run-{cycle}.log",
            )
            active_server = server
            server.wait_ready()
            smoke.ensure_probe_chunk_loaded(server, cycle)
            if not any("Loading Minecraft 1.20.1 with Fabric Loader" in line for line in server.lines):
                raise RuntimeError(f"real Fabric Loader did not appear; log={server.log_path}")
            if not any("SpongePowered MIXIN Subsystem Version=" in line for line in server.lines):
                raise RuntimeError(f"Mixin did not appear; log={server.log_path}")
            if not any("RS_FABRIC_EXECUTION_MODE_SELECTED mode=FULL_JAVA" in line for line in server.lines):
                raise RuntimeError(f"ordinary selector did not choose FULL_JAVA; log={server.log_path}")

            with socket.create_connection(("127.0.0.1", port), timeout=10) as status_socket:
                status_socket.settimeout(10)
                status = smoke.read_status(status_socket, port)
            if status.get("version", {}).get("protocol") != 763:
                raise RuntimeError(f"server did not report Minecraft protocol 763: {status}")

            command = [
                args.flatpak,
                "run",
                *isolated_flatpak_display_options(display),
                f"--filesystem={jdk17_home}",
                *prism_filesystem_options(prism_root, private_prism_root),
                f"--filesystem={temp_directory}",
            ]
            prism_pid_file = temp_directory / f"m1-prism-process-{cycle}.pid"
            prism_pid_file.unlink(missing_ok=True)
            command.extend(
                flatpak_private_display_command(
                    display,
                    args.prism_app_id,
                    (
                        "/app/bin/prismlauncher",
                        *prism_background_launch_options(
                            private_prism_root,
                            args.prism_instance,
                            f"127.0.0.1:{port}",
                            prism_player_name,
                        ),
                    ),
                    pid_file=prism_pid_file,
                )
            )
            launcher = subprocess.Popen(
                command,
                env=launcher_environment,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
            launcher_processes.append(launcher)
            try:
                prism_process_environment = wait_for_prism_process(
                    prism_pid_file, display, host_display
                )
            finally:
                prism_pid_file.unlink(missing_ok=True)
            window, title, minecraft_process_environment = wait_for_minecraft_window(
                display,
                timeout=300,
                launcher_process=launcher,
                host_display=host_display,
                prism_pid_namespace_inode=prism_process_environment[
                    "flatpakPidNamespaceInode"
                ],
            )
            wait_for_server_line(server, f"{prism_player_name} joined the game", timeout=60)
            if args.java_online_auth:
                wait_for_server_line(
                    server,
                    java_online_login_marker(prism_player_name, prism_profile_uuid),
                    timeout=60,
                )
            time.sleep(5)
            joined_screenshot = capture_gui_screenshot(
                display,
                args.screenshot_tool,
                args.report.parent / f"m1-prism-client-cycle-{cycle}-joined.xwd",
            )
            print(f"M1_GUI_CLIENT_JOINED cycle={cycle} screenshot={joined_screenshot}")

            chat_marker = f"RS_FABRIC_M1_GUI_INPUT_READY_{cycle}"
            send_client_command(display, chat_marker)
            wait_for_server_line(server, chat_marker)
            time.sleep(1)

            restart_observation = None
            if cycle > 1:
                restart_observation = f"RS_FABRIC_M1_BLOCK_PERSISTED_AFTER_RESTART_{cycle}"
                send_client_command(
                    display,
                    f"/execute if block {BLOCK_POSITION} {BLOCK_ID} run say {restart_observation}",
                )
                wait_for_server_line(server, restart_observation)
            playerdata_probe_marker = None
            playerdata_probe_commands = []
            if args.verify_playerdata_reload:
                playerdata_probe_commands, playerdata_probe_marker = playerdata_inventory_probe_commands(cycle)
                for probe_command in playerdata_probe_commands:
                    send_client_command(display, probe_command)
                wait_for_server_line(server, playerdata_probe_marker)
            client_commands = [
                f"/setblock {BLOCK_POSITION} {BLOCK_RESET_ID}",
                f"/setblock {BLOCK_POSITION} {BLOCK_ID}",
                f"/execute if block {BLOCK_POSITION} {BLOCK_ID} run say {BLOCK_OBSERVATION}",
            ]
            send_client_command(display, client_commands[0])
            wait_for_server_line(server, SERVER_BLOCK_CHANGE_TEXT)
            send_client_command(display, client_commands[1])
            wait_for_server_line(server, SERVER_BLOCK_CHANGE_TEXT)
            send_client_command(display, client_commands[2])
            wait_for_server_line(server, BLOCK_OBSERVATION)

            screenshot = capture_gui_screenshot(
                display,
                args.screenshot_tool,
                args.report.parent / f"m1-prism-client-cycle-{cycle}.xwd",
            )

            log_text = server.stop()
            active_server = None
            close_minecraft_window(display)
            # Prism can outlive its Minecraft window. Reap this cycle before
            # launching another Flatpak sandbox, or Prism may forward the next
            # request to a client whose PID namespace belongs to the prior run.
            stop_launcher_process(launcher, launcher_processes)
            if eula_path.read_bytes() != eula_before:
                raise RuntimeError("RS-Fabric changed the explicitly accepted eula.txt")
            observer_report_path, observer_report = smoke.verify_mixin_observer_report(log_text)

            world_root = game_directory / world_name
            region = world_root / "region" / smoke.probe_region_file_name()
            player_data = world_root / "playerdata" / f"{player_uuid}.dat"
            if not (world_root / "level.dat").is_file() or not region.is_file() or region.stat().st_size <= 4096:
                raise RuntimeError(f"Minecraft did not persist a non-empty world after cycle {cycle}: {world_root}")
            if not player_data.is_file():
                raise RuntimeError(f"Minecraft did not save the GUI player's data after cycle {cycle}")
            if f"{prism_player_name} joined the game" not in log_text:
                raise RuntimeError(f"GUI client join evidence is missing from cycle {cycle}")
            if BLOCK_OBSERVATION not in log_text:
                raise RuntimeError(f"GUI client world operation evidence is missing from cycle {cycle}")
            runs.append(
                {
                    "cycle": cycle,
                    "minecraft": status["version"]["name"],
                    "protocol": status["version"]["protocol"],
                    "clientWindowObserved": bool(title),
                    "prismProcessEnvironment": prism_process_environment,
                    "minecraftProcessEnvironment": minecraft_process_environment,
                    "clientLoginObserved": True,
                    "directJavaOnlineLoginVerified": args.java_online_auth,
                    "clientChatInputObserved": chat_marker,
                    "clientCommands": client_commands,
                    "persistedBlockObservedAfterRestart": restart_observation,
                    "clientWorldOperationObserved": True,
                    "sameWorldBlockVerified": BLOCK_ID,
                    "playerdataProbeCommands": playerdata_probe_commands,
                    "playerdataProbeMarker": playerdata_probe_marker,
                    "playerDataContentReloadVerified": args.verify_playerdata_reload and cycle > 1,
                    "playerUuidSha256": sha256_uuid(player_uuid),
                    "playerDataFilePresentAfterShutdown": player_data.is_file(),
                    "playerDataBytes": player_data.stat().st_size,
                    "regionFile": str(region.relative_to(world_root)),
                    "regionBytes": region.stat().st_size,
                    "postMixinObserverReport": str(observer_report_path),
                    "postMixinProbeObserved": observer_report["probeMarkerObserved"],
                    "serverLog": str(server.log_path),
                    "launcherOutput": "suppressed to prevent account-token leakage",
                    "guiScreenshot": screenshot,
                }
            )
            print(f"M1_OFFICIAL_GUI_CLIENT_CYCLE_OK cycle={cycle} world={world_name}")

        if eula_path.read_bytes() != eula_before:
            raise RuntimeError("RS-Fabric changed the explicitly accepted eula.txt")
        report = {
            "mode": "FULL_JAVA",
            "javaAuthentication": "mojang_online" if args.java_online_auth else "offline",
            "directJavaOnlineLoginVerified": args.java_online_auth,
            "prismProfileUuidSha256": sha256_uuid(uuid.UUID(prism_profile_uuid)),
            "minecraft": "1.20.1",
            "protocol": 763,
            "privateX11Display": display,
            "privateX11DisplayLogPath": str(xvfb_log_path),
            "prismLaunchIsolation": {
                "separatePerRunDataRoot": True,
                "onlyActiveAccountCopied": True,
                "sharedCacheBackingReadOnly": True,
                "cacheFilesLinkedIntoPrivateWritableTree": True,
                "assetIndexesCopiedWritable": True,
                "metadataAndSmallCachesCopied": True,
                "preexistingMinecraftUserDataCopied": False,
                "firstRunWizardSuppressedInPrivateConfig": True,
                "temporaryRootRemovedAfterRun": True,
            },
            "fabricLoader": "0.19.5",
            "mods": [
                {"id": "fabric-api", "version": smoke.FABRIC_API_VERSION, "sha256": fabric_api_sha256},
                {"id": "rs_fabric_frontend_probe", "version": "0.1.0", "sha256": frontend_sha256},
            ],
            "serverBundleSha256": hashlib.sha256((game_directory / "server.jar").read_bytes()).hexdigest(),
            "world": world_name,
            "worldBlock": {"position": BLOCK_POSITION, "id": BLOCK_ID},
            "playerDataContentReloadVerified": args.verify_playerdata_reload,
            "playerDataProbeItemId": PLAYERDATA_PROBE_ITEM_ID if args.verify_playerdata_reload else None,
            "playerDataProbeItemCount": PLAYERDATA_PROBE_ITEM_COUNT if args.verify_playerdata_reload else None,
            "probeChunkResetBeforeForceLoad": True,
            "probeChunkForceLoaded": True,
            "eulaPreservedByteForByte": True,
            "threeRealGuiClientSaveRestartReconnectCycles": runs,
        }
        args.report.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"M1_OFFICIAL_GUI_CLIENT_OK report={args.report}")
    except BaseException:
        if active_server is not None:
            active_server.cleanup()
        if args.screenshot_tool and display is not None:
            try:
                capture_gui_screenshot(
                    display,
                    args.screenshot_tool,
                    args.report.parent / "m1-prism-client-failure.xwd",
                )
            except Exception as screenshot_error:
                print(f"GUI failure screenshot could not be captured: {type(screenshot_error).__name__}")
        if display is not None:
            try:
                close_minecraft_window(display, timeout=10)
            except Exception as cleanup_error:
                print(f"GUI close during failure cleanup did not complete: {type(cleanup_error).__name__}")
        print("M1 official GUI client smoke failed; logs retained under", args.report.parent)
        raise
    finally:
        try:
            stop_launcher_processes(launcher_processes)
        finally:
            try:
                if xvfb is not None:
                    stop_private_xvfb(xvfb)
            finally:
                if prism_data_temporary_directory is not None:
                    prism_data_temporary_directory.cleanup()


if __name__ == "__main__":
    main()

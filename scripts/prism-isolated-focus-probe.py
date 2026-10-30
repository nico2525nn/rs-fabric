#!/usr/bin/env python3
"""Run the Prism launcher UI on private Xvfb and sample host Xwayland focus."""

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import uuid


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
sys.path.insert(0, str(SCRIPTS))
from prism_test_isolation import (  # noqa: E402
    private_display_environment,
    private_display_flatpak_arguments,
    private_dbus_session_command,
    private_flatpak_launcher_environment,
    private_prism_runtime_path,
    ignore_terminal_interrupts_during_cleanup,
    prepare_prism_ipc_isolated_data_root,
    prism_shared_read_only_data_paths,
    process_group_members,
    remove_prism_ipc_isolated_data_root,
    start_private_x11_tcp_proxy,
    start_private_xvfb,
    stop_launcher_process_group,
    stop_private_x11_tcp_proxy,
    stop_private_xvfb,
    sigterm_as_keyboard_interrupt,
)


PRISM_APP_ID = "org.prismlauncher.PrismLauncher"
DEFAULT_PRISM_ROOT = Path.home() / ".var/app/org.prismlauncher.PrismLauncher/data/PrismLauncher"
DESKTOP_ENV = (
    "DISPLAY", "XAUTHORITY", "WAYLAND_DISPLAY", "WAYLAND_SOCKET",
    "DBUS_SESSION_BUS_ADDRESS", "DBUS_STARTER_ADDRESS", "DBUS_STARTER_BUS_TYPE",
    "DESKTOP_STARTUP_ID", "XDG_ACTIVATION_TOKEN",
)
PRIVATE_BUS_GUARD = (
    "import os,sys; expected=os.environ.pop('EXPECTED_HOST_DBUS',''); "
    "address=os.environ.get('DBUS_SESSION_BUS_ADDRESS',''); "
    "distinct=bool(expected) and bool(address) and address != expected; "
    "print('PRIVATE_DBUS_DISTINCT_FROM_DESKTOP='+str(int(distinct)),flush=True); "
    "sys.exit(3) if not distinct else os.execvpe(sys.argv[1],sys.argv[1:],os.environ)"
)


def m1_helpers():
    spec = importlib.util.spec_from_file_location("prism_focus_m1", SCRIPTS / "m1-official-client-smoke.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def gnome_session_bus():
    for process in Path("/proc").iterdir():
        if not process.name.isdecimal():
            continue
        try:
            if (process / "comm").read_text().strip() != "gnome-shell":
                continue
            for item in (process / "environ").read_bytes().split(b"\0"):
                if item.startswith(b"DBUS_SESSION_BUS_ADDRESS="):
                    address = item.split(b"=", 1)[1].decode()
                    if address:
                        return address
        except (OSError, ProcessLookupError):
            continue
    raise RuntimeError("GNOME session D-Bus address is unavailable")


def host_xwayland_focus():
    for process in Path("/proc").iterdir():
        if not process.name.isdecimal():
            continue
        try:
            args = [x.decode(errors="replace") for x in (process / "cmdline").read_bytes().split(b"\0") if x]
        except (OSError, ProcessLookupError):
            continue
        if not args or Path(args[0]).name != "Xwayland":
            continue
        display = next((x for x in args if re.fullmatch(r":\d+(?:\.\d+)?", x)), None)
        auth = args[args.index("-auth") + 1] if "-auth" in args and args.index("-auth") + 1 < len(args) else None
        if not display or not auth:
            continue
        result = subprocess.run(
            ["xdotool", "getactivewindow"],
            env={"PATH": "/usr/bin:/bin", "DISPLAY": display, "XAUTHORITY": auth},
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=3,
        )
        if result.returncode == 0 and result.stdout.strip():
            return display, result.stdout.strip()
    return None, None


def prism_windows(display, tmpdir):
    env = private_display_environment(os.environ, display, tmpdir)
    ids = subprocess.run(
        ["xdotool", "search", "--onlyvisible", "--name", ".*"],
        env=env, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=3,
    ).stdout.splitlines()
    matches = []
    for window in ids:
        title = subprocess.run(
            ["xdotool", "getwindowname", window], env=env,
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=3,
        ).stdout.strip()
        if "prism" in title.lower():
            matches.append(window)
    return ids, matches


def launcher_command(flatpak, app_id, read_only_paths, writable_paths, prism_data, display, tmpdir):
    app = [
        flatpak, "run",
        *(f"--filesystem={path}:ro" for path in read_only_paths),
        *(f"--filesystem={path}" for path in writable_paths),
        *private_display_flatpak_arguments(display), "--command=env", app_id,
        "-u", "DISPLAY", "-u", "XAUTHORITY", "-u", "WAYLAND_DISPLAY", "-u", "WAYLAND_SOCKET",
        "-u", "DBUS_SESSION_BUS_ADDRESS", "-u", "DBUS_STARTER_ADDRESS", "-u", "DBUS_STARTER_BUS_TYPE",
        "-u", "DESKTOP_STARTUP_ID", "-u", "XDG_ACTIVATION_TOKEN",
        f"DISPLAY={display}", f"TMPDIR={tmpdir}", "SDL_AUDIODRIVER=dummy", "ALSOFT_DRIVERS=null",
        "prismlauncher", "--dir", str(prism_data),
    ]
    return private_dbus_session_command(["python3", "-c", PRIVATE_BUS_GUARD, *app])


def persistent_path(value):
    path = Path(value).expanduser().resolve(strict=False)
    if path == Path("/tmp") or Path("/tmp") in path.parents:
        raise ValueError(f"use persistent storage, not /tmp: {path}")
    return path


def _main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prism-root", type=Path, default=DEFAULT_PRISM_ROOT)
    parser.add_argument("--prism-instance", default="rs-fabric-m1-client")
    parser.add_argument("--flatpak", default="flatpak")
    parser.add_argument("--temp-directory", type=Path, required=True)
    parser.add_argument("--output-directory", type=Path, required=True)
    parser.add_argument("--timeout-seconds", type=float, default=25)
    parser.add_argument("--observe-seconds", type=float, default=2)
    args = parser.parse_args(argv)
    if os.name != "posix" or not Path("/proc").is_dir():
        raise RuntimeError("this probe requires Linux")
    if not 2 <= args.timeout_seconds <= 120 or not 0 <= args.observe_seconds <= 30:
        raise ValueError("timeout or observation duration is outside safe bounds")
    for name in (args.flatpak, "dbus-run-session", "xdotool", "Xvfb"):
        if shutil.which(name) is None:
            raise RuntimeError(f"required executable is missing: {name}")

    root = args.prism_root.resolve(strict=True)
    instance_root = root / "instances"
    if instance_root.is_symlink() or not instance_root.is_dir():
        raise RuntimeError("the Prism instance root is missing or symlinked")
    instance = instance_root / args.prism_instance
    m1 = m1_helpers()
    marker = instance / m1.PRISM_INSTANCE_MARKER
    instance_settings_path = instance / "instance.cfg"
    if (
        (root / "accounts.json").is_symlink()
        or not (root / "accounts.json").is_file()
        or instance.is_symlink()
        or not instance.is_dir()
        or not marker.is_file()
        or marker.is_symlink()
        or instance_settings_path.is_symlink()
        or not instance_settings_path.is_file()
    ):
        raise RuntimeError("the Prism root or marked test instance is missing")
    if marker.read_text(encoding="utf-8") != m1.PRISM_INSTANCE_MARKER_CONTENT:
        raise RuntimeError("refusing to use an unmarked Prism test instance")
    settings = m1.parse_instance_general_settings(instance_settings_path.read_text())
    java = Path(settings.get("JavaPath", "")).resolve(strict=True)
    if java.name != "java" or java.parent.name != "bin":
        raise RuntimeError("the marked Prism instance does not pin Java")

    tmpdir = persistent_path(args.temp_directory)
    out = persistent_path(args.output_directory)
    tmpdir.mkdir(parents=True, exist_ok=True)
    out.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex[:12]
    data_root = private_prism_runtime_path(f"rs-fabric-focus-prism-{run_id}")
    run = out / f"prism-focus-{run_id}"
    run.mkdir()
    log = run / "prism-launcher.log"
    host_bus = gnome_session_bus()
    host_display_before, host_window_before = host_xwayland_focus()
    xvfb = proxy = thread = launcher = None
    private_display = flatpak_display = None
    visible_ids = prism_ids = []
    host_display_after = host_window_after = None
    cleanup_errors = []
    command = None
    try:
        xvfb, private_display = start_private_xvfb(run / "xvfb.log")
        proxy, thread, flatpak_display = start_private_x11_tcp_proxy(private_display)
        prepare_prism_ipc_isolated_data_root(root, data_root)
        command = launcher_command(
            args.flatpak, PRISM_APP_ID,
            (java.parent.parent, *prism_shared_read_only_data_paths(root)),
            (data_root, tmpdir),
            data_root, flatpak_display, tmpdir,
        )
        env = private_flatpak_launcher_environment(os.environ, tmpdir)
        if any(key in env for key in DESKTOP_ENV):
            raise RuntimeError("host Flatpak environment still contains a desktop route")
        env["EXPECTED_HOST_DBUS"] = host_bus
        with log.open("wb") as output:
            launcher = subprocess.Popen(
                command, env=env, stdout=output, stderr=subprocess.STDOUT, start_new_session=True
            )
            deadline = time.monotonic() + args.timeout_seconds
            while time.monotonic() < deadline and launcher.poll() is None:
                visible_ids, prism_ids = prism_windows(private_display, tmpdir)
                if prism_ids:
                    break
                time.sleep(0.25)
            if prism_ids and args.observe_seconds:
                time.sleep(args.observe_seconds)
            host_display_after, host_window_after = host_xwayland_focus()
    finally:
        ignore_terminal_interrupts_during_cleanup()
        safe_remove = True
        if launcher is not None:
            try:
                stop_launcher_process_group(launcher, timeout=5)
            except Exception as error:
                cleanup_errors.append(f"launcher:{type(error).__name__}:{error}")
                safe_remove = not process_group_members(launcher.pid)
        if proxy is not None:
            try:
                stop_private_x11_tcp_proxy(proxy, thread)
            except Exception as error:
                cleanup_errors.append(f"proxy:{type(error).__name__}:{error}")
        if xvfb is not None:
            try:
                stop_private_xvfb(xvfb)
            except Exception as error:
                cleanup_errors.append(f"xvfb:{type(error).__name__}:{error}")
        if (data_root.exists() or data_root.is_symlink()) and safe_remove:
            try:
                remove_prism_ipc_isolated_data_root(data_root)
            except Exception as error:
                cleanup_errors.append(f"data-root:{type(error).__name__}:{error}")
        elif data_root.exists() or data_root.is_symlink():
            cleanup_errors.append("data-root retained while launcher process group remains active")

    remaining = process_group_members(launcher.pid) if launcher is not None else []
    log_bytes = log.read_bytes() if log.exists() else b""
    report = {
        "schemaVersion": 1,
        "runId": run.name,
        "harnessSource": str(Path(__file__).resolve()),
        "harnessSourceSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "productSourceCommit": subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=ROOT, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, text=True, check=False,
        ).stdout.strip() or None,
        "scope": "Prism launcher UI only; Minecraft is not launched",
        "launcherArgv": command,
        "privateBusDistinct": b"PRIVATE_DBUS_DISTINCT_FROM_DESKTOP=1" in log_bytes,
        "prismWindowFound": bool(prism_ids),
        "visibleWindowCount": len(visible_ids),
        "privateDisplay": private_display,
        "flatpakDisplay": flatpak_display,
        "audio": {"SDL_AUDIODRIVER": "dummy", "ALSOFT_DRIVERS": "null"},
        "hostXwayland": {
            "display": host_display_before or host_display_after,
            "activeWindowBefore": host_window_before,
            "activeWindowAfter": host_window_after,
            "unchanged": bool(host_window_before and host_window_before == host_window_after and host_display_before == host_display_after),
        },
        "nativeGnomeWindowEnumeration": "not exposed by this harness",
        "cleanupErrors": cleanup_errors,
        "remainingLauncherProcessGroupMembers": remaining,
        "launcherLog": {"path": str(log), "bytes": len(log_bytes), "sha256": hashlib.sha256(log_bytes).hexdigest()},
    }
    report_path = run / "focus-probe.json"
    report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    print(f"REPORT={report_path}")
    print(f"PRISM_WINDOW_FOUND={report['prismWindowFound']}")
    print(f"PRIVATE_DBUS_DISTINCT={report['privateBusDistinct']}")
    print(f"HOST_XWAYLAND_WINDOW_UNCHANGED={report['hostXwayland']['unchanged']}")
    print(f"CLEANUP_ERRORS={len(cleanup_errors)} REMAINING_GROUP={remaining}")
    return 0 if report["prismWindowFound"] and report["privateBusDistinct"] and report["hostXwayland"]["unchanged"] and not cleanup_errors and not remaining else 1


def main(argv=None):
    with sigterm_as_keyboard_interrupt():
        return _main(argv)


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as error:
        print(f"PRISM_FOCUS_PROBE_FAILED: {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1)

#!/usr/bin/env python3
"""Connect the existing licensed Minecraft 1.20.1 GUI client to a live loopback server."""

import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import uuid


ROOT = Path(__file__).resolve().parents[1]
CLIENT_RUNNER = ROOT / "scripts" / "m1-official-client-smoke.py"
PRISM_INSTANCE_MARKER = ".rs-fabric-goal-m1-instance"
PRISM_INSTANCE_MARKER_CONTENT = "rs-fabric-goal-m1-client-instance-v1\n"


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


def wait_for_connection_log(log_path, host, port, timeout):
    connection_marker = f"Connecting to {host}, {port}"
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if log_path.is_file():
            try:
                data = log_path.read_bytes()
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--prism-root", type=Path, required=True)
    parser.add_argument("--prism-instance", required=True)
    parser.add_argument("--prism-app-id", default="org.prismlauncher.PrismLauncher")
    parser.add_argument("--jdk17-home", type=Path, required=True)
    parser.add_argument("--temp-directory", type=Path, required=True)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--screenshot-tool", default="xwd")
    parser.add_argument("--flatpak", default="flatpak")
    parser.add_argument("--timeout", type=float, default=180.0)
    args = parser.parse_args()

    if args.host != "127.0.0.1" or not 1 <= args.port <= 65535:
        raise RuntimeError("M2 real-client probes must use a valid loopback server address")
    if not os.environ.get("DISPLAY"):
        raise RuntimeError("a graphical X11 display is required; invoke under xvfb-run if needed")
    for executable in ("xdotool", args.flatpak, args.screenshot_tool):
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
    instance_settings = {}
    for line in (prism_instance / "instance.cfg").read_text(encoding="utf-8").splitlines():
        key, separator, value = line.partition("=")
        if separator and not key.startswith("["):
            instance_settings[key] = value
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
    run_id = uuid.uuid4().hex[:12]
    screenshot_path = report_path.parent / f"m2-real-client-{run_id}.xwd"
    log_path = prism_instance / "minecraft" / "logs" / "latest.log"
    launcher_environment = os.environ.copy()
    launcher_environment["TMPDIR"] = str(temp_directory)
    command = [
        args.flatpak,
        "run",
        f"--filesystem={jdk17_home}",
        f"--filesystem={prism_root}",
        f"--filesystem={temp_directory}",
    ]
    if launcher_environment.get("XAUTHORITY"):
        command.append(f"--filesystem={launcher_environment['XAUTHORITY']}")
    command.extend(
        [
            args.prism_app_id,
            "--dir",
            str(prism_root),
            "--launch",
            args.prism_instance,
            "--server",
            f"{args.host}:{args.port}",
            "--profile",
            player_name,
            "--show-window",
        ]
    )

    launcher = None
    window_title = None
    connection_marker = None
    failure = None
    try:
        launcher = subprocess.Popen(
            command,
            env=launcher_environment,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
        )
        _window, window_title = client_helpers.wait_for_minecraft_window(
            os.environ["DISPLAY"], timeout=args.timeout
        )
        connection_marker = wait_for_connection_log(log_path, args.host, args.port, args.timeout)
        # Valence does not send the Java server's Advancements packet. Wait for
        # chunk rendering, then retain a screenshot for an explicit visual check.
        time.sleep(10)
        client_helpers.capture_gui_screenshot(
            os.environ["DISPLAY"], args.screenshot_tool, screenshot_path
        )
    except BaseException as error:
        failure = f"{type(error).__name__}: {error}"
        try:
            client_helpers.capture_gui_screenshot(
                os.environ["DISPLAY"], args.screenshot_tool, screenshot_path
            )
        except Exception:
            pass
    finally:
        try:
            client_helpers.close_minecraft_window(os.environ["DISPLAY"], timeout=20)
        except Exception as error:
            if failure is None:
                failure = f"GUI close failed: {type(error).__name__}: {error}"
        if launcher is not None:
            client_helpers.stop_launcher_processes([launcher])

    report = {
        "schemaVersion": 1,
        "capturedAtUtc": datetime.now(timezone.utc).isoformat(),
        "minecraft": "1.20.1",
        "protocol": 763,
        "serverAddress": f"{args.host}:{args.port}",
        "clientWindowTitle": window_title,
        "connectionAttemptObserved": bool(window_title),
        "connectionLogMarker": connection_marker,
        "clientConnectionObserved": connection_marker is not None,
        "visualWorldLoadReview": "REQUIRED",
        "realClientLoginAndWorldLoadPassed": False,
        "screenshot": str(screenshot_path) if screenshot_path.is_file() else None,
        "screenshotSha256": sha256_file(screenshot_path) if screenshot_path.is_file() else None,
        "clientLogSha256": sha256_file(log_path) if log_path.is_file() else None,
        "clientLogPath": str(log_path),
        "failure": failure,
    }
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    if failure is not None or not report["clientConnectionObserved"] or not report["screenshot"]:
        raise RuntimeError(f"real Minecraft client probe failed; report={report_path}; {failure}")
    print(f"M2_REAL_MINECRAFT_CLIENT_SCREENSHOT_CAPTURED report={report_path}")


if __name__ == "__main__":
    main()

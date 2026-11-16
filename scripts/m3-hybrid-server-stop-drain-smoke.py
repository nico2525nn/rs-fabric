#!/usr/bin/env python3
"""Prove an authenticated M3 Hybrid client session drains on real Fabric shutdown."""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import importlib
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


REPOSITORY = Path(__file__).resolve().parents[1]
SCRIPT_DIRECTORY = REPOSITORY / "scripts"
FRONTEND_SHA256 = "04f4e9ab3c9c18f5f1fc2b822b0fae3c5d7143ecd7e2b3d86d22595bbac36cc3"
BRIDGE_SHA256 = "6e2bbf40ff6ac500f3d128ed0509c6eb4774d0f277d6a73d6514a4c861402219"


def load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"cannot load required local helper {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


sys.path.insert(0, str(SCRIPT_DIRECTORY))
client_harness = load_module("m2_real_client_smoke", SCRIPT_DIRECTORY / "m2-real-client-smoke.py")
private_xvfb = importlib.import_module("private_xvfb")


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def reserve_loopback_port() -> int:
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def update_server_properties(path: Path, java_port: int) -> None:
    replacements = {
        "enable-query": "false",
        "enable-rcon": "false",
        "online-mode": "true",
        "server-ip": "127.0.0.1",
        "server-port": str(java_port),
    }
    seen: set[str] = set()
    lines: list[str] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#") or "=" not in line:
            lines.append(line)
            continue
        name = line.split("=", 1)[0]
        if name in replacements:
            if name in seen:
                raise ValueError(f"duplicate server.properties key: {name}")
            seen.add(name)
            lines.append(f"{name}={replacements[name]}")
        else:
            lines.append(line)
    lines.extend(f"{name}={value}" for name, value in replacements.items() if name not in seen)
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def prepare_run_fixture(
    work_directory: Path,
    server_template: Path,
    prism_root: Path,
    prism_instance: str,
    profile_name: str,
) -> tuple[Path, int, int, Path, Path, Path]:
    fixture = work_directory / "server"
    temp_directory = work_directory / "tmp"
    private_prism_root = work_directory / "prism"
    try:
        shutil.copytree(server_template, fixture)
        java_port = reserve_loopback_port()
        rust_port = reserve_loopback_port()
        while rust_port == java_port:
            rust_port = reserve_loopback_port()
        update_server_properties(fixture / "server.properties", java_port)
        temp_directory.mkdir()
        client_harness.stage_private_prism_root(prism_root, prism_instance, private_prism_root, profile_name)
        private_client_log = private_prism_root / "instances" / prism_instance / "minecraft" / "logs" / "latest.log"
        return fixture, java_port, rust_port, temp_directory, private_prism_root, private_client_log
    except BaseException:
        # Fixture staging happens before any child process exists. Remove the
        # exact run directory if a partial copy or account staging fails.
        shutil.rmtree(work_directory)
        raise


def wait_for_runtime_text(path: Path, text: str, process: subprocess.Popen[bytes], timeout: float) -> str:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        output = path.read_text(encoding="utf-8", errors="replace") if path.exists() else ""
        if text in output:
            return output
        if process.poll() is not None:
            raise RuntimeError(f"runtime exited {process.returncode} before {text!r}\n{output[-6000:]}")
        time.sleep(0.05)
    output = path.read_text(encoding="utf-8", errors="replace") if path.exists() else ""
    raise TimeoutError(f"runtime did not emit {text!r} within {timeout:g}s\n{output[-6000:]}")


def validate_acceptance(runtime_text: str, connection_marker: str | None, runtime_exit: int) -> dict[str, int]:
    if not connection_marker or not connection_marker.startswith("Connecting to 127.0.0.1, "):
        raise AssertionError("the authenticated Minecraft 1.20.1 client did not connect to loopback")
    if runtime_exit != 0:
        raise AssertionError(f"persistent runtime exit was {runtime_exit}")
    opened_markers = re.findall(r"^RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=(\d+) ", runtime_text, re.MULTILINE)
    if len(opened_markers) != 1:
        raise AssertionError(f"expected one authenticated Rust/Java player session, got {len(opened_markers)}")
    generation = int(opened_markers[0])
    required_markers = (
        f"RS_FABRIC_M3_RUST_TRANSPORT_STOP_CLIENT_DISCONNECTED generation={generation} java_opened=true",
        f"RS_FABRIC_M3_RUST_TRANSPORT_STOP_SESSION_RETIRED generation={generation} java_opened=true rust_disconnect=true java_close=true",
        "RS_FABRIC_M3_RUST_TRANSPORT_STOP_DRAIN_COMPLETE retired_sessions=1 completed_sessions=1",
        "All dimensions are saved",
    )
    for marker in required_markers:
        if marker not in runtime_text:
            raise AssertionError(f"runtime shutdown evidence is missing {marker!r}")

    tick_gate = re.search(
        r"RS_FABRIC_M3_TICK_GATE_COMPLETE .*?rust_grants=(\d+) java_acks=(\d+) failure=None",
        runtime_text,
    )
    if tick_gate is None:
        raise AssertionError("the Rust/Java tick gate did not finish without failure")
    grants, acknowledgements = map(int, tick_gate.groups())
    if grants < 1 or grants != acknowledgements:
        raise AssertionError(f"tick grants/ACKs did not match: {grants}/{acknowledgements}")
    return {"connectedGeneration": generation, "rustTickGrants": grants, "javaTickAcknowledgements": acknowledgements}


def run(args: argparse.Namespace) -> dict[str, object]:
    runtime_binary = args.runtime.resolve(strict=True)
    server_template = args.server_template.resolve(strict=True)
    artifact_directory = args.artifact_directory.resolve(strict=True)
    evidence_directory = client_harness.assert_persistent(args.evidence_directory, "evidence directory")
    prism_root = args.prism_root.resolve(strict=True)
    java_home = args.java_home.resolve(strict=True)
    if not runtime_binary.is_file() or not server_template.is_dir() or not artifact_directory.is_dir():
        raise ValueError("runtime, server template, and artifact directory must exist")
    if not java_home.is_dir():
        raise ValueError("the selected Java 17 home must be a directory")

    frontend = artifact_directory / "rs-fabric-frontend-0.1.0.jar"
    bridge = artifact_directory / "rs-fabric-bridge.jar"
    if sha256(frontend) != FRONTEND_SHA256 or sha256(bridge) != BRIDGE_SHA256:
        raise ValueError("built Frontend/bridge artifacts do not match the pinned M3 runtime hashes")
    if sha256(server_template / "mods" / frontend.name) != FRONTEND_SHA256:
        raise ValueError("server template Frontend does not match the pinned runtime hash")

    helper = client_harness.load_client_helpers()
    profile_name, _profile_uuid = helper.active_prism_minecraft_profile_identity(prism_root)
    instance = prism_root / "instances" / args.prism_instance
    marker = instance / client_harness.PRISM_INSTANCE_MARKER
    if not marker.is_file() or marker.read_text(encoding="utf-8") != client_harness.PRISM_INSTANCE_MARKER_CONTENT:
        raise ValueError("refusing to use an unmarked dedicated Prism test instance")
    instance_settings = helper.parse_instance_general_settings((instance / "instance.cfg").read_text(encoding="utf-8"))
    if instance_settings.get("OverrideJavaLocation", "").lower() != "true":
        raise ValueError("the marked Prism instance must explicitly select Java 17")
    selected_java = Path(instance_settings.get("JavaPath", "")).resolve(strict=True)
    if selected_java != (java_home / "bin" / "java").resolve(strict=True):
        raise ValueError("the Prism instance Java executable does not match --java-home")
    pack = json.loads((instance / "mmc-pack.json").read_text(encoding="utf-8"))
    versions = {part.get("version") for part in pack.get("components", []) if part.get("uid") == "net.minecraft"}
    if versions != {"1.20.1"}:
        raise ValueError(f"marked Prism instance must pin Minecraft 1.20.1, got {versions!r}")

    run_id = uuid.uuid4().hex[:12]
    runtime_log = evidence_directory / f"m3-stop-drain-{run_id}-runtime.log"
    client_log_copy = evidence_directory / f"m3-stop-drain-{run_id}-client.log"
    xvfb_log = evidence_directory / f"m3-stop-drain-{run_id}-xvfb.log"
    report_path = evidence_directory / f"m3-stop-drain-{run_id}.json"
    work_directory = Path(tempfile.mkdtemp(prefix=f"m3-stop-drain-{run_id}-", dir=evidence_directory))
    (
        fixture,
        java_port,
        rust_port,
        temp_directory,
        private_prism_root,
        private_client_log,
    ) = prepare_run_fixture(work_directory, server_template, prism_root, args.prism_instance, profile_name)
    process_group = None
    xvfb = None
    display = None
    runtime_process = None
    result: dict[str, object] | None = None
    failure: BaseException | None = None
    old_display = os.environ.get("DISPLAY")
    old_xauthority = os.environ.get("XAUTHORITY")
    try:
        xvfb, display = client_harness.start_private_xvfb(xvfb_log)
        client_harness.assert_private_display(display, old_display)
        private_xvfb.assert_private_xvfb_process(display, xvfb)
        os.environ["DISPLAY"] = display
        os.environ.pop("XAUTHORITY", None)
        launcher_environment = client_harness.private_display_environment(os.environ, display, temp_directory)
        prism_command = [
            args.flatpak,
            "run",
            *client_harness.isolated_flatpak_display_options(display),
            f"--filesystem={java_home}",
            *client_harness.prism_filesystem_options(prism_root, private_prism_root),
            f"--filesystem={work_directory}",
            args.prism_app_id,
            *client_harness.prism_background_launch_options(
                private_prism_root, args.prism_instance, f"127.0.0.1:{rust_port}", profile_name
            ),
        ]
        with runtime_log.open("wb") as runtime_output:
            runtime_process = subprocess.Popen(
                [str(runtime_binary), "--m3-hybrid-server", str(fixture), "2"],
                cwd=fixture,
                env={
                    "HOME": str(Path.home()),
                    "PATH": "/usr/bin:/bin",
                    "XDG_CACHE_HOME": str(Path.home() / ".cache"),
                    "TMPDIR": str(temp_directory),
                    "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
                    "RS_FABRIC_JDK17_HOME": str(java_home),
                    "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str(artifact_directory),
                },
                stdin=subprocess.PIPE,
                stdout=runtime_output,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
            client_harness.wait_for_runtime_log_marker(runtime_log, "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING ", args.timeout, runtime_process)
            wait_for_runtime_text(runtime_log, "Done (", runtime_process, args.timeout)
            checkpoint = client_harness.log_checkpoint(private_client_log)
            process_group = subprocess.Popen(
                prism_command,
                cwd=REPOSITORY,
                env=launcher_environment,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
            helper.wait_for_minecraft_window(display, timeout=args.timeout, launcher_process=process_group)
            connection_marker = client_harness.wait_for_connection_log(
                private_client_log, "127.0.0.1", rust_port, args.timeout, checkpoint
            )
            client_harness.wait_for_runtime_log_marker(
                runtime_log, "RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation=", args.timeout, runtime_process
            )
            if runtime_process.stdin is None:
                raise RuntimeError("runtime did not expose the embedded Fabric console")
            runtime_process.stdin.write(b"stop\n")
            runtime_process.stdin.flush()
            runtime_exit = runtime_process.wait(timeout=args.timeout)
            runtime_text = runtime_log.read_text(encoding="utf-8", errors="replace")
            acceptance = validate_acceptance(runtime_text, connection_marker, runtime_exit)
            result = {
                "schemaVersion": 1,
                "passed": True,
                "capturedAtUtc": datetime.now(timezone.utc).isoformat(),
                "sourceCommit": subprocess.run(
                    ["git", "rev-parse", "HEAD"], cwd=REPOSITORY, check=True, capture_output=True, text=True
                ).stdout.strip(),
                "runtimeSha256": sha256(runtime_binary),
                "frontendSha256": sha256(frontend),
                "bridgeSha256": sha256(bridge),
                "minecraft": "1.20.1",
                "protocol": 763,
                "onlineAuthentication": True,
                "playerProfileSha256": hashlib.sha256(f"{profile_name}:{_profile_uuid}".encode()).hexdigest(),
                "serverBind": f"127.0.0.1:{java_port}",
                "rustTransportBind": f"127.0.0.1:{rust_port}",
                "privateDisplay": display,
                "audioIsolated": True,
                "hostDisplayExposed": False,
                **acceptance,
                "runtimeLog": {"path": runtime_log.name, "sha256": sha256(runtime_log)},
            }
    except BaseException as error:
        failure = error
    finally:
        if runtime_process is not None and runtime_process.poll() is None:
            try:
                if runtime_process.stdin is not None:
                    runtime_process.stdin.write(b"stop\n")
                    runtime_process.stdin.flush()
                runtime_process.wait(timeout=30)
            except (BrokenPipeError, OSError, subprocess.TimeoutExpired):
                runtime_process.kill()
                runtime_process.wait(timeout=5)
        if process_group is not None:
            try:
                client_harness.stop_launcher_process_group(process_group)
            except BaseException as cleanup_error:
                failure = failure or cleanup_error
        if private_client_log.is_file():
            shutil.copyfile(private_client_log, client_log_copy)
        if xvfb is not None:
            try:
                client_harness.stop_private_xvfb(xvfb)
            except BaseException as cleanup_error:
                failure = failure or cleanup_error
        if old_display is None:
            os.environ.pop("DISPLAY", None)
        else:
            os.environ["DISPLAY"] = old_display
        if old_xauthority is None:
            os.environ.pop("XAUTHORITY", None)
        else:
            os.environ["XAUTHORITY"] = old_xauthority
        shutil.rmtree(work_directory)

    if failure is not None:
        raise failure
    assert result is not None
    result["clientLog"] = {"path": client_log_copy.name, "sha256": sha256(client_log_copy)}
    # The private X server can append its shutdown record, so hash only after
    # stop_private_xvfb() has returned and the log is no longer changing.
    result["xvfbLog"] = {"path": xvfb_log.name, "sha256": sha256(xvfb_log)}
    result["fixtureRemoved"] = True
    report_path.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, indent=2))
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--server-template", type=Path, required=True)
    parser.add_argument("--artifact-directory", type=Path, required=True)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--prism-root", type=Path, default=Path.home() / ".var/app/org.prismlauncher.PrismLauncher/data/PrismLauncher")
    parser.add_argument("--prism-instance", default="rs-fabric-m1-client")
    parser.add_argument("--prism-app-id", default="org.prismlauncher.PrismLauncher")
    parser.add_argument("--flatpak", default="flatpak")
    parser.add_argument("--evidence-directory", type=Path, required=True)
    parser.add_argument("--timeout", type=float, default=180.0)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 600:
        parser.error("--timeout must be between 30 and 600 seconds")
    try:
        run(args)
    except (AssertionError, OSError, RuntimeError, TimeoutError, ValueError, subprocess.SubprocessError) as error:
        print(f"M3_HYBRID_STOP_DRAIN_FAILED {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error


if __name__ == "__main__":
    main()

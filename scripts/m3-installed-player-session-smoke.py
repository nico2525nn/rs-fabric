#!/usr/bin/env python3
"""Run the opt-in M3 transport command against an isolated installed Fabric server."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import subprocess
import sys
import time
import uuid


REPOSITORY = Path(__file__).resolve().parents[1]
FRONTEND = REPOSITORY / "fabric-frontend"
DEFAULT_CACHE_ROOT = REPOSITORY.parent / "rs-fabric-cache" / "goal-m3-production-player-profile"
WORLD_READY = "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY"
TRANSPORT_READY = "RS_FABRIC_M3_RUST_TRANSPORT_READY"
SESSION_COMPLETE = "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE"
PROFILE_COMPLETE = "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session"
OBSERVER_REPORT_RESERVED = "RS_FABRIC_M3_OBSERVER_REPORT_RESERVED path="
SERVER_PROPERTIES_SNAPSHOT_APPLIED = "RS_FABRIC_M3_SERVER_PROPERTIES_SNAPSHOT_APPLIED"
JAVA_LISTENER_VERIFIED = "RS_FABRIC_M3_JAVA_SERVER_LISTENER_VERIFIED"
FIXTURE_MARKER_NAME = ".rs-fabric-m3-installed-fixture"
FIXTURE_MARKER_CONTENT = "created by scripts/m3-installed-player-session-smoke.py\n"


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def read_recent(path, limit=256 * 1024):
    try:
        with path.open("rb") as source:
            source.seek(0, os.SEEK_END)
            size = source.tell()
            source.seek(max(0, size - limit))
            return source.read().decode("utf-8", errors="replace")
    except FileNotFoundError:
        return ""


def wait_for_markers(process, log_path, markers, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        output = read_recent(log_path)
        if all(marker in output for marker in markers):
            return output
        if process.poll() is not None:
            raise RuntimeError(
                f"runtime exited with {process.returncode} before markers {markers}:\n{output}"
            )
        time.sleep(0.25)
    raise TimeoutError(f"runtime did not emit {markers} within {timeout} seconds:\n{read_recent(log_path)}")


def reserve_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def remove_owned_fixture(fixture):
    if fixture.is_symlink() or not fixture.is_dir():
        return
    marker = fixture / FIXTURE_MARKER_NAME
    if marker.is_symlink() or not marker.is_file():
        return
    if marker.read_text(encoding="ascii") == FIXTURE_MARKER_CONTENT:
        shutil.rmtree(fixture)


def install_fixture(source, destination, frontend_jar, java_port, run_id):
    required = (
        "fabric-server-launch.jar",
        "fabric-server-launcher.properties",
        "server.jar",
        "libraries",
        "mods",
        "eula.txt",
    )
    missing = [name for name in required if not (source / name).exists()]
    if missing:
        raise ValueError(f"installed Fabric source is missing required inputs: {missing}")

    destination.mkdir(parents=True)
    try:
        (destination / FIXTURE_MARKER_NAME).write_text(FIXTURE_MARKER_CONTENT, encoding="ascii")
    except BaseException:
        shutil.rmtree(destination)
        raise
    for name in required:
        origin = source / name
        target = destination / name
        if origin.is_dir():
            shutil.copytree(origin, target)
        else:
            shutil.copy2(origin, target)

    mods = destination / "mods"
    for candidate in mods.glob("rs-fabric-frontend-*.jar"):
        candidate.unlink()
    shutil.copy2(frontend_jar, mods / frontend_jar.name)
    (destination / "server.properties").write_text(
        "\n".join(
            (
                f"level-name=rs-fabric-m3-{run_id}",
                "server-ip=127.0.0.1",
                f"server-port={java_port}",
                "online-mode=false",
                "motd=RS-Fabric isolated M3 installed profile",
                "enable-rcon=false",
                "enable-query=false",
                "view-distance=3",
                "simulation-distance=3",
            )
        )
        + "\n",
        encoding="ascii",
    )


def run_checked(command, cwd, environment, log_path, timeout):
    with log_path.open("wb") as log:
        subprocess.run(
            command,
            cwd=cwd,
            env=environment,
            stdout=log,
            stderr=subprocess.STDOUT,
            check=True,
            timeout=timeout,
        )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-directory", type=Path, required=True)
    parser.add_argument("--cache-root", type=Path, default=DEFAULT_CACHE_ROOT)
    parser.add_argument(
        "--jdk17-home",
        type=Path,
        default=REPOSITORY.parent / "rs-fabric-cache" / "toolchains" / "jdk-17",
    )
    parser.add_argument(
        "--gradle-jdk-home", type=Path, default=Path("/usr/lib/jvm/java-25-openjdk-amd64")
    )
    parser.add_argument(
        "--gradle-home",
        type=Path,
        default=REPOSITORY.parent / "rs-fabric-cache" / "gradle-home",
    )
    parser.add_argument("--skip-build", action="store_true")
    parser.add_argument("--keep-fixture", action="store_true")
    args = parser.parse_args()

    if os.name != "posix":
        raise SystemExit("the installed M3 runtime smoke currently requires Linux")
    source = args.server_directory.resolve(strict=True)
    cache_root = args.cache_root.resolve()
    cache_root.mkdir(parents=True, exist_ok=True)
    temporary_root = cache_root / "tmp"
    temporary_root.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    evidence = cache_root / "evidence" / run_id
    evidence.mkdir(parents=True)
    fixture = cache_root / "fixtures" / run_id
    fixture.parent.mkdir(parents=True, exist_ok=True)
    runtime_log = evidence / "runtime.log"
    client_log = evidence / "client.log"
    gradle_log = evidence / "gradle.log"
    cargo_log = evidence / "cargo.log"

    environment = os.environ.copy()
    environment.update(
        {
            "TMPDIR": str(temporary_root),
            "GRADLE_USER_HOME": str(args.gradle_home.resolve()),
            "CARGO_TARGET_DIR": str((cache_root / "cargo-target").resolve()),
            "RS_FABRIC_JDK17_HOME": str(args.jdk17_home.resolve(strict=True)),
            "RS_FABRIC_GRADLE_JDK_HOME": str(args.gradle_jdk_home.resolve(strict=True)),
            "RS_FABRIC_RUNTIME_ARTIFACTS_DIR": str((FRONTEND / "build" / "libs").resolve()),
        }
    )
    environment["PATH"] = (
        str(args.gradle_jdk_home.resolve(strict=True) / "bin")
        + os.pathsep
        + environment.get("PATH", "")
    )

    if not args.skip_build:
        gradle_command = [
            str(FRONTEND / "gradlew"),
            "--no-daemon",
            "--console=plain",
            "--warning-mode=all",
            f"-Dorg.gradle.java.home={args.gradle_jdk_home.resolve(strict=True)}",
            f"-Dorg.gradle.java.installations.paths={args.jdk17_home.resolve(strict=True)}",
            "bridgeJar",
            "observerAgentJar",
            "compileWorldAuthorityFdNativeAgent",
            "remapJar",
        ]
        run_checked(gradle_command, FRONTEND, environment, gradle_log, timeout=1200)
        cargo_command = [
            "cargo",
            "build",
            "--locked",
            "--features",
            "jvm-callback",
            "-p",
            "rs-fabric-runtime",
        ]
        run_checked(cargo_command, REPOSITORY, environment, cargo_log, timeout=1200)

    runtime = environment["CARGO_TARGET_DIR"] + "/debug/rs-fabric-runtime"
    frontend_jar = FRONTEND / "build" / "libs" / "rs-fabric-frontend-0.1.0.jar"
    bridge_jar = FRONTEND / "build" / "libs" / "rs-fabric-bridge.jar"
    observer_jar = FRONTEND / "build" / "libs" / "rs-fabric-frontend-agent.jar"
    native_agent = FRONTEND / "build" / "libs" / "librs-fabric-world-authority.so"
    for artifact in (Path(runtime), frontend_jar, bridge_jar, observer_jar, native_agent):
        if not artifact.is_file():
            raise RuntimeError(f"required runtime artifact is missing: {artifact}")

    rust_port = reserve_port()
    java_port = reserve_port()
    while java_port == rust_port:
        java_port = reserve_port()
    process = None
    try:
        install_fixture(source, fixture, frontend_jar, java_port, run_id)
        java_server_properties_sha256 = sha256(fixture / "server.properties")
        environment.update(
            {
                "RS_FABRIC_BIND": f"127.0.0.1:{rust_port}",
                "RS_FABRIC_OFFLINE_AUTH": "1",
            }
        )
        with runtime_log.open("wb") as log:
            process = subprocess.Popen(
                [runtime, "--m3-player-session", str(fixture)],
                cwd=fixture,
                env=environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        wait_for_markers(
            process,
            runtime_log,
            [WORLD_READY, SERVER_PROPERTIES_SNAPSHOT_APPLIED, JAVA_LISTENER_VERIFIED, TRANSPORT_READY],
            timeout=900,
        )

        with client_log.open("wb") as log:
            subprocess.run(
                [
                    sys.executable,
                    str(REPOSITORY / "scripts" / "phase1-smoke.py"),
                    "--host",
                    "127.0.0.1",
                    "--port",
                    str(rust_port),
                    "--timeout",
                    "90",
                    "--username",
                    "M3Installed",
                    "--allow-variable-spawn",
                    "--allow-uncompressed",
                    "--hold-open-seconds",
                    "2",
                ],
                cwd=REPOSITORY,
                env=environment,
                stdout=log,
                stderr=subprocess.STDOUT,
                check=True,
                timeout=120,
            )

        status = process.wait(timeout=300)
        if status != 0:
            raise RuntimeError(f"installed M3 runtime exited with {status}:\n{read_recent(runtime_log)}")
        output = runtime_log.read_text(encoding="utf-8", errors="replace")
        client_output = client_log.read_text(encoding="utf-8", errors="replace")
        for marker in (SESSION_COMPLETE, PROFILE_COMPLETE, "RS_FABRIC_M3_TICK_GATE_OBSERVATION_FLUSHED"):
            if marker not in output:
                raise RuntimeError(f"runtime evidence is missing {marker}:\n{output[-16000:]}")
        if (
            "LOGIN_AND_CHUNKS_OK" not in client_output
            or "M3_CLIENT_HOLD_OPEN_COMPLETE" not in client_output
        ):
            raise RuntimeError(
                "Protocol 763 client did not complete login, chunk receipt, and hold-open verification:\n"
                f"{client_output[-8000:]}"
            )
        if "marker_prepared=false marker_registered=false owner=java" not in output:
            raise RuntimeError("installed profile did not prove marker-free Java world ownership")
        java_listener_lines = [
            line for line in output.splitlines() if line.startswith(JAVA_LISTENER_VERIFIED)
        ]
        snapshot_lines = [
            line for line in output.splitlines() if line.startswith(SERVER_PROPERTIES_SNAPSHOT_APPLIED)
        ]
        minecraft_bind_lines = [
            line for line in output.splitlines() if "Starting Minecraft server on " in line
        ]
        expected_java_bind = f"127.0.0.1:{java_port}"
        expected_properties_sha256 = java_server_properties_sha256
        if len(snapshot_lines) != 1 or (
            f"sha256={expected_properties_sha256}" not in snapshot_lines[0]
        ):
            raise RuntimeError(
                "Minecraft did not load the exact immutable server.properties snapshot before binding"
            )
        if len(minecraft_bind_lines) != 1 or expected_java_bind not in minecraft_bind_lines[0]:
            raise RuntimeError(
                "Minecraft did not emit exactly one startup bind line for the expected loopback endpoint"
            )
        if output.index(snapshot_lines[0]) >= output.index(minecraft_bind_lines[0]):
            raise RuntimeError(
                "the immutable server.properties snapshot was not applied before Minecraft's listener bind"
            )
        if len(java_listener_lines) == 1 and output.index(minecraft_bind_lines[0]) >= output.index(
            java_listener_lines[0]
        ):
            raise RuntimeError("Minecraft listener bind verification was not emitted after startup")
        if len(java_listener_lines) != 1 or (
            f"bind={expected_java_bind}" not in java_listener_lines[0]
            or f"properties_sha256={expected_properties_sha256}" not in java_listener_lines[0]
            or "online_mode=false" not in java_listener_lines[0]
            or "rcon_listener=disabled" not in java_listener_lines[0]
            or "query_listener=disabled" not in java_listener_lines[0]
        ):
            raise RuntimeError(
                "installed profile did not verify the exact loopback Java listener, snapshot, and disabled auxiliary listeners"
            )
        if "RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY owner_map_ticks=" not in output or (
            "rust_owned_domain_mask=0 java_owned_domain_mask=2047" not in output
        ):
            raise RuntimeError("installed runtime did not retain the Java-owned world-domain mask")
        if "All dimensions are saved" not in output or "RS_FABRIC_PHASE4_STOP_CALLBACK_COMPLETE" not in output:
            raise RuntimeError("installed server did not save all dimensions and finish its stop callback")
        tick_summary = re.search(
            r"RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session "
            r"rust_grants=(\d+) java_acks=(\d+) failure=None",
            output,
        )
        if tick_summary is None or tick_summary.group(1) != tick_summary.group(2):
            raise RuntimeError("installed runtime did not finish with matching Rust grants and Java ACKs")
        completed_sessions = [
            line for line in output.splitlines() if line.startswith(SESSION_COMPLETE)
        ]
        if len(completed_sessions) != 1 or "rust_disconnect=true java_close=true" not in completed_sessions[0]:
            raise RuntimeError("installed runtime did not close exactly one complete Rust/Java player session")
        observer_report_lines = [
            line for line in output.splitlines() if line.startswith(OBSERVER_REPORT_RESERVED)
        ]
        if len(observer_report_lines) != 1:
            raise RuntimeError("runtime did not reserve exactly one observer report path")
        observer_report_source = Path(observer_report_lines[0][len(OBSERVER_REPORT_RESERVED) :])
        if not observer_report_source.is_file():
            raise RuntimeError(f"M3 observer did not publish its report: {observer_report_source}")
        observer_report = evidence / "observer-report.json"
        shutil.copy2(observer_report_source, observer_report)
        observer_data = json.loads(observer_report.read_text(encoding="utf-8"))
        observer_requirements = {
            "schemaVersion": 1,
            "capturePoint": "class-definition-input",
            "probeClass": "net/minecraft/server/MinecraftServer",
            "probeMarkerObserved": True,
            "inFlightClassObservationCount": 0,
            "droppedClassCount": 0,
            "oversizedClassFileCount": 0,
            "mixinMethodObservationsComplete": True,
        }
        mismatched_observer_fields = {
            key: (observer_data.get(key), expected)
            for key, expected in observer_requirements.items()
            if observer_data.get(key) != expected
        }
        if mismatched_observer_fields or observer_data.get("capturedClassCount", 0) <= 0:
            raise RuntimeError(
                f"post-Mixin observer report is incomplete: {mismatched_observer_fields}; "
                f"capturedClassCount={observer_data.get('capturedClassCount')}"
            )

        report = {
            "schema": 1,
            "runtimeCommand": "--m3-player-session",
            "serverSource": str(source),
            "fixture": str(fixture),
            "world": f"rs-fabric-m3-{run_id}",
            "minecraftVersion": "1.20.1",
            "fabricLoaderVersion": "0.19.5",
            "rustBind": f"127.0.0.1:{rust_port}",
            "javaServerBind": f"127.0.0.1:{java_port}",
            "runtimeExitCode": status,
            "markers": [
                WORLD_READY,
                SERVER_PROPERTIES_SNAPSHOT_APPLIED,
                JAVA_LISTENER_VERIFIED,
                TRANSPORT_READY,
                SESSION_COMPLETE,
                PROFILE_COMPLETE,
            ],
            "javaServerListener": {
                "bind": expected_java_bind,
                "serverPropertiesSha256": expected_properties_sha256,
                "verifiedByJavaRuntime": True,
                "onlineMode": False,
                "rconListener": "disabled",
                "queryListener": "disabled",
            },
            "rustGrants": int(tick_summary.group(1)),
            "javaAcknowledgements": int(tick_summary.group(2)),
            "completedSessions": len(completed_sessions),
            "observer": {
                "capturedClassCount": observer_data["capturedClassCount"],
                "observedMixinMethodCount": observer_data["observedMixinMethodCount"],
                "mixinMethodObservationsComplete": observer_data["mixinMethodObservationsComplete"],
                "probeMarkerObserved": observer_data["probeMarkerObserved"],
            },
            "logs": {
                "runtime": {"path": runtime_log.name, "bytes": runtime_log.stat().st_size, "sha256": sha256(runtime_log)},
                "client": {"path": client_log.name, "bytes": client_log.stat().st_size, "sha256": sha256(client_log)},
                "observerReport": {"path": observer_report.name, "bytes": observer_report.stat().st_size, "sha256": sha256(observer_report)},
            },
            "buildLogs": None if args.skip_build else {
                "gradle": {"path": gradle_log.name, "bytes": gradle_log.stat().st_size, "sha256": sha256(gradle_log)},
                "cargo": {"path": cargo_log.name, "bytes": cargo_log.stat().st_size, "sha256": sha256(cargo_log)},
            },
            "scope": "one offline Protocol 763 session through Rust transport into an installed Fabric 1.20.1 server; this does not claim Rust world mutation or M3 Exit",
        }
        report_path = evidence / "result.json"
        report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"M3_INSTALLED_PLAYER_SESSION_OK report={report_path} sha256={sha256(report_path)}")
        observer_report_source.unlink()
        observer_report_source.with_name(observer_report_source.name + ".lock").unlink(missing_ok=True)
    finally:
        if process is not None and process.poll() is None:
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                process.wait(timeout=30)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait(timeout=30)
        if not args.keep_fixture and fixture.is_dir():
            remove_owned_fixture(fixture)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Verify the frontend Mixin plugin starts in standalone Full Java without the JNI bridge JAR."""

import argparse
import atexit
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import time
import uuid


REPOSITORY = Path(__file__).resolve().parents[1]
DEFAULT_CACHE_ROOT = REPOSITORY.parent / "rs-fabric-cache" / "goal-m3-production-player-profile"


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def reserve_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def read_log(path):
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except FileNotFoundError:
        return ""


def prepare_fixture(source, destination, frontend_jar, port, run_id):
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
        (destination / ".rs-fabric-full-java-mixin-fixture").write_text(
            "created by scripts/m3-full-java-mixin-compat-smoke.py\n", encoding="ascii"
        )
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
                f"level-name=rs-fabric-full-java-{run_id}",
                "server-ip=127.0.0.1",
                f"server-port={port}",
                "online-mode=false",
                "motd=RS-Fabric standalone Full Java Mixin compatibility",
                "enable-rcon=false",
                "enable-query=false",
                "view-distance=3",
                "simulation-distance=3",
            )
        )
        + "\n",
        encoding="ascii",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-directory", type=Path, required=True)
    parser.add_argument("--frontend-jar", type=Path, required=True)
    parser.add_argument(
        "--jdk17-home",
        type=Path,
        default=REPOSITORY.parent / "rs-fabric-cache" / "toolchains" / "jdk-17",
    )
    parser.add_argument("--cache-root", type=Path, default=DEFAULT_CACHE_ROOT / "full-java-mixin")
    parser.add_argument("--startup-timeout", type=int, default=180)
    args = parser.parse_args()

    source = args.server_directory.resolve(strict=True)
    frontend_jar = args.frontend_jar.resolve(strict=True)
    jdk17_home = args.jdk17_home.resolve(strict=True)
    java = jdk17_home / "bin" / "java"
    if not java.is_file():
        raise SystemExit(f"Java 17 executable is missing: {java}")

    cache_root = args.cache_root.resolve()
    temporary_root = cache_root / "tmp"
    temporary_root.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex
    fixture = cache_root / "fixtures" / run_id
    fixture.parent.mkdir(parents=True, exist_ok=True)
    log_path = cache_root / "logs" / f"{run_id}.log"
    log_path.parent.mkdir(parents=True, exist_ok=True)

    process = None

    def cleanup():
        if process is not None and process.poll() is None:
            try:
                process.terminate()
            except ProcessLookupError:
                pass
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=10)
        if fixture.is_symlink() or not fixture.is_dir():
            return
        marker = fixture / ".rs-fabric-full-java-mixin-fixture"
        if not marker.is_symlink() and marker.is_file() and marker.read_text(encoding="ascii") == (
            "created by scripts/m3-full-java-mixin-compat-smoke.py\n"
        ):
            shutil.rmtree(fixture)

    atexit.register(cleanup)
    port = reserve_port()
    prepare_fixture(source, fixture, frontend_jar, port, run_id)

    environment = os.environ.copy()
    environment.update(
        {
            "TMPDIR": str(temporary_root),
            "JAVA_HOME": str(jdk17_home),
            "PATH": str(jdk17_home / "bin") + os.pathsep + environment.get("PATH", ""),
        }
    )
    for variable in ("CLASSPATH", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"):
        environment.pop(variable, None)
    command = [str(java), "-jar", "fabric-server-launch.jar", "nogui"]
    with log_path.open("wb") as log:
        process = subprocess.Popen(
            command,
            cwd=fixture,
            env=environment,
            stdin=subprocess.PIPE,
            stdout=log,
            stderr=subprocess.STDOUT,
        )
        deadline = time.monotonic() + args.startup_timeout
        while time.monotonic() < deadline:
            output = read_log(log_path)
            if "Done (" in output:
                process.stdin.write(b"stop\n")
                process.stdin.flush()
                process.stdin.close()
                break
            if process.poll() is not None:
                raise RuntimeError(f"standalone Fabric server exited during startup ({process.returncode}):\n{output}")
            time.sleep(0.25)
        else:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=10)
            raise TimeoutError(f"standalone Fabric server did not become ready in {args.startup_timeout}s")

        try:
            status = process.wait(timeout=60)
        except subprocess.TimeoutExpired:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=10)
            raise TimeoutError("standalone Fabric server did not stop after the console stop command")

    output = read_log(log_path)
    required_markers = ("Loading Minecraft 1.20.1", "MIXIN Subsystem", "Done (", "Stopping server")
    missing_markers = [marker for marker in required_markers if marker not in output]
    if status != 0 or missing_markers:
        raise RuntimeError(
            f"standalone Full Java Mixin smoke failed: exit={status}, missing={missing_markers}\n{output[-16000:]}"
        )
    if "M3ServerPropertiesBridge" in output or "Phase4NativeEventBridge" in output:
        raise RuntimeError("standalone Full Java startup unexpectedly attempted to load the JNI bridge")
    if "RS_FABRIC_M3_SERVER_PROPERTIES_SNAPSHOT_APPLIED" in output:
        raise RuntimeError("standalone Full Java startup incorrectly applied the M3 properties snapshot Mixin")

    cleanup()
    if fixture.exists():
        raise RuntimeError(f"standalone Full Java fixture cleanup did not remove its owned fixture: {fixture}")

    report = {
        "schema": 1,
        "javaMode": "standalone-full-java",
        "runtimeBridgeOnSystemClasspath": False,
        "m3TickGate": False,
        "minecraftVersion": "1.20.1",
        "fabricLoaderVersion": "0.19.5",
        "javaVersion": subprocess.run(
            [str(java), "-version"], capture_output=True, check=True, text=True
        ).stderr.splitlines()[0],
        "listener": f"127.0.0.1:{port}",
        "startupAndStop": "passed",
        "m3SnapshotMixinApplied": False,
        "exitCode": status,
        "fixture": str(fixture),
        "fixtureRemovedBeforeReport": not fixture.exists(),
        "log": {"path": str(log_path), "bytes": log_path.stat().st_size, "sha256": sha256(log_path)},
    }
    report_path = cache_root / "reports" / f"{run_id}.json"
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(f"M3_STANDALONE_FULL_JAVA_MIXIN_OK report={report_path} sha256={sha256(report_path)}")


if __name__ == "__main__":
    main()

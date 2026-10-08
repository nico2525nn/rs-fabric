#!/usr/bin/env python3
"""Launches the pinned Fabric server and verifies post-Mixin observation."""

import json
import os
from pathlib import Path
import queue
import signal
import socket
import subprocess
import sys
import threading
import time


READY_MARKER = "RS_FABRIC_PHASE2_MIXIN_OK"
EXPECTED_MIXIN_MARKER = "rs-fabric-phase2-post-mixin-v1"
EXPECTED_CLASS = "net/minecraft/server/MinecraftServer"
EXPECTED_JAVA_MAJOR = 17


def read_output(process, lines):
    for line in process.stdout:
        sys.stdout.write(line)
        sys.stdout.flush()
        lines.put(line)


def stop_process_group(process, signum):
    if process.poll() is not None:
        return
    try:
        os.killpg(process.pid, signum)
    except ProcessLookupError:
        pass


def validate_report(report_path):
    report = json.loads(report_path.read_text(encoding="utf-8"))
    assert report["schemaVersion"] == 1, report
    assert report["observer"] == "java.lang.instrument.ClassFileTransformer", report
    assert report["capturePoint"] == "class-definition-input", report
    assert report["probeClass"] == EXPECTED_CLASS, report
    assert report["probeMarker"] == EXPECTED_MIXIN_MARKER, report
    assert report["probeMarkerObserved"] is True, report
    assert report["capturedClassCount"] > 0, report
    assert report["droppedClassCount"] == 0, report

    probe = [entry for entry in report["classes"] if entry["internalName"] == EXPECTED_CLASS]
    assert probe, "MinecraftServer bytes were not observed"
    assert any(entry["probeMarkerPresent"] for entry in probe), probe
    for entry in probe:
        assert entry["byteLength"] > 0, entry
        assert entry["classFileMajorVersion"] == 61, entry
        assert len(entry["sha256"]) == 64, entry
        assert all(character in "0123456789abcdef" for character in entry["sha256"]), entry
        assert "Knot" in entry["loaderClass"], entry

    return probe[0]


def run_smoke():
    project = Path(__file__).resolve().parents[1]
    gradlew = project / "gradlew"
    report_path = project / "build" / "phase2-observations.json"
    run_directory = project / "build" / "phase2-run"
    run_directory.mkdir(parents=True, exist_ok=True)
    (run_directory / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    report_path.unlink(missing_ok=True)

    environment = os.environ.copy()
    command = [str(gradlew), "--no-daemon", "--console=plain", "--warning-mode=all"]
    jdk17_home = environment.get("RS_FABRIC_JDK17_HOME")
    if jdk17_home:
        command.append(f"-Dorg.gradle.java.installations.paths={jdk17_home}")
    command.append("runServer")
    process = subprocess.Popen(
        command,
        cwd=project,
        env=environment,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
        start_new_session=True,
    )
    lines = queue.Queue()
    seen_lines = []
    reader = threading.Thread(target=read_output, args=(process, lines), daemon=True)
    reader.start()
    deadline = time.monotonic() + 600
    ready_line = None
    done_line = None

    try:
        while time.monotonic() < deadline:
            if process.poll() is not None and not reader.is_alive() and lines.empty():
                raise RuntimeError(f"Gradle runServer exited early with status {process.returncode}")
            try:
                line = lines.get(timeout=0.25)
            except queue.Empty:
                continue
            seen_lines.append(line)
            if "ERROR" in line or "Exception" in line:
                raise RuntimeError(f"server startup reported an error: {line.rstrip()}")
            if READY_MARKER in line:
                ready_line = line.rstrip()
            if "Done (" in line:
                done_line = line.rstrip()
                if ready_line is not None:
                    break

        if ready_line is None or done_line is None:
            raise TimeoutError("Fabric server did not finish startup with the Mixin probe within 600 seconds")
        if f"java={EXPECTED_JAVA_MAJOR}" not in ready_line:
            raise AssertionError(f"server is not running on Java {EXPECTED_JAVA_MAJOR}: {ready_line}")
        bind_lines = [line for line in seen_lines if "Starting Minecraft server on" in line]
        if not any("127.0.0.1:25566" in line for line in bind_lines):
            raise AssertionError(f"server did not report its loopback bind: {bind_lines}")
        if any("0.0.0.0:25566" in line for line in bind_lines):
            raise AssertionError(f"server listened on a non-loopback address: {bind_lines}")

        with socket.create_connection(("127.0.0.1", 25566), timeout=2):
            pass

        if process.stdin is None:
            raise RuntimeError("Gradle server process has no console input")
        process.stdin.write("stop\n")
        process.stdin.flush()
        try:
            status = process.wait(timeout=90)
        except subprocess.TimeoutExpired as error:
            raise TimeoutError("Fabric server did not stop after the stop command") from error
        if status != 0:
            raise RuntimeError(f"Gradle runServer exited with status {status}")
        reader.join(timeout=5)

        if not report_path.is_file():
            raise FileNotFoundError(f"post-Mixin observation report was not written: {report_path}")
        observation = validate_report(report_path)
        print(
            "PHASE2_POST_MIXIN_OK "
            f"class={observation['internalName']} "
            f"bytes={observation['byteLength']} "
            f"sha256={observation['sha256']} "
            f"mixin_marker={EXPECTED_MIXIN_MARKER}"
        )
    finally:
        if process.poll() is None:
            stop_process_group(process, signal.SIGINT)
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                stop_process_group(process, signal.SIGTERM)
                process.wait(timeout=15)


if __name__ == "__main__":
    run_smoke()

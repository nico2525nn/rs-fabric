#!/usr/bin/env python3
"""Builds the Java bridge, calls it from the Rust runtime, and verifies login."""

import os
from pathlib import Path
import queue
import signal
import socket
import subprocess
import sys
import threading
import time


CALLBACK_MARKER = "RS_FABRIC_PHASE3_JVM_CALLBACK_OK"
CALLBACK_RESPONSE = "17|jvm-callback:from-rust-server-雪🚀"


def stream_output(process, lines):
    for line in process.stdout:
        sys.stdout.write(line)
        sys.stdout.flush()
        lines.put(line)


def stop_process_group(process, signum):
    if process.poll() is not None:
        return
    if os.name == "nt":
        if signum == signal.SIGINT:
            process.send_signal(signal.CTRL_BREAK_EVENT)
        else:
            process.terminate()
        return
    try:
        os.killpg(process.pid, signum)
    except ProcessLookupError:
        pass


def java_environment(environment, java_home):
    environment["JAVA_HOME"] = str(java_home)
    environment["PATH"] = str(java_home / "bin") + os.pathsep + environment.get("PATH", "")
    library_directories = [java_home / "lib" / "server", java_home / "lib"]
    if sys.platform == "darwin":
        variable = "DYLD_LIBRARY_PATH"
    elif os.name == "nt":
        variable = "PATH"
        library_directories = [java_home / "bin" / "server", java_home / "bin"]
    else:
        variable = "LD_LIBRARY_PATH"
    existing = environment.get(variable, "")
    environment[variable] = os.pathsep.join(
        [str(path) for path in library_directories if path.is_dir()]
        + ([existing] if existing else [])
    )


def wait_for_loopback(process, port, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"Rust server exited with status {process.returncode}")
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.5):
                return
        except OSError:
            time.sleep(0.25)
    raise TimeoutError(f"Rust server did not listen on 127.0.0.1:{port} within {timeout} seconds")


def run_smoke():
    repository = Path(__file__).resolve().parents[1]
    frontend = repository / "fabric-frontend"
    environment = os.environ.copy()
    configured_java_home = environment.get("RS_FABRIC_JDK17_HOME") or environment.get("JAVA_HOME")
    if not configured_java_home:
        raise RuntimeError("set RS_FABRIC_JDK17_HOME or JAVA_HOME to a Java 17 installation")
    java_home = Path(configured_java_home).expanduser().resolve()
    if not (java_home / "bin" / ("java.exe" if os.name == "nt" else "java")).is_file():
        raise FileNotFoundError(f"Java executable not found under {java_home}")

    wrapper = frontend / ("gradlew.bat" if os.name == "nt" else "gradlew")
    gradle = [str(wrapper), "--no-daemon", "--console=plain", "--warning-mode=all"]
    gradle.append(f"-Dorg.gradle.java.installations.paths={java_home}")
    gradle.extend(["bridgeJar", "test", "remapJar"])
    gradle_environment = environment.copy()
    gradle_jdk_home = gradle_environment.get("RS_FABRIC_GRADLE_JDK_HOME")
    if gradle_jdk_home:
        gradle_jdk_home = str(Path(gradle_jdk_home).expanduser().resolve())
        gradle_environment["JAVA_HOME"] = gradle_jdk_home
        gradle_environment["PATH"] = (
            str(Path(gradle_jdk_home) / "bin")
            + os.pathsep
            + gradle_environment.get("PATH", "")
        )
    subprocess.run(gradle, cwd=frontend, env=gradle_environment, check=True)

    callback_jar = frontend / "build" / "libs" / "rs-fabric-bridge.jar"
    if not callback_jar.is_file():
        raise FileNotFoundError(f"Gradle did not produce the Java bridge jar: {callback_jar}")

    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    environment["RS_FABRIC_BIND"] = f"127.0.0.1:{port}"
    environment["RS_FABRIC_OFFLINE_AUTH"] = "1"
    environment["RS_FABRIC_JNI_CHECK"] = "1"
    environment["RS_FABRIC_JVM_CALLBACK_JAR"] = str(callback_jar.resolve())
    java_environment(environment, java_home)
    if environment.get("RS_FABRIC_JDK17_HOME"):
        # Prove the runtime selects the configured JVM explicitly, even when
        # JAVA_HOME is absent and the Java on PATH is the Gradle host version.
        environment.pop("JAVA_HOME", None)
        if sys.platform.startswith("linux"):
            environment.pop("LD_LIBRARY_PATH", None)
        if gradle_jdk_home:
            environment["PATH"] = (
                str(Path(gradle_jdk_home) / "bin")
                + os.pathsep
                + environment.get("PATH", "")
            )
    command = [
        "cargo",
        "run",
        "--locked",
        "--features",
        "jvm-callback",
        "-p",
        "rs-fabric-runtime",
    ]
    process_options = (
        {"creationflags": subprocess.CREATE_NEW_PROCESS_GROUP}
        if os.name == "nt"
        else {"start_new_session": True}
    )
    process = subprocess.Popen(
        command,
        cwd=repository,
        env=environment,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
        **process_options,
    )
    lines = queue.Queue()
    reader = threading.Thread(target=stream_output, args=(process, lines), daemon=True)
    reader.start()
    deadline = time.monotonic() + 600
    callback_line = None

    try:
        while time.monotonic() < deadline:
            if process.poll() is not None and not reader.is_alive() and lines.empty():
                raise RuntimeError(f"Rust runtime exited before server smoke with status {process.returncode}")
            try:
                line = lines.get(timeout=0.25)
            except queue.Empty:
                continue
            if CALLBACK_MARKER in line:
                callback_line = line.rstrip()
                break
            if "JVM callback startup failed" in line or "panicked at" in line:
                raise RuntimeError(f"Rust-to-JVM callback failed: {line.rstrip()}")

        if callback_line is None:
            raise TimeoutError("Rust runtime did not complete its JVM callback within 600 seconds")
        if CALLBACK_RESPONSE not in callback_line:
            raise AssertionError(f"unexpected Java callback response: {callback_line}")

        wait_for_loopback(process, port, timeout=60)
        subprocess.run(
            [
                sys.executable,
                str(repository / "scripts" / "phase1-smoke.py"),
                "--host",
                "127.0.0.1",
                "--port",
                str(port),
            ],
            cwd=repository,
            env=environment,
            check=True,
            timeout=180,
        )
        print("PHASE3_JVM_AND_PROTOCOL_OK")
    finally:
        if process.poll() is None:
            stop_process_group(process, signal.SIGINT)
            try:
                process.wait(timeout=20)
            except subprocess.TimeoutExpired:
                stop_process_group(process, signal.SIGTERM)
                process.wait(timeout=20)
        reader.join(timeout=5)


if __name__ == "__main__":
    run_smoke()

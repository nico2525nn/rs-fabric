#!/usr/bin/env python3
"""Run the focused Java/JNI regression for M3 terminal session stop-drain."""

from __future__ import annotations

import argparse
import atexit
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import uuid
import xml.etree.ElementTree as ET


REPOSITORY = Path(__file__).resolve().parents[1]
TEST_CLASS = "dev.rsfabric.frontend.M3PlayerSessionBridgeTest"
CARGO_TEST = "terminal_java_bridge_close_keeps_world_gate_then_rust_stop_drain_retires_sessions"
EXPECTED_JAVA_TESTS = 9
EXPECTED_BRIDGE_JAR_SHA256 = "a336033e08434b9e404258920d6b97e2624b6775c6a14233a2bd7900e9c82e4f"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def run_logged(command: list[str], cwd: Path, environment: dict[str, str], log: Path, timeout: int) -> None:
    with log.open("wb") as output:
        result = subprocess.run(
            command,
            cwd=cwd,
            env=environment,
            stdin=subprocess.DEVNULL,
            stdout=output,
            stderr=subprocess.STDOUT,
            timeout=timeout,
            check=False,
        )
    if result.returncode != 0:
        tail = log.read_text(encoding="utf-8", errors="replace")[-12_000:]
        raise RuntimeError(f"command failed with exit {result.returncode}: {command!r}\n{tail}")


def run(args: argparse.Namespace) -> dict[str, object]:
    cache_root = args.cache_root.expanduser().resolve()
    cache_root.mkdir(parents=True, exist_ok=True)
    run_id = uuid.uuid4().hex[:16]
    run_directory = cache_root / "runs" / run_id
    temporary_directory = run_directory / "tmp"
    verification_directory = cache_root / "verification" / "m3-terminal-stop-drain-jni"
    verification_directory.mkdir(parents=True, exist_ok=True)
    evidence_directory = cache_root / "evidence"
    evidence_directory.mkdir(parents=True, exist_ok=True)

    gradle_jdk = args.gradle_jdk_home.resolve(strict=True)
    java17 = args.jdk17_home.resolve(strict=True)
    if not (gradle_jdk / "bin/java").is_file() or not (java17 / "bin/java").is_file():
        raise ValueError("Gradle JDK and Java 17 homes must contain bin/java")
    runtime_target = run_directory / "cargo-target"

    environment = dict(os.environ)
    for key in ("DISPLAY", "WAYLAND_DISPLAY", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS", "PULSE_SERVER", "PIPEWIRE_REMOTE"):
        environment.pop(key, None)
    environment["TMPDIR"] = str(temporary_directory)
    environment["PYTHONDONTWRITEBYTECODE"] = "1"
    environment["CARGO_TARGET_DIR"] = str(runtime_target)
    environment["RS_FABRIC_JDK17_HOME"] = str(java17)
    gradle_log = verification_directory / f"{run_id}-gradle.log"
    rust_format_log = verification_directory / f"{run_id}-cargo-fmt.log"
    rust_test_log = verification_directory / f"{run_id}-cargo-test.log"
    cleanup_log = verification_directory / f"{run_id}-cleanup.log"
    bridge_jar = REPOSITORY / "fabric-frontend/build/libs/rs-fabric-bridge.jar"
    test_xml = REPOSITORY / "fabric-frontend/build/test-results/test/TEST-dev.rsfabric.frontend.M3PlayerSessionBridgeTest.xml"
    retained_test_xml = evidence_directory / f"{run_id}-TEST-dev.rsfabric.frontend.M3PlayerSessionBridgeTest.xml"

    initial_status = subprocess.run(
        ["git", "status", "--porcelain"],
        cwd=REPOSITORY,
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    if initial_status.strip():
        raise RuntimeError("source-bound JNI verification requires a clean Git worktree")

    cleanup_done = False

    def cleanup_outputs() -> dict[str, bool]:
        nonlocal cleanup_done
        if cleanup_done:
            return {
                "cargoTargetRemoved": True,
                "gradleBuildRemoved": True,
                "gradleProjectCacheRemoved": True,
                "gradleLogsRemoved": True,
                "taskRunRemoved": True,
            }
        cleanup_log.parent.mkdir(parents=True, exist_ok=True)
        with cleanup_log.open("wb") as output:
            if runtime_target.exists():
                result = subprocess.run(
                    ["cargo", "clean", "--target-dir", str(runtime_target)],
                    cwd=REPOSITORY,
                    env=environment,
                    stdin=subprocess.DEVNULL,
                    stdout=output,
                    stderr=subprocess.STDOUT,
                    timeout=120,
                    check=False,
                )
                if result.returncode != 0:
                    raise RuntimeError(f"cargo clean failed with exit {result.returncode}: {cleanup_log}")
            if test_xml.is_file() and not retained_test_xml.exists():
                shutil.copyfile(test_xml, retained_test_xml)
            for generated in (
                REPOSITORY / "fabric-frontend/build",
                REPOSITORY / "fabric-frontend/.gradle",
                REPOSITORY / "fabric-frontend/logs",
            ):
                if generated.is_dir():
                    shutil.rmtree(generated)
            if run_directory.exists():
                shutil.rmtree(run_directory)
        cleanup_done = True
        return {
            "cargoTargetRemoved": not runtime_target.exists(),
            "gradleBuildRemoved": not (REPOSITORY / "fabric-frontend/build").exists(),
            "gradleProjectCacheRemoved": not (REPOSITORY / "fabric-frontend/.gradle").exists(),
            "gradleLogsRemoved": not (REPOSITORY / "fabric-frontend/logs").exists(),
            "taskRunRemoved": not run_directory.exists(),
        }

    def cleanup_on_exit() -> None:
        try:
            cleanup_outputs()
        except Exception as error:
            print(f"M3_TERMINAL_STOP_DRAIN_CLEANUP_FAILED {type(error).__name__}: {error}", file=sys.stderr)

    atexit.register(cleanup_on_exit)

    temporary_directory.mkdir(parents=True, exist_ok=True)
    run_logged(
        [
            "./gradlew",
            "--no-daemon",
            f"-Dorg.gradle.java.home={gradle_jdk}",
            "bridgeJar",
            "test",
            "--tests",
            TEST_CLASS,
        ],
        REPOSITORY / "fabric-frontend",
        environment,
        gradle_log,
        args.timeout,
    )
    if not bridge_jar.is_file():
        raise RuntimeError(f"Gradle did not produce the production bridge jar: {bridge_jar}")
    bridge_jar_sha256 = sha256(bridge_jar)
    if bridge_jar_sha256 != EXPECTED_BRIDGE_JAR_SHA256:
        raise RuntimeError(
            f"production bridge jar hash changed: expected {EXPECTED_BRIDGE_JAR_SHA256}, found {bridge_jar_sha256}"
        )
    if not test_xml.is_file():
        raise RuntimeError(f"Gradle did not produce the focused Java test XML: {test_xml}")
    test_summary = ET.parse(test_xml).getroot()
    java_tests = int(test_summary.attrib.get("tests", "0"))
    if java_tests != EXPECTED_JAVA_TESTS:
        raise RuntimeError(
            f"focused Java test XML has {java_tests} tests; expected exactly {EXPECTED_JAVA_TESTS}: {test_xml}"
        )
    if any(int(test_summary.attrib.get(key, "0")) != 0 for key in ("failures", "errors", "skipped")):
        raise RuntimeError(f"focused Java test XML contains a failure: {test_xml}")

    run_logged(
        ["cargo", "fmt", "--all", "--", "--check"],
        REPOSITORY,
        environment,
        rust_format_log,
        args.timeout,
    )
    environment["RS_FABRIC_TEST_BRIDGE_JAR"] = str(bridge_jar.resolve())
    run_logged(
        [
            "cargo",
            "test",
            "--locked",
            "--features",
            "jvm-callback",
            "-p",
            "rs-fabric-runtime",
            CARGO_TEST,
            "--",
            "--ignored",
            "--nocapture",
        ],
        REPOSITORY,
        environment,
        rust_test_log,
        args.timeout,
    )
    rust_text = rust_test_log.read_text(encoding="utf-8", errors="replace")
    required_markers = (
        "RS_FABRIC_M3_RUST_TRANSPORT_STOP_DRAIN_COMPLETE retired_sessions=2 completed_sessions=2",
        "RS_FABRIC_M3_TERMINAL_STOP_DRAIN_JNI_TEST_PASS owner_generation=1 sibling_generation=2",
        "RS_FABRIC_M3_TERMINAL_STOP_DRAIN_RUST_CLIENTS_DISCONNECTED clients=2 disconnect_packets=2",
    )
    for marker in required_markers:
        if marker not in rust_text:
            raise RuntimeError(f"Rust/JNI test log lacks required stop-drain marker: {marker}")

    shutil.copyfile(test_xml, retained_test_xml)
    cleanup_result = cleanup_outputs()
    if not all(cleanup_result.values()):
        raise RuntimeError(f"verification outputs were not fully removed: {cleanup_result}")
    source_status = subprocess.run(
        ["git", "status", "--porcelain"],
        cwd=REPOSITORY,
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    if source_status.strip():
        raise RuntimeError("source-bound JNI verification ended with a dirty Git worktree")
    revision = subprocess.run(
        ["git", "rev-parse", "HEAD"], cwd=REPOSITORY, check=True, capture_output=True, text=True
    ).stdout.strip()
    tree = subprocess.run(
        ["git", "rev-parse", "HEAD^{tree}"], cwd=REPOSITORY, check=True, capture_output=True, text=True
    ).stdout.strip()
    atexit.unregister(cleanup_on_exit)
    report = {
        "schemaVersion": 1,
        "result": "passed",
        "capturedAtUtc": datetime.now(timezone.utc).isoformat(),
        "sourceCommit": revision,
        "sourceTree": tree,
        "workingTreeClean": True,
        "javaTestClass": TEST_CLASS,
        "javaTests": java_tests,
        "javaFailures": int(test_summary.attrib["failures"]),
        "productionBridgeJarSha256": bridge_jar_sha256,
        "rustTest": CARGO_TEST,
        "rustStopDrain": "retired_sessions=2 completed_sessions=2 active_sessions=0",
        "rustClients": "2 present Client components removed; 2 DisconnectS2c packets reached mock transports",
        "worldReceiptGate": "mismatched receipt rejected; exact receipt accepted after drain",
        "gradleLog": {"path": str(gradle_log), "sha256": sha256(gradle_log)},
        "javaTestXml": {"path": str(retained_test_xml), "sha256": sha256(retained_test_xml)},
        "rustFormatLog": {"path": str(rust_format_log), "sha256": sha256(rust_format_log)},
        "rustTestLog": {"path": str(rust_test_log), "sha256": sha256(rust_test_log)},
        "cleanup": cleanup_result,
        "cleanupLog": {"path": str(cleanup_log), "sha256": sha256(cleanup_log)},
        "hostedActionsDispatched": False,
        "minecraftServerLaunched": False,
        "guiOrAudioLaunched": False,
    }
    report_path = evidence_directory / f"m3-terminal-stop-drain-jni-{run_id}.json"
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gradle-jdk-home", type=Path, default=Path("/usr/lib/jvm/java-25-openjdk-amd64"))
    parser.add_argument(
        "--jdk17-home",
        type=Path,
        default=Path.home() / ".cache/rs-fabric-goal-m3/internal-toolchains/jdk-17",
    )
    parser.add_argument(
        "--cache-root",
        type=Path,
        default=Path.home() / ".cache/rs-fabric-m3-terminal-stop-drain-jni",
    )
    parser.add_argument("--timeout", type=int, default=300)
    args = parser.parse_args()
    if not 30 <= args.timeout <= 900:
        parser.error("--timeout must be between 30 and 900 seconds")
    try:
        run(args)
    except (OSError, RuntimeError, subprocess.SubprocessError, ValueError) as error:
        print(f"M3_TERMINAL_STOP_DRAIN_JNI_FAILED {type(error).__name__}: {error}", file=sys.stderr)
        raise SystemExit(1) from error


if __name__ == "__main__":
    main()

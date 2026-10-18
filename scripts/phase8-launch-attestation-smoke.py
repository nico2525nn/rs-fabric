#!/usr/bin/env python3
"""Generate a real Gradle launch attestation and validate it through Rust's resolver."""

import os
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parents[1]
TEST_NAME = "execution_profile::tests::gradle_generated_attestation_is_accepted_by_the_production_resolver"


def main():
    environment = os.environ.copy()
    persistent_tmp = Path(environment.get("TMPDIR", ROOT / "build" / "tmp" / "attestation-smoke")).resolve()
    if persistent_tmp == Path("/tmp") or Path("/tmp") in persistent_tmp.parents:
        raise RuntimeError("launch attestation smoke requires a persistent TMPDIR")
    persistent_tmp.mkdir(parents=True, exist_ok=True)
    environment["TMPDIR"] = str(persistent_tmp)
    environment.pop("RS_FABRIC_GAME_DIRECTORY", None)

    frontend = ROOT / "fabric-frontend"
    gradle = environment.get("GRADLEW", str(frontend / "gradlew"))
    gradle_command = [gradle, "--no-daemon", "--console=plain"]
    gradle_jdk = environment.get("RS_FABRIC_GRADLE_JDK_HOME") or environment.get("JAVA_HOME")
    if gradle_jdk:
        gradle_command.append(f"-Dorg.gradle.java.home={gradle_jdk}")
    jdk17 = environment.get("RS_FABRIC_JDK17_HOME")
    if jdk17:
        gradle_command.append(f"-Dorg.gradle.java.installations.paths={jdk17}")
    gradle_command.append(f"-Prsfabric.phase4RunDirectoryName=phase8-attestation-{os.getpid()}")
    gradle_command.append("writeEmbeddedRuntimeConfig")
    subprocess.run(
        gradle_command,
        check=True,
        cwd=frontend,
        env=environment,
    )

    config = ROOT / "fabric-frontend" / "build" / "phase4" / "embedded-runtime.json"
    if not config.is_file():
        raise RuntimeError(f"Gradle did not generate the expected launch config: {config}")
    environment["RS_FABRIC_TEST_GENERATED_LAUNCH_CONFIG"] = str(config)
    subprocess.run(
        [
            environment.get("CARGO", "cargo"),
            "test",
            "--locked",
            "--features",
            "jvm-callback",
            "-p",
            "rs-fabric-runtime",
            "--lib",
            "--",
            "--exact",
            TEST_NAME,
            "--ignored",
            "--nocapture",
        ],
        check=True,
        cwd=ROOT,
        env=environment,
    )
    print("PHASE8_GENERATED_LAUNCH_ATTESTATION_RUST_RESOLVER_OK")


if __name__ == "__main__":
    main()

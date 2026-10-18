#!/usr/bin/env python3
"""Exercise the effective-properties bridge through the production JNI agent."""

import fcntl
import hashlib
import os
from pathlib import Path
import re
import select
import subprocess
import sys
import time
import uuid


ROOT = Path(__file__).resolve().parents[1]
PROPERTIES = b"level-name=jni-e2e-world\nserver-ip=::ffff:127.0.0.1\nserver-port=0\n"
EXPECTED_SUCCESS_LINE = re.compile(r"^RS_FABRIC_PROPERTIES_JNI_E2E_OK raw=([0-9a-f]{64}) loaded=([0-9a-f]{64})$", re.MULTILINE)
EXPECTED_LIFECYCLE_EVIDENCE = (
    b"RSF8L1\tW\t123e4567-e89b-12d3-a456-426614174000\t"
    b"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\t"
    b"7\tphase8-promotion:fixture-token\n"
    b"RSF8L1\tP\t123e4567-e89b-12d3-a456-426614174000\t"
    b"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\t"
    b"123e4567-e89b-12d3-a456-426614174001\t3\n"
)


def sealed_fd(name, contents):
    descriptor = os.memfd_create(name, os.MFD_ALLOW_SEALING)
    os.write(descriptor, contents)
    os.lseek(descriptor, 0, os.SEEK_SET)
    required = fcntl.F_SEAL_WRITE | fcntl.F_SEAL_GROW | fcntl.F_SEAL_SHRINK | fcntl.F_SEAL_SEAL
    fcntl.fcntl(descriptor, fcntl.F_ADD_SEALS, required)
    if fcntl.fcntl(descriptor, fcntl.F_GET_SEALS) & required != required:
        raise RuntimeError(f"could not seal the JNI fixture {name} descriptor")
    return descriptor


def sealed_config_fd():
    return sealed_fd(
        "rs-fabric-properties-jni-test",
        b"rs-fabric-properties-jni-integration-test\n",
    )


def invoke(
    java, agent, observer_jar, bridge_jar, classpath, run_root, run_name,
    authorized_digest, startup_stop=False, keep_alive=False
):
    run_directory = run_root / run_name
    run_directory.mkdir(parents=True, exist_ok=True)
    properties_path = run_directory / "server.properties"
    properties_path.write_bytes(PROPERTIES)
    raw_digest = hashlib.sha256(PROPERTIES).hexdigest()

    authority_fd = os.open(run_directory, os.O_RDONLY | os.O_DIRECTORY)
    readiness_read_fd, readiness_write_fd = os.pipe()
    lifecycle_read_fd, lifecycle_write_fd = os.pipe()
    config_fd = sealed_config_fd()
    properties_fd = sealed_fd("rs-fabric-properties-input", PROPERTIES)
    for descriptor in (
        authority_fd,
        readiness_read_fd,
        readiness_write_fd,
        lifecycle_read_fd,
        lifecycle_write_fd,
        config_fd,
        properties_fd,
    ):
        os.set_inheritable(descriptor, True)

    java_classpath = os.pathsep.join((str(bridge_jar), str(observer_jar), classpath))
    command = [
        str(java),
        f"-agentpath:{agent}={authority_fd},{readiness_write_fd},{config_fd},{authorized_digest},{properties_fd},{lifecycle_write_fd}",
        f"-javaagent:{observer_jar}",
        f"-Drsfabric.serverPropertiesInputFd={properties_fd}",
        f"-Drsfabric.jni.test.startupStop={'true' if startup_stop else 'false'}",
        f"-Drsfabric.jni.test.keepAliveMillis={'1000' if keep_alive else '0'}",
        f"-Djava.io.tmpdir={os.environ['TMPDIR']}",
        "-cp",
        java_classpath,
        "dev.rsfabric.frontend.observer.ServerPropertiesEvidenceJniIntegration",
    ]
    environment = os.environ.copy()
    environment["TMPDIR"] = os.environ["TMPDIR"]
    try:
        process = subprocess.Popen(
            command,
            cwd=run_directory,
            env=environment,
            pass_fds=(authority_fd, readiness_write_fd, config_fd, properties_fd, lifecycle_write_fd),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
    finally:
        os.close(readiness_write_fd)
        os.close(lifecycle_write_fd)
        os.close(authority_fd)
        os.close(config_fd)
        os.close(properties_fd)

    readiness = bytearray()
    lifecycle_evidence = bytearray()
    eof_before_exit = False
    deadline = time.monotonic() + 60
    try:
        while True:
            if time.monotonic() >= deadline:
                raise RuntimeError(f"JNI properties fixture timed out waiting for pipe EOF ({run_name})")
            readable, _, _ = select.select([readiness_read_fd], [], [], 0.1)
            if readable:
                chunk = os.read(readiness_read_fd, 4096)
                if not chunk:
                    eof_before_exit = process.poll() is None
                    break
                readiness.extend(chunk)
            elif process.poll() is not None:
                chunk = os.read(readiness_read_fd, 4096)
                if not chunk:
                    break
                readiness.extend(chunk)
        stdout, stderr = process.communicate(timeout=60)
        while True:
            chunk = os.read(lifecycle_read_fd, 4096)
            if not chunk:
                break
            lifecycle_evidence.extend(chunk)
    except (RuntimeError, subprocess.TimeoutExpired):
        process.kill()
        stdout, stderr = process.communicate()
        os.close(readiness_read_fd)
        os.close(lifecycle_read_fd)
        raise RuntimeError(f"JNI properties fixture timed out ({run_name})")
    os.close(readiness_read_fd)
    os.close(lifecycle_read_fd)
    return (
        process.returncode,
        stdout.decode("utf-8", errors="replace"),
        stderr.decode("utf-8", errors="replace"),
        bytes(readiness),
        raw_digest,
        eof_before_exit,
        bytes(lifecycle_evidence),
    )


def validate_bind_record(readiness, terminal, loaded_digest, raw_digest, run_name):
    properties_prefix = b"RSFR\x02HRC" + loaded_digest.encode("ascii") + raw_digest.encode("ascii") + b"B"
    if len(readiness) != len(properties_prefix) + 27 + 1 or not readiness.startswith(properties_prefix):
        raise RuntimeError(
            f"{run_name} readiness wire did not contain exact H, R, C, B, terminal order and both verified digests: "
            f"{readiness!r}"
        )
    bind = readiness[-28:-1]
    if readiness[-1:] != terminal:
        raise RuntimeError(f"{run_name} readiness wire has the wrong terminal record: {readiness!r}")
    family = bind[0]
    port = int.from_bytes(bind[1:3], "big")
    address = bind[3:19]
    inode = int.from_bytes(bind[19:27], "big")
    loopback_v4 = b"\x7f\x00\x00\x01"
    loopback_v4_mapped = bytes(10) + b"\xff\xff" + loopback_v4
    address_matches = (family == 4 and address == loopback_v4 + bytes(12)) or (
        family == 6 and address == loopback_v4_mapped
    )
    if not address_matches or port == 0 or inode == 0:
        raise RuntimeError(f"{run_name} native B receipt did not describe the live loopback listener: {bind!r}")
    return readiness[:-1]


def main():
    if len(sys.argv) != 10:
        raise RuntimeError(
            "usage: smoke.py JAVA JAVAC NATIVE_AGENT OBSERVER_JAR BRIDGE_JAR "
            "TEST_CLASSES FIXTURE_SOURCES ASM_JAR GAME_RUNTIME_CLASSPATH"
        )
    java, javac, agent, observer_jar, bridge_jar, test_classes, fixture_sources, asm_jar, game_runtime_classpath = sys.argv[1:]
    tmpdir = Path(os.environ["TMPDIR"]).resolve() if os.environ.get("TMPDIR") else None
    if tmpdir is None or tmpdir == Path("/tmp") or Path("/tmp") in tmpdir.parents:
        raise RuntimeError("JNI integration requires a persistent TMPDIR")

    run_root = ROOT / "build" / "native-tests" / "server-properties-evidence-jni" / uuid.uuid4().hex
    fixture_classes = run_root / "fixture-classes"
    fixture_classes.mkdir(parents=True, exist_ok=False)
    sources = sorted(Path(fixture_sources).rglob("*.java"))
    if not sources:
        raise RuntimeError("JNI Minecraft fixtures are missing")
    subprocess.run(
        [str(javac), "--release", "17", "-cp", str(bridge_jar), "-d", str(fixture_classes),
         *(str(source) for source in sources)],
        check=True,
        cwd=run_root,
        env=os.environ.copy(),
    )
    classpath = os.pathsep.join((str(test_classes), str(asm_jar), str(fixture_classes), game_runtime_classpath))
    raw_digest = hashlib.sha256(PROPERTIES).hexdigest()
    status, stdout, stderr, readiness, raw_digest, eof_before_exit, lifecycle_evidence = invoke(
        java, agent, observer_jar, bridge_jar, classpath, run_root, "accepted", raw_digest,
        keep_alive=True)
    if status != 0:
        raise RuntimeError(f"authorized JNI properties flow failed:\nstdout:\n{stdout}\nstderr:\n{stderr}")
    match = EXPECTED_SUCCESS_LINE.search(stdout)
    if match is None or match.group(1) != raw_digest:
        raise RuntimeError(f"JNI harness did not confirm its raw input digest:\n{stdout}\n{stderr}")
    if not eof_before_exit:
        raise RuntimeError("native D record did not close the readiness pipe before the JVM exited")
    if lifecycle_evidence != EXPECTED_LIFECYCLE_EVIDENCE:
        raise RuntimeError(
            "native lifecycle pipe did not contain exactly the typed world/player receipts: "
            f"{lifecycle_evidence!r}"
        )
    loaded_digest = match.group(2).encode("ascii")
    successful_without_terminal = validate_bind_record(readiness, b"D", match.group(2), raw_digest, "successful")

    status, stdout, stderr, startup_stop_readiness, _, stop_eof_before_exit, startup_stop_lifecycle = invoke(
        java, agent, observer_jar, bridge_jar, classpath, run_root, "startup-stop", raw_digest,
        startup_stop=True, keep_alive=True)
    startup_stop_without_terminal = validate_bind_record(
        startup_stop_readiness, b"S", match.group(2), raw_digest, "startup-stop")
    if status != 0 or startup_stop_without_terminal[:len(successful_without_terminal) - 28] != (
            successful_without_terminal[:len(successful_without_terminal) - 28]):
        raise RuntimeError(
            "startup stop changed authenticated H, R, or C evidence between equivalent fixtures: "
            f"status={status}, startup-stop={startup_stop_readiness!r}, successful={readiness!r}"
        )
    if not stop_eof_before_exit:
        raise RuntimeError(
            "startup-stop S record did not close the readiness pipe before the JVM exited: "
            f"readiness={startup_stop_readiness!r}, stdout:\n{stdout}\nstderr:\n{stderr}"
        )
    if startup_stop_lifecycle != EXPECTED_LIFECYCLE_EVIDENCE:
        raise RuntimeError(
            "startup-stop flow changed its ordered lifecycle receipts: "
            f"{startup_stop_lifecycle!r}"
        )

    wrong_digest = ("0" if raw_digest[0] != "0" else "1") + raw_digest[1:]
    status, stdout, stderr, readiness, _, _, lifecycle_evidence = invoke(
        java, agent, observer_jar, bridge_jar, classpath, run_root, "rejected", wrong_digest)
    if status == 0 or readiness or lifecycle_evidence or "differs from the supervisor-authorized snapshot" not in stderr:
        raise RuntimeError(
            "JNI properties authorization did not fail closed for a mismatched digest: "
            f"status={status}, readiness={readiness!r}, stdout:\n{stdout}\nstderr:\n{stderr}"
        )

    print("SERVER_PROPERTIES_EVIDENCE_JNI_OK accepted=HRCBD+WP startup-stop=HRCBS+WP rejected=mismatched-raw-digest")


if __name__ == "__main__":
    main()

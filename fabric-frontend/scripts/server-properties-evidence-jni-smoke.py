#!/usr/bin/env python3
"""Exercise the effective-properties bridge through the production JNI agent."""

import fcntl
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import uuid


ROOT = Path(__file__).resolve().parents[1]
PROPERTIES = b"level-name=jni-e2e-world\nserver-port=25565\n"
EXPECTED_SUCCESS_LINE = re.compile(r"^RS_FABRIC_PROPERTIES_JNI_E2E_OK raw=([0-9a-f]{64}) loaded=([0-9a-f]{64})$", re.MULTILINE)


def sealed_config_fd():
    descriptor = os.memfd_create("rs-fabric-properties-jni-test", os.MFD_ALLOW_SEALING)
    os.write(descriptor, b"rs-fabric-properties-jni-integration-test\n")
    os.lseek(descriptor, 0, os.SEEK_SET)
    required = fcntl.F_SEAL_WRITE | fcntl.F_SEAL_GROW | fcntl.F_SEAL_SHRINK | fcntl.F_SEAL_SEAL
    fcntl.fcntl(descriptor, fcntl.F_ADD_SEALS, required)
    if fcntl.fcntl(descriptor, fcntl.F_GET_SEALS) & required != required:
        raise RuntimeError("could not seal the JNI fixture config descriptor")
    return descriptor


def invoke(java, agent, observer_jar, bridge_jar, classpath, run_root, run_name, authorized_digest):
    run_directory = run_root / run_name
    run_directory.mkdir(parents=True, exist_ok=True)
    properties_path = run_directory / "server.properties"
    properties_path.write_bytes(PROPERTIES)
    raw_digest = hashlib.sha256(PROPERTIES).hexdigest()

    authority_fd = os.open(run_directory, os.O_RDONLY | os.O_DIRECTORY)
    readiness_read_fd, readiness_write_fd = os.pipe()
    config_fd = sealed_config_fd()
    for descriptor in (authority_fd, readiness_read_fd, readiness_write_fd, config_fd):
        os.set_inheritable(descriptor, True)

    java_classpath = os.pathsep.join((str(bridge_jar), str(observer_jar), classpath))
    command = [
        str(java),
        f"-agentpath:{agent}={authority_fd},{readiness_write_fd},{config_fd},{authorized_digest}",
        f"-javaagent:{observer_jar}",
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
            pass_fds=(authority_fd, readiness_write_fd, config_fd),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
    finally:
        os.close(readiness_write_fd)
        os.close(authority_fd)
        os.close(config_fd)

    try:
        stdout, stderr = process.communicate(timeout=60)
    except subprocess.TimeoutExpired:
        process.kill()
        stdout, stderr = process.communicate()
        os.close(readiness_read_fd)
        raise RuntimeError(f"JNI properties fixture timed out ({run_name})")
    readiness = bytearray()
    while True:
        chunk = os.read(readiness_read_fd, 4096)
        if not chunk:
            break
        readiness.extend(chunk)
    os.close(readiness_read_fd)
    return process.returncode, stdout.decode("utf-8", errors="replace"), stderr.decode("utf-8", errors="replace"), bytes(readiness), raw_digest


def main():
    if len(sys.argv) != 9:
        raise RuntimeError(
            "usage: smoke.py JAVA JAVAC NATIVE_AGENT OBSERVER_JAR BRIDGE_JAR "
            "TEST_CLASSES FIXTURE_SOURCES ASM_JAR"
        )
    java, javac, agent, observer_jar, bridge_jar, test_classes, fixture_sources, asm_jar = sys.argv[1:]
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
    classpath = os.pathsep.join((str(test_classes), str(asm_jar), str(fixture_classes)))
    raw_digest = hashlib.sha256(PROPERTIES).hexdigest()
    status, stdout, stderr, readiness, raw_digest = invoke(
        java, agent, observer_jar, bridge_jar, classpath, run_root, "accepted", raw_digest)
    if status != 0:
        raise RuntimeError(f"authorized JNI properties flow failed:\nstdout:\n{stdout}\nstderr:\n{stderr}")
    match = EXPECTED_SUCCESS_LINE.search(stdout)
    if match is None or match.group(1) != raw_digest:
        raise RuntimeError(f"JNI harness did not confirm its raw input digest:\n{stdout}\n{stderr}")
    loaded_digest = match.group(2).encode("ascii")
    expected_wire = b"RSFR\x02HRC" + loaded_digest + raw_digest.encode("ascii")
    if readiness != expected_wire:
        raise RuntimeError(
            "native readiness wire did not contain exact H, R, C order and both verified digests: "
            f"{readiness!r}"
        )

    wrong_digest = ("0" if raw_digest[0] != "0" else "1") + raw_digest[1:]
    status, stdout, stderr, readiness, _ = invoke(
        java, agent, observer_jar, bridge_jar, classpath, run_root, "rejected", wrong_digest)
    if status == 0 or readiness or "differs from the supervisor-authorized snapshot" not in stderr:
        raise RuntimeError(
            "JNI properties authorization did not fail closed for a mismatched digest: "
            f"status={status}, readiness={readiness!r}, stdout:\n{stdout}\nstderr:\n{stderr}"
        )

    print("SERVER_PROPERTIES_EVIDENCE_JNI_OK accepted=HRC rejected=mismatched-raw-digest")


if __name__ == "__main__":
    main()

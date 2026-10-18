#!/usr/bin/env python3
"""Runs the FULL_JAVA integration suite with a pinned Create kinetic workload."""

import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import urllib.request


ROOT = Path(__file__).resolve().parents[1]
CREATE_VERSION = "6.0.8.1+build.1744-mc1.20.1"
CREATE_URL = (
    "https://cdn.modrinth.com/data/Xbc0uyRg/versions/HAqwA6X1/"
    "create-fabric-6.0.8.1%2Bbuild.1744-mc1.20.1.jar"
)
CREATE_SHA512 = (
    "6edaddb93bc87bf8204376d3ceddd3e3dfec1d716556a5925802f2ade59ce5a660ded50088fa94188842ff83fc29445363dfa5d423e425b1574092833b6fa896"
)
CREATE_FILE = f"create-fabric-{CREATE_VERSION}.jar"
MAX_CREATE_ARTIFACT_BYTES = 64 * 1024 * 1024


def sha512(path):
    digest = hashlib.sha512()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def acquire_create_jar(cache_root):
    mods = cache_root / "mods"
    mods.mkdir(parents=True, exist_ok=True)
    target = mods / CREATE_FILE
    if target.is_symlink():
        raise RuntimeError(f"refusing symlinked Create cache artifact: {target}")
    if target.is_file() and sha512(target) == CREATE_SHA512:
        return target
    target.unlink(missing_ok=True)

    request = urllib.request.Request(
        CREATE_URL,
        headers={"User-Agent": "rs-fabric-phase9-smoke/1"},
    )
    partial = None
    try:
        with urllib.request.urlopen(request, timeout=60) as response, tempfile.NamedTemporaryFile(
            prefix=f".{CREATE_FILE}.", suffix=".download", dir=mods, delete=False
        ) as destination:
            partial = Path(destination.name)
            content_length = response.headers.get("Content-Length")
            if content_length is not None:
                try:
                    advertised_size = int(content_length)
                except ValueError as error:
                    raise RuntimeError("pinned Create artifact has an invalid Content-Length") from error
                if advertised_size < 0 or advertised_size > MAX_CREATE_ARTIFACT_BYTES:
                    raise RuntimeError(
                        "pinned Create artifact exceeds the 64 MiB download bound: "
                        f"{advertised_size} bytes"
                    )
            total_bytes = 0
            while chunk := response.read(1024 * 1024):
                total_bytes += len(chunk)
                if total_bytes > MAX_CREATE_ARTIFACT_BYTES:
                    raise RuntimeError("pinned Create artifact exceeded the 64 MiB download bound")
                destination.write(chunk)
            destination.flush()
            os.fsync(destination.fileno())
        if partial is None:
            raise RuntimeError("pinned Create artifact download did not create a staging file")
        actual_digest = sha512(partial)
        if actual_digest != CREATE_SHA512:
            raise RuntimeError(
                f"pinned Create artifact SHA-512 mismatch: expected={CREATE_SHA512} actual={actual_digest}"
            )
        os.replace(partial, target)
    except Exception:
        if partial is not None:
            partial.unlink(missing_ok=True)
        raise
    return target


def main():
    cache_root = Path(
        os.environ.get("RS_FABRIC_CACHE_ROOT", ROOT.parent / "rs-fabric-cache")
    ).absolute()
    cache_root.mkdir(parents=True, exist_ok=True)
    tmp = cache_root / "tmp"
    tmp.mkdir(parents=True, exist_ok=True)
    create_jar = acquire_create_jar(cache_root)

    environment = os.environ.copy()
    environment["TMPDIR"] = str(tmp)
    environment["RS_FABRIC_CACHE_ROOT"] = str(cache_root)
    environment["RS_FABRIC_CREATE_MOD_JAR"] = str(create_jar)
    environment["RS_FABRIC_CREATE_SHA512"] = CREATE_SHA512
    environment["RS_FABRIC_CREATE_KINETIC_PROBE"] = "1"
    print(
        f"PHASE9_CREATE_ARTIFACT_OK version={CREATE_VERSION} sha512={CREATE_SHA512} "
        f"path={create_jar}",
        flush=True,
    )
    subprocess.run(
        [sys.executable, str(ROOT / "scripts" / "phase8-full-java-smoke.py")],
        cwd=ROOT,
        env=environment,
        check=True,
    )
    print("PHASE9_CREATE_FULL_JAVA_OK", flush=True)


if __name__ == "__main__":
    main()

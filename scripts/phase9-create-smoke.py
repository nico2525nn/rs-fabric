#!/usr/bin/env python3
"""Runs the FULL_JAVA integration suite with a pinned Create kinetic workload."""

import os
from pathlib import Path
import subprocess
import sys

from create_artifact import CREATE_SHA512, CREATE_VERSION, acquire_create_jar


ROOT = Path(__file__).resolve().parents[1]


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

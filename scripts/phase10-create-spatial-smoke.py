#!/usr/bin/env python3
"""Runs the embedded JNI integration suite with exact Create spatial/type tracking."""

import os
from pathlib import Path
import subprocess
import sys

from create_artifact import CREATE_SHA512, CREATE_VERSION, acquire_create_jar


ROOT = Path(__file__).resolve().parents[1]


def main():
    cache_root = Path(
        os.environ.get("RS_FABRIC_CACHE_ROOT", ROOT.parent / "rs-fabric-cache")
    ).expanduser().absolute()
    cache_root.mkdir(parents=True, exist_ok=True)
    tmp_directory = cache_root / "tmp"
    tmp_directory.mkdir(parents=True, exist_ok=True)
    create_jar = acquire_create_jar(cache_root)

    environment = os.environ.copy()
    environment["TMPDIR"] = str(tmp_directory)
    environment["RS_FABRIC_CACHE_ROOT"] = str(cache_root)
    environment["RS_FABRIC_CREATE_MOD_JAR"] = str(create_jar)
    environment["RS_FABRIC_CREATE_SHA512"] = CREATE_SHA512
    environment["RS_FABRIC_CREATE_KINETIC_PROBE"] = "1"
    environment["RS_FABRIC_PHASE10_CREATE_SPATIAL_PROBE"] = "1"
    print(
        f"PHASE10_CREATE_ARTIFACT_OK version={CREATE_VERSION} sha512={CREATE_SHA512} path={create_jar}",
        flush=True,
    )
    subprocess.run(
        [sys.executable, str(ROOT / "scripts" / "phase4-smoke.py"), "--include-phase10"],
        cwd=ROOT,
        env=environment,
        check=True,
    )
    print("PHASE10_CREATE_TYPE_SPATIAL_AND_PROTOCOL_OK", flush=True)


if __name__ == "__main__":
    main()

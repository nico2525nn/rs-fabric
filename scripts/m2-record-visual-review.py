#!/usr/bin/env python3
"""Record a visual review of the exact Minecraft screenshot in an M2 matrix report."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import secrets
import stat


MAX_SCREENSHOT_BYTES = 32 * 1024 * 1024
OBSERVATION = "Minecraft 1.20.1 rendered the Rust candidate's in-world terrain with survival HUD and hotbar."


def is_under_tmp(path):
    return path == Path("/tmp") or Path("/tmp") in path.parents


def sha256_bounded_regular_file(path):
    flags = os.O_RDONLY | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_NOFOLLOW", 0)
    flags |= getattr(os, "O_NONBLOCK", 0)
    descriptor = os.open(path, flags)
    try:
        before = os.fstat(descriptor)
        if not stat.S_ISREG(before.st_mode) or before.st_size > MAX_SCREENSHOT_BYTES:
            raise RuntimeError(f"M2 screenshot is not a bounded regular file: {path}")
        digest = hashlib.sha256()
        total = 0
        with os.fdopen(descriptor, "rb") as screenshot:
            descriptor = -1
            for block in iter(lambda: screenshot.read(1024 * 1024), b""):
                total += len(block)
                if total > MAX_SCREENSHOT_BYTES:
                    raise RuntimeError(f"M2 screenshot grew beyond its size bound: {path}")
                digest.update(block)
            after = os.fstat(screenshot.fileno())
        if (
            (before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns)
            != (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns)
            or total != after.st_size
        ):
            raise RuntimeError(f"M2 screenshot changed while it was being hashed: {path}")
        return digest.hexdigest()
    finally:
        if descriptor >= 0:
            os.close(descriptor)


def record_visual_review(report_path, *, confirmed=False):
    if not confirmed:
        raise RuntimeError("visually inspect the report's exact screenshot and pass --confirm-world-loaded")
    report_path = Path(report_path)
    if report_path.is_symlink():
        raise RuntimeError(f"refusing a symlinked report path: {report_path}")
    report_path = report_path.resolve(strict=True)
    if is_under_tmp(report_path):
        raise RuntimeError("M2 report must stay on persistent storage, not /tmp")
    if not report_path.is_file():
        raise RuntimeError(f"M2 report is not a regular file: {report_path}")
    report = json.loads(report_path.read_text(encoding="utf-8"))
    client = report.get("realMinecraftClient")
    if not isinstance(client, dict) or client.get("clientConnectionObserved") is not True:
        raise RuntimeError("M2 report has no observed real-client connection to review")
    if client.get("failure") is not None or client.get("wrapperExitCode") != 0:
        raise RuntimeError("M2 real-client probe did not complete cleanly")
    screenshot_value = client.get("screenshot")
    if not isinstance(screenshot_value, str):
        raise RuntimeError("M2 real-client report does not identify a screenshot")
    screenshot = Path(screenshot_value)
    if screenshot.is_symlink():
        raise RuntimeError(f"refusing a symlinked screenshot: {screenshot}")
    screenshot = screenshot.resolve(strict=True)
    if is_under_tmp(screenshot):
        raise RuntimeError("M2 screenshot must stay on persistent storage, not /tmp")
    digest = sha256_bounded_regular_file(screenshot)
    if digest != client.get("screenshotSha256"):
        raise RuntimeError("M2 screenshot SHA-256 does not match the captured report")

    nested_clients = []
    candidate = report.get("rustCandidate")
    if candidate is not None:
        if not isinstance(candidate, dict):
            raise RuntimeError("M2 Rust candidate report is not an object")
        cycles = candidate.get("threeServerRestarts", [])
        if not isinstance(cycles, list):
            raise RuntimeError("M2 Rust candidate restart reports are not a list")
        for index, cycle in enumerate(cycles):
            if not isinstance(cycle, dict):
                raise RuntimeError(f"M2 Rust candidate cycle {index} is not an object")
            nested = cycle.get("realMinecraftClient")
            if nested is None:
                continue
            if not isinstance(nested, dict):
                raise RuntimeError(f"M2 Rust candidate cycle {index} client report is not an object")
            nested_screenshot_value = nested.get("screenshot")
            if not isinstance(nested_screenshot_value, str):
                raise RuntimeError(f"M2 Rust candidate cycle {index} client report has no screenshot")
            nested_screenshot = Path(nested_screenshot_value)
            if nested_screenshot.is_symlink():
                raise RuntimeError(f"refusing a symlinked nested screenshot: {nested_screenshot}")
            if nested_screenshot.resolve(strict=True) != screenshot:
                raise RuntimeError(
                    f"M2 Rust candidate cycle {index} screenshot path differs from the reviewed screenshot"
                )
            if nested.get("screenshotSha256") != digest:
                raise RuntimeError(
                    f"M2 Rust candidate cycle {index} screenshot SHA-256 differs from the reviewed screenshot"
                )
            if nested.get("clientConnectionObserved") is not True:
                raise RuntimeError(
                    f"M2 Rust candidate cycle {index} has no observed real-client connection to review"
                )
            if nested.get("failure") is not None or nested.get("wrapperExitCode") != 0:
                raise RuntimeError(f"M2 Rust candidate cycle {index} real-client probe did not complete cleanly")
            nested_clients.append(nested)

    reviewed_at = datetime.now(timezone.utc).isoformat()
    visual_review = {
        "status": "PASS",
        "method": "manual visual inspection of the exact reported XWD screenshot",
        "observation": OBSERVATION,
        "screenshotSha256": digest,
        "reviewedAtUtc": reviewed_at,
    }
    client["visualWorldLoadReview"] = visual_review
    client["realClientLoginAndWorldLoadPassed"] = True
    for nested in nested_clients:
        nested["visualWorldLoadReview"] = dict(visual_review)
        nested["realClientLoginAndWorldLoadPassed"] = True
    report["m2RealMinecraftClientPassed"] = True
    report["visualReview"] = {
        "status": "PASS",
        "screenshotSha256": digest,
        "reviewedAtUtc": reviewed_at,
    }

    temporary = report_path.with_name(f".{report_path.name}.{secrets.token_hex(8)}.tmp")
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_CLOEXEC", 0)
    descriptor = os.open(temporary, flags, 0o600)
    try:
        payload = (json.dumps(report, indent=2) + "\n").encode("utf-8")
        with os.fdopen(descriptor, "wb") as staging:
            descriptor = -1
            staging.write(payload)
            staging.flush()
            os.fsync(staging.fileno())
        os.replace(temporary, report_path)
        directory_fd = os.open(report_path.parent, os.O_RDONLY | getattr(os, "O_DIRECTORY", 0))
        try:
            os.fsync(directory_fd)
        finally:
            os.close(directory_fd)
    finally:
        if descriptor >= 0:
            os.close(descriptor)
        try:
            temporary.unlink()
        except FileNotFoundError:
            pass
    return digest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument(
        "--confirm-world-loaded",
        action="store_true",
        help="assert that the exact reported XWD screenshot visibly shows the loaded game world",
    )
    args = parser.parse_args()
    digest = record_visual_review(args.report, confirmed=args.confirm_world_loaded)
    print(f"M2_REAL_MINECRAFT_SCREENSHOT_VISUALLY_VERIFIED sha256={digest}")


if __name__ == "__main__":
    main()

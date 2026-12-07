#!/usr/bin/env python3
"""Audit one pinned live M3 run (archived, pre-event-stream log format) for Hybrid ticking and player action."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys


TICKS = 621
DIMENSIONS = ("minecraft:overworld", "minecraft:the_end", "minecraft:the_nether")
DOMAINS = (
    "world_border", "weather", "time", "block_ticks", "fluid_ticks", "raids",
    "chunk_management", "block_events", "entities", "block_entities", "entity_management",
)
OWNER_MASKS = {
    "minecraft:overworld": (4, 2043),
    "minecraft:the_end": (0, 2047),
    "minecraft:the_nether": (0, 2047),
}
MANIFEST_SHA256 = "d539854a2a7fac43ce1d81aca3c8629daacb4e45dc939e3747167eca28728926"
LOG_SHA256 = "c715368a5f6a55b0315d7396ff08cc462471996102aba65a224e019cb7d82479"
RUN_IDENTITY = {
    "capturedAtUtc": "2026-11-18T00:53:17Z",
    "sourceRevision": "ffc282a91ad00392caa679cd3b231b3c1f2b7d48",
    "sourceTree": "309a11a7f7385cbe5a723c3da5c30022e96b4220",
    "runtimeSha256": "feb9fb80c3595bcea3d26db1f3b0cd2c49e5b622e12065bfbd65e70679f41c9e",
    "worldId": "1a7881a4-c0ad-4145-866a-be9440ae439e",
}


def _payloads(log: str, marker: str) -> list[str]:
    return [line.split(marker, 1)[1].strip() for line in log.splitlines() if marker in line]


def _one(log: str, marker: str, label: str) -> str:
    rows = _payloads(log, marker)
    if len(rows) != 1:
        raise ValueError(f"expected one {label} marker, found {len(rows)}")
    return rows[0]


def audit(result: dict, raw_log: bytes) -> dict:
    """Check the selected manifest and exact live markers; keep claims bounded."""
    for key, expected in {
        "result": "passed", "minecraft": "1.20.1", "protocol": 763,
        "githubActionsDispatched": False, "worldIdentityPreserved": True,
    }.items():
        if result.get(key) != expected:
            raise ValueError(f"run manifest {key} must be {expected!r}")
    log_sha = hashlib.sha256(raw_log).hexdigest()
    if result.get("faultServerLog", {}).get("sha256") != log_sha:
        raise ValueError("fault-server log SHA-256 differs from the run manifest")
    log = raw_log.decode("utf-8")

    rust_summary = (
        f"rust_time_ticks={TICKS} domain_world_ticks={3 * TICKS} domain_server_ticks={TICKS} "
        "all_other_domain_masks=java marker_block_writes=0 "
        f"java_time_fallback_ticks=minecraft:the_end={TICKS}|minecraft:the_nether={TICKS}"
    )
    if _one(log, "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY ", "Rust-time") != rust_summary:
        raise ValueError("Rust-time summary does not match the pinned split-domain run")

    counts = []
    for dimension in DIMENSIONS:
        for domain in DOMAINS:
            count = 300 if dimension != DIMENSIONS[0] and domain in ("entities", "block_entities") else TICKS
            counts.append(f"{dimension}/{domain}={count}")
    domain_summary = f"server_ticks={TICKS} world_ticks={3 * TICKS} dimension_domain_counts=" + "|".join(counts)
    if _one(log, "RS_FABRIC_M3_WORLD_DOMAIN_SUMMARY ", "world-domain") != domain_summary:
        raise ValueError("world-domain counts differ from the pinned live-run profile")

    dispatches = "|".join(f"{dimension}={TICKS}" for dimension in DIMENSIONS)
    expected_dispatch = f"server_ticks={TICKS} world_ticks={3 * TICKS} dimension_counts={dispatches}"
    if _one(log, "RS_FABRIC_M3_WORLD_DISPATCH_SUMMARY ", "world-dispatch") != expected_dispatch:
        raise ValueError("each dimension must have exactly one world dispatch per server tick")
    if _one(log, "RS_FABRIC_M3_TICK_PHASE_COUNTS ", "world-phase") != f"world={TICKS}":
        raise ValueError("Fabric world phase count differs from server ticks")

    expected_rows = {
        f"dimension={dimension} rust_mask={rust} java_mask={java}"
        for dimension, (rust, java) in OWNER_MASKS.items()
    }
    owner_rows = _payloads(log, "RS_FABRIC_M3_WORLD_OWNER_FINAL ")
    assignments = "|".join(
        f"{dimension},{rust},{java}"
        for dimension, (rust, java) in OWNER_MASKS.items()
    )
    expected_map = f"dimensions={len(DIMENSIONS)} assignments={assignments}"
    if len(owner_rows) != len(DIMENSIONS) or set(owner_rows) != expected_rows:
        raise ValueError("per-dimension owner rows differ from the pinned Hybrid ownership policy")
    if _one(log, "RS_FABRIC_M3_WORLD_OWNER_FINAL_MAP ", "final owner-map") != expected_map:
        raise ValueError("final owner map differs from per-dimension ownership")
    known_mask = (1 << len(DOMAINS)) - 1
    if any(rust & java or rust | java != known_mask for rust, java in OWNER_MASKS.values()):
        raise ValueError("owner masks are not a disjoint, complete domain partition")

    action = _one(log, "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY ", "player-action")
    action_match = re.fullmatch(
        r"generation=(\d+) start_packets=1 stop_packets=1 "
        r"world_change=true action_transaction_committed=true", action
    )
    peer = result.get("queuedPeer", {})
    if action_match is None:
        raise ValueError("live player action did not commit one START/STOP world transaction")
    owner_generation = int(action_match[1])
    peer_generation = int(peer.get("peerGeneration", -1))
    if (
        int(peer.get("ownerGeneration", -1)) != owner_generation
        or owner_generation == peer_generation
        or int(peer.get("queuedStartGeneration", -1)) != peer_generation
        or int(peer.get("queuedStartOwnerGeneration", -1)) != owner_generation
        or peer.get("onlyOwnerStartStopDispatched") is not True
        or peer.get("peerStoppedBeforeStopPacket") is not True
        or peer.get("bothSessionsRetired") is not True
    ):
        raise ValueError("player action and queued-peer generations do not match the live run")

    return {
        "schemaVersion": 1,
        "result": "passed",
        "scope": "One pinned Fabric/Minecraft 1.20.1 Protocol 763 process recorded split-domain ticks and a real player action/fault path.",
        "notProven": ["M3 Exit or full World Authority", "all mutation writer uniqueness", "broad mod compatibility", "power-loss, soak, performance, release, or M4-M12"],
        "sourceRevision": result["sourceRevision"],
        "sourceTree": result["sourceTree"],
        "runtimeSha256": result["runtimeSha256"],
        "minecraft": result["minecraft"],
        "protocol": result["protocol"],
        "worldId": result["worldId"],
        "serverTicks": TICKS,
        "worldTicks": 3 * TICKS,
        "dimensionDispatchCounts": {dimension: TICKS for dimension in DIMENSIONS},
        "dimensionOwnerMasks": {
            dimension: {"rust": masks[0], "java": masks[1]}
            for dimension, masks in OWNER_MASKS.items()
        },
        "playerActionGeneration": owner_generation,
        "queuedPeerGeneration": peer_generation,
        "participantForceFailure": "file",
        "restartStateId": result["restartReadback"]["stateId"],
        "githubActionsDispatched": False,
        "resultManifestSha256": MANIFEST_SHA256,
        "faultServerLogSha256": log_sha,
        "faultServerLogBytes": len(raw_log),
    }


def _check_pinned_identity(result: dict) -> None:
    for key, expected in RUN_IDENTITY.items():
        if result.get(key) != expected:
            raise ValueError(f"pinned run {key} differs from reviewed live evidence")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--result", type=Path, required=True, help="checked-in M3 run result JSON")
    parser.add_argument("--log", type=Path, required=True, help="retained raw fault-server.log")
    parser.add_argument("--output", type=Path, help="write the audit summary as JSON")
    args = parser.parse_args(argv)
    try:
        result_bytes = args.result.read_bytes()
        result = json.loads(result_bytes.decode("utf-8"))
        if not isinstance(result, dict) or hashlib.sha256(result_bytes).hexdigest() != MANIFEST_SHA256:
            raise ValueError("result JSON is not the exact reviewed run manifest")
        _check_pinned_identity(result)
        raw_log = args.log.read_bytes()
        if hashlib.sha256(raw_log).hexdigest() != LOG_SHA256:
            raise ValueError("raw fault-server log is not the exact reviewed live artifact")
        report = audit(result, raw_log)
    except (OSError, UnicodeDecodeError, json.JSONDecodeError, ValueError) as error:
        parser.exit(2, f"M3 hybrid tick/action audit failed: {error}\n")
    output = json.dumps(report, ensure_ascii=False, sort_keys=True, indent=2) + "\n"
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(output, encoding="utf-8")
    else:
        sys.stdout.write(output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

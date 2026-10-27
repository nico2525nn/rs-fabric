#!/usr/bin/env python3
"""Validate the checked-in M3 authority contract and its scoped evidence."""

from __future__ import annotations

import hashlib
import json
import os
import platform
import re
import subprocess
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
EVIDENCE = ROOT / "docs/goal/evidence/m3-authority-contract-2026-10-27.json"
AUTHORITY = ROOT / "docs/goal/M3_AUTHORITY.md"


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def require(condition: bool, message: str) -> None:
    if not condition:
        raise SystemExit(f"FAIL: {message}")


def require_ordered(source: str, markers: tuple[str, ...], label: str) -> None:
    positions = [source.find(marker) for marker in markers]
    require(all(position >= 0 for position in positions), f"{label}: missing source marker")
    require(positions == sorted(positions), f"{label}: source order changed")


def check_diff(args: list[str]) -> None:
    result = subprocess.run(
        ["git", "diff", "--check", *args],
        cwd=ROOT,
        check=False,
        capture_output=True,
        text=True,
    )
    require(result.returncode == 0, result.stderr.strip() or "git diff --check failed")


def main() -> None:
    evidence = json.loads(EVIDENCE.read_text(encoding="utf-8"))
    require(evidence.get("format") == "rsfabric-m3-authority-contract-evidence/v1", "evidence format")
    require(sha256(Path(__file__).resolve()) == evidence["validation_script_sha256"], "validation script hash")
    require(sha256(AUTHORITY) == evidence["authority_document_sha256"], "authority document hash")

    source_hashes = evidence["runtime_source_sha256"]
    for relative_path, expected in source_hashes.items():
        require(sha256(ROOT / relative_path) == expected, f"product source hash: {relative_path}")
    for item in evidence["existing_runtime_evidence"]:
        require(sha256(ROOT / item["path"]) == item["sha256"], f"prior evidence hash: {item['path']}")

    doc = AUTHORITY.read_text(encoding="utf-8")
    relative_links = 0
    for target in re.findall(r"\[[^\]]+\]\(([^)]+)\)", doc):
        path = target.split("#", 1)[0]
        if not path or path.startswith(("https://", "http://", "mailto:")):
            continue
        relative_links += 1
        require((AUTHORITY.parent / path).resolve().exists(), f"relative link: {target}")

    lines = doc.splitlines()
    header = next(index for index, line in enumerate(lines) if line.startswith("| Mode / profile |"))
    columns = len(lines[header].strip("|").split("|"))
    divider_columns = len(lines[header + 1].strip("|").split("|"))
    require(
        columns == divider_columns == evidence["static_validation"]["authority_table_columns"],
        "authority table",
    )
    fences = [line for line in lines if line.startswith("```")]
    require(fences == ["```mermaid", "```"], "Mermaid fence balance")
    sequence_start = doc.index("sequenceDiagram")
    sequence_end = doc.index("\n```", sequence_start)
    sequence = doc[sequence_start:sequence_end]
    require_ordered(
        sequence,
        (
            "par Client packet relay",
            "J-->>R: flush Java outbound player frames into the Rust mailbox",
            "R-->>C: forward queued Java frames without a durable-receipt gate",
            "and Tick return and persistence",
            "J->>W: read exact live state at tick RETURN",
            "J->>G: acknowledge the admitted tick",
            "J->>D: force region, read it back, and promote durable receipt/checkpoint",
        ),
        "authority sequence packet relay / tick RETURN / durable receipt",
    )

    relay_audit = evidence["packet_relay_order_audit"]
    for phrase in (
        "flush Java outbound player frames into the Rust mailbox",
        "forward queued Java frames without a durable-receipt gate",
        "read exact live state at tick RETURN",
        "acknowledge the admitted tick",
    ):
        require(phrase in doc, f"authority sequence: {phrase}")
    require("durable-receipt predicate" in relay_audit["rust_to_client"], "packet relay audit")
    require(
        "may reach the client before tick ACK and durable receipt" in relay_audit["conclusion"],
        "packet audit conclusion",
    )

    bridge_source = (
        ROOT / "fabric-frontend/src/main/java/dev/rsfabric/frontend/M3PlayerSessionBridge.java"
    ).read_text(encoding="utf-8")
    server_tick_start = bridge_source.index("public static boolean serverTick(MinecraftServer server)")
    server_stopped_start = bridge_source.index("public static void serverStopped(", server_tick_start)
    server_tick_body = bridge_source[server_tick_start:server_stopped_start]
    require_ordered(
        server_tick_body,
        ("tickBoundConnection(boundConnection);", "boundChannel.flushOutbound();", "publishOutbound(generation);"),
        "Java embedded player packet flush",
    )

    mixin_source = (
        ROOT / "fabric-frontend/src/main/java/dev/rsfabric/frontend/mixin/MinecraftServerTickGateMixin.java"
    ).read_text(encoding="utf-8")
    admit_start = mixin_source.index("private void rsfabric$admitM3Tick")
    return_start = mixin_source.index("private void rsfabric$acknowledgeM3Tick")
    head_injection_start = mixin_source.rfind("@Inject(", 0, admit_start)
    return_injection_start = mixin_source.rfind("@Inject(", 0, return_start)
    require(head_injection_start >= 0, "tick HEAD injection boundary")
    require(return_injection_start > head_injection_start, "tick RETURN injection boundary")
    head_annotation = mixin_source[head_injection_start:admit_start]
    return_annotation = mixin_source[return_injection_start:return_start]
    require('@At("HEAD")' in head_annotation, "tick HEAD injection annotation")
    require('@At("RETURN")' in return_annotation, "tick RETURN injection annotation")
    head_injection = mixin_source[admit_start:return_injection_start]
    return_injection = mixin_source[return_start:]
    require("M3PlayerSessionBridge.serverTick(" in head_injection, "tick HEAD player bridge")
    require_ordered(
        return_injection,
        (
            "M3PlayerSessionBridge.afterServerTick(",
            "M3PlayerSessionBridge.acknowledgeM3Tick(",
            "M3AcknowledgedTickPostCommit.finish(",
        ),
        "tick RETURN snapshot / acknowledgment / post-commit path",
    )

    transport_source = (ROOT / "runtime-rust/src/m3_player_transport.rs").read_text(encoding="utf-8")
    transfer_call = "transfer_java_packets_to_rust(app, runtime)?;"
    ack_read = "let acknowledged = runtime.m3_tick_gate_acknowledged_ticks()?;"
    require(transport_source.count(transfer_call) == 1, "unique Rust Java-frame transfer call")
    require(transport_source.count(ack_read) == 1, "unique Rust acknowledged-count read")
    transfer_call_index = transport_source.index(transfer_call)
    ack_read_index = transport_source.index(ack_read)
    require(transfer_call_index < ack_read_index, "Rust transfer precedes acknowledgment-count read")
    transfer_start = transport_source.index("fn transfer_java_packets_to_rust(")
    transfer_end = transport_source.find("\nfn ", transfer_start + 1)
    require(transfer_end > transfer_start, "Rust player-frame transfer function boundary")
    transfer_body = transport_source[transfer_start:transfer_end]
    require_ordered(
        transfer_body,
        ("runtime.m3_poll_player_packet(", "client.write_packet_bytes(frame);", "client.flush_packets()"),
        "Rust Java-frame client forwarding",
    )
    require("acknowledged" not in transfer_body.lower(), "Rust frame transfer has no tick-ACK predicate")
    require("receipt" not in transfer_body.lower(), "Rust frame transfer has no durable-receipt predicate")

    persistence_source = (
        ROOT / "fabric-frontend/src/main/java/dev/rsfabric/frontend/M3WorldCommitPersistentState.java"
    ).read_text(encoding="utf-8")
    durable_start = persistence_source.index("public static void acknowledgeAfterSuccessfulFlush(")
    durable_end = persistence_source.index("static boolean hasExactCommittedReceipt(", durable_start)
    durable_body = persistence_source[durable_start:durable_end]
    require_ordered(
        durable_body,
        (
            "forceWorldCommitArtifactsAfterFlush(",
            "participant.forcedFlushParticipantReceipt",
            "participant.forcedFlushRegionReceipt",
            "M3WorldCommitPersistentState persisted = readPersistedState(server)",
            "hasExactCommittedReceipt(persisted, expected)",
            "participant.encodedWorldAuthorityCheckpoint.equals(",
            "persisted.encodedWorldAuthorityCheckpoint",
            '"recordM3WorldDurableReceipt"',
        ),
        "durable receipt after forced flush and exact persisted readback",
    )

    plan_hashes = evidence["architecture_sources"]
    require(sha256(ROOT / "PLAN.md") == plan_hashes["PLAN.md_sha256"], "PLAN.md hash")
    require(sha256(ROOT / "docs/goal/MASTER_PLAN.md") == plan_hashes["MASTER_PLAN.md_sha256"], "MASTER_PLAN.md hash")
    require(
        plan_hashes["PLAN2.md_sha256"] == plan_hashes["MASTER_PLAN.md_sha256"],
        "PLAN2/MASTER_PLAN recorded identity",
    )
    user_plan2 = os.environ.get("RS_FABRIC_USER_PLAN2")
    if user_plan2:
        user_plan = Path(user_plan2)
        require(user_plan.is_file(), f"external PLAN2.md exists: {user_plan}")
        require(
            user_plan.read_bytes() == (ROOT / "docs/goal/MASTER_PLAN.md").read_bytes(),
            "external PLAN2.md byte identity",
        )
    base = evidence["base_commit"]
    actual_branch = subprocess.run(
        ["git", "branch", "--show-current"], cwd=ROOT, check=True, capture_output=True, text=True
    ).stdout.strip()
    actual_worktree = Path(
        subprocess.run(
            ["git", "rev-parse", "--show-toplevel"], cwd=ROOT, check=True, capture_output=True, text=True
        ).stdout.strip()
    ).resolve()
    actual_base = subprocess.run(
        ["git", "rev-parse", "origin/main"], cwd=ROOT, check=True, capture_output=True, text=True
    ).stdout.strip()
    require(actual_branch == evidence["branch"], "current Git branch")
    require(actual_worktree == Path(evidence["worktree"]).resolve(), "current Git worktree")
    require(actual_base == base, "candidate base matches fetched origin/main")
    status = (ROOT / "docs/goal/STATUS.md").read_text(encoding="utf-8")
    require(f"on `{evidence['branch']}`" in status, "current status branch")
    require(f"at `{evidence['worktree']}`" in status, "current status worktree")
    latest_main_line = next(line for line in status.splitlines() if line.startswith("Latest merged main change:"))
    require(f"`{base}`" in latest_main_line, "current status base commit")
    require(
        "PR #220 post-merge cleanup snapshot (`2026-10-27T18:25:16Z`" in status,
        "historical workspace snapshot scope",
    )
    recovery = status.split("## Recovery notes", 1)[1]
    require(f"PR #222 uses base `{base}`" in recovery, "current PR recovery base")
    require(f"at `{evidence['worktree']}`" in recovery, "current PR recovery worktree")
    next_actions = status.split("## Next three executable actions", 1)[1].split("\n## ", 1)[0]
    require("PR #222" in next_actions, "current next-review task")

    check_diff([])
    check_diff(["--cached"])
    check_diff([f"{base}...HEAD"])

    print(f"environment: Python {platform.python_version()} / {platform.platform()}")
    print("evidence JSON and authority-document hash: PASS")
    print(f"product source hashes: PASS ({len(source_hashes)})")
    print(f"previous runtime evidence hashes: PASS ({len(evidence['existing_runtime_evidence'])})")
    print(f"relative authority links: PASS ({relative_links})")
    print(f"authority table: PASS ({columns} columns)")
    print("Mermaid sequence fence: PASS")
    print("authority diagram packet-relay / tick-return / durability ordering: PASS")
    print("source-order packet relay / tick-return / durable-receipt checks: PASS")
    print("PLAN.md and PLAN2.md / MASTER_PLAN.md recorded identities: PASS")
    print("local Git base/branch/worktree and status recovery pointers: PASS")
    print("working, staged, and PR diff whitespace checks: PASS")
    if user_plan2:
        print("user root PLAN2.md byte identity: PASS")


if __name__ == "__main__":
    main()

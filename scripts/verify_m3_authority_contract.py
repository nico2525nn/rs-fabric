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
    status = (ROOT / "docs/goal/STATUS.md").read_text(encoding="utf-8")
    require("PR #222" in status, "current status task")
    require(
        "PR #220 post-merge cleanup snapshot (`2026-10-27T18:25:16Z`" in status,
        "historical workspace snapshot scope",
    )

    base = evidence["base_commit"]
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
    print("packet relay / tick-return / durability order: PASS")
    print("PLAN.md and PLAN2.md / MASTER_PLAN.md recorded identities: PASS")
    print("current PR/recovery status: PASS")
    print("working, staged, and PR diff whitespace checks: PASS")
    if user_plan2:
        print("user root PLAN2.md byte identity: PASS")


if __name__ == "__main__":
    main()

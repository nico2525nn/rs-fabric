#!/usr/bin/env python3
"""Check the M3 exact-participant receipt boundary without relying on historical run hashes."""

from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]


def require(condition: bool, message: str) -> None:
    if not condition:
        raise SystemExit(f"FAIL: {message}")


def require_ordered(source: str, markers: tuple[str, ...], label: str) -> None:
    positions = [source.find(marker) for marker in markers]
    require(all(position >= 0 for position in positions), f"{label}: missing source marker")
    require(positions == sorted(positions), f"{label}: source order changed")


def main() -> None:
    tick_gate = (
        ROOT / "fabric-frontend/src/main/java/dev/rsfabric/frontend/mixin/MinecraftServerTickGateMixin.java"
    ).read_text(encoding="utf-8")
    require(tick_gate.count("server.saveAll(true, false, false)") == 1, "one non-global-flush post-commit save")
    require("requiresDurablePlayerActionFlush" not in tick_gate, "no packet-gated whole-world flush request")

    ack_start = tick_gate.index("private void rsfabric$acknowledgeM3DurableCommitAfterExactParticipantSave(")
    ack_end = tick_gate.find("\n    @Unique", ack_start + 1)
    require(ack_end > ack_start, "durable receipt acknowledgment handler boundary")
    ack_handler = tick_gate[ack_start:ack_end]
    require(
        "shouldAcknowledgeDurableReceiptAfterVanillaSave(" in ack_handler and "|| !flush" not in ack_handler,
        "receipt acknowledgment does not depend on Minecraft's global flush flag",
    )
    require(
        "acknowledgeAfterSuccessfulExactSave(server, flush)" in ack_handler,
        "receipt records the save invocation's actual global-flush scope",
    )

    persistence = (
        ROOT / "fabric-frontend/src/main/java/dev/rsfabric/frontend/M3WorldCommitPersistentState.java"
    ).read_text(encoding="utf-8")
    helper_start = persistence.index("static boolean shouldAcknowledgeDurableReceiptAfterVanillaSave(")
    helper_end = persistence.index("static boolean shouldRestoreRustWorldCommitBaseline(", helper_start)
    helper = persistence[helper_start:helper_end]
    require(
        "tickGateEnabled && (!javaWorldAuthorityEnabled || durablePlayerActionEnabled)" in helper,
        "receipt eligibility remains restricted to the intended M3 modes",
    )
    receipt_start = persistence.index("public static void acknowledgeAfterSuccessfulExactSave(")
    receipt_end = persistence.index("static boolean hasExactCommittedReceipt(", receipt_start)
    receipt = persistence[receipt_start:receipt_end]
    require_ordered(
        receipt,
        (
            "forceWorldCommitArtifactsForReceipt(",
            "participant.forcedReceiptParticipantFile",
            "participant.forcedReceiptRegionFile",
            "M3WorldCommitPersistentState persisted = readPersistedState(server)",
            "hasExactCommittedReceipt(persisted, expected)",
            '"recordM3WorldDurableReceipt"',
            "flush_scope=exact_participants whole_world_flush_required=false",
            "global_flush=%s exact_chunk_worker_joined=true",
            '"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=%s',
        ),
        "exact-participant durable receipt boundary",
    )
    durable_marker_start = receipt.index('"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=%s')
    durable_marker_end = receipt.index('%n",', durable_marker_start)
    durable_marker = receipt[durable_marker_start:durable_marker_end]
    require(
        "global_flush=%s" in durable_marker
        and "global_flush=false" not in durable_marker
        and "participant_wal_cleared=true" in durable_marker
        and "participant_pending_wal=true" not in durable_marker
        and "flush=true" not in durable_marker,
        "durable receipt log describes the actual exact-participant boundary and cleared WAL",
    )
    require(
        "public static void acknowledgeAfterSuccessfulExactSave(MinecraftServer server, boolean globalFlush)"
        in receipt
        and receipt.count("globalFlush") == 3,
        "both durable receipt markers report the save's actual global-flush flag",
    )

    chunk_save = (
        ROOT
        / "fabric-frontend/src/main/java/dev/rsfabric/frontend/mixin/ThreadedAnvilChunkStorageSaveGuardMixin.java"
    ).read_text(encoding="utf-8")
    require_ordered(
        chunk_save[
            chunk_save.index("private void rsfabric$waitForM3MarkerRegionWrite(") : chunk_save.index(
                "\n    @Redirect", chunk_save.index("private void rsfabric$waitForM3MarkerRegionWrite(")
            )
        ],
        (
            "((ThreadedAnvilChunkStorage) (Object) this).completeAll();",
            "M3WorldCommitPersistentState.forceCompletedRegionWrite(server, world, chunk)",
        ),
        "exact marker chunk worker join and region force",
    )
    record_start = chunk_save.index("private void rsfabric$recordGuardedChunkSaveResult(")
    record_end = chunk_save.index("\n    @Inject", record_start + 1)
    require(
        "M3WorldCommitPersistentState.recordSuccessfulChunkSave(world.getServer(), world, chunk)"
        in chunk_save[record_start:record_end],
        "exact marker chunk commit receipt follows the guarded save result",
    )
    print("PASS: M3 receipt depends on exact forced participants, not a whole-world synchronous flush")


if __name__ == "__main__":
    main()

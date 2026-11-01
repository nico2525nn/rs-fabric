#!/usr/bin/env python3
"""Check the M3 durable receipt and accurately bounded save barrier."""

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
        "receipt records the actual save invocation flush scope",
    )

    persistence = (
        ROOT / "fabric-frontend/src/main/java/dev/rsfabric/frontend/M3WorldCommitPersistentState.java"
    ).read_text(encoding="utf-8")
    helper_start = persistence.index("static boolean shouldAcknowledgeDurableReceiptAfterVanillaSave(")
    helper_end = persistence.index("static boolean shouldRestoreRustWorldCommitBaseline(", helper_start)
    helper = persistence[helper_start:helper_end]
    require(
        "tickGateEnabled && (!javaWorldAuthorityEnabled || durablePlayerActionEnabled)" in helper,
        "receipt eligibility remains restricted to intended M3 modes",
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
            '"receipt_scope=exact_participant_artifacts completion_scope=overworld_storage_io_barrier "',
            '"whole_world_flush_required=false global_flush=%s "',
            '"overworld_storage_io_barrier_completed=true exact_marker_chunk_forced=true "',
            '"participant_and_region_forced=true "',
            '"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=%s',
        ),
        "durable participant receipt after the shared Overworld storage barrier",
    )
    marker_start = receipt.index('"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=%s')
    marker_end = receipt.index('%n",', marker_start)
    marker = receipt[marker_start:marker_end]
    require(
        "global_flush=%s" in marker
        and "global_flush=false" not in marker
        and "participant_wal_cleared=true" in marker
        and "participant_pending_wal=true" not in marker
        and "flush=true" not in marker,
        "durable receipt log distinguishes its shared storage barrier from exact forced artifacts",
    )
    require(
        "public static void acknowledgeAfterSuccessfulExactSave(MinecraftServer server, boolean globalFlush)" in receipt
        and receipt.count("globalFlush") == 3,
        "both receipt markers report the save invocation's actual flush flag",
    )

    chunk_save = (
        ROOT
        / "fabric-frontend/src/main/java/dev/rsfabric/frontend/mixin/ThreadedAnvilChunkStorageSaveGuardMixin.java"
    ).read_text(encoding="utf-8")
    marker_save_start = chunk_save.index("private void rsfabric$waitForM3MarkerRegionWrite(")
    marker_save_end = chunk_save.find("\n    @Inject", marker_save_start + 1)
    require(marker_save_end > marker_save_start, "marker region write hook boundary")
    require_ordered(
        chunk_save[marker_save_start:marker_save_end],
        (
        "((ThreadedAnvilChunkStorage) (Object) this).completeAll();",
            "M3WorldCommitPersistentState.forceCompletedRegionWrite(server, world, chunk)",
        ),
        "shared Overworld storage barrier and exact marker region force",
    )
    record_start = chunk_save.index("private void rsfabric$recordGuardedChunkSaveResult(")
    record_end = chunk_save.find("\n    @Inject", record_start + 1)
    require(record_end > record_start, "guarded chunk save result hook boundary")
    require(
        "M3WorldCommitPersistentState.recordSuccessfulChunkSave(world.getServer(), world, chunk)"
        in chunk_save[record_start:record_end],
        "exact marker commit receipt follows the guarded save result",
    )
    print("PASS: M3 receipt records the shared Overworld storage barrier and forces exact participants without a global flush")


if __name__ == "__main__":
    main()

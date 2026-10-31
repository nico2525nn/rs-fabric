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
    admit_start = tick_gate.index("private void rsfabric$admitM3Tick(")
    admit_end = tick_gate.index("\n    @Inject", admit_start + 1)
    require_ordered(
        tick_gate[admit_start:admit_end],
        (
            "shouldDeferM3TickForDimensionWorkerBarrier(server)",
            '"requestM3Tick"',
        ),
        "an per-dimension worker barrier fences the next M3 tick before another Rust permit",
    )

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
            "receipt_scope=validated_exact_participants dimension_worker_scope=per_dimension whole_world_flush_required=false",
            "global_flush=%s dimension_worker_barrier_completed=true marker_write_included=true",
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
        and "participant.deferredAsyncRegionSaveGlobalFlush = globalFlush" in receipt
        and "boolean globalFlush = participant.deferredAsyncRegionSaveGlobalFlush" in receipt
        and "acknowledgeAfterSuccessfulExactSave(server, globalFlush)" in receipt,
        "durable receipt markers preserve the actual global-flush flag across asynchronous worker completion",
    )
    require(
        "private transient boolean dimensionWorkerBarrierPending" in persistence
        and "public static boolean shouldDeferM3TickForDimensionWorkerBarrier(MinecraftServer server)" in persistence
        and "public static void setDimensionWorkerBarrierPending(MinecraftServer server, boolean pending)" in persistence,
        "the process-local dimension-worker barrier fence is owned by the durable participant state",
    )

    chunk_save = (
        ROOT
        / "fabric-frontend/src/main/java/dev/rsfabric/frontend/mixin/ThreadedAnvilChunkStorageSaveGuardMixin.java"
    ).read_text(encoding="utf-8")
    track_start = chunk_save.index("private void rsfabric$trackM3MarkerRegionWrite(")
    track_end = chunk_save.index("\n    @Unique", track_start + 1)
    require_ordered(
        chunk_save[track_start:track_end],
        (
            "((StorageIoWorker) ((ThreadedAnvilChunkStorage) (Object) this).getWorker())",
            ".completeAll(true);",
            "rsfabric$watchMarkerDimensionBarrier(chunk, future);",
        ),
        "marker write per-dimension worker barrier is observed without a server-thread join",
    )
    require(
        "if (!rsfabric$m3PendingMarkerSkipReported)" in chunk_save
        and "repeated_attempts_suppressed=true" in chunk_save
        and "rsfabric$m3PendingMarkerSkipReported = false;" in chunk_save,
        "retries of the pending exact chunk keep it dirty without flooding the log",
    )
    require(
        "M3WorldCommitPersistentState.setDimensionWorkerBarrierPending(world.getServer(), true)" in chunk_save
        and "M3WorldCommitPersistentState.setDimensionWorkerBarrierPending(world.getServer(), false)" in chunk_save,
        "the per-dimension worker barrier opens and releases the M3 tick fence",
    )
    completion_start = chunk_save.index("private void rsfabric$completeMarkerWriteOnServerThread(")
    completion_end = chunk_save.index("\n    @Unique", completion_start + 1)
    completion = chunk_save[completion_start:completion_end]
    require_ordered(
        completion,
        (
            "M3WorldCommitPersistentState.forceCompletedRegionWrite(server, world, chunk)",
            "M3WorldCommitPersistentState.recordSuccessfulChunkSave(server, world, chunk)",
            "M3WorldCommitPersistentState.acknowledgeAfterAsynchronousExactChunkWrite(server)",
        ),
        "exact marker completion forces and verifies the region before receipt acknowledgment",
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

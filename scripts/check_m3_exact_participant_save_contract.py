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
    admit_start = tick_gate.index("private void rsfabric$admitM3Tick(")
    admit_end = tick_gate.index("\n    @Inject", admit_start + 1)
    require_ordered(
        tick_gate[admit_start:admit_end],
        ("shouldDeferM3TickForDurableCommitIo(server)", '"requestM3Tick"'),
        "an exact region worker future fences the next Rust tick permit",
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
    receipt_start = persistence.index("public static boolean acknowledgeAfterSuccessfulExactSave(")
    receipt_end = persistence.index("static boolean hasExactCommittedReceipt(", receipt_start)
    receipt = persistence[receipt_start:receipt_end]
    require_ordered(
        receipt,
        (
            "!expected.encode().equals(participant.forcedIntentReceipt)",
            "ServerWorld world = M3WorldDimension.resolve(server, expected.dimension())",
            "M3UnsafeWorldSaveGuard.shouldDeferWorldSaveReplay(server, world)",
            "requireLiveWorldMatches(server, position, expected)",
            "return acceptPersistedMarkerReceiptAfterExactSave(server, participant, expected, globalFlush)",
            "scheduleReceiptParticipantReadback(server, participant, expected, globalFlush)",
        ),
        "exact dimension live-state and chunk-save proof before durable receipt",
    )

    persisted_readback_start = persistence.index(
        "private static boolean acceptPersistedMarkerReceiptAfterExactSave("
    )
    persisted_readback_end = persistence.index("private static void scheduleReceiptParticipantReadback(", persisted_readback_start)
    persisted_readback = persistence[persisted_readback_start:persisted_readback_end]
    require_ordered(
        persisted_readback,
        (
            "M3WorldCommitPersistentState persisted = readPersistedState(server)",
            "hasExactCommittedReceipt(persisted, expected)",
            "participant.encodedWorldAuthorityCheckpoint.equals(",
            "acceptDurableReceiptAfterParticipantReadback(server, participant, expected, globalFlush)",
        ),
        "participant readback includes the exact receipt and world-authority checkpoint",
    )

    durable_ack_start = persistence.index(
        "private static void acceptDurableReceiptAfterParticipantReadback("
    )
    durable_ack_end = persistence.index(
        "public static boolean acknowledgeAfterAsynchronousExactChunkWrite(", durable_ack_start
    )
    durable_ack = persistence[durable_ack_start:durable_ack_end]
    require_ordered(
        durable_ack,
        (
            '"recordM3WorldDurableReceipt"',
            '"receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier "',
            '"whole_world_flush_required=false global_flush=%s "',
            '"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "',
            '"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=%s',
            "releaseDurablePlayerActionOutbound(server, expected)",
        ),
        "durable receipt and packet release after exact participant and dimension region proofs",
    )
    marker_start = durable_ack.index('"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=%s')
    marker_end = durable_ack.index('durable=true"', marker_start) + len('durable=true"')
    marker = durable_ack[marker_start:marker_end]
    require(
        "global_flush=%s" in marker
        and "global_flush=false" not in marker
        and "participant_wal_cleared=true" in marker
        and "participant_pending_wal=true" not in marker
        and "flush=true" not in marker,
        "durable receipt records the actual save flush flag and exact forced artifacts",
    )
    require(
        "M3WorldDimension.regionFile(server, world, new ChunkPos(position))" in persistence
        and "M3WorldDimension.regionFile(server, world, chunk.getPos())" in persistence,
        "region force and readback resolve the exact snapshot dimension",
    )
    require(
        "public static boolean acknowledgeAfterSuccessfulExactSave(MinecraftServer server, boolean globalFlush)" in receipt
        and "participant.deferredAsyncRegionSaveGlobalFlush = globalFlush" in receipt
        and "boolean globalFlush = participant.deferredAsyncRegionSaveGlobalFlush" in receipt
        and "acknowledgeAfterSuccessfulExactSave(server, globalFlush)" in receipt,
        "the actual save flush flag survives deferred worker completion",
    )
    require(
        "private transient M3DurableCommitIoFence durableCommitIoFence" in persistence
        and "public static boolean shouldDeferM3TickForDurableCommitIo(MinecraftServer server)" in persistence
        and "public static void setExactRegionWriteFuturePending(MinecraftServer server, boolean pending)" in persistence,
        "the durable participant owns a process-local exact-region tick fence",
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
            "rsfabric$watchMarkerWorkerFuture(chunk, future);",
        ),
        "exact marker StorageIoWorker completion is observed without joining on the server thread",
    )
    require(
        "if (!rsfabric$m3PendingMarkerSkipReported)" in chunk_save
        and "repeated_attempts_suppressed=true" in chunk_save,
        "retries for the exact pending marker chunk remain bounded and quiet",
    )
    require(
        "M3WorldCommitPersistentState.setExactRegionWriteFuturePending(world.getServer(), true)" in chunk_save
        and "M3WorldCommitPersistentState.setExactRegionWriteFuturePending(world.getServer(), false)" in chunk_save,
        "the exact worker future opens and closes the tick fence",
    )
    completion_watch_start = chunk_save.index("private void rsfabric$watchMarkerWorkerFuture(")
    completion_watch_end = chunk_save.index("\n    @Unique", completion_watch_start + 1)
    completion_watch = chunk_save[completion_watch_start:completion_watch_end]
    require(
        "server.send(new ServerTask(" in completion_watch
        and "durable_receipt=false server_shutdown_requested=true" in completion_watch
        and "server.stop(false);" in completion_watch,
        "failed completion dispatch shuts down without releasing the tick fence or issuing a receipt",
    )
    require(
        "rsfabric$m3PendingMarkerRetryUsed = false" not in completion_watch,
        "registering a worker completion does not reset the logical save's retry budget",
    )
    retry_start = chunk_save.index("private void rsfabric$retryOrFailMarkerWrite(")
    retry_end = chunk_save.index("\n    @Unique", retry_start + 1)
    retry = chunk_save[retry_start:retry_end]
    require_ordered(
        retry,
        (
            "if (rsfabric$m3PendingMarkerRetryUsed)",
            "rsfabric$m3PendingMarkerRetryUsed = true;",
            "CompletableFuture<Void> retryFuture =",
            "rsfabric$watchMarkerWorkerFuture(chunk, retryFuture);",
        ),
        "worker failure receives at most one reserialized retry",
    )
    clear_start = chunk_save.index("private void rsfabric$clearPendingMarkerWrite(")
    clear_end = chunk_save.index("\n    @Redirect", clear_start + 1)
    require(
        "rsfabric$m3PendingMarkerRetryUsed = false;" in chunk_save[clear_start:clear_end],
        "the retry budget resets only after the pending marker write is cleared",
    )
    require(
        "retry=none reason=worker_barrier_creation_failed" in chunk_save,
        "synchronous worker barrier creation failure is not mislabeled as retried",
    )
    completion_start = chunk_save.index("private void rsfabric$completeMarkerWriteOnServerThread(")
    require_ordered(
        chunk_save[completion_start : chunk_save.index("\n    @Unique", completion_start + 1)],
        (
            "rsfabric$queueFinalMarkerStorageBarrier(chunk, future)",
        ),
        "the first StorageIoWorker future must complete before the post-save barrier is queued",
    )
    barrier_start = chunk_save.index("private void rsfabric$queueFinalMarkerStorageBarrier(")
    barrier_end = chunk_save.index("\n    @Unique", barrier_start + 1)
    barrier = chunk_save[barrier_start:barrier_end]
    require(
        ".completeAll(true)" in barrier
        and "server_thread_wait=false" in barrier
        and "rsfabric$completeFinalMarkerStorageBarrierOnServerThread(" in barrier,
        "post-save StorageIoWorker barrier is awaited asynchronously without a server-thread join",
    )
    final_barrier_start = chunk_save.index("private void rsfabric$completeFinalMarkerStorageBarrierOnServerThread(")
    final_barrier_end = chunk_save.index("\n    @Unique", final_barrier_start + 1)
    final_barrier = chunk_save[final_barrier_start:final_barrier_end]
    require_ordered(
        final_barrier,
        (
            "worker_future_completed=true server_thread_wait=false",
            "rsfabric$startMarkerRegionDurabilityWorker(chunk, storageFuture)",
        ),
        "the exact region proof starts only after the post-save storage barrier",
    )
    durability_start = chunk_save.index("private void rsfabric$completeMarkerDurabilityOnServerThread(")
    completion_end = chunk_save.index("\n    @Unique", durability_start + 1)
    require_ordered(
        chunk_save[chunk_save.index("private void rsfabric$startMarkerRegionDurabilityWorker(") : durability_start],
        (
            "M3WorldCommitPersistentState.forceCompletedRegionWrite(server, world, chunk)",
            "durabilityFuture.whenComplete(",
            "rsfabric$completeMarkerDurabilityOnServerThread(",
        ),
        "the exact region force/readback is dispatched only after both storage barriers",
    )
    require_ordered(
        chunk_save[durability_start:completion_end],
        (
            "M3WorldCommitPersistentState.completeForcedRegionWrite(server, world, chunk, readback)",
            "M3WorldCommitPersistentState.recordSuccessfulChunkSave(server, world, chunk)",
            "M3WorldCommitPersistentState.acknowledgeAfterAsynchronousExactChunkWrite(server)",
        ),
        "the asynchronous exact region force/readback completes before its durable receipt is acknowledged",
    )
    chunk_commit_start = persistence.index("public static void recordSuccessfulChunkSave(")
    chunk_commit_end = persistence.index("\n    /** Restores a monotonic baseline", chunk_commit_start)
    chunk_commit = persistence[chunk_commit_start:chunk_commit_end]
    require_ordered(
        chunk_commit,
        (
            "!M3WorldDimension.matches(world, pending.dimension())",
            "!pending.encode().equals(state.forcedIntentReceipt)",
            "!pending.encode().equals(state.forcedRegionReadbackReceipt)",
            "if (chunk.needsSaving())",
            "state.encodedCommittedReceipt = state.encodedPendingReceipt",
            "state.pendingReceiptParticipantCandidate = encodeParticipantCandidate(state)",
        ),
        "only the exact dimension chunk with matching intent and force proofs advances the participant",
    )
    require(
        "forceCompletedRegionArtifact(Path path)" in persistence
        and "M3WorldDimension.regionFile(server, world, chunk.getPos())" in persistence,
        "bounded durability worker forces the exact dimension region artifact",
    )
    print("PASS: M3 receipt waits for StorageIoWorker and bounded off-thread region force/readback")


if __name__ == "__main__":
    main()

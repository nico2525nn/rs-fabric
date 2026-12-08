package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Source-order contract: no durable receipt before the exact participant and region proofs. */
final class M3ExactParticipantSaveOrderTest {
    @Test
    void tickGateFencesPermitsAndRecordsTheActualFlushScope() throws IOException {
        String gate = source("mixin/MinecraftServerTickGateMixin");
        ordered(section(gate, "private void rsfabric$admitM3Tick(", "\n    @Inject"),
                "shouldDeferM3TickForDurableCommitIo(server)", "\"requestM3Tick\"");
        String ack = section(gate, "private void rsfabric$acknowledgeM3DurableCommitAfterExactParticipantSave(", "\n    @Unique");
        present(ack, "shouldAcknowledgeDurableReceiptAfterVanillaSave(", "acknowledgeAfterSuccessfulExactSave(server, flush)");
        absent(ack, "|| !flush");
        absent(gate, "requiresDurablePlayerActionFlush");
        assertTrue(gate.split("server\\.saveAll\\(true, false, false\\)", -1).length == 2, "one non-flush save");
    }

    @Test
    void receiptFollowsExactParticipantReadback() throws IOException {
        String state = source("M3WorldCommitPersistentState");
        present(section(state, "static boolean shouldAcknowledgeDurableReceiptAfterVanillaSave(", "static boolean shouldRestoreRustWorldCommitBaseline("),
                "tickGateEnabled && (!javaWorldAuthorityEnabled || durablePlayerActionEnabled)");
        String receipt = section(state, "public static boolean acknowledgeAfterSuccessfulExactSave(", "static boolean hasExactCommittedReceipt(");
        ordered(receipt, "!expected.encode().equals(participant.forcedIntentReceipt)",
                "ServerWorld world = M3WorldDimension.resolve(server, expected.dimension())",
                "M3UnsafeWorldSaveGuard.shouldDeferWorldSaveReplay(server, world)",
                "requireLiveWorldMatches(server, position, expected)",
                "return acceptPersistedMarkerReceiptAfterExactSave(server, participant, expected, globalFlush)",
                "scheduleReceiptParticipantReadback(server, participant, expected, globalFlush)");
        present(receipt, "public static boolean acknowledgeAfterSuccessfulExactSave(MinecraftServer server, boolean globalFlush)",
                "participant.deferredAsyncRegionSaveGlobalFlush = globalFlush",
                "boolean globalFlush = participant.deferredAsyncRegionSaveGlobalFlush",
                "acknowledgeAfterSuccessfulExactSave(server, globalFlush)");
        ordered(section(state, "private static boolean acceptPersistedMarkerReceiptAfterExactSave(", "private static void scheduleReceiptParticipantReadback("),
                "M3WorldCommitPersistentState persisted = readPersistedState(server)",
                "hasExactCommittedReceipt(persisted, expected)",
                "participant.encodedWorldAuthorityCheckpoint.equals(",
                "acceptDurableReceiptAfterParticipantReadback(server, participant, expected, globalFlush)");
        String durableAck = section(state, "private static void acceptDurableReceiptAfterParticipantReadback(", "public static boolean acknowledgeAfterAsynchronousExactChunkWrite(");
        ordered(durableAck, "\"recordM3WorldDurableReceipt\"",
                "\"receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier \"",
                "\"whole_world_flush_required=false global_flush=%s \"",
                "\"dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true \"",
                "\"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=%s",
                "releaseDurablePlayerActionOutbound(server, expected)");
        String marker = section(durableAck, "\"RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=%s", "durable=true\"");
        present(marker, "global_flush=%s", "participant_wal_cleared=true");
        absent(marker, "global_flush=false", "participant_pending_wal=true", "flush=true");
        ordered(section(state, "public static void recordSuccessfulChunkSave(", "\n    /** Restores a monotonic baseline"),
                "!M3WorldDimension.matches(world, pending.dimension())",
                "!pending.encode().equals(state.forcedIntentReceipt)",
                "!pending.encode().equals(state.forcedRegionReadbackReceipt)",
                "if (chunk.needsSaving())",
                "state.encodedCommittedReceipt = state.encodedPendingReceipt",
                "state.pendingReceiptParticipantCandidate = encodeParticipantCandidate(state)");
        present(state, "M3WorldDimension.regionFile(server, world, new ChunkPos(position))",
                "M3WorldDimension.regionFile(server, world, chunk.getPos())", "forceCompletedRegionArtifact(Path path)",
                "private transient M3DurableCommitIoFence durableCommitIoFence",
                "public static boolean shouldDeferM3TickForDurableCommitIo(MinecraftServer server)",
                "public static void setExactRegionWriteFuturePending(MinecraftServer server, boolean pending)");
    }

    @Test
    void exactRegionWriteWaitsForStorageBarriersBeforeTheReceipt() throws IOException {
        String save = source("mixin/ThreadedAnvilChunkStorageSaveGuardMixin");
        ordered(method(save, "trackM3MarkerRegionWrite"),
                "((StorageIoWorker) ((ThreadedAnvilChunkStorage) (Object) this).getWorker())",
                ".completeAll(true);", "rsfabric$watchMarkerWorkerFuture(chunk, future);");
        String watch = method(save, "watchMarkerWorkerFuture");
        present(watch, "server.send(new ServerTask(", "durable_receipt=false server_shutdown_requested=true", "server.stop(false);");
        absent(watch, "rsfabric$m3PendingMarkerRetryUsed = false");
        ordered(method(save, "retryOrFailMarkerWrite"),
                "if (rsfabric$m3PendingMarkerRetryUsed)", "rsfabric$m3PendingMarkerRetryUsed = true;",
                "CompletableFuture<Void> retryFuture =", "rsfabric$watchMarkerWorkerFuture(chunk, retryFuture);");
        present(section(save, "private void rsfabric$clearPendingMarkerWrite(", "\n    @Redirect"), "rsfabric$m3PendingMarkerRetryUsed = false;");
        present(method(save, "completeMarkerWriteOnServerThread"), "rsfabric$queueFinalMarkerStorageBarrier(chunk, future)");
        present(method(save, "queueFinalMarkerStorageBarrier"), ".completeAll(true)", "server_thread_wait=false",
                "rsfabric$completeFinalMarkerStorageBarrierOnServerThread(");
        ordered(method(save, "completeFinalMarkerStorageBarrierOnServerThread"),
                "worker_future_completed=true server_thread_wait=false",
                "rsfabric$startMarkerRegionDurabilityWorker(chunk, storageFuture)");
        ordered(section(save, "private void rsfabric$startMarkerRegionDurabilityWorker(", "private void rsfabric$completeMarkerDurabilityOnServerThread("),
                "M3WorldCommitPersistentState.forceCompletedRegionWrite(server, world, chunk)",
                "durabilityFuture.whenComplete(", "rsfabric$completeMarkerDurabilityOnServerThread(");
        ordered(method(save, "completeMarkerDurabilityOnServerThread"),
                "M3WorldCommitPersistentState.completeForcedRegionWrite(server, world, chunk, readback)",
                "M3WorldCommitPersistentState.recordSuccessfulChunkSave(server, world, chunk)",
                "M3WorldCommitPersistentState.acknowledgeAfterAsynchronousExactChunkWrite(server)");
        present(save, "if (!rsfabric$m3PendingMarkerSkipReported)", "repeated_attempts_suppressed=true",
                "retry=none reason=worker_barrier_creation_failed",
                "M3WorldCommitPersistentState.setExactRegionWriteFuturePending(world.getServer(), true)",
                "M3WorldCommitPersistentState.setExactRegionWriteFuturePending(world.getServer(), false)");
    }

    private static String source(String name) throws IOException {
        return Files.readString(Path.of("src/main/java/dev/rsfabric/frontend/" + name + ".java"));
    }

    private static String method(String source, String name) {
        return section(source, "private void rsfabric$" + name + "(", "\n    @Unique");
    }

    /** From {@code start} up to the next {@code end}; excluding it keeps an end declaration from matching a call. */
    private static String section(String source, String start, String end) {
        int from = source.indexOf(start);
        int to = from < 0 ? -1 : source.indexOf(end, from + 1);
        assertTrue(to >= 0, "missing section " + start);
        return source.substring(from, to);
    }

    /** The first occurrences of the markers must appear in the given order. */
    private static void ordered(String source, String... markers) {
        int previous = -1;
        for (String marker : markers) {
            int position = source.indexOf(marker);
            assertTrue(position > previous, "missing or out of order: " + marker);
            previous = position;
        }
    }

    private static void present(String source, String... markers) {
        for (String marker : markers) {
            assertTrue(source.contains(marker), "missing: " + marker);
        }
    }

    private static void absent(String source, String... markers) {
        for (String marker : markers) {
            assertFalse(source.contains(marker), "forbidden: " + marker);
        }
    }
}

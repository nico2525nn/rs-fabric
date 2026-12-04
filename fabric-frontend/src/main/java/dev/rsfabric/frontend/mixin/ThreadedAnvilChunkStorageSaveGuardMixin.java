package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3ChunkSerializerFailureProbe;
import dev.rsfabric.frontend.M3ChunkSerializerQueuedCrashProbe;
import dev.rsfabric.frontend.M3ChunkSerializerRegionWriteCrashProbe;
import dev.rsfabric.frontend.M3DeferredChunkUnloadStorage;
import dev.rsfabric.frontend.M3DeferredChunkUnloadQueue;
import dev.rsfabric.frontend.M3GuardedChunkSaveResult;
import dev.rsfabric.frontend.M3GuardedChunkUnloadRetry;
import dev.rsfabric.frontend.M3RegionWriteFaultProbe;
import dev.rsfabric.frontend.M3PendingChunkUnload;
import dev.rsfabric.frontend.M3RegionDurabilityIo;
import dev.rsfabric.frontend.M3SaveTimingProbeContext;
import dev.rsfabric.frontend.M3UnsafeWorldSaveGuard;
import dev.rsfabric.frontend.M3WorldCommitPersistentState;
import dev.rsfabric.frontend.M3WorldTimeSaveFence;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTask;
import net.minecraft.server.world.ChunkHolder;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.server.world.ThreadedAnvilChunkStorage;
import net.minecraft.world.ChunkSerializer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.storage.StorageIoWorker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

/** Saves unrelated chunks normally and holds exact M3 chunk unload callbacks until saving is safe. */
@Mixin(ThreadedAnvilChunkStorage.class)
public abstract class ThreadedAnvilChunkStorageSaveGuardMixin implements M3DeferredChunkUnloadStorage {
    @Shadow
    @Final
    ServerWorld world;

    @Unique
    private M3DeferredChunkUnloadQueue<M3PendingChunkUnload> rsfabric$deferredChunkUnloads;

    @Unique
    private Chunk rsfabric$m3PendingMarkerWriteChunk;

    @Unique
    private CompletableFuture<Void> rsfabric$m3PendingMarkerWriteFuture;

    @Unique
    private CompletableFuture<M3RegionDurabilityIo.Readback> rsfabric$m3PendingMarkerDurabilityFuture;

    @Unique
    private CompletableFuture<Void> rsfabric$m3PendingMarkerFinalStorageFuture;

    @Unique
    private boolean rsfabric$m3PendingMarkerVanillaSaveSucceeded = true;

    @Unique
    private boolean rsfabric$m3PendingMarkerRetryUsed;

    @Unique
    private long rsfabric$m3ChunkBatchSaveStartedNanos;

    @Unique
    private boolean rsfabric$m3ChunkBatchSaveTimingActive;

    @Unique
    private boolean rsfabric$m3ChunkBatchSaveFlush;

    @Unique
    private M3SaveTimingProbeContext.Correlation rsfabric$m3ChunkBatchSaveCorrelation =
            M3SaveTimingProbeContext.Correlation.NONE;

    @Unique
    private boolean rsfabric$m3SkippedSaveForPendingWrite;

    @Unique
    private boolean rsfabric$m3PendingMarkerSkipReported;

    @Override
    @Unique
    public void rsfabric$retryDeferredChunkUnloads() {
        if (!world.getServer().isOnThread()) {
            throw new IllegalStateException("M3 deferred chunk unloads must be resumed on the server thread");
        }
        M3DeferredChunkUnloadQueue<M3PendingChunkUnload> pending = rsfabric$deferredChunkUnloads;
        if (pending == null) {
            return;
        }
        pending.retryReady(
                chunkPos -> M3UnsafeWorldSaveGuard.shouldBlockUnloadBeforePersistenceAttempt(
                        world.getServer(), world, chunkPos),
                (chunkPos, unload) -> {
                    return M3GuardedChunkUnloadRetry.retry(
                            world.getServer(),
                            world,
                            chunkPos,
                            world.isSavingDisabled(),
                            () -> rsfabric$saveChunk(unload.chunk()),
                            () -> rsfabric$invokeUnloadCallback(
                                    unload.holder(), unload.savingFuture(), unload.chunkPos(), unload.chunk()));
                });
        if (pending.size() == 0) {
            rsfabric$deferredChunkUnloads = null;
        }
    }

    @Override
    @Unique
    public boolean rsfabric$saveChunkSynchronously(Chunk chunk) {
        if (chunk == null || !world.getServer().isOnThread()
                || !world.isChunkLoaded(chunk.getPos().x, chunk.getPos().z)) {
            throw new IllegalStateException("M3 exact chunk save must run on the server thread for a loaded chunk");
        }
        boolean saved = rsfabric$saveChunk(chunk);
        if (saved) {
            // Vanilla's save method only enqueues setNbt on StorageIoWorker and discards
            // its future. This API promises a completed write, so join that worker here.
            ((ThreadedAnvilChunkStorage) (Object) this).completeAll();
        }
        return saved;
    }

    @Inject(
            method = "save(Z)V",
            at = @At("HEAD"),
            require = 1,
            expect = 1)
    private void rsfabric$startM3ChunkBatchSaveTiming(boolean flush, CallbackInfo callbackInfo) {
        M3SaveTimingProbeContext.Correlation correlation = M3SaveTimingProbeContext.isEnabledSafely()
                ? M3SaveTimingProbeContext.currentOrNone(world.getServer())
                : M3SaveTimingProbeContext.Correlation.NONE;
        rsfabric$m3ChunkBatchSaveTimingActive = correlation.isActive();
        rsfabric$m3ChunkBatchSaveStartedNanos = rsfabric$m3ChunkBatchSaveTimingActive ? System.nanoTime() : 0;
        rsfabric$m3ChunkBatchSaveFlush = flush;
        rsfabric$m3ChunkBatchSaveCorrelation = correlation;
    }

    @Inject(
            method = "save(Z)V",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$recordM3ChunkBatchSaveDuration(boolean flush, CallbackInfo callbackInfo) {
        long startedNanos = rsfabric$m3ChunkBatchSaveStartedNanos;
        boolean timingActive = rsfabric$m3ChunkBatchSaveTimingActive;
        boolean batchFlush = rsfabric$m3ChunkBatchSaveFlush;
        M3SaveTimingProbeContext.Correlation correlation = rsfabric$m3ChunkBatchSaveCorrelation;
        rsfabric$clearM3ChunkBatchSaveTiming();
        if (!timingActive || !correlation.isActive()) {
            return;
        }
        M3SaveTimingProbeContext.runTelemetrySafely(() -> System.err.printf(
                "RS_FABRIC_M3_CHUNK_BATCH_SAVE_TIMING dimension=%s flush=%s action_tick_sequence=%d "
                        + "action_operation_sequence=%d elapsed_nanos=%d%n",
                world.getRegistryKey().getValue(),
                batchFlush,
                correlation.actionTickSequence(),
                correlation.actionOperationSequence(),
                System.nanoTime() - startedNanos));
    }

    @Redirect(
            method = "save(Lnet/minecraft/server/world/ChunkHolder;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2LongMap;getOrDefault(JJ)J"),
            require = 1,
            expect = 1)
    private long rsfabric$skipCooldownForPendingDurableAction(
            Long2LongMap cooldowns, long chunkPos, long fallback, ChunkHolder holder) {
        long nextSave = cooldowns.getOrDefault(chunkPos, fallback);
        MinecraftServer server = world.getServer();
        if (!Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                || nextSave <= System.currentTimeMillis()
                || rsfabric$m3PendingMarkerWriteFuture != null
                || !M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, chunkPos)) {
            return nextSave;
        }
        Chunk chunk = holder.getSavingFuture().getNow(null);
        if (!M3WorldCommitPersistentState.hasPendingChunkSave(server, world, chunk)) {
            return nextSave;
        }
        // Vanilla still serializes this exact holder and updates its cooldown.
        // The existing storage worker and receipt gate determine durability.
        System.out.printf(
                "RS_FABRIC_M3_DURABLE_ACTION_SAVE_COOLDOWN_SKIPPED chunk_x=%d chunk_z=%d%n",
                chunk.getPos().x, chunk.getPos().z);
        return fallback;
    }

    @Unique
    private void rsfabric$clearM3ChunkBatchSaveTiming() {
        rsfabric$m3ChunkBatchSaveStartedNanos = 0;
        rsfabric$m3ChunkBatchSaveTimingActive = false;
        rsfabric$m3ChunkBatchSaveFlush = false;
        rsfabric$m3ChunkBatchSaveCorrelation = M3SaveTimingProbeContext.Correlation.NONE;
    }

    @Redirect(
            method = "save(Z)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/world/ThreadedAnvilChunkStorage;completeAll()V"),
            require = 1,
            expect = 1)
    private void rsfabric$measureM3ChunkWorkerCompletionOnBatchSave(ThreadedAnvilChunkStorage storage) {
        M3SaveTimingProbeContext.Correlation correlation = rsfabric$m3ChunkBatchSaveCorrelation;
        if (!rsfabric$m3ChunkBatchSaveTimingActive || !correlation.isActive()) {
            storage.completeAll();
            return;
        }
        long startedNanos = System.nanoTime();
        String outcome = "completed";
        try {
            storage.completeAll();
        } catch (RuntimeException | Error error) {
            outcome = "failed";
            throw error;
        } finally {
            String completionOutcome = outcome;
            long elapsedNanos = System.nanoTime() - startedNanos;
            M3SaveTimingProbeContext.runTelemetrySafely(() -> System.err.printf(
                    "RS_FABRIC_M3_CHUNK_WORKER_COMPLETE_ALL_TIMING dimension=%s flush=%s "
                            + "outcome=%s action_tick_sequence=%d action_operation_sequence=%d elapsed_nanos=%d%n",
                    world.getRegistryKey().getValue(),
                    rsfabric$m3ChunkBatchSaveFlush,
                    completionOutcome,
                    correlation.actionTickSequence(),
                    correlation.actionOperationSequence(),
                    elapsedNanos));
        }
    }

    @Inject(
            method = "save(Z)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$skipQuarantinedChunkBatchSave(boolean flush, CallbackInfo callbackInfo) {
        if (M3WorldCommitPersistentState.isRejectedStartupServer(world.getServer())) {
            System.err.printf(
                    "RS_FABRIC_M3_STARTUP_REJECTED_CHUNK_BATCH_SAVE_SKIPPED world_loaded=%s "
                            + "flush=%s dimension=%s%n",
                    M3WorldCommitPersistentState.rejectedStartupWorldWasLoaded(world.getServer()),
                    flush,
                    world.getRegistryKey().getValue());
            callbackInfo.cancel();
            return;
        }
        if (M3WorldTimeSaveFence.shouldSkipQuarantinedChunkBatchSave(
                world.getServer(), flush, world.getRegistryKey().getValue().toString())) {
            callbackInfo.cancel();
        }
    }

    @Inject(
            method = "save(Lnet/minecraft/world/chunk/Chunk;)Z",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$blockUnsafeChunkSerialization(Chunk chunk, CallbackInfoReturnable<Boolean> callbackInfo) {
        rsfabric$m3SkippedSaveForPendingWrite = false;
        MinecraftServer server = world.getServer();
        if (M3WorldCommitPersistentState.isRejectedStartupServer(server)) {
            System.err.printf(
                    "RS_FABRIC_M3_STARTUP_REJECTED_CHUNK_SAVE_SKIPPED world_loaded=%s "
                            + "chunk_x=%d chunk_z=%d%n",
                    M3WorldCommitPersistentState.rejectedStartupWorldWasLoaded(server),
                    chunk.getPos().x,
                    chunk.getPos().z);
            callbackInfo.setReturnValue(false);
            return;
        }
        boolean intermediateAirCrashProbeSave =
                M3ChunkSerializerRegionWriteCrashProbe.consumeIntermediateAirChunkSavePermit(
                        server, world, chunk.getPos().toLong());
        M3WorldTimeSaveFence.SaveDecision timeSaveDecision = M3WorldTimeSaveFence.beforeChunkSave(server);
        if (timeSaveDecision != M3WorldTimeSaveFence.SaveDecision.ALLOW
                && !(timeSaveDecision == M3WorldTimeSaveFence.SaveDecision.DEFER
                        && intermediateAirCrashProbeSave)) {
            callbackInfo.setReturnValue(false);
            return;
        }
        if (rsfabric$m3PendingMarkerWriteFuture != null
                && rsfabric$m3PendingMarkerWriteChunk == chunk) {
            rsfabric$m3SkippedSaveForPendingWrite = true;
            if (!rsfabric$m3PendingMarkerSkipReported) {
                rsfabric$m3PendingMarkerSkipReported = true;
                System.out.printf(
                        "RS_FABRIC_M3_REGION_WRITE_ASYNC_SAVE_SKIPPED chunk_x=%d chunk_z=%d "
                                + "reason=exact_write_future_pending dirty=true repeated_attempts_suppressed=true%n",
                        chunk.getPos().x,
                        chunk.getPos().z);
            }
            callbackInfo.setReturnValue(false);
            return;
        }
        long chunkPos = chunk.getPos().toLong();
        M3GuardedChunkSaveResult.prepare(world.getServer(), world, chunkPos, chunk::setNeedsSaving);
        if (M3UnsafeWorldSaveGuard.shouldDeferChunkSaveRetryForCurrentPass(
                world.getServer(), world, chunkPos)) {
            callbackInfo.setReturnValue(false);
            return;
        }
        if (!M3UnsafeWorldSaveGuard.shouldSkipChunkSave(
                server, world, chunkPos, intermediateAirCrashProbeSave)) {
            if (M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(world.getServer(), world, chunkPos)) {
                try {
                    M3WorldCommitPersistentState.persistPendingBeforeChunkSave(world.getServer(), world, chunk);
                } catch (RuntimeException error) {
                    System.err.printf(
                            "RS_FABRIC_M3_CHUNK_SAVE_BLOCKED reason=write-ahead-intent-failed error=%s detail=%s%n",
                            error.getClass().getName(),
                            String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '));
                    world.getServer().stop(false);
                    callbackInfo.setReturnValue(false);
                }
            }
            return;
        }
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(world.getServer(), world);
        if (M3UnsafeWorldSaveGuard.shouldReportChunkSaveBlocked(world.getServer(), world)) {
            System.err.printf(
                    "RS_FABRIC_M3_CHUNK_SAVE_BLOCKED reason=rust-tick-unacknowledged-or-rollback-unverified dimension=%s chunk_x=%d chunk_z=%d%n",
                    world.getRegistryKey().getValue(),
                    chunk.getPos().x,
                    chunk.getPos().z);
        }
        callbackInfo.setReturnValue(false);
    }

    @Inject(
            method = "save(Lnet/minecraft/world/chunk/Chunk;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/world/ThreadedAnvilChunkStorage;setNbt(Lnet/minecraft/util/math/ChunkPos;Lnet/minecraft/nbt/NbtCompound;)V",
                    shift = At.Shift.AFTER),
            require = 1,
            expect = 1)
    private void rsfabric$trackM3MarkerRegionWrite(Chunk chunk, CallbackInfoReturnable<Boolean> callbackInfo) {
        MinecraftServer server = world.getServer();
        if (!M3WorldCommitPersistentState.hasPendingChunkSave(server, world, chunk)) {
            return;
        }
        if (rsfabric$m3PendingMarkerWriteFuture != null) {
            if (rsfabric$m3PendingMarkerWriteChunk != chunk) {
                throw new IllegalStateException("M3 storage worker already owns a different pending marker write");
            }
            return;
        }
        CompletableFuture<Void> future;
        try {
            // VersionedChunkStorage.completeAll() joins this same worker future. Retain its
            // completion signal without joining on the server thread; the durable WAL and outbound
            // packet gate remain in place until this storage batch and the exact region proof finish.
            future = ((StorageIoWorker) ((ThreadedAnvilChunkStorage) (Object) this).getWorker())
                    .completeAll(true);
        } catch (RuntimeException error) {
            rsfabric$recordMarkerWriteFailure(chunk, error);
            System.err.printf(
                    "RS_FABRIC_M3_REGION_WRITE_WORKER_FAILED chunk_x=%d chunk_z=%d error=%s "
                            + "message=%s retry=none reason=worker_barrier_creation_failed "
                            + "restart_reconciliation_required=true%n",
                    chunk.getPos().x,
                    chunk.getPos().z,
                    error.getClass().getName(),
                    String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '));
            server.stop(false);
            return;
        }
        rsfabric$watchMarkerWorkerFuture(chunk, future);
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_ASYNC_QUEUED chunk_x=%d chunk_z=%d "
                        + "storage_worker_batch_future=true exact_marker_included=true server_thread_wait=false%n",
                chunk.getPos().x,
                chunk.getPos().z);
    }

    @Unique
    private void rsfabric$watchMarkerWorkerFuture(Chunk chunk, CompletableFuture<Void> future) {
        M3WorldCommitPersistentState.setExactRegionWriteFuturePending(world.getServer(), true);
        rsfabric$m3PendingMarkerWriteChunk = chunk;
        rsfabric$m3PendingMarkerWriteFuture = future;
        rsfabric$m3PendingMarkerVanillaSaveSucceeded = true;
        rsfabric$m3PendingMarkerSkipReported = false;
        future.whenComplete((ignored, error) -> {
            MinecraftServer server = world.getServer();
            try {
                // send() always queues, even when this callback is invoked inline for an already
                // completed future. The enclosing MinecraftServer.saveAll return must be observed
                // before an exact durable receipt can release the player packet gate.
                server.send(new ServerTask(
                        server.getTicks(), () -> rsfabric$completeMarkerWriteOnServerThread(chunk, future, error)));
            } catch (RuntimeException queueError) {
                System.err.printf(
                        "RS_FABRIC_M3_REGION_WRITE_COMPLETION_QUEUE_FAILED chunk_x=%d chunk_z=%d "
                                + "error=%s durable_receipt=false server_shutdown_requested=true "
                                + "wal_reconciliation_required=true%n",
                        chunk.getPos().x,
                        chunk.getPos().z,
                        queueError.getClass().getName());
                // MinecraftServer.running is volatile and stop(false) only clears it. The worker
                // thread cannot safely mutate the server-thread participant or release the tick
                // fence, so fail closed and let startup reconcile the already durable WAL.
                server.stop(false);
            }
        });
    }

    @Unique
    private void rsfabric$completeMarkerWriteOnServerThread(
            Chunk chunk, CompletableFuture<Void> future, Throwable writeError) {
        MinecraftServer server = world.getServer();
        if (!server.isOnThread()) {
            throw new IllegalStateException("M3 region write completion must run on the server thread");
        }
        if (future != rsfabric$m3PendingMarkerWriteFuture || chunk != rsfabric$m3PendingMarkerWriteChunk) {
            return;
        }
        if (!rsfabric$m3PendingMarkerVanillaSaveSucceeded) {
            RuntimeException error = new IllegalStateException(
                    "Vanilla returned a failed result for the queued M3 marker chunk save");
            rsfabric$recordMarkerWriteFailure(chunk, error);
            M3GuardedChunkSaveResult.complete(
                    server, world, chunk.getPos().toLong(), false, chunk::setNeedsSaving);
            System.err.printf(
                    "RS_FABRIC_M3_REGION_WRITE_VANILLA_SAVE_FAILED chunk_x=%d chunk_z=%d "
                            + "durable_receipt=false wal_reconciliation_required=true%n",
                    chunk.getPos().x,
                    chunk.getPos().z);
            server.stop(false);
            rsfabric$clearPendingMarkerWrite(future);
            return;
        }
        if (writeError != null) {
            rsfabric$retryOrFailMarkerWrite(chunk, future, writeError);
            return;
        }
        if (rsfabric$m3PendingMarkerRetryUsed) {
            System.err.printf(
                    "RS_FABRIC_M3_REGION_WRITE_WORKER_RETRY_COMPLETED chunk_x=%d chunk_z=%d "
                            + "attempt=1 reserialized=true durable_receipt=false%n",
                    chunk.getPos().x,
                    chunk.getPos().z);
        }
        rsfabric$queueFinalMarkerStorageBarrier(chunk, future);
    }

    @Unique
    private void rsfabric$queueFinalMarkerStorageBarrier(Chunk chunk, CompletableFuture<Void> storageFuture) {
        MinecraftServer server = world.getServer();
        CompletableFuture<Void> finalStorageFuture;
        try {
            // The first batch future is armed at marker serialization, before Vanilla finishes
            // queueing the enclosing world save. This second barrier runs after save() returns,
            // so the region force covers every chunk write from that save without joining here.
            finalStorageFuture = ((StorageIoWorker) ((ThreadedAnvilChunkStorage) (Object) this).getWorker())
                    .completeAll(true);
        } catch (RuntimeException error) {
            rsfabric$failMarkerDurability(
                    server,
                    chunk,
                    storageFuture,
                    new IllegalStateException("M3 final StorageIoWorker barrier could not be started", error));
            return;
        }
        rsfabric$m3PendingMarkerFinalStorageFuture = finalStorageFuture;
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_QUEUED chunk_x=%d chunk_z=%d "
                        + "storage_worker_batch_future=true server_thread_wait=false%n",
                chunk.getPos().x,
                chunk.getPos().z);
        finalStorageFuture.whenComplete((ignored, error) -> {
            try {
                server.send(new ServerTask(
                        server.getTicks(),
                        () -> rsfabric$completeFinalMarkerStorageBarrierOnServerThread(
                                chunk, storageFuture, finalStorageFuture, error)));
            } catch (RuntimeException queueError) {
                System.err.printf(
                        "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_COMPLETION_QUEUE_FAILED "
                                + "chunk_x=%d chunk_z=%d error=%s durable_receipt=false "
                                + "server_shutdown_requested=true wal_reconciliation_required=true%n",
                        chunk.getPos().x,
                        chunk.getPos().z,
                        queueError.getClass().getName());
                server.stop(false);
            }
        });
    }

    @Unique
    private void rsfabric$completeFinalMarkerStorageBarrierOnServerThread(
            Chunk chunk,
            CompletableFuture<Void> storageFuture,
            CompletableFuture<Void> finalStorageFuture,
            Throwable barrierError) {
        MinecraftServer server = world.getServer();
        if (!server.isOnThread()) {
            throw new IllegalStateException("M3 final storage barrier must complete on the server thread");
        }
        if (storageFuture != rsfabric$m3PendingMarkerWriteFuture || chunk != rsfabric$m3PendingMarkerWriteChunk) {
            return;
        }
        if (finalStorageFuture != rsfabric$m3PendingMarkerFinalStorageFuture) {
            rsfabric$failMarkerDurability(
                    server,
                    chunk,
                    storageFuture,
                    new IllegalStateException("M3 final StorageIoWorker barrier identity changed"));
            return;
        }
        if (barrierError != null) {
            Throwable cause = barrierError instanceof java.util.concurrent.CompletionException
                            && barrierError.getCause() != null
                    ? barrierError.getCause()
                    : barrierError;
            rsfabric$failMarkerDurability(
                    server,
                    chunk,
                    storageFuture,
                    new IllegalStateException("M3 final StorageIoWorker barrier failed", cause));
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_FINAL_STORAGE_BARRIER_COMPLETED chunk_x=%d chunk_z=%d "
                        + "worker_future_completed=true server_thread_wait=false%n",
                chunk.getPos().x,
                chunk.getPos().z);
        rsfabric$startMarkerRegionDurabilityWorker(chunk, storageFuture);
    }

    @Unique
    private void rsfabric$startMarkerRegionDurabilityWorker(Chunk chunk, CompletableFuture<Void> storageFuture) {
        MinecraftServer server = world.getServer();
        CompletableFuture<M3RegionDurabilityIo.Readback> durabilityFuture;
        try {
            durabilityFuture = M3WorldCommitPersistentState.forceCompletedRegionWrite(server, world, chunk);
        } catch (RuntimeException error) {
            rsfabric$failMarkerDurability(server, chunk, storageFuture, error);
            return;
        }
        rsfabric$m3PendingMarkerDurabilityFuture = durabilityFuture;
        durabilityFuture.whenComplete((readback, error) -> {
            try {
                server.send(new ServerTask(
                        server.getTicks(),
                        () -> rsfabric$completeMarkerDurabilityOnServerThread(
                                chunk, storageFuture, durabilityFuture, readback, error)));
            } catch (RuntimeException queueError) {
                System.err.printf(
                        "RS_FABRIC_M3_REGION_DURABILITY_COMPLETION_QUEUE_FAILED chunk_x=%d chunk_z=%d "
                                + "error=%s durable_receipt=false server_shutdown_requested=true "
                                + "wal_reconciliation_required=true%n",
                        chunk.getPos().x,
                        chunk.getPos().z,
                        queueError.getClass().getName());
                server.stop(false);
            }
        });
    }

    @Unique
    private void rsfabric$completeMarkerDurabilityOnServerThread(
            Chunk chunk,
            CompletableFuture<Void> storageFuture,
            CompletableFuture<M3RegionDurabilityIo.Readback> durabilityFuture,
            M3RegionDurabilityIo.Readback readback,
            Throwable ioError) {
        MinecraftServer server = world.getServer();
        if (!server.isOnThread()) {
            throw new IllegalStateException("M3 region durability completion must run on the server thread");
        }
        if (storageFuture != rsfabric$m3PendingMarkerWriteFuture
                || rsfabric$m3PendingMarkerFinalStorageFuture == null
                || !rsfabric$m3PendingMarkerFinalStorageFuture.isDone()
                || durabilityFuture != rsfabric$m3PendingMarkerDurabilityFuture
                || chunk != rsfabric$m3PendingMarkerWriteChunk) {
            rsfabric$recordMarkerWriteFailure(
                    chunk, new IllegalStateException("M3 region durability completion identity changed"));
            server.stop(false);
            return;
        }
        if (ioError != null || readback == null) {
            Throwable cause = ioError instanceof java.util.concurrent.CompletionException && ioError.getCause() != null
                    ? ioError.getCause()
                    : ioError;
            rsfabric$failMarkerDurability(
                    server,
                    chunk,
                    storageFuture,
                    new IllegalStateException("M3 asynchronous region force/readback failed", cause));
            return;
        }
        try {
            M3WorldCommitPersistentState.completeForcedRegionWrite(server, world, chunk, readback);
        } catch (RuntimeException error) {
            rsfabric$failMarkerDurability(server, chunk, storageFuture, error);
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=%d chunk_z=%d "
                        + "storage_worker_batch_future_completed=true region_file_force=true "
                        + "region_directory_force=true region_readback=true region_durability_worker=true "
                        + "final_storage_worker_batch_future_completed=true "
                        + "server_thread_wait=false%n",
                chunk.getPos().x,
                chunk.getPos().z);
        M3ChunkSerializerRegionWriteCrashProbe.haltAfterCompletedWrite(server, world, chunk);
        boolean guarded = M3GuardedChunkSaveResult.complete(
                server, world, chunk.getPos().toLong(), true, chunk::setNeedsSaving);
        if (!guarded) {
            rsfabric$clearPendingMarkerWrite(storageFuture);
            return;
        }
        if (M3WorldCommitPersistentState.hasLatchedRegionWriteFailure(server, world, chunk)) {
            System.err.printf(
                    "RS_FABRIC_M3_REGION_WRITE_FAILURE_SAVE_RELEASED chunk_x=%d chunk_z=%d "
                            + "vanilla_save_completed=true durable_receipt=false "
                            + "restart_reconciliation_required=true%n",
                    chunk.getPos().x,
                    chunk.getPos().z);
            rsfabric$clearPendingMarkerWrite(storageFuture);
            return;
        }
        boolean durableReceiptAccepted = false;
        try {
            M3WorldCommitPersistentState.recordSuccessfulChunkSave(server, world, chunk);
            durableReceiptAccepted =
                    M3WorldCommitPersistentState.acknowledgeAfterAsynchronousExactChunkWrite(server);
        } catch (RuntimeException error) {
            System.err.printf(
                    "RS_FABRIC_M3_CHUNK_SAVE_PARTICIPANT_FAILED error=%s message=%s%n",
                    error.getClass().getName(),
                    String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '));
            server.stop(false);
        } finally {
            rsfabric$clearPendingMarkerWrite(storageFuture, !durableReceiptAccepted);
        }
        if (durableReceiptAccepted) {
            try {
                M3WorldCommitPersistentState.runRuntimeDisableJavaOwnershipHandoffProbeAfterDurableAck(server);
            } catch (RuntimeException error) {
                System.err.printf(
                        "RS_FABRIC_M3_POST_ACK_HANDOFF_PROBE_FAILED error=%s message=%s%n",
                        error.getClass().getName(),
                        String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '));
                server.stop(false);
            }
        }
    }

    @Unique
    private void rsfabric$failMarkerDurability(
            MinecraftServer server, Chunk chunk, CompletableFuture<Void> storageFuture, RuntimeException error) {
        rsfabric$recordMarkerWriteFailure(chunk, error);
        M3GuardedChunkSaveResult.complete(
                server, world, chunk.getPos().toLong(), true, chunk::setNeedsSaving);
        System.err.printf(
                "RS_FABRIC_M3_REGION_DURABILITY_FAILED chunk_x=%d chunk_z=%d error=%s message=%s "
                        + "cause=%s durable_receipt=false restart_reconciliation_required=true%n",
                chunk.getPos().x,
                chunk.getPos().z,
                error.getClass().getName(),
                String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '),
                error.getCause() == null
                        ? "none"
                        : error.getCause().getClass().getName() + ":"
                                + String.valueOf(error.getCause().getMessage()).replace('\n', ' ').replace('\r', ' '));
        server.stop(false);
        rsfabric$clearPendingMarkerWrite(storageFuture);
    }

    @Unique
    private void rsfabric$retryOrFailMarkerWrite(Chunk chunk, CompletableFuture<Void> future, Throwable writeError) {
        RuntimeException error = writeError instanceof RuntimeException runtimeError
                ? runtimeError
                : new IllegalStateException("M3 marker region storage worker failed", writeError);
        rsfabric$recordMarkerWriteFailure(chunk, error);
        System.err.printf(
                "RS_FABRIC_M3_REGION_WRITE_WORKER_FAILED chunk_x=%d chunk_z=%d error=%s "
                        + "message=%s cause=%s retry=bounded-reserialize restart_reconciliation_required=true%n",
                chunk.getPos().x,
                chunk.getPos().z,
                error.getClass().getName(),
                String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '),
                error.getCause() == null
                        ? "none"
                        : error.getCause().getClass().getName() + ":"
                                + String.valueOf(error.getCause().getMessage()).replace('\n', ' ').replace('\r', ' '));
        world.getServer().stop(false);
        if (rsfabric$m3PendingMarkerRetryUsed) {
            M3GuardedChunkSaveResult.complete(
                    world.getServer(), world, chunk.getPos().toLong(), false, chunk::setNeedsSaving);
            System.err.printf(
                    "RS_FABRIC_M3_REGION_WRITE_WORKER_RETRY_FAILED chunk_x=%d chunk_z=%d "
                            + "attempt=1 save_result=failed wal_reconciliation_required=true%n",
                    chunk.getPos().x,
                    chunk.getPos().z);
            rsfabric$clearPendingMarkerWrite(future);
            return;
        }
        rsfabric$m3PendingMarkerRetryUsed = true;
        try {
            ThreadedAnvilChunkStorage storage = (ThreadedAnvilChunkStorage) (Object) this;
            storage.setNbt(chunk.getPos(), ChunkSerializer.serialize(world, chunk));
            CompletableFuture<Void> retryFuture = ((StorageIoWorker) storage.getWorker()).completeAll(true);
            rsfabric$watchMarkerWorkerFuture(chunk, retryFuture);
            System.err.printf(
                    "RS_FABRIC_M3_REGION_WRITE_WORKER_RETRY_QUEUED chunk_x=%d chunk_z=%d "
                            + "attempt=1 reserialized=true durable_receipt=false%n",
                    chunk.getPos().x,
                    chunk.getPos().z);
        } catch (RuntimeException retryError) {
            error.addSuppressed(retryError);
            M3GuardedChunkSaveResult.complete(
                    world.getServer(), world, chunk.getPos().toLong(), false, chunk::setNeedsSaving);
            System.err.printf(
                    "RS_FABRIC_M3_REGION_WRITE_WORKER_RETRY_FAILED chunk_x=%d chunk_z=%d "
                            + "attempt=1 save_result=failed wal_reconciliation_required=true%n",
                    chunk.getPos().x,
                    chunk.getPos().z);
            rsfabric$clearPendingMarkerWrite(future);
        }
    }

    @Unique
    private void rsfabric$recordMarkerWriteFailure(Chunk chunk, RuntimeException error) {
        try {
            M3WorldCommitPersistentState.recordRegionWriteFailure(world.getServer(), world, chunk, error);
        } catch (RuntimeException latchError) {
            error.addSuppressed(latchError);
        }
    }

    @Unique
    private void rsfabric$clearPendingMarkerWrite(CompletableFuture<Void> future) {
        rsfabric$clearPendingMarkerWrite(future, true);
    }

    @Unique
    private void rsfabric$clearPendingMarkerWrite(CompletableFuture<Void> future, boolean releaseTickFence) {
        if (future == rsfabric$m3PendingMarkerWriteFuture) {
            if (releaseTickFence) {
                M3WorldCommitPersistentState.setExactRegionWriteFuturePending(world.getServer(), false);
            } else {
                M3WorldCommitPersistentState.markExactRegionWriteFutureCompleted(world.getServer());
            }
            rsfabric$m3PendingMarkerWriteChunk = null;
            rsfabric$m3PendingMarkerWriteFuture = null;
            rsfabric$m3PendingMarkerDurabilityFuture = null;
            rsfabric$m3PendingMarkerFinalStorageFuture = null;
            rsfabric$m3PendingMarkerVanillaSaveSucceeded = true;
            rsfabric$m3PendingMarkerRetryUsed = false;
            rsfabric$m3PendingMarkerSkipReported = false;
        }
    }

    @Redirect(
            method = "save(Lnet/minecraft/world/chunk/Chunk;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/chunk/Chunk;setNeedsSaving(Z)V",
                    ordinal = 0),
            require = 1,
            expect = 1)
    private void rsfabric$retainDirtyBitUntilGuardedChunkSaveCompletes(Chunk chunk, boolean needsSaving) {
        if (needsSaving || !M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(
                world.getServer(), world, chunk.getPos().toLong())) {
            chunk.setNeedsSaving(needsSaving);
        }
    }

    @Redirect(
            method = "save(Lnet/minecraft/world/chunk/Chunk;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/ChunkSerializer;serialize(Lnet/minecraft/server/world/ServerWorld;Lnet/minecraft/world/chunk/Chunk;)Lnet/minecraft/nbt/NbtCompound;"),
            require = 1,
            expect = 1)
    private NbtCompound rsfabric$injectOneExactMarkerSerializerFailure(ServerWorld saveWorld, Chunk chunk) {
        if (M3ChunkSerializerFailureProbe.injectOnce(saveWorld, chunk)) {
            throw new IllegalStateException("injected one M3 marker chunk serializer failure");
        }
        return ChunkSerializer.serialize(saveWorld, chunk);
    }

    @Inject(
            method = "save(Lnet/minecraft/world/chunk/Chunk;)Z",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$recordGuardedChunkSaveResult(Chunk chunk, CallbackInfoReturnable<Boolean> callbackInfo) {
        try {
            boolean saved = callbackInfo.getReturnValueZ();
            if (rsfabric$m3SkippedSaveForPendingWrite) {
                rsfabric$m3SkippedSaveForPendingWrite = false;
                return;
            }
            if (rsfabric$m3PendingMarkerWriteFuture != null
                    && rsfabric$m3PendingMarkerWriteChunk == chunk
                    && M3WorldCommitPersistentState.hasPendingChunkSave(world.getServer(), world, chunk)) {
                rsfabric$m3PendingMarkerVanillaSaveSucceeded &= saved;
                if (!saved) {
                    RuntimeException error = new IllegalStateException(
                            "Vanilla returned a failed result for the queued M3 marker chunk save");
                    rsfabric$recordMarkerWriteFailure(chunk, error);
                    world.getServer().stop(false);
                }
                return;
            }
            // Vanilla converts serializer failures to a false result; record that exact result here.
            boolean guarded = M3GuardedChunkSaveResult.complete(
                    world.getServer(), world, chunk.getPos().toLong(), saved, chunk::setNeedsSaving);
            if (!saved) {
                if (guarded
                        && M3WorldCommitPersistentState.hasLatchedRegionWriteFailure(
                                world.getServer(), world, chunk)) {
                    System.err.printf(
                            "RS_FABRIC_M3_REGION_WRITE_FAILURE_SAVE_RETAINED chunk_x=%d chunk_z=%d "
                                    + "vanilla_save_completed=false dirty=true retry_protected=true%n",
                            chunk.getPos().x,
                            chunk.getPos().z);
                }
                return;
            }
            if (!guarded) {
                return;
            }
            if (M3WorldCommitPersistentState.hasLatchedRegionWriteFailure(world.getServer(), world, chunk)) {
                System.err.printf(
                        "RS_FABRIC_M3_REGION_WRITE_FAILURE_SAVE_RELEASED chunk_x=%d chunk_z=%d "
                                + "vanilla_save_completed=true durable_receipt=false restart_reconciliation_required=true%n",
                        chunk.getPos().x,
                        chunk.getPos().z);
                return;
            }
            try {
                M3WorldCommitPersistentState.recordSuccessfulChunkSave(world.getServer(), world, chunk);
            } catch (RuntimeException error) {
                System.err.printf(
                        "RS_FABRIC_M3_CHUNK_SAVE_PARTICIPANT_FAILED error=%s%n",
                        error.getClass().getName());
                world.getServer().stop(false);
            }
        } finally {
            M3WorldCommitPersistentState.endTestSerializerChunkUnloadedMapProbe();
        }
    }

    @Inject(
            method = "save(Lnet/minecraft/world/chunk/Chunk;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/world/ThreadedAnvilChunkStorage;setNbt(Lnet/minecraft/util/math/ChunkPos;Lnet/minecraft/nbt/NbtCompound;)V",
                    shift = At.Shift.BEFORE),
            require = 1,
            expect = 1)
    private void rsfabric$armQueuedWriteCrashProbe(Chunk chunk, CallbackInfoReturnable<Boolean> callbackInfo) {
        if (M3WorldCommitPersistentState.hasPendingChunkSave(world.getServer(), world, chunk)) {
            M3RegionWriteFaultProbe.armBeforePendingRegionWrite(world.getServer(), world, chunk);
            M3ChunkSerializerQueuedCrashProbe.armIfEnabled(
                    ((ThreadedAnvilChunkStorage) (Object) this).getWorker(), chunk);
        }
    }

    @Inject(
            method = "method_18843(Lnet/minecraft/server/world/ChunkHolder;Ljava/util/concurrent/CompletableFuture;JLnet/minecraft/world/chunk/Chunk;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$deferUnsafeChunkUnload(
            ChunkHolder holder,
            CompletableFuture<?> savingFuture,
            long chunkPos,
            Chunk chunk,
            CallbackInfo callbackInfo) {
        if (rsfabric$deferredChunkUnloads == null) {
            rsfabric$deferredChunkUnloads = new M3DeferredChunkUnloadQueue<>();
        }
        M3PendingChunkUnload unload = new M3PendingChunkUnload(holder, savingFuture, chunkPos, chunk);
        boolean deferred = rsfabric$deferredChunkUnloads.deferIfProtected(
                chunkPos,
                unload,
                guardedChunkPos -> M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(
                        world.getServer(), world, guardedChunkPos));
        if (deferred) {
            callbackInfo.cancel();
        }
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$retryDeferredChunkUnloadsDuringShutdown(
            java.util.function.BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        if (world.getServer().isSaving()) {
            // Vanilla shutdown drains chunk tickets with storage ticks after the final M3 ACK.
            // An unload deferred during that pass cannot wait for another ACK, so retry the exact
            // guarded save and callback at the same safe boundary while shutdown owns the server.
            M3DeferredChunkUnloadQueue<M3PendingChunkUnload> pending = rsfabric$deferredChunkUnloads;
            int before = pending == null ? 0 : pending.size();
            if (before == 0) {
                return;
            }
            rsfabric$retryDeferredChunkUnloads();
            pending = rsfabric$deferredChunkUnloads;
            int remaining = pending == null ? 0 : pending.size();
            if (remaining < before) {
                System.out.printf(
                        "RS_FABRIC_M3_SHUTDOWN_CHUNK_UNLOADS_COMPLETED dimension=%s count=%d remaining=%d%n",
                        world.getRegistryKey().getValue(),
                        before - remaining,
                        remaining);
            }
        }
    }

    @Invoker("method_18843")
    protected abstract void rsfabric$invokeUnloadCallback(
            ChunkHolder holder, CompletableFuture<?> savingFuture, long chunkPos, Chunk chunk);

    @Invoker("save")
    protected abstract boolean rsfabric$saveChunk(Chunk chunk);

}

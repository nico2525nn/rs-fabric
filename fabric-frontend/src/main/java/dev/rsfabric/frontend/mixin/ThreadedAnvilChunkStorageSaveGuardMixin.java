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
import dev.rsfabric.frontend.M3SaveTimingProbeContext;
import dev.rsfabric.frontend.M3UnsafeWorldSaveGuard;
import dev.rsfabric.frontend.M3WorldCommitPersistentState;
import dev.rsfabric.frontend.M3WorldTimeSaveFence;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ChunkHolder;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.server.world.ThreadedAnvilChunkStorage;
import net.minecraft.world.ChunkSerializer;
import net.minecraft.world.chunk.Chunk;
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
    @Unique
    private static final boolean rsfabric$m3SaveTimingProbeEnabled =
            Boolean.getBoolean("rsfabric.m3.saveTimingProbe");

    @Shadow
    @Final
    ServerWorld world;

    @Unique
    private M3DeferredChunkUnloadQueue<M3PendingChunkUnload> rsfabric$deferredChunkUnloads;

    @Unique
    private long rsfabric$m3ChunkBatchSaveStartedNanos;

    @Unique
    private boolean rsfabric$m3ChunkBatchSaveFlush;

    @Unique
    private M3SaveTimingProbeContext.Correlation rsfabric$m3ChunkBatchSaveCorrelation =
            M3SaveTimingProbeContext.Correlation.NONE;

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
        boolean measureM3Save = rsfabric$m3SaveTimingProbeEnabled;
        M3SaveTimingProbeContext.Correlation correlation = measureM3Save
                ? M3SaveTimingProbeContext.current(world.getServer())
                : M3SaveTimingProbeContext.Correlation.NONE;
        long startedNanos = measureM3Save ? System.nanoTime() : 0;
        boolean saved = false;
        String outcome = "exception";
        try {
            saved = rsfabric$saveChunk(chunk);
            if (saved) {
                // Vanilla's save method only enqueues setNbt on StorageIoWorker and discards
                // its future. This API promises a completed write, so join that worker here.
                ((ThreadedAnvilChunkStorage) (Object) this).completeAll();
                outcome = "completed";
            } else {
                outcome = "not-saved";
            }
            return saved;
        } finally {
            if (measureM3Save) {
                System.err.printf(
                        "RS_FABRIC_M3_EXACT_CHUNK_SAVE_TIMING dimension=%s chunk_x=%d chunk_z=%d "
                                + "saved=%s outcome=%s action_tick_sequence=%d action_operation_sequence=%d "
                                + "elapsed_nanos=%d%n",
                        world.getRegistryKey().getValue(),
                        chunk.getPos().x,
                        chunk.getPos().z,
                        saved,
                        outcome,
                        correlation.actionTickSequence(),
                        correlation.actionOperationSequence(),
                        System.nanoTime() - startedNanos);
            }
        }
    }

    @Inject(
            method = "save(Z)V",
            at = @At("HEAD"),
            require = 1,
            expect = 1)
    private void rsfabric$startM3ChunkBatchSaveTiming(boolean flush, CallbackInfo callbackInfo) {
        if (rsfabric$m3SaveTimingProbeEnabled) {
            rsfabric$m3ChunkBatchSaveStartedNanos = System.nanoTime();
            rsfabric$m3ChunkBatchSaveFlush = flush;
            rsfabric$m3ChunkBatchSaveCorrelation =
                    M3SaveTimingProbeContext.current(world.getServer());
        } else {
            rsfabric$clearM3ChunkBatchSaveTiming();
        }
    }

    @Inject(
            method = "save(Z)V",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$recordM3ChunkBatchSaveDuration(boolean flush, CallbackInfo callbackInfo) {
        long startedNanos = rsfabric$m3ChunkBatchSaveStartedNanos;
        M3SaveTimingProbeContext.Correlation correlation = rsfabric$m3ChunkBatchSaveCorrelation;
        rsfabric$m3ChunkBatchSaveStartedNanos = 0;
        rsfabric$m3ChunkBatchSaveCorrelation = M3SaveTimingProbeContext.Correlation.NONE;
        if (startedNanos <= 0) {
            rsfabric$m3ChunkBatchSaveFlush = false;
            return;
        }
        System.err.printf(
                "RS_FABRIC_M3_CHUNK_BATCH_SAVE_TIMING dimension=%s flush=%s action_tick_sequence=%d "
                        + "action_operation_sequence=%d elapsed_nanos=%d%n",
                world.getRegistryKey().getValue(),
                rsfabric$m3ChunkBatchSaveFlush,
                correlation.actionTickSequence(),
                correlation.actionOperationSequence(),
                System.nanoTime() - startedNanos);
        rsfabric$m3ChunkBatchSaveFlush = false;
    }

    @Redirect(
            method = "save(Z)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/world/ThreadedAnvilChunkStorage;completeAll()V"),
            require = 1,
            expect = 1)
    private void rsfabric$measureM3ChunkWorkerCompletionOnBatchSave(ThreadedAnvilChunkStorage storage) {
        if (!rsfabric$m3SaveTimingProbeEnabled) {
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
            System.err.printf(
                    "RS_FABRIC_M3_CHUNK_WORKER_COMPLETE_ALL_TIMING dimension=%s flush=%s "
                            + "outcome=%s action_tick_sequence=%d action_operation_sequence=%d elapsed_nanos=%d%n",
                    world.getRegistryKey().getValue(),
                    rsfabric$m3ChunkBatchSaveFlush,
                    outcome,
                    rsfabric$m3ChunkBatchSaveCorrelation.actionTickSequence(),
                    rsfabric$m3ChunkBatchSaveCorrelation.actionOperationSequence(),
                    System.nanoTime() - startedNanos);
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
            rsfabric$clearM3ChunkBatchSaveTiming();
            callbackInfo.cancel();
            return;
        }
        if (M3WorldTimeSaveFence.shouldSkipQuarantinedChunkBatchSave(
                world.getServer(), flush, world.getRegistryKey().getValue().toString())) {
            rsfabric$clearM3ChunkBatchSaveTiming();
            callbackInfo.cancel();
        }
    }

    @Unique
    private void rsfabric$clearM3ChunkBatchSaveTiming() {
        rsfabric$m3ChunkBatchSaveStartedNanos = 0;
        rsfabric$m3ChunkBatchSaveFlush = false;
        rsfabric$m3ChunkBatchSaveCorrelation = M3SaveTimingProbeContext.Correlation.NONE;
    }

    @Inject(
            method = "save(Lnet/minecraft/world/chunk/Chunk;)Z",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$blockUnsafeChunkSerialization(Chunk chunk, CallbackInfoReturnable<Boolean> callbackInfo) {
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
    private void rsfabric$waitForM3MarkerRegionWrite(Chunk chunk, CallbackInfoReturnable<Boolean> callbackInfo) {
        MinecraftServer server = world.getServer();
        if (!M3WorldCommitPersistentState.hasPendingChunkSave(server, world, chunk)) {
            return;
        }
        // VersionedChunkStorage.setNbt discards StorageIoWorker's future. Vanilla's completeAll
        // joins that worker; do it for the guarded marker before advancing its durable receipt.
        try {
            ((ThreadedAnvilChunkStorage) (Object) this).completeAll();
        } catch (RuntimeException error) {
            try {
                M3WorldCommitPersistentState.recordRegionWriteFailure(server, world, chunk, error);
            } catch (RuntimeException latchError) {
                error.addSuppressed(latchError);
            }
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
                                    + String.valueOf(error.getCause().getMessage())
                                            .replace('\n', ' ')
                                            .replace('\r', ' '));
            server.stop(false);
            try {
                // setNbt discards its worker future. Re-serialize and enqueue a fresh write so a
                // transient worker failure gets an actual second write during server shutdown,
                // where another normal tick (and its deferred-unload retry) will not run.
                ((ThreadedAnvilChunkStorage) (Object) this).setNbt(
                        chunk.getPos(), ChunkSerializer.serialize(world, chunk));
                ((ThreadedAnvilChunkStorage) (Object) this).completeAll();
                System.err.printf(
                        "RS_FABRIC_M3_REGION_WRITE_WORKER_RETRY_COMPLETED chunk_x=%d chunk_z=%d "
                                + "attempt=1 reserialized=true durable_receipt=false%n",
                        chunk.getPos().x,
                        chunk.getPos().z);
            } catch (RuntimeException retryError) {
                error.addSuppressed(retryError);
                System.err.printf(
                        "RS_FABRIC_M3_REGION_WRITE_WORKER_RETRY_FAILED chunk_x=%d chunk_z=%d "
                                + "attempt=1 save_result=failed wal_reconciliation_required=true%n",
                        chunk.getPos().x,
                        chunk.getPos().z);
                throw error;
            }
        }
        try {
            M3WorldCommitPersistentState.forceCompletedRegionWrite(server, world, chunk);
        } catch (RuntimeException error) {
            try {
                M3WorldCommitPersistentState.recordRegionWriteFailure(server, world, chunk, error);
            } catch (RuntimeException latchError) {
                error.addSuppressed(latchError);
            }
            System.err.printf(
                    "RS_FABRIC_M3_REGION_WRITE_FORCE_FAILED chunk_x=%d chunk_z=%d error=%s message=%s cause=%s%n",
                    chunk.getPos().x,
                    chunk.getPos().z,
                    error.getClass().getName(),
                    error.getMessage(),
                    error.getCause());
            server.stop(false);
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_COMPLETED chunk_x=%d chunk_z=%d "
                        + "region_file_force=true region_directory_force=true%n",
                chunk.getPos().x,
                chunk.getPos().z);
        M3ChunkSerializerRegionWriteCrashProbe.haltAfterCompletedWrite(server, world, chunk);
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

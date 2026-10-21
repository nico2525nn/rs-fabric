package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3ChunkSerializerFailureProbe;
import dev.rsfabric.frontend.M3DeferredChunkUnloadStorage;
import dev.rsfabric.frontend.M3DeferredChunkUnloadQueue;
import dev.rsfabric.frontend.M3GuardedChunkSaveResult;
import dev.rsfabric.frontend.M3GuardedChunkUnloadRetry;
import dev.rsfabric.frontend.M3PendingChunkUnload;
import dev.rsfabric.frontend.M3UnsafeWorldSaveGuard;
import net.minecraft.nbt.NbtCompound;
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
    @Shadow
    @Final
    ServerWorld world;

    @Unique
    private M3DeferredChunkUnloadQueue<M3PendingChunkUnload> rsfabric$deferredChunkUnloads;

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

    @Inject(
            method = "save(Lnet/minecraft/world/chunk/Chunk;)Z",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$blockUnsafeChunkSerialization(Chunk chunk, CallbackInfoReturnable<Boolean> callbackInfo) {
        long chunkPos = chunk.getPos().toLong();
        M3GuardedChunkSaveResult.prepare(world.getServer(), world, chunkPos, chunk::setNeedsSaving);
        if (M3UnsafeWorldSaveGuard.shouldDeferChunkSaveRetryForCurrentPass(
                world.getServer(), world, chunkPos)) {
            callbackInfo.setReturnValue(false);
            return;
        }
        if (!M3UnsafeWorldSaveGuard.shouldSkipChunkSave(world.getServer(), world, chunkPos)) {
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
        boolean saved = callbackInfo.getReturnValueZ();
        // Vanilla converts serializer failures to a false result; record that exact result here.
        M3GuardedChunkSaveResult.complete(
                world.getServer(), world, chunk.getPos().toLong(), saved, chunk::setNeedsSaving);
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

    @Invoker("method_18843")
    protected abstract void rsfabric$invokeUnloadCallback(
            ChunkHolder holder, CompletableFuture<?> savingFuture, long chunkPos, Chunk chunk);

    @Invoker("save")
    protected abstract boolean rsfabric$saveChunk(Chunk chunk);

}

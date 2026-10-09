package dev.rsfabric.frontend.mixin;

import java.util.concurrent.atomic.AtomicBoolean;

import dev.rsfabric.frontend.lifecycle.Phase8SaveFailureReporter;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.server.world.ThreadedAnvilChunkStorage;
import net.minecraft.world.ChunkSerializer;
import net.minecraft.world.chunk.Chunk;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ThreadedAnvilChunkStorage.class)
public abstract class ThreadedAnvilChunkStorageSaveProbeMixin {
    private static final AtomicBoolean RS_FABRIC$INJECTED_CHUNK_FAILURE = new AtomicBoolean();

    @Redirect(
            method = "save(Lnet/minecraft/world/chunk/Chunk;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/ChunkSerializer;serialize(Lnet/minecraft/server/world/ServerWorld;Lnet/minecraft/world/chunk/Chunk;)Lnet/minecraft/nbt/NbtCompound;"))
    private NbtCompound rsfabric$injectChunkSaveFailureOnce(ServerWorld world, Chunk chunk) {
        if (Boolean.getBoolean("rsfabric.phase8.injectChunkSaveFailure")
                && chunk.getPos().x == 0
                && chunk.getPos().z == 0
                && RS_FABRIC$INJECTED_CHUNK_FAILURE.compareAndSet(false, true)) {
            System.err.println("RS_FABRIC_PHASE8_CHUNK_SAVE_FAILURE_INJECTED");
            throw new IllegalStateException("Phase 8 injected chunk serialization failure");
        }
        return ChunkSerializer.serialize(world, chunk);
    }

    @Redirect(
            method = "save(Lnet/minecraft/world/chunk/Chunk;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;error(Ljava/lang/String;[Ljava/lang/Object;)V",
                    remap = false))
    private void rsfabric$reportCaughtChunkSaveFailure(Logger logger, String message, Object[] arguments) {
        if ("Failed to save chunk {},{}".equals(message)) {
            Phase8SaveFailureReporter.report("ThreadedAnvilChunkStorage: " + message);
        }
        logger.error(message, arguments);
    }
}

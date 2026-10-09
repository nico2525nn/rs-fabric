package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.lifecycle.Phase8SaveFailureReporter;
import net.minecraft.world.storage.StorageIoWorker;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(StorageIoWorker.class)
public abstract class StorageIoWorkerSaveFailureMixin {
    @Redirect(
            method = "write(Lnet/minecraft/util/math/ChunkPos;Lnet/minecraft/world/storage/StorageIoWorker$Result;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V",
                    remap = false))
    private void rsfabric$reportFailedChunkWrite(
            Logger logger, String message, Object chunkPosition, Object failure) {
        if ("Failed to store chunk {}".equals(message)) {
            Phase8SaveFailureReporter.report("StorageIoWorker: " + message + " " + chunkPosition + " " + failure);
        }
        logger.error(message, chunkPosition, failure);
    }

    @Redirect(
            method = "method_27946()Lcom/mojang/datafixers/util/Either;",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Throwable;)V",
                    remap = false))
    private void rsfabric$reportFailedChunkSynchronization(
            Logger logger, String message, Throwable failure) {
        if ("Failed to synchronize chunks".equals(message)) {
            Phase8SaveFailureReporter.report("StorageIoWorker: " + message + " " + failure);
        }
        logger.warn(message, failure);
    }

    @Redirect(
            method = "close()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Throwable;)V",
                    remap = false))
    private void rsfabric$reportStorageCloseFailure(Logger logger, String message, Throwable failure) {
        if ("Failed to close storage".equals(message)) {
            Phase8SaveFailureReporter.report("StorageIoWorker: " + message + " " + failure);
        }
        logger.error(message, failure);
    }
}

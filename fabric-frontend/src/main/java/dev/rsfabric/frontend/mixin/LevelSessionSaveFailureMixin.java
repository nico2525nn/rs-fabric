package dev.rsfabric.frontend.mixin;

import java.io.File;

import dev.rsfabric.frontend.lifecycle.Phase8SaveFailureReporter;
import net.minecraft.world.level.storage.LevelStorage;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(LevelStorage.Session.class)
public abstract class LevelSessionSaveFailureMixin {
    @Redirect(
            method = "backupLevelDataFile(Lnet/minecraft/registry/DynamicRegistryManager;Lnet/minecraft/world/SaveProperties;Lnet/minecraft/nbt/NbtCompound;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/util/Util;backupAndReplace(Ljava/io/File;Ljava/io/File;Ljava/io/File;)V"))
    private void rsfabric$injectLevelMetadataSaveFailure(File levelData, File temporary, File old)
            throws java.io.IOException {
        if (Boolean.getBoolean("rsfabric.phase8.injectLevelSaveFailure")) {
            System.err.println("RS_FABRIC_PHASE8_LEVEL_DATA_SAVE_FAILURE_INJECTED");
            throw new java.io.IOException("Phase 8 injected level.dat replacement failure");
        }
        net.minecraft.util.Util.backupAndReplace(levelData, temporary, old);
    }

    @Redirect(
            method = "backupLevelDataFile(Lnet/minecraft/registry/DynamicRegistryManager;Lnet/minecraft/world/SaveProperties;Lnet/minecraft/nbt/NbtCompound;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V",
                    remap = false))
    private void rsfabric$reportLevelMetadataSaveFailure(
            Logger logger, String message, Object levelDirectory, Object failure) {
        if ("Failed to save level {}".equals(message)) {
            Phase8SaveFailureReporter.report("LevelStorage.Session: " + message);
        }
        logger.error(message, levelDirectory, failure);
    }
}

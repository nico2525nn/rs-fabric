package dev.rsfabric.frontend.mixin;

import java.io.IOException;

import dev.rsfabric.frontend.lifecycle.Phase8SaveFailureReporter;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(net.minecraft.world.WorldSaveHandler.class)
public abstract class WorldSaveHandlerFailureMixin {
    @Redirect(
            method = "savePlayerData(Lnet/minecraft/entity/player/PlayerEntity;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/nbt/NbtIo;writeCompressed(Lnet/minecraft/nbt/NbtCompound;Ljava/io/File;)V"))
    private void rsfabric$injectPlayerDataSaveFailure(NbtCompound playerData, java.io.File temporary)
            throws IOException {
        if (Boolean.getBoolean("rsfabric.phase8.injectPlayerDataSaveFailure")) {
            System.err.println("RS_FABRIC_PHASE8_PLAYER_DATA_SAVE_FAILURE_INJECTED");
            throw new IOException("Phase 8 injected player-data write failure");
        }
        NbtIo.writeCompressed(playerData, temporary);
    }

    @Redirect(
            method = "savePlayerData(Lnet/minecraft/entity/player/PlayerEntity;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Object;)V",
                    remap = false))
    private void rsfabric$reportPlayerDataSaveFailure(Logger logger, String message, Object playerName) {
        if ("Failed to save player data for {}".equals(message)) {
            Phase8SaveFailureReporter.report("WorldSaveHandler: " + message);
        }
        logger.warn(message, playerName);
    }
}

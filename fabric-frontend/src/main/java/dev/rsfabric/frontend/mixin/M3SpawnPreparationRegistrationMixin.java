package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3PlayerSessionBridge;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.WorldGenerationProgressListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Registers the M3 tracked-cell state before spawn preparation. Spawn preparation is the first worldgen
 * that can write into loaded chunks from worker threads, so registration must precede it.
 */
@Mixin(MinecraftServer.class)
public abstract class M3SpawnPreparationRegistrationMixin {
    @Inject(
            method = "prepareStartRegion(Lnet/minecraft/server/WorldGenerationProgressListener;)V",
            at = @At("HEAD"),
            require = 1,
            expect = 1)
    private void rsfabric$registerBeforeSpawnPreparation(
            WorldGenerationProgressListener progressListener, CallbackInfo callbackInfo) {
        M3PlayerSessionBridge.registerWorldCellStateBeforeSpawnPreparation((MinecraftServer) (Object) this);
    }
}

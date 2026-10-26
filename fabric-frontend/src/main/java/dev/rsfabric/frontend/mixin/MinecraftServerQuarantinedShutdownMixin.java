package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3WorldCommitPersistentState;
import dev.rsfabric.frontend.M3WorldTimeSaveFence;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Predicate;
import java.util.stream.Stream;

/** Lets a quarantined server close without waiting for chunk writes that the save fence rejects. */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerQuarantinedShutdownMixin {
    @Inject(
            method = "shutdown()V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$finishRejectedStartupWithoutSavingUnloadedWorld(CallbackInfo callbackInfo) {
        if (M3WorldCommitPersistentState.finishRejectedStartupShutdown((MinecraftServer) (Object) this)) {
            System.err.println(
                    "RS_FABRIC_M3_STARTUP_REJECTED_SHUTDOWN worlds_unloaded=true world_saves_skipped=true");
            callbackInfo.cancel();
        }
    }

    @Redirect(
            method = "shutdown()V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/stream/Stream;anyMatch(Ljava/util/function/Predicate;)Z"),
            require = 1,
            expect = 1)
    private boolean rsfabric$skipQuarantinedChunkDrain(
            Stream<ServerWorld> worlds, Predicate<? super ServerWorld> shouldDelayShutdown) {
        return M3WorldTimeSaveFence.shouldDelayShutdownForPendingChunks(
                (MinecraftServer) (Object) this,
                () -> worlds.anyMatch(shouldDelayShutdown));
    }
}

package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3WorldTimeSaveFence;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.function.Predicate;
import java.util.stream.Stream;

/** Lets a quarantined server close without waiting for chunk writes that the save fence rejects. */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerQuarantinedShutdownMixin {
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

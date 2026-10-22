package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3TickTransactionApplier;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.level.ServerWorldProperties;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Replaces only the Rust-assigned Overworld time transition in pinned Minecraft 1.20.1. */
@Mixin(ServerWorld.class)
public abstract class ServerWorldTimeAuthorityMixin {
    @Shadow
    @Final
    private ServerWorldProperties worldProperties;

    @Shadow
    @Final
    private boolean shouldTickTime;

    @Inject(method = "tickTime()V", at = @At("HEAD"), cancellable = true, require = 1, expect = 1)
    private void rsfabric$applyRustOwnedWorldTime(CallbackInfo callbackInfo) {
        ServerWorld world = (ServerWorld) (Object) this;
        M3TickTransactionApplier.WorldTimeAction action = M3TickTransactionApplier.applyRustWorldTime(
                world, worldProperties, shouldTickTime);
        if (action == M3TickTransactionApplier.WorldTimeAction.JAVA) {
            return;
        }
        callbackInfo.cancel();
        if (action == M3TickTransactionApplier.WorldTimeAction.REJECTED) {
            if (world.getServer() != null) {
                world.getServer().stop(false);
            }
        }
    }
}

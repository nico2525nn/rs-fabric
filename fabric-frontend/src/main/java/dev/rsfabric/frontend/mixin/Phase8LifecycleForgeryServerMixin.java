package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.lifecycle.Phase8BridgeForgeryProbe;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
public abstract class Phase8LifecycleForgeryServerMixin {
    @Inject(method = "runServer", at = @At("HEAD"))
    private void rsfabric$probeForgedRunServerLifecycle(CallbackInfo callbackInfo) {
        Phase8BridgeForgeryProbe.probeRunServer(this);
    }

    @Inject(method = "shutdown()V", at = @At("HEAD"))
    private void rsfabric$probeForgedEarlyShutdownLifecycle(CallbackInfo callbackInfo) {
        Phase8BridgeForgeryProbe.probeShutdown(this);
    }
}

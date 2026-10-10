package dev.rsfabric.phase8.mixin;

import dev.rsfabric.phase8.Phase8MixinProbeSupport;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Attacks the exact post-authorization, pre-Fabric-event setup boundary. */
@Mixin(value = MinecraftServer.class, priority = 950)
public abstract class Phase8LifecycleForgeryMixin {
    @Inject(
            method = "runServer",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;createMetadata()Lnet/minecraft/server/ServerMetadata;",
                    ordinal = 0))
    private void evil$fabric_lifecycle_events_v1$afterSetupServer(CallbackInfo callbackInfo) {
        Phase8MixinProbeSupport.probeForgedLifecycle((MinecraftServer) (Object) this);
    }
}

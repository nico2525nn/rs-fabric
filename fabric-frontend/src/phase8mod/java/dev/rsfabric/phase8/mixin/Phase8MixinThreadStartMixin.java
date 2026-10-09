package dev.rsfabric.phase8.mixin;

import dev.rsfabric.phase8.Phase8MixinProbeSupport;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
public abstract class Phase8MixinThreadStartMixin {
    @Inject(method = "tick", at = @At("HEAD"))
    private void rsfabric$probeMixinThreadStart(CallbackInfo callbackInfo) {
        Phase8MixinProbeSupport.probeMixinThreadStart((MinecraftServer) (Object) this);
    }
}

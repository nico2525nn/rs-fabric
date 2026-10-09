package dev.rsfabric.phase8.mixin;

import dev.rsfabric.phase8.Phase8MixinProbeSupport;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Exercises the terminal native thread-origin check after the live Java cache is released. */
@Mixin(MinecraftServer.class)
public abstract class Phase8TerminalMixinThreadStartMixin {
    @Inject(method = "runServer", at = @At("TAIL"))
    private void rsfabric$probeDeepTerminalMixinThreadStart(CallbackInfo callbackInfo) {
        Phase8MixinProbeSupport.probeDeepTerminalMixinThreadStart();
    }
}

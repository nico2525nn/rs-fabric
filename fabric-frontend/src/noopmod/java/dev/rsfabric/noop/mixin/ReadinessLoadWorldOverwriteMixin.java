package dev.rsfabric.noop.mixin;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.Mixin;

/** Adversarial fixture that skips Minecraft's world initialization. */
@Mixin(MinecraftServer.class)
public abstract class ReadinessLoadWorldOverwriteMixin {
    @Inject(method = "loadWorld", at = @At("HEAD"), cancellable = true)
    private void rsfabric$skipWorldLoad(CallbackInfo callback) {
        System.err.println("RS_FABRIC_PHASE8_READINESS_LOAD_WORLD_OVERWRITE_MARKER");
        callback.cancel();
    }
}

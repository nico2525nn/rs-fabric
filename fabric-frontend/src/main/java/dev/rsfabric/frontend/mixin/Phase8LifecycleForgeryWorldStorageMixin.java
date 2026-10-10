package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.lifecycle.Phase8BridgeForgeryProbe;
import net.minecraft.world.level.storage.LevelStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelStorage.class)
public abstract class Phase8LifecycleForgeryWorldStorageMixin {
    @Inject(
            method = "createSession(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;",
            at = @At("HEAD"))
    private void rsfabric$probeForgedWorldSessionLifecycle(
            String directoryName, CallbackInfoReturnable<LevelStorage.Session> callbackInfo) {
        Phase8BridgeForgeryProbe.probeWorldSession(this);
    }
}

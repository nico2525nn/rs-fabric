package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3PlayerSessionBridge;
import net.minecraft.util.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Records player-break event interest before any Rust-authorized action can begin. */
@Mixin(targets = "net.fabricmc.fabric.impl.base.event.ArrayBackedEvent")
public abstract class M3PlayerBreakCallbackInterestMixin {
    @Inject(method = "register(Ljava/lang/Object;)V", at = @At("TAIL"), require = 1, remap = false)
    private void rsfabric$afterDefaultPhaseRegistration(Object listener, CallbackInfo callbackInfo) {
        M3PlayerSessionBridge.notePlayerBlockBreakCallbackRegistration(this);
    }

    @Inject(
            method = "register(Lnet/minecraft/util/Identifier;Ljava/lang/Object;)V",
            at = @At("HEAD"),
            require = 1)
    private void rsfabric$beforeNamedPhaseRegistration(
            Identifier phaseIdentifier, Object listener, CallbackInfo callbackInfo) {
        if (M3PlayerSessionBridge.repeatProfileForbidsBlockBreakCallbackRegistration(this)) {
            M3PlayerSessionBridge.noteRepeatBlockBreakCallbackRegistrationRejected(this, phaseIdentifier);
            callbackInfo.cancel();
        }
    }

    @Inject(
            method = "register(Lnet/minecraft/util/Identifier;Ljava/lang/Object;)V",
            at = @At("TAIL"),
            require = 1)
    private void rsfabric$afterNamedPhaseRegistration(
            Identifier phaseIdentifier, Object listener, CallbackInfo callbackInfo) {
        M3PlayerSessionBridge.notePlayerBlockBreakCallbackRegistration(this);
    }
}

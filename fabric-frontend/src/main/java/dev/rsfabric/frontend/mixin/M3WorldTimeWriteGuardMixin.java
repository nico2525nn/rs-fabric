package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3TickTransactionApplier;
import net.minecraft.world.level.LevelProperties;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Rejects Java writes to the LevelProperties time fields while Rust owns that exact time domain. */
@Mixin(LevelProperties.class)
public abstract class M3WorldTimeWriteGuardMixin {
    @Inject(method = "setTime(J)V", at = @At("HEAD"), cancellable = true, require = 1, expect = 1)
    private void rsfabric$guardRustOwnedGameTime(long value, CallbackInfo callbackInfo) {
        if (!M3TickTransactionApplier.authorizeWorldTimeWrite(
                this, M3TickTransactionApplier.WorldTimeField.GAME_TIME, value)) {
            callbackInfo.cancel();
        }
    }

    @Inject(method = "setTimeOfDay(J)V", at = @At("HEAD"), cancellable = true, require = 1, expect = 1)
    private void rsfabric$guardRustOwnedDayTime(long value, CallbackInfo callbackInfo) {
        if (!M3TickTransactionApplier.authorizeWorldTimeWrite(
                this, M3TickTransactionApplier.WorldTimeField.DAY_TIME, value)) {
            callbackInfo.cancel();
        }
    }

    @Inject(method = "setTime(J)V", at = @At("RETURN"), require = 1, expect = 1)
    private void rsfabric$completeRustOwnedGameTimeCallback(long value, CallbackInfo callbackInfo) {
        M3TickTransactionApplier.completeWorldTimeCallbackWrite(
                this, M3TickTransactionApplier.WorldTimeField.GAME_TIME, value);
    }

    @Inject(method = "setTimeOfDay(J)V", at = @At("RETURN"), require = 1, expect = 1)
    private void rsfabric$completeRustOwnedDayTimeCallback(long value, CallbackInfo callbackInfo) {
        M3TickTransactionApplier.completeWorldTimeCallbackWrite(
                this, M3TickTransactionApplier.WorldTimeField.DAY_TIME, value);
    }
}

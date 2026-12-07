package dev.rsfabric.m3ticktrace.mixin;

import dev.rsfabric.m3ticktrace.M3TickTrace;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/** Records the tick counter at the start of each server tick and the acknowledged counter at its end. */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerTickTraceMixin {
    @Shadow
    private int ticks;

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At("HEAD"),
            require = 1)
    private void rsfabric$recordTickHead(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        M3TickTrace.tickHead(ticks);
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At("RETURN"),
            require = 1)
    private void rsfabric$recordTickReturn(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        M3TickTrace.tickReturn((MinecraftServer) (Object) this, ticks);
    }
}

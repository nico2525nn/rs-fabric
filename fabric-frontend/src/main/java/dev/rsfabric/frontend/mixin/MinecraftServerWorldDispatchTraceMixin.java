package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3TickTransactionApplier;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/** Traces the opt-in pinned MinecraftServer.tickWorlds iterator and its complete return boundary. */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerWorldDispatchTraceMixin {
    @Inject(
            method = "tickWorlds(Ljava/util/function/BooleanSupplier;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/lang/Iterable;iterator()Ljava/util/Iterator;",
                    ordinal = 0,
                    shift = At.Shift.BEFORE),
            require = 1,
            expect = 1,
            cancellable = true)
    private void rsfabric$beginWorldDispatch(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        if (M3TickTransactionApplier.beginWorldDispatch(server)) {
            return;
        }
        System.err.println("RS_FABRIC_M3_WORLD_DISPATCH_STOPPED boundary=begin");
        server.stop(false);
        callbackInfo.cancel();
    }

    @Inject(
            method = "tickWorlds(Ljava/util/function/BooleanSupplier;)V",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$completeWorldDispatch(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        if (M3TickTransactionApplier.completeWorldDispatch(server)) {
            return;
        }
        System.err.println("RS_FABRIC_M3_WORLD_DISPATCH_STOPPED boundary=complete");
        server.stop(false);
    }
}

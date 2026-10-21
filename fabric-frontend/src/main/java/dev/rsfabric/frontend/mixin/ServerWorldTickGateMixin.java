package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3TickTransactionApplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/** Applies the opt-in M3 transaction after START_SERVER_TICK at the live world-tick boundary. */
@Mixin(ServerWorld.class)
public abstract class ServerWorldTickGateMixin {
    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$applyM3TransactionAtWorldTick(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        ServerWorld world = (ServerWorld) (Object) this;
        if (M3TickTransactionApplier.applyAtWorldTick(world)) {
            return;
        }
        MinecraftServer server = world.getServer();
        System.err.printf(
                "RS_FABRIC_M3_TICK_STOPPED reason=world-phase-rejected dimension=%s%n",
                world.getRegistryKey().getValue());
        if (server != null) {
            server.stop(false);
        }
        callbackInfo.cancel();
    }
}

package dev.rsfabric.noop.mixin;

import java.util.function.BooleanSupplier;

import net.minecraft.server.MinecraftServer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
abstract class Phase8BenignTickMixin {
    @Unique private boolean rsfabric$phase8BenignTickObserved;
    @Unique private boolean rsfabric$localBootstrapPositiveProbeCompleted;

    @Inject(method = "tick", at = @At("HEAD"))
    private void rsfabric$phase8BenignTick(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        if (rsfabric$phase8BenignTickObserved) return;
        rsfabric$phase8BenignTickObserved = true;
        System.out.println("RS_FABRIC_PHASE8_BENIGN_TICK_MIXIN_APPLIED");
        if (!Boolean.getBoolean("rsfabric.test.nettyLocalBootstrapPositiveProbe")) return;
        if (rsfabric$localBootstrapPositiveProbeCompleted) return;
        rsfabric$localBootstrapPositiveProbeCompleted = true;
        MinecraftServer server = (MinecraftServer) (Object) this;
        server.getNetworkIo().bindLocal();
        System.err.println("RS_FABRIC_PHASE8_NETTY_LOCAL_SERVER_BOOTSTRAP_OK");
    }
}

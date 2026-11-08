package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3RegionWriteFaultProbe;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Arms a test-only exact region write delay at the start of normal Minecraft shutdown. */
@Mixin(MinecraftServer.class)
public abstract class M3ShutdownRegionWriteDelayProbeMixin {
    @Inject(method = "shutdown()V", at = @At("HEAD"), require = 1, expect = 1)
    private void rsfabric$armShutdownRegionWriteDelayProbe(CallbackInfo callbackInfo) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        System.out.println("RS_FABRIC_M3_SHUTDOWN_REGION_WRITE_PROBE_BEGIN");
        try {
            M3RegionWriteFaultProbe.armBeforeShutdownCommittedRegionWrite(server);
        } catch (RuntimeException failure) {
            System.err.printf(
                    "RS_FABRIC_M3_SHUTDOWN_REGION_WRITE_PROBE_REJECTED error=%s%n",
                    failure.getClass().getName());
        }
    }

    @Inject(method = "shutdown()V", at = @At("RETURN"), require = 1, expect = 1)
    private void rsfabric$completeShutdownRegionWriteDelayProbe(CallbackInfo callbackInfo) {
        System.out.println("RS_FABRIC_M3_SHUTDOWN_REGION_WRITE_PROBE_COMPLETE");
    }
}

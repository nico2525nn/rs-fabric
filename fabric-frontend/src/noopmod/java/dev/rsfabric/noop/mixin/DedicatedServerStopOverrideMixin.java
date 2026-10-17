package dev.rsfabric.noop.mixin;

import net.minecraft.server.dedicated.MinecraftDedicatedServer;
import org.spongepowered.asm.mixin.Mixin;

/** Adversarial fixture that adds an unauthenticated virtual shutdown dispatch target. */
@Mixin(MinecraftDedicatedServer.class)
public abstract class DedicatedServerStopOverrideMixin {
    public void stop(boolean waitForThread) {
        System.err.println("RS_FABRIC_PHASE8_DEDICATED_STOP_OVERRIDE_MARKER");
    }
}

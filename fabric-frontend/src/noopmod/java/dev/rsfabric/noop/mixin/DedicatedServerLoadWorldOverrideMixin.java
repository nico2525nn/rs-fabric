package dev.rsfabric.noop.mixin;

import net.minecraft.server.dedicated.MinecraftDedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Adversarial fixture that adds a virtual world-load override to the concrete server class. */
@Mixin(MinecraftDedicatedServer.class)
public abstract class DedicatedServerLoadWorldOverrideMixin {
    @Unique
    protected void loadWorld() {
        System.err.println("RS_FABRIC_PHASE8_DEDICATED_LOAD_WORLD_OVERRIDE_MARKER");
    }
}

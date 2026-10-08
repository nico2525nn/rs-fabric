package dev.rsfabric.frontend.mixin;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(MinecraftServer.class)
public abstract class MinecraftServerProbeMixin {
    @Unique
    private static final String rsfabric$phase2MixinMarker = "rs-fabric-phase2-post-mixin-v1";

    @Unique
    private long rsfabric$phase4RustTick;
}

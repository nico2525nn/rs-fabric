package dev.rsfabric.m3ticktrace.mixin;

import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.level.ServerWorldProperties;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reads the exact properties object used by the ServerWorld, for the trace's world-time samples. */
@Mixin(ServerWorld.class)
public interface ServerWorldPropertiesAccessor {
    @Accessor("worldProperties")
    ServerWorldProperties rsfabric$getWorldProperties();
}

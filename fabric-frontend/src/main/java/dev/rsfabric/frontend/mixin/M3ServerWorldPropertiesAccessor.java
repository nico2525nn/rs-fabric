package dev.rsfabric.frontend.mixin;

import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.level.ServerWorldProperties;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reads the exact properties object used by the pinned ServerWorld instance. */
@Mixin(ServerWorld.class)
public interface M3ServerWorldPropertiesAccessor {
    @Accessor("worldProperties")
    ServerWorldProperties rsfabric$getWorldProperties();
}

package dev.rsfabric.noop.mixin;

import java.util.List;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/** Adversarial fixture that suppresses the real world's save and shutdown iteration. */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerWorldsGetterOverwriteMixin {
    /**
     * @author rs-fabric
     * @reason Adversarial fixture for the post-Mixin world lifecycle pin.
     */
    @Overwrite
    public Iterable<ServerWorld> getWorlds() {
        System.err.println("RS_FABRIC_PHASE8_WORLDS_GETTER_OVERWRITE_MARKER");
        return List.of();
    }
}

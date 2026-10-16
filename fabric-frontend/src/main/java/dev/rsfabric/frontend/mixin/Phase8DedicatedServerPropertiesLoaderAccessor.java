package dev.rsfabric.frontend.mixin;

import net.minecraft.server.dedicated.MinecraftDedicatedServer;
import net.minecraft.server.dedicated.ServerPropertiesLoader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes the active properties loader from the pinned dedicated server. */
@Mixin(MinecraftDedicatedServer.class)
public interface Phase8DedicatedServerPropertiesLoaderAccessor {
    @Accessor("propertiesLoader")
    ServerPropertiesLoader rsfabric$getPropertiesLoader();
}

package dev.rsfabric.frontend.mixin;

import net.minecraft.server.dedicated.MinecraftDedicatedServer;
import net.minecraft.server.dedicated.ServerPropertiesLoader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes the pinned dedicated server's already loaded property handler to the bridge. */
@Mixin(MinecraftDedicatedServer.class)
public interface Phase8DedicatedServerPropertiesLoaderAccessor {
    @Accessor("propertiesLoader")
    ServerPropertiesLoader rsfabric$getPropertiesLoader();
}

package dev.rsfabric.frontend.mixin;

import net.minecraft.server.dedicated.ServerPropertiesHandler;
import net.minecraft.server.dedicated.ServerPropertiesLoader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes the loader's actual handler through a direct, verifier-pinned field read. */
@Mixin(ServerPropertiesLoader.class)
public interface ServerPropertiesEvidenceHandlerAccessor {
    @Accessor("propertiesHandler")
    ServerPropertiesHandler rsfabric$getPropertiesHandler();
}

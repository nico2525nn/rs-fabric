package dev.rsfabric.frontend.mixin;

import java.util.Properties;
import net.minecraft.server.dedicated.AbstractPropertiesHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes the actual Properties map consumed by the dedicated-server handler. */
@Mixin(AbstractPropertiesHandler.class)
public interface ServerPropertiesEvidenceMapAccessor {
    @Accessor("properties")
    Properties rsfabric$getProperties();
}

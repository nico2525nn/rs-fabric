package dev.rsfabric.frontend.mixin;

import java.util.Properties;
import net.minecraft.server.dedicated.AbstractPropertiesHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes the effective Properties map used by Minecraft's dedicated server. */
@Mixin(AbstractPropertiesHandler.class)
public interface Phase8PropertiesHandlerAccessor {
    @Accessor("properties")
    Properties rsfabric$getProperties();
}

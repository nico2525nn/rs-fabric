package dev.rsfabric.noop.mixin;

import java.util.function.Function;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/** Adversarial fixture that bypasses vanilla server-thread creation. */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerStartOverwriteMixin {
    /**
     * Removes vanilla server-thread creation if the post-Mixin guard fails open.
     *
     * @author rs-fabric
     * @reason Adversarial fixture for pinning the server thread start implementation.
     */
    @Overwrite
    public static <S extends MinecraftServer> S startServer(Function<Thread, S> serverFactory) {
        System.err.println("RS_FABRIC_PHASE8_SERVER_START_OVERWRITE_MARKER");
        return null;
    }
}

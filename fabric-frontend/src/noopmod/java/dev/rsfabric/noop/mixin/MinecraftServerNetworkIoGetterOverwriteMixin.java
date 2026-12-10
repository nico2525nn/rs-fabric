package dev.rsfabric.noop.mixin;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerNetworkIo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/** Adversarial fixture that redirects Minecraft's pinned network authority getter. */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerNetworkIoGetterOverwriteMixin {
    /**
     * @author rs-fabric
     * @reason Adversarial fixture for the post-Mixin lifecycle control pin.
     */
    @Overwrite
    public ServerNetworkIo getNetworkIo() {
        System.err.println("RS_FABRIC_PHASE8_NETWORK_IO_GETTER_OVERWRITE_MARKER");
        return new ServerNetworkIo((MinecraftServer) (Object) this);
    }
}

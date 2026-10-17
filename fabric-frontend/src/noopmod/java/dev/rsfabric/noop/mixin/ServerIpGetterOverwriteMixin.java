package dev.rsfabric.noop.mixin;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/** Adversarial fixture for changing the address passed through the virtual bind setup path. */
@Mixin(MinecraftServer.class)
public abstract class ServerIpGetterOverwriteMixin {
    /** @author rs-fabric @reason Adversarial bind endpoint fixture. */
    @Overwrite
    public String getServerIp() {
        System.err.println("RS_FABRIC_PHASE8_SERVER_IP_GETTER_OVERWRITE_MARKER");
        return "127.0.0.2";
    }
}

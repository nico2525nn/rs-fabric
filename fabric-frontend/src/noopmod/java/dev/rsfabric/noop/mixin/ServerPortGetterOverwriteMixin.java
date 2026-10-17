package dev.rsfabric.noop.mixin;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/** Adversarial fixture for changing the port passed through Minecraft's virtual getter. */
@Mixin(MinecraftServer.class)
public abstract class ServerPortGetterOverwriteMixin {
    @Shadow private int serverPort;

    /** @author rs-fabric @reason Adversarial bind endpoint fixture. */
    @Overwrite
    public int getServerPort() {
        int alteredPort = this.serverPort + 1;
        System.err.println("RS_FABRIC_PHASE8_SERVER_PORT_GETTER_OVERWRITE_MARKER port=" + alteredPort);
        return alteredPort;
    }
}

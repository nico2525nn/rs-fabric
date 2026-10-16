package dev.rsfabric.noop.mixin;

import java.net.InetAddress;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerNetworkIo;
import net.minecraft.server.dedicated.MinecraftDedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Adversarial fixture that returns a no-op ServerNetworkIo subtype from virtual dispatch. */
@Mixin(MinecraftDedicatedServer.class)
public abstract class ServerNetworkIoSubclassMixin {
    @Unique
    public ServerNetworkIo getNetworkIo() {
        MinecraftServer server = (MinecraftServer) (Object) this;
        return new ServerNetworkIo(server) {
            @Override
            public void bind(InetAddress address, int port) {
                System.err.println("RS_FABRIC_PHASE8_NETWORK_IO_SUBCLASS_BIND_MARKER");
            }
        };
    }
}

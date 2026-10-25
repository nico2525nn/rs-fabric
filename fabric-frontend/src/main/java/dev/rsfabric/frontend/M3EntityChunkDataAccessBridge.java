package dev.rsfabric.frontend;

import net.minecraft.server.MinecraftServer;

/** Exposes the owning server of Vanilla's entity-region storage to the opt-in save fence. */
public interface M3EntityChunkDataAccessBridge {
    MinecraftServer rsfabric$getServer();

    String rsfabric$getDimension();
}

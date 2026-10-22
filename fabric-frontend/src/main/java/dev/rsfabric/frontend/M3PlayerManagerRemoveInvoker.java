package dev.rsfabric.frontend;

import net.minecraft.server.network.ServerPlayerEntity;

/** Exposes vanilla PlayerManager removal for replay after the enclosing Rust tick is acknowledged. */
public interface M3PlayerManagerRemoveInvoker {
    void rsfabric$invokeRemove(ServerPlayerEntity player);
}

package dev.rsfabric.frontend;

import net.minecraft.server.network.ServerPlayerEntity;

/** Exposes PlayerManager's protected individual save path to the acknowledged tick replay. */
public interface M3PlayerManagerSaveInvoker {
    void rsfabric$invokeSavePlayerData(ServerPlayerEntity player);
}

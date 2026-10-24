package dev.rsfabric.frontend;

import net.minecraft.world.chunk.Chunk;

/** Server-thread bridge for retrying chunk unload callbacks held by the opt-in M3 save guard. */
public interface M3DeferredChunkUnloadStorage {
    void rsfabric$retryDeferredChunkUnloads();

    /** Runs Vanilla's exact chunk serializer for one already-loaded chunk on the server thread. */
    boolean rsfabric$saveChunkSynchronously(Chunk chunk);
}

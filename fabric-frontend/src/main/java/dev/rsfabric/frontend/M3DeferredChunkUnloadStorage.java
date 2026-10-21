package dev.rsfabric.frontend;

/** Server-thread bridge for retrying chunk unload callbacks held by the opt-in M3 save guard. */
public interface M3DeferredChunkUnloadStorage {
    void rsfabric$retryDeferredChunkUnloads();
}

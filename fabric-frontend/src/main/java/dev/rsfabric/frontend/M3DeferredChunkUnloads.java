package dev.rsfabric.frontend;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;

/** Retries exact chunk unload callbacks after their mutation safety hold has ended. */
public final class M3DeferredChunkUnloads {
    private M3DeferredChunkUnloads() {}

    public static void retry(ServerWorld world) {
        if (!(world.getChunkManager().threadedAnvilChunkStorage instanceof M3DeferredChunkUnloadStorage storage)) {
            throw new IllegalStateException("M3 chunk-unload save guard was not applied to the live chunk storage");
        }
        storage.rsfabric$retryDeferredChunkUnloads();
    }

    public static void retryAll(MinecraftServer server) {
        if (M3WorldCommitPersistentState.isPlayerDataReadbackIoActive(server)) {
            return;
        }
        for (ServerWorld world : server.getWorlds()) {
            retry(world);
        }
    }
}

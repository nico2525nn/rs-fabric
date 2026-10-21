package dev.rsfabric.frontend;

import java.util.function.BooleanSupplier;

/** Persists an acknowledged chunk before replaying the exact Minecraft unload callback. */
public final class M3GuardedChunkUnloadRetry {
    private M3GuardedChunkUnloadRetry() {}

    /**
     * Attempts one exact chunk save and unload callback. False retains the callback for a later
     * vanilla save or server boundary; the callback cannot remove a chunk whose save failed.
     */
    public static boolean retry(
            Object server,
            Object world,
            long chunkPos,
            boolean savingDisabled,
            BooleanSupplier saveChunk,
            Runnable unloadCallback) {
        if (M3UnsafeWorldSaveGuard.shouldBlockUnloadBeforePersistenceAttempt(server, world, chunkPos)) {
            return false;
        }
        if (M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, chunkPos)) {
            if (savingDisabled
                    || !M3UnsafeWorldSaveGuard.shouldAttemptChunkPersistenceSave(server, world, chunkPos)
                    || !saveChunk.getAsBoolean()) {
                return false;
            }
        }
        if (M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, chunkPos)) {
            return false;
        }
        unloadCallback.run();
        return true;
    }
}

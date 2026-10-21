package dev.rsfabric.frontend;

import java.util.function.Consumer;

/** Applies the exact serializer result to the guarded chunk's persistence and dirty state. */
public final class M3GuardedChunkSaveResult {
    private M3GuardedChunkSaveResult() {}

    /** Makes an acknowledged mutation dirty before vanilla can short-circuit without serializing it. */
    public static boolean prepare(
            Object server,
            Object world,
            long chunkPos,
            Consumer<Boolean> setNeedsSaving) {
        if (!M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, chunkPos)) {
            return false;
        }
        setNeedsSaving.accept(true);
        return true;
    }

    /**
     * Records a save result for a guarded chunk and keeps it dirty on failure. Returns false for
     * chunks that are not awaiting M3 persistence so vanilla state handling remains untouched.
     */
    public static boolean complete(
            Object server,
            Object world,
            long chunkPos,
            boolean saved,
            Consumer<Boolean> setNeedsSaving) {
        if (!M3UnsafeWorldSaveGuard.recordChunkPersistenceResult(server, world, chunkPos, saved)) {
            return false;
        }
        setNeedsSaving.accept(!saved);
        return true;
    }
}

package dev.rsfabric.frontend;

/** Orders deferred world-save replay before callbacks that can unload acknowledged chunks. */
public final class M3AcknowledgedTickPostCommit {
    private M3AcknowledgedTickPostCommit() {}

    /**
     * Releases the acknowledged chunk holds, retries any deferred full-world save, then retries
     * guarded unload callbacks. Minecraft's successful save return clears the request; a failed
     * save leaves it recorded for another pass or shutdown.
     */
    public static void finish(
            Object server,
            long sequence,
            Runnable replayDeferredWorldSave,
            Runnable retryDeferredChunkUnloads) {
        boolean deferredSaveRequested =
                M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, sequence);
        if (deferredSaveRequested) {
            replayDeferredWorldSave.run();
        }
        retryDeferredChunkUnloads.run();
    }
}

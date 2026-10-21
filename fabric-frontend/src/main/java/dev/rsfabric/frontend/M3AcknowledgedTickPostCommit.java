package dev.rsfabric.frontend;

/** Orders deferred saves and exact-chunk persistence before callbacks that can unload acknowledged chunks. */
public final class M3AcknowledgedTickPostCommit {
    private M3AcknowledgedTickPostCommit() {}

    /**
     * Releases acknowledged tick holds, replays any deferred world save, then retries guarded unload
     * callbacks. A queued callback persists its exact chunk first when needed; the enclosing server
     * save result alone cannot release that chunk's unload hold.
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

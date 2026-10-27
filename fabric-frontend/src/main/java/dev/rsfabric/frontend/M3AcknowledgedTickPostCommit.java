package dev.rsfabric.frontend;

import java.util.function.BooleanSupplier;

/** Orders deferred saves and exact-chunk persistence before callbacks that can unload acknowledged chunks. */
public final class M3AcknowledgedTickPostCommit {
    private M3AcknowledgedTickPostCommit() {}

    /**
     * Releases acknowledged tick holds, replays any deferred world save, then retries guarded unload
     * callbacks. A queued callback persists its exact chunk first when needed; the enclosing server
     * save result alone cannot release that chunk's unload hold.
     */
    public static boolean finish(
            Object server,
            long sequence,
            Runnable replayDeferredWorldSave,
            Runnable retryDeferredChunkUnloads) {
        return finish(
                server,
                sequence,
                false,
                () -> true,
                () -> true,
                replayDeferredWorldSave,
                retryDeferredChunkUnloads);
    }

    /**
     * Commits one acknowledged tick while retaining the whole-server save fence if a Rust player
     * action still has no matching Java world receipt. Chunk holds for this exact tick are released,
     * but their save replay and unload callbacks wait until the carried fence is finally released.
     */
    public static boolean finish(
            Object server,
            long sequence,
            boolean holdForPlayerAction,
            Runnable replayDeferredWorldSave,
            Runnable retryDeferredChunkUnloads) {
        return finish(
                server,
                sequence,
                holdForPlayerAction,
                () -> true,
                () -> true,
                replayDeferredWorldSave,
                retryDeferredChunkUnloads);
    }

    /**
     * Runs the post-ACK fence-release admission immediately before the save fence is acknowledged.
     * The second admission runs after acknowledgement and immediately before callbacks that can
     * persist or unload acknowledged state; it is the release-start linearization point. A denial
     * leaves all deferred save and unload callbacks uncalled.
     */
    public static boolean finish(
            Object server,
            long sequence,
            boolean holdForPlayerAction,
            BooleanSupplier admitPostCommitPersistenceRelease,
            BooleanSupplier admitDeferredPersistenceReplayStart,
            Runnable replayDeferredWorldSave,
            Runnable retryDeferredChunkUnloads) {
        if (!admitPostCommitPersistenceRelease.getAsBoolean()) {
            return false;
        }
        M3WorldTimeSaveFence.Acknowledgement timeAcknowledgement =
                M3WorldTimeSaveFence.acknowledge(server, sequence, holdForPlayerAction);
        if (timeAcknowledgement == M3WorldTimeSaveFence.Acknowledgement.REJECTED) {
            return false;
        }
        boolean deferredSaveRequested =
                M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, sequence);
        if (timeAcknowledgement == M3WorldTimeSaveFence.Acknowledgement.HELD_FOR_PLAYER_ACTION) {
            return true;
        }
        if (!admitDeferredPersistenceReplayStart.getAsBoolean()) {
            return false;
        }
        boolean chunkSaveReady = M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server);
        if (deferredSaveRequested
                || chunkSaveReady
                || timeAcknowledgement == M3WorldTimeSaveFence.Acknowledgement.REPLAY_DEFERRED_SAVE) {
            replayDeferredWorldSave.run();
        }
        retryDeferredChunkUnloads.run();
        return true;
    }
}

package dev.rsfabric.frontend;

/** Holds authoritative ticks while durable M3 commit I/O or its server-thread handoff is active. */
final class M3DurableCommitIoFence {
    private boolean regionWritePending;
    private boolean regionWriteCompletionHandling;
    private boolean playerDataReadbackPending;
    private boolean playerDataReadbackCompletionHandling;

    synchronized void setRegionWritePending(boolean pending) {
        regionWritePending = pending;
    }

    synchronized void markRegionWriteCompleted() {
        regionWritePending = false;
        regionWriteCompletionHandling = true;
    }

    synchronized void beginRegionWriteCompletionHandling() {
        if (regionWritePending) {
            throw new IllegalStateException("M3 region completion cannot begin before worker I/O completes");
        }
        regionWriteCompletionHandling = true;
    }

    synchronized void releaseRegionWriteCompletionHandling() {
        if (regionWritePending) {
            throw new IllegalStateException("M3 region completion cannot release while worker I/O is pending");
        }
        regionWriteCompletionHandling = false;
    }

    synchronized boolean regionWritePending() {
        return regionWritePending;
    }

    synchronized void beginPlayerDataReadback() {
        if (playerDataReadbackPending || playerDataReadbackCompletionHandling) {
            throw new IllegalStateException("M3 playerdata readback already has an in-flight operation");
        }
        playerDataReadbackPending = true;
    }

    synchronized void markPlayerDataReadbackCompleted() {
        if (!playerDataReadbackPending) {
            throw new IllegalStateException("M3 playerdata completion has no pending worker operation");
        }
        playerDataReadbackPending = false;
        playerDataReadbackCompletionHandling = true;
    }

    synchronized void releasePlayerDataReadbackCompletionHandling() {
        if (playerDataReadbackPending) {
            throw new IllegalStateException("M3 playerdata completion cannot release while worker I/O is pending");
        }
        playerDataReadbackCompletionHandling = false;
    }

    synchronized boolean playerDataReadbackPending() {
        return playerDataReadbackPending;
    }

    synchronized boolean playerDataReadbackCompletionHandling() {
        return playerDataReadbackCompletionHandling;
    }

    synchronized boolean playerDataReadbackActive() {
        return playerDataReadbackPending || playerDataReadbackCompletionHandling;
    }

    synchronized boolean shouldDeferTick() {
        return regionWritePending
                || regionWriteCompletionHandling
                || playerDataReadbackPending
                || playerDataReadbackCompletionHandling;
    }
}

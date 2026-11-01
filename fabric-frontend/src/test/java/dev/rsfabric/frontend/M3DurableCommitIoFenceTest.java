package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3DurableCommitIoFenceTest {
    @Test
    void noIoDoesNotDeferTicks() {
        assertFalse(new M3DurableCommitIoFence().shouldDeferTick());
    }

    @Test
    void playerDataCompletionCannotReleaseAnOutstandingRegionWrite() {
        M3DurableCommitIoFence fence = new M3DurableCommitIoFence();
        fence.setRegionWritePending(true);
        fence.beginPlayerDataReadback();

        fence.markPlayerDataReadbackCompleted();
        fence.releasePlayerDataReadbackCompletionHandling();
        assertTrue(fence.shouldDeferTick());

        fence.setRegionWritePending(false);
        assertFalse(fence.shouldDeferTick());
    }

    @Test
    void regionCompletionCannotReleaseAnOutstandingPlayerDataReadback() {
        M3DurableCommitIoFence fence = new M3DurableCommitIoFence();
        fence.setRegionWritePending(true);
        fence.beginPlayerDataReadback();

        fence.markRegionWriteCompleted();
        fence.releaseRegionWriteCompletionHandling();
        assertTrue(fence.shouldDeferTick());

        fence.markPlayerDataReadbackCompleted();
        assertTrue(fence.shouldDeferTick(), "server-thread receipt handling must remain fenced");
        assertTrue(fence.playerDataReadbackCompletionHandling());
        fence.releasePlayerDataReadbackCompletionHandling();
        assertFalse(fence.playerDataReadbackCompletionHandling());
        assertFalse(fence.shouldDeferTick());
    }

    @Test
    void regionCompletionRemainsFencedUntilItsServerThreadHandoffReturns() {
        M3DurableCommitIoFence fence = new M3DurableCommitIoFence();
        fence.setRegionWritePending(true);
        assertThrows(IllegalStateException.class, fence::beginRegionWriteCompletionHandling);
        fence.markRegionWriteCompleted();
        fence.beginRegionWriteCompletionHandling();

        assertTrue(fence.shouldDeferTick());
        fence.releaseRegionWriteCompletionHandling();
        assertFalse(fence.shouldDeferTick());
    }

    @Test
    void duplicatePlayerDataWorkAndOutOfOrderCompletionFailClosed() {
        M3DurableCommitIoFence fence = new M3DurableCommitIoFence();
        assertThrows(IllegalStateException.class, fence::markPlayerDataReadbackCompleted);
        fence.beginPlayerDataReadback();
        assertThrows(IllegalStateException.class, fence::beginPlayerDataReadback);
        fence.markPlayerDataReadbackCompleted();
        assertThrows(IllegalStateException.class, fence::beginPlayerDataReadback);
        fence.releasePlayerDataReadbackCompletionHandling();
        assertFalse(fence.shouldDeferTick());
    }
}

package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3UnsafeWorldSaveGuardTest {
    private static final long CHUNK_A = 0x0000000200000003L;
    private static final long CHUNK_B = 0x0000000400000005L;

    @Test
    void permanentSaveAndUnloadProtectionIsScopedToTheExactTaintedChunk() {
        Object server = new Object();
        Object anotherServer = new Object();
        Object world = new Object();
        Object anotherWorld = new Object();

        M3UnsafeWorldSaveGuard.preventChunkSave(server, world, CHUNK_A);

        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK_A));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_B));
        assertFalse(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK_B));
        assertTrue(M3UnsafeWorldSaveGuard.shouldReportChunkSaveBlocked(server, world));
        assertFalse(M3UnsafeWorldSaveGuard.shouldReportChunkSaveBlocked(server, world));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, anotherWorld, CHUNK_A));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(anotherServer, world, CHUNK_A));
    }

    @Test
    void acknowledgedSequenceReleasesOnlyItsExactChunkAndReportsDeferredSave() {
        Object server = new Object();
        Object world = new Object();
        Object anotherWorld = new Object();

        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 3, CHUNK_A);
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, anotherWorld, 4, CHUNK_A);
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_A));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_B));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferWorldSaveReplay(server, world));
        assertTrue(M3UnsafeWorldSaveGuard.shouldReportWorldSaveDeferred(server, world));
        assertFalse(M3UnsafeWorldSaveGuard.shouldReportWorldSaveDeferred(server, world));
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);

        assertFalse(M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 2));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 3));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, anotherWorld, CHUNK_A));

        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
        assertFalse(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));

        M3UnsafeWorldSaveGuard.preventChunkSave(server, anotherWorld, CHUNK_B);
        assertFalse(M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 4));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, anotherWorld, CHUNK_B));
    }

    @Test
    void overlappingPendingTicksKeepOnlyTheirOwnChunksProtected() {
        Object server = new Object();
        Object world = new Object();

        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 7, CHUNK_A);
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 8, CHUNK_B);
        assertFalse(M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 7));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_B));
        assertFalse(M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 8));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_B));
    }

    @Test
    void acknowledgedChunkStillReplaysWorldSaveWhenAnotherChunkIsPermanentlyTainted() {
        Object server = new Object();
        Object world = new Object();

        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 11, CHUNK_A);
        M3UnsafeWorldSaveGuard.preventChunkSave(server, world, CHUNK_B);
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);

        assertTrue(M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 11));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_B));
        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
        assertFalse(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
    }

    @Test
    void deferredSaveRequestSurvivesUntilTheMatchingServerCompletesASave() {
        Object server = new Object();
        Object world = new Object();
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 13, CHUNK_A);
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);

        assertTrue(M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 13));
        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));

        // A save from another server cannot consume this server's request.
        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(new Object());
        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
        assertFalse(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
    }

    @Test
    void verifiedRollbackReleasesOnlyItsWorldAndTickHold() {
        Object server = new Object();
        Object world = new Object();
        Object anotherWorld = new Object();

        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 7, CHUNK_A);
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, anotherWorld, 7, CHUNK_A);
        M3UnsafeWorldSaveGuard.releaseChunkSaveAfterVerifiedRollback(server, world, 7);

        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, anotherWorld, CHUNK_A));
    }
}

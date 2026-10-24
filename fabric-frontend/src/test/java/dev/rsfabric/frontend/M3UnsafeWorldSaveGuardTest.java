package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, anotherWorld, CHUNK_A));

        // A successful server-level return is not proof that this particular chunk serialized.
        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
        assertTrue(M3UnsafeWorldSaveGuard.recordChunkPersistenceResult(server, world, CHUNK_A, true));
        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
        assertFalse(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));

        M3UnsafeWorldSaveGuard.preventChunkSave(server, anotherWorld, CHUNK_B);
        assertFalse(M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 4));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, anotherWorld, CHUNK_B));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, anotherWorld, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, anotherWorld, CHUNK_B));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, anotherWorld, CHUNK_A));
    }

    @Test
    void overlappingPendingTicksKeepOnlyTheirOwnChunksProtected() {
        Object server = new Object();
        Object world = new Object();

        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 7, CHUNK_A);
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 8, CHUNK_B);
        assertFalse(M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 7));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_B));
        assertFalse(M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 8));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_B));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK_B));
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
        M3UnsafeWorldSaveGuard.recordChunkPersistenceResult(server, world, CHUNK_A, true);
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
        M3UnsafeWorldSaveGuard.recordChunkPersistenceResult(server, world, CHUNK_A, true);
        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
        assertFalse(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
    }

    @Test
    void exactChunkSaveFailureKeepsUnloadCallbackQueuedUntilThatChunkSaveSucceeds() {
        Object server = new Object();
        Object world = new Object();
        M3DeferredChunkUnloadQueue<String> unloads = new M3DeferredChunkUnloadQueue<>();
        List<String> retried = new ArrayList<>();
        AtomicBoolean needsSaving = new AtomicBoolean(false);
        AtomicInteger saveAttempts = new AtomicInteger();

        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 17, CHUNK_A);
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);
        assertTrue(unloads.deferIfProtected(CHUNK_A, "guarded-unload", chunkPos ->
                M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, chunkPos)));
        assertTrue(M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 17));

        // Vanilla can report a successful server save while the exact chunk serializer returned false.
        unloads.retryReady(
                chunkPos -> M3UnsafeWorldSaveGuard.shouldBlockUnloadBeforePersistenceAttempt(
                        server, world, chunkPos),
                (chunkPos, unload) -> M3GuardedChunkUnloadRetry.retry(
                        server,
                        world,
                        chunkPos,
                        false,
                        () -> {
                            saveAttempts.incrementAndGet();
                            assertTrue(M3GuardedChunkSaveResult.prepare(
                                    server, world, chunkPos, needsSaving::set));
                            assertTrue(needsSaving.get());
                            assertTrue(M3GuardedChunkSaveResult.complete(
                                    server, world, chunkPos, false, needsSaving::set));
                            assertTrue(M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, chunkPos));
                            assertTrue(M3UnsafeWorldSaveGuard.hasFailedChunkPersistence(server, world, chunkPos));
                            return false;
                        },
                        () -> retried.add(unload)));
        assertEquals(1, saveAttempts.get());
        assertTrue(needsSaving.get());
        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
        unloads.retryReady(
                chunkPos -> M3UnsafeWorldSaveGuard.shouldBlockUnloadBeforePersistenceAttempt(server, world, chunkPos),
                (chunkPos, unload) -> M3GuardedChunkUnloadRetry.retry(
                        server,
                        world,
                        chunkPos,
                        false,
                        () -> {
                            throw new AssertionError("a failed exact save must wait for the next vanilla save pass");
                        },
                        () -> retried.add(unload)));
        assertTrue(retried.isEmpty());
        assertEquals(1, unloads.size());
        assertEquals(1, saveAttempts.get());
        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));

        assertTrue(M3GuardedChunkSaveResult.complete(server, world, CHUNK_A, true, needsSaving::set));
        assertFalse(needsSaving.get());
        assertFalse(M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, CHUNK_A));
        assertFalse(M3UnsafeWorldSaveGuard.hasFailedChunkPersistence(server, world, CHUNK_A));
        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
        unloads.retryReady(
                chunkPos -> M3UnsafeWorldSaveGuard.shouldBlockUnloadBeforePersistenceAttempt(server, world, chunkPos),
                (chunkPos, unload) -> M3GuardedChunkUnloadRetry.retry(
                        server,
                        world,
                        chunkPos,
                        false,
                        () -> {
                            throw new AssertionError("a successful exact save must not be repeated");
                        },
                        () -> retried.add(unload)));
        assertEquals(List.of("guarded-unload"), retried);
        assertEquals(0, unloads.size());
    }

    @Test
    void acknowledgedChunkIsForcedDirtySoVanillaCannotSkipItsSerializer() {
        Object server = new Object();
        Object world = new Object();
        AtomicBoolean needsSaving = new AtomicBoolean(false);
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 19, CHUNK_A);

        assertFalse(M3GuardedChunkSaveResult.prepare(server, world, CHUNK_A, needsSaving::set));
        assertFalse(needsSaving.get());
        M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 19);

        assertTrue(M3GuardedChunkSaveResult.prepare(server, world, CHUNK_A, needsSaving::set));
        assertTrue(needsSaving.get());
        assertTrue(M3GuardedChunkSaveResult.complete(server, world, CHUNK_A, true, needsSaving::set));
        assertFalse(needsSaving.get());
    }

    @Test
    void startupRecoveryRequiresTheExactChunkToPersistBeforeUnload() {
        Object server = new Object();
        Object world = new Object();
        Object unrelatedWorld = new Object();
        AtomicBoolean needsSaving = new AtomicBoolean(false);

        M3UnsafeWorldSaveGuard.requireChunkPersistence(server, world, CHUNK_A);

        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldAttemptChunkPersistenceSave(server, world, CHUNK_A));
        assertFalse(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, unrelatedWorld, CHUNK_A));
        assertTrue(M3GuardedChunkSaveResult.prepare(server, world, CHUNK_A, needsSaving::set));
        assertTrue(needsSaving.get());

        assertTrue(M3GuardedChunkSaveResult.complete(server, world, CHUNK_A, false, needsSaving::set));
        assertTrue(needsSaving.get());
        assertTrue(M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.hasFailedChunkPersistence(server, world, CHUNK_A));

        M3UnsafeWorldSaveGuard.beginWorldChunkSavePass(server, world, false);
        assertTrue(M3GuardedChunkSaveResult.prepare(server, world, CHUNK_A, needsSaving::set));
        assertTrue(M3GuardedChunkSaveResult.complete(server, world, CHUNK_A, true, needsSaving::set));
        assertFalse(needsSaving.get());
        assertFalse(M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, CHUNK_A));
        assertFalse(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK_A));
    }

    @Test
    void failedExactSaveWaitsUntilTheNextWorldSavePassBeforeRetrying() {
        Object server = new Object();
        Object world = new Object();
        AtomicBoolean needsSaving = new AtomicBoolean(true);
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 23, CHUNK_A);
        M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 23);

        assertTrue(M3GuardedChunkSaveResult.complete(server, world, CHUNK_A, false, needsSaving::set));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkSaveRetryForCurrentPass(server, world, CHUNK_A));
        assertFalse(M3UnsafeWorldSaveGuard.shouldAttemptChunkPersistenceSave(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, CHUNK_A));
        assertTrue(needsSaving.get());

        M3UnsafeWorldSaveGuard.beginWorldChunkSavePass(server, world, false);

        assertFalse(M3UnsafeWorldSaveGuard.shouldDeferChunkSaveRetryForCurrentPass(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldAttemptChunkPersistenceSave(server, world, CHUNK_A));
        assertTrue(M3GuardedChunkSaveResult.complete(server, world, CHUNK_A, true, needsSaving::set));
        assertFalse(M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, CHUNK_A));
        assertFalse(needsSaving.get());
    }

    @Test
    void saveDisabledWorldPassDoesNotReleaseFailedChunkRetryDeferral() {
        Object server = new Object();
        Object world = new Object();
        AtomicBoolean needsSaving = new AtomicBoolean(true);
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 24, CHUNK_A);
        M3UnsafeWorldSaveGuard.releaseChunkSaveAfterAcknowledgement(server, 24);
        assertTrue(M3GuardedChunkSaveResult.complete(server, world, CHUNK_A, false, needsSaving::set));

        M3UnsafeWorldSaveGuard.beginWorldChunkSavePass(server, world, true);

        assertTrue(M3UnsafeWorldSaveGuard.hasFailedChunkPersistence(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkSaveRetryForCurrentPass(server, world, CHUNK_A));
        assertFalse(M3UnsafeWorldSaveGuard.shouldAttemptChunkPersistenceSave(server, world, CHUNK_A));
        assertTrue(needsSaving.get());

        M3UnsafeWorldSaveGuard.beginWorldChunkSavePass(server, world, false);

        assertFalse(M3UnsafeWorldSaveGuard.hasFailedChunkPersistence(server, world, CHUNK_A));
        assertTrue(M3UnsafeWorldSaveGuard.shouldAttemptChunkPersistenceSave(server, world, CHUNK_A));
        assertTrue(M3GuardedChunkSaveResult.complete(server, world, CHUNK_A, true, needsSaving::set));
        assertFalse(M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, CHUNK_A));
        assertFalse(needsSaving.get());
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

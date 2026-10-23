package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class M3AcknowledgedTickPostCommitTest {
    private static final long CHUNK = 0x0000000200000003L;

    @Test
    void acknowledgedChunkWithoutDeferredWorldSaveRetriesUnloadWithoutSavingEveryDimension() {
        Object server = new Object();
        Object world = new Object();
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 20, CHUNK);
        List<String> events = new ArrayList<>();

        M3AcknowledgedTickPostCommit.finish(
                server,
                20,
                () -> events.add("unexpected-full-world-save"),
                () -> events.add("exact-chunk-unload-retry"));

        assertEquals(List.of("exact-chunk-unload-retry"), events);
        assertTrue(M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, CHUNK));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK));
    }

    @Test
    void successfulDeferredSaveCompletesBeforeUnloadRetryCanThrow() {
        Object server = new Object();
        Object world = new Object();
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 21, CHUNK);
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);
        List<String> events = new ArrayList<>();

        assertThrows(
                IllegalStateException.class,
                () -> M3AcknowledgedTickPostCommit.finish(
                        server,
                        21,
                        () -> {
                            events.add("save");
                            M3UnsafeWorldSaveGuard.recordChunkPersistenceResult(server, world, CHUNK, true);
                            M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
                        },
                        () -> {
                            events.add("unload-retry");
                            throw new IllegalStateException("injected callback retry failure");
                        }));

        assertEquals(List.of("save", "unload-retry"), events);
        assertFalse(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
    }

    @Test
    void failedChunkSaveKeepsItsRequestAndBlocksUnloadRetry() {
        Object server = new Object();
        Object world = new Object();
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 22, CHUNK);
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);
        List<String> events = new ArrayList<>();

        M3AcknowledgedTickPostCommit.finish(
                server,
                22,
                () -> {
                    events.add("save-failed");
                    assertTrue(M3UnsafeWorldSaveGuard.recordChunkPersistenceResult(server, world, CHUNK, false));
                    // The pinned server save can still return true after the chunk serializer failed.
                    M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
                },
                () -> {
                    events.add("unload-retry");
                    assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK));
                });

        assertEquals(List.of("save-failed", "unload-retry"), events);
        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK));

        M3UnsafeWorldSaveGuard.recordChunkPersistenceResult(server, world, CHUNK, true);
        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
        assertFalse(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
        assertFalse(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK));
        M3AcknowledgedTickPostCommit.finish(
                server,
                23,
                () -> {},
                () -> events.add("unload-retry-after-chunk-save"));
        assertEquals("unload-retry-after-chunk-save", events.get(events.size() - 1));
    }

    @Test
    void thrownSaveKeepsItsRequestForShutdownAndDoesNotDiscardUnloadCallback() {
        Object server = new Object();
        Object world = new Object();
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 24, CHUNK);
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);

        assertThrows(
                IllegalStateException.class,
                () -> M3AcknowledgedTickPostCommit.finish(
                        server,
                        24,
                        () -> {
                            throw new IllegalStateException("injected save failure");
                        },
                        () -> {
                            throw new AssertionError("unload retry must wait until the save passes");
                        }));

        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK));
        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
    }

    @Test
    void actionReceiptCarryDefersWorldSaveAndChunkUnloadUntilTheReceiptTick() {
        Object server = new Object();
        Object world = new Object();
        M3WorldTimeSaveFence.begin(server, 25);
        M3WorldTimeSaveFence.beforeServerSave(server, false);
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 25, CHUNK);
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);
        List<String> events = new ArrayList<>();

        assertTrue(M3AcknowledgedTickPostCommit.finish(
                server,
                25,
                true,
                () -> events.add("premature-save"),
                () -> events.add("premature-unload-retry")));

        assertTrue(events.isEmpty());
        assertEquals(26, M3WorldTimeSaveFence.pendingSequence(server));
        assertTrue(M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, CHUNK));
        assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK));
        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
        assertTrue(M3WorldTimeSaveFence.begin(server, 26));

        assertTrue(M3AcknowledgedTickPostCommit.finish(
                server,
                26,
                false,
                () -> {
                    events.add("receipt-save");
                    assertTrue(M3UnsafeWorldSaveGuard.recordChunkPersistenceResult(server, world, CHUNK, true));
                    M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
                    M3WorldTimeSaveFence.completeDeferredSave(server);
                },
                () -> events.add("receipt-unload-retry")));

        assertEquals(List.of("receipt-save", "receipt-unload-retry"), events);
        assertEquals(0, M3WorldTimeSaveFence.pendingSequence(server));
        assertFalse(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, CHUNK));
    }
}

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
    void failedSaveKeepsItsRequestAndDoesNotBlockUnloadRetry() {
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
                },
                () -> events.add("unload-retry"));

        assertEquals(List.of("save-failed", "unload-retry"), events);
        assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
        M3AcknowledgedTickPostCommit.finish(
                server,
                23,
                () -> M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server),
                () -> {});
        assertFalse(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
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
        M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave(server);
        assertFalse(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
    }
}

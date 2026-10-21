package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3UnsafeWorldSaveGuardTest {
    @Test
    void saveBlockIsBoundToExactServerAndWorldIdentities() {
        Object server = new Object();
        Object anotherServer = new Object();
        Object world = new Object();
        Object anotherWorld = new Object();

        M3UnsafeWorldSaveGuard.preventWorldSave(server, world);

        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, world));
        assertTrue(M3UnsafeWorldSaveGuard.shouldReportWorldSaveBlocked(server, world));
        assertFalse(M3UnsafeWorldSaveGuard.shouldReportWorldSaveBlocked(server, world));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, anotherWorld));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(anotherServer, world));
    }

    @Test
    void acknowledgementClearsOnlyTheMatchingPendingTickAndKeepsPermanentBlocks() {
        Object server = new Object();
        Object world = new Object();
        Object anotherWorld = new Object();

        M3UnsafeWorldSaveGuard.holdWorldSaveUntilAcknowledgement(server, world, 3);
        M3UnsafeWorldSaveGuard.holdWorldSaveUntilAcknowledgement(server, anotherWorld, 4);
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, world));
        assertTrue(M3UnsafeWorldSaveGuard.shouldReportWorldSaveBlocked(server, world));
        assertFalse(M3UnsafeWorldSaveGuard.shouldReportWorldSaveBlocked(server, world));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, anotherWorld));

        assertTrue(M3UnsafeWorldSaveGuard.releaseWorldSaveAfterAcknowledgement(server, 3));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, world));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, anotherWorld));

        M3UnsafeWorldSaveGuard.preventWorldSave(server, anotherWorld);
        assertFalse(M3UnsafeWorldSaveGuard.releaseWorldSaveAfterAcknowledgement(server, 4));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, anotherWorld));
    }

    @Test
    void verifiedRollbackReleasesOnlyItsWorldAndTickHold() {
        Object server = new Object();
        Object world = new Object();
        Object anotherWorld = new Object();

        M3UnsafeWorldSaveGuard.holdWorldSaveUntilAcknowledgement(server, world, 7);
        M3UnsafeWorldSaveGuard.holdWorldSaveUntilAcknowledgement(server, anotherWorld, 7);
        M3UnsafeWorldSaveGuard.releaseWorldSaveAfterVerifiedRollback(server, world, 7);

        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, world));
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, anotherWorld));
    }
}

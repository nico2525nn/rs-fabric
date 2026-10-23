package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3WorldTimeWriteGuardTest {
    @Test
    void rejectsUnpermittedWritesWithoutChangingTheStagedAuthoritySnapshot() {
        M3WorldTimeWriteGuard guard = new M3WorldTimeWriteGuard();
        Object server = new Object();
        Object properties = new Object();

        assertTrue(guard.activate(server, properties, 7, 120, 240, Thread.currentThread()));
        assertFalse(guard.authorize(properties, M3WorldTimeWriteGuard.Field.DAY_TIME, 241, Thread.currentThread()));
        assertEquals("unauthorized-day_time", guard.rejection(server, 7));
        assertTrue(guard.rejected(server, 7));
        assertFalse(guard.matches(properties, 7, 120, 240));
        assertFalse(guard.activate(server, properties, 8, 120, 240, Thread.currentThread()));
    }

    @Test
    void permitsOnlyTheExactSingleWriteMadeInsideTheRustCommitScope() {
        M3WorldTimeWriteGuard guard = new M3WorldTimeWriteGuard();
        Object server = new Object();
        Object properties = new Object();

        assertTrue(guard.activate(server, properties, 9, 300, 600, Thread.currentThread()));
        assertTrue(guard.writeFromRust(
                server,
                properties,
                M3WorldTimeWriteGuard.Field.GAME_TIME,
                301,
                () -> assertTrue(guard.authorize(
                        properties, M3WorldTimeWriteGuard.Field.GAME_TIME, 301, Thread.currentThread()))));
        assertTrue(guard.matches(properties, 9, 301, 600));
        assertFalse(guard.authorize(properties, M3WorldTimeWriteGuard.Field.GAME_TIME, 301, Thread.currentThread()));
        assertEquals("unauthorized-game_time", guard.rejection(server, 9));
    }

    @Test
    void doesNotRebaseAnOutOfBandChangeBetweenRustOwnedTicks() {
        M3WorldTimeWriteGuard guard = new M3WorldTimeWriteGuard();
        Object server = new Object();
        Object properties = new Object();

        assertTrue(guard.activate(server, properties, 10, 700, 1400, Thread.currentThread()));
        assertTrue(guard.writeFromRust(
                server,
                properties,
                M3WorldTimeWriteGuard.Field.GAME_TIME,
                701,
                () -> assertTrue(guard.authorize(
                        properties, M3WorldTimeWriteGuard.Field.GAME_TIME, 701, Thread.currentThread()))));
        assertTrue(guard.writeFromRust(
                server,
                properties,
                M3WorldTimeWriteGuard.Field.DAY_TIME,
                1401,
                () -> assertTrue(guard.authorize(
                        properties, M3WorldTimeWriteGuard.Field.DAY_TIME, 1401, Thread.currentThread()))));

        assertFalse(guard.activate(server, properties, 11, 701, 1402, Thread.currentThread()));
        assertEquals("world-time-state-changed-between-ticks", guard.rejection(server, 10));
        assertFalse(guard.activate(server, properties, 11, 701, 1401, Thread.currentThread()));
    }

    @Test
    void doesNotGuardOtherWorldPropertiesAndDetectsOutOfBandStateChanges() {
        M3WorldTimeWriteGuard guard = new M3WorldTimeWriteGuard();
        Object server = new Object();
        Object ownedProperties = new Object();
        Object javaOwnedProperties = new Object();

        assertTrue(guard.activate(server, ownedProperties, 11, 420, 840, Thread.currentThread()));
        assertTrue(guard.authorize(javaOwnedProperties, M3WorldTimeWriteGuard.Field.DAY_TIME, 841, Thread.currentThread()));
        assertFalse(guard.matches(ownedProperties, 11, 420, 841));
        assertFalse(guard.rejected(server, 11));
        guard.clear(new Object());
        assertFalse(guard.authorize(ownedProperties, M3WorldTimeWriteGuard.Field.DAY_TIME, 841, Thread.currentThread()));
        guard.clear(server);
        assertTrue(guard.authorize(ownedProperties, M3WorldTimeWriteGuard.Field.DAY_TIME, 841, Thread.currentThread()));
    }

    @Test
    void rejectsWritesFromThreadsOtherThanTheBoundMinecraftServerThread() throws InterruptedException {
        M3WorldTimeWriteGuard guard = new M3WorldTimeWriteGuard();
        Object server = new Object();
        Object properties = new Object();
        assertTrue(guard.activate(server, properties, 13, 500, 1000, Thread.currentThread()));

        boolean[] accepted = {true};
        Thread writer = new Thread(() -> accepted[0] = guard.authorize(
                properties, M3WorldTimeWriteGuard.Field.DAY_TIME, 1001, Thread.currentThread()));
        writer.start();
        writer.join();

        assertFalse(accepted[0]);
        assertEquals("unauthorized-day_time", guard.rejection(server, 13));
    }
}

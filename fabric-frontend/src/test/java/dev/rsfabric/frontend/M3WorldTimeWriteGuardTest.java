package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import org.junit.jupiter.api.Test;

final class M3WorldTimeWriteGuardTest {
    private static final UUID WORLD_ID = UUID.fromString("7f5e153c-9f89-4fbf-a33e-2c87c9e0e2f8");
    private static final UUID EPOCH = UUID.fromString("ce5fb80b-7ec2-42fc-8766-913d73e719df");

    @Test
    void rejectsUnpermittedWritesWithoutChangingTheStagedAuthoritySnapshot() {
        M3WorldTimeWriteGuard guard = new M3WorldTimeWriteGuard();
        Object server = new Object();
        Object properties = new Object();

        assertTrue(guard.activate(server, properties, WORLD_ID, EPOCH, 7, 120, 240, Thread.currentThread()));
        assertFalse(guard.authorize(properties, M3WorldTimeWriteGuard.Field.DAY_TIME, 241, Thread.currentThread()));
        assertEquals("unauthorized-day_time", guard.rejection(server, 7));
        assertTrue(guard.rejected(server, 7));
        assertFalse(guard.matches(properties, 7, 120, 240));
        assertFalse(guard.activate(server, properties, WORLD_ID, EPOCH, 8, 120, 240, Thread.currentThread()));
    }

    @Test
    void permitsOnlyTheExactSingleWriteMadeInsideTheRustCommitScope() {
        M3WorldTimeWriteGuard guard = new M3WorldTimeWriteGuard();
        Object server = new Object();
        Object properties = new Object();

        assertTrue(guard.activate(server, properties, WORLD_ID, EPOCH, 9, 300, 600, Thread.currentThread()));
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

        assertTrue(guard.activate(server, properties, WORLD_ID, EPOCH, 10, 700, 1400, Thread.currentThread()));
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

        assertFalse(guard.activate(server, properties, WORLD_ID, EPOCH, 11, 701, 1402, Thread.currentThread()));
        assertEquals("world-time-state-changed-between-ticks", guard.rejection(server, 10));
        assertFalse(guard.activate(server, properties, WORLD_ID, EPOCH, 11, 701, 1401, Thread.currentThread()));
    }

    @Test
    void doesNotGuardOtherWorldPropertiesAndDetectsOutOfBandStateChanges() {
        M3WorldTimeWriteGuard guard = new M3WorldTimeWriteGuard();
        Object server = new Object();
        Object ownedProperties = new Object();
        Object javaOwnedProperties = new Object();

        assertTrue(guard.activate(
                server, ownedProperties, WORLD_ID, EPOCH, 11, 420, 840, Thread.currentThread()));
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
        assertTrue(guard.activate(server, properties, WORLD_ID, EPOCH, 13, 500, 1000, Thread.currentThread()));

        boolean[] accepted = {true};
        Thread writer = new Thread(() -> accepted[0] = guard.authorize(
                properties, M3WorldTimeWriteGuard.Field.DAY_TIME, 1001, Thread.currentThread()));
        writer.start();
        writer.join();

        assertFalse(accepted[0]);
        assertEquals("unauthorized-day_time", guard.rejection(server, 13));
    }

    @Test
    void permitsOneExactRustAuthorizedMutationOnlyInsideScheduledEventsAndRecordsItsReceipt() {
        M3WorldTimeWriteGuard guard = new M3WorldTimeWriteGuard();
        Object server = new Object();
        Object properties = new Object();
        Thread serverThread = Thread.currentThread();

        assertTrue(guard.activate(server, properties, WORLD_ID, EPOCH, 14, 101, 6_000, serverThread));
        assertTrue(guard.writeFromRust(
                server,
                properties,
                M3WorldTimeWriteGuard.Field.GAME_TIME,
                102,
                () -> assertTrue(guard.authorize(
                        properties, M3WorldTimeWriteGuard.Field.GAME_TIME, 102, serverThread))));
        Object scheduledEvents = new Object();
        Object callback = new Object();
        assertTrue(guard.registerScheduledEventCallback(
                server,
                properties,
                scheduledEvents,
                14,
                "minecraft:overworld",
                M3WorldTimeCallbackTransaction.CALLBACK_ID,
                callback,
                102,
                102,
                6_000,
                serverThread));
        assertFalse(guard.beginScheduledEventCallback(
                server,
                scheduledEvents,
                14,
                "minecraft:overworld",
                "rsfabric:m3-world-time-unknown-callback-probe",
                new Object(),
                102,
                serverThread));
        assertFalse(guard.beginScheduledEventCallback(
                server,
                scheduledEvents,
                14,
                "minecraft:overworld",
                M3WorldTimeCallbackTransaction.CALLBACK_ID,
                new Object(),
                102,
                serverThread));
        assertTrue(guard.beginScheduledEventCallback(
                server,
                scheduledEvents,
                14,
                "minecraft:overworld",
                M3WorldTimeCallbackTransaction.CALLBACK_ID,
                callback,
                102,
                serverThread));

        assertFalse(guard.authorize(properties, M3WorldTimeWriteGuard.Field.DAY_TIME, 12_345, serverThread));
        assertFalse(guard.rejected(server, 14));
        M3WorldTimeCallbackTransaction transaction = new M3WorldTimeCallbackTransaction(
                WORLD_ID,
                EPOCH,
                UUID.fromString("44ed2694-b959-4804-a7e2-70037d5a790c"),
                14,
                1,
                "minecraft:overworld",
                M3WorldTimeCallbackTransaction.CALLBACK_ID,
                M3TickTransactionApplier.WorldTimeField.DAY_TIME,
                6_000,
                12_345);
        assertTrue(guard.prepareCallbackWrite(
                server,
                properties,
                transaction,
                M3WorldTimeWriteGuard.Field.DAY_TIME,
                12_345,
                serverThread));
        assertTrue(guard.authorize(properties, M3WorldTimeWriteGuard.Field.DAY_TIME, 12_345, serverThread));
        assertEquals(
                transaction,
                guard.takeCompletedCallbackWrite(
                        properties, M3WorldTimeWriteGuard.Field.DAY_TIME, 12_345, serverThread));
        assertTrue(guard.commitCallbackWrite(properties, transaction, 12_345));
        assertTrue(guard.matches(properties, 14, 102, 12_345));
        assertTrue(guard.endScheduledEventCallback(server, 14, serverThread));
    }

    @Test
    void rejectsCallbackWritesWhenTheWindowIsClosedOrTheTransactionIsNotExact() {
        M3WorldTimeWriteGuard guard = new M3WorldTimeWriteGuard();
        Object server = new Object();
        Object properties = new Object();
        Thread serverThread = Thread.currentThread();
        assertTrue(guard.activate(server, properties, WORLD_ID, EPOCH, 15, 200, 400, serverThread));

        M3WorldTimeCallbackTransaction transaction = new M3WorldTimeCallbackTransaction(
                WORLD_ID,
                EPOCH,
                UUID.fromString("6d0018d3-9c1d-4c3d-9991-f462cf0a8f3f"),
                15,
                1,
                "minecraft:overworld",
                M3WorldTimeCallbackTransaction.CALLBACK_ID,
                M3TickTransactionApplier.WorldTimeField.DAY_TIME,
                400,
                401);
        assertFalse(guard.prepareCallbackWrite(
                server, properties, transaction, M3WorldTimeWriteGuard.Field.DAY_TIME, 401, serverThread));
        Object scheduledEvents = new Object();
        Object callback = new Object();
        assertTrue(guard.registerScheduledEventCallback(
                server,
                properties,
                scheduledEvents,
                15,
                "minecraft:overworld",
                M3WorldTimeCallbackTransaction.CALLBACK_ID,
                callback,
                200,
                200,
                400,
                serverThread));
        assertFalse(guard.beginScheduledEventCallback(
                server,
                scheduledEvents,
                15,
                "minecraft:overworld",
                "rsfabric:m3-world-time-unknown-callback-probe",
                callback,
                200,
                serverThread));
        assertTrue(guard.beginScheduledEventCallback(
                server,
                scheduledEvents,
                15,
                "minecraft:overworld",
                M3WorldTimeCallbackTransaction.CALLBACK_ID,
                callback,
                200,
                serverThread));
        assertFalse(guard.prepareCallbackWrite(
                server, properties, transaction, M3WorldTimeWriteGuard.Field.DAY_TIME, 402, serverThread));
        assertTrue(guard.endScheduledEventCallback(server, 15, serverThread));
    }

    @Test
    void rejectsReentrantScheduledCallbacksAndRevokesTheOuterWriteWindow() {
        M3WorldTimeWriteGuard guard = new M3WorldTimeWriteGuard();
        Object server = new Object();
        Object properties = new Object();
        Object scheduledEvents = new Object();
        Object registeredCallback = new Object();
        Thread serverThread = Thread.currentThread();

        assertTrue(guard.activate(server, properties, WORLD_ID, EPOCH, 16, 200, 600, serverThread));
        assertTrue(guard.writeFromRust(
                server,
                properties,
                M3WorldTimeWriteGuard.Field.GAME_TIME,
                201,
                () -> assertTrue(guard.authorize(
                        properties, M3WorldTimeWriteGuard.Field.GAME_TIME, 201, serverThread))));
        assertTrue(guard.registerScheduledEventCallback(
                server,
                properties,
                scheduledEvents,
                16,
                "minecraft:overworld",
                M3WorldTimeCallbackTransaction.CALLBACK_ID,
                registeredCallback,
                201,
                201,
                600,
                serverThread));
        assertTrue(guard.beginScheduledEventCallback(
                server,
                scheduledEvents,
                16,
                "minecraft:overworld",
                M3WorldTimeCallbackTransaction.CALLBACK_ID,
                registeredCallback,
                201,
                serverThread));
        assertTrue(guard.scheduledEventCallbackActive(
                server, properties, 16, "minecraft:overworld", serverThread));

        assertFalse(guard.beginScheduledEventCallback(
                server,
                new Object(),
                16,
                "minecraft:overworld",
                "rsfabric:m3-world-time-unknown-write-probe",
                new Object(),
                201,
                serverThread));

        assertEquals("reentrant-scheduled-event-callback", guard.rejection(server, 16));
        assertFalse(guard.scheduledEventCallbackActive(
                server, properties, 16, "minecraft:overworld", serverThread));
        assertNull(guard.scheduledEventCallbackId(
                server, properties, 16, "minecraft:overworld", serverThread));
        assertFalse(guard.authorize(properties, M3WorldTimeWriteGuard.Field.DAY_TIME, 601, serverThread));
        assertFalse(guard.scheduledEventCallbacksComplete(server, 16, serverThread));
        assertTrue(guard.endScheduledEventCallback(server, 16, serverThread));
    }
}

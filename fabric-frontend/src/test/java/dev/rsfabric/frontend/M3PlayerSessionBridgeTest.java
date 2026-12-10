package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.rsfabric.bridge.Phase4NativeEventBridge;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.network.ClientConnection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.Test;

final class M3PlayerSessionBridgeTest {
    @Test
    void partialPlayerSessionSnapshotsRetainEveryResourceAsItIsCreated() {
        java.util.Map<Long, M3PlayerSessionBridge.BoundPlayerSession<Object, Object, Object, Object>> sessions =
                new java.util.LinkedHashMap<>();
        Object server = new Object();
        Object player = new Object();
        Object connection = new Object();
        Object channel = new Object();
        long generation = 701;

        M3PlayerSessionBridge.rememberBoundSession(sessions, generation, server, player, null, null, false);
        var playerOnly = M3PlayerSessionBridge.restoreBoundSession(sessions, server, generation);
        assertSame(player, playerOnly.player());
        assertNull(playerOnly.connection());
        assertNull(playerOnly.channel());

        M3PlayerSessionBridge.rememberBoundSession(sessions, generation, server, player, connection, null, false);
        var connectionReady = M3PlayerSessionBridge.restoreBoundSession(sessions, server, generation);
        assertSame(player, connectionReady.player());
        assertSame(connection, connectionReady.connection());
        assertNull(connectionReady.channel());

        M3PlayerSessionBridge.rememberBoundSession(sessions, generation, server, player, connection, channel, false);
        var fullyBound = M3PlayerSessionBridge.restoreBoundSession(sessions, server, generation);
        assertSame(player, fullyBound.player());
        assertSame(connection, fullyBound.connection());
        assertSame(channel, fullyBound.channel());
        assertThrows(
                IllegalStateException.class,
                () -> M3PlayerSessionBridge.restoreBoundSession(sessions, new Object(), generation));
    }

    @Test
    void partialPlayerSessionSnapshotRejectsInvalidGenerationOrMissingServer() {
        java.util.Map<Long, M3PlayerSessionBridge.BoundPlayerSession<Object, Object, Object, Object>> sessions =
                new java.util.LinkedHashMap<>();

        M3PlayerSessionBridge.rememberBoundSession(sessions, 0, new Object(), new Object(), null, null, false);
        M3PlayerSessionBridge.rememberBoundSession(sessions, 702, null, new Object(), null, null, false);

        assertTrue(sessions.isEmpty());
    }

    @Test
    void serverStoppedRestoresAndRetriesFailedPartialPlayerSessionCleanup() throws Exception {
        String priorTickGate = System.getProperty("rsfabric.m3.tickGate");
        String priorDimensionSequence = System.getProperty("rsfabric.m3.testDimensionTravelSequence");
        System.setProperty("rsfabric.m3.tickGate", "true");
        System.clearProperty("rsfabric.m3.testDimensionTravelSequence");
        java.lang.reflect.Field boundServerField = bridgeField("boundServer");
        java.lang.reflect.Field boundGenerationField = bridgeField("boundGeneration");
        java.lang.reflect.Field boundPlayerField = bridgeField("boundPlayer");
        java.lang.reflect.Field boundConnectionField = bridgeField("boundConnection");
        java.lang.reflect.Field boundChannelField = bridgeField("boundChannel");
        java.lang.reflect.Field sessionsField = bridgeField("BOUND_SESSIONS");
        Object priorBoundServer = boundServerField.get(null);
        Object priorBoundGeneration = boundGenerationField.get(null);
        Object priorBoundPlayer = boundPlayerField.get(null);
        Object priorBoundConnection = boundConnectionField.get(null);
        Object priorBoundChannel = boundChannelField.get(null);
        Object priorDisconnectionHandled = bridgeField("boundConnectionDisconnectionHandled").get(null);
        @SuppressWarnings("unchecked")
        java.util.Map<Long, M3PlayerSessionBridge.BoundPlayerSession<
                        MinecraftServer, ServerPlayerEntity, ClientConnection, Object>> sessions =
                (java.util.Map<Long, M3PlayerSessionBridge.BoundPlayerSession<
                                MinecraftServer, ServerPlayerEntity, ClientConnection, Object>>) sessionsField.get(null);
        java.util.Map<Long, M3PlayerSessionBridge.BoundPlayerSession<
                        MinecraftServer, ServerPlayerEntity, ClientConnection, Object>> priorSessions =
                new java.util.LinkedHashMap<>(sessions);
        assertArrayEquals(new long[0], Phase4NativeEventBridge.m3PlayerSessionGenerations());

        long generation = System.currentTimeMillis() * 1_000 + 701;
        MinecraftServer server = (MinecraftServer) allocateServerSentinel();
        ClientConnection connection = (ClientConnection) allocateSentinel(ClientConnection.class);
        AtomicInteger firstFinishAttempts = new AtomicInteger();
        AtomicInteger terminalFinishAttempts = new AtomicInteger();
        String uuid = UUID.randomUUID().toString();
        try {
            sessions.clear();
            assertTrue(Phase4NativeEventBridge.openM3PlayerSession(generation, uuid, "Partial", "[]", "127.0.0.1"));

            setStatic(boundServerField, server);
            setStatic(boundGenerationField, generation);
            setStatic(boundPlayerField, null);
            setStatic(boundConnectionField, connection);
            setStatic(boundChannelField, null);
            setStatic(bridgeField("boundConnectionDisconnectionHandled"), false);
            M3PlayerSessionBridge.rememberBoundSession(
                    sessions, generation, server, null, connection, null, false);

            Throwable initialCleanupFailure = M3PlayerSessionBridge.close(
                    server,
                    "injected initial partial-bind cleanup failure",
                    false,
                    cleanupOperations(() -> {
                        firstFinishAttempts.incrementAndGet();
                        throw new IllegalStateException("injected first cleanup failure");
                    }));
            assertNotNull(initialCleanupFailure);
            assertEquals(1, firstFinishAttempts.get());
            var retained = M3PlayerSessionBridge.restoreBoundSession(sessions, server, generation);
            assertNotNull(retained);
            assertNull(retained.player());
            assertSame(connection, retained.connection());
            assertNull(retained.channel());

            // Match the state after a failed bind has unwound its active context.
            setStatic(boundGenerationField, 0L);
            setStatic(boundPlayerField, null);
            setStatic(boundConnectionField, null);
            setStatic(boundChannelField, null);
            assertEquals(0L, getStaticLong(boundGenerationField));
            assertNull(boundPlayerField.get(null));

            M3PlayerSessionBridge.serverStopped(server, stoppingGeneration -> {
                assertEquals(generation, stoppingGeneration);
                assertSame(server, getStatic(boundServerField));
                assertEquals(generation, getStaticLong(boundGenerationField));
                assertNull(getStatic(boundPlayerField));
                assertSame(connection, getStatic(boundConnectionField));
                assertNull(getStatic(boundChannelField));
                var restored = M3PlayerSessionBridge.restoreBoundSession(sessions, server, stoppingGeneration);
                assertNotNull(restored);
                assertNull(restored.player());
                assertSame(connection, restored.connection());
                return cleanupOperations(() -> {
                    terminalFinishAttempts.incrementAndGet();
                    assertTrue(M3PlayerSessionBridge.finishSessionGeneration(stoppingGeneration, -1, true));
                });
            });

            assertEquals(1, terminalFinishAttempts.get());
            assertTrue(sessions.isEmpty());
            assertArrayEquals(new long[0], Phase4NativeEventBridge.m3PlayerSessionGenerations());
            assertNull(boundServerField.get(null));
            assertEquals(0L, getStaticLong(boundGenerationField));
            assertNull(boundPlayerField.get(null));
        } finally {
            for (long openGeneration : Phase4NativeEventBridge.m3PlayerSessionGenerations()) {
                Phase4NativeEventBridge.finishM3PlayerSessionCloseAfterServerStop(openGeneration, -1);
            }
            sessions.clear();
            sessions.putAll(priorSessions);
            setStatic(boundServerField, priorBoundServer);
            setStatic(boundGenerationField, priorBoundGeneration);
            setStatic(boundPlayerField, priorBoundPlayer);
            setStatic(boundConnectionField, priorBoundConnection);
            setStatic(boundChannelField, priorBoundChannel);
            setStatic(bridgeField("boundConnectionDisconnectionHandled"), priorDisconnectionHandled);
            if (priorDimensionSequence == null) {
                System.clearProperty("rsfabric.m3.testDimensionTravelSequence");
            } else {
                System.setProperty("rsfabric.m3.testDimensionTravelSequence", priorDimensionSequence);
            }
            if (priorTickGate == null) {
                System.clearProperty("rsfabric.m3.tickGate");
            } else {
                System.setProperty("rsfabric.m3.tickGate", priorTickGate);
            }
        }
    }

    private static M3PlayerSessionCleanup.Operations cleanupOperations(CleanupFinish finish) {
        return new M3PlayerSessionCleanup.Operations() {
            @Override
            public void disconnect() {}

            @Override
            public void drainPendingTasks() {}

            @Override
            public void handleDisconnection() {}

            @Override
            public void removePlayer() {}

            @Override
            public void releaseChannel() {}

            @Override
            public void reportFailure(String message) {}

            @Override
            public void finishGeneration() throws Throwable {
                finish.run();
            }
        };
    }

    private static java.lang.reflect.Field bridgeField(String name) throws Exception {
        java.lang.reflect.Field field = M3PlayerSessionBridge.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void setStatic(java.lang.reflect.Field field, Object value) throws IllegalAccessException {
        field.set(null, value);
    }

    private static Object getStatic(java.lang.reflect.Field field) {
        try {
            return field.get(null);
        } catch (IllegalAccessException failure) {
            throw new AssertionError(failure);
        }
    }

    private static long getStaticLong(java.lang.reflect.Field field) {
        try {
            return field.getLong(null);
        } catch (IllegalAccessException failure) {
            throw new AssertionError(failure);
        }
    }

    private static Object allocateSentinel(Class<?> type) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        Object unsafe = singleton.get(null);
        return unsafeClass.getMethod("allocateInstance", Class.class).invoke(unsafe, type);
    }

    @FunctionalInterface
    private interface CleanupFinish {
        void run() throws Throwable;
    }

    @Test
    void serverStoppedRetiresEveryGenerationAndKeepsPendingWorldReceiptGate() throws Exception {
        String priorTickGate = System.getProperty("rsfabric.m3.tickGate");
        String priorDimensionSequence = System.getProperty("rsfabric.m3.testDimensionTravelSequence");
        java.lang.reflect.Field pendingReceiptServer =
                M3PlayerSessionBridge.class.getDeclaredField("actionReceiptPendingServer");
        pendingReceiptServer.setAccessible(true);
        Object priorPendingReceiptServer = pendingReceiptServer.get(null);
        System.setProperty("rsfabric.m3.tickGate", "true");
        System.clearProperty("rsfabric.m3.testDimensionTravelSequence");
        long ownerGeneration = System.currentTimeMillis() * 1_000;
        long siblingGeneration = ownerGeneration + 1;
        long tickSequence = ownerGeneration;
        byte[] siblingFrame = {2, 1, 2};
        try {
            assertTrue(Phase4NativeEventBridge.openM3PlayerSession(
                    ownerGeneration, UUID.randomUUID().toString(), "Owner", "[]", "127.0.0.1"));
            assertTrue(Phase4NativeEventBridge.openM3PlayerSession(
                    siblingGeneration, UUID.randomUUID().toString(), "Sibling", "[]", "127.0.0.1"));
            assertTrue(Phase4NativeEventBridge.beginM3PlayerActionDurabilityGate(ownerGeneration, tickSequence));
            assertTrue(Phase4NativeEventBridge.publishM3PlayerPacket(siblingGeneration, siblingFrame));
            assertTrue(Phase4NativeEventBridge.closeM3PlayerSession(ownerGeneration));
            assertFalse(Phase4NativeEventBridge.finishM3PlayerSessionClose(ownerGeneration, 0));
            assertNull(Phase4NativeEventBridge.pollM3PlayerPacket(siblingGeneration));

            // The synthetic callback has no server object. Give the unrelated pending-receipt guard
            // a distinct, unused server identity so the real SERVER_STOPPED method reaches cleanup.
            pendingReceiptServer.set(null, allocateServerSentinel());
            try {
                M3PlayerSessionBridge.serverStopped(null);
            } finally {
                pendingReceiptServer.set(null, priorPendingReceiptServer);
            }

            assertArrayEquals(new long[0], Phase4NativeEventBridge.m3PlayerSessionGenerations());
            assertEquals(-1, Phase4NativeEventBridge.m3PlayerSessionClosedPlayerCount(ownerGeneration));
            assertEquals(-1, Phase4NativeEventBridge.m3PlayerSessionClosedPlayerCount(siblingGeneration));
            assertFalse(Phase4NativeEventBridge.releaseM3PlayerActionDurabilityGate(
                    ownerGeneration, tickSequence + 1));
            assertTrue(Phase4NativeEventBridge.releaseM3PlayerActionDurabilityGate(
                    ownerGeneration, tickSequence));
        } finally {
            pendingReceiptServer.set(null, priorPendingReceiptServer);
            for (long generation : Phase4NativeEventBridge.m3PlayerSessionGenerations()) {
                Phase4NativeEventBridge.finishM3PlayerSessionCloseAfterServerStop(generation, 0);
            }
            Phase4NativeEventBridge.releaseM3PlayerActionDurabilityGate(ownerGeneration, tickSequence);
            if (priorTickGate == null) {
                System.clearProperty("rsfabric.m3.tickGate");
            } else {
                System.setProperty("rsfabric.m3.tickGate", priorTickGate);
            }
            if (priorDimensionSequence == null) {
                System.clearProperty("rsfabric.m3.testDimensionTravelSequence");
            } else {
                System.setProperty("rsfabric.m3.testDimensionTravelSequence", priorDimensionSequence);
            }
        }
    }

    private static Object allocateServerSentinel() throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        Object unsafe = singleton.get(null);
        return unsafeClass
                .getMethod("allocateInstance", Class.class)
                .invoke(unsafe, net.minecraft.server.dedicated.MinecraftDedicatedServer.class);
    }

    @Test
    void terminalSessionCloseRetiresOnlyItsGenerationAndPreservesWorldGate() throws Exception {
        String priorTickGate = System.getProperty("rsfabric.m3.tickGate");
        System.setProperty("rsfabric.m3.tickGate", "true");
        long ownerGeneration = System.currentTimeMillis() * 1_000;
        long siblingGeneration = ownerGeneration + 1;
        long tickSequence = ownerGeneration;
        String ownerUuid = UUID.randomUUID().toString();
        String siblingUuid = UUID.randomUUID().toString();
        byte[] siblingFrame = {2, 1, 2};
        CompletableFuture<Void> pendingDurability = new CompletableFuture<>();
        pendingDurability.whenComplete((ignored, failure) -> {
            if (failure != null) {
                Phase4NativeEventBridge.failM3PlayerSession(ownerGeneration, failure.getMessage());
            }
        });
        try {
            assertTrue(Phase4NativeEventBridge.openM3PlayerSession(
                    ownerGeneration, ownerUuid, "Owner", "[]", "127.0.0.1"));
            assertTrue(Phase4NativeEventBridge.openM3PlayerSession(
                    siblingGeneration, siblingUuid, "Sibling", "[]", "127.0.0.1"));
            assertTrue(Phase4NativeEventBridge.beginM3PlayerActionDurabilityGate(ownerGeneration, tickSequence));
            assertTrue(Phase4NativeEventBridge.publishM3PlayerPacket(siblingGeneration, siblingFrame));
            assertTrue(Phase4NativeEventBridge.closeM3PlayerSession(ownerGeneration));

            assertFalse(M3PlayerSessionBridge.finishSessionGeneration(ownerGeneration, 0, false));
            assertTrue(M3PlayerSessionBridge.finishSessionGeneration(ownerGeneration, 0, true));
            assertEquals(0, Phase4NativeEventBridge.m3PlayerSessionClosedPlayerCount(ownerGeneration));
            pendingDurability.completeExceptionally(new IllegalStateException("late playerdata worker failure"));
            assertNull(Phase4NativeEventBridge.m3PlayerSessionFailure(siblingGeneration));
            assertFalse(Phase4NativeEventBridge.releaseM3PlayerActionDurabilityGate(
                    ownerGeneration, tickSequence + 1));
            assertNull(Phase4NativeEventBridge.pollM3PlayerPacket(siblingGeneration));

            assertTrue(Phase4NativeEventBridge.releaseM3PlayerActionDurabilityGate(ownerGeneration, tickSequence));
            assertArrayEquals(siblingFrame, Phase4NativeEventBridge.pollM3PlayerPacket(siblingGeneration));
            assertTrue(M3PlayerSessionBridge.finishSessionGeneration(siblingGeneration, 0, true));
            assertEquals(0, Phase4NativeEventBridge.m3PlayerSessionClosedPlayerCount(siblingGeneration));
        } finally {
            if (priorTickGate == null) {
                System.clearProperty("rsfabric.m3.tickGate");
            } else {
                System.setProperty("rsfabric.m3.tickGate", priorTickGate);
            }
        }
    }

    @Test
    void exactDurableReceiptReleasesAJavaFallbackBaselineAfterItsTickStateWasCleared() throws Exception {
        try (ArmedGate gate = new ArmedGate(false)) {
            M3PlayerSessionBridge.releaseDurablePlayerActionOutbound(gate.server, gate.candidate);

            assertNull(Phase4NativeEventBridge.m3PlayerSessionFailure(gate.generation));
            assertNull(bridgeField("pendingDurableOutboundCandidate").get(null));
            assertArrayEquals(gate.siblingFrame, Phase4NativeEventBridge.pollM3PlayerPacket(gate.sibling));
        }
    }

    @Test
    void durableReceiptWithAnotherRevisionNeverOpensTheGate() throws Exception {
        try (ArmedGate gate = new ArmedGate(false)) {
            gate.assertQuarantinedWithoutRelease(gate.snapshot(3, "minecraft:gold_block", 2091));
        }
    }

    @Test
    void durableReceiptWithAnotherDigestNeverOpensTheGate() throws Exception {
        try (ArmedGate gate = new ArmedGate(false)) {
            M3WorldCommitPersistentState.Snapshot receipt = gate.snapshot(2, "minecraft:stone", 1);
            assertNotEquals(gate.candidate.digest(), receipt.digest());
            gate.assertQuarantinedWithoutRelease(receipt);
        }
    }

    @Test
    void durableReceiptFromAnotherSessionNeverOpensTheGate() throws Exception {
        try (ArmedGate gate = new ArmedGate(true)) {
            // Only the session named by the playerdata transition differs from the armed candidate.
            gate.assertQuarantinedWithoutRelease(gate.callbackSnapshot(gate.generation + 1));
        }
    }

    @Test
    void closeDuringAJavaFallbackDurableCommitDefersAndThenCompletes() throws Exception {
        try (ArmedGate gate = new ArmedGate(false)) {
            assertTrue(Phase4NativeEventBridge.closeM3PlayerSession(gate.generation));

            gate.serviceDeferredTick();

            assertNull(Phase4NativeEventBridge.m3PlayerSessionFailure(gate.generation));
            assertTrue((Boolean) bridgeField("closeRequestedDuringDurableCommitIo").get(null));
            assertTrue(gate.serverRunning());

            M3PlayerSessionBridge.releaseDurablePlayerActionOutbound(gate.server, gate.candidate);

            assertEquals(0, Phase4NativeEventBridge.m3PlayerSessionClosedPlayerCount(gate.generation));
            assertTrue(gate.serverRunning());
        }
    }

    @Test
    void closeWithAPlayerDataReadbackForAnotherTickThanTheArmedActionIsRefused() throws Exception {
        try (ArmedGate gate = new ArmedGate(false)) {
            gate.pendPlayerDataReadback(gate.candidate.sequence() + 1);
            assertTrue(Phase4NativeEventBridge.closeM3PlayerSession(gate.generation));

            gate.serviceDeferredTick();

            assertEquals(
                    "IllegalStateException: Rust requested player close while the pending durable action "
                            + "identity was incomplete",
                    Phase4NativeEventBridge.m3PlayerSessionFailure(gate.generation));
            assertFalse(gate.serverRunning());
        }
    }

    /**
     * A Java-fallback action armed behind its durable gate, after the snapshot tick cleared its
     * fallback flags, with one frame of another session held behind the same gate.
     */
    private static final class ArmedGate implements AutoCloseable {
        private static long lastGeneration;

        final long generation = Math.max(lastGeneration + 10, System.currentTimeMillis() * 1_000 + 900);
        final long sibling = generation + 1;
        final byte[] siblingFrame = {2, 1, 2};
        final MinecraftServer server;
        final M3PlayerActionTransaction transaction;
        final M3WorldCommitPersistentState.Snapshot candidate;
        private final UUID uuid = UUID.randomUUID();
        private final UUID worldId = UUID.randomUUID();
        private final UUID epoch = UUID.randomUUID();
        private final UUID tickKey = UUID.randomUUID();
        private final UUID actionKey = UUID.randomUUID();
        private final java.util.Map<String, Object> prior = new java.util.LinkedHashMap<>();
        private final String priorTickGate = System.getProperty("rsfabric.m3.tickGate");

        ArmedGate(boolean inventoryCallback) throws Exception {
            lastGeneration = generation;
            transaction = M3PlayerActionTransaction.decode(
                    "RSFM|2|763|" + worldId + "|" + epoch + "|2|" + actionKey + "|" + generation + "|" + uuid
                            + "|minecraft:overworld|-16|70|32|up|1|stop|2|minecraft:glass|minecraft:air|2000|30000",
                    worldId.toString(),
                    epoch.toString(),
                    generation,
                    uuid,
                    new PlayerActionC2SPacket(
                            PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK,
                            new BlockPos(-16, 70, 32),
                            Direction.UP,
                            2));
            // The second same-cell fallback breaks the Gold block the first one left behind.
            candidate = inventoryCallback ? callbackSnapshot(generation) : snapshot(2, "minecraft:gold_block", 2091);
            server = (MinecraftServer) allocateServerSentinel();
            setServerField("serverThread", server, Thread.currentThread());
            setServerField("running", server, true);
            Object players = allocateSentinel(net.minecraft.server.dedicated.DedicatedPlayerManager.class);
            var playerList = net.minecraft.server.PlayerManager.class.getDeclaredField("players");
            playerList.setAccessible(true);
            playerList.set(players, new java.util.ArrayList<>());
            setServerField("playerManager", server, players);

            System.setProperty("rsfabric.m3.tickGate", "true");
            assertTrue(Phase4NativeEventBridge.openM3PlayerSession(
                    generation, uuid.toString(), "Fallback", "[]", "127.0.0.1"));
            assertTrue(Phase4NativeEventBridge.openM3PlayerSession(
                    sibling, UUID.randomUUID().toString(), "Sibling", "[]", "127.0.0.1"));
            assertTrue(Phase4NativeEventBridge.beginM3PlayerActionDurabilityGate(generation, generation));
            assertTrue(Phase4NativeEventBridge.publishM3PlayerPacket(sibling, siblingFrame));
            set("boundServer", server);
            set("boundGeneration", generation);
            set("boundPlayer", null);
            set("boundConnection", null);
            set("boundChannel", null);
            set("pendingDurableOutboundTransaction", transaction);
            set("pendingDurableOutboundCandidate", candidate);
            set("pendingJavaFallbackAction", false);
            set("pendingJavaFallbackReason", null);
            set("pendingInventoryCallbackPlayerDataIo", null);
            set("closeRequestedDuringDurableCommitIo", false);
        }

        M3WorldCommitPersistentState.Snapshot snapshot(long revision, String before, int beforeStateId) {
            return M3WorldCommitPersistentState.Snapshot.create(
                    worldId, epoch, tickKey, generation, revision, "minecraft:overworld",
                    -16, 70, 32, before, beforeStateId, "minecraft:air", 0);
        }

        M3WorldCommitPersistentState.Snapshot callbackSnapshot(long sessionGeneration) {
            return M3WorldCommitPersistentState.Snapshot.createWithPlayerInventoryTransition(
                    worldId, epoch, tickKey, generation, 2, "minecraft:overworld",
                    -16, 70, 32, "minecraft:glass", 519, "minecraft:air", 0,
                    new M3WorldCommitPersistentState.PlayerInventoryTransition(
                            2, actionKey, sessionGeneration, uuid,
                            M3PlayerInventoryCallbackReceipt.VERSION,
                            M3PlayerInventoryCallbackReceipt.CALLBACK_ID,
                            M3PlayerInventoryCallbackReceipt.DOMAIN_ID,
                            M3PlayerInventoryCallbackReceipt.SLOT,
                            "minecraft:air", 0, "minecraft:diamond", 1));
        }

        void assertQuarantinedWithoutRelease(M3WorldCommitPersistentState.Snapshot receipt) throws Exception {
            assertThrows(
                    IllegalStateException.class,
                    () -> M3PlayerSessionBridge.releaseDurablePlayerActionOutbound(server, receipt));

            assertEquals(
                    "durable player-action outbound gate rejected: "
                            + "durable-receipt-does-not-match-pending-player-action-gate",
                    Phase4NativeEventBridge.m3PlayerSessionFailure(generation));
            assertNull(bridgeField("pendingDurableOutboundTransaction").get(null));
            assertNull(bridgeField("pendingDurableOutboundCandidate").get(null));
            assertNull(Phase4NativeEventBridge.pollM3PlayerPacket(sibling), "the world gate stays closed");
            assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
            assertFalse(serverRunning());
        }

        void serviceDeferredTick() throws Exception {
            var method = M3PlayerSessionBridge.class.getDeclaredMethod(
                    "serviceKeepAliveForBoundSession", MinecraftServer.class, long.class);
            method.setAccessible(true);
            method.invoke(null, server, generation);
        }

        void pendPlayerDataReadback(long tickSequence) throws Exception {
            Object expected = construct("PendingInventoryCallbackPlayerDataReadback", server, tickSequence, transaction);
            set(
                    "pendingInventoryCallbackPlayerDataIo",
                    construct("PendingInventoryCallbackPlayerDataIo", expected, new CompletableFuture<>()));
        }

        boolean serverRunning() throws Exception {
            var running = MinecraftServer.class.getDeclaredField("running");
            running.setAccessible(true);
            return running.getBoolean(server);
        }

        private static Object construct(String record, Object... arguments) throws Exception {
            Class<?> type = Class.forName(M3PlayerSessionBridge.class.getName() + "$" + record);
            var constructor = type.getDeclaredConstructors()[0];
            constructor.setAccessible(true);
            return constructor.newInstance(arguments);
        }

        private static void setServerField(String name, MinecraftServer server, Object value) throws Exception {
            var field = MinecraftServer.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(server, value);
        }

        private void set(String name, Object value) throws Exception {
            var field = bridgeField(name);
            if (!prior.containsKey(name)) {
                prior.put(name, field.get(null));
            }
            field.set(null, value);
        }

        @Override
        public void close() throws Exception {
            for (var entry : prior.entrySet()) {
                bridgeField(entry.getKey()).set(null, entry.getValue());
            }
            Phase4NativeEventBridge.releaseM3PlayerActionDurabilityGate(generation, generation);
            for (long session : new long[] {generation, sibling}) {
                Phase4NativeEventBridge.finishM3PlayerSessionCloseAfterServerStop(session, 0);
                Phase4NativeEventBridge.m3PlayerSessionClosedPlayerCount(session);
            }
            if (priorTickGate == null) {
                System.clearProperty("rsfabric.m3.tickGate");
            } else {
                System.setProperty("rsfabric.m3.tickGate", priorTickGate);
            }
        }
    }

    @Test
    void worldCommitDispatchDistinguishesNoReservationFromFailure() {
        assertEquals(0, M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(0L));
        assertEquals(17, M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(17L));
        assertThrows(
                IllegalStateException.class,
                () -> M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(-1L));
        assertThrows(
                IllegalStateException.class,
                () -> M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(Boolean.TRUE));
        assertThrows(
                IllegalStateException.class,
                () -> M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(null));
    }

    @Test
    void sameCellJavaFallbackToolIsAcceptedOnlyForItsExactOptInFixture() {
        assertTrue(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                true, 0, "minecraft:diamond_pickaxe", 1, true));
        assertFalse(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                false, 0, "minecraft:diamond_pickaxe", 1, true));
        assertFalse(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                true, 1, "minecraft:diamond_pickaxe", 1, true));
        assertFalse(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                true, 0, "minecraft:iron_pickaxe", 1, true));
        assertFalse(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                true, 0, "minecraft:diamond_pickaxe", 2, true));
        assertFalse(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                true, 0, "minecraft:diamond_pickaxe", 1, false));
    }

    @Test
    void transactionReceiptProbePublishesAbortAcknowledgementsIndependentOfDurability() {
        for (long operationSequence : new long[] {1, 2}) {
            assertTrue(M3PlayerSessionBridge.shouldAcknowledgeAbortConsumption(true, true),
                    "transaction ABORT " + operationSequence + " must release the Rust mailbox barrier");
        }
        assertFalse(M3PlayerSessionBridge.shouldAcknowledgeAbortConsumption(false, true));
        assertFalse(M3PlayerSessionBridge.shouldAcknowledgeAbortConsumption(true, false));
    }

    @Test
    void completedActionPacketsResetOnlyAtTheNextSerializedSessionGeneration() {
        assertTrue(M3PlayerSessionBridge.shouldResetCompletedPlayerActionPacketsForNextGeneration(
                true, 1, 2, 1, 1, true, false));
        assertFalse(M3PlayerSessionBridge.shouldResetCompletedPlayerActionPacketsForNextGeneration(
                true, 1, 2, 0, 0, false, false), "a consumed ABORT already cleared the active counters");
        assertFalse(M3PlayerSessionBridge.shouldResetCompletedPlayerActionPacketsForNextGeneration(
                true, 1, 2, 1, 0, false, true), "an incomplete predecessor must not be discarded");
        assertFalse(M3PlayerSessionBridge.shouldResetCompletedPlayerActionPacketsForNextGeneration(
                true, 1, 3, 1, 1, true, false), "session generations must remain consecutive");
        assertFalse(M3PlayerSessionBridge.shouldResetCompletedPlayerActionPacketsForNextGeneration(
                false, 1, 2, 1, 1, true, false), "ordinary single-session actions must keep their counters");
    }

    @Test
    void promotedAirTargetCanOnlyBeHeldForItsExactGlassBreakAbort() {
        assertTrue(M3PlayerSessionBridge.isSafeAirTargetStartForAbortOnly(
                true, true, true, 0, true, true, true));
        assertFalse(M3PlayerSessionBridge.isSafeAirTargetStartForAbortOnly(
                false, true, true, 0, true, true, true), "non-transaction packets do not carry a Rust permit");
        assertFalse(M3PlayerSessionBridge.isSafeAirTargetStartForAbortOnly(
                true, false, true, 0, true, true, true), "only START can be held for a later ABORT");
        assertFalse(M3PlayerSessionBridge.isSafeAirTargetStartForAbortOnly(
                true, true, false, 519, true, true, true), "non-Air baselines use their normal admission path");
        assertFalse(M3PlayerSessionBridge.isSafeAirTargetStartForAbortOnly(
                true, true, true, 1, true, true, true), "Air must retain its exact state ID");
        assertFalse(M3PlayerSessionBridge.isSafeAirTargetStartForAbortOnly(
                true, true, true, 0, false, true, true), "unknown or non-Glass actions are not admitted");
        assertFalse(M3PlayerSessionBridge.isSafeAirTargetStartForAbortOnly(
                true, true, true, 0, true, false, true), "ineligible players cannot own an action");
        assertFalse(M3PlayerSessionBridge.isSafeAirTargetStartForAbortOnly(
                true, true, true, 0, true, true, false), "the live Rust world owner must be present");
    }

    @Test
    void onlyAnExactAbortOnlyAirStartMayMissTheCurrentViewRay() {
        assertFalse(M3PlayerSessionBridge.shouldRejectPlayerActionViewTarget(false, false));
        assertTrue(M3PlayerSessionBridge.shouldRejectPlayerActionViewTarget(true, false));
        assertFalse(M3PlayerSessionBridge.shouldRejectPlayerActionViewTarget(true, true));
    }

    @Test
    void callbackInterestTracksOnlyPhasesThatCanRunDuringASuccessfulBreak() {
        assertEquals("BEFORE", M3PlayerSessionBridge.playerBlockBreakCallbackEventName(PlayerBlockBreakEvents.BEFORE));
        assertEquals("AFTER", M3PlayerSessionBridge.playerBlockBreakCallbackEventName(PlayerBlockBreakEvents.AFTER));
        assertNull(M3PlayerSessionBridge.playerBlockBreakCallbackEventName(PlayerBlockBreakEvents.CANCELED));
        assertNull(M3PlayerSessionBridge.playerBlockBreakCallbackEventName(new Object()));
    }

    @Test
    void repeatBreakAllowsOneStockCanceledRegistrationOnlyAfterServerStartingSeal() {
        net.minecraft.util.Identifier defaultPhase = net.fabricmc.fabric.api.event.Event.DEFAULT_PHASE;
        net.minecraft.util.Identifier nonDefaultPhase = new net.minecraft.util.Identifier("rsfabric:test");
        try {
            latchRepeatBreakForTest(true, false, false);
            assertTrue(dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched());
            assertFalse(M3PlayerSessionBridge.repeatProfileForbidsBlockBreakCallbackRegistration(
                    true, PlayerBlockBreakEvents.CANCELED));
            assertTrue(M3PlayerSessionBridge.repeatProfileForbidsBlockBreakCallbackRegistration(
                    true, PlayerBlockBreakEvents.BEFORE));
            assertTrue(M3PlayerSessionBridge.repeatProfileForbidsBlockBreakCallbackRegistration(
                    true, PlayerBlockBreakEvents.AFTER));

            M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                    PlayerBlockBreakEvents.CANCELED, defaultPhase, null);
            assertFalse(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(false));
            dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin.sealRepeatBreakStartupWindow();
            assertTrue(dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin.m3RepeatBreakStartupWindowSealed());
            assertTrue(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(false));
            assertThrows(IllegalStateException.class, () ->
                    M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                            PlayerBlockBreakEvents.CANCELED, defaultPhase, null));
            assertFalse(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(false));
            assertTrue(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(true));

            latchRepeatBreakForTest(true, false, false);
            assertThrows(IllegalStateException.class, () ->
                    M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                            PlayerBlockBreakEvents.CANCELED, nonDefaultPhase, null));
            dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin.sealRepeatBreakStartupWindow();
            assertFalse(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(false));

            latchRepeatBreakForTest(true, false, false);
            dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin.sealRepeatBreakStartupWindow();
            assertFalse(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(false));
            assertTrue(dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin.m3RepeatBreakCallbackRegistrationRefused());

            latchRepeatBreakForTest(true, false, false);
            assertThrows(IllegalStateException.class, () ->
                    M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                            PlayerBlockBreakEvents.BEFORE, defaultPhase, null));
            assertThrows(IllegalStateException.class, () ->
                    M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                            PlayerBlockBreakEvents.AFTER, defaultPhase, null));

            latchRepeatBreakForTest(false, false, false);
            M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                    PlayerBlockBreakEvents.CANCELED, defaultPhase, null);
            assertFalse(dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin.m3RepeatBreakCallbackRegistrationRefused());
        } finally {
            latchRepeatBreakForTest(false, false, false);
        }
    }

    @Test
    void repeatBreakNeverReplansCallbackFallbackButLegacyProfilesKeepTheirPath() {
        assertFalse(M3PlayerSessionBridge.allowsPlayerBreakCallbackFallbackReplan(true, true));
        assertFalse(M3PlayerSessionBridge.allowsPlayerBreakCallbackFallbackReplan(true, false));
        assertTrue(M3PlayerSessionBridge.allowsPlayerBreakCallbackFallbackReplan(false, true));
        assertFalse(M3PlayerSessionBridge.allowsPlayerBreakCallbackFallbackReplan(false, false));
    }

    @Test
    void repeatAbortWithoutPermitFailsClosedOnlyForAnActiveRepeatOperation() {
        assertFalse(M3PlayerSessionBridge.repeatAbortWithoutPermitRequiresActiveOperation(
                true, false, false, false, false));
        assertTrue(M3PlayerSessionBridge.repeatAbortWithoutPermitRequiresActiveOperation(
                true, true, false, false, false));
        assertTrue(M3PlayerSessionBridge.repeatAbortWithoutPermitRequiresActiveOperation(
                true, false, true, false, false));
        assertTrue(M3PlayerSessionBridge.repeatAbortWithoutPermitRequiresActiveOperation(
                true, false, false, true, false));
        assertTrue(M3PlayerSessionBridge.repeatAbortWithoutPermitRequiresActiveOperation(
                true, false, false, false, true));
        assertFalse(M3PlayerSessionBridge.repeatAbortWithoutPermitRequiresActiveOperation(
                false, true, true, true, true));
    }

    @Test
    void repeatAbortSkipsWorldTargetChecksWithoutChangingLegacyAbort() {
        assertTrue(M3PlayerSessionBridge.repeatAbortSkipsWorldTargetChecks(true, true));
        assertFalse(M3PlayerSessionBridge.repeatAbortSkipsWorldTargetChecks(true, false));
        assertFalse(M3PlayerSessionBridge.repeatAbortSkipsWorldTargetChecks(false, true));
        assertFalse(M3PlayerSessionBridge.repeatAbortSkipsWorldTargetChecks(false, false));
    }

    @Test
    void fabricAfterRepeatRequiresTheExactListenerBeforeTheSeal() throws ReflectiveOperationException {
        var defaultPhase = net.fabricmc.fabric.api.event.Event.DEFAULT_PHASE;
        var wrongPhase = new net.minecraft.util.Identifier("rsfabric:test");
        var field = M3PlayerSessionBridge.class.getDeclaredField("FABRIC_BLOCK_BREAK_LISTENER");
        field.setAccessible(true);
        Object approvedListener = field.get(null);
        PlayerBlockBreakEvents.After unknownListener = (world, player, position, state, entity) -> {};
        var after = PlayerBlockBreakEvents.AFTER;
        try {
            latchRepeatBreakForTest(true, true, true);
            M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                    PlayerBlockBreakEvents.CANCELED, defaultPhase, null);
            M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                    after, defaultPhase, approvedListener);
            assertFalse(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(false));
            dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin.sealRepeatBreakStartupWindow();
            assertTrue(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(false));
            assertThrows(IllegalStateException.class, () ->
                    M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                            after, defaultPhase, approvedListener));
            assertFalse(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(false));

            latchRepeatBreakForTest(true, true, true);
            assertThrows(IllegalStateException.class, () ->
                    M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                            after, defaultPhase, unknownListener));
            assertThrows(IllegalStateException.class, () ->
                    M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                            after, wrongPhase, approvedListener));
            dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin.sealRepeatBreakStartupWindow();
            assertFalse(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(false));
            assertTrue(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(true));

            latchRepeatBreakForTest(true, true, true);
            M3PlayerSessionBridge.rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
                    PlayerBlockBreakEvents.CANCELED, defaultPhase, null);
            dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin.sealRepeatBreakStartupWindow();
            assertFalse(M3PlayerSessionBridge.repeatBreakActionAdmissionAllowed(false));
        } finally {
            latchRepeatBreakForTest(false, false, false);
        }
    }

    private static void latchRepeatBreakForTest(
            boolean repeatAction, boolean callbackProbe, boolean knownFabricAfter) {
        String repeatProperty = "rsfabric.m3.playerActionRepeat";
        String callbackProperty = "rsfabric.m3.playerFabricModMutationProbe";
        String knownAfterProperty = "rsfabric.m3.playerActionRepeatKnownFabricAfter";
        String priorRepeat = System.getProperty(repeatProperty);
        String priorCallback = System.getProperty(callbackProperty);
        String priorKnownAfter = System.getProperty(knownAfterProperty);
        try {
            if (repeatAction) System.setProperty(repeatProperty, "true");
            else System.clearProperty(repeatProperty);
            if (callbackProbe) System.setProperty(callbackProperty, "true");
            else System.clearProperty(callbackProperty);
            if (knownFabricAfter) System.setProperty(knownAfterProperty, "true");
            else System.clearProperty(knownAfterProperty);
            new dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin()
                    .onLoad("dev.rsfabric.frontend.mixin");
        } finally {
            if (priorRepeat == null) System.clearProperty(repeatProperty);
            else System.setProperty(repeatProperty, priorRepeat);
            if (priorCallback == null) System.clearProperty(callbackProperty);
            else System.setProperty(callbackProperty, priorCallback);
            if (priorKnownAfter == null) System.clearProperty(knownAfterProperty);
            else System.setProperty(knownAfterProperty, priorKnownAfter);
        }
    }

}

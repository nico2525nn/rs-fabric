package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class Phase4NativeEventBridgeTest {
    @Test
    void m3SnapshotAdmissionValidatesGlassBreakPlacementAndJavaFallbackReceiptsSeparately() {
        String idempotencyKey = "00000000-0000-0000-0000-000000000003";
        assertTrue(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                0, 0, "", 0, 0, "", -1));
        assertTrue(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                1, 1, idempotencyKey, 1, 2, "minecraft:glass", 519));
        assertFalse(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                1, 1, idempotencyKey, 1, 1, "minecraft:glass", 519));
        assertTrue(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                2, 1, idempotencyKey, 1, 1, "minecraft:air", 0));
        assertFalse(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                2, 1, idempotencyKey, 1, 2, "minecraft:air", 0));
        assertFalse(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                2, 1, idempotencyKey, 1, 1, "minecraft:glass", 519));
        assertTrue(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                3, 1, idempotencyKey, 5, 6, "minecraft:gold_block", 2091));
        assertFalse(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                3, 1, idempotencyKey, 5, 5, "minecraft:gold_block", 2091));
        assertFalse(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                3, 1, idempotencyKey, 5, 6, "minecraft:glass", 519));
        assertFalse(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                3, 1, idempotencyKey, 5, 6, "minecraft:air", 0));
        assertTrue(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                4, 2, idempotencyKey, 7, 8, "minecraft:glass", 519));
        assertFalse(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                4, 2, idempotencyKey, 7, 7, "minecraft:glass", 519));
        assertFalse(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                4, 2, idempotencyKey, 7, 8, "minecraft:stone", 1));
        assertFalse(Phase4NativeEventBridge.validM3PlayerActionReceipt(
                4, 2, idempotencyKey, 7, 8, "minecraft:air", 0));

        assertTrue(Phase4NativeEventBridge.validM3PlayerInventoryCallbackReceipt(
                0, "", "", 0, "", 0, "", 0));
        assertTrue(Phase4NativeEventBridge.validM3PlayerInventoryCallbackReceipt(
                1,
                "rsfabric_m3_inventory_probe:player_block_break_after",
                "player_inventory",
                0,
                "minecraft:air",
                0,
                "minecraft:diamond",
                1));
        assertTrue(Phase4NativeEventBridge.validM3PlayerInventoryCallbackReceipt(
                2,
                "minecraft:vanilla_block_placement",
                "player_inventory",
                0,
                "minecraft:stone",
                1,
                "minecraft:air",
                0));
        assertFalse(Phase4NativeEventBridge.validM3PlayerInventoryCallbackReceipt(
                2,
                "minecraft:vanilla_block_placement",
                "player_inventory",
                0,
                "minecraft:stone",
                1,
                "minecraft:stone",
                1));

        assertTrue(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(0, 0));
        assertTrue(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(1, 0));
        assertTrue(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(1, 1));
        assertTrue(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(2, 2));
        assertTrue(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(3, 0));
        assertTrue(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(4, 0));
        assertFalse(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(0, 2));
        assertFalse(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(1, 2));
        assertFalse(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(2, 0));
        assertFalse(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(2, 1));
        assertFalse(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(3, 1));
        assertFalse(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(3, 2));
        assertFalse(Phase4NativeEventBridge.validM3ActionInventoryReceiptPair(4, 1));
    }

    @Test
    void installedM3ListenerRequiresTheExactLoopbackEndpoint() throws Exception {
        InetAddress expected = InetAddress.getByName("127.0.0.1");
        assertEquals(
                "127.0.0.1:25566",
                Phase4NativeEventBridge.requireM3LoopbackBindAddress(
                        new InetSocketAddress(expected, 25566), expected, 25566));
        assertThrows(
                SecurityException.class,
                () -> Phase4NativeEventBridge.requireM3LoopbackBindAddress(
                        new InetSocketAddress("0.0.0.0", 25566), expected, 25566));
        assertThrows(
                SecurityException.class,
                () -> Phase4NativeEventBridge.requireM3LoopbackBindAddress(
                        new InetSocketAddress("192.0.2.10", 25566), expected, 25566));
        assertThrows(
                SecurityException.class,
                () -> Phase4NativeEventBridge.requireM3LoopbackBindAddress(
                        new InetSocketAddress(expected, 25567), expected, 25566));
    }

    @Test
    void installedM3PropertiesLoadFromTheAuthorizedSnapshotAfterDiskReplacement(@TempDir Path directory)
            throws Exception {
        Path propertiesPath = directory.resolve("server.properties");
        byte[] authorized =
                "server-ip=127.0.0.1\nserver-port=25566\nonline-mode=false\nenable-rcon=false\nenable-query=false\n"
                        .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        Files.writeString(
                propertiesPath,
                "server-ip=0.0.0.0\nserver-port=25566\nonline-mode=false\nenable-rcon=true\nenable-query=true\n",
                java.nio.charset.StandardCharsets.ISO_8859_1);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(authorized));
        M3PlayerSessionAuthorization authorization = new M3PlayerSessionAuthorization(
                "127.0.0.1", 25566, false, digest, propertiesPath.toString(), authorized);

        Properties loaded = authorization.loadProperties(propertiesPath);

        assertEquals("127.0.0.1", loaded.getProperty("server-ip"));
        assertEquals("false", loaded.getProperty("enable-rcon"));
        assertEquals("false", loaded.getProperty("enable-query"));
        assertThrows(
                SecurityException.class,
                () -> authorization.loadProperties(directory.resolve("other/server.properties")));
    }

    @Test
    void installedM3PropertiesSnapshotMatchesMinecraftUtf8AndLegacyFallback(@TempDir Path directory)
            throws Exception {
        byte[] utf8 = ("level-name=東京\n"
                        + "server-ip=0:0:0:0:0:0:0:1\n"
                        + "server-port=25566\n"
                        + "online-mode=false\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        M3PlayerSessionAuthorization utf8Authorization = new M3PlayerSessionAuthorization(
                "::1",
                25566,
                false,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(utf8)),
                directory.resolve("utf8/server.properties").toString(),
                utf8);
        assertEquals("東京", utf8Authorization.loadProperties(directory.resolve("utf8/server.properties"))
                .getProperty("level-name"));

        byte[] legacyPrefix = "level-name=".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] legacySuffix = (
                        "\nserver-ip=127.0.0.1\nserver-port=25566\nonline-mode=false\n")
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] legacy = new byte[legacyPrefix.length + 1 + legacySuffix.length];
        System.arraycopy(legacyPrefix, 0, legacy, 0, legacyPrefix.length);
        legacy[legacyPrefix.length] = (byte) 0xff;
        System.arraycopy(legacySuffix, 0, legacy, legacyPrefix.length + 1, legacySuffix.length);
        M3PlayerSessionAuthorization legacyAuthorization = new M3PlayerSessionAuthorization(
                "127.0.0.1",
                25566,
                false,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(legacy)),
                directory.resolve("legacy/server.properties").toString(),
                legacy);
        assertEquals(
                "\u00ff",
                legacyAuthorization.loadProperties(directory.resolve("legacy/server.properties"))
                        .getProperty("level-name"));
    }

    @Test
    void installedM3AuthorizationPinsOnlineModeForRustAuthenticatedPlayerSessions(@TempDir Path directory)
            throws Exception {
        Path propertiesPath = directory.resolve("online-server.properties");
        byte[] online =
                "server-ip=127.0.0.1\nserver-port=25566\nonline-mode=true\nenable-rcon=false\nenable-query=false\n"
                        .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(online));
        M3PlayerSessionAuthorization authorization = new M3PlayerSessionAuthorization(
                "127.0.0.1", 25566, true, digest, propertiesPath.toString(), online);

        assertTrue(authorization.expectedOnlineMode());
        assertEquals("true", authorization.loadProperties(propertiesPath).getProperty("online-mode"));
        assertThrows(
                SecurityException.class,
                () -> new M3PlayerSessionAuthorization(
                        "127.0.0.1", 25566, false, digest, propertiesPath.toString(), online));
    }

    @Test
    void installedM3AuthorizationCannotBeDisabledByChangingTheJvmProperty(@TempDir Path directory)
            throws Exception {
        Field field = Phase4NativeEventBridge.class.getDeclaredField("M3_PLAYER_SESSION_AUTHORIZATION");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        AtomicReference<M3PlayerSessionAuthorization> state =
                (AtomicReference<M3PlayerSessionAuthorization>) field.get(null);
        M3PlayerSessionAuthorization previous = state.getAndSet(null);
        String previousProperty = System.getProperty("rsfabric.m3.playerSessionRuntime");
        Path propertiesPath = directory.resolve("server.properties");
        byte[] authorized =
                "server-ip=127.0.0.1\nserver-port=25566\nonline-mode=false\n".getBytes(
                        java.nio.charset.StandardCharsets.ISO_8859_1);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(authorized));
        try {
            Phase4NativeEventBridge.authorizeM3PlayerSessionRuntime(
                    "127.0.0.1", 25566, false, digest, propertiesPath.toString(), authorized);
            System.setProperty("rsfabric.m3.playerSessionRuntime", "false");

            assertTrue(Phase4NativeEventBridge.isInstalledM3PlayerSessionRuntime());
            assertThrows(
                    SecurityException.class,
                    () -> Phase4NativeEventBridge.authorizeM3PlayerSessionRuntime(
                            "127.0.0.1", 25566, false, digest, propertiesPath.toString(), authorized));
        } finally {
            state.set(previous);
            if (previousProperty == null) {
                System.clearProperty("rsfabric.m3.playerSessionRuntime");
            } else {
                System.setProperty("rsfabric.m3.playerSessionRuntime", previousProperty);
            }
        }
    }

    @Test
    void pinnedServerMembersResolveAcrossNamedAndIntermediaryNamespaces() {
        assertEquals("isOnThread", Phase4NativeEventBridge.minecraftServerMethodName(
                "net.minecraft.server.dedicated.MinecraftDedicatedServer", "isOnThread", "method_18854"));
        assertEquals("method_18854", Phase4NativeEventBridge.minecraftServerMethodName(
                "net.minecraft.class_3176", "isOnThread", "method_18854"));
        assertEquals("stop", Phase4NativeEventBridge.minecraftServerMethodName(
                "net.minecraft.server.dedicated.MinecraftDedicatedServer", "stop", "method_3747"));
        assertEquals("method_3747", Phase4NativeEventBridge.minecraftServerMethodName(
                "net.minecraft.class_3176", "stop", "method_3747"));
        assertEquals("stop", Phase4NativeEventBridge.minecraftServerMethodName(
                "dev.rsfabric.frontend.fixture.Server", "stop", "method_3747"));
    }

    @Test
    void javaOwnedBaselineRestoreAcceptsRecoveryCapabilityWithoutEnablingDurablePolicy() {
        assertFalse(Phase4NativeEventBridge.javaOwnedWorldCommitBaselineRestoreAllowed(
                false, true, false, true));
        assertFalse(Phase4NativeEventBridge.javaOwnedWorldCommitBaselineRestoreAllowed(
                true, false, false, false));
        assertTrue(Phase4NativeEventBridge.javaOwnedWorldCommitBaselineRestoreAllowed(
                true, true, true, false));
        assertTrue(Phase4NativeEventBridge.javaOwnedWorldCommitBaselineRestoreAllowed(
                true, false, false, true));
        assertFalse(Phase4NativeEventBridge.javaOwnedWorldCommitBaselineRestoreAllowed(
                false, false, false, true));
    }

    @Test
    void startupRecoveryCapabilityRestoresRustBaselineAndCheckpointWithoutEnablingCommitPolicy() {
        assertFalse(Phase4NativeEventBridge.startupWorldCommitBaselineRestoreAllowed(
                false, false, true));
        assertFalse(Phase4NativeEventBridge.startupWorldCommitBaselineRestoreAllowed(
                true, false, false));
        assertTrue(Phase4NativeEventBridge.startupWorldCommitBaselineRestoreAllowed(
                true, false, true));
        assertTrue(Phase4NativeEventBridge.startupWorldCommitBaselineRestoreAllowed(
                true, true, false));

        assertFalse(Phase4NativeEventBridge.durableRustWorldAuthorityRestoreAllowed(
                false, false, true));
        assertFalse(Phase4NativeEventBridge.durableRustWorldAuthorityRestoreAllowed(
                true, false, false));
        assertTrue(Phase4NativeEventBridge.durableRustWorldAuthorityRestoreAllowed(
                true, false, true));
        assertTrue(Phase4NativeEventBridge.durableRustWorldAuthorityRestoreAllowed(
                true, true, false));
    }

    @Test
    void nonDurableRustWorldTimeCheckpointDiscardIsLimitedToJavaAuthorityStartup() {
        assertTrue(Phase4NativeEventBridge.javaWorldTimeStartupCheckpointDiscardAllowed(
                true, true, true, false, false));
        assertFalse(Phase4NativeEventBridge.javaWorldTimeStartupCheckpointDiscardAllowed(
                false, true, true, false, false));
        assertFalse(Phase4NativeEventBridge.javaWorldTimeStartupCheckpointDiscardAllowed(
                true, false, true, false, false));
        assertFalse(Phase4NativeEventBridge.javaWorldTimeStartupCheckpointDiscardAllowed(
                true, true, false, false, false));
        assertFalse(Phase4NativeEventBridge.javaWorldTimeStartupCheckpointDiscardAllowed(
                true, true, true, true, false));
        assertFalse(Phase4NativeEventBridge.javaWorldTimeStartupCheckpointDiscardAllowed(
                true, true, true, false, true));
    }

    @Test
    void serverThreadHandoffRemainsInFlightUntilTheEarlyMixinCapture() throws Exception {
        CountDownLatch threadStarted = new CountDownLatch(1);
        CountDownLatch releaseThread = new CountDownLatch(1);
        Thread serverThread = new Thread(() -> {
            threadStarted.countDown();
            try {
                releaseThread.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "Server thread");

        serverThread.start();
        try {
            assertTrue(threadStarted.await(5, TimeUnit.SECONDS));
            assertTrue(Phase4NativeEventBridge.hasLiveUncapturedMinecraftServerThread());
        } finally {
            releaseThread.countDown();
            serverThread.join(5_000);
        }

        assertFalse(serverThread.isAlive());
        assertFalse(Phase4NativeEventBridge.hasLiveUncapturedMinecraftServerThread());
    }

    @Test
    void capturedM3ThreadMustTerminateWithinTheJoinBudget() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Thread captured = new Thread(() -> {
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "M3 join test");
        captured.start();
        try {
            assertFalse(Phase4NativeEventBridge.joinCapturedM3Thread(captured, 1_000_000L));
            assertTrue(captured.isAlive());
            assertFalse(Phase4NativeEventBridge.joinCapturedM3Thread(Thread.currentThread(), 1_000_000L));
            assertFalse(Phase4NativeEventBridge.joinCapturedM3Thread(captured, 0));
        } finally {
            release.countDown();
            captured.join(5_000);
        }
        assertTrue(Phase4NativeEventBridge.joinCapturedM3Thread(captured, 1_000_000_000L));
    }

    @Test
    void capturedServerThreadAffinityUsesThreadIdentityAndRejectsOtherThreads() throws Exception {
        Thread owner = Thread.currentThread();
        assertTrue(Phase4NativeEventBridge.isCurrentThread(owner));
        assertFalse(Phase4NativeEventBridge.isCurrentThread(null));

        AtomicBoolean acceptedOnOtherThread = new AtomicBoolean(true);
        Thread other = new Thread(() -> acceptedOnOtherThread.set(
                Phase4NativeEventBridge.isCurrentThread(owner)));
        other.start();
        other.join(5_000);

        assertFalse(other.isAlive());
        assertFalse(acceptedOnOtherThread.get());
    }

    @Test
    void missingEmptyAndOversizedRuntimeRequirementInputClosesAdmission() throws Exception {
        assertInvalidRequirement(null, "subject");
        assertInvalidRequirement("", "subject");
        assertInvalidRequirement("unplanned-class-definition", null);
        assertInvalidRequirement("unplanned-class-definition", "");
        assertInvalidRequirement("k".repeat(65), "subject");
        assertInvalidRequirement("unplanned-class-definition", "s".repeat(1025));
    }

    @Test
    void validRuntimeRequirementPublishesOriginalBoundedReason() throws Exception {
        RuntimeDispatchAdmission admission = new RuntimeDispatchAdmission();
        AtomicReference<String> publishedKind = new AtomicReference<>();
        AtomicReference<String> publishedSubject = new AtomicReference<>();

        Phase4NativeEventBridge.reportRuntimeRequirement(
                admission,
                "unplanned-class-definition",
                "example/GeneratedClass",
                (kind, subject) -> {
                    publishedKind.set(kind);
                    publishedSubject.set(subject);
                });

        assertEquals("unplanned-class-definition", publishedKind.get());
        assertEquals("example/GeneratedClass", publishedSubject.get());
        assertFalse(admission.submitIfOpen(() -> {}));
    }

    private static void assertInvalidRequirement(String kind, String subject) throws Exception {
        RuntimeDispatchAdmission admission = new RuntimeDispatchAdmission();
        AtomicReference<String> publishedKind = new AtomicReference<>();
        AtomicReference<String> publishedSubject = new AtomicReference<>();

        Phase4NativeEventBridge.reportRuntimeRequirement(
                admission,
                kind,
                subject,
                (reportedKind, reportedSubject) -> {
                    publishedKind.set(reportedKind);
                    publishedSubject.set(reportedSubject);
                });

        assertEquals("observer-failure", publishedKind.get());
        assertEquals("invalid runtime requirement report input", publishedSubject.get());
        assertFalse(admission.submitIfOpen(() -> {}));
        assertFalse(admission.runIfOpen(() -> {}));
    }
}

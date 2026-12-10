package dev.rsfabric.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.concurrent.atomic.AtomicReference;

/** Parent-loaded JNI target and lifecycle handle for the embedded Fabric test server. */
public final class Phase4NativeEventBridge {
    private static final int MAX_RUNTIME_REQUIREMENT_KIND_CHARS = 64;
    private static final int MAX_RUNTIME_REQUIREMENT_SUBJECT_CHARS = 1024;
    private static final int M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION = 4;
    /** JNI returns 0 for a valid non-durable commit path and a negative value for rejection. */
    private static final long M3_PLAYER_ACTION_WORLD_COMMIT_REJECTED = -1L;
    private static final String M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY =
            "rsfabric.m3.playerActionDurableCommit";
    /** Allows revision-only recovery after Rust ownership is handed back to Java. */
    private static final String M3_PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY =
            "rsfabric.m3.playerActionDurableCommitRecovery";

    private static final String RUST_TICK_FIELD = "rsfabric$phase4RustTick";
    private static final String M3_TICK_GATE_PROPERTY = "rsfabric.m3.tickGate";
    private static final String M3_STARTUP_AUTHORITY_PROPERTY = "rsfabric.m3.startupAuthority";
    private static final String NAMED_DEDICATED_SERVER_CLASS =
            "net.minecraft.server.dedicated.MinecraftDedicatedServer";
    private static final String INTERMEDIARY_DEDICATED_SERVER_CLASS = "net.minecraft.class_3176";
    private static final String MINECRAFT_SERVER_THREAD_NAME = "Server thread";
    private static final AtomicReference<Object> SERVER = new AtomicReference<>();
    private static final AtomicReference<Thread> SERVER_THREAD = new AtomicReference<>();
    private static final AtomicReference<Object> M3_STOP_COMPLETION_SERVER = new AtomicReference<>();
    private static final AtomicReference<Thread> M3_STOPPED_SERVER_THREAD = new AtomicReference<>();
    private static final long M3_MAX_THREAD_JOIN_NANOS = 30_000_000_000L;
    private static final AtomicReference<Method> RUST_EVENT_DISPATCHER = new AtomicReference<>();
    private static final AtomicReference<JavaObjectMaterializer> JAVA_OBJECT_MATERIALIZER =
            new AtomicReference<>();
    private static final AtomicReference<M3PlayerSessionAuthorization> M3_PLAYER_SESSION_AUTHORIZATION =
            new AtomicReference<>();
    private static final RuntimeDispatchAdmission RUNTIME_DISPATCH_ADMISSION =
            new RuntimeDispatchAdmission();
    private static final M3PlayerSessionMailbox M3_PLAYER_SESSION = new M3PlayerSessionMailbox();
    private static final ThreadLocal<Long> ACTIVE_RUST_DISPATCH_SEQUENCE = new ThreadLocal<>();
    private static volatile Thread launcherThread;
    private static volatile boolean serverStarted;
    private static volatile boolean serverStopped;
    private static volatile String launchFailure;

    private Phase4NativeEventBridge() {}

    public static native void onServerStarted(Object server);

    public static native void onServerStarting(Object server);

    private static native void onM3ServerStopping(Object server);

    private static native void onM3StoppedInventoryHandoff(Object server, String receipt);

    public static native void onServerStopped(Object server);

    public static native void onServerStopCallbackComplete(Object server, String failure);

    public static native void onTickListenerRegistered();

    public static native void onLaunchFailure(String message);

    /** Fails the process: the refusal arrived after its stop completed, so no stop can carry it any more. */
    private static native void onM3RefusedAfterStopCompletion(String failure);

    private static native void onRuntimeRequirement(String kind, String subject);

    private static native boolean nativeRegisterM3MarkerPosition(Object server, int x, int y, int z);

    private static native long nativeRequestM3Tick(
            Object server, int tickCounterBefore, String loadedWorldSnapshot, String timeTransformEvidence);

    private static native boolean nativeBeginM3Tick(Object server, long sequence);

    private static native String nativeTakeM3TickTransaction(Object server, long sequence);

    private static native String nativeM3TickIdempotencyKey(Object server, long sequence);

    private static native boolean nativeAcknowledgeM3Tick(Object server, long sequence, int tickCounterAfter);

    private static native boolean nativeRecordM3WorldSnapshot(
            Object server,
            long sequence,
            long generation,
            int actionReceiptVersion,
            long actionOperationSequence,
            String actionIdempotencyKey,
            int actionStartPacketSequence,
            int actionCompletionPacketSequence,
            String beforeBlockId,
            int beforeBlockStateId,
            String playerUuid,
            String dimension,
            int x,
            int y,
            int z,
            String blockId,
            int blockStateId,
            int inventoryReceiptVersion,
            String inventoryCallbackId,
            String inventoryDomainId,
            int inventorySlot,
            String inventoryBeforeItemId,
            int inventoryBeforeCount,
            String inventoryAfterItemId,
            int inventoryAfterCount);

    private static native boolean nativeRecordM3PlayerDataReadback(Object server, String encodedReceipt);

    private static native long nativeBeginM3PlayerActionWorldCommit(
            Object server,
            long tickSequence,
            long operationSequence,
            String idempotencyKey,
            long generation,
            String playerUuid,
            int x,
            int y,
            int z,
            int startPacketSequence,
            int completionPacketSequence);

    private static native boolean nativeObserveM3PlayerActionStart(
            Object server,
            long tickSequence,
            String worldId,
            String epoch,
            long operationSequence,
            String idempotencyKey,
            long generation,
            String playerUuid,
            String dimension,
            int x,
            int y,
            int z,
            int startPacketSequence,
            String resultBlockId,
            String beforeBlockId,
            int beforeBlockStateId);

    private static native boolean nativeCancelM3PlayerActionStart(
            Object server,
            long tickSequence,
            long operationSequence,
            String idempotencyKey,
            long generation,
            String playerUuid,
            int x,
            int y,
            int z,
            int startPacketSequence);

    private static native long nativeBeginM3RustPlayerActionWorldMutation(
            Object server,
            long tickSequence,
            long operationSequence,
            String idempotencyKey,
            long generation,
            String playerUuid,
            int x,
            int y,
            int z,
            int startPacketSequence,
            int completionPacketSequence,
            String beforeBlockId,
            int beforeBlockStateId,
            int resultBlockStateId,
            boolean mainHandEmpty,
            boolean offHandEmpty,
            boolean survivalMode);

    private static native long nativeBeginM3RustPlayerBlockPlacementWorldMutation(
            Object server,
            long tickSequence,
            long operationSequence,
            String idempotencyKey,
            long generation,
            String playerUuid,
            int x,
            int y,
            int z,
            int packetSequence,
            String beforeBlockId,
            int beforeBlockStateId,
            String mainHandItemId,
            int mainHandCount,
            String offHandItemId,
            int offHandCount,
            int resultBlockStateId,
            boolean survivalMode);

    private static native boolean nativeAuthorizeM3RustPlayerActionWorldWrite(
            Object server,
            long tickSequence,
            String worldId,
            String epoch,
            String dimension,
            int x,
            int y,
            int z,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId);

    private static native boolean nativeAuthorizeM3RustPlayerActionCallbackWorldWrite(
            Object server,
            long tickSequence,
            String worldId,
            String epoch,
            String dimension,
            int x,
            int y,
            int z,
            String callbackId,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId);

    private static native boolean nativeRecordM3WorldCommitReceipt(
            Object server,
            long sequence,
            long revision,
            String dimension,
            int x,
            int y,
            int z,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId);

    private static native boolean nativeRestoreM3WorldCommitBaseline(
            Object server, String encodedReceipt, boolean javaOwned);

    private static native boolean nativeRestoreM3WorldAuthorityCheckpoint(Object server, String encodedCheckpoint);

    private static native String nativeEncodeM3WorldAuthorityCheckpoint(Object server, String encodedReceipt);

    private static native String nativeReconstructInitialM3WorldAuthorityCheckpoint(
            Object server, String encodedReceipt);

    private static native String nativeDescribeM3WorldAuthorityCheckpointCells(
            Object server, String encodedCheckpoint);

    private static native boolean nativeInvalidateM3WorldAuthorityCheckpoint(Object server);

    private static native int nativeBeginM3RepeatJavaTransfer(Object server);

    private static native void nativeFailM3RepeatJavaTransfer(Object server);

    private static native boolean nativeCanDiscardM3WorldAuthorityCheckpointAtStartup(Object server);

    private static native String nativeM3WorldId(Object server);

    private static native String nativeRecordM3WorldDurableReceipt(Object server, String encodedReceipt);

    private static native String nativeBeginM3WorldTimeTick(
            Object server,
            long sequence,
            String dimension,
            long currentGameTime,
            long currentDayTime,
            boolean shouldTickTime);

    private static native String nativeAuthorizeM3WorldTimeCallbackWrite(
            Object server,
            String worldId,
            String epoch,
            long sequence,
            long operationSequence,
            String dimension,
            String callbackId,
            String field,
            long currentGameTime,
            long currentDayTime,
            long requestedValue);

    private static native boolean nativeRecordM3WorldTimeCallbackWrite(
            Object server, String encodedTransaction, long observedValue);

    private static native String nativeFinishM3WorldTimeTick(
            Object server,
            long sequence,
            String dimension,
            long currentGameTime,
            long currentDayTime,
            boolean doDaylightCycle);

    private static native boolean nativeRecordM3WorldTimeCommit(
            Object server, long sequence, String dimension, String phase, long observedValue);

    private static native boolean nativeValidateM3WorldTimeState(
            Object server, long sequence, String dimension, long observedGameTime, long observedDayTime);
    private static native String nativeM3StartupWorldId(Object server);
    private static native boolean nativeRejectM3StartupWorldIdentity(Object server);

    private static native boolean nativeFinalizeM3StartupRejection();

    public static boolean m3TickGateEnabled() {
        return Boolean.getBoolean(M3_TICK_GATE_PROPERTY);
    }

    private static boolean m3StartupAuthorityEnabled() {
        return Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY);
    }

    /** Installs the single Rust-authorized M3 server-properties snapshot before Fabric code starts. */
    static void authorizeM3PlayerSessionRuntime(
            String expectedBindAddress,
            int expectedPort,
            boolean expectedOnlineMode,
            String serverPropertiesSha256,
            String serverPropertiesPath,
            byte[] serverPropertiesSnapshot) {
        M3PlayerSessionAuthorization authorization = new M3PlayerSessionAuthorization(
                expectedBindAddress,
                expectedPort,
                expectedOnlineMode,
                serverPropertiesSha256,
                serverPropertiesPath,
                serverPropertiesSnapshot);
        if (!M3_PLAYER_SESSION_AUTHORIZATION.compareAndSet(null, authorization)) {
            throw new SecurityException("installed M3 player-session authorization is already installed");
        }
    }

    public static boolean isInstalledM3PlayerSessionRuntime() {
        return M3_PLAYER_SESSION_AUTHORIZATION.get() != null;
    }

    /** Returns an immutable inspected snapshot to the Mixin before Minecraft binds any listener. */
    public static Properties loadM3ServerPropertiesSnapshot(Path path) throws IOException {
        M3PlayerSessionAuthorization authorization = M3_PLAYER_SESSION_AUTHORIZATION.get();
        return authorization == null ? null : authorization.loadServerPropertiesSnapshot(path);
    }

    /** Returns the active Rust authority's world identity for startup participant validation. */
    public static String m3WorldId(Object server) {
        if (!m3StartupAuthorityEnabled() || requireLiveServerThread() != server) {
            return "";
        }
        String worldId = nativeM3WorldId(server);
        return canonicalUuid(worldId) ? worldId : "";
    }

    /** Returns the pinned Rust world identity before Minecraft loads any world data. */
    public static String m3StartupWorldId(Object server) {
        if (!m3StartupAuthorityEnabled()
                || server == null
                || SERVER.get() != server
                || !isCurrentThread(SERVER_THREAD.get())
                || serverStopped) {
            return "";
        }
        String worldId = nativeM3StartupWorldId(server);
        return canonicalUuid(worldId) ? worldId : "";
    }

    /** Reports a startup identity or live-world reconciliation rejection to the Rust supervisor. */
    public static boolean rejectM3StartupWorldIdentity(Object server) {
        if (!m3StartupAuthorityEnabled()
                || server == null
                || SERVER.get() != server
                || !isCurrentThread(SERVER_THREAD.get())
                || serverStopped) {
            return false;
        }
        return nativeRejectM3StartupWorldIdentity(server);
    }

    /** Publishes a rejected startup only after Minecraft and Fabric completed their shutdown callbacks. */
    public static boolean reportM3StartupRejectionAfterShutdown() {
        if (!m3StartupAuthorityEnabled()
                || !serverStopped
                || SERVER.get() != null
                || SERVER_THREAD.get() != null) {
            return false;
        }
        return nativeFinalizeM3StartupRejection();
    }

    public static String authorizeM3WorldTimeCallbackWrite(
            Object server,
            String worldId,
            String epoch,
            long sequence,
            long operationSequence,
            String dimension,
            String callbackId,
            String field,
            long currentGameTime,
            long currentDayTime,
            long requestedValue) {
        if (!m3TickGateEnabled()
                || !canonicalUuid(worldId)
                || !canonicalUuid(epoch)
                || sequence <= 0
                || operationSequence <= 0
                || !canonicalResourceIdentifier(dimension)
                || !canonicalResourceIdentifier(callbackId)
                || !("game".equals(field) || "day".equals(field))
                || requireLiveServerThread() != server) {
            return "";
        }
        return nativeAuthorizeM3WorldTimeCallbackWrite(
                server,
                worldId,
                epoch,
                sequence,
                operationSequence,
                dimension,
                callbackId,
                field,
                currentGameTime,
                currentDayTime,
                requestedValue);
    }

    public static boolean recordM3WorldTimeCallbackWrite(
            Object server, String encodedTransaction, long observedValue) {
        return m3TickGateEnabled()
                && encodedTransaction != null
                && encodedTransaction.length() <= 1024
                && requireLiveServerThread() == server
                && nativeRecordM3WorldTimeCallbackWrite(server, encodedTransaction, observedValue);
    }

    /** Opens one generation-scoped Rust transport session for a Java ServerPlayer binding. */
    public static boolean openM3PlayerSession(
            long generation,
            String uuid,
            String username,
            String propertiesJson,
            String remoteAddress) {
        return m3TickGateEnabled()
                && M3_PLAYER_SESSION.open(generation, uuid, username, propertiesJson, remoteAddress);
    }

    public static long m3PlayerSessionGeneration() {
        return M3_PLAYER_SESSION.activeGeneration();
    }

    /** Returns the bounded set of active Rust transport generations in admission order. */
    public static long[] m3PlayerSessionGenerations() {
        return M3_PLAYER_SESSION.activeGenerations();
    }

    /** Returns UUID, username, authenticated profile properties JSON, and IP for a pending Java bind. */
    public static String[] m3PlayerSessionDescriptor(long generation) {
        M3PlayerSessionMailbox.Descriptor descriptor = M3_PLAYER_SESSION.descriptor(generation);
        return descriptor == null
                ? null
                : new String[] {
                        descriptor.uuid,
                        descriptor.username,
                        descriptor.propertiesJson,
                        descriptor.remoteAddress
                };
    }

    /** Enqueues one already-framed, uncompressed Protocol 763 play packet from Rust. */
    public static boolean enqueueM3PlayerPacket(long generation, byte[] frame) {
        return M3_PLAYER_SESSION.offerInbound(generation, frame, null);
    }

    /** Enqueues a packet and its exact Rust-issued action permit atomically. */
    public static boolean enqueueM3PlayerPacket(long generation, byte[] frame, String actionPermit) {
        return M3_PLAYER_SESSION.offerInbound(generation, frame, actionPermit);
    }

    /** Takes one Rust-to-Java frame on the Minecraft server thread. */
    public static byte[] takeM3PlayerPacket(long generation) {
        return M3_PLAYER_SESSION.pollInbound(generation);
    }

    /** Takes only a KeepAlive reply while a durable world receipt pauses normal tick dispatch. */
    public static byte[] takeM3PlayerKeepAlivePacket(long generation) {
        return M3_PLAYER_SESSION.pollInboundKeepAlive(generation);
    }

    /** Consumes the permit association paired with the inbound packet currently being dispatched. */
    public static String takeM3PlayerActionPermit(long generation, String dimension) {
        return M3_PLAYER_SESSION.pollActionPermit(generation, dimension);
    }

    /** Acknowledges a transaction-matched ABORT after the Java player handler consumes it. */
    public static boolean acknowledgeM3PlayerActionAbortConsumed(
            long generation, long operationSequence, String idempotencyKey) {
        return M3_PLAYER_SESSION.acknowledgeActionAbortConsumed(generation, operationSequence, idempotencyKey);
    }

    /** Polls one exact Java-consumed ABORT identity for the Rust transport owner. */
    public static String pollM3PlayerActionAbortAcknowledgement() {
        return M3_PLAYER_SESSION.pollActionAbortAcknowledgement();
    }

    /** Publishes one framed Java play packet for the authenticated Rust transport. */
    public static boolean publishM3PlayerPacket(long generation, byte[] frame) {
        return M3_PLAYER_SESSION.offerOutbound(generation, frame);
    }

    public static boolean beginM3PlayerActionDurabilityGate(long generation, long tickSequence) {
        return M3_PLAYER_SESSION.beginDurableOutboundGate(generation, tickSequence);
    }

    public static boolean releaseM3PlayerActionDurabilityGate(long generation, long tickSequence) {
        return M3_PLAYER_SESSION.releaseDurableOutboundGate(generation, tickSequence);
    }

    /** Takes one Java-to-Rust frame on the Rust/JNI owner thread. */
    public static byte[] pollM3PlayerPacket(long generation) {
        return M3_PLAYER_SESSION.pollOutbound(generation);
    }

    public static boolean m3PlayerSessionCloseRequested(long generation) {
        return M3_PLAYER_SESSION.closeRequested(generation);
    }

    public static boolean closeM3PlayerSession(long generation) {
        return M3_PLAYER_SESSION.requestClose(generation);
    }

    public static boolean finishM3PlayerSessionClose(long generation, int playerCount) {
        return M3_PLAYER_SESSION.finishClose(generation, playerCount);
    }

    /** Retires the Java session at SERVER_STOPPED while preserving any unresolved world receipt gate. */
    public static boolean finishM3PlayerSessionCloseAfterServerStop(long generation, int playerCount) {
        return M3_PLAYER_SESSION.finishCloseAfterServerStop(generation, playerCount);
    }

    public static int m3PlayerSessionClosedPlayerCount(long generation) {
        return M3_PLAYER_SESSION.closedPlayerCount(generation);
    }

    public static void failM3PlayerSession(long generation, String message) {
        M3_PLAYER_SESSION.fail(generation, message);
    }

    public static String m3PlayerSessionFailure(long generation) {
        return M3_PLAYER_SESSION.failure(generation);
    }

    public static boolean registerM3MarkerPosition(Object server, int x, int y, int z) {
        if (!m3TickGateEnabled() || requireLiveServerThread() != server) {
            return false;
        }
        return nativeRegisterM3MarkerPosition(server, x, y, z);
    }

    public static long requestM3Tick(
            Object server, int tickCounterBefore, String loadedWorldSnapshot, String timeTransformEvidence) {
        if (!m3TickGateEnabled() || loadedWorldSnapshot == null || requireLiveServerThread() != server) {
            return 0;
        }
        return nativeRequestM3Tick(server, tickCounterBefore, loadedWorldSnapshot, timeTransformEvidence);
    }

    public static boolean beginM3Tick(Object server, long sequence) {
        if (!m3TickGateEnabled() || sequence <= 0 || requireLiveServerThread() != server) {
            return false;
        }
        return nativeBeginM3Tick(server, sequence);
    }

    public static String takeM3TickTransaction(Object server, long sequence) {
        if (!m3TickGateEnabled() || sequence <= 0 || requireLiveServerThread() != server) {
            return "";
        }
        return nativeTakeM3TickTransaction(server, sequence);
    }

    public static String beginM3WorldTimeTick(
            Object server,
            long sequence,
            String dimension,
            long currentGameTime,
            long currentDayTime,
            boolean shouldTickTime) {
        if (!m3TickGateEnabled()
                || sequence <= 0
                || dimension == null
                || requireLiveServerThread() != server) {
            return "";
        }
        String encoded = nativeBeginM3WorldTimeTick(
                server, sequence, dimension, currentGameTime, currentDayTime, shouldTickTime);
        return encoded == null ? "" : encoded;
    }

    public static String finishM3WorldTimeTick(
            Object server,
            long sequence,
            String dimension,
            long currentGameTime,
            long currentDayTime,
            boolean doDaylightCycle) {
        if (!m3TickGateEnabled()
                || sequence <= 0
                || dimension == null
                || requireLiveServerThread() != server) {
            return "";
        }
        String encoded = nativeFinishM3WorldTimeTick(
                server, sequence, dimension, currentGameTime, currentDayTime, doDaylightCycle);
        return encoded == null ? "" : encoded;
    }

    public static boolean recordM3WorldTimeCommit(
            Object server, long sequence, String dimension, String phase, long observedValue) {
        if (!m3TickGateEnabled()
                || sequence <= 0
                || dimension == null
                || phase == null
                || requireLiveServerThread() != server) {
            return false;
        }
        return nativeRecordM3WorldTimeCommit(server, sequence, dimension, phase, observedValue);
    }

    public static boolean validateM3WorldTimeState(
            Object server, long sequence, String dimension, long observedGameTime, long observedDayTime) {
        if (!m3TickGateEnabled()
                || sequence <= 0
                || dimension == null
                || requireLiveServerThread() != server) {
            return false;
        }
        return nativeValidateM3WorldTimeState(server, sequence, dimension, observedGameTime, observedDayTime);
    }

    public static String m3TickIdempotencyKey(Object server, long sequence) {
        if (!m3TickGateEnabled() || sequence <= 0 || requireLiveServerThread() != server) {
            return "";
        }
        String idempotencyKey = nativeM3TickIdempotencyKey(server, sequence);
        return canonicalUuid(idempotencyKey) ? idempotencyKey : "";
    }

    public static boolean acknowledgeM3Tick(Object server, long sequence, int tickCounterAfter) {
        if (!m3TickGateEnabled() || sequence <= 0 || requireLiveServerThread() != server) {
            return false;
        }
        return nativeAcknowledgeM3Tick(server, sequence, tickCounterAfter);
    }

    /** Publishes a bounded read-only observation captured from the live Java world thread. */
    public static boolean recordM3WorldSnapshot(
            Object server,
            long sequence,
            long generation,
            int actionReceiptVersion,
            long actionOperationSequence,
            String actionIdempotencyKey,
            int actionStartPacketSequence,
            int actionCompletionPacketSequence,
            String beforeBlockId,
            int beforeBlockStateId,
            String playerUuid,
            String dimension,
            int x,
            int y,
            int z,
            String blockId,
            int blockStateId,
            int inventoryReceiptVersion,
            String inventoryCallbackId,
            String inventoryDomainId,
            int inventorySlot,
            String inventoryBeforeItemId,
            int inventoryBeforeCount,
            String inventoryAfterItemId,
            int inventoryAfterCount) {
        if (!m3TickGateEnabled()
                || sequence <= 0
                || generation <= 0
                || requireLiveServerThread() != server
                || !validM3PlayerActionReceipt(
                        actionReceiptVersion,
                        actionOperationSequence,
                        actionIdempotencyKey,
                        actionStartPacketSequence,
                        actionCompletionPacketSequence,
                        beforeBlockId,
                        beforeBlockStateId)
                || !validM3PlayerInventoryCallbackReceipt(
                        inventoryReceiptVersion,
                        inventoryCallbackId,
                        inventoryDomainId,
                        inventorySlot,
                        inventoryBeforeItemId,
                        inventoryBeforeCount,
                        inventoryAfterItemId,
                        inventoryAfterCount)
                || !validM3ActionInventoryReceiptPair(actionReceiptVersion, inventoryReceiptVersion)
                || !canonicalUuid(playerUuid)
                || !canonicalResourceIdentifier(dimension)
                || !canonicalResourceIdentifier(blockId)
                || Math.abs((long) x) > 29_999_984L
                || y < -64
                || y > 319
                || Math.abs((long) z) > 29_999_984L
                || blockStateId < 0
                || blockStateId > 1_048_575) {
            return false;
        }
        return nativeRecordM3WorldSnapshot(
                server,
                sequence,
                generation,
                actionReceiptVersion,
                actionOperationSequence,
                actionIdempotencyKey,
                actionStartPacketSequence,
                actionCompletionPacketSequence,
                beforeBlockId,
                beforeBlockStateId,
                playerUuid,
                dimension,
                x,
                y,
                z,
                blockId,
                blockStateId,
                inventoryReceiptVersion,
                inventoryCallbackId,
                inventoryDomainId,
                inventorySlot,
                inventoryBeforeItemId,
                inventoryBeforeCount,
                inventoryAfterItemId,
                inventoryAfterCount);
    }

    /** Publishes one bounded, forced callback-playerdata readback for the exact live server tick. */
    public static boolean recordM3PlayerDataReadback(Object server, String encodedReceipt) {
        if (!m3TickGateEnabled()
                || server == null
                || requireLiveServerThread() != server
                || encodedReceipt == null
                || encodedReceipt.length() > 2048
                || !encodedReceipt.startsWith("RSFPR|1|")
                || !encodedReceipt.chars().allMatch(character -> character >= 0x21 && character <= 0x7e)) {
            return false;
        }
        return nativeRecordM3PlayerDataReadback(server, encodedReceipt);
    }

    /** Binds one exact Rust-issued STOP operation to the active world tick before vanilla mutates it. */
    public static long beginM3PlayerActionWorldCommit(
            Object server,
            long tickSequence,
            long operationSequence,
            String idempotencyKey,
            long generation,
            String playerUuid,
            int x,
            int y,
            int z,
            int startPacketSequence,
            int completionPacketSequence) {
        if (!m3TickGateEnabled()
                || tickSequence <= 0
                || operationSequence <= 0
                || generation <= 0
                || requireLiveServerThread() != server
                || !canonicalUuid(idempotencyKey)
                || !canonicalUuid(playerUuid)
                || Math.abs((long) x) > 29_999_984L
                || y < -64
                || y > 319
                || Math.abs((long) z) > 29_999_984L
                || startPacketSequence < 0
                || completionPacketSequence <= startPacketSequence) {
            return M3_PLAYER_ACTION_WORLD_COMMIT_REJECTED;
        }
        return nativeBeginM3PlayerActionWorldCommit(
                server,
                tickSequence,
                operationSequence,
                idempotencyKey,
                generation,
                playerUuid,
                x,
                y,
                z,
                startPacketSequence,
                completionPacketSequence);
    }

    /** Registers the exact START baseline that Rust issued for this live server-thread action. */
    public static boolean observeM3PlayerActionStart(
            Object server,
            long tickSequence,
            String worldId,
            String epoch,
            long operationSequence,
            String idempotencyKey,
            long generation,
            String playerUuid,
            String dimension,
            int x,
            int y,
            int z,
            int startPacketSequence,
            String resultBlockId,
            String beforeBlockId,
            int beforeBlockStateId) {
        if (!m3TickGateEnabled()
                || tickSequence <= 0
                || operationSequence <= 0
                || generation <= 0
                || requireLiveServerThread() != server
                || !canonicalUuid(worldId)
                || !canonicalUuid(epoch)
                || !canonicalUuid(idempotencyKey)
                || !canonicalUuid(playerUuid)
                || !canonicalResourceIdentifier(dimension)
                || !canonicalResourceIdentifier(resultBlockId)
                || !canonicalResourceIdentifier(beforeBlockId)
                || Math.abs((long) x) > 29_999_984L
                || y < -64
                || y > 319
                || Math.abs((long) z) > 29_999_984L
                || startPacketSequence < 0
                || beforeBlockStateId < 0
                || beforeBlockStateId > 1_048_575) {
            return false;
        }
        return nativeObserveM3PlayerActionStart(
                server,
                tickSequence,
                worldId,
                epoch,
                operationSequence,
                idempotencyKey,
                generation,
                playerUuid,
                dimension,
                x,
                y,
                z,
                startPacketSequence,
                resultBlockId,
                beforeBlockId,
                beforeBlockStateId);
    }

    /** Clears only the matching, still-uncommitted START baseline on Rust's active tick. */
    public static boolean cancelM3PlayerActionStart(
            Object server,
            long tickSequence,
            long operationSequence,
            String idempotencyKey,
            long generation,
            String playerUuid,
            int x,
            int y,
            int z,
            int startPacketSequence) {
        if (!m3TickGateEnabled()
                || tickSequence <= 0
                || operationSequence <= 0
                || generation <= 0
                || requireLiveServerThread() != server
                || !canonicalUuid(idempotencyKey)
                || !canonicalUuid(playerUuid)
                || Math.abs((long) x) > 29_999_984L
                || y < -64
                || y > 319
                || Math.abs((long) z) > 29_999_984L
                || startPacketSequence < 0) {
            return false;
        }
        return nativeCancelM3PlayerActionStart(
                server,
                tickSequence,
                operationSequence,
                idempotencyKey,
                generation,
                playerUuid,
                x,
                y,
                z,
                startPacketSequence);
    }

    /** Reserves a revision only when Rust accepts the exact observed empty-hand Survival break. */
    public static long beginM3RustPlayerActionWorldMutation(
            Object server,
            long tickSequence,
            long operationSequence,
            String idempotencyKey,
            long generation,
            String playerUuid,
            int x,
            int y,
            int z,
            int startPacketSequence,
            int completionPacketSequence,
            String beforeBlockId,
            int beforeBlockStateId,
            int resultBlockStateId,
            boolean mainHandEmpty,
            boolean offHandEmpty,
            boolean survivalMode) {
        if (!m3TickGateEnabled()
                || tickSequence <= 0
                || operationSequence <= 0
                || generation <= 0
                || requireLiveServerThread() != server
                || !canonicalUuid(idempotencyKey)
                || !canonicalUuid(playerUuid)
                || !canonicalResourceIdentifier(beforeBlockId)
                || Math.abs((long) x) > 29_999_984L
                || y < -64
                || y > 319
                || Math.abs((long) z) > 29_999_984L
                || startPacketSequence < 0
                || completionPacketSequence <= startPacketSequence
                || beforeBlockStateId < 0
                || beforeBlockStateId > 1_048_575
                || resultBlockStateId < 0
                || resultBlockStateId > 1_048_575) {
            return M3_PLAYER_ACTION_WORLD_COMMIT_REJECTED;
        }
        return nativeBeginM3RustPlayerActionWorldMutation(
                server,
                tickSequence,
                operationSequence,
                idempotencyKey,
                generation,
                playerUuid,
                x,
                y,
                z,
                startPacketSequence,
                completionPacketSequence,
                beforeBlockId,
                beforeBlockStateId,
                resultBlockStateId,
                mainHandEmpty,
                offHandEmpty,
                survivalMode);
    }

    /** Reserves one revision for the exact Rust-authorized Air-to-Stone placement. */
    public static long beginM3RustPlayerBlockPlacementWorldMutation(
            Object server,
            long tickSequence,
            long operationSequence,
            String idempotencyKey,
            long generation,
            String playerUuid,
            int x,
            int y,
            int z,
            int packetSequence,
            String beforeBlockId,
            int beforeBlockStateId,
            String mainHandItemId,
            int mainHandCount,
            String offHandItemId,
            int offHandCount,
            int resultBlockStateId,
            boolean survivalMode) {
        if (!m3TickGateEnabled()
                || tickSequence <= 0
                || operationSequence <= 0
                || generation <= 0
                || requireLiveServerThread() != server
                || !canonicalUuid(idempotencyKey)
                || !canonicalUuid(playerUuid)
                || !"minecraft:air".equals(beforeBlockId)
                || !"minecraft:stone".equals(mainHandItemId)
                || mainHandCount != 1
                || !"minecraft:air".equals(offHandItemId)
                || offHandCount != 0
                || !survivalMode
                || Math.abs((long) x) > 29_999_984L
                || y < -64
                || y > 319
                || Math.abs((long) z) > 29_999_984L
                || packetSequence < 0
                || beforeBlockStateId != 0
                || resultBlockStateId < 0
                || resultBlockStateId > 1_048_575) {
            return M3_PLAYER_ACTION_WORLD_COMMIT_REJECTED;
        }
        return nativeBeginM3RustPlayerBlockPlacementWorldMutation(
                server,
                tickSequence,
                operationSequence,
                idempotencyKey,
                generation,
                playerUuid,
                x,
                y,
                z,
                packetSequence,
                beforeBlockId,
                beforeBlockStateId,
                mainHandItemId,
                mainHandCount,
                offHandItemId,
                offHandCount,
                resultBlockStateId,
                survivalMode);
    }

    /** Authorizes exactly one Glass-to-Air setter candidate before the physical Java write. */
    public static boolean authorizeM3RustPlayerActionWorldWrite(
            Object server,
            long tickSequence,
            String worldId,
            String epoch,
            String dimension,
            int x,
            int y,
            int z,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId) {
        if (!m3TickGateEnabled()
                || tickSequence <= 0
                || requireLiveServerThread() != server
                || !canonicalUuid(worldId)
                || !canonicalUuid(epoch)
                || !canonicalResourceIdentifier(dimension)
                || !canonicalResourceIdentifier(beforeBlockId)
                || !canonicalResourceIdentifier(afterBlockId)
                || Math.abs((long) x) > 29_999_984L
                || y < -64
                || y > 319
                || Math.abs((long) z) > 29_999_984L
                || beforeBlockStateId < 0
                || beforeBlockStateId > 1_048_575
                || afterBlockStateId < 0
                || afterBlockStateId > 1_048_575) {
            return false;
        }
        return nativeAuthorizeM3RustPlayerActionWorldWrite(
                server,
                tickSequence,
                worldId,
                epoch,
                dimension,
                x,
                y,
                z,
                beforeBlockId,
                beforeBlockStateId,
                afterBlockId,
                afterBlockStateId);
    }

    /** Authorizes the exact pinned Fabric callback's second write before the physical Java write. */
    public static boolean authorizeM3RustPlayerActionCallbackWorldWrite(
            Object server,
            long tickSequence,
            String worldId,
            String epoch,
            String dimension,
            int x,
            int y,
            int z,
            String callbackId,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId) {
        if (!m3TickGateEnabled()
                || tickSequence <= 0
                || requireLiveServerThread() != server
                || !canonicalUuid(worldId)
                || !canonicalUuid(epoch)
                || !canonicalResourceIdentifier(dimension)
                || !"rsfabric:player-block-break-after".equals(callbackId)
                || !canonicalResourceIdentifier(beforeBlockId)
                || !canonicalResourceIdentifier(afterBlockId)
                || Math.abs((long) x) > 29_999_984L
                || y < -64
                || y > 319
                || Math.abs((long) z) > 29_999_984L
                || beforeBlockStateId < 0
                || beforeBlockStateId > 1_048_575
                || afterBlockStateId <= 0
                || afterBlockStateId > 1_048_575) {
            return false;
        }
        return nativeAuthorizeM3RustPlayerActionCallbackWorldWrite(
                server,
                tickSequence,
                worldId,
                epoch,
                dimension,
                x,
                y,
                z,
                callbackId,
                beforeBlockId,
                beforeBlockStateId,
                afterBlockId,
                afterBlockStateId);
    }

    static boolean validM3PlayerActionReceipt(
            int version,
            long operationSequence,
            String idempotencyKey,
            int startPacketSequence,
            int completionPacketSequence,
            String beforeBlockId,
            int beforeBlockStateId) {
        if (version == 0) {
            return operationSequence == 0
                    && "".equals(idempotencyKey)
                    && startPacketSequence == 0
                    && completionPacketSequence == 0
                    && "".equals(beforeBlockId)
                    && beforeBlockStateId == -1;
        }
        if (operationSequence <= 0
                || !canonicalUuid(idempotencyKey)
                || startPacketSequence < 0
                || !canonicalResourceIdentifier(beforeBlockId)
                || beforeBlockStateId < 0
                || beforeBlockStateId > 1_048_575) {
            return false;
        }
        if (version == 1) {
            return completionPacketSequence > startPacketSequence;
        }
        if (version == 2) {
            return completionPacketSequence == startPacketSequence
                    && "minecraft:air".equals(beforeBlockId)
                    && beforeBlockStateId == 0;
        }
        if (version == 3) {
            return completionPacketSequence > startPacketSequence
                    && !"minecraft:air".equals(beforeBlockId)
                    && !"minecraft:glass".equals(beforeBlockId)
                    && beforeBlockStateId > 0;
        }
        return version == M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION
                && completionPacketSequence > startPacketSequence
                && "minecraft:glass".equals(beforeBlockId)
                && beforeBlockStateId > 0;
    }

    static boolean validM3PlayerInventoryCallbackReceipt(
            int version,
            String callbackId,
            String domainId,
            int slot,
            String beforeItemId,
            int beforeCount,
            String afterItemId,
            int afterCount) {
        if (version == 0) {
            return "".equals(callbackId)
                    && "".equals(domainId)
                    && slot == 0
                    && "".equals(beforeItemId)
                    && beforeCount == 0
                    && "".equals(afterItemId)
                    && afterCount == 0;
        }
        return slot == 0
                && "player_inventory".equals(domainId)
                && (version == 1
                        && "rsfabric_m3_inventory_probe:player_block_break_after".equals(callbackId)
                        && "minecraft:air".equals(beforeItemId)
                        && beforeCount == 0
                        && "minecraft:diamond".equals(afterItemId)
                        && afterCount == 1
                        || version == 2
                                && "minecraft:vanilla_block_placement".equals(callbackId)
                                && "minecraft:stone".equals(beforeItemId)
                                && beforeCount == 1
                                && "minecraft:air".equals(afterItemId)
                                && afterCount == 0);
    }

    static boolean validM3ActionInventoryReceiptPair(int actionReceiptVersion, int inventoryReceiptVersion) {
        return actionReceiptVersion == 0 && inventoryReceiptVersion == 0
                || actionReceiptVersion == 1 && (inventoryReceiptVersion == 0 || inventoryReceiptVersion == 1)
                || actionReceiptVersion == 2 && inventoryReceiptVersion == 2
                || actionReceiptVersion == 3 && inventoryReceiptVersion == 0
                || actionReceiptVersion == M3_PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION
                        && inventoryReceiptVersion == 0;
    }

    /** Records the exact live-world result of one Rust-issued M3 world commit. */
    public static boolean recordM3WorldCommitReceipt(
            Object server,
            long sequence,
            long revision,
            String dimension,
            int x,
            int y,
            int z,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId) {
        if (!m3TickGateEnabled()
                || sequence <= 0
                || revision <= 0
                || requireLiveServerThread() != server
                || !canonicalResourceIdentifier(dimension)
                || !canonicalResourceIdentifier(beforeBlockId)
                || !canonicalResourceIdentifier(afterBlockId)
                || Math.abs((long) x) > 29_999_984L
                || y < -64
                || y > 319
                || Math.abs((long) z) > 29_999_984L
                || beforeBlockStateId < 0
                || beforeBlockStateId > 1_048_575
                || afterBlockStateId < 0
                || afterBlockStateId > 1_048_575) {
            return false;
        }
        return nativeRecordM3WorldCommitReceipt(
                server,
                sequence,
                revision,
                dimension,
                x,
                y,
                z,
                beforeBlockId,
                beforeBlockStateId,
                afterBlockId,
                afterBlockStateId);
    }

    /** Restores a checksummed, previously flushed marker revision before the first gated tick. */
    public static boolean restoreM3WorldCommitBaseline(Object server, String encodedReceipt) {
        return startupWorldCommitBaselineRestoreAllowed(
                        m3TickGateEnabled(),
                        m3WorldCommitParticipantAuthorityEnabled(),
                        Boolean.getBoolean(M3_PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY))
                && requireLiveServerThread() == server
                && canonicalM3PersistenceReceipt(encodedReceipt)
                && nativeRestoreM3WorldCommitBaseline(server, encodedReceipt, false);
    }

    static boolean startupWorldCommitBaselineRestoreAllowed(
            boolean tickGateEnabled,
            boolean participantAuthorityEnabled,
            boolean durableCommitRecoveryEnabled) {
        return tickGateEnabled && (participantAuthorityEnabled || durableCommitRecoveryEnabled);
    }

    /** Restores only the durable revision after the Java persistence participant owns world writes. */
    public static boolean restoreM3JavaOwnedWorldCommitBaseline(Object server, String encodedReceipt) {
        return javaOwnedWorldCommitBaselineRestoreAllowed(
                        m3TickGateEnabled(),
                        m3WorldCommitParticipantAuthorityEnabled(),
                        Boolean.getBoolean(M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY),
                        Boolean.getBoolean(M3_PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY))
                && requireLiveServerThread() == server
                && canonicalM3PersistenceReceipt(encodedReceipt)
                && nativeRestoreM3WorldCommitBaseline(server, encodedReceipt, true);
    }

    static boolean javaOwnedWorldCommitBaselineRestoreAllowed(
            boolean tickGateEnabled,
            boolean participantAuthorityEnabled,
            boolean durableCommitPolicyEnabled,
            boolean durableCommitRecoveryEnabled) {
        return tickGateEnabled
                && ((participantAuthorityEnabled && durableCommitPolicyEnabled)
                        || durableCommitRecoveryEnabled);
    }

    static boolean javaWorldTimeStartupCheckpointDiscardAllowed(
            boolean tickGateEnabled,
            boolean javaWorldAuthority,
            boolean rustWorldTime,
            boolean durableCommitPolicyEnabled,
            boolean durableCommitRecoveryEnabled) {
        return tickGateEnabled
                && javaWorldAuthority
                && rustWorldTime
                && !durableCommitPolicyEnabled
                && !durableCommitRecoveryEnabled;
    }

    /** Confirms the new non-durable Rust-time gate has no restored block authority before Java takes over. */
    public static boolean canDiscardM3WorldAuthorityCheckpointAtStartup(Object server) {
        return javaWorldTimeStartupCheckpointDiscardAllowed(
                        m3TickGateEnabled(),
                        Boolean.getBoolean("rsfabric.m3.javaWorldAuthority"),
                        M3RuntimeProfileAdmission.isRustWorldTimeEnabled(),
                        Boolean.getBoolean(M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY),
                        Boolean.getBoolean(M3_PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY))
                && requireLiveServerThread() == server
                && nativeCanDiscardM3WorldAuthorityCheckpointAtStartup(server);
    }

    /** Restores all bounded Rust-owned cells after the latest receipt has been reconciled. */
    public static boolean restoreM3WorldAuthorityCheckpoint(Object server, String encodedCheckpoint) {
        return durableRustWorldAuthorityRestoreAllowed(
                        m3TickGateEnabled(),
                        Boolean.getBoolean(M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY),
                        Boolean.getBoolean(M3_PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY))
                && requireLiveServerThread() == server
                && canonicalM3WorldAuthorityCheckpoint(encodedCheckpoint)
                && nativeRestoreM3WorldAuthorityCheckpoint(server, encodedCheckpoint);
    }

    static boolean durableRustWorldAuthorityRestoreAllowed(
            boolean tickGateEnabled, boolean durableCommitPolicyEnabled, boolean recoveryCapabilityEnabled) {
        return tickGateEnabled && (durableCommitPolicyEnabled || recoveryCapabilityEnabled);
    }

    /** Encodes Rust's checkpoint for the exact applied receipt before Java persists that receipt. */
    public static String encodeM3WorldAuthorityCheckpoint(Object server, String encodedReceipt) {
        if (!m3TickGateEnabled()
                || !m3WorldCommitParticipantAuthorityEnabled()
                || !Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                || requireLiveServerThread() != server
                || !canonicalM3PersistenceReceipt(encodedReceipt)) {
            return "";
        }
        String encoded = nativeEncodeM3WorldAuthorityCheckpoint(server, encodedReceipt);
        return canonicalM3WorldAuthorityCheckpoint(encoded) ? encoded : "";
    }

    /** Rebuilds the exact one-cell checkpoint after a recovered first durable world revision. */
    public static String reconstructInitialM3WorldAuthorityCheckpoint(Object server, String encodedReceipt) {
        if (!durableRustWorldAuthorityRestoreAllowed(
                m3TickGateEnabled(),
                Boolean.getBoolean(M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY),
                Boolean.getBoolean(M3_PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY))
                || requireLiveServerThread() != server
                || !canonicalM3PersistenceReceipt(encodedReceipt)) {
            return "";
        }
        String encoded = nativeReconstructInitialM3WorldAuthorityCheckpoint(server, encodedReceipt);
        return canonicalM3WorldAuthorityCheckpoint(encoded) ? encoded : "";
    }

    /** Returns Rust-decoded checkpoint cells for startup receipt validation and live-world checks. */
    public static String describeM3WorldAuthorityCheckpointCells(Object server, String encodedCheckpoint) {
        if (!m3StartupAuthorityEnabled()
                || server == null
                || SERVER.get() != server
                || !isCurrentThread(SERVER_THREAD.get())
                || serverStopped
                || !canonicalM3WorldAuthorityCheckpoint(encodedCheckpoint)) {
            return "";
        }
        return nativeDescribeM3WorldAuthorityCheckpointCells(server, encodedCheckpoint);
    }

    /**
     * Drops Rust's in-memory cell ownership after Java has durably recorded an incomplete checkpoint.
     * This downgrade remains available when durable player-action commits are disabled so persisted Rust
     * ownership can be safely transferred to Java before a write.
     */
    public static boolean invalidateM3WorldAuthorityCheckpoint(Object server) {
        return m3StartupAuthorityEnabled()
                && requireLiveServerThread() == server
                && nativeInvalidateM3WorldAuthorityCheckpoint(server);
    }

    public static boolean beginM3RepeatJavaTransfer(Object server) {
        if (!m3StartupAuthorityEnabled() || requireLiveServerThread() != server) {
            throw new IllegalStateException("M3 Java ownership transfer requires live startup authority");
        }
        int reservation = nativeBeginM3RepeatJavaTransfer(server);
        if (reservation != 0 && reservation != 1) {
            throw new IllegalStateException("M3 repeat action gate cannot reserve the Java ownership transfer");
        }
        return reservation == 1;
    }

    public static void failM3RepeatJavaTransfer(Object server) {
        if (requireLiveServerThread() == server) {
            nativeFailM3RepeatJavaTransfer(server);
        }
    }

    /** Publishes a commit as durable only after the Java save participant and exact chunk were read back. */
    public static String recordM3WorldDurableReceipt(Object server, String encodedReceipt) {
        if (m3TickGateEnabled()
                && m3WorldCommitParticipantAuthorityEnabled()
                && requireLiveServerThread() == server
                && canonicalM3PersistenceReceipt(encodedReceipt)) {
            return nativeRecordM3WorldDurableReceipt(server, encodedReceipt);
        }
        return "";
    }

    private static boolean m3WorldCommitParticipantAuthorityEnabled() {
        return !Boolean.getBoolean("rsfabric.m3.javaWorldAuthority")
                || Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit");
    }

    private static boolean canonicalM3PersistenceReceipt(String encodedReceipt) {
        if (encodedReceipt == null || encodedReceipt.isEmpty() || encodedReceipt.length() > 4096) {
            return false;
        }
        for (int index = 0; index < encodedReceipt.length(); index++) {
            if (encodedReceipt.charAt(index) > 0x7f) {
                return false;
            }
        }
        return encodedReceipt.startsWith("RSFCP|1|");
    }

    private static boolean canonicalM3WorldAuthorityCheckpoint(String encodedCheckpoint) {
        if (encodedCheckpoint == null
                || encodedCheckpoint.isEmpty()
                || encodedCheckpoint.length() > 44 * 1024
                || !encodedCheckpoint.startsWith("RSFWA|1|")) {
            return false;
        }
        for (int index = 0; index < encodedCheckpoint.length(); index++) {
            if (encodedCheckpoint.charAt(index) > 0x7f) {
                return false;
            }
        }
        return true;
    }

    private static boolean canonicalUuid(String value) {
        if (value == null) {
            return false;
        }
        try {
            UUID parsed = UUID.fromString(value);
            return !parsed.equals(new UUID(0, 0)) && parsed.toString().equals(value);
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static boolean canonicalResourceIdentifier(String value) {
        return value != null
                && value.length() <= 256
                && value.matches("[a-z0-9_.-]+:[a-z0-9_./-]+");
    }

    private static native void onPhase8PromotionSavedState(
            long sequence, String modState, String playerUuid, int diamondCount);

    private static native void onPhase8PromotionSaveFailed(String message);

    private static native void onPhase8PromotionWorldStateRestored(
            String worldId, String profileSha256, long sequence, String modState);

    private static native void onPhase8PromotionPlayerRestored(
            String worldId, String profileSha256, String playerUuid, int diamondCount);

    /** Closes Rust event dispatch after a runtime policy invalidation. */
    static void reportRuntimeRequirement(String kind, String subject) {
        reportRuntimeRequirement(
                RUNTIME_DISPATCH_ADMISSION, kind, subject, Phase4NativeEventBridge::onRuntimeRequirement);
    }

    static void reportRuntimeRequirement(
            RuntimeDispatchAdmission admission,
            String kind,
            String subject,
            BiConsumer<String, String> publish) {
        if (kind == null
                || kind.isEmpty()
                || subject == null
                || subject.isEmpty()
                || kind.length() > MAX_RUNTIME_REQUIREMENT_KIND_CHARS
                || subject.length() > MAX_RUNTIME_REQUIREMENT_SUBJECT_CHARS) {
            kind = "observer-failure";
            subject = "invalid runtime requirement report input";
        }
        String reportedKind = kind;
        String reportedSubject = subject;
        admission.invalidate(() -> publish.accept(reportedKind, reportedSubject));
    }

    /** Resolves the effective level name with the JDK properties parser Minecraft uses. */
    public static String resolveWorldName(String gameDirectory) {
        try {
            Path serverProperties = Path.of(gameDirectory).resolve("server.properties");
            M3PlayerSessionAuthorization authorization = M3_PLAYER_SESSION_AUTHORIZATION.get();
            Properties properties;
            if (authorization != null) {
                properties = authorization.loadProperties(serverProperties);
            } else {
                properties = new Properties();
                try (InputStream input = Files.newInputStream(serverProperties)) {
                    properties.load(input);
                }
            }
            return properties.getProperty("level-name", "world");
        } catch (IOException | IllegalArgumentException error) {
            throw new IllegalStateException("could not resolve the Minecraft world name", error);
        }
    }

    public static native void onJavaOwnedTypeRegistered(
            String registryKey, String typeId, String runtimeClass);

    public static native void onJavaOwnedTypeRegisteredWithMask(
            String registryKey, String typeId, String runtimeClass, int contaminationMask);

    /** Returns 1 for Java-owned and 0 for unclassified. */
    public static native int classifyType(String registryKey, String typeId);

    /** Observes a live Java object for one exact registered type without retaining it. */
    public static native int onJavaOwnedTypeInstance(
            String registryKey, String typeId, Object instance);

    /** Retains a live, exact Java-owned BlockEntity and returns its generation-aware native handle. */
    public static long observeJavaBlockEntity(Object instance) {
        if (instance == null) {
            throw new IllegalArgumentException("Java BlockEntity observation needs an instance");
        }
        requireLiveServerThread();
        return nativeObserveJavaBlockEntity(instance);
    }

    /** Removes one previously observed Java-owned BlockEntity after the world releases it. */
    public static void releaseObservedJavaBlockEntity(long handle) {
        if (handle <= 0) {
            throw new IllegalArgumentException("observed Java BlockEntity release needs a positive handle");
        }
        requireLiveServerThread();
        nativeReleaseObservedJavaBlockEntity(handle);
    }

    private static native long nativeObserveJavaBlockEntity(Object instance);

    private static native void nativeReleaseObservedJavaBlockEntity(long handle);

    public static long requestJavaMaterialization(Object server, long rustObjectId) {
        if (rustObjectId <= 0 || requireLiveServerThread() != server) {
            throw new IllegalStateException(
                    "Java object materialization must use a positive Rust object id on the captured server thread");
        }
        return nativeRequestJavaMaterialization(server, rustObjectId);
    }

    /** Returns null only when the supplied handle is stale or invalid. */
    public static Object resolveJavaObject(long handle) {
        requireLiveServerThread();
        return nativeResolveJavaObject(handle);
    }

    public static void releaseJavaObject(long rustObjectId, long handle) {
        if (rustObjectId <= 0) {
            throw new IllegalStateException("Java object release needs a positive Rust object id");
        }
        requireLiveServerThread();
        nativeReleaseJavaObject(rustObjectId, handle);
    }

    private static native long nativeRequestJavaMaterialization(Object server, long rustObjectId);

    private static native Object nativeResolveJavaObject(long handle);

    private static native void nativeReleaseJavaObject(long rustObjectId, long handle);

    public static void validatePhase7ContaminationCheckpoint(int stage) {
        requireLiveServerThread();
        nativeValidatePhase7ContaminationCheckpoint(stage);
    }

    private static native void nativeValidatePhase7ContaminationCheckpoint(int stage);

    public static void validatePhase10ContaminationCheckpoint(int stage) {
        requireLiveServerThread();
        nativeValidatePhase10ContaminationCheckpoint(stage);
    }

    private static native void nativeValidatePhase10ContaminationCheckpoint(int stage);

    public interface JavaObjectMaterializer {
        JavaObjectMaterialization materialize(long rustObjectId, Object server);

        void rollback(long rustObjectId, Object server, Object instance);
    }

    /** Installs the Fabric-owned factory used only for explicit Rust materialization requests. */
    public static void installJavaObjectMaterializer(JavaObjectMaterializer materializer) {
        if (materializer == null || !JAVA_OBJECT_MATERIALIZER.compareAndSet(null, materializer)) {
            throw new IllegalStateException("Java object materializer was missing or installed more than once");
        }
    }

    /** Called synchronously by Rust while servicing a Java access on the Minecraft server thread. */
    public static JavaObjectMaterialization materializeJavaObject(long rustObjectId, Object server) {
        JavaObjectMaterializer materializer = JAVA_OBJECT_MATERIALIZER.get();
        if (rustObjectId <= 0 || materializer == null || requireLiveServerThread() != server) {
            throw new IllegalStateException("Java object materialization request is invalid or unregistered");
        }
        return materializer.materialize(rustObjectId, server);
    }

    /** Coarse metadata captured atomically with the Java-owned object reference. */
    public record JavaObjectMaterialization(
            Object instance,
            String registryKey,
            String typeId,
            String dimensionKey,
            int blockX,
            int blockZ) {
        public JavaObjectMaterialization {
            if (instance == null || registryKey == null || typeId == null || dimensionKey == null) {
                throw new IllegalArgumentException("Java object materialization metadata is incomplete");
            }
        }
    }

    /** Removes a Fabric object when Rust cannot commit its JNI handle after creation. */
    public static void rollbackJavaMaterializedObject(long rustObjectId, Object server, Object instance) {
        JavaObjectMaterializer materializer = JAVA_OBJECT_MATERIALIZER.get();
        if (rustObjectId <= 0 || instance == null || materializer == null
                || requireLiveServerThread() != server) {
            throw new IllegalStateException("Java object rollback request is invalid or unregistered");
        }
        materializer.rollback(rustObjectId, server, instance);
    }

    private static Object requireLiveServerThread() {
        Object server = SERVER.get();
        if (server == null || !serverStarted || serverStopped || !isCurrentThread(SERVER_THREAD.get())) {
            throw new IllegalStateException("Java object access requires a live Fabric server");
        }
        return server;
    }

    static boolean isCurrentThread(Thread expected) {
        return expected != null && Thread.currentThread() == expected;
    }

    private static void requireServerLifecycleThread(Object server) {
        try {
            Method isOnThread = server.getClass().getMethod(
                    minecraftServerMethodName(server.getClass().getName(), "isOnThread", "method_18854"));
            if (!Boolean.TRUE.equals(isOnThread.invoke(server))) {
                throw new IllegalStateException(
                        "Fabric server lifecycle must run synchronously on the Minecraft server thread");
            }
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("could not verify the Fabric server lifecycle thread", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Minecraft server lifecycle thread check is unavailable", error);
        }
    }

    static String minecraftServerMethodName(
            String runtimeClassName, String namedMethod, String intermediaryMethod) {
        if (INTERMEDIARY_DEDICATED_SERVER_CLASS.equals(runtimeClassName)) {
            return intermediaryMethod;
        }
        // The production callbacks separately validate the exact pinned server
        // class. Named test fixtures and the Loom development namespace retain
        // their source-level method names.
        return namedMethod;
    }

    public static String minecraftServerRuntimeClass(Object server) {
        if (server == null) {
            throw new IllegalArgumentException("Fabric server lifecycle received a null server");
        }
        Class<?> runtimeClass = server.getClass();
        for (Class<?> type = runtimeClass; type != null; type = type.getSuperclass()) {
            if (type.getName().equals("net.minecraft.server.MinecraftServer")) {
                return runtimeClass.getName();
            }
        }
        throw new IllegalArgumentException(
                "Fabric lifecycle object is not a MinecraftServer: " + runtimeClass.getName());
    }

    public static void registerRustServerTickDispatcher(Method dispatcher) {
        if (dispatcher == null
                || !Modifier.isStatic(dispatcher.getModifiers())
                || dispatcher.getParameterCount() != 2
                || dispatcher.getParameterTypes()[0] != Object.class
                || dispatcher.getParameterTypes()[1] != long.class
                || dispatcher.getReturnType() != long.class) {
            throw new IllegalArgumentException("Rust Fabric dispatcher must have signature (Object,long)long");
        }
        if (!RUST_EVENT_DISPATCHER.compareAndSet(null, dispatcher)) {
            throw new IllegalStateException("Rust Fabric event dispatcher was registered more than once");
        }
        onTickListenerRegistered();
    }

    /** Called by Rust once per fixed tick only when the listener-interest bit is set. */
    public static long dispatchRustServerTick(long sequence) {
        Object server = SERVER.get();
        if (server == null || !serverStarted || serverStopped) {
            throw new IllegalStateException("cannot dispatch a Rust tick before the Fabric server is running");
        }
        Method dispatcher = RUST_EVENT_DISPATCHER.get();
        if (dispatcher == null) {
            throw new IllegalStateException("Rust tick dispatch has no registered Fabric listener");
        }

        CompletableFuture<Long> dispatched = new CompletableFuture<>();
        Runnable invoke = () -> {
            if (ACTIVE_RUST_DISPATCH_SEQUENCE.get() != null) {
                dispatched.completeExceptionally(new IllegalStateException("nested Rust dispatch is unsupported"));
                return;
            }
            ACTIVE_RUST_DISPATCH_SEQUENCE.set(sequence);
            try {
                Object result = dispatcher.invoke(null, server, sequence);
                if (!(result instanceof Long observed) || observed.longValue() != sequence) {
                    throw new IllegalStateException(
                            "Fabric event returned " + result + " for Rust tick " + sequence);
                }
                dispatched.complete(observed);
            } catch (InvocationTargetException error) {
                dispatched.completeExceptionally(error.getCause());
            } catch (Throwable error) {
                dispatched.completeExceptionally(error);
            } finally {
                ACTIVE_RUST_DISPATCH_SEQUENCE.remove();
            }
        };

        try {
            // The Fabric test server is launched on its own Java thread, while Rust
            // invokes this method from the Valence runtime thread.
            Method execute = server.getClass().getMethod("execute", Runnable.class);
            Runnable queuedDispatch = () -> {
                if (!RUNTIME_DISPATCH_ADMISSION.runIfOpen(invoke)) {
                    dispatched.complete(0L);
                }
            };
            boolean submitted = RUNTIME_DISPATCH_ADMISSION.submitIfOpen(
                    () -> execute.invoke(server, queuedDispatch));
            if (!submitted) {
                return 0L;
            }
            long observed = dispatched.get(30, TimeUnit.SECONDS);
            if (observed != sequence) {
                throw new IllegalStateException(
                        "Fabric event completed Rust tick " + observed + ", expected " + sequence);
            }
            return observed;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for the Fabric tick event", error);
        } catch (ReflectiveOperationException | java.util.concurrent.TimeoutException error) {
            throw new IllegalStateException("could not dispatch Rust tick on the Fabric server thread", error);
        } catch (java.util.concurrent.ExecutionException error) {
            throw new IllegalStateException("Fabric tick event failed", error.getCause());
        }
    }

    static Long activeRustDispatchSequence() {
        return ACTIVE_RUST_DISPATCH_SEQUENCE.get();
    }

    static void reportGeneratedClassRuntimeRequirement(String subject) {
        Long sequence = ACTIVE_RUST_DISPATCH_SEQUENCE.get();
        if (sequence == null || subject == null || subject.isEmpty()
                || subject.length() > MAX_RUNTIME_REQUIREMENT_SUBJECT_CHARS) {
            throw new SecurityException("generated-class runtime requirement has no active bounded Rust dispatch");
        }
        if (!RUNTIME_DISPATCH_ADMISSION.invalidate(
                () -> onRuntimeRequirement("unplanned-class-definition", subject))) {
            throw new SecurityException("generated-class runtime requirement could not close Rust dispatch");
        }
    }

    public static long writeAndReadRustTickState(Object server, long rustTick) {
        if (SERVER.get() != server) {
            throw new IllegalStateException(
                    "Rust callback server identity mismatch: captured="
                            + describeServer(SERVER.get()) + ", tick=" + describeServer(server));
        }
        try {
            Field field = rustTickField(server);
            field.setLong(server, rustTick);
            return field.getLong(server);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Rust callback could not access the Mixin-owned tick state", error);
        }
    }

    public static long readRustTickState(Object server) {
        try {
            Field field = rustTickField(server);
            return field.getLong(server);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 4 Mixin tick state is unavailable", error);
        }
    }

    private static Field rustTickField(Object server) throws NoSuchFieldException {
        for (Class<?> type = server.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(RUST_TICK_FIELD);
                if (!type.getName().equals("net.minecraft.server.MinecraftServer")) {
                    throw new NoSuchFieldException(
                            RUST_TICK_FIELD + " was not declared on MinecraftServer");
                }
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException missingOnThisClass) {
                if (type.getName().equals("net.minecraft.server.MinecraftServer")) {
                    throw missingOnThisClass;
                }
            }
        }
        throw new NoSuchFieldException("MinecraftServer hierarchy has no " + RUST_TICK_FIELD);
    }

    public static void serverStarted(Object server) {
        minecraftServerRuntimeClass(server);
        requireServerLifecycleThread(server);
        M3PlayerSessionAuthorization authorization = M3_PLAYER_SESSION_AUTHORIZATION.get();
        if (authorization != null) {
            String bind = requireM3PlayerSessionJavaListener(server, authorization);
            System.out.printf(
                    "RS_FABRIC_M3_JAVA_SERVER_LISTENER_VERIFIED bind=%s properties_sha256=%s online_mode=%s rcon_listener=disabled query_listener=disabled%n",
                    bind,
                    authorization.serverPropertiesSha256(),
                    authorization.expectedOnlineMode());
        }
        Object capturedServer = SERVER.get();
        Thread capturedThread = SERVER_THREAD.get();
        if (capturedServer == null && capturedThread == null) {
            if (!SERVER.compareAndSet(null, server)) {
                throw new IllegalStateException("Fabric runtime replaced or recaptured the MinecraftServer object");
            }
            if (!SERVER_THREAD.compareAndSet(null, Thread.currentThread())) {
                SERVER.compareAndSet(server, null);
                throw new IllegalStateException("Fabric runtime replaced or recaptured the Minecraft server thread");
            }
        } else if (capturedServer != server || capturedThread != Thread.currentThread()) {
            throw new IllegalStateException("Fabric runtime changed the MinecraftServer after early capture");
        }
        serverStopped = false;
        serverStarted = true;
        System.out.printf(
                "RS_FABRIC_PHASE4_SERVER_CAPTURE bridge_class=%s bridge_loader=%s runtime_class=%s identity=%d%n",
                Integer.toHexString(System.identityHashCode(Phase4NativeEventBridge.class)),
                Phase4NativeEventBridge.class.getClassLoader(),
                server.getClass().getName(),
                System.identityHashCode(server));
        onServerStarted(server);
    }

    private static String requireM3PlayerSessionJavaListener(
            Object server, M3PlayerSessionAuthorization authorization) {
        String runtimeClassName = minecraftServerRuntimeClass(server);
        if (!NAMED_DEDICATED_SERVER_CLASS.equals(runtimeClassName)
                && !INTERMEDIARY_DEDICATED_SERVER_CLASS.equals(runtimeClassName)) {
            throw new SecurityException("installed M3 profile received an unexpected Minecraft server class");
        }
        ClassLoader knotLoader = server.getClass().getClassLoader();
        if (knotLoader == null
                || !"net.fabricmc.loader.impl.launch.knot.KnotClassLoader".equals(knotLoader.getClass().getName())) {
            throw new SecurityException("installed M3 server listener is not owned by the active Fabric Knot loader");
        }
        // This verifies Vanilla ServerNetworkIo and Vanilla RCON/query state. Fabric mods are trusted
        // executable code and can create independent sockets outside this listener registry.
        try {
            verifyM3PlayerSessionMinecraftProperties(server, runtimeClassName, knotLoader, authorization);
            InetAddress expectedAddress = authorization.expectedBindInetAddress();
            String networkIoMethod = minecraftServerMethodName(
                    runtimeClassName, "getNetworkIo", "method_3787");
            Object networkIo = server.getClass().getMethod(networkIoMethod).invoke(server);
            boolean intermediary = INTERMEDIARY_DEDICATED_SERVER_CLASS.equals(runtimeClassName);
            String expectedNetworkIoClass = intermediary
                    ? "net.minecraft.class_3242"
                    : "net.minecraft.server.ServerNetworkIo";
            if (networkIo == null
                    || !expectedNetworkIoClass.equals(networkIo.getClass().getName())
                    || networkIo.getClass().getClassLoader() != knotLoader) {
                throw new SecurityException("Minecraft returned an unexpected ServerNetworkIo identity");
            }
            Class<?> networkIoType = Class.forName(expectedNetworkIoClass, false, knotLoader);
            Field channelsField = networkIoType.getDeclaredField(intermediary ? "field_14106" : "channels");
            if (!List.class.isAssignableFrom(channelsField.getType()) || !channelsField.trySetAccessible()) {
                throw new SecurityException("pinned ServerNetworkIo channel list is inaccessible or changed type");
            }
            Object channelList = channelsField.get(networkIo);
            if (!(channelList instanceof List<?> channels) || channels.size() != 1) {
                throw new SecurityException("Minecraft server must retain exactly one listener in the bounded M3 profile");
            }
            Object bindFuture = channels.get(0);
            Class<?> channelFutureType = Class.forName("io.netty.channel.ChannelFuture", false, knotLoader);
            if (!channelFutureType.isInstance(bindFuture)
                    || bindFuture.getClass().getClassLoader() != knotLoader
                    || !(Boolean) channelFutureType.getMethod("isDone").invoke(bindFuture)
                    || !(Boolean) channelFutureType.getMethod("isSuccess").invoke(bindFuture)
                    || channelFutureType.getMethod("cause").invoke(bindFuture) != null) {
                throw new SecurityException("Minecraft server listener bind did not complete successfully");
            }
            Object channel = channelFutureType.getMethod("channel").invoke(bindFuture);
            if (channel == null
                    || !List.of(
                                    "io.netty.channel.socket.nio.NioServerSocketChannel",
                                    "io.netty.channel.epoll.EpollServerSocketChannel")
                            .contains(channel.getClass().getName())
                    || channel.getClass().getClassLoader() != knotLoader) {
                throw new SecurityException("Minecraft retained an unexpected server listener channel");
            }
            Object localAddress = channel.getClass().getMethod("localAddress").invoke(channel);
            return requireM3LoopbackBindAddress(localAddress, expectedAddress, authorization.expectedPort());
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("cannot verify the installed Minecraft listener", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("cannot verify the installed Minecraft listener", error);
        }
    }

    private static void verifyM3PlayerSessionMinecraftProperties(
            Object server,
            String serverClassName,
            ClassLoader knotLoader,
            M3PlayerSessionAuthorization authorization)
            throws ReflectiveOperationException {
        boolean intermediary = INTERMEDIARY_DEDICATED_SERVER_CLASS.equals(serverClassName);
        String getPropertiesMethod = minecraftServerMethodName(serverClassName, "getProperties", "method_16705");
        Object properties = server.getClass().getMethod(getPropertiesMethod).invoke(server);
        String namedPropertiesClass = "net.minecraft.server.dedicated.ServerPropertiesHandler";
        String intermediaryPropertiesClass = "net.minecraft.class_3806";
        String propertiesClassName = intermediary ? intermediaryPropertiesClass : namedPropertiesClass;
        if (properties == null
                || !propertiesClassName.equals(properties.getClass().getName())
                || properties.getClass().getClassLoader() != knotLoader) {
            throw new SecurityException("Minecraft returned an unexpected ServerPropertiesHandler identity");
        }
        String serverIp = (String) readMinecraftMappedField(
                properties,
                namedPropertiesClass,
                intermediaryPropertiesClass,
                "serverIp",
                "field_16829");
        int serverPort = (Integer) readMinecraftMappedField(
                properties,
                namedPropertiesClass,
                intermediaryPropertiesClass,
                "serverPort",
                "field_16837");
        boolean onlineMode = (Boolean) readMinecraftMappedField(
                properties,
                namedPropertiesClass,
                intermediaryPropertiesClass,
                "onlineMode",
                "field_16813");
        boolean enableRcon = (Boolean) readMinecraftMappedField(
                properties,
                namedPropertiesClass,
                intermediaryPropertiesClass,
                "enableRcon",
                "field_16818");
        boolean enableQuery = (Boolean) readMinecraftMappedField(
                properties,
                namedPropertiesClass,
                intermediaryPropertiesClass,
                "enableQuery",
                "field_16819");
        if (!authorization.matchesExpectedBindAddress(serverIp)
                || serverPort != authorization.expectedPort()
                || onlineMode != authorization.expectedOnlineMode()
                || enableRcon
                || enableQuery) {
            throw new SecurityException(
                    "Minecraft server properties differ from the immutable installed M3 authorization snapshot");
        }

        String rconField = intermediary ? "field_13819" : "rconServer";
        String queryField = intermediary ? "field_13816" : "queryResponseHandler";
        if (readDeclaredMinecraftField(server, rconField) != null
                || readDeclaredMinecraftField(server, queryField) != null) {
            throw new SecurityException("Minecraft started an unauthorized RCON or query listener");
        }
    }

    private static Object readMinecraftMappedField(
            Object target,
            String namedClass,
            String intermediaryClass,
            String namedField,
            String intermediaryField)
            throws ReflectiveOperationException {
        String className = target.getClass().getName();
        String fieldName;
        if (namedClass.equals(className)) {
            fieldName = namedField;
        } else if (intermediaryClass.equals(className)) {
            fieldName = intermediaryField;
        } else {
            throw new SecurityException("Minecraft runtime class is outside the pinned named/intermediary mappings");
        }
        return readDeclaredMinecraftField(target, fieldName);
    }

    private static Object readDeclaredMinecraftField(Object target, String fieldName)
            throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(fieldName);
        if (!field.trySetAccessible()) {
            throw new SecurityException("pinned Minecraft runtime field is inaccessible: " + fieldName);
        }
        return field.get(target);
    }

    static String requireM3LoopbackBindAddress(Object localAddress, InetAddress expectedAddress, int expectedPort) {
        if (!(localAddress instanceof InetSocketAddress bind)
                || bind.isUnresolved()
                || bind.getAddress() == null
                || !bind.getAddress().isLoopbackAddress()
                || !bind.getAddress().equals(expectedAddress)
                || bind.getPort() != expectedPort) {
            throw new SecurityException(
                    "Minecraft listener does not match the authorized loopback endpoint: actual="
                            + localAddress + " expected=" + expectedAddress + ":" + expectedPort);
        }
        return bind.getAddress().getHostAddress() + ":" + bind.getPort();
    }

    public static void m3ServerStopping(Object server) {
        if (!m3TickGateEnabled() || SERVER.get() != server || SERVER_THREAD.get() != Thread.currentThread()
                || serverStopped) {
            throw new IllegalStateException("M3 stop start did not match the captured server and owner thread");
        }
        onM3ServerStopping(server);
    }

    public static void recordM3StoppedInventoryHandoff(Object server, String receipt) {
        if (!m3TickGateEnabled() || requireLiveServerThread() != server || !canonicalM3PersistenceReceipt(receipt)) {
            throw new IllegalStateException("M3 stopped inventory handoff requires the exact captured server receipt");
        }
        onM3StoppedInventoryHandoff(server, receipt);
    }

    public static void serverStopped(Object server) {
        if (SERVER.get() != server || SERVER_THREAD.get() != Thread.currentThread() || serverStopped) {
            throw new IllegalStateException("Fabric server stop lifecycle did not match the captured server");
        }
        serverStarted = false;
        serverStopped = true;
        if (!releaseServerReferences(server)) {
            throw new IllegalStateException("Fabric bridge retained or replaced server lifecycle references at stop");
        }
        // Release Rust lifecycle-owned JNI state after the Java session references.
        // The exact server and thread are retained only for completion and join.
        onServerStopped(server);
    }

    private static boolean releaseServerReferences(Object server) {
        boolean materializerReleased = JAVA_OBJECT_MATERIALIZER.getAndSet(null) != null;
        boolean dispatcherReleased = RUST_EVENT_DISPATCHER.getAndSet(null) != null;
        boolean serverReleased = SERVER.compareAndSet(server, null);
        Thread serverThread = SERVER_THREAD.getAndSet(null);
        if (m3TickGateEnabled() && serverReleased && serverThread == Thread.currentThread()) {
            if (!M3_STOPPED_SERVER_THREAD.compareAndSet(null, serverThread)
                    || !M3_STOP_COMPLETION_SERVER.compareAndSet(null, server)) {
                throw new IllegalStateException("M3 stop attempted to replace the retained server capture");
            }
        }
        if (materializerReleased) {
            System.out.println("RS_FABRIC_PHASE6_MATERIALIZER_RELEASED");
        }
        System.out.printf(
                "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=%s server_thread=%s rust_dispatcher=%s java_materializer=%s%n",
                serverReleased, serverThread == Thread.currentThread(), dispatcherReleased, materializerReleased);
        return serverReleased && serverThread == Thread.currentThread();
    }

    /** Called by the owning Rust supervisor after the exact Fabric stop callback has completed. */
    public static boolean joinStoppedM3ServerThread(long timeoutNanos) throws InterruptedException {
        if (!m3TickGateEnabled() || !serverStopped || SERVER.get() != null
                || SERVER_THREAD.get() != null || M3_STOP_COMPLETION_SERVER.get() != null) {
            return false;
        }
        Thread stopped = M3_STOPPED_SERVER_THREAD.getAndSet(null);
        return joinCapturedM3Thread(stopped, timeoutNanos);
    }

    /** How long the supervisor waits for the stop-deadline dump before it lets the run fail without one. */
    static volatile long stopDeadlineDumpTimeoutMillis = 5_000L;

    /**
     * Writes every live thread's stack, with the locks it holds or waits for and any deadlock, to stderr as one
     * block. The write runs on a daemon thread with a timeout, so a writer stuck on a monitor or a blocked stderr
     * pipe cannot hold the supervisor past its deadline. The supervisor's own wait is bounded by the same timeout.
     *
     * @return whether the dump was written before the timeout
     */
    public static boolean dumpThreadsOnStopDeadline() {
        Thread writer = new Thread(() -> System.err.print(stopDeadlineThreadDump()), "rs-fabric-stop-deadline-dump");
        writer.setDaemon(true);
        writer.start();
        try {
            writer.join(stopDeadlineDumpTimeoutMillis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        return !writer.isAlive();
    }

    static String stopDeadlineThreadDump() {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        StringBuilder dump = new StringBuilder("RS_FABRIC_M3_STOP_DEADLINE_THREAD_DUMP begin\n");
        for (ThreadInfo info : threads.dumpAllThreads(true, true)) {
            dump.append('"').append(info.getThreadName()).append("\" id=").append(info.getThreadId())
                    .append(" state=").append(info.getThreadState());
            if (info.getLockName() != null) {
                dump.append(" waiting_on=").append(info.getLockName())
                        .append(" owner=").append(info.getLockOwnerName() == null ? "none" : info.getLockOwnerName());
            }
            dump.append('\n');
            for (StackTraceElement frame : info.getStackTrace()) {
                dump.append("\tat ").append(frame).append('\n');
            }
            for (MonitorInfo monitor : info.getLockedMonitors()) {
                dump.append("\tlocked monitor ").append(monitor.getClassName()).append('@')
                        .append(Integer.toHexString(monitor.getIdentityHashCode()))
                        .append(" at ").append(monitor.getLockedStackFrame()).append('\n');
            }
            for (LockInfo lock : info.getLockedSynchronizers()) {
                dump.append("\tlocked synchronizer ").append(lock.getClassName()).append('@')
                        .append(Integer.toHexString(lock.getIdentityHashCode())).append('\n');
            }
        }
        long[] deadlocked = threads.findDeadlockedThreads();
        if (deadlocked != null) {
            dump.append("deadlocked_thread_ids=").append(Arrays.toString(deadlocked)).append('\n');
        }
        return dump.append("RS_FABRIC_M3_STOP_DEADLINE_THREAD_DUMP end\n").toString();
    }

    static boolean joinCapturedM3Thread(Thread captured, long timeoutNanos) throws InterruptedException {
        if (captured == null || captured == Thread.currentThread()
                || timeoutNanos <= 0 || timeoutNanos > M3_MAX_THREAD_JOIN_NANOS) {
            return false;
        }
        long started = System.nanoTime();
        captured.join(timeoutNanos / 1_000_000L, (int) (timeoutNanos % 1_000_000L));
        return !captured.isAlive() && System.nanoTime() - started < timeoutNanos;
    }

    /**
     * A refusal recorded for the server that was stopping when it happened. A refusal after the durable receipt
     * may find no bound player session to fail, so the stop itself must carry the failure to the runtime. The
     * owner keeps the refusal from reaching the stop of any other server in the same JVM.
     */
    record RecordedRefusal(Object server, String failure) {}

    /**
     * Guards the refused-stop slot and the completed-stop marker together. A record and a consume never interleave:
     * a refusal either lands before its stop completes and is carried, or it is reported after the stop.
     */
    static final Object M3_REFUSAL_LOCK = new Object();

    /** Guarded by {@link #M3_REFUSAL_LOCK}. */
    private static RecordedRefusal m3RefusedStop;

    /** Guarded by {@link #M3_REFUSAL_LOCK}: the server whose stop completion most recently ran. */
    private static Object m3CompletedStopServer;

    /** Test seam: runs in the refusal path between its completed-stop check and its store, under the lock. */
    static volatile Runnable refusalCheckedHook = () -> { };

    /** Test seam: runs immediately before each refusal store. Production leaves it empty. */
    static volatile Runnable refusalStoreSeam = () -> { };

    /** The only write to the refused-stop slot. Callers must hold {@link #M3_REFUSAL_LOCK}. */
    private static void storeRefusal(RecordedRefusal refusal) {
        refusalStoreSeam.run();
        m3RefusedStop = refusal;
    }

    /** Reports a refusal that arrives after its stop completed. Production calls the native; unit tests replace it. */
    static volatile java.util.function.Consumer<String> lateRefusalSink =
            Phase4NativeEventBridge::onM3RefusedAfterStopCompletion;

    public static void recordM3RefusedStopFailure(Object server, String failure) {
        recordRefusal(server, failure);
    }

    /** Whether a refusal is recorded and waiting for the stop completion of its server. */
    public static boolean m3RefusedStopFailurePending() {
        synchronized (M3_REFUSAL_LOCK) {
            return m3RefusedStop != null;
        }
    }

    static void recordRefusal(Object server, String failure) {
        if (server == null || failure == null || failure.isBlank()) {
            return;
        }
        boolean afterCompletion;
        synchronized (M3_REFUSAL_LOCK) {
            afterCompletion = server == m3CompletedStopServer;
            refusalCheckedHook.run();
            if (!afterCompletion) {
                storeRefusal(new RecordedRefusal(server, failure));
            }
        }
        if (afterCompletion) {
            // Nothing can consume a refusal for a stop that has completed, so fail the process rather than drop it.
            lateRefusalSink.accept(failure);
        }
    }

    /**
     * Takes the refusal recorded for the stop that is completing. The slot is cleared whatever its owner, so
     * nothing survives the completion. A refusal owned by another server is discarded, not carried.
     */
    public static String consumeM3RefusedStopFailure(Object completedServer) {
        RecordedRefusal recorded;
        synchronized (M3_REFUSAL_LOCK) {
            m3CompletedStopServer = completedServer;
            recorded = m3RefusedStop;
            m3RefusedStop = null;
        }
        if (recorded == null) {
            return null;
        }
        if (recorded.server() == completedServer) {
            return recorded.failure();
        }
        System.err.printf("RS_FABRIC_M3_REFUSED_STOP_DISCARDED owner=other reason=%s%n",
                recorded.failure().replace(' ', '_'));
        return null;
    }

    /** Pure merge of the stop completion failure with a recorded refusal (both optional). */
    static String combineStopFailure(String completionFailure, String refusedStopFailure) {
        if (refusedStopFailure == null || refusedStopFailure.isBlank()) {
            return completionFailure;
        }
        if (completionFailure == null || completionFailure.isBlank()) {
            return refusedStopFailure;
        }
        return completionFailure + "; " + refusedStopFailure;
    }

    public static void serverStopCallbackComplete(Object server, String failure) {
        if (SERVER.get() == server && SERVER_THREAD.get() == Thread.currentThread()) {
            releaseServerReferences(server);
        }
        boolean completionMatched = !m3TickGateEnabled()
                || (M3_STOPPED_SERVER_THREAD.get() == Thread.currentThread()
                        && M3_STOP_COMPLETION_SERVER.compareAndSet(server, null));
        boolean referencesReleased = completionMatched && SERVER.get() == null
                && SERVER_THREAD.get() == null
                && JAVA_OBJECT_MATERIALIZER.get() == null
                && RUST_EVENT_DISPATCHER.get() == null;
        // The refusal belongs to this stop only, and consuming it clears the slot.
        String completionFailure = combineStopFailure(failure, consumeM3RefusedStopFailure(server));
        if (!referencesReleased) {
            String referenceFailure = "Fabric server-stop completion did not match the capture and release its lifecycle references";
            completionFailure = completionFailure == null || completionFailure.isBlank()
                    ? referenceFailure
                    : completionFailure + "; " + referenceFailure;
        }
        onServerStopCallbackComplete(server, completionFailure == null ? "" : completionFailure);
    }

    public static void phase8PromotionSavedStateVerified(
            Object server, long sequence, String modState, String playerUuid, int diamondCount) {
        requirePhase8PromotionProbeCallback(server);
        if (sequence < 1 || modState == null || playerUuid == null || diamondCount < 0) {
            throw new IllegalArgumentException("Phase 8 promotion save proof is incomplete");
        }
        onPhase8PromotionSavedState(sequence, modState, playerUuid, diamondCount);
    }

    public static void phase8PromotionSaveFailed(Object server, String message) {
        requirePhase8PromotionProbeCallback(server);
        onPhase8PromotionSaveFailed(message == null ? "unknown save verification failure" : message);
    }

    public static void phase8PromotionWorldStateRestored(
            Object server, String worldId, String profileSha256, long sequence, String modState) {
        requirePhase8PromotionProbeCallback(server);
        if (worldId == null || profileSha256 == null || sequence < 1 || modState == null) {
            throw new IllegalArgumentException("Phase 8 restored world evidence is incomplete");
        }
        onPhase8PromotionWorldStateRestored(worldId, profileSha256, sequence, modState);
    }

    public static void phase8PromotionPlayerRestored(
            Object server, String worldId, String profileSha256, String playerUuid, int diamondCount) {
        requirePhase8PromotionProbeCallback(server);
        if (worldId == null || profileSha256 == null || playerUuid == null || diamondCount < 0) {
            throw new IllegalArgumentException("Phase 8 restored player evidence is incomplete");
        }
        onPhase8PromotionPlayerRestored(worldId, profileSha256, playerUuid, diamondCount);
    }

    private static void requirePhase8PromotionProbeCallback(Object server) {
        if (server == null) {
            throw new IllegalArgumentException("Phase 8 promotion callback requires its live server");
        }
        ClassLoader serverLoader = server.getClass().getClassLoader();
        if (serverLoader == null
                || !"net.fabricmc.loader.impl.launch.knot.KnotClassLoader"
                        .equals(serverLoader.getClass().getName())) {
            throw new IllegalStateException("Phase 8 promotion callback did not originate in the active Knot server");
        }
        try {
            Class<?> trustedProbe = Class.forName(
                    "dev.rsfabric.frontend.Phase4EventProbeMod", false, serverLoader);
            Class<?> caller = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                    .walk(frames -> frames
                            .map(StackWalker.StackFrame::getDeclaringClass)
                            .filter(type -> type.getClassLoader() == serverLoader)
                            .findFirst()
                            .orElse(null));
            if (caller != trustedProbe) {
                throw new IllegalStateException("Phase 8 promotion callback was not made by its registered probe Mod");
            }
            Method isOnThread = server.getClass().getMethod(
                    minecraftServerMethodName(server.getClass().getName(), "isOnThread", "method_18854"));
            if (!Boolean.TRUE.equals(isOnThread.invoke(server))) {
                throw new IllegalStateException("Phase 8 promotion callback must run on the Minecraft server thread");
            }
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("could not validate the Phase 8 server thread", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not validate the Phase 8 promotion callback", error);
        }
    }

    public static synchronized void startFabricServer(String mainClass, String[] arguments) {
        if (launcherThread != null) {
            throw new IllegalStateException("embedded Fabric server was already started");
        }
        if (Phase4NativeEventBridge.class.getClassLoader() != ClassLoader.getSystemClassLoader()) {
            throw new IllegalStateException("JNI bridge is not defined by the JVM system class loader");
        }
        if ("1".equals(System.getenv("RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF"))) {
            // The embedded console reader can outlive the Minecraft server thread.
            // Keep process stdin available to the supervised Full Java child.
            System.setIn(InputStream.nullInputStream());
        }
        System.out.println("RS_FABRIC_PHASE4_BRIDGE_LOADER system");
        launcherThread = new Thread(() -> {
            try {
                Class<?> launcher = Class.forName(mainClass, true, ClassLoader.getSystemClassLoader());
                Method main = launcher.getMethod("main", String[].class);
                main.invoke(null, (Object) arguments.clone());
            } catch (InvocationTargetException error) {
                reportLaunchFailure(error.getCause());
            } catch (ReflectiveOperationException | LinkageError error) {
                reportLaunchFailure(error);
            }
        }, "rs-fabric-embedded-server");
        launcherThread.setContextClassLoader(ClassLoader.getSystemClassLoader());
        launcherThread.setDaemon(false);
        launcherThread.start();
    }

    /** Captures the exact Minecraft server thread before world startup can fail. */
    public static synchronized void serverStarting(Object server) {
        if (!m3StartupAuthorityEnabled()) {
            throw new IllegalStateException("early server capture requires M3 startup authority support");
        }
        minecraftServerRuntimeClass(server);
        if (SERVER.get() != null || SERVER_THREAD.get() != null || serverStarted || serverStopped) {
            throw new IllegalStateException("Fabric runtime replaced or recaptured the MinecraftServer before startup");
        }
        SERVER_THREAD.set(Thread.currentThread());
        SERVER.set(server);
        serverStarted = false;
        serverStopped = false;
        System.out.printf(
                "RS_FABRIC_PHASE4_SERVER_CAPTURE stage=starting bridge_class=%s bridge_loader=%s runtime_class=%s identity=%d thread=%s%n",
                Integer.toHexString(System.identityHashCode(Phase4NativeEventBridge.class)),
                Phase4NativeEventBridge.class.getClassLoader(),
                server.getClass().getName(),
                System.identityHashCode(server),
                Thread.currentThread().getName());
        onServerStarting(server);
    }

    /** Reports an in-flight Fabric launch or the Minecraft thread handoff before Mixin capture. */
    public static boolean isStartupOrServerThreadAlive() {
        Thread current = launcherThread;
        Thread serverThread = SERVER_THREAD.get();
        if ((current != null && current.isAlive()) || (serverThread != null && serverThread.isAlive())) {
            return true;
        }
        if (SERVER.get() != null) {
            return false;
        }
        // Minecraft starts this dedicated thread immediately before entering
        // MinecraftServer.runServer(), where the Mixin captures its exact
        // object/thread. Keep startup pending during that scheduling handoff.
        return hasLiveUncapturedMinecraftServerThread();
    }

    static boolean hasLiveUncapturedMinecraftServerThread() {
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (MINECRAFT_SERVER_THREAD_NAME.equals(thread.getName()) && thread.isAlive()) {
                return true;
            }
        }
        return false;
    }

    private static void reportLaunchFailure(Throwable error) {
        launchFailure = error.toString();
        onLaunchFailure(launchFailure);
    }

    public static synchronized void requestStop() {
        Object server = SERVER.get();
        if (server == null || serverStopped || SERVER_THREAD.get() == null) {
            throw new IllegalStateException("cannot stop Fabric server outside its captured lifecycle");
        }
        try {
            String runtimeClassName = server.getClass().getName();
            Method execute = server.getClass().getMethod(
                    minecraftServerMethodName(runtimeClassName, "execute", "execute"), Runnable.class);
            Method stop = server.getClass().getMethod(
                    minecraftServerMethodName(runtimeClassName, "stop", "method_3747"), boolean.class);
            execute.invoke(server, (Runnable) () -> {
                try {
                    stop.invoke(server, false);
                } catch (ReflectiveOperationException error) {
                    throw new IllegalStateException("could not stop embedded Fabric server", error);
                }
            });
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not schedule embedded Fabric server stop", error);
        }
    }

    /** Flushes the M3 post-Mixin snapshot after Minecraft has completed its stop lifecycle. */
    public static void flushM3TickGateObservation() {
        if (!Boolean.getBoolean("rsfabric.m3.tickGate")) {
            throw new IllegalStateException("M3 observation flush is unavailable outside the isolated M3 fixture");
        }
        try {
            Class<?> observer = Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent",
                    true,
                    ClassLoader.getSystemClassLoader());
            observer.getMethod("flushM3TickGateObservation").invoke(null);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("post-Mixin M3 observation flush failed", error.getCause());
        } catch (ReflectiveOperationException | LinkageError error) {
            throw new IllegalStateException("post-Mixin observer cannot flush the M3 snapshot", error);
        }
    }

    /** Flushes post-Mixin evidence after an ungated M3 startup has stopped normally. */
    public static void flushM3StartupAuthorityObservation() {
        if (!m3StartupAuthorityEnabled() || m3TickGateEnabled() || !serverStopped) {
            throw new IllegalStateException(
                    "M3 startup observation flush requires a stopped ungated startup-authority server");
        }
        try {
            Class<?> observer = Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent",
                    true,
                    ClassLoader.getSystemClassLoader());
            observer.getMethod("flushM3StartupAuthorityObservation").invoke(null);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("post-Mixin M3 startup observation flush failed", error.getCause());
        } catch (ReflectiveOperationException | LinkageError error) {
            throw new IllegalStateException("post-Mixin observer cannot flush the M3 startup snapshot", error);
        }
    }

    private static String describeServer(Object server) {
        return server == null
                ? "unset"
                : server.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(server));
    }
}

package dev.rsfabric.frontend;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import dev.rsfabric.frontend.M3WorldCommitPersistentState.JavaOwnedWriteAdmission;
import dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin;
import dev.rsfabric.frontend.mixin.M3ServerPlayNetworkHandlerKeepAliveAccessor;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.ClientConnection;
import net.minecraft.network.NetworkSide;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractBlockC2SPacket;
import net.minecraft.network.packet.s2c.play.KeepAliveS2CPacket;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTask;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.Util;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;

/** Runs bounded authenticated Rust transports through real Java ServerPlayerEntity play handlers. */
public final class M3PlayerSessionBridge {
    private static final String SYSTEM_BRIDGE = "dev.rsfabric.bridge.Phase4NativeEventBridge";
    private static final String PLAYER_SESSION_FAILURE_CLOSE_REASON = "Rust player-session bridge failed";
    private static final String PLAYER_ACTION_TRANSACTION_PROPERTY = "rsfabric.m3.playerActionTransactionProbe";
    private static final String PLAYER_ACTION_DISTINCT_SESSION_PROPERTY =
            "rsfabric.m3.playerActionDistinctSessionProbe";
    private static final String PLAYER_ACTION_DURABLE_COMMIT_PROPERTY = "rsfabric.m3.playerActionDurableCommit";
    private static final String PLAYER_BLOCK_PLACEMENT_PROPERTY = "rsfabric.m3.playerPlacementProbe";
    private static final String INJECT_CLEAR_DURABLE_COMMIT_AFTER_RUST_COMMIT_PROPERTY =
            "rsfabric.m3.injectClearDurablePlayerActionCommitAfterRustCommit";
    private static final String PLAYER_ACTION_WORLD_WRITE_FAILURE_PROPERTY =
            "rsfabric.m3.playerActionWorldWriteFailure";
    private static final String PLAYER_ACTION_WORLD_WRITE_FAILURE_AT_CALLBACK_PROPERTY =
            "rsfabric.m3.playerActionWorldWriteFailureAtFabricCallback";
    private static final String PLAYER_ACTION_CROSS_TARGET_PROBE_PROPERTY =
            "rsfabric.m3.playerActionCrossTargetProbe";
    private static final String PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE_PROPERTY =
            "rsfabric.m3.playerActionSameCellJavaFallbackProbe";
    private static final String PLAYER_ACTION_CALLBACK_AFTER_WRITE_CRASH_PROPERTY =
            "rsfabric.m3.crashAfterFabricGoldCallbackWrite";
    private static final String PLAYER_ACTION_JAVA_FALLBACK_AFTER_WRITE_CRASH_PROPERTY =
            "rsfabric.m3.crashAfterJavaFallbackBreakWrite";
    private static final String PLAYERDATA_FORCE_BEFORE_REGION_CRASH_PROPERTY =
            "rsfabric.m3.crashAfterPlayerDataForceBeforeRegionForce";
    private static final String RUST_PLAYER_ACTION_MUTATION_PROPERTY =
            "rsfabric.m3.rustPlayerActionMutation";
    private static final String PLAYER_BLOCK_BREAK_CALLBACK_ID =
            "rsfabric:player-block-break-after";
    private static final PlayerBlockBreakEvents.After FABRIC_BLOCK_BREAK_LISTENER =
            M3PlayerSessionBridge::afterFabricModBlockBreak;
    private static final String INJECT_BIND_FAILURE_PROPERTY = "rsfabric.m3.injectPlayerSessionFailureAfterBind";
    private static final String INJECT_BIND_SETUP_FAILURE_PROPERTY =
            "rsfabric.m3.injectPlayerSessionBindFailureAfterPlayerCreation";
    private static final String INJECT_BIND_CONNECT_FAILURE_PROPERTY =
            "rsfabric.m3.injectPlayerSessionBindFailureAfterPlayerConnect";
    private static final String INJECT_INVENTORY_CALLBACK_AFTER_FENCE_ACK_PROPERTY =
            "rsfabric.m3.injectPlayerInventoryCallbackAfterFenceAckBeforeReplayStart";
    private static final int MAX_PACKETS_PER_TICK = 128;
    private static final int MAX_KEEP_ALIVE_PACKETS_PER_DEFERRED_TICK = 64;
    private static final long KEEP_ALIVE_INTERVAL_MILLIS = 15_000;
    private static final Method SESSION_GENERATIONS = bridgeMethod("m3PlayerSessionGenerations");
    private static final Method SESSION_DESCRIPTOR = bridgeMethod("m3PlayerSessionDescriptor", long.class);
    private static final Method TAKE_INBOUND = bridgeMethod("takeM3PlayerPacket", long.class);
    private static final Method TAKE_INBOUND_KEEP_ALIVE =
            bridgeMethod("takeM3PlayerKeepAlivePacket", long.class);
    private static final Method TAKE_ACTION_PERMIT =
            bridgeMethod("takeM3PlayerActionPermit", long.class, String.class);
    private static final Method ACKNOWLEDGE_ACTION_ABORT = bridgeMethod(
            "acknowledgeM3PlayerActionAbortConsumed", long.class, long.class, String.class);
    private static final Method PUBLISH_OUTBOUND = bridgeMethod("publishM3PlayerPacket", long.class, byte[].class);
    private static final Method BEGIN_DURABLE_OUTBOUND_GATE = bridgeMethod(
            "beginM3PlayerActionDurabilityGate", long.class, long.class);
    private static final Method RELEASE_DURABLE_OUTBOUND_GATE = bridgeMethod(
            "releaseM3PlayerActionDurabilityGate", long.class, long.class);
    private static final Method CLOSE_REQUESTED = bridgeMethod("m3PlayerSessionCloseRequested", long.class);
    private static final Method FINISH_CLOSE = bridgeMethod("finishM3PlayerSessionClose", long.class, int.class);
    private static final Method FINISH_CLOSE_AFTER_SERVER_STOP = bridgeMethod(
            "finishM3PlayerSessionCloseAfterServerStop", long.class, int.class);
    private static final Method FAIL_SESSION = bridgeMethod("failM3PlayerSession", long.class, String.class);
    private static final Method RECORD_REFUSED_STOP =
            bridgeMethod("recordM3RefusedStopFailure", Object.class, String.class);
    private static final Method SESSION_FAILURE = bridgeMethod("m3PlayerSessionFailure", long.class);
    private static final Method TICK_IDEMPOTENCY_KEY = bridgeMethod(
            "m3TickIdempotencyKey", Object.class, long.class);
    private static final Method RECORD_WORLD_SNAPSHOT = bridgeMethod(
            "recordM3WorldSnapshot",
            Object.class,
            long.class,
            long.class,
            int.class,
            long.class,
            String.class,
            int.class,
            int.class,
            String.class,
            int.class,
            String.class,
            String.class,
            int.class,
            int.class,
            int.class,
            String.class,
            int.class,
            int.class,
            String.class,
            String.class,
            int.class,
            String.class,
            int.class,
            String.class,
            int.class);
    private static final Method RECORD_PLAYERDATA_READBACK =
            bridgeMethod("recordM3PlayerDataReadback", Object.class, String.class);
    private static final Method ACKNOWLEDGE_M3_TICK = bridgeMethod(
            "acknowledgeM3Tick", Object.class, long.class, int.class);
    private static final Method BEGIN_PLAYER_ACTION_WORLD_COMMIT = bridgeMethod(
            "beginM3PlayerActionWorldCommit",
            Object.class,
            long.class,
            long.class,
            String.class,
            long.class,
            String.class,
            int.class,
            int.class,
            int.class,
            int.class,
            int.class);
    private static final Method OBSERVE_RUST_PLAYER_ACTION_START = bridgeMethod(
            "observeM3PlayerActionStart",
            Object.class,
            long.class,
            String.class,
            String.class,
            long.class,
            String.class,
            long.class,
            String.class,
            String.class,
            int.class,
            int.class,
            int.class,
            int.class,
            String.class,
            String.class,
            int.class);
    private static final Method CANCEL_RUST_PLAYER_ACTION_START = bridgeMethod(
            "cancelM3PlayerActionStart",
            Object.class,
            long.class,
            long.class,
            String.class,
            long.class,
            String.class,
            int.class,
            int.class,
            int.class,
            int.class);
    private static final Method BEGIN_RUST_PLAYER_ACTION_WORLD_MUTATION = bridgeMethod(
            "beginM3RustPlayerActionWorldMutation",
            Object.class,
            long.class,
            long.class,
            String.class,
            long.class,
            String.class,
            int.class,
            int.class,
            int.class,
            int.class,
            int.class,
            String.class,
            int.class,
            int.class,
            boolean.class,
            boolean.class,
            boolean.class);
    private static final Method BEGIN_RUST_PLAYER_BLOCK_PLACEMENT_WORLD_MUTATION = bridgeMethod(
            "beginM3RustPlayerBlockPlacementWorldMutation",
            Object.class,
            long.class,
            long.class,
            String.class,
            long.class,
            String.class,
            int.class,
            int.class,
            int.class,
            int.class,
            String.class,
            int.class,
            String.class,
            int.class,
            String.class,
            int.class,
            int.class,
            boolean.class);
    private static final Method AUTHORIZE_RUST_PLAYER_ACTION_WORLD_WRITE = bridgeMethod(
            "authorizeM3RustPlayerActionWorldWrite",
            Object.class,
            long.class,
            String.class,
            String.class,
            String.class,
            int.class,
            int.class,
            int.class,
            String.class,
            int.class,
            String.class,
            int.class);
    private static final Method AUTHORIZE_RUST_PLAYER_ACTION_CALLBACK_WORLD_WRITE = bridgeMethod(
            "authorizeM3RustPlayerActionCallbackWorldWrite",
            Object.class,
            long.class,
            String.class,
            String.class,
            String.class,
            int.class,
            int.class,
            int.class,
            String.class,
            String.class,
            int.class,
            String.class,
            int.class);

    private static volatile MinecraftServer boundServer;
    private static final Map<Long, BoundPlayerSession<MinecraftServer, ServerPlayerEntity, ClientConnection, AddressEmbeddedChannel>>
            BOUND_SESSIONS = new LinkedHashMap<>();
    private static long boundGeneration;
    private static ServerPlayerEntity boundPlayer;
    private static ClientConnection boundConnection;
    private static AddressEmbeddedChannel boundChannel;
    private static boolean boundConnectionDisconnectionHandled;
    private static boolean injectedBindFailure;
    private static boolean placementRegistryReported;
    private static boolean injectedBindSetupFailure;
    private static boolean injectedBindConnectFailure;
    private static int observedStartDestroyPackets;
    private static int observedStopDestroyPackets;
    private static long observedPlayerActionGeneration;
    private static long actionTransactionCommitGeneration;
    private static int actionTransactionCommitStartPackets;
    private static int actionTransactionCommitStopPackets;
    private static int observedTargetStateId = -1;
    private static String observedTargetBlockId;
    private static boolean interactionWorldChangeObserved;
    private static BlockPos activeCrossTargetActionPosition;
    private static boolean activeCrossTargetActionStarted;
    private static boolean activeCrossTargetActionStopped;
    private static int observedFabricModMutations;
    private static M3PlayerActionTransaction observedFabricModMutationTransaction;
    private static int observedInventoryCallbackMutations;
    private static boolean injectedWorldSnapshotSequenceMismatch;
    private static boolean injectedPlayerActionWorldWriteFailure;
    private static boolean injectedFabricCallbackAfterWriteCrash;
    private static boolean injectedJavaFallbackAfterWriteCrash;
    private static boolean injectedDurableCommitPropertyClear;
    private static boolean injectedPostAckReplayFault;
    private static boolean queuedPostAckReplayFaultSave;
    private static volatile InventoryCallbackInvocation postAckReplayFaultInvocation;
    private record InventoryCallbackInvocation(
            World world, PlayerEntity player, BlockPos position, BlockState previousState, BlockEntity blockEntity) {}
    private static M3PlayerActionTransaction pendingActionStart;
    private static M3PlayerActionTransaction pendingActionCommit;
    private static volatile boolean javaOwnedRepeatActions;
    private static boolean pendingAirTargetAbortOnly;
    private static boolean pendingJavaFallbackAction;
    private static M3PlayerActionTransaction.JavaFallbackReason pendingJavaFallbackReason;
    private static boolean pendingRustPlayerActionMutationBaseline;
    private static boolean pendingRustPlayerActionMutationActive;
    private static volatile boolean playerBlockBreakCallbackInterest;
    private record PlayerBlockBreakScope(MinecraftServer server, int depth) {}
    private static final ThreadLocal<PlayerBlockBreakScope> PLAYER_BLOCK_BREAK_SCOPE = new ThreadLocal<>();
    private record PendingActionAbortAcknowledgement(long generation, long operationSequence, UUID idempotencyKey) {}
    private static final ThreadLocal<PendingActionAbortAcknowledgement> ACTION_ABORT_ACK_AFTER_HANDLER =
            new ThreadLocal<>();
    private static volatile M3PlayerActionTransaction pendingActionWriteIntent;
    private static volatile M3PlayerActionBlockWriteIntent pendingActionBlockWriteIntent;
    private static volatile M3PlayerActionTransaction pendingDurableOutboundTransaction;
    private static volatile M3WorldCommitPersistentState.Snapshot pendingDurableOutboundCandidate;
    private static MinecraftServer actionReceiptPendingServer;
    private static long pendingActionDeadlineNanos;
    private static boolean actionTransactionCommitObserved;
    private static M3PlayerInventoryCallbackReceipt pendingInventoryCallbackReceipt;
    private static List<ItemStack> pendingInventoryCallbackBaseline;
    private static M3PlayerActionTransaction pendingInventoryCallbackTransaction;
    private record PendingInventoryCallbackPlayerDataReadback(
            MinecraftServer server, long tickSequence, M3PlayerActionTransaction transaction) {}
    private static volatile PendingInventoryCallbackPlayerDataReadback pendingInventoryCallbackPlayerDataReadback;
    private record PendingInventoryCallbackPlayerDataIo(
            PendingInventoryCallbackPlayerDataReadback expected,
            CompletableFuture<M3PlayerDataFileReadback.Result> future) {}
    private static volatile PendingInventoryCallbackPlayerDataIo pendingInventoryCallbackPlayerDataIo;
    private static boolean deferredWorldSaveAfterPlayerDataReadback;
    private static boolean closeRequestedDuringDurableCommitIo;
    private static final ThreadPoolExecutor PLAYERDATA_READBACK_EXECUTOR = new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1),
            runnable -> {
                Thread thread = new Thread(runnable, "rsfabric-m3-playerdata-readback");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());
    private static final M3PlayerInventoryCallbackAdmission INVENTORY_CALLBACK_ADMISSION =
            new M3PlayerInventoryCallbackAdmission();

    record BoundPlayerSession<S, P, C, H>(
            long generation, S server, P player, C connection, H channel, boolean disconnectionHandled) {}

    private M3PlayerSessionBridge() {}

    private static void rememberBoundSession() {
        rememberBoundSession(
                BOUND_SESSIONS,
                boundGeneration,
                boundServer,
                boundPlayer,
                boundConnection,
                boundChannel,
                boundConnectionDisconnectionHandled);
    }

    static <S, P, C, H> BoundPlayerSession<S, P, C, H> restoreBoundSession(
            Map<Long, BoundPlayerSession<S, P, C, H>> sessions, S server, long generation) {
        BoundPlayerSession<S, P, C, H> session = sessions.get(generation);
        if (session != null && session.server() != server) {
            throw new IllegalStateException(
                    "M3 player-session generation " + generation + " belongs to a different Minecraft server");
        }
        return session;
    }

    static <S, P, C, H> void rememberBoundSession(
            Map<Long, BoundPlayerSession<S, P, C, H>> sessions,
            long generation,
            S server,
            P player,
            C connection,
            H channel,
            boolean disconnectionHandled) {
        if (generation > 0 && server != null) {
            sessions.put(
                    generation,
                    new BoundPlayerSession<>(generation, server, player, connection, channel, disconnectionHandled));
        }
    }

    private static void activateBoundSession(MinecraftServer server, long generation) {
        rememberBoundSession();
        BoundPlayerSession<MinecraftServer, ServerPlayerEntity, ClientConnection, AddressEmbeddedChannel> session =
                restoreBoundSession(BOUND_SESSIONS, server, generation);
        boundServer = server;
        boundGeneration = generation;
        boundPlayer = session == null ? null : session.player();
        boundConnection = session == null ? null : session.connection();
        boundChannel = session == null ? null : session.channel();
        boundConnectionDisconnectionHandled = session != null && session.disconnectionHandled();
    }

    private static void clearCurrentBoundSessionContext() {
        boundGeneration = 0;
        boundPlayer = null;
        boundConnection = null;
        boundChannel = null;
        boundConnectionDisconnectionHandled = false;
    }

    private static void activatePreferredBoundSession(MinecraftServer server) {
        M3PlayerActionTransaction pending = pendingActionCommit != null
                ? pendingActionCommit
                : pendingActionStart != null
                        ? pendingActionStart
                        : pendingDurableOutboundTransaction != null
                                ? pendingDurableOutboundTransaction
                                : pendingInventoryCallbackTransaction != null
                                        ? pendingInventoryCallbackTransaction
                                        : pendingActionWriteIntent;
        if (pending != null && BOUND_SESSIONS.containsKey(pending.sessionGeneration())) {
            activateBoundSession(server, pending.sessionGeneration());
        } else if (!BOUND_SESSIONS.isEmpty()) {
            activateBoundSession(server, BOUND_SESSIONS.keySet().iterator().next());
        } else {
            clearCurrentBoundSessionContext();
            boundServer = server;
        }
    }

    /**
     * Services only Vanilla's protocol keepalive while durable commit I/O holds the world tick.
     * Player movement, actions, and all other client frames remain queued for the next admitted tick.
     */
    /**
     * Called from the spawn-preparation mixin on the server thread, before any spawn worldgen. Registers the
     * tracked-cell state so that worldgen writes on worker threads are judged, not refused as unregistered.
     */
    public static void registerWorldCellStateBeforeSpawnPreparation(MinecraftServer server) {
        M3WorldCommitPersistentState.registerBeforeSpawnPreparation(server);
    }

    public static void serviceKeepAliveWhileWorldTickDeferred(MinecraftServer server) {
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("M3 durable-commit keepalive requires the server thread");
        }
        final long[] generations;
        try {
            generations = (long[]) invoke(SESSION_GENERATIONS);
        } catch (Throwable error) {
            server.stop(false);
            throw new IllegalStateException("cannot enumerate M3 sessions during deferred world tick", error);
        }
        try {
            for (long generation : generations) {
                activateBoundSession(server, generation);
                if (boundPlayer == null || boundConnection == null || boundChannel == null) {
                    throw new IllegalStateException(
                            "deferred M3 world tick lost bound player connection for generation " + generation);
                }
                serviceKeepAliveForBoundSession(server, generation);
                rememberBoundSession();
                clearCurrentBoundSessionContext();
            }
            activatePreferredBoundSession(server);
        } catch (Throwable error) {
            server.stop(false);
            System.err.printf(
                    "RS_FABRIC_M3_DEFERRED_WORLD_TICK_SESSION_ENUMERATION_FAILED error=%s message=%s%n",
                    error.getClass().getName(),
                    String.valueOf(error.getMessage()).replace('\n', ' '));
        }
    }

    private static void serviceKeepAliveForBoundSession(MinecraftServer server, long generation) {
        try {
            String failure = (String) invoke(SESSION_FAILURE, generation);
            if (failure != null) {
                throw new IllegalStateException(failure);
            }
            if (Boolean.TRUE.equals(invoke(CLOSE_REQUESTED, generation))) {
                PendingInventoryCallbackPlayerDataIo pendingIo = pendingInventoryCallbackPlayerDataIo;
                boolean playerDataReadbackPending = pendingIo != null
                        && pendingIo.expected().server() == server
                        && pendingIo.expected().transaction().sessionGeneration() == generation;
                boolean durablePlayerActionPending =
                        pendingDurableOutboundTransaction != null
                                && pendingDurableOutboundTransaction.sessionGeneration() == generation;
                if (pendingDurableOutboundCandidate != null && pendingDurableOutboundTransaction == null) {
                    throw new IllegalStateException(
                            "Rust requested player close while the pending durable action identity was incomplete");
                }
                if (playerDataReadbackPending || durablePlayerActionPending) {
                    M3PlayerActionTransaction transaction = playerDataReadbackPending
                            ? pendingIo.expected().transaction()
                            : pendingDurableOutboundTransaction;
                    long tickSequence = playerDataReadbackPending
                            ? pendingIo.expected().tickSequence()
                            : pendingDurableOutboundCandidate == null
                                    ? 0
                                    : pendingDurableOutboundCandidate.sequence();
                    if (transaction == null
                            || transaction.sessionGeneration() != generation
                            || tickSequence <= 0
                            || (durablePlayerActionPending
                                    && (pendingDurableOutboundTransaction == null
                                            || pendingDurableOutboundCandidate == null
                                            || pendingDurableOutboundCandidate.sequence() != tickSequence
                                            || !durablePlayerActionSnapshotMatches(
                                                    pendingDurableOutboundCandidate,
                                                    pendingDurableOutboundTransaction,
                                                    tickSequence)))) {
                        throw new IllegalStateException(
                                "Rust requested player close while the pending durable action identity was incomplete");
                    }
                    if (!closeRequestedDuringDurableCommitIo) {
                        closeRequestedDuringDurableCommitIo = true;
                        System.out.printf(
                                "RS_FABRIC_M3_PLAYER_CLOSE_DEFERRED_FOR_DURABLE_COMMIT sequence=%d "
                                        + "operation_sequence=%d generation=%d%n",
                                tickSequence,
                                transaction.operationSequence(),
                                transaction.sessionGeneration());
                    }
                    return;
                }
                Throwable cleanupFailure = close(server, "Rust transport closed during durable commit I/O", false);
                if (cleanupFailure != null) {
                    throw new IllegalStateException("M3 player-session close failed during deferred world tick", cleanupFailure);
                }
                return;
            }

            int processed = 0;
            while (processed < MAX_KEEP_ALIVE_PACKETS_PER_DEFERRED_TICK) {
                byte[] frame = (byte[]) invoke(TAKE_INBOUND_KEEP_ALIVE, generation);
                if (frame == null) {
                    break;
                }
                boundChannel.writeInbound(Unpooled.wrappedBuffer(frame));
                boundChannel.runPendingTasks();
                processed++;
            }

            ServerPlayNetworkHandler handler = boundPlayer == null ? null : boundPlayer.networkHandler;
            if (handler == null || boundConnection == null || boundChannel == null) {
                throw new IllegalStateException("deferred world tick lost its bound Minecraft player connection");
            }
            M3ServerPlayNetworkHandlerKeepAliveAccessor keepAlive =
                    (M3ServerPlayNetworkHandlerKeepAliveAccessor) handler;
            long now = Util.getMeasuringTimeMs();
            if (now - keepAlive.rsfabric$getLastKeepAliveTime() >= KEEP_ALIVE_INTERVAL_MILLIS) {
                if (keepAlive.rsfabric$isWaitingForKeepAlive()) {
                    handler.disconnect(Text.translatable("disconnect.timeout"));
                } else {
                    keepAlive.rsfabric$setLastKeepAliveTime(now);
                    keepAlive.rsfabric$setKeepAliveId(now);
                    keepAlive.rsfabric$setWaitingForKeepAlive(true);
                    boundConnection.send(new KeepAliveS2CPacket(now));
                    System.out.printf(
                            "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_SENT generation=%d id=%d monotonic_ns=%d%n",
                            generation,
                            now,
                            System.nanoTime());
                }
            }

            tickBoundConnection(boundConnection);
            boundChannel.runPendingTasks();
            boundChannel.flushOutbound();
            publishOutbound(generation);
            boundChannel.checkException();
            failure = (String) invoke(SESSION_FAILURE, generation);
            if (failure != null) {
                throw new IllegalStateException(failure);
            }
        } catch (Throwable error) {
            Throwable cause = error instanceof InvocationTargetException invocation && invocation.getCause() != null
                    ? invocation.getCause()
                    : error;
            try {
                invoke(FAIL_SESSION, generation, cause.getClass().getSimpleName() + ": " + cause.getMessage());
            } catch (Throwable ignored) {
                cause.addSuppressed(ignored);
            }
            Throwable cleanupFailure = close(server, PLAYER_SESSION_FAILURE_CLOSE_REASON, false);
            if (cleanupFailure != null) {
                cause.addSuppressed(cleanupFailure);
            }
            System.err.printf(
                    "RS_FABRIC_M3_DEFERRED_WORLD_TICK_KEEPALIVE_FAILED generation=%d error=%s message=%s%n",
                    generation,
                    cause.getClass().getName(),
                    String.valueOf(cause.getMessage()).replace('\n', ' '));
            server.stop(false);
        }
    }

    /** Called only after the Mixin has consumed a matching Rust tick permit. */
    public static boolean serverTick(MinecraftServer server) {
        long generation = 0;
        try {
            if (!Boolean.getBoolean("rsfabric.m3.tickGate")) {
                return true;
            }
            if (Boolean.getBoolean(PLAYER_BLOCK_PLACEMENT_PROPERTY) && !placementRegistryReported) {
                M3PlayerPersistenceProbe.reportStonePlacementProtocolIds();
                placementRegistryReported = true;
            }
            long[] generations = (long[]) invoke(SESSION_GENERATIONS);
            if (generations.length == 0) {
                if (!BOUND_SESSIONS.isEmpty()) {
                    throw new IllegalStateException(
                            "Rust player sessions disappeared before their Java players closed");
                }
                clearCurrentBoundSessionContext();
                boundServer = server;
                return true;
            }

            for (long activeGeneration : generations) {
                generation = activeGeneration;
                activateBoundSession(server, generation);
                if ((boundPlayer == null || boundConnection == null || boundChannel == null)
                        && !bind(server, generation)) {
                    clearCurrentBoundSessionContext();
                    continue;
                }

                if (Boolean.getBoolean(INJECT_BIND_FAILURE_PROPERTY) && !injectedBindFailure) {
                    injectedBindFailure = true;
                    System.err.printf(
                            "RS_FABRIC_M3_PLAYER_SESSION_FAILURE_INJECTED generation=%d%n",
                            generation);
                    throw new IllegalStateException("injected M3 player-session failure after Java bind");
                }

                String failure = (String) invoke(SESSION_FAILURE, generation);
                if (failure != null) {
                    throw new IllegalStateException(failure);
                }
                if (Boolean.TRUE.equals(invoke(CLOSE_REQUESTED, generation))) {
                    cancelUncommittedPlayerActionOnClose(server, generation);
                    Throwable cleanupFailure = close(server, "Rust transport closed", false);
                    if (cleanupFailure != null) {
                        throw new IllegalStateException("Rust player-session close failed", cleanupFailure);
                    }
                    continue;
                }

                int processed = 0;
                while (processed < MAX_PACKETS_PER_TICK) {
                    byte[] frame = (byte[]) invoke(TAKE_INBOUND, generation);
                    if (frame == null) {
                        break;
                    }
                    boundChannel.writeInbound(Unpooled.wrappedBuffer(frame));
                    boundChannel.runPendingTasks();
                    processed++;
                }

                tickBoundConnection(boundConnection);
                boundChannel.runPendingTasks();
                boundChannel.flushOutbound();
                publishOutbound(generation);
                boundChannel.checkException();

                failure = (String) invoke(SESSION_FAILURE, generation);
                if (failure != null) {
                    throw new IllegalStateException(failure);
                }
                rememberBoundSession();
                clearCurrentBoundSessionContext();
            }
            activatePreferredBoundSession(server);
            return true;
        } catch (Throwable error) {
            Throwable cause = error instanceof InvocationTargetException invocation && invocation.getCause() != null
                    ? invocation.getCause()
                    : error;
            if (generation > 0) {
                try {
                    invoke(FAIL_SESSION, generation, cause.getClass().getSimpleName() + ": " + cause.getMessage());
                } catch (Throwable ignored) {
                    cause.addSuppressed(ignored);
                }
                if (boundGeneration != generation) {
                    try {
                        if (!Boolean.TRUE.equals(invoke(FINISH_CLOSE, generation, -1))) {
                            throw new IllegalStateException(
                                    "Rust player-session close is deferred by an unresolved durable world gate");
                        }
                        System.out.printf(
                                "RS_FABRIC_M3_RUST_PLAYER_SESSION_REJECTED_CLOSED generation=%d%n",
                                generation);
                    } catch (Throwable ignored) {
                        cause.addSuppressed(ignored);
                    }
                }
            }
            System.err.printf(
                    "RS_FABRIC_M3_RUST_PLAYER_SESSION_FAILED generation=%d error=%s message=%s%n",
                    generation,
                    cause.getClass().getName(),
                    String.valueOf(cause.getMessage()).replace('\n', ' '));
            Throwable cleanupFailure = close(server, PLAYER_SESSION_FAILURE_CLOSE_REASON, false);
            if (cleanupFailure != null) {
                cause.addSuppressed(cleanupFailure);
            }
            return false;
        }
    }

    /** Ensures the session's Java player and embedded packet path are released during normal stop. */
    public static void serverStopped(MinecraftServer server) {
        serverStopped(server, null);
    }

    static void serverStopped(
            MinecraftServer server,
            LongFunction<M3PlayerSessionCleanup.Operations> cleanupOperationsFactory) {
        M3DimensionTravelProbe.reportWorldActivityAtStop(server);
        M3TickTransactionApplier.clearInitialCrashRecoveryFixture(server);
        if (actionReceiptPendingServer == server) {
            M3WorldTimeSaveFence.reject(server, "server-stopped-with-unresolved-player-action-receipt");
            actionReceiptPendingServer = null;
        }
        if (!javaOwnedRepeatActions && Boolean.getBoolean("rsfabric.m3.playerInteractionProbe")) {
            long summaryGeneration = actionTransactionCommitObserved
                    ? actionTransactionCommitGeneration
                    : observedPlayerActionGeneration;
            int summaryStartPackets = actionTransactionCommitObserved
                    ? actionTransactionCommitStartPackets
                    : observedStartDestroyPackets;
            int summaryStopPackets = actionTransactionCommitObserved
                    ? actionTransactionCommitStopPackets
                    : observedStopDestroyPackets;
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=%d start_packets=%d stop_packets=%d "
                            + "world_change=%s action_transaction_committed=%s%n",
                    summaryGeneration,
                    summaryStartPackets,
                    summaryStopPackets,
                    interactionWorldChangeObserved,
                    actionTransactionCommitObserved);
            if (FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched()) {
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY_SCOPE scope=%s repeat=true world_change_scope=cumulative%n",
                        actionTransactionCommitObserved ? "last-committed-operation" : "uncommitted-observation");
            }
        }
        if (!javaOwnedRepeatActions && Boolean.getBoolean("rsfabric.m3.playerFabricModMutationProbe")) {
            System.out.printf(
                    "RS_FABRIC_M3_FABRIC_MOD_MUTATION_SUMMARY count=%d world_change=%s%n",
                    observedFabricModMutations,
                    interactionWorldChangeObserved);
        }
        if (Boolean.getBoolean("rsfabric.m3.playerInventoryCallbackProbe")) {
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_SUMMARY count=%d receipt_pending=%s%n",
                    observedInventoryCallbackMutations,
                    pendingInventoryCallbackReceipt != null);
        }
        Throwable failure = null;
        long[] generations;
        try {
            generations = (long[]) invoke(SESSION_GENERATIONS);
        } catch (Throwable error) {
            generations = new long[0];
            failure = error;
        }
        List<Long> cleanupGenerations = new ArrayList<>(BOUND_SESSIONS.keySet());
        for (long generation : generations) {
            if (!cleanupGenerations.contains(generation)) {
                cleanupGenerations.add(generation);
            }
        }
        if (boundGeneration > 0 && !cleanupGenerations.contains(boundGeneration)) {
            cleanupGenerations.add(boundGeneration);
        }
        for (long generation : cleanupGenerations) {
            try {
                activateBoundSession(server, generation);
                M3PlayerSessionCleanup.Operations cleanupOperations = cleanupOperationsFactory == null
                        ? null
                        : cleanupOperationsFactory.apply(generation);
                Throwable closeFailure = close(server, "Minecraft server stopped", true, cleanupOperations);
                if (failure == null) {
                    failure = closeFailure;
                } else if (closeFailure != null) {
                    failure.addSuppressed(closeFailure);
                }
            } catch (Throwable error) {
                if (failure == null) {
                    failure = error;
                } else {
                    failure.addSuppressed(error);
                }
            }
        }
        if (BOUND_SESSIONS.isEmpty()) {
            boundServer = null;
            clearCurrentBoundSessionContext();
        }
        if (failure != null) {
            throw new IllegalStateException("M3 Java player-session cleanup failed during server stop", failure);
        }
        INVENTORY_CALLBACK_ADMISSION.clearServer(server);
    }

    public static void resetPlayerActionProbe() {
        javaOwnedRepeatActions = false;
        M3DimensionTravelProbe.reset();
        if (pendingInventoryCallbackPlayerDataIo != null) {
            throw new IllegalStateException("M3 player-action probe reset cannot discard pending playerdata I/O");
        }
        M3SaveTimingProbeContext.clearQuietly(boundServer);
        if (pendingDurableOutboundTransaction != null || pendingDurableOutboundCandidate != null) {
            rejectPlayerActionWriteIntent(
                    boundServer, "player-action-probe-reset-with-unresolved-packet-durability-gate");
        }
        MinecraftServer unresolvedServer = actionReceiptPendingServer;
        if (unresolvedServer != null) {
            M3WorldTimeSaveFence.reject(unresolvedServer, "player-action-probe-reset-with-unresolved-receipt");
            actionReceiptPendingServer = null;
        }
        observedStartDestroyPackets = 0;
        observedStopDestroyPackets = 0;
        observedPlayerActionGeneration = 0;
        actionTransactionCommitGeneration = 0;
        actionTransactionCommitStartPackets = 0;
        actionTransactionCommitStopPackets = 0;
        observedTargetStateId = -1;
        observedTargetBlockId = null;
        interactionWorldChangeObserved = false;
        activeCrossTargetActionPosition = null;
        activeCrossTargetActionStarted = false;
        activeCrossTargetActionStopped = false;
        observedFabricModMutations = 0;
        observedFabricModMutationTransaction = null;
        observedInventoryCallbackMutations = 0;
        pendingInventoryCallbackReceipt = null;
        pendingInventoryCallbackBaseline = null;
        pendingInventoryCallbackTransaction = null;
        pendingInventoryCallbackPlayerDataReadback = null;
        deferredWorldSaveAfterPlayerDataReadback = false;
        closeRequestedDuringDurableCommitIo = false;
        injectedWorldSnapshotSequenceMismatch = false;
        injectedPlayerActionWorldWriteFailure = false;
        injectedFabricCallbackAfterWriteCrash = false;
        injectedDurableCommitPropertyClear = false;
        pendingActionStart = null;
        M3WorldCommitPersistentState.abortAllRustWorldCellFlights(null);
        pendingActionCommit = null;
        pendingAirTargetAbortOnly = false;
        pendingJavaFallbackAction = false;
        pendingJavaFallbackReason = null;
        pendingRustPlayerActionMutationBaseline = false;
        pendingRustPlayerActionMutationActive = false;
        pendingActionWriteIntent = null;
        pendingActionBlockWriteIntent = null;
        pendingDurableOutboundTransaction = null;
        pendingDurableOutboundCandidate = null;
        pendingActionDeadlineNanos = 0;
        actionTransactionCommitObserved = false;
    }

    static void useJavaOwnedRepeatActionsAtStartup() {
        if (FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched()) {
            javaOwnedRepeatActions = true;
            System.out.println("RS_FABRIC_M3_PLAYER_ACTION_STARTUP_ROUTE owner=java rust_permits=false");
        }
    }

    static boolean usesJavaOwnedRepeatActions() {
        return javaOwnedRepeatActions;
    }

    static void useJavaOwnedRepeatActionsAfterHandoff() {
        javaOwnedRepeatActions = true;
        System.out.println("RS_FABRIC_M3_PLAYER_ACTION_LIVE_ROUTE owner=java rust_permits=false");
    }

    static void registerFabricModBlockBreakCallback() {
        PlayerBlockBreakEvents.AFTER.register(FABRIC_BLOCK_BREAK_LISTENER);
    }

    /** Applies a real Fabric AFTER callback mutation to the exact Rust-bound Java player world. */
    public static void afterFabricModBlockBreak(
            World callbackWorld,
            PlayerEntity callbackPlayer,
            BlockPos position,
            BlockState previousState,
            BlockEntity blockEntity) {
        if (javaOwnedRepeatActions) {
            return;
        }
        if (!Boolean.getBoolean("rsfabric.m3.playerFabricModMutationProbe")) {
            throw new IllegalStateException("M3 Fabric Mod block mutation callback is not admitted");
        }
        if (!(callbackWorld instanceof ServerWorld world)
                || !(callbackPlayer instanceof ServerPlayerEntity player)) {
            throw new IllegalStateException("M3 Fabric block-break callback did not receive server world/player types");
        }
        MinecraftServer server = boundServer;
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("M3 Fabric Mod callback is not on the captured Minecraft server thread");
        }
        M3PlayerActionTransaction actionTransaction = pendingActionCommit;
        boolean repeatAction = FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched();
        if (repeatAction && (!FrontendMixinConfigPlugin.m3RepeatBreakFabricAfterLatched()
                || !FrontendMixinConfigPlugin.repeatBreakRegistrationsReady()
                || !pendingRustPlayerActionMutationActive)) {
            throw new IllegalStateException("M3 repeated Fabric callback has no active Rust mutation");
        }
        boolean crossTargetProbe = Boolean.getBoolean(PLAYER_ACTION_CROSS_TARGET_PROBE_PROPERTY);
        BlockPos target = repeatAction
                ? activeCrossTargetActionPosition
                : M3TickTransactionApplier.interactionPosition();
        boolean exactActionPackets = (crossTargetProbe || repeatAction)
                ? activeCrossTargetActionPosition != null
                        && activeCrossTargetActionPosition.equals(position)
                        && activeCrossTargetActionStarted
                        && activeCrossTargetActionStopped
                : observedStartDestroyPackets == 1 && observedStopDestroyPackets == 1;
        boolean mutationAlreadyObserved = actionTransaction != null
                && observedFabricModMutationTransaction != null
                && observedFabricModMutationTransaction.sameOperation(actionTransaction);
        if (world.getServer() != server
                || actionTransaction == null
                || !M3WorldDimension.matches(world, actionTransaction.dimension())
                || player != boundPlayer
                || player.networkHandler == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || target == null
                || !target.equals(position)
                || !exactActionPackets
                || !"stop".equals(actionTransaction.phase())
                || !"minecraft:gold_block".equals(actionTransaction.resultBlock())
                || actionTransaction.sessionGeneration() != boundGeneration
                || !actionTransaction.playerUuid().equals(player.getUuid())
                || !actionTransaction.position().equals(position)
                || !previousState.isOf(Blocks.GLASS)
                || !world.getBlockState(position).isAir()
                || mutationAlreadyObserved) {
            throw new IllegalStateException("M3 Fabric Mod callback escaped the admitted player/world break boundary"
                    + " exactWorld=" + (actionTransaction != null
                            && M3WorldDimension.matches(world, actionTransaction.dimension()))
                    + " exactPlayer=" + (player == boundPlayer)
                    + " managerRetainsPlayer=" + (server.getPlayerManager().getPlayer(player.getUuid()) == player)
                    + " targetMatches=" + (target != null && target.equals(position))
                    + " exactActionPackets=" + exactActionPackets
                    + " actionTransaction=" + (actionTransaction != null)
                    + " startPackets=" + observedStartDestroyPackets
                    + " stopPackets=" + observedStopDestroyPackets
                    + " previousGlass=" + previousState.isOf(Blocks.GLASS)
                    + " brokenToAir=" + world.getBlockState(position).isAir()
                    + " duplicateMutation=" + mutationAlreadyObserved);
        }
        M3PlayerActionBlockWriteIntent durableWriteIntent = null;
        M3PlayerActionTransaction durableTransaction = null;
        if (Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)) {
            durableTransaction = pendingActionWriteIntent;
            durableWriteIntent = pendingActionBlockWriteIntent;
            if (durableTransaction == null
                    || durableWriteIntent == null
                    || durableTransaction != pendingActionCommit
                    || !"minecraft:gold_block".equals(durableTransaction.resultBlock())
                    || durableTransaction.sessionGeneration() != boundGeneration
                    || !durableTransaction.playerUuid().equals(player.getUuid())
                    || durableWriteIntent.route(world, position)
                            != M3PlayerActionBlockWriteIntent.Route.VALIDATE_RUST_PROJECTION) {
                rejectPlayerActionWriteIntent(server, "fabric-callback-write-does-not-match-pending-rust-intent");
                throw new IllegalStateException("M3 Fabric Mod callback has no exact Rust-authorized durable intent");
            }
            M3WorldCommitPersistentState.persistFabricIntermediateAirForCrashTest(server, world, position);
            try {
                durableWriteIntent.armFabricCallbackWrite();
            } catch (RuntimeException error) {
                rejectPlayerActionWriteIntent(server, "fabric-callback-write-could-not-be-armed");
                throw error;
            }
        }
        BlockState resultState = Blocks.GOLD_BLOCK.getDefaultState();
        if (!world.setBlockState(position, resultState, 3) || !world.getBlockState(position).equals(resultState)) {
            if (durableWriteIntent != null) {
                rejectPlayerActionWriteIntent(server, "fabric-callback-write-did-not-publish-gold");
            }
            throw new IllegalStateException("M3 Fabric Mod callback could not publish its block mutation");
        }
        if (durableWriteIntent != null && !durableWriteIntent.consumed()) {
            rejectPlayerActionWriteIntent(server, "fabric-callback-write-was-not-consumed-by-the-exact-world-write");
            throw new IllegalStateException("M3 durable Fabric callback did not consume its exact Gold write permit");
        }
        observedFabricModMutations++;
        observedFabricModMutationTransaction = actionTransaction;
        int previousStateId = Block.STATE_IDS.getRawId(previousState);
        int resultStateId = Block.STATE_IDS.getRawId(resultState);
        System.out.printf(
                "RS_FABRIC_M3_FABRIC_MOD_MUTATION event=PlayerBlockBreakEvents.AFTER generation=%d uuid=%s "
                        + "dimension=%s position=%s from=minecraft:glass from_state_id=%d "
                        + "to=minecraft:gold_block to_state_id=%d exact_player=true exact_world=true "
                        + "server_thread=true callback_block_entity=%s%n",
                boundGeneration,
                player.getUuid(),
                actionTransaction.dimension(),
                position,
                previousStateId,
                resultStateId,
                blockEntity == null ? "none" : blockEntity.getClass().getName());
    }

    /** Applies the one Rust-authorized inventory transition from the separately loaded probe Mod. */
    public static void afterFabricModPlayerInventoryCallback(
            World callbackWorld,
            PlayerEntity callbackPlayer,
            BlockPos position,
            BlockState previousState,
            BlockEntity blockEntity) {
        MinecraftServer server = boundServer;
        M3PlayerInventoryCallbackThreadBoundary.Admission admission =
                M3PlayerInventoryCallbackThreadBoundary.evaluate(
                        server != null, server != null && server.isOnThread());
        if (admission == M3PlayerInventoryCallbackThreadBoundary.Admission.NO_SERVER) {
            throw new IllegalStateException("M3 inventory callback has no bound Minecraft server");
        }
        if (admission == M3PlayerInventoryCallbackThreadBoundary.Admission.OFF_THREAD) {
            rejectOffThreadInventoryCallback(server);
            return;
        }
        ServerPlayerEntity player = callbackPlayer instanceof ServerPlayerEntity serverPlayer ? serverPlayer : null;
        PlayerInventory inventory = player == null ? null : player.getInventory();
        List<ItemStack> baseline = pendingInventoryCallbackBaseline;
        boolean mutationAttempted = false;
        try {
            if (!Boolean.getBoolean("rsfabric.m3.playerInventoryCallbackProbe")) {
                throw new IllegalStateException("M3 Fabric inventory callback is not admitted");
            }
            if (!(callbackWorld instanceof ServerWorld world) || player == null) {
                throw new IllegalStateException("M3 inventory callback did not receive server world/player types");
            }
            M3PlayerActionTransaction transaction = pendingActionCommit;
            M3PlayerInventoryCallbackPermit permit =
                    transaction == null ? null : transaction.inventoryCallbackPermit();
            BlockPos target = M3TickTransactionApplier.interactionPosition();
            if (server == null
                    || !server.isOnThread()
                    || world.getServer() != server
                    || transaction == null
                    || !M3WorldDimension.matches(world, transaction.dimension())
                    || player != boundPlayer
                    || player.networkHandler == null
                    || server.getPlayerManager().getPlayer(player.getUuid()) != player
                    || player.getWorld() != world
                    || target == null
                    || !target.equals(position)
                    || permit == null
                    || !transaction.playerUuid().equals(player.getUuid())
                    || transaction.sessionGeneration() != boundGeneration
                    || !transaction.position().equals(position)
                    || !"minecraft:air".equals(transaction.resultBlock())
                    || !"stop".equals(transaction.phase())
                    || System.nanoTime() >= pendingActionDeadlineNanos
                    || observedStartDestroyPackets != 1
                    || observedStopDestroyPackets != 1
                    || !previousState.isOf(Blocks.GLASS)
                    || !world.getBlockState(position).isAir()
                    || pendingInventoryCallbackReceipt != null
                    || pendingInventoryCallbackPlayerDataReadback != null
                    || baseline == null
                    || pendingInventoryCallbackTransaction == null
                    || !pendingInventoryCallbackTransaction.sameOperation(transaction)
                    || !inventoryMatchesBaseline(inventory, baseline)
                    || actionReceiptPendingServer != server
                    || permit.slot() != M3PlayerInventoryCallbackReceipt.SLOT
                    || !M3PlayerInventoryCallbackReceipt.CALLBACK_ID.equals(permit.callbackId())
                    || !M3PlayerInventoryCallbackReceipt.DOMAIN_ID.equals(permit.domainId())
                    || !"minecraft:air".equals(permit.beforeItemId())
                    || permit.beforeCount() != 0
                    || !"minecraft:diamond".equals(permit.afterItemId())
                    || permit.afterCount() != 1) {
                throw new IllegalStateException("M3 inventory callback escaped its exact Rust player/world/action permit"
                        + " exactWorld=" + (transaction != null
                                && M3WorldDimension.matches(world, transaction.dimension()))
                        + " exactPlayer=" + (player == boundPlayer)
                        + " targetMatches=" + (target != null && target.equals(position))
                        + " transactionPresent=" + (transaction != null)
                        + " callbackPermitPresent=" + (permit != null)
                        + " callbackAlreadyConsumed=" + (pendingInventoryCallbackReceipt != null));
            }

            if (inventory.size() <= M3PlayerInventoryCallbackReceipt.SLOT
                    || inventory.selectedSlot != M3PlayerInventoryCallbackReceipt.SLOT
                    || !player.getMainHandStack().isEmpty()
                    || !player.getOffHandStack().isEmpty()
                    || !inventory.getStack(M3PlayerInventoryCallbackReceipt.SLOT).isEmpty()) {
                throw new IllegalStateException("M3 inventory callback requires an empty selected slot zero and offhand");
            }

            mutationAttempted = true;
            inventory.setStack(M3PlayerInventoryCallbackReceipt.SLOT, new ItemStack(Items.DIAMOND, 1));
            if (!inventoryMatchesSingleDiamondTransition(inventory, baseline)) {
                throw new IllegalStateException("M3 inventory callback changed an item outside its exact slot transition");
            }
            M3PlayerPersistenceProbe.sendDiamondInventoryContents(server, player, "fabric-callback", 1);
            pendingInventoryCallbackReceipt = M3PlayerInventoryCallbackReceipt.singleDiamondTransition();
            observedInventoryCallbackMutations++;
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_COMMITTED world_id=%s epoch=%s operation_sequence=%d "
                            + "idempotency_key=%s generation=%d uuid=%s callback_id=%s domain=player_inventory "
                            + "slot=0 before=minecraft:air:0 after=minecraft:diamond:1 inventory_packet_id=%d "
                            + "item_id=%d callback_mod=rsfabric_m3_inventory_probe server_thread=true exact_player=true "
                            + "exact_world=true other_slots_unchanged=true%n",
                    transaction.worldId(),
                    transaction.epoch(),
                    transaction.operationSequence(),
                    transaction.idempotencyKey(),
                    transaction.sessionGeneration(),
                    transaction.playerUuid(),
                    M3PlayerInventoryCallbackReceipt.CALLBACK_ID,
                    M3PlayerPersistenceProbe.inventoryPacketId(),
                    M3PlayerPersistenceProbe.diamondItemId());
            if (Boolean.getBoolean(INJECT_INVENTORY_CALLBACK_AFTER_FENCE_ACK_PROPERTY)) {
                postAckReplayFaultInvocation = new InventoryCallbackInvocation(
                        callbackWorld, callbackPlayer, position.toImmutable(), previousState, blockEntity);
            }
        } catch (RuntimeException | Error failure) {
            if (server != null) {
                latchInventoryCallbackFailure(server, "player-inventory-callback-failed");
            }
            if (mutationAttempted && server != null && server.isOnThread() && inventory != null && baseline != null) {
                try {
                    restoreInventory(inventory, baseline);
                } catch (RuntimeException | Error restoreFailure) {
                    failure.addSuppressed(restoreFailure);
                }
            }
            if (server != null) {
                try {
                    if (server.isOnThread()) {
                        invalidateInventoryCallbackReceipt(server, "server-thread-callback-exception", 0, false);
                    }
                    M3WorldTimeSaveFence.reject(server, "player-inventory-callback-failed");
                    Runnable stop = () -> {
                        if (server.isOnThread()) {
                            server.stop(false);
                        }
                    };
                    if (server.isOnThread()) {
                        stop.run();
                    } else {
                        server.execute(stop);
                    }
                } catch (RuntimeException | Error rejectionFailure) {
                    failure.addSuppressed(rejectionFailure);
                }
            }
            throw failure;
        }
    }

    private static void rejectOffThreadInventoryCallback(MinecraftServer server) {
        latchInventoryCallbackFailure(server, "player-inventory-callback-off-thread");
        M3WorldTimeSaveFence.reject(server, "player-inventory-callback-off-thread");
        System.err.println(
                "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_OFF_THREAD_REJECTED "
                        + "server_thread=false callback_world_player_inventory_read=false persistence=quarantined");
        try {
            server.execute(() -> {
                if (server.isOnThread()) {
                    server.stop(false);
                }
            });
        } catch (RuntimeException failure) {
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_STOP_DISPATCH_FAILED error=%s%n",
                    failure.getClass().getName());
        }
    }

    private static void latchInventoryCallbackFailure(MinecraftServer server, String reason) {
        INVENTORY_CALLBACK_ADMISSION.latchFailure(server, reason);
    }

    private static void invalidateInventoryCallbackReceipt(
            MinecraftServer server, String source, long tickSequence, boolean rustSnapshotSubmitted) {
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("M3 inventory callback receipt invalidation requires the server thread");
        }
        boolean priorReceipt = pendingInventoryCallbackReceipt != null;
        int priorMutationCount = observedInventoryCallbackMutations;
        pendingInventoryCallbackReceipt = null;
        pendingInventoryCallbackBaseline = null;
        pendingInventoryCallbackTransaction = null;
        observedInventoryCallbackMutations = 0;
        pendingActionStart = null;
        M3WorldCommitPersistentState.abortAllRustWorldCellFlights(server);
        pendingActionCommit = null;
        pendingJavaFallbackAction = false;
        pendingJavaFallbackReason = null;
        if (actionReceiptPendingServer == server) {
            actionReceiptPendingServer = null;
        }
        pendingActionDeadlineNanos = 0;
        pendingRustPlayerActionMutationBaseline = false;
        pendingRustPlayerActionMutationActive = false;
        pendingActionWriteIntent = null;
        pendingActionBlockWriteIntent = null;
        System.err.printf(
                "RS_FABRIC_M3_PLAYER_INVENTORY_CALLBACK_FAILURE_LATCH_CONSUMED sequence=%d source=%s "
                        + "prior_callback_receipt=%s prior_callback_mutations=%d rust_snapshot_submitted=%s "
                        + "receipt_invalidated=true persistence=quarantined%n",
                tickSequence,
                source,
                priorReceipt,
                priorMutationCount,
                rustSnapshotSubmitted);
    }

    private static boolean inventoryMatchesSingleDiamondTransition(
            PlayerInventory inventory, List<ItemStack> baseline) {
        if (inventory.size() != baseline.size()
                || !inventory.getStack(M3PlayerInventoryCallbackReceipt.SLOT).isOf(Items.DIAMOND)
                || inventory.getStack(M3PlayerInventoryCallbackReceipt.SLOT).getCount() != 1) {
            return false;
        }
        for (int slot = 0; slot < inventory.size(); slot++) {
            if (slot != M3PlayerInventoryCallbackReceipt.SLOT
                    && !ItemStack.areEqual(inventory.getStack(slot), baseline.get(slot))) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasPendingInventoryCallbackActionState(MinecraftServer server) {
        return pendingInventoryCallbackReceipt != null
                || pendingInventoryCallbackBaseline != null
                || pendingInventoryCallbackTransaction != null
                || observedInventoryCallbackMutations != 0
                || pendingActionStart != null
                || pendingActionCommit != null
                || actionReceiptPendingServer == server
                || pendingActionWriteIntent != null
                || pendingActionBlockWriteIntent != null
                || pendingRustPlayerActionMutationBaseline
                || pendingRustPlayerActionMutationActive;
    }

    private static List<ItemStack> captureEmptyInventoryBaseline(ServerPlayerEntity player) {
        PlayerInventory inventory = player.getInventory();
        if (inventory.selectedSlot != M3PlayerInventoryCallbackReceipt.SLOT
                || !player.getMainHandStack().isEmpty()
                || !player.getOffHandStack().isEmpty()
                || !inventory.getStack(M3PlayerInventoryCallbackReceipt.SLOT).isEmpty()) {
            throw new IllegalStateException("M3 inventory callback requires selected empty slot zero and an empty offhand");
        }
        List<ItemStack> baseline = new ArrayList<>(inventory.size());
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (!stack.isEmpty()) {
                throw new IllegalStateException(
                        "M3 inventory callback fixture requires an empty player inventory; slot " + slot + " was occupied");
            }
            baseline.add(stack.copy());
        }
        return baseline;
    }

    private static List<ItemStack> captureStonePlacementInventoryBaseline(ServerPlayerEntity player) {
        PlayerInventory inventory = player.getInventory();
        ItemStack mainHand = player.getMainHandStack();
        if (inventory.selectedSlot != M3PlayerInventoryCallbackReceipt.SLOT
                || mainHand.getItem() != Items.STONE
                || mainHand.getCount() != 1
                || !player.getOffHandStack().isEmpty()) {
            throw new IllegalStateException(
                    "M3 placement requires selected slot zero with one Stone and an empty offhand");
        }
        List<ItemStack> baseline = new ArrayList<>(inventory.size());
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (slot == M3PlayerInventoryCallbackReceipt.SLOT) {
                if (stack.getItem() != Items.STONE || stack.getCount() != 1) {
                    throw new IllegalStateException("M3 placement slot-zero baseline is not exactly one Stone");
                }
            } else if (!stack.isEmpty()) {
                throw new IllegalStateException("M3 placement fixture requires all other inventory slots empty");
            }
            baseline.add(stack.copy());
        }
        return baseline;
    }

    private static boolean inventoryMatchesBaseline(PlayerInventory inventory, List<ItemStack> baseline) {
        if (inventory.size() != baseline.size()) {
            return false;
        }
        for (int slot = 0; slot < inventory.size(); slot++) {
            if (!ItemStack.areEqual(inventory.getStack(slot), baseline.get(slot))) {
                return false;
            }
        }
        return true;
    }

    private static boolean inventoryMatchesSingleStonePlacementTransition(
            PlayerInventory inventory, List<ItemStack> baseline) {
        if (inventory.size() != baseline.size()
                || baseline.isEmpty()
                || baseline.get(M3PlayerInventoryCallbackReceipt.SLOT).getItem() != Items.STONE
                || baseline.get(M3PlayerInventoryCallbackReceipt.SLOT).getCount() != 1
                || !inventory.getStack(M3PlayerInventoryCallbackReceipt.SLOT).isEmpty()) {
            return false;
        }
        for (int slot = 0; slot < inventory.size(); slot++) {
            if (slot != M3PlayerInventoryCallbackReceipt.SLOT
                    && !ItemStack.areEqual(inventory.getStack(slot), baseline.get(slot))) {
                return false;
            }
        }
        return true;
    }

    private static void restoreInventory(PlayerInventory inventory, List<ItemStack> baseline) {
        int restoreSlots = Math.min(inventory.size(), baseline.size());
        for (int slot = 0; slot < restoreSlots; slot++) {
            inventory.setStack(slot, baseline.get(slot).copy());
        }
    }

    /** Returns the key from Rust's active consumed tick permit, not from its payload. */
    public static String activeTickIdempotencyKey(MinecraftServer server, long sequence) {
        if (server == null || sequence <= 0 || !server.isOnThread()) {
            return "";
        }
        try {
            Object result = invoke(TICK_IDEMPOTENCY_KEY, server, sequence);
            return result instanceof String value ? value : "";
        } catch (ReflectiveOperationException error) {
            System.err.printf(
                    "RS_FABRIC_M3_TICK_IDEMPOTENCY_KEY_FAILURE sequence=%d error=%s%n",
                    sequence,
                    error.getClass().getSimpleName());
            return "";
        }
    }

    static boolean playerActionTransactionProbeEnabled() {
        return !javaOwnedRepeatActions && Boolean.getBoolean(PLAYER_ACTION_TRANSACTION_PROPERTY);
    }

    public static boolean playerActionWorldReceiptPending(MinecraftServer server) {
        return server != null && actionReceiptPendingServer == server;
    }

    /** Verifies the exact vanilla playerdata file after its admitted save. */
    public static void afterPlayerDataSave(MinecraftServer server, ServerPlayerEntity player) {
        PendingInventoryCallbackPlayerDataReadback expected = pendingInventoryCallbackPlayerDataReadback;
        if (expected == null
                || expected.server() != server
                || player == null
                || !expected.transaction().playerUuid().equals(player.getUuid())) {
            return;
        }
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("M3 callback playerdata readback must run on the owning server thread");
        }
        boolean durableCommit = Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY);
        if (durableCommit) {
            scheduleDurablePlayerDataReadback(server, expected);
            return;
        }
        try {
            M3PlayerDataFileReadback.Result readback = M3PlayerDataFileReadback.forceAndVerifyTransition(
                    server.getSavePath(net.minecraft.util.WorldSavePath.PLAYERDATA),
                    M3WorldCommitPersistentState.PlayerInventoryTransition.from(expected.transaction()));
            completeInventoryCallbackPlayerDataReadback(server, expected, readback, false);
        } catch (java.io.IOException | ReflectiveOperationException | RuntimeException error) {
            failPlayerDataReadback(server, expected, error);
            throw new IllegalStateException("M3 callback playerdata file did not match the admitted inventory", error);
        }
    }

    private static void scheduleDurablePlayerDataReadback(
            MinecraftServer server, PendingInventoryCallbackPlayerDataReadback expected) {
        if (pendingInventoryCallbackPlayerDataIo != null) {
            if (pendingInventoryCallbackPlayerDataIo.expected() == expected) {
                return;
            }
            throw new IllegalStateException("M3 playerdata readback worker already owns another commit");
        }
        M3WorldCommitPersistentState.beginPlayerDataReadbackIo(server);
        CompletableFuture<M3PlayerDataFileReadback.Result> future;
        try {
            var directory = server.getSavePath(net.minecraft.util.WorldSavePath.PLAYERDATA);
            var transition = M3WorldCommitPersistentState.PlayerInventoryTransition.from(expected.transaction());
            future = CompletableFuture.supplyAsync(() -> {
                try {
                    return M3PlayerDataFileReadback.forceAndVerifyTransition(directory, transition);
                } catch (java.io.IOException error) {
                    throw new CompletionException(error);
                }
            }, PLAYERDATA_READBACK_EXECUTOR);
        } catch (RuntimeException error) {
            M3WorldCommitPersistentState.markPlayerDataReadbackIoCompleted(server);
            try {
                failPlayerDataReadback(server, expected, error);
            } finally {
                M3WorldCommitPersistentState.releasePlayerDataReadbackIoFence(server);
            }
            return;
        }
        pendingInventoryCallbackPlayerDataIo = new PendingInventoryCallbackPlayerDataIo(expected, future);
        deferredWorldSaveAfterPlayerDataReadback = true;
        System.out.printf(
                "RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_QUEUED sequence=%d operation_sequence=%d "
                        + "server_thread_wait=false bounded_executor=true world_save_deferred=true%n",
                expected.tickSequence(),
                expected.transaction().operationSequence());
        future.whenComplete((readback, error) -> {
            try {
                server.send(new ServerTask(server.getTicks(), () -> completeDurablePlayerDataReadback(
                        server, expected, future, readback, error)));
            } catch (RuntimeException queueError) {
                System.err.printf(
                        "RS_FABRIC_M3_PLAYERDATA_READBACK_COMPLETION_QUEUE_FAILED sequence=%d "
                                + "error=%s restart_reconciliation_required=true%n",
                        expected.tickSequence(),
                        queueError.getClass().getName());
                server.stop(false);
            }
        });
    }

    private static void completeDurablePlayerDataReadback(
            MinecraftServer server,
            PendingInventoryCallbackPlayerDataReadback expected,
            CompletableFuture<M3PlayerDataFileReadback.Result> future,
            M3PlayerDataFileReadback.Result readback,
            Throwable workerFailure) {
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("M3 playerdata readback completion must run on the server thread");
        }
        PendingInventoryCallbackPlayerDataIo pending = pendingInventoryCallbackPlayerDataIo;
        if (pending == null || pending.expected() != expected || pending.future() != future) {
            M3WorldTimeSaveFence.reject(server, expected.tickSequence(), "playerdata-readback-worker-identity-mismatch");
            server.stop(false);
            return;
        }
        M3WorldCommitPersistentState.markPlayerDataReadbackIoCompleted(server);
        boolean worldSaveCompleted = false;
        try {
            if (workerFailure != null) {
                Throwable cause = workerFailure instanceof CompletionException && workerFailure.getCause() != null
                        ? workerFailure.getCause()
                        : workerFailure;
                failPlayerDataReadback(server, expected, cause);
                return;
            }
            if (pendingInventoryCallbackPlayerDataReadback != expected || readback == null) {
                throw new IllegalStateException("M3 playerdata readback completion lost its transaction identity");
            }
            completeInventoryCallbackPlayerDataReadback(server, expected, readback, true);
            if (deferredWorldSaveAfterPlayerDataReadback) {
                deferredWorldSaveAfterPlayerDataReadback = false;
                if (!server.saveAll(true, false, false)) {
                    throw new IllegalStateException("M3 world save returned false after durable playerdata readback");
                }
                worldSaveCompleted = true;
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            failPlayerDataReadback(server, expected, error);
        } finally {
            PendingInventoryCallbackPlayerDataIo completionPending = pendingInventoryCallbackPlayerDataIo;
            if (completionPending != null
                    && completionPending.expected() == expected
                    && completionPending.future() == future) {
                pendingInventoryCallbackPlayerDataIo = null;
            }
            M3WorldCommitPersistentState.releasePlayerDataReadbackIoFence(server);
        }
        if (worldSaveCompleted) {
            M3DeferredChunkUnloads.retryAll(server);
        }
    }

    private static void completeInventoryCallbackPlayerDataReadback(
            MinecraftServer server,
            PendingInventoryCallbackPlayerDataReadback expected,
            M3PlayerDataFileReadback.Result readback,
            boolean durableCommit) throws ReflectiveOperationException {
        if (pendingInventoryCallbackPlayerDataReadback != expected) {
            throw new IllegalStateException("M3 callback playerdata readback transaction changed during verification");
        }
        M3PlayerActionTransaction transaction = expected.transaction();
        if (durableCommit) {
            M3WorldCommitPersistentState.recordPlayerDataReadback(
                    server, expected.tickSequence(), transaction, readback);
            Object accepted = invoke(RECORD_PLAYERDATA_READBACK, server, encodePlayerDataReadbackReceipt(expected, readback));
            if (!Boolean.TRUE.equals(accepted)) {
                throw new IllegalStateException("Rust rejected the exact forced M3 playerdata readback receipt");
            }
        }
        pendingInventoryCallbackPlayerDataReadback = null;
        M3PlayerInventoryCallbackPermit permit = transaction.inventoryCallbackPermit();
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK world_id=%s epoch=%s "
                        + "operation_sequence=%d idempotency_key=%s generation=%d uuid=%s "
                        + "callback_id=%s slot=%d before=%s:%d after=%s:%d entries=%d "
                        + "playerdata_uuid_match=true normal_save_readback=true file_force=true "
                        + "directory_force=true rust_receipt_accepted=%s sequence=%d file_bytes=%d sha256=%s%n",
                transaction.worldId(),
                transaction.epoch(),
                transaction.operationSequence(),
                transaction.idempotencyKey(),
                transaction.sessionGeneration(),
                transaction.playerUuid(),
                permit.callbackId(),
                permit.slot(),
                permit.beforeItemId(),
                permit.beforeCount(),
                permit.afterItemId(),
                permit.afterCount(),
                readback.inventoryEntries(),
                durableCommit,
                expected.tickSequence(),
                readback.byteLength(),
                readback.sha256());
        if (durableCommit && Boolean.getBoolean(PLAYERDATA_FORCE_BEFORE_REGION_CRASH_PROPERTY)) {
            System.err.printf(
                    "RS_FABRIC_M3_PLAYERDATA_FORCE_BEFORE_REGION_CRASH_INJECTED sequence=%d "
                            + "operation_sequence=%d file_force=true directory_force=true rust_receipt_accepted=true%n",
                    expected.tickSequence(),
                    transaction.operationSequence());
            Runtime.getRuntime().halt(86);
        }
    }

    private static void failPlayerDataReadback(
            MinecraftServer server, PendingInventoryCallbackPlayerDataReadback expected, Throwable error) {
        PendingInventoryCallbackPlayerDataIo failedIo = pendingInventoryCallbackPlayerDataIo;
        boolean asynchronousFailure = failedIo != null && failedIo.expected() == expected;
        if (pendingInventoryCallbackPlayerDataReadback == expected) {
            pendingInventoryCallbackPlayerDataReadback = null;
        }
        pendingInventoryCallbackPlayerDataIo = null;
        deferredWorldSaveAfterPlayerDataReadback = false;
        M3WorldTimeSaveFence.reject(server, "player-inventory-callback-playerdata-readback-failed");
        String failure = error.getClass().getName() + ": " + String.valueOf(error.getMessage());
        try {
            invoke(FAIL_SESSION, expected.transaction().sessionGeneration(), failure);
        } catch (ReflectiveOperationException reportingFailure) {
            error.addSuppressed(reportingFailure);
        }
        System.err.printf(
                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED uuid=%s error=%s%n",
                expected.transaction().playerUuid(),
                error.getClass().getName());
        server.stop(false);
        if (asynchronousFailure) {
            String message = String.valueOf(error.getMessage())
                    .replace(' ', '_')
                    .replace('\n', '_')
                    .replace('\r', '_');
            System.err.printf(
                    "RS_FABRIC_M3_PLAYERDATA_READBACK_ASYNC_FAILED_CLOSED sequence=%d "
                            + "operation_sequence=%d error=%s message=%s durable_receipt=false "
                            + "packet_gate_released=false server_stop_requested=true%n",
                    expected.tickSequence(),
                    expected.transaction().operationSequence(),
                    error.getClass().getName(),
                    message);
        }
    }

    private static String encodePlayerDataReadbackReceipt(
            PendingInventoryCallbackPlayerDataReadback expected,
            M3PlayerDataFileReadback.Result readback) {
        M3PlayerActionTransaction transaction = expected.transaction();
        M3PlayerInventoryCallbackPermit permit = transaction.inventoryCallbackPermit();
        if (permit == null) {
            throw new IllegalStateException("M3 playerdata readback receipt has no admitted callback permit");
        }
        return "RSFPR|1|" + transaction.worldId() + "|" + transaction.epoch() + "|"
                + expected.tickSequence() + "|" + transaction.operationSequence() + "|"
                + transaction.idempotencyKey() + "|" + transaction.sessionGeneration() + "|"
                + transaction.playerUuid() + "|" + permit.version() + "|"
                + permit.callbackId() + "|" + permit.domainId() + "|" + permit.slot() + "|"
                + permit.beforeItemId() + "|" + permit.beforeCount() + "|"
                + permit.afterItemId() + "|" + permit.afterCount() + "|"
                + readback.byteLength() + "|" + readback.sha256() + "|true|true|true";
    }

    /**
     * Runs the vanilla single-player save only after the matching Rust world snapshot has been
     * accepted and the acknowledged-tick persistence fence has been released. The RETURN mixin
     * verifies the resulting on-disk NBT before this method allows the action tick to continue.
     */
    public static void savePendingInventoryCallbackPlayerDataAfterAcknowledgedTick(MinecraftServer server) {
        PendingInventoryCallbackPlayerDataReadback expected = pendingInventoryCallbackPlayerDataReadback;
        if (expected == null) {
            return;
        }
        PendingInventoryCallbackPlayerDataIo pendingIo = pendingInventoryCallbackPlayerDataIo;
        if (pendingIo != null && pendingIo.expected() == expected) {
            return;
        }
        if (server == null
                || !server.isOnThread()
                || expected.server() != server
                || boundServer != server
                || boundGeneration != expected.transaction().sessionGeneration()
                || actionReceiptPendingServer == server) {
            throw failPendingInventoryCallbackPlayerDataSave(
                    server, expected, "M3 callback playerdata save lost its acknowledged session identity");
        }
        ServerPlayerEntity player = server.getPlayerManager().getPlayer(expected.transaction().playerUuid());
        if (player == null || player != boundPlayer) {
            throw failPendingInventoryCallbackPlayerDataSave(
                    server, expected, "M3 callback playerdata save lost its exact authenticated player");
        }
        ((M3PlayerManagerSaveInvoker) server.getPlayerManager()).rsfabric$invokeSavePlayerData(player);
        if (pendingInventoryCallbackPlayerDataReadback == expected) {
            throw failPendingInventoryCallbackPlayerDataSave(
                    server, expected, "vanilla playerdata save returned without its exact NBT readback");
        }
    }

    public static boolean hasPendingInventoryCallbackPlayerDataSave(UUID playerUuid) {
        PendingInventoryCallbackPlayerDataReadback pending = pendingInventoryCallbackPlayerDataReadback;
        return pending != null
                && playerUuid != null
                && pending.transaction().playerUuid().equals(playerUuid);
    }

    public static boolean shouldSuppressPlayerDataSaveForDurableReadback(
            MinecraftServer server, ServerPlayerEntity player) {
        PendingInventoryCallbackPlayerDataIo pending = pendingInventoryCallbackPlayerDataIo;
        return pending != null
                && server != null
                && player != null
                && pending.expected().server() == server
                && pending.expected().transaction().playerUuid().equals(player.getUuid());
    }

    public static boolean deferWorldSaveUntilPlayerDataReadback(MinecraftServer server) {
        PendingInventoryCallbackPlayerDataIo pending = pendingInventoryCallbackPlayerDataIo;
        if (pending == null || pending.expected().server() != server) {
            return false;
        }
        deferredWorldSaveAfterPlayerDataReadback = true;
        System.out.printf(
                "RS_FABRIC_M3_WORLD_SAVE_DEFERRED_FOR_PLAYERDATA sequence=%d "
                        + "operation_sequence=%d reason=playerdata-force-readback-pending%n",
                pending.expected().tickSequence(),
                pending.expected().transaction().operationSequence());
        return true;
    }

    private static IllegalStateException failPendingInventoryCallbackPlayerDataSave(
            MinecraftServer server,
            PendingInventoryCallbackPlayerDataReadback expected,
            String reason) {
        if (pendingInventoryCallbackPlayerDataReadback == expected) {
            pendingInventoryCallbackPlayerDataReadback = null;
        }
        if (server != null) {
            M3WorldTimeSaveFence.reject(server, "player-inventory-callback-playerdata-save-failed");
        }
        System.err.printf(
                "RS_FABRIC_M3_PLAYER_INVENTORY_PLAYERDATA_READBACK_FAILED uuid=%s error=%s%n",
                expected.transaction().playerUuid(),
                reason.replace(' ', '_'));
        if (server != null) {
            server.stop(false);
        }
        return new IllegalStateException(reason);
    }

    private static void rejectPlayerBlockPlacement(MinecraftServer server, String reason) {
        rejectPlayerActionWriteIntent(server, reason);
        throw new IllegalStateException("M3 Rust-authorized player placement rejected: " + reason);
    }

    /** Reserves and forces one exact Air-to-Stone placement before Vanilla enters its writer path. */
    public static boolean observePlayerBlockPlacement(
            ServerPlayNetworkHandler handler, PlayerInteractBlockC2SPacket packet) {
        if (!Boolean.getBoolean(PLAYER_BLOCK_PLACEMENT_PROPERTY)) {
            return true;
        }
        if (!Boolean.getBoolean(PLAYER_ACTION_TRANSACTION_PROPERTY)
                || !Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)
                || !Boolean.getBoolean(RUST_PLAYER_ACTION_MUTATION_PROPERTY)
                || !FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled()) {
            rejectPlayerBlockPlacement(
                    boundServer, "placement-requires-rust-transaction-durable-commit-and-startup-write-guard");
        }
        MinecraftServer server = boundServer;
        ServerPlayerEntity player = boundPlayer;
        long generation = boundGeneration;
        ServerWorld playerWorld = player != null && player.getWorld() instanceof ServerWorld world ? world : null;
        String playerDimension = M3WorldDimension.id(playerWorld);
        if (server == null || player == null || generation <= 0
                || !server.isOnThread()
                || player.networkHandler != handler
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || playerWorld == null
                || !M3WorldDimension.isSupported(playerDimension)) {
            rejectPlayerBlockPlacement(server, "placement-did-not-arrive-on-the-exact-bound-server-player");
        }

        String encoded;
        try {
            encoded = (String) invoke(TAKE_ACTION_PERMIT, generation, playerDimension);
        } catch (ReflectiveOperationException error) {
            rejectPlayerBlockPlacement(server, "rust-placement-permit-could-not-be-consumed");
            return false;
        }
        M3PlayerActionTransaction transaction = M3PlayerActionTransaction.decodePlacement(
                encoded,
                System.getProperty("rsfabric.m3.worldId", ""),
                System.getProperty("rsfabric.m3.tickEpoch", ""),
                generation,
                player.getUuid(),
                packet);
        if (!"place".equals(transaction.phase())
                || !playerDimension.equals(transaction.dimension())
                || !"minecraft:air".equals(transaction.expectedBlock())
                || !"minecraft:stone".equals(transaction.resultBlock())
                || transaction.inventoryCallbackPermit() == null
                || transaction.inventoryCallbackPermit().version() != M3PlayerInventoryCallbackReceipt.PLACEMENT_VERSION
                || pendingActionStart != null
                || pendingActionCommit != null
                || pendingActionWriteIntent != null
                || pendingActionBlockWriteIntent != null
                || pendingDurableOutboundTransaction != null
                || pendingDurableOutboundCandidate != null
                || pendingInventoryCallbackBaseline != null
                || pendingInventoryCallbackTransaction != null
                || pendingInventoryCallbackReceipt != null
                || observedStartDestroyPackets != 0
                || observedStopDestroyPackets != 0
                || observedInventoryCallbackMutations != 0) {
            rejectPlayerBlockPlacement(server, "placement-permit-was-mixed-with-another-player-action");
        }

        BlockHitResult hit = packet.getBlockHitResult();
        BlockPos support = hit.getBlockPos();
        BlockPos target = support.offset(hit.getSide());
        ServerWorld world = playerWorld;
        BlockState supportState = world.getBlockState(support);
        BlockState targetState = world.getBlockState(target);
        if (hit.isInsideBlock()
                || !world.isInBuildLimit(target)
                || !world.getWorldBorder().contains(target)
                || !world.isChunkLoaded(support)
                || !world.isChunkLoaded(target)
                || !supportState.isOf(Blocks.GLASS)
                || !targetState.isAir()
                || Block.STATE_IDS.getRawId(targetState) != 0
                || !target.equals(transaction.position())
                || !transaction.direction().equals(hit.getSide().getName())
                || player.interactionManager.getGameMode() != GameMode.SURVIVAL
                || player.getInventory().selectedSlot != M3PlayerInventoryCallbackReceipt.SLOT
                || player.getMainHandStack().getItem() != Items.STONE
                || player.getMainHandStack().getCount() != 1
                || !player.getOffHandStack().isEmpty()) {
            rejectPlayerBlockPlacement(server, "placement-facts-do-not-match-exact-air-stone-survival-permit");
        }
        if (!M3WorldCommitPersistentState.rustWorldAuthorityAvailable(server)) {
            rejectPlayerBlockPlacement(server, "placement-has-no-live-rust-world-authority");
        }

        observedTargetBlockId = Registries.BLOCK.getId(targetState.getBlock()).toString();
        observedTargetStateId = Block.STATE_IDS.getRawId(targetState);
        observedPlayerActionGeneration = generation;
        pendingInventoryCallbackBaseline = captureStonePlacementInventoryBaseline(player);
        pendingInventoryCallbackTransaction = transaction;
        if (!observeRustPlayerActionStart(server, player, transaction)) {
            rejectPlayerBlockPlacement(server, "rust-rejected-placement-start-baseline");
        }
        pendingRustPlayerActionMutationBaseline = true;
        pendingActionCommit = transaction;
        pendingActionDeadlineNanos = transaction.worldReceiptDeadlineNanos(System.nanoTime());

        long reservedWorldRevision = beginRustPlayerBlockPlacementWorldMutation(server, player, transaction);
        if (reservedWorldRevision <= 0) {
            rejectPlayerBlockPlacement(server, "rust-did-not-reserve-placement-world-revision");
        }
        pendingRustPlayerActionMutationBaseline = false;
        pendingRustPlayerActionMutationActive = true;
        M3WorldCommitPersistentState.beginRustWorldCellFlight(
                server, transaction.idempotencyKey(), transaction.dimension(), transaction.position());
        pendingActionWriteIntent = transaction;
        M3PlayerActionBlockWriteIntent writeIntent = new M3PlayerActionBlockWriteIntent(world, target, false);
        pendingActionBlockWriteIntent = writeIntent;
        try {
            long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
            M3WorldCommitPersistentState.Snapshot durableCandidate =
                    M3WorldCommitPersistentState.preparePlayerActionCommitIntent(
                            server, tickSequence, transaction, observedTargetStateId, reservedWorldRevision, true);
            if (!durablePlayerActionSnapshotMatches(durableCandidate, transaction, tickSequence)) {
                throw new IllegalStateException("forced M3 placement snapshot does not match its exact transaction");
            }
            if (!Boolean.TRUE.equals(invoke(
                    BEGIN_DURABLE_OUTBOUND_GATE, boundGeneration, tickSequence))) {
                throw new IllegalStateException("Rust player-session mailbox rejected the placement durability gate");
            }
            pendingDurableOutboundTransaction = transaction;
            pendingDurableOutboundCandidate = durableCandidate;
            beginSaveTimingProbeContext(server, tickSequence, transaction.operationSequence());
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED tick_sequence=%d "
                            + "operation_sequence=%d generation=%d position=%d,%d,%d%n",
                    tickSequence,
                    transaction.operationSequence(),
                    transaction.sessionGeneration(),
                    transaction.x(),
                    transaction.y(),
                    transaction.z());
            writeIntent.markPrepared();
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_BLOCK_PLACEMENT_AUTHORIZED world_id=%s epoch=%s operation_sequence=%d "
                            + "idempotency_key=%s generation=%d uuid=%s packet_sequence=%d support=%s target=%s "
                            + "before=minecraft:air after=minecraft:stone stone_count=1 vanilla_writer=true wal_forced=true%n",
                    transaction.worldId(),
                    transaction.epoch(),
                    transaction.operationSequence(),
                    transaction.idempotencyKey(),
                    generation,
                    player.getUuid(),
                    transaction.packetSequence(),
                    support,
                    target);
        } catch (ReflectiveOperationException | RuntimeException error) {
            rejectPlayerBlockPlacement(
                    server, "durable-placement-intent-rejected:" + error.getClass().getSimpleName());
        }
        return true;
    }

    /** Called by the opt-in Mixin on the exact handler retained for the Rust transport session. */
    public static boolean observePlayerAction(
            ServerPlayNetworkHandler handler, PlayerActionC2SPacket packet) {
        ACTION_ABORT_ACK_AFTER_HANDLER.remove();
        if (javaOwnedRepeatActions) {
            return true;
        }
        boolean playerActionProbe = Boolean.getBoolean("rsfabric.m3.playerInteractionProbe");
        boolean transactionProbe = Boolean.getBoolean(PLAYER_ACTION_TRANSACTION_PROPERTY);
        if (Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)
                && !FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled()) {
            rejectPlayerActionWriteIntent(
                    boundServer, "durable-player-action-enabled-without-startup-world-write-guard");
            throw new IllegalStateException(
                    "M3 durable player actions require the World write guard installed at Mixin load time");
        }
        if (!playerActionProbe && !transactionProbe) {
            return true;
        }
        String action = packet.getAction().name();
        boolean start = action.equals("START_DESTROY_BLOCK");
        boolean stop = action.equals("STOP_DESTROY_BLOCK");
        boolean abort = action.equals("ABORT_DESTROY_BLOCK");
        if (!start && !stop && !(transactionProbe && abort)) {
            return true;
        }
        MinecraftServer server = boundServer;
        ServerPlayerEntity player = boundPlayer;
        long generation = boundGeneration;
        ServerWorld actionWorld = player != null && player.getWorld() instanceof ServerWorld world ? world : null;
        String actionDimension = M3WorldDimension.id(actionWorld);
        if (server == null || player == null || generation <= 0) {
            throw new IllegalStateException("M3 player action has no active Rust-bound server session");
        }
        if (!server.isOnThread()) {
            throw new IllegalStateException(
                    "M3 player action reached the world-observation bridge before Minecraft's server-thread handoff");
        }
        if (player.networkHandler != handler
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || actionWorld == null
                || !M3WorldDimension.isSupported(actionDimension)) {
            throw new IllegalStateException(
                    "M3 player action did not arrive through the exact Rust-bound Java player/world");
        }
        M3PlayerActionTransaction transaction = null;
        if (transactionProbe) {
            String encoded;
            try {
                encoded = (String) invoke(TAKE_ACTION_PERMIT, generation, actionDimension);
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("M3 Rust player-action permit could not be consumed", error);
            }
            if (abort && encoded == null) {
                if (repeatAbortWithoutPermitRequiresActiveOperation(
                        FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched(),
                        pendingActionStart != null,
                        pendingActionCommit != null,
                        activeCrossTargetActionStarted,
                        activeCrossTargetActionPosition != null)) {
                    throw new IllegalStateException(
                            "M3 repeat Air ABORT has no exact Rust permit for its active operation");
                }
                if (pendingInventoryCallbackTransaction != null) {
                    pendingInventoryCallbackBaseline = null;
                    pendingInventoryCallbackTransaction = null;
                    throw new IllegalStateException(
                            "M3 inventory callback START lost its Rust-authorized ABORT permit");
                }
                if (pendingRustPlayerActionMutationBaseline && pendingActionStart != null) {
                    cancelRustPlayerActionStart(server, pendingActionStart);
                    pendingRustPlayerActionMutationBaseline = false;
                }
                return true;
            }
            transaction = M3PlayerActionTransaction.decode(
                    encoded,
                    System.getProperty("rsfabric.m3.worldId", ""),
                    System.getProperty("rsfabric.m3.tickEpoch", ""),
                    generation,
                    player.getUuid(),
                    packet,
                    Boolean.getBoolean("rsfabric.m3.playerInventoryCallbackProbe"));
            validatePlayerActionTransaction(transaction, start, stop, abort);
            if (!actionDimension.equals(transaction.dimension())) {
                throw new IllegalStateException("M3 player-action permit changed its exact Java dimension");
            }
        }
        boolean crossTargetProbe = Boolean.getBoolean(PLAYER_ACTION_CROSS_TARGET_PROBE_PROPERTY);
        boolean repeatAction = FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched();
        boolean repeatAbort = repeatAbortSkipsWorldTargetChecks(repeatAction, abort);
        boolean operationScopedAction = crossTargetProbe || repeatAction;
        boolean sameCellJavaFallbackProbe =
                Boolean.getBoolean(PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE_PROPERTY);
        BlockPos currentInteractionTarget = M3TickTransactionApplier.interactionPosition();
        boolean allowSameCellJavaFallback = crossTargetProbe
                && sameCellJavaFallbackProbe
                && transactionProbe
                && transaction != null
                && isEligibleJavaFallbackPlayerAction(player, transaction)
                && currentInteractionTarget != null
                && currentInteractionTarget.equals(packet.getPos());
        if (allowSameCellJavaFallback) {
            BlockState fallbackBaseline = actionWorld.getBlockState(currentInteractionTarget);
            allowSameCellJavaFallback = transaction.matchesJavaFallbackBaseline(
                    Registries.BLOCK.getId(fallbackBaseline.getBlock()).toString(),
                    Block.STATE_IDS.getRawId(fallbackBaseline));
        }
        BlockPos target;
        if (repeatAction) {
            boolean fabricAfter = FrontendMixinConfigPlugin.m3RepeatBreakFabricAfterLatched();
            String result = fabricAfter ? "minecraft:gold_block" : "minecraft:air";
            if (crossTargetProbe || !transactionProbe || transaction == null
                    || !"minecraft:glass".equals(transaction.expectedBlock())
                    || !result.equals(transaction.resultBlock())
                    || (!abort && (!isEligibleRustPlayerActionMutation(player, transaction)
                            || !M3WorldCommitPersistentState.rustWorldAuthorityAvailable(server)
                            || hasPlayerBlockBreakCallbackInterest() != fabricAfter
                            || !repeatBreakActionAdmissionAllowed(false)))) {
                throw new IllegalStateException("M3 repeated action is outside its admitted Glass break profile");
            }
            // START/STOP require a loaded real position. ABORT only releases its already-admitted
            // operation and must not read or load the target block/chunk.
            target = transaction.position();
            if (!repeatAbort
                    && (!actionWorld.isInBuildLimit(target)
                            || !actionWorld.getWorldBorder().contains(target)
                            || !actionWorld.isChunkLoaded(target))) {
                throw new IllegalStateException("M3 repeated action target is outside the loaded world");
            }
        } else {
            target = M3TickTransactionApplier.selectPlayerActionTarget(packet.getPos(), allowSameCellJavaFallback);
        }
        if (target == null || !target.equals(packet.getPos())) {
            throw new IllegalStateException(
                    "M3 player action targeted an unexpected block: " + packet.getPos());
        }
        BlockState targetState = null;
        int targetStateId = -1;
        String targetBlockId = null;
        if (!repeatAbort) {
            targetState = actionWorld.getBlockState(target);
            if (repeatAction && !targetState.isOf(Blocks.GLASS)) {
                throw new IllegalStateException("M3 repeated action requires an exact live Glass baseline");
            }
            targetStateId = Block.STATE_IDS.getRawId(targetState);
            targetBlockId = Registries.BLOCK.getId(targetState.getBlock()).toString();
        }
        boolean exactGlassToAirStart = transaction != null
                && "start".equals(transaction.phase())
                && "minecraft:glass".equals(transaction.expectedBlock())
                && "minecraft:air".equals(transaction.resultBlock());
        boolean possibleAirTargetAbortOnlyStart = !repeatAbort
                && transactionProbe
                && start
                && targetState.isAir()
                && targetStateId == 0
                && exactGlassToAirStart;
        boolean eligibleAirTargetMutation = possibleAirTargetAbortOnlyStart
                && isEligibleRustPlayerActionMutation(player, transaction);
        boolean airTargetHasRustAuthority = eligibleAirTargetMutation
                && M3WorldCommitPersistentState.rustWorldAuthorityAvailable(server);
        boolean airTargetAbortOnlyStart = !repeatAbort
                && isSafeAirTargetStartForAbortOnly(
                        transactionProbe,
                        start,
                        targetState.isAir(),
                        targetStateId,
                        exactGlassToAirStart,
                        eligibleAirTargetMutation,
                        airTargetHasRustAuthority);
        boolean airTargetAbortOnlyCompletion = !repeatAbort
                && pendingAirTargetAbortOnly
                && pendingActionStart != null
                && pendingActionStart.sameOperation(transaction)
                && (stop || abort)
                && targetState.isAir()
                && targetStateId == 0;
        boolean airTargetAbortOnly = airTargetAbortOnlyStart || airTargetAbortOnlyCompletion;
        M3PlayerActionTransaction.JavaFallbackReason javaFallbackReason = null;
        if (!repeatAbort) {
            if (targetState.isOf(Blocks.GLASS)) {
                if (transactionProbe
                        && hasPlayerBlockBreakCallbackInterest()
                        && transaction != null
                        && transaction.supportsJavaFallbackBreak()) {
                    javaFallbackReason = M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK;
                }
            } else if (!airTargetAbortOnly) {
                javaFallbackReason = M3PlayerActionTransaction.JavaFallbackReason.UNSUPPORTED_BLOCK_BASELINE;
            }
        }
        boolean javaFallbackCandidate = javaFallbackReason != null;
        if (javaFallbackCandidate && (!transactionProbe
                || !isEligibleJavaFallbackPlayerAction(player, transaction)
                || !transaction.matchesJavaFallbackBaseline(targetBlockId, targetStateId, javaFallbackReason))) {
            throw new IllegalStateException(
                    "M3 player action target requires an unsupported Java fallback outside its bounded allowlist: "
                            + targetState);
        }
        if (transactionProbe) {
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_AUTHORIZED world_id=%s epoch=%s operation_sequence=%d "
                            + "idempotency_key=%s generation=%d uuid=%s phase=%s packet_sequence=%d "
                            + "position=%s expected=minecraft:glass vanilla_handler=true%n",
                    transaction.worldId(),
                    transaction.epoch(),
                    transaction.operationSequence(),
                    transaction.idempotencyKey(),
                    transaction.sessionGeneration(),
                    transaction.playerUuid(),
                    transaction.phase(),
                    transaction.packetSequence(),
                    target);
        }
        if (start) {
            if (observedPlayerActionGeneration != 0 && observedPlayerActionGeneration != generation) {
                boolean distinctSessionAction = Boolean.getBoolean(PLAYER_ACTION_DISTINCT_SESSION_PROPERTY)
                        || M3FixtureScenario.current().has(M3FixtureScenario.Switch.CONCURRENT_ACTION_START_OVERLAP);
                boolean repeatAfterRetirement = repeatAction
                        && generation > observedPlayerActionGeneration
                        && !BOUND_SESSIONS.containsKey(observedPlayerActionGeneration)
                        && pendingActionStart == null && pendingActionCommit == null;
                if (!repeatAfterRetirement && (!distinctSessionAction
                        || generation != observedPlayerActionGeneration + 1)) {
                    throw new IllegalStateException("M3 player actions crossed Rust session generations");
                }
                // Rust serializes owners; retain only the last committed action's summary before admitting its peer.
                if (repeatAfterRetirement || shouldResetCompletedPlayerActionPacketsForNextGeneration(
                        distinctSessionAction,
                        observedPlayerActionGeneration,
                        generation,
                        observedStartDestroyPackets,
                        observedStopDestroyPackets,
                        actionTransactionCommitObserved,
                        pendingActionStart != null || pendingActionCommit != null)) {
                    observedStartDestroyPackets = 0;
                    observedStopDestroyPackets = 0;
                } else if (observedStartDestroyPackets != 0 || observedStopDestroyPackets != 0) {
                    throw new IllegalStateException(
                            "M3 next player-action generation advanced before its predecessor committed or aborted");
                }
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_SESSION_GENERATION_ADVANCED previous_generation=%d "
                                + "generation=%d serialized=true exact_player_uuid=%s%n",
                        observedPlayerActionGeneration,
                        generation,
                        player.getUuid());
            }
            observedPlayerActionGeneration = generation;
            if (operationScopedAction) {
                if (activeCrossTargetActionPosition != null
                        || activeCrossTargetActionStarted
                        || activeCrossTargetActionStopped
                        || pendingActionStart != null
                        || pendingActionCommit != null
                        || (repeatAction && (pendingDurableOutboundTransaction != null
                                || pendingDurableOutboundCandidate != null))) {
                    throw new IllegalStateException(
                            "M3 sequential player-action received START before the prior target committed");
                }
                if (repeatAction) {
                    observedStartDestroyPackets = 0;
                    observedStopDestroyPackets = 0;
                }
                activeCrossTargetActionPosition = target;
                activeCrossTargetActionStarted = true;
            } else if (observedStartDestroyPackets != 0 || observedStopDestroyPackets != 0) {
                throw new IllegalStateException("M3 player action probe received duplicate or reordered START packet");
            }
            Vec3d eye = player.getEyePos();
            Vec3d lookEnd = eye.add(player.getRotationVec(1.0F).multiply(6.0));
            BlockPos lookedAt = actionWorld
                    .raycast(new RaycastContext(
                            eye,
                            lookEnd,
                            RaycastContext.ShapeType.OUTLINE,
                            RaycastContext.FluidHandling.NONE,
                            player))
                    .getBlockPos();
            if (shouldRejectPlayerActionViewTarget(!lookedAt.equals(target), airTargetAbortOnlyStart)) {
                throw new IllegalStateException(
                        "M3 player action target is not on the bound player's six-block view ray: " + lookedAt);
            }
            observedTargetStateId = targetStateId;
            observedTargetBlockId = targetBlockId;
            if (transactionProbe) {
                pendingJavaFallbackAction = javaFallbackCandidate;
                pendingJavaFallbackReason = javaFallbackReason;
                pendingRustPlayerActionMutationBaseline = false;
                pendingAirTargetAbortOnly = airTargetAbortOnlyStart;
                if (airTargetAbortOnlyStart) {
                    System.out.printf(
                            "RS_FABRIC_M3_PLAYER_ACTION_STALE_TARGET_START_ABORT_ONLY generation=%d "
                                    + "uuid=%s operation_sequence=%d position=%s observed=minecraft:air "
                                    + "state_id=0 commit_allowed=false%n",
                            generation,
                            player.getUuid(),
                            transaction.operationSequence(),
                            target);
                } else if (!javaFallbackCandidate
                        && !airTargetAbortOnlyStart
                        && isEligibleRustPlayerActionMutation(player, transaction)
                        && M3WorldCommitPersistentState.rustWorldAuthorityAvailable(server)) {
                    if (!observeRustPlayerActionStart(server, player, transaction)) {
                        rejectPlayerActionWriteIntent(server, "rust-rejected-player-action-start-baseline");
                        throw new IllegalStateException("Rust rejected the exact M3 player-action START baseline");
                    }
                    pendingRustPlayerActionMutationBaseline = true;
                } else if (javaFallbackCandidate) {
                    System.out.printf(
                            "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=%s "
                                    + "position=%s before=%s before_state_id=%d durable_handoff_required=true%n",
                            javaFallbackReason == M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK
                                    ? "player-block-break-callback-interest"
                                    : "unsupported-block-baseline",
                            target,
                            observedTargetBlockId,
                            observedTargetStateId);
                } else if (!airTargetAbortOnlyStart
                        && isEligibleRustPlayerActionMutation(player, transaction)) {
                    System.out.printf(
                            "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK reason=incomplete-rust-world-authority "
                                    + "position=%s%n",
                            target);
                }
                if (Boolean.getBoolean("rsfabric.m3.playerInventoryCallbackProbe")) {
                    if (transaction.inventoryCallbackPermit() == null) {
                        throw new IllegalStateException("M3 inventory callback START omitted its typed Rust permit");
                    }
                    pendingInventoryCallbackBaseline = captureEmptyInventoryBaseline(player);
                    pendingInventoryCallbackTransaction = transaction;
                }
                pendingActionStart = transaction;
                actionReceiptPendingServer = server;
                pendingActionDeadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                        transaction.maxAgeMillis());
            }
        } else if (stop) {
            if (pendingAirTargetAbortOnly) {
                throw new IllegalStateException(
                        "M3 promoted START observed Air and must be canceled by ABORT before any STOP commit");
            }
            if (operationScopedAction) {
                if (!activeCrossTargetActionStarted
                        || activeCrossTargetActionStopped
                        || !target.equals(activeCrossTargetActionPosition)) {
                    throw new IllegalStateException(
                            "M3 sequential player-action received STOP without its exact preceding START");
                }
                activeCrossTargetActionStopped = true;
            } else if (observedStartDestroyPackets != 1 || observedStopDestroyPackets != 0) {
                throw new IllegalStateException("M3 player action probe received STOP without one preceding START");
            }
            if (observedTargetStateId != targetStateId) {
                throw new IllegalStateException(
                        "M3 player action target state changed between START and STOP: start="
                                + observedTargetStateId + " stop=" + targetStateId);
            }
            if (transactionProbe) {
                boolean callbackFallbackReplan = allowsPlayerBreakCallbackFallbackReplan(
                        repeatAction,
                        !pendingJavaFallbackAction
                                && transaction.canReplanPlayerBreakCallbackFallbackFrom(
                                        pendingActionStart,
                                        pendingRustPlayerActionMutationBaseline,
                                        pendingJavaFallbackAction,
                                        pendingJavaFallbackReason,
                                        javaFallbackReason,
                                        targetBlockId,
                                        targetStateId));
                if (javaFallbackReason != pendingJavaFallbackReason && !callbackFallbackReplan) {
                    rejectPlayerActionWriteIntent(server, "player-break-callback-interest-changed-after-start");
                    throw new IllegalStateException(
                            "M3 player-break callback interest changed after Rust admitted the action START");
                }
                if (callbackFallbackReplan) {
                    pendingJavaFallbackAction = true;
                    pendingJavaFallbackReason = javaFallbackReason;
                }
                if (pendingJavaFallbackAction
                        && (!isEligibleJavaFallbackPlayerAction(player, transaction)
                                || !transaction.matchesJavaFallbackBaseline(
                                        targetBlockId, targetStateId, pendingJavaFallbackReason)
                                || !observedTargetBlockId.equals(targetBlockId)
                                || observedTargetStateId != targetStateId)) {
                    rejectPlayerActionWriteIntent(server, "java-fallback-action-changed-eligibility-before-stop");
                    throw new IllegalStateException(
                            "M3 Java fallback action changed its bounded target or player eligibility before STOP");
                }
                if (Boolean.getBoolean("rsfabric.m3.playerInventoryCallbackProbe")
                        && (pendingInventoryCallbackBaseline == null
                                || pendingInventoryCallbackTransaction == null
                                || !pendingInventoryCallbackTransaction.sameOperation(transaction)
                                || !inventoryMatchesBaseline(
                                        player.getInventory(), pendingInventoryCallbackBaseline))) {
                    throw new IllegalStateException(
                            "M3 inventory callback START baseline did not match its exact Rust STOP operation");
                }
                boolean javaFallback = pendingJavaFallbackAction;
                boolean rustMutation = !javaFallback
                        && pendingRustPlayerActionMutationBaseline
                        && isEligibleRustPlayerActionMutation(player, transaction);
                if (pendingRustPlayerActionMutationBaseline && !rustMutation) {
                    cancelRustPlayerActionStart(server, transaction);
                    pendingRustPlayerActionMutationBaseline = false;
                    if (callbackFallbackReplan) {
                        System.out.printf(
                                "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_REPLANNED "
                                        + "reason=player-block-break-callback-interest "
                                        + "operation_sequence=%d idempotency_key=%s generation=%d uuid=%s "
                                        + "position=%d,%d,%d start_packet_sequence=%d stop_packet_sequence=%d "
                                        + "before=%s before_state_id=%d "
                                        + "rust_start_cancelled=true before_world_commit=true%n",
                                transaction.operationSequence(),
                                transaction.idempotencyKey(),
                                transaction.sessionGeneration(),
                                transaction.playerUuid(),
                                transaction.x(),
                                transaction.y(),
                                transaction.z(),
                                transaction.startPacketSequence(),
                                transaction.packetSequence(),
                                targetBlockId,
                                targetStateId);
                    }
                }
                pendingActionCommit = transaction;
                pendingActionStart = null;
                long reservedWorldRevision = rustMutation
                        ? beginRustPlayerActionWorldMutation(server, player, transaction)
                        : beginRustPlayerActionWorldCommit(server, player, transaction);
                pendingRustPlayerActionMutationBaseline = false;
                pendingRustPlayerActionMutationActive = rustMutation;
                if (Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")) {
                    if (reservedWorldRevision <= 0) {
                        rejectPlayerActionWriteIntent(server, "rust-did-not-reserve-world-revision");
                        throw new IllegalStateException("Rust did not reserve the M3 player-action world revision");
                    }
                    if (rustMutation) {
                        M3WorldCommitPersistentState.beginRustWorldCellFlight(
                                server, transaction.idempotencyKey(), transaction.dimension(), transaction.position());
                    }
                    pendingActionWriteIntent = transaction;
                    pendingActionBlockWriteIntent = null;
                    boolean fabricCallbackResult = "minecraft:gold_block".equals(transaction.resultBlock());
                    boolean emptyHand = player.getMainHandStack().isEmpty() && player.getOffHandStack().isEmpty();
                    boolean exactSameCellFallbackTool = javaFallback
                            && isEligibleSameCellJavaFallbackTool(
                                    Boolean.getBoolean(PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE_PROPERTY),
                                    player.getInventory().selectedSlot,
                                    Registries.ITEM.getId(player.getMainHandStack().getItem()).toString(),
                                    player.getMainHandStack().getCount(),
                                    player.getOffHandStack().isEmpty());
                    if (!("minecraft:air".equals(transaction.resultBlock()) || fabricCallbackResult)
                            || fabricCallbackResult != Boolean.getBoolean("rsfabric.m3.playerFabricModMutationProbe")
                            || (!emptyHand && !exactSameCellFallbackTool)) {
                        rejectPlayerActionWriteIntent(server, "durable-action-player-tool-is-outside-the-exact-allowlist");
                        return false;
                    }
                    try {
                        M3PlayerActionBlockWriteIntent writeIntent = new M3PlayerActionBlockWriteIntent(
                                actionWorld, transaction.position(), fabricCallbackResult, javaFallback);
                        pendingActionBlockWriteIntent = writeIntent;
                        long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
                        if (pendingDurableOutboundTransaction != null || pendingDurableOutboundCandidate != null) {
                            throw new IllegalStateException(
                                    "a prior M3 durable player-action packet gate has no matching receipt");
                        }
                        M3WorldCommitPersistentState.Snapshot durableCandidate =
                                M3WorldCommitPersistentState.preparePlayerActionCommitIntent(
                                        server,
                                        tickSequence,
                                        transaction,
                                        targetStateId,
                                        reservedWorldRevision,
                                        rustMutation,
                                        javaFallback ? pendingJavaFallbackReason : null);
                        if (!durablePlayerActionSnapshotMatches(durableCandidate, transaction, tickSequence)) {
                            throw new IllegalStateException(
                                    "forced M3 player-action snapshot does not match its exact transaction");
                        }
                        if (!Boolean.TRUE.equals(invoke(
                                BEGIN_DURABLE_OUTBOUND_GATE, boundGeneration, tickSequence))) {
                            throw new IllegalStateException(
                                    "Rust player-session mailbox rejected the durable outbound gate");
                        }
                        pendingDurableOutboundTransaction = transaction;
                        pendingDurableOutboundCandidate = durableCandidate;
                        beginSaveTimingProbeContext(server, tickSequence, transaction.operationSequence());
                        System.out.printf(
                                "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_ARMED tick_sequence=%d "
                                        + "operation_sequence=%d generation=%d position=%d,%d,%d%n",
                                tickSequence,
                                transaction.operationSequence(),
                                transaction.sessionGeneration(),
                                transaction.x(),
                                transaction.y(),
                                transaction.z());
                        writeIntent.markPrepared();
                    } catch (ReflectiveOperationException | RuntimeException error) {
                        rejectPlayerActionWriteIntent(
                                server, "durable-intent-rejected:" + error.getClass().getSimpleName());
                        System.err.printf(
                                "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_INTENT_REJECTED "
                                        + "operation_sequence=%d reason=%s detail=%s%n",
                                transaction.operationSequence(),
                                error.getClass().getName(),
                                boundedFailureDetail(error));
                        return false;
                    }
                }
            }
        } else if (abort) {
            if (transactionProbe) {
                boolean cancelsObservedStart =
                        isMatchingPlayerActionOperation(pendingActionStart, transaction);
                if (cancelsObservedStart) {
                    if (repeatAction) {
                        if (!activeCrossTargetActionStarted
                                || activeCrossTargetActionStopped
                                || !target.equals(activeCrossTargetActionPosition)) {
                            throw new IllegalStateException(
                                    "M3 repeated ABORT did not match its active operation target");
                        }
                    } else if (observedStartDestroyPackets != 1 || observedStopDestroyPackets != 0) {
                        throw new IllegalStateException(
                                "M3 player-action ABORT did not match one active START without STOP");
                    }
                    observedStartDestroyPackets = 0;
                    observedStopDestroyPackets = 0;
                    System.out.printf(
                            "RS_FABRIC_M3_PLAYER_ACTION_ABORTED_START_CLEARED generation=%d "
                                    + "operation_sequence=%d start_packets=1 stop_packets=0%n",
                            generation,
                            transaction.operationSequence());
                }
                if (pendingRustPlayerActionMutationBaseline) {
                    cancelRustPlayerActionStart(server, transaction);
                    pendingRustPlayerActionMutationBaseline = false;
                }
                pendingActionStart = null;
                M3WorldCommitPersistentState.abortRustWorldCellFlight(server, pendingActionCommit);
                pendingActionCommit = null;
                pendingAirTargetAbortOnly = false;
                pendingJavaFallbackAction = false;
                pendingJavaFallbackReason = null;
                pendingInventoryCallbackBaseline = null;
                pendingInventoryCallbackTransaction = null;
                pendingRustPlayerActionMutationActive = false;
                pendingActionWriteIntent = null;
                pendingActionBlockWriteIntent = null;
                if (operationScopedAction) {
                    activeCrossTargetActionPosition = null;
                    activeCrossTargetActionStarted = false;
                    activeCrossTargetActionStopped = false;
                }
                if (actionReceiptPendingServer == server) {
                    actionReceiptPendingServer = null;
                }
                pendingActionDeadlineNanos = 0;
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_ABORTED generation=%d uuid=%s "
                                + "operation_sequence=%d idempotency_key=%s position=%s%n",
                        generation,
                        player.getUuid(),
                        transaction.operationSequence(),
                        transaction.idempotencyKey(),
                        target);
            }
            if (shouldAcknowledgeAbortConsumption(
                    transactionProbe,
                    transaction != null)) {
                ACTION_ABORT_ACK_AFTER_HANDLER.set(new PendingActionAbortAcknowledgement(
                        generation, transaction.operationSequence(), transaction.idempotencyKey()));
            }
            return true;
        }
        if (action.equals("START_DESTROY_BLOCK")) {
            observedStartDestroyPackets++;
        } else {
            observedStopDestroyPackets++;
        }
        System.out.printf(
                "RS_FABRIC_M3_JAVA_PLAYER_ACTION generation=%d uuid=%s action=%s sequence=%d "
                        + "position=%s block=%s state_id=%d exact_handler=true players=%d%n",
                generation,
                player.getUuid(),
                action,
                packet.getSequence(),
                target,
                observedTargetBlockId,
                targetStateId,
                server.getPlayerManager().getCurrentPlayerCount());
        return true;
    }

    /** Publishes the ABORT acknowledgement only after Vanilla's player-action handler returns. */
    public static void acknowledgeObservedPlayerActionAbort(ServerPlayNetworkHandler handler) {
        PendingActionAbortAcknowledgement acknowledgement = ACTION_ABORT_ACK_AFTER_HANDLER.get();
        ACTION_ABORT_ACK_AFTER_HANDLER.remove();
        if (acknowledgement == null) {
            return;
        }
        if (boundPlayer == null || handler != boundPlayer.networkHandler
                || acknowledgement.generation() != boundGeneration) {
            throw new IllegalStateException(
                    "M3 ABORT acknowledgement left its exact Java-bound player handler");
        }
        try {
            if (!Boolean.TRUE.equals(invoke(
                    ACKNOWLEDGE_ACTION_ABORT,
                    acknowledgement.generation(),
                    acknowledgement.operationSequence(),
                    acknowledgement.idempotencyKey().toString()))) {
                throw new IllegalStateException(
                        "Java player-session mailbox rejected the consumed M3 ABORT acknowledgement");
            }
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException(
                    "Java could not acknowledge the consumed M3 ABORT to Rust", error);
        }
    }

    /** One-shot physical adapter check for each exact durable transition in the action. */
    public static boolean allowDurablePlayerActionBlockWrite(
            net.minecraft.world.World candidateWorld,
            BlockPos position,
            BlockState nextState,
            int flags,
            int maxUpdateDepth) {
        boolean durableCommitEnabled = Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY);
        boolean writeGuardInstalled = FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled();
        MinecraftServer server = candidateWorld instanceof ServerWorld serverWorld
                ? serverWorld.getServer()
                : boundServer;
        ServerWorld candidateServerWorld = candidateWorld instanceof ServerWorld serverWorld ? serverWorld : null;
        String candidateDimension = M3WorldDimension.id(candidateServerWorld);
        if (candidateWorld instanceof ServerWorld) {
            if (server == null) {
                if (writeGuardInstalled) {
                    rejectPlayerActionWriteIntent(boundServer, "server-world-write-has-no-live-server");
                    return false;
                }
            } else if (writeGuardInstalled && !server.isOnThread()) {
                rejectPlayerActionWriteIntent(server, "server-world-write-arrived-off-server-thread");
                return false;
            }
            if (writeGuardInstalled && boundServer != null && boundServer != server) {
                rejectPlayerActionWriteIntent(server, "server-world-write-crossed-session-server");
                return false;
            }
        }
        if (!durableCommitEnabled) {
            if (pendingRustPlayerActionMutationActive
                    || (pendingActionWriteIntent != null && pendingActionBlockWriteIntent != null)) {
                rejectPlayerActionWriteIntent(server, "durable-player-action-disabled-during-active-write");
                return false;
            }
            return admitJavaOwnedWorldCellWrite(server, candidateWorld, position, nextState);
        }
        if (!writeGuardInstalled) {
            rejectPlayerActionWriteIntent(boundServer, "durable-player-action-enabled-without-startup-world-write-guard");
            return false;
        }
        M3PlayerActionTransaction transaction = pendingActionWriteIntent;
        M3PlayerActionBlockWriteIntent writeIntent = pendingActionBlockWriteIntent;
        M3PlayerActionTransaction activeMutation = pendingActionCommit;
        if (pendingRustPlayerActionMutationActive
                && activeMutation != null
                && (position == null || activeMutation.position().equals(position))
                && (server == null || M3WorldDimension.matches(candidateServerWorld, activeMutation.dimension()))
                && (transaction == null || writeIntent == null || server == null)) {
            rejectPlayerActionWriteIntent(server, "rust-owned-write-lost-its-projection-intent");
            return false;
        }
        M3PlayerActionBlockWriteIntent.Route writeRoute = transaction == null || writeIntent == null
                ? M3PlayerActionBlockWriteIntent.Route.PASS_THROUGH_JAVA_OWNED
                : writeIntent.route(candidateWorld, position);
        if (writeRoute == M3PlayerActionBlockWriteIntent.Route.VALIDATE_JAVA_FALLBACK) {
            if (server == null || !server.isOnThread() || !writeIntent.prepared()) {
                rejectPlayerActionWriteIntent(server, "java-fallback-write-arrived-before-its-forced-intent");
                return false;
            }
            BlockState currentState = candidateWorld.getBlockState(position);
            int currentStateId = Block.STATE_IDS.getRawId(currentState);
            boolean exactFallbackWrite = pendingJavaFallbackAction
                    && !pendingRustPlayerActionMutationActive
                    && transaction.sameOperation(pendingActionCommit)
                    && transaction.supportsJavaFallbackBreak()
                    && pendingJavaFallbackReason != null
                    && transaction.position().equals(position)
                    && currentStateId == observedTargetStateId
                    && Registries.BLOCK.getId(currentState.getBlock()).toString().equals(observedTargetBlockId)
                    && nextState != null
                    && nextState.isAir()
                    && Block.STATE_IDS.getRawId(nextState) == 0
                    && !writeIntent.consumed();
            if (!exactFallbackWrite) {
                rejectPlayerActionWriteIntent(server, "block-write-does-not-match-exact-java-fallback-intent");
                return false;
            }
            if (prepareWorldCellForJavaOwnedWrite(server, candidateWorld, position, nextState)
                    != JavaOwnedWriteAdmission.ADMITTED) {
                rejectPlayerActionWriteIntent(server, "java-fallback-world-cell-write-could-not-be-admitted");
                return false;
            }
            writeIntent.consumeVanillaWrite();
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_WRITE_AUTHORIZED generation=%d "
                            + "operation_sequence=%d idempotency_key=%s dimension=%s "
                            + "position=%s before=%s before_state_id=%d after=minecraft:air "
                            + "after_state_id=0 ownership_handoff_before_write=true vanilla_writer=true%n",
                    boundGeneration,
                    transaction.operationSequence(),
                    transaction.idempotencyKey(),
                    candidateDimension,
                    position,
                    observedTargetBlockId,
                    observedTargetStateId);
            return true;
        }
        if (transaction == null
                || writeIntent == null
                || server == null
                || writeRoute == M3PlayerActionBlockWriteIntent.Route.PASS_THROUGH_JAVA_OWNED) {
            return admitJavaOwnedWorldCellWrite(server, candidateWorld, position, nextState);
        }
        if (!server.isOnThread()) {
            rejectPlayerActionWriteIntent(server, "block-write-arrived-off-server-thread");
            return false;
        }
        if (!writeIntent.prepared()) {
            rejectPlayerActionWriteIntent(server, "block-write-arrived-before-intent-force-completed");
            return false;
        }
        if (!M3WorldDimension.matches(candidateServerWorld, transaction.dimension())) {
            rejectPlayerActionWriteIntent(server, "player-action-write-crossed-its-exact-dimension");
            return false;
        }
        BlockState currentState = candidateWorld.getBlockState(position);
        int currentStateId = Block.STATE_IDS.getRawId(currentState);
        int nextStateId = Block.STATE_IDS.getRawId(nextState);
        boolean callbackWrite = writeIntent.fabricCallbackWriteArmed();
        boolean vanillaBreakWrite = !callbackWrite
                && currentState.isOf(Blocks.GLASS)
                && currentStateId == observedTargetStateId
                && nextState.isAir()
                && nextStateId == 0;
        boolean vanillaPlacementWrite = !callbackWrite
                && currentState.isAir()
                && currentStateId == 0
                && nextState.isOf(Blocks.STONE)
                && nextStateId == Block.STATE_IDS.getRawId(Blocks.STONE.getDefaultState());
        boolean fabricCallbackWrite = callbackWrite
                && currentState.isAir()
                && nextState.isOf(Blocks.GOLD_BLOCK)
                && nextStateId > 0;
        boolean expectedWrite = ("minecraft:air".equals(transaction.resultBlock())
                        && vanillaBreakWrite
                        && writeIntent.stageForExpectedResultIsVanillaOnly())
                || ("minecraft:gold_block".equals(transaction.resultBlock())
                        && (vanillaBreakWrite || fabricCallbackWrite))
                || ("minecraft:stone".equals(transaction.resultBlock())
                        && vanillaPlacementWrite
                        && writeIntent.stageForExpectedResultIsVanillaOnly());
        if (transaction.sessionGeneration() != boundGeneration
                || boundPlayer == null
                || !transaction.playerUuid().equals(boundPlayer.getUuid())
                || boundPlayer.networkHandler == null
                || server.getPlayerManager().getPlayer(boundPlayer.getUuid()) != boundPlayer
                || !expectedWrite
                || (!callbackWrite
                        && (!transaction.expectedBlock().equals(
                                        Registries.BLOCK.getId(currentState.getBlock()).toString())
                                || currentStateId != observedTargetStateId))
                || (vanillaBreakWrite
                        && (!"minecraft:air".equals(Registries.BLOCK.getId(nextState.getBlock()).toString())
                                || nextStateId != 0))
                || (vanillaPlacementWrite
                        && (!"minecraft:stone".equals(Registries.BLOCK.getId(nextState.getBlock()).toString())
                                || nextStateId != Block.STATE_IDS.getRawId(Blocks.STONE.getDefaultState())))
                || (fabricCallbackWrite
                        && (!"minecraft:air".equals(Registries.BLOCK.getId(currentState.getBlock()).toString())
                                || !"minecraft:gold_block".equals(
                                        Registries.BLOCK.getId(nextState.getBlock()).toString())))
                || writeIntent.consumed()) {
            rejectPlayerActionWriteIntent(server, "block-write-does-not-match-exact-player-action-intent");
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_REJECTED generation=%d "
                            + "operation_sequence=%d position=%s current_state_id=%d next_state_id=%d%n",
                    boundGeneration,
                    transaction.operationSequence(),
                    position,
                    currentStateId,
                    nextStateId);
            return false;
        }
        if (!fabricCallbackWrite && pendingRustPlayerActionMutationActive) {
            long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
            String dimension = candidateDimension;
            String beforeBlockId = Registries.BLOCK.getId(currentState.getBlock()).toString();
            String afterBlockId = Registries.BLOCK.getId(nextState.getBlock()).toString();
            boolean authorized;
            try {
                authorized = Boolean.TRUE.equals(invoke(
                        AUTHORIZE_RUST_PLAYER_ACTION_WORLD_WRITE,
                        server,
                        tickSequence,
                        transaction.worldId().toString(),
                        transaction.epoch().toString(),
                        dimension,
                        position.getX(),
                        position.getY(),
                        position.getZ(),
                        beforeBlockId,
                        currentStateId,
                        afterBlockId,
                        nextStateId));
            } catch (ReflectiveOperationException error) {
                rejectPlayerActionWriteIntent(server, "rust-world-write-authorization-bridge-failed");
                throw new IllegalStateException("M3 Rust world write authorization could not reach native authority", error);
            }
            if (!authorized) {
                rejectPlayerActionWriteIntent(server, "rust-world-write-authorization-rejected");
                return false;
            }
        }
        if (fabricCallbackWrite && pendingRustPlayerActionMutationActive) {
            long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
            String dimension = candidateDimension;
            String beforeBlockId = Registries.BLOCK.getId(currentState.getBlock()).toString();
            String afterBlockId = Registries.BLOCK.getId(nextState.getBlock()).toString();
            boolean authorized;
            try {
                authorized = Boolean.TRUE.equals(invoke(
                        AUTHORIZE_RUST_PLAYER_ACTION_CALLBACK_WORLD_WRITE,
                        server,
                        tickSequence,
                        transaction.worldId().toString(),
                        transaction.epoch().toString(),
                        dimension,
                        position.getX(),
                        position.getY(),
                        position.getZ(),
                        PLAYER_BLOCK_BREAK_CALLBACK_ID,
                        beforeBlockId,
                        currentStateId,
                        afterBlockId,
                        nextStateId));
            } catch (ReflectiveOperationException error) {
                rejectPlayerActionWriteIntent(server, "rust-callback-world-write-authorization-bridge-failed");
                throw new IllegalStateException(
                        "M3 Rust callback world write authorization could not reach native authority", error);
            }
            if (!authorized) {
                rejectPlayerActionWriteIntent(server, "rust-callback-world-write-authorization-rejected");
                return false;
            }
            System.out.printf(
                    "RS_FABRIC_M3_RUST_WORLD_CALLBACK_WRITE_AUTHORIZED sequence=%d world_id=%s epoch=%s "
                            + "dimension=%s position=%s callback=%s before=%s state_id=%d "
                            + "after=%s state_id=%d one_shot=true%n",
                    tickSequence,
                    transaction.worldId(),
                    transaction.epoch(),
                    dimension,
                    position,
                    PLAYER_BLOCK_BREAK_CALLBACK_ID,
                    beforeBlockId,
                    currentStateId,
                    afterBlockId,
                    nextStateId);
        }
        if ((vanillaBreakWrite || vanillaPlacementWrite) && pendingRustPlayerActionMutationActive) {
            try {
                M3WorldCommitPersistentState.requireWorldAuthorityCheckpointMatchesBeforeProjection(
                        server, candidateDimension, position);
            } catch (RuntimeException | LinkageError error) {
                rejectPlayerActionWriteIntent(server, "rust-world-authority-live-cell-validation-failed");
                throw error;
            }
        } else if (vanillaBreakWrite || vanillaPlacementWrite) {
            M3WorldCommitPersistentState.clearAuthorityCheckpointBeforeJavaOwnedPlayerAction(
                    server, candidateDimension, position);
        }
        if (fabricCallbackWrite) {
            writeIntent.consumeFabricCallbackWrite();
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=%d operation_sequence=%d "
                            + "idempotency_key=%s dimension=%s position=%s "
                            + "phase=fabric_callback before=minecraft:air before_state_id=%d "
                            + "after=minecraft:gold_block after_state_id=%d single_use=true "
                            + "callback=PlayerBlockBreakEvents.AFTER physical_writer=vanilla-server-world "
                            + "wal_forced_before_write=true%n",
                    boundGeneration,
                    transaction.operationSequence(),
                    transaction.idempotencyKey(),
                    candidateDimension,
                    position,
                    currentStateId,
                    nextStateId);
        } else {
            writeIntent.consumeVanillaWrite();
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_AUTHORIZED generation=%d operation_sequence=%d "
                            + "idempotency_key=%s dimension=%s position=%s "
                            + "phase=%s before=%s before_state_id=%d after=%s after_state_id=%d single_use=true "
                            + "physical_writer=vanilla-server-world wal_forced_before_write=true%n",
                    boundGeneration,
                    transaction.operationSequence(),
                    transaction.idempotencyKey(),
                    candidateDimension,
                    position,
                    vanillaPlacementWrite ? "vanilla_placement" : "vanilla_break",
                    transaction.expectedBlock(),
                    currentStateId,
                    Registries.BLOCK.getId(nextState.getBlock()),
                    nextStateId);
        }
        if (pendingRustPlayerActionMutationActive) {
            M3WorldProjectionGuard.authorize(
                    candidateWorld,
                    position,
                    nextState,
                    flags,
                    maxUpdateDepth,
                    fabricCallbackWrite
                            ? M3WorldProjectionGuard.Phase.FABRIC_CALLBACK
                            : vanillaPlacementWrite
                                    ? M3WorldProjectionGuard.Phase.VANILLA_PLACEMENT
                                    : M3WorldProjectionGuard.Phase.VANILLA_BREAK);
        }
        return true;
    }

    /**
     * Admits or refuses a WorldChunk block write that reached the chunk without passing through
     * World.setBlockState. Vanilla worldgen can use ChunkRegion and WrapperProtoChunk to write into
     * loaded chunks, so this boundary repeats the exact tracked-cell rule. A refusal uses the same
     * fail-closed rejection path as the World guard.
     */
    public static boolean allowDirectWorldChunkBlockWrite(ServerWorld world, BlockPos position) {
        MinecraftServer server = world == null ? null : world.getServer();
        String dimension = world == null ? "" : M3WorldDimension.id(world);
        M3WorldChunkCellWriteDecision.Verdict verdict = M3WorldChunkCellWriteDecision.decide(
                M3WorldProjectionGuard.projectionActiveAt(world, position),
                server != null,
                FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled(),
                M3WorldDimension.isSupported(dimension),
                () -> M3WorldCommitPersistentState.isWorldAuthorityCellTrackedFromAnyThread(
                        server, dimension, position));
        if (verdict == M3WorldChunkCellWriteDecision.Verdict.ALLOW) {
            return true;
        }
        System.err.printf(
                "RS_FABRIC_M3_DIRECT_CHUNK_BLOCK_WRITE_REFUSED dimension=%s position=%s verdict=%s "
                        + "on_server_thread=%s%n",
                dimension,
                position,
                verdict,
                server != null && server.isOnThread());
        rejectPlayerActionWriteIntent(
                server,
                verdict == M3WorldChunkCellWriteDecision.Verdict.REFUSE_TRACKED_CELL
                        ? "direct-chunk-write-to-rust-tracked-cell"
                        : "direct-chunk-write-tracked-state-unverifiable");
        return false;
    }

    private static boolean admitJavaOwnedWorldCellWrite(
            MinecraftServer server, World candidateWorld, BlockPos position, BlockState nextState) {
        JavaOwnedWriteAdmission admission = prepareWorldCellForJavaOwnedWrite(
                server, candidateWorld, position, nextState);
        if (admission == JavaOwnedWriteAdmission.REJECTED) {
            rejectPlayerActionWriteIntent(server, "java-world-cell-write-could-not-be-admitted");
        }
        return admission == JavaOwnedWriteAdmission.ADMITTED;
    }

    private static JavaOwnedWriteAdmission prepareWorldCellForJavaOwnedWrite(
            MinecraftServer server, World candidateWorld, BlockPos position, BlockState nextState) {
        if (server == null) {
            return candidateWorld instanceof ServerWorld
                    && FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled()
                            ? JavaOwnedWriteAdmission.REJECTED
                            : JavaOwnedWriteAdmission.ADMITTED;
        }
        if (!(candidateWorld instanceof ServerWorld world)
                || world.getServer() != server
                || !M3WorldDimension.isSupported(M3WorldDimension.id(world))
                || position == null
                || nextState == null) {
            return JavaOwnedWriteAdmission.ADMITTED;
        }
        if (!server.isOnThread()) {
            return JavaOwnedWriteAdmission.REJECTED;
        }
        try {
            if (!M3WorldCommitPersistentState.hasTrackedWorldAuthorityCellsFast(server)
                    && !pendingRustWorldMutation(server)) {
                return JavaOwnedWriteAdmission.ADMITTED;
            }
            return M3WorldCommitPersistentState.prepareWorldCellForJavaOwnedWrite(
                    server, M3WorldDimension.id(world), position, nextState);
        } catch (RuntimeException | LinkageError error) {
            System.err.printf(
                    "RS_FABRIC_M3_TRACKED_CELL_JAVA_HANDOFF_FAILED position=%d,%d,%d cause=%s%n",
                    position.getX(),
                    position.getY(),
                    position.getZ(),
                    error.getClass().getName());
            return JavaOwnedWriteAdmission.REJECTED;
        }
    }

    private static boolean isExactPlayerActionWorld(World world, M3PlayerActionTransaction transaction) {
        return transaction != null
                && world instanceof ServerWorld serverWorld
                && M3WorldDimension.matches(serverWorld, transaction.dimension());
    }

    /**
     * Re-enters the pinned World setter only after Rust has committed the exact mutation.
     * The original Vanilla-requested invocation is cancelled by the Mixin and this adapter
     * lets the established setter body materialize the committed state exactly once.
     */
    public static Boolean projectAuthorizedRustPlayerActionBlockWrite(
            World candidateWorld, BlockPos position, BlockState nextState, int flags, int maxUpdateDepth) {
        if (!pendingRustPlayerActionMutationActive) {
            return null;
        }
        M3PlayerActionTransaction transaction = pendingActionWriteIntent;
        M3PlayerActionBlockWriteIntent writeIntent = pendingActionBlockWriteIntent;
        MinecraftServer server = boundServer;
        if (transaction == null
                || writeIntent == null
                || writeIntent.route(candidateWorld, position)
                        == M3PlayerActionBlockWriteIntent.Route.PASS_THROUGH_JAVA_OWNED) {
            return null;
        }
        if (server == null || !server.isOnThread()) {
            rejectPlayerActionWriteIntent(server, "rust-projection-reached-outside-server-thread");
            return false;
        }

        M3WorldProjectionGuard.ProjectionResult projection;
        try {
            projection = M3WorldProjectionGuard.project(
                    candidateWorld,
                    position,
                    nextState,
                    flags,
                    maxUpdateDepth,
                    () -> rejectBeforeRustPlayerActionProjection(candidateWorld, position, nextState),
                    () -> candidateWorld.setBlockState(position, nextState, flags, maxUpdateDepth));
        } catch (RuntimeException | LinkageError error) {
            rejectPlayerActionWriteIntent(server, "rust-world-projection-threw");
            throw error;
        }
        if (projection == null) {
            rejectPlayerActionWriteIntent(server, "rust-committed-write-has-no-projection-permit");
            return false;
        }
        if (!projection.result()) {
            if (!Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)
                    || !FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled()) {
                System.err.printf(
                        "RS_FABRIC_M3_RUST_WORLD_PROJECTION_REJECTED world_id=%s epoch=%s "
                                + "sequence=%d operation_sequence=%d phase=%s durable_property_enabled=%s "
                                + "guard_installed=%s setter_body_count=%d reason=durable-guard-unavailable%n",
                        transaction.worldId(),
                        transaction.epoch(),
                        M3TickTransactionApplier.activeTickSequence(server),
                        transaction.operationSequence(),
                        projection.phase().marker(),
                        Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY),
                        FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled(),
                        projection.setterBodyCount());
            }
            rejectPlayerActionWriteIntent(server, "rust-committed-world-projection-returned-false");
            return false;
        }
        System.out.printf(
                "RS_FABRIC_M3_RUST_WORLD_MUTATION_PROJECTED world_id=%s epoch=%s "
                        + "sequence=%d operation_sequence=%d idempotency_key=%s "
                        + "dimension=%s position=%s phase=%s after=%s after_state_id=%d "
                        + "projection_adapter=true setter_body_count=%d physical_writer=java%n",
                transaction.worldId(),
                transaction.epoch(),
                M3TickTransactionApplier.activeTickSequence(server),
                transaction.operationSequence(),
                transaction.idempotencyKey(),
                transaction.dimension(),
                position,
                projection.phase().marker(),
                Registries.BLOCK.getId(nextState.getBlock()),
                Block.STATE_IDS.getRawId(nextState),
                projection.setterBodyCount());
        return true;
    }

    private static boolean rejectBeforeRustPlayerActionProjection(
            World candidateWorld, BlockPos position, BlockState nextState) {
        M3PlayerActionBlockWriteIntent writeIntent = pendingActionBlockWriteIntent;
        M3PlayerActionTransaction transaction = pendingActionWriteIntent;
        MinecraftServer server = boundServer;
        BlockState currentState = position == null ? null : candidateWorld.getBlockState(position);
        boolean exactCallbackWrite = transaction != null
                && writeIntent != null
                && writeIntent.consumed()
                && "minecraft:gold_block".equals(transaction.resultBlock())
                && server != null
                && isExactPlayerActionWorld(candidateWorld, transaction)
                && position != null
                && transaction.position().equals(position)
                && currentState != null
                && currentState.isAir()
                && nextState != null
                && nextState.isOf(Blocks.GOLD_BLOCK);
        if (Boolean.getBoolean(INJECT_CLEAR_DURABLE_COMMIT_AFTER_RUST_COMMIT_PROPERTY)
                && !injectedDurableCommitPropertyClear
                && exactCallbackWrite) {
            injectedDurableCommitPropertyClear = true;
            System.clearProperty(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY);
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY_CLEARED_AFTER_RUST_COMMIT "
                            + "operation_sequence=%d tick_sequence=%d phase=fabric_callback "
                            + "dimension=%s position=%d,%d,%d "
                            + "before=%s before_state_id=%d after=%s after_state_id=%d "
                            + "property_enabled=false guard_installed=%s%n",
                    transaction == null ? -1 : transaction.operationSequence(),
                    server == null ? 0 : M3TickTransactionApplier.activeTickSequence(server),
                    transaction == null ? "unknown" : transaction.dimension(),
                    position.getX(),
                    position.getY(),
                    position.getZ(),
                    Registries.BLOCK.getId(currentState.getBlock()),
                    Block.STATE_IDS.getRawId(currentState),
                    Registries.BLOCK.getId(nextState.getBlock()),
                    Block.STATE_IDS.getRawId(nextState),
                    FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled());
        }
        if (!Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)
                || !FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled()) {
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_PROJECTION_GUARD_REJECTED "
                            + "operation_sequence=%d tick_sequence=%d phase=fabric_callback "
                            + "dimension=%s position=%d,%d,%d "
                            + "before=%s before_state_id=%d after=%s after_state_id=%d "
                            + "property_enabled=%s guard_installed=%s setter_body_count=0%n",
                    transaction == null ? -1 : transaction.operationSequence(),
                    server == null ? 0 : M3TickTransactionApplier.activeTickSequence(server),
                    transaction == null ? "unknown" : transaction.dimension(),
                    position.getX(),
                    position.getY(),
                    position.getZ(),
                    Registries.BLOCK.getId(currentState.getBlock()),
                    Block.STATE_IDS.getRawId(currentState),
                    Registries.BLOCK.getId(nextState.getBlock()),
                    Block.STATE_IDS.getRawId(nextState),
                    Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY),
                    FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled());
            rejectPlayerActionWriteIntent(server, "durable-projection-guard-disabled-after-rust-commit");
            return true;
        }
        return injectDurablePlayerActionWorldWriteFailureBeforeMutation(candidateWorld, position, nextState);
    }

    /** Consumes the exact one-shot recursion token so only the projection reaches setter code. */
    public static boolean consumeRustWorldProjectionBodyEntry(
            World world, BlockPos position, BlockState nextState, int flags, int maxUpdateDepth) {
        if (M3WorldProjectionGuard.projectionActive()
                && (!Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)
                        || !FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled())) {
            MinecraftServer server = boundServer;
            M3PlayerActionTransaction transaction = pendingActionWriteIntent;
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_PROJECTION_ENTRY_REJECTED "
                            + "operation_sequence=%d tick_sequence=%d property_enabled=%s "
                            + "guard_installed=%s setter_body_count=0%n",
                    transaction == null ? -1 : transaction.operationSequence(),
                    server == null ? 0 : M3TickTransactionApplier.activeTickSequence(server),
                    Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY),
                    FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled());
            rejectPlayerActionWriteIntent(server, "durable-projection-guard-disabled-at-setter-entry");
            return false;
        }
        return M3WorldProjectionGuard.consumeAuthorizedBodyEntry(
                world, position, nextState, flags, maxUpdateDepth);
    }

    /** Injects one failed physical write before the exact Vanilla setter mutates live state. */
    public static boolean injectDurablePlayerActionWorldWriteFailureBeforeMutation(
            net.minecraft.world.World candidateWorld,
            BlockPos position,
            BlockState nextState) {
        if (!Boolean.getBoolean(PLAYER_ACTION_WORLD_WRITE_FAILURE_PROPERTY)
                || injectedPlayerActionWorldWriteFailure) {
            return false;
        }
        MinecraftServer server = boundServer;
        if (server == null || !server.isOnThread()) {
            return false;
        }
        M3PlayerActionTransaction transaction = pendingActionWriteIntent;
        M3PlayerActionBlockWriteIntent writeIntent = pendingActionBlockWriteIntent;
        boolean fabricCallbackFailure = Boolean.getBoolean(PLAYER_ACTION_WORLD_WRITE_FAILURE_AT_CALLBACK_PROPERTY);
        BlockState currentState = server == null || position == null
                ? null
                : candidateWorld.getBlockState(position);
        int currentStateId = currentState == null ? -1 : Block.STATE_IDS.getRawId(currentState);
        int nextStateId = nextState == null ? -1 : Block.STATE_IDS.getRawId(nextState);
        String expectedBeforeBlock = fabricCallbackFailure ? "minecraft:air" : "minecraft:glass";
        String expectedAfterBlock = fabricCallbackFailure ? "minecraft:gold_block" : "minecraft:air";
        int expectedAfterStateId = fabricCallbackFailure
                ? Block.STATE_IDS.getRawId(Blocks.GOLD_BLOCK.getDefaultState())
                : 0;
        if (transaction == null
                || writeIntent == null
                || !writeIntent.prepared()
                || !writeIntent.consumed()
                || transaction.sessionGeneration() != boundGeneration
                || transaction != pendingActionCommit
                || !expectedAfterBlock.equals(transaction.resultBlock())
                || boundPlayer == null
                || !transaction.playerUuid().equals(boundPlayer.getUuid())
                || server.getPlayerManager().getPlayer(boundPlayer.getUuid()) != boundPlayer
                || !isExactPlayerActionWorld(candidateWorld, transaction)
                || !transaction.position().equals(position)
                || currentState == null
                || nextState == null
                || !Registries.BLOCK.getId(currentState.getBlock()).toString().equals(expectedBeforeBlock)
                || !Registries.BLOCK.getId(nextState.getBlock()).toString().equals(expectedAfterBlock)
                || currentStateId != (fabricCallbackFailure ? 0 : observedTargetStateId)
                || nextStateId != expectedAfterStateId) {
            return false;
        }

        injectedPlayerActionWorldWriteFailure = true;
        // Exercise the shutdown close-time save retry while keeping the exact Glass state unchanged.
        candidateWorld.getChunk(position.getX() >> 4, position.getZ() >> 4).setNeedsSaving(true);
        long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
        M3EntitySaveQuarantineProbe.mutateBeforeWorldWriteFailure(server, tickSequence);
        System.err.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_WORLD_WRITE_FAILURE_INJECTED operation_sequence=%d "
                        + "tick_sequence=%d dimension=%s position=%d,%d,%d "
                        + "boundary=World.setBlockState.head live_mutation=absent callback=%s "
                        + "before=%s before_state_id=%d after=%s after_state_id=%d "
                        + "reported_result=false wal_forced=true shutdown_chunk_batch_dirty_probe=true%n",
                transaction.operationSequence(),
                tickSequence,
                transaction.dimension(),
                position.getX(),
                position.getY(),
                position.getZ(),
                fabricCallbackFailure,
                expectedBeforeBlock,
                currentStateId,
                expectedAfterBlock,
                nextStateId);
        rejectPlayerActionWriteIntent(server, "injected-player-action-world-writer-failure-before-mutation");
        return true;
    }

    /** Test-only process crash after the exact Rust-authorized Fabric Gold setter changed live state. */
    public static void haltAfterDurableFabricPlayerActionBlockWrite(
            net.minecraft.world.World candidateWorld,
            BlockPos position,
            BlockState nextState,
            boolean writeSucceeded) {
        if (!Boolean.getBoolean(PLAYER_ACTION_CALLBACK_AFTER_WRITE_CRASH_PROPERTY)
                || !writeSucceeded
                || injectedFabricCallbackAfterWriteCrash) {
            return;
        }
        MinecraftServer server = boundServer;
        M3PlayerActionTransaction transaction = pendingActionWriteIntent;
        M3PlayerActionBlockWriteIntent writeIntent = pendingActionBlockWriteIntent;
        if (server == null
                || !server.isOnThread()
                || transaction == null
                || writeIntent == null
                || !writeIntent.prepared()
                || !writeIntent.consumed()
                || transaction != pendingActionCommit
                || transaction.sessionGeneration() != boundGeneration
                || !"minecraft:gold_block".equals(transaction.resultBlock())
                || boundPlayer == null
                || !transaction.playerUuid().equals(boundPlayer.getUuid())
                || server.getPlayerManager().getPlayer(boundPlayer.getUuid()) != boundPlayer
                || !isExactPlayerActionWorld(candidateWorld, transaction)
                || position == null
                || !transaction.position().equals(position)
                || nextState == null
                || !nextState.isOf(Blocks.GOLD_BLOCK)
                || Block.STATE_IDS.getRawId(nextState)
                        != Block.STATE_IDS.getRawId(Blocks.GOLD_BLOCK.getDefaultState())) {
            return;
        }
        BlockState liveState = candidateWorld.getBlockState(position);
        if (!liveState.isOf(Blocks.GOLD_BLOCK)
                || Block.STATE_IDS.getRawId(liveState) != Block.STATE_IDS.getRawId(nextState)) {
            throw new IllegalStateException(
                    "M3 Fabric callback crash probe did not reach its exact successful Gold setter");
        }
        injectedFabricCallbackAfterWriteCrash = true;
        long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
        System.out.printf(
                "RS_FABRIC_M3_FABRIC_CALLBACK_AFTER_WRITE_CRASH_HALT exit=84 "
                        + "tick_sequence=%d operation_sequence=%d world_id=%s epoch=%s "
                        + "dimension=%s position=%d,%d,%d callback=%s "
                        + "before=minecraft:air before_state_id=0 after=minecraft:gold_block "
                        + "after_state_id=%d setter_return=true region_file_force=false durable_receipt=false%n",
                tickSequence,
                transaction.operationSequence(),
                transaction.worldId(),
                transaction.epoch(),
                transaction.dimension(),
                position.getX(),
                position.getY(),
                position.getZ(),
                PLAYER_BLOCK_BREAK_CALLBACK_ID,
                Block.STATE_IDS.getRawId(nextState));
        System.out.flush();
        System.err.flush();
        Runtime.getRuntime().halt(84);
    }

    /** Test-only process crash after a Java-owned version-three fallback break setter returns. */
    public static void haltAfterJavaFallbackPlayerActionBlockWrite(
            net.minecraft.world.World candidateWorld,
            BlockPos position,
            BlockState nextState,
            boolean writeSucceeded) {
        if (!Boolean.getBoolean(PLAYER_ACTION_JAVA_FALLBACK_AFTER_WRITE_CRASH_PROPERTY)
                || !writeSucceeded
                || injectedJavaFallbackAfterWriteCrash) {
            return;
        }
        MinecraftServer server = boundServer;
        M3PlayerActionTransaction transaction = pendingActionWriteIntent;
        M3PlayerActionBlockWriteIntent writeIntent = pendingActionBlockWriteIntent;
        if (server == null
                || !server.isOnThread()
                || transaction == null
                || writeIntent == null
                || !writeIntent.prepared()
                || !writeIntent.consumed()
                || transaction != pendingActionCommit
                || !pendingJavaFallbackAction
                || pendingRustPlayerActionMutationActive
                || !transaction.supportsJavaFallbackBreak()
                || transaction.sessionGeneration() != boundGeneration
                || boundPlayer == null
                || !transaction.playerUuid().equals(boundPlayer.getUuid())
                || server.getPlayerManager().getPlayer(boundPlayer.getUuid()) != boundPlayer
                || !isExactPlayerActionWorld(candidateWorld, transaction)
                || position == null
                || !transaction.position().equals(position)
                || !"minecraft:gold_block".equals(observedTargetBlockId)
                || nextState == null
                || !nextState.isAir()
                || Block.STATE_IDS.getRawId(nextState) != 0) {
            return;
        }
        BlockState liveState = candidateWorld.getBlockState(position);
        if (!liveState.isAir() || Block.STATE_IDS.getRawId(liveState) != 0) {
            throw new IllegalStateException(
                    "M3 Java-fallback crash probe did not reach its exact successful Air setter");
        }
        injectedJavaFallbackAfterWriteCrash = true;
        long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
        System.out.printf(
                "RS_FABRIC_M3_JAVA_FALLBACK_AFTER_WRITE_CRASH_HALT exit=89 "
                        + "tick_sequence=%d operation_sequence=%d world_id=%s epoch=%s "
                        + "generation=%d dimension=%s position=%d,%d,%d "
                        + "before=minecraft:gold_block before_state_id=%d after=minecraft:air "
                        + "after_state_id=0 setter_return=true region_file_force=false "
                        + "durable_receipt=false packet_gate_released=false%n",
                tickSequence,
                transaction.operationSequence(),
                transaction.worldId(),
                transaction.epoch(),
                boundGeneration,
                transaction.dimension(),
                position.getX(),
                position.getY(),
                position.getZ(),
                observedTargetStateId);
        System.out.flush();
        System.err.flush();
        Runtime.getRuntime().halt(89);
    }

    static boolean hasConsumedDurablePlayerActionWrite(
            MinecraftServer server, M3PlayerActionTransaction transaction) {
        M3PlayerActionBlockWriteIntent writeIntent = pendingActionBlockWriteIntent;
        return Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)
                && server != null
                && server == boundServer
                && transaction != null
                && transaction == pendingActionWriteIntent
                && writeIntent != null
                && writeIntent.prepared()
                && writeIntent.consumed();
    }

    public static boolean pendingRustWorldMutation(MinecraftServer server) {
        return server != null && server == boundServer && pendingRustPlayerActionMutationActive;
    }

    static long pendingRustWorldMutationOperationSequence(MinecraftServer server) {
        M3PlayerActionTransaction transaction = pendingActionCommit;
        return pendingRustWorldMutation(server) && transaction != null
                ? transaction.operationSequence()
                : 0;
    }

    static boolean isOutsidePendingRustMutationCell(
            MinecraftServer server, String dimension, BlockPos position) {
        M3PlayerActionTransaction transaction = pendingActionCommit;
        return pendingRustWorldMutation(server)
                && transaction != null
                && (!transaction.dimension().equals(dimension) || !transaction.position().equals(position));
    }

    public static void enterPlayerBlockBreak(World candidateWorld) {
        if (!(candidateWorld instanceof ServerWorld serverWorld)
                || !serverWorld.getServer().isOnThread()) {
            throw new IllegalStateException(
                    "player block-break execution must run on its exact Minecraft server thread");
        }
        MinecraftServer server = serverWorld.getServer();
        PlayerBlockBreakScope previous = PLAYER_BLOCK_BREAK_SCOPE.get();
        if (previous != null && previous.server() != server) {
            throw new IllegalStateException("nested player block breaks crossed Minecraft servers");
        }
        PLAYER_BLOCK_BREAK_SCOPE.set(
                new PlayerBlockBreakScope(server, previous == null ? 1 : previous.depth() + 1));
    }

    public static void exitPlayerBlockBreak(World candidateWorld) {
        if (!(candidateWorld instanceof ServerWorld serverWorld)
                || !serverWorld.getServer().isOnThread()) {
            throw new IllegalStateException(
                    "player block-break execution must exit on its exact Minecraft server thread");
        }
        MinecraftServer server = serverWorld.getServer();
        PlayerBlockBreakScope current = PLAYER_BLOCK_BREAK_SCOPE.get();
        if (current == null || current.server() != server || current.depth() < 1) {
            throw new IllegalStateException("player block-break scope is unbalanced");
        }
        if (current.depth() == 1) {
            PLAYER_BLOCK_BREAK_SCOPE.remove();
        } else {
            PLAYER_BLOCK_BREAK_SCOPE.set(new PlayerBlockBreakScope(server, current.depth() - 1));
        }
    }

    static boolean isInPlayerBlockBreak(MinecraftServer server) {
        PlayerBlockBreakScope scope = PLAYER_BLOCK_BREAK_SCOPE.get();
        return server != null && scope != null && scope.server() == server && scope.depth() > 0;
    }

    /** Called after Fabric publishes a listener for a break phase that can run on a successful break. */
    public static void notePlayerBlockBreakCallbackRegistration(Object event) {
        String eventName = playerBlockBreakCallbackEventName(event);
        if (eventName == null || playerBlockBreakCallbackInterest) {
            return;
        }
        playerBlockBreakCallbackInterest = true;
        MinecraftServer server = boundServer;
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_REGISTERED event=%s "
                        + "pending_player_action_start=%s pending_rust_mutation=%s "
                        + "player_break_scope=%s%n",
                eventName,
                pendingActionStart != null,
                pendingRustWorldMutation(server),
                isInPlayerBlockBreak(server));
    }

    static String playerBlockBreakCallbackEventName(Object event) {
        return event == PlayerBlockBreakEvents.BEFORE
                ? "BEFORE"
                : event == PlayerBlockBreakEvents.AFTER
                        ? "AFTER"
                        : null;
    }

    public static boolean hasPlayerBlockBreakCallbackInterest() {
        return playerBlockBreakCallbackInterest;
    }

    static boolean repeatProfileForbidsBlockBreakCallbackRegistration(
            boolean repeatAction, Object event) {
        return repeatAction
                && (event == PlayerBlockBreakEvents.BEFORE
                        || event == PlayerBlockBreakEvents.AFTER);
    }

    static String repeatBlockedBlockBreakCallbackName(Object event) {
        return event == PlayerBlockBreakEvents.BEFORE
                ? "BEFORE"
                : event == PlayerBlockBreakEvents.AFTER
                        ? "AFTER"
                        : event == PlayerBlockBreakEvents.CANCELED ? "CANCELED" : "UNRELATED";
    }

    /**
     * Refuses publication explicitly at the named ArrayBackedEvent registration HEAD. This is a
     * fail-closed exception, not a successful registration and not a Mixin cancellation.
     */
    public static void rejectRepeatBreakBlockBreakCallbackRegistrationIfNeeded(
            Object event, Identifier phaseIdentifier, Object listener) {
        if (!FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched()) {
            return;
        }
        if (event == PlayerBlockBreakEvents.CANCELED) {
            if (!Event.DEFAULT_PHASE.equals(phaseIdentifier)) {
                FrontendMixinConfigPlugin.markRepeatBreakCallbackRegistrationRefused();
                System.out.printf(
                        "RS_FABRIC_M3_REPEAT_PLAYER_BREAK_CALLBACK_REGISTRATION_REJECTED "
                                + "scope=repeat-air-startup-window event=CANCELED phase=%s "
                                + "reason=non-default-phase%n",
                        phaseIdentifier);
                throw new IllegalStateException(
                        "M3 repeat Air profile rejected non-default-phase CANCELED "
                                + "player-break callback registration: phase=" + phaseIdentifier);
            }
            boolean accepted = FrontendMixinConfigPlugin.claimRepeatBreakCanceledRegistration();
            if (accepted) {
                System.out.printf(
                        "RS_FABRIC_M3_REPEAT_PLAYER_BREAK_CANCELED_REGISTRATION "
                                + "scope=repeat-air-startup-window phase=%s stock_canceled=true%n",
                        phaseIdentifier);
                return;
            }
            System.out.printf(
                    "RS_FABRIC_M3_REPEAT_PLAYER_BREAK_CALLBACK_REGISTRATION_REJECTED "
                            + "scope=repeat-air-startup-window event=CANCELED phase=%s%n",
                    phaseIdentifier);
            throw new IllegalStateException(
                    "M3 repeat Air profile rejected an unexpected or late CANCELED "
                            + "player-break callback registration before publication: phase="
                            + phaseIdentifier);
        }
        if (event == PlayerBlockBreakEvents.AFTER
                && listener == FABRIC_BLOCK_BREAK_LISTENER
                && Event.DEFAULT_PHASE.equals(phaseIdentifier)
                && FrontendMixinConfigPlugin.claimRepeatBreakFabricAfterRegistration()) {
            System.out.println("RS_FABRIC_M3_REPEAT_PLAYER_BREAK_FABRIC_AFTER_REGISTRATION phase=fabric:default");
            return;
        }
        if (!repeatProfileForbidsBlockBreakCallbackRegistration(true, event)) {
            return;
        }
        FrontendMixinConfigPlugin.markRepeatBreakCallbackRegistrationRefused();
        System.out.printf(
                "RS_FABRIC_M3_REPEAT_PLAYER_BREAK_CALLBACK_REGISTRATION_REJECTED "
                        + "scope=repeat-air-startup-latched event=%s phase=%s%n",
                repeatBlockedBlockBreakCallbackName(event),
                phaseIdentifier);
        throw new IllegalStateException(
                "M3 repeat Air profile rejected player-break callback registration before publication: "
                        + repeatBlockedBlockBreakCallbackName(event) + " phase=" + phaseIdentifier);
    }

    static boolean repeatBreakActionAdmissionAllowed(boolean abort) {
        return abort || FrontendMixinConfigPlugin.repeatBreakRegistrationsReady();
    }

    static boolean allowsPlayerBreakCallbackFallbackReplan(
            boolean repeatAction, boolean transactionCanReplan) {
        return !repeatAction && transactionCanReplan;
    }

    static boolean repeatAbortSkipsWorldTargetChecks(boolean repeatAction, boolean abort) {
        return repeatAction && abort;
    }

    static boolean repeatAbortWithoutPermitRequiresActiveOperation(
            boolean repeatBreak,
            boolean pendingStart,
            boolean pendingCommit,
            boolean activeStarted,
            boolean activePosition) {
        return repeatBreak
                && (pendingStart || pendingCommit || activeStarted || activePosition);
    }

    static M3PlayerActionTransaction.JavaFallbackReason pendingJavaFallbackReason() {
        return pendingJavaFallbackReason;
    }

    private static final java.util.concurrent.atomic.AtomicBoolean OFF_THREAD_REJECTION_QUEUED =
            new java.util.concurrent.atomic.AtomicBoolean();

    private static void recordRefusedStop(MinecraftServer server, String reason) {
        try {
            invoke(RECORD_REFUSED_STOP, server, "M3 world write refused after a fail-closed stop: " + reason);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            System.err.printf(
                    "RS_FABRIC_M3_REFUSED_STOP_RECORD_FAILURE reason=%s mailbox_failure=%s%n",
                    reason.replace(' ', '_'),
                    error.getClass().getName());
        }
    }

    static void rejectPlayerActionWriteIntent(MinecraftServer server, String reason) {
        if (server != null && !server.isOnThread()) {
            // Refusals can arrive from worldgen threads. Every side effect (intent invalidation, the
            // durable packet gate and its JNI session failure, the stop) belongs to the server thread.
            // Coalesce: one queued rejection is enough, because the first one stops the server.
            // Record the refusal now, on this thread, so the stop completion carries it even when the queued
            // stop never drains (a refusal during shutdown). The volatile write is thread-safe.
            recordRefusedStop(server, reason);
            if (server.isStopped()) {
                // A stopped server runs execute() inline on this thread. Hopping would re-enter this branch
                // without end (StackOverflowError). The refusal is already recorded, and no server thread is left
                // to run side effects, so the refusal fails closed here. One line says it happened.
                System.err.printf(
                        "RS_FABRIC_M3_REFUSED_ON_STOPPED_SERVER reason=%s%n", reason.replace(' ', '_'));
                return;
            }
            if (OFF_THREAD_REJECTION_QUEUED.compareAndSet(false, true)) {
                server.execute(() -> {
                    OFF_THREAD_REJECTION_QUEUED.set(false);
                    rejectPlayerActionWriteIntent(server, reason);
                });
            }
            return;
        }
        M3PlayerActionBlockWriteIntent writeIntent = pendingActionBlockWriteIntent;
        if (writeIntent != null) {
            writeIntent.invalidate();
        }
        failPendingDurableOutboundGate(reason);
        if (server == null) {
            return;
        }
        Runnable reject = () -> {
            if (!server.isOnThread()) {
                return;
            }
            long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
            if (tickSequence > 0) {
                M3WorldTimeSaveFence.reject(server, tickSequence, reason);
            }
            // Record the refusal on the stop itself, so the runtime fails even when no player session is bound.
            recordRefusedStop(server, reason);
            server.stop(false);
        };
        reject.run();
    }

    private static String boundedFailureDetail(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.isEmpty()) {
            return "unavailable";
        }
        StringBuilder detail = new StringBuilder(Math.min(message.length(), 240));
        for (int index = 0; index < message.length() && detail.length() < 240; index++) {
            char character = message.charAt(index);
            detail.append(Character.isISOControl(character) ? ' ' : character);
        }
        return detail.toString();
    }

    private static void beginSaveTimingProbeContext(
            MinecraftServer server, long tickSequence, long operationSequence) {
        try {
            if (M3SaveTimingProbeContext.begin(server, tickSequence, operationSequence)) {
                M3SaveTimingProbeContext.runTelemetrySafely(() -> System.err.printf(
                        "RS_FABRIC_M3_SAVE_TIMING_ACTION_CONTEXT_STARTED action_tick_sequence=%d "
                                + "action_operation_sequence=%d%n",
                        tickSequence,
                        operationSequence));
            }
        } catch (RuntimeException error) {
            M3SaveTimingProbeContext.clearQuietly(server);
            logSaveTimingProbeUnavailable("begin", error);
        }
    }

    private static void completeSaveTimingProbeContext(
            MinecraftServer server, long tickSequence, long operationSequence) {
        try {
            if (M3SaveTimingProbeContext.complete(server, tickSequence, operationSequence)) {
                M3SaveTimingProbeContext.runTelemetrySafely(() -> System.err.printf(
                        "RS_FABRIC_M3_SAVE_TIMING_ACTION_CONTEXT_COMPLETED action_tick_sequence=%d "
                                + "action_operation_sequence=%d durable_receipt=true%n",
                        tickSequence,
                        operationSequence));
            }
        } catch (RuntimeException error) {
            M3SaveTimingProbeContext.clearQuietly(server);
            logSaveTimingProbeUnavailable("complete", error);
        }
    }

    private static void logSaveTimingProbeUnavailable(String phase, RuntimeException error) {
        M3SaveTimingProbeContext.runTelemetrySafely(() -> System.err.printf(
                    "RS_FABRIC_M3_SAVE_TIMING_CONTEXT_UNAVAILABLE phase=%s reason=%s%n",
                    phase,
                    error.getClass().getSimpleName()));
    }

    private static void failPendingDurableOutboundGate(String reason) {
        M3SaveTimingProbeContext.clearQuietly(boundServer);
        M3PlayerActionTransaction transaction = pendingDurableOutboundTransaction;
        M3WorldCommitPersistentState.Snapshot candidate = pendingDurableOutboundCandidate;
        long tickSequence = candidate == null ? 0 : candidate.sequence();
        pendingDurableOutboundTransaction = null;
        pendingDurableOutboundCandidate = null;
        long generation = transaction != null ? transaction.sessionGeneration() : boundGeneration;
        boolean gatePending = transaction != null || candidate != null;
        if (!gatePending && generation <= 0) {
            return;
        }
        // A refusal after a durable receipt has no pending gate, but the session must still fail: otherwise the
        // runtime sees a clean stop and exits 0 while the world saves were fenced.
        try {
            if (generation > 0) {
                invoke(
                        FAIL_SESSION,
                        generation,
                        gatePending
                                ? "durable player-action outbound gate rejected: " + reason
                                : "M3 world write refused: " + reason);
            } else {
                throw new IllegalStateException("pending durable packet gate has no session generation");
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_FAILURE generation=%d tick_sequence=%d "
                            + "reason=%s mailbox_failure=%s%n",
                    generation,
                    tickSequence,
                    reason.replace(' ', '_'),
                    error.getClass().getName());
        }
    }

    /** Releases queued packets only after Rust accepts the exact persisted player-action receipt. */
    static void releaseDurablePlayerActionOutbound(
            MinecraftServer server, M3WorldCommitPersistentState.Snapshot receipt) {
        M3PlayerActionTransaction transaction = pendingDurableOutboundTransaction;
        M3WorldCommitPersistentState.Snapshot candidate = pendingDurableOutboundCandidate;
        if (transaction == null && candidate == null) {
            return;
        }
        long tickSequence = candidate == null ? 0 : candidate.sequence();
        if (transaction == null
                || candidate == null
                || receipt == null
                || server == null
                || !server.isOnThread()
                || server != boundServer
                || boundGeneration != transaction.sessionGeneration()
                || transaction.sessionGeneration() != boundGeneration
                || !durablePlayerActionSnapshotMatches(candidate, transaction, tickSequence)
                || !receipt.equals(candidate)) {
            String reason = "durable-receipt-does-not-match-pending-player-action-gate";
            failPendingDurableOutboundGate(reason);
            if (server != null && server.isOnThread()) {
                if (tickSequence > 0) {
                    M3WorldTimeSaveFence.reject(server, tickSequence, reason);
                } else {
                    M3WorldTimeSaveFence.reject(server, reason);
                }
                server.stop(false);
            }
            throw new IllegalStateException("M3 durable receipt does not match the pending player-action packet gate");
        }
        try {
            if (!Boolean.TRUE.equals(invoke(
                    RELEASE_DURABLE_OUTBOUND_GATE, transaction.sessionGeneration(), tickSequence))) {
                throw new IllegalStateException("Rust player-session mailbox rejected the exact durable receipt");
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            failPendingDurableOutboundGate("durable-receipt-release-failed");
            M3WorldTimeSaveFence.reject(server, tickSequence, "durable-player-action-packet-release-failed");
            server.stop(false);
            throw new IllegalStateException("M3 durable player-action packets could not be released", error);
        }
        completeSaveTimingProbeContext(server, tickSequence, transaction.operationSequence());
        M3EvidenceLog.printLine(
                "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_RELEASED tick_sequence=%d "
                        + "operation_sequence=%d generation=%d position=%d,%d,%d durable_receipt=true",
                tickSequence,
                transaction.operationSequence(),
                transaction.sessionGeneration(),
                transaction.x(),
                transaction.y(),
                transaction.z());
        M3EvidenceLog.printLine(
                "RS_FABRIC_M3_PLAYER_ACTION_PACKET_DURABILITY_GATE_IDENTITY tick_sequence=%d world_id=%s "
                        + "operation_sequence=%d generation=%d position=%d,%d,%d durable_receipt=true",
                tickSequence,
                receipt.worldId(),
                transaction.operationSequence(),
                transaction.sessionGeneration(),
                transaction.x(),
                transaction.y(),
                transaction.z());
        pendingDurableOutboundTransaction = null;
        pendingDurableOutboundCandidate = null;
        if (closeRequestedDuringDurableCommitIo) {
            closeRequestedDuringDurableCommitIo = false;
            Throwable cleanupFailure = close(server, "Rust transport closed after durable commit", false);
            if (cleanupFailure != null) {
                M3WorldTimeSaveFence.reject(server, tickSequence, "deferred-player-close-after-durable-commit-failed");
                server.stop(false);
            } else {
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_CLOSE_COMPLETED_AFTER_DURABLE_COMMIT sequence=%d "
                                + "operation_sequence=%d generation=%d durable_receipt=true%n",
                        tickSequence,
                        transaction.operationSequence(),
                        transaction.sessionGeneration());
            }
        }
    }

    static void rejectPendingDurablePlayerActionOutboundWithoutReceipt(MinecraftServer server, String reason) {
        if (pendingDurableOutboundTransaction == null && pendingDurableOutboundCandidate == null) {
            return;
        }
        M3WorldCommitPersistentState.Snapshot candidate = pendingDurableOutboundCandidate;
        long tickSequence = candidate == null ? 0 : candidate.sequence();
        failPendingDurableOutboundGate(reason);
        if (server != null && server.isOnThread()) {
            if (tickSequence > 0) {
                M3WorldTimeSaveFence.reject(server, tickSequence, reason);
            } else {
                M3WorldTimeSaveFence.reject(server, reason);
            }
            server.stop(false);
        }
        throw new IllegalStateException("M3 player-action packet gate has no exact durable receipt: " + reason);
    }

    static boolean shouldAcknowledgeAbortConsumption(
            boolean transactionProbe, boolean transactionPresent) {
        return transactionProbe && transactionPresent;
    }

    static boolean isMatchingPlayerActionOperation(
            M3PlayerActionTransaction expected, M3PlayerActionTransaction actual) {
        return expected != null && expected.sameOperation(actual);
    }

    static boolean shouldResetCompletedPlayerActionPacketsForNextGeneration(
            boolean distinctSessionAction,
            long previousGeneration,
            long generation,
            int startPackets,
            int stopPackets,
            boolean committed,
            boolean pendingAction) {
        return distinctSessionAction
                && previousGeneration > 0
                && generation == previousGeneration + 1
                && startPackets == 1
                && stopPackets == 1
                && committed
                && !pendingAction;
    }

    static boolean isSafeAirTargetStartForAbortOnly(
            boolean transactionProbe,
            boolean start,
            boolean airTarget,
            int stateId,
            boolean exactGlassToAirStart,
            boolean eligibleRustMutation,
            boolean rustWorldAuthorityAvailable) {
        return transactionProbe
                && start
                && airTarget
                && stateId == 0
                && exactGlassToAirStart
                && eligibleRustMutation
                && rustWorldAuthorityAvailable;
    }

    static boolean shouldRejectPlayerActionViewTarget(
            boolean lookedAtDifferentTarget, boolean exactAbortOnlyAirStart) {
        return lookedAtDifferentTarget && !exactAbortOnlyAirStart;
    }

    private static boolean durablePlayerActionSnapshotMatches(
            M3WorldCommitPersistentState.Snapshot snapshot,
            M3PlayerActionTransaction transaction,
            long tickSequence) {
        boolean exactGlassBaseline = snapshot != null
                && transaction != null
                && snapshot.beforeBlockId().equals(transaction.expectedBlock());
        boolean exactJavaFallbackBaseline = snapshot != null
                && transaction != null
                && transaction.matchesJavaFallbackBaseline(
                        snapshot.beforeBlockId(), snapshot.beforeBlockStateId(), pendingJavaFallbackReason);
        boolean exactExpectedBaseline = pendingJavaFallbackAction
                ? exactJavaFallbackBaseline
                : exactGlassBaseline;
        return snapshot != null
                && transaction != null
                && tickSequence > 0
                && snapshot.sequence() == tickSequence
                && snapshot.worldId().equals(transaction.worldId())
                && snapshot.epoch().equals(transaction.epoch())
                && snapshot.dimension().equals(transaction.dimension())
                && snapshot.x() == transaction.x()
                && snapshot.y() == transaction.y()
                && snapshot.z() == transaction.z()
                && exactExpectedBaseline
                && snapshot.afterBlockId().equals(transaction.resultBlock())
                && snapshot.afterBlockStateId() == rustPlayerActionResultStateId(transaction.resultBlock());
    }

    private static void validatePlayerActionTransaction(
            M3PlayerActionTransaction transaction, boolean start, boolean stop, boolean abort) {
        if (start) {
            if (!"start".equals(transaction.phase()) || pendingActionStart != null || pendingActionCommit != null) {
                throw new IllegalStateException("M3 Rust START permit is duplicate or out of order");
            }
            return;
        }
        M3PlayerActionTransaction pending = pendingActionStart;
        if (pending == null
                || pendingActionDeadlineNanos == 0
                || System.nanoTime() >= pendingActionDeadlineNanos
                || !isMatchingPlayerActionOperation(pending, transaction)) {
            throw new IllegalStateException(
                    "M3 Rust player-action completion is stale or changes its admitted identity");
        }
        if (stop && !"stop".equals(transaction.phase())) {
            throw new IllegalStateException("M3 Rust STOP packet has no STOP permit");
        }
        if (abort && !"abort".equals(transaction.phase())) {
            throw new IllegalStateException("M3 Rust ABORT packet has no ABORT permit");
        }
        if (stop) {
            pendingActionDeadlineNanos = transaction.worldReceiptDeadlineNanos(System.nanoTime());
        }
    }

    private static boolean isEligibleRustPlayerActionMutation(
            ServerPlayerEntity player, M3PlayerActionTransaction transaction) {
        boolean resultIsSupported = transaction != null
                && ("minecraft:air".equals(transaction.resultBlock())
                        || ("minecraft:gold_block".equals(transaction.resultBlock())
                                && Boolean.getBoolean("rsfabric.m3.playerFabricModMutationProbe")));
        return Boolean.getBoolean(RUST_PLAYER_ACTION_MUTATION_PROPERTY)
                && Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)
                && FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled()
                && player != null
                && resultIsSupported
                && player.getMainHandStack().isEmpty()
                && player.getOffHandStack().isEmpty()
                && player.interactionManager.getGameMode() == GameMode.SURVIVAL;
    }

    private static boolean isEligibleJavaFallbackPlayerAction(
            ServerPlayerEntity player, M3PlayerActionTransaction transaction) {
        boolean emptyHand = player != null
                && player.getMainHandStack().isEmpty()
                && player.getOffHandStack().isEmpty();
        boolean sameCellFallbackTool = player != null
                && isEligibleSameCellJavaFallbackTool(
                        Boolean.getBoolean(PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE_PROPERTY),
                        player.getInventory().selectedSlot,
                        Registries.ITEM.getId(player.getMainHandStack().getItem()).toString(),
                        player.getMainHandStack().getCount(),
                        player.getOffHandStack().isEmpty());
        return Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)
                && FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled()
                && player != null
                && transaction != null
                && transaction.supportsJavaFallbackBreak()
                && (emptyHand || sameCellFallbackTool)
                && player.interactionManager.getGameMode() == GameMode.SURVIVAL;
    }

    static boolean isEligibleSameCellJavaFallbackTool(
            boolean probeEnabled, int selectedSlot, String itemId, int count, boolean offHandEmpty) {
        return probeEnabled
                && selectedSlot == 0
                && "minecraft:diamond_pickaxe".equals(itemId)
                && count == 1
                && offHandEmpty;
    }

    private static boolean observeRustPlayerActionStart(
            MinecraftServer server, ServerPlayerEntity player, M3PlayerActionTransaction transaction) {
        long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
        if (tickSequence <= 0) {
            throw new IllegalStateException("M3 Rust block baseline has no active staged tick permit");
        }
        try {
            return Boolean.TRUE.equals(invoke(
                    OBSERVE_RUST_PLAYER_ACTION_START,
                    server,
                    tickSequence,
                    transaction.worldId().toString(),
                    transaction.epoch().toString(),
                    transaction.operationSequence(),
                    transaction.idempotencyKey().toString(),
                    transaction.sessionGeneration(),
                    transaction.playerUuid().toString(),
                    transaction.dimension(),
                    transaction.x(),
                    transaction.y(),
                    transaction.z(),
                    transaction.startPacketSequence(),
                    transaction.resultBlock(),
                    observedTargetBlockId,
                    observedTargetStateId));
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("M3 Rust block baseline could not reach the native authority", error);
        }
    }

    private static void cancelRustPlayerActionStart(
            MinecraftServer server, M3PlayerActionTransaction transaction) {
        long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
        if (tickSequence <= 0) {
            throw new IllegalStateException("M3 Rust block baseline cancellation has no active tick permit");
        }
        try {
            if (!Boolean.TRUE.equals(invoke(
                    CANCEL_RUST_PLAYER_ACTION_START,
                    server,
                    tickSequence,
                    transaction.operationSequence(),
                    transaction.idempotencyKey().toString(),
                    transaction.sessionGeneration(),
                    transaction.playerUuid().toString(),
                    transaction.x(),
                    transaction.y(),
                    transaction.z(),
                    transaction.startPacketSequence()))) {
                throw new IllegalStateException("Rust rejected the exact uncommitted START cancellation");
            }
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("M3 Rust block baseline cancellation could not reach native authority", error);
        }
    }

    private static void cancelUncommittedPlayerActionOnClose(MinecraftServer server, long generation) {
        M3PlayerActionTransaction start = pendingActionStart;
        if (start == null || start.sessionGeneration() != generation) {
            return;
        }
        if (actionReceiptPendingServer != server || pendingActionCommit != null
                || pendingRustPlayerActionMutationActive || pendingActionWriteIntent != null
                || pendingDurableOutboundTransaction != null || pendingDurableOutboundCandidate != null) {
            throw new IllegalStateException("M3 player close found an inconsistent uncommitted START");
        }
        if (pendingRustPlayerActionMutationBaseline) {
            cancelRustPlayerActionStart(server, start);
            pendingRustPlayerActionMutationBaseline = false;
        }
        // The closing generation has no write to acknowledge. Release its carried save fence so
        // the normal post-ACK replay can remove the old Vanilla player and persist player data.
        actionReceiptPendingServer = null;
        System.out.printf(
                "RS_FABRIC_M3_UNCOMMITTED_PLAYER_ACTION_CANCELED_ON_CLOSE generation=%d "
                        + "operation_sequence=%d idempotency_key=%s%n",
                generation, start.operationSequence(), start.idempotencyKey());
    }

    private static long beginRustPlayerActionWorldCommit(
            MinecraftServer server, ServerPlayerEntity player, M3PlayerActionTransaction transaction) {
        long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
        if (tickSequence <= 0) {
            throw new IllegalStateException("M3 Rust player-action mutation has no active staged tick permit");
        }
        if (!M3WorldTimeSaveFence.begin(server, tickSequence)) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-save-fence-unavailable");
            throw new IllegalStateException("M3 Rust player-action mutation has no active tick save fence");
        }
        try {
            Object revision = invoke(
                    BEGIN_PLAYER_ACTION_WORLD_COMMIT,
                    server,
                    tickSequence,
                    transaction.operationSequence(),
                    transaction.idempotencyKey().toString(),
                    transaction.sessionGeneration(),
                    player.getUuid().toString(),
                    transaction.x(),
                    transaction.y(),
                    transaction.z(),
                    transaction.startPacketSequence(),
                    transaction.packetSequence());
            return requireM3PlayerActionWorldCommitRevision(revision);
        } catch (IllegalStateException error) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-commit-dispatch-rejected");
            throw error;
        } catch (ReflectiveOperationException error) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-commit-bridge-failed");
            throw new IllegalStateException("M3 player-action commit could not reach Rust", error);
        }
    }

    private static long beginRustPlayerActionWorldMutation(
            MinecraftServer server, ServerPlayerEntity player, M3PlayerActionTransaction transaction) {
        long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
        if (tickSequence <= 0) {
            throw new IllegalStateException("M3 Rust player-action mutation has no active staged tick permit");
        }
        if (!M3WorldTimeSaveFence.begin(server, tickSequence)) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-save-fence-unavailable");
            throw new IllegalStateException("M3 Rust player-action mutation has no active tick save fence");
        }
        try {
            Object revision = invoke(
                    BEGIN_RUST_PLAYER_ACTION_WORLD_MUTATION,
                    server,
                    tickSequence,
                    transaction.operationSequence(),
                    transaction.idempotencyKey().toString(),
                    transaction.sessionGeneration(),
                    player.getUuid().toString(),
                    transaction.x(),
                    transaction.y(),
                    transaction.z(),
                    transaction.startPacketSequence(),
                    transaction.packetSequence(),
                    observedTargetBlockId,
                    observedTargetStateId,
                    rustPlayerActionResultStateId(transaction.resultBlock()),
                    player.getMainHandStack().isEmpty(),
                    player.getOffHandStack().isEmpty(),
                    player.interactionManager.getGameMode() == GameMode.SURVIVAL);
            return requireM3PlayerActionWorldCommitRevision(revision);
        } catch (IllegalStateException error) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-mutation-dispatch-rejected");
            throw error;
        } catch (ReflectiveOperationException error) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-mutation-bridge-failed");
            throw new IllegalStateException("M3 player-action mutation could not reach Rust", error);
        }
    }

    private static long beginRustPlayerBlockPlacementWorldMutation(
            MinecraftServer server, ServerPlayerEntity player, M3PlayerActionTransaction transaction) {
        long tickSequence = M3TickTransactionApplier.activeTickSequence(server);
        if (tickSequence <= 0) {
            throw new IllegalStateException("M3 Rust placement has no active staged tick permit");
        }
        if (!M3WorldTimeSaveFence.begin(server, tickSequence)) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-placement-save-fence-unavailable");
            throw new IllegalStateException("M3 Rust placement has no active tick save fence");
        }
        ItemStack mainHand = player.getMainHandStack();
        ItemStack offHand = player.getOffHandStack();
        String mainHandItemId = mainHand.isEmpty()
                ? "minecraft:air"
                : Registries.ITEM.getId(mainHand.getItem()).toString();
        String offHandItemId = offHand.isEmpty()
                ? "minecraft:air"
                : Registries.ITEM.getId(offHand.getItem()).toString();
        try {
            Object revision = invoke(
                    BEGIN_RUST_PLAYER_BLOCK_PLACEMENT_WORLD_MUTATION,
                    server,
                    tickSequence,
                    transaction.operationSequence(),
                    transaction.idempotencyKey().toString(),
                    transaction.sessionGeneration(),
                    player.getUuid().toString(),
                    transaction.x(),
                    transaction.y(),
                    transaction.z(),
                    transaction.packetSequence(),
                    observedTargetBlockId,
                    observedTargetStateId,
                    mainHandItemId,
                    mainHand.getCount(),
                    offHandItemId,
                    offHand.getCount(),
                    rustPlayerActionResultStateId(transaction.resultBlock()),
                    player.interactionManager.getGameMode() == GameMode.SURVIVAL);
            return requireM3PlayerActionWorldCommitRevision(revision);
        } catch (IllegalStateException error) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-placement-mutation-dispatch-rejected");
            throw error;
        } catch (ReflectiveOperationException error) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-placement-mutation-bridge-failed");
            throw new IllegalStateException("M3 Rust placement mutation could not reach native authority", error);
        }
    }

    private static int rustPlayerActionResultStateId(String resultBlockId) {
        return switch (resultBlockId) {
            case "minecraft:air" -> 0;
            case "minecraft:gold_block" -> Block.STATE_IDS.getRawId(Blocks.GOLD_BLOCK.getDefaultState());
            case "minecraft:stone" -> Block.STATE_IDS.getRawId(Blocks.STONE.getDefaultState());
            default -> throw new IllegalArgumentException(
                    "M3 Rust player-action result block is outside the exact allowlist: " + resultBlockId);
        };
    }

    static long requireM3PlayerActionWorldCommitRevision(Object result) {
        if (!(result instanceof Long revision) || revision < 0) {
            throw new IllegalStateException("Rust rejected the exact M3 player-action commit dispatch");
        }
        return revision;
    }

    /** Called only after vanilla's server tick body has processed the packet and world interaction. */
    public static void afterServerTick(MinecraftServer server, long tickSequence) {
        if (javaOwnedRepeatActions) {
            return;
        }
        M3PlayerActionTransaction sessionTransaction = pendingActionCommit != null
                ? pendingActionCommit
                : pendingActionStart;
        if (server != null
                && server.isOnThread()
                && sessionTransaction != null
                && BOUND_SESSIONS.containsKey(sessionTransaction.sessionGeneration())) {
            activateBoundSession(server, sessionTransaction.sessionGeneration());
        }
        M3PlayerInventoryCallbackAdmission.Failure callbackFailure =
                INVENTORY_CALLBACK_ADMISSION.failureFor(server);
        if (server != null && callbackFailure != null) {
            if (!server.isOnThread()) {
                throw new IllegalStateException("M3 inventory callback failure must be rejected on the server thread");
            }
            invalidateInventoryCallbackReceipt(server, callbackFailure.reason(), tickSequence, false);
            if (tickSequence > 0) {
                M3WorldTimeSaveFence.reject(
                        server, tickSequence, "player-inventory-callback-failed-before-world-snapshot");
            } else {
                M3WorldTimeSaveFence.reject(server, "player-inventory-callback-failed-before-world-snapshot");
            }
            server.stop(false);
            return;
        }
        boolean crossTargetProbe = Boolean.getBoolean(PLAYER_ACTION_CROSS_TARGET_PROBE_PROPERTY);
        boolean operationScopedAction = crossTargetProbe || FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched();
        boolean placementProbe = Boolean.getBoolean(PLAYER_BLOCK_PLACEMENT_PROPERTY);
        M3PlayerActionTransaction pendingTransaction = pendingActionCommit;
        boolean javaFallbackAction = pendingJavaFallbackAction;
        boolean placement = placementProbe
                && pendingTransaction != null
                && "place".equals(pendingTransaction.phase());
        if ((!Boolean.getBoolean("rsfabric.m3.playerInteractionProbe") && !placementProbe)
                || (interactionWorldChangeObserved && !operationScopedAction)) {
            return;
        }
        if (server == null || !server.isOnThread() || tickSequence <= 0) {
            throw new IllegalStateException("M3 player-interaction verification must run on the server thread");
        }
        ServerPlayerEntity player = boundPlayer;
        BlockPos target = placement
                ? pendingTransaction.position()
                : operationScopedAction
                        ? activeCrossTargetActionPosition
                        : M3TickTransactionApplier.interactionPosition();
        if (player == null || target == null) {
            return;
        }
        if (!placement && operationScopedAction
                && (!activeCrossTargetActionStarted || !activeCrossTargetActionStopped)) {
            return;
        }
        if (Boolean.getBoolean(PLAYER_ACTION_TRANSACTION_PROPERTY)
                && (pendingActionStart != null || pendingActionCommit != null)
                && System.nanoTime() >= pendingActionDeadlineNanos) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-transaction-deadline-expired");
            server.stop(false);
            return;
        }
        if (!placement && (observedStartDestroyPackets == 0 || observedStopDestroyPackets == 0)) {
            return;
        }
        ServerWorld actionWorld = player.getWorld() instanceof ServerWorld world ? world : null;
        String dimension = M3WorldDimension.id(actionWorld);
        if (actionWorld == null
                || !M3WorldDimension.isSupported(dimension)
                || (pendingTransaction != null && !M3WorldDimension.matches(actionWorld, pendingTransaction.dimension()))
                || player.networkHandler == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-authority-changed");
            server.stop(false);
            return;
        }
        var state = actionWorld.getBlockState(target);
        if (placement) {
            List<ItemStack> baseline = pendingInventoryCallbackBaseline;
            if (!state.isOf(Blocks.STONE)
                    || Block.STATE_IDS.getRawId(state) != rustPlayerActionResultStateId("minecraft:stone")
                    || pendingInventoryCallbackTransaction == null
                    || !pendingInventoryCallbackTransaction.sameOperation(pendingTransaction)
                    || !inventoryMatchesSingleStonePlacementTransition(player.getInventory(), baseline)
                    || pendingInventoryCallbackReceipt != null) {
                M3WorldTimeSaveFence.reject(server, tickSequence, "player-block-placement-world-or-inventory-result-mismatch");
                server.stop(false);
                return;
            }
            pendingInventoryCallbackReceipt = M3PlayerInventoryCallbackReceipt.singleStonePlacementTransition();
            observedInventoryCallbackMutations = 1;
        } else if (Boolean.getBoolean("rsfabric.m3.playerFabricModMutationProbe")) {
            if (observedFabricModMutationTransaction == null
                    || !observedFabricModMutationTransaction.sameOperation(pendingActionCommit)
                    || !state.isOf(Blocks.GOLD_BLOCK)) {
                M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-fabric-result-mismatch");
                server.stop(false);
                return;
            }
        } else if (!state.isAir()
                || (pendingActionCommit != null
                        && observedFabricModMutationTransaction != null
                        && observedFabricModMutationTransaction.sameOperation(pendingActionCommit))) {
            return;
        }
        String blockId = Registries.BLOCK.getId(state.getBlock()).toString();
        int blockStateId = Block.STATE_IDS.getRawId(state);
        M3PlayerActionTransaction snapshotTransaction = null;
        if (Boolean.getBoolean(PLAYER_ACTION_TRANSACTION_PROPERTY)) {
            M3PlayerActionTransaction transaction = pendingActionCommit;
            if (transaction == null
                    || !transaction.playerUuid().equals(player.getUuid())
                    || transaction.sessionGeneration() != boundGeneration
                    || !transaction.dimension().equals(dimension)
                    || !transaction.position().equals(target)
                    || !transaction.resultBlock().equals(blockId)) {
                M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-world-result-mismatch");
                System.err.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_REJECTED sequence=%d operation_sequence=%s position=%s result=%s%n",
                        tickSequence,
                        transaction == null ? "missing" : Long.toString(transaction.operationSequence()),
                        target,
                        blockId);
                server.stop(false);
                return;
            }
            boolean inventoryCallbackPermitted = transaction.inventoryCallbackPermit() != null;
            boolean inventoryCallbackObserved = pendingInventoryCallbackReceipt != null;
            boolean inventoryTransitionExpected = inventoryCallbackPermitted;
            if (("place".equals(transaction.phase()) && !placementProbe)
                    || (!"place".equals(transaction.phase())
                            && Boolean.getBoolean("rsfabric.m3.playerInventoryCallbackProbe")
                                    != inventoryTransitionExpected)
                    || inventoryTransitionExpected != inventoryCallbackObserved
                    || (inventoryTransitionExpected && observedInventoryCallbackMutations != 1)) {
                M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-inventory-callback-receipt-mismatch");
                System.err.printf(
                            "RS_FABRIC_M3_PLAYER_INVENTORY_TRANSITION_REJECTED sequence=%d "
                                + "permit=%s receipt=%s count=%d%n",
                        tickSequence,
                        inventoryCallbackPermitted,
                        inventoryCallbackObserved,
                        observedInventoryCallbackMutations);
                server.stop(false);
                return;
            }
            snapshotTransaction = transaction;
            actionTransactionCommitObserved = true;
            actionTransactionCommitGeneration = transaction.sessionGeneration();
            actionTransactionCommitStartPackets = observedStartDestroyPackets;
            actionTransactionCommitStopPackets = observedStopDestroyPackets;
            pendingActionCommit = null;
            pendingActionDeadlineNanos = 0;
            if (Boolean.getBoolean(INJECT_INVENTORY_CALLBACK_AFTER_FENCE_ACK_PROPERTY)
                    && !queuedPostAckReplayFaultSave) {
                queuedPostAckReplayFaultSave = true;
                boolean saveCompleted = server.save(false, false, false);
                if (saveCompleted) {
                    throw new IllegalStateException(
                            "M3 post-ACK replay fault fixture unexpectedly persisted an open tick");
                }
                System.out.printf(
                        "RS_FABRIC_M3_POST_ACK_REPLAY_FAULT_SAVE_QUEUED sequence=%d "
                                + "server_save_returned=false deferred=true%n",
                        tickSequence);
            }
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED world_id=%s epoch=%s "
                            + "operation_sequence=%d idempotency_key=%s generation=%d uuid=%s "
                            + "dimension=%s position=%s expected=%s result=%s state_id=%d "
                            + "vanilla_handler=true server_thread=true durable=false%n",
                    transaction.worldId(),
                    transaction.epoch(),
                    transaction.operationSequence(),
                    transaction.idempotencyKey(),
                    transaction.sessionGeneration(),
                    transaction.playerUuid(),
                    dimension,
                    target,
                    transaction.expectedBlock(),
                    blockId,
                    blockStateId);
        }
        interactionWorldChangeObserved = true;
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_JAVA_WORLD_OBSERVED generation=%d uuid=%s dimension=%s "
                        + "position=%s block=%s state_id=%d%n",
                boundGeneration,
                player.getUuid(),
                dimension,
                target,
                blockId,
                blockStateId);
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_WORLD_CHANGE generation=%d uuid=%s position=%s "
                        + "from=%s from_state_id=%d to=%s to_state_id=%d "
                        + "same_world=true players=%d%n",
                observedPlayerActionGeneration,
                player.getUuid(),
                target,
                observedTargetBlockId,
                observedTargetStateId,
                blockId,
                blockStateId,
                server.getPlayerManager().getCurrentPlayerCount());
        long snapshotSequence = tickSequence;
        if (!injectedWorldSnapshotSequenceMismatch
                && M3FixtureScenario.current().has(M3FixtureScenario.Switch.WORLD_SNAPSHOT_SEQUENCE_MISMATCH)) {
            injectedWorldSnapshotSequenceMismatch = true;
            snapshotSequence = tickSequence == Long.MAX_VALUE ? tickSequence - 1 : tickSequence + 1;
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_SNAPSHOT_SEQUENCE_MISMATCH_INJECTED sequence=%d submitted=%d%n",
                    tickSequence,
                    snapshotSequence);
        }
        M3PlayerInventoryCallbackReceipt inventoryReceipt = pendingInventoryCallbackReceipt;
        long submittedSnapshotSequence = snapshotSequence;
        M3PlayerActionTransaction submittedSnapshotTransaction = snapshotTransaction;
        String submittedBeforeBlockId = observedTargetBlockId;
        int submittedBeforeBlockStateId = observedTargetStateId;
        try {
            boolean snapshotRecorded = INVENTORY_CALLBACK_ADMISSION.recordWorldSnapshot(server, tickSequence, () ->
                    Boolean.TRUE.equals(invoke(
                            RECORD_WORLD_SNAPSHOT,
                            server,
                            submittedSnapshotSequence,
                            boundGeneration,
                            submittedSnapshotTransaction == null
                                    ? 0
                                    : "place".equals(submittedSnapshotTransaction.phase())
                                            ? 2
                                            : pendingJavaFallbackAction
                                                    ? pendingJavaFallbackReason
                                                                    == M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK
                                                            ? M3PlayerActionTransaction
                                                                    .PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION
                                                            : M3PlayerActionTransaction
                                                                    .UNSUPPORTED_BLOCK_JAVA_FALLBACK_RECEIPT_VERSION
                                                    : M3PlayerActionTransaction.WORLD_RECEIPT_VERSION,
                            submittedSnapshotTransaction == null
                                    ? 0
                                    : submittedSnapshotTransaction.operationSequence(),
                            submittedSnapshotTransaction == null
                                    ? ""
                                    : submittedSnapshotTransaction.idempotencyKey().toString(),
                            submittedSnapshotTransaction == null
                                    ? 0
                                    : submittedSnapshotTransaction.startPacketSequence(),
                            submittedSnapshotTransaction == null
                                    ? 0
                                    : submittedSnapshotTransaction.packetSequence(),
                            submittedSnapshotTransaction == null ? "" : submittedBeforeBlockId,
                            submittedSnapshotTransaction == null ? -1 : submittedBeforeBlockStateId,
                            player.getUuid().toString(),
                            dimension,
                            target.getX(),
                            target.getY(),
                            target.getZ(),
                            blockId,
                            blockStateId,
                            inventoryReceipt == null ? 0 : inventoryReceipt.version(),
                            inventoryReceipt == null ? "" : inventoryReceipt.callbackId(),
                            inventoryReceipt == null ? "" : inventoryReceipt.domainId(),
                            inventoryReceipt == null ? 0 : inventoryReceipt.slot(),
                            inventoryReceipt == null ? "" : inventoryReceipt.beforeItemId(),
                            inventoryReceipt == null ? 0 : inventoryReceipt.beforeCount(),
                            inventoryReceipt == null ? "" : inventoryReceipt.afterItemId(),
                            inventoryReceipt == null ? 0 : inventoryReceipt.afterCount())));
            if (!snapshotRecorded) {
                M3PlayerInventoryCallbackAdmission.Failure admissionFailure =
                        INVENTORY_CALLBACK_ADMISSION.failureFor(server);
                if (admissionFailure != null) {
                    if (!INVENTORY_CALLBACK_ADMISSION.snapshotWasSubmitted(server, tickSequence)) {
                        invalidateInventoryCallbackReceipt(server, admissionFailure.reason(), tickSequence, false);
                    }
                    M3WorldTimeSaveFence.reject(
                            server, tickSequence, "player-inventory-callback-failed-at-world-snapshot-admission");
                    server.stop(false);
                    return;
                }
                M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-world-receipt-rejected");
                System.err.printf(
                        "RS_FABRIC_M3_WORLD_SNAPSHOT_REJECTED sequence=%d submitted=%d "
                                + "generation=%d position=%s%n",
                        tickSequence,
                        snapshotSequence,
                        boundGeneration,
                        target);
                server.stop(false);
                return;
            }
            if (snapshotTransaction != null && Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)) {
                try {
                    M3WorldCommitPersistentState.stagePlayerActionCommit(
                            server,
                            tickSequence,
                            snapshotTransaction,
                            observedTargetBlockId,
                            observedTargetStateId,
                            blockId,
                            blockStateId,
                            pendingJavaFallbackReason);
                } catch (RuntimeException error) {
                    M3WorldTimeSaveFence.reject(
                            server, tickSequence, "player-action-durable-commit-stage-failed");
                    System.err.printf(
                            "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_REJECTED sequence=%d "
                                    + "operation_sequence=%d reason=%s%n",
                            tickSequence,
                            snapshotTransaction.operationSequence(),
                            error.getClass().getName());
                    server.stop(false);
                    return;
                }
            }
            if (snapshotTransaction != null && actionReceiptPendingServer == server) {
                actionReceiptPendingServer = null;
            }
            if (snapshotTransaction != null) {
                if (inventoryReceipt != null) {
                    if (pendingInventoryCallbackPlayerDataReadback != null) {
                        throw new IllegalStateException(
                                "M3 callback playerdata readback from a previous action is still pending");
                    }
                    pendingInventoryCallbackPlayerDataReadback =
                            new PendingInventoryCallbackPlayerDataReadback(server, tickSequence, snapshotTransaction);
                }
                pendingInventoryCallbackReceipt = null;
                pendingInventoryCallbackBaseline = null;
                pendingInventoryCallbackTransaction = null;
            }
            if (snapshotTransaction != null && Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")) {
                pendingActionWriteIntent = null;
                pendingActionBlockWriteIntent = null;
                pendingRustPlayerActionMutationActive = false;
            }
            pendingJavaFallbackAction = false;
            pendingJavaFallbackReason = null;
        } catch (ReflectiveOperationException error) {
            M3WorldTimeSaveFence.reject(server, tickSequence, "player-action-world-receipt-bridge-failed");
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_SNAPSHOT_REJECTED sequence=%d submitted=%d "
                            + "generation=%d reason=%s%n",
                    tickSequence,
                    snapshotSequence,
                    boundGeneration,
                    error.getClass().getSimpleName());
            server.stop(false);
            return;
        }
        if (operationScopedAction && !placement) {
            if (crossTargetProbe) {
                M3TickTransactionApplier.completePlayerActionTarget(target, javaFallbackAction);
            }
            activeCrossTargetActionPosition = null;
            activeCrossTargetActionStarted = false;
            activeCrossTargetActionStopped = false;
        }
    }

    /** Serializes the Rust ACK against off-thread callback failure publication. */
    public static boolean acknowledgeM3Tick(MinecraftServer server, long sequence, int tickCounterAfter) {
        if (server == null || !server.isOnThread() || sequence <= 0) {
            throw new IllegalStateException("M3 tick acknowledgement must run on its server thread");
        }
        boolean missingSnapshotMustFail = Boolean.getBoolean(PLAYER_ACTION_TRANSACTION_PROPERTY);
        try {
            boolean acknowledged = INVENTORY_CALLBACK_ADMISSION.acknowledgeTick(
                    server,
                    sequence,
                    missingSnapshotMustFail,
                    () -> Boolean.TRUE.equals(invoke(ACKNOWLEDGE_M3_TICK, server, sequence, tickCounterAfter)));
            M3PlayerInventoryCallbackAdmission.Failure callbackFailure =
                    INVENTORY_CALLBACK_ADMISSION.failureFor(server);
            if (!acknowledged && callbackFailure != null) {
                boolean rustSnapshotSubmitted =
                        INVENTORY_CALLBACK_ADMISSION.snapshotWasSubmitted(server, sequence);
                if (rustSnapshotSubmitted || hasPendingInventoryCallbackActionState(server)) {
                    invalidateInventoryCallbackReceipt(
                            server, callbackFailure.reason(), sequence, rustSnapshotSubmitted);
                }
                M3WorldTimeSaveFence.reject(server, sequence, "player-inventory-callback-failed-at-tick-ack");
            }
            return acknowledged;
        } catch (ReflectiveOperationException failure) {
            System.err.printf(
                    "RS_FABRIC_M3_TICK_ACKNOWLEDGEMENT_BRIDGE_FAILED sequence=%d error=%s%n",
                    sequence,
                    failure.getClass().getName());
            return false;
        }
    }

    /** Advances the explicitly enabled dimension-travel fixture after Rust acknowledges this tick. */
    public static void afterM3TickAcknowledged(MinecraftServer server, long sequence) {
        if (System.getProperty("rsfabric.m3.testDimensionTravelSequence") == null) {
            return;
        }
        M3DimensionTravelProbe.afterAcknowledgedTick(server, sequence, boundGeneration, boundPlayer);
    }

    /** Prepares the durable End action only after the completed travel tick releases its save fence. */
    public static void afterM3TickPostCommit(MinecraftServer server, long sequence) {
        if (System.getProperty("rsfabric.m3.testDimensionTravelSequence") == null) {
            return;
        }
        M3DimensionTravelProbe.afterPostCommitTick(server, sequence, boundGeneration, boundPlayer);
    }

    /** Admits the post-ACK save-fence release if no callback failure has already been published. */
    public static boolean admitM3PostCommitPersistenceRelease(MinecraftServer server, long sequence) {
        if (server == null || !server.isOnThread() || sequence <= 0) {
            throw new IllegalStateException("M3 post-commit persistence admission must run on its server thread");
        }
        if (INVENTORY_CALLBACK_ADMISSION.admitPostCommitPersistenceRelease(server, sequence)) {
            return true;
        }

        M3PlayerInventoryCallbackAdmission.Failure callbackFailure =
                INVENTORY_CALLBACK_ADMISSION.failureFor(server);
        if (callbackFailure == null) {
            throw new IllegalStateException("M3 post-commit admission rejected without a callback failure");
        }
        boolean rustSnapshotSubmitted = INVENTORY_CALLBACK_ADMISSION.snapshotWasSubmitted(server, sequence);
        if (rustSnapshotSubmitted || hasPendingInventoryCallbackActionState(server)) {
            invalidateInventoryCallbackReceipt(
                    server, callbackFailure.reason(), sequence, rustSnapshotSubmitted);
        }
        M3WorldTimeSaveFence.reject(
                server, sequence, "player-inventory-callback-failed-before-post-commit-persistence-release");
        return false;
    }

    /**
     * Linearizes the start of post-ACK save and unload callbacks after the whole-server fence is
     * acknowledged. A callback failure published before this CAS rejects the replay and re-arms
     * persistence quarantine; a failure published after it is ordered after the release start.
     */
    public static boolean admitM3DeferredPersistenceReplayStart(MinecraftServer server, long sequence) {
        if (server == null || !server.isOnThread() || sequence <= 0) {
            throw new IllegalStateException("M3 deferred persistence replay must start on its server thread");
        }
        injectInventoryCallbackAfterFenceAcknowledgement(server, sequence);
        if (INVENTORY_CALLBACK_ADMISSION.admitPostCommitPersistenceReplayStart(server, sequence)) {
            return true;
        }

        M3PlayerInventoryCallbackAdmission.Failure callbackFailure =
                INVENTORY_CALLBACK_ADMISSION.failureFor(server);
        if (callbackFailure == null) {
            throw new IllegalStateException("M3 deferred replay admission rejected without a callback failure");
        }
        boolean rustSnapshotSubmitted = INVENTORY_CALLBACK_ADMISSION.snapshotWasSubmitted(server, sequence);
        if (rustSnapshotSubmitted || hasPendingInventoryCallbackActionState(server)) {
            invalidateInventoryCallbackReceipt(
                    server, callbackFailure.reason(), sequence, rustSnapshotSubmitted);
        }
        M3WorldTimeSaveFence.reject(
                server, sequence, "player-inventory-callback-failed-before-deferred-persistence-replay");
        return false;
    }

    private static void injectInventoryCallbackAfterFenceAcknowledgement(MinecraftServer server, long sequence) {
        if (!Boolean.getBoolean(INJECT_INVENTORY_CALLBACK_AFTER_FENCE_ACK_PROPERTY)
                || injectedPostAckReplayFault
                || !queuedPostAckReplayFaultSave) {
            return;
        }
        if (M3WorldTimeSaveFence.pendingSequence(server) != 0) {
            throw new IllegalStateException("M3 post-ACK replay fault did not run after save-fence acknowledgement");
        }
        InventoryCallbackInvocation invocation = postAckReplayFaultInvocation;
        if (invocation == null) {
            throw new IllegalStateException("M3 post-ACK replay fault has no captured exact Fabric callback");
        }
        injectedPostAckReplayFault = true;
        Thread callback = new Thread(
                () -> afterFabricModPlayerInventoryCallback(
                        invocation.world(),
                        invocation.player(),
                        invocation.position(),
                        invocation.previousState(),
                        invocation.blockEntity()),
                "rs-fabric-m3-post-ack-inventory-callback-fault");
        callback.setDaemon(true);
        callback.start();
        try {
            callback.join(5_000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("M3 post-ACK callback fixture was interrupted", interrupted);
        }
        if (callback.isAlive()) {
            throw new IllegalStateException("M3 post-ACK callback fixture did not finish within its bound");
        }
        postAckReplayFaultInvocation = null;
        System.err.printf(
                "RS_FABRIC_M3_POST_ACK_REPLAY_START_FAULT_INJECTED sequence=%d "
                        + "fence_pending_after_ack=%d worker_joined=true fault_latched=%s "
                        + "quarantined=%s%n",
                sequence,
                M3WorldTimeSaveFence.pendingSequence(server),
                INVENTORY_CALLBACK_ADMISSION.failureFor(server) != null,
                M3WorldTimeSaveFence.isQuarantined(server));
    }

    private static boolean bind(MinecraftServer server, long generation) throws Exception {
        INVENTORY_CALLBACK_ADMISSION.bindServer(server);
        String[] descriptor = (String[]) invoke(SESSION_DESCRIPTOR, generation);
        if (descriptor == null || descriptor.length != 4) {
            throw new IllegalStateException("Rust player-session descriptor is missing or malformed");
        }
        UUID uuid = UUID.fromString(descriptor[0]);
        ServerPlayerEntity existingPlayer = server.getPlayerManager().getPlayer(uuid);
        if (existingPlayer != null) {
            // The previous generation closed its bridge channel before the save fence could
            // replay this exact Vanilla player removal. Retry the bind after that replay.
            if (FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched()
                    && M3WorldTimeSaveFence.isPlayerRemovalDeferred(server, existingPlayer)) {
                return false;
            }
            throw new IllegalStateException("the authenticated UUID already has a Java ServerPlayerEntity");
        }

        GameProfile profile = new GameProfile(uuid, descriptor[1]);
        applyProfileProperties(profile, descriptor[2]);
        SocketAddress remoteAddress = new InetSocketAddress(InetAddress.getByName(descriptor[3]), 0);
        Text joinFailure = server.getPlayerManager().checkCanJoin(remoteAddress, profile);
        if (joinFailure != null) {
            String reason = joinFailure.getString().replace('\n', ' ');
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_LOGIN_REJECTED generation=%d uuid=%s players=%d reason=%s%n",
                    generation,
                    uuid,
                    server.getPlayerManager().getCurrentPlayerCount(),
                    reason);
            throw new IllegalStateException("Minecraft rejected the Rust-authenticated player: " + reason);
        }
        ServerPlayerEntity player = server.getPlayerManager().createPlayer(profile);
        // Retain the exact player as soon as it exists. Any later connection or Netty setup
        // failure must still let the outer failure path remove this player before closing the
        // generation.
        boundServer = server;
        boundGeneration = generation;
        boundPlayer = player;
        rememberBoundSession();
        if (Boolean.getBoolean(INJECT_BIND_SETUP_FAILURE_PROPERTY) && !injectedBindSetupFailure) {
            injectedBindSetupFailure = true;
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_SESSION_BIND_FAILURE_INJECTED generation=%d stage=after-player-creation%n",
                    generation);
            throw new IllegalStateException("injected M3 player-session bind failure after Java player creation");
        }

        ClientConnection connection = new ClientConnection(NetworkSide.SERVERBOUND);
        boundConnection = connection;
        boundConnectionDisconnectionHandled = false;
        rememberBoundSession();
        AddressEmbeddedChannel channel = new AddressEmbeddedChannel(connection, remoteAddress);
        boundChannel = channel;
        rememberBoundSession();

        server.getPlayerManager().onPlayerConnect(connection, player);
        if (!FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched()) {
            M3TickTransactionApplier.preparePlayerInteractionTarget(server, player);
        }
        M3TickTransactionApplier.publishPlayerPersistenceProbe(server, player);
        M3PlayerPersistenceProbe.prepareStonePlacement(server, player);
        M3PlayerPersistenceProbe.prepareAndSync(server, player);
        if (Boolean.getBoolean(INJECT_BIND_CONNECT_FAILURE_PROPERTY) && !injectedBindConnectFailure) {
            injectedBindConnectFailure = true;
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_SESSION_BIND_FAILURE_INJECTED generation=%d stage=after-player-connect%n",
                    generation);
            throw new IllegalStateException("injected M3 player-session bind failure after Java player connect");
        }
        tickBoundConnection(connection);
        channel.runPendingTasks();
        channel.flushOutbound();
        publishOutbound(generation);
        if (server.getPlayerManager().getPlayer(uuid) != player
                || player.networkHandler == null
                || connection.getPacketListener() != player.networkHandler
                || !connection.isOpen()) {
            throw new IllegalStateException("PlayerManager did not retain the exact Rust-bound Java player and handler"
                    + " managerRetainsPlayer=" + (server.getPlayerManager().getPlayer(uuid) == player)
                    + " playerHandlerPresent=" + (player.networkHandler != null)
                    + " connectionHandlerMatches=" + (connection.getPacketListener() == player.networkHandler)
                    + " connectionOpen=" + connection.isOpen()
                    + " channelActive=" + channel.isActive());
        }
        System.out.printf(
                "RS_FABRIC_M3_RUST_PLAYER_BOUND generation=%d uuid=%s username=%s players=%d remote=%s handler=%s%n",
                generation,
                uuid,
                descriptor[1],
                server.getPlayerManager().getCurrentPlayerCount(),
                connection.getAddress(),
                player.networkHandler.getClass().getName());
        rememberBoundSession();
        return true;
    }

    private static void applyProfileProperties(GameProfile profile, String propertiesJson) {
        JsonElement parsed = JsonParser.parseString(propertiesJson);
        if (!parsed.isJsonArray()) {
            throw new IllegalArgumentException("authenticated Rust profile properties are not a JSON array");
        }
        JsonArray properties = parsed.getAsJsonArray();
        if (properties.size() > 256) {
            throw new IllegalArgumentException("authenticated Rust profile contains too many properties");
        }
        for (JsonElement propertyElement : properties) {
            if (!propertyElement.isJsonObject()) {
                throw new IllegalArgumentException("authenticated Rust profile property is not an object");
            }
            JsonObject property = propertyElement.getAsJsonObject();
            String name = requireProperty(property, "name");
            String value = requireProperty(property, "value");
            String signature = property.has("signature") && !property.get("signature").isJsonNull()
                    ? property.get("signature").getAsString()
                    : null;
            if (name.length() > 64 || value.length() > 65536 || (signature != null && signature.length() > 65536)) {
                throw new IllegalArgumentException("authenticated Rust profile property exceeded its bound");
            }
            profile.getProperties().put(
                    name,
                    signature == null
                            ? new Property(name, value)
                            : new Property(name, value, signature));
        }
    }

    private static String requireProperty(JsonObject property, String name) {
        JsonElement value = property.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("authenticated Rust profile property is missing string " + name);
        }
        return value.getAsString();
    }

    private static void publishOutbound(long generation) throws ReflectiveOperationException {
        Object message;
        while ((message = boundChannel.readOutbound()) != null) {
            if (!(message instanceof ByteBuf frame)) {
                throw new IllegalStateException("Minecraft Netty pipeline emitted a non-ByteBuf outbound message");
            }
            try {
                int frameLength = frame.readableBytes();
                if (frameLength < 2 || frameLength > 2 * 1024 * 1024) {
                    throw new IllegalStateException("Minecraft emitted a player packet outside the bounded frame size");
                }
                byte[] bytes = new byte[frameLength];
                frame.readBytes(bytes);
                if (!Boolean.TRUE.equals(invoke(PUBLISH_OUTBOUND, generation, bytes))) {
                    String mailboxFailure = (String) invoke(SESSION_FAILURE, generation);
                    boolean closeRequested = Boolean.TRUE.equals(invoke(CLOSE_REQUESTED, generation));
                    if (M3PlayerSessionOutboundClosePolicy.isExpectedRejection(
                            mailboxFailure, closeRequested)) {
                        // Rust can request close while this admitted server tick is draining
                        // outbound packets. The mailbox has already discarded the generation's
                        // queues; let the tick reach its acknowledgement and release the
                        // remaining channel frames when the next server-thread close runs.
                        return;
                    }
                    throw new IllegalStateException("Rust rejected a Java player-session outbound frame"
                            + " bytes=" + frameLength
                            + " prefix=" + framePrefix(bytes)
                            + " mailboxFailure=" + mailboxFailure);
                }
            } finally {
                frame.release();
            }
        }
    }

    static boolean finishSessionGeneration(long generation, int playerCount, boolean terminal)
            throws ReflectiveOperationException {
        Method method = terminal ? FINISH_CLOSE_AFTER_SERVER_STOP : FINISH_CLOSE;
        return Boolean.TRUE.equals(invoke(method, generation, playerCount));
    }

    private static String framePrefix(byte[] frame) {
        StringBuilder prefix = new StringBuilder();
        for (int index = 0; index < Math.min(frame.length, 8); index++) {
            if (index > 0) {
                prefix.append(':');
            }
            prefix.append(String.format("%02x", frame[index] & 0xff));
        }
        return prefix.toString();
    }

    private static Throwable close(MinecraftServer server, String reason, boolean terminal) {
        return close(server, reason, terminal, null);
    }

    static Throwable close(
            MinecraftServer server,
            String reason,
            boolean terminal,
            M3PlayerSessionCleanup.Operations cleanupOperationsOverride) {
        long generation = boundGeneration;
        if (generation == 0) {
            return null;
        }
        MinecraftServer sessionServer = boundServer;
        ServerPlayerEntity player = boundPlayer;
        ClientConnection connection = boundConnection;
        AddressEmbeddedChannel channel = boundChannel;
        int[] playerCountAtClose = {-1};
        M3PlayerSessionCleanup.Operations cleanupOperations = cleanupOperationsOverride;
        if (cleanupOperations == null) {
            cleanupOperations = new M3PlayerSessionCleanup.Operations() {
                @Override
                public void disconnect() {
                    if (connection != null && connection.isOpen()) {
                        connection.disconnect(Text.literal(reason));
                    }
                }

                @Override
                public void drainPendingTasks() {
                    if (channel != null) {
                        channel.runPendingTasks();
                    }
                }

                @Override
                public void handleDisconnection() {
                    if (connection != null && !boundConnectionDisconnectionHandled) {
                        connection.handleDisconnection();
                    }
                }

                @Override
                public void removePlayer() {
                    if (server == null || server != sessionServer || player == null) {
                        return;
                    }
                    if (server.getPlayerManager().getPlayer(player.getUuid()) == player) {
                        server.getPlayerManager().remove(player);
                    }
                }

                @Override
                public void releaseChannel() {
                    if (channel != null) {
                        channel.finishAndReleaseAll();
                    }
                }

                @Override
                public void reportFailure(String message) throws Throwable {
                    invoke(FAIL_SESSION, generation, message);
                }

                @Override
                public void finishGeneration() throws Throwable {
                    playerCountAtClose[0] = server == sessionServer && server != null
                            ? server.getPlayerManager().getCurrentPlayerCount()
                            : -1;
                    if (!finishSessionGeneration(generation, playerCountAtClose[0], terminal)) {
                        throw new IllegalStateException(
                                "Rust player-session close is deferred by an unresolved durable world gate");
                    }
                }
            };
        }
        Throwable failure = M3PlayerSessionCleanup.run(cleanupOperations, !terminal);

        if (failure == null) {
            clearBoundSession(generation);
            if (terminal || reason.equals(PLAYER_SESSION_FAILURE_CLOSE_REASON)) {
                System.out.println(
                        "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation=" + generation
                                + " players=" + playerCountAtClose[0]
                                + " reason=" + reason.replace(' ', '_'));
            }
        } else {
            // Keep references available for a later retry at SERVER_STOPPED.
            // At that terminal boundary every cleanup step has been attempted,
            // so release Java references and let the caller report failure.
            if (terminal) {
                clearBoundSession(generation);
            }
            System.err.printf(
                    "RS_FABRIC_M3_RUST_PLAYER_CLOSE_FAILED generation=%d terminal=%s error=%s%n",
                    generation,
                    terminal,
                    M3PlayerSessionCleanup.describe(failure));
        }
        return failure;
    }

    private static void clearBoundSession(long generation) {
        BOUND_SESSIONS.remove(generation);
        if (boundGeneration != generation) {
            if (BOUND_SESSIONS.isEmpty()) {
                boundServer = null;
            }
            return;
        }
        boolean actionBelongsToAnotherSession = hasPendingActionForAnotherGeneration(generation);
        if (!actionBelongsToAnotherSession) {
            M3SaveTimingProbeContext.clearQuietly(boundServer);
            PendingInventoryCallbackPlayerDataIo pendingPlayerDataIo = pendingInventoryCallbackPlayerDataIo;
            if (pendingPlayerDataIo == null
                    || !M3WorldCommitPersistentState.isPlayerDataReadbackIoCompletionHandling(
                            pendingPlayerDataIo.expected().server())) {
                pendingInventoryCallbackPlayerDataIo = null;
            }
            pendingInventoryCallbackReceipt = null;
            pendingInventoryCallbackBaseline = null;
            pendingInventoryCallbackTransaction = null;
            pendingInventoryCallbackPlayerDataReadback = null;
            deferredWorldSaveAfterPlayerDataReadback = false;
            closeRequestedDuringDurableCommitIo = false;
            postAckReplayFaultInvocation = null;
            injectedPostAckReplayFault = false;
            queuedPostAckReplayFaultSave = false;
            pendingActionWriteIntent = null;
            pendingActionBlockWriteIntent = null;
            pendingDurableOutboundTransaction = null;
            pendingDurableOutboundCandidate = null;
            pendingRustPlayerActionMutationBaseline = false;
            pendingRustPlayerActionMutationActive = false;
            activeCrossTargetActionPosition = null;
            activeCrossTargetActionStarted = false;
            activeCrossTargetActionStopped = false;
            pendingActionStart = null;
            M3WorldCommitPersistentState.abortAllRustWorldCellFlights(null);
            pendingActionCommit = null;
            pendingJavaFallbackAction = false;
            pendingJavaFallbackReason = null;
            pendingActionDeadlineNanos = 0;
        }
        clearCurrentBoundSessionContext();
        if (BOUND_SESSIONS.isEmpty()) {
            boundServer = null;
        } else if (boundServer == null) {
            boundServer = BOUND_SESSIONS.values().iterator().next().server();
        }
    }

    private static boolean hasPendingActionForAnotherGeneration(long generation) {
        M3PlayerActionTransaction[] transactions = {
            pendingActionStart,
            pendingActionCommit,
            pendingActionWriteIntent,
            pendingDurableOutboundTransaction,
            pendingInventoryCallbackTransaction
        };
        for (M3PlayerActionTransaction transaction : transactions) {
            if (transaction != null && transaction.sessionGeneration() != generation) {
                return true;
            }
        }
        PendingInventoryCallbackPlayerDataIo pendingIo = pendingInventoryCallbackPlayerDataIo;
        return pendingIo != null && pendingIo.expected().transaction().sessionGeneration() != generation;
    }

    private static void tickBoundConnection(ClientConnection connection) {
        connection.tick();
        if (connection == boundConnection && !connection.isOpen()) {
            // ClientConnection.tick() dispatches the listener's disconnect callback
            // when the channel closes. Cleanup must not dispatch it a second time.
            boundConnectionDisconnectionHandled = true;
        }
    }

    private static Method bridgeMethod(String name, Class<?>... parameters) {
        try {
            Class<?> bridge = Class.forName(SYSTEM_BRIDGE, true, ClassLoader.getSystemClassLoader());
            return bridge.getMethod(name, parameters);
        } catch (ReflectiveOperationException | LinkageError error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    private static Object invoke(Method method, Object... arguments) throws ReflectiveOperationException {
        try {
            return method.invoke(null, arguments);
        } catch (InvocationTargetException invocation) {
            Throwable cause = invocation.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error fatal) {
                throw fatal;
            }
            throw invocation;
        }
    }

    private static final class AddressEmbeddedChannel extends EmbeddedChannel {
        private final SocketAddress remoteAddress;

        private AddressEmbeddedChannel(ClientConnection connection, SocketAddress remoteAddress) throws Exception {
            super(false, false);
            this.remoteAddress = remoteAddress;
            ClientConnection.addHandlers(pipeline(), NetworkSide.SERVERBOUND);
            pipeline().addLast("rsfabric-player-connection", connection);
            register();
            if (!isActive() || connection.isChannelAbsent()) {
                throw new IllegalStateException("Minecraft's embedded player connection did not become active");
            }
        }

        @Override
        protected SocketAddress remoteAddress0() {
            return remoteAddress;
        }
    }
}

package dev.rsfabric.frontend;

import dev.rsfabric.frontend.mixin.M3ServerWorldPropertiesAccessor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.UUID;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.advancement.Advancement;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.passive.PigEntity;
import net.minecraft.entity.vehicle.BoatEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.stat.Stats;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameRules;
import net.minecraft.world.Heightmap;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.level.ServerWorldProperties;
import net.minecraft.world.timer.TimerCallback;

/** Validates M3 tick inputs and enforces their exact live Java world-tick phase. */
public final class M3TickTransactionApplier {
    private static final String PLAYER_PERSISTENCE_PROBE = "rsfabric.m3.playerPersistenceProbe";
    private static final String PLAYER_PERSISTENCE_POSITION = "rsfabric.m3.playerPersistencePosition";
    private static final String PLAYER_ACTION_PERSISTENCE_PROBE = "rsfabric.m3.playerActionPersistenceProbe";
    private static final String PLAYER_ACTION_PERSISTENCE_POSITION = "rsfabric.m3.playerActionPersistencePosition";
    private static final String PLAYER_ACTION_DIMENSION = "rsfabric.m3.playerActionDimension";
    private static final String PLAYER_ACTION_DURABLE_RECOVERY =
            "rsfabric.m3.playerActionDurableCommitRecovery";
    private static final String PLAYER_ACTION_PERSISTENCE_INITIAL_CRASH_VIEW_RESET =
            "rsfabric.m3.testPlayerActionPersistenceInitialCrashViewReset";
    private static final String PLAYER_ACTION_PERSISTENCE_PREPARE_POSITION =
            "rsfabric.m3.playerActionPersistencePreparePosition";
    private static final String PLAYER_ACTION_CROSS_TARGET_PROBE = "rsfabric.m3.playerActionCrossTargetProbe";
    private static final String PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE =
            "rsfabric.m3.playerActionSameCellJavaFallbackProbe";
    private static final String PLAYER_ACTION_DISTINCT_SESSION_PROBE =
            "rsfabric.m3.playerActionDistinctSessionProbe";
    private static final String PLAYER_ACTION_DISTINCT_SESSION_SIDE_VIEW_PROBE =
            "rsfabric.m3.playerActionDistinctSessionSideViewProbe";
    private static final String PLAYER_ACTION_CROSS_TARGET_POSITION = "rsfabric.m3.playerActionCrossTargetPosition";
    private static final String PLAYER_ACTION_CROSS_TARGET_FIXTURE_PROBE =
            "rsfabric.m3.playerActionCrossTargetFixtureProbe";
    private static final String TEST_CONCURRENT_ACTION_START_OVERLAP =
            "RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP";
    private static final String CROSS_TARGET_MARKER_PROBE = "rsfabric.m3.crossTargetMarkerProbe";
    private static final String CROSS_TARGET_MARKER_POSITION = "rsfabric.m3.crossTargetMarkerPosition";
    private static final String CROSS_TARGET_SEED_BASELINE = "rsfabric.m3.crossTargetSeedBaseline";
    private static final String JAVA_WORLD_AUTHORITY = "rsfabric.m3.javaWorldAuthority";
    private static final String RUST_WORLD_TIME = "rsfabric.m3.rustWorldTime";
    private static final String WORLD_TIME_FINISH_FAILURE_SEQUENCE =
            "rsfabric.m3.testInjectWorldTimeFinishFailureSequence";
    private static final String WORLD_TIME_FAILURE_EVENT_SEQUENCE =
            "rsfabric.m3.testScheduleWorldTimeFailureEventSequence";
    private static final String WORLD_TIME_STATE_DIVERGENCE_SEQUENCE =
            "rsfabric.m3.testInjectWorldTimeStateDivergenceSequence";
    private static final String WORLD_TIME_FAILURE_RELOAD_BLOCK_AIR =
            "rsfabric.m3.testVerifyWorldTimeFailureReloadBlockAir";
    private static final String WORLD_TIME_DISCONNECT_SAVE_SEQUENCE =
            "rsfabric.m3.testInjectWorldTimeDisconnectSaveSequence";
    private static final String WORLD_TIME_CALLBACK_WRITE_SEQUENCE =
            "rsfabric.m3.testScheduleWorldTimeCallbackWriteSequence";
    private static final String WORLD_TIME_UNKNOWN_CALLBACK_WRITE_SEQUENCE =
            "rsfabric.m3.testScheduleUnknownCallbackWorldTimeWriteSequence";
    private static final String WORLD_TIME_CALLBACK_WRITE_EVENT = "rsfabric:m3-world-time-callback-write";
    private static final String WORLD_TIME_UNKNOWN_CALLBACK_EVENT =
            "rsfabric:m3-world-time-unknown-callback-probe";
    private static final String WORLD_TIME_UNKNOWN_CALLBACK_WRITE_EVENT =
            "rsfabric:m3-world-time-unknown-write-probe";
    private static final String WORLD_TIME_FINISH_FAILURE_EVENT = "rsfabric:m3-world-time-failure";
    private static final String WORLD_TIME_DISCONNECT_SAVE_EVENT = "rsfabric:m3-world-time-disconnect-save";
    private static final BlockPos WORLD_TIME_FINISH_FAILURE_POSITION = new BlockPos(0, 300, 0);
    private static final BlockPos WORLD_TIME_DISCONNECT_SAVE_POSITION = new BlockPos(0, 300, 0);
    private static volatile BlockPos markerPosition;
    private static volatile BlockPos persistencePosition;
    private static volatile BlockPos interactionPosition;
    private static volatile BlockPos interactionPrimaryPosition;
    private static volatile BlockPos interactionCrossTargetPosition;
    private static volatile int interactionCrossTargetStep;
    private static final AtomicLong APPLIED_TRANSACTIONS = new AtomicLong();
    private static final AtomicLong COMPLETED_WORLD_PHASES = new AtomicLong();
    private static final AtomicLong JAVA_WORLD_NOOP_TICKS = new AtomicLong();
    private static final AtomicLong JAVA_WORLD_OWNER_MAP_TICKS = new AtomicLong();
    private static final AtomicLong RUST_WORLD_TIME_DOMAIN_TICKS = new AtomicLong();
    private static final AtomicLong INJECTED_WORLD_TIME_FINISH_FAILURE_SEQUENCE = new AtomicLong();
    private static final AtomicLong INJECTED_WORLD_TIME_STATE_DIVERGENCE_SEQUENCE = new AtomicLong();
    private static final AtomicBoolean WORLD_TIME_FAILURE_RELOAD_BLOCK_VERIFIED = new AtomicBoolean();
    private static final AtomicLong INJECTED_WORLD_TIME_DISCONNECT_SAVE_SEQUENCE = new AtomicLong();
    private static final Map<String, Long> JAVA_WORLD_TIME_FALLBACK_TICKS_BY_DIMENSION = new TreeMap<>();
    private static final Map<String, long[]> JAVA_WORLD_DOMAIN_COUNTS_BY_DIMENSION = new TreeMap<>();
    private static final Map<String, M3WorldOwnership.Assignment> FIRST_WORLD_OWNER_ASSIGNMENTS = new TreeMap<>();
    private static long JAVA_WORLD_DOMAIN_WORLD_TICKS;
    private static final Map<String, Long> JAVA_WORLD_DISPATCH_COUNTS = new TreeMap<>();
    private record InitialPlayerActionBaselineFixture(
            ServerWorld world, ServerPlayerEntity player, BlockPos target) {}
    private record DistinctSessionPlayerView(
            UUID playerUuid,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            float headYaw,
            float bodyYaw) {}
    private record ConcurrentActionStartPlayerView(
            UUID playerUuid,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            float headYaw,
            float bodyYaw) {}
    private record InitialCrashRecoveryFixture(ServerPlayerEntity player, BlockPos receiptTarget, BlockPos target) {}
    private record InitialCrashJavaFallbackFixture(ServerPlayerEntity player, BlockPos target) {}
    private record JavaOwnedNextActionFixture(ServerPlayerEntity player, BlockPos receiptTarget, BlockPos target) {}

    private static final Map<MinecraftServer, InitialCrashRecoveryFixture> INITIAL_CRASH_RECOVERY_FIXTURES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<MinecraftServer, InitialCrashJavaFallbackFixture> INITIAL_CRASH_JAVA_FALLBACK_FIXTURES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<MinecraftServer, InitialPlayerActionBaselineFixture> INITIAL_PLAYER_ACTION_BASELINES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<MinecraftServer, DistinctSessionPlayerView> DISTINCT_SESSION_PLAYER_VIEWS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<MinecraftServer, ConcurrentActionStartPlayerView> CONCURRENT_ACTION_START_PLAYER_VIEWS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<MinecraftServer, JavaOwnedNextActionFixture> JAVA_OWNED_NEXT_ACTION_FIXTURES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static long JAVA_WORLD_DISPATCH_SERVER_TICKS;
    private static long JAVA_WORLD_DISPATCH_WORLD_TICKS;
    private static final AtomicLong LAST_SEQUENCE = new AtomicLong();
    private static volatile String LAST_BLOCK_ID = "unapplied";
    private static final ThreadLocal<PendingTickInput> PENDING_TICK = new ThreadLocal<>();
    private static final M3WorldTimeWriteGuard WORLD_TIME_WRITE_GUARD = new M3WorldTimeWriteGuard();

    public enum WorldTimeField {
        GAME_TIME,
        DAY_TIME
    }

    /** Setter hook used by the M3-only LevelProperties Mixin. */
    public static boolean authorizeWorldTimeWrite(Object properties, WorldTimeField field, long value) {
        M3WorldTimeWriteGuard.Field guardedField = switch (field) {
            case GAME_TIME -> M3WorldTimeWriteGuard.Field.GAME_TIME;
            case DAY_TIME -> M3WorldTimeWriteGuard.Field.DAY_TIME;
        };
        if (WORLD_TIME_WRITE_GUARD.authorize(properties, guardedField, value, Thread.currentThread())) {
            return true;
        }
        Object owner = WORLD_TIME_WRITE_GUARD.serverFor(properties);
        if (owner instanceof MinecraftServer server) {
            long sequence = WORLD_TIME_WRITE_GUARD.sequence(server);
            PendingTickInput callbackPending = PENDING_TICK.get();
            if (callbackPending != null
                    && callbackPending.server == server
                    && callbackPending.sequence == sequence
                    && properties instanceof ServerWorldProperties worldProperties
                    && server.isOnThread()
                    && WORLD_TIME_WRITE_GUARD.scheduledEventCallbackActive(
                            server,
                            properties,
                            callbackPending.sequence,
                            "minecraft:overworld",
                            Thread.currentThread())) {
                try {
                    String callbackId = WORLD_TIME_WRITE_GUARD.scheduledEventCallbackId(
                            server,
                            properties,
                            callbackPending.sequence,
                            "minecraft:overworld",
                            Thread.currentThread());
                    if (callbackId == null) {
                        throw new IllegalStateException("scheduled-event callback identity was not active");
                    }
                    String fieldName = field == WorldTimeField.GAME_TIME ? "game" : "day";
                    Object grant = invokeWorldTimeCallbackBridge(
                                    "authorizeM3WorldTimeCallbackWrite",
                                    new Class<?>[] {
                                        Object.class,
                                        String.class,
                                        String.class,
                                        long.class,
                                        long.class,
                                        String.class,
                                        String.class,
                                        String.class,
                                        long.class,
                                        long.class,
                                        long.class
                                    },
                                    server,
                                    callbackPending.worldId.toString(),
                                    callbackPending.epoch.toString(),
                                    callbackPending.sequence,
                                    1L,
                                    "minecraft:overworld",
                                    callbackId,
                                    fieldName,
                                    worldProperties.getTime(),
                                    worldProperties.getTimeOfDay(),
                                    value);
                    if (!(grant instanceof String encodedGrant)) {
                        throw new IllegalStateException("Rust returned no scheduled-event world-time grant");
                    }
                    M3WorldTimeCallbackTransaction transaction =
                            M3WorldTimeCallbackTransaction.decode(encodedGrant);
                    long before = field == WorldTimeField.GAME_TIME
                            ? worldProperties.getTime()
                            : worldProperties.getTimeOfDay();
                    if (!transaction.worldId().equals(callbackPending.worldId)
                            || !transaction.epoch().equals(callbackPending.epoch)
                            || transaction.sequence() != callbackPending.sequence
                            || transaction.operationSequence() != 1
                            || !transaction.dimension().equals("minecraft:overworld")
                            || !transaction.callbackId().equals(callbackId)
                            || transaction.field() != field
                            || transaction.before() != before
                            || transaction.after() != value
                            || !WORLD_TIME_WRITE_GUARD.prepareCallbackWrite(
                                    server,
                                    properties,
                                    transaction,
                                    guardedField,
                                    value,
                                    Thread.currentThread())) {
                        throw new IllegalStateException("Rust callback write grant did not match the live setter");
                    }
                    return WORLD_TIME_WRITE_GUARD.authorize(
                            properties, guardedField, value, Thread.currentThread());
                } catch (ReflectiveOperationException | RuntimeException error) {
                    rejectWorldTimeWriteBoundary(
                            callbackPending, worldProperties, "world-time-callback-write-rejected");
                    System.err.printf(
                            "RS_FABRIC_M3_WORLD_TIME_CALLBACK_WRITE_REJECTED sequence=%d reason=%s%n",
                            callbackPending.sequence,
                            String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '));
                    return false;
                }
            }
            String rejection = WORLD_TIME_WRITE_GUARD.rejection(server);
            if (sequence > 0) {
                M3WorldTimeSaveFence.reject(
                        server,
                        sequence,
                        rejection == null ? "unauthorized-world-time-write" : rejection);
            } else {
                M3WorldTimeSaveFence.reject(server, "unauthorized-world-time-write");
            }
            PendingTickInput pending = PENDING_TICK.get();
            if (pending != null && pending.server == server && pending.sequence == sequence) {
                pending.phase.fail();
            }
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_TIME_JAVA_WRITE_BLOCKED sequence=%d field=%s value=%d thread=%s%n",
                    sequence,
                    guardedField.name().toLowerCase(java.util.Locale.ROOT),
                    value,
                    Thread.currentThread().getName());
            server.stop(false);
        }
        return false;
    }

    /** Completes a scheduled-event write after the actual LevelProperties setter returns. */
    public static void completeWorldTimeCallbackWrite(Object properties, WorldTimeField field, long value) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null || !pending.rustOwnsTime("minecraft:overworld")) {
            return;
        }
        M3WorldTimeWriteGuard.Field guardedField = field == WorldTimeField.GAME_TIME
                ? M3WorldTimeWriteGuard.Field.GAME_TIME
                : M3WorldTimeWriteGuard.Field.DAY_TIME;
        M3WorldTimeCallbackTransaction transaction = WORLD_TIME_WRITE_GUARD.takeCompletedCallbackWrite(
                properties, guardedField, value, Thread.currentThread());
        if (transaction == null) {
            if (WORLD_TIME_WRITE_GUARD.rejected(pending.server, pending.sequence)) {
                pending.phase.fail();
                M3WorldTimeSaveFence.reject(
                        pending.server, pending.sequence, "world-time-callback-write-receipt-rejected");
                throw new IllegalStateException("scheduled-event world-time write receipt did not match");
            }
            return;
        }
        if (!(properties instanceof ServerWorldProperties worldProperties)) {
            WORLD_TIME_WRITE_GUARD.reject(
                    pending.server, pending.sequence, "world-time-callback-properties-type-rejected");
            pending.phase.fail();
            M3WorldTimeSaveFence.reject(
                    pending.server, pending.sequence, "world-time-callback-properties-type-rejected");
            pending.server.stop(false);
            throw new IllegalStateException("scheduled-event world-time properties changed type");
        }
        long observed = field == WorldTimeField.GAME_TIME
                ? worldProperties.getTime()
                : worldProperties.getTimeOfDay();
        boolean recorded = false;
        try {
            Object result = invokeWorldTimeCallbackBridge(
                    "recordM3WorldTimeCallbackWrite",
                    new Class<?>[] {Object.class, String.class, long.class},
                    pending.server,
                    transaction.encode(),
                    observed);
            recorded = Boolean.TRUE.equals(result)
                    && WORLD_TIME_WRITE_GUARD.commitCallbackWrite(properties, transaction, observed);
        } catch (ReflectiveOperationException | RuntimeException error) {
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_TIME_CALLBACK_WRITE_RECEIPT_FAILED sequence=%d error=%s%n",
                    pending.sequence,
                    String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '));
        }
        if (!recorded) {
            long before = transaction.before();
            boolean rolledBack = WORLD_TIME_WRITE_GUARD.rollbackCallbackWrite(
                    properties,
                    transaction,
                    () -> {
                        if (field == WorldTimeField.GAME_TIME) {
                            worldProperties.setTime(before);
                        } else {
                            worldProperties.setTimeOfDay(before);
                        }
                    });
            pending.phase.fail();
            M3WorldTimeSaveFence.reject(
                    pending.server, pending.sequence, "world-time-callback-write-receipt-rejected");
            pending.server.stop(false);
            throw new IllegalStateException(
                    "Rust rejected scheduled-event world-time receipt; rollback=" + rolledBack);
        }
        System.out.printf(
                "RS_FABRIC_M3_WORLD_TIME_CALLBACK_WRITE_COMMITTED sequence=%d operation=%d dimension=%s "
                        + "callback_id=%s field=%s before=%d after=%d idempotency_key=%s%n",
                transaction.sequence(),
                transaction.operationSequence(),
                transaction.dimension(),
                transaction.callbackId(),
                transaction.field() == WorldTimeField.GAME_TIME ? "game" : "day",
                transaction.before(),
                transaction.after(),
                transaction.idempotencyKey());
    }

    /** Opens the time-write scope only for the exact registered callback instance and event ID. */
    public static void runScheduledEventCallback(
            Object scheduledEvents,
            String eventId,
            Object callback,
            long callbackTime,
            Runnable invocation) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null || !pending.rustOwnsTime("minecraft:overworld")) {
            invocation.run();
            return;
        }
        boolean opened = WORLD_TIME_WRITE_GUARD.beginScheduledEventCallback(
                pending.server,
                scheduledEvents,
                pending.sequence,
                "minecraft:overworld",
                eventId,
                callback,
                callbackTime,
                Thread.currentThread());
        if (!opened) {
            if ("reentrant-scheduled-event-callback".equals(
                    WORLD_TIME_WRITE_GUARD.rejection(pending.server, pending.sequence))) {
                System.err.printf(
                        "RS_FABRIC_M3_WORLD_TIME_SCHEDULED_CALLBACK_REENTRY_REJECTED sequence=%d event=%s "
                                + "callback_time=%d%n",
                        pending.sequence,
                        String.valueOf(eventId).replace('\n', ' ').replace('\r', ' '),
                        callbackTime);
            }
            invocation.run();
            return;
        }
        boolean closed;
        try {
            invocation.run();
        } finally {
            closed = WORLD_TIME_WRITE_GUARD.endScheduledEventCallback(
                    pending.server, pending.sequence, Thread.currentThread());
        }
        if (!closed) {
            throw new IllegalStateException("exact scheduled-event callback scope did not close cleanly");
        }
    }

    private static boolean writeRustWorldTime(
            MinecraftServer server, ServerWorldProperties properties, WorldTimeField field, long value) {
        M3WorldTimeWriteGuard.Field guardedField = switch (field) {
            case GAME_TIME -> M3WorldTimeWriteGuard.Field.GAME_TIME;
            case DAY_TIME -> M3WorldTimeWriteGuard.Field.DAY_TIME;
        };
        return WORLD_TIME_WRITE_GUARD.writeFromRust(server, properties, guardedField, value, () -> {
            if (field == WorldTimeField.GAME_TIME) {
                properties.setTime(value);
            } else {
                properties.setTimeOfDay(value);
            }
        });
    }

    private static void rejectWorldTimeWriteBoundary(
            PendingTickInput pending, ServerWorldProperties properties, String reason) {
        WORLD_TIME_WRITE_GUARD.reject(pending.server, pending.sequence, reason);
        pending.phase.fail();
        M3WorldTimeSaveFence.reject(pending.server, pending.sequence, reason);
        System.err.printf(
                "RS_FABRIC_M3_WORLD_TIME_WRITE_BOUNDARY_REJECTED sequence=%d reason=%s game_time=%d day_time=%d%n",
                pending.sequence,
                reason,
                properties.getTime(),
                properties.getTimeOfDay());
        pending.server.stop(false);
    }

    public static void serverStopped(Object server) {
        WORLD_TIME_WRITE_GUARD.clear(server);
        M3PostAcknowledgedTickTasks.clear(server);
    }

    private sealed interface TickOperation permits MarkerFixtureTransaction, JavaWorldEmptyTick {}

    private record MarkerFixtureTransaction(
            M3TickTransaction transaction, BlockState expectedBeforeState, BlockState desiredState)
            implements TickOperation {}

    private enum JavaWorldEmptyTick implements TickOperation {
        INSTANCE
    }

    private static final class PendingTickInput {
        private final MinecraftServer server;
        private final ServerWorld world;
        private final TickOperation operation;
        private final long sequence;
        private final UUID worldId;
        private final UUID epoch;
        private final UUID idempotencyKey;
        private final M3TickPhaseState phase = new M3TickPhaseState();
        private final M3WorldTickDomainTrace.WorldSet worldDomainTrace;
        private final M3WorldDispatchTrace.State worldDispatchTrace;
        private final M3WorldOwnership worldOwnership;
        private final Set<ServerWorld> completedRustTimeWorlds =
                Collections.newSetFromMap(new IdentityHashMap<>());
        private ServerWorld activeWorldDomainWorld;
        private M3WorldTickDomainTrace.Domain activeWorldDomain;

        private PendingTickInput(
                MinecraftServer server,
                ServerWorld world,
                TickOperation operation,
                long sequence,
                M3WorldOwnership worldOwnership,
                UUID worldId,
                UUID epoch,
                UUID idempotencyKey) {
            this.server = server;
            this.world = world;
            this.operation = operation;
            this.sequence = sequence;
            this.worldOwnership = worldOwnership;
            this.worldId = worldId;
            this.epoch = epoch;
            this.idempotencyKey = idempotencyKey;
            this.worldDomainTrace = operation == JavaWorldEmptyTick.INSTANCE && worldOwnership != null
                    ? new M3WorldTickDomainTrace.WorldSet(server, sequence, worldOwnership)
                    : null;
            this.worldDispatchTrace = operation == JavaWorldEmptyTick.INSTANCE
                    ? new M3WorldDispatchTrace.State(server, sequence)
                    : null;
        }

        private boolean isJavaWorldEmptyTick() {
            return operation == JavaWorldEmptyTick.INSTANCE;
        }

        private boolean rustOwnsTime(String dimensionId) {
            M3WorldOwnership.Assignment assignment = worldOwnership == null
                    ? null
                    : worldOwnership.assignmentFor(dimensionId);
            return assignment != null && assignment.rustOwns(M3WorldTickDomainTrace.Domain.TIME);
        }

        private void markRustTimeComplete(ServerWorld currentWorld) {
            completedRustTimeWorlds.add(currentWorld);
        }

        private boolean rustTimeCompleted(ServerWorld currentWorld) {
            return completedRustTimeWorlds.contains(currentWorld);
        }

        private boolean isWorldTimeDomainActive(ServerWorld currentWorld) {
            return activeWorldDomainWorld == currentWorld
                    && activeWorldDomain == M3WorldTickDomainTrace.Domain.TIME;
        }
    }

    public enum WorldTimeAction {
        JAVA,
        RUST_APPLIED,
        REJECTED
    }

    private M3TickTransactionApplier() {}

    /**
     * Prepares the opt-in smoke fixture's marker in the live world-spawn chunk before its first
     * gated tick. Production transaction application still requires an already-loaded chunk and
     * never loads one on demand.
     */
    public static BlockPos prepareMarkerChunk(MinecraftServer server) {
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("M3 marker fixture must be prepared on the server thread");
        }
        ServerWorld world = server.getOverworld();
        if (world == null) {
            throw new IllegalStateException("M3 marker fixture has no overworld");
        }
        BlockPos position;
        if (Boolean.getBoolean(CROSS_TARGET_MARKER_PROBE)) {
            position = parseCrossTargetMarkerPosition(System.getProperty(CROSS_TARGET_MARKER_POSITION));
        } else {
            BlockPos spawn = world.getSpawnPos();
            position = new BlockPos(spawn.getX(), 80, spawn.getZ());
            if (position.getX() == 0 && position.getZ() == 0) {
                position = position.add(1, 0, 0);
            }
        }
        persistencePosition = null;
        if (!world.isInBuildLimit(position) || !world.getWorldBorder().contains(position)) {
            throw new IllegalStateException("M3 marker fixture position is outside the overworld build bounds");
        }
        if (Boolean.getBoolean(CROSS_TARGET_MARKER_PROBE)) {
            // This storage-only fixture deliberately writes to a distant MCA region. Keep its
            // chunk ticket stable across the crash/restart boundary instead of letting spawn
            // view-distance churn an unrelated target chunk during the tick-gate shutdown.
            ChunkPos crossTargetChunk = new ChunkPos(position);
            world.getChunkManager().setChunkForced(crossTargetChunk, true);
            System.out.printf(
                    "RS_FABRIC_M3_CROSS_TARGET_MARKER_FORCED chunk_x=%d chunk_z=%d%n",
                    crossTargetChunk.x,
                    crossTargetChunk.z);
        }
        world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        if (!world.isChunkLoaded(position)) {
            throw new IllegalStateException("M3 marker fixture chunk failed to load before the first tick");
        }
        markerPosition = position;
        System.out.printf(
                "RS_FABRIC_M3_MARKER_CHUNK_PREPARED chunk_x=%d chunk_z=%d position=%s loaded=true%n",
                position.getX() >> 4,
                position.getZ() >> 4,
                position);

        String persistenceMode = System.getProperty(PLAYER_PERSISTENCE_PROBE, "");
        if (persistenceMode.equals("seed")) {
            reportExpectedPersistenceItem();
            BlockPos savedBlockPosition = persistenceProbePosition(position);
            if (!world.isChunkLoaded(savedBlockPosition)) {
                throw new IllegalStateException("M3 persistence seed marker chunk is not loaded");
            }
            BlockState previous = world.getBlockState(savedBlockPosition);
            if (previous.isOf(Blocks.GLASS)
                    || !world.setBlockState(savedBlockPosition, Blocks.GLASS.getDefaultState(), 3)
                    || !world.getBlockState(savedBlockPosition).isOf(Blocks.GLASS)) {
                throw new IllegalStateException("M3 persistence seed did not change the live marker to glass");
            }
            persistencePosition = savedBlockPosition;
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_PERSISTENCE_PROBE phase=seed position=%s previous=%s "
                            + "block=minecraft:glass state_id=%d changed=true%n",
                    savedBlockPosition,
                    previous.getBlock(),
                    Block.STATE_IDS.getRawId(Blocks.GLASS.getDefaultState()));
        } else if (persistenceMode.equals("reload")) {
            reportExpectedPersistenceItem();
            BlockPos expectedPosition = parsePersistencePosition(System.getProperty(PLAYER_PERSISTENCE_POSITION));
            if (position.equals(expectedPosition)) {
                throw new IllegalStateException("M3 persistence marker must not overlap the tick transaction position");
            }
            if ((position.getX() >> 4) != (expectedPosition.getX() >> 4)
                    || (position.getZ() >> 4) != (expectedPosition.getZ() >> 4)) {
                throw new IllegalStateException("M3 persistence marker must remain in the prepared live chunk");
            }
            persistencePosition = expectedPosition;
            if (!world.isChunkLoaded(expectedPosition)) {
                throw new IllegalStateException("M3 persistence reload marker chunk is not loaded");
            }
            if (!expectedPosition.equals(persistenceProbePosition(position))) {
                throw new IllegalStateException(
                        "M3 persistence reload position changed across restart: expected="
                                + persistenceProbePosition(position) + " actual=" + expectedPosition);
            }
            BlockState loaded = world.getBlockState(expectedPosition);
            if (!loaded.isOf(Blocks.GLASS)) {
                throw new IllegalStateException(
                        "M3 persistence reload did not load the saved glass state: position="
                                + expectedPosition + " actual=" + loaded);
            }
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_PERSISTENCE_PROBE phase=reload position=%s "
                            + "block=minecraft:glass state_id=%d loaded=true write=false%n",
                    expectedPosition,
                    Block.STATE_IDS.getRawId(loaded));
        } else if (!persistenceMode.isEmpty()) {
            throw new IllegalStateException("unknown M3 player-persistence probe mode: " + persistenceMode);
        }

        interactionPosition = null;
        interactionPrimaryPosition = null;
        interactionCrossTargetPosition = null;
        interactionCrossTargetStep = 0;
        reportPlayerInteractionExpectedBlockStates();
        return position;
    }

    private static BlockPos parseCrossTargetMarkerPosition(String value) {
        if (value == null) {
            throw new IllegalStateException("M3 cross-target marker probe has no exact x,y,z position");
        }
        String[] coordinates = value.split(",", -1);
        if (coordinates.length != 3) {
            throw new IllegalStateException("M3 cross-target marker position must be an x,y,z triplet");
        }
        try {
            return new BlockPos(
                    Integer.parseInt(coordinates[0]),
                    Integer.parseInt(coordinates[1]),
                    Integer.parseInt(coordinates[2]));
        } catch (NumberFormatException error) {
            throw new IllegalStateException("M3 cross-target marker contains a non-integer coordinate", error);
        }
    }

    /** Reports registry IDs needed before a Rust-bound player can be opened by the smoke client. */
    static void reportPlayerInteractionExpectedBlockStates() {
        String persistenceMode = System.getProperty(PLAYER_PERSISTENCE_PROBE, "");
        if (Boolean.getBoolean("rsfabric.m3.playerInteractionProbe") || !persistenceMode.isEmpty()) {
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_STATE block=minecraft:glass state_id=%d%n",
                    Block.STATE_IDS.getRawId(Blocks.GLASS.getDefaultState()));
        }
        if (Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")) {
            BlockState resultState = Boolean.getBoolean("rsfabric.m3.playerFabricModMutationProbe")
                    ? Blocks.GOLD_BLOCK.getDefaultState()
                    : Blocks.AIR.getDefaultState();
            String resultBlockId = Registries.BLOCK.getId(resultState.getBlock()).toString();
            int resultStateId = Block.STATE_IDS.getRawId(resultState);
            if (("minecraft:air".equals(resultBlockId) && resultStateId != 0)
                    || ("minecraft:gold_block".equals(resultBlockId) && resultStateId <= 0)) {
                throw new IllegalStateException("M3 durable player-action result state ID is not canonical");
            }
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT block=%s state_id=%d%n",
                    resultBlockId,
                    resultStateId);
        } else if (Boolean.getBoolean("rsfabric.m3.playerFabricModMutationProbe")) {
            int resultStateId = Block.STATE_IDS.getRawId(Blocks.GOLD_BLOCK.getDefaultState());
            if (resultStateId <= 0) {
                throw new IllegalStateException("M3 Fabric Mod result block has an invalid registry state ID");
            }
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_RESULT block=minecraft:gold_block state_id=%d%n",
                    resultStateId);
        }
    }

    /** Encodes the exact ordered loaded dimensions before Rust admits this tick. */
    public static String loadedWorldSnapshot(MinecraftServer server) {
        return M3WorldOwnership.encodeLoadedWorldSnapshot(loadedWorldDimensions(server));
    }

    private static List<String> loadedWorldDimensions(MinecraftServer server) {
        if (server == null || !server.isOnThread()) {
            throw new IllegalArgumentException("M3 loaded-world snapshot requires the live server thread");
        }
        List<String> dimensions = new ArrayList<>();
        for (ServerWorld world : server.getWorlds()) {
            if (world == null || world.getServer() != server || world.getRegistryKey() == null) {
                throw new IllegalArgumentException("M3 loaded-world snapshot contains an invalid world object");
            }
            if (dimensions.size() == M3WorldOwnership.MAX_LOADED_WORLDS) {
                throw new IllegalArgumentException("M3 loaded-world snapshot exceeds its world-count bound");
            }
            dimensions.add(world.getRegistryKey().getValue().toString());
        }
        return List.copyOf(dimensions);
    }

    private static void reportExpectedPersistenceItem() {
        int itemId = Registries.ITEM.getRawId(Items.DIAMOND);
        if (itemId < 0) {
            throw new IllegalStateException("M3 persistence diamond is absent from the live item registry");
        }
        int packetId = M3PlayerPersistenceProbe.inventoryPacketId();
        if (packetId < 0) {
            throw new IllegalStateException("M3 InventoryS2CPacket is absent from the clientbound PLAY registry");
        }
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_PERSISTENCE_EXPECTED_DIAMOND packet_id=%d item_id=%d count=3 "
                        + "inventory_slot=0 screen_slot=36%n",
                packetId,
                itemId);
    }

    public static void publishPlayerPersistenceProbe(MinecraftServer server, ServerPlayerEntity player) {
        String persistenceMode = System.getProperty(PLAYER_PERSISTENCE_PROBE, "");
        // The installed-player callback profile verifies playerdata independently and does not
        // prepare the legacy glass-marker chunk. Only the seed/reload marker profiles own this
        // client update; treating any non-empty persistence mode as a marker probe dereferences
        // an unprepared fixture during inventory-callback reload.
        if (!persistenceMode.equals("seed") && !persistenceMode.equals("reload")) {
            return;
        }
        if (server == null
                || player == null
                || !server.isOnThread()
                || player.getWorld() != server.getOverworld()
                || player.networkHandler == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player) {
            throw new IllegalStateException("M3 persistence update requires the exact live Rust-bound player");
        }
        BlockPos position = persistencePosition;
        ServerWorld world = server.getOverworld();
        if (position == null || !world.isChunkLoaded(position)) {
            throw new IllegalStateException("M3 persistence update marker chunk is not loaded");
        }
        BlockState state = world.getBlockState(position);
        if (!state.isOf(Blocks.GLASS)) {
            throw new IllegalStateException("M3 persistence update no longer matches the Java world state");
        }
        player.networkHandler.sendPacket(new BlockUpdateS2CPacket(position, state));
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_PERSISTENCE_CLIENT_UPDATE_SENT phase=%s position=%s "
                        + "block=minecraft:glass state_id=%d exact_world_state=true exact_player=true%n",
                persistenceMode,
                position,
                Block.STATE_IDS.getRawId(state));
    }

    private static BlockPos parsePersistencePosition(String value) {
        if (value == null) {
            throw new IllegalStateException("M3 persistence reload position is missing");
        }
        String[] coordinates = value.split(",", -1);
        if (coordinates.length != 3) {
            throw new IllegalStateException("M3 persistence reload position must be an x,y,z triplet");
        }
        try {
            return new BlockPos(
                    Integer.parseInt(coordinates[0]),
                    Integer.parseInt(coordinates[1]),
                    Integer.parseInt(coordinates[2]));
        } catch (NumberFormatException error) {
            throw new IllegalStateException("M3 persistence reload position contains a non-integer", error);
        }
    }

    static BlockPos parsePlayerActionPersistencePosition(String value) {
        if (value == null) {
            throw new IllegalStateException("M3 player-action persistence reload position is missing");
        }
        String[] coordinates = value.split(",", -1);
        if (coordinates.length != 3) {
            throw new IllegalStateException("M3 player-action persistence position must be an x,y,z triplet");
        }
        try {
            int x = Integer.parseInt(coordinates[0]);
            int y = Integer.parseInt(coordinates[1]);
            int z = Integer.parseInt(coordinates[2]);
            if (x < -30_000_000 || x > 30_000_000 || y < -64 || y > 319 || z < -30_000_000 || z > 30_000_000) {
                throw new IllegalStateException("M3 player-action persistence position is outside world bounds");
            }
            return new BlockPos(x, y, z);
        } catch (NumberFormatException error) {
            throw new IllegalStateException("M3 player-action persistence position contains a non-integer", error);
        }
    }

    static BlockPos persistenceProbePosition(BlockPos markerPosition) {
        int localX = markerPosition.getX() & 15;
        return markerPosition.add(localX <= 13 ? 2 : -2, 0, 0);
    }

    /** Places the opt-in interaction fixture relative to the exact Java player's actual view. */
    public static void preparePlayerInteractionTarget(MinecraftServer server, ServerPlayerEntity player) {
        String persistenceMode = System.getProperty(PLAYER_ACTION_PERSISTENCE_PROBE, "");
        boolean crossTargetProbe = Boolean.getBoolean(PLAYER_ACTION_CROSS_TARGET_PROBE);
        boolean sameCellJavaFallbackProbe = Boolean.getBoolean(PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE);
        boolean crossTargetFixtureProbe = Boolean.getBoolean(PLAYER_ACTION_CROSS_TARGET_FIXTURE_PROBE);
        boolean distinctSessionProbe = Boolean.getBoolean(PLAYER_ACTION_DISTINCT_SESSION_PROBE);
        boolean concurrentActionStartOverlapProbe = "1".equals(System.getenv(TEST_CONCURRENT_ACTION_START_OVERLAP));
        boolean interactionProbe = Boolean.getBoolean("rsfabric.m3.playerInteractionProbe");
        String configuredActionDimension = System.getProperty(PLAYER_ACTION_DIMENSION);
        if (!interactionProbe && persistenceMode.isEmpty()) {
            if (configuredActionDimension != null) {
                throw new IllegalStateException("M3 player-action dimension is restricted to an admitted test profile");
            }
            return;
        }
        if (!persistenceMode.isEmpty()
                && !persistenceMode.equals("prepare")
                && !persistenceMode.equals("seed")
                && !persistenceMode.equals("reload")
                && !persistenceMode.equals("reload-glass")
                && !persistenceMode.equals("reload-glass-readback")
                && !persistenceMode.equals("reload-air")
                && !persistenceMode.equals("reload-air-readback")
                && !persistenceMode.equals("reload-gold")
                && !persistenceMode.equals("reload-gold-readback")
                && !persistenceMode.equals("reload-stone")
                && !persistenceMode.equals("reload-next-rust")
                && !persistenceMode.equals("reload-java-fallback-write")
                && !persistenceMode.equals("reload-java-fallback")
                && !persistenceMode.equals("reload-java-fallback-final")) {
            throw new IllegalStateException(
                    "unknown M3 player-action persistence probe phase (prepare, seed, reload, "
                            + "reload-glass, reload-glass-readback, reload-air, reload-air-readback, reload-gold, "
                            + "reload-gold-readback, reload-stone, reload-next-rust, "
                            + "reload-java-fallback-write, reload-java-fallback, "
                            + "reload-java-fallback-final): " + persistenceMode);
        }
        if (persistenceMode.equals("seed") && !interactionProbe) {
            throw new IllegalStateException("M3 player-action persistence requires the interaction probe");
        }
        boolean sequentialActionProbe = persistenceMode.isEmpty() && interactionProbe && !sameCellJavaFallbackProbe;
        String configuredPreparePosition = System.getProperty(PLAYER_ACTION_PERSISTENCE_PREPARE_POSITION, "");
        boolean crossTargetReloadProbe =
                persistenceMode.equals("reload")
                        || persistenceMode.equals("reload-air")
                        || persistenceMode.equals("reload-gold");
        String actionDimension = configuredActionDimension == null
                ? M3WorldDimension.OVERWORLD
                : configuredActionDimension;
        boolean durableEndTravelAction = sequentialActionProbe
                && M3WorldDimension.END.equals(actionDimension)
                && M3DimensionTravelProbe.isDurableEndActionProfile();
        boolean durableDimensionActionSequence = sequentialActionProbe
                && M3DimensionTravelProbe.isDurableDimensionActionSequenceProfile();
        boolean durableEndGoldRecovery = isDurableEndGoldRecoveryProfile(
                persistenceMode,
                actionDimension,
                Boolean.getBoolean(PLAYER_ACTION_DURABLE_RECOVERY));
        boolean dimensionActionPreparePosition = sequentialActionProbe
                && (crossTargetProbe || durableEndTravelAction || durableDimensionActionSequence)
                && (M3WorldDimension.END.equals(actionDimension) || durableDimensionActionSequence)
                && Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                && Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe");
        if (!configuredPreparePosition.isEmpty()
                && !persistenceMode.equals("prepare")
                && !dimensionActionPreparePosition) {
            throw new IllegalStateException(
                    "M3 player-action persistence prepare position requires prepare mode or the exact durable End action fixture");
        }
        if (!M3WorldDimension.isSupported(actionDimension)
                || (!M3WorldDimension.OVERWORLD.equals(actionDimension)
                        && !((crossTargetProbe
                                        && (sequentialActionProbe || crossTargetReloadProbe)
                                        && (!sequentialActionProbe
                                                || (Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                                                        && Boolean.getBoolean(
                                                                "rsfabric.m3.playerActionTransactionProbe")))
                                        && (!crossTargetReloadProbe
                                                || Boolean.getBoolean(PLAYER_ACTION_DURABLE_RECOVERY)))
                                || (durableEndTravelAction
                                        && Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                                        && Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe"))
                                || (durableDimensionActionSequence
                                        && Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                                        && Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe"))
                                || durableEndGoldRecovery))) {
            throw new IllegalStateException(
                    "M3 non-Overworld player actions require the exact durable sequential Nether/End test profile");
        }
        if (crossTargetProbe
                && !sequentialActionProbe
                && !sameCellJavaFallbackProbe
                && !persistenceMode.equals("seed")
                && !crossTargetReloadProbe) {
            throw new IllegalStateException(
                    "M3 cross-target player-action probe is valid only for the durable action, seed, and reload modes");
        }
        if (crossTargetProbe
                && !crossTargetReloadProbe
                && !Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")) {
            throw new IllegalStateException(
                    "M3 cross-target player-action and seed probes require durable receipts");
        }
        if (crossTargetProbe
                && sequentialActionProbe
                && !Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe")) {
            throw new IllegalStateException(
                    "M3 cross-target action requires the Rust player-action transaction probe");
        }
        if (sameCellJavaFallbackProbe
                && (!crossTargetProbe
                        || !interactionProbe
                        || !persistenceMode.isEmpty()
                        || !Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                        || !Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe"))) {
            throw new IllegalStateException(
                    "M3 same-cell Java fallback requires the exact durable cross-target action probe");
        }
        if (crossTargetProbe
                && persistenceMode.equals("seed")
                && !Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe")) {
            throw new IllegalStateException(
                    "M3 cross-target seed requires the Rust player-action transaction probe");
        }
        if (crossTargetFixtureProbe
                && !persistenceMode.equals("prepare")
                && !persistenceMode.equals("seed")
                && !crossTargetReloadProbe) {
            throw new IllegalStateException(
                    "M3 cross-target fixture probe is valid only for prepare, seed, and reload modes");
        }
        if (crossTargetFixtureProbe
                && !crossTargetReloadProbe
                && !Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")) {
            throw new IllegalStateException(
                    "M3 cross-target fixture probe requires the durable player-action persistence probe");
        }
        ServerWorld world = M3WorldDimension.resolve(server, actionDimension);
        if (server == null
                || world == null
                || player == null
                || !server.isOnThread()
                || player.networkHandler == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player) {
            throw new IllegalStateException(
                    "M3 player-interaction target requires the exact live Rust-bound player and supported dimension");
        }
        if (M3DimensionTravelProbe.deferPlayerActionPreparationUntilEnd(player, actionDimension)) {
            return;
        }
        if (player.getWorld() != world) {
            player.teleport(world, player.getX(), player.getY(), player.getZ(), player.getYaw(), player.getPitch());
        }
        if (player.getWorld() != world
                || server.getPlayerManager().getPlayer(player.getUuid()) != player) {
            throw new IllegalStateException(
                    "M3 test player could not enter its exact dimension while retaining the Rust-bound player object");
        }
        if (!M3WorldDimension.OVERWORLD.equals(actionDimension)) {
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_BOUND dimension=%s exact_server_world=true "
                            + "exact_player=true rust_session_retained=true test_profile=true%n",
                    actionDimension);
        }
        if (distinctSessionProbe) {
            if (!persistenceMode.equals("seed")
                    || !crossTargetProbe
                    || !interactionProbe
                    || !Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe")
                    || !Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")) {
                throw new IllegalStateException(
                        "M3 distinct-session fixture requires the isolated durable cross-target seed profile");
            }
            DistinctSessionPlayerView firstSessionView = DISTINCT_SESSION_PLAYER_VIEWS.get(server);
            boolean secondSessionView = firstSessionView != null
                    && !firstSessionView.playerUuid().equals(player.getUuid());
            if ((interactionCrossTargetStep == 0 || interactionCrossTargetStep == 1)
                    && secondSessionView
                    && interactionPrimaryPosition != null
                    && interactionCrossTargetPosition != null) {
                BlockPos primary = interactionPrimaryPosition.toImmutable();
                BlockPos secondary = interactionCrossTargetPosition.toImmutable();
                BlockState expectedPrimaryState = interactionCrossTargetStep == 0
                        ? Blocks.GLASS.getDefaultState()
                        : Boolean.getBoolean("rsfabric.m3.playerFabricModMutationProbe")
                                ? Blocks.GOLD_BLOCK.getDefaultState()
                                : Blocks.AIR.getDefaultState();
                if (Boolean.getBoolean("rsfabric.m3.playerFabricModMutationProbe")) {
                    repositionDistinctSessionForFabricMutation(
                            world, player, primary, secondary, firstSessionView);
                } else {
                    restoreDistinctSessionView(world, player, primary, firstSessionView);
                }
                BlockState primaryState = world.getBlockState(primary);
                if (!world.isChunkLoaded(primary)
                        || !world.isChunkLoaded(secondary)
                        || !primaryState.equals(expectedPrimaryState)
                        || !world.getBlockState(secondary).isOf(Blocks.GLASS)
                        || !playerActionForwardTarget(player, primary).equals(secondary)) {
                    throw new IllegalStateException(
                            "M3 second-session target does not match the committed primary and adjacent Glass cells: "
                                    + "primary=" + primary + " primary_state=" + primaryState
                                    + " secondary=" + secondary + " secondary_state=" + world.getBlockState(secondary));
                }
                interactionPosition = secondary;
                BlockState secondaryState = world.getBlockState(secondary);
                player.networkHandler.sendPacket(new BlockUpdateS2CPacket(primary, primaryState));
                player.networkHandler.sendPacket(new BlockUpdateS2CPacket(secondary, secondaryState));
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_DISTINCT_SESSION_TARGET_READY "
                                + "primary_position=%s primary_block=%s primary_state_id=%d secondary_position=%s "
                                + "secondary_block=minecraft:glass secondary_state_id=%d step=%d "
                                + "loaded=true view_match=true exact_player=true player_uuid=%s%n",
                        primary,
                        Registries.BLOCK.getId(primaryState.getBlock()),
                        Block.STATE_IDS.getRawId(primaryState),
                        secondary,
                        Block.STATE_IDS.getRawId(secondaryState),
                        interactionCrossTargetStep,
                        player.getUuid());
                return;
            }
            if (interactionCrossTargetStep != 0) {
                throw new IllegalStateException(
                        "M3 distinct-session fixture was admitted outside its exact second-action step: "
                                + interactionCrossTargetStep);
            }
        }
        if (shouldRetainPlayerInteractionTarget(interactionProbe, persistenceMode, interactionPosition)) {
            BlockPos retainedTarget = interactionPosition.toImmutable();
            world.getChunk(retainedTarget.getX() >> 4, retainedTarget.getZ() >> 4);
            if (!world.isChunkLoaded(retainedTarget)
                    || !world.isInBuildLimit(retainedTarget)
                    || !world.getWorldBorder().contains(retainedTarget)) {
                throw new IllegalStateException("M3 reconnect target is not a loaded in-bounds world cell");
            }
            BlockState retainedState = world.getBlockState(retainedTarget);
            if (concurrentActionStartOverlapProbe) {
                ConcurrentActionStartPlayerView firstView = CONCURRENT_ACTION_START_PLAYER_VIEWS.get(server);
                if (firstView == null || firstView.playerUuid().equals(player.getUuid())) {
                    throw new IllegalStateException(
                            "M3 concurrent-action probe requires one distinct first-player view before the second player joins");
                }
                player.networkHandler.requestTeleport(
                        firstView.x(),
                        firstView.y(),
                        firstView.z(),
                        firstView.yaw(),
                        firstView.pitch());
                player.setHeadYaw(firstView.headYaw());
                player.setBodyYaw(firstView.bodyYaw());
                player.prevHeadYaw = firstView.headYaw();
                player.prevBodyYaw = firstView.bodyYaw();
                world.getChunkManager().updatePosition(player);
                System.out.printf(
                        "RS_FABRIC_M3_CONCURRENT_ACTION_PLAYER_VIEW_ALIGNED first_uuid=%s second_uuid=%s "
                                + "position=%.3f,%.3f,%.3f yaw=%.3f pitch=%.3f exact_target=%s%n",
                        firstView.playerUuid(),
                        player.getUuid(),
                        firstView.x(),
                        firstView.y(),
                        firstView.z(),
                        firstView.yaw(),
                        firstView.pitch(),
                        retainedTarget);
            }
            interactionPrimaryPosition = retainedTarget;
            interactionCrossTargetPosition = null;
            interactionCrossTargetStep = 0;
            player.networkHandler.sendPacket(new BlockUpdateS2CPacket(retainedTarget, retainedState));
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_INTERACTION_TARGET_RETAINED position=%s block=%s state_id=%d "
                            + "loaded=true write=false exact_player=true player_uuid=%s%n",
                    retainedTarget,
                    Registries.BLOCK.getId(retainedState.getBlock()),
                    Block.STATE_IDS.getRawId(retainedState),
                    player.getUuid());
            return;
        }
        interactionPrimaryPosition = null;
        interactionCrossTargetPosition = null;
        interactionCrossTargetStep = 0;
        boolean prepareSafePlayerActionView = persistenceMode.equals("prepare")
                || (sequentialActionProbe
                        && (crossTargetProbe || durableEndTravelAction || durableDimensionActionSequence));
        BlockPos preparedViewTarget = null;
        if (prepareSafePlayerActionView) {
            preparedViewTarget = prepareAirPlayerActionView(
                    world,
                    player,
                    configuredPreparePosition,
                    sequentialActionProbe && crossTargetProbe);
        } else if (crossTargetFixtureProbe) {
            // Re-publish the saved authoritative orientation so the protocol client can
            // derive the same exact target after the player's normal persistence reload.
            player.networkHandler.requestTeleport(
                    player.getX(), player.getY(), player.getZ(), player.getYaw(), player.getPitch());
        }
        Vec3d eye = player.getEyePos();
        // The safe action fixture has just applied an absolute cardinal server teleport. Use
        // that selected cardinal explicitly instead of the player's pre-teleport view.
        Vec3d look = prepareSafePlayerActionView ? cardinalLook(player.getYaw()) : player.getRotationVec(1.0F);
        BlockPos viewTarget;
        if (prepareSafePlayerActionView) {
            // Preparation explicitly selected a loaded, empty near-view cell. Persist the
            // baseline there so the real protocol client, server raycast, and later action
            // all refer to the same exact target.
            viewTarget = preparedViewTarget;
        } else {
            // Select the exact first solid block the server will raycast. Flooring a nearby
            // point along the look vector can choose the cell behind terrain when the player
            // stands near a block boundary.
            Vec3d viewRayEnd = eye.add(look.multiply(4.5));
            var viewHit = world.raycast(new RaycastContext(
                    eye,
                    viewRayEnd,
                    RaycastContext.ShapeType.OUTLINE,
                    RaycastContext.FluidHandling.NONE,
                    player));
            viewTarget = viewHit.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK
                    ? viewHit.getBlockPos()
                    : BlockPos.ofFloored(viewRayEnd);
        }
        boolean restartingSavedWorld = persistenceMode.equals("seed") || persistenceMode.startsWith("reload");
        BlockPos target = restartingSavedWorld
                ? parsePlayerActionPersistencePosition(System.getProperty(PLAYER_ACTION_PERSISTENCE_POSITION))
                : viewTarget;
        boolean javaFallbackFixture = persistenceMode.equals("reload-java-fallback-write")
                || persistenceMode.equals("reload-java-fallback")
                || persistenceMode.equals("reload-java-fallback-final");
        boolean allowInitialCrashRecoveryViewReset =
                Boolean.getBoolean(PLAYER_ACTION_PERSISTENCE_INITIAL_CRASH_VIEW_RESET);
        if (allowInitialCrashRecoveryViewReset
                && !playerActionPersistenceInitialCrashViewResetAllowed(persistenceMode)) {
            throw new IllegalStateException(
                    "M3 initial-crash recovery view reset is valid only for reload-next-rust");
        }
        boolean worldReadbackWithoutPlayerView = playerActionPersistenceViewMatchIsOptional(
                persistenceMode, allowInitialCrashRecoveryViewReset);
        if (restartingSavedWorld
                && !target.equals(viewTarget)
                && !javaFallbackFixture
                && !worldReadbackWithoutPlayerView) {
            throw new IllegalStateException(
                    "M3 player-action persistence target no longer matches the persisted player view: saved="
                            + target + " view=" + viewTarget);
        }
        world.getChunk(target.getX() >> 4, target.getZ() >> 4);
        if (!world.isChunkLoaded(target)) {
            throw new IllegalStateException("M3 player-interaction target chunk failed to load");
        }
        if (!world.isInBuildLimit(target) || !world.getWorldBorder().contains(target)) {
            throw new IllegalStateException("M3 player-interaction target is outside its dimension bounds");
        }
        if (persistenceMode.startsWith("reload")) {
            BlockState loaded = world.getBlockState(target);
            BlockState expected = switch (playerActionPersistenceExpectedBlockId(persistenceMode)) {
                case "minecraft:glass" -> Blocks.GLASS.getDefaultState();
                case "minecraft:gold_block" -> Blocks.GOLD_BLOCK.getDefaultState();
                case "minecraft:stone" -> Blocks.STONE.getDefaultState();
                case "minecraft:air" -> Blocks.AIR.getDefaultState();
                default -> throw new IllegalStateException("unknown M3 player-action reload block");
            };
            if (!loaded.equals(expected)) {
                throw new IllegalStateException(
                        "M3 player-action persistence reload did not load its exact saved state: position="
                                + target + " expected=" + expected + " actual=" + loaded);
            }
            interactionPosition = target;
            interactionPrimaryPosition = target;
            interactionCrossTargetPosition = null;
            interactionCrossTargetStep = 0;
            M3EntitySaveQuarantineProbe.verifyBaselineAfterRestart(world, target);
            BlockState updateState = loaded;
            if (persistenceMode.equals("reload-java-fallback-write")) {
                InitialCrashJavaFallbackFixture fixture =
                        new InitialCrashJavaFallbackFixture(player, target.toImmutable());
                InitialCrashJavaFallbackFixture previous =
                        INITIAL_CRASH_JAVA_FALLBACK_FIXTURES.putIfAbsent(server, fixture);
                if (previous != null) {
                    throw new IllegalStateException("M3 initial-crash Java-fallback fixture is already pending");
                }
                System.out.printf(
                        "RS_FABRIC_M3_INITIAL_CRASH_JAVA_FALLBACK_QUEUED position=%s "
                                + "after_tick_ack=true before_write=true exact_player=true%n",
                        target);
            } else {
                if (persistenceMode.equals("reload-java-fallback")) {
                    if (M3WorldCommitPersistentState.rustWorldAuthorityAvailable(server)
                            || M3WorldCommitPersistentState.hasTrackedWorldAuthorityCellsFast(server)
                            || !updateState.isOf(Blocks.STONE)) {
                        throw new IllegalStateException(
                                "M3 Java-fallback restart restored Rust authority or lost the exact Java block");
                    }
                    System.out.printf(
                            "RS_FABRIC_M3_INITIAL_CRASH_JAVA_FALLBACK_RELOADED position=%s "
                                    + "block=minecraft:stone state_id=%d checkpoint_empty=true "
                                    + "rust_authority_available=false loaded=true exact_player=true%n",
                            target,
                            Block.STATE_IDS.getRawId(updateState));
                    M3WorldCommitPersistentState.Snapshot receipt =
                            M3WorldCommitPersistentState.committedSnapshotForTest(server);
                    if (receipt == null || receipt.revision() != 2
                            || !"minecraft:air".equals(receipt.afterBlockId())) {
                        throw new IllegalStateException(
                                "M3 Java-owned next action lacks its exact committed revision-two receipt");
                    }
                    BlockPos receiptPosition = new BlockPos(receipt.x(), receipt.y(), receipt.z());
                    InitialCrashRecoveryFixture fixture = prepareInitialCrashRecoveryTarget(
                            world, player, receiptPosition, target);
                    JavaOwnedNextActionFixture nextActionFixture = new JavaOwnedNextActionFixture(
                            player, fixture.receiptTarget(), fixture.target());
                    JavaOwnedNextActionFixture previous = JAVA_OWNED_NEXT_ACTION_FIXTURES.putIfAbsent(
                            server, nextActionFixture);
                    if (previous != null) {
                        throw new IllegalStateException("M3 Java-owned next-action fixture is already pending");
                    }
                    System.out.printf(
                            "RS_FABRIC_M3_JAVA_OWNER_NEXT_ACTION_QUEUED receipt_revision=2 position=%s "
                                    + "after_tick_ack=true exact_player=true player_uuid=%s%n",
                            fixture.target(),
                            player.getUuid());
                } else if (persistenceMode.equals("reload-java-fallback-final")) {
                    M3WorldCommitPersistentState.Snapshot receipt =
                            M3WorldCommitPersistentState.committedSnapshotForTest(server);
                    if (!M3WorldCommitPersistentState.hasJavaOwnedDurableReceiptForTest(server, 3)
                            || receipt == null
                            || !"minecraft:air".equals(receipt.afterBlockId())) {
                        throw new IllegalStateException(
                                "M3 final Java-owned restart did not retain the durable revision-three receipt");
                    }
                    BlockPos committedPosition = new BlockPos(receipt.x(), receipt.y(), receipt.z());
                    world.getChunk(committedPosition.getX() >> 4, committedPosition.getZ() >> 4);
                    BlockState committedState = world.getBlockState(committedPosition);
                    if (!world.isChunkLoaded(committedPosition) || !committedState.isAir()) {
                        throw new IllegalStateException(
                                "M3 final Java-owned restart lost the exact revision-three Air state");
                    }
                    player.networkHandler.sendPacket(new BlockUpdateS2CPacket(committedPosition, committedState));
                    System.out.printf(
                            "RS_FABRIC_M3_JAVA_OWNER_NEXT_REVISION_RELOADED revision=3 position=%s "
                                    + "block=minecraft:air state_id=0 checkpoint_empty=true "
                                    + "rust_authority_available=false loaded=true exact_player=true%n",
                            committedPosition);
                }
                player.networkHandler.sendPacket(new BlockUpdateS2CPacket(target, updateState));
            }
            if (crossTargetProbe) {
                BlockPos crossTarget = playerActionForwardTarget(player, target);
                BlockPos expectedCrossTarget = parsePlayerActionPersistencePosition(
                        System.getProperty(PLAYER_ACTION_CROSS_TARGET_POSITION));
                if (!crossTarget.equals(expectedCrossTarget)) {
                    throw new IllegalStateException(
                            "M3 cross-target reload position changed from its seed: saved="
                                    + expectedCrossTarget + " view=" + crossTarget);
                }
                BlockState crossLoaded = world.getBlockState(crossTarget);
                boolean runtimeDisableHandoffProbe = Boolean.getBoolean(
                        "rsfabric.m3.playerActionRuntimeDisableHandoffProbe");
                boolean handoffFailureReloadProbe = Boolean.getBoolean(
                        "rsfabric.m3.playerActionHandoffFailureReloadProbe");
                boolean expectGoldCallbackResult = Boolean.getBoolean(
                        "rsfabric.m3.playerActionCrossTargetExpectGold");
                if (expectGoldCallbackResult && (runtimeDisableHandoffProbe || handoffFailureReloadProbe)) {
                    throw new IllegalStateException(
                            "M3 cross-target Gold reload conflicts with a Java-owner handoff probe");
                }
                BlockState expectedCrossState = runtimeDisableHandoffProbe
                        ? Blocks.STONE.getDefaultState()
                        : expectGoldCallbackResult
                                ? Blocks.GOLD_BLOCK.getDefaultState()
                        : Blocks.AIR.getDefaultState();
                if (!crossLoaded.equals(expectedCrossState)) {
                    throw new IllegalStateException(
                            "M3 cross-target persistence reload did not load its exact saved state: position="
                                    + crossTarget + " expected=" + expectedCrossState + " actual=" + crossLoaded);
                }
                if ((runtimeDisableHandoffProbe || handoffFailureReloadProbe)
                        && (!M3WorldCommitPersistentState.hasJavaOwnedDurableReceiptForTest(server, 2)
                                || M3WorldCommitPersistentState.hasTrackedWorldAuthorityCellsFast(server)
                                || M3WorldCommitPersistentState.rustWorldAuthorityAvailable(server))) {
                    throw new IllegalStateException(
                            "M3 runtime-disable reload did not retain Java ownership and invalidate Rust authority");
                }
                interactionCrossTargetPosition = crossTarget;
                player.networkHandler.sendPacket(new BlockUpdateS2CPacket(crossTarget, crossLoaded));
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_RELOADED position=%s block=%s "
                                + "state_id=%d loaded=true write=false view_match=true exact_player=true player_uuid=%s%n",
                        crossTarget,
                        Registries.BLOCK.getId(crossLoaded.getBlock()),
                        Block.STATE_IDS.getRawId(crossLoaded),
                        player.getUuid());
                if (runtimeDisableHandoffProbe) {
                    System.out.printf(
                            "RS_FABRIC_M3_PLAYER_ACTION_AUTHORITY_HANDOFF_RELOADED revision=2 "
                                    + "position=%s block=minecraft:stone state_id=%d participant_owner=java "
                                    + "checkpoint_empty=true rust_authority_available=false loaded=true%n",
                            crossTarget,
                            Block.STATE_IDS.getRawId(crossLoaded));
                }
                if (handoffFailureReloadProbe) {
                    System.out.printf(
                            "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_RELOADED revision=2 "
                                    + "position=%s block=minecraft:air state_id=0 participant_owner=java "
                                    + "checkpoint_empty=true rust_authority_available=false loaded=true%n",
                            crossTarget);
                }
            }
            if (!persistenceMode.equals("reload-java-fallback-write")) {
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED position=%s block=%s state_id=%d "
                                + "loaded=true write=false view_match=%s exact_player=true player_uuid=%s%n",
                        target,
                        Registries.BLOCK.getId(loaded.getBlock()),
                        Block.STATE_IDS.getRawId(loaded),
                        worldReadbackWithoutPlayerView ? "false" : "true",
                        player.getUuid());
            }
            if (persistenceMode.equals("reload-next-rust")) {
                if (!Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                        || !M3WorldCommitPersistentState.rustWorldAuthorityAvailable(server)) {
                    throw new IllegalStateException(
                            "M3 initial-crash recovery did not restore a complete Rust checkpoint before its next mutation");
                }
                InitialCrashRecoveryFixture fixture = prepareInitialCrashRecoveryTarget(world, player, target);
                InitialCrashRecoveryFixture previous = INITIAL_CRASH_RECOVERY_FIXTURES.putIfAbsent(server, fixture);
                if (previous != null) {
                    throw new IllegalStateException("M3 initial-crash recovery fixture is already pending");
                }
                interactionPosition = fixture.target();
                interactionPrimaryPosition = fixture.target();
                interactionCrossTargetPosition = null;
                interactionCrossTargetStep = 0;
                System.out.printf(
                        "RS_FABRIC_M3_INITIAL_CRASH_RECOVERY_TARGET_QUEUED receipt_revision=1 "
                                + "receipt_position=%s next_position=%s after_tick_ack=true exact_player=true "
                                + "player_uuid=%s%n",
                        target,
                        fixture.target(),
                        player.getUuid());
            }
            return;
        }
        if (persistenceMode.equals("seed")) {
            BlockState loaded = world.getBlockState(target);
            if (!loaded.isOf(Blocks.GLASS)) {
                throw new IllegalStateException(
                        "M3 player-action persistence baseline did not load the saved glass state: position="
                                + target + " actual=" + loaded);
            }
            int loadedStateId = Block.STATE_IDS.getRawId(loaded);
            interactionPosition = target;
            interactionPrimaryPosition = target;
            interactionCrossTargetPosition = null;
            interactionCrossTargetStep = 0;
            M3EntitySaveQuarantineProbe.bindBaseline(world, target);
            player.networkHandler.sendPacket(new BlockUpdateS2CPacket(target, loaded));
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_INTERACTION_TARGET position=%s block=minecraft:glass state_id=%d "
                            + "player_x=%.3f player_y=%.3f player_z=%.3f yaw=%.3f pitch=%.3f loaded=true%n",
                    target,
                    loadedStateId,
                    player.getX(),
                    player.getY(),
                    player.getZ(),
                    player.getYaw(),
                    player.getPitch());
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_VERIFIED position=%s "
                            + "block=minecraft:glass state_id=%d loaded=true write=false view_match=true "
                            + "exact_player=true player_uuid=%s%n",
                    target,
                    loadedStateId,
                    player.getUuid());
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_CLIENT_UPDATE_SENT phase=seed "
                            + "position=%s state_id=%d exact_player=true%n",
                    target,
                    loadedStateId);
            if (crossTargetProbe) {
                BlockPos crossTarget = playerActionForwardTarget(player, target);
                BlockState previousCrossState = world.getBlockState(crossTarget);
                if (!previousCrossState.isAir()) {
                    throw new IllegalStateException(
                            "M3 cross-target seed refuses to overwrite a non-Air adjacent block: position="
                                    + crossTarget + " actual=" + previousCrossState);
                }
                world.setBlockState(crossTarget, Blocks.GLASS.getDefaultState(), 0);
                BlockState crossGlass = world.getBlockState(crossTarget);
                if (!crossGlass.isOf(Blocks.GLASS)) {
                    throw new IllegalStateException(
                            "M3 cross-target seed failed to install its adjacent Glass fixture: position="
                                    + crossTarget + " actual=" + crossGlass);
                }
                int crossStateId = Block.STATE_IDS.getRawId(crossGlass);
                interactionCrossTargetPosition = crossTarget;
                if (distinctSessionProbe) {
                    DistinctSessionPlayerView firstSessionView = new DistinctSessionPlayerView(
                            player.getUuid(),
                            player.getX(),
                            player.getY(),
                            player.getZ(),
                            player.getYaw(),
                            player.getPitch(),
                            player.getHeadYaw(),
                            player.getBodyYaw());
                    DistinctSessionPlayerView previousView = DISTINCT_SESSION_PLAYER_VIEWS.putIfAbsent(
                            server, firstSessionView);
                    if (previousView != null) {
                        throw new IllegalStateException(
                                "M3 distinct-session first-player view was captured more than once");
                    }
                    System.out.printf(
                            "RS_FABRIC_M3_PLAYER_ACTION_DISTINCT_SESSION_VIEW_CAPTURED primary_position=%s "
                                    + "player_uuid=%s x=%.3f y=%.3f z=%.3f "
                                    + "yaw=%.3f pitch=%.3f head_yaw=%.3f body_yaw=%.3f "
                                    + "primary_ray_match=true exact_player=true%n",
                            target,
                            player.getUuid(),
                            player.getX(),
                            player.getY(),
                            player.getZ(),
                            player.getYaw(),
                            player.getPitch(),
                            player.getHeadYaw(),
                            player.getBodyYaw());
                }
                player.networkHandler.sendPacket(new BlockUpdateS2CPacket(crossTarget, crossGlass));
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PREPARED position=%s block=minecraft:glass "
                                + "state_id=%d loaded=true write=true exact_player=true player_uuid=%s%n",
                        crossTarget,
                        crossStateId,
                        player.getUuid());
            }
            return;
        }
        if (Boolean.getBoolean("rsfabric.m3.playerInteractionPreexistingGlass")) {
            world.setBlockState(target, Blocks.GLASS.getDefaultState(), 3);
            if (!world.getBlockState(target).isOf(Blocks.GLASS)) {
                throw new IllegalStateException("M3 pre-existing-glass fixture injection failed");
            }
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_INTERACTION_EXISTING_GLASS_INJECTED position=%s%n",
                    target);
        }
        BlockState previousState = world.getBlockState(target);
        if (durableDimensionActionSequence && !previousState.isAir()) {
            throw new IllegalStateException(
                    "M3 same-coordinate dimension-action fixture refuses to replace a non-Air cell: "
                            + "dimension=" + actionDimension + " position=" + target
                            + " actual=" + previousState);
        }
        boolean replacedExistingGlass = previousState.isOf(Blocks.GLASS);
        // The prepare fixture sends one exact-player Block Update below instead of broadcasting duplicates.
        int targetUpdateFlags = persistenceMode.equals("prepare") ? 0 : Block.NOTIFY_ALL;
        if (replacedExistingGlass) {
            // Some generated modpack structures can already occupy the player's exact look
            // target. Reinstalling the same state is a no-op and sends no Block Update, so force
            // a real state transition before creating the smoke fixture.
            world.setBlockState(target, Blocks.AIR.getDefaultState(), targetUpdateFlags);
            if (!world.getBlockState(target).isAir()) {
                throw new IllegalStateException("M3 player-interaction glass target could not be cleared");
            }
        }
        world.setBlockState(target, Blocks.GLASS.getDefaultState(), targetUpdateFlags);
        BlockState installedState = world.getBlockState(target);
        if (!installedState.isOf(Blocks.GLASS)) {
            throw new IllegalStateException("M3 player-interaction glass target was not installed");
        }
        int installedStateId = Block.STATE_IDS.getRawId(installedState);
        interactionPosition = target;
        if (concurrentActionStartOverlapProbe) {
            ConcurrentActionStartPlayerView firstView = new ConcurrentActionStartPlayerView(
                    player.getUuid(),
                    player.getX(),
                    player.getY(),
                    player.getZ(),
                    player.getYaw(),
                    player.getPitch(),
                    player.getHeadYaw(),
                    player.getBodyYaw());
            ConcurrentActionStartPlayerView previousView = CONCURRENT_ACTION_START_PLAYER_VIEWS.putIfAbsent(
                    server, firstView);
            if (previousView != null) {
                throw new IllegalStateException(
                        "M3 concurrent-action probe prepared its shared Glass target more than once");
            }
        }
        if (replacedExistingGlass) {
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_INTERACTION_TARGET_REPLACED_EXISTING_GLASS position=%s%n",
                    target);
        }
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_INTERACTION_TARGET position=%s block=minecraft:glass state_id=%d "
                        + "player_x=%.3f player_y=%.3f player_z=%.3f yaw=%.3f pitch=%.3f loaded=true%n",
                target,
                installedStateId,
                player.getX(),
                player.getY(),
                player.getZ(),
                player.getYaw(),
                player.getPitch());
        if (crossTargetProbe && sequentialActionProbe) {
            BlockPos crossTarget = playerActionForwardTarget(player, target);
            BlockState previousCrossState = world.getBlockState(crossTarget);
            if (!previousCrossState.isAir()) {
                throw new IllegalStateException(
                        "M3 sequential player-action fixture refuses to overwrite a non-Air adjacent block: "
                                + "position=" + crossTarget + " actual=" + previousCrossState);
            }
            if (!world.setBlockState(crossTarget, Blocks.GLASS.getDefaultState(), 0)
                    || !world.getBlockState(crossTarget).isOf(Blocks.GLASS)) {
                throw new IllegalStateException(
                        "M3 sequential player-action fixture could not install exact adjacent Glass: "
                                + crossTarget);
            }
            interactionPrimaryPosition = target.toImmutable();
            interactionCrossTargetPosition = crossTarget.toImmutable();
            interactionCrossTargetStep = 0;
            BlockState crossGlass = world.getBlockState(crossTarget);
            player.networkHandler.sendPacket(new BlockUpdateS2CPacket(crossTarget, crossGlass));
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PREPARED position=%s block=minecraft:glass "
                            + "state_id=%d loaded=true write=true exact_player=true player_uuid=%s%n",
                    crossTarget,
                    Block.STATE_IDS.getRawId(crossGlass),
                    player.getUuid());
        } else if (crossTargetProbe && sameCellJavaFallbackProbe) {
            interactionPrimaryPosition = target.toImmutable();
            interactionCrossTargetPosition = null;
            interactionCrossTargetStep = 0;
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_FALLBACK_PREPARED position=%s "
                            + "adjacent_fixture=false exact_player=true player_uuid=%s%n",
                    target,
                    player.getUuid());
        }
        if (Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                && Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe")
                && Boolean.getBoolean("rsfabric.m3.rustWorldTime")
                && Boolean.getBoolean("rsfabric.m3.javaWorldAuthority")) {
            queueInitialPlayerActionBaselineForTest(server, world, target, player);
        }
        if (persistenceMode.equals("prepare")) {
            M3EntitySaveQuarantineProbe.prepareBaseline(world, target);
            player.networkHandler.sendPacket(new BlockUpdateS2CPacket(target, installedState));
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_PREPARED position=%s "
                            + "block=minecraft:glass state_id=%d loaded=true write=true exact_player=true "
                            + "player_uuid=%s%n",
                    target,
                    installedStateId,
                    player.getUuid());
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_BASELINE_CLIENT_UPDATE_SENT phase=prepare "
                            + "position=%s state_id=%d exact_player=true%n",
                    target,
                    installedStateId);
        }
    }

    static String playerActionPersistenceExpectedBlockId(String persistenceMode) {
        return switch (persistenceMode) {
            case "reload-glass" -> "minecraft:glass";
            case "reload-glass-readback" -> "minecraft:glass";
            case "reload-air", "reload-air-readback" -> "minecraft:air";
            case "reload-gold", "reload-gold-readback" -> "minecraft:gold_block";
            case "reload-stone" -> "minecraft:stone";
            case "reload" -> "minecraft:air";
            case "reload-next-rust" -> "minecraft:air";
            case "reload-java-fallback-write" -> "minecraft:air";
            case "reload-java-fallback" -> "minecraft:stone";
            case "reload-java-fallback-final" -> "minecraft:air";
            default -> throw new IllegalStateException("unknown M3 player-action reload phase");
        };
    }

    static boolean isDurableEndGoldRecoveryProfile(
            String persistenceMode, String actionDimension, boolean durableRecovery) {
        return durableRecovery
                && "reload-gold".equals(persistenceMode)
                && M3WorldDimension.END.equals(actionDimension);
    }

    static boolean playerActionPersistenceRequiresViewMatch(String persistenceMode) {
        // Once the persisted target is Air, a raycast cannot hit that block. The
        // saved position is still checked against the durable receipt and the
        // exact cross-target fixture; requiring it to remain the first solid
        // view hit would reject a correct Air readback after restart.
        return !persistenceMode.equals("reload-glass-readback")
                && !persistenceMode.equals("reload")
                && !persistenceMode.equals("reload-air")
                && !persistenceMode.equals("reload-air-readback")
                && !persistenceMode.equals("reload-gold-readback")
                && !persistenceMode.equals("reload-stone");
    }

    static boolean playerActionPersistenceInitialCrashViewResetAllowed(String persistenceMode) {
        return persistenceMode.equals("reload-next-rust");
    }

    static boolean playerActionPersistenceViewMatchIsOptional(
            String persistenceMode, boolean allowInitialCrashRecoveryViewReset) {
        return !playerActionPersistenceRequiresViewMatch(persistenceMode)
                || (allowInitialCrashRecoveryViewReset
                        && playerActionPersistenceInitialCrashViewResetAllowed(persistenceMode));
    }

    static boolean shouldRetainPlayerInteractionTarget(
            boolean interactionProbe, String persistenceMode, BlockPos existingTarget) {
        return interactionProbe && persistenceMode.isEmpty() && existingTarget != null;
    }

    private static void queueInitialPlayerActionBaselineForTest(
            MinecraftServer server, ServerWorld world, BlockPos target, ServerPlayerEntity player) {
        if (server == null
                || !server.isOnThread()
                || world == null
                || !M3WorldDimension.isSupported(M3WorldDimension.id(world))
                || target == null
                || player == null
                || player.getWorld() != world
                || player.networkHandler == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || !world.isChunkLoaded(target)
                || !world.isInBuildLimit(target)
                || !world.getWorldBorder().contains(target)
                || !world.getBlockState(target).isOf(Blocks.GLASS)) {
            throw new IllegalStateException(
                    "M3 initial player-action baseline is not the exact live Glass target of a durable session");
        }
        InitialPlayerActionBaselineFixture previous = INITIAL_PLAYER_ACTION_BASELINES.putIfAbsent(
                server, new InitialPlayerActionBaselineFixture(world, player, target.toImmutable()));
        if (previous != null) {
            throw new IllegalStateException("M3 initial player-action baseline is already queued for this server");
        }
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_QUEUED dimension=%s position=%d,%d,%d "
                        + "block=minecraft:glass after_tick_ack=true before_action=true exact_player=true "
                        + "player_uuid=%s%n",
                M3WorldDimension.id(world),
                target.getX(),
                target.getY(),
                target.getZ(),
                player.getUuid());
    }

    /** Runs test-only recovery setup after the world tick permit is acknowledged and persistence is safe. */
    public static void afterAcknowledgedServerTick(MinecraftServer server) {
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("M3 recovery fixture post-acknowledgement must run on the server thread");
        }
        if (M3WorldTimeSaveFence.pendingSequence(server) != 0 || M3WorldTimeSaveFence.isQuarantined(server)) {
            return;
        }
        for (Runnable task : M3PostAcknowledgedTickTasks.take(server)) {
            task.run();
        }
        InitialPlayerActionBaselineFixture initialPlayerActionBaseline =
                INITIAL_PLAYER_ACTION_BASELINES.remove(server);
        if (initialPlayerActionBaseline != null) {
            ServerWorld world = initialPlayerActionBaseline.world();
            ServerPlayerEntity player = initialPlayerActionBaseline.player();
            BlockPos target = initialPlayerActionBaseline.target();
            if (world == null
                    || player == null
                    || world != player.getWorld()
                    || player.networkHandler == null
                    || server.getPlayerManager().getPlayer(player.getUuid()) != player
                    || !M3WorldDimension.isSupported(M3WorldDimension.id(world))
                    || !world.isChunkLoaded(target)
                    || !world.isInBuildLimit(target)
                    || !world.getWorldBorder().contains(target)
                    || !world.getBlockState(target).isOf(Blocks.GLASS)) {
                throw new IllegalStateException(
                        "M3 initial player-action baseline lost its exact live Glass target before post-ACK save");
            }
            M3WorldCommitPersistentState.persistInitialPlayerActionBaselineForTest(
                    server, world, target, player);
        }
        InitialCrashJavaFallbackFixture javaFallbackFixture =
                INITIAL_CRASH_JAVA_FALLBACK_FIXTURES.remove(server);
        if (javaFallbackFixture != null) {
            ServerWorld world = server.getOverworld();
            ServerPlayerEntity player = javaFallbackFixture.player();
            BlockPos target = javaFallbackFixture.target();
            if (world == null
                    || player == null
                    || world != player.getWorld()
                    || player.networkHandler == null
                    || server.getPlayerManager().getPlayer(player.getUuid()) != player
                    || !world.isChunkLoaded(target)
                    || !world.isInBuildLimit(target)
                    || !world.getWorldBorder().contains(target)
                    || !world.getBlockState(target).isAir()) {
                throw new IllegalStateException("M3 initial-crash Java-fallback fixture lost its exact loaded Air cell");
            }
            M3WorldCommitPersistentState.applyInitialCrashJavaFallbackForTest(server, world, target);
            BlockState stone = world.getBlockState(target);
            if (!stone.isOf(Blocks.STONE)) {
                throw new IllegalStateException("M3 initial-crash Java fallback did not install exact Stone");
            }
            System.out.printf(
                    "RS_FABRIC_M3_INITIAL_CRASH_JAVA_FALLBACK_CLIENT_UPDATE_SENT position=%s "
                            + "block=minecraft:stone state_id=%d exact_player=true after_tick_ack=true "
                            + "source=vanilla-world-notify%n",
                    target,
                    Block.STATE_IDS.getRawId(stone));
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED position=%s "
                            + "block=minecraft:stone state_id=%d loaded=true write=false view_match=true "
                            + "exact_player=true player_uuid=%s%n",
                    target,
                    Block.STATE_IDS.getRawId(stone),
                    player.getUuid());
        }
        JavaOwnedNextActionFixture javaOwnedNextActionFixture = JAVA_OWNED_NEXT_ACTION_FIXTURES.remove(server);
        if (javaOwnedNextActionFixture != null) {
            ServerWorld world = server.getOverworld();
            ServerPlayerEntity player = javaOwnedNextActionFixture.player();
            BlockPos receiptTarget = javaOwnedNextActionFixture.receiptTarget();
            BlockPos target = javaOwnedNextActionFixture.target();
            if (world == null
                    || player == null
                    || world != player.getWorld()
                    || player.networkHandler == null
                    || server.getPlayerManager().getPlayer(player.getUuid()) != player
                    || !M3WorldCommitPersistentState.hasJavaOwnedDurableReceiptForTest(server, 2)
                    || !world.isChunkLoaded(target)
                    || !world.isInBuildLimit(target)
                    || !world.getWorldBorder().contains(target)
                    || !isWithinSameRegion(receiptTarget, target)
                    || sameChunk(receiptTarget, target)
                    || !world.getBlockState(target).isAir()) {
                throw new IllegalStateException(
                        "M3 Java-owned next-action fixture lost its exact safe post-acknowledgement target");
            }
            BlockPos playerPosition = positionPlayerForPrimaryTarget(world, player, target);
            if (playerPosition == null) {
                throw new IllegalStateException("M3 Java-owned next action lost its exact player view");
            }
            BlockState glass = Blocks.GLASS.getDefaultState();
            M3WorldCommitPersistentState.persistJavaOwnedNextActionBaselineForTest(server, world, target);
            float yaw = recoveryViewYaw(target, playerPosition);
            player.networkHandler.requestTeleport(
                    playerPosition.getX() + 0.5,
                    playerPosition.getY(),
                    playerPosition.getZ() + 0.5,
                    yaw,
                    0.0F);
            setPlayerActionViewRotation(player, yaw);
            interactionPosition = target;
            interactionPrimaryPosition = target;
            interactionCrossTargetPosition = null;
            interactionCrossTargetStep = 0;
            player.networkHandler.sendPacket(new BlockUpdateS2CPacket(target, glass));
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_INTERACTION_TARGET position=%s block=minecraft:glass state_id=%d "
                            + "player_x=%.3f player_y=%.3f player_z=%.3f yaw=%.3f pitch=0.0 loaded=true%n",
                    target,
                    Block.STATE_IDS.getRawId(glass),
                    player.getX(),
                    player.getY(),
                    player.getZ(),
                    player.getYaw());
            System.out.printf(
                    "RS_FABRIC_M3_JAVA_OWNER_NEXT_ACTION_TARGET_READY receipt_revision=2 position=%s "
                            + "block=minecraft:glass state_id=%d region_force=true region_readback=true "
                            + "rust_authority_available=false exact_player=true player_uuid=%s after_tick_ack=true%n",
                    target,
                    Block.STATE_IDS.getRawId(glass),
                    player.getUuid());
        }
        InitialCrashRecoveryFixture fixture = INITIAL_CRASH_RECOVERY_FIXTURES.remove(server);
        if (fixture == null) {
            return;
        }
        ServerWorld world = server.getOverworld();
        ServerPlayerEntity player = fixture.player();
        BlockPos target = fixture.target();
        if (world == null
                || player == null
                || world != player.getWorld()
                || player.networkHandler == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || !world.isChunkLoaded(target)
                || !world.isInBuildLimit(target)
                || !world.getWorldBorder().contains(target)
                || !isWithinSameRegion(fixture.receiptTarget(), target)
                || sameChunk(fixture.receiptTarget(), target)
                || !world.getBlockState(target).isAir()
                || M3WorldCommitPersistentState.isWorldAuthorityCellTracked(
                        server, M3WorldDimension.id(world), target)
                || !M3WorldCommitPersistentState.rustWorldAuthorityAvailable(server)) {
            throw new IllegalStateException("M3 initial-crash recovery fixture lost its exact untracked live target");
        }
        BlockPos playerPosition = positionPlayerForPrimaryTarget(world, player, target);
        if (playerPosition == null) {
            throw new IllegalStateException("M3 initial-crash recovery target no longer has a safe player view");
        }
        BlockState recoveryGlass = Blocks.GLASS.getDefaultState();
        if (!world.setBlockState(target, recoveryGlass, 0) || !world.getBlockState(target).equals(recoveryGlass)) {
            throw new IllegalStateException("M3 initial-crash recovery fixture could not install exact Glass");
        }
        M3WorldCommitPersistentState.persistInitialCrashRecoveryTargetBaselineForTest(server, world, target);
        float yaw = recoveryViewYaw(target, playerPosition);
        player.networkHandler.requestTeleport(
                playerPosition.getX() + 0.5,
                playerPosition.getY(),
                playerPosition.getZ() + 0.5,
                yaw,
                0.0F);
        player.networkHandler.sendPacket(new BlockUpdateS2CPacket(target, recoveryGlass));
        System.out.printf(
                "RS_FABRIC_M3_INITIAL_CRASH_RECOVERY_VIEW_SELECTED position=%s target=%s "
                        + "yaw=%.1f pitch=0.0 safe_loaded_cell=true primary_ray_target=true after_tick_ack=true%n",
                playerPosition,
                target,
                yaw);
        System.out.printf(
                "RS_FABRIC_M3_INITIAL_CRASH_RECOVERY_TARGET_READY receipt_revision=1 "
                        + "receipt_position=%s next_position=%s block=minecraft:glass state_id=%d "
                        + "checkpoint_restored=true checkpoint_cells=1 different_chunk=true target_untracked=true "
                        + "loaded=true write=true exact_player=true player_uuid=%s%n",
                fixture.receiptTarget(),
                target,
                Block.STATE_IDS.getRawId(recoveryGlass),
                player.getUuid());
    }

    /** Runs a test-only continuation after the active Rust world-time save fence has been acknowledged. */
    public static void afterAcknowledgedServerTickOrQueue(MinecraftServer server, Runnable continuation) {
        if (server == null
                || !server.isOnThread()
                || continuation == null
                || !Boolean.getBoolean(PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE)
                || !Boolean.getBoolean("rsfabric.m3.crashAfterJavaFallbackBreakWrite")
                || M3WorldTimeSaveFence.isQuarantined(server)) {
            throw new IllegalStateException(
                    "M3 Java-fallback crash continuation is valid only in its live test profile");
        }
        if (M3WorldTimeSaveFence.pendingSequence(server) == 0) {
            continuation.run();
            return;
        }
        M3PostAcknowledgedTickTasks.enqueue(server, continuation);
        System.out.println(
                "RS_FABRIC_M3_PLAYER_ACTION_POST_ACK_TASK_QUEUED task=java-fallback-crash-baseline "
                        + "run_after_tick_ack=true");
    }

    public static void clearInitialCrashRecoveryFixture(MinecraftServer server) {
        if (server != null) {
            INITIAL_CRASH_RECOVERY_FIXTURES.remove(server);
            INITIAL_CRASH_JAVA_FALLBACK_FIXTURES.remove(server);
            JAVA_OWNED_NEXT_ACTION_FIXTURES.remove(server);
            CONCURRENT_ACTION_START_PLAYER_VIEWS.remove(server);
        }
    }

    private static BlockPos prepareAirPlayerActionView(
            ServerWorld world,
            ServerPlayerEntity player,
            String configuredTargetPosition,
            boolean requireAirForwardCell) {
        if (!configuredTargetPosition.isEmpty()) {
            BlockPos target = parsePlayerActionPersistencePosition(configuredTargetPosition);
            if (!world.isInBuildLimit(target) || !world.getWorldBorder().contains(target)) {
                throw new IllegalStateException(
                        "M3 fixed player-action target is outside the world build limits or border: " + target);
            }
            world.getChunk(target.getX() >> 4, target.getZ() >> 4);
            if (!world.isChunkLoaded(target)) {
                throw new IllegalStateException(
                        "M3 fixed player-action target is not a loaded in-bounds world cell: " + target);
            }
            String dimension = M3WorldDimension.id(world);
            if (requireAirForwardCell && !world.getBlockState(target).isAir()) {
                throw new IllegalStateException(
                        "M3 sequential dimension fixture refuses to overwrite a non-Air primary target: "
                                + "position=" + target + " actual=" + world.getBlockState(target));
            }
            if (!M3WorldDimension.OVERWORLD.equals(dimension)) {
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_CHUNK_PRELOADED dimension=%s chunk=%d,%d "
                                + "loaded=true exact_player=true test_profile=true%n",
                        dimension,
                        target.getX() >> 4,
                        target.getZ() >> 4);
            }
            BlockPos playerPosition = prepareFixedPlayerActionStand(
                    world, player, target, requireAirForwardCell);
            if (playerPosition == null) {
                String reason = requireAirForwardCell
                        ? "M3 fixed player-action target has no safe stand with a clear forward cell for the second action: "
                        : "M3 fixed player-action target has no safe adjacent standing position: ";
                throw new IllegalStateException(
                        reason + target);
            }
            float yaw = recoveryViewYaw(target, playerPosition);
            Vec3d selectedEye = new Vec3d(
                    playerPosition.getX() + 0.5,
                    playerPosition.getY() + player.getStandingEyeHeight(),
                    playerPosition.getZ() + 0.5);
            BlockPos selectedSecondary = playerActionForwardTarget(
                    target, selectedEye, cardinalLook(yaw));
            if (requireAirForwardCell) {
                if (!world.isChunkLoaded(selectedSecondary)
                        || !world.isInBuildLimit(selectedSecondary)
                        || !world.getWorldBorder().contains(selectedSecondary)
                        || !world.getBlockState(selectedSecondary).isAir()) {
                    throw new IllegalStateException(
                            "M3 fixed player-action stand did not retain its exact clear forward cell: target="
                                    + target + " forward=" + selectedSecondary);
                }
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_PRIMARY_TARGET_CLEAR dimension=%s position=%s "
                                + "block=minecraft:air exact_player=true%n",
                        M3WorldDimension.id(world),
                        target);
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_SECOND_TARGET_CLEAR dimension=%s position=%s "
                                + "block=minecraft:air loaded=true exact_player=true%n",
                        M3WorldDimension.id(world),
                        selectedSecondary);
            }
            if (Boolean.getBoolean(PLAYER_ACTION_DISTINCT_SESSION_SIDE_VIEW_PROBE)
                    && !hasSafeDistinctSessionSideView(world, player, target, selectedSecondary)) {
                throw new IllegalStateException(
                        "M3 fixed player-action target has no safe loaded side view for its adjacent block: "
                                + "primary=" + target + " secondary=" + selectedSecondary);
            }
            player.networkHandler.requestTeleport(
                    playerPosition.getX() + 0.5,
                    playerPosition.getY(),
                    playerPosition.getZ() + 0.5,
                    yaw,
                    0.0F);
            setPlayerActionViewRotation(player, yaw);
            world.getChunkManager().updatePosition(player);
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_VIEW_SELECTED position=%s target=%s yaw=%.1f pitch=0.0 "
                            + "safe_loaded_cell=true primary_ray_target=true fixed_target=true exact_player=true%n",
                    playerPosition,
                    target,
                    yaw);
            return target;
        }
        BlockPos originalPosition = player.getBlockPos();
        String dimension = M3WorldDimension.id(world);
        if (!M3WorldDimension.OVERWORLD.equals(dimension)) {
            world.getChunk(originalPosition.getX() >> 4, originalPosition.getZ() >> 4);
            if (!world.isChunkLoaded(originalPosition)) {
                throw new IllegalStateException(
                        "M3 dimension player-action fixture could not load the exact player's target chunk");
            }
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_DIMENSION_CHUNK_PRELOADED dimension=%s chunk=%d,%d "
                            + "loaded=true exact_player=true test_profile=true%n",
                    dimension,
                    originalPosition.getX() >> 4,
                    originalPosition.getZ() >> 4);
        }
        double eyeHeight = player.getStandingEyeHeight();
        float[] candidateYaws = {0.0F, 90.0F, 180.0F, -90.0F};
        for (int radius = 0; radius <= 64; radius++) {
            for (int offsetX = -radius; offsetX <= radius; offsetX++) {
                for (int offsetZ = -radius; offsetZ <= radius; offsetZ++) {
                    if (Math.max(Math.abs(offsetX), Math.abs(offsetZ)) != radius) {
                        continue;
                    }
                    int x = originalPosition.getX() + offsetX;
                    int z = originalPosition.getZ() + offsetZ;
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    int surfaceY = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x, z);
                    for (int verticalOffset = 0; verticalOffset <= 3; verticalOffset++) {
                        int feetY = surfaceY + verticalOffset;
                        BlockPos feet = new BlockPos(x, feetY, z);
                        BlockPos floor = feet.down();
                        BlockPos head = feet.up();
                        if (!world.isInBuildLimit(floor)
                                || !isSafeLoadedAir(world, feet)
                                || !isSafeLoadedAir(world, head)
                                || !world.getFluidState(feet).isEmpty()
                                || !world.getFluidState(head).isEmpty()
                                || !hasSafePlayerActionSupport(world, floor)) {
                            continue;
                        }
                        double playerX = x + 0.5;
                        double playerZ = z + 0.5;
                        Box destinationBox = player.getBoundingBox().offset(
                                playerX - player.getX(),
                                feetY - player.getY(),
                                playerZ - player.getZ());
                        if (!world.isSpaceEmpty(player, destinationBox)) {
                            continue;
                        }
                        Vec3d eye = new Vec3d(playerX, feetY + eyeHeight, playerZ);
                        for (float yaw : candidateYaws) {
                            Vec3d look = cardinalLook(yaw);
                            BlockPos primary = BlockPos.ofFloored(eye.add(look.multiply(0.7)));
                            BlockPos secondary = BlockPos.ofFloored(eye.add(look.multiply(1.7)));
                            if (!isImmediatelyAdjacent(primary, secondary)
                                    || !isWithinSameRegion(primary, secondary)
                                    || !isAirViewCorridor(world, eye, look, primary)
                                    || !isSafeLoadedAir(world, primary.up())) {
                                continue;
                            }
                            if (Boolean.getBoolean(PLAYER_ACTION_DISTINCT_SESSION_SIDE_VIEW_PROBE)
                                    && !hasSafeDistinctSessionSideView(world, player, primary, secondary)) {
                                continue;
                            }
                            player.networkHandler.requestTeleport(playerX, feetY, playerZ, yaw, 0.0F);
                            setPlayerActionViewRotation(player, yaw);
                            System.out.printf(
                                    "RS_FABRIC_M3_PLAYER_ACTION_VIEW_SELECTED yaw=%.1f pitch=0.0 "
                                            + "player_position=%.1f,%.1f,%.1f primary=%s secondary=%s "
                                            + "loaded_air_corridor=true exact_player=true%n",
                                    yaw,
                                    playerX,
                                    (double) feetY,
                                    playerZ,
                                    primary,
                                    secondary);
                            return primary;
                        }
                    }
                }
            }
        }
        throw new IllegalStateException(
                "M3 player-action fixture found no safe standing position with an unobstructed loaded view corridor "
                        + "within 64 blocks of the Rust-bound player; no world blocks were changed");
    }

    private static void setPlayerActionViewRotation(ServerPlayerEntity player, float yaw) {
        // requestTeleport sets the base yaw, but server raycasts use the separate headYaw field.
        player.setHeadYaw(yaw);
        player.setBodyYaw(yaw);
        player.prevHeadYaw = yaw;
        player.prevBodyYaw = yaw;
    }

    private static BlockPos prepareFixedPlayerActionStand(
            ServerWorld world,
            ServerPlayerEntity player,
            BlockPos target,
            boolean requireAirForwardCell) {
        int[][] directions = {{0, 1}, {0, -1}, {1, 0}, {-1, 0}};
        double feetY = target.getY() - 1.0;
        for (int[] direction : directions) {
            int directionX = direction[0];
            int directionZ = direction[1];
            if (requireAirForwardCell) {
                BlockPos forwardCell = target.add(directionX, 0, directionZ);
                if (!isWithinSameRegion(target, forwardCell)
                        || !world.isInBuildLimit(forwardCell)
                        || !world.getWorldBorder().contains(forwardCell)
                        || !world.isChunkLoaded(forwardCell)
                        || !world.getBlockState(forwardCell).isAir()) {
                    continue;
                }
            }
            double playerX = target.getX() + 0.5 - directionX;
            double playerZ = target.getZ() + 0.5 - directionZ;
            BlockPos feet = BlockPos.ofFloored(playerX, feetY, playerZ);
            BlockPos floor = feet.down();
            BlockPos head = feet.up();
            if (!world.isInBuildLimit(floor) || !world.getWorldBorder().contains(feet)) {
                continue;
            }
            world.getChunk(feet.getX() >> 4, feet.getZ() >> 4);
            if (!world.isChunkLoaded(feet)
                    || !world.getFluidState(floor).isEmpty()
                    || !world.getFluidState(feet).isEmpty()
                    || !world.getFluidState(head).isEmpty()
                    || world.getBlockEntity(floor) != null
                    || world.getBlockEntity(feet) != null
                    || world.getBlockEntity(head) != null) {
                continue;
            }
            BlockState originalFloor = world.getBlockState(floor);
            BlockState originalFeet = world.getBlockState(feet);
            BlockState originalHead = world.getBlockState(head);
            Box destinationBox = player.getBoundingBox().offset(
                    playerX - player.getX(), feetY - player.getY(), playerZ - player.getZ());
            if (!world.getOtherEntities(player, destinationBox).isEmpty()) {
                continue;
            }
            Vec3d eye = new Vec3d(playerX, feetY + player.getStandingEyeHeight(), playerZ);
            if (!BlockPos.ofFloored(eye.add(new Vec3d(directionX, 0.0, directionZ).multiply(0.7)))
                    .equals(target)) {
                continue;
            }
            boolean changed = !originalFloor.equals(Blocks.STONE.getDefaultState())
                    || !originalFeet.isAir()
                    || !originalHead.isAir();
            boolean accepted = false;
            try {
                // This disposable generated fixture uses known-safe support instead of treating arbitrary
                // collision blocks (such as magma) as safe player stands.
                setFixedPlayerActionFixtureBlock(
                        world, floor, originalFloor, Blocks.STONE.getDefaultState(),
                        "M3 fixed player-action support floor could not be installed");
                setFixedPlayerActionFixtureBlock(
                        world, feet, originalFeet, Blocks.AIR.getDefaultState(),
                        "M3 fixed player-action standing cell could not be cleared");
                setFixedPlayerActionFixtureBlock(
                        world, head, originalHead, Blocks.AIR.getDefaultState(),
                        "M3 fixed player-action head-clearance cell could not be cleared");
                if (!isSafeLoadedAir(world, feet)
                        || !isSafeLoadedAir(world, head)
                        || !world.getBlockState(floor).isOf(Blocks.STONE)
                        || !world.isSpaceEmpty(player, destinationBox)) {
                    continue;
                }
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_ACTION_FIXED_VIEW_STAND_PREPARED target=%s floor=%s floor_before=%s "
                                + "feet=%s feet_before=%s head=%s head_before=%s test_world_write=%s%n",
                        target,
                        floor,
                        Registries.BLOCK.getId(originalFloor.getBlock()),
                        feet,
                        Registries.BLOCK.getId(originalFeet.getBlock()),
                        head,
                        Registries.BLOCK.getId(originalHead.getBlock()),
                        changed);
                accepted = true;
                return feet;
            } finally {
                if (!accepted) {
                    restoreFixedPlayerActionFixtureBlock(world, head, originalHead);
                    restoreFixedPlayerActionFixtureBlock(world, feet, originalFeet);
                    restoreFixedPlayerActionFixtureBlock(world, floor, originalFloor);
                }
            }
        }
        return null;
    }

    private static void setFixedPlayerActionFixtureBlock(
            ServerWorld world,
            BlockPos position,
            BlockState original,
            BlockState replacement,
            String failureMessage) {
        if (!original.equals(replacement) && !world.setBlockState(position, replacement, 0)) {
            throw new IllegalStateException(failureMessage);
        }
    }

    private static void restoreFixedPlayerActionFixtureBlock(
            ServerWorld world, BlockPos position, BlockState original) {
        if (!world.getBlockState(position).equals(original) && !world.setBlockState(position, original, 0)) {
            throw new IllegalStateException(
                    "M3 fixed player-action rejected stand candidate could not be restored: " + position);
        }
    }

    private static InitialCrashRecoveryFixture prepareInitialCrashRecoveryTarget(
            ServerWorld world, ServerPlayerEntity player, BlockPos receiptTarget) {
        return prepareInitialCrashRecoveryTarget(world, player, receiptTarget, null);
    }

    private static InitialCrashRecoveryFixture prepareInitialCrashRecoveryTarget(
            ServerWorld world, ServerPlayerEntity player, BlockPos receiptTarget, BlockPos excludedChunkTarget) {
        for (int radius = 1; radius <= 16; radius++) {
            for (int offsetX = -radius; offsetX <= radius; offsetX++) {
                for (int offsetZ = -radius; offsetZ <= radius; offsetZ++) {
                    if (Math.max(Math.abs(offsetX), Math.abs(offsetZ)) != radius) {
                        continue;
                    }
                    int x = receiptTarget.getX() + offsetX;
                    int z = receiptTarget.getZ() + offsetZ;
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    int surfaceY = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x, z);
                    BlockPos target = new BlockPos(x, surfaceY + 1, z);
                    if (!isWithinSameRegion(receiptTarget, target)
                            || sameChunk(receiptTarget, target)
                            || (excludedChunkTarget != null && sameChunk(excludedChunkTarget, target))
                            || !world.isChunkLoaded(target)
                            || !world.isInBuildLimit(target)
                            || !world.getWorldBorder().contains(target)
                            || !world.getBlockState(target).isAir()
                            || M3WorldCommitPersistentState.isWorldAuthorityCellTracked(
                                    world.getServer(), M3WorldDimension.id(world), target)) {
                        continue;
                    }
                    BlockPos playerPosition = positionPlayerForPrimaryTarget(world, player, target);
                    if (playerPosition == null) {
                        continue;
                    }
                    System.out.printf(
                            "RS_FABRIC_M3_INITIAL_CRASH_RECOVERY_VIEW_PLANNED position=%s target=%s "
                                    + "yaw=%.1f pitch=0.0 different_chunk=true safe_loaded_cell=true primary_ray_target=true%n",
                            playerPosition,
                            target,
                            recoveryViewYaw(target, playerPosition));
                    return new InitialCrashRecoveryFixture(
                            player, receiptTarget.toImmutable(), target.toImmutable());
                }
            }
        }
        throw new IllegalStateException(
                "M3 initial-crash recovery found no safe loaded different-chunk primary view cell "
                        + "within 16 blocks of its receipt");
    }

    private static boolean sameChunk(BlockPos left, BlockPos right) {
        return (left.getX() >> 4) == (right.getX() >> 4)
                && (left.getZ() >> 4) == (right.getZ() >> 4);
    }

    private static BlockPos positionPlayerForPrimaryTarget(ServerWorld world, ServerPlayerEntity player, BlockPos target) {
        int[][] directions = {{0, 1}, {0, -1}, {1, 0}, {-1, 0}};
        double y = target.getY() - 1.0;
        for (int[] direction : directions) {
            int directionX = direction[0];
            int directionZ = direction[1];
            double x = target.getX() + 0.5 - directionX;
            double z = target.getZ() + 0.5 - directionZ;
            BlockPos feet = BlockPos.ofFloored(x, y, z);
            BlockPos floor = feet.down();
            BlockPos head = feet.up();
            Box destinationBox = player.getBoundingBox().offset(
                    x - player.getX(), y - player.getY(), z - player.getZ());
            if (!world.isInBuildLimit(floor)
                    || !isSafeLoadedAir(world, feet)
                    || !isSafeLoadedAir(world, head)
                    || !world.getFluidState(feet).isEmpty()
                    || !world.getFluidState(head).isEmpty()
                    || !hasSafePlayerActionSupport(world, floor)
                    || !world.isSpaceEmpty(player, destinationBox)) {
                continue;
            }
            Vec3d eye = new Vec3d(x, y + player.getStandingEyeHeight(), z);
            if (!BlockPos.ofFloored(eye.add(new Vec3d(directionX, 0.0, directionZ).multiply(0.7)))
                    .equals(target)) {
                continue;
            }
            return feet;
        }
        return null;
    }

    private static float recoveryViewYaw(BlockPos target, BlockPos playerPosition) {
        int directionX = target.getX() - playerPosition.getX();
        int directionZ = target.getZ() - playerPosition.getZ();
        if (Math.abs(directionX) + Math.abs(directionZ) != 1) {
            throw new IllegalStateException("M3 initial-crash recovery view is not horizontally adjacent");
        }
        return directionX > 0 ? -90.0F : directionX < 0 ? 90.0F : directionZ > 0 ? 0.0F : 180.0F;
    }

    private static Vec3d cardinalLook(float yaw) {
        return switch ((int) yaw) {
            case 0 -> new Vec3d(0.0, 0.0, 1.0);
            case 90 -> new Vec3d(-1.0, 0.0, 0.0);
            case 180 -> new Vec3d(0.0, 0.0, -1.0);
            case -90 -> new Vec3d(1.0, 0.0, 0.0);
            default -> throw new IllegalArgumentException("M3 Air corridor yaw is not cardinal: " + yaw);
        };
    }

    private static boolean isAirViewCorridor(ServerWorld world, Vec3d eye, Vec3d look, BlockPos primary) {
        for (int step = 1; step <= 17; step++) {
            BlockPos position = BlockPos.ofFloored(eye.add(look.multiply(step / 10.0)));
            if (!isSafeLoadedAir(world, position) || !isWithinSameRegion(primary, position)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSafeLoadedAir(ServerWorld world, BlockPos position) {
        return world.isChunkLoaded(position)
                && world.isInBuildLimit(position)
                && world.getWorldBorder().contains(position)
                && world.getBlockState(position).isAir();
    }

    private static boolean hasSafePlayerActionSupport(ServerWorld world, BlockPos position) {
        if (!world.isChunkLoaded(position)
                || !world.isInBuildLimit(position)
                || !world.getWorldBorder().contains(position)) {
            return false;
        }
        BlockState state = world.getBlockState(position);
        return state.isSolidBlock(world, position)
                && isSafePlayerActionSupportBlock(Registries.BLOCK.getId(state.getBlock()));
    }

    static boolean isSafePlayerActionSupportBlock(Identifier blockId) {
        if (blockId == null || !"minecraft".equals(blockId.getNamespace())) {
            return false;
        }
        return switch (blockId.getPath()) {
            case "stone", "granite", "diorite", "andesite", "deepslate", "cobbled_deepslate", "cobblestone",
                    "dirt", "grass_block", "coarse_dirt", "podzol", "mycelium", "moss_block", "tuff", "clay",
                    "sandstone", "red_sandstone", "end_stone", "netherrack", "bedrock", "oak_planks" -> true;
            default -> false;
        };
    }

    private static boolean isImmediatelyAdjacent(BlockPos primary, BlockPos secondary) {
        return Math.abs(secondary.getX() - primary.getX())
                        + Math.abs(secondary.getY() - primary.getY())
                        + Math.abs(secondary.getZ() - primary.getZ())
                == 1;
    }

    private static void restoreDistinctSessionView(
            ServerWorld world,
            ServerPlayerEntity player,
            BlockPos primary,
            DistinctSessionPlayerView firstSessionView) {
        player.networkHandler.requestTeleport(
                firstSessionView.x(),
                firstSessionView.y(),
                firstSessionView.z(),
                firstSessionView.yaw(),
                firstSessionView.pitch());
        // requestTeleport updates the base yaw/pitch and sends the client pose,
        // but a player's ray vector uses the separate LivingEntity.headYaw field.
        // Preserve head/body rotation and their interpolation history as well.
        player.setHeadYaw(firstSessionView.headYaw());
        player.setBodyYaw(firstSessionView.bodyYaw());
        player.prevHeadYaw = firstSessionView.headYaw();
        player.prevBodyYaw = firstSessionView.bodyYaw();
        world.getChunkManager().updatePosition(player);
        Vec3d restoredEye = player.getEyePos();
        Vec3d restoredLook = player.getRotationVec(1.0F);
        Vec3d restoredSample = restoredEye.add(restoredLook.multiply(0.7));
        BlockPos restoredPrimaryView = BlockPos.ofFloored(restoredSample);
        if (!restoredPrimaryView.equals(primary)) {
            throw new IllegalStateException(
                    "M3 second player's restored view does not target the committed primary cell: "
                            + "expected=" + primary + " actual=" + restoredPrimaryView
                            + " player_x=" + player.getX() + " player_y=" + player.getY()
                            + " player_z=" + player.getZ() + " yaw=" + player.getYaw()
                            + " pitch=" + player.getPitch() + " head_yaw=" + player.getHeadYaw()
                            + " body_yaw=" + player.getBodyYaw()
                            + " eye=" + restoredEye + " look=" + restoredLook + " sample=" + restoredSample);
        }
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_DISTINCT_SESSION_VIEW_RESTORED primary_position=%s "
                        + "source_uuid=%s player_uuid=%s x=%.3f y=%.3f z=%.3f "
                        + "yaw=%.3f pitch=%.3f head_yaw=%.3f body_yaw=%.3f "
                        + "primary_ray_match=true exact_player=true%n",
                primary,
                firstSessionView.playerUuid(),
                player.getUuid(),
                player.getX(),
                player.getY(),
                player.getZ(),
                player.getYaw(),
                player.getPitch(),
                player.getHeadYaw(),
                player.getBodyYaw());
    }

    private static void repositionDistinctSessionForFabricMutation(
            ServerWorld world,
            ServerPlayerEntity player,
            BlockPos primary,
            BlockPos secondary,
            DistinctSessionPlayerView firstSessionView) {
        int directionX = secondary.getX() - primary.getX();
        int directionZ = secondary.getZ() - primary.getZ();
        if (secondary.getY() != primary.getY()
                || Math.abs(directionX) + Math.abs(directionZ) != 1
                || !isWithinSameRegion(primary, secondary)) {
            throw new IllegalStateException(
                    "M3 Fabric callback secondary target must be horizontally adjacent in the same region");
        }

        int[][] perpendicularSides = {{-directionZ, directionX}, {directionZ, -directionX}};
        for (int[] side : perpendicularSides) {
            double playerX = secondary.getX() + 0.5 + side[0] * 2.0;
            double playerY = secondary.getY() - 1.0;
            double playerZ = secondary.getZ() + 0.5 + side[1] * 2.0;
            BlockPos feet = BlockPos.ofFloored(playerX, playerY, playerZ);
            BlockPos floor = feet.down();
            BlockPos head = feet.up();
            Box destinationBox = player.getBoundingBox().offset(
                    playerX - player.getX(), playerY - player.getY(), playerZ - player.getZ());
            if (!world.isChunkLoaded(feet)
                    || !world.isInBuildLimit(floor)
                    || !world.getWorldBorder().contains(feet)
                    || !isSafeLoadedAir(world, feet)
                    || !isSafeLoadedAir(world, head)
                    || !world.getFluidState(feet).isEmpty()
                    || !world.getFluidState(head).isEmpty()
                    || !hasSafePlayerActionSupport(world, floor)
                    || !world.isSpaceEmpty(player, destinationBox)) {
                continue;
            }

            int lookX = -side[0];
            int lookZ = -side[1];
            float yaw = lookX > 0 ? -90.0F : lookX < 0 ? 90.0F : lookZ > 0 ? 0.0F : 180.0F;
            Vec3d look = cardinalLook(yaw);
            Vec3d eye = new Vec3d(playerX, playerY + player.getStandingEyeHeight(), playerZ);
            BlockPos sampledTarget = BlockPos.ofFloored(eye.add(look.multiply(1.7)));
            BlockPos rayTarget = world.raycast(new RaycastContext(
                            eye,
                            eye.add(look.multiply(6.0)),
                            RaycastContext.ShapeType.OUTLINE,
                            RaycastContext.FluidHandling.NONE,
                            player))
                    .getBlockPos();
            if (!sampledTarget.equals(secondary) || !rayTarget.equals(secondary) || rayTarget.equals(primary)) {
                continue;
            }

            player.networkHandler.requestTeleport(playerX, playerY, playerZ, yaw, 0.0F);
            player.setHeadYaw(yaw);
            player.setBodyYaw(yaw);
            player.prevHeadYaw = yaw;
            player.prevBodyYaw = yaw;
            world.getChunkManager().updatePosition(player);
            Vec3d actualEye = player.getEyePos();
            Vec3d actualLook = player.getRotationVec(1.0F);
            BlockPos actualSample = BlockPos.ofFloored(actualEye.add(actualLook.multiply(1.7)));
            BlockPos actualRayTarget = world.raycast(new RaycastContext(
                            actualEye,
                            actualEye.add(actualLook.multiply(6.0)),
                            RaycastContext.ShapeType.OUTLINE,
                            RaycastContext.FluidHandling.NONE,
                            player))
                    .getBlockPos();
            if (!actualSample.equals(secondary) || !actualRayTarget.equals(secondary)) {
                throw new IllegalStateException(
                        "M3 second session's repositioned view does not raycast to the adjacent Glass target: "
                                + "expected=" + secondary + " sample=" + actualSample + " ray=" + actualRayTarget);
            }
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_DISTINCT_SESSION_VIEW_REPOSITIONED primary_position=%s "
                            + "secondary_position=%s source_uuid=%s player_uuid=%s "
                            + "x=%.3f y=%.3f z=%.3f yaw=%.3f pitch=%.3f head_yaw=%.3f body_yaw=%.3f "
                            + "primary_ray_match=false secondary_ray_match=true primary_occluded=false "
                            + "exact_player=true%n",
                    primary,
                    secondary,
                    firstSessionView.playerUuid(),
                    player.getUuid(),
                    player.getX(),
                    player.getY(),
                    player.getZ(),
                    player.getYaw(),
                    player.getPitch(),
                    player.getHeadYaw(),
                    player.getBodyYaw());
            return;
        }
        throw new IllegalStateException(
                "M3 Fabric callback fixture found no safe loaded side view that directly raycasts to the adjacent "
                        + "Glass target without changing terrain: primary=" + primary + " secondary=" + secondary);
    }

    private static boolean hasSafeDistinctSessionSideView(
            ServerWorld world, ServerPlayerEntity player, BlockPos primary, BlockPos secondary) {
        int directionX = secondary.getX() - primary.getX();
        int directionZ = secondary.getZ() - primary.getZ();
        if (secondary.getY() != primary.getY()
                || Math.abs(directionX) + Math.abs(directionZ) != 1
                || !isSafeLoadedAir(world, secondary)) {
            return false;
        }
        int[][] sides = {{-directionZ, directionX}, {directionZ, -directionX}};
        for (int[] side : sides) {
            double playerX = secondary.getX() + 0.5 + side[0] * 2.0;
            double playerY = secondary.getY() - 1.0;
            double playerZ = secondary.getZ() + 0.5 + side[1] * 2.0;
            BlockPos feet = BlockPos.ofFloored(playerX, playerY, playerZ);
            BlockPos floor = feet.down();
            BlockPos head = feet.up();
            Box destinationBox = player.getBoundingBox().offset(
                    playerX - player.getX(), playerY - player.getY(), playerZ - player.getZ());
            if (!world.isChunkLoaded(feet)
                    || !world.isInBuildLimit(floor)
                    || !world.getWorldBorder().contains(feet)
                    || !isSafeLoadedAir(world, feet)
                    || !isSafeLoadedAir(world, head)
                    || !world.getFluidState(feet).isEmpty()
                    || !world.getFluidState(head).isEmpty()
                    || !hasSafePlayerActionSupport(world, floor)
                    || !world.isSpaceEmpty(player, destinationBox)) {
                continue;
            }

            int lookX = -side[0];
            int lookZ = -side[1];
            float yaw = lookX > 0 ? -90.0F : lookX < 0 ? 90.0F : lookZ > 0 ? 0.0F : 180.0F;
            Vec3d look = cardinalLook(yaw);
            Vec3d eye = new Vec3d(playerX, playerY + player.getStandingEyeHeight(), playerZ);
            if (!BlockPos.ofFloored(eye.add(look.multiply(1.7))).equals(secondary)) {
                continue;
            }
            if (world.raycast(new RaycastContext(
                            eye,
                            eye.add(look.multiply(1.7)),
                            RaycastContext.ShapeType.OUTLINE,
                            RaycastContext.FluidHandling.NONE,
                            player))
                    .getType() != net.minecraft.util.hit.HitResult.Type.MISS) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static boolean isWithinSameRegion(BlockPos primary, BlockPos secondary) {
        return (primary.getX() >> 9) == (secondary.getX() >> 9)
                && (primary.getZ() >> 9) == (secondary.getZ() >> 9);
    }

    private static BlockPos playerActionForwardTarget(ServerPlayerEntity player, BlockPos primaryTarget) {
        if (!(player.getWorld() instanceof ServerWorld world)) {
            throw new IllegalStateException("M3 cross-target fixture requires a live ServerWorld player");
        }
        BlockPos target = playerActionForwardTarget(
                primaryTarget,
                player.getEyePos(),
                player.getRotationVec(1.0F));
        if (!world.isChunkLoaded(target)
                || !world.isInBuildLimit(target)
                || !world.getWorldBorder().contains(target)) {
            throw new IllegalStateException(
                    "M3 cross-target fixture requires the immediately adjacent forward block in a loaded MCA region: "
                            + "primary=" + primaryTarget + " secondary=" + target);
        }
        return target;
    }

    static BlockPos playerActionForwardTarget(BlockPos primaryTarget, Vec3d eyePosition, Vec3d look) {
        if (primaryTarget == null
                || eyePosition == null
                || look == null
                || !Double.isFinite(eyePosition.x)
                || !Double.isFinite(eyePosition.y)
                || !Double.isFinite(eyePosition.z)
                || !Double.isFinite(look.x)
                || !Double.isFinite(look.y)
                || !Double.isFinite(look.z)
                || look.lengthSquared() < 1.0e-12) {
            throw new IllegalStateException(
                    "M3 cross-target view ray is invalid for its primary block: primary=" + primaryTarget);
        }

        double[] origins = {eyePosition.x, eyePosition.y, eyePosition.z};
        double[] directions = {look.x, look.y, look.z};
        int[] coordinates = {primaryTarget.getX(), primaryTarget.getY(), primaryTarget.getZ()};
        double[] entries = new double[3];
        double[] exits = new double[3];
        int[] steps = new int[3];
        for (int axis = 0; axis < 3; axis++) {
            double minimum = coordinates[axis];
            double maximum = minimum + 1.0;
            double origin = origins[axis];
            double direction = directions[axis];
            if (Math.abs(direction) < 1.0e-12) {
                if (origin <= minimum || origin >= maximum) {
                    throw new IllegalStateException(
                            "M3 cross-target view ray does not pass through the primary block interior: primary="
                                    + primaryTarget);
                }
                entries[axis] = Double.NEGATIVE_INFINITY;
                exits[axis] = Double.POSITIVE_INFINITY;
                continue;
            }
            double minimumIntersection = (minimum - origin) / direction;
            double maximumIntersection = (maximum - origin) / direction;
            entries[axis] = Math.min(minimumIntersection, maximumIntersection);
            exits[axis] = Math.max(minimumIntersection, maximumIntersection);
            steps[axis] = direction > 0.0 ? 1 : -1;
        }

        double rayEntry = Math.max(entries[0], Math.max(entries[1], entries[2]));
        double rayExit = Math.min(exits[0], Math.min(exits[1], exits[2]));
        if (rayEntry < 0.0 || !Double.isFinite(rayExit) || rayExit <= rayEntry + 1.0e-9) {
            throw new IllegalStateException(
                    "M3 cross-target view ray does not enter the primary block from outside: primary="
                            + primaryTarget);
        }

        int exitingAxis = -1;
        for (int axis = 0; axis < exits.length; axis++) {
            if (Math.abs(exits[axis] - rayExit) <= 1.0e-9) {
                if (exitingAxis >= 0) {
                    throw new IllegalStateException(
                            "M3 cross-target view ray exits the primary block through an ambiguous edge: primary="
                                    + primaryTarget);
                }
                exitingAxis = axis;
            }
        }
        if (exitingAxis < 0 || steps[exitingAxis] == 0) {
            throw new IllegalStateException(
                    "M3 cross-target view ray has no unique adjacent block: primary=" + primaryTarget);
        }
        int[] target = coordinates.clone();
        target[exitingAxis] += steps[exitingAxis];
        return new BlockPos(target[0], target[1], target[2]);
    }

    public static boolean stage(
            MinecraftServer server, String encoded, long expectedSequence, int expectedTickCounterBefore) {
        if (server == null || !server.isOnThread()) {
            System.err.println("RS_FABRIC_M3_TRANSACTION_REJECTED reason=off-server-thread");
            return false;
        }
        if (PENDING_TICK.get() != null) {
            PENDING_TICK.remove();
            System.err.println("RS_FABRIC_M3_TRANSACTION_REJECTED reason=previous-tick-phase-incomplete");
            return false;
        }
        if (Boolean.getBoolean(JAVA_WORLD_AUTHORITY)) {
            return stageJavaOwnedWorldTick(server, encoded, expectedSequence, expectedTickCounterBefore);
        }
        BlockPos expectedPosition = markerPosition;
        if (expectedPosition == null) {
            System.err.println("RS_FABRIC_M3_TRANSACTION_REJECTED reason=marker-position-not-registered");
            return false;
        }
        final M3TickTransaction transaction;
        try {
            transaction = M3TickTransaction.decode(
                    encoded,
                    System.getProperty("rsfabric.m3.worldId", ""),
                    System.getProperty("rsfabric.m3.tickEpoch", ""),
                    M3PlayerSessionBridge.activeTickIdempotencyKey(server, expectedSequence),
                    expectedSequence,
                    expectedTickCounterBefore,
                    expectedPosition);
        } catch (IllegalArgumentException error) {
            System.err.printf(
                    "RS_FABRIC_M3_TRANSACTION_REJECTED sequence=%d reason=%s%n",
                    expectedSequence,
                    error.getMessage());
            return false;
        }
        ServerWorld world = server.getOverworld();
        BlockPos position = transaction.position();
        if (world == null
                || !"minecraft:overworld".equals(world.getRegistryKey().getValue().toString())
                || !position.equals(expectedPosition)
                || !world.isInBuildLimit(position)
                || !world.getWorldBorder().contains(position)
                || !world.isChunkLoaded(position)) {
            System.err.printf(
                    "RS_FABRIC_M3_TRANSACTION_REJECTED sequence=%d reason=marker-position-invalid "
                            + "transaction_position=%s expected_position=%s%n",
                    transaction.sequence(),
                    position,
                    expectedPosition);
            return false;
        }
        final BlockState expectedBeforeState;
        try {
            expectedBeforeState = world.getBlockState(position);
        } catch (RuntimeException | LinkageError error) {
            System.err.printf(
                    "RS_FABRIC_M3_TRANSACTION_REJECTED sequence=%d reason=before-state-read-failed error=%s%n",
                    transaction.sequence(),
                    error.getClass().getName());
            return false;
        }
        BlockState desiredState = switch (transaction.blockId()) {
            case "minecraft:gold_block" -> Blocks.GOLD_BLOCK.getDefaultState();
            case "minecraft:iron_block" -> Blocks.IRON_BLOCK.getDefaultState();
            default -> throw new IllegalStateException("validated M3 transaction escaped its block allowlist");
        };
        PendingTickInput pending = new PendingTickInput(
                server,
                world,
                new MarkerFixtureTransaction(transaction, expectedBeforeState, desiredState),
                transaction.sequence(),
                null,
                transaction.worldId(),
                transaction.epoch(),
                transaction.idempotencyKey());
        if (!pending.phase.stage(server, world, transaction.sequence())) {
            System.err.printf(
                    "RS_FABRIC_M3_TRANSACTION_REJECTED sequence=%d reason=phase-stage-failed%n",
                    transaction.sequence());
            return false;
        }
        PENDING_TICK.set(pending);
        if (transaction.sequence() == 1) {
            System.out.printf(
                    "RS_FABRIC_M3_TICK_PHASE sequence=1 phase=STAGED before_start=true%n");
        }
        return true;
    }

    private static boolean stageJavaOwnedWorldTick(
            MinecraftServer server, String encoded, long expectedSequence, int expectedTickCounterBefore) {
        final M3JavaWorldTickPermit permit;
        try {
            List<String> loadedDimensions = loadedWorldDimensions(server);
            permit = M3JavaWorldTickPermit.decode(
                    encoded,
                    System.getProperty("rsfabric.m3.worldId", ""),
                    System.getProperty("rsfabric.m3.tickEpoch", ""),
                    M3PlayerSessionBridge.activeTickIdempotencyKey(server, expectedSequence),
                    expectedSequence,
                    expectedTickCounterBefore,
                    loadedDimensions,
                    Boolean.getBoolean(RUST_WORLD_TIME));
        } catch (IllegalArgumentException error) {
            System.err.printf(
                    "RS_FABRIC_M3_JAVA_WORLD_TICK_REJECTED sequence=%d reason=%s%n",
                    expectedSequence,
                    error.getMessage());
            return false;
        }
        ServerWorld world = server.getOverworld();
        if (world == null
                || world.getServer() != server
                || !"minecraft:overworld".equals(world.getRegistryKey().getValue().toString())) {
            System.err.printf(
                    "RS_FABRIC_M3_JAVA_WORLD_TICK_REJECTED sequence=%d reason=authoritative-world-unavailable%n",
                    permit.sequence());
            return false;
        }
        PendingTickInput pending = new PendingTickInput(
                server,
                world,
                JavaWorldEmptyTick.INSTANCE,
                permit.sequence(),
                permit.worldOwnership(),
                permit.worldId(),
                permit.epoch(),
                permit.idempotencyKey());
        if (!pending.phase.stage(server, world, permit.sequence())) {
            System.err.printf(
                    "RS_FABRIC_M3_JAVA_WORLD_TICK_REJECTED sequence=%d reason=phase-stage-failed%n",
                    permit.sequence());
            return false;
        }
        boolean playerActionTransactionProbe = M3PlayerSessionBridge.playerActionTransactionProbeEnabled();
        if ((pending.rustOwnsTime("minecraft:overworld") || playerActionTransactionProbe)
                && !M3WorldTimeSaveFence.begin(server, permit.sequence())) {
            pending.phase.fail();
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_TIME_REJECTED sequence=%d reason=persistence-fence-unavailable%n",
                    permit.sequence());
            return false;
        }
        if (pending.rustOwnsTime("minecraft:overworld")) {
            ServerWorldProperties properties =
                    ((M3ServerWorldPropertiesAccessor) (Object) world).rsfabric$getWorldProperties();
            if (!WORLD_TIME_WRITE_GUARD.activate(
                    server,
                    properties,
                    permit.worldId(),
                    permit.epoch(),
                    permit.sequence(),
                    properties.getTime(),
                    properties.getTimeOfDay(),
                    Thread.currentThread())) {
                pending.phase.fail();
                M3WorldTimeSaveFence.reject(server, permit.sequence(), "world-time-write-guard-unavailable");
                server.stop(false);
                System.err.printf(
                        "RS_FABRIC_M3_WORLD_TIME_REJECTED sequence=%d reason=write-guard-unavailable%n",
                        permit.sequence());
                return false;
            }
        }
        PENDING_TICK.set(pending);
        JAVA_WORLD_OWNER_MAP_TICKS.incrementAndGet();
        if (permit.sequence() == 1) {
            System.out.println("RS_FABRIC_M3_JAVA_WORLD_TICK sequence=1 phase=STAGED operation_count=0");
            for (M3WorldOwnership.Assignment assignment : permit.worldOwnership().assignments()) {
                FIRST_WORLD_OWNER_ASSIGNMENTS.put(assignment.dimensionId(), assignment);
                System.out.printf(
                        "RS_FABRIC_M3_WORLD_OWNER_ASSIGNMENT sequence=1 dimension=%s "
                                + "rust_mask=%d java_mask=%d%n",
                        assignment.dimensionId(),
                        assignment.rustOwnedMask(),
                        assignment.javaOwnedMask());
            }
            if (FIRST_WORLD_OWNER_ASSIGNMENTS.values().stream()
                    .allMatch(assignment -> assignment.rustOwnedMask() == 0)) {
                System.out.printf(
                        "RS_FABRIC_M3_WORLD_OWNER_MAP_ADMITTED sequence=1 dimensions=%d ids=%s "
                                + "rust_mask=0 java_mask=%d%n",
                        permit.worldOwnership().assignments().size(),
                        String.join("|", permit.worldOwnership().dimensions()),
                        M3WorldOwnership.KNOWN_DOMAIN_MASK);
            } else {
                System.out.printf(
                        "RS_FABRIC_M3_WORLD_OWNER_MAP_ADMITTED sequence=1 dimensions=%d "
                                + "native_time_dimensions=%s%n",
                        permit.worldOwnership().assignments().size(),
                        String.join(
                                "|",
                                FIRST_WORLD_OWNER_ASSIGNMENTS.values().stream()
                                        .filter(assignment -> assignment.rustOwnedMask() != 0)
                                        .map(M3WorldOwnership.Assignment::dimensionId)
                                        .toList()));
            }
        }
        return true;
    }

    public static boolean beginServerTick(MinecraftServer server) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null || pending.server != server || !server.isOnThread()) {
            System.err.println("RS_FABRIC_M3_TICK_PHASE_REJECTED phase=start reason=missing-or-wrong-server");
            return false;
        }
        if (!pending.phase.startServerTick(server)) {
            System.err.printf(
                    "RS_FABRIC_M3_TICK_PHASE_REJECTED phase=start sequence=%d reason=invalid-order%n",
                    pending.sequence);
            return false;
        }
        if (pending.sequence == 1) {
            String prefix = pending.isJavaWorldEmptyTick()
                    ? "RS_FABRIC_M3_JAVA_WORLD_TICK"
                    : "RS_FABRIC_M3_TICK_PHASE";
            System.out.printf("%s sequence=1 phase=START_SERVER_TICK%n", prefix);
        }
        return true;
    }

    /** Completes the staged world operation, if any, in the exact live overworld tick phase. */
    public static boolean applyAtWorldTick(ServerWorld currentWorld) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null || currentWorld == null) {
            System.err.println("RS_FABRIC_M3_TICK_PHASE_REJECTED phase=world reason=missing-transaction-or-world");
            return false;
        }
        if (pending.isJavaWorldEmptyTick() && pending.rustOwnsTime("minecraft:overworld")) {
            ServerWorldProperties properties =
                    ((M3ServerWorldPropertiesAccessor) (Object) pending.world).rsfabric$getWorldProperties();
            String rejection = WORLD_TIME_WRITE_GUARD.rejection(pending.server, pending.sequence);
            if (rejection != null || !WORLD_TIME_WRITE_GUARD.matches(
                    properties, pending.sequence, properties.getTime(), properties.getTimeOfDay())) {
                rejectWorldTimeWriteBoundary(
                        pending,
                        properties,
                        rejection == null ? "world-time-state-changed-before-world-tick" : rejection);
                return false;
            }
        }
        MinecraftServer server = currentWorld.getServer();
        M3TickPhaseState.WorldTickAction action = pending.phase.beginWorldTick(server, currentWorld);
        if (action == M3TickPhaseState.WorldTickAction.IGNORE) {
            return true;
        }
        if (action == M3TickPhaseState.WorldTickAction.REJECT) {
            System.err.printf(
                    "RS_FABRIC_M3_TICK_PHASE_REJECTED phase=world sequence=%d reason=invalid-order-or-world%n",
                    pending.sequence);
            return false;
        }

        boolean exactLiveOverworldThread = server == pending.server
                && server.isOnThread()
                && currentWorld == pending.world
                && currentWorld == server.getOverworld()
                && "minecraft:overworld".equals(currentWorld.getRegistryKey().getValue().toString());
        if (pending.isJavaWorldEmptyTick()) {
            if (!pending.phase.finishWorldTick(server, currentWorld, exactLiveOverworldThread)) {
                System.err.printf(
                        "RS_FABRIC_M3_JAVA_WORLD_TICK_REJECTED sequence=%d reason=world-phase-failed%n",
                        pending.sequence);
                return false;
            }
            long completedWorldPhases = COMPLETED_WORLD_PHASES.incrementAndGet();
            long noOpTicks = JAVA_WORLD_NOOP_TICKS.incrementAndGet();
            if (noOpTicks == 1 || noOpTicks % 100 == 0) {
                System.out.printf(
                        "RS_FABRIC_M3_JAVA_WORLD_TICK phase=WORLD_TICK sequence=%d no_op_ticks=%d "
                                + "world_phases=%d tick_batch_block_writes=0%n",
                        pending.sequence,
                        noOpTicks,
                        completedWorldPhases);
            }
            return true;
        }

        MarkerFixtureTransaction marker = (MarkerFixtureTransaction) pending.operation;
        M3TickTransaction transaction = marker.transaction();
        BlockPos position = transaction.position();
        long chunkPos = new ChunkPos(position).toLong();
        boolean applied = exactLiveOverworldThread
                && currentWorld.isInBuildLimit(position)
                && currentWorld.getWorldBorder().contains(position)
                && currentWorld.isChunkLoaded(position);
        if (applied) {
            M3WorldCommitMutation.Result<BlockState> mutation = M3WorldCommitMutation.apply(
                    new M3WorldCommitMutation.StateAccess<BlockState>() {
                        @Override
                        public BlockState read() {
                            return currentWorld.getBlockState(position);
                        }

                        @Override
                        public void write(BlockState state) {
                            currentWorld.setBlockState(position, state, 3);
                        }
                    },
                    marker.expectedBeforeState(),
                    marker.desiredState(),
                    (beforeState, afterState) -> recordWorldCommitReceipt(
                            server, transaction, beforeState, afterState),
                    () -> M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(
                            server, currentWorld, transaction.sequence(), chunkPos),
                    () -> M3UnsafeWorldSaveGuard.releaseChunkSaveAfterVerifiedRollback(
                            server, currentWorld, transaction.sequence()),
                    () -> M3UnsafeWorldSaveGuard.preventChunkSave(server, currentWorld, chunkPos));
            applied = mutation.accepted();
            M3DeferredChunkUnloads.retry(currentWorld);
            if (!applied) {
                if ("expected-state-mismatch".equals(mutation.failureReason())) {
                    System.err.printf(
                            "RS_FABRIC_M3_TRANSACTION_CONFLICT sequence=%d dimension=%s position=%s "
                                    + "staged_state=%s staged_state_id=%d live_state=%s live_state_id=%d "
                                    + "write_performed=false owner=java-callback%n",
                            transaction.sequence(),
                            transaction.dimension(),
                            position,
                            Registries.BLOCK.getId(marker.expectedBeforeState().getBlock()),
                            Block.STATE_IDS.getRawId(marker.expectedBeforeState()),
                            mutation.beforeState() == null
                                    ? "unavailable"
                                    : Registries.BLOCK.getId(mutation.beforeState().getBlock()),
                            mutation.beforeState() == null
                                    ? -1
                                    : Block.STATE_IDS.getRawId(mutation.beforeState()));
                }
                System.err.printf(
                        "RS_FABRIC_M3_TRANSACTION_MUTATION_REJECTED sequence=%d rollback_verified=%s "
                                + "chunk_save_blocked=%s reason=%s%n",
                        transaction.sequence(),
                        mutation.rollbackVerified(),
                        !mutation.rollbackVerified(),
                        mutation.failureReason());
            }
        }
        if (!pending.phase.finishWorldTick(server, currentWorld, applied)) {
            System.err.printf(
                    "RS_FABRIC_M3_TRANSACTION_REJECTED sequence=%d reason=world-phase-apply-failed%n",
                    transaction.sequence());
            return false;
        }

        COMPLETED_WORLD_PHASES.incrementAndGet();
        long appliedCount = APPLIED_TRANSACTIONS.incrementAndGet();
        LAST_SEQUENCE.set(transaction.sequence());
        LAST_BLOCK_ID = transaction.blockId();
        if (transaction.sequence() == 1) {
            System.out.println("RS_FABRIC_M3_TICK_PHASE sequence=1 phase=WORLD_TICK");
        }
        if (appliedCount == 1 || appliedCount % 20 == 0) {
            System.out.printf(
                    "RS_FABRIC_M3_TRANSACTION_APPLIED count=%d sequence=%d dimension=%s "
                            + "transaction_position=%s applied_position=%s block=%s%n",
                    appliedCount,
                    transaction.sequence(),
                    transaction.dimension(),
                    position,
                    position,
                    transaction.blockId());
        }
        return true;
    }

    private static boolean recordWorldCommitReceipt(
            MinecraftServer server,
            M3TickTransaction transaction,
            BlockState beforeState,
            BlockState afterState) {
        try {
            Class<?> bridge = Class.forName(
                    "dev.rsfabric.bridge.Phase4NativeEventBridge", true, ClassLoader.getSystemClassLoader());
            Method record = bridge.getMethod(
                    "recordM3WorldCommitReceipt",
                    Object.class,
                    long.class,
                    long.class,
                    String.class,
                    int.class,
                    int.class,
                    int.class,
                    String.class,
                    int.class,
                    String.class,
                    int.class);
            int beforeStateId = Block.STATE_IDS.getRawId(beforeState);
            int afterStateId = Block.STATE_IDS.getRawId(afterState);
            String beforeBlockId = Registries.BLOCK.getId(beforeState.getBlock()).toString();
            String afterBlockId = Registries.BLOCK.getId(afterState.getBlock()).toString();
            boolean recorded = Boolean.TRUE.equals(record.invoke(
                    null,
                    server,
                    transaction.sequence(),
                    transaction.revision(),
                    transaction.dimension(),
                    transaction.x(),
                    transaction.y(),
                    transaction.z(),
                    beforeBlockId,
                    beforeStateId,
                    afterBlockId,
                    afterStateId));
            if (recorded) {
                M3WorldCommitPersistentState.stageAppliedCommit(
                        server,
                        transaction,
                        beforeBlockId,
                        beforeStateId,
                        afterBlockId,
                        afterStateId);
            }
            if (recorded && (transaction.sequence() == 1 || transaction.sequence() % 100 == 0)) {
                System.out.printf(
                        "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT world_id=%s epoch=%s idempotency_key=%s "
                                + "sequence=%d revision=%d dimension=%s position=%d,%d,%d before=%s "
                                + "before_state_id=%d after=%s after_state_id=%d live_applied=true "
                                + "physical_writer=java durable=false%n",
                        transaction.worldId(),
                        transaction.epoch(),
                        transaction.idempotencyKey(),
                        transaction.sequence(),
                        transaction.revision(),
                        transaction.dimension(),
                        transaction.x(),
                        transaction.y(),
                        transaction.z(),
                        beforeBlockId,
                        beforeStateId,
                        afterBlockId,
                        afterStateId);
            }
            return recorded;
        } catch (ReflectiveOperationException | LinkageError error) {
            Throwable cause = error instanceof InvocationTargetException invocation && invocation.getCause() != null
                    ? invocation.getCause()
                    : error;
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_REJECTED sequence=%d reason=bridge-failure error=%s%n",
                    transaction.sequence(),
                    cause.getClass().getName());
            return false;
        }
    }

    public static boolean beginWorldDomain(ServerWorld currentWorld, M3WorldTickDomainTrace.Domain domain) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null) {
            return false;
        }
        if (currentWorld == null || domain == null) {
            pending.phase.fail();
            return false;
        }
        MinecraftServer server = currentWorld.getServer();
        if (server != pending.server || !server.isOnThread()) {
            pending.phase.fail();
            return false;
        }
        if (!pending.isJavaWorldEmptyTick()) {
            return true;
        }
        if (pending.activeWorldDomain != null) {
            pending.phase.fail();
            return false;
        }
        String dimensionId = currentWorld.getRegistryKey().getValue().toString();
        M3WorldOwnership.Assignment ownership = pending.worldOwnership == null
                ? null
                : pending.worldOwnership.assignmentFor(dimensionId);
        if (ownership != null
                && ownership.rustOwns(domain)
                && domain != M3WorldTickDomainTrace.Domain.TIME) {
            pending.phase.fail();
            return false;
        }
        if (pending.worldDomainTrace == null
                || !pending.worldDomainTrace.begin(server, currentWorld, dimensionId, domain)) {
            pending.phase.fail();
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_DOMAIN_REJECTED sequence=%d dimension=%s domain=%s boundary=begin%n",
                    pending.sequence,
                    dimensionId,
                    domain.id());
            return false;
        }
        if (pending.sequence == 1) {
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_DOMAIN_PHASE sequence=1 dimension=%s domain=%s boundary=begin%n",
                    dimensionId,
                    domain.id());
        }
        pending.activeWorldDomainWorld = currentWorld;
        pending.activeWorldDomain = domain;
        return true;
    }

    /**
     * Runs the Rust-owned portion of the pinned 1.20.1 `tickTime()` implementation.
     * The one live ServerWorldProperties instance remains canonical; Java applies Rust's
     * bounded values there and runs the vanilla scheduled-event callback between phases.
     */
    public static WorldTimeAction applyRustWorldTime(
            ServerWorld currentWorld, ServerWorldProperties worldProperties, boolean shouldTickTime) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null || !pending.isJavaWorldEmptyTick() || currentWorld == null) {
            return WorldTimeAction.JAVA;
        }
        String dimensionId = currentWorld.getRegistryKey().getValue().toString();
        if (!pending.rustOwnsTime(dimensionId)) {
            if (Boolean.getBoolean(RUST_WORLD_TIME)) {
                JAVA_WORLD_TIME_FALLBACK_TICKS_BY_DIMENSION.merge(dimensionId, 1L, Long::sum);
            }
            return WorldTimeAction.JAVA;
        }
        MinecraftServer server = currentWorld.getServer();
        if (server == null
                || server != pending.server
                || !server.isOnThread()
                || !pending.isWorldTimeDomainActive(currentWorld)
                || worldProperties == null
                || pending.worldDomainTrace == null) {
            pending.phase.fail();
            M3WorldTimeSaveFence.reject(
                    pending.server, pending.sequence, "world-time-active-domain-identity-rejected");
            return WorldTimeAction.REJECTED;
        }
        try {
            verifyWorldTimeFailureBlockDidNotPersist(currentWorld, pending.sequence);
            long gameTimeBefore = worldProperties.getTime();
            long dayTimeBefore = worldProperties.getTimeOfDay();
            if (!WORLD_TIME_WRITE_GUARD.matches(
                    worldProperties, pending.sequence, gameTimeBefore, dayTimeBefore)) {
                rejectWorldTimeWriteBoundary(
                        pending, worldProperties, "world-time-state-changed-before-rust-commit");
                return WorldTimeAction.REJECTED;
            }
            String beginEncoded = invokeWorldTimeBridge(
                    "beginM3WorldTimeTick",
                    new Class<?>[] {
                        Object.class, long.class, String.class, long.class, long.class, boolean.class
                    },
                    server,
                    pending.sequence,
                    dimensionId,
                    gameTimeBefore,
                    dayTimeBefore,
                    shouldTickTime);
            M3WorldTimeTransaction gameTime = decodeWorldTimeTransaction(
                    beginEncoded,
                    pending,
                    dimensionId,
                    shouldTickTime ? M3WorldTimeTransaction.Phase.GAME : M3WorldTimeTransaction.Phase.SKIPPED,
                    gameTimeBefore,
                    shouldTickTime ? gameTimeBefore + 1L : gameTimeBefore);
            if (!shouldTickTime) {
                long observedGameTime = worldProperties.getTime();
                if (observedGameTime != gameTime.after()
                        || !recordRustWorldTimeCommit(server, gameTime, observedGameTime)) {
                    throw new IllegalStateException("Rust-owned skipped game-time value was not committed");
                }
                pending.markRustTimeComplete(currentWorld);
                long dayTime = worldProperties.getTimeOfDay();
                reportRustWorldTime(gameTime, dayTime, dayTime, false, false);
                return WorldTimeAction.RUST_APPLIED;
            }

            // Match ServerWorld.tickTime bytecode: update game time, then process the
            // server's scheduled events using that exact value.
            if (!writeRustWorldTime(
                    server, worldProperties, WorldTimeField.GAME_TIME, gameTime.after())) {
                throw new IllegalStateException("Rust game-time setter permit was not consumed exactly once");
            }
            long observedGameTime = worldProperties.getTime();
            if (observedGameTime != gameTime.after()
                    || !recordRustWorldTimeCommit(server, gameTime, observedGameTime)) {
                throw new IllegalStateException("Rust-owned game-time value was not committed");
            }
            scheduleWorldTimeFinishFailureEventIfRequested(pending, worldProperties, gameTime.after());
            scheduleWorldTimeDisconnectSaveEventIfRequested(pending, worldProperties, gameTime.after());
            scheduleWorldTimeCallbackWriteIfRequested(pending, worldProperties, gameTime.after());
            scheduleWorldTimeUnknownCallbackWriteIfRequested(pending, worldProperties, gameTime.after(), false);
            worldProperties.getScheduledEvents().processEvents(server, gameTime.after());
            if (!WORLD_TIME_WRITE_GUARD.scheduledEventCallbacksComplete(
                    server, pending.sequence, Thread.currentThread())) {
                throw new IllegalStateException("registered scheduled-event callback did not complete exactly once");
            }

            injectWorldTimeFinishFailureIfRequested(pending.sequence);

            long gameTimeAfterScheduledEvents = worldProperties.getTime();
            dayTimeBefore = worldProperties.getTimeOfDay();
            if (!WORLD_TIME_WRITE_GUARD.matches(
                    worldProperties, pending.sequence, gameTimeAfterScheduledEvents, dayTimeBefore)) {
                throw new IllegalStateException("Java callback changed a Rust-owned world-time field");
            }
            boolean doDaylightCycle = worldProperties.getGameRules().getBoolean(GameRules.DO_DAYLIGHT_CYCLE);
            String finishEncoded = invokeWorldTimeBridge(
                    "finishM3WorldTimeTick",
                    new Class<?>[] {
                        Object.class, long.class, String.class, long.class, long.class, boolean.class
                    },
                    server,
                    pending.sequence,
                    dimensionId,
                    gameTimeAfterScheduledEvents,
                    dayTimeBefore,
                    doDaylightCycle);
            M3WorldTimeTransaction dayTime = decodeWorldTimeTransaction(
                    finishEncoded,
                    pending,
                    dimensionId,
                    M3WorldTimeTransaction.Phase.DAY,
                    dayTimeBefore,
                    doDaylightCycle ? dayTimeBefore + 1L : dayTimeBefore);
            if (doDaylightCycle) {
                if (!writeRustWorldTime(
                        server, worldProperties, WorldTimeField.DAY_TIME, dayTime.after())) {
                    throw new IllegalStateException("Rust day-time setter permit was not consumed exactly once");
                }
            }
            long observedDayTime = worldProperties.getTimeOfDay();
            if (observedDayTime != dayTime.after()
                    || !recordRustWorldTimeCommit(server, dayTime, observedDayTime)) {
                throw new IllegalStateException("Rust-owned day-time value was not committed");
            }
            if (!WORLD_TIME_WRITE_GUARD.matches(
                    worldProperties, pending.sequence, worldProperties.getTime(), observedDayTime)) {
                throw new IllegalStateException("Rust-owned world time diverged before the tick callback boundary");
            }
            pending.markRustTimeComplete(currentWorld);
            reportRustWorldTime(gameTime, dayTime.before(), observedDayTime, true, doDaylightCycle);
            return WorldTimeAction.RUST_APPLIED;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            Throwable cause = error instanceof InvocationTargetException invocation && invocation.getCause() != null
                    ? invocation.getCause()
                    : error;
            pending.phase.fail();
            M3WorldTimeSaveFence.reject(pending.server, pending.sequence, "world-time-transaction-rejected");
            if (INJECTED_WORLD_TIME_FINISH_FAILURE_SEQUENCE.get() == pending.sequence) {
                attemptDirectWorldSaveAfterRejectedTick(
                        currentWorld, pending.sequence, "world-time-transaction-rejected");
            }
            String errorMessage = String.valueOf(cause.getMessage()).replace('\n', ' ').replace('\r', ' ');
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_TIME_REJECTED sequence=%d dimension=%s reason=transaction-failed "
                            + "error=%s message=%s%n",
                    pending.sequence,
                    dimensionId,
                    cause.getClass().getName(),
                    errorMessage);
            return WorldTimeAction.REJECTED;
        }
    }

    private static String invokeWorldTimeBridge(String methodName, Class<?>[] parameterTypes, Object... arguments)
            throws ReflectiveOperationException {
        Class<?> bridge = Class.forName("dev.rsfabric.bridge.Phase4NativeEventBridge", true, ClassLoader.getSystemClassLoader());
        Method method = bridge.getMethod(methodName, parameterTypes);
        Object result = method.invoke(null, arguments);
        if (!(result instanceof String encoded) || encoded.isEmpty()) {
            throw new IllegalStateException("Rust returned no M3 world-time transaction");
        }
        return encoded;
    }

    private static Object invokeWorldTimeCallbackBridge(
            String methodName, Class<?>[] parameterTypes, Object... arguments)
            throws ReflectiveOperationException {
        Class<?> bridge = Class.forName(
                "dev.rsfabric.bridge.Phase4NativeEventBridge", true, ClassLoader.getSystemClassLoader());
        Method method = bridge.getMethod(methodName, parameterTypes);
        return method.invoke(null, arguments);
    }

    private static boolean recordRustWorldTimeCommit(
            MinecraftServer server, M3WorldTimeTransaction transaction, long observedValue)
            throws ReflectiveOperationException {
        Class<?> bridge = Class.forName(
                "dev.rsfabric.bridge.Phase4NativeEventBridge", true, ClassLoader.getSystemClassLoader());
        Method method = bridge.getMethod(
                "recordM3WorldTimeCommit", Object.class, long.class, String.class, String.class, long.class);
        Object result = method.invoke(
                null,
                server,
                transaction.sequence(),
                transaction.dimension(),
                transaction.phase().wireValue(),
                observedValue);
        return Boolean.TRUE.equals(result);
    }

    private static M3WorldTimeTransaction decodeWorldTimeTransaction(
            String encoded,
            PendingTickInput pending,
            String dimensionId,
            M3WorldTimeTransaction.Phase phase,
            long before,
            long after) {
        return M3WorldTimeTransaction.decode(
                encoded,
                pending.worldId,
                pending.epoch,
                pending.idempotencyKey,
                pending.sequence,
                dimensionId,
                phase,
                before,
                after);
    }

    private static void reportRustWorldTime(
            M3WorldTimeTransaction gameTime,
            long dayTimeBefore,
            long dayTimeAfter,
            boolean shouldTickTime,
            boolean doDaylightCycle) {
        long count = RUST_WORLD_TIME_DOMAIN_TICKS.incrementAndGet();
        if (count == 1 || count % 100 == 0) {
            System.out.printf(
                    "RS_FABRIC_M3_RUST_WORLD_TIME_APPLIED count=%d sequence=%d dimension=%s "
                            + "should_tick_time=%s game_before=%d game_after=%d day_before=%d day_after=%d "
                            + "daylight_cycle=%s owner=rust java_commit_adapter=true%n",
                    count,
                    gameTime.sequence(),
                    gameTime.dimension(),
                    shouldTickTime,
                    gameTime.before(),
                    gameTime.after(),
                    dayTimeBefore,
                    dayTimeAfter,
                    doDaylightCycle);
        }
    }

    private static long configuredWorldTimeFinishFailureSequence() {
        String configured = System.getProperty(WORLD_TIME_FINISH_FAILURE_SEQUENCE);
        if (configured == null) {
            return 0;
        }
        final long requestedSequence;
        try {
            requestedSequence = Long.parseLong(configured);
        } catch (NumberFormatException error) {
            throw new IllegalStateException("invalid world-time finish failure injection sequence", error);
        }
        if (requestedSequence <= 0 || !Long.toString(requestedSequence).equals(configured)) {
            throw new IllegalStateException("world-time finish failure injection sequence is not canonical");
        }
        return requestedSequence;
    }

    private static long configuredWorldTimeFailureEventSequence() {
        String configured = System.getProperty(WORLD_TIME_FAILURE_EVENT_SEQUENCE);
        if (configured == null) {
            return configuredWorldTimeFinishFailureSequence();
        }
        final long requestedSequence;
        try {
            requestedSequence = Long.parseLong(configured);
        } catch (NumberFormatException error) {
            throw new IllegalStateException("invalid world-time failure event sequence", error);
        }
        if (requestedSequence <= 0 || !Long.toString(requestedSequence).equals(configured)) {
            throw new IllegalStateException("world-time failure event sequence is not canonical");
        }
        return requestedSequence;
    }

    private static void verifyWorldTimeFailureBlockDidNotPersist(ServerWorld world, long sequence) {
        if (sequence != 1
                || !Boolean.getBoolean(WORLD_TIME_FAILURE_RELOAD_BLOCK_AIR)
                || !WORLD_TIME_FAILURE_RELOAD_BLOCK_VERIFIED.compareAndSet(false, true)) {
            return;
        }
        BlockState persistedState = world.getBlockState(WORLD_TIME_FINISH_FAILURE_POSITION);
        if (!persistedState.isAir()) {
            throw new IllegalStateException(
                    "world-time failure block unexpectedly persisted across server restart: "
                            + Registries.BLOCK.getId(persistedState.getBlock()));
        }
        System.err.printf(
                "RS_FABRIC_M3_WORLD_TIME_FAILURE_RELOAD_BLOCK_AIR sequence=%d dimension=%s position=%s "
                        + "block=%s%n",
                sequence,
                world.getRegistryKey().getValue(),
                WORLD_TIME_FINISH_FAILURE_POSITION,
                Registries.BLOCK.getId(persistedState.getBlock()));
    }

    private static long configuredWorldTimeDisconnectSaveSequence() {
        String configured = System.getProperty(WORLD_TIME_DISCONNECT_SAVE_SEQUENCE);
        if (configured == null) {
            return 0;
        }
        final long requestedSequence;
        try {
            requestedSequence = Long.parseLong(configured);
        } catch (NumberFormatException error) {
            throw new IllegalStateException("invalid world-time disconnect-save injection sequence", error);
        }
        if (requestedSequence <= 0 || !Long.toString(requestedSequence).equals(configured)) {
            throw new IllegalStateException("world-time disconnect-save injection sequence is not canonical");
        }
        return requestedSequence;
    }

    private static void scheduleWorldTimeDisconnectSaveEventIfRequested(
            PendingTickInput pending, ServerWorldProperties worldProperties, long triggerTime) {
        if (configuredWorldTimeDisconnectSaveSequence() != pending.sequence) {
            return;
        }
        worldProperties.getScheduledEvents().setEvent(
                WORLD_TIME_DISCONNECT_SAVE_EVENT,
                triggerTime,
                (server, scheduledEvents, eventTime) -> {
                    List<ServerPlayerEntity> players = server.getPlayerManager().getPlayerList();
                    if (players.size() != 1) {
                        throw new IllegalStateException(
                                "M3 world-time disconnect-save probe requires exactly one connected player");
                    }
                    ServerPlayerEntity player = players.get(0);
                    ServerWorld world = server.getOverworld();
                    BoatEntity boat = new BoatEntity(EntityType.BOAT, world);
                    boat.refreshPositionAndAngles(player.getX(), player.getY(), player.getZ(), 0.0F, 0.0F);
                    if (!world.spawnEntity(boat)) {
                        throw new IllegalStateException("M3 world-time disconnect-save probe could not spawn its boat");
                    }
                    PigEntity passenger = new PigEntity(EntityType.PIG, world);
                    passenger.refreshPositionAndAngles(player.getX(), player.getY(), player.getZ(), 0.0F, 0.0F);
                    if (!world.spawnEntity(passenger)
                            || !passenger.startRiding(boat, true)
                            || !player.startRiding(boat, true)
                            || player.getRootVehicle() != boat
                            || !boat.getPassengerList().contains(passenger)) {
                        throw new IllegalStateException(
                                "M3 world-time disconnect-save probe could not mount its player and pig passenger");
                    }
                    ItemStack diamond = new ItemStack(Items.DIAMOND);
                    if (!player.getInventory().insertStack(diamond) || !diamond.isEmpty()) {
                        throw new IllegalStateException(
                                "M3 world-time disconnect-save probe could not mutate player inventory");
                    }
                    player.increaseStat(Stats.CUSTOM.getOrCreateStat(Stats.PLAY_TIME), 1);
                    Advancement rootAdvancement = server.getAdvancementLoader()
                            .get(Identifier.of("minecraft", "story/root"));
                    if (rootAdvancement == null
                            || !player.getAdvancementTracker().grantCriterion(rootAdvancement, "crafting_table")) {
                        throw new IllegalStateException(
                                "M3 world-time disconnect-save probe could not mutate player advancement state");
                    }
                    BlockState before = world.getBlockState(WORLD_TIME_DISCONNECT_SAVE_POSITION);
                    if (!before.isAir()
                            || !world.setBlockState(
                                    WORLD_TIME_DISCONNECT_SAVE_POSITION,
                                    Blocks.GOLD_BLOCK.getDefaultState(),
                                    3)
                            || !world.getBlockState(WORLD_TIME_DISCONNECT_SAVE_POSITION)
                                    .isOf(Blocks.GOLD_BLOCK)) {
                        throw new IllegalStateException(
                                "M3 world-time disconnect-save probe could not mutate its chunk");
                    }
                    UUID playerUuid = player.getUuid();
                    UUID boatUuid = boat.getUuid();
                    UUID passengerUuid = passenger.getUuid();
                    server.getPlayerManager().remove(player);
                    if (server.getPlayerManager().getPlayer(playerUuid) != player
                            || !player.hasVehicle()
                            || player.getRootVehicle() != boat
                            || !boat.getPassengerList().contains(passenger)) {
                        throw new IllegalStateException(
                                "M3 world-time disconnect-save probe did not preserve the mounted player until ACK");
                    }
                    System.err.printf(
                            "RS_FABRIC_M3_WORLD_TIME_DISCONNECT_SAVE_APPLIED sequence=%d event=%s "
                                    + "scheduled_time=%d player_uuid=%s vehicle_uuid=%s passenger_uuid=%s "
                                    + "inventory_mutation=minecraft:diamond removal_deferred=true mounted=true%n",
                            pending.sequence,
                            WORLD_TIME_DISCONNECT_SAVE_EVENT,
                            eventTime,
                            playerUuid,
                            boatUuid,
                            passengerUuid);
                    if (!INJECTED_WORLD_TIME_DISCONNECT_SAVE_SEQUENCE.compareAndSet(0, pending.sequence)) {
                        throw new IllegalStateException("M3 world-time disconnect-save probe ran more than once");
                    }
                    if (configuredWorldTimeFinishFailureSequence() == pending.sequence) {
                        System.err.printf(
                                "RS_FABRIC_M3_WORLD_TIME_DISCONNECT_REMOVAL_PENDING sequence=%d uuid=%s "
                                        + "connection_close=server-shutdown%n",
                                pending.sequence,
                                playerUuid);
                    } else {
                        player.networkHandler.disconnect(Text.literal("M3 world-time disconnect-save probe"));
                    }
                });
    }

    private static void scheduleWorldTimeCallbackWriteIfRequested(
            PendingTickInput pending, ServerWorldProperties worldProperties, long triggerTime) {
        if (configuredWorldTimeCallbackWriteSequence() != pending.sequence) {
            return;
        }
        TimerCallback<MinecraftServer> unknownCallback = (server, scheduledEvents, eventTime) -> {
            try {
                Object grant = invokeWorldTimeCallbackBridge(
                        "authorizeM3WorldTimeCallbackWrite",
                        new Class<?>[] {
                            Object.class,
                            String.class,
                            String.class,
                            long.class,
                            long.class,
                            String.class,
                            String.class,
                            String.class,
                            long.class,
                            long.class,
                            long.class
                        },
                        server,
                        pending.worldId.toString(),
                        pending.epoch.toString(),
                        pending.sequence,
                        1L,
                        "minecraft:overworld",
                        WORLD_TIME_UNKNOWN_CALLBACK_EVENT,
                        "day",
                        worldProperties.getTime(),
                        worldProperties.getTimeOfDay(),
                        12_344L);
                if (!(grant instanceof String encodedGrant) || !encodedGrant.isEmpty()) {
                    throw new IllegalStateException("Rust granted a time write to an unknown callback");
                }
                System.out.printf(
                        "RS_FABRIC_M3_WORLD_TIME_CALLBACK_WRITE_UNKNOWN_DENIED sequence=%d event=%s "
                                + "callback_id=%s scheduled_time=%d%n",
                        pending.sequence,
                        WORLD_TIME_UNKNOWN_CALLBACK_EVENT,
                        WORLD_TIME_UNKNOWN_CALLBACK_EVENT,
                        eventTime);
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Rust did not deny the unknown scheduled callback", error);
            }
        };
        worldProperties.getScheduledEvents().setEvent(
                WORLD_TIME_UNKNOWN_CALLBACK_EVENT, triggerTime, unknownCallback);

        TimerCallback<MinecraftServer> callback = (server, scheduledEvents, eventTime) -> {
            if (configuredWorldTimeUnknownCallbackWriteSequence() == pending.sequence) {
                scheduleWorldTimeUnknownCallbackWriteIfRequested(pending, worldProperties, eventTime, true);
            }
            long before = worldProperties.getTimeOfDay();
            long requested = 12_345L;
            worldProperties.setTimeOfDay(requested);
            if (worldProperties.getTimeOfDay() != requested) {
                throw new IllegalStateException("M3 scheduled callback write did not persist in memory");
            }
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_TIME_CALLBACK_WRITE_PROBE_APPLIED sequence=%d event=%s "
                            + "callback_id=%s scheduled_time=%d field=day before=%d after=%d%n",
                    pending.sequence,
                    WORLD_TIME_CALLBACK_WRITE_EVENT,
                    M3WorldTimeCallbackTransaction.CALLBACK_ID,
                    eventTime,
                    before,
                    requested);
        };
        if (!WORLD_TIME_WRITE_GUARD.registerScheduledEventCallback(
                pending.server,
                worldProperties,
                worldProperties.getScheduledEvents(),
                pending.sequence,
                "minecraft:overworld",
                M3WorldTimeCallbackTransaction.CALLBACK_ID,
                callback,
                triggerTime,
                worldProperties.getTime(),
                worldProperties.getTimeOfDay(),
                Thread.currentThread())) {
            throw new IllegalStateException("could not register the exact scheduled-event callback instance");
        }
        worldProperties.getScheduledEvents().setEvent(
                WORLD_TIME_CALLBACK_WRITE_EVENT,
                triggerTime,
                callback);
    }

    private static long configuredWorldTimeCallbackWriteSequence() {
        String configured = System.getProperty(WORLD_TIME_CALLBACK_WRITE_SEQUENCE);
        if (configured == null) {
            return 0;
        }
        final long requestedSequence;
        try {
            requestedSequence = Long.parseLong(configured);
        } catch (NumberFormatException error) {
            throw new IllegalStateException("invalid world-time callback-write injection sequence", error);
        }
        if (requestedSequence <= 0 || !Long.toString(requestedSequence).equals(configured)) {
            throw new IllegalStateException("world-time callback-write injection sequence is not canonical");
        }
        return requestedSequence;
    }

    private static void scheduleWorldTimeUnknownCallbackWriteIfRequested(
            PendingTickInput pending,
            ServerWorldProperties worldProperties,
            long triggerTime,
            boolean processAsNestedCallback) {
        if (configuredWorldTimeUnknownCallbackWriteSequence() != pending.sequence) {
            return;
        }
        if (!processAsNestedCallback && configuredWorldTimeCallbackWriteSequence() == pending.sequence) {
            return;
        }
        TimerCallback<MinecraftServer> callback = (server, scheduledEvents, eventTime) -> {
            long before = worldProperties.getTimeOfDay();
            long attempted = 12_344L;
            worldProperties.setTimeOfDay(attempted);
            long after = worldProperties.getTimeOfDay();
            boolean unchanged = after == before;
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_TIME_UNKNOWN_CALLBACK_WRITE_PROBE_BLOCKED sequence=%d event=%s "
                            + "scheduled_time=%d field=day before=%d attempted=%d after=%d unchanged=%s%n",
                    pending.sequence,
                    WORLD_TIME_UNKNOWN_CALLBACK_WRITE_EVENT,
                    eventTime,
                    before,
                    attempted,
                    after,
                    unchanged);
            if (!unchanged) {
                throw new IllegalStateException("unknown scheduled callback changed Rust-owned day time");
            }
        };
        worldProperties.getScheduledEvents().setEvent(
                WORLD_TIME_UNKNOWN_CALLBACK_WRITE_EVENT, triggerTime, callback);
        if (processAsNestedCallback) {
            worldProperties.getScheduledEvents().processEvents(pending.server, triggerTime);
        }
    }

    private static long configuredWorldTimeUnknownCallbackWriteSequence() {
        String configured = System.getProperty(WORLD_TIME_UNKNOWN_CALLBACK_WRITE_SEQUENCE);
        if (configured == null) {
            return 0;
        }
        final long requestedSequence;
        try {
            requestedSequence = Long.parseLong(configured);
        } catch (NumberFormatException error) {
            throw new IllegalStateException("invalid unknown world-time callback-write injection sequence", error);
        }
        if (requestedSequence <= 0 || !Long.toString(requestedSequence).equals(configured)) {
            throw new IllegalStateException("unknown world-time callback-write injection sequence is not canonical");
        }
        return requestedSequence;
    }

    private static void scheduleWorldTimeFinishFailureEventIfRequested(
            PendingTickInput pending, ServerWorldProperties worldProperties, long triggerTime) {
        // The combined rejection fixture already mutates this world in its disconnect event.
        if (configuredWorldTimeFailureEventSequence() != pending.sequence
                || configuredWorldTimeDisconnectSaveSequence() == pending.sequence) {
            return;
        }
        worldProperties.getScheduledEvents().setEvent(
                WORLD_TIME_FINISH_FAILURE_EVENT,
                triggerTime,
                (server, scheduledEvents, eventTime) -> {
                    ServerWorld world = server.getOverworld();
                    List<ServerPlayerEntity> players = server.getPlayerManager().getPlayerList();
                    if (players.size() != 1) {
                        throw new IllegalStateException(
                                "M3 world-time scheduled failure probe requires exactly one connected player");
                    }
                    ServerPlayerEntity player = players.get(0);
                    ItemStack diamond = new ItemStack(Items.DIAMOND);
                    if (!player.getInventory().insertStack(diamond) || !diamond.isEmpty()) {
                        throw new IllegalStateException(
                                "M3 world-time scheduled failure probe could not mutate player inventory");
                    }
                    BlockState before = world.getBlockState(WORLD_TIME_FINISH_FAILURE_POSITION);
                    if (!before.isAir()
                            || !world.setBlockState(
                                    WORLD_TIME_FINISH_FAILURE_POSITION, Blocks.GOLD_BLOCK.getDefaultState(), 3)
                            || !world.getBlockState(WORLD_TIME_FINISH_FAILURE_POSITION).isOf(Blocks.GOLD_BLOCK)) {
                        throw new IllegalStateException("M3 world-time scheduled failure probe could not mutate its chunk");
                    }
                    System.err.printf(
                            "RS_FABRIC_M3_WORLD_TIME_SCHEDULED_EVENT_APPLIED sequence=%d event=%s "
                                    + "scheduled_time=%d dimension=%s position=%s before=%s after=%s "
                                    + "player_uuid=%s inventory_mutation=minecraft:diamond%n",
                            pending.sequence,
                            WORLD_TIME_FINISH_FAILURE_EVENT,
                            eventTime,
                            world.getRegistryKey().getValue(),
                            WORLD_TIME_FINISH_FAILURE_POSITION,
                            Registries.BLOCK.getId(before.getBlock()),
                            Registries.BLOCK.getId(world.getBlockState(WORLD_TIME_FINISH_FAILURE_POSITION).getBlock()),
                            player.getUuid());
                });
    }

    private static void injectWorldTimeFinishFailureIfRequested(long sequence) {
        long requestedSequence = configuredWorldTimeFinishFailureSequence();
        if (requestedSequence == 0) {
            return;
        }
        if (sequence == requestedSequence
                && INJECTED_WORLD_TIME_FINISH_FAILURE_SEQUENCE.compareAndSet(0, sequence)) {
            System.err.printf(
                    "RS_FABRIC_M3_RUST_WORLD_TIME_FINISH_FAILURE_INJECTED sequence=%d "
                            + "stage=after-game-time-and-scheduled-events%n",
                    sequence);
            throw new IllegalStateException("injected M3 world-time finish failure after game-time commit");
        }
    }

    public static boolean endWorldDomain(ServerWorld currentWorld, M3WorldTickDomainTrace.Domain domain) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null) {
            return false;
        }
        if (currentWorld == null || domain == null) {
            pending.phase.fail();
            return false;
        }
        MinecraftServer server = currentWorld.getServer();
        if (server != pending.server || !server.isOnThread()) {
            pending.phase.fail();
            return false;
        }
        if (!pending.isJavaWorldEmptyTick()) {
            return true;
        }
        String dimensionId = currentWorld.getRegistryKey().getValue().toString();
        if (domain == M3WorldTickDomainTrace.Domain.TIME
                && pending.rustOwnsTime(dimensionId)
                && !pending.rustTimeCompleted(currentWorld)) {
            pending.phase.fail();
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_TIME_REJECTED sequence=%d dimension=%s reason=rust-domain-not-applied%n",
                    pending.sequence,
                    dimensionId);
            return false;
        }
        if (pending.worldDomainTrace == null
                || !pending.worldDomainTrace.end(server, currentWorld, dimensionId, domain)) {
            pending.phase.fail();
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_DOMAIN_REJECTED sequence=%d dimension=%s domain=%s boundary=end%n",
                    pending.sequence,
                    dimensionId,
                    domain.id());
            return false;
        }
        pending.activeWorldDomainWorld = null;
        pending.activeWorldDomain = null;
        if (pending.sequence == 1) {
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_DOMAIN_PHASE sequence=1 dimension=%s domain=%s boundary=end%n",
                    dimensionId,
                    domain.id());
        }
        return true;
    }

    public static boolean completeWorldDomainTrace(
            ServerWorld currentWorld, boolean debugWorld, boolean entityDomainsSkippedByIdleTimeout) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null) {
            return false;
        }
        if (currentWorld == null) {
            pending.phase.fail();
            return false;
        }
        MinecraftServer server = currentWorld.getServer();
        if (server != pending.server || !server.isOnThread()) {
            pending.phase.fail();
            return false;
        }
        if (!pending.isJavaWorldEmptyTick()) {
            return true;
        }
        String dimensionId = currentWorld.getRegistryKey().getValue().toString();
        if (!pending.worldDomainTrace.completeWorld(
                server, currentWorld, dimensionId, debugWorld, entityDomainsSkippedByIdleTimeout)) {
            pending.phase.fail();
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_DOMAIN_REJECTED sequence=%d dimension=%s reason=incomplete-or-invalid-order%n",
                    pending.sequence,
                    dimensionId);
            return false;
        }
        return true;
    }

    /** Captures the exact world iteration immediately before MinecraftServer creates its iterator. */
    public static boolean beginWorldDispatch(MinecraftServer server) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null || pending.server != server || !server.isOnThread()) {
            failWorldDispatch(pending, "missing-or-wrong-server");
            return false;
        }
        if (!pending.isJavaWorldEmptyTick()) {
            return true;
        }

        List<M3WorldDispatchTrace.WorldRef> worlds = new ArrayList<>();
        for (ServerWorld world : server.getWorlds()) {
            if (world == null || world.getServer() != server || world.getRegistryKey() == null) {
                failWorldDispatch(pending, "invalid-loaded-world");
                return false;
            }
            worlds.add(new M3WorldDispatchTrace.WorldRef(
                    world, world.getRegistryKey().getValue().toString()));
        }
        if (!pending.worldDispatchTrace.begin(server, worlds)) {
            failWorldDispatch(pending, "invalid-or-duplicate-loaded-world-set");
            return false;
        }
        if (pending.worldOwnership == null || pending.worldDomainTrace == null
                || !pending.worldDomainTrace.begin(server, worlds)) {
            failWorldDispatch(pending, "invalid-or-duplicate-world-domain-set");
            return false;
        }
        if (pending.sequence == 1) {
            List<String> dimensions = pending.worldDispatchTrace.expectedDimensions();
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_DISPATCH_EXPECTED sequence=1 count=%d dimensions=%s%n",
                    dimensions.size(),
                    String.join("|", dimensions));
        }
        return true;
    }

    /** Requires the next actual ServerWorld.tick invocation to match the captured vanilla order. */
    public static boolean beginWorldDispatch(ServerWorld currentWorld) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null) {
            failWorldDispatch(null, "missing-pending-tick");
            return false;
        }
        if (!pending.isJavaWorldEmptyTick()) {
            return true;
        }
        if (currentWorld == null) {
            failWorldDispatch(pending, "missing-world");
            return false;
        }
        MinecraftServer server = currentWorld.getServer();
        String dimensionId = currentWorld.getRegistryKey().getValue().toString();
        if (server != pending.server
                || !server.isOnThread()
                || !pending.worldDispatchTrace.beginWorld(server, currentWorld, dimensionId)) {
            failWorldDispatch(pending, "world-identity-or-order-mismatch");
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_DISPATCH_REJECTED sequence=%d dimension=%s boundary=begin%n",
                    pending.sequence,
                    dimensionId);
            return false;
        }
        if (pending.sequence == 1) {
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_DISPATCH sequence=1 index=%d boundary=begin dimension=%s%n",
                    pending.worldDispatchTrace.activeWorldIndex(),
                    dimensionId);
        }
        return true;
    }

    /** Closes one exact world invocation and records its dimension only after successful return. */
    public static boolean endWorldDispatch(ServerWorld currentWorld) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null) {
            failWorldDispatch(null, "missing-pending-tick");
            return false;
        }
        if (!pending.isJavaWorldEmptyTick()) {
            return true;
        }
        if (currentWorld == null) {
            failWorldDispatch(pending, "missing-world");
            return false;
        }
        MinecraftServer server = currentWorld.getServer();
        String dimensionId = currentWorld.getRegistryKey().getValue().toString();
        int index = pending.worldDispatchTrace.activeWorldIndex();
        if (server != pending.server
                || !server.isOnThread()
                || !pending.worldDispatchTrace.endWorld(server, currentWorld, dimensionId)) {
            failWorldDispatch(pending, "world-identity-or-order-mismatch");
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_DISPATCH_REJECTED sequence=%d dimension=%s boundary=end%n",
                    pending.sequence,
                    dimensionId);
            return false;
        }
        JAVA_WORLD_DISPATCH_WORLD_TICKS++;
        JAVA_WORLD_DISPATCH_COUNTS.merge(dimensionId, 1L, Long::sum);
        if (pending.sequence == 1) {
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_DISPATCH sequence=1 index=%d boundary=end dimension=%s%n",
                    index,
                    dimensionId);
        }
        return true;
    }

    /** Fails the permit before END_SERVER_TICK can acknowledge an incomplete loaded-world pass. */
    public static boolean completeWorldDispatch(MinecraftServer server) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null || pending.server != server || !server.isOnThread()) {
            failWorldDispatch(pending, "missing-or-wrong-server");
            return false;
        }
        if (!pending.isJavaWorldEmptyTick()) {
            return true;
        }
        if (!pending.worldDispatchTrace.complete(server)
                || !pending.worldDomainTrace.complete(server)) {
            failWorldDispatch(pending, "missing-or-incomplete-world-or-domain-pass");
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_DISPATCH_REJECTED sequence=%d boundary=complete domain_worlds=%d/%d%n",
                    pending.sequence,
                    pending.worldDomainTrace.completedWorldCount(),
                    pending.worldDomainTrace.expectedWorldCount());
            return false;
        }
        Map<String, Map<String, Long>> domainCounts = pending.worldDomainTrace.countsByDimension();
        for (Map.Entry<String, Map<String, Long>> dimension : domainCounts.entrySet()) {
            long[] aggregate = JAVA_WORLD_DOMAIN_COUNTS_BY_DIMENSION.computeIfAbsent(
                    dimension.getKey(), ignored -> new long[M3WorldTickDomainTrace.Domain.values().length]);
            for (M3WorldTickDomainTrace.Domain domain : M3WorldTickDomainTrace.Domain.values()) {
                aggregate[domain.ordinal()] += dimension.getValue().get(domain.id());
            }
        }
        JAVA_WORLD_DOMAIN_WORLD_TICKS += pending.worldDomainTrace.completedWorldCount();
        JAVA_WORLD_DISPATCH_SERVER_TICKS++;
        return true;
    }

    private static void failWorldDispatch(PendingTickInput pending, String reason) {
        if (pending != null) {
            pending.phase.fail();
            if (pending.worldDispatchTrace != null) {
                pending.worldDispatchTrace.abort();
            }
            if (pending.worldDomainTrace != null) {
                pending.worldDomainTrace.abort();
            }
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_DISPATCH_REJECTED sequence=%d reason=%s%n",
                    pending.sequence,
                    reason);
        } else {
            System.err.printf("RS_FABRIC_M3_WORLD_DISPATCH_REJECTED reason=%s%n", reason);
        }
    }

    public static boolean endServerTick(MinecraftServer server) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null || pending.server != server || !server.isOnThread()) {
            System.err.println("RS_FABRIC_M3_TICK_PHASE_REJECTED phase=end reason=missing-or-wrong-server");
            return false;
        }
        if (!pending.phase.endServerTick(server)) {
            System.err.printf(
                    "RS_FABRIC_M3_TICK_PHASE_REJECTED phase=end sequence=%d reason=world-phase-not-complete%n",
                    pending.sequence);
            return false;
        }
        if (pending.sequence == 1) {
            String prefix = pending.isJavaWorldEmptyTick()
                    ? "RS_FABRIC_M3_JAVA_WORLD_TICK"
                    : "RS_FABRIC_M3_TICK_PHASE";
            System.out.printf("%s sequence=1 phase=END_SERVER_TICK%n", prefix);
        }
        return true;
    }

    public static boolean completeServerTick(MinecraftServer server) {
        PendingTickInput pending = PENDING_TICK.get();
        if (pending == null) {
            System.err.println("RS_FABRIC_M3_TICK_PHASE_REJECTED phase=return reason=missing-transaction");
            return false;
        }
        String failureReason = "world-time-tick-phase-incomplete";
        if (pending.server == server
                && pending.isJavaWorldEmptyTick()
                && pending.rustOwnsTime("minecraft:overworld")) {
            String rejected = WORLD_TIME_WRITE_GUARD.rejection(server, pending.sequence);
            ServerWorldProperties properties =
                    ((M3ServerWorldPropertiesAccessor) (Object) pending.world).rsfabric$getWorldProperties();
            if (rejected != null) {
                pending.phase.fail();
                failureReason = "world-time-callback-write-rejected";
            } else if (!WORLD_TIME_WRITE_GUARD.matches(
                    properties, pending.sequence, properties.getTime(), properties.getTimeOfDay())) {
                WORLD_TIME_WRITE_GUARD.reject(
                        server, pending.sequence, "world-time-state-changed-after-rust-commit");
                pending.phase.fail();
                failureReason = "world-time-state-validation-rejected";
            }
        }
        boolean complete = pending.server == server
                && server.isOnThread()
                && pending.phase.complete(server);
        if (complete && pending.isJavaWorldEmptyTick()) {
            complete = validateRustWorldTimeAtServerTickEnd(pending);
            if (!complete) {
                failureReason = "world-time-state-validation-rejected";
            }
        }
        PENDING_TICK.remove();
        if (!complete && pending.rustOwnsTime("minecraft:overworld")) {
            M3WorldTimeSaveFence.reject(pending.server, pending.sequence, failureReason);
            if ("world-time-state-validation-rejected".equals(failureReason)
                    && Long.getLong(WORLD_TIME_STATE_DIVERGENCE_SEQUENCE, 0L) == pending.sequence
                    && INJECTED_WORLD_TIME_STATE_DIVERGENCE_SEQUENCE.get() == pending.sequence) {
                for (ServerWorld world : pending.server.getWorlds()) {
                    if (world != null
                            && world.getServer() == pending.server
                            && world.getRegistryKey() != null
                            && pending.rustOwnsTime(world.getRegistryKey().getValue().toString())) {
                        attemptDirectWorldSaveAfterRejectedTick(
                                world, pending.sequence, "world-time-state-validation-rejected");
                    }
                }
            }
        }
        if (!complete) {
            System.err.printf(
                    "RS_FABRIC_M3_TICK_PHASE_REJECTED phase=return sequence=%d reason=phase-incomplete%n",
                    pending.sequence);
        }
        return complete;
    }

    private static void attemptDirectWorldSaveAfterRejectedTick(ServerWorld world, long sequence, String reason) {
        if (world == null || sequence <= 0 || reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("direct rejected-world save probe requires a world, sequence, and reason");
        }
        System.err.printf(
                "RS_FABRIC_M3_WORLD_TIME_DIRECT_WORLD_SAVE_PROBE_ATTEMPT sequence=%d dimension=%s reason=%s%n",
                sequence,
                world.getRegistryKey().getValue(),
                reason);
        world.save(null, false, false);
    }

    private static boolean validateRustWorldTimeAtServerTickEnd(PendingTickInput pending) {
        if (pending.worldOwnership == null) {
            return true;
        }
        Set<String> validatedDimensions = new java.util.HashSet<>();
        try {
            for (ServerWorld world : pending.server.getWorlds()) {
                if (world == null
                        || world.getServer() != pending.server
                        || world.getRegistryKey() == null) {
                    throw new IllegalStateException("server tick end contains an invalid world");
                }
                String dimensionId = world.getRegistryKey().getValue().toString();
                if (!pending.rustOwnsTime(dimensionId)) {
                    continue;
                }
                if (!pending.rustTimeCompleted(world)) {
                    throw new IllegalStateException("Rust-owned time domain did not complete its world phase");
                }
                injectWorldTimeStateDivergenceIfRequested(pending, world);
                Class<?> bridge = Class.forName(
                        "dev.rsfabric.bridge.Phase4NativeEventBridge",
                        true,
                        ClassLoader.getSystemClassLoader());
                Method method = bridge.getMethod(
                        "validateM3WorldTimeState",
                        Object.class,
                        long.class,
                        String.class,
                        long.class,
                        long.class);
                Object result = method.invoke(
                        null,
                        pending.server,
                        pending.sequence,
                        dimensionId,
                        world.getTime(),
                        world.getTimeOfDay());
                if (!Boolean.TRUE.equals(result)) {
                    throw new IllegalStateException("Rust rejected the end-of-tick world-time state");
                }
                ServerWorldProperties properties =
                        ((M3ServerWorldPropertiesAccessor) (Object) world).rsfabric$getWorldProperties();
                if (!WORLD_TIME_WRITE_GUARD.matches(
                        properties, pending.sequence, properties.getTime(), properties.getTimeOfDay())) {
                    throw new IllegalStateException("world-time state changed outside the Rust commit permit");
                }
                validatedDimensions.add(dimensionId);
            }
            for (M3WorldOwnership.Assignment assignment : pending.worldOwnership.assignments()) {
                if (assignment.rustOwns(M3WorldTickDomainTrace.Domain.TIME)
                        && !validatedDimensions.contains(assignment.dimensionId())) {
                    throw new IllegalStateException(
                            "Rust-owned time dimension was not present for end-of-tick validation");
                }
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            Throwable cause = error instanceof InvocationTargetException invocation && invocation.getCause() != null
                    ? invocation.getCause()
                    : error;
            pending.phase.fail();
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_TIME_STATE_REJECTED sequence=%d reason=end-of-tick-validation "
                            + "error=%s message=%s%n",
                    pending.sequence,
                    cause.getClass().getName(),
                    String.valueOf(cause.getMessage()).replace('\n', ' ').replace('\r', ' '));
            return false;
        }
    }

    private static void injectWorldTimeStateDivergenceIfRequested(PendingTickInput pending, ServerWorld world) {
        long requestedSequence = Long.getLong(WORLD_TIME_STATE_DIVERGENCE_SEQUENCE, 0L);
        if (requestedSequence != pending.sequence
                || !INJECTED_WORLD_TIME_STATE_DIVERGENCE_SEQUENCE.compareAndSet(0, pending.sequence)) {
            return;
        }
        try {
            ServerWorldProperties properties =
                    ((M3ServerWorldPropertiesAccessor) (Object) world).rsfabric$getWorldProperties();
            java.lang.reflect.Field timeOfDay = properties.getClass().getDeclaredField("timeOfDay");
            timeOfDay.setAccessible(true);
            timeOfDay.setLong(properties, world.getTimeOfDay() + 1L);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not inject reflective world-time divergence", error);
        }
        System.err.printf(
                "RS_FABRIC_M3_WORLD_TIME_STATE_DIVERGENCE_INJECTED sequence=%d dimension=%s field=day-time method=reflection%n",
                pending.sequence,
                world.getRegistryKey().getValue());
    }

    public static long appliedTransactions() {
        return APPLIED_TRANSACTIONS.get();
    }

    public static long completedWorldPhases() {
        return COMPLETED_WORLD_PHASES.get();
    }

    public static void reset() {
        PENDING_TICK.remove();
        WORLD_TIME_WRITE_GUARD.clear();
        markerPosition = null;
        persistencePosition = null;
        interactionPosition = null;
        interactionPrimaryPosition = null;
        interactionCrossTargetPosition = null;
        interactionCrossTargetStep = 0;
        APPLIED_TRANSACTIONS.set(0);
        COMPLETED_WORLD_PHASES.set(0);
        JAVA_WORLD_NOOP_TICKS.set(0);
        JAVA_WORLD_OWNER_MAP_TICKS.set(0);
        RUST_WORLD_TIME_DOMAIN_TICKS.set(0);
        INJECTED_WORLD_TIME_FINISH_FAILURE_SEQUENCE.set(0);
        INJECTED_WORLD_TIME_STATE_DIVERGENCE_SEQUENCE.set(0);
        WORLD_TIME_FAILURE_RELOAD_BLOCK_VERIFIED.set(false);
        JAVA_WORLD_TIME_FALLBACK_TICKS_BY_DIMENSION.clear();
        JAVA_WORLD_DOMAIN_COUNTS_BY_DIMENSION.clear();
        FIRST_WORLD_OWNER_ASSIGNMENTS.clear();
        JAVA_WORLD_DOMAIN_WORLD_TICKS = 0;
        JAVA_WORLD_DISPATCH_COUNTS.clear();
        JAVA_WORLD_DISPATCH_SERVER_TICKS = 0;
        JAVA_WORLD_DISPATCH_WORLD_TICKS = 0;
        LAST_SEQUENCE.set(0);
        LAST_BLOCK_ID = "unapplied";
    }

    public static BlockPos interactionPosition() {
        return interactionPosition;
    }

    public static BlockPos selectPlayerActionTarget(BlockPos packetPosition, boolean allowSameCellFallback) {
        BlockPos primary = interactionPosition;
        if (packetPosition == null || primary == null) {
            return null;
        }
        if (!Boolean.getBoolean(PLAYER_ACTION_CROSS_TARGET_PROBE)) {
            return packetPosition.equals(primary) ? primary : null;
        }
        BlockPos expectedPrimary = interactionPrimaryPosition;
        BlockPos crossTarget = interactionCrossTargetPosition;
        if (interactionCrossTargetStep == 0
                && expectedPrimary != null
                && packetPosition.equals(expectedPrimary)) {
            return expectedPrimary;
        }
        if (interactionCrossTargetStep == 1
                && allowSameCellFallback
                && expectedPrimary != null
                && packetPosition.equals(expectedPrimary)) {
            interactionCrossTargetStep = 2;
            return expectedPrimary;
        }
        if (interactionCrossTargetStep == 1 && crossTarget != null && packetPosition.equals(crossTarget)) {
            interactionPosition = crossTarget;
            interactionCrossTargetStep = 2;
            return crossTarget;
        }
        if (interactionCrossTargetStep == 2
                && allowSameCellFallback
                && expectedPrimary != null
                && packetPosition.equals(expectedPrimary)) {
            return expectedPrimary;
        }
        if (interactionCrossTargetStep == 2 && crossTarget != null && packetPosition.equals(crossTarget)) {
            return crossTarget;
        }
        return null;
    }

    public static void completePlayerActionTarget(BlockPos completedPosition, boolean javaFallbackAction) {
        if (!Boolean.getBoolean(PLAYER_ACTION_CROSS_TARGET_PROBE)) {
            return;
        }
        if (interactionCrossTargetStep == 0
                && interactionPrimaryPosition != null
                && interactionPrimaryPosition.equals(completedPosition)) {
            interactionCrossTargetStep = 1;
            return;
        }
        if (interactionCrossTargetStep == 2
                && javaFallbackAction
                && interactionPrimaryPosition != null
                && interactionPrimaryPosition.equals(completedPosition)) {
            interactionCrossTargetStep = 3;
            return;
        }
        if (interactionCrossTargetStep == 2
                && interactionCrossTargetPosition != null
                && interactionCrossTargetPosition.equals(completedPosition)) {
            interactionCrossTargetStep = 3;
            return;
        }
        throw new IllegalStateException(
                "M3 cross-target action completed out of order: step="
                        + interactionCrossTargetStep + " position=" + completedPosition);
    }

    /** Returns the staged Rust permit for this exact server-thread tick, or zero outside it. */
    public static long activeTickSequence(MinecraftServer server) {
        PendingTickInput pending = PENDING_TICK.get();
        if (server == null
                || !server.isOnThread()
                || pending == null
                || pending.server != server
                || pending.sequence <= 0) {
            return 0;
        }
        return pending.sequence;
    }

    static BlockPos markerPosition() {
        return markerPosition;
    }

    public static boolean isMarkerChunk(ServerWorld world, ChunkPos chunkPos) {
        BlockPos expectedPosition = markerPosition;
        return world != null
                && world.getServer() != null
                && world == world.getServer().getOverworld()
                && expectedPosition != null
                && new ChunkPos(expectedPosition).equals(chunkPos);
    }

    public static void reportSummary(MinecraftServer server) {
        if (server == null || !Boolean.getBoolean("rsfabric.m3.tickGate")) {
            return;
        }
        if (Boolean.getBoolean(JAVA_WORLD_AUTHORITY)) {
            if (Boolean.getBoolean(RUST_WORLD_TIME)) {
                System.out.printf(
                        "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY rust_time_ticks=%d domain_world_ticks=%d "
                                + "domain_server_ticks=%d all_other_domain_masks=java marker_block_writes=0 "
                                + "java_time_fallback_ticks=%s%n",
                        RUST_WORLD_TIME_DOMAIN_TICKS.get(),
                        JAVA_WORLD_DOMAIN_WORLD_TICKS,
                        JAVA_WORLD_DISPATCH_SERVER_TICKS,
                        JAVA_WORLD_TIME_FALLBACK_TICKS_BY_DIMENSION.entrySet().stream()
                                .map(entry -> entry.getKey() + "=" + entry.getValue())
                                .collect(java.util.stream.Collectors.joining("|")));
                for (M3WorldOwnership.Assignment assignment : FIRST_WORLD_OWNER_ASSIGNMENTS.values()) {
                    System.out.printf(
                            "RS_FABRIC_M3_WORLD_OWNER_FINAL dimension=%s rust_mask=%d java_mask=%d%n",
                            assignment.dimensionId(),
                            assignment.rustOwnedMask(),
                            assignment.javaOwnedMask());
                }
                reportWorldDomainCounts();
                reportWorldDispatchCounts();
                return;
            }
            System.out.printf(
                    "RS_FABRIC_M3_JAVA_WORLD_TICK_SUMMARY no_op_ticks=%d world_phases=%d "
                            + "tick_batch_block_writes=%d marker_position=%s%n",
                    JAVA_WORLD_NOOP_TICKS.get(),
                    COMPLETED_WORLD_PHASES.get(),
                    APPLIED_TRANSACTIONS.get(),
                    markerPosition);
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_OWNER_MAP_SUMMARY owner_map_ticks=%d rust_owned_domain_mask=0 "
                            + "java_owned_domain_mask=%d%n",
                    JAVA_WORLD_OWNER_MAP_TICKS.get(),
                    M3WorldOwnership.KNOWN_DOMAIN_MASK);
            reportWorldDomainCounts();
            reportWorldDispatchCounts();
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_TRANSACTION_SUMMARY applied=%d last_sequence=%d position=%s block=%s%n",
                APPLIED_TRANSACTIONS.get(),
                LAST_SEQUENCE.get(),
                markerPosition,
                LAST_BLOCK_ID);
    }

    /** Emits one complete owner map after the Rust runtime has stopped, avoiding mixed backend output. */
    public static void reportFinalWorldOwnerMap() {
        if (!Boolean.getBoolean(JAVA_WORLD_AUTHORITY) || !Boolean.getBoolean(RUST_WORLD_TIME)) {
            return;
        }
        if (FIRST_WORLD_OWNER_ASSIGNMENTS.isEmpty()) {
            throw new IllegalStateException("M3 Rust world-time run stopped without an admitted owner map");
        }
        String assignments = FIRST_WORLD_OWNER_ASSIGNMENTS.values().stream()
                .map(assignment -> assignment.dimensionId()
                        + "," + assignment.rustOwnedMask()
                        + "," + assignment.javaOwnedMask())
                .collect(java.util.stream.Collectors.joining("|"));
        System.out.println(
                "RS_FABRIC_M3_WORLD_OWNER_FINAL_MAP dimensions="
                        + FIRST_WORLD_OWNER_ASSIGNMENTS.size()
                        + " assignments=" + assignments);
    }

    private static void reportWorldDomainCounts() {
        StringBuilder domainSummary = new StringBuilder(
                "RS_FABRIC_M3_WORLD_DOMAIN_SUMMARY server_ticks=" + JAVA_WORLD_DISPATCH_SERVER_TICKS
                        + " world_ticks=" + JAVA_WORLD_DOMAIN_WORLD_TICKS
                        + " dimension_domain_counts=");
        boolean firstDomainCount = true;
        for (Map.Entry<String, long[]> dimension : JAVA_WORLD_DOMAIN_COUNTS_BY_DIMENSION.entrySet()) {
            for (M3WorldTickDomainTrace.Domain domain : M3WorldTickDomainTrace.Domain.values()) {
                if (!firstDomainCount) {
                    domainSummary.append('|');
                }
                firstDomainCount = false;
                domainSummary.append(dimension.getKey())
                        .append('/')
                        .append(domain.id())
                        .append('=')
                        .append(dimension.getValue()[domain.ordinal()]);
            }
        }
        System.out.println(domainSummary);
    }

    private static void reportWorldDispatchCounts() {
        StringBuilder dispatchSummary = new StringBuilder(
                "RS_FABRIC_M3_WORLD_DISPATCH_SUMMARY server_ticks=" + JAVA_WORLD_DISPATCH_SERVER_TICKS
                        + " world_ticks=" + JAVA_WORLD_DISPATCH_WORLD_TICKS + " dimension_counts=");
        boolean firstDimension = true;
        for (Map.Entry<String, Long> entry : JAVA_WORLD_DISPATCH_COUNTS.entrySet()) {
            if (!firstDimension) {
                dispatchSummary.append('|');
            }
            firstDimension = false;
            dispatchSummary.append(entry.getKey()).append('=').append(entry.getValue());
        }
        System.out.println(dispatchSummary);
    }
}

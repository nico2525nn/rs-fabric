package dev.rsfabric.frontend;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.block.Blocks;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.WorldSavePath;
import net.minecraft.world.World;

/** Internal listener used to verify Rust-originated guarded Fabric event dispatch. */
public final class Phase4EventProbeMod implements ModInitializer {
    private static final String BRIDGE_CLASS = "dev.rsfabric.bridge.Phase4NativeEventBridge";
    private static final String EMBEDDED_HOST_PROPERTY = "rsfabric.phase4.embeddedHost";
    private static final String EVENT_PROPERTY = "rsfabric.phase4.tickProbe";
    private static final String M3_TICK_GATE_PROPERTY = "rsfabric.m3.tickGate";
    private static final String M3_DEFERRED_SAVE_RESTART_PROBE_PROPERTY =
            "rsfabric.m3.deferredSaveRestartProbe";
    private static final long M3_DEFERRED_SAVE_RESTART_PROBE_END_TICK = 120L;
    private static final String M3_STARTUP_AUTHORITY_PROPERTY = "rsfabric.m3.startupAuthority";
    private static final String M3_STARTUP_LIVE_CHECKPOINT_MISMATCH_TEST_PROPERTY =
            "rsfabric.m3.testStartupLiveCheckpointMismatch";
    private static final String M3_PLAYER_ACTION_STARTUP_DISABLE_HANDOFF_PROBE_PROPERTY =
            "rsfabric.m3.playerActionStartupDisableHandoffProbe";
    private static final String M3_JAVA_WORLD_AUTHORITY_PROPERTY = "rsfabric.m3.javaWorldAuthority";
    private static final String M3_RUST_WORLD_TIME_PROPERTY = "rsfabric.m3.rustWorldTime";
    private static final String M3_WORLD_TIME_CALLBACK_WRITE_PROBE_PROPERTY =
            "rsfabric.m3.worldTimeCallbackWriteProbe";
    private static final String M3_PLAYER_FABRIC_MOD_MUTATION_PROPERTY =
            "rsfabric.m3.playerFabricModMutationProbe";
    private static final String M3_CROSS_DIMENSION_FLUSH_TEST_ENV =
            "RS_FABRIC_M3_TEST_CROSS_DIMENSION_FLUSH";
    private static final BlockPos M3_CROSS_DIMENSION_TEST_POSITION = new BlockPos(512, 80, 0);
    private static final String WORLD_STATE_PROBE_PROPERTY = "rsfabric.phase8.worldStateProbe";
    private static final String SOURCE_REQUIREMENT_PROPERTY = "rsfabric.phase8.sourceRequirementProbe";
    private static final long SOURCE_REQUIREMENT_SEQUENCE = 41;
    private static final String GENERATED_CLASS_BRIDGE =
            "dev.rsfabric.bridge.Phase8GeneratedClassRequirementBridge";
    private static final String PROMOTION_PROBE_PROPERTY = "rsfabric.phase8.promotionProbe";
    private static final String PROMOTION_WORKER_PROPERTY = "rsfabric.phase8.promotionWorker";
    private static final String PROMOTION_TOKEN_PROPERTY = "rsfabric.phase8.promotionToken";
    private static final String PROMOTION_WORLD_ID_PROPERTY = "rsfabric.phase8.promotionWorldId";
    private static final String PROMOTION_PROFILE_SHA256_PROPERTY = "rsfabric.phase8.promotionProfileSha256";
    private static final String PROMOTION_EXPECTED_SEQUENCE_PROPERTY =
            "rsfabric.phase8.promotionExpectedSequence";
    private static final String PROMOTION_EXPECTED_PLAYER_UUID_PROPERTY =
            "rsfabric.phase8.promotionExpectedPlayerUuid";
    private static final String PROMOTION_EXPECTED_DIAMONDS_PROPERTY =
            "rsfabric.phase8.promotionExpectedDiamonds";
    private static final String PROMOTION_FORCE_SAVE_FAILURE_PROPERTY =
            "rsfabric.phase8.promotionForceSaveProofFailure";
    private static final ThreadLocal<Long> RUST_DISPATCH_TICK = new ThreadLocal<>();
    private static final AtomicLong DELIVERED_RUST_EVENTS = new AtomicLong();
    private static final AtomicLong M3_START_TICKS = new AtomicLong();
    private static final AtomicLong M3_END_TICKS = new AtomicLong();
    private static final AtomicBoolean M3_WORLD_TIME_CALLBACK_WRITE_ATTEMPTED = new AtomicBoolean();
    private static final AtomicBoolean M3_DEFERRED_SAVE_RESTART_PROBE_CLIENT_CONNECTED = new AtomicBoolean();
    private static final AtomicBoolean M3_DEFERRED_SAVE_RESTART_PROBE_ATTEMPTED = new AtomicBoolean();
    private static final long M3_WORLD_TIME_CALLBACK_WRITE_SEQUENCE = 320L;
    private static volatile boolean serverCaptured;

    @Override
    public void onInitialize() {
        if (Boolean.getBoolean(PROMOTION_PROBE_PROPERTY)
                && !Boolean.getBoolean(PROMOTION_WORKER_PROPERTY)) {
            ServerLifecycleEvents.SERVER_STARTED.register(Phase4EventProbeMod::verifyPromotedWorldState);
            if (System.getProperty(PROMOTION_EXPECTED_PLAYER_UUID_PROPERTY) != null) {
                ServerPlayConnectionEvents.JOIN.register(
                        (handler, sender, server) -> verifyPromotedPlayer(server, handler.player));
            }
        }
        if (!Boolean.getBoolean(EMBEDDED_HOST_PROPERTY)) {
            System.out.println("RS_FABRIC_PHASE4_PROBE_DISABLED reason=no-embedded-host");
            return;
        }

        if (Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY)) {
            ServerLifecycleEvents.SERVER_STARTING.register(Phase4EventProbeMod::preflightStartupWorldIdentity);
        }
        ServerLifecycleEvents.SERVER_STARTED.register(Phase4EventProbeMod::captureServer);
        ServerLifecycleEvents.SERVER_STOPPED.register(Phase4EventProbeMod::releaseServer);

        if (Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY)
                && !Boolean.getBoolean(M3_TICK_GATE_PROPERTY)
                && Boolean.getBoolean(M3_PLAYER_ACTION_STARTUP_DISABLE_HANDOFF_PROBE_PROPERTY)) {
            ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                    M3WorldCommitPersistentState.observeUngatedStartupAuthorityForTest(server, handler.player));
        }

        if (Boolean.getBoolean(M3_TICK_GATE_PROPERTY)) {
            ServerTickEvents.START_SERVER_TICK.register(server -> {
                if (!M3TickTransactionApplier.beginServerTick(server)) {
                    System.err.println(
                            "RS_FABRIC_M3_TICK_PHASE_REJECTED phase=start reason=transaction-not-staged");
                    server.stop(false);
                    return;
                }
                M3_START_TICKS.incrementAndGet();
            });
            if (Boolean.getBoolean(M3_WORLD_TIME_CALLBACK_WRITE_PROBE_PROPERTY)) {
                ServerTickEvents.START_SERVER_TICK.register(Phase4EventProbeMod::probeRustWorldTimeCallbackWrite);
            }
            ServerTickEvents.END_SERVER_TICK.register(server -> {
                if (!M3TickTransactionApplier.endServerTick(server)) {
                    System.err.println(
                            "RS_FABRIC_M3_TICK_PHASE_REJECTED phase=end reason=world-phase-not-complete");
                    server.stop(false);
                    return;
                }
                M3_END_TICKS.incrementAndGet();
            });
            if (Boolean.getBoolean(M3_DEFERRED_SAVE_RESTART_PROBE_PROPERTY)) {
                ServerTickEvents.END_SERVER_TICK.register(Phase4EventProbeMod::requestDeferredWorldSave);
            }
            System.out.println("RS_FABRIC_M3_TICK_OBSERVER_REGISTERED");
        }

        if (Boolean.getBoolean(M3_PLAYER_FABRIC_MOD_MUTATION_PROPERTY)) {
            PlayerBlockBreakEvents.AFTER.register(M3PlayerSessionBridge::afterFabricModBlockBreak);
            System.out.println("RS_FABRIC_M3_FABRIC_MOD_EVENT_REGISTERED event=PlayerBlockBreakEvents.AFTER");
        }

        if (!Boolean.getBoolean(EVENT_PROPERTY)) {
            System.out.printf("RS_FABRIC_PHASE4_EVENT_INTEREST_ZERO mod=%s%n", EVENT_PROPERTY);
            return;
        }

        ServerTickEvents.END_SERVER_TICK.register(Phase4EventProbeMod::observeRustDispatch);
        try {
            Method dispatcher = Phase4EventProbeMod.class.getMethod(
                    "dispatchRustTick", Object.class, long.class);
            invokeBridge(
                    "registerRustServerTickDispatcher",
                    new Class<?>[] {Method.class},
                    dispatcher);
        } catch (NoSuchMethodException error) {
            throw new IllegalStateException("Rust Fabric event dispatcher method is unavailable", error);
        }
        System.out.println("RS_FABRIC_PHASE4_TICK_LISTENER_REGISTERED");
    }

    private static void requestDeferredWorldSave(MinecraftServer server) {
        long endTick = M3_END_TICKS.get();
        if (!server.getPlayerManager().getPlayerList().isEmpty()) {
            M3_DEFERRED_SAVE_RESTART_PROBE_CLIENT_CONNECTED.set(true);
            return;
        }
        if (endTick < M3_DEFERRED_SAVE_RESTART_PROBE_END_TICK
                || M3_DEFERRED_SAVE_RESTART_PROBE_ATTEMPTED.get()
                || !M3_DEFERRED_SAVE_RESTART_PROBE_CLIENT_CONNECTED.get()
                || !M3_DEFERRED_SAVE_RESTART_PROBE_ATTEMPTED.compareAndSet(false, true)) {
            return;
        }
        long sequence = M3TickTransactionApplier.stagedSequenceForTest(server);
        if (sequence <= 0 || !M3WorldCommitPersistentState.hasPendingSnapshotForTest(server, sequence)) {
            throw new IllegalStateException("M3 deferred-save restart probe has no exact pending world commit");
        }
        M3WorldCommitPersistentState.armRegionReadbackFailureForTest(server, sequence);
        boolean saveReturned = server.saveAll(true, false, false);
        if (!saveReturned || !M3WorldCommitPersistentState.hasPendingSnapshotForTest(server, sequence)) {
            throw new IllegalStateException("M3 deferred-save restart probe did not preserve its pending commit");
        }
        System.err.printf(
                "RS_FABRIC_M3_DEFERRED_WORLD_SAVE_ATTEMPT sequence=%d flush=false result=true "
                        + "deferred=true pending=true end_tick=%d client_disconnected=true%n",
                sequence,
                endTick);
        System.err.printf(
                "RS_FABRIC_M3_DEFERRED_WORLD_SAVE_STOP_REQUESTED sequence=%d after_end_tick=true "
                        + "client_disconnected=true%n",
                sequence);
        server.stop(false);
    }

    private static void captureServer(MinecraftServer server) {
        try {
            captureServerBeforeFirstTick(server);
        } catch (RuntimeException | LinkageError failure) {
            if (Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY)) {
                M3WorldCommitPersistentState.rejectStartupAfterWorldLoad(server, failure);
                try {
                    server.stop(false);
                } catch (RuntimeException | LinkageError stopFailure) {
                    failure.addSuppressed(stopFailure);
                    throw failure;
                }
                System.err.printf(
                        "RS_FABRIC_M3_STARTUP_ABORT_REQUESTED after_world_load=true before_first_tick=true "
                                + "normal_shutdown_requested=true failure=%s%n",
                        failure.getClass().getSimpleName());
                return;
            }
            throw failure;
        }
    }

    private static void captureServerBeforeFirstTick(MinecraftServer server) {
        // Capture the live server and its owner thread before the M3 fixture
        // prepares its marker chunk; preparation failures still need to enter
        // the normal Minecraft stop/save path.
        invokeBridge("serverStarted", new Class<?>[] {Object.class}, server);
        serverCaptured = true;
        M3WorldTimePersistenceProbe.recordLoaded(server);
        prepareOrVerifyCrossDimensionFlushTest(server);
        if (Boolean.getBoolean(M3_STARTUP_LIVE_CHECKPOINT_MISMATCH_TEST_PROPERTY)) {
            M3WorldCommitPersistentState.injectLiveAuthorityCheckpointMismatchForTest(server);
        }
        if (Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY)
                && !Boolean.getBoolean(M3_TICK_GATE_PROPERTY)) {
            M3WorldCommitPersistentState.reconcileDisabledM3AuthorityStartup(server);
        }
        if (Boolean.getBoolean(M3_TICK_GATE_PROPERTY)) {
            M3PlayerSessionBridge.resetPlayerActionProbe();
            M3TickTransactionApplier.reset();
            if (Boolean.getBoolean(M3_RUST_WORLD_TIME_PROPERTY)) {
                if (!Boolean.getBoolean(M3_JAVA_WORLD_AUTHORITY_PROPERTY)) {
                    throw new IllegalStateException("Rust world-time authority requires Java world dispatch authority");
                }
                System.out.println(
                        "RS_FABRIC_M3_RUST_WORLD_TIME_AUTHORITY world=minecraft:overworld "
                                + "tick_input=versioned-world-owner-map marker_prepared=false marker_tick_write=false");
                if (M3WorldCommitPersistentState.shouldReconcileNonDurableJavaWorldTimeStartup(
                        true,
                        true,
                        true,
                        Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit"),
                        Boolean.getBoolean("rsfabric.m3.playerActionDurableCommitRecovery"))) {
                    // This fresh gate cannot restore commit revisions. Verify any prior Rust
                    // checkpoint against every live tracked cell, then discard the persisted
                    // ownership before Java writes; Java-owned receipts remain participant-only.
                    M3WorldCommitPersistentState.reconcileNonDurableJavaWorldTimeStartup(server);
                } else {
                    // A commit-capable Rust-time gate restores the durable participant before
                    // the first tick and transfers Rust-owned cells before Java writes.
                    M3WorldCommitPersistentState.restorePlayerActionBaseline(server);
                }
                // Rust-owned time skips the marker-chunk fixture entirely. Player-session
                // probes still need registry IDs before the smoke client opens its session.
                M3TickTransactionApplier.reportPlayerInteractionExpectedBlockStates();
                if (Boolean.TRUE.equals(
                        invokeBridge("isInstalledM3PlayerSessionRuntime", new Class<?>[0]))) {
                    System.out.printf(
                            "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY world_id=%s level=%s "
                                    + "marker_prepared=false marker_registered=false owner=java "
                                    + "world_time_owner=rust%n",
                            System.getProperty("rsfabric.m3.worldId", "missing"),
                            server.getSaveProperties().getLevelName());
                }
            } else if (Boolean.TRUE.equals(
                    invokeBridge("isInstalledM3PlayerSessionRuntime", new Class<?>[0]))) {
                if (!Boolean.getBoolean(M3_JAVA_WORLD_AUTHORITY_PROPERTY)) {
                    throw new IllegalStateException(
                            "installed M3 player transport requires Java world dispatch authority");
                }
                M3WorldCommitPersistentState.reconcileJavaWorldAuthorityStartup(server);
                M3TickTransactionApplier.reportPlayerInteractionExpectedBlockStates();
                System.out.printf(
                        "RS_FABRIC_M3_INSTALLED_PLAYER_RUNTIME_WORLD_READY world_id=%s level=%s "
                                + "marker_prepared=false marker_registered=false owner=java%n",
                        System.getProperty("rsfabric.m3.worldId", "missing"),
                        server.getSaveProperties().getLevelName());
            } else {
                if (Boolean.getBoolean(M3_JAVA_WORLD_AUTHORITY_PROPERTY)) {
                    // JavaWorldEmpty deliberately starts with no Rust world-time or block
                    // authority map. Reconcile the durable participant before Java can write.
                    M3WorldCommitPersistentState.reconcileJavaWorldAuthorityStartup(server);
                }
                BlockPos markerPosition = M3TickTransactionApplier.prepareMarkerChunk(server);
                if (!Boolean.getBoolean(M3_JAVA_WORLD_AUTHORITY_PROPERTY)) {
                    BlockPos pendingPosition = M3WorldCommitPersistentState.pendingCommitPosition(server);
                    M3WorldCommitPersistentState.restoreBaseline(
                            server, pendingPosition == null ? markerPosition : pendingPosition);
                    if (Boolean.getBoolean("rsfabric.m3.crossTargetSeedBaseline")) {
                        ServerWorld world = server.getOverworld();
                        M3WorldCommitPersistentState.persistCrossTargetMarkerBaselineForTest(
                                server,
                                world,
                                markerPosition,
                                world.getChunk(markerPosition.getX() >> 4, markerPosition.getZ() >> 4));
                    }
                    Object registered = invokeBridge(
                            "registerM3MarkerPosition",
                            new Class<?>[] {Object.class, int.class, int.class, int.class},
                            server,
                            markerPosition.getX(),
                            markerPosition.getY(),
                            markerPosition.getZ());
                    if (!Boolean.TRUE.equals(registered)) {
                        throw new IllegalStateException("Rust did not bind the prepared M3 marker position");
                    }
                } else {
                    System.out.printf(
                            "RS_FABRIC_M3_JAVA_WORLD_AUTHORITY world=minecraft:overworld "
                                    + "tick_input=versioned-empty-batch marker_registered=false "
                                    + "marker_tick_write=false%n");
                }
            }
        }
    }

    private static void prepareOrVerifyCrossDimensionFlushTest(MinecraftServer server) {
        String phase = System.getenv(M3_CROSS_DIMENSION_FLUSH_TEST_ENV);
        if (phase == null || phase.isBlank() || "prepare".equals(phase)) {
            return;
        }
        boolean durableRecovery = Boolean.getBoolean("rsfabric.m3.playerActionDurableCommitRecovery");
        if (!Boolean.getBoolean(M3_TICK_GATE_PROPERTY)
                || !Boolean.getBoolean(M3_JAVA_WORLD_AUTHORITY_PROPERTY)
                || ("verify".equals(phase) && !durableRecovery)) {
            throw new IllegalStateException(
                    "M3 cross-dimension flush regression requires the exact durable Java-world-authority profile: "
                            + "phase=" + phase
                            + " tick_gate=" + Boolean.getBoolean(M3_TICK_GATE_PROPERTY)
                            + " java_world_authority=" + Boolean.getBoolean(M3_JAVA_WORLD_AUTHORITY_PROPERTY)
                            + " durable_recovery=" + durableRecovery);
        }
        ServerWorld nether = server.getWorld(World.NETHER);
        if (nether == null || !World.NETHER.equals(nether.getRegistryKey())) {
            throw new IllegalStateException("M3 cross-dimension flush regression has no exact Nether world");
        }
        if ("verify".equals(phase)) {
            var chunk = nether.getChunk(
                    M3_CROSS_DIMENSION_TEST_POSITION.getX() >> 4,
                    M3_CROSS_DIMENSION_TEST_POSITION.getZ() >> 4);
            var blockState = nether.getBlockState(M3_CROSS_DIMENSION_TEST_POSITION);
            boolean dirty = chunk.needsSaving();
            if (!blockState.isOf(Blocks.STONE)) {
                throw new IllegalStateException(
                        "M3 cross-dimension Nether block did not reload as a persisted Java-owned chunk: "
                                + "position=" + M3_CROSS_DIMENSION_TEST_POSITION
                                + " block=" + blockState
                                + " chunk_needs_saving=" + dirty);
            }
            System.out.printf(
                    "RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_RESTORED "
                            + "dimension=minecraft:the_nether position=%d,%d,%d block=minecraft:stone "
                            + "chunk_x=%d chunk_z=%d owner=java loaded=true persisted=true read_only_probe=true "
                            + "chunk_needs_saving_after_load=%s write=false%n",
                    M3_CROSS_DIMENSION_TEST_POSITION.getX(),
                    M3_CROSS_DIMENSION_TEST_POSITION.getY(),
                    M3_CROSS_DIMENSION_TEST_POSITION.getZ(),
                    chunk.getPos().x,
                    chunk.getPos().z,
                    dirty);
            return;
        }
        throw new IllegalStateException("M3 cross-dimension flush regression has an unknown phase: " + phase);
    }

    private static void preflightStartupWorldIdentity(MinecraftServer server) {
        M3WorldCommitPersistentState.preflightStartupWorldIdentity(server);
    }

    private static void probeRustWorldTimeCallbackWrite(MinecraftServer server) {
        long sequence = M3TickTransactionApplier.activeTickSequence(server);
        if (sequence != M3_WORLD_TIME_CALLBACK_WRITE_SEQUENCE
                || !M3_WORLD_TIME_CALLBACK_WRITE_ATTEMPTED.compareAndSet(false, true)) {
            return;
        }
        long before = server.getOverworld().getTimeOfDay();
        server.getOverworld().setTimeOfDay(before + 37L);
        long after = server.getOverworld().getTimeOfDay();
        if (sequence <= 0 || after != before) {
            throw new IllegalStateException(
                    "Rust-owned world time was writable from START_SERVER_TICK: sequence="
                            + sequence + " before=" + before + " after=" + after);
        }
        System.out.printf(
                "RS_FABRIC_M3_WORLD_TIME_CALLBACK_WRITE_PROBE_BLOCKED sequence=%d field=day-time "
                        + "before=%d after=%d unchanged=true%n",
                sequence,
                before,
                after);
    }

    private static void releaseServer(MinecraftServer server) {
        if (M3WorldCommitPersistentState.isRejectedStartupServer(server)) {
            releaseRejectedStartupServer(server);
            return;
        }
        Throwable failure = null;
        failure = captureStopFailure(failure, () -> M3WorldTimePersistenceProbe.recordSaved(server));
        failure = captureStopFailure(failure, () -> Phase10ContaminationTracker.clearAtServerStop(server));
        if (Boolean.getBoolean(PROMOTION_PROBE_PROPERTY)
                && Boolean.getBoolean(PROMOTION_WORKER_PROPERTY)) {
            failure = captureStopFailure(failure, () -> verifyPromotionSave(server));
        }
        if (Boolean.getBoolean(M3_TICK_GATE_PROPERTY)) {
            failure = captureStopFailure(failure, () -> M3PlayerSessionBridge.serverStopped(server));
            failure = captureStopFailure(failure, () -> M3TickTransactionApplier.reportSummary(server));
            failure = captureStopFailure(
                    failure,
                    () -> System.out.printf(
                            "RS_FABRIC_M3_TICK_OBSERVER start=%d end=%d%n",
                            M3_START_TICKS.get(),
                            M3_END_TICKS.get()));
            failure = captureStopFailure(
                    failure,
                    () -> System.out.printf(
                            "RS_FABRIC_M3_TICK_PHASE_COUNTS world=%d%n",
                            M3TickTransactionApplier.completedWorldPhases()));
            failure = captureStopFailure(failure, () -> M3TickTransactionApplier.serverStopped(server));
        }
        failure = captureStopFailure(failure, () -> invokeBridge("serverStopped", new Class<?>[] {Object.class}, server));
        failure = captureStopFailure(failure, M3TickTransactionApplier::reportFinalWorldOwnerMap);
        serverCaptured = false;
        String failureDetails = describeStopFailure(failure);
        failure = captureStopFailure(
                failure,
                () -> invokeBridge(
                        "serverStopCallbackComplete",
                        new Class<?>[] {Object.class, String.class},
                        server,
                        failureDetails));
        if (failure != null) {
            rethrowStopFailure(failure);
        }
    }

    /** Releases lifecycle references after rejected startup without recording or persisting world state. */
    private static void releaseRejectedStartupServer(MinecraftServer server) {
        Throwable failure = null;
        failure = captureStopFailure(failure, () -> Phase10ContaminationTracker.clearAtServerStop(server));
        if (Boolean.getBoolean(M3_TICK_GATE_PROPERTY)) {
            failure = captureStopFailure(failure, () -> M3PlayerSessionBridge.serverStopped(server));
            failure = captureStopFailure(failure, () -> M3TickTransactionApplier.serverStopped(server));
        }
        failure = captureStopFailure(failure, () -> invokeBridge("serverStopped", new Class<?>[] {Object.class}, server));
        serverCaptured = false;
        String failureDetails = describeStopFailure(failure);
        failure = captureStopFailure(
                failure,
                () -> {
                    invokeBridge(
                            "serverStopCallbackComplete",
                            new Class<?>[] {Object.class, String.class},
                            server,
                            failureDetails);
                });
        if (failure != null) {
            rethrowStopFailure(failure);
        }
        boolean vanillaShutdownReturned =
                M3WorldCommitPersistentState.rejectedStartupLifecycleCallbackCompleted(server);
        if (vanillaShutdownReturned) {
            finishRejectedStartupLifecycle(server);
        }
    }

    public static void finishRejectedStartupLifecycle(MinecraftServer server) {
        boolean worldLoadedBeforeRejection = M3WorldCommitPersistentState.rejectedStartupWorldWasLoaded(server);
        if (!M3WorldCommitPersistentState.finishRejectedStartupShutdown(server)) {
            throw new IllegalStateException(
                    "rejected startup lifecycle cannot clear state before vanilla shutdown and SERVER_STOPPED complete");
        }
        System.out.println(
                "RS_FABRIC_M3_REJECTED_STARTUP_LIFECYCLE_RELEASED rejected_startup_world_loaded="
                        + worldLoadedBeforeRejection
                        + " shutdown_completed=true stop_callback_complete=true");
        boolean failureReportedToRuntime = Boolean.TRUE.equals(invokeBridge(
                "reportM3StartupRejectionAfterShutdown", new Class<?>[0]));
        System.err.printf(
                "RS_FABRIC_M3_STARTUP_FAILURE_REPORTED_AFTER_SHUTDOWN normal_shutdown_completed=true "
                        + "world_saves_skipped=true stop_callback_complete=true runtime_failure_reported=%s%n",
                failureReportedToRuntime);
        if (!failureReportedToRuntime) {
            throw new IllegalStateException(
                    "Rust runtime did not accept the rejected M3 startup after normal shutdown completed");
        }
    }

    private static Throwable captureStopFailure(Throwable previousFailure, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (Throwable failure) {
            if (previousFailure == null) {
                return failure;
            }
            if (previousFailure != failure) {
                previousFailure.addSuppressed(failure);
            }
        }
        return previousFailure;
    }

    private static String describeStopFailure(Throwable failure) {
        if (failure == null) {
            return "";
        }
        StringBuilder details = new StringBuilder();
        appendStopFailure(details, failure);
        for (Throwable suppressed : failure.getSuppressed()) {
            appendStopFailure(details, suppressed);
        }
        return details.toString();
    }

    private static void appendStopFailure(StringBuilder details, Throwable failure) {
        if (!details.isEmpty()) {
            details.append("; ");
        }
        details.append(failure.getClass().getName());
        if (failure.getMessage() != null && !failure.getMessage().isBlank()) {
            details.append(": ").append(failure.getMessage());
        }
    }

    private static void rethrowStopFailure(Throwable failure) {
        if (failure instanceof RuntimeException runtimeFailure) {
            throw runtimeFailure;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new IllegalStateException("Fabric server-stop cleanup failed", failure);
    }

    private static void verifyPromotedWorldState(MinecraftServer server) {
        long expectedSequence = Long.getLong(PROMOTION_EXPECTED_SEQUENCE_PROPERTY, -1L);
        long savedSequence = Phase4WorldState.readRustEventSequence(server);
        String modState = Phase4WorldState.readModState(server);
        if (expectedSequence < 1
                || savedSequence != expectedSequence
                || !Phase4WorldState.expectedModState().equals(modState)) {
            throw new IllegalStateException(
                    "FULL_JAVA restored the wrong Phase 8 world state: expected sequence="
                            + expectedSequence + " mod_state=" + Phase4WorldState.expectedModState()
                            + ", found sequence=" + savedSequence + " mod_state=" + modState);
        }
        String worldId = System.getProperty(PROMOTION_WORLD_ID_PROPERTY, "");
        String profileSha256 = System.getProperty(PROMOTION_PROFILE_SHA256_PROPERTY, "");
        System.out.printf(
                "RS_FABRIC_PHASE8_PROMOTION_WORLD_STATE_RESTORED sequence=%d mod_state=%s%n",
                savedSequence,
                modState);
        invokeBridge(
                "phase8PromotionWorldStateRestored",
                new Class<?>[] {Object.class, String.class, String.class, long.class, String.class},
                server,
                worldId,
                profileSha256,
                savedSequence,
                modState);
    }

    private static void verifyPromotedPlayer(MinecraftServer server, ServerPlayerEntity player) {
        String expectedUuid = System.getProperty(PROMOTION_EXPECTED_PLAYER_UUID_PROPERTY);
        int expectedDiamonds = Integer.getInteger(PROMOTION_EXPECTED_DIAMONDS_PROPERTY, -1);
        int diamonds = player.getInventory().count(Items.DIAMOND);
        if (expectedUuid == null
                || !player.getUuid().toString().equals(expectedUuid)
                || expectedDiamonds < 0
                || diamonds != expectedDiamonds) {
            throw new IllegalStateException(
                    "FULL_JAVA player state did not resume from the saved Hybrid playerdata: uuid="
                            + player.getUuid() + " diamonds=" + diamonds
                            + " expected_uuid=" + expectedUuid
                            + " expected_diamonds=" + expectedDiamonds);
        }
        String worldId = System.getProperty(PROMOTION_WORLD_ID_PROPERTY, "");
        String profileSha256 = System.getProperty(PROMOTION_PROFILE_SHA256_PROPERTY, "");
        System.out.printf(
                "RS_FABRIC_PHASE8_PROMOTION_PLAYER_RESTORED uuid=%s diamonds=%d%n",
                player.getUuid(),
                diamonds);
        invokeBridge(
                "phase8PromotionPlayerRestored",
                new Class<?>[] {Object.class, String.class, String.class, String.class, int.class},
                server,
                worldId,
                profileSha256,
                player.getUuid().toString(),
                diamonds);
    }

    private static void verifyPromotionSave(MinecraftServer server) {
        long savedSequence = -1;
        String modState = "unavailable";
        String playerUuid = System.getProperty(PROMOTION_EXPECTED_PLAYER_UUID_PROPERTY, "");
        int diamonds = -1;
        try {
            if (Boolean.getBoolean(PROMOTION_FORCE_SAVE_FAILURE_PROPERTY)) {
                throw new IOException("injected rejection of the worker save proof");
            }
            Path statePath = server.getSavePath(WorldSavePath.ROOT)
                    .resolve("data")
                    .resolve(Phase4WorldState.DATA_ID + ".dat");
            NbtCompound savedRoot = NbtIo.readCompressed(statePath.toFile());
            Phase4WorldState savedState = Phase4WorldState.fromNbt(savedRoot.getCompound("data"));
            savedSequence = savedState.rustEventSequence();
            modState = savedState.modState();
            if (savedSequence < 1 || !Phase4WorldState.expectedModState().equals(modState)) {
                throw new IOException("saved world PersistentState did not contain this promotion token");
            }

            UUID expectedUuid = UUID.fromString(playerUuid);
            Path playerDataPath = server.getSavePath(WorldSavePath.PLAYERDATA)
                    .resolve(expectedUuid + ".dat");
            NbtCompound playerData = NbtIo.readCompressed(playerDataPath.toFile());
            NbtList inventory = playerData.getList("Inventory", NbtElement.COMPOUND_TYPE);
            diamonds = 0;
            for (int index = 0; index < inventory.size(); index++) {
                NbtCompound stack = inventory.getCompound(index);
                if ("minecraft:diamond".equals(stack.getString("id"))) {
                    diamonds += Byte.toUnsignedInt(stack.getByte("Count"));
                }
            }
            int expectedDiamonds = Integer.getInteger(PROMOTION_EXPECTED_DIAMONDS_PROPERTY, -1);
            if (diamonds != expectedDiamonds) {
                throw new IOException(
                        "saved player inventory did not contain the expected diamond count: " + diamonds);
            }
            invokeBridge(
                    "phase8PromotionSavedStateVerified",
                    new Class<?>[] {Object.class, long.class, String.class, String.class, int.class},
                    server,
                    savedSequence,
                    modState,
                    playerUuid,
                    diamonds);
            System.out.printf(
                    "RS_FABRIC_PHASE8_PROMOTION_SAVED_STATE_VERIFIED sequence=%d mod_state=%s player_uuid=%s diamonds=%d%n",
                    savedSequence,
                    modState,
                    playerUuid,
                    diamonds);
        } catch (Throwable failure) {
            String message = failure.getClass().getSimpleName() + ": " + failure.getMessage();
            try {
                invokeBridge(
                        "phase8PromotionSaveFailed",
                        new Class<?>[] {Object.class, String.class},
                        server,
                        message);
            } catch (Throwable callbackFailure) {
                failure.addSuppressed(callbackFailure);
            }
            System.err.println("RS_FABRIC_PHASE8_PROMOTION_SAVE_FAILED reason=" + message);
        }
    }

    /** Indicates that the Rust bridge has captured the current server lifecycle. */
    public static boolean hasCapturedServer() {
        return serverCaptured;
    }

    private static void observeRustDispatch(MinecraftServer server) {
        Long rustTick = RUST_DISPATCH_TICK.get();
        if (rustTick == null) {
            return;
        }
        long delivered = DELIVERED_RUST_EVENTS.incrementAndGet();
        if (delivered != rustTick) {
            throw new IllegalStateException(
                    "Fabric END_SERVER_TICK delivered Rust event " + delivered
                            + ", expected " + rustTick);
        }
        if (rustTick == 1 || rustTick == 40) {
            System.out.printf(
                    "RS_FABRIC_PHASE4_EVENT_DELIVERED rust_tick=%d runtime_class=%s base_class=%s identity=%d%n",
                    rustTick,
                    server.getClass().getName(),
                    MinecraftServer.class.getName(),
                    System.identityHashCode(server));
        }
    }

    /** Invoked reflectively by the parent-loaded bridge on the Minecraft server thread. */
    public static long dispatchRustTick(Object value, long rustTick) {
        if (!(value instanceof MinecraftServer server)) {
            throw new IllegalArgumentException("Rust event dispatch object is not a MinecraftServer");
        }
        if (RUST_DISPATCH_TICK.get() != null) {
            throw new IllegalStateException("nested Rust Fabric tick dispatch is unsupported");
        }

        RUST_DISPATCH_TICK.set(rustTick);
        try {
            boolean worldStateProbe = Boolean.getBoolean(WORLD_STATE_PROBE_PROPERTY);
            ServerTickEvents.END_SERVER_TICK.invoker().onEndTick(server);
            if (rustTick == SOURCE_REQUIREMENT_SEQUENCE
                    && Boolean.getBoolean(SOURCE_REQUIREMENT_PROPERTY)) {
                Object scope = invokeGeneratedClassBridge(
                        "beginPhase8GeneratedClassRequirementScope", new Class<?>[] {long.class}, rustTick);
                try {
                    if (runPhase8LateLocalRefFixture()) {
                        throw new IllegalStateException(
                                "generated LocalBooleanRef Mixin did not change the fixture result");
                    }
                } finally {
                    invokeGeneratedClassBridge(
                            "endPhase8GeneratedClassRequirementScope", new Class<?>[] {Object.class}, scope);
                }
                System.err.printf(
                        "RS_FABRIC_PHASE8_MIXINEXTRAS_LATE_LOCAL_REF_FIXTURE_PASSED rust_sequence=%d%n",
                        rustTick);
            }
            long delivered = DELIVERED_RUST_EVENTS.get();
            if (delivered != rustTick) {
                throw new IllegalStateException(
                        "Rust-originated Fabric event was not observed: delivered=" + delivered
                                + ", expected=" + rustTick);
            }
            long observed = (long) invokeBridge(
                    "writeAndReadRustTickState",
                    new Class<?>[] {Object.class, long.class},
                    server,
                    rustTick);
            if (observed != rustTick) {
                throw new IllegalStateException(
                        "Rust-to-Java Mixin state round trip mismatch: returned " + rustTick
                                + ", observed " + observed);
            }
            long observedWorldState = -1;
            String observedModState = "disabled";
            if (worldStateProbe) {
                observedWorldState = Phase4WorldState.writeRustEventSequence(server, rustTick);
                observedModState = Phase4WorldState.readModState(server);
                if (observedWorldState != rustTick
                        || Phase4WorldState.readRustEventSequence(server) != rustTick
                        || !Phase4WorldState.expectedModState().equals(observedModState)) {
                    throw new IllegalStateException(
                            "Rust event did not round-trip through the actual overworld PersistentState");
                }
            }
            if (rustTick == 40) {
                System.out.printf(
                        "RS_FABRIC_PHASE4_STATE_ROUNDTRIP value=%d runtime_class=%s base_class=%s identity=%d%n",
                        observed,
                        server.getClass().getName(),
                        MinecraftServer.class.getName(),
                        System.identityHashCode(server));
                if (worldStateProbe) {
                    System.out.printf(
                            "RS_FABRIC_PHASE8_WORLD_STATE_ROUNDTRIP value=%d source=overworld-persistent-state mod_state=%s runtime_class=%s identity=%d%n",
                            observedWorldState,
                            observedModState,
                            server.getClass().getName(),
                            System.identityHashCode(server));
                }
            }
            return worldStateProbe ? observedWorldState : observed;
        } finally {
            RUST_DISPATCH_TICK.remove();
        }
    }

    private static Object invokeBridge(String methodName, Class<?>[] parameterTypes, Object... args) {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> bridge = systemLoader.loadClass(BRIDGE_CLASS);
            Method method = bridge.getMethod(methodName, parameterTypes);
            return method.invoke(null, args);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("Phase 4 Rust bridge invocation failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 4 Rust bridge is unavailable", error);
        }
    }

    private static boolean runPhase8LateLocalRefFixture() {
        try {
            Class<?> target = Class.forName(
                    "dev.rsfabric.frontend.Phase8RuntimeRequirementLocalRefTarget",
                    true,
                    Phase4EventProbeMod.class.getClassLoader());
            return (boolean) target.getMethod("compute").invoke(null);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("Phase 8 generated LocalBooleanRef fixture failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 8 generated LocalBooleanRef fixture is unavailable", error);
        }
    }

    private static Object invokeGeneratedClassBridge(
            String methodName, Class<?>[] parameterTypes, Object... args) {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> bridge = systemLoader.loadClass(GENERATED_CLASS_BRIDGE);
            return bridge.getMethod(methodName, parameterTypes).invoke(null, args);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException(
                    "Phase 8 generated-class requirement bridge invocation failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 8 generated-class requirement bridge is unavailable", error);
        }
    }
}

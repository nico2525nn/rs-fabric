package dev.rsfabric.m3inventory;

import dev.rsfabric.frontend.M3FixtureScenario;
import dev.rsfabric.frontend.M3DurableReceiptReplayProbe;
import dev.rsfabric.frontend.M3PlayerBreakFenceTestAccess;
import dev.rsfabric.frontend.M3PlayerPersistenceProbe;
import dev.rsfabric.frontend.M3PlayerSessionBridge;
import dev.rsfabric.frontend.M3TickTransactionApplier;
import dev.rsfabric.frontend.M3WorldCommitPersistentState;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** A separately loaded test Mod exercising M3 inventory and unrecognized world callbacks. */
public final class M3InventoryCallbackProbeMod implements ModInitializer {
    private static final String ENABLED_PROPERTY = "rsfabric.m3.playerInventoryCallbackProbe";
    private static final String OFF_THREAD_INJECTION_PROPERTY =
            "rsfabric.m3.injectPlayerInventoryCallbackOffThread";
    private static final String POST_ACK_INJECTION_PROPERTY =
            "rsfabric.m3.injectPlayerInventoryCallbackAfterFenceAckBeforeReplayStart";
    private static final String CALLBACK_ID = "rsfabric_m3_inventory_probe:player_block_break_after";
    private static final String UNKNOWN_WORLD_WRITE_ENABLED_ENV =
            "RS_FABRIC_UNKNOWN_CALLBACK_WORLD_WRITE";
    private static final String UNKNOWN_WORLD_WRITE_FAILURE_ENV =
            "RS_FABRIC_UNKNOWN_CALLBACK_HANDOFF_FAILURE";
    private static final String TRACKED_CROSS_CELL_WRITE_FALLBACK_ENV =
            "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK";
    private static final String TRACKED_CROSS_CELL_READY_FILE_ENV =
            "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_READY_FILE";
    private static final String TRACKED_CROSS_CELL_REPLAN_ENV =
            "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN";
    private static final String TRACKED_CROSS_CELL_REPLAN_REQUEST_FILE_ENV =
            "RS_FABRIC_PLAYER_BREAK_CALLBACK_FALLBACK_REPLAN_REQUEST_FILE";
    private static final String LATE_CALLBACK_WRITE_PROBE_ENV =
            "RS_FABRIC_PLAYER_BREAK_LATE_CALLBACK_WRITE_PROBE";
    private static final String UNKNOWN_WORLD_WRITE_CALLBACK_ID =
            "rsfabric_m3_inventory_probe:unknown_server_tick_world_write";
    private static final String HANDOFF_FAILURE_INJECTION_PROPERTY =
            "rsfabric.m3.testPlayerActionRuntimeDisableHandoffFailure";
    private static final int UNKNOWN_WORLD_WRITE_DELAY_TICKS = 12;

    private static boolean unknownWorldWriteEnabled;
    private static boolean trackedCrossCellWriteFallbackEnabled;
    private static boolean trackedCrossCellCallbackReplanEnabled;
    private static boolean lateCallbackWriteProbeEnabled;
    private static boolean lateCallbackWriteRegistered;
    private static boolean lateCallbackWriteAttempted;
    private static ServerWorld lateCallbackWriteWorld;
    private static BlockPos lateCallbackWriteActionPosition;
    private static BlockPos lateCallbackWriteTargetPosition;
    private static boolean trackedCrossCellFallbackListenerRegistered;
    private static Path trackedCrossCellReadyFile;
    private static Path trackedCrossCellReplanRequestFile;
    private static String unknownWorldWriteFailure;
    private static BlockPos unknownWorldWriteTarget;
    private static ServerWorld unknownWorldWriteWorld;
    private static ServerPlayerEntity unknownWorldWritePlayer;
    private static int unknownWorldWriteDelay;
    private static boolean unknownWorldWriteAttempted;
    private static BlockPos firstTrackedCrossCellAction;
    private static ServerWorld firstTrackedCrossCellWorld;
    private static UUID firstTrackedCrossCellPlayer;
    private static boolean trackedCrossCellWriteAttempted;

    @Override
    public void onInitialize() {
        boolean enabled = Boolean.getBoolean(ENABLED_PROPERTY);
        unknownWorldWriteEnabled = "1".equals(System.getenv(UNKNOWN_WORLD_WRITE_ENABLED_ENV));
        trackedCrossCellWriteFallbackEnabled =
                "1".equals(System.getenv(TRACKED_CROSS_CELL_WRITE_FALLBACK_ENV));
        trackedCrossCellCallbackReplanEnabled =
                "1".equals(System.getenv(TRACKED_CROSS_CELL_REPLAN_ENV));
        lateCallbackWriteProbeEnabled = "1".equals(System.getenv(LATE_CALLBACK_WRITE_PROBE_ENV));
        if (trackedCrossCellWriteFallbackEnabled || trackedCrossCellCallbackReplanEnabled) {
            String readyFile = System.getenv(TRACKED_CROSS_CELL_READY_FILE_ENV);
            if (readyFile == null || readyFile.isBlank()) {
                throw new IllegalStateException(
                        "M3 callback-interest probe requires its second-action ready-file barrier");
            }
            trackedCrossCellReadyFile = Path.of(readyFile).toAbsolutePath().normalize();
            if (Files.exists(trackedCrossCellReadyFile)) {
                throw new IllegalStateException(
                        "M3 callback-interest probe ready-file barrier must start absent");
            }
        }
        String replanRequestFile = System.getenv(TRACKED_CROSS_CELL_REPLAN_REQUEST_FILE_ENV);
        if (trackedCrossCellCallbackReplanEnabled) {
            if (replanRequestFile == null || replanRequestFile.isBlank()) {
                throw new IllegalStateException(
                        "M3 callback replan probe requires its START/STOP registration request file");
            }
            trackedCrossCellReplanRequestFile = Path.of(replanRequestFile).toAbsolutePath().normalize();
            if (Files.exists(trackedCrossCellReplanRequestFile)
                    || Files.isSymbolicLink(trackedCrossCellReplanRequestFile)) {
                throw new IllegalStateException(
                        "M3 callback replan request file must start absent and cannot be a symlink");
            }
        } else if (replanRequestFile != null) {
            throw new IllegalStateException(
                    "M3 callback replan request file requires the callback replan profile");
        }
        unknownWorldWriteFailure = System.getenv(UNKNOWN_WORLD_WRITE_FAILURE_ENV);
        if (unknownWorldWriteFailure != null
                && !"participant-readback-mismatch".equals(unknownWorldWriteFailure)) {
            throw new IllegalStateException(
                    "M3 unknown-callback probe received an unsupported handoff failure stage");
        }
        if (!unknownWorldWriteEnabled && unknownWorldWriteFailure != null) {
            throw new IllegalStateException("M3 unknown-callback handoff failure requires its world-write profile");
        }
        int packetId = M3PlayerPersistenceProbe.inventoryPacketId();
        int itemId = M3PlayerPersistenceProbe.diamondItemId();
        if (enabled && (packetId < 0 || packetId > 255 || itemId < 0)) {
            throw new IllegalStateException(
                    "M3 inventory callback probe lacks its registered Protocol 763 item or packet");
        }
        System.out.printf(
                "RS_FABRIC_M3_INVENTORY_CALLBACK_MOD_LOADED enabled=%s callback_id=%s domain=player_inventory "
                        + "slot=0 item_id=%d inventory_packet_id=%d off_thread_fault=%s%n",
                enabled,
                CALLBACK_ID,
                itemId,
                packetId,
                Boolean.getBoolean(OFF_THREAD_INJECTION_PROPERTY));
        if (enabled) {
            PlayerBlockBreakEvents.AFTER.register(M3InventoryCallbackProbeMod::afterBlockBreak);
            if (M3FixtureScenario.current().has(M3FixtureScenario.Switch.DURABLE_RECEIPT_REPLAY)) {
                ServerTickEvents.START_SERVER_TICK.register(new M3DurableReceiptReplayProbe()::afterCommit);
            }
            if (M3FixtureScenario.current().has(M3FixtureScenario.Switch.HOLD_STOPPED_SERVER_THREAD)) {
                Identifier phase = new Identifier("rsfabric_m3_inventory_probe", "hold_stopped_server_thread");
                ServerLifecycleEvents.SERVER_STOPPED.addPhaseOrdering(Event.DEFAULT_PHASE, phase);
                ServerLifecycleEvents.SERVER_STOPPED.register(
                        phase, M3InventoryCallbackProbeMod::holdStoppedServerThread);
            }
        }
        if (unknownWorldWriteEnabled) {
            PlayerBlockBreakEvents.AFTER.register(M3InventoryCallbackProbeMod::captureUnknownWorldWriteTarget);
            ServerTickEvents.END_SERVER_TICK.register(M3InventoryCallbackProbeMod::afterActionWorldWrite);
        }
        if (trackedCrossCellWriteFallbackEnabled) {
            ServerTickEvents.END_SERVER_TICK.register(
                    M3InventoryCallbackProbeMod::registerCrossCellFallbackAfterRustAction);
        }
        if (trackedCrossCellCallbackReplanEnabled) {
            ServerTickEvents.END_SERVER_TICK.register(
                    M3InventoryCallbackProbeMod::captureAndReplanCrossCellFallbackAfterStart);
            System.out.println(
                    "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_PROBE_MOD_LOADED "
                            + "enabled=true exact_second_action=true registration_request_required=true");
        }
        System.out.printf(
                "RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_PROBE_MOD_LOADED enabled=%s callback_id=%s "
                        + "handoff_failure=%s deferred_ticks=%d%n",
                unknownWorldWriteEnabled,
                UNKNOWN_WORLD_WRITE_CALLBACK_ID,
                unknownWorldWriteFailure == null ? "none" : unknownWorldWriteFailure,
                UNKNOWN_WORLD_WRITE_DELAY_TICKS);
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_PROBE_MOD_LOADED enabled=%s "
                        + "delayed_registration=true late_registration_write_probe=%s%n",
                trackedCrossCellWriteFallbackEnabled,
                lateCallbackWriteProbeEnabled);
    }

    private static void holdStoppedServerThread(MinecraftServer server) {
        if (!server.isOnThread()) {
            throw new IllegalStateException("M3 stop hold requires the captured server thread");
        }
        System.err.printf("RS_FABRIC_M3_TEST_STOPPED_THREAD_HOLD_STARTED delay_ms=35000 monotonic_ns=%d%n",
                System.nanoTime());
        try {
            TimeUnit.SECONDS.sleep(35);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("M3 stopped-thread hold was interrupted", interrupted);
        }
        System.err.println("RS_FABRIC_M3_TEST_STOPPED_THREAD_HOLD_COMPLETED");
    }

    /** Test hook called at tryBreakBlock HEAD, after action admission but before Fabric callbacks run. */
    public static void registerLateCallbackDuringAdmittedBreak(ServerWorld world, BlockPos actionPosition) {
        if (!lateCallbackWriteProbeEnabled || lateCallbackWriteRegistered) {
            return;
        }
        if (world == null
                || actionPosition == null
                || !world.getServer().isOnThread()
                || !world.getBlockState(actionPosition).isOf(Blocks.GLASS)
                || !M3PlayerSessionBridge.pendingRustWorldMutation(world.getServer())) {
            throw new IllegalStateException(
                    "late callback registration probe did not reach its exact admitted Glass break");
        }
        lateCallbackWriteWorld = world;
        lateCallbackWriteActionPosition = actionPosition.toImmutable();
        lateCallbackWriteTargetPosition = nearbyUntrackedAirPosition(world, actionPosition);
        if (!world.getBlockState(lateCallbackWriteTargetPosition).isAir()) {
            throw new IllegalStateException(
                    "late callback registration probe requires an untracked adjacent Air cell");
        }
        PlayerBlockBreakEvents.AFTER.register(M3InventoryCallbackProbeMod::attemptLateCallbackWorldWrite);
        lateCallbackWriteRegistered = true;
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_REGISTERED action=%d,%d,%d target=%d,%d,%d "
                        + "target_tracked_cell=false pending_rust_mutation=true "
                        + "registered_at_try_break_head=true%n",
                actionPosition.getX(),
                actionPosition.getY(),
                actionPosition.getZ(),
                lateCallbackWriteTargetPosition.getX(),
                lateCallbackWriteTargetPosition.getY(),
                lateCallbackWriteTargetPosition.getZ());
    }

    private static void attemptLateCallbackWorldWrite(
            World world, PlayerEntity player, BlockPos position, BlockState previousState, BlockEntity blockEntity) {
        if (!lateCallbackWriteProbeEnabled || lateCallbackWriteAttempted) {
            return;
        }
        if (!(world instanceof ServerWorld serverWorld)
                || serverWorld != lateCallbackWriteWorld
                || !serverWorld.getServer().isOnThread()
                || !(player instanceof ServerPlayerEntity)
                || !position.equals(lateCallbackWriteActionPosition)
                || !previousState.isOf(Blocks.GLASS)
                || !serverWorld.isChunkLoaded(lateCallbackWriteTargetPosition)
                || !serverWorld.getBlockState(lateCallbackWriteTargetPosition).isAir()
                || !M3PlayerSessionBridge.pendingRustWorldMutation(serverWorld.getServer())) {
            throw new IllegalStateException(
                    "late callback write probe did not run during its Rust-owned admitted block break");
        }
        lateCallbackWriteAttempted = true;
        BlockState gold = Blocks.GOLD_BLOCK.getDefaultState();
        boolean setterResult = serverWorld.setBlockState(lateCallbackWriteTargetPosition, gold, Block.NOTIFY_ALL);
        BlockState after = serverWorld.getBlockState(lateCallbackWriteTargetPosition);
        int afterStateId = Block.STATE_IDS.getRawId(after);
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_BREAK_LATE_CALLBACK_WRITE_RESULT action=%d,%d,%d "
                        + "target=%d,%d,%d pending_rust_mutation=true setter_result=%s "
                        + "after=%s after_state_id=%d%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                lateCallbackWriteTargetPosition.getX(),
                lateCallbackWriteTargetPosition.getY(),
                lateCallbackWriteTargetPosition.getZ(),
                setterResult,
                net.minecraft.registry.Registries.BLOCK.getId(after.getBlock()),
                afterStateId);
        if (setterResult || !after.isAir() || afterStateId != 0) {
            throw new IllegalStateException(
                    "late callback write crossed the Rust player-action world-mutation fence");
        }
    }

    private static BlockPos nearbyUntrackedAirPosition(ServerWorld world, BlockPos actionPosition) {
        int chunkX = actionPosition.getX() >> 4;
        int chunkZ = actionPosition.getZ() >> 4;
        for (int radius = 2; radius <= 7; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                int dz = radius - Math.abs(dx);
                for (int signedDz : dz == 0 ? new int[] {0} : new int[] {-dz, dz}) {
                    BlockPos candidate = actionPosition.add(dx, 0, signedDz);
                    if (candidate.equals(actionPosition)
                            || (candidate.getX() >> 4) != chunkX
                            || (candidate.getZ() >> 4) != chunkZ
                            || !world.isChunkLoaded(candidate)
                            || !world.getBlockState(candidate).isAir()
                            || M3PlayerBreakFenceTestAccess.isRustTrackedCell(
                                    world.getServer(), candidate)) {
                        continue;
                    }
                    return candidate;
                }
            }
        }
        throw new IllegalStateException(
                "late callback registration probe found no loaded same-chunk Java-owned Air cell");
    }

    private static void captureAndReplanCrossCellFallbackAfterStart(MinecraftServer server) {
        if (!trackedCrossCellCallbackReplanEnabled || server == null || !server.isOnThread()) {
            return;
        }
        if (firstTrackedCrossCellAction == null) {
            if (!M3WorldCommitPersistentState.hasSnapshot(server)
                    || M3PlayerSessionBridge.pendingRustWorldMutation(server)) {
                return;
            }
            ServerWorld serverWorld = server.getOverworld();
            BlockPos committedAction = M3TickTransactionApplier.interactionPosition();
            if (serverWorld == null
                    || committedAction == null
                    || !serverWorld.isChunkLoaded(committedAction)
                    || !serverWorld.getBlockState(committedAction).isAir()) {
                throw new IllegalStateException(
                        "M3 callback replan probe did not observe the first committed Rust Glass break");
            }
            var players = server.getPlayerManager().getPlayerList();
            if (players.size() != 1) {
                throw new IllegalStateException(
                        "M3 callback replan probe requires one exact player session before its second action");
            }
            firstTrackedCrossCellAction = committedAction.toImmutable();
            firstTrackedCrossCellWorld = serverWorld;
            firstTrackedCrossCellPlayer = players.get(0).getUuid();
            try {
                Files.createFile(trackedCrossCellReadyFile);
            } catch (IOException error) {
                throw new IllegalStateException(
                        "M3 callback replan probe could not release its second-action barrier", error);
            }
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_FIRST_ACTION_COMMITTED "
                            + "position=%d,%d,%d player_uuid=%s snapshot_present=true "
                            + "pending_rust_mutation=false listener_registered=false ready_file_created=true%n",
                    committedAction.getX(),
                    committedAction.getY(),
                    committedAction.getZ(),
                    firstTrackedCrossCellPlayer);
            return;
        }
        if (trackedCrossCellFallbackListenerRegistered
                || !Files.exists(trackedCrossCellReplanRequestFile)
                || Files.isSymbolicLink(trackedCrossCellReplanRequestFile)) {
            return;
        }
        try {
            if (!Files.isRegularFile(trackedCrossCellReplanRequestFile)
                    || !"register\n".equals(Files.readString(trackedCrossCellReplanRequestFile))) {
                throw new IllegalStateException(
                        "M3 callback replan request must be a regular file containing exactly 'register\\n'");
            }
        } catch (IOException error) {
            throw new IllegalStateException("M3 callback replan request could not be read", error);
        }
        if (M3PlayerSessionBridge.hasPlayerBlockBreakCallbackInterest()) {
            throw new IllegalStateException(
                    "M3 callback replan probe found event interest before the pending second START");
        }
        PlayerBlockBreakEvents.AFTER.register(M3InventoryCallbackProbeMod::writeTrackedCrossCellFromJavaFallback);
        trackedCrossCellFallbackListenerRegistered = true;
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_REPLAN_TEST_REGISTERED "
                        + "first_action=%d,%d,%d player_uuid=%s request_file=true listener_registered=true%n",
                firstTrackedCrossCellAction.getX(),
                firstTrackedCrossCellAction.getY(),
                firstTrackedCrossCellAction.getZ(),
                firstTrackedCrossCellPlayer);
    }

    private static void registerCrossCellFallbackAfterRustAction(MinecraftServer server) {
        if (!trackedCrossCellWriteFallbackEnabled || trackedCrossCellFallbackListenerRegistered) {
            return;
        }
        if (server == null
                || !server.isOnThread()
                || !M3WorldCommitPersistentState.hasSnapshot(server)
                || M3PlayerSessionBridge.pendingRustWorldMutation(server)) {
            return;
        }
        ServerWorld serverWorld = server.getOverworld();
        BlockPos committedAction = M3TickTransactionApplier.interactionPosition();
        if (serverWorld == null
                || committedAction == null
                || !serverWorld.isChunkLoaded(committedAction)
                || !serverWorld.getBlockState(committedAction).isAir()) {
            throw new IllegalStateException(
                    "M3 callback-interest probe did not observe the completed Rust-owned Glass break");
        }
        var players = server.getPlayerManager().getPlayerList();
        if (players.size() != 1) {
            throw new IllegalStateException(
                    "M3 callback-interest probe requires its single exact player session before registration");
        }
        firstTrackedCrossCellAction = committedAction.toImmutable();
        firstTrackedCrossCellWorld = serverWorld;
        firstTrackedCrossCellPlayer = players.get(0).getUuid();
        PlayerBlockBreakEvents.AFTER.register(M3InventoryCallbackProbeMod::writeTrackedCrossCellFromJavaFallback);
        trackedCrossCellFallbackListenerRegistered = true;
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_TEST_REGISTERED_AFTER_RUST_ACTION "
                        + "position=%d,%d,%d player_uuid=%s snapshot_present=true pending_rust_mutation=false "
                        + "listener_registered=true%n",
                committedAction.getX(),
                committedAction.getY(),
                committedAction.getZ(),
                firstTrackedCrossCellPlayer);
        try {
            Files.createFile(trackedCrossCellReadyFile);
        } catch (IOException error) {
            throw new IllegalStateException(
                    "M3 callback-interest probe could not release its second-action barrier", error);
        }
        System.out.println(
                "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_INTEREST_SECOND_ACTION_BARRIER_RELEASED "
                        + "first_action_rust_committed=true listener_registered=true ready_file_created=true");
    }

    private static void writeTrackedCrossCellFromJavaFallback(
            World world, PlayerEntity player, BlockPos position, BlockState previousState, BlockEntity blockEntity) {
        if ((!trackedCrossCellWriteFallbackEnabled && !trackedCrossCellCallbackReplanEnabled)
                || !previousState.isOf(Blocks.GLASS)) {
            return;
        }
        if (!trackedCrossCellFallbackListenerRegistered
                || !(world instanceof ServerWorld serverWorld)
                || !(player instanceof ServerPlayerEntity serverPlayer)
                || !serverWorld.getServer().isOnThread()
                || !serverWorld.isChunkLoaded(position)) {
            throw new IllegalStateException(
                    "M3 Java-fallback cross-cell callback did not run on the loaded server thread");
        }
        int manhattanDistance = Math.abs(firstTrackedCrossCellAction.getX() - position.getX())
                + Math.abs(firstTrackedCrossCellAction.getY() - position.getY())
                + Math.abs(firstTrackedCrossCellAction.getZ() - position.getZ());
        if (trackedCrossCellWriteAttempted
                || serverWorld != firstTrackedCrossCellWorld
                || !serverPlayer.getUuid().equals(firstTrackedCrossCellPlayer)
                || firstTrackedCrossCellAction.equals(position)
                || manhattanDistance != 1
                || !serverWorld.isChunkLoaded(firstTrackedCrossCellAction)
                || !serverWorld.getBlockState(firstTrackedCrossCellAction).isAir()
                || !serverWorld.getBlockState(position).isAir()
                || M3PlayerSessionBridge.pendingRustWorldMutation(serverWorld.getServer())) {
            throw new IllegalStateException(
                    "M3 callback fallback did not match its Rust-owned sibling-cell fixture");
        }

        trackedCrossCellWriteAttempted = true;
        BlockPos trackedPosition = firstTrackedCrossCellAction;
        BlockState gold = Blocks.GOLD_BLOCK.getDefaultState();
        boolean trackedSetterResult = serverWorld.setBlockState(trackedPosition, gold, Block.NOTIFY_ALL);
        BlockState trackedAfter = serverWorld.getBlockState(trackedPosition);
        boolean trackedAccepted = trackedSetterResult && trackedAfter.equals(gold);
        if (!trackedAccepted) {
            throw new IllegalStateException(
                    "M3 callback fallback did not hand the previously Rust-owned cell to Java");
        }

        BlockPos javaOwnedPosition = adjacentJavaOwnedProbePosition(serverWorld, trackedPosition, position);
        boolean javaOwnedSetterResult = serverWorld.setBlockState(javaOwnedPosition, gold, Block.NOTIFY_ALL);
        BlockState javaOwnedAfter = serverWorld.getBlockState(javaOwnedPosition);
        boolean javaOwnedAccepted = javaOwnedSetterResult && javaOwnedAfter.equals(gold);
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_BREAK_CALLBACK_FALLBACK_WRITE_RESULT action=%d,%d,%d "
                        + "tracked=%d,%d,%d tracked_setter_result=%s tracked_after=%s tracked_state_id=%d "
                        + "java_owned=%d,%d,%d java_owned_setter_result=%s java_owned_after=%s "
                        + "java_owned_state_id=%d pending_rust_mutation=false%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                trackedPosition.getX(),
                trackedPosition.getY(),
                trackedPosition.getZ(),
                trackedSetterResult,
                net.minecraft.registry.Registries.BLOCK.getId(trackedAfter.getBlock()),
                Block.STATE_IDS.getRawId(trackedAfter),
                javaOwnedPosition.getX(),
                javaOwnedPosition.getY(),
                javaOwnedPosition.getZ(),
                javaOwnedSetterResult,
                net.minecraft.registry.Registries.BLOCK.getId(javaOwnedAfter.getBlock()),
                Block.STATE_IDS.getRawId(javaOwnedAfter));
        if (!javaOwnedAccepted) {
            throw new IllegalStateException("M3 Java-owned callback fallback cell was not writable");
        }
    }

    private static BlockPos adjacentJavaOwnedProbePosition(
            ServerWorld world, BlockPos trackedPosition, BlockPos actionPosition) {
        int[][] offsets = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        int trackedChunkX = trackedPosition.getX() >> 4;
        int trackedChunkZ = trackedPosition.getZ() >> 4;
        for (int[] offset : offsets) {
            BlockPos candidate = trackedPosition.add(offset[0], 0, offset[1]);
            if (!candidate.equals(actionPosition)
                    && (candidate.getX() >> 4) == trackedChunkX
                    && (candidate.getZ() >> 4) == trackedChunkZ
                    && world.isChunkLoaded(candidate)
                    && world.getBlockState(candidate).isAir()) {
                return candidate;
            }
        }
        throw new IllegalStateException(
                "M3 callback fallback fixture has no distinct same-chunk Java-owned air cell");
    }

    private static void afterBlockBreak(
            World world, PlayerEntity player, BlockPos position, BlockState previousState, BlockEntity blockEntity) {
        if (!Boolean.getBoolean(OFF_THREAD_INJECTION_PROPERTY)) {
            M3PlayerSessionBridge.afterFabricModPlayerInventoryCallback(
                    world, player, position, previousState, blockEntity);
            return;
        }

        M3PlayerSessionBridge.afterFabricModPlayerInventoryCallback(world, player, position, previousState, blockEntity);
        System.out.println(
                "RS_FABRIC_M3_INVENTORY_CALLBACK_VALID_RECEIPT_PRECEDES_OFF_THREAD_FAULT "
                        + "server_thread_callback_returned=true");
        if (Boolean.getBoolean(POST_ACK_INJECTION_PROPERTY)) {
            System.out.println(
                    "RS_FABRIC_M3_INVENTORY_CALLBACK_OFF_THREAD_FAULT_DEFERRED "
                            + "stage=after-fence-ack-before-replay-start");
            return;
        }

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread callback = new Thread(() -> {
            try {
                M3PlayerSessionBridge.afterFabricModPlayerInventoryCallback(
                        world, player, position, previousState, blockEntity);
            } catch (Throwable error) {
                failure.set(error);
            }
        }, "rs-fabric-m3-inventory-callback-off-thread-fault");
        callback.setDaemon(true);
        callback.start();
        try {
            callback.join(5_000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("M3 off-thread callback fixture was interrupted", interrupted);
        }
        if (callback.isAlive()) {
            throw new IllegalStateException("M3 off-thread callback fixture did not finish within its bound");
        }
        Throwable callbackFailure = failure.get();
        if (callbackFailure != null) {
            throw new IllegalStateException("M3 off-thread callback fixture unexpectedly threw", callbackFailure);
        }
        System.out.println(
                "RS_FABRIC_M3_INVENTORY_CALLBACK_OFF_THREAD_FAULT_INJECTED "
                        + "prior_server_thread_callback=true joined=true callback_returned=true");
    }

    private static void captureUnknownWorldWriteTarget(
            World world, PlayerEntity player, BlockPos position, BlockState previousState, BlockEntity blockEntity) {
        if (!unknownWorldWriteEnabled || !previousState.isOf(Blocks.GLASS)) {
            return;
        }
        if (!(world instanceof ServerWorld serverWorld)
                || !(player instanceof ServerPlayerEntity serverPlayer)
                || !serverWorld.getServer().isOnThread()
                || unknownWorldWriteTarget != null) {
            throw new IllegalStateException(
                    "M3 unknown-callback probe did not observe exactly one server-thread Glass action");
        }
        BlockState current = serverWorld.getBlockState(position);
        if (!current.isAir()) {
            throw new IllegalStateException("M3 unknown-callback probe expected the Rust action's settled Air cell");
        }
        unknownWorldWriteTarget = position.toImmutable();
        unknownWorldWriteWorld = serverWorld;
        unknownWorldWritePlayer = serverPlayer;
        System.out.printf(
                "RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_TARGET_CAPTURED callback_id=%s "
                        + "event=PlayerBlockBreakEvents.AFTER position=%d,%d,%d before=minecraft:glass "
                        + "after=minecraft:air setter_deferred=true rust_write_permit=none%n",
                UNKNOWN_WORLD_WRITE_CALLBACK_ID,
                position.getX(),
                position.getY(),
                position.getZ());
    }

    private static void afterActionWorldWrite(MinecraftServer server) {
        if (!unknownWorldWriteEnabled || unknownWorldWriteAttempted || unknownWorldWriteTarget == null) {
            return;
        }
        if (unknownWorldWriteWorld == null
                || server != unknownWorldWriteWorld.getServer()
                || !server.isOnThread()
                || server.getOverworld() != unknownWorldWriteWorld
                || !unknownWorldWriteWorld.isChunkLoaded(unknownWorldWriteTarget)
                || !unknownWorldWriteWorld.getBlockState(unknownWorldWriteTarget).isAir()) {
            throw new IllegalStateException("M3 unknown-callback probe lost its exact loaded Air target");
        }
        if (++unknownWorldWriteDelay < UNKNOWN_WORLD_WRITE_DELAY_TICKS) {
            return;
        }

        unknownWorldWriteAttempted = true;
        boolean injectedFailure = unknownWorldWriteFailure != null;
        if (injectedFailure) {
            System.setProperty(HANDOFF_FAILURE_INJECTION_PROPERTY, unknownWorldWriteFailure);
        }
        boolean setterResult;
        try {
            System.out.printf(
                    "RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_WRITE_ATTEMPT callback_id=%s "
                            + "event=ServerTickEvents.END_SERVER_TICK setter=ServerWorld.setBlockState "
                            + "position=%d,%d,%d before=minecraft:air after=minecraft:gold_block "
                            + "delay_ticks=%d handoff_failure=%s rust_write_permit=none%n",
                    UNKNOWN_WORLD_WRITE_CALLBACK_ID,
                    unknownWorldWriteTarget.getX(),
                    unknownWorldWriteTarget.getY(),
                    unknownWorldWriteTarget.getZ(),
                    unknownWorldWriteDelay,
                    injectedFailure ? unknownWorldWriteFailure : "none");
            setterResult = unknownWorldWriteWorld.setBlockState(
                    unknownWorldWriteTarget, Blocks.GOLD_BLOCK.getDefaultState(), Block.NOTIFY_ALL);
        } finally {
            if (injectedFailure) {
                System.clearProperty(HANDOFF_FAILURE_INJECTION_PROPERTY);
            }
        }

        BlockState after = unknownWorldWriteWorld.getBlockState(unknownWorldWriteTarget);
        boolean applied = after.isOf(Blocks.GOLD_BLOCK);
        System.out.printf(
                "RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_WRITE_RESULT callback_id=%s "
                        + "setter_result=%s applied=%s after=%s state_id=%d failure_expected=%s%n",
                UNKNOWN_WORLD_WRITE_CALLBACK_ID,
                setterResult,
                applied,
                net.minecraft.registry.Registries.BLOCK.getId(after.getBlock()),
                Block.STATE_IDS.getRawId(after),
                injectedFailure);
        if (injectedFailure ? setterResult || applied : !setterResult || !applied) {
            throw new IllegalStateException("M3 unknown-callback world setter result differs from its handoff profile");
        }
        if (Boolean.getBoolean("rsfabric.m3.playerActionSameCellJavaFallbackProbe")) {
            if (Boolean.getBoolean("rsfabric.m3.crashAfterJavaFallbackBreakWrite")) {
                M3TickTransactionApplier.afterAcknowledgedServerTickOrQueue(server, () -> {
                    M3WorldCommitPersistentState.forceJavaOwnedGoldBaselineForFallbackCrashProbe(
                            server, unknownWorldWriteWorld, unknownWorldWriteTarget);
                    prepareSameCellJavaFallbackTool(server);
                });
            } else {
                prepareSameCellJavaFallbackTool(server);
            }
        }
    }

    private static void prepareSameCellJavaFallbackTool(MinecraftServer server) {
        ServerPlayerEntity player = unknownWorldWritePlayer;
        if (unknownWorldWriteWorld == null
                || unknownWorldWriteTarget == null
                || player == null
                || !server.isOnThread()
                || server.getOverworld() != unknownWorldWriteWorld
                || player.getWorld() != unknownWorldWriteWorld
                || player.networkHandler == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || !unknownWorldWriteWorld.isChunkLoaded(unknownWorldWriteTarget)
                || !unknownWorldWriteWorld.getBlockState(unknownWorldWriteTarget).isOf(Blocks.GOLD_BLOCK)
                || player.getInventory().selectedSlot != 0
                || !player.getOffHandStack().isEmpty()) {
            throw new IllegalStateException(
                    "M3 Java-fallback tool fixture lost the exact live player or Java-owned Gold target");
        }
        for (int slot = 0; slot < player.getInventory().size(); slot++) {
            if (!player.getInventory().getStack(slot).isEmpty()) {
                throw new IllegalStateException(
                        "M3 Java-fallback tool fixture refuses to overwrite a nonempty player inventory");
            }
        }
        player.getInventory().setStack(0, new ItemStack(Items.DIAMOND_PICKAXE));
        player.getInventory().selectedSlot = 0;
        player.currentScreenHandler.sendContentUpdates();
        if (!player.getInventory().getStack(0).isOf(Items.DIAMOND_PICKAXE)
                || player.getInventory().getStack(0).getCount() != 1
                || !player.getMainHandStack().isOf(Items.DIAMOND_PICKAXE)
                || !player.getOffHandStack().isEmpty()) {
            throw new IllegalStateException("M3 Java-fallback tool fixture did not prepare its exact Vanilla tool");
        }
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_JAVA_FALLBACK_TOOL_PREPARED "
                        + "item=minecraft:diamond_pickaxe count=1 hotbar_slot=0 selected_slot=0 "
                        + "exact_player=true player_uuid=%s%n",
                player.getUuid());
    }
}

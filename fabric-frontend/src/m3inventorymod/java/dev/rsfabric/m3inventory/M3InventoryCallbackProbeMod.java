package dev.rsfabric.m3inventory;

import dev.rsfabric.frontend.M3PlayerPersistenceProbe;
import dev.rsfabric.frontend.M3PlayerSessionBridge;
import dev.rsfabric.frontend.M3TickTransactionApplier;
import dev.rsfabric.frontend.M3WorldCommitPersistentState;
import net.fabricmc.api.ModInitializer;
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
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.UUID;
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
    private static final String TRACKED_CROSS_CELL_WRITE_REJECT_ENV =
            "RS_FABRIC_TRACKED_CROSS_CELL_WRITE_REJECT";
    private static final String UNKNOWN_WORLD_WRITE_CALLBACK_ID =
            "rsfabric_m3_inventory_probe:unknown_server_tick_world_write";
    private static final String HANDOFF_FAILURE_INJECTION_PROPERTY =
            "rsfabric.m3.testPlayerActionRuntimeDisableHandoffFailure";
    private static final int UNKNOWN_WORLD_WRITE_DELAY_TICKS = 12;

    private static boolean unknownWorldWriteEnabled;
    private static boolean trackedCrossCellWriteRejectEnabled;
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
        trackedCrossCellWriteRejectEnabled =
                "1".equals(System.getenv(TRACKED_CROSS_CELL_WRITE_REJECT_ENV));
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
        }
        if (unknownWorldWriteEnabled) {
            PlayerBlockBreakEvents.AFTER.register(M3InventoryCallbackProbeMod::captureUnknownWorldWriteTarget);
            ServerTickEvents.END_SERVER_TICK.register(M3InventoryCallbackProbeMod::afterActionWorldWrite);
        }
        if (trackedCrossCellWriteRejectEnabled) {
            PlayerBlockBreakEvents.AFTER.register(M3InventoryCallbackProbeMod::rejectTrackedCrossCellWrite);
        }
        System.out.printf(
                "RS_FABRIC_M3_UNKNOWN_WORLD_CALLBACK_PROBE_MOD_LOADED enabled=%s callback_id=%s "
                        + "handoff_failure=%s deferred_ticks=%d%n",
                unknownWorldWriteEnabled,
                UNKNOWN_WORLD_WRITE_CALLBACK_ID,
                unknownWorldWriteFailure == null ? "none" : unknownWorldWriteFailure,
                UNKNOWN_WORLD_WRITE_DELAY_TICKS);
        System.out.printf(
                "RS_FABRIC_M3_TRACKED_CROSS_CELL_WRITE_PROBE_MOD_LOADED enabled=%s%n",
                trackedCrossCellWriteRejectEnabled);
    }

    private static void rejectTrackedCrossCellWrite(
            World world, PlayerEntity player, BlockPos position, BlockState previousState, BlockEntity blockEntity) {
        if (!trackedCrossCellWriteRejectEnabled || !previousState.isOf(Blocks.GLASS)) {
            return;
        }
        if (!(world instanceof ServerWorld serverWorld)
                || !(player instanceof ServerPlayerEntity serverPlayer)
                || !serverWorld.getServer().isOnThread()
                || !serverWorld.isChunkLoaded(position)) {
            throw new IllegalStateException(
                    "M3 tracked cross-cell callback did not run on the loaded Minecraft server thread");
        }
        if (firstTrackedCrossCellAction == null) {
            firstTrackedCrossCellAction = position.toImmutable();
            firstTrackedCrossCellWorld = serverWorld;
            firstTrackedCrossCellPlayer = serverPlayer.getUuid();
            if (!serverWorld.getBlockState(position).isAir()) {
                throw new IllegalStateException("M3 first cross-cell action did not settle at Air");
            }
            System.out.printf(
                    "RS_FABRIC_M3_TRACKED_CROSS_CELL_BASELINE position=%d,%d,%d "
                            + "player_uuid=%s block=minecraft:air%n",
                    position.getX(),
                    position.getY(),
                    position.getZ(),
                    firstTrackedCrossCellPlayer);
            return;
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
                || !serverWorld.getBlockState(position).isAir()) {
            throw new IllegalStateException("M3 second callback did not match the exact cross-cell conflict fixture");
        }

        trackedCrossCellWriteAttempted = true;
        BlockPos trackedPosition = firstTrackedCrossCellAction;
        BlockState before = serverWorld.getBlockState(trackedPosition);
        boolean setterResult = serverWorld.setBlockState(
                trackedPosition, Blocks.GOLD_BLOCK.getDefaultState(), Block.NOTIFY_ALL);
        BlockState after = serverWorld.getBlockState(trackedPosition);
        boolean rejectedWithoutMutation = !setterResult && after.equals(before);
        System.out.printf(
                "RS_FABRIC_M3_TRACKED_CROSS_CELL_WRITE_RESULT position=%d,%d,%d target=%d,%d,%d "
                        + "player_uuid=%s before=%s setter_result=%s after=%s "
                        + "rejected_without_mutation=%s pending_rust_action=true%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                trackedPosition.getX(),
                trackedPosition.getY(),
                trackedPosition.getZ(),
                serverPlayer.getUuid(),
                net.minecraft.registry.Registries.BLOCK.getId(before.getBlock()),
                setterResult,
                net.minecraft.registry.Registries.BLOCK.getId(after.getBlock()),
                rejectedWithoutMutation);
        if (!rejectedWithoutMutation) {
            throw new IllegalStateException(
                    "M3 Java callback changed a different Rust-owned cell during a pending Rust commit");
        }

        BlockPos javaOwnedPosition = trackedPosition.add(1, 0, 0);
        if (javaOwnedPosition.equals(position) || !serverWorld.isChunkLoaded(javaOwnedPosition)) {
            throw new IllegalStateException("M3 Java-owned boundary probe cell is not a distinct loaded cell");
        }
        BlockState javaOwnedBefore = serverWorld.getBlockState(javaOwnedPosition);
        if (!javaOwnedBefore.isAir()) {
            throw new IllegalStateException("M3 Java-owned boundary probe cell is not empty");
        }
        BlockState javaOwnedGold = Blocks.GOLD_BLOCK.getDefaultState();
        boolean javaOwnedSetterResult =
                serverWorld.setBlockState(javaOwnedPosition, javaOwnedGold, Block.NOTIFY_ALL);
        BlockState javaOwnedAfter = serverWorld.getBlockState(javaOwnedPosition);
        boolean javaOwnedAccepted = javaOwnedSetterResult && javaOwnedAfter.equals(javaOwnedGold);
        boolean javaOwnedRejectedWithoutMutation = !javaOwnedSetterResult && javaOwnedAfter.equals(javaOwnedBefore);
        System.out.printf(
                "RS_FABRIC_M3_JAVA_OWNED_CROSS_CELL_WRITE_RESULT action=%d,%d,%d target=%d,%d,%d "
                        + "player_uuid=%s before=minecraft:air setter_result=%s after=%s after_state_id=%d "
                        + "accepted=%s rejected_without_mutation=%s "
                        + "same_callback_as_pending_tracked_denial=true%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                javaOwnedPosition.getX(),
                javaOwnedPosition.getY(),
                javaOwnedPosition.getZ(),
                serverPlayer.getUuid(),
                javaOwnedSetterResult,
                net.minecraft.registry.Registries.BLOCK.getId(javaOwnedAfter.getBlock()),
                Block.STATE_IDS.getRawId(javaOwnedAfter),
                javaOwnedAccepted,
                javaOwnedRejectedWithoutMutation);
        if (!javaOwnedRejectedWithoutMutation) {
            throw new IllegalStateException("M3 Java-owned cell write escaped the pending Rust mutation fence");
        }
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

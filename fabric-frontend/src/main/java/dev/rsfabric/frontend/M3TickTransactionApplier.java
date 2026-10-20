package dev.rsfabric.frontend;

import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Applies only the deliberately narrow M3 marker operation on the live server thread. */
public final class M3TickTransactionApplier {
    private static volatile BlockPos markerPosition;
    private static volatile BlockPos interactionPosition;
    private static final AtomicLong APPLIED_TRANSACTIONS = new AtomicLong();
    private static final AtomicLong LAST_SEQUENCE = new AtomicLong();
    private static volatile String LAST_BLOCK_ID = "unapplied";

    private M3TickTransactionApplier() {}

    /**
     * Prepares the opt-in smoke fixture's marker in the live world-spawn chunk before its first
     * gated tick. Production transaction application still requires an already-loaded chunk and
     * never loads one on demand.
     */
    public static void prepareMarkerChunk(MinecraftServer server) {
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("M3 marker fixture must be prepared on the server thread");
        }
        ServerWorld world = server.getOverworld();
        if (world == null) {
            throw new IllegalStateException("M3 marker fixture has no overworld");
        }
        BlockPos spawn = world.getSpawnPos();
        BlockPos position = new BlockPos(spawn.getX(), 80, spawn.getZ());
        markerPosition = position;
        world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        if (!world.isChunkLoaded(position)) {
            throw new IllegalStateException("M3 marker fixture chunk failed to load before the first tick");
        }
        System.out.printf(
                "RS_FABRIC_M3_MARKER_CHUNK_PREPARED chunk_x=%d chunk_z=%d position=%s loaded=true%n",
                position.getX() >> 4,
                position.getZ() >> 4,
                position);

        interactionPosition = null;
        if (Boolean.getBoolean("rsfabric.m3.playerInteractionProbe")) {
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_INTERACTION_EXPECTED_STATE block=minecraft:glass state_id=%d%n",
                    Block.STATE_IDS.getRawId(Blocks.GLASS.getDefaultState()));
        }
    }

    /** Places the opt-in interaction fixture relative to the exact Java player's actual view. */
    public static void preparePlayerInteractionTarget(MinecraftServer server, ServerPlayerEntity player) {
        if (!Boolean.getBoolean("rsfabric.m3.playerInteractionProbe")) {
            return;
        }
        if (server == null || player == null || !server.isOnThread() || player.getWorld() != server.getOverworld()) {
            throw new IllegalStateException("M3 player-interaction target requires its live overworld player");
        }
        ServerWorld world = server.getOverworld();
        Vec3d eye = player.getEyePos();
        Vec3d look = player.getRotationVec(1.0F);
        BlockPos target = BlockPos.ofFloored(eye.add(look.multiply(2.3)));
        world.getChunk(target.getX() >> 4, target.getZ() >> 4);
        if (!world.isChunkLoaded(target)) {
            throw new IllegalStateException("M3 player-interaction target chunk failed to load");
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
        boolean replacedExistingGlass = previousState.isOf(Blocks.GLASS);
        if (replacedExistingGlass) {
            // Some generated modpack structures can already occupy the player's exact look
            // target. Reinstalling the same state is a no-op and sends no Block Update, so force
            // a real state transition before creating the smoke fixture.
            world.setBlockState(target, Blocks.AIR.getDefaultState(), 3);
            if (!world.getBlockState(target).isAir()) {
                throw new IllegalStateException("M3 player-interaction glass target could not be cleared");
            }
        }
        world.setBlockState(target, Blocks.GLASS.getDefaultState(), 3);
        BlockState installedState = world.getBlockState(target);
        if (!installedState.isOf(Blocks.GLASS)) {
            throw new IllegalStateException("M3 player-interaction glass target was not installed");
        }
        int installedStateId = Block.STATE_IDS.getRawId(installedState);
        interactionPosition = target;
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
    }

    public static boolean apply(
            MinecraftServer server, String encoded, long expectedSequence, int expectedTickCounterBefore) {
        final M3TickTransaction transaction;
        try {
            transaction = M3TickTransaction.decode(encoded, expectedSequence, expectedTickCounterBefore);
        } catch (IllegalArgumentException error) {
            System.err.printf(
                    "RS_FABRIC_M3_TRANSACTION_REJECTED sequence=%d reason=%s%n",
                    expectedSequence,
                    error.getMessage());
            return false;
        }
        if (server == null || !server.isOnThread()) {
            System.err.println("RS_FABRIC_M3_TRANSACTION_REJECTED reason=off-server-thread");
            return false;
        }

        ServerWorld world = server.getOverworld();
        BlockPos position = markerPosition;
        if (world == null || position == null || !world.isChunkLoaded(position)) {
            System.err.println("RS_FABRIC_M3_TRANSACTION_REJECTED reason=marker-chunk-not-loaded");
            return false;
        }
        BlockState desiredState = switch (transaction.blockId()) {
            case "minecraft:gold_block" -> Blocks.GOLD_BLOCK.getDefaultState();
            case "minecraft:iron_block" -> Blocks.IRON_BLOCK.getDefaultState();
            default -> throw new IllegalStateException("validated M3 transaction escaped its block allowlist");
        };
        world.setBlockState(position, desiredState, 3);
        if (!world.getBlockState(position).equals(desiredState)) {
            System.err.printf(
                    "RS_FABRIC_M3_TRANSACTION_REJECTED sequence=%d reason=state-not-visible-after-apply%n",
                    transaction.sequence());
            return false;
        }

        long applied = APPLIED_TRANSACTIONS.incrementAndGet();
        LAST_SEQUENCE.set(transaction.sequence());
        LAST_BLOCK_ID = transaction.blockId();
        if (applied == 1 || applied % 20 == 0) {
            System.out.printf(
                    "RS_FABRIC_M3_TRANSACTION_APPLIED count=%d sequence=%d dimension=%s position=%s block=%s%n",
                    applied,
                    transaction.sequence(),
                    transaction.dimension(),
                    position,
                    transaction.blockId());
        }
        return true;
    }

    public static void reset() {
        markerPosition = null;
        interactionPosition = null;
        APPLIED_TRANSACTIONS.set(0);
        LAST_SEQUENCE.set(0);
        LAST_BLOCK_ID = "unapplied";
    }

    public static BlockPos interactionPosition() {
        return interactionPosition;
    }

    public static void reportSummary(MinecraftServer server) {
        if (server == null || !Boolean.getBoolean("rsfabric.m3.tickGate")) {
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_TRANSACTION_SUMMARY applied=%d last_sequence=%d position=%s block=%s%n",
                APPLIED_TRANSACTIONS.get(),
                LAST_SEQUENCE.get(),
                markerPosition,
                LAST_BLOCK_ID);
    }
}

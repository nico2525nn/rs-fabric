package dev.rsfabric.frontend;

import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

/** Applies only the deliberately narrow M3 marker operation on the live server thread. */
public final class M3TickTransactionApplier {
    private static final BlockPos MARKER_POSITION = new BlockPos(0, 80, 0);
    private static final AtomicLong APPLIED_TRANSACTIONS = new AtomicLong();
    private static final AtomicLong LAST_SEQUENCE = new AtomicLong();
    private static volatile String LAST_BLOCK_ID = "unapplied";

    private M3TickTransactionApplier() {}

    /**
     * Prepares the opt-in smoke fixture's fixed marker location before its first gated tick.
     * Production transaction application still requires an already-loaded chunk and never loads
     * one on demand.
     */
    public static void prepareMarkerChunk(MinecraftServer server) {
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("M3 marker fixture must be prepared on the server thread");
        }
        ServerWorld world = server.getOverworld();
        if (world == null) {
            throw new IllegalStateException("M3 marker fixture has no overworld");
        }
        world.getChunk(MARKER_POSITION.getX() >> 4, MARKER_POSITION.getZ() >> 4);
        if (!world.isChunkLoaded(MARKER_POSITION)) {
            throw new IllegalStateException("M3 marker fixture chunk failed to load before the first tick");
        }
        System.out.printf(
                "RS_FABRIC_M3_MARKER_CHUNK_PREPARED chunk_x=%d chunk_z=%d loaded=true%n",
                MARKER_POSITION.getX() >> 4,
                MARKER_POSITION.getZ() >> 4);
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
        if (world == null || !world.isChunkLoaded(MARKER_POSITION)) {
            System.err.println("RS_FABRIC_M3_TRANSACTION_REJECTED reason=marker-chunk-not-loaded");
            return false;
        }
        BlockState desiredState = switch (transaction.blockId()) {
            case "minecraft:gold_block" -> Blocks.GOLD_BLOCK.getDefaultState();
            case "minecraft:iron_block" -> Blocks.IRON_BLOCK.getDefaultState();
            default -> throw new IllegalStateException("validated M3 transaction escaped its block allowlist");
        };
        world.setBlockState(MARKER_POSITION, desiredState, 3);
        if (!world.getBlockState(MARKER_POSITION).equals(desiredState)) {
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
                    MARKER_POSITION,
                    transaction.blockId());
        }
        return true;
    }

    public static void reset() {
        APPLIED_TRANSACTIONS.set(0);
        LAST_SEQUENCE.set(0);
        LAST_BLOCK_ID = "unapplied";
    }

    public static void reportSummary(MinecraftServer server) {
        if (server == null || !Boolean.getBoolean("rsfabric.m3.tickGate")) {
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_TRANSACTION_SUMMARY applied=%d last_sequence=%d position=%s block=%s%n",
                APPLIED_TRANSACTIONS.get(),
                LAST_SEQUENCE.get(),
                MARKER_POSITION,
                LAST_BLOCK_ID);
    }
}

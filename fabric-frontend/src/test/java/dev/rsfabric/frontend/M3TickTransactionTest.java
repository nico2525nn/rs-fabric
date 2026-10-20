package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class M3TickTransactionTest {
    private static final String WORLD_ID = "3ac95ed2-5598-4d72-80e7-47fe00000001";
    private static final String EPOCH = "3ac95ed2-5598-4d72-80e7-47fe00000002";
    private static final String IDEMPOTENCY = "3ac95ed2-5598-4d72-80e7-47fe00000003";

    @Test
    void acceptsTheBoundedOverworldMarkerTransactionForItsExactPermit() {
        M3TickTransaction transaction = M3TickTransaction.decode(encoded(1, 7), 1, 7);

        assertEquals(1, transaction.sequence());
        assertEquals(7, transaction.tickCounterBefore());
        assertEquals("minecraft:overworld", transaction.dimension());
        assertEquals(0, transaction.x());
        assertEquals(80, transaction.y());
        assertEquals(0, transaction.z());
        assertEquals("minecraft:gold_block", transaction.blockId());
    }

    @Test
    void selectsTheOtherAllowlistedBlockForTheNextSequence() {
        M3TickTransaction transaction = M3TickTransaction.decode(encoded(2, 8), 2, 8);

        assertEquals("minecraft:iron_block", transaction.blockId());
    }

    @Test
    void rejectsStalePermitIdentityAndUnsupportedPayloads() {
        assertThrows(IllegalArgumentException.class, () -> M3TickTransaction.decode(encoded(1, 7), 2, 7));
        assertThrows(IllegalArgumentException.class, () -> M3TickTransaction.decode(encoded(1, 7), 1, 8));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(encoded(1, 7).replace("|2|763|", "|1|763|"), 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(encoded(1, 7).replace("|0|80|0|", "|500000|80|0|"), 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(encoded(1, 7).replace("minecraft:gold_block", "minecraft:dirt"), 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(encoded(1, 7) + "|extra", 1, 7));
    }

    @Test
    void rejectsOversizedNonAsciiAndNonCanonicalIdentityData() {
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode("x".repeat(M3TickTransaction.MAX_ENCODED_BYTES + 1), 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(encoded(1, 7).replace("RSFT", "RSＦT"), 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(encoded(1, 7).replace(WORLD_ID, "00000000-0000-0000-0000-00000000000g"), 1, 7));
    }

    @Test
    void persistenceProbeStaysDistinctInsideTheMarkerChunkAtPositiveAndNegativeEdges() {
        for (int x : new int[] {-33, -32, -31, -19, -18, -17, -16, -3, -2, -1, 0, 13, 14, 15, 16, 29, 30, 31}) {
            BlockPos marker = new BlockPos(x, 80, -16);
            BlockPos probe = M3TickTransactionApplier.persistenceProbePosition(marker);

            assertNotEquals(marker, probe, "x=" + x);
            assertEquals(Math.floorDiv(marker.getX(), 16), Math.floorDiv(probe.getX(), 16), "x=" + x);
            assertEquals(marker.getY(), probe.getY(), "x=" + x);
            assertEquals(marker.getZ(), probe.getZ(), "x=" + x);
        }
    }

    private static String encoded(long sequence, int tickCounterBefore) {
        String block = (sequence & 1L) == 1L ? "minecraft:gold_block" : "minecraft:iron_block";
        return "RSFT|2|763|"
                + WORLD_ID
                + "|"
                + EPOCH
                + "|"
                + sequence
                + "|"
                + IDEMPOTENCY
                + "|"
                + Integer.toUnsignedString(tickCounterBefore)
                + "|1|SET_BLOCK|minecraft:overworld|0|80|0|"
                + block;
    }
}

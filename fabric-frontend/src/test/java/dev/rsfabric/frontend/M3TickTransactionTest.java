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
        BlockPos expectedMarker = new BlockPos(32, 80, -64);
        M3TickTransaction transaction = M3TickTransaction.decode(
                encoded(1, 7, expectedMarker), WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7, expectedMarker);

        assertEquals(java.util.UUID.fromString(WORLD_ID), transaction.worldId());
        assertEquals(java.util.UUID.fromString(EPOCH), transaction.epoch());
        assertEquals(java.util.UUID.fromString(IDEMPOTENCY), transaction.idempotencyKey());
        assertEquals(1, transaction.sequence());
        assertEquals(1, transaction.revision());
        assertEquals(7, transaction.tickCounterBefore());
        assertEquals("minecraft:overworld", transaction.dimension());
        assertEquals(32, transaction.x());
        assertEquals(80, transaction.y());
        assertEquals(-64, transaction.z());
        assertEquals(expectedMarker, transaction.position());
        assertEquals("minecraft:gold_block", transaction.blockId());
    }

    @Test
    void selectsTheOtherAllowlistedBlockForTheNextSequence() {
        BlockPos expectedMarker = new BlockPos(-206, 80, 388);
        M3TickTransaction transaction = M3TickTransaction.decode(
                encoded(2, 8, expectedMarker), WORLD_ID, EPOCH, IDEMPOTENCY, 2, 8, expectedMarker);

        assertEquals("minecraft:iron_block", transaction.blockId());
        assertEquals(2, transaction.revision());
        assertEquals(expectedMarker, transaction.position());
    }

    @Test
    void allowsWorldRevisionToContinueAcrossANewTickEpoch() {
        BlockPos expectedMarker = new BlockPos(32, 80, -64);
        M3TickTransaction transaction = M3TickTransaction.decode(
                encoded(1, 41, 7, expectedMarker), WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7, expectedMarker);

        assertEquals(1, transaction.sequence());
        assertEquals(41, transaction.revision());
    }

    @Test
    void rejectsStalePermitIdentityAndUnsupportedPayloads() {
        BlockPos expectedMarker = new BlockPos(32, 80, -64);
        String valid = encoded(1, 7, expectedMarker);
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(valid, WORLD_ID, EPOCH, IDEMPOTENCY, 2, 7, expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(valid, WORLD_ID, EPOCH, IDEMPOTENCY, 1, 8, expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid,
                        "3ac95ed2-5598-4d72-80e7-47fe00000009",
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid,
                        WORLD_ID,
                        "3ac95ed2-5598-4d72-80e7-47fe00000009",
                        IDEMPOTENCY,
                        1,
                        7,
                        expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid,
                        WORLD_ID,
                        EPOCH,
                        "3ac95ed2-5598-4d72-80e7-47fe00000009",
                        1,
                        7,
                        expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid, WORLD_ID, EPOCH, null, 1, 7, expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid.replace("|" + IDEMPOTENCY + "|", "|3ac95ed2-5598-4d72-80e7-47fe00000009|"),
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid.replace("|4|763|", "|3|763|"),
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid.replace("|32|80|-64|", "|500000|80|-64|"),
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid.replace("minecraft:gold_block", "minecraft:dirt"),
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid + "|extra", WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7, expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid.substring(0, valid.lastIndexOf('|') + 1) + "0",
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid.substring(0, valid.lastIndexOf('|') + 1) + "-1",
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        expectedMarker));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid, WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7, new BlockPos(33, 80, -64)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        valid.replace("|32|80|-64|", "|032|80|-64|"),
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        expectedMarker));
    }

    @Test
    void rejectsOversizedNonAsciiAndNonCanonicalIdentityData() {
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        "x".repeat(M3TickTransaction.MAX_ENCODED_BYTES + 1),
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        new BlockPos(32, 80, -64)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        encoded(1, 7, new BlockPos(32, 80, -64)).replace("RSFT", "RSＦT"),
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        new BlockPos(32, 80, -64)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3TickTransaction.decode(
                        encoded(1, 7, new BlockPos(32, 80, -64))
                                .replace(WORLD_ID, "00000000-0000-0000-0000-00000000000g"),
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        new BlockPos(32, 80, -64)));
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

    private static String encoded(long sequence, int tickCounterBefore, BlockPos markerPosition) {
        return encoded(sequence, sequence, tickCounterBefore, markerPosition);
    }

    private static String encoded(long sequence, long revision, int tickCounterBefore, BlockPos markerPosition) {
        String block = (sequence & 1L) == 1L ? "minecraft:gold_block" : "minecraft:iron_block";
        return "RSFT|4|763|"
                + WORLD_ID
                + "|"
                + EPOCH
                + "|"
                + sequence
                + "|"
                + IDEMPOTENCY
                + "|"
                + Integer.toUnsignedString(tickCounterBefore)
                + "|1|SET_BLOCK|minecraft:overworld|"
                + markerPosition.getX()
                + "|"
                + markerPosition.getY()
                + "|"
                + markerPosition.getZ()
                + "|"
                + block
                + "|"
                + revision;
    }
}

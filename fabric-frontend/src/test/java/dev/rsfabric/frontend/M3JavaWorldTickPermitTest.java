package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

final class M3JavaWorldTickPermitTest {
    private static final String WORLD_ID = "3ac95ed2-5598-4d72-80e7-47fe00000001";
    private static final String EPOCH = "3ac95ed2-5598-4d72-80e7-47fe00000002";
    private static final String IDEMPOTENCY = "3ac95ed2-5598-4d72-80e7-47fe00000003";

    @Test
    void acceptsAnIdentityBoundEmptyTickInputForTheExactPermit() {
        M3JavaWorldTickPermit permit = M3JavaWorldTickPermit.decode(
                encoded(1, 7), WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7);

        assertEquals(java.util.UUID.fromString(WORLD_ID), permit.worldId());
        assertEquals(java.util.UUID.fromString(EPOCH), permit.epoch());
        assertEquals(java.util.UUID.fromString(IDEMPOTENCY), permit.idempotencyKey());
        assertEquals(1, permit.sequence());
        assertEquals(7, permit.tickCounterBefore());
    }

    @Test
    void rejectsAnyPermitIdentitySequenceOrCounterSubstitution() {
        String valid = encoded(1, 7);
        assertThrows(
                IllegalArgumentException.class,
                () -> M3JavaWorldTickPermit.decode(valid, "3ac95ed2-5598-4d72-80e7-47fe00000009", EPOCH,
                        IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3JavaWorldTickPermit.decode(valid, WORLD_ID, "3ac95ed2-5598-4d72-80e7-47fe00000009",
                        IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3JavaWorldTickPermit.decode(valid, WORLD_ID, EPOCH,
                        "3ac95ed2-5598-4d72-80e7-47fe00000009", 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3JavaWorldTickPermit.decode(valid, WORLD_ID, EPOCH, IDEMPOTENCY, 2, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3JavaWorldTickPermit.decode(valid, WORLD_ID, EPOCH, IDEMPOTENCY, 1, 8));
    }

    @Test
    void rejectsPayloadsThatAddWorldOperationsOrMalformedMetadata() {
        String valid = encoded(1, 7);
        assertThrows(
                IllegalArgumentException.class,
                () -> M3JavaWorldTickPermit.decode(valid.replace("|0", "|1"), WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3JavaWorldTickPermit.decode(valid.replace("RSFT|4|763", "RSFT|3|763"), WORLD_ID, EPOCH,
                        IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3JavaWorldTickPermit.decode(valid + "|extra", WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3JavaWorldTickPermit.decode(valid.replace("|7|0", "|07|0"), WORLD_ID, EPOCH,
                        IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3JavaWorldTickPermit.decode(valid.replace("RSFT", "RSＦT"), WORLD_ID, EPOCH,
                        IDEMPOTENCY, 1, 7));
    }

    private static String encoded(long sequence, int tickCounterBefore) {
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
                + "|0";
    }
}

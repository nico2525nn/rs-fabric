package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

final class M3JavaWorldTickPermitTest {
    private static final String WORLD_ID = "3ac95ed2-5598-4d72-80e7-47fe00000001";
    private static final String EPOCH = "3ac95ed2-5598-4d72-80e7-47fe00000002";
    private static final String IDEMPOTENCY = "3ac95ed2-5598-4d72-80e7-47fe00000003";
    private static final List<String> DIMENSIONS = List.of(
            "minecraft:overworld", "minecraft:the_end", "minecraft:the_nether");

    @Test
    void acceptsAnIdentityBoundEmptyTickInputForTheExactPermit() {
        M3JavaWorldTickPermit permit = decode(encoded(1, 7), WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7);

        assertEquals(java.util.UUID.fromString(WORLD_ID), permit.worldId());
        assertEquals(java.util.UUID.fromString(EPOCH), permit.epoch());
        assertEquals(java.util.UUID.fromString(IDEMPOTENCY), permit.idempotencyKey());
        assertEquals(1, permit.sequence());
        assertEquals(7, permit.tickCounterBefore());
        assertEquals(DIMENSIONS, permit.worldOwnership().dimensions());
        assertEquals(0, permit.worldOwnership().assignments().get(0).rustOwnedMask());
        assertEquals(
                M3WorldOwnership.KNOWN_DOMAIN_MASK,
                permit.worldOwnership().assignments().get(0).javaOwnedMask());
    }

    @Test
    void requiresExplicitRustTimeAdmissionAndTheExactOverworldOwner() {
        String rustTimePermit = encoded(1, 7).replace(
                "|minecraft:overworld|0|2047", "|minecraft:overworld|4|2043");
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(rustTimePermit, WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(encoded(1, 7), WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7, DIMENSIONS, true));

        M3JavaWorldTickPermit permit = decode(
                rustTimePermit, WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7, DIMENSIONS, true);
        assertEquals(4, permit.worldOwnership().assignmentFor("minecraft:overworld").rustOwnedMask());
    }

    @Test
    void rejectsRustTimeAdmissionWhenTheExactOverworldIsAbsent() {
        String withoutOverworld = encoded(1, 7).replace("minecraft:overworld", "modded:moon");

        assertThrows(
                IllegalArgumentException.class,
                () -> decode(
                        withoutOverworld,
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        List.of("modded:moon", "minecraft:the_end", "minecraft:the_nether"),
                        true));
    }

    @Test
    void rejectsRustTimeAssignedToAModdedDimensionWhileOverworldIsLoaded() {
        String wrongDimensionOwner = encoded(1, 7).replace(
                "|minecraft:the_end|0|2047", "|modded:moon|4|2043");
        List<String> expectedDimensions =
                List.of("minecraft:overworld", "modded:moon", "minecraft:the_nether");

        assertThrows(
                IllegalArgumentException.class,
                () -> decode(
                        wrongDimensionOwner,
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7,
                        expectedDimensions,
                        true));

        String[] wrongDimensionOwnerMap = {
            "minecraft:overworld", "0", "2047",
            "modded:moon", "4", "2043",
            "minecraft:the_nether", "0", "2047"
        };
        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldOwnership.decodePermitFields(wrongDimensionOwnerMap, 0, 3));
    }

    @Test
    void rejectsAnyPermitIdentitySequenceOrCounterSubstitution() {
        String valid = encoded(1, 7);
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid, "3ac95ed2-5598-4d72-80e7-47fe00000009", EPOCH, IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid, WORLD_ID, "3ac95ed2-5598-4d72-80e7-47fe00000009", IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid, WORLD_ID, EPOCH, "3ac95ed2-5598-4d72-80e7-47fe00000009", 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid, WORLD_ID, EPOCH, IDEMPOTENCY, 2, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid, WORLD_ID, EPOCH, IDEMPOTENCY, 1, 8));
    }

    @Test
    void rejectsPayloadsThatAddWorldOperationsOrMalformedMetadata() {
        String valid = encoded(1, 7);
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid.replace("|0|3|", "|1|3|"), WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid.replace("RSFT|5|763", "RSFT|4|763"), WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid + "|extra", WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid.replace("|7|0|3|", "|07|0|3|"), WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid.replace("RSFT", "RSＦT"), WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid, WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7, List.of(
                        "minecraft:overworld", "minecraft:the_nether", "minecraft:the_end")));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(
                        valid.replace("|minecraft:the_end|0|2047", "|minecraft:the_end|1|2046"),
                        WORLD_ID,
                        EPOCH,
                        IDEMPOTENCY,
                        1,
                        7));
        assertThrows(
                IllegalArgumentException.class,
                () -> decode(valid.replace("|3|minecraft:overworld", "|03|minecraft:overworld"),
                        WORLD_ID, EPOCH, IDEMPOTENCY, 1, 7));
    }

    private static String encoded(long sequence, int tickCounterBefore) {
        return "RSFT|5|763|"
                + WORLD_ID
                + "|"
                + EPOCH
                + "|"
                + sequence
                + "|"
                + IDEMPOTENCY
                + "|"
                + Integer.toUnsignedString(tickCounterBefore)
                + "|0|3|minecraft:overworld|0|2047|minecraft:the_end|0|2047|minecraft:the_nether|0|2047";
    }

    private static M3JavaWorldTickPermit decode(
            String encoded,
            String worldId,
            String epoch,
            String idempotencyKey,
            long sequence,
            int tickCounterBefore) {
        return decode(encoded, worldId, epoch, idempotencyKey, sequence, tickCounterBefore, DIMENSIONS);
    }

    private static M3JavaWorldTickPermit decode(
            String encoded,
            String worldId,
            String epoch,
            String idempotencyKey,
            long sequence,
            int tickCounterBefore,
            List<String> expectedDimensions) {
        return decode(encoded, worldId, epoch, idempotencyKey, sequence, tickCounterBefore, expectedDimensions, false);
    }

    private static M3JavaWorldTickPermit decode(
            String encoded,
            String worldId,
            String epoch,
            String idempotencyKey,
            long sequence,
            int tickCounterBefore,
            List<String> expectedDimensions,
            boolean rustWorldTimeExpected) {
        return M3JavaWorldTickPermit.decode(
                encoded,
                worldId,
                epoch,
                idempotencyKey,
                sequence,
                tickCounterBefore,
                expectedDimensions,
                rustWorldTimeExpected);
    }
}

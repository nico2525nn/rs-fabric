package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class M3DimensionTravelProbeTest {
    private static final Map<String, String> PROPERTIES = Map.of(
            "rsfabric.m3.playerActionTransactionProbe", "true",
            "rsfabric.m3.playerActionDurableCommit", "true",
            "rsfabric.m3.playerActionDimension", "minecraft:the_nether",
            "rsfabric.m3.testPlayerActionDimensionSequence", "minecraft:the_nether,minecraft:the_end",
            "rsfabric.m3.testDimensionTravelSequence", "minecraft:overworld,minecraft:the_nether,minecraft:the_end");

    @Test
    void dimensionActionSequenceRequiresItsExactDurableTravelProfile() {
        Map<String, String> previous = new HashMap<>();
        PROPERTIES.keySet().forEach(name -> previous.put(name, System.getProperty(name)));
        try {
            PROPERTIES.forEach(System::setProperty);

            assertTrue(M3DimensionTravelProbe.isDurableDimensionActionSequenceProfile());
            assertFalse(M3DimensionTravelProbe.isDurableEndActionProfile());

            System.setProperty("rsfabric.m3.playerActionDimension", "minecraft:the_end");
            assertTrue(M3DimensionTravelProbe.isDurableDimensionActionSequenceProfile());

            System.setProperty("rsfabric.m3.testPlayerActionDimensionSequence", "minecraft:the_end,minecraft:the_nether");
            assertFalse(M3DimensionTravelProbe.isDurableDimensionActionSequenceProfile());

            System.setProperty("rsfabric.m3.testPlayerActionDimensionSequence", "minecraft:the_nether,minecraft:the_end");
            System.clearProperty("rsfabric.m3.playerActionDurableCommit");
            assertFalse(M3DimensionTravelProbe.isDurableDimensionActionSequenceProfile());
        } finally {
            previous.forEach((name, value) -> {
                if (value == null) {
                    System.clearProperty(name);
                } else {
                    System.setProperty(name, value);
                }
            });
        }
    }

    @Test
    void dimensionReceiptKeepsTickAndPlayerActionIdempotencyKeysDistinct() {
        UUID worldId = UUID.fromString("406647e8-427d-4971-83b9-ce00ee06f58e");
        UUID epoch = UUID.fromString("bcae5a30-eefa-49b5-91d4-a340cc9d53b8");
        UUID tickKey = UUID.fromString("93495d1e-ae8e-4c2f-9c08-b75210e77bab");
        UUID actionKey = UUID.fromString("a2a52271-3757-4178-a878-c3b5b8db05ea");
        UUID playerId = UUID.fromString("d51211d3-4440-3f6b-9823-17931f047edb");
        M3WorldCommitPersistentState.Snapshot receipt = M3WorldCommitPersistentState.Snapshot.create(
                worldId,
                epoch,
                tickKey,
                108,
                1,
                M3WorldDimension.NETHER,
                100,
                100,
                0,
                "minecraft:glass",
                519,
                "minecraft:air",
                0);
        M3PlayerActionTransaction transaction = new M3PlayerActionTransaction(
                worldId,
                epoch,
                1,
                actionKey,
                1,
                playerId,
                M3WorldDimension.NETHER,
                100,
                100,
                0,
                "up",
                2,
                "stop",
                3,
                "minecraft:glass",
                "minecraft:air",
                M3PlayerActionTransaction.MAX_ACTION_AGE_MILLIS,
                M3PlayerActionTransaction.MAX_WORLD_RECEIPT_AGE_MILLIS,
                null);

        assertNotEquals(tickKey, actionKey);
        assertTrue(M3DimensionTravelProbe.matchesDurableDimensionActionReceipt(0, receipt, transaction));
        assertFalse(M3DimensionTravelProbe.matchesDurableDimensionActionReceipt(1, receipt, transaction));
    }
}

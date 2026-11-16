package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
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
}

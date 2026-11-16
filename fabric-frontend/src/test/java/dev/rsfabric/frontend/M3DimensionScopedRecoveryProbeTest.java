package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

final class M3DimensionScopedRecoveryProbeTest {
    @Test
    void parsesOnlyCanonicalOverworldAndNetherCellExpectations() {
        assertEquals(
                Map.of(
                        M3WorldDimension.OVERWORLD,
                        new M3DimensionScopedRecoveryProbe.ExpectedCell("minecraft:stone", 1),
                        M3WorldDimension.NETHER,
                        new M3DimensionScopedRecoveryProbe.ExpectedCell("minecraft:air", 0)),
                M3DimensionScopedRecoveryProbe.parseExpectations(
                        "minecraft:overworld=minecraft:stone|1,minecraft:the_nether=minecraft:air|0"));
    }

    @Test
    void rejectsNoncanonicalOrIncompleteRecoveryExpectations() {
        for (String encoded : new String[] {
            "minecraft:the_nether=minecraft:air|0,minecraft:overworld=minecraft:air|0",
            "minecraft:overworld=minecraft:air|00,minecraft:the_nether=minecraft:air|0",
            "minecraft:overworld=minecraft:air|0,minecraft:the_nether=minecraft:air|-1",
            "minecraft:overworld=minecraft:air|0,minecraft:the_nether=minecraft:air|0,",
            "minecraft:overworld=minecraft:air|0,minecraft:modded:block|1",
            "minecraft:overworld=minecraft:air|0,minecraft:the_nether=minecraft:air|0|1",
            "minecraft:overworld=minecraft:air|0,minecraft:the_nether=minecraft:air|not-a-state",
        }) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> M3DimensionScopedRecoveryProbe.parseExpectations(encoded),
                    encoded);
        }
        assertThrows(IllegalArgumentException.class, () -> M3DimensionScopedRecoveryProbe.parseExpectations(null));
    }
}

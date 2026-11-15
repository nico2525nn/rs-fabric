package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3WorldDimensionTest {
    @Test
    void admitsOnlyCanonicalVanillaDimensionIds() {
        assertTrue(M3WorldDimension.isSupported("minecraft:overworld"));
        assertTrue(M3WorldDimension.isSupported("minecraft:the_nether"));
        assertTrue(M3WorldDimension.isSupported("minecraft:the_end"));
        assertFalse(M3WorldDimension.isSupported("example:mod_dimension"));
        assertFalse(M3WorldDimension.isSupported("Minecraft:the_nether"));
        assertNull(M3WorldDimension.resolve(null, "minecraft:overworld"));
        assertNull(M3WorldDimension.resolve(null, "example:mod_dimension"));
    }

    @Test
    void keepsEqualCoordinatesDistinctAcrossDimensions() {
        var position = new net.minecraft.util.math.BlockPos(7, 70, -11);
        assertNotEquals(
                M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, position),
                M3WorldDimension.cellKey(M3WorldDimension.NETHER, position));
        assertEquals(
                M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, position),
                M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, position.toImmutable()));
    }

}

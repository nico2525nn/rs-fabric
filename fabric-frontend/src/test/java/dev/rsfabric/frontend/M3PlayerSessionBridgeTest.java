package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class M3PlayerSessionBridgeTest {
    @Test
    void sameCoordinatesInAnotherDimensionDoNotConsumeTheOverworldIntent() {
        BlockPos intentPosition = new BlockPos(12, 64, -7);

        assertFalse(M3PlayerSessionBridge.isPendingDurablePlayerActionWriteTarget(
                true,
                true,
                true,
                false,
                intentPosition,
                intentPosition));

        assertTrue(M3PlayerSessionBridge.isPendingDurablePlayerActionWriteTarget(
                true,
                true,
                true,
                true,
                intentPosition,
                intentPosition));
    }

    @Test
    void onlyTheExactOverworldPositionIsGuardedByThePendingIntent() {
        assertFalse(M3PlayerSessionBridge.isPendingDurablePlayerActionWriteTarget(
                true,
                true,
                true,
                true,
                new BlockPos(12, 64, -6),
                new BlockPos(12, 64, -7)));
    }
}

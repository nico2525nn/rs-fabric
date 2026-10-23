package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class M3PlayerActionBlockWriteIntentTest {
    @Test
    void sameCoordinatesInAnotherDimensionDoNotConsumeTheOverworldIntent() {
        Object overworld = new Object();
        Object nether = new Object();
        BlockPos intentPosition = new BlockPos(12, 64, -7);
        M3PlayerActionBlockWriteIntent intent = new M3PlayerActionBlockWriteIntent(overworld, intentPosition);
        intent.markPrepared();

        assertEquals(
                M3PlayerActionBlockWriteIntent.Route.PASS_THROUGH_TO_VANILLA,
                intent.route(nether, intentPosition));
        assertFalse(intent.consumed());

        assertEquals(
                M3PlayerActionBlockWriteIntent.Route.VALIDATE_PENDING_INTENT,
                intent.route(overworld, intentPosition));
        assertFalse(intent.consumed());

        intent.consume();
        assertTrue(intent.consumed());
        assertThrows(IllegalStateException.class, intent::consume);
    }

    @Test
    void onlyTheExactOverworldPositionIsGuardedByThePendingIntent() {
        Object overworld = new Object();
        M3PlayerActionBlockWriteIntent intent = new M3PlayerActionBlockWriteIntent(
                overworld, new BlockPos(12, 64, -7));

        assertEquals(
                M3PlayerActionBlockWriteIntent.Route.PASS_THROUGH_TO_VANILLA,
                intent.route(overworld, new BlockPos(12, 64, -6)));
        assertEquals(
                M3PlayerActionBlockWriteIntent.Route.VALIDATE_PENDING_INTENT,
                intent.route(overworld, new BlockPos(12, 64, -7)));
    }
}

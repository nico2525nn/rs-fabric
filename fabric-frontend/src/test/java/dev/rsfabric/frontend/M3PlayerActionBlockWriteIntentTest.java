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
        M3PlayerActionBlockWriteIntent intent = new M3PlayerActionBlockWriteIntent(overworld, intentPosition, false);
        intent.markPrepared();

        assertEquals(
                M3PlayerActionBlockWriteIntent.Route.PASS_THROUGH_JAVA_OWNED,
                intent.route(nether, intentPosition));
        assertFalse(intent.consumed());

        assertEquals(
                M3PlayerActionBlockWriteIntent.Route.VALIDATE_RUST_PROJECTION,
                intent.route(overworld, intentPosition));
        assertFalse(intent.consumed());

        intent.consumeVanillaWrite();
        assertTrue(intent.consumed());
        assertThrows(IllegalStateException.class, intent::consumeVanillaWrite);
    }

    @Test
    void onlyTheExactOverworldPositionIsGuardedByThePendingIntent() {
        Object overworld = new Object();
        M3PlayerActionBlockWriteIntent intent = new M3PlayerActionBlockWriteIntent(
                overworld, new BlockPos(12, 64, -7), false);

        assertEquals(
                M3PlayerActionBlockWriteIntent.Route.PASS_THROUGH_JAVA_OWNED,
                intent.route(overworld, new BlockPos(12, 64, -6)));
        assertEquals(
                M3PlayerActionBlockWriteIntent.Route.VALIDATE_RUST_PROJECTION,
                intent.route(overworld, new BlockPos(12, 64, -7)));
    }

    @Test
    void exactJavaFallbackWriteIsDistinguishedFromRustProjectionAndOtherCells() {
        Object overworld = new Object();
        BlockPos position = new BlockPos(12, 64, -7);
        M3PlayerActionBlockWriteIntent intent = new M3PlayerActionBlockWriteIntent(
                overworld, position, false, true);

        assertEquals(
                M3PlayerActionBlockWriteIntent.Route.PASS_THROUGH_JAVA_OWNED,
                intent.route(overworld, position.add(0, 1, 0)));
        assertEquals(
                M3PlayerActionBlockWriteIntent.Route.VALIDATE_JAVA_FALLBACK,
                intent.route(overworld, position));

        intent.markPrepared();
        intent.consumeVanillaWrite();
        assertTrue(intent.consumed());
        assertThrows(IllegalStateException.class, intent::consumeVanillaWrite);
    }

    @Test
    void fabricCallbackMutationIsArmedOnlyAfterTheVanillaWriteAndCompletesExactlyOnce() {
        Object overworld = new Object();
        BlockPos position = new BlockPos(12, 64, -7);
        M3PlayerActionBlockWriteIntent intent = new M3PlayerActionBlockWriteIntent(overworld, position, true);

        assertThrows(IllegalStateException.class, intent::armFabricCallbackWrite);
        intent.markPrepared();
        assertFalse(intent.fabricCallbackWriteArmed());
        assertThrows(IllegalStateException.class, intent::consumeFabricCallbackWrite);

        intent.consumeVanillaWrite();
        assertFalse(intent.consumed());
        assertThrows(IllegalStateException.class, intent::consumeVanillaWrite);

        intent.armFabricCallbackWrite();
        assertTrue(intent.fabricCallbackWriteArmed());
        intent.consumeFabricCallbackWrite();
        assertTrue(intent.consumed());
        assertThrows(IllegalStateException.class, intent::armFabricCallbackWrite);
        assertThrows(IllegalStateException.class, intent::consumeFabricCallbackWrite);
    }

    @Test
    void vanillaAirIntentCompletesOnTheVanillaWriteAndCannotArmAModWrite() {
        M3PlayerActionBlockWriteIntent intent = new M3PlayerActionBlockWriteIntent(
                new Object(), new BlockPos(12, 64, -7), false);
        intent.markPrepared();
        intent.consumeVanillaWrite();

        assertTrue(intent.consumed());
        assertThrows(IllegalStateException.class, intent::armFabricCallbackWrite);
    }
}

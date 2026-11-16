package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class M3PlayerActionPersistenceExpectedStateTest {
    @Test
    void reloadPhasesRequireTheirExactRecoveredBlockState() {
        assertEquals("minecraft:glass", M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-glass"));
        assertEquals(
                "minecraft:glass",
                M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-glass-readback"));
        assertEquals(
                "minecraft:gold_block",
                M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-gold"));
        assertEquals(
                "minecraft:gold_block",
                M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-gold-readback"));
        assertEquals(
                "minecraft:stone",
                M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-stone"));
        assertEquals("minecraft:air", M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload"));
        assertEquals(
                "minecraft:air", M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-air"));
        assertEquals(
                "minecraft:air",
                M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-air-readback"));
    }

    @Test
    void onlyDurableGoldReloadCanReadBackInTheEnd() {
        assertTrue(M3TickTransactionApplier.isDurableEndGoldRecoveryProfile(
                "reload-gold", "minecraft:the_end", true));
        assertFalse(M3TickTransactionApplier.isDurableEndGoldRecoveryProfile(
                "reload-gold", "minecraft:the_end", false));
        assertFalse(M3TickTransactionApplier.isDurableEndGoldRecoveryProfile(
                "reload-gold", "minecraft:overworld", true));
        assertFalse(M3TickTransactionApplier.isDurableEndGoldRecoveryProfile(
                "reload-air", "minecraft:the_end", true));
    }

    @Test
    void crashRecoveryReadbackDoesNotDependOnUnsavedPlayerPosition() {
        assertFalse(M3TickTransactionApplier.playerActionPersistenceRequiresViewMatch("reload-glass-readback"));
        assertFalse(M3TickTransactionApplier.playerActionPersistenceRequiresViewMatch("reload-air-readback"));
        assertFalse(M3TickTransactionApplier.playerActionPersistenceRequiresViewMatch("reload-gold-readback"));
        assertFalse(M3TickTransactionApplier.playerActionPersistenceRequiresViewMatch("reload-stone"));
        assertFalse(M3TickTransactionApplier.playerActionPersistenceRequiresViewMatch("reload"));
        assertFalse(M3TickTransactionApplier.playerActionPersistenceRequiresViewMatch("reload-air"));
        assertTrue(M3TickTransactionApplier.playerActionPersistenceRequiresViewMatch("reload-glass"));
        assertTrue(M3TickTransactionApplier.playerActionPersistenceRequiresViewMatch("reload-gold"));
        assertTrue(M3TickTransactionApplier.playerActionPersistenceRequiresViewMatch("reload-next-rust"));
        assertFalse(M3TickTransactionApplier.playerActionPersistenceViewMatchIsOptional("reload-next-rust", false));
        assertTrue(M3TickTransactionApplier.playerActionPersistenceViewMatchIsOptional("reload-next-rust", true));
        assertFalse(M3TickTransactionApplier.playerActionPersistenceViewMatchIsOptional("reload-glass", true));
        assertFalse(M3TickTransactionApplier.playerActionPersistenceInitialCrashViewResetAllowed("reload-glass"));
        assertTrue(M3TickTransactionApplier.playerActionPersistenceInitialCrashViewResetAllowed("reload-next-rust"));
        assertTrue(M3TickTransactionApplier.playerActionPersistenceViewMatchIsOptional("reload-air-readback", false));
    }

    @Test
    void rejectsUnknownReloadPhases() {
        assertThrows(
                IllegalStateException.class,
                () -> M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-stale"));
    }

    @Test
    void fixedPrepareTargetUsesTheSameBoundedCoordinateParserAsRestartReadback() {
        assertEquals(
                new BlockPos(-73, 70, 138),
                M3TickTransactionApplier.parsePlayerActionPersistencePosition("-73,70,138"));
        assertThrows(
                IllegalStateException.class,
                () -> M3TickTransactionApplier.parsePlayerActionPersistencePosition("-73,70"));
        assertThrows(
                IllegalStateException.class,
                () -> M3TickTransactionApplier.parsePlayerActionPersistencePosition("0,320,0"));
    }

    @Test
    void playerActionViewsOnlyUseAllowlistedSafeSupportBlocks() {
        assertTrue(M3TickTransactionApplier.isSafePlayerActionSupportBlock(Identifier.of("minecraft", "stone")));
        assertTrue(M3TickTransactionApplier.isSafePlayerActionSupportBlock(Identifier.of("minecraft", "dirt")));
        assertFalse(
                M3TickTransactionApplier.isSafePlayerActionSupportBlock(Identifier.of("minecraft", "magma_block")));
        assertFalse(
                M3TickTransactionApplier.isSafePlayerActionSupportBlock(Identifier.of("minecraft", "campfire")));
        assertFalse(M3TickTransactionApplier.isSafePlayerActionSupportBlock(
                Identifier.of("minecraft", "soul_campfire")));
        assertFalse(M3TickTransactionApplier.isSafePlayerActionSupportBlock(Identifier.of("minecraft", "cactus")));
        assertFalse(M3TickTransactionApplier.isSafePlayerActionSupportBlock(
                Identifier.of("minecraft", "sweet_berry_bush")));
        assertFalse(
                M3TickTransactionApplier.isSafePlayerActionSupportBlock(Identifier.of("minecraft", "wither_rose")));
        assertFalse(M3TickTransactionApplier.isSafePlayerActionSupportBlock(Identifier.of("minecraft", "fire")));
        assertFalse(
                M3TickTransactionApplier.isSafePlayerActionSupportBlock(Identifier.of("minecraft", "soul_fire")));
        assertFalse(M3TickTransactionApplier.isSafePlayerActionSupportBlock(Identifier.of("minecraft", "gold_block")));
        assertFalse(M3TickTransactionApplier.isSafePlayerActionSupportBlock(Identifier.of("examplemod", "safe_stone")));
    }

    @Test
    void retainsThePreparedWorldTargetAcrossPlayerReconnectsWithoutChangingPersistenceProfiles() {
        BlockPos target = new BlockPos(4, 70, -2);

        assertTrue(M3TickTransactionApplier.shouldRetainPlayerInteractionTarget(true, "", target));
        assertFalse(M3TickTransactionApplier.shouldRetainPlayerInteractionTarget(false, "", target));
        assertFalse(M3TickTransactionApplier.shouldRetainPlayerInteractionTarget(true, "prepare", target));
        assertFalse(M3TickTransactionApplier.shouldRetainPlayerInteractionTarget(true, "", null));
    }

    @Test
    void crossTargetIsTheImmediatelyAdjacentCellAlongTheBoundPlayerViewRay() {
        assertEquals(
                new BlockPos(-100, 70, 260),
                M3TickTransactionApplier.playerActionForwardTarget(
                        new BlockPos(-100, 70, 259),
                        new Vec3d(-99.5, 70.62, 258.5),
                        new Vec3d(0.0, 0.0, 1.0)));
    }

    @Test
    void crossTargetMayCrossAChunkBoundaryInsideTheSameRegionFile() {
        BlockPos primary = new BlockPos(-12, 68, 79);
        BlockPos secondary = M3TickTransactionApplier.playerActionForwardTarget(
                primary,
                new Vec3d(-11.5, 68.62, 78.5),
                new Vec3d(0.0, 0.0, 1.0));

        assertEquals(new BlockPos(-12, 68, 80), secondary);
        assertNotEquals(primary.getZ() >> 4, secondary.getZ() >> 4);
        assertEquals(primary.getZ() >> 9, secondary.getZ() >> 9);
    }

    @Test
    void crossTargetMayCrossAnMcaRegionBoundaryWhenTheAdjacentChunkIsLoaded() {
        BlockPos primary = new BlockPos(511, 68, 80);
        BlockPos secondary = M3TickTransactionApplier.playerActionForwardTarget(
                primary,
                new Vec3d(510.5, 68.62, 80.5),
                new Vec3d(1.0, 0.0, 0.0));

        assertEquals(new BlockPos(512, 68, 80), secondary);
        assertNotEquals(primary.getX() >> 4, secondary.getX() >> 4);
        assertNotEquals(primary.getX() >> 9, secondary.getX() >> 9);
    }

    @Test
    void crossTargetUsesThePrimaryBlockExitEvenWhenThePlayerIsMoreThanOneBlockAway() {
        assertEquals(
                new BlockPos(4, 96, -3),
                M3TickTransactionApplier.playerActionForwardTarget(
                        new BlockPos(4, 96, -4),
                        new Vec3d(4.5, 96.62, -5.5),
                        new Vec3d(0.0, 0.0, 1.0)));
    }

    @Test
    void crossTargetRejectsAViewRayThatStartsInsideThePrimaryBlock() {
        assertThrows(
                IllegalStateException.class,
                () -> M3TickTransactionApplier.playerActionForwardTarget(
                        new BlockPos(0, 65, 2),
                        new Vec3d(0.5, 65.62, 0.5),
                        new Vec3d(1.0, 0.0, 0.0)));
    }

    @Test
    void crossTargetRejectsAnAmbiguousCornerExit() {
        assertThrows(
                IllegalStateException.class,
                () -> M3TickTransactionApplier.playerActionForwardTarget(
                        new BlockPos(0, 64, 0),
                        new Vec3d(-0.5, 64.5, -0.5),
                        new Vec3d(1.0, 0.0, 1.0)));
    }
}

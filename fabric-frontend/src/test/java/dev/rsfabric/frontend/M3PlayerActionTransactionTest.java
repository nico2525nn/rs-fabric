package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractBlockC2SPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.hit.BlockHitResult;
import org.junit.jupiter.api.Test;

final class M3PlayerActionTransactionTest {
    private static final String WORLD_ID = "a3dc97a6-00bb-49b6-a8b2-30c723400001";
    private static final String EPOCH = "a3dc97a6-00bb-49b6-a8b2-30c723400002";
    private static final String IDEMPOTENCY = "a3dc97a6-00bb-49b6-a8b2-30c723400003";
    private static final String PLAYER = "a3dc97a6-00bb-49b6-a8b2-30c723400004";
    private static final BlockPos POSITION = new BlockPos(-16, 70, 32);

    @Test
    void acceptsTheExactRustIssuedStartAndStopPair() {
        M3PlayerActionTransaction start = M3PlayerActionTransaction.decode(
                encoded("start", 1), WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), packet(1, true));
        M3PlayerActionTransaction stop = M3PlayerActionTransaction.decode(
                encoded("stop", 2), WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), packet(2, false));

        assertEquals(1, start.operationSequence());
        assertEquals("start", start.phase());
        assertEquals("stop", stop.phase());
        assertTrue(start.sameOperation(stop));
        assertEquals("minecraft:air", stop.resultBlock());
        assertEquals(2_000, start.maxAgeMillis());
        assertEquals(30_000, stop.worldReceiptMaxAgeMillis());
        assertEquals(30_000_000_123L, stop.worldReceiptDeadlineNanos(123));
        assertThrows(ArithmeticException.class, () -> stop.worldReceiptDeadlineNanos(Long.MAX_VALUE));

        M3PlayerActionTransaction abort = M3PlayerActionTransaction.decode(
                encoded("abort", 2),
                WORLD_ID,
                EPOCH,
                7,
                UUID.fromString(PLAYER),
                new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, POSITION, Direction.UP, 2));
        assertTrue(start.sameOperation(abort));
        assertTrue(M3PlayerSessionBridge.isMatchingPlayerActionOperation(start, abort));
        M3PlayerActionTransaction stale = M3PlayerActionTransaction.decode(
                encoded("abort", 2).replace(IDEMPOTENCY, "a3dc97a6-00bb-49b6-a8b2-30c723400005"),
                WORLD_ID,
                EPOCH,
                7,
                UUID.fromString(PLAYER),
                new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, POSITION, Direction.UP, 2));
        assertFalse(start.sameOperation(stale));
        assertFalse(M3PlayerSessionBridge.isMatchingPlayerActionOperation(start, stale));
    }

    @Test
    void bindsBothPacketsToTheSameSupportedDimensionAndRejectsModdedDimensions() {
        M3PlayerActionTransaction netherStart = M3PlayerActionTransaction.decode(
                encoded("start", 1).replace("|minecraft:overworld|", "|minecraft:the_nether|"),
                WORLD_ID,
                EPOCH,
                7,
                UUID.fromString(PLAYER),
                packet(1, true));
        M3PlayerActionTransaction netherStop = M3PlayerActionTransaction.decode(
                encoded("stop", 2).replace("|minecraft:overworld|", "|minecraft:the_nether|"),
                WORLD_ID,
                EPOCH,
                7,
                UUID.fromString(PLAYER),
                packet(2, false));
        assertEquals("minecraft:the_nether", netherStart.dimension());
        assertTrue(netherStart.sameOperation(netherStop));

        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        encoded("start", 1).replace("|minecraft:overworld|", "|example:mod_dimension|"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        packet(1, true)));
    }

    @Test
    void allowsJavaFallbackOnlyForAnUnsupportedNonAirBreakBaseline() {
        M3PlayerActionTransaction start = M3PlayerActionTransaction.decode(
                encoded("start", 1), WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), packet(1, true));
        M3PlayerActionTransaction stop = M3PlayerActionTransaction.decode(
                encoded("stop", 2), WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), packet(2, false));

        assertTrue(start.supportsJavaFallbackBreak());
        assertTrue(stop.matchesJavaFallbackBaseline("minecraft:gold_block", 34));
        assertTrue(stop.matchesJavaFallbackBaseline("example:modded_ore", 91));
        assertFalse(stop.matchesJavaFallbackBaseline("minecraft:glass", 21));
        assertFalse(stop.matchesJavaFallbackBaseline("minecraft:air", 0));
        assertFalse(stop.matchesJavaFallbackBaseline("minecraft:gold_block", 0));

        M3PlayerActionTransaction callback = M3PlayerActionTransaction.decode(
                inventoryEncoded("stop", 2), WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), packet(2, false), true);
        assertFalse(callback.supportsJavaFallbackBreak());
    }

    @Test
    void callbackInterestAllowsOnlyTheExactExpectedGlassBaselineToUseJavaFallback() {
        M3PlayerActionTransaction transaction = M3PlayerActionTransaction.decode(
                encoded("stop", 2), WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), packet(2, false));

        assertTrue(transaction.matchesJavaFallbackBaseline(
                "minecraft:glass",
                21,
                M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK));
        assertFalse(transaction.matchesJavaFallbackBaseline(
                "minecraft:gold_block",
                34,
                M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK));
        assertFalse(transaction.matchesJavaFallbackBaseline("minecraft:glass", 21));
        assertFalse(transaction.matchesJavaFallbackBaseline(
                "minecraft:air",
                0,
                M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK));
    }

    @Test
    void replansOnlyTheExactRustStartStopPairToCallbackFallbackForGlass() {
        M3PlayerActionTransaction start = M3PlayerActionTransaction.decode(
                encoded("start", 1), WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), packet(1, true));
        M3PlayerActionTransaction stop = M3PlayerActionTransaction.decode(
                encoded("stop", 2), WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), packet(2, false));

        assertTrue(stop.canReplanPlayerBreakCallbackFallbackFrom(
                start,
                true,
                false,
                null,
                M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK,
                "minecraft:glass",
                21));
        assertFalse(stop.canReplanPlayerBreakCallbackFallbackFrom(
                start,
                false,
                false,
                null,
                M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK,
                "minecraft:glass",
                21));
        assertFalse(stop.canReplanPlayerBreakCallbackFallbackFrom(
                start,
                true,
                true,
                null,
                M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK,
                "minecraft:glass",
                21));
        assertFalse(stop.canReplanPlayerBreakCallbackFallbackFrom(
                start,
                true,
                false,
                M3PlayerActionTransaction.JavaFallbackReason.UNSUPPORTED_BLOCK_BASELINE,
                M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK,
                "minecraft:glass",
                21));
        assertFalse(stop.canReplanPlayerBreakCallbackFallbackFrom(
                start,
                true,
                false,
                null,
                M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK,
                "minecraft:gold_block",
                34));
        assertFalse(stop.canReplanPlayerBreakCallbackFallbackFrom(
                start, true, false, null, null, "minecraft:glass", 21));

        M3PlayerActionTransaction differentStart = M3PlayerActionTransaction.decode(
                encoded("start", 1).replace(IDEMPOTENCY, "a3dc97a6-00bb-49b6-a8b2-30c723400005"),
                WORLD_ID,
                EPOCH,
                7,
                UUID.fromString(PLAYER),
                packet(1, true));
        assertFalse(stop.canReplanPlayerBreakCallbackFallbackFrom(
                differentStart,
                true,
                false,
                null,
                M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK,
                "minecraft:glass",
                21));
        assertFalse(stop.canReplanPlayerBreakCallbackFallbackFrom(
                stop,
                true,
                false,
                null,
                M3PlayerActionTransaction.JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK,
                "minecraft:glass",
                21));
    }

    @Test
    void keepsTheTwoSecondDeadlineWhenRustDoesNotRequireAWorldReceipt() {
        M3PlayerActionTransaction transaction = M3PlayerActionTransaction.decode(
                encoded("start", 1).replace("|2000|30000", "|2000|2000"),
                WORLD_ID,
                EPOCH,
                7,
                UUID.fromString(PLAYER),
                packet(1, true));

        assertEquals(2_000, transaction.worldReceiptMaxAgeMillis());
        assertEquals(2_000_000_123L, transaction.worldReceiptDeadlineNanos(123));
    }

    @Test
    void keepsAChangedFacePacketExactWithoutChangingTheBlockOperationIdentity() {
        M3PlayerActionTransaction start = M3PlayerActionTransaction.decode(
                encoded("start", 1, "up"), WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), packet(1, true));
        M3PlayerActionTransaction stop = M3PlayerActionTransaction.decode(
                encoded("stop", 2, "north"),
                WORLD_ID,
                EPOCH,
                7,
                UUID.fromString(PLAYER),
                packet(2, false, Direction.NORTH));

        assertEquals("up", start.direction());
        assertEquals("north", stop.direction());
        assertTrue(start.sameOperation(stop));
    }

    @Test
    void rejectsDifferentSessionTargetPacketWorldOrEpoch() {
        String permit = encoded("start", 1);
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(permit, WORLD_ID, EPOCH, 8, UUID.fromString(PLAYER), packet(1, true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(permit, WORLD_ID, EPOCH, 7, UUID.randomUUID(), packet(1, true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(permit, WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), packet(2, true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        permit, "a3dc97a6-00bb-49b6-a8b2-30c723400009", EPOCH, 7, UUID.fromString(PLAYER), packet(1, true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        permit, WORLD_ID, "a3dc97a6-00bb-49b6-a8b2-30c723400009", 7, UUID.fromString(PLAYER), packet(1, true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        permit, WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER),
                        new PlayerActionC2SPacket(
                                PlayerActionC2SPacket.Action.START_DESTROY_BLOCK,
                                POSITION.add(1, 0, 0),
                                Direction.UP,
                                1)));
    }

    @Test
    void rejectsMalformedAndOversizedPermits() {
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        "x".repeat(M3PlayerActionTransaction.MAX_ENCODED_BYTES + 1),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        packet(1, true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        encoded("start", 1).replace("|minecraft:glass|", "|minecraft:dirt|"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        packet(1, true)));
    }

    @Test
    void rejectsUnsupportedActionOrWorldReceiptDeadlines() {
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        encoded("start", 1).replace("|2000|30000", "|2500|30000"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        packet(1, true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        encoded("start", 1).replace("|2000|30000", "|2000|30001"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        packet(1, true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        encoded("start", 1).replace("RSFM|2|", "RSFM|1|"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        packet(1, true)));
    }

    @Test
    void bindsInventoryCallbackPermitToTheSameOperationAndExactJavaOwnedTransition() {
        M3PlayerActionTransaction start = M3PlayerActionTransaction.decode(
                inventoryEncoded("start", 1),
                WORLD_ID,
                EPOCH,
                7,
                UUID.fromString(PLAYER),
                packet(1, true),
                true);
        M3PlayerActionTransaction stop = M3PlayerActionTransaction.decode(
                inventoryEncoded("stop", 2),
                WORLD_ID,
                EPOCH,
                7,
                UUID.fromString(PLAYER),
                packet(2, false),
                true);

        assertTrue(start.sameOperation(stop));
        assertEquals("rsfabric_m3_inventory_probe:player_block_break_after", stop.inventoryCallbackPermit().callbackId());
        assertEquals("player_inventory", stop.inventoryCallbackPermit().domainId());
        assertEquals(0, stop.inventoryCallbackPermit().slot());
        assertEquals("minecraft:air", stop.inventoryCallbackPermit().beforeItemId());
        assertEquals(0, stop.inventoryCallbackPermit().beforeCount());
        assertEquals("minecraft:diamond", stop.inventoryCallbackPermit().afterItemId());
        assertEquals(1, stop.inventoryCallbackPermit().afterCount());

        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        encoded("start", 1), WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), packet(1, true), true));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        inventoryEncoded("start", 1).replace("|player_inventory|", "|player_xp|"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        packet(1, true),
                        true));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        inventoryEncoded("start", 1).replace("|player_inventory|0|", "|player_inventory|1|"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        packet(1, true),
                        true));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decode(
                        inventoryEncoded("start", 1).replace("|minecraft:diamond|1", "|minecraft:diamond|2"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        packet(1, true),
                        true));
    }

    @Test
    void inventoryCallbackOperationAllowsPerPacketFaceChanges() {
        M3PlayerActionTransaction start = M3PlayerActionTransaction.decode(
                inventoryEncoded("start", 1, "up"),
                WORLD_ID,
                EPOCH,
                7,
                UUID.fromString(PLAYER),
                packet(1, true),
                true);
        M3PlayerActionTransaction stop = M3PlayerActionTransaction.decode(
                inventoryEncoded("stop", 2, "north"),
                WORLD_ID,
                EPOCH,
                7,
                UUID.fromString(PLAYER),
                packet(2, false, Direction.NORTH),
                true);

        assertTrue(start.sameOperation(stop));
        assertEquals("north", stop.direction());
        assertEquals("rsfabric_m3_inventory_probe:player_block_break_after", stop.inventoryCallbackPermit().callbackId());
    }

    @Test
    void acceptsOnlyAnExactMainHandAirToStonePlacementPacket() {
        M3PlayerActionTransaction transaction = M3PlayerActionTransaction.decodePlacement(
                placementEncoded(11), WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), placementPacket(11));

        assertEquals(POSITION, transaction.position());
        assertEquals("east", transaction.direction());
        assertEquals("place", transaction.phase());
        assertEquals(11, transaction.startPacketSequence());
        assertEquals(11, transaction.packetSequence());
        assertEquals("minecraft:air", transaction.expectedBlock());
        assertEquals("minecraft:stone", transaction.resultBlock());
        assertEquals(2, transaction.inventoryCallbackPermit().version());
        assertEquals("minecraft:vanilla_block_placement", transaction.inventoryCallbackPermit().callbackId());
        assertEquals("minecraft:stone", transaction.inventoryCallbackPermit().beforeItemId());
        assertEquals(1, transaction.inventoryCallbackPermit().beforeCount());
        assertEquals("minecraft:air", transaction.inventoryCallbackPermit().afterItemId());
        assertEquals(0, transaction.inventoryCallbackPermit().afterCount());
    }

    @Test
    void rejectsPlacementPermitsForDifferentTargetsHandsFacesSequencesOrInventoryTransitions() {
        String permit = placementEncoded(11);
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decodePlacement(
                        permit, WORLD_ID, EPOCH, 8, UUID.fromString(PLAYER), placementPacket(11)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decodePlacement(
                        permit, WORLD_ID, EPOCH, 7, UUID.randomUUID(), placementPacket(11)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decodePlacement(
                        permit, WORLD_ID, EPOCH, 7, UUID.fromString(PLAYER), placementPacket(12)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decodePlacement(
                        placementEncoded(11).replace("|-16|70|32|", "|-15|70|32|"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        placementPacket(11)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decodePlacement(
                        placementEncoded(11).replace("|east|", "|west|"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        placementPacket(11)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decodePlacement(
                        placementEncoded(11).replace("|minecraft:stone|1|minecraft:air|0", "|minecraft:stone|2|minecraft:air|0"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        placementPacket(11)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decodePlacement(
                        placementEncoded(11).replace("RSFM|4|", "RSFM|3|"),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        placementPacket(11)));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3PlayerActionTransaction.decodePlacement(
                        placementEncoded(11),
                        WORLD_ID,
                        EPOCH,
                        7,
                        UUID.fromString(PLAYER),
                        new PlayerInteractBlockC2SPacket(
                                Hand.OFF_HAND,
                                placementPacket(11).getBlockHitResult(),
                                11)));
    }

    private static PlayerActionC2SPacket packet(int sequence, boolean start) {
        return packet(sequence, start, Direction.UP);
    }

    private static PlayerActionC2SPacket packet(int sequence, boolean start, Direction direction) {
        return new PlayerActionC2SPacket(
                start
                        ? PlayerActionC2SPacket.Action.START_DESTROY_BLOCK
                        : PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK,
                POSITION,
                direction,
                sequence);
    }

    private static String encoded(String phase, int packetSequence) {
        return encoded(phase, packetSequence, "up");
    }

    private static String encoded(String phase, int packetSequence, String direction) {
        return "RSFM|2|763|"
                + WORLD_ID + "|" + EPOCH + "|1|" + IDEMPOTENCY + "|7|" + PLAYER
                + "|minecraft:overworld|-16|70|32|" + direction + "|1|" + phase + "|" + packetSequence
                + "|minecraft:glass|minecraft:air|2000|30000";
    }

    private static String inventoryEncoded(String phase, int packetSequence) {
        return inventoryEncoded(phase, packetSequence, "up");
    }

    private static String inventoryEncoded(String phase, int packetSequence, String direction) {
        return encoded(phase, packetSequence, direction)
                .replace("RSFM|2|", "RSFM|3|")
                + "|rsfabric_m3_inventory_probe:player_block_break_after|player_inventory|0"
                + "|minecraft:air|0|minecraft:diamond|1";
    }

    private static PlayerInteractBlockC2SPacket placementPacket(int sequence) {
        BlockPos support = POSITION.offset(Direction.WEST);
        return new PlayerInteractBlockC2SPacket(
                Hand.MAIN_HAND,
                new BlockHitResult(Vec3d.ofCenter(support), Direction.EAST, support, false),
                sequence);
    }

    private static String placementEncoded(int sequence) {
        return "RSFM|4|763|"
                + WORLD_ID + "|" + EPOCH + "|1|" + IDEMPOTENCY + "|7|" + PLAYER
                + "|minecraft:overworld|-16|70|32|east|" + sequence + "|place|" + sequence
                + "|minecraft:air|minecraft:stone|2000|30000"
                + "|minecraft:vanilla_block_placement|player_inventory|0|minecraft:stone|1|minecraft:air|0";
    }
}

package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

final class M3PlayerSessionMailboxTest {
    private static final String PLAYER_UUID = "123e4567-e89b-12d3-a456-426614174000";

    @Test
    void multipleIncreasingGenerationsShareTheWorldDurabilityGate() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String secondUuid = "223e4567-e89b-12d3-a456-426614174000";
        byte[] firstInbound = {2, 0, 1};
        byte[] secondInbound = {2, 0, 2};
        byte[] firstOutbound = {2, 1, 1};
        byte[] secondOutbound = {2, 1, 2};

        assertTrue(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertFalse(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(2, secondUuid, "Player_2", "[]", "127.0.0.1"));
        assertFalse(mailbox.open(3, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertEquals(1, mailbox.activeGeneration());
        assertArrayEquals(new long[] {1, 2}, mailbox.activeGenerations());
        assertTrue(mailbox.offerInbound(1, firstInbound));
        assertTrue(mailbox.offerInbound(2, secondInbound));
        assertArrayEquals(firstInbound, mailbox.pollInbound(1));
        assertArrayEquals(secondInbound, mailbox.pollInbound(2));

        assertTrue(mailbox.beginDurableOutboundGate(1, 1));
        assertTrue(mailbox.offerOutbound(1, firstOutbound));
        assertTrue(mailbox.offerOutbound(2, secondOutbound));
        assertNull(mailbox.pollOutbound(1));
        assertNull(mailbox.pollOutbound(2), "a broadcast to another player must remain behind the world receipt");
        assertTrue(mailbox.releaseDurableOutboundGate(1, 1));
        assertArrayEquals(firstOutbound, mailbox.pollOutbound(1));
        assertArrayEquals(secondOutbound, mailbox.pollOutbound(2));

        assertTrue(mailbox.finishClose(1, 0));
        assertArrayEquals(new long[] {2}, mailbox.activeGenerations());
        assertEquals(2, mailbox.activeGeneration());
        assertFalse(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertTrue(mailbox.closed(1));
        assertEquals(0, mailbox.closedPlayerCount(1));
        assertFalse(mailbox.closed(1));
        assertTrue(mailbox.offerInbound(2, new byte[] {1, 0}));
        assertArrayEquals(new byte[] {1, 0}, mailbox.pollInbound(2));
        assertNull(mailbox.failure(2));
    }

    @Test
    void boundsConcurrentAndUnretiredSessionGenerations() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        for (int generation = 1; generation <= M3PlayerSessionMailbox.MAX_ACTIVE_SESSIONS; generation++) {
            assertTrue(mailbox.open(
                    generation,
                    UUID.randomUUID().toString(),
                    "Player_" + generation,
                    "[]",
                    "127.0.0.1"));
        }
        assertEquals(M3PlayerSessionMailbox.MAX_ACTIVE_SESSIONS, mailbox.activeGenerations().length);
        assertFalse(mailbox.open(17, UUID.randomUUID().toString(), "Player_17", "[]", "127.0.0.1"));

        mailbox.finishClose(1, 0);
        assertTrue(mailbox.open(17, UUID.randomUUID().toString(), "Player_17", "[]", "127.0.0.1"));
        assertEquals(M3PlayerSessionMailbox.MAX_ACTIVE_SESSIONS, mailbox.activeGenerations().length);
        assertFalse(mailbox.open(18, UUID.randomUUID().toString(), "Player_18", "[]", "127.0.0.1"));

        assertEquals(0, mailbox.closedPlayerCount(1));
        mailbox.finishClose(2, 0);
        assertTrue(mailbox.open(18, UUID.randomUUID().toString(), "Player_18", "[]", "127.0.0.1"));
        assertEquals(M3PlayerSessionMailbox.MAX_ACTIVE_SESSIONS, mailbox.activeGenerations().length);
    }

    @Test
    void malformedTrafficFailsOnlyItsOwnGeneration() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String secondUuid = "323e4567-e89b-12d3-a456-426614174000";

        assertTrue(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(2, secondUuid, "Player_2", "[]", "127.0.0.1"));
        assertFalse(mailbox.offerInbound(1, new byte[] {2, (byte) 0x80, 0}));

        assertEquals("invalid inbound Minecraft frame", mailbox.failure(1));
        assertNull(mailbox.failure(2));
        byte[] healthyFrame = {2, 0, 2};
        assertTrue(mailbox.offerInbound(2, healthyFrame));
        assertArrayEquals(healthyFrame, mailbox.pollInbound(2));
        assertEquals(0, mailbox.inboundBytes());

        mailbox.finishClose(1, 1);
        assertEquals("invalid inbound Minecraft frame", mailbox.failure(1));
        assertEquals(1, mailbox.closedPlayerCount(1));
        assertNull(mailbox.failure(1));
        assertNull(mailbox.failure(2));
    }

    @Test
    void rejectsInvalidIdentityAndMalformedFrames() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();

        assertFalse(mailbox.open(1, UUID.randomUUID().toString(), "invalid name", "[]", "127.0.0.1"));
        assertFalse(mailbox.open(1, UUID.randomUUID().toString(), "Player", "[]", "localhost"));
        assertTrue(mailbox.open(1, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertFalse(mailbox.offerInbound(1, new byte[] {2, (byte) 0x80, 0}));
        assertEquals("invalid inbound Minecraft frame", mailbox.failure(1));
        assertNull(mailbox.pollInbound(1));
        mailbox.finishClose(1, 0);
        assertEquals("invalid inbound Minecraft frame", mailbox.failure(1));
    }

    @Test
    void copiesFramesAndIgnoresStaleGenerations() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        byte[] frame = {2, 0, 1};
        assertTrue(mailbox.open(4, PLAYER_UUID, "Player", "[]", "::1"));
        assertFalse(mailbox.offerInbound(3, frame));
        assertTrue(mailbox.offerInbound(4, frame));
        frame[2] = 9;
        assertArrayEquals(new byte[] {2, 0, 1}, mailbox.pollInbound(4));
        assertTrue(mailbox.offerInbound(4, new byte[] {1, 0}));
        assertArrayEquals(new byte[] {1, 0}, mailbox.pollInbound(4));

        assertTrue(mailbox.offerOutbound(4, new byte[] {2, 1, 2}));
        assertArrayEquals(new byte[] {2, 1, 2}, mailbox.pollOutbound(4));
        assertNull(mailbox.pollOutbound(3));
        assertEquals(0, mailbox.inboundBytes());
        assertEquals(0, mailbox.outboundBytes());
    }

    @Test
    void decodesExactProtocol763BlockUpdateCoordinatesAndState() {
        M3PlayerSessionMailbox.BlockUpdate air = M3PlayerSessionMailbox.decodeBlockUpdate(
                blockUpdateFrame(-73, 70, 138, 0));
        assertEquals(new M3PlayerSessionMailbox.BlockUpdate(-73, 70, 138, 0), air);

        M3PlayerSessionMailbox.BlockUpdate gold = M3PlayerSessionMailbox.decodeBlockUpdate(
                blockUpdateFrame(-73, 70, 138, 2091));
        assertEquals(new M3PlayerSessionMailbox.BlockUpdate(-73, 70, 138, 2091), gold);
    }

    @Test
    void blockUpdateTraceDecoderRejectsOtherPacketIdsAndMalformedFrames() {
        assertNull(M3PlayerSessionMailbox.decodeBlockUpdate(new byte[] {2, 9, 0}));
        assertNull(M3PlayerSessionMailbox.decodeBlockUpdate(new byte[] {2, 10, 0}));

        byte[] trailing = blockUpdateFrame(-73, 70, 138, 0);
        trailing = java.util.Arrays.copyOf(trailing, trailing.length + 1);
        trailing[trailing.length - 1] = 1;
        assertNull(M3PlayerSessionMailbox.decodeBlockUpdate(trailing));
    }

    @Test
    void keepsRustActionPermitsBoundedAndPairedWithTheirExactPacket() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String permit = "RSFM|2|763|world|epoch|1|key|1|player|minecraft:overworld|1|70|2|up|1|start|1|minecraft:glass|minecraft:air|2000|30000";
        assertTrue(mailbox.open(4, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertFalse(mailbox.offerInbound(3, new byte[] {2, 0, 1}, permit));
        assertNull(mailbox.pollActionPermit(4));
        byte[] abortWithoutPermit = {2, 0, 1};
        byte[] startWithPermit = {2, 0, 2};
        assertTrue(mailbox.offerInbound(4, abortWithoutPermit));
        assertTrue(mailbox.offerInbound(4, startWithPermit, permit));
        assertArrayEquals(abortWithoutPermit, mailbox.pollInbound(4));
        assertNull(mailbox.pollActionPermit(3));
        assertNull(mailbox.pollActionPermit(4));
        assertNull(mailbox.pollActionPermit(4));
        assertArrayEquals(startWithPermit, mailbox.pollInbound(4));
        assertEquals(permit, mailbox.pollActionPermit(4));
        assertNull(mailbox.pollActionPermit(4));
        assertFalse(mailbox.offerInbound(4, new byte[] {2, 0, 2}, "x".repeat(
                M3PlayerSessionMailbox.MAX_ACTION_PERMIT_BYTES + 1)));
        assertTrue(mailbox.failure(4).startsWith("invalid or oversized Rust player-action permit"));
        assertNull(mailbox.pollInbound(4));
    }

    @Test
    void bindsThePairedRustActionPermitToTheExactSupportedJavaDimension() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String permit = "RSFM|2|763|world|epoch|1|key|1|player|minecraft:overworld|1|70|2|up|1|start|1|minecraft:glass|minecraft:air|2000|30000";
        assertTrue(mailbox.open(4, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.offerInbound(4, new byte[] {2, 0, 1}, permit));
        assertArrayEquals(new byte[] {2, 0, 1}, mailbox.pollInbound(4));

        assertEquals(
                permit.replace("|minecraft:overworld|", "|minecraft:the_nether|"),
                mailbox.pollActionPermit(4, "minecraft:the_nether"));
        assertNull(mailbox.pollActionPermit(4, "minecraft:overworld"));
    }

    @Test
    void refusesToBindAnActionPermitToAModdedDimension() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String permit = "RSFM|2|763|world|epoch|1|key|1|player|minecraft:overworld|1|70|2|up|1|start|1|minecraft:glass|minecraft:air|2000|30000";
        assertTrue(mailbox.open(4, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.offerInbound(4, new byte[] {2, 0, 1}, permit));
        mailbox.pollInbound(4);

        assertThrows(IllegalStateException.class, () -> mailbox.pollActionPermit(4, "example:mod_dimension"));
        assertNull(mailbox.pollActionPermit(4));
    }

    @Test
    void abortConsumptionAcknowledgementCarriesExactGenerationAndTransactionIdentity() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String secondUuid = "223e4567-e89b-12d3-a456-426614174000";
        String idempotencyKey = "323e4567-e89b-12d3-a456-426614174000";
        assertTrue(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(2, secondUuid, "Player_2", "[]", "127.0.0.1"));

        assertNull(mailbox.pollActionAbortAcknowledgement());
        assertFalse(mailbox.acknowledgeActionAbortConsumed(3, 41, idempotencyKey));
        assertNull(mailbox.pollActionAbortAcknowledgement());
        assertTrue(mailbox.acknowledgeActionAbortConsumed(2, 41, idempotencyKey));
        assertEquals("2|41|" + idempotencyKey, mailbox.pollActionAbortAcknowledgement());
        assertNull(mailbox.pollActionAbortAcknowledgement());
    }

    @Test
    void refusesToOverwriteAnUnconsumedAbortAcknowledgement() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        assertTrue(mailbox.open(1, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        String firstKey = "323e4567-e89b-12d3-a456-426614174000";
        String secondKey = "423e4567-e89b-12d3-a456-426614174000";
        assertTrue(mailbox.acknowledgeActionAbortConsumed(1, 41, firstKey));
        assertFalse(mailbox.acknowledgeActionAbortConsumed(1, 42, secondKey));
        assertTrue(mailbox.failure(1).startsWith("M3 player-action ABORT acknowledgement was overwritten"));
    }

    @Test
    void confirmedSessionCloseClearsOnlyItsUnconsumedAbortAcknowledgement() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String secondUuid = "223e4567-e89b-12d3-a456-426614174000";
        String idempotencyKey = "323e4567-e89b-12d3-a456-426614174000";
        assertTrue(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(2, secondUuid, "Player_2", "[]", "127.0.0.1"));
        assertTrue(mailbox.acknowledgeActionAbortConsumed(1, 41, idempotencyKey));

        assertTrue(mailbox.requestClose(1));
        assertTrue(mailbox.finishClose(1, 0));
        assertNull(mailbox.pollActionAbortAcknowledgement());
        assertTrue(mailbox.acknowledgeActionAbortConsumed(2, 42, idempotencyKey));
        assertEquals("2|42|" + idempotencyKey, mailbox.pollActionAbortAcknowledgement());
    }

    @Test
    void inFlightAbortAcknowledgementSurvivesCloseRequestAndIsClearedAtCloseConfirmation() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String idempotencyKey = "323e4567-e89b-12d3-a456-426614174000";
        byte[] abortFrame = {2, 0, 1};
        String abortPermit = "RSFM|2|763|world|epoch|41|" + idempotencyKey
                + "|1|player|minecraft:overworld|1|70|2|up|1|abort|1|minecraft:glass|minecraft:air|2000|30000";
        assertTrue(mailbox.open(1, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.offerInbound(1, abortFrame, abortPermit));

        assertArrayEquals(abortFrame, mailbox.pollInbound(1));
        assertEquals(abortPermit, mailbox.pollActionPermit(1));
        assertTrue(mailbox.requestClose(1));
        assertTrue(mailbox.acknowledgeActionAbortConsumed(1, 41, idempotencyKey));
        assertEquals("1|41|" + idempotencyKey, mailbox.pollActionAbortAcknowledgement());

        assertTrue(mailbox.finishClose(1, 0));
        assertNull(mailbox.pollActionAbortAcknowledgement());
    }

    @Test
    void failsClosedAtFrameAndQueueCapacityBoundaries() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        assertTrue(mailbox.open(1, PLAYER_UUID, "Player", "[]", "127.0.0.1"));

        byte[] tooLarge = new byte[M3PlayerSessionMailbox.MAX_FRAME_BYTES + 1];
        assertFalse(mailbox.offerOutbound(1, tooLarge));
        assertEquals("invalid Java-to-Rust player-session frame", mailbox.failure(1));

        M3PlayerSessionMailbox queueMailbox = new M3PlayerSessionMailbox();
        assertTrue(queueMailbox.open(1, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        for (int index = 0; index < M3PlayerSessionMailbox.MAX_QUEUED_FRAMES; index++) {
            assertTrue(queueMailbox.offerInbound(1, new byte[] {2, 0, (byte) (index & 0xff)}));
        }
        assertEquals(M3PlayerSessionMailbox.MAX_QUEUED_FRAMES, queueMailbox.inboundFrames());
        assertFalse(queueMailbox.offerInbound(1, new byte[] {2, 0, 0}));
        assertTrue(queueMailbox.failure(1).startsWith("Rust-to-Java player-session queue capacity exceeded"));
        assertEquals(0, queueMailbox.inboundFrames());
        assertEquals(0, queueMailbox.inboundBytes());

        M3PlayerSessionMailbox startupBurstMailbox = new M3PlayerSessionMailbox();
        assertTrue(startupBurstMailbox.open(1, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        for (int index = 0; index < M3PlayerSessionMailbox.MAX_OUTBOUND_QUEUED_FRAMES; index++) {
            assertTrue(startupBurstMailbox.offerOutbound(1, new byte[] {1, 0}));
        }
        assertEquals(M3PlayerSessionMailbox.MAX_OUTBOUND_QUEUED_FRAMES, startupBurstMailbox.outboundFrames());
        assertFalse(startupBurstMailbox.offerOutbound(1, new byte[] {1, 0}));
        assertTrue(startupBurstMailbox.failure(1).startsWith("Java-to-Rust player-session queue capacity exceeded"));

        M3PlayerSessionMailbox byteBoundMailbox = new M3PlayerSessionMailbox();
        assertTrue(byteBoundMailbox.open(1, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(byteBoundMailbox.beginDurableOutboundGate(1, 1));
        byte[] maximumFrame = frameAtLimit();
        for (int index = 0; index < 8; index++) {
            assertTrue(byteBoundMailbox.offerOutbound(1, maximumFrame));
        }
        assertEquals(M3PlayerSessionMailbox.MAX_OUTBOUND_QUEUED_BYTES, byteBoundMailbox.outboundBytes());
        assertFalse(byteBoundMailbox.offerOutbound(1, maximumFrame));
        assertTrue(byteBoundMailbox.failure(1).startsWith("Java-to-Rust player-session queue capacity exceeded"));
    }

    @Test
    void aggregateInboundByteLimitCoversMultipleSessionsAndRemovalCounters() {
        assertThrows(IllegalArgumentException.class, () -> new M3PlayerSessionMailbox(0, 18));
        assertThrows(
                IllegalArgumentException.class,
                () -> new M3PlayerSessionMailbox(
                        M3PlayerSessionMailbox.MAX_TOTAL_INBOUND_QUEUED_BYTES + 1,
                        M3PlayerSessionMailbox.MAX_TOTAL_OUTBOUND_QUEUED_BYTES));

        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox(18, 18);
        String secondUuid = "223e4567-e89b-12d3-a456-426614174000";
        String thirdUuid = "323e4567-e89b-12d3-a456-426614174000";
        byte[] ordinaryFrame = {2, 0, 1};
        byte[] keepAlive = serverboundKeepAlive(0x0102030405060708L);

        assertTrue(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(2, secondUuid, "Player_2", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(3, thirdUuid, "Player_3", "[]", "127.0.0.1"));
        assertTrue(mailbox.offerInbound(1, ordinaryFrame));
        assertTrue(mailbox.offerInbound(2, ordinaryFrame));
        assertTrue(mailbox.offerInbound(3, keepAlive));
        assertEquals(ordinaryFrame.length * 2L + keepAlive.length, mailbox.inboundBytes());
        assertEquals(3, mailbox.inboundFrames());

        assertArrayEquals(keepAlive, mailbox.pollInboundKeepAlive(3));
        assertEquals(ordinaryFrame.length * 2L, mailbox.inboundBytes());
        assertEquals(2, mailbox.inboundFrames());

        // Every session stays far below its 8 MiB local cap while the shared budget reaches 18 bytes.
        for (int index = 0; index < 4; index++) {
            assertTrue(mailbox.offerInbound(3, ordinaryFrame));
        }
        assertEquals(18, mailbox.inboundBytes());
        assertEquals(6, mailbox.inboundFrames());
        assertFalse(mailbox.offerInbound(3, ordinaryFrame), "the aggregate cap must reject a cross-session overflow");
        assertTrue(mailbox.failure(3).startsWith("Rust-to-Java player-session queue capacity exceeded"));
        assertEquals(ordinaryFrame.length * 2L, mailbox.inboundBytes(), "failure clears only the overflowing session");
        assertEquals(2, mailbox.inboundFrames());

        assertTrue(mailbox.requestClose(2));
        assertEquals(ordinaryFrame.length, mailbox.inboundBytes(), "close removes the remaining session queue");
        assertEquals(1, mailbox.inboundFrames());
        assertTrue(mailbox.finishClose(2, 0));
        assertArrayEquals(ordinaryFrame, mailbox.pollInbound(1));
        assertEquals(0, mailbox.inboundBytes());
        assertEquals(0, mailbox.inboundFrames());
        assertTrue(mailbox.finishClose(1, 0));
        assertTrue(mailbox.finishClose(3, 0));
        assertEquals(0, mailbox.inboundBytes());
        assertEquals(0, mailbox.inboundFrames());
    }

    @Test
    void aggregateOutboundByteLimitCoversMultipleSessionsAndRemovalCounters() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox(18, 18);
        String secondUuid = "223e4567-e89b-12d3-a456-426614174000";
        String thirdUuid = "323e4567-e89b-12d3-a456-426614174000";
        byte[] ordinaryFrame = {2, 0, 1};
        byte[] keepAlive = clientboundKeepAlive(0x0102030405060708L);

        assertTrue(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(2, secondUuid, "Player_2", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(3, thirdUuid, "Player_3", "[]", "127.0.0.1"));
        assertTrue(mailbox.beginDurableOutboundGate(1, 50));
        assertTrue(mailbox.offerOutbound(1, ordinaryFrame));
        assertTrue(mailbox.offerOutbound(2, ordinaryFrame));
        assertTrue(mailbox.offerOutbound(3, keepAlive));
        assertEquals(ordinaryFrame.length * 2L + keepAlive.length, mailbox.outboundBytes());
        assertEquals(3, mailbox.outboundFrames());

        assertArrayEquals(keepAlive, mailbox.pollOutbound(3), "the exact KeepAlive is removed while world output is gated");
        assertEquals(ordinaryFrame.length * 2L, mailbox.outboundBytes());
        assertEquals(2, mailbox.outboundFrames());

        for (int index = 0; index < 4; index++) {
            assertTrue(mailbox.offerOutbound(2, ordinaryFrame));
        }
        assertEquals(18, mailbox.outboundBytes());
        assertEquals(6, mailbox.outboundFrames());
        assertFalse(mailbox.offerOutbound(2, ordinaryFrame), "the aggregate cap must reject a cross-session overflow");
        assertTrue(mailbox.failure(2).startsWith("Java-to-Rust player-session queue capacity exceeded"));
        assertEquals(ordinaryFrame.length, mailbox.outboundBytes(), "failure clears only the overflowing session");
        assertEquals(1, mailbox.outboundFrames());

        assertTrue(mailbox.offerOutbound(3, ordinaryFrame));
        assertEquals(ordinaryFrame.length * 2L, mailbox.outboundBytes());
        assertEquals(2, mailbox.outboundFrames());
        assertTrue(mailbox.requestClose(3));
        assertEquals(ordinaryFrame.length, mailbox.outboundBytes(), "close removes the sibling queue");
        assertEquals(1, mailbox.outboundFrames());
        assertNull(mailbox.pollOutbound(1), "the remaining owner packet stays gated before receipt");
        assertEquals(ordinaryFrame.length, mailbox.outboundBytes());
        assertEquals(1, mailbox.outboundFrames());

        assertTrue(mailbox.releaseDurableOutboundGate(1, 50));
        assertArrayEquals(ordinaryFrame, mailbox.pollOutbound(1));
        assertEquals(0, mailbox.outboundBytes());
        assertEquals(0, mailbox.outboundFrames());
        assertTrue(mailbox.finishClose(1, 0));
        assertTrue(mailbox.finishClose(2, 0));
        assertTrue(mailbox.finishClose(3, 0));
        assertEquals(0, mailbox.outboundBytes());
        assertEquals(0, mailbox.outboundFrames());
    }

    @Test
    void retainsLargeBoundedJoinBurstBeyondTheOldFrameLimit() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        assertTrue(mailbox.open(1, PLAYER_UUID, "Player", "[]", "127.0.0.1"));

        // Model a frame-count burst beyond the old limit while staying within
        // the production queue's fixed byte budget.
        byte[] packetFrame = frameOfSize(9 * 1024);
        for (int index = 0; index < 1500; index++) {
            assertTrue(mailbox.offerOutbound(1, packetFrame), "frame " + index);
        }

        assertEquals(1500, mailbox.outboundFrames());
        assertEquals(1500L * packetFrame.length, mailbox.outboundBytes());
        assertTrue(mailbox.outboundBytes() < M3PlayerSessionMailbox.MAX_OUTBOUND_QUEUED_BYTES);
        assertNull(mailbox.failure(1));
    }

    @Test
    void durableOutboundGateHoldsAndThenReleasesTheExactFifoSuffix() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        byte[] beforeGate = {2, 0, 1};
        byte[] firstGated = {2, 0, 2};
        byte[] secondGated = {2, 0, 3};
        byte[] afterReceipt = {2, 0, 4};

        assertTrue(mailbox.open(7, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.offerOutbound(7, beforeGate));
        assertTrue(mailbox.beginDurableOutboundGate(7, 41));
        assertTrue(mailbox.offerOutbound(7, firstGated));
        assertTrue(mailbox.offerOutbound(7, secondGated));

        assertArrayEquals(beforeGate, mailbox.pollOutbound(7));
        assertNull(mailbox.pollOutbound(7), "the first gated packet must stop the FIFO drain");
        assertEquals(2, mailbox.outboundFrames());
        assertEquals(firstGated.length + secondGated.length, mailbox.outboundBytes());

        assertTrue(mailbox.releaseDurableOutboundGate(7, 41));
        assertTrue(mailbox.releaseDurableOutboundGate(7, 41), "the exact receipt may be delivered idempotently");
        assertArrayEquals(firstGated, mailbox.pollOutbound(7));
        assertArrayEquals(secondGated, mailbox.pollOutbound(7));

        assertTrue(mailbox.offerOutbound(7, afterReceipt));
        assertArrayEquals(afterReceipt, mailbox.pollOutbound(7));
        assertNull(mailbox.pollOutbound(7));
        assertNull(mailbox.failure(7));
        assertEquals(0, mailbox.outboundFrames());
        assertEquals(0, mailbox.outboundBytes());
    }

    @Test
    void onlyACompletePlayKeepAliveCanOvertakeThePendingDurabilityGate() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        byte[] firstWorldUpdate = {2, 0, 1};
        byte[] keepAlive = clientboundKeepAlive(0x0102030405060708L);
        byte[] malformedKeepAlive = {2, 35, 0};
        byte[] secondWorldUpdate = {2, 0, 2};

        assertTrue(mailbox.open(13, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.beginDurableOutboundGate(13, 44));
        assertTrue(mailbox.offerOutbound(13, firstWorldUpdate));
        assertTrue(mailbox.offerOutbound(13, malformedKeepAlive));
        assertTrue(mailbox.offerOutbound(13, keepAlive));
        assertTrue(mailbox.offerOutbound(13, secondWorldUpdate));

        assertArrayEquals(keepAlive, mailbox.pollOutbound(13), "only KeepAlive may pass the pending receipt");
        assertNull(mailbox.pollOutbound(13), "world updates and malformed KeepAlive frames stay gated");
        assertEquals(3, mailbox.outboundFrames());

        assertTrue(mailbox.releaseDurableOutboundGate(13, 44));
        assertArrayEquals(firstWorldUpdate, mailbox.pollOutbound(13));
        assertArrayEquals(malformedKeepAlive, mailbox.pollOutbound(13));
        assertArrayEquals(secondWorldUpdate, mailbox.pollOutbound(13));
        assertNull(mailbox.pollOutbound(13));
        assertNull(mailbox.failure(13));
    }

    @Test
    void onlyACompletePlayKeepAliveReplyCanBePolledWhileTheDurabilityGateIsPending() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        byte[] firstPlayerUpdate = {2, 1, 0};
        byte[] malformedKeepAlive = {2, 18, 0};
        byte[] keepAliveReply = serverboundKeepAlive(0x0102030405060708L);
        byte[] secondPlayerUpdate = {2, 2, 0};

        assertTrue(mailbox.open(14, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.offerInbound(14, firstPlayerUpdate));
        assertTrue(mailbox.beginDurableOutboundGate(14, 45));
        assertTrue(mailbox.offerInbound(14, malformedKeepAlive));
        assertTrue(mailbox.offerInbound(14, keepAliveReply));
        assertTrue(mailbox.offerInbound(14, secondPlayerUpdate));

        assertArrayEquals(keepAliveReply, mailbox.pollInboundKeepAlive(14));
        assertNull(mailbox.pollInboundKeepAlive(14));
        assertArrayEquals(firstPlayerUpdate, mailbox.pollInbound(14));
        assertNull(mailbox.pollActionPermit(14));
        assertArrayEquals(malformedKeepAlive, mailbox.pollInbound(14));
        assertNull(mailbox.pollActionPermit(14));
        assertArrayEquals(secondPlayerUpdate, mailbox.pollInbound(14));
        assertNull(mailbox.failure(14));
        assertEquals(0, mailbox.inboundFrames());
        assertEquals(0, mailbox.inboundBytes());
    }

    @Test
    void deferredWorldTickCanPollKeepAliveWithoutAPlayerActionDurabilityGate() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        byte[] firstPlayerUpdate = {2, 1, 0};
        byte[] keepAliveReply = serverboundKeepAlive(0x0102030405060708L);
        byte[] secondPlayerUpdate = {2, 2, 0};

        assertTrue(mailbox.open(15, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.offerInbound(15, firstPlayerUpdate));
        assertTrue(mailbox.offerInbound(15, keepAliveReply));
        assertTrue(mailbox.offerInbound(15, secondPlayerUpdate));

        assertArrayEquals(keepAliveReply, mailbox.pollInboundKeepAlive(15));
        assertNull(mailbox.pollInboundKeepAlive(15));
        assertArrayEquals(firstPlayerUpdate, mailbox.pollInbound(15));
        assertNull(mailbox.pollActionPermit(15));
        assertArrayEquals(secondPlayerUpdate, mailbox.pollInbound(15));
        assertNull(mailbox.pollActionPermit(15));
        assertNull(mailbox.failure(15));
        assertEquals(0, mailbox.inboundFrames());
        assertEquals(0, mailbox.inboundBytes());
    }

    @Test
    void exactWorldReceiptReleasesHealthySessionsAfterOwnerMailboxFailure() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String secondUuid = "223e4567-e89b-12d3-a456-426614174000";
        byte[] ownerFrame = {2, 0, 1};
        byte[] siblingFrame = {2, 0, 2};

        assertTrue(mailbox.open(8, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(9, secondUuid, "Player_2", "[]", "127.0.0.1"));
        assertTrue(mailbox.beginDurableOutboundGate(8, 42));
        assertTrue(mailbox.offerOutbound(8, ownerFrame));
        assertTrue(mailbox.offerOutbound(9, siblingFrame));
        assertNull(mailbox.pollOutbound(9), "the sibling remains gated while the owner receipt is unresolved");

        assertFalse(mailbox.releaseDurableOutboundGate(8, 43));
        assertTrue(mailbox.failure(8).startsWith("durable world outbound gate release"));
        assertNull(mailbox.pollOutbound(8));
        assertNull(mailbox.pollOutbound(9), "a mismatched receipt must not release any session");
        assertEquals(1, mailbox.outboundFrames(), "only the failed owner's queue was discarded");
        assertEquals(siblingFrame.length, mailbox.outboundBytes());

        assertTrue(mailbox.releaseDurableOutboundGate(8, 42),
                "the exact world receipt remains authoritative after the owner's transport failed");
        assertNull(mailbox.pollOutbound(8), "the failed owner's queue remains discarded");
        assertArrayEquals(siblingFrame, mailbox.pollOutbound(9));
        assertEquals(0, mailbox.outboundFrames());
        assertEquals(0, mailbox.outboundBytes());
    }

    @Test
    void disconnectDropsQueuedPacketsButKeepsTheExactDurableReceiptGateUntilCommit() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        byte[] frame = {2, 0, 1};

        assertTrue(mailbox.open(12, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.beginDurableOutboundGate(12, 43));
        assertTrue(mailbox.offerOutbound(12, frame));
        assertNull(mailbox.pollOutbound(12), "the durable frame must remain held before receipt");

        assertTrue(mailbox.requestClose(12));
        assertFalse(mailbox.finishClose(12, 0), "the gate owner cannot retire before its world receipt");
        assertEquals(0, mailbox.outboundFrames(), "disconnect must discard queued packets");
        assertEquals(0, mailbox.outboundBytes());
        assertFalse(mailbox.offerOutbound(12, frame), "a disconnected session cannot accept new packets");
        assertNull(mailbox.pollOutbound(12));
        assertNull(mailbox.failure(12));

        assertTrue(mailbox.releaseDurableOutboundGate(12, 43), "the exact durable receipt remains valid");
        assertTrue(mailbox.releaseDurableOutboundGate(12, 43), "receipt delivery remains idempotent");
        assertNull(mailbox.pollOutbound(12), "a released receipt must not send packets to a closed client");
        assertNull(mailbox.failure(12));
        assertTrue(mailbox.finishClose(12, 0));
    }

    @Test
    void closeThatOvertakesAPersistedDurableIntentStillArmsItsWorldGate() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String secondUuid = "223e4567-e89b-12d3-a456-426614174000";
        byte[] siblingFrame = {2, 1, 2};

        assertTrue(mailbox.open(12, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(13, secondUuid, "Player_2", "[]", "127.0.0.1"));
        assertTrue(mailbox.requestClose(12));

        assertTrue(mailbox.beginDurableOutboundGate(12, 43), "the gate only holds output; a close cannot veto it");
        assertTrue(mailbox.offerOutbound(13, siblingFrame));
        assertNull(mailbox.pollOutbound(13), "sibling world output stays behind the exact receipt");
        assertFalse(mailbox.finishClose(12, 0), "the gate owner cannot retire before its world receipt");
        assertNull(mailbox.failure(12));

        assertTrue(mailbox.releaseDurableOutboundGate(12, 43));
        assertArrayEquals(siblingFrame, mailbox.pollOutbound(13));
        assertTrue(mailbox.finishClose(12, 0));

        mailbox.fail(13, "broken session");
        assertFalse(mailbox.beginDurableOutboundGate(13, 44), "a failed session still cannot own a gate");
    }

    @Test
    void terminalServerStopRetiresGateOwnerButKeepsWorldGateClosedForOtherSessions() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String secondUuid = "223e4567-e89b-12d3-a456-426614174000";
        byte[] ownerFrame = {2, 1, 1};
        byte[] siblingFrame = {2, 1, 2};

        assertTrue(mailbox.open(12, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(13, secondUuid, "Player_2", "[]", "127.0.0.1"));
        assertTrue(mailbox.beginDurableOutboundGate(12, 43));
        assertTrue(mailbox.offerOutbound(12, ownerFrame));
        assertTrue(mailbox.offerOutbound(13, siblingFrame));
        assertTrue(mailbox.requestClose(12));
        assertFalse(mailbox.finishClose(12, 0), "normal close must wait for the exact world receipt");

        assertTrue(mailbox.finishCloseAfterServerStop(12, 0));
        assertArrayEquals(new long[] {13}, mailbox.activeGenerations());
        assertNull(mailbox.pollOutbound(13), "terminal cleanup must not release sibling world output");
        mailbox.fail(12, "late playerdata worker failure");
        assertNull(mailbox.failure(13), "a late failure for a retired generation cannot fail its sibling");
        assertFalse(mailbox.releaseDurableOutboundGate(12, 44), "a late mismatched completion cannot reopen the gate");
        assertNull(mailbox.pollOutbound(13));
        assertEquals(0, mailbox.closedPlayerCount(12));
        assertFalse(mailbox.finishCloseAfterServerStop(12, 0), "a duplicate late stop cannot retire another generation");
        assertArrayEquals(new long[] {13}, mailbox.activeGenerations(), "retiring one generation cannot close its sibling");

        assertTrue(mailbox.open(14, "323e4567-e89b-12d3-a456-426614174000", "Player_3", "[]", "127.0.0.1"));
        assertArrayEquals(new long[] {13, 14}, mailbox.activeGenerations());
        assertTrue(mailbox.releaseDurableOutboundGate(12, 43), "only the exact late world receipt may release the gate");
        assertArrayEquals(siblingFrame, mailbox.pollOutbound(13));
        assertNull(mailbox.pollOutbound(12), "the retired owner must not be reopened by its late receipt");
        assertArrayEquals(new long[] {13, 14}, mailbox.activeGenerations());
    }

    @Test
    void durableOutboundGateSequenceAndReceiptAreWorldScopedAcrossSessions() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        byte[] frame = {2, 0, 1};

        assertTrue(mailbox.open(9, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.beginDurableOutboundGate(9, 900));
        assertTrue(mailbox.offerOutbound(9, frame));
        assertNull(mailbox.pollOutbound(9));
        assertTrue(mailbox.requestClose(9));
        assertFalse(mailbox.finishClose(9, 0), "the world gate owner remains until receipt release");
        assertTrue(mailbox.releaseDurableOutboundGate(9, 900));
        assertTrue(mailbox.finishClose(9, 0));

        assertTrue(mailbox.open(10, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertFalse(mailbox.beginDurableOutboundGate(10, 900), "a new player cannot reuse a world receipt sequence");
        assertTrue(mailbox.failure(10).startsWith("overlapping or stale durable world outbound gate"));
        assertTrue(mailbox.finishClose(10, 0));

        assertTrue(mailbox.open(11, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.beginDurableOutboundGate(11, 901));
        assertTrue(mailbox.offerOutbound(11, frame));
        assertEquals(1, mailbox.outboundFrames());
        assertNull(mailbox.pollOutbound(11));
        assertTrue(mailbox.releaseDurableOutboundGate(11, 901));
        assertArrayEquals(frame, mailbox.pollOutbound(11));
        assertNull(mailbox.failure(11));
    }

    @Test
    void durableOutboundGateUsesTheExistingQueueCapacity() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        byte[] frame = {1, 0};

        assertTrue(mailbox.open(11, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.beginDurableOutboundGate(11, 1));
        for (int index = 0; index < M3PlayerSessionMailbox.MAX_OUTBOUND_QUEUED_FRAMES; index++) {
            assertTrue(mailbox.offerOutbound(11, frame), "gated frame " + index);
        }
        assertEquals(M3PlayerSessionMailbox.MAX_OUTBOUND_QUEUED_FRAMES, mailbox.outboundFrames());
        assertFalse(mailbox.offerOutbound(11, frame));
        assertTrue(mailbox.failure(11).startsWith("Java-to-Rust player-session queue capacity exceeded"));
        assertEquals(0, mailbox.outboundFrames());
        assertEquals(0, mailbox.outboundBytes());
    }

    @Test
    void closeRequestRejectsFurtherTrafficUntilServerThreadFinishes() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        assertTrue(mailbox.open(2, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.offerInbound(2, new byte[] {2, 0, 1}));
        assertTrue(mailbox.requestClose(2));
        assertTrue(mailbox.closeRequested(2));
        assertFalse(mailbox.offerInbound(2, new byte[] {2, 0, 1}));
        assertFalse(mailbox.offerOutbound(2, new byte[] {2, 1, 2}));
        assertNull(mailbox.failure(2));
        assertNull(mailbox.pollInbound(2));
        mailbox.finishClose(2, 0);
        assertEquals(0, mailbox.activeGeneration());
        assertFalse(mailbox.closeRequested(2));
    }

    @Test
    void orderlyCloseDiscardsQueuedFramesButPreservesTheAlreadyDispatchingFramePermit() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        String permit = "RSFM|2|763|world|epoch|1|key|1|player|minecraft:overworld|1|70|2|up|1|start|1|minecraft:glass|minecraft:air|2000|30000";
        byte[] admittedFrame = {2, 0, 1};
        byte[] queuedFrame = {2, 0, 2};

        assertTrue(mailbox.open(9, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.offerInbound(9, admittedFrame, permit));
        assertTrue(mailbox.offerInbound(9, queuedFrame));
        assertArrayEquals(admittedFrame, mailbox.pollInbound(9));

        assertTrue(mailbox.requestClose(9));
        assertTrue(mailbox.closeRequested(9));
        assertEquals(0, mailbox.inboundFrames());
        assertNull(mailbox.pollInbound(9));
        assertEquals(permit, mailbox.pollActionPermit(9));
        assertNull(mailbox.pollActionPermit(9));
        assertNull(mailbox.failure(9));

        mailbox.finishClose(9, 0);
        assertEquals(0, mailbox.activeGeneration());
        assertNull(mailbox.pollActionPermit(9));
    }

    @Test
    void closeThatWinsTheConcurrentOutboundPublicationRaceIsNotAMailboxFailure() throws Exception {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        assertTrue(mailbox.open(3, PLAYER_UUID, "Player", "[]", "127.0.0.1"));

        CountDownLatch closeReady = new CountDownLatch(1);
        CountDownLatch publicationReady = new CountDownLatch(1);
        AtomicBoolean closeAccepted = new AtomicBoolean();
        AtomicBoolean framePublished = new AtomicBoolean(true);
        Thread closer = new Thread(() -> {
            try {
                closeReady.await(5, TimeUnit.SECONDS);
                closeAccepted.set(mailbox.requestClose(3));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                publicationReady.countDown();
            }
        }, "m3-session-close-race-test");
        Thread publisher = new Thread(() -> {
            // This is the server-thread frame already read from EmbeddedChannel; pause
            // before mailbox publication until the Rust owner commits the close request.
            closeReady.countDown();
            try {
                if (publicationReady.await(5, TimeUnit.SECONDS)) {
                    framePublished.set(mailbox.offerOutbound(3, new byte[] {2, 1, 2}));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "m3-session-outbound-race-test");
        closer.setDaemon(true);
        publisher.setDaemon(true);

        closer.start();
        publisher.start();
        closer.join(TimeUnit.SECONDS.toMillis(6));
        publisher.join(TimeUnit.SECONDS.toMillis(6));

        assertFalse(closer.isAlive());
        assertFalse(publisher.isAlive());
        assertTrue(closeAccepted.get());
        assertFalse(framePublished.get());
        assertTrue(mailbox.closeRequested(3));
        assertNull(mailbox.failure(3));
        mailbox.finishClose(3, 0);
        assertEquals(0, mailbox.activeGeneration());
    }

    @Test
    void reconnectUsesFreshGenerationAndRejectsTrafficFromTheClosedSession() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        byte[] firstSessionFrame = {2, 0, 1};

        assertTrue(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertTrue(mailbox.offerInbound(1, firstSessionFrame));
        assertTrue(mailbox.requestClose(1));
        mailbox.finishClose(1, 0);
        assertTrue(mailbox.closed(1));
        assertEquals(0, mailbox.closedPlayerCount(1));
        assertEquals(0, mailbox.activeGeneration());

        assertTrue(mailbox.open(2, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertEquals(2, mailbox.activeGeneration());
        assertNull(mailbox.failure(1));
        assertFalse(mailbox.offerInbound(1, new byte[] {2, 0, 2}));
        assertNull(mailbox.pollInbound(1));
        assertFalse(mailbox.requestClose(1));
        assertTrue(mailbox.offerInbound(2, new byte[] {2, 0, 3}));
        assertArrayEquals(new byte[] {2, 0, 3}, mailbox.pollInbound(2));
        assertEquals(0, mailbox.inboundBytes());
        assertEquals(Integer.MIN_VALUE, mailbox.closedPlayerCount(2));
    }

    @Test
    void reportsThePlayerCountCapturedAfterGenerationCleanup() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        assertTrue(mailbox.open(1, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertEquals(Integer.MIN_VALUE, mailbox.closedPlayerCount(1));

        mailbox.finishClose(1, 0);

        assertEquals(0, mailbox.closedPlayerCount(1));
        assertEquals(Integer.MIN_VALUE, mailbox.closedPlayerCount(2));
    }

    private static byte[] frameAtLimit() {
        int payloadLength = M3PlayerSessionMailbox.MAX_FRAME_BYTES - 3;
        byte[] frame = new byte[M3PlayerSessionMailbox.MAX_FRAME_BYTES];
        int offset = 0;
        do {
            int current = payloadLength & 0x7f;
            payloadLength >>>= 7;
            if (payloadLength != 0) {
                current |= 0x80;
            }
            frame[offset++] = (byte) current;
        } while (payloadLength != 0);
        if (offset != 3) {
            throw new AssertionError("maximum test frame did not use the expected three-byte length prefix");
        }
        frame[offset] = 0;
        return frame;
    }

    private static byte[] frameOfSize(int frameSize) {
        int payloadLength = frameSize - 2;
        byte[] frame = new byte[frameSize];
        frame[0] = (byte) ((payloadLength & 0x7f) | 0x80);
        frame[1] = (byte) (payloadLength >>> 7);
        frame[2] = 0;
        return frame;
    }

    private static byte[] clientboundKeepAlive(long payload) {
        byte[] frame = new byte[1 + 1 + Long.BYTES];
        frame[0] = (byte) (frame.length - 1);
        frame[1] = 35;
        for (int index = 0; index < Long.BYTES; index++) {
            frame[index + 2] = (byte) (payload >>> (56 - index * 8));
        }
        return frame;
    }

    private static byte[] serverboundKeepAlive(long payload) {
        byte[] frame = new byte[1 + 1 + Long.BYTES];
        frame[0] = (byte) (frame.length - 1);
        frame[1] = 18;
        for (int index = 0; index < Long.BYTES; index++) {
            frame[index + 2] = (byte) (payload >>> (56 - index * 8));
        }
        return frame;
    }

    private static byte[] blockUpdateFrame(int x, int y, int z, int stateId) {
        long packedPosition = ((long) x & 0x3ffffffL) << 38
                | ((long) z & 0x3ffffffL) << 12
                | (long) y & 0xfffL;
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        writeVarInt(payload, 10);
        for (int index = Long.BYTES - 1; index >= 0; index--) {
            payload.write((int) (packedPosition >>> (index * 8)) & 0xff);
        }
        writeVarInt(payload, stateId);

        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        writeVarInt(frame, payload.size());
        frame.writeBytes(payload.toByteArray());
        return frame.toByteArray();
    }

    private static void writeVarInt(ByteArrayOutputStream bytes, int value) {
        do {
            int current = value & 0x7f;
            value >>>= 7;
            if (value != 0) {
                current |= 0x80;
            }
            bytes.write(current);
        } while (value != 0);
    }
}

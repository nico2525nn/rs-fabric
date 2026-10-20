package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import org.junit.jupiter.api.Test;

final class M3PlayerSessionMailboxTest {
    private static final String PLAYER_UUID = "123e4567-e89b-12d3-a456-426614174000";

    @Test
    void onlyOneIncreasingGenerationCanBeOpenedAtATime() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();

        assertTrue(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertFalse(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertFalse(mailbox.open(2, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertEquals(1, mailbox.activeGeneration());
        mailbox.finishClose(1, 0);
        assertFalse(mailbox.open(1, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
        assertTrue(mailbox.open(2, PLAYER_UUID, "Player_1", "[]", "127.0.0.1"));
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
        byte[] maximumFrame = frameAtLimit();
        for (int index = 0; index < 8; index++) {
            assertTrue(byteBoundMailbox.offerOutbound(1, maximumFrame));
        }
        assertEquals(M3PlayerSessionMailbox.MAX_OUTBOUND_QUEUED_BYTES, byteBoundMailbox.outboundBytes());
        assertFalse(byteBoundMailbox.offerOutbound(1, maximumFrame));
        assertTrue(byteBoundMailbox.failure(1).startsWith("Java-to-Rust player-session queue capacity exceeded"));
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
    void closeRequestRejectsFurtherTrafficUntilServerThreadFinishes() {
        M3PlayerSessionMailbox mailbox = new M3PlayerSessionMailbox();
        assertTrue(mailbox.open(2, PLAYER_UUID, "Player", "[]", "127.0.0.1"));
        assertTrue(mailbox.offerInbound(2, new byte[] {2, 0, 1}));
        assertTrue(mailbox.requestClose(2));
        assertTrue(mailbox.closeRequested(2));
        assertFalse(mailbox.offerInbound(2, new byte[] {2, 0, 1}));
        assertNull(mailbox.pollInbound(2));
        mailbox.finishClose(2, 0);
        assertEquals(0, mailbox.activeGeneration());
        assertFalse(mailbox.closeRequested(2));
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
}

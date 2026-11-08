package dev.rsfabric.bridge;

import java.util.ArrayDeque;
import java.util.UUID;

/** Bounded, generation-scoped packet handoff between the Rust transport and Fabric's server thread. */
final class M3PlayerSessionMailbox {
    static final int MAX_FRAME_BYTES = 2 * 1024 * 1024;
    // World ticks can be paused for an exact durable region write. Keep ordinary client packets
    // bounded in memory while allowing the narrow KeepAlive path to run independently.
    static final int MAX_QUEUED_FRAMES = 4096;
    static final int MAX_QUEUED_BYTES = 8 * 1024 * 1024;
    // PlayerManager.onPlayerConnect can emit a large chunk bootstrap before the
    // Rust owner loop gets another chance to drain this generation-scoped queue.
    static final int MAX_OUTBOUND_QUEUED_FRAMES = 4096;
    static final int MAX_OUTBOUND_QUEUED_BYTES = 16 * 1024 * 1024;
    static final int MAX_PROFILE_PROPERTIES_JSON_CHARS = 1024 * 1024;
    static final int MAX_ACTION_PERMIT_BYTES = 2048;
    private static final boolean TRACE_OUTBOUND_BLOCK_UPDATES =
            Boolean.getBoolean("rsfabric.m3.traceOutboundBlockUpdates");

    private final ArrayDeque<InboundPacket> inbound = new ArrayDeque<>();
    private final ArrayDeque<OutboundPacket> outbound = new ArrayDeque<>();
    private InboundPacket dispatchingInbound;
    private long dispatchingInboundGeneration;
    private boolean dispatchingActionPermitPending;
    private long inboundBytes;
    private long outboundBytes;
    private long lastGeneration;
    private long pendingDurableOutboundSequence;
    private long releasedDurableOutboundSequence;
    private Descriptor active;
    private boolean closeRequested;
    private long closedGeneration;
    private int closedPlayerCount = Integer.MIN_VALUE;
    private long failureGeneration;
    private String failure;

    synchronized boolean open(
            long generation,
            String uuid,
            String username,
            String propertiesJson,
            String remoteAddress) {
        if (generation <= lastGeneration || active != null || closeRequested) {
            return false;
        }
        if (generation <= 0
                || uuid == null
                || username == null
                || propertiesJson == null
                || remoteAddress == null
                || propertiesJson.length() > MAX_PROFILE_PROPERTIES_JSON_CHARS
                || !username.matches("[A-Za-z0-9_]{1,16}")
                || !isIpLiteral(remoteAddress)) {
            return false;
        }
        final UUID parsedUuid;
        try {
            parsedUuid = UUID.fromString(uuid);
        } catch (IllegalArgumentException invalidUuid) {
            return false;
        }
        if (!parsedUuid.toString().equalsIgnoreCase(uuid)) {
            return false;
        }

        active = new Descriptor(generation, parsedUuid.toString(), username, propertiesJson, remoteAddress);
        lastGeneration = generation;
        closedGeneration = 0;
        closedPlayerCount = Integer.MIN_VALUE;
        failureGeneration = 0;
        failure = null;
        pendingDurableOutboundSequence = 0;
        releasedDurableOutboundSequence = 0;
        clearQueues();
        return true;
    }

    synchronized Descriptor descriptor(long generation) {
        return active != null && active.generation == generation ? active : null;
    }

    synchronized long activeGeneration() {
        return active == null ? 0 : active.generation;
    }

    synchronized boolean closed(long generation) {
        return generation > 0 && generation == closedGeneration;
    }

    synchronized int closedPlayerCount(long generation) {
        return generation > 0 && generation == closedGeneration
                ? closedPlayerCount
                : Integer.MIN_VALUE;
    }

    synchronized boolean offerInbound(long generation, byte[] frame, String actionPermit) {
        if (active == null || active.generation != generation || closeRequested || failure != null) {
            return false;
        }
        if (!validFrame(frame)) {
            fail("invalid inbound Minecraft frame");
            return false;
        }
        if (actionPermit != null
                && (actionPermit.isEmpty()
                        || actionPermit.length() > MAX_ACTION_PERMIT_BYTES
                        || !actionPermit.chars().allMatch(character -> character >= 0x20 && character <= 0x7e))) {
            fail("invalid or oversized Rust player-action permit");
            return false;
        }
        if (!hasCapacity(inbound, inboundBytes, frame.length, MAX_QUEUED_FRAMES, MAX_QUEUED_BYTES)) {
            fail("Rust-to-Java player-session queue capacity exceeded queued_frames=" + inbound.size()
                    + " queued_bytes=" + inboundBytes + " incoming_frame_bytes=" + frame.length);
            return false;
        }
        byte[] copy = frame.clone();
        inbound.addLast(new InboundPacket(copy, actionPermit));
        inboundBytes += copy.length;
        return true;
    }

    synchronized boolean offerInbound(long generation, byte[] frame) {
        return offerInbound(generation, frame, null);
    }

    synchronized byte[] pollInbound(long generation) {
        if (active == null || active.generation != generation || closeRequested || failure != null) {
            return null;
        }
        InboundPacket packet = inbound.pollFirst();
        dispatchingInbound = packet;
        dispatchingInboundGeneration = packet == null ? 0 : generation;
        dispatchingActionPermitPending = packet != null;
        if (packet == null) {
            return null;
        }
        inboundBytes -= packet.frame.length;
        return packet.frame;
    }

    /** Removes only one exact KeepAlive reply while the authoritative world tick is deferred. */
    synchronized byte[] pollInboundKeepAlive(long generation) {
        if (active == null
                || active.generation != generation
                || closeRequested
                || failure != null) {
            return null;
        }
        for (var iterator = inbound.iterator(); iterator.hasNext(); ) {
            InboundPacket packet = iterator.next();
            if (packet.actionPermit == null && isServerboundPlayKeepAlive(packet.frame)) {
                iterator.remove();
                inboundBytes -= packet.frame.length;
                return packet.frame;
            }
        }
        return null;
    }

    /** Consumes the permit association for the exact in-flight frame, including during an orderly close. */
    synchronized String pollActionPermit(long generation) {
        if (active == null
                || active.generation != generation
                || failure != null
                || dispatchingInboundGeneration != generation
                || !dispatchingActionPermitPending) {
            return null;
        }
        dispatchingActionPermitPending = false;
        String permit = dispatchingInbound.actionPermit;
        dispatchingInbound = null;
        dispatchingInboundGeneration = 0;
        return permit;
    }

    synchronized boolean offerOutbound(long generation, byte[] frame) {
        if (active == null || active.generation != generation || closeRequested || failure != null) {
            return false;
        }
        if (!validFrame(frame)) {
            fail("invalid Java-to-Rust player-session frame");
            return false;
        }
        if (!hasCapacity(
                outbound,
                outboundBytes,
                frame.length,
                MAX_OUTBOUND_QUEUED_FRAMES,
                MAX_OUTBOUND_QUEUED_BYTES)) {
            fail("Java-to-Rust player-session queue capacity exceeded queued_frames=" + outbound.size()
                    + " queued_bytes=" + outboundBytes + " incoming_frame_bytes=" + frame.length);
            return false;
        }
        byte[] copy = frame.clone();
        boolean keepAliveControl = pendingDurableOutboundSequence != 0 && isClientboundPlayKeepAlive(copy);
        OutboundPacket packet = new OutboundPacket(copy, pendingDurableOutboundSequence, keepAliveControl);
        outbound.addLast(packet);
        outboundBytes += copy.length;
        traceBlockUpdate("mailbox-enqueued", generation, packet);
        return true;
    }

    /** Holds packets produced by one durable world transaction behind its exact receipt. */
    synchronized boolean beginDurableOutboundGate(long generation, long tickSequence) {
        if (active == null || active.generation != generation || closeRequested || failure != null) {
            return false;
        }
        if (tickSequence <= 0) {
            fail("invalid durable player-action outbound gate sequence");
            return false;
        }
        if (pendingDurableOutboundSequence == tickSequence) {
            return true;
        }
        if (pendingDurableOutboundSequence != 0 || tickSequence <= releasedDurableOutboundSequence) {
            fail("overlapping or stale durable player-action outbound gate sequence");
            return false;
        }
        pendingDurableOutboundSequence = tickSequence;
        return true;
    }

    /** Releases only frames tagged by the exact durable tick receipt. */
    synchronized boolean releaseDurableOutboundGate(long generation, long tickSequence) {
        if (active == null || active.generation != generation || failure != null) {
            return false;
        }
        if (tickSequence <= 0) {
            fail("invalid durable player-action outbound gate release sequence");
            return false;
        }
        if (pendingDurableOutboundSequence == 0 && releasedDurableOutboundSequence == tickSequence) {
            return true;
        }
        if (pendingDurableOutboundSequence != tickSequence) {
            fail("durable player-action outbound gate release does not match its pending tick");
            return false;
        }
        releasedDurableOutboundSequence = tickSequence;
        pendingDurableOutboundSequence = 0;
        return true;
    }

    synchronized byte[] pollOutbound(long generation) {
        if (active == null || active.generation != generation || failure != null) {
            return null;
        }
        OutboundPacket packet = outbound.peekFirst();
        if (packet == null) {
            return null;
        }
        if (packet.durableTickSequence > releasedDurableOutboundSequence) {
            // KeepAlive is the only packet allowed to overtake a durable world update. Without
            // this bounded control-plane exception, the Rust transport cannot answer the server's
            // ping while the action's exact world receipt is still being forced to disk.
            if (pendingDurableOutboundSequence == 0) {
                return null;
            }
            for (var iterator = outbound.iterator(); iterator.hasNext(); ) {
                OutboundPacket queued = iterator.next();
                if (queued.durableTickSequence > releasedDurableOutboundSequence && queued.keepAliveControl) {
                    iterator.remove();
                    outboundBytes -= queued.frame.length;
                    return queued.frame;
                }
            }
            return null;
        }
        outbound.removeFirst();
        outboundBytes -= packet.frame.length;
        traceBlockUpdate("mailbox-dequeued", generation, packet);
        return packet.frame;
    }

    static BlockUpdate decodeBlockUpdate(byte[] frame) {
        if (frame == null || frame.length < 11) {
            return null;
        }
        int[] frameLength = readVarInt(frame, 0);
        if (frameLength == null || frameLength[0] != frame.length - frameLength[1]) {
            return null;
        }
        int[] packetId = readVarInt(frame, frameLength[1]);
        if (packetId == null || packetId[0] != 10 || frame.length - packetId[1] < Long.BYTES + 1) {
            return null;
        }
        long packedPosition = 0;
        for (int index = 0; index < Long.BYTES; index++) {
            packedPosition = (packedPosition << 8) | (frame[packetId[1] + index] & 0xffL);
        }
        int[] stateId = readVarInt(frame, packetId[1] + Long.BYTES);
        if (stateId == null || stateId[1] != frame.length) {
            return null;
        }
        return new BlockUpdate(
                (int) (packedPosition >> 38),
                (int) (packedPosition << 52 >> 52),
                (int) (packedPosition << 26 >> 38),
                stateId[0]);
    }

    private void traceBlockUpdate(String stage, long generation, OutboundPacket packet) {
        if (!TRACE_OUTBOUND_BLOCK_UPDATES) {
            return;
        }
        BlockUpdate update = decodeBlockUpdate(packet.frame);
        if (update == null) {
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_OUTBOUND_BLOCK_UPDATE_TRACE stage=%s generation=%d durable_tick_sequence=%d "
                        + "released_tick_sequence=%d pending_tick_sequence=%d position=%d,%d,%d state_id=%d "
                        + "frame_bytes=%d queue_frames=%d queue_bytes=%d monotonic_ns=%d%n",
                stage,
                generation,
                packet.durableTickSequence,
                releasedDurableOutboundSequence,
                pendingDurableOutboundSequence,
                update.x(),
                update.y(),
                update.z(),
                update.stateId(),
                packet.frame.length,
                outbound.size(),
                outboundBytes,
                System.nanoTime());
    }

    synchronized boolean requestClose(long generation) {
        if (active == null || active.generation != generation) {
            return generation == closedGeneration;
        }
        closeRequested = true;
        // Drop queued network traffic for the disconnected client, but keep an active durable receipt
        // gate until the server-thread commit either releases that exact tick or fails closed.
        clearQueuedTraffic(true);
        return true;
    }

    synchronized boolean closeRequested(long generation) {
        return active != null && active.generation == generation && closeRequested;
    }

    synchronized void finishClose(long generation, int playerCount) {
        if (active != null && active.generation == generation) {
            closedGeneration = generation;
            closedPlayerCount = playerCount;
            active = null;
            closeRequested = false;
            clearQueues();
        }
    }

    synchronized void fail(long generation, String message) {
        if (active == null || active.generation != generation || failure != null) {
            return;
        }
        fail(message);
    }

    synchronized String failure(long generation) {
        return failureGeneration == generation ? failure : null;
    }

    synchronized long inboundBytes() {
        return inboundBytes;
    }

    synchronized long outboundBytes() {
        return outboundBytes;
    }

    synchronized int inboundFrames() {
        return inbound.size();
    }

    synchronized int outboundFrames() {
        return outbound.size();
    }

    private boolean hasCapacity(
            ArrayDeque<?> queue,
            long queuedBytes,
            int frameBytes,
            int maxFrames,
            int maxBytes) {
        return frameBytes <= MAX_FRAME_BYTES
                && queue.size() < maxFrames
                && queuedBytes <= maxBytes - frameBytes;
    }

    private static boolean validFrame(byte[] frame) {
        if (frame == null || frame.length < 2 || frame.length > MAX_FRAME_BYTES) {
            return false;
        }
        int[] length = readVarInt(frame, 0);
        if (length == null || length[0] < 1 || length[1] + length[0] != frame.length) {
            return false;
        }
        int[] packetId = readVarInt(frame, length[1]);
        return packetId != null && packetId[0] >= 0 && packetId[1] <= frame.length;
    }

    /**
     * The Rust M3 player transport deliberately carries uncompressed protocol-763 play frames.
     * Keep the bypass classifier exact: one complete clientbound Play KeepAlive packet (id 35,
     * followed by its eight-byte payload) and no other packet may pass a pending durability gate.
     */
    private static boolean isClientboundPlayKeepAlive(byte[] frame) {
        int[] length = readVarInt(frame, 0);
        if (length == null || length[0] != frame.length - length[1]) {
            return false;
        }
        int[] packetId = readVarInt(frame, length[1]);
        return packetId != null
                && packetId[0] == 35
                && frame.length - packetId[1] == Long.BYTES;
    }

    /** Protocol-763 serverbound Play KeepAlive has the exact id 18 and one eight-byte value. */
    private static boolean isServerboundPlayKeepAlive(byte[] frame) {
        int[] length = readVarInt(frame, 0);
        if (length == null || length[0] != frame.length - length[1]) {
            return false;
        }
        int[] packetId = readVarInt(frame, length[1]);
        return packetId != null
                && packetId[0] == 18
                && frame.length - packetId[1] == Long.BYTES;
    }

    /** Returns value and next offset for one canonical, nonnegative protocol VarInt. */
    private static int[] readVarInt(byte[] bytes, int offset) {
        int value = 0;
        for (int index = 0; index < 5; index++) {
            int position = offset + index;
            if (position >= bytes.length) {
                return null;
            }
            int current = bytes[position] & 0xff;
            int payload = current & 0x7f;
            if (index == 4 && payload > 0x07) {
                return null;
            }
            value |= payload << (index * 7);
            if ((current & 0x80) == 0) {
                if (index > 0 && payload == 0) {
                    return null;
                }
                return new int[] {value, position + 1};
            }
        }
        return null;
    }

    private static boolean isIpLiteral(String value) {
        if (value.length() > 45 || value.isEmpty()) {
            return false;
        }
        boolean hasColon = false;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == ':') {
                hasColon = true;
            } else if (character != '.'
                    && !(character >= '0' && character <= '9')
                    && !(character >= 'a' && character <= 'f')
                    && !(character >= 'A' && character <= 'F')) {
                return false;
            }
        }
        if (hasColon) {
            return true;
        }
        String[] octets = value.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        for (String octet : octets) {
            if (octet.isEmpty() || octet.length() > 3) {
                return false;
            }
            try {
                if (Integer.parseInt(octet) > 255) {
                    return false;
                }
            } catch (NumberFormatException invalidOctet) {
                return false;
            }
        }
        return true;
    }

    private void clearQueues() {
        clearQueuedTraffic();
        clearDispatchingInbound();
    }

    private void clearQueuedTraffic() {
        clearQueuedTraffic(false);
    }

    private void clearQueuedTraffic(boolean preservePendingDurableOutboundSequence) {
        inbound.clear();
        outbound.clear();
        inboundBytes = 0;
        outboundBytes = 0;
        if (!preservePendingDurableOutboundSequence) {
            pendingDurableOutboundSequence = 0;
        }
    }

    private void clearDispatchingInbound() {
        dispatchingInbound = null;
        dispatchingInboundGeneration = 0;
        dispatchingActionPermitPending = false;
    }

    private void fail(String message) {
        failureGeneration = active.generation;
        failure = message == null || message.isBlank() ? "player-session bridge failed" : message;
        clearQueues();
    }

    static final class Descriptor {
        final long generation;
        final String uuid;
        final String username;
        final String propertiesJson;
        final String remoteAddress;

        Descriptor(long generation, String uuid, String username, String propertiesJson, String remoteAddress) {
            this.generation = generation;
            this.uuid = uuid;
            this.username = username;
            this.propertiesJson = propertiesJson;
            this.remoteAddress = remoteAddress;
        }
    }

    private record InboundPacket(byte[] frame, String actionPermit) {}

    private record OutboundPacket(byte[] frame, long durableTickSequence, boolean keepAliveControl) {}

    record BlockUpdate(int x, int y, int z, int stateId) {}
}

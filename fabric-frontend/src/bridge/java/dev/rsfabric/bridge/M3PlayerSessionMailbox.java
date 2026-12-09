package dev.rsfabric.bridge;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    static final int MAX_ACTIVE_SESSIONS = 16;
    static final int MAX_TRACKED_SESSIONS = 32;
    static final long MAX_TOTAL_INBOUND_QUEUED_BYTES = 64L * 1024 * 1024;
    static final long MAX_TOTAL_OUTBOUND_QUEUED_BYTES = 128L * 1024 * 1024;
    private static final boolean TRACE_OUTBOUND_BLOCK_UPDATES =
            Boolean.getBoolean("rsfabric.m3.traceOutboundBlockUpdates");

    private final Map<Long, Session> active = new LinkedHashMap<>();
    private final Map<Long, ClosedSession> closed = new LinkedHashMap<>();
    private long totalInboundBytes;
    private long totalOutboundBytes;
    private int totalInboundFrames;
    private int totalOutboundFrames;
    private long lastGeneration;
    private long pendingDurableOutboundSequence;
    private long pendingDurableOutboundGeneration;
    private long releasedDurableOutboundSequence;
    private long releasedDurableOutboundGeneration;
    private AbortAcknowledgement consumedActionAbort;
    private final long maxTotalInboundQueuedBytes;
    private final long maxTotalOutboundQueuedBytes;

    M3PlayerSessionMailbox() {
        this(MAX_TOTAL_INBOUND_QUEUED_BYTES, MAX_TOTAL_OUTBOUND_QUEUED_BYTES);
    }

    /** Uses lower aggregate budgets in unit tests without weakening the production defaults. */
    M3PlayerSessionMailbox(long maxTotalInboundQueuedBytes, long maxTotalOutboundQueuedBytes) {
        if (maxTotalInboundQueuedBytes <= 0
                || maxTotalInboundQueuedBytes > MAX_TOTAL_INBOUND_QUEUED_BYTES
                || maxTotalOutboundQueuedBytes <= 0
                || maxTotalOutboundQueuedBytes > MAX_TOTAL_OUTBOUND_QUEUED_BYTES) {
            throw new IllegalArgumentException("M3 player-session aggregate queue limits must be within production bounds");
        }
        this.maxTotalInboundQueuedBytes = maxTotalInboundQueuedBytes;
        this.maxTotalOutboundQueuedBytes = maxTotalOutboundQueuedBytes;
    }

    synchronized boolean open(
            long generation,
            String uuid,
            String username,
            String propertiesJson,
            String remoteAddress) {
        if (generation <= lastGeneration
                || active.containsKey(generation)
                || active.size() >= MAX_ACTIVE_SESSIONS
                || active.size() + closed.size() >= MAX_TRACKED_SESSIONS) {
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
        String canonicalUuid = parsedUuid.toString();
        if (active.values().stream().anyMatch(session -> session.descriptor.uuid.equals(canonicalUuid))) {
            return false;
        }

        Descriptor descriptor = new Descriptor(generation, canonicalUuid, username, propertiesJson, remoteAddress);
        active.put(generation, new Session(descriptor));
        lastGeneration = generation;
        return true;
    }

    synchronized Descriptor descriptor(long generation) {
        Session session = active.get(generation);
        return session == null ? null : session.descriptor;
    }

    synchronized long activeGeneration() {
        return active.isEmpty() ? 0 : active.keySet().iterator().next();
    }

    synchronized long[] activeGenerations() {
        return active.keySet().stream().mapToLong(Long::longValue).toArray();
    }

    synchronized boolean closed(long generation) {
        return generation > 0 && closed.containsKey(generation);
    }

    synchronized int closedPlayerCount(long generation) {
        if (generation <= 0) {
            return Integer.MIN_VALUE;
        }
        ClosedSession result = closed.remove(generation);
        return result == null ? Integer.MIN_VALUE : result.playerCount();
    }

    synchronized boolean offerInbound(long generation, byte[] frame, String actionPermit) {
        Session session = active.get(generation);
        if (session == null || session.closeRequested || session.failure != null) {
            return false;
        }
        if (!validFrame(frame)) {
            fail(session, "invalid inbound Minecraft frame");
            return false;
        }
        if (actionPermit != null
                && (actionPermit.isEmpty()
                        || actionPermit.length() > MAX_ACTION_PERMIT_BYTES
                        || !actionPermit.chars().allMatch(character -> character >= 0x20 && character <= 0x7e))) {
            fail(session, "invalid or oversized Rust player-action permit");
            return false;
        }
        if (!hasCapacity(
                session.inbound,
                session.inboundBytes,
                totalInboundFrames,
                totalInboundBytes,
                frame.length,
                MAX_QUEUED_FRAMES,
                MAX_QUEUED_BYTES,
                MAX_ACTIVE_SESSIONS * MAX_QUEUED_FRAMES,
                maxTotalInboundQueuedBytes)) {
            fail(session, "Rust-to-Java player-session queue capacity exceeded queued_frames=" + session.inbound.size()
                    + " queued_bytes=" + session.inboundBytes + " incoming_frame_bytes=" + frame.length);
            return false;
        }
        byte[] copy = frame.clone();
        session.inbound.addLast(new InboundPacket(copy, actionPermit));
        session.inboundBytes += copy.length;
        totalInboundBytes += copy.length;
        totalInboundFrames++;
        return true;
    }

    synchronized boolean offerInbound(long generation, byte[] frame) {
        return offerInbound(generation, frame, null);
    }

    synchronized byte[] pollInbound(long generation) {
        Session session = active.get(generation);
        if (session == null || session.closeRequested || session.failure != null) {
            return null;
        }
        InboundPacket packet = session.inbound.pollFirst();
        session.dispatchingInbound = packet;
        session.dispatchingActionPermitPending = packet != null;
        if (packet == null) {
            return null;
        }
        session.inboundBytes -= packet.frame.length;
        totalInboundBytes -= packet.frame.length;
        totalInboundFrames--;
        return packet.frame;
    }

    /** Removes only one exact KeepAlive reply while the authoritative world tick is deferred. */
    synchronized byte[] pollInboundKeepAlive(long generation) {
        Session session = active.get(generation);
        if (session == null || session.closeRequested || session.failure != null) {
            return null;
        }
        for (var iterator = session.inbound.iterator(); iterator.hasNext(); ) {
            InboundPacket packet = iterator.next();
            if (packet.actionPermit == null && isServerboundPlayKeepAlive(packet.frame)) {
                iterator.remove();
                session.inboundBytes -= packet.frame.length;
                totalInboundBytes -= packet.frame.length;
                totalInboundFrames--;
                return packet.frame;
            }
        }
        return null;
    }

    /** Consumes the permit association for the exact in-flight frame, including during an orderly close. */
    synchronized String pollActionPermit(long generation) {
        Session session = active.get(generation);
        if (session == null
                || session.failure != null
                || !session.dispatchingActionPermitPending) {
            return null;
        }
        session.dispatchingActionPermitPending = false;
        String permit = session.dispatchingInbound.actionPermit;
        session.dispatchingInbound = null;
        return permit;
    }

    /** Binds the action sidecar to the exact vanilla dimension of the Java player handler. */
    synchronized String pollActionPermit(long generation, String dimension) {
        String permit = pollActionPermit(generation);
        if (permit == null) {
            return null;
        }
        if (!isSupportedActionDimension(dimension)) {
            throw new IllegalStateException("M3 player action reached an unsupported dimension: " + dimension);
        }
        String[] fields = permit.split("\\|", -1);
        if (fields.length < 21
                || !"RSFM".equals(fields[0])
                || !("2".equals(fields[1]) || "3".equals(fields[1]) || "4".equals(fields[1]))
                || !"763".equals(fields[2])) {
            throw new IllegalStateException("M3 player-action sidecar has an unsupported dimension-binding envelope");
        }
        fields[9] = dimension;
        return String.join("|", fields);
    }

    private static boolean isSupportedActionDimension(String dimension) {
        return "minecraft:overworld".equals(dimension)
                || "minecraft:the_nether".equals(dimension)
                || "minecraft:the_end".equals(dimension);
    }

    /** Records a transaction-matched ABORT after Java has consumed it in the player handler. */
    synchronized boolean acknowledgeActionAbortConsumed(
            long generation, long operationSequence, String idempotencyKey) {
        Session session = active.get(generation);
        // requestClose may race the tail of a packet already dispatched on the server thread.
        // Preserve that exact consumed-ABORT acknowledgement until finishClose records the exact
        // generation as closed; finishClose clears it and Rust retires the pending barrier only
        // after observing that close confirmation.
        if (session == null || session.failure != null) {
            return false;
        }
        if (generation <= 0 || operationSequence <= 0 || idempotencyKey == null) {
            fail(session, "invalid Java-consumed M3 player-action ABORT acknowledgement");
            return false;
        }
        try {
            UUID parsed = UUID.fromString(idempotencyKey);
            if (!parsed.toString().equals(idempotencyKey)) {
                fail(session, "noncanonical Java-consumed M3 player-action ABORT idempotency key");
                return false;
            }
        } catch (IllegalArgumentException invalidIdempotencyKey) {
            fail(session, "invalid Java-consumed M3 player-action ABORT idempotency key");
            return false;
        }
        if (consumedActionAbort != null) {
            fail(session, "M3 player-action ABORT acknowledgement was overwritten before Rust consumed it");
            return false;
        }
        consumedActionAbort = new AbortAcknowledgement(generation, operationSequence, idempotencyKey);
        return true;
    }

    /** Returns and clears the one serialized Java-consumed ABORT acknowledgement. */
    synchronized String pollActionAbortAcknowledgement() {
        if (consumedActionAbort == null) {
            return null;
        }
        AbortAcknowledgement acknowledgement = consumedActionAbort;
        consumedActionAbort = null;
        return acknowledgement.generation + "|" + acknowledgement.operationSequence + "|"
                + acknowledgement.idempotencyKey;
    }

    synchronized boolean offerOutbound(long generation, byte[] frame) {
        Session session = active.get(generation);
        if (session == null || session.closeRequested || session.failure != null) {
            return false;
        }
        if (!validFrame(frame)) {
            fail(session, "invalid Java-to-Rust player-session frame");
            return false;
        }
        if (!hasCapacity(
                session.outbound,
                session.outboundBytes,
                totalOutboundFrames,
                totalOutboundBytes,
                frame.length,
                MAX_OUTBOUND_QUEUED_FRAMES,
                MAX_OUTBOUND_QUEUED_BYTES,
                MAX_ACTIVE_SESSIONS * MAX_OUTBOUND_QUEUED_FRAMES,
                maxTotalOutboundQueuedBytes)) {
            fail(session, "Java-to-Rust player-session queue capacity exceeded queued_frames=" + session.outbound.size()
                    + " queued_bytes=" + session.outboundBytes + " incoming_frame_bytes=" + frame.length
                    + " packet_id_counts=" + outboundPacketIdCounts(session.outbound));
            return false;
        }
        byte[] copy = frame.clone();
        boolean keepAliveControl = pendingDurableOutboundSequence != 0 && isClientboundPlayKeepAlive(copy);
        OutboundPacket packet = new OutboundPacket(copy, pendingDurableOutboundSequence, keepAliveControl);
        session.outbound.addLast(packet);
        session.outboundBytes += copy.length;
        totalOutboundBytes += copy.length;
        totalOutboundFrames++;
        traceBlockUpdate("mailbox-enqueued", generation, session, packet);
        return true;
    }

    private static Map<Integer, Integer> outboundPacketIdCounts(ArrayDeque<OutboundPacket> packets) {
        Map<Integer, Integer> counts = new java.util.TreeMap<>();
        for (OutboundPacket packet : packets) {
            int[] frameLength = readVarInt(packet.frame, 0);
            int[] packetId = frameLength == null ? null : readVarInt(packet.frame, frameLength[1]);
            int id = packetId == null ? -1 : packetId[0];
            counts.merge(id, 1, Integer::sum);
        }
        return counts;
    }

    /**
     * Holds world output from every player session behind one exact durable world receipt. A client
     * close that overtakes the persisted intent still arms the gate, so finishClose defers.
     */
    synchronized boolean beginDurableOutboundGate(long generation, long tickSequence) {
        Session session = active.get(generation);
        if (session == null || session.failure != null) {
            return false;
        }
        if (tickSequence <= 0) {
            fail(session, "invalid durable world outbound gate sequence");
            return false;
        }
        if (pendingDurableOutboundSequence == tickSequence) {
            if (pendingDurableOutboundGeneration == generation) {
                return true;
            }
            fail(session, "durable world outbound gate sequence was reused by a different player session");
            return false;
        }
        if (pendingDurableOutboundSequence != 0 || tickSequence <= releasedDurableOutboundSequence) {
            fail(session, "overlapping or stale durable world outbound gate sequence");
            return false;
        }
        pendingDurableOutboundSequence = tickSequence;
        pendingDurableOutboundGeneration = generation;
        return true;
    }

    /** Releases only frames tagged by the exact durable tick receipt. */
    synchronized boolean releaseDurableOutboundGate(long generation, long tickSequence) {
        Session session = active.get(generation);
        if (tickSequence <= 0) {
            if (session != null) {
                fail(session, "invalid durable world outbound gate release sequence");
            }
            return false;
        }
        if (pendingDurableOutboundSequence == 0
                && releasedDurableOutboundSequence == tickSequence
                && releasedDurableOutboundGeneration == generation) {
            return true;
        }
        if (pendingDurableOutboundSequence != tickSequence || pendingDurableOutboundGeneration != generation) {
            if (session != null) {
                fail(session, "durable world outbound gate release does not match its pending owner and tick");
            }
            return false;
        }
        // A durable world receipt belongs to the world transaction, not to the health of the
        // originating network mailbox. A failed/closing owner may have had its own queue dropped,
        // while the same world update is still queued for healthy sessions. The exact owner+tick
        // receipt must release those sessions so one player's transport failure cannot freeze the
        // shared world indefinitely.
        releasedDurableOutboundSequence = tickSequence;
        releasedDurableOutboundGeneration = generation;
        pendingDurableOutboundSequence = 0;
        pendingDurableOutboundGeneration = 0;
        return true;
    }

    synchronized byte[] pollOutbound(long generation) {
        Session session = active.get(generation);
        if (session == null || session.failure != null) {
            return null;
        }
        OutboundPacket packet = session.outbound.peekFirst();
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
            for (var iterator = session.outbound.iterator(); iterator.hasNext(); ) {
                OutboundPacket queued = iterator.next();
                if (queued.durableTickSequence > releasedDurableOutboundSequence && queued.keepAliveControl) {
                    iterator.remove();
                    session.outboundBytes -= queued.frame.length;
                    totalOutboundBytes -= queued.frame.length;
                    totalOutboundFrames--;
                    return queued.frame;
                }
            }
            return null;
        }
        session.outbound.removeFirst();
        session.outboundBytes -= packet.frame.length;
        totalOutboundBytes -= packet.frame.length;
        totalOutboundFrames--;
        traceBlockUpdate("mailbox-dequeued", generation, session, packet);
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

    private void traceBlockUpdate(String stage, long generation, Session session, OutboundPacket packet) {
        if (!TRACE_OUTBOUND_BLOCK_UPDATES) {
            return;
        }
        BlockUpdate update = decodeBlockUpdate(packet.frame);
        if (update == null) {
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_OUTBOUND_BLOCK_UPDATE_TRACE stage=%s generation=%d durable_tick_sequence=%d "
                        + "released_tick_sequence=%d pending_tick_sequence=%d gate_owner_generation=%d "
                        + "position=%d,%d,%d state_id=%d "
                        + "frame_bytes=%d queue_frames=%d queue_bytes=%d monotonic_ns=%d%n",
                stage,
                generation,
                packet.durableTickSequence,
                releasedDurableOutboundSequence,
                pendingDurableOutboundSequence,
                pendingDurableOutboundGeneration,
                update.x(),
                update.y(),
                update.z(),
                update.stateId(),
                packet.frame.length,
                session.outbound.size(),
                session.outboundBytes,
                System.nanoTime());
    }

    synchronized boolean requestClose(long generation) {
        Session session = active.get(generation);
        if (session == null) {
            return closed.containsKey(generation);
        }
        session.closeRequested = true;
        // Drop this client's frames. The world-wide durable gate remains active across every session
        // until its owner publishes the matching world receipt or the server fails closed.
        clearQueuedTraffic(session);
        return true;
    }

    synchronized boolean closeRequested(long generation) {
        Session session = active.get(generation);
        return session != null && session.closeRequested;
    }

    synchronized boolean finishClose(long generation, int playerCount) {
        Session session = active.get(generation);
        if (session == null) {
            return closed.containsKey(generation);
        }
        if (pendingDurableOutboundGeneration == generation && pendingDurableOutboundSequence != 0) {
            return false;
        }
        return retire(generation, session, playerCount);
    }

    /**
     * Retires a Java session after the server has stopped, without releasing a pending world receipt gate.
     * A late exact receipt may still release healthy sessions; a failed or missing receipt keeps them gated.
     */
    synchronized boolean finishCloseAfterServerStop(long generation, int playerCount) {
        Session session = active.get(generation);
        if (session == null) {
            return closed.containsKey(generation);
        }
        return retire(generation, session, playerCount);
    }

    private boolean retire(long generation, Session session, int playerCount) {
        active.remove(generation);
        clearQueues(session);
        if (consumedActionAbort != null && consumedActionAbort.generation == generation) {
            consumedActionAbort = null;
        }
        closed.put(generation, new ClosedSession(playerCount, session.failure));
        return true;
    }

    synchronized void fail(long generation, String message) {
        Session session = active.get(generation);
        if (session == null || session.failure != null) {
            return;
        }
        fail(session, message);
    }

    synchronized String failure(long generation) {
        Session session = active.get(generation);
        if (session != null) {
            return session.failure;
        }
        ClosedSession result = closed.get(generation);
        return result == null ? null : result.failure();
    }

    synchronized long inboundBytes() {
        return totalInboundBytes;
    }

    synchronized long outboundBytes() {
        return totalOutboundBytes;
    }

    synchronized int inboundFrames() {
        return totalInboundFrames;
    }

    synchronized int outboundFrames() {
        return totalOutboundFrames;
    }

    private boolean hasCapacity(
            ArrayDeque<?> queue,
            long sessionQueuedBytes,
            int totalQueuedFrames,
            long totalQueuedBytes,
            int frameBytes,
            int maxSessionFrames,
            int maxSessionBytes,
            int maxTotalFrames,
            long maxTotalBytes) {
        return frameBytes <= MAX_FRAME_BYTES
                && queue.size() < maxSessionFrames
                && sessionQueuedBytes <= maxSessionBytes - frameBytes
                && totalQueuedFrames < maxTotalFrames
                && totalQueuedBytes <= maxTotalBytes - frameBytes;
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

    private void clearQueues(Session session) {
        clearQueuedTraffic(session);
        clearDispatchingInbound(session);
    }

    private void clearQueuedTraffic(Session session) {
        totalInboundBytes -= session.inboundBytes;
        totalOutboundBytes -= session.outboundBytes;
        totalInboundFrames -= session.inbound.size();
        totalOutboundFrames -= session.outbound.size();
        session.inbound.clear();
        session.outbound.clear();
        session.inboundBytes = 0;
        session.outboundBytes = 0;
    }

    private void clearDispatchingInbound(Session session) {
        session.dispatchingInbound = null;
        session.dispatchingActionPermitPending = false;
    }

    private void fail(Session session, String message) {
        session.failure = message == null || message.isBlank() ? "player-session bridge failed" : message;
        clearQueues(session);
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

    private static final class Session {
        private final Descriptor descriptor;
        private final ArrayDeque<InboundPacket> inbound = new ArrayDeque<>();
        private final ArrayDeque<OutboundPacket> outbound = new ArrayDeque<>();
        private InboundPacket dispatchingInbound;
        private boolean dispatchingActionPermitPending;
        private long inboundBytes;
        private long outboundBytes;
        private boolean closeRequested;
        private String failure;

        private Session(Descriptor descriptor) {
            this.descriptor = descriptor;
        }
    }

    private record ClosedSession(int playerCount, String failure) {}

    private record InboundPacket(byte[] frame, String actionPermit) {}

    private record AbortAcknowledgement(long generation, long operationSequence, String idempotencyKey) {}

    private record OutboundPacket(byte[] frame, long durableTickSequence, boolean keepAliveControl) {}

    record BlockUpdate(int x, int y, int z, int stateId) {}
}

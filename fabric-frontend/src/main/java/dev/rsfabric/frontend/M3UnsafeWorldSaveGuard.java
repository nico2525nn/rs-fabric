package dev.rsfabric.frontend;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Holds only M3-mutated chunks unsaved until their Rust tick is acknowledged or rollback is verified. */
public final class M3UnsafeWorldSaveGuard {
    private static final List<GuardedWorld> GUARDED_WORLDS = new ArrayList<>();

    private static final class GuardedWorld {
        private final WeakReference<Object> server;
        private final WeakReference<Object> world;
        private final Map<Long, Set<Long>> pendingSequencesByChunk = new HashMap<>();
        private final Set<Long> permanentlyBlockedChunks = new HashSet<>();
        private final Set<Long> deferredSaves = new HashSet<>();
        private boolean chunkSaveBlockReported;
        private boolean worldSaveDeferralReported;

        private GuardedWorld(Object server, Object world) {
            this.server = new WeakReference<>(server);
            this.world = new WeakReference<>(world);
        }

        private boolean matches(Object candidateServer, Object candidateWorld) {
            return server.get() == candidateServer && world.get() == candidateWorld;
        }

        private boolean isCollected() {
            return server.get() == null || world.get() == null;
        }

        private boolean isChunkProtected(long chunkPos) {
            return permanentlyBlockedChunks.contains(chunkPos)
                    || pendingSequencesByChunk.containsKey(chunkPos);
        }

        private boolean hasPendingAcknowledgements() {
            return !pendingSequencesByChunk.isEmpty();
        }

        private boolean hasProtection() {
            return hasPendingAcknowledgements() || !permanentlyBlockedChunks.isEmpty();
        }

        private boolean canBeDiscarded() {
            return !hasProtection() && deferredSaves.isEmpty();
        }
    }

    private M3UnsafeWorldSaveGuard() {}

    /** Permanently prevents serialization of the exact chunk whose rollback could not be verified. */
    public static synchronized void preventChunkSave(Object server, Object world, long chunkPos) {
        requireIdentity(server, world);
        findOrCreate(server, world).permanentlyBlockedChunks.add(chunkPos);
    }

    /** Holds the exact mutated chunk unsaved until its enclosing Rust tick is acknowledged. */
    public static synchronized void holdChunkSaveUntilAcknowledgement(
            Object server, Object world, long sequence, long chunkPos) {
        requireIdentity(server, world);
        if (sequence <= 0) {
            throw new IllegalArgumentException("pending chunk-save guard requires a positive tick sequence");
        }
        findOrCreate(server, world)
                .pendingSequencesByChunk
                .computeIfAbsent(chunkPos, ignored -> new HashSet<>())
                .add(sequence);
    }

    /** Releases only the matching pending commit after the exact chunk rollback was verified. */
    public static synchronized void releaseChunkSaveAfterVerifiedRollback(
            Object server, Object world, long sequence) {
        requireIdentity(server, world);
        if (sequence <= 0) {
            throw new IllegalArgumentException("verified rollback requires a positive tick sequence");
        }
        GuardedWorld guarded = find(server, world);
        if (guarded == null) {
            return;
        }
        releaseSequence(guarded, sequence);
        guarded.deferredSaves.remove(sequence);
        removeIfUnprotected(guarded);
    }

    /** Records that a whole-world save should be replayed after the pending transaction is accepted. */
    public static synchronized void deferWorldSaveUntilAcknowledgement(Object server, Object world) {
        requireIdentity(server, world);
        GuardedWorld guarded = find(server, world);
        if (guarded != null && guarded.hasPendingAcknowledgements()) {
            for (Set<Long> sequences : guarded.pendingSequencesByChunk.values()) {
                guarded.deferredSaves.addAll(sequences);
            }
        }
    }

    /** Releases the acknowledged chunk holds without consuming deferred-save requests. */
    public static synchronized boolean releaseChunkSaveAfterAcknowledgement(Object server, long sequence) {
        if (server == null || sequence <= 0) {
            throw new IllegalArgumentException("chunk-save acknowledgement requires a server and positive sequence");
        }
        discardCollectedWorlds();
        boolean deferredSaveRequested = false;
        for (Iterator<GuardedWorld> guardedIterator = GUARDED_WORLDS.iterator(); guardedIterator.hasNext(); ) {
            GuardedWorld guarded = guardedIterator.next();
            if (guarded.server.get() == server) {
                releaseSequence(guarded, sequence);
                deferredSaveRequested |= !guarded.deferredSaves.isEmpty()
                        && !guarded.hasPendingAcknowledgements();
                if (guarded.canBeDiscarded()) {
                    guardedIterator.remove();
                }
            }
        }
        return deferredSaveRequested;
    }

    /**
     * Reports a deferred full-world save that is ready to replay after all acknowledged holds clear.
     * The request remains recorded until a successful full save explicitly completes it.
     */
    public static synchronized boolean hasDeferredWorldSaveReadyForReplay(Object server) {
        if (server == null) {
            throw new IllegalArgumentException("deferred world-save lookup requires a server");
        }
        discardCollectedWorlds();
        return GUARDED_WORLDS.stream().anyMatch(guarded -> guarded.server.get() == server
                && !guarded.hasPendingAcknowledgements()
                && !guarded.deferredSaves.isEmpty());
    }

    /** Clears only deferred-save requests covered by a completed save for this server. */
    public static synchronized void completeDeferredWorldSavesAfterSuccessfulSave(Object server) {
        if (server == null) {
            throw new IllegalArgumentException("deferred world-save completion requires a server");
        }
        discardCollectedWorlds();
        for (Iterator<GuardedWorld> guardedIterator = GUARDED_WORLDS.iterator(); guardedIterator.hasNext(); ) {
            GuardedWorld guarded = guardedIterator.next();
            if (guarded.server.get() != server || guarded.hasPendingAcknowledgements()) {
                continue;
            }
            guarded.deferredSaves.clear();
            if (guarded.canBeDiscarded()) {
                guardedIterator.remove();
            }
        }
    }

    /** Returns true only for the exact world and chunk protected by an unacknowledged or tainted mutation. */
    public static synchronized boolean shouldSkipChunkSave(Object server, Object world, long chunkPos) {
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        return guarded != null && guarded.isChunkProtected(chunkPos);
    }

    /** Returns true while unload of this exact chunk must wait for its save to become safe. */
    public static synchronized boolean shouldDeferChunkUnload(Object server, Object world, long chunkPos) {
        return shouldSkipChunkSave(server, world, chunkPos);
    }

    /** A pending save may proceed, but its full save pass must be replayed after Rust acknowledges. */
    public static synchronized boolean shouldDeferWorldSaveReplay(Object server, Object world) {
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        return guarded != null && guarded.hasPendingAcknowledgements();
    }

    /** Claims the one diagnostic emitted for this exact world's chunk-save prohibition. */
    public static synchronized boolean shouldReportChunkSaveBlocked(Object server, Object world) {
        requireIdentity(server, world);
        GuardedWorld guarded = find(server, world);
        if (guarded == null || !guarded.hasProtection() || guarded.chunkSaveBlockReported) {
            return false;
        }
        guarded.chunkSaveBlockReported = true;
        return true;
    }

    /** Claims the one diagnostic emitted for this exact world's deferred save pass. */
    public static synchronized boolean shouldReportWorldSaveDeferred(Object server, Object world) {
        requireIdentity(server, world);
        GuardedWorld guarded = find(server, world);
        if (guarded == null || !guarded.hasPendingAcknowledgements() || guarded.worldSaveDeferralReported) {
            return false;
        }
        guarded.worldSaveDeferralReported = true;
        return true;
    }

    private static void releaseSequence(GuardedWorld guarded, long sequence) {
        for (Iterator<Map.Entry<Long, Set<Long>>> entries = guarded.pendingSequencesByChunk.entrySet().iterator();
                entries.hasNext(); ) {
            Map.Entry<Long, Set<Long>> entry = entries.next();
            entry.getValue().remove(sequence);
            if (entry.getValue().isEmpty()) {
                entries.remove();
            }
        }
    }

    private static GuardedWorld findOrCreate(Object server, Object world) {
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        if (guarded != null) {
            return guarded;
        }
        guarded = new GuardedWorld(server, world);
        GUARDED_WORLDS.add(guarded);
        return guarded;
    }

    private static GuardedWorld find(Object server, Object world) {
        return GUARDED_WORLDS.stream().filter(guarded -> guarded.matches(server, world)).findFirst().orElse(null);
    }

    private static void removeIfUnprotected(GuardedWorld guarded) {
        if (guarded.canBeDiscarded()) {
            GUARDED_WORLDS.remove(guarded);
        }
    }

    private static void requireIdentity(Object server, Object world) {
        if (server == null || world == null) {
            throw new IllegalArgumentException("chunk-save guard requires the exact server and world");
        }
    }

    private static void discardCollectedWorlds() {
        for (Iterator<GuardedWorld> guarded = GUARDED_WORLDS.iterator(); guarded.hasNext(); ) {
            if (guarded.next().isCollected()) {
                guarded.remove();
            }
        }
    }
}

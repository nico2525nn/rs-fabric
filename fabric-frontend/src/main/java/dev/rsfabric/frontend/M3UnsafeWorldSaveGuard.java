package dev.rsfabric.frontend;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Tracks M3-mutated chunks until their Rust tick is acknowledged and their exact chunk save succeeds. */
public final class M3UnsafeWorldSaveGuard {
    private static final List<GuardedWorld> GUARDED_WORLDS = new ArrayList<>();

    private static final class GuardedWorld {
        private final WeakReference<Object> server;
        private final WeakReference<Object> world;
        private final Map<Long, Set<Long>> pendingSequencesByChunk = new HashMap<>();
        private final Set<Long> permanentlyBlockedChunks = new HashSet<>();
        private final Set<Long> awaitingPersistenceChunks = new HashSet<>();
        private final Set<Long> failedPersistenceChunks = new HashSet<>();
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

        private boolean isChunkSaveBlocked(long chunkPos) {
            return permanentlyBlockedChunks.contains(chunkPos)
                    || pendingSequencesByChunk.containsKey(chunkPos);
        }

        private boolean mustHoldChunkUnload(long chunkPos) {
            return isChunkSaveBlocked(chunkPos) || awaitingPersistenceChunks.contains(chunkPos);
        }

        private boolean mustHoldUnloadBeforePersistenceAttempt(long chunkPos) {
            return isChunkSaveBlocked(chunkPos);
        }

        private boolean hasPendingAcknowledgements() {
            return !pendingSequencesByChunk.isEmpty();
        }

        private boolean hasProtection() {
            return hasPendingAcknowledgements()
                    || !permanentlyBlockedChunks.isEmpty()
                    || !awaitingPersistenceChunks.isEmpty();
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

    /** Requires one exact recovered chunk to reach durable storage before its unload can complete. */
    public static synchronized void requireChunkPersistence(Object server, Object world, long chunkPos) {
        requireIdentity(server, world);
        findOrCreate(server, world).awaitingPersistenceChunks.add(chunkPos);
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

    /** Releases acknowledged tick holds and reports whether a deferred full-world save needs replay. */
    public static synchronized boolean releaseChunkSaveAfterAcknowledgement(Object server, long sequence) {
        if (server == null || sequence <= 0) {
            throw new IllegalArgumentException("chunk-save acknowledgement requires a server and positive sequence");
        }
        discardCollectedWorlds();
        boolean deferredSaveReady = false;
        for (Iterator<GuardedWorld> guardedIterator = GUARDED_WORLDS.iterator(); guardedIterator.hasNext(); ) {
            GuardedWorld guarded = guardedIterator.next();
            if (guarded.server.get() == server) {
                releaseSequenceAfterAcknowledgement(guarded, sequence);
                deferredSaveReady |= !guarded.deferredSaves.isEmpty() && !guarded.hasPendingAcknowledgements();
                if (guarded.canBeDiscarded()) {
                    guardedIterator.remove();
                }
            }
        }
        return deferredSaveReady;
    }

    /**
     * Reports a deferred full-world save ready after acknowledgement. The request remains recorded
     * until every guarded chunk in that world has serialized successfully.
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

    /** Clears deferred-save requests only after every guarded chunk in scope serialized successfully. */
    public static synchronized void completeDeferredWorldSavesAfterSuccessfulSave(Object server) {
        if (server == null) {
            throw new IllegalArgumentException("deferred world-save completion requires a server");
        }
        discardCollectedWorlds();
        for (Iterator<GuardedWorld> guardedIterator = GUARDED_WORLDS.iterator(); guardedIterator.hasNext(); ) {
            GuardedWorld guarded = guardedIterator.next();
            if (guarded.server.get() != server
                    || guarded.hasPendingAcknowledgements()
                    || !guarded.awaitingPersistenceChunks.isEmpty()) {
                continue;
            }
            guarded.deferredSaves.clear();
            if (guarded.canBeDiscarded()) {
                guardedIterator.remove();
            }
        }
    }

    /** Returns true only when serialization is unsafe because of an unacknowledged or tainted mutation. */
    public static synchronized boolean shouldSkipChunkSave(Object server, Object world, long chunkPos) {
        return shouldSkipChunkSave(server, world, chunkPos, false);
    }

    /**
     * Lets the one exact M3 crash-probe save cross an in-flight tick hold without ever bypassing
     * permanent chunk quarantine. The caller must already have consumed the matching scoped permit.
     */
    public static synchronized boolean shouldSkipChunkSave(
            Object server, Object world, long chunkPos, boolean exactIntermediateAirCrashProbeSave) {
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        return guarded != null && (guarded.permanentlyBlockedChunks.contains(chunkPos)
                || guarded.pendingSequencesByChunk.containsKey(chunkPos) && !exactIntermediateAirCrashProbeSave);
    }

    /** Returns true while unload of this exact chunk must wait for its save to become safe. */
    public static synchronized boolean shouldDeferChunkUnload(Object server, Object world, long chunkPos) {
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        return guarded != null && guarded.mustHoldChunkUnload(chunkPos);
    }

    /** Reports whether this exact acknowledged mutation still needs a successful chunk serialization. */
    public static synchronized boolean isAwaitingChunkPersistence(Object server, Object world, long chunkPos) {
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        return guarded != null && guarded.awaitingPersistenceChunks.contains(chunkPos);
    }

    /** Reports an exact acknowledged chunk whose most recent serializer attempt failed. */
    public static synchronized boolean hasFailedChunkPersistence(Object server, Object world, long chunkPos) {
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        return guarded != null && guarded.failedPersistenceChunks.contains(chunkPos);
    }

    /**
     * Starts a distinct vanilla world-save pass, allowing a previous exact chunk save to retry.
     * A save-disabled call returns before chunk serialization and does not open a retry pass.
     */
    public static synchronized void beginWorldChunkSavePass(Object server, Object world, boolean savingDisabled) {
        if (savingDisabled) {
            return;
        }
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        if (guarded != null) {
            guarded.failedPersistenceChunks.clear();
        }
    }

    /** Prevents an in-pass duplicate from retrying a serializer that already failed in this pass. */
    public static synchronized boolean shouldDeferChunkSaveRetryForCurrentPass(
            Object server, Object world, long chunkPos) {
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        return guarded != null && guarded.failedPersistenceChunks.contains(chunkPos);
    }

    /**
     * Records the exact serializer result. A failed attempt keeps the unload hold; success alone
     * releases it. The caller uses the returned value to preserve the chunk's dirty bit on failure.
     */
    public static synchronized boolean recordChunkPersistenceResult(
            Object server, Object world, long chunkPos, boolean saved) {
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        if (guarded == null || !guarded.awaitingPersistenceChunks.contains(chunkPos)) {
            return false;
        }
        if (saved) {
            guarded.awaitingPersistenceChunks.remove(chunkPos);
            guarded.failedPersistenceChunks.remove(chunkPos);
            removeIfUnprotected(guarded);
        } else {
            guarded.failedPersistenceChunks.add(chunkPos);
        }
        return true;
    }

    /** Allows one exact save attempt after an unload request, then waits for a vanilla save retry on failure. */
    public static synchronized boolean shouldAttemptChunkPersistenceSave(Object server, Object world, long chunkPos) {
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        return guarded != null
                && guarded.awaitingPersistenceChunks.contains(chunkPos)
                && !guarded.failedPersistenceChunks.contains(chunkPos);
    }

    /** Pending or tainted mutations block the callback before serialization is safe to attempt. */
    public static synchronized boolean shouldBlockUnloadBeforePersistenceAttempt(
            Object server, Object world, long chunkPos) {
        discardCollectedWorlds();
        GuardedWorld guarded = find(server, world);
        return guarded != null && guarded.mustHoldUnloadBeforePersistenceAttempt(chunkPos);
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

    private static void releaseSequenceAfterAcknowledgement(GuardedWorld guarded, long sequence) {
        for (Iterator<Map.Entry<Long, Set<Long>>> entries = guarded.pendingSequencesByChunk.entrySet().iterator();
                entries.hasNext(); ) {
            Map.Entry<Long, Set<Long>> entry = entries.next();
            if (!entry.getValue().remove(sequence) || !entry.getValue().isEmpty()) {
                continue;
            }
            guarded.awaitingPersistenceChunks.add(entry.getKey());
            guarded.failedPersistenceChunks.remove(entry.getKey());
            entries.remove();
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

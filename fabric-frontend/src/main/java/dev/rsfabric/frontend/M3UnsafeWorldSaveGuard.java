package dev.rsfabric.frontend;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/** Holds M3 worlds unsaved until their Rust tick is acknowledged or rollback is verified. */
public final class M3UnsafeWorldSaveGuard {
    private static final List<GuardedWorld> GUARDED_WORLDS = new ArrayList<>();

    private static final class GuardedWorld {
        private final WeakReference<Object> server;
        private final WeakReference<Object> world;
        private final Set<Long> pendingAcknowledgements = new HashSet<>();
        private final Set<Long> deferredSaves = new HashSet<>();
        private boolean permanentlyBlocked;
        private boolean saveBlockReported;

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

        private boolean shouldBlockSave() {
            return permanentlyBlocked || !pendingAcknowledgements.isEmpty();
        }
    }

    private M3UnsafeWorldSaveGuard() {}

    public static synchronized void preventWorldSave(Object server, Object world) {
        requireIdentity(server, world);
        findOrCreate(server, world).permanentlyBlocked = true;
    }

    /** Holds the exact world unsaved until its enclosing Rust tick is acknowledged. */
    public static synchronized void holdWorldSaveUntilAcknowledgement(Object server, Object world, long sequence) {
        requireIdentity(server, world);
        if (sequence <= 0) {
            throw new IllegalArgumentException("pending world-save guard requires a positive tick sequence");
        }
        findOrCreate(server, world).pendingAcknowledgements.add(sequence);
    }

    /** Releases only the pending commit for this exact world after a verified rollback. */
    public static synchronized void releaseWorldSaveAfterVerifiedRollback(
            Object server, Object world, long sequence) {
        requireIdentity(server, world);
        if (sequence <= 0) {
            throw new IllegalArgumentException("verified rollback requires a positive tick sequence");
        }
        GuardedWorld guarded = find(server, world);
        if (guarded == null) {
            return;
        }
        guarded.pendingAcknowledgements.remove(sequence);
        guarded.deferredSaves.remove(sequence);
        removeIfUnblocked(guarded);
    }

    /** Records a save request to replay after the pending Rust tick is acknowledged. */
    public static synchronized void deferWorldSaveUntilAcknowledgement(Object server, Object world) {
        requireIdentity(server, world);
        GuardedWorld guarded = find(server, world);
        if (guarded != null && !guarded.permanentlyBlocked) {
            guarded.deferredSaves.addAll(guarded.pendingAcknowledgements);
        }
    }

    /** Releases pending world saves for the acknowledged Rust tick and reports a deferred save. */
    public static synchronized boolean releaseWorldSaveAfterAcknowledgement(Object server, long sequence) {
        if (server == null || sequence <= 0) {
            throw new IllegalArgumentException("world-save acknowledgement requires a server and positive sequence");
        }
        discardCollectedWorlds();
        boolean deferredSaveRequested = false;
        for (Iterator<GuardedWorld> guarded = GUARDED_WORLDS.iterator(); guarded.hasNext(); ) {
            GuardedWorld candidate = guarded.next();
            if (candidate.server.get() == server) {
                candidate.pendingAcknowledgements.remove(sequence);
                deferredSaveRequested |= candidate.deferredSaves.remove(sequence) && !candidate.permanentlyBlocked;
                if (!candidate.shouldBlockSave()) {
                    guarded.remove();
                }
            }
        }
        return deferredSaveRequested;
    }

    public static synchronized boolean shouldSkipWorldSave(Object server, Object world) {
        discardCollectedWorlds();
        return GUARDED_WORLDS.stream()
                .anyMatch(guarded -> guarded.matches(server, world) && guarded.shouldBlockSave());
    }

    /** Claims the one diagnostic emitted for this exact world's current save prohibition. */
    public static synchronized boolean shouldReportWorldSaveBlocked(Object server, Object world) {
        requireIdentity(server, world);
        GuardedWorld guarded = find(server, world);
        if (guarded == null || !guarded.shouldBlockSave() || guarded.saveBlockReported) {
            return false;
        }
        guarded.saveBlockReported = true;
        return true;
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

    private static void removeIfUnblocked(GuardedWorld guarded) {
        if (!guarded.shouldBlockSave()) {
            GUARDED_WORLDS.remove(guarded);
        }
    }

    private static void requireIdentity(Object server, Object world) {
        if (server == null || world == null) {
            throw new IllegalArgumentException("world-save guard requires the exact server and world");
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

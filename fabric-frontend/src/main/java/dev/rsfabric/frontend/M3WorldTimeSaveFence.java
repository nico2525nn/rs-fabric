package dev.rsfabric.frontend;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;

/**
 * Prevents persistence of a live Rust-coordinated world tick until its permit is acknowledged.
 * A rejected world transaction poisons the current server's save path until process exit,
 * because scheduled-event callbacks may already have changed state beyond the clock fields.
 */
public final class M3WorldTimeSaveFence {
    public enum SaveDecision {
        ALLOW,
        DEFER,
        QUARANTINE
    }

    public enum Acknowledgement {
        NOT_MANAGED,
        COMPLETE,
        HELD_FOR_PLAYER_ACTION,
        REPLAY_DEFERRED_SAVE,
        REJECTED
    }

    private static final class State {
        private long pendingSequence;
        private boolean deferredSave;
        private boolean quarantined;
        private boolean chunkQuarantineReported;
        private final Set<String> entityFlushReportedDimensions = new HashSet<>();
        private final Set<Object> deferredPlayerSaveIdentities =
                Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<Object> deferredPlayerSaves = new ArrayList<>();
        private final Set<Object> deferredPlayerRemovalIdentities =
                Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<Object> deferredPlayerRemovals = new ArrayList<>();
    }

    private static final Map<Object, State> STATES = new WeakHashMap<>();

    private M3WorldTimeSaveFence() {}

    /** Arms the whole-server persistence fence before this coordinated tick can mutate the world. */
    public static synchronized boolean begin(Object server, long sequence) {
        requireServerAndSequence(server, sequence);
        State state = STATES.computeIfAbsent(server, ignored -> new State());
        if (state.quarantined) {
            return false;
        }
        if (state.pendingSequence == sequence) {
            return true;
        }
        if (state.pendingSequence != 0) {
            quarantine(state, state.pendingSequence, "overlapping-world-time-ticks");
            return false;
        }
        state.pendingSequence = sequence;
        return true;
    }

    /** Defers periodic saveAll calls and quarantines a flush request made inside an open tick. */
    public static synchronized SaveDecision beforeServerSave(Object server, boolean flush) {
        if (server == null) {
            return SaveDecision.ALLOW;
        }
        State state = STATES.get(server);
        if (state == null) {
            return SaveDecision.ALLOW;
        }
        if (state.quarantined) {
            return SaveDecision.QUARANTINE;
        }
        if (state.pendingSequence == 0) {
            return SaveDecision.ALLOW;
        }
        state.deferredSave = true;
        if (flush) {
            quarantine(state, state.pendingSequence, "flush-requested-before-tick-acknowledgement");
            return SaveDecision.QUARANTINE;
        }
        return SaveDecision.DEFER;
    }

    /** Blocks direct per-world saves during an open tick or after the tick has been rejected. */
    public static synchronized SaveDecision beforeWorldSave(Object server) {
        return beforeWorldPersistence(server);
    }

    /** Blocks player NBT, statistics, and advancement writes through PlayerManager. */
    public static synchronized SaveDecision beforePlayerSave(Object server) {
        return beforeWorldPersistence(server);
    }

    /** Retains an individual player save request so disconnect removal cannot erase it. */
    public static synchronized SaveDecision beforePlayerSave(Object server, Object player) {
        SaveDecision decision = beforeWorldPersistence(server);
        if (decision == SaveDecision.DEFER && player != null) {
            State state = STATES.get(server);
            if (state != null && state.deferredPlayerSaveIdentities.add(player)) {
                state.deferredPlayerSaves.add(player);
            }
        }
        return decision;
    }

    /** Returns individual save requests only after the matching tick is acknowledged. */
    public static synchronized List<Object> deferredPlayerSaves(Object server) {
        State state = server == null ? null : STATES.get(server);
        if (state == null || state.quarantined || state.pendingSequence != 0) {
            return List.of();
        }
        return List.copyOf(state.deferredPlayerSaves);
    }

    /** Defers the complete vanilla removal path so mounted-player data is saved before dismount. */
    public static synchronized SaveDecision beforePlayerRemoval(Object server, Object player) {
        SaveDecision decision = beforeWorldPersistence(server);
        if (decision == SaveDecision.DEFER && player != null) {
            State state = STATES.get(server);
            if (state != null && state.deferredPlayerRemovalIdentities.add(player)) {
                state.deferredPlayerRemovals.add(player);
            }
        }
        return decision;
    }

    static synchronized boolean isPlayerRemovalDeferred(Object server, Object player) {
        State state = STATES.get(server);
        return state != null && !state.quarantined && state.deferredPlayerRemovalIdentities.contains(player);
    }

    /** Returns queued removals only after the matching tick is acknowledged. */
    public static synchronized List<Object> deferredPlayerRemovals(Object server) {
        State state = server == null ? null : STATES.get(server);
        if (state == null || state.quarantined || state.pendingSequence != 0) {
            return List.of();
        }
        return List.copyOf(state.deferredPlayerRemovals);
    }

    /** Drains removals already cancelled by the Mixin so quarantine cannot strand disconnects. */
    public static synchronized List<Object> takeQuarantinedPlayerRemovals(Object server) {
        State state = server == null ? null : STATES.get(server);
        if (state == null || !state.quarantined || state.deferredPlayerRemovals.isEmpty()) {
            return List.of();
        }
        List<Object> removals = List.copyOf(state.deferredPlayerRemovals);
        state.deferredPlayerRemovals.clear();
        state.deferredPlayerRemovalIdentities.clear();
        return removals;
    }

    /** Blocks direct chunk serialization that can bypass ServerWorld.save during shutdown. */
    public static synchronized SaveDecision beforeChunkSave(Object server) {
        SaveDecision decision = beforeWorldPersistence(server);
        if (decision == SaveDecision.QUARANTINE) {
            State state = STATES.get(server);
            if (state != null && !state.chunkQuarantineReported) {
                state.chunkQuarantineReported = true;
                System.err.printf(
                        "RS_FABRIC_M3_WORLD_TIME_CHUNK_SAVE_QUARANTINED sequence=%d%n",
                        state.pendingSequence);
            }
        }
        return decision;
    }

    /** Defers entity-chunk serialization until the exact coordinated tick is acknowledged. */
    public static synchronized SaveDecision beforeEntityChunkSave(Object server) {
        return beforeWorldPersistence(server);
    }

    /** Quarantines the server if a direct entity writer bypasses the manager's deferred-unload hook. */
    public static synchronized SaveDecision beforeDirectEntityChunkWrite(Object server) {
        SaveDecision decision = beforeWorldPersistence(server);
        if (decision != SaveDecision.DEFER) {
            return decision;
        }
        State state = STATES.get(server);
        if (state != null) {
            quarantine(state, state.pendingSequence, "unmediated-entity-chunk-write-during-world-tick");
        }
        return SaveDecision.QUARANTINE;
    }

    /** Prevents close-time entity flushing from spinning or serializing a rejected tick. */
    public static synchronized SaveDecision beforeEntityManagerFlush(Object server) {
        return beforeWorldPersistence(server);
    }

    /** Records the safe completion of Vanilla's entity storage worker close after its flush was fenced. */
    public static synchronized void entityWorkerClosed(Object server, String dimension) {
        State state = server == null ? null : STATES.get(server);
        if (state == null || (!state.quarantined && state.pendingSequence == 0)) {
            return;
        }
        System.err.printf(
                "RS_FABRIC_M3_ENTITY_DATA_WORKER_CLOSE_COMPLETE sequence=%d dimension=%s quarantined=%s\n",
                state.pendingSequence,
                dimension,
                state.quarantined);
    }

    /** Emits one diagnostic when EntityChunkDataAccess.flush is intentionally skipped. */
    public static synchronized void reportEntityFlushSkipped(Object server, String dimension) {
        State state = server == null ? null : STATES.get(server);
        if (state == null || !state.entityFlushReportedDimensions.add(dimension)) {
            return;
        }
        System.err.printf(
                "RS_FABRIC_M3_ENTITY_MANAGER_FLUSH_SKIPPED sequence=%d dimension=%s reason=%s "
                        + "worker_close=allowed entity_serialization=blocked%n",
                state.pendingSequence,
                dimension,
                state.quarantined ? "quarantined" : "tick-unacknowledged");
    }

    private static SaveDecision beforeWorldPersistence(Object server) {
        if (server == null) {
            return SaveDecision.ALLOW;
        }
        State state = STATES.get(server);
        if (state == null) {
            return SaveDecision.ALLOW;
        }
        if (state.quarantined) {
            return SaveDecision.QUARANTINE;
        }
        if (state.pendingSequence == 0) {
            return SaveDecision.ALLOW;
        }
        state.deferredSave = true;
        return SaveDecision.DEFER;
    }

    /** Quarantines all persistence for this server after any rejected or incomplete world transaction. */
    public static synchronized void reject(Object server, long sequence, String reason) {
        requireServerAndSequence(server, sequence);
        State state = STATES.computeIfAbsent(server, ignored -> new State());
        quarantine(state, sequence, reason);
    }

    /** Quarantines persistence when a transaction loses its sequence before terminal cleanup. */
    public static synchronized void reject(Object server, String reason) {
        if (server == null) {
            throw new IllegalArgumentException("world-time save fence rejection requires a server");
        }
        State state = STATES.computeIfAbsent(server, ignored -> new State());
        quarantine(state, state.pendingSequence, reason);
    }

    /** Releases or carries the fence only for the exact Rust-acknowledged tick. */
    public static synchronized Acknowledgement acknowledge(Object server, long sequence) {
        return acknowledge(server, sequence, false);
    }

    /**
     * Carries the fence into the next tick while a player action still lacks its world receipt.
     * This preserves queued persistence requests across the single permitted in-flight handoff.
     */
    public static synchronized Acknowledgement acknowledge(
            Object server, long sequence, boolean holdForPlayerAction) {
        requireServerAndSequence(server, sequence);
        State state = STATES.get(server);
        if (state == null) {
            if (holdForPlayerAction) {
                state = STATES.computeIfAbsent(server, ignored -> new State());
                quarantine(state, sequence, "player-action-receipt-without-armed-save-fence");
                return Acknowledgement.REJECTED;
            }
            return Acknowledgement.NOT_MANAGED;
        }
        if (state.quarantined || state.pendingSequence != sequence) {
            if (!state.quarantined) {
                quarantine(state, sequence, "acknowledgement-sequence-mismatch");
            }
            return Acknowledgement.REJECTED;
        }
        if (holdForPlayerAction) {
            if (sequence == Long.MAX_VALUE) {
                quarantine(state, sequence, "player-action-save-fence-sequence-exhausted");
                return Acknowledgement.REJECTED;
            }
            state.pendingSequence = sequence + 1;
            return Acknowledgement.HELD_FOR_PLAYER_ACTION;
        }
        state.pendingSequence = 0;
        if (state.deferredSave) {
            return Acknowledgement.REPLAY_DEFERRED_SAVE;
        }
        STATES.remove(server);
        return Acknowledgement.COMPLETE;
    }

    /** Clears a deferred replay only after Minecraft reports that the complete server save succeeded. */
    public static synchronized void completeDeferredSave(Object server) {
        if (server == null) {
            throw new IllegalArgumentException("deferred world-time save completion requires a server");
        }
        State state = STATES.get(server);
        if (state == null || state.quarantined || state.pendingSequence != 0) {
            return;
        }
        state.deferredSave = false;
        state.deferredPlayerSaves.clear();
        state.deferredPlayerSaveIdentities.clear();
        state.deferredPlayerRemovals.clear();
        state.deferredPlayerRemovalIdentities.clear();
        STATES.remove(server);
    }

    public static synchronized boolean isQuarantined(Object server) {
        State state = server == null ? null : STATES.get(server);
        return state != null && state.quarantined;
    }

    public static synchronized long pendingSequence(Object server) {
        State state = server == null ? null : STATES.get(server);
        return state == null ? 0 : state.pendingSequence;
    }

    /** Stops vanilla's pending-chunk drain loop when those chunks are intentionally quarantined. */
    public static boolean shouldDelayShutdownForPendingChunks(
            Object server, BooleanSupplier vanillaShouldDelayShutdown) {
        if (!isQuarantined(server)) {
            return vanillaShouldDelayShutdown.getAsBoolean();
        }
        long sequence = pendingSequence(server);
        System.err.printf(
                "RS_FABRIC_M3_QUARANTINED_SHUTDOWN_CHUNK_DRAIN_SKIPPED sequence=%d "
                        + "pending_chunks=true chunk_serialization=blocked%n",
                sequence);
        return false;
    }

    /** Skips the final chunk batch-save retry loop after quarantine; individual writes stay blocked. */
    public static synchronized boolean shouldSkipQuarantinedChunkBatchSave(
            Object server, boolean flush, String dimension) {
        State state = server == null ? null : STATES.get(server);
        if (state == null || !state.quarantined) {
            return false;
        }
        System.err.printf(
                "RS_FABRIC_M3_QUARANTINED_CHUNK_BATCH_SAVE_SKIPPED sequence=%d flush=%s "
                        + "dimension=%s chunks=all persistence=blocked%n",
                state.pendingSequence,
                flush,
                dimension);
        return true;
    }

    private static void quarantine(State state, long sequence, String reason) {
        if (state.quarantined) {
            // A callback can fail after acknowledge() has cleared pendingSequence but
            // before the deferred persistence replay starts. Preserve the exact tick
            // when the caller that owns that context subsequently rejects it.
            if (state.pendingSequence == 0 && sequence > 0) {
                state.pendingSequence = sequence;
                System.err.printf(
                        "RS_FABRIC_M3_WORLD_TIME_QUARANTINE_SEQUENCE_BOUND sequence=%d reason=%s%n",
                        sequence,
                        reason);
            }
            return;
        }
        state.quarantined = true;
        state.deferredPlayerSaves.clear();
        state.deferredPlayerSaveIdentities.clear();
        if (state.pendingSequence == 0) {
            state.pendingSequence = sequence;
        }
        System.err.printf(
                "RS_FABRIC_M3_WORLD_TIME_PERSISTENCE_QUARANTINED sequence=%d reason=%s%n",
                sequence,
                reason);
    }

    private static void requireServerAndSequence(Object server, long sequence) {
        if (server == null || sequence <= 0) {
            throw new IllegalArgumentException("world-time save fence requires a server and positive sequence");
        }
    }
}

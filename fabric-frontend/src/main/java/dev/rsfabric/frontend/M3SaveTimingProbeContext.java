package dev.rsfabric.frontend;

import java.util.Map;
import java.util.WeakHashMap;

/** Carries the exact durable player action identity into synchronous Minecraft save timings. */
public final class M3SaveTimingProbeContext {
    public static final String ENABLED_PROPERTY = "rsfabric.m3.saveTimingProbe";

    public record Correlation(long actionTickSequence, long actionOperationSequence) {
        public static final Correlation NONE = new Correlation(0, 0);

        public Correlation {
            if ((actionTickSequence == 0) != (actionOperationSequence == 0)
                    || actionTickSequence < 0
                    || actionOperationSequence < 0) {
                throw new IllegalArgumentException("save timing correlation must be empty or fully positive");
            }
        }

        public boolean isActive() {
            return actionTickSequence > 0;
        }
    }

    private static final Map<Object, Correlation> ACTIVE = new WeakHashMap<>();

    private M3SaveTimingProbeContext() {}

    /** Starts one opt-in action scope before its vanilla mutation and synchronous disk flush. */
    public static synchronized boolean begin(Object server, long actionTickSequence, long actionOperationSequence) {
        if (!Boolean.getBoolean(ENABLED_PROPERTY)) {
            return false;
        }
        if (server == null || actionTickSequence <= 0 || actionOperationSequence <= 0) {
            throw new IllegalArgumentException("save timing action context requires server and positive identities");
        }
        Correlation next = new Correlation(actionTickSequence, actionOperationSequence);
        Correlation previous = ACTIVE.putIfAbsent(server, next);
        if (previous != null) {
            throw new IllegalStateException("a save timing action context is already active for this server");
        }
        return true;
    }

    /** Captures the action identity at save entry so completion can log it after receipt release. */
    public static synchronized Correlation current(Object server) {
        return server == null ? Correlation.NONE : ACTIVE.getOrDefault(server, Correlation.NONE);
    }

    /** Completes only the matching action after Rust accepts its durable receipt. */
    public static synchronized boolean complete(
            Object server, long actionTickSequence, long actionOperationSequence) {
        if (!Boolean.getBoolean(ENABLED_PROPERTY)) {
            clear(server);
            return false;
        }
        Correlation expected = new Correlation(actionTickSequence, actionOperationSequence);
        Correlation active = server == null ? null : ACTIVE.get(server);
        if (!expected.isActive() || !expected.equals(active)) {
            throw new IllegalStateException("durable receipt does not match the active save timing action context");
        }
        ACTIVE.remove(server);
        return true;
    }

    /** Drops a failed or reset action context without exposing it to later unrelated saves. */
    public static synchronized void clear(Object server) {
        if (server != null) {
            ACTIVE.remove(server);
        }
    }
}

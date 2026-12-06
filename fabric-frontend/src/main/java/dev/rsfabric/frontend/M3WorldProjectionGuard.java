package dev.rsfabric.frontend;

import java.util.function.BooleanSupplier;

import net.minecraft.util.math.BlockPos;

/**
 * One-shot recursion guard for projecting a Rust-committed mutation through the pinned
 * Minecraft setter body. The intercepted request is cancelled; only this exact re-entry
 * may execute that body.
 */
final class M3WorldProjectionGuard {
    enum Phase {
        VANILLA_BREAK("vanilla_break"),
        VANILLA_PLACEMENT("vanilla_placement"),
        FABRIC_CALLBACK("fabric_callback");

        private final String marker;

        Phase(String marker) {
            this.marker = marker;
        }

        String marker() {
            return marker;
        }
    }

    record ProjectionResult(boolean result, Phase phase, int setterBodyCount) {}

    private static final class Permit {
        private final Object world;
        private final BlockPos position;
        private final Object nextState;
        private final int flags;
        private final int maxUpdateDepth;
        private final Phase phase;
        private boolean bodyEntered;

        private Permit(
                Object world,
                BlockPos position,
                Object nextState,
                int flags,
                int maxUpdateDepth,
                Phase phase) {
            this.world = world;
            this.position = position.toImmutable();
            this.nextState = nextState;
            this.flags = flags;
            this.maxUpdateDepth = maxUpdateDepth;
            this.phase = phase;
        }

        private boolean matches(
                Object candidateWorld,
                BlockPos candidatePosition,
                Object candidateState,
                int candidateFlags,
                int candidateMaxUpdateDepth) {
            return world == candidateWorld
                    && position.equals(candidatePosition)
                    && nextState == candidateState
                    && flags == candidateFlags
                    && maxUpdateDepth == candidateMaxUpdateDepth;
        }
    }

    private static final ThreadLocal<Permit> AUTHORIZED = new ThreadLocal<>();
    private static final ThreadLocal<Permit> ACTIVE = new ThreadLocal<>();

    private M3WorldProjectionGuard() {}

    static boolean projectionActive() {
        return ACTIVE.get() != null;
    }

    /**
     * True only while the active projection targets this exact world and position. Neighbor-update
     * cascades that the same setter body triggers at other cells are not covered by the permit.
     */
    static boolean projectionActiveAt(Object world, BlockPos position) {
        Permit active = ACTIVE.get();
        return active != null
                && world != null
                && active.world == world
                && position != null
                && active.position.equals(position);
    }

    static void authorize(
            Object world,
            BlockPos position,
            Object nextState,
            int flags,
            int maxUpdateDepth,
            Phase phase) {
        if (world == null
                || position == null
                || nextState == null
                || phase == null
                || AUTHORIZED.get() != null
                || ACTIVE.get() != null) {
            throw new IllegalStateException("M3 Rust projection permit is invalid or already pending");
        }
        AUTHORIZED.set(new Permit(world, position, nextState, flags, maxUpdateDepth, phase));
    }

    static boolean consumeAuthorizedBodyEntry(
            Object world, BlockPos position, Object nextState, int flags, int maxUpdateDepth) {
        Permit permit = ACTIVE.get();
        if (permit == null
                || permit.bodyEntered
                || !permit.matches(world, position, nextState, flags, maxUpdateDepth)) {
            return false;
        }
        permit.bodyEntered = true;
        return true;
    }

    /** Returns null when no Rust projection was granted for this exact setter request. */
    static ProjectionResult project(
            Object world,
            BlockPos position,
            Object nextState,
            int flags,
            int maxUpdateDepth,
            BooleanSupplier rejectBeforeProjection,
            BooleanSupplier vanillaSetterProjection) {
        Permit grant = AUTHORIZED.get();
        if (grant == null) {
            return null;
        }
        AUTHORIZED.remove();
        if (!grant.matches(world, position, nextState, flags, maxUpdateDepth)) {
            throw new IllegalStateException("M3 Rust projection request changed after authorization");
        }
        if (ACTIVE.get() != null) {
            throw new IllegalStateException("M3 Rust world projection cannot be nested");
        }
        if (rejectBeforeProjection.getAsBoolean()) {
            return new ProjectionResult(false, grant.phase, 0);
        }

        ACTIVE.set(grant);
        try {
            boolean projected = vanillaSetterProjection.getAsBoolean();
            if (!grant.bodyEntered) {
                throw new IllegalStateException("M3 projection did not enter the pinned setter body");
            }
            return new ProjectionResult(projected, grant.phase, grant.bodyEntered ? 1 : 0);
        } finally {
            ACTIVE.remove();
        }
    }
}

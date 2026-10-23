package dev.rsfabric.frontend;

import java.util.Objects;

import net.minecraft.util.math.BlockPos;

/** One-shot routing state for the exact Vanilla world write covered by a forced player-action intent. */
final class M3PlayerActionBlockWriteIntent {
    enum Route {
        PASS_THROUGH_TO_VANILLA,
        VALIDATE_PENDING_INTENT
    }

    private final Object targetWorld;
    private final BlockPos targetPosition;
    private volatile boolean prepared;
    private volatile boolean consumed;

    M3PlayerActionBlockWriteIntent(Object targetWorld, BlockPos targetPosition) {
        this.targetWorld = Objects.requireNonNull(targetWorld, "targetWorld");
        this.targetPosition = Objects.requireNonNull(targetPosition, "targetPosition").toImmutable();
    }

    Route route(Object candidateWorld, BlockPos candidatePosition) {
        return candidateWorld == targetWorld
                        && candidatePosition != null
                        && candidatePosition.equals(targetPosition)
                ? Route.VALIDATE_PENDING_INTENT
                : Route.PASS_THROUGH_TO_VANILLA;
    }

    boolean prepared() {
        return prepared;
    }

    boolean consumed() {
        return consumed;
    }

    void markPrepared() {
        prepared = true;
    }

    void consume() {
        if (!prepared || consumed) {
            throw new IllegalStateException("M3 player-action write permit is not available");
        }
        consumed = true;
    }

    void invalidate() {
        prepared = false;
        consumed = false;
    }
}

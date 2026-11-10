package dev.rsfabric.frontend;

import java.util.Objects;

import net.minecraft.util.math.BlockPos;

/** One-shot routing state for exact player-action writes covered by a forced action intent. */
final class M3PlayerActionBlockWriteIntent {
    enum Route {
        PASS_THROUGH_JAVA_OWNED,
        VALIDATE_JAVA_FALLBACK,
        VALIDATE_RUST_PROJECTION
    }

    private final Object targetWorld;
    private final BlockPos targetPosition;
    private final boolean requiresFabricCallbackWrite;
    private final boolean javaFallback;
    private Stage stage = Stage.UNPREPARED;

    private enum Stage {
        UNPREPARED,
        VANILLA_WRITE_PENDING,
        FABRIC_CALLBACK_WRITE_PENDING,
        FABRIC_CALLBACK_WRITE_ARMED,
        COMPLETE,
        INVALID
    }

    M3PlayerActionBlockWriteIntent(Object targetWorld, BlockPos targetPosition, boolean requiresFabricCallbackWrite) {
        this(targetWorld, targetPosition, requiresFabricCallbackWrite, false);
    }

    M3PlayerActionBlockWriteIntent(
            Object targetWorld, BlockPos targetPosition, boolean requiresFabricCallbackWrite, boolean javaFallback) {
        this.targetWorld = Objects.requireNonNull(targetWorld, "targetWorld");
        this.targetPosition = Objects.requireNonNull(targetPosition, "targetPosition").toImmutable();
        this.requiresFabricCallbackWrite = requiresFabricCallbackWrite;
        this.javaFallback = javaFallback;
    }

    Route route(Object candidateWorld, BlockPos candidatePosition) {
        if (candidateWorld != targetWorld || candidatePosition == null || !candidatePosition.equals(targetPosition)) {
            return Route.PASS_THROUGH_JAVA_OWNED;
        }
        return javaFallback
                ? Route.VALIDATE_JAVA_FALLBACK
                : Route.VALIDATE_RUST_PROJECTION;
    }

    synchronized boolean prepared() {
        return stage != Stage.UNPREPARED && stage != Stage.INVALID;
    }

    synchronized boolean consumed() {
        return stage == Stage.COMPLETE;
    }

    synchronized boolean fabricCallbackWriteArmed() {
        return stage == Stage.FABRIC_CALLBACK_WRITE_ARMED;
    }

    synchronized boolean stageForExpectedResultIsVanillaOnly() {
        return !requiresFabricCallbackWrite;
    }

    synchronized void markPrepared() {
        if (stage != Stage.UNPREPARED) {
            throw new IllegalStateException("M3 player-action write permit cannot be prepared twice");
        }
        stage = Stage.VANILLA_WRITE_PENDING;
    }

    synchronized void consumeVanillaWrite() {
        if (stage != Stage.VANILLA_WRITE_PENDING) {
            throw new IllegalStateException("M3 player-action Vanilla write permit is not available");
        }
        stage = requiresFabricCallbackWrite ? Stage.FABRIC_CALLBACK_WRITE_PENDING : Stage.COMPLETE;
    }

    synchronized void armFabricCallbackWrite() {
        if (!requiresFabricCallbackWrite || stage != Stage.FABRIC_CALLBACK_WRITE_PENDING) {
            throw new IllegalStateException("M3 player-action Fabric callback write is not available");
        }
        stage = Stage.FABRIC_CALLBACK_WRITE_ARMED;
    }

    synchronized void consumeFabricCallbackWrite() {
        if (stage != Stage.FABRIC_CALLBACK_WRITE_ARMED) {
            throw new IllegalStateException("M3 player-action Fabric callback write permit is not armed");
        }
        stage = Stage.COMPLETE;
    }

    synchronized void invalidate() {
        stage = Stage.INVALID;
    }
}

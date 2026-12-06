package dev.rsfabric.frontend;

import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Admission rule for WorldChunk block writes that did not enter through World.setBlockState.
 *
 * <p>Vanilla generation can reach a loaded chunk through ChunkRegion and WrapperProtoChunk, and
 * those calls bypass the World-level guard. A write projected by an admitted Rust action is already
 * inside {@link M3WorldProjectionGuard}. Every other write to an exact Rust-tracked cell is refused,
 * and a failed tracked-state lookup is refused as unverifiable. Java-owned writes that reach this
 * boundary after the World-level handoff see the cell as untracked and pass.
 */
final class M3WorldChunkCellWriteDecision {
    enum Verdict {
        ALLOW,
        REFUSE_TRACKED_CELL,
        REFUSE_UNVERIFIABLE
    }

    private M3WorldChunkCellWriteDecision() {}

    static Verdict decide(
            boolean projectionActive,
            boolean liveServerWorld,
            boolean guardInstalled,
            boolean supportedDimension,
            BooleanSupplier trackedCellLookup) {
        if (projectionActive || !liveServerWorld || !guardInstalled || !supportedDimension) {
            return Verdict.ALLOW;
        }
        try {
            return trackedCellLookup.getAsBoolean() ? Verdict.REFUSE_TRACKED_CELL : Verdict.ALLOW;
        } catch (RuntimeException | LinkageError failure) {
            return Verdict.REFUSE_UNVERIFIABLE;
        }
    }

    /**
     * Conservative membership for a lookup made from a non-server thread. A pending ownership handoff
     * or a checkpoint whose exact index is not yet published counts as tracked, so that the caller
     * fails closed instead of guessing.
     */
    static boolean trackedFromPublishedState(
            boolean handoffBlocked,
            String encodedCheckpoint,
            boolean indexPublished,
            Set<M3WorldDimension.CellKey> publishedCells,
            M3WorldDimension.CellKey cell) {
        if (handoffBlocked) {
            return true;
        }
        if (encodedCheckpoint == null || encodedCheckpoint.isEmpty()) {
            return false;
        }
        if (!indexPublished) {
            return true;
        }
        return publishedCells.contains(cell);
    }
}

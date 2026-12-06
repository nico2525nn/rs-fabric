package dev.rsfabric.frontend;

import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Admission rule for WorldChunk block writes that did not enter through World.setBlockState.
 *
 * <p>Vanilla generation can reach a loaded chunk through ChunkRegion and WrapperProtoChunk, and
 * those calls bypass the World-level guard. A write projected by an admitted Rust action is allowed
 * only for the exact cell of that permit. Every other write to a cell that is tracked from any thread
 * is refused, and a failed or unregistered lookup is refused as unverifiable.
 */
final class M3WorldChunkCellWriteDecision {
    enum Verdict {
        ALLOW,
        REFUSE_TRACKED_CELL,
        REFUSE_UNVERIFIABLE
    }

    private M3WorldChunkCellWriteDecision() {}

    static Verdict decide(
            boolean projectionActiveForCell,
            boolean liveServerWorld,
            boolean guardInstalled,
            boolean supportedDimension,
            BooleanSupplier trackedCellLookup) {
        if (projectionActiveForCell || !liveServerWorld || !guardInstalled || !supportedDimension) {
            return Verdict.ALLOW;
        }
        try {
            return trackedCellLookup.getAsBoolean() ? Verdict.REFUSE_TRACKED_CELL : Verdict.ALLOW;
        } catch (RuntimeException | LinkageError failure) {
            return Verdict.REFUSE_UNVERIFIABLE;
        }
    }

    /**
     * One immutable publication of the tracked-cell state. Server-thread code builds a new record
     * whenever the checkpoint, its exact cell index, the handoff latch or the in-flight Rust action
     * changes, and publishes it through a single volatile reference. Readers on any thread therefore
     * observe one consistent combination, never a new checkpoint with stale cells.
     *
     * @param handoffBlocked a Rust-to-Java ownership transfer is incomplete or failed; every cell counts
     * @param encodedCheckpoint the persisted Rust checkpoint; empty when Rust owns no cells
     * @param indexLoaded whether {@code cells} is the exact decoded index of {@code encodedCheckpoint}
     * @param cells exact (dimension, packed position) cells of the checkpoint
     * @param inFlightCells target cells of admitted Rust actions that have started and have neither
     *     committed (covered by the checkpoint) nor been aborted
     */
    record PublishedWorldCells(
            boolean handoffBlocked,
            String encodedCheckpoint,
            boolean indexLoaded,
            Set<M3WorldDimension.CellKey> cells,
            Set<M3WorldDimension.CellKey> inFlightCells) {
        static final PublishedWorldCells EMPTY =
                new PublishedWorldCells(false, "", true, Set.of(), Set.of());

        PublishedWorldCells {
            encodedCheckpoint = encodedCheckpoint == null ? "" : encodedCheckpoint;
            cells = cells == null ? Set.of() : Set.copyOf(cells);
            inFlightCells = inFlightCells == null ? Set.of() : Set.copyOf(inFlightCells);
        }

        /**
         * Conservative membership. A handoff in progress, an in-flight Rust action on this cell, or a
         * checkpoint whose exact index is not loaded all count as tracked, so the caller fails closed.
         */
        boolean covers(M3WorldDimension.CellKey cell) {
            if (handoffBlocked) {
                return true;
            }
            if (inFlightCells.contains(cell)) {
                return true;
            }
            if (encodedCheckpoint.isEmpty()) {
                return false;
            }
            if (!indexLoaded) {
                return true;
            }
            return cells.contains(cell);
        }
    }
}

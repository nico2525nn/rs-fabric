package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class M3WorldChunkCellWriteDecisionTest {
    private static final M3WorldChunkCellWriteDecision.Verdict ALLOW = M3WorldChunkCellWriteDecision.Verdict.ALLOW;
    private static final M3WorldChunkCellWriteDecision.Verdict TRACKED =
            M3WorldChunkCellWriteDecision.Verdict.REFUSE_TRACKED_CELL;
    private static final M3WorldChunkCellWriteDecision.Verdict UNVERIFIABLE =
            M3WorldChunkCellWriteDecision.Verdict.REFUSE_UNVERIFIABLE;

    @Test
    void projectedRustWritesPassWithoutLookingUpTheCell() {
        AtomicInteger lookups = new AtomicInteger();
        assertEquals(ALLOW, M3WorldChunkCellWriteDecision.decide(true, true, true, true, () -> {
            lookups.incrementAndGet();
            return true;
        }));
        assertEquals(0, lookups.get());
    }

    @Test
    void nonServerChunksAndUninstalledGuardsAreOutsideTheM3Contract() {
        AtomicInteger lookups = new AtomicInteger();
        assertEquals(ALLOW, M3WorldChunkCellWriteDecision.decide(false, false, true, true, () -> true));
        assertEquals(ALLOW, M3WorldChunkCellWriteDecision.decide(false, true, false, true, () -> true));
        assertEquals(ALLOW, M3WorldChunkCellWriteDecision.decide(false, true, true, false, () -> {
            lookups.incrementAndGet();
            return true;
        }));
        assertEquals(0, lookups.get());
    }

    @Test
    void refusesOnlyWhenTheExactCellIsRustTracked() {
        assertEquals(TRACKED, M3WorldChunkCellWriteDecision.decide(false, true, true, true, () -> true));
        assertEquals(ALLOW, M3WorldChunkCellWriteDecision.decide(false, true, true, true, () -> false));
    }

    @Test
    void failedLookupsFailClosedAsUnverifiable() {
        assertEquals(UNVERIFIABLE, M3WorldChunkCellWriteDecision.decide(false, true, true, true, () -> {
            throw new IllegalStateException("participant state unavailable");
        }));
        assertEquals(UNVERIFIABLE, M3WorldChunkCellWriteDecision.decide(false, true, true, true, () -> {
            throw new LinkageError("bridge unavailable");
        }));
    }

    @Test
    void publishedRecordCoversCheckpointIndexHandoffAndInFlightCellsTogether() {
        M3WorldDimension.CellKey tracked = M3WorldDimension.cellKey(
                "minecraft:overworld", new BlockPos(100, -60, 102));
        M3WorldDimension.CellKey other = M3WorldDimension.cellKey(
                "minecraft:overworld", new BlockPos(100, -60, 103));
        M3WorldChunkCellWriteDecision.PublishedWorldCells loaded =
                new M3WorldChunkCellWriteDecision.PublishedWorldCells(
                        false, "checkpoint", true, Set.of(tracked), Set.of());
        M3WorldChunkCellWriteDecision.PublishedWorldCells unloaded =
                new M3WorldChunkCellWriteDecision.PublishedWorldCells(
                        false, "checkpoint", false, Set.of(), Set.of());
        M3WorldChunkCellWriteDecision.PublishedWorldCells inFlight =
                new M3WorldChunkCellWriteDecision.PublishedWorldCells(
                        false, "", true, Set.of(), Set.of(tracked));

        assertFalse(M3WorldChunkCellWriteDecision.PublishedWorldCells.EMPTY.covers(tracked));
        assertTrue(loaded.covers(tracked));
        assertFalse(loaded.covers(other));
        // A new checkpoint whose exact index is not yet loaded must fail closed, never pair with old cells.
        assertTrue(unloaded.covers(other));
        // A first-touch cell is covered from the start of its Rust action, before any checkpoint exists.
        assertTrue(inFlight.covers(tracked));
        assertFalse(inFlight.covers(other));
        assertTrue(new M3WorldChunkCellWriteDecision.PublishedWorldCells(
                true, "", true, Set.of(), Set.of()).covers(other));
    }

    @Test
    void committedCellStaysCoveredThroughEveryPublicationOfTheCommit() {
        M3WorldDimension.CellKey cell = M3WorldDimension.cellKey(
                "minecraft:overworld", new BlockPos(-10, 70, -2));
        // Start: in flight, no checkpoint. Durable commit publishes the checkpoint with the cell while the
        // in-flight entry is still present. Only then does the in-flight entry leave.
        M3WorldChunkCellWriteDecision.PublishedWorldCells start =
                new M3WorldChunkCellWriteDecision.PublishedWorldCells(false, "", true, Set.of(), Set.of(cell));
        M3WorldChunkCellWriteDecision.PublishedWorldCells checkpointPublished =
                new M3WorldChunkCellWriteDecision.PublishedWorldCells(
                        false, "checkpoint", true, Set.of(cell), Set.of(cell));
        M3WorldChunkCellWriteDecision.PublishedWorldCells committed =
                new M3WorldChunkCellWriteDecision.PublishedWorldCells(
                        false, "checkpoint", true, Set.of(cell), Set.of());

        assertTrue(start.covers(cell));
        assertTrue(checkpointPublished.covers(cell));
        assertTrue(committed.covers(cell));
    }

    @Test
    void abortedFirstTouchCellIsUntrackedAfterItsOwnFlightEnds() {
        M3WorldDimension.CellKey cell = M3WorldDimension.cellKey(
                "minecraft:overworld", new BlockPos(-10, 70, -2));
        M3WorldChunkCellWriteDecision.PublishedWorldCells aborted =
                new M3WorldChunkCellWriteDecision.PublishedWorldCells(false, "", true, Set.of(), Set.of());

        assertFalse(aborted.covers(cell));
    }

    @Test
    void registeredSpawnPreparationWritesAreAllowedWhenNoCellIsTracked() {
        M3WorldDimension.CellKey cell = M3WorldDimension.cellKey(
                "minecraft:overworld", new BlockPos(0, 64, 0));
        // Registration publishes an empty checkpoint before worldgen runs, so feature writes into a
        // fresh world are judged against an empty tracked set instead of being refused as unregistered.
        assertEquals(ALLOW, M3WorldChunkCellWriteDecision.decide(
                false, true, true, true,
                () -> M3WorldChunkCellWriteDecision.PublishedWorldCells.EMPTY.covers(cell)));
    }

    @Test
    void unregisteredOffThreadLookupIsRefusedNotAllowed() {
        assertEquals(UNVERIFIABLE, M3WorldChunkCellWriteDecision.decide(false, true, true, true, () -> {
            throw new IllegalStateException("M3 world-cell state is not registered for an off-thread write");
        }));
    }
}

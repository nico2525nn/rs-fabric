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
    void publishedStateIsConservativeOffThread() {
        M3WorldDimension.CellKey tracked = M3WorldDimension.cellKey(
                "minecraft:overworld", new BlockPos(100, -60, 102));
        M3WorldDimension.CellKey other = M3WorldDimension.cellKey(
                "minecraft:overworld", new BlockPos(100, -60, 103));
        Set<M3WorldDimension.CellKey> cells = Set.of(tracked);

        assertFalse(M3WorldChunkCellWriteDecision.trackedFromPublishedState(false, "", true, Set.of(), tracked));
        assertFalse(M3WorldChunkCellWriteDecision.trackedFromPublishedState(false, null, true, Set.of(), tracked));
        assertTrue(M3WorldChunkCellWriteDecision.trackedFromPublishedState(true, "", true, Set.of(), other));
        assertTrue(M3WorldChunkCellWriteDecision.trackedFromPublishedState(false, "checkpoint", false, Set.of(), other));
        assertTrue(M3WorldChunkCellWriteDecision.trackedFromPublishedState(false, "checkpoint", true, cells, tracked));
        assertFalse(M3WorldChunkCellWriteDecision.trackedFromPublishedState(false, "checkpoint", true, cells, other));
    }
}

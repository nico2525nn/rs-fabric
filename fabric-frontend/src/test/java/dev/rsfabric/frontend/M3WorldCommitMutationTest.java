package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

final class M3WorldCommitMutationTest {
    private static final String BEFORE = "before";
    private static final String DESIRED = "desired";

    @Test
    void rejectedReceiptRestoresStateBeforeTheNextSaveAndDoesNotAcceptMutation() {
        MutableWorld world = new MutableWorld(BEFORE);
        Object server = new Object();
        Object overworld = new Object();
        AtomicBoolean unsafeRollback = new AtomicBoolean();
        M3TickPhaseState tickPhase = new M3TickPhaseState();
        assertTrue(tickPhase.stage(server, overworld, 1));
        assertTrue(tickPhase.startServerTick(server));
        assertEquals(M3TickPhaseState.WorldTickAction.APPLY, tickPhase.beginWorldTick(server, overworld));

        M3WorldCommitMutation.Result<String> result = M3WorldCommitMutation.apply(
                world,
                DESIRED,
                (receiptBefore, receiptAfter) -> {
                    assertEquals(BEFORE, receiptBefore);
                    assertEquals(DESIRED, receiptAfter);
                    return false;
                },
                () -> unsafeRollback.set(true));

        assertFalse(result.accepted());
        assertTrue(result.rollbackVerified());
        assertFalse(unsafeRollback.get());
        assertEquals(BEFORE, result.beforeState());
        assertEquals(DESIRED, result.appliedState());
        assertEquals(BEFORE, world.read());
        assertEquals(BEFORE, world.snapshotForSave());
        assertEquals(2, world.writeCount());
        assertFalse(tickPhase.finishWorldTick(server, overworld, result.accepted()));
        assertFalse(tickPhase.endServerTick(server));
        assertFalse(tickPhase.complete(server));
    }

    @Test
    void acceptedReceiptLeavesTheReadBackStateApplied() {
        MutableWorld world = new MutableWorld(BEFORE);
        AtomicBoolean unsafeRollback = new AtomicBoolean();

        M3WorldCommitMutation.Result<String> result = M3WorldCommitMutation.apply(
                world,
                DESIRED,
                (before, after) -> BEFORE.equals(before) && DESIRED.equals(after),
                () -> unsafeRollback.set(true));

        assertTrue(result.accepted());
        assertTrue(result.rollbackVerified());
        assertFalse(unsafeRollback.get());
        assertEquals(DESIRED, world.read());
        assertEquals(DESIRED, world.snapshotForSave());
        assertEquals(1, world.writeCount());
    }

    @Test
    void failedRestoreLeavesNoReceiptAndBlocksTheNormalWorldSavePath() {
        MutableWorld world = new MutableWorld(BEFORE) {
            @Override
            public void write(String nextState) {
                if (BEFORE.equals(nextState)) {
                    throw new IllegalStateException("injected rollback write failure");
                }
                super.write(nextState);
            }
        };
        Object server = new Object();
        Object liveWorld = new Object();
        M3TickPhaseState tickPhase = new M3TickPhaseState();
        assertTrue(tickPhase.stage(server, liveWorld, 1));
        assertTrue(tickPhase.startServerTick(server));
        assertEquals(M3TickPhaseState.WorldTickAction.APPLY, tickPhase.beginWorldTick(server, liveWorld));

        M3WorldCommitMutation.Result<String> result = M3WorldCommitMutation.apply(
                world,
                DESIRED,
                (before, after) -> false,
                () -> M3UnsafeWorldSaveGuard.preventWorldSave(server, liveWorld));

        assertFalse(result.accepted());
        assertFalse(result.rollbackVerified());
        assertTrue(result.failureReason().contains("rollback failed"));
        assertEquals(DESIRED, world.read(), "the injected rollback write must leave the unreceipted state live");
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, liveWorld));

        List<String> normalSaveSnapshots = new ArrayList<>();
        if (!M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, liveWorld)) {
            normalSaveSnapshots.add(world.snapshotForSave());
        }
        assertTrue(normalSaveSnapshots.isEmpty(), "an unsafe world must never reach the normal world save body");
        assertFalse(tickPhase.finishWorldTick(server, liveWorld, result.accepted()));
        assertFalse(tickPhase.endServerTick(server));
        assertFalse(tickPhase.complete(server));

    }

    private static class MutableWorld implements M3WorldCommitMutation.StateAccess<String> {
        private String state;
        private int writes;

        private MutableWorld(String initialState) {
            state = initialState;
        }

        @Override
        public String read() {
            return state;
        }

        @Override
        public void write(String nextState) {
            state = nextState;
            writes++;
        }

        private int writeCount() {
            return writes;
        }

        private String snapshotForSave() {
            return state;
        }
    }
}

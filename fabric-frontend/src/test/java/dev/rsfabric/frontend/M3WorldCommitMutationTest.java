package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3WorldCommitMutationTest {
    private static final String BEFORE = "before";
    private static final String DESIRED = "desired";

    @Test
    void rejectedReceiptRestoresStateBeforeTheNextSaveAndDoesNotAcceptMutation() {
        MutableWorld world = new MutableWorld(BEFORE);
        Object server = new Object();
        Object overworld = new Object();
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
                });

        assertFalse(result.accepted());
        assertTrue(result.rollbackVerified());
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

        M3WorldCommitMutation.Result<String> result = M3WorldCommitMutation.apply(
                world,
                DESIRED,
                (before, after) -> BEFORE.equals(before) && DESIRED.equals(after));

        assertTrue(result.accepted());
        assertTrue(result.rollbackVerified());
        assertEquals(DESIRED, world.read());
        assertEquals(DESIRED, world.snapshotForSave());
        assertEquals(1, world.writeCount());
    }

    @Test
    void unverifiedRollbackRejectsMutation() {
        MutableWorld world = new MutableWorld(BEFORE) {
            private int reads;

            @Override
            public String read() {
                reads++;
                if (reads == 4) {
                    throw new IllegalStateException("injected rollback verification failure");
                }
                return super.read();
            }

        };

        M3WorldCommitMutation.Result<String> result =
                M3WorldCommitMutation.apply(world, DESIRED, (before, after) -> false);

        assertFalse(result.accepted());
        assertFalse(result.rollbackVerified());
        assertTrue(result.failureReason().contains("rollback failed"));
        assertEquals(BEFORE, world.snapshotForSave());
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

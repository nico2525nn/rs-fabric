package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3TickPhaseStateTest {
    @Test
    void appliesOnlyAfterStartAndCompletesBeforeEndAcknowledgement() {
        Object server = new Object();
        Object overworld = new Object();
        Object nether = new Object();
        M3TickPhaseState state = new M3TickPhaseState();

        assertTrue(state.stage(server, overworld, 17));
        assertEquals(17, state.sequence());
        assertEquals(M3TickPhaseState.WorldTickAction.REJECT, state.beginWorldTick(server, overworld));
        assertTrue(state.startServerTick(server));
        assertEquals(M3TickPhaseState.WorldTickAction.IGNORE, state.beginWorldTick(server, nether));
        assertEquals(M3TickPhaseState.WorldTickAction.APPLY, state.beginWorldTick(server, overworld));
        assertTrue(state.finishWorldTick(server, overworld, true));
        assertEquals(M3TickPhaseState.WorldTickAction.IGNORE, state.beginWorldTick(server, nether));
        assertEquals(M3TickPhaseState.WorldTickAction.REJECT, state.beginWorldTick(server, overworld));
        assertTrue(state.endServerTick(server));
        assertTrue(state.complete(server));
        assertEquals(0, state.sequence());
    }

    @Test
    void rejectsMissingWorldMutationDuplicateStartAndWrongServer() {
        Object server = new Object();
        Object overworld = new Object();
        M3TickPhaseState state = new M3TickPhaseState();

        assertTrue(state.stage(server, overworld, 1));
        assertFalse(state.startServerTick(new Object()));
        assertTrue(state.startServerTick(server));
        assertFalse(state.startServerTick(server));
        assertFalse(state.endServerTick(server));
        assertFalse(state.complete(server));
        assertEquals(0, state.sequence());
    }

    @Test
    void failedWorldMutationCannotReachEndOrComplete() {
        Object server = new Object();
        Object overworld = new Object();
        M3TickPhaseState state = new M3TickPhaseState();

        assertTrue(state.stage(server, overworld, 2));
        assertTrue(state.startServerTick(server));
        assertEquals(M3TickPhaseState.WorldTickAction.APPLY, state.beginWorldTick(server, overworld));
        assertFalse(state.finishWorldTick(server, overworld, false));
        assertFalse(state.endServerTick(server));
        assertFalse(state.complete(server));
    }

    @Test
    void rejectedWorldDomainInvalidatesAnAlreadyAppliedTickBeforeAcknowledgement() {
        Object server = new Object();
        Object overworld = new Object();
        M3TickPhaseState state = new M3TickPhaseState();

        assertTrue(state.stage(server, overworld, 3));
        assertTrue(state.startServerTick(server));
        assertEquals(M3TickPhaseState.WorldTickAction.APPLY, state.beginWorldTick(server, overworld));
        assertTrue(state.finishWorldTick(server, overworld, true));

        state.fail();

        assertFalse(state.endServerTick(server));
        assertFalse(state.complete(server));
        assertEquals(0, state.sequence());
    }

    @Test
    void lateWorldDomainFailureStillPreventsTickAcknowledgement() {
        Object server = new Object();
        Object overworld = new Object();
        M3TickPhaseState state = new M3TickPhaseState();

        assertTrue(state.stage(server, overworld, 4));
        assertTrue(state.startServerTick(server));
        assertEquals(M3TickPhaseState.WorldTickAction.APPLY, state.beginWorldTick(server, overworld));
        assertTrue(state.finishWorldTick(server, overworld, true));
        assertTrue(state.endServerTick(server));

        state.fail();

        assertFalse(state.complete(server));
        assertEquals(0, state.sequence());
    }
}

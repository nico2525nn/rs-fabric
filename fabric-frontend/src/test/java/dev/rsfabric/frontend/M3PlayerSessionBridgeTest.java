package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

final class M3PlayerSessionBridgeTest {
    @Test
    void worldCommitDispatchDistinguishesNoReservationFromFailure() {
        assertEquals(0, M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(0L));
        assertEquals(17, M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(17L));
        assertThrows(
                IllegalStateException.class,
                () -> M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(-1L));
        assertThrows(
                IllegalStateException.class,
                () -> M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(Boolean.TRUE));
        assertThrows(
                IllegalStateException.class,
                () -> M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(null));
    }
}

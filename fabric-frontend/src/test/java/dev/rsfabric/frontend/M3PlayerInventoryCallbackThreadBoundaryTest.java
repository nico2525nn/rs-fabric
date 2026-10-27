package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

final class M3PlayerInventoryCallbackThreadBoundaryTest {
    @Test
    void onlyTheBoundServerThreadMayReadCallbackWorldPlayerAndInventory() {
        assertEquals(
                M3PlayerInventoryCallbackThreadBoundary.Admission.SERVER_THREAD,
                M3PlayerInventoryCallbackThreadBoundary.evaluate(true, true));
        assertEquals(
                M3PlayerInventoryCallbackThreadBoundary.Admission.OFF_THREAD,
                M3PlayerInventoryCallbackThreadBoundary.evaluate(true, false));
        assertEquals(
                M3PlayerInventoryCallbackThreadBoundary.Admission.NO_SERVER,
                M3PlayerInventoryCallbackThreadBoundary.evaluate(false, false));
    }
}

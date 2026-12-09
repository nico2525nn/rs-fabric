package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class Phase4NativeEventBridgeStopFailureTest {
    @Test
    void aRecordedRefusalIsCarriedByAStopThatOtherwiseCompletedCleanly() {
        assertEquals(
                "M3 world write refused after a fail-closed stop: x",
                Phase4NativeEventBridge.combineStopFailure("", "M3 world write refused after a fail-closed stop: x"));
        assertEquals(
                "M3 world write refused after a fail-closed stop: x",
                Phase4NativeEventBridge.combineStopFailure(null, "M3 world write refused after a fail-closed stop: x"));
    }

    @Test
    void aCleanStopWithoutRefusalStaysClean() {
        assertNull(Phase4NativeEventBridge.combineStopFailure(null, null));
        assertEquals("", Phase4NativeEventBridge.combineStopFailure("", ""));
        assertEquals("", Phase4NativeEventBridge.combineStopFailure("", "   "));
    }

    @Test
    void completionFailureAndRefusalAreBothKept() {
        assertEquals(
                "cleanup failed; refused",
                Phase4NativeEventBridge.combineStopFailure("cleanup failed", "refused"));
    }

    @Test
    void aRefusalIsCarriedOnlyByTheStopOfTheServerThatRecordedIt() {
        Object first = new Object();
        Object second = new Object();
        try {
            Phase4NativeEventBridge.recordM3RefusedStopFailure(first, "refused on first");
            assertTrue(Phase4NativeEventBridge.m3RefusedStopFailurePending());
            assertNull(Phase4NativeEventBridge.consumeM3RefusedStopFailure(second));
            // Whoever consumed it, the slot is empty afterwards: nothing leaks into a later stop.
            assertFalse(Phase4NativeEventBridge.m3RefusedStopFailurePending());
            assertNull(Phase4NativeEventBridge.consumeM3RefusedStopFailure(first));
        } finally {
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(first);
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(second);
        }
    }

    @Test
    void theOwnStopConsumesItsRefusalExactlyOnce() {
        Object owner = new Object();
        try {
            Phase4NativeEventBridge.recordM3RefusedStopFailure(owner, "refused");
            assertEquals("refused", Phase4NativeEventBridge.consumeM3RefusedStopFailure(owner));
            assertNull(Phase4NativeEventBridge.consumeM3RefusedStopFailure(owner));
        } finally {
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(owner);
        }
    }

    @Test
    void aRefusalRecordedAfterItsStopCompletedIsNotStored() {
        Object completed = new Object();
        Object next = new Object();
        try {
            Phase4NativeEventBridge.recordM3RefusedStopFailure(completed, "before completion");
            assertEquals("before completion", Phase4NativeEventBridge.consumeM3RefusedStopFailure(completed));

            // The stop completed. A late refusal for it has no stop left to carry it, so it is reported, not kept.
            Phase4NativeEventBridge.recordM3RefusedStopFailure(completed, "after completion");
            assertFalse(Phase4NativeEventBridge.m3RefusedStopFailurePending());

            // The next server in this JVM must not inherit it.
            Phase4NativeEventBridge.recordM3RefusedStopFailure(next, "next server");
            assertEquals("next server", Phase4NativeEventBridge.consumeM3RefusedStopFailure(next));
        } finally {
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(completed);
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(next);
        }
    }

    @Test
    void aRecordWithoutAnOwnerIsIgnored() {
        Phase4NativeEventBridge.recordM3RefusedStopFailure(null, "unowned");
        assertFalse(Phase4NativeEventBridge.m3RefusedStopFailurePending());
    }
}

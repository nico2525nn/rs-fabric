package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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
}

package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

final class Phase4NativeEventBridgeTest {
    @Test
    void runtimeRequirementRejectsMissingAndOversizedInputBeforeNativeDispatch() {
        assertThrows(
                IllegalArgumentException.class,
                () -> Phase4NativeEventBridge.reportRuntimeRequirement(null, "subject"));
        assertThrows(
                IllegalArgumentException.class,
                () -> Phase4NativeEventBridge.reportRuntimeRequirement("unplanned-class-definition", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> Phase4NativeEventBridge.reportRuntimeRequirement("k".repeat(65), "subject"));
        assertThrows(
                IllegalArgumentException.class,
                () -> Phase4NativeEventBridge.reportRuntimeRequirement("unplanned-class-definition", "s".repeat(1025)));
    }
}

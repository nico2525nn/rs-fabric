package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

final class Phase4NativeEventBridgeTest {
    @Test
    void missingEmptyAndOversizedRuntimeRequirementInputClosesAdmission() throws Exception {
        assertInvalidRequirement(null, "subject");
        assertInvalidRequirement("", "subject");
        assertInvalidRequirement("unplanned-class-definition", null);
        assertInvalidRequirement("unplanned-class-definition", "");
        assertInvalidRequirement("k".repeat(65), "subject");
        assertInvalidRequirement("unplanned-class-definition", "s".repeat(1025));
    }

    @Test
    void validRuntimeRequirementPublishesOriginalBoundedReason() throws Exception {
        RuntimeDispatchAdmission admission = new RuntimeDispatchAdmission();
        AtomicReference<String> publishedKind = new AtomicReference<>();
        AtomicReference<String> publishedSubject = new AtomicReference<>();

        Phase4NativeEventBridge.reportRuntimeRequirement(
                admission,
                "unplanned-class-definition",
                "example/GeneratedClass",
                (kind, subject) -> {
                    publishedKind.set(kind);
                    publishedSubject.set(subject);
                });

        assertEquals("unplanned-class-definition", publishedKind.get());
        assertEquals("example/GeneratedClass", publishedSubject.get());
        assertFalse(admission.submitIfOpen(() -> {}));
    }

    private static void assertInvalidRequirement(String kind, String subject) throws Exception {
        RuntimeDispatchAdmission admission = new RuntimeDispatchAdmission();
        AtomicReference<String> publishedKind = new AtomicReference<>();
        AtomicReference<String> publishedSubject = new AtomicReference<>();

        Phase4NativeEventBridge.reportRuntimeRequirement(
                admission,
                kind,
                subject,
                (reportedKind, reportedSubject) -> {
                    publishedKind.set(reportedKind);
                    publishedSubject.set(reportedSubject);
                });

        assertEquals("observer-failure", publishedKind.get());
        assertEquals("invalid runtime requirement report input", publishedSubject.get());
        assertFalse(admission.submitIfOpen(() -> {}));
        assertFalse(admission.runIfOpen(() -> {}));
    }
}

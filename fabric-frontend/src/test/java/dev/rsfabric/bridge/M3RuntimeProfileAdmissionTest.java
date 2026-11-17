package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3RuntimeProfileAdmissionTest {
    @Test
    void legacyOptInKeepsItsExistingBehaviorWithoutThePersistentProfileGuard() {
        withProperties(() -> {
            System.setProperty(M3RuntimeProfileAdmission.RUST_WORLD_TIME_PROPERTY, "true");
            System.clearProperty(M3RuntimeProfileAdmission.REQUIRE_TIME_TRANSFORM_EVIDENCE_PROPERTY);
            System.clearProperty(M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_PROPERTY);

            assertTrue(M3RuntimeProfileAdmission.isRustWorldTimeEnabled());
        });
    }

    @Test
    void persistentProfileRequiresCurrentProcessTransformEvidence() {
        withProperties(() -> {
            System.setProperty(M3RuntimeProfileAdmission.RUST_WORLD_TIME_PROPERTY, "true");
            System.setProperty(M3RuntimeProfileAdmission.REQUIRE_TIME_TRANSFORM_EVIDENCE_PROPERTY, "true");
            System.clearProperty(M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_PROPERTY);
            assertFalse(M3RuntimeProfileAdmission.isRustWorldTimeEnabled());

            System.setProperty(
                    M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_PROPERTY,
                    M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_SHA256);
            assertFalse(M3RuntimeProfileAdmission.isRustWorldTimeEnabled());
            assertEquals("", M3RuntimeProfileAdmission.currentTimeTransformEvidence());
        });
    }

    @Test
    void persistentProfileAdmitsEvidencePresentBeforeItsFirstDecision() {
        withProperties(() -> {
            System.setProperty(M3RuntimeProfileAdmission.RUST_WORLD_TIME_PROPERTY, "true");
            System.setProperty(M3RuntimeProfileAdmission.REQUIRE_TIME_TRANSFORM_EVIDENCE_PROPERTY, "true");
            System.setProperty(
                    M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_PROPERTY,
                    M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_SHA256);
            assertTrue(M3RuntimeProfileAdmission.isRustWorldTimeEnabled());
            assertEquals(
                    M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_SHA256,
                    M3RuntimeProfileAdmission.currentTimeTransformEvidence());
            System.setProperty(M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_PROPERTY, "malformed");
            assertEquals("", M3RuntimeProfileAdmission.currentTimeTransformEvidence());

            System.setProperty(M3RuntimeProfileAdmission.RUST_WORLD_TIME_PROPERTY, "false");
            assertFalse(M3RuntimeProfileAdmission.isRustWorldTimeEnabled());
        });
    }

    private static void withProperties(Runnable test) {
        String rustTime = System.getProperty(M3RuntimeProfileAdmission.RUST_WORLD_TIME_PROPERTY);
        String requireEvidence = System.getProperty(M3RuntimeProfileAdmission.REQUIRE_TIME_TRANSFORM_EVIDENCE_PROPERTY);
        String evidence = System.getProperty(M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_PROPERTY);
        M3RuntimeProfileAdmission.resetForNewProcess();
        try {
            test.run();
        } finally {
            M3RuntimeProfileAdmission.resetForNewProcess();
            restore(M3RuntimeProfileAdmission.RUST_WORLD_TIME_PROPERTY, rustTime);
            restore(M3RuntimeProfileAdmission.REQUIRE_TIME_TRANSFORM_EVIDENCE_PROPERTY, requireEvidence);
            restore(M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_PROPERTY, evidence);
        }
    }

    private static void restore(String property, String value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }
}

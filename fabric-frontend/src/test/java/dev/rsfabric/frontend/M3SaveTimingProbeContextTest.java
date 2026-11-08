package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3SaveTimingProbeContextTest {
    @Test
    void telemetryFailureCannotEscapeIntoTheObservedGamePath() {
        assertDoesNotThrow(() -> M3SaveTimingProbeContext.runTelemetrySafely(() -> {
            throw new IllegalStateException("diagnostic sink unavailable");
        }));
    }

    @Test
    void carriesOnlyTheExactActionIdentityUntilItsReceiptIsAccepted() {
        String previous = System.getProperty(M3SaveTimingProbeContext.ENABLED_PROPERTY);
        System.setProperty(M3SaveTimingProbeContext.ENABLED_PROPERTY, "true");
        Object server = new Object();
        try {
            assertTrue(M3SaveTimingProbeContext.begin(server, 717, 1));
            assertEquals(
                    new M3SaveTimingProbeContext.Correlation(717, 1),
                    M3SaveTimingProbeContext.current(server));
            assertThrows(
                    IllegalStateException.class,
                    () -> M3SaveTimingProbeContext.begin(server, 718, 2));
            assertThrows(
                    IllegalStateException.class,
                    () -> M3SaveTimingProbeContext.complete(server, 717, 2));
            assertEquals(
                    new M3SaveTimingProbeContext.Correlation(717, 1),
                    M3SaveTimingProbeContext.current(server));

            assertTrue(M3SaveTimingProbeContext.complete(server, 717, 1));
            assertEquals(
                    M3SaveTimingProbeContext.Correlation.NONE,
                    M3SaveTimingProbeContext.current(server));
        } finally {
            M3SaveTimingProbeContext.clear(server);
            if (previous == null) {
                System.clearProperty(M3SaveTimingProbeContext.ENABLED_PROPERTY);
            } else {
                System.setProperty(M3SaveTimingProbeContext.ENABLED_PROPERTY, previous);
            }
        }
    }

    @Test
    void disabledProfileDoesNotPublishOrRetainAnActionCorrelation() {
        String previous = System.getProperty(M3SaveTimingProbeContext.ENABLED_PROPERTY);
        System.clearProperty(M3SaveTimingProbeContext.ENABLED_PROPERTY);
        Object server = new Object();
        try {
            assertFalse(M3SaveTimingProbeContext.begin(server, 717, 1));
            assertFalse(M3SaveTimingProbeContext.complete(server, 717, 1));
            assertEquals(
                    M3SaveTimingProbeContext.Correlation.NONE,
                    M3SaveTimingProbeContext.current(server));
        } finally {
            M3SaveTimingProbeContext.clear(server);
            if (previous != null) {
                System.setProperty(M3SaveTimingProbeContext.ENABLED_PROPERTY, previous);
            }
        }
    }
}

package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class M3PlayerSessionCleanupTest {
    private static final List<String> CLEANUP_STEPS = List.of(
            "disconnect",
            "drainPendingTasks",
            "handleDisconnection",
            "removePlayer",
            "releaseChannel",
            "finishGeneration");

    @Test
    void injectedFailureAtEachCleanupStepStillAttemptsLaterActionsAndGenerationClose() {
        for (String failingStep : CLEANUP_STEPS) {
            RecordingOperations operations = new RecordingOperations(failingStep, false);

            Throwable failure = M3PlayerSessionCleanup.run(operations);

            assertNotNull(failure, "the failure in " + failingStep + " must be surfaced");
            assertEquals(CLEANUP_STEPS.size(), operations.cleanupStepCount());
            assertTrue(operations.attempts.contains("reportFailure"));
            assertTrue(operations.attempts.contains("finishGeneration"));
            assertTrue(operations.attempts.indexOf("finishGeneration") > operations.attempts.indexOf("releaseChannel"));
            if (failingStep.equals("finishGeneration")) {
                assertTrue(operations.attempts.indexOf("reportFailure") > operations.attempts.indexOf("finishGeneration"));
            } else {
                assertTrue(operations.attempts.indexOf("reportFailure") < operations.attempts.indexOf("finishGeneration"));
            }
        }
    }

    @Test
    void failureToReportCleanupStillAttemptsGenerationCloseAndReturnsFailure() {
        RecordingOperations operations = new RecordingOperations("disconnect", true);

        Throwable failure = M3PlayerSessionCleanup.run(operations);

        assertNotNull(failure);
        assertEquals(CLEANUP_STEPS.size(), operations.cleanupStepCount());
        assertTrue(operations.attempts.contains("finishGeneration"));
        assertEquals(1, operations.attempts.stream().filter("reportFailure"::equals).count());
        assertTrue(failure.getSuppressed().length > 0);
    }

    @Test
    void generationCloseFailureIsReportedAlongsideEarlierCleanupFailure() {
        RecordingOperations operations = new RecordingOperations(Set.of("disconnect", "finishGeneration"), false);

        Throwable failure = M3PlayerSessionCleanup.run(operations);

        assertNotNull(failure);
        assertTrue(operations.attempts.contains("finishGeneration"));
        assertEquals(2, operations.attempts.stream().filter("reportFailure"::equals).count());
        assertTrue(failure.getSuppressed().length > 0);
    }

    @Test
    void successfulCleanupFinishesGenerationWithoutReportingFailure() {
        RecordingOperations operations = new RecordingOperations((String) null, false);

        Throwable failure = M3PlayerSessionCleanup.run(operations);

        assertNull(failure);
        assertEquals(CLEANUP_STEPS, operations.attempts);
    }

    @Test
    void terminalServerStopSkipsDisconnectCallbackAlreadyHandledByMinecraft() {
        RecordingOperations operations = new RecordingOperations((String) null, false);

        Throwable failure = M3PlayerSessionCleanup.run(operations, false);

        assertNull(failure);
        assertEquals(
                List.of("disconnect", "drainPendingTasks", "removePlayer", "releaseChannel", "finishGeneration"),
                operations.attempts);
    }

    private static final class RecordingOperations implements M3PlayerSessionCleanup.Operations {
        private final List<String> attempts = new ArrayList<>();
        private final Set<String> failingSteps;
        private final boolean failReporting;

        private RecordingOperations(String failingStep, boolean failReporting) {
            this(failingStep == null ? Set.of() : Set.of(failingStep), failReporting);
        }

        private RecordingOperations(Set<String> failingSteps, boolean failReporting) {
            this.failingSteps = failingSteps;
            this.failReporting = failReporting;
        }

        @Override
        public void disconnect() {
            run("disconnect");
        }

        @Override
        public void drainPendingTasks() {
            run("drainPendingTasks");
        }

        @Override
        public void handleDisconnection() {
            run("handleDisconnection");
        }

        @Override
        public void removePlayer() {
            run("removePlayer");
        }

        @Override
        public void releaseChannel() {
            run("releaseChannel");
        }

        @Override
        public void reportFailure(String message) {
            attempts.add("reportFailure");
            if (failReporting) {
                throw new IllegalStateException("injected failure-report callback failure");
            }
        }

        @Override
        public void finishGeneration() {
            run("finishGeneration");
        }

        private void run(String operation) {
            attempts.add(operation);
            if (failingSteps.contains(operation)) {
                throw new IllegalStateException("injected " + operation + " failure");
            }
        }

        private long cleanupStepCount() {
            return attempts.stream().filter(CLEANUP_STEPS::contains).count();
        }
    }
}

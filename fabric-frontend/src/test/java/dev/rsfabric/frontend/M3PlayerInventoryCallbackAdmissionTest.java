package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

final class M3PlayerInventoryCallbackAdmissionTest {
    @Test
    void failurePublishedAfterTickEntryButBeforeSnapshotAdmissionBlocksTheRustSnapshotCall() throws Exception {
        var admission = new M3PlayerInventoryCallbackAdmission();
        Object server = new Object();
        var tickEntryChecked = new CountDownLatch(1);
        var failurePublished = new CountDownLatch(1);
        AtomicBoolean snapshotCalled = new AtomicBoolean();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var snapshot = executor.submit(() -> {
                assertTrue(admission.failureFor(server) == null, "the tick-entry failure check should initially pass");
                tickEntryChecked.countDown();
                assertTrue(failurePublished.await(5, TimeUnit.SECONDS), "worker failure should reach the barrier");
                return admission.recordWorldSnapshot(server, 372, () -> {
                    snapshotCalled.set(true);
                    return true;
                });
            });
            var worker = executor.submit(() -> {
                assertTrue(tickEntryChecked.await(5, TimeUnit.SECONDS), "server tick should pass its entry check");
                admission.latchFailure(server, "off-thread callback");
                failurePublished.countDown();
                return true;
            });

            assertFalse(snapshot.get(5, TimeUnit.SECONDS));
            assertTrue(worker.get(5, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "admission test workers should terminate");
        }
        assertFalse(snapshotCalled.get(), "a failure published before admission must prevent the JNI snapshot call");
    }

    @Test
    void failurePublishedWhileRustSnapshotCallIsInFlightBlocksTheFollowingTickAcknowledgement() throws Exception {
        var admission = new M3PlayerInventoryCallbackAdmission();
        Object server = new Object();
        var snapshotStarted = new CountDownLatch(1);
        var releaseSnapshot = new CountDownLatch(1);
        var failurePublished = new CountDownLatch(1);
        AtomicBoolean acknowledgementCalled = new AtomicBoolean();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var tick = executor.submit(() -> {
                boolean snapshotRecorded = admission.recordWorldSnapshot(server, 372, () -> {
                    snapshotStarted.countDown();
                    try {
                        assertTrue(
                                releaseSnapshot.await(5, TimeUnit.SECONDS),
                                "snapshot bridge call should be released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("snapshot bridge test was interrupted", interrupted);
                    }
                    return true;
                });
                assertFalse(snapshotRecorded, "a failure published during the bridge call must invalidate admission");
                assertTrue(
                        admission.snapshotWasSubmitted(server, 372),
                        "the snapshot submission must be tracked so receipt invalidation can report it");
                return admission.acknowledgeTick(server, 372, true, () -> {
                    acknowledgementCalled.set(true);
                    return true;
                });
            });
            var worker = executor.submit(() -> {
                assertTrue(snapshotStarted.await(5, TimeUnit.SECONDS), "snapshot bridge call should be in flight");
                admission.latchFailure(server, "off-thread callback");
                failurePublished.countDown();
                return true;
            });

            assertTrue(snapshotStarted.await(5, TimeUnit.SECONDS), "snapshot bridge call should start");
            assertTrue(
                    failurePublished.await(5, TimeUnit.SECONDS),
                    "off-thread failure publication must not block behind the snapshot bridge call");
            releaseSnapshot.countDown();
            assertFalse(tick.get(5, TimeUnit.SECONDS));
            assertTrue(worker.get(5, TimeUnit.SECONDS));
        } finally {
            releaseSnapshot.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "admission test workers should terminate");
        }
        assertFalse(acknowledgementCalled.get(), "Rust tick acknowledgement must be withheld after failure publication");
    }

    @Test
    void failurePublishedAfterAtomicTickAcknowledgementAdmissionIsOrderedAfterThatAcknowledgement() throws Exception {
        var admission = new M3PlayerInventoryCallbackAdmission();
        Object server = new Object();
        var acknowledgementStarted = new CountDownLatch(1);
        var releaseAcknowledgement = new CountDownLatch(1);
        var failurePublished = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var tick = executor.submit(() -> {
                assertTrue(admission.recordWorldSnapshot(server, 372, () -> true));
                return admission.acknowledgeTick(server, 372, true, () -> {
                    acknowledgementStarted.countDown();
                    try {
                        assertTrue(
                                releaseAcknowledgement.await(5, TimeUnit.SECONDS),
                                "acknowledgement bridge call should be released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("acknowledgement bridge test was interrupted", interrupted);
                    }
                    return true;
                });
            });
            var worker = executor.submit(() -> {
                assertTrue(
                        acknowledgementStarted.await(5, TimeUnit.SECONDS),
                        "tick acknowledgement should have crossed its admission point");
                admission.latchFailure(server, "off-thread callback");
                failurePublished.countDown();
                return true;
            });

            assertTrue(acknowledgementStarted.await(5, TimeUnit.SECONDS), "tick acknowledgement should start");
            assertTrue(
                    failurePublished.await(5, TimeUnit.SECONDS),
                    "off-thread failure publication must not wait for an in-flight acknowledgement");
            releaseAcknowledgement.countDown();
            assertTrue(tick.get(5, TimeUnit.SECONDS), "an acknowledgement admitted first is ordered before the fault");
            assertTrue(worker.get(5, TimeUnit.SECONDS));
        } finally {
            releaseAcknowledgement.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "admission test workers should terminate");
        }
        assertTrue(admission.failureFor(server) != null, "the post-admission fault must remain latched for shutdown");
    }

    @Test
    void failureAfterSnapshotAdmissionPreventsTheRustTickAcknowledgement() throws Exception {
        var admission = new M3PlayerInventoryCallbackAdmission();
        Object server = new Object();
        AtomicBoolean acknowledgementCalled = new AtomicBoolean();

        assertTrue(admission.recordWorldSnapshot(server, 372, () -> true));
        admission.latchFailure(server, "off-thread callback");

        assertFalse(admission.acknowledgeTick(server, 372, true, () -> {
            acknowledgementCalled.set(true);
            return true;
        }));
        assertFalse(acknowledgementCalled.get(), "a failed tick must never reach Rust acknowledgement");
    }

    @Test
    void aMissingSnapshotStillReachesRustWhenAnActionRequiresItsInvalidSnapshotFailure() throws Exception {
        var admission = new M3PlayerInventoryCallbackAdmission();
        Object server = new Object();
        AtomicBoolean acknowledgementCalled = new AtomicBoolean();
        admission.latchFailure(server, "off-thread callback");

        assertFalse(admission.acknowledgeTick(server, 372, true, () -> {
            acknowledgementCalled.set(true);
            return false;
        }));
        assertTrue(acknowledgementCalled.get(), "Rust should reject the missing required action snapshot");
    }
}

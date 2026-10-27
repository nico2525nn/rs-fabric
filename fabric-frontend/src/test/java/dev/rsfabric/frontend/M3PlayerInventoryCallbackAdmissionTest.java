package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    void replayStartRequiresTheMatchingAcknowledgedReleaseAdmission() {
        var admission = new M3PlayerInventoryCallbackAdmission();
        Object server = new Object();
        Object otherServer = new Object();

        assertFalse(admission.admitPostCommitPersistenceReplayStart(server, 372));
        assertTrue(admission.admitPostCommitPersistenceRelease(server, 372));
        assertFalse(admission.admitPostCommitPersistenceReplayStart(otherServer, 372));
        assertFalse(admission.admitPostCommitPersistenceReplayStart(server, 373));
        assertTrue(admission.admitPostCommitPersistenceReplayStart(server, 372));
        assertFalse(admission.admitPostCommitPersistenceReplayStart(server, 372));
    }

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

    @Test
    void callbackFailureLatchedAfterAckAdmissionButBeforePersistenceReleaseBlocksDeferredSave() throws Exception {
        var admission = new M3PlayerInventoryCallbackAdmission();
        Object server = new Object();
        long sequence = 372;
        assertTrue(M3WorldTimeSaveFence.begin(server, sequence));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforeServerSave(server, false));
        assertTrue(admission.recordWorldSnapshot(server, sequence, () -> true));

        var acknowledgementStarted = new CountDownLatch(1);
        var releaseAcknowledgement = new CountDownLatch(1);
        var failureLatched = new CountDownLatch(1);
        var allowWorkerFenceRejection = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        AtomicBoolean deferredSaveCalled = new AtomicBoolean();
        try {
            var serverTick = executor.submit(() -> {
                assertTrue(admission.acknowledgeTick(server, sequence, true, () -> {
                    acknowledgementStarted.countDown();
                    try {
                        assertTrue(
                                releaseAcknowledgement.await(5, TimeUnit.SECONDS),
                                "acknowledgement bridge call should be released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("post-commit admission test was interrupted", interrupted);
                    }
                    return true;
                }));

                return M3AcknowledgedTickPostCommit.finish(
                        server,
                        sequence,
                        false,
                        () -> {
                            boolean accepted = admission.admitPostCommitPersistenceRelease(server, sequence);
                            if (!accepted) {
                                M3WorldTimeSaveFence.reject(
                                        server, sequence, "failure-before-post-commit-release-test");
                            }
                            return accepted;
                        },
                        () -> admission.admitPostCommitPersistenceReplayStart(server, sequence),
                        () -> deferredSaveCalled.set(true),
                        () -> {});
            });
            var worker = executor.submit(() -> {
                assertTrue(
                        acknowledgementStarted.await(5, TimeUnit.SECONDS),
                        "tick acknowledgement should cross its admission point");
                admission.latchFailure(server, "off-thread callback");
                failureLatched.countDown();
                assertTrue(
                        allowWorkerFenceRejection.await(5, TimeUnit.SECONDS),
                        "test should hold the worker before its separate save-fence rejection");
                M3WorldTimeSaveFence.reject(server, "worker-fence-rejection-test");
                return true;
            });

            assertTrue(acknowledgementStarted.await(5, TimeUnit.SECONDS));
            assertTrue(failureLatched.await(5, TimeUnit.SECONDS));
            releaseAcknowledgement.countDown();
            assertFalse(serverTick.get(5, TimeUnit.SECONDS));
            assertFalse(deferredSaveCalled.get(), "a failure latched before release admission must block deferred save");
            assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
            assertEquals(sequence, M3WorldTimeSaveFence.pendingSequence(server));

            allowWorkerFenceRejection.countDown();
            assertTrue(worker.get(5, TimeUnit.SECONDS));
        } finally {
            releaseAcknowledgement.countDown();
            allowWorkerFenceRejection.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "admission test workers should terminate");
        }
    }

    @Test
    void callbackFailureAfterFenceAcknowledgementButBeforeReplayStartBlocksDeferredSave() throws Exception {
        var admission = new M3PlayerInventoryCallbackAdmission();
        Object server = new Object();
        Object world = new Object();
        long sequence = 373;
        long chunk = 0x0000000200000003L;
        assertTrue(M3WorldTimeSaveFence.begin(server, sequence));
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, sequence, chunk);
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforeServerSave(server, false));
        assertTrue(admission.recordWorldSnapshot(server, sequence, () -> true));

        var persistenceAdmitted = new CountDownLatch(1);
        var failureQuarantined = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        AtomicBoolean deferredSaveCalled = new AtomicBoolean();
        AtomicBoolean deferredUnloadRetryCalled = new AtomicBoolean();
        try {
            var serverTick = executor.submit(() -> {
                assertTrue(admission.acknowledgeTick(server, sequence, true, () -> true));
                return M3AcknowledgedTickPostCommit.finish(
                        server,
                        sequence,
                        false,
                        () -> admission.admitPostCommitPersistenceRelease(server, sequence),
                        () -> {
                            assertEquals(
                                    0,
                                    M3WorldTimeSaveFence.pendingSequence(server),
                                    "the whole-server save fence should be acknowledged before replay admission");
                            persistenceAdmitted.countDown();
                            try {
                                assertTrue(
                                        failureQuarantined.await(5, TimeUnit.SECONDS),
                                        "the callback failure should quarantine after fence ACK and before replay starts");
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(
                                        "post-ACK replay-start test was interrupted", interrupted);
                            }
                            boolean admitted = admission.admitPostCommitPersistenceReplayStart(server, sequence);
                            if (!admitted) {
                                M3WorldTimeSaveFence.reject(
                                        server, sequence, "callback-failed-before-deferred-replay-start-test");
                            }
                            return admitted;
                        },
                        () -> deferredSaveCalled.set(true),
                        () -> deferredUnloadRetryCalled.set(true));
            });
            var worker = executor.submit(() -> {
                assertTrue(
                        persistenceAdmitted.await(5, TimeUnit.SECONDS),
                        "post-commit persistence admission should complete first");
                admission.latchFailure(server, "off-thread callback");
                M3WorldTimeSaveFence.reject(
                        server, sequence, "callback-failed-after-fence-ack-before-replay-start-test");
                failureQuarantined.countDown();
                return true;
            });

            assertFalse(serverTick.get(5, TimeUnit.SECONDS));
            assertTrue(worker.get(5, TimeUnit.SECONDS));
            assertFalse(deferredSaveCalled.get(), "a failure before the replay-start CAS must block deferred save");
            assertFalse(
                    deferredUnloadRetryCalled.get(),
                    "a failure before the replay-start CAS must block deferred unload retries");
            assertTrue(M3UnsafeWorldSaveGuard.hasDeferredWorldSaveReadyForReplay(server));
            assertTrue(M3UnsafeWorldSaveGuard.shouldDeferChunkUnload(server, world, chunk));
            assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
            assertEquals(sequence, M3WorldTimeSaveFence.pendingSequence(server));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "admission test workers should terminate");
        }
    }
}

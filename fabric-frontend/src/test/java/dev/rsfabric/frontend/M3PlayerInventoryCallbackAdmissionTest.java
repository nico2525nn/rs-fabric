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

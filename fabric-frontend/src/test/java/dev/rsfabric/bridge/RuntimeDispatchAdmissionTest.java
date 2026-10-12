package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class RuntimeDispatchAdmissionTest {
    @Test
    void invalidationBetweenRustPrecheckAndJavaSubmissionDeniesTheSubmission() throws Exception {
        RuntimeDispatchAdmission admission = new RuntimeDispatchAdmission();
        AtomicInteger enqueues = new AtomicInteger();
        AtomicInteger callbacks = new AtomicInteger();

        assertTrue(admission.invalidate(() -> {}));
        assertFalse(admission.submitIfOpen(enqueues::incrementAndGet));
        assertFalse(admission.runIfOpen(callbacks::incrementAndGet));
        assertEquals(0, enqueues.get());
        assertEquals(0, callbacks.get());
    }

    @Test
    void invalidationCancelsQueuedCallbacksAndRejectsEveryLaterSubmission() throws Exception {
        RuntimeDispatchAdmission admission = new RuntimeDispatchAdmission();
        AtomicInteger enqueues = new AtomicInteger();
        AtomicInteger callbacks = new AtomicInteger();
        AtomicInteger publications = new AtomicInteger();

        assertTrue(admission.submitIfOpen(enqueues::incrementAndGet));
        assertEquals(1, enqueues.get());
        assertTrue(admission.invalidate(publications::incrementAndGet));
        assertFalse(admission.runIfOpen(callbacks::incrementAndGet));
        assertFalse(admission.submitIfOpen(enqueues::incrementAndGet));
        assertEquals(1, publications.get());
        assertEquals(0, callbacks.get());
        assertEquals(1, enqueues.get());
    }

    @Test
    void reentrantInvalidationFromAnAdmittedCallbackDoesNotDeadlockOrAdmitAnotherCallback() {
        RuntimeDispatchAdmission admission = new RuntimeDispatchAdmission();
        AtomicInteger callbacks = new AtomicInteger();
        AtomicInteger publications = new AtomicInteger();

        assertTrue(admission.runIfOpen(() -> {
            callbacks.incrementAndGet();
            assertTrue(admission.invalidate(publications::incrementAndGet));
        }));
        assertFalse(admission.runIfOpen(callbacks::incrementAndGet));
        assertEquals(1, callbacks.get());
        assertEquals(1, publications.get());
    }

    @Test
    void invalidationClosesImmediatelyWhileAnAlreadyAdmittedCallbackFinishes() throws Exception {
        RuntimeDispatchAdmission admission = new RuntimeDispatchAdmission();
        CountDownLatch callbackStarted = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        CountDownLatch invalidationAttempted = new CountDownLatch(1);
        CountDownLatch invalidationPublished = new CountDownLatch(1);
        AtomicInteger callbacks = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();

        Thread callbackThread = new Thread(() -> {
            if (!admission.runIfOpen(() -> {
                callbacks.incrementAndGet();
                callbackStarted.countDown();
                try {
                    if (!releaseCallback.await(5, TimeUnit.SECONDS)) {
                        failures.incrementAndGet();
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    failures.incrementAndGet();
                }
            })) {
                failures.incrementAndGet();
            }
        });
        Thread invalidationThread = new Thread(() -> {
            invalidationAttempted.countDown();
            admission.invalidate(invalidationPublished::countDown);
        });

        callbackThread.start();
        try {
            assertTrue(callbackStarted.await(5, TimeUnit.SECONDS));
            invalidationThread.start();
            assertTrue(invalidationAttempted.await(5, TimeUnit.SECONDS));
            assertTrue(invalidationPublished.await(5, TimeUnit.SECONDS));
            assertEquals(1L, releaseCallback.getCount());
            assertFalse(admission.runIfOpen(callbacks::incrementAndGet));
        } finally {
            releaseCallback.countDown();
        }
        callbackThread.join(5_000);
        invalidationThread.join(5_000);

        assertFalse(callbackThread.isAlive());
        assertFalse(invalidationThread.isAlive());
        assertEquals(0, failures.get());
        assertEquals(1, callbacks.get());
        assertEquals(0L, invalidationPublished.getCount());
        assertFalse(admission.runIfOpen(callbacks::incrementAndGet));
        assertEquals(1, callbacks.get());
    }
}

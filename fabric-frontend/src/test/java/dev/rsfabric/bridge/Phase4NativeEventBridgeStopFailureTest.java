package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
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

    @Test
    void aRefusalIsCarriedOnlyByTheStopOfTheServerThatRecordedIt() {
        Object first = new Object();
        Object second = new Object();
        try {
            Phase4NativeEventBridge.recordM3RefusedStopFailure(first, "refused on first");
            assertTrue(Phase4NativeEventBridge.m3RefusedStopFailurePending());
            assertNull(Phase4NativeEventBridge.consumeM3RefusedStopFailure(second));
            // Whoever consumed it, the slot is empty afterwards: nothing leaks into a later stop.
            assertFalse(Phase4NativeEventBridge.m3RefusedStopFailurePending());
            assertNull(Phase4NativeEventBridge.consumeM3RefusedStopFailure(first));
        } finally {
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(first);
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(second);
        }
    }

    @Test
    void theOwnStopConsumesItsRefusalExactlyOnce() {
        Object owner = new Object();
        try {
            Phase4NativeEventBridge.recordM3RefusedStopFailure(owner, "refused");
            assertEquals("refused", Phase4NativeEventBridge.consumeM3RefusedStopFailure(owner));
            assertNull(Phase4NativeEventBridge.consumeM3RefusedStopFailure(owner));
        } finally {
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(owner);
        }
    }

    @Test
    void aRefusalRecordedAfterItsStopCompletedFailsTheProcessAndIsNotStored() {
        Object completed = new Object();
        Object next = new Object();
        List<String> reported = new ArrayList<>();
        Consumer<String> previous = Phase4NativeEventBridge.lateRefusalSink;
        Phase4NativeEventBridge.lateRefusalSink = reported::add;
        try {
            Phase4NativeEventBridge.recordM3RefusedStopFailure(completed, "before completion");
            assertEquals("before completion", Phase4NativeEventBridge.consumeM3RefusedStopFailure(completed));

            // The stop completed. No stop is left to carry a late refusal, so it must fail the process.
            Phase4NativeEventBridge.recordM3RefusedStopFailure(completed, "after completion");
            assertEquals(List.of("after completion"), reported);
            assertFalse(Phase4NativeEventBridge.m3RefusedStopFailurePending());

            // The next server in this JVM must not inherit it.
            Phase4NativeEventBridge.recordM3RefusedStopFailure(next, "next server");
            assertEquals("next server", Phase4NativeEventBridge.consumeM3RefusedStopFailure(next));
            assertEquals(List.of("after completion"), reported);
        } finally {
            Phase4NativeEventBridge.lateRefusalSink = previous;
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(completed);
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(next);
        }
    }

    /**
     * A refusal's completed-stop check and its store form one critical section. The hook pauses the recording
     * thread between the two. The stop completion runs meanwhile. Its refusal must be carried by that stop: with the
     * check and the store split, the completion takes nothing and the refusal is stored after it, where nothing
     * consumes it.
     */
    @Test
    void aRefusalRacingItsStopCompletionIsCarriedByThatStop() throws InterruptedException {
        Object server = new Object();
        List<String> reported = new CopyOnWriteArrayList<>();
        CountDownLatch recorderPaused = new CountDownLatch(1);
        CountDownLatch releaseRecorder = new CountDownLatch(1);
        CountDownLatch completionDone = new CountDownLatch(1);
        AtomicReference<String> carried = new AtomicReference<>("not consumed");
        Consumer<String> previousSink = Phase4NativeEventBridge.lateRefusalSink;
        Runnable previousHook = Phase4NativeEventBridge.refusalCheckedHook;
        Phase4NativeEventBridge.lateRefusalSink = reported::add;
        Phase4NativeEventBridge.refusalCheckedHook = () -> {
            if (Thread.currentThread().getName().equals("refusal-recorder")) {
                recorderPaused.countDown();
                await(releaseRecorder);
            }
        };
        Thread recorder = new Thread(
                () -> Phase4NativeEventBridge.recordM3RefusedStopFailure(server, "refused"), "refusal-recorder");
        Thread completion = new Thread(() -> {
            carried.set(Phase4NativeEventBridge.consumeM3RefusedStopFailure(server));
            completionDone.countDown();
        }, "stop-completion");
        try {
            recorder.start();
            assertTrue(recorderPaused.await(5, TimeUnit.SECONDS), "the recorder never reached its check");
            completion.start();
            // While the recorder holds the lock, the completion must wait for it. Give it a moment to prove it does.
            completionDone.await(300, TimeUnit.MILLISECONDS);
            releaseRecorder.countDown();
            recorder.join(5_000);
            completion.join(5_000);
            assertEquals("refused", carried.get(), "the stop completion must carry the refusal it raced");
            assertTrue(reported.isEmpty(), "the refusal is carried, not reported as late");
            assertFalse(Phase4NativeEventBridge.m3RefusedStopFailurePending());
        } finally {
            releaseRecorder.countDown();
            Phase4NativeEventBridge.refusalCheckedHook = previousHook;
            Phase4NativeEventBridge.lateRefusalSink = previousSink;
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(server);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** The stop-deadline dump must name every thread with its full stack, including the thread that asks for it. */
    @Test
    void theStopDeadlineDumpWritesTheFullStackOfEveryThread() {
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        boolean written;
        try {
            written = Phase4NativeEventBridge.dumpThreadsOnStopDeadline();
        } finally {
            System.setErr(originalErr);
        }
        String dump = captured.toString(StandardCharsets.UTF_8);
        assertTrue(written, dump);
        assertTrue(dump.startsWith("RS_FABRIC_M3_STOP_DEADLINE_THREAD_DUMP begin\n"), dump);
        assertTrue(dump.trim().endsWith("RS_FABRIC_M3_STOP_DEADLINE_THREAD_DUMP end"), dump);
        assertTrue(dump.contains("\"" + Thread.currentThread().getName() + "\""), dump);
        // The frame may carry a class-loader prefix such as "app//", so match the class and method names only.
        assertTrue(
                dump.contains("Phase4NativeEventBridgeStopFailureTest"
                        + ".theStopDeadlineDumpWritesTheFullStackOfEveryThread("),
                dump);
    }

    /** A dump that cannot be written must not hold the stop: the call returns at its timeout, and says so. */
    @Test
    void aStuckStopDeadlineDumpReturnsAtItsTimeout() throws InterruptedException {
        CountDownLatch unblock = new CountDownLatch(1);
        OutputStream stuck = new OutputStream() {
            @Override
            public void write(int b) {
                await(unblock);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                await(unblock);
            }
        };
        PrintStream originalErr = System.err;
        long originalTimeout = Phase4NativeEventBridge.stopDeadlineDumpTimeoutMillis;
        System.setErr(new PrintStream(stuck, true, StandardCharsets.UTF_8));
        Phase4NativeEventBridge.stopDeadlineDumpTimeoutMillis = 200L;
        boolean written;
        long started = System.nanoTime();
        try {
            written = Phase4NativeEventBridge.dumpThreadsOnStopDeadline();
        } finally {
            System.setErr(originalErr);
            Phase4NativeEventBridge.stopDeadlineDumpTimeoutMillis = originalTimeout;
            unblock.countDown();
        }
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertFalse(written, "a dump stuck on its write must report that it was not written");
        assertTrue(elapsedMillis < 5_000, "the call must return near its timeout, took " + elapsedMillis + " ms");
    }

    /**
     * The refusal slot is written only while the lock is held. Splitting the check from the store, or storing after
     * the lock is released, lets a stop completion run between them. This test catches that directly: every store
     * must observe the lock as held.
     */
    @Test
    void everyRefusalIsStoredWhileTheLockIsHeld() {
        AtomicBoolean heldAtStore = new AtomicBoolean(false);
        Runnable previous = Phase4NativeEventBridge.refusalStoreSeam;
        Object server = new Object();
        Phase4NativeEventBridge.refusalStoreSeam = () -> heldAtStore.set(Thread.holdsLock(Phase4NativeEventBridge.M3_REFUSAL_LOCK));
        try {
            Phase4NativeEventBridge.recordM3RefusedStopFailure(server, "refused");
            assertTrue(heldAtStore.get(), "the refusal must be stored while the refusal lock is held");
            assertTrue(Phase4NativeEventBridge.m3RefusedStopFailurePending());
        } finally {
            Phase4NativeEventBridge.refusalStoreSeam = previous;
            Phase4NativeEventBridge.consumeM3RefusedStopFailure(server);
        }
    }

    @Test
    void aRecordWithoutAnOwnerIsIgnored() {
        Phase4NativeEventBridge.recordM3RefusedStopFailure(null, "unowned");
        assertFalse(Phase4NativeEventBridge.m3RefusedStopFailurePending());
    }
}

package dev.rsfabric.bridge;

import java.util.concurrent.atomic.AtomicInteger;

/** Serializes runtime invalidation with Rust-to-Fabric dispatch admission. */
final class RuntimeDispatchAdmission {
    private static final int INVALIDATED = Integer.MIN_VALUE;
    private static final int ACTIVE_DISPATCH_MASK = Integer.MAX_VALUE;

    @FunctionalInterface
    interface EnqueueAction {
        void enqueue() throws ReflectiveOperationException;
    }

    private final Object submissionLock = new Object();
    private final AtomicInteger state = new AtomicInteger();

    /** Enqueues only while safe; execution still rechecks the gate when dequeued. */
    boolean submitIfOpen(EnqueueAction enqueue) throws ReflectiveOperationException {
        synchronized (submissionLock) {
            if (isInvalidated(state.get())) {
                return false;
            }
            enqueue.enqueue();
            return true;
        }
    }

    /** Allows a callback already admitted to finish without delaying invalidation. */
    boolean runIfOpen(Runnable dispatch) {
        if (!tryEnterDispatch()) {
            return false;
        }
        try {
            dispatch.run();
            return true;
        } finally {
            leaveDispatch();
        }
    }

    /** Closes dispatch before publishing the invalidation to Rust. */
    boolean invalidate(Runnable publish) {
        synchronized (submissionLock) {
            if (!close()) {
                return false;
            }
        }
        // Native publication may block or fail independently of admission. Keep
        // the closed state visible while allowing concurrent submitters to
        // reject promptly without waiting for the JNI callback to return.
        publish.run();
        return true;
    }

    private boolean tryEnterDispatch() {
        int current = state.get();
        while (!isInvalidated(current)) {
            int active = current & ACTIVE_DISPATCH_MASK;
            if (active == ACTIVE_DISPATCH_MASK) {
                return false;
            }
            if (state.compareAndSet(current, current + 1)) {
                return true;
            }
            current = state.get();
        }
        return false;
    }

    private void leaveDispatch() {
        int current = state.get();
        while (true) {
            int active = current & ACTIVE_DISPATCH_MASK;
            if (active == 0) {
                throw new IllegalStateException("runtime dispatch admission count underflowed");
            }
            int next = (current & INVALIDATED) | (active - 1);
            if (state.compareAndSet(current, next)) {
                return;
            }
            current = state.get();
        }
    }

    private boolean close() {
        int current = state.get();
        while (!isInvalidated(current)) {
            if (state.compareAndSet(current, current | INVALIDATED)) {
                return true;
            }
            current = state.get();
        }
        return false;
    }

    private static boolean isInvalidated(int state) {
        return (state & INVALIDATED) != 0;
    }
}

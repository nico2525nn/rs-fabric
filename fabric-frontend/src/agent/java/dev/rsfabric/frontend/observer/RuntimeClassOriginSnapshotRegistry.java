package dev.rsfabric.frontend.observer;

import java.util.concurrent.atomic.AtomicReference;

/** One-shot publication point for the runtime's captured Fabric origin snapshot. */
final class RuntimeClassOriginSnapshotRegistry {
    private final AtomicReference<RuntimeClassOriginSnapshot> snapshot = new AtomicReference<>();

    void publish(RuntimeClassOriginSnapshot candidate) {
        if (candidate == null) {
            throw new IllegalArgumentException("runtime class-origin snapshot is required");
        }
        if (!snapshot.compareAndSet(null, candidate)) {
            throw new IllegalStateException("runtime class-origin snapshot has already been published");
        }
    }

    RuntimeClassOriginSnapshot snapshot() {
        RuntimeClassOriginSnapshot current = snapshot.get();
        if (current == null) {
            throw new IllegalStateException("runtime class-origin snapshot is not ready");
        }
        return current;
    }

    RuntimeClassOriginSnapshot snapshotIfPublished() {
        return snapshot.get();
    }

    boolean isPublished() {
        return snapshot.get() != null;
    }
}
